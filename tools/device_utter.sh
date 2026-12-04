#!/usr/bin/env bash
#
# device_utter.sh - type one phrase into the app on a real device and read the
# result. Every device check in this project goes through this script.
#
# WHY THIS EXISTS
# ---------------
# The ad-hoc sequence this replaces produced five separate faults, and every one of
# them produced a result that LOOKED correct while being wrong. That is worse than a
# crash, because a crash cannot be mistaken for a pass.
#
#  1. `KEYCODE_DEL` in a loop races the on-screen keyboard. `turn off airplane mode`
#     once sat in the field as `plane mode`, and the router answered
#     "escalating plane mode" - a correct reply to garbage input.
#  2. The keyboard covers the Run button. A tap there re-runs whatever text was
#     already in the field, so the app answers a different question.
#  3. Nothing checked what the app actually received. Reading the field's text
#     attribute is the only way to know.
#  4. Spaces must be typed as %s. `urllib.parse.quote()` emits %20, which matches
#     no rule and yields a bare TIMEOUT for every phrase.
#  5. `logcat -c` before reading the result destroys the evidence, and taking the
#     last log line across the whole buffer lets a silent phrase inherit the
#     PREVIOUS phrase's result. That is how a correction appears to work when it
#     does not.
#
# This script therefore never guesses. It refuses to continue at any of those steps.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UI_QUERY="$HERE/ui_query.py"

DEVICE="${DEVICE:-38291FDJH008YC}"
PKG="com.assistant"
ACTIVITY="com.assistant/.MainActivity"
SETTLE=30
RUN_TEXT="Run"
FIELD_CLASS="android.widget.EditText"
SCOPE_PID=1
RAW_ESCAPE=0
RELAUNCH=0
RELAUNCH_WAIT=8
SHOW_RAW=0
KEEP_DUMP=0
# A run has finished when one of these appears. An empty wait is a FAIL.
TERMINAL_RE='IntentToolExecutor: exec |Tier 1 declined|Tier 1 not installed|ChatHandler:|CommandResult|declined:'

die() { printf 'device_utter: %s\n' "$*" >&2; exit 1; }
note() { printf 'device_utter: %s\n' "$*" >&2; }

usage() {
  cat >&2 <<'USAGE'
usage: device_utter.sh --phrase "turn off wifi" [options]

  --phrase PHRASE      text to submit                       (required)
  --expect REGEX       add a regex to the terminal set      (repeatable)
  --terminal REGEX     replace the terminal regex set
  --settle SECONDS     wait this long for a terminal line   (default 30)
  --device ID          adb device serial
  --run-text TEXT      label of the submit button           (default "Run")
  --no-pid             do not filter the log to our process
  --raw-escape         allow characters `input text` cannot carry
  --show-raw           print the whole log window when a phrase fails
  --relaunch           bring the app to the front before typing
                       USE THIS for network.wifi / airplane / bluetooth /
                       do-not-disturb. Executing those tools opens the system
                       Settings panel, so the NEXT phrase will find another app
                       in front. That is the app working, not a fault.
  --relaunch-wait N    seconds to wait for focus after --relaunch (default 8)
  --keep-dump          leave the screen dump on the host
USAGE
  exit 2
}

PHRASE=""
EXPECT_EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    --phrase)      PHRASE="${2:-}"; shift 2 ;;
    --expect)      EXPECT_EXTRA+=("${2:-}"); shift 2 ;;
    --terminal)    TERMINAL_RE="${2:-}"; shift 2 ;;
    --settle)      SETTLE="${2:-30}"; shift 2 ;;
    --device)      DEVICE="${2:-}"; shift 2 ;;
    --run-text)    RUN_TEXT="${2:-Run}"; shift 2 ;;
    --no-pid)      SCOPE_PID=0; shift ;;
    --raw-escape)  RAW_ESCAPE=1; shift ;;
    --relaunch)       RELAUNCH=1; shift ;;
    --relaunch-wait)  RELAUNCH_WAIT="${2:-8}"; shift 2 ;;
    --show-raw)    SHOW_RAW=1; shift ;;
    --keep-dump)   KEEP_DUMP=1; shift ;;
    -h|--help)     usage ;;
    *)             usage ;;
  esac
done

[ -n "$PHRASE" ] || usage
command -v adb >/dev/null 2>&1 || die "adb not on PATH"

WORK="$(mktemp -d)"
trap '[ "$KEEP_DUMP" -eq 1 ] || rm -rf "$WORK"' EXIT

adbs() { adb -s "$DEVICE" shell "$@"; }

dump() {
  local remote=/sdcard/device_utter_dump.xml
  adbs uiautomator dump "$remote" >/dev/null 2>&1 || return 1
  adb -s "$DEVICE" pull "$remote" "$WORK/ui.xml" >/dev/null 2>&1 || return 1
  echo "$WORK/ui.xml"
}

# "105,767,975,920" -> "540 843"
centre() {
  local b="$1" x1 y1 x2 y2 s
  # Refuse anything that is not "[n,n][n,n]" instead of evaluating it. Arithmetic
  # on a word like "wifi" is a variable expansion under `set -u` and dies with
  # "wifi: unbound variable", which reads like a device fault and is not one.
  # "[x1,y1][x2,y2]" -> "x1,y1,x2,y2". Turn the opening bracket into a comma, drop
  # the closing ones, then trim. Pure bash: a bare "[" in ${b//[} is a bracket
  # expression and matches nothing, and `sed 's/][/,/'` is an unterminated s command.
  s="${b//\[/,}"
  s="${s//\]/}"
  s="${s#,}"
  s="${s%,}"
  case "$s" in
    ''|*[!0-9,]*) echo "centre: not a bounds string: [$b]" >&2; return 1 ;;
  esac
  IFS=, read -r x1 y1 x2 y2 <<<"$s"
  for n in "$x1" "$y1" "$x2" "$y2"; do
    case "$n" in
      '') echo "centre: missing coordinate in [$b]" >&2; return 1 ;;
    esac
  done
  echo $(( (x1 + x2) / 2 )) $(( (y1 + y2) / 2 ))
}

# ---- rule 0: refuse to run with no device ---------------------------------
# Without this a disconnected phone reads as "another app is in front", because
# every dumpsys returns empty. That is the same shape of fault the harness exists
# to stop: a message that names the wrong cause sends you hunting the wrong thing.
if ! adb -s "$DEVICE" get-state >/dev/null 2>&1; then
  note "device $DEVICE is not connected - 'adb devices' lists nothing for it"
  note "this is NOT a foreground problem; reconnect the phone and run again"
  exit 1
fi

# ---- rule 1: refuse to type into another app -------------------------------
# A delegated intent leaves Messages or Clock in front. Typing then goes there.
# POLLED, not sampled once: `am start` returns before the activity is resumed, so a
# single read taken straight after launching saw the outgoing screen and wrongly
# blamed a delegated intent. With --relaunch we bring the app forward ourselves
# and then wait for it to actually take focus.
front_is_us() {
  case "$(adbs dumpsys activity activities 2>/dev/null | grep -m1 ResumedActivity || true)" in
    *"$PKG"*) return 0 ;;
    *) return 1 ;;
  esac
}

if [ "$RELAUNCH" -eq 1 ]; then
  adb -s "$DEVICE" shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
fi

FRONT_DEADLINE=$(( $(date +%s) + ${RELAUNCH_WAIT:-8} ))
while ! front_is_us && [ "$(date +%s)" -lt "$FRONT_DEADLINE" ]; do sleep 0.5; done

if ! front_is_us; then
  FRONT="$(adbs dumpsys activity activities 2>/dev/null | grep -m1 ResumedActivity || true)"
  note "foreground is not $PKG: ${FRONT:-unknown}"
  note "a delegated intent may be in front; pass --relaunch to bring the app forward"
  exit 1
fi

# ---- rule 4: refuse characters `input text` cannot carry ------------------
if [ "$RAW_ESCAPE" -eq 0 ]; then
  # Written as a loop, not a bracket expression: the set contains a backtick and a
  # backslash, and a bracket expression silently mis-parses both.
  for ch in "'" '"' ';' '&' '(' ')' '<' '>' '`' '\'; do
    case "$PHRASE" in
      *"$ch"*)
        note "phrase contains '$ch', which 'input text' cannot carry: $PHRASE"
        note "pass --raw-escape if you have encoded these yourself"
        exit 1
        ;;
    esac
  done
  if [[ "$PHRASE" == *%* ]]; then
    note "phrase contains '%', which 'input text' treats as an escape: $PHRASE"
    note "pass --raw-escape if you have encoded this yourself"
    exit 1
  fi
fi

# ---- helpers that must exist before we locate anything --------------------
# Is the keyboard up? Defined here rather than further down because the locate
# step needs it: a dump taken while the keyboard is open reshapes the window.
ime_shown() {
  case "$(adbs dumpsys input_method 2>/dev/null | grep -m1 mInputShown || true)" in
    *mInputShown=true*) return 0 ;;
    *) return 1 ;;
  esac
}

# Close the keyboard if it is up, and wait until it is gone.
dismiss_ime() {
  ime_shown || return 0
  adb -s "$DEVICE" shell input keyevent 4
  IME_DEADLINE=$(( $(date +%s) + 5 ))
  while ime_shown && [ "$(date +%s)" -lt "$IME_DEADLINE" ]; do sleep 0.3; done
  return 0
}

# ui_query exits 1 when nothing matches; swallow that so callers can test -z.
locate() { python3 "$UI_QUERY" "$@" 2>/dev/null || true; }

scroll_down() {
  adb -s "$DEVICE" shell input swipe 540 1600 540 700 220 >/dev/null 2>&1 || true
  sleep 0.6
}

# ---- locate the field and the button from a fresh dump --------------------
# rule 2: never hard-coded coordinates; the layout moves as the transcript grows.
#
# Both nodes are found with a bounded retry. Run gets a scroll: the app puts the
# whole transcript in one ScrollView, so once enough turns accumulate the submit
# row sits below the fold - and uiautomator reports only VISIBLE nodes, so it
# simply is not in the dump.
FIELD_LINE=""
for attempt in 1 2 3 4; do
  dismiss_ime
  DUMP1="$(dump)" || die "uiautomator dump failed"
  FIELD_LINE="$(locate --dump "$DUMP1" --class "$FIELD_CLASS")"
  [ -n "$FIELD_LINE" ] && break
  note "no $FIELD_CLASS on screen (attempt $attempt); scrolling and retrying"
  scroll_down
done
[ -n "$FIELD_LINE" ] || die "no $FIELD_CLASS in the current screen - is the app showing?"
# Split on the TAB only. `read -r a b` splits on any whitespace, so a field that
# already holds multi-word text ("switch wifi off") put "wifi" into the bounds
# variable and centre() then evaluated it as arithmetic: "wifi: unbound variable".
FIELD_TEXT="$(cut -f1 <<<"$FIELD_LINE")"
FIELD_BOUNDS="$(cut -f2 <<<"$FIELD_LINE")"

RUN_LINE="$(locate --dump "$DUMP1" --text "$RUN_TEXT")"
if [ -z "$RUN_LINE" ]; then
  note "'$RUN_TEXT' is not visible; it is below the fold - scrolling to find it"
  for attempt in 1 2 3 4; do
    scroll_down
    DUMP1="$(dump)" || die "uiautomator dump failed"
    RUN_LINE="$(locate --dump "$DUMP1" --text "$RUN_TEXT")"
    [ -n "$RUN_LINE" ] && break
  done
fi
[ -n "$RUN_LINE" ] || die "no button labelled '$RUN_TEXT' in the current screen"
RUN_BOUNDS="$(cut -f2 <<<"$RUN_LINE")"

read -r FX FY <<<"$(centre "$FIELD_BOUNDS")"
read -r RX RY <<<"$(centre "$RUN_BOUNDS")"

# ---- rule 1b: re-assert the foreground IMMEDIATELY before typing ----------
# Fault measured 2026-10-15: our app lost foreground between the rule-1 check and
# the tap, so the harness typed "what is the capital of France" into the Nexus
# Launcher's search field. Rule 6 caught it ("field holds [Search web and more]")
# and refused to submit - correct, but only after the damage. The window between
# the opening check and the tap is seconds long and a delegated intent or a
# launcher swipe can land in it, so the check is repeated here rather than only
# at the start.
if ! front_is_us; then
  note "lost the foreground since the start of this run:"
  note "  $(adbs dumpsys activity activities 2>/dev/null | grep -m1 ResumedActivity || true)"
  note "  something took focus while the screen was being read."
  note "relaunch the app, then run again: $0 --phrase \"$PHRASE\" --relaunch"
  exit 1
fi

# ---- focus, clear, type --------------------------------------------------
# Each step waits for the one before it. Sending them back to back loses text:
# `input keycombination` returns before the IME has applied the selection, so the
# delete that follows clears one character instead of the selection, and the
# `input text` after that lands while the keyboard is still opening.
adb -s "$DEVICE" shell input tap "$FX" "$FY"
sleep 1.2

# rule 3: select all, then ONE delete. A delete loop races the keyboard.
adb -s "$DEVICE" shell input keycombination 113 29 >/dev/null 2>&1 \
  || die "this device has no 'input keycombination'; cannot clear the field safely"
sleep 0.6
adb -s "$DEVICE" shell input keyevent 67
sleep 0.6

# rule 4: spaces are %s here, never %20.
TYPED="${PHRASE// /%s}"
adb -s "$DEVICE" shell input text "$TYPED"

# Do not trust a fixed sleep. Poll the field until it holds the phrase, and if it
# never does, focus and type again once - a tap that missed focus looks exactly
# like a typing fault otherwise.
ACTUAL=""
for attempt in 1 2 3; do
  DEADLINE=$(( $(date +%s) + 4 ))
  while [ "$(date +%s)" -lt "$DEADLINE" ]; do
    DUMP2="$(dump)" || die "uiautomator dump failed"
    ACTUAL="$(locate --dump "$DUMP2" --class "$FIELD_CLASS" | cut -f1)"
    [ "$ACTUAL" = "$PHRASE" ] && break
    sleep 0.5
  done
  [ "$ACTUAL" = "$PHRASE" ] && break
  note "field holds [$ACTUAL] after attempt $attempt; focusing and typing again"
  adb -s "$DEVICE" shell input tap "$FX" "$FY"
  sleep 1.0
  adb -s "$DEVICE" shell input text "$TYPED"
  sleep 0.8
done

# ---- rule 5: the keyboard covers the Run button; close it if it is up -----
# BACK is sent ONLY when the keyboard is actually up. An unconditional BACK is a
# navigation key: with no IME open it pops our own activity and reveals whatever
# was underneath it. On device that surfaced an earlier `com.google.android.gms/
# .nearby.discovery.devices.DevicesListActivity`, and the next run then refused
# because our app was not in front. Both symptoms, one cause.
dismiss_ime

if ime_shown; then
  note "keyboard still shown after BACK"
  note "the Run button is underneath it; a tap would re-run the old text"
  exit 1
fi

# ---- rule 6: prove the app received the phrase ---------------------------
# $ACTUAL was already read and polled for above, so no second guess is needed.
if [ "$ACTUAL" != "$PHRASE" ]; then
  note "field holds : [$ACTUAL]"
  note "phrase sent : [$PHRASE]"
  note "REFUSING to submit - the app would receive different text"
  exit 1
fi

# ---- rule 5: read the log from a timestamp, never clear it ---------------
# The format has a space in it, so it must reach the device as ONE argument.
# `adbs` forwards "$@" and adb joins them with spaces, so an unquoted
# `adbs date '+%m-%d %H:%M:%S.000'` arrives as two arguments and toybox answers
# "Max 1 argument" - leaving T0 empty and the whole log read unscoped.
T0="$(adbs "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')"
PID=""
if [ "$SCOPE_PID" -eq 1 ]; then
  PID="$(adbs pidof "$PKG" | tr -d '\r' | awk '{print $1}')"
  [ -n "$PID" ] || die "app process is not running - start it first"
fi

LOG_ARGS=(-d -T "$T0")
[ -n "$PID" ] && LOG_ARGS+=(--pid="$PID")

adb -s "$DEVICE" shell input tap "$RX" "$RY"

# ---- rule 8: wait for a declared end line; an empty wait is a FAIL -------
if [ ${#EXPECT_EXTRA[@]} -gt 0 ]; then
  EXTRA="$(IFS='|'; echo "${EXPECT_EXTRA[*]}")"
  TERMINAL_RE="$TERMINAL_RE|$EXTRA"
fi

MATCH=""
DEADLINE=$(( $(date +%s) + SETTLE ))
while [ "$(date +%s)" -lt "$DEADLINE" ]; do
  MATCH="$(adb -s "$DEVICE" logcat "${LOG_ARGS[@]}" 2>/dev/null \
           | grep -E "$TERMINAL_RE" | head -1 || true)"
  [ -n "$MATCH" ] && break
  sleep 1
done

if [ -n "$MATCH" ]; then
  printf 'PASS | %s | %s\n' "$PHRASE" "$(sed 's/^[^:]*:[^:]*: //' <<<"$MATCH" | tr -d '\r')"
  exit 0
fi

printf 'FAIL | %s | no terminal line within %ss\n' "$PHRASE" "$SETTLE"
if [ "$SHOW_RAW" -eq 1 ]; then
  note "--- raw window from $T0 ---"
  adb -s "$DEVICE" logcat "${LOG_ARGS[@]}" 2>/dev/null | tail -60 || true
fi
exit 1