package dev.casesignal.detect;

import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Baseline: cases with the same signature (product + error code + provider when present) that
 * arrive in a burst. Cases without an error code have no signature and are never grouped here.
 */
public final class BaselineDetector implements Detector {
    public static final String NAME = "baseline";
    private final DetectorConfig cfg;

    public BaselineDetector(DetectorConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** Signature without error families. */
    public static String signature(SupportCase c) {
        return signature(c, null);
    }

    /**
     * Grouping key: product, error code (or its family) and provider. Fields are escaped
     * ('\\' -> '\\\\', '|' -> '\\|') so values containing '|' cannot collide. A missing provider is the
     * marker "\\0" and a family is prefixed "\\f"; no escaped value can produce either marker.
     */
    public static String signature(SupportCase c, DetectorConfig cfg) {
        if (c.errorCode() == null) return null;
        String family = cfg == null ? null : cfg.familyOf(c.errorCode());
        String code = family == null ? esc(c.errorCode()) : "\\f" + esc(family);
        return esc(c.product()) + "|" + code + "|" + (c.provider() == null ? "\\0" : esc(c.provider()));
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("|", "\\|");
    }

    /** Cluster under construction; also reused by {@link HybridDetector}. */
    static final class Cluster {
        final String signature;
        final SupportCase first;
        final Instant detectedAt;
        final List<SupportCase> members = new ArrayList<>();
        final Map<String, List<Reason>> reasons = new HashMap<>();
        final Map<String, Double> scores = new HashMap<>();
        Instant last;

        Cluster(String signature, SupportCase first, Instant detectedAt) {
            this.signature = signature;
            this.first = first;
            this.detectedAt = detectedAt;
            this.last = first.createdAt();
        }

        boolean accepts(Instant t, DetectorConfig cfg) {
            return !t.isAfter(last.plus(cfg.gap())) && !t.isAfter(first.createdAt().plus(cfg.maxSpan()));
        }

        void add(SupportCase c, List<Reason> why) {
            add(c, why, 1.0);
        }

        void add(SupportCase c, List<Reason> why, double score) {
            members.add(c);
            reasons.put(c.caseId(), why);
            scores.put(c.caseId(), score);
            if (c.createdAt().isAfter(last)) last = c.createdAt();
        }
    }

    List<Cluster> clusters(Collection<SupportCase> cases) {
        List<Cluster> done = new ArrayList<>();
        Map<String, Cluster> open = new HashMap<>();
        Map<String, Deque<SupportCase>> pending = new HashMap<>();
        for (SupportCase c : Detector.sorted(cases)) {
            String sig = signature(c, cfg);
            if (sig == null) continue;
            Instant t = c.createdAt();
            Cluster cl = open.get(sig);
            if (cl != null && cl.accepts(t, cfg)) {
                cl.add(c, joinReasons(c, cl));
                continue;
            }
            if (cl != null) done.add(open.remove(sig));
            Deque<SupportCase> q = pending.computeIfAbsent(sig, k -> new ArrayDeque<>());
            while (!q.isEmpty() && q.peekFirst().createdAt().isBefore(t.minus(cfg.burstWindow()))) q.pollFirst();
            q.addLast(c);
            if (q.size() >= cfg.minBurst()) {
                Cluster n = new Cluster(sig, q.peekFirst(), t);
                int burst = q.size();
                for (SupportCase m : q) n.add(m, burstReasons(m, burst));
                q.clear();
                open.put(sig, n);
            }
        }
        done.addAll(open.values());
        done.sort((a, b) -> Detector.ORDER.compare(a.first, b.first));
        return done;
    }

    @Override
    public List<Proposal> detect(Collection<SupportCase> cases) {
        return clusters(cases).stream().map(cl -> toProposal(cl, NAME, cfg)).toList();
    }

    /** For a family incident, {@code errorCode} on the proposal is the family name. */
    static Proposal toProposal(Cluster cl, String detector, DetectorConfig cfg) {
        SupportCase f = cl.first;
        List<Proposal.Suggestion> s = cl.members.stream()
                .map(m -> new Proposal.Suggestion(m.caseId(), cl.scores.get(m.caseId()), cl.reasons.get(m.caseId())))
                .toList();
        String family = cfg.familyOf(f.errorCode());
        String code = family == null ? f.errorCode() : family;
        String title = f.product() + " " + code + (f.provider() == null ? "" : " via " + f.provider());
        return new Proposal(detector, cl.signature, title, f.product(), code, f.provider(), f.caseId(),
                f.createdAt(), cl.last, cl.detectedAt, s);
    }

    private List<Reason> signatureReasons(SupportCase c) {
        List<Reason> r = new ArrayList<>();
        r.add(new Reason(Reason.Kind.PRODUCT, "Same product: " + c.product()));
        String family = cfg.familyOf(c.errorCode());
        r.add(new Reason(Reason.Kind.ERROR_CODE, family == null ? "Same error code: " + c.errorCode()
                : "Error code " + c.errorCode() + " is in family " + family + " ("
                        + String.join(", ", cfg.codesIn(family)) + ")"));
        if (c.provider() != null) r.add(new Reason(Reason.Kind.PROVIDER, "Same provider: " + c.provider()));
        return r;
    }

    private List<Reason> burstReasons(SupportCase c, int burst) {
        List<Reason> r = signatureReasons(c);
        r.add(new Reason(Reason.Kind.BURST, burst + " matching cases within " + minutes(cfg.burstWindow())
                + " opened this incident"));
        return r;
    }

    private List<Reason> joinReasons(SupportCase c, Cluster cl) {
        List<Reason> r = signatureReasons(c);
        r.add(new Reason(Reason.Kind.TIME_WINDOW, minutes(Duration.between(cl.last, c.createdAt()))
                + " after the previous matching case (limit " + minutes(cfg.gap()) + "), "
                + minutes(Duration.between(cl.first.createdAt(), c.createdAt())) + " after the first"));
        return r;
    }

    static String minutes(Duration d) {
        return d.toMinutes() + " min";
    }
}
