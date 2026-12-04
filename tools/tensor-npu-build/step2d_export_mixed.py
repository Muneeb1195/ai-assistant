#!/usr/bin/env python3
"""Export a FunctionGemma bundle with a CUSTOM (possibly mixed-precision) recipe.

Why this exists
---------------
The Tensor AOT recipe prescribes ``dynamic_wi4c_hr_afp32`` (int4 per-channel +
Hadamard) for every fully-connected layer.  Measured on this model that
destroys it: tool names come out as ``showmaps}`` / ``create_10 minute
timer}``, arguments are dropped, and one prompt binds the wrong tool entirely
(see ``quality_gate.py`` output, 1/6 exact matches).  int8
(``dynamic_wi8c_hr_afp32``) is essentially lossless at 4/6 exact.

Hypothesis: a 270M-param model has an unusually large share of its parameters
outside the decoder -- ``exp_cpu/embedder.tflite`` alone holds a 262144 x 640
table (167.8M params) against 213M in ``model.tflite`` -- but the *decoder* is
also lopsided.  Its MLP projections are 2048x640 each and account for roughly
three quarters of every decoder layer, while the attention projections are
small.  Quantizing all of it at 4 bits may simply be past what this family
tolerates.

So: try a **mixed** recipe.  ``ai_edge_quantizer.recipe._dynamic_wix_afp32``
takes a ``regex`` that filters by layer name, and ``RecipeManager`` accepts
*multiple* ``add_dynamic_config`` calls, so different layer groups can get
different bit widths.  Anything matching no regex stays float.

Usage
-----
    python step2d_export_mixed.py <spec.json> [<out_dir>]

``spec.json`` is a list of configs, each ``{"regex": str, "num_bits": int,
"algorithm": str}`` where ``algorithm`` is one of ``plain`` or ``hadamard``.
Example::

    [
      {"regex": "q_proj|k_proj|v_proj|o_proj", "num_bits": 8, "algorithm": "hadamard"},
      {"regex": "gate_proj|up_proj|down_proj",      "num_bits": 4, "algorithm": "hadamard"}
    ]

Why a JSON path rather than a recipe object: ``export_lib.quantize_model``
accepts ``quantization_recipe`` as either a recipe *name* or a path ending in
``.json`` (line 555), and a ``ModelQuantizationRecipe`` is just a list of
config dicts.  ``export()`` itself calls ``.split(',')`` on the value, so a
recipe object cannot be passed -- only a string.
"""

from __future__ import annotations

import json
import pathlib
import sys

SRC = pathlib.Path('/home/muneeb/Downloads/fg-toolchain/fgweights')
ROOT = pathlib.Path('/home/muneeb/Downloads/fg-npu-build')

ALGORITHMS = {
    'plain': 'MIN_MAX_UNIFORM_QUANT',
    'hadamard': 'DECOMPOSED_HADAMARD_ROTATION',
}


def build_recipe(spec: list[dict]) -> list[dict]:
    """Turn a small JSON spec into a full quantization recipe.

    Goes through the same ``RecipeManager`` the built-in recipes use, so the
    resulting schema is identical to ``dynamic_wi4c_hr_afp32`` et al. rather
    than something hand-rolled that might drift.
    """
    from ai_edge_quantizer import recipe_manager
    from ai_edge_quantizer.algorithm_manager import AlgorithmName
    from ai_edge_quantizer.qtyping import TFLOperationName

    manager = recipe_manager.RecipeManager()
    for cfg in spec:
        algo = cfg.get('algorithm', 'hadamard')
        if algo not in ALGORITHMS:
            raise SystemExit(f'unknown algorithm {algo!r}; pick from {list(ALGORITHMS)}')
        manager.add_dynamic_config(
            regex=cfg['regex'],
            operation_name=TFLOperationName.ALL_SUPPORTED,
            num_bits=int(cfg['num_bits']),
            algorithm_key=getattr(AlgorithmName, ALGORITHMS[algo]),
        )
    return manager.get_quantization_recipe()


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    spec_path = pathlib.Path(sys.argv[1])
    out = pathlib.Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / f'q_{spec_path.stem}'

    if (out / 'model.litertlm').exists():
        print(f'[skip] {out / "model.litertlm"} already exists')
        return

    spec = json.loads(spec_path.read_text())
    recipe = build_recipe(spec)

    recipe_json = ROOT / f'{spec_path.stem}.recipe.json'
    recipe_json.parent.mkdir(parents=True, exist_ok=True)
    recipe_json.write_text(json.dumps(recipe, indent=2))
    print(f'[recipe] {len(recipe)} config(s) -> {recipe_json}')

    from litert_torch.generative.export_hf import export as export_hf

    out.mkdir(parents=True, exist_ok=True)

    # `export()` takes the checkpoint *path* and loads the model itself; passing
    # a pre-loaded model object makes it try to resolve it as a repo id.
    print(f'[export] split_cache=False, recipe={recipe_json} -> {out}')
    export_hf.export(
        model=str(SRC),
        output_dir=str(out),
        task='text_generation',
        prefill_lengths=[128],
        cache_length=1024,
        # The NPU AOT recipe needs split_cache=True, but that layout has no
        # `input_positions` and the CPU executor rejects it outright.  This
        # export exists purely to measure quantization quality, and that is a
        # property of the weights rather than the signature layout.
        split_cache=False,
        externalize_embedder=True,
        keep_temporary_files=True,
        quantization_recipe=str(recipe_json),
        enable_gpu_dynamic_cache=False,
        enable_gpu_dynamic_prefill=False,
        use_jinja_template=True,
        sampler_top_k=64,
        sampler_top_p=0.95,
        sampler_temperature=1.0,
    )
    print(f'[done] {out / "model.litertlm"}')


if __name__ == '__main__':
    main()