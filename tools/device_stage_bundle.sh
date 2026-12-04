#!/usr/bin/env bash
#
# device_stage_bundle.sh - put exactly one .litertlm in files/models/ and prove it
# arrived intact.
#
# WHY THIS EXISTS
# ---------------
# Two models staged at once is a silent trap. `ModelResolver` and `TierModelResolver`
# both pick a bundle by a rule, not by name, so the wrong bundle can be benchmarked
# or loaded while the log still looks healthy. Parking the others in files/hold/
# makes the choice unambiguous.
#
# The other half is integrity. A bundle is 292 MB; a truncated push still produces a
# file, and a truncated file produces a runtime fault that looks like a model fault.
# So the script compares the sha256 on the device against the sha256 on the host and
# stops if they differ.
set -euo pipefail

DEVICE="${DEVICE:-38291FDJH008YC}"
PKG="com.assistant"
SANDBOX_MODELS="files/models"
SANDBOX_HOLD="files/hold"

die() { printf 'stage: %s\n' "$*" >&2; exit 1; }

usage() {
  cat >&2 <<'USAGE'
usage:
  device_stage_bundle.sh push LOCAL.litertlm [REMOTE_NAME]
  device_stage_bundle.sh list
USAGE
  exit 2
}

adbs() { adb -s "$DEVICE" shell "$@"; }

cmd="${1:-}"; shift || true
case "$cmd" in
  push) ;;
  list) ;;
  *) usage ;;
esac

[ "$(adbs pidof "$PKG" | tr -d '\r' | wc -w)" -ge 0 ] || true
adb -s "$DEVICE" get-state >/dev/null 2>&1 || die "device $DEVICE is not connected"

if [ "$cmd" = list ]; then
  echo "--- models (these are candidates) ---"
  adbs "run-as $PKG sh -c 'ls -la $SANDBOX_MODELS 2>/dev/null'"
  echo "--- hold (parked, not candidates) ---"
  adbs "run-as $PKG sh -c 'ls -la $SANDBOX_HOLD 2>/dev/null'"
  exit 0
fi

LOCAL="${1:-}"; [ -n "$LOCAL" ] || usage
[ -f "$LOCAL" ] || die "no such file: $LOCAL"
NAME="${2:-$(basename "$LOCAL")}"

LOCAL_BYTES="$(stat -c%s "$LOCAL")"
LOCAL_SHA="$(sha256sum "$LOCAL" | cut -d' ' -f1)"
echo "host  : $NAME  $LOCAL_BYTES B  ${LOCAL_SHA:0:16}"

adbs "run-as $PKG sh -c 'mkdir -p $SANDBOX_HOLD'"

# Park everything already staged, so exactly one bundle can be a candidate.
while read -r existing; do
  [ -n "$existing" ] || continue
  [ "$existing" = "$NAME" ] && continue
  echo "hold  : $existing"
  adbs "run-as $PKG sh -c '[ -f $SANDBOX_MODELS/$existing ] && mv $SANDBOX_MODELS/$existing $SANDBOX_HOLD/$existing || true'"
done < <(adbs "run-as $PKG sh -c 'ls $SANDBOX_MODELS 2>/dev/null'" | tr -d '\r')

echo "push  : streaming $LOCAL_BYTES B"
adbs "run-as $PKG rm -f $SANDBOX_MODELS/$NAME"
adbs "run-as $PKG sh -c 'cat > $SANDBOX_MODELS/$NAME'" < "$LOCAL"
adbs "run-as $PKG chmod 644 $SANDBOX_MODELS/$NAME"

DEVICE_SHA="$(adbs "run-as $PKG sha256sum $SANDBOX_MODELS/$NAME" | tr -d '\r' | awk '{print $1}')"
DEVICE_BYTES="$(adbs "run-as $PKG sh -c 'stat -c %s $SANDBOX_MODELS/$NAME 2>/dev/null || wc -c < $SANDBOX_MODELS/$NAME'" | tr -d '\r' | awk '{print $1}')"

echo "device: $NAME  ${DEVICE_BYTES:-?} B  ${DEVICE_SHA:0:16}"

if [ "$DEVICE_SHA" != "$LOCAL_SHA" ]; then
  die "sha256 mismatch - the push was truncated or corrupted"
fi
if [ -n "$DEVICE_BYTES" ] && [ "$DEVICE_BYTES" != "$LOCAL_BYTES" ]; then
  die "size mismatch: host $LOCAL_BYTES, device ${DEVICE_BYTES}"
fi

echo
echo "OK. Next: relaunch the app, then run tools/device_utter.sh --phrase '<phrase>'"