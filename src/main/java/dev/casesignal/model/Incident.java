package dev.casesignal.model;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Mutable engine state for one incident. Only the engine mutates it, under its lock. */
public final class Incident {
    public enum Status { OPEN, RESOLVED, MERGED }

    public final String incidentId;
    public final String detector;
    public final String signature;
    public final String title;
    public final String product;
    public final String errorCode;
    public final String provider;
    public Instant firstSeen;
    public Instant lastSeen;
    public final Instant detectedAt;
    public Status status = Status.OPEN;
    public Instant resolvedAt;
    public String resolvedBy;
    /** Canonical incident this one was merged into (only when status is MERGED). */
    public String mergedInto;
    public Instant mergedAt;
    public String mergedBy;
    /** caseId → link, in suggestion order. */
    public final Map<String, CaseLink> links = new LinkedHashMap<>();

    public Incident(String incidentId, String detector, String signature, String title, String product,
                    String errorCode, String provider, Instant firstSeen, Instant lastSeen, Instant detectedAt) {
        this.incidentId = incidentId;
        this.detector = detector;
        this.signature = signature;
        this.title = title;
        this.product = product;
        this.errorCode = errorCode;
        this.provider = provider;
        this.firstSeen = firstSeen;
        this.lastSeen = lastSeen;
        this.detectedAt = detectedAt;
    }

    public long count(CaseLink.Status s) {
        return links.values().stream().filter(l -> l.status == s).count();
    }
}
