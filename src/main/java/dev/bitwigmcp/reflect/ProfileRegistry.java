package dev.bitwigmcp.reflect;

import dev.bitwigmcp.MiniJson;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Loads host profiles from classpath resources under {@code /profiles/} plus any
 * extra locations supplied via {@code -Ddrumsmcp.reflection.profiles=...}.
 *
 * <p>Selection uses the host product/version string and API range. Symbol
 * presence is verified separately by {@link ReflectionRuntime#probe}.</p>
 */
public final class ProfileRegistry {
    private static final String INDEX_RESOURCE = "/profiles/index.txt";
    private static volatile List<HostProfile> cached;

    private ProfileRegistry() {}

    public static final class Selection {
        public final HostProfile profile;
        public final List<HostProfile> applicable;
        public final String reason;

        Selection(HostProfile profile, List<HostProfile> applicable, String reason) {
            this.profile = profile;
            this.applicable = applicable;
            this.reason = reason;
        }
    }

    public static List<HostProfile> profiles() {
        List<HostProfile> p = cached;
        if (p != null) return p;
        synchronized (ProfileRegistry.class) {
            if (cached == null) cached = loadAll();
            return cached;
        }
    }

    /** Clears the cache; intended for tests and profile reload tooling. */
    public static synchronized void reload() {
        cached = null;
        ReflectionRuntime.setActiveProfile(null);
        ReflectionRuntime.resetCaches();
    }

    public static HostProfile defaultProfile() {
        List<HostProfile> all = profiles();
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * In strict mode missing required symbols make the gate unavailable rather
     * than degrading per-operation.
     */
    public static boolean strictMode() {
        String prop = System.getProperty("drumsmcp.reflection.strict");
        if (prop != null) return Boolean.parseBoolean(prop);
        String env = System.getenv("DRUMSMCP_REFLECTION_STRICT");
        return env != null && Boolean.parseBoolean(env);
    }

    /**
     * Selects the profile matching the detected host version string and API range.
     * An exact version match wins over a prefix match (for example {@code 5.2.1}
     * vs {@code 5.2}).
     */
    public static Selection select(String product, String hostVersion, int apiVersion) {
        List<HostProfile> applicable = new ArrayList<>();
        for (HostProfile p : profiles()) {
            if (p.matchesHost(product, hostVersion, apiVersion)) applicable.add(p);
        }
        HostProfile exact = null;
        for (HostProfile p : applicable) {
            if (p.exactVersionMatch(hostVersion)) {
                exact = p;
                break;
            }
        }
        HostProfile chosen = exact != null ? exact : (applicable.isEmpty() ? null : applicable.get(0));
        if (chosen != null) {
            return new Selection(chosen, applicable, null);
        }
        StringBuilder known = new StringBuilder();
        for (HostProfile p : profiles()) {
            if (known.length() > 0) known.append(", ");
            known.append(p.id()).append(' ').append(p.hostVersions())
                    .append(" api ").append(p.apiVersionMin()).append("..").append(p.apiVersionMax());
        }
        String reason = "no reflection profile matches " + (product == null ? "unknown host" : product)
                + " version " + (hostVersion == null ? "?" : hostVersion)
                + " (api " + apiVersion + ")"
                + (known.length() == 0 ? "; no profiles loaded" : "; known profiles: " + known);
        return new Selection(null, applicable, reason);
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private static List<HostProfile> loadAll() {
        List<HostProfile> out = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        List<String> locations = new ArrayList<>(readIndex());
        String extra = System.getProperty("drumsmcp.reflection.profiles", "");
        for (String s : extra.split(",")) {
            if (!s.isBlank()) locations.add(s.trim());
        }
        for (String loc : locations) {
            try {
                String text = readLocation(loc);
                if (text == null || text.isBlank()) continue;
                Object parsed = MiniJson.parse(text);
                List<Object> nodes = new ArrayList<>();
                if (parsed instanceof List<?> list) {
                    nodes.addAll(list);
                } else if (parsed instanceof java.util.Map<?, ?> map
                        && map.containsKey("profiles") && map.get("profiles") instanceof List<?> list) {
                    nodes.addAll(list);
                } else {
                    nodes.add(parsed);
                }
                for (Object node : nodes) {
                    HostProfile profile = HostProfile.parse(node);
                    if (seenIds.add(profile.id())) out.add(profile);
                }
            } catch (Throwable t) {
                System.err.println("BitwigMCP reflection: failed to load profile " + loc + ": " + t);
            }
        }
        return List.copyOf(out);
    }

    private static List<String> readIndex() {
        List<String> out = new ArrayList<>();
        InputStream in = ProfileRegistry.class.getResourceAsStream(INDEX_RESOURCE);
        if (in == null) return out;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                out.add(s);
            }
        } catch (Exception e) {
            System.err.println("BitwigMCP reflection: failed to read profile index: " + e);
        }
        return out;
    }

    private static String readLocation(String location) throws Exception {
        String loc = location.trim();
        if (loc.startsWith("file:")) {
            return Files.readString(Paths.get(loc.substring("file:".length())), StandardCharsets.UTF_8);
        }
        if (loc.startsWith("classpath:")) {
            loc = loc.substring("classpath:".length());
            InputStream in = ProfileRegistry.class.getResourceAsStream(loc);
            if (in == null) throw new IllegalArgumentException("classpath resource not found: " + loc);
            try (in) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path file = Paths.get(loc);
        if (Files.isRegularFile(file)) {
            return Files.readString(file, StandardCharsets.UTF_8);
        }
        if (loc.startsWith("/")) {
            InputStream in = ProfileRegistry.class.getResourceAsStream(loc);
            if (in == null) throw new IllegalArgumentException("classpath resource not found: " + loc);
            try (in) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        InputStream in = ProfileRegistry.class.getResourceAsStream("/" + loc);
        if (in == null) throw new IllegalArgumentException("profile not found: " + loc);
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
