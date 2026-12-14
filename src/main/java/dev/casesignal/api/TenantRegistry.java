package dev.casesignal.api;

import dev.casesignal.detect.*;
import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.security.AuthStore;
import dev.casesignal.store.*;
import java.time.Clock;
import java.util.*;

/** No request may choose an engine other than the tenant in its validated principal. */
public final class TenantRegistry implements AutoCloseable {
    private record Context(EventStore store, CaseSignalEngine engine) { }
    private final String url;
    private final Properties properties;
    private final Clock clock;
    private final DetectorConfig config;
    private final Map<String,Context> tenants = new LinkedHashMap<>();
    private final int maxTenants;
    public TenantRegistry(String jdbcUrl, Properties properties, Clock clock, DetectorConfig config, int maxTenants) {
        this.url = jdbcUrl; this.properties = new Properties(); this.properties.putAll(properties);
        this.clock = clock; this.config = config; this.maxTenants = maxTenants;
    }
    public synchronized CaseSignalEngine engine(String tenantId) {
        AuthStore.tenant(tenantId);
        Context context = tenants.get(tenantId);
        if (context != null) return context.engine();
        if (tenants.size() >= maxTenants) throw new dev.casesignal.security.AuthException(503, "tenant_capacity", "Workspace capacity reached; contact the administrator");
        EventStore store = new JdbcEventStore(url, properties, tenantId);
        try {
            CaseSignalEngine engine = new CaseSignalEngine(store, new HybridDetector(config), clock);
            tenants.put(tenantId, new Context(store, engine)); return engine;
        } catch (RuntimeException error) { store.close(); throw error; }
    }
    public synchronized int activeTenants() { return tenants.size(); }
    public boolean ready() {
        try (java.sql.Connection c=java.sql.DriverManager.getConnection(url,properties);
             java.sql.Statement s=c.createStatement(); java.sql.ResultSet r=s.executeQuery("SELECT 1")) { return r.next(); }
        catch (java.sql.SQLException e) { return false; }
    }
    public synchronized void close() { for (Context context : tenants.values()) context.store().close(); tenants.clear(); }
}
