package dev.casesignal.store;

import dev.casesignal.json.Json;
import dev.casesignal.json.JsonException;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Append-only JSON-lines event log. Every event carries a deterministic idempotency key; an
 * append whose key is already present is a no-op. Each append is forced to disk before it
 * returns. On open, a torn final line (crash mid-write) is truncated; corruption anywhere else
 * fails loudly rather than silently dropping history. An exclusive file lock prevents two
 * processes writing the same log.
 */
public final class EventLog implements Closeable {

    public record Event(long seq, String type, String key, Instant at, Map<String, Object> data) {
        Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", seq);
            m.put("type", type);
            m.put("key", key);
            m.put("at", at.toString());
            m.put("data", data);
            return m;
        }
    }

    private final Path file;
    private final FileChannel channel;
    private final FileLock lock;
    private final List<Event> events = new ArrayList<>();
    private final Set<String> keys = new HashSet<>();
    private boolean truncatedTornLine;

    public EventLog(Path file) {
        this.file = file;
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                channel.close();
                throw new IllegalStateException("event log already open in this process: " + file, e);
            }
            if (lock == null) {
                channel.close();
                throw new IllegalStateException("event log is locked by another process: " + file);
            }
            try {
                load();
            } catch (IOException | RuntimeException e) {
                try {
                    lock.release();
                } finally {
                    channel.close();
                }
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void load() throws IOException {
        // Read through the locked channel: on Windows the lock blocks reads from other handles.
        long size = channel.size();
        if (size > Integer.MAX_VALUE - 8) throw new IllegalStateException("event log too large: " + file);
        ByteBuffer buf = ByteBuffer.allocate((int) size);
        while (buf.hasRemaining()) {
            if (channel.read(buf, buf.position()) < 0) break;
        }
        byte[] all = buf.array();
        int lineStart = 0;
        for (int i = 0; i <= all.length; i++) {
            boolean end = i == all.length;
            if (!end && all[i] != '\n') continue;
            if (i > lineStart) {
                String line = new String(all, lineStart, i - lineStart, StandardCharsets.UTF_8).strip();
                if (!line.isEmpty()) {
                    try {
                        add(parse(line));
                    } catch (JsonException | IllegalArgumentException | ClassCastException | NullPointerException e) {
                        // Only an unterminated final line is a torn write. A newline-terminated record was
                        // fully written, so a parse failure there is corruption and must not be dropped.
                        if (!end) {
                            throw new IllegalStateException("corrupt event log line at byte " + lineStart + " in "
                                    + file + ": " + e.getMessage(), e);
                        }
                        channel.truncate(lineStart);
                        channel.force(true);
                        truncatedTornLine = true;
                        break;
                    }
                }
            }
            lineStart = i + 1;
        }
        if (!truncatedTornLine && all.length > 0 && all[all.length - 1] != '\n') {
            // Complete JSON but missing newline: terminate it so the next append starts cleanly.
            channel.write(ByteBuffer.wrap(new byte[] {'\n'}), channel.size());
            channel.force(true);
        }
    }

    @SuppressWarnings("unchecked")
    private static Event parse(String line) {
        Map<String, Object> m = Json.parseObject(line);
        return new Event(((Number) m.get("seq")).longValue(), (String) m.get("type"),
                java.util.Objects.requireNonNull((String) m.get("key")), Instant.parse((String) m.get("at")),
                (Map<String, Object>) m.get("data"));
    }

    private void add(Event e) {
        if (!keys.add(e.key())) {
            throw new IllegalStateException("duplicate key in event log: " + e.key());
        }
        events.add(e);
    }

    /** Appends unless the key exists. Returns the new event, or null when it was a duplicate. */
    public synchronized Event append(String type, String key, Instant at, Map<String, Object> data) {
        if (keys.contains(key)) return null;
        Event e = new Event(events.size() + 1L, type, key, at, data);
        byte[] bytes = (Json.write(e.toJson()) + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            long pos = channel.size();
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) channel.write(buf, pos + buf.position());
            channel.force(true);
        } catch (IOException ex) {
            throw new UncheckedIOException("failed to append event " + key, ex);
        }
        add(e);
        return e;
    }

    public synchronized boolean contains(String key) {
        return keys.contains(key);
    }

    public synchronized List<Event> events() {
        return Collections.unmodifiableList(new ArrayList<>(events));
    }

    public synchronized int size() {
        return events.size();
    }

    /** True when opening found and removed an incomplete trailing line. */
    public boolean truncatedTornLine() {
        return truncatedTornLine;
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            if (lock.isValid()) lock.release();
        } finally {
            channel.close();
        }
    }
}
