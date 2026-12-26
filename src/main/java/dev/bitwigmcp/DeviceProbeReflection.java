package dev.bitwigmcp;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Diagnostic reflection probe for a device target. Invokes only explicitly
 * requested zero-arg methods (dot-separated path) and dumps the class shape of
 * the result. Used during reflection spikes to map obfuscated host symbols;
 * not part of the production workflow surface.
 */
final class DeviceProbeReflection {
    private DeviceProbeReflection() {}

    static AudioEventReflection.Result probe(Object target, String path) {
        try {
            if (target == null) {
                return err(404, "no_target", "device target is null");
            }
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"targetClass\":").append(Json.quote(target.getClass().getName()));
            sb.append(",\"path\":").append(Json.quote(path == null ? "" : path));

            Object current = target;
            List<String> steps = new ArrayList<>();
            String chain = path == null ? "" : path.trim();
            if (!chain.isEmpty()) {
                for (String raw : chain.split("\\.")) {
                    String token = raw.trim();
                    if (token.isEmpty()) continue;
                    if (token.endsWith("()")) token = token.substring(0, token.length() - 2);
                    Object next = invokeZeroArg(current, token);
                    steps.add("{\"call\":" + Json.quote(token)
                            + ",\"class\":" + Json.quote(next == null ? "null" : next.getClass().getName())
                            + ",\"value\":" + valueJson(next) + "}");
                    current = next;
                    if (current == null) break;
                }
            }
            sb.append(",\"steps\":[").append(String.join(",", steps)).append(']');
            if (current != null) {
                appendClass(sb, "target", current.getClass());
                if (current != target) {
                    appendClass(sb, "result", current.getClass());
                }
            } else {
                sb.append(",\"target\":null");
            }
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "probe_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void appendClass(StringBuilder sb, String key, Class<?> cls) {
        sb.append(",\"").append(key).append("\":{");
        sb.append("\"name\":").append(Json.quote(cls.getName()));
        List<String> hierarchy = new ArrayList<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            hierarchy.add(Json.quote(c.getName()));
        }
        sb.append(",\"hierarchy\":[").append(String.join(",", hierarchy)).append(']');

        List<String> ifaces = new ArrayList<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Class<?> i : c.getInterfaces()) ifaces.add(Json.quote(i.getName()));
        }
        sb.append(",\"interfaces\":[").append(String.join(",", ifaces)).append(']');

        Map<String, Method> methods = new LinkedHashMap<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) continue;
                String sig = m.getName() + "(" + params(m) + ")" + m.getReturnType().getName();
                methods.putIfAbsent(sig, m);
            }
        }
        sb.append(",\"methods\":[");
        boolean first = true;
        for (Method m : methods.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":").append(Json.quote(m.getName()));
            sb.append(",\"params\":").append(Json.quote(params(m)));
            sb.append(",\"return\":").append(Json.quote(m.getReturnType().getName()));
            sb.append(",\"declaring\":").append(Json.quote(m.getDeclaringClass().getSimpleName()));
            sb.append(",\"static\":").append(Modifier.isStatic(m.getModifiers()));
            sb.append(",\"public\":").append(Modifier.isPublic(m.getModifiers()));
            sb.append('}');
        }
        sb.append(']');

        Map<String, Field> fields = new LinkedHashMap<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.isSynthetic()) continue;
                fields.putIfAbsent(f.getName(), f);
            }
        }
        sb.append(",\"fields\":[");
        first = true;
        for (Field f : fields.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":").append(Json.quote(f.getName()));
            sb.append(",\"type\":").append(Json.quote(f.getType().getName()));
            sb.append('}');
        }
        sb.append("]}");
    }

    private static Object invokeZeroArg(Object target, String name) throws Exception {
        if (target == null) return null;
        if (target instanceof List<?> list) {
            if (name.equals("size")) return list.size();
            if (name.equals("isEmpty")) return list.isEmpty();
        }
        if (target instanceof Map<?, ?> map) {
            if (name.equals("size")) return map.size();
            if (name.equals("isEmpty")) return map.isEmpty();
        }
        if (name.startsWith("@")) {
            // @<method>:<Class>` invokes a one-Class-arg method such as ramona
            // ZR.yFC(Class)/TaW(Class) attribute lookups. '/' in the class name is
            // treated as '.' (path tokens are dot-separated).
            int colon = name.indexOf(':');
            if (colon <= 1) throw new NoSuchMethodException(name);
            String mname = name.substring(1, colon);
            if (mname.endsWith("()")) mname = mname.substring(0, mname.length() - 2);
            String cn = name.substring(colon + 1).replace('/', '.').trim();
            Class<?> argClass = Class.forName(cn);
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(mname) && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == Class.class) {
                        m.setAccessible(true);
                        try {
                            return m.invoke(target, argClass);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            Throwable cause = e.getCause() == null ? e : e.getCause();
                            throw new IllegalStateException(cause.getClass().getSimpleName() + ": " + cause.getMessage());
                        }
                    }
                }
            }
            throw new NoSuchMethodException(target.getClass().getName() + "." + mname + "(Class " + cn + ")");
        }
        int hashArg = name.indexOf('#');
        if (hashArg > 0) {
            String mname = name.substring(0, hashArg);
            int arg = Integer.parseInt(name.substring(hashArg + 1));
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(mname) && m.getParameterCount() == 1
                            && (m.getParameterTypes()[0] == int.class || m.getParameterTypes()[0] == Integer.class)) {
                        m.setAccessible(true);
                        try {
                            return m.invoke(target, arg);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            Throwable cause = e.getCause() == null ? e : e.getCause();
                            throw new IllegalStateException(cause.getClass().getSimpleName() + ": " + cause.getMessage());
                        }
                    }
                }
            }
            throw new NoSuchMethodException(target.getClass().getName() + "." + mname + "(int)");
        }
        if (name.startsWith("#") || (name.startsWith("[") && name.endsWith("]"))) {
            int idx;
            try {
                idx = Integer.parseInt(name.startsWith("#") ? name.substring(1) : name.substring(1, name.length() - 1));
            } catch (NumberFormatException e) {
                throw new NoSuchMethodException(name);
            }
            if (target instanceof List<?> list && idx >= 0 && idx < list.size()) return list.get(idx);
            throw new NoSuchMethodException(name);
        }
        List<Method> zeroArg = new ArrayList<>();
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) zeroArg.add(m);
            }
        }
        if (!zeroArg.isEmpty()) {
            Method m = zeroArg.get(0);
            m.setAccessible(true);
            try {
                return m.invoke(target);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                throw new IllegalStateException(cause.getClass().getSimpleName() + ": " + cause.getMessage());
            }
        }
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name + "()");
    }

    private static String params(Method m) {
        StringBuilder sb = new StringBuilder();
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ps[i].getName());
        }
        return sb.toString();
    }

    private static String valueJson(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        if (v instanceof String s) return Json.quote(s);
        if (v instanceof Class<?> c) return Json.quote(c.getName());
        if (v instanceof Enum<?> e) return Json.quote(e.name());
        return Json.quote(v.getClass().getName());
    }

    private static AudioEventReflection.Result err(int status, String code, String message) {
        return new AudioEventReflection.Result(status,
                "{\"ok\":false,\"error\":" + Json.quote(code) + ",\"message\":" + Json.quote(message) + "}");
    }
}
