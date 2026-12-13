package dev.casesignal.data;

import dev.casesignal.model.SupportCase;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Deterministic synthetic support day: one payment-provider outage burst on Checkout plus
 * unrelated billing and support issues, including hard negatives (same product, inside the
 * outage window, similar wording). Same seed → byte-identical output on any JVM.
 */
public final class DatasetGenerator {
    public static final long DEFAULT_SEED = 42L;
    private static final Instant DAY_START = Instant.parse("2026-03-10T08:00:00Z");
    private static final int DAY_MINUTES = 8 * 60;
    private static final Instant OUTAGE_START = Instant.parse("2026-03-10T10:02:00Z");
    private static final Instant OUTAGE_END = Instant.parse("2026-03-10T10:55:00Z");

    private final Random rnd;
    private final List<Draft> drafts = new ArrayList<>();
    private final List<String> customers = new ArrayList<>();
    private int nextCustomer;

    private record Draft(Instant at, String customer, String product, String errorCode, String provider,
                         String subject, String description, String channel, String label) {}

    private DatasetGenerator(long seed) {
        rnd = new Random(seed);
        for (int i = 1; i <= 200; i++) customers.add(String.format(java.util.Locale.ROOT, "CUST-%03d", i));
        java.util.Collections.shuffle(customers, rnd);
    }

    public static Dataset generate() {
        return generate(DEFAULT_SEED);
    }

    public static Dataset generate(long seed) {
        DatasetGenerator g = new DatasetGenerator(seed);
        g.outage();
        g.hardNegatives();
        g.background();
        return g.build();
    }

    // ------------------------------------------------------------------ outage: 32 cases

    private static final String[] OUTAGE_SUBJECTS = {
            "Checkout payment failed", "Can't complete purchase", "Payment error at checkout",
            "Order won't go through", "Gateway error when paying", "Payment not processing"};
    private static final String[] OUTAGE_BODIES = {
            "I tried to pay for my order and got an error saying the payment gateway is unavailable.",
            "Checkout keeps spinning and then says the payment could not be processed, try again later.",
            "Payment failed three times at checkout with a gateway timeout message.",
            "When I submit payment the checkout page says the service is temporarily unavailable.",
            "Every time I click pay I get a payment gateway error and the order is not placed.",
            "The payment step times out at checkout. My card is fine, the gateway seems down."};

    private void outage() {
        List<String> who = new ArrayList<>();
        for (int i = 0; i < 29; i++) who.add(customer());
        // 24 PAY-503, 5 without an error code (phone/email intake), 3 PAY-504 variant.
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 24; i++) codes.add("PAY-503");
        for (int i = 0; i < 5; i++) codes.add(null);
        for (int i = 0; i < 3; i++) codes.add("PAY-504");
        // First two reports are PAY-503 so the opening of the burst is unambiguous; shuffle the rest.
        List<String> rest = new ArrayList<>(codes.subList(2, codes.size()));
        java.util.Collections.shuffle(rest, rnd);
        codes = new ArrayList<>(codes.subList(0, 2));
        codes.addAll(rest);

        long span = OUTAGE_END.getEpochSecond() - OUTAGE_START.getEpochSecond();
        List<Long> offsets = new ArrayList<>();
        for (int i = 0; i < 29; i++) {
            // Front-loaded ramp: most reports early in the outage.
            double u = rnd.nextDouble();
            offsets.add((long) (span * u * u));
        }
        offsets.set(0, 0L);
        offsets.sort(Long::compare);
        for (int i = 0; i < 29; i++) {
            String code = codes.get(i);
            String channel = code == null ? pick("phone", "email") : pick("web", "web", "chat");
            add(OUTAGE_START.plusSeconds(offsets.get(i)), who.get(i), "Checkout", code, "gateway-a",
                    pick(OUTAGE_SUBJECTS), pick(OUTAGE_BODIES), channel, Dataset.OUTAGE_LABEL);
        }
        // Three customers write in a second time, 5-15 minutes later.
        for (int i = 0; i < 3; i++) {
            int idx = 1 + rnd.nextInt(10);
            Instant at = OUTAGE_START.plusSeconds(offsets.get(idx) + 300 + rnd.nextInt(600));
            add(at, who.get(idx), "Checkout", codes.get(29 + i), "gateway-a", "Still can't pay - following up",
                    "Following up on my earlier report: checkout payment is still failing with the gateway error.",
                    "email", Dataset.OUTAGE_LABEL);
        }
    }

    // ------------------------------------------------------------------ hard negatives: 14 cases

    private void hardNegatives() {
        add(Instant.parse("2026-03-10T08:21:00Z"), customer(), "Checkout", "PAY-503", "gateway-a",
                "Payment error once", "Got a payment gateway error at checkout but it worked when I retried a minute later.",
                "web", "unrelated:isolated-gateway-error");

        String[] declineBodies = {
                "My card was declined at checkout even though I have enough funds.",
                "Payment failed at checkout: card declined. My bank says there is no problem on their side.",
                "Checkout says my card was declined. Tried twice with the same card."};
        Instant[] declineTimes = {at("08:47"), at("10:14"), at("10:31"), at("10:44"), at("12:12"), at("13:58"),
                at("15:20")};
        for (int i = 0; i < declineTimes.length; i++) {
            // Two of the in-window declines arrive without an error code.
            String code = (i == 2 || i == 3) ? null : "PAY-402";
            add(declineTimes[i], customer(), "Checkout", code, "gateway-a", pick("Card declined", "Payment declined"),
                    pick(declineBodies), code == null ? "phone" : "web", "unrelated:card-declined");
        }

        String[] promoBodies = {
                "The promo code from your email is not applied at checkout.",
                "Discount code says invalid at checkout but it should still be valid.",
                "Checkout total ignores my coupon code."};
        Instant[] promoTimes = {at("09:05"), at("10:20"), at("10:50"), at("11:40"), at("13:15"), at("14:45")};
        for (Instant t : promoTimes) {
            add(t, customer(), "Checkout", "PROMO-12", null, pick("Promo code not working", "Coupon not applied"),
                    pick(promoBodies), "web", "unrelated:promo-code");
        }
    }

    // ------------------------------------------------------------------ background: 54 cases

    private void background() {
        spread(8, "Billing", "BIL-209", "gateway-a", "unrelated:duplicate-charge",
                new String[] {"Charged twice", "Duplicate charge on my card"},
                new String[] {"I was charged twice for the same order last week.",
                        "My statement shows two identical charges for one subscription payment."});
        spread(7, "Billing", "BIL-310", null, "unrelated:refund-delay",
                new String[] {"Refund not received", "Where is my refund"},
                new String[] {"My refund was approved ten days ago and still hasn't arrived.",
                        "I returned the item but the refund is not showing on my account."});
        spread(6, "Billing", "BIL-115", null, "unrelated:invoice-details",
                new String[] {"Wrong address on invoice", "Invoice needs company VAT number"},
                new String[] {"The invoice shows my old billing address, please reissue it.",
                        "Can you add our VAT number to last month's invoice?"});
        spread(6, "Subscriptions", "SUB-220", null, "unrelated:plan-change",
                new String[] {"Upgrade didn't apply", "Plan change issue"},
                new String[] {"I upgraded to the annual plan but my account still shows monthly.",
                        "Downgrading my plan shows an error on the subscription page."});
        spread(10, "Account", null, null, "unrelated:login",
                new String[] {"Can't log in", "Password reset email missing"},
                new String[] {"The password reset email never arrives.",
                        "My login says the account is locked after one attempt."});
        spread(12, "Orders", "ORD-404", null, "unrelated:order-status",
                new String[] {"Where is my order", "Tracking not updating"},
                new String[] {"My order shows shipped but tracking hasn't updated in four days.",
                        "Order status page says not found for my order number."});
        spread(5, "Billing", null, null, "unrelated:tax-question",
                new String[] {"Sales tax question", "Why was I charged tax"},
                new String[] {"Why is sales tax added to a digital purchase in my state?",
                        "My receipt shows tax that I think should be exempt."});
    }

    private void spread(int n, String product, String code, String provider, String label, String[] subjects,
                        String[] bodies) {
        for (int i = 0; i < n; i++) {
            Instant t = DAY_START.plusSeconds(rnd.nextInt(DAY_MINUTES * 60));
            add(t, customer(), product, code, provider, pick(subjects), pick(bodies), pick("web", "email", "chat"),
                    label);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Instant at(String hhmm) {
        return Instant.parse("2026-03-10T" + hhmm + ":00Z");
    }

    private String customer() {
        return customers.get(nextCustomer++);
    }

    private String pick(String... options) {
        return options[rnd.nextInt(options.length)];
    }

    private void add(Instant at, String customer, String product, String code, String provider, String subject,
                     String body, String channel, String label) {
        drafts.add(new Draft(at, customer, product, code, provider, subject, body, channel, label));
    }

    private Dataset build() {
        // Stable sort by time; ties keep insertion order. Ids follow arrival order.
        List<Draft> sorted = new ArrayList<>(drafts);
        sorted.sort(Comparator.comparing(Draft::at));
        List<SupportCase> cases = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        int n = 0;
        for (Draft d : sorted) {
            String id = String.format(java.util.Locale.ROOT, "CS-%04d", ++n);
            cases.add(new SupportCase(id, d.customer, d.product, d.errorCode, d.provider, d.subject, d.description,
                    d.at, d.channel));
            labels.put(id, d.label);
        }
        return new Dataset(cases, labels);
    }
}
