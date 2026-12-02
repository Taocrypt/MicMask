"""Create and check a fixed-input HuBERT probe from locally supplied MicMask weights."""
import argparse
from collections import Counter
from importlib.metadata import version
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import wave

from ai_edge_litert.interpreter import Interpreter
from ai_edge_litert import schema_py_generated as schema
import numpy as np
import onnx
import onnxruntime as ort
from onnxsim import simplify


def extract(source, stage, scope):
    model = onnx.load(source)
    waveform = next(v for v in model.graph.input if v.name == "source")
    waveform.type.tensor_type.shape.dim[1].dim_value = 16_320
    if scope == "frontend":
        # The transpose immediately following the last feature-extractor convolution gives [N,T,C].
        node = next(n for n in model.graph.node if n.name == "/Transpose")
        cast = next(n for n in model.graph.node if node.input[0] in n.output)
        if node.op_type != "Transpose" or cast.op_type != "Cast" or not cast.input[0].startswith("/feature_extractor/conv_layers.6/"):
            raise ValueError("Unrecognized HuBERT frontend boundary")
        output = node.output[0]
        shape = [1, 50, 512]
        model.graph.value_info.append(onnx.helper.make_tensor_value_info(output, onnx.TensorProto.FLOAT, shape))
    else:
        output = "feat"
        shape = [1, 50, 768]
        next(v for v in model.graph.output if v.name == output).type.tensor_type.shape.dim[1].dim_value = shape[1]
    extracted = onnx.utils.Extractor(model).extract_model(["source"], [output])
    onnx.checker.check_model(extracted)
    onnx.save(extracted, stage)
    return shape, dict(sorted(Counter(n.op_type for n in extracted.graph.node).items()))


def split_positional_convolution(model):
    """Diagnostic export for the full graph's otherwise unsupported grouped 1D convolution."""
    graph = model.graph
    conv = next(n for n in graph.node if n.name == "/encoder/pos_conv/pos_conv.0/Conv")
    attrs = {a.name: onnx.helper.get_attribute_value(a) for a in conv.attribute}
    groups = attrs.pop("group")
    if conv.op_type != "Conv" or groups <= 1 or len(conv.input) != 3:
        raise ValueError("Unrecognized positional convolution")
    tensors = {i.name: i for i in graph.initializer}
    weights, biases = [np.split(onnx.numpy_helper.to_array(tensors[name]), groups) for name in conv.input[1:]]
    inputs = [f"pos_group_input_{i}" for i in range(groups)]
    outputs = [f"pos_group_output_{i}" for i in range(groups)]
    nodes = [onnx.helper.make_node("Split", [conv.input[0]], inputs, axis=1)]
    for i in range(groups):
        weight, bias = f"pos_group_weight_{i}", f"pos_group_bias_{i}"
        graph.initializer.extend([onnx.numpy_helper.from_array(weights[i], weight), onnx.numpy_helper.from_array(biases[i], bias)])
        nodes.append(onnx.helper.make_node("Conv", [inputs[i], weight, bias], [outputs[i]], name=f"pos_conv_{i}", **attrs))
    nodes.append(onnx.helper.make_node("Concat", outputs, list(conv.output), axis=1))
    index = list(graph.node).index(conv)
    del graph.node[index]
    for i, node in enumerate(nodes):
        graph.node.insert(index + i, node)
    return onnx.shape_inference.infer_shapes(model, strict_mode=True)


def speech_inputs(path):
    with wave.open(str(path)) as wav:
        if (wav.getframerate(), wav.getsampwidth(), wav.getnchannels()) != (48_000, 2, 1):
            raise ValueError("Expected 48 kHz mono 16-bit PCM speech")
        audio = np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2").astype(np.float32) / 32768
    # Same Kaiser-sinc design and 3:1 stride as the live 48→16 kHz decimator.
    cutoff = 0.95 / 3
    taps = cutoff * np.sinc(cutoff * np.arange(-48, 49)) * np.kaiser(97, 8)
    taps = (taps / taps.sum()).astype(np.float32)
    for seconds in (0, 2, 4):
        start = seconds * 48_000
        window = audio[start:start + 48_960]
        if window.size != 48_960:
            raise ValueError("Expected at least 5.02 seconds of speech")
        yield np.convolve(window, taps, "same")[::3].copy().reshape(1, 16_320)


def litert_ops(path):
    model = schema.Model.GetRootAsModel(path.read_bytes(), 0)
    names = {code: name for name, code in vars(schema.BuiltinOperator).items() if isinstance(code, int)}
    graph = model.Subgraphs(0)
    ops = Counter()
    for i in range(graph.OperatorsLength()):
        code = model.OperatorCodes(graph.Operators(i).OpcodeIndex()).BuiltinCode()
        ops[names[code]] += 1
    return dict(sorted(ops.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--scope", choices=["frontend", "full", "full-groups"], default="frontend")
    root = Path(__file__).resolve().parents[3]
    parser.add_argument("--speech", type=Path, default=root / "core/src/main/resources/micmask/bench-speech.wav")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.out) as work:
        work = Path(work)
        source = work / "hubert_stage.onnx"
        expected_shape, source_ops = extract(args.model, source, args.scope)
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 2
        opts.inter_op_num_threads = 1
        reference = ort.InferenceSession(str(source), opts, providers=["CPUExecutionProvider"])
        # The exporter leaves symbolic intermediate shapes. Re-infer them after fixing the input.
        graph = onnx.load(source)
        del graph.graph.value_info[:]
        simplified, ok = simplify(graph)
        if not ok:
            raise ValueError("Could not simplify the fixed-shape graph")
        if args.scope == "full-groups":
            simplified = split_positional_convolution(simplified)
        onnx.save(simplified, source)
        del graph, simplified
        with (args.out / "conversion.log").open("w", encoding="utf-8") as log:
            env = {**os.environ, "OMP_NUM_THREADS": "2", "OPENBLAS_NUM_THREADS": "2", "PYTHONUTF8": "1"}
            subprocess.run([sys.executable, "-m", "onnx2tf", "-i", str(source.resolve()), "-o", str(work.resolve()),
                            "-tb", "flatbuffer_direct", "-nuo", "-nuonag"], cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
        converted = work / "hubert_stage_float32.tflite"
        lite = Interpreter(model_path=str(converted), num_threads=2)
        lite.allocate_tensors()
        (in_tensor,) = lite.get_input_details()
        (out_tensor,) = lite.get_output_details()
        output_shape = out_tensor["shape"].tolist()
        transposed = output_shape == [expected_shape[0], expected_shape[2], expected_shape[1]]
        if (list(in_tensor["shape"]) != [1, 16_320] or (output_shape != expected_shape and not transposed) or
                any(t["dtype"] != np.float32 for t in (in_tensor, out_tensor))):
            raise ValueError(f"Converted model I/O mismatch: {in_tensor} {out_tensor}")
        comparisons = []
        for i, x in enumerate(speech_inputs(args.speech)):
            (expected,) = reference.run(None, {"source": x})
            lite.set_tensor(in_tensor["index"], x)
            lite.invoke()
            actual = lite.get_tensor(out_tensor["index"])
            if list(expected.shape) != expected_shape or not np.isfinite(expected).all() or not np.isfinite(actual).all():
                raise ValueError("Invalid output shape or non-finite result")
            if transposed:
                expected = expected.transpose(0, 2, 1)
            np.testing.assert_allclose(actual, expected, atol=1e-4, rtol=1e-3)
            delta = actual.astype(np.float64) - expected
            comparisons.append({"speech_start_s": i * 2, "max_abs": float(np.abs(delta).max()),
                                "rmse": float(np.sqrt(np.mean(delta ** 2)))})
            if i == 0:
                x.astype("<f4").tofile(work / "input.f32")
                expected.astype("<f4").tofile(work / "expected.f32")
        report = dict(scope=args.scope, input_shape=[1, 16320], onnx_output_shape=expected_shape, output_shape=output_shape,
                      reference_to_litert_axes=[0, 2, 1] if transposed else [0, 1, 2],
                      input_name=in_tensor["name"], output_name=out_tensor["name"], signatures=lite.get_signature_list(),
                      dtype="float32", source_ops=source_ops, litert_ops=litert_ops(converted), host="desktop CPU",
                      comparisons=comparisons,
                      atol=1e-4, rtol=1e-3, versions={n: version(n) for n in ("onnx2tf", "onnx", "onnxruntime", "ai-edge-litert")})
        for src, dest in [(converted, "stage.tflite"), (work / "input.f32", "input.f32"), (work / "expected.f32", "expected.f32")]:
            shutil.copyfile(src, args.out / dest)
        result = json.dumps(report, ensure_ascii=False, indent=2)
        (args.out / "host-check.json").write_text(result + "\n", encoding="utf-8")
        print(result)


if __name__ == "__main__":
    main()
