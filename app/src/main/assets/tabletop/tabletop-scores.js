import {callNative} from './native.js';
const titles={uno:'UNO',mahjong:'月下麻将',doudizhu:'AI 斗地主',undercover:'谁是卧底',werewolf:'狼人杀',drawguess:'你画我猜',heartprison:'七席心牢'};
const node=(tag,text,cls='')=>{const n=document.createElement(tag);n.textContent=text;n.className=cls;return n;};

export function showScores(overall=false){
 const d=document.createElement('dialog');d.className='tt-score-dialog';
 const close=node('button','×','tt-score-close');close.setAttribute('aria-label','关闭积分榜');close.onclick=()=>d.close();
 const title=node('h2',overall?'星夜总积分榜':'本游戏积分榜');
 const rule=node('p','正在读取…','tt-score-rule'),mine=node('p','','tt-score-mine'),list=node('div','','tt-score-list'),more=node('button','加载更多','tt-score-more');
 d.append(close,title,node('p','人类与助手共榜 · 同分并列','tt-score-rule'),rule,mine,list,more);
 document.body.append(d);d.onclose=()=>d.remove();d.showModal();let cursor=0,loading=false;
 async function load(){
  if(loading)return;loading=true;more.disabled=true;
  try{
   const data=await callNative('api',{path:overall?'overall_leaderboard':'leaderboard',query:{cursor:String(cursor)}});
   if(!d.isConnected)return;
   rule.textContent=data.rule;mine.textContent=data.me?`我的累计：${data.my_total} 分 · 第 ${data.my_rank} 名`:'';
   if(cursor===0)list.replaceChildren();
   for(const p of data.items){
    const row=node('div','','tt-score-row'),name=node('div','','tt-score-person');
    name.append(node('strong',p.name),node('small',p.kind==='human'?'人类':'AI'));
    if(overall&&p.games)name.append(node('small',Object.entries(p.games).map(([g,v])=>`${titles[g]||g} ${v}`).join(' · '),'tt-score-breakdown'));
    row.append(node('span',String(p.rank),'tt-score-rank'),name,node('strong',String(p.total),'tt-score-points'));list.append(row);
   }
   if(!data.total_players)list.append(node('p','还没有已结算的积分，下一局见。','tt-score-rule'));
   cursor=data.next_offset;more.hidden=cursor===null;more.textContent='加载更多';
  }catch(e){more.hidden=false;more.textContent='重试读取';rule.textContent=e.message||'暂时无法读取积分榜';}
  finally{loading=false;more.disabled=false;}
 }
 more.onclick=load;load();return d;
}
