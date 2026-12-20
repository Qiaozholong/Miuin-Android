/**
 * Core single-turn execution loop.
 * Reused from Miuin 0.8.0-beta miuin-harness/src/core/loop.mjs (MIT).
 * Adapted from mini-harness src/agent.mjs (AgentSession.run): preserves message
 * ordering, tool-result pairing, model-call limit, and usage accumulation while
 * omitting metrics, pricing, and snapshot/fork dependencies.
 * Runtime-agnostic standard ESM.
 */

import {
  DEFAULT_MAX_MODEL_CALLS,
  DEFAULT_MAX_TOOL_CALLS_PER_BATCH,
  STATUS,
  ERROR_CODE,
  isPlainObject,
  deepClone,
  createError,
  sanitizeErrorMessage,
  buildToolErrorContent,
  validateModelResponse,
  validateToolCallBatch
} from './protocol.js';
import { createUsageTracker } from './usage.js';

/**
 * Builds a deep-cloned flat message array with system always first.
 * @param {string | undefined} system
 * @param {Array<Array<object>>} committedTurns
 * @param {Array<object> | null} [draftTurn]
 * @returns {Array<object>}
 */
export function buildMessageSnapshot(system, committedTurns, draftTurn = null) {
  const messages = [];

  if (typeof system === 'string' && system.length > 0) {
    messages.push({ role: 'system', content: system });
  }

  for (let i = 0; i < committedTurns.length; i += 1) {
    const turn = committedTurns[i];
    for (let j = 0; j < turn.length; j += 1) {
      messages.push(deepClone(turn[j]));
    }
  }

  if (Array.isArray(draftTurn)) {
    for (let i = 0; i < draftTurn.length; i += 1) {
      messages.push(deepClone(draftTurn[i]));
    }
  }

  return messages;
}

/**
 * Evaluates the optional beforeTool permission hook.
 * Returning undefined, null, true, { allow: true }, or { ok: true } permits execution.
 * Returning false, { allow: false }, { ok: false }, an unrecognized value, or throwing denies it.
 * @param {Function | undefined} beforeTool
 * @param {{ id: string, name: string, args: object, modelCallIndex: number, batchIndex: number }} ctx
 * @returns {Promise<{ allow: true } | { allow: false, message: string }>}
 */
async function evaluateBeforeTool(beforeTool, ctx) {
  if (typeof beforeTool !== 'function') {
    return { allow: true };
  }

  try {
    const verdict = await beforeTool(ctx);

    if (verdict === undefined || verdict === null || verdict === true) {
      return { allow: true };
    }

    if (verdict === false) {
      return {
        allow: false,
        message: `Tool "${ctx.name}" execution rejected by beforeTool`
      };
    }

    if (isPlainObject(verdict)) {
      if (verdict.allow !== false && verdict.ok !== false && (verdict.allow === true || verdict.ok === true)) {
        return { allow: true };
      }
      if (verdict.allow === false || verdict.ok === false) {
        return {
          allow: false,
          message: sanitizeErrorMessage(
            verdict.reason ?? verdict.message,
            `Tool "${ctx.name}" execution rejected by beforeTool`
          )
        };
      }
    }

    return {
      allow: false,
      message: `Tool "${ctx.name}" beforeTool hook returned an invalid verdict`
    };
  } catch (err) {
    return {
      allow: false,
      message: sanitizeErrorMessage(
        err,
        `Tool "${ctx.name}" execution rejected by beforeTool`
      )
    };
  }
}

/**
 * Invokes the optional afterTool hook once after an actual tool execution.
 * Hook exceptions are isolated so they never corrupt tool results or leak stack traces.
 * @param {Function | undefined} afterTool
 * @param {object} ctx
 */
async function invokeAfterTool(afterTool, ctx) {
  if (typeof afterTool !== 'function') {
    return;
  }

  try {
    await afterTool(ctx);
  } catch {
    // Intentionally suppressed per minimal-core safety policy.
  }
}

/**
 * Executes a single validated tool call under strict permission & error rules.
 * Order: registry lookup -> tool.validate(args) -> beforeTool -> execute -> afterTool.
 * @param {object} params
 * @returns {Promise<object>} Paired tool message
 */
async function executeSingleToolCall({
  call,
  registry,
  beforeTool,
  afterTool,
  modelCallIndex,
  batchIndex
}) {
  const tool = registry.get(call.name);
  if (!tool) {
    return {
      role: 'tool',
      toolCallId: call.id,
      name: call.name,
      isError: true,
      content: buildToolErrorContent(
        ERROR_CODE.UNKNOWN_TOOL,
        'Unknown tool'
      )
    };
  }

  const argCheck = registry.validateArgs(tool, call.args);
  if (!argCheck.ok) {
    return {
      role: 'tool',
      toolCallId: call.id,
      name: call.name,
      isError: true,
      content: buildToolErrorContent(
        ERROR_CODE.INVALID_TOOL_ARGS,
        argCheck.message
      )
    };
  }

  const beforeCheck = await evaluateBeforeTool(beforeTool, {
    id: call.id,
    name: call.name,
    args: deepClone(call.args),
    modelCallIndex,
    batchIndex
  });

  if (!beforeCheck.allow) {
    return {
      role: 'tool',
      toolCallId: call.id,
      name: call.name,
      isError: true,
      content: buildToolErrorContent(
        ERROR_CODE.TOOL_REJECTED,
        beforeCheck.message
      )
    };
  }

  try {
    const rawResult = await tool.execute(deepClone(call.args), {
      id: call.id,
      name: call.name,
      modelCallIndex,
      batchIndex
    });

    const clonedResult = deepClone(rawResult);

    await invokeAfterTool(afterTool, {
      id: call.id,
      name: call.name,
      args: deepClone(call.args),
      ok: true,
      result: deepClone(clonedResult),
      modelCallIndex,
      batchIndex
    });

    return {
      role: 'tool',
      toolCallId: call.id,
      name: call.name,
      isError: false,
      content: clonedResult
    };
  } catch (err) {
    const toolError = createError(
      ERROR_CODE.TOOL_EXECUTION_ERROR,
      sanitizeErrorMessage(err, 'Tool execution failed')
    );

    await invokeAfterTool(afterTool, {
      id: call.id,
      name: call.name,
      args: deepClone(call.args),
      ok: false,
      error: deepClone(toolError),
      modelCallIndex,
      batchIndex
    });

    return {
      role: 'tool',
      toolCallId: call.id,
      name: call.name,
      isError: true,
      content: { error: toolError }
    };
  }
}

/**
 * Runs one complete user turn against the model port and tool registry.
 * Does not mutate committedTurns; returns draftTurn only when status === 'ok'.
 * @param {object} params
 * @returns {Promise<{ status: string, text: string, usage: object, error?: object, draftTurn: Array<object> | null }>}
 */
export async function runConversationTurn({
  system,
  committedTurns,
  userText,
  model,
  registry,
  beforeTool,
  afterTool,
  maxModelCalls = DEFAULT_MAX_MODEL_CALLS,
  maxToolCallsPerBatch = DEFAULT_MAX_TOOL_CALLS_PER_BATCH
}) {
  const usageTracker = createUsageTracker();
  const draftTurn = [{ role: 'user', content: userText }];
  const usedIdsInTurn = new Set();

  let modelCalls = 0;

  while (modelCalls < maxModelCalls) {
    modelCalls += 1;

    const requestMessages = buildMessageSnapshot(system, committedTurns, draftTurn);
    const requestTools = registry.describe();

    usageTracker.begin();
    let rawResponse;
    try {
      rawResponse = await model({
        messages: requestMessages,
        tools: requestTools
      });
    } catch (err) {
      usageTracker.finish();
      return {
        status: STATUS.MODEL_ERROR,
        text: '',
        usage: usageTracker.snapshot(),
        error: createError(
          ERROR_CODE.MODEL_FAILED,
          sanitizeErrorMessage(err, 'Model request failed')
        ),
        draftTurn: null
      };
    }

    usageTracker.finish(isPlainObject(rawResponse) ? rawResponse.usage : undefined);
    const parsed = validateModelResponse(rawResponse);
    if (!parsed.ok) {
      return {
        status: STATUS.PROTOCOL_ERROR,
        text: '',
        usage: usageTracker.snapshot(),
        error: parsed.error,
        draftTurn: null
      };
    }

    const { text, toolCalls } = parsed.value;

    // Final assistant reply without tool calls: complete the turn.
    if (toolCalls.length === 0) {
      draftTurn.push({
        role: 'assistant',
        content: text
      });

      return {
        status: STATUS.OK,
        text,
        usage: usageTracker.snapshot(),
        draftTurn
      };
    }

    // Validate the whole tool-call batch before executing any tool.
    const batchCheck = validateToolCallBatch(toolCalls, {
      maxBatchSize: maxToolCallsPerBatch,
      usedIdsInTurn
    });

    if (!batchCheck.ok) {
      return {
        status: STATUS.PROTOCOL_ERROR,
        text: '',
        usage: usageTracker.snapshot(),
        error: batchCheck.error,
        draftTurn: null
      };
    }

    // Guard the final allowed model request: do not execute tools whose results cannot be sent back.
    if (modelCalls >= maxModelCalls) {
      return {
        status: STATUS.LIMIT,
        text: '',
        usage: usageTracker.snapshot(),
        error: createError(
          ERROR_CODE.MODEL_CALL_LIMIT,
          `Model still requested tools on call ${modelCalls} of ${maxModelCalls}`
        ),
        draftTurn: null
      };
    }

    for (let i = 0; i < batchCheck.calls.length; i += 1) {
      usedIdsInTurn.add(batchCheck.calls[i].id);
    }

    draftTurn.push({
      role: 'assistant',
      content: text,
      toolCalls: deepClone(batchCheck.calls)
    });

    // Execute all calls in declared order serially.
    for (let batchIndex = 0; batchIndex < batchCheck.calls.length; batchIndex += 1) {
      const toolMessage = await executeSingleToolCall({
        call: batchCheck.calls[batchIndex],
        registry,
        beforeTool,
        afterTool,
        modelCallIndex: modelCalls,
        batchIndex
      });
      draftTurn.push(toolMessage);
    }
  }

  return {
    status: STATUS.LIMIT,
    text: '',
    usage: usageTracker.snapshot(),
    error: createError(
      ERROR_CODE.MODEL_CALL_LIMIT,
      `Reached maxModelCalls limit (${maxModelCalls})`
    ),
    draftTurn: null
  };
}
