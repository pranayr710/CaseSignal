package dev.casesignal.engine;

import dev.casesignal.json.JsonWritable;

import java.util.LinkedHashMap;
import java.util.Map;

public record IngestResult(int received, int ingested, int duplicates, int conflicts, int newIncidents,
                           int newSuggestions, int newFollowUps) implements JsonWritable {
    @Override
    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("received", received);
        m.put("ingested", ingested);
        m.put("duplicates", duplicates);
        m.put("conflicts", conflicts);
        m.put("newIncidents", newIncidents);
        m.put("newSuggestions", newSuggestions);
        m.put("newFollowUps", newFollowUps);
        return m;
    }
}
