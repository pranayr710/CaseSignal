package dev.casesignal.model;

import dev.casesignal.json.JsonWritable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Why a case was suggested for an incident. Shown to the agent verbatim. */
public record Reason(Kind kind, String detail) implements JsonWritable {
    public enum Kind { PRODUCT, ERROR_CODE, PROVIDER, TIME_WINDOW, BURST, TEXT }

    @Override
    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind.name());
        m.put("detail", detail);
        return m;
    }

    public static Reason fromJson(Map<String, Object> m) {
        return new Reason(Kind.valueOf((String) m.get("kind")), (String) m.get("detail"));
    }

    @SuppressWarnings("unchecked")
    public static List<Reason> listFromJson(Object o) {
        if (o == null) return List.of();
        return ((List<Object>) o).stream().map(x -> fromJson((Map<String, Object>) x)).toList();
    }
}
