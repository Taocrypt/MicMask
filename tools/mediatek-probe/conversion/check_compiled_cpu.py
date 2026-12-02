"""Run the probe's three files with the public desktop LiteRT CompiledModel CPU API."""
import argparse
from contextlib import ExitStack
from importlib.metadata import version
import json
from pathlib import Path

from ai_edge_litert.compiled_model import CompiledModel, HardwareAccelerator
import numpy as np


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    directory = parser.parse_args().fixture
    with CompiledModel.from_file(str(directory / "stage.tflite"), HardwareAccelerator.CPU) as model, ExitStack() as buffers:
        (source,) = model.create_input_buffers(0)
        buffers.callback(source.destroy)
        (output,) = model.create_output_buffers(0)
        buffers.callback(output.destroy)
        x = np.fromfile(directory / "input.f32", dtype="<f4")
        expected = np.fromfile(directory / "expected.f32", dtype="<f4")
        for buffer, data in ((source, x), (output, expected)):
            details = buffer.get_tensor_details()
            if str(np.dtype(details["dtype"])) != "float32" or np.prod(details["shape"]) != data.size:
                raise ValueError(f"Fixture tensor mismatch: {details}, received {data.size} f32 values")
        source.write(x)
        model.run_by_index(0, [source], [output])
        actual = output.read(expected.size, np.float32).ravel()
        if not np.isfinite(actual).all() or not np.isfinite(expected).all():
            raise ValueError("Non-finite feature tensor")
        np.testing.assert_allclose(actual, expected, atol=1e-4, rtol=1e-3)
        delta = actual.astype(np.float64) - expected
        print(json.dumps(dict(litert=version("ai-edge-litert"), backend="CPU", signature=model.get_signature_list(),
                              elements=actual.size, max_abs=float(np.abs(delta).max()), rmse=float(np.sqrt(np.mean(delta ** 2))))))


if __name__ == "__main__":
    main()
