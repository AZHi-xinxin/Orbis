/* Render only the server's role-filtered projection, never answer definitions. */
export function mechanicsPane(ctx,pane,tasks,submit) {
 const {el,append,btn,notice,state}=ctx;
 const roleName=id=>state.status.actors?.find(a=>a.role===id)?.role_name||id;
 const select=(choices,label)=>{const s=el('select');s.setAttribute('aria-label',label);const empty=el('option','','请选择');empty.value='';empty.disabled=true;empty.selected=true;s.append(empty);for(const [id,text] of choices){const o=el('option','',text);o.value=id;s.append(o);}return s;};
 const resultText=r=>!r?'':r.missed?'本次机会因超时失去；未判定答案。':Object.prototype.hasOwnProperty.call(r,'verified')?`整份资料核对：${r.verified?'真实':'不真实'}`:Object.prototype.hasOwnProperty.call(r,'net')?`命中 ${r.hits} · 抵消 ${r.defence} · 净值 ${r.net} · ${r.passed?'达到条件':'未达到条件'}`:Object.prototype.hasOwnProperty.call(r,'correct_count')?`正确 ${r.correct_count} · 错误 ${r.incorrect_count}`:r.passed?'核对通过':'核对未通过';
 for(const resource of tasks.role_resources||[]){const text=Object.entries(resource.balances).map(([id,n])=>`${id==='*'?'全桌':roleName(id)} ${n}`).join(' · ');pane.append(notice(`${resource.title}：${text}`));}
 if(tasks.mechanic_gate_pending)pane.append(notice('本幕需要完成指定核对或结算；结束本轮不能替代确认。'));
 if(tasks.missing_search?.length)pane.append(notice(`本角色还需领取 ${tasks.missing_search.length} 张指定线索，请到线索袋操作。`));
 if(tasks.missing_share?.length)pane.append(notice(`本角色还需明确分享 ${tasks.missing_share.length} 张指定线索；结束本轮不会自动替你分享。`));
 if(tasks.wait_until&&!tasks.wait_until.ready)pane.append(notice(tasks.wait_until.deadline?`按剧本等待后续资料开放，预计 ${new Date(tasks.wait_until.deadline*1000).toLocaleTimeString()}；暂停时顺延，结束本轮不会提前开放。`:'等待前置核对完成后开始本幕约定的间隔。'));
 for(const record of tasks.received_contributions||[]){const card=el('section','reader-card');card.append(el('h3','',record.title+' · 已开放的本桌作品'));for(const c of record.contributions){card.append(el('h4','',roleName(c.role)));for(const field of record.fields){const raw=c.answers[field.id],value=field.type==='choice'?field.choices.find(x=>x.id===raw)?.label||raw:raw;card.append(el('p','reader',field.label+'：'+value));}}pane.append(card);}
 for(const item of tasks.mechanics||[]) {
  const card=el('section','reader-card'),ops=item.operations||[];
  append(card,el('h3','',item.title));pane.append(card);
  const send=(op,data={})=>submit('mechanic',{mechanic:item.id,op,...(op==='consent'?{proposal_revision:item.proposal.revision}:{revision:item.revision}),...data});
  if(item.visibility==='private')card.append(notice('本人的私有任务：提交和核对结果不会发给搭档或全桌。'));
  if(item.visibility==='group')card.append(notice('提交只对本组指定角色开放，按剧本规定的幕次交给指定接收者。'));
  if(item.attempts_left!==undefined)card.append(notice(`已消耗 ${item.attempts} 次机会，剩余 ${item.attempts_left} 次。`));
  if(item.timing){const t=item.timing;card.append(notice(t.paused?'核对计时已暂停，暂停时间不消耗机会。':t.opens_in_seconds>0?`第 ${t.attempt} 次核对尚未开放，${new Date(t.opens_at*1000).toLocaleTimeString()} 开放。`:`第 ${t.attempt} 次核对截止 ${new Date(t.deadline*1000).toLocaleTimeString()}；以服务器为准，超时失去本次机会。`));}
  if(item.result)card.append(el('p','reader',resultText(item.result)));
  if(item.completed)card.append(notice('这一项已结束，结果已保存。'));
  if(item.kind==='check'&&(ops.includes('submit')||ops.includes('propose'))) {
   const fields={};for(const slot of item.slots||[]){const label=el('label','stack'),input=el('textarea');input.maxLength=1000;input.setAttribute('aria-label',slot.label);fields[slot.id]=input;append(label,el('span','',slot.label),input);card.append(label);}
   const op=ops.includes('propose')?'propose':'submit';card.append(btn(op==='propose'?'提出完整方案，等待全桌确认':'正式提交本次核对',()=>send(op,{answers:Object.fromEntries(Object.entries(fields).map(([k,input])=>[k,input.value]))})));
  }
  if(item.kind==='verify') {
   for(const c of item.cases||[])if(c.result)card.append(el('p','reader',c.label+'：'+resultText(c.result)));
   if(ops.includes('propose')){const choices=(item.cases||[]).filter(c=>!c.result).map(c=>[c.id,c.label]),s=select(choices,'选择一整份已公开资料');append(card,s,btn('提请全桌核对这份资料',()=>send('propose',{case:s.value})));}
  }
  if(item.proposal) {
   const p=item.proposal;append(card,el('h4','','待确认的完整提案'));
   if(p.answers)for(const slot of item.slots||[])card.append(el('p','reader',slot.label+'：'+p.answers[slot.id]));
   if(p.case)card.append(el('p','reader',(item.cases||[]).find(c=>c.id===p.case)?.label||p.case));
   card.append(notice(`同意 ${p.agreed}/${p.required}；新提案需要所有指定席位重新确认。`));
   if(ops.includes('consent'))append(card,btn(p.own_consent===true?'已同意此提案':'我同意正式核对此提案',()=>send('consent',{approve:true})),btn('暂不同意',()=>send('consent',{approve:false})));
  }
  if(item.kind==='salvo') {
   card.append(notice(`本角色配额 ${item.budget}；已提交 ${item.submitted_count}/${item.required} 席，收齐后统一结算。`));
   if(item.own_targets)card.append(el('p','reader','本人已提交：'+item.own_targets.map(roleName).join('、')));
   if(ops.includes('submit')){const fields=[];for(let i=0;i<item.budget;i++){const s=select(item.targets.map(id=>[id,roleName(id)]),`第 ${i+1} 次目标`);fields.push(s);card.append(s);}card.append(btn('确认全部目标并提交',()=>send('submit',{targets:fields.map(s=>s.value)})));}
  }
  if(item.kind==='contribution') {
   const show=(title,answers)=>{card.append(el('h4','',title));for(const field of item.fields){const raw=answers[field.id],value=field.type==='choice'?field.choices.find(c=>c.id===raw)?.label||raw:raw;card.append(el('p','reader',field.label+'：'+value));}};
   if(item.contributions)for(const c of item.contributions)show(roleName(c.role)+'的提交',c.answers);else if(item.own_answers)show('本人已提交',item.own_answers);
   if(item.own_result)card.append(el('p','reader',item.own_result.text));
   if(ops.includes('submit')){const fields={};for(const field of item.fields){const input=field.type==='choice'?select(field.choices.map(c=>[c.id,c.label]),field.label):el('textarea');if(field.type==='text'){input.maxLength=field.max_length||1000;input.setAttribute('aria-label',field.label);}fields[field.id]=input;append(card,el('label','',field.label),input);}card.append(btn('确认提交本人的创作',()=>send('submit',{answers:Object.fromEntries(Object.entries(fields).map(([id,input])=>[id,input.value]))})));}
  }
  if(item.kind==='ranked_ballot') {
   const names={eliminate:'淘汰',retain:'保留',defer:'暂缓'};
   if(item.minimum!==undefined)card.append(notice(`指定选择已保存，最低淘汰 ${item.minimum} 项。`));
   for(const [id,count] of Object.entries(item.counts||item.initial_counts||{})){const label=item.topics.find(t=>t.id===id)?.label||id;card.append(el('p','reader',`${label}：淘汰 ${count.eliminate} · 保留 ${count.retain} · 暂缓 ${count.defer}`));}
   if(item.selected)card.append(notice('已确定的淘汰议题：'+item.selected.map(id=>item.topics.find(t=>t.id===id)?.label||id).join('、')+'；对应资料在剧本指定幕次开放。'));
   if(item.step==='decision'&&ops.includes('submit')){const input=select(item.decisions.map(x=>[x.id,x.label]),'指定角色的决定');append(card,input,btn('确认本人的决定',()=>send('submit',{answers:{decision:input.value}})));}
   else if(['initial','final'].includes(item.step)){
    card.append(notice(`已提交 ${item.submitted_count}/${item.required} 席。`));
    if(item.tied?.length)card.append(notice(`边界同票，第 ${item.round} 轮补投；只重新讨论下列并列议题。`));
    if(item.own_answers)for(const topic of item.topics)card.append(el('p','reader','本人 · '+topic.label+'：'+names[item.own_answers[topic.id]]));
    if(ops.includes('submit')){const fields={};for(const topic of item.topics){const input=select(item.choices.map(id=>[id,names[id]]),topic.label);fields[topic.id]=input;append(card,el('label','',topic.label),input);}card.append(btn('确认提交本轮全部表决',()=>send('submit',{answers:Object.fromEntries(Object.entries(fields).map(([id,input])=>[id,input.value]))})));
     if(item.previous_answers){for(const topic of item.topics)card.append(el('p','reader','本人初票 · '+topic.label+'：'+names[item.previous_answers[topic.id]]));card.append(btn('我确认沿用本人全部初票',()=>send('submit',{answers:{...item.previous_answers}})));}
    }
   }
  }
  if(item.kind==='role_private'){if(item.own_result)card.append(el('p','reader',item.own_result.text));if(ops.includes('submit')){const s=select(item.choices.map(c=>[c.id,c.label]),'本人的仪式选择');append(card,s,btn('确认本人选择并领取收执',()=>send('submit',{answers:{choice:s.value}})));}}
  if(item.kind==='resource_transfer'&&ops.includes('transfer')){const s=select(item.recipients.map(id=>[id,roleName(id)]),'资源转交对象'),n=el('input');n.type='number';n.min='1';n.max=String(item.max_amount);n.setAttribute('aria-label','转交数量');append(card,s,n,btn('转交本角色资源',()=>send('transfer',{to:s.value,amount:Number(n.value)})));}
 }
}
