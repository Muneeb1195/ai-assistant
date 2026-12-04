#!/usr/bin/env python
"""Dump signature names, shapes, dtypes and quantisation params for each model.

Why this exists: `prefill_128` emits no logits, so every quality number must
come through `decode`, whose KV-cache inputs are int8 with *per-channel*
scales. Feeding float `kv_slice` values straight into those buffers is wrong
and silently produces garbage, so we need the exact params before writing any
harness.

Read-only; safe to re-run.
"""

import sys
from ai_edge_litert.interpreter import Interpreter

BASE = "/home/muneeb/Downloads/fg-npu-build"

MODELS = {
    "float": f"{BASE}/exp/model.tflite",
    "int8": f"{BASE}/exp/model_quantized.tflite",
    "int4hr": f"{BASE}/build/prefill_decode_int4hr_r2.tflite",
}
EMBEDDER = f"{BASE}/exp/embedder.tflite"


def show(path, label):
    it = Interpreter(path)
    sigs = it.get_signature_list()
    print(f"\n{'=' * 78}\n{label}  {path}\n{'=' * 78}")
    for sig in sigs:
        runner = it.get_signature_runner(sig)
        ins = runner.get_input_details()
        outs = runner.get_output_details()
        kv_in = [d for d in ins if "kv_cache" in d["name"]]
        other_in = [d for d in ins if "kv_cache" not in d["name"]]
        kv_out = [d for d in outs if "kv_slice" in d["name"]]
        other_out = [d for d in outs if "kv_slice" not in d["name"]]

        print(f"\n-- signature {sig}: {len(ins)} in / {len(outs)} out")
        print(f"   inputs ({len(other_in)} non-kv, {len(kv_in)} kv):")
        for d in other_in:
            q = ""
            if "quantization_parameters" in d and d["quantization_parameters"]:
                qp = d["quantization_parameters"]
                shape = list(qp["scales"].shape) if hasattr(qp["scales"], "shape") else "?"
                q = f"  [quant scale{tuple(shape)} zp0={qp['zero_points'][0]}]"
            print(f"     {d['name']:<22} {str(d['shape']):<22} {d['dtype'].__name__}{q}")
        if kv_in:
            d = kv_in[0]
            qp = d.get("quantization_parameters") or {}
            sc = qp.get("scales")
            print(
                f"     {d['name']:<22} {str(d['shape']):<22} {d['dtype'].__name__}"
                f"   [quant: scales{getattr(sc, 'shape', None)} zp{getattr(qp.get('zero_points'), 'shape', None)}]"
            )
        print(f"   outputs ({len(other_out)} non-kv, {len(kv_out)} kv_slice):")
        for d in other_out:
            print(f"     {d['name']:<22} {str(d['shape']):<22} {d['dtype'].__name__}")
        if kv_out:
            d = kv_out[0]
            print(f"     {d['name']:<22} {str(d['shape']):<22} {d['dtype'].__name__}")
    return it


def main():
    for label, path in MODELS.items():
        try:
            show(path, label)
        except Exception as e:
            print(f"\n!! {label}: {type(e).__name__}: {e}")
    try:
        show(EMBEDDER, "embedder")
    except Exception as e:
        print(f"\n!! embedder: {type(e).__name__}: {e}")
    return 0


if __name__ == "__main__":
    sys.exit(main())