package dev.bitwigmcp.reflect;

import com.bitwig.extension.controller.api.ControllerHost;
import dev.bitwigmcp.Json;

import java.util.List;

/**
 * Selects the active {@link HostProfile} from the running host's version string
 * and API level, then verifies it structurally by probing whether every declared
 * class and operation is present.
 *
 * <p>No host-JAR hash is involved. A profile that matches the version but has
 * missing symbols degrades per-operation ({@code verified=false}); strict mode
 * ({@code -Ddrumsmcp.reflection.strict=true}) turns incomplete symbol coverage
 * into an unavailable gate.</p>
 */
public final class HostGate {
    private HostGate() {}

    public static final class Status {
        public final boolean available;
        /** True when every class and operation declared by the profile resolved. */
        public final boolean verified;
        public final boolean strict;
        public final String profileId;
        public final String hostProduct;
        public final String hostVersion;
        public final int apiVersion;
        public final String reason;
        public final List<String> missingSymbols;
        public final HostProfile profile;

        Status(boolean available, boolean verified, boolean strict,
               HostProfile profile, String hostProduct, String hostVersion, int apiVersion,
               String reason, List<String> missingSymbols) {
            this.available = available;
            this.verified = verified;
            this.strict = strict;
            this.profile = profile;
            this.profileId = profile == null ? null : profile.id();
            this.hostProduct = hostProduct;
            this.hostVersion = hostVersion;
            this.apiVersion = apiVersion;
            this.reason = reason;
            this.missingSymbols = missingSymbols == null ? List.of() : missingSymbols;
        }

        public String toGateJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true,\"available\":").append(available);
            sb.append(",\"verified\":").append(verified);
            sb.append(",\"symbolsComplete\":").append(verified);
            sb.append(",\"strict\":").append(strict);
            if (profileId != null) sb.append(",\"profileId\":").append(Json.quote(profileId));
            if (hostVersion != null) sb.append(",\"hostVersion\":").append(Json.quote(hostVersion));
            if (apiVersion > 0) sb.append(",\"apiVersion\":").append(apiVersion);
            sb.append(",\"missingSymbols\":").append(stringArray(missingSymbols));
            if (!available) {
                sb.append(",\"reason\":").append(Json.quote(reason == null ? "" : reason));
            }
            sb.append('}');
            return sb.toString();
        }

        public String toSummaryJson() {
            return "{\"available\":" + available
                    + ",\"verified\":" + verified
                    + ",\"strict\":" + strict
                    + ",\"profileId\":" + Json.quote(profileId)
                    + ",\"missingSymbols\":" + stringArray(missingSymbols)
                    + "}";
        }
    }

    public static Status inspect(ControllerHost host) {
        String product = "";
        String version = "";
        int apiVersion = 0;
        try {
            product = host.getHostProduct();
        } catch (Throwable ignored) {
            // host facts are best effort
        }
        try {
            version = host.getHostVersion();
        } catch (Throwable ignored) {
            // host facts are best effort
        }
        try {
            apiVersion = host.getHostApiVersion();
        } catch (Throwable ignored) {
            // host facts are best effort
        }
        boolean strict = ProfileRegistry.strictMode();
        ProfileRegistry.Selection selection = ProfileRegistry.select(product, version, apiVersion);
        if (selection.profile == null) {
            ReflectionRuntime.setActiveProfile(null);
            return new Status(false, false, strict, null,
                    product, version, apiVersion, selection.reason, List.of());
        }
        ReflectionRuntime.setActiveProfile(selection.profile);
        ClassLoader loader = host == null ? null : host.getClass().getClassLoader();
        ReflectionRuntime.SymbolProbe probe = ReflectionRuntime.probe(selection.profile, loader);
        boolean verified = probe.complete;
        if (strict && !verified) {
            String reason = "required reflection symbols missing: " + String.join(", ", probe.missing);
            return new Status(false, false, strict, selection.profile,
                    product, version, apiVersion, reason, probe.missing);
        }
        return new Status(true, verified, strict, selection.profile,
                product, version, apiVersion, null, probe.missing);
    }

    public static void require(ControllerHost host) {
        Status status = inspect(host);
        if (!status.available) {
            throw new ReflectionUnavailable(status.reason == null
                    ? "reflection unavailable for this host build" : status.reason);
        }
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
