// Offline mock MiuinHost for preview05 tool-client/integration tests.
// No network, credentials, DOM rendering, or real device access.

const encoder = new TextEncoder();

function utf8Bytes(text) {
  return encoder.encode(String(text)).length;
}

function errorResponse(message) {
  return { __response: { ok: false, error: message } };
}

function defaultPolicy() {
  return {
    mode: 'strict',
    timeoutSeconds: 60,
    maxModelCalls: 24,
    maxToolCalls: 16,
    grants: {},
    runtimeReady: true,
  };
}

function listDirectChildren(files, dirPath) {
  const prefix = dirPath ? `${dirPath}/` : '';
  const entries = [];
  const seenDirs = new Set();
  for (const filePath of Object.keys(files)) {
    if (!filePath.startsWith(prefix)) continue;
    const rest = filePath.slice(prefix.length);
    if (!rest) continue;
    const slash = rest.indexOf('/');
    if (slash === -1) {
      entries.push({
        name: rest,
        path: filePath,
        type: 'file',
        size: utf8Bytes(files[filePath]),
      });
    } else {
      const dirName = rest.slice(0, slash);
      const dirEntryPath = prefix + dirName;
      if (!seenDirs.has(dirEntryPath)) {
        seenDirs.add(dirEntryPath);
        entries.push({ name: dirName, path: dirEntryPath, type: 'dir', size: 0 });
      }
    }
  }
  entries.sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
  return entries;
}

export function createMockHost(options = {}) {
  const calls = [];
  const cancelled = [];
  const handlers = options.handlers || {};
  const state = {
    files: Object.assign({}, options.files || {}),
    answer: options.answer !== undefined ? options.answer : '好的，按这个来。',
    importPath: options.importPath || 'imported.txt',
    importSize: options.importSize !== undefined ? options.importSize : 5,
    policy: Object.assign(defaultPolicy(), options.policy || {}),
  };

  function defaultToolHandler(tool, args) {
    switch (tool) {
      case 'tool_policy':
      case 'manage_policy':
        return Object.assign({}, state.policy, { grants: Object.assign({}, state.policy.grants) });
      case 'session_changed':
        return {};
      case 'list_directory': {
        const path = typeof args.path === 'string' ? args.path : '';
        if (path && !Object.keys(state.files).some((f) => f.startsWith(`${path}/`))) {
          return errorResponse('目录不存在。');
        }
        const entries = listDirectChildren(state.files, path);
        const offset = typeof args.offset === 'number' && args.offset > 0 ? args.offset : 0;
        return { entries };
      }
      case 'read_file': {
        const path = args && args.path;
        if (!Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('文件不存在。');
        }
        const full = state.files[path];
        const offset = typeof args.offset === 'number' ? args.offset : 0;
        const limit = typeof args.limit === 'number' ? args.limit : full.length;
        const text = full.slice(offset, offset + limit);
        return { text, size: utf8Bytes(full) };
      }
      case 'file_info': {
        const path = args && args.path;
        if (Object.prototype.hasOwnProperty.call(state.files, path)) {
          return { path, type: 'file', size: utf8Bytes(state.files[path]), modifiedMs: 1700000000000 };
        }
        if (path === '' || Object.keys(state.files).some((f) => f.startsWith(`${path}/`))) {
          return { path: path || '', type: 'dir', size: 0, modifiedMs: 1700000000000 };
        }
        return errorResponse('路径不存在。');
      }
      case 'search_files': {
        const path = args && typeof args.path === 'string' ? args.path : '';
        const query = args && args.query;
        const matches = Object.keys(state.files)
          .filter((f) => (path ? f.startsWith(`${path}/`) : true) && f.includes(query))
          .map((f) => ({ path: f }));
        return { matches, truncated: false };
      }
      case 'grep': {
        const path = args && typeof args.path === 'string' ? args.path : '';
        const query = args && args.query;
        const matches = [];
        for (const [filePath, text] of Object.entries(state.files)) {
          if (path && !filePath.startsWith(`${path}/`)) continue;
          const lines = text.split('\n');
          for (let i = 0; i < lines.length; i += 1) {
            if (lines[i].includes(query)) {
              matches.push({ path: filePath, line: i + 1, text: lines[i] });
            }
          }
        }
        return { matches, truncated: false };
      }
      case 'write_file': {
        const path = args && args.path;
        if (Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('同名文件已存在。');
        }
        state.files[path] = args.text;
        return { path, size: utf8Bytes(args.text) };
      }
      case 'edit_file': {
        const path = args && args.path;
        if (!Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('文件不存在。');
        }
        const oldText = args.oldText;
        const count = state.files[path].split(oldText).length - 1;
        if (count === 0) return errorResponse('未找到匹配的文本。');
        if (count > 1) return errorResponse('匹配内容不唯一，请提供更精确的 oldText。');
        state.files[path] = state.files[path].replace(oldText, args.newText);
        return { path, size: utf8Bytes(state.files[path]) };
      }
      case 'move_file': {
        const path = args && args.path;
        const to = args && args.to;
        if (!Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('源文件不存在。');
        }
        if (Object.prototype.hasOwnProperty.call(state.files, to)) {
          return errorResponse('目标文件已存在。');
        }
        state.files[to] = state.files[path];
        delete state.files[path];
        return { path, to };
      }
      case 'delete_file': {
        const path = args && args.path;
        if (!Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('文件不存在。');
        }
        delete state.files[path];
        return { path };
      }
      case 'execute_python': {
        const code = args && args.code;
        if (typeof code === 'string' && code.includes('print(6*7)')) {
          return { output: '42\n[exit code: 0]', exitCode: 0 };
        }
        if (typeof code === 'string' && code.includes('raise')) {
          return { output: 'ValueError\n[exit code: 1]', exitCode: 1 };
        }
        return { output: 'ok\n[exit code: 0]', exitCode: 0 };
      }
      case 'linux_shell': {
        const command = args && args.command;
        if (command === 'uname -m') {
          return { output: 'aarch64\n[exit code: 0]', exitCode: 0 };
        }
        return { output: `${command}:ok\n[exit code: 0]`, exitCode: 0 };
      }
      case 'get_environment':
        return { platform: 'linux', python: '3.12.3', workspace: '/workspace' };
      case 'ask_user':
        return { answer: state.answer };
      case 'import_file':
        return { path: state.importPath, size: state.importSize };
      case 'export_file':
        return { path: args && typeof args.path === 'string' ? args.path : 'exported.txt' };
      case 'web_search': {
        const query = args && typeof args.query === 'string' ? args.query : '';
        return {
          results: [
            {
              title: `示例搜索结果：${query}`,
              url: 'https://example.org/docs/guide',
              snippet: '这是离线模拟返回的公开网页摘要。',
            },
          ],
        };
      }
      case 'web_fetch': {
        const url = args && typeof args.url === 'string' ? args.url : 'https://example.org/docs/guide';
        return {
          url,
          title: '示例文档页面',
          text: '这是离线模拟抓取的网页正文文本。',
          truncated: false,
        };
      }
      case 'download_file': {
        const path = args && args.path;
        if (Object.prototype.hasOwnProperty.call(state.files, path)) {
          return errorResponse('同名文件已存在，仅支持创建新文件。');
        }
        const content = `downloaded:${args && args.url ? args.url : ''}`;
        state.files[path] = content;
        return { path, size: utf8Bytes(content) };
      }
      default:
        return errorResponse('未知工具。');
    }
  }

  function toolRequest(id, sessionId, tool, argsJson) {
    let args = null;
    try {
      args = JSON.parse(argsJson);
    } catch (_) {
      args = null;
    }
    const call = { id, sessionId, tool, argsJson, args };
    calls.push(call);
    const finish = (response) => {
      const invoke = () => {
        if (typeof window !== 'undefined' && typeof window.onMiuinResult === 'function') {
          window.onMiuinResult(id, response);
        }
      };
      if (options.sync) invoke();
      else queueMicrotask(invoke);
    };
    let result;
    try {
      const handler = Object.prototype.hasOwnProperty.call(handlers, tool)
        ? handlers[tool]
        : null;
      result = handler
        ? handler(args, call, state)
        : defaultToolHandler(tool, args);
    } catch (err) {
      finish({ ok: false, error: '宿主内部错误。' });
      return;
    }
    if (result && result.__pending) {
      call.respond = finish;
      return;
    }
    if (result && result.__response) {
      finish(result.__response);
      return;
    }
    finish({ ok: true, value: result });
  }

  return {
    host: {
      toolRequest,
      cancel(id) {
        cancelled.push(id);
      },
    },
    calls,
    cancelled,
    state,
  };
}
