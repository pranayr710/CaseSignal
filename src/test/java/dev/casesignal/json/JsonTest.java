package dev.casesignal.json;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTest {
    @Test
    void roundTripsNestedValues() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", "quote \" slash \\ newline \n tab \t unicode é <tag>");
        m.put("n", 42L);
        m.put("d", 0.125);
        m.put("b", true);
        m.put("z", null);
        m.put("l", List.of(1L, "two", List.of()));
        assertEquals(m, Json.parse(Json.write(m)));
    }

    @Test
    void escapesHtmlSensitiveCharacters() {
        String out = Json.write("</script>&");
        assertTrue(!out.contains("<") && !out.contains(">") && !out.contains("&"), out);
    }

    @Test
    void writesNonFiniteDoublesAsNull() {
        assertEquals("[null,null]", Json.write(Arrays.asList(Double.NaN, Double.POSITIVE_INFINITY)));
    }

    @Test
    void rejectsMalformedInput() {
        for (String bad : List.of("{", "{\"a\":}", "[1,]", "{\"a\":1} x", "\"\\q\"", "nul", "{a:1}", "\"\u0001\"")) {
            assertThrows(JsonException.class, () -> Json.parse(bad), bad);
        }
    }

    @Test
    void rejectsExcessiveNesting() {
        String deep = "[".repeat(100) + "]".repeat(100);
        assertThrows(JsonException.class, () -> Json.parse(deep));
    }
}
