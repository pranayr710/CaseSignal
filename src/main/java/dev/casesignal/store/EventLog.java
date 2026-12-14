package dev.casesignal.store;

import dev.casesignal.json.Json;
import dev.casesignal.json.JsonException;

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
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Append-only JSON-lines event log for a single tenant. Every event carries a deterministic
 * idempotency key; an append whose key is already present is a no-op. Writes are forced to disk
 * before they return.
 *
 * <p>A transaction with more than one event is written in a single write, each line carrying
 * {@code "tx"} (the first event's sequence number) and the last one {@code "txEnd": true}. On
 * open, an incomplete trailing transaction or a torn final line (crash mid-write) is truncated;
 * corruption anywhere else fails loudly rather than silently dropping history. Lines without
 * transaction markers (older logs, single-event writes) load as before. An exclusive file lock
 * prevents two processes writing the same log.
 */
public final class EventLog implements EventStore {

    public record Event(long seq, String type, String key, Instant at, Map<String, Object> data) {
        public Map<String, Object> toJson() {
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

    /** Non-null while a transaction is open; its events are not yet on disk. */
    private List<Event> pending;
    private final Set<String> pendingKeys = new HashSet<>();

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

    // ------------------------------------------------------------------ loading

    private record Parsed(List<Event> events, long truncateAt, boolean missingFinalNewline) {}

    private void load() throws IOException {
        // Read through the locked channel: on Windows the lock blocks reads from other handles.
        long size = channel.size();
        if (size > Integer.MAX_VALUE - 8) throw new IllegalStateException("event log too large: " + file);
        ByteBuffer buf = ByteBuffer.allocate((int) size);
        while (buf.hasRemaining()) {
            if (channel.read(buf, buf.position()) < 0) break;
        }
        Parsed p = parse(buf.array(), file);
        for (Event e : p.events) add(e);
        if (p.truncateAt >= 0) {
            channel.truncate(p.truncateAt);
            channel.force(true);
            truncatedTornLine = true;
        } else if (p.missingFinalNewline) {
            // Complete JSON but missing newline: terminate it so the next append starts cleanly.
            channel.write(ByteBuffer.wrap(new byte[] {'\n'}), channel.size());
            channel.force(true);
        }
    }

    /**
     * Parses a log image. Complete events are returned; an unterminated last line or an
     * incomplete trailing transaction yields {@code truncateAt}; anything else malformed throws.
     */
    private static Parsed parse(byte[] all, Path file) {
        List<Event> out = new ArrayList<>();
        List<Event> tx = new ArrayList<>();
        long txId = -1;
        long txStart = -1;
        int lineStart = 0;
        boolean missingNewline = false;
        for (int i = 0; i <= all.length; i++) {
            boolean end = i == all.length;
            if (!end && all[i] != '\n') continue;
            String line = new String(all, lineStart, i - lineStart, StandardCharsets.UTF_8).strip();
            if (!line.isEmpty()) {
                Map<String, Object> m;
                Event e;
                try {
                    m = Json.parseObject(line);
                    e = event(m);
                } catch (JsonException | IllegalArgumentException | ClassCastException | NullPointerException ex) {
                    if (end) {
                        // Torn final line: drop it, and any transaction it belonged to.
                        return new Parsed(out, txStart >= 0 ? txStart : lineStart, false);
                    }
                    throw new IllegalStateException("corrupt event log line at byte " + lineStart + " in " + file
                            + ": " + ex.getMessage(), ex);
                }
                long expected = out.size() + tx.size() + 1L;
                if (e.seq() != expected) {
                    throw new IllegalStateException("event log sequence gap at byte " + lineStart + " in " + file
                            + ": expected " + expected + ", found " + e.seq());
                }
                Object t = m.get("tx");
                if (t == null) {
                    if (!tx.isEmpty()) {
                        throw new IllegalStateException("event outside an unfinished transaction at byte " + lineStart
                                + " in " + file);
                    }
                    out.add(e);
                } else {
                    long id = ((Number) t).longValue();
                    if (tx.isEmpty()) {
                        txId = id;
                        txStart = lineStart;
                    } else if (id != txId) {
                        throw new IllegalStateException("interleaved transactions at byte " + lineStart + " in " + file);
                    }
                    tx.add(e);
                    if (Boolean.TRUE.equals(m.get("txEnd"))) {
                        out.addAll(tx);
                        tx.clear();
                        txStart = -1;
                    }
                }
                missingNewline = end;
            }
            lineStart = i + 1;
        }
        if (!tx.isEmpty()) return new Parsed(out, txStart, false);
        return new Parsed(out, -1, missingNewline);
    }

    @SuppressWarnings("unchecked")
    private static Event event(Map<String, Object> m) {
        return new Event(((Number) m.get("seq")).longValue(), Objects.requireNonNull((String) m.get("type")),
                Objects.requireNonNull((String) m.get("key")), Instant.parse((String) m.get("at")),
                (Map<String, Object>) Objects.requireNonNull(m.get("data")));
    }

    /**
     * Reads a log without locking or modifying it (for import and inspection). An incomplete
     * trailing transaction or torn final line is ignored; other corruption throws. On Windows the
     * read fails while another process holds the log open.
     */
    public static List<Event> readOnly(Path file) {
        try {
            return parse(Files.readAllBytes(file), file).events;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void add(Event e) {
        if (!keys.add(e.key())) {
            throw new IllegalStateException("duplicate key in event log: " + e.key());
        }
        events.add(e);
    }

    // ------------------------------------------------------------------ writing

    @Override
    public synchronized Event append(String type, String key, Instant at, Map<String, Object> data) {
        if (keys.contains(key) || pendingKeys.contains(key)) return null;
        Event e = new Event(size() + 1L, type, key, at, data);
        if (pending != null) {
            pending.add(e);
            pendingKeys.add(key);
            return e;
        }
        write(List.of(e));
        add(e);
        return e;
    }

    @Override
    public synchronized <T> T transaction(Supplier<T> work) {
        if (pending != null) return work.get(); // join the outer transaction
        pending = new ArrayList<>();
        try {
            T result = work.get();
            write(pending);
            for (Event e : pending) add(e);
            return result;
        } finally {
            pending = null;
            pendingKeys.clear();
        }
    }

    private void write(List<Event> batch) {
        if (batch.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        long txId = batch.get(0).seq();
        for (int i = 0; i < batch.size(); i++) {
            Map<String, Object> m = batch.get(i).toJson();
            if (batch.size() > 1) {
                m.put("tx", txId);
                if (i == batch.size() - 1) m.put("txEnd", true);
            }
            sb.append(Json.write(m)).append('\n');
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        long start = -1;
        try {
            start = channel.size();
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) channel.write(buf, start + buf.position());
            channel.force(true);
        } catch (IOException ex) {
            if (start >= 0) {
                try {
                    channel.truncate(start); // keep the file consistent for later appends
                } catch (IOException ignored) {
                    // the incomplete tail is discarded on the next open anyway
                }
            }
            throw new UncheckedIOException("failed to append events starting at " + batch.get(0).key(), ex);
        }
    }

    // ------------------------------------------------------------------ queries

    @Override
    public synchronized boolean contains(String key) {
        return keys.contains(key) || pendingKeys.contains(key);
    }

    @Override
    public synchronized List<Event> events() {
        List<Event> all = new ArrayList<>(events);
        if (pending != null) all.addAll(pending);
        return Collections.unmodifiableList(all);
    }

    @Override
    public synchronized int size() {
        return events.size() + (pending == null ? 0 : pending.size());
    }

    @Override
    public List<Event> refresh() {
        return List.of(); // exclusive lock: nobody else can have written
    }

    @Override
    public String tenantId() {
        return "default";
    }

    @Override
    public synchronized void export(Path target) {
        EventStores.writeJsonl(List.copyOf(events), target);
    }

    /** True when opening found and removed an incomplete trailing line or transaction. */
    public boolean truncatedTornLine() {
        return truncatedTornLine;
    }

    @Override
    public synchronized void close() {
        try {
            try {
                if (lock.isValid()) lock.release();
            } finally {
                channel.close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
