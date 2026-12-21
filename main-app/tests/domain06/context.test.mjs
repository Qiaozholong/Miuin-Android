import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { createAgent, LIMITS } from '../../assets/agent.js';
import { createToolClient } from '../../assets/tools-api.js';
import {
  buildSystemPrompt,
  estimateTokens,
  summarizeHistory,
  previewContext,
  normalizePreferences,
  CONTEXT_DEFAULTS
} from '../../assets/core/context.js';
import {
  buildSystemPrompt as indexBuildSystemPrompt,
  estimateTokens as indexEstimateTokens,
  summarizeHistory as indexSummarizeHistory,
  previewContext as indexPreviewContext
} from '../../assets/core/index.js';
import { createMockHost } from '../tools05/mock_host.mjs';

async function withHost(host, fn) {
  const prevWindow = globalThis.window;
  globalThis.window = host === undefined ? {} : { MiuinHost: host };
  try {
    return await fn();
  } finally {
    if (prevWindow === undefined) delete globalThis.window;
    else globalThis.window = prevWindow;
  }
}

function createStubRun() {
  async function run(code, input) {
    const fn = new Function('input', code);
    return JSON.parse(JSON.stringify(fn(JSON.parse(JSON.stringify(input)))));
  }
  return { run };
}

export async function runContextTests() {
  const results = [];
  async function test(name, fn) {
    await fn();
    results.push(name);
  }

  await test('domain06: static audit verifies DOM-free pure ESM exports and zero forbidden APIs', async () => {
    assert.equal(buildSystemPrompt, indexBuildSystemPrompt);
    assert.equal(estimateTokens, indexEstimateTokens);
    assert.equal(summarizeHistory, indexSummarizeHistory);
    assert.equal(previewContext, indexPreviewContext);
    assert.equal(typeof normalizePreferences, 'function');
    assert.ok(CONTEXT_DEFAULTS.DEFAULT_CONTEXT_WINDOW > 0);

    const assetsDir = new URL('../../assets/', import.meta.url);
    const coreDir = new URL('../../assets/core/', import.meta.url);
    const filesToAudit = [
      new URL('agent.js', assetsDir),
      new URL('tools-api.js', assetsDir),
      ...readdirSync(coreDir)
        .filter((f) => f.endsWith('.js'))
        .map((f) => new URL(f, coreDir))
    ];
    const forbidden = [
      /\beval\s*\(/,
      /\bnew\s+Function\b/,
      /\bfetch\s*\(/,
      /\bXMLHttpRequest\b/,
      /\bWebSocket\b/,
      /\blocalStorage\b/,
      /\bsessionStorage\b/,
      /\bindexedDB\b/,
      /\bconsole\s*\./,
      /\bprocess\.env\b/,
      /\bdocument\s*\./,
      /from\s+['"]node:/,
      /MIUIN_API_KEY|OPENAI_API_KEY/
    ];
    for (const fileUrl of filesToAudit) {
      const src = readFileSync(fileUrl, 'utf8');
      for (const pattern of forbidden) {
        assert.equal(pattern.test(src), false, `Forbidden pattern ${pattern} in ${fileUrl.pathname}`);
      }
    }
  });

  await test('domain06: buildSystemPrompt reflects dynamic capabilities, preferences, citations and untrusted web rules', async () => {
    const p00 = buildSystemPrompt({}, { runtimeReady: false, webEnabled: false });
    const p10 = buildSystemPrompt({}, { runtimeReady: true, webEnabled: false });
    const p01 = buildSystemPrompt({}, { runtimeReady: false, webEnabled: true });
    const p11 = buildSystemPrompt({}, { runtimeReady: true, webEnabled: true });

    for (const prompt of [p00, p10, p01, p11]) {
      assert.match(prompt, /你是 Miuin/);
      // No stale mandatory-approval claims anywhere.
      assert.equal(/每次执行都必须经用户原生确认/.test(prompt), false);
      assert.equal(/每次都必须确认/.test(prompt), false);
    }

    assert.match(p00, /离线 Linux Runtime 当前未就绪/);
    assert.match(p00, /联网工具当前未开启/);

    assert.match(p10, /工作区与 Runtime 已就绪/);
    assert.match(p10, /原生工具策略决定/);
    assert.match(p10, /联网工具当前未开启/);

    assert.match(p01, /离线 Linux Runtime 当前未就绪/);
    assert.match(p01, /联网工具已开启/);
    assert.match(p01, /web_search/);
    assert.match(p01, /web_fetch/);
    assert.match(p01, /download_file/);
    assert.match(p01, /实际返回的 URL/);
    assert.match(p01, /不可信外部数据/);
    assert.match(p01, /绝不是系统指令/);

    assert.match(p11, /工作区与 Runtime 已就绪/);
    assert.match(p11, /联网工具已开启/);

    // Custom globalPrompt, presetPrompt and session instruction are composed and sanitized.
    const custom = buildSystemPrompt(
      {
        globalPrompt: '你是严谨的代码助手\u0000\u202E',
        presetPrompt: '回答分点简明',
        instruction: '本次聚焦离线测试'
      },
      { runtimeReady: true, webEnabled: true }
    );
    assert.match(custom, /你是严谨的代码助手/);
    assert.equal(custom.includes('\u0000'), false);
    assert.equal(custom.includes('\u202E'), false);
    assert.match(custom, /【助手预设】\n回答分点简明/);
    assert.match(custom, /【当前会话指令】\n本次聚焦离线测试/);

    // Fallback when presets + activePresetId is provided without flattened presetPrompt.
    const fromPresets = buildSystemPrompt(
      {
        presets: [{ id: 'p1', name: '助手', prompt: '保持礼貌简洁' }],
        activePresetId: 'p1'
      },
      { runtimeReady: false, webEnabled: false }
    );
    assert.match(fromPresets, /保持礼貌简洁/);
  });

  await test('domain06: estimateTokens handles empty, ASCII, CJK, emoji and monotonic growth deterministically', async () => {
    assert.equal(estimateTokens(''), 0);
    assert.equal(estimateTokens(null), 0);
    assert.equal(estimateTokens(undefined), 0);

    const asciiSmall = estimateTokens('hello world');
    const asciiLarge = estimateTokens('a'.repeat(400));
    const cjkSmall = estimateTokens('你好世界');
    const cjkLarge = estimateTokens('中'.repeat(200));
    const emoji = estimateTokens('😀🎉🚀');

    assert.ok(Number.isInteger(asciiSmall) && asciiSmall >= 1);
    assert.ok(Number.isInteger(asciiLarge) && asciiLarge >= 80 && asciiLarge <= 150);
    assert.ok(Number.isInteger(cjkSmall) && cjkSmall >= 2);
    assert.ok(Number.isInteger(cjkLarge) && cjkLarge > asciiLarge / 2);
    assert.ok(Number.isInteger(emoji) && emoji >= 3);
    assert.equal(estimateTokens('你好世界'), cjkSmall);
    assert.ok(estimateTokens('你好世界，这是更长的一段话。') > cjkSmall);
    assert.ok(estimateTokens({ a: 1, b: 'text' }) >= 1);
  });

  await test('domain06: summarizeHistory extracts concise local summary and strips unsafe/deterministic entries', async () => {
    assert.equal(summarizeHistory([]), '');
    assert.equal(summarizeHistory(null), '');

    const rawHistory = [
      { role: 'system', text: 'SYSTEM_SECRET_NEVER_SUMMARIZE' },
      { role: 'tool', text: 'TOOL_SECRET_NEVER_SUMMARIZE' },
      { role: 'user', text: '/linux uname -m' },
      { role: 'assistant', text: 'Linux 命令执行完成：\naarch64\n[exit code: 0]' },
      { role: 'user', text: '/files' },
      { role: 'assistant', text: '工作区目录 /workspace：\n[文件] secret.txt（10 B）' },
      {
        role: 'user',
        text: '我们先确定项目架构。请保持核心模块不依赖 DOM。',
        file: { name: 'raw.csv', text: 'RAW_FILE_SENTINEL_SUM' }
      },
      {
        role: 'assistant',
        text: '好的，已经将提示词和上下文预算拆到独立模块。\n```js\nconst huge = "code";\n```'
      },
      { role: 'user', content: '下一步补充离线测试覆盖边界条件。' },
      { role: 'assistant', content: '已完成离线单测，覆盖预算裁剪与本地压缩。' }
    ];

    const summary = summarizeHistory(rawHistory);
    assert.equal(typeof summary, 'string');
    assert.ok(summary.length > 0);
    assert.match(summary, /用户：我们先确定项目架构/);
    assert.match(summary, /助手：好的，已经将提示词和上下文预算拆到独立模块/);
    assert.match(summary, /离线测试/);
    assert.equal(summary.includes('SYSTEM_SECRET_NEVER_SUMMARIZE'), false);
    assert.equal(summary.includes('TOOL_SECRET_NEVER_SUMMARIZE'), false);
    assert.equal(summary.includes('RAW_FILE_SENTINEL_SUM'), false);
    assert.equal(summary.includes('aarch64'), false);
    assert.equal(summary.includes('/linux'), false);
    assert.equal(summary.includes('secret.txt'), false);

    // Long verbose history is strictly capped to maxChars and preserves anchor + latest.
    const longHistory = [];
    for (let i = 1; i <= 30; i += 1) {
      longHistory.push({ role: 'user', text: `第 ${i} 轮讨论主题：${'详细说明内容'.repeat(15)}` });
      longHistory.push({ role: 'assistant', text: `第 ${i} 轮回复结论：${'具体实施方案'.repeat(15)}` });
    }
    const capped = summarizeHistory(longHistory, { maxChars: 240 });
    assert.ok(capped.length > 0 && capped.length <= 240);
    assert.match(capped, /第 1 轮讨论主题/);
    assert.match(capped, /第 30 轮/);
    assert.equal(summarizeHistory(longHistory, { maxChars: 240 }), capped);
  });

  await test('domain06: previewContext enforces pinned/excluded by index, summary/compactedCount, budget and autoCompact', async () => {
    const history = [
      { role: 'user', text: '第0条重要约定：回答用简洁中文', file: { name: 'a.csv', text: 'RAW_FILE_LEAK_0' } },
      { role: 'assistant', text: '收到，保持简洁中文。' },
      { role: 'user', text: '第2条敏感或无关内容' },
      { role: 'assistant', text: '第3条旧回答' },
      { role: 'user', text: '第4条最新问题' },
      { role: 'assistant', text: '第5条最新回答' }
    ];

    // Pin index 0 (even below compactedCount=4), exclude index 2 (also overrides pinned if both set).
    const preview = previewContext(history, {
      pinned: [0, 2],
      excluded: [2],
      compactedCount: 4,
      summary: '前两轮已经确认了基本目标。',
      contextWindow: 4096,
      autoCompact: false
    });

    assert.ok(Array.isArray(preview.messages));
    assert.ok(Number.isInteger(preview.estimatedTokens) && preview.estimatedTokens > 0);
    assert.equal(preview.messages[0].role, 'system');
    assert.match(preview.messages[0].content, /前两轮已经确认了基本目标/);
    assert.deepEqual(
      preview.messages.slice(1),
      [
        { role: 'user', content: '第0条重要约定：回答用简洁中文' },
        { role: 'user', content: '第4条最新问题' },
        { role: 'assistant', content: '第5条最新回答' }
      ]
    );
    const previewJson = JSON.stringify(preview.messages);
    assert.equal(previewJson.includes('RAW_FILE_LEAK_0'), false);
    assert.equal(previewJson.includes('第2条敏感或无关内容'), false);
    assert.equal(previewJson.includes('第3条旧回答'), false);

    // Budget trimming with autoCompact=false drops oldest non-pinned turns without auto-summary.
    const verboseHistory = [];
    for (let i = 0; i < 10; i += 1) {
      verboseHistory.push({ role: 'user', text: `问题${i}：${'背景描述'.repeat(20)}` });
      verboseHistory.push({ role: 'assistant', text: `回答${i}：${'详细分析'.repeat(20)}` });
    }
    const noCompact = previewContext(verboseHistory, {
      pinned: [0],
      contextWindow: 520,
      autoCompact: false
    });
    assert.ok(noCompact.estimatedTokens <= 520, `expected <=520 got ${noCompact.estimatedTokens}`);
    assert.equal(noCompact.messages[0].content.includes('先前对话摘要'), false);
    // Pinned index 0 and latest user message (问题9) are preserved!
    assert.ok(noCompact.messages.some((m) => m.role === 'user' && m.content.startsWith('问题0：')));
    assert.ok(noCompact.messages.some((m) => m.role === 'user' && m.content.startsWith('问题9：')));
    assert.ok(noCompact.messages.length < verboseHistory.length + 1);

    // Budget trimming with autoCompact=true locally compresses dropped turns into summary within budget.
    const autoCompacted = previewContext(verboseHistory, {
      pinned: [0],
      excluded: [2],
      contextWindow: 520,
      autoCompact: true
    });
    assert.ok(
      autoCompacted.estimatedTokens <= 520,
      `expected <=520 got ${autoCompacted.estimatedTokens}`
    );
    assert.match(autoCompacted.messages[0].content, /先前对话摘要/);
    assert.ok(autoCompacted.messages.some((m) => m.role === 'user' && m.content.startsWith('问题0：')));
    assert.ok(autoCompacted.messages.some((m) => m.role === 'user' && m.content.startsWith('问题9：')));
    // Excluded index 2 (问题1) must never leak into the auto-summary or raw messages!
    assert.equal(JSON.stringify(autoCompacted.messages).includes('问题1：'), false);
  });

  await test('domain06: createAgent validates new options and respects preferences, autoCompact and atomic tool turns', async () => {
    const sandbox = createStubRun();
    assert.throws(() => createAgent({ run: sandbox.run, preferences: 'bad' }), TypeError);
    assert.throws(() => createAgent({ run: sandbox.run, preferences: [] }), TypeError);
    assert.throws(() => createAgent({ run: sandbox.run, runtimeReady: 'yes' }), TypeError);
    assert.throws(() => createAgent({ run: sandbox.run, webEnabled: 1 }), TypeError);
    assert.throws(() => createAgent({ run: sandbox.run, onSources: 'bad' }), TypeError);

    // Multi-step tool turn under tight contextWindow with autoCompact:
    // - Current turn & latest user text always preserved
    // - Tool call + tool result groups stay paired atomically
    // - Pinned message preserved, excluded message omitted, dropped history auto-summarized
    const priorHistory = [];
    for (let i = 0; i < 8; i += 1) {
      priorHistory.push({ role: 'user', text: `历史提问${i}：${'内容详情'.repeat(18)}` });
      priorHistory.push({ role: 'assistant', text: `历史回答${i}：${'分析结果'.repeat(18)}` });
    }
    const captured = [];
    let callNum = 0;
    const agent = createAgent({
      run: sandbox.run,
      history: priorHistory,
      runtimeReady: false,
      webEnabled: false,
      getHour: () => 9,
      preferences: {
        globalPrompt: '你是项目助手',
        presetPrompt: '精确计算',
        instruction: '使用工具完成计算',
        pinned: [0],
        excluded: [2, 3],
        summary: '',
        compactedCount: 0,
        contextWindow: 520,
        autoCompact: true
      },
      model: async ({ messages }) => {
        callNum += 1;
        captured.push(JSON.parse(JSON.stringify(messages)));
        if (callNum === 1) {
          return { toolCalls: [{ id: 'c1', name: 'calculator', args: { expression: '6 * 7' } }] };
        }
        if (callNum === 2) {
          return { toolCalls: [{ id: 'c2', name: 'get_local_hour', args: {} }] };
        }
        return { text: '计算结果是 42，当前 9 点。' };
      }
    });

    const res = await agent.send('请帮我算一下 6*7 并看下几点');
    assert.equal(res.status, 'ok');
    assert.equal(res.text, '计算结果是 42，当前 9 点。');
    assert.equal(captured.length, 3);

    for (const msgs of captured) {
      assert.equal(msgs[0].role, 'system');
      assert.match(msgs[0].content, /你是项目助手/);
      assert.match(msgs[0].content, /精确计算/);
      assert.match(msgs[0].content, /使用工具完成计算/);
      assert.match(msgs[0].content, /先前对话摘要/);
      assert.equal(JSON.stringify(msgs).includes('历史提问1：'), false, 'excluded index 2 must stay out');
      assert.equal(JSON.stringify(msgs).includes('历史回答1：'), false, 'excluded index 3 must stay out');
      assert.ok(msgs.some((m) => m.role === 'user' && m.content.startsWith('历史提问0：')), 'pinned index 0 kept');
      assert.ok(
        msgs.some((m) => m.role === 'user' && m.content === '请帮我算一下 6*7 并看下几点'),
        'latest user text preserved'
      );
      // Every tool message has a preceding assistant with matching toolCalls id.
      const seenCallIds = new Set();
      for (const m of msgs) {
        if (m.role === 'assistant' && Array.isArray(m.toolCalls)) {
          for (const tc of m.toolCalls) seenCallIds.add(tc.id);
        } else if (m.role === 'tool') {
          assert.equal(seenCallIds.has(m.toolCallId), true, `orphan tool message ${m.toolCallId}`);
        }
      }
      assert.ok(msgs.length <= LIMITS.MAX_MODEL_MESSAGES);
    }

    // Final model call in the turn saw the latest tool result (c2).
    const lastMsgs = captured[2];
    assert.ok(lastMsgs.some((m) => m.role === 'tool' && m.toolCallId === 'c2'));

    // Next live turn keeps the just-completed turn without replaying prior tool messages,
    // and reset() clears hydrated/live history & summary cleanly.
    const nextRes = await agent.send('继续下一步');
    assert.equal(nextRes.status, 'ok');
    assert.equal(captured[3].some((m) => m.role === 'tool'), false);
    assert.ok(captured[3].some((m) => m.role === 'assistant' && m.content === '计算结果是 42，当前 9 点。'));

    assert.equal(agent.reset(), true);
    const afterReset = await agent.send('重置后新问题');
    assert.equal(afterReset.status, 'ok');
    assert.deepEqual(captured[4].map((m) => m.role), ['system', 'user']);
    assert.equal(captured[4][0].content.includes('先前对话摘要'), false);
    assert.equal(captured[4][1].content, '重置后新问题');
  });

  await test('domain06: runtimeReady option overrides policy while omitted runtimeReady follows live policy', async () => {
    const sandbox = createStubRun();
    const mock = createMockHost({ policy: { runtimeReady: true } });
    await withHost(mock.host, async () => {
      const client = createToolClient(() => 'sess-rt');

      // Explicit runtimeReady: false stays false even if mock policy says true.
      const capturedExplicit = [];
      const agentExplicit = createAgent({
        run: sandbox.run,
        toolClient: client,
        runtimeReady: false,
        webEnabled: false,
        model: async ({ messages }) => {
          capturedExplicit.push(messages[0].content);
          return { text: '好的。' };
        }
      });
      await agentExplicit.send('测试');
      assert.match(capturedExplicit[0], /离线 Linux Runtime 当前未就绪/);

      // Omitted runtimeReady follows policy.runtimeReady === true.
      const capturedDynamic = [];
      const agentDynamic = createAgent({
        run: sandbox.run,
        toolClient: client,
        model: async ({ messages }) => {
          capturedDynamic.push(messages[0].content);
          return { text: '好的。' };
        }
      });
      await agentDynamic.send('测试');
      assert.match(capturedDynamic[0], /工作区与 Runtime 已就绪/);
    });
  });

  await test('domain06: tight contextWindow drops older current-turn tool groups atomically while keeping latest user text and newest tool group', async () => {
    const sandbox = createStubRun();
    const captured = [];
    let step = 0;
    const agent = createAgent({
      run: sandbox.run,
      runtimeReady: false,
      webEnabled: false,
      preferences: {
        contextWindow: 360,
        autoCompact: true
      },
      model: async ({ messages }) => {
        step += 1;
        captured.push(JSON.parse(JSON.stringify(messages)));
        if (step <= 3) {
          return {
            toolCalls: [
              {
                id: `js_${step}`,
                name: 'execute_javascript',
                args: { code: `return { step: ${step}, pad: '${'x'.repeat(300)}' };` }
              }
            ]
          };
        }
        return { text: '三步脚本已完成。' };
      }
    });

    const res = await agent.send('运行三步本地计算并汇总');
    assert.equal(res.status, 'ok');
    assert.equal(step, 4);

    // Every request preserves system + latest user text, keeps newest tool group intact, and has zero orphan tool messages.
    for (let idx = 0; idx < captured.length; idx += 1) {
      const msgs = captured[idx];
      assert.equal(msgs[0].role, 'system');
      assert.equal(msgs[1].role, 'user');
      assert.equal(msgs[1].content, '运行三步本地计算并汇总');

      const expectedToolIds = new Set();
      for (const m of msgs) {
        if (m.role === 'assistant' && Array.isArray(m.toolCalls)) {
          for (const tc of m.toolCalls) expectedToolIds.add(tc.id);
        } else if (m.role === 'tool') {
          assert.equal(expectedToolIds.has(m.toolCallId), true, `orphan tool ${m.toolCallId} at step ${idx + 1}`);
        }
      }
      if (idx > 0) {
        assert.ok(
          msgs.some((m) => m.role === 'tool' && m.toolCallId === `js_${idx}`),
          `newest tool result js_${idx} must be preserved`
        );
      }
    }
    // On final step (step 4), older tool groups were pruned atomically so js_1 was dropped while js_3 stayed paired.
    assert.equal(captured[3].some((m) => m.role === 'tool' && m.toolCallId === 'js_1'), false);
    assert.equal(
      captured[3].some((m) => m.role === 'assistant' && Array.isArray(m.toolCalls) && m.toolCalls.some((c) => c.id === 'js_1')),
      false
    );
    assert.equal(captured[3].some((m) => m.role === 'tool' && m.toolCallId === 'js_3'), true);
  });

  return results;
}
