package dev.casesignal.detect;

import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Text-only comparison: TF-IDF cosine on subject + description, with the same time rules as the
 * baseline. Ignores product, error code and provider entirely.
 */
public final class TextSimilarityDetector implements Detector {
    public static final String NAME = "text";
    private final DetectorConfig cfg;

    public TextSimilarityDetector(DetectorConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String name() {
        return NAME;
    }

    private static final class Cluster {
        final SupportCase first;
        final Instant detectedAt;
        final String title;
        final List<SupportCase> members = new ArrayList<>();
        final Map<String, Double> scores = new HashMap<>();
        final Map<String, List<Reason>> reasons = new HashMap<>();
        final TextVectors.Centroid centroid = new TextVectors.Centroid();
        Instant last;

        Cluster(SupportCase first, Instant detectedAt, String title) {
            this.first = first;
            this.detectedAt = detectedAt;
            this.title = title;
            this.last = first.createdAt();
        }

        boolean accepts(Instant t, DetectorConfig cfg) {
            return !t.isAfter(last.plus(cfg.gap())) && !t.isAfter(first.createdAt().plus(cfg.maxSpan()));
        }
    }

    private record Seen(SupportCase c, Map<String, Double> v) {}

    @Override
    public List<Proposal> detect(Collection<SupportCase> cases) {
        TextVectors tv = new TextVectors();
        List<Cluster> clusters = new ArrayList<>();
        Deque<Seen> recent = new ArrayDeque<>();
        for (SupportCase c : Detector.sorted(cases)) {
            Instant t = c.createdAt();
            Map<String, Double> v = tv.add(c.text());

            Cluster best = null;
            double bestSim = 0;
            for (Cluster cl : clusters) {
                if (!cl.accepts(t, cfg)) continue;
                double sim = TextVectors.cosine(v, cl.centroid.vector());
                if (sim > bestSim) {
                    bestSim = sim;
                    best = cl;
                }
            }
            if (best != null && bestSim >= cfg.textThreshold()) {
                List<Reason> why = new ArrayList<>();
                why.add(textReason(bestSim, best.centroid.sharedTerms(v, 4)));
                why.add(new Reason(Reason.Kind.TIME_WINDOW, BaselineDetector.minutes(Duration.between(best.last, t))
                        + " after the previous linked case, "
                        + BaselineDetector.minutes(Duration.between(best.first.createdAt(), t)) + " after the first"));
                add(best, c, v, bestSim, why);
                continue;
            }

            for (Iterator<Seen> it = recent.iterator(); it.hasNext(); ) {
                if (it.next().c.createdAt().isBefore(t.minus(cfg.burstWindow()))) it.remove();
            }
            List<Seen> neighbours = new ArrayList<>();
            for (Seen s : recent) {
                if (TextVectors.cosine(v, s.v) >= cfg.textThreshold()) neighbours.add(s);
            }
            if (neighbours.size() + 1 >= cfg.minBurst()) {
                TextVectors.Centroid seed = new TextVectors.Centroid();
                neighbours.forEach(s -> seed.add(s.v));
                seed.add(v);
                String title = "Text cluster: " + String.join(" / ", seed.topTerms(3));
                Cluster n = new Cluster(neighbours.get(0).c, t, title);
                int burst = neighbours.size() + 1;
                List<Seen> opening = new ArrayList<>(neighbours);
                opening.add(new Seen(c, v));
                for (Seen s : opening) {
                    double sim = TextVectors.cosine(s.v, seed.vector());
                    List<Reason> why = new ArrayList<>();
                    why.add(textReason(sim, seed.sharedTerms(s.v, 4)));
                    why.add(new Reason(Reason.Kind.BURST, burst + " similar cases within "
                            + BaselineDetector.minutes(cfg.burstWindow()) + " opened this incident"));
                    add(n, s.c, s.v, sim, why);
                }
                recent.removeAll(neighbours);
                clusters.add(n);
            } else {
                recent.addLast(new Seen(c, v));
            }
        }
        return clusters.stream().map(this::toProposal).toList();
    }

    private static void add(Cluster cl, SupportCase c, Map<String, Double> v, double sim, List<Reason> why) {
        cl.members.add(c);
        cl.scores.put(c.caseId(), round(sim));
        cl.reasons.put(c.caseId(), why);
        cl.centroid.add(v);
        if (c.createdAt().isAfter(cl.last)) cl.last = c.createdAt();
    }

    static Reason textReason(double sim, List<String> shared) {
        return new Reason(Reason.Kind.TEXT, String.format(java.util.Locale.ROOT, "Text similarity %.2f; shared terms: %s",
                sim, shared.isEmpty() ? "(none)" : String.join(", ", shared)));
    }

    static double round(double x) {
        return Math.round(x * 1000) / 1000.0;
    }

    private Proposal toProposal(Cluster cl) {
        List<Proposal.Suggestion> s = cl.members.stream()
                .map(m -> new Proposal.Suggestion(m.caseId(), cl.scores.get(m.caseId()), cl.reasons.get(m.caseId())))
                .toList();
        SupportCase f = cl.first;
        return new Proposal(NAME, "text", cl.title, mode(cl.members, SupportCase::product),
                mode(cl.members, SupportCase::errorCode), mode(cl.members, SupportCase::provider), f.caseId(),
                f.createdAt(), cl.last, cl.detectedAt, s);
    }

    /** Most common non-null value; ties broken alphabetically so output is deterministic. */
    static String mode(List<SupportCase> cases, Function<SupportCase, String> f) {
        return cases.stream().map(f).filter(x -> x != null)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
                .entrySet().stream()
                .max(Comparator.<Map.Entry<String, Long>>comparingLong(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .map(Map.Entry::getKey).orElse(null);
    }
}
