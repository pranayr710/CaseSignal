package dev.casesignal.data;

import dev.casesignal.json.Json;
import dev.casesignal.model.SupportCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cases plus their ground-truth labels, kept apart so detectors never see labels. */
public record Dataset(List<SupportCase> cases, Map<String, String> labels) {
    public static final String OUTAGE_LABEL = "outage-checkout-1";

    public Dataset {
        cases = List.copyOf(cases);
        labels = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(labels));
    }

    public void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        StringBuilder jsonl = new StringBuilder();
        for (SupportCase c : cases) jsonl.append(Json.write(c.toJson())).append('\n');
        Files.writeString(dir.resolve("cases.jsonl"), jsonl, StandardCharsets.UTF_8);
        StringBuilder csv = new StringBuilder("caseId,label\n");
        labels.forEach((k, v) -> csv.append(k).append(',').append(v).append('\n'));
        Files.writeString(dir.resolve("labels.csv"), csv, StandardCharsets.UTF_8);
    }

    public static List<SupportCase> readCases(Path file) throws IOException {
        List<SupportCase> out = new ArrayList<>();
        int n = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            n++;
            if (line.isBlank()) continue;
            try {
                out.add(SupportCase.fromJson(Json.parseObject(line)));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(file + " line " + n + ": " + e.getMessage(), e);
            }
        }
        return out;
    }

    public static Map<String, String> readLabels(Path file) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) continue;
            int comma = line.indexOf(',');
            if (comma <= 0) throw new IllegalArgumentException(file + " line " + (i + 1) + ": expected caseId,label");
            out.put(line.substring(0, comma), line.substring(comma + 1));
        }
        return out;
    }

    public static Dataset read(Path dir) throws IOException {
        return new Dataset(readCases(dir.resolve("cases.jsonl")), readLabels(dir.resolve("labels.csv")));
    }
}
