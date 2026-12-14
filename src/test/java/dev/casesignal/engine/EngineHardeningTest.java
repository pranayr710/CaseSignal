package dev.casesignal.engine;

import dev.casesignal.data.Dataset;
import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.detect.HybridDetector;
import dev.casesignal.model.CaseLink;
import dev.casesignal.model.FollowUp;
import dev.casesignal.model.Incident;
import dev.casesignal.model.SupportCase;
import dev.casesignal.store.EventLog;
import dev.casesignal.store.EventStore;
import dev.casesignal.store.JdbcEventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static dev.casesignal.TestCases.CLOCK;
import static dev.casesignal.TestCases.c;
import static dev.casesignal.TestCases.outage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EngineHardeningTest {
    @TempDir
    Path dir;

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("engine.db").toAbsolutePath().toString().replace('\\', '/');
    }

    private JdbcEventStore sql(String tenant) {
        return new JdbcEventStore(url(), new Properties(), tenant);
    }

    private static CaseSignalEngine engine(EventStore s) {
        return new CaseSignalEngine(s, new HybridDetector(DetectorConfig.DEFAULT), CLOCK);
    }

    private static List<SupportCase> burst(String prefix, int startMinute) {
        List<SupportCase> out = new ArrayList<>();
        for (int i = 0; i < 5; i++) out.add(outage(prefix + i, prefix + "-cust" + i, startMinute + i));
        return out;
    }

    private static Incident only(CaseSignalEngine e) {
        List<Incident> open = e.incidents().stream().filter(i -> i.status != Incident.Status.MERGED).toList();
        assertEquals(1, open.size(), open.toString());
        return open.get(0);
    }

    private static List<String> snapshot(CaseSignalEngine e) {
        List<String> out = new ArrayList<>();
        for (Incident i : e.incidents()) {
            List<String> links = new ArrayList<>();
            i.links.values().forEach(l -> links.add(l.caseId + ":" + l.status));
            Collections.sort(links);
            out.add(i.incidentId + ":" + i.status + "=" + links);
        }
        return out;
    }

    // ------------------------------------------------------------------ transactions

    /** Delegates to a real store but fails a chosen event type once, to force a mid-command rollback. */
    private static final class FaultyStore implements EventStore {
        final EventStore inner;
        String failOn;

        FaultyStore(EventStore inner) {
            this.inner = inner;
        }

        @Override
        public EventLog.Event append(String type, String key, Instant at, Map<String, Object> data) {
            if (type.equals(failOn)) {
                failOn = null;
                throw new IllegalStateException("injected failure on " + type);
            }
            return inner.append(type, key, at, data);
        }

        @Override public List<EventLog.Event> events() { return inner.events(); }
        @Override public int size() { return inner.size(); }
        @Override public boolean contains(String key) { return inner.contains(key); }
        @Override public <T> T transaction(Supplier<T> work) { return inner.transaction(work); }
        @Override public List<EventLog.Event> refresh() { return inner.refresh(); }
        @Override public String tenantId() { return inner.tenantId(); }
        @Override public void export(Path target) { inner.export(target); }
        @Override public void close() { inner.close(); }
    }

    @Test
    void failedCommandRollsBackStoreAndMemoryOnBothStores() {
        for (EventStore base : List.<EventStore>of(new EventLog(dir.resolve("log.jsonl")), sql("acme"))) {
            try (FaultyStore s = new FaultyStore(base)) {
                CaseSignalEngine e = engine(s);
                e.ingest(burst("a", 0));
                Incident inc = only(e);
                e.decide(inc.incidentId, "a0", CaseLink.Status.CONFIRMED, "ana", null);
                int events = s.size();

                s.failOn = "FOLLOWUP_CASE_ADDED"; // resolve appends RESOLVED + FOLLOWUP_CREATED, then fails
                assertThrows(IllegalStateException.class, () -> e.resolve(inc.incidentId, "lead"));
                assertEquals(events, s.size(), "nothing from the failed command was stored");
                assertEquals(Incident.Status.OPEN, e.incident(inc.incidentId).status, "memory rolled back too");
                assertTrue(e.followUps(null).isEmpty());

                e.resolve(inc.incidentId, "lead");
                assertEquals(Incident.Status.RESOLVED, e.incident(inc.incidentId).status);
                assertEquals(1, e.followUps(null).size());
                assertEquals(List.of("a0"), List.copyOf(e.followUps(null).get(0).caseIds));
            }
        }
    }

    @Test
    void independentlyOpenedEnginesConvergeAndConcurrentCommandsDoNotDuplicate() throws Exception {
        Dataset ds = DatasetGenerator.generate();
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<IngestResult>> results = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                Callable<IngestResult> task = () -> {
                    try (JdbcEventStore s = sql("shared")) {
                        CaseSignalEngine e = engine(s);
                        go.await();
                        return e.ingest(ds.cases());
                    }
                };
                results.add(pool.submit(task));
            }
            go.countDown();
            int ingested = 0, incidents = 0;
            for (Future<IngestResult> f : results) {
                IngestResult r = f.get(120, TimeUnit.SECONDS);
                ingested += r.ingested();
                incidents += r.newIncidents();
            }
            assertEquals(100, ingested, "each case stored exactly once across engines");
            assertEquals(1, incidents);
        } finally {
            pool.shutdownNow();
        }

        try (JdbcEventStore s1 = sql("shared"); JdbcEventStore s2 = sql("shared")) {
            CaseSignalEngine a = engine(s1);
            CaseSignalEngine b = engine(s2);
            Incident inc = only(a);
            a.decide(inc.incidentId, inc.links.keySet().iterator().next(), CaseLink.Status.CONFIRMED, "ana", null);
            assertEquals(snapshot(a), snapshot(b), "b sees a's committed decision on its next query");
            String other = new ArrayList<>(inc.links.keySet()).get(1);
            b.decide(inc.incidentId, other, CaseLink.Status.REJECTED, "bob", null);
            a.resolve(inc.incidentId, "lead");
            assertEquals(snapshot(a), snapshot(b));
            assertEquals(a.followUps(null).size(), b.followUps(null).size());
            assertEquals(1, a.followUps(null).size());
        }
    }

    @Test
    void tenantsNeverSeeEachOther() {
        try (JdbcEventStore sa = sql("tenant-a"); JdbcEventStore sb = sql("tenant-b")) {
            CaseSignalEngine a = engine(sa);
            CaseSignalEngine b = engine(sb);
            a.ingest(burst("a", 0));
            assertEquals(1, a.incidents().size());
            assertTrue(b.incidents().isEmpty());
            assertTrue(b.cases().isEmpty());
            assertEquals("tenant-b", b.tenantId());
            b.ingest(burst("a", 0)); // same case ids in another tenant are independent
            assertEquals(5, b.cases().size());
            assertEquals(a.incidents().get(0).incidentId, b.incidents().get(0).incidentId,
                    "deterministic ids, separate records");
            a.resolve(a.incidents().get(0).incidentId, "lead");
            assertEquals(Incident.Status.OPEN, b.incidents().get(0).status);
        }
    }

    // ------------------------------------------------------------------ revisions

    @Test
    void revisionsUseOptimisticConcurrencyAndKeepIdentityImmutable() {
        try (EventLog log = new EventLog(dir.resolve("rev.jsonl"))) {
            CaseSignalEngine e = engine(log);
            SupportCase orig = c("r1", "cust", 0, "Checkout", null, "Something broke");
            e.ingest(List.of(orig));
            assertEquals(1, e.revision("r1"));

            SupportCase better = c("r1", "cust", 0, "Checkout", "PAY-503", "Something broke");
            CaseSignalEngine.RevisionResult r = e.revise(better, 1, "ana", "added error code");
            assertEquals(2, r.revision());
            assertEquals(List.of("errorCode"), r.changedFields());
            assertEquals(better, e.findCase("r1").orElseThrow());

            int events = e.eventCount();
            CaseSignalEngine.RevisionResult retry = e.revise(better, 1, "ana", "added error code");
            assertEquals(2, retry.revision(), "identical retry is accepted");
            assertEquals(events, e.eventCount());

            SupportCase other = c("r1", "cust", 0, "Billing", "PAY-503", "Something broke");
            EngineException stale = assertThrows(EngineException.class, () -> e.revise(other, 1, "bob", null));
            assertEquals(409, stale.status);
            assertEquals("stale_revision", stale.code);

            SupportCase moved = c("r1", "someone-else", 0, "Checkout", "PAY-503", "Something broke");
            assertEquals("immutable_field", assertThrows(EngineException.class, () -> e.revise(moved, 2, "a", null)).code);
            SupportCase redated = c("r1", "cust", 9, "Checkout", "PAY-503", "Something broke");
            assertEquals("immutable_field", assertThrows(EngineException.class, () -> e.revise(redated, 2, "a", null)).code);
            assertEquals(404, assertThrows(EngineException.class,
                    () -> e.revise(c("nope", "x", 0, "P", null, "s"), 1, "a", null)).status);

            IngestResult replay = e.ingest(List.of(orig, better));
            assertEquals(2, replay.duplicates(), "earlier revisions replayed are duplicates");
            assertEquals(0, replay.conflicts());
            assertEquals(1, e.ingest(List.of(other)).conflicts());
            assertEquals(2, e.revision("r1"));
            assertTrue(e.caseHistory("r1").stream().anyMatch(a -> a.type().equals("CASE_REVISED")
                    && a.actor().equals("ana") && a.summary().contains("errorCode")));
        }
    }

    @Test
    void revisionWithdrawsPendingSuggestionsFlagsConfirmedLinksAndNeverReopensFollowUps() {
        try (EventLog log = new EventLog(dir.resolve("rev2.jsonl"))) {
            CaseSignalEngine e = engine(log);
            List<SupportCase> cs = new ArrayList<>(burst("a", 0));
            cs.add(outage("a5", "a-cust5", 5));
            e.ingest(cs);
            String id = only(e).incidentId;

            // a5 is unreviewed: changing it to a different product withdraws the suggestion.
            SupportCase a5 = e.findCase("a5").orElseThrow();
            SupportCase a5Billing = c("a5", "a-cust5", 5, "Billing", "BIL-209", a5.subject());
            CaseSignalEngine.RevisionResult r = e.revise(a5Billing, 1, "ana", "misfiled");
            assertEquals(List.of(id), r.withdrawnFrom());
            assertEquals(CaseLink.Status.WITHDRAWN, e.incident(id).links.get("a5").status);
            assertEquals(409, assertThrows(EngineException.class,
                    () -> e.decide(id, "a5", CaseLink.Status.CONFIRMED, "ana", null)).status);
            assertFalse(e.caseToIncident().containsKey("a5"));

            // Changing it back makes the detector propose it again.
            CaseSignalEngine.RevisionResult back = e.revise(c("a5", "a-cust5", 5, "Checkout", "PAY-503", a5.subject()), 2, "ana", null);
            assertEquals(1, back.newSuggestions());
            assertEquals(CaseLink.Status.SUGGESTED, e.incident(id).links.get("a5").status);

            // a0 is confirmed: a grouping change flags it but never moves it.
            e.decide(id, "a0", CaseLink.Status.CONFIRMED, "ana", null);
            e.resolve(id, "lead");
            String fu = FollowUp.id(id, "a-cust0");
            e.completeFollowUp(fu, "ana");
            CaseSignalEngine.RevisionResult flag = e.revise(c("a0", "a-cust0", 0, "Checkout", "PAY-402", "card declined"), 1, "bob", null);
            assertEquals(List.of(id), flag.flaggedIn());
            CaseLink a0 = e.incident(id).links.get("a0");
            assertEquals(CaseLink.Status.CONFIRMED, a0.status);
            assertTrue(a0.needsReview);
            assertTrue(a0.reviewReason.contains("errorCode"));
            assertEquals(FollowUp.Status.DONE, e.followUps(null).get(0).status, "completed response stays completed");

            // A reviewer may re-decide a flagged link once; the follow-up record is kept.
            e.decide(id, "a0", CaseLink.Status.REJECTED, "lead", "not the outage after all");
            assertEquals(CaseLink.Status.REJECTED, e.incident(id).links.get("a0").status);
            assertFalse(e.incident(id).links.get("a0").needsReview);
            assertEquals(1, e.followUps(null).size());
            assertEquals(409, assertThrows(EngineException.class,
                    () -> e.decide(id, "a0", CaseLink.Status.CONFIRMED, "x", null)).status);
        }
    }

    @Test
    void flaggedLinksBlockResolutionUntilAcknowledgedOrUnlinked() {
        try (EventLog log = new EventLog(dir.resolve("review.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0));
            String id = only(e).incidentId;
            e.decide(id, "a0", CaseLink.Status.CONFIRMED, "ana", null);
            e.decide(id, "a1", CaseLink.Status.CONFIRMED, "ana", null);
            e.revise(c("a0", "a-cust0", 0, "Checkout", "PAY-402", "declined"), 1, "bob", null);
            e.revise(c("a1", "a-cust1", 1, "Checkout", "PROMO-12", "promo"), 1, "bob", null);

            EngineException blocked = assertThrows(EngineException.class, () -> e.resolve(id, "lead"));
            assertEquals("review_required", blocked.code);
            assertTrue(blocked.getMessage().contains("a0") && blocked.getMessage().contains("a1"));

            assertEquals("stale_revision", assertThrows(EngineException.class,
                    () -> e.acknowledgeReview(id, "a0", 1, "lead", "checked")).code);
            CaseLink kept = e.acknowledgeReview(id, "a0", 2, "lead", "still the outage");
            assertEquals(CaseLink.Status.CONFIRMED, kept.status);
            assertFalse(kept.needsReview);
            int events = e.eventCount();
            e.acknowledgeReview(id, "a0", 2, "lead", null);
            assertEquals(events, e.eventCount(), "acknowledging an unflagged link is a no-op");

            CaseLink removed = e.unlink(id, "a1", "lead", "promo issue, not the outage");
            assertEquals(CaseLink.Status.WITHDRAWN, removed.status);
            assertTrue(removed.unlinked);
            assertFalse(removed.needsReview);
            e.unlink(id, "a1", "lead", null);
            assertEquals(events + 1, e.eventCount(), "repeat unlink is a no-op");
            assertTrue(e.history(id).stream().anyMatch(x -> x.type().equals("LINK_UNLINKED")
                    && x.summary().contains("was confirmed by ana")));

            e.resolve(id, "lead");
            List<String> customers = e.followUps(null).stream().map(f -> f.customerId).sorted().toList();
            assertEquals(List.of("a-cust0"), customers, "unlinked customer gets no follow-up");
            assertEquals("not_open", assertThrows(EngineException.class, () -> e.unlink(id, "a0", "lead", null)).code);

            // An unlinked case is never suggested to that incident again, even after replays.
            assertEquals(0, e.ingest(burst("a", 0)).newSuggestions());
            assertEquals(CaseLink.Status.WITHDRAWN, e.incident(id).links.get("a1").status);
            assertEquals(409, assertThrows(EngineException.class, () -> e.unlink(id, "a2", "x", null)).status);
        }
    }

    @Test
    void unlinkRefusesRejectedLinksAndFreesTheCase() {
        try (EventLog log = new EventLog(dir.resolve("unlink.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0));
            String id = only(e).incidentId;
            e.decide(id, "a0", CaseLink.Status.REJECTED, "ana", null);
            assertEquals(409, assertThrows(EngineException.class, () -> e.unlink(id, "a0", "lead", null)).status);
            e.unlink(id, "a2", "lead", "unsure");
            assertFalse(e.caseToIncident().containsKey("a2"));
            assertEquals(404, assertThrows(EngineException.class, () -> e.unlink(id, "zz", "lead", null)).status);
        }
    }

    // ------------------------------------------------------------------ late arrivals & merge

    @Test
    void outOfOrderIngestionReconcilesIntoOneIncident() {
        Dataset ds = DatasetGenerator.generate();
        List<String> inOrder;
        try (EventLog log = new EventLog(dir.resolve("ordered.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(ds.cases());
            inOrder = only(e).links.keySet().stream().sorted().toList();
        }
        try (EventLog log = new EventLog(dir.resolve("reversed.jsonl"))) {
            CaseSignalEngine e = engine(log);
            List<SupportCase> rev = new ArrayList<>(ds.cases());
            Collections.reverse(rev);
            for (int i = 0; i < rev.size(); i += 3) e.ingest(rev.subList(i, Math.min(rev.size(), i + 3)));
            Incident canonical = only(e);
            List<String> active = canonical.links.values().stream().filter(l -> l.status == CaseLink.Status.SUGGESTED)
                    .map(l -> l.caseId).sorted().toList();
            assertTrue(active.containsAll(inOrder), "late arrivals end up on one incident: " + active);
            for (Incident m : e.incidents()) {
                if (m.status != Incident.Status.MERGED) continue;
                assertEquals(canonical.incidentId, m.mergedInto);
                assertTrue(e.history(m.incidentId).stream().anyMatch(a -> a.actor().equals(CaseSignalEngine.RECONCILE_ACTOR)));
            }
            assertEquals(0, e.ingest(ds.cases()).newSuggestions(), "replay after reconciliation is a no-op");
        }
    }

    @Test
    void manualMergePreservesDecisionsAndRejectsUnsafeMerges() {
        try (EventLog log = new EventLog(dir.resolve("merge.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0));
            e.ingest(burst("b", 120)); // same signature, two hours later: a separate incident
            List<Incident> two = e.incidents();
            assertEquals(2, two.size());
            String target = two.get(0).incidentId, source = two.get(1).incidentId;
            e.decide(source, "b0", CaseLink.Status.CONFIRMED, "ana", "same outage, second wave");
            e.decide(source, "b1", CaseLink.Status.REJECTED, "ana", null);

            Incident merged = e.merge(source, target, "lead", "one provider outage");
            assertEquals(target, merged.incidentId);
            assertEquals(10, merged.links.size());
            CaseLink b0 = merged.links.get("b0");
            assertEquals(CaseLink.Status.CONFIRMED, b0.status);
            assertEquals("ana", b0.decidedBy);
            assertEquals("same outage, second wave", b0.note);
            assertEquals(source, b0.mergedFrom);
            assertEquals(CaseLink.Status.REJECTED, merged.links.get("b1").status);
            Incident src = e.incident(source);
            assertEquals(Incident.Status.MERGED, src.status);
            assertEquals(target, src.mergedInto);

            int events = e.eventCount();
            e.merge(source, target, "lead", null);
            assertEquals(events, e.eventCount(), "repeat merge is a no-op");
            EngineException m = assertThrows(EngineException.class, () -> e.resolve(source, "lead"));
            assertEquals("incident_merged", m.code);
            assertTrue(m.getMessage().contains(target));
            assertEquals("incident_merged", assertThrows(EngineException.class,
                    () -> e.decide(source, "b2", CaseLink.Status.CONFIRMED, "ana", null)).code);
            assertEquals(400, assertThrows(EngineException.class, () -> e.merge(target, target, "x", null)).status);
            assertTrue(e.history(target).stream().anyMatch(a -> a.type().equals("INCIDENT_MERGED") && a.actor().equals("lead")));

            // Resolving follows normal rules on the canonical incident: confirmed b0 gets a follow-up.
            e.resolve(target, "lead");
            assertTrue(e.followUps(null).stream().anyMatch(f -> f.customerId.equals("b-cust0")));

            e.ingest(burst("c", 400));
            String fresh = e.incidents().stream().filter(i -> i.status == Incident.Status.OPEN).findFirst()
                    .orElseThrow().incidentId;
            assertEquals("not_open", assertThrows(EngineException.class, () -> e.merge(fresh, target, "x", null)).code);
        }
    }

    @Test
    void incompatibleIncidentsCannotBeMerged() {
        try (EventLog log = new EventLog(dir.resolve("incompatible.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0));
            List<SupportCase> billing = new ArrayList<>();
            for (int i = 0; i < 5; i++) billing.add(c("x" + i, "x" + i, i, "Billing", "BIL-209", "Charged twice"));
            e.ingest(billing);
            List<Incident> two = e.incidents();
            assertEquals(2, two.size());
            assertNotEquals(two.get(0).product, two.get(1).product);
            assertEquals("incompatible_merge", assertThrows(EngineException.class,
                    () -> e.merge(two.get(1).incidentId, two.get(0).incidentId, "lead", null)).code);
        }
    }

    @Test
    void differentErrorFamiliesCannotBeMerged() {
        try (EventLog log = new EventLog(dir.resolve("family-merge.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0)); // gateway-availability
            List<SupportCase> declines = new ArrayList<>();
            for (int i = 0; i < 5; i++) declines.add(c("d" + i, "d" + i, i, "Checkout", "PAY-402", "Card declined"));
            e.ingest(declines);
            List<Incident> two = e.incidents();
            assertEquals(2, two.size(), "card declines stay a separate incident");
            assertEquals("incompatible_merge", assertThrows(EngineException.class,
                    () -> e.merge(two.get(1).incidentId, two.get(0).incidentId, "lead", null)).code);
        }
    }

    // ------------------------------------------------------------------ error families & audit

    @Test
    void gatewayFamilyJoinsVariantCodesOnTheBundledDatasetWithoutFalseLinks() {
        Dataset ds = DatasetGenerator.generate();
        try (EventLog log = new EventLog(dir.resolve("family.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(ds.cases());
            Incident inc = only(e);
            assertTrue(inc.title.contains(DetectorConfig.GATEWAY_AVAILABILITY));
            for (CaseLink l : inc.links.values()) {
                assertEquals(Dataset.OUTAGE_LABEL, ds.labels().get(l.caseId), "no unrelated case linked: " + l.caseId);
            }
            assertTrue(inc.links.values().stream().anyMatch(l -> e.findCase(l.caseId).orElseThrow().errorCode() != null
                    && e.findCase(l.caseId).orElseThrow().errorCode().equals("PAY-504")));
        }
    }

    @Test
    void auditListsActorsInOrderAndFiltersByIncidentAndCase() {
        try (EventLog log = new EventLog(dir.resolve("audit.jsonl"))) {
            CaseSignalEngine e = engine(log);
            e.ingest(burst("a", 0));
            String id = only(e).incidentId;
            e.decide(id, "a1", CaseLink.Status.CONFIRMED, "ana", "yes");
            e.resolve(id, "lead");
            List<AuditEntry> h = e.history(id);
            List<String> types = h.stream().map(AuditEntry::type).toList();
            assertEquals("INCIDENT_PROPOSED", types.get(0));
            assertTrue(types.containsAll(List.of("LINK_SUGGESTED", "LINK_DECIDED", "INCIDENT_RESOLVED",
                    "FOLLOWUP_CREATED", "FOLLOWUP_CASE_ADDED")));
            for (int i = 1; i < h.size(); i++) assertTrue(h.get(i).seq() > h.get(i - 1).seq());
            assertTrue(h.stream().anyMatch(a -> a.type().equals("LINK_DECIDED") && a.actor().equals("ana")
                    && "a1".equals(a.caseId())));
            assertTrue(h.stream().allMatch(a -> id.equals(a.incidentId())));
            assertTrue(e.caseHistory("a1").stream().allMatch(a -> "a1".equals(a.caseId())));
            assertEquals(2, e.audit(null, null, 2).size());
            assertEquals(e.eventCount(), e.audit(null, null, 0).size());
            assertEquals(400, assertThrows(EngineException.class, () -> e.audit(null, null, -1)).status);
            assertEquals(404, assertThrows(EngineException.class, () -> e.history("INC-NOPE")).status);
            assertNull(e.audit(null, null, 0).get(0).incidentId(), "ingest events have no incident");
            assertEquals("system", e.audit(null, null, 0).get(0).actor());
        }
    }
}
