"""Explicit opt-in, two existing local ONNX paths only. No downloads/media/model output.

Compiles the actual production files with the existing Kotlin/ORT desktop cache.
Runs each supplied family exactly once in a fresh JVM; raw arrays stay in memory.
Not part of routine unit tests, and never automatically discovers/runs user models.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser()
parser.add_argument("--cache", type=Path, required=True)
parser.add_argument("--family40", type=Path, required=True)
parser.add_argument("--native48", type=Path, required=True)
parser.add_argument("--run-id", default="host", help="New evidence directory; refuses to overwrite an existing run")
parser.add_argument("--only", choices=("family40", "native48"), help="Only an explicitly authorized remaining family")
parser.add_argument("--source-fallback-only", action="store_true", help="One fresh source fallback call; no rewriting, qualification or timings")
args = parser.parse_args()
assert args.run_id.replace("-", "").isalnum()
out = root / "build/ort-polyphase" / args.run_id
out.mkdir(parents=True, exist_ok=False)
modules = args.cache / "caches/modules-2/files-2.1"

def jar(group, name, version=None):
    base = modules / group / name
    if version is None:
        versions = sorted(base.iterdir(), key=lambda p: p.stat().st_mtime)
        base = versions[-1]
    else:
        base /= version
    hits = list(base.glob("*/*.jar"))
    assert len(hits) == 1, (name, len(hits))
    return str(hits[0])

stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.21")
ort = jar("com.microsoft.onnxruntime", "onnxruntime", "1.19.2")
annotations = jar("org.jetbrains", "annotations")
compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.4.21"), stdlib,
            jar("org.jetbrains.kotlin", "kotlin-script-runtime", "2.4.21"),
            jar("org.jetbrains.kotlin", "kotlin-reflect"),
            jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm"), annotations]
java = str(Path(os.environ["JAVA_HOME"]) / "bin/java.exe")
app = root / "app/src/main/kotlin/com/taocrypt/micmask"
files = [app / f"RvcPolyphase{part}.kt" for part in ("Policy", "Source", "Owner", "Session", "Graphs")]
files += [root / "core/src/main/kotlin/micmask/polyphase/PolyphaseCommon.kt", Path(__file__).with_name("PolyphaseHost.kt")]
classes = out / "classes"
classes.mkdir(exist_ok=True)
native_temp = out / "native-temp"
native_temp.mkdir()
compile_cmd = [java, "-Xmx2048m", f"-Djava.io.tmpdir={native_temp}", "-cp", os.pathsep.join(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
               "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", os.pathsep.join([stdlib, ort, annotations]),
               "-d", str(classes), *map(str, files)]
with (out / "compile.log").open("w", encoding="utf-8") as log:
    compiled = subprocess.run(compile_cmd, stdout=log, stderr=subprocess.STDOUT)
assert compiled.returncode == 0, f"host compile failed; see {out / 'compile.log'}"
results = []
for label, path in (("family40", args.family40), ("native48", args.native48)):
    if args.only and label != args.only:
        continue
    assert path.is_file()
    command = [java, "-Xmx2048m", f"-Djava.io.tmpdir={native_temp}", "-cp", os.pathsep.join([str(classes), stdlib, ort]),
               "com.taocrypt.micmask.PolyphaseHostKt", str(path), label]
    if args.source_fallback_only:
        command.append("source-fallback-only")
    with (out / f"{label}.log").open("w", encoding="utf-8") as log:
        run = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
    text = (out / f"{label}.log").read_text(encoding="utf-8")
    rows = [json.loads(line[7:]) for line in text.splitlines() if line.startswith("RESULT ")]
    results.append({"sample": label, "exit": run.returncode, "result": rows})
    (out / "summary.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(label, "exit", run.returncode, "result", rows, flush=True)
    if run.returncode != 0:
        raise SystemExit("stopped at first host failure; no retry")
