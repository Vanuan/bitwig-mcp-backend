package dev.bitwigmcp.reflect;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Single Bitwig undo transaction ({@code Eke} / {@code duX} on 5.2), resolved
 * entirely through the active profile. Replaces the four duplicated transaction
 * blocks that previously lived in {@code AudioEventReflection}.
 */
public final class UndoTransaction {
    /** The host's edit transaction refused to start (mapped to 409 undo_refused). */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    /** Unexpected failure while opening or committing the transaction. */
    public static final class Failed extends RuntimeException {
        public Failed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final Object eke;
    private final Method commitMethod;
    private final Method cancelMethod;
    private boolean finished;

    private UndoTransaction(Object eke, Method commitMethod, Method cancelMethod) {
        this.eke = eke;
        this.commitMethod = commitMethod;
        this.cancelMethod = cancelMethod;
    }

    public static UndoTransaction begin(Object document, String label) {
        if (document == null) throw new ReflectionUnavailable("document is null");
        ClassLoader loader = document.getClass().getClassLoader();
        Class<?> contextClass = ReflectionRuntime.classFor("zab", loader);
        if (!contextClass.isInstance(document)) {
            throw new ReflectionUnavailable("document is not a ramona zab context");
        }
        Constructor<?> ctor = ReflectionRuntime.resolveConstructor("undo.listenerCtor", loader);
        Method startMethod = ReflectionRuntime.resolveOp("undo.start", loader);
        Method commitMethod = ReflectionRuntime.resolveOp("undo.commit", loader);
        Method cancelMethod = ReflectionRuntime.hasOp("undo.cancel")
                ? ReflectionRuntime.resolveOp("undo.cancel", loader) : null;

        Object eke;
        try {
            // 5.2's listener ctor takes an unused context argument; 6.1.10 has
            // no-arg no-op listeners. Fill declared parameters with null.
            eke = ctor.newInstance(new Object[ctor.getParameterCount()]);
        } catch (InvocationTargetException e) {
            throw new Failed("could not create undo listener: " + message(e.getCause()), e.getCause());
        } catch (Throwable t) {
            throw new Failed("could not create undo listener: " + message(t), t);
        }

        // CtZ.idt() is what Bitwig's own actions call before starting a change gesture.
        Symbols.callOptional(document, "idt");

        boolean started;
        try {
            started = Boolean.TRUE.equals(startMethod.invoke(eke, document, label));
        } catch (InvocationTargetException e) {
            throw new Failed("could not start undo transaction: " + message(e.getCause()), e.getCause());
        } catch (Throwable t) {
            throw new Failed("could not start undo transaction: " + message(t), t);
        }
        if (!started) {
            throw new Refused("Bitwig's edit transaction refused to start");
        }
        return new UndoTransaction(eke, commitMethod, cancelMethod);
    }

    public boolean commit() {
        if (finished) return false;
        finished = true;
        try {
            return Boolean.TRUE.equals(commitMethod.invoke(eke));
        } catch (InvocationTargetException e) {
            throw new Failed("could not commit undo transaction: " + message(e.getCause()), e.getCause());
        } catch (Throwable t) {
            throw new Failed("could not commit undo transaction: " + message(t), t);
        }
    }

    /**
     * Closes the transaction after a failed edit. Uses an explicit cancel binding
     * when the profile provides one; otherwise commits best-effort so the host's
     * undo frame is not left open (matching the previous bridge behavior).
     */
    public void abortQuietly() {
        if (finished) return;
        finished = true;
        if (cancelMethod != null) {
            try {
                cancelMethod.invoke(eke);
                return;
            } catch (Throwable ignored) {
                // fall through to best-effort commit
            }
        }
        try {
            commitMethod.invoke(eke);
        } catch (Throwable ignored) {
            // best effort to leave the undo stack consistent
        }
    }

    private static String message(Throwable t) {
        if (t == null) return "unknown error";
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
