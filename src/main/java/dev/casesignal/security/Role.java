package dev.casesignal.security;

public enum Role {
    VIEWER, AGENT, ADMIN, INGESTOR;

    public boolean canRead() { return this != INGESTOR; }
    public boolean canOperate() { return this == AGENT || this == ADMIN; }
    public boolean canIngest() { return this == INGESTOR || canOperate(); }
    public boolean canAdminister() { return this == ADMIN; }
}
