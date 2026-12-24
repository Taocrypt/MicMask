import json, sys, io
from model import *
import resvg_py
from svgpathtools import parse_path
from PIL import Image
LEN={k:parse_path(P[k]).length() for k in ['white0','white1','maskin']}
SW=7
def frame_svg(ms, bgcol='#F7F7F7'):
    v=lambda tg,p,d: val(tg,p,ms,d)
    o=[f'<svg xmlns="http://www.w3.org/2000/svg" width="1152" height="1152" viewBox="0 0 1152 1152"><rect width="1152" height="1152" fill="{bgcol}"/>',
    '''<defs><linearGradient id="gb" gradientUnits="userSpaceOnUse" x1="230" y1="230" x2="921" y2="921"><stop offset="0" stop-color="#1C1937"/><stop offset="0.5" stop-color="#131025"/><stop offset="1" stop-color="#280E2A"/></linearGradient>
<radialGradient id="gg" gradientUnits="userSpaceOnUse" cx="566" cy="480" r="330"><stop offset="0" stop-color="#3A2A6A" stop-opacity="0.85"/><stop offset="0.45" stop-color="#3A2A6A" stop-opacity="0.42"/><stop offset="1" stop-color="#3A2A6A" stop-opacity="0"/></radialGradient>
<linearGradient id="gm" gradientUnits="userSpaceOnUse" x1="475" y1="494" x2="676" y2="552"><stop offset="0" stop-color="#231750"/><stop offset="1" stop-color="#360A60"/></linearGradient></defs>''']
    s=v('bgg','scaleX',1)
    o.append(f'<g transform="translate(575.5 575.5) scale({s}) translate(-575.5 -575.5)">')
    o.append(f'<path d="{P["bg"]}" fill="url(#gb)" fill-opacity="{v("bg","fillAlpha",1)}"/>')
    o.append(f'<path d="{P["bg"]}" fill="url(#gg)" fill-opacity="{v("glow","fillAlpha",1)}"/></g>')
    # arcs + ripples
    for idx,side in enumerate(['L','R']):
        d=P['arcs'][idx]
        tx=v('arc'+side,'translateX',0)
        o.append(f'<g transform="translate({tx} 0)"><path d="{d}" fill="#E1E0E6" fill-opacity="{v("arcp"+side,"fillAlpha",1)}"/></g>')
        rx=v('rip'+side,'translateX',0); sy=v('rip'+side,'scaleY',1); cx=440 if side=='L' else 711
        o.append(f'<g transform="translate({rx} 0) translate({cx} 576) scale({sy} {sy}) translate({-cx} -576)"><path d="{d}" fill="#E1E0E6" fill-opacity="{v("ripp"+side,"fillAlpha",0)}"/></g>')
    ct=v('clip','top',452)
    o.append(f'<clipPath id="cw"><rect x="400" y="{ct}" width="352" height="{max(712-ct,0.01)}"/></clipPath><g clip-path="url(#cw)">')
    o.append(f'<path d="{P["white1"]}" fill="#FFFFFF" fill-opacity="{v("w1","fillAlpha",1)}"/>')
    o.append(f'<path d="{P["white0"]}" fill="#FFFFFF" fill-opacity="{v("w0","fillAlpha",1)}"/>')
    o.append(f'<path d="{P["maskin"]}" fill="url(#gm)" fill-opacity="{v("mi","fillAlpha",1)}"/>')
    o.append('</g>')
    sy=v('eyesg','scaleY',1)
    o.append(f'<g transform="translate(0 522) scale(1 {sy}) translate(0 -522)">'+''.join(f'<path d="{e}" fill="#F9A8D4"/>' for e in P['eyes'])+'</g>')
    sx=v('ln','scaleX',1)
    o.append(f'<g transform="translate(541 0) scale({sx} 1) translate(-541 0)">'+''.join(f'<path d="{e}" fill="#C7D2FE" fill-opacity="{v("lnp","fillAlpha",1)}"/>' for e in P['lines'])+'</g>')
    for k,key in [('st_w0','white0'),('st_w1','white1'),('st_mi','maskin')]:
        L=LEN[key]; te=v(k,'trimPathEnd',1); a=v(k,'strokeAlpha',0)
        if a<=0.001 or te<=0.0005: continue
        h=te/2*L
        o.append(f'<path d="{P[key]}" fill="none" stroke="#FFFFFF" stroke-width="{SW}" stroke-linecap="round" stroke-linejoin="round" stroke-opacity="{a}" stroke-dasharray="{h:.2f} {max(L-2*h,0.01):.2f} {h:.2f} {L*3:.2f}"/>')
    o.append('</svg>'); return ''.join(o)
def png(ms,bg='#F7F7F7',size=576):
    b=bytes(resvg_py.svg_to_bytes(svg_string=frame_svg(ms,bg),width=size,height=size))
    return Image.open(io.BytesIO(b)).convert('RGB')
if __name__=='__main__':
    png(T).save('final.png'); 
    import numpy as np
    a=np.array(png(T,size=1152)).astype(int)
    from PIL import Image as I
    o=I.open(__import__('os').path.join(__import__('os').path.dirname(__file__),'../../app/src/main/res/drawable-nodpi/splash_icon.png')).convert('RGBA'); bg=I.new('RGBA',o.size,(247,247,247,255)); bg.alpha_composite(o); b=np.array(bg.convert('RGB')).astype(int)
    print('mean abs diff',abs(a-b).mean(), 'p99', np.percentile(abs(a-b).max(-1),99))
    for y in range(260,920,120): print(y,' '.join('%3d'%abs(a[y,x]-b[y,x]).max() for x in range(260,920,60)))
    sheet=I.new('RGB',(288*6,288*2))
    for i,ms in enumerate(range(0,1100,92)):
        if i>=12: break
        sheet.paste(png(ms,size=288),(288*(i%6),288*(i//6)))
    sheet.save('sheet.png')
