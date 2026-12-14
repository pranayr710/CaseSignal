package dev.casesignal.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventLogTransactionTest {
    private static final Instant AT = Instant.parse("2026-12-14T00:00:00Z");

    @TempDir
    Path dir;

    @Test
    void transactionCommitsAllEventsTogether() {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            int n = log.transaction(() -> {
                log.append("T", "a", AT, Map.of());
                log.append("T", "b", AT, Map.of());
                assertNull(log.append("T", "a", AT, Map.of()), "pending keys count as present");
                assertTrue(log.contains("b"));
                assertEquals(2, log.size());
                return log.transaction(() -> log.append("T", "c", AT, Map.of()) != null ? 3 : 0); // nested joins
            });
            assertEquals(3, n);
        }
        try (EventLog log = new EventLog(f)) {
            assertEquals(List.of("a", "b", "c"), log.events().stream().map(EventLog.Event::key).toList());
            assertFalse(log.truncatedTornLine());
        }
    }

    @Test
    void failedTransactionLeavesNothingBehind() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            log.append("T", "before", AT, Map.of());
            assertThrows(IllegalStateException.class, () -> log.transaction(() -> {
                log.append("T", "x", AT, Map.of());
                log.append("T", "y", AT, Map.of());
                throw new IllegalStateException("boom");
            }));
            assertEquals(1, log.size());
            assertFalse(log.contains("x"));
            assertEquals(2, log.append("T", "after", AT, Map.of()).seq());
        }
        try (EventLog log = new EventLog(f)) {
            assertEquals(List.of("before", "after"), log.events().stream().map(EventLog.Event::key).toList());
        }
    }

    @Test
    void incompleteTrailingTransactionIsDiscardedOnOpen() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            log.append("T", "kept", AT, Map.of());
        }
        // Simulate a crash after the first line of a two-event transaction reached the disk.
        Files.writeString(f, "{\"seq\":2,\"type\":\"T\",\"key\":\"lost\",\"at\":\"2026-12-14T00:00:00Z\",\"data\":{},\"tx\":2}\n",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        assertEquals(List.of("kept"), EventLog.readOnly(f).stream().map(EventLog.Event::key).toList());
        try (EventLog log = new EventLog(f)) {
            assertTrue(log.truncatedTornLine());
            assertEquals(1, log.size());
            assertFalse(log.contains("lost"));
            log.transaction(() -> {
                log.append("T", "n1", AT, Map.of());
                return log.append("T", "n2", AT, Map.of());
            });
        }
        try (EventLog log = new EventLog(f)) {
            assertEquals(List.of("kept", "n1", "n2"), log.events().stream().map(EventLog.Event::key).toList());
        }
    }

    @Test
    void sequenceGapIsCorruption() throws Exception {
        Path f = dir.resolve("events.jsonl");
        Files.writeString(f, "{\"seq\":1,\"type\":\"T\",\"key\":\"a\",\"at\":\"2026-12-14T00:00:00Z\",\"data\":{}}\n"
                + "{\"seq\":3,\"type\":\"T\",\"key\":\"b\",\"at\":\"2026-12-14T00:00:00Z\",\"data\":{}}\n");
        assertThrows(IllegalStateException.class, () -> new EventLog(f));
    }

    @Test
    void readOnlyNeverModifiesTheFileAndExportRefusesOverwrite() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            log.append("T", "a", AT, Map.of("n", 1L));
        }
        Files.writeString(f, "{\"seq\":2,\"type\":\"T\",\"ke", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(f);
        assertEquals(1, EventLog.readOnly(f).size());
        assertArrayEquals(before, Files.readAllBytes(f));

        Path copy = dir.resolve("copy.jsonl");
        Files.writeString(copy, new String(before, StandardCharsets.UTF_8));
        try (EventLog log = new EventLog(copy)) {
            Path out = dir.resolve("backup.jsonl");
            log.export(out);
            assertEquals(1, EventLog.readOnly(out).size());
            assertThrows(UncheckedIOException.class, () -> log.export(out));
            assertEquals("default", log.tenantId());
            assertTrue(log.refresh().isEmpty());
        }
    }
}
