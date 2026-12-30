package cn.shenji.web.capability;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipInputStream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

final class SkillSource {
    static final int MAX_ARCHIVE = 8 * 1024 * 1024;
    private static final int MAX_SOURCE = 256 * 1024;
    private static final int MAX_FILE = 2 * 1024 * 1024;
    private static final int MAX_FILES = 100;

    private SkillSource() {}

    static Content parse(String raw, List<Attachment> attachments) {
        if (raw == null || raw.length() > MAX_SOURCE || raw.getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE) {
            throw new IllegalArgumentException("技能需提供不超过 256 KiB 的 SKILL.md");
        }
        String source = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (source.startsWith("\uFEFF")) source = source.substring(1);
        int boundary = source.indexOf("\n---\n", 4);
        if (!source.startsWith("---\n") || boundary < 4 || boundary > 16_384) {
            throw new IllegalArgumentException("SKILL.md 需有 YAML 元数据区和技能正文");
        }
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(12);
        Object metadata;
        try {
            metadata = new Yaml(new SafeConstructor(options)).load(source.substring(4, boundary));
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("SKILL.md 元数据格式无效");
        }
        if (!(metadata instanceof Map<?, ?> fields) || !(fields.get("name") instanceof String name)
                || !name.matches("[a-z0-9]+(?:-[a-z0-9]+)*") || name.length() > 64
                || !(fields.get("description") instanceof String description) || description.isBlank()
                || description.length() > 1_024) {
            throw new IllegalArgumentException("技能名称需为 1 至 64 字符的小写字母、数字和连字符，描述需为 1 至 1024 字符");
        }
        String instructions = source.substring(boundary + 5).strip();
        if (instructions.isBlank()) throw new IllegalArgumentException("SKILL.md 正文不能为空");
        return new Content(name, description.strip(), source, instructions, keywords(fields), List.copyOf(attachments));
    }

    private static List<String> keywords(Map<?, ?> fields) {
        Object terms = fields.get("keywords");
        if (terms == null && fields.get("metadata") instanceof Map<?, ?> metadata) terms = metadata.get("keywords");
        return terms instanceof List<?> items ? items.stream().filter(String.class::isInstance).map(String.class::cast)
                .map(String::strip).filter(term -> term.length() >= 2 && term.length() <= 80).distinct().limit(32).toList()
                : List.of();
    }

    static Content read(String filename, byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_ARCHIVE) {
            throw new IllegalArgumentException("技能文件为空或超过 8 MiB");
        }
        if (filename != null && filename.equalsIgnoreCase("SKILL.md")) return parse(utf8(bytes), List.of());
        if (filename == null || !filename.toLowerCase(Locale.ROOT).matches(".+\\.(zip|skill)")) {
            throw new IllegalArgumentException("请选择 SKILL.md、.skill 或 .zip 文件");
        }
        var seen = new HashSet<String>();
        var files = new ArrayList<Attachment>();
        String main = null;
        byte[] source = null;
        int total = 0;
        try (var archive = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (var entry = archive.getNextEntry(); entry != null; entry = archive.getNextEntry()) {
                String name = normalizedPath(entry.getName(), entry.isDirectory());
                if (!seen.add(name.toLowerCase(Locale.ROOT)) || seen.size() > MAX_FILES) {
                    throw new IllegalArgumentException("技能包包含重复路径或超过 100 项");
                }
                byte[] content = archive.readNBytes(entry.isDirectory() ? 1 : MAX_FILE + 1);
                total += content.length;
                if (content.length > MAX_FILE || total > MAX_ARCHIVE || entry.isDirectory() && content.length != 0) {
                    throw new IllegalArgumentException("技能包解压后超出文件或总体积限制");
                }
                if (entry.isDirectory()) continue;
                if (name.equals("SKILL.md") || name.endsWith("/SKILL.md")) {
                    if (source != null || content.length > MAX_SOURCE) {
                        throw new IllegalArgumentException("技能包需有唯一且大小合规的 SKILL.md");
                    }
                    main = name;
                    source = content;
                } else {
                    files.add(new Attachment(name, content.length, digest(content)));
                }
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("技能压缩包无法读取");
        }
        if (source == null) throw new IllegalArgumentException("技能包缺少 SKILL.md");
        int slash = main.lastIndexOf('/');
        String prefix = slash < 0 ? "" : main.substring(0, slash + 1);
        if (files.stream().anyMatch(file -> !file.path().startsWith(prefix))) {
            throw new IllegalArgumentException("技能包附带文件需位于 SKILL.md 所在目录内");
        }
        return parse(utf8(source), files.stream().map(file ->
                new Attachment(file.path().substring(prefix.length()), file.bytes(), file.sha256())).toList());
    }

    private static String normalizedPath(String raw, boolean directory) {
        String name = Normalizer.normalize(raw, Normalizer.Form.NFC);
        if (directory && name.endsWith("/")) name = name.substring(0, name.length() - 1);
        if (name.length() > 240 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("技能包包含不安全的文件路径");
        }
        for (String segment : name.split("/", -1)) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")
                    || segment.endsWith(".") || segment.endsWith(" ")) {
                throw new IllegalArgumentException("技能包包含不安全的文件路径");
            }
        }
        return name;
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException failure) {
            throw new IllegalArgumentException("SKILL.md 需使用 UTF-8 编码");
        }
    }

    private static String digest(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("缺少 SHA-256", failure);
        }
    }

    record Attachment(String path, int bytes, String sha256) {}
    record Content(String name, String description, String source, String instructions,
            List<String> keywords, List<Attachment> attachments) {}
}
