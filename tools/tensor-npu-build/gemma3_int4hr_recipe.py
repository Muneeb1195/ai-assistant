#!/usr/bin/env python3
"""FROZEN RECIPE — Gemma3-1B-IT int4_hr_4096 → Google Tensor NPU (.litertlm). Executable, not prose.

Verified 2026-09-26: G4 build is word-for-word identical to the published
litert-community/Gemma3-1B-IT-Tensor-G4-NPU on the golden prompt (see GOLDEN below).

    source  google/gemma-3-1b-it-qat-int4-unquantized (HF, QAT weights)
    export  litert_torch export_hf: split_cache, cache 4096, prefill [128], externalize_embedder
    quant   ai_edge_quantizer dynamic_wi4c_hr_afp32 (int4 per-channel + Hadamard) — applied ONCE,
            to the TRUE float prefill_decode (float/model.tflite)
    surgery rank-2 FC (recipe/fc_rank2_surgery.py from the published repo) — G3/G4; optional G5/G6
    compile aot_compile(target=[soc], google_tensor_enable_large_model_support=True)  ← LMS ONLY, bare
    tools   ai_edge_litert == 2.2.0  +  beta compiler blob BuildID 87ea807a...

GUARDRAILS (each one is a trap that cost hours on 2026-09-26):
  G1  input must be FLOAT. export_hf also writes a DEFAULT int8 copy (model_quantized.tflite /
      unpacked Section3); int4_hr on top of that = double quant = compiles fine, SALAD on device.
  G2  no sharding flag unless --sharding is given explicitly. A doc said "sharding=maximum"; the
      winning compile was LMS-only. The recipe beats generic lever lists.
  G3  toolchain pinned: refuses if ai_edge_litert != 2.2.0 or the compiler BuildID != 87ea807a.

usage (envstable_v3, LD_LIBRARY_PATH=/root/sdk_220/google_tensor_ml_sdk):
  gemma3_int4hr_recipe.py --float float/model.tflite --soc Tensor_G4 --rank2 --out OUTDIR [--sharding maximum]
"""
import argparse, importlib.metadata, os, subprocess, sys

PIN_LITERT = "2.2.0"
PIN_BUILD_ID = "87ea807a"
COMPILER_SO = "/root/sdk_220/google_tensor_ml_sdk/liblitert_plugin_compiler.so"
GOLDEN = {
    "prompt": 'IT WAS ALWAYS "LMS" BARE!',
    "expect_prefix": "Okay, I understand you're feeling frustrated and struggling with something.",
    "expect_tokens": 289,  # context counter in the app after the reply (published + verified rebuild)
}


def die(msg):
    sys.exit(f"REFUSED: {msg}")


def check_toolchain():
    v = importlib.metadata.version("ai-edge-litert")
    if v != PIN_LITERT:
        die(f"ai_edge_litert {v} != pinned {PIN_LITERT} (G3)")
    out = subprocess.run(["readelf", "-n", COMPILER_SO], capture_output=True, text=True).stdout
    if PIN_BUILD_ID not in out:
        die(f"compiler blob BuildID is not {PIN_BUILD_ID}… (G3)")
    print(f"toolchain OK: ai_edge_litert {v}, blob {PIN_BUILD_ID}")


def check_float(path):
    from ai_edge_litert import schema_py_generated as S
    m = S.Model.GetRootAsModel(open(path, "rb").read(), 0)
    for s in range(m.SignatureDefsLength()):
        sg = m.Subgraphs(m.SignatureDefs(s).SubgraphIndex())
        for k in range(sg.OperatorsLength()):
            op = sg.Operators(k)
            if m.OperatorCodes(op.OpcodeIndex()).BuiltinCode() == 9:  # FULLY_CONNECTED
                w = sg.Tensors(op.Inputs(1))
                if w.Type() != 0:  # 0 = FLOAT32
                    die(f"{path} is already quantized (FC weight type {w.Type()}): double-quant trap (G1). "
                        "Use export_hf's float/model.tflite, not model_quantized / unpacked Section3.")
    print(f"input OK: {path} is float")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--float", required=True)
    ap.add_argument("--soc", required=True, help="Tensor_G3 | Tensor_G4 | Tensor_G5 | Tensor_G6")
    ap.add_argument("--rank2", action="store_true", help="apply rank-2 FC surgery (G3/G4)")
    ap.add_argument("--sharding", default=None, help="ONLY if you mean it (G2). Recipe = unset.")
    ap.add_argument("--surgery_py", default="/root/g3_verified/recipe/fc_rank2_surgery.py")
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    check_toolchain()
    check_float(a.float)

    from ai_edge_quantizer import quantizer, recipe as R
    q_path = os.path.join(a.out, "prefill_decode_int4hr.tflite")
    q = quantizer.Quantizer(a.float)
    q.load_quantization_recipe(R.dynamic_wi4c_hr_afp32())
    q.quantize().export_model(q_path, overwrite=True)
    print(f"quant OK: {q_path} {os.path.getsize(q_path)}")

    model = q_path
    if a.rank2:
        sys.path.insert(0, os.path.dirname(a.surgery_py))
        import fc_rank2_surgery
        model = os.path.join(a.out, "prefill_decode_int4hr_r2.tflite")
        fc_rank2_surgery.surgery(q_path, model)
        print(f"rank-2 OK: {model}")

    from ai_edge_litert.aot import aot_compile as aot_lib
    from ai_edge_litert.aot.vendors import import_vendor
    target = import_vendor.import_vendor("GOOGLE").create({"backend_id": "GOOGLE", "soc_model": a.soc}).target
    flags = {"google_tensor_enable_large_model_support": True}
    if a.sharding:
        print(f"WARNING: sharding_intensity={a.sharding} is NOT part of the verified recipe (G2)")
        flags["google_tensor_sharding_intensity"] = a.sharding
    res = aot_lib.aot_compile(model, output_dir=a.out, target=[target], keep_going=True, **flags)
    if not res.models:
        die(f"compile failed: {res.failed_backends}")
    out = os.path.join(a.out, f"prefill_decode_{a.soc}.tflite")
    res.models[0].save(out, export_only=True)
    print(f"COMPILED {a.soc}: {out} {os.path.getsize(out)} (G4 verified size: 560,536,512)")
    print(f"NEXT: bundle with litert-lm-builder, then run the golden test: {GOLDEN}")


if __name__ == "__main__":
    main()
