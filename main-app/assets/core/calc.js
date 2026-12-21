/**
 * Safe arithmetic expression evaluator.
 * Recursive-descent parser; never performs script/string evaluation or
 * accesses host globals. Bounded length, token count, and nesting depth.
 * Runtime-agnostic standard ESM.
 */

export const CALC_MAX_EXPRESSION_CHARS = 512;

const MAX_TOKENS = 256;
const MAX_DEPTH = 64;

const FUNCTIONS = Object.freeze({
  sqrt: { minArgs: 1, maxArgs: 1 },
  abs: { minArgs: 1, maxArgs: 1 },
  round: { minArgs: 1, maxArgs: 1 },
  floor: { minArgs: 1, maxArgs: 1 },
  ceil: { minArgs: 1, maxArgs: 1 },
  pow: { minArgs: 2, maxArgs: 2 },
  min: { minArgs: 1, maxArgs: 16 },
  max: { minArgs: 1, maxArgs: 16 }
});

function calcError(code, message) {
  const err = new Error(message);
  err.code = code;
  err.safeText = message;
  return err;
}

function isDigit(ch) {
  return ch >= '0' && ch <= '9';
}

function isIdentStart(ch) {
  return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch === '_';
}

function isIdentPart(ch) {
  return isIdentStart(ch) || isDigit(ch);
}

function tokenize(source) {
  const tokens = [];
  let i = 0;
  const len = source.length;
  while (i < len) {
    const ch = source.charAt(i);
    if (ch === ' ' || ch === '\t') {
      i += 1;
      continue;
    }
    if (isDigit(ch) || (ch === '.' && i + 1 < len && isDigit(source.charAt(i + 1)))) {
      const start = i;
      let seenDot = false;
      while (i < len) {
        const c = source.charAt(i);
        if (isDigit(c)) {
          i += 1;
        } else if (c === '.' && !seenDot) {
          seenDot = true;
          i += 1;
        } else {
          break;
        }
      }
      if (i < len && (source.charAt(i) === 'e' || source.charAt(i) === 'E')) {
        let j = i + 1;
        if (j < len && (source.charAt(j) === '+' || source.charAt(j) === '-')) j += 1;
        if (j < len && isDigit(source.charAt(j))) {
          i = j + 1;
          while (i < len && isDigit(source.charAt(i))) i += 1;
        }
      }
      const raw = source.slice(start, i);
      const value = Number(raw);
      if (!Number.isFinite(value)) {
        throw calcError('CALC_INVALID_NUMBER', '表达式中的数字无效或超出范围。');
      }
      tokens.push({ type: 'number', value });
    } else if (isIdentStart(ch)) {
      const start = i;
      i += 1;
      while (i < len && isIdentPart(source.charAt(i))) i += 1;
      tokens.push({ type: 'ident', value: source.slice(start, i).toLowerCase() });
    } else if ('+-*/%^(),'.includes(ch)) {
      tokens.push({ type: 'op', value: ch });
      i += 1;
    } else {
      throw calcError('CALC_INVALID_CHAR', '表达式包含不支持的字符。');
    }
    if (tokens.length > MAX_TOKENS) {
      throw calcError('CALC_TOO_COMPLEX', '表达式过长或过于复杂。');
    }
  }
  return tokens;
}

function checkValue(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    throw calcError('CALC_OUT_OF_RANGE', '计算结果超出范围。');
  }
  return value;
}

function applyFunction(name, args) {
  const spec = FUNCTIONS[name];
  if (!spec) {
    throw calcError('CALC_UNKNOWN_FUNCTION', '表达式包含不支持的函数或名称。');
  }
  if (args.length < spec.minArgs || args.length > spec.maxArgs) {
    throw calcError('CALC_ARGS', '函数参数数量无效。');
  }
  for (const arg of args) {
    if (typeof arg !== 'number' || !Number.isFinite(arg)) {
      throw calcError('CALC_OUT_OF_RANGE', '函数参数超出范围。');
    }
  }
  let result;
  switch (name) {
    case 'sqrt':
      if (args[0] < 0) throw calcError('CALC_DOMAIN', 'sqrt 的参数不能为负数。');
      result = Math.sqrt(args[0]);
      break;
    case 'abs':
      result = Math.abs(args[0]);
      break;
    case 'round':
      result = Math.round(args[0]);
      break;
    case 'floor':
      result = Math.floor(args[0]);
      break;
    case 'ceil':
      result = Math.ceil(args[0]);
      break;
    case 'pow':
      result = Math.pow(args[0], args[1]);
      break;
    case 'min':
      result = Math.min.apply(null, args);
      break;
    case 'max':
      result = Math.max.apply(null, args);
      break;
    default:
      throw calcError('CALC_UNKNOWN_FUNCTION', '表达式包含不支持的函数或名称。');
  }
  return checkValue(result);
}

function evaluateTokens(tokens) {
  let index = 0;

  function peek() {
    return index < tokens.length ? tokens[index] : null;
  }

  function take() {
    const token = peek();
    if (token) index += 1;
    return token;
  }

  function expectOp(value) {
    const token = take();
    if (!token || token.type !== 'op' || token.value !== value) {
      throw calcError('CALC_SYNTAX', '表达式格式无效或括号不匹配。');
    }
  }

  function parseExpression(depth) {
    if (depth > MAX_DEPTH) {
      throw calcError('CALC_TOO_COMPLEX', '表达式嵌套过深。');
    }
    return parseAdditive(depth);
  }

  function parseAdditive(depth) {
    let left = parseMultiplicative(depth);
    for (;;) {
      const token = peek();
      if (!token || token.type !== 'op' || (token.value !== '+' && token.value !== '-')) break;
      take();
      const right = parseMultiplicative(depth);
      left = checkValue(token.value === '+' ? left + right : left - right);
    }
    return left;
  }

  function parseMultiplicative(depth) {
    let left = parseUnary(depth);
    for (;;) {
      const token = peek();
      if (!token || token.type !== 'op' || (token.value !== '*' && token.value !== '/' && token.value !== '%')) {
        break;
      }
      take();
      const right = parseUnary(depth);
      if ((token.value === '/' || token.value === '%') && right === 0) {
        throw calcError('CALC_DIV_ZERO', '除数不能为 0。');
      }
      let next;
      if (token.value === '*') next = left * right;
      else if (token.value === '/') next = left / right;
      else next = left % right;
      left = checkValue(next);
    }
    return left;
  }

  function parseUnary(depth) {
    const token = peek();
    if (token && token.type === 'op' && (token.value === '+' || token.value === '-')) {
      take();
      const operand = parseUnary(depth + 1);
      return checkValue(token.value === '-' ? -operand : operand);
    }
    return parsePower(depth);
  }

  function parsePower(depth) {
    const base = parsePrimary(depth);
    const token = peek();
    if (token && token.type === 'op' && token.value === '^') {
      take();
      const exponent = parseUnary(depth + 1);
      return checkValue(Math.pow(base, exponent));
    }
    return base;
  }

  function parsePrimary(depth) {
    const token = take();
    if (!token) {
      throw calcError('CALC_SYNTAX', '表达式格式无效。');
    }
    if (token.type === 'number') {
      return checkValue(token.value);
    }
    if (token.type === 'ident') {
      const name = token.value;
      const next = peek();
      if (next && next.type === 'op' && next.value === '(') {
        take();
        const args = [];
        if (peek() && peek().type === 'op' && peek().value === ')') {
          take();
        } else {
          for (;;) {
            args.push(parseExpression(depth + 1));
            const sep = take();
            if (!sep || sep.type !== 'op') {
              throw calcError('CALC_SYNTAX', '函数调用格式无效。');
            }
            if (sep.value === ')') break;
            if (sep.value !== ',' || args.length > 16) {
              throw calcError('CALC_SYNTAX', '函数调用格式无效。');
            }
          }
        }
        return applyFunction(name, args);
      }
      if (name === 'pi') return Math.PI;
      if (name === 'e') return Math.E;
      throw calcError('CALC_UNKNOWN_NAME', '表达式包含不支持的名称或函数。');
    }
    if (token.type === 'op' && token.value === '(') {
      const value = parseExpression(depth + 1);
      const close = take();
      if (!close || close.type !== 'op' || close.value !== ')') {
        throw calcError('CALC_SYNTAX', '括号不匹配。');
      }
      return value;
    }
    throw calcError('CALC_SYNTAX', '表达式格式无效。');
  }

  const value = parseExpression(0);
  if (index !== tokens.length) {
    throw calcError('CALC_SYNTAX', '表达式格式无效。');
  }
  return value;
}

/**
 * Evaluates a bounded arithmetic expression without script evaluation.
 * Throws an Error with `code` and `safeText` (Chinese) on invalid input.
 * @param {string} expression
 * @returns {number}
 */
export function evaluateExpression(expression) {
  if (typeof expression !== 'string') {
    throw calcError('CALC_INVALID_INPUT', '表达式必须是文本。');
  }
  if (expression.length > CALC_MAX_EXPRESSION_CHARS) {
    throw calcError('CALC_TOO_LONG', '表达式过长（最多 512 字符）。');
  }
  const trimmed = expression.trim();
  if (trimmed.length === 0) {
    throw calcError('CALC_INVALID_INPUT', '表达式不能为空。');
  }
  if (/[\u0000-\u001F\u007F]/.test(expression)) {
    throw calcError('CALC_INVALID_CHAR', '表达式包含不支持的控制字符。');
  }
  const tokens = tokenize(trimmed);
  if (tokens.length === 0) {
    throw calcError('CALC_INVALID_INPUT', '表达式不能为空。');
  }
  const result = evaluateTokens(tokens);
  return result === 0 ? 0 : result;
}
