#!/usr/bin/env python3
"""Quality gate: run the CPU-layout float bundle and every quantized candidate
through the real LiteRT-LM runtime and compare the generated tool calls.

Why generated text
------------------
§17.9 recorded an `int8 0.9335 / int4-HR 0.6269` hidden-state correlation table.
That metric is retracted. It (a) measured post-18-layer hidden states, which are
subject to chaotic amplification, and (b) was graded against a *broken* reference:
the harness hand-assembled its prompts and KV cache, and the "float reference"
emitted punctuation soup rather than a tool call.

The LiteRT-LM Python runtime is the reference implementation of this whole
pipeline -- it owns the MiniJinja chat template, the `<escape>` sentinels, the
tokenizer special tokens, and the prefill/decode loop. The float export has been
verified to emit a correct tool call through it:

    <start_function_call>call:create_alarm(time:<escape>7am<escape>}<end_function_call>

So agreement on *generated text* between float and a quantized candidate is the
first metric in this project that is both meaningful and trustworthy. If a
candidate reproduces the float model's tool call verbatim on every prompt, its
weights are good enough to ship; if it emits soup, it is not.

Quantization error is a property of the weights, not of the signature layout, so
grading on this CPU-compatible layout is a valid proxy for the NPU bundle.

Usage:
    quality_gate.py [bundle.litertlm ...]

With no arguments it grades every `q_*` bundle found under the build root against
the float reference.
"""
import os
import re
import sys
from dataclasses import dataclass, field

from litert_lm import Backend, Engine, SamplerConfig, tool_from_function

# Greedy, deterministic sampling. Without this the runtime falls back to the
# model's own generation_config (top_k 64, top_p 0.95, do_sample true), so every
# run draws a different sample and "exact text match" measures the RNG, not the
# quantization. top_k=1 makes top_p/temperature inert; temperature must stay
# above 0 or the runtime divides by zero.
GREEDY = SamplerConfig(top_k=1, top_p=1.0, temperature=1.0, seed=0)

ROOT = "/home/muneeb/Downloads/fg-npu-build"
FLOAT = os.path.join(ROOT, "exp_cpu", "model.litertlm")

# The tool set mirrors what the Android app actually exposes
# (data/tools), so the gate grades the behaviour the cascade depends on.
TOOLS_SRC = '''
def time_alarm_set(time: str) -> str:
    """Set an alarm for the given time of day.

    Args:
        time: time of day, e.g. 7am
    """
    return f"alarm set for {time}"

def time_timer_set(duration: str) -> str:
    """Start a countdown timer.

    Args:
        duration: how long the timer should run, e.g. 10 minutes
    """
    return f"timer set for {duration}"

def query_time() -> str:
    """Get the current time on the device."""
    return "10:07"

def query_battery() -> str:
    """Get the current battery level of the device."""
    return "82%"

def media_play(query: str) -> str:
    """Play media matching the query.

    Args:
        query: what to play, e.g. jazz or Blue Monday
    """
    return f"playing {query}"

def app_open(app_name: str) -> str:
    """Open an application on the device.

    Args:
        app_name: name of the app to open, e.g. Maps
    """
    return f"opening {app_name}"
'''

# name -> user prompt
PROMPTS = [
    ("time_alarm_set", "Set an alarm for 7am"),
    ("query_time", "what time is it"),
    ("query_battery", "what's the battery level"),
    ("media_play", "play some jazz"),
    ("app_open", "open Maps"),
    ("time_timer_set", "start a 10 minute timer"),
]


def build_tools():
    ns = {}
    exec(compile(TOOLS_SRC, "<tools>", "exec"), ns)
    fns = [v for k, v in ns.items() if callable(v) and not k.startswith("_")]
    return fns


# The model emits the argument block with either brace or paren and mismatched
# closers ("{time:07:00}" and "(time:7am}" both occur), so the delimiter is
# matched loosely: capture the name, then everything up to <end_function_call>.
CALL_RE = re.compile(r"call:(?P<name>[\w.]+)[{(](?P<args>.*?)<end_function_call>", re.S)


@dataclass
class Result:
    path: str
    texts: dict = field(default_factory=dict)
    error: str = ""


def run_bundle(path: str, fns) -> Result:
    from litert_lm import tool_from_function

    r = Result(path=path)
    try:
        engine = Engine(model_path=path, backend=Backend.CPU(thread_count=4))
        tools = [tool_from_function(fn) for fn in fns]
        for name, prompt in PROMPTS:
            # A fresh conversation per prompt: a shared one accumulates history
            # and the later prompts stop measuring the model, not the prompt.
            conv = engine.create_conversation(
                system_message="You are a helpful assistant.",
                tools=tools,
                automatic_tool_calling=False,
                sampler_config=GREEDY,
            )
            try:
                reply = conv.send_message(prompt, max_output_tokens=64)
                r.texts[name] = reply.contents[0].text
            except Exception as e:  # noqa: BLE001 - a failing candidate is data
                r.texts[name] = f"<<ERROR {type(e).__name__}: {e}>>"
        engine.close()
    except Exception as e:  # noqa: BLE001
        r.error = f"{type(e).__name__}: {e}"
    return r


def norm(s: str) -> str:
    """Normalise a tool call for comparison.

    Strips the escape sentinels and collapses whitespace so that formatting
    differences do not read as quality differences, but the tool name and the
    argument payload -- the things that matter -- must match exactly.
    """
    return re.sub(r"\s+", " ", s.replace("<escape>", "").strip())


def main() -> int:
    args = sys.argv[1:]
    if args:
        bundles = args
    else:
        bundles = [FLOAT]
        if os.path.isdir(ROOT):
            for d in sorted(os.listdir(ROOT)):
                if d.startswith("q_"):
                    b = os.path.join(ROOT, d, "model.litertlm")
                    if os.path.exists(b):
                        bundles.append(b)

    missing = [b for b in bundles if not os.path.exists(b)]
    if missing:
        print("MISSING:", *missing, sep="\n  ", file=sys.stderr)
    bundles = [b for b in bundles if os.path.exists(b)]
    if not bundles:
        print("no bundles to grade", file=sys.stderr)
        return 1

    fns = build_tools()
    results = [run_bundle(b, fns) for b in bundles]

    ref = results[0]
    print("=" * 78)
    print(f"REFERENCE: {bundles[0]}")
    if ref.error:
        print(f"  !! reference failed to run: {ref.error}")
        return 1
    for name, _ in PROMPTS:
        print(f"  {name:<16} {norm(ref.texts.get(name, '<none>'))}")

    for r in results[1:]:
        print("=" * 78)
        label = os.path.basename(os.path.dirname(r.path))
        size = os.path.getsize(r.path)
        if r.error:
            print(f"{label}  ({size} B)  !! FAILED TO RUN: {r.error}")
            continue
        exact = sum(1 for n, _ in PROMPTS if norm(r.texts.get(n, "")) == norm(ref.texts.get(n, "")))
        nvalid = sum(1 for n, _ in PROMPTS if not r.texts.get(n, "").startswith("<<ERROR"))
        names = 0
        for n, _ in PROMPTS:
            a = CALL_RE.search(ref.texts.get(n, ""))
            b = CALL_RE.search(r.texts.get(n, ""))
            if a and b and a.group("name") == b.group("name"):
                names += 1
        print(f"{label}  ({size} B, {size / FLOAT_SIZE:.2f}x reference)")
        print(f"  exact text match : {exact}/{len(PROMPTS)}")
        print(f"  tool name match  : {names}/{len(PROMPTS)}")
        print(f"  ran without error: {nvalid}/{len(PROMPTS)}")
        for name, _ in PROMPTS:
            got = norm(r.texts.get(name, "<none>"))
            want = norm(ref.texts.get(name, ""))
            flag = "ok  " if got == want else "DIFF"
            print(f"  {flag} {name:<16} {got}")
    return 0


FLOAT_SIZE = os.path.getsize(FLOAT) if os.path.exists(FLOAT) else 1


if __name__ == "__main__":
    sys.exit(main())