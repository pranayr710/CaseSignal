package dev.casesignal.security;

import java.sql.*;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persistent identities, hashed bearer credentials and revocable browser sessions.
 *
 * <p><b>Failure policy (per account).</b> Wrong passwords at login and wrong current passwords at
 * password change share one counter. {@value #MAX_FAILURES} consecutive failures lock the account
 * for 15 minutes. Attempts while locked are rejected without counting and never extend the lock.
 * The first failure after a lock expires starts a fresh count. A success resets the count. A lock
 * caused by password-change failures also ends the account's browser sessions.
 *
 * <p><b>Hashing outside locks.</b> PBKDF2 always runs outside write transactions. The write that
 * follows re-reads the stored hash and refuses to continue if it changed in between (a concurrent
 * password change, deactivation or lock), so a stale verification never yields a session or a new
 * password.
 *
 * <p><b>Transactions.</b> On SQLite, write transactions start with {@code BEGIN IMMEDIATE} so they
 * wait on the busy timeout instead of failing a read-to-write upgrade; read-only work uses plain
 * deferred transactions. On PostgreSQL, tenant-scoped writes serialize on the tenant row.
 */
public final class AuthStore {
    private static final Logger LOG = Logger.getLogger(AuthStore.class.getName());
    private static final long SESSION_TTL = Duration.ofHours(8).toMillis();
    private static final long IDLE_TTL = Duration.ofMinutes(30).toMillis();
    static final long LOCK_TTL = Duration.ofMinutes(15).toMillis();
    static final int MAX_FAILURES = 5;
    private static final long TOUCH_INTERVAL = 60_000;
    private final String url;
    private final boolean sqlite;
    private final Properties properties;
    private final Clock clock;
    private final Passwords.Hash dummy = Passwords.hash(Passwords.token());

    public record Session(Principal principal, String token, String csrfToken, long expiresAt) { }
    private record User(Principal principal, Passwords.Hash password, boolean active, long lockedUntil) { }
    public record Authenticated(Principal principal, String csrfToken) { }
    /** A login whose password check passed; {@link #openSession} re-validates it under the write lock. */
    record VerifiedLogin(Principal principal, Passwords.Hash verified, Passwords.Hash upgrade) { }
    /** A password change whose current password passed; {@link #commitPasswordChange} re-validates it. */
    record PendingPasswordChange(Principal principal, Passwords.Hash verified, Passwords.Hash replacement) { }
    private record SessionRow(Authenticated authenticated, long lastSeen) { }

    public AuthStore(String jdbcUrl, Properties properties, Clock clock) {
        this.url = Objects.requireNonNull(jdbcUrl);
        this.sqlite = url.startsWith("jdbc:sqlite:");
        this.properties = new Properties(); this.properties.putAll(properties);
        this.clock = Objects.requireNonNull(clock);
        transaction(c -> {
            execute(c, "CREATE TABLE IF NOT EXISTS cs_auth_tenants (tenant_id VARCHAR(48) PRIMARY KEY, version BIGINT NOT NULL)");
            execute(c, "CREATE TABLE IF NOT EXISTS cs_users (tenant_id VARCHAR(48) NOT NULL, user_id VARCHAR(36) NOT NULL, username VARCHAR(64) NOT NULL, salt TEXT NOT NULL, password_hash TEXT NOT NULL, iterations INTEGER NOT NULL, role VARCHAR(16) NOT NULL, active INTEGER NOT NULL, failures INTEGER NOT NULL DEFAULT 0, locked_until BIGINT NOT NULL DEFAULT 0, created_at BIGINT NOT NULL, PRIMARY KEY(tenant_id,user_id), UNIQUE(tenant_id,username))");
            execute(c, "CREATE TABLE IF NOT EXISTS cs_sessions (token_hash VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(48) NOT NULL, user_id VARCHAR(36) NOT NULL, csrf_token VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, last_seen BIGINT NOT NULL, FOREIGN KEY(tenant_id,user_id) REFERENCES cs_users(tenant_id,user_id))");
            execute(c, "CREATE TABLE IF NOT EXISTS cs_api_keys (key_id VARCHAR(36) PRIMARY KEY, token_hash VARCHAR(64) NOT NULL UNIQUE, tenant_id VARCHAR(48) NOT NULL, user_id VARCHAR(36) NOT NULL, label VARCHAR(64) NOT NULL, role VARCHAR(16) NOT NULL, active INTEGER NOT NULL, expires_at BIGINT NOT NULL, created_at BIGINT NOT NULL, FOREIGN KEY(tenant_id,user_id) REFERENCES cs_users(tenant_id,user_id))");
            execute(c, "CREATE INDEX IF NOT EXISTS cs_sessions_expiry ON cs_sessions(expires_at)");
            execute(c, "CREATE TABLE IF NOT EXISTS cs_security_audit (audit_id VARCHAR(36) PRIMARY KEY,tenant_id VARCHAR(48) NOT NULL,actor VARCHAR(100) NOT NULL,action VARCHAR(64) NOT NULL,target VARCHAR(100) NOT NULL,occurred_at BIGINT NOT NULL)");
            return null;
        });
        if (sqlite) {
            try (Connection c = DriverManager.getConnection(url, this.properties); Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
            } catch (SQLException error) { throw database(error); }
        }
    }

    public String jdbcUrl() { return url; }
    public Properties jdbcProperties() { Properties copy = new Properties(); copy.putAll(properties); return copy; }
    public boolean ready() {
        try { return read(c -> { try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT 1")) { return r.next(); } catch (SQLException e) { throw database(e); } }); }
        catch (IllegalStateException error) { return false; }
    }
    public boolean hasUsers() { return read(c -> count(c, "SELECT COUNT(*) FROM cs_users") > 0); }
    public static String tenant(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException("Tenant must start with a lowercase letter and contain at most 48 lowercase letters, digits or hyphens");
        return value;
    }
    public static String username(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.@-]{2,63}")) throw new IllegalArgumentException("Username must contain 3 to 64 letters, digits, dots, @, underscores or hyphens");
        return value.toLowerCase(Locale.ROOT);
    }

    /** Offline bootstrap only creates the first administrator of a tenant; never resets an account. */
    public Principal bootstrap(String tenantId, String name, String password) {
        tenant(tenantId); name = username(name); Passwords.Hash hash = Passwords.hash(password);
        String user = name;
        return transaction(c -> {
            update(c, "INSERT INTO cs_auth_tenants(tenant_id,version) VALUES (?,0) ON CONFLICT(tenant_id) DO NOTHING", tenantId);
            lockTenant(c, tenantId);
            if (count(c, "SELECT COUNT(*) FROM cs_users WHERE tenant_id=?", tenantId) != 0) throw new AuthException(409, "already_initialized", "Tenant already has users; use account administration");
            Principal created = insertUser(c, tenantId, user, hash, Role.ADMIN);
            audit(c, tenantId, "system:bootstrap", "TENANT_INITIALIZED", created.userId()); return created;
        });
    }
    public Principal createUser(Principal administrator, String name, String password, Role role) {
        admin(administrator); String user = username(name); Objects.requireNonNull(role); Passwords.Hash hash = Passwords.hash(password);
        return transaction(c -> {
            lockTenant(c, administrator.tenantId());
            if (count(c,"SELECT COUNT(*) FROM cs_users WHERE tenant_id=?",administrator.tenantId()) >= 1000) throw new AuthException(413,"user_capacity","A workspace supports at most 1,000 users");
            if (count(c, "SELECT COUNT(*) FROM cs_users WHERE tenant_id=? AND username=?", administrator.tenantId(), user) > 0) throw new AuthException(409, "username_exists", "Username already exists");
            Principal created = insertUser(c, administrator.tenantId(), user, hash, role);
            audit(c, administrator.tenantId(), administrator.actor(), "USER_CREATED", created.userId()); return created;
        });
    }
    private Principal insertUser(Connection c, String tenantId, String name, Passwords.Hash hash, Role role) {
        String id = UUID.randomUUID().toString();
        update(c, "INSERT INTO cs_users(tenant_id,user_id,username,salt,password_hash,iterations,role,active,created_at) VALUES (?,?,?,?,?,?,?,1,?)",
                tenantId, id, name, hash.salt(), hash.digest(), hash.iterations(), role.name(), clock.millis());
        return new Principal(tenantId, id, name, role, false);
    }
    public List<Map<String,Object>> users(Principal administrator) {
        admin(administrator);
        return read(c -> {
            List<Map<String,Object>> result = new ArrayList<>();
            try (PreparedStatement s = prepared(c, "SELECT user_id,username,role,active,locked_until FROM cs_users WHERE tenant_id=? ORDER BY username", administrator.tenantId()); ResultSet r = s.executeQuery()) {
                while (r.next()) result.add(Map.of("userId", r.getString(1), "username", r.getString(2), "role", r.getString(3), "active", r.getInt(4) == 1, "lockedUntil", r.getLong(5)));
                return result;
            } catch (SQLException e) { throw database(e); }
        });
    }
    public void updateUser(Principal administrator, String userId, Role role, boolean active) {
        admin(administrator); Objects.requireNonNull(role);
        transaction(c -> {
            lockTenant(c, administrator.tenantId());
            User existing = userById(c, administrator.tenantId(), userId);
            if (existing == null) throw new AuthException(404, "not_found", "User not found");
            if (existing.active() && existing.principal().role() == Role.ADMIN && (!active || role != Role.ADMIN)
                    && count(c, "SELECT COUNT(*) FROM cs_users WHERE tenant_id=? AND role='ADMIN' AND active=1", administrator.tenantId()) <= 1) {
                throw new AuthException(409, "last_administrator", "Keep at least one active administrator");
            }
            update(c, "UPDATE cs_users SET role=?,active=?,failures=0,locked_until=0 WHERE tenant_id=? AND user_id=?", role.name(), active ? 1 : 0, administrator.tenantId(), userId);
            revokeUserCredentials(c, administrator.tenantId(), userId);
            audit(c, administrator.tenantId(), administrator.actor(), "USER_ACCESS_CHANGED", userId); return null;
        });
    }

    // ------------------------------------------------------------------ password change

    public void changePassword(Principal principal, String currentPassword, String replacement) {
        commitPasswordChange(preparePasswordChange(principal, currentPassword, replacement));
    }

    /** Hashes and verifies outside any write lock; records a failure when the current password is wrong. */
    PendingPasswordChange preparePasswordChange(Principal principal, String currentPassword, String replacement) {
        if (principal == null || principal.service()) throw AuthException.forbidden();
        Passwords.Hash next = Passwords.hash(replacement);
        User user = read(c -> userById(c, principal.tenantId(), principal.userId()));
        long now = clock.millis();
        if (user == null || !user.active()) throw AuthException.unauthorized();
        if (user.lockedUntil() > now) throw locked();
        if (!Passwords.verify(currentPassword, user.password())) {
            boolean lockedNow = transaction(c -> {
                boolean l = recordFailure(c, user.principal(), now);
                if (l) {
                    update(c, "DELETE FROM cs_sessions WHERE tenant_id=? AND user_id=?", principal.tenantId(), principal.userId());
                    audit(c, principal.tenantId(), "system:auth", "ACCOUNT_LOCKED", principal.userId());
                }
                return l;
            });
            throw lockedNow ? locked() : AuthException.unauthorized();
        }
        return new PendingPasswordChange(user.principal(), user.password(), next);
    }

    void commitPasswordChange(PendingPasswordChange change) {
        Principal p = change.principal();
        transaction(c -> {
            lockTenant(c, p.tenantId());
            User current = userById(c, p.tenantId(), p.userId());
            if (!unchanged(current, change.verified(), clock.millis())) throw AuthException.unauthorized();
            Passwords.Hash hash = change.replacement();
            update(c, "UPDATE cs_users SET salt=?,password_hash=?,iterations=?,failures=0,locked_until=0 WHERE tenant_id=? AND user_id=?", hash.salt(), hash.digest(), hash.iterations(), p.tenantId(), p.userId());
            revokeUserCredentials(c, p.tenantId(), p.userId());
            audit(c, p.tenantId(), p.actor(), "PASSWORD_CHANGED", p.userId()); return null;
        });
    }

    private void revokeUserCredentials(Connection c, String tenantId, String userId) {
        update(c, "DELETE FROM cs_sessions WHERE tenant_id=? AND user_id=?", tenantId, userId);
        update(c, "UPDATE cs_api_keys SET active=0 WHERE tenant_id=? AND user_id=?", tenantId, userId);
    }

    // ------------------------------------------------------------------ login and sessions

    public Session login(String tenantId, String name, String password) {
        return openSession(verifyLogin(tenantId, name, password));
    }

    /** Password check outside any write lock. Unknown users cost the same hash as known ones. */
    VerifiedLogin verifyLogin(String tenantId, String name, String password) {
        tenant(tenantId); String userName = username(name);
        User user = read(c -> userByName(c, tenantId, userName));
        boolean verified = Passwords.verify(password, user == null ? dummy : user.password());
        long now = clock.millis();
        if (user == null || !user.active() || user.lockedUntil() > now) throw AuthException.unauthorized();
        if (!verified) {
            transaction(c -> {
                if (recordFailure(c, user.principal(), now)) audit(c, tenantId, "system:auth", "ACCOUNT_LOCKED", user.principal().userId());
                return null;
            });
            throw AuthException.unauthorized();
        }
        Passwords.Hash upgrade = null;
        if (Passwords.needsRehash(user.password())) {
            try { upgrade = Passwords.hash(password); } catch (IllegalArgumentException outsidePolicy) { upgrade = null; }
        }
        return new VerifiedLogin(user.principal(), user.password(), upgrade);
    }

    /** Creates the session only if the verified hash is still current and the account usable. */
    Session openSession(VerifiedLogin login) {
        String tenantId = login.principal().tenantId(), userId = login.principal().userId();
        String token = Passwords.token(), csrf = Passwords.token();
        return transaction(c -> {
            long now = clock.millis();
            User current = userById(c, tenantId, userId);
            if (!unchanged(current, login.verified(), now)) throw AuthException.unauthorized();
            if (login.upgrade() != null) {
                Passwords.Hash h = login.upgrade();
                update(c, "UPDATE cs_users SET salt=?,password_hash=?,iterations=? WHERE tenant_id=? AND user_id=?", h.salt(), h.digest(), h.iterations(), tenantId, userId);
                audit(c, tenantId, "system:auth", "PASSWORD_REHASHED", userId);
            }
            update(c, "UPDATE cs_users SET failures=0,locked_until=0 WHERE tenant_id=? AND user_id=?", tenantId, userId);
            update(c, "DELETE FROM cs_sessions WHERE expires_at<=? OR last_seen<=?", now, now - IDLE_TTL);
            update(c,"DELETE FROM cs_sessions WHERE token_hash IN (SELECT token_hash FROM cs_sessions WHERE tenant_id=? AND user_id=? ORDER BY created_at DESC LIMIT 100000 OFFSET 9)",tenantId,userId);
            update(c, "INSERT INTO cs_sessions(token_hash,tenant_id,user_id,csrf_token,created_at,expires_at,last_seen) VALUES (?,?,?,?,?,?,?)", Passwords.digest(token), tenantId, userId, csrf, now, now + SESSION_TTL, now);
            audit(c, tenantId, current.principal().actor(), "LOGIN_SUCCEEDED", userId);
            return new Session(current.principal(), token, csrf, now + SESSION_TTL);
        });
    }

    public Authenticated authenticateSession(String token) {
        if (token == null || token.length() > 128) throw AuthException.unauthorized();
        String digest = Passwords.digest(token); long now = clock.millis();
        SessionRow row = read(c -> {
            try (PreparedStatement s = prepared(c, "SELECT u.tenant_id,u.user_id,u.username,u.role,s.csrf_token,s.last_seen FROM cs_sessions s JOIN cs_users u ON u.tenant_id=s.tenant_id AND u.user_id=s.user_id WHERE s.token_hash=? AND s.expires_at>? AND s.last_seen>? AND u.active=1", digest, now, now - IDLE_TTL); ResultSet r = s.executeQuery()) {
                if (!r.next()) throw AuthException.unauthorized();
                Principal p = new Principal(r.getString(1), r.getString(2), r.getString(3), Role.valueOf(r.getString(4)), false);
                return new SessionRow(new Authenticated(p, r.getString(5)), r.getLong(6));
            } catch (SQLException e) { throw database(e); }
        });
        if (row.lastSeen() <= now - TOUCH_INTERVAL) touch(digest, now);
        return row.authenticated();
    }

    /** Best-effort idle-timer refresh in its own single-statement write; never fails a valid request. */
    private void touch(String digest, long now) {
        try {
            transaction(c -> update(c, "UPDATE cs_sessions SET last_seen=? WHERE token_hash=? AND last_seen<?", now, digest, now));
        } catch (IllegalStateException busy) {
            LOG.log(Level.WARNING, "session activity refresh skipped", busy);
        }
    }

    public void logout(String token) {
        if (token != null) transaction(c -> { update(c, "DELETE FROM cs_sessions WHERE token_hash=?", Passwords.digest(token)); return null; });
    }

    // ------------------------------------------------------------------ service keys

    /** Keys are for integrations: never ADMIN, and only an interactive administrator may issue them. */
    public Map<String,Object> issueKey(Principal administrator, String label, Role role, int days) {
        admin(administrator); Objects.requireNonNull(role);
        if (role == Role.ADMIN) throw new IllegalArgumentException("API keys cannot have the ADMIN role");
        if (label == null || !label.matches("[A-Za-z0-9][A-Za-z0-9_. -]{0,63}") || days < 1 || days > 90) throw new IllegalArgumentException("Provide a 1–64 character key label and expiry of 1–90 days");
        String token = "cs_" + Passwords.token(), id = UUID.randomUUID().toString(); long expires = clock.millis() + Duration.ofDays(days).toMillis();
        transaction(c -> { update(c, "INSERT INTO cs_api_keys(key_id,token_hash,tenant_id,user_id,label,role,active,expires_at,created_at) VALUES (?,?,?,?,?,?,1,?,?)", id, Passwords.digest(token), administrator.tenantId(), administrator.userId(), label, role.name(), expires, clock.millis()); audit(c, administrator.tenantId(), administrator.actor(), "API_KEY_CREATED", id); return null; });
        return Map.of("keyId", id, "token", token, "label", label, "role", role.name(), "expiresAt", expires);
    }
    /** Legacy ADMIN-role keys stored before the restriction no longer authenticate. */
    public Principal authenticateKey(String token) {
        if (token == null || token.length() > 128 || !token.startsWith("cs_")) throw AuthException.unauthorized();
        return read(c -> {
            try (PreparedStatement s = prepared(c, "SELECT k.tenant_id,k.key_id,k.label,k.role FROM cs_api_keys k JOIN cs_users u ON u.tenant_id=k.tenant_id AND u.user_id=k.user_id WHERE k.token_hash=? AND k.active=1 AND k.expires_at>? AND k.role<>'ADMIN' AND u.active=1 AND u.role='ADMIN'", Passwords.digest(token), clock.millis()); ResultSet r = s.executeQuery()) {
                if (!r.next()) throw AuthException.unauthorized();
                return new Principal(r.getString(1), r.getString(2), "service:" + r.getString(3), Role.valueOf(r.getString(4)), true);
            } catch (SQLException e) { throw database(e); }
        });
    }
    public List<Map<String,Object>> keys(Principal administrator) {
        admin(administrator);
        return read(c -> {
            List<Map<String,Object>> result = new ArrayList<>();
            try (PreparedStatement s = prepared(c, "SELECT key_id,label,role,active,expires_at FROM cs_api_keys WHERE tenant_id=? ORDER BY created_at DESC", administrator.tenantId()); ResultSet r = s.executeQuery()) {
                while (r.next()) result.add(Map.of("keyId", r.getString(1), "label", r.getString(2), "role", r.getString(3), "active", r.getInt(4) == 1, "expiresAt", r.getLong(5)));
                return result;
            } catch (SQLException e) { throw database(e); }
        });
    }
    public void revokeKey(Principal administrator, String id) {
        admin(administrator);
        transaction(c -> { if (update(c, "UPDATE cs_api_keys SET active=0 WHERE tenant_id=? AND key_id=?", administrator.tenantId(), id) != 1) throw new AuthException(404, "not_found", "API key not found"); audit(c, administrator.tenantId(), administrator.actor(), "API_KEY_REVOKED", id); return null; });
    }

    public List<Map<String,Object>> securityAudit(Principal administrator, int limit) {
        admin(administrator); if (limit < 1 || limit > 500) throw new IllegalArgumentException("Limit must be 1–500");
        return read(c -> {
            List<Map<String,Object>> result = new ArrayList<>();
            try (PreparedStatement s = prepared(c, "SELECT audit_id,actor,action,target,occurred_at FROM cs_security_audit WHERE tenant_id=? ORDER BY occurred_at DESC,audit_id LIMIT ?", administrator.tenantId(), limit); ResultSet r = s.executeQuery()) {
                while (r.next()) result.add(Map.of("auditId", r.getString(1), "actor", r.getString(2), "type", r.getString(3), "target", r.getString(4), "at", r.getLong(5)));
                return result;
            } catch (SQLException e) { throw database(e); }
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Counts one failed password for an account that is not currently locked; returns true when this
     * failure locked it. A locked account matches no row, so its lock is never extended. An expired
     * lock ({@code locked_until > 0}) restarts the count at one.
     */
    private boolean recordFailure(Connection c, Principal p, long now) {
        update(c, "UPDATE cs_users SET failures=CASE WHEN locked_until>0 THEN 1 ELSE failures+1 END,"
                + " locked_until=CASE WHEN (CASE WHEN locked_until>0 THEN 1 ELSE failures+1 END)>=? THEN ? ELSE 0 END"
                + " WHERE tenant_id=? AND user_id=? AND active=1 AND locked_until<=?",
                MAX_FAILURES, now + LOCK_TTL, p.tenantId(), p.userId(), now);
        return count(c, "SELECT locked_until FROM cs_users WHERE tenant_id=? AND user_id=?", p.tenantId(), p.userId()) > now;
    }
    private static boolean unchanged(User current, Passwords.Hash verified, long now) {
        return current != null && current.active() && current.lockedUntil() <= now && current.password().equals(verified);
    }
    private static AuthException locked() {
        return new AuthException(429, "account_locked", "Too many failed password attempts; try again later");
    }
    private void audit(Connection c, String tenantId, String actor, String action, String target) {
        update(c, "INSERT INTO cs_security_audit(audit_id,tenant_id,actor,action,target,occurred_at) VALUES (?,?,?,?,?,?)", UUID.randomUUID().toString(), tenantId, actor, action, target, clock.millis());
    }

    private User userByName(Connection c, String tenantId, String name) { return user(c, "username", tenantId, name); }
    private User userById(Connection c, String tenantId, String id) { return user(c, "user_id", tenantId, id); }
    private User user(Connection c, String field, String tenantId, String value) {
        try (PreparedStatement s = prepared(c, "SELECT tenant_id,user_id,username,role,salt,password_hash,iterations,active,locked_until FROM cs_users WHERE tenant_id=? AND " + field + "=?", tenantId, value); ResultSet r = s.executeQuery()) {
            if (!r.next()) return null;
            return new User(new Principal(r.getString(1), r.getString(2), r.getString(3), Role.valueOf(r.getString(4)), false), new Passwords.Hash(r.getString(5), r.getString(6), r.getInt(7)), r.getInt(8) == 1, r.getLong(9));
        } catch (SQLException e) { throw database(e); }
    }
    /** Only interactive administrators manage access; service credentials never pass this guard. */
    private static void admin(Principal p) { if (p == null || p.service() || !p.role().canAdminister()) throw AuthException.forbidden(); }
    private static void lockTenant(Connection c, String tenantId) { update(c, "UPDATE cs_auth_tenants SET version=version+1 WHERE tenant_id=?", tenantId); }
    private Connection open() throws SQLException {
        Connection c = DriverManager.getConnection(url, properties);
        if (sqlite) try (Statement s = c.createStatement()) { s.execute("PRAGMA busy_timeout=10000"); s.execute("PRAGMA foreign_keys=ON"); s.execute("PRAGMA synchronous=FULL"); }
        return c;
    }
    /** Read-write transaction (BEGIN IMMEDIATE on SQLite). */
    private <T>T transaction(Function<Connection,T> action) { return run(action, true); }
    /** Read-only transaction; must not write. */
    private <T>T read(Function<Connection,T> action) { return run(action, false); }
    private <T>T run(Function<Connection,T> action, boolean write) {
        try (Connection c = open()) {
            boolean immediate = write && sqlite;
            if (immediate) { c.setAutoCommit(true); execute(c, "BEGIN IMMEDIATE"); } else c.setAutoCommit(false);
            try {
                T result = action.apply(c);
                if (immediate) execute(c, "COMMIT"); else c.commit();
                return result;
            } catch (RuntimeException error) {
                try {
                    if (!immediate) c.rollback();
                    else try (Statement s = c.createStatement()) { s.execute("ROLLBACK"); }
                } catch (SQLException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
        } catch (SQLException e) { throw database(e); }
    }
    private static PreparedStatement prepared(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement s = c.prepareStatement(sql); for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]); return s;
    }
    private static int update(Connection c, String sql, Object... args) {
        try (PreparedStatement s = prepared(c, sql, args)) { return s.executeUpdate(); } catch (SQLException e) { throw database(e); }
    }
    private static long count(Connection c, String sql, Object... args) {
        try (PreparedStatement s = prepared(c, sql, args); ResultSet r = s.executeQuery()) { return r.next() ? r.getLong(1) : 0; } catch (SQLException e) { throw database(e); }
    }
    private static void execute(Connection c, String sql) { try (Statement s = c.createStatement()) { s.execute(sql); } catch (SQLException e) { throw database(e); } }
    private static IllegalStateException database(SQLException error) { return new IllegalStateException("Identity database operation failed", error); }
}
