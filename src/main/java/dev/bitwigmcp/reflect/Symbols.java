package dev.bitwigmcp.reflect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reflection primitives used by the bridge. Method lookup prefers the configured
 * profile (name + JVM descriptor, then descriptor-only) so a future Bitwig build
 * can be supported by renaming symbols in data rather than in call sites.
 */
public final class Symbols {
    private Symbols() {}

    // ------------------------------------------------------------------
    // Dynamic model access (existing token-based surface)
    // ------------------------------------------------------------------

    public static Object findField(Object target, String name) {
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // keep walking
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    public static Object callOptional(Object target, String name, Object... args) {
        try {
            return call(target, name, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object call(Object target, String name, Object... args) throws Exception {
        if (target == null) throw new NullPointerException("target is null for " + name);
        // Prefer the active profile's descriptor-aware binding when it declares one;
        // this also prevents a coincidental same-named method from being called.
        Method m = resolveAliasMethod(target.getClass(), name, args);
        if (m == null) m = findMethod(target.getClass(), name, args);
        if (m == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "." + name + "/" + args.length);
        }
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw e;
        }
    }

    private static Method resolveAliasMethod(Class<?> target, String token, Object[] args) {
        java.util.List<HostProfile.AliasBinding> bindings = ReflectionRuntime.aliasBindings(target, token);
        if (bindings.isEmpty()) return null;
        Method best = null;
        int bestScore = Integer.MAX_VALUE;
        for (HostProfile.AliasBinding b : bindings) {
            Method candidate = null;
            if (b.desc != null && !b.desc.isEmpty()) {
                candidate = findMethodByDescriptor(target, List.of(b.name), b.desc);
            } else {
                candidate = findMethod(target, b.name, args);
            }
            if (candidate == null) continue;
            int score = score(candidate.getParameterTypes(), args);
            if (score >= 0 && score < bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    public static Method findMethod(Class<?> start, String name, Object... args) {
        Method best = null;
        int bestScore = Integer.MAX_VALUE;
        for (Class<?> c = start; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
                int score = score(m.getParameterTypes(), args);
                if (score >= 0 && score < bestScore) {
                    best = m;
                    bestScore = score;
                }
            }
        }
        if (best != null) return best;
        for (Method m : start.getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            int score = score(m.getParameterTypes(), args);
            if (score >= 0 && score < bestScore) {
                best = m;
                bestScore = score;
            }
        }
        return best;
    }

    public static int score(Class<?>[] paramTypes, Object[] args) {
        if (paramTypes.length != args.length) return -1;
        int total = 0;
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> p = paramTypes[i];
            Object a = args[i];
            if (a == null) {
                if (p.isPrimitive()) return -1;
                total += 2;
                continue;
            }
            Class<?> aClass = a.getClass();
            if (p.equals(aClass)) {
                // exact reference match
            } else if (p.isInstance(a)) {
                total += 1;
            } else if (p.isPrimitive() && wrapper(p).equals(aClass)) {
                // exact primitive match
            } else if (p.isPrimitive() && a instanceof Number && isNumeric(p)) {
                total += 2;
            } else {
                return -1;
            }
        }
        return total;
    }

    public static Class<?> wrapper(Class<?> primitive) {
        if (primitive == boolean.class) return Boolean.class;
        if (primitive == byte.class) return Byte.class;
        if (primitive == short.class) return Short.class;
        if (primitive == int.class) return Integer.class;
        if (primitive == long.class) return Long.class;
        if (primitive == float.class) return Float.class;
        if (primitive == double.class) return Double.class;
        if (primitive == char.class) return Character.class;
        return primitive;
    }

    public static boolean isNumeric(Class<?> p) {
        return p == byte.class || p == short.class || p == int.class || p == long.class
                || p == float.class || p == double.class;
    }

    public static List<?> asList(Object value) {
        if (value instanceof List<?> list) return list;
        if (value instanceof Iterable<?> it) {
            List<Object> out = new ArrayList<>();
            for (Object o : it) out.add(o);
            return out;
        }
        throw new IllegalArgumentException("expected List, got "
                + (value == null ? "null" : value.getClass().getName()));
    }

    public static Object enumValue(ClassLoader loader, String classKey, String name) throws Exception {
        if (name == null) return null;
        Class<?> c = ReflectionRuntime.classForOptional(classKey, loader);
        if (c == null) c = Class.forName(classKey, false, loader);
        try {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class) c, name.trim().toUpperCase(Locale.ROOT));
            return value;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unsupported " + classKey + " value '" + name + "'");
        }
    }

    // ------------------------------------------------------------------
    // Profile / descriptor-aware resolution
    // ------------------------------------------------------------------

    public static Method findMethodByDescriptor(Class<?> start, List<String> names, String desc) {
        for (Method m : allDeclaredMethods(start)) {
            if (names != null && !names.isEmpty() && !names.contains(m.getName())) continue;
            if (desc == null || desc.isEmpty() || methodDescriptor(m).equals(desc)) return m;
        }
        return null;
    }

    public static Method findMethodByDescriptor(Class<?> start, String desc) {
        return findMethodByDescriptor(start, null, desc);
    }

    public static Method findUniqueMethodByName(Class<?> start, List<String> names) {
        Method found = null;
        for (Method m : allDeclaredMethods(start)) {
            if (names != null && !names.contains(m.getName())) continue;
            if (found != null) return null;
            found = m;
        }
        return found;
    }

    public static Constructor<?> findConstructorByDescriptor(Class<?> owner, String desc) {
        for (Constructor<?> c : owner.getDeclaredConstructors()) {
            if (desc == null || desc.isEmpty() || constructorDescriptor(c).equals(desc)) return c;
        }
        return null;
    }

    private static List<Method> allDeclaredMethods(Class<?> start) {
        List<Method> out = new ArrayList<>();
        for (Class<?> c = start; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) out.add(m);
        }
        for (Method m : start.getMethods()) {
            if (!out.contains(m)) out.add(m);
        }
        return out;
    }

    public static String methodDescriptor(Method m) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) sb.append(typeDescriptor(p));
        return sb.append(')').append(typeDescriptor(m.getReturnType())).toString();
    }

    public static String constructorDescriptor(Constructor<?> c) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : c.getParameterTypes()) sb.append(typeDescriptor(p));
        return sb.append(")V").toString();
    }

    private static String typeDescriptor(Class<?> c) {
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == byte.class) return "B";
        if (c == char.class) return "C";
        if (c == short.class) return "S";
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c.isArray()) return "[" + typeDescriptor(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }
}
