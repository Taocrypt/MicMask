MicMask · GPT-SoVITS 英文前端（gsv-en-frontend，可选）

用途：MicMask 的 GPT-SoVITS 端侧合成读英文和中英混合文本（与桌面版 GPT-SoVITS 的 english.py / language=zh 中英混合一致）。
不装也能合成：文本里的英文单词会略过、只读中文（首次会提示一次）。

安装：MicMask → 文字转语音 → 模型管理 →「导入模型」→ 选这个 zip。导入时按 SHA256SUMS 校验，装到 TTS 模型目录，下次合成自动启用。

文件：
  en_dict.txt        CMUdict（cmudict.rep + cmudict-fast.rep + engdict-hot.rep，上游 get_dict()，只留第一读音）
  en_names.txt       上游人名表 namedict_cache.pickle
  en_homographs.txt  g2p_en 同形异读表 + 上游对 read / complex 的修正
  en_g2p.bin         g2p_en checkpoint20.npz（GRU 编码-解码，float32，词典外的词用）
  en_ws_uni.txt / en_ws_bi.txt  wordsegment 1.3 词频（拆连写词用，遇到词典外的词才加载）
  SHA256SUMS

来源与许可：
  GPT-SoVITS（MIT）text/english.py 及其数据；CMUdict（BSD-2-Clause）；g2p_en（Kyubyong Park，Apache-2.0）；wordsegment（Grant Jenks，Apache-2.0）
  生成脚本：MicMask tools/gsv_en_assets.py（数据）+ tools/gsv_en_pack.py（打包）
精度：与上游 clean_text(…, "en") 对拍 144/146 句一致；中英混合 59/60 句一致（MicMask core 单测 TtsFrontendTest）。
