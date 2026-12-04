#!/usr/bin/env python3
"""Step 2c: export FunctionGemma 270M to a CPU-COMPATIBLE bundle at a given
quantization recipe.

Why this exists
---------------
We need a *trustworthy* reference to grade quantization quality against. The
`split_cache=True` export that the NPU AOT recipe requires has no
`input_positions`, so the LiteRT-LM CPU executor rejects it. `step2b_export_cpu.py`
produces the `split_cache=False` float bundle that the runtime *can* run -- and
that runtime has been verified to emit a correct tool call:

    <start_function_call>call:create_alarm(time:<escape>7am<escape>}<end_function_call>

So the quality gate is: quantize the CPU-layout model at recipe R, bundle it, run
both float and R through `litert_lm`, and compare the *generated tool-call text*.
Generated-text agreement is a far stronger and more meaningful gate than
hidden-state correlation, which §17.9 already established is untrustworthy.

Quantization error is a property of the weights, not of the signature layout, so
grading on the CPU layout is a valid proxy for the NPU bundle.

Note we pass the recipe to `export()` rather than quantizing afterwards. The
export quantizes the float *torch* model directly, so there is exactly one
quantization pass. Quantizing export's own default int8 `model_quantized.tflite`
would be a double-quant -- trap G1 in the upstream recipe, which produces a model
that compiles fine and emits word salad on device.

Usage:
    step2c_export_cpu_quant.py <recipe_name> [<out_dir>]

Example:
    step2c_export_cpu_quant.py dynamic_wi4c_hr_afp32
"""
import os
import sys
import time

os.environ.setdefault("HF_HOME", "/home/muneeb/Downloads/hf")
os.environ.setdefault("TMPDIR", "/tmp/opencode/tmp")
os.makedirs("/tmp/opencode/tmp", exist_ok=True)

from litert_torch.generative.export_hf import export as E
from ai_edge_quantizer import recipe as R

SRC = os.environ.get("SRC", "/home/muneeb/Downloads/fg-toolchain/fgweights")
ROOT = "/home/muneeb/Downloads/fg-npu-build"


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    name = sys.argv[1]
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(ROOT, "q_" + name)

    factory = getattr(R, name, None)
    if factory is None:
        print(f"unknown recipe {name!r}", file=sys.stderr)
        return 2
    # Validate that the recipe is constructible before spending minutes on the
    # export. `export()` wants the recipe *name* -- it calls .split(',') on it,
    # so passing the recipe object raises AttributeError deep inside the export.
    try:
        factory()
    except Exception as e:  # noqa: BLE001
        print(f"recipe {name!r} failed to construct: {e}", file=sys.stderr)
        return 2

    if os.path.exists(os.path.join(out, "model.litertlm")):
        print(f"[step2c] {out}/model.litertlm exists; skipping.", flush=True)
        return 0

    t0 = time.time()
    print(f"[step2c] exporting {SRC} -> {out} with recipe {name}", flush=True)
    E.export(
        model=SRC,
        output_dir=out,
        task="text_generation",
        prefill_lengths=[128],
        cache_length=1024,
        split_cache=False,
        externalize_embedder=True,
        enable_gpu_dynamic_cache=False,
        enable_gpu_dynamic_prefill=False,
        keep_temporary_files=True,
        quantization_recipe=name,
        use_jinja_template=True,
        trust_remote_code=True,
        sampler_top_k=64,
        sampler_top_p=0.95,
        sampler_temperature=1.0,
    )
    size = os.path.getsize(os.path.join(out, "model.litertlm"))
    print(f"[step2c] done in {time.time()-t0:.1f}s -> {size} B", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())