package dev.casesignal.engine;

/** A request the engine refuses. {@code status} maps to an HTTP status code. */
public class EngineException extends RuntimeException {
    public final int status;
    public final String code;

    public EngineException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static EngineException notFound(String what) {
        return new EngineException(404, "not_found", what + " not found");
    }

    public static EngineException conflict(String message) {
        return new EngineException(409, "conflict", message);
    }

    public static EngineException badRequest(String message) {
        return new EngineException(400, "bad_request", message);
    }
}
