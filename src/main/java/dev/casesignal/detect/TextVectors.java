package dev.casesignal.detect;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Online TF-IDF. Document frequencies only include documents already added, so a vector never
 * depends on cases that arrive later. Vectors are L2-normalised sparse maps.
 */
final class TextVectors {
    private static final Set<String> STOP = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "but", "by", "can", "do", "for", "from", "has", "have",
            "hi", "hello", "i", "if", "in", "is", "it", "its", "me", "my", "no", "not", "of", "on", "or", "our",
            "please", "so", "that", "the", "this", "to", "was", "we", "were", "what", "when", "with", "you",
            "your", "thanks", "thank", "just", "im", "ive", "get", "got", "again", "still", "help", "any");

    private final Map<String, Integer> df = new HashMap<>();
    private int docs;

    static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (t.length() < 2 || STOP.contains(t)) continue;
            out.add(t);
        }
        return out;
    }

    /** Adds the document to the corpus statistics and returns its vector under the updated statistics. */
    Map<String, Double> add(String text) {
        List<String> toks = tokens(text);
        docs++;
        for (String t : Set.copyOf(toks)) df.merge(t, 1, Integer::sum);
        Map<String, Double> tf = new HashMap<>();
        for (String t : toks) tf.merge(t, 1.0, Double::sum);
        Map<String, Double> v = new HashMap<>();
        for (Map.Entry<String, Double> e : tf.entrySet()) {
            double idf = Math.log((1.0 + docs) / (1.0 + df.get(e.getKey()))) + 1.0;
            v.put(e.getKey(), (1.0 + Math.log(e.getValue())) * idf);
        }
        return normalise(v);
    }

    static Map<String, Double> normalise(Map<String, Double> v) {
        double n = 0;
        for (double x : v.values()) n += x * x;
        if (n == 0) return v;
        double len = Math.sqrt(n);
        Map<String, Double> out = new HashMap<>();
        v.forEach((k, x) -> out.put(k, x / len));
        return out;
    }

    static double cosine(Map<String, Double> a, Map<String, Double> b) {
        Map<String, Double> small = a.size() <= b.size() ? a : b;
        Map<String, Double> big = small == a ? b : a;
        double dot = 0;
        for (Map.Entry<String, Double> e : small.entrySet()) {
            Double y = big.get(e.getKey());
            if (y != null) dot += e.getValue() * y;
        }
        return dot;
    }

    /** Running centroid of unit vectors; cosine against it uses the normalised sum. */
    static final class Centroid {
        private final Map<String, Double> sum = new HashMap<>();

        void add(Map<String, Double> v) {
            v.forEach((k, x) -> sum.merge(k, x, Double::sum));
        }

        Map<String, Double> vector() {
            return normalise(sum);
        }

        /** Terms shared with v, by contribution to the cosine, most important first. */
        List<String> sharedTerms(Map<String, Double> v, int limit) {
            Map<String, Double> c = vector();
            return v.entrySet().stream()
                    .filter(e -> c.containsKey(e.getKey()))
                    .sorted((x, y) -> {
                        int cmp = Double.compare(y.getValue() * c.get(y.getKey()), x.getValue() * c.get(x.getKey()));
                        return cmp != 0 ? cmp : x.getKey().compareTo(y.getKey());
                    })
                    .limit(limit).map(Map.Entry::getKey).toList();
        }

        List<String> topTerms(int limit) {
            return sum.entrySet().stream()
                    .sorted((x, y) -> {
                        int cmp = Double.compare(y.getValue(), x.getValue());
                        return cmp != 0 ? cmp : x.getKey().compareTo(y.getKey());
                    })
                    .limit(limit).map(Map.Entry::getKey).toList();
        }
    }
}
