# SPDX-License-Identifier: AGPL-3.0-only
#
# MicMask test fixtures for so-vits-svc cluster / feature-retrieval (stage B4).
# Copyright (C) 2026 Taocrypt
#
# This script imports (does NOT contain) the so-vits-svc 4.1-Stable code from a clone the user makes themselves
# (https://github.com/svc-develop-team/so-vits-svc, AGPL-3.0) and calls its Svc.get_unit_f0 to produce the
# reference outputs, so it is licensed AGPL-3.0 like make_svckit.py. The generated fixtures contain no
# so-vits-svc code (random features, sklearn KMeans, faiss IVF4,Flat).
#
# This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero
# General Public License version 3 as published by the Free Software Foundation.
# This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
# implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public
# License for more details. You should have received a copy of it along with this program; if not, see
# <https://www.gnu.org/licenses/>.
"""core 单测 SvcAuxTest 的夹具（core/src/test/resources/svcaux/）。

用法（so-vits-svc 4.1-Stable clone 在 /tmp/svc，装 torch、faiss-cpu、scikit-learn、librosa）：
    python make_aux_fixtures.py ../../core/src/test/resources/svcaux
没装 torchaudio 等推理用不到的包时脚本里先占位再 import 官方 infer_tool。

单测夹具（.pt / .index 存成 *_pt.bin / *_index.bin，免得被 .gitignore 里的模型规则挡掉）：小号 kmeans（2 说话人、zip + 旧版 torch.save）、feature_and_index.pkl（2 说话人 IVF-Flat）、单独 .index，
和官方 Svc.get_unit_f0 在小特征上的混合结果（占比 0.5）。"""
import sys, os, types, pickle, json, numpy as np, torch, faiss, importlib.machinery
SVC = os.environ.get('SVC', '/tmp/svc'); OUT = os.path.abspath(sys.argv[1])
sys.path.insert(0, SVC); os.chdir(SVC)
for m in ['torchaudio', 'diffusion', 'diffusion.unit2mel', 'inference.slicer', 'models']:
    mod = types.ModuleType(m); mod.__spec__ = importlib.machinery.ModuleSpec(m, None); sys.modules[m] = mod
sys.modules['diffusion.unit2mel'].load_model_vocoder = None; sys.modules['models'].SynthesizerTrn = None
import inference; inference.slicer = sys.modules['inference.slicer']
from inference import infer_tool
import cluster
from sklearn.cluster import KMeans
os.makedirs(OUT, exist_ok=True)
rng = np.random.default_rng(7); D = 768
spks = {'alice': 0, 'bob': 1}
feats = {s: (rng.standard_normal((300, D)) * 0.6 + rng.standard_normal(D) * 0.3).astype(np.float32) for s in spks}
ck = {}
for s, f in feats.items():
    km = KMeans(n_clusters=6, n_init=1, random_state=0).fit(f)
    ck[s] = {"n_features_in_": km.n_features_in_, "_n_threads": km._n_threads, "cluster_centers_": km.cluster_centers_}
torch.save(ck, OUT + '/kmeans_6_pt.bin')
torch.save({'bob': ck['bob']}, OUT + '/kmeans_legacy_pt.bin', _use_new_zipfile_serialization=False)
idx = {}
for s, i in spks.items():
    ix = faiss.index_factory(D, "IVF4,Flat"); ix.train(feats[s]); faiss.extract_index_ivf(ix).nprobe = 1; ix.add(feats[s][:40]); idx[i] = ix
pickle.dump(idx, open(OUT + '/feature_and_index.pkl', 'wb'))
faiss.write_index(idx[1], OUT + '/Index-1_index.bin')
# 官方混合：T50=12 → T=20
T50, T = 12, 20
craw = (rng.standard_normal((T50, D)) * 0.6).astype(np.float32); craw.tofile(OUT + '/craw.f32')
class Hub:
    def encoder(self, w): return torch.from_numpy(craw.T.copy())[None]
class F0:
    name = 'stub'
    def compute_f0_uv(self, w): return np.full(T, 200, np.float32), np.ones(T, np.float32)
def make(fr, path):
    s = object.__new__(infer_tool.Svc); s.dev = torch.device('cpu'); s.unit_interpolate_mode = 'left'; s.spk2id = dict(spks)
    s.hubert_model = Hub(); s.f0_predictor_object = F0(); s.audio16k_resample_transform = lambda a: a
    s.feature_retrieval = fr
    if fr: s.cluster_model = pickle.load(open(path, 'rb')); s.big_npy = None; s.now_spk_id = -1
    else: s.cluster_model = cluster.get_cluster_model(path)
    return s
x = np.zeros(16000, np.float32)
for fr, path, tag in [(False, OUT + '/kmeans_6_pt.bin', 'cluster'), (True, OUT + '/feature_and_index.pkl', 'index')]:
    for spk in spks:
        s = make(fr, path)
        c, _, _ = s.get_unit_f0(x, 0, 0.5, spk, False, 'stub')
        c[0].T.contiguous().numpy().astype(np.float32).tofile(f'{OUT}/c_{tag}_{spk}.f32')
json.dump({'T50': T50, 'T': T, 'ratio': 0.5, 'spk': spks}, open(OUT + '/meta.json', 'w'))
print(sorted((f, os.path.getsize(OUT + '/' + f)) for f in os.listdir(OUT)))
