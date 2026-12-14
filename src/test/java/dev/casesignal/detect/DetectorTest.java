package dev.casesignal.detect;

import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.Reason;
import dev.casesignal.model.SupportCase;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static dev.casesignal.TestCases.c;
import static dev.casesignal.TestCases.outage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DetectorTest {
    private final DetectorConfig cfg = DetectorConfig.DEFAULT;

    private static List<String> ids(Proposal p) {
        return p.suggestions().stream().map(Proposal.Suggestion::caseId).toList();
    }

    @Test
    void baselineNeedsMinBurstInsideWindow() {
        List<SupportCase> four = List.of(outage("a", "u1", 0), outage("b", "u2", 2), outage("c", "u3", 4),
                outage("d", "u4", 6));
        assertTrue(new BaselineDetector(cfg).detect(four).isEmpty());

        List<SupportCase> five = new ArrayList<>(four);
        five.add(outage("e", "u5", 8));
        List<Proposal> ps = new BaselineDetector(cfg).detect(five);
        assertEquals(1, ps.size());
        assertEquals(List.of("a", "b", "c", "d", "e"), ids(ps.get(0)));
        assertEquals(five.get(4).createdAt(), ps.get(0).detectedAt());
        assertTrue(ps.get(0).suggestions().get(0).reasons().stream().anyMatch(r -> r.kind() == Reason.Kind.BURST));
    }

    @Test
    void spreadOutCasesDoNotFormABurst() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 10; i++) cs.add(outage("s" + i, "u" + i, i * 20)); // one every 20 min
        assertTrue(new BaselineDetector(cfg).detect(cs).isEmpty());
    }

    @Test
    void gapAndMaxSpanBoundAnIncident() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 5; i++) cs.add(outage("a" + i, "u" + i, i));
        cs.add(outage("late", "ux", 4 + 31)); // beyond the 30-min gap
        Proposal p = new BaselineDetector(cfg).detect(cs).get(0);
        assertFalse(ids(p).contains("late"));

        // A steady trickle every 20 minutes keeps within the gap but must stop at the 4h span.
        List<SupportCase> chain = new ArrayList<>();
        for (int i = 0; i < 5; i++) chain.add(outage("b" + i, "v" + i, i));
        for (int m = 24; m <= 300; m += 20) chain.add(outage("t" + m, "w" + m, m));
        Proposal q = new BaselineDetector(cfg).detect(chain).get(0);
        for (SupportCase s : chain) {
            boolean inside = !s.createdAt().isAfter(q.firstSeen().plus(cfg.maxSpan()));
            assertEquals(inside, ids(q).contains(s.caseId()), s.caseId());
        }
    }

    @Test
    void signatureSeparatesProductCodeAndProviderAndIgnoresMissingCodes() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 3; i++) cs.add(outage("a" + i, "u" + i, i));
        cs.add(c("x1", "x1", 3, "Checkout", "PAY-402", "card declined"));
        cs.add(c("x2", "x2", 3, "Billing", "PAY-503", "billing gateway"));
        cs.add(c("x3", "x3", 4, "Checkout", null, "Checkout payment failed with gateway timeout error"));
        cs.add(new SupportCase("x4", "x4", "Checkout", "PAY-503", "gateway-b", "t", "t",
                cs.get(0).createdAt().plusSeconds(200), "web"));
        assertTrue(new BaselineDetector(cfg).detect(cs).isEmpty());
    }

    @Test
    void outputDoesNotDependOnArrivalOrder() {
        List<SupportCase> cases = new ArrayList<>(DatasetGenerator.generate().cases());
        for (String name : Detector.NAMES) {
            Detector d = Detector.byName(name, cfg);
            List<Proposal> expected = d.detect(cases);
            List<SupportCase> shuffled = new ArrayList<>(cases);
            Collections.shuffle(shuffled, new Random(7));
            assertEquals(expected, d.detect(shuffled), name);
        }
    }

    @Test
    void hybridAddsOnlyCodelessSameProductCasesWithSimilarText() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 5; i++) cs.add(outage("a" + i, "u" + i, i));
        cs.add(c("nocode", "n1", 6, "Checkout", null, "Checkout payment failed with gateway timeout error"));
        cs.add(c("othercode", "n2", 6, "Checkout", "PAY-402", "Checkout payment failed with gateway timeout error"));
        cs.add(c("otherproduct", "n3", 6, "Billing", null, "Checkout payment failed with gateway timeout error"));
        cs.add(c("unrelated", "n4", 7, "Checkout", null, "Promo coupon discount not applied to my basket"));
        cs.add(c("before", "n5", -10, "Checkout", null, "Checkout payment failed with gateway timeout error"));
        List<Proposal> ps = new HybridDetector(cfg).detect(cs);
        assertEquals(1, ps.size());
        List<String> got = ids(ps.get(0));
        assertTrue(got.contains("nocode"));
        assertFalse(got.contains("othercode"));
        assertFalse(got.contains("otherproduct"));
        assertFalse(got.contains("unrelated"));
        assertFalse(got.contains("before"));
        Proposal.Suggestion s = ps.get(0).suggestions().stream().filter(x -> x.caseId().equals("nocode")).findFirst()
                .orElseThrow();
        assertTrue(s.reasons().stream().anyMatch(r -> r.kind() == Reason.Kind.TEXT));
        assertTrue(s.score() >= cfg.textThreshold() && s.score() <= 1.0);
    }

    @Test
    void errorFamilyGroupsGatewayCodesButKeepsOtherIssuesSeparate() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 3; i++) cs.add(outage("a" + i, "u" + i, i));
        cs.add(c("v1", "v1", 3, "Checkout", "PAY-504", "Gateway timeout at checkout"));
        cs.add(c("v2", "v2", 4, "Checkout", "PAY-504", "Gateway timeout at checkout"));
        // Boundaries: same window, but a card decline, a promo issue, another product and another provider.
        cs.add(c("decline", "d", 2, "Checkout", "PAY-402", "Checkout payment failed, card declined"));
        cs.add(c("promo", "p", 3, "Checkout", "PROMO-12", "Promo code not applied"));
        cs.add(c("billing", "b", 3, "Billing", "PAY-503", "Billing page gateway error"));
        cs.add(new SupportCase("otherProvider", "o", "Checkout", "PAY-504", "gateway-b", "Gateway timeout",
                "Gateway timeout", cs.get(0).createdAt().plusSeconds(150), "web"));

        List<Proposal> ps = new BaselineDetector(cfg).detect(cs);
        assertEquals(1, ps.size());
        Proposal p = ps.get(0);
        assertEquals(List.of("a0", "a1", "a2", "v1", "v2"), ids(p));
        assertEquals(DetectorConfig.GATEWAY_AVAILABILITY, p.errorCode());
        assertTrue(p.title().contains(DetectorConfig.GATEWAY_AVAILABILITY));
        Proposal.Suggestion v1 = p.suggestions().get(3);
        assertTrue(v1.reasons().stream().anyMatch(r -> r.kind() == Reason.Kind.ERROR_CODE
                && r.detail().equals("Error code PAY-504 is in family gateway-availability (PAY-503, PAY-504)")),
                v1.reasons().toString());

        DetectorConfig noFamilies = cfg.withErrorFamilies(java.util.Map.of());
        assertTrue(new BaselineDetector(noFamilies).detect(cs).isEmpty(), "without families 503 and 504 differ");
        assertTrue(new BaselineDetector(new DetectorConfig(cfg.burstWindow(), cfg.minBurst(), cfg.gap(),
                cfg.maxSpan(), cfg.textThreshold())).detect(cs).isEmpty(), "5-arg constructor has no families");
    }

    @Test
    void familySignatureCannotCollideWithALiteralCode() {
        SupportCase family = c("f", "u", 0, "Checkout", "PAY-503", "x");
        SupportCase literal = c("l", "u", 0, "Checkout", "f" + DetectorConfig.GATEWAY_AVAILABILITY, "x");
        DetectorConfig withLiteral = cfg.withErrorFamilies(java.util.Map.of("PAY-503", DetectorConfig.GATEWAY_AVAILABILITY,
                "fgateway-availability", "other"));
        assertFalse(BaselineDetector.signature(family, withLiteral).equals(BaselineDetector.signature(literal, cfg)));
        assertEquals(DetectorConfig.GATEWAY_AVAILABILITY, cfg.familyOf("PAY-504"));
        assertEquals(null, cfg.familyOf("PAY-402"));
        assertEquals(null, cfg.familyOf(null));
    }

    @Test
    void invalidFamilyEntriesAreRejected() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> cfg.withErrorFamilies(java.util.Map.of("PAY-503", " ")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> cfg.withErrorFamilies(java.util.Map.of("bad code|x", "fam")));
    }

    @Test
    void textDetectorGroupsSimilarWordingRegardlessOfCodes() {
        List<SupportCase> cs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            cs.add(c("t" + i, "u" + i, i, i % 2 == 0 ? "Checkout" : "Mobile", i % 3 == 0 ? null : "E" + i,
                    "Checkout payment failed with gateway timeout error"));
        }
        cs.add(c("other", "o", 3, "Checkout", null, "Where is my refund for the returned jacket"));
        List<Proposal> ps = new TextSimilarityDetector(cfg).detect(cs);
        assertEquals(1, ps.size());
        assertEquals(6, ps.get(0).suggestions().size());
        assertFalse(ids(ps.get(0)).contains("other"));
    }
}
