const assert = require('node:assert/strict');
const vm = require('node:vm');
const src = require('node:fs').readFileSync(require('node:path').join(__dirname,'../app/src/main/assets/web/app.js'),'utf8');
const ui = {checkPark:{},checkOff:{disabled:true},powerFeedback:{},logout:{addEventListener(){}}};
let data, now=1000;
const parked = {ready:true,gear:'P',speed:0,power:'ON'};
const ctx = {document:{getElementById:id=>ui[id]},AbortController,Date:class extends Date {static now(){return now}},
  setTimeout,clearTimeout,fetch:async (url,opts)=>{
    assert.equal(url,'/api/power/check');
    assert.equal(opts.method,'POST');
    if(!data) throw Error();
    return {ok:true,json:async()=>data};
  }};
vm.runInNewContext(src.slice(src.indexOf('/* Read-only power'),src.indexOf('/* Phone stages')),ctx);
(async()=>{
  data={power:'OFF'}; await ui.checkPark.onclick();assert.ok(ui.checkOff.disabled);
  data=parked;await ui.checkPark.onclick();assert.ok(!ui.checkOff.disabled);
  data=null;await ui.checkOff.onclick();assert.match(ui.powerFeedback.textContent,/לא אומת/);
  data={power:'ACCESSORY'};await ui.checkOff.onclick();assert.match(ui.powerFeedback.textContent,/אביזרים/);
  data={power:'OFF'};await ui.checkOff.onclick();assert.match(ui.powerFeedback.textContent,/הכיבוי אומת/);
  assert.ok(ui.checkOff.disabled);
  data=parked;await ui.checkPark.onclick();now+=120001;await ui.checkOff.onclick();assert.ok(ui.checkOff.disabled);
  data={...parked,speed:0.1};await ui.checkPark.onclick();assert.ok(ui.checkOff.disabled);
  console.log('PASS manual power check, accessory, disconnect, confirmation, expiration and motion');
})();
