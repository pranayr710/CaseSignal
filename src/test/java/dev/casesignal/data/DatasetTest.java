package dev.casesignal.data;

import dev.casesignal.model.SupportCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatasetTest {
    @TempDir
    Path dir;

    @Test
    void bundledDatasetHasTheAdvertisedShape() {
        Dataset ds = DatasetGenerator.generate();
        assertEquals(100, ds.cases().size());
        assertEquals(ds.cases().stream().map(SupportCase::caseId).toList(), ds.labels().keySet().stream().toList());
        long outage = ds.labels().values().stream().filter(Dataset.OUTAGE_LABEL::equals).count();
        assertEquals(32, outage);

        Map<String, Integer> perCustomer = new HashMap<>();
        boolean codeless = false, variant = false;
        for (SupportCase c : ds.cases()) {
            if (!Dataset.OUTAGE_LABEL.equals(ds.labels().get(c.caseId()))) continue;
            perCustomer.merge(c.customerId(), 1, Integer::sum);
            codeless |= c.errorCode() == null;
            variant |= "PAY-504".equals(c.errorCode());
        }
        assertTrue(codeless && variant);
        assertEquals(3, perCustomer.values().stream().filter(n -> n > 1).count(), "customers who wrote twice");

        Set<String> negatives = new HashSet<>();
        ds.labels().values().stream().filter(l -> l.startsWith("unrelated:")).forEach(negatives::add);
        assertTrue(negatives.containsAll(Set.of("unrelated:card-declined", "unrelated:promo-code",
                "unrelated:isolated-gateway-error")));
    }

    @Test
    void generationIsDeterministicPerSeed() {
        assertEquals(DatasetGenerator.generate(42), DatasetGenerator.generate(42));
        assertNotEquals(DatasetGenerator.generate(42), DatasetGenerator.generate(43));
    }

    @Test
    void committedDataFilesMatchTheGenerator() throws Exception {
        Path committed = Path.of("data");
        Dataset expected = DatasetGenerator.generate();
        expected.write(dir);
        assertEquals(Files.readString(dir.resolve("cases.jsonl")), Files.readString(committed.resolve("cases.jsonl")));
        assertEquals(Files.readString(dir.resolve("labels.csv")), Files.readString(committed.resolve("labels.csv")));
        assertEquals(expected, Dataset.read(committed));
    }

    @Test
    void caseFilesNeverContainLabels() throws Exception {
        assertTrue(!Files.readString(Path.of("data", "cases.jsonl")).contains("\"label\""));
    }
}
