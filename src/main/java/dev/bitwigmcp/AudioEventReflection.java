package dev.bitwigmcp;

import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ControllerHost;
import dev.bitwigmcp.reflect.DocumentThread;
import dev.bitwigmcp.reflect.ReflectionRuntime;
import dev.bitwigmcp.reflect.ReflectionUnavailable;
import dev.bitwigmcp.reflect.Symbols;
import dev.bitwigmcp.reflect.UndoTransaction;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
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
 * These are obfuscated internal classes and are hardware/version specific. The
 * class and method map now lives in data-driven profiles
 * ({@code /profiles/*.json}); every entry point is gate-checked through
 * {@link ReflectionRuntime} and resolves symbols lazily via that profile.
 */
final class AudioEventReflection {
    static final String TEMPO_UNDO_LABEL = "Set Event Tempo";
    static final String EDIT_UNDO_LABEL = "Edit Audio Event";

    static final class Result {
        final int status;
        final String body;

        Result(int status, String body) {
            this.status = status;
            this.body = body;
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
        DocumentThread.runNow(runnable);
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
            Class<?> kfjClass = ReflectionRuntime.classFor("KFJ", loader);
            Method b1hApply = ReflectionRuntime.resolveOp("tempo.apply", loader);

            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, TEMPO_UNDO_LABEL);
            } catch (UndoTransaction.Refused r) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }
            boolean started = true;
            boolean committed = false;
            try {
                for (EventRef ref : refs) {
                    if (eventIndex >= 0 && ref.index != eventIndex) continue;
                    if (!kfjClass.isInstance(ref.content)) {
                        tx.abortQuietly();
                        return fail(501, "reflection_unavailable", "unexpected clip content class: " + ref.content.getClass().getName());
                    }
                    b1hApply.invoke(null, List.of(ref.event), ref.content, tempo, keepEnd);
                }
            } catch (Throwable t) {
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = tx.commit();

            List<Map<String, Object>> after = readEvents(ctx.clip);
            boolean verified = isTempoVerified(after, selected, tempo);
            return new Result(200, response(true, arranger, clipClass, apply, tempo, keepEnd,
                    new Object[] {TEMPO_UNDO_LABEL, started, committed}, before, after, verified));
        } catch (ReflectionUnavailable e) {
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
            Class<?> kfjClass = ReflectionRuntime.classFor("KFJ", loader);

            // Resolve enums before starting the transaction so unknown names fail cleanly.
            Object modeEnum = patch.mode == null ? null : enumValue(loader, "xNw", patch.mode);
            Object fadeInShape = patch.fadeInShape == null ? null : enumValue(loader, "tMn", patch.fadeInShape);
            Object fadeOutShape = patch.fadeOutShape == null ? null : enumValue(loader, "tMn", patch.fadeOutShape);
            Object preserveTransients = patch.preserveTransientsMode == null
                    ? null : enumValue(loader, "LPO", patch.preserveTransientsMode);
            Object transientRate = patch.transientRate == null ? null : enumValue(loader, "Zco", patch.transientRate);
            Object warpGrainSize = patch.warpGrainSize == null ? null : enumValue(loader, "j1w", patch.warpGrainSize);
            Object warpTailMode = patch.warpTailMode == null ? null : enumValue(loader, "FhA", patch.warpTailMode);

            if (patch.hasTempo) {
                for (EventRef ref : refs) {
                    if (!selected.contains(ref.index)) continue;
                    if (!kfjClass.isInstance(ref.content)) {
                        return fail(501, "reflection_unavailable", "unexpected clip content class: " + ref.content.getClass().getName());
                    }
                }
            }

            Method b1hApply = ReflectionRuntime.resolveOp("tempo.apply", loader);
            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, label);
            } catch (UndoTransaction.Refused r) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }
            boolean started = true;
            boolean committed = false;
            try {
                for (EventRef ref : refs) {
                    if (eventIndex >= 0 && ref.index != eventIndex) continue;
                    applyEventPatch(ref.event, ref.content, patch, modeEnum, fadeInShape, fadeOutShape,
                            preserveTransients, transientRate, warpGrainSize, warpTailMode, b1hApply);
                }
            } catch (Throwable t) {
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = tx.commit();

            List<Map<String, Object>> after = readEvents(ctx.clip);
            boolean verified = verifyPatch(after, selected, patch);
            List<Map<String, Object>> warnings = modeWarnings(after, selected, patch, true);
            return new Result(200, eventsResponse(true, arranger, clipClass, apply, label, selected, patch,
                    new Object[] {label, started, committed}, before, after, verified, warnings));
        } catch (ReflectionUnavailable e) {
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
        } catch (ReflectionUnavailable e) {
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

            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, label);
            } catch (UndoTransaction.Refused r) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }
            boolean started = true;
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
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = tx.commit();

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
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static Result executeSplit(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "split requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for split");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            double clipStart = finiteOr(before.get("startBeat"), Double.NaN);
            double clipEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(clipStart) || !Double.isFinite(clipEnd) || !(clipEnd > clipStart)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }
            List<Double> beats = parseSplitBeats(req, clipStart, clipEnd);
            if (beats.isEmpty()) {
                return fail(400, "bad_request", "beat or beats is required");
            }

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

            List<Map<String, Object>> expected = splitChunkRanges(clipStart, clipEnd, beats);
            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", target.arrangerSelected ? "arranger_cursor" : "arranger_clip");
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("beats", beats);
                root.put("expectedChunks", expected);
                root.put("before", before);
                root.put("warnings", List.of());
                return new Result(200, jsonValue(root));
            }

            int clipCountBefore = arrangerClipsForTrack(target.arrangerTrackTarget).size();
            for (Object other : arrangerClipsForTrack(target.arrangerTrackTarget)) {
                if (other == ctx.clip) continue;
                double s = finiteOr(callOptional(other, "nCr"), Double.NaN);
                double e = finiteOr(callOptional(other, "Rlz"), Double.NaN);
                if (!Double.isFinite(s) || !Double.isFinite(e)) continue;
                for (double beat : beats) {
                    if (beat > s + 1e-6 && beat < e - 1e-6) {
                        return fail(409, "split_conflict", "beat " + beat
                                + " is also strictly inside another clip on the same track ["
                                + s + ", " + e + "]");
                    }
                }
            }
            // Arrangement playlist (5.2: cyG.fDr().mCZ() -> pp). Native multi-time split:
            // pp.v3W(double[] times, Jh) delegates to YGZ.vyf(CtZ, [pp], times, times, 0, Jh),
            // which wraps all splits in one Eke transaction (label event.operations.slice.split
            // or event.operations.slice.split_at_interval) — mirroring the UI slice/split path.
            Object timeline = call(target.arrangerTrackTarget, "fDr");
            Object playlist = call(timeline, "mCZ");
            double[] beatArray = new double[beats.size()];
            for (int i = 0; i < beats.size(); i++) beatArray[i] = beats.get(i);
            call(playlist, "v3W", beatArray, null);
            List<Double> appliedBeats = new ArrayList<>(beats);

            List<Object> afterClips = arrangerClipsForTrack(target.arrangerTrackTarget);
            List<Map<String, Object>> chunks = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            for (int i = 0; i < afterClips.size(); i++) {
                Map<String, Object> row = arrangerClipRow(i, afterClips.get(i), false);
                double s = finiteOr(row.get("startBeat"), Double.NaN);
                double e = finiteOr(row.get("endBeat"), Double.NaN);
                if (Double.isFinite(s) && Double.isFinite(e)
                        && s >= clipStart - 1e-3 && e <= clipEnd + 1e-3) {
                    chunks.add(row);
                }
            }
            boolean verified = true;
            if (chunks.size() != expected.size()) {
                verified = false;
                warnings.add("expected " + expected.size() + " chunks in [" + clipStart + ", " + clipEnd
                        + "] but found " + chunks.size());
            } else {
                for (int i = 0; i < chunks.size(); i++) {
                    Map<String, Object> exp = expected.get(i);
                    Map<String, Object> act = chunks.get(i);
                    if (!close(act.get("startBeat"), finiteOr(exp.get("startBeat"), Double.NaN), 1e-3)
                            || !close(act.get("endBeat"), finiteOr(exp.get("endBeat"), Double.NaN), 1e-3)) {
                        verified = false;
                        warnings.add("chunk " + i + " bounds mismatch: expected ["
                                + exp.get("startBeat") + ", " + exp.get("endBeat") + "] but got ["
                                + act.get("startBeat") + ", " + act.get("endBeat") + "]");
                    }
                }
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", target.arrangerSelected ? "arranger_cursor" : "arranger_clip");
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("beats", appliedBeats);
            root.put("clipCountBefore", clipCountBefore);
            root.put("clipCountAfter", afterClips.size());
            root.put("before", before);
            root.put("expectedChunks", expected);
            root.put("chunks", chunks);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static List<Double> parseSplitBeats(Map<String, Object> req, double clipStart, double clipEnd) {
        List<Double> raw = new ArrayList<>();
        if (has(req, "beat")) raw.add(parseBeatValue(req.get("beat"), "beat"));
        if (has(req, "beats")) {
            Object v = req.get("beats");
            if (v instanceof Iterable<?> it) {
                int i = 0;
                for (Object item : it) raw.add(parseBeatValue(item, "beats[" + (i++) + "]"));
            } else {
                raw.add(parseBeatValue(v, "beats"));
            }
        }
        if (raw.isEmpty()) return List.of();
        raw.sort(Double::compare);
        List<Double> beats = new ArrayList<>();
        for (double b : raw) {
            if (beats.isEmpty() || Math.abs(b - beats.get(beats.size() - 1)) > 1e-6) beats.add(b);
        }
        for (double b : beats) {
            if (!(b > clipStart + 1e-6 && b < clipEnd - 1e-6)) {
                throw new IllegalArgumentException("beat " + b + " is outside clip bounds ["
                        + clipStart + ", " + clipEnd + "]; split must be strictly inside the clip");
            }
        }
        return beats;
    }

    private static double parseBeatValue(Object v, String name) {
        double d;
        if (v instanceof Number n) {
            d = n.doubleValue();
        } else {
            try {
                d = Double.parseDouble(String.valueOf(v).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(name + " must be a number");
            }
        }
        if (!Double.isFinite(d) || d < 0.0) {
            throw new IllegalArgumentException(name + " must be a finite number >= 0");
        }
        return d;
    }

    /**
     * Splits the comp-region timeline of an audio Arrangement clip (comping take lanes).
     *
     * <p>5.2 model path: {@code VFo.Pt1()} -> {@code lNT} (audio content timeline);
     * {@code lNT.eib()} -> {@code bSG} (comp-region timeline, an FcY timeline). Comp
     * regions are {@code lT2} events in {@code bSG.eU_()} with clip-local bounds
     * {@code nCr()/Rlz()/JZG()} and a selected take {@code AVf()} -> {@code YWz}.
     * The native split is {@code LKs.vyf(double[] times, Pxp)} on {@code bSG}, which
     * delegates to {@code YGZ.vyf(CtZ, [bSG], times, times, 0, Jh)} — the same generic
     * multi-time splitter used by Arrangement clip split; it runs in one {@code Eke}
     * transaction. Times are clip-local beats (0..clip length).</p>
     */
    static Result executeCompSplit(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp split requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp split");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp/take split requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            Object timeline = lnt == null ? null : callOptional(lnt, "eib");
            if (timeline == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no comp-region timeline (VFo.Pt1().eib() is null)");
            }
            List<Map<String, Object>> regionsBefore = readCompRegions(timeline);
            if (regionsBefore.isEmpty()) {
                return fail(409, "no_comp_regions",
                        "clip has no comp regions to split; enable comping/take lanes and create a comp region first");
            }
            double clipStart = finiteOr(before.get("startBeat"), Double.NaN);
            double clipEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(clipStart) || !Double.isFinite(clipEnd) || !(clipEnd > clipStart)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }
            List<Double> localBeats = parseCompSplitBeats(req, clipStart, clipEnd);
            for (double local : localBeats) {
                int hits = 0;
                for (Map<String, Object> region : regionsBefore) {
                    double s = finiteOr(region.get("startBeat"), Double.NaN);
                    double e = finiteOr(region.get("endBeat"), Double.NaN);
                    if (Double.isFinite(s) && Double.isFinite(e)
                            && local > s + 1e-6 && local < e - 1e-6) {
                        hits++;
                    }
                }
                if (hits == 0) {
                    List<String> ranges = new ArrayList<>();
                    for (Map<String, Object> region : regionsBefore) {
                        ranges.add("[" + region.get("startBeat") + ", " + region.get("endBeat") + "]");
                    }
                    return fail(409, "not_in_comp_region", "local beat " + local
                            + " (global " + (clipStart + local)
                            + ") is not strictly inside any comp region: " + String.join(", ", ranges));
                }
            }

            List<Map<String, Object>> expected = expectedCompRegions(regionsBefore, localBeats);
            List<Double> globalBeats = new ArrayList<>();
            for (double local : localBeats) globalBeats.add(clipStart + local);
            int takesBefore = intValueOrNull(callOptional(lnt, "ZUJ"));

            List<Map<String, Object>> events = List.of();
            try {
                events = readEvents(ctx.clip);
            } catch (Throwable ignored) {
                // guards that need events will fail if requested
            }
            Result guard = checkGuards(req, ctx, events);
            if (guard != null) return guard;

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("beats", globalBeats);
                root.put("localBeats", localBeats);
                root.put("compRegionCountBefore", regionsBefore.size());
                root.put("takeCount", takesBefore);
                root.put("before", before);
                root.put("compRegionsBefore", regionsBefore);
                root.put("expectedRegions", expected);
                root.put("warnings", List.of());
                return new Result(200, jsonValue(root));
            }

            double[] beatArray = new double[localBeats.size()];
            for (int i = 0; i < localBeats.size(); i++) beatArray[i] = localBeats.get(i);
            // LKs.vyf(double[], Pxp) on bSG -> YGZ.vyf(CtZ, [bSG], times, times, 0, Jh).
            // Pxp is cast to Jh inside; null is safe (selection update only).
            call(timeline, "vyf", beatArray, null);

            List<Map<String, Object>> regionsAfter = readCompRegions(timeline);
            int takesAfter = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<String> warnings = new ArrayList<>();
            boolean verified = compareCompRegions(expected, regionsAfter, warnings);
            if (takesBefore >= 0 && takesAfter >= 0 && takesBefore != takesAfter) {
                verified = false;
                warnings.add("take count changed from " + takesBefore + " to " + takesAfter);
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("beats", globalBeats);
            root.put("localBeats", localBeats);
            root.put("compRegionCountBefore", regionsBefore.size());
            root.put("compRegionCountAfter", regionsAfter.size());
            root.put("takeCountBefore", takesBefore);
            root.put("takeCountAfter", takesAfter);
            root.put("before", before);
            root.put("compRegionsBefore", regionsBefore);
            root.put("expectedRegions", expected);
            root.put("regions", regionsAfter);
            root.put("compRegionsAfter", regionsAfter);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Reassigns the take used by a comp region in an audio Arrangement clip
     * (comping take lanes).
     *
     * <p>5.2 model path: {@code VFo.Pt1()} -> {@code lNT} (audio content timeline);
     * takes live in {@code lNT.eA_()} as {@code YWz} objects with {@code hkj()} name and
     * {@code GSO()} index; comp regions live in {@code bSG = lNT.eib()} as {@code lT2}
     * events ({@code bSG.eU_()}). The UI "Select Take" action is
     * {@code lNT.vyf(Wrd take, double start, double end, Pxp context, boolean select)}
     * (descriptor {@code (LWrd;DDLPxp;Z)V}). It opens its own undoable "Select Take"
     * operation, replaces the overlapping comp region with a new {@code lT2} bound to
     * the requested take, and optionally updates selection through {@code Pxp} ({@code null}
     * is safe headless). Start/end are clip-local beats matching an existing comp region.</p>
     */
    static Result executeCompTake(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp take assignment requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp take assignment");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp/take assignment requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            Object timeline = lnt == null ? null : callOptional(lnt, "eib");
            if (timeline == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no comp-region timeline (VFo.Pt1().eib() is null)");
            }
            List<Map<String, Object>> regionsBefore = readCompRegions(timeline);
            boolean createRegion = regionsBefore.isEmpty();
            if (createRegion
                    && !(has(req, "localStartBeat") && has(req, "localEndBeat"))
                    && !(has(req, "startBeat") && has(req, "endBeat"))) {
                return fail(409, "no_comp_regions",
                        "clip has no comp regions; pass explicit localStartBeat/localEndBeat (or startBeat/endBeat) to create one");
            }
            double clipStart = finiteOr(before.get("startBeat"), Double.NaN);
            double clipEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(clipStart) || !Double.isFinite(clipEnd) || !(clipEnd > clipStart)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }
            double clipLength = clipEnd - clipStart;

            int regionIndex;
            double localStart;
            double localEnd;
            if (createRegion) {
                if (has(req, "localStartBeat") && has(req, "localEndBeat")) {
                    localStart = parseBeatValue(req.get("localStartBeat"), "localStartBeat");
                    localEnd = parseBeatValue(req.get("localEndBeat"), "localEndBeat");
                } else {
                    localStart = parseBeatValue(req.get("startBeat"), "startBeat") - clipStart;
                    localEnd = parseBeatValue(req.get("endBeat"), "endBeat") - clipStart;
                }
                if (!(localEnd > localStart + 1e-6)) {
                    return fail(400, "bad_request", "region end beat " + localEnd
                            + " must be greater than start beat " + localStart);
                }
                if (localStart < -1e-6 || localEnd > clipLength + 1e-6) {
                    return fail(400, "bad_request", "region range [" + localStart + ", " + localEnd
                            + "] is outside clip-local bounds [0, " + clipLength + "]");
                }
                regionIndex = 0;
            } else {
                CompRegionSelection selection = resolveCompRegionSelection(
                        req, regionsBefore, clipStart, clipLength);
                if (selection.error != null) return selection.error;
                regionIndex = selection.index;
                localStart = selection.localStart;
                localEnd = selection.localEnd;
            }

            boolean hasTakeName = has(req, "take");
            boolean hasTakeIndex = has(req, "takeIndex");
            boolean hasTakeListIndex = has(req, "takeListIndex");
            if (!hasTakeName && !hasTakeIndex && !hasTakeListIndex) {
                return fail(400, "bad_request",
                        "take (name), takeIndex (GSO), or takeListIndex is required");
            }
            String takeName = hasTakeName ? stringField(req, "take", "") : null;
            Integer takeIndex = hasTakeIndex ? intFieldOrNull(req, "takeIndex") : null;
            Integer takeListIndex = hasTakeListIndex ? intFieldOrNull(req, "takeListIndex") : null;
            List<TakeRef> takes = readTakes(lnt);
            List<TakeRef> matches = new ArrayList<>();
            for (TakeRef t : takes) {
                if (takeName != null && !t.name.equals(takeName)) continue;
                if (takeIndex != null && t.index != takeIndex) continue;
                if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                matches.add(t);
            }
            if (matches.isEmpty()) {
                return fail(404, "take_not_found", "no take matches "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + "; available: " + takeNames(takes));
            }
            if (matches.size() > 1) {
                return fail(409, "ambiguous_take", "take selector "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + " matches " + matches.size() + " takes: " + takeNames(matches));
            }
            TakeRef chosen = matches.get(0);

            int takesBefore = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<Map<String, Object>> expected = createRegion
                    ? expectedCreatedCompTakeRegion(localStart, localEnd, chosen)
                    : expectedCompTakeRegions(regionsBefore, regionIndex, chosen);

            List<Map<String, Object>> events = List.of();
            try {
                events = readEvents(ctx.clip);
            } catch (Throwable ignored) {
                // guards that need events will fail if requested
            }
            Result guard = checkGuards(req, ctx, events);
            if (guard != null) return guard;

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("clipStartBeat", clipStart);
                root.put("clipEndBeat", clipEnd);
                root.put("regionIndex", regionIndex);
                root.put("localStartBeat", localStart);
                root.put("localEndBeat", localEnd);
                root.put("startBeat", clipStart + localStart);
                root.put("endBeat", clipStart + localEnd);
                root.put("take", takeJson(chosen));
                root.put("takeCount", takesBefore);
                root.put("compRegionCountBefore", regionsBefore.size());
                root.put("before", before);
                root.put("compRegionsBefore", regionsBefore);
                root.put("expectedRegions", expected);
                root.put("warnings", List.of());
                return new Result(200, jsonValue(root));
            }

            invokeSelectTake(lnt, chosen.obj, localStart, localEnd);

            List<Map<String, Object>> regionsAfter = readCompRegions(timeline);
            int takesAfter = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<String> warnings = new ArrayList<>();
            boolean verified = compareCompRegions(expected, regionsAfter, warnings);
            if (takesBefore >= 0 && takesAfter >= 0 && takesBefore != takesAfter) {
                verified = false;
                warnings.add("take count changed from " + takesBefore + " to " + takesAfter);
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("undoLabel", "Select Take");
            root.put("clipStartBeat", clipStart);
            root.put("clipEndBeat", clipEnd);
            root.put("regionIndex", regionIndex);
            root.put("localStartBeat", localStart);
            root.put("localEndBeat", localEnd);
            root.put("startBeat", clipStart + localStart);
            root.put("endBeat", clipStart + localEnd);
            root.put("take", takeJson(chosen));
            root.put("takeCountBefore", takesBefore);
            root.put("takeCountAfter", takesAfter);
            root.put("compRegionCountBefore", regionsBefore.size());
            root.put("compRegionCountAfter", regionsAfter.size());
            root.put("before", before);
            root.put("compRegionsBefore", regionsBefore);
            root.put("expectedRegions", expected);
            root.put("regions", regionsAfter);
            root.put("compRegionsAfter", regionsAfter);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Renames a comp take (take-lane label) in an audio Arrangement clip.
     *
     * <p>5.2 model path: {@code VFo.Pt1()} -> {@code lNT}; takes are {@code YWz}
     * objects in {@code lNT.eA_()} whose name is read with {@code hkj()} and set with
     * the public {@code vyf(String)} setter inherited from {@code WEy}. Renaming a
     * take updates the take lane label and any comp region bound to that take.</p>
     */
    static Result executeCompTakeRename(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp take rename requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp take rename");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp/take rename requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            if (lnt == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no content timeline (VFo.Pt1() is null)");
            }
            List<TakeRef> takesBefore = readTakes(lnt);
            if (takesBefore.isEmpty()) {
                return fail(409, "no_takes", "clip has no takes");
            }

            boolean hasTakeName = has(req, "take");
            boolean hasTakeIndex = has(req, "takeIndex");
            boolean hasTakeListIndex = has(req, "takeListIndex");
            if (!hasTakeName && !hasTakeIndex && !hasTakeListIndex) {
                return fail(400, "bad_request",
                        "take (name), takeIndex (GSO), or takeListIndex is required");
            }
            String takeName = hasTakeName ? stringField(req, "take", "") : null;
            Integer takeIndex = hasTakeIndex ? intFieldOrNull(req, "takeIndex") : null;
            Integer takeListIndex = hasTakeListIndex ? intFieldOrNull(req, "takeListIndex") : null;
            List<TakeRef> matches = new ArrayList<>();
            for (TakeRef t : takesBefore) {
                if (takeName != null && !t.name.equals(takeName)) continue;
                if (takeIndex != null && t.index != takeIndex) continue;
                if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                matches.add(t);
            }
            if (matches.isEmpty()) {
                return fail(404, "take_not_found", "no take matches "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + "; available: " + takeNames(takesBefore));
            }
            if (matches.size() > 1) {
                return fail(409, "ambiguous_take", "take selector "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + " matches " + matches.size() + " takes: " + takeNames(matches));
            }
            TakeRef chosen = matches.get(0);

            if (!has(req, "name")) {
                return fail(400, "bad_request", "name is required");
            }
            String newName = stringField(req, "name", "").trim();
            if (newName.isEmpty()) {
                return fail(400, "bad_request", "name must be non-empty");
            }
            boolean changed = !newName.equals(chosen.name);

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("takeListIndex", chosen.listIndex);
                root.put("before", takeJson(chosen));
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("name", newName);
                after.put("index", chosen.index >= 0 ? chosen.index : null);
                after.put("listIndex", chosen.listIndex);
                root.put("after", after);
                root.put("changed", changed);
                root.put("warnings", changed ? List.of() : List.of("no_change"));
                return new Result(200, jsonValue(root));
            }

            if (changed) {
                UndoTransaction tx;
                try {
                    tx = UndoTransaction.begin(ctx.document, "Rename Take");
                } catch (UndoTransaction.Refused e) {
                    return fail(409, "undo_refused", e.getMessage());
                } catch (UndoTransaction.Failed e) {
                    return fail(500, "undo_failed", e.getMessage());
                }
                try {
                    call(chosen.obj, "vyf", newName);
                } catch (Throwable t) {
                    tx.abortQuietly();
                    throw t;
                }
                tx.commit();
            }

            List<TakeRef> takesAfter = readTakes(lnt);
            TakeRef after = null;
            for (TakeRef t : takesAfter) {
                if (t.listIndex == chosen.listIndex) {
                    after = t;
                    break;
                }
            }
            List<String> warnings = new ArrayList<>();
            boolean verified = after != null && newName.equals(after.name)
                    && takesAfter.size() == takesBefore.size();
            if (!changed) warnings.add("no_change");
            if (!verified) warnings.add("take rename not reflected in readback");

            Object timeline = callOptional(lnt, "eib");
            List<Map<String, Object>> regionsAfter = timeline == null
                    ? List.of() : readCompRegions(timeline);

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("undoLabel", "Rename Take");
            root.put("takeListIndex", chosen.listIndex);
            root.put("before", takeJson(chosen));
            root.put("take", after == null ? null : takeJson(after));
            root.put("takeCountBefore", takesBefore.size());
            root.put("takeCountAfter", takesAfter.size());
            root.put("regions", regionsAfter);
            root.put("compRegionsAfter", regionsAfter);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Applies Bitwig's Set Event Tempo to one or more comp take contents.
     *
     * <p>5.2 model path: {@code VFo.Pt1()} -> {@code lNT}; takes {@code YWz} in
     * {@code lNT.eA_()} hold content {@code Cdu()} -> {@code QiB.MYv()} -> KFJ
     * slices -> {@code eU_()} audio events. Retiming the take content events
     * (unlike the clip's rendered audio-event slices) keeps the take/comp
     * structure intact.</p>
     */
    static Result executeCompTakeTempo(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp take tempo requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp take tempo");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> containerBefore = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(containerBefore.get("audio"))) {
                return fail(400, "not_audio_clip", "comp take tempo requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            if (lnt == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no content timeline (VFo.Pt1() is null)");
            }
            List<TakeRef> takesBefore = readTakes(lnt);
            if (takesBefore.isEmpty()) {
                return fail(409, "no_takes", "clip has no takes");
            }
            boolean allTakes = boolField(req, "allTakes", false);
            boolean hasTakeName = has(req, "take");
            boolean hasTakeIndex = has(req, "takeIndex");
            boolean hasTakeListIndex = has(req, "takeListIndex");
            if (!allTakes && !hasTakeName && !hasTakeIndex && !hasTakeListIndex) {
                return fail(400, "bad_request",
                        "take (name), takeIndex (GSO), takeListIndex, or allTakes=true is required");
            }
            if (allTakes && (hasTakeName || hasTakeIndex || hasTakeListIndex)) {
                return fail(400, "bad_request", "allTakes cannot be combined with a take selector");
            }
            String takeName = hasTakeName ? stringField(req, "take", "") : null;
            Integer takeIndex = hasTakeIndex ? intFieldOrNull(req, "takeIndex") : null;
            Integer takeListIndex = hasTakeListIndex ? intFieldOrNull(req, "takeListIndex") : null;
            List<TakeRef> selected = new ArrayList<>();
            for (TakeRef t : takesBefore) {
                if (allTakes) {
                    selected.add(t);
                    continue;
                }
                if (takeName != null && !t.name.equals(takeName)) continue;
                if (takeIndex != null && t.index != takeIndex) continue;
                if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                selected.add(t);
            }
            if (selected.isEmpty()) {
                return fail(404, "take_not_found", "no take matches "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + "; available: " + takeNames(takesBefore));
            }
            if (!allTakes && selected.size() > 1) {
                return fail(409, "ambiguous_take", "take selector "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + " matches " + selected.size() + " takes: " + takeNames(selected));
            }
            double tempo = doubleField(req, "tempo", Double.NaN);
            if (!Double.isFinite(tempo) || tempo < 20.0 || tempo > 9999.0) {
                return fail(400, "bad_request", "tempo must be in 20..9999");
            }
            boolean keepEnd = boolField(req, "keepEnd", true);
            boolean allowWarpCollapse = boolField(req, "allowWarpCollapse", false);
            boolean rescaleTiming = boolField(req, "rescaleTiming", true);

            List<Map<String, Object>> takesBeforeRows = new ArrayList<>();
            int selectedEventCount = 0;
            boolean multiWarp = false;
            for (TakeRef t : selected) {
                Map<String, Object> row = takeTempoRow(t);
                takesBeforeRows.add(row);
                Object evs = row.get("events");
                if (evs instanceof List<?> list) {
                    for (Object o : list) {
                        selectedEventCount++;
                        if (o instanceof Map<?, ?> m) {
                            Object wp = m.get("warpPoints");
                            if (wp instanceof Number n && n.intValue() > 2) multiWarp = true;
                        }
                    }
                }
            }
            if (selectedEventCount == 0) {
                return fail(409, "no_take_events", "selected take(s) have no audio events");
            }
            Object timeline = callOptional(lnt, "eib");
            List<Map<String, Object>> regionsBefore = timeline == null
                    ? List.of() : readCompRegions(timeline);
            List<Map<String, Object>> clipEventsBefore = readEvents(ctx.clip);

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(containerBefore.get("clipClass")));
                root.put("audio", containerBefore.get("audio"));
                root.put("apply", false);
                root.put("tempo", tempo);
                root.put("keepEnd", keepEnd);
                root.put("rescaleTiming", rescaleTiming);
                root.put("selectedTakeCount", selected.size());
                root.put("selectedEventCount", selectedEventCount);
                root.put("takesBefore", takesBeforeRows);
                root.put("takesAfter", takesBeforeRows);
                root.put("compRegionCountBefore", regionsBefore.size());
                root.put("compRegionCountAfter", regionsBefore.size());
                root.put("compRegionsBefore", regionsBefore);
                root.put("compRegionsAfter", regionsBefore);
                root.put("warnings", List.of());
                return new Result(200, jsonValue(root));
            }

            if (multiWarp && !allowWarpCollapse) {
                return fail(409, "warp_points_collapse",
                        "Set Event Tempo rewrites a multi-marker warp map into a linear two-anchor map; pass allowWarpCollapse=true to confirm");
            }

            ClassLoader loader = ctx.document.getClass().getClassLoader();
            Class<?> kfjClass = ReflectionRuntime.classFor("KFJ", loader);
            Method b1hApply = ReflectionRuntime.resolveOp("tempo.apply", loader);

            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, "Set Take Tempo");
            } catch (UndoTransaction.Refused e) {
                return fail(409, "undo_refused", e.getMessage());
            } catch (UndoTransaction.Failed e) {
                return fail(500, "undo_failed", e.getMessage());
            }
            try {
                for (int si = 0; si < selected.size(); si++) {
                    TakeRef t = selected.get(si);
                    double oldTempo = firstEventTempo(takesBeforeRows.get(si));
                    Object content = callOptional(t.obj, "Cdu");
                    if (content == null) continue;
                    Object slicesObj = callOptional(content, "MYv");
                    if (slicesObj == null) continue;
                    for (Object kfj : asList(slicesObj)) {
                        if (!kfjClass.isInstance(kfj)) {
                            tx.abortQuietly();
                            return fail(501, "reflection_unavailable",
                                    "unexpected take content slice class: " + kfj.getClass().getName());
                        }
                        Object evsObj = callOptional(kfj, "eU_");
                        if (evsObj == null) continue;
                        List<Object> events = new ArrayList<>();
                        for (Object ev : asList(evsObj)) events.add(ev);
                        if (events.isEmpty()) continue;
                        b1hApply.invoke(null, events, kfj, tempo, keepEnd);
                    }
                    if (rescaleTiming && Double.isFinite(oldTempo) && oldTempo > 0.0
                            && Math.abs(oldTempo - tempo) > 1e-9) {
                        double scale = tempo / oldTempo;
                        double start = finiteOr(callOptional(t.obj, "ZUz"), Double.NaN);
                        double len = finiteOr(callOptional(t.obj, "ACR"), Double.NaN);
                        double kho = finiteOr(callOptional(t.obj, "kHO"), Double.NaN);
                        if (Double.isFinite(start)) call(t.obj, "FMm", start * scale);
                        if (Double.isFinite(len)) call(t.obj, "Jfu", len * scale);
                        if (Double.isFinite(kho)) call(t.obj, "gEc", kho * scale);
                    }
                }
            } catch (Throwable t) {
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            tx.commit();

            List<TakeRef> takesAfter = readTakes(lnt);
            List<Map<String, Object>> takesAfterRows = new ArrayList<>();
            boolean verified = takesAfter.size() == takesBefore.size();
            for (TakeRef beforeT : selected) {
                TakeRef afterT = null;
                for (TakeRef t : takesAfter) {
                    if (t.listIndex == beforeT.listIndex) { afterT = t; break; }
                }
                if (afterT == null) {
                    verified = false;
                    continue;
                }
                Map<String, Object> row = takeTempoRow(afterT);
                takesAfterRows.add(row);
                Object evs = row.get("events");
                boolean any = false;
                if (evs instanceof List<?> list) {
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        Object evTempo = m.get("tempo");
                        if (evTempo instanceof Number n) {
                            any = true;
                            if (Math.abs(n.doubleValue() - tempo) > 0.05) verified = false;
                        }
                    }
                }
                if (!any) verified = false;
            }
            List<String> timingWarnings = new ArrayList<>();
            if (rescaleTiming) {
                for (int i = 0; i < selected.size() && i < takesAfterRows.size(); i++) {
                    Map<String, Object> beforeRow = takesBeforeRows.get(i);
                    Map<String, Object> afterRow = takesAfterRows.get(i);
                    double oldTempo = firstEventTempo(beforeRow);
                    if (!Double.isFinite(oldTempo) || oldTempo <= 0.0) continue;
                    double scale = tempo / oldTempo;
                    for (String key : List.of("startBeat", "lengthBeats", "khoBeat")) {
                        double b = finiteOr(beforeRow.get(key), Double.NaN);
                        double a = finiteOr(afterRow.get(key), Double.NaN);
                        if (Double.isFinite(b) && Double.isFinite(a)
                                && Math.abs(a - b * scale) > 0.05) {
                            timingWarnings.add("take_timing_not_scaled:"
                                    + beforeRow.get("name") + "." + key
                                    + " expected " + (Math.round(b * scale * 10000.0) / 10000.0)
                                    + " got " + (Math.round(a * 10000.0) / 10000.0));
                        }
                    }
                }
            }
            List<Map<String, Object>> regionsAfter = timeline == null
                    ? List.of() : readCompRegions(timeline);
            List<Map<String, Object>> clipEventsAfter = readEvents(ctx.clip);
            List<String> warnings = new ArrayList<>();
            warnings.addAll(timingWarnings);
            if (regionsAfter.size() != regionsBefore.size()) {
                warnings.add("comp_region_count_changed:" + regionsBefore.size() + "->" + regionsAfter.size());
            }
            if (clipEventsAfter.size() != clipEventsBefore.size()) {
                warnings.add("clip_event_count_changed:" + clipEventsBefore.size() + "->" + clipEventsAfter.size());
            }
            if (!verified) warnings.add("tempo not reflected in take readback");

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(containerBefore.get("clipClass")));
            root.put("audio", containerBefore.get("audio"));
            root.put("apply", true);
            root.put("tempo", tempo);
            root.put("keepEnd", keepEnd);
            root.put("rescaleTiming", rescaleTiming);
            root.put("undoLabel", "Set Take Tempo");
            root.put("undo", new Object[] {"Set Take Tempo", true, true});
            root.put("selectedTakeCount", selected.size());
            root.put("selectedEventCount", selectedEventCount);
            root.put("takesBefore", takesBeforeRows);
            root.put("takesAfter", takesAfterRows);
            root.put("takeCountBefore", takesBefore.size());
            root.put("takeCountAfter", takesAfter.size());
            root.put("compRegionCountBefore", regionsBefore.size());
            root.put("compRegionCountAfter", regionsAfter.size());
            root.put("compRegionsBefore", regionsBefore);
            root.put("compRegionsAfter", regionsAfter);
            root.put("clipEventCountBefore", clipEventsBefore.size());
            root.put("clipEventCountAfter", clipEventsAfter.size());
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Diagnostic one-double setter probe for a comp take object (YWz). Calls a
     * whitelisted numeric setter on the take inside an undo transaction and
     * reports the take timing getters before/after.
     */
    static Result executeCompTakeSetterProbe(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp take setter probe requires an Arrangement clip");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);
            Object lnt = callOptional(ctx.clip, "Pt1");
            if (lnt == null) return fail(409, "no_comp_timeline", "clip has no content timeline");
            List<TakeRef> takes = readTakes(lnt);
            if (takes.isEmpty()) return fail(409, "no_takes", "clip has no takes");
            String takeName = has(req, "take") ? stringField(req, "take", "") : null;
            Integer takeIndex = has(req, "takeIndex") ? intFieldOrNull(req, "takeIndex") : null;
            Integer takeListIndex = has(req, "takeListIndex") ? intFieldOrNull(req, "takeListIndex") : null;
            if (takeName == null && takeIndex == null && takeListIndex == null) {
                return fail(400, "bad_request", "take, takeIndex, or takeListIndex is required");
            }
            TakeRef chosen = null;
            for (TakeRef t : takes) {
                if (takeName != null && !t.name.equals(takeName)) continue;
                if (takeIndex != null && t.index != takeIndex) continue;
                if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                if (chosen != null) return fail(409, "ambiguous_take", "take selector matches multiple takes");
                chosen = t;
            }
            if (chosen == null) return fail(404, "take_not_found", "no take matches selector");
            String field = stringField(req, "field", "");
            List<String> allowed = List.of("TaW", "yFC", "gEc", "Jfu", "MYv", "ZUJ",
                    "FMm", "WJt", "iah", "rcj", "sJP", "v3W", "vyf");
            if (!allowed.contains(field)) {
                return fail(400, "bad_request", "field must be one of " + allowed);
            }
            double value = doubleField(req, "value", Double.NaN);
            if (!Double.isFinite(value)) return fail(400, "bad_request", "value is required");
            Map<String, Object> before = takeTimingProbeRow(chosen);
            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("apply", false);
                root.put("field", field);
                root.put("value", value);
                root.put("before", before);
                root.put("after", before);
                return new Result(200, jsonValue(root));
            }
            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, "Probe Take Field");
            } catch (UndoTransaction.Refused e) {
                return fail(409, "undo_refused", e.getMessage());
            } catch (UndoTransaction.Failed e) {
                return fail(500, "undo_failed", e.getMessage());
            }
            try {
                call(chosen.obj, field, value);
            } catch (Throwable t) {
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            tx.commit();
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("apply", true);
            root.put("field", field);
            root.put("value", value);
            root.put("before", before);
            root.put("after", takeTimingProbeRow(chosen));
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Sets the audio-event gain (the take's amplitude expression, stored as
     * cube-root-linear amplitude) on one or more comp takes. Body:
     * trackIndex/trackName + clipIndex (or arranger=true), take/takeIndex/
     * takeListIndex or allTakes=true, gainDb, optional apply (default false).
     */
    static Result executeCompTakeGain(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp take gain requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);
            Object lnt = callOptional(ctx.clip, "Pt1");
            if (lnt == null) {
                return fail(409, "no_comp_timeline", "clip has no content timeline (VFo.Pt1() is null)");
            }
            List<TakeRef> takes = readTakes(lnt);
            if (takes.isEmpty()) return fail(409, "no_takes", "clip has no takes");
            boolean allTakes = boolField(req, "allTakes", false);
            boolean hasTakeName = has(req, "take");
            boolean hasTakeIndex = has(req, "takeIndex");
            boolean hasTakeListIndex = has(req, "takeListIndex");
            if (!allTakes && !hasTakeName && !hasTakeIndex && !hasTakeListIndex) {
                return fail(400, "bad_request",
                        "take (name), takeIndex (GSO), takeListIndex, or allTakes=true is required");
            }
            String takeName = hasTakeName ? stringField(req, "take", "") : null;
            Integer takeIndex = hasTakeIndex ? intFieldOrNull(req, "takeIndex") : null;
            Integer takeListIndex = hasTakeListIndex ? intFieldOrNull(req, "takeListIndex") : null;
            List<TakeRef> selected = new ArrayList<>();
            for (TakeRef t : takes) {
                if (allTakes) {
                    selected.add(t);
                    continue;
                }
                if (takeName != null && !t.name.equals(takeName)) continue;
                if (takeIndex != null && t.index != takeIndex) continue;
                if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                selected.add(t);
            }
            if (selected.isEmpty()) {
                return fail(404, "take_not_found", "no take matches "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + "; available: " + takeNames(takes));
            }
            if (!allTakes && selected.size() > 1) {
                return fail(409, "ambiguous_take", "take selector "
                        + takeRequest(takeName, takeIndex, takeListIndex)
                        + " matches " + selected.size() + " takes");
            }
            double gainDbTarget = doubleField(req, "gainDb", Double.NaN);
            if (!Double.isFinite(gainDbTarget)) {
                return fail(400, "bad_request", "gainDb is required and must be finite");
            }
            List<Map<String, Object>> beforeRows = new ArrayList<>();
            for (TakeRef t : selected) beforeRows.add(takeTempoRow(t));
            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("apply", false);
                root.put("gainDb", gainDbTarget);
                root.put("selectedTakeCount", selected.size());
                root.put("takesBefore", beforeRows);
                root.put("takesAfter", beforeRows);
                return new Result(200, jsonValue(root));
            }
            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, "Set Take Gain");
            } catch (UndoTransaction.Refused e) {
                return fail(409, "undo_refused", e.getMessage());
            } catch (UndoTransaction.Failed e) {
                return fail(500, "undo_failed", e.getMessage());
            }
            try {
                double stored = gainStoredFromDb(gainDbTarget);
                for (TakeRef t : selected) {
                    Object content = callOptional(t.obj, "Cdu");
                    if (content == null) continue;
                    Object slicesObj = callOptional(content, "MYv");
                    if (slicesObj == null) continue;
                    for (Object kfj : asList(slicesObj)) {
                        Object evsObj = callOptional(kfj, "eU_");
                        if (evsObj == null) continue;
                        for (Object ev : asList(evsObj)) {
                            Object wvq = callOptional(ev, "HX");
                            if (wvq == null) continue;
                            setExpressionConstant(wvq, ev, "amplitude", stored);
                        }
                    }
                }
            } catch (Throwable t) {
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            tx.commit();
            List<TakeRef> takesAfter = readTakes(lnt);
            List<Map<String, Object>> afterRows = new ArrayList<>();
            boolean verified = true;
            for (TakeRef beforeT : selected) {
                TakeRef afterT = null;
                for (TakeRef t : takesAfter) {
                    if (t.listIndex == beforeT.listIndex) { afterT = t; break; }
                }
                if (afterT == null) { verified = false; continue; }
                Map<String, Object> row = takeTempoRow(afterT);
                afterRows.add(row);
                Object evs = row.get("events");
                if (evs instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m) {
                            Object g = m.get("gainDb");
                            if (!(g instanceof Number n)
                                    || Math.abs(n.doubleValue() - gainDbTarget) > 0.05) {
                                verified = false;
                            }
                        }
                    }
                }
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("apply", true);
            root.put("gainDb", gainDbTarget);
            root.put("selectedTakeCount", selected.size());
            root.put("takesBefore", beforeRows);
            root.put("takesAfter", afterRows);
            root.put("verified", verified);
            return new Result(200, jsonValue(root));
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static Map<String, Object> takeTimingProbeRow(TakeRef take) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", take.name);
        row.put("listIndex", take.listIndex);
        row.put("startBeat", finiteOr(callOptional(take.obj, "ZUz"), Double.NaN));
        row.put("lengthBeats", finiteOr(callOptional(take.obj, "ACR"), Double.NaN));
        row.put("khoBeat", finiteOr(callOptional(take.obj, "kHO"), Double.NaN));
        row.put("Jfu", finiteOr(callOptional(take.obj, "Jfu"), Double.NaN));
        row.put("MYv", finiteOr(callOptional(take.obj, "MYv"), Double.NaN));
        row.put("ZUJ", finiteOr(callOptional(take.obj, "ZUJ"), Double.NaN));
        return row;
    }

    private static List<Map<String, Object>> takeEventRows(TakeRef take) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Object content = callOptional(take.obj, "Cdu");
            if (content == null) return out;
            Object slicesObj = callOptional(content, "MYv");
            if (slicesObj == null) return out;
            for (Object kfj : asList(slicesObj)) {
                Object evsObj = callOptional(kfj, "eU_");
                if (evsObj == null) continue;
                for (Object ev : asList(evsObj)) {
                    out.add(readEvent(ev));
                }
            }
        } catch (Throwable ignored) {
            // best-effort diagnostics
        }
        return out;
    }

    private static double firstEventTempo(Map<String, Object> takeRow) {
        Object evs = takeRow == null ? null : takeRow.get("events");
        if (evs instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Object t = m.get("tempo");
                    if (t instanceof Number n) return n.doubleValue();
                }
            }
        }
        return Double.NaN;
    }

    private static Map<String, Object> takeTempoRow(TakeRef take) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", take.name);
        row.put("index", take.index >= 0 ? take.index : null);
        row.put("listIndex", take.listIndex);
        row.put("startBeat", finiteOr(callOptional(take.obj, "ZUz"), Double.NaN));
        row.put("lengthBeats", finiteOr(callOptional(take.obj, "ACR"), Double.NaN));
        row.put("khoBeat", finiteOr(callOptional(take.obj, "kHO"), Double.NaN));
        List<Map<String, Object>> events = takeEventRows(take);
        row.put("eventCount", events.size());
        row.put("events", events);
        return row;
    }

    /**
     * Edits a comp region's inspector properties in an audio Arrangement clip
     * (comping take lanes): Offset, Gain, Position and Length.
     *
     * <p>5.2 model path: {@code VFo.Pt1()} -> {@code lNT}; {@code lNT.eib()} -> {@code bSG};
     * region events are {@code lT2} objects in {@code bSG.eU_()}. The COMP REGION
     * property table lives in {@code vcu} (extends {@code hab}/{@code IaA}): Position
     * (id 687) = {@code nCr()}/{@code FMm(double)}, Length (id 38) = {@code JZG()} /
     * {@code Jfu(double)}, Offset (id 11719) = {@code MYv()}/{@code gEc(double)}, Gain
     * (id 11720, cube-root-linear amplitude domain 0..2, i.e. linear = gain^3 and
     * dB = 60*log10(gain)) = {@code WJt()}/{@code vyf(double)}. Bitwig's own actions
     * are {@code FLi} “Slide Comp Region” ({@code gEc(MYv()+delta)}), “Adjust Gain”
     * ({@code vyf(gain)}), and boundary adjust via {@code OXU}/{@code Ya}. This endpoint
     * applies the direct property setters inside one bridge {@link UndoTransaction}.
     * Offset is in beats and may be negative; Position/Length are clip-local beats.</p>
     */
    static Result executeCompRegion(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp region edit requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp region edit");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp region edit requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            Object timeline = lnt == null ? null : callOptional(lnt, "eib");
            if (timeline == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no comp-region timeline (VFo.Pt1().eib() is null)");
            }
            List<Map<String, Object>> regionsBefore = readCompRegions(timeline);
            if (regionsBefore.isEmpty()) {
                return fail(409, "no_comp_regions",
                        "clip has no comp regions; enable comping/take lanes and create a comp region first");
            }
            List<Object> regionObjects = compRegionObjects(timeline);
            double clipStart = finiteOr(before.get("startBeat"), Double.NaN);
            double clipEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(clipStart) || !Double.isFinite(clipEnd) || !(clipEnd > clipStart)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }
            double clipLength = clipEnd - clipStart;

            CompRegionSelection selection = resolveCompRegionSelection(
                    req, regionsBefore, clipStart, clipLength);
            if (selection.error != null) return selection.error;
            int regionIndex = selection.index;
            double localStart = selection.localStart;
            double localEnd = selection.localEnd;
            if (regionIndex >= regionObjects.size() || regionObjects.get(regionIndex) == null) {
                return fail(500, "reflection_error", "could not resolve target comp region object");
            }
            Object regionObj = regionObjects.get(regionIndex);

            Double absOffset = firstDoubleField(req, "offset", "offsetBeats");
            Double deltaOffset = firstDoubleField(req, "delta", "deltaBeats", "slide", "slideBeats");
            if (absOffset != null && deltaOffset != null) {
                return fail(400, "bad_request",
                        "provide either offset (absolute) or delta (relative), not both");
            }
            Double gainLinear = firstDoubleField(req, "gain");
            Double gainDbReq = firstDoubleField(req, "gainDb");
            if (gainLinear != null && gainDbReq != null) {
                return fail(400, "bad_request",
                        "provide either gain (linear) or gainDb, not both");
            }
            Double newPosition = firstDoubleField(req, "position", "positionBeat");
            Double newLengthReq = firstDoubleField(req, "length", "lengthBeats");
            Double positionDeltaReq = firstDoubleField(req, "positionDelta", "position_delta",
                    "move", "moveBeats");
            if (newPosition != null && positionDeltaReq != null) {
                return fail(400, "bad_request",
                        "provide either position (absolute) or positionDelta/move (relative), not both");
            }
            boolean hasOffsetChange = absOffset != null || deltaOffset != null;
            boolean hasGainChange = gainLinear != null || gainDbReq != null;
            boolean hasBoundsChange = newPosition != null || newLengthReq != null
                    || positionDeltaReq != null;
            if (!hasOffsetChange && !hasGainChange && !hasBoundsChange) {
                return fail(400, "bad_request",
                        "provide at least one of offset/delta (beats), gain/gainDb, position, length, "
                        + "or positionDelta/move (beats)");
            }

            double currentOffset = finiteOr(regionsBefore.get(regionIndex).get("offsetBeat"), Double.NaN);
            if (!Double.isFinite(currentOffset)) {
                currentOffset = finiteOr(callOptional(regionObj, "MYv"), Double.NaN);
            }
            if (!Double.isFinite(currentOffset)) {
                return fail(500, "reflection_error", "could not read current comp region offset");
            }
            double currentGain = finiteOr(regionsBefore.get(regionIndex).get("gain"), Double.NaN);
            if (!Double.isFinite(currentGain)) {
                currentGain = finiteOr(callOptional(regionObj, "WJt"), Double.NaN);
            }
            if (!Double.isFinite(currentGain)) {
                return fail(500, "reflection_error", "could not read current comp region gain");
            }
            double currentLength = finiteOr(regionsBefore.get(regionIndex).get("lengthBeats"), localEnd - localStart);
            if (!Double.isFinite(currentLength)) currentLength = localEnd - localStart;

            if (has(req, "expectedOffset")) {
                double expected = doubleField(req, "expectedOffset", Double.NaN);
                if (!closeNum(currentOffset, expected, 1e-4)) {
                    return fail(409, "precondition_failed", "expectedOffset " + expected
                            + " does not match current comp region offset " + currentOffset);
                }
            }
            if (has(req, "expectedGain")) {
                double expected = doubleField(req, "expectedGain", Double.NaN);
                if (!closeNum(currentGain, expected, 1e-4)) {
                    return fail(409, "precondition_failed", "expectedGain " + expected
                            + " does not match current comp region gain " + currentGain);
                }
            }
            if (has(req, "expectedPosition")) {
                double expected = doubleField(req, "expectedPosition", Double.NaN);
                if (!closeNum(localStart, expected, 1e-4)) {
                    return fail(409, "precondition_failed", "expectedPosition " + expected
                            + " does not match current comp region start " + localStart);
                }
            }
            if (has(req, "expectedLength")) {
                double expected = doubleField(req, "expectedLength", Double.NaN);
                if (!closeNum(currentLength, expected, 1e-4)) {
                    return fail(409, "precondition_failed", "expectedLength " + expected
                            + " does not match current comp region length " + currentLength);
                }
            }

            double newOffset = absOffset != null ? absOffset : (deltaOffset != null
                    ? currentOffset + deltaOffset : currentOffset);
            if (!Double.isFinite(newOffset)) {
                return fail(400, "bad_request", "computed comp region offset is not finite");
            }

            double newGain = currentGain;
            if (gainLinear != null) {
                newGain = gainLinear;
            } else if (gainDbReq != null) {
                if (!Double.isFinite(gainDbReq)) {
                    return fail(400, "bad_request", "gainDb must be finite");
                }
                newGain = compRegionGainFromDb(gainDbReq);
            }
            if (!Double.isFinite(newGain) || newGain < -1e-9 || newGain > 2.0 + 1e-9) {
                return fail(400, "bad_request",
                        "comp region gain must be 0.0..2.0 in Bitwig's cube-root-linear "
                                + "amplitude domain (max +18.06 dB); use gainDb for dB");
            }
            if (newGain < 0.0) newGain = 0.0;
            if (newGain > 2.0) newGain = 2.0;

            double targetStart = newPosition != null ? newPosition
                    : (positionDeltaReq != null ? localStart + positionDeltaReq : localStart);
            double targetLength = newLengthReq != null ? newLengthReq : currentLength;
            if (!Double.isFinite(targetStart) || !Double.isFinite(targetLength)
                    || !(targetLength > 1e-6)) {
                return fail(400, "bad_request",
                        "comp region position/length must be finite and length > 0");
            }
            if (targetStart < -1e-6 || targetStart + targetLength > clipLength + 1e-6) {
                return fail(400, "bad_request", "comp region range [" + targetStart + ", "
                        + (targetStart + targetLength) + "] is outside clip-local bounds [0, "
                        + clipLength + "]");
            }
            double targetEnd = targetStart + targetLength;
            boolean allowOverlap = boolField(req, "allowOverlap", false);
            if ((newPosition != null || newLengthReq != null || positionDeltaReq != null)
                    && !allowOverlap) {
                for (int i = 0; i < regionsBefore.size(); i++) {
                    if (i == regionIndex) continue;
                    double os = finiteOr(regionsBefore.get(i).get("startBeat"), Double.NaN);
                    double oe = finiteOr(regionsBefore.get(i).get("endBeat"), Double.NaN);
                    if (!Double.isFinite(os) || !Double.isFinite(oe)) continue;
                    if (targetStart < oe - 1e-6 && targetEnd > os + 1e-6) {
                        return fail(409, "comp_region_overlap", "new range [" + targetStart + ", "
                                + targetEnd + "] overlaps comp region " + i + " [" + os + ", " + oe
                                + "]; pass allowOverlap=true to override");
                    }
                }
            }

            boolean offsetChanged = Math.abs(newOffset - currentOffset) > 1e-9;
            boolean gainChanged = Math.abs(newGain - currentGain) > 1e-9;
            boolean positionChanged = Math.abs(targetStart - localStart) > 1e-9;
            boolean lengthChanged = Math.abs(targetLength - currentLength) > 1e-9;
            boolean boundsChanged = positionChanged || lengthChanged;
            List<String> changed = new ArrayList<>();
            if (positionChanged) changed.add("position");
            if (lengthChanged) changed.add("length");
            if (offsetChanged) changed.add("offset");
            if (gainChanged) changed.add("gain");

            String label;
            if (offsetChanged && !gainChanged && !boundsChanged) {
                label = absOffset != null ? "Set Comp Region Offset" : "Slide Comp Region";
            } else if (gainChanged && !offsetChanged && !boundsChanged) {
                label = "Adjust Gain";
            } else if (boundsChanged && !offsetChanged && !gainChanged) {
                label = "Adjust Comp Region Boundary";
            } else {
                label = "Edit Comp Region";
            }
            double offsetDelta = newOffset - currentOffset;
            double gainDelta = newGain - currentGain;

            int takesBefore = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<Map<String, Object>> expected = expectedCompRegionRows(
                    regionsBefore, regionIndex, targetStart, targetLength, newOffset, newGain);

            List<Map<String, Object>> events = List.of();
            try {
                events = readEvents(ctx.clip);
            } catch (Throwable ignored) {
                // guards that need events will fail if requested
            }
            Result guard = checkGuards(req, ctx, events);
            if (guard != null) return guard;

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("clipStartBeat", clipStart);
                root.put("clipEndBeat", clipEnd);
                root.put("regionIndex", regionIndex);
                root.put("localStartBeat", localStart);
                root.put("localEndBeat", localEnd);
                root.put("startBeat", clipStart + localStart);
                root.put("endBeat", clipStart + localEnd);
                root.put("positionBefore", localStart);
                root.put("positionAfter", targetStart);
                root.put("positionDelta", targetStart - localStart);
                root.put("lengthBefore", currentLength);
                root.put("lengthAfter", targetLength);
                root.put("newLocalStartBeat", targetStart);
                root.put("newLocalEndBeat", targetEnd);
                root.put("newStartBeat", clipStart + targetStart);
                root.put("newEndBeat", clipStart + targetEnd);
                root.put("offsetBefore", currentOffset);
                root.put("offsetAfter", newOffset);
                root.put("offsetDelta", offsetDelta);
                root.put("gainBefore", currentGain);
                root.put("gainAfter", newGain);
                root.put("gainDelta", gainDelta);
                root.put("gainDbBefore", gainDb(currentGain));
                root.put("gainDbAfter", gainDb(newGain));
                root.put("changed", changed);
                root.put("takeCount", takesBefore);
                root.put("compRegionCountBefore", regionsBefore.size());
                root.put("before", before);
                root.put("compRegionsBefore", regionsBefore);
                root.put("expectedRegions", expected);
                List<String> dryWarnings = new ArrayList<>();
                if (changed.isEmpty()) dryWarnings.add("no_change");
                root.put("warnings", dryWarnings);
                return new Result(200, jsonValue(root));
            }

            UndoTransaction tx = null;
            if (!changed.isEmpty()) {
                try {
                    tx = UndoTransaction.begin(ctx.document, label);
                } catch (UndoTransaction.Refused e) {
                    return fail(409, "undo_refused", e.getMessage());
                } catch (UndoTransaction.Failed e) {
                    return fail(500, "undo_failed", e.getMessage());
                }
                try {
                    if (positionChanged) {
                        invokeCompRegionDoubleSetter(regionObj, "FMm", targetStart);
                    }
                    if (lengthChanged) {
                        invokeCompRegionDoubleSetter(regionObj, "Jfu", targetLength);
                    }
                    if (offsetChanged) {
                        invokeCompRegionDoubleSetter(regionObj, "gEc", newOffset);
                    }
                    if (gainChanged) {
                        invokeCompRegionDoubleSetter(regionObj, "vyf", newGain);
                    }
                } catch (Throwable t) {
                    tx.abortQuietly();
                    throw t;
                }
                tx.commit();
            }

            List<Map<String, Object>> regionsAfter = readCompRegions(timeline);
            int takesAfter = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<String> warnings = new ArrayList<>();
            boolean verified = compareCompRegionRowsFull(expected, regionsAfter, warnings);
            if (changed.isEmpty()) warnings.add("no_change");
            if (takesBefore >= 0 && takesAfter >= 0 && takesBefore != takesAfter) {
                verified = false;
                warnings.add("take count changed from " + takesBefore + " to " + takesAfter);
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("undoLabel", label);
            root.put("clipStartBeat", clipStart);
            root.put("clipEndBeat", clipEnd);
            root.put("regionIndex", regionIndex);
            root.put("localStartBeat", localStart);
            root.put("localEndBeat", localEnd);
            root.put("startBeat", clipStart + localStart);
            root.put("endBeat", clipStart + localEnd);
            root.put("positionBefore", localStart);
            root.put("positionAfter", targetStart);
            root.put("positionDelta", targetStart - localStart);
            root.put("lengthBefore", currentLength);
            root.put("lengthAfter", targetLength);
            root.put("newLocalStartBeat", targetStart);
            root.put("newLocalEndBeat", targetEnd);
            root.put("newStartBeat", clipStart + targetStart);
            root.put("newEndBeat", clipStart + targetEnd);
            root.put("offsetBefore", currentOffset);
            root.put("offsetAfter", newOffset);
            root.put("offsetDelta", offsetDelta);
            root.put("gainBefore", currentGain);
            root.put("gainAfter", newGain);
            root.put("gainDelta", gainDelta);
            root.put("gainDbBefore", gainDb(currentGain));
            root.put("gainDbAfter", gainDb(newGain));
            root.put("changed", changed);
            root.put("takeCountBefore", takesBefore);
            root.put("takeCountAfter", takesAfter);
            root.put("compRegionCountBefore", regionsBefore.size());
            root.put("compRegionCountAfter", regionsAfter.size());
            root.put("before", before);
            root.put("compRegionsBefore", regionsBefore);
            root.put("expectedRegions", expected);
            root.put("regions", regionsAfter);
            root.put("compRegionsAfter", regionsAfter);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Merges two or more adjacent comp regions into a single region (the inverse of
     * comp split). Regions are selected by {@code regionIndices} or an inclusive
     * {@code startRegionIndex}/{@code endRegionIndex} range; selected regions must be
     * contiguous and adjacent (touching bounds). The merged region inherits the first
     * selected region's take/offset/gain unless {@code take}/{@code takeIndex}/
     * {@code takeListIndex}, {@code offset}/{@code delta}, or {@code gain}/{@code gainDb}
     * override them. Reuses the native UI "Select Take" path
     * ({@code lNT.vyf(Wrd take, double start, double end, Pxp context, boolean select)})
     * which clears the overlapping range and inserts one new {@code lT2}. When the merged
     * region needs a non-default offset or gain, those setters run in a second undo step.
     */
    static Result executeCompMerge(
            ControllerHost host,
            Target target,
            boolean apply,
            Map<String, Object> req) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp merge requires an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp merge");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp merge requires an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            Object timeline = lnt == null ? null : callOptional(lnt, "eib");
            if (timeline == null) {
                return fail(409, "no_comp_timeline",
                        "clip has no comp-region timeline (VFo.Pt1().eib() is null)");
            }
            List<Map<String, Object>> regionsBefore = readCompRegions(timeline);
            if (regionsBefore.size() < 2) {
                return fail(409, "no_comp_regions",
                        "comp merge requires at least two comp regions");
            }
            double clipStart = finiteOr(before.get("startBeat"), Double.NaN);
            double clipEnd = finiteOr(before.get("endBeat"), Double.NaN);
            if (!Double.isFinite(clipStart) || !Double.isFinite(clipEnd) || !(clipEnd > clipStart)) {
                return fail(500, "reflection_error", "could not read current clip bounds");
            }

            List<Integer> requested = new ArrayList<>();
            if (has(req, "regionIndices")) {
                Object raw = req.get("regionIndices");
                if (raw instanceof Iterable<?> it) {
                    int i = 0;
                    for (Object item : it) {
                        if (!(item instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
                            return fail(400, "bad_request",
                                    "regionIndices[" + i + "] must be an integer");
                        }
                        requested.add(n.intValue());
                        i++;
                    }
                } else {
                    return fail(400, "bad_request", "regionIndices must be an array of integers");
                }
            } else if (has(req, "startRegionIndex") && has(req, "endRegionIndex")) {
                Integer s = intFieldOrNull(req, "startRegionIndex");
                Integer e = intFieldOrNull(req, "endRegionIndex");
                if (s == null || e == null) {
                    return fail(400, "bad_request",
                            "startRegionIndex and endRegionIndex must be integers");
                }
                if (e < s) {
                    return fail(400, "bad_request",
                            "endRegionIndex must be >= startRegionIndex");
                }
                for (int i = s; i <= e; i++) requested.add(i);
            } else {
                return fail(400, "bad_request",
                        "regionIndices or startRegionIndex + endRegionIndex is required");
            }
            if (requested.size() < 2) {
                return fail(400, "bad_request",
                        "merge requires at least two comp regions");
            }
            java.util.TreeSet<Integer> unique = new java.util.TreeSet<>();
            for (int i = 0; i < requested.size(); i++) {
                int idx = requested.get(i);
                if (idx < 0 || idx >= regionsBefore.size()) {
                    return fail(404, "region_not_found", "regionIndex " + idx
                            + " is out of range 0.." + (regionsBefore.size() - 1));
                }
                unique.add(idx);
            }
            List<Integer> indices = new ArrayList<>(unique);
            if (indices.size() < 2) {
                return fail(400, "bad_request",
                        "merge requires at least two distinct comp regions");
            }
            for (int k = 1; k < indices.size(); k++) {
                int prev = indices.get(k - 1);
                int cur = indices.get(k);
                if (cur != prev + 1) {
                    return fail(409, "non_contiguous_regions",
                            "merge requires consecutive comp region indexes; got " + indices);
                }
                double prevEnd = finiteOr(regionsBefore.get(prev).get("endBeat"), Double.NaN);
                double curStart = finiteOr(regionsBefore.get(cur).get("startBeat"), Double.NaN);
                if (!Double.isFinite(prevEnd) || !Double.isFinite(curStart)
                        || !closeNum(prevEnd, curStart, 1e-3)) {
                    return fail(409, "non_contiguous_regions",
                            "comp regions " + prev + " [.. " + prevEnd + "] and " + cur
                                    + " [" + curStart + " ..] are not adjacent; merge cannot span a gap");
                }
            }
            int firstIdx = indices.get(0);
            int lastIdx = indices.get(indices.size() - 1);
            double rangeStart = finiteOr(regionsBefore.get(firstIdx).get("startBeat"), Double.NaN);
            double rangeEnd = finiteOr(regionsBefore.get(lastIdx).get("endBeat"), Double.NaN);
            if (!Double.isFinite(rangeStart) || !Double.isFinite(rangeEnd) || !(rangeEnd > rangeStart)) {
                return fail(500, "reflection_error", "could not read the selected comp region bounds");
            }
            double rangeLength = rangeEnd - rangeStart;

            List<TakeRef> takes = readTakes(lnt);
            TakeRef chosen;
            boolean hasTakeName = has(req, "take");
            boolean hasTakeIndex = has(req, "takeIndex");
            boolean hasTakeListIndex = has(req, "takeListIndex");
            if (!hasTakeName && !hasTakeIndex && !hasTakeListIndex) {
                Object firstTakeName = regionsBefore.get(firstIdx).get("takeName");
                Object firstTakeIndex = regionsBefore.get(firstIdx).get("takeIndex");
                Integer wantedIndex = firstTakeIndex instanceof Number n ? n.intValue() : null;
                TakeRef match = null;
                for (TakeRef t : takes) {
                    if (wantedIndex != null && t.index == wantedIndex) {
                        match = t;
                        break;
                    }
                    if (match == null && firstTakeName != null
                            && t.name.equals(String.valueOf(firstTakeName))) {
                        match = t;
                    }
                }
                if (match == null) {
                    return fail(500, "reflection_error",
                            "could not resolve the first region's take (" + firstTakeName + ")");
                }
                chosen = match;
            } else {
                String takeName = hasTakeName ? stringField(req, "take", "") : null;
                Integer takeIndex = hasTakeIndex ? intFieldOrNull(req, "takeIndex") : null;
                Integer takeListIndex = hasTakeListIndex ? intFieldOrNull(req, "takeListIndex") : null;
                List<TakeRef> matches = new ArrayList<>();
                for (TakeRef t : takes) {
                    if (takeName != null && !t.name.equals(takeName)) continue;
                    if (takeIndex != null && t.index != takeIndex) continue;
                    if (takeListIndex != null && t.listIndex != takeListIndex) continue;
                    matches.add(t);
                }
                if (matches.isEmpty()) {
                    return fail(404, "take_not_found", "no take matches "
                            + takeRequest(takeName, takeIndex, takeListIndex)
                            + "; available: " + takeNames(takes));
                }
                if (matches.size() > 1) {
                    return fail(409, "ambiguous_take", "take selector "
                            + takeRequest(takeName, takeIndex, takeListIndex)
                            + " matches " + matches.size() + " takes: " + takeNames(matches));
                }
                chosen = matches.get(0);
            }

            double firstOffset = finiteOr(regionsBefore.get(firstIdx).get("offsetBeat"), 0.0);
            double firstGain = finiteOr(regionsBefore.get(firstIdx).get("gain"), 1.0);
            Double absOffset = firstDoubleField(req, "offset", "offsetBeats");
            Double deltaOffset = firstDoubleField(req, "delta", "deltaBeats", "slide", "slideBeats");
            if (absOffset != null && deltaOffset != null) {
                return fail(400, "bad_request",
                        "provide either offset (absolute) or delta (relative), not both");
            }
            double newOffset = absOffset != null ? absOffset
                    : (deltaOffset != null ? firstOffset + deltaOffset : firstOffset);
            Double gainLinear = firstDoubleField(req, "gain");
            Double gainDbReq = firstDoubleField(req, "gainDb");
            if (gainLinear != null && gainDbReq != null) {
                return fail(400, "bad_request",
                        "provide either gain (linear) or gainDb, not both");
            }
            double newGain = firstGain;
            if (gainLinear != null) {
                newGain = gainLinear;
            } else if (gainDbReq != null) {
                if (!Double.isFinite(gainDbReq)) {
                    return fail(400, "bad_request", "gainDb must be finite");
                }
                newGain = compRegionGainFromDb(gainDbReq);
            }
            if (!Double.isFinite(newGain) || newGain < -1e-9 || newGain > 2.0 + 1e-9) {
                return fail(400, "bad_request",
                        "comp region gain must be 0.0..2.0 in Bitwig's cube-root-linear "
                                + "amplitude domain (max +18.06 dB); use gainDb for dB");
            }
            if (newGain < 0.0) newGain = 0.0;
            if (newGain > 2.0) newGain = 2.0;

            java.util.Set<Integer> selectedSet = new java.util.HashSet<>(indices);
            List<Map<String, Object>> expected = new ArrayList<>();
            for (int i = 0; i < regionsBefore.size(); i++) {
                if (!selectedSet.contains(i)) expected.add(new LinkedHashMap<>(regionsBefore.get(i)));
            }
            Map<String, Object> mergedRow = new LinkedHashMap<>();
            mergedRow.put("regionClass", regionsBefore.get(firstIdx).get("regionClass"));
            mergedRow.put("startBeat", rangeStart);
            mergedRow.put("endBeat", rangeEnd);
            mergedRow.put("lengthBeats", rangeLength);
            mergedRow.put("takeName", chosen.name);
            mergedRow.put("takeIndex", chosen.index >= 0 ? chosen.index : null);
            mergedRow.put("contentStartBeat", rangeStart);
            mergedRow.put("contentEndBeat", rangeEnd);
            mergedRow.put("offsetBeat", newOffset);
            mergedRow.put("gain", newGain);
            mergedRow.put("gainLinear", gainLinear(newGain));
            mergedRow.put("gainDb", gainDb(newGain));
            expected.add(mergedRow);

            List<Map<String, Object>> events = List.of();
            try {
                events = readEvents(ctx.clip);
            } catch (Throwable ignored) {
                // guards that need events will fail if requested
            }
            Result guard = checkGuards(req, ctx, events);
            if (guard != null) return guard;
            int takesBefore = intValueOrNull(callOptional(lnt, "ZUJ"));

            if (!apply) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("ok", true);
                root.put("target", targetKind(target));
                root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
                root.put("clipClass", String.valueOf(before.get("clipClass")));
                root.put("audio", before.get("audio"));
                root.put("apply", false);
                root.put("clipStartBeat", clipStart);
                root.put("clipEndBeat", clipEnd);
                root.put("regionIndices", indices);
                root.put("localStartBeat", rangeStart);
                root.put("localEndBeat", rangeEnd);
                root.put("startBeat", clipStart + rangeStart);
                root.put("endBeat", clipStart + rangeEnd);
                root.put("mergedLengthBeats", rangeLength);
                root.put("take", takeJson(chosen));
                root.put("offsetAfter", newOffset);
                root.put("gainAfter", newGain);
                root.put("gainDbAfter", gainDb(newGain));
                root.put("takeCount", takesBefore);
                root.put("compRegionCountBefore", regionsBefore.size());
                root.put("compRegionCountAfter", regionsBefore.size() - indices.size() + 1);
                root.put("before", before);
                root.put("compRegionsBefore", regionsBefore);
                root.put("expectedRegions", expected);
                root.put("warnings", List.of());
                return new Result(200, jsonValue(root));
            }

            invokeSelectTake(lnt, chosen.obj, rangeStart, rangeEnd);
            boolean needsSetters = Math.abs(newOffset) > 1e-9 || Math.abs(newGain - 1.0) > 1e-9;
            int undoSteps = 1;
            if (needsSetters) {
                List<Map<String, Object>> afterTake = readCompRegions(timeline);
                List<Object> regionObjects = compRegionObjects(timeline);
                int mergedIdx = -1;
                for (int i = 0; i < afterTake.size(); i++) {
                    double s = finiteOr(afterTake.get(i).get("startBeat"), Double.NaN);
                    double e = finiteOr(afterTake.get(i).get("endBeat"), Double.NaN);
                    if (closeNum(s, rangeStart, 1e-3) && closeNum(e, rangeEnd, 1e-3)) {
                        mergedIdx = i;
                        break;
                    }
                }
                if (mergedIdx < 0 || mergedIdx >= regionObjects.size()) {
                    return fail(500, "reflection_error",
                            "merged comp region could not be located for offset/gain setup");
                }
                Object mergedObj = regionObjects.get(mergedIdx);
                UndoTransaction tx = null;
                try {
                    tx = UndoTransaction.begin(ctx.document, "Set Merged Comp Region");
                } catch (UndoTransaction.Refused e) {
                    return fail(409, "undo_refused", e.getMessage());
                } catch (UndoTransaction.Failed e) {
                    return fail(500, "undo_failed", e.getMessage());
                }
                try {
                    if (Math.abs(newOffset) > 1e-9) {
                        invokeCompRegionDoubleSetter(mergedObj, "gEc", newOffset);
                    }
                    if (Math.abs(newGain - 1.0) > 1e-9) {
                        invokeCompRegionDoubleSetter(mergedObj, "vyf", newGain);
                    }
                } catch (Throwable t) {
                    tx.abortQuietly();
                    throw t;
                }
                tx.commit();
                undoSteps = 2;
            }

            List<Map<String, Object>> regionsAfter = readCompRegions(timeline);
            int takesAfter = intValueOrNull(callOptional(lnt, "ZUJ"));
            List<String> warnings = new ArrayList<>();
            boolean verified = compareCompRegionRowsFull(expected, regionsAfter, warnings);
            if (takesBefore >= 0 && takesAfter >= 0 && takesBefore != takesAfter) {
                verified = false;
                warnings.add("take count changed from " + takesBefore + " to " + takesAfter);
            }
            if (undoSteps > 1) {
                warnings.add("merge_offset_gain_uses_second_undo_step");
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("apply", true);
            root.put("undoLabel", undoSteps > 1 ? "Merge Comp Regions + Set" : "Select Take");
            root.put("undoSteps", undoSteps);
            root.put("clipStartBeat", clipStart);
            root.put("clipEndBeat", clipEnd);
            root.put("regionIndices", indices);
            root.put("localStartBeat", rangeStart);
            root.put("localEndBeat", rangeEnd);
            root.put("startBeat", clipStart + rangeStart);
            root.put("endBeat", clipStart + rangeEnd);
            root.put("mergedLengthBeats", rangeLength);
            root.put("take", takeJson(chosen));
            root.put("offsetAfter", newOffset);
            root.put("gainAfter", newGain);
            root.put("gainDbAfter", gainDb(newGain));
            root.put("takeCountBefore", takesBefore);
            root.put("takeCountAfter", takesAfter);
            root.put("compRegionCountBefore", regionsBefore.size());
            root.put("compRegionCountAfter", regionsAfter.size());
            root.put("before", before);
            root.put("compRegionsBefore", regionsBefore);
            root.put("expectedRegions", expected);
            root.put("regions", regionsAfter);
            root.put("compRegionsAfter", regionsAfter);
            root.put("verified", verified);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Read-only comp map for an audio Arrangement clip: every take
     * ({@code lNT.eA_()} -> {@code YWz}) with its source events/warp maps, plus the
     * current comp regions ({@code lNT.eib().eU_()} -> {@code lT2}). Used to measure
     * takes and plan split points. Take events come from
     * {@code YWz.Cdu()} ({@code QiB}) -> {@code MYv()} (KFJ slices) -> {@code eU_()}
     * ({@code qan} events), mapped back to {@code lNT.rKC()} content indexes.
     */
    static Result readCompRegionsInfo(
            ControllerHost host,
            Target target,
            boolean includeEvents) {
        try {
            checkGate(host);
            if (target == null || (target.arrangerClipIndex < 0 && !target.arrangerSelected)) {
                return fail(400, "bad_request",
                        "comp regions require an Arrangement clip (pass trackIndex/trackName + clipIndex, or arranger=true)");
            }
            if (target.arrangerTrackTarget == null) {
                return fail(500, "reflection_unavailable",
                        "could not resolve the Arrangement track target for comp regions");
            }
            ClipContext ctx = resolveClip(host, target, false);
            if (ctx.error != null) return new Result(ctx.error.status, ctx.error.body);

            Map<String, Object> before = readContainer(ctx.clip);
            if (!Boolean.TRUE.equals(before.get("audio"))) {
                return fail(400, "not_audio_clip", "comp regions require an audio clip");
            }
            Object lnt = callOptional(ctx.clip, "Pt1");
            if (lnt == null) {
                return fail(409, "no_comp_timeline",
                        "audio clip has no content timeline (VFo.Pt1() is null)");
            }
            Object timeline = callOptional(lnt, "eib");
            List<String> warnings = new ArrayList<>();
            List<Map<String, Object>> regions = new ArrayList<>();
            if (timeline == null) {
                warnings.add("comp_timeline_unavailable");
            } else {
                regions = readCompRegions(timeline);
            }
            List<Object> contents = new ArrayList<>();
            Object contentsObj = callOptional(lnt, "rKC");
            if (contentsObj != null) {
                try {
                    contents = new ArrayList<>(asList(contentsObj));
                } catch (Throwable ignored) {
                    // leave empty; contentIndex will be null
                }
            }
            List<Map<String, Object>> takes = new ArrayList<>();
            for (TakeRef take : readTakes(lnt)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", take.name);
                row.put("index", take.index >= 0 ? take.index : null);
                row.put("listIndex", take.listIndex);
                double start = finiteOr(callOptional(take.obj, "ZUz"), Double.NaN);
                double length = finiteOr(callOptional(take.obj, "ACR"), Double.NaN);
                double kho = finiteOr(callOptional(take.obj, "kHO"), Double.NaN);
                row.put("startBeat", start);
                row.put("lengthBeats", length);
                row.put("endBeat", Double.isFinite(start) && Double.isFinite(length)
                        ? start + length : Double.NaN);
                row.put("khoBeat", kho);
                Object content = callOptional(take.obj, "Cdu");
                int contentIndex = -1;
                for (int i = 0; i < contents.size(); i++) {
                    if (contents.get(i) == content) {
                        contentIndex = i;
                        break;
                    }
                }
                row.put("contentIndex", contentIndex >= 0 ? contentIndex : null);
                List<Map<String, Object>> events = new ArrayList<>();
                try {
                    events = readTakeEvents(content, contentIndex, includeEvents);
                } catch (Throwable t) {
                    warnings.add("take '" + take.name + "' event read failed: "
                            + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
                row.put("eventCount", events.size());
                if (includeEvents) {
                    row.put("events", events);
                } else if (!events.isEmpty()) {
                    Map<String, Object> first = events.get(0);
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("sampleName", first.get("sampleName"));
                    summary.put("sourceFilePath", first.get("sourceFilePath"));
                    summary.put("mode", first.get("mode"));
                    summary.put("tempo", first.get("tempo"));
                    summary.put("warpPoints", first.get("warpPoints"));
                    summary.put("lengthBeats", first.get("lengthBeats"));
                    summary.put("contentStartBeat", first.get("contentStartBeat"));
                    summary.put("contentEndBeat", first.get("contentEndBeat"));
                    row.put("firstEvent", summary);
                }
                takes.add(row);
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("ok", true);
            root.put("target", targetKind(target));
            root.put("clipIndex", refreshedClipIndex(target, ctx.clip));
            root.put("clipClass", String.valueOf(before.get("clipClass")));
            root.put("audio", before.get("audio"));
            root.put("clipStartBeat", finiteOr(before.get("startBeat"), Double.NaN));
            root.put("clipEndBeat", finiteOr(before.get("endBeat"), Double.NaN));
            root.put("lengthBeats", finiteOr(before.get("lengthBeats"), Double.NaN));
            root.put("includeEvents", includeEvents);
            root.put("compTimelineAvailable", timeline != null);
            root.put("takeCount", takes.size());
            root.put("takes", takes);
            root.put("compRegionCount", regions.size());
            root.put("regions", regions);
            root.put("compRegions", regions);
            root.put("before", before);
            root.put("warnings", warnings);
            return new Result(200, jsonValue(root));
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static List<Map<String, Object>> readTakeEvents(
            Object content, int contentIndex, boolean includeEvents) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        if (content == null) return out;
        Object slicesObj = callOptional(content, "MYv");
        if (slicesObj == null) return out;
        int sliceIndex = 0;
        for (Object slice : asList(slicesObj)) {
            Object eventsObj = callOptional(slice, "eU_");
            List<?> events = eventsObj == null ? List.of() : asList(eventsObj);
            int eventIndex = 0;
            for (Object event : events) {
                Map<String, Object> full;
                try {
                    full = new LinkedHashMap<>(readEvent(event));
                } catch (Throwable t) {
                    full = new LinkedHashMap<>();
                    full.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                }
                Map<String, Object> row;
                if (includeEvents) {
                    row = full;
                } else {
                    row = new LinkedHashMap<>();
                    for (String key : List.of("sampleName", "sourceFilePath", "mode",
                            "tempo", "warpPoints", "lengthBeats", "contentStartBeat",
                            "contentEndBeat", "startSeconds", "endSeconds", "sourceDuration")) {
                        if (full.containsKey(key)) row.put(key, full.get(key));
                    }
                }
                row.put("contentIndex", contentIndex >= 0 ? contentIndex : null);
                row.put("sliceIndex", sliceIndex);
                row.put("eventIndex", eventIndex++);
                out.add(row);
            }
            sliceIndex++;
        }
        return out;
    }

    private static final class CompRegionSelection {
        final int index;
        final double localStart;
        final double localEnd;
        final Result error;

        CompRegionSelection(int index, double localStart, double localEnd, Result error) {
            this.index = index;
            this.localStart = localStart;
            this.localEnd = localEnd;
            this.error = error;
        }

        static CompRegionSelection fail(Result error) {
            return new CompRegionSelection(-1, Double.NaN, Double.NaN, error);
        }
    }

    private static CompRegionSelection resolveCompRegionSelection(
            Map<String, Object> req,
            List<Map<String, Object>> regions,
            double clipStart,
            double clipLength) {
        boolean hasRegionIndex = has(req, "regionIndex");
        boolean hasLocalRange = has(req, "localStartBeat") || has(req, "localEndBeat");
        boolean hasGlobalRange = has(req, "startBeat") || has(req, "endBeat");
        boolean hasLocalPoint = has(req, "localBeat");
        boolean hasGlobalPoint = has(req, "beat");
        int selectors = (hasRegionIndex ? 1 : 0) + (hasLocalRange || hasGlobalRange ? 1 : 0)
                + (hasLocalPoint || hasGlobalPoint ? 1 : 0);
        if (selectors == 0) {
            return CompRegionSelection.fail(fail(400, "bad_request",
                    "provide regionIndex, localBeat/beat, or localStartBeat/localEndBeat"));
        }
        if (selectors > 1) {
            return CompRegionSelection.fail(fail(400, "bad_request",
                    "provide exactly one of regionIndex, localBeat/beat, or an explicit start/end range"));
        }
        if (hasLocalPoint && hasGlobalPoint) {
            return CompRegionSelection.fail(fail(400, "bad_request",
                    "provide either beat (global) or localBeat (clip-local), not both"));
        }
        if (hasLocalRange && hasGlobalRange) {
            return CompRegionSelection.fail(fail(400, "bad_request",
                    "provide either startBeat/endBeat (global) or localStartBeat/localEndBeat (clip-local), not both"));
        }

        int regionIndex = -1;
        double localStart = Double.NaN;
        double localEnd = Double.NaN;
        if (hasRegionIndex) {
            int idx = intField(req, "regionIndex", Integer.MIN_VALUE);
            if (idx < 0 || idx >= regions.size()) {
                return CompRegionSelection.fail(fail(404, "region_not_found", "regionIndex " + idx
                        + " is out of range for " + regions.size() + " comp region(s)"));
            }
            regionIndex = idx;
            localStart = finiteOr(regions.get(idx).get("startBeat"), Double.NaN);
            localEnd = finiteOr(regions.get(idx).get("endBeat"), Double.NaN);
        } else if (hasLocalPoint || hasGlobalPoint) {
            double point = hasLocalPoint
                    ? parseBeatValue(req.get("localBeat"), "localBeat")
                    : parseBeatValue(req.get("beat"), "beat") - clipStart;
            List<Integer> hits = new ArrayList<>();
            for (int i = 0; i < regions.size(); i++) {
                double s = finiteOr(regions.get(i).get("startBeat"), Double.NaN);
                double e = finiteOr(regions.get(i).get("endBeat"), Double.NaN);
                if (Double.isFinite(s) && Double.isFinite(e)
                        && point >= s - 1e-6 && point <= e + 1e-6) {
                    hits.add(i);
                }
            }
            if (hits.isEmpty()) {
                return CompRegionSelection.fail(fail(404, "region_not_found", "local beat " + point
                        + " (global " + (clipStart + point) + ") is not inside any comp region: "
                        + regionRanges(regions)));
            }
            if (hits.size() > 1) {
                return CompRegionSelection.fail(fail(409, "ambiguous_region", "local beat " + point
                        + " matches " + hits.size() + " comp regions (" + hits
                        + "); pass regionIndex or exact start/end bounds"));
            }
            regionIndex = hits.get(0);
            localStart = finiteOr(regions.get(regionIndex).get("startBeat"), Double.NaN);
            localEnd = finiteOr(regions.get(regionIndex).get("endBeat"), Double.NaN);
        } else {
            if (hasLocalRange) {
                if (!has(req, "localStartBeat") || !has(req, "localEndBeat")) {
                    return CompRegionSelection.fail(fail(400, "bad_request",
                            "localStartBeat and localEndBeat must be provided together"));
                }
                localStart = parseBeatValue(req.get("localStartBeat"), "localStartBeat");
                localEnd = parseBeatValue(req.get("localEndBeat"), "localEndBeat");
            } else {
                if (!has(req, "startBeat") || !has(req, "endBeat")) {
                    return CompRegionSelection.fail(fail(400, "bad_request",
                            "startBeat and endBeat must be provided together"));
                }
                localStart = parseBeatValue(req.get("startBeat"), "startBeat") - clipStart;
                localEnd = parseBeatValue(req.get("endBeat"), "endBeat") - clipStart;
            }
            if (!(localEnd > localStart + 1e-6)) {
                return CompRegionSelection.fail(fail(400, "bad_request", "region end beat " + localEnd
                        + " must be greater than start beat " + localStart));
            }
            if (localStart < -1e-6 || localEnd > clipLength + 1e-6) {
                return CompRegionSelection.fail(fail(400, "bad_request", "region range [" + localStart
                        + ", " + localEnd + "] is outside clip-local bounds [0, " + clipLength + "]"));
            }
            for (int i = 0; i < regions.size(); i++) {
                double s = finiteOr(regions.get(i).get("startBeat"), Double.NaN);
                double e = finiteOr(regions.get(i).get("endBeat"), Double.NaN);
                if (closeNum(s, localStart, 1e-4) && closeNum(e, localEnd, 1e-4)) {
                    regionIndex = i;
                    break;
                }
            }
            if (regionIndex < 0) {
                return CompRegionSelection.fail(fail(409, "not_in_comp_region", "range [" + localStart
                        + ", " + localEnd + "] does not match an existing comp region; split first or pass exact bounds: "
                        + regionRanges(regions)));
            }
            localStart = finiteOr(regions.get(regionIndex).get("startBeat"), localStart);
            localEnd = finiteOr(regions.get(regionIndex).get("endBeat"), localEnd);
        }
        if (!Double.isFinite(localStart) || !Double.isFinite(localEnd) || !(localEnd > localStart)) {
            return CompRegionSelection.fail(fail(500, "reflection_error",
                    "could not read bounds of target comp region"));
        }
        return new CompRegionSelection(regionIndex, localStart, localEnd, null);
    }

    private static List<Object> compRegionObjects(Object timeline) throws Exception {
        List<Object> out = new ArrayList<>();
        if (timeline == null) return out;
        for (Object ev : asList(call(timeline, "eU_"))) out.add(ev);
        return out;
    }

    private static Double firstDoubleField(Map<String, Object> req, String... keys) {
        Double found = null;
        String foundKey = null;
        for (String key : keys) {
            if (!has(req, key)) continue;
            if (foundKey != null) {
                throw new IllegalArgumentException("provide only one of " + String.join(", ", keys)
                        + " (got " + foundKey + " and " + key + ")");
            }
            found = doubleFieldOrNull(req, key);
            foundKey = key;
        }
        return found;
    }

    private static List<Map<String, Object>> expectedCompRegionRows(
            List<Map<String, Object>> before, int regionIndex,
            double start, double length, double offset, double gain) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < before.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>(before.get(i));
            if (i == regionIndex) {
                double end = start + length;
                row.put("startBeat", start);
                row.put("endBeat", end);
                row.put("lengthBeats", length);
                row.put("offsetBeat", offset);
                row.put("gain", gain);
                row.put("gainLinear", gainLinear(gain));
                row.put("gainDb", gainDb(gain));
                row.put("contentStartBeat", start);
                row.put("contentEndBeat", end);
            }
            out.add(row);
        }
        return out;
    }

    /**
     * Comp-region gain lives in Bitwig's amplitude-expression domain (cube-root
     * linear; property range 0..2 with display curve CUBE_ROOT). The rendered
     * linear amplitude is gain^3, so dB = 20*log10(gain^3) = 60*log10(gain).
     */
    private static Double gainDb(double gain) {
        if (!Double.isFinite(gain) || gain <= 0.0) return null;
        return 60.0 * Math.log10(gain);
    }

    private static Double gainLinear(double gain) {
        if (!Double.isFinite(gain) || gain < 0.0) return null;
        return gain * gain * gain;
    }

    private static double compRegionGainFromDb(double gainDb) {
        // dB -> linear amplitude -> cube-root domain.
        return Math.cbrt(Math.pow(10.0, gainDb / 20.0));
    }

    private static boolean compareCompRegionRowsFull(List<Map<String, Object>> expected,
                                                     List<Map<String, Object>> actual,
                                                     List<String> warnings) {
        if (expected.size() != actual.size()) {
            warnings.add("expected " + expected.size() + " comp region(s) but found " + actual.size());
            return false;
        }
        List<Map<String, Object>> exp = new ArrayList<>(expected);
        List<Map<String, Object>> act = new ArrayList<>(actual);
        exp.sort((a, b) -> Double.compare(finiteOr(a.get("startBeat"), 0.0),
                finiteOr(b.get("startBeat"), 0.0)));
        act.sort((a, b) -> Double.compare(finiteOr(a.get("startBeat"), 0.0),
                finiteOr(b.get("startBeat"), 0.0)));
        boolean ok = true;
        for (int i = 0; i < exp.size(); i++) {
            Map<String, Object> e = exp.get(i);
            Map<String, Object> a = act.get(i);
            if (!closeNum(finiteOr(a.get("startBeat"), Double.NaN),
                    finiteOr(e.get("startBeat"), Double.NaN), 1e-4)
                    || !closeNum(finiteOr(a.get("endBeat"), Double.NaN),
                    finiteOr(e.get("endBeat"), Double.NaN), 1e-4)) {
                warnings.add("comp region " + i + " bounds mismatch: expected [" + e.get("startBeat")
                        + ", " + e.get("endBeat") + "] but got [" + a.get("startBeat")
                        + ", " + a.get("endBeat") + "]");
                ok = false;
            }
            String et = String.valueOf(e.get("takeName"));
            String at = String.valueOf(a.get("takeName"));
            if (!et.equals(at)) {
                warnings.add("comp region " + i + " take mismatch: expected '" + et
                        + "' but got '" + at + "'");
                ok = false;
            }
            Integer ei = e.get("takeIndex") instanceof Number n ? n.intValue() : null;
            Integer ai = a.get("takeIndex") instanceof Number n ? n.intValue() : null;
            if (ei != null && ai != null && !ei.equals(ai)) {
                warnings.add("comp region " + i + " take index mismatch: expected " + ei
                        + " but got " + ai);
                ok = false;
            }
            if (!closeNum(finiteOr(a.get("offsetBeat"), Double.NaN),
                    finiteOr(e.get("offsetBeat"), Double.NaN), 1e-4)) {
                warnings.add("comp region " + i + " offset mismatch: expected " + e.get("offsetBeat")
                        + " but got " + a.get("offsetBeat"));
                ok = false;
            }
            if (!closeNum(finiteOr(a.get("gain"), Double.NaN),
                    finiteOr(e.get("gain"), Double.NaN), 1e-4)) {
                warnings.add("comp region " + i + " gain mismatch: expected " + e.get("gain")
                        + " but got " + a.get("gain"));
                ok = false;
            }
        }
        return ok;
    }

    private static void invokeCompRegionDoubleSetter(Object region, String method, double value) throws Exception {
        Method m = Symbols.findMethodByDescriptor(region.getClass(), List.of(method), "(D)V");
        if (m == null) {
            call(region, method, value);
            return;
        }
        m.setAccessible(true);
        try {
            m.invoke(region, value);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw e;
        }
    }

    private static final class TakeRef {
        final Object obj;
        final String name;
        final int index;
        final int listIndex;

        TakeRef(Object obj, String name, int index, int listIndex) {
            this.obj = obj;
            this.name = name;
            this.index = index;
            this.listIndex = listIndex;
        }
    }

    private static List<TakeRef> readTakes(Object lnt) throws Exception {
        List<TakeRef> out = new ArrayList<>();
        if (lnt == null) return out;
        List<?> takes = asList(call(lnt, "eA_"));
        int i = 0;
        for (Object take : takes) {
            String name = "";
            Object n = callOptional(take, "hkj");
            if (n != null) name = String.valueOf(n);
            int idx = intValueOrNull(callOptional(take, "GSO"));
            out.add(new TakeRef(take, name, idx, i++));
        }
        return out;
    }

    private static Map<String, Object> takeJson(TakeRef take) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", take.name);
        row.put("index", take.index >= 0 ? take.index : null);
        row.put("listIndex", take.listIndex);
        return row;
    }

    private static String takeNames(List<TakeRef> takes) {
        List<String> names = new ArrayList<>();
        for (TakeRef t : takes) {
            names.add(t.name + "(index=" + t.index + ",listIndex=" + t.listIndex + ")");
        }
        return names.isEmpty() ? "(none)" : String.join(", ", names);
    }

    private static String takeRequest(String name, Integer index, Integer listIndex) {
        List<String> parts = new ArrayList<>();
        if (name != null) parts.add("take='" + name + "'");
        if (index != null) parts.add("takeIndex=" + index);
        if (listIndex != null) parts.add("takeListIndex=" + listIndex);
        return String.join(", ", parts);
    }

    private static String regionRanges(List<Map<String, Object>> regions) {
        List<String> ranges = new ArrayList<>();
        for (Map<String, Object> region : regions) {
            ranges.add("[" + region.get("startBeat") + ", " + region.get("endBeat") + "]");
        }
        return String.join(", ", ranges);
    }

    private static List<Map<String, Object>> expectedCreatedCompTakeRegion(
            double startBeat, double endBeat, TakeRef take) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("startBeat", startBeat);
        row.put("endBeat", endBeat);
        row.put("takeName", take.name);
        row.put("takeIndex", take.index);
        return List.of(row);
    }

    private static List<Map<String, Object>> expectedCompTakeRegions(
            List<Map<String, Object>> before, int regionIndex, TakeRef take) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < before.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>(before.get(i));
            if (i == regionIndex) {
                row.put("takeName", take.name);
                row.put("takeIndex", take.index);
            }
            out.add(row);
        }
        return out;
    }

    private static void invokeSelectTake(Object lnt, Object take, double start, double end) throws Exception {
        Method m = Symbols.findMethodByDescriptor(lnt.getClass(), List.of("vyf"), "(LWrd;DDLPxp;Z)V");
        if (m == null) {
            m = Symbols.findMethod(lnt.getClass(), "vyf", take, start, end, null, Boolean.FALSE);
        }
        if (m == null) {
            throw new NoSuchMethodException(lnt.getClass().getName()
                    + ".vyf(Wrd,double,double,Pxp,boolean)");
        }
        m.setAccessible(true);
        try {
            m.invoke(lnt, take, start, end, null, Boolean.FALSE);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw e;
        }
    }

    private static List<Map<String, Object>> readCompRegions(Object timeline) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        if (timeline == null) return out;
        for (Object ev : asList(call(timeline, "eU_"))) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("regionClass", ev == null ? null : ev.getClass().getSimpleName());
            row.put("startBeat", finiteOr(callOptional(ev, "nCr"), Double.NaN));
            row.put("endBeat", finiteOr(callOptional(ev, "Rlz"), Double.NaN));
            row.put("lengthBeats", finiteOr(callOptional(ev, "JZG"), Double.NaN));
            Object take = callOptional(ev, "AVf");
            String takeName = "";
            Integer takeIndex = null;
            if (take != null) {
                Object name = callOptional(take, "hkj");
                if (name != null) takeName = String.valueOf(name);
                takeIndex = intValueOrNull(callOptional(take, "GSO"));
            }
            row.put("takeName", takeName);
            row.put("takeIndex", takeIndex);
            Object contentStart = callOptional(ev, "Ii2");
            if (!(contentStart instanceof Number)) contentStart = findField(ev, "Ii2");
            row.put("contentStartBeat", finiteOr(contentStart, Double.NaN));
            row.put("contentEndBeat", finiteOr(callOptional(ev, "Nuw"), Double.NaN));
            row.put("offsetBeat", finiteOr(callOptional(ev, "MYv"), Double.NaN));
            double gain = finiteOr(callOptional(ev, "WJt"), Double.NaN);
            row.put("gain", gain);
            row.put("gainLinear", gainLinear(gain));
            row.put("gainDb", gainDb(gain));
            out.add(row);
        }
        return out;
    }

    private static List<Double> parseCompSplitBeats(Map<String, Object> req, double clipStart, double clipEnd) {
        boolean hasLocal = has(req, "localBeat") || has(req, "localBeats");
        boolean hasGlobal = has(req, "beat") || has(req, "beats");
        if (hasLocal && hasGlobal) {
            throw new IllegalArgumentException("provide either beat/beats (global) or localBeat/localBeats (clip-local), not both");
        }
        double clipLength = clipEnd - clipStart;
        List<Double> raw = new ArrayList<>();
        if (hasLocal) {
            if (has(req, "localBeat")) raw.add(parseBeatValue(req.get("localBeat"), "localBeat"));
            if (has(req, "localBeats")) {
                Object v = req.get("localBeats");
                if (v instanceof Iterable<?> it) {
                    int i = 0;
                    for (Object item : it) raw.add(parseBeatValue(item, "localBeats[" + (i++) + "]"));
                } else {
                    raw.add(parseBeatValue(v, "localBeats"));
                }
            }
        } else if (hasGlobal) {
            for (double global : parseSplitBeats(req, clipStart, clipEnd)) raw.add(global - clipStart);
        } else {
            throw new IllegalArgumentException("beat/beats (global) or localBeat/localBeats (clip-local) is required");
        }
        if (raw.isEmpty()) throw new IllegalArgumentException("at least one split beat is required");
        raw.sort(Double::compare);
        List<Double> local = new ArrayList<>();
        for (double b : raw) {
            if (local.isEmpty() || Math.abs(b - local.get(local.size() - 1)) > 1e-6) local.add(b);
        }
        for (double b : local) {
            if (!(b > 1e-6 && b < clipLength - 1e-6)) {
                throw new IllegalArgumentException("local beat " + b + " is outside clip-local bounds (0, "
                        + clipLength + "); split must be strictly inside the clip");
            }
        }
        return local;
    }

    private static List<Map<String, Object>> expectedCompRegions(List<Map<String, Object>> before,
                                                                List<Double> localBeats) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> region : before) {
            double s = finiteOr(region.get("startBeat"), Double.NaN);
            double e = finiteOr(region.get("endBeat"), Double.NaN);
            if (!Double.isFinite(s) || !Double.isFinite(e) || !(e > s)) {
                out.add(new LinkedHashMap<>(region));
                continue;
            }
            List<Double> cuts = new ArrayList<>();
            for (double b : localBeats) {
                if (b > s + 1e-6 && b < e - 1e-6) cuts.add(b);
            }
            cuts.sort(Double::compare);
            double prev = s;
            for (double cut : cuts) {
                out.add(compRegionPiece(region, prev, cut));
                prev = cut;
            }
            out.add(compRegionPiece(region, prev, e));
        }
        return out;
    }

    private static Map<String, Object> compRegionPiece(Map<String, Object> src, double start, double end) {
        Map<String, Object> row = new LinkedHashMap<>(src);
        row.put("startBeat", start);
        row.put("endBeat", end);
        row.put("lengthBeats", end - start);
        double srcStart = finiteOr(src.get("startBeat"), Double.NaN);
        double srcEnd = finiteOr(src.get("endBeat"), Double.NaN);
        double cStart = finiteOr(src.get("contentStartBeat"), Double.NaN);
        double cEnd = finiteOr(src.get("contentEndBeat"), Double.NaN);
        if (Double.isFinite(srcStart) && Double.isFinite(srcEnd) && srcEnd > srcStart
                && Double.isFinite(cStart) && Double.isFinite(cEnd)) {
            double scale = (cEnd - cStart) / (srcEnd - srcStart);
            row.put("contentStartBeat", cStart + (start - srcStart) * scale);
            row.put("contentEndBeat", cStart + (end - srcStart) * scale);
        }
        return row;
    }

    private static boolean compareCompRegions(List<Map<String, Object>> expected,
                                              List<Map<String, Object>> actual,
                                              List<String> warnings) {
        if (expected.size() != actual.size()) {
            warnings.add("expected " + expected.size() + " comp region(s) but found " + actual.size());
            return false;
        }
        List<Map<String, Object>> exp = new ArrayList<>(expected);
        List<Map<String, Object>> act = new ArrayList<>(actual);
        exp.sort((a, b) -> Double.compare(finiteOr(a.get("startBeat"), 0.0), finiteOr(b.get("startBeat"), 0.0)));
        act.sort((a, b) -> Double.compare(finiteOr(a.get("startBeat"), 0.0), finiteOr(b.get("startBeat"), 0.0)));
        boolean ok = true;
        for (int i = 0; i < exp.size(); i++) {
            Map<String, Object> e = exp.get(i);
            Map<String, Object> a = act.get(i);
            if (!closeNum(finiteOr(a.get("startBeat"), Double.NaN), finiteOr(e.get("startBeat"), Double.NaN), 1e-4)
                    || !closeNum(finiteOr(a.get("endBeat"), Double.NaN), finiteOr(e.get("endBeat"), Double.NaN), 1e-4)) {
                warnings.add("comp region " + i + " bounds mismatch: expected [" + e.get("startBeat")
                        + ", " + e.get("endBeat") + "] but got [" + a.get("startBeat")
                        + ", " + a.get("endBeat") + "]");
                ok = false;
            }
            String et = String.valueOf(e.get("takeName"));
            String at = String.valueOf(a.get("takeName"));
            if (!et.equals(at)) {
                warnings.add("comp region " + i + " take mismatch: expected '" + et + "' but got '" + at + "'");
                ok = false;
            }
            Integer ei = e.get("takeIndex") instanceof Number n ? n.intValue() : null;
            Integer ai = a.get("takeIndex") instanceof Number n ? n.intValue() : null;
            if (ei != null && ai != null && !ei.equals(ai)) {
                warnings.add("comp region " + i + " take index mismatch: expected " + ei + " but got " + ai);
                ok = false;
            }
        }
        return ok;
    }

    private static int intValueOrNull(Object value) {
        return value instanceof Number n ? n.intValue() : -1;
    }

    private static List<Map<String, Object>> splitChunkRanges(double start, double end, List<Double> beats) {
        List<Map<String, Object>> out = new ArrayList<>();
        double prev = start;
        for (double b : beats) {
            out.add(splitChunkRow(prev, b));
            prev = b;
        }
        out.add(splitChunkRow(prev, end));
        return out;
    }

    private static Map<String, Object> splitChunkRow(double start, double end) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("startBeat", start);
        row.put("endBeat", end);
        row.put("lengthBeats", end - start);
        return row;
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
            Class<?> noteClipClass = ReflectionRuntime.classForOptional(
                    "wH2", ctx.clip.getClass().getClassLoader());
            boolean notesClip = noteClipClass != null && noteClipClass.isInstance(ctx.clip);
            if (audio || !notesClip) {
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
            String label = "Print Launcher Clip (Offline)";
            UndoTransaction tx;
            try {
                tx = UndoTransaction.begin(ctx.document, label);
            } catch (UndoTransaction.Refused r) {
                return fail(409, "undo_refused", "Bitwig's edit transaction refused to start");
            }
            boolean started = true;

            Object newClip = null;
            boolean committed = false;
            try {
                Object trackTimeline = call(trackTarget, "fDr");
                Object playlist = call(trackTimeline, "mCZ");
                if (replaceOverlapping && !overlaps.isEmpty()) {
                    try {
                        call(playlist, "TaW", startBeats, endBeats);
                    } catch (NoSuchMethodException e) {
                        Class<?> apiTrackClass = ReflectionRuntime.classFor("ApiTrack", loader, true);
                        Class<?> cyGClass = ReflectionRuntime.classFor("cyG", loader);
                        Object apiTrack = apiTrackClass.getConstructor(cyGClass).newInstance(trackTarget);
                        Object apiTimeline = call(apiTrack, "clipTimeline");
                        call(apiTimeline, "clearTime", startBeats, endBeats);
                    }
                }

                newClip = ReflectionRuntime.resolveOp("notes.create", loader)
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
                tx.abortQuietly();
                return fail(500, "apply_failed", t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            committed = tx.commit();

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
        } catch (ReflectionUnavailable e) {
            return fail(501, "reflection_unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return fail(400, "bad_request", e.getMessage());
        } catch (Throwable t) {
            return fail(500, "reflection_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    static String gateStatus(ControllerHost host) {
        return ReflectionRuntime.gateStatusJson(host);
    }

    static String capabilitiesJson(ControllerHost host) {
        return ReflectionRuntime.capabilitiesJson(host);
    }

    static String reflectionSummaryJson(ControllerHost host) {
        return ReflectionRuntime.summaryJson(host);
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
            if (requireAudio && callOptional(clip, "d3I") == null) {
                return new ClipContext(clip, null,
                        fail(400, "not_audio_clip", "clip " + clip.getClass().getSimpleName()
                                + " is not an audio clip"));
            }
            Object document = findField(host, "mDocument");
            if (document == null) {
                Object doc = callOptional(clip, "yFC", ReflectionRuntime.classFor("TEy", null));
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

    /** Internal document (5.2: CtZ) held by the controller host, for diagnostic probes. */
    static Object documentTarget(ControllerHost host) {
        if (host == null) return null;
        return findField(host, "mDocument");
    }

    /** Internal Arrangement clip held by the public arranger cursor clip proxy. */
    static Object selectedArrangerClipTarget(Clip clipProxy) {
        if (clipProxy == null) return null;
        Object clip = findField(clipProxy, "mClip");
        if (clip != null) return clip;
        return callOptional(clipProxy, "getTarget");
    }

    /** Snapshot copy of a track's Arrangement clip list (5.2: cyG.fDr().mCZ().eU_()). */
    static List<Object> arrangerClipsList(Object trackTarget) {
        if (trackTarget == null) return null;
        try {
            return new ArrayList<>(arrangerClipsForTrack(trackTarget));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** One Arrangement clip object by lane index, or null when out of range. */
    static Object arrangerClipAt(Object trackTarget, int clipIndex) {
        List<Object> clips = arrangerClipsList(trackTarget);
        if (clips == null || clipIndex < 0 || clipIndex >= clips.size()) return null;
        return clips.get(clipIndex);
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
        if (ReflectionRuntime.hasOp("clip.cueTimeline")) {
            Object ion = ReflectionRuntime.invokeOp("clip.cueTimeline", clip, clip.getClass().getClassLoader());
            if (ion != null) return ion;
        }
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

    private static void checkGate(ControllerHost host) {
        ReflectionRuntime.require(host);
    }

    private static List<Object> clipContentObjects(Object clip) throws Exception {
        Object content = callOptional(clip, "d3I");
        if (content == null) return new ArrayList<>();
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
        } catch (ReflectionUnavailable e) {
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
        } else if (clip != null) {
            try {
                List<SourceNote> notes = readNoteClipNotes(clip);
                row.put("noteCount", notes.size());
                if (includeEvents) {
                    List<Map<String, Object>> noteRows = new ArrayList<>();
                    for (SourceNote n : notes) {
                        Map<String, Object> nr = new LinkedHashMap<>();
                        nr.put("channel", n.channel);
                        nr.put("key", n.key);
                        nr.put("startBeats", n.start);
                        nr.put("durationBeats", n.duration);
                        nr.put("velocity", n.velocity);
                        nr.put("offVelocity", n.offVelocity);
                        nr.put("muted", n.muted);
                        noteRows.add(nr);
                    }
                    row.put("notes", noteRows);
                }
            } catch (Throwable t) {
                row.put("noteError", t.getClass().getSimpleName() + ": " + t.getMessage());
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
        String path = eventSourceFilePath(event);
        if (path != null && !path.isBlank()) {
            int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            return slash >= 0 && slash + 1 < path.length() ? path.substring(slash + 1) : path;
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
        return Symbols.enumValue(loader, className, name);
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
        return Symbols.findField(target, name);
    }

    private static Object callOptional(Object target, String name, Object... args) {
        return Symbols.callOptional(target, name, args);
    }

    private static Object call(Object target, String name, Object... args) throws Exception {
        return Symbols.call(target, name, args);
    }

    private static List<?> asList(Object value) {
        return Symbols.asList(value);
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
