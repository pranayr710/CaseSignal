package dev.casesignal.security;

import java.util.Map;

/** Identity is resolved from a validated credential, never request-body claims. */
public record Principal(String tenantId, String userId, String username, Role role, boolean service) {
    public Map<String, Object> toJson() {
        return Map.of("tenantId", tenantId, "userId", userId, "username", username,
                "role", role.name(), "service", service);
    }
    public String actor() { return username; }
}
