const fs=require('fs'), vm=require('vm'), assert=require('node:assert/strict');
const path=require('node:path');
const asset=name=>fs.readFileSync(path.join(__dirname,'../app/src/main/assets/web',name),'utf8');
const src=asset('app.js'), html=asset('index.html');
function element(){return {setAttribute(k,v){this[k]=v},removeAttribute(k){delete this[k]},addEventListener(e,f){this['on'+e]=f},querySelectorAll(){return this.buttons||[]},dataset:{},classList:{toggle(){}}}}
const els=Object.fromEntries(Array.from(html.matchAll(/ id="([^"]+)"/g),m=>[m[1],element()]));
els.app.hidden=true;
els.prep.buttons=[1,2,3].map(mode=>({...element(),dataset:{mode}}));
els.fanLevels.buttons=Array.from({length:7},(_,i)=>({...element(),textContent:String(i+1)}));
const seats=Array.from(html.matchAll(/data-seat="([^"]+)"/g),m=>({...element(),dataset:{seat:m[1]},buttons:[0,1,2].map(v=>({...element(),dataset:{v}}))}));
els.quickAc.dataset.a='ac_on';
const acts=[els.quickAc];
let calls=[],real={fan:3,acOn:false,setpoint:22,locked:true},slow=[],refuse=null;
const ctx={window:{shomerVehicle:{on:true,gear:'P'}},document:{getElementById:id=>els[id],addEventListener(){},
  querySelectorAll:s=>s.includes('[data-seat]')?seats:s==='#app .ctl [data-a]'?acts:[]},setTimeout,clearTimeout,fetch:async(p,o)=>{
 const d=o&&o.body&&JSON.parse(o.body);
 if(p==='/api/control'){calls.push(d);await new Promise(r=>slow.push(r));
  if(refuse===d.action)return {ok:false,status:409,json:async()=>({error:'הרכב סירב'})};
  if(d.action==='ac_fan')real.fan=d.value;if(d.action==='ac_on')real.acOn=true;if(d.action==='ac_off')real.acOn=false;if(d.action==='ac_temp')real.setpoint=d.value;
  return {ok:true,status:200,json:async()=>({ok:true,message:'ok'})}}
 return {ok:true,status:200,json:async()=>p==='/api/climate'?{...real}:{}}
}};
vm.runInNewContext(src.slice(0,src.indexOf('function show('))+'}'+src.slice(src.indexOf('// ---------- car controls'),src.indexOf('// ---------- trips')),ctx);
ctx.window.shomerVehicle={on:true,gear:'P'}; // the script clears it on load
const tick=(ms=5)=>new Promise(r=>setTimeout(r,ms));
const answer=async()=>{slow.shift()();await tick()};
const fan=()=>els.fanLevels.buttons.findIndex(b=>b['aria-pressed']==='true')+1;
(async()=>{
 await ctx.window.refreshClimate();assert.equal(fan(),3);assert.equal(els.quickAcTxt.textContent,'הפעלת מזגן');
 // Shown in the same moment, before the car answered; a reading taken meanwhile does not flip it back.
 els.quickAc.onclick();assert.equal(els.quickAcTxt.textContent,'כיבוי מזגן');assert.equal(els.quickAc.dataset.a,'ac_off');
 await ctx.window.refreshClimate();assert.equal(els.quickAcTxt.textContent,'כיבוי מזגן');
 // Quick presses: each shows at once, only the last one is sent.
 for(const n of [7,5,1]){els.fanLevels.buttons[n-1].onclick();assert.equal(fan(),n)}
 assert.deepEqual(calls.map(c=>c.action),['ac_on']);
 await answer();await answer();assert.deepEqual(calls.map(c=>[c.action,c.value]),[['ac_on',0],['ac_fan',1]]);
 assert.equal(slow.length,0);await tick();assert.equal(fan(),1);
 // A refusal returns to what the car really reports.
 refuse='ac_fan';els.fanLevels.buttons[6].onclick();assert.equal(fan(),7);await tick();await answer();assert.equal(fan(),1);refuse=null;
 // Temperature shows at once and goes out once.
 els.tPlus.onclick();els.tPlus.onclick();assert.equal(els.tVal.textContent,'24°');await tick(400);
 assert.deepEqual(calls.at(-1),{action:'ac_temp',value:24});await answer();
 // Another device never waits for the climate, and a preset shows all it sets.
 els.prep.buttons[0].onclick();assert.equal(fan(),5);assert.equal(els.tVal.textContent,'19°');
 seats[2].buttons[2].onclick();assert.equal(seats[2].buttons[2]['aria-pressed'],'true');await tick();
 assert.deepEqual(calls.slice(-2),[{action:'ac_preset',value:1},{action:'seat_heat_passenger',value:2}]);
 console.log('PASS instant display, last press wins, refusal rollback, temperature, lanes and presets');process.exit(0)
})().catch(e=>{console.error(e);process.exit(1)})
