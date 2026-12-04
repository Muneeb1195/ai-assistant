"""fc_rank2_surgery.py — post-export tflite graph rewrite: wrap every rank-3
FULLY_CONNECTED so its activation is rank-2, satisfying darwinn G4
(MASTER_NPU_SPEC: FC rank-2 only; rank-3 [1,T,K] => OP_FAILED line 4780).

Per rank-3 FC  (in:[1,T,K] -> out:[1,T,N]):
    in[1,T,K] --RESHAPE--> in2[T*?,K] --FC--> out2[T*?,N] --RESHAPE--> out[1,T,N]
Reshape is numerically a no-op so quant params copy unchanged (reshape input/
output share scale+zp). Done with the flatbuffers object API (ModelT).

Local-only: needs ai_edge_litert schema + flatbuffers (no torch, no box).
Usage: python fc_rank2_surgery.py IN.tflite OUT.tflite
"""
import sys, copy
import numpy as np
from ai_edge_litert import schema_py_generated as schema
import flatbuffers

FC = schema.BuiltinOperator.FULLY_CONNECTED
RESHAPE = schema.BuiltinOperator.RESHAPE
INT32 = schema.TensorType.INT32


def opcode_index_for(model, builtin):
    """Return index of an OperatorCode for `builtin`, adding one if missing."""
    for i, oc in enumerate(model.operatorCodes):
        bc = oc.builtinCode if oc.builtinCode else oc.deprecatedBuiltinCode
        if bc == builtin:
            return i
    oc = schema.OperatorCodeT()
    oc.builtinCode = builtin
    oc.deprecatedBuiltinCode = min(builtin, 127)
    oc.version = 1
    model.operatorCodes.append(oc)
    return len(model.operatorCodes) - 1


def add_buffer(model, data_bytes=None):
    b = schema.BufferT()
    if data_bytes is not None:
        b.data = list(data_bytes)
    model.buffers.append(b)
    return len(model.buffers) - 1


def clone_quant(q):
    if q is None:
        return None
    nq = schema.QuantizationParametersT()
    nq.scale = list(q.scale) if q.scale is not None else None
    nq.zeroPoint = list(q.zeroPoint) if q.zeroPoint is not None else None
    nq.quantizedDimension = q.quantizedDimension
    nq.min = list(q.min) if q.min is not None else None
    nq.max = list(q.max) if q.max is not None else None
    return nq


def new_tensor(sg, name, shape, ttype, quant):
    t = schema.TensorT()
    t.name = name.encode() if isinstance(name, str) else name
    t.shape = list(shape)
    t.type = ttype
    t.buffer = 0  # intermediate (no data)
    t.quantization = quant
    sg.tensors.append(t)
    return len(sg.tensors) - 1


def surgery(in_path, out_path):
    buf = open(in_path, "rb").read()
    root = schema.Model.GetRootAs(buf, 0)        # for external-buffer offsets
    model = schema.ModelT.InitFromPackedBuf(buf, 0)
    # Pull EXTERNAL buffers (offset>1, data appended after the flatbuffer) inline
    # so Pack preserves the ~1GB of weights. Model is <2GB so inline re-pack is legal.
    pulled = 0
    for i in range(root.BuffersLength()):
        fb = root.Buffers(i)
        off, size = fb.Offset(), fb.Size()
        if off and off > 1 and size:
            model.buffers[i].data = np.frombuffer(buf[off:off + size], dtype=np.uint8)
            model.buffers[i].offset = 0
            model.buffers[i].size = 0
            pulled += 1
    print(f"  pulled {pulled} external buffers inline")
    reshape_oc = opcode_index_for(model, RESHAPE)

    total_wrapped = 0
    total_shared = 0
    for sgi, sg in enumerate(model.subgraphs):
        new_ops = []
        wrapped = 0
        shared = 0
        in_reshape_cache = {}  # (orig_in0, flat, K) -> in2 tensor idx (share qkv/gate-up input reshapes)
        for op in sg.operators:
            oc = model.operatorCodes[op.opcodeIndex]
            bc = oc.builtinCode if oc.builtinCode else oc.deprecatedBuiltinCode
            if bc != FC:
                new_ops.append(op)
                continue
            in_t = sg.tensors[op.inputs[0]]
            shp = list(in_t.shape) if in_t.shape is not None else []
            if len(shp) <= 2:
                new_ops.append(op)
                continue
            K = int(shp[-1])
            flat = int(np.prod(shp[:-1]))  # T (and any leading dims) collapsed
            out_idx = int(op.outputs[0])
            out_t = sg.tensors[out_idx]
            out_shape = list(out_t.shape)
            N = out_shape[-1]

            # --- pre-reshape: in[..,K] -> in2[flat, K]  (SHARED across FCs with same input) ---
            orig_in0 = int(op.inputs[0])
            cache_key = (orig_in0, flat, K)
            if cache_key in in_reshape_cache:
                in2 = in_reshape_cache[cache_key]   # reuse — e.g. q/k/v share one reshape
                shared += 1
            else:
                in2 = new_tensor(sg, f"fc_r2_in_{sgi}_{wrapped}", [flat, K],
                                 in_t.type, clone_quant(in_t.quantization))
                shp_buf = add_buffer(model, np.array([flat, K], dtype=np.int32).tobytes())
                shp_t = new_tensor(sg, f"fc_r2_in_shape_{sgi}_{wrapped}", [2], INT32, None)
                sg.tensors[shp_t].buffer = shp_buf
                r1 = schema.OperatorT(); r1.opcodeIndex = reshape_oc
                r1.inputs = [orig_in0, shp_t]; r1.outputs = [in2]
                ro = schema.ReshapeOptionsT(); ro.newShape = [flat, K]
                r1.builtinOptionsType = schema.BuiltinOptions.ReshapeOptions
                r1.builtinOptions = ro
                new_ops.append(r1)
                in_reshape_cache[cache_key] = in2

            # --- FC now rank-2: in2[flat,K] -> fcout[flat,N] ---
            fcout = new_tensor(sg, f"fc_r2_out_{sgi}_{wrapped}", [flat, N],
                               out_t.type, clone_quant(out_t.quantization))
            inl = list(int(x) for x in op.inputs); inl[0] = in2; op.inputs = inl
            outl = list(int(x) for x in op.outputs); outl[0] = fcout; op.outputs = outl
            new_ops.append(op)

            # --- post-reshape: fcout[flat,N] -> out[orig shape] ---
            oshp_buf = add_buffer(model, np.array(out_shape, dtype=np.int32).tobytes())
            oshp_t = new_tensor(sg, f"fc_r2_out_shape_{sgi}_{wrapped}", [len(out_shape)], INT32, None)
            sg.tensors[oshp_t].buffer = oshp_buf
            r2 = schema.OperatorT(); r2.opcodeIndex = reshape_oc
            r2.inputs = [fcout, oshp_t]; r2.outputs = [out_idx]
            ro2 = schema.ReshapeOptionsT(); ro2.newShape = list(out_shape)
            r2.builtinOptionsType = schema.BuiltinOptions.ReshapeOptions
            r2.builtinOptions = ro2
            new_ops.append(r2)
            wrapped += 1
        sg.operators = new_ops
        total_wrapped += wrapped
        total_shared += shared
        if wrapped:
            print(f"  subgraph {sgi}: wrapped {wrapped} rank-3 FC ({shared} input-reshapes shared)")

    b = flatbuffers.Builder(0)
    b.Finish(model.Pack(b), b"TFL3")
    open(out_path, "wb").write(b.Output())
    print(f"wrapped {total_wrapped} FC total -> {out_path}")


if __name__ == "__main__":
    surgery(sys.argv[1], sys.argv[2])
