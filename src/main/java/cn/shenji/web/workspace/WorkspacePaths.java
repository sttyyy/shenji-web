package cn.shenji.web.workspace;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class WorkspacePaths {
    private static final Pattern DEVICE_NAME = Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\\..*)?");

    private WorkspacePaths() {}

    static String normalize(String value) {
        if (value == null || value.isBlank()) {
            throw invalid();
        }
        String path = Normalizer.normalize(value.replace('\\', '/'), Normalizer.Form.NFC);
        String[] parts = path.split("/", -1);
        if (path.length() > 512 || parts.length > 32) {
            throw invalid();
        }
        for (String part : parts) {
            if (part.isBlank() || part.length() > 255 || part.endsWith(".") || part.endsWith(" ")
                    || DEVICE_NAME.matcher(part).matches()
                    || part.chars().anyMatch(c -> Character.isISOControl(c) || "<>:\"|?*".indexOf(c) >= 0)) {
                throw invalid();
            }
        }
        return path;
    }

    static String key(String path) {
        return path.toLowerCase(Locale.ROOT);
    }

    static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "工作区路径需为有效的相对路径，目录不超过 32 层，且不可使用设备名或保留字符");
    }
}
