package dev.casesignal.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventLogTest {
    private static final Instant AT = Instant.parse("2026-12-14T00:00:00Z");

    @TempDir
    Path dir;

    @Test
    void duplicateKeyIsNoOpAndStatePersistsAcrossReopen() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            assertNotNull(log.append("T", "k1", AT, Map.of("x", 1L)));
            assertNull(log.append("T", "k1", AT, Map.of("x", 2L)));
            assertNotNull(log.append("T", "k2", AT, Map.of()));
            assertEquals(2, log.size());
        }
        try (EventLog log = new EventLog(f)) {
            assertEquals(2, log.size());
            assertTrue(log.contains("k1"));
            assertEquals(1L, log.events().get(0).data().get("x"));
            assertNull(log.append("T", "k2", AT, Map.of()));
            assertFalse(log.truncatedTornLine());
        }
    }

    @Test
    void tornTrailingLineIsTruncatedAndAppendsContinue() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            log.append("T", "k1", AT, Map.of());
        }
        Files.writeString(f, "{\"seq\":2,\"type\":\"T\",\"ke", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        try (EventLog log = new EventLog(f)) {
            assertTrue(log.truncatedTornLine());
            assertEquals(1, log.size());
            assertNotNull(log.append("T", "k2", AT, Map.of()));
        }
        try (EventLog log = new EventLog(f)) {
            assertEquals(2, log.size());
            assertFalse(log.truncatedTornLine());
        }
    }

    @Test
    void corruptionBeforeTheLastLineFailsLoudly() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog log = new EventLog(f)) {
            log.append("T", "k1", AT, Map.of());
        }
        String good = Files.readString(f);
        Files.writeString(f, "garbage\n" + good, StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> new EventLog(f));
    }

    @Test
    void secondOpenOfSameLogIsRefused() throws Exception {
        Path f = dir.resolve("events.jsonl");
        try (EventLog ignored = new EventLog(f)) {
            assertThrows(IllegalStateException.class, () -> new EventLog(f));
        }
    }
}
