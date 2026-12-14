package dev.casesignal.security;

public final class AuthException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status;
    public final String code;
    public AuthException(int status, String code, String message) { super(message); this.status = status; this.code = code; }
    public static AuthException unauthorized() { return new AuthException(401, "unauthorized", "Sign in with a valid credential"); }
    public static AuthException forbidden() { return new AuthException(403, "forbidden", "Your role does not permit this action"); }
}
