package dev.bitwigmcp;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Diagnostic snapshot/diff helper for live Bitwig model exploration.
 *
 * Captures primitive/string/enum getters, fields, and collection summaries for
 * objects reachable from a device target by zero-arg method/field paths. Used
 * during reflection spikes to map UI-triggered state changes to host symbols.
 */
final class DeviceWatchReflection {
    private DeviceWatchReflection() {}

    static Map<String, String> capture(Object target, List<String> paths) {
        return capture(target, paths, null);
    }

    /**
     * Capture with an optional leaf-name filter (field/getter names). An empty or
     * null filter keeps everything; otherwise only fields/getters whose bare name
     * is in the filter are read, which avoids traversing huge maps like clip `vyf`.
     */
    static Map<String, String> capture(Object target, List<String> paths, Set<String> fieldFilter) {
        Map<String, String> out = new LinkedHashMap<>();
        if (target == null) return out;
        if (paths == null || paths.isEmpty()) paths = List.of("");
        for (String rawPath : paths) {
            String path = rawPath == null ? "" : rawPath.trim();
            Object current = target;
            StringBuilder resolved = new StringBuilder();
            if (!path.isEmpty()) {
                for (String token : path.split("\\.")) {
                    Object next = step(current, token.trim());
                    resolved.append('.').append(token.trim());
                    if (next == null) {
                        out.put("path:" + path, "null");
                        current = null;
                        break;
                    }
                    current = next;
                }
            }
            if (current == null) continue;
            String prefix = path.isEmpty() ? "root" : path;
            out.put("path:" + prefix, current.getClass().getName() + "@" + id(current));
            collectObject(current, prefix, out, fieldFilter);
        }
        return out;
    }

    private static Object step(Object target, String token) {
        if (target == null || token.isEmpty()) return null;
        String t = token.endsWith("()") ? token.substring(0, token.length() - 2) : token;
        if (t.startsWith("#") || (t.startsWith("[") && t.endsWith("]"))) {
            int idx;
            try {
                idx = Integer.parseInt(t.startsWith("#") ? t.substring(1) : t.substring(1, t.length() - 1));
            } catch (NumberFormatException e) {
                return null;
            }
            if (target instanceof List<?> list && idx >= 0 && idx < list.size()) return list.get(idx);
            return null;
        }
        Method m = findZeroArg(target.getClass(), t);
        if (m != null) {
            try {
                m.setAccessible(true);
                return m.invoke(target);
            } catch (Throwable ignored) {
                // fall back to field
            }
        }
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(t);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static void collectObject(Object obj, String prefix, Map<String, String> out, Set<String> fieldFilter) {
        boolean filtered = fieldFilter != null && !fieldFilter.isEmpty();
        // Collections and maps are summarized safely instead of reflecting into JDK
        // internals (Collections$UnmodifiableRandomAccessList throws
        // InaccessibleObjectException on size()/isEmpty()).
        if (obj instanceof Collection<?> col) {
            if (!filtered || fieldFilter.contains("size")) {
                out.put(prefix + "#size()", String.valueOf(col.size()));
            }
            if (!filtered || fieldFilter.contains("items")) {
                out.put(prefix + "#items()", summary(col));
            }
            return;
        }
        if (obj instanceof Map<?, ?> map) {
            if (!filtered || fieldFilter.contains("size")) {
                out.put(prefix + "#size()", String.valueOf(map.size()));
            }
            if (!filtered || fieldFilter.contains("keys")) {
                out.put(prefix + "#keys()", summary(map));
            }
            return;
        }
        Class<?> cls = obj.getClass();
        // Fields first (including inherited).
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.isSynthetic()) continue;
                if (filtered && !fieldFilter.contains(f.getName())) continue;
                String key = prefix + "@" + f.getName();
                try {
                    f.setAccessible(true);
                    out.put(key, summary(f.get(obj)));
                } catch (Throwable t) {
                    out.put(key, "<err:" + t.getClass().getSimpleName() + ">");
                }
            }
        }
        // Zero-arg getters/methods on the hierarchy.
        Map<String, Method> methods = new LinkedHashMap<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge() || m.getParameterCount() != 0) continue;
                if (Modifier.isStatic(m.getModifiers())) continue;
                String n = m.getName();
                if (n.equals("getClass") || n.equals("hashCode") || n.equals("toString")
                        || n.equals("clone") || n.equals("finalize") || n.equals("notify")
                        || n.equals("notifyAll") || n.equals("wait")) continue;
                methods.putIfAbsent(n, m);
            }
        }
        for (Map.Entry<String, Method> e : methods.entrySet()) {
            Method m = e.getValue();
            String n = m.getName();
            if (filtered && !fieldFilter.contains(n)) continue;
            Class<?> rt = m.getReturnType();
            String key = prefix + "#" + n + "()";
            if (rt == void.class) continue;
            if (!isSimple(rt) && !Collection.class.isAssignableFrom(rt) && !Map.class.isAssignableFrom(rt)) {
                // Non-simple object return: record only the declared return type, do not invoke.
                out.put(key, "<" + rt.getName() + ">");
                continue;
            }
            try {
                m.setAccessible(true);
                Object v = m.invoke(obj);
                out.put(key, summary(v));
            } catch (Throwable t) {
                out.put(key, "<err:" + t.getClass().getSimpleName() + ">");
            }
        }
    }

    private static boolean isSimple(Class<?> rt) {
        return rt.isPrimitive() || rt == String.class || rt == UUID.class
                || rt == Boolean.class || rt == Integer.class || rt == Long.class
                || rt == Double.class || rt == Float.class || rt == Short.class
                || rt == Byte.class || rt == Character.class || rt.isEnum();
    }

    private static String summary(Object v) {
        if (v == null) return "null";
        Class<?> c = v.getClass();
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        if (v instanceof Character ch) return "'" + ch + "'";
        if (v instanceof String s) return Json.quote(truncate(s, 200));
        if (v instanceof Enum<?> e) return c.getSimpleName() + "." + e.name();
        if (v instanceof UUID u) return u.toString();
        if (v instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("size=").append(col.size()).append(" [");
            int i = 0;
            for (Object item : col) {
                if (i > 0) sb.append(", ");
                if (i >= 24) { sb.append("..."); break; }
                if (item == null) sb.append("null");
                else {
                    sb.append(item.getClass().getSimpleName()).append('@').append(id(item));
                    if (item instanceof String s) sb.append(':').append(truncate(s, 60));
                    else if (item instanceof Enum<?> en) sb.append(':').append(en.name());
                    else if (item instanceof Number || item instanceof Boolean) sb.append(':').append(item);
                }
                i++;
            }
            return sb.append(']').toString();
        }
        if (v instanceof Map<?, ?> map) {
            return "size=" + map.size() + " keys=" + map.keySet();
        }
        return c.getName() + "@" + id(v);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max) + "...";
    }

    private static int id(Object o) {
        return System.identityHashCode(o);
    }

    private static Method findZeroArg(Class<?> start, String name) {
        for (Class<?> c = start; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers())) {
                    return m;
                }
            }
        }
        return null;
    }

    static String diffJson(Map<String, String> before, Map<String, String> after) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"changes\":{");
        boolean first = true;
        for (Map.Entry<String, String> e : after.entrySet()) {
            String k = e.getKey();
            if (!before.containsKey(k)) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote("add:" + k)).append(":{\"after\":")
                        .append(Json.quote(e.getValue())).append('}');
            } else if (!before.get(k).equals(e.getValue())) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote("chg:" + k)).append(":{\"before\":")
                        .append(Json.quote(before.get(k))).append(",\"after\":")
                        .append(Json.quote(e.getValue())).append('}');
            }
        }
        for (Map.Entry<String, String> e : before.entrySet()) {
            String k = e.getKey();
            if (!after.containsKey(k)) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote("del:" + k)).append(":{\"before\":")
                        .append(Json.quote(e.getValue())).append('}');
            }
        }
        return sb.append("}}").toString();
    }
}
