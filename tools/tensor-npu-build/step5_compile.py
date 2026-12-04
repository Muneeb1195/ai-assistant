#!/usr/bin/env python3
"""Step 5: AOT compile the rank-2 int4-Hadamard model for Tensor_G3.

Recipe-faithful (G2): LMS ONLY, BARE. No google_tensor_sharding_intensity.
The compiler plugin comes from the public ai-edge-litert 2.2.0 wheel; the recipe's
author-local BuildID 87ea807a blob is NOT required.
"""
import os, sys, time

MODEL = os.environ.get(
    "MODEL", "/home/muneeb/Downloads/fg-npu-build/build/prefill_decode_int4hr_r2.tflite"
)
OUT = os.environ.get("OUT", "/home/muneeb/Downloads/fg-npu-build/build")
SOC = os.environ.get("SOC", "Tensor_G3")

import importlib.metadata as md
v = md.version("ai-edge-litert")
print(f"[c] ai-edge-litert {v}", flush=True)
if v != "2.2.0":
    print(f"[c] WARNING: not the pinned 2.2.0", flush=True)

from ai_edge_litert.aot import aot_compile as aot_lib
from ai_edge_litert.aot.vendors import import_vendor

target = import_vendor.import_vendor("GOOGLE").create(
    {"backend_id": "GOOGLE", "soc_model": SOC}
).target
print(f"[c] target = {target}", flush=True)

flags = {"google_tensor_enable_large_model_support": True}  # LMS only, bare (G2)
print(f"[c] flags = {flags}", flush=True)

t0 = time.time()
res = aot_lib.aot_compile(MODEL, output_dir=OUT, target=[target], keep_going=True, **flags)
print(f"[c] aot_compile returned after {time.time()-t0:.1f}s", flush=True)
print(f"[c] failed_backends = {getattr(res,'failed_backends',None)}", flush=True)
print(f"[c] models = {getattr(res,'models',None)}", flush=True)

if not res.models:
    sys.exit(f"[c] COMPILE FAILED for {SOC}")

out = os.path.join(OUT, f"prefill_decode_{SOC}.tflite")
res.models[0].save(out, export_only=True)
print(f"[c] COMPILED {SOC} -> {out} ({os.path.getsize(out)} B)", flush=True)
print(f"[c] OTHER ARTIFACTS:", flush=True)
for f in sorted(os.listdir(OUT)):
    print(f"    {os.path.getsize(os.path.join(OUT,f)):>12}  {f}", flush=True)