package dev.casesignal.detect;

import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Live default. Incidents come only from baseline signature bursts (explainable, conservative).
 * A case that has <em>no</em> error code is added when it has the same product (and provider, when
 * both are known), falls inside the incident's time window and its text is similar to the
 * incident's cases seen so far. Cases with a different explicit error code are never pulled in
 * (codes in the same configured error family are already grouped by the baseline).
 */
public final class HybridDetector implements Detector {
    public static final String NAME = "hybrid";
    private final DetectorConfig cfg;

    public HybridDetector(DetectorConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Proposal> detect(Collection<SupportCase> cases) {
        List<SupportCase> sorted = Detector.sorted(cases);
        List<BaselineDetector.Cluster> clusters = new BaselineDetector(cfg).clusters(sorted);

        TextVectors tv = new TextVectors();
        Map<String, Map<String, Double>> vec = new HashMap<>();
        for (SupportCase c : sorted) vec.put(c.caseId(), tv.add(c.text()));

        Set<String> clustered = new HashSet<>();
        clusters.forEach(cl -> cl.members.forEach(m -> clustered.add(m.caseId())));
        // Snapshot baseline members so text-attached cases do not influence later matches.
        Map<BaselineDetector.Cluster, List<SupportCase>> core = new HashMap<>();
        clusters.forEach(cl -> core.put(cl, List.copyOf(cl.members)));

        for (SupportCase c : sorted) {
            if (c.errorCode() != null || clustered.contains(c.caseId())) continue;
            Instant t = c.createdAt();
            BaselineDetector.Cluster best = null;
            double bestSim = 0;
            Instant bestLast = null;
            for (BaselineDetector.Cluster cl : clusters) {
                if (!cl.first.product().equals(c.product())) continue;
                if (c.provider() != null && cl.first.provider() != null && !c.provider().equals(cl.first.provider())) {
                    continue;
                }
                if (t.isBefore(cl.first.createdAt()) || t.isAfter(cl.first.createdAt().plus(cfg.maxSpan()))) continue;
                // Only cases up to now (or up to detection, when it fires later) are known at time t.
                Instant horizon = t.isAfter(cl.detectedAt) ? t : cl.detectedAt;
                TextVectors.Centroid centroid = new TextVectors.Centroid();
                Instant last = null;
                for (SupportCase m : core.get(cl)) {
                    if (m.createdAt().isAfter(horizon)) continue;
                    centroid.add(vec.get(m.caseId()));
                    if (last == null || m.createdAt().isAfter(last)) last = m.createdAt();
                }
                if (last == null || t.isAfter(last.plus(cfg.gap()))) continue;
                double sim = TextVectors.cosine(vec.get(c.caseId()), centroid.vector());
                if (sim > bestSim) {
                    bestSim = sim;
                    best = cl;
                    bestLast = last;
                }
            }
            if (best == null || bestSim < cfg.textThreshold()) continue;
            TextVectors.Centroid centroid = new TextVectors.Centroid();
            core.get(best).forEach(m -> centroid.add(vec.get(m.caseId())));
            List<Reason> why = new ArrayList<>();
            why.add(new Reason(Reason.Kind.PRODUCT, "Same product: " + c.product()));
            why.add(new Reason(Reason.Kind.ERROR_CODE, "No error code reported; matched on text instead"));
            if (c.provider() != null && best.first.provider() != null) {
                why.add(new Reason(Reason.Kind.PROVIDER, "Same provider: " + c.provider()));
            }
            why.add(TextSimilarityDetector.textReason(bestSim, centroid.sharedTerms(vec.get(c.caseId()), 4)));
            Duration sincePrev = Duration.between(bestLast, t);
            why.add(new Reason(Reason.Kind.TIME_WINDOW, (sincePrev.isNegative()
                    ? "During the incident window, "
                    : BaselineDetector.minutes(sincePrev) + " after the previous matching case, ")
                    + BaselineDetector.minutes(Duration.between(best.first.createdAt(), t)) + " after the first"));
            Instant keepLast = best.last;
            best.add(c, why, TextSimilarityDetector.round(bestSim));
            best.last = keepLast; // text matches do not extend the signature window
            clustered.add(c.caseId());
        }

        List<Proposal> out = new ArrayList<>();
        for (BaselineDetector.Cluster cl : clusters) {
            cl.members.sort(Detector.ORDER);
            out.add(BaselineDetector.toProposal(cl, NAME, cfg));
        }
        return out;
    }
}
