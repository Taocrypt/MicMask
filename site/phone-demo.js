// Interactive mock of MicMask 3.0.1. No microphone, files or audio engine.
import { createTour } from './phone-tour.js';

export async function mount(stage) {
  const phone = stage.querySelector('.phone');
  const isEnglish = () => document.documentElement.lang === 'en';
  const english = isEnglish() ? await import('./phone-en.js') : null;
  let locale = isEnglish() ? english : null;
  const tr = zh => locale ? locale.translate(zh) : zh;
  const reduce = matchMedia('(prefers-reduced-motion: reduce)');
  const lite = !!(navigator.connection?.saveData || navigator.hardwareConcurrency <= 4 ||
    navigator.deviceMemory <= 4 || matchMedia('(update: slow)').matches);
  const canZoom = matchMedia('(min-width:961px) and (hover:hover) and (pointer:fine)');
  const dialog = document.createElement('dialog');
  dialog.className = 'mm-zoom';
  dialog.setAttribute('data-nosnippet','');
  const player = document.createElement('div');
  player.className = 'mm-player' + (lite ? ' mm-lite' : '');
  player.setAttribute('data-nosnippet','');
  player.innerHTML = `<div class="mm-tools">
      <button class="mm-play" type="button"></button>
      <button class="mm-expand" type="button" aria-haspopup="dialog"></button>
    </div>
    <div class="mm-device">
      <i class="mm-key" aria-hidden="true"></i><i class="mm-key" aria-hidden="true"></i><i class="mm-key" aria-hidden="true"></i>
      <div class="mm-screen" role="group">
        <div class="mm-canvas">
          <div class="mm-status" aria-hidden="true">
            <b>10:30</b>
            <svg viewBox="0 0 54 12" fill="currentColor">
              <path d="M0 11V8h2v3zm3 0V6h2v5zm3 0V4h2v7zm3 0V1h2v10zM14 4Q21 -2 28 4L21 12Z"/>
              <rect x="32" y="1" width="19" height="10" rx="3" stroke="currentColor" fill="none"/>
              <rect x="33.5" y="2.5" width="14" height="7" rx="2"/><path d="M53 4v4" stroke="currentColor"/>
            </svg>
          </div>
          <div class="mm-title"></div>
          <div class="mm-scroll"></div>
          <div class="mm-dock" role="group"></div>
          <div class="mm-tap" aria-hidden="true"></div>
          <div class="mm-mark" aria-hidden="true">${tr('演示画面由网页代码重绘，可能与实际 App 有差异')}</div>
        </div>
      </div>
      <span class="mm-glass" aria-hidden="true"></span>
    </div>`;
  const viewport = player.querySelector('.mm-screen');
  const screen = player.querySelector('.mm-canvas');
  const body = player.querySelector('.mm-scroll');
  const dock = player.querySelector('.mm-dock');
  const play = player.querySelector('.mm-play');
  const enlarge = player.querySelector('.mm-expand');
  const finger = player.querySelector('.mm-tap');
  const glyphs = {
    play:'M7 4 20 12 7 20Z', pause:'M7 5v14M17 5v14',
    next:'M5 5 16 12 5 19ZM20 5v14',
    replay:'M4 10a8 8 0 1 1 1 7M4 4v6h6',
    zoom:'M4 9V4h5m6 0h5v5m0 6v5h-5m-6 0H4v-5',
    close:'M5 5l14 14M19 5 5 19'
  };
  function tool(name, zh, en) {
    return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="'+glyphs[name]+'"/></svg>' + (locale ? en : zh);
  }
  // Measure only the stationary slot. All controls and simulated contacts share
  // the same 404 dp coordinate system even when the phone tilts or opens.
  function fit(width,height) {
    if (!width || !height) return;
    const scale = width / 404;
    const appHeight = dialog.open ? height / scale : 874;
    screen.style.setProperty('--fit',scale);
    screen.style.setProperty('--app-height', appHeight+'px');
    screen.style.setProperty('--tap-half', Math.min(42,21/scale)+'px');
    player.style.setProperty('--corner',Math.min(width*.098,height*.1)+'px');
    player.style.setProperty('--edge',width*.017+'px');
    player.style.setProperty('--rim',width*.008+'px');
    player.style.setProperty('--case',width*.025+'px');
    if (stage.classList.contains('mm-closeup')) fitHover();
  }
  function fitHover() {
    const r = phone.getBoundingClientRect();
    const safeTop = document.querySelector('.nav').getBoundingClientRect().bottom + 17;
    const extra = Math.max(0,Math.min(r.height*.17,r.top-safeTop,innerHeight-r.height-safeTop-16));
    player.style.setProperty('--lift', -extra/2+'px');
    player.style.setProperty('--zoom', 1+extra/r.height);
  }

  const pages = ['变声', '传音', '语音', '设置'];
  const modes = ['AI 变声', '普通变声', '虚拟声卡'];
  const paths = {
    mic: 'M8 6a4 4 0 0 1 8 0v6a4 4 0 0 1-8 0zM5 10v2a7 7 0 0 0 14 0v-2M12 19v3m-3 0h6',
    link: 'M10 7l3-3a5 5 0 0 1 7 7l-3 3M14 17l-3 3a5 5 0 0 1-7-7l3-3M8 16l8-8',
    music: 'M8 18V6l13-3v13M8 10l13-3M8 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0M21 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
    settings: 'M12 2l9 5v10l-9 5-9-5V7zM16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0',
    tune: 'M3 6h4m4 0h10M3 12h11m4 0h3M3 18h5m4 0h9M7 4h4v4H7zM14 10h4v4h-4zM8 16h4v4H8z',
    next: 'M9 5l7 7-7 7',
    select: 'M7 9l5-5 5 5M7 15l5 5 5-5',
    down: 'M5 9l7 7 7-7',
    download: 'M12 3v11m-4-4 4 4 4-4M3 13v7h18v-7',
    list: 'M3 5h18M3 12h18M3 19h18',
    refresh: 'M20 10a8 8 0 1 0-1 7M20 4v6h-6',
    grid: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z'
  };
  const icon = key => `<svg aria-hidden="true" class="mm-icon" viewBox="0 0 24 24"><path d="${paths[key]}"/></svg>`;
  const help = text => `<div class="mm-help">${text}</div>`;
  const section = (text, grid = false) => `<div class="mm-section">${text}${grid ? icon('grid') : ''}</div>`;
  const row = (left, right) => `<div class="mm-row">${left}${right}</div>`;
  const card = content => `<div class="mm-card">${content}</div>`;
  // The controls share local preview state. Device, file and network actions
  // end at the in-phone notice, without asking for browser permissions.
  const titleBar = screen.querySelector('.mm-title');
  const initial = { mode:0, page:0, live:0, sound:0, basic:1, scene:2, post:0, tier:0,
    pitch:5, semis:6, feat:3, synth:4, index:30, volume:100, denoise:true, recycle:true,
    floatSize:45, opacity:90, windowScale:85, auto:true, latency:true, pin:true, askRemote:true, silent:true, vp:true, capture:0, input:0, scope:0, voiceprint:0 };
  const state = {...initial};
  const expanded = new Map();
  const offsets = [0,0,0,0];
  const toast = document.createElement('div');
  toast.className = 'mm-toast';
  toast.setAttribute('role','status');
  screen.append(toast);
  let noticeTimer;
  function notice(text = '下载后体验完整功能') {
    toast.textContent = tr(text);
    toast.classList.add('shown');
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => toast.classList.remove('shown'), 2100);
  }

  const button = (text, action='download', cls='mm-tile', attrs='') =>
    `<button type="button" class="${cls}" data-action="${action}" ${attrs}>${text}</button>`;
  const tile = (text, cls='') => button(text,'download','mm-tile '+cls);
  const pref = (name, summary='') => button(`<span>${name}${help(summary)}</span>${icon('next')}`,'download','mm-pref');
  const toggle = (key,name,summary='') =>
    button(`<span>${name}${summary ? help(summary) : ''}</span><i class="mm-flag"></i>`,'switch:'+key,'mm-pref',
      `role="switch" aria-checked="${!!state[key]}"`);
  const select = (key,name,items,summary='') => `<label class="mm-pref">
    <span>${name}${summary ? help(summary) : ''}</span><span class="mm-value">${items[state[key] || 0]}${icon('select')}</span>
    <select aria-label="${name}" data-choice="${key}">${items.map((item,i)=>
      `<option value="${i}" ${i===(state[key] || 0)?'selected':''}>${item}</option>`).join('')}</select></label>`;
  const choice = (key, labels, cls='compact', actions='') => `<div class="mm-grid ${cls}">${labels.map((name,i)=>
    button(name,key+':'+i,'mm-tile'+(state[key]===i?' selected':''),`aria-pressed="${state[key]===i}"`)).join('')}${actions}</div>`;
  function segments(key,labels) {
    return `<div class="mm-segment" role="group" aria-label="${key==='mode'?'变声模式':'语音分类'}">${labels.map((name,i)=>
      button((key==='mode' && state.live===i?'<i class="mm-dot"></i>':'')+name,key+':'+i,'',`aria-pressed="${state[key]===i}"`)
    ).join('')}</div>`;
  }
  function presetHead(title) {
    return `<div class="mm-section">${title}${button(icon(state.list?'list':'grid')+(state.list?'列表':'网格'),'layout','mm-icon-button','aria-label="切换预设布局"')}</div>`;
  }
  function fold(key,name,content,initial=false,summary='',module=false) {
    const open = expanded.get(key) ?? initial;
    const heading = button(`<b>${name}</b><span class="mm-fold-summary">${summary}</span><span class="mm-fold-word"></span>${icon('down')}`,
      'fold:'+key,'mm-fold-title',`aria-expanded="${open}" aria-controls="mm-panel-${key}"`);
    const control = module ? button('<i class="mm-flag"></i>','switch:'+key,'mm-module-switch',
      `role="switch" aria-label="${name}" aria-checked="${!!state[key]}"`) : '';
    return `<div class="mm-fold ${module?'mm-card mm-module':''}" data-panel="${key}">
      <div class="mm-fold-head">${heading}${control}</div>
      <div class="mm-panel" id="mm-panel-${key}" ${open?'':'inert'}><div>${content}</div></div></div>`;
  }
  const signed = v => (v>0?'+':'')+v;
  function display(key,value,unit) {
    if ((key==='gate'||key==='basicGate') && value===-80 || key==='hp' && value===20) return '关';
    if (key==='hum') return ['关','50 Hz','60 Hz'][value];
    if (key==='index') return (value/100).toFixed(2);
    if (unit==='off') return value || '关';
    return (unit==='dB'||unit==='半音'?signed(value):value)+(unit==='%'?'%':unit?' '+unit:'');
  }
  function range(key,name,min,max,unit='',step=1,kind='slider',reset=0) {
    const v=state[key] ?? reset;
    const attrs=`data-param="${key}" data-unit="${unit}" data-reset="${reset}" aria-label="${name}"`;
    const output=`<output>${display(key,v,unit)}</output>`;
    const ratio=(v-min)/(max-min);
    const style=`style="--level:${100*ratio}%;--rotation:${270*ratio}deg"`;
    if(kind==='knob') return `<div class="mm-knob" ${attrs} ${style} role="slider" tabindex="0"
      aria-valuemin="${min}" aria-valuemax="${max}" aria-valuenow="${v}" aria-valuetext="${display(key,v,unit)}" data-step="${step}">
      <i></i><span>${name}</span>${output}</div>`;
    const input=`<input type="range" ${attrs} min="${min}" max="${max}" step="${step}" value="${v}">`;
    return `<label class="mm-${kind}" ${style}>${kind==='fader'?output+input+name:row('<b>'+name+'</b>',output)+input}</label>`;
  }
  const gain = key => range(key,'音量增益',-24,24,'dB',.5)+
    help('对方听着太小声就调高；声音发炸、破音就调低。开着变声也能实时调。');

  function voiceHeader() {
    const active=state.live===state.mode, busy=!active && state.live>=0;
    const status=active?'正在变声':busy?'另一模式运行中':'未运行';
    const scope=state.scope?'手动选择录音应用':'自动识别录音应用';
    return `<div class="${active?'mm-live':'mm-card'}">
      ${row(`<div class="mm-badge">${icon(['mic','tune','music'][state.mode])}</div>`,
        `<div class="mm-summary"><b>${status}</b>${help(scope+' · 原始麦克风')}</div>`)}
      ${state.mode===0?help('音色 正太音'):''}
      ${busy?help(modes[state.live]+' 正在运行，先回到那一页停止，再在这里开始。'):''}
      ${button(active?'停止':'开始','run','mm-action '+(busy?'muted':'primary'),busy?'disabled':'')}
    </div>` + button(active?'按住 录制预览':'开始变声后可按住录制预览','download','mm-hold'+(active?'':' muted'));
  }
  function aiHint(n) {
    return n>=10?'适合男声用女声音色。声音偏低沉可 +12，偏尖可回到 +10':n>=4?'介于两者之间，适合声线偏中性或想要少年/低沉女声的效果':
      n>-4?'音高基本不变，适合与音色同性别。听起来偏闷或偏尖时 ±1~3 微调':n>-10?'略降调，适合偏高的男声或想要低沉一些的效果':'适合女声用男声音色';
  }
  function ai() {
    const advanced=section('性能与延迟')+help('断音、卡顿或想再快一点时先调这里')+
      '<b>档位</b>'+choice('tier',['自动','高级 0.25s','标准 0.3s','省电 0.5s'],'compact four')+
      toggle('latency','显示延迟数值','关掉后状态行只显示「流畅 / 偏慢」，长按看数字')+
      range('feat','特征线程',1,8,'',1,'slider',3)+range('synth','合成线程',1,8,'',1,'slider',4)+
      toggle('pin','推理绑大核（允许测速比较核心分配）')+
      section('音色与检索')+range('index','检索比例（index）',0,100,'',1,'slider',30)+
      help('当前音色没有检索索引：导入模型时把 .index 和 .pth 一起选上即可。')+
      select('backend','推理后端',['自动','CPU','NPU'])+button('恢复默认','reset-ai','mm-text');
    state.shift=state.semis>=7?0:state.semis<=-7?2:1;
    return card(range('semis','音高偏移',-24,24,'半音',.1)+
      choice('shift',['男声→女声','同性别','女声→男声'])+
      `<div class="mm-help mm-hint">${aiHint(state.semis)}</div>`+gain('aiGain')+
      '<b>后期效果</b>'+choice('post',['无','普通变声','虚拟声卡'])+
      help('AI 输出后再套一层「普通变声」或「虚拟声卡」的效果，不另设参数。')+
      fold('advanced','高级',advanced))+
      section('本地音色')+card(pref('正太音','使用中 · 70.7 MB'))+
      row(tile('导入模型'),tile('性能测试'))+
      // 与 App 一致：没添加模型仓库时只显示标题和提示，没有搜索、分类和列表
      section('模型仓库')+help('还没填模型仓库地址（设置页）')+
      section('更多')+card(pref('提取音色','录音或导入音频提取声纹，实时和文件变声可用，基于 MeanVC2')+
        pref('文件变声','录音或导入音频整段变声，可选 RVC、声纹音色或 SVC 模型')+
        pref('文字转语音','即将推出 · 在 App、系统朗读引擎和本机接口中使用同一套音色'));
  }


  // V2App.kt pitchPresets / cardPresets. Normalized effects are shown as 0–100.
  const basicPresets = {
    原声:[], 男变女:[5,-3,0,3,120], 萝莉:[9,-6,0,5,180], 御姐:[3,0,2,0,20,0,12],
    女变男:[-5,4,0,-2], 大叔:[-7,5,0,-4], 怪兽:[-12,6,0,0,20,35,25],
    机器人:[0,0,0,0,20,25], 电话音:[0,0,6,-12,400,20]
  };
  const scenes = {
    原声:{},
    KTV:{den:8,reverb:45,room:65,echo:18,delay:180,comp:35,eq12:2,eq13:2,eq14:1.5},
    唱歌:{den:8,reverb:35,room:55,chorus:25,comp:45,cut:90,des:30,eq12:3,eq13:3,eq14:2},
    喊麦:{den:11,echo:45,delay:320,feedback:45,drive:30,comp:70,reverb:20,cut:100,des:40,agc:true,clip:40,eq8:2,eq9:4,eq10:2},
    炸麦:{cut:260,low:12,mid:12,high:12,drive:60,comp:40,feedback:85,out:12,sub:80,crush:100,pre:36},
    主播:{gate:-50,cut:80,comp:40,reverb:8,den:15,vad:50,hp:100,des:40,agc:true,clip:30,eq3:2,eq4:1,eq5:-1,eq11:1,eq12:2,eq13:2},
    大厅:{den:8,reverb:60,room:100}
  };
  function applyBasic() {
    const [pitch=0,bLow=0,bMid=0,bHigh=0,bCut=20,bDrive=0,bVerb=0]=Object.values(basicPresets)[state.basic];
    Object.assign(state,{pitch,bLow,bMid,bHigh,bCut,bDrive,bVerb,basicGate:-80});
  }
  function presets(key,bank) {
    return presetHead(key==='basic'?'声线预设':'场景预设')+
      choice(key,Object.keys(bank),state.list?'list':'',tile('保存','mm-blue')+tile('导入','mm-blue'));
  }
  function pitch() {
    return presets('basic',basicPresets)+section('音调与音量')+
      card(range('pitch','音调',-24,24,'半音',.1,'slider',Object.values(basicPresets)[state.basic][0]||0)+gain('basicGain'))+
      section('音色')+card(range('bLow','厚度（低频）',-12,12,'dB')+range('bMid','清晰度（中频）',-12,12,'dB')+
      range('bHigh','明亮度（高频）',-12,12,'dB')+range('bCut','去闷（低切）',20,400,'Hz',1,'slider',20)+
      range('bDrive','沙哑（激励）',0,100)+range('bVerb','空间感（混响）',0,100)+
      range('basicGate','底噪抑制（噪声门）',-80,-30,'dB',1,'slider',-80)+
      help('当前：'+Object.keys(basicPresets)[state.basic]+'。只作用于普通变声模式，和声卡互不影响。'));
  }
  const bands=['25','40','63','100','160','250','400','630','1k','1.6k','2.5k','4k','6.3k','10k','16k'];
  const modules = [
    ['clean','清理',[
      [['den','降噪',0,100,'off'],['hum','去嗡',0,2],['gate','噪声门',-80,-30,'dB',-80]],
      [['hp','门侧链高通',20,500,'Hz',20],['vad','门语音阈值',0,100,'off']]]],
    ['eq','均衡',[[['cut','低切',20,400,'Hz',20],['low','低',-12,12,'dB'],['mid','中',-12,12,'dB'],['high','高',-12,12,'dB']]]],
    ['dyn','动态',[
      [['comp','压缩'],['des','去齿音',0,100,'off'],['deThreshold','齿音阈值',-50,0,'dB',-30],['deFreq','齿音频率',3000,10000,'Hz',6000,100]],
      [['agcTarget','目标电平',-30,-6,'dB',-18],['agcLimit','最大增益',0,30,'dB',12],['agcSpeed','调整速度',0,100,'',50]]]],
    ['tone','音色',[[['drive','激励'],['tube','电子管'],['bass','动态低音']],[['pre','爆音',0,36,'dB'],['crush','全损'],['sub','低音炮']]]],
    ['space','空间',[[['reverb','混响'],['room','房间',0,100,'',50],['chorus','合唱']],
      [['echo','回声'],['delay','延时',60,600,'ms',250],['feedback','反馈',0,85,'',35]]]],
    ['output','输出',[[['out','输出增益',-24,24,'dB'],['clip','软削波',0,100,'off'],['limit','限幅',-24,-.5,'dB',-1,.5],['release','释放',10,500,'ms',80]]]]
  ];
  function applyScene() {
    const values=Object.values(scenes)[state.scene];
    state.agc=!!values.agc;
    bands.forEach((_,i)=>state['eq'+i]=values['eq'+i]??0);
    for (const [key,,rows] of modules) {
      for (const [id,,,,,reset=0] of rows.flat()) state[id]=values[id]??reset;
      state[key]=rows.flat().some(([id])=>!!values[id]) || (key==='eq' && bands.some((_,i)=>state['eq'+i]));
      expanded.set(key,!!state[key]);
    }
  }
  const knobs = specs => '<div class="mm-knobs">'+specs.map(([id,name,min=0,max=100,unit='',reset=0,step=1])=>
    range(id,name,min,max,unit,step,'knob',reset)).join('')+'</div>';
  const faders = (names,prefix) => '<div class="mm-faders">'+names.map((n,i)=>range(prefix+i,n,-12,12,'dB',.5,'fader')).join('')+'</div>';
  function depth(value) {
    if (!value) return '';
    if (value>=100) return tr('全部交给 RNNoise');
    return tr('不说话时最多压低约')+' '+Math.round(value*.4)+' dB';
  }
  function soundCard() {
    const rack=modules.map(([key,title,rows])=>{
      let content=knobs(rows[0]);
      if(key==='dyn') content+=toggle('agc','自动增益（AGC）');
      if(rows[1] && (key!=='dyn'||state.agc)) content+=knobs(rows[1]);
      if(key==='eq') content+=faders(bands,'eq')+help('15 段均衡：25 Hz – 16 kHz，每段 ±12 dB。左右滑动查看全部频段。');
      if(key==='clean') content+=help('降噪去掉电流声、风扇声等底噪（多 10 ms 延迟）。去嗡专消 50/60 Hz 交流嗡声。')+
        '<div class="mm-help mm-depth">'+depth(state.den)+'</div>';
      return fold(key,title,content,state[key],key==='clean'&&state.den&&state.clean?'+10 ms':'0 ms',true);
    }).join('');
    return presets('scene',scenes)+rack+
      fold('mixer','调音台',faders(['人声','音效','伴奏','发送','耳返'],'mix')+toggle('duck','说话闪避')+toggle('repeat','回荡')+pref('伴奏','选择伴奏应用'),false,'0 ms',true)+
      fold('kx','kX 机架',pref('导入机架')+pref('插件管理'),false,'0 ms',true)+
      fold('jdsp','高级',pref('airwindows 效果')+pref('从文件导入预设')+pref('脚本（Liveprog）')+
        range('bassBoost','低音增强',0,100)+range('spread','空间',0,100),false,'0 ms',true)+
      help('未启用的模块默认收起，点标题展开。双击旋钮或推子复位。耳返开关在设置里，外放会啸叫，请戴耳机。');
  }
  function voice() {
    return segments('mode',modes)+voiceHeader()+[ai,pitch,soundCard][state.mode]();
  }
  function link() {
    const advanced=toggle('auto','自动连接','断开后自动尝试重连')+pref('本机名称','MicMask')+
      select('protocol','传输协议',['MicMask 自有','兼容 MicYou'])+
      (state.protocol?'':select('codec','编码偏好',['Opus','PCM'])+
        select('monitor','传音耳返',['关','自动','只听远端回传'],'耳返放最终送进目标应用的那路')+
        (state.monitor?select('monitorGain','耳返音量',['原样','+6 dB','+12 dB','+18 dB']):'')+
        toggle('stereo','立体声发送'))+
      toggle('overlay','传音悬浮窗')+toggle('awake','传音时不熄屏')+
      (state.protocol?'':toggle('remote','允许已配对设备切换本机音色')+toggle('node','为对方变声')+
        (state.node?select('noise','对方原声降噪',['跟随本机设置','开','关'])+toggle('silent','对方静音时不推理')+toggle('vp','用对方的声纹过滤旁人'):'')+
        toggle('askRemote','自动请对方变声'))+pref('使用说明','电脑端、USB、跨网络（EasyTier / Tailscale）');
    return section('发送')+card('<b>未连接</b>'+help('把对方实际听到的声音发到电脑或另一台手机')+
      row('<b>附近设备</b>',button('搜索','download','mm-text'))+help('点「搜索」查找同一 Wi-Fi 里的设备')+
      row('<b>手动连接</b>',state.protocol?'':button('扫码','download','mm-text'))+
      (state.protocol?'':help('点「扫码」扫接收端页面上的二维码，自动填好地址和配对码并记住设备'))+
      tile('对方 IP（USB 填 127.0.0.1）','mm-field')+(state.protocol?'':row(tile('配对码（6 位数字）','mm-field'),button('粘贴','download','mm-text')))+
      help('点上方设备直接连接，或填写对方 IP')+tile('连接并发送','mm-action muted'))+
      section('接收')+card(toggle('receive','接收','收到的声音替代麦克风送进目标应用')+
        (state.receive?pref('配对码与本机地址','查看连接二维码') : ''))+
      fold('linkAdvanced','高级',card(advanced),false,(state.auto?'自动连接开':'自动连接关')+' · '+(state.protocol?'MicYou':'MicMask'))+
      fold('tailscale','远程连接',card(pref('Tailscale','实验功能 · 登录账号连接远程设备')),false,'已关');
  }
  function soundBoard() {
    const tabs=['音效包','本地音频'], local=!!state.sound;
    return segments('sound',tabs)+card('<b>点卡片试听（扬声器），点「送麦」播给对方</b>'+
      help('送麦会叠加在变声之后，没在变声时自动用声卡模式打开麦克风通道。悬浮窗里点素材也是送麦。')+
      range('volume','音量',0,150,'%',1,'slider',100)+toggle('loop','送麦时循环')+toggle('speaker','送麦时外放')+
      help('送给对方的同时在本机播放（扬声器或当前耳机），音量跟随媒体音量。外放可能被麦克风收进去，建议戴耳机。')+
      (local?'':row(tile('制作音效包'),tile('导入音效包','primary')))+
      row(tile(local?'导入本地音频':'添加音效',local?'primary':''),tile('全部停止','muted'))+
      help(local?'导入手机里的音乐或录音。':'音效包为 .mim3 文件。「制作音效包」把手机里的音频打包成 .mim3，「导入音效包」导入别人分享的 .mim3。'))+
      presetHead(tabs[state.sound])+card(help(local?'还没有本地音频。导入手机里的音乐或录音。':'音效包是空的。添加 mp3 音效、导入 .mim3 音效包，或从下方仓库下载。'))+
      (local?'':section('仓库素材')+tile('搜索素材','mm-field')+card(pref('音效包仓库','浏览可用素材')));
  }


  function settings() {
    const scope=state.scope?'手动选择':'自动识别';
    const voicePrefs=select('scope','生效范围',['自动识别','手动选择'],state.scope?'只对选中的应用生效':'任何应用开始录音都会变声，不用选应用')+
      (state.scope?pref('选择应用','已选 0 个应用'):'')+
      select('input','输入通道',['自动','机身麦克风','蓝牙耳机麦克风'],state.input?'使用指定的麦克风':'插着外接麦克风（USB 耳机、USB 声卡、有线耳机）时优先使用，否则用机身麦')+
      (state.input===2?toggle('lazy','按需占用','仅录音时占用蓝牙麦克风'):'')+
      select('capture','抓取方式',['自动','scrcpy','Quve'],state.capture?'优先使用所选方式':'自动：先试上次成功的方式，失败或 3 秒全静音则换另一种')+
      toggle('denoise','降噪模式',state.denoise?'已开：回声消除 + 降噪':'已关：保留原始麦克风声音')+
      // 与 App 一致：只在「降噪模式」打开时显示
      (state.denoise?toggle('retain','保留通话录音（源 7）','仅对有线或 USB 耳机麦克风生效'):'')+
      toggle('aec','回声消除','实验功能，外放耳返时可打开试试')+
      toggle('recycle','通话接管','通话开始后对方无声时，自动重新接管')+
      toggle('compat','兼容录音','录音失败时自动启用，打开则始终使用')+
      toggle('listen','实时耳返','将变声后的声音实时送入耳机')+
      (state.listen?range('ear','耳返音量',0,100,'%',1,'slider',100):'')+
      toggle('float','悬浮窗开关','单击展开 · 双击打开 App · 长按关闭')+
      (state.float?range('floatSize','悬浮球大小',32,80,'dp',1,'slider',45)+
        range('opacity','悬浮球不透明度',20,100,'%',5,'slider',90)+range('windowScale','控制窗内容缩放',70,150,'%',5,'slider',85):'');
    const vp=['关','声纹门限','声纹聚焦'];
    return fold('voicePrefs','变声设置',card(voicePrefs),true,scope+' · '+(state.denoise?'降噪开':'降噪关'))+
      fold('voicePrint','声纹识别',card(select('voiceprint','声纹模式',vp,state.voiceprint?'未录入声纹，录入后生效。':'默认关闭。声纹门限：不像你的声音压低 20 dB；声纹聚焦：从混杂的声音里只留下你的声音再变声')+
        (state.voiceprint?pref('录入声纹','录制一段自己的声音')+range('threshold','识别阈值',0,100,'%',1,'slider',60):'')),true,vp[state.voiceprint])+
      fold('permission','运行模式',card('<div class="mm-grid mm-permissions">'+tile('Shizuku 模式<small>已授权</small>','selected')+
        tile('ROOT 模式<small>点击切换</small>')+tile('普通模式<small>无需授权</small>')+'</div>'+
        help('Shizuku 模式：把变声和音效直接送进目标应用的麦克风，支持实时 AI 变声、普通变声和虚拟声卡。')),true,'Shizuku 实时')+
      fold('repos','模型仓库',card(help('还没有模型仓库。仓库为社区维护，请只添加你信任、有权使用的仓库。')+
        row(tile('刷新','muted'),tile('添加仓库','primary'))),true,'0/0 个启用')+
      section('其他')+card(pref('外观','深浅色、莫奈取色、底栏样式')+pref('日志','查看、筛选、导出日志')+
        pref('音频还原','有应用播放不出声音时点这里还原')+pref('停止注入','退出APP后变声停不下来时点这里')+
        pref('重置换源','某个应用一直没声/系统降噪失效时点这里')+pref('使用教程','安装、模式、AI 变声与常见问题')+
        pref('电池白名单','未加入，点此一键加入。只影响 App 进程（界面、悬浮窗），对 shell 注入进程里的变声推理无效，切后台卡顿通常不是它造成的')+
        pref('备份与恢复','把设置、预设、音效、声纹等备份到本地文件，不含模型')+
        pref('关于 MicMask','v3.0.1 · 更新、反馈、赞赏'));
  }

  // The status bar and title stay above the scrolling list. The list itself
  // scrolls under both glass layers, including the mode selector.
  const band = document.createElement('div');
  band.className='mm-band';
  screen.prepend(band);
  let lastFold=-1;
  function collapse() {
    // The native close event runs after a dialog stops participating in layout.
    // Remember the last rendered offset, not the now-hidden scroller's zero.
    if (dialog.contains(player) && !dialog.open) return;
    offsets[state.page]=body.scrollTop;
    const t=Math.max(0,Math.min(1,body.scrollTop/65));
    if(t!==lastFold) viewport.style.setProperty('--fold',lastFold=t);
  }
  body.addEventListener('scroll',collapse,{passive:true});

  function render(y=body.scrollTop,direction=0,changingPage=false) {
    const focused=dialog.open&&screen.contains(document.activeElement)?document.activeElement.dataset:null;
    titleBar.textContent=tr(pages[state.page]);
    body.innerHTML=[voice,link,soundBoard,settings][state.page]();
    if(locale) locale.localize(body);
    // Inline controls are pointer shortcuts to the decorative preview. The
    // expanded view exposes the same controls to tab navigation, without
    // putting dozens of sample actions between the site navigation and body.
    setInteractive(dialog.open);
    body.scrollTop=y;
    collapse();
    if(focused) {
      const attr=['action','choice','param'].find(k=>focused[k]);
      if(attr) screen.querySelector(`[data-${attr}="${focused[attr]}"]`)?.focus({preventScroll:true});
    }
    if(direction && !reduce.matches && !lite && body.animate) {
      const from=changingPage ? {transform:`translateX(${direction*6}%)`,opacity:.55} : {opacity:.74};
      body.getAnimations().forEach(a=>a.cancel());
      body.animate([from,{transform:'none',opacity:1}],{duration:245,easing:'cubic-bezier(.2,.7,.25,1)'});
    }
  }
  function expand(key,open) {
    expanded.set(key,open);
    const panel=body.querySelector(`[data-panel="${key}"]`);
    panel.querySelector('.mm-fold-title').setAttribute('aria-expanded',open);
    panel.querySelector('.mm-panel').toggleAttribute('inert',!open);
  }

  const tabIcons=['mic','link','music','settings'];
  let lens;
  function renderTabs() {
    dock.innerHTML='<div class="mm-lens" aria-hidden="true"></div>'+pages.map((label,i)=>
      button(icon(tabIcons[i])+tr(label),'page:'+i,'mm-tab',`aria-pressed="${state.page===i}"`)).join('');
    lens=dock.querySelector('.mm-lens');
    lens.style.setProperty('--tab',state.page);
  }
  let lastTabTime=-Infinity;
  function go(index) {
    lens.style.setProperty('--tab',index);
    const now=performance.now();
    if(state.page===index) {
      if(now-lastTabTime<400) {
        // 与 App 一致：双击底栏当前页 → 回到顶部，并把本页临时展开 / 收起的分组恢复默认
        body.querySelectorAll('[data-panel]').forEach(el=>expanded.delete(el.dataset.panel));
        render(body.scrollTop);
        body.scrollTo({top:0,behavior:reduce.matches?'instant':'smooth'});
        lastTabTime=-Infinity;
        return;
      }
      lastTabTime=now;
      return;
    }
    lastTabTime=now;
    offsets[state.page]=body.scrollTop;
    const dir=Math.sign(index-state.page);
    state.page=index;
    dock.querySelectorAll('button').forEach((el,i)=>el.setAttribute('aria-pressed',index===i));
    render(offsets[index],dir,true);
  }
  // Keep the lens under the finger, then settle on the nearest of four tabs.
  let dragTab=null, suppressClick=false;
  dock.addEventListener('pointerdown',e=>{
    if(!e.isPrimary||e.button!==0)return;
    suppressClick=false;
    dragTab={id:e.pointerId,x:e.clientX,pos:state.page,tab:e.target.closest('.mm-tab')};
    dock.classList.add('pressed');
  });
  dock.addEventListener('pointermove',e=>{
    if(dragTab?.id!==e.pointerId)return;
    if(!dragTab.moved && Math.abs(e.clientX-dragTab.x)<5)return;
    dragTab.moved=true;
    dock.setPointerCapture(e.pointerId);
    dock.classList.add('dragging');
    const r=dock.getBoundingClientRect();
    dragTab.pos=Math.max(0,Math.min(3,4*(e.clientX-r.x)/r.width-.5));
    lens.style.setProperty('--tab',dragTab.pos);
  });
  function endTab(e) {
    if(dragTab?.id!==e.pointerId)return;
    dock.classList.remove('pressed','dragging');
    if(e.type==='pointerup' && e.pointerType==='touch' && !owned)takeOver();
    if(dragTab.moved && e.type==='pointerup') {
      suppressClick=true;
      go(Math.round(dragTab.pos));
    } else if(e.type==='pointerup' && e.pointerType==='touch' && dragTab.tab &&
        dragTab.tab.contains(document.elementFromPoint(e.clientX,e.clientY))) {
      // After a drag some mobile browsers omit the next synthetic click.
      suppressClick=true;
      go(Number(dragTab.tab.dataset.action.split(':')[1]));
    } else lens.style.setProperty('--tab',state.page);
    dragTab=null;
  }
  window.addEventListener('pointerup',endTab);
  window.addEventListener('pointercancel',endTab);

  function changeValue(el,v) {
    const {param:key,unit}=el.dataset;
    const knob=el.classList.contains('mm-knob');
    const min=Number(knob?el.ariaValueMin:el.min), max=Number(knob?el.ariaValueMax:el.max);
    const step=Number(knob?el.dataset.step:el.step);
    const value=Number(Math.min(max,Math.max(min,min+Math.round((v-min)/step)*step)).toFixed(2));
    const text=tr(display(key,value,unit));
    state[key]=value;
    const box=knob?el:el.parentElement;
    box.querySelector('output').textContent=text;
    box.style.setProperty('--level',100*(value-min)/(max-min)+'%');
    if(knob) {
      el.style.setProperty('--rotation',270*(value-min)/(max-min)+'deg');
      el.setAttribute('aria-valuenow',value);
    }
    else el.value=value;
    el.setAttribute('aria-valuetext',text);
    if(key==='semis'){
      body.querySelector('.mm-hint').textContent=tr(aiHint(value));
      const selected=value>=7?0:value<=-7?2:1;
      body.querySelectorAll('[data-action^="shift:"]').forEach((btn,i)=>{
        btn.classList.toggle('selected',i===selected);
        btn.setAttribute('aria-pressed',i===selected);
      });
    }
    if(key==='den'){
      body.querySelector('[data-panel="clean"] .mm-fold-summary').textContent=state.clean&&value?'+10 ms':'0 ms';
      body.querySelector('.mm-depth').textContent=depth(value);
    }
  }
  body.addEventListener('input',e=>{
    if(e.target.matches('input[type=range]'))changeValue(e.target,Number(e.target.value));
  });
  body.addEventListener('change',e=>{
    if(!e.target.matches('select'))return;
    state[e.target.dataset.choice]=Number(e.target.value);
    render();
  });
  let drag=null;
  body.addEventListener('pointerdown',e=>{
    const el=e.target.closest('.mm-knob');
    if(!el || e.button!==0 || !e.isPrimary)return;
    el.setPointerCapture(e.pointerId);
    const span=Number(el.ariaValueMax)-Number(el.ariaValueMin);
    drag={el,id:e.pointerId,x:e.clientX,y:e.clientY,start:Number(el.ariaValueNow),scale:span*404/screen.getBoundingClientRect().width};
  });
  body.addEventListener('pointermove',e=>{
    if(e.pointerId!==drag?.id)return;
    const {el,x,y,start,scale}=drag;
    changeValue(el,start+scale*((y-e.clientY)/300+(e.clientX-x)/600));
  });
  body.addEventListener('lostpointercapture',e=>{if(e.pointerId===drag?.id)drag=null;});
  body.addEventListener('keydown',e=>{
    const el=e.target.closest('.mm-knob');
    if(!el)return;
    const step=Number(el.dataset.step),v=Number(el.ariaValueNow);
    const next={ArrowUp:v+step,ArrowRight:v+step,ArrowDown:v-step,ArrowLeft:v-step,
      Home:Number(el.ariaValueMin),End:Number(el.ariaValueMax),Enter:Number(el.dataset.reset)}[e.key];
    if(next!==undefined){e.preventDefault();changeValue(el,next);}
  });
  body.addEventListener('dblclick',e=>{
    const el=e.target.closest('[data-param]');
    if(el)changeValue(el,Number(el.dataset.reset));
  });


  screen.addEventListener('click',event=>{
    const target=event.target.closest('button[data-action]');
    if(target && !target.disabled) activate(target,event.detail);
  });
  function activate(target,detail=0) {
    const [action,id]=target.dataset.action.split(':');
    const i=Number(id);
    toast.classList.remove('shown');
    if(action==='download'){notice();return;}
    if(action==='page'){
      if(!suppressClick || !detail)go(i);
      suppressClick=false;
      return;
    }
    if(action==='fold'){
      expand(id,target.getAttribute('aria-expanded')!=='true');
      return;
    }
    if(action==='switch'){
      state[id]=!state[id];
      if(state[id] && target.classList.contains('mm-module-switch')) expanded.set(id,true);
      if(['agc','node','listen','float','receive','denoise','auto','clean'].includes(id))render();
      else {
        target.setAttribute('aria-checked',state[id]);
        if(state[id] && target.classList.contains('mm-module-switch'))expand(id,true);
      }
      return;
    }
    if(action==='mode'||action==='sound'){
      if(state[action]===i)return;
      const dir=Math.sign(i-state[action]);
      state[action]=i;
      render(0,dir);
      return;
    }
    if(action==='run') state.live=state.live===state.mode?-1:state.mode;
    else if(action==='layout') state.list=!state.list;
    else if(action==='shift') state.semis=[12,0,-12][i];
    else if(action==='reset-ai')Object.assign(state,{feat:3,synth:4,index:30,tier:0,pin:false,backend:0,latency:false});
    else {
      state[action]=i;
      if(action==='basic')applyBasic();
      if(action==='scene')applyScene();
    }
    render();
  }

  // A decorative preview by default. Its toolbar is always keyboard accessible.
  // Entering the dialog opts into the full application tab order.
  let owned=false, hover=false, visible=false, userChoice=false, playKey='', automatic=0;
  function setInteractive(full) {
    viewport.querySelectorAll('button,input,select,[role="slider"],.mm-scroll').forEach(el=>{
      if(!full) el.tabIndex=-1;
      else if(el.matches('[role="slider"],.mm-scroll')) el.tabIndex=0;
      else el.removeAttribute('tabindex');
    });
    viewport.setAttribute('aria-hidden',String(!full&&!owned));
  }
  function updateCaps() {
    playKey='';
    const label=locale?'MicMask interactive preview, no audio':'MicMask 界面模拟，不录音、不播放声音';
    dialog.setAttribute('aria-label',label);
    viewport.setAttribute('aria-label',label);
    dock.setAttribute('aria-label',locale?'App pages':'功能页面');
    enlarge.innerHTML=dialog.open?tool('close','关闭','Close'):tool('zoom','放大操作','Enlarge');
    enlarge.hidden=!dialog.showModal;
  }
  function updatePresentation() {
    const playing=tour.playing;
    stage.classList.toggle('mm-closeup',hover&&!dialog.open&&!playing&&!lite&&!reduce.matches);
    stage.classList.toggle('mm-owned',owned);
    stage.classList.toggle('mm-active',hover || owned || playing || tour.paused || dialog.open ||
      state.page!==0 || state.live!==0 || state.mode!==0);
    const next=reduce.matches?'next':playing?'pause':tour.paused?'resume':tour.ended?'replay':'play';
    if(next===playKey) return;
    playKey=next;
    play.innerHTML=({
      next:tool('next','下一步','Next step'), pause:tool('pause','暂停演示','Pause'),
      resume:tool('play','继续演示','Resume'), replay:tool('replay','重新演示','Replay'),
      play:tool('play','播放演示','Play demo')
    })[next]+(playing||tour.paused?'<i class="mm-progress" aria-hidden="true"></i>':'');
  }
  function resetDemo() {
    for(const key of Object.keys(state)) delete state[key];
    Object.assign(state,initial);
    offsets.fill(0);
    expanded.clear();
    applyBasic();
    applyScene();
    lastTabTime=-Infinity;
    renderTabs();
    render(0);
    toast.classList.remove('shown');
  }
  const tour=createTour({
    screen,body,finger,play,activate,changeValue,collapse,resetDemo,
    refresh:updatePresentation,lite
  });
  function stopAuto() {
    clearTimeout(automatic);
    userChoice=true;
  }
  function takeOver() {
    stopAuto();
    tour.stop();
    owned=true;
    viewport.setAttribute('aria-hidden','false');
    updatePresentation();
  }
  function hidePassivePreview() {
    if(!owned && !dialog.open && !viewport.contains(document.activeElement))
      viewport.setAttribute('aria-hidden','true');
  }
  // A swipe across the small phone stays a page gesture until the first tap.
  viewport.addEventListener('pointerdown',e=>{
    if(e.pointerType==='touch'&&!owned) {
      stopAuto();
      tour.stop();
      viewport.setAttribute('aria-hidden','false');
    } else takeOver();
  },true);
  viewport.addEventListener('click',takeOver,true);
  viewport.addEventListener('pointercancel',hidePassivePreview);
  viewport.addEventListener('focusout',()=>queueMicrotask(hidePassivePreview));
  viewport.addEventListener('keydown',takeOver,true);
  viewport.addEventListener('focusin',takeOver);
  viewport.addEventListener('wheel',takeOver,{passive:true});
  viewport.addEventListener('pointerenter',e=>{
    if(!canZoom.matches||e.pointerType==='touch'||dialog.open)return;
    hover=true;
    fitHover();
    stopAuto();
    tour.stop();
    updatePresentation();
  });
  viewport.addEventListener('pointerleave',()=>{
    if (!hover) return;
    hover=false;
    updatePresentation();
  });
  document.addEventListener('pointerdown',e=>{
    if(!owned || dialog.open || player.contains(e.target))return;
    owned=false;
    hidePassivePreview();
    updatePresentation();
  },{passive:true});
  play.addEventListener('click',()=>{
    stopAuto();
    owned=false;
    if(reduce.matches) tour.step();
    else if(tour.playing) tour.pause();
    else tour.start();
    updatePresentation();
  });
  function enterZoom() {
    stopAuto();
    tour.stop();
    hover=false;
    owned=true;
    const y=body.scrollTop;
    document.body.append(dialog);
    dialog.append(player);
    dialog.showModal();
    document.documentElement.classList.add('mm-locked');
    setInteractive(true);
    updateCaps();
    updatePresentation();
    const r=player.getBoundingClientRect();
    fit(r.width,r.height);
    body.scrollTop=y;
    collapse();
    enlarge.focus({preventScroll:true});
  }
  function leaveZoom() {
    if(!dialog.contains(player))return;
    const y=offsets[state.page];
    tour.stop();
    document.documentElement.classList.remove('mm-locked');
    phone.append(player);
    dialog.remove();
    setInteractive(false);
    updateCaps();
    updatePresentation();
    const r=player.getBoundingClientRect();
    fit(r.width,r.height);
    body.scrollTop=y;
    collapse();
    enlarge.focus({preventScroll:true});
  }
  function closeZoom() {
    collapse();
    dialog.close();
  }
  enlarge.addEventListener('click',()=>dialog.open?closeZoom():enterZoom());
  dialog.addEventListener('cancel',collapse);
  dialog.addEventListener('close',leaveZoom);
  dialog.addEventListener('click',e=>{if(e.target===dialog)closeZoom()});
  function schedule() {
    clearTimeout(automatic);
    if(document.hidden || (!visible&&!dialog.open)) {
      if(tour.playing) tour.pause();
      return;
    }
    if(lite||userChoice||reduce.matches||dialog.open)return;
    automatic=setTimeout(()=>{
      if(!visible||document.hidden||userChoice||reduce.matches||hover)return;
      userChoice=true;
      tour.start({initialView:true});
    },1850);
  }
  const inView=new IntersectionObserver(entries=>{
    const e=entries[entries.length-1];
    visible=e.isIntersecting && e.intersectionRatio>=.62;
    if(!visible && !dialog.open) {
      owned=false;
      hover=false;
      hidePassivePreview();
      updatePresentation();
    }
    schedule();
  },{threshold:[0,.62]});
  reduce.addEventListener('change',()=>{
    stopAuto();
    tour.stop();
    updatePresentation();
  });
  document.addEventListener('visibilitychange',schedule);
  window.addEventListener('pagehide',()=>{clearTimeout(automatic);tour.pause()});
  window.addEventListener('pageshow',schedule);
  window.addEventListener('resize',()=>{
    if(!canZoom.matches) hover=false;
    if(hover) fitHover();
    updatePresentation();
  });
  window.MMI18N?.onChange(async lang=>{
    const en=lang==='en';
    if(en===!!locale)return;
    const next=en ? await import('./phone-en.js').catch(()=>null) : null;
    if(en!==isEnglish() || (en && !next))return;
    tour.stop();
    locale=next;
    renderTabs();
    render();
    updateCaps();
    updatePresentation();
  });

  resetDemo();
  updateCaps();
  updatePresentation();
  // Read the reserved space before mounting the controls to avoid an extra layout.
  const slot = phone.getBoundingClientRect();
  fit(slot.width,slot.height);
  phone.append(player);
  stage.querySelectorAll('.app,.float').forEach(el=>el.setAttribute('aria-hidden','true'));
  stage.removeAttribute('aria-hidden');
  stage.classList.add('mm-ready');
  document.body.classList.add('mm-layered');
  new ResizeObserver(([entry])=>fit(entry.contentRect.width,entry.contentRect.height)).observe(player);
  inView.observe(phone);
}
