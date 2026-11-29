const esc=s=>String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const distance=n=>n===0?'听牌':`${n} 向听`;
export function mahjongAssistanceHTML(help,selected,hand=[]){
 if(!help||!Number.isInteger(help.shanten)||help.shanten<0)return '';
 const choice=help.stage==='discard'?(help.discards||[]).find(x=>x.tile===selected):null;
 const label=hand.find(x=>x.id===selected)?.label;
 const text=choice?`打出${label||selected}后：${distance(choice.shanten)}`:
  help.stage==='discard'?`择牌打出后，最低可到${distance(help.shanten)}`:`当前${distance(help.shanten)}`;
 return `<div class="mahjong-assistance" aria-live="polite"><span class="tag">向听辅助</span><strong>${esc(text)}</strong><small>${help.stage==='discard'?'点选手牌查看打出后的变化。':''}0 向听即听牌；数字越小越接近听牌。仅按自己的牌形计算，不代表余牌数量。</small></div>`;
}
