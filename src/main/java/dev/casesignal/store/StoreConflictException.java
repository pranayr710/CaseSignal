package dev.casesignal.store;

/**
 * Another writer committed first (for example a duplicate sequence number or key). Nothing from
 * the failed transaction was kept; the caller may refresh and retry the whole command.
 */
public final class StoreConflictException extends RuntimeException {
    public StoreConflictException(String message, Throwable cause) {
        super(message, cause);
    }
}
