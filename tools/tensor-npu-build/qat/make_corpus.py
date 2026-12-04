#!/usr/bin/env python3
"""Generate the QAT corpus for FunctionGemma 270M.

## Why synthetic, from our own catalog

Two reasons, both load-bearing.

1. **The float model's actual failure is inventing tool names.** The quality gate
   shows it answering `time.alarm.set` with `set_alarm_set`, `query.battery`
   with `turn_battery`, and `app.open` with `show_maps`. That is a naming
   failure, not a formatting failure, and it is exactly what a corpus carrying
   our own tool ids fixes. We can generate that corpus for free because *we own
   the catalog* -- there is no gated MobileActions dataset to beg for.

2. **Train/test format must match byte for byte.** The runtime renders prompts
   with MiniJinja inside native code, and its conventions are not guessable. I
   first transcribed them by hand and got two of them wrong: `STRING_ARRAY`
   renders as `type:<escape>ARRAY<escape>` with a preceding
   `items:{type:<escape>STRING<escape>}` (not the literal `STRING_ARRAY`), and
   `required` preserves **declaration order** even though `properties` is
   alphabetically sorted.

So this script does not render prompts at all. It builds a [SchemaTool] per
tool carrying our real catalog schema and calls the runtime's own
`render_message_to_string`, which is the same code the phone runs. Whatever it
emits is by construction what inference will emit. It costs ~1 ms per prompt.

The one thing still hand-rendered is the *target* completion, because nothing
in the runtime renders an assistant tool call. That format is transcribed from
`chat_template.jinja` -- the `tool_calls` branch and its `format_argument`
macro -- and [render_call] documents each rule.

## Subsetting matters

`Tier1Handler.DEFAULT_MAX_TOOLS = 6`, so the app sends a handful of tools, not
all 22. Training on the full catalog would be training on a prompt the model
will never see. Every example therefore carries **4-6 tools**, one of which is
the target.
"""
from __future__ import annotations

import argparse
import json
import random
import re
from pathlib import Path

from litert_lm import Engine, Backend, SamplerConfig
from litert_lm.interfaces import Tool

ESC = "<escape>"

# Catalog ParamType -> the JSON Schema type our app actually sends
# (ToolSchema.jsonType in data/intent). TIME and DURATION are strings on
# purpose; a 270M model cannot be trusted with a parameterised type.
JSON_TYPE = {
    "STRING": "string", "NUMBER": "number", "BOOLEAN": "boolean",
    "TIME": "string", "DURATION": "string", "STRING_ARRAY": "array",
}


class SchemaTool(Tool):
    """A [Tool] whose schema is supplied verbatim.

    Bypasses `tool_from_function`, which derives the schema from Python type
    hints and therefore renders `list` as `STRING` instead of `ARRAY`. This is
    the object that lets the runtime render *our* schema.
    """

    def __init__(self, definition: dict):
        self._d = definition
        params = definition["params"]
        properties = {}
        for p in params:
            entry = {"type": JSON_TYPE[p["type"]], "description": p["description"]}
            if p["type"] == "STRING_ARRAY":
                entry["items"] = {"type": "string"}
            properties[p["name"]] = entry
        schema = {"type": "object", "properties": properties}
        if params:
            # Declaration order, not sorted -- MiniJinja preserves this list.
            schema["required"] = [p["name"] for p in params if p["required"]]
        self._schema = {"function": {
            "name": definition["id"],
            "description": definition["description"],
            "parameters": schema,
        }}

    def get_tool_description(self) -> dict:
        return self._schema

    def execute(self, param):
        raise NotImplementedError("this tool exists only to be rendered")


# ---------------------------------------------------------------- call format

def fmt_value(v) -> str:
    """Render one call argument as `format_argument` does in chat_template.jinja.

    The asymmetry that a hand-written corpus most often gets wrong: **values**
    are escape-wrapped when they are strings, but **keys never are** (the call
    site passes `escape_keys=False`). Booleans are bare `true`/`false`, numbers
    bare, sequences become `[a,b]` with each element escaped.
    """
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, str):
        return f"{ESC}{v}{ESC}"
    if isinstance(v, (int, float)):
        return str(v)
    if isinstance(v, (list, tuple)):
        return "[" + ",".join(fmt_value(x) for x in v) + "]"
    raise TypeError(f"unrenderable argument type: {type(v)!r}")


def render_call(name: str, args: dict) -> str:
    """`<start_function_call>call:NAME{k:v,...}<end_function_call>`.

    Args are alphabetically sorted (`arguments | dictsort`).
    """
    body = ",".join(f"{k}:{fmt_value(args[k])}" for k in sorted(args))
    return f"<start_function_call>call:{name}{{{body}}}<end_function_call>"


# ------------------------------------------------------------------ templates

TIMES = ["7am", "6:30am", "7:45 am", "noon", "midnight", "8pm", "9:15",
         "5:30 in the morning", "10 o'clock tonight", "half past 6"]
DURATIONS = ["5 minutes", "ten minutes", "15 minutes", "20 minutes", "30 minutes",
             "an hour", "45 seconds", "2 hours", "90 minutes"]
PEOPLE = ["mom", "dad", "Alex", "Sarah", "my brother", "Priya", "John",
          "my sister", "Dr Chen", "Sam"]
APPS = ["Maps", "Spotify", "YouTube", "Slack", "Gmail", "Camera", "Chrome",
        "Messages", "Calculator", "Settings"]
PLAY = ["jazz", "some jazz", "rock music", "the news", "my playlist",
        "something by Radiohead", "lo-fi beats", "classical music"]
LABELS = ["work", "gym", "wake up", "meds", "call back", "meeting", "lunch"]

TEMPLATES: list[tuple[str, list[str], dict[str, list[str]]]] = [
    ("time.alarm.set", [
        "set an alarm for {time}", "wake me up at {time}", "alarm {time}",
        "can you set an alarm for {time}", "I need to get up at {time}",
        "set a {label} alarm for {time}", "alarm for {time} on {repeat}",
        "remind me at {time} with the alarm app",
    ], {"time": TIMES, "label": LABELS, "repeat": ["monday", "weekdays", "every weekday"]}),
    ("time.timer.set", [
        "set a timer for {duration}", "start a {duration} timer",
        "time me for {duration}", "give me {duration}",
        "set a timer for {duration} called {label}",
        "I need {duration} on the clock",
    ], {"duration": DURATIONS, "label": LABELS}),
    ("time.reminder.add", [
        "remind me to {text}", "add a reminder to {text}",
        "remind me to {text} at {time}", "set a reminder for {text} {time}",
        "don't let me forget to {text}",
    ], {"text": ["take the milk", "call the dentist", "email Priya",
                 "buy groceries", "finish the report", "water the plants",
                 "take out the bins"],
        "time": ["at 6pm", "tomorrow morning", "at 9", "tonight"]}),
    ("query.time", [
        "what time is it", "what's the time", "tell me the time",
        "do you know the time", "current time please", "what time is it now",
    ], {}),
    ("query.date", [
        "what's today's date", "what day is it", "what's the date",
        "which day are we on", "tell me today's date",
    ], {}),
    ("query.battery", [
        "how much battery is left", "what's my battery level",
        "check the battery", "battery status", "how much power do I have left",
    ], {}),
    ("message.sms", [
        "text {recipient} {body}", "send a message to {recipient} saying {body}",
        "SMS {recipient}: {body}", "message {recipient} {body}",
    ], {"recipient": PEOPLE, "body": ["I'll be there in five", "running late",
                                      "call me back", "on my way", "can you talk?"]}),
    ("message.whatsapp", [
        "whatsapp {recipient} {body}",
        "send a whatsapp to {recipient} saying {body}",
        "message {recipient} on whatsapp {body}",
    ], {"recipient": PEOPLE, "body": ["on my way", "running late",
                                      "see you soon", "did you get it?"]}),
    ("call.dial", [
        "call {recipient}", "phone {recipient}", "ring {recipient}",
        "give me a call on {recipient}", "dial {recipient}",
    ], {"recipient": PEOPLE}),
    ("navigation.start", [
        "take me to {destination}", "navigate to {destination}",
        "directions to {destination}", "how do I get to {destination}",
        "route me to {destination}",
    ], {"destination": ["the airport", "work", "the station", "home",
                        "Central Hospital", "the beach", "the gym"]}),
    ("media.play", [
        "play {query}", "put on {query}", "play some {query}",
        "start playing {query}",
    ], {"query": PLAY}),
    ("media.pause", [
        "pause", "pause the music", "stop the music",
        "pause whatever is playing", "hold the audio",
    ], {}),
    ("app.open", [
        "open {appName}", "launch {appName}", "start {appName}",
        "can you open {appName} for me",
    ], {"appName": APPS}),
    ("device.flashlight", [
        "turn on the flashlight", "flashlight on", "switch on the torch",
        "turn the flashlight off", "torch off",
    ], {}),
    ("device.brightness", [
        "turn up the brightness", "brightness up", "make the screen brighter",
        "turn down the brightness", "dim the screen", "brightness down",
    ], {}),
    ("device.volume", [
        "turn up the volume", "louder please", "volume up",
        "turn down the volume", "quieter please", "mute the volume",
    ], {}),
    ("network.wifi", [
        "turn on wifi", "enable wifi", "switch wifi on",
        "turn off wifi", "disable wifi", "switch wifi off",
    ], {}),
    ("network.bluetooth", [
        "turn on bluetooth", "enable bluetooth",
        "turn off bluetooth", "disable bluetooth",
    ], {}),
    ("network.airplane", [
        "turn on airplane mode", "enable airplane mode",
        "turn off airplane mode", "disable airplane mode",
    ], {}),
    ("setting.dnd", [
        "turn on do not disturb", "enable do not disturb", "silence my phone",
        "turn off do not disturb", "do not disturb off",
    ], {}),
    ("notification.read", [
        "read my notifications", "any notifications",
        "what are my notifications", "read notifications from {app}",
    ], {"app": APPS}),
    ("screen.summarize", [
        "what am I looking at", "summarise the screen",
        "describe this screen", "what's on my screen",
    ], {}),
]

DEFAULT_FOR_TYPE = {"TIME": "9am", "DURATION": "10 minutes", "STRING": "something",
                    "NUMBER": "50", "BOOLEAN": "true", "STRING_ARRAY": "monday"}


def build_args(tool: dict, used: dict[str, str]) -> dict:
    """Map the slots a template filled onto the tool's real parameter names.

    Slot names deliberately mirror parameter names. Where a template filled no
    slot for a required parameter we substitute a type-appropriate default,
    because a corpus containing empty required arguments would teach the model
    to omit them -- which is the failure we are trying to fix.
    """
    args: dict = {}
    for p in tool["params"]:
        if p["name"] in used:
            args[p["name"]] = used[p["name"]]
        elif p["required"]:
            args[p["name"]] = DEFAULT_FOR_TYPE[p["type"]]
    return args


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--catalog", default="/home/muneeb/Downloads/fg-npu-build/catalog.json")
    ap.add_argument("--model", default="/home/muneeb/Downloads/fg-npu-build/exp_cpu/model.litertlm")
    ap.add_argument("--out", default="/home/muneeb/Downloads/fg-npu-build/qat_corpus.jsonl")
    ap.add_argument("--per-tool", type=int, default=60)
    ap.add_argument("--seed", type=int, default=17)
    ap.add_argument("--min-tools", type=int, default=4)
    ap.add_argument("--max-tools", type=int, default=6)
    ap.add_argument("--system", default="You are a helpful assistant.")
    args = ap.parse_args()

    cat = json.loads(Path(args.catalog).read_text())
    tools = {t["id"]: t for t in cat["tools"]}
    unknown = [tid for tid, _, _ in TEMPLATES if tid not in tools]
    if unknown:
        raise SystemExit(f"templates reference unknown tools: {unknown}")

    rng = random.Random(args.seed)
    engine = Engine(model_path=args.model, backend=Backend.CPU(thread_count=2))
    sampler = SamplerConfig(top_k=1, top_p=1.0, temperature=1.0, seed=0)

    rows = []
    for tool_id, templates, fillers in TEMPLATES:
        target = tools[tool_id]
        for _ in range(args.per_tool):
            template = rng.choice(templates)
            used: dict[str, str] = {}

            def sub(m, _used=used):
                key = m.group(1)
                if key not in fillers:
                    raise SystemExit(f"{tool_id}: slot {key!r} has no filler")
                val = rng.choice(fillers[key])
                _used[key] = val
                return val

            utterance = re.sub(r"\{(\w+)\}", sub, template)

            n_extra = rng.randint(args.min_tools - 1, args.max_tools - 1)
            pool = [i for i in tools if i != tool_id]
            rng.shuffle(pool)
            shown = [target] + [tools[i] for i in pool[:n_extra]]
            rng.shuffle(shown)  # the target must not always be declared first

            conv = engine.create_conversation(
                system_message=args.system,
                tools=[SchemaTool(t) for t in shown],
                automatic_tool_calling=False,
                sampler_config=sampler)
            rows.append({
                "tool": tool_id,
                "prompt": conv.render_message_to_string(utterance),
                "target": render_call(tool_id, build_args(target, used)),
            })

    rng.shuffle(rows)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w") as fh:
        for r in rows:
            fh.write(json.dumps(r) + "\n")

    print(f"wrote {len(rows)} examples ({args.per_tool}/tool) to {out}")
    print(f"mean prompt chars: {sum(len(r['prompt']) for r in rows) / len(rows):.0f}")
    per = {}
    for r in rows:
        per[r["tool"]] = per.get(r["tool"], 0) + 1
    print(f"tools covered: {len(per)}")
    print("\n--- one example ---")
    print(rows[0]["prompt"])
    print("TARGET:", repr(rows[0]["target"]))


if __name__ == "__main__":
    main()