package dev.casesignal.robustness;

import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.json.Json;
import dev.casesignal.json.JsonException;
import org.junit.jupiter.api.Test;
import java.util.Locale;
import static org.junit.jupiter.api.Assertions.*;

class InputRobustnessTest {
    @Test void datasetIdentitiesAreIndependentOfMachineLocale() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.ROOT);
            var expected = DatasetGenerator.generate(42);
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            var actual = DatasetGenerator.generate(42);
            assertEquals(expected.cases(), actual.cases());
            assertEquals(expected.labels(), actual.labels());
        } finally { Locale.setDefault(original); }
    }

    @Test void malformedJsonNumbersAreRejected() {
        for (String invalid : new String[]{"01", "-01", "1.", "1.e2", "1e+", "1e9999"}) {
            assertThrows(JsonException.class, () -> Json.parse("{\"value\":" + invalid + "}"), invalid);
        }
    }

    @Test void validJsonNumberFormsRemainUsable() {
        for (String valid : new String[]{"0", "-0", "1.25", "-3e2", "1E+3", "0.0001"}) {
            assertInstanceOf(Number.class, Json.parseObject("{\"value\":" + valid + "}").get("value"));
        }
    }

    @Test void deeplyNestedInputFailsWithValidationRatherThanStackOverflow() {
        assertThrows(JsonException.class, () -> Json.parse("[".repeat(100) + "0" + "]".repeat(100)));
    }
}
