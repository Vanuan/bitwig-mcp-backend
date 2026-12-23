package dev.drumsmcp;

import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ControllerHost;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Narrow Bitwig 5.2 in-process reflection access for audio events.
 *
 * Bitwig 5.2's public extension API has no audio-event editing surface. This class
 * reaches the same obfuscated model objects that Bitwig's own actions use:
 *
 *   document (CtZ) -> audio clip (VFo / rsV) -> clip content (QiB)
 *   -> content objects (KFJ) -> audio events (qan) -> content timeline (Wvq / dFY)
 *
 * The tempo path deliberately mirrors Bitwig's "Set Event Tempo" operation:
 *   B1h.vyf(List events, KFJ content, double tempo, boolean keepEnd)
 * inside Bitwig's own Eke/duX undo transaction.
 *
 * Other fields use the model's own public/protected setters on qan/Wvq inside the
 * same Eke transaction, so Bitwig records one undo step and keeps its own listeners
 * and clip layout in sync.
 *
 * These are obfuscated internal classes and are hardware/version specific, so
 * every call is gated on the exact loaded host JAR SHA-256. If Bitwig changes,
 * the endpoints fail closed instead of guessing.
 */
final class AudioEventReflection {
    static final String EXPECTED_HOST_JAR_SHA256 =
            "88a12c51cf7e93f3c7121d4a438fb0e4525c329147e182cc63a4462bc7862647";
    static final String TEMPO_UNDO_LABEL = "Set Event Tempo";
    static final String EDIT_UNDO_LABEL = "Edit Audio Event";

    private static volatile String cachedGateError;

    static final class Result {
        final int status;
        final String body;

        Result(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final class GateException extends Exception {
        GateException(String message) {
            super(message);
        }
    }

    private static final class EventRef {
        final int index;
        final Object content;
        final Object event;

        EventRef(int index, Object content, Object event) {
            this.index = index;
            this.content = content;
            this.event = event;
        }
    }

    static final class Target {
        final ClipLauncherSlot slot;
        final Clip arrangerClip;
        final boolean arrangerSelected;
        final Object arrangerTrackTarget;
        final int arrangerClipIndex;

        Target(ClipLauncherSlot slot, Clip arrangerClip, boolean arrangerSelected,
               Object arrangerTrackTarget, int arrangerClipIndex) {
            this.slot = slot;
            this.arrangerClip = arrangerClip;
            this.arrangerSelected = arrangerSelected;
            this.arrangerTrackTarget = arrangerTrackTarget;
            this.arrangerClipIndex = arrangerClipIndex;
        }
    }

    static final class TrackRef {
        final int index;
        final String name;
        final Object target;

        TrackRef(int index, String name, Object target) {
            this.index = index;
            this.name = name;
            this.target = target;
        }
    }

    private static final class Patch {
        boolean hasTempo;
        double tempo = Double.NaN;
        boolean keepEnd = true;
        String mode;
        Boolean reverse;
        Double startBeat;
        Double lengthBeats;
        Double contentStartBeat;
        Double sampleStopTime;
        Double sampleStopFadeTime;
        Double fadeInTime;
        Double fadeOutTime;
        String fadeInShape;
        String fadeOutShape;
        Double fadeInCenterGain;
        Double fadeOutCenterGain;
        Double fadeInCurveExponent;
        Double fadeOutCurveExponent;
        Double repeatCrossfade;
        Boolean preserveFormants;
        Boolean previewOnsets;
        String preserveTransientsMode;
        String transientRate;
        String warpGrainSize;
        String warpTailMode;
        Double onsetThreshold;
        Integer formantEnvelopeResolution;
        Double gainDb;
        Double transpose;
        Double pan;

        boolean hasAny() {
            return hasTempo || mode != null || reverse != null || startBeat != null
                    || lengthBeats != null || contentStartBeat != null
                    || sampleStopTime != null || sampleStopFadeTime != null
                    || fadeInTime != null || fadeOutTime != null
                    || fadeInShape != null || fadeOutShape != null
                    || fadeInCenterGain != null || fadeOutCenterGain != null
                    || fadeInCurveExponent != null || fadeOutCurveExponent != null
                    || repeatCrossfade != null || preserveFormants != null
                    || previewOnsets != null || preserveTransientsMode != null
                    || transientRate != null || warpGrainSize != null
                    || warpTailMode != null || onsetThreshold != null
                    || formantEnvelopeResolution != null
                    || gainDb != null || transpose != null || pan != null;
        }
    }

    private AudioEventReflection() {}

    static void runOnDocumentThread(Runnable runnable) throws Exception {
        Class<?> gfiClass = Class.forName("com.bitwig.flt.app.GFi");
        Object app = gfiClass.getMethod("ZUz").invoke(null);
        Method isEdt = gfiClass.getMethod("isEventDispatchThread");
        if (Boolean.TRUE.equals(isEdt.invoke(app))) {
            runnable.run();
            return;
        }
        Method async = gfiClass.getMethod("asyncExec", Runnable.class);
        async.invoke(app, runnable);
    }

    static Result executeTempo(
            ControllerHost host,
            Target target,
            boolean apply,
            double tempo,
            boolean keepEnd,
            Map<String, Object> req) {
        try {
            checkGate(host);
            ClipContext ctx = resolveClip(host, target);
            if (ctx.error != null) return ctx.error;

            boolean arranger = target.arrangerSelected || target.arrangerClipIndex >= 0;
            String clipClass = ctx.clip.getClass().getName();
            List<Map<String, Object>> before = readEvents(ctx.clip);
            Result guard = checkGuards(req, ctx, before);
            if (guard != null) return guard;
            List<EventRef> refs = eventRefs(ctx.clip);
            if (refs.isEmpty()) {
                return fail(404, "no_events", "the target audio clip has no audio events");
            }
            int eventIndex = intField(req, "eventIndex", -1);
            boolean allEvents = boolField(req, "allEvents", false);
            if (eventIndex >= refs.size()) {
                return fail(404, "event_not_found", "eventIndex " + eventIndex
                        + " is out of range for " + refs.size() + " audio event(s)");
            }
            if (apply && refs.size() > 1 && eventIndex < 0 && !allEvents) {
                return fail(409, "multi_event_clip", "clip has " + refs.size()
                        + " audio events; pass eventIndex or allEvents=true");
            }
            List<Integer> selected = new ArrayList<>();
            for (EventRef ref : refs) {
                if (eventIndex < 0 || eventIndex == ref.index) selected.add(ref.index);
            }
            if (!apply) {
                return new Result(200, response(true, arranger, clipClass, apply, tempo, keepEnd,
                        null, before, before, false));
            }
            if (!(tempo >= 20.0 && tempo <= 9999.0)) {
                return fail(400, "bad_request", "tempo must be in 20..9999");
            }
            if (hasMultiWarpCollapse(before, selected) && !boolField(req, "allowWarpCollapse", false)) {
                return fail(409, "warp_points_collapse",
                        "Set Event Tempo rewrites a multi-marker warp map into a linear two-anchor map; pass allowWarpCollapse=true to confirm");
            }

            ClassLoader loader = ctx.document.getClass().getClassLoader();
            Class<?> ekeClass = Class.forName("com.bitwig.ramona.core.Eke", false, loader);
            Class<?> zabClass = Class.forName("com.bitwig.ramona.core.zab", false, loader);
            Class<?> e1rClass = Class.forName("e1r", false, loader);
            Class<?> bnpClass = Class.forName("bNp", false, loader);
            Class<?> b1hClass = Class.forName("B1h", false, loader);
            Class<?> kfjClass = Class.forName("KFJ", false, loader);
            if (!zabClass.isInstance(ctx.document)) {
                return fail(501, "reflection_unavailable", "document is not a ramona zab context");
            }

            // bNp(e1r) is Bitwig's empty Eke listener used by the clip operation.
            Constructor<?> ctor = bnpClass.getDeclaredConstructor(e1rClass);
            ctor.setAccessible(true);
            Object eke = ctor.newInstance((Object) null);
            Method start = ekeClass.getMethod("vyf", zabClass, String.class);
            Method commit = ekeClass.getMethod("v3W");

            // CtZ.idt() is what lC2/e1r call before starting the change gesture.
            callOptional(ctx.document, "idt");

            boolean started = Boolean.TRUE.equals(start.invoke(eke, ctx.document, TEMPO_UNDO_LABEL));
            if (!started) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }

            Method b1hApply = b1hClass.getMethod("vyf", List.class, kfjClass, double.class, boolean.class);
            boolean committed = false;
            try {
                for (EventRef ref : refs) {
                    if (eventIndex >= 0 && ref.index != eventIndex) continue;
                    if (!kfjClass.isInstance(ref.content)) {
                        return fail(501, "reflection_unavailable", "unexpected clip content class: " + ref.content.getClass().getName());
                    }
                    b1hApply.invoke(null, List.of(ref.event), ref.content, tempo, keepEnd);
                }
            } catch (Throwable t) {
                try {
                    commit.invoke(eke);
                } catch (Throwable ignored) {
                    // best effort to leave the undo stack consistent
                }
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = Boolean.TRUE.equals(commit.invoke(eke));

            List<Map<String, Object>> after = readEvents(ctx.clip);
            boolean verified = isTempoVerified(after, selected, tempo);
            return new Result(200, response(true, arranger, clipClass, apply, tempo, keepEnd,
                    new Object[] {TEMPO_UNDO_LABEL, started, committed}, before, after, verified));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static Result executeEvents(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            Patch patch = parsePatch(req);
            int eventIndex = intField(req, "eventIndex", -1);
            boolean allEvents = boolField(req, "allEvents", false);
            String label = stringField(req, "label", patch.hasTempo && !hasOtherEdits(patch)
                    ? TEMPO_UNDO_LABEL : EDIT_UNDO_LABEL);
            if (label == null || label.trim().isEmpty()) label = EDIT_UNDO_LABEL;

            ClipContext ctx = resolveClip(host, target);
            if (ctx.error != null) return ctx.error;

            boolean arranger = target.arrangerSelected || target.arrangerClipIndex >= 0;
            String clipClass = ctx.clip.getClass().getName();
            List<Map<String, Object>> before = readEvents(ctx.clip);
            Result guard = checkGuards(req, ctx, before);
            if (guard != null) return guard;
            List<EventRef> refs = eventRefs(ctx.clip);
            if (refs.isEmpty()) {
                return fail(404, "no_events", "the target audio clip has no audio events");
            }
            if (eventIndex >= refs.size()) {
                return fail(404, "event_not_found", "eventIndex " + eventIndex
                        + " is out of range for " + refs.size() + " audio event(s)");
            }
            if (apply && refs.size() > 1 && eventIndex < 0 && !allEvents) {
                return fail(409, "multi_event_clip", "clip has " + refs.size()
                        + " audio events; pass eventIndex or allEvents=true");
            }
            List<Integer> selected = new ArrayList<>();
            for (EventRef ref : refs) {
                if (eventIndex < 0 || eventIndex == ref.index) selected.add(ref.index);
            }
            if (!apply) {
                List<Map<String, Object>> warnings = modeWarnings(before, selected, patch, false);
                return new Result(200, eventsResponse(true, arranger, clipClass, apply, label, selected,
                        patch, null, before, before, false, warnings));
            }
            if (!patch.hasAny()) {
                return fail(400, "bad_request", "no editable audio-event fields were provided");
            }
            if (patch.hasTempo && !(patch.tempo >= 20.0 && patch.tempo <= 9999.0)) {
                return fail(400, "bad_request", "tempo must be in 20..9999");
            }
            if (patch.lengthBeats != null && !(patch.lengthBeats > 0.0)) {
                return fail(400, "bad_request", "lengthBeats must be > 0");
            }
            if (patch.hasTempo && (patch.lengthBeats != null || patch.contentStartBeat != null)) {
                return fail(400, "bad_request",
                        "tempo cannot be combined with lengthBeats or contentStartBeat: Set Event Tempo recalculates event timing; apply them in separate requests");
            }
            if (patch.hasTempo && "RAW".equalsIgnoreCase(patch.mode)) {
                return fail(400, "bad_request", "tempo and mode=RAW conflict: Set Event Tempo converts RAW events to a stretch mode");
            }
            Result bounds = validatePatchBounds(patch, before, selected);
            if (bounds != null) return bounds;
            Result curveGuard = checkCurveGuard(req, before, selected, patch);
            if (curveGuard != null) return curveGuard;
            if (patch.hasTempo && hasMultiWarpCollapse(before, selected)
                    && !boolField(req, "allowWarpCollapse", false)) {
                return fail(409, "warp_points_collapse",
                        "Set Event Tempo rewrites a multi-marker warp map into a linear two-anchor map; pass allowWarpCollapse=true to confirm");
            }

            ClassLoader loader = ctx.document.getClass().getClassLoader();
            Class<?> ekeClass = Class.forName("com.bitwig.ramona.core.Eke", false, loader);
            Class<?> zabClass = Class.forName("com.bitwig.ramona.core.zab", false, loader);
            Class<?> e1rClass = Class.forName("e1r", false, loader);
            Class<?> bnpClass = Class.forName("bNp", false, loader);
            Class<?> b1hClass = Class.forName("B1h", false, loader);
            Class<?> kfjClass = Class.forName("KFJ", false, loader);
            if (!zabClass.isInstance(ctx.document)) {
                return fail(501, "reflection_unavailable", "document is not a ramona zab context");
            }

            // Resolve enums before starting the transaction so unknown names fail cleanly.
            Object modeEnum = patch.mode == null ? null : enumValue(loader, "xNw", patch.mode);
            Object fadeInShape = patch.fadeInShape == null ? null : enumValue(loader, "tMn", patch.fadeInShape);
            Object fadeOutShape = patch.fadeOutShape == null ? null : enumValue(loader, "tMn", patch.fadeOutShape);
            Object preserveTransients = patch.preserveTransientsMode == null
                    ? null : enumValue(loader, "LPO", patch.preserveTransientsMode);
            Object transientRate = patch.transientRate == null ? null : enumValue(loader, "Zco", patch.transientRate);
            Object warpGrainSize = patch.warpGrainSize == null ? null : enumValue(loader, "j1w", patch.warpGrainSize);
            Object warpTailMode = patch.warpTailMode == null ? null : enumValue(loader, "FhA", patch.warpTailMode);

            Constructor<?> ctor = bnpClass.getDeclaredConstructor(e1rClass);
            ctor.setAccessible(true);
            Object eke = ctor.newInstance((Object) null);
            Method start = ekeClass.getMethod("vyf", zabClass, String.class);
            Method commit = ekeClass.getMethod("v3W");

            callOptional(ctx.document, "idt");
            boolean started = Boolean.TRUE.equals(start.invoke(eke, ctx.document, label));
            if (!started) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }

            if (patch.hasTempo) {
                for (EventRef ref : refs) {
                    if (!selected.contains(ref.index)) continue;
                    if (!kfjClass.isInstance(ref.content)) {
                        return fail(501, "reflection_unavailable", "unexpected clip content class: " + ref.content.getClass().getName());
                    }
                }
            }

            Method b1hApply = b1hClass.getMethod("vyf", List.class, kfjClass, double.class, boolean.class);
            boolean committed = false;
            try {
                for (EventRef ref : refs) {
                    if (eventIndex >= 0 && ref.index != eventIndex) continue;
                    applyEventPatch(ref.event, ref.content, patch, modeEnum, fadeInShape, fadeOutShape,
                            preserveTransients, transientRate, warpGrainSize, warpTailMode, b1hApply);
                }
            } catch (Throwable t) {
                try {
                    commit.invoke(eke);
                } catch (Throwable ignored) {
                    // best effort to leave the undo stack consistent
                }
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = Boolean.TRUE.equals(commit.invoke(eke));

            List<Map<String, Object>> after = readEvents(ctx.clip);
            boolean verified = verifyPatch(after, selected, patch);
            List<Map<String, Object>> warnings = modeWarnings(after, selected, patch, true);
            return new Result(200, eventsResponse(true, arranger, clipClass, apply, label, selected, patch,
                    new Object[] {label, started, committed}, before, after, verified, warnings));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static final class ContainerPatch {
        Double startBeat;
        Double lengthBeats;
        Double endBeat;
        Double playStart;
        Double playStop;
        Double loopStart;
        Double loopLength;
        Boolean loopEnabled;
        String name;
        boolean hasName;
        boolean allowOverlap;

        boolean hasAny() {
            return startBeat != null || lengthBeats != null || endBeat != null
                    || playStart != null || playStop != null
                    || loopStart != null || loopLength != null
                    || loopEnabled != null || hasName;
        }
    }

    private static ContainerPatch parseContainerPatch(Map<String, Object> req) {
        ContainerPatch p = new ContainerPatch();
        if (has(req, "startBeat")) p.startBeat = doubleFieldOrNull(req, "startBeat");
        if (has(req, "lengthBeats")) p.lengthBeats = doubleFieldOrNull(req, "lengthBeats");
        if (has(req, "endBeat")) p.endBeat = doubleFieldOrNull(req, "endBeat");
        if (has(req, "playStart")) p.playStart = doubleFieldOrNull(req, "playStart");
        if (has(req, "playStop")) p.playStop = doubleFieldOrNull(req, "playStop");
        if (has(req, "loopStart")) p.loopStart = doubleFieldOrNull(req, "loopStart");
        if (has(req, "loopLength")) p.loopLength = doubleFieldOrNull(req, "loopLength");
        if (has(req, "loopEnabled")) p.loopEnabled = boolFieldOrNull(req, "loopEnabled");
        if (has(req, "name")) {
            p.hasName = true;
            p.name = stringField(req, "name", "");
        }
        p.allowOverlap = boolField(req, "allowOverlap", false);
        return p;
    }

    private static void validateContainerPatch(ContainerPatch p) {
        if (p.startBeat != null && (!Double.isFinite(p.startBeat) || p.startBeat < 0.0)) {
            throw new IllegalArgumentException("startBeat must be a finite number >= 0");
        }
        if (p.lengthBeats != null && (!Double.isFinite(p.lengthBeats) || p.lengthBeats <= 0.0)) {
            throw new IllegalArgumentException("lengthBeats must be a finite number > 0");
        }
        if (p.endBeat != null && (!Double.isFinite(p.endBeat) || p.endBeat <= 0.0)) {
            throw new IllegalArgumentException("endBeat must be a finite number > 0");
        }
        if (p.lengthBeats != null && p.endBeat != null) {
            throw new IllegalArgumentException("lengthBeats and endBeat are mutually exclusive");
        }
        if (p.playStart != null && (!Double.isFinite(p.playStart) || p.playStart < 0.0)) {
            throw new IllegalArgumentException("playStart must be a finite number >= 0");
        }
        if (p.playStop != null && (!Double.isFinite(p.playStop) || p.playStop <= 0.0)) {
            throw new IllegalArgumentException("playStop must be a finite number > 0");
        }
        if (p.loopStart != null && (!Double.isFinite(p.loopStart) || p.loopStart < 0.0)) {
            throw new IllegalArgumentException("loopStart must be a finite number >= 0");
        }
        if (p.loopLength != null && (!Double.isFinite(p.loopLength) || p.loopLength <= 0.0)) {
            throw new IllegalArgumentException("loopLength must be a finite number > 0");
        }
    }

    private static Map<String, Object> readContainer(Object clip) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("clipClass", clip.getClass().getSimpleName());
        boolean audio = callOptional(clip, "d3I") != null;
        row.put("audio", audio);
        String name = clipName(clip);
        double startBeat = finiteOr(callOptional(clip, "nCr"), Double.NaN);
        double endBeat = finiteOr(callOptional(clip, "Rlz"), Double.NaN);
        double lengthBeats = finiteOr(callOptional(clip, "JZG"), Double.NaN);
        double playStart = finiteOr(callOptional(clip, "vPP"), Double.NaN);
        double playStop = finiteOr(callOptional(clip, "Vk"), Double.NaN);
        double loopStart = Double.NaN;
        double loopEnd = Double.NaN;
        double loopLength = Double.NaN;
        Boolean loopEnabled = null;
        try {
            Object loop = clipLoopRegion(clip);
            loopStart = finiteOr(callOptional(loop, "nCr"), Double.NaN);
            loopEnd = finiteOr(callOptional(loop, "Rlz"), Double.NaN);
            loopLength = finiteOr(callOptional(loop, "JZG"), Double.NaN);
            loopEnabled = Boolean.TRUE.equals(callOptional(clipIon(clip), "mvt"));
        } catch (Throwable ignored) {
            // best effort for non-standard clip classes
        }
        String sampleName = "";
        String displayName = name;
        Integer eventCount = null;
        Object tempo = null;
        Object mode = null;
        Object warpPoints = null;
        if (audio) {
            try {
                List<Map<String, Object>> events = readEvents(clip);
                eventCount = events.size();
                if (!events.isEmpty()) {
                    Map<String, Object> first = events.get(0);
                    Object sn = first.get("sampleName");
                    sampleName = sn == null ? "" : String.valueOf(sn);
                    tempo = first.get("tempo");
                    mode = first.get("mode");
                    warpPoints = first.get("warpPoints");
                }
            } catch (Throwable ignored) {
                // best effort
            }
        }
        if (displayName == null || displayName.isBlank()) displayName = sampleName;
        row.put("name", name);
        row.put("sampleName", sampleName);
        row.put("displayName", displayName);
        row.put("startBeat", startBeat);
        row.put("endBeat", endBeat);
        row.put("lengthBeats", lengthBeats);
        row.put("playStartBeat", playStart);
        row.put("playStopBeat", playStop);
        row.put("loopStartBeat", loopStart);
        row.put("loopEndBeat", loopEnd);
        row.put("loopLengthBeats", loopLength);
        row.put("loopEnabled", loopEnabled);
        if (audio) {
            row.put("eventCount", eventCount);
            row.put("tempo", tempo);
            row.put("mode", mode);
            row.put("warpPoints", warpPoints);
        }
        return row;
    }

    private static Result checkOverlap(Target target, Object self, double newStart, double newEnd) throws Exception {
        if (target.arrangerClipIndex < 0 || target.arrangerTrackTarget == null) return null;
        List<Object> siblings = arrangerClipsForTrack(target.arrangerTrackTarget);
        List<String> hits = new ArrayList<>();
        for (int i = 0; i < siblings.size(); i++) {
            Object sibling = siblings.get(i);
            if (sibling == self) continue;
            double sStart = finiteOr(callOptional(sibling, "nCr"), Double.NaN);
            double sEnd = finiteOr(callOptional(sibling, "Rlz"), Double.NaN);
            if (!Double.isFinite(sStart) || !Double.isFinite(sEnd)) continue;
            if (newStart < sEnd - 1e-6 && newEnd > sStart + 1e-6) {
                hits.add("clipIndex " + i + " (" + clipName(sibling) + ") ["
                        + sStart + ", " + sEnd + "]");
            }
        }
        if (!hits.isEmpty()) {
            return fail(409, "clip_overlap",
                    "target range [" + newStart + ", " + newEnd + "] overlaps sibling clip(s): "
                            + String.join(", ", hits) + "; pass allowOverlap=true to override");
        }
        return null;
    }

    private static Map<String, Object> containerWarning(String field, Object requested, Object actual) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("code", "field_not_applied");
        w.put("field", field);
        w.put("requested", requested);
        w.put("actual", actual);
        if ("playStop".equals(field)) {
            w.put("hint", "Bitwig couples playStop to loopEnd while loopEnabled=true; do not retry unless setting loopEnabled=false");
        }
        return w;
    }

    private static int refreshedClipIndex(Target target, Object clip) {
        if (target.arrangerClipIndex < 0 || target.arrangerTrackTarget == null) {
            return target.arrangerClipIndex;
        }
        try {
            List<Object> siblings = arrangerClipsForTrack(target.arrangerTrackTarget);
            for (int i = 0; i < siblings.size(); i++) {
                if (siblings.get(i) == clip) return i;
            }
        } catch (Throwable ignored) {
            // keep original
        }
        return target.arrangerClipIndex;
    }

    private static String targetKind(Target target) {
        if (target.arrangerSelected) return "arranger_cursor";
        if (target.arrangerClipIndex >= 0) return "arranger_clip";
        return "launcher";
    }

    private static String containerReadResponse(Target target, int clipIndex, Map<String, Object> clip,
                                                List<Map<String, Object>> warnings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("ok", true);
        root.put("target", targetKind(target));
        root.put("clipIndex", clipIndex);
        root.put("clipClass", clip.get("clipClass"));
        root.put("clip", clip);
        root.put("warnings", warnings == null ? List.of() : warnings);
        return jsonValue(root);
    }

    private static String containerResponse(
            Target target, int clipIndex, int previousClipIndex, String clipClass,
            boolean apply, String label, Object[] undo,
            Map<String, Object> before, Map<String, Object> after,
            boolean verified, List<Map<String, Object>> warnings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("ok", true);
        root.put("target", targetKind(target));
        root.put("clipClass", clipClass);
        root.put("apply", apply);
        root.put("clipIndex", clipIndex);
        root.put("previousClipIndex", previousClipIndex);
        if (apply) {
            if (undo != null) {
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("label", undo[0]);
                u.put("started", undo[1]);
                u.put("committed", undo[2]);
                root.put("undo", u);
            }
            root.put("verified", verified);
            root.put("warnings", warnings == null ? List.of() : warnings);
        }
        root.put("before", before);
        if (apply) root.put("after", after);
        return jsonValue(root);
    }

    static Result readContainer(ControllerHost host, Target target) {
        try {
            checkGate(host);
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);
            Map<String, Object> clip = readContainer(ctx.clip);
            int idx = refreshedClipIndex(target, ctx.clip);
            return new Result(200, containerReadResponse(target, idx, clip, List.of()));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static Result executeContainer(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            ContainerPatch patch = parseContainerPatch(req);
            validateContainerPatch(patch);
            String label = stringField(req, "label", "Edit Clip Container");
            if (label == null || label.trim().isEmpty()) label = "Edit Clip Container";

            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            List<Map<String, Object>> events = List.of();
            if (Boolean.TRUE.equals(before.get("audio"))) {
                try {
                    events = readEvents(ctx.clip);
                } catch (Throwable ignored) {
                    // guards that need events will fail if requested
                }
            }
            Result guard = checkGuards(req, ctx, events);
            if (guard != null) return guard;

            if (!apply) {
                int idx = refreshedClipIndex(target, ctx.clip);
                return new Result(200, containerResponse(target, idx, idx,
                        String.valueOf(before.get("clipClass")), false, label, null,
                        before, before, false, List.of()));
            }
            if (!patch.hasAny()) {
                return fail(400, "bad_request", "no editable clip-container fields were provided");
            }

            double currentStart = finiteOr(before.get("startBeat"), Double.NaN);
            double currentLength = finiteOr(before.get("lengthBeats"), Double.NaN);
            double currentEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(currentStart) || !Double.isFinite(currentLength)
                    || !(currentLength > 0.0)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }
            double newStart = patch.startBeat != null ? patch.startBeat : currentStart;
            double newEnd;
            if (patch.endBeat != null) {
                newEnd = patch.endBeat;
            } else if (patch.lengthBeats != null) {
                newEnd = newStart + patch.lengthBeats;
            } else if (patch.startBeat != null) {
                newEnd = newStart + currentLength;
            } else {
                newEnd = currentEnd;
            }
            double newLength = newEnd - newStart;
            if (!(newLength > 0.0)) {
                return fail(400, "bad_request", "effective clip length must be > 0");
            }
            boolean moves = patch.startBeat != null || patch.lengthBeats != null || patch.endBeat != null;
            if (moves && !patch.allowOverlap) {
                Result overlap = checkOverlap(target, ctx.clip, newStart, newEnd);
                if (overlap != null) return overlap;
            }

            ClassLoader loader = ctx.document.getClass().getClassLoader();
            Class<?> ekeClass = Class.forName("com.bitwig.ramona.core.Eke", false, loader);
            Class<?> zabClass = Class.forName("com.bitwig.ramona.core.zab", false, loader);
            Class<?> e1rClass = Class.forName("e1r", false, loader);
            Class<?> bnpClass = Class.forName("bNp", false, loader);
            if (!zabClass.isInstance(ctx.document)) {
                return fail(501, "reflection_unavailable", "document is not a ramona zab context");
            }
            Constructor<?> ctor = bnpClass.getDeclaredConstructor(e1rClass);
            ctor.setAccessible(true);
            Object eke = ctor.newInstance((Object) null);
            Method start = ekeClass.getMethod("vyf", zabClass, String.class);
            Method commit = ekeClass.getMethod("v3W");

            callOptional(ctx.document, "idt");
            boolean started = Boolean.TRUE.equals(start.invoke(eke, ctx.document, label));
            if (!started) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }

            boolean committed = false;
            try {
                Object ion = clipIon(ctx.clip);
                Object loop = call(ion, "GgA");
                if (patch.hasName && patch.name != null
                        && !patch.name.equals(String.valueOf(before.get("name")))) {
                    call(ctx.clip, "gEc", patch.name);
                }
                // Loop region first, then play markers/loop toggle (changing play bounds
                // re-derives the clip's timeline length in Bitwig), then explicit
                // timeline move/resize so caller-supplied startBeat/lengthBeats win.
                if (patch.loopStart != null) call(loop, "FMm", patch.loopStart);
                if (patch.loopLength != null) call(loop, "Jfu", patch.loopLength);

                boolean currentLoop = Boolean.TRUE.equals(callOptional(ion, "mvt"));
                boolean desiredLoop = patch.loopEnabled != null ? patch.loopEnabled : currentLoop;
                boolean tempDisable = patch.playStop != null && desiredLoop;
                if (tempDisable) call(ion, "vyf", false);
                if (patch.playStart != null) {
                    Object marker = call(ion, "KIJ");
                    call(marker, "FMm", patch.playStart);
                }
                if (patch.playStop != null) {
                    Object marker = call(ion, "Ii2");
                    call(marker, "FMm", patch.playStop);
                }
                if (patch.loopEnabled != null) call(ion, "vyf", patch.loopEnabled);
                else if (tempDisable) call(ion, "vyf", currentLoop);

                if (Math.abs(newStart - currentStart) > 1e-9) {
                    call(ctx.clip, "FMm", newStart);
                }
                if (Math.abs(newLength - currentLength) > 1e-9) {
                    call(ctx.clip, "Jfu", newLength);
                }
            } catch (Throwable t) {
                try {
                    commit.invoke(eke);
                } catch (Throwable ignored) {
                    // best effort to leave the undo stack consistent
                }
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = Boolean.TRUE.equals(commit.invoke(eke));

            Map<String, Object> after = readContainer(ctx.clip);
            List<Map<String, Object>> warnings = new ArrayList<>();
            boolean verified = true;
            if (patch.startBeat != null && !close(after.get("startBeat"), patch.startBeat, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("startBeat", patch.startBeat, after.get("startBeat")));
            }
            if ((patch.lengthBeats != null || patch.endBeat != null)
                    && !close(after.get("lengthBeats"), newLength, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("lengthBeats", newLength, after.get("lengthBeats")));
            }
            if (patch.playStart != null && !close(after.get("playStartBeat"), patch.playStart, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("playStart", patch.playStart, after.get("playStartBeat")));
            }
            if (patch.playStop != null && !close(after.get("playStopBeat"), patch.playStop, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("playStop", patch.playStop, after.get("playStopBeat")));
            }
            if (patch.loopStart != null && !close(after.get("loopStartBeat"), patch.loopStart, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("loopStart", patch.loopStart, after.get("loopStartBeat")));
            }
            if (patch.loopLength != null && !close(after.get("loopLengthBeats"), patch.loopLength, 1e-3)) {
                verified = false;
                warnings.add(containerWarning("loopLength", patch.loopLength, after.get("loopLengthBeats")));
            }
            if (patch.loopEnabled != null
                    && !String.valueOf(patch.loopEnabled).equals(String.valueOf(after.get("loopEnabled")))) {
                verified = false;
                warnings.add(containerWarning("loopEnabled", patch.loopEnabled, after.get("loopEnabled")));
            }
            if (patch.hasName && patch.name != null
                    && !patch.name.equals(String.valueOf(after.get("name")))) {
                verified = false;
                warnings.add(containerWarning("name", patch.name, after.get("name")));
            }
            int newIdx = refreshedClipIndex(target, ctx.clip);
            return new Result(200, containerResponse(target, newIdx, target.arrangerClipIndex,
                    String.valueOf(after.get("clipClass")), true, label,
                    new Object[] {label, started, committed}, before, after, verified, warnings));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static final class SourceNote {
        final int channel;
        final int key;
        final double start;
        final double duration;
        final double velocity;
        final double offVelocity;
        final boolean muted;

        SourceNote(int channel, int key, double start, double duration,
                   double velocity, double offVelocity, boolean muted) {
            this.channel = channel;
            this.key = key;
            this.start = start;
            this.duration = duration;
            this.velocity = velocity;
            this.offVelocity = offVelocity;
            this.muted = muted;
        }
    }

    static final class OutputNote {
        final int channel;
        final int key;
        final double start;
        final double duration;
        final double velocity;
        final double offVelocity;
        final boolean muted;

        OutputNote(int channel, int key, double start, double duration,
                   double velocity, double offVelocity, boolean muted) {
            this.channel = channel;
            this.key = key;
            this.start = start;
            this.duration = duration;
            this.velocity = velocity;
            this.offVelocity = offVelocity;
            this.muted = muted;
        }
    }

    private static List<SourceNote> readNoteClipNotes(Object clip) throws Exception {
        List<SourceNote> out = new ArrayList<>();
        Object noteTimeline = call(clip, "MYv");
        for (Object note : asList(call(noteTimeline, "iah"))) {
            int channel = ((Number) call(note, "Qlh")).intValue();
            int key = ((Number) call(note, "vyf")).intValue();
            double start = number(note, "nCr");
            double duration = number(note, "JZG");
            double velocity = number(note, "gEc");
            double offVelocity = finiteOr(callOptional(note, "iah"), 0.0);
            boolean muted = Boolean.TRUE.equals(callOptional(note, "OAi"));
            out.add(new SourceNote(channel, key, start, duration, velocity, offVelocity, muted));
        }
        return out;
    }

    private static List<OutputNote> expandNotes(
            List<SourceNote> sourceNotes,
            Map<String, Object> source,
            double durationBeats,
            List<String> warnings) {
        boolean loopEnabled = Boolean.TRUE.equals(source.get("loopEnabled"));
        double loopStart = finiteOr(source.get("loopStartBeat"), 0.0);
        double playStart = finiteOr(source.get("playStartBeat"), 0.0);
        double loopLength = finiteOr(source.get("loopLengthBeats"), Double.NaN);
        boolean repeating = loopEnabled && Double.isFinite(loopLength) && loopLength > 0.0;
        if (repeating && Math.abs(playStart - loopStart) > 1e-6) {
            warnings.add("source_play_start_differs_from_loop_start: offline print repeats from loopStart="
                    + loopStart + " (playStart=" + playStart + ")");
        }
        List<OutputNote> out = new ArrayList<>();
        if (repeating) {
            double cycleEnd = loopStart + loopLength;
            for (SourceNote n : sourceNotes) {
                if (n.start < loopStart - 1e-6 || n.start >= cycleEnd - 1e-6) continue;
                double rel = n.start - loopStart;
                if (rel < 0.0) rel = 0.0;
                for (int k = 0; k < 100000; k++) {
                    double outStart = rel + k * loopLength;
                    if (outStart >= durationBeats - 1e-9) break;
                    double d = Math.min(n.duration, durationBeats - outStart);
                    if (d <= 1e-6) break;
                    out.add(new OutputNote(n.channel, n.key, outStart, d,
                            n.velocity, n.offVelocity, n.muted));
                }
            }
        } else {
            double base = loopEnabled ? loopStart : playStart;
            for (SourceNote n : sourceNotes) {
                double rel = n.start - base;
                if (rel < -1e-6 || rel >= durationBeats - 1e-9) continue;
                if (rel < 0.0) rel = 0.0;
                double d = Math.min(n.duration, durationBeats - rel);
                if (d <= 1e-6) continue;
                out.add(new OutputNote(n.channel, n.key, rel, d,
                        n.velocity, n.offVelocity, n.muted));
            }
        }
        return out;
    }

    private static List<Map<String, Object>> overlappingClips(
            Object trackTarget, double startBeat, double endBeat) throws Exception {
        List<Map<String, Object>> overlaps = new ArrayList<>();
        List<Object> clips = arrangerClipsForTrack(trackTarget);
        for (int i = 0; i < clips.size(); i++) {
            Object c = clips.get(i);
            double sStart = finiteOr(callOptional(c, "nCr"), Double.NaN);
            double sEnd = finiteOr(callOptional(c, "Rlz"), Double.NaN);
            if (!Double.isFinite(sStart) || !Double.isFinite(sEnd)) continue;
            if (startBeat < sEnd - 1e-6 && endBeat > sStart + 1e-6) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("clipIndex", i);
                row.put("clipClass", c.getClass().getSimpleName());
                row.put("name", clipName(c));
                row.put("startBeat", sStart);
                row.put("endBeat", sEnd);
                overlaps.add(row);
            }
        }
        return overlaps;
    }

    private static Map<String, Object> offlinePrintRoot(
            int trackIndex, String trackName, int slot,
            boolean apply, String sourceName, Map<String, Object> source,
            int sourceNoteCount, double startBeat, double endBeat,
            double durationBeats, String outputName, int outputNoteCount,
            List<Map<String, Object>> overlaps, boolean replaced,
            Map<String, Object> output, Object[] undo, Boolean verified,
            List<String> warnings) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("ok", true);
        root.put("mode", "offline");
        root.put("apply", apply);
        root.put("trackIndex", trackIndex);
        root.put("trackName", trackName);
        root.put("slot", slot);
        Map<String, Object> src = new LinkedHashMap<>(source);
        src.put("noteCount", sourceNoteCount);
        root.put("source", src);
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("startBeats", startBeat);
        range.put("endBeats", endBeat);
        range.put("lengthBeats", durationBeats);
        root.put("range", range);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", outputName);
        out.put("lengthBeats", durationBeats);
        out.put("noteCount", outputNoteCount);
        if (output != null) out.putAll(output);
        root.put("output", out);
        root.put("overlaps", overlaps == null ? List.of() : overlaps);
        root.put("replacedOverlapping", replaced);
        if (apply) {
            if (undo != null) {
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("label", undo[0]);
                u.put("started", undo[1]);
                u.put("committed", undo[2]);
                root.put("undo", u);
            }
            root.put("verified", verified == null ? false : verified);
        }
        root.put("warnings", warnings == null ? List.of() : warnings);
        return root;
    }

    static Result executeOfflinePrint(
            ControllerHost host,
            Target target,
            Object trackTarget,
            int trackIndex,
            String trackName,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);
            if (ctx.clip == null) return fail(404, "no_clip", "launcher slot has no clip");
            String clipClass = ctx.clip.getClass().getSimpleName();
            boolean audio = callOptional(ctx.clip, "d3I") != null;
            if (audio || !"wH2".equals(clipClass)) {
                return fail(400, "not_notes_clip",
                        "offline print supports Bitwig notes clips only (slot clip class " + clipClass
                                + "); use mode=realtime for audio clips");
            }
            if (trackTarget == null) {
                return fail(500, "reflection_unavailable", "could not unwrap the target track proxy");
            }

            Map<String, Object> source = readContainer(ctx.clip);
            List<SourceNote> sourceNotes = readNoteClipNotes(ctx.clip);
            String sourceName = String.valueOf(source.getOrDefault("name", ""));
            if ("null".equals(sourceName)) sourceName = "";

            double startBeats = doubleField(req, "startBeats", 0.0);
            if (!Double.isFinite(startBeats) || startBeats < 0.0) {
                return fail(400, "bad_request", "startBeats must be a finite number >= 0");
            }
            double defaultDuration = finiteOr(source.get("loopLengthBeats"), Double.NaN);
            if (!(defaultDuration > 0.0)) defaultDuration = finiteOr(source.get("lengthBeats"), Double.NaN);
            if (!(defaultDuration > 0.0)) {
                defaultDuration = finiteOr(source.get("playStopBeat"), Double.NaN)
                        - finiteOr(source.get("playStartBeat"), 0.0);
            }
            double endBeats;
            if (has(req, "endBeats")) {
                endBeats = doubleField(req, "endBeats", Double.NaN);
            } else if (has(req, "lengthBeats")) {
                endBeats = startBeats + doubleField(req, "lengthBeats", Double.NaN);
            } else {
                endBeats = startBeats + defaultDuration;
            }
            if (!Double.isFinite(endBeats) || !(endBeats > startBeats)) {
                return fail(400, "bad_request", "endBeats must be greater than startBeats");
            }
            double durationBeats = endBeats - startBeats;
            boolean replaceOverlapping = boolField(req, "replaceOverlapping",
                    boolField(req, "replace", false));
            String outputName = stringField(req, "name", null);
            if (outputName == null || outputName.isEmpty()) outputName = sourceName;
            if (outputName == null || outputName.isEmpty()) outputName = "Launcher Print";

            List<Map<String, Object>> overlaps = overlappingClips(trackTarget, startBeats, endBeats);
            if (apply && !overlaps.isEmpty() && !replaceOverlapping) {
                return fail(409, "clip_overlap",
                        "target range [" + startBeats + ", " + endBeats + "] overlaps "
                                + overlaps.size() + " Arrangement clip(s); pass replaceOverlapping=true to replace them");
            }

            List<String> warnings = new ArrayList<>();
            List<OutputNote> outputNotes = expandNotes(sourceNotes, source, durationBeats, warnings);
            if (outputNotes.isEmpty()) warnings.add("no_notes_in_range");

            if (!apply) {
                return new Result(200, jsonValue(offlinePrintRoot(
                        trackIndex, trackName, intField(req, "slot", -1), false,
                        sourceName, source, sourceNotes.size(), startBeats, endBeats,
                        durationBeats, outputName, outputNotes.size(), overlaps, false,
                        null, null, null, warnings)));
            }

            ClassLoader loader = ctx.document.getClass().getClassLoader();
            Class<?> ekeClass = Class.forName("com.bitwig.ramona.core.Eke", false, loader);
            Class<?> zabClass = Class.forName("com.bitwig.ramona.core.zab", false, loader);
            Class<?> e1rClass = Class.forName("e1r", false, loader);
            Class<?> bnpClass = Class.forName("bNp", false, loader);
            if (!zabClass.isInstance(ctx.document)) {
                return fail(501, "reflection_unavailable", "document is not a ramona zab context");
            }
            Constructor<?> ctor = bnpClass.getDeclaredConstructor(e1rClass);
            ctor.setAccessible(true);
            Object eke = ctor.newInstance((Object) null);
            Method start = ekeClass.getMethod("vyf", zabClass, String.class);
            Method commit = ekeClass.getMethod("v3W");
            String label = "Print Launcher Clip (Offline)";

            callOptional(ctx.document, "idt");
            boolean started = Boolean.TRUE.equals(start.invoke(eke, ctx.document, label));
            if (!started) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }

            Object newClip = null;
            boolean committed = false;
            try {
                Object trackTimeline = call(trackTarget, "fDr");
                Object playlist = call(trackTimeline, "mCZ");
                if (replaceOverlapping && !overlaps.isEmpty()) {
                    try {
                        call(playlist, "TaW", startBeats, endBeats);
                    } catch (NoSuchMethodException e) {
                        Class<?> apiTrackClass = Class.forName(
                                "com.bitwig.flt.document.api.document.ApiTrack", true, loader);
                        Class<?> cyGClass = Class.forName("cyG", false, loader);
                        Object apiTrack = apiTrackClass.getConstructor(cyGClass).newInstance(trackTarget);
                        Object apiTimeline = call(apiTrack, "clipTimeline");
                        call(apiTimeline, "clearTime", startBeats, endBeats);
                    }
                }

                Class<?> wH2Class = Class.forName("wH2", false, loader);
                newClip = wH2Class.getMethod("vyf", double.class, double.class)
                        .invoke(null, 0.0, 1.0);
                call(newClip, "FMm", startBeats);
                call(newClip, "Jfu", durationBeats);

                List<Object> existing = new ArrayList<>(asList(call(playlist, "eU_")));
                int insertIdx = 0;
                while (insertIdx < existing.size()) {
                    double t = finiteOr(callOptional(existing.get(insertIdx), "nCr"), Double.NaN);
                    if (!Double.isFinite(t) || t <= startBeats) insertIdx++;
                    else break;
                }
                call(playlist, "v3W", newClip, insertIdx);

                if (!outputName.isEmpty()) call(newClip, "gEc", outputName);
                Object ion = clipIon(newClip);
                if (ion == null) throw new IllegalStateException("new clip has no cue/loop container");
                Object loop = call(ion, "GgA");
                if (loop == null) throw new IllegalStateException("new clip has no loop region");
                call(loop, "FMm", 0.0);
                call(loop, "Jfu", durationBeats);
                call(ion, "vyf", true);
                Object playStartMarker = call(ion, "KIJ");
                call(playStartMarker, "FMm", 0.0);
                Object playStopMarker = call(ion, "Ii2");
                call(playStopMarker, "FMm", durationBeats);
                call(newClip, "FMm", startBeats);
                call(newClip, "Jfu", durationBeats);

                for (OutputNote n : outputNotes) {
                    Object note = call(newClip, "v3W", n.channel, n.key, n.start, n.duration, n.velocity);
                    if (n.offVelocity != 0.0) callOptional(note, "v3W", n.offVelocity);
                    if (n.muted) callOptional(note, "Jfu", true);
                }
            } catch (Throwable t) {
                try {
                    commit.invoke(eke);
                } catch (Throwable ignored) {
                    // best effort to leave the undo stack consistent
                }
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = Boolean.TRUE.equals(commit.invoke(eke));

            List<Object> afterClips = arrangerClipsForTrack(trackTarget);
            int newIndex = -1;
            Object found = null;
            for (int i = 0; i < afterClips.size(); i++) {
                if (afterClips.get(i) == newClip) {
                    newIndex = i;
                    found = afterClips.get(i);
                    break;
                }
            }
            Map<String, Object> afterContainer = found == null ? null : readContainer(found);
            int afterNoteCount = found == null ? -1 : readNoteClipNotes(found).size();
            boolean verified = found != null
                    && afterContainer != null
                    && closeNum(finiteOr(afterContainer.get("startBeat"), Double.NaN), startBeats, 1e-3)
                    && closeNum(finiteOr(afterContainer.get("lengthBeats"), Double.NaN), durationBeats, 1e-3)
                    && afterNoteCount == outputNotes.size();
            if (!verified) {
                warnings.add("readback_mismatch");
            }
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("clipIndex", newIndex);
            output.put("startBeat", afterContainer == null ? null : afterContainer.get("startBeat"));
            output.put("endBeat", afterContainer == null ? null : afterContainer.get("endBeat"));
            output.put("lengthBeats", afterContainer == null ? durationBeats : afterContainer.get("lengthBeats"));
            output.put("noteCount", afterNoteCount);
            output.put("clipClass", found == null ? null : found.getClass().getSimpleName());
            output.put("loopEnabled", afterContainer == null ? null : afterContainer.get("loopEnabled"));
            output.put("playStartBeat", afterContainer == null ? null : afterContainer.get("playStartBeat"));
            output.put("playStopBeat", afterContainer == null ? null : afterContainer.get("playStopBeat"));

            int responseSlot = target.slot == null ? -1 : intField(req, "slot", -1);
            return new Result(200, jsonValue(offlinePrintRoot(
                    trackIndex, trackName, responseSlot, true,
                    sourceName, source, sourceNotes.size(), startBeats, endBeats,
                    durationBeats, outputName, outputNotes.size(), overlaps, replaceOverlapping,
                    output, new Object[] {label, started, committed}, verified, warnings)));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static String gateStatus(ControllerHost host) {
        try {
            checkGate(host);
            return "{\"ok\":true,\"available\":true,\"hostJarSha256\":" + Json.quote(EXPECTED_HOST_JAR_SHA256) + "}";
        } catch (GateException e) {
            return "{\"ok\":true,\"available\":false,\"reason\":" + Json.quote(e.getMessage())
                    + ",\"expectedHostJarSha256\":" + Json.quote(EXPECTED_HOST_JAR_SHA256) + "}";
        }
    }

    private static final class ClipContext {
        final Object clip;
        final Object document;
        final Result error;
        final String clipName;
        final double clipStartBeat;
        final double clipLengthBeats;

        ClipContext(Object clip, Object document, Result error) {
            this.clip = clip;
            this.document = document;
            this.error = error;
            this.clipName = clip == null ? "" : clipName(clip);
            this.clipStartBeat = clip == null ? Double.NaN : finiteOr(callOptional(clip, "nCr"), Double.NaN);
            this.clipLengthBeats = clip == null ? Double.NaN : finiteOr(callOptional(clip, "JZG"), Double.NaN);
        }
    }

    private static ClipContext resolveClip(ControllerHost host, Target target) {
        return resolveClip(host, target, true);
    }

    private static ClipContext resolveClip(ControllerHost host, Target target, boolean requireAudio) {
        try {
            Object clip = null;
            if (target.arrangerClipIndex >= 0) {
                if (target.arrangerTrackTarget == null) {
                    return new ClipContext(null, null,
                            fail(400, "bad_request", "clipIndex requires a resolved track target"));
                }
                List<Object> clips = arrangerClipsForTrack(target.arrangerTrackTarget);
                if (target.arrangerClipIndex >= clips.size()) {
                    return new ClipContext(null, null,
                            fail(404, "clip_not_found", "clipIndex " + target.arrangerClipIndex
                                    + " is out of range for " + clips.size() + " Arrangement clip(s)"));
                }
                clip = clips.get(target.arrangerClipIndex);
                if (clip == null || (requireAudio && callOptional(clip, "d3I") == null)) {
                    return new ClipContext(null, null,
                            fail(400, "not_audio_clip", "clipIndex " + target.arrangerClipIndex
                                    + " is not an audio clip"));
                }
            } else if (target.arrangerSelected) {
                clip = findField(target.arrangerClip, "mClip");
            } else {
                clip = findField(target.slot, "mClip");
                if (clip == null && target.slot != null) {
                    // Fallback: unwrap the slot target (mHR) -> its clip (yFC()).
                    Object slotTarget = callOptional(target.slot, "getTarget");
                    if (slotTarget != null) clip = callOptional(slotTarget, "yFC");
                }
            }
            if (clip == null) {
                return new ClipContext(null, null,
                        fail(404, "no_clip", "could not resolve an internal audio clip from the proxy"));
            }
            Object document = findField(host, "mDocument");
            if (document == null) {
                Object doc = callOptional(clip, "yFC", Class.forName("com.bitwig.flt.document.core.iface.TEy"));
                document = doc;
            }
            if (document == null) {
                return new ClipContext(clip, null,
                        fail(500, "no_document", "could not resolve the internal document from the host"));
            }
            return new ClipContext(clip, document, null);
        } catch (Throwable t) {
            return new ClipContext(null, null,
                    fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage()));
        }
    }

    static Object trackTarget(Object trackProxy) {
        Object target = callOptional(trackProxy, "getTarget");
        if (target == null) target = callOptional(trackProxy, "getChannel");
        return target;
    }

    private static List<Object> arrangerClipsForTrack(Object trackTarget) throws Exception {
        Object timeline = call(trackTarget, "fDr");
        Object playlist = call(timeline, "mCZ");
        return new ArrayList<>(asList(call(playlist, "eU_")));
    }

    /** Best-effort read of a clip proxy's raw name (public Clip has no name getter). */
    static String proxyClipName(Object proxy) {
        try {
            Object clip = findField(proxy, "mClip");
            if (clip == null) return "";
            return clipName(clip);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String clipName(Object clip) {
        // CxV.rPn() is the clip name shown in the UI and updated by Clip.setName;
        // qCb.LQi() is usually empty on 5.2 clips, so keep it only as a fallback.
        Object value = callOptional(clip, "rPn");
        if (value instanceof String s && !s.isEmpty()) return s;
        value = callOptional(clip, "LQi");
        if (value instanceof String s) return s;
        value = callOptional(clip, "CEy");
        return value instanceof String s ? s : "";
    }

    private static Object clipIon(Object clip) throws Exception {
        Object parent = call(clip, "Tn");
        return call(parent, "Tn");
    }

    private static Object clipLoopRegion(Object clip) throws Exception {
        return call(clipIon(clip), "GgA");
    }

    private static Result checkGuards(Map<String, Object> req, ClipContext ctx,
                                      List<Map<String, Object>> events) {
        Map<String, Object> first = events.isEmpty() ? null : events.get(0);
        if (has(req, "expectedClipName")) {
            String expected = stringField(req, "expectedClipName", "");
            if (!expected.equals(ctx.clipName)) {
                return fail(409, "precondition_failed", "expectedClipName '" + expected
                        + "' does not match clip name '" + ctx.clipName + "'");
            }
        }
        if (has(req, "expectedSampleName")) {
            String expected = stringField(req, "expectedSampleName", "");
            Object actual = first == null ? null : first.get("sampleName");
            String actualName = actual == null ? "" : String.valueOf(actual);
            if (!expected.equals(actualName)) {
                return fail(409, "precondition_failed", "expectedSampleName '" + expected
                        + "' does not match sample name '" + actualName + "'");
            }
        }
        if (has(req, "expectedStartBeat")) {
            double expected = doubleField(req, "expectedStartBeat", Double.NaN);
            if (!closeNum(ctx.clipStartBeat, expected, 0.01)) {
                return fail(409, "precondition_failed", "expectedStartBeat " + expected
                        + " does not match clip startBeat " + ctx.clipStartBeat);
            }
        }
        if (has(req, "expectedLengthBeats")) {
            double expected = doubleField(req, "expectedLengthBeats", Double.NaN);
            double actual = Double.isFinite(ctx.clipLengthBeats)
                    ? ctx.clipLengthBeats
                    : (first == null ? Double.NaN : finiteOr(first.get("lengthBeats"), Double.NaN));
            if (!closeNum(actual, expected, 0.05)) {
                return fail(409, "precondition_failed", "expectedLengthBeats " + expected
                        + " does not match clip lengthBeats " + actual);
            }
        }
        if (has(req, "expectedBpm")) {
            double expected = doubleField(req, "expectedBpm", Double.NaN);
            Object tempo = first == null ? null : first.get("tempo");
            if (!(tempo instanceof Number) || !closeNum(((Number) tempo).doubleValue(), expected, 0.05)) {
                return fail(409, "precondition_failed", "expectedBpm " + expected
                        + " does not match event tempo " + tempo);
            }
        }
        if (has(req, "expectedMode")) {
            String expected = stringField(req, "expectedMode", "");
            String actual = first == null ? null : String.valueOf(first.get("mode"));
            if (!expected.equalsIgnoreCase(String.valueOf(actual))) {
                return fail(409, "precondition_failed", "expectedMode '" + expected
                        + "' does not match event mode '" + actual + "'");
            }
        }
        if (has(req, "expectedWarpPoints")) {
            int expected = intField(req, "expectedWarpPoints", -1);
            Object actual = first == null ? null : first.get("warpPoints");
            if (!(actual instanceof Number) || ((Number) actual).intValue() != expected) {
                return fail(409, "precondition_failed", "expectedWarpPoints " + expected
                        + " does not match actual warpPoints " + actual);
            }
        }
        if (has(req, "expectedEventCount")) {
            int expected = intField(req, "expectedEventCount", -1);
            if (expected != events.size()) {
                return fail(409, "precondition_failed", "expectedEventCount " + expected
                        + " does not match actual event count " + events.size());
            }
        }
        return null;
    }

    private static boolean closeNum(double actual, double expected, double tolerance) {
        return Double.isFinite(actual) && Double.isFinite(expected)
                && Math.abs(actual - expected) <= tolerance;
    }

    private static void checkGate(ControllerHost host) throws GateException {
        String cached = cachedGateError;
        if (cached != null) throw new GateException(cached);
        String actual;
        try {
            actual = sha256(hostJarPath(host));
        } catch (Exception e) {
            cachedGateError = "cannot hash host jar: " + e;
            throw new GateException(cachedGateError);
        }
        if (!EXPECTED_HOST_JAR_SHA256.equalsIgnoreCase(actual)) {
            cachedGateError = "host bitwig.jar sha256 " + actual
                    + " does not match supported Bitwig 5.2 build " + EXPECTED_HOST_JAR_SHA256;
            throw new GateException(cachedGateError);
        }
    }

    private static Path hostJarPath(ControllerHost host) {
        try {
            if (host.getClass().getProtectionDomain() != null
                    && host.getClass().getProtectionDomain().getCodeSource() != null) {
                URI uri = host.getClass().getProtectionDomain().getCodeSource().getLocation().toURI();
                Path p = Paths.get(uri);
                if (Files.isRegularFile(p)) return p;
            }
        } catch (Exception ignored) {
            // fall through
        }
        String root = System.getProperty("installationRoot", "/opt/bitwig-studio");
        return Paths.get(root, "bin", "bitwig.jar");
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static List<Object> clipContentObjects(Object clip) throws Exception {
        Object content = call(clip, "d3I");
        List<?> list = asList(call(content, "MYv"));
        return new ArrayList<>(list);
    }

    private static List<EventRef> eventRefs(Object clip) throws Exception {
        List<EventRef> refs = new ArrayList<>();
        int index = 0;
        for (Object kfj : clipContentObjects(clip)) {
            for (Object event : asList(call(kfj, "eU_"))) {
                refs.add(new EventRef(index++, kfj, event));
            }
        }
        return refs;
    }

    private static List<Map<String, Object>> readEvents(Object clip) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (EventRef ref : eventRefs(clip)) {
            out.add(readEvent(ref.event));
        }
        return out;
    }

    static Result listArrangerClips(ControllerHost host, List<TrackRef> tracks, boolean includeEvents) {
        try {
            checkGate(host);
            List<Map<String, Object>> trackRows = new ArrayList<>();
            for (TrackRef track : tracks) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("trackIndex", track.index);
                row.put("trackName", track.name);
                row.put("targetClass", track.target == null ? null : track.target.getClass().getName());
                List<Map<String, Object>> clipRows = new ArrayList<>();
                try {
                    if (track.target == null) {
                        row.put("error", "track proxy has no internal target");
                    } else {
                        List<Object> clips = arrangerClipsForTrack(track.target);
                        for (int ci = 0; ci < clips.size(); ci++) {
                            clipRows.add(arrangerClipRow(ci, clips.get(ci), includeEvents));
                        }
                    }
                } catch (Throwable t) {
                    row.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                }
                row.put("clips", clipRows);
                double trackEndBeat = Double.NaN;
                for (Map<String, Object> clipRow : clipRows) {
                    Object value = clipRow.get("endBeat");
                    if (value instanceof Number n) {
                        double end = n.doubleValue();
                        if (Double.isFinite(end) && (!Double.isFinite(trackEndBeat) || end > trackEndBeat)) {
                            trackEndBeat = end;
                        }
                    }
                }
                row.put("trackEndBeat", trackEndBeat);
                trackRows.add(row);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("tracks", trackRows);
            return new Result(200, jsonValue(root));
        } catch (GateException e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static Map<String, Object> arrangerClipRow(int index, Object clip, boolean includeEvents) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("clipIndex", index);
        row.put("clipClass", clip == null ? null : clip.getClass().getSimpleName());
        boolean audio = clip != null && callOptional(clip, "d3I") != null;
        row.put("audio", audio);
        String rawName = clip == null ? "" : clipName(clip);
        row.put("name", rawName);
        double startBeat = clip == null ? Double.NaN : finiteOr(callOptional(clip, "nCr"), Double.NaN);
        double endBeat = clip == null ? Double.NaN : finiteOr(callOptional(clip, "Rlz"), Double.NaN);
        double lengthBeats = clip == null ? Double.NaN : finiteOr(callOptional(clip, "JZG"), Double.NaN);
        double playStart = clip == null ? Double.NaN : finiteOr(callOptional(clip, "vPP"), Double.NaN);
        double playStop = clip == null ? Double.NaN : finiteOr(callOptional(clip, "Vk"), Double.NaN);
        double loopStart = Double.NaN;
        double loopEnd = Double.NaN;
        double loopLength = Double.NaN;
        Boolean loopEnabled = null;
        if (clip != null) {
            try {
                loopStart = finiteOr(callOptional(clipLoopRegion(clip), "nCr"), Double.NaN);
                loopLength = finiteOr(callOptional(clipLoopRegion(clip), "JZG"), Double.NaN);
                loopEnd = finiteOr(callOptional(clipLoopRegion(clip), "Rlz"), Double.NaN);
                loopEnabled = Boolean.TRUE.equals(callOptional(clipIon(clip), "mvt"));
            } catch (Throwable ignored) {
                // best effort for non-standard clip classes
            }
        }
        List<Map<String, Object>> events = new ArrayList<>();
        if (audio) {
            try {
                events = readEvents(clip);
            } catch (Throwable t) {
                row.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        Map<String, Object> first = events.isEmpty() ? null : events.get(0);
        if (!Double.isFinite(startBeat) && first != null) {
            startBeat = finiteOr(first.get("startBeat"), Double.NaN);
        }
        if (!Double.isFinite(lengthBeats) && first != null) {
            lengthBeats = finiteOr(first.get("lengthBeats"), Double.NaN);
        }
        if (!Double.isFinite(endBeat) && Double.isFinite(startBeat) && Double.isFinite(lengthBeats)) {
            endBeat = startBeat + lengthBeats;
        }
        String sampleName = first == null || first.get("sampleName") == null
                ? "" : String.valueOf(first.get("sampleName"));
        Object sourceFilePath = first == null ? null : first.get("sourceFilePath");
        String displayName = !rawName.isBlank() ? rawName : sampleName;
        row.put("sampleName", sampleName);
        row.put("sourceFilePath", sourceFilePath);
        row.put("displayName", displayName);
        row.put("startBeat", startBeat);
        row.put("endBeat", endBeat);
        row.put("lengthBeats", lengthBeats);
        row.put("playStartBeat", playStart);
        row.put("playStopBeat", playStop);
        row.put("loopStartBeat", loopStart);
        row.put("loopEndBeat", loopEnd);
        row.put("loopLengthBeats", loopLength);
        row.put("loopEnabled", loopEnabled);
        if (audio) {
            row.put("eventCount", events.size());
            if (includeEvents) {
                row.put("events", events);
            } else if (first != null) {
                row.put("mode", first.get("mode"));
                row.put("tempo", first.get("tempo"));
                row.put("warpPoints", first.get("warpPoints"));
                row.put("raw", first.get("raw"));
                row.put("reverse", first.get("reverse"));
            }
        }
        return row;
    }

    private static Map<String, Object> readEvent(Object event) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("sampleName", eventSampleName(event));
        row.put("sourceFilePath", eventSourceFilePath(event));
        Object mode = call(event, "Er2");
        row.put("mode", enumName(mode));
        row.put("originalMode", enumName(callOptional(event, "gGb")));
        boolean raw = Boolean.TRUE.equals(callOptional(event, "JLG"));
        row.put("raw", raw);
        row.put("reverse", Boolean.TRUE.equals(callOptional(event, "ztv")));

        double beats = number(event, "JZG");
        double startBeat = number(event, "nCr");
        double endBeat = finiteOr(callOptional(event, "Rlz"), startBeat + beats);
        double contentStartBeat = finiteOr(callOptional(event, "n3U"), startBeat);
        double contentEndBeat = finiteOr(callOptional(event, "hkj"), contentStartBeat + beats);
        double startSec = number(event, "KIJ");
        double endSec = number(event, "Ii2");
        double eventTempo = endSec > startSec ? 60.0 * beats / (endSec - startSec) : Double.NaN;

        row.put("tempo", eventTempo);
        row.put("lengthBeats", beats);
        row.put("startBeat", startBeat);
        row.put("endBeat", endBeat);
        row.put("contentStartBeat", contentStartBeat);
        row.put("contentEndBeat", contentEndBeat);
        row.put("startSeconds", startSec);
        row.put("endSeconds", endSec);
        row.put("sourceDuration", finiteOr(callOptional(event, "Olf"), Double.NaN));
        row.put("sampleStopTime", finiteOr(callOptional(event, "ACR"), Double.NaN));
        row.put("sampleStopFadeTime", finiteOr(callOptional(event, "IQ"), Double.NaN));
        row.put("repeatCrossfade", finiteOr(callOptional(event, "QK"), Double.NaN));

        row.put("fadeInTime", finiteOr(callOptional(event, "yFC"), Double.NaN));
        row.put("fadeOutTime", finiteOr(callOptional(event, "gEc"), Double.NaN));
        row.put("fadeInShape", enumName(callOptional(event, "iah")));
        row.put("fadeOutShape", enumName(callOptional(event, "WJt")));
        row.put("fadeInCenterGain", finiteOr(callOptional(event, "Jfu"), Double.NaN));
        row.put("fadeOutCenterGain", finiteOr(callOptional(event, "ZUJ"), Double.NaN));
        row.put("fadeInCurveExponent", finiteOr(callOptional(event, "JKG"), Double.NaN));
        row.put("fadeOutCurveExponent", finiteOr(callOptional(event, "HwB"), Double.NaN));

        int warpPoints = -1;
        List<Map<String, Object>> warps = new ArrayList<>();
        try {
            Object warpMap = call(event, "gLC");
            Object xby = call(warpMap, "cDI");
            Object list = callOptional(xby, "TaW");
            if (list instanceof Iterable<?> it) {
                for (Object marker : it) {
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("beat", finiteOr(callOptional(marker, "v3W"), Double.NaN));
                    point.put("seconds", finiteOr(callOptional(marker, "vyf"), Double.NaN));
                    warps.add(point);
                }
                warpPoints = warps.size();
            }
            if (warpPoints < 0) {
                Object count = call(xby, "v3W");
                if (count instanceof Number n) warpPoints = n.intValue();
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
        row.put("warpPoints", warpPoints);
        row.put("warps", warps);

        Object wvq = callOptional(event, "HX");
        if (wvq != null) {
            row.put("preserveFormants", Boolean.TRUE.equals(callOptional(wvq, "XPt")));
            row.put("preserveTransientsMode", enumName(callOptional(wvq, "gLC")));
            row.put("transientRate", enumName(callOptional(wvq, "JsS")));
            row.put("warpGrainSize", enumName(callOptional(wvq, "eLV")));
            row.put("warpTailMode", enumName(callOptional(wvq, "klT")));
            row.put("previewOnsets", Boolean.TRUE.equals(callOptional(wvq, "YkC")));
            row.put("onsetThreshold", finiteOr(callOptional(wvq, "Jfu"), Double.NaN));
            row.put("formantEnvelopeResolution", intOrNull(callOptional(wvq, "WRy")));
            row.put("hasFormantExpression", callOptional(wvq, "GgA") != null);
            Object amplitude = readExpression(wvq, "amplitude", contentStartBeat);
            Object transpose = readExpression(wvq, "transpose", contentStartBeat);
            Object panning = readExpression(wvq, "panning", contentStartBeat);
            row.put("gainDb", expressionGainDb(amplitude));
            row.put("gainLinear", expressionGainLinear(amplitude));
            row.put("gainPoints", expressionPointCount(amplitude));
            row.put("transpose", expressionDomain(transpose));
            row.put("transposePoints", expressionPointCount(transpose));
            row.put("pan", expressionDomain(panning));
            row.put("panPoints", expressionPointCount(panning));
        } else {
            row.put("preserveFormants", null);
            row.put("preserveTransientsMode", null);
            row.put("transientRate", null);
            row.put("warpGrainSize", null);
            row.put("warpTailMode", null);
            row.put("previewOnsets", null);
            row.put("onsetThreshold", Double.NaN);
            row.put("formantEnvelopeResolution", null);
            row.put("hasFormantExpression", null);
            row.put("gainDb", null);
            row.put("gainLinear", null);
            row.put("gainPoints", null);
            row.put("transpose", null);
            row.put("transposePoints", null);
            row.put("pan", null);
            row.put("panPoints", null);
        }
        return row;
    }

    /**
     * Sample basename for an audio event. On 5.2 `qan.CEy()` returns the source
     * sample name (QWP/sJP; usually the file basename). Some sources carry the
     * path in `vPP().gEc()`; fall back to its basename when CEy is empty.
     */
    private static String eventSampleName(Object event) {
        try {
            Object name = callOptional(event, "CEy");
            if (name instanceof String s && !s.isBlank()) return s;
        } catch (Throwable ignored) {
            // fall through to path basename
        }
        try {
            Object source = callOptional(event, "vPP");
            if (source != null) {
                Object path = callOptional(source, "gEc");
                if (path instanceof String p && !p.isBlank()) {
                    int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
                    return slash >= 0 && slash + 1 < p.length() ? p.substring(slash + 1) : p;
                }
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
        return "";
    }

    /** Absolute on-disk path of the audio event's source file, or null if unavailable. */
    private static String eventSourceFilePath(Object event) {
        try {
            Object source = callOptional(event, "vPP");
            if (source == null) return null;
            String path = pathFrom(callOptional(source, "GSO"));
            if (path != null) return path;
            Object ysd = callOptional(source, "vyf");
            if (ysd != null) {
                path = pathFrom(callOptional(ysd, "vyf"));
                if (path != null) return path;
                Object raw = callOptional(ysd, "ZUJ");
                if (raw instanceof String s && !s.isBlank()) return new File(s).getAbsolutePath();
            }
            Object cet = callOptional(source, "DL3");
            if (cet != null) {
                Object raw = callOptional(cet, "ztv");
                if (raw instanceof String s && !s.isBlank()) return new File(s).getAbsolutePath();
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
        return null;
    }

    private static String pathFrom(Object value) {
        if (value instanceof File f) return f.getAbsolutePath();
        if (value instanceof String s && !s.isBlank()) return new File(s).getAbsolutePath();
        return null;
    }

    /**
     * Read an audio-event expression lane. The result carries the expression's
     * domain value at the event start and the number of stored points. Null means
     * the event has no curve for that expression (the range default applies).
     */
    private static Object readExpression(Object wvq, String name, double atBeat) throws Exception {
        Object lane = callOptional(wvq, "v3W", name, false);
        if (lane == null) return null;
        List<?> points = asList(call(lane, "eU_"));
        double domain = Double.NaN;
        try {
            Object range = call(lane, "MZO");
            double norm = ((Number) call(lane, "vyf", atBeat, false)).doubleValue();
            domain = ((Number) call(range, "v3W", norm)).doubleValue();
        } catch (Throwable ignored) {
            if (!points.isEmpty()) {
                domain = ((Number) call(points.get(0), "vyf")).doubleValue();
            }
        }
        return new ExpressionRead(points.size(), domain);
    }

    private static final class ExpressionRead {
        final int points;
        final double domain;

        ExpressionRead(int points, double domain) {
            this.points = points;
            this.domain = domain;
        }
    }

    private static Object expressionPointCount(Object read) {
        if (read == null) return 0;
        return ((ExpressionRead) read).points;
    }

    private static Object expressionDomain(Object read) {
        if (read == null) return null;
        double d = ((ExpressionRead) read).domain;
        return Double.isFinite(d) ? d : null;
    }

    private static Object expressionGainLinear(Object read) {
        if (read == null) return 1.0;
        double stored = ((ExpressionRead) read).domain;
        if (!Double.isFinite(stored)) return null;
        double linear = Math.pow(stored, 3.0);
        return Double.isFinite(linear) ? linear : null;
    }

    private static Object expressionGainDb(Object read) {
        if (read == null) return 0.0;
        double stored = ((ExpressionRead) read).domain;
        if (!Double.isFinite(stored) || stored <= 0.0) return null;
        return 60.0 * Math.log10(stored);
    }

    /**
     * Apply one event patch in a fixed phase order so combined patches are
     * deterministic and mode/tempo interactions do not depend on JSON key order:
     *   mode -> tempo -> timing -> trim/reverse -> fades -> warp options -> expressions
     */
    private static void applyEventPatch(
            Object event,
            Object kfjContent,
            Patch patch,
            Object modeEnum,
            Object fadeInShape,
            Object fadeOutShape,
            Object preserveTransients,
            Object transientRate,
            Object warpGrainSize,
            Object warpTailMode,
            Method b1hApply) throws Exception {
        // 1. Mode first so a combined mode+tempo patch keeps the requested algorithm
        //    even when the event starts in RAW mode.
        if (modeEnum != null) {
            call(event, "vyf", modeEnum);
        }
        // 2. Bitwig's own Set Event Tempo operation.
        if (patch.hasTempo) {
            b1hApply.invoke(null, List.of(event), kfjContent, patch.tempo, patch.keepEnd);
        }
        // 3. Event timing/placement.
        if (patch.startBeat != null) call(event, "FMm", patch.startBeat);
        if (patch.lengthBeats != null) call(event, "Jfu", patch.lengthBeats);
        if (patch.contentStartBeat != null) call(event, "ZUJ", patch.contentStartBeat);

        Object wvq = callOptional(event, "HX");

        // 4. Source trim and reverse.
        if (patch.sampleStopTime != null) call(event, "b2x", patch.sampleStopTime);
        if (patch.sampleStopFadeTime != null) call(event, "hst", patch.sampleStopFadeTime);
        if (wvq != null && patch.reverse != null) call(wvq, "TaW", patch.reverse);

        // 5. Fades (times are in beats; validated against effective event length up front).
        if (patch.fadeInTime != null) call(event, "vyf", patch.fadeInTime);
        if (patch.fadeOutTime != null) call(event, "sJP", patch.fadeOutTime);
        if (fadeInShape != null) call(event, "vyf", fadeInShape);
        if (fadeOutShape != null) call(event, "v3W", fadeOutShape);
        if (patch.fadeInCenterGain != null) call(event, "yFC", patch.fadeInCenterGain);
        if (patch.fadeOutCenterGain != null) call(event, "gEc", patch.fadeOutCenterGain);
        if (patch.fadeInCurveExponent != null) call(event, "FLW", patch.fadeInCurveExponent);
        if (patch.fadeOutCurveExponent != null) call(event, "caD", patch.fadeOutCurveExponent);
        if (patch.repeatCrossfade != null) call(event, "ycY", patch.repeatCrossfade);

        // 6. Warp/formant/transient options.
        if (wvq != null) {
            if (patch.preserveFormants != null) call(wvq, "ZUJ", patch.preserveFormants);
            if (preserveTransients != null) call(wvq, "v3W", preserveTransients);
            if (transientRate != null) call(wvq, "v3W", transientRate);
            if (warpGrainSize != null) call(wvq, "v3W", warpGrainSize);
            if (warpTailMode != null) call(wvq, "v3W", warpTailMode);
            if (patch.previewOnsets != null) call(wvq, "iah", patch.previewOnsets);
            if (patch.onsetThreshold != null) call(wvq, "sJP", patch.onsetThreshold);
            if (patch.formantEnvelopeResolution != null) call(wvq, "v3W", patch.formantEnvelopeResolution);
        }

        // 7. Expression curves last so contentStartBeat has already been applied.
        if (wvq != null) {
            if (patch.gainDb != null) setExpressionConstant(wvq, event, "amplitude", gainStoredFromDb(patch.gainDb));
            if (patch.transpose != null) setExpressionConstant(wvq, event, "transpose", patch.transpose);
            if (patch.pan != null) setExpressionConstant(wvq, event, "panning", patch.pan);
        }
    }

    private static Result checkCurveGuard(
            Map<String, Object> req,
            List<Map<String, Object>> events,
            List<Integer> selected,
            Patch patch) {
        if (boolField(req, "overwriteCurves", false)) return null;
        Map<String, String> edits = new LinkedHashMap<>();
        if (patch.gainDb != null) edits.put("gainDb", "gainPoints");
        if (patch.transpose != null) edits.put("transpose", "transposePoints");
        if (patch.pan != null) edits.put("pan", "panPoints");
        if (edits.isEmpty()) return null;
        for (int idx : selected) {
            if (idx < 0 || idx >= events.size()) continue;
            Map<String, Object> event = events.get(idx);
            for (Map.Entry<String, String> edit : edits.entrySet()) {
                Object points = event.get(edit.getValue());
                if (points instanceof Number n && n.intValue() > 1) {
                    return fail(409, "curve_overwrite_required", "event " + idx + " has "
                            + n.intValue() + " " + edit.getKey()
                            + " automation points; pass overwriteCurves=true to replace the curve with a constant");
                }
            }
        }
        return null;
    }

    private static Result validatePatchBounds(Patch patch, List<Map<String, Object>> events, List<Integer> selected) {
        if (patch.fadeInTime != null && patch.fadeInTime < 0.0) {
            return fail(400, "bad_request", "fadeInTime must be >= 0");
        }
        if (patch.fadeOutTime != null && patch.fadeOutTime < 0.0) {
            return fail(400, "bad_request", "fadeOutTime must be >= 0");
        }
        if (patch.sampleStopTime != null && patch.sampleStopTime < 0.0) {
            return fail(400, "bad_request", "sampleStopTime must be >= 0");
        }
        if (patch.sampleStopFadeTime != null && patch.sampleStopFadeTime < 0.0) {
            return fail(400, "bad_request", "sampleStopFadeTime must be >= 0");
        }
        if (patch.contentStartBeat != null && patch.contentStartBeat < 0.0) {
            return fail(400, "bad_request", "contentStartBeat must be >= 0");
        }
        for (int idx : selected) {
            if (idx < 0 || idx >= events.size()) continue;
            Map<String, Object> event = events.get(idx);
            double effectiveLength = effectiveLengthBeats(event, patch);
            boolean touchesFades = patch.fadeInTime != null || patch.fadeOutTime != null;
            boolean mayChangeLength = patch.hasTempo || patch.lengthBeats != null;
            if ((touchesFades || mayChangeLength) && Double.isFinite(effectiveLength) && effectiveLength > 0.0) {
                double fadeIn = patch.fadeInTime != null
                        ? patch.fadeInTime : finiteOr(event.get("fadeInTime"), 0.0);
                double fadeOut = patch.fadeOutTime != null
                        ? patch.fadeOutTime : finiteOr(event.get("fadeOutTime"), 0.0);
                if (fadeIn < 0.0) fadeIn = 0.0;
                if (fadeOut < 0.0) fadeOut = 0.0;
                if (patch.fadeInTime != null && patch.fadeInTime > effectiveLength + 1e-6) {
                    return fail(400, "bad_request", "fadeInTime " + patch.fadeInTime
                            + " exceeds event " + idx + " lengthBeats " + effectiveLength);
                }
                if (patch.fadeOutTime != null && patch.fadeOutTime > effectiveLength + 1e-6) {
                    return fail(400, "bad_request", "fadeOutTime " + patch.fadeOutTime
                            + " exceeds event " + idx + " lengthBeats " + effectiveLength);
                }
                if (fadeIn + fadeOut > effectiveLength + 1e-6) {
                    return fail(400, "bad_request", "fadeInTime + fadeOutTime (" + (fadeIn + fadeOut)
                            + ") exceeds event " + idx + " lengthBeats " + effectiveLength);
                }
            }

            if (patch.lengthBeats != null) {
                String mode = effectiveMode(event, patch, false);
                if (!"RAW".equalsIgnoreCase(mode)) {
                    double maxLength = maxLengthBeats(event, patch);
                    if (Double.isFinite(maxLength) && patch.lengthBeats > maxLength + 0.05) {
                        return fail(400, "bad_request", "lengthBeats " + patch.lengthBeats
                                + " exceeds event " + idx + " available length " + maxLength
                                + " at its source duration/tempo");
                    }
                }
            }

            if (patch.sampleStopTime != null) {
                double sourceDuration = finiteOr(event.get("sourceDuration"), Double.NaN);
                if (Double.isFinite(sourceDuration) && patch.sampleStopTime > sourceDuration + 1e-6) {
                    return fail(400, "bad_request", "sampleStopTime " + patch.sampleStopTime
                            + " exceeds event " + idx + " sourceDuration " + sourceDuration);
                }
            }
        }
        return null;
    }

    private static double effectiveLengthBeats(Map<String, Object> event, Patch patch) {
        if (patch.lengthBeats != null) return patch.lengthBeats;
        double length = finiteOr(event.get("lengthBeats"), Double.NaN);
        if (patch.hasTempo && patch.keepEnd) {
            double startSec = finiteOr(event.get("startSeconds"), Double.NaN);
            double endSec = finiteOr(event.get("endSeconds"), Double.NaN);
            if (Double.isFinite(startSec) && Double.isFinite(endSec) && endSec > startSec) {
                return (endSec - startSec) * patch.tempo / 60.0;
            }
        }
        return length;
    }

    private static double maxLengthBeats(Map<String, Object> event, Patch patch) {
        double tempo = finiteOr(event.get("tempo"), Double.NaN);
        double sourceDuration = finiteOr(event.get("sourceDuration"), Double.NaN);
        if (!Double.isFinite(tempo) || tempo <= 0.0 || !Double.isFinite(sourceDuration)) {
            return Double.NaN;
        }
        if (patch.contentStartBeat != null) {
            double startSec = patch.contentStartBeat * 60.0 / tempo;
            double remaining = Math.max(0.0, sourceDuration - startSec);
            return remaining * tempo / 60.0;
        }
        double length = finiteOr(event.get("lengthBeats"), Double.NaN);
        double startSec = finiteOr(event.get("startSeconds"), 0.0);
        double endSec = finiteOr(event.get("endSeconds"), startSec);
        double consumedEnd = Math.max(startSec, endSec);
        double extraSec = Math.max(0.0, sourceDuration - consumedEnd);
        if (!Double.isFinite(length)) return Double.NaN;
        return length + extraSec * tempo / 60.0;
    }

    private static String effectiveMode(Map<String, Object> event, Patch patch, boolean applied) {
        String mode;
        if (!applied && patch != null && patch.mode != null) {
            mode = patch.mode.trim().toUpperCase(java.util.Locale.ROOT);
        } else {
            Object value = event.get("mode");
            mode = value == null ? null : String.valueOf(value);
        }
        if (!applied && patch != null && patch.hasTempo && "RAW".equalsIgnoreCase(mode)) {
            return "STRETCH";
        }
        return mode;
    }

    private static List<Map<String, Object>> modeWarnings(
            List<Map<String, Object>> events,
            List<Integer> selected,
            Patch patch,
            boolean applied) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        if (patch == null) return warnings;
        List<String> trimFields = new ArrayList<>();
        if (patch.sampleStopTime != null) trimFields.add("sampleStopTime");
        if (patch.sampleStopFadeTime != null) trimFields.add("sampleStopFadeTime");
        List<String> warpFields = new ArrayList<>();
        if (patch.preserveFormants != null) warpFields.add("preserveFormants");
        if (patch.preserveTransientsMode != null) warpFields.add("preserveTransientsMode");
        if (patch.transientRate != null) warpFields.add("transientRate");
        if (patch.warpGrainSize != null) warpFields.add("warpGrainSize");
        if (patch.warpTailMode != null) warpFields.add("warpTailMode");
        if (patch.previewOnsets != null) warpFields.add("previewOnsets");
        if (patch.onsetThreshold != null) warpFields.add("onsetThreshold");
        if (patch.formantEnvelopeResolution != null) warpFields.add("formantEnvelopeResolution");
        if (trimFields.isEmpty() && warpFields.isEmpty()) return warnings;
        for (int idx : selected) {
            if (idx < 0 || idx >= events.size()) continue;
            Map<String, Object> event = events.get(idx);
            String mode = effectiveMode(event, patch, applied);
            if (mode == null || mode.isEmpty()) continue;
            boolean raw = "RAW".equalsIgnoreCase(mode);
            if (raw && !warpFields.isEmpty()) {
                warnings.add(inactiveFieldWarning(idx, mode, warpFields,
                        "warp/formant options apply only to stretch modes; event mode is RAW"));
            }
            if (!raw && !trimFields.isEmpty()) {
                warnings.add(inactiveFieldWarning(idx, mode, trimFields,
                        "sampleStopTime/sampleStopFadeTime apply only in RAW mode; event mode is " + mode));
            }
        }
        return warnings;
    }

    private static Map<String, Object> inactiveFieldWarning(
            int eventIndex, String mode, List<String> fields, String message) {
        Map<String, Object> warning = new LinkedHashMap<>();
        warning.put("eventIndex", eventIndex);
        warning.put("code", "field_inactive_in_mode");
        warning.put("fields", fields);
        warning.put("mode", mode);
        warning.put("message", message);
        return warning;
    }

    private static double gainStoredFromDb(double gainDb) {
        double linear = Math.pow(10.0, gainDb / 20.0);
        return Math.cbrt(linear);
    }

    /**
     * Replace an event expression curve with a single constant point at the
     * event's content start. The stored value is the expression's domain value
     * (semitones for transpose, pan in -1..1, cube-root linear gain for amplitude).
     */
    private static void setExpressionConstant(Object wvq, Object event, String name, double domainValue) throws Exception {
        Object lane = call(wvq, "v3W", name, true);
        List<?> existing = new ArrayList<>(asList(call(lane, "eU_")));
        for (Object point : existing) {
            call(lane, "vyf", point, false);
        }
        Object range = call(lane, "MZO");
        double normalized = ((Number) call(range, "vyf", domainValue)).doubleValue();
        double atBeat = finiteOr(callOptional(event, "n3U"), 0.0);
        Object point = call(lane, "v3W", atBeat, normalized, 0.0, (Object) null);
        call(lane, "vyf", point, true, true);
    }

    private static boolean hasOtherEdits(Patch p) {
        return p.mode != null || p.reverse != null || p.startBeat != null || p.lengthBeats != null
                || p.contentStartBeat != null || p.sampleStopTime != null || p.sampleStopFadeTime != null
                || p.fadeInTime != null || p.fadeOutTime != null || p.fadeInShape != null
                || p.fadeOutShape != null || p.fadeInCenterGain != null || p.fadeOutCenterGain != null
                || p.fadeInCurveExponent != null || p.fadeOutCurveExponent != null
                || p.repeatCrossfade != null || p.preserveFormants != null || p.previewOnsets != null
                || p.preserveTransientsMode != null || p.transientRate != null
                || p.warpGrainSize != null || p.warpTailMode != null || p.onsetThreshold != null
                || p.formantEnvelopeResolution != null || p.gainDb != null || p.transpose != null
                || p.pan != null;
    }

    private static boolean hasMultiWarpCollapse(List<Map<String, Object>> events, List<Integer> selected) {
        for (int idx : selected) {
            if (idx < 0 || idx >= events.size()) continue;
            Object wp = events.get(idx).get("warpPoints");
            if (wp instanceof Number n && n.intValue() > 2) return true;
        }
        return false;
    }

    private static boolean isTempoVerified(List<Map<String, Object>> events, List<Integer> selected, double targetTempo) {
        if (selected.isEmpty() || events.isEmpty()) return false;
        for (int idx : selected) {
            if (idx < 0 || idx >= events.size()) return false;
            Map<String, Object> event = events.get(idx);
            Object tempo = event.get("tempo");
            if (!(tempo instanceof Number) || !Double.isFinite(((Number) tempo).doubleValue())) return false;
            if (Math.abs(((Number) tempo).doubleValue() - targetTempo) > 0.05) return false;
            if (Boolean.TRUE.equals(event.get("raw"))) return false;
        }
        return true;
    }

    private static boolean verifyPatch(List<Map<String, Object>> after, List<Integer> selected, Patch p) {
        if (selected.isEmpty() || after.isEmpty()) return false;
        for (int idx : selected) {
            if (idx < 0 || idx >= after.size()) return false;
            Map<String, Object> e = after.get(idx);
            if (p.hasTempo) {
                if (!close(e.get("tempo"), p.tempo, 0.05)) return false;
                if (p.keepEnd) {
                    // Set Event Tempo preserves the audio end; length may change.
                }
                if (Boolean.TRUE.equals(e.get("raw"))) return false;
            }
            if (p.mode != null && !p.mode.equalsIgnoreCase(String.valueOf(e.get("mode")))) return false;
            if (p.reverse != null && !p.reverse.equals(e.get("reverse"))) return false;
            if (p.startBeat != null && !close(e.get("startBeat"), p.startBeat, 0.01)) return false;
            if (p.lengthBeats != null && !close(e.get("lengthBeats"), p.lengthBeats, 0.05)) return false;
            if (p.contentStartBeat != null && !close(e.get("contentStartBeat"), p.contentStartBeat, 0.05)) return false;
            if (p.sampleStopTime != null && !close(e.get("sampleStopTime"), p.sampleStopTime, 0.01)) return false;
            if (p.sampleStopFadeTime != null && !close(e.get("sampleStopFadeTime"), p.sampleStopFadeTime, 0.01)) return false;
            if (p.fadeInTime != null && !close(e.get("fadeInTime"), p.fadeInTime, 0.01)) return false;
            if (p.fadeOutTime != null && !close(e.get("fadeOutTime"), p.fadeOutTime, 0.01)) return false;
            if (p.fadeInShape != null && !p.fadeInShape.equalsIgnoreCase(String.valueOf(e.get("fadeInShape")))) return false;
            if (p.fadeOutShape != null && !p.fadeOutShape.equalsIgnoreCase(String.valueOf(e.get("fadeOutShape")))) return false;
            if (p.fadeInCenterGain != null && !close(e.get("fadeInCenterGain"), p.fadeInCenterGain, 0.01)) return false;
            if (p.fadeOutCenterGain != null && !close(e.get("fadeOutCenterGain"), p.fadeOutCenterGain, 0.01)) return false;
            if (p.fadeInCurveExponent != null && !close(e.get("fadeInCurveExponent"), p.fadeInCurveExponent, 0.01)) return false;
            if (p.fadeOutCurveExponent != null && !close(e.get("fadeOutCurveExponent"), p.fadeOutCurveExponent, 0.01)) return false;
            if (p.repeatCrossfade != null && !close(e.get("repeatCrossfade"), p.repeatCrossfade, 0.01)) return false;
            if (p.preserveFormants != null && !p.preserveFormants.equals(e.get("preserveFormants"))) return false;
            if (p.previewOnsets != null && !p.previewOnsets.equals(e.get("previewOnsets"))) return false;
            if (p.preserveTransientsMode != null && !p.preserveTransientsMode.equalsIgnoreCase(String.valueOf(e.get("preserveTransientsMode")))) return false;
            if (p.transientRate != null && !p.transientRate.equalsIgnoreCase(String.valueOf(e.get("transientRate")))) return false;
            if (p.warpGrainSize != null && !p.warpGrainSize.equalsIgnoreCase(String.valueOf(e.get("warpGrainSize")))) return false;
            if (p.warpTailMode != null && !p.warpTailMode.equalsIgnoreCase(String.valueOf(e.get("warpTailMode")))) return false;
            if (p.onsetThreshold != null && !close(e.get("onsetThreshold"), p.onsetThreshold, 0.01)) return false;
            if (p.formantEnvelopeResolution != null
                    && !close(e.get("formantEnvelopeResolution"), p.formantEnvelopeResolution, 0.5)) return false;
            if (p.gainDb != null && !close(e.get("gainDb"), p.gainDb, 0.05)) return false;
            if (p.transpose != null && !close(e.get("transpose"), p.transpose, 0.05)) return false;
            if (p.pan != null && !close(e.get("pan"), p.pan, 0.05)) return false;
        }
        return true;
    }

    private static boolean close(Object value, double expected, double tolerance) {
        if (!(value instanceof Number)) return false;
        double actual = ((Number) value).doubleValue();
        return Double.isFinite(actual) && Math.abs(actual - expected) <= tolerance;
    }

    private static Patch parsePatch(Map<String, Object> req) {
        Patch p = new Patch();
        if (has(req, "tempo")) {
            p.hasTempo = true;
            p.tempo = doubleField(req, "tempo", Double.NaN);
        }
        p.keepEnd = boolField(req, "keepEnd", true);
        p.mode = stringField(req, "mode", null);
        p.reverse = boolFieldOrNull(req, "reverse");
        p.startBeat = doubleFieldOrNull(req, "startBeat");
        p.lengthBeats = doubleFieldOrNull(req, "lengthBeats");
        p.contentStartBeat = doubleFieldOrNull(req, "contentStartBeat");
        p.sampleStopTime = doubleFieldOrNull(req, "sampleStopTime");
        p.sampleStopFadeTime = doubleFieldOrNull(req, "sampleStopFadeTime");
        p.fadeInTime = doubleFieldOrNull(req, "fadeInTime");
        p.fadeOutTime = doubleFieldOrNull(req, "fadeOutTime");
        p.fadeInShape = stringField(req, "fadeInShape", null);
        p.fadeOutShape = stringField(req, "fadeOutShape", null);
        p.fadeInCenterGain = doubleFieldOrNull(req, "fadeInCenterGain");
        p.fadeOutCenterGain = doubleFieldOrNull(req, "fadeOutCenterGain");
        p.fadeInCurveExponent = doubleFieldOrNull(req, "fadeInCurveExponent");
        p.fadeOutCurveExponent = doubleFieldOrNull(req, "fadeOutCurveExponent");
        p.repeatCrossfade = doubleFieldOrNull(req, "repeatCrossfade");
        p.preserveFormants = boolFieldOrNull(req, "preserveFormants");
        p.previewOnsets = boolFieldOrNull(req, "previewOnsets");
        p.preserveTransientsMode = stringField(req, "preserveTransientsMode", null);
        p.transientRate = stringField(req, "transientRate", null);
        p.warpGrainSize = stringField(req, "warpGrainSize", null);
        p.warpTailMode = stringField(req, "warpTailMode", null);
        p.onsetThreshold = doubleFieldOrNull(req, "onsetThreshold");
        p.formantEnvelopeResolution = intFieldOrNull(req, "formantEnvelopeResolution");
        p.gainDb = doubleFieldOrNull(req, "gainDb");
        p.transpose = doubleFieldOrNull(req, "transpose");
        p.pan = doubleFieldOrNull(req, "pan");
        return p;
    }

    private static Object enumValue(ClassLoader loader, String className, String name) throws Exception {
        if (name == null) return null;
        Class<?> c = Class.forName(className, false, loader);
        try {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class) c, name.trim().toUpperCase(java.util.Locale.ROOT));
            return value;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unsupported " + className + " value '" + name + "'");
        }
    }

    private static String enumName(Object value) {
        if (value == null) return null;
        if (value instanceof Enum<?> e) return e.name();
        return String.valueOf(value);
    }

    private static String response(
            boolean ok,
            boolean arranger,
            String clipClass,
            boolean apply,
            double tempo,
            boolean keepEnd,
            Object[] undo,
            List<Map<String, Object>> before,
            List<Map<String, Object>> after,
            boolean verified) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":").append(ok);
        sb.append(",\"target\":").append(Json.quote(arranger ? "arranger_cursor" : "launcher"));
        sb.append(",\"clipClass\":").append(Json.quote(clipClass));
        sb.append(",\"apply\":").append(apply);
        if (apply) {
            sb.append(",\"requestedTempo\":").append(Double.isFinite(tempo) ? tempo : "null");
            sb.append(",\"keepEnd\":").append(keepEnd);
            if (undo != null) {
                sb.append(",\"undo\":{\"label\":").append(Json.quote(String.valueOf(undo[0])))
                        .append(",\"started\":").append(undo[1])
                        .append(",\"committed\":").append(undo[2]).append('}');
            }
            sb.append(",\"verified\":").append(verified);
        }
        sb.append(",\"before\":").append(eventsJson(before));
        if (apply) sb.append(",\"after\":").append(eventsJson(after));
        sb.append('}');
        return sb.toString();
    }

    private static String eventsResponse(
            boolean ok,
            boolean arranger,
            String clipClass,
            boolean apply,
            String label,
            List<Integer> selected,
            Patch patch,
            Object[] undo,
            List<Map<String, Object>> before,
            List<Map<String, Object>> after,
            boolean verified,
            List<Map<String, Object>> warnings) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":").append(ok);
        sb.append(",\"target\":").append(Json.quote(arranger ? "arranger_cursor" : "launcher"));
        sb.append(",\"clipClass\":").append(Json.quote(clipClass));
        sb.append(",\"apply\":").append(apply);
        sb.append(",\"eventIndexes\":").append(selected);
        if (apply) {
            if (patch.hasTempo) {
                sb.append(",\"requestedTempo\":").append(Double.isFinite(patch.tempo) ? patch.tempo : "null");
                sb.append(",\"keepEnd\":").append(patch.keepEnd);
            }
            if (undo != null) {
                sb.append(",\"undo\":{\"label\":").append(Json.quote(String.valueOf(undo[0])))
                        .append(",\"started\":").append(undo[1])
                        .append(",\"committed\":").append(undo[2]).append('}');
            }
            sb.append(",\"verified\":").append(verified);
        }
        sb.append(",\"warnings\":").append(jsonValue(warnings == null ? List.of() : warnings));
        sb.append(",\"before\":").append(eventsJson(before));
        if (apply) sb.append(",\"after\":").append(eventsJson(after));
        sb.append('}');
        return sb.toString();
    }

    private static String eventsJson(List<Map<String, Object>> events) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            Map<String, Object> e = events.get(i);
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : e.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(entry.getKey())).append(':').append(jsonValue(entry.getValue()));
            }
            sb.append('}');
        }
        return sb.append(']').toString();
    }

    private static String jsonValue(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean || value instanceof String) {
            return value instanceof Boolean ? value.toString() : Json.quote((String) value);
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? n.toString() : "null";
        }
        if (value instanceof Enum<?> e) return Json.quote(e.name());
        if (value instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(String.valueOf(entry.getKey()))).append(':').append(jsonValue(entry.getValue()));
            }
            return sb.append('}').toString();
        }
        if (value instanceof Iterable<?> it) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : it) {
                if (!first) sb.append(',');
                first = false;
                sb.append(jsonValue(item));
            }
            return sb.append(']').toString();
        }
        return Json.quote(String.valueOf(value));
    }

    private static Result fail(int status, String code, String message) {
        return new Result(status, "{\"ok\":false,\"error\":" + Json.quote(code)
                + ",\"message\":" + Json.quote(message) + "}");
    }

    private static Object findField(Object target, String name) {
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

    private static Object callOptional(Object target, String name, Object... args) {
        try {
            return call(target, name, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object call(Object target, String name, Object... args) throws Exception {
        if (target == null) throw new NullPointerException("target is null for " + name);
        Method m = findMethod(target.getClass(), name, args);
        if (m == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name + "/" + args.length);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static Method findMethod(Class<?> start, String name, Object... args) {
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

    private static int score(Class<?>[] paramTypes, Object[] args) {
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

    private static Class<?> wrapper(Class<?> primitive) {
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

    private static boolean isNumeric(Class<?> p) {
        return p == byte.class || p == short.class || p == int.class || p == long.class
                || p == float.class || p == double.class;
    }

    private static List<?> asList(Object value) {
        if (value instanceof List<?> list) return list;
        if (value instanceof Iterable<?> it) {
            List<Object> out = new ArrayList<>();
            for (Object o : it) out.add(o);
            return out;
        }
        throw new IllegalArgumentException("expected List, got " + (value == null ? "null" : value.getClass().getName()));
    }

    private static double number(Object target, String name) throws Exception {
        Object v = call(target, name);
        return v instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static double finiteOr(Object value, double fallback) {
        if (value instanceof Number n && Double.isFinite(n.doubleValue())) return n.doubleValue();
        return fallback;
    }

    private static Integer intOrNull(Object value) {
        if (value instanceof Number n) return n.intValue();
        return null;
    }

    private static boolean has(Map<String, Object> m, String key) {
        return m.containsKey(key) && m.get(key) != null;
    }

    private static String stringField(Map<String, Object> m, String key, String def) {
        if (!has(m, key)) return def;
        return String.valueOf(m.get(key));
    }

    private static double doubleField(Map<String, Object> m, String key, double def) {
        if (!has(m, key)) return def;
        Object v = m.get(key);
        if (v instanceof Number n) return n.doubleValue();
        return Double.parseDouble(String.valueOf(v).trim());
    }

    private static Double doubleFieldOrNull(Map<String, Object> m, String key) {
        if (!has(m, key)) return null;
        double d = doubleField(m, key, Double.NaN);
        if (!Double.isFinite(d)) throw new IllegalArgumentException(key + " must be a finite number");
        return d;
    }

    private static int intField(Map<String, Object> m, String key, int def) {
        if (!has(m, key)) return def;
        Object v = m.get(key);
        if (v instanceof Number n) return n.intValue();
        return (int) Math.round(Double.parseDouble(String.valueOf(v).trim()));
    }

    private static Integer intFieldOrNull(Map<String, Object> m, String key) {
        if (!has(m, key)) return null;
        return intField(m, key, 0);
    }

    private static boolean boolField(Map<String, Object> m, String key, boolean def) {
        if (!has(m, key)) return def;
        Object v = m.get(key);
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        return s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("yes");
    }

    private static Boolean boolFieldOrNull(Map<String, Object> m, String key) {
        if (!has(m, key)) return null;
        return boolField(m, key, false);
    }
}
