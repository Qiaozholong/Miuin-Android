package dev.miuin.app;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure permission policy for native tool requests.
 *
 * <p>Decision precedence (highest first):
 * <ol>
 *   <li>Control actions ({@code tool_policy}, {@code manage_policy}, {@code session_changed})
 *       are always allowed; they never mutate workspace or Runtime state.</li>
 *   <li>{@code disabled} mode denies every non-control tool.</li>
 *   <li>Per-tool {@code block} rule denies that tool.</li>
 *   <li>{@code ask_user} is allowed in every mode except {@code disabled}/blocked.</li>
 *   <li>{@code readonly} mode allows only safe read tools (+ {@code ask_user}); all other tools are
 *       denied even when granted or set to allow.</li>
 *   <li>Always-confirm tools ({@code delete_file}, {@code import_file}, {@code export_file})
 *       always ask for a fresh native confirmation; grants/rules can never auto-approve them.</li>
 *   <li>Explicit per-tool {@code allow} rule or an active session/permanent grant allows.</li>
 *   <li>Explicit per-tool {@code ask} rule forces confirmation in every mode.</li>
 *   <li>Mode defaults: strict asks every tool; standard auto-allows safe reads + create/unique
 *       edit and asks for move/import/shell/python; auto auto-allows all remaining tools.</li>
 * </ol>
 */
final class ToolPolicy {

    enum Mode {
        STRICT("strict", "严格"),
        READONLY("readonly", "只读"),
        STANDARD("standard", "标准"),
        AUTO("auto", "自动"),
        DISABLED("disabled", "禁用");

        final String wire;
        final String label;

        Mode(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        static Mode fromWire(String value) {
            if (value != null) {
                for (Mode m : values()) {
                    if (m.wire.equals(value)) {
                        return m;
                    }
                }
            }
            return null;
        }
    }

    enum Rule {
        ASK("ask", "询问"),
        ALLOW("allow", "允许"),
        BLOCK("block", "禁止");

        final String wire;
        final String label;

        Rule(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        static Rule fromWire(String value) {
            if (value != null) {
                for (Rule r : values()) {
                    if (r.wire.equals(value)) {
                        return r;
                    }
                }
            }
            return null;
        }
    }

    enum Grant {
        SESSION("session"),
        PERMANENT("permanent");

        final String wire;

        Grant(String wire) {
            this.wire = wire;
        }

        static Grant fromWire(String value) {
            if (value != null) {
                for (Grant g : values()) {
                    if (g.wire.equals(value)) {
                        return g;
                    }
                }
            }
            return null;
        }
    }

    enum Decision {
        ALLOW,
        ASK,
        DENY
    }

    static final class DecisionOutcome {
        final Decision decision;
        final String message;
        final boolean grantable;
        final boolean alwaysConfirm;

        private DecisionOutcome(Decision decision, String message, boolean grantable,
                                boolean alwaysConfirm) {
            this.decision = decision;
            this.message = message;
            this.grantable = grantable;
            this.alwaysConfirm = alwaysConfirm;
        }

        static DecisionOutcome allow() {
            return new DecisionOutcome(Decision.ALLOW, null, false, false);
        }

        static DecisionOutcome ask(boolean grantable, boolean alwaysConfirm) {
            return new DecisionOutcome(Decision.ASK, null, grantable, alwaysConfirm);
        }

        static DecisionOutcome deny(String message) {
            return new DecisionOutcome(Decision.DENY, message, false, false);
        }
    }

    static final int DEFAULT_TIMEOUT_SECONDS = 60;
    static final int MIN_TIMEOUT_SECONDS = 60;
    static final int MAX_TIMEOUT_SECONDS = 600;
    static final int DEFAULT_MAX_MODEL_CALLS = 24;
    static final int MIN_MAX_MODEL_CALLS = 1;
    static final int MAX_MAX_MODEL_CALLS = 24;
    static final int DEFAULT_MAX_TOOL_CALLS = 16;
    static final int MIN_MAX_TOOL_CALLS = 1;
    static final int MAX_MAX_TOOL_CALLS = 16;

    static final int STORE_VERSION = 1;

    final Mode mode;
    final int timeoutSeconds;
    final int maxModelCalls;
    final int maxToolCalls;
    private final Map<String, Rule> rules;
    private final Map<String, Grant> permanentGrants;

    private ToolPolicy(Mode mode, int timeoutSeconds, int maxModelCalls, int maxToolCalls,
                       Map<String, Rule> rules, Map<String, Grant> permanentGrants) {
        this.mode = mode;
        this.timeoutSeconds = timeoutSeconds;
        this.maxModelCalls = maxModelCalls;
        this.maxToolCalls = maxToolCalls;
        this.rules = Collections.unmodifiableMap(rules);
        this.permanentGrants = Collections.unmodifiableMap(permanentGrants);
    }

    static ToolPolicy defaults() {
        return new ToolPolicy(
                Mode.STRICT,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_MAX_MODEL_CALLS,
                DEFAULT_MAX_TOOL_CALLS,
                Collections.<String, Rule>emptyMap(),
                Collections.<String, Grant>emptyMap());
    }

    static ToolPolicy of(Mode mode, int timeoutSeconds, int maxModelCalls, int maxToolCalls,
                         Map<String, Rule> rules, Map<String, Grant> grants) {
        Mode safeMode = mode == null ? Mode.STRICT : mode;
        TreeMap<String, Rule> cleanRules = new TreeMap<String, Rule>();
        if (rules != null) {
            for (Map.Entry<String, Rule> e : rules.entrySet()) {
                if (ToolCatalog.isConfigurableTool(e.getKey()) && e.getValue() != null) {
                    cleanRules.put(e.getKey(), e.getValue());
                }
            }
        }
        TreeMap<String, Grant> cleanGrants = new TreeMap<String, Grant>();
        if (grants != null) {
            for (Map.Entry<String, Grant> e : grants.entrySet()) {
                if (ToolCatalog.isConfigurableTool(e.getKey())
                        && e.getValue() == Grant.PERMANENT) {
                    cleanGrants.put(e.getKey(), Grant.PERMANENT);
                }
            }
        }
        return new ToolPolicy(
                safeMode,
                clampTimeout(timeoutSeconds),
                clampMaxModelCalls(maxModelCalls),
                clampMaxToolCalls(maxToolCalls),
                cleanRules,
                cleanGrants);
    }

    ToolPolicy withMode(Mode newMode) {
        return of(newMode, timeoutSeconds, maxModelCalls, maxToolCalls, rules, permanentGrants);
    }

    ToolPolicy withBudgets(int timeout, int modelCalls, int toolCalls) {
        return of(mode, timeout, modelCalls, toolCalls, rules, permanentGrants);
    }

    ToolPolicy withRule(String tool, Rule rule) {
        if (!ToolCatalog.isConfigurableTool(tool)) {
            return this;
        }
        TreeMap<String, Rule> next = new TreeMap<String, Rule>(rules);
        if (rule == null) {
            next.remove(tool);
        } else {
            next.put(tool, rule);
        }
        return of(mode, timeoutSeconds, maxModelCalls, maxToolCalls, next, permanentGrants);
    }

    ToolPolicy withPermanentGrant(String tool) {
        if (!ToolCatalog.isConfigurableTool(tool)) {
            return this;
        }
        TreeMap<String, Grant> next = new TreeMap<String, Grant>(permanentGrants);
        next.put(tool, Grant.PERMANENT);
        return of(mode, timeoutSeconds, maxModelCalls, maxToolCalls, rules, next);
    }

    ToolPolicy revokePermanentGrant(String tool) {
        if (tool == null || !permanentGrants.containsKey(tool)) {
            return this;
        }
        TreeMap<String, Grant> next = new TreeMap<String, Grant>(permanentGrants);
        next.remove(tool);
        return of(mode, timeoutSeconds, maxModelCalls, maxToolCalls, rules, next);
    }

    ToolPolicy revokeAllPermanentGrants() {
        return of(mode, timeoutSeconds, maxModelCalls, maxToolCalls, rules,
                Collections.<String, Grant>emptyMap());
    }

    Rule ruleFor(String tool) {
        return tool == null ? null : rules.get(tool);
    }

    Grant permanentGrantFor(String tool) {
        return tool == null ? null : permanentGrants.get(tool);
    }

    boolean hasPermanentGrant(String tool) {
        return tool != null && permanentGrants.containsKey(tool);
    }

    Map<String, Rule> rules() {
        return rules;
    }

    Map<String, Grant> permanentGrants() {
        return permanentGrants;
    }

    static int clampTimeout(int value) {
        return clamp(value, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS);
    }

    static int clampMaxModelCalls(int value) {
        return clamp(value, MIN_MAX_MODEL_CALLS, MAX_MAX_MODEL_CALLS);
    }

    static int clampMaxToolCalls(int value) {
        return clamp(value, MIN_MAX_TOOL_CALLS, MAX_MAX_TOOL_CALLS);
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    /** Returns a Chinese validation message, or {@code null} when budgets are valid. */
    static String validateBudgets(int timeoutSeconds, int maxModelCalls, int maxToolCalls) {
        if (timeoutSeconds < MIN_TIMEOUT_SECONDS || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            return "工具超时时间必须在 60–600 秒之间。";
        }
        if (maxModelCalls < MIN_MAX_MODEL_CALLS || maxModelCalls > MAX_MAX_MODEL_CALLS) {
            return "每回合模型调用上限必须在 1–24 之间。";
        }
        if (maxToolCalls < MIN_MAX_TOOL_CALLS || maxToolCalls > MAX_MAX_TOOL_CALLS) {
            return "每回合工具调用上限必须在 1–16 之间。";
        }
        return null;
    }

    static DecisionOutcome evaluate(ToolPolicy policy, String tool,
                                    Map<String, Grant> sessionGrants) {
        ToolPolicy p = policy == null ? defaults() : policy;
        if (!ToolCatalog.isKnownTool(tool)) {
            return DecisionOutcome.deny("不支持的工具。");
        }
        if (ToolCatalog.isControlTool(tool)) {
            return DecisionOutcome.allow();
        }
        if (p.mode == Mode.DISABLED) {
            return DecisionOutcome.deny("工具已全部禁用，请在原生设置中调整权限模式。");
        }
        Rule rule = p.rules.get(tool);
        if (rule == Rule.BLOCK) {
            return DecisionOutcome.deny("该工具已被单独禁止，请在原生设置中调整权限规则。");
        }
        if (ToolCatalog.ASK_USER.equals(tool)) {
            return DecisionOutcome.allow();
        }
        if (p.mode == Mode.READONLY) {
            if (ToolCatalog.isSafeRead(tool)) {
                if (rule == Rule.ASK && !p.permanentGrants.containsKey(tool)
                        && (sessionGrants == null || !sessionGrants.containsKey(tool))) {
                    return DecisionOutcome.ask(true, false);
                }
                return DecisionOutcome.allow();
            }
            return DecisionOutcome.deny("当前为只读模式，仅允许读取类工具。");
        }
        boolean alwaysConfirm = ToolCatalog.isAlwaysConfirm(tool);
        boolean granted = !alwaysConfirm
                && (p.permanentGrants.containsKey(tool)
                || (sessionGrants != null && sessionGrants.containsKey(tool)));
        if (alwaysConfirm) {
            return DecisionOutcome.ask(false, true);
        }
        if (rule == Rule.ALLOW || granted) {
            return DecisionOutcome.allow();
        }
        if (rule == Rule.ASK) {
            return DecisionOutcome.ask(true, false);
        }
        switch (p.mode) {
            case STRICT:
                return DecisionOutcome.ask(true, false);
            case STANDARD:
                if (ToolCatalog.isSafeRead(tool)
                        || ToolCatalog.WRITE_FILE.equals(tool)
                        || ToolCatalog.EDIT_FILE.equals(tool)) {
                    return DecisionOutcome.allow();
                }
                return DecisionOutcome.ask(true, false);
            case AUTO:
                return DecisionOutcome.allow();
            default:
                return DecisionOutcome.ask(true, false);
        }
    }

    /** Returns the effective grants map for the public {@code tool_policy} response. */
    static Map<String, String> grantsView(ToolPolicy policy,
                                          Map<String, Grant> sessionGrants) {
        TreeMap<String, String> view = new TreeMap<String, String>();
        if (policy != null) {
            for (String tool : policy.permanentGrants.keySet()) {
                view.put(tool, Grant.PERMANENT.wire);
            }
        }
        if (sessionGrants != null) {
            for (String tool : sessionGrants.keySet()) {
                if (!view.containsKey(tool)) {
                    view.put(tool, Grant.SESSION.wire);
                }
            }
        }
        return view;
    }

    static String toPublicJson(ToolPolicy policy, Map<String, Grant> sessionGrants,
                               boolean runtimeReady) {
        ToolPolicy p = policy == null ? defaults() : policy;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("mode", p.mode.wire);
        out.put("timeoutSeconds", Integer.valueOf(p.timeoutSeconds));
        out.put("maxModelCalls", Integer.valueOf(p.maxModelCalls));
        out.put("maxToolCalls", Integer.valueOf(p.maxToolCalls));
        out.put("grants", grantsView(p, sessionGrants));
        out.put("runtimeReady", Boolean.valueOf(runtimeReady));
        return MiniJson.stringify(out);
    }

    static String encodeStoreJson(ToolPolicy policy) {
        ToolPolicy p = policy == null ? defaults() : policy;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("version", Integer.valueOf(STORE_VERSION));
        out.put("mode", p.mode.wire);
        out.put("timeoutSeconds", Integer.valueOf(p.timeoutSeconds));
        out.put("maxModelCalls", Integer.valueOf(p.maxModelCalls));
        out.put("maxToolCalls", Integer.valueOf(p.maxToolCalls));
        Map<String, String> ruleMap = new TreeMap<String, String>();
        for (Map.Entry<String, Rule> e : p.rules.entrySet()) {
            ruleMap.put(e.getKey(), e.getValue().wire);
        }
        out.put("rules", ruleMap);
        Map<String, String> grantMap = new TreeMap<String, String>();
        for (String tool : p.permanentGrants.keySet()) {
            grantMap.put(tool, Grant.PERMANENT.wire);
        }
        out.put("permanentGrants", grantMap);
        return MiniJson.stringify(out);
    }

    static ToolPolicy decodeStoreJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return defaults();
        }
        Map<String, Object> obj;
        try {
            obj = MiniJson.parseObject(json);
        } catch (MiniJson.JsonException e) {
            return defaults();
        }
        Mode mode = Mode.fromWire(stringValue(obj.get("mode")));
        if (mode == null) {
            mode = Mode.STRICT;
        }
        int timeout = intValue(obj.get("timeoutSeconds"), DEFAULT_TIMEOUT_SECONDS);
        int model = intValue(obj.get("maxModelCalls"), DEFAULT_MAX_MODEL_CALLS);
        int tools = intValue(obj.get("maxToolCalls"), DEFAULT_MAX_TOOL_CALLS);
        Map<String, Rule> rules = new TreeMap<String, Rule>();
        Object rulesObj = obj.get("rules");
        if (rulesObj instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) rulesObj).entrySet()) {
                String tool = stringValue(e.getKey());
                Rule rule = Rule.fromWire(stringValue(e.getValue()));
                if (ToolCatalog.isConfigurableTool(tool) && rule != null) {
                    rules.put(tool, rule);
                }
            }
        }
        Map<String, Grant> grants = new TreeMap<String, Grant>();
        Object grantsObj = obj.get("permanentGrants");
        if (grantsObj instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) grantsObj).entrySet()) {
                String tool = stringValue(e.getKey());
                Grant grant = Grant.fromWire(stringValue(e.getValue()));
                if (ToolCatalog.isConfigurableTool(tool) && grant == Grant.PERMANENT) {
                    grants.put(tool, Grant.PERMANENT);
                }
            }
        }
        return of(mode, timeout, model, tools, rules, grants);
    }

    static String encodeSessionGrantsJson(Map<String, Grant> sessionGrants) {
        Map<String, String> out = new TreeMap<String, String>();
        if (sessionGrants != null) {
            for (Map.Entry<String, Grant> e : sessionGrants.entrySet()) {
                if (ToolCatalog.isConfigurableTool(e.getKey()) && e.getValue() != null) {
                    out.put(e.getKey(), e.getValue().wire);
                }
            }
        }
        return MiniJson.stringify(out);
    }

    static Set<String> decodeGrantToolList(String json) {
        LinkedHashSet<String> tools = new LinkedHashSet<String>();
        if (json == null || json.trim().isEmpty()) {
            return tools;
        }
        try {
            Map<String, Object> obj = MiniJson.parseObject(json);
            for (Map.Entry<String, Object> e : obj.entrySet()) {
                if (ToolCatalog.isConfigurableTool(e.getKey())
                        && Grant.fromWire(stringValue(e.getValue())) != null) {
                    tools.add(e.getKey());
                }
            }
        } catch (MiniJson.JsonException ignored) {
        }
        return tools;
    }

    private static String stringValue(Object value) {
        return value instanceof String ? (String) value : null;
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Number) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return fallback;
            }
            return (int) Math.round(d);
        }
        return fallback;
    }
}
