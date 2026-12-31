import onnx, sys, collections
m = onnx.load(sys.argv[1], load_external_data=False)
g = m.graph
print("opset", [(o.domain, o.version) for o in m.opset_import])
for i in g.input: print("IN ", i.name, i.type.tensor_type.elem_type, [d.dim_value or d.dim_param for d in i.type.tensor_type.shape.dim])
for o in g.output: print("OUT", o.name, o.type.tensor_type.elem_type, [d.dim_value or d.dim_param for d in o.type.tensor_type.shape.dim])
c = collections.Counter((n.domain or "ai.onnx")+":"+n.op_type for n in g.node)
for k, v in sorted(c.items(), key=lambda x: -x[1]): print(f"{v:5d} {k}")
print("nodes", len(g.node), "inits", len(g.initializer))
