package com.tjz.padguard.remote

import android.os.Build
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 公网 MQTT 远程控制台导出与配对链接构建器（VULN-07 / VULN-08 / VULN-10 深度加固版）：
 * 1) Split-Secret 隔离：buildOnlineConsoleUrl 生成的 #cfg= 配对链接仅包含公开连接元数据，
 *    严禁写入 sessionKey / e2eeKeyHex / remotePassphrase；
 * 2) 仅当电脑反向扫码（ScanWebLoginQrActivity）通过一次性加密 TLS 通道推送时，才附带可单点撤销的短期 PairedRemoteGrant；
 * 3) 单文件离线控制台全面采用 Protocol v2（c2s/s2c 方向隔离 + 完整上下文 AAD + 挂起表 reqId/seq 核对）、
 *    CSP、crypto.getRandomValues（零 Math.random）与纯 DOM 构建（零 innerHTML / 零内联 onclick）；
 * 4) 支持多孩子独立计时状态切换、息屏下预览各孩子专属剩余额度、定向加时与一键结束当前孩子使用（单人模式零展示）。
 */
object MqttRemoteWebExporter {

    const val GITLAB_PAGES_BASE_URL = MqttRemoteConfig.DEFAULT_CONSOLE_BASE_URL

    fun buildOnlineConfigJson(
        cfg: MqttRemoteConfig,
        pinSalt: String,
        pinMode: String = "PIN6",
        deviceLabel: String = "${Build.BRAND} ${Build.MODEL}".trim(),
        appVersion: String = "",
        versionCode: Int = 0,
        lanUrl: String = "",
        grant: PairedRemoteGrant? = null
    ): String {
        val safeDevice = deviceLabel.ifBlank { "青芽守护设备" }
        return buildString {
            append('{')
            append("\"wss\":\""); append(escapeJson(cfg.wssUrl)); append("\",")
            append("\"user\":\""); append(escapeJson(cfg.username)); append("\",")
            append("\"pass\":\""); append(escapeJson(cfg.password)); append("\",")
            append("\"channelKey\":\""); append(escapeJson(cfg.effectiveChannelKey())); append("\",")
            append("\"cmdTopic\":\""); append(escapeJson(cfg.cmdTopic())); append("\",")
            append("\"respTopic\":\""); append(escapeJson(cfg.respTopic())); append("\",")
            append("\"pinSalt\":\""); append(escapeJson(pinSalt)); append("\",")
            append("\"pinMode\":\""); append(escapeJson(pinMode)); append("\",")
            append("\"kdfVer\":2,")
            append("\"kdfSalt\":\""); append(escapeJson(cfg.passphraseSalt)); append("\",")
            append("\"kdfIter\":"); append(cfg.kdfIterations); append(',')
            append("\"device\":\""); append(escapeJson(safeDevice)); append("\",")
            append("\"preset\":\""); append(escapeJson(cfg.presetName)); append("\",")
            append("\"lanUrl\":\""); append(escapeJson(lanUrl)); append("\",")
            if (grant != null) {
                append("\"grantId\":\""); append(escapeJson(grant.grantId)); append("\",")
                append("\"grantKey\":\""); append(escapeJson(grant.grantKeyHex)); append("\",")
                append("\"grantExp\":"); append(grant.expiresAtEpochSec); append(',')
            }
            append("\"appVer\":\""); append(escapeJson(appVersion)); append("\",")
            append("\"verCode\":"); append(versionCode)
            append('}')
        }
    }

    fun buildOnlineConsoleUrl(
        cfg: MqttRemoteConfig,
        pinSalt: String,
        pinMode: String = "PIN6",
        deviceLabel: String = "${Build.BRAND} ${Build.MODEL}".trim(),
        appVersion: String = "",
        versionCode: Int = 0,
        lanUrl: String = ""
    ): String {
        val json = buildOnlineConfigJson(
            cfg = cfg,
            pinSalt = pinSalt,
            pinMode = pinMode,
            deviceLabel = deviceLabel,
            appVersion = appVersion,
            versionCode = versionCode,
            lanUrl = lanUrl,
            grant = null
        )
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        return "${cfg.effectiveConsoleBaseUrl()}#cfg=$encoded"
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "").replace("\r", "")

    @Suppress("UNUSED_PARAMETER")
    fun buildStandaloneHtml(
        cfg: MqttRemoteConfig,
        pinSalt: String,
        deviceLabel: String = "${Build.BRAND} ${Build.MODEL}".trim()
    ): String {
        val safeWss = escapeJs(cfg.wssUrl)
        val safeUser = escapeJs(cfg.username)
        val safePass = escapeJs(cfg.password)
        val safeChannelKey = escapeJs(cfg.effectiveChannelKey())
        val safeCmdTopic = escapeJs(cfg.cmdTopic())
        val safeRespTopic = escapeJs(cfg.respTopic())
        val safeKdfSalt = escapeJs(cfg.passphraseSalt)
        val kdfIter = cfg.kdfIterations
        val safeDevice = escapeHtmlText(deviceLabel.ifBlank { "青芽守护设备" })
        val safePreset = escapeHtmlText(cfg.presetName)

        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; connect-src 'self' wss: ws: https: http:; img-src 'self' data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; object-src 'none'; base-uri 'none'">
<title>青芽守护 · 公网远程控制台（离线单文件版）</title>
<style>
:root{--bg:#F2F2F7;--card:#FFFFFF;--ink:#1C1C1E;--sub:#6E6E73;--blue:#007AFF;--green:#34C759;--orange:#FF9500;--red:#FF3B30;--line:#E5E5EA}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;background:var(--bg);color:var(--ink);font-family:-apple-system,BlinkMacSystemFont,"SF Pro Text","PingFang SC",sans-serif;padding:16px 16px 40px}
.wrap{max-width:520px;margin:0 auto}
.top{display:flex;align-items:center;justify-content:space-between;margin-bottom:14px}
.title{font-size:23px;font-weight:700;letter-spacing:-.02em}
.sub{font-size:12.5px;color:var(--sub);margin-top:2px}
.card{background:var(--card);border-radius:18px;padding:16px;margin-bottom:12px}
.sec{font-size:12.5px;font-weight:600;color:var(--sub);margin:14px 6px 6px}
.btn{border:none;border-radius:12px;padding:11px 14px;font-size:14px;font-weight:600;cursor:pointer;width:100%}
.btn-primary{background:var(--blue);color:#fff}
.btn-green{background:var(--green);color:#fff}
.btn-soft{background:#E5F1FF;color:var(--blue)}
.btn-gray{background:#EFEFF4;color:var(--ink)}
.btn-red{background:#FDECEB;color:var(--red)}
.req-card{background:#F0FDF4;border:1.5px solid var(--green);border-radius:18px;padding:15px;margin-bottom:12px}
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
.hide{display:none!important}
.chk{display:flex;align-items:center;gap:8px;font-size:13px;color:var(--ink);margin:6px 0 12px}
.chk input{width:auto;margin:0}
</style>
</head>
<body>
<div class="wrap">
  <div class="top">
    <div>
      <div class="title">青芽守护 · 公网远程控制</div>
      <div class="sub" id="devSub">$safeDevice · $safePreset · 离线单文件 E2EE v2</div>
    </div>
    <button type="button" class="mini-btn hide" id="btnRefresh">刷新</button>
  </div>

  <div id="loginBox" class="card">
    <div style="font-size:16px;font-weight:700;margin-bottom:4px">输入专属远程口令连接设备</div>
    <div class="sub" style="margin-bottom:14px">强加密模式（PBKDF2 15万轮 + 256-bit 通道密钥 + Protocol v2），口令仅在本地派生密钥，绝不上传网络</div>
    <input id="inPin" type="password" autocomplete="current-password" placeholder="输入 12 位专属远程口令">
    <button type="button" class="btn btn-primary" id="btnConnect">安全加密连接</button>
    <div id="loginErr" style="color:var(--red);font-size:12.5px;margin-top:8px"></div>
  </div>

  <div id="dashBox" class="hide">
    <div id="pendingReqBox" class="hide"></div>
    <div id="multiChildBox" class="card hide"></div>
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
        <button type="button" class="btn btn-soft" id="btnSwitchScenario" style="width:auto;white-space:nowrap">切换情景</button>
      </div>
      <div class="row" style="margin-bottom:10px">
        <button type="button" class="btn btn-primary" id="btnFreeze" style="background:#1C1C1E">一键整机停用锁（含学习全锁 · 仅留紧急呼叫）</button>
      </div>
      <div class="row" style="margin-bottom:10px">
        <button type="button" class="btn btn-primary" id="btnHomework" style="background:var(--green)">一键写作业模式（仅留学习）</button>
      </div>
      <div class="row">
        <button type="button" class="btn btn-primary" id="btnLockNow">立即锁回桌面</button>
        <button type="button" class="btn btn-gray" id="btnTempUnlock">临时解锁一次</button>
      </div>
      <div id="focusRow" class="hide" style="margin-top:10px">
        <button type="button" class="btn btn-red" id="btnClearFocus">结束单应用专注</button>
      </div>
    </div>

    <div class="sec">已开放应用 · 远程临时加时</div>
    <div class="card">
      <label class="chk"><input type="checkbox" id="chkExcludeShared" checked> 远程加时不计入分类/共享总时长池</label>
      <div id="appList"></div>
    </div>

    <div class="sec">今日最近审计日志</div>
    <div class="card" id="logList" style="font-size:12.5px;line-height:1.65;color:var(--sub)"></div>
  </div>
</div>
<div class="toast" id="toast"></div>

<script>
const CFG={wss:"$safeWss",user:"$safeUser",pass:"$safePass",channelKey:"$safeChannelKey",cmdTopic:"$safeCmdTopic",respTopic:"$safeRespTopic",kdfSalt:"$safeKdfSalt",kdfIter:$kdfIter};
const SHA256=(()=>{const K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
function rotr(x,n){return(x>>>n)|(x<<(32-n))}
function digest(bytes){const l=bytes.length,bl=l*8,pl=((l+9+63)&~63),b=new Uint8Array(pl);b.set(bytes);b[l]=0x80;const dv=new DataView(b.buffer);dv.setUint32(pl-8,Math.floor(bl/4294967296),false);dv.setUint32(pl-4,bl>>>0,false);let h0=0x6a09e667,h1=0xbb67ae85,h2=0x3c6ef372,h3=0xa54ff53a,h4=0x510e527f,h5=0x9b05688c,h6=0x1f83d9ab,h7=0x5be0cd19;const w=new Uint32Array(64);for(let i=0;i<pl;i+=64){for(let j=0;j<16;j++)w[j]=dv.getUint32(i+j*4,false);for(let j=16;j<64;j++){const s0=rotr(w[j-15],7)^rotr(w[j-15],18)^(w[j-15]>>>3);const s1=rotr(w[j-2],17)^rotr(w[j-2],19)^(w[j-2]>>>10);w[j]=(w[j-16]+s0+w[j-7]+s1)>>>0}let a=h0,bb=h1,c=h2,d=h3,e=h4,f=h5,g=h6,h=h7;for(let j=0;j<64;j++){const S1=rotr(e,6)^rotr(e,11)^rotr(e,25),ch=(e&f)^((~e)&g),t1=(h+S1+ch+K[j]+w[j])>>>0,S0=rotr(a,2)^rotr(a,13)^rotr(a,22),maj=(a&bb)^(a&c)^(bb&c),t2=(S0+maj)>>>0;h=g;g=f;f=e;e=(d+t1)>>>0;d=c;c=bb;bb=a;a=(t1+t2)>>>0}h0=(h0+a)>>>0;h1=(h1+bb)>>>0;h2=(h2+c)>>>0;h3=(h3+d)>>>0;h4=(h4+e)>>>0;h5=(h5+f)>>>0;h6=(h6+g)>>>0;h7=(h7+h)>>>0}const out=new Uint8Array(32),ov=new DataView(out.buffer);[h0,h1,h2,h3,h4,h5,h6,h7].forEach((v,idx)=>ov.setUint32(idx*4,v,false));return out}
return{digest}})();
const enc=new TextEncoder(),dec=new TextDecoder();
const toHex=b=>Array.from(b,x=>x.toString(16).padStart(2,'0')).join('');
const fromHex=h=>{if(typeof h!=='string'||h.length%2!==0)return null;const a=new Uint8Array(h.length/2);for(let i=0;i<a.length;i++){const v=parseInt(h.substr(i*2,2),16);if(Number.isNaN(v))return null;a[i]=v}return a};
function cat(...arrs){let n=0;arrs.forEach(a=>n+=a.length);const r=new Uint8Array(n);let o=0;arrs.forEach(a=>{r.set(a,o);o+=a.length});return r}
function hmac(kB,msg){const k=kB.length>64?SHA256.digest(kB):kB;const ip=new Uint8Array(64),op=new Uint8Array(64);for(let i=0;i<64;i++){const kb=i<k.length?k[i]:0;ip[i]=kb^0x36;op[i]=kb^0x5c}return SHA256.digest(cat(op,SHA256.digest(cat(ip,typeof msg==='string'?enc.encode(msg):msg))))}
function constEq(a,b){if(typeof a!=='string'||typeof b!=='string'||a.length!==b.length)return false;let d=0;for(let i=0;i<a.length;i++)d|=a.charCodeAt(i)^b.charCodeAt(i);return d===0}
async function pbkdf2Sha256(passStr,saltStr,iter){
  if(window.crypto&&window.crypto.subtle){
    const keyMat=await crypto.subtle.importKey('raw',enc.encode(passStr),'PBKDF2',false,['deriveBits']);
    const bits=await crypto.subtle.deriveBits({name:'PBKDF2',salt:enc.encode(saltStr),iterations:iter,hash:'SHA-256'},keyMat,256);
    return new Uint8Array(bits);
  }
  const pB=enc.encode(passStr),sB=cat(enc.encode(saltStr),new Uint8Array([0,0,0,1]));
  let u=hmac(pB,sB),t=new Uint8Array(u);
  for(let i=1;i<iter;i++){u=hmac(pB,u);for(let j=0;j<32;j++)t[j]^=u[j]}
  return t;
}
function xorStream(kB,iv,data){const out=new Uint8Array(data.length),ivB=enc.encode(iv);let off=0,ctr=0;while(off<data.length){const blk=SHA256.digest(cat(kB,ivB,enc.encode(':'+ctr)));const take=Math.min(blk.length,data.length-off);for(let i=0;i<take;i++)out[off+i]=data[off+i]^blk[i];off+=take;ctr++}return out}
function randHex(n){if(!window.crypto||!window.crypto.getRandomValues)throw new Error('当前浏览器不支持安全随机数 crypto.getRandomValues');const a=new Uint8Array(n);window.crypto.getRandomValues(a);return toHex(a)}
function deriveDirEncKey(rk,dir){return hmac(rk,'Sprout-v2-'+dir+'-enc')}
function deriveDirMacKey(rk,dir){return hmac(rk,'Sprout-v2-'+dir+'-mac')}
function encryptV2(rk,dir,ctxId,reqId,seq,plainObj){
  const iv=randHex(12);
  const encK=deriveDirEncKey(rk,dir),macK=deriveDirMacKey(rk,dir);
  const pktK=hmac(encK,'pkt:'+iv+':'+seq+':'+reqId);
  const ct=toHex(xorStream(pktK,iv,enc.encode(JSON.stringify(plainObj))));
  const aad='v2|'+dir+'|'+ctxId+'|'+reqId+'|'+seq+'|'+iv+'|'+ct;
  const mac=toHex(hmac(macK,aad));
  return{v:2,reqId:reqId,iv:iv,seq:seq,ct:ct,mac:mac};
}
function decryptV2(rk,expDir,expCtxId,env,expReqId,expSeq){
  if(!env||env.v!==2||!env.reqId||!env.iv||env.iv.length!==24||!env.mac||env.mac.length!==64)return null;
  if(expReqId&&env.reqId!==expReqId)return null;
  if(expSeq!==undefined&&expSeq!==null&&env.seq!==expSeq)return null;
  const ivL=String(env.iv).toLowerCase(),ctL=String(env.ct||'').toLowerCase(),macL=String(env.mac).toLowerCase();
  const macK=deriveDirMacKey(rk,expDir);
  const aad='v2|'+expDir+'|'+expCtxId+'|'+env.reqId+'|'+env.seq+'|'+ivL+'|'+ctL;
  if(!constEq(toHex(hmac(macK,aad)),macL))return null;
  const ctB=fromHex(ctL);if(!ctB)return null;
  const encK=deriveDirEncKey(rk,expDir);
  const pktK=hmac(encK,'pkt:'+ivL+':'+env.seq+':'+env.reqId);
  return JSON.parse(dec.decode(xorStream(pktK,ivL,ctB)));
}

function el(tag,cls,txt){const n=document.createElement(tag);if(cls)n.className=cls;if(txt!==undefined&&txt!==null)n.textContent=String(txt);return n}
function clearEl(node){while(node&&node.firstChild)node.removeChild(node.firstChild)}

function utf8Field(s){const b=enc.encode(s);return cat(new Uint8Array([(b.length>>8)&255,b.length&255]),b)}
function encRemLen(n){const a=[];do{let d=n%128;n=Math.floor(n/128);if(n>0)d|=128;a.push(d)}while(n>0);return new Uint8Array(a)}
function mqttConnectPkt(cid,u,p){let f=2;if(u)f|=128;if(p)f|=64;const vh=cat(utf8Field('MQTT'),new Uint8Array([4,f,0,45]));let pl=utf8Field(cid);if(u)pl=cat(pl,utf8Field(u));if(p)pl=cat(pl,utf8Field(p));const body=cat(vh,pl);return cat(new Uint8Array([0x10]),encRemLen(body.length),body)}
function mqttSubPkt(pid,topic){const body=cat(new Uint8Array([(pid>>8)&255,pid&255]),utf8Field(topic),new Uint8Array([0]));return cat(new Uint8Array([0x82]),encRemLen(body.length),body)}
function mqttPubPkt(topic,msg){const body=cat(utf8Field(topic),enc.encode(msg));return cat(new Uint8Array([0x30]),encRemLen(body.length),body)}

let ws=null,e2eeKey=null,pending=new Map(),pingTimer=null,homeworkOn=false,deviceFrozen=false,selectedChildView='AUTO',lastStatusSnapshot=null;
function showToast(m){const t=document.getElementById('toast');t.textContent=m;t.style.display='block';setTimeout(()=>t.style.display='none',2200)}

async function connectMqtt(){
  const pin=document.getElementById('inPin').value.trim();
  const errEl=document.getElementById('loginErr');errEl.textContent='';
  if(!pin){errEl.textContent='请输入专属远程口令';return}
  const btnC=document.getElementById('btnConnect');
  if(btnC)btnC.textContent='正在派生加密密钥...';
  try{
    const salt='SproutGuard-MQTT-v2:'+CFG.kdfSalt+':'+CFG.channelKey;
    e2eeKey=await pbkdf2Sha256(pin,salt,CFG.kdfIter||150000);
  }catch(e){
    if(btnC)btnC.textContent='安全加密连接';
    errEl.textContent='密钥派生失败：'+e.message;
    return;
  }
  if(btnC)btnC.textContent='安全加密连接';
  if(ws)try{ws.close()}catch(_){}
  ws=new WebSocket(CFG.wss,'mqtt');
  ws.binaryType='arraybuffer';
  ws.onopen=()=>{
    ws.send(mqttConnectPkt('st_web_'+randHex(4),CFG.user,CFG.pass));
  };
  ws.onmessage=ev=>{
    const buf=new Uint8Array(ev.data);
    let pos=0;
    while(pos<buf.length){
      const hdr=buf[pos++];const type=hdr>>4;
      let mul=1,rl=0;while(pos<buf.length){const d=buf[pos++];rl+=(d&127)*mul;mul*=128;if((d&128)===0)break}
      const body=buf.slice(pos,pos+rl);pos+=rl;
      if(type===2){
        if(body[1]!==0){errEl.textContent='MQTT 节点拒绝连接';ws.close();return}
        ws.send(mqttSubPkt(1,CFG.respTopic));
        if(pingTimer)clearInterval(pingTimer);
        pingTimer=setInterval(()=>{if(ws&&ws.readyState===1)ws.send(new Uint8Array([0xC0,0]))},30000);
      }else if(type===9){
        selectedChildView='AUTO';
        lastStatusSnapshot=null;
        document.getElementById('loginBox').classList.add('hide');
        document.getElementById('dashBox').classList.remove('hide');
        document.getElementById('btnRefresh').classList.remove('hide');
        refreshStatus();
      }else if(type===3){
        const tlen=(body[0]<<8)|body[1];let p=2+tlen;
        if(((hdr>>1)&3)>0)p+=2;
        const txt=dec.decode(body.slice(p));
        handleMqttReply(txt);
      }
    }
  };
  ws.onerror=()=>{errEl.textContent='无法连接 MQTT 节点，请检查网络或 WSS 地址'};
}

function handleMqttReply(txt){
  try{
    const env=JSON.parse(txt);
    if(!env||!env.reqId)return;
    const entry=pending.get(env.reqId);
    if(!entry)return;
    const data=decryptV2(e2eeKey,'s2c',CFG.cmdTopic,env,env.reqId,entry.expectedSeq);
    if(!data)return;
    pending.delete(env.reqId);
    entry.resolve(data);
  }catch(_){}
}

function sendRpc(payload,silent){
  return new Promise(resolve=>{
    if(!ws||ws.readyState!==1){showToast('尚未连接，请刷新重连');resolve(null);return}
    const reqId=randHex(6),seq=Date.now();
    const env=encryptV2(e2eeKey,'c2s',CFG.cmdTopic,reqId,seq,payload);
    const timer=setTimeout(()=>{if(pending.has(reqId)){pending.delete(reqId);if(!silent)showToast('设备未响应（请确认设备在线且口令正确）');resolve(null)}},9000);
    pending.set(reqId,{
      expectedSeq:seq,
      resolve:data=>{
        clearTimeout(timer);
        if(!data.ok){showToast(data.error||'操作失败');resolve(null);return}
        if(data.message&&!silent)showToast(data.message);
        if(payload.action!=='get_status')refreshStatus();
        resolve(data);
      }
    });
    ws.send(mqttPubPkt(CFG.cmdTopic,JSON.stringify(env)));
  });
}

function renderPendingRequests(reqs){
  const box=document.getElementById('pendingReqBox');
  if(!box)return;
  clearEl(box);
  if(!Array.isArray(reqs)||!reqs.length){box.classList.add('hide');return}
  box.classList.remove('hide');
  reqs.forEach(r=>{
    const card=el('div','req-card');
    const reqId=String(r.requestId||'');
    card.appendChild(el('div','app-name','💬 孩子申请临时解锁「'+(r.label||r.packageName||'')+'」'));
    card.appendChild(el('div','app-meta','今日已用 '+(Number(r.todayUsedMin)||0)+' 分钟 · 剩余 '+(Number(r.remainValidMin)||1)+' 分钟有效 · 请选择放行时长：'));
    const actions=el('div','row');
    actions.style.marginTop='10px';
    actions.style.flexWrap='wrap';
    [10,15,30,60].forEach(m=>{
      const b=el('button',m===10?'btn btn-green':'btn btn-soft',m===10?('同意 +'+m+'分'):('+'+m+'分'));
      b.type='button';
      b.style.width='auto';
      if(m===10)b.style.flex='1';
      b.addEventListener('click',()=>sendRpc({action:'approve_bonus_request',requestId:reqId,minutes:m,excludeShared:document.getElementById('chkExcludeShared').checked}));
      actions.appendChild(b);
    });
    const btnNo=el('button','btn btn-red','拒绝');
    btnNo.type='button';
    btnNo.style.width='auto';
    btnNo.addEventListener('click',()=>sendRpc({action:'reject_bonus_request',requestId:reqId}));
    actions.appendChild(btnNo);
    card.appendChild(actions);
    box.appendChild(card);
  });
}

function resolveSelectedChildObj(d){
  if(!d||!d.multiChildActive||!Array.isArray(d.children)||!d.children.length)return null;
  if(selectedChildView==='ALL')return null;
  if(selectedChildView&&selectedChildView!=='AUTO'){
    const found=d.children.find(c=>c&&c.id===selectedChildView);
    if(found)return found;
  }
  if(d.activeChildId){
    const act=d.children.find(c=>c&&c.id===d.activeChildId);
    if(act)return act;
  }
  return d.children.length===1?d.children[0]:null;
}

function renderMultiChildBox(d,activeChildObj){
  const box=document.getElementById('multiChildBox');
  if(!box)return;
  clearEl(box);
  if(!d||!d.multiChildActive||!Array.isArray(d.children)||!d.children.length){
    box.classList.add('hide');
    return;
  }
  box.classList.remove('hide');
  const hdr=el('div','row');
  hdr.style.marginBottom='10px';
  const curTxt=d.activeChildName
    ?(d.childRenewalRequired?('👦 当前使用：'+d.activeChildName+'（待眨眼复核）'):('👦 当前使用：'+d.activeChildName))
    :'👦 多孩子模式 · 当前息屏/待刷脸认领';
  const titleEl=el('div','app-name',curTxt);
  titleEl.style.fontSize='14px';
  hdr.appendChild(titleEl);
  if(d.activeChildId){
    const btnEnd=el('button','mini-btn','结束当前使用');
    btnEnd.type='button';
    btnEnd.style.background='#FDECEB';
    btnEnd.style.color='var(--red)';
    btnEnd.addEventListener('click',()=>sendRpc({action:'clear_active_child'}));
    hdr.appendChild(btnEnd);
  }
  box.appendChild(hdr);

  const tabs=el('div','row');
  tabs.style.justifyContent='flex-start';
  tabs.style.flexWrap='wrap';
  tabs.style.gap='6px';
  const isAll=!activeChildObj;
  const allBtn=el('button','mini-btn','全部汇总');
  allBtn.type='button';
  if(isAll){allBtn.style.background='var(--blue)';allBtn.style.color='#fff'}
  else{allBtn.style.background='#EFEFF4';allBtn.style.color='var(--ink)'}
  allBtn.addEventListener('click',()=>{selectedChildView='ALL';if(lastStatusSnapshot)applyDashboardData(lastStatusSnapshot)});
  tabs.appendChild(allBtn);

  d.children.forEach(c=>{
    if(!c||!c.id)return;
    const sel=activeChildObj&&activeChildObj.id===c.id;
    const lbl=(c.isActive?'● ':'')+(c.name||'小朋友')+' · '+(Number(c.todayUsedMin)||0)+'分';
    const b=el('button','mini-btn',lbl);
    b.type='button';
    if(sel){b.style.background='var(--blue)';b.style.color='#fff'}
    else{b.style.background='#EFEFF4';b.style.color='var(--ink)'}
    b.addEventListener('click',()=>{selectedChildView=String(c.id);if(lastStatusSnapshot)applyDashboardData(lastStatusSnapshot)});
    tabs.appendChild(b);
  });
  box.appendChild(tabs);

  const hint=el('div','app-meta');
  hint.style.marginTop='8px';
  if(activeChildObj){
    const pNote=activeChildObj.policyNote?String(activeChildObj.policyNote):'配额跟随全局规则';
    hint.textContent='当前查看「'+activeChildObj.name+'」独立账本 · '+pNote+' · 下方加时定向作用于该孩子';
  }else{
    hint.textContent=d.activeChildName
      ?'当前展示整机汇总 · 点击上方孩子名字可查看独立剩余时长并定向加时'
      :'当前展示整机汇总 · 平板待刷脸认领，点击上方孩子名字可查看其专属剩余额度并提前加时';
  }
  box.appendChild(hint);
}

function applyDashboardData(d){
  lastStatusSnapshot=d;
  renderPendingRequests(d.pendingBonusRequests||[]);
  const childObj=resolveSelectedChildObj(d);
  renderMultiChildBox(d,childObj);
  document.getElementById('devSub').textContent=(d.deviceModel||'')+' · '+(d.appVersion||'')+' · 公网 E2EE 已连接';
  document.getElementById('kUsage').textContent=childObj?(childObj.todayUsageText||'0秒'):(d.todayUsageText||'-');
  document.getElementById('kCount').textContent=childObj
    ?((childObj.todayLaunches||0)+' / '+(childObj.todayBlocks||0))
    :((d.todayLaunches||0)+' / '+(d.todayBlocks||0));
  const kt=document.getElementById('kTier');
  kt.textContent=d.protectionTier==='ENTERPRISE_STRONG'?'强力锁定':(d.protectionTier==='LIGHTWEIGHT_ACCESSIBILITY'?'轻量辅助':'未就绪');
  kt.style.color=d.protectionTier==='ENTERPRISE_STRONG'?'var(--green)':(d.protectionTier==='LIGHTWEIGHT_ACCESSIBILITY'?'var(--orange)':'var(--red)');
  document.getElementById('curScenario').textContent=d.activeScenarioDesc||'-';
  const mp=document.getElementById('curModePill');
  mp.textContent=d.guardMode==='LOCKED'?'锁定中':(d.guardMode==='PERMANENT_UNLOCKED'?'永久解开':'临时解锁');

  const sel=document.getElementById('selScenario');
  clearEl(sel);
  (d.scenarios||[]).forEach(s=>{const o=el('option','',s.name);o.value=s.id;sel.appendChild(o)});

  homeworkOn=!!d.homeworkStudyOnly;
  const bh=document.getElementById('btnHomework');
  bh.textContent=homeworkOn?'结束写作业模式（当前仅留学习）':'一键写作业模式（仅留学习）';
  bh.style.background=homeworkOn?'var(--orange)':'var(--green)';

  deviceFrozen=!!d.deviceFrozen;
  const bf=document.getElementById('btnFreeze');
  bf.textContent=deviceFrozen?'解除整机停用锁（当前含学习全锁）':'一键整机停用锁（含学习全锁 · 仅留紧急呼叫）';
  bf.style.background=deviceFrozen?'var(--red)':'#1C1C1E';

  const fr=document.getElementById('focusRow');
  if(d.singleFocusActive){fr.classList.remove('hide');document.getElementById('btnClearFocus').textContent='结束专注（'+(d.singleFocusLabel||'')+'）'}else{fr.classList.add('hide')}

  const al=document.getElementById('appList');
  clearEl(al);
  const appsToRender=(childObj&&Array.isArray(childObj.apps))?childObj.apps:(d.apps||[]);
  const targetCid=childObj?String(childObj.id||''):String(d.activeChildId||'');
  appsToRender.forEach(a=>{
    const row=el('div','app-row');
    const rem=a.remainMin>=0?('剩 '+a.remainMin+'分'):'不限时';
    const left=el('div');
    left.appendChild(el('div','app-name',a.label||a.packageName||''));
    left.appendChild(el('div','app-meta',(a.categoryName||'未分组')+' · 今日 '+(a.todayUsedMin||0)+'分 · '+(a.allowedNow?rem:'已受限')));
    const right=el('div','row');
    right.style.gap='6px';
    const bonusMin=Number(a.defaultBonusMin)||15;
    const btnBonus=el('button','mini-btn','+'+bonusMin+'分');
    btnBonus.type='button';
    btnBonus.addEventListener('click',()=>bonusApp(String(a.packageName||''),bonusMin,targetCid));
    const btnSetRem=el('button','mini-btn','设时长');
    btnSetRem.type='button';
    btnSetRem.style.background='#E8F0FE';
    btnSetRem.style.color='#1A73E8';
    btnSetRem.addEventListener('click',()=>setBonusRemainApp(String(a.packageName||''),String(a.label||a.packageName||''),Number(a.remainMin),targetCid));
    const btnFocus=el('button','mini-btn','专注');
    btnFocus.type='button';
    btnFocus.style.background='#EFEFF4';
    btnFocus.style.color='var(--ink)';
    btnFocus.addEventListener('click',()=>focusApp(String(a.packageName||'')));
    right.appendChild(btnBonus);
    right.appendChild(btnSetRem);
    right.appendChild(btnFocus);
    row.appendChild(left);
    row.appendChild(right);
    al.appendChild(row);
  });

  const ll=document.getElementById('logList');
  clearEl(ll);
  const rawLogs=d.recentLogs||[];
  const logs=childObj?rawLogs.filter(l=>!l.childId||l.childId===childObj.id):rawLogs;
  if(!logs.length){
    ll.textContent='暂无日志';
  }else{
    logs.forEach(l=>{
      const line=el('div');
      line.appendChild(el('b','',l.time||''));
      line.appendChild(document.createTextNode(' '+(l.title||'')+(l.detail?(' · '+l.detail):'')));
      ll.appendChild(line);
    });
  }
}

async function refreshStatus(){
  const d=await sendRpc({action:'get_status'},true);
  if(!d){showToast('获取状态超时，请核对远程口令或设备网络');return}
  applyDashboardData(d);
}
function toggleFreeze(){sendRpc({action:'set_device_freeze',enabled:!deviceFrozen,tempUnlockMinutes:0})}
function toggleHomework(){sendRpc({action:'set_homework_mode',enabled:!homeworkOn})}
function bonusApp(pkg,min,targetChildId){
  if(lastStatusSnapshot&&lastStatusSnapshot.multiChildActive&&!targetChildId&&Array.isArray(lastStatusSnapshot.children)&&lastStatusSnapshot.children.length>1){
    showToast('平板当前未刷脸认领，请先在上方点击选择要加时的孩子');
    return;
  }
  sendRpc({action:'grant_bonus',packageName:pkg,minutes:min,excludeShared:document.getElementById('chkExcludeShared').checked,targetChildId:targetChildId||''});
}
function setBonusRemainApp(pkg,label,currentRemainMin,targetChildId){
  if(lastStatusSnapshot&&lastStatusSnapshot.multiChildActive&&!targetChildId&&Array.isArray(lastStatusSnapshot.children)&&lastStatusSnapshot.children.length>1){
    showToast('平板当前未刷脸认领，请先在上方点击选择目标孩子');
    return;
  }
  const defVal=(Number.isFinite(currentRemainMin)&&currentRemainMin>0)?String(Math.min(180,Math.round(currentRemainMin))):'10';
  const raw=window.prompt('将「'+label+'」剩余时长设为多少分钟？（输入 0 立即清零收回，范围 0~180）',defVal);
  if(raw===null)return;
  const trimmed=String(raw).trim();
  if(!/^\d+$/.test(trimmed)){showToast('请输入 0~180 的整数分钟');return}
  const m=parseInt(trimmed,10);
  if(m<0||m>180){showToast('分钟数需在 0~180 之间');return}
  sendRpc({action:'set_bonus_remaining',packageName:pkg,minutes:m,excludeShared:document.getElementById('chkExcludeShared').checked,targetChildId:targetChildId||''});
}
function focusApp(pkg){sendRpc({action:'set_single_focus',packageName:pkg,unlimited:true})}
function switchScenario(){sendRpc({action:'switch_scenario',scenarioId:document.getElementById('selScenario').value})}

document.getElementById('btnRefresh').addEventListener('click',refreshStatus);
document.getElementById('btnConnect').addEventListener('click',connectMqtt);
document.getElementById('inPin').addEventListener('keydown',ev=>{if(ev.key==='Enter')connectMqtt()});
document.getElementById('btnSwitchScenario').addEventListener('click',switchScenario);
document.getElementById('btnFreeze').addEventListener('click',toggleFreeze);
document.getElementById('btnHomework').addEventListener('click',toggleHomework);
document.getElementById('btnLockNow').addEventListener('click',()=>sendRpc({action:'lock_now'}));
document.getElementById('btnTempUnlock').addEventListener('click',()=>sendRpc({action:'set_guard_mode',mode:'TEMP_DESKTOP_UNLOCKED'}));
document.getElementById('btnClearFocus').addEventListener('click',()=>sendRpc({action:'clear_single_focus'}));
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun escapeJs(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c").replace(">", "\\u003e").replace("\n", "").replace("\r", "")

    private fun escapeHtmlText(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}
