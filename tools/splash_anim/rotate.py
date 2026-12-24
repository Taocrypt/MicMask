import json
from svgpathtools import parse_path, Path
P=json.load(open('paths.json'))
def rot(d,ox,oy):
    p=parse_path(d); z=complex(ox,oy)
    best=None
    for i,seg in enumerate(p):
        for j in range(201):
            t=j/200; dd=abs(seg.point(t)-z)
            if best is None or dd<best[0]: best=(dd,i,t)
    _,i,t=best
    seg=p[i]
    if 0.001<t<0.999:
        a,b=seg.split(t); segs=[b]+list(p[i+1:])+list(p[:i])+[a]
    else:
        k=i+1 if t>=0.999 else i
        segs=list(p[k:])+list(p[:k])
    f=lambda c:'%.1f,%.1f'%(c.real,c.imag)
    out=['M'+f(segs[0].start)]
    for sg in segs:
        if type(sg).__name__=='Line': out.append('L'+f(sg.end))
        else: out.append('C'+f(sg.control1)+' '+f(sg.control2)+' '+f(sg.end))
    return ''.join(out)+'Z'
P['white0']=rot(P['white0'],576,455)
P['maskin']=rot(P['maskin'],576,505)
P['white1']=rot(P['white1'],576,710)
json.dump(P,open('paths.json','w'))
for k in ['white0','white1','maskin']: print(k,P[k][:60])
