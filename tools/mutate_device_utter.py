#!/usr/bin/env python
"""Mutation-verify tools/device_utter.sh against tools/test_device_utter.sh.

Run: python3 tools/mutate_device_utter.py   (exit 0 = every rule is guarded)

Each mutation must make exactly the named check FAIL. The harness is restored
after every run, so the working copy is never left mutated.
"""
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path("/home/muneeb/Projects/ai_assistant")
SRC = ROOT / "tools" / "device_utter.sh"
TEST = ROOT / "tools" / "test_device_utter.sh"
BAK = pathlib.Path("/tmp/utter.bak")

# (name, old, new, check-label that must start failing)
MUTATIONS = [
    ("hard-coded field coordinate",
     'read -r FX FY <<<"$(centre "$FIELD_BOUNDS")"',
     'FX=540; FY=843',
     "takes the field position from the dump, not from a stored number"),

    ("no IME check",
     "  *mInputShown=false*) ;;",
     "  *) ;;",
     "refuses while the keyboard is open"),

    ("no field-text comparison",
     'if [ "$FIELD_TEXT" != "$PHRASE" ]; then',
     "if false; then",
     "refuses when the field holds different text (the delete race)"),

    ("single quote no longer refused",
     """for ch in "'" '"' ';' '&' '(' ')' '<' '>' '`' '\\'; do""",
     """for ch in '"' ';' '&' '(' ')' '<' '>' '`' '\\'; do""",
     "refuses a quote rather than sending a mangled phrase"),

    ("clears the log buffer",
     "LOG_ARGS=(-d -T \"$T0\")",
     "LOG_ARGS=(-d -T \"$T0\")\nadb -s \"$DEVICE\" logcat -c",
     "never clears the log buffer; reads it from a timestamp instead"),

    ("reads the whole buffer, not a time window",
     'LOG_ARGS=(-d -T "$T0")',
     "LOG_ARGS=(-d)",
     "ignores a previous run's terminal line left in the buffer"),
]


def check_fails(label: str) -> bool:
    p = subprocess.run(["bash", str(TEST)], capture_output=True, text=True, cwd=ROOT)
    out = p.stdout + p.stderr
    for line in out.splitlines():
        s = line.strip()
        if s.startswith(("ok", "FAIL", "not ok")) and label in s:
            return not s.startswith("ok")
    return False


def main() -> int:
    shutil.copy(SRC, BAK)
    original = BAK.read_text()
    bad = 0
    try:
        for name, old, new, label in MUTATIONS:
            if old not in original:
                print(f"SKIP  {name}: pattern not found -> {old[:60]!r}")
                bad += 1
                continue
            SRC.write_text(original.replace(old, new, 1))
            caught = check_fails(label)
            SRC.write_text(original)
            print(f"{'ok  ' if caught else 'MISS'}  {name} -> {label}")
            if not caught:
                bad += 1
    finally:
        SRC.write_text(original)
    print()
    print("harness restored:", SRC.read_text() == original)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())