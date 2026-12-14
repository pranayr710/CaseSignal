package dev.casesignal.engine;

import dev.casesignal.detect.Detector;
import dev.casesignal.model.CaseLink;
import dev.casesignal.model.FollowUp;
import dev.casesignal.model.Incident;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;
import dev.casesignal.store.EventLog;
import dev.casesignal.store.EventStore;
import dev.casesignal.store.StoreConflictException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Command and query engine over an {@link EventStore}. Every state change is an event with a
 * natural idempotency key, so replaying the same input or retrying the same request never
 * duplicates incidents, links or follow-ups, and reopening the store rebuilds exactly the same state.
 *
 * <p>Each command runs in one store transaction: either all of its events are stored or none. If a
 * command fails after appending, in-memory state is rebuilt from the store; if another writer
 * committed first ({@link StoreConflictException}) the command is retried on fresh state. Queries
 * first load events committed by other engines on the same store, so independently opened engines
 * converge. The {@code agent} argument is recorded verbatim as the actor: callers in secure mode
 * must pass the authenticated principal, never a client-supplied field.
 */
public final class CaseSignalEngine {

    /**
     * Outcome of {@link #revise}.
     *
     * @param changedFields  fields that differ from the previous revision (empty when nothing changed)
     * @param withdrawnFrom  incidents whose pending suggestion for this case was withdrawn
     * @param flaggedIn      incidents whose confirmed link was flagged for review
     * @param newSuggestions suggestions created by detection after the revision (0 on an idempotent retry)
     */
    public record RevisionResult(SupportCase current, int revision, List<String> changedFields,
                                 List<String> withdrawnFrom, List<String> flaggedIn, int newSuggestions) {
        public RevisionResult {
            changedFields = List.copyOf(changedFields);
            withdrawnFrom = List.copyOf(withdrawnFrom);
            flaggedIn = List.copyOf(flaggedIn);
        }
    }
    static final String CASE_INGESTED = "CASE_INGESTED";
    static final String CASE_REVISED = "CASE_REVISED";
    static final String INCIDENT_PROPOSED = "INCIDENT_PROPOSED";
    static final String LINK_SUGGESTED = "LINK_SUGGESTED";
    static final String LINK_DECIDED = "LINK_DECIDED";
    static final String LINK_REVIEWED = "LINK_REVIEWED";
    static final String LINK_FLAGGED = "LINK_FLAGGED";
    static final String LINK_WITHDRAWN = "LINK_WITHDRAWN";
    static final String LINK_REVIEW_ACKNOWLEDGED = "LINK_REVIEW_ACKNOWLEDGED";
    static final String LINK_UNLINKED = "LINK_UNLINKED";
    static final String INCIDENT_MERGED = "INCIDENT_MERGED";
    static final String INCIDENT_RESOLVED = "INCIDENT_RESOLVED";
    static final String FOLLOWUP_CREATED = "FOLLOWUP_CREATED";
    static final String FOLLOWUP_CASE_ADDED = "FOLLOWUP_CASE_ADDED";
    static final String FOLLOWUP_COMPLETED = "FOLLOWUP_COMPLETED";

    /** Actor recorded for automatic merges of duplicate, undecided incidents. */
    public static final String RECONCILE_ACTOR = "system:reconcile";
    private static final int MAX_ATTEMPTS = 5;
    private static final Set<String> GROUPING_FIELDS = Set.of("product", "errorCode", "provider");

    private final EventStore store;
    private final Detector detector;
    private final Clock clock;

    private final Map<String, SupportCase> cases = new LinkedHashMap<>();
    /** Every revision of every case, oldest first; revision n is element n-1. */
    private final Map<String, List<SupportCase>> history = new HashMap<>();
    private final Map<String, RevisionResult> lastRevision = new HashMap<>();
    private final Map<String, Incident> incidents = new LinkedHashMap<>();
    private final Map<String, FollowUp> followUps = new LinkedHashMap<>();
    private long appliedSeq;
    private boolean dirty;

    public CaseSignalEngine(EventStore store, Detector detector, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.detector = Objects.requireNonNull(detector, "detector");
        this.clock = Objects.requireNonNull(clock, "clock");
        catchUp();
    }

    public String detectorName() {
        return detector.name();
    }

    public String tenantId() {
        return store.tenantId();
    }

    // ---------------------------------------------------------------- transaction plumbing

    private <T> T command(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            dirty = false;
            try {
                return store.transaction(() -> {
                    catchUp();
                    return work.get();
                });
            } catch (StoreConflictException e) {
                rebuild();
                if (attempt >= MAX_ATTEMPTS) {
                    throw new EngineException(409, "write_conflict", "concurrent writes kept conflicting; retry later");
                }
            } catch (RuntimeException | Error e) {
                if (dirty) rebuild();
                throw e;
            }
        }
    }

    /** Applies committed events this engine has not seen yet (its own or other writers'). */
    private void catchUp() {
        if (store.size() == appliedSeq) return;
        List<EventLog.Event> all = store.events();
        for (int i = (int) appliedSeq; i < all.size(); i++) apply(all.get(i));
    }

    private void sync() {
        store.refresh();
        catchUp();
    }

    /** Drops in-memory state and replays the store, e.g. after a rolled-back command. */
    private void rebuild() {
        cases.clear();
        history.clear();
        lastRevision.clear();
        incidents.clear();
        followUps.clear();
        appliedSeq = 0;
        dirty = false;
        catchUp();
    }

    private boolean append(String type, String key, Map<String, Object> data) {
        EventLog.Event e = store.append(type, key, clock.instant(), data);
        if (e == null) return false;
        dirty = true;
        apply(e);
        return true;
    }

    // ---------------------------------------------------------------- commands

    public synchronized IngestResult ingest(List<SupportCase> batch) {
        Objects.requireNonNull(batch, "batch");
        return command(() -> {
            int ingested = 0, duplicates = 0, conflicts = 0;
            for (SupportCase c : batch) {
                List<SupportCase> past = history.get(c.caseId());
                if (past != null) {
                    // Equal to any earlier revision (e.g. replaying the original feed) is a duplicate.
                    if (past.contains(c)) duplicates++;
                    else conflicts++;
                    continue;
                }
                if (append(CASE_INGESTED, "case:" + c.caseId(), c.toJson())) ingested++;
            }
            // Detect even when nothing new arrived: a retry after a crash between storing cases and
            // storing proposals finishes the interrupted work. Keys make this a no-op otherwise.
            int[] counts = batch.isEmpty() ? new int[] {0, 0} : detect();
            return new IngestResult(batch.size(), ingested, duplicates, conflicts, counts[0], counts[1], 0);
        });
    }

    /**
     * Records a human decision. The first decision wins; repeating it is a no-op and a contradicting
     * one is a 409 — except on a link flagged {@code needsReview} after a case revision, which may be
     * decided once more (confirming again clears the flag). Follow-ups are never removed.
     */
    public synchronized CaseLink decide(String incidentId, String caseId, CaseLink.Status decision, String agent,
                                        String note) {
        return decide(incidentId,caseId,decision,agent,note,null);
    }

    public synchronized CaseLink decide(String incidentId,String caseId,CaseLink.Status decision,String agent,String note,Integer expectedRevision) {
        if (decision != CaseLink.Status.CONFIRMED && decision != CaseLink.Status.REJECTED) {
            throw EngineException.badRequest("decision must be CONFIRMED or REJECTED");
        }
        String actor = agent(agent);
        note(note);
        return command(() -> {
            Incident inc = commandable(incidentId);
            if(expectedRevision!=null && expectedRevision!=revisionOf(caseId))throw EngineException.conflict("Case evidence changed; refresh and review the current revision");
            CaseLink link = inc.links.get(caseId);
            if (link == null) throw EngineException.notFound("link " + incidentId + "/" + caseId);
            if (link.status == CaseLink.Status.WITHDRAWN) {
                throw EngineException.conflict("the suggestion for case " + caseId + " was withdrawn after a revision");
            }
            if (link.needsReview && link.status != CaseLink.Status.SUGGESTED) {
                Map<String, Object> d = decisionData(incidentId, caseId, decision, actor, note);
                d.put("revision", revisionOf(caseId));
                append(LINK_REVIEWED, "review:" + incidentId + ":" + caseId + ":r" + revisionOf(caseId), d);
            } else if (link.status == decision) {
                // Repeat: fall through so a retried late confirmation repairs an interrupted follow-up.
            } else if (link.status != CaseLink.Status.SUGGESTED) {
                throw EngineException.conflict("case " + caseId + " was already " + link.status + " by " + link.decidedBy);
            } else {
                append(LINK_DECIDED, "decide:" + incidentId + ":" + caseId,
                        decisionData(incidentId, caseId, decision, actor, note));
            }
            if (link.status == CaseLink.Status.CONFIRMED && inc.status == Incident.Status.RESOLVED) {
                ensureFollowUp(inc, link);
            }
            return link;
        });
    }

    public synchronized Incident resolve(String incidentId, String agent) {
        String actor = agent(agent);
        return command(() -> {
            Incident inc = incident0(incidentId);
            if (inc.status == Incident.Status.MERGED) throw merged(inc);
            if (inc.status != Incident.Status.RESOLVED) {
                List<String> flagged = inc.links.values().stream().filter(l -> l.needsReview).map(l -> l.caseId).toList();
                if (!flagged.isEmpty()) {
                    throw new EngineException(409, "review_required", "links need review after case revisions: "
                            + String.join(", ", flagged) + " (acknowledge, re-decide or unlink them first)");
                }
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("incidentId", incidentId);
                d.put("agent", actor);
                append(INCIDENT_RESOLVED, "resolve:" + incidentId, d);
            }
            // Also on a repeat: repairs follow-ups if a crash interrupted them; idempotent otherwise.
            for (CaseLink l : List.copyOf(inc.links.values())) {
                if (l.status == CaseLink.Status.CONFIRMED) ensureFollowUp(inc, l);
            }
            return inc;
        });
    }

    public synchronized FollowUp completeFollowUp(String followUpId, String agent) {
        String actor = agent(agent);
        return command(() -> {
            FollowUp f = followUps.get(followUpId);
            if (f == null) throw EngineException.notFound("follow-up " + followUpId);
            if (f.status == FollowUp.Status.DONE) return f;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("followUpId", followUpId);
            d.put("agent", actor);
            append(FOLLOWUP_COMPLETED, "followup-done:" + followUpId, d);
            return f;
        });
    }

    /**
     * Keeps a flagged decision as it is and clears {@code needsReview}. {@code expectedRevision} is
     * the case revision the reviewer looked at; if the case changed since, 409 stale_revision.
     * Acknowledging a link that is not flagged is a no-op.
     */
    public synchronized CaseLink acknowledgeReview(String incidentId, String caseId, int expectedRevision,
                                                   String agent, String note) {
        String actor = agent(agent);
        note(note);
        return command(() -> {
            Incident inc = commandable(incidentId);
            CaseLink link = inc.links.get(caseId);
            if (link == null) throw EngineException.notFound("link " + incidentId + "/" + caseId);
            int rev = revisionOf(caseId);
            if (expectedRevision != rev) {
                throw new EngineException(409, "stale_revision",
                        "case " + caseId + " is at revision " + rev + ", not " + expectedRevision);
            }
            if (!link.needsReview) return link;
            Map<String, Object> d = linkEventData(incidentId, caseId, rev, actor, note);
            d.put("status", link.status.name());
            append(LINK_REVIEW_ACKNOWLEDGED, "ack:" + incidentId + ":" + caseId + ":r" + rev, d);
            if (link.status == CaseLink.Status.CONFIRMED && inc.status == Incident.Status.RESOLVED) {
                ensureFollowUp(inc, link);
            }
            return link;
        });
    }

    /**
     * Explicitly removes a suggested or confirmed link from an OPEN incident. The link becomes
     * WITHDRAWN (the previous status and decider are kept in the audit event), it is never suggested
     * to this incident again, and the case is free to join another incident. Resolved or merged
     * incidents refuse (409). Repeating is a no-op.
     */
    public synchronized CaseLink unlink(String incidentId, String caseId, String agent, String note) {
        String actor = agent(agent);
        note(note);
        return command(() -> {
            Incident inc = commandable(incidentId);
            CaseLink link = inc.links.get(caseId);
            if (link == null) throw EngineException.notFound("link " + incidentId + "/" + caseId);
            if (link.status == CaseLink.Status.WITHDRAWN && link.unlinked) return link;
            if (inc.status != Incident.Status.OPEN) {
                throw new EngineException(409, "not_open", "links can only be removed from OPEN incidents");
            }
            if (link.status == CaseLink.Status.REJECTED || link.status == CaseLink.Status.WITHDRAWN) {
                throw EngineException.conflict("case " + caseId + " is not linked (" + link.status + ")");
            }
            Map<String, Object> d = linkEventData(incidentId, caseId, revisionOf(caseId), actor, note);
            d.put("previousStatus", link.status.name());
            d.put("previousDecidedBy", link.decidedBy);
            append(LINK_UNLINKED, "unlink:" + incidentId + ":" + caseId, d);
            return link;
        });
    }

    /**
     * Applies a new revision of a known case with optimistic concurrency.
     * caseId, customerId and createdAt are immutable. A stale {@code expectedRevision} is a 409. See
     * the class documentation of {@link RevisionResult} and the policy in the coordination contract:
     * confirmed links are flagged (never moved), pending suggestions the detector no longer proposes
     * are withdrawn, follow-ups are untouched, then detection runs.
     */
    public synchronized RevisionResult revise(SupportCase replacement, int expectedRevision, String agent, String note) {
        Objects.requireNonNull(replacement, "replacement");
        String actor = agent(agent);
        note(note);
        return command(() -> {
            String id = replacement.caseId();
            SupportCase cur = cases.get(id);
            if (cur == null) throw EngineException.notFound("case " + id);
            int rev = revisionOf(id);
            if (!cur.customerId().equals(replacement.customerId()) || !cur.createdAt().equals(replacement.createdAt())) {
                throw new EngineException(409, "immutable_field", "customerId and createdAt cannot change on revision");
            }
            if (rev > 1 && expectedRevision == rev - 1 && cur.equals(replacement) && lastRevision.containsKey(id)) {
                RevisionResult last = lastRevision.get(id);
                return new RevisionResult(cur, rev, last.changedFields(), last.withdrawnFrom(), last.flaggedIn(), 0);
            }
            if (expectedRevision != rev) {
                throw new EngineException(409, "stale_revision",
                        "case " + id + " is at revision " + rev + ", not " + expectedRevision);
            }
            if (cur.equals(replacement)) return new RevisionResult(cur, rev, List.of(), List.of(), List.of(), 0);

            int next = rev + 1;
            List<String> changed = changedFields(cur, replacement);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("caseId", id);
            d.put("revision", next);
            d.put("agent", actor);
            d.put("note", note);
            d.put("changedFields", changed);
            d.put("case", replacement.toJson());
            append(CASE_REVISED, "revise:" + id + ":" + next, d);

            List<String> groupingChanged = changed.stream().filter(GROUPING_FIELDS::contains).toList();
            if (!groupingChanged.isEmpty()) {
                for (Incident inc : sortedIncidents()) {
                    CaseLink l = inc.links.get(id);
                    if (inc.status == Incident.Status.MERGED || l == null || l.status != CaseLink.Status.CONFIRMED) continue;
                    Map<String, Object> f = linkEventData(inc.incidentId, id, next, actor,
                            "case revised after confirmation: " + String.join(", ", groupingChanged) + " changed");
                    append(LINK_FLAGGED, "flag:" + inc.incidentId + ":" + id + ":r" + next, f);
                }
            }
            // Withdraw pending suggestions the detector no longer proposes for that incident.
            Set<String> stillProposed = new HashSet<>();
            for (Proposal p : detector.detect(detectionInput())) {
                Incident target = matchExisting(p);
                if (target == null) continue;
                for (Proposal.Suggestion s : p.suggestions()) stillProposed.add(target.incidentId + "\n" + s.caseId());
            }
            for (Incident inc : sortedIncidents()) {
                CaseLink l = inc.links.get(id);
                if (inc.status != Incident.Status.OPEN || l == null || l.status != CaseLink.Status.SUGGESTED) continue;
                if (stillProposed.contains(inc.incidentId + "\n" + id)) continue;
                Map<String, Object> w = linkEventData(inc.incidentId, id, next, actor,
                        "case revised; no longer matches this incident");
                append(LINK_WITHDRAWN, "withdraw:" + inc.incidentId + ":" + id + ":r" + next, w);
            }
            int[] counts = detect();
            RevisionResult r = lastRevision.get(id);
            return new RevisionResult(cases.get(id), next, r.changedFields(), r.withdrawnFrom(), r.flaggedIn(), counts[1]);
        });
    }

    /**
     * Merges an OPEN incident into another compatible OPEN incident (same detector, same product,
     * providers equal when both known). The source becomes MERGED with {@code mergedInto}; its links
     * move to the target with decisions, notes and reasons preserved. When both hold the same case
     * the target's link wins and the conflict is recorded in the event. Repeating the same merge is
     * a no-op.
     */
    public synchronized Incident merge(String sourceId, String targetId, String agent, String note) {
        String actor = agent(agent);
        note(note);
        return command(() -> {
            if (Objects.equals(sourceId, targetId)) throw EngineException.badRequest("cannot merge an incident into itself");
            Incident src = incident0(sourceId);
            Incident tgt = incident0(targetId);
            if (src.status == Incident.Status.MERGED) {
                if (targetId.equals(src.mergedInto)) return tgt;
                throw merged(src);
            }
            if (tgt.status == Incident.Status.MERGED) throw merged(tgt);
            mergeInto(src, tgt, actor, note);
            return tgt;
        });
    }

    private void mergeInto(Incident src, Incident tgt, String actor, String note) {
        if (src.status != Incident.Status.OPEN || tgt.status != Incident.Status.OPEN) {
            throw new EngineException(409, "not_open", "only OPEN incidents can be merged");
        }
        if (!compatible(src, tgt)) {
            throw new EngineException(409, "incompatible_merge",
                    "incidents differ in detector, product, error family/code or provider and cannot be merged");
        }
        List<String> moved = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        for (String caseId : src.links.keySet()) {
            if (tgt.links.containsKey(caseId)) conflicts.add(caseId);
            else moved.add(caseId);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("sourceId", src.incidentId);
        d.put("targetId", tgt.incidentId);
        d.put("agent", actor);
        d.put("note", note);
        d.put("moved", moved);
        d.put("conflicts", conflicts);
        append(INCIDENT_MERGED, "merge:" + src.incidentId, d);
    }

    // ---------------------------------------------------------------- queries

    public synchronized void refresh() {
        sync();
    }

    public synchronized List<SupportCase> cases() {
        sync();
        return cases.values().stream().sorted(Detector.ORDER).toList();
    }

    public synchronized Optional<SupportCase> findCase(String caseId) {
        sync();
        return Optional.ofNullable(cases.get(caseId));
    }

    /** Current revision of a case (the first ingest is revision 1). */
    public synchronized int revision(String caseId) {
        sync();
        if (!cases.containsKey(caseId)) throw EngineException.notFound("case " + caseId);
        return revisionOf(caseId);
    }

    public synchronized List<Incident> incidents() {
        sync();
        return sortedIncidents();
    }

    /** Any incident, including MERGED ones (check {@link Incident#mergedInto}). */
    public synchronized Incident incident(String incidentId) {
        sync();
        return incident0(incidentId);
    }

    public synchronized List<FollowUp> followUps(FollowUp.Status status) {
        sync();
        return followUps.values().stream().filter(f -> status == null || f.status == status).toList();
    }

    public synchronized List<FollowUp> followUpsFor(String incidentId) {
        sync();
        return followUps.values().stream().filter(f -> f.incidentId.equals(incidentId)).toList();
    }

    public synchronized int eventCount() {
        sync();
        return store.size();
    }

    /** Runs {@code action} under the engine lock so a reader sees one consistent state. */
    public synchronized <T> T read(Supplier<T> action) {
        sync();
        return action.get();
    }

    /**
     * History, oldest first. {@code incidentId} matches events about that incident (including merges
     * into or out of it and its follow-ups); {@code caseId} matches events about that case. Null means
     * no filter. {@code limit} > 0 keeps the newest {@code limit} entries; 0 keeps all.
     */
    public synchronized List<AuditEntry> audit(String incidentId, String caseId, int limit) {
        if (limit < 0) throw EngineException.badRequest("limit must be >= 0");
        sync();
        List<AuditEntry> out = new ArrayList<>();
        for (EventLog.Event e : store.events()) {
            AuditEntry a = auditEntry(e);
            if (incidentId != null && !mentionsIncident(e, incidentId)) continue;
            if (caseId != null && !mentionsCase(e, caseId)) continue;
            out.add(a);
        }
        if (limit > 0 && out.size() > limit) return List.copyOf(out.subList(out.size() - limit, out.size()));
        return out;
    }

    public synchronized List<AuditEntry> history(String incidentId) {
        incident(incidentId);
        return audit(incidentId, null, 0);
    }

    public synchronized List<AuditEntry> caseHistory(String caseId) {
        sync();
        if (!cases.containsKey(caseId)) throw EngineException.notFound("case " + caseId);
        return audit(null, caseId, 0);
    }

    /** All cases the engine knows, for evaluation and the console. */
    public synchronized Collection<SupportCase> allCases() {
        sync();
        return List.copyOf(cases.values());
    }

    /** Case ids linked (suggested or confirmed) to a non-merged incident, for the timeline. */
    public synchronized Map<String, String> caseToIncident() {
        sync();
        Map<String, String> m = new LinkedHashMap<>();
        for (Incident i : sortedIncidents()) {
            if (i.status == Incident.Status.MERGED) continue;
            for (CaseLink l : i.links.values()) {
                if (active(l)) m.putIfAbsent(l.caseId, i.incidentId);
            }
        }
        return m;
    }

    // ---------------------------------------------------------------- detection

    private List<Incident> sortedIncidents() {
        return incidents.values().stream()
                .sorted(Comparator.comparing((Incident i) -> i.firstSeen).thenComparing(i -> i.incidentId)).toList();
    }

    /**
     * Cases eligible for detection. Every case linked to a resolved incident is settled: confirmed
     * ones stay with it, rejected ones stay individual work and must not seed a new incident on
     * replay. Only genuinely new cases can form a new burst.
     */
    private List<SupportCase> detectionInput() {
        Set<String> settled = new HashSet<>();
        for (Incident inc : incidents.values()) {
            if (inc.status == Incident.Status.RESOLVED) settled.addAll(inc.links.keySet());
        }
        return cases.values().stream().filter(c -> !settled.contains(c.caseId())).toList();
    }

    /** Returns {newIncidents, newSuggestions}. */
    private int[] detect() {
        int newIncidents = 0, newSuggestions = 0;
        for (Proposal p : detector.detect(detectionInput())) {
            Incident inc = matchExisting(p);
            if (inc == null) {
                String key = incidentKey(p);
                String id = incidentId(p);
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
                if (inc == null) continue;
            }
            if (inc.status != Incident.Status.OPEN) continue;
            for (Proposal.Suggestion s : p.suggestions()) {
                CaseLink existing = inc.links.get(s.caseId());
                if (existing != null && (existing.status != CaseLink.Status.WITHDRAWN || existing.unlinked)) continue;
                if (linkedElsewhere(s.caseId(), inc.incidentId)) continue;
                SupportCase c = cases.get(s.caseId());
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("incidentId", inc.incidentId);
                d.put("caseId", s.caseId());
                d.put("customerId", c.customerId());
                d.put("createdAt", c.createdAt().toString());
                d.put("score", s.score());
                d.put("reasons", s.reasons().stream().map(Reason::toJson).toList());
                String key = "suggest:" + inc.incidentId + ":" + s.caseId()
                        + (existing == null ? "" : ":r" + revisionOf(s.caseId()));
                if (append(LINK_SUGGESTED, key, d)) newSuggestions++;
            }
        }
        return new int[] {newIncidents, newSuggestions};
    }

    private static String incidentKey(Proposal p) {
        return "incident:" + p.detector() + ":" + p.signature() + ":" + p.firstCaseId();
    }

    private static String incidentId(Proposal p) {
        return "INC-" + shortHash(incidentKey(p));
    }

    /**
     * The existing incident a proposal belongs to, keeping ids stable: the incident created from the
     * same key (followed through merges), else the OPEN incident of the same detector that shares an
     * active case with it. When several OPEN incidents overlap, the earliest is canonical; the others
     * are merged into it automatically if nobody has decided anything on them yet, otherwise they are
     * left for a manual merge.
     */
    private Incident matchExisting(Proposal p) {
        Incident direct = incidents.get(incidentId(p));
        if (direct != null) return canonical(direct);
        Set<String> ids = new HashSet<>();
        p.suggestions().forEach(s -> ids.add(s.caseId()));
        List<Incident> overlapping = sortedIncidents().stream()
                .filter(i -> i.status == Incident.Status.OPEN && i.detector.equals(p.detector()))
                .filter(i -> i.links.values().stream().anyMatch(l -> active(l) && ids.contains(l.caseId)))
                .toList();
        if (overlapping.isEmpty()) return null;
        Incident target = overlapping.get(0);
        for (Incident other : overlapping.subList(1, overlapping.size())) {
            boolean undecided = other.links.values().stream().allMatch(l -> l.status == CaseLink.Status.SUGGESTED
                    || l.status == CaseLink.Status.WITHDRAWN);
            if (undecided && compatible(other, target)) {
                mergeInto(other, target, RECONCILE_ACTOR, "automatic: one detector proposal overlaps both incidents");
            }
        }
        return target;
    }

    /**
     * Same detector, same product, same error family (or code, when it has no family; the incident's
     * errorCode holds the family name for family incidents) and providers equal when both are known.
     */
    private static boolean compatible(Incident a, Incident b) {
        boolean providersClash = a.provider != null && b.provider != null && !a.provider.equals(b.provider);
        return a.detector.equals(b.detector) && Objects.equals(a.product, b.product)
                && Objects.equals(a.errorCode, b.errorCode) && !providersClash;
    }

    private Incident canonical(Incident inc) {
        Incident cur = inc;
        for (int hops = 0; cur.status == Incident.Status.MERGED && hops < 64; hops++) cur = incidents.get(cur.mergedInto);
        return cur;
    }

    private static boolean active(CaseLink l) {
        return l.status == CaseLink.Status.SUGGESTED || l.status == CaseLink.Status.CONFIRMED;
    }

    private boolean linkedElsewhere(String caseId, String incidentId) {
        for (Incident i : incidents.values()) {
            if (i.incidentId.equals(incidentId) || i.status == Incident.Status.MERGED) continue;
            CaseLink l = i.links.get(caseId);
            if (l != null && active(l)) return true;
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

    private void apply(EventLog.Event e) {
        if (e.seq() != appliedSeq + 1) {
            throw new IllegalStateException("event " + e.seq() + " applied out of order (expected " + (appliedSeq + 1) + ")");
        }
        Map<String, Object> d = e.data();
        switch (e.type()) {
            case CASE_INGESTED -> {
                SupportCase c = SupportCase.fromJson(d);
                cases.put(c.caseId(), c);
                history.computeIfAbsent(c.caseId(), k -> new ArrayList<>()).add(c);
            }
            case CASE_REVISED -> {
                @SuppressWarnings("unchecked")
                SupportCase c = SupportCase.fromJson((Map<String, Object>) d.get("case"));
                cases.put(c.caseId(), c);
                history.get(c.caseId()).add(c);
                lastRevision.put(c.caseId(), new RevisionResult(c, history.get(c.caseId()).size(),
                        strings(d.get("changedFields")), List.of(), List.of(), 0));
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
                widen(inc, Instant.parse(s(d, "createdAt")));
            }
            case LINK_DECIDED, LINK_REVIEWED -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.status = CaseLink.Status.valueOf(s(d, "decision"));
                l.decidedBy = s(d, "agent");
                l.decidedAt = e.at();
                l.note = s(d, "note");
                l.needsReview = false;
                l.reviewReason = null;
            }
            case LINK_FLAGGED -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.needsReview = true;
                l.reviewReason = s(d, "reason");
                outcome(s(d, "caseId"), null, s(d, "incidentId"));
            }
            case LINK_WITHDRAWN -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.status = CaseLink.Status.WITHDRAWN;
                l.note = s(d, "reason");
                outcome(s(d, "caseId"), s(d, "incidentId"), null);
            }
            case LINK_REVIEW_ACKNOWLEDGED -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.needsReview = false;
                l.reviewReason = null;
            }
            case LINK_UNLINKED -> {
                CaseLink l = incidents.get(s(d, "incidentId")).links.get(s(d, "caseId"));
                l.status = CaseLink.Status.WITHDRAWN;
                l.unlinked = true;
                l.needsReview = false;
                l.reviewReason = null;
                l.decidedBy = s(d, "agent");
                l.decidedAt = e.at();
                l.note = s(d, "reason");
            }
            case INCIDENT_MERGED -> {
                Incident src = incidents.get(s(d, "sourceId"));
                Incident tgt = incidents.get(s(d, "targetId"));
                src.status = Incident.Status.MERGED;
                src.mergedInto = tgt.incidentId;
                src.mergedAt = e.at();
                src.mergedBy = s(d, "agent");
                for (String caseId : strings(d.get("moved"))) {
                    CaseLink from = src.links.get(caseId);
                    CaseLink to = new CaseLink(tgt.incidentId, caseId, from.customerId, from.score, from.reasons);
                    to.status = from.status;
                    to.decidedBy = from.decidedBy;
                    to.decidedAt = from.decidedAt;
                    to.note = from.note;
                    to.needsReview = from.needsReview;
                    to.reviewReason = from.reviewReason;
                    to.unlinked = from.unlinked;
                    to.mergedFrom = src.incidentId;
                    tgt.links.put(caseId, to);
                    SupportCase c = cases.get(caseId);
                    if (c != null) widen(tgt, c.createdAt());
                }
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
        appliedSeq = e.seq();
    }

    private static void widen(Incident inc, Instant at) {
        if (at.isBefore(inc.firstSeen)) inc.firstSeen = at;
        if (at.isAfter(inc.lastSeen)) inc.lastSeen = at;
    }

    private void outcome(String caseId, String withdrawnFrom, String flaggedIn) {
        RevisionResult r = lastRevision.get(caseId);
        if (r == null) return;
        List<String> w = new ArrayList<>(r.withdrawnFrom());
        List<String> f = new ArrayList<>(r.flaggedIn());
        if (withdrawnFrom != null) w.add(withdrawnFrom);
        if (flaggedIn != null) f.add(flaggedIn);
        lastRevision.put(caseId, new RevisionResult(r.current(), r.revision(), r.changedFields(), w, f, 0));
    }

    // ---------------------------------------------------------------- audit

    private AuditEntry auditEntry(EventLog.Event e) {
        Map<String, Object> d = e.data();
        String actor = d.get("agent") instanceof String a ? a : "system";
        String incidentId = s(d, "incidentId");
        if (incidentId == null && d.get("targetId") instanceof String t) incidentId = t;
        String followUp = s(d, "followUpId");
        if (incidentId == null && followUp != null && followUps.containsKey(followUp)) {
            incidentId = followUps.get(followUp).incidentId;
        }
        String caseId = s(d, "caseId");
        String summary = switch (e.type()) {
            case CASE_INGESTED -> "case " + caseId + " received";
            case CASE_REVISED -> "case " + caseId + " revised to revision " + d.get("revision") + " (changed: "
                    + String.join(", ", strings(d.get("changedFields"))) + ")";
            case INCIDENT_PROPOSED -> "incident proposed: " + s(d, "title");
            case LINK_SUGGESTED -> "case " + caseId + " suggested";
            case LINK_DECIDED -> "case " + caseId + " " + s(d, "decision").toLowerCase(Locale.ROOT);
            case LINK_REVIEWED -> "case " + caseId + " re-reviewed: " + s(d, "decision").toLowerCase(Locale.ROOT);
            case LINK_FLAGGED -> "case " + caseId + " flagged for review: " + s(d, "reason");
            case LINK_WITHDRAWN -> "suggestion for case " + caseId + " withdrawn: " + s(d, "reason");
            case LINK_REVIEW_ACKNOWLEDGED -> "review of case " + caseId + " acknowledged; " + s(d, "status")
                    .toLowerCase(Locale.ROOT) + " decision kept";
            case LINK_UNLINKED -> "case " + caseId + " unlinked (was " + s(d, "previousStatus").toLowerCase(Locale.ROOT)
                    + (d.get("previousDecidedBy") == null ? "" : " by " + d.get("previousDecidedBy")) + ")";
            case INCIDENT_MERGED -> s(d, "sourceId") + " merged into " + s(d, "targetId") + " ("
                    + strings(d.get("moved")).size() + " links moved, " + strings(d.get("conflicts")).size()
                    + " kept from target)";
            case INCIDENT_RESOLVED -> "incident resolved";
            case FOLLOWUP_CREATED -> "follow-up created for customer " + s(d, "customerId");
            case FOLLOWUP_CASE_ADDED -> "case " + caseId + " added to follow-up " + followUp;
            case FOLLOWUP_COMPLETED -> "follow-up " + followUp + " completed";
            default -> e.type();
        };
        return new AuditEntry(e.seq(), e.type(), e.at(), actor, incidentId, caseId, summary);
    }

    private boolean mentionsIncident(EventLog.Event e, String incidentId) {
        Map<String, Object> d = e.data();
        if (incidentId.equals(d.get("incidentId")) || incidentId.equals(d.get("sourceId"))
                || incidentId.equals(d.get("targetId"))) {
            return true;
        }
        Object fu = d.get("followUpId");
        return fu instanceof String id && followUps.containsKey(id) && followUps.get(id).incidentId.equals(incidentId);
    }

    private static boolean mentionsCase(EventLog.Event e, String caseId) {
        Map<String, Object> d = e.data();
        return caseId.equals(d.get("caseId")) || strings(d.get("moved")).contains(caseId)
                || strings(d.get("conflicts")).contains(caseId);
    }

    // ---------------------------------------------------------------- helpers

    private Incident incident0(String incidentId) {
        Incident inc = incidents.get(incidentId);
        if (inc == null) throw EngineException.notFound("incident " + incidentId);
        return inc;
    }

    private Incident commandable(String incidentId) {
        Incident inc = incident0(incidentId);
        if (inc.status == Incident.Status.MERGED) throw merged(inc);
        return inc;
    }

    private EngineException merged(Incident inc) {
        return new EngineException(409, "incident_merged",
                "incident " + inc.incidentId + " was merged into " + canonical(inc).incidentId);
    }

    private int revisionOf(String caseId) {
        List<SupportCase> h = history.get(caseId);
        return h == null ? 0 : h.size();
    }

    private static List<String> changedFields(SupportCase a, SupportCase b) {
        List<String> out = new ArrayList<>();
        if (!Objects.equals(a.product(), b.product())) out.add("product");
        if (!Objects.equals(a.errorCode(), b.errorCode())) out.add("errorCode");
        if (!Objects.equals(a.provider(), b.provider())) out.add("provider");
        if (!Objects.equals(a.subject(), b.subject())) out.add("subject");
        if (!Objects.equals(a.description(), b.description())) out.add("description");
        if (!Objects.equals(a.channel(), b.channel())) out.add("channel");
        return out;
    }

    private static Map<String, Object> decisionData(String incidentId, String caseId, CaseLink.Status decision,
                                                    String actor, String note) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("incidentId", incidentId);
        d.put("caseId", caseId);
        d.put("decision", decision.name());
        d.put("agent", actor);
        d.put("note", note);
        return d;
    }

    private static Map<String, Object> linkEventData(String incidentId, String caseId, int revision, String actor,
                                                     String reason) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("incidentId", incidentId);
        d.put("caseId", caseId);
        d.put("revision", revision);
        d.put("agent", actor);
        d.put("reason", reason);
        return d;
    }

    private static String s(Map<String, Object> d, String k) {
        return (String) d.get(k);
    }

    private static List<String> strings(Object o) {
        if (!(o instanceof List<?> l)) return List.of();
        List<String> out = new ArrayList<>(l.size());
        for (Object x : l) out.add((String) x);
        return out;
    }

    private static String agent(String agent) {
        if (agent == null || agent.isBlank()) throw EngineException.badRequest("agent is required");
        String a = agent.strip();
        if (a.length() > 100) throw EngineException.badRequest("agent exceeds 100 characters");
        return a;
    }

    private static void note(String note) {
        if (note != null && note.length() > 1000) throw EngineException.badRequest("note exceeds 1000 characters");
    }

    static String shortHash(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 5).toUpperCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
