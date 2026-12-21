# MicMask 皮肤包规范 `.mkxs`（v1）/ MicMask skin package spec `.mkxs` (v1)

> 状态：**v1 定稿，已实现**（2.1.4-alpha.15 起，feat/kx-rack）。用于「kX 机架」悬浮调音台的紧凑态与展开机架页。
> Status: **v1 final, implemented** (since 2.1.4-alpha.15, feat/kx-rack). Skins style the kX rack floating mixer (compact view and expanded rack page).
>
> 实现位置 / Implementation：校验与模型 `app/src/main/kotlin/com/taocrypt/micmask/skin/SkinPackage.kt`、`SkinMedia.kt`、`SkinModel.kt`、`SkinJson.kt`（纯 Kotlin，单测 `SkinPackageTest`）；
> 渲染 `SkinView.kt`、`SkinAnim.kt`、`SkinVideo.kt`；存储 `SkinStore.kt`；悬浮窗 `KxMixerService.kt`。内置默认皮肤由 `tools/skin/make_default_skin.py` 生成。

扩展名一律为 `.mkxs`（MicMask kX Skin）。
导入筛选 MIME：`application/zip`、`application/x-zip-compressed`、`application/octet-stream`、`*/*`（系统多半不认识 `.mkxs`）；
分享 / 导出：MIME `application/zip`，文件名保持 `.mkxs`。
The extension is always `.mkxs`. Import pickers accept `application/zip`, `application/x-zip-compressed`, `application/octet-stream` and `*/*`;
sharing uses MIME `application/zip` while keeping the `.mkxs` file name.

## 1. 包结构 / Package layout

`.mkxs` 是普通 zip（只支持 Stored / Deflate；不支持加密、分卷、ZIP64）。根目录只允许：
A `.mkxs` is a plain zip (Stored / Deflate only; no encryption, split archives or ZIP64). Only these are allowed:

```
manifest.json        必需 / required
layout/*.json        布局与样式（compact.json 必需；rack.json、styles.json 可选）/ layouts and styles
img/*                PNG / APNG（.png .apng）、JPEG（.jpg .jpeg）、WebP（含动态）、GIF
font/*               TTF / OTF（单字体；不收 .ttc / WOFF）
video/*              MP4（只取视频轨）
```

目录条目会被忽略；其他任何文件都会让整包被拒收。Directory entries are ignored; any other file rejects the whole package.

**禁止脚本 / No scripts**：`.js .mjs .html .htm .xhtml .svg .dex .so .jar .apk .class .kt .kts .lua .py .sh .bat .cmd .exe .dll .wasm .php .jsp`
等可执行或可带脚本的内容一律拒收（另有上面的白名单兜底）。JSON 里没有任何表达式求值；文字按纯文本显示，不解析 HTML / Markdown。
Executable or script-capable content is rejected (on top of the whitelist above). JSON is never evaluated; text is drawn as plain text.

## 2. 导入校验 / Import validation

先读 zip 中央目录，按声明值在解压前拒收；解压时再按声明大小封顶并核对 CRC。任何一项不过就**整包拒收**并给出原因，不部分导入。
The central directory is checked before anything is inflated; inflation is capped at the declared size and CRC-checked. Any failure rejects the **whole** package with a reason.

| 项 / Check | 上限 / Limit |
|---|---|
| 包大小 / package size | 32 MiB |
| 条目数 / entries | 512 |
| 单文件解压后 / per file (uncompressed) | 16 MiB；JSON 512 KiB；字体 4 MiB |
| 解压总大小 / total uncompressed | 64 MiB |
| 压缩比 / compression ratio | 解压后 > 64 KiB 的条目，压缩比 > 100 拒收（防 zip 炸弹）/ entries > 64 KiB with ratio > 100 are rejected |
| 路径 / paths | 相对路径，字符只能是 `[A-Za-z0-9._/-]`，≤ 160 字符、≤ 4 段；拒绝 `..`、`.`、空段、`/` 开头、反斜杠、符号链接、重复名（不区分大小写）、本地头与目录不一致 |
| 图片 / images | 文件头须与扩展名一致；宽高 ≤ 2048 × 2048；动图（GIF / 动态 WebP / APNG）≤ 300 帧 |
| 视频 / video | MP4，须有视频轨；分辨率 ≤ 1080p（长边 ≤ 1920、短边 ≤ 1080，横竖屏均可）；时长 ≤ 30 s；音轨忽略 |
| 字体 / fonts | 每个 ≤ 4 MiB，最多 4 个；须为 TrueType / OpenType 文件头 |
| JSON | UTF-8；≤ 512 KiB / 个；嵌套 ≤ 32 层 |

同一 `id` 的皮肤再次导入会替换旧的；不能使用内置默认皮肤的 id `micmask.default`。
Re-importing a skin with the same `id` replaces it; the built-in id `micmask.default` is reserved.

## 3. manifest.json

```json
{
  "format": 1,
  "id": "com.example.darkwood",
  "name": "Darkwood",
  "version": "1.0.0",
  "author": "someone",
  "layouts": { "compact": "layout/compact.json", "rack": "layout/rack.json" },
  "styles": "layout/styles.json",
  "fonts": { "title": "font/Title.otf" },
  "maxFps": 30
}
```

| 键 / Key | 说明 / Meaning |
|---|---|
| `format` | 必须为 `1` / must be `1` |
| `id` | `[A-Za-z0-9._-]{1,64}` |
| `name` | 1–64 字符 / chars |
| `layouts` | `compact` 必需，`rack` 可选（缺省用内置默认皮肤的机架页）；路径须在 `layout/` 下 / `compact` required, `rack` optional (falls back to the built-in rack page) |
| `styles` | 可选，样式文件（`layout/` 下）/ optional style file under `layout/` |
| `fonts` | 字体名 → `font/` 下的文件；样式里用字体名引用 / font name → file under `font/` |
| `maxFps` | 动图 / 视频的帧率上限，1–60，默认 30 / frame-rate cap for animations and video, 1–60, default 30 |

## 4. 布局 / Layout

```json
{
  "size": [300, 168],
  "background": { "image": "img/bg.webp", "fit": "cover", "class": "panel", "style": { "radius": 14 } },
  "controls": [
    { "id": "master", "type": "toggle", "rect": [12, 12, 44, 26], "bind": { "action": "kx.on" } },
    { "id": "k0", "type": "knob", "rect": [12, 48, 56, 56], "bind": { "param": "kx:main=0" }, "class": "knobBig" },
    { "id": "n0", "type": "label", "rect": [6, 106, 68, 16], "bind": { "param": "kx:main=0", "value": "param.name" } },
    { "id": "vu", "type": "meter", "rect": [282, 48, 8, 72], "bind": { "meter": "out" } }
  ],
  "list": { "rect": [8, 44, 304, 388], "rowHeight": 40, "title": "rowTitle", "slider": "rowSlider", "toggle": "rowToggle", "label": "rowLabel" }
}
```

- 坐标单位 dp，原点左上；`size` 每边 48–2048；按容器宽度等比缩放。Units are dp from the top-left; `size` is 48–2048 per side; scaled to the container width.
- `rect` = `[x, y, 宽 w, 高 h]`。最多 256 个控件；`id` 为 `[A-Za-z0-9_-]{1,40}`，同一布局内不重复。Up to 256 controls; ids are unique.
- `background`：`image`（图片，可九宫格）或 `video`（`video/` 下的 MP4）；`fit` = `cover` | `contain` | `stretch`；颜色 / 渐变 / 圆角 / 描边写在 `style` / `class`。
- `list`（只在 `rack` 布局里有意义）：逐插件参数列表的区域与行高（24–200），四种行各用一个样式类：插件标题行（带运行 / 旁路开关）、参数滑块、开关、参数名。列表竖向滑动滚动、横向拖动调参数。
  `list` (rack layout only) is the per-plugin parameter list: title rows (with run/bypass switch), slider rows, switch rows and labels each take a style class. Vertical drag scrolls, horizontal drag adjusts.

### 控件类型 / Control types

| 类型 / Type | 绑定要求 / Binding | 说明 / Notes |
|---|---|---|
| `knob` | `param` | 上下拖动调值（左右微调）；起止角 `knobAngle` / drag vertically |
| `slider` | `param` | 宽 ≥ 高为横向，否则竖向；点按 / 拖动到位置 / horizontal if w ≥ h |
| `button` | `action` | 按下态 `states.pressed` / pressed state |
| `toggle` | `action` 或 `param` | `states.on` / `states.off`，或轨道 + 滑块 / on/off images or track + thumb |
| `meter` | `meter` | 高 ≥ 宽为竖向 / vertical if h ≥ w |
| `xy` | `x` 与 `y`（或 `param` + `y`） | 二维拖动，同时改两个参数 / two parameters at once |
| `label` | 可选 `value` / `text` | 固定文字或显示绑定内容 / fixed text or a bound value |
| `image` | — | 只显示图片（`style.image` 或 `states.normal`）/ image only |

### 绑定 / Bindings（`bind`）

- `param` / `x` / `y`：`kx:slot=<插件 id>:p=<参数下标>`（某套机架里固定的插件，id 即 .kx 里的 `pgm_N`），
  或 `kx:main=<n>`（第 n 个「主参数」：App 从当前机架里按名字优先级挑出的输出 / 增益 / 湿声 / 混响电平 / 电平 / 音高 / 阈值等，适合不针对某套机架的通用皮肤）。
  `kx:slot=<pgm>:p=<index>` targets a fixed plugin of a rack; `kx:main=<n>` is the n-th "main parameter" picked by the app (output / gain / wet / level …), for rack-agnostic skins.
- `action`：`kx.on`（总开关）、`kx.prev` / `kx.next`（上 / 下一套机架）、`mixer.collapse`（收成小球）、`mixer.expand`（紧凑态）、`mixer.rack`（紧凑态 ↔ 机架页）、`mixer.lock`（锁定 / 解锁位置）、`mixer.app`（打开 App）。
- `meter`：`in` / `out`（kX 级输入 / 输出峰值，-60…0 dBFS）、`kx.load`（kX 级负载，上一块耗时 / 10 ms）、`kx.gain`（机架总增益估计，-24…+24 dB）。
- `value`（label）：`rack.name`、`param.name`、`param.value`（配合 `param`）、`kx.gain`、`kx.state`（运行状态 / 增益过高提示）。

皮肤只能使用上面这些绑定，不能发起网络请求、读写其他文件或申请权限。Skins can use only these bindings — no network, no file access, no permissions.

### 内置文字 / Built-in text tokens

`text` 以 `@` 开头时显示 App 自带的已翻译文字 / A `text` starting with `@` shows a translated built-in string：
`@lock`（锁定位置 / 已锁定）、`@rack`（☰）、`@collapse`（–）、`@compact`（收起）、`@app`（打开 App）。其他文字原样显示（≤ 64 字符）。

## 5. 样式 / Styles

样式写在控件 / 背景的 `style` 里，或写成 `styles.json` 里可复用的样式类：

```json
{
  "types":   { "knob": { "fillColor": "#FF9F0A", "trackWidth": 5 } },
  "classes": { "knobBig": { "thumb": "img/cap.png", "track": "img/ring.png" }, "pill": { "radius": 13 } }
}
```

合并顺序（后者覆盖前者）/ Merge order (later wins)：
**内置默认皮肤的 `types[类型]` → 本皮肤的 `types[类型]` → `class`（空格分隔或数组，按顺序）→ 控件的 `style`**。未指定的属性回落内置默认皮肤，再回落 App 内置值。
**built-in default `types[type]` → this skin's `types[type]` → classes in order → inline `style`**. Unspecified properties fall back to the built-in default skin.
类名 `[A-Za-z0-9_-]{1,40}`，最多 256 个；`types` 的键是控件类型或 `background` / `list`。

| 属性 / Property | 值 / Value | 说明 / Meaning |
|---|---|---|
| `track` `thumb` `fill` `ticks` `image` | 图片路径或 `{ "image": "img/x.png", "slice": [l, t, r, b] }` | 轨道 / 滑块帽（旋钮帽，随值旋转）/ 填充（按值裁切）/ 刻度 / 图片；`slice` 为九宫格（像素）|
| `states` | `{ "normal", "pressed", "on", "off", "disabled": 图片 }` | 多状态图 / state images（`disabled` 为保留状态，当前不会出现 / reserved） |
| `color` `gradient` | `#RRGGBB` / `#RRGGBBAA`；`{ "type": "linear\|radial\|sweep", "colors": [2–8 个], "angle": 90 }` | 底色 / 渐变 |
| `trackColor` `fillColor` `thumbColor` `tickColor` `textColor` | 颜色 | 未换图时的各部分颜色 / part colors when no image |
| `trackWidth` `thumbSize` `tickCount` | dp / dp / 0–64 | 轨道粗细、滑块帽直径、刻度数 |
| `radius` `stroke` `shadow` | dp；`{ "width", "color" }`；`{ "dx", "dy", "blur", "color" }` | 圆角、描边、阴影 |
| `font` `fontSize` `fontWeight` `align` | manifest 字体名；4–96（与布局同比缩放 / scaled with the layout）；100–900 / `bold` / `normal`；`left` / `center` / `right` | 文字 |
| `size` `hitbox` | `[w, h]`（视觉尺寸，居中于 rect）；`[l, t, r, b]` 或一个数（热区向外扩展 dp，0–64）| 热区最终不小于 40 dp / hit area is never below 40 dp |
| `anim` | 0–1000 ms | 值变化 / 开关动画时长 / animation duration |
| `knobAngle` | `[起, 止]`，默认 `[-135, 135]` | 旋钮角度范围 |
| `opacity` | 0–1 | 整体不透明度 |

颜色写成 `#RRGGBBAA` 时末两位是透明度。值超出范围、颜色格式不对、引用了包里不存在的图片 / 字体 / 样式类，都会整包拒收。
Out-of-range values, malformed colors or references to missing images / fonts / classes reject the package.

## 6. 动态内容与功耗 / Animation and power

- GIF、动态 WebP 用系统 `AnimatedImageDrawable`（Android 9+；更老系统只显示首帧），APNG 由 App 逐帧拼成 PNG 交给系统解码再按 dispose / blend 合成；MP4 用 `MediaExtractor` **只选视频轨**、`MediaCodec` 解到画面，无声循环。
- 所有动画、视频按 `maxFps` 限帧（多出的帧直接丢弃）。
- 设置「**低功耗：动态背景改静态首帧**」打开时，动图与视频只解、只画第一帧。
- 悬浮调音台收成小球、熄屏或关闭时暂停所有动画与视频解码，并停止电平轮询。
- GIF / animated WebP use the system decoder (Android 9+, first frame only below that); APNG frames are assembled by the app and decoded by the system; MP4 selects **only the video track** and loops silently.
  Everything is capped at `maxFps`. The "Low power: show first frame of animated backgrounds" setting decodes first frames only. Animations, video and meter polling pause while the mixer is collapsed, the screen is off, or it is closed.

## 7. 内置默认皮肤 / Built-in default skin

`app/src/main/assets/skins/default.mkxs`（id `micmask.default`，只含 JSON），由 `python3 tools/skin/make_default_skin.py` 生成（固定时间戳，结果可复现）。
它提供 `compact` / `rack` 两个布局和全部控件类型的 `types` 默认样式；所有导入皮肤未指定的样式都回落于它。它不能被覆盖或删除，也会走同一套导入校验（单测 `defaultSkinAssetIsValid`）。
Generated by the script above (reproducible). It provides both layouts and the per-type defaults every skin falls back to; it cannot be replaced or deleted and passes the same validation.

## 8. 安全 / Safety

- 渲染只用 App 自带 / 系统解码器（BitmapFactory、ImageDecoder、MediaCodec、Typeface），不加载、不执行包内任何代码。
- 图片 / 视频的尺寸、帧数、时长在交给系统解码器之前就从文件头读出并核对；播放视频前再按上限核对一次。
- 解出的文件只放在 App 私有目录 `files/skins/<id>/`；读文件时再核对规范化路径仍在该目录内。
- Rendering uses only system decoders; nothing in the package is loaded as code. Media dimensions, frame counts and duration are read from headers before any decoder sees the data.
  Files are extracted only into the app-private `files/skins/<id>/`, and every read re-checks that the canonical path stays inside it.
