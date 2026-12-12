# MeanVC2 测速素材（P0）

- src_male16.pcm：16 kHz 单声道 int16 LE，约 10.2 s。来源：MicMask 官方模型仓库 previews/source/male.wav
  （Kokoro-82M v1.1-zh 合成的中文男声 zm_009，CC0-1.0），48 kHz 降到 16 kHz。
- emb_female.txt：256 维说话人声纹（空格分隔），由 MeanVC2 说话人编码器 speaker.int8.onnx
  （WavLM-Large + ECAPA-TDNN，CC BY-SA 3.0，kiarina/MeanVC2-ONNX @ 2db97430）对 previews/source/female.wav
  （Kokoro 中文女声 zf_027，CC0-1.0）离线计算。编码器本身不随 App 分发。
