import {callNative} from './native.js';
const d=document.createElement('dialog');d.className='tt-score-dialog';document.body.append(d);
const el=(tag,text)=>{const n=document.createElement(tag);n.textContent=text;return n;};
const titles={uno:'UNO',mahjong:'月下麻将',doudizhu:'AI 斗地主',undercover:'谁是卧底',werewolf:'狼人杀',drawguess:'你画我猜',heartprison:'七席心牢',tabletop:'剧本杀'};
const close=el('button','返回');close.onclick=()=>callNative('close');d.append(close,el('h2','当前助手的对局记录'));
const content=el('div','正在读取…');d.append(content);d.showModal();d.addEventListener('cancel',()=>callNative('close'));
window.tabletopNavigateBack=()=>callNative('close');
function appendAbandonButton(box,statusEl,title,room){
 if(!room)return;
 const abandonBtn=el('button','放弃待归档');
 abandonBtn.style.marginLeft='8px';
 let armed=false,busy=false;
 abandonBtn.onclick=async()=>{
  if(busy)return;
  if(!armed){
   armed=true;
   abandonBtn.textContent='确认放弃（不删原聊天）';
   statusEl.textContent=title+'再次点击「确认放弃」将清除此待归档提醒，聊天原文不会被删除。';
   return;
  }
  busy=true;abandonBtn.disabled=true;abandonBtn.textContent='正在清除提醒…';
  try{
   const res=await callNative('abandon_game_archive',{room});
   if(res?.ok!==true)throw new Error(res?.message||'放弃待归档未完成，请稍后重试。');
   await load();
  }catch(e){
   armed=false;busy=false;abandonBtn.disabled=false;abandonBtn.textContent='放弃待归档';
   statusEl.textContent=title+(e?.message||'放弃待归档未完成，请稍后重试。');
  }
 };
 box.append(abandonBtn);
}
async function load(){try{const data=await callNative('game_records',{});content.replaceChildren();
 if(data.note)content.append(el('p',data.note));
 const pending=data.pending||[], unavailable=data.unavailable||[];
 for(const p of pending){
  const box=el('section','');
  const title=(titles[p.game]||p.game)+'：';
  const statusEl=el('p',title+p.message);
  box.append(statusEl);
  if(p.room && p.recoverable!==false && p.status!=='source_unavailable'){
   const btn=el('button','恢复总结并归档');
   let busy=false;
   btn.onclick=async()=>{
    if(busy)return;busy=true;btn.disabled=true;btn.textContent='正在恢复总结并归档…';
    try{
     const res=await callNative('recover_game_archive',{room:p.room});
     if(res?.ok!==true)throw new Error(res?.message||'暂未确认恢复结果，请刷新对局状态。');
     await load();
    }catch(e){
     statusEl.textContent=title+(e?.message||'恢复归档未完成，请刷新对局状态。');
     btn.disabled=false;btn.textContent='刷新对局状态';btn.onclick=load;
    }
   };
   box.append(btn);
  }
  if(p.status==='source_unavailable'){
   box.append(el('p','路径指引：若只是切换了聊天分支，请先回原对话切回旧分支再重试；若原窗口已删除，可直接点「放弃待归档」清除此提示（不删任何现存消息）。'));
  }
  appendAbandonButton(box,statusEl,title,p.room);
  content.append(box);
 }
 if(unavailable.length){
  content.append(el('h3','原文不可读的对局'));
  content.append(el('p','路径指引：原窗口已删除或切换了分支时，无法自动补写总结。如需找回，请回到原聊天切回含本局记录的分支；若不再需要，可点下方「放弃待归档」清理提醒（不会删除现存聊天）。'));
  for(const p of unavailable){
   const box=el('section','');
   const title=(titles[p.game]||p.game)+'：';
   const statusEl=el('p',title+p.message);
   box.append(statusEl);
   appendAbandonButton(box,statusEl,title,p.room);
   content.append(box);
  }
 }
 if(!data.items.length && !pending.length && !unavailable.length)content.append(el('p','暂无对局记录。'));
 for(const r of data.items){const suffix=r.archive_kind==='assistant_submit'?' · 助手补写归档':r.archive_kind==='expired_no_summary'?' · 到期无总结归档':r.recovered?' · 已恢复归档':'';const panel=el('section',''),h=el('h3',(titles[r.game]||r.game)+' · '+new Date(r.created).toLocaleString()+suffix),s=el('p',r.summary),b=el('button','查看详细记录');s.style.whiteSpace='pre-wrap';panel.append(h,el('p',r.projection_note||'已保存原文与总结。'),s,b);content.append(panel);let offset=0,loading=false;
 b.onclick=async()=>{if(loading)return;loading=true;b.disabled=true;try{const part=await callNative('game_records',{id:r.id,offset});for(const m of part.messages){const turn=el('section','');turn.append(el('strong',m.role==='ASSISTANT'?'助手':m.role==='USER'?'游戏提醒':'工具记录'));const text=el('p',m.text||'本轮包含操作记录');text.style.cssText='white-space:pre-wrap;overflow-wrap:anywhere';turn.append(text);const detail=el('details',''),pre=el('pre',m.details);pre.style.cssText='white-space:pre-wrap;overflow-wrap:anywhere;font:13px/1.6 sans-serif';detail.append(el('summary','展开本轮操作详情'),pre);turn.append(detail);panel.insertBefore(turn,b);}offset=part.next_offset;b.hidden=!part.has_more;b.textContent='继续读取';}catch(e){b.textContent=e.message||'读取失败，点此重试';}finally{loading=false;b.disabled=false;}};
 }}catch(e){content.textContent=e.message||'读取失败';}}
load();
