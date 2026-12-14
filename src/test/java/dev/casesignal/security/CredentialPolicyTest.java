package dev.casesignal.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Account failure policy, stale-credential re-checks, work-factor upgrade and service-key limits. */
class CredentialPolicyTest {
    @TempDir Path directory;
    private static final String PASSWORD = "Strong test passphrase 123!";
    private static final String OTHER = "Another strong passphrase 456!";

    static final class MutableClock extends Clock {
        volatile Instant time = Instant.parse("2026-01-01T00:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return time; }
        void advance(Duration d) { time = time.plus(d); }
    }

    private final MutableClock clock = new MutableClock();

    private AuthStore store() {
        return new AuthStore("jdbc:sqlite:" + directory.resolve("identity.db"), new Properties(), clock);
    }

    private long column(AuthStore store, String sql, String userId) throws Exception {
        try (Connection c = DriverManager.getConnection(store.jdbcUrl()); PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, userId);
            try (ResultSet r = s.executeQuery()) { assertTrue(r.next()); return r.getLong(1); }
        }
    }

    private void failLogins(AuthStore store, int n) {
        for (int i = 0; i < n; i++) assertEquals(401, assertThrows(AuthException.class, () -> store.login("alpha", "admin", "wrong password!!")).status);
    }

    @Test void attemptsWhileLockedDoNotExtendTheLock() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        failLogins(store, AuthStore.MAX_FAILURES);
        long lockedUntil = column(store, "SELECT locked_until FROM cs_users WHERE user_id=?", admin.userId());
        assertEquals(clock.millis() + AuthStore.LOCK_TTL, lockedUntil);
        clock.advance(Duration.ofMinutes(10));
        failLogins(store, 20); // an attacker keeps trying during the lock
        assertThrows(AuthException.class, () -> store.login("alpha", "admin", PASSWORD)); // correct password still refused
        assertEquals(lockedUntil, column(store, "SELECT locked_until FROM cs_users WHERE user_id=?", admin.userId()));
        assertEquals(AuthStore.MAX_FAILURES, column(store, "SELECT failures FROM cs_users WHERE user_id=?", admin.userId()));
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertEquals(admin.userId(), store.login("alpha", "admin", PASSWORD).principal().userId());
    }

    @Test void anExpiredLockRestartsTheCount() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        failLogins(store, AuthStore.MAX_FAILURES);
        clock.advance(Duration.ofMinutes(16));
        failLogins(store, 1); // previously re-locked immediately because failures never decayed
        assertEquals(1, column(store, "SELECT failures FROM cs_users WHERE user_id=?", admin.userId()));
        assertEquals(0, column(store, "SELECT locked_until FROM cs_users WHERE user_id=?", admin.userId()));
        failLogins(store, AuthStore.MAX_FAILURES - 2);
        assertNotNull(store.login("alpha", "admin", PASSWORD)); // four failures: not locked, success resets
        assertEquals(0, column(store, "SELECT failures FROM cs_users WHERE user_id=?", admin.userId()));
    }

    @Test void wrongCurrentPasswordsCountTowardTheAccountLock() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        AuthStore.Session session = store.login("alpha", "admin", PASSWORD);
        for (int i = 0; i < AuthStore.MAX_FAILURES - 1; i++) {
            assertEquals(401, assertThrows(AuthException.class, () -> store.changePassword(admin, "a wrong guess!!", OTHER)).status);
        }
        AuthException locked = assertThrows(AuthException.class, () -> store.changePassword(admin, "a wrong guess!!", OTHER));
        assertEquals(429, locked.status);
        assertEquals("account_locked", locked.code);
        assertThrows(AuthException.class, () -> store.authenticateSession(session.token())); // stolen session ends
        assertEquals(429, assertThrows(AuthException.class, () -> store.changePassword(admin, PASSWORD, OTHER)).status);
        assertThrows(AuthException.class, () -> store.login("alpha", "admin", PASSWORD));
        clock.advance(Duration.ofMinutes(16));
        store.changePassword(admin, PASSWORD, OTHER);
        assertNotNull(store.login("alpha", "admin", OTHER));
        assertTrue(store.securityAudit(admin, 50).stream().anyMatch(e -> "ACCOUNT_LOCKED".equals(e.get("type"))));
    }

    @Test void loginAndPasswordFailuresShareOneCounter() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        failLogins(store, 3);
        assertEquals(401, assertThrows(AuthException.class, () -> store.changePassword(admin, "a wrong guess!!", OTHER)).status);
        assertEquals(429, assertThrows(AuthException.class, () -> store.changePassword(admin, "a wrong guess!!", OTHER)).status);
    }

    @Test void staleLoginVerificationNeverOpensASession() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        Principal agent = store.createUser(admin, "operator", PASSWORD, Role.AGENT);
        AuthStore.VerifiedLogin verified = store.verifyLogin("alpha", "operator", PASSWORD);
        store.changePassword(agent, PASSWORD, OTHER); // commits between hash check and session insert
        assertThrows(AuthException.class, () -> store.openSession(verified));

        AuthStore.VerifiedLogin again = store.verifyLogin("alpha", "operator", OTHER);
        store.updateUser(admin, agent.userId(), Role.AGENT, false);
        assertThrows(AuthException.class, () -> store.openSession(again));
    }

    @Test void stalePasswordChangeIsRefused() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        AuthStore.PendingPasswordChange first = store.preparePasswordChange(admin, PASSWORD, OTHER);
        AuthStore.PendingPasswordChange second = store.preparePasswordChange(admin, PASSWORD, "Third strong passphrase 789!");
        store.commitPasswordChange(first);
        assertThrows(AuthException.class, () -> store.commitPasswordChange(second));
        assertNotNull(store.login("alpha", "admin", OTHER));
        assertThrows(AuthException.class, () -> store.login("alpha", "admin", "Third strong passphrase 789!"));
    }

    @Test void olderWorkFactorStillVerifiesAndIsUpgradedOnLogin() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        Passwords.Hash old = Passwords.hash(PASSWORD, Passwords.MIN_ITERATIONS);
        setHash(store, admin.userId(), old);
        AuthStore.Session session = store.login("alpha", "admin", PASSWORD);
        assertEquals(Passwords.ITERATIONS, column(store, "SELECT iterations FROM cs_users WHERE user_id=?", admin.userId()));
        assertNotNull(store.authenticateSession(session.token())); // rehash keeps the session it created
        assertNotNull(store.login("alpha", "admin", PASSWORD));

        setHash(store, admin.userId(), new Passwords.Hash(old.salt(), old.digest(), Passwords.MIN_ITERATIONS - 1));
        assertThrows(AuthException.class, () -> store.login("alpha", "admin", PASSWORD));
        assertFalse(Passwords.verify(PASSWORD, new Passwords.Hash(old.salt(), old.digest(), Passwords.MAX_ITERATIONS + 1)));
        assertThrows(IllegalArgumentException.class, () -> Passwords.hash(PASSWORD, Passwords.MIN_ITERATIONS - 1));
    }

    private static void setHash(AuthStore store, String userId, Passwords.Hash h) throws Exception {
        try (Connection c = DriverManager.getConnection(store.jdbcUrl());
             PreparedStatement s = c.prepareStatement("UPDATE cs_users SET salt=?,password_hash=?,iterations=? WHERE user_id=?")) {
            s.setString(1, h.salt()); s.setString(2, h.digest()); s.setInt(3, h.iterations()); s.setString(4, userId);
            assertEquals(1, s.executeUpdate());
        }
    }

    @Test void serviceCredentialsCannotAdministerAndKeysCannotBeAdmin() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        assertThrows(IllegalArgumentException.class, () -> store.issueKey(admin, "root-key", Role.ADMIN, 30));
        Principal service = store.authenticateKey((String) store.issueKey(admin, "intake", Role.INGESTOR, 30).get("token"));
        Principal forgedAdminService = new Principal("alpha", service.userId(), service.username(), Role.ADMIN, true);
        for (Principal p : List.of(service, forgedAdminService)) {
            assertEquals(403, assertThrows(AuthException.class, () -> store.users(p)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.keys(p)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.createUser(p, "intruder", PASSWORD, Role.ADMIN)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.updateUser(p, admin.userId(), Role.VIEWER, false)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.issueKey(p, "more", Role.AGENT, 1)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.revokeKey(p, service.userId())).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.securityAudit(p, 10)).status);
            assertEquals(403, assertThrows(AuthException.class, () -> store.changePassword(p, PASSWORD, OTHER)).status);
        }
        // A legacy ADMIN key written before the restriction no longer authenticates.
        String legacy = (String) store.issueKey(admin, "legacy", Role.AGENT, 30).get("token");
        try (Connection c = DriverManager.getConnection(store.jdbcUrl());
             PreparedStatement s = c.prepareStatement("UPDATE cs_api_keys SET role='ADMIN' WHERE label='legacy'")) {
            assertEquals(1, s.executeUpdate());
        }
        assertThrows(AuthException.class, () -> store.authenticateKey(legacy));
    }

    @Test void concurrentSessionTouchesNeverFailAValidSession() throws Exception {
        AuthStore first = store(); first.bootstrap("alpha", "admin", PASSWORD);
        AuthStore second = store(); // separate instance, same database
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 3; i++) tokens.add(first.login("alpha", "admin", PASSWORD).token());
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            for (int round = 0; round < 5; round++) {
                clock.advance(Duration.ofSeconds(61)); // every request in the round wants to refresh last_seen
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Principal>> results = new ArrayList<>();
                for (int t = 0; t < 32; t++) {
                    AuthStore store = t % 2 == 0 ? first : second; String token = tokens.get(t % tokens.size());
                    results.add(pool.submit(() -> { start.await(); return store.authenticateSession(token).principal(); }));
                }
                start.countDown();
                for (Future<Principal> f : results) assertEquals("alpha", f.get(60, TimeUnit.SECONDS).tenantId());
            }
        } finally { pool.shutdownNow(); }
        clock.advance(Duration.ofMinutes(29)); // touched in the last round, so still inside the idle window
        for (String token : tokens) assertNotNull(first.authenticateSession(token));
    }

    @Test void auditRecordsUpgradeWithoutLeakingSecrets() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha", "admin", PASSWORD);
        setHash(store, admin.userId(), Passwords.hash(PASSWORD, Passwords.MIN_ITERATIONS));
        store.login("alpha", "admin", PASSWORD);
        List<Map<String, Object>> events = store.securityAudit(admin, 50);
        assertTrue(events.stream().anyMatch(e -> "PASSWORD_REHASHED".equals(e.get("type"))));
        assertTrue(events.stream().noneMatch(e -> e.toString().contains(PASSWORD)));
    }
}
