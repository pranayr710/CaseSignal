package dev.casesignal;

import dev.casesignal.api.HttpApi;
import dev.casesignal.api.TenantRegistry;
import dev.casesignal.security.*;
import dev.casesignal.store.*;
import dev.casesignal.ops.BackupService;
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
import java.util.Properties;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;

/** Command line entry point. */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        dev.casesignal.ops.JsonLogFormatter.install();
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("help")) {
            usage();
            return;
        }
        Map<String, String> opt = options(args);
        switch (args[0]) {
            case "serve" -> serve(opt);
            case "bootstrap" -> {
                Path data = dataDirectory(opt); AuthStore auth = authentication(data);
                String tenant = opt.getOrDefault("tenant","default"), username = opt.getOrDefault("username","admin");
                String password = System.getenv(opt.getOrDefault("password-env","CASESIGNAL_BOOTSTRAP_PASSWORD"));
                auth.bootstrap(tenant,username,password);
                System.out.println("Created the first administrator for tenant " + AuthStore.tenant(tenant) + ". Start the server and sign in; no credentials were printed.");
            }
            case "recover-admin" -> {
                AuthStore auth=authentication(dataDirectory(opt));
                dev.casesignal.ops.RecoveryService.recoverAdministrator(auth.jdbcUrl(),auth.jdbcProperties(),opt.getOrDefault("tenant","default"),opt.getOrDefault("username","admin"),System.getenv(opt.getOrDefault("password-env","CASESIGNAL_BOOTSTRAP_PASSWORD")));
                System.out.println("Recovery administrator reset. Revalidate each user's access before reactivating accounts; reissue service keys.");
            }
            case "backup" -> {
                if (!opt.containsKey("out")) throw new IllegalArgumentException("Provide --out backups/workspace.csbk");
                BackupService.backup(dataDirectory(opt),Path.of(opt.get("out")),backupKey());
                System.out.println("Encrypted backup written. Keep its key separately from the archive.");
            }
            case "restore" -> {
                if (!opt.containsKey("source") || !opt.containsKey("out")) throw new IllegalArgumentException("Provide --source backup.csbk --out a-new-workspace-directory");
                BackupService.restore(Path.of(opt.get("source")),Path.of(opt.get("out")),backupKey());
                System.out.println("Backup authenticated and restored with all accounts disabled and sessions/keys revoked. Run recover-admin before starting the restored workspace.");
            }
            case "backup-keygen" -> {
                if (!opt.containsKey("out")) throw new IllegalArgumentException("Provide --out a-private-key-file");
                Path keyFile=Path.of(opt.get("out")).toAbsolutePath();Files.createDirectories(keyFile.getParent());
                Files.writeString(keyFile,BackupService.generateKey(),java.nio.file.StandardOpenOption.CREATE_NEW);
                BackupService.restrict(keyFile,false);
                System.out.println("Backup key created. Store it outside source control and separately from backups.");
            }
            case "import-jsonl" -> {
                Path data = dataDirectory(opt);
                if (!opt.containsKey("source")) throw new IllegalArgumentException("Provide --source legacy/events.jsonl");
                try (EventStore store = new JdbcEventStore(databaseUrl(data), databaseProperties(),AuthStore.tenant(opt.getOrDefault("tenant","default")))) {
                    int imported = EventStores.importJsonl(Path.of(opt.get("source")),store);
                    System.out.println("Imported " + imported + " events; the source file was preserved.");
                }
            }
            case "export-events" -> {
                Path data = dataDirectory(opt);
                if (!opt.containsKey("out")) throw new IllegalArgumentException("Provide --out backup.jsonl");
                try (EventStore store = new JdbcEventStore(databaseUrl(data),databaseProperties(),AuthStore.tenant(opt.getOrDefault("tenant","default")))) {
                    store.export(Path.of(opt.get("out"))); System.out.println("Exported tenant events. Treat this file as confidential customer data.");
                }
            }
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
                                [--production true] [--demo true]
                  bootstrap     [--tenant default] [--username admin] [--data var]
                                password read from CASESIGNAL_BOOTSTRAP_PASSWORD, never a command argument
                  recover-admin [--tenant default] [--username admin] [--data var] (offline only)
                  import-jsonl  --source FILE [--tenant default] [--data var]
                  export-events --out FILE [--tenant default] [--data var]
                  backup        --out FILE.csbk [--data var] (SQLite; encrypted)
                  restore       --source FILE.csbk --out NEW_DIRECTORY
                  backup-keygen --out PRIVATE_KEY_FILE
                  generate      [--seed 42] [--out data]
                  evaluate      [--dataset DIR]   (default: generated seed 42)
                  replay-check  [--data DIR]      replays the dataset twice into a fresh log and verifies
                                                   the second replay creates nothing""");
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> m = new HashMap<>();
        Set<String> allowed = Set.of("host","port","data","dataset","seed","out","tenant","username","password-env","production","demo","local-container","source");
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("expected --option value, got: " + args[i]);
            }
            String key = args[i].substring(2);
            if (!allowed.contains(key)) throw new IllegalArgumentException("Unknown option: " + key);
            if (m.put(key,args[++i]) != null) throw new IllegalArgumentException("Repeated option: " + key);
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
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be 1–65535");
        Path data = dataDirectory(opt);
        Dataset ds = dataset(opt);
        boolean demo = flag(opt.getOrDefault("demo","false"));
        boolean production = flag(opt.getOrDefault("production",env("CASESIGNAL_PRODUCTION","false")));
        boolean loopback = Set.of("127.0.0.1","localhost","::1").contains(host);
        HttpApi api;
        AutoCloseable resources;
        if (demo) {
            if (production || !loopback) throw new IllegalArgumentException("Demo mode is restricted to loopback and cannot run in production");
            EventLog log = new EventLog(data.resolve("events.jsonl"));
            CaseSignalEngine engine = new CaseSignalEngine(log,new HybridDetector(DetectorConfig.DEFAULT),Clock.systemUTC());
            api = new HttpApi(engine,ds,host,port); resources = log;
        } else {
            AuthStore auth = authentication(data);
            if (!auth.hasUsers()) throw new IllegalStateException("Initialize a tenant with the bootstrap command before starting secure mode");
            boolean secureCookies = flag(env("CASESIGNAL_SECURE_COOKIES",String.valueOf(production)));
            if (production && !secureCookies) throw new IllegalArgumentException("Production requires Secure cookies");
            if (!loopback && !secureCookies && !flag(opt.getOrDefault("local-container","false"))) throw new IllegalArgumentException("Non-loopback bindings require production HTTPS or explicit --local-container true");
            String defaults = "http://127.0.0.1:" + port + ",http://localhost:" + port;
            String originText = System.getenv("CASESIGNAL_ALLOWED_ORIGINS");
            if (production && (originText == null || originText.isBlank())) throw new IllegalArgumentException("Configure CASESIGNAL_ALLOWED_ORIGINS for the public HTTPS origin");
            Set<String> origins = Arrays.stream((originText == null ? defaults : originText).split(",")).map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
            if (!loopback && !secureCookies && origins.stream().anyMatch(s -> { String h = java.net.URI.create(s).getHost(); return !Set.of("localhost","127.0.0.1").contains(h); })) throw new IllegalArgumentException("Local-container mode permits loopback origins only");
            TenantRegistry tenants = new TenantRegistry(databaseUrl(data),databaseProperties(),Clock.systemUTC(),DetectorConfig.DEFAULT,64);
            Set<String> proxies=Arrays.stream(env("CASESIGNAL_TRUSTED_PROXIES","").split(",")).map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
            AuthService service = new AuthService(auth,secureCookies,origins,Clock.systemUTC(),proxies);
            boolean replay = !production && flag(env("CASESIGNAL_ENABLE_REPLAY","false"));
            api = new HttpApi(tenants,service,ds,host,port,replay); resources = tenants;
        }
        api.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            api.stop();
            try {
                resources.close();
            } catch (Exception ignored) {
                // exiting anyway
            }
        }));
        System.out.println("CaseSignal listening on " + host + ":" + api.port() + " in " + (demo ? "loopback demo" : "authenticated") + " mode");
    }

    private static boolean flag(String value) {
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("Boolean options must be true or false");
        return Boolean.parseBoolean(value);
    }
    private static String env(String name, String fallback) { String value = System.getenv(name); return value == null || value.isBlank() ? fallback : value; }
    private static Path dataDirectory(Map<String,String> options) throws Exception {
        Path data = Path.of(options.getOrDefault("data", "var")).toAbsolutePath().normalize(); Files.createDirectories(data); return data;
    }
    private static String databaseUrl(Path data) { return env("CASESIGNAL_DB_URL","jdbc:sqlite:" + data.resolve("events.db")); }
    private static Properties databaseProperties() {
        Properties properties = new Properties();
        properties.setProperty("connectTimeout","5"); properties.setProperty("socketTimeout","15");
        String user = System.getenv("CASESIGNAL_DB_USER"), password = System.getenv("CASESIGNAL_DB_PASSWORD");
        if (user != null) properties.setProperty("user",user); if (password != null) properties.setProperty("password",password);
        return properties;
    }
    private static String backupKey() throws Exception {
        String file=System.getenv("CASESIGNAL_BACKUP_KEY_FILE");
        return file == null || file.isBlank() ? System.getenv("CASESIGNAL_BACKUP_KEY") : Files.readString(Path.of(file)).strip();
    }
    private static AuthStore authentication(Path data) {
        String defaultUrl = databaseUrl(data).startsWith("jdbc:postgresql:") ? databaseUrl(data) : "jdbc:sqlite:" + data.resolve("identity.db");
        Properties properties = databaseProperties();
        String user = System.getenv("CASESIGNAL_AUTH_DB_USER"), password = System.getenv("CASESIGNAL_AUTH_DB_PASSWORD");
        if (user != null) properties.setProperty("user",user); if (password != null) properties.setProperty("password",password);
        return new AuthStore(env("CASESIGNAL_AUTH_JDBC_URL",defaultUrl),properties,Clock.systemUTC());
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
