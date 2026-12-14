package dev.casesignal.store;

import dev.casesignal.json.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Transactional event store on SQLite (zero-cost local default) or PostgreSQL. All tenants share
 * one table; {@code (tenant_id, seq)} is the primary key and {@code (tenant_id, event_key)} is
 * unique, so the database itself rejects duplicate events.
 *
 * <p>Writers serialize per tenant: SQLite takes the database write lock up front
 * ({@code BEGIN IMMEDIATE}, WAL journal, busy timeout); PostgreSQL takes a transaction-scoped
 * advisory lock on the tenant. Every transaction first loads events committed by other writers,
 * so sequence numbers and keys are checked against current data and independently opened stores
 * neither duplicate nor lose events. One lock per transaction means writers cannot deadlock each
 * other. A connection is used by one thread at a time (methods are synchronized).
 */
public final class JdbcEventStore implements EventStore {
    private static final Pattern TENANT = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");
    private static final int ADVISORY_CLASS = 0x0CA5E516;
    static final String TABLE = "casesignal_events";

    private enum Dialect { SQLITE, POSTGRES }

    private final Dialect dialect;
    private final Connection conn;
    private final String tenant;
    private final List<EventLog.Event> events = new ArrayList<>();
    private final Set<String> keys = new HashSet<>();
    private List<EventLog.Event> pending;
    private final Set<String> pendingKeys = new HashSet<>();

    public JdbcEventStore(String jdbcUrl, Properties properties, String tenantId) {
        Objects.requireNonNull(jdbcUrl, "jdbcUrl");
        if (tenantId == null || !TENANT.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("tenantId must match " + TENANT.pattern());
        }
        this.tenant = tenantId;
        Properties props = new Properties();
        if (properties != null) props.putAll(properties);
        if (jdbcUrl.startsWith("jdbc:sqlite:")) {
            dialect = Dialect.SQLITE;
            props.putIfAbsent("journal_mode", "WAL");
            props.putIfAbsent("busy_timeout", "15000");
            props.putIfAbsent("synchronous", "FULL");
        } else if (jdbcUrl.startsWith("jdbc:postgresql:")) {
            dialect = Dialect.POSTGRES;
        } else {
            throw new IllegalArgumentException("only jdbc:sqlite: and jdbc:postgresql: URLs are supported");
        }
        conn = connect(jdbcUrl, props);
        try {
            createSchema();
            synchronized (this) {
                loadNew();
            }
        } catch (RuntimeException e) {
            closeQuietly();
            throw e;
        }
    }

    /**
     * Opens the connection. SQLite applies connection pragmas (WAL switch) before its busy timeout
     * takes effect, so a concurrent opener can see SQLITE_BUSY; that case is retried with backoff
     * for up to ~15 s. Any other failure is reported immediately.
     */
    private Connection connect(String jdbcUrl, Properties props) {
        long deadline = System.nanoTime() + 15_000_000_000L;
        long sleep = 20;
        while (true) {
            try {
                Connection c = DriverManager.getConnection(jdbcUrl, props);
                c.setAutoCommit(true);
                return c;
            } catch (SQLException e) {
                boolean busy = dialect == Dialect.SQLITE && ((e.getErrorCode() & 0xFF) == 5 || (e.getErrorCode() & 0xFF) == 6);
                if (!busy || System.nanoTime() > deadline) {
                    throw new IllegalStateException("cannot open event store (" + dialect + "): " + e.getMessage(), e);
                }
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while opening event store", ie);
                }
                sleep = Math.min(sleep * 2, 500);
            }
        }
    }

    // ------------------------------------------------------------------ schema & transactions

    private void createSchema() {
        String ddl = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "tenant_id VARCHAR(64) NOT NULL, "
                + "seq BIGINT NOT NULL, "
                + "event_key VARCHAR(512) NOT NULL, "
                + "event_type VARCHAR(64) NOT NULL, "
                + "occurred_at VARCHAR(40) NOT NULL, "
                + "data TEXT NOT NULL, "
                + "PRIMARY KEY (tenant_id, seq), "
                + "CONSTRAINT " + TABLE + "_tenant_key UNIQUE (tenant_id, event_key))";
        try {
            begin(true);
            try (Statement st = conn.createStatement()) {
                st.execute(ddl);
            }
            commit();
        } catch (SQLException e) {
            rollbackQuietly();
            throw new IllegalStateException("cannot create event table: " + e.getMessage(), e);
        }
    }

    private void begin(boolean schemaLock) throws SQLException {
        if (dialect == Dialect.SQLITE) {
            try (Statement st = conn.createStatement()) {
                st.execute("BEGIN IMMEDIATE");
            }
        } else {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
                ps.setInt(1, ADVISORY_CLASS);
                ps.setInt(2, schemaLock ? 0 : tenant.hashCode());
                ps.execute();
            }
        }
    }

    private void commit() throws SQLException {
        if (dialect == Dialect.SQLITE) {
            try (Statement st = conn.createStatement()) {
                st.execute("COMMIT");
            }
        } else {
            conn.commit();
            conn.setAutoCommit(true);
        }
    }

    private void rollbackQuietly() {
        try {
            if (dialect == Dialect.SQLITE) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ROLLBACK");
                }
            } else {
                conn.rollback();
                conn.setAutoCommit(true);
            }
        } catch (SQLException ignored) {
            // no transaction was open, or the connection is gone; nothing more to undo
        }
    }

    @Override
    public synchronized <T> T transaction(Supplier<T> work) {
        if (pending != null) return work.get(); // join the outer transaction
        try {
            begin(false);
        } catch (SQLException e) {
            rollbackQuietly();
            throw translate("begin", e);
        }
        pending = new ArrayList<>();
        try {
            loadNew();
            T result = work.get();
            commit();
            for (EventLog.Event e : pending) {
                events.add(e);
                keys.add(e.key());
            }
            return result;
        } catch (SQLException e) {
            rollbackQuietly();
            throw translate("commit", e);
        } catch (RuntimeException | Error e) {
            rollbackQuietly();
            throw e;
        } finally {
            pending = null;
            pendingKeys.clear();
        }
    }

    // ------------------------------------------------------------------ events

    @Override
    public synchronized EventLog.Event append(String type, String key, Instant at, Map<String, Object> data) {
        if (pending == null) return transaction(() -> append(type, key, at, data));
        if (keys.contains(key) || pendingKeys.contains(key)) return null;
        EventLog.Event e = new EventLog.Event(size() + 1L, type, key, at, data);
        if (key.getBytes(StandardCharsets.UTF_8).length > 512 || type.length() > 64) {
            throw new IllegalArgumentException("event key or type too long: " + type + " " + key);
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + TABLE
                + " (tenant_id, seq, event_key, event_type, occurred_at, data) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, tenant);
            ps.setLong(2, e.seq());
            ps.setString(3, key);
            ps.setString(4, type);
            ps.setString(5, at.toString());
            ps.setString(6, Json.write(data));
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw translate("append " + key, ex);
        }
        pending.add(e);
        pendingKeys.add(key);
        return e;
    }

    /** Loads rows committed after the last one this store has seen. Caller holds the monitor. */
    private List<EventLog.Event> loadNew() {
        List<EventLog.Event> fresh = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT seq, event_type, event_key, occurred_at, data FROM "
                + TABLE + " WHERE tenant_id = ? AND seq > ? ORDER BY seq")) {
            ps.setString(1, tenant);
            ps.setLong(2, events.size());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long seq = rs.getLong(1);
                    long expected = events.size() + 1L;
                    if (seq != expected) {
                        throw new IllegalStateException("event sequence gap for tenant " + tenant + ": expected "
                                + expected + ", found " + seq);
                    }
                    EventLog.Event e = new EventLog.Event(seq, rs.getString(2), rs.getString(3),
                            Instant.parse(rs.getString(4)), Json.parseObject(rs.getString(5)));
                    if (!keys.add(e.key())) throw new IllegalStateException("duplicate key in store: " + e.key());
                    events.add(e);
                    fresh.add(e);
                }
            }
        } catch (SQLException e) {
            throw translate("load", e);
        }
        return fresh;
    }

    @Override
    public synchronized List<EventLog.Event> refresh() {
        if (pending != null) return List.of(); // already current: loaded at transaction start under the lock
        return Collections.unmodifiableList(loadNew());
    }

    @Override
    public synchronized List<EventLog.Event> events() {
        List<EventLog.Event> all = new ArrayList<>(events);
        if (pending != null) all.addAll(pending);
        return Collections.unmodifiableList(all);
    }

    @Override
    public synchronized int size() {
        return events.size() + (pending == null ? 0 : pending.size());
    }

    @Override
    public synchronized boolean contains(String key) {
        return keys.contains(key) || pendingKeys.contains(key);
    }

    @Override
    public String tenantId() {
        return tenant;
    }

    @Override
    public synchronized void export(Path target) {
        if (pending == null) loadNew();
        EventStores.writeJsonl(List.copyOf(events), target);
    }

    @Override
    public synchronized void close() {
        try {
            if (pending != null) rollbackQuietly();
            conn.close();
        } catch (SQLException e) {
            throw new IllegalStateException("closing event store failed: " + e.getMessage(), e);
        }
    }

    private void closeQuietly() {
        try {
            conn.close();
        } catch (SQLException ignored) {
            // constructor already failing
        }
    }

    /** Unique violations, lock timeouts and serialization failures are retryable conflicts. */
    private RuntimeException translate(String what, SQLException e) {
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        int code = e.getErrorCode();
        boolean sqliteRetryable = dialect == Dialect.SQLITE
                && ((code & 0xFF) == 19 || (code & 0xFF) == 5 || (code & 0xFF) == 6);
        boolean pgRetryable = state.equals("23505") || state.equals("40001") || state.equals("40P01");
        if (sqliteRetryable || pgRetryable) {
            return new StoreConflictException("event store conflict during " + what + ": " + e.getMessage(), e);
        }
        return new IllegalStateException("event store failure during " + what + ": " + e.getMessage(), e);
    }
}
