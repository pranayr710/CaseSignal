package dev.casesignal.engine;

import java.time.Instant;

/**
 * One line of history, derived from the stored event. {@code actor} is the recorded agent, or
 * {@code system} for detector and ingest events.
 */
public record AuditEntry(long seq, String type, Instant at, String actor, String incidentId, String caseId,
                         String summary) {}
