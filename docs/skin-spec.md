# MicMask 皮肤包规范 `.mkxs`（草案 v0）/ MicMask skin package spec `.mkxs` (draft v0)

> 状态：**草案，尚未实现**。本文件先定下格式，供悬浮调音台 / kX 机架页的皮肤实现对照；实现落地后改为正式版并标注版本。
> Status: **draft, not implemented yet.** It fixes the format ahead of the floating mixer / kX rack skin implementation.

扩展名统一为 `.mkxs`（MicMask kX Skin）。MIME：导入筛选用 `application/zip`、`application/octet-stream` 与 `*/*`（系统通常不认识 `.mkxs`），
分享 / 导出时用 `application/zip`，文件名保持 `.mkxs`。
The extension is always `.mkxs`. Import pickers accept `application/zip`, `application/octet-stream` and `*/*`; sharing/export uses `application/zip` with a `.mkxs` file name.

## 1. 包结构 / Package layout

`.mkxs` 是普通 zip（仅 Stored / Deflate），根目录：

```
manifest.json        必需 / required
layout/*.json        布局，至少一个（compact.json 紧凑态、rack.json 展开机架页）
img/…                PNG / JPEG / WebP（含动态 WebP）/ GIF / APNG
font/…               TTF / OTF
video/…              MP4（H.264 / H.265，仅视频轨）
```

**禁止脚本**：任何 `.js` `.html` `.dex` `.so` `.jar` `.kts` `.lua` 等可执行内容一律拒收；JSON 里不存在表达式求值。
**No scripts**: executable content is rejected outright; JSON never evaluates expressions.

## 2. 导入校验 / Import validation

| 项 / Check | 上限 / Limit |
|---|---|
| 包大小 / package size | 32 MiB |
| 条目数 / entries | 512 |
| 单文件解压后 / per-file uncompressed | 16 MiB；总解压 64 MiB；压缩比 > 100 拒收（防 zip 炸弹） |
| 路径 / paths | 只允许相对路径、`[A-Za-z0-9._/-]`；拒绝 `..`、绝对路径、反斜杠、符号链接、重复名 |
| 图片 / images | 宽高 ≤ 2048×2048；动图帧数 ≤ 300 |
| 视频 / video | ≤ 1920×1080（≤1080p）、时长 ≤ 30 s，只取视频轨（音轨忽略），无声循环 |
| 字体 / fonts | ≤ 4 MiB / 个，最多 4 个 |
| JSON | ≤ 512 KiB / 个，嵌套 ≤ 32 层 |

校验失败整包拒收，给出原因；不部分导入。A failing check rejects the whole package with a reason.

## 3. manifest.json

```json
{
  "format": 1,
  "id": "com.example.darkwood",
  "name": "Darkwood",
  "version": "1.0.0",
  "author": "someone",
  "minApp": "2.1.4",
  "layouts": { "compact": "layout/compact.json", "rack": "layout/rack.json" },
  "maxFps": 30,
  "fonts": { "title": "font/Title.otf" },
  "styles": "layout/styles.json"
}
```

- `maxFps`：动态背景 / 动图 / 视频的帧率上限（1–60，默认 30）。`maxFps` caps animated content.
- 设置项「低功耗：动态背景改静态首帧」打开时，所有动图与视频只画首帧。Low-power setting shows first frames only.
- 悬浮窗不可见（收成小球、被遮挡、屏幕关）时暂停所有动画与视频解码。Animations pause while not visible.

## 4. 布局 / Layout

```json
{
  "size": [360, 200],
  "background": { "image": "img/bg.webp" },
  "controls": [
    { "id": "master", "type": "toggle", "rect": [12, 12, 56, 32], "bind": { "action": "kx.on" }, "class": "pill" },
    { "id": "vol", "type": "knob", "rect": [80, 60, 72, 72], "bind": { "param": "kx:slot=3:p=0" }, "class": "knobBig" },
    { "id": "lvl", "type": "meter", "rect": [320, 20, 12, 160], "bind": { "meter": "out" } }
  ]
}
```

坐标单位 dp，原点左上；按容器宽度等比缩放。Units are dp, scaled to the container width.

控件类型 / Control types：`knob` `slider` `button` `toggle` `meter` `xy` `label` `image`。

绑定 / Bindings：
- `param`：`kx:slot=<pgm>:p=<idx>`（kX 插件参数）或 `fx:<name>`（声卡效果参数）；`xy` 绑两个（`x`、`y`）。
- `action`：`kx.on`、`kx.next`、`kx.prev`、`mixer.collapse`、`mixer.lock`、`mixer.expand`。
- `meter`：`in`、`out`。
- `label`：`text`（固定文字）或 `bind`（显示参数值 / 当前机架名）。

## 5. 样式 / Styles

样式写在控件的 `style` 或可复用的样式类（`styles.json` 里的 `classes`，控件用 `"class"` 引用，可多个，后者覆盖前者）。未指定的属性回落默认皮肤。
Styles live on a control (`style`) or in reusable classes; unspecified properties fall back to the default skin.

| 属性 / Property | 说明 |
|---|---|
| `track` `thumb` `fill` `ticks` | 轨道 / 滑块帽 / 填充 / 刻度换图（图片路径或九宫格 `{ "image": …, "slice": [l,t,r,b] }`） |
| `states` | 多状态图：`normal` `pressed` `on` `off` `disabled` |
| `color` `gradient` | 颜色 `#RRGGBB(AA)`；渐变 `{ "type": "linear|radial|sweep", "colors": [...], "angle": 90 }` |
| `radius` `stroke` `shadow` | 圆角、描边 `{ "width": 1, "color": … }`、阴影 `{ "dx", "dy", "blur", "color" }` |
| `font` `fontSize` `fontWeight` | 字体（manifest 里声明的 ttf/otf 名）、字号、字重 |
| `size` `hitbox` | 视觉尺寸与热区扩展（热区不小于 40dp） |
| `anim` | 动画时长 ms（0–1000） |
| `knob.angle` | 旋钮起止角，默认 [-135, 135] |

## 6. 默认皮肤 / Default skin

App 内置一套默认皮肤（`assets/skins/default.mkxs`），所有未指定样式回落于它；导入的皮肤不能覆盖或删除它。

## 7. 安全 / Safety

- 渲染只用 App 自带的解码器（ImageDecoder / MediaCodec），不加载包内任何代码。
- 皮肤只能绑定上面列出的参数与动作，不能发起网络请求、读写其它文件或访问权限。
- 文字内容按普通文本显示，不解析 HTML / Markdown。
