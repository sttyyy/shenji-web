package cn.shenji.web.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class WorkspaceBlobStore {
    static final long MAX_FILE_BYTES = 50L * 1024 * 1024;
    private final Path root;

    WorkspaceBlobStore(@Value("${shenji.home:./.shenji-data}") String home) {
        this.root = Path.of(home).toAbsolutePath().normalize().resolve("workspace-blobs");
    }

    StoredBlob save(InputStream source) {
        MessageDigest digest = sha256();
        long size = 0;
        try {
            Path staging = Files.createDirectories(root.resolve("staging"));
            Path temporary = Files.createTempFile(staging, "content-", ".part");
            try {
                try (var output = Files.newOutputStream(temporary)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = source.read(buffer)) != -1) {
                        size += count;
                        if (size > MAX_FILE_BYTES) {
                            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "文件超过 50 MiB 上限");
                        }
                        digest.update(buffer, 0, count);
                        output.write(buffer, 0, count);
                    }
                }
                String hash = HexFormat.of().formatHex(digest.digest());
                Path target = resolve(hash);
                Files.createDirectories(target.getParent());
                if (!Files.exists(target)) {
                    commit(temporary, target);
                }
                return new StoredBlob(hash, size);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("未能将工作区文件写入存储", exception);
        }
    }

    Path open(String hash) {
        Path path = resolve(hash);
        if (!Files.isRegularFile(path)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "文件版本的内容缺失");
        }
        return path;
    }

    private Path resolve(String hash) {
        if (!hash.matches("[a-f0-9]{64}")) {
            throw new IllegalStateException("无效的文件内容哈希");
        }
        return root.resolve(hash.substring(0, 2)).resolve(hash);
    }

    private static void commit(Path temporary, Path target) throws IOException {
        try {
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target);
            }
        } catch (FileAlreadyExistsException exception) {
            // An identical upload created the same content-addressed file concurrently.
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the JVM", exception);
        }
    }

    record StoredBlob(String hash, long size) {}
}
