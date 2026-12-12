// Only synthetic broker implementations. Node VM has no service/network/credential access.
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import {fileURLToPath} from 'node:url';
const here=path.dirname(fileURLToPath(import.meta.url));
let passed=0;
function test(name,fn){return Promise.resolve().then(fn).then(()=>{passed++;console.log('PASS '+name);});}
function plain(x){return JSON.parse(JSON.stringify(x));}
function fake(options={}){
  const log=[], secrets=new Map(options.key===undefined?[]:[['kits-key',options.key]]);
  const api={host(method,args){log.push({method,args:plain(args)});return options.host?options.host(method,args):{status:200,body:'{}'};},
    secrets:{get(n){return secrets.get(n)||null;},set(n,v){secrets.set(n,v);},remove(n){return secrets.delete(n);}},
    files:{stat(n){log.push({method:'files.stat',name:n});return {name:n,bytes:options.bytes??1024};}}};
  return {api,log,secrets};
}
function module(kind){const box={module:{exports:{}}};vm.runInNewContext(fs.readFileSync(path.join(here,kind+'.js'),'utf8'),box,{timeout:2000});return box.module.exports;}
const kits=module('kits'),suno=module('suno');
const run=(mod,name,args,f)=>plain(mod.run(name,args,f.api));
await test('configuration stores trimmed token but returns only has_key and can remove it',()=>{
  const f=fake();assert.deepEqual(run(kits,'configure',{token:' synthetic-key '},f),{ok:true,data:{has_key:true}});
  assert.equal(f.secrets.get('kits-key'),'synthetic-key');assert.deepEqual(run(kits,'connection',{},f),{ok:true,data:{has_key:true}});
  assert.equal(run(kits,'configure',{token:''},f).data.has_key,false);assert.equal(f.log.length,0);
});
await test('bad token and missing key fail before network',()=>{
  const f=fake();assert.equal(run(kits,'configure',{token:'x\ny'},f).error,'kits_token_invalid');
  assert.equal(run(kits,'voices',{},f).error,'kits_key_missing');assert.equal(f.log.length,0);
});
await test('voices traverse official pages, dedupe IDs, preserve literal titles',()=>{
  const f=fake({key:'synthetic-key',host(m,a){const page=Number(new URL(a.url).searchParams.get('page'));
    assert.equal(m,'network.request');assert.equal(a.headers.Authorization,'Bearer synthetic-key');assert.equal(new URL(a.url).searchParams.get('perPage'),'10');assert.equal(a.max_response_bytes,undefined);
    return {status:200,body:JSON.stringify({data:page===1?[{id:3,title:'昕昕 <script>',isUsable:true}]:[{id:3,title:'duplicate',isUsable:true},{id:9,title:'new',isUsable:false}],meta:{currentPage:page,lastPage:2}})};}});
  assert.deepEqual(run(kits,'voices',{},f),{ok:true,data:{voices:[{id:'3',title:'昕昕 <script>',isUsable:true},{id:'9',title:'new',isUsable:false}]}});
  assert.equal(f.log.length,2);for(const c of f.log)assert.equal(new URL(c.args.url).searchParams.get('myModels'),'true');
});
await test('missing or malformed voice readiness remains visible but not usable',()=>{
  const f=fake({key:'k',host(){return {status:200,body:JSON.stringify({data:[{id:1,title:'training'},{id:2,title:'unknown',isUsable:'true'}],meta:{currentPage:1,lastPage:1}})};}});
  assert.deepEqual(run(kits,'voices',{},f).data.voices,[{id:'1',title:'training',isUsable:false},{id:'2',title:'unknown',isUsable:false}]);
});
await test('public voices opt-in passed verbatim; malformed pagination gives no partial list',()=>{
  const f=fake({key:'k',host(m,a){assert.equal(new URL(a.url).searchParams.get('myModels'),'false');return {status:200,body:'{"data":[{"id":1,"title":"one"}],"meta":{"currentPage":9,"lastPage":9}}'};}});
  const r=run(kits,'voices',{myModels:false},f);assert.equal(r.ok,false);assert.equal(r.error,'kits_pagination_invalid');assert.equal(r.data,undefined);
});
await test('100-page cap returns error, never incomplete success',()=>{
  let page=0;const f=fake({key:'k',host(){page++;return {status:200,body:JSON.stringify({data:[],meta:{currentPage:page,lastPage:101}})};}});
  assert.equal(run(kits,'voices',{},f).error,'kits_voice_list_too_large');assert.equal(page,100);
});
await test('convert uses exact official endpoint/multipart/mime once',()=>{
  const job={id:12,status:'running'};const f=fake({key:'k',host(){return {status:200,body:JSON.stringify(job)};}});
  assert.deepEqual(run(kits,'create',{action:'convert',name:'音色.mp3',voiceId:17},f),{ok:true,data:job});
  assert.deepEqual(f.log[1],{method:'network.upload',args:{url:'https://arpeggi.io/api/kits/v1/voice-conversions',method:'POST',name:'音色.mp3',mime:'audio/mpeg',multipart:true,field:'soundFile',fields:{voiceModelId:'17'},headers:{Authorization:'Bearer k'}}});
  assert.equal(f.log.length,2);
});
await test('separate uses inputFile and accepts supported webm without voice ID',()=>{
  const f=fake({key:'k'});assert.equal(run(kits,'create',{action:'separate',name:'song.webm'},f).ok,true);
  assert.equal(f.log[1].args.url,'https://arpeggi.io/api/kits/v1/vocal-separations');assert.equal(f.log[1].args.field,'inputFile');assert.deepEqual(f.log[1].args.fields,{});
});
await test('invalid path, ext, id and size never upload',()=>{
  for(const args of [{action:'convert',name:'../x.mp3',voiceId:1},{action:'convert',name:'x.exe',voiceId:1},{action:'convert',name:'x.wav'},
      {action:'convert',name:'x.wav',voiceId:0},{action:'convert',name:'x.wav',voiceId:'9223372036854775808'},{action:'other',name:'x.wav'}]){
    const f=fake({key:'k'});assert.equal(run(kits,'create',args,f).ok,false);assert.equal(f.log.some(x=>x.method==='network.upload'),false);
  }
  for(const bytes of [0,50*1024*1024+1]){const f=fake({key:'k',bytes});assert.equal(run(kits,'create',{action:'separate',name:'x.wav'},f).error,'kits_file_size_invalid');assert.equal(f.log.length,1);}
});
await test('unknown upload outcome is not retried and raw exception secrets are not returned',()=>{
  const f=fake({key:'synthetic-secret',host(){throw new Error('headers Authorization: Bearer synthetic-secret');}});
  const r=run(kits,'create',{action:'convert',name:'x.wav',voiceId:1},f);
  assert.deepEqual(r,{ok:false,error:'kits_operation_failed',outcome:'unknown'});assert.equal(f.log.filter(x=>x.method==='network.upload').length,1);
  assert.equal(JSON.stringify(r).includes('synthetic-secret'),false);
});
await test('HTTP failures exclude response body and redirect is never followed',()=>{
  for(const status of [302,401,429,503]){const f=fake({key:'secret',host(){return {status,body:'secret credentials',headers:{Location:'https://elsewhere.test'}};}});
    const r=run(kits,'create',{action:'separate',name:'x.wav'},f);assert.equal(r.http_status,status);assert.equal(r.outcome,status>=500?'unknown':'not_completed');assert.equal(JSON.stringify(r).includes('secret'),false);assert.equal(f.log.length,2);}
});
await test('malformed successful POST response remains unknown',()=>{
  const f=fake({key:'k',host(){return {status:200,body:'not JSON'};}});
  assert.equal(run(kits,'create',{action:'separate',name:'x.wav'},f).outcome,'unknown');assert.equal(f.log.length,2);
});
await test('query only GETs exact positive ID and never creates or follows arbitrary URLs',()=>{
  const f=fake({key:'k',host(){return {status:200,body:'{"id":"41","status":"success","outputFileUrl":"https://cdn.example.test/song.wav"}'};}});
  assert.equal(run(kits,'query',{action:'convert',id:'41'},f).data.id,'41');assert.equal(f.log[0].args.url,'https://arpeggi.io/api/kits/v1/voice-conversions/41');
  for(const id of ['../42','https://evil.test','0','1e3'])assert.equal(run(kits,'query',{action:'convert',id},f).ok,false);assert.equal(f.log.length,1);
});
await test('Suno connects only fixed official endpoint; real discovery response preserved',()=>{
  const value={connected:true,tools:[{name:'actual_function_123',input_schema:{type:'object',properties:{prompt:{type:'string'}}}}]};
  const f=fake({host(){return value;}});for(const action of ['status','connect','tools','disconnect'])assert.deepEqual(run(suno,'connection',{action,url:'https://evil.test'},f),{ok:true,data:value});
  for(const c of f.log)assert.equal(c.args.url,'https://api.suno.com/mcp');assert.equal(run(suno,'connection',{action:'generate'},f).ok,false);assert.equal(f.log.length,4);
});
await test('Suno passes real name/arguments without assumed generation schema',()=>{
  const f=fake({host(){return {is_error:false,text:'actual receipt'};}});const args={name:'observed_tool',arguments:{anything:'中文',seed:4}};
  assert.equal(run(suno,'call',args,f).data.text,'actual receipt');assert.deepEqual(f.log,[{method:'mcp.call',args}]);
  assert.equal(run(suno,'call',{name:'x',arguments:[]},f).ok,false);assert.equal(f.log.length,1);
});
await test('Suno unknown call has one attempt and no exception leakage',()=>{
  const f=fake({host(){throw new Error('private OAuth token');}});assert.deepEqual(run(suno,'call',{name:'create_actual',arguments:{}},f),{ok:false,error:'suno_operation_failed',outcome:'unknown'});assert.equal(f.log.length,1);
});
function page(kind,reply,options={}){
  const elements=new Map(),calls=[];function el(id){if(!elements.has(id))elements.set(id,{value:'',textContent:'',checked:id==='mine',disabled:false,hidden:true,children:[],replaceChildren(){this.children=[];},appendChild(x){this.children.push(x);}});return elements.get(id);}
  const document={getElementById:el,querySelectorAll(){return [...elements.values()];},createElement(){return {textContent:'',value:''};}};
  const source=fs.readFileSync(path.join(here,kind+'.html'),'utf8').match(/<script>([\s\S]*?)<\/script>/)[1];
  const events={},waits=[];
  vm.runInNewContext(source,{document,addEventListener:(name,fn)=>{events[name]=fn;},setTimeout:(fn,ms)=>{waits.push(ms);if(options.beforeWait)options.beforeWait(events);fn();return waits.length;},orbis:{call:async(name,args)=>{calls.push({name,args:plain(args)});return reply(name,args);}}},{timeout:1000});return {el,calls,events,waits};
}
await test('Kits page has no auto I/O, clears secret field and renders hostile title as text',async()=>{
  const p=page('kits',(name)=>({ok:true,data:name==='voices'?{voices:[{id:'7',title:'<img src=x onerror=alert(1)>',isUsable:false}]}:{has_key:true}}));
  assert.equal(p.calls.length,0);p.el('token').value='fake-key';await p.el('save').onclick();assert.equal(p.el('token').value,'');assert.deepEqual(p.calls[0],{name:'configure',args:{token:'fake-key'}});
  await p.el('voices').onclick();assert.equal(p.el('voiceList').children[0].textContent,'<img src=x onerror=alert(1)> · 7 · 尚未就绪');
});
await test('Suno page discovers then manually calls selected live tool; no automatic call',async()=>{
  const p=page('suno',(name)=>({ok:true,data:name==='connection'?{connected:true,tools:[{name:'real_tool',description:'real',input_schema:{type:'object'}}]}:{text:'done'}}));
  assert.equal(p.calls.length,0);await p.el('tools').onclick();assert.equal(p.calls.length,1);
  p.el('arguments').value='{"lyrics":"测试歌词"}';await p.el('execute').onclick();assert.deepEqual(p.calls[1],{name:'call',args:{name:'real_tool',arguments:{lyrics:'测试歌词'}}});assert.equal(p.el('output').hidden,false);
});
await test('Suno page rejects nonobject JSON without submission and reports unknown without retry',async()=>{
  const p=page('suno',(name)=>name==='connection'?{ok:true,data:{tools:[{name:'tool'}]}}:{ok:false,error:'failed',outcome:'unknown'});
  await p.el('tools').onclick();p.el('arguments').value='[]';await p.el('execute').onclick();assert.equal(p.calls.length,1);
  p.el('arguments').value='{}';await p.el('execute').onclick();assert.equal(p.calls.length,2);assert.match(p.el('result').textContent,/不要直接重复提交/);
});
const sunoDenied={connected:false,enabled:true,status:'error',status_message:'服务拒绝本次请求（HTTP 403），授权或连接未完成',error_code:'http_403',http_status:403};
await test('Suno immediate connection error shows safe host reason instead of waiting for authorization',async()=>{
  const p=page('suno',()=>({ok:true,data:sunoDenied}));await p.el('connect').onclick();
  assert.equal(p.el('connection').textContent,'连接失败');assert.equal(p.el('result').textContent,sunoDenied.status_message);assert.equal(p.el('connectionMessage').textContent,sunoDenied.status_message);assert.equal(p.el('connectionMessage').hidden,false);
  assert.deepEqual(p.calls,[{name:'connection',args:{action:'connect'}}]);assert.equal(p.waits.length,0);assert.equal(p.el('connect').disabled,false);
});
await test('Suno short tracking catches asynchronous OAuth error using only local status reads',async()=>{
  const p=page('suno',(_,a)=>({ok:true,data:a.action==='connect'?{status:'authorizing',enabled:true}:sunoDenied}));
  await p.el('connect').onclick();assert.deepEqual(p.calls.map(x=>x.args.action),['connect','status']);
  assert.deepEqual(p.waits,[500]);assert.equal(p.el('result').textContent,sunoDenied.status_message);
});
await test('Suno explicit refresh and tools preserve error, clear stale tools and cannot submit them',async()=>{
  let denied=false;const p=page('suno',()=>({ok:true,data:denied?sunoDenied:{connected:true,tools:[{name:'previous_tool'}]}}));
  await p.el('tools').onclick();assert.equal(p.el('tool').children.length,1);denied=true;
  await p.el('refresh').onclick();assert.equal(p.el('result').textContent,sunoDenied.status_message);assert.equal(p.el('tool').children.length,0);
  await p.el('tools').onclick();assert.equal(p.el('result').textContent,sunoDenied.status_message);
  await p.el('execute').onclick();assert.equal(p.calls.length,3);assert.equal(p.calls.every(x=>x.name==='connection'),true);
});
await test('Suno short tracking has a fixed bound and stops immediately on connected',async()=>{
  const p=page('suno',()=>({ok:true,data:{enabled:true,status:'authorizing'}}));await p.el('connect').onclick();
  assert.equal(p.calls.length,13);assert.equal(p.calls.filter(x=>x.args.action==='connect').length,1);assert.equal(p.calls.slice(1).every(x=>x.args.action==='status'),true);assert.equal(p.waits.length,12);
  const connected=page('suno',(_,a)=>({ok:true,data:a.action==='connect'?{status:'connecting',enabled:true}:{status:'connected',connected:true}}));
  await connected.el('connect').onclick();assert.equal(connected.calls.length,2);assert.equal(connected.el('connection').textContent,'已连接');assert.match(connected.el('result').textContent,/已连接/);
});
await test('Suno leaving the page stops pending local status tracking',async()=>{
  const p=page('suno',()=>({ok:true,data:{status:'authorizing',enabled:true}}),{beforeWait:events=>events.pagehide()});
  await p.el('connect').onclick();assert.equal(p.calls.length,1);assert.equal(p.waits.length,1);
});
await test('Suno old raw Error strings never reach page text or masquerade as waiting',async()=>{
  const p=page('suno',()=>({ok:true,data:{enabled:true,status:'Error(message=Bearer synthetic-private-token https://service.test/?secret=x)'}}));
  await p.el('refresh').onclick();assert.equal(p.el('connection').textContent,'连接失败');assert.match(p.el('result').textContent,/Suno 连接失败/);
  assert.doesNotMatch(p.el('result').textContent,/synthetic-private|service.test|secret=x/);assert.equal(p.calls.length,1);
});
if(process.argv[2]){
  const directory=path.resolve(process.argv[2]);
  for(const kind of ['suno','kits'])await test(kind+' generated package wrappers, canonical hash and permissions agree',()=>{
    const filename=kind==='suno'?'orbis_suno_music':'orbis_kits_voice';
    const raw=fs.readFileSync(path.join(directory,filename+'.orbis-plugin.json'));
    const pkg=JSON.parse(raw),m=pkg.manifest;
    assert.equal(pkg.format,'orbis-plugin');assert.equal(pkg.version,1);
    assert.equal(m.name,filename);assert.equal(m.beforeResponse,undefined);assert.equal(m.events,undefined);
    assert.equal(m.tools.every(t=>t.humanOnly===true),true);
    assert.deepEqual(m.networkHosts,kind==='suno'?['api.suno.com','studio-api-prod.suno.com','suno.com']:['arpeggi.io']);
    assert.equal(m.permissions.includes('all'),false);assert.equal(m.permissions.includes('chat.send'),false);
    assert.equal(m.pageHtml.includes('/*__STYLE__*/'),false);assert.ok(Buffer.byteLength(m.pageHtml)<256*1024);
    const canonical=fs.readFileSync(path.join(directory,filename+'.manifest.canonical.json'),'utf8');
    assert.equal(JSON.stringify(m),canonical);
    const receipt=JSON.parse(fs.readFileSync(path.join(directory,'manifest.json'))).packages.find(x=>x.plugin===filename);
    assert.equal(crypto.createHash('sha256').update(canonical).digest('hex'),receipt.manifest_sha256);
    assert.equal(crypto.createHash('sha256').update(raw).digest('hex'),receipt.package_sha256);
    const f=fake();const loaded={};
    const require=name=>{if(!loaded[name]){const box={module:{exports:{}},orbis:f.api};vm.runInNewContext(m.modules[name],box,{timeout:2000});loaded[name]=box.module.exports;}return loaded[name];};
    const entry=m.tools.find(x=>x.name==='connection');
    const result=vm.runInNewContext('(function(args,orbis,require){'+entry.code+'})({},orbis,require)',{orbis:f.api,require},{timeout:2000});
    assert.equal(result.ok,true);
    const before=f.log.length;
    const primary=vm.runInNewContext('(function(args,orbis,require){'+m.code+'})({},orbis,require)',{orbis:f.api,require},{timeout:2000});
    assert.equal(primary.ok,true);assert.equal(f.log.length,before);
  });
}
console.log(JSON.stringify({passed,network:'fake host only',android:false,paid_requests:0}));
