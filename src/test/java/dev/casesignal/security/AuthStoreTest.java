package dev.casesignal.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AuthStoreTest {
    @TempDir Path directory;
    private static final String PASSWORD = "Strong test passphrase 123!";
    private AuthStore store() { return new AuthStore("jdbc:sqlite:" + directory.resolve("identity.db"),new Properties(),Clock.systemUTC()); }

    @Test void sessionsAndServiceKeysBindTenantAndNeverPersistRawCredentials() throws Exception {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha","admin",PASSWORD);
        store.bootstrap("beta","admin",PASSWORD);
        AuthStore.Session session = store.login("alpha","ADMIN",PASSWORD);
        assertEquals("alpha",store.authenticateSession(session.token()).principal().tenantId());
        Map<String,Object> key = store.issueKey(admin,"Salesforce",Role.INGESTOR,30);
        Principal service = store.authenticateKey((String)key.get("token"));
        assertEquals("alpha",service.tenantId()); assertEquals(Role.INGESTOR,service.role()); assertTrue(service.service());
        try (Connection c = DriverManager.getConnection(store.jdbcUrl()); Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("SELECT token_hash FROM cs_sessions")) { assertTrue(r.next()); assertNotEquals(session.token(),r.getString(1)); }
            try (ResultSet r = s.executeQuery("SELECT token_hash FROM cs_api_keys")) { assertTrue(r.next()); assertNotEquals(key.get("token"),r.getString(1)); }
            try (ResultSet r = s.executeQuery("SELECT password_hash,salt,iterations FROM cs_users")) { assertTrue(r.next()); assertNotEquals(PASSWORD,r.getString(1)); assertFalse(r.getString(2).isBlank()); assertTrue(r.getInt(3)>=600_000); }
        }
        assertFalse(store.keys(admin).get(0).containsKey("token"));
        assertFalse(store.users(admin).get(0).containsKey("password_hash"));
    }

    @Test void privilegeChangesRevokeAllSessionsAndKeys() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha","admin",PASSWORD);
        Principal second = store.createUser(admin,"second-admin",PASSWORD,Role.ADMIN);
        AuthStore.Session signed = store.login("alpha","second-admin",PASSWORD);
        String key = (String)store.issueKey(second,"automation",Role.AGENT,1).get("token");
        store.updateUser(admin,second.userId(),Role.VIEWER,true);
        assertThrows(AuthException.class,()->store.authenticateSession(signed.token()));
        assertThrows(AuthException.class,()->store.authenticateKey(key));
        assertEquals(Role.VIEWER,store.login("alpha","second-admin",PASSWORD).principal().role());
        AuthException denied = assertThrows(AuthException.class,()->store.createUser(
                store.login("alpha","second-admin",PASSWORD).principal(),"another",PASSWORD,Role.ADMIN));
        assertEquals(403,denied.status);
    }

    @Test void passwordRotationInvalidatesOldCredentialsAndExistingSessions() {
        AuthStore store = store(); Principal admin = store.bootstrap("alpha","admin",PASSWORD);
        AuthStore.Session before = store.login("alpha","admin",PASSWORD);
        String key = (String)store.issueKey(admin,"integration",Role.AGENT,1).get("token");
        String next = "A different long passphrase 456!";
        store.changePassword(admin,PASSWORD,next);
        assertThrows(AuthException.class,()->store.authenticateSession(before.token()));
        assertThrows(AuthException.class,()->store.authenticateKey(key));
        assertThrows(AuthException.class,()->store.login("alpha","admin",PASSWORD));
        assertEquals(admin.userId(),store.login("alpha","admin",next).principal().userId());
    }

    @Test void lastAdministratorCannotBeDisabledAndOtherTenantUsersStayHidden() {
        AuthStore store = store(); Principal alpha = store.bootstrap("alpha","admin",PASSWORD);
        Principal beta = store.bootstrap("beta","private-admin",PASSWORD);
        assertEquals(1,store.users(alpha).size());
        assertEquals(409,assertThrows(AuthException.class,()->store.updateUser(alpha,alpha.userId(),Role.AGENT,true)).status);
        assertEquals(404,assertThrows(AuthException.class,()->store.updateUser(alpha,beta.userId(),Role.ADMIN,false)).status);
        assertEquals(409,assertThrows(AuthException.class,()->store.bootstrap("alpha","replacement",PASSWORD)).status);
    }

    @Test void failedLoginLockoutSurvivesProcessReplacement() {
        AuthStore store = store(); store.bootstrap("alpha","admin",PASSWORD);
        for (int i=0;i<5;i++) assertThrows(AuthException.class,()->store.login("alpha","admin","wrong password"));
        assertThrows(AuthException.class,()->store().login("alpha","admin",PASSWORD));
    }

    @Test void idleSessionAndApiKeyExpiryAreEnforced() {
        class MutableClock extends Clock {
            Instant time=Instant.parse("2026-01-01T00:00:00Z");
            public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId zone){return this;}
            public Instant instant(){return time;}
        }
        MutableClock clock = new MutableClock();
        AuthStore store = new AuthStore("jdbc:sqlite:"+directory.resolve("expiry.db"),new Properties(),clock);
        Principal admin=store.bootstrap("alpha","admin",PASSWORD);
        AuthStore.Session session=store.login("alpha","admin",PASSWORD);
        String key=(String)store.issueKey(admin,"short-lived",Role.VIEWER,1).get("token");
        clock.time=clock.time.plus(Duration.ofMinutes(31));
        assertThrows(AuthException.class,()->store.authenticateSession(session.token()));
        assertEquals(Role.VIEWER,store.authenticateKey(key).role());
        clock.time=clock.time.plus(Duration.ofDays(1));
        assertThrows(AuthException.class,()->store.authenticateKey(key));
    }

    @Test void identitiesRejectPathTraversalAndSqlInjectionSyntax() {
        assertThrows(IllegalArgumentException.class,()->AuthStore.tenant("../another"));
        assertThrows(IllegalArgumentException.class,()->AuthStore.username("' OR 1=1 --"));
        assertThrows(IllegalArgumentException.class,()->Passwords.hash("short"));
    }
}
