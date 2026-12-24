import json, math
P=json.load(open('paths.json'))
T=1000  # ms total
def fosi(t):  # cubic-bezier(0.4,0,0.2,1)
    lo,hi=0.0,1.0
    for _ in range(40):
        m=(lo+hi)/2; x=3*(1-m)**2*m*0.4+3*(1-m)*m*m*0.2+m**3
        if x<t: lo=m
        else: hi=m
    m=(lo+hi)/2; return 3*(1-m)*m*m*1+m**3
def decel(t): return 1-(1-t)**2
def accel(t): return t*t
def overshoot(t,T=2.0):
    t-=1; return t*t*((T+1)*t+T)+1
INTERP={'fosi':fosi,'decel':decel,'accel':accel,'over':overshoot,'lin':lambda t:t}
AND={'fosi':'@android:interpolator/fast_out_slow_in','decel':'@android:interpolator/decelerate_quad','accel':'@android:interpolator/accelerate_quad','over':'@android:anim/overshoot_interpolator','lin':'@android:interpolator/linear'}
# Animations: (target, prop, start, dur, from, to, interp)
A=[]
def an(tg,prop,s,d,f,t,i='fosi'): A.append((tg,prop,s,d,f,t,i))
# background
an('bgg','scaleX',0,380,0.88,1,'decel'); an('bgg','scaleY',0,380,0.88,1,'decel')
an('bg','fillAlpha',0,160,0,1,'lin')
an('glow','fillAlpha',80,520,0,1,'fosi')
# outline drawing
for k,s in [('st_w0',110),('st_mi',170),('st_w1',150)]:
    an(k,'trimPathEnd',s,470,0,1,'fosi'); an(k,'trimPathOffset',s,470,1,0.5,'fosi')
    an(k,'strokeAlpha',640,200,1,0,'accel')
# fills
an('clip','top',440,340,712,452,'fosi')  # fill wipe: clip rect top edge rises from base to hat top
# eyes open
an('eyesg','scaleY',640,260,0,1,'over')
# grille lines
an('ln','scaleX',690,240,0,1,'fosi'); an('lnp','fillAlpha',690,120,0,1,'lin')
# sound waves sweep out
for side,sg in [('L',-1),('R',1)]:
    an('arc'+side,'translateX',700,300,-sg*70,0,'decel'); an('arcp'+side,'fillAlpha',700,180,0,1,'lin')
    an('rip'+side,'translateX',760,240,0,sg*80,'decel'); an('ripp'+side,'fillAlpha',760,240,0.9,0,'accel')
    an('rip'+side,'scaleY',760,240,1,1.25,'decel')
# initial values for props
INIT={}
for tg,prop,s,d,f,t,i in sorted(A,key=lambda a:a[2],reverse=True):
    INIT[(tg,prop)]=f
FINAL={}
for tg,prop,s,d,f,t,i in sorted(A,key=lambda a:a[2]+a[3]):
    FINAL[(tg,prop)]=t
XMLV={('rippL','fillAlpha'):0,('rippR','fillAlpha'):0}
for side in 'LR':
    XMLV[('ripp'+side,'fillAlpha')]=0
def xmlval(tg,prop):
    if (tg,prop) in XMLV: return XMLV[(tg,prop)]
    rel=sorted([a for a in A if a[0]==tg and a[1]==prop],key=lambda a:a[2]); return rel[0][4]
def val(tg,prop,ms,default):
    v=None; cur=None
    rel=[a for a in A if a[0]==tg and a[1]==prop]
    if not rel: return default
    rel.sort(key=lambda a:a[2])
    v=xmlval(tg,prop)
    for _,_,s,d,f,t,i in rel:
        if ms<s: break
        if ms>=s+d: v=t
        else: v=f+(t-f)*INTERP[i]((ms-s)/d)
    return v
