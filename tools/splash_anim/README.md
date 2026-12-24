# 启动页绘制动画生成脚本

从 `app/src/main/res/drawable-nodpi/splash_icon.png` 矢量化并生成 `app/src/main/res/drawable/splash_anim.xml`（AnimatedVectorDrawable，Android 12+ 启动页用）。换图标后按顺序重跑：

    pip install numpy opencv-python-headless potracer svgpathtools resvg-py pillow
    cd tools/splash_anim
    python3 trace.py     # 按颜色分层描边 → paths.json
    python3 rotate.py    # 把描线起点挪到帽顶 / 底座 / 面具中线
    python3 avd.py       # 写 splash_anim.xml
    python3 render.py    # 可选：渲染结束帧与原图比对，并出逐帧预览 sheet.png

时间轴在 model.py（毫秒，总长 1000），改动画只改这里再跑 avd.py。paths.json 是中间产物，不入库。
