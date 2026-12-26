package dev.bitwigmcp;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Moves the Drum Machine pad-grid UI scroller (the mini-grid strip's white-bordered
 * focused/shown bank) to an absolute MIDI pad key window.
 *
 * Bitwig 5.2 keeps the pad-grid UI state in the {@code drum_pads_scroller_widget}
 * view-model ({@code agx}), which is separate from the controller
 * {@code DrumPadBank.channelScrollPosition()} (that one only moves the gold
 * indication). The live widget is not reachable from the extension API, but the
 * Drum Machine document model ({@code rsD}, concrete {@code MsB}) registers the
 * widget's attribute listener ({@code agA}, holding the {@code agx}) in the
 * static listener registry {@code com.bitwig.ramona.core.zab.gEc}:
 *
 *   device -> v3W(rsD) -> MsB
 *   MsB -> zab.gEc.get(MsB) -> Ev (ArrayList of NFl listeners)
 *   agA.vyf -> agx (drum_pads_scroller_widget)
 *   agx.TaW(int) / "scroll_position" property -> focused pad-grid window
 *
 * Must run on Bitwig's document/event-dispatch thread.
 */
final class PadFocusReflection {
    private PadFocusReflection() {}

    static final class FocusResult {
        boolean modelFound = false;
        String modelClass = "";
        int listenerCount = 0;
        int widgetCount = 0;
        String widgetClass = "";
        int requestedScroll = -1;
        int beforeScroll = -1;
        int afterScroll = -1;
        int visibleColumns = -1;
        int visibleRows = -1;
        boolean widgetFound = false;
        boolean focused = false;
        String error = "";
        String discoveryNote = "";

        static FocusResult error(String message) {
            FocusResult r = new FocusResult();
            r.error = message == null ? "unknown" : message;
            return r;
        }

        static FocusResult error(Throwable t) {
            return error(t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        }
    }

    static FocusResult focusBank(Object deviceTarget, int bankStart) {
        FocusResult r = new FocusResult();
        r.requestedScroll = bankStart;
        if (deviceTarget == null) {
            r.error = "device_target_null";
            return r;
        }
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Class<?> rsD = Class.forName("rsD", false, loader);
            Method lookup = findMethod(deviceTarget.getClass(), "v3W", Class.class);
            if (lookup == null) {
                r.error = "device_v3W_class_lookup_not_found";
                return r;
            }
            Object model = lookup.invoke(deviceTarget, rsD);
            if (model == null) {
                r.error = "drum_machine_model_unavailable";
                return r;
            }
            r.modelFound = true;
            r.modelClass = model.getClass().getName();

            List<Object> widgets = findWidgets(model, r);
            r.widgetCount = widgets.size();
            if (widgets.isEmpty()) {
                r.error = "drum_ui_widget_not_open"
                        + (r.discoveryNote.isEmpty() ? "" : ":" + r.discoveryNote);
                return r;
            }
            r.widgetFound = true;
            r.widgetClass = widgets.get(0).getClass().getName();

            Object first = widgets.get(0);
            r.visibleColumns = readIntAccessor(first, "Rlz");
            r.visibleRows = readIntAccessor(first, "eib");
            r.beforeScroll = readScroll(first);

            int max = 128;
            if (r.visibleColumns > 0 && r.visibleRows > 0) {
                max = Math.max(0, 128 - r.visibleColumns * r.visibleRows);
            }
            int target = Math.max(0, Math.min(max, bankStart));

            boolean allFocused = true;
            int firstAfter = -1;
            for (Object widget : widgets) {
                setScroll(widget, target);
                int after = readScroll(widget);
                if (firstAfter < 0) firstAfter = after;
                if (after != target) allFocused = false;
            }
            r.afterScroll = firstAfter >= 0 ? firstAfter : readScroll(first);
            r.focused = allFocused && r.afterScroll == target;
            if (!r.focused) {
                r.error = "scroll_position_not_settled";
            }
            return r;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            r.error = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
            return r;
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return r;
        }
    }

    /**
     * Reads the live widget's scroll_position property (and visible rows/cols) without
     * changing it. Used by diagnostics/tests.
     */
    static FocusResult inspect(Object deviceTarget) {
        FocusResult r = new FocusResult();
        if (deviceTarget == null) {
            r.error = "device_target_null";
            return r;
        }
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Class<?> rsD = Class.forName("rsD", false, loader);
            Method lookup = findMethod(deviceTarget.getClass(), "v3W", Class.class);
            if (lookup == null) {
                r.error = "device_v3W_class_lookup_not_found";
                return r;
            }
            Object model = lookup.invoke(deviceTarget, rsD);
            if (model == null) {
                r.error = "drum_machine_model_unavailable";
                return r;
            }
            r.modelFound = true;
            r.modelClass = model.getClass().getName();
            List<Object> widgets = findWidgets(model, r);
            r.widgetCount = widgets.size();
            if (widgets.isEmpty()) {
                r.error = "drum_ui_widget_not_open"
                        + (r.discoveryNote.isEmpty() ? "" : ":" + r.discoveryNote);
                return r;
            }
            r.widgetFound = true;
            Object first = widgets.get(0);
            r.widgetClass = first.getClass().getName();
            r.visibleColumns = readIntAccessor(first, "Rlz");
            r.visibleRows = readIntAccessor(first, "eib");
            r.beforeScroll = readScroll(first);
            r.afterScroll = r.beforeScroll;
            r.requestedScroll = r.beforeScroll;
            r.focused = r.beforeScroll >= 0;
            return r;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            r.error = cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
            return r;
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return r;
        }
    }

    private static List<Object> findWidgets(Object model, FocusResult r) throws Exception {
        List<Object> widgets = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Field> candidates = findStaticMapFields(model.getClass());
        if (candidates.isEmpty()) {
            r.discoveryNote = "registry_field_not_found";
            return widgets;
        }
        Map<?, ?> map = null;
        Object listeners = null;
        String chosenField = "";
        for (Field f : candidates) {
            Object mapObj = f.get(null);
            if (!(mapObj instanceof Map<?, ?> m)) continue;
            Object entry;
            synchronized (m) {
                entry = m.get(model);
            }
            if (entry != null) {
                map = m;
                listeners = entry;
                chosenField = f.getDeclaringClass().getName() + "." + f.getName();
                break;
            }
            if (map == null) {
                map = m;
                chosenField = f.getDeclaringClass().getName() + "." + f.getName();
            }
        }
        if (map == null) {
            r.discoveryNote = "registry_not_map:candidates=" + candidates.size();
            return widgets;
        }
        if (listeners == null) {
            r.discoveryNote = "listener_entry_missing:field=" + chosenField
                    + ":mapSize=" + map.size()
                    + ":modelClass=" + model.getClass().getName();
            return widgets;
        }
        if (!(listeners instanceof Iterable<?> iterable)) {
            r.discoveryNote = "listener_entry_not_iterable:" + listeners.getClass().getName();
            return widgets;
        }
        int listenerCount = 0;
        StringBuilder classes = new StringBuilder();
        for (Object listener : iterable) {
            if (listener == null) continue;
            listenerCount++;
            if (classes.length() < 120) {
                if (classes.length() > 0) classes.append(',');
                classes.append(listener.getClass().getName());
            }
            Object widget = listener instanceof Iterable<?> ? null : extractWidget(listener);
            if (widget != null && seen.add(widget)) {
                widgets.add(widget);
            }
        }
        r.listenerCount = listenerCount;
        if (widgets.isEmpty()) {
            r.discoveryNote = "no_agx_listener:count=" + listenerCount + ":classes=" + classes;
        }
        return widgets;
    }

    private static List<Field> findStaticMapFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (!Map.class.isAssignableFrom(f.getType())) continue;
                if (!"gEc".equals(f.getName())) continue;
                try {
                    f.setAccessible(true);
                    out.add(f);
                } catch (Throwable ignored) {
                    // keep searching
                }
            }
        }
        return out;
    }

    private static Object extractWidget(Object listener) {
        if (isWidgetClass(listener.getClass())) return listener;
        for (Class<?> c = listener.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!isWidgetClass(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(listener);
                    if (v != null) return v;
                } catch (Throwable ignored) {
                    // keep searching
                }
            }
        }
        return null;
    }

    private static boolean isWidgetClass(Class<?> c) {
        if (c == null) return false;
        String n = c.getName();
        return "agx".equals(n) || n.endsWith(".agx");
    }

    private static int readScroll(Object widget) {
        try {
            Method rRg = findMethod(widget.getClass(), "rRg", String.class);
            if (rRg != null) {
                Object prop = rRg.invoke(widget, "scroll_position");
                if (prop != null) {
                    Method getInt = findMethod(prop.getClass(), "getIntegerValue");
                    if (getInt != null) {
                        Object v = getInt.invoke(prop);
                        if (v instanceof Number n) return n.intValue();
                    }
                    Method getValue = findMethod(prop.getClass(), "getValue");
                    if (getValue != null) {
                        Object v = getValue.invoke(prop);
                        if (v instanceof Number n) return n.intValue();
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through to backing field
        }
        Object fieldVal = readIntField(widget, "TaW");
        return fieldVal instanceof Integer i ? i : -1;
    }

    private static void setScroll(Object widget, int target) throws Exception {
        Method setter = findMethod(widget.getClass(), "TaW", int.class);
        if (setter != null) {
            try {
                setter.setAccessible(true);
                setter.invoke(widget, target);
                return;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (!(cause instanceof AssertionError)) {
                    throw e;
                }
                // fall back to the settable property directly
            }
        }
        Method rRg = findMethod(widget.getClass(), "rRg", String.class);
        if (rRg == null) throw new NoSuchMethodException("rRg(String)");
        Object prop = rRg.invoke(widget, "scroll_position");
        if (prop == null) throw new NoSuchMethodException("scroll_position property");
        Method setInt = findMethod(prop.getClass(), "setIntegerValue", int.class);
        if (setInt == null) throw new NoSuchMethodException("setIntegerValue(int)");
        setInt.setAccessible(true);
        setInt.invoke(prop, target);
    }

    private static int readIntAccessor(Object target, String methodName) {
        try {
            Method m = findMethod(target.getClass(), methodName);
            if (m != null) {
                m.setAccessible(true);
                Object v = m.invoke(target);
                if (v instanceof Number n) return n.intValue();
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return -1;
    }

    private static Object readIntField(Object target, String fieldName) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!f.getName().equals(fieldName)) continue;
                if (f.getType() != int.class && f.getType() != Integer.class) continue;
                try {
                    f.setAccessible(true);
                    return f.get(target);
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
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
                    if (!actual[i].equals(params[i])) {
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
