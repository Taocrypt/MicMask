import numpy as np, cv2, potrace, json
from PIL import Image
im=np.array(Image.open(__import__('os').path.join(__import__('os').path.dirname(__file__),'../../app/src/main/res/drawable-nodpi/splash_icon.png')).convert('RGBA')).astype(int)
R,G,B,A=[im[...,i] for i in range(4)]
def lum(): return (R+G+B)/3
white=(R>200)&(G>200)&(B>200)&(abs(R-B)<25)&(A>200)
# remove gray arcs from white (sides)
xs=np.arange(im.shape[1])[None,:]
arcs=white&((xs<470)|(xs>680))
white=white&~arcs
pink=(R>200)&(G<205)&(B>170)&(R-G>35)
lav=(B>215)&(B-R>18)&(R>140)
bg=A>128
def fill_holes(m):
    m=m.astype(np.uint8)
    h,w=m.shape; ff=m.copy(); mask=np.zeros((h+2,w+2),np.uint8)
    cv2.floodFill(ff,mask,(0,0),1)
    return (m|(1-ff)).astype(bool)
def path(m,turd=4,alpha=1.0,origin=None):
    bmp=potrace.Bitmap(~np.asarray(m,bool))
    pl=bmp.trace(turdsize=turd,alphamax=alpha,opticurve=True,opttolerance=0.2)
    d=[]
    for c in pl:
        segs=list(c.segments); s=c.start_point
        if origin:
            ox,oy=origin
            k=min(range(len(segs)),key=lambda i:(segs[i].end_point.x-ox)**2+(segs[i].end_point.y-oy)**2)
            s=segs[k].end_point; segs=segs[k+1:]+segs[:k+1]
        d.append('M%.1f,%.1f'%(s.x,s.y))
        for seg in segs:
            if seg.is_corner:
                d.append('L%.1f,%.1fL%.1f,%.1f'%(seg.c.x,seg.c.y,seg.end_point.x,seg.end_point.y))
            else:
                d.append('C%.1f,%.1f %.1f,%.1f %.1f,%.1f'%(seg.c1.x,seg.c1.y,seg.c2.x,seg.c2.y,seg.end_point.x,seg.end_point.y))
        d.append('Z')
    return ''.join(d)
out={}
out['bg']=path(bg)
ws=fill_holes(white)
interior=ws&~white&~lav  # mask interior incl eyes
interior=cv2.morphologyEx(interior.astype(np.uint8),cv2.MORPH_OPEN,np.ones((3,3),np.uint8)).astype(bool)
# components of white silhouette
n,lab,st,_=cv2.connectedComponentsWithStats(ws.astype(np.uint8))
comps=[]
for i in range(1,n):
    if st[i,4]<200: continue
    comps.append((st[i,0],st[i,1],st[i,2],st[i,3],st[i,4],i))
print('white comps',comps)
for k,(x,y,w,h,a,i) in enumerate(sorted(comps,key=lambda c:c[1])):
    out['white%d'%k]=path(lab==i,origin=[(576,440),(576,720)][k])
# interior: largest component(s)
n2,lab2,st2,_=cv2.connectedComponentsWithStats(interior.astype(np.uint8))
print('interior comps',[tuple(s) for s in st2[1:] if s[4]>100])
big=max(range(1,n2),key=lambda i:st2[i,4]); out['maskin']=path(fill_holes(lab2==big),origin=(576,480))
n3,lab3,st3,_=cv2.connectedComponentsWithStats(pink.astype(np.uint8))
print('pink',[tuple(s) for s in st3[1:] if s[4]>100])
out['eyes']=[path(lab3==i) for i in range(1,n3) if st3[i,4]>100]
n4,lab4,st4,_=cv2.connectedComponentsWithStats(lav.astype(np.uint8))
print('lav',[tuple(s) for s in st4[1:] if s[4]>50])
out['lines']=[path(lab4==i) for i in range(1,n4) if st4[i,4]>50]
n5,lab5,st5,_=cv2.connectedComponentsWithStats(arcs.astype(np.uint8))
print('arcs',[tuple(s) for s in st5[1:] if s[4]>50])
out['arcs']=[path(lab5==i) for i in range(1,n5) if st5[i,4]>50]
json.dump(out,open('paths.json','w'))
print({k:(len(v) if isinstance(v,str) else [len(x) for x in v]) for k,v in out.items()})
