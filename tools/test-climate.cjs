const fs=require('fs'), vm=require('vm'), assert=require('node:assert/strict');
const path=require('node:path');
const asset=name=>fs.readFileSync(path.join(__dirname,'../app/src/main/assets/web',name),'utf8');
const src=asset('app.js'), html=asset('index.html');
function element(){return {setAttribute(k,v){this[k]=v},removeAttribute(k){delete this[k]},addEventListener(){},querySelectorAll(){return this.buttons||[]},dataset:{}}}
const els=Object.fromEntries(Array.from(html.matchAll(/ id="([^"]+)"/g),m=>[m[1],element()]));
els.app.hidden=true;
els.prep.buttons=[1,2,3].map(mode=>({...element(),dataset:{mode}}));
els.fanLevels.buttons=Array.from({length:7},(_,i)=>({...element(),textContent:String(i+1)}));
const seats=Array.from(html.matchAll(/data-seat="([^"]+)"/g),m=>({...element(),dataset:{seat:m[1]},buttons:[0,1,2].map(v=>({...element(),dataset:{v}}))}));
let at=0,calls=[];
const ctx={window:{},document:{getElementById:id=>els[id],querySelectorAll:s=>s==='#car [data-seat]'?seats:[]},setTimeout,clearTimeout,fetch:async(path,o)=>{
 let j={};let d=o?.body&&JSON.parse(o.body);
 if(path==='/api/control'){calls.push(d);j={ok:true,message:'ok'};if(d.value===7)return {ok:false,status:409,json:async()=>({error:'busy'})}}
 if(path==='/api/departure'){if(d)at=d.at;j={ready:true,at}}
 if(path==='/api/climate')j={fan:3,acOn:true,setpoint:22};
 return {ok:true,status:200,json:async()=>j}
}};
vm.runInNewContext(src.slice(0,src.indexOf('function show('))+'}'+src.slice(src.indexOf('// ---------- car controls'),src.indexOf('// ---------- trips')),ctx);
(async()=>{
 await ctx.window.refreshClimate();assert.equal(els.fanLevels.buttons[2]['aria-pressed'],'true');
 els.tPlus.onclick();await Promise.all([els.prep.buttons[1].onclick(),els.prep.buttons[2].onclick()]);await new Promise(r=>setTimeout(r,760));
 assert.deepEqual(calls,[{action:'ac_preset',value:2}]);
 await els.fanLevels.buttons[6].onclick();assert.equal(els.prepFeedback.textContent,'busy');
 assert.equal(seats.length,4);await seats[2].buttons[2].onclick();assert.deepEqual(calls.at(-1),{action:'seat_heat_passenger',value:2});
 const t=new Date(Date.now()+3600000);els.leaveTime.value=t.toTimeString().slice(0,5);
 await els.leaveSave.onclick();assert.ok(at-Date.now()>2930000&&at-Date.now()<=3000000);await els.leaveCancel.onclick();assert.equal(at,0);
 console.log('PASS climate readback, debounce, duplicate suppression, refusal, passenger, reminder and cancel');process.exit(0)
})()
