package dev.bitwigmcp.reflect;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Marshals work onto Bitwig's document/event-dispatch thread via the host
 * dispatcher resolved from the active profile ({@code GFi.ZUz()} on 5.2).
 * Re-entrant calls run inline instead of queueing behind themselves.
 */
public final class DocumentThread {
    private static final ThreadLocal<Boolean> ON_DOCUMENT = new ThreadLocal<>();

    private static volatile String cachedProfileId;
    private static volatile Object dispatcher;
    private static volatile Method isEventDispatchThread;
    private static volatile Method asyncExec;

    private DocumentThread() {}

    static void reset() {
        cachedProfileId = null;
        dispatcher = null;
        isEventDispatchThread = null;
        asyncExec = null;
    }

    private static void ensureResolved() {
        HostProfile profile = ReflectionRuntime.activeProfile();
        String profileId = profile == null ? "<none>" : profile.id();
        if (cachedProfileId != null && cachedProfileId.equals(profileId) && dispatcher != null) return;
        synchronized (DocumentThread.class) {
            if (cachedProfileId != null && cachedProfileId.equals(profileId) && dispatcher != null) return;
            try {
                Method instance = ReflectionRuntime.resolveOp("host.instance", null);
                Method edt = ReflectionRuntime.resolveOp("host.isEventDispatchThread", null);
                Method async = ReflectionRuntime.resolveOp("host.asyncExec", null);
                Object app = instance.invoke(null);
                dispatcher = app;
                isEventDispatchThread = edt;
                asyncExec = async;
                cachedProfileId = profileId;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                throw new ReflectionUnavailable("could not initialize host dispatcher: " + message(cause), cause);
            } catch (Throwable t) {
                throw new ReflectionUnavailable("could not initialize host dispatcher: " + message(t), t);
            }
        }
    }

    public static boolean isDocumentThread() {
        if (Boolean.TRUE.equals(ON_DOCUMENT.get())) return true;
        try {
            ensureResolved();
            Object result = isEventDispatchThread.invoke(dispatcher);
            return Boolean.TRUE.equals(result);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void asyncExec(Runnable task) {
        ensureResolved();
        Runnable wrapped = () -> {
            ON_DOCUMENT.set(Boolean.TRUE);
            try {
                task.run();
            } finally {
                ON_DOCUMENT.remove();
            }
        };
        try {
            asyncExec.invoke(dispatcher, wrapped);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            throw new ReflectionUnavailable("host asyncExec failed: " + message(cause), cause);
        } catch (Throwable t) {
            throw new ReflectionUnavailable("host asyncExec failed: " + message(t), t);
        }
    }

    public static void runNow(Runnable task) {
        if (isDocumentThread()) {
            task.run();
        } else {
            asyncExec(task);
        }
    }

    public static <T> T await(Callable<T> task, long timeoutMs) {
        if (isDocumentThread()) {
            try {
                return task.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new ReflectionUnavailable("document-thread task failed: " + message(e), e);
            }
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        asyncExec(() -> {
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new ReflectionUnavailable("timed out waiting for the document thread");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReflectionUnavailable("interrupted waiting for the document thread");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            throw new ReflectionUnavailable("document-thread task failed: " + message(cause), cause);
        }
    }

    private static String message(Throwable t) {
        if (t == null) return "unknown error";
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
