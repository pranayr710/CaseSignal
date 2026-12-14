package dev.casesignal.eval;

import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.data.HoldoutDataset;
import dev.casesignal.data.HoldoutGenerator;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.json.Json;
import dev.casesignal.model.SupportCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HoldoutBenchmarkTest {

    @Test
    void sameSeedGivesIdenticalDataAndReport() {
        HoldoutDataset a = HoldoutGenerator.generate();
        HoldoutDataset b = HoldoutGenerator.generate();
        assertEquals(a.casesJsonl(), b.casesJsonl());
        assertEquals(a.labels(), b.labels());
        assertEquals(a.arrivals(), b.arrivals());
        assertEquals(HoldoutBenchmark.run(a, DetectorConfig.DEFAULT).toJsonString(),
                HoldoutBenchmark.run(b, DetectorConfig.DEFAULT).toJsonString());
        assertNotEquals(a.casesSha256(), HoldoutGenerator.generate(7).casesSha256());
    }

    @Test
    void committedFilesMatchTheGenerator() throws Exception {
        Path dir = Path.of("data", "holdout");
        HoldoutDataset g = HoldoutGenerator.generate();
        assertEquals(g.casesJsonl(), Files.readString(dir.resolve("cases.jsonl"), StandardCharsets.UTF_8),
                "regenerate with: HoldoutBenchmark --out <file> --write-data data/holdout");
        HoldoutDataset read = HoldoutDataset.read(dir, HoldoutGenerator.NAME, HoldoutGenerator.DEFAULT_SEED);
        assertEquals(g.labels(), read.labels());
        assertEquals(g.arrivals(), read.arrivals());
    }

    @Test
    void labelsAreKeptOutOfTheCasesFile(@TempDir Path tmp) throws Exception {
        HoldoutDataset ds = HoldoutGenerator.generate();
        ds.write(tmp);
        String cases = Files.readString(tmp.resolve("cases.jsonl"));
        assertFalse(cases.contains("incident:"));
        assertFalse(cases.contains("unrelated:"));
        for (String line : cases.split("\n")) {
            assertEquals(Set.of("caseId", "customerId", "product", "errorCode", "provider", "subject", "description",
                    "createdAt", "channel"), Json.parseObject(line).keySet());
        }
        assertTrue(Files.readString(tmp.resolve("labels.csv")).startsWith("caseId,label\n"));
    }

    @Test
    void holdoutHasTheRequiredScenarios() {
        HoldoutDataset ds = HoldoutGenerator.generate();
        Set<String> incidents = new HashSet<>(), kinds = new HashSet<>();
        int late = 0, empty = 0, outOfOrder = 0;
        Set<String> gatewayBCodes = new HashSet<>();
        SupportCase prev = null;
        for (SupportCase c : ds.cases()) {
            String l = ds.labels().get(c.caseId());
            if (HoldoutDataset.isIncident(l)) incidents.add(l);
            else kinds.add(l);
            if (Duration.between(c.createdAt(), ds.arrivals().get(c.caseId())).toMinutes() > 30) late++;
            if (c.description().isEmpty()) empty++;
            if (prev != null && c.createdAt().isBefore(prev.createdAt())) outOfOrder++;
            if ("incident:checkout-gateway-b-availability".equals(l)) gatewayBCodes.add(String.valueOf(c.errorCode()));
            prev = c;
        }
        assertTrue(incidents.size() >= 4, "multiple incidents");
        assertTrue(kinds.containsAll(Set.of("unrelated:card-declined", "unrelated:promo-code",
                "unrelated:timeout-wording", "unrelated:isolated-gateway-error")));
        assertTrue(late >= 3 && outOfOrder >= 3, "late arrivals");
        assertTrue(empty >= 5, "empty descriptions");
        assertEquals(Set.of("PAY-503", "PAY-504", "null"), gatewayBCodes, "mixed error family plus uncoded");
    }

    @Test
    void wordingSharesNoSubjectsWithTheDevelopmentSet() {
        Set<String> dev = new HashSet<>();
        DatasetGenerator.generate(42).cases().forEach(c -> dev.add(c.subject().toLowerCase(java.util.Locale.ROOT)));
        for (SupportCase c : HoldoutGenerator.generate().cases()) {
            assertFalse(dev.contains(c.subject().toLowerCase(java.util.Locale.ROOT)), c.subject());
        }
    }

    @Test
    void reportRoundTripsThroughJsonAndRejectsOtherSchemas(@TempDir Path tmp) throws Exception {
        HoldoutReport r = HoldoutBenchmark.run(HoldoutGenerator.generate(), DetectorConfig.DEFAULT);
        Path f = tmp.resolve("out/report.json");
        r.write(f);
        HoldoutReport back = HoldoutReport.load(f);
        assertEquals(r, back);
        assertEquals(r.toJsonString(), back.toJsonString());
        assertEquals(true, r.config().get("frozenDefault"));
        assertEquals(3, r.detectors().size());

        Map<String, Object> m = new java.util.LinkedHashMap<>(r.toJson());
        m.put("schema", "casesignal.holdout-report/v999");
        assertThrows(IllegalArgumentException.class, () -> HoldoutReport.fromJson(m));
        Map<String, Object> missing = new java.util.LinkedHashMap<>(r.toJson());
        missing.remove("detectors");
        assertThrows(IllegalArgumentException.class, () -> HoldoutReport.fromJson(missing));
    }

    @Test
    void metricsAreInternallyConsistent() {
        HoldoutReport r = HoldoutBenchmark.run(HoldoutGenerator.generate(), DetectorConfig.DEFAULT);
        assertEquals(51, r.dataset().incidentCases());
        for (HoldoutReport.DetectorResult d : r.detectors()) {
            assertEquals(d.suggestions(), d.correctSuggestions() + d.falseLinks(), d.detector());
            assertEquals(d.incidents(), d.incidentsDetected() + d.missedIncidents().size(), d.detector());
            assertEquals(r.dataset().unrelatedCases(), d.unrelatedCases(), d.detector());
            int linked = d.perIncident().stream().mapToInt(HoldoutReport.IncidentResult::linkedCases).sum();
            assertEquals(d.linkedIncidentCases(), linked, d.detector());
            assertTrue(d.correctPairs() <= Math.min(d.predictedPairs(), d.truePairs()), d.detector());
        }
    }
}
