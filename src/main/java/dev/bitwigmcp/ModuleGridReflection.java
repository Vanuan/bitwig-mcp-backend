package dev.bitwigmcp;

import dev.bitwigmcp.reflect.Symbols;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Experimental Bitwig 5.2 reflection access to Poly Grid / Module Grid state.
 *
 * Internal model (obfuscated names on 5.2):
 *   Bc2  = module grid, exposes bj_() -> List&lt;UrB&gt; modules
 *   UrB  = a module, T3() -> owning Bc2, Foq() -> XQ (module contents),
 *          wUu() -> output ports (PUZ), mtt() -> input ports (HMn)
 *   osB  = static connect/disconnect helpers
 */
final class ModuleGridReflection {
    private ModuleGridReflection() {}

    static final class GridRef {
        final Object grid;
        final String path;

        GridRef(Object grid, String path) {
            this.grid = grid;
            this.path = path;
        }
    }

    /** True when the host classloader exposes the 5.2 module-grid classes this adapter reflects into. */
    static boolean isAvailable(ClassLoader loader) {
        if (loader == null) return false;
        return classFor("com.bitwig.flt.document.core.master.device.Bc2", loader) != null
                && classFor("com.bitwig.flt.document.core.master.device.uQ1", loader) != null;
    }

    // ------------------------------------------------------------------
    // Entry points (callers marshal onto the document thread)
    // ------------------------------------------------------------------

    static AudioEventReflection.Result inspect(Object deviceTarget, String moduleFilter) {
        try {
            if (deviceTarget == null) {
                return new AudioEventReflection.Result(500,
                        "{\"ok\":false,\"error\":\"device_target_null\"}");
            }
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            List<GridRef> grids = findGrids(deviceTarget, loader);
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true");
            sb.append(",\"build\":\"grid-probe-11\"");
            sb.append(",\"targetClass\":").append(Json.quote(deviceTarget.getClass().getName()));
            sb.append(",\"xsqProbe\":");
            try {
                Object x = Symbols.callOptional(deviceTarget, "xsq");
                sb.append(x == null ? "null" : Json.quote(x.getClass().getName()));
            } catch (Throwable t) {
                sb.append(Json.quote("ERR:" + t));
            }
            sb.append(",\"grids\":[");
            boolean firstGrid = true;
            for (GridRef ref : grids) {
                if (!firstGrid) sb.append(',');
                firstGrid = false;
                appendGrid(sb, ref, loader, moduleFilter);
            }
            sb.append(']');
            sb.append(",\"deviceSettings\":").append(deviceSettingsJson(deviceTarget));
            sb.append(",\"targetFields\":").append(fieldsJson(deviceTarget, 0, 3));
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return new AudioEventReflection.Result(500,
                    "{\"ok\":false,\"error\":" + Json.quote(t.getClass().getSimpleName() + ": " + t.getMessage()) + "}");
        }
    }

    private static Object deviceSettings(Object deviceTarget) {
        if (deviceTarget == null) return null;
        Object d = Symbols.callOptional(deviceTarget, "Kgg");
        if (d != null && "fqd".equals(d.getClass().getSimpleName())) return d;
        return null;
    }

    private static String deviceSettingsJson(Object deviceTarget) {
        try {
            Object d = deviceSettings(deviceTarget);
            if (d == null) return "null";
            Object voices = Symbols.callOptional(d, "TYl");
            Object mono = Symbols.callOptional(d, "PWt");
            Object perVoice = Symbols.callOptional(d, "gYH");
            Object poly = Symbols.callOptional(d, "aO_");
            StringBuilder sb = new StringBuilder("{\"class\":").append(Json.quote(d.getClass().getName()));
            sb.append(",\"voices\":").append(voices instanceof Number ? voices : "null");
            sb.append(",\"trueMono\":").append(mono instanceof Boolean ? mono : "null");
            sb.append(",\"perVoice\":").append(perVoice instanceof Boolean ? perVoice : "null");
            sb.append(",\"canBePolyphonic\":").append(poly instanceof Boolean ? poly : "null");
            sb.append('}');
            return sb.toString();
        } catch (Throwable t) {
            return "null";
        }
    }

    static AudioEventReflection.Result setDeviceSetting(Object deviceTarget, Integer voices, Boolean trueMono) {
        try {
            Object d = deviceSettings(deviceTarget);
            if (d == null) return err(404, "no_device_settings", "device has no fqd settings object");
            if (voices != null) {
                Method m = findMethod(d.getClass(), "yFC", int.class);
                if (m == null) m = findMethod(d.getClass(), "gEc", int.class);
                if (m == null) return err(409, "not_settable", "no voices setter");
                m.setAccessible(true);
                m.invoke(d, voices);
            }
            if (trueMono != null) {
                Method m = findMethod(d.getClass(), "mvt", boolean.class);
                if (m == null) m = findMethod(d.getClass(), "AVf", boolean.class);
                if (m == null) return err(409, "not_settable", "no trueMono setter");
                m.setAccessible(true);
                m.invoke(d, trueMono);
            }
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"settings\":").append(deviceSettingsJson(deviceTarget));
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "set_setting_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Write helpers (caller runs on document thread)
    // ------------------------------------------------------------------

    static AudioEventReflection.Result probeParents(Object deviceTarget) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no module grid");
            Class<?> f1o = Class.forName("com.bitwig.flt.document.core.master.device.f1o", false, loader);
            Class<?> maR = Class.forName("com.bitwig.flt.document.core.master.device.maR", false, loader);
            Class<?> hn = Class.forName("com.bitwig.ramona.core.HNy", false, loader);
            Class<?> zabClass = Class.forName("com.bitwig.ramona.core.zab", false, loader);
            Method yfc = hn.getMethod("yFC", Class.class);
            yfc.setAccessible(true);
            List<Object> mods = modules(grid);
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"modules\":[");
            for (int i = 0; i < mods.size(); i++) {
                Object mod = mods.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"index\":").append(i);
                sb.append(",\"selfF1o\":").append(resolvesClass(yfc, mod, f1o));
                sb.append(",\"selfMaR\":").append(resolvesClass(yfc, mod, maR));
                sb.append(",\"ports\":[");
                boolean firstPort = true;
                for (String pm : new String[] {"mtt", "wUu"}) {
                    for (Object p : portObjects(mod, pm)) {
                        if (!firstPort) sb.append(',');
                        firstPort = false;
                        String nm = portName(p);
                        sb.append("{\"kind\":").append(Json.quote(pm)).append(",\"name\":").append(Json.quote(nm));
                        sb.append(",\"f1o\":").append(resolvesClass(yfc, p, f1o));
                        sb.append(",\"maR\":").append(resolvesClass(yfc, p, maR));
                        sb.append(",\"parent\":").append(classNameOf(Symbols.callOptional(p, "L_")));
                        sb.append('}');
                    }
                }
                sb.append("],\"contentFields\":[");
                // Inspect direct child objects reachable from module contents XQ (fields only, no calls beyond Foq)
                boolean firstChild = true;
                Object xq = Symbols.callOptional(mod, "Foq");
                if (xq != null) {
                    for (Field f : allFields(xq.getClass())) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        Object v;
                        try { f.setAccessible(true); v = f.get(xq); } catch (Throwable t) { continue; }
                        if (v == null) continue;
                        if (!f1o.isInstance(v) && !maR.isInstance(v)) continue;
                        // Only objects that themselves support yFC(Class): check via HN.assignable
                        if (!zabClass.isAssignableFrom(v.getClass())) continue;
                        if (!firstChild) sb.append(',');
                        firstChild = false;
                        sb.append("{\"field\":").append(Json.quote(f.getName())).append(",\"class\":").append(Json.quote(v.getClass().getName()));
                        sb.append(",\"f1o\":").append(resolvesClass(yfc, v, f1o));
                        sb.append(",\"maR\":").append(resolvesClass(yfc, v, maR));
                        sb.append('}');
                    }
                }
                sb.append("]}");
            }
            sb.append("]}");
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "probe_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static String classNameOf(Object o) {
        return o == null ? "null" : Json.quote(o.getClass().getSimpleName());
    }

    private static String resolvesClass(Method yfc, Object target, Class<?> cls) {
        try {
            return yfc.invoke(target, cls) != null ? "true" : "false";
        } catch (Throwable t) {
            return Json.quote("ERR:" + t.getClass().getSimpleName());
        }
    }

    private static Object findGrid(Object deviceTarget, ClassLoader loader) {
        if (deviceTarget == null) return null;
        Object g = Symbols.callOptional(deviceTarget, "xsq");
        Class<?> gridClass = classFor("com.bitwig.flt.document.core.master.device.Bc2", loader);
        if (g != null && gridClass != null && gridClass.isInstance(g)) return g;
        for (GridRef ref : findGrids(deviceTarget, loader)) {
            if (gridClass != null && gridClass.isInstance(ref.grid)) return ref.grid;
        }
        return null;
    }

    private static List<Object> modules(Object grid) {
        List<?> modules = asList(Symbols.callOptional(grid, "bj_"));
        return modules == null ? new ArrayList<>() : new ArrayList<>(modules);
    }

    /** Starts an async module insert mirroring bitwig-agent's 6.1 flow:
     *  load via CtZ.vyf(String[], Dzr=asG) -> receive (yng, completion) -> check pending
     *  size 0 -> place via Bc2.vyf(Collection, x, y, false, null) -> callback completes. */
    static void startAddModule(Object deviceTarget, String modulePath, int x, int y,
                               java.util.concurrent.CompletableFuture<Object> done) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) {
                done.completeExceptionally(new IllegalStateException("no module grid on device"));
                return;
            }
            Class<?> fniClass = Class.forName("com.bitwig.flt.document.core.master.device.fNi", false, loader);
            Class<?> vvvClass = Class.forName("com.bitwig.base.async.VvV", false, loader);
            Class<?> sqClass = Class.forName("com.bitwig.flt.document.core.master.device.Sq", false, loader);
            Object fniProxy = java.lang.reflect.Proxy.newProxyInstance(
                    loader, new Class<?>[] {fniClass}, (proxy, method, args) -> {
                        if ("insertLoadedModules".equals(method.getName()) && args != null && args.length == 1) {
                            try {
                                Object yng = args[0];
                                Object modsObj = Symbols.callOptional(yng, "TaW");
                                // pending list size check (Bitwig 5.2 equivalent of listBase.pendingSize)
                                Object pending = Symbols.callOptional(grid, "vcx");
                                Method place = findMethod(grid.getClass(), "vyf",
                                        Collection.class, int.class, int.class, boolean.class, vvvClass);
                                if (place == null) {
                                    done.completeExceptionally(new NoSuchMethodException(
                                            "Bc2.vyf(Collection,int,int,boolean,VvV)"));
                                    return null;
                                }
                                place.invoke(grid, modsObj, x, y, false, null);
                                done.complete("ok pending=" + pending);
                            } catch (Throwable t) {
                                done.completeExceptionally(t);
                            }
                        }
                        return null;
                    });
            java.lang.reflect.Constructor<?> ctor = sqClass.getDeclaredConstructor(
                    grid.getClass(), vvvClass, fniClass);
            ctor.setAccessible(true);
            Object sqObj = ctor.newInstance(grid, null, fniProxy);
            Object ctZ = Symbols.callOptional(grid, "MUU");
            Class<?> dzrClass = sqClass.getSuperclass().getSuperclass();
            Method load = findMethod(ctZ.getClass(), "vyf", String[].class, dzrClass);
            if (load == null) {
                done.completeExceptionally(new NoSuchMethodException("CtZ.vyf(String[],Dzr)"));
                return;
            }
            load.setAccessible(true);
            load.invoke(ctZ, new String[] {modulePath}, sqObj);
        } catch (Throwable t) {
            done.completeExceptionally(t);
        }
    }

    private static Method findInputSetter(Object port) {
        for (java.lang.reflect.Method cand : port.getClass().getMethods()) {
            if (!"vyf".equals(cand.getName()) || cand.getParameterCount() != 1) continue;
            if ("eYz".equals(cand.getParameterTypes()[0].getSimpleName())) return cand;
        }
        for (Class<?> c = port.getClass(); c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method cand : c.getDeclaredMethods()) {
                if (!"vyf".equals(cand.getName()) || cand.getParameterCount() != 1) continue;
                if ("eYz".equals(cand.getParameterTypes()[0].getSimpleName())) return cand;
            }
        }
        return null;
    }

    private static boolean setInputSource(Object port, Object source) throws Exception {
        Method m = findInputSetter(port);
        if (m == null) throw new NoSuchMethodException("no eYz setter on input port");
        m.setAccessible(true);
        m.invoke(port, source);
        return true;
    }

    private static Object findInputPort(Object mod, String name) {
        for (Object p : portObjects(mod, "mtt")) {
            if (name.equals(portName(p))) return p;
        }
        return null;
    }

    private static Object inputSource(Object port) {
        try {
            return Symbols.callOptional(port, "ycY");
        } catch (Throwable ignored) {
            return null;
        }
    }

    static AudioEventReflection.Result disconnect(Object deviceTarget, int moduleIndex, String port) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no module grid");
            List<Object> mods = modules(grid);
            if (moduleIndex < 0 || moduleIndex >= mods.size()) return err(404, "module_not_found", "moduleIndex out of range");
            Object mod = mods.get(moduleIndex);
            Object targetPort = findInputPort(mod, port);
            if (targetPort == null) return err(404, "port_not_found", "module " + moduleIndex + " has no input '" + port + "'");
            Object existing = inputSource(targetPort);
            if (existing == null) {
                return new AudioEventReflection.Result(200,
                        "{\"ok\":true,\"moduleIndex\":" + moduleIndex + ",\"port\":" + Json.quote(port)
                                + ",\"alreadyDisconnected\":true}");
            }
            setInputSource(targetPort, null);
            return new AudioEventReflection.Result(200,
                    "{\"ok\":true,\"moduleIndex\":" + moduleIndex + ",\"port\":" + Json.quote(port)
                            + ",\"disconnected\":true}");
        } catch (Throwable t) {
            return err(500, "disconnect_failed", rootMessage(t));
        }
    }

    static AudioEventReflection.Result moveModule(Object deviceTarget, int moduleIndex, int x, int y) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no module grid");
            List<Object> mods = modules(grid);
            if (moduleIndex < 0 || moduleIndex >= mods.size()) return err(404, "module_not_found", "moduleIndex out of range");
            Object mod = mods.get(moduleIndex);
            int beforeX = intCall(mod, "TaW");
            int beforeY = intCall(mod, "yFC");
            // x is stored in field cFQ, exposed via TaW() and written by sJP(int);
            // y is stored in field Olf, exposed via yFC() and written by MYv(int).
            // These are the same setters Bitwig's editor uses when dragging a module.
            invokeIntSetter(mod, "sJP", x);
            invokeIntSetter(mod, "MYv", y);
            int afterX = intCall(mod, "TaW");
            int afterY = intCall(mod, "yFC");
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"moduleIndex\":").append(moduleIndex);
            sb.append(",\"before\":{\"x\":").append(beforeX).append(",\"y\":").append(beforeY).append('}');
            sb.append(",\"after\":{\"x\":").append(afterX).append(",\"y\":").append(afterY).append('}');
            sb.append('}');
            if (afterX != x || afterY != y) {
                return err(409, "move_unconfirmed",
                        "requested (" + x + "," + y + ") but read back (" + afterX + "," + afterY + ")");
            }
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "move_failed", rootMessage(t));
        }
    }

    private static void invokeIntSetter(Object mod, String name, int value) throws Exception {
        Method m = null;
        for (Class<?> c = mod.getClass(); c != null && m == null; c = c.getSuperclass()) {
            for (Method cand : c.getDeclaredMethods()) {
                if (cand.getName().equals(name) && cand.getParameterCount() == 1
                        && cand.getParameterTypes()[0] == int.class) {
                    m = cand;
                    break;
                }
            }
        }
        if (m == null) {
            for (Method cand : mod.getClass().getMethods()) {
                if (cand.getName().equals(name) && cand.getParameterCount() == 1
                        && cand.getParameterTypes()[0] == int.class) {
                    m = cand;
                    break;
                }
            }
        }
        if (m == null) {
            throw new NoSuchMethodException("no int setter " + name + " on " + mod.getClass().getName());
        }
        m.setAccessible(true);
        m.invoke(mod, value);
    }

    static AudioEventReflection.Result adoptModule(Object deviceTarget, int moduleIndex) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no module grid");
            List<Object> mods = modules(grid);
            if (moduleIndex < 0 || moduleIndex >= mods.size()) return err(404, "module_not_found", "moduleIndex out of range");
            Object mod = mods.get(moduleIndex);
            Class<?> ysd = Class.forName("com.bitwig.flt.document.core.master.device.ySD", false, loader);
            Class<?> f1o = Class.forName("com.bitwig.flt.document.core.master.device.f1o", false, loader);
            StringBuilder steps = new StringBuilder();
            // 1) module.vyf(f1o grid): attaches maR/SQT context
            String s1 = "no_vyf_f1o";
            Method m1 = findMethod(mod.getClass(), "vyf", f1o);
            if (m1 != null) {
                try { m1.invoke(mod, grid); s1 = "ok"; }
                catch (Throwable t) { s1 = "ERR:" + rootMessage(t); }
            }
            // 2) grid.vyf(ySD module, false): the full registration path. On 5.2 this throws
            // an NPE partway through the listener notification (cbM is null in an extension
            // context), but it has already performed the critical native registration
            // (maR.vyf(module), TaW(ySD,index), context/parent attachment). Catch and continue:
            // this is the state that allowed a save+reload of a newly added module.
            String s2 = "no_vyf_ysd_bool";
            Method m2 = findMethod(grid.getClass(), "vyf", ysd, boolean.class);
            if (m2 != null) {
                try { m2.invoke(grid, mod, false); s2 = "ok"; }
                catch (Throwable t) { s2 = "ERR:" + rootMessage(t); }
            }
            steps.append("{\"vyf_f1o\":").append(Json.quote(s1));
            steps.append(",\"grid_vyf_ysd\":").append(Json.quote(s2));
            steps.append('}');
            return new AudioEventReflection.Result(200,
                    "{\"ok\":true,\"moduleIndex\":" + moduleIndex + ",\"steps\":" + steps + "}");
        } catch (Throwable t) {
            return err(500, "adopt_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    static AudioEventReflection.Result connect(Object deviceTarget, int fromIndex, String fromPort,
                                               int toIndex, String toPort, boolean replace) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no Poly Grid module grid");
            List<Object> mods = modules(grid);
            if (fromIndex < 0 || fromIndex >= mods.size()) return err(404, "module_not_found", "fromIndex out of range");
            if (toIndex < 0 || toIndex >= mods.size()) return err(404, "module_not_found", "toIndex out of range");
            Object src = mods.get(fromIndex);
            Object dst = mods.get(toIndex);
            List<String> srcOut = portNames(src, "wUu");
            List<String> dstIn = portNames(dst, "mtt");
            if (!srcOut.contains(fromPort)) {
                return err(404, "port_not_found", "module " + fromIndex + " has no output '" + fromPort
                        + "' (outputs " + srcOut + ")");
            }
            if (!dstIn.contains(toPort)) {
                return err(404, "port_not_found", "module " + toIndex + " has no input '" + toPort
                        + "' (inputs " + dstIn + ")");
            }
            if (fromIndex == toIndex) {
                return err(409, "self_connection", "cannot connect a module to itself");
            }
            Object dstPort = findInputPort(dst, toPort);
            if (dstPort == null) return err(404, "port_not_found", "could not resolve input port object");
            Object existing = inputSource(dstPort);
            boolean replaced = false;
            if (existing != null) {
                if (!replace) {
                    return err(409, "destination_occupied",
                            "module " + toIndex + " input '" + toPort
                                    + "' is already connected; disconnect it first or pass replace=true");
                }
                // Safe replacement: detach the previous source before setting a new one.
                setInputSource(dstPort, null);
                replaced = true;
            }
            Class<?> osb = Class.forName("com.bitwig.flt.document.core.master.device.osB", false, loader);
            Class<?> urb = Class.forName("com.bitwig.flt.document.core.master.device.UrB", false, loader);
            Class<?> ygp = Class.forName("com.bitwig.flt.document.core.master.device.ygP", false, loader);
            Method m = osb.getDeclaredMethod("v3W", urb, String.class, urb, String.class, ygp);
            m.setAccessible(true);
            Object ok = m.invoke(null, src, fromPort, dst, toPort, null);
            boolean connected = Boolean.TRUE.equals(ok);
            if (!connected) {
                return err(409, "connect_failed", "Bitwig refused the connection"
                        + (replaced ? " (previous connection was detached)" : ""));
            }
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"connected\":true");
            sb.append(",\"replaced\":").append(replaced);
            sb.append(",\"from\":{\"moduleIndex\":").append(fromIndex)
                    .append(",\"port\":").append(Json.quote(fromPort)).append('}');
            sb.append(",\"to\":{\"moduleIndex\":").append(toIndex)
                    .append(",\"port\":").append(Json.quote(toPort)).append('}');
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "connect_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static List<String> portNames(Object mod, String method) {
        List<String> out = new ArrayList<>();
        try {
            Object stream = Symbols.callOptional(mod, method);
            if (stream instanceof java.util.stream.Stream<?> s) {
                for (Object p : s.toArray()) {
                    String nm = portName(p);
                    if (!nm.isEmpty()) out.add(nm);
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return out;
    }

    private static String portName(Object p) {
        if (p == null) return "";
        for (String m : new String[] {"bs_", "caD", "vyf", "an_"}) {
            try {
                Object v = Symbols.callOptional(p, m);
                if (v instanceof String str && !str.isEmpty()) return str;
            } catch (Throwable ignored) {
                // try next
            }
        }
        return "";
    }

    static AudioEventReflection.Result setParam(Object deviceTarget, int moduleIndex, String param,
                                                Object value, String setterHint, boolean normalized) {
        try {
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no Poly Grid module grid");
            List<Object> mods = modules(grid);
            if (moduleIndex < 0 || moduleIndex >= mods.size()) {
                return err(404, "module_not_found", "moduleIndex out of range");
            }
            Object mod = mods.get(moduleIndex);
            Object target = findPlByChildName(mod, param);
            if (target == null) {
                Object xq = Symbols.callOptional(mod, "Foq");
                if (xq != null) target = Symbols.callOptional(xq, "f_", param);
            }
            if (target == null) {
                return err(404, "param_not_found", "no parameter named '" + param + "' on module " + moduleIndex);
            }
            String clsName = target.getClass().getSimpleName();
            Object arg;
            List<String> order = new ArrayList<>();
            if ("rcV".equals(clsName)) {
                List<String> labels = rcvLabels(target);
                int count = labels.size();
                int idx = -1;
                if (value instanceof String s) {
                    for (int i = 0; i < count; i++) {
                        if (labels.get(i).equalsIgnoreCase(s)
                                || labels.get(i).toLowerCase().startsWith(s.toLowerCase())) {
                            idx = i;
                            break;
                        }
                    }
                } else if (value instanceof Number n) {
                    idx = (int) Math.round(n.doubleValue());
                }
                if (count > 0 && (idx < 0 || idx >= count)) {
                    return err(400, "bad_value", "enum value must be an index or one of " + labels);
                }
                arg = idx;
                order.add("iah");
                order.add("Jfu");
                order.add("WJt");
            } else if ("opu".equals(clsName)) {
                arg = (int) Math.round(asDouble(value));
                // opu.iah(int) only writes the pending field; Jfu/WJt/ZUJ route through
                // CWV.TaW(int) which updates the value exposed by GgW()/getters.
                order.add("Jfu");
                order.add("WJt");
                order.add("ZUJ");
                order.add("iah");
                order.add("sJP");
            } else {
                Object cur = rawValue(target);
                if (cur instanceof Boolean) {
                    arg = asBool(value);
                    order.add("iah");
                    order.add("Jfu");
                    order.add("WJt");
                    order.add("v3W");
                } else {
                    double d = asDouble(value);
                    if (normalized) {
                        Object odq = Symbols.callOptional(target, "NvL");
                        Double[] r = odq == null ? null : odqRange(odq);
                        if (r != null) d = r[0] + d * (r[1] - r[0]);
                    }
                    arg = d;
                    // Jfu/d_ set the stored value; iah(double) is a RELATIVE increment on Ohr
                    // and must never be used for absolute writes.
                    order.add("Jfu");
                    order.add("d_");
                    order.add("WJt");
                }
            }
            Object before = rawValue(target);
            String beforeDisplay = displayJson(target);
            if (setterHint != null && !setterHint.isEmpty()) order.add(0, setterHint);
            Method setter = null;
            String usedName = null;
            for (String nm : order) {
                setter = findSetter(target.getClass(), nm, arg);
                if (setter != null) {
                    usedName = nm;
                    break;
                }
            }
            if (setter == null) {
                return err(409, "param_not_settable", "no setter on param object " + clsName);
            }
            setter.setAccessible(true);
            setter.invoke(target, arg);
            Object after = rawValue(target);
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"moduleIndex\":").append(moduleIndex);
            sb.append(",\"param\":").append(Json.quote(param));
            sb.append(",\"targetClass\":").append(Json.quote(clsName));
            sb.append(",\"setter\":").append(Json.quote(usedName + "("
                    + setter.getParameterTypes()[0].getSimpleName() + ")"));
            sb.append(",\"arg\":").append(valueOfObject(arg));
            sb.append(",\"before\":").append(valueOfObject(before));
            sb.append(",\"after\":").append(valueOfObject(after));
            sb.append(",\"beforeDisplay\":").append(beforeDisplay);
            sb.append(",\"afterDisplay\":").append(displayJson(target));
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "set_param_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static AudioEventReflection.Result setCurve(Object deviceTarget, int moduleIndex, String param,
                                                List<?> points) {
        try {
            if (points == null) return err(400, "bad_request", "points array is required");
            ClassLoader loader = deviceTarget.getClass().getClassLoader();
            Object grid = findGrid(deviceTarget, loader);
            if (grid == null) return err(404, "no_module_grid", "device has no Poly Grid module grid");
            List<Object> mods = modules(grid);
            if (moduleIndex < 0 || moduleIndex >= mods.size()) {
                return err(404, "module_not_found", "moduleIndex out of range");
            }
            Object mod = mods.get(moduleIndex);
            String field = (param == null || param.isEmpty()) ? "CURVE" : param;
            Object holder = findPlByChildName(mod, field);
            if (holder == null) {
                Object xq = Symbols.callOptional(mod, "Foq");
                if (xq != null) holder = Symbols.callOptional(xq, "f_", field);
            }
            if (holder == null) {
                return err(404, "param_not_found", "no curve child '" + field + "' on module " + moduleIndex);
            }
            List<double[]> desired = new ArrayList<>();
            for (Object o : points) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Object xo = m.get("x");
                Object yo = m.get("y");
                if (xo == null || yo == null) continue;
                double x = Math.max(0.0, Math.min(1.0, asDouble(xo)));
                double y = Math.max(0.0, Math.min(1.0, asDouble(yo)));
                double cv = m.get("curve") != null ? asDouble(m.get("curve")) : 0.5;
                cv = Math.max(-1.0, Math.min(1.0, cv));
                desired.add(new double[] {x, y, cv});
            }
            if (desired.size() < 2) {
                return err(400, "bad_request", "at least 2 points are required (x,y in 0..1)");
            }
            desired.sort((a, b) -> Double.compare(a[0], b[0]));
            List<Object> curves = new ArrayList<>();
            for (Field f : allFields(holder.getClass())) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!"IXr".equals(f.getType().getSimpleName())) continue;
                f.setAccessible(true);
                Object v = f.get(holder);
                if (v == null) continue;
                boolean seen = false;
                for (Object c : curves) if (c == v) { seen = true; break; }
                if (!seen) curves.add(v);
            }
            if (curves.isEmpty()) {
                return err(404, "no_curve", "no IXr curve field on '" + field + "'");
            }
            for (Object curve : curves) {
                applyCurve(curve, desired);
            }
            StringBuilder sb = new StringBuilder("{\"ok\":true");
            sb.append(",\"moduleIndex\":").append(moduleIndex);
            sb.append(",\"curves\":").append(curves.size());
            sb.append(",\"curve\":").append(curveJson(holder));
            sb.append('}');
            return new AudioEventReflection.Result(200, sb.toString());
        } catch (Throwable t) {
            return err(500, "set_curve_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void applyCurve(Object curve, List<double[]> desired) throws Exception {
        Object listObj = Symbols.callOptional(curve, "KvA");
        if (!(listObj instanceof List<?> pts)) throw new IllegalStateException("curve has no point list");
        // Remove removable points (points with id/index != 0 are removable per IXr.vyf(Collection)).
        List<Object> removable = new ArrayList<>();
        for (Object p : pts) {
            Object id = Symbols.callOptional(p, "gEc");
            if (id instanceof Number n && n.intValue() != 0) removable.add(p);
        }
        if (!removable.isEmpty()) {
            Method rem = findMethod(curve.getClass(), "vyf", Collection.class);
            if (rem != null) {
                rem.setAccessible(true);
                rem.invoke(curve, removable);
            } else {
                throw new IllegalStateException("no IXr.vyf(Collection) remover");
            }
        }
        List<?> after = Symbols.callOptional(curve, "KvA") instanceof List<?> l ? l : List.of();
        Method add = findMethod(curve.getClass(), "TaW", double.class, double.class);
        if (add == null) throw new IllegalStateException("no IXr.TaW(double,double) adder");
        add.setAccessible(true);
        for (int i = after.size(); i < desired.size(); i++) {
            add.invoke(curve, desired.get(i)[0], desired.get(i)[1]);
        }
        List<?> finalList = Symbols.callOptional(curve, "KvA") instanceof List<?> l ? l : List.of();
        for (int i = 0; i < Math.min(finalList.size(), desired.size()); i++) {
            Object p = finalList.get(i);
            double[] d = desired.get(i);
            Method sx = findMethod(p.getClass(), "iah", double.class);
            Method sy = findMethod(p.getClass(), "TaW", double.class);
            Method sc = findMethod(p.getClass(), "ZUJ", double.class);
            if (sx != null) { sx.setAccessible(true); sx.invoke(p, d[0]); }
            if (sy != null) { sy.setAccessible(true); sy.invoke(p, d[1]); }
            if (sc != null) { sc.setAccessible(true); sc.invoke(p, d[2]); }
        }
    }

    private static Object rawValue(Object target) {
        if (target == null) return null;
        String cn = target.getClass().getSimpleName();
        if ("rcV".equals(cn) || "opu".equals(cn)) return null;
        Object v = Symbols.callOptional(target, "vyf");
        if (v instanceof Number || v instanceof Boolean) return v;
        v = Symbols.callOptional(target, "lGG");
        if (v instanceof Number || v instanceof Boolean) return v;
        return null;
    }

    private static Object fieldByName(Object target, String name) {
        for (Field f : allFields(target.getClass())) {
            if (!f.getName().equals(name)) continue;
            try {
                f.setAccessible(true);
                return f.get(target);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Double[] odqRange(Object odq) {
        try {
            Object mn = fieldByName(odq, "sJP");
            Object mx = fieldByName(odq, "yFC");
            if (mn instanceof Number a && mx instanceof Number b) {
                return new Double[] {a.doubleValue(), b.doubleValue()};
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            Method a = findZeroDouble(odq.getClass(), "MLg");
            Method b = findZeroDouble(odq.getClass(), "DL3");
            if (a != null && b != null) {
                Object va = a.invoke(odq);
                Object vb = b.invoke(odq);
                if (va instanceof Number x && vb instanceof Number y) {
                    return new Double[] {x.doubleValue(), y.doubleValue()};
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return null;
    }

    private static List<String> rcvLabels(Object target) {
        List<String> out = new ArrayList<>();
        try {
            Object aya = Symbols.callOptional(target, "VoE");
            if (aya == null) return out;
            Method m = Symbols.findMethod(aya.getClass(), "MYv");
            if (m == null || m.getParameterCount() != 0) return out;
            m.setAccessible(true);
            Object arr = m.invoke(aya);
            if (arr instanceof String[] strings) {
                for (String s : strings) out.add(s == null ? "" : s);
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return out;
    }

    private static int rcvCurrentIndex(Object target) {
        try {
            Object aya = Symbols.callOptional(target, "VoE");
            if (aya == null) return -1;
            Object rawField = fieldByName(target, "sJP");
            int raw = rawField instanceof Number n ? n.intValue() : 0;
            Method m = findMethod(aya.getClass(), "v3W", int.class);
            if (m == null) return -1;
            m.setAccessible(true);
            Object res = m.invoke(aya, raw);
            return res instanceof Number n ? n.intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static Method findSetter(Class<?> cls, String name, Object value) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != 1) continue;
                Class<?> p = m.getParameterTypes()[0];
                if (value instanceof Boolean && p == boolean.class) return m;
                if (value instanceof Integer && p == int.class) return m;
                if (value instanceof Integer && p == long.class) return m;
                if (value instanceof Double && p == double.class) return m;
                if (value instanceof Double && p == float.class) return m;
            }
        }
        return null;
    }

    private static Object findPlByChildName(Object mod, String name) {
        try {
            Object stream = Symbols.callOptional(mod, "MNf");
            if (stream instanceof java.util.stream.Stream<?> s) {
                Object[] arr = s.toArray();
                for (Object c : arr) {
                    if (c == null) continue;
                    String nm = "";
                    for (String m : new String[] {"bs_", "caD", "an_"}) {
                        Object v = Symbols.callOptional(c, m);
                        if (v instanceof String str && !str.isEmpty()) { nm = str; break; }
                    }
                    if (nm.equalsIgnoreCase(name)) return c;
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return null;
    }

    private static String rangeJson(Object c) {
        try {
            String cn = c.getClass().getSimpleName();
            if ("rcV".equals(cn)) {
                List<String> labels = rcvLabels(c);
                if (labels.isEmpty()) return "null";
                StringBuilder sb = new StringBuilder("{\"kind\":\"enum\",\"options\":[");
                for (int i = 0; i < labels.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(Json.quote(labels.get(i)));
                }
                sb.append("],\"currentIndex\":").append(rcvCurrentIndex(c)).append('}');
                return sb.toString();
            }
            Object odq = Symbols.callOptional(c, "NvL");
            if (odq == null) return "null";
            if ("Gqp".equals(odq.getClass().getSimpleName())) {
                Object mn = Symbols.callOptional(odq, "vyf");
                Object mx = Symbols.callOptional(odq, "yFC");
                if (mn instanceof Number a && mx instanceof Number b) {
                    return "{\"kind\":\"int\",\"min\":" + a + ",\"max\":" + b + "}";
                }
            }
            Double[] r = odqRange(odq);
            if (r == null) return "null";
            return "{\"kind\":\"number\",\"min\":" + r[0] + ",\"max\":" + r[1] + "}";
        } catch (Throwable t) {
            return "null";
        }
    }

    private static Method findZeroDouble(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0
                        && (m.getReturnType() == double.class || m.getReturnType() == Double.class)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static String displayJson(Object c) {
        try {
            String cn = c.getClass().getSimpleName();
            if ("rcV".equals(cn)) {
                List<String> labels = rcvLabels(c);
                int idx = rcvCurrentIndex(c);
                if (idx >= 0 && idx < labels.size()) return Json.quote(labels.get(idx));
                return "null";
            }
            if ("opu".equals(cn)) {
                Object v = Symbols.callOptional(c, "GgW");
                return v instanceof Number ? Json.quote(String.valueOf(v)) : "null";
            }
            Object raw = rawValue(c);
            if (!(raw instanceof Number n)) return "null";
            Object odq = Symbols.callOptional(c, "NvL");
            if (odq != null) {
                Method fmt = findMethod(odq.getClass(), "Jfu", double.class);
                if (fmt != null) {
                    fmt.setAccessible(true);
                    Object out = fmt.invoke(odq, n.doubleValue());
                    if (out != null) {
                        Object s = Symbols.callOptional(out, "get");
                        return Json.quote(s != null ? String.valueOf(s) : String.valueOf(out));
                    }
                }
            }
            return "null";
        } catch (Throwable t) {
            return "null";
        }
    }

    private static String settersJson(Object c) {
        List<String> out = new ArrayList<>();
        for (Class<?> cls = c.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getParameterCount() != 1) continue;
                Class<?> p = m.getParameterTypes()[0];
                if (p == double.class || p == float.class || p == boolean.class || p == int.class || p == long.class) {
                    String sig = m.getName() + "(" + p.getSimpleName() + ")";
                    if (!out.contains(sig)) out.add(sig);
                }
            }
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(out.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String gettersJson(Object c) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        String[] names = {"vyf", "lGG"};
        for (String mName : names) {
            try {
                Method m = findMethod(c.getClass(), mName);
                if (m == null || m.getParameterCount() != 0) continue;
                Class<?> rt = m.getReturnType();
                if (!(rt.isPrimitive() || rt == Double.class || rt == Boolean.class || rt == Integer.class)) continue;
                m.setAccessible(true);
                Object v = m.invoke(c);
                if (v == null) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(mName)).append(':');
                if (v instanceof Boolean) sb.append(v);
                else if (v instanceof Number n) sb.append(n.doubleValue());
                else sb.append(Json.quote(String.valueOf(v)));
            } catch (Throwable ignored) {
                // skip
            }
        }
        return sb.append('}').toString();
    }

    private static Object convertValue(Object current, Object value) {
        if (value == null) return null;
        if (current instanceof Boolean) return asBool(value);
        if (current instanceof Integer) return (int) Math.round(asDouble(value));
        if (current instanceof Long) return Math.round(asDouble(value));
        if (current instanceof Float) return (float) asDouble(value);
        if (current instanceof Double) return asDouble(value);
        if (current instanceof String) return String.valueOf(value);
        if (current instanceof Number) return asDouble(value);
        if (value instanceof Number n) return n.doubleValue();
        return value;
    }

    private static double asDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        return Double.parseDouble(String.valueOf(v).trim());
    }

    private static boolean asBool(Object v) {
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        return s.equalsIgnoreCase("true") || s.equals("1");
    }

    private static AudioEventReflection.Result err(int status, String code, String message) {
        return new AudioEventReflection.Result(status,
                "{\"ok\":false,\"error\":" + Json.quote(code)
                        + ",\"message\":" + Json.quote(message) + "}");
    }

    // ------------------------------------------------------------------
    // Grid discovery
    // ------------------------------------------------------------------

    private static List<GridRef> findGrids(Object root, ClassLoader loader) {
        List<GridRef> out = new ArrayList<>();
        Class<?> gridClass = classFor("com.bitwig.flt.document.core.master.device.Bc2", loader);
        Class<?> modGridClass = classFor("com.bitwig.flt.document.core.master.device.uQ1", loader);
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        Deque<Object[]> queue = new ArrayDeque<>();
        queue.add(new Object[] {root, "target", 0});
        int visited = 0;
        while (!queue.isEmpty() && visited < 4000) {
            Object[] item = queue.poll();
            Object obj = item[0];
            String path = (String) item[1];
            int depth = (Integer) item[2];
            if (obj == null || seen.put(obj, Boolean.TRUE) != null) continue;
            visited++;
            Class<?> cls = obj.getClass();
            if ((gridClass != null && gridClass.isInstance(obj))
                    || (modGridClass != null && modGridClass.isInstance(obj))) {
                out.add(new GridRef(obj, path));
                continue;
            }
            // Read-only accessor: only the device root exposes xsq() -> Bc2.
            // Never call arbitrary T3() accessors while walking the graph.
            if (depth == 0) {
                try {
                    Object g = Symbols.callOptional(obj, "xsq");
                    if (g != null && ((gridClass != null && gridClass.isInstance(g))
                            || (modGridClass != null && modGridClass.isInstance(g)))) {
                        out.add(new GridRef(g, path + ".xsq()"));
                    }
                } catch (Throwable ignored) {
                    // not a grid device
                }
            }
            if (isLeafType(cls)) continue;
            if (obj instanceof Collection<?> coll) {
                int idx = 0;
                for (Object e : coll) {
                    if (e != null && out.size() < 16 && !isLeafType(e.getClass())) {
                        queue.add(new Object[] {e, path + "[" + idx + "]", depth + 1});
                    }
                    idx++;
                }
                continue;
            }
            if (obj instanceof Map<?, ?> map) {
                int idx = 0;
                for (Object v : map.values()) {
                    if (v != null && out.size() < 16 && !isLeafType(v.getClass())) {
                        queue.add(new Object[] {v, path + "{map#" + idx + "}", depth + 1});
                    }
                    idx++;
                }
                continue;
            }
            if (depth >= 6) continue;
            for (Field f : allFields(cls)) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> t = f.getType();
                if (t.isPrimitive() || t == String.class) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) continue;
                    String childPath = path + "." + f.getName();
                    if ((gridClass != null && gridClass.isInstance(v))
                            || (modGridClass != null && modGridClass.isInstance(v))) {
                        out.add(new GridRef(v, childPath));
                    } else if (!isLeafType(v.getClass())) {
                        queue.add(new Object[] {v, childPath, depth + 1});
                    }
                } catch (Throwable ignored) {
                    // skip inaccessible fields
                }
            }
        }
        return out;
    }

    private static boolean isLeafType(Class<?> cls) {
        if (cls == null) return true;
        String n = cls.getName();
        if (n.startsWith("java.") || n.startsWith("javax.") || n.startsWith("kotlin.")
                || n.startsWith("org.jgrapht.") || n.startsWith("com.bitwig.extension.")) return true;
        return cls.isEnum() || cls.isPrimitive();
    }

    private static List<Field> allFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Field f : c.getDeclaredFields()) out.add(f);
            } catch (Throwable ignored) {
                // best effort
            }
        }
        return out;
    }

    private static Class<?> classFor(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Grid / module detail
    // ------------------------------------------------------------------

    private static void appendGrid(StringBuilder sb, GridRef ref, ClassLoader loader, String filter) {
        Object grid = ref.grid;
        sb.append("{\"path\":").append(Json.quote(ref.path));
        sb.append(",\"class\":").append(Json.quote(grid.getClass().getName()));
        List<?> modules = asList(Symbols.callOptional(grid, "bj_"));
        sb.append(",\"moduleCount\":").append(modules == null ? 0 : modules.size());
        sb.append(",\"modules\":[");
        boolean first = true;
        int idx = 0;
        if (modules != null) {
            for (Object mod : modules) {
                if (mod == null) { idx++; continue; }
                String name = moduleName(mod);
                if (filter != null && !filter.isEmpty()
                        && !mod.getClass().getName().toLowerCase().contains(filter.toLowerCase())
                        && !name.toLowerCase().contains(filter.toLowerCase())) {
                    idx++;
                    continue;
                }
                if (!first) sb.append(',');
                first = false;
                appendModule(sb, idx, mod, grid);
                idx++;
            }
        }
        sb.append("]}");
    }

    private static String moduleName(Object mod) {
        for (String m : new String[] {"bs_"}) {
            try {
                Object v = Symbols.callOptional(mod, m);
                if (v instanceof String s && !s.isEmpty()) return s;
            } catch (Throwable ignored) {
                // try next
            }
        }
        return "";
    }

    private static void appendModule(StringBuilder sb, int idx, Object mod, Object grid) {
        sb.append("{\"index\":").append(idx);
        sb.append(",\"class\":").append(Json.quote(mod.getClass().getName()));
        sb.append(",\"identity\":").append(System.identityHashCode(mod));
        sb.append(",\"name\":").append(Json.quote(moduleName(mod)));
        sb.append(",\"x\":").append(intCall(mod, "TaW"));
        sb.append(",\"y\":").append(intCall(mod, "yFC"));
        sb.append(",\"w\":").append(intCall(mod, "aHu"));
        sb.append(",\"h\":").append(intCall(mod, "n3U"));

        // Module contents (XQ)
        Object xq = Symbols.callOptional(mod, "Foq");
        sb.append(",\"contentsClass\":").append(Json.quote(xq == null ? "" : xq.getClass().getName()));
        if (xq != null) {
            sb.append(",\"contentsNames\":[]");
            sb.append(",\"attrs\":[]");
            sb.append(",\"contentsFields\":").append(fieldsJson(xq, 0, 2));
        }

        // Ports / children (wUu = output ports PUZ/Wq2, mtt = input ports HMn/VvV)
        sb.append(",\"inputs\":").append(portsJson(mod, "mtt"));
        sb.append(",\"outputs\":").append(portsJson(mod, "wUu"));
        sb.append(",\"children\":").append(childrenJson(mod));
        sb.append(",\"parentInfo\":").append(parentInfoJson(mod, grid));
        sb.append(",\"moduleFields\":").append(fieldsJson(mod, 0, 2));
        sb.append('}');
    }

    private static String parentInfoJson(Object mod, Object grid) {
        // Safe mode: avoid EG()/yFC(Class)/L_()/caD() reads here; they were suspected
        // of marking the document dirty and corrupting subsequent save serialization.
        return "null";
        /*
        try {
            Object maR = grid == null ? null : Symbols.callOptional(grid, "EG");
            if (maR == null) return "null";
            Class<?> maRClass = maR.getClass();
            boolean modOk = Symbols.callOptional(mod, "yFC", maRClass) != null;
            List<?> ins = portObjects(mod, "mtt");
            List<?> outs = portObjects(mod, "wUu");
            StringBuilder sb = new StringBuilder("{");
            sb.append("\"maRClass\":").append(Json.quote(maRClass.getSimpleName()));
            sb.append(",\"moduleResolves\":").append(modOk);
            sb.append(",\"inputs\":");
            appendResolveList(sb, ins, maRClass);
            sb.append(",\"outputs\":");
            appendResolveList(sb, outs, maRClass);
            sb.append(",\"chain\":");
            Object p = ins.isEmpty() ? mod : ins.get(0);
            sb.append("[");
            boolean first = true;
            for (int i = 0; i < 10 && p != null; i++) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(p.getClass().getSimpleName()));
                p = Symbols.callOptional(p, "L_");
            }
            sb.append(']');
            sb.append('}');
            return sb.toString();
        } catch (Throwable t) {
            return "null";
        }
        */
    }

    private static List<?> portObjects(Object mod, String method) {
        List<Object> out = new ArrayList<>();
        try {
            Object stream = Symbols.callOptional(mod, method);
            if (stream instanceof java.util.stream.Stream<?> s) {
                for (Object p : s.toArray()) {
                    if (p != null) out.add(p);
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return out;
    }

    private static void appendResolveList(StringBuilder sb, List<?> ports, Class<?> maRClass) {
        sb.append('[');
        for (int i = 0; i < ports.size(); i++) {
            if (i > 0) sb.append(',');
            Object p = ports.get(i);
            Object resolved = Symbols.callOptional(p, "yFC", maRClass);
            sb.append(resolved != null);
        }
        sb.append(']');
    }

    private static int intCall(Object target, String method) {
        try {
            Object v = Symbols.callOptional(target, method);
            if (v instanceof Number n) return n.intValue();
        } catch (Throwable ignored) {
            // best effort
        }
        return -1;
    }

    private static String simpleCalls(Object target, String[] methods) {
        List<String> out = new ArrayList<>();
        for (String m : methods) {
            try {
                Object v = Symbols.callOptional(target, m);
                if (v == null) continue;
                if (v instanceof String s) out.add(m + "=" + s);
                else if (v instanceof Number || v instanceof Boolean) out.add(m + "=" + v);
                else out.add(m + "=" + v.getClass().getSimpleName());
            } catch (Throwable ignored) {
                // best effort
            }
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(out.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String attrsJson(Object xq) {
        List<String> pairs = new ArrayList<>();
        try {
            Class<?> biClass = Class.forName("java.util.function.BiConsumer");
            Object consumer = java.lang.reflect.Proxy.newProxyInstance(
                    biClass.getClassLoader(),
                    new Class<?>[] {biClass},
                    (proxy, method, args) -> {
                        if (args != null && args.length == 2) {
                            String k = String.valueOf(args[0]);
                            Object v = args[1];
                            String vs;
                            if (v == null) vs = "null";
                            else if (v instanceof Number || v instanceof Boolean || v instanceof String) vs = String.valueOf(v);
                            else {
                                String nm = "";
                                try {
                                    Object n = Symbols.callOptional(v, "bs_");
                                    if (n instanceof String s) nm = s;
                                } catch (Throwable ignored) {
                                    // ignore
                                }
                                vs = v.getClass().getName() + (nm.isEmpty() ? "" : "(" + nm + ")")
                                        + "#" + System.identityHashCode(v);
                            }
                            pairs.add(k + "=" + vs);
                        }
                        return null;
                    });
            Method m = findMethod(xq.getClass(), "vyf", boolean.class, biClass);
            if (m != null) {
                m.setAccessible(true);
                m.invoke(xq, true, consumer);
            }
        } catch (Throwable ignored) {
            // best effort
        }
        StringBuilder sb = new StringBuilder("[");
        int limit = Math.min(pairs.size(), 200);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(pairs.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String portsJson(Object mod, String method) {
        List<String> out = new ArrayList<>();
        try {
            Object stream = Symbols.callOptional(mod, method);
            if (stream instanceof java.util.stream.Stream<?> s) {
                Object[] arr = s.toArray();
                for (int i = 0; i < arr.length && i < 64; i++) {
                    Object p = arr[i];
                    if (p == null) continue;
                    String nm = "";
                    for (String m : new String[] {"caD", "bs_", "vyf", "an_"}) {
                        try {
                            Object v = Symbols.callOptional(p, m);
                            if (v instanceof String str && !str.isEmpty()) { nm = str; break; }
                        } catch (Throwable ignored) {
                            // try next
                        }
                    }
                    out.add(p.getClass().getSimpleName() + "#" + i + ":" + nm);
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(out.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String childrenJson(Object mod) {
        Object xq = Symbols.callOptional(mod, "Foq");
        ClassLoader loader = mod.getClass().getClassLoader();
        Class<?> plClass = classFor("Pl", loader);
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        try {
            Object stream = Symbols.callOptional(mod, "MNf");
            if (stream instanceof java.util.stream.Stream<?> s) {
                Object[] arr = s.toArray();
                for (int i = 0; i < arr.length && i < 100; i++) {
                    Object c = arr[i];
                    if (c == null) continue;
                    String nm = "";
                    for (String m : new String[] {"bs_", "caD", "vyf", "an_"}) {
                        try {
                            Object v = Symbols.callOptional(c, m);
                            if (v instanceof String str && !str.isEmpty()) { nm = str; break; }
                        } catch (Throwable ignored) {
                            // try next
                        }
                    }
                    if (!first) sb.append(',');
                    first = false;
                    sb.append("{\"i\":").append(i);
                    sb.append(",\"class\":").append(Json.quote(c.getClass().getSimpleName()));
                    sb.append(",\"name\":").append(Json.quote(nm));
                    boolean isPl = plClass != null && plClass.isInstance(c);
                    sb.append(",\"pl\":").append(isPl);
                    if (isPl) {
                        sb.append(",\"value\":null");
                        sb.append(",\"settable\":null");
                    }
                    sb.append(",\"getters\":").append(gettersJson(c));
                    sb.append(",\"range\":").append(rangeJson(c));
                    sb.append(",\"display\":").append(displayJson(c));
                    sb.append(",\"setters\":").append(settersJson(c));
                    sb.append(",\"fields\":").append(fieldsJson(c, 0, 2));
                    sb.append(",\"curve\":").append(curveJson(c));
                    sb.append('}');
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return sb.append(']').toString();
    }

    private static String valueOfObject(Object v) {
        if (v == null) return "null";
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        if (v instanceof String s) return Json.quote(s);
        if (v instanceof Enum<?> e) return Json.quote(e.name());
        return Json.quote(v.getClass().getName() + "#" + System.identityHashCode(v));
    }

    private static String curveJson(Object c) {
        try {
            List<String> parts = new ArrayList<>();
            for (Field f : allFields(c.getClass())) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!"IXr".equals(f.getType().getSimpleName())) continue;
                f.setAccessible(true);
                Object curve = f.get(c);
                if (curve == null) continue;
                Object listObj = Symbols.callOptional(curve, "KvA");
                if (!(listObj instanceof List<?> pts)) continue;
                StringBuilder pj = new StringBuilder();
                pj.append("{\"field\":").append(Json.quote(f.getName()));
                pj.append(",\"class\":").append(Json.quote(curve.getClass().getSimpleName()));
                pj.append(",\"points\":[");
                int pi = 0;
                for (Object pt : pts) {
                    if (pt == null) continue;
                    if (pi > 0) pj.append(',');
                    pi++;
                    Double x = callDouble(pt, "TaW");
                    Double y = callDouble(pt, "vyf");
                    Double curveVal = callDouble(pt, "yFC");
                    Double type = callDouble(pt, "gEc");
                    pj.append("{\"x\":").append(x == null ? "null" : x);
                    pj.append(",\"y\":").append(y == null ? "null" : y);
                    pj.append(",\"curve\":").append(curveVal == null ? "null" : curveVal);
                    pj.append(",\"type\":").append(type == null ? "null" : type);
                    pj.append('}');
                }
                pj.append("]}");
                parts.add(pj.toString());
            }
            if (parts.isEmpty()) return "null";
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(parts.get(i));
            }
            return sb.append(']').toString();
        } catch (Throwable t) {
            return "null";
        }
    }

    private static Double callDouble(Object target, String name) {
        Object v = Symbols.callOptional(target, name);
        return v instanceof Number n ? n.doubleValue() : null;
    }

    private static String fieldsJson(Object obj, int depth, int maxDepth) {
        if (obj == null) return "[]";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Field f : allFields(obj.getClass())) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            try {
                f.setAccessible(true);
                Object v = f.get(obj);
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"name\":").append(Json.quote(f.getName()));
                sb.append(",\"type\":").append(Json.quote(f.getType().getSimpleName()));
                sb.append(",\"value\":");
                if (v == null) sb.append("null");
                else if (v instanceof Number || v instanceof Boolean) sb.append(String.valueOf(v));
                else if (v instanceof String s) sb.append(Json.quote(s));
                else if (v instanceof Enum<?> e) sb.append(Json.quote(e.name()));
                else {
                    sb.append("{\"class\":").append(Json.quote(v.getClass().getName()));
                    sb.append(",\"identity\":").append(System.identityHashCode(v));
                    for (String gm : new String[] {"getDoubleValue", "getValue", "getIntegerValue", "getLongValue"}) {
                        try {
                            Method gmM = Symbols.findMethod(v.getClass(), gm);
                            if (gmM == null || gmM.getParameterCount() != 0) continue;
                            gmM.setAccessible(true);
                            Object gv = gmM.invoke(v);
                            if (gv instanceof Number || gv instanceof Boolean || gv instanceof String) {
                                sb.append(",\"value\":");
                                if (gv instanceof String s2) sb.append(Json.quote(s2));
                                else sb.append(gv);
                                break;
                            }
                        } catch (Throwable ignored) {
                            // try next accessor
                        }
                    }
                    if (v instanceof Collection<?> coll) {
                        sb.append(",\"size\":").append(coll.size());
                    }
                    if (depth < maxDepth && v instanceof Collection<?> coll && coll.size() <= 16) {
                        sb.append(",\"items\":[");
                        int i = 0;
                        for (Object e : coll) {
                            if (i > 0) sb.append(',');
                            sb.append(Json.quote(e == null ? "null" : e.getClass().getSimpleName()));
                            i++;
                        }
                        sb.append("]");
                    }
                    sb.append("}");
                }
                sb.append('}');
            } catch (Throwable ignored) {
                // skip
            }
        }
        return sb.append(']').toString();
    }

    private static List<?> asList(Object v) {
        if (v instanceof List<?> l) return l;
        if (v instanceof Collection<?> c) return new ArrayList<>(c);
        return null;
    }

    private static Method findMethod(Class<?> start, String name, Class<?>... params) {
        for (Class<?> c = start; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // walk up
            } catch (Throwable ignored) {
                // best effort
            }
        }
        return null;
    }
}
