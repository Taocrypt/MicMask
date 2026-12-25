# SPDX-License-Identifier: AGPL-3.0-only
# MicMask svckit: Python reference of the on-phone fill (core SvcPthImport.kt does the same in Kotlin).
# Copyright (C) 2026 Taocrypt. Licensed under the GNU Affero General Public License v3, see make_svckit.py.
"""用模板 + 配方 + G_xxx.pth + config.json 拼出可推理的 ONNX（与手机端同一算法，电脑上核对用）。
    python fill_ref.py <kit 目录> <G_xxx.pth> <config.json> <out.onnx>
只需要 torch / onnx / numpy，不需要 so-vits-svc 源码。"""
import sys, json, numpy as np, torch, onnx
from onnx import numpy_helper as nh

def pick(cfg):
    m, d = cfg['model'], cfg['data']
    vol = bool(m.get('vol_embedding', False)); mix = len(cfg.get('spk', {})) >= 2
    # 4.0 的 config 没有 speech_encoder：ssl_dim = 256 按 vec256l9（同手机端 SvcModel.configEncoder）
    enc = m.get('speech_encoder') or ('vec256l9' if m.get('ssl_dim') == 256 else None)
    dim = {'vec768l12': 768, 'vec256l9': 256}[enc]
    return f'v{dim}_44k_{"mix" if mix else "one"}{"_vol" if vol else ""}', vol, mix

def load_model(pth):
    sd = torch.load(pth, map_location='cpu', weights_only=False)
    sd = sd.get('model', sd)
    return {(k[7:] if k.startswith('module.') else k): v.float().numpy() for k, v in sd.items()}

def fill(kit, pth, cfgf, out):
    cfg = json.load(open(cfgf)); key, vol, mix = pick(cfg)
    m = onnx.load(f'{kit}/{key}.onnx'); sd = load_model(pth)
    spk = list(cfg['spk'].items())
    for ln in open(f'{kit}/{key}.plan'):
        p = ln.rstrip('\n').split('\t')
        if p[0] != 'R': continue
        name, src, op, dims = p[1], p[2], p[3], [int(x) for x in p[4].split(',')]
        if op == 'wn':
            g = sd[src + '_g'].astype(np.float64); v = sd[src + '_v'].astype(np.float64)
            n = np.sqrt((v ** 2).reshape(v.shape[0], -1).sum(1)).reshape((-1,) + (1,) * (v.ndim - 1)); a = g * v / n
        elif op == 'T': a = sd[src].T
        elif op == 'spk': a = sd[src][spk[0][1]][None]
        elif op == 'spkmap': a = np.stack([sd[src][i] for _, i in spk])[None, :, None, None, :]; dims[1] = len(spk)
        else: a = sd[src]
        a = np.ascontiguousarray(a, dtype=np.float32)
        assert a.size == int(np.prod(dims)), (name, a.shape, dims)
        m.graph.initializer.append(nh.from_array(a.reshape(dims), name))
    onnx.save(m, out)
    return key

if __name__ == '__main__':
    print(fill(*sys.argv[1:5]))
