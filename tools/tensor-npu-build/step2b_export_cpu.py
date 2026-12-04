#!/usr/bin/env python3
"""Step 2b: export FunctionGemma 270M to a CPU-COMPATIBLE float bundle.

Why this exists
---------------
`step2_export.py` uses `split_cache=True`, which the NPU AOT recipe requires.
But a split_cache bundle has signatures with NO `input_positions`, so the
LiteRT-LM CPU/GPU executor rejects it:

    RET_CHECK failure (litert_compiled_model_executor_utils.cc:384)
    !model_signatures.input_positions.empty()  Input positions not found.

That is the same error the Android app produced for the CPU/GPU backends with
the G3 bundle. The two layouts are mutually exclusive, which means:

  * the split_cache float export is the input to AOT compile (NPU path), and
  * a split_cache=False export is the input to the LiteRT-LM Python runtime,
    which is the ONLY trustworthy reference for grading quantization quality.

Quantization error is a property of the weights, not of the signature layout, so
measuring candidates on the CPU-compatible layout is a valid proxy for what the
NPU bundle will do on device.

Everything else is kept identical to step2 so the two exports differ in exactly
one axis.
"""
import os, sys, time

os.environ.setdefault("HF_HOME", "/tmp/opencode/hf")
os.environ.setdefault("TMPDIR", "/tmp/opencode/tmp")
os.makedirs("/tmp/opencode/tmp", exist_ok=True)

from litert_torch.generative.export_hf import export as E

# Overridable so the same export can be pointed at a fine-tuned checkpoint
# (e.g. the QAT output in qat/train_qat.py) without forking the recipe.
#   python step2b_export_cpu.py [SRC_CHECKPOINT_DIR] [OUT_DIR]
OUT = sys.argv[2] if len(sys.argv) > 2 else "/home/muneeb/Downloads/fg-npu-build/exp_cpu"
SRC = sys.argv[1] if len(sys.argv) > 1 else "/home/muneeb/Downloads/fg-toolchain/fgweights"

if os.path.exists(os.path.join(OUT, "model.tflite")):
    print(f"[step2b] {OUT}/model.tflite already exists; skipping.", flush=True)
    sys.exit(0)

t0 = time.time()
print(f"[step2b] exporting {SRC} -> {OUT}", flush=True)
res = E.export(
    model=SRC,
    output_dir=OUT,
    task="text_generation",
    prefill_lengths=[128],
    cache_length=1024,
    split_cache=False,               # <-- the ONLY change vs step2
    externalize_embedder=True,
    enable_gpu_dynamic_cache=False,
    enable_gpu_dynamic_prefill=False,
    keep_temporary_files=True,
    quantization_recipe=None,        # float reference; quantize once, later
    use_jinja_template=True,
    trust_remote_code=True,
    sampler_top_k=64,
    sampler_top_p=0.95,
    sampler_temperature=1.0,
)
print(f"[step2b] done in {time.time()-t0:.1f}s", flush=True)
print(f"[step2b] result: {res}", flush=True)