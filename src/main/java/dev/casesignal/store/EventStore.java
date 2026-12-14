package dev.casesignal.store;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Durable, append-only event storage for one tenant. Every event carries a deterministic
 * idempotency key; appending an existing key is a no-op that returns null.
 *
 * <p>{@link #transaction(Supplier)} makes all appends inside it durable together or not at all.
 * Nested calls join the outer transaction. A {@link RuntimeException} thrown by the work rolls
 * the whole transaction back (store contents and the store's cached view) and is rethrown.
 */
public interface EventStore extends AutoCloseable {

    /** Appends unless the key exists. Returns the new event, or null when the key was already present. */
    EventLog.Event append(String type, String key, Instant at, Map<String, Object> data);

    /** All committed events (plus, inside a transaction, its own pending ones), in sequence order. */
    List<EventLog.Event> events();

    int size();

    boolean contains(String key);

    <T> T transaction(Supplier<T> work);

    /**
     * Loads events committed by other store instances since the last load and returns them in
     * sequence order. Stores that hold an exclusive lock return an empty list.
     */
    List<EventLog.Event> refresh();

    String tenantId();

    /**
     * Writes every committed event as JSON lines (the {@link EventLog} format) to {@code target},
     * via a temporary file that is atomically moved into place. Refuses to overwrite.
     */
    void export(Path target);

    @Override
    void close();
}
