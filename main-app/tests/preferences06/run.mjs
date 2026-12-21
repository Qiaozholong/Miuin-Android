import assert from 'node:assert/strict';
import * as prefs from '../../assets/preferences.js';
import {askModel} from '../../assets/bridge.js';
let data = '{', saves = 0, source, summaryCalls = 0;
function done(id, value) { window.onMiuinResult(id, {ok:true, value}); }
const host = {
  preferencesLoad(id) { done(id,data); },
  preferencesSave(id,json) { saves++; data=json; done(id,true); },
  webEnabled() { return true; },
  openSource(url) { source=url; },
  summaryAsk(id, raw) {
    summaryCalls++;
    const request = JSON.parse(raw);
    assert.deepEqual(request.tools, []);
    assert.equal(request.messages.length, 2);
    assert.equal(request.messages[1].content, '合成资料');
    if (summaryCalls === 1) window.onMiuinModelEvent(id,{type:'error',error:'取消摘要'});
    else window.onMiuinModelEvent(id,{type:'done',response:{text:'测试摘要'}});
  }
};
globalThis.window = {MiuinHost:host};
await assert.rejects(prefs.loadPreferences());
await assert.rejects(prefs.savePreferences({}),/阻止覆盖/);
assert.equal(saves,0);
data = '';
const p = await prefs.loadPreferences();
p.globalPrompt='简洁';
p.presets.push({id:'test',name:'助手',prompt:'只回答问题'});
p.activePresetId='test';
p.sessions.a = {instruction:'A', pinned:[2],excluded:[0],summary:'摘要',compactedCount:1};
p.unrelated='discard';
await prefs.savePreferences(p);
assert.ok(!data.includes('discard'));
const loaded = await prefs.loadPreferences();
const a = prefs.effectivePreferences(loaded,'a');
assert.equal(a.instruction,'A');
assert.equal(a.presetPrompt,'只回答问题');
assert.deepEqual(a.pinned,[2]);
const b = prefs.effectivePreferences(loaded,'b');
assert.equal(b.instruction,'');
assert.equal(b.summary,'');
assert.equal(b.globalPrompt,'简洁');
await assert.rejects(prefs.savePreferences({...p,sessions:JSON.parse('{"__proto__":{}}')}));
await assert.rejects(prefs.savePreferences({...p,globalPrompt:'x'.repeat(32001)}));
assert.equal(saves,1);
for(const url of ['http://example.org/','javascript:alert(1)','https://user@example.org/']) prefs.openSource(url);
assert.equal(source,undefined);
prefs.openSource('https://example.org/');
assert.equal(source, 'https://example.org/');
assert.equal(prefs.webEnabled(), true);
const history = [{role:'tool',content:'tool'},{role:'user',content:'合成资料'}];
await assert.rejects(prefs.requestSummary(history),/取消/);
assert.equal(summaryCalls,1);
assert.equal(await prefs.requestSummary(history),'测试摘要');
let reasoning='';
host.modelAsk = id => {
  window.onMiuinModelEvent(id,{type:'reasoning',text:'片段'});
  window.onMiuinModelEvent(id,{type:'done',response:{text:'回答'}});
};
await askModel(history,[],ev=>{if(ev.type==='reasoning') reasoning+=ev.text;});
assert.equal(reasoning,'片段');
console.log('PASS preferences persistence, scope, validation, links, summary and model events');
