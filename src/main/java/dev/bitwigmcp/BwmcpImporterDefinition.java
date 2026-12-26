package dev.bitwigmcp;

import com.bitwig.extension.api.Color;
import com.bitwig.extension.api.project.Factory;
import com.bitwig.extension.api.project.Project;
import com.bitwig.extension.api.project.file.SampleReference;
import com.bitwig.extension.api.project.parameter.Unit;
import com.bitwig.extension.api.project.timeline.AudioClip;
import com.bitwig.extension.api.project.timeline.AudioClipContent;
import com.bitwig.extension.api.project.timeline.AudioNote;
import com.bitwig.extension.api.project.timeline.ClipContent;
import com.bitwig.extension.api.project.timeline.EventTimeline;
import com.bitwig.extension.api.project.timeline.InstrumentNote;
import com.bitwig.extension.api.project.timeline.NoteClip;
import com.bitwig.extension.api.project.timeline.NoteClipContent;
import com.bitwig.extension.api.project.timeline.WarpMarker;
import com.bitwig.extension.api.project.timeline.WarpMarkers;
import com.bitwig.extension.api.project.timeline.WarpMode;
import com.bitwig.extension.api.project.track.Track;
import com.bitwig.extension.importer.ClipFileImporter;
import com.bitwig.extension.importer.FileImporterExtensionDefinition;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Frozen v1 ".bwmcp" ClipFileImporter.
 * schemaVersion 1; type "notes" (free-time instrument clip) or "audio" (warped audio clip).
 * Bitwig requires exactly one track added to the temp project + content on the arrangement
 * clip timeline (no scenes) with nonzero duration.
 */
public final class BwmcpImporterDefinition extends FileImporterExtensionDefinition implements ClipFileImporter {
    private static final UUID ID = UUID.fromString("3c4d5e6f-7081-92a3-b4c5-d6e7f8091a2b");
    public static final String EXTENSION = ".bwmcp";
    public static final AtomicInteger CALL_COUNT = new AtomicInteger();
    public static volatile String LAST_DETAIL = "";

    @Override
    public String[] getSupportedFileExtensions() {
        return new String[] {"bwmcp"};
    }

    @Override
    public String getName() {
        return "DrumsMCP Importer";
    }

    @Override
    public String getAuthor() {
        return "DrumsMCP";
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public UUID getId() {
        return ID;
    }

    @Override
    public int getRequiredAPIVersion() {
        return 18;
    }

    @Override
    public void importClip(File file, Factory factory, Project project) {
        int n = CALL_COUNT.incrementAndGet();
        LAST_DETAIL = "";
        try {
            String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            Map<String, Object> spec = MiniJson.asObject(MiniJson.parse(text));
            int schemaVersion = MiniJson.asInt(spec.get("schemaVersion"), 1);
            if (schemaVersion != 1) {
                throw new IllegalArgumentException("unsupported schemaVersion: " + schemaVersion);
            }
            String type = MiniJson.asString(spec.get("type"), "");
            if ("notes".equalsIgnoreCase(type)) {
                importNoteClip(file, spec, factory, project);
            } else if ("audio".equalsIgnoreCase(type)) {
                importAudioClip(file, spec, factory, project);
            } else {
                throw new IllegalArgumentException("unknown .bwmcp type: '" + type + "' (expected notes|audio)");
            }
            marker(n + " OK type=" + type + " " + LAST_DETAIL + " " + file.getAbsolutePath() + "\n");
        } catch (RuntimeException | IOException e) {
            marker(n + " ERROR " + e.getClass().getSimpleName() + ": " + e.getMessage() + " " + file.getAbsolutePath() + "\n");
            throw e instanceof RuntimeException re ? re : new RuntimeException(e);
        }
    }

    private static void importNoteClip(File file, Map<String, Object> spec, Factory factory, Project project) {
        String name = MiniJson.asString(spec.get("name"), "DrumsMCP Notes");
        String trackTitle = MiniJson.asString(spec.get("trackTitle"), name);
        int[] ts = parseTimeSignature(MiniJson.asString(spec.get("timeSignature"), "4/4"));
        double durationBeats = MiniJson.asDouble(spec.get("durationBeats"),
                MiniJson.asDouble(spec.get("loopDurationBeats"), 4.0));
        double loopStartBeats = MiniJson.asDouble(spec.get("loopStartBeats"), 0.0);
        double loopDurationBeats = MiniJson.asDouble(spec.get("loopDurationBeats"), durationBeats);
        boolean loopEnabled = MiniJson.asBool(spec.get("loopEnabled"), true);

        Track track = factory.createInstrumentTrack();
        track.setTitle(trackTitle);
        project.getTrackGroup().addMainTrack(track);

        NoteClip clip = createClip(factory, "createNoteClip", NoteClip.class);
        clip.setTitle(name);
        clip.setTime(0.0);
        clip.setDuration(durationBeats);
        clip.setLoopStart(loopStartBeats);
        clip.setLoopDuration(loopDurationBeats);
        clip.setIsLoopEnabled(loopEnabled);
        clip.setPlayStartOffset(0.0);
        NoteClipContent content = (NoteClipContent) clip.getContent();
        content.setTimeSignature(factory.createTimeSignature(ts[0], ts[1], 16));

        EventTimeline timeline = contentTimeline(content);
        List<Object> notes = MiniJson.asList(spec.get("notes"));
        int written = 0;
        for (Object no : notes) {
            Map<String, Object> nm = MiniJson.asObject(no);
            int channel = MiniJson.asInt(nm.get("channel"), 0);
            int key = MiniJson.asInt(nm.get("key"), 36);
            double startBeats = MiniJson.asDouble(nm.get("startBeats"), 0.0);
            double duration = MiniJson.asDouble(nm.get("durationBeats"), 0.25);
            double velocity = normalizeVelocity(MiniJson.asDouble(nm.get("velocity"), 0.8));
            double releaseVelocity = normalizeVelocity(MiniJson.asDouble(nm.get("releaseVelocity"), 0.0));
            InstrumentNote note = factory.createInstrumentNote(channel, key, startBeats, duration, velocity, releaseVelocity);
            note.setIsMuted(MiniJson.asBool(nm.get("muted"), false));
            if (nm.containsKey("chance")) note.setChance(clamp01(MiniJson.asDouble(nm.get("chance"), 1.0)));
            if (nm.containsKey("pan")) {
                double pan = clampPan(MiniJson.asDouble(nm.get("pan"), 0.0));
                note.getPan().setValue(pan, Unit.NONE);
            }
            if (nm.containsKey("gain")) {
                double gain = MiniJson.asDouble(nm.get("gain"), 0.0);
                if (gain != 0.0) note.getGain().setValue(gain, Unit.NONE);
            }
            timeline.addEvent(note);
            written++;
        }
        track.clipTimeline().addEvent(clip);
        LAST_DETAIL = "notes=" + written + " loopDuration=" + loopDurationBeats;
    }

    private static void importAudioClip(File file, Map<String, Object> spec, Factory factory, Project project) throws IOException {
        String name = MiniJson.asString(spec.get("name"), "DrumsMCP Audio");
        String trackTitle = MiniJson.asString(spec.get("trackTitle"), name);
        String samplePath = MiniJson.asString(spec.get("samplePath"), MiniJson.asString(spec.get("wav"), ""));
        if (samplePath.isEmpty()) throw new IllegalArgumentException("audio spec needs 'samplePath'");
        File wav;
        if (samplePath.startsWith("/")) {
            wav = new File(samplePath);
        } else {
            wav = new File(file.getAbsoluteFile().getParentFile(), samplePath);
        }
        if (!wav.isFile()) throw new IllegalArgumentException("samplePath not found: " + wav.getAbsolutePath());
        int[] ts = parseTimeSignature(MiniJson.asString(spec.get("timeSignature"), "4/4"));
        double durationBeats = MiniJson.asDouble(spec.get("durationBeats"),
                MiniJson.asDouble(spec.get("loopDurationBeats"), 8.0));
        double loopStartBeats = MiniJson.asDouble(spec.get("loopStartBeats"), 0.0);
        double loopDurationBeats = MiniJson.asDouble(spec.get("loopDurationBeats"), durationBeats);
        boolean loopEnabled = MiniJson.asBool(spec.get("loopEnabled"), true);

        Track track = factory.createAudioTrack();
        track.setTitle(trackTitle);
        project.getTrackGroup().addMainTrack(track);

        AudioClip clip = createClip(factory, "createAudioClip", AudioClip.class);
        clip.setTitle(name);
        clip.setTime(0.0);
        clip.setDuration(durationBeats);
        clip.setLoopStart(loopStartBeats);
        clip.setLoopDuration(loopDurationBeats);
        clip.setIsLoopEnabled(loopEnabled);
        clip.setPlayStartOffset(0.0);
        AudioClipContent content = (AudioClipContent) clip.getContent();
        content.setTimeSignature(factory.createTimeSignature(ts[0], ts[1], 16));

        SampleReference ref = factory.createSampleReferenceForLocalFile(wav);
        AudioNote note = factory.createAudioNote(0.0, durationBeats, ref);
        WarpMarkers markers = factory.createWarpEvents();
        if (spec.get("warps") instanceof List<?> warpList) {
            for (Object wo : warpList) {
                Map<String, Object> wm = MiniJson.asObject(wo);
                double beat = MiniJson.asDouble(wm.get("beat"), 0.0);
                double sec = MiniJson.asDouble(wm.get("sec"), 0.0);
                markers.addWarpEvent(beat, sec);
            }
        }
        note.setWarpEvents(markers);
        String warpModeStr = MiniJson.asString(spec.get("warpMode"), "ELASTIQUE");
        note.setWarpMode(WarpMode.valueOf(warpModeStr.toUpperCase()));
        note.setPreserveFormants(MiniJson.asBool(spec.get("preserveFormants"), true));

        EventTimeline timeline = contentTimeline(content);
        timeline.addEvent(note);
        track.clipTimeline().addEvent(clip);

        StringBuilder detail = new StringBuilder();
        WarpMarkers readback = note.getWarpEvents();
        detail.append("warps=").append(readback.getWarpMarkerCount());
        for (int i = 0; i < readback.getWarpMarkerCount(); i++) {
            WarpMarker m = readback.getWarpMarkerAt(i);
            detail.append(" [beat=").append(m.getBeatTime()).append(",sec=").append(m.getSeconds()).append(']');
        }
        detail.append(" mode=").append(note.getWarpMode()).append(" preserveFormants=").append(note.getPreserveFormants());
        LAST_DETAIL = detail.toString();
    }

    /**
     * 5.2 exposes createNoteClip()/createAudioClip(); 6.1.10 added a boolean
     * parameter (ignored by the host factory). Resolve either signature at runtime.
     */
    private static <T> T createClip(Factory factory, String method, Class<T> type) {
        try {
            java.lang.reflect.Method m;
            try {
                m = Factory.class.getMethod(method);
                return type.cast(m.invoke(factory));
            } catch (NoSuchMethodException e) {
                m = Factory.class.getMethod(method, boolean.class);
                return type.cast(m.invoke(factory, false));
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot call Factory." + method + ": " + e, e);
        }
    }

    /**
     * 5.2 exposes ClipContent.getNoteTimeline(); 6.1.10 renamed it to getEventTimeline().
     * Both return an EventTimeline.
     */
    private static EventTimeline contentTimeline(Object content) {
        try {
            java.lang.reflect.Method m;
            try {
                m = ClipContent.class.getMethod("getEventTimeline");
            } catch (NoSuchMethodException e) {
                m = ClipContent.class.getMethod("getNoteTimeline");
            }
            return (EventTimeline) m.invoke(content);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot get clip content timeline: " + e, e);
        }
    }

    private static int[] parseTimeSignature(String ts) {
        try {
            String[] parts = ts.trim().split("/");
            return new int[] {Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
        } catch (RuntimeException e) {
            return new int[] {4, 4};
        }
    }

    private static double normalizeVelocity(double v) {
        if (v > 1.0 && v <= 127.0) v = v / 127.0;
        return clamp01(v);
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double clampPan(double v) {
        return Math.max(-1.0, Math.min(1.0, v));
    }

    private static boolean debugEnabled() {
        String env = System.getenv("DRUMSMCP_DEBUG");
        if (env != null && (env.equals("1") || env.equalsIgnoreCase("true"))) return true;
        String prop = System.getProperty("drumsmcp.debug");
        return prop != null && (prop.equals("1") || prop.equalsIgnoreCase("true"));
    }

    private static void marker(String line) {
        if (!debugEnabled()) return;
        try {
            Path marker = Paths.get("/tmp/drumsmcp-importer-called.txt");
            Files.writeString(marker, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // best-effort debug only
        }
    }
}
