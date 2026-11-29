/* The server only includes groups opened for this exact role. */
export function groupsPane(ctx,pane) {
 const {el,append,btn,notice,state,speak}=ctx;
 const actorName=id=>state.status.actors?.find(a=>a.id===id)?.role_name||id;
 for(const group of state.status.private_groups||[]) {
  const card=el('section','reader-card');append(card,el('h3','',group.title),notice('只对本组指定角色开放；现实搭档不自动获得权限。'));pane.append(card);
  for(const event of state.events.filter(e=>e.kind==='group_message'&&e.group===group.id))append(card,el('small','',actorName(event.actor)),el('p','reader',event.text));
  if(group.active&&group.remaining>0){const input=el('textarea');input.maxLength=4000;input.setAttribute('aria-label',group.title+'组内发言');append(card,input,btn('发送到 '+group.title,()=>speak({channel:'group',target:group.id,text:input.value})));}
  else card.append(notice(group.active?'本轮发言次数已用完。':'本组已收束，可回看已收到的内容。'));
 }
}
