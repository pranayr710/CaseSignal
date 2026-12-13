package dev.casesignal;

import dev.casesignal.model.SupportCase;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/** Small builders shared by the core tests. */
public final class TestCases {
    public static final Instant T0 = Instant.parse("2026-03-10T10:00:00Z");
    public static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC);

    private TestCases() {}

    public static SupportCase c(String id, String customer, int minute, String product, String code, String text) {
        return new SupportCase(id, customer, product, code, "gateway-a", text, text, T0.plusSeconds(minute * 60L), "web");
    }

    public static SupportCase outage(String id, String customer, int minute) {
        return c(id, customer, minute, "Checkout", "PAY-503", "Checkout payment failed with gateway timeout error");
    }
}
