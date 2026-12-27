// A single, silent, interruptible demonstration. Only gesture frames use rAF.
// Pauses between actions have no render loop, and the tour never synthesises DOM clicks.
export function createTour({screen,body,finger,play,activate,changeValue,collapse,resetDemo,refresh,lite}) {
  const tap = (action,hold=950) => ({type:'tap',action,ms:270,hold});
  const drag = (param,value,ms,hold=1200) => ({type:'drag',param,value,ms,hold});
  const swipe = (to,hold=450) => ({type:'swipe',to,ms:680,hold});
  const moves = [
    drag('semis',12,1080,1480),
    tap('run',640), tap('mode:2'), tap('scene:1',760), tap('run',1150),
    swipe(224), drag('den',24,960), swipe(0,1080),
    tap('page:1',1350), tap('switch:receive',1800),
    tap('page:0',850), tap('run',650), tap('mode:0',750),
    drag('semis',6,850,520), tap('run',1100)
  ];
  const total=moves.reduce((n,m)=>n+m.ms+m.hold,0);
  const smooth=t=>t*t*t*(10+t*(6*t-15));
  let status='idle', index=0, elapsed=0, timer=0, frame=0, phase='wait';
  let lastTime,remaining,contact,point,part,currentMove,adjustment,stepIndex=-1;
  function clear() {
    cancelAnimationFrame(frame);
    clearTimeout(timer);
  }
  function release() {
    finger.style.opacity=0;
    contact?.classList.remove('mm-touching');
    contact=null;
  }
  function stop() {
    clear();
    release();
    status='idle';
    adjustment=null;
    stepIndex=-1;
    refresh();
  }
  function pause() {
    if(status!=='playing')return;
    if(phase==='wait')remaining=Math.max(0,remaining-(performance.now()-lastTime));
    clear();
    status='paused';
    refresh();
  }
  function wait(ms) {
    phase='wait';
    remaining=ms;
    lastTime=performance.now();
    timer=setTimeout(begin,ms);
  }
  function start({initialView=false}={}) {
    if(status==='paused') {
      status='playing';
      lastTime=performance.now();
      if(phase==='wait')wait(remaining);
      else frame=requestAnimationFrame(draw);
    } else {
      clear();
      // Auto-play only runs on the untouched preview. Reuse its rendered controls.
      if(!initialView)resetDemo();
      status='playing';
      index=elapsed=0;
      adjustment=null;
      stepIndex=-1;
      play.style.setProperty('--elapsed','0');
      wait(540);
    }
    refresh();
  }
  function locate(m) {
    return m.action?screen.querySelector('[data-action="'+m.action+'"]'):
      m.param?body.querySelector('[data-param="'+m.param+'"]'):body;
  }
  function settle(m,el) {
    if(m.type==='swipe') {
      body.scrollTop=m.to;
      collapse();
    } else if(m.type==='drag')changeValue(el,m.value);
    else if(!el.disabled)activate(el);
  }
  // In a short dialog a control can be behind the title or the dock.
  // Center it in the usable space; never seek past the end of the list.
  function scrollFor(el) {
    if(el===body||!body.contains(el))return body.scrollTop;
    const b=body.getBoundingClientRect(), rect=el.getBoundingClientRect();
    const scale=b.width/body.offsetWidth;
    if(rect.top>=b.top+76*scale && rect.bottom<=b.bottom-56*scale)return body.scrollTop;
    const center=body.scrollTop+(rect.top+rect.bottom-b.top-b.bottom)/(2*scale);
    return Math.max(0,Math.min(center,body.scrollHeight-body.clientHeight));
  }
  // Reduced motion is a manually advanced sequence of still states.
  function step() {
    clear();
    release();
    if(stepIndex<0 || stepIndex>=moves.length) {
      resetDemo();
      stepIndex=0;
    }
    const m=moves[stepIndex++], el=locate(m);
    if(!el)return stop();
    body.scrollTop=scrollFor(el);
    settle(m,el);
    status='stepped';
    refresh();
  }
  function begin() {
    if(status!=='playing')return;
    if(index===moves.length) {
      status='ended';
      refresh();
      return;
    }
    let m=moves[index],el=locate(m);
    if(!el)return stop();
    if(m.type==='swipe' && m.to>0 && moves[index+1]?.param) {
      // A short screen needs a longer flick to reach the first knob.
      const dest=locate(moves[index+1]);
      if(dest)m={...m,to:Math.max(m.to,scrollFor(dest))};
    }
    const to=scrollFor(el);
    if(Math.abs(to-body.scrollTop)>2) {
      // Scroll into view first, then measure again when the finger comes down.
      m=adjustment={...swipe(to,220),ms:Math.min(640,300+Math.abs(to-body.scrollTop))};
      el=body;
    }
    contact=el;
    const origin=screen.getBoundingClientRect(), scale=origin.width/screen.offsetWidth;
    const target=el.querySelector('.mm-flag') || (el.matches('.mm-knob')?el.firstElementChild:el);
    const r=target.getBoundingClientRect();
    point={x:(r.left+r.width/2-origin.left)/scale,y:(r.top+r.height/2-origin.top)/scale};
    if(m.type==='drag') {
      point.from=Number(el.value??el.getAttribute('aria-valuenow'));
      if(el.matches('input')) {
        const length=r.width/scale-28;
        point.x+=( (point.from-el.min)/(el.max-el.min)-.5 )*length;
        point.dx=(m.value-point.from)*length/(el.max-el.min);
        point.dy=0;
      } else {
        point.dy=(point.from-m.value)*3;
        point.dx=0;
      }
    } else if(m.type==='swipe') {
      point.from=body.scrollTop;
      point.reach=Math.min(1,body.clientHeight*.32/Math.max(1,Math.abs(m.to-point.from)));
      point.x=285;
      point.y=body.clientHeight*(m.to > point.from ? .66 : .32);
    } else contact.classList.add('mm-touching');
    phase='gesture';
    currentMove=m;
    part=0;
    lastTime=performance.now();
    frame=requestAnimationFrame(draw);
  }
  function draw(now) {
    if(status!=='playing')return;
    if(lite && now-lastTime<32){frame=requestAnimationFrame(draw);return}
    const m=currentMove;
    part+=Math.max(0,now-lastTime);
    lastTime=now;
    const t=Math.min(1,part/m.ms);
    let {x,y,from}=point;
    let pressure=Math.min(1,t*7,(1-t)*5);
    if(m.type==='drag') {
      // Brief contact, a small adjustment past the target, then release.
      const u=Math.max(0,Math.min(1,(t-.09)/.82));
      const a=u<.82?smooth(u/.82)*1.028:1+.028*(1-smooth((u-.82)/.18));
      changeValue(contact,from+(m.value-from)*a);
      x+=point.dx*a;
      y+=point.dy*a + Math.sin(u*Math.PI)*2.4;
    } else if(m.type==='swipe') {
      const u=Math.min(1,t*1.58);
      const d=(m.to-from)*(1-Math.pow(1-t,3));
      body.scrollTop=from+d;
      y-=d*point.reach;
      x-=u*9;
      pressure=Math.min(pressure,1-u*u*u);
    }
    finger.style.transform='translate('+(x-19)+'px,'+(y-19)+'px) scale('+(.78+pressure*.22)+')';
    finger.style.opacity=pressure;
    if(!adjustment)play.style.setProperty('--elapsed',(elapsed+t*m.ms)/total);
    if(t<1)frame=requestAnimationFrame(draw);
    else {
      const el=contact;
      release();
      settle(m,el);
      if(adjustment) {
        adjustment=null;
        wait(m.hold);
        return;
      }
      index++;
      elapsed+=m.ms+m.hold;
      play.style.setProperty('--elapsed',elapsed/total);
      wait(m.hold);
    }
  }
  return {start,stop,pause,step,
    get ended(){return status==='ended'},
    get paused(){return status==='paused'},
    get playing(){return status==='playing'}
  };
}
