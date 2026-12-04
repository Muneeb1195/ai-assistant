#!/usr/bin/env python3
"""Step 2: export FunctionGemma 270M (mobile-actions FT) to FLOAT tflite.

Recipe-faithful settings from litert-community/Gemma3-1B-IT-Tensor-NPU:
  split_cache=True, prefill_lengths=[128], externalize_embedder=True,
  keep_temporary_files=True, quantization_recipe=None (we quantize LATER, once).

Deliberately NOT passing aot_* here: we want the raw float tflite first so we can
run the recipe's quant -> rank2 -> aot_compile stages ourselves (TRAP G1).
cache_length=1024 to match our existing mobile-actions ekv1024 bundle / Tier 1 KV budget.
"""
import os, sys, time

os.environ.setdefault("HF_HOME", "/tmp/opencode/hf")
os.environ.setdefault("TMPDIR", "/tmp/opencode/tmp")
os.makedirs("/tmp/opencode/tmp", exist_ok=True)

from litert_torch.generative.export_hf import export as E

OUT = "/tmp/opencode/exp"
SRC = "/tmp/opencode/fgweights"

t0 = time.time()
print(f"[step2] exporting {SRC} -> {OUT}", flush=True)
res = E.export(
    model=SRC,
    output_dir=OUT,
    task="text_generation",
    prefill_lengths=[128],
    cache_length=1024,
    split_cache=True,
    externalize_embedder=True,
    enable_gpu_dynamic_cache=False,
    enable_gpu_dynamic_prefill=False,
    keep_temporary_files=True,
    quantization_recipe=None,      # quantize ONCE later with dynamic_wi4c_hr_afp32 (G1)
    use_jinja_template=True,
    trust_remote_code=True,
    # NPU/EK V1 packing metadata that the app + LiteRT-LM read at load time
    sampler_top_k=64,
    sampler_top_p=0.95,
    sampler_temperature=1.0,
)
print(f"[step2] done in {time.time()-t0:.1f}s", flush=True)
print(f"[step2] result: {res}", flush=True)