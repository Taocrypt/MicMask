#!/usr/bin/env python3
"""生成内置默认皮肤 app/src/main/assets/skins/default.mkxs（.mkxs 规范见 docs/skin-spec.md）。

默认皮肤只有 JSON（不带图片 / 字体），所有导入皮肤未指定的样式都回落到这里的 types。
输出固定时间戳、固定顺序，重复运行结果逐字节一致。用法：python3 tools/skin/make_default_skin.py
"""
import json, os, zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT = os.path.join(ROOT, 'app/src/main/assets/skins/default.mkxs')

ACCENT = '#3482FF'
manifest = {
    "format": 1, "id": "micmask.default", "name": "MicMask", "version": "1.0.0", "author": "MicMask",
    "layouts": {"compact": "layout/compact.json", "rack": "layout/rack.json"},
    "maxFps": 30, "styles": "layout/styles.json",
}
styles = {
    "types": {
        "background": {"color": "#1C1C1EE6", "radius": 14, "stroke": {"width": 1, "color": "#FFFFFF1A"}},
        "knob": {"trackColor": "#FFFFFF26", "fillColor": ACCENT, "thumbColor": "#FFFFFF", "trackWidth": 4, "thumbSize": 6,
                 "textColor": "#FFFFFFDD", "fontSize": 11, "knobAngle": [-135, 135], "anim": 120, "hitbox": [4, 4, 4, 4]},
        "slider": {"trackColor": "#FFFFFF26", "fillColor": ACCENT, "thumbColor": "#FFFFFF", "trackWidth": 4, "thumbSize": 14,
                   "radius": 2, "textColor": "#FFFFFFCC", "fontSize": 11, "anim": 80},
        "button": {"color": "#FFFFFF1F", "radius": 8, "textColor": "#FFFFFF", "fontSize": 13, "align": "center", "anim": 120},
        "toggle": {"trackColor": "#FFFFFF33", "fillColor": ACCENT, "thumbColor": "#FFFFFF", "radius": 13, "textColor": "#FFFFFF", "fontSize": 12, "anim": 160},
        "meter": {"trackColor": "#FFFFFF1A", "fillColor": "#34C759", "tickColor": "#FFFFFF33", "tickCount": 6, "radius": 3, "anim": 60},
        "xy": {"color": "#FFFFFF14", "radius": 10, "thumbColor": ACCENT, "thumbSize": 18, "tickColor": "#FFFFFF1F", "tickCount": 4},
        "label": {"textColor": "#FFFFFFCC", "fontSize": 12, "align": "left"},
        "image": {},
        "list": {"textColor": "#FFFFFFDD", "fontSize": 12, "trackColor": "#FFFFFF26", "fillColor": ACCENT, "thumbColor": "#FFFFFF",
                 "trackWidth": 3, "thumbSize": 12},
    },
    "classes": {
        "title": {"textColor": "#FFFFFF", "fontSize": 14, "fontWeight": 700},
        "dim": {"textColor": "#FFFFFF80", "fontSize": 10, "align": "center"},
        "icon": {"color": "#FFFFFF14", "fontSize": 15, "radius": 13},
        "rowTitle": {"textColor": "#FFFFFF", "fontSize": 13, "fontWeight": 700, "color": "#FFFFFF0F", "radius": 6},
        "rowLabel": {"textColor": "#FFFFFFB3", "fontSize": 12},
        "rowSlider": {"trackColor": "#FFFFFF26", "fillColor": ACCENT, "thumbColor": "#FFFFFF", "trackWidth": 3, "thumbSize": 12, "textColor": "#FFFFFFCC", "fontSize": 11},
        "rowToggle": {"trackColor": "#FFFFFF33", "fillColor": ACCENT, "thumbColor": "#FFFFFF", "radius": 10},
    },
}
W = 300
compact = {
    "size": [W, 168],
    "background": {},
    "controls": [
        {"id": "master", "type": "toggle", "rect": [12, 12, 44, 26], "bind": {"action": "kx.on"}},
        {"id": "prev", "type": "button", "rect": [62, 12, 26, 26], "text": "‹", "class": "icon", "bind": {"action": "kx.prev"}},
        {"id": "name", "type": "label", "rect": [92, 12, 112, 26], "class": "title", "bind": {"value": "rack.name"}, "style": {"align": "center"}},
        {"id": "next", "type": "button", "rect": [208, 12, 26, 26], "text": "›", "class": "icon", "bind": {"action": "kx.next"}},
        {"id": "rack", "type": "button", "rect": [240, 12, 26, 26], "text": "@rack", "class": "icon", "bind": {"action": "mixer.rack"}},
        {"id": "hide", "type": "button", "rect": [270, 12, 22, 26], "text": "@collapse", "class": "icon", "bind": {"action": "mixer.collapse"}},
    ] + [
        c for i in range(4) for c in (
            {"id": f"k{i}", "type": "knob", "rect": [12 + i * 66, 48, 56, 56], "bind": {"param": f"kx:main={i}"}},
            {"id": f"n{i}", "type": "label", "rect": [6 + i * 66, 106, 68, 16], "class": "dim", "bind": {"param": f"kx:main={i}", "value": "param.name"}},
        )
    ] + [
        {"id": "vu", "type": "meter", "rect": [282, 48, 8, 72], "bind": {"meter": "out"}},
        {"id": "state", "type": "label", "rect": [12, 132, 200, 22], "class": "dim", "bind": {"value": "kx.state"}, "style": {"align": "left"}},
        {"id": "lock", "type": "button", "rect": [222, 132, 66, 24], "text": "@lock", "bind": {"action": "mixer.lock"}, "style": {"fontSize": 11}},
    ],
}
rack = {
    "size": [320, 440],
    "background": {},
    "controls": [
        {"id": "master", "type": "toggle", "rect": [12, 10, 44, 26], "bind": {"action": "kx.on"}},
        {"id": "name", "type": "label", "rect": [62, 10, 132, 26], "class": "title", "bind": {"value": "rack.name"}},
        {"id": "back", "type": "button", "rect": [198, 10, 52, 26], "text": "@compact", "bind": {"action": "mixer.rack"}, "style": {"fontSize": 11}},
        {"id": "lock", "type": "button", "rect": [254, 10, 54, 26], "text": "@lock", "bind": {"action": "mixer.lock"}, "style": {"fontSize": 11}},
    ],
    "list": {"rect": [8, 44, 304, 388], "rowHeight": 40, "title": "rowTitle", "slider": "rowSlider", "toggle": "rowToggle", "label": "rowLabel"},
}

files = [
    ('manifest.json', manifest), ('layout/styles.json', styles), ('layout/compact.json', compact), ('layout/rack.json', rack),
]
os.makedirs(os.path.dirname(OUT), exist_ok=True)
with zipfile.ZipFile(OUT, 'w', zipfile.ZIP_DEFLATED) as z:
    for name, obj in files:
        zi = zipfile.ZipInfo(name, date_time=(2026, 12, 21, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        z.writestr(zi, json.dumps(obj, ensure_ascii=False, indent=1) + '\n')
print(OUT, os.path.getsize(OUT))
