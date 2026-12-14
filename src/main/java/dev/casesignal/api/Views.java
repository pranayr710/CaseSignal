package dev.casesignal.api;

import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.model.CaseLink;
import dev.casesignal.model.FollowUp;
import dev.casesignal.model.Incident;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** JSON shapes from the API contract. Call these under the engine lock (engine.read). */
public final class Views {
    private Views() {}

    public static Map<String, Object> summary(Incident i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("incidentId", i.incidentId);
        m.put("detector", i.detector);
        m.put("title", i.title);
        m.put("product", i.product);
        m.put("errorCode", i.errorCode);
        m.put("provider", i.provider);
        m.put("status", i.status.name());
        m.put("mergedInto", i.mergedInto);
        m.put("mergedBy", i.mergedBy);
        m.put("mergedAt", i.mergedAt == null ? null : i.mergedAt.toString());
        m.put("firstSeen", i.firstSeen.toString());
        m.put("lastSeen", i.lastSeen.toString());
        m.put("detectedAt", i.detectedAt.toString());
        m.put("resolvedAt", i.resolvedAt == null ? null : i.resolvedAt.toString());
        m.put("resolvedBy", i.resolvedBy);
        m.put("suggested", i.count(CaseLink.Status.SUGGESTED));
        m.put("confirmed", i.count(CaseLink.Status.CONFIRMED));
        m.put("rejected", i.count(CaseLink.Status.REJECTED));
        return m;
    }

    public static Map<String, Object> detail(CaseSignalEngine engine, Incident i) {
        Map<String, Object> m = summary(i);
        List<Object> links = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        List<String> individual = new ArrayList<>();
        for (CaseLink l : i.links.values()) {
            Map<String, Object> lm = link(l);
            lm.put("revision",engine.revision(l.caseId));
            engine.findCase(l.caseId).ifPresent(c -> lm.put("case", c.toJson()));
            links.add(lm);
            if (l.status == CaseLink.Status.SUGGESTED) pending.add(l.caseId);
            if (l.status == CaseLink.Status.REJECTED) individual.add(l.caseId);
        }
        m.put("links", links);
        m.put("pendingReview", pending);
        m.put("needsIndividualAttention", individual);
        m.put("followUps", engine.followUpsFor(i.incidentId).stream().map(Views::followUp).toList());
        return m;
    }

    public static Map<String, Object> link(CaseLink l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("incidentId", l.incidentId);
        m.put("caseId", l.caseId);
        m.put("customerId", l.customerId);
        m.put("status", l.status.name());
        m.put("score", l.score);
        m.put("reasons", l.reasons.stream().map(Reason::toJson).toList());
        m.put("decidedBy", l.decidedBy);
        m.put("decidedAt", l.decidedAt == null ? null : l.decidedAt.toString());
        m.put("note", l.note);
        m.put("needsReview",l.needsReview);
        m.put("reviewReason",l.reviewReason);
        m.put("unlinked",l.unlinked);
        m.put("mergedFrom",l.mergedFrom);
        return m;
    }

    public static Map<String, Object> followUp(FollowUp f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("followUpId", f.followUpId);
        m.put("incidentId", f.incidentId);
        m.put("customerId", f.customerId);
        m.put("caseIds", List.copyOf(f.caseIds));
        m.put("status", f.status.name());
        m.put("createdAt", f.createdAt.toString());
        m.put("completedBy", f.completedBy);
        m.put("completedAt", f.completedAt == null ? null : f.completedAt.toString());
        return m;
    }

    public static Map<String, Object> timeline(CaseSignalEngine engine, int bucketMinutes) {
        List<SupportCase> cases = engine.cases();
        Map<String, String> linked = engine.caseToIncident();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bucketMinutes", bucketMinutes);
        List<Object> buckets = new ArrayList<>();
        out.put("buckets", buckets);
        if (cases.isEmpty()) return out;
        long size = Duration.ofMinutes(bucketMinutes).toSeconds();
        long span = Math.max(0,cases.get(cases.size()-1).createdAt().getEpochSecond() - cases.get(0).createdAt().getEpochSecond());
        if (span / size > 1000) size = ((span / 1000 + 59) / 60) * 60;
        out.put("bucketMinutes",size / 60);
        long first = Math.floorDiv(cases.get(0).createdAt().getEpochSecond(), size) * size;
        long last = cases.get(cases.size() - 1).createdAt().getEpochSecond();
        TreeMap<Long, List<SupportCase>> byBucket = new TreeMap<>();
        for (SupportCase c : cases) {
            long b = Math.floorDiv(c.createdAt().getEpochSecond(), size) * size;
            byBucket.computeIfAbsent(b, k -> new ArrayList<>()).add(c);
        }
        for (long b = first; b <= last; b += size) {
            List<SupportCase> in = byBucket.getOrDefault(b, List.of());
            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("start", Instant.ofEpochSecond(b).toString());
            bm.put("total", in.size());
            Map<String, Object> byIncident = new TreeMap<>();
            int unlinked = 0;
            for (SupportCase c : in) {
                String inc = linked.get(c.caseId());
                if (inc == null) unlinked++;
                else byIncident.merge(inc, 1, (x, y) -> (Integer) x + (Integer) y);
            }
            bm.put("byIncident", byIncident);
            bm.put("unlinked", unlinked);
            buckets.add(bm);
        }
        return out;
    }
}
