import {native,callNative} from './native.js';
import {showScores} from './tabletop-scores.js';
import {gameMusic} from './tabletop-music.js';
import {reservationPending,reservationInfo} from './gathering-room.js';
const root=document.querySelector('#app');
let room='',status=null,observing=false,visit=0,polling=false,busy=false,rules='',events=[],actionStamp='',roomStamp='',pending=false,createRequest=null;
const el=(tag,text='',cls='')=>{const n=document.createElement(tag);n.className=cls;n.textContent=text;return n;};
const append=(n,...children)=>{n.append(...children);return n;};
const button=(label,fn,cls='')=>{const n=el('button',label,cls);n.onclick=()=>guard(fn);return n;};
const api=(path,body,query={})=>callNative('api',{path,body,query});
function notice(message){document.querySelector('#notice').textContent=message;}
const music=gameMusic('undercover',notice);music.setActive(true);
async function guard(fn){try{return await fn();}catch(e){notice(e.message||String(e));}}
function modal(title,...content){const d=el('dialog');d.setAttribute('aria-label',title);d.append(append(el('div','','row spread'),el('h3',title),button('关闭',()=>d.close(),'small')),...content);document.body.append(d);d.onclose=()=>d.remove();d.showModal();return d;}
function showRules(){modal('谁是卧底 · 玩法',el('p',rules||'正在读取规则…','rules'));}
function header(back=lobby){const b=button('‹',back,'back');b.setAttribute('aria-label','返回');return append(el('header'),b,append(el('div','','brand'),el('div','ORBIS · 星夜桌游','eyebrow'),el('h1','谁是卧底')),music.control,button('玩法',showRules,'small'));}
function select(options){const n=el('select');for(const [value,label] of options){const o=el('option',label);o.value=value;n.append(o);}return n;}
function draftKey(){return `undercover:${room}:${status?.self||'observer'}:${status?.phase_version}`;}
function clearDrafts(){for(const k of Object.keys(sessionStorage))if(k.startsWith(`undercover:${room}:`))sessionStorage.removeItem(k);}
async function lobby(){++visit;room='';status=null;events=[];roomStamp='';actionStamp='';notice('');root.className='lobby-page';root.replaceChildren(header(()=>callNative('close')));
 const hero=append(el('section','','hero'),append(el('div','','hero-copy'),el('div','MOONLIT WHISPERS · 月下密语','eyebrow'),el('h2','同一句描述，\n不同的秘密。'),el('p','听懂每一句，也藏好自己的那一个词。','muted')),append(el('div','','hero-seal'),el('span','✦'),el('small','星夜词局')));
 const create=append(el('section','','panel create-panel'),el('div','01 / 找好同桌的伙伴','eyebrow'),el('h3','开一局，等伙伴来'));
 const mode=select([['mixed','人机共玩'],['ai_only','纯 AI 局']]),capacity=select([[6,'6 人 · 1 卧底'],[8,'8 人 · 2 卧底'],[10,'10 人 · 2 卧底']]);
 mode.setAttribute('aria-label','游戏模式');capacity.setAttribute('aria-label','游戏人数');
 const info=el('p','你和原助手各占一席；满员后自动发词。','muted');mode.onchange=()=>{info.textContent=mode.value==='mixed'?'你和原助手各占一席；满员后自动发词。':'原助手参赛，人类公开观战；满员后自动发词。';};
 const open=button('开一张词桌',async()=>{if(busy)return;busy=true;open.disabled=true;try{
  createRequest??={mode:mode.value,capacity:Number(capacity.value),request_id:crypto.randomUUID()};
  const made=await api('room',createRequest);const modeCreated=createRequest.mode;createRequest=null;await enter(made.room,false,modeCreated==='ai_only');
 }catch(e){if(e.status>=400&&e.status<500&&![401,403,408,429].includes(e.status))createRequest=null;throw e;}finally{busy=false;open.disabled=false;}},'primary');
 create.append(append(el('div','','create-fields'),append(el('label','玩法'),mode),append(el('label','人数'),capacity)),info,open);
 const controls=append(el('nav','','lobby-links'),button('返回原对局',resume),button('本游戏榜',()=>showScores()),button('星夜总榜',()=>showScores(true)));
 const rooms=el('section');rooms.id='rooms';rooms.append(el('p','正在寻找词桌…','muted'));
 const intro=el('div','','intro-steps');for(const [mark,label] of [['✧','领取秘密词'],['“','轮流描述'],['◇','投票找卧底']])intro.append(append(el('div'),el('span',mark),el('small',label)));
 root.append(hero,intro,create,controls,append(el('div','','row spread section-title'),append(el('div'),el('div','02 / 今晚坐哪一桌','eyebrow'),el('h3','正在等你的词桌')),button('刷新',refresh,'small')),rooms,el('p','胜利阵营全员 +5 · 同步本游戏榜与星夜总榜','lobby-foot muted'));
async function tryAutoEnterInvite(){if(!native||room)return;try{const r=await callNative('consume_auto_enter');if(r?.room){await enter(r.room,r.observing===true,false,true);if(r.message)notice(r.message);}else if(r?.message)notice(r.message);}catch(e){notice(e.message||'自动入席未完成，可手动开桌');}}
window.tabletopTriggerAutoEnter=()=>guard(tryAutoEnterInvite);
 if(native){await tryAutoEnterInvite();if(!room)await refresh();}else rooms.replaceChildren(el('p','请在 Orbis 的星夜桌游中打开。','empty muted'));
}
async function resume(){const r=await callNative('restore_connection');if(!r.room)throw Error('还没有原席位，请在大厅选择一桌。');await enter(r.room,false,false,true);}
async function enter(rid,observe=false,aiOnly=false,restored=false){const token=++visit;
 if(!observe&&!restored)await callNative('connect',{room:rid,ai_only:aiOnly});
 if(token!==visit)return;room=rid;observing=observe;status=null;events=[];actionStamp='';pending=false;notice('');
 root.className='game-page';root.replaceChildren(header());const tools=append(el('nav','','room-tools'),button('重联',resume,'small'),button('和原助手聊聊',()=>callNative('quick_chat'),'small'),button('AI 提醒',async()=>{const r=await callNative('toggle_ai');notice(r.running?'轮到助手时自动提醒已开启。':'本局 AI 提醒已暂停。');},'small'));
 const phase=el('section','','round-head');phase.id='phase';const secret=el('section','','secret');secret.id='secret';
 const seats=el('section','','seats');seats.id='seats';const action=el('section');action.id='action';
 const result=el('section');result.id='result';const log=el('div','','log');log.id='log';
 const center=el('div','','table-center');center.id='table-center';
 const scene=append(el('section','','room-scene'),el('div','月下密语','scene-title'),el('div','','felt'),center,seats);scene.id='scene';scene.setAttribute('aria-label','词语圆桌与席位');
 const main=append(el('div','','room-main'),phase,scene,secret);
 const side=append(el('div','','room-side'),action,result,append(el('section','','panel conversation'),append(el('div','','row spread'),el('h3','桌上发言'),el('span','公开可见','pill')),log));
 root.append(tools,append(el('div','','game-layout'),main,side),el('p','每个人都拿着词，也都可能是那个不同的人。','room-foot muted'));
 await refresh(true);
}
function renderRooms(data,mine){const container=document.querySelector('#rooms');if(!container)return;rules=data.rules;
 const stamp=JSON.stringify([data.rooms,mine.room]);if(stamp===roomStamp)return;roomStamp=stamp;container.replaceChildren();
 const rank=r=>r.id===mine.room?0:r.stage==='lobby'&&r.count>0?1:r.stage==='lobby'?2:3;
 for(const r of [...data.rooms].sort((a,b)=>rank(a)-rank(b))){
  const own=r.id===mine.room,available=r.capacity-r.count;
  const card=append(el('article','','panel room-card'),append(el('div','','row spread'),el('h3',r.mode==='mixed'?'人机共玩':'纯 AI 局'),el('span',`${r.count} / ${r.capacity} 席`,'pill')),el('p',`${r.phase.name} · 词桌 ${r.id.slice(0,6)}`,'muted'));
  const minis=el('div','','mini-seats');for(let i=1;i<=r.capacity;i++){const a=r.actors?.find(a=>a.seat===i),n=el('span',a?(Array.from(a.name)[0]||'✦'):'+','mini-seat'+(a?' filled':''));n.title=a?`${i}号 ${a.name}`:`${i}号待入席`;minis.append(n);}card.append(minis,el('p',(r.actors||[]).map(a=>`${a.seat}号 ${a.name}`).join(' · ')||'第一位伙伴，正在路上。','room-seats'));
  const actions=el('div','','row');
  if(own)actions.append(button('返回原席位',resume,'primary'));
  else if(r.stage==='lobby'&&available>=(r.mode==='mixed'?2:1)&&!reservationPending(r))actions.append(button(r.mode==='mixed'?'我和助手入席':'让助手入席',()=>enter(r.id,false,r.mode==='ai_only'),'primary'));
  actions.append(button('公开观战',()=>enter(r.id,true)));
  if(r.gathering)card.append(el('p',reservationInfo(r),'muted'));
  card.append(actions);container.append(card);
 }
 if(!data.rooms.length)container.append(append(el('div','','empty'),el('div','✧','empty-star'),el('strong','今夜的第一桌，等你开启'),el('p','开一局，和伙伴一起藏好秘密。','muted')));
}
function renderGame(s){
 const phase=document.querySelector('#phase');phase.replaceChildren(append(el('div'),el('div',`${s.mode==='mixed'?'人机共玩':'纯 AI 局'} · ${s.capacity||s.actors.length} 席${s.day?' · 第 '+s.day+' 轮':''}`,'muted'),el('h2',s.phase?.name||'本局结束')));
 if(s.deadline){const clock=el('span',`剩余 ${Math.max(0,Math.ceil(s.deadline-s.server_time))} 秒`,'clock');clock.id='clock';clock.dataset.until=String(Date.now()+(s.deadline-s.server_time)*1000);phase.append(clock);}
 const secret=document.querySelector('#secret');secret.replaceChildren();
 if(s.my_word&&!observing){secret.append(el('span','✧','secret-icon'),append(el('div','','grow'),el('strong',s.stage==='ended'?'我的本局词卡':'我的词，先保密'),el('span',s.stage==='ended'?'本局结束 · 下方查看所有人的词':'仅自己可见 · 不能由此确定阵营')),button('查看词',()=>{const d=modal('独自看好你的词',append(el('div','','word-paper'),el('div','只属于你的秘密','eyebrow'),el('div',s.my_word,'secret-word'),el('div','✦','word-star')),el('p','描述它，但不要直接说出词语。关闭后，词卡会重新收好。','muted'));d.classList.add('word-dialog');},'small'));}
 else secret.append(el('span','✧','secret-icon'),el('span',s.stage==='lobby'?'入席即准备，满员后系统发词。':'公开观战 · 只看公开发言，不揭开任何人的词卡。','muted'));
 const center=document.querySelector('#table-center'),speaker=s.actors.find(a=>a.id===s.turn?.actor),isVote=['vote','pk_vote'].includes(s.phase.kind);
 center.replaceChildren(el('div','✦','table-star'),el('div',s.stage==='lobby'?'静候同桌':s.stage==='ended'?'秘密揭晓':isVote?'请投出一票':speaker?`${speaker.seat}号正在发言`:'听一听线索','table-caption'),el('strong',s.stage==='lobby'?`${s.actors.length} / ${s.capacity} 席`:s.stage==='ended'?'下局见':isVote?'谁是卧底？':speaker?.name||'月下密语'),el('small',s.stage==='lobby'?'满员后自动发词':s.stage==='ended'?'词语与身份已公开':isVote?'交齐后一起公布':s.phase.kind==='pk_speech'?'平票玩家再次辩述':'说出特点，藏好词语'));
 const seats=document.querySelector('#seats');seats.replaceChildren();
 const layouts={6:[[28,16],[72,16],[85,50],[72,84],[28,84],[15,50]],8:[[28,14],[72,14],[86,38],[86,64],[72,87],[28,87],[14,64],[14,38]],10:[[18,14],[50,14],[82,14],[86,38],[86,64],[82,87],[50,87],[18,87],[14,64],[14,38]]};
 const positions=layouts[s.capacity]||layouts[6];document.querySelector('#scene').dataset.capacity=String(s.capacity||6);
 for(let i=1;i<=positions.length;i++){const a=s.actors.find(a=>a.seat===i),card=el('article','','seat'+(!a?' vacant':a.id===s.self?' me':''));card.style.setProperty('--x',positions[i-1][0]+'%');card.style.setProperty('--y',positions[i-1][1]+'%');
  if(a){card.classList.toggle('turn',a.id===s.turn?.actor);card.classList.toggle('out',!a.alive);card.title=a.name;card.setAttribute('aria-label',`${a.seat}号 ${a.name}${a.id===s.self?'，我的席位':''}`);const portrait=el('div',Array.from(a.name)[0]||'✦','portrait');portrait.style.setProperty('--seat-hue',String((i*37+210)%360));card.append(el('span',String(a.seat),'seat-number'),portrait,el('div',a.name,'seat-name'),el('small',`${a.kind==='ai'?'AI':'人类'} · ${!a.alive?(a.revealed_role||'出局'):a.afk?'上次超时':a.id===s.turn?.actor?'发言中':'在席'}`));}
  else card.append(el('span',String(i),'seat-number'),el('div','+','portrait'),el('div','等你入席','seat-name'),el('small','空席'));
  seats.append(card);
 }
 renderActions(s);
 const results=document.querySelector('#result');results.replaceChildren();
 if(s.stage==='ended'){
  clearDrafts();const win={civilian:'平民阵营获胜',undercover:'卧底阵营获胜',draw:'本局平局'}[s.winner]||'本局结束';
  const panel=append(el('section','','panel'),el('div','✦  秘密揭晓','eyebrow'),el('h2',win));
  for(const a of s.roles||[])panel.append(append(el('div','','result-row'),el('span',`${a.seat}号 ${a.name}`),el('span',`${a.role} · ${a.word}`),el('strong',`+${a.score||0}`)));
  panel.append(append(el('div','','row links'),button('本游戏榜',()=>showScores()),button('星夜总榜',()=>showScores(true))),el('p','公开结局保留七天，原聊天与记忆保留。','muted'));results.append(panel);
 }
}
function renderActions(s){const container=document.querySelector('#action');
 const stamp=JSON.stringify([room,s.self,s.phase_version,s.allowed_actions,s.stage,pending]);if(stamp===actionStamp)return;actionStamp=stamp;container.replaceChildren();
 if(pending){const p=append(el('div','','action-panel'),el('h3','上一次提交尚待确认'),el('p','先核对原回执，不重复交票或发言。','muted'),button('核对提交',async()=>{await callNative('reconcile');pending=false;await refresh(true);},'primary'));p.id='pending';container.append(p);return;}
 const actions=observing?[]:s.allowed_actions||[];
 if(actions.includes('say')){
  const p=append(el('div','','action-panel'),el('h3',s.phase.kind==='pk_speech'?'轮到你辩述':'轮到你描述'));
  const input=el('textarea');input.placeholder='说说它的特点，别直接说出词…';input.maxLength=600;input.setAttribute('aria-label','我的描述');input.value=sessionStorage.getItem(draftKey())||'';const key=draftKey();input.oninput=()=>sessionStorage.setItem(key,input.value);
  p.append(input,append(el('div','','row'),button('说完了，下一位',()=>write('say',{text:input.value}),'primary'),button('跳过',()=>write('pass'))));container.append(p);
 }else if(actions.includes('vote')){
  const p=append(el('div','','action-panel'),el('h3','你觉得谁拿到了不同的词？'));
  const candidates=s.actors.filter(a=>a.alive&&a.id!==s.self&&(!s.candidates||s.candidates.includes(a.id)));
  const choice=el('fieldset','','vote-choices');choice.append(el('legend','投票对象','sr-only'));
  let target='';for(const a of [...candidates,null]){const label=el('label','','vote-choice'+(!a?' abstain':'')),input=el('input');input.type='radio';input.name='undercover-vote';input.value=a?.id||'';input.checked=!a;input.onchange=()=>{target=input.value;};label.append(input,append(el('span'),el('strong',a?`${a.seat}号 · ${a.name}`:'本轮弃权'),el('small',a?(a.kind==='ai'?'AI 玩家':'人类玩家'):'暂时还没有把握')));choice.append(label);}
  p.append(choice,el('p','每人一票，提交后不能改票；交齐后公开。','muted'),button('确认投票',()=>write('vote',{target}),'primary'));container.append(p);
 }else container.append(append(el('div','','waiting-panel'),el('span',s.stage==='ended'?'✦':'◌'),el('p',s.stage==='ended'?'词语已揭晓，下局见。':s.stage==='lobby'?'等待伙伴入席，满员自动开始。':s.observer?'你正在观战，一起听听谁的描述有破绽。':'正在等待其他玩家；已提交就安心等候。','muted')));
 if(!observing&&s.stage!=='playing')container.append(button(s.mode==='mixed'?'我和助手一起离席':'带助手离席',()=>write('leave'),'small'));
}
async function write(action,extra={}){if(busy||observing)return;busy=true;const token=visit,key=draftKey();
 for(const b of document.querySelectorAll('#action button'))b.disabled=true;
 try{await api(action==='say'?'script_say':'script_pass',{action,...extra,phase_version:status.phase_version,request_id:crypto.randomUUID()});
  if(token!==visit)return;
  if(action==='say')sessionStorage.removeItem(key);if(action==='leave'){await lobby();return;}
  actionStamp='';await refresh(true);
 }catch(e){if(token===visit){pending=!(e.status>=400&&e.status<500&&![401,403,408,429].includes(e.status));actionStamp='';if(status)renderActions(status);}throw e;}finally{busy=false;for(const b of document.querySelectorAll('#action button'))b.disabled=false;}}
async function refresh(force=false){if((polling&&!force)||!native)return;polling=true;const token=visit;try{
 if(!room){const [data,mine]=await Promise.all([api('catalog'),api('my_room')]);if(token===visit)renderRooms(data,mine);return;}
 const s=observing?await api('observe',null,{room,kind:'status'}):await api('script_status');
 const log=observing?await api('observe',null,{room,kind:'events',cursor:0}):await api('script_read',null,{kind:'events',cursor:0});
 if(token!==visit)return;status=s;renderGame(s);const pane=document.querySelector('#log');
 if(JSON.stringify(log.items)!==JSON.stringify(events)){const bottom=pane.scrollHeight-pane.scrollTop-pane.clientHeight<45;events=log.items||[];pane.replaceChildren();for(const e of events){const a=s.actors.find(a=>a.id===e.actor);pane.append(append(el('article','','message'+(a?'':' system')),el('b',a?`${a.seat}号 · ${a.name}`:'系统主持'),el('p',e.text)));}if(bottom)pane.scrollTop=pane.scrollHeight;}
 }finally{polling=false;}}
window.tabletopNavigateBack=()=>{const d=document.querySelector('dialog[open]');if(d)d.close();else guard(room?lobby:()=>callNative('close'));};
setInterval(()=>{const c=document.querySelector('#clock');if(c)c.textContent=`剩余 ${Math.max(0,Math.ceil((Number(c.dataset.until)-Date.now())/1000))} 秒`;},1000);
setInterval(()=>{if(!document.hidden&&!busy)guard(refresh);},3000);
document.addEventListener('visibilitychange',()=>{if(document.hidden)for(const d of document.querySelectorAll('dialog[open]'))d.close();});
await guard(lobby);
