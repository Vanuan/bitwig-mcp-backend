# bitwig-mcp-backend — DrumsMCP Bridge v1 (1.15.0)

Thin, stateless Bitwig Studio 5.2 extension exposing a localhost JSON HTTP API on
`127.0.0.1:8182`. No groove math, no DSP, no snapshots in Java. Every Controller API call runs on
Bitwig's control-surface thread; every endpoint that touches the shared init-time cursor chain
(`CursorTrack` / `CursorDevice` / `DrumPadBank` / `CursorRemoteControlsPage`) is serialized through a
single-flight FIFO queue.

## Build & install

```sh
./build.sh   # mvn package (--release 21), copies DrumsMCP.bwextension to ~/Bitwig Studio/Extensions
```

In Bitwig: Settings → Controllers → **Add** → vendor **DrumsMCP** → **DrumsMCP Bridge** (0 MIDI ports,
so Detect won't find it). Hot reload works when replacing the `.bwextension`; note that **changing a
`FileImporterExtensionDefinition` in place did not reload it**, so the importer UUID is rotated whenever
the importer class changes. A full Bitwig restart is recommended after removing old spike definitions.

## Frozen HTTP API

Errors are always `{"ok":false,"error":"<code>","message":"..."}` with appropriate HTTP status.
`POST` bodies are JSON objects; `GET`/`DELETE` use query parameters. `Connection: close` is sent on
all responses.

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/health` | `bridgeVersion` (1.15.0), host version/product/vendor, `apiVersion` (19), `requiredApiVersion` (18), `importerExtension` (`.bwmcp`), control-surface thread, port, transport state (`playing`, `positionBeats`, `arrangerRecordEnabled`, `tempo`, `tempoDisplayed`, `timeSignature`). |
| `GET /v1/project` | Current project: `name` (`Application.projectName()`), `modified` (`Project.isModified()`), `bridgeVersion`. The project file path is resolved on the MCP side from recent-project state and the project root. |
| `GET /v1/session` | `transport` (`playing`, `tempo`, `tempoDisplayed`, `timeSignature`), `tracks` (`index`, `name`, `type`, `hasDrumPads`, `mute`, `solo`, `armed`, `volume`), `scenes` (`index`, `name`), `occupiedSlots` (`trackIndex`, `trackName`, `slot`, `name`, `playing`, `queued`). |
| `POST /v1/track/create` | Body `{type:"instrument"\|"audio"\|"effect", position?=-1, name?}`. Creates a track with the public `Application` API (`position=-1` appends), optionally renames it, and returns `trackIndex`, `trackName`, `trackType`, `hasDrumPads`, `trackCountBefore`, `trackCountAfter`, `nameApplied`, `track`, `undoLabel`. |
| `POST /v1/track/duplicate` | Body `{trackIndex?\|trackName?, expectedName?, name?}`. Duplicates the resolved track (devices + clip slots + Arrangement clips) via `Track.duplicate()` and returns `sourceTrackIndex`, `sourceTrackName`, `newTrackIndex`, `newTrackName`, `newTrackType`, `newTrackHasDrumPads`, `source`, `track`, counts, and `undoLabel`. Inserting shifts later indices. |
| `POST /v1/track/delete` | Body `{trackIndex?\|trackName?, expectedName?, allowGroup?=false}`. Removes the resolved track via `Track.deleteObject()`; Master is protected, group tracks require `allowGroup=true`, and the optional `expectedName` guard fails closed with `409 precondition_failed`. Returns `deletedTrackIndex`, `deletedTrackName`, `deletedTrackType`, `deleted`, counts, and `undoLabel`. |
| `POST /v1/track/state` | Body `{trackIndex?\|trackName?, expectedName?, mute?, solo?, armed?}`. Sets any combination of `mute`, `solo`, and `armed` on the resolved track via the public `Track`/`Channel` API. `expectedName` fails closed with `409 precondition_failed`; at least one flag is required. Returns `trackIndex`, `trackName`, `requested`, updated `track` (`mute`, `solo`, `armed`, `volume`), `verified`, `warnings`, and `undoLabel`. Bitwig may record one Undo step per changed flag. |
| `POST /v1/track/drum-machine` | Body `{trackIndex?\|trackName?, position?="end"\|"start"\|"before"\|"after"\|"replace", deviceIndex?\|deviceName?, expectedName?}`. Inserts Bitwig's Drum Machine (`insertBitwigDevice(UUID)`) at the requested chain insertion point on an Instrument track; `before`/`after`/`replace` use the resolved existing device. The inserted device starts from the `init` preset and therefore has no populated pads until a kit/preset is loaded in Bitwig; `Track.duplicate` a populated kit track if you need pads immediately. Returns `trackIndex`, `trackName`, `position`, `deviceIndex`, `device` (`index`, `name`, `preset`, `hasDrumPads`, `position`), `track`, and `undoLabel`. |
| `POST /v1/track/drum-pad/sample` | Body `{trackIndex?\|trackName?, expectedName?, padKey?\|padName?, samplePath, overwrite?=false}`. Loads an audio file onto a Drum Machine pad via the public `DrumPad.insertionPoint().insertFile()` API. On an empty pad this creates the pad + a Sampler device (pad name becomes the sample name); on an occupied pad it replaces the sampler sample only with `overwrite=true` (otherwise `409 pad_occupied`). Returns `padKey`, `padExistedBefore`, `padExistsAfter`, `nameBefore`/`nameAfter`, `sampleNameBefore`/`sampleNameAfter`, per-pad `devicesBefore`/`devicesAfter` readback (from init-created pad device banks), `pad`, `verified`, `warnings`, and `undoLabel`. Requires the backend 1.15.0; installed-package factory samples are discoverable as asset roots. |
| `GET /v1/arranger/clip` | Read the currently selected Arrangement clip (`createArrangerCursorClip`, public API; `name` via a best-effort proxy read): `exists`, `trackIndex`, `trackName`, `name`, `loopStart`, `loopLength`, `playStart`, `playStop`, `loopEnabled`. Selection is UI-driven. |
| `POST /v1/arranger/clip` | Body `{loopEnabled?, loopStart?, loopLength?, playStart?, playStop?, name?}` — sets fields on the selected Arrangement clip and returns the settled readback with `verified` + `warnings`. Loop state is applied first and never temporarily toggled; Bitwig ignores `playStop` while `loopEnabled=true`, which read-back reports as `verified=false` plus a warning. No timeline move/resize (public API has no setter). |
| `GET /v1/clip/properties?trackName=&slot=` | Public-API Launcher clip-container read: `exists`, `name`, `loopStart`, `loopLength`, `playStart`, `playStop`, `loopEnabled`. Focuses the slot's cursor clip (may change track/clip selection and cursor focus). |
| `POST /v1/clip/properties` | Body `{trackName\|trackIndex, slot, loopStart?, loopLength?, playStart?, playStop?, loopEnabled?, name?}` — public `Clip` setters on the Launcher slot's cursor clip. Validates ranges and returns settled readback with `verified` + `warnings`. Applies `loopEnabled` first, never temporarily toggles looping; a `playStop` ignored while `loopEnabled=true` is reported as `verified=false` + warning. Not SHA-gated. |
| `POST /v1/arranger/clip/notes` | Body `{stepSize=0.25, mode:"replace"\|"merge", notes:[{x, y\|key, velocity?, duration?, channel?, ...}]}` — writes notes into the selected Arrangement clip, clears first on `replace`, verifies all written cells, returns `notesWritten`, `writeVerified`, and clip metadata. |
| `GET /v1/kit?trackName=` (or `trackIndex=`) | `device` (`name`, `preset`, `hasDrumPads`, `position`), populated `pads` (`key`, `name`, `mute`, `solo`, `volume`, `volumeDisplayed`, `pan`, `panDisplayed`; **pad key == MIDI note**, e.g. 36..51 on the test kit), active `remoteControls` (`pageName`, `pageIndex`, `pageCount`, `parameters` with `index`, `name`, `value`, `displayed`). |
| `POST /v1/params` | Set pad mute/solo/volume/pan/name, clear all pad mutes/solos, and/or set a remote control. Body: `{trackName, padKey?, mute?, solo?, volume?, pan?, padLabel?, clearPadMutes?, clearPadSolos?, paramIndex? | paramName?, value?, pageIndex?}`. `volume`/`value` normalized `0..1`; `pan` `-1..1`; `padLabel` renames the pad; `clearPadMutes`/`clearPadSolos` call `DrumPadBank.clearMutedPads()/clearSoloedPads()`. Returns settled `pad`, `cleared` (`mutes`, `solos`), and/or `remote` values. |
| `GET /v1/clip/grid?trackName=&slot=&stepSize=&steps=&keyMin=&keyMax=` | Pins `scrollToKey(0)` + `scrollToStep(0)`. Returns `exists`, `name`, `loopStart`, `loopLength`, `playStart`, `playStop`, `loopEnabled`, `stepSize`, `keyMin`, `keyMax`, `noteCount`, sparse `notes` (`x`, `y`, `velocity` normalized 0..1, `duration`, `chance`, `repeat`, `recurrence {length,mask}`, `occurrence`, `muted`). Only `NoteOn` cells are returned. |
| `POST /v1/clip/grid` | Body: `{trackName, slot, overwrite=false, mode:"replace"\|"merge", stepSize=0.25, lengthBeats?, name?, notes:[{x, y\|key, velocity=0..1, duration, channel?, chance?, repeatCount?, recurrenceLength?, recurrenceMask?, occurrence?, muted?}]}`. Creates a clip if the slot is empty; `overwrite=false` returns `409 slot_occupied` if a clip exists. `name` sets the clip name; `mode="replace"` clears existing steps, `merge` adds to them. Verifies all cells settle before returning `notesWritten`, `writeVerified`, `clip` metadata. |
| `POST /v1/clip/import` | Body: `{trackName, slot, path, overwrite=false}` for `.bwmcp`, `.mid`, `.wav`, `.mp3`. `overwrite=false` → `409 slot_occupied`. Uses `slot.replaceInsertionPoint().insertFile(absPath)`. For replacements it polls (up to 2.5 s) for an observable clip metadata change (name/loopLength/playStop) rather than a blind sleep. Returns `existedBefore`, `exists`, `name`, `loopLength`, `playStop`, `settled`. Bitwig keeps a file reference to `path` until Collect and Save, so use a persistent staging directory for `.mp3`/`.wav` sources. |
| `GET /v1/5.2/arranger/clips` | **Experimental, Bitwig 5.2 only, SHA-256-gated Arrangement listing** (bridge 1.7.0; real clip names, play/loop fields, and corrected loop keys in 1.11.0). Optional `trackName`/`trackIndex`/`track` filter and `includeEvents=true`; `?gate=1` reports whether the host JAR hash matches. Walks each `TrackBank` track proxy (`TrackProxy.getTarget()` → `cyG.fDr()` → `mxy.mCZ()` → `pp.eU_()` → `Zt` clips) and returns `tracks` with `trackIndex`, `trackName`, `trackEndBeat` (max `endBeat` across clips on that track; null when empty), `clips`. Each clip row has `clipIndex`, `clipClass`, `audio`, `name` (`CxV.rPn()` UI clip name, falling back to `qCb.LQi()`), `sampleName` (first event's `qan.CEy()` source basename, e.g. `2 Drums.mp3`), `sourceFilePath` (first event's absolute source path, null if unavailable), `displayName` (`name` or `sampleName` fallback), `startBeat`/`endBeat`/`lengthBeats` (Arrangement timeline bounds), `playStartBeat`/`playStopBeat` (`KTc.vPP()`/`Vk()`), `loopStartBeat`/`loopEndBeat`/`loopLengthBeats`/`loopEnabled` (`IOn.GgA()`/`mvt()`), `eventCount`; audio clips also include first-event `mode`, `tempo`, `warpPoints`, `raw`, `reverse` (or the full `events` array when `includeEvents=true`). **Note:** pre-1.11.0 `loopStartBeat`/`loopEndBeat` were mislabeled copies of `playStartBeat`/`playStopBeat`; use the new keys. Read-only; runs on the document thread. |
| `GET/POST /v1/5.2/clip/container` | **Experimental, Bitwig 5.2 only, SHA-256-gated clip-container endpoint** (bridge 1.11.0). Same target selectors as `/v1/5.2/clip/audio-events` (`trackName`/`trackIndex` + `slot`, `arranger=true`, or `trackName`/`trackIndex` + `clipIndex`). GET returns `clipIndex`, `clipClass`, and `clip` (`name`, `sampleName`, `displayName`, `startBeat`/`endBeat`/`lengthBeats`, `playStartBeat`/`playStopBeat`, `loopStartBeat`/`loopEndBeat`/`loopLengthBeats`, `loopEnabled`, plus audio-event summary). POST with `apply:true` accepts `{startBeat?, lengthBeats?, endBeat?, playStart?, playStop?, loopStart?, loopLength?, loopEnabled?, name?, allowOverlap?, label?, expected*?}`. `startBeat` moves the Arrangement clip; `lengthBeats`/`endBeat` resize it (mutually exclusive with each other); `playStart`/`playStop` set playback bounds; `loopStart`/`loopLength`/`loopEnabled` set the loop region. Moving/resizing into a sibling clip on the same lane returns `409 clip_overlap` unless `allowOverlap=true`. Play bounds are applied before explicit timeline bounds (Bitwig re-derives clip length from play bounds, so explicit `lengthBeats` wins); `playStop` is tied to `loopEnd` while `loopEnabled=true` (readback `warnings` when not applied). Runs in one `Eke`/`duX` undo transaction with `verified` readback, refreshed `clipIndex`/`previousClipIndex` after a move reorders the lane, and optimistic `expected*` guards. |
| `GET/POST /v1/5.2/clip/tempo` | **Experimental, Bitwig 5.2 only, SHA-256-gated reflection endpoint** (`bitwig.jar` = `88a12c51...`). Targets: Launcher `trackName`/`trackIndex` + `slot`, selected Arrangement `arranger=true`, or unselected Arrangement `trackName`/`trackIndex` + `clipIndex` (bridge 1.7.0). GET reads audio events through Bitwig's internal model: `mode` (`RAW`/`STRETCH`/`STRETCH_SUBBANDS`/…), `tempo`, `lengthBeats`, `startSeconds`, `endSeconds`, `warpPoints`. POST adds `{apply:true, tempo, keepEnd?=true}` to run Bitwig's own Set Event Tempo operation (`B1h.vyf` → `KFJ.vyf`) inside its `Eke`/`duX` undo transaction and returns `before`/`after`/`verified` plus `undo:{label,started,committed}`. Multi-event clips require `eventIndex` or `allEvents=true` on writes (`409 multi_event_clip`); a >2-marker warp map requires `allowWarpCollapse=true` (`409 warp_points_collapse`); optional optimistic `expected*` guards (`expectedClipName`, `expectedSampleName`, `expectedStartBeat`, `expectedLengthBeats`, `expectedBpm`, `expectedMode`, `expectedWarpPoints`, `expectedEventCount`) return `409 precondition_failed` with no write. `GET ?gate=1` reports whether the host JAR hash matches; mismatches fail closed with `501 reflection_unavailable`. |
| `GET/POST /v1/5.2/clip/audio-events` | **Experimental, Bitwig 5.2 only, SHA-256-gated audio-event read/patch endpoint** (bridge 1.6.0; `clipIndex` targeting, guards and multi-event/warp-collapse checks in bridge 1.7.0; patch ordering, bounds, warnings and curve guard in bridge 1.8.0). Same target selectors (`trackName`/`trackIndex` + `slot`, `arranger=true`, or `trackName`/`trackIndex` + `clipIndex`); optional `eventIndex` selects one event for writes (GET reads all). GET returns `sampleName`, `sourceFilePath` (absolute path via `qan.vPP().GSO()`/`vyf()`), `mode`, `originalMode`, `raw`, `reverse`, `tempo`, `lengthBeats`, `startBeat`/`endBeat` (clip-local event end), `contentStartBeat`/`contentEndBeat`, `startSeconds`/`endSeconds`, `sourceDuration`, `sampleStopTime`, `sampleStopFadeTime`, `repeatCrossfade`, fade in/out fields, `warpPoints`/`warps`, preserve/formant/transient/warp-grain/tail options, and expression summaries (`gainDb`, `gainLinear`, `transpose`, `pan`, point counts). POST with `apply:true` accepts `{mode, tempo, keepEnd?, reverse?, startBeat?, lengthBeats?, contentStartBeat?, sampleStopTime?, sampleStopFadeTime?, fadeInTime?, fadeOutTime?, fadeInShape?, fadeOutShape?, fadeInCenterGain?, fadeOutCenterGain?, fadeInCurveExponent?, fadeOutCurveExponent?, repeatCrossfade?, preserveFormants?, preserveTransientsMode?, transientRate?, warpGrainSize?, warpTailMode?, previewOnsets?, onsetThreshold?, formantEnvelopeResolution?, gainDb?, transpose?, pan?, label?, eventIndex?, allEvents?, allowWarpCollapse?, overwriteCurves?, expectedClipName?, expectedSampleName?, expectedStartBeat?, expectedLengthBeats?, expectedBpm?, expectedMode?, expectedWarpPoints?, expectedEventCount?}`. Patches apply in deterministic phase order: **mode → tempo → timing → trim/reverse → fades → warp options → expressions**. Everything runs in one `Eke`/`duX` undo transaction with readback `verified`; `tempo` uses Bitwig's own `B1h.vyf` path. Rejected with `400 bad_request`: `mode=RAW` + `tempo`, `tempo` + `lengthBeats`/`contentStartBeat`, negative fades/trims/content start, fades exceeding or overlapping the effective event `lengthBeats`, stretch-mode `lengthBeats` beyond the source-duration/tempo limit, and `sampleStopTime` beyond `sourceDuration`. Multi-event writes require `eventIndex` or `allEvents=true` (`409 multi_event_clip`); replacing an expression curve with a constant requires `overwriteCurves=true` when the selected event has >1 stored points (`409 curve_overwrite_required`); warp-map collapse requires `allowWarpCollapse=true` (`409 warp_points_collapse`); guard mismatches return `409 precondition_failed`; `eventIndex` out of range returns `404 event_not_found`. Responses always include `warnings` (e.g. `field_inactive_in_mode` when `sampleStopTime`/`sampleStopFadeTime` are patched outside RAW or warp/formant options in RAW). Warp markers are read-only for now. |
| `DELETE /v1/clip?trackName=&slot=` | `slot.deleteObject()` + wait for `hasContent=false`. Idempotent: returns `existedBefore` and `deleted` (true only if a clip was present). |
| `POST /v1/transport` | Body `{action}`: `play` \| `continue` \| `stop` \| `togglePlay` \| `undo` \| `redo` \| `setTempo` (`tempo` 20..999) \| `setPosition` (`beats` >= 0) \| `arrangerRecord` (`enabled` bool) \| `returnToArrangement` (optional `trackName`/`trackIndex`; global when omitted) \| `launchClip` (`trackName`/`trackIndex` + `slot`). Actions are case-insensitive and tolerate underscores. Returns `action`, action extras (`launched` for `launchClip`, `track` for per-track `returnToArrangement`, `requestedPositionBeats` / `requestedArrangerRecord`), + settled `transport` state. |
| `POST /v1/scene` | Body `{sceneIndex? , sceneName?}` — at least one selector is required. If both are supplied they must resolve to the same scene; mismatches return `bad_request`. Missing scene -> `scene_not_found`; ambiguous name -> `ambiguous_scene`. Launches the scene via `SceneBank.launchScene` and returns `sceneIndex`, `sceneName`, `launched`, settled `transport`. **A scene launch may start playback and affects every track in the scene.** Bounded to the 16-scene bank; `scene.exists()` is checked. |
| `GET /v1/devices?trackIndex=&trackName=&includeParameters=` | Lists populated devices on the resolved track (or the selected track if no track selector is given; no selected track -> `precondition_failed`). Returns `trackIndex`, `trackName`, `count`, `devices` with `index`, `name`, `type`, `category`, `enabled`, `bypassed`, `hasDrumPads`; when `includeParameters=true`, each device also includes the active remote-control page's parameters (`index`, `name`, normalized `value`, `displayed`, `pageIndex`). Bounded to the first 8 devices per track and 64-track bank. `includeParameters=true` may change selected track/device/page focus while scanning. |
| `POST /v1/device/param` | Body `{trackIndex?\|trackName?, deviceIndex?\|deviceName?, paramIndex?\|paramName, pageIndex?, value, expectedCurrent?}`. `value` and `expectedCurrent` are normalized `0..1`. Resolves track (or selected), device (omitted -> first instrument/device via the cursor; `precondition_failed` if absent), and parameter (active remote-control page, optional `pageIndex`); missing/ambiguous targets return `device_not_found` / `ambiguous_device` / `param_not_found` / `ambiguous_param` / `page_not_found` before writing. `expectedCurrent` mismatch (tolerance `1e-4`) -> `precondition_failed` with no write. Returns observed `value`, `displayed`, and `verified` (readback within `1e-3`). May change selected track/device/page focus. |

## Frozen `.bwmcp` importer schema (schemaVersion 1)

One JSON format for both Turn 2 audio tasks. Bitwig runs `ClipFileImporter.importClip(file, Factory, Project)`
in a temporary document and requires exactly **one track**, content on the **arrangement clip timeline**,
no scenes, and nonzero duration. `BwmcpImporterDefinition` creates those objects directly.

```json
{
  "schemaVersion": 1,
  "type": "notes",
  "name": "Matched Groove",
  "timeSignature": "4/4",
  "durationBeats": 8.0,
  "loopStartBeats": 0.0,
  "loopDurationBeats": 8.0,
  "loopEnabled": true,
  "notes": [
    {"key": 37, "startBeats": 1.034375, "durationBeats": 0.25, "velocity": 0.88,
     "releaseVelocity": 0.0, "channel": 0, "chance": 1.0, "gain": 0.0, "pan": 0.0, "muted": false}
  ]
}
```

```json
{
  "schemaVersion": 1,
  "type": "audio",
  "name": "Dub Vocal Aligned",
  "timeSignature": "4/4",
  "samplePath": "/abs/path/to/dub.wav",
  "durationBeats": 8.0,
  "loopStartBeats": 0.0,
  "loopDurationBeats": 8.0,
  "loopEnabled": false,
  "warpMode": "ELASTIQUE",
  "preserveFormants": true,
  "warps": [{"beat": 0.0, "sec": 0.0}, {"beat": 1.0, "sec": 0.25}, {"beat": 4.0, "sec": 2.0}, {"beat": 8.0, "sec": 16.0}]
}
```

- `warpMode`: `WarpMode` enum name (`ELASTIQUE`, `ELASTIQUE_PRO`, `STRETCH`, `STRETCH_HD`, `REPITCH`, `SLICE`,
  `CYCLIC`, etc.). `warps[].beat` / `warps[].sec` map to `WarpMarkers.addWarpEvent(beatTime, seconds)`.
- `notes[]`: `Factory.createInstrumentNote(channel, key, startBeats, durationBeats, velocity01, releaseVelocity01)`;
  optional `chance`, `pan` (`NoteExpression.setValue(value, Unit.NONE)`), `gain`, `muted` (`setIsMuted`).
  Velocity accepts normalized 0..1 (0..127 is accepted and divided by 127).
- Clip title = `name` (track title optional override `trackTitle`); `loopEnabled`/`loopStartBeats`/`loopDurationBeats`
  map to the clip loop fields.
- Importer debug marker `/tmp/drumsmcp-importer-called.txt` is disabled unless env `DRUMSMCP_DEBUG=1`
  (or system property `drumsmcp.debug=true`).

## Smoke test

```sh
./smoke_test.sh   # default TRACK_NAME="Acoustic Drums Kit 3 Clean", SLOT=7 (must be empty unless FORCE=1)
```

Exercises `GET /v1/health`, `/v1/session`, `/v1/kit`, then on slot 7: `POST /v1/clip/grid` create →
`GET /v1/clip/grid` read → `POST /v1/clip/import` replace with `samples/smoke_replace.bwmcp` →
read → `POST /v1/transport` undo → read (restored) → `DELETE /v1/clip` → read (empty). Non-destructive
to other slots and aborts if slot 7 is occupied unless `FORCE=1`.

## Verified behavior / gotchas

- **Source paths and track overhang (v1.12.0):** `qan.vPP()` returns `com.bitwig.flt.document.core.master.QWP`; the absolute on-disk source path is read from `QWP.GSO()` (`dk2.GSO()` → `CET.yFC()` → `File`) with `QWP.vyf()` (`ySD`) / `DL3().ztv()` fallbacks. `readEvent` now exposes `sourceFilePath` (null if unavailable), and `GET /v1/5.2/arranger/clips` exposes per-track `trackEndBeat`. Verified live on `2 Drums`/`3 Bass`/`5 Keyboard`/`7 Strings` (external `/home/john/Downloads/*.mp3`) and collected project WAVs (`recordings/*.wav`).
- **Clip-container reflection (v1.11.0):** `/v1/5.2/clip/container` walks the same `Zt` clips for non-audio and audio clips, reading `CxV.rPn()` names, timeline bounds via `nCr`/`JZG`/`Rlz`, play markers via `IOn.KIJ()`/`Ii2()`, loop region via `IOn.GgA()`, and loop flag via `IOn.mvt()`. Edits run in one `Eke`/`duX` transaction (`GgW().Tn().GgA()` loop setters, `clip.FMm(double)` timeline start, `clip.Jfu(double)` length, loop marker `FMm`/`Jfu`, `IOn.vyf(boolean)` loopEnabled, `CxV.gEc(String)` rename), with overlap guard and `expected*` guards. Live-verified on a scratch Arrangement clip: move, resize, loop/play edits, rename, `409 clip_overlap`, and single-step Undo.
- **Audio-event reflection (v1.5.0 tempo; v1.6.0 levers; v1.7.0 Arrangement lookup + guards; v1.8.0 patch hardening; v1.9.0 sample/display names; Bitwig 5.2 only):** the clip endpoints unwrap existing controller proxies (`ClipLauncherSlotProxy.mClip` / `AbstractClipCursorProxy.mClip`) or, for unselected Arrangement clips, walk `TrackBank` track proxies (`TrackProxy.getTarget()` → `cyG.fDr()` → `mxy.mCZ()` → `pp.eU_()` → `Zt` clips) to the internal audio clip (`VFo`), then `VFo.d3I().MYv()` → `KFJ.eU_()` → `qan` events (with `qan.HX()` = `Wvq` for content/expression state), and run edits inside the `Eke`/`duX` transaction. `/v1/5.2/clip/tempo` applies Bitwig's own operation via `B1h.vyf(events, KFJ, tempo, keepEnd)`; `/v1/5.2/clip/audio-events` uses `qan`/`Wvq` setters for mode, fades, reverse, trim, timing, warp/formant options and expression curves. Execution is marshalled onto Bitwig's event-dispatch/document thread via `GFi.ZUz().asyncExec`. All reads and writes (including GET) are document-thread marshalled with a bounded future wait. Verified live on scratch Launcher clips: tempo apply + undo, all audio-event levers (`mode` RAW/STRETCH/STRETCH_SUBBANDS_24, fades/shapes/gains/exponents, reverse, warp/formant options, `gainDb`/`transpose`/`pan`, `startBeat`/`lengthBeats`, RAW `sampleStopTime`), and a 4-marker warp-map collapse guard (default `409`; `allowWarpCollapse=true` verified with undo restoring all 4 markers). `GET /v1/5.2/arranger/clips` lists Arrangement clips per track and `clipIndex` targets them without changing UI selection. Optimistic `expected*` guards prevent writes to an unexpectedly changed clip; multi-event clips reject blind writes (`409 multi_event_clip`); `B1h.vyf` collapses >2 warp markers to a linear 2-anchor map, so that requires `allowWarpCollapse=true`. Bridge 1.8.0 fixes combined-patch determinism (mode before tempo; timing before fades, etc.), rejects ambiguous `tempo` + `lengthBeats`/`contentStartBeat`, validates fades/trim/length bounds up front instead of letting Bitwig clamp and fail verification (`fadeInTime`/`fadeOutTime` are in beats and must fit within the event), guards multi-point expression curves with `overwriteCurves`, and returns `warnings` for fields inactive under the effective mode. Bridge 1.9.0 exposes `sampleName` (first event `qan.CEy()` source basename) on events and clips, plus `displayName` (`name` or `sampleName` fallback) in `GET /v1/5.2/arranger/clips`, and adds an `expectedSampleName` optimistic guard so stem identity remains strong when raw clip names are empty. All reflection endpoints are gated on the exact `bitwig.jar` SHA-256 `88a12c51cf7e93f3c7121d4a438fb0e4525c329147e182cc63a4462bc7862647`; any Bitwig update fails closed until the 5.2 class map is re-validated. `clipIndex` is the lane list index at read time, so re-list or guard before mutating after edits/reordering. Raw `qCb.LQi()` clip names are empty for audio clips in `New 5`, so prefer `displayName`/`sampleName` and `expectedSampleName`; `expectedClipName` remains best-effort. Multievent `eventIndex` and `allEvents=true` writes were live-verified on a 3-event Arrangement clip with single-step Undo restoring all events.
- **Stem import metadata (verified on 5.2):** WAV `acid` chunks are read in the 24-byte form `<IHHIIHHf>`; Bitwig uses the integer beats field at offset 12 (creating a linear warp map to file duration) and ignores the tempo float at offset 20; `flags` bit 0 set disables the chunk. Filename `..._<bpm>bpm` tags are parsed as decimal BPM (`Eke.gEc`) and win over nothing but lose to the acid chunk. `acid` quantizes to integer beats; filename tags preserve fractional beats and are the better choice for long/non-loop stems. Verified on 90.3 s WAV and 90.3 s MP3 (`_72.5bpm` → exactly 72.5 BPM / 109.1125 beats on the WAV; acid beats=109 → 72.4252 BPM, 93.1 ms drift over the stem).

- **Launcher vs Arrangement (v1.1.1, updated 1.4.1):** the bridge reads/writes Clip Launcher slots, and
  `/v1/arranger/clip` (plus `/v1/arranger/clip/notes`) gives read/write access to the currently selected
  Arrangement clip via `createArrangerCursorClip`. There is still no per-track Arrangement query/creation API,
  so selecting/placing an Arrangement clip is UI-driven. Real-time Arranger Record printing can trim/overwrite
  existing Arrangement clips as recording progresses; prefer dragging a Launcher clip into the Arrangement,
  selecting it, and setting its loop/length/notes via the arranger endpoints. Additive transport actions also
  support hybrid auditioning and printing:
  - `setPosition(beats)` works while stopped and updates `playPosition`.
  - `isArrangerRecordEnabled()` toggles global Arranger Record; state is reported as `transport.arrangerRecordEnabled`.
  - `GET /v1/session` also reports `armed` per track (used by the Python print macro pre-flight to avoid collateral Arranger recording).
  - `returnToArrangement` calls `Track.returnToArrangement()` when a track is given ("arrangement sequencer takes
    over playback"), else `Transport.returnToArrangement()` globally.
  - `launchClip` calls `ClipLauncherSlot.launch()` and returns `launched` state. **Verified:** launching a clip from
    stopped transport starts transport playback itself (position continues from the current playhead); launching
    while playing queues the clip. `Slot 7` tests used a scratch clip and cleaned up.
  - A real-time print pass (`setPosition` + `arrangerRecord(true)` + `launchClip` + stop + `arrangerRecord(false)`
    + `returnToArrangement`) recorded a 4-beat scratch clip at beat 1000 and a single `application.undo()` reverted it
    (verified at 80 BPM; clip launcher slot deleted afterwards).
  - `afterTrackInsertionPoint().insertFile()` inserts at the track-list level, not onto an existing track's
    Arrangement timeline.

- Host API is **19** (5.2.0); extension declares required API 18.
- **Core additions (1.2.0):** `/v1/scene`, `/v1/devices`, `/v1/device/param`, plus `name` on `POST /v1/clip/grid`. The generic device endpoints use the first 8 devices of each track's device bank and the first 64 tracks; `devices`/`device/param` use a dedicated cursor track/device pair, so `includeParameters=true` and `set_device_param` can change selected track/device/remote-control page focus. `launch_scene` may start transport even for an empty scene; `set_device_param` compares `expectedCurrent` at tolerance `1e-4` and reports `verified` only when the readback is within `1e-3`.
- **Pad keys are MIDI notes** (`36..51` on `Acoustic Drums Kit 3 Clean`: 36 Kick, 37 Snare 1, 38 HH Closed,
  39 HH Open, 40 Ride, 41 Sn1 RmSht, 42 Rim, 43 Crash, 44–47 Tom 1–4, 48 Ride 2, 49 Snare 2, 50 Sn2 RmSht,
  51 Ride 3). Read `pan` is normalized 0.5 center; `volume` normalized (0.794 = 0.0 dB).
- `markInterested()` only works in `init()`; all session/kit/grid proxies are marked there.
- `TrackBank.getTrack/getChannel` and `ChannelBank.getChannel/channelScrollPosition/scroll*` are deprecated
  and throw — use `(Track)/(Channel) bank.getItemAt(i)` and `Bank.getSizeOfBank()/getCapacityOfBank()`.
- Async settle: selection, clip creation, `setStep`, `setStepSize`, `scrollToStep`, `clear`, `insertFile`
  land over subsequent control-surface ticks; use poll/settle loops (implemented throughout).
- `scrollToStep(n)` shifts the x-window origin; v1 always pins `scrollToStep(0)` and `scrollToKey(0)`.
  Grid is `16384 x 128`; x=16383 writes/reads correctly while pinned at 0.
- `insertFile` micro-timing survives (verified at 1/256-beat grid: x=264/398 windows for +17.19 ms/+29.17 ms
  offsets), `.wav` imports and `.bwmcp` warped clips work, `.bwclip` is dispatched to Bitwig's native clip
  decoder, `.dawproject` is ignored by `insertFile` (project importer, not clip importer).
- Undo: batch `setStep` edits are **not** in Bitwig's Undo stack (snapshot/restore in MCP); `insertFile`
  insertions/replacements **are** undoable, including `.bwmcp` and `.wav`.
- Pin-by-name: moving Bitwig's UI selection to another track does not retarget `kit`/`clip` endpoints.
  A physical Launchkey track-select tap is still worth doing once to close out coexistence.
- Test clips from spikes were cleaned up; track 0 slot 0 holds an empty clip (older run cleared its
  original notes), and track 1 slot 2 holds the `warp_dub` clip left for the visual warp-marker check.
