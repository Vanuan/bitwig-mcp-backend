package dev.bitwigmcp;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and sets Bitwig 5.2 document-editor panel visibility (Device panel,
 * Inspector, Mixer, Note/Detail Editor, Automation Editor, Browser, Mappings,
 * On-screen Keyboard, Project, Output Monitoring, Arranger) and exposes the
 * panel layout mode through the public {@code Application} API.
 *
 * The public Application API can toggle panels ({@code toggleDevices()},
 * {@code toggleInspector()}, {@code toggleMixer()}, ...) but does not expose
 * whether a panel is currently visible. Bitwig's document widget ({@code LU})
 * stores the toggle state as boolean properties in the document view settings
 * ({@code yQo}); each panel widget descriptor ({@code sF}) maps its panel to a
 * {@code pSo}/boolean property. {@code LU.vyf(Class, boolean)} is the same
 * method {@code ApplicationProxy.toggleDevices()} etc. call, so replaying it
 * with {@code false} after reading the current state gives deterministic
 * show/hide behavior while keeping Bitwig's own layout update logic.
 *
 * Must run on Bitwig's document/event-dispatch thread.
 */
final class PanelReflection {
    private PanelReflection() {}

    /** Panel key -> obfuscated 5.2 document-widget descriptor class name. */
    private static final Map<String, String> PANEL_CLASSES = new LinkedHashMap<>();
    static {
        PANEL_CLASSES.put("devices", "rx");
        PANEL_CLASSES.put("inspector", "rF");
        PANEL_CLASSES.put("mixer", "rM");
        PANEL_CLASSES.put("detailEditor", "ru");
        PANEL_CLASSES.put("automationEditor", "qX");
        PANEL_CLASSES.put("browser", "sL");
        PANEL_CLASSES.put("mappings", "rI");
        PANEL_CLASSES.put("onscreenKeyboard", "rZ");
        PANEL_CLASSES.put("project", "sI");
        PANEL_CLASSES.put("outputMonitoring", "sS");
    }

    /** Extra panel keys that live on the document HpC model instead of a descriptor class. */
    private static final List<String> DOCUMENT_PANELS = Arrays.asList("clipLauncher", "arranger");

    static final class PanelInfo {
        String key = "";
        String className = "";
        String descriptorName = "";
        Boolean visible;
        boolean known = false;
        String error = "";
    }

    static final class State {
        boolean widgetFound = false;
        String widgetClass = "";
        String error = "";
        final Map<String, PanelInfo> panels = new LinkedHashMap<>();
    }

    static List<String> panelKeys() {
        java.util.ArrayList<String> keys = new java.util.ArrayList<>(PANEL_CLASSES.keySet());
        keys.addAll(DOCUMENT_PANELS);
        return keys;
    }

    static State inspect(Object application) {
        State state = new State();
        try {
            Object widget = getDocumentWidget(application);
            if (widget == null) {
                state.error = "document_widget_unavailable";
                return state;
            }
            state.widgetFound = true;
            state.widgetClass = widget.getClass().getName();
            Object viewSettings = invokeZeroArg(widget, "klT");
            for (Map.Entry<String, String> e : PANEL_CLASSES.entrySet()) {
                PanelInfo info = readPanel(widget, viewSettings, e.getKey(), e.getValue());
                state.panels.put(e.getKey(), info);
            }
            fillDocumentPanels(application, state);
            return state;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            state.error = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
            return state;
        } catch (Throwable t) {
            state.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return state;
        }
    }

    /**
     * Sets panel visibility flags deterministically (read current, toggle only when
     * it differs), then returns the re-read state. Unknown panel keys are ignored.
     */
    static State setPanels(Object application, Map<String, Boolean> requested) {
        State state = new State();
        try {
            Object widget = getDocumentWidget(application);
            if (widget == null) {
                state.error = "document_widget_unavailable";
                return state;
            }
            state.widgetFound = true;
            state.widgetClass = widget.getClass().getName();
            Object viewSettings = invokeZeroArg(widget, "klT");
            for (Map.Entry<String, String> e : PANEL_CLASSES.entrySet()) {
                String key = e.getKey();
                String className = e.getValue();
                PanelInfo info = readPanel(widget, viewSettings, key, className);
                Boolean target = requested.get(key);
                if (target != null && info.known && info.visible != null && !target.equals(info.visible)) {
                    try {
                        setPanel(widget, viewSettings, className, target);
                        PanelInfo after = readPanel(widget, viewSettings, key, className);
                        if (after.known) {
                            info = after;
                        }
                    } catch (Throwable t) {
                        info.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                    }
                }
                state.panels.put(key, info);
            }
            fillDocumentPanels(application, state);
            // Apply explicit Clip Launcher / Arranger timeline visibility changes.
            // Toggle Arranger first: Bitwig may keep the Clip Launcher visible while
            // the Arranger timeline is hidden, and showing Arranger before hiding the
            // launcher lands in a consistent state for combined requests.
            Object hpC = getHpC(application);
            if (hpC != null) {
                Boolean arTarget = requested.get("arranger");
                if (arTarget != null) {
                    PanelInfo info = readDocumentPanel(hpC, "arranger", "ztv", "TaW");
                    if (info.visible != null && !arTarget.equals(info.visible)) {
                        try {
                            // LU.gEc(false) is Bitwig's own Arranger timeline show/hide toggle.
                            Method toggle = findMethod(widget.getClass(), "gEc", boolean.class);
                            if (toggle != null) {
                                toggle.setAccessible(true);
                                toggle.invoke(widget, false);
                            } else {
                                Method set = findMethod(hpC.getClass(), "TaW", boolean.class);
                                if (set != null) { set.setAccessible(true); set.invoke(hpC, arTarget); }
                            }
                        } catch (Throwable t) {
                            info.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                        }
                        state.panels.put("arranger",
                                readDocumentPanel(hpC, "arranger", "ztv", "TaW"));
                    } else {
                        state.panels.put("arranger", info);
                    }
                }
                Boolean clTarget = requested.get("clipLauncher");
                if (clTarget != null) {
                    PanelInfo info = readDocumentPanel(hpC, "clipLauncher", "Jfu", "v3W");
                    if (info.visible != null && !clTarget.equals(info.visible)) {
                        try {
                            // LU.v3W(false) is Bitwig's own Clip Launcher show/hide toggle.
                            Method toggle = findMethod(widget.getClass(), "v3W", boolean.class);
                            if (toggle != null) {
                                toggle.setAccessible(true);
                                toggle.invoke(widget, false);
                            } else {
                                Method set = findMethod(hpC.getClass(), "v3W", boolean.class);
                                if (set != null) { set.setAccessible(true); set.invoke(hpC, clTarget); }
                            }
                        } catch (Throwable t) {
                            info.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                        }
                        state.panels.put("clipLauncher",
                                readDocumentPanel(hpC, "clipLauncher", "Jfu", "v3W"));
                    } else {
                        state.panels.put("clipLauncher", info);
                    }
                }
            }
            return state;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            state.error = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
            return state;
        } catch (Throwable t) {
            state.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return state;
        }
    }

    private static void fillDocumentPanels(Object application, State state) {
        try {
            Object hpC = getHpC(application);
            if (hpC == null) {
                state.panels.put("clipLauncher", docPanelUnknown("clipLauncher", "document_settings_unavailable"));
                state.panels.put("arranger", docPanelUnknown("arranger", "document_settings_unavailable"));
                return;
            }
            state.panels.put("clipLauncher",
                    readDocumentPanel(hpC, "clipLauncher", "Jfu", "v3W"));
            state.panels.put("arranger",
                    readDocumentPanel(hpC, "arranger", "ztv", "TaW"));
        } catch (Throwable t) {
            String err = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            state.panels.put("clipLauncher", docPanelUnknown("clipLauncher", err));
            state.panels.put("arranger", docPanelUnknown("arranger", err));
        }
    }

    private static PanelInfo docPanelUnknown(String key, String error) {
        PanelInfo info = new PanelInfo();
        info.key = key;
        info.className = "HpC";
        info.descriptorName = "clipLauncher".equals(key) ? "Clip Launcher" : "Arranger Timeline";
        info.error = error;
        return info;
    }

    private static PanelInfo readDocumentPanel(Object hpC, String key, String getter, String setter) {
        PanelInfo info = docPanelUnknown(key, "visibility_unavailable");
        try {
            Object val = invokeZeroArg(hpC, getter);
            if (val instanceof Boolean b) {
                info.visible = b;
                info.known = true;
                info.error = "";
            }
        } catch (Throwable t) {
            info.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
        }
        return info;
    }

    private static Object getHpC(Object application) throws Exception {
        Object doc = invokeZeroArg(application, "getDocument");
        if (doc == null) return null;
        Object xpS = invokeZeroArg(doc, "HwB");
        if (xpS == null) return null;
        return invokeZeroArg(xpS, "MYv");
    }

    private static PanelInfo readPanel(Object widget, Object viewSettings, String key, String className) {
        PanelInfo info = new PanelInfo();
        info.key = key;
        info.className = className;
        try {
            Class<?> panelClass = loadClass(widget.getClass().getClassLoader(), className);
            if (panelClass == null) {
                info.error = "class_not_found";
                return info;
            }
            Object descriptor = invokeOneArg(widget, "vyf", Class.class, panelClass);
            if (descriptor == null) {
                info.error = "descriptor_not_found";
                return info;
            }
            info.descriptorName = invokeStringZeroArg(descriptor, "Cym");
            if (info.descriptorName.isEmpty()) {
                info.descriptorName = invokeStringZeroArg(descriptor, "ARD");
            }
            Object prop = getPanelProperty(descriptor, viewSettings);
            if (prop != null) {
                Object val = invokeZeroArg(prop, "getBoolValue");
                if (val instanceof Boolean b) {
                    info.visible = b;
                    info.known = true;
                } else {
                    info.error = "visibility_value_unavailable";
                }
                return info;
            }
            // Panels that live in a sub-panel slot store the active panel id as a
            // string (rj -> W1m); visible == current value equals descriptor.ARD().
            Object rj = getSubpanelHolder(widget, descriptor, info.className);
            if (rj != null) {
                Object w1m = getPanelProperty(rj, viewSettings);
                if (w1m != null) {
                    Object val = invokeZeroArg(w1m, "getValue");
                    String activeId = invokeStringZeroArg(descriptor, "ARD");
                    if (val instanceof String s && !activeId.isEmpty()) {
                        info.visible = activeId.equals(s);
                        info.known = true;
                        return info;
                    }
                }
            }
            info.error = "visibility_property_unavailable";
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            info.error = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
        } catch (Throwable t) {
            info.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
        }
        return info;
    }

    private static void setPanel(Object widget, Object viewSettings, String className, boolean target) throws Exception {
        Class<?> panelClass = loadClass(widget.getClass().getClassLoader(), className);
        if (panelClass == null) throw new ClassNotFoundException(className);
        // Mirror ApplicationProxy: LU.vyf(Class, boolean) toggles/focuses the panel.
        Method toggle = findMethod(widget.getClass(), "vyf", Class.class, boolean.class);
        if (toggle != null) {
            try {
                toggle.setAccessible(true);
                toggle.invoke(widget, panelClass, false);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (!(cause instanceof AssertionError)) throw e;
            }
        }
        // Fallback / final guarantee: write the view setting directly.
        PanelInfo now = readPanel(widget, viewSettings, "", className);
        if (now.visible != null && now.visible == target) return;
        Object descriptor = invokeOneArg(widget, "vyf", Class.class, panelClass);
        if (descriptor == null) throw new NoSuchMethodException("panel descriptor " + className);
        Object prop = getPanelProperty(descriptor, viewSettings);
        if (prop != null) {
            Method setBool = findMethod(prop.getClass(), "setBoolValue", boolean.class);
            if (setBool != null) {
                setBool.setAccessible(true);
                setBool.invoke(prop, target);
                return;
            }
            Method setValue = findMethod(prop.getClass(), "setValue", Boolean.class);
            if (setValue != null) {
                setValue.setAccessible(true);
                setValue.invoke(prop, Boolean.valueOf(target));
                return;
            }
        }
        Object rj = getSubpanelHolder(widget, descriptor, className);
        if (rj != null) {
            Object w1m = getPanelProperty(rj, viewSettings);
            if (w1m != null) {
                String activeId = invokeStringZeroArg(descriptor, "ARD");
                Method setStr = findMethodAssignable(w1m.getClass(), "setValue", String.class);
                if (setStr != null && !activeId.isEmpty()) {
                    setStr.setAccessible(true);
                    setStr.invoke(w1m, target ? activeId : "");
                    return;
                }
            }
        }
        throw new NoSuchMethodException("panel visibility property " + className);
    }

    private static Object getSubpanelHolder(Object widget, Object descriptor, String descriptorClassName) {
        try {
            ClassLoader loader = widget.getClass().getClassLoader();
            Class<?> rjClass = loadClass(loader, "rj");
            if (rjClass == null) return null;
            return invokeOneArg(descriptor, "yFC", Class.class, rjClass);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethodAssignable(Class<?> cls, String name, Class<?> argType) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (!m.getName().equals(name)) continue;
                if (m.getParameterCount() != 1) continue;
                if (!m.getParameterTypes()[0].isAssignableFrom(argType)) continue;
                return m;
            }
        }
        return null;
    }

    private static Object getPanelProperty(Object descriptor, Object viewSettings) throws Exception {
        if (viewSettings == null) return null;
        for (Class<?> c = descriptor.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (!m.getName().equals("vyf")) continue;
                if (m.getParameterCount() != 1) continue;
                Class<?> p = m.getParameterTypes()[0];
                if (p == Class.class) continue;
                if (!p.isAssignableFrom(viewSettings.getClass())) continue;
                m.setAccessible(true);
                try {
                    return m.invoke(descriptor, viewSettings);
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    throw new IllegalStateException(cause.getClass().getSimpleName() + ": " + cause.getMessage());
                }
            }
        }
        return null;
    }

    private static Object getDocumentWidget(Object application) throws Exception {
        if (application == null) return null;
        Method m = findMethod(application.getClass(), "getDocumentWidget");
        if (m == null) throw new NoSuchMethodException("getDocumentWidget");
        m.setAccessible(true);
        return m.invoke(application);
    }

    private static Object invokeZeroArg(Object target, String name) throws Exception {
        if (target == null) return null;
        Method m = findMethod(target.getClass(), name);
        if (m == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name + "()");
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static String invokeStringZeroArg(Object target, String name) {
        try {
            Object v = invokeZeroArg(target, name);
            return v instanceof String s ? s : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Object invokeOneArg(Object target, String name, Class<?> argType, Object arg) throws Exception {
        if (target == null) return null;
        Method m = findMethod(target.getClass(), name, argType);
        if (m == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name + "(Class)");
        m.setAccessible(true);
        return m.invoke(target, arg);
    }

    private static Class<?> loadClass(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (!m.getName().equals(name)) continue;
                if (m.getParameterCount() != params.length) continue;
                Class<?>[] actual = m.getParameterTypes();
                boolean match = true;
                for (int i = 0; i < params.length; i++) {
                    if (actual[i] != params[i] && !actual[i].isAssignableFrom(params[i])) {
                        match = false;
                        break;
                    }
                }
                if (match) return m;
            }
        }
        return null;
    }
}
