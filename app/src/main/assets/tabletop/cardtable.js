import {native,callNative} from './native.js';
import {mahjongTileFace} from './mahjong-tiles.js';
import {mahjongAssistanceHTML} from './mahjong-assistance.js';
import {gameMusic} from './tabletop-music.js';
import {showScores} from './tabletop-scores.js';
import {updateCardRooms} from './cardtable-lobby.js';
const kind=document.documentElement.dataset.tabletop;
const config={uno:{name:'UNO',sub:'四种颜色 · 一桌欢笑',desc:'摸一张，换个方向。和熟悉的伙伴，把快乐传下去。',seats:[2,4,6,8]},mahjong:{name:'月下麻将',sub:'四席相聚 · 简化国标',desc:'吃碰之间，等一张恰好的相逢。保留七对与十三幺，和牌交给系统算番。',seats:[4]},doudizhu:{name:'AI 斗地主',sub:'三席博弈 · 原助手对战',desc:'三位原助手各执一手牌。你在桌边，看他们如何配合与较量。',seats:[3]}}[kind];
const $=s=>document.querySelector(s),esc=s=>String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const api=(path,body=null,query={})=>callNative('api',{path,...(body?{body}:{}),query});
let room='',status=null,joined=false,busy=false,polling=false,visit=0,signature='',selected=null,mode='mixed',capacity=config.seats[0],events=[],cursor=0,ruleText='',pending=null;
let lobbyRequest=null;
const music=gameMusic(kind,message=>toast(message));
$('.topbar').append(music.control);music.setActive(true);
const scoreButton=document.createElement('button');scoreButton.textContent='积分榜';scoreButton.onclick=()=>showScores();$('.topbar').append(scoreButton);
if(kind==='doudizhu')mode='ai_only';
const labels={ready:'准备好了',play:'出牌',draw:'摸一张',keep:'保留，结束回合',color:'选择颜色',bid:'叫分',pass:'过',discard:'打出',win:'和牌',pong:'碰',kong:'明杠',chi:'吃',concealed_kong:'暗杠',added_kong:'加杠'};
const colors={red:'红色',yellow:'黄色',green:'绿色',blue:'蓝色'};
function toast(text){$('#toast').textContent=text;$('#toast').hidden=false;clearTimeout(toast.timer);toast.timer=setTimeout(()=>$('#toast').hidden=true,5000);}
async function guard(fn){if(busy)return;busy=true;try{await fn();}catch(e){toast(e.message||'暂未完成，请稍后核对');}finally{busy=false;}}
function dialog(title,html){const d=document.createElement('dialog');d.innerHTML=`<button class="help-close" aria-label="关闭">×</button><h3>${esc(title)}</h3>${html}`;document.body.append(d);d.querySelector('button').onclick=()=>d.close();d.onclose=()=>d.remove();d.showModal();return d;}
function cardHTML(c,click=false,index=0){
 const value=kind==='doudizhu'?c.label:c.value??c.label;
 const main=kind==='mahjong'?c.label:({'skip':'⊘','reverse':'⇄','wild':'✦'}[value]||value);
 const joker=kind==='doudizhu'&&['小王','大王'].includes(c.label);
 const face=kind==='mahjong'?mahjongTileFace(c.id):'';
 return `<${click?'button':'span'} class="card ${kind==='mahjong'?'tile':esc(c.color||'')} ${joker?'joker':''} ${selected===c.id?'selected':''}" ${click?`data-card="${esc(c.id)}"`:'role="img"'} aria-label="${esc(c.label)}" title="${esc(c.label)}" data-suit="${esc(c.suit||'')}">${face||(joker?`<span class="joker-label">${esc(main)}</span>`:esc(main))}${kind==='uno'?`<small>${esc(c.label)}</small>`:''}</${click?'button':'span'}>`;
}
function meldHTML(m,omniscient){
 const hidden=m.concealed&&!omniscient;
 const cards=hidden?Array.from({length:4},()=>({id:'back',label:'暗牌'})):m.cards;
 return `<div class="meld-group"><small>${m.concealed?'暗杠':({CHI:'吃',PENG:'碰',GANG:'杠'}[m.type]||'副露')}</small><div class="meld-tiles">${cards.map(c=>cardHTML(c)).join('')}</div></div>`;
}
function moveLabel(m){if(m.action==='bid')return m.bid?`叫 ${m.bid} 分`:'不叫';if(m.action==='color')return colors[m.color];if(m.action==='play')return `出牌${m.color?' · '+colors[m.color]:''}`;if(m.action==='chi')return '吃 · '+m.tiles.map(t=>tileLabel(t)).join(' / ');if(m.tile)return `${labels[m.action]} · ${tileLabel(m.tile)}`;return labels[m.action]||m.action;}
function tileLabel(t){return {F1:'东',F2:'南',F3:'西',F4:'北',J1:'中',J2:'发',J3:'白'}[t]||t.slice(1)+({W:'万',T:'条',B:'筒'}[t[0]]||'');}
function nameAt(seat){return status?.actors.find(a=>a.seat===seat)?.name||`${seat+1}号`}
function actionable(){return (status?.legal_actions||[]).filter(m=>m.action!=='resume');}
function renderActions(){const el=$('#actions');if(!el)return;el.replaceChildren();let moves=actionable();if(selected)moves=moves.filter(m=>m.cards?.includes(selected)||m.tile===selected||!['play','discard'].includes(m.action));else moves=moves.filter(m=>!['play','discard'].includes(m.action));for(const m of moves){let b=document.createElement('button');b.textContent=moveLabel(m);if(m.action==='win'||m.action==='ready'||m.action==='play'||m.action==='discard')b.className='primary';b.disabled=!!pending;b.onclick=()=>guard(()=>act(m));el.append(b);}if(!moves.length && !status.observer)el.innerHTML=`<p class="muted">${status.paused?'牌桌已暂停':status.wake?'点选自己的牌，再确认操作。':'等待下一次行动'}</p>`;}
function render(){
 if(!status)return;const s=status,b=s.board||{},me=s.actors.find(a=>a.id===s.self);$('#subtitle').textContent=s.stage==='lobby'?`${s.count} / ${s.capacity} 席 · ${s.mode==='mixed'?'人机共玩':'纯 AI'}`:s.observer?'上帝视角 · 全员手牌可见':'你的席位 · '+(me?.seat+1)+'号';
 let html=`${s.paused?`<div class="notice">${esc(s.paused)} · 五分钟内可恢复${joined?' <button id="resume-game">恢复牌桌</button>':''}</div>`:''}<div class="row spread"><span class="tag">${esc(s.phase.name)}</span><span class="muted" id="clock"></span></div><div class="table"><div class="seats">`;
 for(let i=0;i<s.capacity;i++){const a=s.actors.find(x=>x.seat===i);html+=a?`<div class="seat ${b.turn===i&&s.stage==='playing'&&!b.pending?'active':''} ${a.id===s.self?'me':''}"><div class="avatar">${i+1}</div><span class="name">${esc(a.name)}</span><small>${s.stage==='lobby'?(a.ready?'✓ 已准备':'等待准备'):`${a.hand_count||0}张${b.landlord===i?' · 地主':''}`}</small></div>`:`<div class="seat"><div class="avatar">✧</div><span class="name">等候入席</span><small>${i+1}号</small></div>`;}
 html+='</div><div class="center">';
 if(s.stage==='lobby')html+=`<div class="eyebrow">THE TABLE IS READY</div><h2>今夜，坐到一起。</h2><span class="muted">满席且全部准备后，自动发牌。</span>`;
 else if(s.stage==='ended')html+=`<span class="eyebrow">ROUND COMPLETE</span><h2>${esc(s.ending_reason)}</h2><span class="muted">本局结果已保留</span>`;
 else if(kind==='uno')html+=`<div class="chips"><span class="chip">${colors[b.color]||'等待选色'}</span><span class="chip">${b.direction===1?'顺时针 ↻':'逆时针 ↺'}</span><span class="chip">牌堆 ${b.deck_count}</span></div><div class="cards">${b.top?cardHTML(b.top):''}</div><span class="muted">${esc(nameAt(b.turn))}的回合</span>`;
 else if(kind==='doudizhu')html+=`<div class="chips"><span class="chip">${b.phase==='bid'?'叫分中':`底分 ${b.bid} · ×${b.multiplier}`}</span><span class="chip">${esc(nameAt(b.turn))}行动</span></div><div class="cards">${(b.last?.cards||[]).map(c=>cardHTML(c)).join('')||'<span class="muted">'+(b.phase==='bid'?'等待叫地主':'等待领出')+'</span>'}</div><span class="muted">${esc(b.last?.info.label||'')}</span>${b.bottom?.length?`<div class="chips">底牌 ${b.bottom.map(c=>`<span class="chip">${esc(c.label)}</span>`).join('')}</div>`:''}`;
 else html+=`<div class="eyebrow">月下四席</div><h2>${b.pending?'吃 · 碰 · 杠 · 和':'等待弃牌'}</h2><div class="chips"><span class="chip">余牌 ${b.deck_count}</span><span class="chip">庄家 ${esc(nameAt(b.dealer))}</span></div><p class="muted">${b.pending?`${esc(nameAt(b.pending.source))}的${b.pending.kind==='rob_kong'?'加杠':'弃牌'}：${tileLabel(b.pending.tile)}`:esc(nameAt(b.turn))+'的回合'}</p>`;
 html+='</div></div>';
 if(s.stage==='ended'){html+=`<section class="panel"><h3>本局积分</h3><table class="scores">${s.actors.map(a=>`<tr><td>${esc(a.name)}</td><td>${a.score>0?'+':''}${a.score}</td></tr>`).join('')}</table>${s.result?.items?`<p class="muted">${s.result.items.map(x=>`${esc(x.name)} ${x.points}番`).join(' · ')}<br>合计 ${s.result.fan} 番</p>`:''}</section>`;}
 if(kind==='mahjong'&&s.stage!=='lobby'){html+=`<section class="panel"><h3>牌河与副露</h3>${s.actors.map(a=>`<div class="boardrow"><div class="muted">${esc(a.name)}</div><div class="river">${(b.rivers?.[a.seat]||[]).map(x=>`<div class="river-tile ${x.claimed?'claimed':''}">${cardHTML(x.card)}</div>`).join('')||'<small>暂无弃牌</small>'}</div><div class="melds">${(b.melds?.[a.seat]||[]).map(m=>meldHTML(m,s.omniscient)).join('')}</div></div>`).join('')}</section>`;}
 if(s.omniscient&&s.hands)html+=`<section class="panel spectator-hands"><div class="row spread"><h3>全员手牌</h3><span class="tag">上帝视角</span></div>${s.hands.map(h=>`<div class="spectator-player"><h4>${esc(nameAt(h.seat))} · ${h.seat+1}号 · ${h.cards.length}张</h4><div class="cards">${h.cards.map(c=>cardHTML(c)).join('')||'<span class="muted">已出完</span>'}</div></div>`).join('')}</section>`;
 if(joined&&!s.observer&&s.stage!=='ended')html+=`<section class="panel hand"><div class="row spread"><h3>${s.stage==='lobby'?'准备入局':'你的手牌'}</h3><span class="tag">仅本人可见</span></div><div class="cards">${(s.hand||[]).map((c,i)=>cardHTML(c,true,i)).join('')}</div>${kind==='mahjong'?mahjongAssistanceHTML(s.hand_assistance,selected,s.hand):''}<div id="actions" class="actions"></div></section>`;
 else if(s.stage==='playing')html+='<p class="muted">你正在全知观战，助手仍只凭自己的手牌在原聊天里行动。</p>';
 html+=`<div class="toolbar">${!joined&&s.stage==='lobby'&&s.count<s.capacity?'<button id="join-here" class="primary">让当前助手入席</button>':''}${joined?'<button id="quick">和助手聊聊</button><button id="ai-listener">助手提醒</button><button id="leave">离席</button>':''}<button id="refresh-table">刷新状态</button></div><details class="panel"><summary>公开记录</summary><div id="log" class="log"></div></details>`;
 $('#content').innerHTML=html;renderActions();renderLog();updateClock();
 document.querySelectorAll('[data-card]').forEach(el=>el.onclick=()=>{selected=selected===el.dataset.card?null:el.dataset.card;render();});
 if($('#join-here'))$('#join-here').onclick=()=>guard(()=>enter(room,true,s.mode));
 $('#refresh-table').onclick=()=>guard(()=>refresh(true));
 if($('#resume-game'))$('#resume-game').onclick=()=>guard(()=>act({action:'resume'}));
 if($('#quick'))$('#quick').onclick=()=>guard(()=>callNative('quick_chat'));
 if($('#ai-listener'))$('#ai-listener').onclick=()=>guard(async()=>{await callNative('toggle_ai');toast('助手提醒状态已切换');});
 if($('#leave'))$('#leave').onclick=()=>{let d=dialog('离开牌桌',`<p>${s.stage==='playing'?'离席会中断本局，双方不计分。':'确认带当前助手离席？'}</p><button id="confirm-leave" class="primary">确认离席</button>`);d.querySelector('#confirm-leave').onclick=()=>{d.close();guard(()=>act({action:'leave'}));};};
}
function renderLog(){if(!$('#log'))return;$('#log').innerHTML=events.slice(-80).map(e=>`<p>${esc(e.text||[e.actor?status.actors.find(a=>a.id===e.actor)?.name||'玩家':'',labels[e.action]||e.action||e.kind,e.tile?.label||e.card?.label||'',e.uno?'UNO！':''].filter(Boolean).join(' · '))}</p>`).join('')||'<p>牌桌记录会显示在这里。</p>';}
function updateClock(){if(!status||!$('#clock'))return;const seconds=Math.max(0,Math.ceil((status.paused_until||status.deadline||0)-Date.now()/1000));$('#clock').textContent=status.stage==='playing'?(status.paused?`恢复窗口 ${seconds}s`:`行动等待 ${seconds}s`):'';}
async function refresh(force=false){if(!room||polling)return;polling=true;const v=visit;try{const s=await api(joined?'script_status':'observe',null,joined?{}:{room,kind:'status'});if(v!==visit)return;
 // A status carries only the first page. Fetch the rest before enabling human moves.
 if(joined&&!s.observer&&s.legal_has_more){let next=s.legal_actions.length;for(let page=0;page<32;page++){const more=await api('script_read',null,{kind:'legal',cursor:String(next)});if(v!==visit||more.task_id!==s.task_id)return;s.legal_actions.push(...more.items);if(!more.has_more){s.legal_has_more=false;break;}if(more.next_cursor<=next)throw Error('动作列表暂未完整，请刷新');next=more.next_cursor;}if(s.legal_has_more)throw Error('动作列表暂未完整，请刷新');}
 status=s;ruleText=s.rules||ruleText;const batch=await api(joined?'script_read':'observe',null,{room,kind:'events',cursor:String(cursor)});if(v!==visit)return;events.push(...batch.items);cursor=batch.next_cursor;const sig=JSON.stringify([s.phase_version,s.seq,s.paused,s.result,s.hand,s.hands]);if(force||sig!==signature){signature=sig;render();}else renderLog();if(!pending)$('#connection').hidden=true;}catch(e){if(v===visit&&!pending){$('#connection').textContent='状态暂未更新，保留当前牌面。可点刷新或重联核对。';$('#connection').hidden=false;}throw e;}finally{polling=false;}}
async function act(move){if(!status)return;pending=pending||{...move,task_id:status.task_id,request_id:crypto.randomUUID()};try{const result=await api('script_pass',pending);pending=null;selected=null;if(result.left){joined=false;await lobby();return;}if(result.status)status=result.status;render();await refresh(true);}catch(e){if(e.status>=400&&e.status<500&&![401,408].includes(e.status))pending=null;if(pending){$('#connection').textContent='动作结果待核对，请用“核对刚才的动作”，不要改出另一张牌。';$('#connection').hidden=false;const retry=document.createElement('button');retry.textContent='核对刚才的动作';retry.onclick=()=>guard(()=>act(move));$('#connection').append(retry);renderActions();}await refresh().catch(()=>{});throw e;}}
async function showRoom(id,asParticipant){visit++;room=id;joined=asParticipant;status=null;events=[];cursor=0;signature='';selected=null;pending=null;await refresh(true);}
async function enter(id,join=false,roomMode='ai_only'){if(join){await callNative('connect',{room:id,ai_only:roomMode==='ai_only'});}await showRoom(id,join);}
async function restore(){const r=await callNative('restore_connection');await showRoom(r.room,true);}
function updateCreateOptions(){
 document.querySelectorAll('[data-mode]').forEach(b=>b.setAttribute('aria-pressed',String(b.dataset.mode===mode)));
 document.querySelectorAll('[data-cap]').forEach(b=>{b.classList.toggle('primary',Number(b.dataset.cap)===capacity);b.setAttribute('aria-pressed',String(Number(b.dataset.cap)===capacity));});
 $('#create').textContent=`开一桌 · ${capacity}席`;
}
async function tryAutoEnterInvite(){if(!native||room)return;try{const r=await callNative('consume_auto_enter');if(r?.room){await showRoom(r.room,r.joined!==false);if(r.message)toast(r.message);}else if(r?.message)toast(r.message);}catch(e){toast(e.message||'自动入席未完成，可直接在下方开桌');}}
window.tabletopTriggerAutoEnter=()=>guard(tryAutoEnterInvite);
async function lobby(){
 visit++;room='';joined=false;status=null;selected=null;$('#subtitle').textContent=config.sub;$('#connection').hidden=true;
 $('#content').innerHTML=`<section class="lobby-welcome"><div class="eyebrow">今夜，一起入席</div><p>${config.desc}</p></section><div class="row spread lobby-list-heading"><h2>今夜的牌桌 <small id="room-total"></small></h2><button id="refresh-lobby">刷新大厅</button></div><p id="lobby-sync" class="muted" role="status">正在寻找牌桌…</p><div id="return-room"></div><section id="rooms" aria-label="现有房间"><p class="empty">正在读取房间与席位…</p></section><section class="hero create-panel"><h2>开一张新桌</h2><p class="muted">${kind==='doudizhu'?'三位原助手参赛，人类全知观战。':'选择玩法和人数，和伙伴一起入席。'}</p><div class="controls"><div class="segmented" id="modes">${(kind==='doudizhu'?['ai_only']:['mixed','ai_only']).map(m=>`<button data-mode="${m}" aria-pressed="${mode===m}">${m==='mixed'?'人机共玩':'纯 AI'}</button>`).join('')}</div><div class="row"><span class="muted">席位</span>${config.seats.map(n=>`<button data-cap="${n}" aria-pressed="${n===capacity}" class="${n===capacity?'primary':''}">${n}人</button>`).join('')}</div><button id="create" class="primary">开一桌 · ${capacity}席</button></div></section><div class="toolbar"><button id="history">往场记录</button></div><p class="muted">${kind==='doudizhu'?'仅三位 AI 参赛。':'人机共玩：一位人类和自己的助手各占一席。纯 AI：每位原助手各占一席。'}满席且全部准备后自动开始。</p>`;
 document.querySelectorAll('[data-mode]').forEach(b=>b.onclick=()=>{if(!busy){mode=b.dataset.mode;updateCreateOptions();}});
 document.querySelectorAll('[data-cap]').forEach(b=>b.onclick=()=>{if(!busy){capacity=Number(b.dataset.cap);updateCreateOptions();}});
 $('#refresh-lobby').onclick=()=>guard(refreshLobby);$('#history').onclick=()=>guard(history);
 $('#create').onclick=()=>guard(async()=>{const storageKey='cardtable-create-'+kind;let intent=JSON.parse(sessionStorage.getItem(storageKey)||'null');if(intent&&(intent.mode!==mode||intent.capacity!==capacity))throw Error('上次开桌结果尚未确认，请先使用相同模式和席位核对。');intent=intent||{mode,capacity,request_id:crypto.randomUUID()};sessionStorage.setItem(storageKey,JSON.stringify(intent));const r=await api('room',intent);sessionStorage.removeItem(storageKey);await enter(r.room,true,mode);});
 if(native){await tryAutoEnterInvite();if(!room)await refreshLobby();}else{$('#rooms').innerHTML='<p class="empty">请从 Orbis 的星夜桌游进入。</p>';$('#lobby-sync').textContent='连接 Orbis 后查看房间。';}
}
async function refreshLobby(){
 if(room||!native||!$('#rooms')||lobbyRequest?.visit===visit)return;
 const flight={visit};lobbyRequest=flight;
 try{
  const [data,mine]=await Promise.all([api('catalog'),api('my_room')]);if(flight.visit!==visit||room)return;
  ruleText=data.rules;
  updateCardRooms($('#rooms'),data.rooms,mine,{enter:(id,mode)=>guard(()=>enter(id,true,mode)),observe:id=>guard(()=>enter(id)),resume:()=>guard(restore)});
  $('#room-total').textContent=`${data.rooms.length} 桌`;
  $('#lobby-sync').textContent='人数与状态自动更新 · 可随时入席或观战';
  const returnRoom=$('#return-room'),hasReturn=mine.room&&!data.rooms.some(r=>r.id===mine.room);
  if(hasReturn&&!returnRoom.firstChild){const b=document.createElement('button');b.textContent='回到原席位 / 结局';b.className='primary';b.onclick=()=>guard(restore);returnRoom.append(b);}else if(!hasReturn)returnRoom.replaceChildren();
 }catch(e){
  if(flight.visit===visit&&!room){$('#lobby-sync').textContent='暂未刷新，保留上次房间信息；请点“刷新大厅”重试。';if(!$('#rooms [data-room]'))$('#rooms').innerHTML='<p class="empty">暂时无法读取房间，请稍后刷新。</p>';}
  throw e;
 }finally{if(lobbyRequest===flight)lobbyRequest=null;}
}
async function history(){const data=await api('history');const d=dialog('往场记录','<p class="muted">保留七天，只显示公开结果。</p>');for(const r of data.rooms){const b=document.createElement('button');b.textContent=new Date(r.created*1000).toLocaleString()+' · '+(r.result?.reason||'已结束');b.onclick=()=>{d.close();guard(()=>enter(r.id));};d.append(b);}}
$('#title').textContent=config.name;$('#back').onclick=()=>guard(()=>room?lobby():callNative('close'));$('#help').onclick=()=>dialog('本桌规则',`<p>${esc(ruleText||'正在读取规则，请稍后重试。')}</p>`);$('#reconnect').onclick=()=>guard(restore);window.tabletopNavigateBack=()=>guard(()=>room?lobby():callNative('close'));
setInterval(()=>{if(room&&!busy)refresh().catch(()=>{});},2500);setInterval(()=>{if(!room&&!busy&&!document.hidden)refreshLobby().catch(()=>{});},5000);document.addEventListener('visibilitychange',()=>{if(!document.hidden&&!room&&!busy)refreshLobby().catch(()=>{});});setInterval(updateClock,1000);lobby().catch(e=>toast(e.message));
