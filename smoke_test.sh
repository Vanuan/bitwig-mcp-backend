#!/usr/bin/env sh
set -eu
BASE="${BASE:-http://127.0.0.1:8182}"
TRACK_NAME="${TRACK_NAME:-Acoustic Drums Kit 3 Clean}"
SLOT="${SLOT:-7}"
FORCE="${FORCE:-0}"
ROOT="$(cd "$(dirname "$0")" && pwd)"
SAMPLE="$ROOT/samples/smoke_replace.bwmcp"

check() {
  label="$1"
  expr="$2"
  out="$(cat)"
  printf '%s' "$out" | python3 -c 'import sys,json
d=json.load(sys.stdin)
ok=bool(eval(sys.argv[2], {"d": d}))
print(("PASS " if ok else "FAIL ")+sys.argv[1]+" :: "+json.dumps(d)[:500])
sys.exit(0 if ok else 1)' "$label" "$expr"
}

echo "== GET /v1/health =="
curl -sS --max-time 10 "$BASE/v1/health" | check "health" 'd.get("ok") is True and d.get("importerExtension") == ".bwmcp"'

echo "== GET /v1/project =="
curl -sS --max-time 10 "$BASE/v1/project" | check "project" 'd.get("ok") is True and isinstance(d.get("name"), str) and len(d.get("name")) > 0'

echo "== GET /v1/session =="
curl -sS --max-time 15 "$BASE/v1/session" | check "session" 'd.get("ok") is True and len(d.get("tracks", [])) > 0'

echo "== GET /v1/kit =="
curl -sS --max-time 20 --get --data-urlencode "trackName=$TRACK_NAME" "$BASE/v1/kit" \
  | check "kit" 'd.get("ok") is True and len(d.get("pads", [])) > 0 and len(d.get("remoteControls", {}).get("parameters", [])) > 0'

echo "== pre-check slot $SLOT empty =="
PRE="$(curl -sS --max-time 15 --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" "$BASE/v1/clip/grid")"
printf '%s\n' "$PRE"
if printf '%s' "$PRE" | grep -q '"exists":true' && [ "$FORCE" != "1" ]; then
  echo "Slot $SLOT already has a clip; refusing to run smoke test (set FORCE=1 to override)."
  exit 1
fi

echo "== POST /v1/clip/grid (create) =="
CREATE_BODY="$(printf '{"trackName":"%s","slot":%s,"overwrite":%s,"mode":"replace","stepSize":0.25,"lengthBeats":4,"notes":[{"x":0,"y":36,"velocity":0.94,"duration":0.25},{"x":4,"y":38,"velocity":0.79,"duration":0.25},{"x":8,"y":36,"velocity":0.94,"duration":0.25},{"x":12,"y":38,"velocity":0.79,"duration":0.25}]}' "$TRACK_NAME" "$SLOT" "$FORCE")"
curl -sS --max-time 20 -X POST -H 'Content-Type: application/json' -d "$CREATE_BODY" "$BASE/v1/clip/grid" \
  | check "grid-create" 'd.get("ok") is True and d.get("notesWritten") == 4 and d.get("writeVerified") is True'

echo "== GET /v1/clip/grid (read after create) =="
curl -sS --max-time 20 --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" \
  --data-urlencode "stepSize=0.25" --data-urlencode "keyMin=30" --data-urlencode "keyMax=50" "$BASE/v1/clip/grid" \
  | check "grid-read" 'd.get("ok") is True and d.get("noteCount") == 4'

echo "== POST /v1/clip/import (.bwmcp replace) =="
IMPORT_BODY="$(printf '{"trackName":"%s","slot":%s,"path":"%s","overwrite":true}' "$TRACK_NAME" "$SLOT" "$SAMPLE")"
curl -sS --max-time 25 -X POST -H 'Content-Type: application/json' -d "$IMPORT_BODY" "$BASE/v1/clip/import" \
  | check "clip-import" 'd.get("ok") is True and d.get("exists") is True and d.get("settled") is True'

echo "== GET /v1/clip/grid (read after import) =="
curl -sS --max-time 20 --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" \
  --data-urlencode "stepSize=0.25" --data-urlencode "keyMin=30" --data-urlencode "keyMax=50" "$BASE/v1/clip/grid" \
  | check "grid-read-replaced" 'd.get("ok") is True and d.get("noteCount") == 2 and sorted(n["y"] for n in d["notes"]) == [36, 38]'

echo "== POST /v1/transport undo =="
curl -sS --max-time 15 -X POST -H 'Content-Type: application/json' -d '{"action":"undo"}' "$BASE/v1/transport" \
  | check "undo" 'd.get("ok") is True'

echo "== GET /v1/clip/grid (read after undo) =="
curl -sS --max-time 20 --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" \
  --data-urlencode "stepSize=0.25" --data-urlencode "keyMin=30" --data-urlencode "keyMax=50" "$BASE/v1/clip/grid" \
  | check "grid-read-restored" 'd.get("ok") is True and d.get("noteCount") == 4'

echo "== DELETE /v1/clip =="
curl -sS --max-time 15 -X DELETE --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" "$BASE/v1/clip" \
  | check "clip-delete" 'd.get("ok") is True and d.get("deleted") is True'

echo "== GET /v1/clip/grid (after delete) =="
curl -sS --max-time 20 --get --data-urlencode "trackName=$TRACK_NAME" --data-urlencode "slot=$SLOT" \
  --data-urlencode "stepSize=0.25" "$BASE/v1/clip/grid" \
  | check "grid-empty" 'd.get("ok") is True and d.get("exists") is False and d.get("noteCount") == 0'

echo "smoke test OK"
