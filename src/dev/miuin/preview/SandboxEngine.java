package dev.miuin.preview;

import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.CompilerEnvirons;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.EcmaError;
import org.mozilla.javascript.EvaluatorException;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.JavaScriptException;
import org.mozilla.javascript.NativeJavaClass;
import org.mozilla.javascript.NativeJavaObject;
import org.mozilla.javascript.NativeJavaPackage;
import org.mozilla.javascript.Node;
import org.mozilla.javascript.Parser;
import org.mozilla.javascript.RhinoException;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Symbol;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.WrapFactory;
import org.mozilla.javascript.Wrapper;
import org.mozilla.javascript.ast.AstRoot;
import org.mozilla.javascript.ast.FunctionNode;
import org.mozilla.javascript.debug.DebugFrame;
import org.mozilla.javascript.debug.DebuggableScript;
import org.mozilla.javascript.debug.Debugger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Pure-Java restricted JavaScript execution engine built on Mozilla Rhino 1.7.15.
 *
 * Security invariants:
 * - Interpreted mode (-1) only; no dynamic JVM bytecode generation.
 * - Fresh {@code initSafeStandardObjects} global scope per execution (stateless across tasks).
 * - Unconditional deny-all {@link ClassShutter} and {@link WrapFactory} blocking all Java classes/objects.
 * - Pure JSON value passing for both input and output (no host objects or WebView bridges).
 * - AST validation preventing function-body breakout injection.
 * - Cooperative instruction observer enforcing wall-clock timeout and cancellation via non-catchable {@link Error}.
 */
public final class SandboxEngine {

    private static final String ENTRY_FUNCTION_NAME = "__miuin_entry__";
    private static final String SOURCE_NAME = "sandbox";

    private static final String[] SCRUBBED_GLOBALS = new String[] {
            "Packages", "java", "javax", "org", "com", "edu", "net",
            "JavaAdapter", "JavaImporter", "getClass", "importClass", "importPackage",
            "defineClass", "load", "loadClass", "print", "readFile", "readUrl",
            "runCommand", "spawn", "sync", "quit", "gc", "eval",
            "XML", "XMLList", "Namespace", "QName"
    };

    private static final Pattern INTERNAL_CLASS_PATTERN = Pattern.compile(
            "(?:org\\.mozilla|java|javax|sun|com\\.sun|android|dalvik|dev\\.miuin)\\.[A-Za-z0-9_.$]+"
    );

    private static final ClassShutter DENY_ALL_SHUTTER = new ClassShutter() {
        @Override
        public boolean visibleToScripts(String fullClassName) {
            return false;
        }
    };

    private static final WrapFactory DENY_JAVA_WRAP_FACTORY = new DenyJavaWrapFactory();

    /**
     * Lightweight Rhino Debugger hook that guards tail-call loops (which Rhino's interpreter
     * executes without triggering {@code observeInstructionCount}) against infinite recursion.
     */
    private static final DebugFrame ABORT_GUARD_FRAME = new DebugFrame() {
        @Override
        public void onEnter(Context cx, Scriptable activation, Scriptable thisObj, Object[] args) {
            if (cx instanceof SandboxContext) {
                ((SandboxContext) cx).onFunctionCall();
            }
        }

        @Override
        public void onLineChange(Context cx, int lineNumber) {
            if (cx instanceof SandboxContext) {
                ((SandboxContext) cx).onFunctionCall();
            }
        }

        @Override
        public void onExceptionThrown(Context cx, Throwable ex) {
        }

        @Override
        public void onExit(Context cx, boolean byThrow, Object resultOrException) {
        }

        @Override
        public void onDebuggerStatement(Context cx) {
        }
    };

    private static final Debugger ABORT_GUARD_DEBUGGER = new Debugger() {
        @Override
        public void handleCompilationDone(Context cx, DebuggableScript fnOrScript, String source) {
        }

        @Override
        public DebugFrame getFrame(Context cx, DebuggableScript fnOrScript) {
            return ABORT_GUARD_FRAME;
        }
    };

    private final SandboxContextFactory contextFactory = new SandboxContextFactory();

    /**
     * Thread-safe cooperative cancellation handle for an in-flight execution.
     */
    public static final class CancelHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        public void cancel() {
            cancelled.set(true);
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    /**
     * Non-catchable error thrown from Rhino's instruction observer so JS {@code try/catch}
     * cannot suppress timeout or cancellation.
     */
    private static final class SandboxAbortError extends Error {
        private static final long serialVersionUID = 1L;

        enum Reason {
            TIMEOUT,
            CANCELLED
        }

        final Reason reason;

        SandboxAbortError(Reason reason) {
            super(reason.name(), null, false, false);
            this.reason = reason;
        }
    }

    private static final class SandboxContext extends Context {
        private volatile long deadlineNanos;
        private volatile CancelHandle cancelHandle;
        private int callTick;

        SandboxContext(ContextFactory factory) {
            super(factory);
        }

        void configureExecution(long timeoutMs, CancelHandle handle) {
            this.deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
            this.cancelHandle = handle;
            this.callTick = 0;
        }

        void onFunctionCall() {
            if ((++callTick & 0x3F) == 0) {
                checkAbort();
            }
        }

        void checkAbort() {
            CancelHandle handle = this.cancelHandle;
            if ((handle != null && handle.isCancelled()) || Thread.currentThread().isInterrupted()) {
                throw new SandboxAbortError(SandboxAbortError.Reason.CANCELLED);
            }
            if (System.nanoTime() >= this.deadlineNanos) {
                throw new SandboxAbortError(SandboxAbortError.Reason.TIMEOUT);
            }
        }
    }

    private static final class SandboxContextFactory extends ContextFactory {
        @Override
        protected Context makeContext() {
            return new SandboxContext(this);
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            if (cx instanceof SandboxContext) {
                ((SandboxContext) cx).checkAbort();
            }
        }

        @Override
        protected boolean hasFeature(Context cx, int featureIndex) {
            switch (featureIndex) {
                case Context.FEATURE_ENHANCED_JAVA_ACCESS:
                case Context.FEATURE_E4X:
                case Context.FEATURE_ENABLE_JAVA_MAP_ACCESS:
                case Context.FEATURE_LOCATION_INFORMATION_IN_ERROR:
                case Context.FEATURE_MEMBER_EXPR_AS_FUNCTION_NAME:
                    return false;
                default:
                    return super.hasFeature(cx, featureIndex);
            }
        }
    }

    private static final class DenyJavaWrapFactory extends WrapFactory {
        DenyJavaWrapFactory() {
            setJavaPrimitiveWrap(false);
        }

        @Override
        public Object wrap(Context cx, Scriptable scope, Object obj, Class<?> staticType) {
            if (obj == null
                    || obj == Undefined.instance
                    || obj == Scriptable.NOT_FOUND
                    || obj instanceof Boolean
                    || obj instanceof Number
                    || obj instanceof CharSequence
                    || obj instanceof Symbol) {
                return obj;
            }
            if (obj instanceof Scriptable) {
                if (obj instanceof Wrapper
                        || obj instanceof NativeJavaObject
                        || obj instanceof NativeJavaClass
                        || obj instanceof NativeJavaPackage) {
                    throw new SecurityException("Java object access denied");
                }
                return obj;
            }
            throw new SecurityException("Java object wrapping is disabled");
        }

        @Override
        public Scriptable wrapNewObject(Context cx, Scriptable scope, Object obj) {
            throw new SecurityException("Java object construction is disabled");
        }

        @Override
        public Scriptable wrapAsJavaObject(
                Context cx,
                Scriptable scope,
                Object javaObject,
                Class<?> staticType
        ) {
            throw new SecurityException("Java object wrapping is disabled");
        }

        @Override
        public Scriptable wrapJavaClass(Context cx, Scriptable scope, Class<?> javaClass) {
            throw new SecurityException("Java class access is disabled");
        }
    }

    /**
     * Executes a JS function body with the default 3-second timeout.
     */
    public SandboxResult execute(String code, String inputJson) {
        return execute(code, inputJson, SandboxLimits.DEFAULT_TIMEOUT_MS, new CancelHandle());
    }

    /**
     * Executes a JS function body with explicit timeout and cooperative cancellation handle.
     */
    public SandboxResult execute(
            String code,
            String inputJson,
            long timeoutMs,
            CancelHandle cancelHandle
    ) {
        CancelHandle effectiveCancel = cancelHandle != null ? cancelHandle : new CancelHandle();
        if (effectiveCancel.isCancelled()) {
            return SandboxResult.failure("脚本执行已取消");
        }
        if (code == null || code.trim().isEmpty()) {
            return SandboxResult.failure("脚本代码不能为空");
        }
        if (SandboxLimits.exceedsUtf8Bytes(code, SandboxLimits.MAX_CODE_BYTES)) {
            return SandboxResult.failure("脚本代码超过 8 KiB 限制");
        }

        String normalizedInput = inputJson == null ? "null" : inputJson;
        if (SandboxLimits.exceedsUtf8Bytes(normalizedInput, SandboxLimits.MAX_INPUT_BYTES)) {
            return SandboxResult.failure("输入 JSON 超过 64 KiB 限制");
        }

        long clampedTimeoutMs = SandboxLimits.clampTimeoutMs(timeoutMs);

        final SandboxContext cx = (SandboxContext) contextFactory.enterContext();
        try {
            cx.setOptimizationLevel(-1);
            cx.setLanguageVersion(Context.VERSION_ES6);
            cx.setMaximumInterpreterStackDepth(SandboxLimits.MAX_INTERPRETER_STACK_DEPTH);
            cx.setInstructionObserverThreshold(SandboxLimits.INSTRUCTION_OBSERVER_THRESHOLD);
            cx.setGeneratingDebug(true);
            cx.setDebugger(ABORT_GUARD_DEBUGGER, null);
            cx.setGeneratingSource(false);
            cx.setClassShutter(DENY_ALL_SHUTTER);
            cx.setWrapFactory(DENY_JAVA_WRAP_FACTORY);
            cx.configureExecution(clampedTimeoutMs, effectiveCancel);

            cx.checkAbort();

            ScriptableObject scope = cx.initSafeStandardObjects(null, false);
            scrubGlobals(scope);

            Object parsedInput = SandboxJson.parseToRhino(
                    cx,
                    scope,
                    normalizedInput,
                    SandboxLimits.MAX_JSON_DEPTH
            );

            cx.checkAbort();

            String wrappedSource = "function " + ENTRY_FUNCTION_NAME + "(input) {\n" + code + "\n}";
            validateSingleFunctionBodyAst(cx, wrappedSource);

            Function entryFn = cx.compileFunction(scope, wrappedSource, SOURCE_NAME, 1, null);
            Scriptable thisObj = cx.newObject(scope);

            cx.checkAbort();
            Object rawResult = entryFn.call(cx, scope, thisObj, new Object[] { parsedInput });

            String valueJson = SandboxJson.stringifyFromRhino(
                    rawResult,
                    SandboxLimits.MAX_OUTPUT_BYTES,
                    SandboxLimits.MAX_JSON_DEPTH,
                    new SandboxJson.AbortChecker() {
                        @Override
                        public void checkAbort() {
                            cx.checkAbort();
                        }
                    }
            );

            return SandboxResult.success(valueJson);
        } catch (SandboxAbortError abort) {
            if (abort.reason == SandboxAbortError.Reason.CANCELLED) {
                return SandboxResult.failure("脚本执行已取消");
            }
            return SandboxResult.failure("脚本执行超时");
        } catch (SandboxJson.SandboxJsonException jsonEx) {
            return SandboxResult.failure(jsonEx.getMessage());
        } catch (SecurityException secEx) {
            return SandboxResult.failure("脚本禁止访问 Java 或宿主对象");
        } catch (EvaluatorException evalEx) {
            String msg = evalEx.getMessage();
            if (msg != null && msg.contains("Exceeded maximum stack depth")) {
                return SandboxResult.failure("脚本调用栈超出限制");
            }
            return SandboxResult.failure(formatSyntaxError(evalEx));
        } catch (EcmaError ecmaEx) {
            return SandboxResult.failure(formatEcmaError(ecmaEx));
        } catch (JavaScriptException jsEx) {
            return SandboxResult.failure(formatThrownValue(jsEx));
        } catch (RhinoException rhinoEx) {
            String msg = rhinoEx.getMessage();
            if (msg != null && msg.contains("Exceeded maximum stack depth")) {
                return SandboxResult.failure("脚本调用栈超出限制");
            }
            return SandboxResult.failure("脚本执行出错");
        } catch (StackOverflowError soe) {
            return SandboxResult.failure("脚本调用栈超出限制");
        } catch (OutOfMemoryError oom) {
            return SandboxResult.fatalFailure("脚本内存超出限制");
        } catch (Throwable t) {
            return SandboxResult.failure("脚本执行失败");
        } finally {
            Context.exit();
        }
    }

    private static void scrubGlobals(ScriptableObject scope) {
        for (String name : SCRUBBED_GLOBALS) {
            scope.delete(name);
        }
    }

    /**
     * Parses the wrapped source into a Rhino AST and verifies it contains exactly one
     * top-level {@link FunctionNode} named {@link #ENTRY_FUNCTION_NAME}.
     * This prevents breakout payloads such as {@code return 1; } (function(){})() { }.
     */
    private static void validateSingleFunctionBodyAst(Context cx, String wrappedSource) {
        CompilerEnvirons env = new CompilerEnvirons();
        env.initFromContext(cx);
        env.setGeneratingSource(false);
        Parser parser = new Parser(env);
        AstRoot root = parser.parse(wrappedSource, SOURCE_NAME, 1);
        Node first = root.getFirstChild();
        if (!(first instanceof FunctionNode) || first.getNext() != null) {
            throw new SandboxJson.SandboxJsonException("脚本语法错误：仅允许编写单个函数体");
        }
        FunctionNode fnNode = (FunctionNode) first;
        if (!ENTRY_FUNCTION_NAME.equals(fnNode.getName()) || fnNode.getParams().size() != 1) {
            throw new SandboxJson.SandboxJsonException("脚本语法错误：仅允许编写单个函数体");
        }
    }

    private static String formatSyntaxError(EvaluatorException ex) {
        int line = ex.lineNumber();
        if (line > 1) {
            return "脚本语法错误（第 " + (line - 1) + " 行）";
        }
        return "脚本语法错误";
    }

    private static String formatEcmaError(EcmaError ex) {
        String name = ex.getName();
        if ("SyntaxError".equals(name)) {
            int line = ex.lineNumber();
            if (line > 1) {
                return "脚本语法错误（第 " + (line - 1) + " 行）";
            }
            return "脚本语法错误";
        }
        if ("InternalError".equals(name)) {
            String errMsg = ex.getErrorMessage();
            if (errMsg != null && errMsg.contains("stack depth")) {
                return "脚本调用栈超出限制";
            }
        }
        String detail = sanitizeDetail(ex.getErrorMessage());
        if (name != null && !name.isEmpty() && !detail.isEmpty()) {
            return "脚本运行错误（" + sanitizeDetail(name) + "）：" + detail;
        }
        if (!detail.isEmpty()) {
            return "脚本运行错误：" + detail;
        }
        return "脚本运行错误";
    }

    private static String formatThrownValue(JavaScriptException ex) {
        Object val = ex.getValue();
        String raw = "";
        if (val instanceof CharSequence) {
            CharSequence cs = (CharSequence) val;
            int take = Math.min(cs.length(), SandboxLimits.MAX_ERROR_DETAIL_CHARS * 2);
            raw = cs.subSequence(0, take).toString();
        } else if (val instanceof Scriptable) {
            Object msgProp = ((Scriptable) val).get("message", (Scriptable) val);
            if (msgProp instanceof CharSequence) {
                CharSequence cs = (CharSequence) msgProp;
                int take = Math.min(cs.length(), SandboxLimits.MAX_ERROR_DETAIL_CHARS * 2);
                raw = cs.subSequence(0, take).toString();
            } else {
                try {
                    raw = ScriptRuntime.toString(val);
                } catch (Throwable ignored) {
                    raw = "";
                }
            }
        } else if (val != null && val != Undefined.instance) {
            raw = String.valueOf(val);
        }
        String detail = sanitizeDetail(raw);
        if (detail.isEmpty()) {
            return "脚本抛出异常";
        }
        return "脚本抛出异常：" + detail;
    }

    private static String sanitizeDetail(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String redacted = INTERNAL_CLASS_PATTERN.matcher(raw).replaceAll("[restricted]");
        StringBuilder sb = new StringBuilder(Math.min(redacted.length(), SandboxLimits.MAX_ERROR_DETAIL_CHARS));
        boolean prevSpace = false;
        for (int i = 0; i < redacted.length() && sb.length() < SandboxLimits.MAX_ERROR_DETAIL_CHARS; i++) {
            char c = redacted.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else if (c == ' ') {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        return sb.toString().trim();
    }
}
