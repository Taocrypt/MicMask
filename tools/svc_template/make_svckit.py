# SPDX-License-Identifier: AGPL-3.0-only
#
# MicMask svckit generator: graph-only templates of the so-vits-svc 4.1 synthesizer for on-phone G_xxx.pth import.
# Copyright (C) 2026 Taocrypt
#
# This script imports (does NOT contain) the so-vits-svc 4.1-Stable code from a clone the user makes themselves
# (https://github.com/svc-develop-team/so-vits-svc, AGPL-3.0). The ONNX graphs it writes are traced from that code
# with random weights and then have every weight removed, so the generated templates are derived from
# so-vits-svc and are licensed AGPL-3.0 as well (see app/src/main/assets/svckit/NOTICE.md).
#
# This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero
# General Public License version 3 as published by the Free Software Foundation.
# This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
# implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public
# License for more details. You should have received a copy of it along with this program; if not, see
# <https://www.gnu.org/licenses/>.
"""生成手机导入 so-vits-svc 4.1 G_xxx.pth 用的模板包 svckit.zip（图结构 + 权重配方，不含任何权重）。

用法：
    git clone -b 4.1-Stable https://github.com/svc-develop-team/so-vits-svc   # 用户自己 clone，不进本仓库
    python make_svckit.py --svc ./so-vits-svc --out ./kit
    python make_svckit.py --svc ./so-vits-svc --out ./kit --pack ../../app/src/main/assets/svckit/svckit.zip

每个组合导出一份与官方 onnx_export.py 相同输入输出的 ONNX（opset 16、同样的动态维、dec.OnnxExport()、
多说话人时 export_chara_mix），区别只有：导出前去掉 weight norm（weight_g / weight_v 折叠成 weight），
导出后删掉所有来自模型参数的初始化器，配方（.plan）写明每个初始化器在手机上怎么从 pth 算出来：
    R <初始化器名> <pth 键> <算法> <维度>
算法：plain 原样；wn 折叠 weight norm（g·v/‖v‖，按第 0 维）；T 二维转置；
     spk 单说话人：emb_g 取 config 里那个说话人的一行，[1,768]；
     spkmap 多说话人：按 config spk 的顺序取 emb_g 各行，[1,S,1,1,768]（维度里 S 写 0，手机按说话人数填）。
覆盖：preprocess_flist_config.py 对 vec768l12 与 vec256l9 默认生成的配置（44.1 kHz、hop 512），带 / 不带 vol_embedding（--vol_aug），
     单说话人 / 多说话人（CharaMix）。vec256l9 不带音量嵌入的两份同时覆盖 so-vits-svc 4.0 的默认配置（ssl_dim = gin_channels = 256，
     state_dict 键与形状与 4.1 vec256l9 完全相同；4.1 README「兼容 4.0 模型」即按 vec256l9 加载）。其余组合手机端提示用电脑导出 ONNX。
--reuse 给出已有的 svckit.zip 时，其中已有的模板（同名 .onnx / .plan）原样复制，只新生成缺的，这样已发布的模板字节不变。
"""
import argparse, copy, json, os, sys, types, zipfile, hashlib, datetime

ap = argparse.ArgumentParser()
ap.add_argument('--svc', required=True, help='so-vits-svc 4.1-Stable 的 clone 目录')
ap.add_argument('--out', required=True)
ap.add_argument('--pack', help='打包到这个 zip')
ap.add_argument('--notice-dir', help='把这个目录里的 LICENSE-AGPL-3.0.txt / NOTICE.md 一起打进 zip')
ap.add_argument('--commit', help='clone 不是 git 仓库（如下载的 tarball）时手动写提交号')
ap.add_argument('--encoders', default='vec768l12,vec256l9', help='要覆盖的编码器，逗号分隔')
ap.add_argument('--reuse', help='已有的 svckit.zip：其中已有的模板原样复制，不重新生成')
ap.add_argument('--stub-missing', action='store_true', help='faiss / librosa / sklearn / matplotlib / soundfile 没装时放空模块（导出用不到）')
args = ap.parse_args()

def _stub_attr(k):
    if k.startswith('__'): raise AttributeError(k)
    return lambda *a, **kw: None
if args.stub_missing:
    import importlib
    for name in ('faiss', 'librosa', 'librosa.filters', 'sklearn', 'sklearn.cluster', 'matplotlib', 'matplotlib.pylab', 'soundfile'):
        try: importlib.import_module(name)
        except Exception:
            m = types.ModuleType(name); m.__file__ = '<stub>'; m.__getattr__ = _stub_attr; sys.modules[name] = m
SVC = os.path.abspath(args.svc)
sys.path.insert(0, SVC); os.chdir(SVC)
import numpy as np, torch, onnx
from onnx import numpy_helper as nh
from onnxexport.model_onnx_speaker_mix import SynthesizerTrn

def git_head():
    try:
        import subprocess
        return subprocess.check_output(['git', '-C', SVC, 'rev-parse', 'HEAD'], stderr=subprocess.DEVNULL).decode().strip()
    except Exception:
        return 'unknown'

DIMS = {'vec768l12': 768, 'vec256l9': 256}

def base_config(enc, vol, n_spk):
    """与 preprocess_flist_config.py --speech_encoder <enc> [--vol_aug] 生成的一致"""
    c = json.load(open(os.path.join(SVC, 'configs_template', 'config_template.json')))
    if enc == 'vec768l12':
        c['model']['ssl_dim'] = c['model']['filter_channels'] = c['model']['gin_channels'] = 768
    else:   # vec256l9：preprocess_flist_config.py 只改 ssl_dim 与 gin_channels，filter_channels 保持模板的 768
        c['model']['ssl_dim'] = c['model']['gin_channels'] = 256
    c['model']['speech_encoder'] = enc
    c['model']['n_speakers'] = n_spk
    c['train']['vol_aug'] = c['model']['vol_embedding'] = bool(vol)
    c['spk'] = {f'spk{i}': i for i in range(n_spk)}
    return c

def remove_wn(net):
    from torch.nn.utils import remove_weight_norm
    for m in list(net.modules()):
        if hasattr(m, 'weight_g') and hasattr(m, 'weight_v'):
            remove_weight_norm(m)

def build(enc, vol, mix):
    n_spk = 3 if mix else 1
    c = base_config(enc, vol, n_spk)
    dim = DIMS[enc]
    torch.manual_seed(1234 + vol * 2 + mix)
    net = SynthesizerTrn(c['data']['filter_length'] // 2 + 1, c['train']['segment_size'] // c['data']['hop_length'], **c['model'])
    sd = {k: torch.randn_like(v) * 0.05 for k, v in net.state_dict().items()}
    for k in sd:
        if k.endswith('weight_g'): sd[k] = sd[k].abs() + 0.5
    net.load_state_dict(sd); net.eval()
    for p in net.parameters(): p.requires_grad = False
    # 候选：pth 键 → 算法 → 值（去 weight norm 前算好）
    cand = []
    for k, v in sd.items():
        if k.endswith('weight_v') or k.startswith('enc_q.') or k.startswith('f0_decoder.'): continue
        a = v.numpy().astype(np.float32)
        if k.endswith('weight_g'):
            b = k[:-2]; vv = sd[b + '_v'].numpy().astype(np.float64)
            nrm = np.sqrt((vv ** 2).reshape(vv.shape[0], -1).sum(1)).reshape((-1,) + (1,) * (vv.ndim - 1))
            cand.append((b, 'wn', (sd[k].numpy().astype(np.float64) * vv / nrm).astype(np.float32))); continue
        if k == 'emb_g.weight':
            cand.append((k, 'spkmap' if mix else 'spk', a[None, :, None, None, :] if mix else a)); continue
        cand.append((k, 'plain', a))
        if a.ndim == 2: cand.append((k, 'T', a.T.copy()))
    remove_wn(net)
    N = 200
    test = dict(c=torch.rand(1, N, dim), f0=torch.rand(1, N) * 300 + 100, mel2ph=torch.arange(0, N).unsqueeze(0).long(),
                uv=torch.ones(1, N), noise=torch.randn(1, 192, N), sid=torch.LongTensor([0]), vol=torch.rand(1, N))
    daxes = {'c': [0, 1], 'f0': [1], 'mel2ph': [1], 'uv': [1], 'noise': [2]}
    if mix:
        net.export_chara_mix(c['spk'])
        # 官方导出里 speaker_map 是普通属性，会被当成 Constant 节点写进图；登记成 buffer 后变成同值的初始化器，才能剥离、按配方填
        sm = net.speaker_map; del net.speaker_map; net.register_buffer('speaker_map', sm)
        test['sid'] = torch.full((N, n_spk), 1.0 / n_spk)
        daxes['sid'] = [0]
    names = ['c', 'f0', 'mel2ph', 'uv', 'noise', 'sid']
    if vol: names.append('vol'); daxes['vol'] = [1]
    ins = tuple(test[n] for n in names)
    net(test['c'], test['f0'], test['mel2ph'], test['uv'], test['noise'], test['sid'], test['vol'])
    net.dec.OnnxExport()
    tmp = os.path.join(OUT, '_tmp.onnx')
    torch.onnx.export(net, ins, tmp, dynamic_axes=daxes, do_constant_folding=False, opset_version=16, verbose=False,
                      input_names=names, output_names=['audio'])
    m = onnx.load(tmp); os.remove(tmp)
    by = {}
    for src, op, val in cand: by.setdefault(val.size, []).append((src, op, val))
    recipe, keep, used = [], [], set()
    for init in list(m.graph.initializer):
        if init.data_type != onnx.TensorProto.FLOAT: keep.append(init); continue
        x = nh.to_array(init).astype(np.float32)
        hits = [h for h in by.get(x.size, []) if h[2].shape == x.shape and np.array_equal(h[2], x)]
        if not hits:
            hits = [h for h in by.get(x.size, []) if np.allclose(h[2].ravel(), x.ravel(), atol=1e-6, rtol=1e-5)]
        named = [h for h in hits if h[0] == init.name or h[0] + '.weight' == init.name]
        if named: hits = named
        srcs = {(h[0], h[1]) for h in hits}
        if len(srcs) > 1 and x.size > 1: raise SystemExit(f'{init.name}: 多个候选 {srcs}')
        if hits and (x.size > 4 or named or init.name.startswith(('onnx::', 'speaker_map'))):
            src, op, _ = hits[0]
            dims = list(init.dims)
            if op == 'spkmap': dims[1] = 0
            recipe.append(dict(name=init.name, src=src, op=op, dims=dims)); used.add(src)
        else:
            keep.append(init)
    del m.graph.initializer[:]; m.graph.initializer.extend(keep)
    # 中间形状信息是按随机模型的说话人数推出来的，去掉；多说话人的 sid 第 1 维改成符号维 S（手机按 config 的说话人数填 speaker_map）
    del m.graph.value_info[:]
    if mix:
        for i in m.graph.input:
            if i.name == 'sid':
                d = i.type.tensor_type.shape.dim[1]; d.Clear(); d.dim_param = 'S'
    need = {s for s, _, _ in cand}
    missing = sorted(need - used - ({'emb_g.weight'} if False else set()))
    if not vol: missing = [k for k in missing if not k.startswith('emb_vol.')]
    if missing: raise SystemExit(f'有参数没进图：{missing[:10]}')
    kept_f = [(i.name, list(i.dims)) for i in keep if i.data_type == onnx.TensorProto.FLOAT and np.prod(i.dims) > 4]
    return m, recipe, kept_f

OUT = os.path.abspath(args.out); os.makedirs(OUT, exist_ok=True)
head = args.commit or git_head()
index = []
reuse = zipfile.ZipFile(args.reuse) if args.reuse else None
reuse_names = set(reuse.namelist()) if reuse else set()
for enc in args.encoders.split(','):
  for mix in (0, 1):
    for vol in (0, 1):
        key = f'v{DIMS[enc]}_44k_{"mix" if mix else "one"}{"_vol" if vol else ""}'
        if key + '.onnx' in reuse_names and key + '.plan' in reuse_names:
            for ext in ('.onnx', '.plan'):
                open(os.path.join(OUT, key + ext), 'wb').write(reuse.read(key + ext))
            n = sum(1 for l in open(os.path.join(OUT, key + '.plan')) if l.startswith('R\t'))
            index.append(dict(key=key, encoder=enc, vol=bool(vol), mix=bool(mix), recipe=n))
            print(key, 'reused from', args.reuse, flush=True)
            continue
        m, recipe, kept = build(enc, vol, mix)
        meta = dict(format='micmask-svckit', fmt=1, key=key, encoder=enc, rate=44100, hop=512, vol=bool(vol), mix=bool(mix),
                    source='so-vits-svc 4.1-Stable ' + head)
        del m.metadata_props[:]
        m.metadata_props.append(onnx.StringStringEntryProto(key='micmask', value=json.dumps(meta)))
        onnx.save(m, os.path.join(OUT, key + '.onnx'))
        with open(os.path.join(OUT, key + '.plan'), 'w') as f:
            for r in recipe: f.write(f"R\t{r['name']}\t{r['src']}\t{r['op']}\t{','.join(map(str, r['dims']))}\n")
        index.append(dict(key=key, encoder=enc, vol=bool(vol), mix=bool(mix), recipe=len(recipe)))
        print(key, 'recipe', len(recipe), 'tpl', os.path.getsize(os.path.join(OUT, key + '.onnx')) // 1024, 'KB', 'kept float', kept[:6], flush=True)
manifest = dict(format='micmask-svckit', fmt=1, encoders=args.encoders.split(','), rate=44100, hop=512,
                source=dict(repo='https://github.com/svc-develop-team/so-vits-svc', branch='4.1-Stable', commit=head, license='AGPL-3.0'),
                generated=datetime.date.today().isoformat(), templates=index)
json.dump(manifest, open(os.path.join(OUT, 'svckit.json'), 'w'), ensure_ascii=False, indent=1)
if args.pack:
    os.makedirs(os.path.dirname(os.path.abspath(args.pack)), exist_ok=True)
    with zipfile.ZipFile(args.pack, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for e in index:
            for ext in ('.onnx', '.plan'):
                fi = zipfile.ZipInfo(e['key'] + ext, (2026, 1, 1, 0, 0, 0)); fi.compress_type = zipfile.ZIP_DEFLATED
                z.writestr(fi, open(os.path.join(OUT, e['key'] + ext), 'rb').read())
        fi = zipfile.ZipInfo('svckit.json', (2026, 1, 1, 0, 0, 0)); fi.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(fi, open(os.path.join(OUT, 'svckit.json'), 'rb').read())
        if args.notice_dir:
            for n in ('LICENSE-AGPL-3.0.txt', 'NOTICE.md'):
                fi = zipfile.ZipInfo(n, (2026, 1, 1, 0, 0, 0)); fi.compress_type = zipfile.ZIP_DEFLATED
                z.writestr(fi, open(os.path.join(args.notice_dir, n), 'rb').read())
    print('packed', args.pack, os.path.getsize(args.pack), hashlib.sha256(open(args.pack, 'rb').read()).hexdigest())
