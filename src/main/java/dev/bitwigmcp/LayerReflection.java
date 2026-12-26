package dev.bitwigmcp;

import com.bitwig.extension.api.project.parameter.Unit;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Writes arranger automation on a device-layer parameter through Bitwig's own
 * document API value-atom classes. The Controller API exposes no automation
 * writer, but Bitwig's internal ApiBooleanValueAtom / ApiAutomationEvents
 * (used by the DAWproject importer) can be invoked reflectively on the
 * internal atom behind a layer's mute proxy.
 */
final class LayerReflection {
    private LayerReflection() {}

    private static final String API_DOC_PKG = "com.bitwig.flt.document.api.document.";
    private static final String API_UNIT_PKG = "com.bitwig.extension.api.project.parameter.";

    /** Extract the internal model target behind a Controller API proxy. */
    static Object targetOf(Object proxy) {
        if (proxy == null) return null;
        try {
            Method m = proxy.getClass().getMethod("getTarget");
            m.setAccessible(true);
            return m.invoke(proxy);
        } catch (Throwable ignored) {
            try {
                Method m = proxy.getClass().getMethod("getDeepestTarget");
                m.setAccessible(true);
                return m.invoke(proxy);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    /**
     * Append a new empty layer (device chain) to a layered device container.
     * Works on the internal device target (hYc): hst().iah() is the
     * parallel nested device-chain container; ApiParallelNestedDeviceChainContainer
     * .createChain() is Bitwig's own importer-side creation path.
     */
    static int addLayer(Object deviceTarget) throws Exception {
        if (deviceTarget == null) throw new IllegalArgumentException("device target is null");
        ClassLoader loader = deviceTarget.getClass().getClassLoader();
        Method hst = findPublicNoArg(deviceTarget.getClass(), "hst");
        if (hst == null) throw new IllegalStateException("device target has no hst() method");
        Object proxy = hst.invoke(deviceTarget);
        if (proxy == null) throw new IllegalStateException("device hst() returned null");
        Method iah = findPublicNoArg(proxy.getClass(), "iah");
        if (iah == null) throw new IllegalStateException("device container has no iah() method");
        Object container = iah.invoke(proxy);
        if (container == null) throw new IllegalStateException("device container iah() returned null");
        Class<?> containerClass = Class.forName(
                "com.bitwig.flt.document.core.master.device.JIf", true, loader);
        if (!containerClass.isInstance(container)) {
            throw new IllegalStateException("unexpected layer container class: " + container.getClass().getName());
        }
        Class<?> apiClass = Class.forName(
                API_DOC_PKG + "ApiParallelNestedDeviceChainContainer", true, loader);
        Constructor<?> ctor = apiClass.getConstructor(containerClass);
        Object api = ctor.newInstance(container);
        Method createChain = apiClass.getMethod("createChain");
        createChain.invoke(api);
        return 1;
    }

    /** Resolve the owning document (CtZ) from a device target. */
    static Object documentOf(Object deviceTarget) {
        if (deviceTarget == null) return null;
        try {
            Method m = findPublicNoArg(deviceTarget.getClass(), "MUU");
            return m == null ? null : m.invoke(deviceTarget);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findPublicNoArg(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // continue up the hierarchy
            }
        }
        return null;
    }

    /**
     * Replace the arranger automation of a boolean parameter (e.g. a layer mute)
     * with the supplied sorted points (time in beats). Must run on the document
     * thread.
     */
    static void setBooleanAutomation(Object booleanAtomTarget, List<double[]> points) throws Exception {
        if (booleanAtomTarget == null) throw new IllegalArgumentException("boolean atom target is null");
        if (points == null || points.isEmpty()) throw new IllegalArgumentException("points are required");
        ClassLoader loader = booleanAtomTarget.getClass().getClassLoader();
        Class<?> wlUClass = Class.forName("wlU", true, loader);
        Class<?> atomClass = Class.forName(API_DOC_PKG + "ApiBooleanValueAtom", true, loader);
        if (!wlUClass.isInstance(booleanAtomTarget)) {
            throw new IllegalArgumentException("proxy target is not a wlU atom: "
                    + booleanAtomTarget.getClass().getName());
        }
        Constructor<?> atomCtor = atomClass.getConstructor(wlUClass);
        Object atom = atomCtor.newInstance(booleanAtomTarget);

        Class<?> eventsClass = Class.forName(API_DOC_PKG + "ApiAutomationEvents", true, loader);
        Constructor<?> eventsCtor = eventsClass.getConstructor(Unit.class);
        Object events = eventsCtor.newInstance(Unit.NONE);
        Method addPoint = eventsClass.getMethod("addPoint", double.class, Object.class);
        for (double[] pt : points) {
            addPoint.invoke(events, pt[0], Boolean.valueOf(pt[1] >= 0.5));
        }
        Class<?> automatableClass = Class.forName(API_UNIT_PKG + "AutomationEvents", true, loader);
        Method setAutomation = atomClass.getMethod("setAutomation", automatableClass);
        setAutomation.invoke(atom, events);
    }
}
