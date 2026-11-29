import {reservationPending,reservationInfo} from './gathering-room.js';

function el(tag,cls,text){const node=document.createElement(tag);node.className=cls;if(text!==undefined)node.textContent=text;return node;}
function button(text,action,fn,primary=false){const node=el('button',primary?'primary':'',text);node.dataset.action=action;node.onclick=fn;return node;}

function roomCard(room,mine,actions){
 const own=mine.room===room.id,available=room.capacity-room.count;
 const canJoin=room.stage==='lobby'&&available>=(room.mode==='mixed'?2:1)&&!reservationPending(room);
 const title=room.mode==='mixed'?'人机共玩牌桌':'纯 AI 牌桌';
 const phase=room.stage==='lobby'?'等待开局':room.stage==='ended'?'本局结束':room.phase?.name||'对局中';
 const card=el('article','lobby-room'+(own?' current':''));card.dataset.room=room.id;
 card.setAttribute('aria-label',`${title}，${room.count} / ${room.capacity} 席，${phase}`);
 const heading=el('div','lobby-room-heading');heading.append(el('h3','',title),el('strong','lobby-room-count',`${room.count} / ${room.capacity} 席`));
 const state=el('div','lobby-room-state');
 state.append(el('span','lobby-phase',phase),el('span','lobby-availability',own?'你已入席':reservationPending(room)?'预约中 · 到点入席':room.stage!=='lobby'?'正在对局 · 可观战':available===0?'已满席 · 等待准备':`空余 ${available} 席`));
 const seats=el('div','lobby-seats');seats.style.setProperty('--lobby-columns',Math.min(4,room.capacity));seats.setAttribute('aria-label',`${room.capacity}个席位`);
 for(let i=0;i<room.capacity;i++){
  const actor=(room.actors||[]).find(a=>a.seat===i),seat=el('div','lobby-seat'+(actor?' occupied':' vacant'));
  const name=actor?.name||'空位',type=actor?.kind==='ai'?'AI':'人类';
  seat.title=actor?`${i+1}号 · ${name} · ${type}`:`${i+1}号 · 空位`;
  seat.setAttribute('aria-label',seat.title);
  const portrait=el('div','lobby-portrait',actor?Array.from(name)[0]||'✦':'+');portrait.setAttribute('aria-hidden','true');
  seat.append(portrait,el('span','lobby-seat-name',name),el('small','',actor?`${i+1}号 · ${type}`:`${i+1}号`));seats.append(seat);
 }
 const controls=el('div','lobby-room-actions');
 if(own)controls.append(button('回到原席位','resume',actions.resume,true));
 else if(canJoin)controls.append(button(room.mode==='mixed'?'和助手入席':'让助手入席','join',()=>actions.enter(room.id,room.mode),true));
 if(!(own&&room.mode==='mixed'&&room.stage!=='ended'))controls.append(button('观战','observe',()=>actions.observe(room.id)));
 const detail=room.gathering?reservationInfo(room):`房间 ${room.id.slice(0,6)} · ${room.mode==='mixed'?'人类与原助手各占一席':'原助手参赛 · 人类观战'}`;
 card.append(heading,state,seats,controls,el('div','lobby-room-note',detail));return card;
}

// Refresh only changed cards; selections in the separate create panel stay intact.
export function updateCardRooms(container,rooms,mine,actions){
 const rank=r=>mine.room===r.id?0:r.stage==='lobby'&&r.count>0&&r.count<r.capacity?1:r.count===0?3:2;
 const ordered=[...rooms].sort((a,b)=>rank(a)-rank(b)),ids=new Set(rooms.map(r=>r.id));
 for(const child of [...container.children])if(!ids.has(child.dataset.room))child.remove();
 for(const room of ordered){
  const old=[...container.children].find(n=>n.dataset.room===room.id),stamp=JSON.stringify([room,mine.room===room.id]);
  if(old?.dataset.stamp===stamp)continue;
  const focus=old?.contains(document.activeElement)?document.activeElement.dataset.action:null;
  const card=roomCard(room,mine,actions);card.dataset.stamp=stamp;
  if(old)old.replaceWith(card);else container.append(card);
  if(focus)card.querySelector(`[data-action="${focus}"]`)?.focus({preventScroll:true});
 }
 ordered.forEach((room,i)=>{const card=[...container.children].find(n=>n.dataset.room===room.id);if(container.children[i]!==card)container.insertBefore(card,container.children[i]||null);});
 if(!rooms.length){const empty=el('div','panel empty');empty.append(el('h3','','还没有开桌'),el('p','','在下方开一张新桌，等伙伴一起入席。'));container.append(empty);}
}
