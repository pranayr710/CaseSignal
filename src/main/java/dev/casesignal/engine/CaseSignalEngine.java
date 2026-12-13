package dev.casesignal.engine;

import dev.casesignal.detect.Detector;
import dev.casesignal.model.CaseLink;
import dev.casesignal.model.FollowUp;
import dev.casesignal.model.Incident;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;
import dev.casesignal.store.EventLog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Single writer over the event log. Every state change is an event with a natural idempotency
 * key, appended (and fsynced) before the in-memory state changes, so replaying the same input or
 * retrying the same request never duplicates incidents, links or follow-ups, and a restart
 * rebuilds exactly the same state from the log.
 */
public final class CaseSignalEngine {
    static final String CASE_INGESTED = "CASE_INGESTED";
    static final String INCIDENT_PROPOSED = "INCIDENT_PROPOSED";
    static final String LINK_SUGGESTED = "LINK_SUGGESTED";
    static final String LINK_DECIDED = "LINK_DECIDED";
    static final String INCIDENT_RESOLVED = "INCIDENT_RESOLVED";
    static final String FOLLOWUP_CREATED = "FOLLOWUP_CREATED";
    static final String FOLLOWUP_CASE_ADDED = "FOLLOWUP_CASE_ADDED";
    static final String FOLLOWUP_COMPLETED = "FOLLOWUP_COMPLETED";

    private final EventLog log;
    private final Detector detector;
    private final Clock clock;

    private final Map<String, SupportCase> cases = new LinkedHashMap<>();
    private final Map<String, Incident> incidents = new LinkedHashMap<>();
    private final Map<String, FollowUp> followUps = new LinkedHashMap<>();

    public CaseSignalEngine(EventLog log, Detector detector, Clock clock) {
        this.log = log;
        this.detector = detector;
        this.clock = clock;
        for (EventLog.Event e : log.events()) apply(e);
    }

    public String detectorName() {
        return detector.name();
    }

    // ---------------------------------------------------------------- commands

    public synchronized IngestResult ingest(List<SupportCase> batch) {
        int ingested = 0, duplicates = 0, conflicts = 0;
        for (SupportCase c : batch) {
            SupportCase existing = cases.get(c.caseId());
            if (existing != null) {
                if (existing.equals(c)) duplicates++;
                else conflicts++;
                continue;
            }
            if (append(CASE_INGESTED, "case:" + c.caseId(), c.toJson())) ingested++;
        }
        // Detect even when nothing new arrived: a retry after a crash between storing cases and
        // storing proposals finishes the interrupted work. Keys make this a no-op otherwise.
        int[] counts = batch.isEmpty() ? new int[] {0, 0} : detect();
        return new IngestResult(batch.size(), ingested, duplicates, conflicts, counts[0], counts[1], 0);
    }

    public synchronized CaseLink decide(String incidentId, String caseId, CaseLink.Status decision, String agent,
                                        String note) {
        if (decision == CaseLink.Status.SUGGESTED) throw EngineException.badRequest("decision must be CONFIRMED or REJECTED");
        agent = agent(agent);
        if (note != null && note.length() > 1000) throw EngineException.badRequest("note exceeds 1000 characters");
        Incident inc = incident(incidentId);
        CaseLink link = inc.links.get(caseId);
        if (link == null) throw EngineException.notFound("link " + incidentId + "/" + caseId);
        if (link.status == decision) {
            // A retried late confirmation repairs a follow-up a crash may have interrupted (idempotent).
            if (decision == CaseLink.Status.CONFIRMED && inc.status == Incident.Status.RESOLVED) ensureFollowUp(inc, link);
            return link;
        }
        if (link.status != CaseLink.Status.SUGGESTED) {
            throw EngineException.conflict("case " + caseId + " was already " + link.status + " by " + link.decidedBy);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("incidentId", incidentId);
        d.put("caseId", caseId);
        d.put("decision", decision.name());
        d.put("agent", agent);
        d.put("note", note);
        append(LINK_DECIDED, "decide:" + incidentId + ":" + caseId, d);
        if (decision == CaseLink.Status.CONFIRMED && inc.status == Incident.Status.RESOLVED) {
            ensureFollowUp(inc, link);
        }
        return link;
    }

    public synchronized Incident resolve(String incidentId, String agent) {
        agent = agent(agent);
        Incident inc = incident(incidentId);
        if (inc.status != Incident.Status.RESOLVED) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("incidentId", incidentId);
            d.put("agent", agent);
            append(INCIDENT_RESOLVED, "resolve:" + incidentId, d);
        }
        // Also on a repeat: repairs follow-ups if a crash interrupted them; idempotent otherwise.
        for (CaseLink l : List.copyOf(inc.links.values())) {
            if (l.status == CaseLink.Status.CONFIRMED) ensureFollowUp(inc, l);
        }
        return inc;
    }

    public synchronized FollowUp completeFollowUp(String followUpId, String agent) {
        agent = agent(agent);
        FollowUp f = followUps.get(followUpId);
        if (f == null) throw EngineException.notFound("follow-up " + followUpId);
        if (f.status == FollowUp.Status.DONE) return f;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("followUpId", followUpId);
        d.put("agent", agent);
        append(FOLLOWUP_COMPLETED, "followup-done:" + followUpId, d);
        return f;
    }

    // ---------------------------------------------------------------- queries

    public synchronized List<SupportCase> cases() {
        return cases.values().stream().sorted(Detector.ORDER).toList();
    }

    public synchronized Optional<SupportCase> findCase(String caseId) {
        return Optional.ofNullable(cases.get(caseId));
    }

    public synchronized List<Incident> incidents() {
        return incidents.values().stream()
                .sorted(Comparator.comparing((Incident i) -> i.firstSeen).thenComparing(i -> i.incidentId)).toList();
    }

    public synchronized Incident incident(String incidentId) {
        Incident inc = incidents.get(incidentId);
        if (inc == null) throw EngineException.notFound("incident " + incidentId);
        return inc;
    }

    public synchronized List<FollowUp> followUps(FollowUp.Status status) {
        return followUps.values().stream().filter(f -> status == null || f.status == status).toList();
    }

    public synchronized List<FollowUp> followUpsFor(String incidentId) {
        return followUps.values().stream().filter(f -> f.incidentId.equals(incidentId)).toList();
    }

    public synchronized int eventCount() {
        return log.size();
    }

    /** Runs {@code action} under the engine lock so a reader sees one consistent state. */
    public synchronized <T> T read(java.util.function.Supplier<T> action) {
        return action.get();
    }

    // ---------------------------------------------------------------- detection

    /** Returns {newIncidents, newSuggestions}. */
    private int[] detect() {
        // Every case reviewed under (or suggested for) a resolved incident is settled: confirmed ones
        // stay with it, rejected ones stay individual work and must not seed a new incident on
        // replay. Only genuinely new cases can form a new burst.
        java.util.Set<String> settled = new java.util.HashSet<>();
        for (Incident inc : incidents.values()) {
            if (inc.status == Incident.Status.RESOLVED) settled.addAll(inc.links.keySet());
        }
        List<SupportCase> input = cases.values().stream().filter(c -> !settled.contains(c.caseId())).toList();
        int newIncidents = 0, newSuggestions = 0;
        for (Proposal p : detector.detect(input)) {
            Incident inc = matchExisting(p);
            if (inc == null) {
                String key = "incident:" + p.detector() + ":" + p.signature() + ":" + p.firstCaseId();
                String id = "INC-" + shortHash(key);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("incidentId", id);
                d.put("detector", p.detector());
                d.put("signature", p.signature());
                d.put("title", p.title());
                d.put("product", p.product());
                d.put("errorCode", p.errorCode());
                d.put("provider", p.provider());
                d.put("firstSeen", p.firstSeen().toString());
                d.put("lastSeen", p.lastSeen().toString());
                d.put("detectedAt", p.detectedAt().toString());
                if (append(INCIDENT_PROPOSED, key, d)) newIncidents++;
                inc = incidents.get(id);
                if (inc == null) continue; // key existed under a different id mapping; nothing to attach to
            }
            if (inc.status == Incident.Status.RESOLVED) continue;
            for (Proposal.Suggestion s : p.suggestions()) {
                if (inc.links.containsKey(s.caseId()) || linkedElsewhere(s.caseId(), inc.incidentId)) continue;
                SupportCase c = cases.get(s.caseId());
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("incidentId", inc.incidentId);
                d.put("caseId", s.caseId());
                d.put("customerId", c.customerId());
                d.put("createdAt", c.createdAt().toString());
                d.put("score", s.score());
                d.put("reasons", s.reasons().stream().map(Reason::toJson).toList());
                if (append(LINK_SUGGESTED, "suggest:" + inc.incidentId + ":" + s.caseId(), d)) newSuggestions++;
            }
        }
        return new int[] {newIncidents, newSuggestions};
    }

    /** Existing incident of the same detector sharing any suggested case, so ids stay stable. */
    private Incident matchExisting(Proposal p) {
        String key = "incident:" + p.detector() + ":" + p.signature() + ":" + p.firstCaseId();
        Incident direct = incidents.get("INC-" + shortHash(key));
        if (direct != null) return direct;
        java.util.Set<String> ids = new java.util.HashSet<>();
        p.suggestions().forEach(s -> ids.add(s.caseId()));
        return incidents().stream()
                .filter(i -> i.status == Incident.Status.OPEN)
                .filter(i -> i.detector.equals(p.detector()) && i.signature.equals(p.signature()))
                .filter(i -> i.links.values().stream()
                        .anyMatch(l -> l.status != CaseLink.Status.REJECTED && ids.contains(l.caseId)))
                .findFirst().orElse(null);
    }

    private boolean linkedElsewhere(String caseId, String incidentId) {
        for (Incident i : incidents.values()) {
            if (i.incidentId.equals(incidentId)) continue;
            CaseLink l = i.links.get(caseId);
            if (l != null && l.status != CaseLink.Status.REJECTED) return true;
        }
        return false;
    }

    private void ensureFollowUp(Incident inc, CaseLink link) {
        String fuId = FollowUp.id(inc.incidentId, link.customerId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("followUpId", fuId);
        d.put("incidentId", inc.incidentId);
        d.put("customerId", link.customerId);
        append(FOLLOWUP_CREATED, "followup:" + inc.incidentId + ":" + link.customerId, d);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("followUpId", fuId);
        c.put("caseId", link.caseId);
        append(FOLLOWUP_CASE_ADDED, "followup-case:" + fuId + ":" + link.caseId, c);
    }

    // ---------------------------------------------------------------- event application

    private boolean append(String type, String key, Map<String, Object> data) {
        EventLog.Event e = log.append(type, key, clock.instant(), data);
        if (e == null) return false;
        apply(e);
        return true;
    }

    private void apply(EventLog.Event e) {
        Map<String, Object> d = e.data();
        switch (e.type()) {
            case CASE_INGESTED -> {
                SupportCase c = SupportCase.fromJson(d);
                cases.put(c.caseId(), c);
            }
            case INCIDENT_PROPOSED -> {
                Incident inc = new Incident(s(d, "incidentId"), s(d, "detector"), s(d, "signature"), s(d, "title"),
                        s(d, "product"), s(d, "errorCode"), s(d, "provider"), Instant.parse(s(d, "firstSeen")),
                        Instant.parse(s(d, "lastSeen")), Instant.parse(s(d, "detectedAt")));
                incidents.put(inc.incidentId, inc);
            }
            case LINK_SUGGESTED -> {
                Incident inc = incidents.get(s(d, "incidentId"));
                CaseLink l = new CaseLink(inc.incidentId, s(d, "caseId"), s(d, "customerId"),
                        ((Number) d.get("score")).doubleValue(), Reason.listFromJson(d.get("reasons")));
                inc.links.put(l.caseId, l);
                Instant at = Instant.parse(s(d, "createdAt"));
                if (at.isBefore(inc.firstSeen)) inc.firstSeen = at;
                if (at.isAfter(inc.lastSeen)) inc.lastSeen = at;
            }
            case LINK_DECIDED -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.status = CaseLink.Status.valueOf(s(d, "decision"));
                l.decidedBy = s(d, "agent");
                l.decidedAt = e.at();
                l.note = s(d, "note");
            }
            case INCIDENT_RESOLVED -> {
                Incident inc = incidents.get(s(d, "incidentId"));
                inc.status = Incident.Status.RESOLVED;
                inc.resolvedAt = e.at();
                inc.resolvedBy = s(d, "agent");
            }
            case FOLLOWUP_CREATED -> {
                FollowUp f = new FollowUp(s(d, "incidentId"), s(d, "customerId"), e.at());
                followUps.put(f.followUpId, f);
            }
            case FOLLOWUP_CASE_ADDED -> followUps.get(s(d, "followUpId")).caseIds.add(s(d, "caseId"));
            case FOLLOWUP_COMPLETED -> {
                FollowUp f = followUps.get(s(d, "followUpId"));
                f.status = FollowUp.Status.DONE;
                f.completedBy = s(d, "agent");
                f.completedAt = e.at();
            }
            default -> throw new IllegalStateException("unknown event type " + e.type() + " (seq " + e.seq() + ")");
        }
    }

    private static String s(Map<String, Object> d, String k) {
        return (String) d.get(k);
    }

    private static String agent(String agent) {
        if (agent == null || agent.isBlank()) throw EngineException.badRequest("agent is required");
        agent = agent.strip();
        if (agent.length() > 100) throw EngineException.badRequest("agent exceeds 100 characters");
        return agent;
    }

    static String shortHash(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 5).toUpperCase(java.util.Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** All cases the engine knows, for evaluation and the console. */
    public synchronized Collection<SupportCase> allCases() {
        return List.copyOf(cases.values());
    }

    /** Case ids linked (not rejected) to any incident, for the timeline. */
    public synchronized Map<String, String> caseToIncident() {
        Map<String, String> m = new LinkedHashMap<>();
        for (Incident i : incidents()) {
            for (CaseLink l : i.links.values()) {
                if (l.status != CaseLink.Status.REJECTED) m.putIfAbsent(l.caseId, i.incidentId);
            }
        }
        return m;
    }
}
