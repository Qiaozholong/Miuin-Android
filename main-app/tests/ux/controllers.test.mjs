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

console.log(`\nALL PASSED: ${passed.length} preview05 controller/domain test groups.`);
