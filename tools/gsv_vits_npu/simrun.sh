#!/bin/sh
# x86 QNN HTP simulator run (reuses vocal-sep project's sandbox env, read-only): onnxruntime 1.30 x64 + onnxruntime-qnn 2.9.0 plugin
# (QAIRT 2.53 libQnnHtp x86 sim) under qemu-user. NOTE: app uses ORT 1.29 built-in QNN EP + user-downloaded QNN 2.42 -> partition
# and fp16 numerics should match closely (vocal-sep: sim reproduced SM8650 within 0.5 dB) but are not guaranteed identical.
# usage: simrun.sh <model.onnx> <out.f32> <in0.f32> [in1.f32...]   env: QNN_OPTS, ALLOW_CPU=1, ORT_VERBOSE=1, REPS
O=/workspace/projects/11962330-1dce-456a-a00f-86920c8f40b0/work/ortqnn/oq
export LD_LIBRARY_PATH=$O/onnxruntime-linux-x64-1.30.0/lib
export QNN_PLUGIN=$O/libonnxruntime_providers_qnn.so QNN_BACKEND=$O/libQnnHtp.so
export QNN_OPTS="${QNN_OPTS:-enable_htp_fp16_precision=1;soc_model=SM8650;htp_performance_mode=burst}"
m=$1; o=$2; shift 2
cd /tmp/gq 2>/dev/null || { mkdir -p /tmp/gq; cd /tmp/gq; }
t0=$(date +%s)
$O/drv "$m" "$o" qnn "$@"
echo "wall $(( $(date +%s)-t0 ))s"
