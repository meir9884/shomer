// Offline browser contract test. No vehicle connection.
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), vm = require('node:vm');
const read = file => fs.readFileSync(path.join(__dirname,'../app/src/main/assets/web',file),'utf8');
const js = read('app.js'), html = read('index.html');
const ids = [...html.matchAll(/\bid="([^"]+)"/g)].map(m=>m[1]);
assert.equal(new Set(ids).size,ids.length);
const elements = Object.fromEntries(ids.map(i=>[i,{}]));
let calls=[], cancel=false;
const ctx = {
  document:{getElementById:i=>elements[i]}, confirm:()=>true, AbortController,
  fetch:async(url,init)=>{
    const op=url.split('/').pop();
    calls.push([op,init.headers['x-update-offset'],init.body?.size]);
    assert.equal(init.headers['x-shomer-req'],'1');
    if(op!=='begin') assert.equal(init.headers['x-update-id'],'ticket');
    if(op==='chunk' && cancel) { elements.apkCancel.onclick(); init.signal.throwIfAborted(); }
    return {ok:true,json:async()=>({id:'ticket'})};
  }
};
vm.runInNewContext(js.slice(js.indexOf('/* Phone stages')),ctx);
async function upload(name,size) {
  calls=[];
  elements.apkFile.files=[{name,size,slice:(a,b)=>({size:b-a})}];
  await elements.apkUpload.onclick();
  assert.equal(!!elements.apkUpload.disabled,false);
  return calls.map(a=>a[0]);
}
(async()=>{
  assert.deepEqual(await upload('bad.zip',10),[]);
  assert.deepEqual(await upload('bad.apk',0),[]);
  assert.deepEqual(await upload('big.apk',100*1024*1024),[]);
  assert.match(html, /id="otaApkUpload"/);
  assert.match(js, /\/api\/ota\/upload/);
  assert.match(js, /120\*1024\*1024/);
  assert.deepEqual(await upload('test.apk',262145),['begin','chunk','chunk','finish']);
  assert.deepEqual(calls[2],['chunk','262144',1]);
  cancel=true;
  assert.deepEqual(await upload('test.apk',262145),['begin','chunk','cancel']);
  console.log('PASS unique IDs, upload bounds, chunk offsets, cancellation');
})();
