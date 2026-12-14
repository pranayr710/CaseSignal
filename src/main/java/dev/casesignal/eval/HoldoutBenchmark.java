package dev.casesignal.eval;

import dev.casesignal.data.HoldoutDataset;
import dev.casesignal.data.HoldoutGenerator;
import dev.casesignal.detect.Detector;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.model.SupportCase;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Runs every detector with the frozen {@link DetectorConfig#DEFAULT} over the synthetic holdout and
 * writes a {@link HoldoutReport}.
 *
 * <pre>
 * java -cp target/casesignal.jar dev.casesignal.eval.HoldoutBenchmark --out target/holdout-report.json
 *      [--data data/holdout] [--write-data data/holdout] [--seed N]
 * </pre>
 *
 * Without {@code --data} the holdout is regenerated from the seed (default
 * {@link HoldoutGenerator#DEFAULT_SEED}); {@code --data} reads a previously written directory instead.
 */
public final class HoldoutBenchmark {
    private HoldoutBenchmark() {}

    public static final List<String> METHODOLOGY = List.of(
            "The holdout generator was written after the detectors and DetectorConfig.DEFAULT were frozen; no threshold, family mapping or detector code was changed after seeing its results.",
            "Wording, products, providers, codes and the day differ from the seed-42 development set; no templates are shared.",
            "Cases are fed in arrival order; after each arrival every detector is re-run on all cases received so far, and an incident is detected at the first arrival after which a proposal maps to it.",
            "A proposal maps to the incident label held by a strict majority of its suggested cases; otherwise it is a false incident. Extra proposals for one incident are duplicates.",
            "Recall = distinct incident cases linked to their own incident / all incident cases (missed incidents count in full). Precision = correct suggestions / all suggestions, including suggestions of false incidents.",
            "Pairwise metrics compare unordered case pairs placed in a common proposal against pairs sharing an incident label.",
            "Latency runs from an incident's earliest createdAt to the arrival time of the case that triggered detection, so late reports delay it.",
            "Ratios with a zero denominator are null. The unrelated-cases denominator counts every case not labelled incident:.");

    public static final List<String> LIMITATIONS = List.of(
            "Synthetic data written by the same team that built the detectors; it measures behaviour on designed scenarios, not real-world accuracy.",
            "One generated day with five incidents; differences of one or two cases are within noise, and no confidence intervals are reported.",
            "Scenario design (for example a trickle incident below the burst threshold) intentionally includes cases expected to be missed; those misses are reported, not excluded.",
            "Labels are single-valued: a case belongs to at most one incident. Overlapping or nested incidents are not modelled.",
            "Detection is re-run per arrival on the whole prefix, which matches the detectors' deterministic batch semantics but not the live engine's persisted incident state, review decisions or merges.",
            "Majority mapping can hide a proposal that mixes two incidents nearly evenly; such proposals become false incidents rather than partial credit.");

    public static void main(String[] args) throws IOException {
        Path out = null, data = null, writeData = null;
        long seed = HoldoutGenerator.DEFAULT_SEED;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> out = Path.of(value(args, ++i, "--out"));
                case "--data" -> data = Path.of(value(args, ++i, "--data"));
                case "--write-data" -> writeData = Path.of(value(args, ++i, "--write-data"));
                case "--seed" -> {
                    String v = value(args, ++i, "--seed");
                    try {
                        seed = Long.parseLong(v);
                    } catch (NumberFormatException e) {
                        usage("--seed needs an integer, got " + v);
                    }
                }
                default -> usage("unknown argument " + args[i]);
            }
        }
        if (out == null) usage("--out <file> is required");
        HoldoutDataset ds = data == null ? HoldoutGenerator.generate(seed)
                : HoldoutDataset.read(data, HoldoutGenerator.NAME, seed);
        if (writeData != null) ds.write(writeData);
        HoldoutReport report = run(ds, DetectorConfig.DEFAULT);
        report.write(out);
        for (HoldoutReport.DetectorResult r : report.detectors()) {
            System.out.printf(java.util.Locale.ROOT,
                    "%-8s incidents %d/%d  recall %s  precision %s  false links %d  unrelated linked %d/%d  duplicates %d  false incidents %d%n",
                    r.detector(), r.incidentsDetected(), r.incidents(), r.recall(), r.precision(), r.falseLinks(),
                    r.unrelatedCasesLinked(), r.unrelatedCases(), r.duplicateIncidents(), r.falseIncidents());
        }
        System.out.println("report written to " + out.toAbsolutePath());
    }

    public static HoldoutReport run(HoldoutDataset ds, DetectorConfig cfg) {
        List<HoldoutReport.DetectorResult> rs = new ArrayList<>();
        for (String name : Detector.NAMES) {
            rs.add(MultiIncidentEvaluator.evaluate(Detector.byName(name, cfg), ds.cases(), ds.labels(),
                    ds.arrivals()));
        }
        return new HoldoutReport(HoldoutReport.SCHEMA, describe(ds), configJson(cfg), rs, METHODOLOGY, LIMITATIONS);
    }

    static HoldoutReport.Dataset describe(HoldoutDataset ds) {
        int incidentCases = 0, late = 0, empty = 0, noCode = 0;
        java.util.Set<String> incidents = new java.util.TreeSet<>();
        for (SupportCase c : ds.cases()) {
            String l = ds.labels().get(c.caseId());
            if (MultiIncidentEvaluator.isIncident(l)) {
                incidentCases++;
                incidents.add(l);
            }
            if (Duration.between(c.createdAt(), ds.arrivals().get(c.caseId())).compareTo(Duration.ofMinutes(30)) > 0) late++;
            if (c.description().isEmpty()) empty++;
            if (c.errorCode() == null) noCode++;
        }
        return new HoldoutReport.Dataset(ds.name(), ds.seed(), ds.cases().size(), incidents.size(), incidentCases,
                ds.cases().size() - incidentCases, late, empty, noCode, ds.casesSha256());
    }

    static Map<String, Object> configJson(DetectorConfig cfg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("burstWindow", cfg.burstWindow().toString());
        m.put("minBurst", (long) cfg.minBurst());
        m.put("gap", cfg.gap().toString());
        m.put("maxSpan", cfg.maxSpan().toString());
        m.put("textThreshold", cfg.textThreshold());
        m.put("errorFamilies", new TreeMap<String, Object>(cfg.errorFamilies()));
        m.put("frozenDefault", cfg.equals(DetectorConfig.DEFAULT));
        return m;
    }

    private static String value(String[] args, int i, String flag) {
        if (i >= args.length) usage(flag + " needs a value");
        return args[i];
    }

    private static void usage(String msg) {
        System.err.println(msg);
        System.err.println("usage: HoldoutBenchmark --out <file> [--data <dir>] [--write-data <dir>] [--seed <n>]");
        System.exit(2);
    }
}
