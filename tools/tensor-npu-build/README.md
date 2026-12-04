# FunctionGemma → Tensor G3 NPU build

Goal: build an int4-Hadamard, Tensor-G3-AOT-compiled FunctionGemma 270M so Tier 1
can run on the NPU.

**Current status: steps 2–4 succeed; step 5 (AOT codegen) is blocked on a
proprietary compiler that is not publicly distributed.**

## Source weights (no token needed)

`litert-community/FunctionGemma_270M_Mobile_Actions` — **ungated**, unlike
`google/functiongemma-270m-it` and `google/gemma-3-270m-it` (both `gated: manual`).
The repo holds `model.safetensors` (1,072,419,256 B, float32), the tokenizer, and
the Gemma3 tool-calling `chat_template.jinja`.

```python
from huggingface_hub import snapshot_download
snapshot_download("litert-community/FunctionGemma_270M_Mobile_Actions",
                  local_dir="fgweights")
```

Config: `Gemma3ForCausalLM` / `model_type gemma3_text`, 18 layers, hidden 640,
intermediate 2048, 4 heads / 1 KV head, head_dim 256, vocab 262144,
sliding_window 512, `_sliding_window_pattern 6` (full attention at layers 5/11/17),
`eos_token_id [1,1,50,106]`, top_k 64, top_p 0.95.

## Toolchain (venv)

Python 3.14.7 host. Versions that install and interoperate together:

- `torch==2.13.0+cu130` — **not** 2.14.1: `litert-torch` pins `torch<2.14.0`.
- `ai-edge-litert==2.2.0` — pinned by the recipe (G3).
- `litert-torch==0.9.4`, `ai-edge-quantizer==0.9.0`, `litert-lm-builder==0.18.0`.

Verify `ai-edge-litert` is still 2.2.0 after installing the others; a transitive
bump silently breaks the pin.

## Steps

| # | Script | Result |
|---|--------|--------|
| 1 | fetch weights | ✅ |
| 2 | `step2_export.py` — float export | ✅ 68.7 s |
| 3 | `step34_quant.py` — `dynamic_wi4c_hr_afp32` | ✅ 14.9 s, 1.00 GiB → 156.62 MiB |
| 4 | `step34_quant.py` — rank-2 FC surgery | ✅ 248 FCs wrapped |
| 5 | `step5_compile.py` — `aot_compile(Tensor_G3)` | ⛔ blocked |

### Step 2 export

Real entry point is **`litert_torch.generative.export_hf.export.export`** —
`litert_torch.generative.export_hf` is a package whose `__init__.py` exports
nothing, so `from litert_torch.generative import export_hf` gives a module, not
a function.

```python
export(
    model="fgweights", output_dir="exp",
    prefill_lengths=[128], cache_length=1024,
    split_cache=True, externalize_embedder=True,
    keep_temporary_files=True, quantization_recipe=None,
    use_jinja_template=True,
    sampler_top_k=64, sampler_top_p=0.95, sampler_temperature=1.0,
)
```

Output `exp/model.tflite` (1,074,955,952 B) is **float** — the only correct
quantization input. `model_quantized.tflite` (276,861,376 B) is export_hf's
default int8 copy; quantizing *that* is the double-quant trap and produces word
salad on device.

### Steps 3–4 quantize + surgery

Quantize once with `dynamic_wi4c_hr_afp32` (int4 **per-channel** + Hadamard
rotation). Then run `recipe/fc_rank2_surgery.py`'s `surgery(in, out)`, which
wraps every rank-3 `FULLY_CONNECTED` as `RESHAPE → rank-2 FC → RESHAPE` (same
math, NPU-legal shape). Only `numpy`, `flatbuffers`, and
`ai_edge_litert.schema_py_generated` are needed, so it runs standalone.

```
exp/model.tflite (float)
  → build/prefill_decode_int4hr.tflite        (164,227,216 B)
  → build/prefill_decode_int4hr_r2.tflite     (164,305,784 B)  ← step 5 input
```

Sanity check before compiling: 248 FULLY_CONNECTED ops and **0 non-float
weights** in the float export. Non-float means you quantized the int8 copy.

### Step 5 — the blocker

```
ERROR: [adapter_aot.cc:78] Failed to load Tensor TPU compiler library:
       liblitert_plugin_compiler.so: cannot open shared object file
```

Partitioning succeeds first — 2 partitions (1284 + 1269 ops), i.e. the expected
`prefill_128` and `decode` subgraphs — so **the graph is correct and only the
backend codegen is missing**.

`ai_edge_litert/vendors/google_tensor/compiler/libLiteRtCompilerPlugin_google_tensor.so`
(1,984,048 B) is the *wrapper*; it `dlopen`s `liblitert_plugin_compiler.so` (the
real DarWiNN codegen) by soname. That file ships in
`ai-edge-litert-sdk-google-tensor` (PyPI, versions 2.1.5–2.3.0), whose sdist is a
13,396-byte stub, and whose own `TERMS_OF_USE.md` states:

> THIS GOOGLE TENSOR SOFTWARE DEVELOPMENT KIT DOES NOT INCLUDE THE COMPILER AND
> ASSOCIATED COMPONENTS (WHICH ARE GOVERNED BY A SEPARATE LICENSE AGREEMENT).

Access is by application at
`https://services.google.com/fb/forms/tensor_ml_sdk_experimental_access`.
Terms: `https://ai.google.dev/edge/litert/next/tensor_ml_terms` — §5.18 forbids
publishing Google Tensor performance data.

**Two caveats before applying:** the official supported SoCs are **Tensor_G5 and
Tensor_G6 only** (G3 is not listed, though the plugin's `strings` still advertise
`Tensor_G3`…`Tensor_G7` and community G3 bundles prove G3 compiles), and the
SDK-beta blog lists only **Pixel 10 / 10 Pro / 10 Pro XL / 10 Pro Fold** as
supported devices.

### Alternative: on-device compilation

LiteRT supports on-device compilation ("fully internalized within the LiteRT
runtime API's"), and the SDK-beta deployment story is to ship the compiler to
the device via Play Feature Delivery / AI Packs. If the Pixel 8 carries a Tensor
compiler, `build/prefill_decode_int4hr_r2.tflite` could be compiled on the
phone and sidestep the host blocker. **Untested** — needs the device back to
probe `/system/lib64` and `/vendor/lib64`.

## Don't ship the int4 result as-is

Measured against the int8 export on a real 83-token tool-calling prompt:

| model | mean corr vs float | min | max |
|---|---|---|---|
| int8 | **0.9335** | 0.6450 | 0.9996 |
| int4-HR + rank-2 | **0.6269** | 0.1009 | 0.9862 |

Both are finite and agree at layer 0 (0.986), so the pipeline is sound — int4
precision is the cost, worst at the 262k-vocab head. Plan §17.9 has details,
including why grading on random embeddings is meaningless.

## Artifacts

`/home/muneeb/Downloads/fg-npu-build/` (2.9 GB): `exp/`, `build/`, `logs/`, and
the upstream `recipe/` files (`AOT_RECIPE.md`, `RANK2_FC_SURGERY.md`,
`gemma3_int4hr_recipe.py`, `fc_rank2_surgery.py`).