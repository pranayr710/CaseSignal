package dev.casesignal.data;

import dev.casesignal.model.SupportCase;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Deterministic synthetic <em>holdout</em> day, written after the detectors and their default
 * configuration were frozen and never used to tune them. Wording shares no templates with
 * {@link DatasetGenerator}. It contains five labelled incidents — two gateway-availability outages
 * on the same product with different providers and times, a mobile sign-in outage, a small billing
 * failure near the burst threshold and a slow trickle that burst detection is expected to miss —
 * plus hard negatives (card declines and promo issues inside outage windows, unrelated "timed out"
 * wording, isolated same-family codes) and background noise. Some cases arrive late (arrival long
 * after createdAt), some have empty descriptions or no error code. Same seed → identical output.
 */
public final class HoldoutGenerator {
    public static final long DEFAULT_SEED = 20_270_407L;
    public static final String NAME = "synthetic-holdout-v1";
    private static final String DAY = "2026-04-07T";

    private final Random rnd;
    private final List<Draft> drafts = new ArrayList<>();
    private final List<String> customers = new ArrayList<>();
    private int nextCustomer;

    private record Draft(Instant at, long delaySeconds, String customer, String product, String code,
                         String provider, String subject, String description, String channel, String label) {}

    private HoldoutGenerator(long seed) {
        rnd = new Random(seed);
        for (int i = 1; i <= 400; i++) customers.add(String.format(Locale.ROOT, "H-CUST-%03d", i));
        Collections.shuffle(customers, rnd);
    }

    public static HoldoutDataset generate() {
        return generate(DEFAULT_SEED);
    }

    public static HoldoutDataset generate(long seed) {
        HoldoutGenerator g = new HoldoutGenerator(seed);
        g.checkoutGatewayB();
        g.mobileSignIn();
        g.checkoutGatewayA();
        g.billingInvoices();
        g.subscriptionTrickle();
        g.hardNegatives();
        g.background();
        return g.build(seed);
    }

    // ------------------------------------------------------------------ incidents (51 cases)

    private void checkoutGatewayB() {
        String label = "incident:checkout-gateway-b-availability";
        String[] subjects = {"Pay button spins forever", "Order stuck at the final step", "Processor unreachable message",
                "Card never gets charged, page errors", "Purchase can't be completed today"};
        String[] bodies = {
                "After I hit pay the screen sits on a loading wheel and then says the processor could not be reached.",
                "Three attempts, each time 'upstream payment service unavailable'.",
                "",
                "We run a shop and none of our customers can finish paying since about nine.",
                "Error page right after entering card details, says to try later."};
        List<String> codes = codes(9, "PAY-503", 5, "PAY-504", 4, null);
        List<String> who = people(16);
        who.add(who.get(2));
        who.add(who.get(7)); // two customers write twice
        List<Instant> times = spread("09:12", "09:52", 18, true);
        for (int i = 0; i < 18; i++) {
            long delay = (i == 5 || i == 11) ? 2700 + rnd.nextInt(2100) : rnd.nextInt(90); // two late arrivals
            add(times.get(i), delay, who.get(i), "Checkout", codes.get(i), "gateway-b", pick(subjects), pick(bodies),
                    codes.get(i) == null ? "phone" : pick("web", "chat"), label);
        }
    }

    private void mobileSignIn() {
        String label = "incident:mobile-sign-in-outage";
        String[] subjects = {"App rejects my sign in", "Stuck on the sign-in screen", "Logged out and can't get back in"};
        String[] bodies = {"Face unlock works but then the app shows a server error and drops me back to the start.",
                "", "Since late morning the mobile app refuses my credentials; the website is fine.",
                "Tapping continue does nothing for a minute, then 'something went wrong (500)'."};
        List<String> codes = codes(9, "AUTH-500", 3, null, 0, null);
        List<Instant> times = spread("11:05", "11:38", 12, true);
        List<String> who = people(12);
        for (int i = 0; i < 12; i++) {
            add(times.get(i), rnd.nextInt(120), who.get(i), "Mobile App", codes.get(i), null, pick(subjects),
                    i % 4 == 1 ? "" : pick(bodies), pick("app", "email"), label);
        }
    }

    private void checkoutGatewayA() {
        String label = "incident:checkout-gateway-a-availability";
        String[] subjects = {"Payment page times out", "Checkout fails after the address step", "Gateway down?"};
        String[] bodies = {"Submitting the order gives a gateway timeout after about thirty seconds.",
                "Every card fails with a generic 'service not responding' screen.",
                "My subscription box order will not go through; the payment step never returns."};
        List<String> codes = codes(7, "PAY-504", 2, "PAY-503", 1, null);
        List<Instant> times = spread("14:03", "14:41", 10, true);
        List<String> who = people(10);
        for (int i = 0; i < 10; i++) {
            long delay = (i == 1 || i == 4 || i == 8) ? 3600 + rnd.nextInt(3600) : rnd.nextInt(90); // three late
            add(times.get(i), delay, who.get(i), "Checkout", codes.get(i), "gateway-a", pick(subjects), pick(bodies),
                    pick("web", "chat"), label);
        }
    }

    private void billingInvoices() {
        String label = "incident:billing-invoice-generation";
        String[] subjects = {"Invoice PDF won't generate", "Can't download this month's invoice"};
        String[] bodies = {"The download link returns an error instead of the PDF.", ""};
        List<Instant> times = spread("16:02", "16:24", 6, false);
        List<String> who = people(6);
        for (int i = 0; i < 6; i++) {
            add(times.get(i), rnd.nextInt(60), who.get(i), "Billing", "BIL-500", null, pick(subjects), pick(bodies),
                    "email", label);
        }
    }

    private void subscriptionTrickle() {
        String label = "incident:subscription-renewal-trickle";
        String[] times = {"12:00", "12:52", "13:47", "14:55", "15:58"}; // one real issue, too slow for a burst
        List<String> who = people(5);
        for (int i = 0; i < times.length; i++) {
            add(at(times[i]), rnd.nextInt(60), who.get(i), "Subscriptions", "SUB-503", "gateway-a",
                    "Renewal charge failed", "My plan did not renew and shows a processing failure.", "web", label);
        }
    }

    // ------------------------------------------------------------------ hard negatives (21 cases)

    private void hardNegatives() {
        String[] decline = {"Payment failed: my bank declined the card.", "Card refused at checkout, bank says insufficient limit."};
        String[] declineTimes = {"09:15", "09:24", "09:31", "09:40", "09:47", "09:55"};
        for (int i = 0; i < declineTimes.length; i++) {
            String code = (i == 2 || i == 4) ? null : "PAY-402";
            add(at(declineTimes[i]), rnd.nextInt(90), customer(), "Checkout", code, "gateway-b", "Payment failed",
                    pick(decline), code == null ? "phone" : "web", "unrelated:card-declined");
        }
        String[] promoTimes = {"09:18", "09:33", "09:44", "14:20"};
        for (int i = 0; i < promoTimes.length; i++) {
            add(at(promoTimes[i]), rnd.nextInt(90), customer(), "Checkout", i == 1 ? null : "PROMO-31", null,
                    "Discount missing at payment", "The spring voucher is not taken off the total.", "web",
                    "unrelated:promo-code");
        }
        add(at("09:27"), 30, customer(), "Checkout", null, null, "Checkout timed out loading saved addresses",
                "The address list spins and times out, payment itself was not attempted.", "chat",
                "unrelated:timeout-wording");
        add(at("09:38"), 45, customer(), "Checkout", null, "gateway-b", "Page timed out",
                "", "web", "unrelated:timeout-wording");
        add(at("11:20"), 20, customer(), "Account", null, null, "Session timed out while editing profile",
                "Lost my changes when the session expired.", "web", "unrelated:timeout-wording");
        add(at("14:15"), 60, customer(), "Orders", "ORD-210", null, "Delivery slot timed out",
                "The slot I picked timed out before I could confirm.", "web", "unrelated:timeout-wording");
        add(at("15:05"), 15, customer(), "Mobile App", null, null, "App timed out on order history", "", "app",
                "unrelated:timeout-wording");
        add(at("07:40"), 10, customer(), "Checkout", "PAY-503", "gateway-a", "One failed payment",
                "Failed once, worked on the second try.", "web", "unrelated:isolated-gateway-error");
        add(at("17:30"), 10, customer(), "Checkout", "PAY-504", "gateway-a", "Slow payment this evening",
                "One timeout, then it worked.", "web", "unrelated:isolated-gateway-error");
        add(at("18:10"), 10, customer(), "Checkout", "PAY-504", "gateway-a", "Payment hiccup",
                "", "chat", "unrelated:isolated-gateway-error");
        for (String t : new String[] {"11:10", "11:22", "11:31"}) {
            add(at(t), rnd.nextInt(60), customer(), "Mobile App", "APP-CRASH-7", null, "App crashes opening order history",
                    "Crashes as soon as I open past orders; signing in works.", "app", "unrelated:app-crash");
        }
    }

    // ------------------------------------------------------------------ background (45 cases)

    private void background() {
        bg(8, "Billing", "BIL-310", "unrelated:refund", "Refund still pending", "Returned the parcel two weeks ago, no money back yet.");
        bg(10, "Orders", "ORD-404", "unrelated:order-tracking", "Tracking frozen", "The courier page has not updated since Friday.");
        bg(8, "Account", null, "unrelated:password", "Reset link expired", "The reset email link says it has expired.");
        bg(7, "Subscriptions", "SUB-220", "unrelated:plan-change", "Switch to yearly plan", "How do I move to annual billing?");
        bg(6, "Mobile App", null, "unrelated:feature-request", "Dark mode please", "");
        bg(6, "Shipping", "SHP-120", "unrelated:shipping-cost", "Shipping cost looks wrong", "Charged express but chose standard.");
    }

    private void bg(int n, String product, String code, String label, String subject, String body) {
        for (int i = 0; i < n; i++) {
            Instant t = Instant.parse(DAY + "07:00:00Z").plusSeconds(rnd.nextInt(12 * 3600));
            add(t, rnd.nextInt(300), customer(), product, code, null, subject, body, pick("web", "email", "chat"), label);
        }
    }

    // ------------------------------------------------------------------ helpers

    private List<String> codes(int a, String codeA, int b, String codeB, int c, String codeC) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a; i++) out.add(codeA);
        for (int i = 0; i < b; i++) out.add(codeB);
        for (int i = 0; i < c; i++) out.add(codeC);
        // Keep the first report coded so the opening is unambiguous; shuffle the rest.
        List<String> rest = new ArrayList<>(out.subList(1, out.size()));
        Collections.shuffle(rest, rnd);
        List<String> res = new ArrayList<>();
        res.add(out.get(0));
        res.addAll(rest);
        return res;
    }

    /** n times between from and to (minute precision), optionally front-loaded, sorted, first at from. */
    private List<Instant> spread(String from, String to, int n, boolean frontLoaded) {
        long a = at(from).getEpochSecond();
        long span = at(to).getEpochSecond() - a;
        List<Long> offs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double u = rnd.nextDouble();
            offs.add((long) (span * (frontLoaded ? u * u : u)));
        }
        offs.set(0, 0L);
        offs.sort(Long::compare);
        List<Instant> out = new ArrayList<>();
        for (long o : offs) out.add(Instant.ofEpochSecond(a + o));
        return out;
    }

    private List<String> people(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(customer());
        return out;
    }

    private static Instant at(String hhmm) {
        return Instant.parse(DAY + hhmm + ":00Z");
    }

    private String customer() {
        return customers.get(nextCustomer++);
    }

    private String pick(String... options) {
        return options[rnd.nextInt(options.length)];
    }

    private void add(Instant at, long delaySeconds, String customer, String product, String code, String provider,
                     String subject, String body, String channel, String label) {
        drafts.add(new Draft(at, delaySeconds, customer, product, code, provider, subject, body, channel, label));
    }

    private HoldoutDataset build(long seed) {
        // Ids follow event time (createdAt); the file order is arrival order.
        List<Draft> byTime = new ArrayList<>(drafts);
        byTime.sort(Comparator.comparing(Draft::at));
        Map<Draft, String> ids = new LinkedHashMap<>();
        int n = 0;
        for (Draft d : byTime) ids.put(d, String.format(Locale.ROOT, "HX-%04d", ++n));
        List<Draft> byArrival = new ArrayList<>(byTime);
        byArrival.sort(Comparator.comparing((Draft d) -> d.at.plusSeconds(d.delaySeconds)).thenComparing(ids::get));
        List<SupportCase> cases = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, Instant> arrivals = new LinkedHashMap<>();
        for (Draft d : byArrival) {
            String id = ids.get(d);
            cases.add(new SupportCase(id, d.customer, d.product, d.code, d.provider, d.subject, d.description, d.at,
                    d.channel));
            labels.put(id, d.label);
            arrivals.put(id, d.at.plusSeconds(d.delaySeconds));
        }
        return new HoldoutDataset(NAME, seed, cases, labels, arrivals);
    }
}
