window.updateScreen||(window.updateScreen=(()=>{
const host={{HOST}},file={{file}},notice={{notice}};
const icons=new Map([
["checking",["Checking","currentColor","M5.4 6a2.6 2.6 0 1 1 3.9 2.2C8.4 8.7 8 9.2 8 10.2M8 13v.01"]],
["downloading",["Downloading","currentColor","M8 2a6 6 0 1 0 6 6"]],
["ok",["OK","#4ccb7f","M2.8 8.6l3.4 3.4L13.2 4.6"]],
["failed",["Failed","#ff6b6b","M3.8 3.8l8.4 8.4M12.2 3.8l-8.4 8.4"]]]);
const read=(path,use)=>{
try{host&&host.fileSystem.fileExists(path)&&host["readTextFromFile"](path,text=>{try{use(JSON.parse(text))}catch(e){}})}catch(e){}
};
const change=(from,to)=>to&&to!==from?from+" \u2192 "+to:from;
const add=(parent,text,style)=>{const e=document.createElement("span");e.textContent=text||"";e.style.cssText=style||"";parent.append(e);return e};
const spin=svg=>{
try{matchMedia("(prefers-reduced-motion: reduce)").matches||(svg.animate([{transform:"rotate(0deg)"},{transform:"rotate(360deg)"}],{duration:1000,iterations:Infinity}).startTime=0)}catch(e){}
};
const icon=(parent,state)=>{
const place=add(parent,"","flex:none;width:16px;height:16px"),known=icons.get(state);
if(!known)return;
const make=(name,values)=>{const e=document.createElementNS("http://www.w3.org/2000/svg",name);for(const key in values)e.setAttribute(key,values[key]);return e};
const svg=make("svg",{viewBox:"0 0 16 16",width:16,height:16,role:"img","aria-label":known[0],fill:"none",stroke:known[1],"stroke-width":2,"stroke-linecap":"round","stroke-linejoin":"round"});
svg.style.cssText="display:block"+(state==="checking"?";opacity:.6":"");
svg.append(make("path",{d:known[2]}));
place.append(svg);
state==="downloading"&&spin(svg);
};
const table=(s,next,style)=>{
const rows=document.createElement("span");
rows.style.cssText="overflow-y:auto;display:grid;grid-template-columns:repeat(3,auto);gap:6px 20px;text-align:left;white-space:nowrap;"+style;
const row=(state,name,version,note)=>{const first=add(rows,"","display:flex;align-items:center;gap:8px");icon(first,state);add(first,name);add(rows,version);add(rows,note,"opacity:.7")};
row(s.launcherState,"Jagex Launcher",change(host.app.expandString("{productVersion}"),next));
(s.plugins||[]).forEach(p=>row(p.state,p.name,change(p.version,p.next),p.note));
s.engine&&row(s.engine.state,"Plugin engine",change(s.engine.version,s.engine.next),s.engine.note);
return rows;
};
let place;
const screen=el=>{
clearInterval(window.updateScreenTimer);
place=el;
if(!el)return;
let next,drawn,box;
const show=s=>{
if(!s.step)return;
const now=JSON.stringify([s,next]);
if(now===drawn&&box.parentNode===el)return;
const rows=table(s,next||s.launcher,"position:fixed;left:0;right:0;bottom:32px;max-height:calc(50vh - 160px);justify-content:center");
el.replaceChildren(rows);
add(el,s.step,"display:block");
box=rows;
drawn=now;
};
const look=()=>{
read(file,s=>{el.isConnected&&show(s);if(!next&&s.list)read(s.list,l=>{next=l.version})});
};
window.updateScreenTimer=setInterval(look,150);
look();
};
screen.notice=()=>{
if(!host||window.updateNoticeTimer)return;
let card,shown,closed,since;
const hide=()=>{card&&card.remove();card=shown=undefined};
const close=s=>{
closed=s.id;
hide();
try{s.kind==="done"&&host.fileSystem.fileErase(notice)}catch(e){}
};
const show=s=>{
if(!s.id||!s.title||s.id===closed)return;
if(s.id===shown){s.kind==="done"&&Date.now()-since>20000&&close(s);return}
const rows=table(s,"","margin-top:12px;max-height:40vh");
hide();
card=document.createElement("div");
card.setAttribute("role","status");
card.style.cssText="position:fixed;left:24px;bottom:24px;z-index:3;max-width:calc(100vw - 48px);box-sizing:border-box;padding:16px 20px;border:1px solid #575757;border-radius:8px;background:#1f1f1f;color:#fff;font-size:14px;line-height:1.4;box-shadow:0 4px 24px rgba(0,0,0,.6)";
add(card,s.title,"display:block;font-size:18px;padding-right:32px");
add(card,s.text,"display:block;opacity:.7");
card.append(rows);
const button=document.createElement("button");
button.type="button";
button.textContent="\u00d7";
button.setAttribute("aria-label","Close");
button.style.cssText="position:absolute;top:8px;right:8px;width:32px;height:32px;border:0;background:none;color:inherit;font-size:22px;line-height:1;cursor:pointer";
button.onclick=()=>close(s);
card.append(button);
document.body.append(card);
shown=s.id;
since=Date.now();
};
const look=()=>{
try{
if(place&&place.isConnected||!host.fileSystem.fileExists(notice))return hide();
read(notice,s=>{place&&place.isConnected||show(s)});
}catch(e){}
};
window.updateNoticeTimer=setInterval(look,1000);
look();
};
return screen;
})())
