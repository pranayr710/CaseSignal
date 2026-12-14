package dev.casesignal.security;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Trusted-proxy client address resolution and the bounded rate limiter. */
class ClientAddressTest {
    @TempDir Path directory;

    /** Minimal exchange: only the peer address and request headers matter here. */
    static final class FakeExchange extends HttpExchange {
        private final Headers request = new Headers(), response = new Headers();
        private final InetSocketAddress peer;
        FakeExchange(String peerIp, String... forwarded) {
            peer = new InetSocketAddress(AuthService.ipLiteral(peerIp), 40000);
            for (String f : forwarded) request.add("X-Forwarded-For", f);
        }
        public Headers getRequestHeaders() { return request; }
        public Headers getResponseHeaders() { return response; }
        public URI getRequestURI() { return URI.create("/api/overview"); }
        public String getRequestMethod() { return "GET"; }
        public HttpContext getHttpContext() { return null; }
        public void close() { }
        public InputStream getRequestBody() { return InputStream.nullInputStream(); }
        public OutputStream getResponseBody() { return OutputStream.nullOutputStream(); }
        public void sendResponseHeaders(int code, long length) { }
        public InetSocketAddress getRemoteAddress() { return peer; }
        public int getResponseCode() { return -1; }
        public InetSocketAddress getLocalAddress() { return new InetSocketAddress(8080); }
        public String getProtocol() { return "HTTP/1.1"; }
        public Object getAttribute(String name) { return null; }
        public void setAttribute(String name, Object value) { }
        public void setStreams(InputStream i, OutputStream o) { }
        public HttpPrincipal getPrincipal() { return null; }
    }

    private AuthStore store;

    private AuthService service(Set<String> proxies) {
        if (store == null) store = new AuthStore("jdbc:sqlite:" + directory.resolve("identity.db"), new Properties(), Clock.systemUTC());
        return new AuthService(store, false, Set.of("http://127.0.0.1:8080"), Clock.systemUTC(), proxies);
    }

    @Test void untrustedPeersCannotChooseTheirAddress() {
        AuthService auth = service(Set.of());
        assertEquals("203.0.113.9", auth.clientAddress(new FakeExchange("203.0.113.9", "198.51.100.1")));
        AuthService proxied = service(Set.of("10.0.0.2"));
        assertEquals("203.0.113.9", proxied.clientAddress(new FakeExchange("203.0.113.9", "198.51.100.1")));
    }

    @Test void trustedProxyUsesTheRightMostForwardedAddress() {
        AuthService auth = service(Set.of("10.0.0.2", "fd00::2"));
        // A client forged the left entries; the proxy appended the real peer on the right.
        assertEquals("198.51.100.7", auth.clientAddress(new FakeExchange("10.0.0.2", "1.1.1.1, 9.9.9.9, 198.51.100.7")));
        assertEquals("198.51.100.7", auth.clientAddress(new FakeExchange("10.0.0.2", "1.1.1.1", "198.51.100.7")));
        assertEquals("2001:db8:0:0:0:0:0:1", auth.clientAddress(new FakeExchange("fd00::2", "2001:db8::1")));
        assertEquals("10.0.0.2", auth.clientAddress(new FakeExchange("10.0.0.2"))); // no header: the proxy itself
        for (String bad : new String[] {"1.1.1.1, evil.example", "1.1.1.1,", "300.1.1.1", "1.2.3.4:80", "[2001:db8::1]", "unknown"}) {
            AuthException e = assertThrows(AuthException.class, () -> auth.clientAddress(new FakeExchange("10.0.0.2", bad)), bad);
            assertEquals(400, e.status);
        }
    }

    @Test void forgedHeadersCannotEscapeTheRateLimit() {
        AuthService auth = service(Set.of("10.0.0.2"));
        int allowed = 0;
        for (int i = 0; i < 20; i++) {
            try { auth.rateLimit(new FakeExchange("10.0.0.2", "192.0.2." + i + ", 198.51.100.7"), true); allowed++; }
            catch (AuthException limited) { assertEquals(429, limited.status); }
        }
        assertEquals(10, allowed); // the login limit applies to the real client despite rotating forged entries
    }

    @Test void trustedProxyConfigurationAcceptsOnlyExactIpLiterals() {
        for (String bad : new String[] {"localhost", "proxy.internal", "10.0.0.0/8", "10.0.0.2 ", "010.0.0.2",
                "10.0.0", "[fd00::2]", "fd00::2%eth0", "", ".:", "1.2.3.4:80"}) {
            assertThrows(IllegalArgumentException.class, () -> service(Set.of(bad)), bad);
        }
        assertEquals(Set.of("10.0.0.2", "0:0:0:0:0:0:0:1"), service(Set.of("10.0.0.2", "::1")).trustedProxies());
        assertEquals(Set.of(), service(Set.of()).trustedProxies());
    }

    @Test void rateLimiterStaysBoundedAndKeepsServingNewClients() {
        Instant[] now = {Instant.parse("2026-01-01T00:00:00Z")};
        Clock clock = new Clock() {
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId z) { return this; }
            public Instant instant() { return now[0]; }
        };
        RateLimiter limiter = new RateLimiter(clock, 100);
        for (int i = 0; i < 1000; i++) assertTrue(limiter.allow("k" + i, 2, 60_000), "new client " + i);
        assertEquals(100, limiter.trackedKeys());
        assertTrue(limiter.allow("k999", 2, 60_000));
        assertFalse(limiter.allow("k999", 2, 60_000)); // the limit still applies to tracked keys
        now[0] = now[0].plusSeconds(61);
        assertTrue(limiter.allow("fresh", 2, 60_000));
        assertEquals(1, limiter.trackedKeys()); // expired windows were dropped
        assertTrue(limiter.allow("k999", 2, 60_000));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(clock, 0));
        assertThrows(IllegalArgumentException.class, () -> limiter.allow("x", 0, 1000));
    }

    @Test void legacyConstructorTrustsNoProxy() {
        AuthStore store = new AuthStore("jdbc:sqlite:" + directory.resolve("legacy.db"), new Properties(), Clock.systemUTC());
        AuthService auth = new AuthService(store, false, Set.of("http://127.0.0.1:8080"), Clock.systemUTC());
        assertEquals("127.0.0.1", auth.clientAddress(new FakeExchange("127.0.0.1", "198.51.100.7")));
        assertEquals(List.of(), List.copyOf(auth.trustedProxies()));
    }
}
