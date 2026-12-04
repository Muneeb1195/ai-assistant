#!/usr/bin/env python
"""Quantisation quality gate for the FunctionGemma Tensor_G3 build.

Why this file exists
--------------------
`prefill_128` emits **no logits** - only the 36 `kv_slice_*` tensors. `decode`
is the only signature that produces `logits [1,1,262144]`. So the earlier
hidden-state correlation numbers (int4 0.6269 vs int8 0.9335) were measured on
tensors that have already passed through 18 layers of chaotic amplification,
which plan §17.9 explicitly says is not a trustworthy gate. Every shipping
decision has to be made on *logits*.

What it does
------------
1. Builds a real FunctionGemma tool-calling prompt and **left-pads** it to 128.
2. Runs **float** as the reference: prefill, then teacher-forced decode steps.
   The float model's own argmax at each step becomes the token fed to *every*
   model, so all models see an identical token stream and we measure per-step
   agreement rather than divergence.
3. Replays that identical stream through each candidate model.
4. Reports top-1 agreement, top-10 overlap, logits cosine and KL(float||cand).

The int8 model is the control. Until float-vs-int8 is high, nothing else in the
output means anything - that is the lesson from the random-embedding
experiment, where both quantised models diverged at layer 17 and the naive
reading would have blamed quantisation for chaotic amplification.

Padding (the bug that produced a meaningless top1=0.000 gate result)
--------------------------------------------------------------------
A chat-template prompt is ~69 tokens. Right-padding it to 128 and then reading
the first decode logits from position 127 asks the model to predict what
follows a run of 59 PAD tokens. Both models answer the same meaningless
question, so their argmaxes agree ~0% of the time and the gate fails for a
reason that has nothing to do with quantisation. So: left-pad, offset RoPE
positions by the pad count, and mask the PAD slots out entirely.

Usage:
    python3 quant_eval.py --steps 24
    python3 quant_eval.py --steps 8 --only int8,weightonly
"""

import argparse
import json

import numpy as np

BASE = "/home/muneeb/Downloads/fg-npu-build"
MODELS = {
    "float": f"{BASE}/exp/model.tflite",
    "int8": f"{BASE}/exp/model_quantized.tflite",
    "int4hr": f"{BASE}/build/prefill_decode_int4hr_r2.tflite",
}
EMBEDDER = f"{BASE}/exp/embedder.tflite"
WEIGHTS = "/tmp/opencode/fgweights"

PREFILL_LEN = 128
CACHE_LEN = 1024
HIDDEN = 640
HEAD_DIM = 256
N_LAYERS = 18
WINDOW = 512
NEG = -1.0e9
PAD_ID = 0

# The 7 non-KV inputs. Every other input tensor is a KV cache buffer.
NON_KV = (
    "embeddings",
    "mask_global",
    "mask_local",
    "pos_emb_cos",
    "pos_emb_sin",
    "pos_emb_local_cos",
    "pos_emb_local_sin",
)


# ---------------------------------------------------------------- rope / masks


def rope_tables(positions, theta, layout="cs"):
    """cos/sin of shape [1, S, 1, HEAD_DIM] for the given absolute positions.

    `layout` is the last-axis composition of the 128 freq pairs:
        cs -> concat(cos, sin)        cc -> concat(cos, cos)
        ss -> concat(sin, sin)        sc -> concat(sin, cos)
    Which one LiteRT's Gemma3 export expects is not documented, so it is a
    command-line switch rather than a guess.
    """
    pos = np.asarray(positions, dtype=np.float32).reshape(-1, 1)
    half = HEAD_DIM // 2
    # arange(0, HEAD_DIM, 2) gives exactly `half` entries. The tempting
    # arange(0, half, 2) gives half/2 = 64 and silently emits a table with too
    # few positions, so assert rather than trust.
    inv_freq = 1.0 / (
        float(theta) ** (np.arange(0, HEAD_DIM, 2, dtype=np.float32) / HEAD_DIM)
    )
    assert inv_freq.shape[0] == half, (inv_freq.shape, half)
    freqs = pos * inv_freq.reshape(1, -1)                       # [S, half]
    c, s = np.cos(freqs), np.sin(freqs)
    parts = {"cs": (c, s), "cc": (c, c), "ss": (s, s), "sc": (s, c)}
    emb = np.concatenate(parts[layout], axis=-1).astype(np.float32)  # [S, HEAD_DIM]
    return emb.reshape(1, -1, 1, HEAD_DIM)


def prefill_masks(chunk_len, valid_lo, valid_hi):
    """Additive masks [1,1,chunk_len,CACHE_LEN+chunk_len], global and local.

    `valid_lo:valid_hi` are the chunk indices holding real tokens. PAD slots
    outside that range stay NEG so the model cannot attend to them, which is
    what makes left-padding equivalent to the unpadded sequence.
    """
    width = CACHE_LEN + chunk_len
    total = np.full((chunk_len, width), NEG, dtype=np.float32)
    for i in range(chunk_len):
        if valid_lo <= i < valid_hi:
            total[i, : i + 1] = 0.0            # causal, cache empty (cache_used=0)
    # PAD slots must be invisible to EVERY query, not just PAD queries -
    # otherwise real tokens attend to the 49 garbage embeddings on the left.
    if valid_lo > 0:
        total[:, :valid_lo] = NEG
    g = total.reshape(1, 1, chunk_len, width)

    loc = np.full((chunk_len, width), NEG, dtype=np.float32)
    for i in range(chunk_len):
        if valid_lo <= i < valid_hi:
            lo = max(0, i - WINDOW + 1)
            loc[i, lo : i + 1] = 0.0
    if valid_lo > 0:
        loc[:, :valid_lo] = NEG
    return g, loc.reshape(1, 1, chunk_len, width)


def decode_masks(pos, valid_upto):
    """Additive masks [1,1,1,CACHE_LEN+1] for one decode query at absolute `pos`.

    The decode signature's mask is [1,1,1,1025] - 1024 cache slots plus the one
    token being decoded - NOT the prefill's [1,1,chunk,CACHE_LEN+chunk].
    `valid_upto` is the number of real (non-PAD) cache slots; slots beyond it are
    PAD and must stay NEG.
    """
    width = CACHE_LEN + 1
    g = np.full((1, 1, 1, width), NEG, dtype=np.float32)
    g[0, 0, 0, : min(pos + 1, valid_upto)] = 0.0
    loc = np.full((1, 1, 1, width), NEG, dtype=np.float32)
    lo = max(0, pos - WINDOW + 1)
    loc[0, 0, 0, lo : min(pos + 1, valid_upto)] = 0.0
    return g, loc


# ------------------------------------------------------------------- embedder


class Embedder:
    def __init__(self, path=EMBEDDER):
        from ai_edge_litert.interpreter import Interpreter

        self.it = Interpreter(path)
        self.prefill = self.it.get_signature_runner("prefill_embedder_128")
        self.decode = self.it.get_signature_runner("decode_embedder")

    def block(self, token_ids):
        """[1,128,HIDDEN] for a full prefill chunk - batch axis is REQUIRED."""
        ids = np.asarray(token_ids, dtype=np.int32).reshape(1, PREFILL_LEN)
        out = self.prefill(token_ids=ids)
        key = "embeddings" if "embeddings" in out else list(out)[0]
        return np.asarray(out[key], dtype=np.float32).reshape(1, PREFILL_LEN, HIDDEN)

    def one(self, token_id):
        """[1,1,HIDDEN] for a single decode token."""
        ids = np.asarray([token_id], dtype=np.int32).reshape(1, 1)
        out = self.decode(token_ids=ids)
        key = "embeddings" if "embeddings" in out else list(out)[0]
        return np.asarray(out[key], dtype=np.float32).reshape(1, 1, HIDDEN)


# --------------------------------------------------------------------- prompt


def build_prompt():
    """The natural prompt plus its left-pad count.

    Left-padding keeps the last real token at position PREFILL_LEN-1, so the
    first decode step is a real prediction rather than a prediction about PADs.
    """
    from transformers import AutoTokenizer

    tok = AutoTokenizer.from_pretrained(WEIGHTS)
    messages = [{"role": "user", "content": "Set an alarm for 7am"}]
    tool = {
        "type": "function",
        "function": {
            "name": "time.alarm.set",
            "description": "Set an alarm",
            "parameters": {
                "type": "object",
                "properties": {
                    "time": {"type": "string", "description": "Time of day, e.g. 7am"}
                },
                "required": ["time"],
            },
        },
    }
    # tokenize=False returns a string we tokenise ourselves; the default
    # (tokenize=True) returns ids directly, and feeding those back into the
    # tokenizer raises "text input must be of type str".
    text = tok.apply_chat_template(
        messages, tools=[tool], add_generation_prompt=True, tokenize=False
    )
    ids = tok(text, add_special_tokens=False)["input_ids"]
    pad = PREFILL_LEN - len(ids)
    if pad < 0:
        ids = ids[: PREFILL_LEN]
        pad = 0
    return [PAD_ID] * pad + ids, pad, ids


# ---------------------------------------------------------------------- runner


class Runner:
    def __init__(self, path, embedder, layout):
        from ai_edge_litert.interpreter import Interpreter

        # ONE Interpreter for both runners. Constructing two — one per
        # signature — loads the model twice and registers two XNNPACK delegates
        # over the same weights, which made prefill die with "XNNPACK delegate
        # failed to reshape" even when every input fed in was provably correct
        # (bisect2.py passes all the same values through a single Interpreter).
        it = Interpreter(path)
        self.pre = it.get_signature_runner("prefill_128")
        self.dec = it.get_signature_runner("decode")
        self._it = it
        self.emb = embedder
        self.layout = layout
        # 36 KV buffers. k is [1,1,1024,256]; v is transposed [1,1,256,1024].
        self.kv = {}
        for name in self.pre.get_input_details():
            if name not in NON_KV:
                d = self.pre.get_input_details()[name]
                self.kv[name] = np.zeros(list(d["shape"]), np.float32)

    def _tables(self, abs_pos, theta, layout):
        """Return (cos, sin), each [1, S, 1, HEAD_DIM].

        Each input tensor is HEAD_DIM wide but built from only HEAD_DIM/2
        frequency pairs, so the half must be DUPLICATED. Cos uses `layout`
        (the probe switch); sin is always concat([s, s]).

        Getting this wrong is silent and fatal-in-a-confusing-way: slicing the
        concatenated table instead of duplicating the half yields
        (1, 64, 1, 256) for a 128-token prefill, which XNNPACK reports as
        "delegate failed to reshape" rather than as a shape complaint.
        """
        half = HEAD_DIM // 2
        inv = 1.0 / (
            float(theta)
            ** (np.arange(0, HEAD_DIM, 2, dtype=np.float32) / HEAD_DIM)
        )
        assert inv.shape[0] == half, (inv.shape, half)
        freqs = np.asarray(abs_pos, dtype=np.float32).reshape(-1, 1) * inv.reshape(1, -1)
        c, sn = np.cos(freqs), np.sin(freqs)
        parts = {"cs": (c, sn), "cc": (c, c), "ss": (sn, sn), "sc": (sn, c)}
        cos_t = np.concatenate(parts[layout], axis=-1).astype(np.float32)
        sin_t = np.concatenate([sn, sn], axis=-1).astype(np.float32)
        return (
            cos_t.reshape(1, -1, 1, HEAD_DIM),
            sin_t.reshape(1, -1, 1, HEAD_DIM),
        )

    def _absorb(self, res, at=0):
        """Write this step's kv_slice outputs into the kv_cache buffers.

        Two traps here, both silent:
        * The cache inputs are named `kv_cache_*` but the subgraph emits
          `kv_slice_*` - different names, so matching by name found nothing and
          the cache stayed zero (decode then ignored the prompt entirely).
        * k is [1,1,CACHE_LEN,HEAD_DIM] so the position axis is -2, but v is
          [1,1,HEAD_DIM,CACHE_LEN] so it is -1. Slice whichever axis is the
          cache axis instead of assuming.
        """
        for name in self.kv:
            src = res.get(name)
            if src is None:
                src = res.get(name.replace("kv_cache_", "kv_slice_"))
            if src is None:
                continue
            src = np.asarray(src, np.float32)
            dst = self.kv[name]
            axis = next(i for i, d in enumerate(dst.shape) if d == CACHE_LEN)
            sl = [slice(None)] * dst.ndim
            sl[axis] = slice(at, at + src.shape[axis])
            dst[tuple(sl)] = src

    def prefill(self, ids, pad):
        ap = pad + np.arange(PREFILL_LEN)
        cos_g, sin_g = self._tables(ap, 1.0e6, self.layout)
        cos_l, sin_l = self._tables(ap % WINDOW, 1.0e4, self.layout)
        g, l = prefill_masks(PREFILL_LEN, pad, PREFILL_LEN)
        feed = {k: v.copy() for k, v in self.kv.items()}
        feed.update(
            embeddings=self.emb.block(ids),
            mask_global=g,
            mask_local=l,
            pos_emb_cos=cos_g,
            pos_emb_sin=sin_g,
            pos_emb_local_cos=cos_l,
            pos_emb_local_sin=sin_l,
        )
        res = self.pre(**feed)
        # The cache inputs are named kv_cache_*, but the subgraph emits
        # kv_slice_* - DIFFERENT names. Matching them by name silently matched
        # nothing, so the cache stayed zero and decode ignored the prompt
        # entirely (every input variant produced byte-identical logits).
        self._absorb(res)

    def step(self, token_id, pos, valid_upto):
        """One decode step at absolute `pos`; returns logits [262144]."""
        cos_g, sin_g = self._tables(np.array([pos]), 1.0e6, self.layout)
        cos_l, sin_l = self._tables(np.array([pos % WINDOW]), 1.0e4, self.layout)
        g, l = decode_masks(pos, valid_upto)
        feed = {k: v.copy() for k, v in self.kv.items()}
        feed.update(
            embeddings=self.emb.one(token_id),
            mask_global=g,
            mask_local=l,
            pos_emb_cos=cos_g,
            pos_emb_sin=sin_g,
            pos_emb_local_cos=cos_l,
            pos_emb_local_sin=sin_l,
        )
        res = self.dec(**feed)
        logits = np.asarray(res["logits"], np.float32).reshape(-1)
        self._absorb(res, at=pos)
        return logits


# ----------------------------------------------------------------- evaluation


def softmax(z):
    z = z - z.max()
    e = np.exp(z)
    return e / e.sum()


def kl(p_logits, q_logits):
    p = softmax(p_logits)
    q = softmax(q_logits)
    return float(np.sum(p * (np.log(p + 1e-12) - np.log(q + 1e-12))))


def run_reference(path, embedder, ids, pad, steps, layout):
    r = Runner(path, embedder, layout)
    r.prefill(ids, pad)
    # prefill consumes positions 0..127; the first decode query is at 128.
    # Feed the last real token again so the prediction is the one we want.
    out = []
    toks = []
    for s in range(steps):
        pos = PREFILL_LEN + s
        tok = ids[-1] if s == 0 else toks[-1]
        lg = r.step(tok, pos, valid_upto=pos)
        tok_next = int(np.argmax(lg))
        toks.append(tok_next)
        out.append(lg)
    return toks, out


def replay(path, embedder, ids, pad, steps, layout, stream):
    r = Runner(path, embedder, layout)
    r.prefill(ids, pad)
    out = []
    for s in range(steps):
        pos = PREFILL_LEN + s
        tok = ids[-1] if s == 0 else stream[s - 1]
        lg = r.step(tok, pos, valid_upto=pos)
        out.append(np.asarray(lg, np.float32))
    return out


def compare(ref, cand):
    t1 = t10 = 0
    cos = []
    kls = []
    for a, b in zip(ref, cand):
        t1 += int(np.argmax(a) == np.argmax(b))
        ta = set(np.argsort(-a)[:10].tolist())
        tb = set(np.argsort(-b)[:10].tolist())
        t10 += len(ta & tb)
        cos.append(float(a @ b / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-9)))
        kls.append(kl(a, b))
    n = len(ref)
    return {
        "top1": t1 / n,
        "top10": t10 / (10 * n),
        "cos": float(np.mean(cos)),
        "kl": float(np.mean(kls)),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--steps", type=int, default=24)
    ap.add_argument("--only", default="int8,int4hr")
    ap.add_argument("--layout", default="cc", choices=["cs", "cc", "ss", "sc"])
    ap.add_argument("--json", default=None)
    args = ap.parse_args()

    ids, pad, real = build_prompt()
    print(f"prompt: {len(real)} real tokens, left-padded by {pad} to {PREFILL_LEN}")
    print(f"layout: {args.layout}, steps: {args.steps}\n")

    emb = Embedder()
    print("[1/2] float reference pass (teacher-forcing the token stream) …")
    stream, ref = run_reference(MODELS["float"], emb, ids, pad, args.steps, args.layout)
    print(f"  reference argmax tokens: {stream[:10]}")

    results = {}
    print("\n[2/2] replaying the identical stream through each candidate\n")
    print("  ⚠ judge 'int8' first - if the control is not high, the harness is wrong.\n")
    for key in [k.strip() for k in args.only.split(",") if k.strip()]:
        if key not in MODELS:
            print(f"  {key}: unknown model")
            continue
        cand = replay(MODELS[key], emb, ids, pad, args.steps, args.layout, stream)
        m = compare(ref, cand)
        results[key] = m
        print(
            f"  {key:<8} top1={m['top1']:.3f}  top10={m['top10']:.3f}  "
            f"cos={m['cos']:.4f}  KL={m['kl']:.4f}"
        )

    if args.json:
        with open(args.json, "w") as fh:
            json.dump({"layout": args.layout, "stream": stream, "results": results}, fh, indent=2)
        print(f"\nwrote {args.json}")


if __name__ == "__main__":
    main()