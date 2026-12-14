package dev.casesignal.security;

import com.sun.net.httpserver.HttpExchange;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;

/**
 * HTTP credential policy shared by all secured routes.
 *
 * <p><b>Client address.</b> Rate limits key on the TCP peer address. When the peer is one of the
 * configured trusted proxy addresses (exact IP literals, never host names), the right-most
 * {@code X-Forwarded-For} entry is used instead: that is the address the trusted proxy itself saw,
 * and anything a client wrote to the left of it is ignored. Only a single proxy hop is supported;
 * the proxy must replace or append the header (Caddy replaces untrusted incoming values).
 */
public final class AuthService {
    public static final String COOKIE = "CSSESSION";
    private final AuthStore store;
    private final boolean secureCookies;
    private volatile Set<String> origins;
    private volatile Set<String> hosts;
    private final RateLimiter limits;
    private final Set<InetAddress> trustedProxies;
    private static final java.util.regex.Pattern IPV4 = java.util.regex.Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    private static final java.util.regex.Pattern IPV6 = java.util.regex.Pattern.compile("[0-9A-Fa-f:][0-9A-Fa-f:.]{1,44}"); // first char keeps InetAddress on its literal path
    public record Identity(Principal principal, String csrfToken, String sessionToken) { }

    public AuthService(AuthStore store, boolean secureCookies, Set<String> allowedOrigins, Clock clock) {
        this(store, secureCookies, allowedOrigins, clock, Set.of());
    }

    /** @param trustedProxyAddresses exact IPv4/IPv6 literals of the direct reverse proxy; empty trusts none */
    public AuthService(AuthStore store, boolean secureCookies, Set<String> allowedOrigins, Clock clock,
                       Set<String> trustedProxyAddresses) {
        this.store = Objects.requireNonNull(store); this.secureCookies = secureCookies;
        Set<InetAddress> proxies = new HashSet<>();
        for (String address : Objects.requireNonNull(trustedProxyAddresses)) proxies.add(ipLiteral(address));
        this.trustedProxies = Set.copyOf(proxies);
        Set<String> normalized = new HashSet<>(), allowedHosts = new HashSet<>();
        for (String origin : allowedOrigins) {
            URI uri = URI.create(origin);
            if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (uri.getPath() != null && !uri.getPath().isEmpty() && !uri.getPath().equals("/"))) {
                throw new IllegalArgumentException("Allowed origins must be absolute HTTP(S) origins");
            }
            if (secureCookies && !"https".equals(uri.getScheme())) throw new IllegalArgumentException("Production origins require HTTPS");
            normalized.add(normalizeOrigin(uri));
            allowedHosts.add(authority(uri));
        }
        if (normalized.isEmpty()) throw new IllegalArgumentException("Configure at least one allowed origin");
        this.origins = Set.copyOf(normalized); this.hosts = Set.copyOf(allowedHosts);
        this.limits = new RateLimiter(clock, 10_000);
    }
    public AuthStore store() { return store; }
    public boolean secureCookies() { return secureCookies; }
    /** Resolves only an explicit local :0 test binding; cannot widen a production origin. */
    public synchronized void bindLocalPort(int port) {
        Set<String> resolved = new HashSet<>(), resolvedHosts = new HashSet<>();
        for (String origin : origins) {
            URI uri = URI.create(origin);
            if (!secureCookies && uri.getPort() == 0 && Set.of("127.0.0.1", "localhost").contains(uri.getHost())) {
                uri = URI.create(uri.getScheme() + "://" + uri.getHost() + ":" + port);
            }
            resolved.add(normalizeOrigin(uri)); resolvedHosts.add(authority(uri));
        }
        origins = Set.copyOf(resolved); hosts = Set.copyOf(resolvedHosts);
    }
    public void validateHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null || !hosts.contains(host.toLowerCase(Locale.ROOT))) throw new AuthException(403, "forbidden_host", "Unexpected Host header");
    }
    public void validateOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null) return;
        try { if (origins.contains(normalizeOrigin(URI.create(origin)))) return; }
        catch (IllegalArgumentException ignored) { }
        throw new AuthException(403, "forbidden_origin", "Cross-origin requests are not permitted");
    }
    public void rateLimit(HttpExchange exchange, boolean login) {
        String address = clientAddress(exchange);
        if (!limits.allow((login ? "login:" : "http:") + address, login ? 10 : 600, 60_000)) {
            exchange.getResponseHeaders().set("Retry-After", "60");
            throw new AuthException(429, "rate_limited", "Too many requests; try again later");
        }
    }
    /** Peer address, or the right-most X-Forwarded-For entry when the peer is a trusted proxy. */
    public String clientAddress(HttpExchange exchange) {
        InetAddress peer = exchange.getRemoteAddress().getAddress();
        if (peer == null || !trustedProxies.contains(peer)) return peer == null ? "unknown" : peer.getHostAddress();
        List<String> forwarded = exchange.getRequestHeaders().get("X-Forwarded-For");
        if (forwarded == null || forwarded.isEmpty()) return peer.getHostAddress();
        String last = forwarded.get(forwarded.size() - 1);
        String[] hops = last.split(",", -1);
        try { return ipLiteral(hops[hops.length - 1].strip()).getHostAddress(); }
        catch (IllegalArgumentException invalid) { throw new AuthException(400, "invalid_forwarded_for", "Invalid X-Forwarded-For header from proxy"); }
    }
    public Set<String> trustedProxies() {
        Set<String> out = new TreeSet<>(); for (InetAddress a : trustedProxies) out.add(a.getHostAddress()); return out;
    }
    /** Parses an IPv4 dotted quad or IPv6 literal without any name lookup. */
    static InetAddress ipLiteral(String value) {
        if (value != null && (IPV4.matcher(value).matches() || (value.indexOf(':') >= 0 && IPV6.matcher(value).matches()))) {
            try { return InetAddress.getByName(value); } // literals only: never reaches DNS for these shapes
            catch (UnknownHostException | IllegalArgumentException invalid) { /* fall through */ }
        }
        throw new IllegalArgumentException("Not an IP address literal: " + (value == null ? "null" : value.length() > 64 ? value.substring(0, 64) : value));
    }
    public Identity authenticate(HttpExchange exchange) {
        List<String> authorizations = exchange.getRequestHeaders().get("Authorization");
        String cookie = sessionCookie(exchange);
        if (authorizations != null) {
            if (authorizations.size() != 1 || cookie != null) throw AuthException.unauthorized();
            String value = authorizations.get(0);
            if (!value.startsWith("Bearer ")) throw AuthException.unauthorized();
            return new Identity(store.authenticateKey(value.substring(7)), null, null);
        }
        AuthStore.Authenticated validated = store.authenticateSession(cookie);
        return new Identity(validated.principal(), validated.csrfToken(), cookie);
    }
    public void validateMutation(HttpExchange exchange, Identity identity) {
        validateOrigin(exchange);
        if (identity.principal().service()) return;
        String supplied = exchange.getRequestHeaders().getFirst("X-CSRF-Token");
        if (supplied == null || !MessageDigest.isEqual(supplied.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                identity.csrfToken().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new AuthException(403, "csrf_required", "Refresh the page and retry with its CSRF token");
        }
    }
    public AuthStore.Session login(HttpExchange exchange, String tenant, String username, String password) {
        validateOrigin(exchange); rateLimit(exchange, true);
        AuthStore.Session session = store.login(tenant, username, password);
        String old = sessionCookie(exchange); if (old != null) store.logout(old);
        exchange.getResponseHeaders().add("Set-Cookie", cookie(session.token(), 28_800));
        return session;
    }
    public void logout(HttpExchange exchange, Identity identity) {
        if (identity.principal().service()) throw AuthException.forbidden();
        store.logout(identity.sessionToken());
        exchange.getResponseHeaders().add("Set-Cookie", cookie("", 0));
    }
    private String cookie(String value, int seconds) {
        return COOKIE + "=" + value + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + seconds + (secureCookies ? "; Secure" : "");
    }
    private static String sessionCookie(HttpExchange exchange) {
        String found = null;
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            if (header.length() > 8192) throw AuthException.unauthorized();
            for (String part : header.split(";")) {
                String pair = part.strip();
                if (pair.startsWith(COOKIE + "=")) {
                    if (found != null) throw AuthException.unauthorized();
                    found = pair.substring(COOKIE.length() + 1);
                }
            }
        }
        return found;
    }
    private static String authority(URI uri) {
        int port = uri.getPort();
        if ((port == 80 && "http".equals(uri.getScheme())) || (port == 443 && "https".equals(uri.getScheme()))) port = -1;
        return uri.getHost().toLowerCase(Locale.ROOT) + (port == -1 ? "" : ":" + port);
    }
    private static String normalizeOrigin(URI uri) {
        if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || (uri.getPath() != null && !uri.getPath().isEmpty() && !uri.getPath().equals("/"))) throw new IllegalArgumentException("Invalid origin");
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + authority(uri);
    }
}
