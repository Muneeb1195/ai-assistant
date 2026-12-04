#!/usr/bin/env bash
#
# test_device_utter.sh - drive tools/device_utter.sh against a FAKE adb, on the host.
#
# WHY THIS EXISTS
# ---------------
# A harness is only as good as its refusals. Each of the five faults it guards
# against produced a result that looked correct while being wrong, so a harness that
# only works when everything is well will not prevent any of them.
#
# This test scripts the device state that caused each fault and asserts the harness
# REFUSES rather than reporting a pass. It needs no device and no real adb.
#
# Run:  tools/test_device_utter.sh
# NOT part of ./gradlew test - it is a shell test of a shell tool.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UTTER="$HERE/device_utter.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PASS=0
FAIL=0
ok()   { PASS=$((PASS+1)); printf 'ok   | %s\n' "$1"; }
bad()  { FAIL=$((FAIL+1)); printf 'FAIL | %s | %s\n' "$1" "${2:-}"; }

dump_node() { # dump_node <field-text> <run-text>
  cat <<XML
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="$1" resource-id="" class="android.widget.EditText" package="com.assistant" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[100,700][900,900]" />
  <node index="1" text="$2" resource-id="" class="android.widget.TextView" package="com.assistant" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[168,978][231,1031]" />
</hierarchy>
XML
}

# --- the fake adb ---------------------------------------------------------
# Replays scripted device state. Every switch exists because a real fault needed it.
write_fake_adb() {
  cat > "$WORK/adb" <<'FAKE'
#!/usr/bin/env bash
# Record every invocation so the test can assert on behaviour, not just output.
echo "$*" >> "$FAKE_ADB_CALLS"

# drop the leading -s <serial>
[ "${1:-}" = "-s" ] && shift 2

case "${1:-}" in
  shell)
    shift
    case "${1:-}" in
      dumpsys)
        case "${2:-}" in
          activity)
            # FAKE_LOST_FOCUS=1 models the real fault: our app is in front when the
            # harness starts, then something takes focus before it types. The
            # harness reads the foreground twice, so answer differently each time.
            if [ "${FAKE_LOST_FOCUS:-0}" = "1" ]; then
              m=$(cat "$FAKE_ACT_COUNT" 2>/dev/null || echo 0)
              m=$((m+1)); echo "$m" > "$FAKE_ACT_COUNT"
              # The harness reads the foreground three times before typing: the
              # poll at rule 1, the assertion at rule 1, and the RE-ASSERT at
              # rule 1b. Only the third is the one under test, so the fake hands
              # over focus on that call and not before.
              if [ "$m" -ge 3 ]; then
                echo "  topResumedActivity=ActivityRecord{abc u0 com.google.android.apps.nexuslauncher/.NexusLauncherActivity t9}"
              else
                echo "  topResumedActivity=ActivityRecord{abc u0 com.assistant/.MainActivity t1}"
              fi
            else
              echo "  topResumedActivity=ActivityRecord{abc u0 com.assistant/.MainActivity t1}"
            fi ;;
          input_method) echo "  mInputShown=${FAKE_IME_SHOWN}" ;;
        esac
        ;;
      uiautomator)
        # The harness dumps twice: before typing, then after. Each sees its own state.
        n=$(cat "$FAKE_DUMP_COUNT" 2>/dev/null || echo 0)
        n=$((n+1)); echo "$n" > "$FAKE_DUMP_COUNT"
        if [ "$n" -ge 2 ]; then cp "$FAKE_DUMP_AFTER" "$FAKE_DUMP_OUT"
        else                      cp "$FAKE_DUMP_BEFORE" "$FAKE_DUMP_OUT"; fi
        echo "UI hierchary dumped to: /sdcard/device_utter_dump.xml"
        ;;
      # date* not date: the harness now passes the whole command as ONE argument
      # (adbs forwards "$@" and adb joins them, so an unquoted format string with
      # a space in it reaches toybox split and it answers "Max 1 argument").
      date*)  echo "10-14 15:00:00.000" ;;
      pidof)  echo "${FAKE_PID:-4242}" ;;
      input)  : ;;   # taps, keys and text: nothing to emulate
    esac
    ;;
  pull) cp "$FAKE_DUMP_OUT" "${3:-}" ;;
  logcat)
    for a in "$@"; do
      if [ "$a" = "-c" ]; then echo "CLEARED" >> "$FAKE_ADB_CLEARED"; fi
    done
    # Honour -T exactly as real logcat does. Without this the fake returns the
    # whole buffer for every call, so a harness that forgot its time window is
    # indistinguishable from one that used it - and the "never inherits" check
    # below cannot fail for the fault it exists to catch.
    T=""; prev=""
    for a in "$@"; do
      [ "$prev" = "-T" ] && T="$a"
      prev="$a"
    done
    [ -s "$FAKE_LOG" ] || exit 0
    if [ -n "$T" ]; then
      awk -v t="$T" 'substr($0,1,18) >= t' "$FAKE_LOG"
    else
      cat "$FAKE_LOG"
    fi
    ;;
esac
exit 0
FAKE
  chmod +x "$WORK/adb"
}

setup() { # setup <field-before> <field-after> <ime> <logfile> [lost-focus]
  rm -f "$WORK/calls" "$WORK/cleared" "$WORK/count"
  export FAKE_ADB_CALLS="$WORK/calls"
  export FAKE_ADB_CLEARED="$WORK/cleared"
  export FAKE_DUMP_COUNT="$WORK/count"
  export FAKE_DUMP_OUT="$WORK/ui.xml"
  export FAKE_DUMP_BEFORE="$WORK/ui_before.xml"
  export FAKE_DUMP_AFTER="$WORK/ui_after.xml"
  export FAKE_FIELD_TEXT_BEFORE="$1"
  export FAKE_FIELD_TEXT_AFTER="$2"
  export FAKE_IME_SHOWN="$3"
  export FAKE_ACT_COUNT="$WORK/actcount"
  export FAKE_LOST_FOCUS="${5:-0}"
  export FAKE_LOG="$4"
  dump_node "$1" Run > "$FAKE_DUMP_BEFORE"
  dump_node "$2" Run > "$FAKE_DUMP_AFTER"
  cp "$FAKE_DUMP_BEFORE" "$FAKE_DUMP_OUT"
}

run_harness() { PATH="$WORK:$PATH" "$UTTER" --device fake --settle 2 "$@" 2>&1; }

PHRASE="turn off wifi"
GOODLOG="$WORK/good.log"
cat > "$GOODLOG" <<'LOG'
10-14 15:00:01.100 4242 4242 D IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=false)}
LOG
EMPTYLOG="$WORK/empty.log"; : > "$EMPTYLOG"
# A PREVIOUS run's result, dated before the harness takes its clock reading
# (the fake device answers `date` with 10-14 15:00:00.000). A harness that reads
# the whole buffer instead of from -T would see this line first and report it as
# this run's answer - the exact fault that made a silent phrase look correct.
STALELOG="$WORK/stale.log"
cat > "$STALELOG" <<'LOG'
10-14 14:59:50.000 4242 4242 D IntentToolExecutor: exec network.wifi {enabled=Bool(enabled=false)}
LOG

write_fake_adb

# 1. happy path -------------------------------------------------------------
setup "leftover text" "$PHRASE" false "$GOODLOG"
OUT="$(run_harness --phrase "$PHRASE")"
if grep -q '^PASS | turn off wifi |' <<<"$OUT" && grep -q 'enabled=false' <<<"$OUT"; then
  ok "reports PASS and the matched line on a clean run"
else
  bad "reports PASS and the matched line on a clean run" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 2. keyboard still open ----------------------------------------------------
# Fault 2: the keyboard covers Run, so a tap would re-run the old text.
setup "leftover text" "$PHRASE" true "$GOODLOG"
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q 'keyboard still shown' <<<"$OUT"; then
  ok "refuses while the keyboard is open"
else
  bad "refuses while the keyboard is open" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 3. wrong app in front -----------------------------------------------------
# A delegated intent leaves Messages or Clock in front.
setup "leftover text" "$PHRASE" false "$GOODLOG"
sed -i.bak 's/com.assistant\/.MainActivity/com.google.android.apps.messaging/' "$WORK/adb"
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q 'foreground is not' <<<"$OUT"; then
  ok "refuses when another app is in front"
else
  bad "refuses when another app is in front" "$(tr '\n' ' ' <<<"$OUT")"
fi
mv "$WORK/adb.bak" "$WORK/adb"

# 3b. the app loses the foreground WHILE the screen is being read ----------
# Fault measured 2026-10-15: the harness typed into the Nexus Launcher's search
# field because our app lost focus between the opening foreground check and the
# tap. The first check sees our app; the second sees the launcher. Without the
# re-assert the harness types into the launcher, and only rule 6's field-text
# comparison stops it - after the damage.
setup "lost focus" "" false "$GOODLOG" 1
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q 'lost the foreground' <<<"$OUT" \
   && ! grep -q 'input tap' "$WORK/calls"; then
  ok "refuses when the app loses the foreground before typing"
else
  bad "refuses when the app loses the foreground before typing" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 4. the field holds something else ----------------------------------------
# Fault 1: the delete loop raced the keyboard and ate the start of the phrase.
setup "leftover text" "plane mode" false "$GOODLOG"
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q 'REFUSING to submit' <<<"$OUT" \
   && grep -q 'plane mode' <<<"$OUT"; then
  ok "refuses when the field holds different text (the delete race)"
else
  bad "refuses when the field holds different text (the delete race)" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 5. no terminal line -------------------------------------------------------
# Fault 5: the old harness took the last line in the buffer, so a silent phrase
# inherited the previous phrase's result and looked like a pass.
setup "leftover text" "$PHRASE" false "$EMPTYLOG"
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q '^FAIL | turn off wifi | no terminal line' <<<"$OUT"; then
  ok "reports FAIL when nothing answers, and never inherits a result"
else
  bad "reports FAIL when nothing answers, and never inherits a result" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 5b. a previous run's result is in the buffer, this run answered nothing ----
# Same fault, harder case: the buffer is not empty, it holds a PASS-shaped line
# from the previous run. Reporting it as this run's answer is precisely how a
# broken run was made to look correct. The harness must window its read and still
# report FAIL.
setup "leftover text" "$PHRASE" false "$STALELOG"
OUT="$(run_harness --phrase "$PHRASE")"
if [ $? -ne 0 ] && grep -q '^FAIL | turn off wifi | no terminal line' <<<"$OUT"; then
  ok "ignores a previous run's terminal line left in the buffer"
else
  bad "ignores a previous run's terminal line left in the buffer" "$(tr '\n' ' ' <<<"$OUT")"
fi

# 6. never clears the log --------------------------------------------------
# Fault 5, first half: `logcat -c` before reading destroyed the evidence.
setup "leftover text" "$PHRASE" false "$GOODLOG"
run_harness --phrase "$PHRASE" >/dev/null
if [ ! -s "$FAKE_ADB_CLEARED" ]; then
  ok "never clears the log buffer; reads it from a timestamp instead"
else
  bad "never clears the log buffer; reads it from a timestamp instead" "harness ran 'logcat -c'"
fi

# 7. types spaces as %s, never %20 ----------------------------------------
setup "leftover text" "turn off wifi" false "$GOODLOG"
run_harness --phrase "$PHRASE" >/dev/null
if grep -q 'input text turn%soff%swifi' "$FAKE_ADB_CALLS"; then
  ok "encodes spaces as %s"
else
  bad "encodes spaces as %s" "$(grep 'input text' "$FAKE_ADB_CALLS" | tr '\n' ' ')"
fi
if grep -q '%20' "$FAKE_ADB_CALLS"; then
  bad "never emits %20" "harness emitted %20"
else
  ok "never emits %20"
fi

# 8. clears with select-all then ONE delete --------------------------------
# A delete loop races the keyboard.
setup "leftover text" "$PHRASE" false "$GOODLOG"
run_harness --phrase "$PHRASE" >/dev/null
if grep -q 'keycombination 113 29' "$FAKE_ADB_CALLS" \
   && [ "$(grep -c 'input keyevent 67' "$FAKE_ADB_CALLS")" -eq 1 ]; then
  ok "clears with select-all then exactly one delete"
else
  bad "clears with select-all then exactly one delete" "$(grep -E 'keycombination|keyevent 67' "$FAKE_ADB_CALLS" | tr '\n' ' ')"
fi

# 9. no hard-coded coordinates --------------------------------------------
setup "leftover text" "$PHRASE" false "$GOODLOG"
run_harness --phrase "$PHRASE" >/dev/null
# The fixture field is [100,700][900,900], so its centre is 500 800. A harness
# that stored the coordinate would tap 540 843 instead - which is what the real
# device's field happens to centre on. Asserting only "did not tap 540 843"
# passed for the wrong reason once: centre() itself was returning 512 383987
# because `sed 's/[][]//g'` left "105,767975,920" and the parser took the second
# field as 767975. Require the DERIVED point, which a stored number cannot be.
if grep -q 'input tap 500 800' "$FAKE_ADB_CALLS" && ! grep -q 'input tap 540 843' "$FAKE_ADB_CALLS"; then
  ok "takes the field position from the dump, not from a stored number"
else
  bad "takes the field position from the dump, not from a stored number" \
      "tapped: $(grep -o 'input tap [0-9 ]*' "$FAKE_ADB_CALLS" | tr '\n' ';')"
fi

# 10. refuses characters input text cannot carry ----------------------------
setup "leftover text" "$PHRASE" false "$GOODLOG"
OUT="$(run_harness --phrase "what's up")"
if [ $? -ne 0 ] && grep -q "cannot carry" <<<"$OUT"; then
  ok "refuses a quote rather than sending a mangled phrase"
else
  bad "refuses a quote rather than sending a mangled phrase" "$(tr '\n' ' ' <<<"$OUT")"
fi

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]