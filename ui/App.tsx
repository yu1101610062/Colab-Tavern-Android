import {mount, signal, Text, View, Scroll, Image, host, colorScheme, setColorScheme} from "nsh";
import {Input, TextView} from "nsh/base";
import home from "./icons/home.svg";
import chat from "./icons/chat.svg";
import tavern from "./icons/tavern.svg";
import models from "./icons/models.svg";
import settings from "./icons/settings.svg";
import {type Asset, type Story, type RecordData as Data, type Msg, id, clean, list, field, decode, fromLog, jsonl, macros, commands, prompt, applyMvu, replaceText} from "./tavern";

const nav=["控制台","对话","酒馆","模型","设置"], icons=[home,chat,tavern,models,settings];
const types:Data={card:"角色",book:"世界书",prompt:"预设",regex:"正则",script:"脚本",other:"其他"};
const defaults:Data={api:true,lan:false,drive:false,port:8081,key:"",idle:30,user:"我",system:"你是一个乐于助人的助手。",persona:"",temp:0.8,topP:0.95,max:2048,depth:80,theme:"system",script:"ask"};
const phase:Data={off:"未启动",checking:"检查中",creating:"申请中",connecting:"连接中",waiting:"等待中",hardware:"硬件检测",transfer:"传输中",engine:"准备引擎",loading:"载入中",ready:"就绪",stopping:"释放中",unconfirmed:"待核验",failed:"失败",complete:"完成"};
const tab=signal(0), status=signal<Data>({phase:"off"}), pref=signal<Data>(defaults), me=signal(""), catalog=signal<Data>({});
const tip=signal(""), doze=signal(false), busy=signal(""), info=signal(""), selected=signal("iq4_xs");
const books=signal<Asset[]>([]), stories=signal<Story[]>([]), group=signal<string[]>([]), storyId=signal("");
const edit=signal(""), fieldText=signal(""), fieldTitle=signal(""), draft=signal(""), folded=signal(-1);
const stream=signal(""), reason=signal(""), runId=signal(""), speaker=signal(""), waiting=signal("");
const dark=()=>colorScheme()==="dark";
const bg=()=>pref().theme==="oled"?"#000000":dark()?"#101718":"#F3F6F5";
const paper=()=>dark()?"#192426":"#ffffff";
const ink=()=>dark()?"#eaf6f4":"#152f30";
const soft=()=>dark()?"#a0b6b5":"#607775";
const teal=()=>dark()?"#61dbc7":"#08786b";
const mist=()=>dark()?"#223e3b":"#e3f3ef";
const gib=(v:number)=>v==null?"—":(v/1073741824).toFixed(1);
const total=(p:string)=>list(catalog()[p]?.files).reduce((s,x)=>s+Number(x.size),0);
const current=()=>stories().find(s=>s.id===storyId());
const active=()=>status().phase!=="off" || status().pending;
const drafts:Record<string,string>={};
let committed:Data=defaults;
function navigate(i:number){
  if(tab()===4 && i!==4){
    pref.set(committed);
    setColorScheme(committed.theme==="oled"?"dark":committed.theme);
  }
  tab.set(i);tip.set("");
}
function leave(){
  if(waiting()){waiting.set("");return}
  if(edit()){edit.set("");return}
  if(storyId()){
    if(runId()){tip.set("请先停止生成");return}
    drafts[storyId()]=draft();
    storyId.set("");return;
  }
  if(tab()!==0){navigate(0);return}
  call("background").catch(error);
}
const card=(key?:string)=>books().find(a=>a.id===key);
const envFor=(a?:Asset)=>({user:pref().user,char:a?.title||"助手"});
const error=(e:any)=>tip.set(clean(e?.message) || String(e));
let act=()=>{};
function ask(text:string,fn:()=>void){act=fn;waiting.set(text)}
async function call(op:string,arg:Data={}):Promise<Data>{
  if(!host.available())throw Error("请在 Android 宿主中运行");
  return JSON.parse(await host.call("tavern",JSON.stringify({op,...arg}),{timeout:0}) as string);
}
async function task(name:string,fn:()=>Promise<void>){
  if(busy())return;
  tip.set("");busy.set(name);
  try{await fn()}catch(e){error(e)}finally{busy.set("")}
}
function apply(d:Data){
  status.set(d.state);
  me.set(d.profile.email || "");
  catalog.set(d.catalog);
  doze.set(d.doze==="added");
  const value={...defaults,...d.config};
  committed=value;pref.set(value);
  setColorScheme(value.theme==="oled"?"dark":value.theme);
}
let saved=Promise.resolve();
function save(name:string,value:any){
  const text=JSON.stringify(value);
  saved=saved.then(async()=>{await call("write",{name,text})}).catch(error);
}
function update(s:Story){
  stories.set([s,...stories().filter(t=>t.id!==s.id)]);
  save("stories",stories());
}
function persist(items:Asset[]){books.set(items);save("assets",items)}
function receive(data:Data){
  try{
    const add=decode(data.text,data.name);
    const library=add.filter(x=>x.kind!=="chat");
    if(library.length)persist([...library,...books()]);
    for(const entry of add.filter(x=>x.kind==="chat"))update(fromLog(entry,group()));
    tip.set("已导入 "+add.length+" 项 · "+data.name);
  }catch(e){error(e)}
}
function init(){
  if(!host.available())return;
  host.on("back",leave);
  host.on("state",d=>status.set(JSON.parse(d as string)));
  host.on("warning",d=>tip.set(JSON.parse(d as string).text));
  host.on("import",d=>receive(JSON.parse(d as string)));
  host.on("variables",d=>{
    const result=JSON.parse(d as string);
    const s=stories().find(x=>x.id===result.id);
    if(s)update({...s,vars:result.vars});
  });
  host.on("chunk",d=>{
    const item=JSON.parse(d as string);
    if(item.requestId!==runId())return;
    const delta=item.choices?.[0]?.delta;
    if(delta?.content)stream.set(stream()+delta.content);
    if(delta?.reasoning_content)reason.set(reason()+delta.reasoning_content);
    bottom();
  });
  task("读取本机数据",async()=>{
    apply(await call("init"));
    books.set(JSON.parse((await call("read",{name:"assets"})).text||"[]"));
    stories.set(JSON.parse((await call("read",{name:"stories"})).text||"[]"));
  });
}

function title(t:string){return <Text class="text-lg font-semibold" style={{color:ink()}}>{t}</Text>}
function body(t:string){return <Text class="text-[15px] leading-[23px]" style={{color:ink()}}>{t}</Text>}
function note(t:string){return <Text class="text-[13px] leading-[20px]" style={{color:soft()}}>{t}</Text>}
function button(label:string,fn:()=>void,kind="soft"){
  return <View role="button" class="rounded-xl px-4 py-3 justify-center items-center active:opacity-70" style={{backgroundColor:kind==="primary"?"#08786b":kind==="danger"?"#b84332":mist()}} onPress={fn}>
    <Text class="font-semibold text-[14px]" style={{color:kind==="soft"?teal():"#ffffff"}}>{label}</Text>
  </View>
}
function link(t:string,fn:()=>void){return <View role="button" class="py-2 px-1 active:opacity-60" onPress={fn}><Text class="text-sm font-semibold" style={{color:teal()}}>{t}</Text></View>}
function tile(label:string,value:string){return <View class="flex-1 gap-1">
  <Text class="text-[12px] text-[#a1c2be]">{label}</Text><Text class="text-base text-white font-semibold">{value}</Text>
</View>}
function change(k:string,v:any){pref.set({...pref(),[k]:v})}
function toggle(label:string,k:string){
  return <View class="flex-row items-center justify-between gap-3 py-1">
    {body(label)}<View role="button" class="w-[50px] h-[32px] rounded-full flex-row items-center px-1 active:opacity-70"
      style={{backgroundColor:pref()[k]?"#08786b":"#a0b3b1",justifyContent:pref()[k]?"flex-end":"flex-start"}}
      onPress={()=>change(k,!pref()[k])}>
      <View class="rounded-full bg-white w-6 h-6"/>
    </View>
  </View>
}
function login(){task("等待 Google 授权",async()=>apply(await call("login")))}
function help(balance=false){call("help",{balance}).catch(error)}
function launch(mode:string,preset:string){
  if(!me()){tip.set("请先在设置中连接自己的 Google 账号");return}
  if(active()){tip.set("请先释放当前实例");return}
  const msg=mode==="stage"?"申请高内存 CPU，把缺失分片上传到自己的云盘。最多需要 "+gib(total(preset))+" GiB。":"申请 G4，加载 IQ4_XS。模型共 "+gib(total(preset))+" GiB。";
  ask(msg+" 运行期间可能消耗 Colab 计算单元，确认继续？",()=>{
    tab.set(0);
    task("授权并准备任务",async()=>{await call("start",{mode,preset,drive:pref().drive})});
  });
}
function stop(){
  ask("停止推理、断开客户端并释放云端实例？",()=>call("stop").catch(error))
}
function progressItem(p:any,idx:number){
  const frac=Math.max(0,Math.min(1,(p.upload||p.download)/p.total));
  return <View class="gap-1">
    {note("文件 "+(idx+1)+(p.upload?"  上传 ":"  下载 ")+gib(p.upload||p.download)+" / "+gib(p.total)+" GiB")}
    <View class="rounded-full h-[5px]" style={{backgroundColor:mist()}}><View class="h-[5px] rounded-full bg-[#28b39e]" style={{width:(frac*100+"%") as any}}/></View>
  </View>
}
function Dashboard(){
  const s=status(), hw=s.hw||{}, plan=s.plan, on=active();
  const duration=s.started?Math.max(0,Math.floor((Date.now()-s.started)/60000)):0;
  return <View class="gap-4">
    <View class="bg-[#103f40] rounded-[24px] p-5 gap-5">
      <View class="flex-row items-center justify-between">
        <View class="flex-row gap-2 items-center">
          <View class="w-[9px] h-[9px] rounded-full" style={{backgroundColor:s.phase==="ready"?"#64edc8":on?"#ffbf78":"#9bb6b6"}}/>
          <Text class="text-[14px] text-white">{phase[s.phase] || s.phase}</Text>
        </View>
        <Text class="text-[12px] text-[#a8cec8]">{on?duration+" 分钟":"COLAB   /   G4"}</Text>
      </View>
      <View class="gap-1">
        <Text class="text-[26px] text-white font-semibold">{hw.gpu==="CPU"?"云盘预存":"GLM-Steam 320B"}</Text>
        <Text class="text-[13px] text-[#a8cec8]">{hw.gpu || "IQ4_XS   ·   64K 上下文   ·   单路推理"}</Text>
      </View>
      <View class="h-px bg-[#386361]"/>
      <View class="flex-row">
        {tile("显存占用",hw.vram?gib(hw.gpuUsed)+" / "+Math.round(hw.vram/1073741824):"—")}
        {tile("可用内存",hw.ram?gib(hw.avail)+" GiB":"—")}
        {tile("可用磁盘",hw.diskFree?gib(hw.diskFree)+" GiB":"—")}
      </View>
      {on?button(s.phase==="unconfirmed"?"再次核验并释放":"停止并释放",s.phase==="unconfirmed"?()=>call("recover").catch(error):stop,"danger"):
        <View class="rounded-xl bg-[#79edd2] items-center py-[14px] active:opacity-70" role="button" onPress={()=>me()?launch("serve","iq4_xs"):login()}>
          <Text class="text-[#0e3b3a] font-semibold text-[16px]">{me()?"启动 G4 推理":"连接 Google 账号"}</Text>
        </View>}
    </View>
    {s.message?<View class="p-4 rounded-2xl gap-2" style={{backgroundColor:paper()}}>
      {body(s.message)}
      {s.idleLeft>=0?note("空闲倒计时 "+Math.ceil(s.idleLeft/60)+" 分钟"):null}
      {plan?note("布局 "+plan.layout+"   ·   内存盘 "+gib(plan.shm)+" GiB   ·   磁盘 "+gib(plan.diskBytes)+" GiB"):null}
      {list(s.progress).map(progressItem)}
    </View>:null}
    {!me()?<View class="rounded-2xl p-4 gap-2" style={{backgroundColor:paper()}}>
      {title("首次使用")}{note("请先为自己的签名配置 Google Cloud 项目。登录只检查授权，启动实例时会单独确认。")}
      <View class="flex-row gap-4">{link("查看配置教程  ↗",()=>help())}{link("离线体验酒馆",()=>tab.set(2))}</View>
    </View>:null}
    <View class="rounded-2xl p-4 gap-3" style={{backgroundColor:paper()}}>
      <View class="flex-row items-center justify-between">{title("运行服务")}{link("配置",()=>tab.set(4))}</View>
      {body((s.portOpen?"监听中":"未监听")+"   ·   "+(pref().lan?"0.0.0.0":"127.0.0.1")+":"+pref().port)}
      {note((pref().drive?"优先使用云盘缓存":"从 Hugging Face 拉取")+"   /   "+(Number(pref().idle)?"空闲 "+pref().idle+" 分钟后释放":"已停用计时释放"))}
      <View class="flex-row gap-4">{link("查看计算单元  ↗",()=>help(true))}{link("检查硬件资格",()=>task("查询资格",async()=>{
        const rows=(await call("specs")).items;
        tip.set(rows.map((x:any)=>x.accelerator || x.variant+" "+x.shape).join(" / ") || "没有可用资格");
      }))}</View>
    </View>
    <View class="gap-2 px-1">{title("运行日志")}{list(s.logs).length?list(s.logs).reverse().map(l=>note(l)):note("尚无云端日志。只有手动启动才会申请实例。")}</View>
  </View>
}

function Models(){
  const p=selected();
  return <View class="gap-4">
    {note("预存使用高内存 CPU。当前只有 IQ4_XS 可在控制台启动，其他规格只支持云盘预存。")}
    <View class="p-2 rounded-2xl gap-1" style={{backgroundColor:paper()}}>
      {Object.keys(catalog()).map(k=><View role="button" onPress={()=>{selected.set(k);info.set("")}} class="px-3 py-4 rounded-xl flex-row items-center justify-between" style={{backgroundColor:p===k?mist():paper()}}>
        <Text class="font-semibold text-base" style={{color:p===k?teal():ink()}}>{k.toUpperCase()}</Text>
        {note(gib(total(k))+" GiB  ·  "+list(catalog()[k].files).length+" 文件")}
      </View>)}
    </View>
    <View class="rounded-2xl p-4 gap-3" style={{backgroundColor:paper()}}>
      {title("Google Drive")}{note("只访问本应用创建或你在 Google 选择器中选中的文件。为避免重复上传，预存只复用目标目录内的完整文件。")}
      {info()?body(info()):null}
      <View class="flex-row justify-between">{[false,true].map(pick=>link(pick?"选择已有分片":"检查可用缓存",()=>task("读取云盘",async()=>{
        const d=await call("drive",{preset:p,pick});
        info.set(p.toUpperCase()+"  匹配 "+d.count+" 个文件"+(d.free<0?"":"  ·  剩余 "+gib(d.free)+" GiB"));
      })))}</View>
      {button("预存 "+p.toUpperCase(),()=>launch("stage",p),"primary")}
    </View>
  </View>
}
function property(label:string,k:string,multi=false,masked=false){
  return <View class="gap-1">
    {note(label)}
    <Input class="rounded-xl px-3 text-[15px]" style={{backgroundColor:bg(),color:ink(),height:multi?98:44}} multiline={multi} masked={masked} autoCapitalize="none" autoCorrect={false}
      defaultValue={String(pref()[k]??"")} onChange={e=>change(k,e.value)}/>
  </View>
}
function configure(){
  const value={...pref()};
  for(const k of ["idle","port","temp","topP","max","depth"]){
    if(String(value[k]).trim()==="" || !Number.isFinite(Number(value[k]))){tip.set("请填写有效数字");return}
    value[k]=Number(value[k]);
  }
  if(!["idle","port","max","depth"].every(k=>Number.isInteger(value[k])) || value.max<1 || value.max>65536 ||
    value.temp<0 || value.temp>3 || value.topP<0 || value.topP>1 || value.depth<1 || value.depth>500){
    tip.set("请检查采样参数、端口和计时");return
  }
  function commit(){task("保存设置",async()=>{apply(await call("config",{value}));tip.set("设置已保存")})}
  if(value.lan && value.api)ask(value.key?"局域网使用明文 HTTP，只在可信网络启用。确定保存？":"未设密钥，能连到手机的其他人都能使用你的算力。确定开放？",commit);
  else commit();
}
function Settings(){
  return <View class="gap-4">
    <View class="rounded-2xl p-4 gap-3" style={{backgroundColor:paper()}}>
      {note("设置修改后请滑到底部保存。离开本页会放弃未保存的修改。")}
      {title("Google 授权")}{body(me()||"尚未连接")}{link("自行配置项目与签名  ↗",()=>help())}
      <View class="flex-row gap-4">{button(me()?"重新连接":"连接 Google",login)}
        {me()?link("撤销授权",()=>ask("撤销此应用的 Google 授权？本地记录会保留。",()=>task("撤销授权",async()=>apply(await call("logout"))))):null}</View>
    </View>
    <View class="rounded-2xl p-4 gap-3" style={{backgroundColor:paper()}}>
      {title("算力与接口")}
      {toggle("推理时优先从云盘加载","drive")}
      {property("空闲释放（分钟，0 关闭，最多 1440）","idle")}
      {note("应用退出界面后服务仍会运行。云端连续 180 秒未收到心跳会尝试释放。")}
      {toggle("提供 OpenAI 兼容接口","api")}{toggle("允许局域网访问","lan")}
      {property("端口（1024 至 65535）","port")}{property("Bearer 密钥（可留空）","key",false,true)}
      {note("留空时任何能连接端口的客户端都能调用推理。改动接口设置会中断当前外部连接。")}
    </View>
    <View class="rounded-2xl p-4 gap-3" style={{backgroundColor:paper()}}>
      {title("对话与采样")}{property("你的名字","user")}{property("用户人设","persona",true)}
      {property("系统提示词","system",true)}{property("温度（0 至 3）","temp")}{property("Top P（0 至 1）","topP")}
      {property("最大输出 token 数","max")}{property("最近消息条数（1 至 500）","depth")}
      {title("交互卡脚本")}
      <View class="flex-row gap-4">{[["ask","逐卡授权"],["deny","禁用"],["allow","全部允许"]].map(([key,label])=>
        link((pref().script===key?"✓ ":"")+label,()=>key==="allow"?ask("仅在隔离页面中运行。脚本能读取当前对话，确定全部允许？",()=>change("script",key)):change("script",key)))}</View>
      {title("外观")}
      <View class="flex-row gap-3">{[["system","系统"],["light","浅色"],["dark","深色"],["oled","纯黑"]].map(([key,label])=>
        link((pref().theme===key?"✓ ":"")+label,()=>{change("theme",key);setColorScheme(key==="oled"?"dark":key as any)}))}</View>
    </View>
    {button("保存设置",configure,"primary")}
    <View class="rounded-2xl p-4 gap-2" style={{backgroundColor:paper()}}>
      {title("后台运行")}{note("可选 root 功能只变更本应用的 Doze 白名单。系统仍可能结束进程。")}
      {link(doze()?"恢复原有 Doze 设置":"申请 root 并加入白名单",()=>ask("将请求 root，仅修改本应用的 Doze 豁免，是否继续？",()=>task("等待 root",async()=>apply(await call("doze",{enable:!doze()})))))}
      {link("清除本机数据",()=>ask("删除全部本机对话、素材和设置？云盘文件和 Google 端授权保留。",()=>call("clear").catch(error)))}
    </View>
  </View>
}
function editor(label:string,value:string,fn:(text:string)=>void){
  fieldTitle.set(label);fieldText.set(value);
  edit.set("text");
  finishEdit=()=>{try{fn(fieldText());edit.set("")}catch(e){error(e)}};
}
let finishEdit=()=>{};
function editView(){
  return <View class="flex-1 p-4 gap-3">
    {title(fieldTitle())}
    <Input class="flex-1 p-3 rounded-xl text-[15px]" style={{backgroundColor:paper(),color:ink()}} multiline={true} defaultValue={fieldText()} onChange={e=>fieldText.set(e.value)}/>
    <View class="flex-row justify-between">{button("取消",()=>edit.set(""))}{button("保存",()=>finishEdit(),"primary")}</View>
  </View>
}
function openStory(s:Story){
  draft.set(drafts[s.id]||"");folded.set(-1);
  storyId.set(s.id);speaker.set(s.members[0]||"");bottom();
}
function create(members:string[],index=0){
  const actor=card(members[0]), d=field(actor);
  const s:Story={id:id(),title:members.map(k=>card(k)?.title).join("、")||"新对话",members,memory:"",vars:{},messages:[]};
  const greeting=[d.first_mes||d.char_greeting,...list(d.alternate_greetings)][index];
  if(greeting)s.messages.push({role:"assistant",name:actor?.title,content:macros(greeting,envFor(actor),s.vars)});
  update(s);openStory(s);
}
function allChats(roleplay:boolean){
  const items=stories().filter(s=>!!s.members.length===roleplay);
  return <View class="gap-3">
    {title(roleplay?"酒馆记录":"最近对话")}
    {!items.length?note(roleplay?"选中一个或多个角色来开始故事。":"还没有记录，可以先创建一段对话。"):null}
    {items.map(s=><View class="p-4 gap-1 rounded-2xl" style={{backgroundColor:paper()}}>
      <View role="button" class="gap-2" onPress={()=>openStory(s)}>
        {body(s.title)}{note((s.messages.at(-1)?.content||"空白对话").slice(0,68))}
      </View>
      <View class="flex-row gap-4">
        {link("改名",()=>editor("对话名称",s.title,t=>update({...s,title:t})))}
        {link("导出 JSONL",()=>call("export",{name:"story.jsonl",text:jsonl(s,pref().user)}).catch(error))}
        {link("删除",()=>ask("删除本机的这段记录？",()=>{stories.set(stories().filter(x=>x.id!==s.id));save("stories",stories())}))}
      </View>
    </View>)}
  </View>
}
function libraryItem(a:Asset){
  const d=field(a);
  const choose=group().includes(a.id);
  const cardType=a.kind==="card";
  return <View class="p-4 gap-2 rounded-2xl" style={{backgroundColor:paper()}}>
    <View class="flex-row items-center justify-between">
      <View class="flex-1 gap-1">{body(a.title)}{note(types[a.kind]||"数据")}</View>
      {cardType?button(choose?"已选":"选择",()=>group.set(choose?group().filter(k=>k!==a.id):[...group(),a.id]),choose?"primary":"soft"):
        ["prompt","book","regex"].includes(a.kind)?button(a.active?"已启用":"启用",()=>{
          persist(books().map(x=>x===a?{...x,active:!a.active}:a.kind==="prompt" && x.kind==="prompt"?{...x,active:false}:x));
        },a.active?"primary":"soft"):null}
    </View>
    {cardType?note(clean(d.description||d.char_persona||d.first_mes).slice(0,100)):null}
    {cardType && choose && list(d.alternate_greetings).length?<View class="flex-row flex-wrap gap-3">{list(d.alternate_greetings).map((x,i)=>link("开场 "+(i+2),()=>create([a.id],i+1)))}</View>:null}
    <View class="flex-row flex-wrap gap-3">
      {link("编辑",()=>editor("编辑 JSON",JSON.stringify(a.raw,null,2),t=>{
        const parsed=decode(t,a.title);
        if(parsed.length!==1 || parsed[0].kind==="chat")throw Error("需要单个素材");
        persist(books().map(x=>x===a?{...parsed[0],id:a.id,active:a.active,trusted:false}:x));
      }))}
      {link("导出",()=>call("export",{name:a.kind+".json",text:JSON.stringify(a.raw,null,2)}).catch(error))}
      {cardType?link(a.trusted?"撤回脚本":"信任脚本",()=>{
        const f=()=>persist(books().map(x=>x===a?{...a,trusted:!a.trusted}:x));
        if(a.trusted)f();else ask("允许此卡的交互脚本读取当前对话？仅信任已检查的内容。",f);
      }):null}
      {link("删除",()=>ask("删除此素材？已经创建的对话会保留。",()=>{persist(books().filter(x=>x!==a));group.set(group().filter(k=>k!==a.id))}))}
    </View>
  </View>
}
function Library(){
  return <View class="gap-4">
    <View class="p-4 gap-3 rounded-2xl" style={{backgroundColor:paper()}}>
      {title("角色与素材")}{note("导入角色卡、世界书、正则、预设或 JSONL。导入聊天记录前可先选中角色。")}
      <View class="flex-row gap-3">
        {button("导入文件",()=>call("open").catch(error),"primary")}
        {button("新建角色",()=>editor("编辑角色 JSON",JSON.stringify({name:"新角色",description:"",first_mes:"你好，{{user}}。",scenario:""},null,2),t=>{
          const data=decode(t,"角色");if(data[0]?.kind!=="card")throw Error("需要角色卡");persist([...data,...books()]);
        }))}
      </View>
    </View>
    {group().length?button(group().length===1?"开始角色对话":"发起群聊 · "+group().length+" 人",()=>create(group()),"primary"):null}
    {allChats(true)}
    {books().map(libraryItem)}
  </View>
}

let scroller:any;
function bottom(){setTimeout(()=>scroller?.scrollToEnd({animated:false}),60)}
async function generate(s:Story,again=false){
  if(runId())return;
  let text=draft().trim();
  if(!again && !text)return;
  const actor=card(speaker());
  const vars=JSON.parse(JSON.stringify(s.vars));
  const conversation=[...s.messages];
  try{
    if(!again && s.members.length && text.startsWith("/")){
      text=commands(text,vars,envFor(actor));
      if(!text){update({...s,vars});draft.set("");tip.set("已更新会话变量");return}
    }
    if(status().phase!=="ready"){tip.set("请先回到控制台手动启动 G4，本次打开应用期间会保留草稿。");return}
    if(!again)conversation.push({role:"user",content:text,name:pref().user});
    else if(conversation.at(-1)?.role==="assistant")conversation.pop();
    const request:Story={...s,title:(!s.members.length && !s.messages.length)?text.slice(0,24):s.title,vars,messages:conversation};
    const body=prompt(request,s.members.length?books():[],pref(),actor);
    if(again && s.messages.at(-1)?.role==="assistant")update({...s,id:id(),title:s.title+" · 上一版"});
    update(request);drafts[s.id]="";draft.set("");tip.set("");
    const rid=id();
    runId.set(rid);stream.set("");reason.set("");bottom();
    try{await call("generate",{id:rid,body})}
    finally{
      const output=stream(),thought=reason();
      if(output || thought){
        if(s.members.length && applyMvu(output,vars))tip.set("部分变量更新未识别，原文已保留");
        update({...request,messages:[...conversation,{role:"assistant",name:actor?.title||"助手",content:output,thought}]});
      }
      runId.set("");stream.set("");reason.set("");bottom();
    }
  }catch(e){error(e)}
}
function panel(s:Story,m:Msg){
  const actor=card(s.members.find(k=>card(k)?.title===m.name)||speaker());
  const html=m.content.match(/```(?:html|HTML)\s*([\s\S]*?)```/)?.[1] || m.content;
  const show=(scripts:boolean)=>call("card",{data:{html,scripts,id:s.id,vars:s.vars,...envFor(actor),
    messages:s.messages.slice(-30).map((x,i)=>({message_id:i,role:x.role,message:x.content,mes:x.content,name:x.name}))}}).catch(error);
  if(pref().script==="ask" && !actor?.trusted){
    ask("允许本次 HTML 脚本读取最近 30 条消息和会话变量？若不信任，请取消并改用禁用模式。",()=>show(true))
  }else show(pref().script!=="deny")
}
function renderMessage(m:Msg,i:number,s:Story){
  const mine=m.role==="user";
  const a=card(s.members.find(k=>card(k)?.title===m.name));
  const filters=s.members.length?[...books().filter(x=>x.active&&x.kind==="regex").map(x=>x.raw),...list(field(a).extensions?.regex_scripts)]:[];
  const rendered=replaceText(m.content,filters,mine?1:2,"view");
  return <View class="rounded-2xl p-4 gap-2" style={{backgroundColor:mine?mist():paper()}}>
    {note((m.name||m.role)+"   /   "+(i+1))}
    {m.thought?link(folded()===i?"收起思考":"展开思考",()=>folded.set(folded()===i?-1:i)):null}
    {m.thought && folded()===i?note(m.thought):null}
    <TextView markdown={rendered} options={{html:false}}/>
    {!runId()?<View class="flex-row flex-wrap gap-3">
      {link("编辑",()=>editor("编辑原文",m.content,t=>update({...s,messages:s.messages.map(x=>x===m?{...m,content:t}:x)})))}
      {link("分支",()=>{const branch={...s,id:id(),title:s.title+" · 分支",messages:s.messages.slice(0,i+1)};update(branch);openStory(branch)})}
      {link("删除",()=>ask("删除本条消息？",()=>update({...s,messages:s.messages.filter(x=>x!==m)})))}
      {s.members.length && /<\w+|```html/i.test(rendered)?link("交互页面",()=>panel(s,{...m,content:rendered})):null}
    </View>:null}
  </View>
}
function thread(){
  const s=current()!;
  return <View class="flex-1 gap-2 px-4 pb-2">
    <View class="flex-row items-center gap-2">
      {link("‹ 返回",leave)}
      <View class="flex-1">{body(s.title.slice(0,16))}</View>
      {!runId()?link("记忆",()=>editor("长期记忆",s.memory,t=>update({...s,memory:t}))):null}
      {!runId()?link("变量",()=>editor("会话变量 JSON",JSON.stringify(s.vars,null,2),t=>{
        const next=JSON.parse(t);if(!next || Array.isArray(next)||typeof next!=="object")throw Error("需要 JSON 对象");
        update({...s,vars:next});
      })):null}
    </View>
    {s.members.length>1?<View class="flex-row flex-wrap gap-3">{s.members.map(k=>link((k===speaker()?"✓ ":"")+(card(k)?.title||"已移除"),()=>speaker.set(k)))}</View>:null}
    {s.members.length && books().some(x=>x.kind==="script")?<View class="flex-row flex-wrap gap-3">{books().filter(x=>x.kind==="script").map(x=>link("填入 "+x.title.slice(0,10),()=>{const cmd=clean(x.raw.script||x.raw.content||x.raw.commands);if(cmd.startsWith("/"))draft.set(cmd);else tip.set("仅能填入斜杠文本命令")}))}</View>:null}
    <Scroll class="flex-1" ref={ref=>{scroller=ref}}>
      <View class="gap-3 py-2">
        {s.messages.length?s.messages.map((m,i)=>renderMessage(m,i,s)):note("写下第一条消息。推理需要先在控制台手动启动。")}
        {runId()?<View class="rounded-2xl p-4 gap-2" style={{backgroundColor:paper()}}>
          {note(reason()?"正在思考 · "+reason().length+" 字":"正在生成")}
          <TextView markdown={stream()} options={{streaming:true,html:false}}/>
        </View>:null}
      </View>
    </Scroll>
    <View class="flex-row items-center justify-between gap-2">
      {s.messages.length && !runId()?link("重试",()=>generate(s,true)):null}
      <Input class="flex-1 h-[60px] rounded-xl px-3 text-base" style={{backgroundColor:paper(),color:ink()}} value={draft()} multiline={true} placeholder="输入消息" onChange={e=>draft.set(e.value)}/>
      {runId()?button("停止",()=>call("cancel",{id:runId()}).catch(error),"danger"):button("发送",()=>generate(s),"primary")}
    </View>
  </View>
}
function page(){
  if(edit())return editView();
  if(current())return thread();
  return <View class="flex-1">
    <View class="px-5 pt-4 pb-3 flex-row justify-between items-center">
      <Text class="text-[25px] font-semibold" style={{color:ink()}}>{nav[tab()]}</Text>
      <View class="flex-row items-center gap-2">
        <View class="rounded-lg bg-[#107969] p-1"><Image src={tavern} class="w-4 h-4" style={{tintColor:"#ffffff"}}/></View>
        <Text class="font-semibold text-[15px]" style={{color:teal()}}>Colab Tavern</Text>
      </View>
    </View>
    <Scroll class="flex-1">
      <View class="px-[18px] pt-2 pb-6 gap-4">
        {tab()===0?Dashboard():tab()===1?<View class="gap-5">{button("＋  新建对话",()=>create([]),"primary")}{allChats(false)}</View>:tab()===2?Library():tab()===3?Models():Settings()}
      </View>
    </Scroll>
    <View class="flex-row px-2 pt-[9px] pb-[10px]" style={{backgroundColor:paper()}}>
      {nav.map((label,i)=><View class="flex-1 items-center gap-1" role="button" onPress={()=>navigate(i)}>
        <View class="px-4 py-1 rounded-full" style={{backgroundColor:tab()===i?mist():paper()}}>
          <Image src={icons[i]} class="w-[23px] h-[23px]" style={{tintColor:tab()===i?teal():soft()}}/>
        </View>
        <Text class="text-xs font-semibold" style={{color:tab()===i?teal():soft()}}>{label}</Text>
      </View>)}
    </View>
  </View>
}
function App(){
  init();
  return <View class="flex-1 pt-[env(safe-area-inset-top)] pb-[env(safe-area-inset-bottom)] pl-[env(safe-area-inset-left)] pr-[env(safe-area-inset-right)]" style={{backgroundColor:bg()}}>
    {waiting()?<View class="flex-1 px-6 gap-5 justify-center">{title("请确认")}{body(waiting())}
      <View class="flex-row gap-3">{button("取消",()=>waiting.set(""))}{button("确认",()=>{waiting.set("");act()},"primary")}</View>
    </View>:null}
    {busy()||tip()?<View role="button" class="p-3 mx-4 rounded-xl bg-[#ffe8c8]" onPress={()=>tip.set("")}>
      <Text class="text-sm text-[#784d21]">{busy()||tip()}</Text>
    </View>:null}
    {!waiting()?page():null}
  </View>
}
mount(App);
