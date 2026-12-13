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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static dev.casesignal.TestCases.CLOCK;
import static dev.casesignal.TestCases.c;
import static dev.casesignal.TestCases.outage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaseSignalEngineTest {
    @TempDir
    Path dir;
    private EventLog log;
    private CaseSignalEngine engine;

    @BeforeEach
    void open() {
        reopen();
    }

    @AfterEach
    void close() throws Exception {
        log.close();
    }

    private void reopen() {
        try {
            if (log != null) log.close();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        log = new EventLog(dir.resolve("events.jsonl"));
        engine = new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT), CLOCK);
    }

    private Incident onlyIncident() {
        assertEquals(1, engine.incidents().size());
        return engine.incidents().get(0);
    }

    /** Five outage reports; customer u1 files twice (a and a2). */
    private List<SupportCase> burst() {
        return List.of(outage("a", "u1", 0), outage("b", "u2", 1), outage("c", "u3", 2), outage("d", "u4", 3),
                outage("a2", "u1", 4), outage("e", "u5", 5));
    }

    @Test
    void replayOfBundledDatasetIsIdempotentAcrossRestart() throws Exception {
        Dataset ds = DatasetGenerator.generate();
        IngestResult first = engine.ingest(ds.cases());
        assertEquals(100, first.ingested());
        assertTrue(first.newIncidents() >= 1);
        List<String> before = log.events().stream().map(EventLog.Event::key).toList();

        IngestResult again = engine.ingest(ds.cases());
        assertEquals(new IngestResult(100, 0, 100, 0, 0, 0, 0), again);

        reopen();
        List<SupportCase> shuffled = new ArrayList<>(ds.cases());
        Collections.shuffle(shuffled, new Random(3));
        assertEquals(new IngestResult(100, 0, 100, 0, 0, 0, 0), engine.ingest(shuffled));
        assertEquals(before, log.events().stream().map(EventLog.Event::key).toList());
    }

    @Test
    void chunkedInTimeOrderIngestMatchesBulkIngest() throws Exception {
        Dataset ds = DatasetGenerator.generate();
        engine.ingest(ds.cases());
        List<String> bulk = snapshot(engine);
        log.close();

        try (EventLog l2 = new EventLog(dir.resolve("other").resolve("events.jsonl"))) {
            CaseSignalEngine e2 = new CaseSignalEngine(l2, new HybridDetector(DetectorConfig.DEFAULT), CLOCK);
            List<SupportCase> cs = ds.cases();
            for (int i = 0; i < cs.size(); i += 7) e2.ingest(cs.subList(i, Math.min(cs.size(), i + 7)));
            assertEquals(bulk, snapshot(e2));
        }
        reopen();
    }

    private static List<String> snapshot(CaseSignalEngine e) {
        List<String> out = new ArrayList<>();
        for (Incident i : e.incidents()) {
            List<String> links = new ArrayList<>(i.links.keySet());
            Collections.sort(links);
            out.add(i.incidentId + "=" + links);
        }
        return out;
    }

    @Test
    void conflictingPayloadForKnownCaseIdIsCountedNotApplied() {
        engine.ingest(List.of(outage("a", "u1", 0)));
        IngestResult r = engine.ingest(List.of(c("a", "u9", 0, "Billing", "X", "different")));
        assertEquals(1, r.conflicts());
        assertEquals("u1", engine.findCase("a").orElseThrow().customerId());
    }

    @Test
    void decisionsAreIdempotentAndContradictionsConflict() {
        engine.ingest(burst());
        Incident inc = onlyIncident();
        engine.decide(inc.incidentId, "a", CaseLink.Status.CONFIRMED, "ana", null);
        int events = engine.eventCount();
        engine.decide(inc.incidentId, "a", CaseLink.Status.CONFIRMED, "bob", null);
        assertEquals(events, engine.eventCount());
        EngineException e = assertThrows(EngineException.class,
                () -> engine.decide(inc.incidentId, "a", CaseLink.Status.REJECTED, "bob", null));
        assertEquals(409, e.status);
        assertEquals(404, assertThrows(EngineException.class,
                () -> engine.decide(inc.incidentId, "nope", CaseLink.Status.CONFIRMED, "ana", null)).status);
        assertEquals(400, assertThrows(EngineException.class,
                () -> engine.decide(inc.incidentId, "b", CaseLink.Status.CONFIRMED, " ", null)).status);
    }

    @Test
    void resolveCreatesOneFollowUpPerConfirmedCustomerOnly() {
        engine.ingest(burst());
        Incident inc = onlyIncident();
        String id = inc.incidentId;
        engine.decide(id, "a", CaseLink.Status.CONFIRMED, "ana", null);
        engine.decide(id, "a2", CaseLink.Status.CONFIRMED, "ana", null);
        engine.decide(id, "b", CaseLink.Status.CONFIRMED, "ana", null);
        engine.decide(id, "c", CaseLink.Status.REJECTED, "ana", "different issue");
        // d and e stay unreviewed.
        engine.resolve(id, "lead");

        List<FollowUp> fus = engine.followUps(FollowUp.Status.OPEN);
        assertEquals(2, fus.size());
        FollowUp u1 = fus.stream().filter(f -> f.customerId.equals("u1")).findFirst().orElseThrow();
        assertEquals(List.of("a", "a2"), List.copyOf(u1.caseIds));
        assertTrue(fus.stream().noneMatch(f -> f.customerId.equals("u3")), "rejected customer gets no follow-up");
        assertTrue(fus.stream().noneMatch(f -> f.customerId.equals("u4")), "unreviewed customer gets no follow-up");

        int events = engine.eventCount();
        engine.resolve(id, "lead");
        engine.ingest(burst());
        assertEquals(events, engine.eventCount(), "re-resolve and replay change nothing");

        // Late confirmation after resolution creates that customer's follow-up, once.
        engine.decide(id, "d", CaseLink.Status.CONFIRMED, "ana", null);
        engine.decide(id, "d", CaseLink.Status.CONFIRMED, "ana", null);
        assertEquals(3, engine.followUps(FollowUp.Status.OPEN).size());
    }

    @Test
    void stateSurvivesRestartExactly() {
        engine.ingest(burst());
        String id = onlyIncident().incidentId;
        engine.decide(id, "a", CaseLink.Status.CONFIRMED, "ana", null);
        engine.decide(id, "c", CaseLink.Status.REJECTED, "ana", "x");
        engine.resolve(id, "lead");
        String fu = FollowUp.id(id, "u1");
        engine.completeFollowUp(fu, "ana");
        reopen();

        Incident inc = onlyIncident();
        assertEquals(Incident.Status.RESOLVED, inc.status);
        assertEquals("lead", inc.resolvedBy);
        assertEquals(CaseLink.Status.CONFIRMED, inc.links.get("a").status);
        assertEquals(CaseLink.Status.REJECTED, inc.links.get("c").status);
        assertEquals("x", inc.links.get("c").note);
        assertEquals(FollowUp.Status.DONE, engine.followUps(null).get(0).status);
        int events = engine.eventCount();
        engine.completeFollowUp(fu, "bob");
        assertEquals(events, engine.eventCount());
        assertEquals(404, assertThrows(EngineException.class, () -> engine.completeFollowUp("FU-x", "a")).status);
    }

    @Test
    void rejectedSuggestionIsNeverSuggestedAgain() {
        engine.ingest(burst());
        String id = onlyIncident().incidentId;
        engine.decide(id, "b", CaseLink.Status.REJECTED, "ana", null);
        engine.ingest(List.of(outage("f", "u6", 6)));
        Incident inc = onlyIncident();
        assertEquals(CaseLink.Status.REJECTED, inc.links.get("b").status);
        assertTrue(inc.links.containsKey("f"));
    }

    @Test
    void resolvedIncidentAbsorbsNoNewCasesAndANewBurstOpensANewIncident() {
        engine.ingest(burst());
        String id = onlyIncident().incidentId;
        engine.resolve(id, "lead");
        int links = engine.incident(id).links.size();
        List<SupportCase> later = new ArrayList<>();
        for (int i = 0; i < 5; i++) later.add(outage("n" + i, "w" + i, 10 + i));
        IngestResult r = engine.ingest(later);
        assertEquals(links, engine.incident(id).links.size());
        assertEquals(1, r.newIncidents());
        assertEquals(2, engine.incidents().size());
        Incident fresh = engine.incidents().stream().filter(i -> !i.incidentId.equals(id)).findFirst().orElseThrow();
        assertNotEquals(id, fresh.incidentId);
        assertEquals(Incident.Status.OPEN, fresh.status);
        assertEquals(5, fresh.links.size());
    }

    @Test
    void unrelatedCasesAreNotSuggested() {
        List<SupportCase> cs = new ArrayList<>(burst());
        cs.add(c("refund", "r1", 2, "Billing", "BIL-310", "Where is my refund"));
        cs.add(c("decline", "r2", 3, "Checkout", "PAY-402", "Card declined at checkout"));
        engine.ingest(cs);
        Incident inc = onlyIncident();
        assertFalse(inc.links.containsKey("refund"));
        assertFalse(inc.links.containsKey("decline"));
    }
}
