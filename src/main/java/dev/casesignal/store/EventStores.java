package dev.casesignal.store;

import dev.casesignal.json.Json;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** Backup and migration helpers shared by the store implementations. */
public final class EventStores {
    private EventStores() {}

    /**
     * Copies every event of a legacy JSON-lines log into {@code target} in one transaction,
     * preserving type, key, timestamp and data. Keys already present are skipped, so the import
     * can be re-run safely. The source file is only read, never modified or deleted.
     *
     * @return number of events imported
     */
    public static int importJsonl(Path legacyJsonl, EventStore target) {
        List<EventLog.Event> source = EventLog.readOnly(legacyJsonl);
        return target.transaction(() -> {
            int n = 0;
            for (EventLog.Event e : source) {
                if (target.append(e.type(), e.key(), e.at(), e.data()) != null) n++;
            }
            return n;
        });
    }

    /**
     * Writes events as JSON lines to a temporary file next to {@code target}, forces it to disk and
     * atomically moves it into place. Refuses to overwrite an existing file.
     */
    static void writeJsonl(List<EventLog.Event> events, Path target) {
        Path abs = target.toAbsolutePath();
        if (Files.exists(abs)) {
            throw new UncheckedIOException(new FileAlreadyExistsException(abs.toString(), null,
                    "export refuses to overwrite an existing file"));
        }
        Path dir = abs.getParent();
        Path tmp = null;
        try {
            if (dir != null) Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, ".casesignal-export-", ".tmp");
            try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (EventLog.Event e : events) {
                    w.write(Json.write(e.toJson()));
                    w.write('\n');
                }
            }
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE);
            tmp = null;
        } catch (IOException e) {
            throw new UncheckedIOException("export to " + abs + " failed", e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort cleanup of the temporary file
                }
            }
        }
    }
}
