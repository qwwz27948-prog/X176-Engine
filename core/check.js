
'use strict';
const $=id=>document.getElementById(id);
const clamp=(v,a,b)=>Math.min(b,Math.max(a,v));
const dB2lin=v=>Math.pow(10,v/20);
const pad2=n=>String(n).padStart(2,'0');
const ts=()=>new Date().toTimeString().slice(0,8);
const trimN=(v,d)=>parseFloat(v.toFixed(d)).toString();
const fmtdB=v=>{let r=Math.round(v*100)/100;if(Object.is(r,-0))r=0;return String(r).replace('-','−');};
const fmtF=v=>v>=1000?trimN(v/1000,2)+' kHz':v<100?trimN(v,1)+' Hz':Math.round(v)+' Hz';
function mulberry32(a){return function(){a|=0;a=a+0x6D2B79F5|0;let t=Math.imul(a^a>>>15,1|a);t=t+Math.imul(t^t>>>7,61|t)^t;return((t^t>>>14)>>>0)/4294967296;};}
const FMONO='ui-monospace,SFMono-Regular,Menlo,Consolas,monospace';
const vib=ms=>{try{navigator.vibrate&&navigator.vibrate(ms);}catch(_){}};
const LS={get(k){try{return JSON.parse(localStorage.getItem(k));}catch(_){return null;}},set(k,v){try{localStorage.setItem(k,JSON.stringify(v));}catch(_){}}};

/* ---------- state ---------- */
const D=new Map();
const MAX_NODES=16;
let nodes=[],nodeSeq=4,values={},baseline=null,DEF_SNAP=null,sel='n1',activeTab='n1';
let selSet=new Set(['n1']);
const view={fLo:20,fHi:20000,dBc:0,range:6,compare:false,bypass:false,multi:false,solo:null,fine:false};
let monitorOn=true,dirtyCount=0,searchQ='',lastCompile=null,curveDirty=true,audioDirty=true;
const undoStack=[],redoStack=[],refs=new Map();
let nodeClip=null;
/* v4 系统层：信号链拓扑 / 工程补丁 / 快照 / 诊断 / 命令总线 */
const DEF_CHAIN={byp:{eq:0,dyn:1,tone:0,drive:0,lim:0}};
let chainCfg={byp:{...DEF_CHAIN.byp}};
const cloneChain=c=>c?{byp:{...DEF_CHAIN.byp,...(c.byp||{})}}:{byp:{...DEF_CHAIN.byp}};
const chainSame=(a,b)=>!!a&&!!b&&Object.keys(DEF_CHAIN.byp).every(k=>!!a.byp[k]===!!b.byp[k]);
let project=null,activePatchId=null,patchSeq=0,snapSeq=0,selSnapId=null,morphBase=null;
const PROJ_KEY='x176.project.v4';const patchHist=new Map();
const cloneSnap=s=>JSON.parse(JSON.stringify(s));
const esc=s=>String(s==null?'':s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
let diagIssues=[],diagDirty=true,lastDiag=0,diagSeq=0;
const CMDS=new Map(),CMD_RECENT=[];
let compGr=0,meterStats={pk:-36,rms:-36,cor:0,gr:0};
const TYPES={bell:'钟形',ls:'低架',hs:'高架',hp:'低切',lp:'高切',notch:'陷波'};
const NOGAIN={hp:1,lp:1,notch:1};
const ORDERONLY={hp:1,lp:1};
const MODES={st:'立体声',m:'仅 M',s:'仅 S'};
const SNAPS={off:'关',third:'1/3 oct',sixth:'1/6 oct',note:'音符 A4'};
const MMODES={peak:'峰值',rms:'RMS'};
function def(id,g,label,name,unit,min,max,step,dv,ann,o={}){D.set(id,{id,g,label,name,unit,min,max,step,def:dv,ann,type:o.type||'range',log:!!o.log,options:o.options||null,labels:o.labels||null,str:!!o.str,node:!!o.node,live:o.live!==false});}
function staticDefs(){
  def('p.bass','p','BASS','总旋钮·低频','×',0,2,.01,1,'实时 · 宏：缩放 f<150 Hz 节点增益');
  def('p.body','p','BODY','总旋钮·厚度','×',0,2,.01,1,'实时 · 宏：缩放 150–600 Hz 节点增益');
  def('p.mid','p','MID','总旋钮·中频','×',0,2,.01,1,'实时 · 宏：缩放 600 Hz–3 kHz 节点增益');
  def('p.top','p','TOP','总旋钮·高频','×',0,2,.01,1,'实时 · 宏：缩放 f>3 kHz 节点增益');
  def('c.sr','c','SR','采样率','Hz',0,0,1,48000,'编译期 · 目标采样率，曲线与系数按此计算',{type:'select',options:[44100,48000,96000],live:false});
  def('c.block','c','BLOCK','块大小','smp',0,0,1,128,'编译期 · 处理块大小',{type:'select',options:[64,128,256,512],live:false});
  def('c.os','c','OS','过采样','×',0,0,1,2,'编译期 · 过采样倍率',{type:'select',options:[1,2,4],live:false});
  def('c.head','c','HEADROOM','内部余量','dB',-12,0,.5,-3,'实时 · 表头琥珀区 / 编译余量检查');
  def('c.limit','c','LIMIT','限幅阈值','dB',-6,0,.1,-.3,'实时 · 输出限幅阈值');
  def('c.trim','c','TRIM','输出微调','dB',-12,6,.1,-1.2,'实时 · 输出电平微调，旁通时归零');
  def('c.denorm','c','DENORM','防非正规','',0,1,1,1,'编译期 · 防非正规数标志',{type:'toggle',live:false});
  def('c.seed','c','SEED','噪声种子','',1,9999,1,7,'实时 · 本地合成噪声种子');
  const T=[
    ['t.tilt','TILT','频谱倾斜','dB',-3,3,.1,0,'实时 · 150 Hz/1.5 kHz 搁架对近似倾斜'],
    ['t.lowcut','LOWCUT','低切','Hz',20,2000,1,20,'实时 · M 高通，20 Hz 关闭',{log:1}],
    ['t.highcut','HIGHCUT','高切','Hz',2000,20000,1,20000,'实时 · M 低通，20 kHz 关闭',{log:1}],
    ['t.width','WIDTH','声场宽度','×',0,2,.01,1,'实时 · S 增益，0 单声道'],
    ['t.mono','MONO LO','低频单声道','Hz',20,500,1,20,'实时 · S 高通折叠',{log:1}],
    ['t.air','AIR','空气感','dB',0,6,.1,0,'实时 · 12 kHz 高搁架'],
    ['t.warm','WARMTH','温暖度','dB',0,6,.1,0,'实时 · 180 Hz 低搁架'],
    ['t.drive','DRIVE','谐波激励','%',0,100,1,0,'实时 · tanh 激励（不影响幅频）'],
    ['t.sib','SIB CUT','齿音衰减','dB',0,6,.1,0,'实时 · 6.8 kHz Q3.5 静态衰减'],
    ['t.snap','SNAP','频率吸附','',0,0,1,'off','实时 · 拖动/键入频率对齐网格',{type:'select',options:['off','third','sixth','note'],labels:['关','1/3 oct','1/6 oct','音符 A4'],str:1}],
    ['t.ssmooth','SPEC SM','频谱平滑','',0,.95,.01,.8,'渲染 · 分析平滑系数'],
    ['t.sfloor','SPEC FLR','频谱底限','dB',-90,-30,1,-72,'渲染 · 频谱绘制下限'],
    ['t.shold','SPEC HOLD','频谱冻结','',0,1,1,0,'渲染 · 冻结当前频谱帧',{type:'toggle'}],
    ['t.speak','SPEC PEAK','频谱峰保','',0,1,1,0,'渲染 · 峰值包络保持',{type:'toggle'}],
    ['t.mmode','M MODE','表头模式','',0,0,1,'peak','渲染 · 峰值 / RMS',{type:'select',options:['peak','rms'],labels:['峰值','RMS'],str:1}],
    ['t.phase','PHASE','相位叠加','',0,1,1,0,'渲染 · φ 曲线右轴 ±180°',{type:'toggle'}],
    ['t.scurve','S CURVE','S 通路曲线','',0,1,1,0,'渲染 · 叠加 S 通路幅频（红色虚线）',{type:'toggle'}],
    ['t.res','CURV RES','曲线精度','pt',64,1024,16,384,'渲染 · 曲线采样点数'],
    ['t.minor','GRID MIN','次级刻度','',0,1,1,1,'渲染 · 次级网格',{type:'toggle'}],
    ['t.fill','BANDFILL','频带填充','%',0,100,1,60,'渲染 · 选中频带填充'],
    ['t.nsize','NODE SZ','节点尺寸','px',8,18,1,12,'渲染 · 节点直径'],
    ['t.mrel','METER RL','表头释放','ms',50,1000,10,300,'渲染 · 表头释放时间'],
    ['t.ref','REF','参考曲线','',0,1,1,1,'渲染 · 对照虚线',{type:'toggle'}],
    ['t.spec','SPEC','频谱显示','',0,1,1,1,'渲染 · 频谱底图',{type:'toggle'}],
    ['t.ink','INK','墨色深度','%',20,100,1,70,'渲染 · 网格墨色'],
    ['t.sg','WATERFALL','瀑布图','',0,1,1,0,'渲染 · 频谱历史瀑布（左→右时间轴）',{type:'toggle'}],
    ['t.sgspeed','WF SPEED','瀑布速度','px',1,4,.5,2,'渲染 · 每帧滚动像素'],
    ['t.sgdepth','WF DEPTH','瀑布强度','%',20,100,1,70,'渲染 · 瀑布叠加透明度'],
    ['t.cursor','CURSOR','测量游标','',0,1,1,0,'渲染 · A/B 游标，读取 Δf / ΔdB',{type:'toggle'}],
    ['t.peaks','PEAK TAG','峰值标记','',0,1,1,0,'渲染 · 自动标注曲线局部峰值',{type:'toggle'}],
  ];
  for(const[id,l,n,u,a,b,s,dv,ann,o]of T)def(id,'t',l,n,u,a,b,s,dv,ann,o||{});
  const DY=[
    ['d.thr','THRESH','压缩阈值','dB',-48,0,.1,-18,'实时 · 压缩器阈值，GR 表实时显示'],
    ['d.ratio','RATIO','压缩比',':1',1,20,.1,3,'实时 · 超过阈值后的压缩比率'],
    ['d.knee','KNEE','拐点','dB',0,24,.5,6,'实时 · 软拐点宽度'],
    ['d.atk','ATTACK','启动时间','ms',.1,100,.1,12,'实时 · 压缩器启动'],
    ['d.rel','RELEASE','释放时间','ms',10,1000,1,180,'实时 · 压缩器释放'],
    ['d.mk','MAKEUP','补偿增益','dB',0,18,.1,0,'实时 · 压缩后补偿，计入余量预检'],
    ['d.mix','MIX','并行混合','%',0,100,1,100,'实时 · 干/湿并行比例'],
  ];
  for(const[id,l,n,u,a,b,s,dv,ann,o]of DY)def(id,'d',l,n,u,a,b,s,dv,ann,o||{});
}
function rebuildDefs(){
  for(const k of[...D.keys()])if(D.get(k).node)D.delete(k);
  for(const n of nodes){
    def(n.id+'.freq',n.id,'FREQ','中心频率','Hz',20,20000,.1,n.d.freq,'实时 · 中心/转折频率（对数，受吸附约束，0.1 Hz 步进）',{node:1,log:1});
    def(n.id+'.gain',n.id,'GAIN','增益','dB',-12,12,.01,n.d.gain,'实时 · 峰值/搁架增益（切型/陷波时禁用，0.01 dB 步进）',{node:1});
    def(n.id+'.q',n.id,'Q','品质/斜率','',.1,10,.01,n.d.q,'实时 · 钟形=Q，搁架=斜率，切型=谐振',{node:1,log:1});
    def(n.id+'.order',n.id,'SLOPE','滤波器斜率','dB/oct',0,0,1,n.d.order||12,'实时 · 低切/高切阶数：Butterworth 级联（其它类型禁用）',{node:1,type:'select',options:[12,24,36,48],labels:['12 dB/oct','24 dB/oct','36 dB/oct','48 dB/oct']});
    def(n.id+'.mid',n.id,'MID','中置倍率','×',0,2,.01,n.d.mid,'实时 · M 通路倍率',{node:1});
    def(n.id+'.side',n.id,'SIDE','侧向倍率','×',0,2,.01,n.d.side,'实时 · S 通路倍率',{node:1});
    def(n.id+'.mode',n.id,'MODE','通道模式','',0,0,1,n.d.mode,'实时 · 立体声 / 仅M / 仅S',{node:1,type:'select',options:['st','m','s'],labels:['立体声','仅 M','仅 S'],str:1});
  }
}
function groups(){
  const g=[{id:'p',idx:'01',name:'总旋钮',tag:'PRESETS'}];
  nodes.forEach((n,i)=>g.push({id:n.id,idx:pad2(i+2),name:'节点 '+(i+1),tag:'N'+(i+1),node:n}));
  g.push({id:'d',idx:pad2(nodes.length+2),name:'动态处理',tag:'DYNAMICS'});
  g.push({id:'c',idx:pad2(nodes.length+3),name:'全局常量',tag:'CONST'});
  g.push({id:'t',idx:pad2(nodes.length+4),name:'调音常量',tag:'TUNING'});
  g.push({id:'sig',idx:'S',name:'信号链拓扑',tag:'SIGNAL'});
  return g;
}
const tagOf=id=>'N'+(nodes.findIndex(n=>n.id===id)+1);
const labelOf=n=>n.name||tagOf(n.id);
const cloneN=ns=>ns.map(n=>({id:n.id,enabled:n.enabled,type:n.type,name:n.name||'',d:{...n.d,order:n.d.order||12}}));
const snap=()=>({v:{...values},nodes:cloneN(nodes),sel,tab:activeTab,chain:cloneChain(chainCfg)});
const macroFor=(f,v=values)=>f<150?v['p.bass']:f<600?v['p.body']:f<3000?v['p.mid']:v['p.top'];
function snapFreq(f){
  const m=values['t.snap'];
  if(m==='third')return clamp(1000*Math.pow(2,Math.round(Math.log2(f/1000)*3)/3),20,20000);
  if(m==='sixth')return clamp(1000*Math.pow(2,Math.round(Math.log2(f/1000)*6)/6),20,20000);
  if(m==='note')return clamp(440*Math.pow(2,Math.round(12*Math.log2(f/440))/12),20,20000);
  return f;
}

/* ---------- fmt / math ---------- */
function fmtVal(d,v){
  if(d.type==='toggle')return v?'开':'关';
  if(d.type==='select'){if(d.id.endsWith('.mode'))return MODES[v]||v;if(d.id==='t.snap')return SNAPS[v]||v;if(d.id==='t.mmode')return MMODES[v]||v;return d.id==='c.os'?'×'+v:String(v);}
  if(d.unit==='Hz')return v<100?trimN(v,1):String(Math.round(v));
  if(d.unit==='dB')return fmtdB(v);
  if(['%','ms','pt','px','smp'].includes(d.unit)||d.id==='c.seed')return String(Math.round(v));
  return trimN(v,2);
}
const v2p=(d,v)=>d.log?Math.log(v/d.min)/Math.log(d.max/d.min):(v-d.min)/(d.max-d.min);
const rStep=(d,v)=>parseFloat((Math.round(v/d.step)*d.step).toFixed(4));
function p2v(d,p){p=clamp(p,0,1);const v=d.log?d.min*Math.pow(d.max/d.min,p):d.min+(d.max-d.min)*p;return clamp(rStep(d,v),d.min,d.max);}
function parseV(s){s=String(s).trim().replace(/−/g,'-').replace(/\s/g,'');let m=1;if(/[kK]$/.test(s)){m=1000;s=s.slice(0,-1);}const n=parseFloat(s);return isFinite(n)?n*m:NaN;}

/* ---------- rack ---------- */
const list=$('list'),tabs=$('tabs');
function buildTabs(){
  tabs.innerHTML='';
  const LBL={p:'总旋钮',c:'常量',t:'调音',d:'动态',sig:'信号'};
  for(const g of groups()){
    const b=document.createElement('button');b.className='tab'+(g.id===activeTab?' on':'');b.dataset.g=g.id;
    b.innerHTML=(g.node?g.tag:(LBL[g.id]||g.tag))+'<span class="dot" hidden></span>';
    b.title=g.name+(g.node&&g.node.name?' · '+g.node.name:'');
    b.addEventListener('click',()=>{activeTab=g.id;if(g.node)selectNode(g.id,false);buildList();buildTabs();});
    tabs.appendChild(b);
  }
  syncTabDots();
}
function dirtyPer(){
  const per={};
  for(const[id,d]of D)if(baseline.v[id]!==values[id])per[d.g]=(per[d.g]||0)+1;
  for(const nd of nodes){const b=baseline.nodes.find(m=>m.id===nd.id);if(b&&(b.enabled!==nd.enabled||b.type!==nd.type||(b.name||'')!==(nd.name||'')))per[nd.id]=(per[nd.id]||0)+1;}
  if(!chainSame(chainCfg,baseline.chain))per.sig=(per.sig||0)+1;
  return per;
}
function syncTabDots(per){
  per=per||dirtyPer();
  for(const b of tabs.children){const c=per[b.dataset.g]||0;b.querySelector('.dot').hidden=!c;b.classList.toggle('on',b.dataset.g===activeTab);}
}
function buildList(){
  list.innerHTML='';refs.clear();
  const q=searchQ.toLowerCase();
  if(q){
    let vis=0;
    for(const[id,d]of D){
      const hit=d.label.toLowerCase().includes(q)||d.name.includes(searchQ)||d.ann.toLowerCase().includes(q)||id.includes(q);
      if(!hit)continue;vis++;
      list.appendChild(createRow(d,true).row);
    }
    $('sCt').textContent=vis+'/'+D.size;$('sClr').hidden=false;
    if(!vis){const e=document.createElement('div');e.id='empty';e.innerHTML='<b>无匹配参数</b>换个关键词，或 ✕ 清空恢复分组';list.appendChild(e);}
    refreshRows();return;
  }
  $('sCt').textContent=String(D.size);$('sClr').hidden=true;
  if(activeTab==='sig'){renderSignal(list);return;}
  const g=groups().find(x=>x.id===activeTab);
  if(g&&g.node){
    const tr=document.createElement('div');tr.className='trow';
    tr.innerHTML='<i>类型</i><div class="tseg">'+Object.keys(TYPES).map(k=>`<button data-t="${k}" class="${g.node.type===k?'on':''}">${TYPES[k]}</button>`).join('')+'</div>';
    tr.querySelectorAll('button').forEach(b=>b.addEventListener('click',()=>{
      if(g.node.type===b.dataset.t)return;
      pushUndo(snap(),g.node.name||tagOf(g.node.id)+' 类型→'+TYPES[b.dataset.t]);
      g.node.type=b.dataset.t;
      rebuildChain();curveDirty=true;audioDirty=true;updateDirty();buildList();updateFoot();scheduleSave();
    }));
    list.appendChild(tr);
  }
  for(const[id,d]of D)if(d.g===activeTab)list.appendChild(createRow(d,false).row);
  refreshRows();
}
function createRow(d,withTag){
  const row=document.createElement('div');row.className='row'+(d.live?'':' cmp');row.dataset.id=d.id;
  if(withTag){const gt=document.createElement('span');gt.className='gt';const g=groups().find(x=>x.id===d.g);gt.textContent=g?(g.node?g.tag:g.tag):'';row.appendChild(gt);}
  const rl=document.createElement('span');rl.className='rl';rl.textContent=d.label;row.appendChild(rl);
  const r={row,rl};
  if(d.type==='range'){
    const t=document.createElement('div');t.className='track';
    const dt=document.createElement('div');dt.className='dt';dt.style.left=(v2p(d,d.def)*100)+'%';
    const f=document.createElement('div');f.className='tf';const th=document.createElement('div');th.className='tt';
    t.append(dt,f,th);row.appendChild(t);r.track=t;r.tf=f;r.tt=th;
  }else if(d.type==='toggle'){
    const b=document.createElement('button');b.className='tgl';b.innerHTML='<span class="kn"></span>';row.appendChild(b);r.tgl=b;
  }else{
    const s=document.createElement('select');s.className='tsel';
    d.options.forEach((o,i)=>{const op=document.createElement('option');op.value=o;op.textContent=d.labels?d.labels[i]:(d.id==='c.os'?'×'+o:o);s.appendChild(op);});
    s.addEventListener('change',()=>setVal(d.id,s.value));row.appendChild(s);r.sel=s;
  }
  const rv=document.createElement('span');rv.className='rv';
  const b=document.createElement('b'),i=document.createElement('i');i.textContent=d.unit;rv.append(b,i);row.appendChild(rv);
  r.rv=rv;r.rvB=b;
  const rst=document.createElement('button');rst.className='rst';rst.textContent='↺';rst.title='复位 '+fmtVal(d,d.def);
  rst.addEventListener('click',e=>{e.stopPropagation();setVal(d.id,d.def);});
  row.appendChild(rst);
  refs.set(d.id,r);
  return r;
}
function updateRow(id){
  const d=D.get(id),r=refs.get(id);if(!d||!r)return;
  const v=values[id];
  const nd=d.node?nodes.find(n=>n.id===d.g):null;
  const off=nd&&((d.id.endsWith('.gain')&&NOGAIN[nd.type])||(d.id.endsWith('.order')&&!ORDERONLY[nd.type]));
  r.row.classList.toggle('off',!!off);
  if(d.type==='range'){const p=v2p(d,v)*100;r.tf.style.width=p+'%';r.tt.style.left=p+'%';r.rvB.textContent=off?'—':fmtVal(d,v);}
  else if(d.type==='toggle'){r.tgl.classList.toggle('on',!!v);r.rvB.textContent=fmtVal(d,v);}
  else{r.sel.value=String(v);r.rvB.textContent=off?'—':'';}
  const dirty=baseline.v[id]!==values[id];
  r.row.classList.toggle('dirty',dirty);
  r.rv.title=dirty?`基线 ${fmtVal(d,baseline.v[id]??d.def)} → ${fmtVal(d,v)}`:'点按键入 · 双击复位';
}
function refreshRows(){for(const id of refs.keys())updateRow(id);}
function updateDirty(){
  let n=0;const per=dirtyPer();
  for(const[id]of D)if(baseline.v[id]!==values[id])n++;
  for(const id in baseline.v)if(!D.has(id))n++;
  for(const nd of nodes){const b=baseline.nodes.find(m=>m.id===nd.id);if(b&&(b.enabled!==nd.enabled||b.type!==nd.type||(b.name||'')!==(nd.name||'')))n++;}
  if(!chainSame(chainCfg,baseline.chain))n++;
  dirtyCount=n;
  $('svCt').textContent='('+n+')';$('btnSave').disabled=!n;$('btnDiscard').disabled=!n;
  syncTabDots(per);syncPatchChip();diagDirty=true;
}
function updateCounts(){$('pc').textContent=D.size;$('nc').textContent=nodes.length;$('nCt').textContent=nodes.length;
  $('nMinus').disabled=nodes.length<=1;$('btnDel').disabled=nodes.length<=1;$('nPlus').disabled=nodes.length>=MAX_NODES;
  if(!searchQ)$('sCt').textContent=String(D.size);}
function updateFoot(){
  const n=nodes.find(m=>m.id===sel);if(!n)return;
  $('ntag').textContent=labelOf(n);
  $('fVal').textContent=fmtF(values[n.id+'.freq']);
  const g=NOGAIN[n.type]?0:values[n.id+'.gain'];
  $('gVal').textContent=NOGAIN[n.type]?'—':(g>0?'+':'')+fmtdB(g)+' dB';
  $('qVal').textContent=trimN(values[n.id+'.q'],2);
  $('btnPwr').classList.toggle('off',!n.enabled);
  $('btnSolo').classList.toggle('on',view.solo===n.id);
  $('btnMulti').classList.toggle('on',view.multi);
  $('btnFine').classList.toggle('on',view.fine);
  $('outv').textContent=fmtdB(view.bypass?0:(values['c.trim']??-1.2));
  $('bSolo').hidden=!view.solo;
  if(view.solo){const sn=nodes.find(m=>m.id===view.solo);$('bSolo').textContent='SOLO '+(sn?labelOf(sn):'');}
  const zoomed=view.fLo>20.5||view.fHi<19950||Math.abs(view.dBc)>.01||view.range!==6;
  $('winChip').hidden=!zoomed;
  if(zoomed)$('winChip').textContent=fmtF(view.fLo)+'–'+fmtF(view.fHi)+' · ±'+trimN(view.range,1)+' ⤢';
  document.querySelectorAll('.rb').forEach(x=>x.classList.toggle('on',+x.dataset.r===view.range));
  $('bulk').hidden=!(view.multi&&selSet.size>=2);
  $('bulkN').textContent=selSet.size+' 选';
}
function selectNode(id,switchTab){
  sel=id;
  if(!view.multi)selSet=new Set([id]);else selSet.add(id);
  curveDirty=true;updateFoot();
  if(switchTab){activeTab=id;buildList();buildTabs();const b=tabs.querySelector(`[data-g="${id}"]`);b&&b.scrollIntoView({inline:'nearest',block:'nearest'});}
}

/* ---------- mutation / undo / history ---------- */
let saveT=null;
function scheduleSave(){clearTimeout(saveT);saveT=setTimeout(()=>{const s=snap();LS.set('x176.session',s);capturePatch();if(project)LS.set(PROJ_KEY,project);},1200);}
function setVal(id,v,mode='push',label){
  const d=D.get(id);if(!d)return false;
  if(d.type==='select'){v=d.str?String(v):+v;if(!d.options.includes(v))return false;}
  else if(d.type==='toggle')v=v?1:0;
  else{if(!isFinite(v))return false;if(id.endsWith('.freq'))v=snapFreq(v);v=clamp(rStep(d,v),d.min,d.max);}
  if(values[id]===v)return false;
  const old=values[id];
  if(mode==='push')pushUndo(snap(),label||`${d.label} ${fmtVal(d,old)}→${fmtVal(d,v)}`);
  values[id]=v;updateRow(id);updateDirty();curveDirty=true;audioDirty=true;diagDirty=true;
  if(id===sel+'.freq'||id===sel+'.gain'||id===sel+'.q'||id==='c.trim')updateFoot();
  if(id.endsWith('.order'))rebuildChain();
  if(id==='c.seed'&&AC)rebuildNoise();
  if(id==='t.ref'||id==='t.spec'||id==='t.phase'||id==='t.scurve'||id==='t.cursor'||id==='t.peaks')syncLegend();
  scheduleSave();
  return true;
}
function anyDiff(s){
  for(const k in values)if(values[k]!==s.v[k])return true;
  for(const k in s.v)if(values[k]!==s.v[k])return true;
  if(!chainSame(chainCfg,s.chain))return true;
  if(nodes.length!==s.nodes.length)return true;
  for(let i=0;i<nodes.length;i++)if(nodes[i].id!==s.nodes[i].id||nodes[i].enabled!==s.nodes[i].enabled||nodes[i].type!==s.nodes[i].type||(nodes[i].name||'')!==(s.nodes[i].name||''))return true;
  return false;
}
function pushUndo(s,label){undoStack.push({snap:s,label:label||'编辑',time:ts()});if(undoStack.length>120)undoStack.shift();redoStack.length=0;syncUR();renderHist();}
function syncUR(){$('btnUndo').disabled=!undoStack.length;$('btnRedo').disabled=!redoStack.length;$('histN').textContent=undoStack.length;}
function restore(s){
  values={...s.v};nodes=cloneN(s.nodes);
  chainCfg=cloneChain(s.chain);
  nodeSeq=Math.max(nodeSeq,...nodes.map(n=>parseInt(n.id.slice(1))||0));
  sel=nodes.some(n=>n.id===s.sel)?s.sel:nodes[0].id;
  selSet=new Set([sel]);
  activeTab=groups().some(g=>g.id===s.tab)?s.tab:sel;
  if(view.solo&&!nodes.some(n=>n.id===view.solo))view.solo=null;
  rebuildDefs();
  /* 规范化：补齐缺失键、校验类型/范围，剔除无效键（ hardened session / JSON restore ） */
  for(const k of Object.keys(values))if(!D.has(k))delete values[k];
  for(const[id,d]of D){
    let v=values[id];
    if(v===undefined||v===null){values[id]=d.def;continue;}
    if(d.type==='select'){const cv=d.str?String(v):+v;values[id]=d.options.includes(cv)?cv:d.def;}
    else if(d.type==='toggle')values[id]=v?1:0;
    else{v=+v;values[id]=isFinite(v)?clamp(rStep(d,v),d.min,d.max):d.def;}
  }
  buildTabs();buildList();rebuildChain();
  updateCounts();updateDirty();updateFoot();syncLegend();curveDirty=true;audioDirty=true;syncUR();scheduleSave();
}
function undo(){if(!undoStack.length)return;redoStack.push({snap:snap(),label:'重做点',time:ts()});restore(undoStack.pop().snap);renderHist();}
function redo(){if(!redoStack.length)return;undoStack.push({snap:snap(),label:'撤销点',time:ts()});restore(redoStack.pop().snap);renderHist();}
let coalS=null,coalT=null,coalLabel='';
function coal(label){if(!coalS)coalS=snap();coalLabel=label||coalLabel;clearTimeout(coalT);coalT=setTimeout(()=>{if(coalS&&anyDiff(coalS))pushUndo(coalS,coalLabel);coalS=null;coalLabel='';},500);}
function renderHist(){
  const box=$('histList');box.innerHTML='';
  const cur=document.createElement('div');cur.className='hrow cur';cur.innerHTML='<i>现在</i><span>当前编辑状态</span>';box.appendChild(cur);
  for(let i=undoStack.length-1;i>=0;i--){
    const e=undoStack[i],b=document.createElement('button');b.className='hrow';
    b.innerHTML=`<i>${e.time}</i><span></span>`;b.querySelector('span').textContent=e.label;
    b.addEventListener('click',()=>{redoStack.push({snap:snap(),label:'跳转前',time:ts()});undoStack.length=i;restore(e.snap);renderHist();toast('已跳转到历史点','info');});
    box.appendChild(b);
  }
  if(!undoStack.length){const d=document.createElement('div');d.className='note';d.textContent='暂无编辑记录';box.appendChild(d);}
}

/* ---------- structure ---------- */
function addNode(f,g,src){
  if(nodes.length>=MAX_NODES){toast('最多 '+MAX_NODES+' 个节点','warn');return null;}
  pushUndo(snap(),'添加节点');
  const id='n'+(++nodeSeq);
  const d=src?{...src.d,order:src.d.order||12}:{freq:parseFloat(clamp(snapFreq(f),20,20000).toFixed(1)),gain:parseFloat(clamp(g,-12,12).toFixed(2)),q:1,mid:1,side:1,mode:'st',order:12};
  const n={id,enabled:true,type:src?src.type:'bell',name:src?(src.name||'')+'副本':'',d};
  nodes.push(n);
  for(const k of['freq','gain','q','order','mid','side','mode'])values[id+'.'+k]=d[k];
  rebuildDefs();rebuildChain();updateCounts();updateDirty();selectNode(id,true);scheduleSave();
  toast('已添加 '+labelOf(n),'info');
  return n;
}
function removeNode(id,quiet){
  if(nodes.length<=1){if(!quiet)toast('至少保留 1 个节点','warn');return;}
  if(!quiet)pushUndo(snap(),'删除 '+tagOf(id));
  const tag=tagOf(id),i=nodes.findIndex(n=>n.id===id);
  nodes.splice(i,1);
  for(const k of Object.keys(values))if(k.startsWith(id+'.'))delete values[k];
  selSet.delete(id);
  if(sel===id)sel=nodes[Math.min(i,nodes.length-1)].id;
  if(!selSet.size)selSet=new Set([sel]);
  if(activeTab===id)activeTab=sel;
  if(view.solo===id)view.solo=null;
  rebuildDefs();buildTabs();buildList();rebuildChain();updateCounts();updateDirty();updateFoot();scheduleSave();
  if(!quiet)toast('已删除 '+tag,'info',()=>undo());
}
function toggleNode(id){
  const n=nodes.find(m=>m.id===id);if(!n)return;
  pushUndo(snap(),labelOf(n)+(n.enabled?' 停用':' 启用'));
  n.enabled=!n.enabled;
  buildList();updateDirty();updateFoot();curveDirty=true;audioDirty=true;vib(8);scheduleSave();
}
function setSolo(id){
  view.solo=view.solo===id?null:id;
  audioDirty=true;curveDirty=true;updateFoot();vib(10);
  if(view.solo)toast('独奏 '+labelOf(nodes.find(n=>n.id===id))+' · 带通试听，不改参数','info');
}
function copyParams(id){
  const n=nodes.find(m=>m.id===id);if(!n)return;
  nodeClip={type:n.type,d:{...n.d},vals:{freq:values[id+'.freq'],gain:values[id+'.gain'],q:values[id+'.q'],order:values[id+'.order'],mid:values[id+'.mid'],side:values[id+'.side'],mode:values[id+'.mode']}};
  toast('已复制 '+labelOf(n)+' 参数','info');
}
function pasteParams(id){
  if(!nodeClip){toast('剪贴板为空','warn');return;}
  pushUndo(snap(),'粘贴参数→'+tagOf(id));
  const n=nodes.find(m=>m.id===id);n.type=nodeClip.type;
  for(const k in nodeClip.vals)setVal(id+'.'+k,nodeClip.vals[k],'none');
  rebuildChain();buildList();updateDirty();updateFoot();curveDirty=true;audioDirty=true;scheduleSave();
  toast('已粘贴到 '+labelOf(n),'ok');
}

/* ---------- RBJ ---------- */
const SR=()=>values['c.sr'];
const butterQ=(ord,i)=>1/(2*Math.cos((2*i+1)*Math.PI/(2*ord)));
function rbj(type,f,q,g,sr){
  f=clamp(f,1,sr*.49);
  const w=2*Math.PI*f/sr,c=Math.cos(w),s=Math.sin(w);let b0,b1,b2,a0,a1,a2;
  if(type==='peak'){const A=Math.pow(10,g/40),al=s/(2*q);b0=1+al*A;b1=-2*c;b2=1-al*A;a0=1+al/A;a1=-2*c;a2=1-al/A;}
  else if(type==='ls'||type==='hs'){const A=Math.pow(10,g/40),al=s/(2*q)*Math.SQRT2,sq=2*Math.sqrt(A)*al;
    if(type==='ls'){b0=A*((A+1)-(A-1)*c+sq);b1=2*A*((A-1)-(A+1)*c);b2=A*((A+1)-(A-1)*c-sq);a0=(A+1)+(A-1)*c+sq;a1=-2*((A-1)+(A+1)*c);a2=(A+1)+(A-1)*c-sq;}
    else{b0=A*((A+1)+(A-1)*c+sq);b1=-2*A*((A-1)+(A+1)*c);b2=A*((A+1)+(A-1)*c-sq);a0=(A+1)-(A-1)*c+sq;a1=2*((A-1)+(A+1)*c);a2=(A+1)-(A-1)*c-sq;}}
  else if(type==='hp'){const al=s/(2*q);b0=(1+c)/2;b1=-(1+c);b2=(1+c)/2;a0=1+al;a1=-2*c;a2=1-al;}
  else if(type==='lp'){const al=s/(2*q);b0=(1-c)/2;b1=1-c;b2=(1-c)/2;a0=1+al;a1=-2*c;a2=1-al;}
  else if(type==='notch'){const al=s/(2*q);b0=1;b1=-2*c;b2=1;a0=1+al;a1=-2*c;a2=1-al;}
  else{const al=s/(2*q);b0=al;b1=0;b2=-al;a0=1+al;a1=-2*c;a2=1-al;}
  return{b0:b0/a0,b1:b1/a0,b2:b2/a0,a1:a1/a0,a2:a2/a0};
}
/* 预计算三角表：曲线求值从 O(点数×滤波器×4次三角) 降为查表，16 节点 + 48dB/oct 仍流畅 */
let TR=null;
function buildTrig(){
  const n=freqs.length,sr=SR();
  TR={c1:new Float32Array(n),s1:new Float32Array(n),c2:new Float32Array(n),s2:new Float32Array(n)};
  for(let i=0;i<n;i++){const w=2*Math.PI*freqs[i]/sr;TR.c1[i]=Math.cos(w);TR.s1[i]=Math.sin(w);TR.c2[i]=Math.cos(2*w);TR.s2[i]=Math.sin(2*w);}
}
function cfEval(cf,i){
  const c1=TR.c1[i],s1=TR.s1[i],c2=TR.c2[i],s2=TR.s2[i];
  const nr=cf.b0+cf.b1*c1+cf.b2*c2,ni=-(cf.b1*s1+cf.b2*s2),dr=1+cf.a1*c1+cf.a2*c2,di=-(cf.a1*s1+cf.a2*s2);
  return{mag:20*Math.log10(Math.max(1e-6,Math.sqrt((nr*nr+ni*ni)/Math.max(1e-12,dr*dr+di*di)))),ph:Math.atan2(ni,nr)-Math.atan2(di,dr)};
}
const eff=()=>view.bypass?{v:values,nodes,bypass:true,chain:chainCfg}:view.compare?{v:baseline.v,nodes:baseline.nodes,bypass:false,chain:baseline.chain}:{v:values,nodes,bypass:false,chain:chainCfg};
function chainF(E,side){
  const F=[],v=E.v,sr=SR();if(E.bypass)return F;
  const byp=(E.chain&&E.chain.byp)||chainCfg.byp;
  const eqOff=!!byp.eq,toneOff=!!byp.tone;
  const lc=eqOff?20:v['t.lowcut']??20,hc=eqOff?20000:v['t.highcut']??20000;
  if(lc>20.5)F.push(rbj('hp',lc,.7071,0,sr));
  if(!eqOff)for(const n of E.nodes){
    if(!n.enabled)continue;
    const f=v[n.id+'.freq']??n.d.freq,q=v[n.id+'.q']??n.d.q,mode=v[n.id+'.mode']??n.d.mode;
    if(side&&mode==='m')continue;if(!side&&mode==='s')continue;
    if(NOGAIN[n.type]){
      const ord=ORDERONLY[n.type]?(v[n.id+'.order']??n.d.order??12):12;
      for(let i=0;i<ord/12;i++)F.push(rbj(n.type,f,clamp(butterQ(ord,i)*(q/.7071),.05,20),0,sr));
    }else{
      const g=(v[n.id+'.gain']??n.d.gain)*macroFor(f,v)*(side?(v[n.id+'.side']??n.d.side):(v[n.id+'.mid']??n.d.mid));
      if(Math.abs(g)>.005)F.push(rbj(n.type==='bell'?'peak':n.type,f,q,g,sr));
    }
  }
  if(hc<19900)F.push(rbj('lp',hc,.7071,0,sr));
  if(!toneOff){
    const ti=v['t.tilt']??0;if(Math.abs(ti)>.01){F.push(rbj('ls',150,.7,-ti*3,sr));F.push(rbj('hs',1500,.7,ti*3,sr));}
    const wa=v['t.warm']??0;if(wa>.01)F.push(rbj('ls',180,.7,wa,sr));
    const ai=v['t.air']??0;if(ai>.01)F.push(rbj('hs',12000,.7,ai,sr));
    const si=v['t.sib']??0;if(si>.01)F.push(rbj('peak',6800,3.5,-si,sr));
  }
  if(side){const mb=v['t.mono']??20;if(mb>20.5)F.push(rbj('hp',mb,.7071,0,sr));}
  return F;
}
let freqs=new Float32Array(0),aMain=null,aRef=null,aBell=null,aPhase=null,aSide=null;
function makeF(n){const a=new Float32Array(n);for(let i=0;i<n;i++)a[i]=20*Math.pow(10,3*i/(n-1));return a;}
function magArr(F,ex=0){if(!TR)buildTrig();const a=new Float32Array(freqs.length);for(let i=0;i<freqs.length;i++){let d=ex;for(const cf of F)d+=cfEval(cf,i).mag;a[i]=clamp(d,-60,60);}return a;}
function phaseArr(F){
  if(!TR)buildTrig();
  const a=new Float32Array(freqs.length);let acc=0,prev=0;
  for(let i=0;i<freqs.length;i++){let p=0;for(const cf of F)p+=cfEval(cf,i).ph;
    if(i){let d=p-prev;while(d>Math.PI)d-=2*Math.PI;while(d<-Math.PI)d+=2*Math.PI;acc+=d;}
    prev=p;a[i]=acc*180/Math.PI;}
  return a;
}
function recompute(){
  freqs=makeF(values['t.res']);
  buildTrig();
  const E=eff();
  aMain=magArr(chainF(E,false));
  const other=view.compare?{v:values,nodes,bypass:false}:{v:baseline.v,nodes:baseline.nodes,bypass:false};
  aRef=magArr(chainF(other,false));
  aPhase=values['t.phase']?phaseArr(chainF(E,false)):null;
  aSide=values['t.scurve']?magArr(chainF(E,true)):null;
  aBell=null;
  const en=E.nodes.find(n=>n.id===sel);
  if(en&&en.enabled&&!E.bypass){
    const f=E.v[sel+'.freq']??en.d.freq,g=NOGAIN[en.type]?0:(E.v[sel+'.gain']??0)*macroFor(f,E.v)*(E.v[sel+'.mid']??1);
    if(NOGAIN[en.type]){
      const ord=ORDERONLY[en.type]?(E.v[sel+'.order']??en.d.order??12):12,q=E.v[sel+'.q']??1,FS=[];
      for(let i=0;i<ord/12;i++)FS.push(rbj(en.type,f,clamp(butterQ(ord,i)*(q/.7071),.05,20),0,SR()));
      aBell=magArr(FS);
    }else if(Math.abs(g)>.005)aBell=magArr([rbj(en.type==='bell'?'peak':en.type,f,E.v[sel+'.q']??1,g,SR())]);
  }
  curveDirty=false;
}
function curveAt(f){if(!aMain||!freqs.length)return 0;const p=clamp(Math.log10(f/20)/3,0,1)*(freqs.length-1),i=Math.floor(p),t=p-i;return aMain[i]*(1-t)+aMain[Math.min(i+1,freqs.length-1)]*t;}

/* ---------- local audio ---------- */
let AC=null,AU=null,chain={nodes:null,fM:{},fS:{}},audioFailed=false,running=false,freqBytes=null,tdL=null,tdR=null;
let localNoiseStopped=false;
const driveCurve=(()=>{const c=new Float32Array(1024),k=Math.tanh(2.5);for(let i=0;i<1024;i++)c[i]=Math.tanh(2.5*(i/511.5-1))/k;return c;})();
function pinkBuf(seed){
  const sr=AC.sampleRate,len=sr*2|0,fade=512,buf=AC.createBuffer(1,len,sr),d=buf.getChannelData(0),rnd=mulberry32(seed);
  let b0=0,b1=0,b2=0,b3=0,b4=0,b5=0,b6=0;const tmp=new Float32Array(len+fade);
  for(let i=0;i<len+fade;i++){const w=rnd()*2-1;b0=.99886*b0+w*.0555179;b1=.99332*b1+w*.0750759;b2=.969*b2+w*.153852;b3=.8665*b3+w*.3104856;b4=.55*b4+w*.5329522;b5=-.7616*b5-w*.016898;tmp[i]=(b0+b1+b2+b3+b4+b5+b6+w*.5362)*.11;b6=w*.115926;}
  for(let i=0;i<len;i++)d[i]=i<fade?tmp[i]*(i/fade)+tmp[len+i]*(1-i/fade):tmp[i];
  return buf;
}
function stopLocalNoise(){
  if(localNoiseStopped)return;
  localNoiseStopped=true;
  try{
    if(AU){
      if(AU.srcL){AU.srcL.stop();AU.srcL.disconnect();AU.srcL=null;}
      if(AU.srcR){AU.srcR.stop();AU.srcR.disconnect();AU.srcR=null;}
      if(AU.mg2)AU.mg2.disconnect();
    }
  }catch(_){}
  running=false;
  const h=$('aHint');if(h)h.hidden=true;
}
function rebuildNoise(){
  if(!AC||localNoiseStopped)return;
  for(const k of['srcL','srcR'])if(AU[k]){try{AU[k].stop();AU[k].disconnect();}catch(_){}}
  const s=Math.round(values['c.seed']);
  AU.srcL=AC.createBufferSource();AU.srcL.buffer=pinkBuf(s);AU.srcL.loop=true;AU.srcL.connect(AU.inL);AU.srcL.start();
  AU.srcR=AC.createBufferSource();AU.srcR.buffer=pinkBuf(s+101);AU.srcR.loop=true;AU.srcR.connect(AU.inR);AU.srcR.start();
}
function ensureAudio(){
  if(audioFailed)return;
  if(bridge.active())return;          // 已有真实引擎音频：不再启动本地测试噪声
  if(AC){if(AC.state==='suspended')AC.resume();return;}
  try{AC=new(window.AudioContext||window.webkitAudioContext)();}catch(_){audioFailed=true;$('aHint').hidden=true;return;}
  const g=x=>{const n=AC.createGain();n.gain.value=x;return n;};
  AU={inL:g(1),inR:g(1),mEnc:g(.5),sPos:g(.5),sNeg:g(-.5),sSum:g(1),decL:g(1),decR:g(1),sInv:g(-1),wetL:g(1),wetR:g(1),dryL:g(0),dryR:g(0),busL:g(1),busR:g(1),outL:g(1),outR:g(1),monL:g(.7),monR:g(.7),soloG:g(0),soloM:g(1),soloS:g(0),
    cIn:g(1),cMake:g(1),cWet:g(0),cDryL:g(1),cDryR:g(1)};
  AU.cMerge=AC.createChannelMerger(2);AU.cSplit=AC.createChannelSplitter(2);
  AU.cComp=AC.createDynamicsCompressor();
  AU.cComp.threshold.value=-18;AU.cComp.ratio.value=3;AU.cComp.knee.value=6;AU.cComp.attack.value=.012;AU.cComp.release.value=.18;
  AU.soloBp=AC.createBiquadFilter();AU.soloBp.type='bandpass';AU.soloBp.Q.value=1.5;
  AU.mg=AC.createChannelMerger(2);AU.mg2=AC.createChannelMerger(2);AU.sp=AC.createChannelSplitter(2);
  AU.lim=AC.createDynamicsCompressor();AU.lim.threshold.value=-.3;AU.lim.knee.value=0;AU.lim.ratio.value=20;AU.lim.attack.value=.002;AU.lim.release.value=.08;
  AU.anL=AC.createAnalyser();AU.anR=AC.createAnalyser();
  for(const a of[AU.anL,AU.anR]){a.fftSize=4096;a.smoothingTimeConstant=.8;a.minDecibels=-90;a.maxDecibels=-6;}
  freqBytes=new Uint8Array(AU.anL.frequencyBinCount);tdL=new Float32Array(AU.anL.fftSize);tdR=new Float32Array(AU.anR.fftSize);
  AU.inL.connect(AU.mEnc);AU.inR.connect(AU.mEnc);AU.inL.connect(AU.sPos);AU.inR.connect(AU.sNeg);AU.sPos.connect(AU.sSum);AU.sNeg.connect(AU.sSum);
  AU.sInv.connect(AU.decR);AU.decL.connect(AU.wetL);AU.decR.connect(AU.wetR);AU.inL.connect(AU.dryL);AU.inR.connect(AU.dryR);
  /* solo 源跟随节点 M/S 模式：soloM/soloS 两路增益选择 */
  AU.mEnc.connect(AU.soloM);AU.sSum.connect(AU.soloS);AU.soloM.connect(AU.soloBp);AU.soloS.connect(AU.soloBp);
  AU.soloBp.connect(AU.soloG);AU.soloG.connect(AU.busL);AU.soloG.connect(AU.busR);
  AU.wetL.connect(AU.busL);AU.dryL.connect(AU.busL);AU.wetR.connect(AU.busR);AU.dryR.connect(AU.busR);
  AU.busL.connect(AU.cMerge,0,0);AU.busR.connect(AU.cMerge,0,1);
  AU.cMerge.connect(AU.cIn);AU.cIn.connect(AU.cComp);AU.cComp.connect(AU.cMake);AU.cMake.connect(AU.cWet);
  AU.cWet.connect(AU.cSplit);AU.cSplit.connect(AU.outL,0);AU.cSplit.connect(AU.outR,1);
  AU.busL.connect(AU.cDryL);AU.busR.connect(AU.cDryR);AU.cDryL.connect(AU.outL);AU.cDryR.connect(AU.outR);
  AU.outL.connect(AU.mg,0,0);AU.outR.connect(AU.mg,0,1);
  AU.mg.connect(AU.lim);AU.lim.connect(AU.sp);AU.sp.connect(AU.anL,0);AU.sp.connect(AU.anR,1);
  AU.anL.connect(AU.monL);AU.anR.connect(AU.monR);AU.monL.connect(AU.mg2,0,0);AU.monR.connect(AU.mg2,0,1);AU.mg2.connect(AC.destination);
  rebuildNoise();rebuildChain();applyAudio();
  AC.onstatechange=()=>{running=AC.state==='running';$('aHint').hidden=running;if(running)audioDirty=true;};
  AC.resume();
}
function rebuildChain(){
  if(!AC)return;
  const E=eff();
  if(chain.nodes){
    for(const nd of chain.nodes){try{nd.disconnect();}catch(_){}}
    /* 只断开本链路的边，保留 mEnc→soloM / sSum→soloS 的独奏通路 */
    try{if(chain.hp)AU.mEnc.disconnect(chain.hp);}catch(_){}
    try{if(chain.hpS)AU.sSum.disconnect(chain.hpS);}catch(_){}
  }
  const C={nodes:[],fM:{},fS:{}};
  const mk=(t,f,q,g)=>{const b=AC.createBiquadFilter();b.type=t;b.frequency.value=clamp(f,10,AC.sampleRate*.49);b.Q.value=q;b.gain.value=g;C.nodes.push(b);return b;};
  const gn=x=>{const n=AC.createGain();n.gain.value=x;C.nodes.push(n);return n;};
  const bt=t=>t==='bell'?'peaking':t==='ls'?'lowshelf':t==='hs'?'highshelf':t==='hp'?'highpass':t==='lp'?'lowpass':'notch';
  C.hp=mk('highpass',20,.7071,0);C.lp=mk('lowpass',20000,.7071,0);
  C.tLo=mk('lowshelf',150,.7,0);C.tHi=mk('highshelf',1500,.7,0);C.warm=mk('lowshelf',180,.7,0);C.air=mk('highshelf',12000,.7,0);C.sib=mk('peaking',6800,3.5,0);
  C.hpS=mk('highpass',20,.7071,0);C.width=gn(1);C.dIn=gn(1);C.sh=AC.createWaveShaper();C.sh.curve=driveCurve;C.sh.oversample='2x';C.nodes.push(C.sh);
  C.dWet=gn(0);C.dDry=gn(1);C.dSum=gn(1);
  const sections=n=>ORDERONLY[n.type]?Math.max(1,Math.round((E.v[n.id+'.order']??n.d.order??12)/12)):1;
  let prev=C.hp;
  for(const n of E.nodes){
    const arr=[];
    for(let i=0;i<sections(n);i++){const fm=mk(bt(n.type),E.v[n.id+'.freq']??n.d.freq,E.v[n.id+'.q']??n.d.q,0);prev.connect(fm);prev=fm;arr.push(fm);}
    C.fM[n.id]=arr;
  }
  prev.connect(C.lp);C.lp.connect(C.tLo);C.tLo.connect(C.tHi);C.tHi.connect(C.warm);C.warm.connect(C.air);C.air.connect(C.sib);
  C.sib.connect(C.dIn);C.dIn.connect(C.sh);C.sh.connect(C.dWet);C.dIn.connect(C.dDry);C.dWet.connect(C.dSum);C.dDry.connect(C.dSum);
  let ps=C.hpS;
  for(const n of E.nodes){
    const arr=[];
    for(let i=0;i<sections(n);i++){const fs=mk(bt(n.type),E.v[n.id+'.freq']??n.d.freq,E.v[n.id+'.q']??n.d.q,0);ps.connect(fs);ps=fs;arr.push(fs);}
    C.fS[n.id]=arr;
  }
  ps.connect(C.width);
  AU.mEnc.connect(C.hp);AU.sSum.connect(C.hpS);
  C.dSum.connect(AU.decL);C.dSum.connect(AU.decR);C.width.connect(AU.decL);C.width.connect(AU.sInv);
  chain=C;audioDirty=true;
}
function applyAudio(){
  if(!AC)return;
  const E=eff(),v=E.v,t=AC.currentTime,bp=E.bypass;
  const cb=(E.chain&&E.chain.byp)||chainCfg.byp;
  const P=(p,x,tc=.02)=>{try{p.setTargetAtTime(x,t,tc);}catch(_){p.value=x;}};
  for(const n of E.nodes){
    const fms=chain.fM[n.id],fss=chain.fS[n.id];if(!fms||!fss)continue;
    const on=n.enabled&&!bp&&!cb.eq;
    const f=v[n.id+'.freq']??n.d.freq,q=v[n.id+'.q']??n.d.q,mode=v[n.id+'.mode']??n.d.mode;
    const g=NOGAIN[n.type]?0:(v[n.id+'.gain']??n.d.gain)*macroFor(f,v);
    const ord=ORDERONLY[n.type]?(v[n.id+'.order']??n.d.order??12):12;
    /* 切型/陷波在 停用·旁通·通道排除 时切为 allpass(Q→0)：幅频严格平直，真正直通 */
    const setPath=(arr,active,gmul)=>{
      if(NOGAIN[n.type]){
        arr.forEach((b,i)=>{
          if(active){b.type=n.type==='hp'?'highpass':n.type==='lp'?'lowpass':'notch';P(b.frequency,f);P(b.Q,clamp(butterQ(ord,i)*(q/.7071),.05,20));}
          else{b.type='allpass';P(b.frequency,f);P(b.Q,.0001);}
        });
      }else{
        const b=arr[0];P(b.frequency,f);P(b.Q,q);P(b.gain,active?g*gmul:0);
      }
    };
    setPath(fms,on&&mode!=='s',v[n.id+'.mid']??n.d.mid);
    setPath(fss,on&&mode!=='m',v[n.id+'.side']??n.d.side);
  }
  const toneOff=bp||cb.tone;
  P(chain.hp.frequency,cb.eq||bp?20:(v['t.lowcut']??20));P(chain.lp.frequency,cb.eq||bp?20000:(v['t.highcut']??20000));
  const ti=toneOff?0:(v['t.tilt']??0);P(chain.tLo.gain,-ti*3);P(chain.tHi.gain,ti*3);
  P(chain.warm.gain,toneOff?0:(v['t.warm']??0));P(chain.air.gain,toneOff?0:(v['t.air']??0));P(chain.sib.gain,toneOff?0:-(v['t.sib']??0));
  const dr=bp||cb.drive?0:(v['t.drive']??0)/100;P(chain.dIn.gain,1+dr*3);P(chain.dWet.gain,dr);P(chain.dDry.gain,1-dr);
  P(chain.hpS.frequency,bp?20:(v['t.mono']??20));P(chain.width.gain,bp?1:(v['t.width']??1));
  /* v4 动态模块：立体声链接压缩 + 并行混合 + 补偿；旁通时全干 */
  const dynOn=!bp&&!cb.dyn;
  const dmix=dynOn?clamp((v['d.mix']??100)/100,0,1):0;
  P(AU.cDryL.gain,1-dmix,.02);P(AU.cDryR.gain,1-dmix,.02);P(AU.cWet.gain,dmix,.02);
  P(AU.cIn.gain,1,.02);
  P(AU.cComp.threshold,v['d.thr']??-18,.05);P(AU.cComp.ratio,v['d.ratio']??3,.05);
  P(AU.cComp.knee,v['d.knee']??6,.05);P(AU.cComp.attack,clamp((v['d.atk']??12)/1000,.001,.1),.05);
  P(AU.cComp.release,clamp((v['d.rel']??180)/1000,.01,1),.05);
  P(AU.cMake.gain,dynOn?dB2lin(v['d.mk']??4):1,.05);
  const outg=dB2lin(bp?0:(v['c.trim']??-1.2));P(AU.outL.gain,outg);P(AU.outR.gain,outg);
  const solo=view.solo&&!bp?E.nodes.find(n=>n.id===view.solo):null;
  const wet=solo?0:bp?0:1;
  P(AU.wetL.gain,wet);P(AU.wetR.gain,wet);P(AU.dryL.gain,0);P(AU.dryR.gain,0);
  P(AU.soloG.gain,solo?1:0,.03);
  if(solo){
    P(AU.soloBp.frequency,v[solo.id+'.freq']??solo.d.freq);P(AU.soloBp.Q,clamp((v[solo.id+'.q']??1)*1.5,.3,8));
    const sOnly=(v[solo.id+'.mode']??solo.d.mode)==='s';
    P(AU.soloM.gain,sOnly?0:1,.02);P(AU.soloS.gain,sOnly?1:0,.02);
  }
  const mon=monitorOn?.7:0;P(AU.monL.gain,mon,.03);P(AU.monR.gain,mon,.03);
  P(AU.lim.threshold,cb.lim?0:(v['c.limit']??-.3));
  P(AU.lim.ratio,cb.lim?1:20);
  AU.anL.smoothingTimeConstant=AU.anR.smoothingTimeConstant=clamp(v['t.ssmooth']??.8,0,.95);
  audioDirty=false;
}

/* ---------- bridge + FFT ---------- */
const NB=48,FFT_N=2048;
const hann=(()=>{const h=new Float32Array(FFT_N);for(let i=0;i<FFT_N;i++)h[i]=.5*(1-Math.cos(2*Math.PI*i/(FFT_N-1)));return h;})();
const bandEdges=(()=>{const e=[];for(let i=0;i<=NB;i++)e.push(20*Math.pow(10,3*i/NB));return e;})();
function fftBands(samples,sr){
  const re=new Float32Array(FFT_N),im=new Float32Array(FFT_N);
  for(let i=0;i<FFT_N;i++)re[i]=samples[i]*hann[i];
  for(let i=1,j=0;i<FFT_N;i++){let bit=FFT_N>>1;for(;j&bit;bit>>=1)j^=bit;j^=bit;if(i<j){const t=re[i];re[i]=re[j];re[j]=t;}}
  for(let len=2;len<=FFT_N;len<<=1){const ang=-2*Math.PI/len,wr0=Math.cos(ang),wi0=Math.sin(ang);
    for(let i=0;i<FFT_N;i+=len){let wr=1,wi=0;
      for(let k=0;k<len/2;k++){const a=i+k,b=i+k+len/2,vr=re[b]*wr-im[b]*wi,vi=re[b]*wi+im[b]*wr;
        re[b]=re[a]-vr;im[b]=im[a]-vi;re[a]+=vr;im[a]+=vi;const nw=wr*wr0-wi*wi0;wi=wr*wi0+wi*wr0;wr=nw;}}}
  const out=new Float32Array(NB),binHz=sr/FFT_N;
  for(let b=0;b<NB;b++){const lo=Math.max(1,Math.floor(bandEdges[b]/binHz)),hi=Math.min(FFT_N/2-1,Math.ceil(bandEdges[b+1]/binHz));
    let pk=1e-9;for(let k=lo;k<=hi;k++){const m=Math.sqrt(re[k]*re[k]+im[k]*im[k])*2/FFT_N;if(m>pk)pk=m;}
    out[b]=clamp(20*Math.log10(pk),-90,0);}
  return out;
}
const bridge={last:0,name:'ADB',bands:null,levels:null,ring:new Float32Array(FFT_N),wi:0,filled:0,lastFFT:0,pcmSr:48000,seen:false,packets:0,bytes:0,lastKind:'—',
  ringL:new Float32Array(FFT_N),ringR:new Float32Array(FFT_N),wiL:0,wiR:0,
  corr:0,rms:[-60,-60],spec:null,
  active(){return performance.now()-this.last<1200&&(this.bands||this.filled>=FFT_N||this.levels);}};
function dbOf(v){return 20*Math.log10(Math.max(1e-6,Math.abs(v)));}
function specStats(bands){
  let sum=0,wsum=0,lf=0,hf=0,peak=-999,peakI=0;
  for(let i=0;i<NB;i++){
    const f=20*Math.pow(1000,i/(NB-1)),e=Math.pow(10,bands[i]/20);
    sum+=e;wsum+=f*e;
    if(bands[i]>peak){peak=bands[i];peakI=i;}
    if(f<200)lf+=e;else if(f>4000)hf+=e;
  }
  return {centroid:sum>1e-12?wsum/sum:0,
    tilt:20*Math.log10((hf+1e-9)/(lf+1e-9)),
    peakHz:20*Math.pow(1000,peakI/(NB-1))};
}
window.X176Bridge={
  pushPCM(int16,sr){if(!localNoiseStopped)stopLocalNoise();
    const n=int16.length;bridge.pcmSr=sr||48000;
    let pkL=0,pkR=0,sxy=0,sxx=0,syy=0,frames=0;
    for(let i=0;i+1<n;i+=2){
      const l=int16[i]/32768,r=int16[i+1]/32768;
      bridge.ring[bridge.wi]=(l+r)*.5;bridge.wi=(bridge.wi+1)%FFT_N;
      bridge.ringL[bridge.wiL]=l;bridge.wiL=(bridge.wiL+1)%FFT_N;
      bridge.ringR[bridge.wiR]=r;bridge.wiR=(bridge.wiR+1)%FFT_N;
      const al=Math.abs(l),ar=Math.abs(r);
      if(al>pkL)pkL=al;if(ar>pkR)pkR=ar;
      sxy+=l*r;sxx+=l*l;syy+=r*r;frames++;
    }
    bridge.filled=Math.min(FFT_N,bridge.filled+frames);
    bridge.levels=[dbOf(pkL),dbOf(pkR)];
    bridge.rms=[dbOf(Math.sqrt(sxx/Math.max(1,frames))),dbOf(Math.sqrt(syy/Math.max(1,frames)))];
    bridge.corr=sxx>1e-12&&syy>1e-12?sxy/Math.sqrt(sxx*syy):0;
    bridge.seen=true;bridge.packets++;bridge.bytes+=n*2;bridge.lastKind='PCM';
    bridge.last=performance.now();},
  pushPCMB64(b64,sr){const bin=atob(b64),n=bin.length>>1,a=new Int16Array(n);
    for(let i=0;i<n;i++){let v=bin.charCodeAt(i*2)|(bin.charCodeAt(i*2+1)<<8);if(v>32767)v-=65536;a[i]=v;}
    this.pushPCM(a,sr);},
  pushSpectrum(bands){bridge.bands=Float32Array.from(bands).slice(0,NB);bridge.seen=true;bridge.packets++;bridge.lastKind='SPEC';bridge.last=performance.now();},
  pushLevels(l,r){bridge.levels=[l,r];bridge.seen=true;bridge.packets++;bridge.lastKind='LEVEL';bridge.last=performance.now();},
  setSource(name){bridge.name=String(name||'ADB').slice(0,12);bridge.seen=true;bridge.last=performance.now();}
};
let injectTimer=null,injectRnd=null;
function startInject(){stopInject();injectRnd=mulberry32(4242);let b0=0,b1=0,b2=0;
  window.X176Bridge.setSource('注入');
  injectTimer=setInterval(()=>{const n=2400,buf=new Int16Array(n);
    for(let i=0;i<n;i++){const w=injectRnd()*2-1;b0=.99886*b0+w*.0555179;b1=.99332*b1+w*.0750759;b2=.969*b2+w*.153852;
      buf[i]=clamp((b0+b1+b2+w*.5362)*.11*32768*2.2,-32768,32767);}
    window.X176Bridge.pushPCM(buf,48000);},50);
  $('btnInject').classList.add('on');$('btnInject').textContent='停止注入';}
function stopInject(){if(injectTimer){clearInterval(injectTimer);injectTimer=null;}$('btnInject').classList.remove('on');$('btnInject').textContent='注入测试 LIVE';}
$('btnInject').addEventListener('click',()=>injectTimer?stopInject():startInject());
$('btnSim').addEventListener('click',()=>{stopInject();bridge.last=0;bridge.bands=null;bridge.levels=null;bridge.filled=0;});
$('srcBadge').addEventListener('click',()=>{closePops('srcPop');$('srcPop').hidden=!$('srcPop').hidden;});
function srcState(){if(bridge.active())return'bridge';if(running)return'local';return'sim';}
let srcShown='',srcTick=0;
function syncSrcBadge(){const m=srcState(),txt=m==='bridge'?'LIVE·'+bridge.name:'SIM·合成';
  if(txt!==srcShown){srcShown=txt;$('srcTxt').textContent=txt;$('srcBadge').classList.toggle('live',m==='bridge');
    $('srcCur').textContent=m==='bridge'?'LIVE · '+bridge.name+'（X176Bridge）':m==='local'?'SIM · 本地合成（WebAudio 分析）':'SIM · 合成频谱（音频未启动）';}
  if(++srcTick%24===0&&$('srcStat')){
    const age=bridge.seen?Math.max(0,Math.round(performance.now()-bridge.last)):null;
    $('srcStat').textContent=bridge.seen?`遥测 · ${bridge.packets} 包 / ${(bridge.bytes/1024).toFixed(1)} KB · 最近 ${bridge.lastKind} · ${age} ms${age>1200?'（已断流）':''}`:'遥测 · 尚无桥接数据';
  }
}
/* ---------- canvas ---------- */
const cv=$('cv'),cx=cv.getContext('2d'),stage=$('stage');
let W=0,H=0,DR=null,PIN=null,introStart=0;
const pointers=new Map();
const PAD={l:38,t:26,b:20};
const padR=()=>values['t.phase']?34:10;
const plot=()=>({l:PAD.l,t:PAD.t,w:W-PAD.l-padR(),h:H-PAD.t-PAD.b});
const spanLog=()=>Math.log10(view.fHi/view.fLo);
const xF=f=>{const p=plot();return p.l+Math.log10(f/view.fLo)/spanLog()*p.w;};
const yG=g=>{const p=plot();return p.t+(view.range-(g-view.dBc))/(2*view.range)*p.h;};
const fX=x=>{const p=plot();return view.fLo*Math.pow(10,clamp((x-p.l)/p.w,0,1)*spanLog());};
const gY=y=>{const p=plot();return view.dBc+view.range-(y-p.t)/p.h*2*view.range;};
function resetView(){view.fLo=20;view.fHi=20000;view.dBc=0;view.range=6;updateFoot();}
function fit(){const r=stage.getBoundingClientRect();W=Math.max(0,r.width);H=Math.max(0,r.height);
  const dpr=Math.min(2,window.devicePixelRatio||1);cv.width=Math.round(W*dpr);cv.height=Math.round(H*dpr);cx.setTransform(dpr,0,0,dpr,0,0);}
new ResizeObserver(fit).observe(stage);
const INK=a=>`rgba(42,33,24,${a})`,INK2=a=>`rgba(111,96,76,${a})`,RED=a=>`rgba(178,58,42,${a})`,RED2=a=>`rgba(154,45,31,${a})`,AMB=a=>`rgba(185,124,30,${a})`,BLU=a=>`rgba(51,98,143,${a})`;
function freqTicks(){
  const span=spanLog(),out=[];
  const mants=span>1.2?[1,2,5]:span>.5?[1,1.5,2,3,4,5,7]:span>.22?[1,1.2,1.5,2,2.5,3,4,5,6,8]:[1,1.1,1.2,1.4,1.6,1.8,2,2.2,2.5,3,3.5,4,4.5,5,6,7,8,9];
  const d0=Math.floor(Math.log10(view.fLo)),d1=Math.ceil(Math.log10(view.fHi));
  for(let d=d0;d<=d1;d++)for(const m of mants){const f=m*Math.pow(10,d);
    if(f>=view.fLo*.999&&f<=view.fHi*1.001)out.push([f,f>=1000?trimN(f/1000,2)+'k':trimN(f,f<100?1:0)]);}
  /* 深度放大时按像素间距抽稀，避免刻度重叠 */
  const kept=[];let lastX=-1e9;
  for(const t of out){const x=xF(t[0]);if(x-lastX>=30){kept.push(t);lastX=x;}}
  return kept;
}
let specYs=[],specPk=[],specPh=null,bridgeBands=null;
/* v4 分析层：频谱瀑布 / 测量游标 / 峰值标记 */
let sgCv=null,sgCtx=null,sgW=0,sgH=0,sgLast=0,sgBuf=null,sgBufCtx=null;
const CR={a:null,b:null,drag:null};
let crTick=0;
function sgBandsAt(t){
  const out=new Float32Array(NB),mode=srcState(),floor=values['t.sfloor'];
  if(mode==='bridge'&&bridgeBands)return bridgeBands;
  for(let b=0;b<NB;b++){
    const fc=Math.sqrt(bandEdges[b]*bandEdges[b+1]);
    let v;
    if(mode==='local'&&AU){
      if(!freqBytes)continue;
      AU.anL.getByteFrequencyData(freqBytes);
      const bin=clamp(Math.round(fc/(AC.sampleRate/AU.anL.fftSize)),0,freqBytes.length-1);
      v=-90+(freqBytes[bin]/255)*84;
    }else{
      v=-13-3.2*Math.log2(fc/1000)-(fc>8000?(fc-8000)/4000*3:0)+curveAt(fc)*.9+3.4*Math.sin(t*2.1+b*.8)+2.0*Math.sin(t*5.6+b*1.9)+1.3*Math.sin(t*.7+b*2.6);
    }
    out[b]=clamp(v,floor,-4);
  }
  return out;
}
function drawSpectrogram(t){
  if(!values['t.sg']||W<80||H<60)return;
  const p=plot(),w=Math.max(2,Math.floor(p.w)),h=Math.max(2,Math.floor(p.h));
  if(!sgCv){sgCv=document.createElement('canvas');sgCtx=sgCv.getContext('2d');}
  if(sgW!==w||sgH!==h){
    let old=null;
    if(sgW>2&&sgH>2){old=document.createElement('canvas');old.width=sgW;old.height=sgH;old.getContext('2d').drawImage(sgCv,0,0);}
    sgCv.width=w;sgCv.height=h;sgCtx.clearRect(0,0,w,h);
    if(old)sgCtx.drawImage(old,0,0,w,h);
    sgW=w;sgH=h;sgLast=0;
  }
  if(t-sgLast<42)return;
  sgLast=t;
  const sp=Math.max(1,Math.min(4,Math.round(values['t.sgspeed'])));
  if(!sgBuf){sgBuf=document.createElement('canvas');sgBufCtx=sgBuf.getContext('2d');}
  if(sgBuf.width!==w||sgBuf.height!==h){sgBuf.width=w;sgBuf.height=h;}
  sgBufCtx.clearRect(0,0,w,h);
  sgBufCtx.drawImage(sgCv,0,0);
  sgCtx.clearRect(0,0,w,h);
  sgCtx.drawImage(sgBuf,-sp,0);
  const bands=sgBandsAt(t/1000),floor=values['t.sfloor'];
  for(let y=0;y<h;y++){
    const lf=Math.log10(20)+(1-y/(h-1))*3,f=20*Math.pow(10,lf);
    const bp=clamp(Math.log10(f/20)/3,0,1)*(NB-1),bi=Math.floor(bp),bt=bp-bi;
    const v=bands[bi]*(1-bt)+bands[Math.min(NB-1,bi+1)]*bt;
    const a=clamp((v-floor)/(-6-floor),0,1);
    const r=Math.round(198-24*a),g=Math.round(168-96*a),b=Math.round(126-78*a);
    sgCtx.fillStyle=`rgba(${r},${g},${b},${.035+a*.44})`;
    sgCtx.fillRect(w-sp,y,sp,1);
  }
}
function peakMarkers(){
  if(!aMain||!freqs.length)return[];
  const out=[];
  for(let i=6;i<freqs.length-6;i++){
    const v=aMain[i];
    if(v<aMain[i-1]||v<aMain[i+1])continue;
    let lo=v,hi=v;
    for(let k=1;k<=24;k++){lo=Math.min(lo,aMain[i-k],aMain[i+k]);hi=Math.max(hi,aMain[i-k],aMain[i+k]);}
    const prom=v-lo;
    if(prom<.45||v<view.dBc-2||v<-12)continue;
    if(freqs[i]<view.fLo*.9||freqs[i]>view.fHi*1.1)continue;
    out.push({f:freqs[i],v,prom});
  }
  out.sort((a,b)=>b.prom-a.prom);
  const picked=out.slice(0,6).sort((a,b)=>a.f-b.f);
  const kept=[];let lastX=-1e9;
  for(const m of picked){const x=xF(m.f);if(x-lastX>80){kept.push(m);lastX=x;}}
  return kept;
}
function crText(){
  if(CR.a==null&&CR.b==null)return'';
  if(CR.a==null||CR.b==null){
    const f=CR.a!=null?CR.a:CR.b,tag=CR.a!=null?'A':'B';
    return `${tag} ${fmtF(f)} · ${fmtdB(curveAt(f))} dB · 再点放置 ${tag==='A'?'B':'A'}`;
  }
  const fa=Math.min(CR.a,CR.b),fb=Math.max(CR.a,CR.b);
  const df=fb/fa,oct=Math.log2(df),db=curveAt(fb)-curveAt(fa);
  return `A ${fmtF(CR.a)} ${fmtdB(curveAt(CR.a))} · B ${fmtF(CR.b)} ${fmtdB(curveAt(CR.b))} · Δ ×${df<10?df.toFixed(2):df.toFixed(1)} / ${oct>=0?'+':''}${oct.toFixed(2)} oct / ${db>=0?'+':''}${db.toFixed(1)} dB`;
}
function crSync(){
  const box=$('crbox');
  const txt=values['t.cursor']?crText():'';
  if(!txt){box.hidden=true;return;}
  box.hidden=false;box.innerHTML='CUR <b>'+txt+'</b>';
}

function draw(t,dt){
  if(W<80||H<60||!aMain)return;
  const p=plot(),inkA=values['t.ink']/100;
  const k=Math.min(1,(t-introStart)/650),ease=1-Math.pow(1-k,3);
  cx.clearRect(0,0,W,H);
  const mode=srcState();
  cx.save();cx.beginPath();cx.rect(p.l,p.t,p.w,p.h);cx.clip();
  if(values['t.sg']&&sgCv){
    cx.save();cx.globalAlpha=(values['t.sgdepth']/100)*.32;
    cx.drawImage(sgCv,p.l,p.t,p.w,p.h);
    cx.restore();
  }
  if(values['t.spec']){
    const cols=Math.max(2,Math.floor(p.w/2));
    if(specYs.length!==cols){specYs=new Array(cols).fill(p.t+p.h);specPk=new Array(cols).fill(p.t+p.h);const rnd=mulberry32(9);specPh=Array.from({length:cols},()=>rnd()*6.28);}
    const floor=values['t.sfloor'],tt=t/1000,freeze=!!values['t.shold'];
    if(!freeze){
      if(mode==='bridge'){
        if(bridge.bands)bridgeBands=bridge.bands;
        else if(bridge.filled>=FFT_N&&t-bridge.lastFFT>33){const s=new Float32Array(FFT_N);for(let i=0;i<FFT_N;i++)s[i]=bridge.ring[(bridge.wi+i)%FFT_N];bridgeBands=fftBands(s,bridge.pcmSr);bridge.lastFFT=t;}
        if(bridgeBands)bridge.spec=specStats(bridgeBands);
      }else if(mode==='local')AU.anL.getByteFrequencyData(freqBytes);
      for(let i=0;i<cols;i++){
        const f=fX(p.l+i*2);let v;
        if(mode==='bridge'&&bridgeBands){const bp=clamp(Math.log10(f/20)/3,0,1)*(NB-1),bi=Math.floor(bp),bt=bp-bi;v=bridgeBands[bi]*(1-bt)+bridgeBands[Math.min(bi+1,NB-1)]*bt;}
        else if(mode==='local'){const bin=clamp(Math.round(f/(AC.sampleRate/AU.anL.fftSize)),0,freqBytes.length-1);v=-90+(freqBytes[bin]/255)*84;}
        else v=-13-3.2*Math.log2(f/1000)-(f>8000?(f-8000)/4000*3:0)+curveAt(f)*.9+2.2*Math.sin(tt*.9+specPh[i])+1.4*Math.sin(tt*.37+specPh[i]*2);
        v=clamp(v,floor,-4);
        const y=clamp(p.t+p.h-(v-floor)/(-4-floor)*p.h,p.t+2,p.t+p.h);
        specYs[i]+=(y-specYs[i])*(mode==='sim'?.12:.5);
        specPk[i]=Math.min(specPk[i]+8*dt,y);
        if(y<specPk[i])specPk[i]=y;
      }
    }
    const gr=cx.createLinearGradient(0,p.t,0,p.t+p.h);gr.addColorStop(0,AMB(.32));gr.addColorStop(1,AMB(.04));
    cx.beginPath();cx.moveTo(p.l,p.t+p.h);
    for(let i=0;i<cols;i++)cx.lineTo(p.l+i*2,specYs[i]);
    cx.lineTo(p.l+(cols-1)*2,p.t+p.h);cx.closePath();cx.fillStyle=gr;cx.fill();
    cx.beginPath();for(let i=0;i<cols;i++){const x=p.l+i*2;i?cx.lineTo(x,specYs[i]):cx.moveTo(x,specYs[i]);}
    cx.strokeStyle=AMB(.5);cx.lineWidth=1;cx.stroke();
    if(values['t.speak']){cx.beginPath();for(let i=0;i<cols;i++){const x=p.l+i*2;i?cx.lineTo(x,specPk[i]):cx.moveTo(x,specPk[i]);}cx.strokeStyle=AMB(.85);cx.lineWidth=1;cx.stroke();}
  }
  cx.restore();
  cx.font='9px '+FMONO;cx.textBaseline='middle';cx.lineWidth=1;
  const ticks=freqTicks();
  for(const[f]of ticks){const x=Math.round(xF(f))+.5;cx.strokeStyle=INK(.22*inkA+.06);cx.beginPath();cx.moveTo(x,p.t);cx.lineTo(x,p.t+p.h);cx.stroke();}
  if(values['t.minor']&&spanLog()<1.2){const d0=Math.floor(Math.log10(view.fLo)),d1=Math.ceil(Math.log10(view.fHi));
    for(let d=d0;d<=d1;d++)for(let m=1;m<=9;m++){const f=m*Math.pow(10,d);if(f<view.fLo||f>view.fHi)continue;const x=Math.round(xF(f))+.5;cx.strokeStyle=INK(.09*inkA+.03);cx.beginPath();cx.moveTo(x,p.t);cx.lineTo(x,p.t+p.h);cx.stroke();}}
  const majS=view.range<=12?3:6,minS=view.range<=6?1:view.range<=12?1:2;
  const g0=Math.ceil((view.dBc-view.range)/minS)*minS;
  for(let g=g0;g<=view.dBc+view.range+.001;g+=minS){
    const y=Math.round(yG(g))+.5,maj=Math.abs(g%majS)<.001;
    if(Math.abs(g)<.001){cx.strokeStyle=INK(.4*inkA+.15);cx.setLineDash([]);}
    else if(maj){cx.strokeStyle=INK(.26*inkA+.07);cx.setLineDash([3,3]);}
    else{cx.strokeStyle=INK(.1*inkA+.03);cx.setLineDash([]);}
    cx.beginPath();cx.moveTo(p.l,y);cx.lineTo(p.l+p.w,y);cx.stroke();
    if(maj){cx.setLineDash([]);cx.fillStyle=INK2(.5+.5*inkA);cx.textAlign='right';cx.fillText(g>0?'+'+trimN(g,1):String(trimN(g,1)).replace('-','−'),p.l-5,y);}
  }
  cx.setLineDash([]);cx.fillStyle=INK2(.5+.5*inkA);cx.textAlign='center';
  for(const[f,l]of ticks)cx.fillText(l,xF(f),H-8);
  cx.save();cx.beginPath();cx.rect(p.l,p.t,p.w,p.h);cx.clip();
  const path=(arr,kk)=>{cx.beginPath();let st=false;for(let i=0;i<freqs.length;i++){const f=freqs[i];if(f<view.fLo*.9||f>view.fHi*1.1)continue;const x=xF(f),y=yG(clamp(arr[i]*kk,view.dBc-view.range,view.dBc+view.range));st?cx.lineTo(x,y):cx.moveTo(x,y);st=true;}};
  if(values['t.ref']&&aRef){path(aRef,ease);cx.setLineDash([5,4]);cx.strokeStyle=INK2(.75);cx.lineWidth=1.5;cx.stroke();cx.setLineDash([]);}
  if(aBell){const y0=yG(0);path(aBell,ease);cx.lineTo(xF(Math.min(freqs[freqs.length-1],view.fHi)),y0);cx.lineTo(xF(Math.max(freqs[0],view.fLo)),y0);cx.closePath();cx.fillStyle=RED(.16*values['t.fill']/100);cx.fill();path(aBell,ease);cx.strokeStyle=RED(.35);cx.lineWidth=1;cx.stroke();}
  const mainAlpha=view.solo?.35:1;
  cx.globalAlpha=mainAlpha;
  path(aMain,ease);cx.lineTo(xF(view.fHi),yG(0));cx.lineTo(xF(view.fLo),yG(0));cx.closePath();
  const ag=cx.createLinearGradient(0,p.t,0,p.t+p.h);ag.addColorStop(0,RED(.12));ag.addColorStop(1,RED(.02));cx.fillStyle=ag;cx.fill();
  path(aMain,ease);cx.strokeStyle=RED(1);cx.lineWidth=2.25;cx.lineJoin='round';cx.stroke();
  cx.globalAlpha=1;
  if(aSide){path(aSide,ease);cx.setLineDash([4,3]);cx.strokeStyle=RED(.65);cx.lineWidth=1.25;cx.stroke();cx.setLineDash([]);}
  if(aPhase){cx.beginPath();let st=false;for(let i=0;i<freqs.length;i++){const f=freqs[i];if(f<view.fLo*.9||f>view.fHi*1.1)continue;const x=xF(f),y=p.t+(180-clamp(aPhase[i],-180,180))/360*p.h;st?cx.lineTo(x,y):cx.moveTo(x,y);st=true;}
    cx.setLineDash([3,3]);cx.strokeStyle=BLU(.85);cx.lineWidth=1.25;cx.stroke();cx.setLineDash([]);}
  if(values['t.peaks']){
    cx.font='8px '+FMONO;cx.textAlign='center';
    for(const m of peakMarkers()){
      const x=xF(m.f),y=yG(clamp(m.v,view.dBc-view.range,view.dBc+view.range));
      cx.beginPath();cx.moveTo(x,y-4);cx.lineTo(x-3,y-8.5);cx.lineTo(x+3,y-8.5);cx.closePath();
      cx.fillStyle=AMB(.9);cx.fill();
      const txt=fmtF(m.f)+' '+(m.v>0?'+':'')+m.v.toFixed(1);
      const ly=y+14>p.t+p.h-6?y-12:y+14;
      const tw=cx.measureText(txt).width;
      cx.fillStyle='rgba(249,243,228,.86)';cx.fillRect(x-tw/2-2,ly-6,tw+4,10);
      cx.fillStyle=AMB(1);cx.fillText(txt,x,ly);
    }
  }
  const r=values['t.nsize']/2;
  cx.globalAlpha=ease*(view.bypass?.5:1);
  for(const n of nodes){
    const f=values[n.id+'.freq'];if(f<view.fLo*.98||f>view.fHi*1.02)continue;
    const g=NOGAIN[n.type]?0:values[n.id+'.gain'],x=xF(f),yr=yG(g),y=clamp(yr,p.t,p.t+p.h),isSel=n.id===sel,inSet=selSet.has(n.id);
    if(isSel&&n.enabled&&!view.bypass){
      const q=values[n.id+'.q'],h=Math.asinh(1/(2*q))/Math.LN2;
      const x1=xF(clamp(f*Math.pow(2,-h),view.fLo,view.fHi)),x2=xF(clamp(f*Math.pow(2,h),view.fLo,view.fHi));
      cx.strokeStyle=RED(.3);cx.lineWidth=1;cx.beginPath();cx.moveTo(x1,y);cx.lineTo(x2,y);cx.stroke();
      for(const hx of[x1,x2]){cx.fillStyle='#f9f3e4';cx.strokeStyle=RED(1);cx.lineWidth=1.5;cx.fillRect(hx-4,y-4,8,8);cx.strokeRect(hx-4,y-4,8,8);}
    }
    cx.beginPath();cx.arc(x,y,r,0,6.2832);cx.fillStyle='#f9f3e4';cx.fill();
    if(n.enabled){cx.strokeStyle=RED(1);cx.lineWidth=2;cx.setLineDash([]);}else{cx.strokeStyle=INK2(.8);cx.lineWidth=1.5;cx.setLineDash([2,2]);}
    cx.stroke();cx.setLineDash([]);
    if(inSet&&view.multi){cx.beginPath();cx.arc(x,y,r+6,0,6.2832);cx.strokeStyle=AMB(.8);cx.lineWidth=1.5;cx.stroke();}
    if(isSel){cx.beginPath();cx.arc(x,y,r+4,0,6.2832);cx.strokeStyle=RED(.5);cx.lineWidth=1;cx.stroke();
      if(n.enabled){cx.beginPath();cx.arc(x,y,2.5,0,6.2832);cx.fillStyle=RED(1);cx.fill();}}
    if(view.solo===n.id){cx.beginPath();cx.arc(x,y,r+8,0,6.2832);cx.strokeStyle=AMB(.9);cx.setLineDash([3,2]);cx.lineWidth=1.5;cx.stroke();cx.setLineDash([]);}
    if(yr<p.t||yr>p.t+p.h){cx.fillStyle=RED2(1);cx.textAlign='center';cx.fillText(yr<p.t?'▲':'▼',x,yr<p.t?p.t+8:p.t+p.h-8);}
    cx.font='9px '+FMONO;cx.textAlign='center';cx.fillStyle=n.enabled?RED2(1):INK2(.9);
    const suffix=n.type!=='bell'?'·'+TYPES[n.type][0]+(ORDERONLY[n.type]&&values[n.id+'.order']>12?values[n.id+'.order']:''):'';
    cx.fillText(labelOf(n)+suffix,x,y-r-7);
  }
  if(values['t.cursor']){
    cx.setLineDash([2,3]);cx.lineWidth=1;
    for(const[tag,f]of[['A',CR.a],['B',CR.b]]){
      if(f==null)continue;
      const fx=clamp(f,view.fLo,view.fHi),x=xF(fx);
      const yy=yG(clamp(curveAt(fx),view.dBc-view.range,view.dBc+view.range));
      cx.strokeStyle=AMB(.8);cx.beginPath();cx.moveTo(x,p.t);cx.lineTo(x,p.t+p.h);cx.stroke();
      cx.setLineDash([]);cx.beginPath();cx.arc(x,yy,3,0,6.2832);cx.fillStyle=AMB(1);cx.fill();
      cx.font='700 8px '+FMONO;cx.textAlign='center';cx.fillStyle='#f9f3e4';
      cx.fillRect(x-8,p.t+3,16,11);cx.fillStyle=AMB(1);cx.fillText(tag,x,p.t+11);
      cx.setLineDash([2,3]);
    }
    cx.setLineDash([]);
  }
  cx.globalAlpha=1;cx.restore();
  if(aPhase){cx.font='8px '+FMONO;cx.textAlign='right';cx.fillStyle=BLU(.9);
    cx.fillText('+180°',W-3,p.t+4);cx.fillText('0°',W-3,p.t+p.h/2);cx.fillText('−180°',W-3,p.t+p.h-4);}
  if(++crTick%6===0)crSync();
}
/* meter */
const meter={L:{d:-36,p:-36,h:0,c:0,rms:-36},R:{d:-36,p:-36,h:0,c:0,rms:-36}};
let mF=0;
function updMeter(t,dt){
  const mode=srcState(),rate=12/(values['t.mrel']/1000),rms=values['t.mmode']==='rms';
  for(const ch of['L','R']){
    const m=meter[ch];let inst=-36,rm=-36;
    if(mode==='bridge'&&bridge.levels){inst=clamp(bridge.levels[ch==='L'?0:1],-36,0);rm=clamp(bridge.rms[ch==='L'?0:1],-36,0);}
    else if(mode==='local'){
      const an=ch==='L'?AU.anL:AU.anR,td=ch==='L'?tdL:tdR;
      an.getFloatTimeDomainData(td);
      if(rms){let s=0;for(let i=0;i<td.length;i++)s+=td[i]*td[i];inst=clamp(10*Math.log10(Math.max(1e-12,s/td.length)),-36,0);}
      else{let pk=1e-6;for(let i=0;i<td.length;i++){const a=Math.abs(td[i]);if(a>pk)pk=a;}inst=clamp(20*Math.log10(pk),-36,0);}
      let s2=0;for(let i=0;i<td.length;i++)s2+=td[i]*td[i];
      rm=clamp(10*Math.log10(Math.max(1e-12,s2/td.length)),-36,0);
    }else inst=clamp(-15-1.2+2.5*Math.sin(t/1000*.7+(ch==='R'?2:0))+1.5*Math.sin(t/1000*1.9),-36,-2);
    if(mode!=='local'&&mode!=='bridge')rm=clamp(inst-2.6,-36,0);
    m.rms=rm;
    m.d=Math.max(inst,m.d-rate*dt);
    if(inst>=m.p){m.p=inst;m.h=t+1200;}else if(t>m.h)m.p=Math.max(m.d,m.p-20*dt);
    if(inst>-.1)m.c=t+800;
    if(mF%2===0){$('mf'+ch).style.width=clamp((m.d+36)/36*100,0,100)+'%';$('mp'+ch).style.left=clamp((m.p+36)/36*100,0,100)+'%';}
  }
  compGr=AU&&AU.cComp?Math.min(0,AU.cComp.reduction||0):0;
  if(mF%6===0){
    const pk=Math.max(meter.L.d,meter.R.d);
    $('mVal').textContent=pk<=-35.9?'−∞':fmtdB(pk);$('mClip').classList.toggle('on',t<meter.L.c||t<meter.R.c);
    let cor=0;
    if(mode==='local'&&tdL&&tdR){
      let sxy=0,sxx=0,syy=0;
      for(let i=0;i<tdL.length;i++){const a=tdL[i],b=tdR[i];sxy+=a*b;sxx+=a*a;syy+=b*b;}
      cor=sxx>1e-12&&syy>1e-12?sxy/Math.sqrt(sxx*syy):0;
    }else cor=mode==='bridge'?bridge.corr:0.58;
    meterStats={pk,rms:Math.max(meter.L.rms,meter.R.rms),cor,gr:compGr};
    if($('msPk')){$('msPk').textContent=pk<=-35.9?'−∞':fmtdB(pk);$('msRms').textContent=meterStats.rms<=-35.9?'−∞':fmtdB(meterStats.rms);$('msCor').textContent=(cor>=0?'+':'')+cor.toFixed(2);$('msGr').textContent=compGr.toFixed(1);}
    syncMeas();
  }
  mF++;
}
function syncMeas(){
  if(!$('mxCor'))return;
  const p=meterStats||{pk:-60,rms:-60};
  const live=srcState()==='bridge'&&bridge.active();
  $('mxCor').textContent=(bridge.corr>=0?'+':'')+bridge.corr.toFixed(2);
  $('mxDr').textContent=(p.pk-p.rms).toFixed(1)+' dB';
  $('mxRms').textContent=p.rms<=-35.9?'−∞':fmtdB(p.rms);
  const s=live?bridge.spec:null;
  if(s){
    $('mxCent').textContent=Math.round(s.centroid)+' Hz';
    $('mxPeak').textContent=Math.round(s.peakHz)+' Hz';
    $('mxTilt').textContent=(s.tilt>=0?'+':'')+s.tilt.toFixed(1)+' dB';
  }else{
    $('mxCent').textContent='—';$('mxPeak').textContent='—';$('mxTilt').textContent='—';
  }
  if(!$('measPop').hidden)renderMeasBase();
}
/* ---------- measurement history / detail ---------- */
const MH={t:[],cor:[],cent:[],tilt:[],dr:[],rms:[],last:0,frozen:false};
const MH_MAX=120;
function measCell(k,v){return '<div><i>'+k+'</i><b>'+v+'</b></div>';}
function measSample(t){
  if(MH.frozen||t-MH.last<250)return;
  MH.last=t;
  const p=meterStats||{pk:-60,rms:-60};
  const s=bridge.spec||{centroid:0,tilt:0,peakHz:0};
  MH.t.push(t);MH.cor.push(bridge.corr);MH.cent.push(s.centroid);
  MH.tilt.push(s.tilt);MH.dr.push(p.pk-p.rms);MH.rms.push(p.rms);
  if(MH.t.length>MH_MAX)for(const k of['t','cor','cent','tilt','dr','rms'])MH[k].shift();
  if(!$('measPop').hidden){renderMeasNums();drawMeas();}
  if(bridge.active()&&t-(MH.diagT||0)>2000){MH.diagT=t;diagDirty=true;}
  if(MEAS_BASE&&bridge.active()&&t-(MH.evT||0)>10000){
    MH.evT=t;
    const sp=bridge.spec,hits=[];
    const dC=bridge.corr-MEAS_BASE.cor,dD=(p.pk-p.rms)-MEAS_BASE.dr;
    const sg=v=>(v>=0?'+':'')+v.toFixed(1);
    if(Math.abs(dC)>0.3)hits.push('ΔCOR '+(dC>=0?'+':'')+dC.toFixed(2));
    if(sp&&Math.abs(sp.tilt-MEAS_BASE.tilt)>6)hits.push('ΔTILT '+sg(sp.tilt-MEAS_BASE.tilt)+' dB');
    if(Math.abs(dD)>6)hits.push('ΔDR '+sg(dD)+' dB');
    if(hits.length){
      MEAS_EVENTS.unshift({t:Date.now(),txt:hits.join(' · ')});
      if(MEAS_EVENTS.length>16)MEAS_EVENTS.pop();
      try{if(typeof project!=='undefined'&&project){project.measEvents=MEAS_EVENTS.slice();LS.set(PROJ_KEY,project);}}catch(_){}
      renderMeasEvents();
    }
  }
}
function renderMeasNums(){
  const p=meterStats||{pk:-60,rms:-60};
  const s=bridge.spec||{centroid:0,tilt:0,peakHz:0};
  const el=$('measNums');if(!el)return;
  el.innerHTML=measCell('COR',(bridge.corr>=0?'+':'')+bridge.corr.toFixed(2))
    +measCell('CENT',Math.round(s.centroid)+' Hz')
    +measCell('PEAK',Math.round(s.peakHz)+' Hz')
    +measCell('TILT',(s.tilt>=0?'+':'')+s.tilt.toFixed(1)+' dB')
    +measCell('DR',(p.pk-p.rms).toFixed(1)+' dB')
    +measCell('RMS',p.rms<=-35.9?'−∞':fmtdB(p.rms));
  measWarn();
}
function measWarn(){
  const w=[],p=meterStats||{pk:-60,rms:-60},s=bridge.spec;
  if(bridge.corr<-0.05)w.push({k:'phase',t:'相位：左右相关为负，检查反相'});
  else if(bridge.corr>0.98)w.push({k:'mono',t:'声场：近乎单声道，宽度偏窄'});
  if(p.pk-p.rms>18)w.push({k:'dyn',t:'动态：峰均差过大，注意瞬态'});
  if(s&&s.tilt<-18)w.push({k:'low',t:'平衡：低频能量偏高'});
  else if(s&&s.tilt>2)w.push({k:'high',t:'平衡：高频偏多'});
  const el=$('measWarn');if(!el)return;
  if(!w.length){el.textContent='—';return;}
  el.innerHTML=w.map(x=>'<button class="mw" data-k="'+x.k+'">'+x.t+' · 定位</button>').join('');
  el.querySelectorAll('.mw').forEach(b=>b.onclick=()=>focusWarn(b.dataset.k));
}
function focusWarn(k){
  const ns=(typeof nodes!=='undefined'?nodes:[]).filter(n=>n&&n.enabled!==false);
  if(!ns.length){toast('没有可用节点','info');return;}
  let t=ns[0];
  if(k==='low')t=ns.reduce((a,b)=>((a.d.freq||1e9)<(b.d.freq||1e9)?a:b),ns[0]);
  else if(k==='high')t=ns.reduce((a,b)=>((a.d.freq||0)>(b.d.freq||0)?a:b),ns[0]);
  else if(k==='mono')t=ns.find(n=>(n.d.side||0)===0)||ns[0];
  else if(k==='phase')t=ns.find(n=>n.d.mode==='st')||ns[0];
  if(t&&typeof selectNode==='function')selectNode(t.id,true);
  toast('已定位到 '+(t&&t.id?t.id.toUpperCase():'节点')+' · 检查对应参数','info');
}
const MEAS_SNAPS=[];
const MEAS_EVENTS=[];
let MEAS_BASE=null;
function setMeasBase(){
  const p=meterStats||{pk:-60,rms:-60},s=bridge.spec||{centroid:0,tilt:0};
  MEAS_BASE={t:Date.now(),cor:bridge.corr,cent:s.centroid,tilt:s.tilt,dr:p.pk-p.rms,rms:p.rms};
  try{if(typeof project!=='undefined'&&project){project.measBase=MEAS_BASE;LS.set(PROJ_KEY,project);}}catch(_){}
  renderMeasBase();toast('已设为参考基线','ok');
}
function renderMeasBase(){
  const el=$('measBase');if(!el)return;
  if(!MEAS_BASE){el.textContent='基线：未设置';return;}
  const d=new Date(MEAS_BASE.t),p2=n=>String(n).padStart(2,'0');
  let s='基线 '+p2(d.getHours())+':'+p2(d.getMinutes())+' · COR '+MEAS_BASE.cor.toFixed(2)
    +' · DR '+MEAS_BASE.dr.toFixed(1)+' dB · TILT '+MEAS_BASE.tilt.toFixed(1)+' dB';
  if(bridge.active()){
    const p=meterStats||{pk:-60,rms:-60},sp=bridge.spec;
    const sd=(x,y,u)=>((x-y)>=0?'+':'')+(x-y).toFixed(1)+u;
    s+=' ｜ ΔCOR '+(bridge.corr-MEAS_BASE.cor>=0?'+':'')+(bridge.corr-MEAS_BASE.cor).toFixed(2);
    if(sp)s+=' · ΔTILT '+sd(sp.tilt,MEAS_BASE.tilt,' dB');
    s+=' · ΔDR '+sd(p.pk-p.rms,MEAS_BASE.dr,' dB');
  }
  el.textContent=s;
}
function renderMeasEvents(){
  const el=$('measEvents');if(!el)return;
  el.innerHTML=MEAS_EVENTS.slice(0,6).map(e=>{
    const d=new Date(e.t),p2=n=>String(n).padStart(2,'0');
    return '<div class="mev">'+p2(d.getHours())+':'+p2(d.getMinutes())+':'+p2(d.getSeconds())+' · '+e.txt+'</div>';
  }).join('');
}
function snapMeas(){
  const p=meterStats||{pk:-60,rms:-60},s=bridge.spec||{centroid:0,tilt:0};
  MEAS_SNAPS.unshift({t:Date.now(),cor:bridge.corr,cent:s.centroid,tilt:s.tilt,dr:p.pk-p.rms,rms:p.rms});
  if(MEAS_SNAPS.length>8)MEAS_SNAPS.pop();
  try{
    if(typeof project!=='undefined'&&project){
      project.measSnaps=MEAS_SNAPS.slice();
      LS.set(PROJ_KEY,project);
    }
  }catch(_){}
  renderMeasSnaps();toast('已存测量快照','ok');
}
function syncMeasSnaps(){
  const arr=(typeof project!=='undefined'&&project&&Array.isArray(project.measSnaps))
    ?project.measSnaps:[];
  MEAS_SNAPS.splice(0,MEAS_SNAPS.length,...arr.slice(0,8));
  renderMeasSnaps();
}
function renderMeasSnaps(){
  const el=$('measSnaps');if(!el)return;
  el.innerHTML=MEAS_SNAPS.map((s,i)=>{
    const d=new Date(s.t),p2=n=>String(n).padStart(2,'0');
    return '<button class="msnap" data-i="'+i+'">'+p2(d.getHours())+':'+p2(d.getMinutes())+':'+p2(d.getSeconds())
      +' · COR '+s.cor.toFixed(2)+' · DR '+s.dr.toFixed(1)+' dB</button>';
  }).join('');
  el.querySelectorAll('.msnap').forEach(b=>b.onclick=()=>diffMeas(+b.dataset.i));
}
function diffMeas(i){
  const s=MEAS_SNAPS[i];if(!s)return;
  const p=meterStats||{pk:-60,rms:-60},sp=bridge.spec||{centroid:0,tilt:0};
  const d=(x,y,u)=>((x-y)>=0?'+':'')+(x-y).toFixed(1)+u;
  $('measDiff').textContent='对比 '+new Date(s.t).toLocaleTimeString('zh-CN',{hour12:false})
    +'：COR '+d(bridge.corr,s.cor,'')+' · CENT '+d(sp.centroid,s.cent,' Hz')
    +' · TILT '+d(sp.tilt,s.tilt,' dB')+' · DR '+d(p.pk-p.rms,s.dr,' dB')
    +' · RMS '+d(p.rms,s.rms,' dB');
}
$('btnMeasSnap').addEventListener('click',snapMeas);
$('btnMeasBase').addEventListener('click',setMeasBase);
function drawMeas(){
  const c=$('measCv');if(!c)return;
  const dpr=window.devicePixelRatio||2;
  const W=Math.round(c.clientWidth*dpr),H=Math.round(c.clientHeight*dpr);
  if(c.width!==W||c.height!==H){c.width=W;c.height=H;}
  const g=c.getContext('2d');g.clearRect(0,0,W,H);
  const pad=4;
  g.strokeStyle='rgba(200,187,158,.55)';g.lineWidth=1;
  for(let i=0;i<=4;i++){const y=pad+(H-2*pad)*i/4;g.beginPath();g.moveTo(pad,y);g.lineTo(W-pad,y);g.stroke();}
  const n=MH.t.length;if(n<2)return;
  const line=(arr,lo,hi,color)=>{
    g.strokeStyle=color;g.lineWidth=1.4;g.beginPath();
    for(let i=0;i<n;i++){
      const x=pad+(W-2*pad)*i/(MH_MAX-1);
      const v=clamp((arr[i]-lo)/(hi-lo),0,1);
      const y=H-pad-(H-2*pad)*v;
      i?g.lineTo(x,y):g.moveTo(x,y);
    }
    g.stroke();
  };
  line(MH.cor,-1,1,'#b8452f');
  line(MH.tilt,-40,10,'#2f6f9e');
  line(MH.dr,0,30,'#3e7d4e');
  const lg=Math.log10(20),hg=Math.log10(20000);
  line(MH.cent.map(v=>Math.log10(Math.max(20,v))),lg,hg,'#c58a1a');
  if(MEAS_BASE){
    const hline=(v,lo,hi,color)=>{
      const y=H-pad-(H-2*pad)*clamp((v-lo)/(hi-lo),0,1);
      g.strokeStyle=color;g.setLineDash([3,3]);g.beginPath();g.moveTo(pad,y);g.lineTo(W-pad,y);g.stroke();g.setLineDash([]);
    };
    hline(MEAS_BASE.cor,-1,1,'rgba(184,69,47,.5)');
    hline(MEAS_BASE.tilt,-40,10,'rgba(47,111,158,.5)');
    hline(MEAS_BASE.dr,0,30,'rgba(62,125,78,.5)');
    hline(Math.log10(Math.max(20,MEAS_BASE.cent)),lg,hg,'rgba(197,138,26,.5)');
  }
  g.font='8px monospace';g.fillStyle='rgba(111,96,76,.9)';
  g.fillText('COR',pad+2,9);g.fillText('TILT',pad+30,9);g.fillText('DR',pad+62,9);g.fillText('CENT',pad+84,9);
}
$('measBar').addEventListener('click',()=>{
  const p=$('measPop');if(!p)return;
  p.hidden=!p.hidden;
  if(!p.hidden){renderMeasNums();renderMeasBase();renderMeasEvents();drawMeas();}
});
$('btnMeasFreeze').addEventListener('click',()=>{
  MH.frozen=!MH.frozen;
  $('btnMeasFreeze').textContent=MH.frozen?'恢复':'冻结';
  toast(MH.frozen?'测量已冻结':'测量已恢复','info');
});
$('btnMeasReset').addEventListener('click',()=>{
  for(const k of['t','cor','cent','tilt','dr','rms'])MH[k]=[];
  MH.last=0;renderMeasNums();drawMeas();
});
$('btnMeasCsv').addEventListener('click',()=>{
  let csv='t_ms,cor,cent_hz,tilt_db,dr_db,rms_db\n';
  for(let i=0;i<MH.t.length;i++){
    csv+=[Math.round(MH.t[i]),MH.cor[i].toFixed(3),Math.round(MH.cent[i]),
      MH.tilt[i].toFixed(2),MH.dr[i].toFixed(2),MH.rms[i].toFixed(2)].join(',')+'\n';
  }
  if(window.X176Host&&X176Host.saveJson){X176Host.saveJson('x176_measure.csv',csv);toast('已导出 x176_measure.csv','ok');}
  else toast('宿主不可用','info');
});
$('meter').addEventListener('click',()=>{for(const ch of['L','R']){meter[ch].p=-36;meter[ch].c=0;}toast('峰值保持已复位','info');});
let lastT=performance.now();
function loop(t){
  const dt=Math.min(.05,(t-lastT)/1000);lastT=t;
  if(audioDirty&&AC)applyAudio();
  if(curveDirty)recompute();
  drawSpectrogram(t);
  draw(t,dt);updMeter(t,dt);syncSrcBadge();measSample(t);
  if(diagDirty&&t-lastDiag>650){lastDiag=t;runDiagnostics();}
  if(activeTab==='sig'&&mF%12===0)syncSignalLive();
  requestAnimationFrame(loop);
}

/* ---------- canvas gestures ---------- */
function hit(x,y){
  const hr=Math.max(18,values['t.nsize']/2+8),sn=nodes.find(n=>n.id===sel);
  if(sn&&sn.enabled&&!view.bypass){
    const f=values[sn.id+'.freq'],q=values[sn.id+'.q'],h=Math.asinh(1/(2*q))/Math.LN2;
    const ny=clamp(yG(NOGAIN[sn.type]?0:values[sn.id+'.gain']),plot().t,plot().t+plot().h);
    for(const s of[-1,1]){const hx=xF(clamp(f*Math.pow(2,s*h),view.fLo,view.fHi));if(Math.abs(x-hx)<16&&Math.abs(y-ny)<16)return{type:'q',id:sn.id};}
  }
  for(let i=nodes.length-1;i>=0;i--){const n=nodes[i],f=values[n.id+'.freq'];if(f<view.fLo*.98||f>view.fHi*1.02)continue;
    const nx=xF(f),ny=clamp(yG(NOGAIN[n.type]?0:values[n.id+'.gain']),plot().t,plot().t+plot().h);
    if((x-nx)**2+(y-ny)**2<hr*hr)return{type:'node',id:n.id};}
  return null;
}
const cPos=e=>{const r=cv.getBoundingClientRect();return{x:e.clientX-r.left,y:e.clientY-r.top};};
let lastTapC={t:0,id:null},lpTimer=null;
function commitDR(){if(DR){if(DR.moved&&anyDiff(DR.snap))pushUndo(DR.snap,DR.label);DR=null;$('chip').hidden=true;}}
cv.addEventListener('pointerdown',e=>{
  ensureAudio();closeCtx();e.preventDefault();
  pointers.set(e.pointerId,{x:e.clientX,y:e.clientY});
  cv.setPointerCapture(e.pointerId);
  if(pointers.size===2){
    clearTimeout(lpTimer);commitDR();
    const pts=[...pointers.values()],dx=pts[0].x-pts[1].x,dy=pts[0].y-pts[1].y;
    const r=cv.getBoundingClientRect(),mx=(pts[0].x+pts[1].x)/2-r.left,my=(pts[0].y+pts[1].y)/2-r.top;
    const h=hit(mx,my);
    PIN={t0:performance.now(),d0:Math.hypot(dx,dy)||1,mx0:mx,my0:my,moved:0,
      mode:h?'q':'view',id:h?h.id:null,
      q0:h?values[h.id+'.q']:1,ids:h&&selSet.has(h.id)?[...selSet]:h?[h.id]:[],
      fLo:view.fLo,fHi:view.fHi,dBc:view.dBc,range:view.range,
      aF:fX(mx),aG:gY(my)};
    if(PIN.mode==='q')vib(8);
    return;
  }
  if(pointers.size>2)return;
  const{x,y}=cPos(e),h=hit(x,y),now=performance.now();
  if(values['t.cursor']){
    const pl=plot();
    if(x>pl.l&&x<pl.l+pl.w&&y>pl.t&&y<pl.t+pl.h){
      let pick=null;
      if(CR.a!=null&&Math.abs(xF(CR.a)-x)<16)pick='a';
      else if(CR.b!=null&&Math.abs(xF(CR.b)-x)<16)pick='b';
      if(pick||!h){
        if(!pick){
          const f=clamp(fX(x),view.fLo,view.fHi);
          if(CR.a==null)pick='a';else if(CR.b==null)pick='b';else pick='a';
          CR[pick]=f;
        }
        CR.drag=pick;CR.pid=e.pointerId;
        cv.setPointerCapture(e.pointerId);crSync();vib(6);return;
      }
    }
  }
  if(!h){
    if(now-lastTapC.t<320&&lastTapC.id===null){const p=plot();if(x>p.l&&x<p.l+p.w&&y>p.t&&y<p.t+p.h){addNode(fX(x),gY(y));lastTapC={t:0,id:null};return;}}
    lastTapC={t:now,id:null};return;
  }
  if(h.type==='node'){
    if(now-lastTapC.t<320&&lastTapC.id===h.id){toggleNode(h.id);lastTapC={t:0,id:null};return;}
    lastTapC={t:now,id:h.id};
    selectNode(h.id,true);vib(6);
    const ids=view.multi&&selSet.has(h.id)?[...selSet]:[h.id];
    DR={kind:'node',id:h.id,snap:snap(),moved:false,armed:false,sx:e.clientX,sy:e.clientY,lx:e.clientX,ly:e.clientY,dLog:0,dG:0,zeroHit:false,label:(ids.length>1?ids.length+' 节点联动':tagOf(h.id)+' 拖动'),
      starts:ids.map(id=>({id,logf:Math.log10(values[id+'.freq']/20),g:NOGAIN[nodes.find(n=>n.id===id).type]?0:values[id+'.gain']}))};
    clearTimeout(lpTimer);
    lpTimer=setTimeout(()=>{if(DR&&!DR.armed){const id=DR.id;commitDR();openCtx(id);}},450);
  }else{
    DR={kind:'q',id:h.id,snap:snap(),moved:false,armed:false,sx:e.clientX,sy:e.clientY,label:tagOf(h.id)+' 带宽'};
  }
});
cv.addEventListener('pointermove',e=>{
  if(pointers.has(e.pointerId))pointers.set(e.pointerId,{x:e.clientX,y:e.clientY});
  if(PIN&&pointers.size>=2){
    const pts=[...pointers.values()],dx=pts[0].x-pts[1].x,dy=pts[0].y-pts[1].y;
    const r=cv.getBoundingClientRect(),mx=(pts[0].x+pts[1].x)/2-r.left,my=(pts[0].y+pts[1].y)/2-r.top;
    const dist=Math.hypot(dx,dy)||1,scale=dist/PIN.d0;
    PIN.moved+=Math.abs(mx-PIN.mx0)+Math.abs(my-PIN.my0);PIN.mx0=mx;PIN.my0=my;
    if(PIN.mode==='q'){
      const q=clamp(PIN.q0/scale,.1,10);
      for(const id of PIN.ids)setVal(id+'.q',q,'none');
      const c=$('chip');c.hidden=false;c.textContent='Q '+trimN(q,2)+(PIN.ids.length>1?' ×'+PIN.ids.length:'');
      c.style.left=clamp(mx-40,4,W-90)+'px';c.style.top=clamp(my-56,4,H-34)+'px';
    }else{
      /* 锚点式缩放+平移：手势起点处的频率/增益始终跟随当前指心中点，数学上一致且无累积误差 */
      const p=plot(),L20=Math.log10(20),L20k=Math.log10(20000);
      const span=clamp(Math.log10(PIN.fHi/PIN.fLo)/scale,.08,3);
      const aL=Math.log10(PIN.aF),rNow=clamp((mx-p.l)/p.w,0,1);
      let lo=aL-rNow*span,hi=lo+span;
      if(lo<L20){lo=L20;hi=lo+span;}
      if(hi>L20k){hi=L20k;lo=hi-span;}
      view.fLo=Math.pow(10,lo);view.fHi=Math.pow(10,hi);
      const range=clamp(PIN.range/scale,1,24),rY=clamp((my-p.t)/p.h,0,1);
      view.range=range;
      view.dBc=clamp(PIN.aG-range+rY*2*range,-24,24);
      updateFoot();
    }
    return;
  }
  if(CR.drag&&e.pointerId===CR.pid){
    const{x}=cPos(e);CR[CR.drag]=clamp(fX(x),view.fLo,view.fHi);crSync();return;
  }
  if(!DR)return;
  /* 7px 死区：触摸抖动不会误触发拖动，也不会杀掉长按计时 */
  if(!DR.armed){
    if(Math.hypot(e.clientX-DR.sx,e.clientY-DR.sy)<7)return;
    DR.armed=true;DR.moved=true;clearTimeout(lpTimer);
  }
  const{x,y}=cPos(e),fine=(e.shiftKey||view.fine)?.12:1,p=plot();
  if(DR.kind==='node'){
    const dx=e.clientX-DR.lx,dy=e.clientY-DR.ly;DR.lx=e.clientX;DR.ly=e.clientY;
    DR.dLog=clamp(DR.dLog+dx/p.w*spanLog()*fine,-3,3);
    DR.dG=clamp(DR.dG-dy/p.h*2*view.range*fine,-24,24);
    for(const s of DR.starts){
      const nd=nodes.find(n=>n.id===s.id);if(!nd)continue;
      setVal(s.id+'.freq',20*Math.pow(10,s.logf+DR.dLog),'none');
      if(!NOGAIN[nd.type]){
        let g=clamp(s.g+DR.dG,-12,12);
        if(Math.abs(g)<.15&&!DR.zeroHit){g=0;DR.zeroHit=true;vib(4);}
        if(Math.abs(g)>.4)DR.zeroHit=false;
        setVal(s.id+'.gain',g,'none');
      }
    }
    const c=$('chip');c.hidden=false;
    c.textContent=labelOf(nodes.find(n=>n.id===DR.id))+' · '+fmtF(values[DR.id+'.freq'])+' · '+(values[DR.id+'.gain']>0?'+':'')+fmtdB(values[DR.id+'.gain'])+' dB'+(DR.starts.length>1?' ×'+DR.starts.length:'')+(view.fine?' ·细':'');
    c.style.left=clamp(x-60,4,W-170)+'px';c.style.top=clamp(y-56,4,H-34)+'px';
  }else{
    const f=values[DR.id+'.freq'],fh=clamp(fX(x),view.fLo,view.fHi),h=clamp(Math.abs(Math.log2(fh/f)),.08,3);
    setVal(DR.id+'.q',1/(2*Math.sinh(Math.LN2*h)),'none');
    const c=$('chip');c.hidden=false;c.textContent='Q '+trimN(values[DR.id+'.q'],2);
    c.style.left=clamp(x-30,4,W-70)+'px';c.style.top=clamp(y-56,4,H-34)+'px';
  }
});
function pointerEnd(e){
  pointers.delete(e.pointerId);
  clearTimeout(lpTimer);
  if(CR.drag&&e.pointerId===CR.pid){CR.drag=null;CR.pid=null;crSync();}
  if(PIN&&pointers.size<2){
    if(performance.now()-PIN.t0<260&&PIN.moved<10&&PIN.mode==='view'){resetView();toast('视图已复位','info');}
    if(PIN.mode==='q')coal('双指 Q');
    PIN=null;$('chip').hidden=true;
  }
  if(pointers.size===0){
    if(DR&&DR.kind==='node'&&!DR.moved&&view.multi){
      if(selSet.has(DR.id)&&selSet.size>1)selSet.delete(DR.id);else selSet.add(DR.id);
      updateFoot();
    }
    commitDR();
  }
}
cv.addEventListener('pointerup',pointerEnd);
cv.addEventListener('pointercancel',pointerEnd);
cv.addEventListener('wheel',e=>{
  const{x,y}=cPos(e),h=hit(x,y);
  if(h){e.preventDefault();setVal(h.id+'.q',values[h.id+'.q']*(e.deltaY<0?1.06:1/1.06),'none');coal(tagOf(h.id)+' Q');return;}
  if(e.ctrlKey||e.metaKey){e.preventDefault();
    const p=plot(),span=spanLog(),scale=e.deltaY<0?1.15:1/1.15;
    let ns=clamp(span/scale,.08,3),aL=Math.log10(fX(x)),ratio=clamp((x-p.l)/p.w,0,1);
    let lo=aL-ratio*ns,hi=lo+ns;
    if(lo<Math.log10(20)){lo=Math.log10(20);hi=lo+ns;}if(hi>Math.log10(20000)){hi=Math.log10(20000);lo=hi-ns;}
    view.fLo=Math.pow(10,lo);view.fHi=Math.pow(10,hi);updateFoot();}
},{passive:false});
cv.addEventListener('contextmenu',e=>{e.preventDefault();const{x,y}=cPos(e),h=hit(x,y);if(h&&h.type==='node')openCtx(h.id);});
$('winChip').addEventListener('click',resetView);

/* ---------- context menu ---------- */
const ctx=$('ctx');
function closeCtx(){ctx.hidden=true;}
function openCtx(id){
  const n=nodes.find(m=>m.id===id);if(!n)return;
  selectNode(id,true);
  ctx.innerHTML='';
  const t=document.createElement('div');t.className='ct';
  t.textContent=labelOf(n)+' · '+TYPES[n.type]+(ORDERONLY[n.type]?' · '+(values[id+'.order']||12)+'dB/oct':'');
  ctx.appendChild(t);
  const items=[
    [view.solo===id?'退出独奏':'独奏此频带',()=>setSolo(id)],
    ['复制节点',()=>{const nn=addNode(values[id+'.freq']*1.25,values[id+'.gain'],n);if(nn){for(const k of['gain','q','order','mid','side','mode'])setVal(nn.id+'.'+k,values[id+'.'+k],'none');}}],
    ['复制参数',()=>copyParams(id)],
    ['粘贴参数',()=>pasteParams(id)],
    ['增益反相',()=>{if(NOGAIN[n.type]){toast('切型/陷波无增益可反相','warn');return;}setVal(id+'.gain',-values[id+'.gain'],undefined,labelOf(n)+' 增益反相');}],
    ['重命名',()=>{ctx.innerHTML='';const inp=document.createElement('input');inp.value=n.name||'';inp.placeholder='节点名（留空=N序号）';ctx.appendChild(inp);inp.focus();
      const done=ok=>{if(ok){pushUndo(snap(),'重命名 '+tagOf(id));n.name=inp.value.trim().slice(0,10);buildTabs();buildList();updateDirty();updateFoot();scheduleSave();}closeCtx();};
      inp.addEventListener('keydown',ev=>{ev.stopPropagation();if(ev.key==='Enter')done(true);if(ev.key==='Escape')done(false);});
      inp.addEventListener('blur',()=>done(true));}],
    ['复位参数',()=>{pushUndo(snap(),'复位 '+labelOf(n));for(const k of['freq','gain','q','order','mid','side','mode'])setVal(id+'.'+k,n.d[k],'none');updateFoot();}],
    [n.enabled?'停用':'启用',()=>toggleNode(id)],
    ['删除',()=>removeNode(id),'danger'],
  ];
  for(const[label,fn,cls]of items){
    const b=document.createElement('button');if(cls)b.className=cls;b.textContent=label;
    b.addEventListener('click',()=>{closeCtx();fn();});
    ctx.appendChild(b);
  }
  const x=clamp(xF(values[id+'.freq'])+14,4,W-172),y=clamp(yG(NOGAIN[n.type]?0:values[id+'.gain'])-40,4,H-300);
  ctx.style.left=x+'px';ctx.style.top=y+'px';ctx.hidden=false;
}
document.addEventListener('pointerdown',e=>{if(!ctx.hidden&&!ctx.contains(e.target))closeCtx();},{capture:true});

/* ---------- inline numeric editor（± 号 + 移动端键盘适配） ---------- */
function openEditor(host,id){
  const d=D.get(id);if(!d||host.querySelector('.edwrap'))return;
  const wrap=document.createElement('span');wrap.className='edwrap';
  const inp=document.createElement('input');inp.type='text';
  inp.inputMode=d.unit==='Hz'?'text':'decimal';
  inp.autocomplete='off';inp.spellcheck=false;
  inp.value=fmtVal(d,values[id]).replace(/−/g,'-');
  wrap.appendChild(inp);
  const signed=d.unit==='dB'||d.unit==='×'||d.id==='t.tilt';
  if(signed){
    const sg=document.createElement('button');sg.className='sg';sg.textContent='±';sg.title='切换正负号';
    sg.addEventListener('pointerdown',ev=>ev.preventDefault());
    sg.addEventListener('click',()=>{const v=parseV(inp.value);if(isFinite(v))inp.value=String(-v);else if(inp.value.startsWith('-'))inp.value=inp.value.slice(1);else inp.value='-'+inp.value;inp.focus();});
    wrap.appendChild(sg);
  }
  host.appendChild(wrap);inp.focus();inp.select();
  let done=false;
  const commit=ok=>{if(done)return;done=true;if(ok){const v=parseV(inp.value);if(isFinite(v))setVal(id,v);}wrap.remove();};
  inp.addEventListener('keydown',ev=>{ev.stopPropagation();if(ev.key==='Enter')commit(true);if(ev.key==='Escape')commit(false);});
  inp.addEventListener('blur',()=>commit(true));
}

/* ---------- rack touch ---------- */
let rackDR=null;
list.addEventListener('pointerdown',e=>{
  ensureAudio();
  const track=e.target.closest('.track');if(!track)return;
  const row=track.closest('.row');if(row.classList.contains('off'))return;
  const id=row.dataset.id,d=D.get(id);if(d.type!=='range')return;
  e.preventDefault();track.setPointerCapture(e.pointerId);
  const rect=track.getBoundingClientRect(),s=snap();
  let pos=v2p(d,values[id]),moved=false;
  const thX=rect.left+pos*rect.width;
  if(Math.abs(e.clientX-thX)>9){pos=clamp((e.clientX-rect.left)/rect.width,0,1);moved=setVal(id,p2v(d,pos),'none');}
  const lp=setTimeout(()=>{if(rackDR&&!rackDR.fine&&rackDR.dx<8){rackDR.fine=true;track.classList.add('fine');vib(12);toast('微调模式 ×0.12','info');}},380);
  rackDR={id,pid:e.pointerId,snap:s,pos,moved,fine:false,rect,lx:e.clientX,dx:0,lp,track};
});
window.addEventListener('pointermove',e=>{
  if(!rackDR||e.pointerId!==rackDR.pid)return;
  const d=D.get(rackDR.id),dx=e.clientX-rackDR.lx;rackDR.dx+=Math.abs(dx);rackDR.lx=e.clientX;
  rackDR.pos=clamp(rackDR.pos+dx/rackDR.rect.width*(rackDR.fine?.12:1),0,1);
  rackDR.moved=setVal(rackDR.id,p2v(d,rackDR.pos),'none')||rackDR.moved;
});
function endRack(e){if(rackDR&&(!e||e.pointerId===rackDR.pid)){clearTimeout(rackDR.lp);rackDR.track.classList.remove('fine');if(rackDR.moved&&anyDiff(rackDR.snap))pushUndo(rackDR.snap,D.get(rackDR.id).label+' 滑轨');rackDR=null;}}
window.addEventListener('pointerup',endRack);
window.addEventListener('pointercancel',endRack);
let tapT=null,tapLast={t:0,id:null};
list.addEventListener('pointerup',e=>{
  const row=e.target.closest('.row');if(!row||row.classList.contains('off'))return;
  if(e.target.closest('.track,.rst,.tgl,.tsel,input,.edwrap'))return;
  const id=row.dataset.id,d=D.get(id),now=performance.now();
  if(now-tapLast.t<320&&tapLast.id===id){clearTimeout(tapT);tapT=null;tapLast={t:0,id:null};setVal(id,d.def);vib(8);toast(d.label+' 已复位','info');return;}
  tapLast={t:now,id};
  if(e.target.closest('.rv')&&d.type==='range'){clearTimeout(tapT);tapT=setTimeout(()=>{const r=refs.get(id);if(r)openEditor(r.rv,id);},270);}
  if(e.target.closest('.tgl')){clearTimeout(tapT);setVal(id,values[id]?0:1);}
});
list.addEventListener('contextmenu',e=>e.preventDefault());
list.addEventListener('wheel',e=>{const t=e.target.closest('.track');if(!t)return;const row=t.closest('.row');if(row.classList.contains('off'))return;e.preventDefault();
  const id=row.dataset.id,d=D.get(id),dir=e.deltaY<0?1:-1;
  if(d.log)setVal(id,values[id]*Math.pow(e.shiftKey?1.005:1.02,dir),'none');
  else setVal(id,values[id]+dir*(e.shiftKey?d.step:Math.max(d.step,(d.max-d.min)/100)),'none');
  coal(d.label);},{passive:false});
list.addEventListener('mouseover',e=>{const row=e.target.closest('.row');if(row){const d=D.get(row.dataset.id);$('hint').textContent=d.label+' · '+d.name+' — '+d.ann;}});
list.addEventListener('mouseleave',()=>{$('hint').textContent='点按数值键入 · 双击行复位 · 长按滑轨微调 · 长按节点开菜单';});
$('search').addEventListener('input',e=>{searchQ=e.target.value.trim();buildList();});
$('search').addEventListener('keydown',e=>{e.stopPropagation();if(e.key==='Escape'){e.target.value='';searchQ='';buildList();e.target.blur();}});
$('sClr').addEventListener('click',()=>{$('search').value='';searchQ='';buildList();});

/* ---------- bottom fields ---------- */
function bindFld(fldId,suffix){
  const fld=$(fldId);
  fld.addEventListener('pointerup',()=>{
    if(fld.querySelector('.edwrap')||DR)return;
    const id=sel+suffix;if(!D.has(id))return;
    const nd=nodes.find(n=>n.id===sel);
    if(suffix==='.gain'&&NOGAIN[nd.type])return;
    openEditor(fld,id);
  });
}
bindFld('fFld','.freq');bindFld('gFld','.gain');
let qDR=null;
$('qFld').addEventListener('pointerdown',e=>{e.preventDefault();$('qFld').setPointerCapture(e.pointerId);$('qFld').classList.add('drag');qDR={lx:e.clientX,snap:snap(),moved:false};});
$('qFld').addEventListener('pointermove',e=>{if(!qDR)return;const dx=e.clientX-qDR.lx;qDR.lx=e.clientX;qDR.moved=setVal(sel+'.q',values[sel+'.q']*Math.pow(2,dx/120),'none')||qDR.moved;});
function endQ(){if(qDR){if(qDR.moved&&anyDiff(qDR.snap))pushUndo(qDR.snap,'Q 字段');qDR=null;$('qFld').classList.remove('drag');}}
$('qFld').addEventListener('pointerup',endQ);
$('qFld').addEventListener('pointercancel',endQ);
$('btnSolo').addEventListener('click',()=>setSolo(sel));
$('btnPwr').addEventListener('click',()=>toggleNode(sel));
$('btnFine').addEventListener('click',()=>{view.fine=!view.fine;updateFoot();vib(6);toast(view.fine?'画布微调 ×0.12 开启':'画布微调关闭','info');});
$('btnMulti').addEventListener('click',()=>{view.multi=!view.multi;selSet=new Set([sel]);updateFoot();toast(view.multi?'多选模式：点按节点加入选集':'多选关闭','info');});
$('btnDel').addEventListener('click',()=>removeNode(sel));
$('nMinus').addEventListener('click',()=>removeNode(sel));
$('nPlus').addEventListener('click',()=>addNode(clamp(Math.sqrt((values[sel+'.freq']||1000)*20000),400,16000),0));
document.querySelectorAll('.rb').forEach(b=>b.addEventListener('click',()=>{view.range=+b.dataset.r;view.dBc=0;updateFoot();}));
$('bulk').addEventListener('click',e=>{
  const b=e.target.closest('button');if(!b)return;
  const ids=[...selSet].filter(id=>nodes.some(n=>n.id===id));if(!ids.length)return;
  const a=b.dataset.a;
  if(a==='clr'){selSet=new Set([sel]);updateFoot();return;}
  pushUndo(snap(),'批量 '+a+' ×'+ids.length);
  if(a==='del'){for(const id of ids)if(nodes.length>1)removeNode(id,true);}
  else for(const id of ids){
    const nd=nodes.find(n=>n.id===id);if(!nd)continue;
    if(a==='g-'&&!NOGAIN[nd.type])setVal(id+'.gain',values[id+'.gain']-.5,'none');
    if(a==='g+'&&!NOGAIN[nd.type])setVal(id+'.gain',values[id+'.gain']+.5,'none');
    if(a==='q-')setVal(id+'.q',values[id+'.q']/1.15,'none');
    if(a==='q+')setVal(id+'.q',values[id+'.q']*1.15,'none');
    if(a==='inv'&&!NOGAIN[nd.type])setVal(id+'.gain',-values[id+'.gain'],'none');
    if(a==='off')nd.enabled=false;
    if(a==='rst')for(const k of['freq','gain','q','order','mid','side','mode'])setVal(id+'.'+k,nd.d[k],'none');
  }
  buildList();updateDirty();updateFoot();curveDirty=true;audioDirty=true;scheduleSave();
});

/* ---------- toolbar / pops ---------- */
function closePops(except){for(const id of['srcPop','presetPop','hist','projPop','diagPop'])if(id!==except)$(id).hidden=true;}
document.querySelectorAll('[data-close]').forEach(b=>b.addEventListener('click',()=>{$(b.dataset.close).hidden=true;}));
function syncLegend(){$('lgRef').classList.toggle('on',!!values['t.ref']);$('lgRefTxt').textContent=view.compare?'编辑':'基线';$('lgSpec').classList.toggle('on',!!values['t.spec']);$('lgPhase').classList.toggle('on',!!values['t.phase']);$('lgSide').classList.toggle('on',!!values['t.scurve']);$('lgCur').classList.toggle('on',!!values['t.cursor']);$('lgPk').classList.toggle('on',!!values['t.peaks']);$('lgSg').classList.toggle('on',!!values['t.sg']);if(!values['t.cursor'])crSync();}
$('lgRef').addEventListener('click',()=>setVal('t.ref',values['t.ref']?0:1));
$('lgSpec').addEventListener('click',()=>setVal('t.spec',values['t.spec']?0:1));
$('lgPhase').addEventListener('click',()=>setVal('t.phase',values['t.phase']?0:1));
$('lgSide').addEventListener('click',()=>setVal('t.scurve',values['t.scurve']?0:1));
$('lgCur').addEventListener('click',()=>{setVal('t.cursor',values['t.cursor']?0:1);if(values['t.cursor']&&CR.a==null&&CR.b==null)toast('测量游标：点按图内放置 A / B，拖动游标读取 Δ','info');});
$('lgPk').addEventListener('click',()=>setVal('t.peaks',values['t.peaks']?0:1));
$('lgSg').addEventListener('click',()=>setVal('t.sg',values['t.sg']?0:1));
$('btnUndo').addEventListener('click',undo);
$('btnRedo').addEventListener('click',redo);
function setAB(on){if(view.compare===on)return;view.compare=on;$('btnAB').classList.toggle('held',on);$('bCmp').hidden=!on;rebuildChain();curveDirty=true;audioDirty=true;syncLegend();}
$('btnAB').addEventListener('pointerdown',e=>{e.preventDefault();ensureAudio();setAB(true);});
for(const ev of['pointerup','pointerleave','pointercancel'])$('btnAB').addEventListener(ev,()=>setAB(false));
$('btnAB').addEventListener('contextmenu',e=>e.preventDefault());
$('btnByp').addEventListener('click',()=>{view.bypass=!view.bypass;$('btnByp').classList.toggle('on',view.bypass);$('bByp').hidden=!view.bypass;curveDirty=true;audioDirty=true;updateFoot();});
$('btnMon').addEventListener('click',()=>{monitorOn=!monitorOn;$('btnMon').classList.toggle('off',!monitorOn);audioDirty=true;});
$('btnHist').addEventListener('click',()=>{closePops('hist');renderHist();$('hist').hidden=!$('hist').hidden;});
$('btnHelp').addEventListener('click',()=>{$('help').hidden=false;});
$('helpClose').addEventListener('click',()=>{$('help').hidden=true;});
$('help').addEventListener('pointerdown',e=>{if(e.target===$('help'))$('help').hidden=true;});
$('btnReset').addEventListener('click',()=>{pushUndo(snap(),'全部复位');restore(DEF_SNAP);toast('已复位为默认值','info',()=>undo());});
$('btnRand').addEventListener('click',()=>{
  pushUndo(snap(),'随机化');const rnd=mulberry32(Date.now()&0xffff),n=nodes.length;
  nodes.forEach((nd,i)=>{
    setVal(nd.id+'.freq',clamp(55*Math.pow(10,(i+.5)/n*2.3)*(.8+rnd()*.4),20,18000),'none');
    if(!NOGAIN[nd.type])setVal(nd.id+'.gain',(rnd()*2-1)*3.5+(i===0?1.2:i===n-1?-.8:0),'none');
    setVal(nd.id+'.q',.6+rnd()*1.9,'none');
  });
  setVal('p.bass',.8+rnd()*.6,'none');setVal('p.top',.8+rnd()*.6,'none');
  setVal('t.tilt',(rnd()*2-1)*1.2,'none');setVal('t.air',rnd()*2.2,'none');
  toast('已随机化 · 可撤销','info',()=>undo());
});
$('btnDiscard').addEventListener('click',()=>{if(!dirtyCount)return;const n=dirtyCount;pushUndo(snap(),'放弃 '+n+' 项');restore(baseline);toast('已放弃 '+n+' 项变更','warn',()=>undo());});

/* ---------- presets ---------- */
function factoryPresets(){
  const mk=(name,fn)=>{const s={v:{...DEF_SNAP.v},nodes:cloneN(DEF_SNAP.nodes),sel:'n1',tab:'n1'};fn(s);return{name,snap:s};};
  return[
    mk('平直',s=>{for(const n of s.nodes)s.v[n.id+'.gain']=0;}),
    mk('微笑曲线',s=>{s.v['n1.gain']=3;s.v['n4.gain']=2.5;s.v['n3.gain']=-1.2;}),
    mk('人声聚焦',s=>{s.v['n2.gain']=-1.5;s.v['n3.gain']=2;s.v['n4.gain']=1;s.v['t.lowcut']=80;}),
    mk('低频加固',s=>{s.v['n1.gain']=4;s.v['n1.q']=.8;s.v['n2.gain']=1;s.v['p.bass']=1.2;}),
  ];
}
function renderPresets(){
  const fac=$('facList');fac.innerHTML='';
  for(const p of factoryPresets()){
    const r=document.createElement('div');r.className='prow';
    r.innerHTML=`<span class="pn">${p.name}<i>出厂</i></span>`;
    const b=document.createElement('button');b.textContent='载入';
    b.addEventListener('click',()=>{pushUndo(snap(),'载入预设 '+p.name);restore(p.snap);toast('已载入 '+p.name,'ok');});
    r.appendChild(b);fac.appendChild(r);
  }
  const usr=$('usrList');usr.innerHTML='';
  const slots=LS.get('x176.presets')||[null,null,null,null];
  slots.forEach((s,i)=>{
    const r=document.createElement('div');r.className='prow';
    r.innerHTML=`<span class="pn">${s?s.name:'空槽 '+(i+1)}<i>${s?s.time:'未保存'}</i></span>`;
    const load=document.createElement('button');load.textContent='载入';load.disabled=!s;
    load.addEventListener('click',()=>{const p=sanitizePatch(s.snap);if(!p){toast('槽数据损坏','warn');return;}pushUndo(snap(),'载入槽 '+(i+1));restore(p);toast('已载入槽 '+(i+1),'ok');});
    const save=document.createElement('button');save.textContent='存';
    save.addEventListener('click',()=>{slots[i]={name:'槽 '+(i+1)+' · '+ts(),time:new Date().toLocaleString(),snap:snap()};LS.set('x176.presets',slots);renderPresets();toast('已保存到槽 '+(i+1),'ok');});
    r.append(load,save);
    if(s){const del=document.createElement('button');del.className='danger';del.textContent='删';
      del.addEventListener('click',()=>{slots[i]=null;LS.set('x176.presets',slots);renderPresets();toast('槽 '+(i+1)+' 已清空','warn');});
      r.appendChild(del);}
    usr.appendChild(r);
  });
}
$('btnPreset').addEventListener('click',()=>{closePops('presetPop');renderPresets();$('presetPop').hidden=!$('presetPop').hidden;});
function hostSave(name,text){try{if(window.X176Host&&X176Host.saveJson){X176Host.saveJson(name,text);return true;}}catch(_){}return false;}
$('btnJsonOut').addEventListener('click',()=>{
  const text=JSON.stringify({app:'X176-TUNE',ver:4,time:new Date().toISOString(),patch:snap()},null,2);
  if(hostSave('x176_patch.json',text)){toast('已保存到 下载/x176_patch.json','ok');return;}
  const blob=new Blob([text],{type:'application/json'});
  const a=document.createElement('a');a.href=URL.createObjectURL(blob);a.download='x176_patch.json';
  document.body.appendChild(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(a.href),2000);
  toast('已导出 JSON','ok');
});
/* 导入/会话恢复前的结构校验与清洗 */
function sanitizePatch(p){
  if(!p||typeof p!=='object'||!p.v||!Array.isArray(p.nodes)||!p.nodes.length)return null;
  const ns=[],seen=new Set();
  for(const n of p.nodes.slice(0,MAX_NODES)){
    if(!n||typeof n.id!=='string'||!/^n\d+$/.test(n.id)||seen.has(n.id))continue;seen.add(n.id);
    const d=n.d||{};
    ns.push({id:n.id,enabled:n.enabled!==false,type:TYPES[n.type]?n.type:'bell',name:String(n.name||'').slice(0,10),
      d:{freq:clamp(+d.freq||1000,20,20000),gain:clamp(+d.gain||0,-12,12),q:clamp(+d.q||1,.1,10),
         mid:clamp(d.mid===undefined?1:+d.mid,0,2),side:clamp(d.side===undefined?1:+d.side,0,2),
         mode:MODES[d.mode]?d.mode:'st',order:[12,24,36,48].includes(+d.order)?+d.order:12}});
  }
  if(!ns.length)return null;
  const v={};for(const k in p.v){const x=p.v[k];if(typeof x==='number'||typeof x==='string')v[k]=x;}
  return {v,nodes:ns,sel:ns.some(n=>n.id===p.sel)?p.sel:ns[0].id,tab:typeof p.tab==='string'?p.tab:ns[0].id,chain:cloneChain(p.chain)};
}
$('btnJsonIn').addEventListener('click',()=>$('fileIn').click());
$('fileIn').addEventListener('change',e=>{
  const f=e.target.files[0];e.target.value='';if(!f)return;
  const rd=new FileReader();
  rd.onload=()=>{try{
    const j=JSON.parse(rd.result),p=sanitizePatch(j.patch||j);
    if(!p)throw 0;
    pushUndo(snap(),'导入 JSON');restore(p);toast('已导入 '+f.name,'ok');
  }catch(_){toast('JSON 无效：需含 v 与 nodes','warn');}};
  rd.readAsText(f);
});

/* ---------- v4 工程 / 补丁 / 快照 ---------- */
let renamingPatch=null;
function patchLetter(i){return String.fromCharCode(65+(i%26));}
function capturePatch(){
  if(!project||!activePatchId)return;
  const p=project.patches.find(x=>x.id===activePatchId);if(!p)return;
  p.snap=snap();p.updated=Date.now();
  if(baseline)p.base=cloneSnap(baseline);
}
function savePatchHist(){
  if(!activePatchId)return;
  patchHist.set(activePatchId,{u:undoStack.slice(),r:redoStack.slice()});
}
function loadPatchHist(){
  const h=patchHist.get(activePatchId);
  undoStack.length=0;redoStack.length=0;
  if(h){undoStack.push(...h.u);redoStack.push(...h.r);}
  syncUR();renderHist();
}
function syncPatchChip(){
  if(!project||!$('patchName'))return;
  const i=project.patches.findIndex(p=>p.id===activePatchId),p=project.patches[i];
  $('patchName').textContent=p?patchLetter(i):'A';
  $('patchChip').classList.toggle('dirty',dirtyCount>0);
  $('patchChip').title='工程：'+(project.name||'X176 SESSION')+' · 当前补丁 '+(p?p.name:'—')+(dirtyCount?' · '+dirtyCount+' 处未编译':'');
}
function initProject(){
  const raw=LS.get(PROJ_KEY);
  if(raw&&Array.isArray(raw.patches)&&raw.patches.length){
    project=raw;project.ver=4;project.name=raw.name||'X176 SESSION';project.created=raw.created||Date.now();
    project.patches=raw.patches.map((p,i)=>{
      const sp=sanitizePatch(p.snap);
      return sp?{id:p.id||('p'+(i+1)),name:p.name||(patchLetter(i)+' · 补丁'),note:p.note||'',created:p.created||Date.now(),updated:p.updated||Date.now(),snap:sp,base:sanitizePatch(p.base)||cloneSnap(sp)}:null;
    }).filter(Boolean).slice(0,8);
    project.snaps=(raw.snaps||[]).map(s=>{const sp=sanitizePatch(s.snap);return sp?{id:s.id||('s'+(++snapSeq)),name:s.name||'SNAP',time:s.time||'',snap:sp}:null;}).filter(Boolean).slice(0,24);
    if(!project.patches.length){
      const sp=sanitizePatch(LS.get('x176.session'))||snap();
      project.patches.push({id:'pa',name:'A · 主调',note:'初始补丁',created:Date.now(),updated:Date.now(),snap:sp,base:cloneSnap(sp)});
    }
    project.measSnaps=Array.isArray(raw.measSnaps)?raw.measSnaps.slice(0,8):[];
    project.measBase=raw.measBase||null;
    project.measEvents=Array.isArray(raw.measEvents)?raw.measEvents.slice(0,16):[];
    MEAS_BASE=project.measBase||null;renderMeasBase();
    MEAS_EVENTS.splice(0,MEAS_EVENTS.length,...project.measEvents);renderMeasEvents();
    patchSeq=Math.max(project.patches.length,...project.patches.map(p=>parseInt(String(p.id).replace(/\D/g,''))||0));
    activePatchId=project.patches.some(p=>p.id===project.active)?project.active:project.patches[0].id;
    project.active=activePatchId;
    const ap=project.patches.find(p=>p.id===activePatchId);
    baseline=cloneSnap(sanitizePatch(ap.base)||ap.snap);
    restore(ap.snap);
  }else{
    project={ver:4,name:'X176 SESSION',created:Date.now(),patches:[],snaps:[],active:null,measSnaps:[]};
    const sp=sanitizePatch(LS.get('x176.session'))||snap();
    project.patches.push({id:'pa',name:'A · 主调',note:'初始补丁',created:Date.now(),updated:Date.now(),snap:sp,base:cloneSnap(baseline)});
    activePatchId='pa';project.active='pa';patchSeq=1;
  }
  snapSeq=Math.max(snapSeq,project.snaps.length);
  syncMeasSnaps();
  LS.set(PROJ_KEY,project);
  loadPatchHist();
  renderProject();syncPatchChip();
}
function switchPatch(id){
  if(!project||id===activePatchId)return;
  const p=project.patches.find(x=>x.id===id);if(!p)return;
  savePatchHist();capturePatch();activePatchId=id;project.active=id;
  baseline=cloneSnap(sanitizePatch(p.base)||p.snap);
  restore(p.snap);loadPatchHist();renderProject();syncPatchChip();LS.set(PROJ_KEY,project);
  toast('切换到 '+p.name,'info');
}
function addPatch(){
  if(!project)return;
  if(project.patches.length>=8){toast('最多 8 个补丁','warn');return;}
  savePatchHist();capturePatch();
  const i=project.patches.length,s=snap();
  const p={id:'p'+(++patchSeq),name:patchLetter(i)+' · 新补丁',note:'新补丁基线',created:Date.now(),updated:Date.now(),snap:cloneSnap(s),base:cloneSnap(s)};
  project.patches.push(p);activePatchId=p.id;project.active=p.id;
  baseline=cloneSnap(s);updateDirty();loadPatchHist();renderProject();syncPatchChip();LS.set(PROJ_KEY,project);toast('已新建补丁 '+p.name,'ok');
}
function dupPatch(){
  if(!project)return;
  if(project.patches.length>=8){toast('最多 8 个补丁','warn');return;}
  savePatchHist();capturePatch();
  const i=project.patches.length;
  const s=snap();
  const p={id:'p'+(++patchSeq),name:patchLetter(i)+' · 副本',note:'复制自当前补丁',created:Date.now(),updated:Date.now(),snap:cloneSnap(s),base:cloneSnap(s)};
  project.patches.push(p);activePatchId=p.id;project.active=p.id;
  baseline=cloneSnap(s);updateDirty();loadPatchHist();renderProject();syncPatchChip();LS.set(PROJ_KEY,project);toast('已复制为 '+p.name,'ok');
}
function deletePatch(id){
  if(!project)return;
  if(project.patches.length<=1){toast('至少保留 1 个补丁','warn');return;}
  const i=project.patches.findIndex(p=>p.id===id);if(i<0)return;
  const name=project.patches[i].name;
  savePatchHist();capturePatch();
  project.patches.splice(i,1);patchHist.delete(id);
  if(activePatchId===id){
    const np=project.patches[Math.min(i,project.patches.length-1)];
    activePatchId=np.id;project.active=np.id;
    baseline=cloneSnap(sanitizePatch(np.base)||np.snap);
    restore(np.snap);loadPatchHist();
  }
  renderProject();syncPatchChip();LS.set(PROJ_KEY,project);toast('已删除 '+name,'warn');
}
function captureSnapshot(){
  if(!project)return;
  capturePatch();
  const s={id:'s'+(++snapSeq),name:'S'+(snapSeq)+' · '+ts(),time:new Date().toLocaleString(),snap:snap()};
  project.snaps.unshift(s);if(project.snaps.length>24)project.snaps.pop();
  selSnapId=s.id;LS.set(PROJ_KEY,project);renderProject();toast('已捕获快照 '+s.name,'ok');
}
function applySnapshot(id){
  if(!project)return;
  const s=project.snaps.find(x=>x.id===id);if(!s)return;
  pushUndo(snap(),'载入快照 '+s.name);restore(s.snap);toast('已载入 '+s.name,'ok');
}
function diffSnaps(a,b){
  let p=0,nd=0,ch=0;
  for(const k in a.v)if(a.v[k]!==b.v[k])p++;
  for(const n of a.nodes){const m=b.nodes.find(x=>x.id===n.id);if(!m||m.enabled!==n.enabled||m.type!==n.type)nd++;}
  if(!chainSame(a.chain,b.chain))ch=1;
  return{p,nd,ch};
}
function renderProject(){
  if(!project)return;
  $('projName').textContent=project.name||'X176 SESSION';
  $('projMeta').textContent=`${project.patches.length} 补丁 · ${project.snaps.length} 快照 · ${new Date(project.created).toLocaleDateString()}`;
  const pl=$('patchList');pl.innerHTML='';
  project.patches.forEach((p,i)=>{
    const row=document.createElement('div');row.className='pitem'+(p.id===activePatchId?' on':'');
    if(renamingPatch===p.id){
      row.innerHTML=`<span class="pid">${patchLetter(i)}</span><input class="pnm-in" style="flex:1;min-width:0;height:20px;border:1px solid var(--red);background:var(--paper);font:10px var(--mono);padding:0 4px" value="${esc(p.name)}">`;
      const ok=document.createElement('button');ok.className='pri';ok.textContent='确定';
      const cancel=document.createElement('button');cancel.textContent='取消';
      row.append(ok,cancel);
      const inp=row.querySelector('input');
      const done=save=>{if(save&&inp.value.trim()){p.name=inp.value.trim().slice(0,18);}renamingPatch=null;renderProject();syncPatchChip();LS.set(PROJ_KEY,project);};
      ok.addEventListener('click',()=>done(true));cancel.addEventListener('click',()=>done(false));
      inp.addEventListener('keydown',ev=>{ev.stopPropagation();if(ev.key==='Enter')done(true);if(ev.key==='Escape')done(false);});
      setTimeout(()=>{inp.focus();inp.select();},30);
    }else{
      row.innerHTML=`<span class="pid">${patchLetter(i)}</span><span class="pnm">${esc(p.name)}<i>${esc(p.note||('更新 '+new Date(p.updated).toLocaleTimeString()))}</i></span>`;
      const load=document.createElement('button');load.className=p.id===activePatchId?'pri':'';load.textContent=p.id===activePatchId?'当前':'载入';
      load.addEventListener('click',()=>switchPatch(p.id));
      const ren=document.createElement('button');ren.textContent='改名';
      ren.addEventListener('click',()=>{renamingPatch=p.id;renderProject();});
      const del=document.createElement('button');del.className='danger';del.textContent='删';
      del.addEventListener('click',()=>deletePatch(p.id));
      row.append(load,ren,del);
    }
    pl.appendChild(row);
  });
  const sl=$('snapList');sl.innerHTML='';
  if(!project.snaps.length){sl.innerHTML='<div class="note">暂无快照 · 点按“捕获当前”保存一个状态</div>';}
  project.snaps.forEach(s=>{
    const row=document.createElement('div');row.className='pitem'+(s.id===selSnapId?' on':'');
    row.innerHTML=`<span class="pid">S</span><span class="pnm">${esc(s.name)}<i>${esc(s.time)}${s.id===selSnapId?' · Morph 目标':''}</i></span>`;
    const load=document.createElement('button');load.textContent='载入';
    load.addEventListener('click',()=>applySnapshot(s.id));
    const pick=document.createElement('button');pick.className=s.id===selSnapId?'pri':'';pick.textContent='M';
    pick.title='设为 Morph 目标';
    pick.addEventListener('click',()=>{selSnapId=s.id;$('morphR').value=0;$('morphV').textContent='0%';renderProject();});
    const del=document.createElement('button');del.className='danger';del.textContent='删';
    del.addEventListener('click',()=>{project.snaps=project.snaps.filter(x=>x.id!==s.id);if(selSnapId===s.id)selSnapId=null;LS.set(PROJ_KEY,project);renderProject();toast('快照已删除','warn');});
    row.append(load,pick,del);sl.appendChild(row);
  });
  const has=!!(selSnapId&&project.snaps.some(s=>s.id===selSnapId));
  $('morphR').disabled=!has;$('morphNote').textContent=has?'拖动滑块，从当前基线连续过渡到所选快照；松开后写入历史':'先在快照行点 M 选择 Morph 目标';
}
function morphTarget(){return project&&project.snaps.find(s=>s.id===selSnapId)||null;}
function morphApply(pct){
  const B=morphTarget();if(!B)return;
  if(!morphBase)morphBase=snap();
  const A=morphBase,t=pct/100,v={...A.v};
  for(const k in v){
    const bv=B.snap.v[k];if(bv===undefined)continue;
    const d=D.get(k);
    if(d&&(d.type==='select'||d.type==='toggle')){v[k]=t<.5?v[k]:bv;continue;}
    if(typeof v[k]==='number'&&typeof bv==='number'){
      v[k]=d&&d.log&&v[k]>0&&bv>0?v[k]*Math.pow(bv/v[k],t):v[k]+(bv-v[k])*t;
    }
  }
  values=v;
  const ns=cloneN(A.nodes);
  for(const n of ns){
    const bn=B.snap.nodes.find(m=>m.id===n.id);if(!bn)continue;
    if(t>=.5){n.type=bn.type;n.enabled=bn.enabled;n.d.mode=bn.d.mode;n.d.order=bn.d.order;}
    n.d.freq=Math.pow(2,Math.log2(Math.max(20,n.d.freq))*(1-t)+Math.log2(Math.max(20,bn.d.freq))*t);
    for(const k of['gain','q','mid','side'])n.d[k]=n.d[k]*(1-t)+bn.d[k]*t;
  }
  nodes=ns;
  chainCfg=t<.5?cloneChain(A.chain):cloneChain(B.snap.chain);
  rebuildDefs();curveDirty=true;audioDirty=true;diagDirty=true;
  refreshRows();updateFoot();updateDirty();
  $('morphV').textContent=Math.round(pct)+'%';
}
function exportProject(){
  if(!project)return;
  capturePatch();
  const text=JSON.stringify({app:'X176-TUNE',ver:4,time:new Date().toISOString(),project},null,2);
  if(hostSave('x176_project.json',text)){toast('已保存到 下载/x176_project.json · '+project.patches.length+' 补丁 / '+project.snaps.length+' 快照','ok');return;}
  const blob=new Blob([text],{type:'application/json'});
  const a=document.createElement('a');a.href=URL.createObjectURL(blob);a.download='x176_project.json';
  document.body.appendChild(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(a.href),2000);
  toast('已导出工程 · '+project.patches.length+' 补丁 / '+project.snaps.length+' 快照','ok');
}
function importProjectJSON(j){
  let src=j&&j.project?j.project:j;
  if(src&&Array.isArray(src.patches)){
    const ps=src.patches.map((p,i)=>{const sp=sanitizePatch(p.snap);return sp?{id:p.id||('p'+(i+1)),name:p.name||(patchLetter(i)+' · 补丁'),note:p.note||'',created:p.created||Date.now(),updated:p.updated||Date.now(),snap:sp,base:sanitizePatch(p.base)||cloneSnap(sp)}:null;}).filter(Boolean).slice(0,8);
    if(!ps.length)throw 0;
    pushUndo(snap(),'导入工程');
    project={ver:4,name:src.name||'IMPORTED',created:src.created||Date.now(),patches:ps,snaps:[],active:ps[0].id,
      measSnaps:Array.isArray(src.measSnaps)?src.measSnaps.slice(0,8):[],measBase:src.measBase||null,
      measEvents:Array.isArray(src.measEvents)?src.measEvents.slice(0,16):[]};
    MEAS_BASE=project.measBase||null;renderMeasBase();
    MEAS_EVENTS.splice(0,MEAS_EVENTS.length,...project.measEvents);renderMeasEvents();
    project.snaps=(src.snaps||[]).map(s=>{const sp=sanitizePatch(s.snap);return sp?{id:s.id||('s'+(++snapSeq)),name:s.name||'SNAP',time:s.time||'',snap:sp}:null;}).filter(Boolean).slice(0,24);
    patchSeq=Math.max(ps.length,...ps.map(p=>parseInt(String(p.id).replace(/\D/g,''))||0));
    activePatchId=ps[0].id;baseline=cloneSnap(ps[0].base||ps[0].snap);restore(ps[0].snap);
    loadPatchHist();syncMeasSnaps();LS.set(PROJ_KEY,project);renderProject();syncPatchChip();toast('工程已导入 · '+ps.length+' 补丁','ok');
    return;
  }
  const sp=sanitizePatch(j&&j.patch?j.patch:j);if(!sp)throw 0;
  capturePatch();
  const p={id:'p'+(++patchSeq),name:'导入 · '+((j&&j.name)||'PATCH'),note:'工程外补丁',created:Date.now(),updated:Date.now(),snap:sp,base:cloneSnap(sp)};
  project.patches.push(p);if(project.patches.length>8)project.patches.shift();
  activePatchId=p.id;project.active=p.id;baseline=cloneSnap(p.base);restore(sp);
  loadPatchHist();LS.set(PROJ_KEY,project);renderProject();syncPatchChip();toast('已导入补丁','ok');
}

/* ---------- v4 信号链面板 ---------- */
const MOD_LABELS={eq:'EQ',dyn:'DYNAMICS',tone:'TONE',drive:'DRIVE',lim:'LIMIT'};
function toggleModule(id){
  const on=!chainCfg.byp[id];
  pushUndo(snap(),'链路 '+(on?'旁通 ':'启用 ')+(MOD_LABELS[id]||id));
  chainCfg.byp[id]=chainCfg.byp[id]?0:1;
  rebuildChain();curveDirty=true;audioDirty=true;diagDirty=true;
  updateDirty();buildList();toast((chainCfg.byp[id]?'已旁通 ':'已启用 ')+(MOD_LABELS[id]||id),'info');
}
function moveNode(id,dir){
  const i=nodes.findIndex(n=>n.id===id),j=i+dir;
  if(i<0||j<0||j>=nodes.length)return;
  pushUndo(snap(),'节点顺序 '+(i+1)+'↔'+(j+1));
  [nodes[i],nodes[j]]=[nodes[j],nodes[i]];
  rebuildDefs();rebuildChain();buildTabs();buildList();updateCounts();updateDirty();updateFoot();
  curveDirty=true;audioDirty=true;toast('已调整节点处理顺序','info');
}
  function renderSignal(host){
  host.innerHTML='';
  const sr=Math.round(SR()/1000*10)/10,os=values['c.os'],lat=(values['c.block']/SR()*1000).toFixed(2);
  const pk=aMain?aMain.reduce((a,b)=>Math.max(a,b),-99):0;
  const wrap=document.createElement('div');
  wrap.innerHTML=`
    <div class="note" style="padding:2px 2px 5px">IN → EQ → DYNAMICS → TONE → DRIVE → LIMIT → OUTPUT</div>
    <div class="mod ${chainCfg.byp.eq?'bp':''}">
      <div class="mod-h"><b>EQ · 节点矩阵</b><i>${nodes.length} NODES</i><button class="pwr ${chainCfg.byp.eq?'':'on'}" data-mod="eq">${chainCfg.byp.eq?'BYP':'ON'}</button></div>
      <div class="mod-b">
        <div class="kv"><span>采样率 / 过采样</span><b>${sr} kHz · ×${os}</b></div>
        <div class="kv"><span>曲线峰值</span><b id="sigPk">${pk>0?'+':''}${pk.toFixed(1)} dB</b></div>
        <div class="kv"><span>高通 / 低通</span><b>${fmtF(values['t.lowcut'])} / ${fmtF(values['t.highcut'])}</b></div>
        <div class="norder">${nodes.map((n,i)=>`<div class="no"><button data-mv="up" data-nid="${n.id}" ${i?'':'disabled'}>▲</button><button data-mv="down" data-nid="${n.id}" ${i<nodes.length-1?'':'disabled'}>▼</button><b>${i+1}. ${esc(labelOf(n))} · ${fmtF(values[n.id+'.freq'])}</b><button class="nt" data-nt="${n.id}">${n.enabled?'ON':'OFF'}</button></div>`).join('')}</div>
      </div>
    </div>
    <div class="mod ${chainCfg.byp.dyn?'bp':''}">
      <div class="mod-h"><b>DYNAMICS · 压缩</b><i>GR <span id="sigGr">${compGr.toFixed(1)}</span> dB</i><button class="pwr ${chainCfg.byp.dyn?'':'on'}" data-mod="dyn">${chainCfg.byp.dyn?'BYP':'ON'}</button></div>
      <div class="mod-b">
        <div class="kv"><span>阈值 / 比率</span><b>${fmtdB(values['d.thr'])} dB · ${values['d.ratio'].toFixed(1)}:1</b></div>
        <div class="kv"><span>启动 / 释放</span><b>${values['d.atk'].toFixed(1)} ms / ${Math.round(values['d.rel'])} ms</b></div>
        <div class="kv"><span>补偿 / 并行</span><b>${fmtdB(values['d.mk'])} dB · ${Math.round(values['d.mix'])}%</b></div>
      </div>
    </div>
    <div class="mod ${chainCfg.byp.tone?'bp':''}">
      <div class="mod-h"><b>TONE · 音色层</b><i>TILT ${values['t.tilt'].toFixed(1)}</i><button class="pwr ${chainCfg.byp.tone?'':'on'}" data-mod="tone">${chainCfg.byp.tone?'BYP':'ON'}</button></div>
      <div class="mod-b">
        <div class="kv"><span>温暖 / 空气</span><b>${fmtdB(values['t.warm'])} / ${fmtdB(values['t.air'])} dB</b></div>
        <div class="kv"><span>齿音衰减</span><b>${fmtdB(values['t.sib'])} dB</b></div>
      </div>
    </div>
    <div class="mod ${chainCfg.byp.drive?'bp':''}">
      <div class="mod-h"><b>DRIVE · 谐波激励</b><i>${Math.round(values['t.drive'])}%</i><button class="pwr ${chainCfg.byp.drive?'':'on'}" data-mod="drive">${chainCfg.byp.drive?'BYP':'ON'}</button></div>
    </div>
    <div class="mod ${chainCfg.byp.lim?'bp':''}">
      <div class="mod-h"><b>LIMIT · 输出限幅</b><i>${fmtdB(values['c.limit'])} dB</i><button class="pwr ${chainCfg.byp.lim?'':'on'}" data-mod="lim">${chainCfg.byp.lim?'BYP':'ON'}</button></div>
    </div>
    <div class="mod">
      <div class="mod-h"><b>OUTPUT · 输出级</b><i>${fmtF(values['t.mono'])} MONO LO</i></div>
      <div class="mod-b">
        <div class="kv"><span>TRIM / 声场宽度</span><b>${fmtdB(values['c.trim'])} dB · ${values['t.width'].toFixed(2)}×</b></div>
        <div class="kv"><span>处理链延迟</span><b>${lat} ms · BLOCK ${values['c.block']}</b></div>
        <div class="kv"><span>数据源</span><b id="sigSrc">${srcState()==='bridge'?'LIVE · '+bridge.name:srcState()==='local'?'SIM · WebAudio':'SIM · 合成'}</b></div>
      </div>
    </div>`;
  host.appendChild(wrap);
  host.querySelectorAll('[data-mod]').forEach(b=>b.addEventListener('click',()=>toggleModule(b.dataset.mod)));
  host.querySelectorAll('[data-mv]').forEach(b=>b.addEventListener('click',()=>moveNode(b.dataset.nid,b.dataset.mv==='up'?-1:1)));
  host.querySelectorAll('[data-nt]').forEach(b=>b.addEventListener('click',()=>toggleNode(b.dataset.nt)));
}
function syncSignalLive(){
  if(activeTab!=='sig')return;
  const gr=$('sigGr');if(gr)gr.textContent=compGr.toFixed(1);
  const pkEl=$('sigPk');
  if(pkEl&&aMain){let pk=-99;for(let i=0;i<aMain.length;i++)if(aMain[i]>pk)pk=aMain[i];pkEl.textContent=(pk>0?'+':'')+pk.toFixed(1)+' dB';}
  const src=$('sigSrc');if(src)src.textContent=srcState()==='bridge'?'LIVE · '+bridge.name:srcState()==='local'?'SIM · WebAudio':'SIM · 合成';
}

/* ---------- v4 诊断引擎 ---------- */
function runDiagnostics(){
  if(!baseline||!project||!D.size)return;
  const out=[],sr=SR();
  const add=(sev,title,detail,opt={})=>out.push({id:'d'+(++diagSeq),sev,title,detail,...opt});
  nodes.forEach((n,i)=>{
    const f=values[n.id+'.freq'];
    if(f>sr*.45)add('e','N'+(i+1)+' 超出奈奎斯特安全区',`${fmtF(f)} > ${fmtF(sr*.45)}，高频系数将失真`,{fix:()=>setVal(n.id+'.freq',sr*.45,'none'),goto:()=>selectNode(n.id,true)});
    if(values[n.id+'.q']>8)add('i','N'+(i+1)+' Q 值偏高',`Q ${values[n.id+'.q'].toFixed(2)}，可能产生尖锐谐振`,{goto:()=>selectNode(n.id,true)});
    if(!n.enabled)add('i','N'+(i+1)+' 已停用',`${labelOf(n)} 当前不参与处理，编译为直通系数`,{goto:()=>selectNode(n.id,true)});
  });
  if(values['t.lowcut']>=values['t.highcut']-1)add('e','高通与低通冲突',`LOWCUT ${fmtF(values['t.lowcut'])} ≥ HIGHCUT ${fmtF(values['t.highcut'])}，通带被关闭`,{fix:()=>{const lc=clamp(Math.min(values['t.lowcut'],values['t.highcut']/2),20,2000);const hc=clamp(Math.max(values['t.highcut'],lc*4,4000),2000,20000);setVal('t.lowcut',lc,'none');setVal('t.highcut',hc,'none');},goto:()=>gotoParam('t.lowcut')});
  for(let i=0;i<nodes.length;i++)for(let j=i+1;j<nodes.length;j++){
    const a=nodes[i],b=nodes[j];
    if(a.type!=='bell'||b.type!=='bell')continue;
    const fa=values[a.id+'.freq'],fb=values[b.id+'.freq'];
    if(Math.abs(Math.log2(fa/fb))<1/6)add('i','节点频带重叠',`N${i+1} ${fmtF(fa)} 与 N${j+1} ${fmtF(fb)} 相距小于 1/6 oct`,{goto:()=>selectNode(a.id,true)});
  }
  let pk=-99;if(aMain)for(let i=0;i<aMain.length;i++)if(aMain[i]>pk)pk=aMain[i];
  const dynAdd=chainCfg.byp.dyn?0:values['d.mk'];
  const head=values['c.head'];
  if(pk+dynAdd>-head)add('w','余量超限',`曲线峰值 ${pk.toFixed(1)} dB + 补偿 ${dynAdd.toFixed(1)} dB 超过 HEADROOM ${head} dB`,{fix:()=>{for(const n of nodes)if(!NOGAIN[n.type])setVal(n.id+'.gain',clamp(values[n.id+'.gain']-(pk+dynAdd+head+.5),-12,12),'none');},goto:()=>gotoParam('c.head')});
  if(chainCfg.byp.eq)add('i','EQ 模块已旁通','所有节点仍保留，但当前不参与曲线与音频',{goto:()=>{activeTab='sig';buildTabs();buildList();}});
  if(chainCfg.byp.dyn)add('i','动态模块已旁通','压缩器直通，补偿增益与混合比不起作用',{goto:()=>{activeTab='sig';buildTabs();buildList();}});
  if(dirtyCount>0)add('i','存在未编译变更',`${dirtyCount} 处改动尚未写入基线/系数头文件`,{goto:()=>$('btnSave').focus()});
  if(bridge.seen&&!bridge.active())add('w','桥接数据已断流',`最后一次数据 ${(performance.now()-bridge.last).toFixed(0)} ms 前，已回落 SIM`,{goto:()=>{closePops('srcPop');$('srcPop').hidden=false;}});
  if(view.solo)add('i','独奏监听中','当前仅试听所选频带，不改变参数',{goto:()=>setSolo(view.solo)});
  // V4：实时测量并入统一体检
  if(bridge.active()){
    if(bridge.corr<-0.05)add('w','相位：左右相关为负',`COR ${bridge.corr.toFixed(2)}，检查反相或 M/S 处理`,{fix:()=>{for(const n of nodes)if(values[n.id+'.mode']==='st')setVal(n.id+'.mode','ms','none');},goto:()=>{if(nodes[0])selectNode(nodes[0].id,true);}});
    else if(bridge.corr>0.98)add('i','声场：近乎单声道',`COR ${bridge.corr.toFixed(2)}，侧声道能量过低`,{fix:()=>{const n=nodes.find(x=>(values[x.id+'.side']||0)===0);if(n)setVal(n.id+'.side',.25,'none');},goto:()=>{if(nodes[0])selectNode(nodes[0].id,true);}});
    if(meterStats.pk-meterStats.rms>18)add('i','动态：峰均差偏大',`DR ${(meterStats.pk-meterStats.rms).toFixed(1)} dB，注意瞬态与限幅`,{goto:()=>{activeTab='dyn';buildTabs();buildList();}});
    const sp=bridge.spec;
    if(sp&&sp.tilt<-18)add('i','平衡：低频能量偏高',`TILT ${sp.tilt.toFixed(1)} dB`,{goto:()=>focusWarn('low')});
    else if(sp&&sp.tilt>2)add('i','平衡：高频偏多',`TILT +${sp.tilt.toFixed(1)} dB`,{goto:()=>focusWarn('high')});
    if(MEAS_BASE){
      const dC=bridge.corr-MEAS_BASE.cor,dT=(sp?sp.tilt:0)-MEAS_BASE.tilt,dD=(meterStats.pk-meterStats.rms)-MEAS_BASE.dr;
      const sg=v=>(v>=0?'+':'')+v.toFixed(1);
      if(Math.abs(dC)>0.3)add('i','基线偏差：相关度',`ΔCOR ${(dC>=0?'+':'')+dC.toFixed(2)}（基线 ${MEAS_BASE.cor.toFixed(2)}）`,{goto:()=>focusWarn('phase')});
      if(sp&&Math.abs(dT)>6)add('i','基线偏差：频谱倾斜',`ΔTILT ${sg(dT)} dB（基线 ${MEAS_BASE.tilt.toFixed(1)} dB）`,{goto:()=>focusWarn('low')});
      if(Math.abs(dD)>6)add('i','基线偏差：动态余量',`ΔDR ${sg(dD)} dB（基线 ${MEAS_BASE.dr.toFixed(1)} dB）`,{goto:()=>{activeTab='dyn';buildTabs();buildList();}});
    }
  }
  const errs=out.filter(x=>x.sev==='e').length,warns=out.filter(x=>x.sev==='w').length;
  diagIssues=out;diagDirty=false;
  const b=$('diagB');if(b){b.classList.toggle('ok',!errs&&!warns);b.classList.toggle('warn',!errs&&warns);$('diagCt').textContent=String(errs+warns);}
  if(!$('diagPop').hidden)renderDiagList();
  $('diagN').textContent=String(out.length);
}
function renderDiagList(){
  const box=$('diagList');box.innerHTML='';
  if(!diagIssues.length){box.innerHTML='<div class="note">全部检查通过 · DSP 结构、余量、编译状态均正常</div>';return;}
  const groups=[['e','错误'],['w','警告'],['i','建议']];
  for(const [sev,label] of groups){
    const items=diagIssues.filter(x=>x.sev===sev);
    if(!items.length)continue;
    const key='x176.diagGrp.'+sev;
    const open=LS.get(key)!=='0';
    const head=document.createElement('div');head.className='dgrp';
    head.innerHTML=`<span class="sev ${sev}">${sev==='e'?'E':sev==='w'?'W':'I'}</span>${label} · ${items.length}<span class="dchev">${open?'▾':'▸'}</span>`;
    head.addEventListener('click',()=>{LS.set(key,open?'0':'1');renderDiagList();});
    box.appendChild(head);
    if(!open)continue;
    for(const iss of items){
      const row=document.createElement('div');row.className='diag';
      row.innerHTML=`<span class="sev ${iss.sev}">${iss.sev==='e'?'E':iss.sev==='w'?'W':'I'}</span><div class="dt2"><b>${iss.title}</b><i>${iss.detail}</i></div>`;
      const act=document.createElement('div');act.className='dact';
      if(iss.goto){const g=document.createElement('button');g.textContent='定位';g.addEventListener('click',()=>{iss.goto();});act.appendChild(g);}
      if(iss.fix){const f=document.createElement('button');f.className='fx';f.textContent='修复';f.addEventListener('click',()=>applyFix(iss));act.appendChild(f);}
      row.appendChild(act);box.appendChild(row);
    }
  }
}
function applyFix(iss){
  if(!iss||!iss.fix)return;
  const s=snap();iss.fix();
  if(anyDiff(s)){pushUndo(s,'诊断修复：'+iss.title);curveDirty=true;audioDirty=true;}
  updateDirty();buildList();updateFoot();scheduleSave();diagDirty=true;runDiagnostics();
  toast('已修复：'+iss.title,'ok');
}
function fixAllDiagnostics(){
  const fixes=diagIssues.filter(x=>x.fix);
  if(!fixes.length){toast('没有可自动修复的项','info');return;}
  const s=snap();for(const f of fixes)f.fix();
  if(anyDiff(s))pushUndo(s,'诊断修复 ×'+fixes.length);
  updateDirty();buildList();updateFoot();curveDirty=true;audioDirty=true;scheduleSave();diagDirty=true;runDiagnostics();
  toast('已修复 '+fixes.length+' 项','ok');
}

/* ---------- v4 命令面板 ---------- */
function regCmd(id,title,group,keys,run){CMDS.set(id,{id,title,group,keys:keys||'',run});}
function fuzzy(q,s){
  q=q.toLowerCase();s=s.toLowerCase();
  if(!q)return 1;
  const i=s.indexOf(q);if(i>=0)return 100-i*2;
  let qi=0,score=0,last=-1;
  for(let k=0;k<s.length&&qi<q.length;k++){
    if(s[k]===q[qi]){score+=last<0?6:Math.max(1,4-(k-last));last=k;qi++;}
  }
  return qi===q.length?score:0;
}
let ckSel=0,ckItems=[];
function ckCollect(q){
  const items=[];
  if(!q){
    for(const id of CMD_RECENT.slice(0,5)){const c=CMDS.get(id);if(c)items.push({group:'最近',title:c.title,hint:c.keys,cid:c.id,run:c.run});}
  }
  for(const c of CMDS.values()){
    const sc=fuzzy(q,c.title+' '+c.id+' '+(c.group||''));
    if(q&&!sc)continue;
    items.push({group:c.group||'命令',title:c.title,hint:c.keys||'',cid:c.id,run:c.run,score:sc+20});
  }
  if(q){
    for(const[id,d]of D){
      const sc=fuzzy(q,d.label+' '+d.name+' '+d.id);
      if(sc)items.push({group:'参数',title:'定位参数 · '+d.label+' · '+d.name,hint:d.id,run:()=>gotoParam(id),score:sc});
    }
    for(let i=0;i<nodes.length;i++){
      const n=nodes[i],sc=fuzzy(q,labelOf(n)+' N'+(i+1)+' '+n.type);
      if(sc)items.push({group:'节点',title:'选择 '+(i+1)+' · '+labelOf(n),hint:fmtF(values[n.id+'.freq']),run:()=>selectNode(n.id,true),score:sc});
    }
  }
  if(q)items.sort((a,b)=>(b.score||0)-(a.score||0));
  return items.slice(0,60);
}
function renderCmdk(q){
  ckItems=ckCollect(q);ckSel=clamp(ckSel,0,Math.max(0,ckItems.length-1));
  const box=$('ckList');box.innerHTML='';
  if(!ckItems.length){box.innerHTML='<div class="ckempty">没有匹配项</div>';return;}
  ckItems.forEach((it,i)=>{
    const b=document.createElement('button');b.className='ckr'+(i===ckSel?' on':'');
    b.innerHTML=`<i>${it.group}</i><span></span><em>${it.hint||''}</em>`;
    b.querySelector('span').textContent=it.title;
    b.addEventListener('pointerdown',ev=>ev.preventDefault());
    b.addEventListener('click',()=>{closeCmdk();runCmdItem(it);});
    b.addEventListener('pointerenter',()=>{ckSel=i;markCk();});
    box.appendChild(b);
  });
}
function markCk(){[...$('ckList').children].forEach((b,i)=>b.classList.toggle('on',i===ckSel));const el=$('ckList').children[ckSel];if(el)el.scrollIntoView({block:'nearest'});}
function runCmdItem(it){
  if(!it)return;
  if(it.cid){CMD_RECENT.unshift(it.cid);if(CMD_RECENT.length>8)CMD_RECENT.pop();}
  try{it.run();}catch(err){toast('命令失败：'+err.message,'warn');}
}
function openCmdk(){
  closePops();$('cmdk').hidden=false;ckSel=0;
  $('ckIn').value='';renderCmdk('');setTimeout(()=>$('ckIn').focus(),20);
}
function closeCmdk(){$('cmdk').hidden=true;}
$('ckIn').addEventListener('input',e=>{ckSel=0;renderCmdk(e.target.value.trim());});
$('ckIn').addEventListener('keydown',e=>{
  e.stopPropagation();
  if(e.key==='ArrowDown'){e.preventDefault();ckSel=Math.min(ckItems.length-1,ckSel+1);markCk();}
  else if(e.key==='ArrowUp'){e.preventDefault();ckSel=Math.max(0,ckSel-1);markCk();}
  else if(e.key==='Enter'){e.preventDefault();const it=ckItems[ckSel];closeCmdk();runCmdItem(it);}
  else if(e.key==='Escape'){e.preventDefault();closeCmdk();}
});
$('cmdk').addEventListener('pointerdown',e=>{if(e.target===$('cmdk'))closeCmdk();});
$('btnCmd').addEventListener('click',openCmdk);
function gotoParam(id){
  const d=D.get(id);if(!d)return;
  if(d.node){if(sel!==d.g||activeTab!==d.g)selectNode(d.g,true);}
  else{activeTab=d.g;buildTabs();buildList();}
  setTimeout(()=>{
    const row=list.querySelector(`.row[data-id="${id}"]`);
    if(row){row.scrollIntoView({block:'center'});row.style.transition='background .25s';row.style.background='var(--redwash)';setTimeout(()=>{row.style.background='';},1100);}
  },60);
}
function registerCommands(){
  regCmd('edit.undo','撤销','编辑','⌘Z',undo);
  regCmd('edit.redo','重做','编辑','⇧⌘Z',redo);
  regCmd('edit.save','保存并重编译','编辑','⌘S',()=>$('btnSave').click());
  regCmd('edit.export','导出系数头文件','编辑','',()=>$('btnExport').click());
  regCmd('edit.random','随机化当前补丁','编辑','',()=>$('btnRand').click());
  regCmd('edit.reset','全部复位','编辑','',()=>$('btnReset').click());
  regCmd('edit.discard','放弃未编译变更','编辑','',()=>$('btnDiscard').click());
  regCmd('view.reset','复位视图','视图','F',resetView);
  regCmd('view.bypass','旁通处理链','视图','Space',()=>$('btnByp').click());
  regCmd('view.solo','独奏当前节点','视图','S',()=>setSolo(sel));
  regCmd('view.multi','切换多选模式','视图','M',()=>$('btnMulti').click());
  regCmd('view.fine','切换画布微调','视图','X',()=>$('btnFine').click());
  regCmd('view.spec','频谱显示开关','视图','',()=>setVal('t.spec',values['t.spec']?0:1));
  regCmd('view.waterfall','频谱瀑布图开关','分析','',()=>setVal('t.sg',values['t.sg']?0:1));
  regCmd('view.cursor','测量游标开关','分析','',()=>setVal('t.cursor',values['t.cursor']?0:1));
  regCmd('view.peaks','自动峰值标记','分析','',()=>setVal('t.peaks',values['t.peaks']?0:1));
  regCmd('view.phase','相位曲线开关','视图','',()=>setVal('t.phase',values['t.phase']?0:1));
  regCmd('view.side','S 通路曲线开关','视图','',()=>setVal('t.scurve',values['t.scurve']?0:1));
  regCmd('panel.project','工程 / 补丁 / 快照','面板','',()=>{closePops('projPop');renderProject();$('projPop').hidden=false;});
  regCmd('panel.presets','预设库','面板','',()=>$('btnPreset').click());
  regCmd('panel.history','编辑历史','面板','',()=>$('btnHist').click());
  regCmd('panel.diag','系统诊断','面板','',()=>{closePops('diagPop');runDiagnostics();renderDiagList();$('diagPop').hidden=false;});
  regCmd('panel.help','手势与快捷键','面板','H',()=>{$('help').hidden=false;});
  regCmd('proj.capture','捕获当前快照','工程','',captureSnapshot);
  regCmd('proj.new','新建补丁','工程','',addPatch);
  regCmd('proj.dup','复制当前补丁','工程','',dupPatch);
  regCmd('proj.export','导出工程 JSON','工程','',exportProject);
  regCmd('proj.next','切换下一个补丁','工程','',()=>{if(!project)return;const i=project.patches.findIndex(p=>p.id===activePatchId);switchPatch(project.patches[(i+1)%project.patches.length].id);});
  regCmd('diag.fix','修复全部诊断项','诊断','',fixAllDiagnostics);
  regCmd('diag.check','重新运行诊断','诊断','',()=>{diagDirty=true;runDiagnostics();renderDiagList();});
  regCmd('node.add','在选中频率添加节点','节点','',()=>addNode(clamp(Math.sqrt(values[sel+'.freq']*20000),400,16000),0));
  regCmd('node.dup','复制节点','节点','⌘D',()=>{const n=nodes.find(m=>m.id===sel);addNode(values[sel+'.freq']*1.25,values[sel+'.gain'],n);});
  regCmd('node.del','删除当前节点','节点','Del',()=>removeNode(sel));
  for(let i=0;i<nodes.length;i++){
    const n=nodes[i];
    regCmd('node.sel'+n.id,'选择节点 '+(i+1)+' · '+labelOf(n),'节点','',()=>selectNode(n.id,true));
    regCmd('node.solo'+n.id,'独奏 '+(i+1)+' · '+labelOf(n),'节点','',()=>setSolo(n.id));
    regCmd('node.pwr'+n.id,(n.enabled?'停用 ':'启用 ')+(i+1)+' · '+labelOf(n),'节点','',()=>toggleNode(n.id));
  }
}
function openProj(){closePops('projPop');renderProject();$('projPop').hidden=false;}
function openDiag(){closePops('diagPop');diagDirty=true;runDiagnostics();renderDiagList();$('diagPop').hidden=false;}
$('patchChip').addEventListener('click',openProj);
$('diagB').addEventListener('click',openDiag);
$('btnPatchNew').addEventListener('click',addPatch);
$('btnPatchDup').addEventListener('click',dupPatch);
$('btnProjExport').addEventListener('click',exportProject);
$('btnProjImport').addEventListener('click',()=>$('projFileIn').click());
$('projFileIn').addEventListener('change',e=>{
  const f=e.target.files[0];e.target.value='';if(!f)return;
  const rd=new FileReader();
  rd.onload=()=>{try{importProjectJSON(JSON.parse(rd.result));}catch(_){toast('工程 JSON 无效','warn');}};
  rd.readAsText(f);
});
$('btnSnapCap').addEventListener('click',captureSnapshot);
$('btnSnapDiff').addEventListener('click',()=>{
  const s=morphTarget();if(!s){toast('先在快照行点 M 选择目标','warn');return;}
  const d=diffSnaps(snap(),s.snap);
  toast(`与 ${s.name} 差异：${d.p} 参数 · ${d.nd} 结构 · ${d.ch?'链路变化':'链路一致'}`,'info');
});
$('btnDiagFix').addEventListener('click',fixAllDiagnostics);
$('btnDiagRefresh').addEventListener('click',()=>{diagDirty=true;runDiagnostics();renderDiagList();});
$('morphR').addEventListener('pointerdown',()=>{morphBase=snap();});
$('morphR').addEventListener('input',e=>{morphApply(+e.target.value);});
$('morphR').addEventListener('change',e=>{
  const B=morphTarget();
  if(morphBase&&anyDiff(morphBase)){pushUndo(morphBase,'Morph → '+(B?B.name:'快照')+' '+e.target.value+'%');}
  morphBase=null;e.target.value=0;$('morphV').textContent='0%';scheduleSave();renderProject();
  toast('Morph 已写入历史'+(B?' · '+B.name:''),'ok');
});

/* ---------- compile / export ---------- */
const ID_CF={b0:1,b1:0,b2:0,a1:0,a2:0};
function buildHeader(){
  const sr=values['c.sr'];let coeffs=0;const warns=[];
  const cn=id=>'MQ_'+id.replace(/\./g,'_').toUpperCase();
  let text='/* X176 patch_07 · '+new Date().toISOString()+' · sr='+sr+' os=x'+values['c.os']+' block='+values['c.block']+' */\n#ifndef X176_PATCH_07_H\n#define X176_PATCH_07_H\n\n';
  for(const[id,d]of D){
    let v=values[id];
    if(d.str)v=d.options.indexOf(v);
    text+='#define '+cn(id)+' '+v+(d.unit?'  /* '+d.unit+' · '+d.name+' */':'')+'\n';
  }
  /* v4：信号链拓扑与动态模块随工程一起落盘 */
  text+='\n/* v4 signal chain topology */\n';
  text+='#define MQ_MOD_EQ '+(chainCfg.byp.eq?0:1)+'\n#define MQ_MOD_DYN '+(chainCfg.byp.dyn?0:1)+'\n#define MQ_MOD_TONE '+(chainCfg.byp.tone?0:1)+'\n#define MQ_MOD_DRIVE '+(chainCfg.byp.drive?0:1)+'\n#define MQ_MOD_LIMIT '+(chainCfg.byp.lim?0:1)+'\n';
  text+='/* v4 dynamics runtime: stereo-linked compressor, mix='+Math.round(values['d.mix'])+'%, makeup='+fmtdB(values['d.mk'])+'dB, GR meter host-side */\n';
  text+='\ntypedef struct { float b0,b1,b2,a1,a2; } mq_biquad;\n\n';
  const emit=(nm,cf)=>{coeffs++;return'static const mq_biquad '+nm+' = { '+[cf.b0,cf.b1,cf.b2,cf.a1,cf.a2].map(x=>x.toFixed(6)+'f').join(', ')+' };\n';};
  nodes.forEach((n,i)=>{
    const f=values[n.id+'.freq'],q=values[n.id+'.q'],mode=values[n.id+'.mode'];
    const g=NOGAIN[n.type]?0:values[n.id+'.gain']*macroFor(f);
    const ord=ORDERONLY[n.type]?(values[n.id+'.order']||12):12;
    const ty=n.type==='bell'?'peak':n.type;
    const actM=n.enabled&&mode!=='s',actS=n.enabled&&mode!=='m';
    const sect=(active,gmul,path)=>{
      let s='';
      if(NOGAIN[n.type]){
        for(let k=0;k<ord/12;k++){
          const cf=active?rbj(ty,f,clamp(butterQ(ord,k)*(q/.7071),.05,20),0,sr):ID_CF;
          s+=emit(cn(n.id)+'_'+path+(ord>12?String(k+1):''),cf);
        }
      }else s+=emit(cn(n.id)+'_'+path,active?rbj(ty,f,q,g*gmul,sr):ID_CF);
      return s;
    };
    text+='/* N'+(i+1)+' '+TYPES[n.type]+(ORDERONLY[n.type]?' '+ord+'dB/oct':'')+(n.enabled?'':' [停用]')+' mode='+mode+' */\n'
      +sect(actM,values[n.id+'.mid'],'M')+sect(actS,values[n.id+'.side'],'S');
    if(f>sr*.45)warns.push('N'+(i+1)+' 接近奈奎斯特');
  });
  const ti=values['t.tilt'];
  text+='\n/* macro layer */\n'+emit('MQ_TILT_LO',rbj('ls',150,.7,-ti*3,sr))+emit('MQ_TILT_HI',rbj('hs',1500,.7,ti*3,sr))+emit('MQ_WARM',rbj('ls',180,.7,values['t.warm'],sr))+emit('MQ_AIR',rbj('hs',12000,.7,values['t.air'],sr))+emit('MQ_SIB',rbj('peak',6800,3.5,-values['t.sib'],sr))+emit('MQ_LOWCUT',rbj('hp',values['t.lowcut'],.7071,0,sr))+emit('MQ_HIGHCUT',rbj('lp',values['t.highcut'],.7071,0,sr))+emit('MQ_MONO_HP',rbj('hp',values['t.mono'],.7071,0,sr));
  text+='\n#endif\n';
  /* 余量检查改用真实曲线峰值（M/S 取最大），不再是增益粗加和 */
  const E={v:values,nodes,bypass:false};
  const pkM=magArr(chainF(E,false)).reduce((a,b)=>Math.max(a,b),0);
  const pkS=magArr(chainF(E,true)).reduce((a,b)=>Math.max(a,b),0);
  const pk=Math.max(pkM,pkS);
  const dynAdd=chainCfg.byp.dyn?0:values['d.mk'];
  if(pk+dynAdd>-values['c.head'])warns.push('曲线峰值 +'+pk.toFixed(1)+' dB'+(dynAdd?' + 补偿 '+dynAdd.toFixed(1)+' dB':'')+' 超出余量');
  return{text,coeffs,warns};
}
$('btnSave').addEventListener('click',()=>{
  if(!dirtyCount){toast('无待编译变更','info');return;}
  const h=buildHeader();
  lastCompile={time:ts(),header:h.text};
  baseline=snap();refreshRows();updateDirty();curveDirty=true;audioDirty=true;scheduleSave();
  const ap=project&&project.patches.find(p=>p.id===activePatchId);
  if(ap){ap.base=cloneSnap(baseline);ap.updated=Date.now();if(project)LS.set(PROJ_KEY,project);}
  const b=$('btnSave');b.classList.remove('flash');void b.offsetWidth;b.classList.add('flash');
  toast('编译完成 · '+D.size+' 常量 · '+h.coeffs+' 系数 · '+h.warns.length+' 警告'+(h.warns.length?'：'+h.warns[0]:''),h.warns.length?'warn':'ok');
});
$('btnExport').addEventListener('click',()=>{
  const h=buildHeader();
  if(hostSave('x176_patch_07.h',h.text)){toast('已保存到 下载/x176_patch_07.h · '+h.coeffs+' 系数','ok');return;}
  const blob=new Blob([h.text],{type:'text/plain;charset=utf-8'}),a=document.createElement('a');
  a.href=URL.createObjectURL(blob);a.download='x176_patch_07.h';document.body.appendChild(a);a.click();a.remove();
  setTimeout(()=>URL.revokeObjectURL(a.href),2000);
  toast('已导出 x176_patch_07.h · '+h.coeffs+' 系数','ok');
});
function toast(msg,type='ok',action=null){
  const box=$('toasts');while(box.children.length>=3)box.removeChild(box.firstChild);
  const el=document.createElement('div');el.className='toast '+type;
  const sp=document.createElement('span');sp.textContent=msg;el.appendChild(sp);
  if(action){const b=document.createElement('button');b.textContent='撤销';b.addEventListener('click',()=>{action();dis();});el.appendChild(b);}
  box.appendChild(el);requestAnimationFrame(()=>el.classList.add('in'));
  const tm=setTimeout(dis,3800);
  function dis(){clearTimeout(tm);el.classList.remove('in');setTimeout(()=>el.remove(),240);}
}
/* ---------- keyboard ---------- */
document.addEventListener('keydown',e=>{
  ensureAudio();
  const mod=e.metaKey||e.ctrlKey;
  if(mod&&e.key.toLowerCase()==='k'){e.preventDefault();openCmdk();return;}
  if(e.key==='Escape'){
    if(!$('cmdk').hidden){closeCmdk();return;}
    if(!$('projPop').hidden||!$('diagPop').hidden||!$('srcPop').hidden||!$('presetPop').hidden||!$('hist').hidden){closePops();return;}
  }
  if(e.target.matches('input,select'))return;
  if(mod&&e.key.toLowerCase()==='z'){e.preventDefault();e.shiftKey?redo():undo();return;}
  if(mod&&e.key.toLowerCase()==='y'){e.preventDefault();redo();return;}
  if(mod&&e.key.toLowerCase()==='s'){e.preventDefault();$('btnSave').click();return;}
  if(mod&&e.key.toLowerCase()==='c'){e.preventDefault();copyParams(sel);return;}
  if(mod&&e.key.toLowerCase()==='v'){e.preventDefault();pasteParams(sel);return;}
  if(mod&&e.key.toLowerCase()==='d'){e.preventDefault();const n=nodes.find(m=>m.id===sel);addNode(values[sel+'.freq']*1.25,values[sel+'.gain'],n);return;}
  if(mod)return;
  switch(e.key){
    case' ':e.preventDefault();$('btnByp').click();break;
    case's':case'S':setSolo(sel);break;
    case'm':case'M':$('btnMulti').click();break;
    case'x':case'X':$('btnFine').click();break;
    case'f':case'F':resetView();break;
    case'h':case'H':case'?':$('help').hidden=!$('help').hidden;break;
    case'Delete':case'Backspace':e.preventDefault();removeNode(sel);break;
    case'ArrowLeft':case'ArrowRight':{e.preventDefault();const dir=e.key==='ArrowRight'?1:-1;
      if(e.altKey)setVal(sel+'.q',values[sel+'.q']*Math.pow(1.02,dir),'none');
      else setVal(sel+'.freq',values[sel+'.freq']*Math.pow(e.shiftKey?1.002:1.02,dir),'none');
      coal('键盘微调');break;}
    case'ArrowUp':case'ArrowDown':{e.preventDefault();const dir=e.key==='ArrowUp'?1:-1;
      setVal(sel+'.gain',values[sel+'.gain']+dir*(e.shiftKey?.01:.1),'none');coal('键盘微调');break;}
    default:if(/^[0-9]$/.test(e.key)){const i=e.key==='0'?9:+e.key-1;if(nodes[i])selectNode(nodes[i].id,true);}
  }
});
document.addEventListener('pointerdown',ensureAudio,{capture:true});

/* ---------- native host bridge ---------- */
try{
  if(window.X176Host&&X176Host.scriptInfo){
    const info=JSON.parse(X176Host.scriptInfo()||'{}');
    window.__X176_SCRIPT__=info;
    const brand=document.querySelector('.brand b');
    if(brand&&info.name)brand.title='引擎脚本：'+info.name+' · '+(info.params?info.params.length:0)+' 参数';
    const ht=document.getElementById('hostTag');
    if(ht&&info.name){ht.textContent=info.name+' · '+(info.params?info.params.length:0)+' 引擎参数';ht.hidden=false;}
    if(info.name)document.title='深度调参台 · '+info.name;
  }
}catch(_){}
/* ---------- init ---------- */
staticDefs();
nodes=[
  {id:'n1',enabled:true,type:'bell',name:'',d:{freq:75,gain:1.8,q:1.1,mid:1,side:0,mode:'st',order:12}},
  {id:'n2',enabled:true,type:'ls',name:'',d:{freq:250,gain:-.2,q:.7,mid:1,side:1,mode:'st',order:12}},
  {id:'n3',enabled:true,type:'bell',name:'',d:{freq:3400,gain:-4.2,q:1.4,mid:1,side:1,mode:'st',order:12}},
  {id:'n4',enabled:true,type:'bell',name:'',d:{freq:5600,gain:-3.6,q:1.6,mid:1,side:1,mode:'st',order:12}},
];
rebuildDefs();
for(const[id,d]of D)values[id]=d.def;
DEF_SNAP=snap();
baseline={v:{...DEF_SNAP.v},nodes:cloneN(DEF_SNAP.nodes),sel:DEF_SNAP.sel,tab:DEF_SNAP.tab,chain:cloneChain(DEF_SNAP.chain)};
values['n4.freq']=6300;values['n4.gain']=-4.1;
activeTab='n1';sel='n1';selSet=new Set(['n1']);
buildTabs();buildList();updateCounts();updateDirty();updateFoot();syncLegend();syncUR();renderHist();
fit();
const sess=sanitizePatch(LS.get('x176.session'));
if(sess){
  restore(sess);
  toast('已恢复上次会话','info',()=>{restore(DEF_SNAP);LS.set('x176.session',null);});
}else{
  setTimeout(()=>toast('双指捏合缩放 · 长按节点开菜单 · ? 查看手势','info'),900);
  if(window.innerHeight>window.innerWidth)setTimeout(()=>toast('竖屏已适配：上图下表，横屏曲线区更大','info'),2200);
}
initProject();
registerCommands();
runDiagnostics();
introStart=performance.now();
requestAnimationFrame(loop);
/* ============================================================
   Engine Sheet：宿主 Schema 驱动的节点 / 模块 / 总线编辑
   ============================================================ */
(function(){
  const $=id=>document.getElementById(id);
  const ESIG={
    set_p_eq:['type','f','g','q'],set_p_ms:['m_w','s_w'],
    set_p_comb:['base','dry','wet','mix'],set_p_even:['base','dry','wet','mix'],
    set_p_apf:['mix','freq','order','q','stages','fb_ff','polarity'],
    set_p_odd:['base','dry','wet','mix'],set_p_sharp:['base','dry','wet','mix'],
    set_p_hue:['base','dry','wet','mix'],set_p_sq:['base','dry','wet','mix'],
    set_p_tri:['base','dry','wet','mix'],set_p_saw:['base','dry','wet','mix'],
    set_p_fold:['base','dry','wet','mix'],set_p_tone:['base','dry','wet','mix','freq'],
    set_p_dyn:['base','speed','wet','mix'],set_p_spread:['amt','color'],
    set_p_warp:['stretch','wrap','flip','saw'],set_p_filter_mix:['mix','freq','res'],
    set_p_filter_lp:['freq','slope','res'],set_p_flex_index:['denom','level_scale','ax_coef'],
    set_p_flex:['base','dry','wet','mix'],set_p_send:['bus','m_amt','s_amt'],
    s_bus:['in_gain','ret_m','ret_s'],s_bus_src:['src','replace'],s_stage:[],
    s_add_tap:['n','gs','wet','dry','interp','mod_id','mod_dep'],
    s_add_diff:['density','len_ms','seed','front','back','deco','gs','wet','dry','interp','mod_id','mod_dep'],
    s_add_loop:['d_ms','fb','damp_hz','filt','out_tap','wet','dry','mod_id','mod_dep','detune','xfb','sft'],
    s_add_apd:['d_ms','g','ns','wet','dry','mod_id','mod_dep','detune'],
    s_add_mod:['id','wave','rate_hz','depth','phase','spread','env_amt'],
    s_add_fdn:['n','t60','damp_hz','matrix','mat_arg','wet','dry','mod_id','mod_dep'],
    s_add_msx:['rot','gm','gs','cms','csm','wet','dry'],
    s_add_band:['n','ord','out_sel','wet','dry'],
    s_add_deco:['n','base_ms','seed','amount','low_hz','wet','dry'],
    s_add_itd:['dly_l','dly_r','gain_l','gain_r','wet','dry'],
    s_add_reso:['n','wet','dry'],
    s_add_air:['dist_m','cutoff_hz','stages','gain','wet','dry'],
    s_add_dop:['base_ms','range_ms','rate_hz','wave','fb','wet','dry','spread'],
    s_add_table:['n','drive','mode','wet','dry','gain','dc_hz'],
    s_add_mul:['bias','mod_id','mod_amt','env_id','env_amt','smooth_ms','clamp','wet','dry'],
    s_add_env:['id','mode','atk_ms','rel_ms','rms_ms','gain','invert','clamp'],
    s_add_dom:['mode'],s_add_noise:['type','level','brown_hz','wet','dry'],
    s_add_bq:['type','freq','Q','gain_db','wet','dry'],
    s_add_userbq:['b0','b1','b2','a1','a2','wet','dry','stabilize'],
    s_add_xover:['n','order','out_sel','wet','dry'],
    s_add_dyn:['thresh','ratio','knee','atk_ms','rel_ms','rms_ms','makeup','gr_id','g_max','wet','dry'],
    s_add_trans:['fast_ms','slow_ms','atk_amt','sus_gain','pos_only','nd_max','wet','dry'],
    s_add_hrtf:['az','el','dist','mix','dry'],
    s_add_mbcomp:['split1','split2','thr','ratio','knee','atk_ms','rel_ms','makeup','mix'],
    s_add_dyn_sc:['sc_bus','thresh','ratio','knee','atk_ms','rel_ms','makeup','mix'],
    s_add_modroute:['src','dst_kind','dst','depth','smooth_ms'],
    s_add_loud:['target','window_ms','max_gain','mix']
  };
  const EN={set_p_eq:'EQ',set_p_ms:'M/S 权重',set_p_comb:'梳状',set_p_even:'偶次谐波',
    set_p_odd:'奇次谐波',set_p_apf:'全通',set_p_sharp:'锐化',set_p_hue:'染色',
    set_p_sq:'方波',set_p_tri:'三角',set_p_saw:'锯齿',set_p_fold:'折叠',
    set_p_tone:'音色',set_p_dyn:'动态',set_p_spread:'扩展',set_p_warp:'扭曲',
    set_p_filter_mix:'滤波混合',set_p_filter_lp:'低通',set_p_flex:'柔性',
    set_p_flex_index:'柔性索引',set_p_send:'总线发送',
    s_bus:'总线',s_bus_src:'输入源',s_stage:'级联',
    s_add_tap:'抽头',s_add_diff:'扩散',s_add_loop:'反馈环',s_add_apd:'全通延迟',
    s_add_mod:'LFO',s_add_fdn:'FDN 混响',s_add_msx:'M/S 旋转',s_add_band:'多段',
    s_add_deco:'去相关',s_add_itd:'双耳时差',s_add_reso:'共振器',s_add_air:'空气吸收',
    s_add_dop:'多普勒',s_add_table:'波表',s_add_mul:'调制乘法',s_add_env:'包络',
    s_add_dom:'声像',s_add_noise:'噪声',s_add_bq:'biquad',s_add_userbq:'自定义 biquad',
    s_add_xover:'分频',s_add_dyn:'压缩器',s_add_trans:'瞬态',
    s_add_hrtf:'HRTF',s_add_mbcomp:'多段压缩',s_add_dyn_sc:'侧链压缩',
    s_add_modroute:'调制路由',s_add_loud:'响度匹配'};
  const NODE_FNS=Object.keys(ESIG).filter(k=>k.indexOf('set_p_')===0);
  const BUS_FNS=Object.keys(ESIG).filter(k=>k.indexOf('s_')===0);

  let ENG=null, poll=null;

  function numOr(a,d){ return a&&typeof a.v==='number'?a.v:d; }
  function esc(s){ return String(s==null?'':s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
  function fmt(v){ v=Number(v); if(!isFinite(v))v=0; return (Math.abs(v-Math.round(v))<1e-9)?v.toFixed(1):String(Math.round(v*10000)/10000); }

  function buildModel(sc){
    const nm=new Map(), bm=new Map();
    (sc.calls||[]).forEach(c=>{
      if(c.owner==='node'&&c.id>0){
        let n=nm.get(c.id); if(!n){n={id:c.id,mid:1,side:0,calls:[]};nm.set(c.id,n);}
        if(c.fn==='node_begin'){ n.mid=numOr(c.args[1],1); n.side=numOr(c.args[2],0); }
        else if(c.fn!=='node_end'){ n.calls.push({fn:c.fn,args:(c.args||[]).slice(1).map(a=>a.expr)}); }
      }else if(c.owner==='bus'&&c.id>=0){
        let b=bm.get(c.id); if(!b){b={id:c.id,calls:[]};bm.set(c.id,b);}
        b.calls.push({fn:c.fn,args:(c.args||[]).slice(1).map(a=>a.expr)});
      }
    });
    return {nodes:[...nm.values()].sort((a,b)=>a.id-b.id),buses:[...bm.values()].sort((a,b)=>a.id-b.id)};
  }

  function load(){
    const h=window.X176Host;
    if(!h||!h.schema){ msg('宿主未连接'); return; }
    let sc={};
    try{ sc=JSON.parse(h.schema()||'{}'); }catch(e){ msg('schema 解析失败'); return; }
    if(sc.error){ msg(sc.error); }
    ENG={sc:sc,model:buildModel(sc),assigns:(sc.assigns||[]).map(a=>Object.assign({},a))};
    render();
  }

  function head(txt,extra){
    const d=document.createElement('div'); d.className='eng-sec';
    const h=document.createElement('h5');
    h.innerHTML='<span>'+esc(txt)+'</span><span class="grow"></span>'+(extra||'');
    d.appendChild(h); return d;
  }

  function render(){
    const body=$('engBody'); if(!body||!ENG) return;
    body.innerHTML='';
    const sc=ENG.sc;

    // 全局参数
    if(ENG.assigns.length){
      const sec=head('全局参数 · '+ENG.assigns.length);
      ENG.assigns.forEach((a,i)=>{
        const r=document.createElement('div'); r.className='eng-row';
        r.innerHTML='<span title="'+esc(a.comment||'')+'">'+esc(a.name)+'</span>';
        const inp=document.createElement('input'); inp.type='text';
        inp.value=a.expr!=null?a.expr:String(a.v!=null?a.v:a.value);
        inp.dataset.i=i;
        inp.oninput=()=>{ const v=parseFloat(inp.value); if(!isNaN(v)) a.edit=v; };
        r.appendChild(inp);
        if(a.unit){ const u=document.createElement('i'); u.textContent=a.unit; r.appendChild(u); }
        sec.appendChild(r);
      });
      body.appendChild(sec);
    }

    // 节点
    const nsec=head('节点 · '+ENG.model.nodes.length+' / 10','<button id="engAddNode">+ 节点</button>');
    ENG.model.nodes.forEach((n,ni)=>{
      const box=document.createElement('div'); box.className='eng-node';
      box.innerHTML='<div class="eng-nh"><b>N'+n.id+'</b>'+
        '<label>MID <input data-k="mid" value="'+esc(n.mid)+'"></label>'+
        '<label>SIDE <input data-k="side" value="'+esc(n.side)+'"></label>'+
        '<button class="del">删除</button></div>';
      box.querySelector('[data-k=mid]').oninput=e=>{ n.mid=e.target.value; };
      box.querySelector('[data-k=side]').oninput=e=>{ n.side=e.target.value; };
      box.querySelector('.del').onclick=()=>{ ENG.model.nodes.splice(ni,1); render(); };
      n.calls.forEach((c,ci)=>{
        const m=document.createElement('div'); m.className='eng-mod';
        m.innerHTML='<span class="mn">'+esc(EN[c.fn]||c.fn)+'</span>';
        c.args.forEach((v,ai)=>{
          const inp=document.createElement('input'); inp.type='text'; inp.value=v;
          inp.title=(ESIG[c.fn]||[])[ai]||('a'+ai);
          inp.oninput=()=>{ c.args[ai]=inp.value; };
          m.appendChild(inp);
        });
        const del=document.createElement('button'); del.textContent='×';
        del.onclick=()=>{ n.calls.splice(ci,1); render(); };
        m.appendChild(del);
        box.appendChild(m);
      });
      const add=document.createElement('div'); add.className='eng-add';
      const sel=document.createElement('select');
      NODE_FNS.forEach(fn=>{ const o=document.createElement('option'); o.value=fn; o.textContent=EN[fn]||fn; sel.appendChild(o); });
      const btn=document.createElement('button'); btn.textContent='添加模块';
      btn.onclick=()=>{ n.calls.push({fn:sel.value,args:(ESIG[sel.value]||[]).map(k=>defArg(sel.value,k))}); render(); };
      add.appendChild(sel); add.appendChild(btn); box.appendChild(add);
      nsec.appendChild(box);
    });
    body.appendChild(nsec);

    // 总线
    const bsec=head('空间总线 · '+ENG.model.buses.length+' / 4','<button id="engAddBus">+ 总线</button>');
    ENG.model.buses.forEach((b,bi)=>{
      const box=document.createElement('div'); box.className='eng-node';
      box.innerHTML='<div class="eng-nh"><b>B'+b.id+'</b><span style="font:9px var(--mono);color:var(--ink2)">按顺序串联</span><button class="del">删除</button></div>';
      box.querySelector('.del').onclick=()=>{ ENG.model.buses.splice(bi,1); render(); };
      b.calls.forEach((c,ci)=>{
        const m=document.createElement('div'); m.className='eng-mod';
        m.innerHTML='<span class="mn">'+esc(EN[c.fn]||c.fn)+'</span>';
        c.args.forEach((v,ai)=>{
          const inp=document.createElement('input'); inp.type='text'; inp.value=v;
          inp.title=(ESIG[c.fn]||[])[ai]||('a'+ai);
          inp.oninput=()=>{ c.args[ai]=inp.value; };
          m.appendChild(inp);
        });
        const del=document.createElement('button'); del.textContent='×';
        del.onclick=()=>{ b.calls.splice(ci,1); render(); };
        m.appendChild(del);
        box.appendChild(m);
      });
      const add=document.createElement('div'); add.className='eng-add';
      const sel=document.createElement('select');
      BUS_FNS.forEach(fn=>{ const o=document.createElement('option'); o.value=fn; o.textContent=EN[fn]||fn; sel.appendChild(o); });
      const btn=document.createElement('button'); btn.textContent='添加模块';
      btn.onclick=()=>{ b.calls.push({fn:sel.value,args:(ESIG[sel.value]||[]).map(k=>defArg(sel.value,k))}); render(); };
      add.appendChild(sel); add.appendChild(btn); box.appendChild(add);
      bsec.appendChild(box);
    });
    body.appendChild(bsec);

    // 统计
    const st=$('engStat');
    if(st) st.textContent=(sc.name||'—')+' · N'+(sc.nodes?sc.nodes.length:0)+' B'+(sc.buses?sc.buses.length:0)+' ∈'+(sc.stats?sc.stats.editable:0);
    const an=$('engAddNode'); if(an) an.onclick=()=>{
      let id=1; while(id<=10&&ENG.model.nodes.some(n=>n.id===id)) id++;
      if(id>10){ msg('节点已满 10'); return; }
      ENG.model.nodes.push({id:id,mid:1,side:0,calls:[{fn:'set_p_eq',args:['TYPE_PEAK_SVF','1000','0','0.707']}]});
      ENG.model.nodes.sort((a,b)=>a.id-b.id); render();
    };
    const ab=$('engAddBus'); if(ab) ab.onclick=()=>{
      let id=0; while(id<4&&ENG.model.buses.some(b=>b.id===id)) id++;
      if(id>=4){ msg('总线已满 4'); return; }
      ENG.model.buses.push({id:id,calls:[{fn:'s_bus',args:['1.0','1.0','1.0']}]});
      ENG.model.buses.sort((a,b)=>a.id-b.id); render();
    };
  }

  function defArg(fn,n){
    if(fn==='set_p_eq'&&n==='type') return 'TYPE_PEAK_SVF';
    if(n==='type'||n==='mode'||n==='wave'||n==='matrix'||n==='out_sel'||n==='interp'||n==='filt'||n==='out_tap') return '0';
    if(n==='mix'||n==='wet'||n==='dry'||n==='m_w'||n==='s_w'||n==='gm'||n==='gs') return '1.0';
    return '0';
  }

  function collect(){
    const model={nodes:[],buses:[]};
    ENG.model.nodes.forEach(n=>{
      model.nodes.push({id:n.id,mid:Number(n.mid)||0,side:Number(n.side)||0,
        calls:n.calls.map(c=>({fn:c.fn,args:c.args.map(s=>String(s==null?'':s).trim()||'0')}))});
    });
    ENG.model.buses.forEach(b=>{
      model.buses.push({id:b.id,calls:b.calls.map(c=>({fn:c.fn,args:c.args.map(s=>String(s==null?'':s).trim()||'0')}))});
    });
    const values=[];
    ENG.assigns.forEach(a=>{
      if(a.edit==null) return;
      if(Math.abs(a.edit-(a.v!=null?a.v:a.value))<1e-9) return;
      values.push({line:a.line,start:a.start,end:a.end,v:a.edit});
    });
    return {mode:'config',model:model,values:values};
  }

  function save(){
    if(!ENG){ msg('尚未加载'); return; }
    const h=window.X176Host;
    if(!h||!h.applyEdits){ msg('宿主不支持写回'); return; }
    let r={};
    try{ r=JSON.parse(h.applyEdits(JSON.stringify(collect()))||'{}'); }catch(e){}
    msg(r.message||'已提交');
    startPoll();
    if(typeof toast==='function') toast('已提交写回 · 正在重编译','ok');
  }

  function startPoll(){
    if(poll) clearInterval(poll);
    let n=0;
    poll=setInterval(()=>{
      const h=window.X176Host;
      if(!h||!h.commitState){ clearInterval(poll); poll=null; return; }
      let st={};
      try{ st=JSON.parse(h.commitState()||'{}'); }catch(e){}
      msg((st.busy?'⏳ ':'')+(st.message||''));
      if(!st.busy){
        clearInterval(poll); poll=null;
        if(st.ok) load();
      }
      if(++n>200){ clearInterval(poll); poll=null; }
    },400);
  }

  function exportEel(){
    if(!ENG) return;
    const p=collect(); let out='// X176 V4 engine config · '+(ENG.sc.name||'')+'\n';
    p.model.nodes.forEach(n=>{
      out+='node_begin('+n.id+', '+fmt(n.mid)+', '+fmt(n.side)+');\n';
      n.calls.forEach(c=>{ out+=c.fn+'('+n.id+(c.args.length?', '+c.args.join(', '):'')+');\n'; });
      out+='node_end('+n.id+');\n';
    });
    p.model.buses.forEach(b=>{
      b.calls.forEach(c=>{ out+=c.fn+'('+b.id+(c.args.length?', '+c.args.join(', '):'')+');\n'; });
    });
    const h=window.X176Host;
    if(h&&h.saveJson){ h.saveJson('x176_engine.eel.txt',out); msg('已导出 x176_engine.eel.txt'); }
    else msg('宿主不可用');
  }

  function msg(s){ const el=$('engMsg'); if(el) el.textContent=s||''; }

  // ---- DOM ----
  const shell=document.createElement('div');
  shell.id='engSheet'; shell.hidden=true;
  shell.innerHTML=
    '<div class="eng-hd"><b>引擎</b><span class="sub" id="engStat">—</span><button id="engClose" title="关闭">×</button></div>'+
    '<div class="eng-tools">'+
      '<button class="pri" id="engSave">保存并重编译</button>'+
      '<button id="engExport">导出 EEL</button>'+
      '<button id="engReload">刷新</button>'+
      '<span class="msg" id="engMsg"></span>'+
    '</div>'+
    '<div class="eng-body" id="engBody"></div>';
  document.body.appendChild(shell);
  $('engClose').onclick=()=>{ shell.hidden=true; };
  $('engSave').onclick=save;
  $('engExport').onclick=exportEel;
  $('engReload').onclick=load;
  const open=()=>{ shell.hidden=false; load(); };
  window.__openEngine=open;
  const bf=$('btnFull');
  if(bf) bf.onclick=()=>{ try{ window.X176Host&&X176Host.toggleFullscreen&&X176Host.toggleFullscreen(); }catch(_){ } };
  const be=$('btnEngine');
  if(be) be.onclick=open;
  const be2=$('btnEngine2');
  if(be2) be2.onclick=open;
  // 参数区标题也可打开（顶栏被系统通知遮挡时的备用入口）
  const rh=document.querySelector('#rhead b');
  if(rh){ rh.style.cursor='pointer'; rh.title='点按打开引擎结构'; rh.onclick=open; }
  setTimeout(function(){
    try{ console.log('X176 engine ready=' + (typeof window.__openEngine)); }catch(_){}
    if(window.X176Host&&X176Host.schema){ try{ load(); }catch(e){ console.log('X176 schema fail '+e); } }
  },300);
})();
