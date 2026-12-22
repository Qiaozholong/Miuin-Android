import assert from 'node:assert/strict';
import { createAgent } from '../../assets/agent.js';
import { createToolClient } from '../../assets/tools-api.js';
import { createMockHost } from '../tools05/mock_host.mjs';
import { previewContext } from '../../assets/core/context.js';
globalThis.window = { MiuinHost: createMockHost().host };
for (const nativeWeb of [false,true]) for (const webEnabled of [false,true]) {
  for (const preferences of [undefined, {globalPrompt:'测试'}]) {
    let request;
    const a = createAgent({run:async()=>({}),toolClient:createToolClient(()=>'test'),
      nativeWeb, webEnabled, preferences,
      model:async payload=>{ request=payload; return {text:'完成'}; }});
    assert.equal((await a.send('测试')).status,'ok');
    const names=request.tools.map(t=>t.name);
    for(const name of ['web_search','web_fetch','download_file']) {
      assert.equal(names.includes(name),webEnabled && !nativeWeb);
    }
    const prompt=request.messages[0].content;
    assert.equal(prompt.includes('DeepSeek 服务端'),nativeWeb);
    const preview=previewContext([],preferences,{nativeWeb,webEnabled});
    assert.equal(preview.messages[0].content.includes('DeepSeek 服务端'),nativeWeb);
  }
}
console.log('PASS native and client tool routing and system prompt preview');
