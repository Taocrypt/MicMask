import json
from model import *
def g(x): 
    return ('%.4f'%x).rstrip('0').rstrip('.') if isinstance(x,float) else str(x)
X=lambda tg,p: g(float(xmlval(tg,p)))
eyes=''.join(P['eyes']); lines=''.join(P['lines'])
def clipd(top): return f"M400,712 L752,712 L752,{top:g} L400,{top:g} Z"
V=f'''<?xml version="1.0" encoding="utf-8"?>
<!-- 启动页图标绘制动画（Android 12+，values-v31 的 Theme.MicMask.Starting 使用；更低版本仍用静态 splash_icon.png）。
     由 splash_icon.png 矢量化生成，结束帧与静态图标一致。约 1 s：底板浮现 → 白色描边从帽顶 / 底座向两侧勾出轮廓
     → 自下而上灌入填色 → 面具睁眼、话筒格栅展开 → 两侧声波向外扫出。 -->
<animated-vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt">
    <aapt:attr name="android:drawable">
        <vector
            android:width="288dp"
            android:height="288dp"
            android:viewportWidth="1152"
            android:viewportHeight="1152">
            <group android:name="bgg" android:pivotX="575.5" android:pivotY="575.5"
                android:scaleX="{X('bgg','scaleX')}" android:scaleY="{X('bgg','scaleY')}">
                <path android:name="bg" android:fillAlpha="{X('bg','fillAlpha')}"
                    android:pathData="{P['bg']}">
                    <aapt:attr name="android:fillColor">
                        <gradient android:type="linear" android:startX="230" android:startY="230" android:endX="921" android:endY="921">
                            <item android:offset="0" android:color="#FF1C1937" />
                            <item android:offset="0.5" android:color="#FF131025" />
                            <item android:offset="1" android:color="#FF280E2A" />
                        </gradient>
                    </aapt:attr>
                </path>
                <path android:name="glow" android:fillAlpha="{X('glow','fillAlpha')}"
                    android:pathData="{P['bg']}">
                    <aapt:attr name="android:fillColor">
                        <gradient android:type="radial" android:centerX="566" android:centerY="480" android:gradientRadius="330">
                            <item android:offset="0" android:color="#D93A2A6A" />
                            <item android:offset="0.45" android:color="#6B3A2A6A" />
                            <item android:offset="1" android:color="#003A2A6A" />
                        </gradient>
                    </aapt:attr>
                </path>
            </group>
'''
for idx,(side,cx) in enumerate([('L',440),('R',711)]):
    V+=f'''            <group android:name="arc{side}" android:translateX="{X('arc'+side,'translateX')}">
                <path android:name="arcp{side}" android:fillColor="#FFE1E0E6" android:fillAlpha="{X('arcp'+side,'fillAlpha')}"
                    android:pathData="{P['arcs'][idx]}" />
            </group>
            <group android:name="rip{side}" android:pivotX="{cx}" android:pivotY="576">
                <path android:name="ripp{side}" android:fillColor="#FFE1E0E6" android:fillAlpha="0"
                    android:pathData="{P['arcs'][idx]}" />
            </group>
'''
V+=f'''            <group android:name="fill">
                <clip-path android:name="clip" android:pathData="{clipd(712)}" />
                <path android:fillColor="#FFFFFFFF" android:pathData="{P['white1']}" />
                <path android:fillColor="#FFFFFFFF" android:pathData="{P['white0']}" />
                <path android:pathData="{P['maskin']}">
                    <aapt:attr name="android:fillColor">
                        <gradient android:type="linear" android:startX="475" android:startY="494" android:endX="676" android:endY="552">
                            <item android:offset="0" android:color="#FF231750" />
                            <item android:offset="1" android:color="#FF360A60" />
                        </gradient>
                    </aapt:attr>
                </path>
            </group>
            <group android:name="eyesg" android:pivotY="522" android:scaleY="0">
                <path android:fillColor="#FFF9A8D4" android:pathData="{eyes}" />
            </group>
            <group android:name="ln" android:pivotX="541" android:scaleX="0">
                <path android:name="lnp" android:fillColor="#FFC7D2FE" android:fillAlpha="0" android:pathData="{lines}" />
            </group>
'''
for k,key in [('st_w1','white1'),('st_w0','white0'),('st_mi','maskin')]:
    V+=f'''            <path android:name="{k}" android:strokeColor="#FFFFFFFF" android:strokeWidth="7"
                android:strokeLineCap="round" android:strokeLineJoin="round"
                android:trimPathEnd="0" android:trimPathOffset="1"
                android:pathData="{P[key]}" />
'''
V+='''        </vector>
    </aapt:attr>
'''
# targets
from collections import OrderedDict
tg=OrderedDict()
for a in A: tg.setdefault(a[0],[]).append(a)
for name,anims in tg.items():
    V+=f'''    <target android:name="{name}">
        <aapt:attr name="android:animation">
            <set>
'''
    for _,prop,s,d,f,t,i in anims:
        if name=='clip':
            V+=f'''                <objectAnimator android:propertyName="pathData" android:valueType="pathType"
                    android:valueFrom="{clipd(f)}" android:valueTo="{clipd(t)}"
                    android:startOffset="{s}" android:duration="{d}" android:interpolator="{AND[i]}" />
'''
        else:
            V+=f'''                <objectAnimator android:propertyName="{prop}" android:valueType="floatType"
                    android:valueFrom="{g(float(f))}" android:valueTo="{g(float(t))}"
                    android:startOffset="{s}" android:duration="{d}" android:interpolator="{AND[i]}" />
'''
    V+='''            </set>
        </aapt:attr>
    </target>
'''
V+='</animated-vector>\n'
open(__import__('os').path.join(__import__('os').path.dirname(__file__),'../../app/src/main/res/drawable/splash_anim.xml'),'w').write(V)
print(len(V))
