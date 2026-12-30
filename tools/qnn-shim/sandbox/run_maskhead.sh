# runm.sh model tag cfg sample
cd /tmp/oq/mk; m=$1; tag=$2; cfg=$3; k=$4
export QNN_PLUGIN=/tmp/oq/libonnxruntime_providers_qnn.so QNN_OPTS="${QNN_OPTS:-enable_htp_fp16_precision=1;soc_model=SM8650;htp_graph_finalization_optimization_mode=1}" REPS=1
if [ -n "$cfg" ]; then B=/tmp/oq/libQnnShim.so; else B=/tmp/oq/libQnnHtp.so; fi
t0=$(date +%s)
QNN_BACKEND=$B MM_QNN_HTP_REAL=/tmp/oq/libQnnHtp.so MM_QNN_GCFG=$cfg /tmp/oq/drv $m.onnx $k.$m.$tag.mask.f32 qnn $k.in0.f32 > $k.$m.$tag.log 2>&1
echo "== $k $m $tag cfg=$cfg wall $(( $(date +%s)-t0 ))s $(grep -E 'session created|run [0-9]|ORT error|graphCreate' $k.$m.$tag.log | tr '\n' ' ')"
/workspace/work/venv129/bin/python /tmp/oq/mkcmp.py $k $k.$m.$tag.mask.f32
