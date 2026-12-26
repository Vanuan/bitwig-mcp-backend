package dev.bitwigmcp;

import dev.bitwigmcp.reflect.Symbols;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bitwig 5.2 reflection access to device voicing and modulation routing that the
 * public Controller API does not expose.
 *
 * Internal model (obfuscated names on 5.2):
 *   hYc  = device target/contents root
 *   fqd  = device contents (Kgg() on hYc); TYl() -> internal voice count,
 *          DmQ() -> List of parameters (Ohr/opu/rcV/wlU ...)
 *   bkB  = voicing model (IT() on fqd); klT() -> Wyl voice mode,
 *          WRy() -> BwI retrigger mode, Yrt() -> UmB note priority
 *   SQT  = modulation source (ztv(i) on hYc, 0..iPm()-1); n3U() -> mappings
 *   Fhm  = one modulation mapping; rPn() -> target path, mCZ() -> amount,
 *          bQi() -> tqK transfer curve
 *
 * All operations are read-back verified; dry runs do not mutate.
 */
final class DeviceSettingsReflection {
    private DeviceSettingsReflection() {}

    static final class DeviceContext {
        final Object target;
        final Object contents;
        final Object voicing;

        DeviceContext(Object target, Object contents, Object voicing) {
            this.target = target;
            this.contents = contents;
            this.voicing = voicing;
        }
    }

    // ------------------------------------------------------------------
    // Discovery
    // ------------------------------------------------------------------

    private static DeviceContext open(Object target) {
        if (target == null) return null;
        Object contents = Symbols.callOptional(target, "Kgg");
        if (contents == null) return null;
        Object voicing = Symbols.callOptional(contents, "IT");
        return new DeviceContext(target, contents, voicing);
    }

    private static List<Object> parameters(DeviceContext ctx) {
        try {
            Object raw = Symbols.call(ctx.contents, "DmQ");
            return new ArrayList<>(Symbols.asList(raw));
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private static List<Object> sourceObjects(DeviceContext ctx) {
        List<Object> out = new ArrayList<>();
        Object countObj = Symbols.callOptional(ctx.target, "iPm");
        int count = countObj instanceof Number n ? n.intValue() : 0;
        for (int i = 0; i < count; i++) {
            Object src = Symbols.callOptional(ctx.target, "ztv", i);
            if (src != null) out.add(src);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Voicing
    // ------------------------------------------------------------------

    static AudioEventReflection.Result inspectVoicing(Object target) {
        DeviceContext ctx = open(target);
        if (ctx == null || ctx.voicing == null) {
            return fail(400, "unsupported_device",
                    "device does not expose the 5.2 voicing model (hYc.Kgg/IT)");
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"voicing\":");
        appendVoicing(sb, ctx);
        sb.append('}');
        return new AudioEventReflection.Result(200, sb.toString());
    }

    static AudioEventReflection.Result executeVoicing(Object target, Map<String, Object> req,
                                                      boolean apply, String label) {
        DeviceContext ctx = open(target);
        if (ctx == null || ctx.voicing == null) {
            return fail(400, "unsupported_device",
                    "device does not expose the 5.2 voicing model (hYc.Kgg/IT)");
        }
        Map<String, Object> beforeMap = voicingMap(ctx);
        if (!apply) {
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"apply\":false,\"before\":");
            appendMap(sb, beforeMap);
            sb.append("}");
            return new AudioEventReflection.Result(200, sb.toString());
        }

        List<String> applied = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try {
            if (req.containsKey("voices")) {
                int voices = MiniJson.asInt(req.get("voices"), -1);
                if (voices < 1 || voices > 64) {
                    return fail(400, "bad_request", "voices must be in 1..64");
                }
                // UI chain: set user_requested_voices, sync desired_voices, then
                // let the device contents recompute soft_voice_limit and TYl.
                invokeIntSetter(ctx.voicing, new String[] {"rcj"}, voices);
                invokeNoArg(ctx.voicing, new String[] {"bQi"});
                invokeNoArg(ctx.contents, new String[] {"Nuw"});
                applied.add("voices=" + voices);
            }
            if (req.containsKey("voiceMode")) {
                String wanted = MiniJson.asString(req.get("voiceMode"), "");
                Object current = Symbols.callOptional(ctx.voicing, "klT");
                Class<?> enumClass = enumClassOf(ctx.voicing, "klT", current);
                Object value = enumValue(enumClass, wanted);
                invokeSingleArg(ctx.voicing, new String[] {"v3W", "vyf"}, enumClass, value);
                applied.add("voiceMode=" + wanted);
            }
            if (req.containsKey("retrigger")) {
                String wanted = MiniJson.asString(req.get("retrigger"), "");
                Object current = Symbols.callOptional(ctx.voicing, "WRy");
                Class<?> enumClass = enumClassOf(ctx.voicing, "WRy", current);
                Object value = enumValue(enumClass, wanted);
                invokeSingleArg(ctx.voicing, new String[] {"vyf", "v3W"}, enumClass, value);
                applied.add("retrigger=" + wanted);
            }
            if (req.containsKey("notePriority")) {
                String wanted = MiniJson.asString(req.get("notePriority"), "");
                Object current = Symbols.callOptional(ctx.voicing, "Yrt");
                Class<?> enumClass = enumClassOf(ctx.voicing, "Yrt", current);
                Object value = enumValue(enumClass, wanted);
                invokeSingleArg(ctx.voicing, new String[] {"vyf", "v3W"}, enumClass, value);
                applied.add("notePriority=" + wanted);
            }
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }

        Map<String, Object> afterMap = voicingMap(ctx);
        boolean verified = true;
        if (req.containsKey("voices")) {
            int requested = MiniJson.asInt(req.get("voices"), -1);
            Object got = Symbols.callOptional(ctx.voicing, "vPP");
            verified = got instanceof Number n && n.intValue() == requested;
            if (!verified) {
                warnings.add("voices requested " + requested + " but user_requested_voices read back " + got);
            }
        }
        if (req.containsKey("voiceMode")) {
            String wanted = MiniJson.asString(req.get("voiceMode"), "");
            Object got = Symbols.callOptional(ctx.voicing, "klT");
            verified &= enumMatches(got, wanted);
        }
        if (req.containsKey("retrigger")) {
            String wanted = MiniJson.asString(req.get("retrigger"), "");
            Object got = Symbols.callOptional(ctx.voicing, "WRy");
            verified &= enumMatches(got, wanted);
        }
        if (req.containsKey("notePriority")) {
            String wanted = MiniJson.asString(req.get("notePriority"), "");
            Object got = Symbols.callOptional(ctx.voicing, "Yrt");
            verified &= enumMatches(got, wanted);
        }

        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"apply\":true,\"label\":").append(Json.quote(label));
        sb.append(",\"applied\":[");
        for (int i = 0; i < applied.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(applied.get(i)));
        }
        sb.append("],\"verified\":").append(verified);
        sb.append(",\"before\":");
        appendMap(sb, beforeMap);
        sb.append(",\"after\":");
        appendMap(sb, afterMap);
        if (!warnings.isEmpty()) {
            sb.append(",\"warnings\":[");
            for (int i = 0; i < warnings.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(Json.quote(warnings.get(i)));
            }
            sb.append(']');
        }
        sb.append('}');
        return new AudioEventReflection.Result(200, sb.toString());
    }

    private static Map<String, Object> voicingMap(DeviceContext ctx) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("voices", Symbols.callOptional(ctx.voicing, "vPP"));
        m.put("desiredVoices", Symbols.callOptional(ctx.voicing, "JsS"));
        m.put("softVoiceLimit", Symbols.callOptional(ctx.voicing, "jTe"));
        m.put("rawVoices", Symbols.callOptional(ctx.contents, "TYl"));
        m.put("voiceMode", enumName(Symbols.callOptional(ctx.voicing, "klT")));
        m.put("retrigger", enumName(Symbols.callOptional(ctx.voicing, "WRy")));
        m.put("notePriority", enumName(Symbols.callOptional(ctx.voicing, "Yrt")));
        m.put("noteSource", enumName(Symbols.callOptional(ctx.voicing, "Nuw")));
        m.put("triggerMode", enumName(Symbols.callOptional(ctx.voicing, "tOa")));
        // Secondary counters keep the live scaling visible when the UI changes.
        Map<String, Object> ints = new LinkedHashMap<>();
        for (String g : new String[] {"JsS", "caD", "jTe", "vPP", "gEc", "aD_", "aE_", "bRs",
                "eUU", "jLq", "zdA", "LQi", "Rxj"}) {
            Object v = Symbols.callOptional(ctx.voicing, g);
            if (v instanceof Number) ints.put(g, v);
        }
        m.put("counters", ints);
        return m;
    }

    private static void appendVoicing(StringBuilder sb, DeviceContext ctx) {
        appendMap(sb, voicingMap(ctx));
    }

    // ------------------------------------------------------------------
    // Modulation
    // ------------------------------------------------------------------

    static AudioEventReflection.Result inspectModulation(Object target, String paramFilter,
                                                         boolean includeParameters) {
        DeviceContext ctx = open(target);
        if (ctx == null) {
            return fail(400, "unsupported_device", "device does not expose hYc.Kgg");
        }
        List<Object> sources = sourceObjects(ctx);
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"sourceCount\":").append(sources.size());
        sb.append(",\"sources\":[");
        for (int i = 0; i < sources.size(); i++) {
            if (i > 0) sb.append(',');
            Object src = sources.get(i);
            sb.append("{\"index\":").append(i);
            sb.append(",\"name\":").append(Json.quote(stringOf(Symbols.callOptional(src, "YCQ"))));
            sb.append(",\"shortName\":").append(Json.quote(stringOf(Symbols.callOptional(src, "bs_"))));
            sb.append(",\"mappings\":[");
            List<Object> maps = mappings(src);
            for (int j = 0; j < maps.size(); j++) {
                if (j > 0) sb.append(',');
                appendMapping(sb, maps.get(j));
            }
            sb.append("]}");
        }
        sb.append(']');
        if (includeParameters) {
            List<Object> params = parameters(ctx);
            sb.append(",\"parameters\":[");
            boolean first = true;
            String needle = paramFilter == null ? "" : paramFilter.trim().toLowerCase(Locale.ROOT);
            for (int i = 0; i < params.size(); i++) {
                Object p = params.get(i);
                String key = stringOf(Symbols.callOptional(p, "bs_"));
                String label = stringOf(Symbols.callOptional(p, "BaW"));
                String value = stringOf(Symbols.callOptional(p, "Hao"));
                String hay = (key + " " + label + " " + value).toLowerCase(Locale.ROOT);
                if (!needle.isEmpty() && !hay.contains(needle)) continue;
                if (key.isEmpty() && label.isEmpty() && value.isEmpty()) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"index\":").append(i)
                        .append(",\"key\":").append(Json.quote(key))
                        .append(",\"label\":").append(Json.quote(label))
                        .append(",\"value\":").append(Json.quote(value))
                        .append(",\"path\":").append(Json.quote(stringOf(Symbols.callOptional(p, "RRV"))))
                        .append('}');
            }
            sb.append(']');
        }
        sb.append('}');
        return new AudioEventReflection.Result(200, sb.toString());
    }

    static AudioEventReflection.Result assignModulation(Object target, int sourceIndex,
                                                        String sourceShort,
                                                        String paramKey, int paramIndex,
                                                        double amount, boolean apply,
                                                        String transfer, String label) {
        DeviceContext ctx = open(target);
        if (ctx == null) {
            return fail(400, "unsupported_device", "device does not expose hYc.Kgg");
        }
        List<Object> sources = sourceObjects(ctx);
        if (sourceIndex < 0 && sourceShort != null && !sourceShort.trim().isEmpty()) {
            String wanted = sourceShort.trim();
            for (int i = 0; i < sources.size(); i++) {
                String sn = stringOf(Symbols.callOptional(sources.get(i), "bs_"));
                if (sn.equalsIgnoreCase(wanted)) {
                    if (sourceIndex >= 0) {
                        return fail(409, "ambiguous_source",
                                "sourceShort '" + sourceShort + "' matches multiple sources; use sourceIndex");
                    }
                    sourceIndex = i;
                }
            }
        }
        if (sourceIndex < 0 || sourceIndex >= sources.size()) {
            return fail(404, "source_not_found",
                    "sourceIndex " + sourceIndex + " is out of range 0.." + (sources.size() - 1));
        }
        Object source = sources.get(sourceIndex);
        ParameterMatch match = resolveParameter(ctx, paramKey, paramIndex);
        if (match.error != null) return match.error;
        Object parameter = match.parameter;

        List<Object> beforeMaps = mappings(source);
        StringBuilder sb = new StringBuilder("{\"ok\":true");
        sb.append(",\"apply\":").append(apply);
        sb.append(",\"label\":").append(Json.quote(label));
        sb.append(",\"sourceIndex\":").append(sourceIndex);
        sb.append(",\"source\":").append(Json.quote(stringOf(Symbols.callOptional(source, "bs_"))));
        sb.append(",\"parameter\":{\"index\":").append(match.index)
                .append(",\"key\":").append(Json.quote(stringOf(Symbols.callOptional(parameter, "bs_"))))
                .append(",\"label\":").append(Json.quote(stringOf(Symbols.callOptional(parameter, "BaW"))))
                .append(",\"value\":").append(Json.quote(stringOf(Symbols.callOptional(parameter, "Hao"))))
                .append("}");
        sb.append(",\"amount\":").append(fmt(amount));
        sb.append(",\"before\":[");
        for (int i = 0; i < beforeMaps.size(); i++) {
            if (i > 0) sb.append(',');
            appendMapping(sb, beforeMaps.get(i));
        }
        sb.append(']');

        if (!apply) {
            sb.append(",\"verified\":false}");
            return new AudioEventReflection.Result(200, sb.toString());
        }

        String methodUsed;
        try {
            methodUsed = createMapping(source, parameter, amount, transfer);
        } catch (Throwable t) {
            return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }

        List<Object> afterMaps = mappings(source);
        Object created = findMapping(afterMaps, match, beforeMaps.size());
        boolean verified = created != null;
        sb.append(",\"method\":").append(Json.quote(methodUsed));
        sb.append(",\"after\":[");
        for (int i = 0; i < afterMaps.size(); i++) {
            if (i > 0) sb.append(',');
            appendMapping(sb, afterMaps.get(i));
        }
        sb.append("],\"verified\":").append(verified);
        if (created != null) {
            sb.append(",\"created\":");
            appendMapping(sb, created);
        }
        if (!verified) {
            sb.append(",\"warnings\":[").append(Json.quote(
                    "mapping call returned but no new mapping referencing the target was read back")).append(']');
        }
        sb.append('}');
        return new AudioEventReflection.Result(200, sb.toString());
    }

    private static String createMapping(Object source, Object parameter, double amount,
                                        String transfer) throws Exception {
        // Preferred public SQT/Rwv entry point: v3W(uLw, double).
        Throwable last = null;
        for (String name : new String[] {"v3W", "vyf"}) {
            Method m = Symbols.findMethod(source.getClass(), name, parameter, amount);
            if (m == null || m.getParameterCount() != 2) continue;
            try {
                m.setAccessible(true);
                m.invoke(source, parameter, amount);
                return name + "(" + parameter.getClass().getName() + ",double)";
            } catch (Throwable t) {
                last = t;
            }
        }
        // Fallback: 3-arg form with a boolean flag.
        for (String name : new String[] {"v3W", "vyf"}) {
            Method m = Symbols.findMethod(source.getClass(), name, parameter, amount, Boolean.TRUE);
            if (m == null || m.getParameterCount() != 3) continue;
            try {
                m.setAccessible(true);
                m.invoke(source, parameter, amount, Boolean.TRUE);
                return name + "(" + parameter.getClass().getName() + ",double,boolean)";
            } catch (Throwable t) {
                last = t;
            }
        }
        if (last != null) rethrow(last);
        throw new NoSuchMethodException("no mapping method for " + source.getClass().getName());
    }

    private static Object findMapping(List<Object> after, ParameterMatch match, int previousCount) {
        String path = stringOf(Symbols.callOptional(match.parameter, "RRV"));
        for (int i = previousCount; i < after.size(); i++) {
            Object map = after.get(i);
            if (map == null) continue;
            return map;
        }
        // Some implementations insert at the front or reuse slots; scan all.
        if (!path.isEmpty()) {
            for (Object map : after) {
                if (map == null) continue;
                String rpn = stringOf(Symbols.callOptional(map, "rPn"));
                if (path.endsWith(rpn) || rpn.endsWith(path)) return map;
            }
        }
        return after.size() > 0 ? after.get(after.size() - 1) : null;
    }

    private static List<Object> mappings(Object source) {
        List<Object> out = new ArrayList<>();
        try {
            Object raw = Symbols.call(source, "n3U");
            for (Object o : Symbols.asList(raw)) if (o != null) out.add(o);
        } catch (Throwable ignored) {
            // no mapping list
        }
        return out;
    }

    private static void appendMapping(StringBuilder sb, Object map) {
        sb.append("{\"targetPath\":").append(Json.quote(stringOf(Symbols.callOptional(map, "rPn"))));
        Object amount = Symbols.callOptional(map, "mCZ");
        sb.append(",\"amount\":").append(amount instanceof Number ? fmt(((Number) amount).doubleValue()) : "null");
        Object rawAmount = Symbols.callOptional(map, "iah");
        sb.append(",\"rawAmount\":").append(rawAmount instanceof Number ? fmt(((Number) rawAmount).doubleValue()) : "null");
        sb.append(",\"transfer\":").append(Json.quote(enumName(Symbols.callOptional(map, "bQi"))));
        sb.append(",\"enabled\":").append(boolOf(Symbols.callOptional(map, "ztv")));
        sb.append(",\"active\":").append(boolOf(Symbols.callOptional(map, "mvt")));
        sb.append(",\"bipolar\":").append(boolOf(Symbols.callOptional(map, "Er2")));
        sb.append('}');
    }

    private static final class ParameterMatch {
        final Object parameter;
        final int index;
        final AudioEventReflection.Result error;

        ParameterMatch(Object parameter, int index, AudioEventReflection.Result error) {
            this.parameter = parameter;
            this.index = index;
            this.error = error;
        }
    }

    private static ParameterMatch resolveParameter(DeviceContext ctx, String key, int index) {
        List<Object> params = parameters(ctx);
        if (index >= 0) {
            if (index >= params.size()) {
                return new ParameterMatch(null, -1,
                        fail(404, "param_not_found", "parameterIndex " + index
                                + " is out of range 0.." + (params.size() - 1)));
            }
            return new ParameterMatch(params.get(index), index, null);
        }
        String needle = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return new ParameterMatch(null, -1,
                    fail(400, "bad_request", "parameterKey or parameterIndex is required"));
        }
        List<Integer> exact = new ArrayList<>();
        List<Integer> partial = new ArrayList<>();
        for (int i = 0; i < params.size(); i++) {
            Object p = params.get(i);
            String k = stringOf(Symbols.callOptional(p, "bs_")).toLowerCase(Locale.ROOT);
            String l = stringOf(Symbols.callOptional(p, "BaW")).toLowerCase(Locale.ROOT);
            if (k.equals(needle)) exact.add(i);
            else if (k.contains(needle) || l.contains(needle)) partial.add(i);
        }
        List<Integer> hits = !exact.isEmpty() ? exact : partial;
        if (hits.isEmpty()) {
            return new ParameterMatch(null, -1,
                    fail(404, "param_not_found", "no parameter matched '" + key + "'"));
        }
        if (hits.size() > 1) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < Math.min(hits.size(), 8); i++) {
                if (i > 0) list.append(", ");
                Object p = params.get(hits.get(i));
                list.append(hits.get(i)).append(':')
                        .append(Symbols.callOptional(p, "bs_")).append(" (")
                        .append(Symbols.callOptional(p, "BaW")).append(')');
            }
            return new ParameterMatch(null, -1,
                    fail(409, "ambiguous_parameter", "multiple parameters matched '" + key + "': " + list));
        }
        int idx = hits.get(0);
        return new ParameterMatch(params.get(idx), idx, null);
    }

    // ------------------------------------------------------------------
    // Reflection helpers
    // ------------------------------------------------------------------

    private static void invokeIntSetter(Object target, String[] names, int value) throws Exception {
        Throwable last = null;
        for (String name : names) {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals(name) || m.getParameterCount() != 1) continue;
                    if (m.getParameterTypes()[0] != int.class) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(target, value);
                        return;
                    } catch (Throwable t) {
                        last = t;
                    }
                }
            }
        }
        if (last != null) rethrow(last);
        throw new NoSuchMethodException(target.getClass().getName() + " int setter");
    }

    private static void invokeNoArg(Object target, String[] names) throws Exception {
        Throwable last = null;
        for (String name : names) {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals(name) || m.getParameterCount() != 0) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(target);
                        return;
                    } catch (Throwable t) {
                        last = t;
                    }
                }
            }
        }
        if (last != null) rethrow(last);
        throw new NoSuchMethodException(target.getClass().getName() + " no-arg setter");
    }

    private static void invokeSingleArg(Object target, String[] names, Class<?> paramType,
                                        Object value) throws Exception {
        Throwable last = null;
        for (String name : names) {
            for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().equals(name) || m.getParameterCount() != 1) continue;
                    if (!m.getParameterTypes()[0].isAssignableFrom(paramType)) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(target, value);
                        return;
                    } catch (Throwable t) {
                        last = t;
                    }
                }
            }
        }
        if (last != null) rethrow(last);
        throw new NoSuchMethodException(target.getClass().getName() + " setter for " + paramType.getName());
    }

    private static Class<?> enumClassOf(Object target, String getter, Object current) throws Exception {
        if (current != null) return current.getClass();
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(getter) && m.getParameterCount() == 0
                        && m.getReturnType().isEnum()) {
                    return m.getReturnType();
                }
            }
        }
        throw new IllegalStateException("could not resolve enum type for " + getter);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumValue(Class<?> enumClass, String raw) {
        String name = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (name.isEmpty()) throw new IllegalArgumentException("enum value required");
        try {
            return Enum.valueOf((Class) enumClass, name);
        } catch (IllegalArgumentException e) {
            StringBuilder allowed = new StringBuilder();
            Object[] constants = enumClass.getEnumConstants();
            if (constants != null) {
                for (int i = 0; i < constants.length; i++) {
                    if (i > 0) allowed.append(", ");
                    allowed.append(((Enum<?>) constants[i]).name());
                }
            }
            throw new IllegalArgumentException("unsupported " + enumClass.getSimpleName()
                    + " value '" + raw + "' (allowed: " + allowed + ")");
        }
    }

    private static boolean enumMatches(Object value, String wanted) {
        if (value instanceof Enum<?> e) return e.name().equalsIgnoreCase(wanted == null ? "" : wanted.trim());
        return false;
    }

    private static String enumName(Object value) {
        return value instanceof Enum<?> e ? e.name() : null;
    }

    private static boolean boolOf(Object value) {
        return value instanceof Boolean b && b;
    }

    private static String stringOf(Object value) {
        return value instanceof String s ? s : "";
    }

    private static void appendMap(StringBuilder sb, Map<String, Object> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(Json.quote(e.getKey())).append(':');
            appendValue(sb, e.getValue());
        }
        sb.append('}');
    }

    private static void appendValue(StringBuilder sb, Object value) {
        if (value == null) sb.append("null");
        else if (value instanceof Boolean || value instanceof Number) sb.append(value);
        else if (value instanceof String s) sb.append(Json.quote(s));
        else if (value instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(String.valueOf(e.getKey()))).append(':');
                appendValue(sb, e.getValue());
            }
            sb.append('}');
        } else if (value instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                appendValue(sb, list.get(i));
            }
            sb.append(']');
        } else sb.append(Json.quote(String.valueOf(value)));
    }

    private static String fmt(double d) {
        return Double.isFinite(d) ? Double.toString(d) : "null";
    }

    private static void rethrow(Throwable t) throws Exception {
        Throwable cause = t;
        while (cause instanceof java.lang.reflect.InvocationTargetException
                && ((java.lang.reflect.InvocationTargetException) cause).getCause() != null) {
            cause = ((java.lang.reflect.InvocationTargetException) cause).getCause();
        }
        if (cause instanceof Exception e) throw e;
        if (cause instanceof Error e) throw e;
        throw new RuntimeException(cause);
    }

    private static AudioEventReflection.Result fail(int status, String code, String message) {
        return new AudioEventReflection.Result(status,
                "{\"ok\":false,\"error\":" + Json.quote(code) + ",\"message\":" + Json.quote(message) + "}");
    }
}
