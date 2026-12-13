import {expect, open, test} from "nsh/test";
import {decode, macros, field, commands, fromLog, jsonl, applyMvu, lore, prompt, replaceText} from "./tavern";

test("offline and unauthenticated by default", async()=>{
  const app=await open("./App.tsx");
  expect(app.texts()).toContain("连接 Google 账号");
  await app.press("离线体验酒馆");
  expect(app.texts()).toContain("导入文件");
  await app.press("新建角色");
  await app.press("保存");
  await app.press("选择");
  await app.press("开始角色对话");
  expect(app.texts()).toContain("新角色   /   1");
});
test("manual launch and dashboard events",async()=>{
  const operations:string[]=[];
  const app=await open("./App.tsx",{host:{handlers:{tavern:(msg:unknown)=>{
    const op=JSON.parse(String(msg)).op;operations.push(op);
    return JSON.stringify(op==="init"?{config:{},profile:{email:"local@example.invalid"},catalog:{},state:{phase:"off"}}:{});
  }}}});
  expect(app.texts()).toContain("启动 G4 推理");
  await app.press("启动 G4 推理");
  await app.press("取消");
  expect(operations.includes("start")).toBe(false);
  await app.press("启动 G4 推理");
  await app.press("确认");
  expect(operations.filter(x=>x==="start").length).toBe(1);
  await app.host.send("state",JSON.stringify({phase:"ready",message:"已连接",portOpen:true}));
  expect(app.texts()).toContain("停止并释放");
  expect(app.texts()).toContain("已连接");
});
test("card wrappers, ST and JSONL extensions survive",()=>{
  const raw={spec:"chara_card_v3",data:{name:"Muse",first_mes:"Hello {{user}}",extensions:{future:1}}};
  const a=decode(JSON.stringify(raw),"c.json")[0];
  expect(field(a).extensions.future).toBe(1);
  expect(macros(field(a).first_mes,{user:"Lin"},{})).toBe("Hello Lin");
  const log=decode('{"chat_metadata":{"x":42}}\n{"is_user":true,"mes":"hi","extra":{"t":2}}',"c.jsonl")[0];
  const rows=jsonl(fromLog(log,[a.id]),"Lin").split("\n").map(s=>JSON.parse(s));
  expect(rows[0].chat_metadata.x).toBe(42);
  expect(rows[1].extra.t).toBe(2);
});
test("recursive world info, prompt order and regex placement",()=>{
  const book={entries:[{keys:["雪"],content:"winter"},{key:["winter"],content:"ice"}]};
  const messages=[{role:"user",content:"雪"}];
  expect(lore([book],messages).length).toBe(2);
  const assets=decode(JSON.stringify([book,{prompts:[{identifier:"p",content:"S"}],prompt_order:[{order:[
    {identifier:"p"},{identifier:"worldInfoAfter"},{identifier:"chatHistory"}]}]}]),"resources.json");
  assets.forEach(a=>a.active=true);
  const result=prompt({id:"test",title:"1",members:[],vars:{},memory:"",messages},assets,{});
  expect(result.messages.map(x=>x.content)).toEqual(["S","winter\nice","雪"]);
  expect(replaceText("abc",[{findRegex:"/b/g",replaceString:"({{match}})",placement:[1]}],1)).toBe("a(b)c");
});
test("MVU and pipes are scoped to a story",()=>{
  const vars:any={};
  expect(commands("/setvar key=score 2 | /addvar key=score 1 | /getvar score",vars,{})).toBe("3");
  expect(applyMvu('<JSONPatch>[{"op":"delta","path":"/score","value":2}]</JSONPatch>',vars)).toBe(0);
  expect(vars.score).toBe(5);
  expect(applyMvu("_.set('__proto__.bad', 1)",vars)).toBe(1);
  expect(({} as any).bad).toBe(undefined);
});
