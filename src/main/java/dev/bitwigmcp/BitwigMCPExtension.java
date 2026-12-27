package dev.bitwigmcp;

import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.Action;
import com.bitwig.extension.controller.api.ActionCategory;
import com.bitwig.extension.controller.api.Application;
import com.bitwig.extension.controller.api.Arranger;
import com.bitwig.extension.controller.api.Channel;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ClipLauncherSlotBank;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorDevice;
import com.bitwig.extension.controller.api.CursorDeviceFollowMode;
import com.bitwig.extension.controller.api.CursorRemoteControlsPage;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.CueMarker;
import com.bitwig.extension.controller.api.CueMarkerBank;
import com.bitwig.extension.controller.api.Device;
import com.bitwig.extension.controller.api.DeviceBank;
import com.bitwig.extension.controller.api.DeviceLayer;
import com.bitwig.extension.controller.api.DeviceLayerBank;
import com.bitwig.extension.controller.api.DrumPad;
import com.bitwig.extension.controller.api.DrumPadBank;
import com.bitwig.extension.controller.api.InsertionPoint;
import com.bitwig.extension.controller.api.NoteOccurrence;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.Parameter;
import com.bitwig.extension.controller.api.PinnableCursorClip;
import com.bitwig.extension.controller.api.PlayingNote;
import com.bitwig.extension.controller.api.Project;
import com.bitwig.extension.controller.api.RemoteControl;
import com.bitwig.extension.controller.api.Scene;
import com.bitwig.extension.controller.api.SceneBank;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.Track;
import com.bitwig.extension.controller.api.TrackBank;
import com.bitwig.extension.controller.api.Transport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.bitwigmcp.reflect.DocumentThread;
import dev.bitwigmcp.reflect.HostGate;
import dev.bitwigmcp.reflect.HostProfile;
import dev.bitwigmcp.reflect.StaleListenerGuard;
import dev.bitwigmcp.reflect.UndoTransaction;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * BitwigMCP Bridge v1.
 * Thin, stateless Bitwig extension exposing a localhost JSON HTTP API on 127.0.0.1:8182.
 * All Controller API access happens on Bitwig's control-surface thread; every shared cursor-chain
 * operation is serialized through a single-flight FIFO queue.
 */
public final class BitwigMCPExtension extends ControllerExtension {
    private static final int PORT = resolvePort();
    private static final String BRIDGE_VERSION = "1.35.0";

    private static int resolvePort() {
        String value = System.getProperty("drumsmcp.port");
        if (value == null || value.isBlank()) value = System.getenv("DRUMSMCP_PORT");
        if (value != null && !value.isBlank()) {
            try {
                int port = Integer.parseInt(value.trim());
                if (port > 0 && port < 65536) return port;
            } catch (NumberFormatException ignored) {
                // fall back to the default port
            }
        }
        return 8182;
    }
    /** Versions that expose the experimental, profile-gated reflection endpoints. */
    private static final String[] REFLECTION_ENDPOINT_VERSIONS = {"5.2", "6.1.10"};
    private static final int TRACK_BANK_SIZE = 64;
    private static final int SCENE_BANK_SIZE = 16;
    private static final int DEVICE_BANK_SIZE = 8;
    private static final int DEVICE_REMOTE_PAGE_SIZE = 8;
    private static final int CLIP_GRID_WIDTH = 16384;
    private static final int CLIP_GRID_HEIGHT = 128;
    /** Number of pads in one visible Drum Machine pad bank (4x4 page). */
    private static final int PAD_BANK_SIZE = 16;
    /** MIDI key of C1, the natural scroll alignment of the Drum Machine pad grid (bank 36..51). */
    private static final int PAD_C1_KEY = 36;
    /** Settle budgets for pad-bank scrolling and for pad + Sampler materialization. */
    private static final long PAD_SCROLL_SETTLE_MS = 3000L;
    private static final long PAD_LOAD_SETTLE_MS = 5000L;
    /** Settle budgets for loading a Drum Machine kit preset (pad slots load asynchronously). */
    private static final long PRESET_LOAD_SETTLE_MS = 12000L;
    private static final int PRESET_PAD_STABLE_POLLS = 3;
    /** Budget for moving the Drum Machine UI pad-grid widget to the same bank (via reflection). */
    private static final long PAD_UI_FOCUS_SETTLE_MS = 1800L;
    private static final double DEFAULT_STEP_SIZE = 0.25;
    private static final long FOCUS_PHASE_MS = 2500L;
    private static final int MAX_SCAN_STEPS = 8192;
    private static final int MAX_PAD_PARAMS = 64;
    private static final String DRUM_MACHINE_DEVICE_ID = "8ea97e45-0255-40fd-bc7e-94419741e9d1";
    private static final long TRACK_OP_TIMEOUT_MS = 5000L;
    private static final int FLAT_BANK_SIZE = 32;
    private static final int LAYER_BANK_SIZE = 4;
    private static final int CUE_MARKER_BANK_SIZE = 64;
    private static final int BASS_LAYER_TRACK_INDEX = 5;
    private static final int BASS_LAYER_DEVICE_INDEX = 0;

    private final ControllerHost host;
    private TrackBank trackBank;
    private DeviceBank[] trackDeviceBanks;
    private TrackBank flatTrackBank;
    private DeviceBank[] flatDeviceBanks;
    private TrackBank bassGroupChildBank;
    private DeviceBank[] bassGroupChildDeviceBanks;
    private DeviceLayerBank bassLayerBank;
    private DeviceBank[] bassLayerDeviceBanks;
    private String bassLayerInitError;
    private SceneBank sceneBank;
    private Transport transport;
    private Application application;
    private com.bitwig.extension.controller.api.StringValue panelLayoutValue;
    private com.bitwig.extension.controller.api.StringValue displayProfileValue;
    private Project project;
    private Action[] appActions;
    private Arranger arranger;
    private CueMarkerBank cueMarkerBank;
    // --- Poly Grid safety guards -------------------------------------
    // Empirically, inspecting a grid after in-session mutation (or even at some
    // points after reload) can lead Bitwig's save serializer to crash with an
    // HMn.caD NullPointerException. Track mutated/quarantined grid targets and
    // clear them only when the project is saved/reloaded (isModified == false)
    // or switched. See docs/explanation/spikes/grid-module-reflection-5.2.md.
    private final java.util.Set<String> gridMutatedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> gridQuarantineKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile String gridGuardProject = null;
    private final java.util.Map<String, WatchSnapshot> watchSnapshots = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class WatchSnapshot {
        final String targetKind;
        final int trackIndex;
        final int deviceIndex;
        final String deviceName;
        final int clipIndex;
        final boolean arrangerSelected;
        final String label;
        final List<String> fields;
        final List<String> paths;
        final Map<String, String> values;

        WatchSnapshot(String targetKind, int trackIndex, int deviceIndex, String deviceName,
                      int clipIndex, boolean arrangerSelected, String label,
                      List<String> fields, List<String> paths, Map<String, String> values) {
            this.targetKind = targetKind;
            this.trackIndex = trackIndex;
            this.deviceIndex = deviceIndex;
            this.deviceName = deviceName;
            this.clipIndex = clipIndex;
            this.arrangerSelected = arrangerSelected;
            this.label = label;
            this.fields = fields;
            this.paths = paths;
            this.values = values;
        }
    }

    private static final class ProbeTarget {
        String kind = "device";
        int trackIndex = -1;
        int deviceIndex = -1;
        String deviceName = "";
        int clipIndex = -1;
        boolean arrangerSelected = false;
        String label = "";
        Object object;
        int status = 200;
        String errorCode = null;
        String errorMessage = null;
    }

    private CursorTrack cursorTrack;
    private PinnableCursorClip cursorClip;
    private Clip arrangerClip;

    private CursorTrack kitTrack;
    private DeviceBank kitDeviceBank;
    private CursorDevice kitDevice;
    /** Visible 16-pad Drum Machine bank: item 0 == absolute pad key `channelScrollPosition()`. */
    private DrumPadBank kitPadBank;
    /** Absolute 128-pad window over all pads: item i == absolute key i while scroll is 0. */
    private DrumPadBank kitPadAllBank;
    /** Note-on latch per absolute pad key: {lastOnNanos, velocity127, count} from pad note observers. */
    private final Map<Integer, long[]> padTriggerLatch = new ConcurrentHashMap<>();
    /** Latest Drum Machine UI pad-grid (scroll_position) focus result from reflection. */
    private volatile PadFocusReflection.FocusResult lastUiPadFocus;
    /** Latest document-editor panel visibility state from reflection. */
    private volatile PanelReflection.State lastPanelState;
    private DeviceBank[] kitPadDeviceBanks;
    private CursorRemoteControlsPage[][] kitPadRemoteControls;
    private CursorRemoteControlsPage kitRemoteControls;

    private CursorTrack selectedTrack;
    private CursorTrack devTrack;
    private CursorDevice devDevice;
    private CursorRemoteControlsPage devRemoteControls;

    private HttpServer server;
    private ExecutorService httpExecutor;

    private final Object queueLock = new Object();
    private final ArrayDeque<Pending> pendingQueue = new ArrayDeque<>();
    private Pending current;

    BitwigMCPExtension(BitwigMCPExtensionDefinition definition, ControllerHost host) {
        super(definition, host);
        this.host = host;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    public void init() {
        transport = host.createTransport();
        transport.isArrangerLoopEnabled().markInterested();
        transport.arrangerLoopStart().markInterested();
        transport.arrangerLoopDuration().markInterested();
        application = host.createApplication();
        project = host.getProject();
        application.projectName().markInterested();
        project.isModified().markInterested();
        arranger = host.createArranger();
        arranger.areCueMarkersVisible().markInterested();
        arranger.isClipLauncherVisible().markInterested();
        arranger.isTimelineVisible().markInterested();
        cueMarkerBank = arranger.createCueMarkerBank(CUE_MARKER_BANK_SIZE);
        for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
            CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(i);
            marker.exists().markInterested();
            marker.name().markInterested();
            marker.position().markInterested();
            try {
                marker.getColor().markInterested();
            } catch (Throwable ignored) {
                // color is best effort
            }
        }

        trackBank = host.createTrackBank(TRACK_BANK_SIZE, 0, SCENE_BANK_SIZE);
        sceneBank = host.createSceneBank(SCENE_BANK_SIZE);

        cursorTrack = host.createCursorTrack("DRUMSMCP_TRACK", "DrumsMCP track", 0, 0, false);
        cursorClip = cursorTrack.createLauncherCursorClip(CLIP_GRID_WIDTH, CLIP_GRID_HEIGHT);

        cursorTrack.name().markInterested();
        cursorTrack.position().markInterested();
        cursorClip.exists().markInterested();
        cursorClip.getLoopStart().markInterested();
        cursorClip.getLoopLength().markInterested();
        cursorClip.getPlayStart().markInterested();
        cursorClip.getPlayStop().markInterested();
        cursorClip.isLoopEnabled().markInterested();
        cursorClip.getShuffle().markInterested();
        cursorClip.getAccent().markInterested();
        cursorClip.canScrollStepsBackwards().markInterested();
        cursorClip.canScrollStepsForwards().markInterested();
        arrangerClip = host.createArrangerCursorClip(CLIP_GRID_WIDTH, CLIP_GRID_HEIGHT);
        arrangerClip.exists().markInterested();
        arrangerClip.getLoopStart().markInterested();
        arrangerClip.getLoopLength().markInterested();
        arrangerClip.getPlayStart().markInterested();
        arrangerClip.getPlayStop().markInterested();
        arrangerClip.isLoopEnabled().markInterested();
        arrangerClip.getTrack().name().markInterested();
        arrangerClip.getTrack().position().markInterested();
        application.canUndo().markInterested();

        transport.isPlaying().markInterested();
        transport.isArrangerRecordEnabled().markInterested();
        transport.playPosition().markInterested();
        transport.tempo().markInterested();
        transport.tempo().value().markInterested();
        transport.tempo().displayedValue().markInterested();
        transport.timeSignature().markInterested();

        trackDeviceBanks = new DeviceBank[TRACK_BANK_SIZE];
        for (int t = 0; t < TRACK_BANK_SIZE; t++) {
            Track track = (Track) trackBank.getItemAt(t);
            track.name().markInterested();
            track.position().markInterested();
            track.exists().markInterested();
            track.trackType().markInterested();
            track.mute().markInterested();
            track.solo().markInterested();
            track.arm().markInterested();
            track.volume().value().markInterested();
            track.volume().displayedValue().markInterested();
            track.pan().value().markInterested();
            track.pan().displayedValue().markInterested();
            ClipLauncherSlotBank slots = track.clipLauncherSlotBank();
            for (int s = 0; s < slots.getSizeOfBank(); s++) {
                ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(s);
                slot.hasContent().markInterested();
                slot.name().markInterested();
                slot.isSelected().markInterested();
                slot.isPlaying().markInterested();
                slot.isPlaybackQueued().markInterested();
            }
            DeviceBank db = track.createDeviceBank(DEVICE_BANK_SIZE);
            trackDeviceBanks[t] = db;
            for (int d = 0; d < db.getSizeOfBank(); d++) {
                Device dev = (Device) db.getItemAt(d);
                dev.exists().markInterested();
                dev.hasDrumPads().markInterested();
                dev.name().markInterested();
                dev.presetName().markInterested();
                dev.position().markInterested();
                dev.isEnabled().markInterested();
                dev.deviceType().markInterested();
            }
        }
        for (int si = 0; si < sceneBank.getSizeOfBank(); si++) {
            Scene scene = sceneBank.getScene(si);
            scene.exists().markInterested();
            scene.name().markInterested();
        }

        initFlatBank();
        initBassGroupChildren();
        initBassLayers();
        try {
            appActions = application.getActions();
        } catch (Throwable t) {
            appActions = null;
            log("BitwigMCP: app actions unavailable: " + t);
        }
        try {
            panelLayoutValue = application.panelLayout();
            panelLayoutValue.markInterested();
            displayProfileValue = application.displayProfile();
            displayProfileValue.markInterested();
        } catch (Throwable t) {
            log("BitwigMCP: panel layout values unavailable: " + t);
        }

        // Kit introspection proxies (must be created + marked interested during init()).
        kitTrack = host.createCursorTrack("DRUMSMCP_KIT_TRACK", "DrumsMCP kit track", 0, 0, false);
        kitTrack.name().markInterested();
        kitTrack.position().markInterested();
        kitDeviceBank = kitTrack.createDeviceBank(DEVICE_BANK_SIZE);
        for (int d = 0; d < kitDeviceBank.getSizeOfBank(); d++) {
            Device dev = (Device) kitDeviceBank.getItemAt(d);
            dev.exists().markInterested();
            dev.name().markInterested();
            dev.presetName().markInterested();
            dev.hasDrumPads().markInterested();
            dev.position().markInterested();
        }
        kitDevice = kitTrack.createCursorDevice("DRUMSMCP_KIT_DEVICE", "DrumsMCP kit device", 0,
                CursorDeviceFollowMode.FIRST_INSTRUMENT_OR_DEVICE);
        kitDevice.exists().markInterested();
        kitDevice.name().markInterested();
        kitDevice.presetName().markInterested();
        kitDevice.hasDrumPads().markInterested();
        kitDevice.position().markInterested();
        // Two pad windows onto the same Drum Machine:
        //  - kitPadBank: the visible 16-pad bank (4x4 page). Item 0 is the pad at absolute
        //    MIDI key == channelScrollPosition(); scrolling this bank moves the visible page
        //    (C1 = key 36 is the natural alignment).
        //  - kitPadAllBank: a full 128-pad window over every pad. A 128-wide window over the
        //    128 pad channels cannot scroll (scroll is clamped to 0), so item i is always the
        //    pad with absolute key i. Per-pad device banks and remote-control pages are attached
        //    to this bank's item proxies, keeping absolute-key lookups stable no matter where
        //    the visible 16-pad bank is scrolled by the user or by load_sample_to_pad.
        kitPadBank = kitDevice.createDrumPadBank(PAD_BANK_SIZE);
        kitPadBank.cursorIndex().markInterested();
        kitPadBank.channelScrollPosition().markInterested();
        kitPadBank.channelCount().markInterested();
        for (int p = 0; p < kitPadBank.getSizeOfBank(); p++) {
            Channel pad = (Channel) kitPadBank.getItemAt(p);
            pad.exists().markInterested();
            pad.name().markInterested();
            pad.mute().markInterested();
            pad.solo().markInterested();
            pad.volume().value().markInterested();
            pad.volume().displayedValue().markInterested();
            pad.pan().value().markInterested();
            pad.pan().displayedValue().markInterested();
        }
        kitPadAllBank = kitDevice.createDrumPadBank(CLIP_GRID_HEIGHT);
        kitPadAllBank.cursorIndex().markInterested();
        kitPadAllBank.channelScrollPosition().markInterested();
        kitPadAllBank.channelCount().markInterested();
        try {
            // Keep visible-window indication on the 16-pad bank only.
            kitPadAllBank.setIndication(false);
        } catch (Throwable ignored) {
            // best effort
        }
        kitPadDeviceBanks = new DeviceBank[CLIP_GRID_HEIGHT];
        kitPadRemoteControls = new CursorRemoteControlsPage[CLIP_GRID_HEIGHT][];
        for (int p = 0; p < kitPadAllBank.getSizeOfBank(); p++) {
            Channel pad = (Channel) kitPadAllBank.getItemAt(p);
            pad.exists().markInterested();
            pad.name().markInterested();
            pad.mute().markInterested();
            pad.solo().markInterested();
            pad.volume().value().markInterested();
            pad.volume().displayedValue().markInterested();
            pad.pan().value().markInterested();
            pad.pan().displayedValue().markInterested();
            pad.playingNotes().markInterested();
            pad.addNoteObserver((isNoteOn, note, velocity) -> {
                if (!isNoteOn) return;
                long vel127 = Math.max(0L, Math.min(127L, Math.round(velocity * 127f)));
                padTriggerLatch.compute(note, (k, prev) -> prev == null
                        ? new long[]{System.nanoTime(), vel127, 1L}
                        : new long[]{System.nanoTime(), vel127, prev[2] + 1L});
            });
            if (p < CLIP_GRID_HEIGHT && pad instanceof DrumPad) {
                DeviceBank padDevices = ((DrumPad) pad).createDeviceBank(4);
                kitPadDeviceBanks[p] = padDevices;
                CursorRemoteControlsPage[] padRcs = new CursorRemoteControlsPage[padDevices.getSizeOfBank()];
                for (int d = 0; d < padDevices.getSizeOfBank(); d++) {
                    Device dev = (Device) padDevices.getItemAt(d);
                    dev.exists().markInterested();
                    dev.name().markInterested();
                    dev.sampleName().markInterested();
                    if (d == 0) {
                        CursorRemoteControlsPage padRc = dev.createCursorRemoteControlsPage(8);
                        padRc.pageNames().markInterested();
                        padRc.pageCount().markInterested();
                        padRc.selectedPageIndex().markInterested();
                        for (int i = 0; i < padRc.getParameterCount(); i++) {
                            RemoteControl rc = padRc.getParameter(i);
                            rc.exists().markInterested();
                            rc.name().markInterested();
                            rc.value().markInterested();
                            rc.displayedValue().markInterested();
                        }
                        padRcs[d] = padRc;
                    }
                }
                kitPadRemoteControls[p] = padRcs;
            }
        }
        kitRemoteControls = kitDevice.createCursorRemoteControlsPage(8);
        kitRemoteControls.pageNames().markInterested();
        kitRemoteControls.selectedPageIndex().markInterested();
        kitRemoteControls.pageCount().markInterested();
        for (int i = 0; i < kitRemoteControls.getParameterCount(); i++) {
            RemoteControl rc = kitRemoteControls.getParameter(i);
            rc.exists().markInterested();
            rc.name().markInterested();
            rc.value().markInterested();
            rc.displayedValue().markInterested();
        }

        // Selected-track and generic-device proxies (used by core list_devices / set_device_param).
        selectedTrack = host.createCursorTrack("DRUMSMCP_SEL_TRACK", "DrumsMCP selected track", 0, 0, true);
        selectedTrack.exists().markInterested();
        selectedTrack.name().markInterested();
        selectedTrack.position().markInterested();

        devTrack = host.createCursorTrack("DRUMSMCP_DEV_TRACK", "DrumsMCP device track", 0, 0, false);
        devTrack.exists().markInterested();
        devTrack.name().markInterested();
        devTrack.position().markInterested();
        devDevice = devTrack.createCursorDevice("DRUMSMCP_DEV_DEVICE", "DrumsMCP device", 0,
                CursorDeviceFollowMode.FIRST_INSTRUMENT_OR_DEVICE);
        devDevice.exists().markInterested();
        devDevice.name().markInterested();
        devDevice.presetName().markInterested();
        devDevice.position().markInterested();
        devDevice.hasDrumPads().markInterested();
        devDevice.isEnabled().markInterested();
        devDevice.deviceType().markInterested();
        devRemoteControls = devDevice.createCursorRemoteControlsPage(DEVICE_REMOTE_PAGE_SIZE);
        devRemoteControls.pageNames().markInterested();
        devRemoteControls.selectedPageIndex().markInterested();
        devRemoteControls.pageCount().markInterested();
        for (int i = 0; i < devRemoteControls.getParameterCount(); i++) {
            RemoteControl rc = devRemoteControls.getParameter(i);
            rc.exists().markInterested();
            rc.name().markInterested();
            rc.value().markInterested();
            rc.displayedValue().markInterested();
        }

        try {
            // Select the active reflection profile before any HTTP handler (or the
            // document-thread dispatcher) can lazily resolve host symbols.
            HostGate.inspect(host);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            httpExecutor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "bitwig-mcp-http");
                t.setDaemon(true);
                return t;
            });
            server.setExecutor(httpExecutor);
            server.createContext("/v1/health", ex -> dispatch(ex, this::handleHealth));
            server.createContext("/v1/capabilities", ex -> dispatch(ex, this::handleCapabilities));
            server.createContext("/v1/project", ex -> dispatch(ex, this::handleProject));
            server.createContext("/v1/session", ex -> dispatch(ex, this::handleSession));
            server.createContext("/v1/track/create", ex -> dispatch(ex, this::handleTrackCreate));
            server.createContext("/v1/track/duplicate", ex -> dispatch(ex, this::handleTrackDuplicate));
            server.createContext("/v1/track/delete", ex -> dispatch(ex, this::handleTrackDelete));
            server.createContext("/v1/track/state", ex -> dispatch(ex, this::handleTrackState));
            server.createContext("/v1/track/rename", ex -> dispatch(ex, this::handleTrackRename));
            server.createContext("/v1/track/group", ex -> dispatch(ex, this::handleTrackGroup));
            server.createContext("/v1/track/ungroup", ex -> dispatch(ex, this::handleTrackUngroup));
            server.createContext("/v1/track/move", ex -> dispatch(ex, this::handleTrackMove));
            server.createContext("/v1/track/drum-machine", ex -> dispatch(ex, this::handleTrackDrumMachine));
            server.createContext("/v1/track/device", ex -> dispatch(ex, this::handleTrackDevice));
            server.createContext("/v1/devices/insert", ex -> dispatch(ex, this::handleTrackDevice));
            server.createContext("/v1/track/drum-pad/sample", ex -> dispatch(ex, this::handleDrumPadSample));
            server.createContext("/v1/track/drum-pad/scroll", ex -> dispatch(ex, this::handlePadScroll));
            server.createContext("/v1/track/drum-pad/triggers", ex -> dispatch(ex, this::handlePadTriggers));
            server.createContext("/v1/track/drum-pad/device", ex -> dispatch(ex, this::handlePadDevice));
            server.createContext("/v1/pad/params", ex -> dispatch(ex, this::handlePadParams));
            server.createContext("/v1/arranger/clip", ex -> dispatch(ex, this::handleArrangerClip));
            server.createContext("/v1/arranger/clip/notes", ex -> dispatch(ex, this::handleArrangerNotes));
            server.createContext("/v1/kit", ex -> dispatch(ex, this::handleKit));
            server.createContext("/v1/kit/focus", ex -> dispatch(ex, this::handleKitFocus));
            server.createContext("/v1/panels", ex -> dispatch(ex, this::handlePanels));
            server.createContext("/v1/view/context", ex -> dispatch(ex, this::handleViewContext));
            server.createContext("/v1/params", ex -> dispatch(ex, this::handleParams));
            server.createContext("/v1/clip/grid", ex -> dispatch(ex, this::handleGrid));
            server.createContext("/v1/clip/import", ex -> dispatch(ex, this::handleImport));
            server.createContext("/v1/clip/properties", ex -> dispatch(ex, this::handleClipProperties));
            for (String version : REFLECTION_ENDPOINT_VERSIONS) {
                registerReflectionRoutes(server, version);
            }
            server.createContext("/v1/clip", ex -> dispatch(ex, this::handleClipDelete));
            server.createContext("/v1/transport", ex -> dispatch(ex, this::handleTransport));
            server.createContext("/v1/scene", ex -> dispatch(ex, this::handleScene));
            server.createContext("/v1/devices", ex -> dispatch(ex, this::handleDevices));
            server.createContext("/v1/device/param", ex -> dispatch(ex, this::handleDeviceParam));
            server.createContext("/v1/device/delete", ex -> dispatch(ex, this::handleDeviceDelete));
            server.createContext("/v1/flat/tracks", ex -> dispatch(ex, this::handleFlatTracks));
            server.createContext("/v1/group/children", ex -> dispatch(ex, this::handleGroupChildren));
            server.createContext("/v1/device/layers", ex -> dispatch(ex, this::handleDeviceLayers));
            server.createContext("/v1/device/layer/add", ex -> dispatch(ex, this::handleLayerAdd));
            server.createContext("/v1/device/layer/state", ex -> dispatch(ex, this::handleLayerState));
            server.createContext("/v1/device/layer/device", ex -> dispatch(ex, this::handleLayerDevice));
            server.createContext("/v1/device/layer/param", ex -> dispatch(ex, this::handleLayerParam));
            server.createContext("/v1/device/layer/automation", ex -> dispatch(ex, this::handleLayerAutomation));
            server.createContext("/v1/app/actions", ex -> dispatch(ex, this::handleAppActions));
            server.createContext("/v1/app/action", ex -> dispatch(ex, this::handleAppAction));
            server.createContext("/v1/markers", ex -> dispatch(ex, this::handleMarkers));
            server.createContext("/v1/marker", ex -> dispatch(ex, this::handleMarker));
            server.start();
            log("BitwigMCP: v" + BRIDGE_VERSION + " listening on 127.0.0.1:" + PORT);
        } catch (Throwable t) {
            log("BitwigMCP: failed to start HTTP server: " + t);
            stopHttpServer();
        }
    }

    /** Flat bank spanning every nested track, including children hidden inside group tracks. */
    private void initFlatBank() {
        flatTrackBank = host.createTrackBank(FLAT_BANK_SIZE, 0, 0, true);
        flatDeviceBanks = new DeviceBank[FLAT_BANK_SIZE];
        for (int t = 0; t < FLAT_BANK_SIZE; t++) {
            Track track = (Track) flatTrackBank.getItemAt(t);
            track.name().markInterested();
            track.position().markInterested();
            track.exists().markInterested();
            track.trackType().markInterested();
            track.mute().markInterested();
            track.solo().markInterested();
            track.arm().markInterested();
            track.volume().value().markInterested();
            track.volume().displayedValue().markInterested();
            track.pan().value().markInterested();
            track.pan().displayedValue().markInterested();
            DeviceBank db = track.createDeviceBank(DEVICE_BANK_SIZE);
            flatDeviceBanks[t] = db;
            for (int d = 0; d < db.getSizeOfBank(); d++) {
                Device dev = (Device) db.getItemAt(d);
                dev.exists().markInterested();
                dev.hasDrumPads().markInterested();
                dev.name().markInterested();
                dev.presetName().markInterested();
                dev.position().markInterested();
                dev.isEnabled().markInterested();
                dev.deviceType().markInterested();
            }
        }
    }

    /** Child track bank for the Bass group (Track 4); reveals tracks hidden inside the group. */
    private void initBassGroupChildren() {
        try {
            Track group = (Track) trackBank.getItemAt(4);
            bassGroupChildBank = group.createTrackBank(8, 0, 0, true);
            bassGroupChildDeviceBanks = new DeviceBank[8];
            for (int t = 0; t < 8; t++) {
                Track track = (Track) bassGroupChildBank.getItemAt(t);
                track.name().markInterested();
                track.position().markInterested();
                track.exists().markInterested();
                track.trackType().markInterested();
                track.mute().markInterested();
                track.solo().markInterested();
                track.arm().markInterested();
                track.volume().value().markInterested();
                track.volume().displayedValue().markInterested();
                track.pan().value().markInterested();
                track.pan().displayedValue().markInterested();
                DeviceBank db = track.createDeviceBank(DEVICE_BANK_SIZE);
                bassGroupChildDeviceBanks[t] = db;
                for (int d = 0; d < db.getSizeOfBank(); d++) {
                    Device dev = (Device) db.getItemAt(d);
                    dev.exists().markInterested();
                    dev.hasDrumPads().markInterested();
                    dev.name().markInterested();
                    dev.presetName().markInterested();
                    dev.position().markInterested();
                    dev.isEnabled().markInterested();
                    dev.deviceType().markInterested();
                    dev.hasLayers().markInterested();
                }
            }
            log("BitwigMCP: bass group child bank initialized");
        } catch (Throwable t) {
            bassGroupChildBank = null;
            bassGroupChildDeviceBanks = null;
            log("BitwigMCP: bass group child bank init skipped: " + t);
        }
    }

    /** Layer proxies for the Instrument Layer on Track 5 (Bass); created lazily at init when present. */
    private void initBassLayers() {
        try {
            Device bassDevice = (Device) trackDeviceBanks[BASS_LAYER_TRACK_INDEX].getItemAt(BASS_LAYER_DEVICE_INDEX);
            bassLayerBank = bassDevice.createLayerBank(LAYER_BANK_SIZE);
            bassLayerDeviceBanks = new DeviceBank[LAYER_BANK_SIZE];
            for (int li = 0; li < LAYER_BANK_SIZE; li++) {
                DeviceLayer layer = bassLayer(li);
                layer.exists().markInterested();
                layer.name().markInterested();
                layer.volume().value().markInterested();
                layer.volume().displayedValue().markInterested();
                layer.mute().markInterested();
                layer.solo().markInterested();
                DeviceBank db = layer.createDeviceBank(DEVICE_BANK_SIZE);
                bassLayerDeviceBanks[li] = db;
                for (int d = 0; d < db.getSizeOfBank(); d++) {
                    Device dev = (Device) db.getItemAt(d);
                    dev.exists().markInterested();
                    dev.hasDrumPads().markInterested();
                    dev.name().markInterested();
                    dev.presetName().markInterested();
                    dev.position().markInterested();
                    dev.isEnabled().markInterested();
                    dev.deviceType().markInterested();
                }
            }
            log("BitwigMCP: bass layer bank initialized");
        } catch (Throwable t) {
            bassLayerBank = null;
            bassLayerDeviceBanks = null;
            bassLayerInitError = t.getClass().getName() + ": " + t.getMessage();
            log("BitwigMCP: bass layer bank init skipped: " + t);
        }
    }

    @Override
    public void exit() {
        stopHttpServer();
        synchronized (queueLock) {
            Pending p;
            while ((p = pendingQueue.poll()) != null) {
                p.completeNoFinish(503, err("shutting_down", "extension exiting"));
            }
            if (current != null) {
                current.completeNoFinish(503, err("shutting_down", "extension exiting"));
                current = null;
            }
        }
        log("BitwigMCP: stopped");
    }

    // ------------------------------------------------------------------
    // Single-flight Control Surface thread dispatch
    // ------------------------------------------------------------------

    private final class Pending {
        final Consumer<Pending> handler;
        final CompletableFuture<String> future = new CompletableFuture<>();
        volatile int status = 200;
        /** Whether to repair stale ramona bridge listeners on the document thread first. */
        final boolean preflightRepair;

        Pending(Consumer<Pending> handler) {
            this(handler, true);
        }

        Pending(Consumer<Pending> handler, boolean preflightRepair) {
            this.handler = handler;
            this.preflightRepair = preflightRepair;
        }

        void complete(String body) {
            complete(200, body);
        }

        void complete(int status, String body) {
            this.status = status;
            future.complete(body);
            Pending next = null;
            synchronized (queueLock) {
                if (current == this) {
                    current = null;
                    if (!pendingQueue.isEmpty()) next = this;
                }
            }
            if (next != null) host.requestFlush();
        }

        void completeNoFinish(int status, String body) {
            this.status = status;
            future.complete(body);
        }

        void fail(Throwable t) {
            log("BitwigMCP: command error: " + t);
            complete(500, err("internal_error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage())));
        }
    }

    private record Resp(int status, String body) {}

    @Override
    public void flush() {
        while (true) {
            Pending toStart;
            synchronized (queueLock) {
                if (current != null) {
                    if (current.future.isDone()) {
                        current = null;
                    } else {
                        return;
                    }
                }
                current = pendingQueue.poll();
                if (current == null) return;
                toStart = current;
            }
            try {
                startPending(toStart);
            } catch (Throwable t) {
                toStart.fail(t);
            }
            synchronized (queueLock) {
                if (current == toStart && toStart.future.isDone()) {
                    current = null;
                } else if (current == toStart) {
                    return; // async continuation in progress; complete() will wake queue
                }
            }
        }
    }

    /**
     * Starts a pending command. Before any host mutation runs we repair stale ramona
     * connection listeners on the document model (see {@link StaleListenerGuard}) so a
     * leftover listener from a disconnected engine cannot crash Bitwig when our model
     * change fires it. The repair runs on the document thread; if it cannot be scheduled
     * or times out, the command continues unchanged.
     */
    private void startPending(Pending p) {
        if (!p.preflightRepair || !StaleListenerGuard.autoRepairEnabled()) {
            invokePendingHandler(p);
            return;
        }
        HostGate.Status gate;
        try {
            gate = HostGate.inspect(host);
        } catch (Throwable t) {
            gate = null;
        }
        if (gate == null || !gate.available) {
            invokePendingHandler(p);
            return;
        }
        final CompletableFuture<Void> repaired = new CompletableFuture<>();
        try {
            AudioEventReflection.runOnDocumentThread(() -> {
                try {
                    repairStaleListenersBestEffort();
                } catch (Throwable ignored) {
                    // best effort
                } finally {
                    repaired.complete(null);
                }
            });
        } catch (Throwable t) {
            invokePendingHandler(p);
            return;
        }
        long deadline = System.currentTimeMillis() + 2000L;
        poll(p, deadline, repaired::isDone, 5L,
                () -> invokePendingHandler(p),
                () -> {
                    log("BitwigMCP: stale-listener preflight timed out; continuing without repair");
                    invokePendingHandler(p);
                });
    }

    private void invokePendingHandler(Pending p) {
        try {
            p.handler.accept(p);
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    /** Must run on the document thread; logs only when a repair actually removed something. */
    private void repairStaleListenersBestEffort() {
        if (!StaleListenerGuard.autoRepairEnabled()) return;
        try {
            StaleListenerGuard.Report report = StaleListenerGuard.repair(host);
            if (report.repairedAnything()) {
                log("BitwigMCP: removed " + report.staleRemoved + " stale node listener(s) and "
                        + report.hubStaleRemoved + " stale hub listener(s)" + report.summary());
            }
        } catch (Throwable t) {
            // best effort; never block or fail an operation on repair errors
        }
    }

    private Resp callOnBitwig(Consumer<Pending> handler, long timeoutMs) {
        return callOnBitwig(handler, timeoutMs, true);
    }

    private Resp callOnBitwig(Consumer<Pending> handler, long timeoutMs, boolean preflightRepair) {
        Pending p = new Pending(handler, preflightRepair);
        synchronized (queueLock) {
            pendingQueue.add(p);
        }
        host.requestFlush();
        try {
            String body = p.future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return new Resp(p.status, body);
        } catch (TimeoutException e) {
            return new Resp(504, err("timeout", "timed out after " + timeoutMs + "ms waiting for Bitwig control-surface thread"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Resp(500, err("interrupted", "interrupted while waiting for Bitwig thread"));
        } catch (ExecutionException e) {
            return new Resp(500, err("internal_error", "Bitwig thread error: " + e.getCause()));
        }
    }

    private interface Cond {
        boolean test() throws Exception;
    }

    private interface Act {
        void run() throws Exception;
    }

    private void poll(Pending p, long deadlineMs, Cond cond, long intervalMs, Act onTrue, Act onTimeout) {
        try {
            if (cond.test()) {
                onTrue.run();
                return;
            }
        } catch (Throwable t) {
            p.fail(t);
            return;
        }
        if (System.currentTimeMillis() >= deadlineMs) {
            try {
                onTimeout.run();
            } catch (Throwable t) {
                p.fail(t);
            }
            return;
        }
        host.scheduleTask(() -> {
            try {
                poll(p, deadlineMs, cond, intervalMs, onTrue, onTimeout);
            } catch (Throwable t) {
                p.fail(t);
            }
        }, intervalMs);
    }

    private void later(Pending p, long delayMs, Act action) {
        host.scheduleTask(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                p.fail(t);
            }
        }, delayMs);
    }

    // ------------------------------------------------------------------
    // HTTP plumbing
    // ------------------------------------------------------------------

    private interface Handler {
        void handle(HttpExchange ex) throws Exception;
    }

    private void registerReflectionRoutes(HttpServer server, String version) {
        server.createContext("/v1/" + version + "/clip/tempo",
                ex -> dispatchVersioned(ex, version, this::handleClipTempo));
        server.createContext("/v1/" + version + "/clip/audio-events",
                ex -> dispatchVersioned(ex, version, this::handleAudioEvents));
        server.createContext("/v1/" + version + "/clip/container",
                ex -> dispatchVersioned(ex, version, this::handleClipContainer));
        server.createContext("/v1/" + version + "/arranger/clips",
                ex -> dispatchVersioned(ex, version, this::handleArrangerClips));
        server.createContext("/v1/" + version + "/arranger/clip/split",
                ex -> dispatchVersioned(ex, version, this::handleClipSplit));
        server.createContext("/v1/" + version + "/arranger/clip/comp/split",
                ex -> dispatchVersioned(ex, version, this::handleCompSplit));
        server.createContext("/v1/" + version + "/arranger/clip/take/split",
                ex -> dispatchVersioned(ex, version, this::handleCompSplit));
        server.createContext("/v1/" + version + "/arranger/clip/comp/take",
                ex -> dispatchVersioned(ex, version, this::handleCompTake));
        server.createContext("/v1/" + version + "/arranger/clip/take",
                ex -> dispatchVersioned(ex, version, this::handleCompTake));
        server.createContext("/v1/" + version + "/arranger/clip/comp/take/rename",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeRename));
        server.createContext("/v1/" + version + "/arranger/clip/take/rename",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeRename));
        server.createContext("/v1/" + version + "/arranger/clip/comp/take/tempo",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeTempo));
        server.createContext("/v1/" + version + "/arranger/clip/take/tempo",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeTempo));
        server.createContext("/v1/" + version + "/arranger/clip/comp/take/setter",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeSetter));
        server.createContext("/v1/" + version + "/arranger/clip/comp/take/gain",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeGain));
        server.createContext("/v1/" + version + "/arranger/clip/take/gain",
                ex -> dispatchVersioned(ex, version, this::handleCompTakeGain));
        server.createContext("/v1/" + version + "/arranger/clip/comp/regions",
                ex -> dispatchVersioned(ex, version, this::handleCompRegions));
        server.createContext("/v1/" + version + "/arranger/clip/comp/region",
                ex -> dispatchVersioned(ex, version, this::handleCompRegion));
        server.createContext("/v1/" + version + "/arranger/clip/comp/offset",
                ex -> dispatchVersioned(ex, version, this::handleCompRegion));
        server.createContext("/v1/" + version + "/arranger/clip/comp/slide",
                ex -> dispatchVersioned(ex, version, this::handleCompRegion));
        server.createContext("/v1/" + version + "/arranger/clip/comp/merge",
                ex -> dispatchVersioned(ex, version, this::handleCompMerge));
        server.createContext("/v1/" + version + "/host/listeners",
                ex -> dispatchVersioned(ex, version, this::handleHostListeners));
        server.createContext("/v1/" + version + "/arranger/clip/print",
                ex -> dispatchVersioned(ex, version, this::handleArrangerPrint));
        server.createContext("/v1/" + version + "/pad/grid",
                ex -> dispatchVersioned(ex, version, this::handlePadGrid));
        server.createContext("/v1/" + version + "/device/probe",
                ex -> dispatchVersioned(ex, version, this::handleDeviceProbe));
        server.createContext("/v1/" + version + "/device/watch",
                ex -> dispatchVersioned(ex, version, this::handleDeviceWatch));
        server.createContext("/v1/" + version + "/device/voicing",
                ex -> dispatchVersioned(ex, version, this::handleDeviceVoicing));
        server.createContext("/v1/" + version + "/device/modulation",
                ex -> dispatchVersioned(ex, version, this::handleDeviceModulation));
    }

    /**
     * Versioned reflection URLs must target the running host's version family;
     * otherwise fail closed instead of silently running another version's profile.
     */
    private void dispatchVersioned(HttpExchange ex, String requestedVersion, Handler handler) {
        String hostVersion = "";
        try {
            hostVersion = host.getHostVersion();
        } catch (Throwable ignored) {
            // best effort; cannot verify -> keep legacy behavior
        }
        if (!hostVersion.isEmpty() && !HostProfile.versionCompatible(requestedVersion, hostVersion)) {
            String body = "{\"ok\":false,\"error\":\"version_mismatch\""
                    + ",\"message\":" + Json.quote("endpoint /v1/" + requestedVersion
                            + "/... requires Bitwig " + requestedVersion + "; host reports " + hostVersion)
                    + ",\"requestedVersion\":" + Json.quote(requestedVersion)
                    + ",\"hostVersion\":" + Json.quote(hostVersion)
                    + "}";
            try {
                respond(ex, 409, body);
            } catch (IOException ignored) {
                // already closed
            }
            return;
        }
        dispatch(ex, handler);
    }

    private void dispatch(HttpExchange ex, Handler handler) {
        try {
            handler.handle(ex);
        } catch (Throwable t) {
            log("BitwigMCP: HTTP error: " + t);
            try {
                respond(ex, 500, err("internal_error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage())));
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private boolean requireMethod(HttpExchange ex, String... allowed) throws IOException {
        String actual = ex.getRequestMethod();
        for (String a : allowed) {
            if (a.equalsIgnoreCase(actual)) return true;
        }
        respond(ex, 405, err("method_not_allowed", "method " + actual + " not allowed"));
        return false;
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Connection", "close");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        } finally {
            ex.close();
        }
    }

    private void log(String s) {
        try {
            host.println(s);
        } catch (Throwable ignored) {
            // host gone
        }
    }

    private static String err(String code, String message) {
        return "{\"ok\":false,\"error\":" + Json.quote(code) + ",\"message\":" + Json.quote(message) + "}";
    }

    private static String fmt(double d) {
        return Double.isFinite(d) ? Double.toString(d) : "null";
    }

    private static boolean has(Map<String, Object> m, String key) {
        return m.containsKey(key);
    }

    private static String str(Map<String, Object> m, String key, String def) {
        return MiniJson.asString(m.get(key), def);
    }

    private static int integer(Map<String, Object> m, String key, int def) {
        return MiniJson.asInt(m.get(key), def);
    }

    private static double dbl(Map<String, Object> m, String key, double def) {
        return MiniJson.asDouble(m.get(key), def);
    }

    private static boolean bool(Map<String, Object> m, String key, boolean def) {
        return MiniJson.asBool(m.get(key), def);
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    // ------------------------------------------------------------------
    // Cursor / track helpers
    // ------------------------------------------------------------------

    private int resolveTrackIndexByName(String name) {
        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track t = (Track) trackBank.getItemAt(i);
            if (t.exists().get() && name.equalsIgnoreCase(t.name().get())) return i;
        }
        return -1;
    }

    private int resolveTrackIndex(Map<String, Object> req) {
        if (has(req, "trackIndex") || has(req, "track")) {
            int idx = has(req, "trackIndex") ? integer(req, "trackIndex", -1) : integer(req, "track", -1);
            if (idx >= 0 && idx < TRACK_BANK_SIZE) {
                Track t = (Track) trackBank.getItemAt(idx);
                if (t.exists().get()) return idx;
            }
            return -1;
        }
        String name = str(req, "trackName", "");
        if (!name.isEmpty()) return resolveTrackIndexByName(name);
        return -1;
    }

    private String safeTrackName(Track t) {
        try {
            String n = t.name().get();
            return n == null ? "" : n;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String safeTrackType(Track t) {
        try {
            String type = t.trackType().get();
            return type == null ? "" : type;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean acceptsNoteClipType(String trackType) {
        String type = trackType == null ? "" : trackType.trim().toLowerCase(Locale.ROOT);
        return "instrument".equals(type) || "hybrid".equals(type);
    }

    private static String noteClipTrackTypeMessage(String trackName, String trackType) {
        String displayType = trackType == null ? "" : trackType.trim();
        if (displayType.isEmpty()) displayType = "unknown";
        char first = Character.toLowerCase(displayType.charAt(0));
        String article = "aeiou".indexOf(first) >= 0 ? "an" : "a";
        return "Track \"" + (trackName == null ? "" : trackName) + "\" is " + article + " "
                + displayType + " track and cannot hold MIDI note clips; "
                + "use an Instrument or Hybrid track or create one first.";
    }

    private List<String> trackSignatures() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track t = (Track) trackBank.getItemAt(i);
            try {
                if (!t.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            out.add(safeTrackType(t) + "\u0000" + safeTrackName(t));
        }
        return out;
    }

    private List<String> trackTypeSignatures() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < trackBank.getSizeOfBank(); i++) {
            Track t = (Track) trackBank.getItemAt(i);
            try {
                if (!t.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            out.add(safeTrackType(t));
        }
        return out;
    }

    private static List<Integer> findInsertedTrackIndices(List<String> before, List<String> after) {
        List<Integer> hits = new ArrayList<>();
        if (after.size() != before.size() + 1) return hits;
        for (int i = 0; i < after.size(); i++) {
            boolean match = true;
            for (int j = 0; j < before.size(); j++) {
                int aj = j < i ? j : j + 1;
                if (!before.get(j).equals(after.get(aj))) {
                    match = false;
                    break;
                }
            }
            if (match) hits.add(i);
        }
        return hits;
    }

    private static boolean matchesTrackRemoval(List<String> before, List<String> after, int removedIndex) {
        if (after.size() != before.size() - 1) return false;
        if (removedIndex < 0 || removedIndex >= before.size()) return false;
        for (int i = 0; i < after.size(); i++) {
            int bi = i < removedIndex ? i : i + 1;
            if (!before.get(bi).equals(after.get(i))) return false;
        }
        return true;
    }

    private boolean trackHasDrumPads(int trackIdx) {
        if (trackIdx < 0 || trackIdx >= TRACK_BANK_SIZE) return false;
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null) return false;
        for (int d = 0; d < db.getSizeOfBank(); d++) {
            Device dev = (Device) db.getItemAt(d);
            try {
                if (dev.exists().get() && dev.hasDrumPads().get()) return true;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return false;
    }

    private int existingDeviceCount(int trackIdx) {
        if (trackIdx < 0 || trackIdx >= TRACK_BANK_SIZE) return 0;
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null) return 0;
        int count = 0;
        for (int d = 0; d < db.getSizeOfBank(); d++) {
            Device dev = (Device) db.getItemAt(d);
            try {
                if (dev.exists().get()) count++;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return count;
    }

    private String trackSummaryJson(int idx) {
        Track t = (Track) trackBank.getItemAt(idx);
        return "{\"index\":" + idx
                + ",\"name\":" + Json.quote(safeTrackName(t))
                + ",\"type\":" + Json.quote(safeTrackType(t))
                + ",\"hasDrumPads\":" + trackHasDrumPads(idx) + "}";
    }

    private String trackStateJson(int idx) {
        Track t = (Track) trackBank.getItemAt(idx);
        int parentGroup = -1;
        String parentGroupName = "";
        try {
            ClassLoader loader = host.getClass().getClassLoader();
            if (trackGroupReflectionAvailable(loader)) {
                Object target = AudioEventReflection.trackTarget(t);
                if (target != null) {
                    Object parent = TrackGroupReflection.parentOf(target, loader);
                    if (parent != null) {
                        for (int i = 0; i < TRACK_BANK_SIZE; i++) {
                            if (i == idx) continue;
                            Track p = (Track) trackBank.getItemAt(i);
                            if (!p.exists().get()) continue;
                            if (AudioEventReflection.trackTarget(p) == parent) {
                                parentGroup = i;
                                parentGroupName = safeTrackName(p);
                                break;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // group membership is best effort
        }
        return "{\"index\":" + idx
                + ",\"name\":" + Json.quote(safeTrackName(t))
                + ",\"type\":" + Json.quote(safeTrackType(t))
                + ",\"hasDrumPads\":" + trackHasDrumPads(idx)
                + ",\"mute\":" + t.mute().get()
                + ",\"solo\":" + t.solo().get()
                + ",\"armed\":" + t.arm().get()
                + ",\"volume\":" + fmt(t.volume().value().get())
                + ",\"volumeDisplayed\":" + Json.quote(t.volume().displayedValue().get())
                + ",\"pan\":" + fmt((t.pan().value().get() - 0.5) * 2.0)
                + ",\"panDisplayed\":" + Json.quote(t.pan().displayedValue().get())
                + ",\"parentGroupIndex\":" + (parentGroup >= 0 ? String.valueOf(parentGroup) : "null")
                + ",\"parentGroupName\":" + (parentGroup >= 0 ? Json.quote(parentGroupName) : "null")
                + "}";
    }

    private String trackSnapshotJson(int idx, String name, String type, boolean hasDrums) {
        return "{\"index\":" + idx
                + ",\"name\":" + Json.quote(name == null ? "" : name)
                + ",\"type\":" + Json.quote(type == null ? "" : type)
                + ",\"hasDrumPads\":" + hasDrums + "}";
    }

    private String deviceSummaryJson(int trackIdx, int deviceIdx) {
        Device dev = (Device) trackDeviceBanks[trackIdx].getItemAt(deviceIdx);
        String preset = "";
        try {
            preset = dev.presetName().get();
        } catch (Throwable ignored) {
            // best effort
        }
        return "{\"index\":" + deviceIdx
                + ",\"name\":" + Json.quote(safeDevName(dev))
                + ",\"preset\":" + Json.quote(preset)
                + ",\"hasDrumPads\":" + dev.hasDrumPads().get()
                + ",\"position\":" + dev.position().get() + "}";
    }

    private void selectAndFocus(Track target, ClipLauncherSlot slot, String trackName, Pending p, Act onFocused) {
        try {
            cursorTrack.selectChannel(target);
            long d1 = System.currentTimeMillis() + FOCUS_PHASE_MS;
            poll(p, d1,
                    () -> slot.hasContent().get() && trackName.equals(cursorTrack.name().get()),
                    30L,
                    () -> {
                        slot.select();
                        long d2 = System.currentTimeMillis() + FOCUS_PHASE_MS;
                        poll(p, d2,
                                () -> cursorClip.exists().get(),
                                30L,
                                onFocused,
                                () -> p.complete(504, err("timeout", "timed out waiting for cursor clip focus")));
                    },
                    () -> p.complete(504, err("timeout", "timed out waiting for track selection / clip creation")));
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private static final class ClipFocusState {
        boolean focusRequested = false;
        boolean launcherVisibilityRequested = false;
        boolean timelineVisibilityRequested = false;
        boolean clipLauncherVisible = false;
        boolean timelineVisible = false;
        boolean trackSelectedInEditor = false;
        boolean trackSelectedInMixer = false;
        boolean slotSelected = false;
        boolean slotShownInEditor = false;
        boolean slotIsSelected = false;
        boolean detailEditorVisible = false;
        List<String> warnings = new ArrayList<>();
    }

    private boolean readClipLauncherVisible() {
        try {
            return arranger.isClipLauncherVisible().get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean readTimelineVisible() {
        try {
            return arranger.isTimelineVisible().get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private PanelReflection.State ensureDetailEditorVisibleSync() {
        return applyPanelsSync(lastPanelState,
                java.util.Collections.singletonMap("detailEditor", Boolean.TRUE));
    }

    private boolean detailEditorPanelVisible() {
        PanelReflection.State state = lastPanelState;
        if (state == null) return false;
        PanelReflection.PanelInfo info = state.panels.get("detailEditor");
        return info != null && Boolean.TRUE.equals(info.visible);
    }

    private void refreshClipFocusState(ClipLauncherSlotBank slots, int slotIndex, ClipFocusState st) {
        if (st == null) return;
        st.clipLauncherVisible = readClipLauncherVisible();
        st.timelineVisible = readTimelineVisible();
        if (slots != null && slotIndex >= 0 && slotIndex < slots.getSizeOfBank()) {
            try {
                ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
                st.slotIsSelected = slot.isSelected().get();
            } catch (Throwable ignored) {
                // best effort
            }
        }
        st.detailEditorVisible = detailEditorPanelVisible();
    }

    /**
     * Align the Bitwig UI with a Clip Launcher clip: make the Clip Launcher pane visible,
     * select the target track in the editor/mixer, select the slot and show the clip in
     * the detail/note editor (so the piano roll / playhead is visible).
     */
    private ClipFocusState focusClipLauncherUi(Track target, ClipLauncherSlotBank slots,
                                               int slotIndex, boolean ensureLauncherVisible) {
        ClipFocusState st = new ClipFocusState();
        st.focusRequested = true;
        if (ensureLauncherVisible) {
            try {
                arranger.isClipLauncherVisible().set(true);
                st.launcherVisibilityRequested = true;
            } catch (Throwable t) {
                st.warnings.add("clip_launcher_visibility_failed");
            }
        }
        if (target != null) {
            try {
                target.selectInEditor();
                st.trackSelectedInEditor = true;
            } catch (Throwable t) {
                st.warnings.add("track_select_in_editor_failed");
            }
            try {
                target.selectInMixer();
                st.trackSelectedInMixer = true;
            } catch (Throwable t) {
                st.warnings.add("track_select_in_mixer_failed");
            }
        }
        if (slots != null && slotIndex >= 0 && slotIndex < slots.getSizeOfBank()) {
            try {
                slots.select(slotIndex);
                st.slotSelected = true;
            } catch (Throwable t) {
                st.warnings.add("slot_select_failed");
            }
            try {
                slots.showInEditor(slotIndex);
                st.slotShownInEditor = true;
            } catch (Throwable t) {
                st.warnings.add("slot_show_in_editor_failed");
            }
        }
        // The detail/note editor is a separate mutually-exclusive editor sub-panel;
        // ensure it is visible so the user actually sees the clip notes / playhead.
        try {
            lastPanelState = ensureDetailEditorVisibleSync();
        } catch (Throwable t) {
            st.warnings.add("detail_editor_visibility_failed");
        }
        refreshClipFocusState(slots, slotIndex, st);
        return st;
    }

    private static String clipFocusJson(ClipFocusState st) {
        if (st == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(",\"focusLauncher\":").append(st.focusRequested);
        sb.append(",\"clipLauncherVisibilityRequested\":").append(st.launcherVisibilityRequested);
        sb.append(",\"timelineVisibilityRequested\":").append(st.timelineVisibilityRequested);
        sb.append(",\"clipLauncherVisible\":").append(st.clipLauncherVisible);
        sb.append(",\"timelineVisible\":").append(st.timelineVisible);
        sb.append(",\"trackSelectedInEditor\":").append(st.trackSelectedInEditor);
        sb.append(",\"trackSelectedInMixer\":").append(st.trackSelectedInMixer);
        sb.append(",\"slotSelected\":").append(st.slotSelected);
        sb.append(",\"slotIsSelected\":").append(st.slotIsSelected);
        sb.append(",\"slotShownInEditor\":").append(st.slotShownInEditor);
        sb.append(",\"detailEditorVisible\":").append(st.detailEditorVisible);
        sb.append(",\"focusWarnings\":[");
        for (int i = 0; i < st.warnings.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(st.warnings.get(i)));
        }
        sb.append("]");
        return sb.toString();
    }

    private String viewVisibilityJson() {
        return ",\"clipLauncherVisible\":" + readClipLauncherVisible()
                + ",\"timelineVisible\":" + readTimelineVisible();
    }

    private interface ClipReady {
        void run(String trackName, ClipLauncherSlot slot, boolean clipExisted) throws Exception;
    }

    private void withClip(int trackIndex, int slotIndex, boolean create, int lengthBeats, Pending p, ClipReady ready) {
        try {
            if (trackIndex < 0 || trackIndex >= trackBank.getSizeOfBank()) {
                p.complete(404, err("track_not_found", "track index out of range"));
                return;
            }
            Track target = (Track) trackBank.getItemAt(trackIndex);
            if (!target.exists().get()) {
                p.complete(404, err("track_not_found", "track does not exist at index " + trackIndex));
                return;
            }
            if (create && !acceptsNoteClipType(safeTrackType(target))) {
                p.complete(400, err("incompatible_track_type",
                        noteClipTrackTypeMessage(safeTrackName(target), safeTrackType(target))));
                return;
            }
            ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
            if (slotIndex < 0 || slotIndex >= slots.getSizeOfBank()) {
                p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                return;
            }
            ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
            String trackName = target.name().get();
            boolean existed = slot.hasContent().get();
            if (!existed) {
                if (!create) {
                    ready.run(trackName, slot, false);
                    return;
                }
                slot.createEmptyClip(lengthBeats);
            }
            selectAndFocus(target, slot, trackName, p, () -> ready.run(trackName, slot, existed));
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void withDrumDevice(int trackIndex, Pending p, Act onReady) {
        withDrumDeviceAt(trackIndex, -1, p, onReady);
    }

    /**
     * Select a specific Drum Machine device on a track (preferredDeviceIndex >= 0) or the
     * first device with drum pads when preferredDeviceIndex < 0.
     */
    private void withDrumDeviceAt(int trackIndex, int preferredDeviceIndex, Pending p, Act onReady) {
        try {
            Track target = (Track) trackBank.getItemAt(trackIndex);
            String trackName = target.name().get();
            kitTrack.selectChannel(target);
            long d1 = System.currentTimeMillis() + FOCUS_PHASE_MS;
            poll(p, d1,
                    () -> trackName.equals(kitTrack.name().get()),
                    30L,
                    () -> later(p, 200L, () -> {
                        Device found = null;
                        int devCount = kitDeviceBank.getSizeOfBank();
                        if (preferredDeviceIndex >= 0 && preferredDeviceIndex < devCount) {
                            Device preferred = (Device) kitDeviceBank.getItemAt(preferredDeviceIndex);
                            if (preferred.exists().get() && preferred.hasDrumPads().get()) {
                                found = preferred;
                            }
                        }
                        if (found == null) {
                            for (int i = 0; i < devCount; i++) {
                                Device d = (Device) kitDeviceBank.getItemAt(i);
                                if (d.exists().get() && d.hasDrumPads().get()) {
                                    found = d;
                                    break;
                                }
                            }
                        }
                        if (found == null) {
                            p.complete(404, err("no_drum_device", "no device with drum pads on track '" + trackName + "'"));
                            return;
                        }
                        kitDevice.selectDevice(found);
                        long d2 = System.currentTimeMillis() + FOCUS_PHASE_MS;
                        poll(p, d2,
                                () -> kitDevice.exists().get() && kitDevice.hasDrumPads().get(),
                                30L,
                                () -> {
                                    // Pin the absolute 128-pad bank to scroll 0 so its item index
                                    // equals the absolute MIDI key. scrollToChannel() throws on
                                    // API >= 6 hosts, so use the settable scrollPosition(). Never
                                    // move the visible 16-pad bank here: its scroll position is
                                    // the pad page the user is looking at.
                                    try {
                                        kitPadAllBank.scrollPosition().set(0);
                                    } catch (Throwable ignored) {
                                        // best effort
                                    }
                                    long pinDeadline = System.currentTimeMillis() + PAD_SCROLL_SETTLE_MS;
                                    poll(p, pinDeadline, () -> padAllBankScroll() == 0, 30L,
                                            () -> later(p, 60L, onReady),
                                            () -> later(p, 60L, onReady));
                                },
                                () -> p.complete(504, err("timeout", "timed out focusing drum device")));
                    }),
                    () -> p.complete(504, err("timeout", "timed out selecting track for kit")));
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private String safeSlotName(ClipLauncherSlot slot) {
        try {
            return slot.name().get();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String clipMetaJson(ClipLauncherSlot slot) {
        return "{\"name\":" + Json.quote(safeSlotName(slot))
                + ",\"loopStart\":" + fmt(cursorClip.getLoopStart().get())
                + ",\"loopLength\":" + fmt(cursorClip.getLoopLength().get())
                + ",\"playStart\":" + fmt(cursorClip.getPlayStart().get())
                + ",\"playStop\":" + fmt(cursorClip.getPlayStop().get())
                + ",\"loopEnabled\":" + cursorClip.isLoopEnabled().get() + "}";
    }

    private String transportStateJson() {
        double bpm = 0.0;
        String bpmDisp = "";
        double positionBeats = 0.0;
        boolean arrangerRecord = false;
        try {
            bpm = transport.tempo().getRaw();
        } catch (Throwable ignored) {
            // fallback below
        }
        try {
            bpmDisp = transport.tempo().displayedValue().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            positionBeats = transport.playPosition().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            arrangerRecord = transport.isArrangerRecordEnabled().get();
        } catch (Throwable ignored) {
            // best effort
        }
        boolean loopEnabled = false;
        double loopStart = 0.0;
        double loopDuration = 0.0;
        try {
            loopEnabled = transport.isArrangerLoopEnabled().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            loopStart = transport.arrangerLoopStart().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            loopDuration = transport.arrangerLoopDuration().get();
        } catch (Throwable ignored) {
            // best effort
        }
        return "{\"playing\":" + transport.isPlaying().get()
                + ",\"positionBeats\":" + fmt(positionBeats)
                + ",\"arrangerRecordEnabled\":" + arrangerRecord
                + ",\"tempo\":" + fmt(bpm)
                + ",\"tempoDisplayed\":" + Json.quote(bpmDisp)
                + ",\"timeSignature\":" + Json.quote(transport.timeSignature().get())
                + ",\"arrangerLoopEnabled\":" + loopEnabled
                + ",\"arrangerLoopStart\":" + fmt(loopStart)
                + ",\"arrangerLoopDuration\":" + fmt(loopDuration)
                + ",\"arrangerLoopEnd\":" + fmt(loopStart + loopDuration) + "}";
    }

    private String currentRemotePageName() {
        try {
            int sel = kitRemoteControls.selectedPageIndex().get();
            String[] names = kitRemoteControls.pageNames().get();
            if (names != null && sel >= 0 && sel < names.length) return names[sel];
        } catch (Throwable ignored) {
            // best effort
        }
        return "";
    }

    private String currentDevRemotePageName() {
        try {
            int sel = devRemoteControls.selectedPageIndex().get();
            String[] names = devRemoteControls.pageNames().get();
            if (names != null && sel >= 0 && sel < names.length) return names[sel];
        } catch (Throwable ignored) {
            // best effort
        }
        return "";
    }

    private String padPlayingJson(Channel pad) {
        try {
            Object[] playing = pad.playingNotes().get();
            if (playing == null || playing.length == 0) return "[]";
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object o : playing) {
                if (!(o instanceof PlayingNote)) continue;
                PlayingNote pn = (PlayingNote) o;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"pitch\":").append(pn.pitch())
                        .append(",\"velocity\":").append(pn.velocity()).append('}');
            }
            sb.append(']');
            return sb.toString();
        } catch (Throwable ignored) {
            return "null";
        }
    }

    private String padJson(Channel pad, int key) {
        return "{\"key\":" + key
                + ",\"name\":" + Json.quote(pad.name().get())
                + ",\"mute\":" + pad.mute().get()
                + ",\"solo\":" + pad.solo().get()
                + ",\"volume\":" + fmt(pad.volume().value().get())
                + ",\"volumeDisplayed\":" + Json.quote(pad.volume().displayedValue().get())
                + ",\"pan\":" + fmt(pad.pan().value().get())
                + ",\"panDisplayed\":" + Json.quote(pad.pan().displayedValue().get())
                + ",\"playing\":" + padPlayingJson(pad)
                + "}";
    }

    private String remoteParamJson(int idx) {
        RemoteControl rc = kitRemoteControls.getParameter(idx);
        return "{\"index\":" + idx
                + ",\"name\":" + Json.quote(rc.name().get())
                + ",\"value\":" + fmt(rc.value().get())
                + ",\"displayed\":" + Json.quote(rc.displayedValue().get())
                + "}";
    }

    // ------------------------------------------------------------------
    // GET /v1/health
    // ------------------------------------------------------------------

    private void handleHealth(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true");
            sb.append(",\"bridgeVersion\":").append(Json.quote(BRIDGE_VERSION));
            sb.append(",\"hostVersion\":").append(Json.quote("bitwig-" + host.getHostVersion()));
            sb.append(",\"hostProduct\":").append(Json.quote(host.getHostProduct()));
            sb.append(",\"hostVendor\":").append(Json.quote(host.getHostVendor()));
            sb.append(",\"apiVersion\":").append(host.getHostApiVersion());
            sb.append(",\"requiredApiVersion\":").append(getExtensionDefinition().getRequiredAPIVersion());
            sb.append(",\"importerExtension\":").append(Json.quote(BwmcpImporterDefinition.EXTENSION));
            sb.append(",\"thread\":").append(Json.quote(Thread.currentThread().getName()));
            sb.append(",\"port\":").append(PORT);
            sb.append(",\"transport\":").append(transportStateJson());
            sb.append(",\"reflection\":").append(AudioEventReflection.reflectionSummaryJson(host));
            sb.append('}');
            p.complete(sb.toString());
        }, 4000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET /v1/capabilities
    // ------------------------------------------------------------------

    private void handleCapabilities(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            String body = "{\"ok\":true"
                    + ",\"bridgeVersion\":" + Json.quote(BRIDGE_VERSION)
                    + ",\"host\":{\"product\":" + Json.quote(host.getHostProduct())
                    + ",\"version\":" + Json.quote("bitwig-" + host.getHostVersion())
                    + ",\"apiVersion\":" + host.getHostApiVersion() + "}"
                    + ",\"reflection\":" + AudioEventReflection.capabilitiesJson(host)
                    + "}";
            p.complete(body);
        }, 5000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET /v1/project
    // ------------------------------------------------------------------

    private void handleProject(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            String name = "";
            try {
                name = application.projectName().get();
            } catch (Throwable ignored) {
                // best effort
            }
            boolean modified = false;
            try {
                modified = project.isModified().get();
            } catch (Throwable ignored) {
                // best effort
            }
            String body = "{\"ok\":true"
                    + ",\"bridgeVersion\":" + Json.quote(BRIDGE_VERSION)
                    + ",\"name\":" + Json.quote(name == null ? "" : name)
                    + ",\"modified\":" + modified
                    + "}";
            p.complete(body);
        }, 4000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET /v1/session
    // ------------------------------------------------------------------

    private boolean trackGroupReflectionAvailable(ClassLoader loader) {
        try {
            return TrackGroupReflection.isAvailable(loader);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int parentGroupIndex(Object trackTarget, Map<Object, Integer> targetToIndex) {
        try {
            if (trackTarget == null) return -1;
            ClassLoader loader = host.getClass().getClassLoader();
            Object parent = TrackGroupReflection.parentOf(trackTarget, loader);
            Integer idx = parent == null ? null : targetToIndex.get(parent);
            return idx == null ? -1 : idx;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void handleSession(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true");
            sb.append(",\"bridgeVersion\":").append(Json.quote(BRIDGE_VERSION));
            sb.append(",\"transport\":").append(transportStateJson());
            sb.append(",\"tracks\":[");
            boolean firstTrack = true;
            List<String> occupied = new ArrayList<>();
            ClassLoader loader = host.getClass().getClassLoader();
            boolean groupInfo = trackGroupReflectionAvailable(loader);
            IdentityHashMap<Object, Integer> targetToIndex = new IdentityHashMap<>();
            if (groupInfo) {
                for (int t = 0; t < TRACK_BANK_SIZE; t++) {
                    Track track = (Track) trackBank.getItemAt(t);
                    try {
                        if (!track.exists().get()) continue;
                    } catch (Throwable ignored) {
                        continue;
                    }
                    Object target = AudioEventReflection.trackTarget(track);
                    if (target != null) {
                        targetToIndex.put(target, t);
                    }
                }
            }
            for (int t = 0; t < TRACK_BANK_SIZE; t++) {
                Track track = (Track) trackBank.getItemAt(t);
                if (!track.exists().get()) continue;
                String trackName = track.name().get();
                boolean hasDrums = false;
                DeviceBank db = trackDeviceBanks[t];
                if (db != null) {
                    for (int d = 0; d < db.getSizeOfBank(); d++) {
                        Device dev = (Device) db.getItemAt(d);
                        if (dev.exists().get() && dev.hasDrumPads().get()) {
                            hasDrums = true;
                            break;
                        }
                    }
                }
                if (!firstTrack) sb.append(',');
                firstTrack = false;
                int parentGroup = -1;
                String parentGroupName = "";
                if (groupInfo) {
                    Object target = AudioEventReflection.trackTarget(track);
                    parentGroup = parentGroupIndex(target, targetToIndex);
                    if (parentGroup == t) parentGroup = -1;
                    if (parentGroup >= 0) {
                        parentGroupName = safeTrackName((Track) trackBank.getItemAt(parentGroup));
                    }
                }
                sb.append("{\"index\":").append(t)
                        .append(",\"name\":").append(Json.quote(trackName))
                        .append(",\"type\":").append(Json.quote(track.trackType().get()))
                        .append(",\"hasDrumPads\":").append(hasDrums)
                        .append(",\"mute\":").append(track.mute().get())
                        .append(",\"solo\":").append(track.solo().get())
                        .append(",\"armed\":").append(track.arm().get())
                        .append(",\"volume\":").append(fmt(track.volume().value().get()))
                        .append(",\"volumeDisplayed\":").append(Json.quote(track.volume().displayedValue().get()))
                        .append(",\"pan\":").append(fmt((track.pan().value().get() - 0.5) * 2.0))
                        .append(",\"panDisplayed\":").append(Json.quote(track.pan().displayedValue().get()))
                        .append(",\"parentGroupIndex\":").append(parentGroup >= 0 ? String.valueOf(parentGroup) : "null")
                        .append(",\"parentGroupName\":").append(parentGroup >= 0 ? Json.quote(parentGroupName) : "null")
                        .append('}');

                ClipLauncherSlotBank slots = track.clipLauncherSlotBank();
                for (int s = 0; s < slots.getSizeOfBank(); s++) {
                    ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(s);
                    if (!slot.hasContent().get()) continue;
                    occupied.add("{\"trackIndex\":" + t
                            + ",\"trackName\":" + Json.quote(trackName)
                            + ",\"slot\":" + s
                            + ",\"name\":" + Json.quote(safeSlotName(slot))
                            + ",\"playing\":" + slot.isPlaying().get()
                            + ",\"queued\":" + slot.isPlaybackQueued().get()
                            + "}");
                }
            }
            sb.append(']');
            sb.append(",\"scenes\":[");
            int sceneCount = sceneBank.getSizeOfBank();
            boolean firstScene = true;
            for (int si = 0; si < sceneCount; si++) {
                Scene scene = sceneBank.getScene(si);
                String sname = "";
                try {
                    sname = scene.name().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                if (!firstScene) sb.append(',');
                firstScene = false;
                sb.append("{\"index\":").append(si).append(",\"name\":").append(Json.quote(sname)).append('}');
            }
            sb.append(']');
            sb.append(",\"occupiedSlots\":[").append(String.join(",", occupied)).append(']');
            sb.append('}');
            p.complete(sb.toString());
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/track/create
    // ------------------------------------------------------------------

    private void handleTrackCreate(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String trackType = str(req, "type", str(req, "trackType", "instrument")).trim().toLowerCase();
        if (!trackType.equals("instrument") && !trackType.equals("audio") && !trackType.equals("effect")) {
            respond(ex, 400, err("bad_request", "type must be instrument, audio, or effect"));
            return;
        }
        final int position = has(req, "position") ? integer(req, "position", -1) : -1;
        final String requestedName = str(req, "name", "").trim();

        Resp r = callOnBitwig(p -> {
            try {
                final List<String> before = trackSignatures();
                final List<String> beforeTypes = trackTypeSignatures();
                final int beforeCount = before.size();
                if (trackType.equals("instrument")) {
                    application.createInstrumentTrack(position);
                } else if (trackType.equals("audio")) {
                    application.createAudioTrack(position);
                } else {
                    application.createEffectTrack(position);
                }
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline,
                        () -> trackSignatures().size() == beforeCount + 1,
                        40L,
                        () -> {
                            try {
                                List<String> after = trackSignatures();
                                List<Integer> hits = findInsertedTrackIndices(before, after);
                                if (hits.isEmpty()) {
                                    hits = findInsertedTrackIndices(beforeTypes, trackTypeSignatures());
                                }
                                if (hits.isEmpty()) {
                                    p.complete(500, err("track_create_failed", "track list changed but inserted track index could not be determined"));
                                    return;
                                }
                                int newIdx;
                                if (position >= 0 && hits.contains(position)) newIdx = position;
                                else if (hits.size() == 1) newIdx = hits.get(0);
                                else if (position < 0) newIdx = hits.get(hits.size() - 1);
                                else newIdx = hits.get(0);
                                final int createdIdx = newIdx;
                                if (!requestedName.isEmpty()) {
                                    Track created = (Track) trackBank.getItemAt(createdIdx);
                                    created.name().set(requestedName);
                                    long nameDeadline = System.currentTimeMillis() + 1800L;
                                    poll(p, nameDeadline,
                                            () -> requestedName.equals(safeTrackName((Track) trackBank.getItemAt(createdIdx))),
                                            30L,
                                            () -> completeTrackCreated(p, createdIdx, beforeCount, after.size(), requestedName),
                                            () -> completeTrackCreated(p, createdIdx, beforeCount, after.size(), requestedName));
                                } else {
                                    completeTrackCreated(p, createdIdx, beforeCount, after.size(), requestedName);
                                }
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for created track to appear")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void completeTrackCreated(Pending p, int createdIdx, int beforeCount, int afterCount, String requestedName) {
        try {
            Track created = (Track) trackBank.getItemAt(createdIdx);
            String actualName = safeTrackName(created);
            boolean nameApplied = requestedName == null || requestedName.isEmpty() || requestedName.equals(actualName);
            p.complete("{\"ok\":true"
                    + ",\"trackIndex\":" + createdIdx
                    + ",\"trackName\":" + Json.quote(actualName)
                    + ",\"trackType\":" + Json.quote(safeTrackType(created))
                    + ",\"hasDrumPads\":" + trackHasDrumPads(createdIdx)
                    + ",\"trackCountBefore\":" + beforeCount
                    + ",\"trackCountAfter\":" + afterCount
                    + ",\"nameApplied\":" + nameApplied
                    + ",\"track\":" + trackSummaryJson(createdIdx)
                    + ",\"undoLabel\":\"Create Track\"}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/duplicate
    // ------------------------------------------------------------------

    private void handleTrackDuplicate(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String requestedName = str(req, "name", "").trim();
        Resp r = callOnBitwig(p -> {
            try {
                final int sourceIdx = resolveTrackIndex(req);
                if (sourceIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track source = (Track) trackBank.getItemAt(sourceIdx);
                final String sourceName = safeTrackName(source);
                final String sourceType = safeTrackType(source);
                if ("Master".equalsIgnoreCase(sourceType)) {
                    p.complete(409, err("master_track_immutable", "the Master track cannot be duplicated"));
                    return;
                }
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(sourceName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + sourceName + "'"));
                        return;
                    }
                }
                final List<String> before = trackSignatures();
                final List<String> beforeTypes = trackTypeSignatures();
                final int beforeCount = before.size();
                final boolean sourceDrums = trackHasDrumPads(sourceIdx);
                source.duplicate();
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline,
                        () -> trackSignatures().size() == beforeCount + 1,
                        40L,
                        () -> {
                            try {
                                List<String> after = trackSignatures();
                                List<Integer> hits = findInsertedTrackIndices(before, after);
                                if (hits.isEmpty()) {
                                    hits = findInsertedTrackIndices(beforeTypes, trackTypeSignatures());
                                }
                                int newIdx = sourceIdx + 1;
                                if (hits.contains(sourceIdx + 1)) newIdx = sourceIdx + 1;
                                else if (!hits.isEmpty()) newIdx = hits.get(0);
                                if (newIdx < 0 || newIdx >= after.size()) {
                                    p.complete(500, err("track_duplicate_failed", "track list changed but duplicate index could not be determined"));
                                    return;
                                }
                                final int duplicateIdx = newIdx;
                                if (!requestedName.isEmpty()) {
                                    Track duplicate = (Track) trackBank.getItemAt(duplicateIdx);
                                    duplicate.name().set(requestedName);
                                    long nameDeadline = System.currentTimeMillis() + 1800L;
                                    poll(p, nameDeadline,
                                            () -> requestedName.equals(safeTrackName((Track) trackBank.getItemAt(duplicateIdx))),
                                            30L,
                                            () -> completeTrackDuplicated(p, sourceIdx, sourceName, sourceType, sourceDrums, duplicateIdx, beforeCount, after.size(), requestedName),
                                            () -> completeTrackDuplicated(p, sourceIdx, sourceName, sourceType, sourceDrums, duplicateIdx, beforeCount, after.size(), requestedName));
                                } else {
                                    completeTrackDuplicated(p, sourceIdx, sourceName, sourceType, sourceDrums, duplicateIdx, beforeCount, after.size(), requestedName);
                                }
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for duplicated track to appear")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void completeTrackDuplicated(Pending p, int sourceIdx, String sourceName, String sourceType,
                                         boolean sourceDrums, int duplicateIdx, int beforeCount, int afterCount,
                                         String requestedName) {
        try {
            Track duplicate = (Track) trackBank.getItemAt(duplicateIdx);
            String actualName = safeTrackName(duplicate);
            boolean nameApplied = requestedName == null || requestedName.isEmpty() || requestedName.equals(actualName);
            p.complete("{\"ok\":true"
                    + ",\"sourceTrackIndex\":" + sourceIdx
                    + ",\"sourceTrackName\":" + Json.quote(sourceName)
                    + ",\"newTrackIndex\":" + duplicateIdx
                    + ",\"newTrackName\":" + Json.quote(actualName)
                    + ",\"newTrackType\":" + Json.quote(safeTrackType(duplicate))
                    + ",\"newTrackHasDrumPads\":" + trackHasDrumPads(duplicateIdx)
                    + ",\"nameApplied\":" + nameApplied
                    + ",\"trackCountBefore\":" + beforeCount
                    + ",\"trackCountAfter\":" + afterCount
                    + ",\"source\":" + trackSnapshotJson(sourceIdx, sourceName, sourceType, sourceDrums)
                    + ",\"track\":" + trackSummaryJson(duplicateIdx)
                    + ",\"undoLabel\":\"Duplicate Channel From Controller\"}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/delete
    // ------------------------------------------------------------------

    private void handleTrackDelete(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean allowGroup = bool(req, "allowGroup", false);
        Resp r = callOnBitwig(p -> {
            try {
                final int targetIdx = resolveTrackIndex(req);
                if (targetIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(targetIdx);
                final String targetName = safeTrackName(target);
                final String targetType = safeTrackType(target);
                final boolean targetDrums = trackHasDrumPads(targetIdx);
                if ("Master".equalsIgnoreCase(targetType)) {
                    p.complete(409, err("master_track_immutable", "the Master track cannot be removed"));
                    return;
                }
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(targetName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + targetName + "'"));
                        return;
                    }
                }
                boolean isGroup = false;
                try {
                    isGroup = target.isGroup().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                if (isGroup && !allowGroup) {
                    p.complete(409, err("group_track_requires_allowGroup", "refusing to remove group track '" + targetName + "'; pass allowGroup=true to confirm"));
                    return;
                }
                final List<String> before = trackSignatures();
                final int beforeCount = before.size();
                target.deleteObject();
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline,
                        () -> trackSignatures().size() == beforeCount - 1,
                        40L,
                        () -> {
                            try {
                                int afterCount = trackSignatures().size();
                                p.complete("{\"ok\":true"
                                        + ",\"deletedTrackIndex\":" + targetIdx
                                        + ",\"deletedTrackName\":" + Json.quote(targetName)
                                        + ",\"deletedTrackType\":" + Json.quote(targetType)
                                        + ",\"deleted\":" + trackSnapshotJson(targetIdx, targetName, targetType, targetDrums)
                                        + ",\"trackCountBefore\":" + beforeCount
                                        + ",\"trackCountAfter\":" + afterCount
                                        + ",\"undoLabel\":\"Delete Channel From Controller\"}");
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for track removal")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/track/state
    // ------------------------------------------------------------------

    private void completeTrackState(Pending p, int trackIdx, boolean hasMute, boolean muteVal,
                                    boolean hasSolo, boolean soloVal, boolean hasArmed, boolean armedVal,
                                    boolean hasVolume, double volumeVal,
                                    boolean hasPan, double panVal, double panNorm) {
        try {
            Track t = (Track) trackBank.getItemAt(trackIdx);
            boolean muteNow = t.mute().get();
            boolean soloNow = t.solo().get();
            boolean armedNow = t.arm().get();
            boolean volumeNow = hasVolume && Math.abs(t.volume().value().get() - volumeVal) <= 0.002;
            boolean panNow = hasPan && Math.abs(t.pan().value().get() - panNorm) <= 0.002;
            boolean verified = (!hasMute || muteNow == muteVal)
                    && (!hasSolo || soloNow == soloVal)
                    && (!hasArmed || armedNow == armedVal)
                    && (!hasVolume || volumeNow)
                    && (!hasPan || panNow);
            p.complete("{\"ok\":true"
                    + ",\"trackIndex\":" + trackIdx
                    + ",\"trackName\":" + Json.quote(safeTrackName(t))
                    + ",\"requested\":{\"mute\":" + (hasMute ? String.valueOf(muteVal) : "null")
                    + ",\"solo\":" + (hasSolo ? String.valueOf(soloVal) : "null")
                    + ",\"armed\":" + (hasArmed ? String.valueOf(armedVal) : "null")
                    + ",\"volume\":" + (hasVolume ? fmt(volumeVal) : "null")
                    + ",\"pan\":" + (hasPan ? fmt(panVal) : "null") + "}"
                    + ",\"track\":" + trackStateJson(trackIdx)
                    + ",\"verified\":" + verified
                    + ",\"warnings\":" + (verified ? "[]" : "[\"track_state_not_settled\"]")
                    + ",\"undoLabel\":\"Set Track State\"}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void handleTrackState(HttpExchange ex) throws Exception {
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            Map<String, Object> req = Params.requestMap(ex);
            Resp r = callOnBitwig(p -> {
                try {
                    final int trackIdx = resolveTrackIndex(req);
                    if (trackIdx < 0) {
                        p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                        return;
                    }
                    Track target = (Track) trackBank.getItemAt(trackIdx);
                    p.complete("{\"ok\":true"
                            + ",\"trackIndex\":" + trackIdx
                            + ",\"trackName\":" + Json.quote(safeTrackName(target))
                            + ",\"track\":" + trackStateJson(trackIdx)
                            + "}");
                } catch (Throwable t) {
                    p.fail(t);
                }
            }, 5000L);
            respond(ex, r.status, r.body);
            return;
        }
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasMute = has(req, "mute");
        final boolean muteVal = bool(req, "mute", false);
        final boolean hasSolo = has(req, "solo");
        final boolean soloVal = bool(req, "solo", false);
        final boolean hasArmed = has(req, "armed") || has(req, "arm");
        final boolean armedVal = has(req, "armed") ? bool(req, "armed", false) : bool(req, "arm", false);
        final boolean hasVolume = has(req, "volume");
        final double volumeVal = hasVolume ? dbl(req, "volume", Double.NaN) : 0.0;
        if (hasVolume && (!Double.isFinite(volumeVal) || volumeVal < 0.0 || volumeVal > 1.0)) {
            respond(ex, 400, err("bad_request", "volume must be a normalized number 0..1"));
            return;
        }
        final boolean hasPan = has(req, "pan");
        final double panVal = hasPan ? dbl(req, "pan", Double.NaN) : 0.0;
        if (hasPan && (!Double.isFinite(panVal) || panVal < -1.0 || panVal > 1.0)) {
            respond(ex, 400, err("bad_request", "pan must be a number -1..1 (0 = center, +1 = right, -1 = left)"));
            return;
        }
        final double panNorm = (panVal + 1.0) / 2.0;
        if (!hasMute && !hasSolo && !hasArmed && !hasVolume && !hasPan) {
            respond(ex, 400, err("bad_request", "provide at least one of mute, solo, armed, volume, or pan"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                final String targetName = safeTrackName(target);
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(targetName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + targetName + "'"));
                        return;
                    }
                }
                if (hasMute) target.mute().set(muteVal);
                if (hasSolo) target.solo().set(soloVal);
                if (hasArmed) target.arm().set(armedVal);
                if (hasVolume) target.volume().value().setImmediately(volumeVal);
                if (hasPan) target.pan().value().setImmediately(panNorm);
                long deadline = System.currentTimeMillis() + 1500L;
                poll(p, deadline,
                        () -> (!hasMute || target.mute().get() == muteVal)
                                && (!hasSolo || target.solo().get() == soloVal)
                                && (!hasArmed || target.arm().get() == armedVal)
                                && (!hasVolume || Math.abs(target.volume().value().get() - volumeVal) <= 0.002)
                                && (!hasPan || Math.abs(target.pan().value().get() - panNorm) <= 0.002),
                        40L,
                        () -> completeTrackState(p, trackIdx, hasMute, muteVal, hasSolo, soloVal, hasArmed, armedVal, hasVolume, volumeVal, hasPan, panVal, panNorm),
                        () -> completeTrackState(p, trackIdx, hasMute, muteVal, hasSolo, soloVal, hasArmed, armedVal, hasVolume, volumeVal, hasPan, panVal, panNorm));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    private void handleTrackRename(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String newName = str(req, "name", "").trim();
        if (newName.isEmpty()) {
            respond(ex, 400, err("bad_request", "name is required and must be non-empty"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                final String beforeName = safeTrackName(target);
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(beforeName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected
                                + "' does not match track name '" + beforeName + "'"));
                        return;
                    }
                }
                if ("Master".equalsIgnoreCase(safeTrackType(target))) {
                    p.complete(400, err("bad_request", "Master track cannot be renamed"));
                    return;
                }
                if (!newName.equals(beforeName)) {
                    target.name().set(newName);
                }
                long deadline = System.currentTimeMillis() + 1500L;
                poll(p, deadline,
                        () -> newName.equals(safeTrackName(target)),
                        40L,
                        () -> completeTrackRename(p, trackIdx, beforeName, newName, true),
                        () -> completeTrackRename(p, trackIdx, beforeName, newName, false));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    private void completeTrackRename(Pending p, int trackIdx, String beforeName,
                                     String requestedName, boolean verified) {
        try {
            Track t = (Track) trackBank.getItemAt(trackIdx);
            String afterName = safeTrackName(t);
            if (!requestedName.equals(afterName)) verified = false;
            p.complete("{\"ok\":true"
                    + ",\"trackIndex\":" + trackIdx
                    + ",\"trackName\":" + Json.quote(afterName)
                    + ",\"beforeName\":" + Json.quote(beforeName)
                    + ",\"requestedName\":" + Json.quote(requestedName)
                    + ",\"track\":" + trackStateJson(trackIdx)
                    + ",\"verified\":" + verified
                    + ",\"warnings\":" + (verified ? "[]" : "[\"track_rename_not_settled\"]")
                    + ",\"undoLabel\":\"Rename Track\"}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/group  (group selected tracks into a new group track)
    // ------------------------------------------------------------------

    private List<Object> trackTargetsByIdentity() {
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < TRACK_BANK_SIZE; i++) {
            Track t = (Track) trackBank.getItemAt(i);
            try {
                if (!t.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            out.add(AudioEventReflection.trackTarget(t));
        }
        return out;
    }

    private static boolean hasIdentity(List<Object> list, Object value) {
        for (Object o : list) {
            if (o == value) return true;
        }
        return false;
    }

    private static int indexByIdentity(List<Object> list, Object value) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == value) return i;
        }
        return -1;
    }

    private int findNewGroupIndex(List<Object> beforeTargets) {
        for (int i = 0; i < TRACK_BANK_SIZE; i++) {
            Track t = (Track) trackBank.getItemAt(i);
            try {
                if (!t.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            if (!"Group".equalsIgnoreCase(safeTrackType(t))) continue;
            Object target = AudioEventReflection.trackTarget(t);
            if (target != null && !hasIdentity(beforeTargets, target)) return i;
        }
        return -1;
    }

    private List<Integer> resolveTrackSelection(Map<String, Object> req, Pending p) {
        List<Integer> out = new ArrayList<>();
        boolean hasIndexes = has(req, "trackIndexes");
        boolean hasNames = has(req, "trackNames");
        if (hasIndexes && hasNames) {
            p.complete(400, err("bad_request", "pass either trackIndexes or trackNames, not both"));
            return null;
        }
        if (hasIndexes) {
            Object raw = req.get("trackIndexes");
            if (!(raw instanceof List<?>)) {
                p.complete(400, err("bad_request", "trackIndexes must be an array of track indices"));
                return null;
            }
            for (Object o : (List<?>) raw) {
                int idx = MiniJson.asInt(o, -1);
                if (idx < 0 || idx >= TRACK_BANK_SIZE || !((Track) trackBank.getItemAt(idx)).exists().get()) {
                    p.complete(404, err("track_not_found", "trackIndex " + idx + " not found"));
                    return null;
                }
                if (out.contains(idx)) {
                    p.complete(400, err("bad_request", "duplicate trackIndex " + idx));
                    return null;
                }
                out.add(idx);
            }
        } else if (hasNames) {
            Object raw = req.get("trackNames");
            if (!(raw instanceof List<?>)) {
                p.complete(400, err("bad_request", "trackNames must be an array of track names"));
                return null;
            }
            for (Object o : (List<?>) raw) {
                String name = String.valueOf(o);
                int idx = resolveTrackIndexByName(name);
                if (idx < 0) {
                    p.complete(404, err("track_not_found", "trackName '" + name + "' not found"));
                    return null;
                }
                if (out.contains(idx)) {
                    p.complete(400, err("bad_request", "duplicate trackName '" + name + "'"));
                    return null;
                }
                out.add(idx);
            }
        } else {
            int idx = resolveTrackIndex(req);
            if (idx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return null;
            }
            out.add(idx);
        }
        return out;
    }

    private void handleTrackGroup(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String requestedName = str(req, "name", "").trim();
        Resp r = callOnBitwig(p -> {
            try {
                ClassLoader loader = host.getClass().getClassLoader();
                if (!TrackGroupReflection.isAvailable(loader)) {
                    p.complete(501, err("reflection_unavailable", "track-group reflection is not mapped for the active host version/profile"));
                    return;
                }
                List<Integer> indexes = resolveTrackSelection(req, p);
                if (indexes == null) return;
                if (indexes.isEmpty()) {
                    p.complete(400, err("bad_request", "at least one track is required"));
                    return;
                }
                List<Object> targets = new ArrayList<>();
                List<String> sourceNames = new ArrayList<>();
                for (int idx : indexes) {
                    Track t = (Track) trackBank.getItemAt(idx);
                    String type = safeTrackType(t);
                    if ("Master".equalsIgnoreCase(type)) {
                        p.complete(400, err("master_track_immutable", "the Master track cannot be grouped"));
                        return;
                    }
                    Object target = AudioEventReflection.trackTarget(t);
                    if (target == null) {
                        p.complete(500, err("reflection_unavailable", "could not unwrap track target for track " + idx));
                        return;
                    }
                    targets.add(target);
                    sourceNames.add(safeTrackName(t));
                }
                Object commonParent = TrackGroupReflection.parentOf(targets.get(0), loader);
                for (int i = 1; i < targets.size(); i++) {
                    Object parent = TrackGroupReflection.parentOf(targets.get(i), loader);
                    if (parent != commonParent) {
                        p.complete(409, err("tracks_in_different_groups", "all tracks must share the same parent group"));
                        return;
                    }
                }
                List<Object> beforeTargets = trackTargetsByIdentity();
                final int beforeCount = beforeTargets.size();
                CompletableFuture<Void> op = new CompletableFuture<>();
                try {
                    AudioEventReflection.runOnDocumentThread(() -> {
                        repairStaleListenersBestEffort();
                        try {
                            TrackGroupReflection.group(targets, loader);
                            op.complete(null);
                        } catch (Throwable t) {
                            op.completeExceptionally(t);
                        }
                    });
                } catch (Throwable t) {
                    p.complete(501, err("reflection_unavailable", "could not schedule group operation: " + t.getMessage()));
                    return;
                }
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline, op::isDone, 25L,
                        () -> {
                            if (op.isCompletedExceptionally()) {
                                Throwable cause = null;
                                try { op.get(); } catch (Throwable t) { cause = t.getCause() == null ? t : t.getCause(); }
                                p.complete(500, err("group_failed", cause == null ? "group operation failed" : cause.getClass().getSimpleName() + ": " + cause.getMessage()));
                                return;
                            }
                            long settleDeadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                            poll(p, settleDeadline,
                                    () -> {
                                        try {
                                            if (trackSignatures().size() != beforeCount + 1) return false;
                                            int gi = findNewGroupIndex(beforeTargets);
                                            if (gi < 0) return false;
                                            Object groupTarget = AudioEventReflection.trackTarget(trackBank.getItemAt(gi));
                                            if (groupTarget == null) return false;
                                            for (Object target : targets) {
                                                if (TrackGroupReflection.parentOf(target, loader) != groupTarget) return false;
                                            }
                                            return true;
                                        } catch (Throwable t) {
                                            return false;
                                        }
                                    },
                                    40L,
                                    () -> completeTrackGrouped(p, beforeTargets, targets, sourceNames, beforeCount, requestedName, loader),
                                    () -> {
                                        try {
                                            int gi = findNewGroupIndex(beforeTargets);
                                            if (gi >= 0) completeTrackGrouped(p, beforeTargets, targets, sourceNames, beforeCount, requestedName, loader);
                                            else p.complete(504, err("timeout", "group operation did not settle"));
                                        } catch (Throwable t) {
                                            p.fail(t);
                                        }
                                    });
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for group operation")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    private void completeTrackGrouped(Pending p, List<Object> beforeTargets, List<Object> sourceTargets,
                                      List<String> sourceNames, int beforeCount, String requestedName,
                                      ClassLoader loader) {
        try {
            int gi = findNewGroupIndex(beforeTargets);
            if (gi < 0) {
                p.complete(500, err("group_failed", "track list changed but the new group track was not found"));
                return;
            }
            Track group = (Track) trackBank.getItemAt(gi);
            String actualName = safeTrackName(group);
            if (!requestedName.isEmpty() && !requestedName.equals(actualName)) {
                group.name().set(requestedName);
                long deadline = System.currentTimeMillis() + 1500L;
                poll(p, deadline,
                        () -> requestedName.equals(safeTrackName((Track) trackBank.getItemAt(gi))),
                        40L,
                        () -> finishTrackGrouped(p, beforeTargets, sourceTargets, sourceNames, beforeCount, requestedName, loader),
                        () -> finishTrackGrouped(p, beforeTargets, sourceTargets, sourceNames, beforeCount, requestedName, loader));
                return;
            }
            finishTrackGrouped(p, beforeTargets, sourceTargets, sourceNames, beforeCount, requestedName, loader);
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void finishTrackGrouped(Pending p, List<Object> beforeTargets, List<Object> sourceTargets,
                                    List<String> sourceNames, int beforeCount, String requestedName,
                                    ClassLoader loader) {
        try {
            int gi = findNewGroupIndex(beforeTargets);
            if (gi < 0) {
                p.complete(500, err("group_failed", "track list changed but the new group track was not found"));
                return;
            }
            Track group = (Track) trackBank.getItemAt(gi);
            String groupName = safeTrackName(group);
            Object groupTarget = AudioEventReflection.trackTarget(group);
            List<Object> afterTargets = trackTargetsByIdentity();
            boolean verified = groupTarget != null;
            StringBuilder grouped = new StringBuilder("[");
            boolean first = true;
            for (int i = 0; i < sourceTargets.size(); i++) {
                Object target = sourceTargets.get(i);
                int idx = indexByIdentity(afterTargets, target);
                if (!first) grouped.append(',');
                first = false;
                String nm = idx >= 0 ? safeTrackName((Track) trackBank.getItemAt(idx)) : sourceNames.get(i);
                grouped.append("{\"index\":").append(idx)
                        .append(",\"name\":").append(Json.quote(nm)).append('}');
                if (idx < 0) {
                    verified = false;
                } else {
                    try {
                        if (TrackGroupReflection.parentOf(target, loader) != groupTarget) verified = false;
                    } catch (Throwable t) {
                        verified = false;
                    }
                }
            }
            grouped.append(']');
            boolean nameApplied = requestedName.isEmpty() || requestedName.equals(groupName);
            p.complete("{\"ok\":true"
                    + ",\"group\":{\"index\":" + gi
                    + ",\"name\":" + Json.quote(groupName)
                    + ",\"type\":" + Json.quote(safeTrackType(group)) + "}"
                    + ",\"requestedName\":" + Json.quote(requestedName)
                    + ",\"nameApplied\":" + nameApplied
                    + ",\"grouped\":" + grouped
                    + ",\"trackCountBefore\":" + beforeCount
                    + ",\"trackCountAfter\":" + afterTargets.size()
                    + ",\"verified\":" + verified
                    + "}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/ungroup  (ungroup one group track)
    // ------------------------------------------------------------------

    private void handleTrackUngroup(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            try {
                ClassLoader loader = host.getClass().getClassLoader();
                if (!TrackGroupReflection.isAvailable(loader)) {
                    p.complete(501, err("reflection_unavailable", "track-group reflection is not mapped for the active host version/profile"));
                    return;
                }
                final int groupIdx = resolveTrackIndex(req);
                if (groupIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track group = (Track) trackBank.getItemAt(groupIdx);
                if (!"Group".equalsIgnoreCase(safeTrackType(group))) {
                    p.complete(400, err("not_group_track", "track " + groupIdx + " is not a Group track"));
                    return;
                }
                Object groupTarget = AudioEventReflection.trackTarget(group);
                if (groupTarget == null) {
                    p.complete(500, err("reflection_unavailable", "could not unwrap group track target"));
                    return;
                }
                final String groupName = safeTrackName(group);
                final String groupType = safeTrackType(group);
                List<Object> beforeTargets = trackTargetsByIdentity();
                final int beforeCount = beforeTargets.size();
                Object oldParent = TrackGroupReflection.parentOf(groupTarget, loader);
                List<Object> childTargets = new ArrayList<>();
                for (Object t : beforeTargets) {
                    if (t == null || t == groupTarget) continue;
                    try {
                        if (TrackGroupReflection.parentOf(t, loader) == groupTarget) childTargets.add(t);
                    } catch (Throwable ignored) {
                        // best effort
                    }
                }
                CompletableFuture<Void> op = new CompletableFuture<>();
                try {
                    final List<Object> groupTargets = List.of(groupTarget);
                    AudioEventReflection.runOnDocumentThread(() -> {
                        repairStaleListenersBestEffort();
                        try {
                            TrackGroupReflection.ungroup(groupTargets, loader);
                            op.complete(null);
                        } catch (Throwable t) {
                            op.completeExceptionally(t);
                        }
                    });
                } catch (Throwable t) {
                    p.complete(501, err("reflection_unavailable", "could not schedule ungroup operation: " + t.getMessage()));
                    return;
                }
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline, op::isDone, 25L,
                        () -> {
                            if (op.isCompletedExceptionally()) {
                                Throwable cause = null;
                                try { op.get(); } catch (Throwable t) { cause = t.getCause() == null ? t : t.getCause(); }
                                p.complete(500, err("ungroup_failed", cause == null ? "ungroup operation failed" : cause.getClass().getSimpleName() + ": " + cause.getMessage()));
                                return;
                            }
                            long settleDeadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                            poll(p, settleDeadline,
                                    () -> {
                                        try {
                                            List<Object> afterTargets = trackTargetsByIdentity();
                                            if (afterTargets.size() != beforeCount - 1) return false;
                                            if (hasIdentity(afterTargets, groupTarget)) return false;
                                            for (Object child : childTargets) {
                                                if (!hasIdentity(afterTargets, child)) return false;
                                                if (TrackGroupReflection.parentOf(child, loader) != oldParent) return false;
                                            }
                                            return true;
                                        } catch (Throwable t) {
                                            return false;
                                        }
                                    },
                                    40L,
                                    () -> completeTrackUngrouped(p, groupIdx, groupName, groupType, childTargets, beforeCount, loader),
                                    () -> completeTrackUngrouped(p, groupIdx, groupName, groupType, childTargets, beforeCount, loader));
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for ungroup operation")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    private void completeTrackUngrouped(Pending p, int groupIdx, String groupName, String groupType,
                                        List<Object> childTargets, int beforeCount, ClassLoader loader) {
        try {
            List<Object> afterTargets = trackTargetsByIdentity();
            boolean verified = afterTargets.size() == beforeCount - 1;
            StringBuilder children = new StringBuilder("[");
            boolean first = true;
            for (Object child : childTargets) {
                int idx = indexByIdentity(afterTargets, child);
                if (idx < 0) {
                    verified = false;
                    continue;
                }
                if (!first) children.append(',');
                first = false;
                children.append("{\"index\":").append(idx)
                        .append(",\"name\":").append(Json.quote(safeTrackName((Track) trackBank.getItemAt(idx)))).append('}');
                try {
                    Object parent = TrackGroupReflection.parentOf(child, loader);
                    if (parent == null) verified = false;
                } catch (Throwable t) {
                    verified = false;
                }
            }
            children.append(']');
            p.complete("{\"ok\":true"
                    + ",\"ungrouped\":{\"index\":" + groupIdx
                    + ",\"name\":" + Json.quote(groupName)
                    + ",\"type\":" + Json.quote(groupType) + "}"
                    + ",\"children\":" + children
                    + ",\"trackCountBefore\":" + beforeCount
                    + ",\"trackCountAfter\":" + afterTargets.size()
                    + ",\"verified\":" + verified
                    + "}");
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/move  (move one track into an existing group track)
    // ------------------------------------------------------------------

    private void handleTrackMove(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            try {
                ClassLoader loader = host.getClass().getClassLoader();
                if (!TrackGroupReflection.isAvailable(loader)) {
                    p.complete(501, err("reflection_unavailable", "track-group reflection is not mapped for the active host version/profile"));
                    return;
                }
                final int sourceIdx = resolveTrackIndex(req);
                if (sourceIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                int targetIdxResolved = -1;
                if (has(req, "targetGroupIndex") || has(req, "targetGroupName")) {
                    Map<String, Object> targetReq = new LinkedHashMap<>();
                    if (has(req, "targetGroupIndex")) targetReq.put("trackIndex", req.get("targetGroupIndex"));
                    if (has(req, "targetGroupName")) targetReq.put("trackName", req.get("targetGroupName"));
                    targetIdxResolved = resolveTrackIndex(targetReq);
                }
                final int targetIdx = targetIdxResolved;
                if (targetIdx < 0) {
                    p.complete(404, err("group_not_found", "targetGroupIndex or targetGroupName not found"));
                    return;
                }
                if (targetIdx == sourceIdx) {
                    p.complete(400, err("bad_request", "cannot move a track into itself"));
                    return;
                }
                Track source = (Track) trackBank.getItemAt(sourceIdx);
                Track targetGroup = (Track) trackBank.getItemAt(targetIdx);
                if ("Master".equalsIgnoreCase(safeTrackType(source))) {
                    p.complete(400, err("master_track_immutable", "the Master track cannot be moved"));
                    return;
                }
                if (!"Group".equalsIgnoreCase(safeTrackType(targetGroup))) {
                    p.complete(400, err("not_group_track", "target track " + targetIdx + " is not a Group track"));
                    return;
                }
                Object sourceTarget = AudioEventReflection.trackTarget(source);
                Object targetTarget = AudioEventReflection.trackTarget(targetGroup);
                if (sourceTarget == null || targetTarget == null) {
                    p.complete(500, err("reflection_unavailable", "could not unwrap track targets"));
                    return;
                }
                // Reject moving a group into itself or one of its descendants.
                Object cursor = targetTarget;
                for (int guard = 0; cursor != null && guard < 64; guard++) {
                    if (cursor == sourceTarget) {
                        p.complete(409, err("group_cycle", "cannot move a group into itself or one of its descendants"));
                        return;
                    }
                    cursor = TrackGroupReflection.parentOf(cursor, loader);
                }
                Object sourceParent = TrackGroupReflection.parentOf(sourceTarget, loader);
                if (sourceParent == targetTarget) {
                    p.complete(409, err("already_in_group", "track is already in the target group"));
                    return;
                }
                List<Object> beforeTargets = trackTargetsByIdentity();
                int mainIndexResolved = 0;
                for (Object t : beforeTargets) {
                    if (t == null || t == targetTarget) continue;
                    try {
                        if (TrackGroupReflection.parentOf(t, loader) == targetTarget) mainIndexResolved++;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                }
                final int mainIndex = mainIndexResolved;
                final int beforeCount = beforeTargets.size();
                final String sourceName = safeTrackName(source);
                final String targetName = safeTrackName(targetGroup);
                final List<Object> movedTargets = List.of(sourceTarget);
                CompletableFuture<Void> op = new CompletableFuture<>();
                try {
                    AudioEventReflection.runOnDocumentThread(() -> {
                        repairStaleListenersBestEffort();
                        try {
                            TrackGroupReflection.move(movedTargets, sourceParent, targetTarget, mainIndex, 0, loader);
                            op.complete(null);
                        } catch (Throwable t) {
                            op.completeExceptionally(t);
                        }
                    });
                } catch (Throwable t) {
                    p.complete(501, err("reflection_unavailable", "could not schedule move operation: " + t.getMessage()));
                    return;
                }
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline, op::isDone, 25L,
                        () -> {
                            if (op.isCompletedExceptionally()) {
                                Throwable cause = null;
                                try { op.get(); } catch (Throwable t) { cause = t.getCause() == null ? t : t.getCause(); }
                                p.complete(500, err("move_failed", cause == null ? "move operation failed" : cause.getClass().getSimpleName() + ": " + cause.getMessage()));
                                return;
                            }
                            long settleDeadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                            poll(p, settleDeadline,
                                    () -> {
                                        try {
                                            if (trackSignatures().size() != beforeCount) return false;
                                            return TrackGroupReflection.parentOf(sourceTarget, loader) == targetTarget;
                                        } catch (Throwable t) {
                                            return false;
                                        }
                                    },
                                    40L,
                                    () -> {
                                        try {
                                            List<Object> afterTargets = trackTargetsByIdentity();
                                            int newSourceIdx = indexByIdentity(afterTargets, sourceTarget);
                                            int newGroupIdx = indexByIdentity(afterTargets, targetTarget);
                                            if (newGroupIdx < 0) newGroupIdx = targetIdx;
                                            boolean verified = newSourceIdx >= 0
                                                    && TrackGroupReflection.parentOf(sourceTarget, loader) == targetTarget;
                                            p.complete("{\"ok\":true"
                                                    + ",\"moved\":{\"fromIndex\":" + sourceIdx
                                                    + ",\"name\":" + Json.quote(sourceName)
                                                    + ",\"index\":" + newSourceIdx + "}"
                                                    + ",\"group\":{\"index\":" + newGroupIdx
                                                    + ",\"name\":" + Json.quote(targetName)
                                                    + ",\"type\":\"Group\"}"
                                                    + ",\"trackCount\":" + afterTargets.size()
                                                    + ",\"verified\":" + verified
                                                    + "}");
                                        } catch (Throwable t) {
                                            p.fail(t);
                                        }
                                    },
                                    () -> p.complete(504, err("timeout", "move operation did not settle")));
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for move operation")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/track/device  (insert any native device / preset file into a track's device chain)
    // ------------------------------------------------------------------

    private void handleTrackDevice(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String deviceUuidVal = str(req, "deviceUuid", "").trim();
        final String filePathVal = str(req, "filePath", "").trim();
        if (deviceUuidVal.isEmpty() && filePathVal.isEmpty()) {
            respond(ex, 400, err("bad_request", "deviceUuid or filePath is required"));
            return;
        }
        if (!deviceUuidVal.isEmpty() && !filePathVal.isEmpty()) {
            respond(ex, 400, err("bad_request", "pass either deviceUuid or filePath, not both"));
            return;
        }
        final Object positionRaw = req.get("position");
        final String positionMode;
        final int positionIndex;
        if (positionRaw instanceof Number) {
            long rawIdx = ((Number) positionRaw).longValue();
            if (rawIdx < 0 || rawIdx > Integer.MAX_VALUE) {
                respond(ex, 400, err("bad_request", "position index must be a non-negative integer"));
                return;
            }
            positionMode = "index";
            positionIndex = (int) rawIdx;
        } else {
            String posStr = positionRaw == null
                    ? "end" : String.valueOf(positionRaw).trim().toLowerCase(Locale.ROOT);
            if (posStr.isEmpty()) posStr = "end";
            if (posStr.equals("start") || posStr.equals("end")) {
                positionMode = posStr;
                positionIndex = -1;
            } else {
                try {
                    int parsed = Integer.parseInt(posStr);
                    if (parsed < 0) throw new NumberFormatException("negative");
                    positionMode = "index";
                    positionIndex = parsed;
                } catch (NumberFormatException e) {
                    respond(ex, 400, err("bad_request", "position must be start, end, or a non-negative integer"));
                    return;
                }
            }
        }
        final String resolvedFilePathVal;
        if (!filePathVal.isEmpty()) {
            File file = new File(filePathVal);
            if (!file.isFile()) {
                String lower = file.getName().toLowerCase(Locale.ROOT);
                String code = lower.endsWith(".bwpreset") ? "preset_not_found" : "device_not_found";
                respond(ex, 404, err(code, "filePath does not exist: " + filePathVal));
                return;
            }
            String lower = file.getName().toLowerCase(Locale.ROOT);
            if (!lower.endsWith(".bwpreset") && !lower.endsWith(".bwdevice")) {
                respond(ex, 400, err("bad_request", "filePath must point to a .bwdevice or .bwpreset file"));
                return;
            }
            resolvedFilePathVal = file.getAbsolutePath();
        } else {
            resolvedFilePathVal = "";
        }
        final UUID deviceUuid;
        if (!deviceUuidVal.isEmpty()) {
            try {
                deviceUuid = UUID.fromString(deviceUuidVal);
            } catch (IllegalArgumentException e) {
                respond(ex, 400, err("bad_request", "deviceUuid is not a valid UUID: " + deviceUuidVal));
                return;
            }
        } else {
            deviceUuid = null;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                final String trackName = safeTrackName(target);
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(trackName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + trackName + "'"));
                        return;
                    }
                }
                final int before = readTrackDevices(trackIdx).size();
                final int targetIdx;
                final InsertionPoint ip;
                if ("start".equals(positionMode)) {
                    targetIdx = 0;
                    ip = target.startOfDeviceChainInsertionPoint();
                } else if ("index".equals(positionMode)) {
                    if (positionIndex > before) {
                        p.complete(400, err("bad_request",
                                "position index " + positionIndex + " is out of range (0.." + before + ")"));
                        return;
                    }
                    targetIdx = positionIndex;
                    if (targetIdx <= 0) {
                        ip = target.startOfDeviceChainInsertionPoint();
                    } else if (targetIdx >= before) {
                        ip = target.endOfDeviceChainInsertionPoint();
                    } else {
                        Device anchor = null;
                        try {
                            DeviceBank bank = trackDeviceBanks[trackIdx];
                            if (bank != null) {
                                Device candidate = (Device) bank.getItemAt(targetIdx);
                                if (candidate != null && candidate.exists().get()) anchor = candidate;
                            }
                        } catch (Throwable ignored) {
                            // fall through to end insertion
                        }
                        ip = anchor != null
                                ? anchor.beforeDeviceInsertionPoint()
                                : target.endOfDeviceChainInsertionPoint();
                    }
                } else {
                    targetIdx = before;
                    ip = target.endOfDeviceChainInsertionPoint();
                }
                if (ip == null) {
                    p.complete(409, err("precondition_failed", "track has no device-chain insertion point"));
                    return;
                }
                if (deviceUuid != null) {
                    ip.insertBitwigDevice(deviceUuid);
                } else {
                    ip.insertFile(resolvedFilePathVal);
                }
                final int expectedIdx = targetIdx;
                final String insertedRef = deviceUuid != null ? deviceUuid.toString() : resolvedFilePathVal;
                final String insertedKind = deviceUuid != null
                        ? "device"
                        : (resolvedFilePathVal.toLowerCase(Locale.ROOT).endsWith(".bwpreset") ? "preset" : "device");
                long deadline = System.currentTimeMillis() + PRESET_LOAD_SETTLE_MS;
                later(p, 120L, () -> {
                    poll(p, deadline,
                            () -> {
                                if (expectedIdx < 0 || expectedIdx >= trackDeviceBanks[trackIdx].getSizeOfBank()) {
                                    return false;
                                }
                                Device dev = (Device) trackDeviceBanks[trackIdx].getItemAt(expectedIdx);
                                try {
                                    return dev.exists().get() && !safeDevName(dev).isEmpty();
                                } catch (Throwable ignored) {
                                    return false;
                                }
                            },
                            50L,
                            () -> {
                                try {
                                    List<DeviceInfo> infos = readTrackDevices(trackIdx);
                                    int resultIdx = expectedIdx;
                                    if (resultIdx < 0 || resultIdx >= infos.size()) {
                                        if (!infos.isEmpty()) {
                                            resultIdx = "start".equals(positionMode)
                                                    ? 0 : Math.min(targetIdx, infos.size() - 1);
                                        } else {
                                            resultIdx = -1;
                                        }
                                    }
                                    if (resultIdx < 0) {
                                        p.complete(500, err("device_insert_failed",
                                                "device insertion did not produce a device on track '" + trackName + "'"));
                                        return;
                                    }
                                    final int insertedIdx = resultIdx;
                                    devTrack.selectChannel(target);
                                    long trackDeadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
                                    poll(p, trackDeadline,
                                            () -> trackName.equals(devTrack.name().get()),
                                            30L,
                                            () -> {
                                                Device insertedDev;
                                                try {
                                                    insertedDev = (Device) trackDeviceBanks[trackIdx].getItemAt(insertedIdx);
                                                    devDevice.selectDevice(insertedDev);
                                                } catch (Throwable t) {
                                                    p.fail(t);
                                                    return;
                                                }
                                                final String expectedDevName = safeDevName(insertedDev);
                                                long devDeadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
                                                poll(p, devDeadline,
                                                        () -> devDevice.exists().get()
                                                                && expectedDevName.equals(safeDevName(devDevice)),
                                                        30L,
                                                        () -> {
                                                            try {
                                                                int pc = devRemoteControls.pageCount().get();
                                                                if (pc > 0 && devRemoteControls.selectedPageIndex().get() != 0) {
                                                                    devRemoteControls.selectedPageIndex().set(0);
                                                                }
                                                            } catch (Throwable ignored) {
                                                                // best effort: leave the current page if selectable page 0 is unavailable
                                                            }
                                                            later(p, 180L, () -> {
                                                            try {
                                                                List<DeviceInfo> infos2 = readTrackDevices(trackIdx);
                                                                DeviceInfo d = insertedIdx < infos2.size()
                                                                        ? infos2.get(insertedIdx) : null;
                                                                List<ParamInfo> params = readRemoteParameters();
                                                                String pageName = currentDevRemotePageName();
                                                                int pageIndex = -1;
                                                                int pageCount = 0;
                                                                try {
                                                                    pageIndex = devRemoteControls.selectedPageIndex().get();
                                                                } catch (Throwable ignored) {
                                                                    // best effort
                                                                }
                                                                try {
                                                                    pageCount = devRemoteControls.pageCount().get();
                                                                } catch (Throwable ignored) {
                                                                    // best effort
                                                                }
                                                                String presetName = "";
                                                                try {
                                                                    presetName = insertedDev.presetName().get();
                                                                } catch (Throwable ignored) {
                                                                    // best effort
                                                                }
                                                                boolean verified = infos2.size() > before && d != null;
                                                                boolean devEnabled = d != null && d.enabled;
                                                                boolean devBypassed = d != null && d.bypassed;
                                                                boolean devDrums = d != null && d.hasDrumPads;
                                                                int devPosition = insertedIdx;
                                                                try {
                                                                    devPosition = insertedDev.position().get();
                                                                } catch (Throwable ignored) {
                                                                    // best effort
                                                                }
                                                                StringBuilder sb = new StringBuilder();
                                                                sb.append("{\"ok\":true");
                                                                sb.append(",\"trackIndex\":").append(trackIdx);
                                                                sb.append(",\"trackName\":").append(Json.quote(trackName));
                                                                sb.append(",\"track\":").append(trackSummaryJson(trackIdx));
                                                                if ("index".equals(positionMode)) {
                                                                    sb.append(",\"position\":").append(positionIndex);
                                                                } else {
                                                                    sb.append(",\"position\":").append(Json.quote(positionMode));
                                                                }
                                                                sb.append(",\"inserted\":").append(Json.quote(insertedRef));
                                                                sb.append(",\"insertedKind\":").append(Json.quote(insertedKind));
                                                                sb.append(",\"deviceIndex\":").append(insertedIdx);
                                                                sb.append(",\"devicesBefore\":").append(before);
                                                                sb.append(",\"devicesAfter\":").append(infos2.size());
                                                                sb.append(",\"verified\":").append(verified);
                                                                sb.append(",\"warnings\":[");
                                                                if (!verified) {
                                                                    sb.append(Json.quote("device insert not reflected in device readback"));
                                                                }
                                                                sb.append("],\"device\":{");
                                                                sb.append("\"index\":").append(insertedIdx);
                                                                sb.append(",\"name\":").append(Json.quote(d != null ? d.name : expectedDevName));
                                                                sb.append(",\"preset\":").append(Json.quote(presetName));
                                                                sb.append(",\"type\":").append(Json.quote(d != null ? d.type : deviceTypeString(insertedDev)));
                                                                sb.append(",\"category\":").append(Json.quote(d != null
                                                                        ? d.category
                                                                        : deviceCategory(insertedDev, deviceTypeString(insertedDev))));
                                                                sb.append(",\"enabled\":").append(devEnabled);
                                                                sb.append(",\"bypassed\":").append(devBypassed);
                                                                sb.append(",\"hasDrumPads\":").append(devDrums);
                                                                sb.append(",\"position\":").append(devPosition);
                                                                sb.append('}');
                                                                sb.append(",\"remoteControls\":{\"pageName\":").append(Json.quote(pageName));
                                                                sb.append(",\"pageIndex\":").append(pageIndex);
                                                                sb.append(",\"pageCount\":").append(pageCount);
                                                                sb.append(",\"parameters\":[");
                                                                for (int i = 0; i < params.size(); i++) {
                                                                    ParamInfo pi = params.get(i);
                                                                    if (i > 0) sb.append(',');
                                                                    sb.append("{\"index\":").append(pi.index);
                                                                    sb.append(",\"name\":").append(Json.quote(pi.name));
                                                                    sb.append(",\"value\":").append(fmt(pi.value));
                                                                    sb.append(",\"displayed\":").append(Json.quote(pi.displayed));
                                                                    sb.append('}');
                                                                }
                                                                sb.append("]}");
                                                                sb.append(",\"undoLabel\":\"Insert Device\"");
                                                                sb.append(",\"devices\":[");
                                                                for (int i = 0; i < infos2.size(); i++) {
                                                                    DeviceInfo info = infos2.get(i);
                                                                    if (i > 0) sb.append(',');
                                                                    sb.append("{\"index\":").append(info.index);
                                                                    sb.append(",\"name\":").append(Json.quote(info.name));
                                                                    sb.append(",\"type\":").append(Json.quote(info.type));
                                                                    sb.append(",\"category\":").append(Json.quote(info.category));
                                                                    sb.append(",\"enabled\":").append(info.enabled);
                                                                    sb.append(",\"bypassed\":").append(info.bypassed);
                                                                    sb.append(",\"hasDrumPads\":").append(info.hasDrumPads);
                                                                    sb.append('}');
                                                                }
                                                                sb.append("]}");
                                                                p.complete(sb.toString());
                                                            } catch (Throwable t) {
                                                                p.fail(t);
                                                            }
                                                            });
                                                        },
                                                        () -> p.complete(504, err("timeout",
                                                                "timed out focusing inserted device '" + expectedDevName + "'")));
                                            },
                                            () -> p.complete(504, err("timeout", "timed out selecting track for inserted device")));
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            },
                            () -> p.complete(504, err("timeout", "timed out waiting for inserted device to settle")));
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 25000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/track/drum-machine
    // ------------------------------------------------------------------

    private void handleTrackDrumMachine(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String position = str(req, "position", "end").trim().toLowerCase();
        if (!position.equals("start") && !position.equals("end")
                && !position.equals("before") && !position.equals("after") && !position.equals("replace")) {
            respond(ex, 400, err("bad_request", "position must be start, end, before, after, or replace"));
            return;
        }
        final String presetPathVal = str(req, "presetPath", "").trim();
        if (!presetPathVal.isEmpty()) {
            File presetFile = new File(presetPathVal);
            if (!presetFile.isFile()) {
                respond(ex, 404, err("preset_not_found", "presetPath does not exist: " + presetPathVal));
                return;
            }
            if (!presetFile.getName().toLowerCase(Locale.ROOT).endsWith(".bwpreset")) {
                respond(ex, 400, err("bad_request", "presetPath must point to a .bwpreset file"));
                return;
            }
        }
        final boolean hasPreset = !presetPathVal.isEmpty();
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                String trackName = safeTrackName(target);
                String trackType = safeTrackType(target);
                if (!"Instrument".equalsIgnoreCase(trackType)) {
                    p.complete(409, err("track_type_incompatible", "Drum Machine requires an Instrument track; track '" + trackName + "' is " + trackType));
                    return;
                }
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(trackName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + trackName + "'"));
                        return;
                    }
                }
                final int beforeCount = existingDeviceCount(trackIdx);
                int resolvedDeviceIdx = -1;
                InsertionPoint ip;
                if (position.equals("start")) {
                    ip = target.startOfDeviceChainInsertionPoint();
                } else if (position.equals("end")) {
                    ip = target.endOfDeviceChainInsertionPoint();
                } else {
                    boolean hasIndex = has(req, "deviceIndex");
                    int deviceIndex = hasIndex ? integer(req, "deviceIndex", -1) : -1;
                    String deviceName = str(req, "deviceName", "");
                    ResolvedDevice rd = resolveDeviceInTrack(trackIdx, hasIndex, deviceIndex, deviceName);
                    if (rd.status != 200) {
                        p.complete(rd.status, err(rd.errorCode, rd.errorMessage));
                        return;
                    }
                    resolvedDeviceIdx = rd.index;
                    if (position.equals("before")) {
                        ip = rd.device.beforeDeviceInsertionPoint();
                    } else if (position.equals("after")) {
                        ip = rd.device.afterDeviceInsertionPoint();
                    } else {
                        ip = rd.device.replaceDeviceInsertionPoint();
                    }
                }
                int expectedDeviceIdx;
                if (position.equals("start")) expectedDeviceIdx = 0;
                else if (position.equals("end")) expectedDeviceIdx = beforeCount;
                else if (position.equals("before")) expectedDeviceIdx = resolvedDeviceIdx;
                else if (position.equals("after")) expectedDeviceIdx = resolvedDeviceIdx + 1;
                else expectedDeviceIdx = resolvedDeviceIdx;
                final int expectedIdx = expectedDeviceIdx;
                if (hasPreset) {
                    ip.insertFile(presetPathVal);
                } else {
                    ip.insertBitwigDevice(UUID.fromString(DRUM_MACHINE_DEVICE_ID));
                }
                long deadline = System.currentTimeMillis()
                        + (hasPreset ? PRESET_LOAD_SETTLE_MS : TRACK_OP_TIMEOUT_MS);
                later(p, hasPreset ? 120L : (position.equals("replace") ? 180L : 80L), () -> {
                    poll(p, deadline,
                            () -> {
                                if (expectedIdx >= 0 && expectedIdx < trackDeviceBanks[trackIdx].getSizeOfBank()) {
                                    Device dev = (Device) trackDeviceBanks[trackIdx].getItemAt(expectedIdx);
                                    return dev.exists().get() && dev.hasDrumPads().get();
                                }
                                return trackHasDrumPads(trackIdx);
                            },
                            30L,
                            () -> {
                                try {
                                    int resultIdx = expectedIdx;
                                    if (resultIdx < 0 || resultIdx >= trackDeviceBanks[trackIdx].getSizeOfBank()
                                            || !((Device) trackDeviceBanks[trackIdx].getItemAt(resultIdx)).hasDrumPads().get()) {
                                        resultIdx = -1;
                                        for (int d = 0; d < trackDeviceBanks[trackIdx].getSizeOfBank(); d++) {
                                            Device candidate = (Device) trackDeviceBanks[trackIdx].getItemAt(d);
                                            if (candidate.exists().get() && candidate.hasDrumPads().get()) {
                                                resultIdx = d;
                                                break;
                                            }
                                        }
                                    }
                                    if (resultIdx < 0) {
                                        p.complete(500, err("device_insert_failed", "Drum Machine insertion did not produce a drum device"));
                                        return;
                                    }
                                    if (hasPreset) {
                                        final int presetDeviceIdx = resultIdx;
                                        withDrumDeviceAt(trackIdx, presetDeviceIdx, p, () -> {
                                            try {
                                                waitForPresetPadsAndRespond(p, trackIdx, trackName,
                                                        position, presetDeviceIdx, presetPathVal);
                                            } catch (Throwable t) {
                                                p.fail(t);
                                            }
                                        });
                                        return;
                                    }
                                    p.complete("{\"ok\":true"
                                            + ",\"trackIndex\":" + trackIdx
                                            + ",\"trackName\":" + Json.quote(trackName)
                                            + ",\"position\":" + Json.quote(position)
                                            + ",\"deviceIndex\":" + resultIdx
                                            + ",\"device\":" + deviceSummaryJson(trackIdx, resultIdx)
                                            + ",\"track\":" + trackSummaryJson(trackIdx)
                                            + ",\"undoLabel\":\"Insert Drum Machine\"}");
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            },
                            () -> p.complete(500, err("device_insert_failed", "Drum Machine did not appear on track '" + trackName + "'")));
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 40000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // Drum Machine kit preset settle / scroll / response helpers
    // ------------------------------------------------------------------

    private int populatedPadCount() {
        int count = 0;
        int allBankSize = kitPadAllBank.getSizeOfBank();
        for (int i = 0; i < allBankSize; i++) {
            try {
                Channel pad = (Channel) kitPadAllBank.getItemAt(i);
                if (!pad.exists().get()) continue;
                String nm = pad.name().get();
                if (nm != null && !nm.isEmpty()) count++;
            } catch (Throwable ignored) {
                // skip unreadable pad slots
            }
        }
        return count;
    }

    private int firstPopulatedPadKey() {
        int allScroll = padAllBankScroll();
        int allBankSize = kitPadAllBank.getSizeOfBank();
        for (int i = 0; i < allBankSize; i++) {
            try {
                Channel pad = (Channel) kitPadAllBank.getItemAt(i);
                if (!pad.exists().get()) continue;
                String nm = pad.name().get();
                if (nm != null && !nm.isEmpty()) return clampPadKey(allScroll + i);
            } catch (Throwable ignored) {
                // skip unreadable pad slots
            }
        }
        return -1;
    }

    private String populatedPadSignature() {
        int allScroll = padAllBankScroll();
        int allBankSize = kitPadAllBank.getSizeOfBank();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < allBankSize; i++) {
            try {
                Channel pad = (Channel) kitPadAllBank.getItemAt(i);
                if (!pad.exists().get()) continue;
                String nm = pad.name().get();
                if (nm == null || nm.isEmpty()) continue;
                sb.append(clampPadKey(allScroll + i)).append(':').append(nm).append(';');
            } catch (Throwable ignored) {
                // skip unreadable pad slots
            }
        }
        return sb.toString();
    }

    private String populatedPadsJson() {
        int allScroll = padAllBankScroll();
        int allBankSize = kitPadAllBank.getSizeOfBank();
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (int i = 0; i < allBankSize; i++) {
            try {
                Channel pad = (Channel) kitPadAllBank.getItemAt(i);
                if (!pad.exists().get()) continue;
                String nm = pad.name().get();
                if (nm == null || nm.isEmpty()) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(padJson(pad, clampPadKey(allScroll + i)));
            } catch (Throwable ignored) {
                // skip unreadable pad slots
            }
        }
        sb.append(']');
        return sb.toString();
    }

    private void waitForPresetPadsAndRespond(Pending p, int trackIdx, String trackName,
                                             String position, int resultIdx, String presetPath) {
        final String[] lastSig = {""};
        final int[] stablePolls = {0};
        long deadline = System.currentTimeMillis() + PRESET_LOAD_SETTLE_MS;
        poll(p, deadline,
                () -> {
                    String sig = populatedPadSignature();
                    if (sig.isEmpty()) {
                        lastSig[0] = "";
                        stablePolls[0] = 0;
                        return false;
                    }
                    if (sig.equals(lastSig[0])) {
                        stablePolls[0]++;
                        return stablePolls[0] >= PRESET_PAD_STABLE_POLLS;
                    }
                    lastSig[0] = sig;
                    stablePolls[0] = 1;
                    return false;
                },
                100L,
                () -> focusPresetBankAndRespond(p, trackIdx, trackName, position,
                        resultIdx, presetPath, false),
                () -> focusPresetBankAndRespond(p, trackIdx, trackName, position,
                        resultIdx, presetPath, true));
    }

    private void focusPresetBankAndRespond(Pending p, int trackIdx, String trackName,
                                           String position, int resultIdx, String presetPath,
                                           boolean padsTimedOut) {
        try {
            final int firstKey = firstPopulatedPadKey();
            final int bankStart = firstKey >= 0 ? padBankStartForKey(firstKey) : PAD_C1_KEY;
            // Bring the Drum Machine device panel into the editor before moving the
            // pad-grid widget, matching the init-rack pad load flow.
            try {
                kitDevice.selectInEditor();
            } catch (Throwable ignored) {
                // best effort
            }
            lastPanelState = ensureDevicePanelVisibleSync();
            try {
                kitPadBank.scrollPosition().set(bankStart);
            } catch (Throwable ignored) {
                // best effort; reported via pad_bank_scroll_not_settled
            }
            final Act respond = () -> {
                try {
                    try {
                        if (firstKey >= 0) {
                            Channel absPad = absolutePadChannel(firstKey);
                            if (absPad instanceof DrumPad) {
                                ((DrumPad) absPad).selectInEditor();
                            }
                        }
                    } catch (Throwable ignored) {
                        // best effort: focus first populated pad in the editor
                    }
                    // Re-assert the bank focus after pad.selectInEditor() (selection can move it).
                    lastUiPadFocus = focusPadBankUiSync(trackIdx, bankStart);
                    completePresetResponse(p, trackIdx, trackName, position, resultIdx,
                            presetPath, bankStart, padsTimedOut);
                } catch (Throwable t) {
                    p.fail(t);
                }
            };
            long deadline = System.currentTimeMillis() + PAD_SCROLL_SETTLE_MS;
            poll(p, deadline, () -> padBankScroll() == bankStart, 40L,
                    () -> focusPadBankUiAsync(p, trackIdx, bankStart, 0,
                            System.currentTimeMillis() + PAD_UI_FOCUS_SETTLE_MS, respond),
                    respond);
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void completePresetResponse(Pending p, int trackIdx, String trackName,
                                        String position, int resultIdx, String presetPath,
                                        int bankStart, boolean padsTimedOut) {
        String presetName = "";
        try {
            presetName = kitDevice.presetName().get();
        } catch (Throwable ignored) {
            // best effort
        }
        int scrollPos = padBankScroll();
        int bankEnd = Math.min(bankStart + PAD_BANK_SIZE - 1, CLIP_GRID_HEIGHT - 1);
        int padCount = populatedPadCount();
        boolean settled = scrollPos == bankStart;
        List<String> warnings = new ArrayList<>();
        if (padsTimedOut) warnings.add("preset_pads_not_settled");
        if (padCount == 0) warnings.add("preset_pads_empty");
        if (!settled) warnings.add("pad_bank_scroll_not_settled");
        if (lastUiPadFocus != null && lastUiPadFocus.widgetFound && !lastUiPadFocus.focused) {
            warnings.add("drum_ui_bank_not_focused");
        }
        boolean verified = padCount > 0 && settled;
        StringBuilder warnJson = new StringBuilder("[");
        for (int i = 0; i < warnings.size(); i++) {
            if (i > 0) warnJson.append(',');
            warnJson.append(Json.quote(warnings.get(i)));
        }
        warnJson.append(']');
        p.complete("{\"ok\":true"
                + ",\"trackIndex\":" + trackIdx
                + ",\"trackName\":" + Json.quote(trackName)
                + ",\"position\":" + Json.quote(position)
                + ",\"deviceIndex\":" + resultIdx
                + ",\"presetPath\":" + Json.quote(presetPath)
                + ",\"presetName\":" + Json.quote(presetName)
                + ",\"device\":" + deviceSummaryJson(trackIdx, resultIdx)
                + ",\"track\":" + trackSummaryJson(trackIdx)
                + ",\"padScrollPosition\":" + scrollPos
                + ",\"bankStart\":" + bankStart
                + ",\"bankEnd\":" + bankEnd
                + ",\"padBankSize\":" + PAD_BANK_SIZE
                + ",\"settled\":" + settled
                + ",\"padCount\":" + padCount
                + ",\"pads\":" + populatedPadsJson()
                + ",\"verified\":" + verified
                + uiFocusJson(lastUiPadFocus)
                + uiPanelsJson(lastPanelState)
                + ",\"warnings\":" + warnJson
                + ",\"undoLabel\":" + Json.quote(position.equals("replace") ? "Replace Device" : "Insert Drum Machine")
                + "}");
    }

    // ------------------------------------------------------------------
    // Drum pad bank/scroll helpers
    // ------------------------------------------------------------------

    /** Clamp an absolute pad key to 0..127. */
    private static int clampPadKey(int key) {
        return Math.max(0, Math.min(CLIP_GRID_HEIGHT - 1, key));
    }

    /**
     * Start (absolute MIDI key) of the 16-pad Drum Machine bank containing {@code key}.
     * Banks from C1 upward align to C1 (36): 36..51 is the default C1 bank, 52..67 the next
     * one, and so on (the last bank is clamped to 112..127 so it fits the 128 pad channels).
     * Keys below C1 fall into the aligned banks below C1, clamped so a bank starts at >= 0.
     */
    private static int padBankStartForKey(int key) {
        int k = clampPadKey(key);
        if (k >= PAD_C1_KEY) {
            int start = PAD_C1_KEY + ((k - PAD_C1_KEY) / PAD_BANK_SIZE) * PAD_BANK_SIZE;
            return Math.min(start, CLIP_GRID_HEIGHT - PAD_BANK_SIZE);
        }
        int start = PAD_C1_KEY - (((PAD_C1_KEY - k) + PAD_BANK_SIZE - 1) / PAD_BANK_SIZE) * PAD_BANK_SIZE;
        return Math.max(0, start);
    }

    /** Absolute key of the first pad visible in the 16-pad bank (-1 if unavailable). */
    private int padBankScroll() {
        try {
            return kitPadBank.channelScrollPosition().get();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Scroll position of the absolute 128-pad bank (0 whenever it spans all 128 pads). */
    private int padAllBankScroll() {
        try {
            return Math.max(0, kitPadAllBank.channelScrollPosition().get());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Absolute MIDI key of bank item {@code itemPos} in the visible 16-pad bank. */
    private int visiblePadKey(int itemPos) {
        int scroll = padBankScroll();
        if (scroll < 0) return -1;
        return clampPadKey(scroll + itemPos);
    }

    /** Bank item position in the absolute 128-pad bank for an absolute MIDI key. */
    private int absPadItemPos(int absKey) {
        return clampPadKey(absKey) - padAllBankScroll();
    }

    /** Pad proxy for an absolute MIDI key from the absolute 128-pad bank (null if out of range). */
    private Channel absolutePadChannel(int absKey) {
        int pos = absPadItemPos(absKey);
        if (pos < 0 || pos >= kitPadAllBank.getSizeOfBank()) return null;
        return (Channel) kitPadAllBank.getItemAt(pos);
    }

    /** Device bank attached to an absolute pad key (positions match the absolute bank items). */
    private DeviceBank padDeviceBankForKey(int absKey) {
        int pos = absPadItemPos(absKey);
        return pos >= 0 && pos < kitPadDeviceBanks.length ? kitPadDeviceBanks[pos] : null;
    }

    /** Remote-control pages attached to an absolute pad key. */
    private CursorRemoteControlsPage[] padRemoteControlsForKey(int absKey) {
        int pos = absPadItemPos(absKey);
        return pos >= 0 && pos < kitPadRemoteControls.length ? kitPadRemoteControls[pos] : null;
    }

    /**
     * Internal Drum Machine device model target used by PadFocusReflection. The target is
     * the same internal device object ({@code hYc}) that reflection probes unwrap from a
     * device proxy; {@code v3W(rsD)} on it resolves the {@code MsB} drum model that holds
     * the live pad-grid UI widget listener.
     */
    private Object kitDeviceReflectionTarget(int trackIdx) {
        try {
            DeviceBank db = trackIdx >= 0 && trackIdx < trackDeviceBanks.length
                    ? trackDeviceBanks[trackIdx] : null;
            if (db != null) {
                for (int i = 0; i < db.getSizeOfBank(); i++) {
                    Device d = (Device) db.getItemAt(i);
                    if (!d.exists().get() || !d.hasDrumPads().get()) continue;
                    Object target = AudioEventReflection.trackTarget(d);
                    if (target != null) return target;
                }
            }
        } catch (Throwable ignored) {
            // fall back to the cursor device below
        }
        try {
            if (kitDevice.exists().get()) {
                Object target = AudioEventReflection.trackTarget(kitDevice);
                if (target != null) return target;
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return null;
    }

    private PadFocusReflection.FocusResult focusPadBankUiSync(int trackIdx, int bankStart) {
        Object target = kitDeviceReflectionTarget(trackIdx);
        if (target == null) {
            return PadFocusReflection.FocusResult.error("device_target_unavailable");
        }
        try {
            return DocumentThread.await(() -> PadFocusReflection.focusBank(target, bankStart), 1500L);
        } catch (Throwable t) {
            return PadFocusReflection.FocusResult.error(t);
        }
    }

    /**
     * Ensures the Drum Machine device panel toggle is visible. Uses the same document
     * widget toggle state read/write as the top-bar Device Panel icon; safe to call when
     * the panel is already visible (no-op). Runs on Bitwig's document thread.
     */
    private PanelReflection.State ensureDevicePanelVisibleSync() {
        return applyPanelsSync(null,
                java.util.Collections.singletonMap("devices", Boolean.TRUE));
    }

    private PanelReflection.State inspectPanelsSync() {
        try {
            return DocumentThread.await(() -> PanelReflection.inspect(application), 1500L);
        } catch (Throwable t) {
            PanelReflection.State s = new PanelReflection.State();
            s.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return s;
        }
    }

    private PanelReflection.State applyPanelsSync(PanelReflection.State fallback,
                                                 Map<String, Boolean> requested) {
        try {
            return DocumentThread.await(() -> PanelReflection.setPanels(application, requested), 1500L);
        } catch (Throwable t) {
            PanelReflection.State s = new PanelReflection.State();
            s.error = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            if (fallback != null) s.panels.putAll(fallback.panels);
            return s;
        }
    }

    private static String panelsJson(PanelReflection.State state) {
        if (state == null) return "{}";
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, PanelReflection.PanelInfo> e : state.panels.entrySet()) {
            PanelReflection.PanelInfo info = e.getValue();
            if (!first) sb.append(',');
            first = false;
            sb.append(Json.quote(e.getKey())).append(":{");
            sb.append("\"visible\":").append(info.visible == null ? "null" : info.visible);
            sb.append(",\"known\":").append(info.known);
            sb.append(",\"className\":").append(Json.quote(info.className));
            sb.append(",\"name\":").append(Json.quote(info.descriptorName));
            sb.append(",\"error\":").append(Json.quote(info.error));
            sb.append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    private static String uiPanelsJson(PanelReflection.State state) {
        PanelReflection.PanelInfo dev = state == null ? null : state.panels.get("devices");
        StringBuilder sb = new StringBuilder();
        sb.append(",\"devicePanelVisible\":")
                .append(dev == null || dev.visible == null ? "null" : dev.visible);
        sb.append(",\"devicePanelKnown\":").append(dev != null && dev.known);
        sb.append(",\"panelUiError\":")
                .append(Json.quote(state == null ? "" : state.error));
        return sb.toString();
    }

    private PadFocusReflection.FocusResult inspectPadBankUiSync(int trackIdx) {
        Object target = kitDeviceReflectionTarget(trackIdx);
        if (target == null) {
            return PadFocusReflection.FocusResult.error("device_target_unavailable");
        }
        try {
            return DocumentThread.await(() -> PadFocusReflection.inspect(target), 1200L);
        } catch (Throwable t) {
            return PadFocusReflection.FocusResult.error(t);
        }
    }

    /**
     * Schedules the pad-grid UI widget focus on Bitwig's document/event-dispatch thread
     * and retries briefly while the device panel/widget is being created after
     * selectInEditor(). Never blocks the control-surface thread.
     */
    private void focusPadBankUiAsync(Pending p, int trackIdx, int bankStart, int attempt,
                                     long deadline, Act onDone) {
        Object target = kitDeviceReflectionTarget(trackIdx);
        if (target == null) {
            lastUiPadFocus = PadFocusReflection.FocusResult.error("device_target_unavailable");
            try {
                onDone.run();
            } catch (Throwable t) {
                p.fail(t);
            }
            return;
        }
        final CompletableFuture<PadFocusReflection.FocusResult> done = new CompletableFuture<>();
        try {
            AudioEventReflection.runOnDocumentThread(() -> {
                try {
                    done.complete(PadFocusReflection.focusBank(target, bankStart));
                } catch (Throwable t) {
                    done.complete(PadFocusReflection.FocusResult.error(t));
                }
            });
        } catch (Throwable t) {
            lastUiPadFocus = PadFocusReflection.FocusResult.error(t);
            try {
                onDone.run();
            } catch (Throwable e) {
                p.fail(e);
            }
            return;
        }
        long stepDeadline = Math.min(deadline, System.currentTimeMillis() + 800L);
        poll(p, stepDeadline, done::isDone, 25L, () -> {
            try {
                PadFocusReflection.FocusResult res = done.get();
                lastUiPadFocus = res;
                if ((!res.widgetFound || !res.focused) && attempt < 10
                        && System.currentTimeMillis() < deadline) {
                    later(p, 120L, () -> focusPadBankUiAsync(p, trackIdx, bankStart, attempt + 1, deadline, onDone));
                    return;
                }
                onDone.run();
            } catch (Throwable t) {
                p.fail(t);
            }
        }, () -> {
            if (attempt < 10 && System.currentTimeMillis() < deadline) {
                later(p, 120L, () -> focusPadBankUiAsync(p, trackIdx, bankStart, attempt + 1, deadline, onDone));
                return;
            }
            lastUiPadFocus = PadFocusReflection.FocusResult.error("ui_focus_timeout");
            try {
                onDone.run();
            } catch (Throwable t) {
                p.fail(t);
            }
        });
    }

    private static String uiFocusJson(PadFocusReflection.FocusResult f) {
        StringBuilder sb = new StringBuilder();
        sb.append(",\"uiPadModelFound\":").append(f != null && f.modelFound);
        sb.append(",\"uiPadModelClass\":").append(Json.quote(f == null ? "" : f.modelClass));
        sb.append(",\"uiPadListenerCount\":").append(f == null ? 0 : f.listenerCount);
        sb.append(",\"uiPadWidgetFound\":").append(f != null && f.widgetFound);
        sb.append(",\"uiPadBankFocused\":").append(f != null && f.focused);
        sb.append(",\"uiPadWidgetCount\":").append(f == null ? 0 : f.widgetCount);
        sb.append(",\"uiPadScrollBefore\":").append(f == null ? -1 : f.beforeScroll);
        sb.append(",\"uiPadScrollAfter\":").append(f == null ? -1 : f.afterScroll);
        sb.append(",\"uiPadVisibleColumns\":").append(f == null ? -1 : f.visibleColumns);
        sb.append(",\"uiPadVisibleRows\":").append(f == null ? -1 : f.visibleRows);
        sb.append(",\"uiFocusError\":").append(Json.quote(f == null ? "" : f.error));
        return sb.toString();
    }

    /**
     * Scroll the visible 16-pad bank to the bank containing {@code absKey}, poll until the
     * controller scroll settles, then move the Drum Machine UI pad-grid widget's focused
     * bank (drum_pads_scroller_widget scroll_position) to the same bank.
     */
    private void scrollToPadBankForKey(Pending p, int trackIdx, int absKey, Act onSettled, Act onTimeout) {
        final int bankStart = padBankStartForKey(absKey);
        try {
            // ChannelBank.scrollToChannel() is deprecated and throws on API >= 6 hosts;
            // scrollPosition() is the supported settable scroll target (clamped by Bitwig).
            kitPadBank.scrollPosition().set(bankStart);
        } catch (Throwable t) {
            p.fail(t);
            return;
        }
        long deadline = System.currentTimeMillis() + PAD_SCROLL_SETTLE_MS;
        poll(p, deadline, () -> padBankScroll() == bankStart, 40L, () -> {
            focusPadBankUiAsync(p, trackIdx, bankStart, 0,
                    System.currentTimeMillis() + PAD_UI_FOCUS_SETTLE_MS, onSettled);
        }, onTimeout);
    }

    private String padSamplerSample(int padKey) {
        try {
            DeviceBank db = padDeviceBankForKey(padKey);
            if (db == null) return "";
            for (int d = 0; d < db.getSizeOfBank(); d++) {
                Device dev = (Device) db.getItemAt(d);
                if (!dev.exists().get()) continue;
                try {
                    String sn = dev.sampleName().get();
                    if (sn != null && !sn.isEmpty()) return sn;
                } catch (Throwable ignored) {
                    // continue
                }
            }
        } catch (Throwable ignored) {
            // best effort
        }
        return "";
    }

    private String padDevicesJson(int padKey) {
        try {
            DeviceBank db = padDeviceBankForKey(padKey);
            if (db == null) return "[]";
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (int d = 0; d < db.getSizeOfBank(); d++) {
                Device dev = (Device) db.getItemAt(d);
                if (!dev.exists().get()) continue;
                if (!first) sb.append(',');
                first = false;
                String nm = "";
                String sampleName = "";
                try {
                    nm = dev.name().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                try {
                    String sn = dev.sampleName().get();
                    sampleName = sn == null ? "" : sn;
                } catch (Throwable ignored) {
                    // best effort
                }
                sb.append("{\"index\":").append(d)
                        .append(",\"name\":").append(Json.quote(nm == null ? "" : nm))
                        .append(",\"sampleName\":").append(Json.quote(sampleName))
                        .append('}');
            }
            sb.append(']');
            return sb.toString();
        } catch (Throwable t) {
            return "[{\"error\":" + Json.quote(t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage())) + "}]";
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/track/drum-pad/sample
    // ------------------------------------------------------------------

    private void handleDrumPadSample(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String samplePath = str(req, "samplePath", "").trim();
        if (samplePath.isEmpty()) {
            respond(ex, 400, err("bad_request", "samplePath is required"));
            return;
        }
        final boolean hasPadKey = has(req, "padKey");
        final int padKeyVal = hasPadKey ? integer(req, "padKey", -1) : -1;
        final String padNameVal = str(req, "padName", "").trim();
        final boolean overwrite = bool(req, "overwrite", false);
        if (!hasPadKey && padNameVal.isEmpty()) {
            respond(ex, 400, err("bad_request", "padKey or padName is required"));
            return;
        }
        if (hasPadKey && (padKeyVal < 0 || padKeyVal >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        File sampleFile = new File(samplePath);
        if (!sampleFile.isFile()) {
            respond(ex, 404, err("file_not_found", "samplePath does not exist: " + samplePath));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                String trackName = safeTrackName(target);
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(trackName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + trackName + "'"));
                        return;
                    }
                }
                withDrumDevice(trackIdx, p, () -> {
                    try {
                        // Resolve the absolute MIDI key first (0..127) using the absolute
                        // 128-pad bank, whose item positions track absolute keys regardless
                        // of where the visible pad page is scrolled.
                        int resolvedKey = padKeyVal;
                        if (!hasPadKey) {
                            resolvedKey = -1;
                            int allScroll = padAllBankScroll();
                            for (int i = 0; i < kitPadAllBank.getSizeOfBank(); i++) {
                                Channel c = (Channel) kitPadAllBank.getItemAt(i);
                                if (c.exists().get() && padNameVal.equalsIgnoreCase(c.name().get())) {
                                    resolvedKey = clampPadKey(allScroll + i);
                                    break;
                                }
                            }
                            if (resolvedKey < 0) {
                                p.complete(404, err("pad_not_found", "no pad named '" + padNameVal + "' on track '" + trackName + "'"));
                                return;
                            }
                        }
                        final int padKey = clampPadKey(resolvedKey);
                        final int bankStart = padBankStartForKey(padKey);
                        // Open/focus the Drum Machine panel first so its live pad-grid widget
                        // exists and is visible when we move the UI focus to the target bank.
                        try {
                            kitDevice.selectInEditor();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        lastPanelState = ensureDevicePanelVisibleSync();
                        // Scroll the visible 16-pad bank to the bank containing the target pad
                        // (the C1 bank 36..51 by default, or the 16-pad bank containing an
                        // explicit key), wait for the scroll position to settle, and move the
                        // Drum Machine UI pad-grid widget to the same bank before indexing/
                        // inserting, so the controller view and the UI agree.
                        scrollToPadBankForKey(p, trackIdx, padKey, () -> {
                            try {
                                int itemPos = absPadItemPos(padKey);
                                if (itemPos < 0 || itemPos >= kitPadAllBank.getSizeOfBank()) {
                                    p.complete(500, err("internal_error", "absolute pad position out of range for key " + padKey));
                                    return;
                                }
                                Channel channel = (Channel) kitPadAllBank.getItemAt(itemPos);
                                if (!(channel instanceof DrumPad)) {
                                    p.complete(409, err("pad_not_supported", "pad " + padKey + " does not expose DrumPad insertionPoint"));
                                    return;
                                }
                                final DrumPad pad = (DrumPad) channel;
                                final boolean existedBefore = pad.exists().get();
                                final String nameBefore = existedBefore ? pad.name().get() : "";
                                if (existedBefore && !overwrite) {
                                    p.complete(409, err("pad_occupied", "pad " + padKey + " ('" + nameBefore
                                            + "') already has content; choose a free pad or pass overwrite=true to replace its sampler sample"));
                                    return;
                                }
                                final String sampleNameBefore = padSamplerSample(padKey);
                                final String devicesBefore = padDevicesJson(padKey);
                                InsertionPoint ip = pad.insertionPoint();
                                if (ip == null) {
                                    p.complete(409, err("pad_not_available", "pad " + padKey + " has no insertion point (pad does not exist)"));
                                    return;
                                }
                                ip.insertFile(samplePath);
                                // Materializing a brand-new pad + Sampler on an empty init rack
                                // takes longer than a fixed sleep; poll until the pad exists, a
                                // device exposes a sample name and the pad name is populated.
                                long settleDeadline = System.currentTimeMillis() + PAD_LOAD_SETTLE_MS;
                                poll(p, settleDeadline, () -> {
                                    if (!pad.exists().get()) return false;
                                    String sn = padSamplerSample(padKey);
                                    if (sn == null || sn.isEmpty()) return false;
                                    String nm = pad.name().get();
                                    return nm != null && !nm.isEmpty();
                                }, 50L, () -> {
                                    try {
                                        finishPadSampleLoad(p, trackIdx, trackName, padKey, bankStart, pad,
                                                nameBefore, sampleFile, sampleNameBefore, devicesBefore,
                                                existedBefore, overwrite);
                                    } catch (Throwable t) {
                                        p.fail(t);
                                    }
                                }, () -> {
                                    try {
                                        finishPadSampleLoad(p, trackIdx, trackName, padKey, bankStart, pad,
                                                nameBefore, sampleFile, sampleNameBefore, devicesBefore,
                                                existedBefore, overwrite);
                                    } catch (Throwable t) {
                                        p.fail(t);
                                    }
                                });
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        }, () -> p.complete(504, err("scroll_timeout",
                                "timed out waiting for the Drum Machine pad bank to scroll to " + bankStart
                                        + " (current " + padBankScroll() + ")")));
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 30000L);
        respond(ex, r.status, r.body);
    }

    private void finishPadSampleLoad(Pending p, int trackIdx, String trackName, int padKey, int bankStart,
                                     DrumPad pad, String nameBefore, File sampleFile,
                                     String sampleNameBefore, String devicesBefore,
                                     boolean existedBefore, boolean overwrite) {
        boolean existsAfter = pad.exists().get();
        String nameAfter = existsAfter ? pad.name().get() : "";
        String sampleNameAfter = padSamplerSample(padKey);
        String devicesAfter = padDevicesJson(padKey);
        boolean sampleApplied = !sampleNameAfter.isEmpty()
                && (sampleNameAfter.equalsIgnoreCase(sampleFile.getName())
                || (!existedBefore && !sampleNameAfter.isEmpty())
                || (existedBefore && !sampleNameAfter.equals(sampleNameBefore)));
        boolean verified = existsAfter && sampleApplied;
        boolean padCreated = !existedBefore && existsAfter;
        boolean focused = false;
        boolean deviceFocused = false;
        try {
            kitDevice.selectInEditor();
            deviceFocused = true;
        } catch (Throwable ignored) {
            // best effort: bring the Drum Machine device panel into the editor
        }
        try {
            pad.selectInEditor();
            focused = true;
        } catch (Throwable ignored) {
            // best effort: focusing the pad brings its bank into the Drum Machine editor
        }
        // Re-assert the UI pad-grid bank after pad.selectInEditor() (selection can move
        // the UI) and report the widget readback.
        lastUiPadFocus = focusPadBankUiSync(trackIdx, bankStart);
        PadFocusReflection.FocusResult uiFocus = lastUiPadFocus;
        int scrollPos = padBankScroll();
        List<String> warnings = new ArrayList<>();
        if (!sampleApplied) warnings.add("sample_name_not_confirmed");
        if (scrollPos != bankStart) warnings.add("pad_bank_scroll_not_settled");
        if (!focused) warnings.add("pad_select_in_editor_failed");
        if (uiFocus != null && uiFocus.widgetFound && !uiFocus.focused) {
            warnings.add("drum_ui_bank_not_focused");
        }
        StringBuilder warnJson = new StringBuilder("[");
        for (int i = 0; i < warnings.size(); i++) {
            if (i > 0) warnJson.append(',');
            warnJson.append(Json.quote(warnings.get(i)));
        }
        warnJson.append(']');
        p.complete("{\"ok\":true"
                + ",\"trackIndex\":" + trackIdx
                + ",\"trackName\":" + Json.quote(trackName)
                + ",\"padKey\":" + padKey
                + ",\"bankStart\":" + bankStart
                + ",\"bankEnd\":" + Math.min(bankStart + PAD_BANK_SIZE - 1, CLIP_GRID_HEIGHT - 1)
                + ",\"padScrollPosition\":" + scrollPos
                + ",\"samplePath\":" + Json.quote(sampleFile.getAbsolutePath())
                + ",\"overwrite\":" + overwrite
                + ",\"padExistedBefore\":" + existedBefore
                + ",\"padExistsAfter\":" + existsAfter
                + ",\"padCreated\":" + padCreated
                + ",\"padFocused\":" + focused
                + ",\"deviceFocused\":" + deviceFocused
                + ",\"nameBefore\":" + Json.quote(nameBefore)
                + ",\"nameAfter\":" + Json.quote(nameAfter)
                + ",\"sampleNameBefore\":" + Json.quote(sampleNameBefore)
                + ",\"sampleNameAfter\":" + Json.quote(sampleNameAfter)
                + ",\"devicesBefore\":" + devicesBefore
                + ",\"devicesAfter\":" + devicesAfter
                + ",\"pad\":" + padJson(pad, padKey)
                + ",\"verified\":" + verified
                + uiFocusJson(uiFocus)
                + uiPanelsJson(lastPanelState)
                + ",\"warnings\":" + warnJson
                + ",\"undoLabel\":\"Load Sample to Drum Pad\"}");
    }

    // ------------------------------------------------------------------
    // GET /v1/track/drum-pad/triggers (note-on latch from pad note observers)
    // ------------------------------------------------------------------

    private void handlePadTriggers(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPadKey = has(req, "padKey");
        final int padKeyVal = hasPadKey ? integer(req, "padKey", -1) : -1;
        if (hasPadKey && (padKeyVal < 0 || padKeyVal >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final boolean clear = bool(req, "clear", false);
        long now = System.nanoTime();
        StringBuilder triggers = new StringBuilder("[");
        boolean first = true;
        boolean triggered = false;
        long count = 0;
        long lastVelocity = 0;
        long lastAgeMs = -1;
        for (Map.Entry<Integer, long[]> e : new java.util.TreeMap<>(padTriggerLatch).entrySet()) {
            long[] v = e.getValue();
            if (!first) triggers.append(',');
            first = false;
            long ageMs = (now - v[0]) / 1_000_000L;
            triggers.append("{\"padKey\":").append(e.getKey())
                    .append(",\"count\":").append(v[2])
                    .append(",\"velocity\":").append(v[1])
                    .append(",\"ageMs\":").append(ageMs)
                    .append('}');
            if (!hasPadKey || e.getKey() == padKeyVal) {
                triggered = true;
                count = v[2];
                lastVelocity = v[1];
                lastAgeMs = ageMs;
            }
        }
        triggers.append(']');
        if (clear) {
            if (hasPadKey) padTriggerLatch.remove(padKeyVal);
            else padTriggerLatch.clear();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"triggered\":").append(triggered);
        if (hasPadKey) sb.append(",\"padKey\":").append(padKeyVal);
        sb.append(",\"count\":").append(count);
        sb.append(",\"lastVelocity\":").append(lastVelocity);
        sb.append(",\"lastAgeMs\":").append(lastAgeMs);
        sb.append(",\"clear\":").append(clear);
        sb.append(",\"triggers\":").append(triggers);
        sb.append('}');
        respond(ex, 200, sb.toString());
    }

    // ------------------------------------------------------------------
    // POST /v1/track/drum-pad/scroll (move the visible 16-pad bank)
    // ------------------------------------------------------------------

    private void handlePadScroll(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPadKey = has(req, "padKey");
        final int padKeyVal = hasPadKey ? integer(req, "padKey", -1) : -1;
        final boolean hasBankStart = has(req, "bankStart");
        final int bankStartVal = hasBankStart ? integer(req, "bankStart", -1) : -1;
        if (!hasPadKey && !hasBankStart) {
            respond(ex, 400, err("bad_request", "padKey or bankStart is required"));
            return;
        }
        if (hasPadKey && (padKeyVal < 0 || padKeyVal >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final int requestedBankStart;
        if (hasPadKey) {
            requestedBankStart = padBankStartForKey(padKeyVal);
            if (hasBankStart && bankStartVal != requestedBankStart) {
                respond(ex, 400, err("bad_request", "bankStart " + bankStartVal
                        + " does not match the bank containing padKey " + padKeyVal
                        + " (expected " + requestedBankStart + ")"));
                return;
            }
        } else {
            int maxStart = CLIP_GRID_HEIGHT - PAD_BANK_SIZE;
            if (bankStartVal < 0 || bankStartVal > maxStart) {
                respond(ex, 400, err("bad_request", "bankStart must be 0.." + maxStart));
                return;
            }
            requestedBankStart = bankStartVal;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                final String trackName = safeTrackName((Track) trackBank.getItemAt(trackIdx));
                withDrumDevice(trackIdx, p, () -> {
                    try {
                        final int bankStart = requestedBankStart;
                        // Bring the Drum Machine panel into the editor so the pad-grid UI
                        // widget exists and can follow the scrolled bank.
                        try {
                            kitDevice.selectInEditor();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        lastPanelState = ensureDevicePanelVisibleSync();
                        try {
                            // scrollToChannel() is deprecated and throws on API >= 6 hosts;
                            // scrollPosition() is the supported settable scroll target.
                            kitPadBank.scrollPosition().set(bankStart);
                        } catch (Throwable t) {
                            p.fail(t);
                            return;
                        }
                        long deadline = System.currentTimeMillis() + PAD_SCROLL_SETTLE_MS;
                        poll(p, deadline, () -> padBankScroll() == bankStart, 40L, () -> {
                            try {
                                // Also move the Drum Machine UI pad-grid widget to this bank so
                                // the white-bordered focused bank (not just the gold controller
                                // indication) follows the scrolled 16-pad window.
                                focusPadBankUiAsync(p, trackIdx, bankStart, 0,
                                        System.currentTimeMillis() + PAD_UI_FOCUS_SETTLE_MS, () -> {
                                    try {
                                        int scrollPos = padBankScroll();
                                        int bankEnd = Math.min(bankStart + PAD_BANK_SIZE - 1, CLIP_GRID_HEIGHT - 1);
                                        StringBuilder sb = new StringBuilder();
                                        sb.append("{\"ok\":true");
                                        sb.append(",\"trackIndex\":").append(trackIdx);
                                        sb.append(",\"trackName\":").append(Json.quote(trackName));
                                        sb.append(",\"padScrollPosition\":").append(scrollPos);
                                        sb.append(",\"bankStart\":").append(bankStart);
                                        sb.append(",\"bankEnd\":").append(bankEnd);
                                        sb.append(",\"padBankSize\":").append(PAD_BANK_SIZE);
                                        sb.append(",\"settled\":").append(scrollPos == bankStart);
                                        sb.append(uiFocusJson(lastUiPadFocus));
                                        sb.append(uiPanelsJson(lastPanelState));
                                        sb.append(",\"pads\":[");
                                        boolean first = true;
                                        for (int i = 0; i < kitPadBank.getSizeOfBank(); i++) {
                                            Channel pad = (Channel) kitPadBank.getItemAt(i);
                                            if (!pad.exists().get()) continue;
                                            int key = visiblePadKey(i);
                                            if (key < 0) continue;
                                            Channel absPad = absolutePadChannel(key);
                                            if (!first) sb.append(',');
                                            first = false;
                                            sb.append(padJson(absPad != null ? absPad : pad, key));
                                        }
                                        sb.append("]}");
                                        p.complete(sb.toString());
                                    } catch (Throwable t) {
                                        p.fail(t);
                                    }
                                });
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        }, () -> p.complete(504, err("scroll_timeout",
                                "timed out waiting for the Drum Machine pad bank to scroll to " + bankStart
                                        + " (current " + padBankScroll() + ")")));
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/track/drum-pad/device (insert/delete native device on a pad)
    // ------------------------------------------------------------------

    private void handlePadDevice(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPadKey = has(req, "padKey");
        final int padKeyVal = hasPadKey ? integer(req, "padKey", -1) : -1;
        final String padNameVal = str(req, "padName", "").trim();
        if (!hasPadKey && padNameVal.isEmpty()) {
            respond(ex, 400, err("bad_request", "padKey or padName is required"));
            return;
        }
        if (hasPadKey && (padKeyVal < 0 || padKeyVal >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final String deviceUuidVal = str(req, "deviceUuid", "").trim();
        final boolean delete = bool(req, "delete", false);
        final boolean clearPad = bool(req, "clearPad", false);
        final int deviceIndexVal = integer(req, "deviceIndex", -1);
        if (!delete && deviceUuidVal.isEmpty() && !clearPad) {
            respond(ex, 400, err("bad_request", "deviceUuid, delete=true, or clearPad=true is required"));
            return;
        }
        if (delete && (deviceIndexVal < 0 || deviceIndexVal >= 4)) {
            respond(ex, 400, err("bad_request", "deviceIndex 0..3 is required with delete=true"));
            return;
        }
        final UUID deviceUuid;
        if (!deviceUuidVal.isEmpty()) {
            try {
                deviceUuid = UUID.fromString(deviceUuidVal);
            } catch (IllegalArgumentException e) {
                respond(ex, 400, err("bad_request", "deviceUuid is not a valid UUID: " + deviceUuidVal));
                return;
            }
        } else {
            deviceUuid = null;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                String trackName = safeTrackName(target);
                if (has(req, "expectedName")) {
                    String expected = str(req, "expectedName", "");
                    if (!expected.equals(trackName)) {
                        p.complete(409, err("precondition_failed", "expectedName '" + expected + "' does not match track name '" + trackName + "'"));
                        return;
                    }
                }
                withDrumDevice(trackIdx, p, () -> {
                    try {
                        int resolvedKey = padKeyVal;
                        if (!hasPadKey) {
                            resolvedKey = -1;
                            int allScroll = padAllBankScroll();
                            for (int i = 0; i < kitPadAllBank.getSizeOfBank(); i++) {
                                Channel c = (Channel) kitPadAllBank.getItemAt(i);
                                if (c.exists().get() && padNameVal.equalsIgnoreCase(c.name().get())) {
                                    resolvedKey = clampPadKey(allScroll + i);
                                    break;
                                }
                            }
                            if (resolvedKey < 0) {
                                p.complete(404, err("pad_not_found", "no pad named '" + padNameVal + "' on track '" + trackName + "'"));
                                return;
                            }
                        }
                        final int padKey = clampPadKey(resolvedKey);
                        Channel channel = absolutePadChannel(padKey);
                        if (!(channel instanceof DrumPad)) {
                            p.complete(409, err("pad_not_supported", "pad " + padKey + " does not expose DrumPad insertionPoint"));
                            return;
                        }
                        DrumPad pad = (DrumPad) channel;
                        DeviceBank db = padDeviceBankForKey(padKey);
                        final boolean existedBefore;
                        try {
                            existedBefore = pad.exists().get();
                        } catch (Throwable t) {
                            p.complete(500, err("internal_error", "pad exists check failed: " + t));
                            return;
                        }
                        final String nameBefore = existedBefore ? pad.name().get() : "";
                        final String devicesBefore = padDevicesJson(padKey);

                        if (delete) {
                            if (db == null) {
                                p.complete(404, err("pad_not_supported", "pad " + padKey + " has no device bank"));
                                return;
                            }
                            Device dev = (Device) db.getItemAt(deviceIndexVal);
                            boolean devExists = dev != null && dev.exists().get();
                            if (!devExists) {
                                p.complete(404, err("device_not_found", "no pad device at index " + deviceIndexVal));
                                return;
                            }
                            final String devName = safeDevName(dev);
                            dev.deleteObject();
                            later(p, 450L, () -> {
                                try {
                                    String devicesAfter = padDevicesJson(padKey);
                                    boolean existsAfter = pad.exists().get();
                                    String nameAfter = existsAfter ? pad.name().get() : "";
                                    boolean verified = !devicesAfter.equals(devicesBefore);
                                    List<String> warnings = new ArrayList<>();
                                    if (!verified) warnings.add("pad device delete not reflected in device readback");
                                    p.complete("{\"ok\":true"
                                            + ",\"trackIndex\":" + trackIdx
                                            + ",\"trackName\":" + Json.quote(trackName)
                                            + ",\"padKey\":" + padKey
                                            + ",\"operation\":\"delete\""
                                            + ",\"deviceIndex\":" + deviceIndexVal
                                            + ",\"deletedDeviceName\":" + Json.quote(devName)
                                            + ",\"padExistedBefore\":" + existedBefore
                                            + ",\"padExistsAfter\":" + existsAfter
                                            + ",\"nameBefore\":" + Json.quote(nameBefore)
                                            + ",\"nameAfter\":" + Json.quote(nameAfter)
                                            + ",\"devicesBefore\":" + devicesBefore
                                            + ",\"devicesAfter\":" + devicesAfter
                                            + ",\"verified\":" + verified
                                            + ",\"warnings\":[" + (warnings.isEmpty() ? "" : Json.quote(warnings.get(0))) + "]"
                                            + ",\"undoLabel\":\"Delete Pad Device\"}");
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            });
                            return;
                        }

                        // Insert (optionally clearing existing pad devices first).
                        if (clearPad && db != null) {
                            for (int d = 0; d < db.getSizeOfBank(); d++) {
                                Device dev = (Device) db.getItemAt(d);
                                try {
                                    if (dev != null && dev.exists().get()) dev.deleteObject();
                                } catch (Throwable ignored) {
                                    // best effort
                                }
                            }
                        }
                        later(p, clearPad ? 450L : 1L, () -> {
                            try {
                                if (deviceUuid != null) {
                                    InsertionPoint ip = pad.insertionPoint();
                                    if (ip == null) {
                                        p.complete(409, err("pad_not_available", "pad " + padKey + " has no insertion point"));
                                        return;
                                    }
                                    ip.insertBitwigDevice(deviceUuid);
                                }
                                later(p, deviceUuid != null ? 600L : 400L, () -> {
                                    try {
                                        boolean existsAfter = pad.exists().get();
                                        String nameAfter = existsAfter ? pad.name().get() : "";
                                        String devicesAfter = padDevicesJson(padKey);
                                        boolean verified;
                                        if (deviceUuid != null) {
                                            verified = existsAfter && !devicesAfter.equals(devicesBefore) && !devicesAfter.equals("[]");
                                        } else {
                                            verified = !devicesAfter.equals(devicesBefore);
                                        }
                                        List<String> warnings = new ArrayList<>();
                                        if (!verified) warnings.add("pad device change not reflected in device readback");
                                        p.complete("{\"ok\":true"
                                                + ",\"trackIndex\":" + trackIdx
                                                + ",\"trackName\":" + Json.quote(trackName)
                                                + ",\"padKey\":" + padKey
                                                + ",\"operation\":\"" + (deviceUuid != null ? "insert" : "clear") + "\""
                                                + ",\"deviceUuid\":" + (deviceUuid != null ? Json.quote(deviceUuid.toString()) : "null")
                                                + ",\"pad\":" + padJson(pad, padKey)
                                                + ",\"padExistedBefore\":" + existedBefore
                                                + ",\"padExistsAfter\":" + existsAfter
                                                + ",\"nameBefore\":" + Json.quote(nameBefore)
                                                + ",\"nameAfter\":" + Json.quote(nameAfter)
                                                + ",\"devicesBefore\":" + devicesBefore
                                                + ",\"devicesAfter\":" + devicesAfter
                                                + ",\"verified\":" + verified
                                                + ",\"warnings\":[" + (warnings.isEmpty() ? "" : Json.quote(warnings.get(0))) + "]"
                                                + ",\"undoLabel\":\"" + (deviceUuid != null ? "Insert Pad Device" : "Clear Pad Devices") + "\"}");
                                    } catch (Throwable t) {
                                        p.fail(t);
                                    }
                                });
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        });
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 20000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET / POST /v1/pad/params (per-pad device parameters, e.g. pad Sampler)
    // ------------------------------------------------------------------

    private void handlePadParams(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            handlePadParamsGet(ex);
        } else if ("POST".equalsIgnoreCase(method)) {
            handlePadParamsPost(ex);
        } else {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
        }
    }

    private String padParamsJson(int trackIdx, String trackName, int padKey, Channel pad,
                                 DeviceBank db, int deviceIndexFilter, int maxParams,
                                 CursorRemoteControlsPage[] rcPages) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"trackIndex\":").append(trackIdx);
        sb.append(",\"trackName\":").append(Json.quote(trackName == null ? "" : trackName));
        sb.append(",\"padKey\":").append(padKey);
        sb.append(",\"pad\":").append(padJson(pad, padKey));
        sb.append(",\"devices\":[");
        boolean firstDev = true;
        for (int d = 0; d < db.getSizeOfBank(); d++) {
            if (deviceIndexFilter >= 0 && d != deviceIndexFilter) continue;
            Device dev = (Device) db.getItemAt(d);
            if (dev == null) continue;
            boolean exists = false;
            try {
                exists = dev.exists().get();
            } catch (Throwable ignored) {
                // treat as absent
            }
            if (!exists) continue;
            if (!firstDev) sb.append(',');
            firstDev = false;
            String devName = safeDevName(dev);
            String sampleName = "";
            try {
                String sn = dev.sampleName().get();
                sampleName = sn == null ? "" : sn;
            } catch (Throwable ignored) {
                // best effort
            }
            sb.append("{\"index\":").append(d);
            sb.append(",\"name\":").append(Json.quote(devName));
            sb.append(",\"sampleName\":").append(Json.quote(sampleName));
            sb.append(",\"parameters\":[");
            boolean firstP = true;
            int emptyRun = 0;
            for (int i = 0; i < maxParams; i++) {
                Parameter prm;
                try {
                    prm = dev.getParameter(i);
                } catch (Throwable t) {
                    prm = null;
                }
                if (prm == null) {
                    emptyRun++;
                    if (emptyRun >= 4) break;
                    continue;
                }
                boolean pex = true;
                try {
                    pex = prm.exists().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                String pname = "";
                try {
                    String pn = prm.name().get();
                    pname = pn == null ? "" : pn;
                } catch (Throwable ignored) {
                    pname = "";
                }
                if ((!pex || pname.isEmpty())) {
                    emptyRun++;
                    if (emptyRun >= 4) break;
                    continue;
                }
                emptyRun = 0;
                double pval = 0.0;
                String disp = "";
                try {
                    pval = prm.value().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                try {
                    String dv = prm.displayedValue().get();
                    disp = dv == null ? "" : dv;
                } catch (Throwable ignored) {
                    // best effort
                }
                if (!firstP) sb.append(',');
                firstP = false;
                sb.append("{\"index\":").append(i);
                sb.append(",\"name\":").append(Json.quote(pname));
                sb.append(",\"value\":").append(fmt(pval));
                sb.append(",\"displayed\":").append(Json.quote(disp));
                sb.append('}');
            }
            sb.append(']');
            CursorRemoteControlsPage rcp = rcPages != null && d < rcPages.length ? rcPages[d] : null;
            if (rcp != null) {
                sb.append(",\"remoteControls\":{");
                String[] pageNames = new String[0];
                int pageCount = 0;
                int selectedPage = -1;
                try {
                    String[] pn = rcp.pageNames().get();
                    if (pn != null) pageNames = pn;
                } catch (Throwable ignored) {
                    // best effort
                }
                try {
                    pageCount = rcp.pageCount().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                try {
                    selectedPage = rcp.selectedPageIndex().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                sb.append("\"pageNames\":[");
                for (int pnIdx = 0; pnIdx < pageNames.length; pnIdx++) {
                    if (pnIdx > 0) sb.append(',');
                    sb.append(Json.quote(pageNames[pnIdx] == null ? "" : pageNames[pnIdx]));
                }
                sb.append("],\"pageCount\":").append(pageCount);
                sb.append(",\"selectedPageIndex\":").append(selectedPage).append(',');
                sb.append("\"parameters\":[");
                int count = 0;
                try {
                    count = rcp.getParameterCount();
                } catch (Throwable ignored) {
                    count = 0;
                }
                boolean firstR = true;
                for (int i = 0; i < count; i++) {
                    RemoteControl rc = rcp.getParameter(i);
                    boolean rex = false;
                    try {
                        rex = rc.exists().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (!rex) continue;
                    String rn = "";
                    double rv = 0.0;
                    String rd = "";
                    try {
                        String raw = rc.name().get();
                        rn = raw == null ? "" : raw;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        rv = rc.value().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        String raw = rc.displayedValue().get();
                        rd = raw == null ? "" : raw;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (!firstR) sb.append(',');
                    firstR = false;
                    sb.append("{\"index\":").append(i)
                            .append(",\"name\":").append(Json.quote(rn))
                            .append(",\"value\":").append(fmt(rv))
                            .append(",\"displayed\":").append(Json.quote(rd)).append('}');
                }
                sb.append("]}");
            }
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private void handlePadParamsGet(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final int padKey = integer(req, "padKey", -1);
        if (padKey < 0 || padKey >= CLIP_GRID_HEIGHT) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final int deviceIndexFilter = integer(req, "deviceIndex", -1);
        final int maxParams = Math.max(1, Math.min(MAX_PAD_PARAMS, integer(req, "maxParams", MAX_PAD_PARAMS)));
        final int pageIndexReq = integer(req, "pageIndex", -1);
        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            String trackName = safeTrackName((Track) trackBank.getItemAt(trackIdx));
            withDrumDevice(trackIdx, p, () -> {
                try {
                    Channel pad = absolutePadChannel(padKey);
                    if (pad == null || !pad.exists().get()) {
                        p.complete(404, err("pad_not_found", "no pad at key " + padKey));
                        return;
                    }
                    DeviceBank db = padDeviceBankForKey(padKey);
                    if (db == null) {
                        p.complete(404, err("pad_not_supported", "pad " + padKey + " has no device bank"));
                        return;
                    }
                    // Read remote-control parameters of the pad's Sampler (device 0).
                    CursorRemoteControlsPage[] rcPages = new CursorRemoteControlsPage[db.getSizeOfBank()];
                    boolean pageChanged = false;
                    CursorRemoteControlsPage[] padRcsForKey = padRemoteControlsForKey(padKey);
                    if (padRcsForKey != null) {
                        CursorRemoteControlsPage[] padRcs = padRcsForKey;
                        for (int d = 0; d < padRcs.length && d < rcPages.length; d++) {
                            rcPages[d] = padRcs[d];
                        }
                        int pageDevice = deviceIndexFilter >= 0 && deviceIndexFilter < padRcs.length
                                ? deviceIndexFilter : 0;
                        CursorRemoteControlsPage rcp = padRcs[pageDevice];
                        if (rcp != null && pageIndexReq >= 0) {
                            int pc = 1;
                            try {
                                pc = Math.max(1, rcp.pageCount().get());
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            if (pageIndexReq >= pc) {
                                p.complete(404, err("page_not_found", "pageIndex must be 0.." + (pc - 1)));
                                return;
                            }
                            int cur = -1;
                            try {
                                cur = rcp.selectedPageIndex().get();
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            if (cur != pageIndexReq) {
                                try {
                                    rcp.selectedPageIndex().set(pageIndexReq);
                                    pageChanged = true;
                                } catch (Throwable ignored) {
                                    // best effort
                                }
                            }
                        }
                    }
                    final long delay = pageChanged ? 320L : 120L;
                    later(p, delay, () -> {
                        try {
                            p.complete(padParamsJson(trackIdx, trackName, padKey, pad, db, deviceIndexFilter, maxParams, rcPages));
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    });
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    private void handlePadParamsPost(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final int padKey = integer(req, "padKey", -1);
        if (padKey < 0 || padKey >= CLIP_GRID_HEIGHT) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final int deviceIndex = integer(req, "deviceIndex", 0);
        if (deviceIndex < 0) {
            respond(ex, 400, err("bad_request", "deviceIndex must be >= 0"));
            return;
        }
        final boolean hasParamIndex = has(req, "paramIndex");
        final int paramIndexVal = hasParamIndex ? integer(req, "paramIndex", -1) : -1;
        final String paramName = str(req, "paramName", "").trim();
        if (!hasParamIndex && paramName.isEmpty()) {
            respond(ex, 400, err("bad_request", "paramIndex or paramName is required"));
            return;
        }
        if (hasParamIndex && (paramIndexVal < 0 || paramIndexVal >= MAX_PAD_PARAMS)) {
            respond(ex, 400, err("bad_request", "paramIndex must be 0.." + (MAX_PAD_PARAMS - 1)));
            return;
        }
        if (!has(req, "value")) {
            respond(ex, 400, err("bad_request", "value is required"));
            return;
        }
        final double value = dbl(req, "value", Double.NaN);
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
            respond(ex, 400, err("bad_request", "value must be normalized 0..1"));
            return;
        }
        final boolean hasExpected = has(req, "expectedCurrent");
        final double expected = hasExpected ? dbl(req, "expectedCurrent", Double.NaN) : Double.NaN;
        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            String trackName = safeTrackName((Track) trackBank.getItemAt(trackIdx));
            withDrumDevice(trackIdx, p, () -> {
                try {
                    Channel pad = absolutePadChannel(padKey);
                    if (pad == null || !pad.exists().get()) {
                        p.complete(404, err("pad_not_found", "no pad at key " + padKey));
                        return;
                    }
                    DeviceBank db = padDeviceBankForKey(padKey);
                    if (db == null || deviceIndex >= db.getSizeOfBank()) {
                        p.complete(404, err("device_not_found", "no pad device at index " + deviceIndex));
                        return;
                    }
                    final Device dev = (Device) db.getItemAt(deviceIndex);
                    boolean devExists = dev != null && dev.exists().get();
                    if (!devExists) {
                        p.complete(404, err("device_not_found", "no pad device at index " + deviceIndex));
                        return;
                    }
                    CursorRemoteControlsPage[] padRcsForKey = padRemoteControlsForKey(padKey);
                    if (padRcsForKey == null || deviceIndex >= padRcsForKey.length
                            || padRcsForKey[deviceIndex] == null) {
                        p.complete(404, err("pad_device_not_supported",
                                "no remote controls for pad " + padKey + " deviceIndex " + deviceIndex));
                        return;
                    }
                    final CursorRemoteControlsPage rcp = padRcsForKey[deviceIndex];
                    final int pageIndexReq = integer(req, "pageIndex", -1);
                    int pageCount = 1;
                    try {
                        pageCount = Math.max(1, rcp.pageCount().get());
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (pageIndexReq >= 0 && pageIndexReq >= pageCount) {
                        p.complete(404, err("page_not_found", "pageIndex must be 0.." + (pageCount - 1)));
                        return;
                    }
                    int curPage = -1;
                    try {
                        curPage = rcp.selectedPageIndex().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    final boolean pageChanged = pageIndexReq >= 0 && curPage != pageIndexReq;
                    if (pageChanged) {
                        try {
                            rcp.selectedPageIndex().set(pageIndexReq);
                        } catch (Throwable ignored) {
                            // best effort
                        }
                    }
                    later(p, pageChanged ? 320L : 40L, () -> {
                        try {
                            int count = rcp.getParameterCount();
                            int resolvedIndex = -1;
                            String resolvedName = "";
                            List<Integer> exact = new ArrayList<>();
                            List<Integer> partial = new ArrayList<>();
                            for (int i = 0; i < count; i++) {
                                RemoteControl rc = rcp.getParameter(i);
                                boolean rex = false;
                                try {
                                    rex = rc.exists().get();
                                } catch (Throwable ignored) {
                                    // best effort
                                }
                                if (!rex) continue;
                                String pn = "";
                                try {
                                    String raw = rc.name().get();
                                    pn = raw == null ? "" : raw;
                                } catch (Throwable ignored) {
                                    pn = "";
                                }
                                if (pn.isEmpty()) continue;
                                if (hasParamIndex) {
                                    if (i == paramIndexVal) {
                                        resolvedIndex = i;
                                        resolvedName = pn;
                                        break;
                                    }
                                } else {
                                    if (pn.equalsIgnoreCase(paramName)) {
                                        exact.add(i);
                                    } else if (pn.toLowerCase().contains(paramName.toLowerCase())) {
                                        partial.add(i);
                                    }
                                }
                            }
                            if (hasParamIndex && resolvedIndex < 0) {
                                p.complete(404, err("param_not_found", "no pad parameter at index " + paramIndexVal
                                        + " on pad " + padKey + " (Sampler remote controls)"));
                                return;
                            }
                            if (!hasParamIndex) {
                                List<Integer> hits = !exact.isEmpty() ? exact : partial;
                                if (hits.isEmpty()) {
                                    p.complete(404, err("param_not_found", "no pad parameter named '" + paramName
                                            + "' on pad " + padKey + " (Sampler remote controls)"));
                                    return;
                                }
                                if (hits.size() > 1) {
                                    p.complete(400, err("ambiguous_param", "parameter name '" + paramName
                                            + "' is ambiguous on pad " + padKey));
                                    return;
                                }
                                resolvedIndex = hits.get(0);
                                try {
                                    String raw = rcp.getParameter(resolvedIndex).name().get();
                                    resolvedName = raw == null ? "" : raw;
                                } catch (Throwable ignored) {
                                    resolvedName = paramName;
                                }
                            }
                            final int idxFinal = resolvedIndex;
                            final String nameFinal = resolvedName;
                            RemoteControl rc = rcp.getParameter(idxFinal);
                            double beforeTmp = 0.0;
                            try {
                                beforeTmp = rc.value().get();
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            final double before = beforeTmp;
                            if (hasExpected && (!Double.isFinite(expected) || Math.abs(before - expected) > 1e-3)) {
                                p.complete(409, err("precondition_failed",
                                        "expectedCurrent " + expected + " does not match observed " + before));
                                return;
                            }
                            rc.value().setImmediately(value);
                            later(p, 220L, () -> {
                                try {
                                    RemoteControl rc2 = rcp.getParameter(idxFinal);
                                    double after = rc2.value().get();
                                    String displayed = "";
                                    try {
                                        String dv = rc2.displayedValue().get();
                                        displayed = dv == null ? "" : dv;
                                    } catch (Throwable ignored) {
                                        // best effort
                                    }
                                    int pIdx = -1;
                                    String pName = "";
                                    try {
                                        pIdx = rcp.selectedPageIndex().get();
                                    } catch (Throwable ignored) {
                                        // best effort
                                    }
                                    try {
                                        String[] pns = rcp.pageNames().get();
                                        if (pns != null && pIdx >= 0 && pIdx < pns.length && pns[pIdx] != null) {
                                            pName = pns[pIdx];
                                        }
                                    } catch (Throwable ignored) {
                                        // best effort
                                    }
                                    boolean verified = Math.abs(after - value) <= 2e-3;
                                    StringBuilder sb = new StringBuilder();
                                    sb.append("{\"ok\":true");
                                    sb.append(",\"trackIndex\":").append(trackIdx);
                                    sb.append(",\"trackName\":").append(Json.quote(trackName));
                                    sb.append(",\"padKey\":").append(padKey);
                                    sb.append(",\"pad\":").append(padJson(pad, padKey));
                                    sb.append(",\"deviceIndex\":").append(deviceIndex);
                                    sb.append(",\"deviceName\":").append(Json.quote(safeDevName(dev)));
                                    sb.append(",\"pageIndex\":").append(pIdx);
                                    sb.append(",\"pageName\":").append(Json.quote(pName));
                                    sb.append(",\"param\":{\"index\":").append(idxFinal)
                                            .append(",\"name\":").append(Json.quote(nameFinal))
                                            .append(",\"value\":").append(fmt(after))
                                            .append(",\"displayed\":").append(Json.quote(displayed)).append('}');
                                    sb.append(",\"requested\":").append(fmt(value));
                                    sb.append(",\"before\":").append(fmt(before));
                                    sb.append(",\"after\":").append(fmt(after));
                                    sb.append(",\"verified\":").append(verified);
                                    sb.append(",\"warnings\":[");
                                    if (!verified) {
                                        sb.append(Json.quote("pad_parameter_not_applied: requested " + value + ", observed " + after));
                                    }
                                    sb.append("]}");
                                    p.complete(sb.toString());
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            });
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    });
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET / POST /v1/arranger/clip (currently selected Arrangement clip)
    // ------------------------------------------------------------------

    private String arrangerClipJson() {
        return arrangerClipJson(null, null);
    }

    private String arrangerClipJson(Boolean verified, List<String> warnings) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        boolean exists = arrangerClip.exists().get();
        String trackName = "";
        int trackIndex = -1;
        try {
            trackName = arrangerClip.getTrack().name().get();
            trackIndex = arrangerClip.getTrack().position().get();
        } catch (Throwable ignored) {
            // best effort
        }
        sb.append(",\"exists\":").append(exists);
        sb.append(",\"trackIndex\":").append(trackIndex);
        sb.append(",\"trackName\":").append(Json.quote(trackName));
        if (exists) {
            sb.append(",\"name\":").append(Json.quote(AudioEventReflection.proxyClipName(arrangerClip)));
            sb.append(",\"loopStart\":").append(fmt(arrangerClip.getLoopStart().get()));
            sb.append(",\"loopLength\":").append(fmt(arrangerClip.getLoopLength().get()));
            sb.append(",\"playStart\":").append(fmt(arrangerClip.getPlayStart().get()));
            sb.append(",\"playStop\":").append(fmt(arrangerClip.getPlayStop().get()));
            sb.append(",\"loopEnabled\":").append(arrangerClip.isLoopEnabled().get());
        }
        if (verified != null) {
            sb.append(",\"verified\":").append(verified);
            if (warnings != null && !warnings.isEmpty()) {
                List<String> quoted = new ArrayList<>();
                for (String w : warnings) quoted.add(Json.quote(w));
                sb.append(",\"warnings\":[").append(String.join(",", quoted)).append(']');
            } else {
                sb.append(",\"warnings\":[]");
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private void handleArrangerClip(HttpExchange ex) throws Exception {
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            Resp r = callOnBitwig(p -> p.complete(arrangerClipJson()), 8000L);
            respond(ex, r.status, r.body);
            return;
        }
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean setLoopEnabled = has(req, "loopEnabled");
        final boolean loopEnabledVal = bool(req, "loopEnabled", false);
        final boolean setLoopStart = has(req, "loopStart");
        final double loopStartVal = dbl(req, "loopStart", 0.0);
        final boolean setLoopLength = has(req, "loopLength");
        final double loopLengthVal = dbl(req, "loopLength", 0.0);
        final boolean setPlayStart = has(req, "playStart");
        final double playStartVal = dbl(req, "playStart", 0.0);
        final boolean setPlayStop = has(req, "playStop");
        final double playStopVal = dbl(req, "playStop", 0.0);
        final boolean setName = has(req, "name");
        final String nameVal = str(req, "name", "");
        if (!(setLoopEnabled || setLoopStart || setLoopLength || setPlayStart || setPlayStop || setName)) {
            respond(ex, 400, err("bad_request", "one of loopEnabled, loopStart, loopLength, playStart, playStop, name is required"));
            return;
        }
        if ((setLoopStart && (!Double.isFinite(loopStartVal) || loopStartVal < 0))
                || (setLoopLength && (!Double.isFinite(loopLengthVal) || loopLengthVal <= 0))
                || (setPlayStart && (!Double.isFinite(playStartVal) || playStartVal < 0))
                || (setPlayStop && (!Double.isFinite(playStopVal) || playStopVal <= 0))) {
            respond(ex, 400, err("bad_request", "invalid clip time value"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            if (!arrangerClip.exists().get()) {
                p.complete(404, err("no_clip", "no Arrangement clip is selected"));
                return;
            }
            try {
                // Align with /v1/5.2/clip/container: apply loopEnabled first, never
                // temporarily toggle looping, and let readback warnings report a
                // playStop ignored while looping stays enabled.
                if (setLoopEnabled) arrangerClip.isLoopEnabled().set(loopEnabledVal);
                if (setLoopStart) arrangerClip.getLoopStart().set(loopStartVal);
                if (setLoopLength) arrangerClip.getLoopLength().set(loopLengthVal);
                if (setPlayStart) arrangerClip.getPlayStart().set(playStartVal);
                if (setPlayStop) arrangerClip.getPlayStop().set(playStopVal);
                if (setName) arrangerClip.setName(nameVal);
            } catch (Throwable t) {
                p.fail(t);
                return;
            }
            later(p, 200, () -> {
                try {
                    List<String> warnings = new ArrayList<>();
                    boolean verified = true;
                    double aLoopStart = arrangerClip.getLoopStart().get();
                    double aLoopLength = arrangerClip.getLoopLength().get();
                    double aPlayStart = arrangerClip.getPlayStart().get();
                    double aPlayStop = arrangerClip.getPlayStop().get();
                    boolean aLoopEnabled = arrangerClip.isLoopEnabled().get();
                    String aName = AudioEventReflection.proxyClipName(arrangerClip);
                    if (setLoopStart && !closeBeats(aLoopStart, loopStartVal)) {
                        verified = false;
                        warnings.add("loopStart not applied: requested " + loopStartVal + ", actual " + aLoopStart);
                    }
                    if (setLoopLength && !closeBeats(aLoopLength, loopLengthVal)) {
                        verified = false;
                        warnings.add("loopLength not applied: requested " + loopLengthVal + ", actual " + aLoopLength);
                    }
                    if (setPlayStart && !closeBeats(aPlayStart, playStartVal)) {
                        verified = false;
                        warnings.add("playStart not applied: requested " + playStartVal + ", actual " + aPlayStart);
                    }
                    if (setPlayStop && !closeBeats(aPlayStop, playStopVal)) {
                        verified = false;
                        warnings.add("playStop not applied: Bitwig couples playStop to loopEnd while loopEnabled=true; do not retry unless setting loopEnabled=false (requested " + playStopVal + ", actual " + aPlayStop + ")");
                    }
                    if (setLoopEnabled && aLoopEnabled != loopEnabledVal) {
                        verified = false;
                        warnings.add("loopEnabled not applied: requested " + loopEnabledVal + ", actual " + aLoopEnabled);
                    }
                    if (setName && !nameVal.equals(aName)) {
                        verified = false;
                        warnings.add("name not applied: requested '" + nameVal + "', actual '" + aName + "'");
                    }
                    p.complete(arrangerClipJson(warnings.isEmpty(), warnings));
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/arranger/clip/notes (write notes into selected Arrangement clip)
    // ------------------------------------------------------------------

    private void handleArrangerNotes(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final double stepSize = dbl(req, "stepSize", DEFAULT_STEP_SIZE);
        if (!(stepSize > 0.0) || !Double.isFinite(stepSize)) {
            respond(ex, 400, err("bad_request", "stepSize must be > 0"));
            return;
        }
        final String mode = str(req, "mode", "replace").toLowerCase();
        if (!mode.equals("replace") && !mode.equals("merge")) {
            respond(ex, 400, err("bad_request", "mode must be replace or merge"));
            return;
        }
        Object notesObj = req.get("notes");
        if (!(notesObj instanceof List<?>)) {
            respond(ex, 400, err("bad_request", "notes array is required"));
            return;
        }
        final List<GridNoteSpec> specs;
        try {
            specs = parseGridNotes(MiniJson.asList(notesObj), stepSize);
        } catch (IllegalArgumentException e) {
            respond(ex, 400, err("bad_request", e.getMessage()));
            return;
        }
        Resp r = callOnBitwig(p -> {
            if (!arrangerClip.exists().get()) {
                p.complete(404, err("no_clip", "no Arrangement clip is selected"));
                return;
            }
            try {
                arrangerClip.setStepSize(stepSize);
                arrangerClip.scrollToKey(0);
                arrangerClip.scrollToStep(0);
                if ("replace".equals(mode)) {
                    arrangerClip.clearSteps();
                }
                for (GridNoteSpec s : specs) {
                    int velInt = (int) Math.max(1, Math.min(127, Math.round(s.velocity * 127.0)));
                    arrangerClip.setStep(s.channel, s.x, s.y, velInt, s.duration);
                }
            } catch (Throwable t) {
                p.fail(t);
                return;
            }
            List<int[]> expected = new ArrayList<>();
            for (GridNoteSpec s : specs) {
                expected.add(new int[] {s.channel, s.x, s.y});
            }
            later(p, 400L, () -> {
                long deadline = System.currentTimeMillis() + 8000L;
                poll(p, deadline,
                        () -> {
                            for (int[] cell : expected) {
                                NoteStep ns = arrangerClip.getStep(cell[0], cell[1], cell[2]);
                                if (ns == null || ns.state() == null || "Empty".equals(ns.state().name())) {
                                    return false;
                                }
                            }
                            return true;
                        },
                        100L,
                        () -> {
                            try {
                                StringBuilder sb = new StringBuilder();
                                sb.append("{\"ok\":true");
                                sb.append(",\"mode\":").append(Json.quote(mode));
                                sb.append(",\"stepSize\":").append(fmt(stepSize));
                                sb.append(",\"notesWritten\":").append(specs.size());
                                sb.append(",\"writeVerified\":true");
                                sb.append(",\"clip\":").append(arrangerClipJson());
                                sb.append('}');
                                p.complete(sb.toString());
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        },
                        () -> p.complete(504, err("timeout", "timed out verifying Arrangement step grid write")));
            });
        }, 120000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET /v1/kit
    // ------------------------------------------------------------------

    private void handleKit(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            String trackName = ((Track) trackBank.getItemAt(trackIdx)).name().get();
            withDrumDevice(trackIdx, p, () -> {
                try {
                    StringBuilder sb = new StringBuilder();
                    sb.append("{\"ok\":true");
                    sb.append(",\"trackIndex\":").append(trackIdx);
                    sb.append(",\"trackName\":").append(Json.quote(trackName));
                    sb.append(",\"device\":{\"name\":").append(Json.quote(kitDevice.name().get()))
                            .append(",\"preset\":").append(Json.quote(kitDevice.presetName().get()))
                            .append(",\"hasDrumPads\":").append(kitDevice.hasDrumPads().get())
                            .append(",\"position\":").append(kitDevice.position().get()).append('}');
                    // Visible 16-pad bank scroll: absolute MIDI key of the first visible pad.
                    // Absolute keys always derive from scroll positions, never from a hardcoded
                    // index (C1 = 36 is only the default scroll alignment, not item 0).
                    int padScrollPos = padBankScroll();
                    int padChannelCount = -1;
                    try {
                        padChannelCount = kitPadBank.channelCount().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    int allScroll = padAllBankScroll();
                    int padBankStart = padScrollPos >= 0 ? padScrollPos : 0;
                    int padBankEnd = Math.min(padBankStart + PAD_BANK_SIZE - 1, CLIP_GRID_HEIGHT - 1);
                    sb.append(",\"padScrollPosition\":").append(padScrollPos);
                    sb.append(",\"padBankStart\":").append(padBankStart);
                    sb.append(",\"padBankEnd\":").append(padBankEnd);
                    sb.append(",\"padBankSize\":").append(PAD_BANK_SIZE);
                    sb.append(",\"padChannelCount\":").append(padChannelCount);
                    sb.append(",\"padAllBankScrollPosition\":").append(allScroll);
                    // UI pad-grid widget readback (white-bordered focused bank), read-only.
                    lastUiPadFocus = inspectPadBankUiSync(trackIdx);
                    PadFocusReflection.FocusResult uiFocus = lastUiPadFocus;
                    if (uiFocus != null && uiFocus.widgetFound) {
                        // Report agreement with the visible controller bank, not just readability.
                        uiFocus.focused = uiFocus.afterScroll == padScrollPos;
                        if (!uiFocus.focused && (uiFocus.error == null || uiFocus.error.isEmpty())) {
                            uiFocus.error = "ui_bank_differs_from_controller_scroll";
                        }
                    }
                    sb.append(uiFocusJson(uiFocus));
                    sb.append(",\"pads\":[");
                    boolean firstPad = true;
                    // Enumerate every populated pad from the absolute 128-pad bank: item i maps
                    // to absolute key (allScroll + i) regardless of where the visible bank is
                    // scrolled on the Drum Machine.
                    int allBankSize = kitPadAllBank.getSizeOfBank();
                    for (int i = 0; i < allBankSize; i++) {
                        Channel pad = (Channel) kitPadAllBank.getItemAt(i);
                        if (!pad.exists().get()) continue;
                        if (!firstPad) sb.append(',');
                        firstPad = false;
                        sb.append(padJson(pad, clampPadKey(allScroll + i)));
                    }
                    sb.append(']');
                    sb.append(",\"remoteControls\":{\"pageName\":").append(Json.quote(currentRemotePageName()))
                            .append(",\"pageIndex\":").append(kitRemoteControls.selectedPageIndex().get())
                            .append(",\"pageCount\":").append(kitRemoteControls.pageCount().get())
                            .append(",\"parameters\":[");
                    int rcCount = kitRemoteControls.getParameterCount();
                    for (int i = 0; i < rcCount; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(remoteParamJson(i));
                    }
                    sb.append("]}}");
                    p.complete(sb.toString());
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private static String normalizePanelKey(String key) {
        if (key == null) return null;
        String k = key.trim();
        if (k.isEmpty()) return null;
        return switch (k) {
            case "noteEditor" -> "detailEditor";
            case "songPanel" -> "project";
            case "devicePanel" -> "devices";
            case "onscreenKeyboardPanel" -> "onscreenKeyboard";
            case "arrangerTimeline" -> "arranger";
            default -> {
                if (PanelReflection.panelKeys().contains(k)) yield k;
                yield null;
            }
        };
    }

    private static String normalizedLayoutName(String value) {
        if (value == null) return "";
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private String currentPanelLayout() {
        try {
            if (panelLayoutValue != null) return panelLayoutValue.get();
            return application.panelLayout().get();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String currentDisplayProfile() {
        try {
            if (displayProfileValue != null) return displayProfileValue.get();
            return application.displayProfile().get();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String panelVisibilityJson(PanelReflection.State state) {
        StringBuilder sb = new StringBuilder("{");
        if (state != null) {
            boolean first = true;
            for (Map.Entry<String, PanelReflection.PanelInfo> e : state.panels.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Json.quote(e.getKey())).append(':');
                Boolean v = e.getValue().visible;
                sb.append(v == null ? "null" : v);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private static String requestedPanelsJson(Map<String, Boolean> requested) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Boolean> e : requested.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(Json.quote(e.getKey())).append(':').append(e.getValue());
        }
        sb.append('}');
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // GET/POST /v1/panels (document-editor panel toggles + panel layout)
    // ------------------------------------------------------------------

    private void handlePanels(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean isGet = "GET".equalsIgnoreCase(ex.getRequestMethod());
        final String layoutReq = str(req, "layout", "").trim();
        String targetLayout = null;
        if (!layoutReq.isEmpty()) {
            switch (layoutReq.toLowerCase(Locale.ROOT)) {
                case "arrange", "arranger" -> targetLayout = Application.PANEL_LAYOUT_ARRANGE;
                case "mix", "mixer" -> targetLayout = Application.PANEL_LAYOUT_MIX;
                case "edit", "editor" -> targetLayout = Application.PANEL_LAYOUT_EDIT;
                default -> {
                    respond(ex, 400, err("bad_request", "layout must be arrange, mix, or edit"));
                    return;
                }
            }
        }
        final Map<String, Boolean> requested = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : req.entrySet()) {
            String key = normalizePanelKey(e.getKey());
            if (key == null) continue;
            Object v = e.getValue();
            if (!(v instanceof Boolean b)) {
                respond(ex, 400, err("bad_request", "panel '" + e.getKey() + "' must be a boolean"));
                return;
            }
            requested.put(key, b);
        }
        if (!isGet && targetLayout == null && requested.isEmpty()) {
            respond(ex, 400, err("bad_request", "layout or at least one panel boolean is required"));
            return;
        }
        final String targetLayoutFinal = targetLayout;
        Resp r = callOnBitwig(p -> {
            try {
                final String layoutBefore = currentPanelLayout();
                final String displayProfile = currentDisplayProfile();
                final PanelReflection.State before = inspectPanelsSync();
                if (isGet) {
                    completePanelsResponse(p, layoutBefore, layoutBefore, displayProfile,
                            targetLayoutFinal, requested, before, before, new ArrayList<>());
                    return;
                }
                Act applyPanelsAndRespond = () -> {
                    final PanelReflection.State after = requested.isEmpty()
                            ? before
                            : applyPanelsSync(before, requested);
                    List<String> warnings = new ArrayList<>();
                    String layoutAfter = currentPanelLayout();
                    if (targetLayoutFinal != null
                            && !normalizedLayoutName(targetLayoutFinal)
                                    .equals(normalizedLayoutName(layoutAfter))) {
                        warnings.add("panel_layout_not_settled");
                    }
                    completePanelsResponse(p, layoutBefore, layoutAfter, displayProfile,
                            targetLayoutFinal, requested, before, after, warnings);
                };
                if (targetLayoutFinal != null) {
                    try {
                        application.setPanelLayout(targetLayoutFinal);
                    } catch (Throwable t) {
                        p.fail(t);
                        return;
                    }
                    long deadline = System.currentTimeMillis() + 1800L;
                    poll(p, deadline,
                            () -> normalizedLayoutName(targetLayoutFinal)
                                    .equals(normalizedLayoutName(currentPanelLayout())),
                            35L,
                            applyPanelsAndRespond,
                            applyPanelsAndRespond);
                } else {
                    applyPanelsAndRespond.run();
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void completePanelsResponse(Pending p, String layoutBefore, String layoutAfter,
                                        String displayProfile, String targetLayout,
                                        Map<String, Boolean> requested,
                                        PanelReflection.State before, PanelReflection.State after,
                                        List<String> warnings) {
        boolean layoutOk = targetLayout == null
                || normalizedLayoutName(targetLayout).equals(normalizedLayoutName(layoutAfter));
        boolean panelsOk = true;
        List<String> allWarnings = new ArrayList<>(warnings);
        for (Map.Entry<String, Boolean> e : requested.entrySet()) {
            PanelReflection.PanelInfo info = after.panels.get(e.getKey());
            boolean ok = info != null && info.known && info.visible != null
                    && e.getValue().equals(info.visible);
            if (!ok) {
                panelsOk = false;
                allWarnings.add("panel_not_settled:" + e.getKey());
            }
        }
        if (!layoutOk && !allWarnings.contains("panel_layout_not_settled")) {
            allWarnings.add("panel_layout_not_settled");
        }
        StringBuilder wj = new StringBuilder("[");
        for (int i = 0; i < allWarnings.size(); i++) {
            if (i > 0) wj.append(',');
            wj.append(Json.quote(allWarnings.get(i)));
        }
        wj.append(']');
        boolean verified = layoutOk && panelsOk
                && (after.error == null || after.error.isEmpty());
        p.complete("{\"ok\":true"
                + ",\"panelLayoutBefore\":" + Json.quote(layoutBefore)
                + ",\"panelLayoutAfter\":" + Json.quote(layoutAfter)
                + ",\"displayProfile\":" + Json.quote(displayProfile)
                + ",\"requestedLayout\":" + (targetLayout == null ? "null" : Json.quote(targetLayout))
                + ",\"requestedPanels\":" + requestedPanelsJson(requested)
                + ",\"uiPanelsWidgetFound\":" + after.widgetFound
                + ",\"uiPanelsError\":" + Json.quote(after.error == null ? "" : after.error)
                + ",\"panelsBefore\":" + panelVisibilityJson(before)
                + ",\"panels\":" + panelsJson(after)
                + ",\"verified\":" + verified
                + ",\"warnings\":" + wj + "}");
    }

    // ------------------------------------------------------------------
    // POST /v1/kit/focus (bring the played pad bank into the Bitwig window)
    // ------------------------------------------------------------------

    private void handleKitFocus(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPadKey = has(req, "padKey");
        final int padKeyVal = hasPadKey ? integer(req, "padKey", -1) : -1;
        if (hasPadKey && (padKeyVal < 0 || padKeyVal >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                final int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                final Track target = (Track) trackBank.getItemAt(trackIdx);
                final String trackName = safeTrackName(target);
                withDrumDevice(trackIdx, p, () -> {
                    try {
                        // Resolve the pad to show: explicit padKey, else the first populated
                        // pad in the currently visible bank, else the first populated pad.
                        int padKey = hasPadKey ? clampPadKey(padKeyVal) : -1;
                        if (padKey < 0) {
                            int scroll = Math.max(0, padBankScroll());
                            int allScroll = padAllBankScroll();
                            int firstAny = -1;
                            for (int i = 0; i < kitPadAllBank.getSizeOfBank(); i++) {
                                Channel c = (Channel) kitPadAllBank.getItemAt(i);
                                if (!c.exists().get()) continue;
                                int key = clampPadKey(allScroll + i);
                                if (firstAny < 0) firstAny = key;
                                if (key >= scroll && key < scroll + PAD_BANK_SIZE) {
                                    padKey = key;
                                    break;
                                }
                            }
                            if (padKey < 0) padKey = firstAny >= 0 ? firstAny : PAD_C1_KEY;
                        }
                        final int targetPadKey = padKey;
                        // Select the track and the Drum Machine device in the editor so the
                        // device panel / pad grid is visible in the Bitwig window.
                        boolean trackSelected = false;
                        try {
                            target.selectInEditor();
                            trackSelected = true;
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        boolean deviceSelected = false;
                        try {
                            kitDevice.selectInEditor();
                            deviceSelected = true;
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        lastPanelState = ensureDevicePanelVisibleSync();
                        final boolean trackSelectedFinal = trackSelected;
                        final boolean deviceSelectedFinal = deviceSelected;
                        // Scroll the visible 16-pad bank to the pad, focus the UI pad-grid
                        // widget bank, then select the pad in the editor so the Drum Machine
                        // UI shows the bank and loaded pad.
                        scrollToPadBankForKey(p, trackIdx, targetPadKey, () -> {
                            try {
                                Channel absPad = absolutePadChannel(targetPadKey);
                                boolean padSelected = false;
                                if (absPad != null && absPad.exists().get()) {
                                    try {
                                        absPad.selectInEditor();
                                        padSelected = true;
                                    } catch (Throwable ignored) {
                                        // best effort
                                    }
                                }
                                int bankStart = padBankStartForKey(targetPadKey);
                                // Re-assert the UI bank after pad selection and read it back.
                                lastUiPadFocus = focusPadBankUiSync(trackIdx, bankStart);
                                PadFocusReflection.FocusResult uiFocus = lastUiPadFocus;
                                int scrollPos = padBankScroll();
                                p.complete("{\"ok\":true"
                                        + ",\"trackIndex\":" + trackIdx
                                        + ",\"trackName\":" + Json.quote(trackName)
                                        + ",\"padKey\":" + targetPadKey
                                        + ",\"bankStart\":" + bankStart
                                        + ",\"bankEnd\":" + Math.min(bankStart + PAD_BANK_SIZE - 1, CLIP_GRID_HEIGHT - 1)
                                        + ",\"padScrollPosition\":" + scrollPos
                                        + ",\"trackSelectedInEditor\":" + trackSelectedFinal
                                        + ",\"deviceSelectedInEditor\":" + deviceSelectedFinal
                                        + ",\"padSelectedInEditor\":" + padSelected
                                        + uiFocusJson(uiFocus)
                                        + uiPanelsJson(lastPanelState)
                                        + ",\"verified\":" + (scrollPos == bankStart) + "}");
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        }, () -> p.complete(504, err("scroll_timeout",
                                "timed out waiting for the Drum Machine pad bank to scroll to "
                                        + padBankStartForKey(targetPadKey) + " (current " + padBankScroll() + ")")));
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET / POST /v1/view/context (switch Clip Launcher vs Arranger view)
    // ------------------------------------------------------------------

    private String currentViewContext() {
        boolean clip = readClipLauncherVisible();
        boolean timeline = readTimelineVisible();
        if (clip && timeline) return "both";
        if (clip) return "clip_launcher";
        if (timeline) return "arranger";
        return "none";
    }

    private void handleViewContext(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            Map<String, Object> req = Params.requestMap(ex);
            Resp r = callOnBitwig(p -> {
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":true");
                sb.append(",\"context\":").append(Json.quote(currentViewContext()));
                sb.append(viewVisibilityJson());
                sb.append(",\"panelLayout\":").append(Json.quote(currentPanelLayout()));
                sb.append(",\"displayProfile\":").append(Json.quote(currentDisplayProfile()));
                sb.append(",\"verified\":true");
                sb.append('}');
                p.complete(sb.toString());
            }, 8000L);
            respond(ex, r.status, r.body);
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
            return;
        }
        Map<String, Object> req = Params.requestMap(ex);
        final String modeRaw = str(req, "context", str(req, "mode", "")).trim().toLowerCase(Locale.ROOT);
        final boolean hasClipFlag = has(req, "clipLauncherVisible") || has(req, "clipLauncher");
        final boolean hasTimelineFlag = has(req, "timelineVisible") || has(req, "timeline") || has(req, "arranger");
        Boolean clipReq = null;
        if (hasClipFlag) {
            clipReq = has(req, "clipLauncherVisible")
                    ? bool(req, "clipLauncherVisible", false)
                    : bool(req, "clipLauncher", false);
        }
        Boolean timelineReq = null;
        if (hasTimelineFlag) {
            timelineReq = has(req, "timelineVisible")
                    ? bool(req, "timelineVisible", false)
                    : (has(req, "timeline") ? bool(req, "timeline", false) : bool(req, "arranger", false));
        }
        boolean modeClip = modeRaw.equals("clip_launcher") || modeRaw.equals("clip")
                || modeRaw.equals("launcher") || modeRaw.equals("clips") || modeRaw.equals("clip_launcher_view");
        boolean modeArr = modeRaw.equals("arranger") || modeRaw.equals("arrange") || modeRaw.equals("timeline");
        boolean modeBoth = modeRaw.equals("both") || modeRaw.equals("split");
        if (!modeRaw.isEmpty() && !modeClip && !modeArr && !modeBoth) {
            respond(ex, 400, err("bad_request", "context must be clip_launcher, arranger, or both"));
            return;
        }
        if (modeClip) {
            if (clipReq == null) clipReq = Boolean.TRUE;
            if (timelineReq == null) timelineReq = Boolean.FALSE;
        } else if (modeArr) {
            if (timelineReq == null) timelineReq = Boolean.TRUE;
            if (clipReq == null) clipReq = Boolean.FALSE;
        } else if (modeBoth) {
            if (clipReq == null) clipReq = Boolean.TRUE;
            if (timelineReq == null) timelineReq = Boolean.TRUE;
        }
        final String layoutRaw = str(req, "layout", "").trim().toLowerCase(Locale.ROOT);
        String layoutTarget = "";
        if (layoutRaw.equals("arrange")) layoutTarget = Application.PANEL_LAYOUT_ARRANGE;
        else if (layoutRaw.equals("mix")) layoutTarget = Application.PANEL_LAYOUT_MIX;
        else if (layoutRaw.equals("edit")) layoutTarget = Application.PANEL_LAYOUT_EDIT;
        else if (!layoutRaw.isEmpty()) {
            respond(ex, 400, err("bad_request", "layout must be arrange, mix, or edit"));
            return;
        }
        final boolean hasSlot = has(req, "slot");
        final int slotVal = hasSlot ? integer(req, "slot", -1) : -1;
        if (hasSlot && slotVal < 0) {
            respond(ex, 400, err("bad_request", "slot must be >= 0"));
            return;
        }
        final boolean hasTrackRef = has(req, "trackName") || has(req, "trackIndex") || has(req, "track");
        if (hasSlot && !hasTrackRef) {
            respond(ex, 400, err("bad_request", "trackName or trackIndex is required with slot"));
            return;
        }
        if (!modeClip && !modeArr && !modeBoth && !hasClipFlag && !hasTimelineFlag
                && layoutTarget.isEmpty() && !hasTrackRef && !hasSlot) {
            respond(ex, 400, err("bad_request", "context, a visibility flag, layout, or track/slot focus is required"));
            return;
        }
        final Boolean clipTarget = clipReq;
        final Boolean timelineTarget = timelineReq;
        final String layoutTargetFinal = layoutTarget;
        Resp r = callOnBitwig(p -> {
            try {
                final boolean clipBefore = readClipLauncherVisible();
                final boolean timelineBefore = readTimelineVisible();
                final String layoutBefore = currentPanelLayout();
                int trackIdxOut = -1;
                String trackNameOut = "";
                boolean trackSelectedEditor = false;
                boolean trackSelectedMixer = false;
                boolean slotSelected = false;
                boolean slotShownInEditor = false;
                if (!layoutTargetFinal.isEmpty()) {
                    try {
                        application.setPanelLayout(layoutTargetFinal);
                    } catch (Throwable ignored) {
                        // verified below
                    }
                }
                if (clipTarget != null) {
                    try {
                        arranger.isClipLauncherVisible().set(clipTarget);
                    } catch (Throwable ignored) {
                        // verified below
                    }
                }
                if (timelineTarget != null) {
                    try {
                        arranger.isTimelineVisible().set(timelineTarget);
                    } catch (Throwable ignored) {
                        // verified below
                    }
                }
                if (hasTrackRef) {
                    int trackIdx = resolveTrackIndex(req);
                    if (trackIdx < 0) {
                        p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                        return;
                    }
                    Track target = (Track) trackBank.getItemAt(trackIdx);
                    trackIdxOut = trackIdx;
                    trackNameOut = safeTrackName(target);
                    try {
                        target.selectInEditor();
                        trackSelectedEditor = true;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        target.selectInMixer();
                        trackSelectedMixer = true;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (hasSlot) {
                        ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
                        if (slotVal >= slots.getSizeOfBank()) {
                            p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                            return;
                        }
                        try {
                            slots.select(slotVal);
                            slotSelected = true;
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        try {
                            slots.showInEditor(slotVal);
                            slotShownInEditor = true;
                        } catch (Throwable ignored) {
                            // best effort
                        }
                    }
                }
                final int trackIdxFinal = trackIdxOut;
                final String trackNameFinal = trackNameOut;
                final boolean trackSelEditorFinal = trackSelectedEditor;
                final boolean trackSelMixerFinal = trackSelectedMixer;
                final boolean slotSelectedFinal = slotSelected;
                final boolean slotShownFinal = slotShownInEditor;
                later(p, 120L, () -> {
                    try {
                        boolean clipAfter = readClipLauncherVisible();
                        boolean timelineAfter = readTimelineVisible();
                        String layoutAfter = currentPanelLayout();
                        boolean verified = true;
                        if (clipTarget != null) verified = verified && (clipAfter == clipTarget);
                        if (timelineTarget != null) verified = verified && (timelineAfter == timelineTarget);
                        if (!layoutTargetFinal.isEmpty()) {
                            verified = verified && layoutAfter.equalsIgnoreCase(layoutTargetFinal);
                        }
                        StringBuilder sb = new StringBuilder();
                        sb.append("{\"ok\":true");
                        sb.append(",\"context\":").append(Json.quote(currentViewContext()));
                        sb.append(",\"clipLauncherVisibleBefore\":").append(clipBefore);
                        sb.append(",\"timelineVisibleBefore\":").append(timelineBefore);
                        sb.append(",\"clipLauncherVisible\":").append(clipAfter);
                        sb.append(",\"timelineVisible\":").append(timelineAfter);
                        sb.append(",\"panelLayoutBefore\":").append(Json.quote(layoutBefore));
                        sb.append(",\"panelLayoutAfter\":").append(Json.quote(layoutAfter));
                        sb.append(",\"displayProfile\":").append(Json.quote(currentDisplayProfile()));
                        sb.append(",\"requestedClipLauncherVisible\":")
                                .append(clipTarget == null ? "null" : clipTarget.toString());
                        sb.append(",\"requestedTimelineVisible\":")
                                .append(timelineTarget == null ? "null" : timelineTarget.toString());
                        sb.append(",\"trackSelectedInEditor\":").append(trackSelEditorFinal);
                        sb.append(",\"trackSelectedInMixer\":").append(trackSelMixerFinal);
                        sb.append(",\"slotSelected\":").append(slotSelectedFinal);
                        sb.append(",\"slotShownInEditor\":").append(slotShownFinal);
                        if (trackIdxFinal >= 0) {
                            sb.append(",\"track\":{\"index\":").append(trackIdxFinal)
                                    .append(",\"name\":").append(Json.quote(trackNameFinal)).append('}');
                        }
                        if (hasSlot) {
                            sb.append(",\"slot\":").append(slotVal);
                        }
                        sb.append(",\"verified\":").append(verified);
                        sb.append('}');
                        p.complete(sb.toString());
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/params
    // ------------------------------------------------------------------

    private static final class ParamsResult {
        int padKey = -1;
        int remoteIndex = -1;
        boolean clearedMutes = false;
        boolean clearedSolos = false;
    }

    private String paramsResponse(int trackIdx, String trackName, ParamsResult res, boolean includePad, boolean includeRemote) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"trackIndex\":").append(trackIdx);
        sb.append(",\"trackName\":").append(Json.quote(trackName));
        if (includePad && res.padKey >= 0) {
            Channel pad = absolutePadChannel(res.padKey);
            if (pad != null) {
                sb.append(",\"pad\":").append(padJson(pad, res.padKey));
            }
        }
        if (res.clearedMutes || res.clearedSolos) {
            sb.append(",\"cleared\":{\"mutes\":").append(res.clearedMutes)
                    .append(",\"solos\":").append(res.clearedSolos).append('}');
        }
        if (includeRemote && res.remoteIndex >= 0) {
            sb.append(",\"remote\":{\"pageName\":").append(Json.quote(currentRemotePageName()))
                    .append(",\"pageIndex\":").append(kitRemoteControls.selectedPageIndex().get())
                    .append(",\"pageCount\":").append(kitRemoteControls.pageCount().get())
                    .append(",\"param\":").append(remoteParamJson(res.remoteIndex)).append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    private void handleParams(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPadKey = has(req, "padKey");
        final int padKey = hasPadKey ? integer(req, "padKey", -1) : -1;
        final boolean hasMute = has(req, "mute");
        final boolean muteVal = bool(req, "mute", false);
        final boolean hasSolo = has(req, "solo");
        final boolean soloVal = bool(req, "solo", false);
        final boolean hasVolume = has(req, "volume");
        final double volumeVal = dbl(req, "volume", 0.0);
        final boolean hasPan = has(req, "pan");
        final double panVal = dbl(req, "pan", 0.0);
        final boolean hasPadLabel = has(req, "padLabel");
        final String padLabelVal = str(req, "padLabel", "");
        final boolean hasClearPadMutes = bool(req, "clearPadMutes", false);
        final boolean hasClearPadSolos = bool(req, "clearPadSolos", false);
        final boolean hasParamIndex = has(req, "paramIndex");
        final int paramIndexVal = hasParamIndex ? integer(req, "paramIndex", -1) : -1;
        final String paramName = str(req, "paramName", "");
        final boolean hasValue = has(req, "value");
        final double valueVal = dbl(req, "value", 0.0);
        final boolean hasPageIndex = has(req, "pageIndex");
        final int pageIndexVal = hasPageIndex ? integer(req, "pageIndex", -1) : -1;

        final boolean padTouched = hasPadKey && (hasMute || hasSolo || hasVolume || hasPan || hasPadLabel);
        final boolean remoteTouched = hasParamIndex || !paramName.isEmpty();
        final boolean clearTouched = hasClearPadMutes || hasClearPadSolos;
        if (!padTouched && !remoteTouched && !clearTouched) {
            respond(ex, 400, err("bad_request", "provide padKey + mute/solo/volume/pan/padLabel, clearPadMutes/clearPadSolos, and/or paramIndex/paramName"));
            return;
        }
        if ((hasMute || hasSolo || hasVolume || hasPan || hasPadLabel) && !hasPadKey) {
            respond(ex, 400, err("bad_request", "padKey is required for pad changes"));
            return;
        }
        if (hasPadLabel && padLabelVal.trim().isEmpty()) {
            respond(ex, 400, err("bad_request", "padLabel must be a non-empty string"));
            return;
        }
        if (hasVolume && (volumeVal < 0.0 || volumeVal > 1.0)) {
            respond(ex, 400, err("bad_request", "volume must be normalized 0..1"));
            return;
        }
        if (hasPan && (panVal < -1.0 || panVal > 1.0)) {
            respond(ex, 400, err("bad_request", "pan must be -1..1"));
            return;
        }
        if (remoteTouched && hasValue && (valueVal < 0.0 || valueVal > 1.0)) {
            respond(ex, 400, err("bad_request", "value must be normalized 0..1"));
            return;
        }

        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            String trackName = ((Track) trackBank.getItemAt(trackIdx)).name().get();
            withDrumDevice(trackIdx, p, () -> {
                try {
                    ParamsResult res = new ParamsResult();
                    if (padTouched) {
                        if (padKey < 0 || padKey >= CLIP_GRID_HEIGHT) {
                            p.complete(404, err("pad_not_found", "pad key out of range: " + padKey));
                            return;
                        }
                        Channel pad = absolutePadChannel(padKey);
                        if (pad == null || !pad.exists().get()) {
                            p.complete(404, err("pad_not_found", "no pad at key " + padKey));
                            return;
                        }
                        if (hasMute) pad.mute().set(muteVal);
                        if (hasSolo) pad.solo().set(soloVal);
                        if (hasVolume) pad.volume().value().setImmediately(volumeVal);
                        if (hasPan) pad.pan().value().setImmediately(panVal);
                        if (hasPadLabel) pad.name().set(padLabelVal);
                        res.padKey = padKey;
                    }
                    if (hasClearPadMutes) {
                        kitPadAllBank.clearMutedPads();
                        res.clearedMutes = true;
                    }
                    if (hasClearPadSolos) {
                        kitPadAllBank.clearSoloedPads();
                        res.clearedSolos = true;
                    }
                    if (remoteTouched) {
                        if (hasPageIndex) {
                            int pc = kitRemoteControls.pageCount().get();
                            if (pageIndexVal < 0 || pageIndexVal >= pc) {
                                p.complete(404, err("page_not_found", "pageIndex must be 0.." + (pc - 1)));
                                return;
                            }
                            if (kitRemoteControls.selectedPageIndex().get() != pageIndexVal) {
                                kitRemoteControls.selectedPageIndex().set(pageIndexVal);
                            }
                        }
                        later(p, 180L, () -> {
                            try {
                                int count = kitRemoteControls.getParameterCount();
                                int idx = -1;
                                if (hasParamIndex) {
                                    if (paramIndexVal < 0 || paramIndexVal >= count) {
                                        p.complete(404, err("param_not_found", "paramIndex must be 0.." + (count - 1)));
                                        return;
                                    }
                                    idx = paramIndexVal;
                                } else {
                                    for (int i = 0; i < count; i++) {
                                        RemoteControl rc = kitRemoteControls.getParameter(i);
                                        if (rc.name().get().equalsIgnoreCase(paramName)) {
                                            idx = i;
                                            break;
                                        }
                                    }
                                    if (idx < 0) {
                                        p.complete(404, err("param_not_found", "no remote control named '" + paramName + "' on current page"));
                                        return;
                                    }
                                }
                                if (hasValue) {
                                    kitRemoteControls.getParameter(idx).value().setImmediately(valueVal);
                                }
                                res.remoteIndex = idx;
                                later(p, 200L, () -> p.complete(paramsResponse(trackIdx, trackName, res, padTouched, true)));
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        });
                    } else {
                        later(p, 200L, () -> p.complete(paramsResponse(trackIdx, trackName, res, true, false)));
                    }
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/scene (launch_scene)
    // ------------------------------------------------------------------

    private String safeSceneName(Scene scene) {
        try {
            String n = scene.name().get();
            return n == null ? "" : n;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void handleScene(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasIndex = has(req, "sceneIndex");
        final String nameRaw = str(req, "sceneName", "");
        final boolean hasName = nameRaw != null && !nameRaw.trim().isEmpty();
        if (!hasIndex && !hasName) {
            respond(ex, 400, err("bad_request", "sceneIndex or sceneName is required"));
            return;
        }
        final int indexVal = hasIndex ? integer(req, "sceneIndex", -1) : -1;
        final String nameVal = hasName ? nameRaw.trim() : "";
        final boolean focusLauncher = bool(req, "focusLauncher", true);
        Resp r = callOnBitwig(p -> {
            int resolvedIndex = -1;
            String resolvedName = "";
            if (hasIndex) {
                if (indexVal < 0 || indexVal >= sceneBank.getSizeOfBank()) {
                    p.complete(404, err("scene_not_found", "sceneIndex out of range: " + indexVal));
                    return;
                }
                Scene sc = sceneBank.getScene(indexVal);
                if (!sc.exists().get()) {
                    p.complete(404, err("scene_not_found", "no scene at index " + indexVal));
                    return;
                }
                resolvedIndex = indexVal;
                resolvedName = safeSceneName(sc);
            }
            if (hasName) {
                List<Integer> exact = new ArrayList<>();
                List<Integer> partial = new ArrayList<>();
                int n = sceneBank.getSizeOfBank();
                for (int i = 0; i < n; i++) {
                    Scene sc = sceneBank.getScene(i);
                    if (!sc.exists().get()) continue;
                    String sn = safeSceneName(sc);
                    if (sn.equalsIgnoreCase(nameVal)) {
                        exact.add(i);
                    } else if (!sn.isEmpty() && sn.toLowerCase().contains(nameVal.toLowerCase())) {
                        partial.add(i);
                    }
                }
                List<Integer> hits = !exact.isEmpty() ? exact : partial;
                if (hits.isEmpty()) {
                    p.complete(404, err("scene_not_found", "no scene named '" + nameVal + "'"));
                    return;
                }
                if (hits.size() > 1) {
                    p.complete(400, err("ambiguous_scene", "scene name '" + nameVal + "' is ambiguous"));
                    return;
                }
                int nameIdx = hits.get(0);
                if (resolvedIndex >= 0 && nameIdx != resolvedIndex) {
                    p.complete(400, err("bad_request", "sceneIndex and sceneName resolve to different scenes"));
                    return;
                }
                resolvedIndex = nameIdx;
                resolvedName = safeSceneName(sceneBank.getScene(nameIdx));
            }
            final int idx = resolvedIndex;
            final String sceneName = resolvedName;
            sceneBank.launchScene(idx);
            // Pick a representative occupied clip in the launched scene to focus in the
            // Clip Launcher / detail editor (prefer a slot that is actually playing).
            Track foundTrack = null;
            ClipLauncherSlotBank foundSlots = null;
            int foundTrackIdx = -1;
            int foundSlot = -1;
            if (focusLauncher) {
                for (int t = 0; t < trackBank.getSizeOfBank(); t++) {
                    Track tr = (Track) trackBank.getItemAt(t);
                    if (!tr.exists().get()) continue;
                    ClipLauncherSlotBank sl = tr.clipLauncherSlotBank();
                    if (idx < 0 || idx >= sl.getSizeOfBank()) continue;
                    ClipLauncherSlot sc = (ClipLauncherSlot) sl.getItemAt(idx);
                    if (!sc.hasContent().get()) continue;
                    foundTrack = tr;
                    foundSlots = sl;
                    foundTrackIdx = t;
                    foundSlot = idx;
                    if (sc.isPlaying().get()) break;
                }
            }
            final Track sceneFocusTrack = foundTrack;
            final ClipLauncherSlotBank sceneFocusSlots = foundSlots;
            final int sceneFocusTrackIdx = foundTrackIdx;
            final int sceneFocusSlot = foundSlot;
            final ClipFocusState sceneFocus = focusLauncher
                    ? focusClipLauncherUi(sceneFocusTrack, sceneFocusSlots, sceneFocusSlot, true)
                    : null;
            later(p, 200L, () -> {
                ClipFocusState focus = sceneFocus;
                refreshClipFocusState(sceneFocusSlots, sceneFocusSlot, focus);
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":true");
                sb.append(",\"sceneIndex\":").append(idx);
                sb.append(",\"sceneName\":").append(Json.quote(sceneName));
                sb.append(",\"launched\":true");
                if (focus != null) {
                    sb.append(clipFocusJson(focus));
                    sb.append(",\"focusedSlot\":").append(sceneFocusSlot);
                    if (sceneFocusTrack != null) {
                        sb.append(",\"focusedTrack\":{\"index\":").append(sceneFocusTrackIdx)
                                .append(",\"name\":").append(Json.quote(safeTrackName(sceneFocusTrack)))
                                .append(',');
                        boolean playing = false;
                        try {
                            ClipLauncherSlot fs = (ClipLauncherSlot) sceneFocusSlots.getItemAt(sceneFocusSlot);
                            playing = fs.isPlaying().get();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        sb.append("\"slotPlaying\":").append(playing).append('}');
                    }
                } else {
                    sb.append(",\"focusLauncher\":false");
                    sb.append(viewVisibilityJson());
                }
                sb.append(",\"transport\":").append(transportStateJson());
                sb.append('}');
                p.complete(sb.toString());
            });
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // Generic track selection + devices (/v1/devices, /v1/device/param)
    // ------------------------------------------------------------------

    private static final class ResolvedTrack {
        int index = -1;
        int status = 200;
        String errorCode = null;
        String errorMessage = null;
    }

    private ResolvedTrack resolveTrackOrSelected(Map<String, Object> req) {
        ResolvedTrack r = new ResolvedTrack();
        boolean hasIndex = has(req, "trackIndex") || has(req, "track");
        String name = str(req, "trackName", "");
        if (hasIndex || (name != null && !name.isEmpty())) {
            int idx = resolveTrackIndex(req);
            if (idx < 0) {
                r.status = 404;
                r.errorCode = "track_not_found";
                r.errorMessage = "trackName or trackIndex not found";
                return r;
            }
            r.index = idx;
            return r;
        }
        if (selectedTrack != null && selectedTrack.exists().get()) {
            int pos = -1;
            try {
                pos = selectedTrack.position().get();
            } catch (Throwable ignored) {
                // fallback by name below
            }
            if (pos >= 0 && pos < TRACK_BANK_SIZE) {
                Track t = (Track) trackBank.getItemAt(pos);
                if (t.exists().get()) {
                    r.index = pos;
                    return r;
                }
            }
            String sname = "";
            try {
                String n = selectedTrack.name().get();
                sname = n == null ? "" : n;
            } catch (Throwable ignored) {
                // no name
            }
            if (!sname.isEmpty()) {
                int idx = resolveTrackIndexByName(sname);
                if (idx >= 0) {
                    r.index = idx;
                    return r;
                }
            }
        }
        r.status = 409;
        r.errorCode = "precondition_failed";
        r.errorMessage = "no selected track";
        return r;
    }

    private static final class ParamInfo {
        int index;
        String name = "";
        double value;
        String displayed = "";
        int pageIndex = -1;
    }

    private static final class DeviceInfo {
        int index;
        String name = "";
        String type = "";
        String category = "";
        boolean enabled;
        boolean bypassed;
        boolean hasDrumPads;
        List<ParamInfo> parameters = new ArrayList<>();
    }

    private String safeDevName(Device dev) {
        try {
            String n = dev.name().get();
            return n == null ? "" : n;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String deviceTypeString(Device dev) {
        try {
            String t = dev.deviceType().get();
            return t == null ? "" : t;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String deviceCategory(Device dev, String type) {
        try {
            if (dev.hasDrumPads().get()) return "drum";
        } catch (Throwable ignored) {
            // best effort
        }
        String tl = type == null ? "" : type.toLowerCase();
        if (tl.contains("instrument")) return "instrument";
        if (tl.contains("audio") || tl.contains("effect")) return "effect";
        if (tl.contains("container") || tl.contains("layer")) return "container";
        return "";
    }

    private List<DeviceInfo> readTrackDevices(int trackIdx) {
        List<DeviceInfo> out = new ArrayList<>();
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null) return out;
        for (int d = 0; d < db.getSizeOfBank(); d++) {
            Device dev = (Device) db.getItemAt(d);
            try {
                if (!dev.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            DeviceInfo info = new DeviceInfo();
            info.index = d;
            info.name = safeDevName(dev);
            info.type = deviceTypeString(dev);
            info.category = deviceCategory(dev, info.type);
            try {
                info.enabled = dev.isEnabled().get();
            } catch (Throwable ignored) {
                info.enabled = false;
            }
            info.bypassed = !info.enabled;
            try {
                info.hasDrumPads = dev.hasDrumPads().get();
            } catch (Throwable ignored) {
                info.hasDrumPads = false;
            }
            out.add(info);
        }
        return out;
    }

    private String devicesResponse(int trackIdx, List<DeviceInfo> infos, boolean includeParams) {
        String trackName = "";
        try {
            trackName = ((Track) trackBank.getItemAt(trackIdx)).name().get();
        } catch (Throwable ignored) {
            // best effort
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"trackIndex\":").append(trackIdx);
        sb.append(",\"trackName\":").append(Json.quote(trackName == null ? "" : trackName));
        sb.append(",\"count\":").append(infos.size());
        sb.append(",\"devices\":[");
        for (int i = 0; i < infos.size(); i++) {
            DeviceInfo d = infos.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"index\":").append(d.index);
            sb.append(",\"name\":").append(Json.quote(d.name));
            sb.append(",\"type\":").append(Json.quote(d.type));
            sb.append(",\"category\":").append(Json.quote(d.category));
            sb.append(",\"enabled\":").append(d.enabled);
            sb.append(",\"bypassed\":").append(d.bypassed);
            sb.append(",\"hasDrumPads\":").append(d.hasDrumPads);
            if (includeParams) {
                sb.append(",\"parameters\":[");
                for (int j = 0; j < d.parameters.size(); j++) {
                    ParamInfo p = d.parameters.get(j);
                    if (j > 0) sb.append(',');
                    sb.append("{\"index\":").append(p.index);
                    sb.append(",\"name\":").append(Json.quote(p.name));
                    sb.append(",\"value\":").append(fmt(p.value));
                    sb.append(",\"displayed\":").append(Json.quote(p.displayed));
                    if (p.pageIndex >= 0) sb.append(",\"pageIndex\":").append(p.pageIndex);
                    sb.append('}');
                }
                sb.append(']');
            }
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private List<ParamInfo> readRemoteParameters() {
        List<ParamInfo> params = new ArrayList<>();
        int pageIndex = -1;
        try {
            pageIndex = devRemoteControls.selectedPageIndex().get();
        } catch (Throwable ignored) {
            // best effort
        }
        int count = 0;
        try {
            count = devRemoteControls.getParameterCount();
        } catch (Throwable ignored) {
            // best effort
        }
        for (int i = 0; i < count; i++) {
            RemoteControl rc = devRemoteControls.getParameter(i);
            boolean exists = false;
            try {
                exists = rc.exists().get();
            } catch (Throwable ignored) {
                // treat as absent
            }
            if (!exists) continue;
            ParamInfo p = new ParamInfo();
            p.index = i;
            try {
                String n = rc.name().get();
                p.name = n == null ? "" : n;
            } catch (Throwable ignored) {
                p.name = "";
            }
            try {
                p.value = rc.value().get();
            } catch (Throwable ignored) {
                p.value = 0.0;
            }
            try {
                String d = rc.displayedValue().get();
                p.displayed = d == null ? "" : d;
            } catch (Throwable ignored) {
                p.displayed = "";
            }
            p.pageIndex = pageIndex;
            params.add(p);
        }
        return params;
    }

    private void collectDeviceParams(Pending p, int trackIdx, List<DeviceInfo> infos, int pos) {
        if (pos >= infos.size()) {
            p.complete(devicesResponse(trackIdx, infos, true));
            return;
        }
        DeviceInfo info = infos.get(pos);
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null) {
            info.parameters = new ArrayList<>();
            collectDeviceParams(p, trackIdx, infos, pos + 1);
            return;
        }
        Device dev;
        try {
            dev = (Device) db.getItemAt(info.index);
        } catch (Throwable t) {
            p.fail(t);
            return;
        }
        devDevice.selectDevice(dev);
        long deadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
        poll(p, deadline,
                () -> {
                    if (!devDevice.exists().get()) return false;
                    return info.name.equals(safeDevName(devDevice));
                },
                30L,
                () -> later(p, 140L, () -> {
                    try {
                        info.parameters = readRemoteParameters();
                        collectDeviceParams(p, trackIdx, infos, pos + 1);
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                }),
                () -> p.complete(504, err("timeout", "timed out focusing device '" + info.name + "' for parameters")));
    }

    private void handleDevices(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean includeParams = bool(req, "includeParameters", false);
        Resp r = callOnBitwig(p -> {
            ResolvedTrack rt = resolveTrackOrSelected(req);
            if (rt.index < 0) {
                p.complete(rt.status, err(rt.errorCode, rt.errorMessage));
                return;
            }
            final int trackIdx = rt.index;
            final List<DeviceInfo> infos = readTrackDevices(trackIdx);
            if (!includeParams || infos.isEmpty()) {
                p.complete(devicesResponse(trackIdx, infos, includeParams));
                return;
            }
            Track target = (Track) trackBank.getItemAt(trackIdx);
            final String trackName;
            try {
                String tn = target.name().get();
                trackName = tn == null ? "" : tn;
            } catch (Throwable t) {
                p.fail(t);
                return;
            }
            devTrack.selectChannel(target);
            long deadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
            poll(p, deadline,
                    () -> trackName.equals(devTrack.name().get()),
                    30L,
                    () -> later(p, 180L, () -> collectDeviceParams(p, trackIdx, infos, 0)),
                    () -> p.complete(504, err("timeout", "timed out selecting track for device parameters")));
        }, 30000L);
        respond(ex, r.status, r.body);
    }

    private static final class ResolvedDevice {
        int index = -1;
        Device device;
        int status = 200;
        String errorCode = null;
        String errorMessage = null;
    }

    private ResolvedDevice resolveDeviceInTrack(int trackIdx, boolean hasIndex, int idx, String name) {
        ResolvedDevice r = new ResolvedDevice();
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null) {
            r.status = 409;
            r.errorCode = "precondition_failed";
            r.errorMessage = "track has no device bank";
            return r;
        }
        if (hasIndex) {
            if (idx < 0 || idx >= db.getSizeOfBank()) {
                r.status = 404;
                r.errorCode = "device_not_found";
                r.errorMessage = "deviceIndex out of range: " + idx;
                return r;
            }
            Device d = (Device) db.getItemAt(idx);
            try {
                if (!d.exists().get()) {
                    r.status = 404;
                    r.errorCode = "device_not_found";
                    r.errorMessage = "no device at index " + idx;
                    return r;
                }
            } catch (Throwable t) {
                r.status = 404;
                r.errorCode = "device_not_found";
                r.errorMessage = "no device at index " + idx;
                return r;
            }
            r.index = idx;
            r.device = d;
            return r;
        }
        if (name != null && !name.trim().isEmpty()) {
            String wanted = name.trim();
            List<Integer> exact = new ArrayList<>();
            List<Integer> partial = new ArrayList<>();
            int n = db.getSizeOfBank();
            for (int i = 0; i < n; i++) {
                Device d = (Device) db.getItemAt(i);
                try {
                    if (!d.exists().get()) continue;
                } catch (Throwable ignored) {
                    continue;
                }
                String dn = safeDevName(d);
                if (dn.equalsIgnoreCase(wanted)) {
                    exact.add(i);
                } else if (!dn.isEmpty() && dn.toLowerCase().contains(wanted.toLowerCase())) {
                    partial.add(i);
                }
            }
            List<Integer> hits = !exact.isEmpty() ? exact : partial;
            if (hits.isEmpty()) {
                r.status = 404;
                r.errorCode = "device_not_found";
                r.errorMessage = "no device named '" + name + "'";
                return r;
            }
            if (hits.size() > 1) {
                r.status = 400;
                r.errorCode = "ambiguous_device";
                r.errorMessage = "device name '" + name + "' is ambiguous";
                return r;
            }
            int di = hits.get(0);
            r.index = di;
            r.device = (Device) db.getItemAt(di);
            return r;
        }
        return r;
    }

    private int findDeviceIndexByName(int trackIdx, String name) {
        DeviceBank db = trackDeviceBanks[trackIdx];
        if (db == null || name == null || name.isEmpty()) return -1;
        for (int i = 0; i < db.getSizeOfBank(); i++) {
            Device d = (Device) db.getItemAt(i);
            try {
                if (d.exists().get() && name.equals(safeDevName(d))) return i;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return -1;
    }

    private void applyDeviceParam(Pending p, int trackIdx, String trackName, int deviceIdx, Device device,
                                  double value, boolean hasExpected, double expected,
                                  boolean hasParamIndex, int paramIndexVal, String paramNameVal,
                                  boolean hasPageIndex, int pageIndexVal) {
        try {
            if (hasPageIndex) {
                int pageCount = 1;
                try {
                    pageCount = devRemoteControls.pageCount().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                if (pageIndexVal < 0 || pageIndexVal >= pageCount) {
                    p.complete(404, err("page_not_found", "pageIndex must be 0.." + (pageCount - 1)));
                    return;
                }
                int currentPage = -1;
                try {
                    currentPage = devRemoteControls.selectedPageIndex().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                if (currentPage != pageIndexVal) {
                    devRemoteControls.selectedPageIndex().set(pageIndexVal);
                }
            }
            later(p, hasPageIndex ? 220L : 80L, () -> {
                try {
                    List<ParamInfo> params = readRemoteParameters();
                    int paramIdx = -1;
                    if (hasParamIndex) {
                        int count = devRemoteControls.getParameterCount();
                        if (paramIndexVal < 0 || paramIndexVal >= count) {
                            p.complete(404, err("param_not_found", "paramIndex must be 0.." + (count - 1)));
                            return;
                        }
                        boolean exists = false;
                        try {
                            exists = devRemoteControls.getParameter(paramIndexVal).exists().get();
                        } catch (Throwable ignored) {
                            // treat as absent
                        }
                        if (!exists) {
                            p.complete(404, err("param_not_found", "no parameter at index " + paramIndexVal));
                            return;
                        }
                        paramIdx = paramIndexVal;
                    } else {
                        String wanted = paramNameVal.trim();
                        List<Integer> exact = new ArrayList<>();
                        List<Integer> partial = new ArrayList<>();
                        for (ParamInfo pi : params) {
                            String pn = pi.name == null ? "" : pi.name;
                            if (pn.equalsIgnoreCase(wanted)) {
                                exact.add(pi.index);
                            } else if (!pn.isEmpty() && pn.toLowerCase().contains(wanted.toLowerCase())) {
                                partial.add(pi.index);
                            }
                        }
                        List<Integer> hits = !exact.isEmpty() ? exact : partial;
                        if (hits.isEmpty()) {
                            p.complete(404, err("param_not_found", "no parameter named '" + paramNameVal + "' on the active remote-control page"));
                            return;
                        }
                        if (hits.size() > 1) {
                            p.complete(400, err("ambiguous_param", "parameter name '" + paramNameVal + "' is ambiguous"));
                            return;
                        }
                        paramIdx = hits.get(0);
                    }
                    RemoteControl rc = devRemoteControls.getParameter(paramIdx);
                    double current = 0.0;
                    try {
                        current = rc.value().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (hasExpected && Math.abs(current - expected) > 1e-4) {
                        p.complete(409, err("precondition_failed",
                                "expected_current " + expected + " does not match observed " + current));
                        return;
                    }
                    rc.value().setImmediately(value);
                    final int idxFinal = paramIdx;
                    later(p, 180L, () -> {
                        try {
                            RemoteControl r2 = devRemoteControls.getParameter(idxFinal);
                            double observed = value;
                            boolean observedOk = false;
                            try {
                                observed = r2.value().get();
                                observedOk = true;
                            } catch (Throwable ignored) {
                                // unknown
                            }
                            String displayed = "";
                            try {
                                String d = r2.displayedValue().get();
                                displayed = d == null ? "" : d;
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            String pname = "";
                            try {
                                String n = r2.name().get();
                                pname = n == null ? "" : n;
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            int pageIdx = -1;
                            try {
                                pageIdx = devRemoteControls.selectedPageIndex().get();
                            } catch (Throwable ignored) {
                                // best effort
                            }
                            boolean verified = observedOk && Math.abs(observed - value) <= 1e-3;
                            StringBuilder sb = new StringBuilder();
                            sb.append("{\"ok\":true");
                            sb.append(",\"trackIndex\":").append(trackIdx);
                            sb.append(",\"trackName\":").append(Json.quote(trackName == null ? "" : trackName));
                            sb.append(",\"deviceIndex\":").append(deviceIdx);
                            sb.append(",\"deviceName\":").append(Json.quote(safeDevName(device)));
                            sb.append(",\"paramIndex\":").append(idxFinal);
                            sb.append(",\"paramName\":").append(Json.quote(pname));
                            sb.append(",\"pageIndex\":").append(pageIdx);
                            sb.append(",\"value\":").append(fmt(observed));
                            sb.append(",\"displayed\":").append(Json.quote(displayed));
                            sb.append(",\"verified\":").append(verified);
                            sb.append('}');
                            p.complete(sb.toString());
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    });
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private void handleDeviceParam(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasValue = has(req, "value");
        final double value = hasValue ? dbl(req, "value", Double.NaN) : Double.NaN;
        if (!hasValue || !Double.isFinite(value) || value < 0.0 || value > 1.0) {
            respond(ex, 400, err("bad_request", "value must be a normalized number 0..1"));
            return;
        }
        final boolean hasExpected = has(req, "expectedCurrent");
        final double expected = hasExpected ? dbl(req, "expectedCurrent", Double.NaN) : Double.NaN;
        if (hasExpected && (!Double.isFinite(expected) || expected < 0.0 || expected > 1.0)) {
            respond(ex, 400, err("bad_request", "expectedCurrent must be a normalized number 0..1"));
            return;
        }
        final boolean hasDeviceIndex = has(req, "deviceIndex");
        final int deviceIndexVal = hasDeviceIndex ? integer(req, "deviceIndex", -1) : -1;
        if (hasDeviceIndex && deviceIndexVal < 0) {
            respond(ex, 400, err("bad_request", "deviceIndex must be >= 0"));
            return;
        }
        final String deviceNameVal = str(req, "deviceName", "");
        final boolean hasParamIndex = has(req, "paramIndex");
        final int paramIndexVal = hasParamIndex ? integer(req, "paramIndex", -1) : -1;
        if (hasParamIndex && paramIndexVal < 0) {
            respond(ex, 400, err("bad_request", "paramIndex must be >= 0"));
            return;
        }
        final String paramNameVal = str(req, "paramName", "");
        if (!hasParamIndex && (paramNameVal == null || paramNameVal.trim().isEmpty())) {
            respond(ex, 400, err("bad_request", "paramIndex or paramName is required"));
            return;
        }
        final boolean hasPageIndex = has(req, "pageIndex");
        final int pageIndexVal = hasPageIndex ? integer(req, "pageIndex", -1) : -1;
        if (hasPageIndex && pageIndexVal < 0) {
            respond(ex, 400, err("bad_request", "pageIndex must be >= 0"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            ResolvedTrack rt = resolveTrackOrSelected(req);
            if (rt.index < 0) {
                p.complete(rt.status, err(rt.errorCode, rt.errorMessage));
                return;
            }
            final int trackIdx = rt.index;
            final ResolvedDevice rd = resolveDeviceInTrack(trackIdx, hasDeviceIndex, deviceIndexVal, deviceNameVal);
            if (rd.status >= 400) {
                p.complete(rd.status, err(rd.errorCode, rd.errorMessage));
                return;
            }
            Track target = (Track) trackBank.getItemAt(trackIdx);
            final String trackName;
            try {
                String tn = target.name().get();
                trackName = tn == null ? "" : tn;
            } catch (Throwable t) {
                p.fail(t);
                return;
            }
            devTrack.selectChannel(target);
            long deadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
            poll(p, deadline,
                    () -> trackName.equals(devTrack.name().get()),
                    30L,
                    () -> later(p, 180L, () -> {
                        try {
                            int resolvedDeviceIdx = rd.index;
                            Device resolvedDevice = rd.device;
                            if (resolvedDeviceIdx < 0) {
                                if (!devDevice.exists().get()) {
                                    p.complete(409, err("precondition_failed", "no selected device on track '" + trackName + "'"));
                                    return;
                                }
                                resolvedDeviceIdx = findDeviceIndexByName(trackIdx, safeDevName(devDevice));
                                if (resolvedDeviceIdx < 0) {
                                    p.complete(409, err("precondition_failed", "no selected device on track '" + trackName + "'"));
                                    return;
                                }
                                resolvedDevice = (Device) trackDeviceBanks[trackIdx].getItemAt(resolvedDeviceIdx);
                                if (resolvedDevice == null || !resolvedDevice.exists().get()) {
                                    p.complete(409, err("precondition_failed", "no selected device on track '" + trackName + "'"));
                                    return;
                                }
                            }
                            final int finalDeviceIdx = resolvedDeviceIdx;
                            final Device finalDevice = resolvedDevice;
                            devDevice.selectDevice(finalDevice);
                            long d2 = System.currentTimeMillis() + FOCUS_PHASE_MS;
                            poll(p, d2,
                                    () -> {
                                        if (!devDevice.exists().get()) return false;
                                        return safeDevName(finalDevice).equals(safeDevName(devDevice));
                                    },
                                    30L,
                                    () -> later(p, 160L, () -> applyDeviceParam(
                                            p, trackIdx, trackName, finalDeviceIdx, finalDevice,
                                            value, hasExpected, expected,
                                            hasParamIndex, paramIndexVal, paramNameVal,
                                            hasPageIndex, pageIndexVal)),
                                    () -> p.complete(504, err("timeout", "timed out focusing device for parameter set")));
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    }),
                    () -> p.complete(504, err("timeout", "timed out selecting track for parameter set")));
        }, 25000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET / POST /v1/clip/grid
    // ------------------------------------------------------------------

    private void handleGrid(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            handleGridGet(ex);
        } else if ("POST".equalsIgnoreCase(method)) {
            handleGridPost(ex);
        } else {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
        }
    }

    private void handleGridGet(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            respond(ex, 400, err("bad_request", "slot is required"));
            return;
        }
        final double stepSize = dbl(req, "stepSize", DEFAULT_STEP_SIZE);
        if (!(stepSize > 0.0) || !Double.isFinite(stepSize)) {
            respond(ex, 400, err("bad_request", "stepSize must be > 0"));
            return;
        }
        final int stepsParam = integer(req, "steps", -1);
        int kMin = integer(req, "keyMin", 0);
        int kMax = integer(req, "keyMax", CLIP_GRID_HEIGHT - 1);
        if (kMin < 0) kMin = 0;
        if (kMax > CLIP_GRID_HEIGHT - 1) kMax = CLIP_GRID_HEIGHT - 1;
        if (kMax < kMin) {
            respond(ex, 400, err("bad_request", "keyMax must be >= keyMin"));
            return;
        }
        final int keyMin = kMin;
        final int keyMax = kMax;
        final int channel = integer(req, "channel", 0);
        if (channel < 0 || channel > 15) {
            respond(ex, 400, err("bad_request", "channel must be 0..15"));
            return;
        }

        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            withClip(trackIdx, slotIndex, false, 0, p, (trackName, slot, clipExisted) -> {
                if (!clipExisted) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("{\"ok\":true,\"trackIndex\":").append(trackIdx);
                    sb.append(",\"trackName\":").append(Json.quote(trackName));
                    sb.append(",\"slot\":").append(slotIndex);
                    sb.append(",\"exists\":false,\"name\":\"\",\"noteCount\":0,\"notes\":[]}");
                    p.complete(sb.toString());
                    return;
                }
                cursorClip.setStepSize(stepSize);
                cursorClip.scrollToKey(0);
                cursorClip.scrollToStep(0);
                later(p, 120L, () -> {
                    try {
                        double loopStart = cursorClip.getLoopStart().get();
                        double loopLength = cursorClip.getLoopLength().get();
                        double playStart = cursorClip.getPlayStart().get();
                        double playStop = cursorClip.getPlayStop().get();
                        boolean loopEnabled = cursorClip.isLoopEnabled().get();
                        int scanSteps = stepsParam > 0
                                ? stepsParam
                                : (loopLength > 0.0 ? (int) Math.round(loopLength / stepSize) : 16);
                        if (scanSteps <= 0) scanSteps = 16;
                        if (scanSteps > MAX_SCAN_STEPS) scanSteps = MAX_SCAN_STEPS;

                        List<String> notes = new ArrayList<>();
                        int xEnd = Math.min(scanSteps, CLIP_GRID_WIDTH);
                        for (int x = 0; x < xEnd; x++) {
                            for (int y = keyMin; y <= keyMax; y++) {
                                NoteStep s = cursorClip.getStep(channel, x, y);
                                if (s == null) continue;
                                if (s.state() == null || !"NoteOn".equals(s.state().name())) continue;
                                StringBuilder nb = new StringBuilder();
                                nb.append("{\"x\":").append(x)
                                        .append(",\"y\":").append(y)
                                        .append(",\"velocity\":").append(fmt(s.velocity()))
                                        .append(",\"duration\":").append(fmt(s.duration()));
                                if (s.isChanceEnabled()) {
                                    nb.append(",\"chance\":").append(fmt(s.chance()));
                                } else {
                                    nb.append(",\"chance\":null");
                                }
                                if (s.isRepeatEnabled()) {
                                    nb.append(",\"repeat\":").append(s.repeatCount());
                                } else {
                                    nb.append(",\"repeat\":null");
                                }
                                if (s.isRecurrenceEnabled()) {
                                    nb.append(",\"recurrence\":{\"length\":").append(s.recurrenceLength())
                                            .append(",\"mask\":").append(s.recurrenceMask()).append('}');
                                } else {
                                    nb.append(",\"recurrence\":null");
                                }
                                if (s.isOccurrenceEnabled()) {
                                    nb.append(",\"occurrence\":").append(Json.quote(String.valueOf(s.occurrence())));
                                } else {
                                    nb.append(",\"occurrence\":null");
                                }
                                nb.append(",\"muted\":").append(s.isMuted()).append('}');
                                notes.add(nb.toString());
                            }
                        }
                        StringBuilder sb = new StringBuilder();
                        sb.append("{\"ok\":true");
                        sb.append(",\"trackIndex\":").append(trackIdx);
                        sb.append(",\"trackName\":").append(Json.quote(trackName));
                        sb.append(",\"slot\":").append(slotIndex);
                        sb.append(",\"exists\":true");
                        sb.append(",\"name\":").append(Json.quote(safeSlotName(slot)));
                        sb.append(",\"loopStart\":").append(fmt(loopStart));
                        sb.append(",\"loopLength\":").append(fmt(loopLength));
                        sb.append(",\"playStart\":").append(fmt(playStart));
                        sb.append(",\"playStop\":").append(fmt(playStop));
                        sb.append(",\"loopEnabled\":").append(loopEnabled);
                        sb.append(",\"stepSize\":").append(fmt(stepSize));
                        sb.append(",\"keyMin\":").append(keyMin);
                        sb.append(",\"keyMax\":").append(keyMax);
                        sb.append(",\"noteCount\":").append(notes.size());
                        sb.append(",\"notes\":[").append(String.join(",", notes)).append("]}");
                        p.complete(sb.toString());
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            });
        }, 20000L);
        respond(ex, r.status, r.body);
    }

    private static final class GridNoteSpec {
        int x;
        int y;
        int channel;
        double velocity;
        double duration;
        boolean hasChance;
        double chance;
        boolean hasRepeat;
        int repeatCount;
        boolean hasRecurrence;
        int recurrenceLength;
        int recurrenceMask;
        String occurrence;
        boolean muted;
    }

    private static List<GridNoteSpec> parseGridNotes(List<Object> list, double stepSize) {
        List<GridNoteSpec> specs = new ArrayList<>();
        int idx = 0;
        for (Object o : list) {
            Map<String, Object> nm = MiniJson.asObject(o);
            GridNoteSpec s = new GridNoteSpec();
            if (!has(nm, "x") && !has(nm, "step")) {
                throw new IllegalArgumentException("notes[" + idx + "].x is required");
            }
            s.x = has(nm, "x") ? integer(nm, "x", 0) : integer(nm, "step", 0);
            if (s.x < 0 || s.x >= CLIP_GRID_WIDTH) {
                throw new IllegalArgumentException("notes[" + idx + "].x out of range");
            }
            if (!has(nm, "y") && !has(nm, "key")) {
                throw new IllegalArgumentException("notes[" + idx + "].y (or key) is required");
            }
            s.y = has(nm, "y") ? integer(nm, "y", 0) : integer(nm, "key", 0);
            if (s.y < 0 || s.y >= CLIP_GRID_HEIGHT) {
                throw new IllegalArgumentException("notes[" + idx + "].y out of range 0..127");
            }
            s.channel = integer(nm, "channel", 0);
            if (s.channel < 0 || s.channel > 15) {
                throw new IllegalArgumentException("notes[" + idx + "].channel must be 0..15");
            }
            double v = dbl(nm, "velocity", 0.8);
            if (v > 1.0 && v <= 127.0) v = v / 127.0;
            s.velocity = clamp01(v);
            s.duration = dbl(nm, "duration", 0.25);
            if (!(s.duration > 0.0)) s.duration = stepSize;
            if (has(nm, "chance")) {
                s.hasChance = true;
                s.chance = clamp01(dbl(nm, "chance", 1.0));
            }
            if (has(nm, "repeatCount") || has(nm, "repeat")) {
                s.hasRepeat = true;
                s.repeatCount = has(nm, "repeatCount") ? integer(nm, "repeatCount", 0) : integer(nm, "repeat", 0);
                if (s.repeatCount < 0) throw new IllegalArgumentException("notes[" + idx + "].repeat must be >= 0");
            }
            if (has(nm, "recurrenceLength") || has(nm, "recurrenceMask")) {
                s.hasRecurrence = true;
                s.recurrenceLength = integer(nm, "recurrenceLength", 1);
                s.recurrenceMask = integer(nm, "recurrenceMask", 1);
                if (s.recurrenceLength < 1) throw new IllegalArgumentException("recurrenceLength must be >= 1");
            }
            if (has(nm, "occurrence")) {
                String occ = str(nm, "occurrence", "ALWAYS").toUpperCase();
                try {
                    NoteOccurrence.valueOf(occ);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("invalid occurrence: " + occ);
                }
                s.occurrence = occ;
            }
            s.muted = bool(nm, "muted", false);
            specs.add(s);
            idx++;
        }
        return specs;
    }

    private void handleGridPost(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            respond(ex, 400, err("bad_request", "slot is required"));
            return;
        }
        final double stepSize = dbl(req, "stepSize", DEFAULT_STEP_SIZE);
        if (!(stepSize > 0.0) || !Double.isFinite(stepSize)) {
            respond(ex, 400, err("bad_request", "stepSize must be > 0"));
            return;
        }
        final boolean overwrite = bool(req, "overwrite", false);
        final boolean focusLauncher = bool(req, "focusLauncher", true);
        final String mode = str(req, "mode", "replace").toLowerCase();
        final String clipName = str(req, "name", "");
        if (!mode.equals("replace") && !mode.equals("merge")) {
            respond(ex, 400, err("bad_request", "mode must be replace or merge"));
            return;
        }
        Object notesObj = req.get("notes");
        if (!(notesObj instanceof List<?>)) {
            respond(ex, 400, err("bad_request", "notes array is required"));
            return;
        }
        final List<GridNoteSpec> specs;
        try {
            specs = parseGridNotes(MiniJson.asList(notesObj), stepSize);
        } catch (IllegalArgumentException e) {
            respond(ex, 400, err("bad_request", e.getMessage()));
            return;
        }
        int lb = integer(req, "lengthBeats", -1);
        if (lb <= 0) {
            double maxEnd = 0.0;
            for (GridNoteSpec s : specs) {
                maxEnd = Math.max(maxEnd, s.x * stepSize + s.duration);
            }
            lb = Math.max(4, (int) Math.ceil(maxEnd));
        }
        final int lengthBeats = lb;

        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            withClip(trackIdx, slotIndex, true, lengthBeats, p, (trackName, slot, clipExisted) -> {
                if (clipExisted && !overwrite) {
                    p.complete(409, err("slot_occupied", "slot already has a clip; set overwrite=true to replace"));
                    return;
                }
                cursorClip.setStepSize(stepSize);
                cursorClip.scrollToKey(0);
                cursorClip.scrollToStep(0);
                if (clipName != null && !clipName.isEmpty()) {
                    cursorClip.setName(clipName);
                }
                if ("replace".equals(mode)) {
                    cursorClip.clearSteps();
                }
                for (GridNoteSpec s : specs) {
                    int velInt = (int) Math.max(1, Math.min(127, Math.round(s.velocity * 127.0)));
                    cursorClip.setStep(s.channel, s.x, s.y, velInt, s.duration);
                }
                List<int[]> expected = new ArrayList<>();
                for (GridNoteSpec s : specs) {
                    expected.add(new int[] {s.channel, s.x, s.y});
                }
                later(p, 150L, () -> {
                    long deadline = System.currentTimeMillis() + 2000L;
                    poll(p, deadline,
                            () -> {
                                for (int[] cell : expected) {
                                    NoteStep ns = cursorClip.getStep(cell[0], cell[1], cell[2]);
                                    if (ns == null || ns.state() == null || "Empty".equals(ns.state().name())) {
                                        return false;
                                    }
                                }
                                return true;
                            },
                            50L,
                            () -> {
                                try {
                                    for (GridNoteSpec s : specs) {
                                        boolean anyExtra = s.hasChance || s.hasRepeat || s.hasRecurrence
                                                || s.occurrence != null || s.muted;
                                        if (!anyExtra) continue;
                                        NoteStep ns = cursorClip.getStep(s.channel, s.x, s.y);
                                        if (ns == null) continue;
                                        if (s.hasChance) {
                                            ns.setChance(s.chance);
                                            ns.setIsChanceEnabled(true);
                                        }
                                        if (s.hasRepeat) {
                                            ns.setIsRepeatEnabled(true);
                                            ns.setRepeatCount(s.repeatCount);
                                        }
                                        if (s.hasRecurrence) {
                                            ns.setRecurrence(s.recurrenceLength, s.recurrenceMask);
                                            ns.setIsRecurrenceEnabled(true);
                                        }
                                        if (s.occurrence != null) {
                                            ns.setOccurrence(NoteOccurrence.valueOf(s.occurrence));
                                            ns.setIsOccurrenceEnabled(true);
                                        }
                                        if (s.muted) ns.setIsMuted(true);
                                    }
                                    Track focusTarget = (Track) trackBank.getItemAt(trackIdx);
                                    ClipLauncherSlotBank focusSlots = focusTarget.clipLauncherSlotBank();
                                    ClipFocusState focus = focusLauncher
                                            ? focusClipLauncherUi(focusTarget, focusSlots, slotIndex, true)
                                            : null;
                                    later(p, 180L, () -> {
                                        try {
                                            refreshClipFocusState(focusSlots, slotIndex, focus);
                                            StringBuilder sb = new StringBuilder();
                                            sb.append("{\"ok\":true");
                                            sb.append(",\"trackIndex\":").append(trackIdx);
                                            sb.append(",\"trackName\":").append(Json.quote(trackName));
                                            sb.append(",\"slot\":").append(slotIndex);
                                            sb.append(",\"mode\":").append(Json.quote(mode));
                                            sb.append(",\"overwritten\":").append(clipExisted);
                                            sb.append(",\"stepSize\":").append(fmt(stepSize));
                                            sb.append(",\"notesWritten\":").append(specs.size());
                                            sb.append(",\"writeVerified\":true");
                                            sb.append(",\"clip\":").append(clipMetaJson(slot));
                                            if (focus != null) {
                                                sb.append(clipFocusJson(focus));
                                            } else {
                                                sb.append(",\"focusLauncher\":false");
                                                sb.append(viewVisibilityJson());
                                            }
                                            sb.append('}');
                                            p.complete(sb.toString());
                                        } catch (Throwable t) {
                                            p.fail(t);
                                        }
                                    });
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            },
                            () -> p.complete(504, err("timeout", "timed out verifying step grid write")));
                });
            });
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/clip/import
    // ------------------------------------------------------------------

    private String importResponse(int trackIdx, String trackName, int slotIndex, ClipLauncherSlot slot,
                                  boolean existedBefore, boolean settled, boolean focusLauncher,
                                  ClipFocusState focus) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"trackIndex\":").append(trackIdx);
        sb.append(",\"trackName\":").append(Json.quote(trackName));
        sb.append(",\"slot\":").append(slotIndex);
        sb.append(",\"existedBefore\":").append(existedBefore);
        sb.append(",\"exists\":").append(slot.hasContent().get());
        sb.append(",\"name\":").append(Json.quote(safeSlotName(slot)));
        sb.append(",\"loopLength\":").append(fmt(cursorClip.getLoopLength().get()));
        sb.append(",\"playStop\":").append(fmt(cursorClip.getPlayStop().get()));
        sb.append(",\"settled\":").append(settled);
        if (focusLauncher) {
            sb.append(clipFocusJson(focus));
        } else {
            sb.append(",\"focusLauncher\":false");
            sb.append(viewVisibilityJson());
        }
        sb.append('}');
        return sb.toString();
    }

    private void handleImport(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            respond(ex, 400, err("bad_request", "slot is required"));
            return;
        }
        final String path = str(req, "path", "");
        if (path.isEmpty()) {
            respond(ex, 400, err("bad_request", "path is required"));
            return;
        }
        File file = new File(path);
        if (!file.isFile()) {
            respond(ex, 400, err("file_not_found", "file not found: " + path));
            return;
        }
        String lower = file.getName().toLowerCase();
        if (!(lower.endsWith(".bwmcp") || lower.endsWith(".mid") || lower.endsWith(".wav")
                || lower.endsWith(".mp3"))) {
            respond(ex, 400, err("unsupported_file_type", "supported extensions: .bwmcp, .mid, .wav, .mp3"));
            return;
        }
        final boolean noteClipImport = lower.endsWith(".bwmcp") || lower.endsWith(".mid");
        final String absPath = file.getAbsolutePath();
        final boolean overwrite = bool(req, "overwrite", false);
        final boolean focusLauncher = bool(req, "focusLauncher", true);

        Resp r = callOnBitwig(p -> {
            try {
                int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                String trackName = safeTrackName(target);
                if (noteClipImport && !acceptsNoteClipType(safeTrackType(target))) {
                    p.complete(400, err("incompatible_track_type",
                            noteClipTrackTypeMessage(trackName, safeTrackType(target))));
                    return;
                }
                ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
                if (slotIndex >= slots.getSizeOfBank()) {
                    p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                    return;
                }
                ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
                boolean existed = slot.hasContent().get();
                if (existed && !overwrite) {
                    p.complete(409, err("slot_occupied", "slot already has a clip; set overwrite=true to replace"));
                    return;
                }
                if (!existed) {
                    slot.replaceInsertionPoint().insertFile(absPath);
                    long deadline = System.currentTimeMillis() + 5000L;
                    poll(p, deadline,
                            () -> slot.hasContent().get(),
                            50L,
                            () -> selectAndFocus(target, slot, trackName, p, () -> {
                                ClipFocusState focus = focusLauncher
                                        ? focusClipLauncherUi(target, slots, slotIndex, true)
                                        : null;
                                later(p, 180L, () -> {
                                    refreshClipFocusState(slots, slotIndex, focus);
                                    p.complete(importResponse(trackIdx, trackName, slotIndex, slot,
                                            false, true, focusLauncher, focus));
                                });
                            }),
                            () -> p.complete(504, err("timeout", "timed out waiting for imported clip content")));
                } else {
                    // Replace: focus current clip, capture metadata, insert, poll for observable change.
                    selectAndFocus(target, slot, trackName, p, () -> {
                        try {
                            final String preName = safeSlotName(slot);
                            final double preLoop = cursorClip.getLoopLength().get();
                            final double preStop = cursorClip.getPlayStop().get();
                            slot.replaceInsertionPoint().insertFile(absPath);
                            long deadline = System.currentTimeMillis() + 2500L;
                            poll(p, deadline,
                                    () -> {
                                        String n = safeSlotName(slot);
                                        double l = cursorClip.getLoopLength().get();
                                        double s = cursorClip.getPlayStop().get();
                                        return !n.equals(preName)
                                                || Math.abs(l - preLoop) > 1e-6
                                                || Math.abs(s - preStop) > 1e-6;
                                    },
                                    60L,
                                    () -> {
                                        ClipFocusState focus = focusLauncher
                                                ? focusClipLauncherUi(target, slots, slotIndex, true)
                                                : null;
                                        later(p, 180L, () -> {
                                            refreshClipFocusState(slots, slotIndex, focus);
                                            p.complete(importResponse(trackIdx, trackName, slotIndex, slot,
                                                    true, true, focusLauncher, focus));
                                        });
                                    },
                                    () -> p.complete(504, err("timeout", "timed out waiting for clip replacement to settle")));
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    });
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 20000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // GET / POST /v1/clip/properties (Launcher clip container, public API)
    // ------------------------------------------------------------------

    private String clipPropertiesJson(int trackIdx, String trackName, int slotIndex,
                                      ClipLauncherSlot slot, List<String> warnings, Boolean verified) {
        boolean exists = slot.hasContent().get();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true");
        sb.append(",\"trackIndex\":").append(trackIdx);
        sb.append(",\"trackName\":").append(Json.quote(trackName));
        sb.append(",\"slot\":").append(slotIndex);
        sb.append(",\"exists\":").append(exists);
        if (exists) {
            sb.append(",\"name\":").append(Json.quote(safeSlotName(slot)));
            sb.append(",\"loopStart\":").append(fmt(cursorClip.getLoopStart().get()));
            sb.append(",\"loopLength\":").append(fmt(cursorClip.getLoopLength().get()));
            sb.append(",\"playStart\":").append(fmt(cursorClip.getPlayStart().get()));
            sb.append(",\"playStop\":").append(fmt(cursorClip.getPlayStop().get()));
            sb.append(",\"loopEnabled\":").append(cursorClip.isLoopEnabled().get());
            sb.append(",\"shuffle\":").append(cursorClip.getShuffle().get());
            sb.append(",\"accent\":").append(fmt(cursorClip.getAccent().get()));
        }
        if (verified != null) {
            sb.append(",\"verified\":").append(verified);
            if (warnings != null && !warnings.isEmpty()) {
                List<String> quoted = new ArrayList<>();
                for (String w : warnings) quoted.add(Json.quote(w));
                sb.append(",\"warnings\":[").append(String.join(",", quoted)).append(']');
            } else {
                sb.append(",\"warnings\":[]");
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private static boolean closeBeats(double a, double b) {
        return Double.isFinite(a) && Double.isFinite(b) && Math.abs(a - b) <= 1e-3;
    }

    private void handleClipProperties(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            Map<String, Object> req = Params.requestMap(ex);
            final int slotIndex = integer(req, "slot", -1);
            if (slotIndex < 0) {
                respond(ex, 400, err("bad_request", "slot is required"));
                return;
            }
            Resp r = callOnBitwig(p -> {
                int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                withClip(trackIdx, slotIndex, false, 0, p, (trackName, slot, clipExisted) -> {
                    if (!clipExisted) {
                        p.complete(404, err("no_clip", "slot " + slotIndex + " has no clip on '" + trackName + "'"));
                        return;
                    }
                    later(p, 120L, () -> p.complete(clipPropertiesJson(trackIdx, trackName, slotIndex, slot, null, null)));
                });
            }, 8000L);
            respond(ex, r.status, r.body);
            return;
        }
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            respond(ex, 400, err("bad_request", "slot is required"));
            return;
        }
        final boolean setLoopEnabled = has(req, "loopEnabled");
        final boolean loopEnabledVal = bool(req, "loopEnabled", false);
        final boolean setLoopStart = has(req, "loopStart");
        final double loopStartVal = dbl(req, "loopStart", 0.0);
        final boolean setLoopLength = has(req, "loopLength");
        final double loopLengthVal = dbl(req, "loopLength", 0.0);
        final boolean setPlayStart = has(req, "playStart");
        final double playStartVal = dbl(req, "playStart", 0.0);
        final boolean setPlayStop = has(req, "playStop");
        final double playStopVal = dbl(req, "playStop", 0.0);
        final boolean setName = has(req, "name");
        final String nameVal = str(req, "name", "");
        final boolean setShuffle = has(req, "shuffle");
        final boolean shuffleVal = bool(req, "shuffle", false);
        final boolean setAccent = has(req, "accent");
        final double accentVal = dbl(req, "accent", 0.0);
        if (!(setLoopEnabled || setLoopStart || setLoopLength || setPlayStart || setPlayStop || setName
                || setShuffle || setAccent)) {
            respond(ex, 400, err("bad_request", "one of loopEnabled, loopStart, loopLength, playStart, playStop, name, shuffle, accent is required"));
            return;
        }
        if ((setLoopStart && (!Double.isFinite(loopStartVal) || loopStartVal < 0))
                || (setLoopLength && (!Double.isFinite(loopLengthVal) || loopLengthVal <= 0))
                || (setPlayStart && (!Double.isFinite(playStartVal) || playStartVal < 0))
                || (setPlayStop && (!Double.isFinite(playStopVal) || playStopVal <= 0))
                || (setAccent && (!Double.isFinite(accentVal) || accentVal < 0.0 || accentVal > 1.0))) {
            respond(ex, 400, err("bad_request", "invalid clip time or accent value"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            withClip(trackIdx, slotIndex, false, 0, p, (trackName, slot, clipExisted) -> {
                if (!clipExisted) {
                    p.complete(404, err("no_clip", "slot " + slotIndex + " has no clip on '" + trackName + "'"));
                    return;
                }
                try {
                    // Apply loopEnabled first so a caller disabling looping can then set
                    // playStop. Never temporarily toggle looping: that risks multiple undo
                    // steps and lets live playback escape the loop. When looping remains
                    // enabled, Bitwig ignores playStop and the readback warning reports it.
                    if (setLoopEnabled) cursorClip.isLoopEnabled().set(loopEnabledVal);
                    if (setLoopStart) cursorClip.getLoopStart().set(loopStartVal);
                    if (setLoopLength) cursorClip.getLoopLength().set(loopLengthVal);
                    if (setPlayStart) cursorClip.getPlayStart().set(playStartVal);
                    if (setPlayStop) cursorClip.getPlayStop().set(playStopVal);
                    if (setName) cursorClip.setName(nameVal);
                    if (setShuffle) cursorClip.getShuffle().set(shuffleVal);
                    if (setAccent) cursorClip.getAccent().setImmediately(accentVal);
                } catch (Throwable t) {
                    p.fail(t);
                    return;
                }
                later(p, 260L, () -> {
                    try {
                        List<String> warnings = new ArrayList<>();
                        boolean verified = true;
                        double aLoopStart = cursorClip.getLoopStart().get();
                        double aLoopLength = cursorClip.getLoopLength().get();
                        double aPlayStart = cursorClip.getPlayStart().get();
                        double aPlayStop = cursorClip.getPlayStop().get();
                        boolean aLoopEnabled = cursorClip.isLoopEnabled().get();
                        String aName = safeSlotName(slot);
                        if (setLoopStart && !closeBeats(aLoopStart, loopStartVal)) {
                            verified = false;
                            warnings.add("loopStart not applied: requested " + loopStartVal + ", actual " + aLoopStart);
                        }
                        if (setLoopLength && !closeBeats(aLoopLength, loopLengthVal)) {
                            verified = false;
                            warnings.add("loopLength not applied: requested " + loopLengthVal + ", actual " + aLoopLength);
                        }
                        if (setPlayStart && !closeBeats(aPlayStart, playStartVal)) {
                            verified = false;
                            warnings.add("playStart not applied: requested " + playStartVal + ", actual " + aPlayStart);
                        }
                        if (setPlayStop && !closeBeats(aPlayStop, playStopVal)) {
                            verified = false;
                            warnings.add("playStop not applied: Bitwig couples playStop to loopEnd while loopEnabled=true; do not retry unless setting loopEnabled=false (requested " + playStopVal + ", actual " + aPlayStop + ")");
                        }
                        if (setLoopEnabled && aLoopEnabled != loopEnabledVal) {
                            verified = false;
                            warnings.add("loopEnabled not applied: requested " + loopEnabledVal + ", actual " + aLoopEnabled);
                        }
                        if (setName && !nameVal.equals(aName)) {
                            verified = false;
                            warnings.add("name not applied: requested '" + nameVal + "', actual '" + aName + "'");
                        }
                        boolean aShuffle = cursorClip.getShuffle().get();
                        double aAccent = cursorClip.getAccent().get();
                        if (setShuffle && aShuffle != shuffleVal) {
                            verified = false;
                            warnings.add("shuffle not applied: requested " + shuffleVal + ", actual " + aShuffle);
                        }
                        if (setAccent && Math.abs(aAccent - accentVal) > 2e-3) {
                            verified = false;
                            warnings.add("accent not applied: requested " + accentVal + ", actual " + aAccent);
                        }
                        p.complete(clipPropertiesJson(trackIdx, trackName, slotIndex, slot, warnings, verified));
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            });
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // DELETE /v1/clip
    // ------------------------------------------------------------------

    private void handleClipDelete(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "DELETE")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            respond(ex, 400, err("bad_request", "slot is required"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                Track target = (Track) trackBank.getItemAt(trackIdx);
                ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
                if (slotIndex >= slots.getSizeOfBank()) {
                    p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                    return;
                }
                ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
                String trackName = target.name().get();
                boolean before = slot.hasContent().get();
                if (before) slot.deleteObject();
                long deadline = System.currentTimeMillis() + 2000L;
                poll(p, deadline,
                        () -> !slot.hasContent().get(),
                        50L,
                        () -> p.complete("{\"ok\":true,\"trackIndex\":" + trackIdx
                                + ",\"trackName\":" + Json.quote(trackName)
                                + ",\"slot\":" + slotIndex
                                + ",\"existedBefore\":" + before
                                + ",\"deleted\":" + before + "}"),
                        () -> p.complete(504, err("timeout", "timed out waiting for slot content to disappear")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // POST /v1/transport
    // ------------------------------------------------------------------

    private void handleTransport(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String action = str(req, "action", "");
        if (action.isEmpty()) {
            respond(ex, 400, err("bad_request", "action is required"));
            return;
        }
        final String act = action.toLowerCase().replace("_", "");
        final double tempoBpm = dbl(req, "tempo", -1.0);
        final double positionBeats = has(req, "beats")
                ? dbl(req, "beats", -1.0)
                : dbl(req, "positionBeats", -1.0);
        final boolean hasEnabled = has(req, "enabled") || has(req, "value");
        final boolean enabled = has(req, "enabled") ? bool(req, "enabled", false) : bool(req, "value", false);
        final int slotParam = integer(req, "slot", -1);
        final boolean hasTrackRef = has(req, "trackName") || has(req, "trackIndex") || has(req, "track");
        final boolean isSetPosition = act.equals("setposition") || act.equals("setpositionbeats");
        final boolean isArrangerRecord = act.equals("arrangerrecord") || act.equals("setarrangerrecord");
        final boolean isReturnToArrangement = act.equals("returntoarrangement");
        final boolean isLaunchClip = act.equals("launchclip");
        final boolean focusLauncher = bool(req, "focusLauncher", true);
        final boolean isSetLoop = act.equals("setloop");
        final boolean hasLoopStart = has(req, "startBeats") || has(req, "loopStart");
        final boolean hasLoopLength = has(req, "lengthBeats") || has(req, "loopLength");
        final double loopStartBeats = has(req, "startBeats")
                ? dbl(req, "startBeats", Double.NaN)
                : dbl(req, "loopStart", Double.NaN);
        final double loopLengthBeats = has(req, "lengthBeats")
                ? dbl(req, "lengthBeats", Double.NaN)
                : dbl(req, "loopLength", Double.NaN);

        if (act.equals("settempo") && (tempoBpm < 20.0 || tempoBpm > 999.0)) {
            respond(ex, 400, err("bad_request", "tempo must be between 20 and 999"));
            return;
        }
        if (isSetPosition && (!(positionBeats >= 0.0) || !Double.isFinite(positionBeats))) {
            respond(ex, 400, err("bad_request", "beats must be a finite number >= 0"));
            return;
        }
        if (isArrangerRecord && !hasEnabled) {
            respond(ex, 400, err("bad_request", "enabled (boolean) is required for arrangerRecord"));
            return;
        }
        if (isLaunchClip && slotParam < 0) {
            respond(ex, 400, err("bad_request", "slot >= 0 is required for launchClip"));
            return;
        }
        if (isSetLoop) {
            if (!hasEnabled && !hasLoopStart && !hasLoopLength) {
                respond(ex, 400, err("bad_request", "enabled, startBeats and/or lengthBeats is required for setLoop"));
                return;
            }
            if (hasLoopStart && (!Double.isFinite(loopStartBeats) || loopStartBeats < 0.0)) {
                respond(ex, 400, err("bad_request", "startBeats must be a finite number >= 0"));
                return;
            }
            if (hasLoopLength && (!Double.isFinite(loopLengthBeats) || loopLengthBeats <= 0.0)) {
                respond(ex, 400, err("bad_request", "lengthBeats must be a finite number > 0"));
                return;
            }
        }
        Resp r = callOnBitwig(p -> {
            try {
                int resolvedTrack = -1;
                String resolvedTrackName = "";
                ClipLauncherSlot launchSlot = null;
                ClipLauncherSlotBank launchSlots = null;
                Track launchTrack = null;
                if (isLaunchClip || (isReturnToArrangement && hasTrackRef)) {
                    resolvedTrack = resolveTrackIndex(req);
                    if (resolvedTrack < 0) {
                        p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                        return;
                    }
                    Track target = (Track) trackBank.getItemAt(resolvedTrack);
                    resolvedTrackName = target.name().get();
                    if (isLaunchClip) {
                        ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
                        if (slotParam >= slots.getSizeOfBank()) {
                            p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                            return;
                        }
                        launchSlot = (ClipLauncherSlot) slots.getItemAt(slotParam);
                        launchSlots = slots;
                        launchTrack = target;
                        if (!launchSlot.hasContent().get()) {
                            p.complete(404, err("no_clip", "slot " + slotParam + " has no clip on '" + resolvedTrackName + "'"));
                            return;
                        }
                    }
                }
                switch (act) {
                    case "play" -> transport.play();
                    case "continue" -> transport.continuePlayback();
                    case "stop" -> transport.stop();
                    case "toggleplay" -> transport.togglePlay();
                    case "undo" -> application.undo();
                    case "redo" -> application.redo();
                    case "settempo" -> transport.tempo().setRaw(tempoBpm);
                    case "setposition", "setpositionbeats" -> transport.setPosition(positionBeats);
                    case "arrangerrecord", "setarrangerrecord" -> transport.isArrangerRecordEnabled().set(enabled);
                    case "returntoarrangement" -> {
                        if (resolvedTrack >= 0) {
                            ((Track) trackBank.getItemAt(resolvedTrack)).returnToArrangement();
                        } else {
                            transport.returnToArrangement();
                        }
                    }
                    case "launchclip" -> launchSlot.launch();
                    case "setloop" -> {
                        if (hasLoopStart) transport.arrangerLoopStart().set(loopStartBeats);
                        if (hasLoopLength) transport.arrangerLoopDuration().set(loopLengthBeats);
                        if (hasEnabled) transport.isArrangerLoopEnabled().set(enabled);
                    }
                    case "toggleloop" -> transport.isArrangerLoopEnabled()
                            .set(!transport.isArrangerLoopEnabled().get());
                    default -> {
                        p.complete(400, err("unsupported_action",
                                "action must be play|continue|stop|togglePlay|undo|redo|setTempo|setPosition|arrangerRecord|returnToArrangement|launchClip|setLoop|toggleLoop"));
                        return;
                    }
                }
                final int rt = resolvedTrack;
                final String rtName = resolvedTrackName;
                final ClipLauncherSlot ls = launchSlot;
                final ClipLauncherSlotBank lsBank = launchSlots;
                final Track lt = launchTrack;
                final ClipFocusState launchFocus = (isLaunchClip && focusLauncher && lt != null && lsBank != null)
                        ? focusClipLauncherUi(lt, lsBank, slotParam, true)
                        : null;
                final Act respond = () -> {
                    if (launchFocus != null) {
                        refreshClipFocusState(lsBank, slotParam, launchFocus);
                    }
                    StringBuilder sb = new StringBuilder();
                    sb.append("{\"ok\":true,\"action\":").append(Json.quote(action));
                    if (isLaunchClip && ls != null) {
                        boolean launchedPlaying = ls.isPlaying().get();
                        boolean launchedQueued = ls.isPlaybackQueued().get();
                        boolean launchedSelected = false;
                        try {
                            launchedSelected = ls.isSelected().get();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        sb.append(",\"launched\":{\"trackIndex\":").append(rt)
                                .append(",\"trackName\":").append(Json.quote(rtName))
                                .append(",\"slot\":").append(slotParam)
                                .append(",\"hasContent\":").append(ls.hasContent().get())
                                .append(",\"playing\":").append(launchedPlaying)
                                .append(",\"queued\":").append(launchedQueued)
                                .append(",\"selected\":").append(launchedSelected)
                                .append('}');
                        sb.append(",\"isPlaying\":").append(launchedPlaying);
                        sb.append(",\"isPlaybackQueued\":").append(launchedQueued);
                        sb.append(",\"playbackRoute\":").append(Json.quote(
                                launchedPlaying ? "clip_launcher"
                                        : (launchedQueued ? "clip_launcher_queued" : "not_playing")));
                        if (launchFocus != null) {
                            sb.append(clipFocusJson(launchFocus));
                        } else {
                            sb.append(",\"focusLauncher\":false");
                            sb.append(viewVisibilityJson());
                        }
                    }
                    if (isReturnToArrangement && rt >= 0) {
                        sb.append(",\"track\":{\"index\":").append(rt)
                                .append(",\"name\":").append(Json.quote(rtName)).append('}');
                    }
                    if (isSetPosition) {
                        sb.append(",\"requestedPositionBeats\":").append(fmt(positionBeats));
                    }
                    if (isArrangerRecord) {
                        sb.append(",\"requestedArrangerRecord\":").append(enabled);
                    }
                    if (isSetLoop) {
                        sb.append(",\"requestedLoop\":{\"enabled\":")
                                .append(hasEnabled ? String.valueOf(enabled) : "null")
                                .append(",\"startBeats\":").append(hasLoopStart ? fmt(loopStartBeats) : "null")
                                .append(",\"lengthBeats\":").append(hasLoopLength ? fmt(loopLengthBeats) : "null")
                                .append('}');
                    }
                    sb.append(",\"transport\":").append(transportStateJson());
                    sb.append('}');
                    p.complete(sb.toString());
                };
                if (isLaunchClip && ls != null) {
                    // Wait briefly for the Clip Launcher pane to become visible and for a
                    // quantized launch to cross the boundary into actual clip playback.
                    long launchDeadline = System.currentTimeMillis() + 6000L;
                    later(p, 100L, () -> poll(p, launchDeadline,
                            () -> {
                                if (launchFocus != null && launchFocus.launcherVisibilityRequested
                                        && !readClipLauncherVisible()) {
                                    return false;
                                }
                                return ls.isPlaying().get();
                            },
                            40L,
                            respond,
                            respond));
                } else {
                    later(p, 180L, respond);
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // Experimental 5.2 reflection: Poly Grid / Module Grid inspection
    // ------------------------------------------------------------------

    private void refreshGridGuards() {
        try {
            String name = application.projectName().get();
            boolean modified = project.isModified().get();
            boolean projectChanged = name != null && !name.equals(gridGuardProject);
            if (projectChanged || !modified) {
                gridMutatedKeys.clear();
                gridQuarantineKeys.clear();
                gridGuardProject = name;
            }
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private void onGridDocument(Pending p, long timeoutMs, String key, boolean mutating,
                                java.util.function.Supplier<AudioEventReflection.Result> work) {
        CompletableFuture<AudioEventReflection.Result> done = new CompletableFuture<>();
        try {
            HostGate.inspect(host);
            AudioEventReflection.runOnDocumentThread(() -> {
                repairStaleListenersBestEffort();
                AudioEventReflection.Result res;
                try {
                    res = work.get();
                } catch (Throwable t) {
                    if (mutating) gridQuarantineKeys.add(key);
                    res = new AudioEventReflection.Result(500,
                            err("internal_error", t.getClass().getSimpleName() + ": " + t.getMessage()));
                    done.complete(res);
                    return;
                }
                if (mutating) {
                    if (res == null || res.status >= 500) {
                        gridQuarantineKeys.add(key);
                    } else if (res.status >= 200 && res.status < 300 && res.body != null
                            && !res.body.contains("\"ok\":false")
                            && !res.body.contains("\"connected\":false")) {
                        gridMutatedKeys.add(key);
                    } else if (res.status >= 400 && res.status != 404 && res.status != 409) {
                        gridQuarantineKeys.add(key);
                    }
                }
                done.complete(res);
            });
        } catch (Throwable t) {
            if (mutating) gridQuarantineKeys.add(key);
            p.complete(500, err("internal_error", t.getClass().getSimpleName() + ": " + t.getMessage()));
            return;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        poll(p, deadline, done::isDone, 25L,
                () -> {
                    AudioEventReflection.Result res = done.get();
                    p.complete(res.status, res.body);
                },
                () -> {
                    if (mutating) gridQuarantineKeys.add(key);
                    p.complete(504, err("timeout", "timed out waiting for document thread"));
                });
    }

    private void handlePadGrid(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final String method = ex.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
            return;
        }
        if (!ModuleGridReflection.isAvailable(host.getClass().getClassLoader())) {
            respond(ex, 501, err("reflection_unavailable",
                    "module-grid reflection is not mapped for the active host version/profile"));
            return;
        }
        final boolean hasPadKey = req.containsKey("padKey");
        final int padKey = hasPadKey ? integer(req, "padKey", -1) : -1;
        if (hasPadKey && (padKey < 0 || padKey >= CLIP_GRID_HEIGHT)) {
            respond(ex, 400, err("bad_request", "padKey must be 0.." + (CLIP_GRID_HEIGHT - 1)));
            return;
        }
        final boolean regularTarget = !hasPadKey;
        final int deviceIndex = integer(req, "deviceIndex", 0);
        final String moduleFilter = str(req, "module", "").trim();
        final String action = "GET".equalsIgnoreCase(method) ? "inspect" : str(req, "action", "inspect").trim();
        final int x = integer(req, "x", 0);
        final int y = integer(req, "y", 0);
        final int fromIndex = integer(req, "fromIndex", -1);
        final int toIndex = integer(req, "toIndex", -1);
        final String fromPort = str(req, "fromPort", "").trim();
        final String toPort = str(req, "toPort", "").trim();
        final int moduleIndex = integer(req, "moduleIndex", -1);
        final String param = str(req, "param", "").trim();
        final String setterHint = str(req, "setter", "").trim();
        final boolean normalized = bool(req, "normalized", false);
        final Integer voicesArg = req.containsKey("voices") ? Integer.valueOf(integer(req, "voices", 1)) : null;
        final Boolean trueMonoArg = req.containsKey("trueMono") ? Boolean.valueOf(bool(req, "trueMono", false)) : null;
        final Object value = req.get("value");
        Resp r = callOnBitwig(p -> {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return;
            }
            if (regularTarget) {
                // Regular track device target (e.g. Poly Grid on an Instrument track).
                try {
                    Object target = resolveReflectionDeviceTarget(req, p);
                    if (target == null) return;
                    refreshGridGuards();
                    String deviceName = str(req, "deviceName", "").trim();
                    final String guardKey = trackIdx + ":device:" + deviceName + "#" + deviceIndex;
                    dispatchGridAction(p, req, target, guardKey, action, moduleFilter, x, y,
                            fromIndex, toIndex, fromPort, toPort, moduleIndex, param, setterHint,
                            normalized, voicesArg, trueMonoArg, value);
                } catch (Throwable t) {
                    p.fail(t);
                }
                return;
            }
            withDrumDevice(trackIdx, p, () -> {
                try {
                    DeviceBank db = padDeviceBankForKey(padKey);
                    if (db == null) {
                        p.complete(404, err("pad_not_supported", "pad " + padKey + " has no device bank"));
                        return;
                    }
                    Device dev = (Device) db.getItemAt(deviceIndex);
                    if (dev == null || !dev.exists().get()) {
                        p.complete(404, err("device_not_found", "no device at pad " + padKey + " index " + deviceIndex));
                        return;
                    }
                    Object target = AudioEventReflection.trackTarget(dev);
                    if (target == null) {
                        p.complete(500, err("reflection_unavailable", "could not unwrap device target"));
                        return;
                    }
                    refreshGridGuards();
                    final String guardKey = trackIdx + ":" + padKey + ":" + deviceIndex;
                    dispatchGridAction(p, req, target, guardKey, action, moduleFilter, x, y,
                            fromIndex, toIndex, fromPort, toPort, moduleIndex, param, setterHint,
                            normalized, voicesArg, trueMonoArg, value);
                } catch (Throwable t) {
                    p.fail(t);
                }
            });
        }, 25000L);
        respond(ex, r.status, r.body);
    }

    private void dispatchGridAction(Pending p, Map<String, Object> req, Object target, String guardKey,
                                    String action, String moduleFilter, int x, int y,
                                    int fromIndex, int toIndex, String fromPort, String toPort,
                                    int moduleIndex, String param, String setterHint,
                                    boolean normalized, Integer voicesArg, Boolean trueMonoArg,
                                    Object value) {
        final boolean isWriteAction = "add_module".equals(action) || "move_module".equals(action)
                || "connect".equals(action)
                || "disconnect".equals(action) || "set_param".equals(action)
                || "set_curve".equals(action) || "set_setting".equals(action);
        final boolean isReadAction = "inspect".equals(action) || "probe_parent".equals(action);
        if (gridQuarantineKeys.contains(guardKey)) {
            p.complete(409, err("grid_quarantined",
                    "a previous grid mutation on this pad failed or timed out; reload the project without saving (or restore backup) before further grid operations"));
            return;
        }
        if (isReadAction && gridMutatedKeys.contains(guardKey)) {
            p.complete(409, err("grid_dirty",
                    "grid has unsaved in-session mutations; save the project (or reload it) before inspecting. Inspecting a dirty grid can corrupt Bitwig's save serialization"));
            return;
        }
        if ("inspect".equals(action)) {
            onDocument(p, 12000L, () -> ModuleGridReflection.inspect(target, moduleFilter));
        } else if ("probe_parent".equals(action)) {
            onDocument(p, 12000L, () -> ModuleGridReflection.probeParents(target));
        } else if ("adopt_module".equals(action)) {
            p.complete(410, err("deprecated_action",
                    "adopt_module is deprecated and unsafe; modules must be added with the loader+place path (add_module)"));
            return;
        } else if ("add_module".equals(action)) {
            String modulePath = str(req, "path", "").trim();
            if (modulePath.isEmpty()) {
                String moduleName = str(req, "moduleName", "").trim();
                if (moduleName.isEmpty()) {
                    p.complete(400, err("bad_request", "path or moduleName is required"));
                    return;
                }
                if (!moduleName.endsWith(".bwmodule")) moduleName = moduleName + ".bwmodule";
                modulePath = "/opt/bitwig-studio/Library/modules/" + moduleName;
            }
            final java.io.File moduleFile = new java.io.File(modulePath);
            if (!moduleFile.isFile() || !modulePath.endsWith(".bwmodule")) {
                p.complete(400, err("bad_request", "module file not found or not a .bwmodule: " + modulePath));
                return;
            }
            final String finalPath = moduleFile.getAbsolutePath();
            final java.util.concurrent.CompletableFuture<Object> done = new java.util.concurrent.CompletableFuture<>();
            try {
                AudioEventReflection.runOnDocumentThread(() -> {
                    repairStaleListenersBestEffort();
                    ModuleGridReflection.startAddModule(target, finalPath, x, y, done);
                });
            } catch (Throwable t) {
                gridQuarantineKeys.add(guardKey);
                p.complete(500, err("internal_error", t.getClass().getSimpleName() + ": " + t.getMessage()));
                return;
            }
            long deadline = System.currentTimeMillis() + 8000L;
            poll(p, deadline, done::isDone, 50L,
                    () -> {
                        try {
                            Object res = done.get();
                            gridMutatedKeys.add(guardKey);
                            p.complete(200, "{\"ok\":true,\"added\":true,\"detail\":" + Json.quote(String.valueOf(res)) + "}");
                        } catch (Throwable t) {
                            gridQuarantineKeys.add(guardKey);
                            Throwable c = t.getCause() == null ? t : t.getCause();
                            p.complete(500, err("add_failed", c.getClass().getSimpleName() + ": " + c.getMessage()));
                        }
                    },
                    () -> {
                        gridQuarantineKeys.add(guardKey);
                        p.complete(504, err("timeout", "timed out adding module; grid quarantined until reload"));
                    });
        } else if ("connect".equals(action)) {
            if (fromIndex < 0 || toIndex < 0 || fromPort.isEmpty() || toPort.isEmpty()) {
                p.complete(400, err("bad_request", "fromIndex, fromPort, toIndex, toPort are required"));
                return;
            }
            final boolean replace = bool(req, "replace", false);
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.connect(target, fromIndex, fromPort, toIndex, toPort, replace));
        } else if ("disconnect".equals(action)) {
            if (moduleIndex < 0 || toPort.isEmpty()) {
                p.complete(400, err("bad_request", "moduleIndex and toPort are required"));
                return;
            }
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.disconnect(target, moduleIndex, toPort));
        } else if ("move_module".equals(action)) {
            if (moduleIndex < 0) {
                p.complete(400, err("bad_request", "moduleIndex is required"));
                return;
            }
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.moveModule(target, moduleIndex, x, y));
        } else if ("set_param".equals(action)) {
            if (moduleIndex < 0 || param.isEmpty()) {
                p.complete(400, err("bad_request", "moduleIndex and param are required"));
                return;
            }
            if (value == null) {
                p.complete(400, err("bad_request", "value is required"));
                return;
            }
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.setParam(target, moduleIndex, param, value, setterHint, normalized));
        } else if ("set_setting".equals(action)) {
            if (voicesArg == null && trueMonoArg == null) {
                p.complete(400, err("bad_request", "voices and/or trueMono required"));
                return;
            }
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.setDeviceSetting(target, voicesArg, trueMonoArg));
        } else if ("set_curve".equals(action)) {
            Object pts = req.get("points");
            if (moduleIndex < 0 || !(pts instanceof List<?>)) {
                p.complete(400, err("bad_request", "moduleIndex and points array are required"));
                return;
            }
            final List<?> ptsList = (List<?>) pts;
            if (ptsList.isEmpty() || ptsList.size() > 256) {
                p.complete(400, err("bad_request", "points must contain 1..256 entries"));
                return;
            }
            for (Object o : ptsList) {
                if (!(o instanceof Map<?, ?> m)) {
                    p.complete(400, err("bad_request", "each point must be an object {x,y[,curve]}"));
                    return;
                }
                Object px = m.get("x");
                Object py = m.get("y");
                if (!(px instanceof Number nx) || !(py instanceof Number ny)
                        || Double.isNaN(nx.doubleValue()) || Double.isNaN(ny.doubleValue())
                        || Double.isInfinite(nx.doubleValue()) || Double.isInfinite(ny.doubleValue())
                        || nx.doubleValue() < 0.0 || nx.doubleValue() > 1.0
                        || ny.doubleValue() < 0.0 || ny.doubleValue() > 1.0) {
                    p.complete(400, err("bad_request", "point x/y must be finite numbers in 0..1"));
                    return;
                }
            }
            final String curveParam = param.isEmpty() ? "CURVE" : param;
            onGridDocument(p, 12000L, guardKey, true,
                    () -> ModuleGridReflection.setCurve(target, moduleIndex, curveParam, ptsList));
        } else {
            p.complete(400, err("bad_request", "unknown action: " + action));
        }
    }

    // ------------------------------------------------------------------
    // Spike: SHA-gated 5.2 reflection access for audio events
    // ------------------------------------------------------------------

    /**
     * Runs a reflection operation on Bitwig's document thread and completes the
     * pending response when the future settles (bounded wait).
     */
    private void onDocument(Pending p, long timeoutMs, Supplier<AudioEventReflection.Result> work) {
        onDocument(p, timeoutMs, work, true);
    }

    private void onDocument(Pending p, long timeoutMs, Supplier<AudioEventReflection.Result> work,
                            boolean repairListeners) {
        CompletableFuture<AudioEventReflection.Result> done = new CompletableFuture<>();
        try {
            // Keep the active profile in sync with the running host before the
            // dispatcher is initialized on the document thread.
            HostGate.inspect(host);
            AudioEventReflection.runOnDocumentThread(() -> {
                if (repairListeners) repairStaleListenersBestEffort();
                try {
                    done.complete(work.get());
                } catch (Throwable t) {
                    done.complete(new AudioEventReflection.Result(500,
                            err("internal_error", t.getClass().getSimpleName() + ": " + t.getMessage())));
                }
            });
        } catch (Throwable t) {
            p.complete(500, err("internal_error", t.getClass().getSimpleName() + ": " + t.getMessage()));
            return;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        poll(p, deadline,
                done::isDone,
                25L,
                () -> {
                    AudioEventReflection.Result res = done.get();
                    p.complete(res.status, res.body);
                },
                () -> p.complete(504, err("timeout", "timed out waiting for document thread")));
    }

    private AudioEventReflection.Target resolveAudioTarget(Map<String, Object> req, Pending p) {
        int clipIndex = integer(req, "clipIndex", -1);
        if (clipIndex >= 0) {
            int trackIdx = resolveTrackIndex(req);
            if (trackIdx < 0) {
                p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                return null;
            }
            Track target = (Track) trackBank.getItemAt(trackIdx);
            Object trackTarget = AudioEventReflection.trackTarget(target);
            if (trackTarget == null) {
                p.complete(500, err("reflection_unavailable", "could not unwrap TrackProxy target"));
                return null;
            }
            return new AudioEventReflection.Target(null, arrangerClip, false, trackTarget, clipIndex);
        }
        boolean arranger = bool(req, "arranger", false);
        if (arranger) {
            if (!arrangerClip.exists().get()) {
                p.complete(404, err("no_clip", "no Arrangement clip is selected in the editor"));
                return null;
            }
            Object arrangerTrackTarget = null;
            try {
                int trackIdx = arrangerClip.getTrack().position().get();
                if (trackIdx >= 0 && trackIdx < TRACK_BANK_SIZE) {
                    Track t = (Track) trackBank.getItemAt(trackIdx);
                    arrangerTrackTarget = AudioEventReflection.trackTarget(t);
                }
            } catch (Throwable ignored) {
                // best effort; targets that need the lane will fail closed later
            }
            return new AudioEventReflection.Target(null, arrangerClip, true, arrangerTrackTarget, -1);
        }
        int trackIdx = resolveTrackIndex(req);
        if (trackIdx < 0) {
            p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
            return null;
        }
        int slotIndex = integer(req, "slot", -1);
        if (slotIndex < 0) {
            p.complete(400, err("bad_request", "slot is required"));
            return null;
        }
        Track target = (Track) trackBank.getItemAt(trackIdx);
        ClipLauncherSlotBank slots = target.clipLauncherSlotBank();
        if (slotIndex >= slots.getSizeOfBank()) {
            p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
            return null;
        }
        ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
        if (!slot.hasContent().get()) {
            p.complete(404, err("no_clip", "slot " + slotIndex + " has no clip on '" + target.name().get() + "'"));
            return null;
        }
        return new AudioEventReflection.Target(slot, arrangerClip, false, null, -1);
    }

    private void handleClipTempo(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        final boolean keepEnd = bool(req, "keepEnd", true);
        final double tempo = dbl(req, "tempo", Double.NaN);
        if (apply && !Double.isFinite(tempo)) {
            respond(ex, 400, err("bad_request", "tempo is required when apply=true"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 5000L,
                        () -> AudioEventReflection.executeTempo(host, target, apply, tempo, keepEnd, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleAudioEvents(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 5000L,
                        () -> AudioEventReflection.executeEvents(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleClipContainer(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        final boolean isGet = "GET".equalsIgnoreCase(ex.getRequestMethod());
        final boolean apply = !isGet && bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 5000L,
                        () -> isGet
                                ? AudioEventReflection.readContainer(host, target)
                                : AudioEventReflection.executeContainer(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    /**
     * GET /v1/5.2/host/listeners reports stale ramona connection listeners on the
     * document model; POST repairs them (default repair=true). Skips the automatic
     * preflight so GET can observe the stale state before it is cleaned.
     */
    private void handleHostListeners(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean isPost = "POST".equalsIgnoreCase(ex.getRequestMethod());
        final boolean repair = isPost && bool(req, "repair", true);
        Resp r = callOnBitwig(p -> {
            try {
                onDocument(p, 8000L, () -> {
                    StaleListenerGuard.Report report = StaleListenerGuard.inspect(host, repair);
                    return new AudioEventReflection.Result(200, report.toJson());
                }, false);
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L, false);
        respond(ex, r.status, r.body);
    }

    /**
     * Comping / take split: splits a comp region in the audio clip's take timeline
     * ({@code VFo.Pt1().eib()} -> bSG). Accepts global {@code beat}/{@code beats} (like
     * clip split) or clip-local {@code localBeat}/{@code localBeats}.
     */
    private void handleCompSplit(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompSplit(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    /**
     * Comping take assignment: selects a different take for a comp region in the
     * audio clip's take timeline ({@code VFo.Pt1().eib()} -> bSG). The region is
     * addressed by {@code regionIndex}, a clip-local/global beat inside it, or exact
     * start/end bounds; the take by {@code take} (name), {@code takeIndex} (GSO), or
     * {@code takeListIndex}. Mirrors the UI "Select Take" action.
     */
    private void handleCompTake(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompTake(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    /**
     * Comping region edit: changes a comp region's inspector properties in the audio
     * clip's take timeline ({@code VFo.Pt1().eib()} -> bSG; {@code lT2}): Offset
     * ({@code gEc(double)} / {@code MYv()}), Gain ({@code vyf(double)} / {@code WJt()},
     * cube-root-linear domain 0..2 or {@code gainDb}), Position ({@code FMm(double)} / {@code nCr()})
     * and Length ({@code Jfu(double)} / {@code JZG()}). The region is addressed by
     * {@code regionIndex}, a clip-local/global beat inside it, or exact bounds.
     */
    /**
     * Comping read-only map: returns takes (with source events/warp maps and content
     * indexes) and current comp regions for an audio Arrangement clip. Used to measure
     * takes and plan split points.
     */
    private void handleCompTakeRename(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompTakeRename(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleCompTakeTempo(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompTakeTempo(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleCompTakeSetter(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompTakeSetterProbe(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleCompTakeGain(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompTakeGain(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleCompRegions(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        final boolean includeEvents = !has(req, "includeEvents") || bool(req, "includeEvents", true);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.readCompRegionsInfo(host, target, includeEvents));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleCompRegion(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompRegion(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    /**
     * Comping region merge: coalesces two or more adjacent comp regions into one
     * region (inverse of comp split). Regions are addressed by {@code regionIndices}
     * or {@code startRegionIndex}/{@code endRegionIndex}; the merged region inherits
     * the first region's take/offset/gain unless overridden.
     */
    private void handleCompMerge(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeCompMerge(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleClipSplit(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                if (!has(req, "clipIndex") && !has(req, "slot") && !bool(req, "arranger", false)) {
                    req.put("arranger", true);
                }
                AudioEventReflection.Target target = resolveAudioTarget(req, p);
                if (target == null) return;
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeSplit(host, target, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private static String probeTargetKind(Map<String, Object> req) {
        String raw = str(req, "target", str(req, "targetKind", "device"));
        String kind = raw == null ? "device" : raw.trim().toLowerCase(Locale.ROOT);
        if (kind.isEmpty()) kind = "device";
        if ("clip".equals(kind) || "arranger-clip".equals(kind)) kind = "arrangerclip";
        if ("cliplist".equals(kind) || "arranger-clips".equals(kind) || "clips".equals(kind)) {
            kind = "arrangerclips";
        }
        return kind;
    }

    /**
     * Resolve the object graph root for the diagnostic probe/watch endpoints.
     * Targets: device (default), track, document, arrangerClip (aliases clip;
     * trackIndex/trackName + clipIndex, or the selected Arrangement clip when
     * clipIndex is omitted), and arrangerClips (the clip list of a track).
     * Must run on the control-surface thread.
     */
    private ProbeTarget resolveProbeTarget(Map<String, Object> req) {
        ProbeTarget out = new ProbeTarget();
        String kind = probeTargetKind(req);
        switch (kind) {
            case "device": {
                ResolvedTrack rt = resolveTrackOrSelected(req);
                if (rt.index < 0) {
                    out.status = rt.status;
                    out.errorCode = rt.errorCode;
                    out.errorMessage = rt.errorMessage;
                    return out;
                }
                String deviceName = str(req, "deviceName", "").trim();
                boolean hasIndex = has(req, "deviceIndex") || deviceName.isEmpty();
                int deviceIndex = integer(req, "deviceIndex", 0);
                ResolvedDevice rd = resolveDeviceInTrack(rt.index, hasIndex, deviceIndex, deviceName);
                if (rd.status >= 400) {
                    out.status = rd.status;
                    out.errorCode = rd.errorCode;
                    out.errorMessage = rd.errorMessage;
                    return out;
                }
                Object target = AudioEventReflection.trackTarget(rd.device);
                if (target == null) {
                    out.status = 500;
                    out.errorCode = "reflection_unavailable";
                    out.errorMessage = "could not unwrap device target";
                    return out;
                }
                out.kind = "device";
                out.trackIndex = rt.index;
                out.deviceIndex = rd.index;
                out.deviceName = safeDevName(rd.device);
                out.label = "track " + rt.index + " / device " + rd.index + " (" + out.deviceName + ")";
                out.object = target;
                return out;
            }
            case "track": {
                ResolvedTrack rt = resolveTrackOrSelected(req);
                if (rt.index < 0) {
                    out.status = rt.status;
                    out.errorCode = rt.errorCode;
                    out.errorMessage = rt.errorMessage;
                    return out;
                }
                Track t = (Track) trackBank.getItemAt(rt.index);
                Object target = AudioEventReflection.trackTarget(t);
                if (target == null) {
                    out.status = 500;
                    out.errorCode = "reflection_unavailable";
                    out.errorMessage = "could not unwrap TrackProxy target";
                    return out;
                }
                out.kind = "track";
                out.trackIndex = rt.index;
                out.label = "track " + rt.index + " (" + safeTrackName(t) + ")";
                out.object = target;
                return out;
            }
            case "document": {
                Object doc = AudioEventReflection.documentTarget(host);
                if (doc == null) {
                    out.status = 500;
                    out.errorCode = "reflection_unavailable";
                    out.errorMessage = "could not resolve the internal document from the host";
                    return out;
                }
                out.kind = "document";
                out.label = "document";
                out.object = doc;
                return out;
            }
            case "arrangerclip": {
                int clipIndex = integer(req, "clipIndex", -1);
                if (clipIndex >= 0) {
                    ResolvedTrack rt = resolveTrackOrSelected(req);
                    if (rt.index < 0) {
                        out.status = rt.status;
                        out.errorCode = rt.errorCode;
                        out.errorMessage = rt.errorMessage;
                        return out;
                    }
                    Track t = (Track) trackBank.getItemAt(rt.index);
                    Object trackTarget = AudioEventReflection.trackTarget(t);
                    if (trackTarget == null) {
                        out.status = 500;
                        out.errorCode = "reflection_unavailable";
                        out.errorMessage = "could not unwrap TrackProxy target";
                        return out;
                    }
                    Object clip = AudioEventReflection.arrangerClipAt(trackTarget, clipIndex);
                    if (clip == null) {
                        out.status = 404;
                        out.errorCode = "clip_not_found";
                        out.errorMessage = "clipIndex " + clipIndex
                                + " is out of range for the Arrangement clip list on track " + rt.index;
                        return out;
                    }
                    out.kind = "arrangerClip";
                    out.trackIndex = rt.index;
                    out.clipIndex = clipIndex;
                    out.label = "track " + rt.index + " (" + safeTrackName(t) + ") clip " + clipIndex;
                    out.object = clip;
                    return out;
                }
                if (arrangerClip == null || !arrangerClip.exists().get()) {
                    out.status = 404;
                    out.errorCode = "no_clip";
                    out.errorMessage = "no Arrangement clip is selected in the editor "
                            + "(pass trackIndex/trackName + clipIndex for an unselected clip)";
                    return out;
                }
                Object clip = AudioEventReflection.selectedArrangerClipTarget(arrangerClip);
                if (clip == null) {
                    out.status = 404;
                    out.errorCode = "no_clip";
                    out.errorMessage = "could not unwrap the selected Arrangement clip";
                    return out;
                }
                out.kind = "arrangerClip";
                out.arrangerSelected = true;
                try {
                    out.trackIndex = arrangerClip.getTrack().position().get();
                } catch (Throwable ignored) {
                    // best effort metadata
                }
                out.label = "selected Arrangement clip";
                out.object = clip;
                return out;
            }
            case "arrangerclips": {
                ResolvedTrack rt = resolveTrackOrSelected(req);
                if (rt.index < 0) {
                    out.status = rt.status;
                    out.errorCode = rt.errorCode;
                    out.errorMessage = rt.errorMessage;
                    return out;
                }
                Track t = (Track) trackBank.getItemAt(rt.index);
                Object trackTarget = AudioEventReflection.trackTarget(t);
                if (trackTarget == null) {
                    out.status = 500;
                    out.errorCode = "reflection_unavailable";
                    out.errorMessage = "could not unwrap TrackProxy target";
                    return out;
                }
                List<Object> clips = AudioEventReflection.arrangerClipsList(trackTarget);
                if (clips == null) {
                    out.status = 500;
                    out.errorCode = "reflection_unavailable";
                    out.errorMessage = "could not resolve the Arrangement clip list";
                    return out;
                }
                out.kind = "arrangerClips";
                out.trackIndex = rt.index;
                out.label = "track " + rt.index + " (" + safeTrackName(t) + ") clips";
                out.object = clips;
                return out;
            }
            default: {
                out.status = 400;
                out.errorCode = "bad_request";
                out.errorMessage = "target must be device, track, document, arrangerClip, or arrangerClips";
                return out;
            }
        }
    }

    private static String targetMetaJson(String kind, int trackIndex, int deviceIndex, String deviceName,
                                         int clipIndex, boolean arrangerSelected, String label) {
        StringBuilder sb = new StringBuilder();
        sb.append("\"targetKind\":").append(Json.quote(kind));
        if (trackIndex >= 0) sb.append(",\"trackIndex\":").append(trackIndex);
        if (deviceIndex >= 0) sb.append(",\"deviceIndex\":").append(deviceIndex);
        if (deviceName != null && !deviceName.isEmpty()) {
            sb.append(",\"deviceName\":").append(Json.quote(deviceName));
        }
        if (clipIndex >= 0) sb.append(",\"clipIndex\":").append(clipIndex);
        sb.append(",\"arrangerSelected\":").append(arrangerSelected);
        if (label != null && !label.isEmpty()) sb.append(",\"label\":").append(Json.quote(label));
        return sb.toString();
    }

    private static String jsonStringArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(items.get(i)));
        }
        return sb.append(']').toString();
    }

    private void handleDeviceWatch(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        String action = str(req, "action", "snapshot").trim().toLowerCase(Locale.ROOT);
        String id = str(req, "id", "").trim();
        if ("list".equals(action)) {
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"snapshots\":[");
            boolean first = true;
            for (Map.Entry<String, WatchSnapshot> e : watchSnapshots.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                WatchSnapshot w = e.getValue();
                sb.append("{\"id\":").append(Json.quote(e.getKey()))
                        .append(',').append(targetMetaJson(w.targetKind, w.trackIndex, w.deviceIndex,
                                w.deviceName, w.clipIndex, w.arrangerSelected, w.label))
                        .append(",\"paths\":").append(jsonStringArray(w.paths))
                        .append(",\"fields\":").append(jsonStringArray(w.fields))
                        .append(",\"count\":").append(w.values.size()).append('}');
            }
            respond(ex, 200, sb.append("]}").toString());
            return;
        }
        if ("clear".equals(action)) {
            watchSnapshots.clear();
            respond(ex, 200, "{\"ok\":true,\"cleared\":true}");
            return;
        }
        if (!"snapshot".equals(action) && !"diff".equals(action)) {
            respond(ex, 400, err("bad_request", "action must be snapshot, diff, list, or clear"));
            return;
        }
        final WatchSnapshot stored = id.isEmpty() ? null : watchSnapshots.get(id);
        if ("diff".equals(action) && stored == null) {
            respond(ex, 404, err("snapshot_not_found", "no snapshot with id '" + id + "'"));
            return;
        }
        final String pathsRaw = str(req, "paths", "");
        final List<String> paths = new ArrayList<>();
        final List<String> fields = new ArrayList<>();
        if (stored != null) {
            paths.addAll(stored.paths);
            fields.addAll(stored.fields);
        } else {
            if (pathsRaw == null || pathsRaw.isEmpty()) {
                // Legacy default path for device targets; non-device targets default to the root object.
                paths.add("device".equals(probeTargetKind(req)) ? "Kgg" : "");
            } else {
                for (String p : pathsRaw.split(",", -1)) paths.add(p.trim());
            }
            String fieldsRaw = str(req, "fields", "");
            if (fieldsRaw != null && !fieldsRaw.isEmpty()) {
                for (String f : fieldsRaw.split(",", -1)) {
                    String t = f.trim();
                    if (t.startsWith("#")) t = t.substring(1);
                    if (t.endsWith("()")) t = t.substring(0, t.length() - 2);
                    if (!t.isEmpty()) fields.add(t);
                }
            }
        }
        final Set<String> fieldFilter = fields.isEmpty() ? null : new LinkedHashSet<>(fields);
        Resp r = callOnBitwig(p -> {
            try {
                ProbeTarget target;
                if (stored != null) {
                    Map<String, Object> synth = new HashMap<>();
                    synth.put("target", stored.targetKind);
                    if (stored.trackIndex >= 0) synth.put("trackIndex", stored.trackIndex);
                    if (stored.deviceIndex >= 0) synth.put("deviceIndex", stored.deviceIndex);
                    if (stored.deviceName != null && !stored.deviceName.isEmpty()) {
                        synth.put("deviceName", stored.deviceName);
                    }
                    if (stored.clipIndex >= 0) synth.put("clipIndex", stored.clipIndex);
                    if (stored.arrangerSelected) synth.put("arranger", true);
                    target = resolveProbeTarget(synth);
                } else {
                    target = resolveProbeTarget(req);
                }
                if (target.status >= 400) {
                    p.complete(target.status, err(target.errorCode == null ? "bad_request" : target.errorCode,
                            target.errorMessage == null ? "" : target.errorMessage));
                    return;
                }
                final Object obj = target.object;
                if ("snapshot".equals(action)) {
                    onDocument(p, 12000L, () -> {
                        Map<String, String> values = DeviceWatchReflection.capture(obj, paths, fieldFilter);
                        String sid = UUID.randomUUID().toString();
                        WatchSnapshot snap = new WatchSnapshot(target.kind, target.trackIndex, target.deviceIndex,
                                target.deviceName, target.clipIndex, target.arrangerSelected, target.label,
                                fields, paths, values);
                        watchSnapshots.put(sid, snap);
                        StringBuilder sb = new StringBuilder("{\"ok\":true,\"id\":").append(Json.quote(sid))
                                .append(',').append(targetMetaJson(snap.targetKind, snap.trackIndex, snap.deviceIndex,
                                        snap.deviceName, snap.clipIndex, snap.arrangerSelected, snap.label))
                                .append(",\"paths\":").append(jsonStringArray(paths))
                                .append(",\"fields\":").append(jsonStringArray(fields))
                                .append(",\"count\":").append(values.size())
                                .append(",\"values\":{");
                        boolean firstV = true;
                        for (Map.Entry<String, String> e : values.entrySet()) {
                            if (!firstV) sb.append(',');
                            firstV = false;
                            sb.append(Json.quote(e.getKey())).append(':').append(Json.quote(e.getValue()));
                        }
                        sb.append("}}");
                        return new AudioEventReflection.Result(200, sb.toString());
                    });
                } else {
                    onDocument(p, 12000L, () -> {
                        Map<String, String> now = DeviceWatchReflection.capture(obj, paths, fieldFilter);
                        return new AudioEventReflection.Result(200,
                                DeviceWatchReflection.diffJson(stored.values, now));
                    });
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 30000L);
        respond(ex, r.status, r.body);
    }

    private void handleDeviceProbe(HttpExchange ex) throws Exception {
        Map<String, Object> req = Params.requestMap(ex);
        final String path = str(req, "path", "").trim();
        Resp r = callOnBitwig(p -> {
            try {
                ProbeTarget target = resolveProbeTarget(req);
                if (target.status >= 400) {
                    p.complete(target.status, err(target.errorCode == null ? "bad_request" : target.errorCode,
                            target.errorMessage == null ? "" : target.errorMessage));
                    return;
                }
                onDocument(p, 12000L, () -> DeviceProbeReflection.probe(target.object, path));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private Object resolveReflectionDeviceTarget(Map<String, Object> req, Pending p) {
        ResolvedTrack rt = resolveTrackOrSelected(req);
        if (rt.index < 0) {
            p.complete(rt.status, err(rt.errorCode, rt.errorMessage));
            return null;
        }
        String deviceName = str(req, "deviceName", "").trim();
        boolean hasIndex = has(req, "deviceIndex") || deviceName.isEmpty();
        int deviceIndex = integer(req, "deviceIndex", 0);
        ResolvedDevice rd = resolveDeviceInTrack(rt.index, hasIndex, deviceIndex, deviceName);
        if (rd.status >= 400) {
            p.complete(rd.status, err(rd.errorCode, rd.errorMessage));
            return null;
        }
        Object target = AudioEventReflection.trackTarget(rd.device);
        if (target == null) {
            p.complete(500, err("reflection_unavailable", "could not unwrap device target"));
            return null;
        }
        return target;
    }

    private void handleDeviceVoicing(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean isGet = "GET".equalsIgnoreCase(ex.getRequestMethod());
        final boolean apply = !isGet && bool(req, "apply", false);
        final String label = str(req, "label", "MCP: device voicing");
        Resp r = callOnBitwig(p -> {
            try {
                Object target = resolveReflectionDeviceTarget(req, p);
                if (target == null) return;
                if (isGet) {
                    onDocument(p, 12000L, () -> DeviceSettingsReflection.inspectVoicing(target));
                } else {
                    onDocument(p, 12000L,
                            () -> DeviceSettingsReflection.executeVoicing(target, req, apply, label));
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleDeviceModulation(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final boolean isGet = "GET".equalsIgnoreCase(ex.getRequestMethod());
        final boolean assign = !isGet && (has(req, "sourceIndex") || has(req, "sourceShort"));
        final boolean apply = assign && bool(req, "apply", false);
        final int sourceIndex = integer(req, "sourceIndex", -1);
        final String sourceShort = str(req, "sourceShort", "").trim();
        final String parameterKey = str(req, "parameterKey", "").trim();
        final int parameterIndex = integer(req, "parameterIndex", -1);
        final double amount = dbl(req, "amount", 0.0);
        final String transfer = str(req, "transfer", "").trim();
        final String label = str(req, "label", "MCP: route modulation");
        final String paramFilter = str(req, "paramFilter", "").trim();
        final boolean includeParameters = bool(req, "includeParameters", true);
        Resp r = callOnBitwig(p -> {
            try {
                Object target = resolveReflectionDeviceTarget(req, p);
                if (target == null) return;
                if (assign) {
                    onDocument(p, 12000L, () -> DeviceSettingsReflection.assignModulation(
                            target, sourceIndex, sourceShort, parameterKey, parameterIndex,
                            amount, apply, transfer, label));
                } else {
                    onDocument(p, 12000L, () -> DeviceSettingsReflection.inspectModulation(
                            target, paramFilter, includeParameters));
                }
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleArrangerClips(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        final boolean includeEvents = bool(req, "includeEvents", false);
        final boolean filterFlat = has(req, "flatIndex") || has(req, "flatName");
        final boolean filterGroupChild = has(req, "groupChildIndex") || has(req, "groupChildName");
        final boolean filterTrack = filterFlat || filterGroupChild || has(req, "trackName") || has(req, "trackIndex") || has(req, "track");
        Resp r = callOnBitwig(p -> {
            try {
                List<AudioEventReflection.TrackRef> tracks = new ArrayList<>();
                if (filterTrack) {
                    if (filterGroupChild) {
                        int childIdx = resolveGroupChildIndex(req);
                        if (childIdx < 0 || bassGroupChildBank == null) {
                            p.complete(404, err("track_not_found", "groupChildIndex or groupChildName not found"));
                            return;
                        }
                        Track track = (Track) bassGroupChildBank.getItemAt(childIdx);
                        tracks.add(new AudioEventReflection.TrackRef(childIdx, safeTrackName(track),
                                AudioEventReflection.trackTarget(track)));
                    } else if (filterFlat) {
                        int flatIdx = resolveFlatTrackIndex(req);
                        if (flatIdx < 0) {
                            p.complete(404, err("track_not_found", "flatIndex or flatName not found"));
                            return;
                        }
                        Track track = (Track) flatTrackBank.getItemAt(flatIdx);
                        tracks.add(new AudioEventReflection.TrackRef(flatIdx, safeTrackName(track),
                                AudioEventReflection.trackTarget(track)));
                    } else {
                        int trackIdx = resolveTrackIndex(req);
                        if (trackIdx < 0) {
                            p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                            return;
                        }
                        Track track = (Track) trackBank.getItemAt(trackIdx);
                        tracks.add(new AudioEventReflection.TrackRef(trackIdx, track.name().get(),
                                AudioEventReflection.trackTarget(track)));
                    }
                } else {
                    for (int t = 0; t < TRACK_BANK_SIZE; t++) {
                        Track track = (Track) trackBank.getItemAt(t);
                        if (!track.exists().get()) continue;
                        tracks.add(new AudioEventReflection.TrackRef(t, track.name().get(),
                                AudioEventReflection.trackTarget(track)));
                    }
                }
                onDocument(p, 5000L,
                        () -> AudioEventReflection.listArrangerClips(host, tracks, includeEvents));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleArrangerPrint(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET", "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        if (bool(req, "gate", false)) {
            respond(ex, 200, AudioEventReflection.gateStatus(host));
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, err("method_not_allowed", "GET is only allowed with gate=1"));
            return;
        }
        final boolean apply = bool(req, "apply", false);
        Resp r = callOnBitwig(p -> {
            try {
                int trackIdx = resolveTrackIndex(req);
                if (trackIdx < 0) {
                    p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                    return;
                }
                boolean useSourceChild = has(req, "sourceGroupChildIndex") || has(req, "sourceGroupChildName");
                Track targetTrack = (Track) trackBank.getItemAt(trackIdx);
                Object trackTarget = AudioEventReflection.trackTarget(targetTrack);
                String trackName = targetTrack.name().get();
                AudioEventReflection.Target target;
                if (useSourceChild) {
                    int childIdx = resolveGroupChildIndex(req);
                    if (childIdx < 0 || bassGroupChildBank == null) {
                        p.complete(404, err("track_not_found", "sourceGroupChildIndex or sourceGroupChildName not found"));
                        return;
                    }
                    Track srcTrack = (Track) bassGroupChildBank.getItemAt(childIdx);
                    Object srcTarget = AudioEventReflection.trackTarget(srcTrack);
                    if (srcTarget == null) {
                        p.complete(500, err("reflection_error", "source group child track has no internal target"));
                        return;
                    }
                    int srcClipIdx = integer(req, "sourceClipIndex", 0);
                    target = new AudioEventReflection.Target(
                            null, arrangerClip, false, srcTarget, srcClipIdx);
                } else {
                    int slotIndex = integer(req, "slot", -1);
                    if (slotIndex < 0) {
                        p.complete(400, err("bad_request", "slot is required"));
                        return;
                    }
                    ClipLauncherSlotBank slots = targetTrack.clipLauncherSlotBank();
                    if (slotIndex >= slots.getSizeOfBank()) {
                        p.complete(400, err("invalid_slot", "slot must be 0.." + (slots.getSizeOfBank() - 1)));
                        return;
                    }
                    ClipLauncherSlot slot = (ClipLauncherSlot) slots.getItemAt(slotIndex);
                    if (!slot.hasContent().get()) {
                        p.complete(404, err("no_clip", "slot " + slotIndex + " has no clip on '"
                                + targetTrack.name().get() + "'"));
                        return;
                    }
                    target = new AudioEventReflection.Target(
                            slot, arrangerClip, false, null, -1);
                }
                onDocument(p, 12000L,
                        () -> AudioEventReflection.executeOfflinePrint(
                                host, target, trackTarget, trackIdx, trackName, apply, req));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 15000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // Flat (all nested) tracks, device delete, device layers, app actions
    // ------------------------------------------------------------------

    private int resolveGroupChildIndex(Map<String, Object> req) {
        if (bassGroupChildBank == null) return -1;
        String idxKey = has(req, "groupChildIndex") ? "groupChildIndex"
                : (has(req, "copyFromGroupChildIndex") ? "copyFromGroupChildIndex"
                : (has(req, "sourceGroupChildIndex") ? "sourceGroupChildIndex" : null));
        if (idxKey != null) {
            int idx = integer(req, idxKey, -1);
            if (idx >= 0 && idx < bassGroupChildBank.getSizeOfBank()) {
                Track t = (Track) bassGroupChildBank.getItemAt(idx);
                try {
                    if (t.exists().get()) return idx;
                } catch (Throwable ignored) {
                    // continue
                }
            }
            return -1;
        }
        String nameKey = has(req, "groupChildName") ? "groupChildName"
                : (has(req, "copyFromGroupChildName") ? "copyFromGroupChildName"
                : (has(req, "sourceGroupChildName") ? "sourceGroupChildName" : null));
        String name = nameKey == null ? "" : str(req, nameKey, "");
        if (!name.isEmpty()) {
            for (int i = 0; i < bassGroupChildBank.getSizeOfBank(); i++) {
                Track t = (Track) bassGroupChildBank.getItemAt(i);
                try {
                    if (t.exists().get() && name.equalsIgnoreCase(t.name().get())) return i;
                } catch (Throwable ignored) {
                    // continue
                }
            }
        }
        return -1;
    }

    private int resolveFlatTrackIndex(Map<String, Object> req) {
        if (has(req, "flatIndex")) {
            int idx = integer(req, "flatIndex", -1);
            if (idx >= 0 && idx < FLAT_BANK_SIZE) {
                Track t = (Track) flatTrackBank.getItemAt(idx);
                try {
                    if (t.exists().get()) return idx;
                } catch (Throwable ignored) {
                    // continue
                }
            }
            return -1;
        }
        String name = str(req, "flatName", "");
        if (!name.isEmpty()) {
            for (int i = 0; i < FLAT_BANK_SIZE; i++) {
                Track t = (Track) flatTrackBank.getItemAt(i);
                try {
                    if (t.exists().get() && name.equalsIgnoreCase(t.name().get())) return i;
                } catch (Throwable ignored) {
                    // continue
                }
            }
        }
        return -1;
    }

    private int countDevices(DeviceBank db) {
        if (db == null) return 0;
        int count = 0;
        for (int d = 0; d < db.getSizeOfBank(); d++) {
            Device dev = (Device) db.getItemAt(d);
            try {
                if (dev.exists().get()) count++;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return count;
    }

    private String devicesArrayJson(DeviceBank db) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        if (db != null) {
            for (int d = 0; d < db.getSizeOfBank(); d++) {
                Device dev = (Device) db.getItemAt(d);
                try {
                    if (!dev.exists().get()) continue;
                } catch (Throwable ignored) {
                    continue;
                }
                String name = safeDevName(dev);
                String type = deviceTypeString(dev);
                String preset = "";
                try {
                    String pn = dev.presetName().get();
                    preset = pn == null ? "" : pn;
                } catch (Throwable ignored) {
                    // best effort
                }
                boolean enabled = false;
                try {
                    enabled = dev.isEnabled().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                boolean hasLayers = false;
                try {
                    hasLayers = dev.hasLayers().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"index\":").append(d)
                        .append(",\"name\":").append(Json.quote(name))
                        .append(",\"preset\":").append(Json.quote(preset))
                        .append(",\"type\":").append(Json.quote(type))
                        .append(",\"category\":").append(Json.quote(deviceCategory(dev, type)))
                        .append(",\"enabled\":").append(enabled)
                        .append(",\"hasLayers\":").append(hasLayers)
                        .append('}');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    private void handleFlatTracks(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            try {
                IdentityHashMap<Object, Integer> targetToIndex = new IdentityHashMap<>();
                for (int t = 0; t < FLAT_BANK_SIZE; t++) {
                    Track track = (Track) flatTrackBank.getItemAt(t);
                    try {
                        if (!track.exists().get()) continue;
                    } catch (Throwable ignored) {
                        continue;
                    }
                    Object target = AudioEventReflection.trackTarget(track);
                    if (target != null) targetToIndex.put(target, t);
                }
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":true,\"tracks\":[");
                boolean first = true;
                for (int t = 0; t < FLAT_BANK_SIZE; t++) {
                    Track track = (Track) flatTrackBank.getItemAt(t);
                    boolean exists = false;
                    try {
                        exists = track.exists().get();
                    } catch (Throwable ignored) {
                        exists = false;
                    }
                    if (!exists) continue;
                    int parentGroup = -1;
                    String parentGroupName = "";
                    try {
                        Object target = AudioEventReflection.trackTarget(track);
                        if (target != null) {
                            Object parent = TrackGroupReflection.parentOf(target, host.getClass().getClassLoader());
                            Integer pi = parent == null ? null : targetToIndex.get(parent);
                            if (pi != null && pi != t) {
                                parentGroup = pi;
                                parentGroupName = safeTrackName((Track) flatTrackBank.getItemAt(pi));
                            }
                        }
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    boolean mute = false;
                    boolean solo = false;
                    double volume = Double.NaN;
                    String volDisplayed = "";
                    try {
                        mute = track.mute().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        solo = track.solo().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        volume = track.volume().value().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        String vd = track.volume().displayedValue().get();
                        volDisplayed = vd == null ? "" : vd;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (!first) sb.append(',');
                    first = false;
                    sb.append("{\"index\":").append(t)
                            .append(",\"name\":").append(Json.quote(safeTrackName(track)))
                            .append(",\"type\":").append(Json.quote(safeTrackType(track)))
                            .append(",\"mute\":").append(mute)
                            .append(",\"solo\":").append(solo)
                            .append(",\"volume\":").append(fmt(volume))
                            .append(",\"volumeDisplayed\":").append(Json.quote(volDisplayed))
                            .append(",\"parentGroupIndex\":").append(parentGroup >= 0 ? String.valueOf(parentGroup) : "null")
                            .append(",\"parentGroupName\":").append(parentGroup >= 0 ? Json.quote(parentGroupName) : "null")
                            .append(",\"devices\":").append(devicesArrayJson(flatDeviceBanks[t]))
                            .append('}');
                }
                sb.append("]}");
                p.complete(sb.toString());
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    private void handleGroupChildren(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Resp r = callOnBitwig(p -> {
            try {
                if (bassGroupChildBank == null || bassGroupChildDeviceBanks == null) {
                    p.complete(409, err("group_unavailable", "bass group child bank not initialized"));
                    return;
                }
                boolean expanded = false;
                try {
                    expanded = ((Track) trackBank.getItemAt(4)).isGroupExpanded().get();
                } catch (Throwable ignored) {
                    // best effort
                }
                StringBuilder sb = new StringBuilder();
                sb.append("{\"ok\":true,\"groupIndex\":4,\"expanded\":").append(expanded)
                        .append(",\"tracks\":[");
                boolean first = true;
                for (int t = 0; t < 8; t++) {
                    Track track = (Track) bassGroupChildBank.getItemAt(t);
                    boolean exists = false;
                    try {
                        exists = track.exists().get();
                    } catch (Throwable ignored) {
                        exists = false;
                    }
                    if (!exists) continue;
                    boolean mute = false;
                    boolean solo = false;
                    double volume = Double.NaN;
                    String volDisplayed = "";
                    try {
                        mute = track.mute().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        solo = track.solo().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        volume = track.volume().value().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    try {
                        String vd = track.volume().displayedValue().get();
                        volDisplayed = vd == null ? "" : vd;
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (!first) sb.append(',');
                    first = false;
                    sb.append("{\"index\":").append(t)
                            .append(",\"name\":").append(Json.quote(safeTrackName(track)))
                            .append(",\"type\":").append(Json.quote(safeTrackType(track)))
                            .append(",\"mute\":").append(mute)
                            .append(",\"solo\":").append(solo)
                            .append(",\"volume\":").append(fmt(volume))
                            .append(",\"volumeDisplayed\":").append(Json.quote(volDisplayed))
                            .append(",\"devices\":").append(devicesArrayJson(bassGroupChildDeviceBanks[t]))
                            .append('}');
                }
                sb.append("]}");
                p.complete(sb.toString());
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleDeviceDelete(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            try {
                boolean flat = has(req, "flatIndex") || has(req, "flatName");
                int trackIdx;
                Track track;
                DeviceBank db;
                if (flat) {
                    trackIdx = resolveFlatTrackIndex(req);
                    if (trackIdx < 0) {
                        p.complete(404, err("track_not_found", "flatIndex or flatName not found"));
                        return;
                    }
                    track = (Track) flatTrackBank.getItemAt(trackIdx);
                    db = flatDeviceBanks[trackIdx];
                } else {
                    trackIdx = resolveTrackIndex(req);
                    if (trackIdx < 0) {
                        p.complete(404, err("track_not_found", "trackName or trackIndex not found"));
                        return;
                    }
                    track = (Track) trackBank.getItemAt(trackIdx);
                    db = trackDeviceBanks[trackIdx];
                }
                if (db == null) {
                    p.complete(409, err("precondition_failed", "track has no device bank"));
                    return;
                }
                int deviceIdx = -1;
                if (has(req, "deviceIndex")) {
                    deviceIdx = integer(req, "deviceIndex", -1);
                } else {
                    String wanted = str(req, "deviceName", "").trim();
                    if (!wanted.isEmpty()) {
                        for (int d = 0; d < db.getSizeOfBank(); d++) {
                            Device cand = (Device) db.getItemAt(d);
                            try {
                                if (cand.exists().get() && wanted.equalsIgnoreCase(safeDevName(cand))) {
                                    deviceIdx = d;
                                    break;
                                }
                            } catch (Throwable ignored) {
                                // continue
                            }
                        }
                    }
                }
                if (deviceIdx < 0 || deviceIdx >= db.getSizeOfBank()) {
                    p.complete(404, err("device_not_found", "deviceIndex or deviceName not found"));
                    return;
                }
                Device dev = (Device) db.getItemAt(deviceIdx);
                if (!dev.exists().get()) {
                    p.complete(404, err("device_not_found", "no device at index " + deviceIdx));
                    return;
                }
                final String devName = safeDevName(dev);
                final int before = countDevices(db);
                final int deletedIdx = deviceIdx;
                final Track deletedTrack = track;
                final DeviceBank deletedDb = db;
                dev.deleteObject();
                long deadline = System.currentTimeMillis() + TRACK_OP_TIMEOUT_MS;
                poll(p, deadline,
                        () -> countDevices(db) < before,
                        40L,
                        () -> later(p, 140L, () -> {
                            try {
                                p.complete("{\"ok\":true,\"trackIndex\":" + trackIdx
                                        + ",\"trackName\":" + Json.quote(safeTrackName(deletedTrack))
                                        + ",\"deletedDeviceIndex\":" + deletedIdx
                                        + ",\"deletedDeviceName\":" + Json.quote(devName)
                                        + ",\"devicesBefore\":" + before
                                        + ",\"devicesAfter\":" + countDevices(deletedDb)
                                        + ",\"verified\":" + (countDevices(deletedDb) < before)
                                        + ",\"devices\":" + devicesArrayJson(deletedDb) + "}");
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        }),
                        () -> p.complete(504, err("timeout", "timed out waiting for device removal")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    // ------------------------------------------------------------------
    // Device Layer endpoints (Track 5 / device 0 Instrument Layer)
    // ------------------------------------------------------------------

    private boolean requireBassLayers(Pending p) {
        if (bassLayerBank == null || bassLayerDeviceBanks == null) {
            p.complete(409, err("layer_unavailable",
                    "no layer bank initialized for Track 5 device 0 (initError=" + bassLayerInitError + ")"));
            return false;
        }
        return true;
    }

    private DeviceLayer bassLayer(int layerIndex) {
        return (DeviceLayer) bassLayerBank.getItemAt(layerIndex);
    }

    private boolean validateLayerTarget(Pending p, Map<String, Object> req) {
        if (!requireBassLayers(p)) return false;
        if (has(req, "trackIndex")) {
            int ti = integer(req, "trackIndex", -1);
            if (ti != BASS_LAYER_TRACK_INDEX) {
                p.complete(404, err("layer_target_unsupported",
                        "layer endpoints are initialized for trackIndex " + BASS_LAYER_TRACK_INDEX));
                return false;
            }
        }
        if (has(req, "deviceIndex")) {
            int di = integer(req, "deviceIndex", -1);
            if (di != BASS_LAYER_DEVICE_INDEX) {
                p.complete(404, err("layer_target_unsupported",
                        "layer endpoints are initialized for deviceIndex " + BASS_LAYER_DEVICE_INDEX));
                return false;
            }
        }
        return true;
    }

    private String layersRootJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"trackIndex\":").append(BASS_LAYER_TRACK_INDEX)
                .append(",\"deviceIndex\":").append(BASS_LAYER_DEVICE_INDEX)
                .append(",\"layers\":[");
        boolean first = true;
        for (int li = 0; li < LAYER_BANK_SIZE; li++) {
            DeviceLayer layer = bassLayer(li);
            boolean exists = false;
            try {
                exists = layer.exists().get();
            } catch (Throwable ignored) {
                exists = false;
            }
            if (!exists) continue;
            if (!first) sb.append(',');
            first = false;
            String lname = "";
            try {
                String n = layer.name().get();
                lname = n == null ? "" : n;
            } catch (Throwable ignored) {
                // best effort
            }
            double lvol = Double.NaN;
            String ldisp = "";
            boolean lmute = false;
            boolean lsolo = false;
            try {
                lvol = layer.volume().value().get();
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                String ds = layer.volume().displayedValue().get();
                ldisp = ds == null ? "" : ds;
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                lmute = layer.mute().get();
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                lsolo = layer.solo().get();
            } catch (Throwable ignored) {
                // best effort
            }
            sb.append("{\"layerIndex\":").append(li)
                    .append(",\"name\":").append(Json.quote(lname))
                    .append(",\"volume\":").append(fmt(lvol))
                    .append(",\"volumeDisplayed\":").append(Json.quote(ldisp))
                    .append(",\"mute\":").append(lmute)
                    .append(",\"solo\":").append(lsolo)
                    .append(",\"devices\":").append(devicesArrayJson(bassLayerDeviceBanks[li]))
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private void handleDeviceLayers(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            try {
                if (!validateLayerTarget(p, req)) return;
                later(p, 140L, () -> {
                    try {
                        p.complete(layersRootJson());
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private int existingLayerCount() {
        int count = 0;
        for (int li = 0; li < LAYER_BANK_SIZE; li++) {
            DeviceLayer l = bassLayer(li);
            try {
                if (l.exists().get()) count++;
            } catch (Throwable ignored) {
                // best effort
            }
        }
        return count;
    }

    private void handleLayerAdd(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        Resp r = callOnBitwig(p -> {
            try {
                if (!validateLayerTarget(p, req)) return;
                final int before = existingLayerCount();
                Device dev = (Device) trackDeviceBanks[BASS_LAYER_TRACK_INDEX].getItemAt(BASS_LAYER_DEVICE_INDEX);
                Object target = LayerReflection.targetOf(dev);
                if (target == null) {
                    p.complete(501, err("reflection_unavailable", "could not unwrap Instrument Layer device target"));
                    return;
                }
                CompletableFuture<AudioEventReflection.Result> done = new CompletableFuture<>();
                try {
                    HostGate.inspect(host);
                    AudioEventReflection.runOnDocumentThread(() -> {
                        repairStaleListenersBestEffort();
                        try {
                            Object document = LayerReflection.documentOf(target);
                            UndoTransaction tx = null;
                            if (document != null) {
                                try {
                                    tx = UndoTransaction.begin(document, "Add Layer");
                                } catch (Throwable ignored) {
                                    tx = null;
                                }
                            }
                            try {
                                LayerReflection.addLayer(target);
                            } catch (Throwable t) {
                                if (tx != null) tx.abortQuietly();
                                throw t;
                            }
                            if (tx != null) tx.commit();
                            done.complete(new AudioEventReflection.Result(200, "{\"ok\":true}"));
                        } catch (Throwable t) {
                            Throwable cause = t;
                            while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
                                cause = cause.getCause();
                            }
                            StringBuilder detail = new StringBuilder();
                            detail.append(cause.getClass().getName()).append(": ").append(cause.getMessage());
                            StackTraceElement[] trace = cause.getStackTrace();
                            for (int i = 0; i < Math.min(4, trace.length); i++) {
                                detail.append(" | ").append(trace[i]);
                            }
                            done.complete(new AudioEventReflection.Result(500,
                                    err("layer_add_failed", detail.toString())));
                        }
                    });
                } catch (Throwable t) {
                    p.complete(501, err("reflection_unavailable", t.getClass().getSimpleName() + ": " + t.getMessage()));
                    return;
                }
                long deadline = System.currentTimeMillis() + 6000L;
                poll(p, deadline,
                        done::isDone,
                        30L,
                        () -> {
                            AudioEventReflection.Result res = done.get();
                            if (res.status >= 400) {
                                p.complete(res.status, res.body);
                                return;
                            }
                            later(p, 500L, () -> {
                                try {
                                    int after = existingLayerCount();
                                    String base = layersRootJson();
                                    p.complete(base.substring(0, base.length() - 1)
                                            + ",\"layersBefore\":" + before
                                            + ",\"layersAfter\":" + after
                                            + ",\"added\":" + (after > before) + "}");
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            });
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for document thread layer add")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void handleLayerState(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int layerIndex = integer(req, "layerIndex", -1);
        if (layerIndex < 0 || layerIndex >= LAYER_BANK_SIZE) {
            respond(ex, 400, err("bad_request", "layerIndex must be 0.." + (LAYER_BANK_SIZE - 1)));
            return;
        }
        final boolean hasVolume = has(req, "volume");
        final double volume = hasVolume ? dbl(req, "volume", Double.NaN) : Double.NaN;
        if (hasVolume && (!Double.isFinite(volume) || volume < 0.0 || volume > 1.0)) {
            respond(ex, 400, err("bad_request", "volume must be a normalized number 0..1"));
            return;
        }
        final boolean hasMute = has(req, "mute");
        final boolean mute = hasMute && bool(req, "mute", false);
        final boolean hasSolo = has(req, "solo");
        final boolean solo = hasSolo && bool(req, "solo", false);
        final String name = str(req, "name", "");
        Resp r = callOnBitwig(p -> {
            try {
                if (!validateLayerTarget(p, req)) return;
                DeviceLayer layer = bassLayer(layerIndex);
                if (!layer.exists().get()) {
                    p.complete(404, err("layer_not_found", "no layer at index " + layerIndex));
                    return;
                }
                if (hasVolume) layer.volume().value().setImmediately(volume);
                if (hasMute) layer.mute().set(mute);
                if (hasSolo) layer.solo().set(solo);
                if (!name.isEmpty()) layer.name().set(name);
                later(p, 220L, () -> {
                    try {
                        double observed = Double.NaN;
                        String disp = "";
                        boolean omute = false;
                        try {
                            observed = layer.volume().value().get();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        try {
                            String ds = layer.volume().displayedValue().get();
                            disp = ds == null ? "" : ds;
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        try {
                            omute = layer.mute().get();
                        } catch (Throwable ignored) {
                            // best effort
                        }
                        boolean verified = (!hasVolume || (Double.isFinite(observed) && Math.abs(observed - volume) <= 1e-3))
                                && (!hasMute || omute == mute);
                        p.complete("{\"ok\":true,\"layerIndex\":" + layerIndex
                                + ",\"requested\":{\"volume\":" + fmt(volume)
                                + ",\"mute\":" + mute + "}"
                                + ",\"volume\":" + fmt(observed)
                                + ",\"volumeDisplayed\":" + Json.quote(disp)
                                + ",\"mute\":" + omute
                                + ",\"verified\":" + verified + "}");
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void handleLayerDevice(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int layerIndex = integer(req, "layerIndex", -1);
        if (layerIndex < 0 || layerIndex >= LAYER_BANK_SIZE) {
            respond(ex, 400, err("bad_request", "layerIndex must be 0.." + (LAYER_BANK_SIZE - 1)));
            return;
        }
        final String position = str(req, "position", "end").trim().toLowerCase();
        if (!position.equals("start") && !position.equals("end")) {
            respond(ex, 400, err("bad_request", "position must be start or end"));
            return;
        }
        final String deviceUuidVal = str(req, "deviceUuid", "").trim();
        final String filePathVal = str(req, "filePath", "").trim();
        final boolean copy = has(req, "copyFromFlatIndex") || has(req, "copyFromTrackIndex")
                || has(req, "copyFromGroupChildIndex") || has(req, "copyFromGroupChildName");
        int kinds = (deviceUuidVal.isEmpty() ? 0 : 1) + (filePathVal.isEmpty() ? 0 : 1) + (copy ? 1 : 0);
        if (kinds != 1) {
            respond(ex, 400, err("bad_request", "pass exactly one of deviceUuid, filePath, or copyFrom* source"));
            return;
        }
        final UUID deviceUuid;
        if (!deviceUuidVal.isEmpty()) {
            try {
                deviceUuid = UUID.fromString(deviceUuidVal);
            } catch (IllegalArgumentException e) {
                respond(ex, 400, err("bad_request", "deviceUuid is not a valid UUID: " + deviceUuidVal));
                return;
            }
        } else {
            deviceUuid = null;
        }
        final List<Integer> srcIndices = new ArrayList<>();
        if (copy) {
            if (has(req, "copyFromDeviceIndexes")) {
                try {
                    List<Object> arr = MiniJson.asList(req.get("copyFromDeviceIndexes"));
                    for (Object o : arr) srcIndices.add(MiniJson.asInt(o, -1));
                } catch (Throwable t) {
                    respond(ex, 400, err("bad_request", "copyFromDeviceIndexes must be an array of device indices"));
                    return;
                }
            } else if (has(req, "copyFromDeviceIndex")) {
                srcIndices.add(integer(req, "copyFromDeviceIndex", -1));
            } else {
                respond(ex, 400, err("bad_request", "copyFromDeviceIndexes or copyFromDeviceIndex is required"));
                return;
            }
            if (srcIndices.isEmpty()) {
                respond(ex, 400, err("bad_request", "copyFromDeviceIndexes must not be empty"));
                return;
            }
        }
        Resp r = callOnBitwig(p -> {
            try {
                if (!validateLayerTarget(p, req)) return;
                DeviceLayer layer = bassLayer(layerIndex);
                if (!layer.exists().get()) {
                    p.complete(404, err("layer_not_found", "no layer at index " + layerIndex));
                    return;
                }
                InsertionPoint ip = position.equals("start")
                        ? layer.startOfDeviceChainInsertionPoint()
                        : layer.endOfDeviceChainInsertionPoint();
                if (ip == null) {
                    p.complete(409, err("precondition_failed", "layer has no device-chain insertion point"));
                    return;
                }
                DeviceBank layerDb = bassLayerDeviceBanks[layerIndex];
                final int before = countDevices(layerDb);
                if (deviceUuid != null) {
                    ip.insertBitwigDevice(deviceUuid);
                } else if (!filePathVal.isEmpty()) {
                    ip.insertFile(filePathVal);
                } else {
                    DeviceBank srcDb;
                    if (has(req, "copyFromGroupChildIndex") || has(req, "copyFromGroupChildName")) {
                        int ci = resolveGroupChildIndex(req);
                        if (ci < 0 || bassGroupChildBank == null) {
                            p.complete(404, err("track_not_found", "copyFromGroupChildIndex or copyFromGroupChildName not found"));
                            return;
                        }
                        Track st = (Track) bassGroupChildBank.getItemAt(ci);
                        if (!st.exists().get()) {
                            p.complete(404, err("track_not_found", "group child track does not exist"));
                            return;
                        }
                        srcDb = bassGroupChildDeviceBanks[ci];
                    } else if (has(req, "copyFromFlatIndex")) {
                        int fi = integer(req, "copyFromFlatIndex", -1);
                        if (fi < 0 || fi >= FLAT_BANK_SIZE) {
                            p.complete(400, err("bad_request", "copyFromFlatIndex out of range"));
                            return;
                        }
                        Track st = (Track) flatTrackBank.getItemAt(fi);
                        if (!st.exists().get()) {
                            p.complete(404, err("track_not_found", "no flat track at index " + fi));
                            return;
                        }
                        srcDb = flatDeviceBanks[fi];
                    } else {
                        int ti = integer(req, "copyFromTrackIndex", -1);
                        if (ti < 0 || ti >= TRACK_BANK_SIZE) {
                            p.complete(400, err("bad_request", "copyFromTrackIndex out of range"));
                            return;
                        }
                        Track st = (Track) trackBank.getItemAt(ti);
                        if (!st.exists().get()) {
                            p.complete(404, err("track_not_found", "no track at index " + ti));
                            return;
                        }
                        srcDb = trackDeviceBanks[ti];
                    }
                    List<Device> srcDevices = new ArrayList<>();
                    for (int di : srcIndices) {
                        if (di < 0 || di >= srcDb.getSizeOfBank()) {
                            p.complete(400, err("bad_request", "source deviceIndex out of range: " + di));
                            return;
                        }
                        Device sd = (Device) srcDb.getItemAt(di);
                        if (!sd.exists().get()) {
                            p.complete(404, err("device_not_found", "no source device at index " + di));
                            return;
                        }
                        srcDevices.add(sd);
                    }
                    ip.copyDevices(srcDevices.toArray(new Device[0]));
                }
                final int added = copy ? srcIndices.size() : 1;
                long deadline = System.currentTimeMillis() + 4000L;
                poll(p, deadline,
                        () -> countDevices(layerDb) >= before + added,
                        50L,
                        () -> later(p, 220L, () -> {
                            try {
                                int after = countDevices(layerDb);
                                p.complete("{\"ok\":true,\"layerIndex\":" + layerIndex
                                        + ",\"position\":" + Json.quote(position)
                                        + ",\"devicesBefore\":" + before
                                        + ",\"devicesAfter\":" + after
                                        + ",\"verified\":" + (after >= before + added)
                                        + ",\"devices\":" + devicesArrayJson(layerDb) + "}");
                            } catch (Throwable t) {
                                p.fail(t);
                            }
                        }),
                        () -> p.complete(500, err("layer_device_insert_timeout",
                                "layer device insert not reflected within 4s (devices before=" + before + ")")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void withNestedDevice(Pending p, int layerIndex, int deviceInLayer, Act onReady) {
        try {
            if (bassLayerBank == null || bassLayerDeviceBanks == null) {
                p.complete(409, err("layer_unavailable", "no layer bank initialized for Track 5 device 0"));
                return;
            }
            if (layerIndex < 0 || layerIndex >= LAYER_BANK_SIZE) {
                p.complete(400, err("bad_request", "layerIndex must be 0.." + (LAYER_BANK_SIZE - 1)));
                return;
            }
            DeviceLayer layer = bassLayer(layerIndex);
            if (!layer.exists().get()) {
                p.complete(404, err("layer_not_found", "no layer at index " + layerIndex));
                return;
            }
            DeviceBank ldb = bassLayerDeviceBanks[layerIndex];
            if (deviceInLayer < 0 || deviceInLayer >= ldb.getSizeOfBank()) {
                p.complete(400, err("bad_request", "deviceInLayer out of range: " + deviceInLayer));
                return;
            }
            Device nested = (Device) ldb.getItemAt(deviceInLayer);
            if (!nested.exists().get()) {
                p.complete(404, err("device_not_found", "no device in layer " + layerIndex + " at " + deviceInLayer));
                return;
            }
            final String nestedName = safeDevName(nested);
            Track target = (Track) trackBank.getItemAt(BASS_LAYER_TRACK_INDEX);
            final String trackName = safeTrackName(target);
            devTrack.selectChannel(target);
            long deadline = System.currentTimeMillis() + FOCUS_PHASE_MS;
            poll(p, deadline,
                    () -> trackName.equals(devTrack.name().get()),
                    30L,
                    () -> later(p, 180L, () -> {
                        try {
                            devDevice.selectDevice(nested);
                            long d2 = System.currentTimeMillis() + FOCUS_PHASE_MS;
                            poll(p, d2,
                                    () -> devDevice.exists().get() && nestedName.equals(safeDevName(devDevice)),
                                    30L,
                                    () -> later(p, 180L, onReady),
                                    () -> p.complete(504, err("timeout",
                                            "timed out focusing nested device '" + nestedName + "'")));
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    }),
                    () -> p.complete(504, err("timeout", "timed out selecting track '" + trackName + "'")));
        } catch (Throwable t) {
            p.fail(t);
        }
    }

    private String nestedParamSummaryJson(int layerIndex, int deviceInLayer) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"layerIndex\":").append(layerIndex)
                .append(",\"deviceInLayer\":").append(deviceInLayer)
                .append(",\"deviceName\":").append(Json.quote(safeDevName(devDevice)));
        String[] pageNames = new String[0];
        int pageCount = 0;
        int selectedPage = -1;
        try {
            String[] pn = devRemoteControls.pageNames().get();
            if (pn != null) pageNames = pn;
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            pageCount = devRemoteControls.pageCount().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            selectedPage = devRemoteControls.selectedPageIndex().get();
        } catch (Throwable ignored) {
            // best effort
        }
        sb.append(",\"pageNames\":[");
        for (int i = 0; i < pageNames.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(Json.quote(pageNames[i] == null ? "" : pageNames[i]));
        }
        sb.append("],\"pageCount\":").append(pageCount)
                .append(",\"selectedPageIndex\":").append(selectedPage)
                .append(",\"parameters\":[");
        List<ParamInfo> params = readRemoteParameters();
        for (int i = 0; i < params.size(); i++) {
            ParamInfo pi = params.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"index\":").append(pi.index)
                    .append(",\"name\":").append(Json.quote(pi.name == null ? "" : pi.name))
                    .append(",\"value\":").append(fmt(pi.value))
                    .append(",\"displayed\":").append(Json.quote(pi.displayed == null ? "" : pi.displayed))
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private void handleLayerParam(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        boolean isGet = "GET".equalsIgnoreCase(method);
        if (!isGet && !"POST".equalsIgnoreCase(method)) {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
            return;
        }
        Map<String, Object> req = Params.requestMap(ex);
        final int layerIndex = integer(req, "layerIndex", -1);
        if (layerIndex < 0 || layerIndex >= LAYER_BANK_SIZE) {
            respond(ex, 400, err("bad_request", "layerIndex must be 0.." + (LAYER_BANK_SIZE - 1)));
            return;
        }
        final int deviceInLayer = integer(req, "deviceInLayer", 0);
        if (deviceInLayer < 0 || deviceInLayer >= DEVICE_BANK_SIZE) {
            respond(ex, 400, err("bad_request", "deviceInLayer must be 0.." + (DEVICE_BANK_SIZE - 1)));
            return;
        }
        final boolean hasPageIndex = has(req, "pageIndex");
        final int pageIndexVal = hasPageIndex ? integer(req, "pageIndex", -1) : -1;
        if (hasPageIndex && pageIndexVal < 0) {
            respond(ex, 400, err("bad_request", "pageIndex must be >= 0"));
            return;
        }
        if (isGet) {
            Resp r = callOnBitwig(p -> withNestedDevice(p, layerIndex, deviceInLayer, () -> {
                if (hasPageIndex) {
                    int pc = 1;
                    try {
                        pc = Math.max(1, devRemoteControls.pageCount().get());
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (pageIndexVal >= pc) {
                        p.complete(404, err("page_not_found", "pageIndex must be 0.." + (pc - 1)));
                        return;
                    }
                    int cur = -1;
                    try {
                        cur = devRemoteControls.selectedPageIndex().get();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    if (cur != pageIndexVal) {
                        try {
                            devRemoteControls.selectedPageIndex().set(pageIndexVal);
                        } catch (Throwable ignored) {
                            // best effort
                        }
                    }
                }
                later(p, hasPageIndex ? 320L : 140L, () -> {
                    try {
                        p.complete(nestedParamSummaryJson(layerIndex, deviceInLayer));
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            }), 25000L);
            respond(ex, r.status, r.body);
            return;
        }
        final boolean hasValue = has(req, "value");
        final double value = hasValue ? dbl(req, "value", Double.NaN) : Double.NaN;
        if (!hasValue || !Double.isFinite(value) || value < 0.0 || value > 1.0) {
            respond(ex, 400, err("bad_request", "value must be a normalized number 0..1"));
            return;
        }
        final boolean hasExpected = has(req, "expectedCurrent");
        final double expected = hasExpected ? dbl(req, "expectedCurrent", Double.NaN) : Double.NaN;
        if (hasExpected && (!Double.isFinite(expected) || expected < 0.0 || expected > 1.0)) {
            respond(ex, 400, err("bad_request", "expectedCurrent must be a normalized number 0..1"));
            return;
        }
        final boolean hasParamIndex = has(req, "paramIndex");
        final int paramIndexVal = hasParamIndex ? integer(req, "paramIndex", -1) : -1;
        if (hasParamIndex && paramIndexVal < 0) {
            respond(ex, 400, err("bad_request", "paramIndex must be >= 0"));
            return;
        }
        final String paramNameVal = str(req, "paramName", "");
        if (!hasParamIndex && (paramNameVal == null || paramNameVal.trim().isEmpty())) {
            respond(ex, 400, err("bad_request", "paramIndex or paramName is required"));
            return;
        }
        Resp r = callOnBitwig(p -> withNestedDevice(p, layerIndex, deviceInLayer, () -> {
            try {
                Device nested = (Device) bassLayerDeviceBanks[layerIndex].getItemAt(deviceInLayer);
                Track track = (Track) trackBank.getItemAt(BASS_LAYER_TRACK_INDEX);
                applyDeviceParam(p, BASS_LAYER_TRACK_INDEX, safeTrackName(track), deviceInLayer, nested,
                        value, hasExpected, expected,
                        hasParamIndex, paramIndexVal, paramNameVal,
                        hasPageIndex, pageIndexVal);
            } catch (Throwable t) {
                p.fail(t);
            }
        }), 25000L);
        respond(ex, r.status, r.body);
    }

    private void handleLayerAutomation(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int layerIndex = integer(req, "layerIndex", -1);
        if (layerIndex < 0 || layerIndex >= LAYER_BANK_SIZE) {
            respond(ex, 400, err("bad_request", "layerIndex must be 0.." + (LAYER_BANK_SIZE - 1)));
            return;
        }
        final String parameter = str(req, "parameter", "mute").trim().toLowerCase();
        if (!parameter.isEmpty() && !parameter.equals("mute")) {
            respond(ex, 400, err("bad_request", "only parameter=mute is supported"));
            return;
        }
        if (!has(req, "points")) {
            respond(ex, 400, err("bad_request", "points array is required"));
            return;
        }
        final List<double[]> points = new ArrayList<>();
        try {
            List<Object> arr = MiniJson.asList(req.get("points"));
            double lastTime = -1.0;
            for (Object o : arr) {
                Map<String, Object> pm = MiniJson.asObject(o);
                double time = MiniJson.asDouble(pm.get("time"), Double.NaN);
                Object rawVal = pm.get("value");
                double value;
                if (rawVal instanceof Boolean b) value = b ? 1.0 : 0.0;
                else value = MiniJson.asDouble(rawVal, Double.NaN);
                if (!Double.isFinite(time) || time < 0.0) {
                    respond(ex, 400, err("bad_request", "point time must be a number >= 0"));
                    return;
                }
                if (!Double.isFinite(value)) {
                    respond(ex, 400, err("bad_request", "point value must be boolean or number"));
                    return;
                }
                if (time < lastTime) {
                    respond(ex, 400, err("bad_request", "points must be sorted by time"));
                    return;
                }
                lastTime = time;
                points.add(new double[]{time, value >= 0.5 ? 1.0 : 0.0});
            }
            if (points.isEmpty()) {
                respond(ex, 400, err("bad_request", "points must not be empty"));
                return;
            }
        } catch (Throwable t) {
            respond(ex, 400, err("bad_request", "invalid points: " + t.getMessage()));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                if (!validateLayerTarget(p, req)) return;
                DeviceLayer layer = bassLayer(layerIndex);
                if (!layer.exists().get()) {
                    p.complete(404, err("layer_not_found", "no layer at index " + layerIndex));
                    return;
                }
                SettableBooleanValue mute = layer.mute();
                Object target = LayerReflection.targetOf(mute);
                if (target == null) {
                    p.complete(501, err("reflection_unavailable", "layer mute proxy has no internal target"));
                    return;
                }
                CompletableFuture<AudioEventReflection.Result> done = new CompletableFuture<>();
                try {
                    HostGate.inspect(host);
                    AudioEventReflection.runOnDocumentThread(() -> {
                        repairStaleListenersBestEffort();
                        try {
                            Object document = null;
                            try {
                                Device layerDevice = (Device) trackDeviceBanks[BASS_LAYER_TRACK_INDEX]
                                        .getItemAt(BASS_LAYER_DEVICE_INDEX);
                                document = LayerReflection.documentOf(LayerReflection.targetOf(layerDevice));
                            } catch (Throwable ignored) {
                                document = null;
                            }
                            UndoTransaction tx = null;
                            if (document != null) {
                                try {
                                    tx = UndoTransaction.begin(document, "Automate Layer Mute");
                                } catch (Throwable ignored) {
                                    tx = null;
                                }
                            }
                            try {
                                LayerReflection.setBooleanAutomation(target, points);
                            } catch (Throwable t) {
                                if (tx != null) tx.abortQuietly();
                                throw t;
                            }
                            if (tx != null) tx.commit();
                            done.complete(new AudioEventReflection.Result(200,
                                    "{\"ok\":true,\"layerIndex\":" + layerIndex
                                            + ",\"parameter\":\"mute\",\"pointsApplied\":" + points.size()
                                            + ",\"atomClass\":" + Json.quote(target.getClass().getName()) + "}"));
                        } catch (Throwable t) {
                            Throwable cause = t;
                            while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
                                cause = cause.getCause();
                            }
                            StringBuilder detail = new StringBuilder();
                            detail.append(cause.getClass().getName()).append(": ").append(cause.getMessage());
                            StackTraceElement[] trace = cause.getStackTrace();
                            for (int i = 0; i < Math.min(6, trace.length); i++) {
                                detail.append(" | ").append(trace[i]);
                            }
                            done.complete(new AudioEventReflection.Result(500,
                                    err("reflection_error", detail.toString())));
                        }
                    });
                } catch (Throwable t) {
                    p.complete(501, err("reflection_unavailable", t.getClass().getSimpleName() + ": " + t.getMessage()));
                    return;
                }
                long deadline = System.currentTimeMillis() + 6000L;
                poll(p, deadline,
                        done::isDone,
                        30L,
                        () -> {
                            AudioEventReflection.Result res = done.get();
                            p.complete(res.status, res.body);
                        },
                        () -> p.complete(504, err("timeout", "timed out waiting for document thread automation write")));
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 12000L);
        respond(ex, r.status, r.body);
    }

    private void handleAppActions(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "GET")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String query = str(req, "query", "").trim().toLowerCase();
        if (appActions == null) {
            respond(ex, 409, err("precondition_failed", "application actions are unavailable"));
            return;
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"actions\":[");
        boolean first = true;
        for (Action a : appActions) {
            if (a == null) continue;
            String id = "";
            String name = "";
            String cat = "";
            try {
                String v = a.getId();
                id = v == null ? "" : v;
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                String v = a.getName();
                name = v == null ? "" : v;
            } catch (Throwable ignored) {
                // best effort
            }
            try {
                ActionCategory c = a.getCategory();
                if (c != null && c.getName() != null) cat = c.getName();
            } catch (Throwable ignored) {
                // best effort
            }
            if (!query.isEmpty()
                    && !id.toLowerCase().contains(query)
                    && !name.toLowerCase().contains(query)
                    && !cat.toLowerCase().contains(query)) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(Json.quote(id))
                    .append(",\"name\":").append(Json.quote(name))
                    .append(",\"category\":").append(Json.quote(cat)).append('}');
        }
        sb.append("]}");
        respond(ex, 200, sb.toString());
    }

    private Action findAppAction(String id, String name) {
        if (appActions == null) return null;
        String wanted = id == null ? "" : id.trim();
        if (!wanted.isEmpty()) {
            for (Action a : appActions) {
                if (a == null) continue;
                try {
                    if (wanted.equals(a.getId())) return a;
                } catch (Throwable ignored) {
                    // continue
                }
            }
            for (Action a : appActions) {
                if (a == null) continue;
                try {
                    if (wanted.equalsIgnoreCase(String.valueOf(a.getId()))) return a;
                } catch (Throwable ignored) {
                    // continue
                }
            }
        }
        String wantedName = name == null ? "" : name.trim();
        if (!wantedName.isEmpty()) {
            Action found = null;
            for (Action a : appActions) {
                if (a == null) continue;
                try {
                    if (wantedName.equalsIgnoreCase(String.valueOf(a.getName()))
                            || wantedName.equalsIgnoreCase(String.valueOf(a.getId()))) {
                        if (found != null) return null;
                        found = a;
                    }
                } catch (Throwable ignored) {
                    // continue
                }
            }
            return found;
        }
        return null;
    }

    private void handleAppAction(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final String id = str(req, "id", str(req, "actionId", "")).trim();
        final String name = str(req, "name", "").trim();
        if (id.isEmpty() && name.isEmpty()) {
            respond(ex, 400, err("bad_request", "id (or name) is required"));
            return;
        }
        if (appActions == null) {
            respond(ex, 409, err("precondition_failed", "application actions are unavailable"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                Action action = findAppAction(id, name);
                if (action == null) {
                    p.complete(404, err("action_not_found", "no unique action for id/name '"
                            + (id.isEmpty() ? name : id) + "'"));
                    return;
                }
                final String resolvedId = String.valueOf(action.getId());
                final String resolvedName = String.valueOf(action.getName());
                String categoryValue = "";
                try {
                    ActionCategory c = action.getCategory();
                    if (c != null && c.getName() != null) categoryValue = c.getName();
                } catch (Throwable ignored) {
                    // best effort
                }
                final String category = categoryValue;
                action.invoke();
                later(p, 140L, () -> {
                    try {
                        p.complete("{\"ok\":true,\"invoked\":true"
                                + ",\"id\":" + Json.quote(resolvedId)
                                + ",\"name\":" + Json.quote(resolvedName)
                                + ",\"category\":" + Json.quote(category) + "}");
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private static final class MarkerRow {
        final int index;
        final String name;
        final double positionBeats;
        final String positionFormatted;
        final String color;

        MarkerRow(int index, String name, double positionBeats, String positionFormatted, String color) {
            this.index = index;
            this.name = name;
            this.positionBeats = positionBeats;
            this.positionFormatted = positionFormatted;
            this.color = color;
        }
    }

    private MarkerRow markerRow(int index, CueMarker marker) {
        String name = "";
        double pos = Double.NaN;
        String formatted = "";
        String color = "";
        try {
            String n = marker.name().get();
            name = n == null ? "" : n;
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            pos = marker.position().get();
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            String f = marker.position().getFormatted();
            formatted = f == null ? "" : f;
        } catch (Throwable ignored) {
            // best effort
        }
        try {
            float r = marker.getColor().red();
            float g = marker.getColor().green();
            float b = marker.getColor().blue();
            int ri = Math.max(0, Math.min(255, Math.round(r * 255f)));
            int gi = Math.max(0, Math.min(255, Math.round(g * 255f)));
            int bi = Math.max(0, Math.min(255, Math.round(b * 255f)));
            color = String.format(Locale.ROOT, "#%02x%02x%02x", ri, gi, bi);
        } catch (Throwable ignored) {
            // best effort
        }
        return new MarkerRow(index, name, pos, formatted, color);
    }

    private List<MarkerRow> currentMarkerRows() {
        List<MarkerRow> rows = new ArrayList<>();
        for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
            CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(i);
            try {
                if (!marker.exists().get()) continue;
            } catch (Throwable ignored) {
                continue;
            }
            rows.add(markerRow(i, marker));
        }
        rows.sort((a, b) -> {
            if (Double.isFinite(a.positionBeats) && Double.isFinite(b.positionBeats)) {
                int cmp = Double.compare(a.positionBeats, b.positionBeats);
                if (cmp != 0) return cmp;
            }
            return Integer.compare(a.index, b.index);
        });
        return rows;
    }

    private String markersJson() {
        boolean visible = false;
        try {
            visible = arranger.areCueMarkersVisible().get();
        } catch (Throwable ignored) {
            // best effort
        }
        List<MarkerRow> rows = currentMarkerRows();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"visible\":").append(visible)
                .append(",\"count\":").append(rows.size())
                .append(",\"markers\":[");
        for (int i = 0; i < rows.size(); i++) {
            MarkerRow row = rows.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"index\":").append(row.index)
                    .append(",\"name\":").append(Json.quote(row.name))
                    .append(",\"positionBeats\":").append(fmt(row.positionBeats))
                    .append(",\"positionFormatted\":").append(Json.quote(row.positionFormatted))
                    .append(",\"color\":").append(Json.quote(row.color)).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private int findNewMarker(boolean[] before) {
        for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
            CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(i);
            try {
                if (!before[i] && marker.exists().get()) return i;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return -1;
    }

    private int findMarkerAt(double positionBeats, double tolerance) {
        for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
            CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(i);
            try {
                if (!marker.exists().get()) continue;
                if (Math.abs(marker.position().get() - positionBeats) <= tolerance) return i;
            } catch (Throwable ignored) {
                // continue
            }
        }
        return -1;
    }

    private void handleMarkers(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        boolean isGet = "GET".equalsIgnoreCase(method);
        if (!isGet && !"POST".equalsIgnoreCase(method)) {
            respond(ex, 405, err("method_not_allowed", "method " + method + " not allowed"));
            return;
        }
        if (isGet) {
            Resp r = callOnBitwig(p -> {
                try {
                    p.complete(markersJson());
                } catch (Throwable t) {
                    p.fail(t);
                }
            }, 5000L);
            respond(ex, r.status, r.body);
            return;
        }
        Map<String, Object> req = Params.requestMap(ex);
        final boolean hasPos = has(req, "positionBeats") || has(req, "position");
        final double pos = has(req, "positionBeats")
                ? dbl(req, "positionBeats", Double.NaN)
                : dbl(req, "position", Double.NaN);
        if (hasPos && (!Double.isFinite(pos) || pos < 0.0)) {
            respond(ex, 400, err("bad_request", "positionBeats must be a finite number >= 0"));
            return;
        }
        final boolean hasVisible = has(req, "visible");
        final boolean visible = hasVisible && bool(req, "visible", false);
        final String name = str(req, "name", "").trim();
        if (!hasPos && !hasVisible) {
            respond(ex, 400, err("bad_request", "positionBeats (or position) or visible is required"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                if (hasVisible) arranger.areCueMarkersVisible().set(visible);
                if (!hasPos) {
                    later(p, 120L, () -> {
                        try {
                            p.complete(markersJson());
                        } catch (Throwable t) {
                            p.fail(t);
                        }
                    });
                    return;
                }
                final boolean[] before = new boolean[CUE_MARKER_BANK_SIZE];
                for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
                    CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(i);
                    try {
                        before[i] = marker.exists().get();
                    } catch (Throwable ignored) {
                        before[i] = false;
                    }
                }
                transport.setPosition(pos);
                later(p, 120L, () -> {
                    try {
                        transport.addCueMarkerAtPlaybackPosition();
                        long deadline = System.currentTimeMillis() + 1800L;
                        poll(p, deadline,
                                () -> findNewMarker(before) >= 0,
                                40L,
                                () -> {
                                    try {
                                        int newIndex = findNewMarker(before);
                                        CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(newIndex);
                                        if (!name.isEmpty()) marker.name().set(name);
                                        later(p, 220L, () -> {
                                            try {
                                                MarkerRow row = markerRow(newIndex, marker);
                                                String markers = markersJson();
                                                String created = "{\"index\":" + row.index
                                                        + ",\"name\":" + Json.quote(row.name)
                                                        + ",\"positionBeats\":" + fmt(row.positionBeats)
                                                        + ",\"positionFormatted\":" + Json.quote(row.positionFormatted)
                                                        + ",\"color\":" + Json.quote(row.color) + "}";
                                                p.complete(markers.substring(0, markers.length() - 1)
                                                        + ",\"created\":" + created
                                                        + ",\"nameApplied\":" + (name.isEmpty() || name.equals(row.name))
                                                        + "}");
                                            } catch (Throwable t) {
                                                p.fail(t);
                                            }
                                        });
                                    } catch (Throwable t) {
                                        p.fail(t);
                                    }
                                },
                                () -> {
                                    int existing = findMarkerAt(pos, 0.05);
                                    if (existing >= 0) {
                                        p.complete(409, err("marker_already_exists",
                                                "a cue marker already exists at beat " + fmt(pos)));
                                    } else {
                                        p.complete(504, err("timeout",
                                                "cue marker creation was not reflected in the marker bank"));
                                    }
                                });
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 10000L);
        respond(ex, r.status, r.body);
    }

    private void handleMarker(HttpExchange ex) throws Exception {
        if (!requireMethod(ex, "POST")) return;
        Map<String, Object> req = Params.requestMap(ex);
        final int requestedIndex = integer(req, "index", integer(req, "markerIndex", -1));
        final String requestedName = str(req, "markerName", str(req, "name", "")).trim();
        final boolean hasNewName = has(req, "name") || has(req, "newName");
        final String newName = str(req, "newName", str(req, "name", ""));
        final boolean hasPos = has(req, "positionBeats") || has(req, "position");
        final double pos = has(req, "positionBeats")
                ? dbl(req, "positionBeats", Double.NaN)
                : dbl(req, "position", Double.NaN);
        if (hasPos && (!Double.isFinite(pos) || pos < 0.0)) {
            respond(ex, 400, err("bad_request", "positionBeats must be a finite number >= 0"));
            return;
        }
        final boolean delete = bool(req, "delete", false);
        if (requestedIndex < 0 && requestedName.isEmpty()) {
            respond(ex, 400, err("bad_request", "index (or markerName) is required"));
            return;
        }
        if (!delete && !hasNewName && !hasPos) {
            respond(ex, 400, err("bad_request", "provide name, positionBeats, or delete=true"));
            return;
        }
        Resp r = callOnBitwig(p -> {
            try {
                int markerIndex = requestedIndex;
                if (markerIndex < 0) {
                    int found = -1;
                    for (int i = 0; i < CUE_MARKER_BANK_SIZE; i++) {
                        CueMarker m = (CueMarker) cueMarkerBank.getItemAt(i);
                        try {
                            if (m.exists().get()
                                    && requestedName.equalsIgnoreCase(String.valueOf(m.name().get()))) {
                                if (found >= 0) {
                                    p.complete(409, err("ambiguous_marker",
                                            "multiple cue markers named '" + requestedName + "'"));
                                    return;
                                }
                                found = i;
                            }
                        } catch (Throwable ignored) {
                            // continue
                        }
                    }
                    markerIndex = found;
                }
                if (markerIndex < 0 || markerIndex >= CUE_MARKER_BANK_SIZE) {
                    p.complete(404, err("marker_not_found", "cue marker not found"));
                    return;
                }
                final int resolvedMarkerIndex = markerIndex;
                CueMarker marker = (CueMarker) cueMarkerBank.getItemAt(resolvedMarkerIndex);
                if (!marker.exists().get()) {
                    p.complete(404, err("marker_not_found", "no cue marker at index " + resolvedMarkerIndex));
                    return;
                }
                MarkerRow before = markerRow(resolvedMarkerIndex, marker);
                if (delete) {
                    marker.deleteObject();
                    long deadline = System.currentTimeMillis() + 1500L;
                    poll(p, deadline,
                            () -> {
                                try {
                                    return !marker.exists().get();
                                } catch (Throwable t) {
                                    return true;
                                }
                            },
                            40L,
                            () -> {
                                try {
                                    String markers = markersJson();
                                    String deleted = "{\"index\":" + before.index
                                            + ",\"name\":" + Json.quote(before.name)
                                            + ",\"positionBeats\":" + fmt(before.positionBeats) + "}";
                                    p.complete(markers.substring(0, markers.length() - 1)
                                            + ",\"deleted\":" + deleted
                                            + ",\"verified\":true}");
                                } catch (Throwable t) {
                                    p.fail(t);
                                }
                            },
                            () -> p.complete(504, err("timeout", "timed out waiting for marker removal")));
                    return;
                }
                if (hasNewName) marker.name().set(newName);
                if (hasPos) marker.position().set(pos);
                later(p, 220L, () -> {
                    try {
                        MarkerRow after = markerRow(resolvedMarkerIndex, marker);
                        boolean verified = (!hasNewName || newName.equals(after.name))
                                && (!hasPos || (Double.isFinite(after.positionBeats)
                                && Math.abs(after.positionBeats - pos) <= 0.01));
                        String markers = markersJson();
                        String updated = "{\"index\":" + after.index
                                + ",\"name\":" + Json.quote(after.name)
                                + ",\"positionBeats\":" + fmt(after.positionBeats)
                                + ",\"positionFormatted\":" + Json.quote(after.positionFormatted)
                                + ",\"color\":" + Json.quote(after.color) + "}";
                        p.complete(markers.substring(0, markers.length() - 1)
                                + ",\"updated\":" + updated
                                + ",\"verified\":" + verified
                                + ",\"warnings\":" + (verified ? "[]" : "[\"marker_state_not_settled\"]")
                                + "}");
                    } catch (Throwable t) {
                        p.fail(t);
                    }
                });
            } catch (Throwable t) {
                p.fail(t);
            }
        }, 8000L);
        respond(ex, r.status, r.body);
    }

    private void stopHttpServer() {
        HttpServer s = server;
        server = null;
        if (s != null) {
            try {
                s.stop(0);
            } catch (Throwable ignored) {
                // already stopped
            }
        }
        ExecutorService e = httpExecutor;
        httpExecutor = null;
        if (e != null) {
            try {
                e.shutdownNow();
            } catch (Throwable ignored) {
                // already stopped
            }
        }
    }
}
