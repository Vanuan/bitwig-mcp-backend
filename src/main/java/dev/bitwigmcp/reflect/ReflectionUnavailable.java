package dev.bitwigmcp.reflect;

/**
 * Thrown when an internal host symbol cannot be resolved or the active host build
 * is not covered by any reflection profile. Callers map this to HTTP 501
 * {@code reflection_unavailable}.
 */
public class ReflectionUnavailable extends RuntimeException {
    public ReflectionUnavailable(String message) {
        super(message);
    }

    public ReflectionUnavailable(String message, Throwable cause) {
        super(message, cause);
    }
}
