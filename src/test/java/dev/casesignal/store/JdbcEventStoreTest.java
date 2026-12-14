package dev.casesignal.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcEventStoreTest {
    private static final Instant AT = Instant.parse("2026-12-14T00:00:00Z");

    @TempDir
    Path dir;

    private String sqlite() {
        return "jdbc:sqlite:" + dir.resolve("casesignal.db").toAbsolutePath().toString().replace('\\', '/');
    }

    private JdbcEventStore open(String tenant) {
        return new JdbcEventStore(sqlite(), new Properties(), tenant);
    }

    @Test
    void appendsAreIdempotentAndDurable() {
        try (JdbcEventStore s = open("acme")) {
            assertNotNull(s.append("T", "k1", AT, Map.of("n", 1L, "s", "x")));
            assertNull(s.append("T", "k1", AT, Map.of()));
            assertEquals(1, s.size());
        }
        try (JdbcEventStore s = open("acme")) {
            assertEquals(1, s.size());
            assertTrue(s.contains("k1"));
            EventLog.Event e = s.events().get(0);
            assertEquals(1L, e.seq());
            assertEquals(Map.of("n", 1L, "s", "x"), e.data());
            assertEquals(AT, e.at());
        }
    }

    @Test
    void rolledBackTransactionStoresNothing() {
        try (JdbcEventStore s = open("acme")) {
            s.append("T", "before", AT, Map.of());
            assertThrows(IllegalStateException.class, () -> s.transaction(() -> {
                s.append("T", "x", AT, Map.of());
                s.append("T", "y", AT, Map.of());
                assertEquals(3, s.size());
                throw new IllegalStateException("boom");
            }));
            assertEquals(1, s.size());
            assertFalse(s.contains("x"));
            assertEquals(2L, s.append("T", "after", AT, Map.of()).seq());
        }
        try (JdbcEventStore s = open("acme")) {
            assertEquals(List.of("before", "after"), s.events().stream().map(EventLog.Event::key).toList());
        }
    }

    @Test
    void tenantsAreIsolated() {
        try (JdbcEventStore a = open("tenant-a"); JdbcEventStore b = open("tenant-b")) {
            a.append("T", "same-key", AT, Map.of("who", "a"));
            assertNotNull(b.append("T", "same-key", AT, Map.of("who", "b")), "keys are unique per tenant only");
            b.append("T", "only-b", AT, Map.of());
            assertEquals(1, a.size());
            assertTrue(a.refresh().isEmpty());
            assertEquals("a", a.events().get(0).data().get("who"));
            assertEquals(2, b.size());
            assertEquals(1L, b.events().get(0).seq(), "sequences are per tenant");
        }
    }

    @Test
    void invalidTenantOrUrlIsRejected() {
        for (String bad : new String[] {null, "", "UPPER", "-lead", "a b", "x".repeat(64), "a;drop"}) {
            assertThrows(IllegalArgumentException.class, () -> open(bad), String.valueOf(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> new JdbcEventStore("jdbc:h2:mem:x", null, "acme"));
    }

    @Test
    void independentlyOpenedStoresSeeEachOthersWrites() {
        try (JdbcEventStore a = open("acme"); JdbcEventStore b = open("acme")) {
            a.append("T", "from-a", AT, Map.of());
            assertEquals(List.of("from-a"), b.refresh().stream().map(EventLog.Event::key).toList());
            // b's transaction loads a's latest events first, so sequences never collide.
            a.append("T", "from-a-2", AT, Map.of());
            EventLog.Event e = b.append("T", "from-b", AT, Map.of());
            assertEquals(3L, e.seq());
            assertNull(b.append("T", "from-a-2", AT, Map.of()), "b knows a's key after loading");
            assertEquals(3, a.refresh().size() + 2);
        }
    }

    @Test
    void concurrentWritersNeitherDuplicateNorLoseEvents() throws Exception {
        assertConcurrentWriters(this::open);
    }

    static void assertConcurrentWriters(java.util.function.Function<String, EventStore> opener) throws Exception {
        String tenant = "conc-" + UUID.randomUUID().toString().substring(0, 8);
        int writers = 4, perWriter = 40, shared = 20;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int w = 0; w < writers; w++) {
                int id = w;
                Callable<Integer> task = () -> {
                    try (EventStore s = opener.apply(tenant)) {
                        start.await();
                        int added = 0;
                        for (int i = 0; i < perWriter; i++) {
                            int n = i;
                            added += s.transaction(() -> {
                                int c = 0;
                                if (s.append("T", "own-" + id + "-" + n, AT, Map.of()) != null) c++;
                                if (n < shared && s.append("T", "shared-" + n, AT, Map.of()) != null) c++;
                                return c;
                            });
                        }
                        return added;
                    }
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> f : results) total += f.get(120, TimeUnit.SECONDS);
            assertEquals(writers * perWriter + shared, total, "each shared key is stored exactly once");
            try (EventStore s = opener.apply(tenant)) {
                List<EventLog.Event> all = s.events();
                assertEquals(writers * perWriter + shared, all.size());
                Set<String> keys = new HashSet<>();
                for (int i = 0; i < all.size(); i++) {
                    assertEquals(i + 1L, all.get(i).seq(), "contiguous sequence");
                    assertTrue(keys.add(all.get(i).key()));
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void exportAndLegacyImportPreserveEventsWithoutTouchingTheSource() throws Exception {
        Path legacy = dir.resolve("legacy.jsonl");
        try (EventLog log = new EventLog(legacy)) {
            log.append("CASE_INGESTED", "case:1", AT, Map.of("caseId", "1"));
            log.append("LINK_DECIDED", "decide:x:1", AT.plusSeconds(5), Map.of("agent", "ana"));
        }
        byte[] before = Files.readAllBytes(legacy);
        try (JdbcEventStore s = open("migrated")) {
            assertEquals(2, EventStores.importJsonl(legacy, s));
            assertEquals(0, EventStores.importJsonl(legacy, s), "re-import is a no-op");
            assertEquals(EventLog.readOnly(legacy), s.events());
            Path backup = dir.resolve("backup.jsonl");
            s.export(backup);
            assertEquals(s.events(), EventLog.readOnly(backup));
            assertThrows(UncheckedIOException.class, () -> s.export(backup));
        }
        assertArrayEquals(before, Files.readAllBytes(legacy));
        assertTrue(Files.exists(legacy));
    }

    // ------------------------------------------------------------------ PostgreSQL (opt-in)

    private static String pgUrl() {
        return System.getenv("CASESIGNAL_TEST_JDBC_URL");
    }

    private static EventStore openPg(String tenant) {
        Properties p = new Properties();
        if (System.getenv("CASESIGNAL_TEST_DB_USER") != null) p.setProperty("user", System.getenv("CASESIGNAL_TEST_DB_USER"));
        if (System.getenv("CASESIGNAL_TEST_DB_PASSWORD") != null) {
            p.setProperty("password", System.getenv("CASESIGNAL_TEST_DB_PASSWORD"));
        }
        return new JdbcEventStore(pgUrl(), p, tenant);
    }

    @Test
    void postgresRollbackIsolationAndConcurrency() throws Exception {
        assumeTrue(pgUrl() != null && pgUrl().startsWith("jdbc:postgresql:"),
                "set CASESIGNAL_TEST_JDBC_URL (and CASESIGNAL_TEST_DB_USER/PASSWORD) to run");
        String t = "pg-" + UUID.randomUUID().toString().substring(0, 8);
        try (EventStore a = openPg(t); EventStore other = openPg(t + "-other")) {
            a.append("T", "k", AT, Map.of("n", 1L));
            assertThrows(IllegalStateException.class, () -> a.transaction(() -> {
                a.append("T", "x", AT, Map.of());
                throw new IllegalStateException("boom");
            }));
            assertEquals(1, a.size());
            assertNotNull(other.append("T", "k", AT, Map.of()));
        }
        try (EventStore a = openPg(t)) {
            assertEquals(List.of("k"), a.events().stream().map(EventLog.Event::key).toList());
        }
        assertConcurrentWriters(JdbcEventStoreTest::openPg);
    }
}
