#!/usr/bin/env python3
"""Steps 3+4: quantize float -> int4 per-channel + Hadamard, then rank-2 FC surgery.

Recipe-faithful. TRAP G1 guarded by the float check we just ran.
"""
import os, sys, time

from ai_edge_litert import schema_py_generated as S

FLOAT = "/tmp/opencode/exp/model.tflite"
OUT = "/tmp/opencode/build"
Q = os.path.join(OUT, "prefill_decode_int4hr.tflite")
R2 = os.path.join(OUT, "prefill_decode_int4hr_r2.tflite")

os.makedirs(OUT, exist_ok=True)

# ---- guard: must be float (G1) ----
m = S.Model.GetRootAsModel(open(FLOAT, "rb").read(), 0)
bad = 0
for sgi in range(m.SubgraphsLength()):
    sg = m.Subgraphs(sgi)
    for k in range(sg.OperatorsLength()):
        op = sg.Operators(k)
        if m.OperatorCodes(op.OpcodeIndex()).BuiltinCode() == 9:
            if sg.Tensors(op.Inputs(1)).Type() != 0:
                bad += 1
if bad:
    sys.exit(f"REFUSED: input already quantized ({bad} non-float FCs) - TRAP G1")
print("[q] float check OK", flush=True)

# ---- quantize ONCE: int4 per-channel + Hadamard ----
from ai_edge_quantizer import quantizer, recipe as R

t0 = time.time()
print("[q] quantizing with dynamic_wi4c_hr_afp32 ...", flush=True)
qz = quantizer.Quantizer(FLOAT)
qz.load_quantization_recipe(R.dynamic_wi4c_hr_afp32())
qz.quantize().export_model(Q, overwrite=True)
print(f"[q] quant OK in {time.time()-t0:.1f}s -> {Q} ({os.path.getsize(Q)} B)", flush=True)

# ---- rank-2 FC surgery (G3/G4 requirement) ----
sys.path.insert(0, "/tmp/opencode/recipe")
import fc_rank2_surgery

t0 = time.time()
print("[q] rank-2 FC surgery ...", flush=True)
fc_rank2_surgery.surgery(Q, R2)
print(f"[q] surgery OK in {time.time()-t0:.1f}s -> {R2} ({os.path.getsize(R2)} B)", flush=True)
print(f"[q] done. ready for aot_compile(Tensor_G3)", flush=True)