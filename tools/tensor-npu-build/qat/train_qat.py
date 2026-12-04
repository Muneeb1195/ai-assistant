#!/usr/bin/env python3
"""Quantisation-aware fine-tuning of FunctionGemma-270M for int4.

## Why fake quantisation rather than torchao

The obvious route -- load a torchao `Int4Tensor` checkpoint and keep training it
-- is a dead end. torchao 0.18.0 registers no dequantize op for `Int4Tensor`
(`dequantize()`, `_to_dense()`, `to(float32)` all raise `NotImplementedError`),
and the one public QAT FunctionGemma checkpoint is packed with
`TensorCoreTiledLayout(inner_k_tiles=8)`, a tiled layout that the plain
tinygemm dequantizer scrambles. Decoding it either nibble-order gives word salad.

So: keep the weights in float32 and *simulate* the quantisation in the forward
pass. That is exactly the scheme `dynamic_wi4c_hr_afp32` implements at export
time -- per-output-channel (symmetric) int4 -- so what we train against is what
the exporter will produce. The weights never leave float, which means export and
dequantisation become non-issues.

## What gets quantised

Every `nn.Linear` inside the decoder layers -- q/k/v/o projections and the MLP
gate/up/down -- and nothing else. `embed_tokens` is deliberately left alone: it
is externalised into `embedder.tflite` at export time and is a single
`arith.constant` rather than a matmul, so it is not part of the FC set the
recipe's `.*` regex targets. Gemma3 ties the LM head to the embedding table,
so there is no separate head to handle.

## The memory trick that makes this fit

A 262144-wide vocabulary makes the loss the memory bottleneck, not the model:
materialising logits for a full 512-token sequence is 512 * 262144 * 4 B =
537 MB, and cross-entropy keeps several such tensors alive. But every prompt
token has label `-100` -- we only learn the ~30-token target span. So we run the
decoder, select the hidden states at supervised positions, and apply `lm_head`
to *those only*: ~30 * 262144 * 4 B = 31 MB. Same gradient, ~17x less memory.

## Loss is masked to the target span only

Training on the prompt tokens as well would teach the model to reproduce its own
input verbatim, which is not the capability under test. The thing we are trying
to preserve is "given this tool schema and this utterance, emit exactly this
call" -- so only the call is supervised.

## Usage

    python train_qat.py --steps 400 --lr 1e-5 --out /path/to/qat_out
    python train_qat.py --smoke          # 3 steps, prints loss + tok/s only
"""
from __future__ import annotations

import argparse
import json
import math
import os
import random
import shutil
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HOME", "/home/muneeb/Downloads/hf")
os.environ.setdefault("TMPDIR", "/tmp/opencode/tmp")

import torch
import torch.nn as nn
import torch.nn.functional as F

WEIGHTS = "/home/muneeb/Downloads/fg-toolchain/fgweights"
CORPUS = "/home/muneeb/Downloads/fg-npu-build/qat_corpus.jsonl"

QMIN, QMAX = -8, 7  # symmetric int4 as TensorFlow/ai_edge_quantizer spell it


_HADAMARD_CACHE: dict[int, torch.Tensor] = {}


def hadamard(n: int) -> torch.Tensor:
    """Normalised Hadamard matrix of order n (n a power of two), so H @ H.T = I.

    Built by the same recursion the exporter uses: H_1 = [[1]],
    H_2n = [[H_n, H_n], [H_n, -H_n]].
    """
    cached = _HADAMARD_CACHE.get(n)
    if cached is not None:
        return cached
    h = torch.ones(1, 1, dtype=torch.float32)
    while h.shape[0] < n:
        h = torch.cat(
            [torch.cat([h, h], dim=1), torch.cat([h, -h], dim=1)], dim=0
        )
    h = h / (n**0.5)
    _HADAMARD_CACHE[n] = h
    return h


class FakeQuantLinear(nn.Module):
    """Wraps a Linear so the forward pass sees the *deployed* int4 weights.

    ## Why this rotates

    `dynamic_wi4c_hr_afp32` is `dynamic_wi4c_afp32(algorithm_key=
    DECOMPOSED_HADAMARD_ROTATION)`, and the exporter implements that as a
    block-diagonal Hadamard rotation of the weight's **last** axis before
    quantising, with the matching rotation of the input applied online. Its
    own docstring states the identity:

        Y = X @ W.T = (X @ H) @ (W @ H).T

    Because `H` is orthogonal that is an *equality*, not an approximation, so
    simulating it is exact: rotate the input and the weight, quantise only the
    rotated weight, and the result is precisely what the compiled model
    computes. An earlier version of this file quantised the weight **without**
    rotating it, which is `dynamic_wi4c_afp32` (plain) -- a measurably
    destructive scheme. Training against the wrong one wasted a 42-minute run
    and taught us nothing about the recipe we actually want.

    ## Quantisation

    Per output channel (dim 0 of the [out, in] weight), symmetric:

        s     = max|W @ H| / 7
        w_hat = clamp(round((W @ H) / s), -8, 7) * s

    The straight-through estimator `v + (v_hat - v).detach()` means the forward
    value is quantised while the gradient reaching the original `w` is
    identity. The scale is recomputed each forward rather than held as a
    parameter, so it stays in step with what the exporter will derive.
    """

    def __init__(self, inner: nn.Linear):
        super().__init__()
        self.inner = inner

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w = self.inner.weight
        k = w.shape[-1]
        # Largest power-of-two divisor of the input dim, which is what
        # `np.gcd(shape[axis], 2**30)` gives the exporter. A 1-wide Hadamard is
        # the identity, so that case degenerates to plain per-channel int4.
        # Our shapes: 128 for every 640-wide projection (640 = 128 * 5), 1024
        # for o_proj, 2048 for down_proj.
        hs = k & -k
        if hs > 1:
            h = hadamard(hs).to(w.dtype)
            # Rotate the input online and the weight offline, both block-wise
            # along the last axis, then reshape each back to its own shape so
            # the only thing quantised is the rotated weight.
            xr = (x.reshape(-1, k // hs, hs) @ h).reshape(x.shape)
            wr = (w.reshape(-1, k // hs, hs) @ h).reshape(w.shape)
        else:
            xr, wr = x, w
        # Per-output-channel scale, with a floor so an all-zero channel cannot
        # divide by zero.
        scale = wr.detach().abs().amax(dim=1, keepdim=True).clamp(min=1e-8) / 7.0
        wr_hat = torch.clamp(torch.round(wr / scale), QMIN, QMAX) * scale
        wr_ste = wr + (wr_hat - wr).detach()
        return F.linear(xr, wr_ste, self.inner.bias)


def attach_fake_quant(model: nn.Module) -> list[FakeQuantLinear]:
    """Replace every decoder-layer Linear with its fake-quantised twin."""
    wrapped: list[FakeQuantLinear] = []
    for layer in model.model.layers:
        for parent, names in (
            (layer.self_attn, ("q_proj", "k_proj", "v_proj", "o_proj")),
            (layer.mlp, ("gate_proj", "up_proj", "down_proj")),
        ):
            for name in names:
                setattr(parent, name, FakeQuantLinear(getattr(parent, name)))
                wrapped.append(getattr(parent, name))
    return wrapped


class Corpus:
    """Tokenised (prompt, target) pairs with the prompt masked out of the loss."""

    def __init__(self, tok, path: str, max_len: int):
        self.rows: list[tuple[list[int], int]] = []
        skipped = 0
        with open(path) as fh:
            for line in fh:
                row = json.loads(line)
                prompt_ids = tok(row["prompt"], add_special_tokens=False)["input_ids"]
                target_ids = tok(row["target"], add_special_tokens=False)["input_ids"]
                if not target_ids:
                    skipped += 1
                    continue
                ids = prompt_ids + target_ids
                if len(ids) > max_len:
                    skipped += 1
                    continue
                # Loss starts one token before the target: predicting the first
                # target token is conditioned on the last prompt token.
                self.rows.append((ids, len(prompt_ids) - 1))
        print(f"corpus: {len(self.rows)} usable, {skipped} skipped, max_len={max_len}")

    def __len__(self) -> int:
        return len(self.rows)

    def batch(self, batch_size: int, rng: random.Random, pad_id: int):
        picks = rng.sample(self.rows, batch_size)
        width = max(len(ids) for ids, _ in picks)
        input_ids = torch.full((batch_size, width), pad_id, dtype=torch.long)
        labels = torch.full((batch_size, width), -100, dtype=torch.long)
        attention = torch.zeros((batch_size, width), dtype=torch.long)
        for row, (ids, first_supervised) in enumerate(picks):
            n = len(ids)
            input_ids[row, :n] = torch.tensor(ids)
            attention[row, :n] = 1
            labels[row, first_supervised:n] = torch.tensor(ids[first_supervised:n])
        return input_ids, labels, attention


def masked_lm_loss(model, input_ids, labels, attention) -> torch.Tensor:
    """Cross-entropy over supervised positions only.

    `lm_head` is applied to the selected hidden states rather than to the whole
    sequence -- see the module docstring for why that is the difference between
    a 537 MB and a 31 MB logits tensor.
    """
    hidden = model.model(input_ids=input_ids, attention_mask=attention).last_hidden_state
    # next-token prediction: position i predicts token i+1
    hidden = hidden[:, :-1, :]
    targets = labels[:, 1:]
    keep = targets != -100
    if not keep.any():
        return hidden.sum() * 0.0
    sel_hidden = hidden[keep]          # [n_supervised, hidden]
    sel_targets = targets[keep]       # [n_supervised]
    logits = model.lm_head(sel_hidden)  # [n_supervised, vocab]
    return F.cross_entropy(logits.float(), sel_targets)


def save(model, tok, out: Path, base: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(out, safe_serialization=True)
    tok.save_pretrained(out)
    # export_hf reads config.json and the tokenizer files from this directory;
    # chat_template.jinja must come along or the tool-calling frame is lost.
    for name in ("chat_template.jinja", "generation_config.json"):
        src = base / name
        if src.exists():
            shutil.copy2(src, out / name)
    print(f"saved -> {out}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--steps", type=int, default=400)
    ap.add_argument("--lr", type=float, default=1e-5)
    ap.add_argument("--batch", type=int, default=1)
    ap.add_argument("--accum", type=int, default=8)
    ap.add_argument("--max-len", type=int, default=640)
    ap.add_argument("--out", default="/home/muneeb/Downloads/fg-toolchain/fgweights_qat")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--smoke", action="store_true", help="3 steps, no save")
    args = ap.parse_args()

    from transformers import AutoModelForCausalLM, AutoTokenizer

    torch.manual_seed(args.seed)
    torch.set_num_threads(min(12, os.cpu_count() or 4))

    base = Path(WEIGHTS)
    tok = AutoTokenizer.from_pretrained(base)
    print(f"loading {base}")
    model = AutoModelForCausalLM.from_pretrained(base, dtype=torch.float32)
    model.train()

    wrapped = attach_fake_quant(model)
    n_params = sum(w.inner.weight.numel() for w in wrapped)
    print(f"fake-quantised {len(wrapped)} Linear layers, {n_params:,} weights")

    corpus = Corpus(tok, CORPUS, args.max_len)
    if len(corpus) == 0:
        sys.exit("corpus is empty")

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.0)
    total = 3 if args.smoke else args.steps
    rng = random.Random(args.seed)

    # Linear warmup then cosine, over the *optimiser* step count (steps*accum is
    # micro-batches; a schedule computed over micro-batches would decay far too
    # fast given accum=8).
    opt_steps = max(1, total // args.accum)

    def lr_at(step: int) -> float:
        warm = max(1, opt_steps // 10)
        if step < warm:
            return args.lr * (step + 1) / warm
        prog = (step - warm) / max(1, opt_steps - warm)
        return args.lr * 0.5 * (1 + math.cos(math.pi * min(1.0, prog)))

    print(f"training: {total} micro-steps, batch {args.batch} x accum {args.accum}, lr {args.lr}")
    started = time.time()
    running: list[float] = []
    opt_step = 0

    for micro in range(total):
        input_ids, labels, attention = corpus.batch(args.batch, rng, tok.pad_token_id or 0)
        loss = masked_lm_loss(model, input_ids, labels, attention) / args.accum
        loss.backward()
        running.append(loss.item() * args.accum)

        if (micro + 1) % args.accum == 0 or micro == total - 1:
            for group in opt.param_groups:
                group["lr"] = lr_at(opt_step)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            opt.zero_grad(set_to_none=True)
            opt_step += 1

        if (micro + 1) % 10 == 0 or micro == total - 1:
            mean = sum(running) / len(running)
            running.clear()
            elapsed = time.time() - started
            rate = (micro + 1) / elapsed
            eta = (total - micro - 1) / rate if rate else 0
            print(
                f"step {micro + 1}/{total}  loss {mean:.4f}  "
                f"{rate:.2f} micro/s  elapsed {elapsed / 60:.1f}m  eta {eta / 60:.1f}m",
                flush=True,
            )

    if args.smoke:
        print("smoke run complete; not saving")
        return

    out = Path(args.out)
    # Unwrap before saving: a checkpoint full of FakeQuantLinear modules is not
    # loadable by AutoModelForCausalLM, which is what the exporter expects.
    for layer in model.model.layers:
        for parent, names in (
            (layer.self_attn, ("q_proj", "k_proj", "v_proj", "o_proj")),
            (layer.mlp, ("gate_proj", "up_proj", "down_proj")),
        ):
            for name in names:
                setattr(parent, name, getattr(parent, name).inner)
    save(model, tok, out, base)


if __name__ == "__main__":
    main()