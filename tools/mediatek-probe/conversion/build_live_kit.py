"""Pair a previously converted LiteRT HuBERT frontend with the original ORT encoder."""
import argparse
from contextlib import ExitStack
from hashlib import file_digest
import json
from pathlib import Path
import shutil
from time import perf_counter_ns

from ai_edge_litert.compiled_model import CompiledModel, HardwareAccelerator
import numpy as np
import onnx
import onnxruntime as ort

from convert_hubert import speech_inputs


def sha256(path):
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def split_tail(source, tail):
    model = onnx.load(source)
    node = next(n for n in model.graph.node if n.name == "/Transpose")
    cast = next(n for n in model.graph.node if node.input[0] in n.output)
    if node.op_type != "Transpose" or cast.op_type != "Cast" or not cast.input[0].startswith("/feature_extractor/conv_layers.6/"):
        raise ValueError("Unrecognized HuBERT split")
    boundary = node.output[0]
    shape = onnx.helper.make_tensor_value_info(boundary, onnx.TensorProto.FLOAT, [1, 50, 512])
    for value in model.graph.value_info:
        if value.name == boundary:
            value.CopyFrom(shape)
            break
    else:
        model.graph.value_info.append(shape)
    outputs = [o.name for o in model.graph.output if o.name in ("feat", "feat9")]
    if "feat" not in outputs:
        raise ValueError("HuBERT v2 output missing")
    graph = onnx.utils.Extractor(model).extract_model([boundary], outputs)
    if [i.name for i in graph.graph.input] != [boundary]:
        raise ValueError("Encoder depends on additional graph inputs")
    onnx.checker.check_model(graph)
    onnx.save(graph, tail)
    return boundary, outputs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("frontend", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--speech", type=Path, default=Path(__file__).resolve().parents[3] /
                        "core/src/main/resources/micmask/bench-speech.wav")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    front = args.out / "hubert_frontend.tflite"
    tail = args.out / "hubert_encoder.onnx"
    boundary, outputs = split_tail(args.source, tail)
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    providers = ["CPUExecutionProvider"]
    ref = ort.InferenceSession(str(args.source), opts, providers=providers)
    enc = ort.InferenceSession(str(tail), opts, providers=providers)
    windows = list(speech_inputs(args.speech))
    windows += [np.zeros((1, 16_320), dtype=np.float32),
                np.random.default_rng(7048).normal(0, .03, (1, 16_320)).astype(np.float32)]
    comparisons = []
    with CompiledModel.from_file(str(args.frontend), HardwareAccelerator.CPU) as lite, ExitStack() as stack:
        inputs = lite.create_input_buffers(0)
        buffers = lite.create_output_buffers(0)
        for buffer in inputs + buffers:
            stack.callback(buffer.destroy)
        if len(inputs) != 1 or len(buffers) != 1 or tuple(buffers[0].get_tensor_details()["shape"]) != (1, 512, 50):
            raise ValueError("Invalid LiteRT model signature")
        for i, x in enumerate(windows):
            started = perf_counter_ns()
            expected = ref.run(outputs, {"source": x})
            ort_us = (perf_counter_ns() - started) // 1000
            started = perf_counter_ns()
            inputs[0].write(x.ravel())
            lite.run_by_index(0, inputs, buffers)
            tensor = buffers[0].read(25_600, np.float32).reshape(1, 512, 50)
            if tensor.shape != (1, 512, 50) or not np.isfinite(tensor).all():
                raise ValueError(f"Unexpected frontend output shape: {tensor.shape}")
            actual = enc.run(outputs, {boundary: np.ascontiguousarray(tensor.transpose(0, 2, 1))})
            hybrid_us = (perf_counter_ns() - started) // 1000
            errors = {}
            for name, a, e in zip(outputs, actual, expected, strict=True):
                denominator = np.linalg.norm(a, axis=-1) * np.linalg.norm(e, axis=-1)
                similarity = (np.sum(a * e, axis=-1) / np.maximum(denominator, 1e-15))
                if not np.isfinite(similarity).all():
                    raise ValueError(f"Non-finite HuBERT similarity for {name}")
                errors[name] = {"maxAbs": float(np.max(np.abs(a - e))),
                                "meanFrameCosine": float(similarity.mean()), "minFrameCosine": float(similarity.min())}
            comparisons.append({"window": i, "features": errors, "fullOrtUs": ort_us, "hybridCpuUs": hybrid_us})
    qualified = [name for name in outputs if min(row["features"][name]["meanFrameCosine"] for row in comparisons) >= .97]
    if not qualified:
        print(json.dumps({"windows": comparisons}, indent=2), flush=True)
        raise ValueError("No HuBERT output met the existing cosine gate")

    shutil.copyfile(args.frontend, front)
    manifest = {"sourceSha256": sha256(args.source), "frontendSha256": sha256(front),
                "encoderSha256": sha256(tail), "boundary": boundary, "validatedOutputs": qualified,
                "input": [1, 16_320], "frontendOutput": [1, 512, 50], "encoderInput": [1, 50, 512]}
    (args.out / "hubert_hybrid.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf8")
    print(json.dumps({"windows": comparisons, "manifest": manifest}, indent=2))


if __name__ == "__main__":
    main()
