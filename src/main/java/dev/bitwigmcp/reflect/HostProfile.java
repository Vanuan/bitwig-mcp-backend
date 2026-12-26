package dev.bitwigmcp.reflect;

import dev.bitwigmcp.MiniJson;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable, data-driven description of the internal Bitwig symbols for one host
 * version family. Matching is by host product + version string (and API range);
 * verification is structural: every declared class and operation must resolve in
 * the running host. A new Bitwig version is supported by adding a profile
 * resource; no Java class names or obfuscated method tokens need to change.
 */
public final class HostProfile {
    /** A logical class key (for example {@code "Eke"}) mapped to candidate class names. */
    public static final class ClassBinding {
        public final String key;
        public final List<String> names;

        ClassBinding(String key, List<String> names) {
            this.key = key;
            this.names = Collections.unmodifiableList(new ArrayList<>(names));
        }
    }

    /** A single resolved symbol: member name and JVM descriptor. */
    public static final class AliasBinding {
        public final String name;
        public final String desc;

        AliasBinding(String name, String desc) {
            this.name = name;
            this.desc = desc == null ? "" : desc;
        }
    }

    /** A logical operation mapped to a class key, method name(s) and JVM descriptor. */
    public static final class MethodBinding {
        public final String op;
        public final String classKey;
        public final List<String> names;
        public final String desc;
        public final boolean isStatic;
        public final boolean isConstructor;
        /** For structural changes across versions: invoke step calls in order on the previous result. */
        public final List<MethodBinding> steps;

        MethodBinding(String op, String classKey, List<String> names, String desc,
                      boolean isStatic, boolean isConstructor) {
            this(op, classKey, names, desc, isStatic, isConstructor, List.of());
        }

        MethodBinding(String op, String classKey, List<String> names, String desc,
                      boolean isStatic, boolean isConstructor, List<MethodBinding> steps) {
            this.op = op;
            this.classKey = classKey;
            this.names = Collections.unmodifiableList(new ArrayList<>(names));
            this.desc = desc == null ? "" : desc;
            this.isStatic = isStatic;
            this.isConstructor = isConstructor || "<init>".equals(names.isEmpty() ? "" : names.get(0));
            this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
        }

        public boolean isChain() {
            return !steps.isEmpty();
        }
    }

    private final String id;
    private final List<String> hostProducts;
    private final List<String> hostVersions;
    private final int apiVersionMin;
    private final int apiVersionMax;
    private final Map<String, ClassBinding> classes;
    private final Map<String, MethodBinding> methods;
    private final Map<String, Map<String, List<AliasBinding>>> tokenAliases;

    private HostProfile(String id,
                        List<String> hostProducts,
                        List<String> hostVersions,
                        int apiVersionMin,
                        int apiVersionMax,
                        Map<String, ClassBinding> classes,
                        Map<String, MethodBinding> methods,
                        Map<String, Map<String, List<AliasBinding>>> tokenAliases) {
        this.id = id;
        this.hostProducts = Collections.unmodifiableList(hostProducts);
        this.hostVersions = Collections.unmodifiableList(hostVersions);
        this.apiVersionMin = apiVersionMin;
        this.apiVersionMax = apiVersionMax;
        this.classes = Collections.unmodifiableMap(classes);
        this.methods = Collections.unmodifiableMap(methods);
        this.tokenAliases = Collections.unmodifiableMap(tokenAliases);
    }

    public String id() {
        return id;
    }

    public List<String> hostProducts() {
        return hostProducts;
    }

    public List<String> hostVersions() {
        return hostVersions;
    }

    public int apiVersionMin() {
        return apiVersionMin;
    }

    public int apiVersionMax() {
        return apiVersionMax;
    }

    public ClassBinding classBinding(String key) {
        return classes.get(key);
    }

    public MethodBinding methodBinding(String op) {
        return methods.get(op);
    }

    public List<String> methodOps() {
        return new ArrayList<>(methods.keySet());
    }

    /** Applies the profile's per-class (or global {@code "*"}) token rename map. */
    public String aliasToken(String scopeKey, String token) {
        List<AliasBinding> bindings = aliasBindings(scopeKey, token);
        return bindings.isEmpty() ? null : bindings.get(0).name;
    }

    /**
     * Returns the target-host symbol candidates for a legacy token in a class scope.
     * Bindings carry an optional JVM descriptor so overloads that were renamed to
     * different methods can still be disambiguated by the caller's arguments.
     */
    public List<AliasBinding> aliasBindings(String scopeKey, String token) {
        Map<String, List<AliasBinding>> scoped = tokenAliases.get(scopeKey);
        if (scoped != null) {
            List<AliasBinding> hit = scoped.get(token);
            if (hit != null && !hit.isEmpty()) return hit;
        }
        Map<String, List<AliasBinding>> global = tokenAliases.get("*");
        if (global != null) {
            List<AliasBinding> hit = global.get(token);
            if (hit != null) return hit;
        }
        return List.of();
    }

    /** All token-alias scopes and their bindings (used by verification tooling). */
    public Map<String, Map<String, List<AliasBinding>>> tokenAliases() {
        return tokenAliases;
    }

    /** Scopes that declare at least one binding for {@code token}. */
    public List<String> aliasScopesFor(String token) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, List<AliasBinding>>> e : tokenAliases.entrySet()) {
            List<AliasBinding> hit = e.getValue().get(token);
            if (hit != null && !hit.isEmpty()) out.add(e.getKey());
        }
        return out;
    }

    public Map<String, ClassBinding> classes() {
        return classes;
    }

    /**
     * Applies when the product and API range match and the host version string
     * falls under one of the declared versions ({@code 5.2} covers {@code 5.2.x}).
     */
    public boolean matchesHost(String product, String hostVersion, int apiVersion) {
        if (apiVersion < apiVersionMin || apiVersion > apiVersionMax) return false;
        if (!versionMatches(hostVersion)) return false;
        if (hostProducts.isEmpty()) return true;
        String actual = product == null ? "" : product.trim().toLowerCase(Locale.ROOT);
        for (String p : hostProducts) {
            String expected = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
            if (expected.isEmpty()) continue;
            if (actual.equals(expected)) return true;
            if (actual.contains("bitwig") && expected.equals("bitwig studio")) return true;
        }
        return false;
    }

    public boolean versionMatches(String hostVersion) {
        if (hostVersions.isEmpty()) return true;
        for (String v : hostVersions) {
            if (versionCompatible(v, hostVersion)) return true;
        }
        return false;
    }

    /**
     * True when {@code actual} is the same version family as {@code expected},
     * allowing patch suffixes in either direction (for example {@code 5.2} and
     * {@code 5.2.1}).
     */
    public static boolean versionCompatible(String expected, String actual) {
        String declared = normalizeVersion(expected);
        if (declared.isEmpty()) return true;
        String host = normalizeVersion(actual);
        if (host.isEmpty()) return false;
        return host.equals(declared)
                || host.startsWith(declared + ".")
                || declared.startsWith(host + ".");
    }

    public boolean exactVersionMatch(String hostVersion) {
        String actual = normalizeVersion(hostVersion);
        for (String v : hostVersions) {
            if (actual.equals(normalizeVersion(v))) return true;
        }
        return false;
    }

    private static String normalizeVersion(String v) {
        String s = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("bitwig-")) s = s.substring("bitwig-".length());
        if (s.startsWith("bitwig ")) s = s.substring("bitwig ".length());
        while (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    public String describe() {
        return id + " (api " + apiVersionMin + ".." + apiVersionMax
                + ", versions " + hostVersions + ")";
    }

    // ------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------

    public static HostProfile parse(Object json) {
        Map<String, Object> root = MiniJson.asObject(json);
        String id = MiniJson.asString(root.get("profileId"), "");
        if (id.isBlank()) throw new IllegalArgumentException("profile is missing profileId");

        List<String> products = stringList(root.get("hostProducts"));
        List<String> versions = stringList(root.get("hostVersions"));
        int apiMin = MiniJson.asInt(root.get("apiVersionMin"), 0);
        int apiMax = MiniJson.asInt(root.get("apiVersionMax"), Integer.MAX_VALUE);

        Map<String, ClassBinding> classes = new LinkedHashMap<>();
        Object classNode = root.get("classes");
        if (classNode != null) {
            for (Map.Entry<String, Object> e : MiniJson.asObject(classNode).entrySet()) {
                List<String> names = new ArrayList<>();
                Object v = e.getValue();
                if (v instanceof String s) {
                    names.add(s);
                } else if (v instanceof Map<?, ?> m) {
                    Map<String, Object> cm = MiniJson.asObject(m);
                    List<String> n = stringList(cm.get("names"));
                    if (n.isEmpty()) n = stringList(cm.get("name"));
                    names.addAll(n);
                }
                if (!names.isEmpty()) classes.put(e.getKey(), new ClassBinding(e.getKey(), names));
            }
        }

        Map<String, MethodBinding> methods = new LinkedHashMap<>();
        Object methodNode = root.get("methods");
        if (methodNode != null) {
            for (Map.Entry<String, Object> e : MiniJson.asObject(methodNode).entrySet()) {
                Map<String, Object> mm = MiniJson.asObject(e.getValue());
                List<MethodBinding> steps = new ArrayList<>();
                Object stepsNode = mm.get("steps");
                if (stepsNode != null) {
                    for (Object stepNode : MiniJson.asList(stepsNode)) {
                        Map<String, Object> sm = MiniJson.asObject(stepNode);
                        String stepClass = MiniJson.asString(sm.get("class"), "");
                        List<String> stepNames = stringList(sm.get("names"));
                        if (stepNames.isEmpty()) stepNames = stringList(sm.get("name"));
                        if (stepClass.isBlank() || stepNames.isEmpty()) {
                            throw new IllegalArgumentException("chain step in " + e.getKey() + " needs class and name");
                        }
                        steps.add(new MethodBinding(e.getKey() + "#step", stepClass,
                                stepNames, MiniJson.asString(sm.get("desc"), ""),
                                MiniJson.asBool(sm.get("static"), false),
                                MiniJson.asBool(sm.get("constructor"), false), List.of()));
                    }
                }
                String classKey = MiniJson.asString(mm.get("class"), "");
                List<String> names = stringList(mm.get("names"));
                if (names.isEmpty()) names = stringList(mm.get("name"));
                if (steps.isEmpty()) {
                    if (classKey.isBlank()) {
                        throw new IllegalArgumentException("method op " + e.getKey() + " is missing class");
                    }
                    if (names.isEmpty()) {
                        throw new IllegalArgumentException("method op " + e.getKey() + " is missing name/names");
                    }
                } else {
                    if (classKey.isBlank()) classKey = "chain";
                    if (names.isEmpty()) names = List.of(e.getKey());
                }
                String desc = MiniJson.asString(mm.get("desc"), "");
                boolean isStatic = MiniJson.asBool(mm.get("static"), false);
                boolean isCtor = MiniJson.asBool(mm.get("constructor"), false)
                        || MiniJson.asBool(mm.get("ctor"), false)
                        || "<init>".equals(names.get(0));
                methods.put(e.getKey(), new MethodBinding(
                        e.getKey(), classKey, names, desc, isStatic, isCtor, steps));
            }
        }

        Map<String, Map<String, List<AliasBinding>>> aliases = new LinkedHashMap<>();
        Object aliasNode = root.get("tokenAliases");
        if (aliasNode != null) {
            for (Map.Entry<String, Object> e : MiniJson.asObject(aliasNode).entrySet()) {
                Map<String, List<AliasBinding>> map = new LinkedHashMap<>();
                for (Map.Entry<String, Object> te : MiniJson.asObject(e.getValue()).entrySet()) {
                    map.put(te.getKey(), parseAliasBindings(te.getValue()));
                }
                aliases.put(e.getKey(), map);
            }
        }

        return new HostProfile(id, products, versions, apiMin, apiMax,
                classes, methods, aliases);
    }

    private static List<AliasBinding> parseAliasBindings(Object node) {
        List<AliasBinding> out = new ArrayList<>();
        if (node == null) return out;
        if (node instanceof String s) {
            if (!s.isBlank()) out.add(new AliasBinding(s.trim(), ""));
            return out;
        }
        for (Object o : MiniJson.asList(node)) {
            if (o == null) continue;
            if (o instanceof String s) {
                if (!s.isBlank()) out.add(new AliasBinding(s.trim(), ""));
            } else if (o instanceof Map<?, ?> raw) {
                Map<String, Object> bm = MiniJson.asObject(raw);
                String name = MiniJson.asString(bm.get("name"), "");
                if (name.isBlank()) name = MiniJson.asString(bm.get("token"), "");
                if (!name.isBlank()) {
                    out.add(new AliasBinding(name.trim(), MiniJson.asString(bm.get("desc"), "")));
                }
            }
        }
        return out;
    }

    private static List<String> stringList(Object node) {
        List<String> out = new ArrayList<>();
        if (node == null) return out;
        if (node instanceof String s) {
            if (!s.isBlank()) out.add(s.trim());
            return out;
        }
        for (Object o : MiniJson.asList(node)) {
            if (o != null) out.add(String.valueOf(o).trim());
        }
        return out;
    }
}
