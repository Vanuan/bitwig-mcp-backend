package dev.bitwigmcp.reflect;

import com.bitwig.extension.controller.api.ControllerHost;
import dev.bitwigmcp.Json;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Detects and removes stale ramona bridge listeners left on the document model.
 *
 * <p>On 5.2 the model keeps per-node {@code NFl} listeners in a static map on
 * {@code com.bitwig.ramona.core.zab} (node -&gt; {@code Ev} list) and document hub
 * {@code maR} listeners in lists on {@code GJh}. Each ramona client connection
 * ({@code cbj}, for example the audio-engine connection) registers a bridge listener
 * ({@code cbh} for nodes, {@code cbg} for the hub) that holds a {@code cbf}. The
 * connection owns that {@code cbf} in {@code cbj.FMm} only while logged in; its
 * disconnect cleanup unregisters the bridge listeners and then clears {@code FMm}.</p>
 *
 * <p>If an engine/audio-device reload tears down a connection while a bridge listener
 * is still registered on a node, the next model change on that node invokes the
 * listener, which calls back into the dead connection ({@code cbj.vyf(zab)} delegates
 * to {@code FMm.v3W(zab)}) and throws a NullPointerException on Bitwig's GUI event
 * thread (observed on 5.2.1 after an engine reload: {@code cbj.vyf(980)} &lt;-
 * {@code bZP.vyf(127)} &lt;- ... &lt;- {@code cbh.signalFired(1063)}).</p>
 *
 * <p>This guard scans the listener registry and removes only listeners whose owning
 * connection has {@code FMm == null} (a listener that can only crash). It is
 * structure-verified and fails closed: if the host layout does not match, it reports
 * {@code supported=false} and does nothing. All mutation runs on Bitwig's document
 * thread, synchronized on the listener map.</p>
 */
public final class StaleListenerGuard {
    private static final String AUTO_REPAIR_PROPERTY = "drumsmcp.repair.staleListeners";
    private static final String AUTO_REPAIR_ENV = "DRUMSMCP_REPAIR_STALE_LISTENERS";
    private static final int MAX_DETAILS = 25;

    private StaleListenerGuard() {}

    public static final class Report {
        public final boolean supported;
        public final String reason;
        public final String profileId;
        public final int nodeEntries;
        public final int listenersScanned;
        public final int distinctBridgeListeners;
        public final int staleFound;
        public final int staleRemoved;
        public final int hubStaleFound;
        public final int hubStaleRemoved;
        public final List<String> details;

        Report(boolean supported, String reason, String profileId, int nodeEntries,
               int listenersScanned, int distinctBridgeListeners, int staleFound, int staleRemoved,
               int hubStaleFound, int hubStaleRemoved, List<String> details) {
            this.supported = supported;
            this.reason = reason;
            this.profileId = profileId;
            this.nodeEntries = nodeEntries;
            this.listenersScanned = listenersScanned;
            this.distinctBridgeListeners = distinctBridgeListeners;
            this.staleFound = staleFound;
            this.staleRemoved = staleRemoved;
            this.hubStaleFound = hubStaleFound;
            this.hubStaleRemoved = hubStaleRemoved;
            this.details = details == null ? List.of() : details;
        }

        public boolean repairedAnything() {
            return staleRemoved > 0 || hubStaleRemoved > 0;
        }

        public String summary() {
            return "nodes=" + nodeEntries + " listeners=" + listenersScanned
                    + " bridgeListeners=" + distinctBridgeListeners
                    + " staleFound=" + staleFound + " staleRemoved=" + staleRemoved
                    + " hubStaleFound=" + hubStaleFound + " hubStaleRemoved=" + hubStaleRemoved;
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true")
                    .append(",\"supported\":").append(supported)
                    .append(",\"autoRepairEnabled\":").append(autoRepairEnabled())
                    .append(",\"profileId\":").append(Json.quote(profileId));
            if (reason != null) sb.append(",\"reason\":").append(Json.quote(reason));
            sb.append(",\"nodeEntries\":").append(nodeEntries)
                    .append(",\"listenersScanned\":").append(listenersScanned)
                    .append(",\"distinctBridgeListeners\":").append(distinctBridgeListeners)
                    .append(",\"staleFound\":").append(staleFound)
                    .append(",\"staleRemoved\":").append(staleRemoved)
                    .append(",\"hubStaleFound\":").append(hubStaleFound)
                    .append(",\"hubStaleRemoved\":").append(hubStaleRemoved)
                    .append(",\"details\":[");
            for (int i = 0; i < details.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(Json.quote(details.get(i)));
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /** System-property / env kill switch; defaults to enabled. */
    public static boolean autoRepairEnabled() {
        String v = System.getProperty(AUTO_REPAIR_PROPERTY);
        if (v == null) v = System.getenv(AUTO_REPAIR_ENV);
        if (v == null) return true;
        v = v.trim().toLowerCase();
        return !(v.equals("0") || v.equals("false") || v.equals("no") || v.equals("off"));
    }

    public static Report repair(ControllerHost host) {
        return inspect(host, true);
    }

    public static Report inspect(ControllerHost host) {
        return inspect(host, false);
    }

    public static Report inspect(ControllerHost host, boolean repair) {
        List<String> details = new ArrayList<>();
        String profileId = null;
        try {
            HostProfile profile = ReflectionRuntime.activeProfile();
            if (profile == null) {
                // No profile selected yet: resolve it from host facts (controller/HTTP thread).
                HostGate.Status gate = HostGate.inspect(host);
                profile = gate == null ? null : gate.profile;
            }
            profileId = profile == null ? null : profile.id();
            ClassLoader loader = host == null ? null : host.getClass().getClassLoader();
            Support s = support(host, loader, profileId);
            if (!s.ok) {
                return new Report(false, s.reason, profileId, 0, 0, 0, 0, 0, 0, 0, details);
            }

            Object mapObj = s.listenerMapField.get(null);
            if (!(mapObj instanceof Map<?, ?> map)) {
                return new Report(false, "listener map field is not a Map", profileId,
                        0, 0, 0, 0, 0, 0, 0, details);
            }

            int entries = 0;
            int scanned = 0;
            int found = 0;
            int removed = 0;
            IdentityHashMap<Object, Boolean> staleCache = new IdentityHashMap<>();
            IdentityHashMap<Object, Boolean> distinct = new IdentityHashMap<>();
            List<Object> staleNodes = new ArrayList<>();
            List<Object> staleListeners = new ArrayList<>();
            List<String> staleDetails = new ArrayList<>();
            synchronized (mapObj) {
                for (Object node : new ArrayList<>(map.keySet())) {
                    Object ev = map.get(node);
                    if (!(ev instanceof Iterable<?> it)) continue;
                    entries++;
                    List<Object> snapshot = new ArrayList<>();
                    for (Object l : it) {
                        snapshot.add(l);
                        scanned++;
                    }
                    for (Object listener : snapshot) {
                        if (!s.nodeListenerClass.isInstance(listener)) continue;
                        distinct.put(listener, Boolean.TRUE);
                        Boolean stale = staleCache.get(listener);
                        if (stale == null) {
                            stale = isStale(listener, s.nodeListenerBridgeField, s);
                            staleCache.put(listener, stale);
                        }
                        if (Boolean.TRUE.equals(stale)) {
                            found++;
                            staleNodes.add(node);
                            staleListeners.add(listener);
                            addDetail(staleDetails, "node", node, listener);
                        }
                    }
                }
                if (repair && !staleListeners.isEmpty()) {
                    for (int i = 0; i < staleListeners.size(); i++) {
                        Object node = staleNodes.get(i);
                        Object listener = staleListeners.get(i);
                        Object ev = map.get(node);
                        if (ev instanceof List<?>) {
                            @SuppressWarnings("unchecked")
                            List<Object> list = (List<Object>) ev;
                            if (list.remove(listener)) {
                                removed++;
                                if (list.isEmpty()) map.remove(node);
                            }
                        }
                    }
                }
            }

            int hubFound = 0;
            int hubRemoved = 0;
            List<String> hubDetails = new ArrayList<>();
            Object document = null;
            try {
                document = Symbols.findField(host, "mDocument");
            } catch (Throwable ignored) {
                document = null;
            }
            Field hubField = document == null ? null
                    : findUniqueFieldOfType(document.getClass(), s.hubClass);
            if (document != null && hubField != null && s.hubListenerClass != null
                    && s.hubListenerBridgeField != null) {
                try {
                    Object hub = hubField.get(document);
                    if (hub != null) {
                        List<Object[]> hubStale = new ArrayList<>();
                        for (Field f : hub.getClass().getDeclaredFields()) {
                            if (Modifier.isStatic(f.getModifiers())) continue;
                            if (!List.class.isAssignableFrom(f.getType())) continue;
                            f.setAccessible(true);
                            Object value = f.get(hub);
                            if (!(value instanceof List<?>)) continue;
                            @SuppressWarnings("unchecked")
                            List<Object> list = (List<Object>) value;
                            for (Object l : new ArrayList<>(list)) {
                                if (!s.hubListenerClass.isInstance(l)) continue;
                                if (isStale(l, s.hubListenerBridgeField, s)) {
                                    hubFound++;
                                    hubStale.add(new Object[]{list, l});
                                    addDetail(hubDetails, "hub", hub, l);
                                }
                            }
                        }
                        if (repair) {
                            for (Object[] pair : hubStale) {
                                @SuppressWarnings("unchecked")
                                List<Object> list = (List<Object>) pair[0];
                                if (list.remove(pair[1])) hubRemoved++;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // hub cleanup is best effort; never fail the model-listener scan
                }
            }

            for (String d : staleDetails) {
                if (details.size() >= MAX_DETAILS) break;
                details.add(d);
            }
            for (String d : hubDetails) {
                if (details.size() >= MAX_DETAILS) break;
                details.add(d);
            }
            return new Report(true, null, profileId, entries, scanned, distinct.size(),
                    found, removed, hubFound, hubRemoved, details);
        } catch (Throwable t) {
            return new Report(false, t.getClass().getSimpleName() + ": " + t.getMessage(),
                    profileId, 0, 0, 0, 0, 0, 0, 0, details);
        }
    }

    private static void addDetail(List<String> out, String kind, Object node, Object listener) {
        if (out.size() >= MAX_DETAILS) return;
        String nodeClass = node == null ? "null" : node.getClass().getName();
        String listenerClass = listener == null ? "null" : listener.getClass().getName();
        out.add(kind + ":" + nodeClass + "@" + Integer.toHexString(System.identityHashCode(node))
                + "<-" + listenerClass + "@" + Integer.toHexString(System.identityHashCode(listener)));
    }

    private static boolean isStale(Object listener, Field bridgeField, Support s) {
        try {
            Object cbf = bridgeField.get(listener);
            if (cbf == null) return false;
            Object connection = s.bridgeConnectionField.get(cbf);
            if (connection == null || !s.bridgeConnectionClass.isInstance(connection)) return false;
            Object loginState = s.connectionStateField.get(connection);
            return loginState == null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Structure resolution (cached per profile + class loader)
    // ------------------------------------------------------------------

    private static final class Support {
        final boolean ok;
        final String reason;
        final Field listenerMapField;
        final Class<?> nodeListenerClass;        // cbh (implements NFl)
        final Field nodeListenerBridgeField;     // cbh.vyf -> cbf
        final Class<?> bridgeConnectionClass;    // cbj
        final Field bridgeConnectionField;       // cbf.v3W -> iYP
        final Field connectionStateField;        // cbj.FMm -> cbf (null when disconnected)
        final Class<?> hubClass;                 // GJh
        final Class<?> hubListenerClass;         // cbg (implements maR)
        final Field hubListenerBridgeField;      // cbg.vyf -> cbf

        private Support(boolean ok, String reason, Field listenerMapField,
                        Class<?> nodeListenerClass, Field nodeListenerBridgeField,
                        Class<?> bridgeConnectionClass, Field bridgeConnectionField,
                        Field connectionStateField, Class<?> hubClass,
                        Class<?> hubListenerClass, Field hubListenerBridgeField) {
            this.ok = ok;
            this.reason = reason;
            this.listenerMapField = listenerMapField;
            this.nodeListenerClass = nodeListenerClass;
            this.nodeListenerBridgeField = nodeListenerBridgeField;
            this.bridgeConnectionClass = bridgeConnectionClass;
            this.bridgeConnectionField = bridgeConnectionField;
            this.connectionStateField = connectionStateField;
            this.hubClass = hubClass;
            this.hubListenerClass = hubListenerClass;
            this.hubListenerBridgeField = hubListenerBridgeField;
        }

        static Support unsupported(String reason) {
            return new Support(false, reason, null, null, null, null, null, null, null, null, null);
        }
    }

    private static volatile Support cachedSupport;
    private static volatile String cachedSupportProfile;
    private static volatile ClassLoader cachedSupportLoader;

    private static Support support(ControllerHost host, ClassLoader loader, String profileId) {
        Support cached = cachedSupport;
        if (cached != null && cachedSupportLoader == loader
                && (cachedSupportProfile == null ? profileId == null : cachedSupportProfile.equals(profileId))) {
            return cached;
        }
        synchronized (StaleListenerGuard.class) {
            cached = cachedSupport;
            if (cached != null && cachedSupportLoader == loader
                    && (cachedSupportProfile == null ? profileId == null : cachedSupportProfile.equals(profileId))) {
                return cached;
            }
            Support built = resolveSupport(loader);
            cachedSupport = built;
            cachedSupportProfile = profileId;
            cachedSupportLoader = loader;
            return built;
        }
    }

    private static Support resolveSupport(ClassLoader loader) {
        Class<?> nodeClass;
        try {
            nodeClass = ReflectionRuntime.classFor("zab", loader);
        } catch (Throwable t) {
            nodeClass = loadClass("com.bitwig.ramona.core.zab", loader);
        }
        if (nodeClass == null) {
            return Support.unsupported("model node class not found");
        }
        Field mapField = findStaticMapField(nodeClass);
        if (mapField == null) {
            return Support.unsupported("static model-listener map not found on " + nodeClass.getName());
        }
        Class<?> cbf = loadClass("cbf", loader);
        Class<?> cbh = loadClass("cbh", loader);
        Class<?> cbg = loadClass("cbg", loader);
        Class<?> cbj = loadClass("cbj", loader);
        Class<?> iyp = loadClass("com.bitwig.ramona.protocol.iYP", loader);
        if (cbf == null || cbh == null || cbj == null || iyp == null) {
            return Support.unsupported("ramona bridge classes (cbh/cbf/cbj/iYP) not found");
        }
        Field cbhBridge = findFieldOfType(cbh, cbf, true);
        Field cbfConnection = findFieldOfType(cbf, iyp, true);
        Field cbjState = findFieldOfType(cbj, cbf, true);
        if (cbhBridge == null || cbfConnection == null || cbjState == null) {
            return Support.unsupported("ramona bridge field layout not recognized");
        }
        Field cbgBridge = cbg == null ? null : findFieldOfType(cbg, cbf, true);

        Class<?> gjhClass = loadClass("com.bitwig.ramona.core.GJh", loader);
        return new Support(true, null, mapField, cbh, cbhBridge, cbj, cbfConnection, cbjState,
                gjhClass, cbg, cbgBridge);
    }

    private static Field findStaticMapField(Class<?> type) {
        Field found = null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (!Map.class.isAssignableFrom(f.getType())) continue;
                if (found != null) return null;
                f.setAccessible(true);
                found = f;
            }
        }
        return found;
    }

    /** Returns the single declared field of the exact type across the hierarchy, or null when absent/ambiguous. */
    private static Field findUniqueFieldOfType(Class<?> type, Class<?> fieldType) {
        if (type == null || fieldType == null) return null;
        Field found = null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType() != fieldType) continue;
                if (found != null) return null;
                f.setAccessible(true);
                found = f;
            }
        }
        return found;
    }

    private static Field findFieldOfType(Class<?> type, Class<?> fieldType, boolean exact) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                boolean match = exact ? f.getType() == fieldType : fieldType.isAssignableFrom(f.getType());
                if (!match) continue;
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        if (name == null || name.isEmpty()) return null;
        try {
            return Class.forName(name, false, loader != null ? loader : StaleListenerGuard.class.getClassLoader());
        } catch (Throwable ignored) {
            // fall through to alternate loaders
        }
        try {
            return Class.forName(name, false, StaleListenerGuard.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
