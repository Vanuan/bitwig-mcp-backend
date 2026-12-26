package dev.bitwigmcp.reflect;

import com.bitwig.extension.controller.api.ControllerHost;
import dev.bitwigmcp.Json;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Host-independent facade over the profile-driven reflection layer. All entry
 * points resolve symbols lazily: nothing touches host classes at class-init time,
 * and an unexpected build only loses the ops that fail to resolve.
 */
public final class ReflectionRuntime {
    private static volatile HostProfile activeProfile;
    private static final ConcurrentHashMap<String, Class<?>> CLASS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Method> OP_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Constructor<?>> CTOR_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> ALIAS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<HostProfile.AliasBinding>> ALIAS_BINDINGS_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, SymbolProbe> PROBE_CACHE = new ConcurrentHashMap<>();

    private ReflectionRuntime() {}

    /** Result of resolving every class and operation declared by a profile. */
    public static final class SymbolProbe {
        public final Map<String, Boolean> ops;
        public final Map<String, Boolean> classes;
        public final List<String> missing;
        public final boolean complete;

        SymbolProbe(Map<String, Boolean> ops, Map<String, Boolean> classes, List<String> missing) {
            this.ops = ops;
            this.classes = classes;
            this.missing = List.copyOf(missing);
            this.complete = missing.isEmpty() && !ops.isEmpty() && !classes.isEmpty();
        }
    }

    public static void setActiveProfile(HostProfile profile) {
        HostProfile previous = activeProfile;
        activeProfile = profile;
        if (previous != profile) resetCaches();
    }

    public static void resetCaches() {
        CLASS_CACHE.clear();
        OP_CACHE.clear();
        CTOR_CACHE.clear();
        ALIAS_CACHE.clear();
        ALIAS_BINDINGS_CACHE.clear();
        PROBE_CACHE.clear();
        DocumentThread.reset();
    }

    public static HostProfile activeProfile() {
        HostProfile p = activeProfile;
        if (p != null) return p;
        return ProfileRegistry.defaultProfile();
    }

    // ------------------------------------------------------------------
    // Host gate / capabilities
    // ------------------------------------------------------------------

    public static HostGate.Status status(ControllerHost host) {
        return HostGate.inspect(host);
    }

    public static void require(ControllerHost host) {
        HostGate.require(host);
    }

    public static String gateStatusJson(ControllerHost host) {
        return HostGate.inspect(host).toGateJson();
    }

    public static String summaryJson(ControllerHost host) {
        return HostGate.inspect(host).toSummaryJson();
    }

    /**
     * Resolves every class and operation in the profile and reports which symbols
     * are present. This is the structural verification used instead of a JAR hash.
     */
    public static SymbolProbe probe(HostProfile profile, ClassLoader loader) {
        if (profile == null) {
            return new SymbolProbe(new LinkedHashMap<>(), new LinkedHashMap<>(),
                    List.of("profile:missing"));
        }
        String key = "probe|" + profile.id() + "|" + loaderId(loader)
                + "|" + System.identityHashCode(profile);
        SymbolProbe cached = PROBE_CACHE.get(key);
        if (cached != null) return cached;
        setActiveProfile(profile);

        Map<String, Boolean> ops = new LinkedHashMap<>();
        Map<String, Boolean> classes = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String classKey : profile.classes().keySet()) {
            boolean ok;
            try {
                ok = classForOptional(classKey, loader) != null;
            } catch (Throwable t) {
                ok = false;
            }
            classes.put(classKey, ok);
            if (!ok) missing.add("class:" + classKey);
        }
        for (String op : profile.methodOps()) {
            boolean ok;
            try {
                HostProfile.MethodBinding binding = profile.methodBinding(op);
                if (binding != null && binding.isChain()) {
                    ok = true;
                    for (HostProfile.MethodBinding step : binding.steps) {
                        if (resolveStep(step, loader) == null) {
                            ok = false;
                            break;
                        }
                    }
                } else if (binding != null && binding.isConstructor) {
                    ok = resolveConstructor(op, loader) != null;
                } else {
                    ok = resolveOp(op, loader) != null;
                }
            } catch (Throwable t) {
                ok = false;
            }
            ops.put(op, ok);
            if (!ok) missing.add("op:" + op);
        }
        SymbolProbe probe = new SymbolProbe(ops, classes, missing);
        PROBE_CACHE.put(key, probe);
        return probe;
    }

    public static String capabilitiesJson(ControllerHost host) {
        HostGate.Status status = HostGate.inspect(host);
        HostProfile profile = status.profile;
        ClassLoader loader = host == null ? null : host.getClass().getClassLoader();
        SymbolProbe probe = profile == null ? null : probe(profile, loader);

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"available\":").append(status.available);
        sb.append(",\"verified\":").append(status.verified);
        sb.append(",\"strict\":").append(status.strict);
        sb.append(",\"profileId\":").append(Json.quote(status.profileId));
        sb.append(",\"hostProduct\":").append(Json.quote(status.hostProduct));
        sb.append(",\"hostVersion\":").append(Json.quote(status.hostVersion));
        sb.append(",\"apiVersion\":").append(status.apiVersion);
        sb.append(",\"reason\":").append(status.reason == null ? "null" : Json.quote(status.reason));
        sb.append(",\"ops\":{");
        if (probe != null) {
            int i = 0;
            for (Map.Entry<String, Boolean> e : probe.ops.entrySet()) {
                if (i++ > 0) sb.append(',');
                sb.append(Json.quote(e.getKey())).append(':').append(e.getValue());
            }
        }
        sb.append('}');
        sb.append(",\"classes\":{");
        if (probe != null) {
            int i = 0;
            for (Map.Entry<String, Boolean> e : probe.classes.entrySet()) {
                if (i++ > 0) sb.append(',');
                sb.append(Json.quote(e.getKey())).append(':').append(e.getValue());
            }
        }
        sb.append('}');
        sb.append(",\"missingSymbols\":").append(
                stringArray(probe == null ? List.of("profile:missing") : probe.missing));
        sb.append(",\"profiles\":[");
        List<HostProfile> all = ProfileRegistry.profiles();
        for (int i = 0; i < all.size(); i++) {
            HostProfile p = all.get(i);
            if (i > 0) sb.append(',');
            sb.append('{');
            sb.append("\"id\":").append(Json.quote(p.id()));
            sb.append(",\"apiVersionMin\":").append(p.apiVersionMin());
            sb.append(",\"apiVersionMax\":").append(p.apiVersionMax());
            sb.append(",\"hostVersions\":").append(stringArray(p.hostVersions()));
            sb.append(",\"classCount\":").append(p.classes().size());
            sb.append(",\"opCount\":").append(p.methodOps().size());
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Symbol resolution
    // ------------------------------------------------------------------

    public static Class<?> classFor(String key, ClassLoader loader) {
        return classFor(key, loader, false);
    }

    public static Class<?> classFor(String key, ClassLoader loader, boolean initialize) {
        HostProfile profile = activeProfile();
        String profileId = profile == null ? "<none>" : profile.id();
        String cacheKey = "cls|" + profileId + "|" + key + "|" + loaderId(loader) + "|" + initialize;
        Class<?> cached = CLASS_CACHE.get(cacheKey);
        if (cached != null) return cached;

        List<String> names = new ArrayList<>();
        HostProfile.ClassBinding binding = profile == null ? null : profile.classBinding(key);
        if (binding != null) {
            names.addAll(binding.names);
        } else {
            names.add(key);
        }

        List<ClassLoader> loaders = new ArrayList<>();
        if (loader != null) loaders.add(loader);
        ClassLoader own = ReflectionRuntime.class.getClassLoader();
        if (own != null && !loaders.contains(own)) loaders.add(own);
        ClassLoader system = ClassLoader.getSystemClassLoader();
        if (system != null && !loaders.contains(system)) loaders.add(system);

        Throwable last = null;
        for (String name : names) {
            for (ClassLoader cl : loaders) {
                try {
                    Class<?> c = Class.forName(name, initialize, cl);
                    CLASS_CACHE.put(cacheKey, c);
                    return c;
                } catch (ClassNotFoundException | LinkageError e) {
                    last = e;
                }
            }
        }
        throw new ReflectionUnavailable("missing class " + key + " candidates=" + names
                + " (profile " + profileId + ")", last);
    }

    public static Class<?> classForOptional(String key, ClassLoader loader) {
        try {
            return classFor(key, loader, false);
        } catch (ReflectionUnavailable e) {
            return null;
        }
    }

    public static boolean hasOp(String op) {
        HostProfile profile = activeProfile();
        return profile != null && profile.methodBinding(op) != null;
    }

    public static Method resolveOp(String op, ClassLoader loader) {
        HostProfile profile = activeProfile();
        if (profile == null) {
            throw new ReflectionUnavailable("no reflection profile loaded");
        }
        String profileId = profile.id();
        String cacheKey = "op|" + profileId + "|" + op + "|" + loaderId(loader);
        Method cached = OP_CACHE.get(cacheKey);
        if (cached != null) return cached;

        HostProfile.MethodBinding binding = profile.methodBinding(op);
        if (binding == null) {
            throw new ReflectionUnavailable("no reflection binding for operation '" + op
                    + "' in profile " + profileId);
        }
        ClassLoader cl = loader != null ? loader : ReflectionRuntime.class.getClassLoader();
        Class<?> owner = classFor(binding.classKey, cl, false);

        Method method;
        if (!binding.desc.isEmpty()) {
            method = Symbols.findMethodByDescriptor(owner, binding.names, binding.desc);
            if (method == null) {
                // Rename-resilient: the descriptor is stable across obfuscation reshuffles.
                method = Symbols.findMethodByDescriptor(owner, binding.desc);
            }
        } else {
            method = Symbols.findUniqueMethodByName(owner, binding.names);
        }
        if (method == null) {
            throw new ReflectionUnavailable("missing method " + op + " (" + binding.classKey
                    + "." + binding.names + " " + binding.desc + ") in profile " + profileId);
        }
        method.setAccessible(true);
        OP_CACHE.put(cacheKey, method);
        return method;
    }

    public static Constructor<?> resolveConstructor(String op, ClassLoader loader) {
        HostProfile profile = activeProfile();
        if (profile == null) {
            throw new ReflectionUnavailable("no reflection profile loaded");
        }
        String cacheKey = "ctor|" + profile.id() + "|" + op + "|" + loaderId(loader);
        Constructor<?> cached = CTOR_CACHE.get(cacheKey);
        if (cached != null) return cached;

        HostProfile.MethodBinding binding = profile.methodBinding(op);
        if (binding == null) {
            throw new ReflectionUnavailable("no reflection binding for constructor '" + op
                    + "' in profile " + profile.id());
        }
        ClassLoader cl = loader != null ? loader : ReflectionRuntime.class.getClassLoader();
        Class<?> owner = classFor(binding.classKey, cl, false);
        Constructor<?> ctor = Symbols.findConstructorByDescriptor(owner, binding.desc);
        if (ctor == null) {
            throw new ReflectionUnavailable("missing constructor " + op + " ("
                    + binding.classKey + " " + binding.desc + ") in profile " + profile.id());
        }
        ctor.setAccessible(true);
        CTOR_CACHE.put(cacheKey, ctor);
        return ctor;
    }

    /** Applies the active profile's token rename map for a runtime target class. */
    public static String aliasToken(Class<?> targetClass, String token) {
        List<HostProfile.AliasBinding> bindings = aliasBindings(targetClass, token);
        return bindings.isEmpty() ? null : bindings.get(0).name;
    }

    /**
     * Resolves legacy token -> target-host symbol bindings for a runtime target.
     * Scope selection is by the most specific profile class in the target's
     * superclass chain, so per-class token collisions stay separate.
     */
    public static List<HostProfile.AliasBinding> aliasBindings(Class<?> targetClass, String token) {
        HostProfile profile = activeProfile();
        if (profile == null || targetClass == null) return List.of();
        String cacheKey = "aliasb|" + profile.id() + "|" + System.identityHashCode(profile)
                + "|" + targetClass.getName() + "|" + token;
        List<HostProfile.AliasBinding> cached = ALIAS_BINDINGS_CACHE.get(cacheKey);
        if (cached != null) return cached;

        List<String> scopes = profile.aliasScopesFor(token);
        ClassLoader loader = targetClass.getClassLoader();
        String bestScope = null;
        int bestDistance = Integer.MAX_VALUE;
        int depth = 0;
        for (Class<?> c = targetClass; c != null; c = c.getSuperclass(), depth++) {
            for (String scope : scopes) {
                if ("*".equals(scope)) continue;
                Class<?> scoped = classForOptional(scope, loader);
                if (scoped != null && scoped == c && depth < bestDistance) {
                    bestScope = scope;
                    bestDistance = depth;
                }
            }
        }
        if (bestScope == null) {
            // Fallback for interface-typed scopes: assignable but not in the superclass chain.
            for (String scope : scopes) {
                if ("*".equals(scope)) continue;
                Class<?> scoped = classForOptional(scope, loader);
                if (scoped != null && scoped.isAssignableFrom(targetClass)) {
                    bestScope = scope;
                    break;
                }
            }
        }
        List<HostProfile.AliasBinding> result = bestScope == null
                ? profile.aliasBindings("*", token)
                : profile.aliasBindings(bestScope, token);
        if (result == null) result = List.of();
        ALIAS_BINDINGS_CACHE.put(cacheKey, result);
        return result;
    }

    private static Method resolveStep(HostProfile.MethodBinding step, ClassLoader loader) {
        ClassLoader cl = loader != null ? loader : ReflectionRuntime.class.getClassLoader();
        Class<?> owner = classFor(step.classKey, cl, false);
        Method m = Symbols.findMethodByDescriptor(owner, step.names, step.desc);
        if (m == null && step.desc.isEmpty()) m = Symbols.findUniqueMethodByName(owner, step.names);
        if (m != null) m.setAccessible(true);
        return m;
    }

    /**
     * Invokes a logical operation, including multi-step chains used when a host
     * version changed the object graph (for example clip -> cue timeline).
     */
    public static Object invokeOp(String op, Object target, ClassLoader loader) throws Exception {
        HostProfile profile = activeProfile();
        if (profile == null) throw new ReflectionUnavailable("no reflection profile loaded");
        HostProfile.MethodBinding binding = profile.methodBinding(op);
        if (binding == null) throw new ReflectionUnavailable("no reflection binding for operation '" + op + "'");
        ClassLoader cl = loader != null ? loader : ReflectionRuntime.class.getClassLoader();
        if (binding.isChain()) {
            Object current = target;
            for (HostProfile.MethodBinding step : binding.steps) {
                if (current == null) return null;
                Method m = Symbols.findMethodByDescriptor(current.getClass(), step.names, step.desc);
                if (m == null && step.desc.isEmpty()) m = Symbols.findMethod(current.getClass(), step.names.get(0));
                if (m == null) m = resolveStep(step, cl);
                if (m == null) {
                    throw new ReflectionUnavailable("missing chain step " + op + " (" + step.classKey
                            + "." + step.names + " " + step.desc + ")");
                }
                m.setAccessible(true);
                boolean isStatic = java.lang.reflect.Modifier.isStatic(m.getModifiers());
                current = m.invoke(isStatic ? null : current);
            }
            return current;
        }
        Method m = resolveOp(op, cl);
        return m.invoke(binding.isStatic ? null : target);
    }

    private static int loaderId(ClassLoader loader) {
        return loader == null ? 0 : System.identityHashCode(loader);
    }

    private static String stringArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(values.get(i)));
        }
        return sb.append(']').toString();
    }
}
