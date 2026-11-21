package com.tjz.padguard.remote

/**
 * 青芽守护（SproutGuard）局域网 / Tailscale 远程控制台（单文件 iPhone 风格 PWA 网页）：
 * - 纯 JS 实现 SHA-256 / HMAC-SHA256 / SHA-256-CTR 端到端加密，无需 HTTPS 证书警告，http:// 内网直开
 * - URL 锚点 #k=<lanSecret> 自动填入配对密钥（锚点永不通过 HTTP 请求发送到网络）
 */
object LanRemoteWebHtml {

    fun renderHtml(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="apple-mobile-web-app-capable" content="yes">
<title>青芽守护 · 远程控制台</title>
<style>
:root{--bg:#F2F2F7;--card:#FFFFFF;--ink:#1C1C1E;--sub:#6E6E73;--blue:#007AFF;--green:#34C759;--orange:#FF9500;--red:#FF3B30;--line:#E5E5EA}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;background:var(--bg);color:var(--ink);font-family:-apple-system,BlinkMacSystemFont,"SF Pro Text","PingFang SC",sans-serif;padding:16px 16px 40px}
.wrap{max-width:520px;margin:0 auto}
.top{display:flex;align-items:center;justify-content:space-between;margin-bottom:14px}
.title{font-size:24px;font-weight:700;letter-spacing:-.02em}
.sub{font-size:12.5px;color:var(--sub);margin-top:2px}
.card{background:var(--card);border-radius:18px;padding:16px;margin-bottom:12px}
.sec{font-size:12.5px;font-weight:600;color:var(--sub);margin:14px 6px 6px}
.btn{border:none;border-radius:12px;padding:11px 14px;font-size:14px;font-weight:600;cursor:pointer;width:100%}
.btn-primary{background:var(--blue);color:#fff}
.btn-soft{background:#E5F1FF;color:var(--blue)}
.btn-gray{background:#EFEFF4;color:var(--ink)}
.btn-red{background:#FDECEB;color:var(--red)}
.row{display:flex;align-items:center;justify-content:space-between;gap:10px}
.grid3{display:grid;grid-template-columns:1fr 1fr 1fr;text-align:center;gap:6px}
.kpi-l{font-size:11.5px;color:var(--sub)}
.kpi-v{font-size:17px;font-weight:700;margin-top:4px}
input,select{width:100%;padding:12px 14px;border:1px solid var(--line);border-radius:12px;font-size:15px;background:#FAFAFC;outline:none;margin-bottom:10px}
.pill{display:inline-block;padding:4px 10px;border-radius:999px;font-size:11.5px;font-weight:600}
.app-row{display:flex;align-items:center;justify-content:space-between;padding:12px 0;border-top:1px solid var(--line);gap:8px}
.app-row:first-child{border-top:none;padding-top:2px}
.app-name{font-size:14.5px;font-weight:600}
.app-meta{font-size:12px;color:var(--sub);margin-top:2px}
.mini-btn{border:none;border-radius:999px;padding:6px 11px;font-size:12px;font-weight:600;cursor:pointer;background:#E5F1FF;color:var(--blue);white-space:nowrap}
.toast{position:fixed;bottom:24px;left:50%;transform:translateX(-50%);background:rgba(28,28,30,.92);color:#fff;padding:10px 18px;border-radius:999px;font-size:13px;display:none;z-index:99}
.hide{display:none}
.chk{display:flex;align-items:center;gap:8px;font-size:13px;color:var(--ink);margin:6px 0 12px}
.chk input{width:auto;margin:0}
</style>
</head>
<body>
<div class="wrap">
  <div class="top">
    <div>
      <div class="title">青芽守护 · 远程控制</div>
      <div class="sub" id="devSub">应用层端到端加密连接（零明文传输）</div>
    </div>
    <div class="row" style="gap:6px">
      <a class="mini-btn hide" id="btnOnlineSwitch" style="text-decoration:none;background:#E8F8ED;color:var(--green)" target="_blank">公网版</a>
      <button class="mini-btn hide" id="btnRefresh" onclick="refreshStatus()">刷新</button>
    </div>
  </div>

  <div id="loginBox" class="card">
    <div style="font-size:16px;font-weight:700;margin-bottom:4px">家长安全验证</div>
    <div class="sub" style="margin-bottom:14px">密码仅在本地计算挑战签名，绝不通过局域网明文传输</div>
    <input id="inSecret" placeholder="访问密钥（扫码/链接自动填入）" autocomplete="off">
    <input id="inPin" type="password" inputmode="numeric" placeholder="输入家长管理密码（PIN）">
    <button class="btn btn-primary" onclick="doLogin()">加密连接设备</button>
    <div id="loginErr" style="color:var(--red);font-size:12.5px;margin-top:8px"></div>
  </div>

  <div id="dashBox" class="hide">
    <div class="card grid3">
      <div><div class="kpi-l">今日使用</div><div class="kpi-v" id="kUsage" style="color:var(--blue)">-</div></div>
      <div><div class="kpi-l">启动 · 拦截</div><div class="kpi-v" id="kCount">-</div></div>
      <div><div class="kpi-l">守护等级</div><div class="kpi-v" id="kTier">-</div></div>
    </div>

    <div class="sec">快捷远程控制</div>
    <div class="card">
      <div class="row" style="margin-bottom:10px">
        <span class="sub">当前情景：<b id="curScenario" style="color:var(--ink)">-</b></span>
        <span class="pill" id="curModePill" style="background:#E8F8ED;color:var(--green)">-</span>
      </div>
      <div class="row" style="margin-bottom:10px">
        <select id="selScenario" style="margin:0;flex:1"></select>
        <button class="btn btn-soft" style="width:auto;white-space:nowrap" onclick="switchScenario()">切换情景</button>
      </div>
      <div class="row" style="margin-bottom:10px">
        <button class="btn btn-primary" id="btnFreeze" onclick="toggleFreeze()" style="background:#1C1C1E">一键整机停用锁（含学习全锁）</button>
      </div>
      <div class="row" style="margin-bottom:10px">
        <button class="btn btn-primary" id="btnHomework" onclick="toggleHomework()" style="background:var(--green)">一键写作业模式（仅留学习）</button>
      </div>
      <div class="row">
        <button class="btn btn-primary" onclick="rpc({action:'lock_now'})">立即锁回桌面</button>
        <button class="btn btn-gray" onclick="rpc({action:'set_guard_mode',mode:'TEMP_DESKTOP_UNLOCKED'})">临时解锁一次</button>
      </div>
      <div id="focusRow" class="hide" style="margin-top:10px">
        <button class="btn btn-red" id="btnClearFocus" onclick="rpc({action:'clear_single_focus'})">结束单应用专注</button>
      </div>
    </div>

    <div class="sec">已开放应用 · 远程临时加时</div>
    <div class="card">
      <label class="chk"><input type="checkbox" id="chkExcludeShared" checked> 远程加时不计入分类/共享总时长池</label>
      <div id="appList"></div>
    </div>

    <div class="sec">同 Wi-Fi 自动发现的其他青芽设备</div>
    <div class="card" id="peerList" style="font-size:13px;color:var(--sub)">正在发现局域网设备...</div>

    <div class="sec">今日最近审计日志</div>
    <div class="card" id="logList" style="font-size:12.5px;line-height:1.65;color:var(--sub)"></div>
  </div>
</div>
<div class="toast" id="toast"></div>

<script>
// 纯 JS SHA-256 / HMAC-SHA256 / SHA-256-CTR（无需 HTTPS WebCrypto）
const SHA256=(()=>{const K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
function rotr(x,n){return(x>>>n)|(x<<(32-n))}
function digest(bytes){const l=bytes.length,bl=l*8,pl=((l+9+63)&~63),b=new Uint8Array(pl);b.set(bytes);b[l]=0x80;const dv=new DataView(b.buffer);dv.setUint32(pl-8,Math.floor(bl/4294967296),false);dv.setUint32(pl-4,bl>>>0,false);let h0=0x6a09e667,h1=0xbb67ae85,h2=0x3c6ef372,h3=0xa54ff53a,h4=0x510e527f,h5=0x9b05688c,h6=0x1f83d9ab,h7=0x5be0cd19;const w=new Uint32Array(64);for(let i=0;i<pl;i+=64){for(let j=0;j<16;j++)w[j]=dv.getUint32(i+j*4,false);for(let j=16;j<64;j++){const s0=rotr(w[j-15],7)^rotr(w[j-15],18)^(w[j-15]>>>3);const s1=rotr(w[j-2],17)^rotr(w[j-2],19)^(w[j-2]>>>10);w[j]=(w[j-16]+s0+w[j-7]+s1)>>>0}let a=h0,bb=h1,c=h2,d=h3,e=h4,f=h5,g=h6,h=h7;for(let j=0;j<64;j++){const S1=rotr(e,6)^rotr(e,11)^rotr(e,25),ch=(e&f)^((~e)&g),t1=(h+S1+ch+K[j]+w[j])>>>0,S0=rotr(a,2)^rotr(a,13)^rotr(a,22),maj=(a&bb)^(a&c)^(bb&c),t2=(S0+maj)>>>0;h=g;g=f;f=e;e=(d+t1)>>>0;d=c;c=bb;bb=a;a=(t1+t2)>>>0}h0=(h0+a)>>>0;h1=(h1+bb)>>>0;h2=(h2+c)>>>0;h3=(h3+d)>>>0;h4=(h4+e)>>>0;h5=(h5+f)>>>0;h6=(h6+g)>>>0;h7=(h7+h)>>>0}const out=new Uint8Array(32),ov=new DataView(out.buffer);[h0,h1,h2,h3,h4,h5,h6,h7].forEach((v,idx)=>ov.setUint32(idx*4,v,false));return out}
return{digest}})();
const enc=new TextEncoder(),dec=new TextDecoder();
const toHex=b=>Array.from(b,x=>x.toString(16).padStart(2,'0')).join('');
const fromHex=h=>{const a=new Uint8Array(h.length/2);for(let i=0;i<a.length;i++)a[i]=parseInt(h.substr(i*2,2),16);return a};
function concatU8(...arrs){let n=0;arrs.forEach(a=>n+=a.length);const r=new Uint8Array(n);let o=0;arrs.forEach(a=>{r.set(a,o);o+=a.length});return r}
function hmacBytes(keyBytes,msgStr){const k=keyBytes.length>64?SHA256.digest(keyBytes):keyBytes;const ipad=new Uint8Array(64),opad=new Uint8Array(64);for(let i=0;i<64;i++){const kb=i<k.length?k[i]:0;ipad[i]=kb^0x36;opad[i]=kb^0x5c}return SHA256.digest(concatU8(opad,SHA256.digest(concatU8(ipad,enc.encode(msgStr)))))}
function xorStream(keyBytes,ivHex,data){const out=new Uint8Array(data.length),ivB=enc.encode(ivHex);let off=0,ctr=0;while(off<data.length){const blk=SHA256.digest(concatU8(keyBytes,ivB,enc.encode(':'+ctr)));const take=Math.min(blk.length,data.length-off);for(let i=0;i<take;i++)out[off+i]=data[off+i]^blk[i];off+=take;ctr++}return out}
function randHex(n){const a=new Uint8Array(n);for(let i=0;i<n;i++)a[i]=Math.floor(Math.random()*256);return toHex(a)}
function encryptEnv(keyBytes,obj,seq){const iv=randHex(12),ct=toHex(xorStream(keyBytes,iv,enc.encode(JSON.stringify(obj)))),mac=toHex(hmacBytes(keyBytes,iv+':'+seq+':'+ct));return{iv,seq,ct,mac}}
function decryptEnv(keyBytes,env){const exp=toHex(hmacBytes(keyBytes,env.iv+':'+env.seq+':'+env.ct));if(exp!==env.mac)throw new Error('密文校验失败');return JSON.parse(dec.decode(xorStream(keyBytes,env.iv,fromHex(env.ct))))}

let sessionId='',sessionKey=null,seqNo=1,homeworkOn=false,deviceFrozen=false;
function showToast(m){const t=document.getElementById('toast');t.textContent=m;t.style.display='block';setTimeout(()=>t.style.display='none',2200)}
(()=>{const m=location.hash.match(/k=([A-Za-z0-9]+)/);if(m)document.getElementById('inSecret').value=m[1]})();

async function doLogin(){
  const secret=document.getElementById('inSecret').value.trim();
  const pin=document.getElementById('inPin').value.trim();
  const errEl=document.getElementById('loginErr');errEl.textContent='';
  if(!secret||!pin){errEl.textContent='请填写访问密钥和家长密码';return}
  try{
    const ch=await(await fetch('/api/challenge')).json();
    if(!ch.pinConfigured){errEl.textContent='设备尚未设置家长密码';return}
    const pinHash=toHex(SHA256.digest(enc.encode(ch.pinSalt+':'+pin)));
    const proof=toHex(hmacBytes(enc.encode(pinHash),ch.nonce+':'+secret));
    const res=await(await fetch('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({nonce:ch.nonce,proof})})).json();
    if(!res.ok){errEl.textContent=res.error||'验证失败';return}
    sessionId=res.sessionId;
    sessionKey=SHA256.digest(enc.encode('SproutTime-Session-v1:'+pinHash+':'+ch.nonce+':'+secret));
    seqNo=1;
    document.getElementById('loginBox').classList.add('hide');
    document.getElementById('dashBox').classList.remove('hide');
    document.getElementById('btnRefresh').classList.remove('hide');
    await refreshStatus();
  }catch(e){errEl.textContent='连接失败：'+e.message}
}

async function rpc(payload,silent){
  try{
    const env=encryptEnv(sessionKey,payload,seqNo++);
    const resp=await(await fetch('/api/rpc',{method:'POST',headers:{'Content-Type':'application/json','X-Session-Id':sessionId},body:JSON.stringify(env)})).json();
    if(!resp.ok){if(resp.error)showToast(resp.error);return null}
    const data=decryptEnv(sessionKey,resp.envelope);
    if(!data.ok){showToast(data.error||'操作失败');return null}
    if(data.message&&!silent)showToast(data.message);
    if(payload.action!=='get_status')await refreshStatus();
    return data;
  }catch(e){showToast('请求失败：'+e.message);return null}
}

async function refreshStatus(){
  const d=await rpc({action:'get_status'},true);
  if(!d)return;
  document.getElementById('devSub').textContent=d.deviceModel+' · '+d.appVersion+' · 局域网直连';
  if(d.onlineConsoleUrl){const bo=document.getElementById('btnOnlineSwitch');bo.href=d.onlineConsoleUrl;bo.classList.remove('hide')}
  document.getElementById('kUsage').textContent=d.todayUsageText;
  document.getElementById('kCount').textContent=d.todayLaunches+' / '+d.todayBlocks;
  const kt=document.getElementById('kTier');
  kt.textContent=d.protectionTier==='ENTERPRISE_STRONG'?'强力锁定':(d.protectionTier==='LIGHTWEIGHT_ACCESSIBILITY'?'轻量辅助':'未就绪');
  kt.style.color=d.protectionTier==='ENTERPRISE_STRONG'?'var(--green)':(d.protectionTier==='LIGHTWEIGHT_ACCESSIBILITY'?'var(--orange)':'var(--red)');
  document.getElementById('curScenario').textContent=d.activeScenarioDesc;
  const mp=document.getElementById('curModePill');
  mp.textContent=d.guardMode==='LOCKED'?'锁定中':(d.guardMode==='PERMANENT_UNLOCKED'?'永久解开':'临时解锁');
  const sel=document.getElementById('selScenario');
  sel.innerHTML='';
  (d.scenarios||[]).forEach(s=>{const o=document.createElement('option');o.value=s.id;o.textContent=s.name;sel.appendChild(o)});
  homeworkOn=!!d.homeworkStudyOnly;
  const bh=document.getElementById('btnHomework');
  bh.textContent=homeworkOn?'结束写作业模式（当前仅留学习）':'一键写作业模式（仅留学习）';
  bh.style.background=homeworkOn?'var(--orange)':'var(--green)';
  deviceFrozen=!!d.deviceFrozen;
  const bf=document.getElementById('btnFreeze');
  bf.textContent=deviceFrozen?'解除整机停用锁（当前含学习全锁）':'一键整机停用锁（含学习全锁）';
  bf.style.background=deviceFrozen?'var(--red)':'#1C1C1E';
  const pl=document.getElementById('peerList');
  const peers=d.lanPeers||[];
  pl.innerHTML=peers.length?peers.map(p=>'<div class="app-row"><div><div class="app-name">'+p.name+' '+(p.appVersion||'')+'</div><div class="app-meta">'+p.url+'</div></div><a class="mini-btn" style="text-decoration:none" href="'+p.url+'" target="_blank">打开</a></div>').join(''):'暂未发现同 Wi-Fi 下其他开启局域网远程的青芽设备';
  const fr=document.getElementById('focusRow');
  if(d.singleFocusActive){fr.classList.remove('hide');document.getElementById('btnClearFocus').textContent='结束专注（'+d.singleFocusLabel+'）'}else{fr.classList.add('hide')}
  const al=document.getElementById('appList');al.innerHTML='';
  (d.apps||[]).forEach(a=>{
    const div=document.createElement('div');div.className='app-row';
    const rem=a.remainMin>=0?('剩 '+a.remainMin+'分'):'不限时';
    div.innerHTML='<div><div class="app-name">'+a.label+'</div><div class="app-meta">'+a.categoryName+' · 今日 '+a.todayUsedMin+'分 · '+(a.allowedNow?rem:'已受限')+'</div></div><div class="row" style="gap:6px"><button class="mini-btn" onclick="bonusApp(\''+a.packageName+'\','+a.defaultBonusMin+')">+'+a.defaultBonusMin+'分</button><button class="mini-btn" style="background:#EFEFF4;color:var(--ink)" onclick="focusApp(\''+a.packageName+'\')">专注</button></div>';
    al.appendChild(div);
  });
  const ll=document.getElementById('logList');
  ll.innerHTML=(d.recentLogs||[]).map(l=>'<div><b>'+l.time+'</b> '+l.title+(l.detail?' · '+l.detail:'')+'</div>').join('')||'暂无日志';
}
function toggleFreeze(){rpc({action:'set_device_freeze',enabled:!deviceFrozen})}
function toggleHomework(){rpc({action:'set_homework_mode',enabled:!homeworkOn})}
function bonusApp(pkg,min){const ex=document.getElementById('chkExcludeShared').checked;rpc({action:'grant_bonus',packageName:pkg,minutes:min,excludeShared:ex})}
function focusApp(pkg){rpc({action:'set_single_focus',packageName:pkg,unlimited:true})}
function switchScenario(){rpc({action:'switch_scenario',scenarioId:document.getElementById('selScenario').value})}
</script>
</body>
</html>
    """.trimIndent()
}
