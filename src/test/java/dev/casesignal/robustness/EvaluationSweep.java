package dev.casesignal.robustness;

import dev.casesignal.data.*;
import dev.casesignal.detect.*;
import dev.casesignal.model.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Reproducible synthetic sensitivity report. Labels are read only after detection. */
public final class EvaluationSweep {
    private EvaluationSweep() { }

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length == 0 ? "eval/sensitivity.csv" : args[0]);
        List<String> rows = new ArrayList<>();
        rows.add("seed,threshold,detector,cases,positives,negatives,proposals,proposedCases,tp,fp,fn,tn,precision,recall,falsePositiveRate,detectionDelayMinutes");
        for (int seed = 0; seed < 20; seed++) {
            Dataset dataset = DatasetGenerator.generate(seed);
            for (double threshold : new double[]{.2, .35, .5}) {
                DetectorConfig defaults = DetectorConfig.DEFAULT;
                DetectorConfig config = new DetectorConfig(defaults.burstWindow(), defaults.minBurst(),
                        defaults.gap(), defaults.maxSpan(), threshold);
                for (String name : Detector.NAMES) {
                    Detector detector = Detector.byName(name, config);
                    List<Proposal> proposals = detector.detect(dataset.cases());
                    Set<String> proposed = new HashSet<>();
                    proposals.forEach(p -> p.suggestions().forEach(s -> proposed.add(s.caseId())));
                    int tp = 0, fp = 0, fn = 0, tn = 0;
                    Instant firstPositive = null;
                    for (SupportCase support : dataset.cases()) {
                        boolean positive = Dataset.OUTAGE_LABEL.equals(dataset.labels().get(support.caseId()));
                        if (positive && (firstPositive == null || support.createdAt().isBefore(firstPositive))) {
                            firstPositive = support.createdAt();
                        }
                        if (positive && proposed.contains(support.caseId())) tp++;
                        else if (!positive && proposed.contains(support.caseId())) fp++;
                        else if (positive) fn++;
                        else tn++;
                    }
                    Instant detected = null;
                    for (Proposal proposal : proposals) {
                        long positives = proposal.suggestions().stream().filter(s -> Dataset.OUTAGE_LABEL.equals(
                                dataset.labels().get(s.caseId()))).count();
                        if (positives * 2 <= proposal.suggestions().size()) continue;
                        if (detected == null || proposal.detectedAt().isBefore(detected)) detected = proposal.detectedAt();
                    }
                    String delay = detected == null || firstPositive == null ? "" : String.format(Locale.ROOT,
                            "%.3f", Duration.between(firstPositive, detected).toMillis() / 60000.0);
                    rows.add(String.join(",", String.valueOf(seed), String.valueOf(threshold), name,
                            String.valueOf(dataset.cases().size()), String.valueOf(tp + fn), String.valueOf(fp + tn),
                            String.valueOf(proposals.size()), String.valueOf(proposed.size()), String.valueOf(tp),
                            String.valueOf(fp), String.valueOf(fn), String.valueOf(tn), ratio(tp, tp + fp),
                            ratio(tp, tp + fn), ratio(fp, fp + tn), delay));
                }
            }
        }
        if (out.toAbsolutePath().getParent() != null) Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, rows, StandardCharsets.UTF_8);
        System.out.println("Wrote " + (rows.size() - 1) + " measurements to " + out);
    }

    private static String ratio(int numerator, int denominator) {
        return denominator == 0 ? "" : String.format(Locale.ROOT, "%.6f", numerator / (double) denominator);
    }
}
