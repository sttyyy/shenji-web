package cn.shenji.web.audit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record AuditVerdict(
        String kind,
        boolean ok,
        String title,
        String message,
        Map<String, Object> summary,
        Map<String, List<Map<String, Object>>> sections) {

    public AuditVerdict {
        summary = Collections.unmodifiableMap(new LinkedHashMap<>(summary));
        Map<String, List<Map<String, Object>>> snapshot = new LinkedHashMap<>();
        sections.forEach((name, rows) -> snapshot.put(name, rows.stream()
                .map(row -> Collections.unmodifiableMap(new LinkedHashMap<>(row)))
                .toList()));
        sections = Collections.unmodifiableMap(snapshot);
    }
}
