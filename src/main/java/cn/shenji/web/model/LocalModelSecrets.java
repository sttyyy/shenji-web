package cn.shenji.web.model;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.platform.win32.WinCrypt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LocalModelSecrets {
    private static final int NONCE_BYTES = 12;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path home;

    LocalModelSecrets(@Value("${shenji.home}") String home) {
        this.home = Path.of(home).toAbsolutePath().normalize();
    }

    public String protect(String id, String value) {
        byte[] plaintext = value.getBytes(StandardCharsets.UTF_8);
        try {
            if (Platform.isWindows()) {
                return "dpapi:" + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(
                        plaintext, id.getBytes(StandardCharsets.UTF_8), WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null, null));
            }
            byte[] nonce = random(NONCE_BYTES);
            byte[] encrypted = cipher(id, nonce, Cipher.ENCRYPT_MODE).doFinal(plaintext);
            return "aesgcm:" + Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException | IOException | RuntimeException failure) {
            throw new IllegalStateException("无法保存本机加密资料", failure);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    public String unprotect(String id, String value) {
        byte[] plaintext;
        try {
            if (value.startsWith("dpapi:") && Platform.isWindows()) {
                plaintext = Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(value.substring(6)),
                        id.getBytes(StandardCharsets.UTF_8), WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null);
            } else if (value.startsWith("aesgcm:") && !Platform.isWindows()) {
                byte[] encrypted = Base64.getDecoder().decode(value.substring(7));
                if (encrypted.length <= NONCE_BYTES) {
                    throw new GeneralSecurityException("Invalid encrypted model key");
                }
                byte[] nonce = Arrays.copyOf(encrypted, NONCE_BYTES);
                plaintext = cipher(id, nonce, Cipher.DECRYPT_MODE).doFinal(encrypted, NONCE_BYTES,
                        encrypted.length - NONCE_BYTES);
            } else {
                throw new GeneralSecurityException("Unsupported encrypted model key");
            }
        } catch (GeneralSecurityException | IOException | RuntimeException failure) {
            throw new IllegalStateException("无法在当前系统账户下解密资料", failure);
        }
        try {
            return new String(plaintext, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private Cipher cipher(String id, byte[] nonce, int mode) throws GeneralSecurityException, IOException {
        byte[] key = masterKey();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(id.getBytes(StandardCharsets.UTF_8));
            return cipher;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private synchronized byte[] masterKey() throws IOException {
        Files.createDirectories(home);
        Path path = home.resolve("model-vault.key");
        var permissions = PosixFilePermissions.fromString("rw-------");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] key = random(KEY_BYTES);
            try (var channel = Files.newByteChannel(path, java.util.Set.of(StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE), PosixFilePermissions.asFileAttribute(permissions))) {
                ByteBuffer bytes = ByteBuffer.wrap(key);
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
            } catch (FileAlreadyExistsException concurrent) {
                // Another caller created the master key.
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !permissions.containsAll(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))
                || Files.size(path) != KEY_BYTES) {
            throw new IOException("Invalid model vault key file");
        }
        return Files.readAllBytes(path);
    }

    private static byte[] random(int length) {
        byte[] value = new byte[length];
        RANDOM.nextBytes(value);
        return value;
    }
}
