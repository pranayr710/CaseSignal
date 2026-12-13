package dev.casesignal.eval;

import dev.casesignal.data.Dataset;
import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.detect.BaselineDetector;
import dev.casesignal.detect.Detector;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.model.SupportCase;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.casesignal.TestCases.c;
import static dev.casesignal.TestCases.outage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvaluatorTest {
    private static final String POS = "outage";

    @Test
    void countsLatencyRecallAndFalseLinks() {
        List<SupportCase> cs = List.of(outage("a", "u1", 0), outage("b", "u2", 1), outage("c", "u3", 2),
                outage("d", "u4", 3), outage("x", "u5", 4), outage("e", "u6", 5),
                c("m", "u7", 6, "Checkout", null, "missed"));
        Map<String, String> labels = new HashMap<>();
        for (SupportCase s : cs) labels.put(s.caseId(), POS);
        labels.put("x", "unrelated:other"); // same signature but labelled unrelated → a false link
        Evaluator.Metrics m = Evaluator.evaluate(new BaselineDetector(DetectorConfig.DEFAULT), cs, labels, POS);
        assertTrue(m.detected());
        assertEquals(4.0, m.detectionLatencyMinutes()); // fifth matching case arrives at minute 4
        assertEquals(4, m.casesBeforeDetection());
        assertEquals(6, m.labelledPositives());
        assertEquals(6, m.suggested());
        assertEquals(5, m.truePositives());
        assertEquals(1, m.falsePositives());
        assertEquals(0.833, m.recall());
        assertEquals(0.833, m.precision());
        assertEquals(0.167, m.falseLinkRate());
        assertEquals(0, m.falseIncidents());
    }

    @Test
    void undefinedRatiosAreNull() {
        List<SupportCase> cs = List.of(c("m", "u7", 6, "Checkout", null, "nothing to group"));
        Evaluator.Metrics none = Evaluator.evaluate(new BaselineDetector(DetectorConfig.DEFAULT), cs,
                Map.of("m", "unrelated:x"), POS);
        assertFalse(none.detected());
        assertNull(none.recall());
        assertNull(none.precision());
        assertNull(none.falseLinkRate());
        assertNull(none.detectionLatencyMinutes());
        assertNull(none.casesBeforeDetection());
        assertTrue(none.toJson().containsKey("recall"));
    }

    @Test
    void missingLabelIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> Evaluator.evaluate(
                new BaselineDetector(DetectorConfig.DEFAULT), List.of(outage("a", "u", 0)), Map.of(), POS));
    }

    @Test
    void bundledDatasetResultsAreReproducible() {
        Dataset ds = DatasetGenerator.generate();
        for (String name : Detector.NAMES) {
            Evaluator.Metrics m = Evaluator.evaluate(Detector.byName(name, DetectorConfig.DEFAULT), ds.cases(),
                    ds.labels(), Dataset.OUTAGE_LABEL);
            assertTrue(m.detected(), name);
            assertEquals(m, Evaluator.evaluate(Detector.byName(name, DetectorConfig.DEFAULT), ds.cases(),
                    ds.labels(), Dataset.OUTAGE_LABEL), name);
        }
    }
}
