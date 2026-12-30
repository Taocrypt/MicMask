cd /tmp/oq/hb; tag=$1; cfg=$2
export QNN_PLUGIN=/tmp/oq/libonnxruntime_providers_qnn.so QNN_OPTS="enable_htp_fp16_precision=1;soc_model=SM8650;htp_graph_finalization_optimization_mode=3"
if [ -n "$cfg" ]; then B=/tmp/oq/libQnnShim.so; else B=/tmp/oq/libQnnHtp.so; fi
QNN_BACKEND=$B MM_QNN_HTP_REAL=/tmp/oq/libQnnHtp.so MM_QNN_GCFG=$cfg /tmp/oq/drv fe.onnx fe.$tag.f32 qnn fe.in.f32 > fe.$tag.log 2>&1
echo "== hubert-fe $tag cfg=$cfg $(grep -E 'session created|run 0|ORT error' fe.$tag.log | tr '\n' ' ')"
/workspace/work/venv129/bin/python /tmp/oq/cmp.py fe.$tag.f32 fe.ref.f32
