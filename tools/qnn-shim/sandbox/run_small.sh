# run.sh model tag cfg [reps]
cd /tmp/oq/t; m=$1; tag=$2; cfg=$3
export QNN_PLUGIN=/tmp/oq/libonnxruntime_providers_qnn.so QNN_OPTS="${QNN_OPTS:-enable_htp_fp16_precision=1;soc_model=SM8650}" REPS=${4:-1}
if [ -n "$cfg" ]; then B=/tmp/oq/libQnnShim.so; else B=/tmp/oq/libQnnHtp.so; fi
QNN_BACKEND=$B MM_QNN_HTP_REAL=/tmp/oq/libQnnHtp.so MM_QNN_GCFG=$cfg /tmp/oq/drv $m.onnx $m.$tag.f32 qnn ${INS:-$m.in.f32} > $m.$tag.log 2>&1
echo "== $m $tag cfg=$cfg $(grep -E 'session created|run [0-9]|ORT error|Maximum resident' $m.$tag.log | tr '\n' ' ')"
/workspace/work/venv129/bin/python ../cmp.py $m.$tag.f32 ${REF:-$m.ref.f32}
