package dev.casesignal;

import dev.casesignal.api.HttpApi;
import dev.casesignal.data.Dataset;
import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.detect.Detector;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.detect.HybridDetector;
import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.engine.IngestResult;
import dev.casesignal.eval.Evaluator;
import dev.casesignal.json.Json;
import dev.casesignal.store.EventLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/** Command line entry point. */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("help")) {
            usage();
            return;
        }
        Map<String, String> opt = options(args);
        switch (args[0]) {
            case "serve" -> serve(opt);
            case "generate" -> {
                long seed = Long.parseLong(opt.getOrDefault("seed", String.valueOf(DatasetGenerator.DEFAULT_SEED)));
                Path out = Path.of(opt.getOrDefault("out", "data"));
                DatasetGenerator.generate(seed).write(out);
                System.out.println("wrote " + out.resolve("cases.jsonl") + " and " + out.resolve("labels.csv"));
            }
            case "evaluate" -> {
                Dataset ds = dataset(opt);
                for (String name : Detector.NAMES) {
                    Evaluator.Metrics m = Evaluator.evaluate(Detector.byName(name, DetectorConfig.DEFAULT), ds.cases(),
                            ds.labels(), Dataset.OUTAGE_LABEL);
                    System.out.println(Json.write(m.toJson()));
                }
            }
            case "replay-check" -> replayCheck(opt);
            default -> {
                System.err.println("unknown command: " + args[0]);
                usage();
                System.exit(2);
            }
        }
    }

    private static void usage() {
        System.out.println("""
                usage: java -jar casesignal.jar <command> [--option value]...
                  serve         [--host 127.0.0.1] [--port 8080] [--data var] [--dataset DIR]
                  generate      [--seed 42] [--out data]
                  evaluate      [--dataset DIR]   (default: generated seed 42)
                  replay-check  [--data DIR]      replays the dataset twice into a fresh log and verifies
                                                   the second replay creates nothing""");
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("expected --option value, got: " + args[i]);
            }
            m.put(args[i].substring(2), args[++i]);
        }
        return m;
    }

    static Dataset dataset(Map<String, String> opt) throws Exception {
        String dir = opt.get("dataset");
        return dir == null ? DatasetGenerator.generate() : Dataset.read(Path.of(dir));
    }

    private static void serve(Map<String, String> opt) throws Exception {
        String host = opt.getOrDefault("host", "127.0.0.1");
        int port = Integer.parseInt(opt.getOrDefault("port", "8080"));
        Path data = Path.of(opt.getOrDefault("data", "var"));
        Dataset ds = dataset(opt);
        EventLog log = new EventLog(data.resolve("events.jsonl"));
        if (log.truncatedTornLine()) System.err.println("warning: removed an incomplete last line from the event log");
        CaseSignalEngine engine = new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT),
                Clock.systemUTC());
        HttpApi api = new HttpApi(engine, ds, host, port);
        api.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            api.stop();
            try {
                log.close();
            } catch (Exception ignored) {
                // exiting anyway
            }
        }));
        System.out.println("CaseSignal console: http://" + host + ":" + api.port() + "/  (events: " + log.size()
                + ", log: " + data.resolve("events.jsonl").toAbsolutePath() + ")");
    }

    private static void replayCheck(Map<String, String> opt) throws Exception {
        Path dir = opt.containsKey("data") ? Path.of(opt.get("data")) : Files.createTempDirectory("casesignal-check");
        Path file = dir.resolve("events.jsonl");
        if (Files.exists(file) && Files.size(file) > 0) {
            throw new IllegalStateException("replay-check needs an empty data directory: " + file);
        }
        Dataset ds = dataset(opt);
        IngestResult first;
        IngestResult second;
        int eventsAfterFirst;
        try (EventLog log = new EventLog(file)) {
            CaseSignalEngine engine = new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT),
                    Clock.systemUTC());
            first = engine.ingest(ds.cases());
            eventsAfterFirst = log.size();
        }
        int eventsAfterSecond;
        try (EventLog log = new EventLog(file)) {
            CaseSignalEngine engine = new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT),
                    Clock.systemUTC());
            second = engine.ingest(ds.cases());
            eventsAfterSecond = log.size();
        }
        System.out.println("first replay:  " + Json.write(first.toJson()));
        System.out.println("second replay (after restart): " + Json.write(second.toJson()));
        boolean ok = second.ingested() == 0 && second.newIncidents() == 0 && second.newSuggestions() == 0
                && second.newFollowUps() == 0 && eventsAfterFirst == eventsAfterSecond;
        System.out.println(ok ? "PASS: second replay created no cases, incidents, links or follow-ups"
                : "FAIL: second replay changed state");
        if (!ok) System.exit(1);
    }
}
