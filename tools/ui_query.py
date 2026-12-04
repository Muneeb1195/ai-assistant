#!/usr/bin/env python
"""Read a `uiautomator dump` file and print the attributes of one node.

The harness must never hard-code screen coordinates. The layout moves whenever the
transcript grows, and a stale coordinate does not fail loudly - it taps something
else and the app answers a different question. So every tap goes through this.

Usage:
    ui_query.py --dump FILE --class android.widget.EditText
    ui_query.py --dump FILE --text Run
    ui_query.py --dump FILE --text Run --clickable

Output, one line, TAB separated:
    <text attribute>\t<bounds attribute>

Exit 1 if no node matches, so the caller can stop instead of guessing.
"""
import argparse
import sys
import xml.etree.ElementTree as ET


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dump", required=True)
    ap.add_argument("--class", dest="cls")
    ap.add_argument("--text")
    ap.add_argument("--contains", action="store_true",
                    help="match --text as a substring rather than exactly")
    ap.add_argument("--clickable", action="store_true",
                    help="walk up to the nearest clickable ancestor")
    args = ap.parse_args()

    try:
        root = ET.parse(args.dump).getroot()
    except (ET.ParseError, OSError) as exc:
        print(f"ui_query: cannot read {args.dump}: {exc}", file=sys.stderr)
        return 2

    node = None
    for candidate in root.iter("node"):
        if args.cls and candidate.get("class") == args.cls:
            node = candidate
            break
        if args.text:
            value = candidate.get("text") or ""
            if (args.contains and args.text in value) or \
               (not args.contains and value == args.text):
                node = candidate
                break

    if node is None:
        what = f"class={args.cls}" if args.cls else f"text={args.text!r}"
        print(f"ui_query: no node with {what}", file=sys.stderr)
        return 1

    if args.clickable:
        # The visible label of a button is usually not itself clickable. Walk to
        # the nearest ancestor that is, so the tap lands on the real target.
        target = node
        for parent in root.iter():
            if target in list(parent):
                if parent.get("clickable") == "true":
                    node = parent
                    break
                target = parent

    print(f"{node.get('text') or ''}\t{node.get('bounds') or ''}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())