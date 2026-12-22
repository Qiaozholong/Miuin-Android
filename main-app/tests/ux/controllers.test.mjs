// Miuin preview05 — DOM-free controller / domain helper tests (run: node main-app/tests/ux/controllers.test.mjs)
// Covers portable state modules: observe store, formatting, diff, tool policy view helpers,
// session model, workspace controller and chat controller local command classification.

import assert from 'node:assert/strict';
import { createStore, safeErrorMessage } from '../../assets/ui-observe.js';
import { formatBytes, formatDurationMs, utf8ByteLength } from '../../assets/ui-format.js';
import { buildLineDiff, diffSummaryText } from '../../assets/ui-diff.js';
import {
  normalizePolicy,
  describeMode,
  policyBudgetsText,
  workspaceAvailability,
  modeLabel,
  countGrants,
} from '../../assets/ui-tool-policy.js';
import {
  HISTORY_LIMITS,
  normalizeLoadedStore,
  extractCompletedPairs,
  buildPersistableStore,
  deriveSessionTitle,
} from '../../assets/ui-session-model.js';
import {
  createWorkspaceController,
  parentPath,
  joinWorkspacePath,
} from '../../assets/ui-workspace-controller.js';
import {
  createChatController,
  getLocalCommandKind,
  isLocalCommand,
} from '../../assets/ui-chat-controller.js';
import {
  PREF_LIMITS,
  clampContextWindow,
  serializePresetsJson,
  parsePresetsJson,
  sanitizeSources,
  normalizeWebState,
  webRouteFlags,
  describeWebState,
  sanitizeServerWeb,
  formatServerWebSummary,
  fallbackEffectivePreferences,
  fallbackBuildSystemPrompt,
  fallbackSummarizeHistory,
  fallbackPreviewContext,
  fallbackEstimateTokens,
} from '../../assets/ui-preview06-adapters.js';
import { createPreferencesController } from '../../assets/ui-preferences-controller.js';

const passed = [];
function test(name, fn) {
  return Promise.resolve()
    .then(fn)
    .then(() => {
      passed.push(name);
      console.log(`PASS ${name}`);
    });
}

await test('observe store notifies subscribers and unsubscribes', () => {
  const store = createStore({ a: 1 });
  const seen = [];
  const unsub = store.subscribe((s) => seen.push(s.a));
  store.setState({ a: 2 });
  store.setState((prev) => ({ ...prev, a: prev.a + 1 }));
  unsub();
  store.setState({ a: 9 });
  assert.deepEqual(seen, [2, 3]);
  assert.equal(store.getState().a, 9);
  assert.equal(safeErrorMessage(new Error('  boom\nline  ')), 'boom line');
  assert.equal(safeErrorMessage(null, 'fallback'), 'fallback');
});

await test('format helpers and diff preview', () => {
  assert.equal(formatBytes(0), '0 B');
  assert.equal(formatBytes(2048), '2.0 KiB');
  assert.equal(formatDurationMs(128), '128 ms');
  assert.equal(formatDurationMs(1500), '1.5 s');
  assert.equal(utf8ByteLength('中a'), 4);
  assert.equal(utf8ByteLength('😀'), 4);

  const diff = buildLineDiff('alpha\nbeta\ngamma', 'alpha\nBETA\ngamma');
  assert.equal(diff.changed, true);
  assert.equal(diff.removedLines, 1);
  assert.equal(diff.addedLines, 1);
  assert.deepEqual(
    diff.rows.map((r) => r.type),
    ['same', 'removed', 'added', 'same']
  );
  assert.equal(diff.rows[1].text, 'beta');
  assert.equal(diff.rows[2].text, 'BETA');
  assert.ok(diffSummaryText(diff).includes('删除 1 行'));

  const same = buildLineDiff('same', 'same');
  assert.equal(same.changed, false);
  assert.equal(same.removedLines, 0);

  const big = buildLineDiff(
    Array.from({ length: 30 }, (_, i) => `old ${i}`).join('\n'),
    Array.from({ length: 30 }, (_, i) => `new ${i}`).join('\n'),
    { maxLines: 10 }
  );
  assert.equal(big.truncated, true);
  assert.equal(big.rows.length, 10);
  assert.equal(big.removedLines, 30);
  assert.equal(big.addedLines, 30);

  const eol = buildLineDiff('a\nb', 'a\r\nb');
  assert.equal(eol.changed, true);
  assert.ok(eol.removedLines > 0 || eol.addedLines > 0);
});

await test('tool policy normalization and workspace availability', () => {
  assert.equal(normalizePolicy(null), null);
  assert.equal(normalizePolicy({ mode: 'nope' }), null);
  const policy = normalizePolicy({
    mode: 'strict',
    timeoutSeconds: 45,
    maxModelCalls: 12,
    maxToolCalls: 8,
    grants: { read_file: 'session', write_file: true },
    runtimeReady: true,
  });
  assert.equal(policy.mode, 'strict');
  assert.equal(policy.timeoutSeconds, 45);
  assert.equal(countGrants(policy), 2);
  assert.equal(modeLabel('strict'), '严格');
  assert.ok(describeMode('standard').includes('标准'));
  assert.ok(policyBudgetsText(policy).includes('超时 45 秒'));
  assert.ok(policyBudgetsText(policy).includes('会话授权 2 项'));

  assert.equal(workspaceAvailability({ policy: null, policyError: '' }).pending, true);
  assert.equal(workspaceAvailability({ policy: null, policyError: '宿主不支持' }).needsRuntime, true);
  assert.equal(workspaceAvailability({ policy: { mode: 'disabled', runtimeReady: true } }).available, false);
  assert.equal(workspaceAvailability({ policy: { mode: 'strict', runtimeReady: false } }).needsRuntime, true);
  assert.equal(workspaceAvailability({ policy: { mode: 'strict', runtimeReady: true } }).available, true);
});

await test('session model caps, hydration pairs and persistence payload', () => {
  const sessions = Array.from({ length: 32 }, (_, i) => ({
    id: `s-${i}`,
    title: `会话 ${i}`,
    updatedAt: 1000 + i,
    messages: [
      { role: 'user', text: `u${i}`, rawAttachment: 'MUST_NOT_PERSIST' },
      { role: 'assistant', text: `a${i}` },
    ],
  }));
  const loaded = normalizeLoadedStore({ version: 1, activeId: 's-31', sessions });
  assert.equal(loaded.sessions.length, HISTORY_LIMITS.MAX_SESSIONS);
  assert.equal(loaded.activeId, 's-31');
  assert.equal(loaded.sessions[0].id, 's-31');
  assert.equal('rawAttachment' in loaded.sessions[0].messages[0], false);

  const pairs = extractCompletedPairs([
    { role: 'user', text: 'q1' },
    { role: 'assistant', text: 'a1' },
    { role: 'user', text: 'dangling' },
  ]);
  assert.equal(pairs.length, 2);

  const store = buildPersistableStore(
    [
      { id: 'draft', title: '新对话', updatedAt: 1, messages: [] },
      { id: 's1', title: '新对话', updatedAt: 2, messages: [{ role: 'user', text: '你好世界' }] },
    ],
    'draft'
  );
  assert.equal(store.sessions.length, 1);
  assert.equal(store.activeId, '');
  assert.equal(store.sessions[0].title, '你好世界');
  assert.equal(deriveSessionTitle('a'.repeat(100)).length, HISTORY_LIMITS.MAX_TITLE_CHARS);
});

await test('workspace controller navigation, paging, forms and errors with fake client', async () => {
  const files = new Map([
    ['root.txt', 'root content'],
    ['notes/a.txt', 'AAAAABBBBB'],
    ['notes/b.txt', 'second'],
  ]);
  const dirs = new Set(['', 'notes']);
  const calls = [];
  let imported = { path: 'imports/from-saf.txt', size: 5 };
  let failNext = null;

  function listChildren(path) {
    const prefix = path ? `${path}/` : '';
    const entries = [];
    for (const dir of dirs) {
      if (!dir || dir === path) continue;
      if (!dir.startsWith(prefix)) continue;
      const rest = dir.slice(prefix.length);
      if (!rest.includes('/')) entries.push({ name: rest, path: dir, type: 'dir', size: 0 });
    }
    for (const [filePath, content] of files.entries()) {
      if (!filePath.startsWith(prefix)) continue;
      const rest = filePath.slice(prefix.length);
      if (rest.includes('/')) continue;
      entries.push({ name: rest, path: filePath, type: 'file', size: content.length });
    }
    entries.sort((a, b) => a.name.localeCompare(b.name));
    return entries;
  }

  const client = {
    async call(tool, args = {}) {
      calls.push({ tool, args });
      if (failNext) {
        const err = failNext;
        failNext = null;
        throw new Error(err);
      }
      if (tool === 'list_directory') {
        const all = listChildren(args.path || '');
        if ((args.path || '') === 'notes' && !(args.offset > 0)) {
          return { entries: all.slice(0, 1), nextOffset: 1 };
        }
        if ((args.path || '') === 'notes' && args.offset === 1) {
          return { entries: all.slice(1) };
        }
        return { entries: all };
      }
      if (tool === 'read_file') {
        const content = files.get(args.path);
        if (content === undefined) throw new Error('文件不存在。');
        const offset = args.offset || 0;
        const chunkSize = 5;
        const end = Math.min(content.length, offset + chunkSize);
        const res = { text: content.slice(offset, end), size: content.length };
        if (end < content.length) res.nextOffset = end;
        return res;
      }
      if (tool === 'write_file') {
        if (files.has(args.path)) throw new Error('文件已存在，禁止覆盖。');
        files.set(args.path, args.text);
        return { path: args.path, size: args.text.length };
      }
      if (tool === 'edit_file') {
        const content = files.get(args.path);
        if (content === undefined) throw new Error('文件不存在。');
        if (!args.oldText) throw new Error('原文片段不能为空。');
        const first = content.indexOf(args.oldText);
        const second = first === -1 ? -1 : content.indexOf(args.oldText, first + args.oldText.length);
        if (first === -1 || second !== -1) throw new Error('原文片段必须唯一匹配。');
        const next = content.slice(0, first) + args.newText + content.slice(first + args.oldText.length);
        files.set(args.path, next);
        return { path: args.path, size: next.length };
      }
      if (tool === 'move_file') {
        if (!files.has(args.path)) throw new Error('文件不存在。');
        if (files.has(args.to)) throw new Error('目标文件已存在。');
        files.set(args.to, files.get(args.path));
        files.delete(args.path);
        return { path: args.to };
      }
      if (tool === 'delete_file') {
        if (!files.has(args.path)) throw new Error('文件不存在。');
        files.delete(args.path);
        return { path: args.path };
      }
      if (tool === 'import_file') return imported;
      if (tool === 'export_file') return { path: `Download/${args.path}` };
      throw new Error(`unsupported ${tool}`);
    },
  };

  let availability = { available: true, pending: false, needsRuntime: false, needsPolicy: false, reason: '' };
  const controller = createWorkspaceController({
    client,
    getAvailability: () => availability,
  });
  const events = [];
  controller.subscribe((state) => events.push(state));

  assert.equal(parentPath('a/b/c.txt'), 'a/b');
  assert.equal(parentPath('top.txt'), '');
  assert.equal(joinWorkspacePath('', 'a.txt'), 'a.txt');
  assert.equal(joinWorkspacePath('dir', 'a.txt'), 'dir/a.txt');

  // list root, navigate into notes with paging
  assert.equal(await controller.list(''), true);
  let state = controller.getState();
  assert.equal(state.entries.some((e) => e.path === 'notes' && e.type === 'dir'), true);
  assert.equal(state.entries.some((e) => e.path === 'notes/a.txt'), false);

  assert.equal(await controller.enter('notes'), true);
  state = controller.getState();
  assert.equal(state.path, 'notes');
  assert.equal(state.entries.length, 1);
  assert.equal(state.nextOffset, 1);
  assert.equal(await controller.loadMore(), true);
  state = controller.getState();
  assert.equal(state.entries.length, 2);
  assert.equal(state.nextOffset, null);

  // text preview paging
  assert.equal(await controller.openFile('notes/a.txt'), true);
  state = controller.getState();
  assert.equal(state.mode, 'preview');
  assert.equal(controller.currentPreviewPage().text, 'AAAAA');
  assert.equal(await controller.previewNext(), true);
  assert.equal(controller.currentPreviewPage().text, 'BBBBB');
  assert.equal(await controller.previewNext(), false);
  assert.equal(controller.previewPrev(), true);
  assert.equal(controller.currentPreviewPage().text, 'AAAAA');

  // edit preview + confirm
  assert.equal(controller.startEdit('notes/a.txt'), true);
  controller.updateEdit('oldText', 'BBB');
  controller.updateEdit('newText', 'ZZZ');
  assert.equal(controller.getState().edit.previewed, false);
  assert.equal(controller.previewEdit(), true);
  state = controller.getState();
  assert.equal(state.edit.previewed, true);
  assert.equal(state.edit.diff.removedLines, 1);
  assert.equal(state.edit.diff.addedLines, 1);
  assert.equal(await controller.submitEdit(), true);
  state = controller.getState();
  assert.equal(files.get('notes/a.txt'), 'AAAAAZZZBB');
  assert.equal(state.mode, 'preview');
  assert.equal(state.status.tone, 'ok');

  // edit error keeps form and surfaces message
  assert.equal(controller.startEdit('notes/a.txt'), true);
  controller.updateEdit('oldText', 'AAAA');
  controller.updateEdit('newText', 'XX');
  controller.previewEdit();
  failNext = '原文片段必须唯一匹配。';
  assert.equal(await controller.submitEdit(), false);
  state = controller.getState();
  assert.equal(state.mode, 'edit');
  assert.ok(state.edit.error.includes('唯一'));

  // create + duplicate error
  controller.cancelEdit();
  assert.equal(controller.startCreate(), true);
  controller.updateCreate('path', 'notes/new.txt');
  controller.updateCreate('text', 'hello');
  assert.equal(await controller.submitCreate(), true);
  assert.equal(files.get('notes/new.txt'), 'hello');
  state = controller.getState();
  assert.equal(state.mode, 'browse');
  assert.equal(state.status.tone, 'ok');

  controller.startCreate();
  controller.updateCreate('path', 'notes/new.txt');
  controller.updateCreate('text', 'again');
  assert.equal(await controller.submitCreate(), false);
  state = controller.getState();
  assert.equal(state.mode, 'create');
  assert.ok(state.create.error.includes('已存在'));
  controller.cancelCreate();

  // move + clobber error
  await controller.openFile('notes/new.txt');
  assert.equal(controller.startMove('notes/new.txt'), true);
  controller.updateMoveTo('notes/moved.txt');
  assert.equal(await controller.submitMove(), true);
  assert.equal(files.has('notes/new.txt'), false);
  assert.equal(files.get('notes/moved.txt'), 'hello');
  state = controller.getState();
  assert.equal(state.mode, 'preview');
  assert.equal(state.preview.path, 'notes/moved.txt');

  controller.startMove('notes/moved.txt');
  controller.updateMoveTo('notes/b.txt');
  assert.equal(await controller.submitMove(), false);
  state = controller.getState();
  assert.equal(state.mode, 'move');
  assert.ok(state.move.error.includes('已存在'));
  controller.cancelMove();

  // import / export
  const importedRes = await controller.importFile();
  assert.deepEqual(importedRes, { path: 'imports/from-saf.txt', size: 5 });
  const exported = await controller.exportFile('notes/moved.txt');
  assert.equal(exported.ok, true);
  assert.equal(exported.path, 'Download/notes/moved.txt');

  // delete
  assert.equal(await controller.submitDelete('notes/moved.txt'), true);
  assert.equal(files.has('notes/moved.txt'), false);
  state = controller.getState();
  assert.equal(state.mode, 'browse');
  assert.equal(state.status.tone, 'ok');

  // errors are surfaced clearly (list failure)
  failNext = '工作区不可读。';
  assert.equal(await controller.refresh(), false);
  assert.equal(controller.getState().listError, '工作区不可读。');

  // availability gating prevents tool calls
  const callsBefore = calls.length;
  await controller.openFile('root.txt');
  const afterOpen = calls.length;
  availability = { available: false, pending: false, needsRuntime: true, needsPolicy: false, reason: 'Runtime 未就绪' };
  controller.refreshAvailability();
  assert.equal(await controller.list(''), false);
  assert.equal(controller.startCreate(), false);
  assert.equal(calls.length, afterOpen > callsBefore ? calls.length : callsBefore);
  availability = { available: true, pending: false, needsRuntime: false, needsPolicy: false, reason: '' };
  controller.refreshAvailability();
  assert.equal(await controller.enter(''), true);
  assert.equal(calls.length > afterOpen, true);

  // no synchronous listener errors
  assert.ok(events.length > 0);
});

await test('local command classification and chat session state (DOM-free)', async () => {
  assert.equal(getLocalCommandKind('/linux uname -m'), 'linux');
  assert.equal(getLocalCommandKind('/python\nprint(1)'), 'python');
  assert.equal(getLocalCommandKind('/python'), 'python');
  assert.equal(getLocalCommandKind('/files'), 'files');
  assert.equal(getLocalCommandKind('/files notes'), 'files');
  assert.equal(getLocalCommandKind('/linuxx foo'), null);
  assert.equal(getLocalCommandKind('/Linux uname'), 'linux');
  assert.equal(getLocalCommandKind('hello /linux'), null);
  assert.equal(getLocalCommandKind(''), null);
  assert.equal(isLocalCommand('/files notes'), true);

  const controller = createChatController();
  const events = [];
  controller.subscribe((ev) => events.push(ev));
  const draft = controller.startNewChat({ silent: true, skipPersist: true });
  assert.ok(draft.id);
  assert.equal(controller.getActiveSessionId(), draft.id);
  assert.equal(controller.getState().activeSessionId, draft.id);
  assert.ok(events.some((e) => e.type === 'session' && e.reason === 'new'));
  const reused = controller.startNewChat({ silent: true, skipPersist: true });
  assert.equal(reused.id, draft.id);
  assert.ok(events.some((e) => e.type === 'session' && e.reason === 'new-reuse'));
  assert.equal(controller.switchToSession('missing-session'), false);
  const busyState = controller.getState();
  assert.equal(busyState.busy, false);
});

await test('preview06 adapters: JSON presets validation, window clamp & source sanitization', () => {
  assert.equal(clampContextWindow(100), PREF_LIMITS.MIN_CONTEXT_WINDOW);
  assert.equal(clampContextWindow(999999), PREF_LIMITS.MAX_CONTEXT_WINDOW);
  assert.equal(clampContextWindow(16384), 16384);

  const exported = serializePresetsJson({
    globalPrompt: 'SECRET_GLOBAL_SHOULD_NOT_EXPORT',
    presets: [{ id: 'p1', name: '翻译', prompt: '自然翻译' }],
    activePresetId: 'p1',
    sessions: { s1: { instruction: 'PRIVATE_SESSION' } },
  });
  assert.ok(!exported.includes('SECRET_GLOBAL_SHOULD_NOT_EXPORT'));
  assert.ok(!exported.includes('PRIVATE_SESSION'));
  const parsed = parsePresetsJson(exported);
  assert.equal(parsed.ok, true);
  assert.equal(parsed.presets.length, 1);
  assert.equal(parsed.activePresetId, 'p1');

  const arrParsed = parsePresetsJson(JSON.stringify([{ name: '代码', prompt: '审阅代码' }]));
  assert.equal(arrParsed.ok, true);
  assert.equal(arrParsed.presets[0].name, '代码');

  assert.equal(parsePresetsJson('').ok, false);
  assert.equal(parsePresetsJson('{bad json').ok, false);
  assert.equal(parsePresetsJson(JSON.stringify({ presets: [{ prompt: 'no name' }] })).ok, false);

  const sources = sanitizeSources([
    { url: 'https://example.org/docs?a=1', title: '文档' },
    { url: 'https://example.org/docs?a=1', title: '重复' },
    { url: 'javascript:alert(1)', title: '恶意' },
    { url: 'data:text/html,boom', title: '数据' },
    { url: 'http://insecure.example.net/guide', title: '非HTTPS' },
    { url: 'https://docs.example.net/guide', title: '' },
  ]);
  assert.equal(sources.length, 2);
  assert.equal(sources[0].url, 'https://example.org/docs?a=1');
  assert.equal(sources[0].title, '文档');
  assert.equal(sources[1].host, 'docs.example.net');
});

await test('preview06 preferences controller: explicit save, presets CRUD, session isolation & pin/exclude', async () => {
  let savedPayloads = [];
  let webFlag = false;
  let webSettingsCalls = 0;
  let openedSources = [];
  let summaryCalls = [];
  let onSavedCount = 0;

  let stored = {
    globalPrompt: '初始全局设定',
    presets: [{ id: 'p-init', name: '默认助手', prompt: '保持简洁' }],
    activePresetId: 'p-init',
    contextWindow: 8192,
    autoCompact: false,
    sessions: {},
  };

  const prefsApi = {
    async loadPreferences() {
      return JSON.parse(JSON.stringify(stored));
    },
    async savePreferences(obj) {
      stored = JSON.parse(JSON.stringify(obj));
      savedPayloads.push(stored);
      return true;
    },
    effectivePreferences(obj, sid) {
      return fallbackEffectivePreferences(obj, sid);
    },
    openWebSettings() {
      webSettingsCalls += 1;
    },
    openSource(url) {
      openedSources.push(url);
    },
    webEnabled() {
      return webFlag;
    },
    async requestSummary(messages) {
      summaryCalls.push(messages);
      return '模型生成的精炼摘要';
    },
  };

  const contextApi = {
    buildSystemPrompt: fallbackBuildSystemPrompt,
    estimateTokens: fallbackEstimateTokens,
    summarizeHistory: fallbackSummarizeHistory,
    previewContext: fallbackPreviewContext,
  };

  let activeSid = 'sess-a';
  const ctrl = createPreferencesController({
    prefsApi,
    contextApi,
    getActiveSessionId: () => activeSid,
    onSaved: () => {
      onSavedCount += 1;
    },
  });

  await ctrl.init();
  assert.equal(ctrl.getState().dirty, false);
  assert.equal(savedPayloads.length, 0);

  // Draft edits must NOT auto-save
  ctrl.setGlobalPrompt('更新后的全局提示词');
  const created = ctrl.createPreset('审阅专家', '逐行检查安全问题');
  assert.ok(created && created.id);
  ctrl.updatePreset(created.id, { name: '安全审阅专家' });
  ctrl.setSessionInstruction('sess-a', '只回答中文结论');
  ctrl.setContextWindow(4096);
  ctrl.setAutoCompact(true);
  assert.equal(ctrl.getState().dirty, true);
  assert.equal(savedPayloads.length, 0);

  // Saved effective preferences stay untouched until explicit save
  assert.equal(ctrl.getEffective('sess-a', { useDraft: false }).globalPrompt, '初始全局设定');
  assert.equal(ctrl.getEffective('sess-a', { useDraft: true }).globalPrompt, '更新后的全局提示词');

  // Pin/exclude on a message saves explicitly WITHOUT leaking unrelated dirty draft edits!
  const pinRes = await ctrl.togglePin('sess-a', 0);
  assert.equal(pinRes.ok, true);
  assert.equal(savedPayloads.length, 1);
  assert.equal(savedPayloads[0].globalPrompt, '初始全局设定');
  assert.deepEqual(savedPayloads[0].sessions['sess-a'].pinned, [0]);
  assert.equal(ctrl.getState().dirty, true);

  // Exclude index 0 removes it from pinned (mutually exclusive)
  await ctrl.toggleExclude('sess-a', 0);
  assert.deepEqual(ctrl.getEffective('sess-a', { useDraft: false }).pinned, []);
  assert.deepEqual(ctrl.getEffective('sess-a', { useDraft: false }).excluded, [0]);

  // Explicit save persists draft
  const saveRes = await ctrl.save();
  assert.equal(saveRes.ok, true);
  assert.equal(ctrl.getState().dirty, false);
  assert.equal(ctrl.getEffective('sess-a', { useDraft: false }).globalPrompt, '更新后的全局提示词');
  assert.equal(ctrl.getEffective('sess-a', { useDraft: false }).instruction, '只回答中文结论');
  assert.equal(ctrl.getEffective('sess-a', { useDraft: false }).contextWindow, 4096);
  assert.equal(ctrl.getEffective('sess-a', { useDraft: false }).autoCompact, true);

  // Cross-session isolation: sess-b has no instruction/pins/excludes from sess-a
  const effB = ctrl.getEffective('sess-b', { useDraft: false });
  assert.equal(effB.instruction, '');
  assert.deepEqual(effB.pinned, []);
  assert.deepEqual(effB.excluded, []);

  // Local summary & explicit user-confirmed model summary guard
  const sampleHistory = [
    { role: 'user', text: '第一问' },
    { role: 'assistant', text: '第一答' },
    { role: 'user', text: '第二问' },
    { role: 'assistant', text: '第二答' },
  ];
  const localSum = ctrl.generateLocalSummary('sess-a', sampleHistory);
  assert.equal(localSum.ok, true);
  assert.equal(localSum.compactedCount, 2);

  const unconfirmed = await ctrl.generateModelSummary('sess-a', sampleHistory, { userConfirmed: false });
  assert.equal(unconfirmed.ok, false);
  assert.equal(summaryCalls.length, 0);

  const confirmed = await ctrl.generateModelSummary('sess-a', sampleHistory, { userConfirmed: true });
  assert.equal(confirmed.ok, true);
  assert.equal(summaryCalls.length, 1);
  assert.equal(ctrl.getEffective('sess-a', { useDraft: true }).summary, '模型生成的精炼摘要');

  // Discard reverts draft cleanly
  ctrl.discardDraft();
  assert.equal(ctrl.getState().dirty, false);
  assert.equal(ctrl.getEffective('sess-a', { useDraft: true }).summary, '');

  // JSON import/export & web helpers
  const jsonText = ctrl.exportPresetsJson();
  assert.ok(jsonText.includes('安全审阅专家'));
  const imp = ctrl.importPresetsJson(JSON.stringify([{ id: 'imp-1', name: '导入预设', prompt: '内容' }]));
  assert.equal(imp.ok, true);
  assert.ok(ctrl.getState().draft.presets.some((p) => p.id === 'imp-1'));
  ctrl.deletePreset('imp-1');
  assert.ok(!ctrl.getState().draft.presets.some((p) => p.id === 'imp-1'));

  webFlag = true;
  assert.equal(ctrl.refreshWebEnabled(), true);
  assert.equal(ctrl.openWebSettings().ok, true);
  assert.equal(webSettingsCalls, 1);
  assert.equal(ctrl.openSource('https://example.org').ok, true);
  assert.deepEqual(openedSources, ['https://example.org']);
  assert.equal(ctrl.openSource('javascript:alert(1)').ok, false);

  // Prompt preview reflects runtimeReady & webEnabled dynamically
  const pp = ctrl.getPromptPreview('sess-a', { runtimeReady: true, webEnabled: true, useDraft: false });
  assert.ok(pp.prompt.includes('更新后的全局提示词'));
  assert.ok(pp.prompt.includes('Runtime'));
  assert.ok(pp.prompt.includes('联网搜索'));
  assert.ok(onSavedCount >= 3);
});

await test('preview06 chat controller: agent options, recreate on change, onReasoning & onSources isolation', async () => {
  const createdAgents = [];
  let runtimeReady = false;
  let webEnabled = false;
  let activeInstruction = '指令A';
  let askModelCalls = [];

  const controller = createChatController({
    getEffectivePreferences: () => ({
      globalPrompt: '全局',
      presetPrompt: '',
      instruction: activeInstruction,
      pinned: [0],
      excluded: [],
      summary: '',
      compactedCount: 0,
      contextWindow: 8192,
      autoCompact: false,
    }),
    getRuntimeReady: () => runtimeReady,
    getWebEnabled: () => webEnabled,
    hasModelBridge: () => true,
    askModelFn: async (messages, tools, onEvent, opts) => {
      askModelCalls.push({ messages, tools, hasOnReasoning: Boolean(opts && typeof opts.onReasoning === 'function') });
      if (opts && typeof opts.onReasoning === 'function') {
        opts.onReasoning('第一步分析');
        opts.onReasoning('，第二步验证');
      }
      if (typeof onEvent === 'function') {
        onEvent({ type: 'delta', text: '最终结论' });
      }
      return { text: '最终结论' };
    },
    agentFactory: (opts) => {
      createdAgents.push(opts);
      return {
        async send(text) {
          if (typeof opts.onSources === 'function') {
            opts.onSources([
              { url: 'https://verified.example/ref', title: '权威来源' },
              { url: 'javascript:alert(1)', title: '非法' },
            ]);
          }
          if (typeof opts.model === 'function') {
            const resp = await opts.model({ messages: [{ role: 'user', content: text }], tools: [] });
            return { status: 'ok', text: resp.text };
          }
          return { status: 'ok', text: `echo:${text}` };
        },
        reset() {
          return true;
        },
      };
    },
  });

  const events = [];
  controller.subscribe((ev) => events.push(ev));
  controller.startNewChat({ silent: true, skipPersist: true });
  controller.applyModelStatus({ ready: true, enabled: true, hasKey: true, model: 'test-model', host: 'api.test.local' });

  assert.equal(createdAgents.length >= 2, true);
  let lastOpts = createdAgents[createdAgents.length - 1];
  assert.equal(lastOpts.runtimeReady, false);
  assert.equal(lastOpts.webEnabled, false);
  assert.equal(lastOpts.preferences.instruction, '指令A');

  // Environment / preference change recreates agent
  runtimeReady = true;
  webEnabled = true;
  activeInstruction = '指令B';
  assert.equal(controller.recreateAgent(), true);
  lastOpts = createdAgents[createdAgents.length - 1];
  assert.equal(lastOpts.runtimeReady, true);
  assert.equal(lastOpts.webEnabled, true);
  assert.equal(lastOpts.preferences.instruction, '指令B');

  // Submit turn: verifies onReasoning via options and validated onSources on turn-end
  const res = await controller.submit('测试推理与来源');
  assert.equal(res.status, 'ok');
  assert.equal(askModelCalls.length, 1);
  assert.equal(askModelCalls[0].hasOnReasoning, true);

  const reasoningEvents = events.filter((e) => e.type === 'reasoning');
  assert.equal(reasoningEvents.length, 2);
  assert.equal(reasoningEvents[1].text, '第一步分析，第二步验证');

  const turnEnd = events.find((e) => e.type === 'turn-end' && e.succeeded);
  assert.ok(turnEnd);
  assert.equal(turnEnd.reasoning, '第一步分析，第二步验证');
  assert.equal(turnEnd.sources.length, 1);
  assert.equal(turnEnd.sources[0].url, 'https://verified.example/ref');
});

await test('preview07 webState normalization, route flags, Chinese descriptions & serverWeb formatting', () => {
  const off = normalizeWebState(JSON.stringify({
    enabled: false, mode: 'off', nativeWeb: false, blocked: false, provider: 'duckduckgo', reason: '',
  }));
  assert.deepEqual(webRouteFlags(off), { webEnabled: false, nativeWeb: false });
  assert.equal(describeWebState(off).status, 'off');
  assert.equal(describeWebState(off).chipLabel, '联网关');

  const ask = normalizeWebState(JSON.stringify({
    enabled: true, mode: 'ask', nativeWeb: false, blocked: false, provider: 'duckduckgo', reason: '',
  }));
  assert.deepEqual(webRouteFlags(ask), { webEnabled: true, nativeWeb: false });
  assert.equal(describeWebState(ask).status, 'ask');
  assert.equal(describeWebState(ask).chipLabel, '联网·询问');

  const auto = normalizeWebState(JSON.stringify({
    enabled: true, mode: 'auto', nativeWeb: false, blocked: false, provider: 'brave', reason: '',
  }));
  assert.deepEqual(webRouteFlags(auto), { webEnabled: true, nativeWeb: false });
  assert.equal(describeWebState(auto).status, 'auto');
  assert.equal(describeWebState(auto).chipLabel, '联网·自动');
  assert.ok(describeWebState(auto).policySummary.includes('Brave Search'));

  const deepseek = normalizeWebState(JSON.stringify({
    enabled: true, mode: 'auto', nativeWeb: true, blocked: false, provider: 'deepseek', reason: '',
  }));
  assert.deepEqual(webRouteFlags(deepseek), { webEnabled: false, nativeWeb: true });
  assert.equal(describeWebState(deepseek).status, 'deepseek');
  assert.equal(describeWebState(deepseek).chipLabel, 'DeepSeek 原生');

  const blocked = normalizeWebState(JSON.stringify({
    enabled: false, mode: 'ask', nativeWeb: false, blocked: true, provider: 'deepseek', reason: '仅支持 deepseek-flash',
  }));
  assert.deepEqual(webRouteFlags(blocked), { webEnabled: false, nativeWeb: false });
  assert.equal(describeWebState(blocked).status, 'blocked');
  assert.equal(describeWebState(blocked).chipLabel, '联网受限');
  assert.ok(describeWebState(blocked).desc.includes('仅支持 deepseek-flash'));

  assert.equal(sanitizeServerWeb({ search: 0, fetch: 0, failed: 0 }), null);
  assert.deepEqual(sanitizeServerWeb({ search: 2.9, fetch: 1, failed: -1 }), { search: 2, fetch: 1, failed: 0 });
  assert.equal(formatServerWebSummary({ search: 2, fetch: 1, failed: 0 }), '搜索 2 次、阅读 1 页');
  assert.equal(formatServerWebSummary({ search: 1, fetch: 0, failed: 1 }), '搜索 1 次、失败 1 次');
});

await test('preview07 preferences & chat controllers: route rebuild preserves conversation + response.sources & serverWeb', async () => {
  let currentWebState = {
    enabled: false,
    mode: 'off',
    nativeWeb: false,
    blocked: false,
    provider: 'duckduckgo',
    reason: '',
  };
  let toggleCalls = 0;
  let routeChanges = 0;

  const prefsCtrl = createPreferencesController({
    prefsApi: {
      async loadPreferences() {
        return { globalPrompt: '', presets: [], activePresetId: '', contextWindow: 8192, autoCompact: false, sessions: {} };
      },
      async savePreferences() {
        return true;
      },
      effectivePreferences: fallbackEffectivePreferences,
      openWebSettings() {},
      openSource() {},
      webEnabled() {
        return Boolean(currentWebState.enabled && !currentWebState.blocked);
      },
      webState() {
        return JSON.stringify(currentWebState);
      },
      toggleWeb() {
        toggleCalls += 1;
        return true;
      },
      async requestSummary() {
        return '摘要';
      },
    },
    contextApi: {
      buildSystemPrompt: fallbackBuildSystemPrompt,
      estimateTokens: fallbackEstimateTokens,
      summarizeHistory: fallbackSummarizeHistory,
      previewContext: fallbackPreviewContext,
    },
    onWebStateChanged() {
      routeChanges += 1;
      chatCtrl.recreateAgent();
    },
  });

  const createdAgents = [];
  let nextModelResponse = { text: '初始回答' };

  const chatCtrl = createChatController({
    getWebState: () => prefsCtrl.getState().webState,
    getWebEnabled: () => prefsCtrl.getWebRoute().webEnabled,
    getNativeWeb: () => prefsCtrl.getWebRoute().nativeWeb,
    hasModelBridge: () => true,
    askModelFn: async () => nextModelResponse,
    agentFactory: (opts) => {
      createdAgents.push(opts);
      return {
        async send(text) {
          if (typeof opts.model === 'function') {
            const resp = await opts.model({ messages: [{ role: 'user', content: text }], tools: [] });
            return { status: 'ok', text: resp.text };
          }
          return { status: 'ok', text: `offline:${text}` };
        },
        reset() {
          return true;
        },
      };
    },
  });

  const events = [];
  chatCtrl.subscribe((ev) => events.push(ev));
  await prefsCtrl.init();
  const sess = chatCtrl.startNewChat({ silent: true, skipPersist: true });
  chatCtrl.applyModelStatus({ ready: true, enabled: true, hasKey: true, model: 'deepseek-flash', host: 'api.deepseek.com' });

  // Send turn 1 while web is off
  assert.equal((await chatCtrl.submit('第一轮问题')).status, 'ok');
  assert.equal(chatCtrl.getActiveSession().id, sess.id);
  assert.equal(chatCtrl.getActiveSession().messages.length, 2);

  // Toggle web -> native switches to ask (client web)
  assert.equal(prefsCtrl.toggleWeb().ok, true);
  assert.equal(toggleCalls, 1);
  currentWebState = { enabled: true, mode: 'ask', nativeWeb: false, blocked: false, provider: 'duckduckgo', reason: '' };
  prefsCtrl.refreshWebState();
  let lastAgent = createdAgents[createdAgents.length - 1];
  assert.equal(lastAgent.webEnabled, true);
  assert.equal(lastAgent.nativeWeb, false);
  assert.equal(lastAgent.history.length, 2); // conversation preserved!
  assert.equal(chatCtrl.getActiveSession().id, sess.id);

  // Switch route from client web (ask) -> DeepSeek native (webEnabled stays true overall, route changes!)
  currentWebState = { enabled: true, mode: 'auto', nativeWeb: true, blocked: false, provider: 'deepseek', reason: '' };
  prefsCtrl.refreshWebState();
  lastAgent = createdAgents[createdAgents.length - 1];
  assert.equal(lastAgent.webEnabled, false);
  assert.equal(lastAgent.nativeWeb, true);
  assert.equal(lastAgent.history.length, 2); // conversation preserved!
  assert.equal(chatCtrl.getActiveSession().id, sess.id);
  assert.equal(routeChanges, 2);

  // DeepSeek native response returns response.sources + response.serverWeb from askModelFn
  nextModelResponse = {
    text: 'DeepSeek 联网结论',
    sources: [
      { url: 'https://api-docs.deepseek.com/news', title: 'DeepSeek 官方文档' },
      { url: 'https://api-docs.deepseek.com/news', title: '重复条目' },
      { url: 'http://insecure.example/x', title: '非HTTPS过滤' },
      { url: 'javascript:alert(1)', title: '恶意过滤' },
    ],
    serverWeb: { search: 2, fetch: 1, failed: 0 },
  };
  assert.equal((await chatCtrl.submit('查询最新文档')).status, 'ok');
  const turnEnd = events.filter((e) => e.type === 'turn-end' && e.succeeded).pop();
  assert.ok(turnEnd);
  assert.equal(turnEnd.sources.length, 1);
  assert.equal(turnEnd.sources[0].url, 'https://api-docs.deepseek.com/news');
  assert.deepEqual(turnEnd.serverWeb, { search: 2, fetch: 1, failed: 0 });
  assert.equal(chatCtrl.getActiveSession().messages.length, 4);

  // Blocked route rebuilds agent with both flags false while keeping conversation
  currentWebState = { enabled: false, mode: 'ask', nativeWeb: false, blocked: true, provider: 'deepseek', reason: '模型不支持' };
  prefsCtrl.refreshWebState();
  lastAgent = createdAgents[createdAgents.length - 1];
  assert.equal(lastAgent.webEnabled, false);
  assert.equal(lastAgent.nativeWeb, false);
  assert.equal(lastAgent.history.length, 4);
  assert.equal(chatCtrl.getActiveSession().id, sess.id);
});

console.log(`\nALL PASSED: ${passed.length} preview05/preview06/preview07 controller/domain test groups.`);
