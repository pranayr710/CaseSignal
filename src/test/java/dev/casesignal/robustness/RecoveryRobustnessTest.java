package dev.casesignal.robustness;

import dev.casesignal.detect.*;
import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.model.*;
import dev.casesignal.store.EventLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryRobustnessTest {
    @TempDir Path dir;
    private static final Instant START = Instant.parse("2026-01-01T10:00:00Z");
    private final List<SupportCase> cases = IntStream.range(0, 5).mapToObj(i -> new SupportCase(
            "case-" + i, "customer-" + (i % 2), "Checkout", "503", "Provider", "Payment failed",
            "Gateway unavailable", START.plusSeconds(i * 60), "test")).toList();

    private CaseSignalEngine engine(EventLog log) {
        return new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT), Clock.fixed(START, ZoneOffset.UTC));
    }

    private Path prefixThrough(Path original, String eventType) throws Exception {
        List<String> lines = Files.readAllLines(original);
        int end = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("\"type\":\"" + eventType + "\"")) end = i;
        }
        assertTrue(end >= 0, "Expected event " + eventType);
        Path crash = dir.resolve("crash-" + eventType + ".jsonl");
        Files.write(crash, lines.subList(0, end + 1));
        return crash;
    }

    @Test void retryAfterIngestionWasPersistedButDetectionWasInterruptedRepairsProposals() throws Exception {
        Path original = dir.resolve("ingest.jsonl");
        try (EventLog log = new EventLog(original)) { engine(log).ingest(cases); }
        Path crash = prefixThrough(original, "CASE_INGESTED");
        try (EventLog log = new EventLog(crash)) {
            CaseSignalEngine recovered = engine(log);
            recovered.ingest(cases);
            assertEquals(1, recovered.incidents().size(), "Retry must finish interrupted detection");
            assertEquals(5, recovered.incidents().get(0).links.size());
        }
    }

    @Test void retryAfterResolutionWasPersistedButTasksWereInterruptedRepairsFollowUps() throws Exception {
        Path original = dir.resolve("resolution.jsonl");
        String incidentId;
        try (EventLog log = new EventLog(original)) {
            CaseSignalEngine source = engine(log);
            source.ingest(cases);
            incidentId = source.incidents().get(0).incidentId;
            for (SupportCase support : cases) source.decide(incidentId, support.caseId(),
                    CaseLink.Status.CONFIRMED, "reviewer", null);
            source.resolve(incidentId, "reviewer");
        }
        Path crash = prefixThrough(original, "INCIDENT_RESOLVED");
        try (EventLog log = new EventLog(crash)) {
            CaseSignalEngine recovered = engine(log);
            recovered.resolve(incidentId, "reviewer");
            assertEquals(2, recovered.followUps(null).size(), "Every confirmed customer still needs a response");
            recovered.followUps(null).forEach(task -> assertFalse(task.caseIds.isEmpty()));
            int settled = recovered.eventCount();
            recovered.resolve(incidentId, "reviewer");
            assertEquals(settled, recovered.eventCount());
        }
    }

    @Test void completedCustomerFollowUpSurvivesRestartAndReplay() throws Exception {
        Path file = dir.resolve("workflow.jsonl");
        String taskId;
        int count;
        try (EventLog log = new EventLog(file)) {
            CaseSignalEngine source = engine(log);
            source.ingest(cases);
            String id = source.incidents().get(0).incidentId;
            cases.forEach(c -> source.decide(id, c.caseId(), CaseLink.Status.CONFIRMED, "reviewer", null));
            source.resolve(id, "reviewer");
            assertEquals(2, source.followUps(null).size());
            taskId = source.followUps(null).get(0).followUpId;
            source.completeFollowUp(taskId, "reviewer");
            count = source.eventCount();
        }
        try (EventLog log = new EventLog(file)) {
            CaseSignalEngine recovered = engine(log);
            recovered.ingest(cases);
            recovered.completeFollowUp(taskId, "reviewer");
            assertEquals(count, recovered.eventCount());
            assertEquals(1, recovered.followUps(FollowUp.Status.OPEN).size());
            assertEquals(1, recovered.followUps(FollowUp.Status.DONE).size());
        }
    }

    @Test void retryOfLateConfirmationRepairsAnInterruptedFollowUp() throws Exception {
        Path original = dir.resolve("late-confirm.jsonl");
        String id;
        try (EventLog log = new EventLog(original)) {
            CaseSignalEngine source = engine(log);
            source.ingest(cases);
            id = source.incidents().get(0).incidentId;
            source.decide(id, "case-0", CaseLink.Status.CONFIRMED, "reviewer", null);
            source.resolve(id, "reviewer");
            source.decide(id, "case-1", CaseLink.Status.CONFIRMED, "reviewer", null);
        }
        Path crash = prefixThrough(original, "LINK_DECIDED");
        try (EventLog log = new EventLog(crash)) {
            CaseSignalEngine recovered = engine(log);
            recovered.decide(id, "case-1", CaseLink.Status.CONFIRMED, "reviewer", null);
            assertEquals(2, recovered.followUps(null).size(), "Retry must finish late-confirmation tasks");
        }
    }

    @Test void rejectedCasesDoNotBecomeANewIncidentOnReplayAfterResolution() throws Exception {
        Path file = dir.resolve("rejected-replay.jsonl");
        List<SupportCase> batch = IntStream.range(0, 8).mapToObj(i -> new SupportCase("reject-case-" + i,
                "reject-customer-" + i, "Checkout", "503", "Provider", "Payment failed", "Gateway unavailable",
                START.plusSeconds(i * 60), "test")).toList();
        try (EventLog log = new EventLog(file)) {
            CaseSignalEngine source = engine(log);
            source.ingest(batch);
            String id = source.incidents().get(0).incidentId;
            for (int i = 0; i < batch.size(); i++) source.decide(id, batch.get(i).caseId(),
                    i == 0 ? CaseLink.Status.CONFIRMED : CaseLink.Status.REJECTED, "reviewer", null);
            source.resolve(id, "reviewer");
            int events = source.eventCount();
            source.ingest(batch);
            assertEquals(1, source.incidents().size(), "Rejected cases remain individual work on replay");
            assertEquals(events, source.eventCount());
        }
    }

    @Test void corruptNewlineTerminatedRecordIsNotSilentlyDiscardedAndLockIsReleased() throws Exception {
        Path file = dir.resolve("corrupt.jsonl");
        Files.writeString(file, "{bad-json}\n");
        assertThrows(RuntimeException.class, () -> { try (EventLog ignored = new EventLog(file)) { } });
        assertEquals("{bad-json}\n", Files.readString(file));
        Files.writeString(file, "");
        try (EventLog repaired = new EventLog(file)) { assertEquals(0, repaired.size()); }
    }
}
