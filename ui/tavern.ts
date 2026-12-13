// Data remains in its original container. Normalization is a view, not a destructive migration.
export type RecordData = Record<string, any>;
export type Kind = "card"|"book"|"regex"|"prompt"|"script"|"chat"|"other";
export type Asset = {id:string; title:string; kind:Kind; raw:any; active:boolean; trusted?:boolean};
export type Msg = {role:string; content:string; name?:string; thought?:string; raw?:RecordData};
export type Story = {id:string; title:string; members:string[]; memory:string; vars:RecordData; messages:Msg[]; header?:RecordData};
export const id = () => "n"+Date.now().toString(36)+Math.random().toString(36).slice(2,9);
export const clean = (s:any) => typeof s==="string" ? s : "";
export const list = (v:any):any[] => Array.isArray(v) ? v : v && typeof v==="object" ? Object.values(v) : [];
export const field = (a?:Asset) => a?.raw?.data?.name ? a.raw.data : a?.raw || {};
export function classify(raw:any, file:string):Asset {
  if(!raw || typeof raw!=="object")throw Error("只支持结构化文件");
  const d=raw.data?.name ? raw.data : raw;
  const kind:Kind = raw.spec?.startsWith?.("chara_card") || d.first_mes!=null || d.char_greeting!=null || d.char_name!=null || (d.name && d.description!=null) ? "card"
    : raw.entries ? "book" : raw.findRegex!=null ? "regex" : raw.prompts || raw.prompt_order || raw.temperature!=null ? "prompt"
    : raw.script || raw.content || raw.commands ? "script" : "other";
  const title=clean(d.name || d.char_name || d.scriptName || d.title) || file;
  return {id:id(),title,kind,raw,active:kind==="book"};
}
export function decode(text:string,file:string):Asset[] {
  let value:any;
  try{value=JSON.parse(text)}
  catch{
    try{value=text.trim().split(/\r?\n/).filter(Boolean).map(s=>JSON.parse(s))}
    catch{throw Error("无法识别 JSON 或 JSONL")}
  }
  const items=Array.isArray(value)?value:[value];
  if(items.some(x=>x?.mes!=null || (x?.role && x.content!=null))){
    return [{id:id(),kind:"chat",title:file,active:false,raw:items}];
  }
  return items.map(x=>classify(x,file));
}
export function fromLog(a:Asset,members:string[]):Story {
  const messages:Msg[]=[];
  let header:any;
  for(const row of a.raw){
    if(row.mes==null && !row.role){ header=row; continue }
    messages.push({role:row.role || (row.is_system?"system":row.is_user?"user":"assistant"),
      content:clean(row.mes ?? row.content),name:row.name,raw:row,thought:row.extra?.reasoning});
  }
  return {id:id(),title:a.title,header,members,messages,vars:header?.chat_metadata?.variables || {},memory:clean(header?.chat_metadata?.memory)};
}
export function jsonl(s:Story,user:string) {
  const head={user_name:user,character_name:s.title,...s.header,chat_metadata:{...s.header?.chat_metadata,variables:s.vars,memory:s.memory}};
  return [head,...s.messages.map(m=>({...m.raw,name:m.name || (m.role==="user"?user:s.title),is_user:m.role==="user",
    is_system:m.role==="system",mes:m.content,extra:{...m.raw?.extra,reasoning:m.thought}}))].map(x=>JSON.stringify(x)).join("\n");
}
const allowed=(key:string)=>key!=="__proto__" && key!=="prototype" && key!=="constructor";
function pathKeys(path:string){
  const keys=path.replace(/^\/|^stat_data[./]/,"").split(/[./]/).filter(Boolean);
  if(!keys.length || keys.length>20 || !keys.every(allowed))throw Error("非法变量路径");
  return keys;
}
function put(vars:RecordData,key:string,value:any,op="replace"){
  const keys=pathKeys(key);
  const last=keys.pop()!;
  let target=vars;
  for(const k of keys){
    if(!Object.hasOwn(target,k) || !target[k] || typeof target[k]!=="object")target[k]={};
    target=target[k];
  }
  if(op==="remove"){if(Array.isArray(target))target.splice(Number(last),1);else delete target[last]}
  else if(op==="delta")target[last]=Number(target[last]||0)+Number(value);
  else if(op==="add" && Array.isArray(target) && last==="-")target.push(value);
  else (target as RecordData)[last]=value;
}
export function applyMvu(text:string,vars:RecordData){
  let failed=0;
  text.replace(/<JSONPatch>([\s\S]*?)<\/JSONPatch>/gi,(_,body)=>{
    try{const ops=JSON.parse(body);if(!Array.isArray(ops))throw Error();
      for(const x of ops)if(["add","replace","remove","delta"].includes(x.op))put(vars,x.path,x.value,x.op);else failed++;
    }catch{failed++}
    return "";
  });
  text.replace(/_\.(set|add|delete)\(\s*['"]([^'"]+)['"]\s*(?:,\s*([^\n)]*))?\)/g,(_,op,k,v)=>{
    try{let val=v;
      if(v)try{val=JSON.parse("["+v.replace(/'/g,'"')+"]").pop()}catch{}
      put(vars,k,val,op==="delete"?"remove":op==="add"?"delta":"replace");
    }catch{failed++}
    return "";
  });
  return failed;
}
export function macros(text:string,env:RecordData,vars:RecordData){
  return clean(text).replace(/\{\{([^{}]+)\}\}/g,(full,inner:string)=>{
    const [cmd,k,...rest]=inner.trim().split("::");
    const name=cmd!.toLowerCase();
    if(Object.hasOwn(env,name))return String(env[name]??"");
    if(name==="getvar" && k && allowed(k))return String(pathKeys(k).reduce((o,x)=>o && Object.hasOwn(o,x)?o[x]:undefined,vars)??"");
    if(name==="setvar" && k){put(vars,k,rest.join("::"));return ""}
    if(name==="random" && k){const a=[k,...rest];return a[Math.floor(Math.random()*a.length)]}
    if(name==="date")return new Date().toLocaleDateString();
    if(name==="time")return new Date().toLocaleTimeString();
    if(name==="//" || name==="noop")return "";
    return full;
  });
}
export function commands(text:string,vars:RecordData,env:RecordData){
  let pipe="";
  for(const part of text.split(/\s*\|\s*/)){
    const [name,...args]=part.trim().split(/\s+/);
    const body=macros(args.join(" "),{...env,pipe},vars);
    if(name==="/setvar" || name==="/addvar"){
      const match=body.match(/^(?:key=)?(\S+)\s+(.*)$/);
      if(!match)throw Error("缺少变量名或值");
      put(vars,match[1],match[2],name==="/addvar"?"delta":"replace");
    }else if(name==="/getvar")pipe=macros("{{getvar::"+body+"}}",env,vars);
    else if(name==="/echo" || name==="/send" || name==="/pass")pipe=body;
    else throw Error("未支持的脚本命令 "+name);
  }
  return pipe;
}
export function replaceText(text:string,filters:any[],placement:number,side:"prompt"|"view"="prompt"){
  for(const f of filters){
    if(!f || f.disabled || !f.findRegex || (side==="prompt" && f.markdownOnly && !f.promptOnly) ||
      (side==="view" && f.promptOnly && !f.markdownOnly) || (f.placement?.length && !f.placement.includes(placement)))continue;
    const re=clean(f.findRegex);
    const parts=re.match(/^\/([\s\S]*)\/([gimsuy]*)$/);
    if(re.length>2000 || /\([^)]*[*+][^)]*\)[*+]/.test(re))continue;
    try{text=text.replace(new RegExp(parts?parts[1]:re,parts?parts[2]:"g"),clean(f.replaceString).replace(/\{\{match\}\}/gi,()=> "$&")).slice(0,500000)}catch{}
  }
  return text;
}
export function lore(books:any[],history:Msg[],budget=12000){
  let pool=list(books).flatMap(book=>list(book?.entries)).filter(x=>x && x.enabled!==false && !x.disable);
  const picked:any[]=[];
  let accumulated="";
  for(let pass=0;pass<3;pass++){
    const next=pool.filter(x=>{
      const src=(history.slice(-Math.max(1,x.scanDepth||4)).map(m=>m.content).join("\n")+"\n"+accumulated);
      const match=(s:string)=>s && (x.case_sensitive || x.caseSensitive ? src.includes(s) : src.toLowerCase().includes(String(s).toLowerCase()));
      const sec=list(x.secondary_keys || x.keysecondary);
      const tests=[sec.some(match),!sec.every(match),!sec.some(match),sec.every(match)];
      return (x.constant || (list(x.keys||x.key).some(match) && (!x.selective || !sec.length || tests[x.selectiveLogic||0]))) &&
        (!x.useProbability || Math.random()*100<(x.probability??100));
    });
    if(!next.length)break;
    for(const x of next.sort((a,b)=>(b.order??b.insertion_order??100)-(a.order??a.insertion_order??100))){
      if(clean(x.content).length<=budget){picked.push(x);budget-=clean(x.content).length;accumulated+="\n"+x.content}
    }
    pool=pool.filter(x=>!next.includes(x) && !x.excludeRecursion);
  }
  return picked;
}
export function prompt(story:Story,assets:Asset[],prefs:RecordData,actor?:Asset){
  const d=field(actor);
  const first=story.members.map(k=>assets.find(a=>a.id===k)).filter((a):a is Asset=>!!a);
  const preset=assets.find(a=>a.kind==="prompt" && a.active)?.raw || {};
  const filters=[...assets.filter(a=>a.kind==="regex" && a.active).map(a=>a.raw),...list(d.extensions?.regex_scripts)];
  const env={user:prefs.user||"我",char:actor?.title||"助手",scenario:d.scenario,personality:d.personality,
    persona:prefs.persona,description:d.description,lastmessage:story.messages.at(-1)?.content,lastmessageid:story.messages.length-1,
    group:first.map(x=>x.title).join(", "),original:prefs.system};
  const expand=(text:string)=>macros(text,env,story.vars);
  const history=story.messages.slice(-Math.max(1,prefs.depth||80)).map(m=>({role:m.role,
    content:(first.length>1 && m.name?m.name+": ":"")+replaceText(m.content,filters,m.role==="user"?1:2)}));
  const active=lore([d.character_book,...assets.filter(a=>a.kind==="book" && a.active).map(a=>a.raw)],history);
  const before=active.filter(x=>x.position===0 || x.position==="before_char");
  const depth=active.filter(x=>x.position===4 || x.extensions?.position===4);
  for(const x of depth)history.splice(Math.max(0,history.length-(x.depth??x.extensions?.depth??4)),0,{role:"system",content:expand(x.content)});
  const join=(a:any[])=>a.map(x=>x.content).join("\n");
  const pieces:RecordData={main:d.system_prompt || prefs.system,worldInfoBefore:join(before),personaDescription:prefs.persona,
    charDescription:d.description || d.char_persona,charPersonality:d.personality,scenario:d.scenario || d.world_scenario,
    worldInfoAfter:join(active.filter(x=>!before.includes(x)&&!depth.includes(x))),dialogueExamples:d.mes_example||d.example_dialogue,
    jailbreak:d.post_history_instructions};
  const order=list(preset.prompt_order).at(-1)?.order || [];
  const result:{role:string;content:string}[]=[];
  function add(content:string,role="system"){
    const value=expand(content);
    if(value.trim())result.push({role,content:value});
  }
  if(first.length>1)add("参与角色 "+env.group+"。请只扮演 "+env.char+"。\n"+first.filter(x=>x!==actor).map(x=>x.title+" "+clean(field(x).description)).join("\n"));
  if(story.memory)add("长期记忆\n"+story.memory);
  if(Object.keys(story.vars).length)add("当前状态\n"+JSON.stringify(story.vars));
  const slots=order.length?order:[...Object.keys(pieces).filter(x=>x!=="jailbreak"),"chatHistory","jailbreak"].map(identifier=>({identifier}));
  for(const slot of slots){
    if(slot.enabled===false)continue;
    if(slot.identifier==="chatHistory"){result.push(...history);continue}
    const p=list(preset.prompts).find(x=>x.identifier===slot.identifier);
    add(p?.content || pieces[slot.identifier],p?.role || "system");
  }
  if(!slots.some((x:any)=>x.identifier==="chatHistory" && x.enabled!==false)) result.push(...history);
  return {messages:result,temperature:preset.temperature??prefs.temp??0.8,top_p:preset.top_p??prefs.topP??0.95,
    max_tokens:preset.openai_max_tokens??prefs.max??2048,stream:true};
}
