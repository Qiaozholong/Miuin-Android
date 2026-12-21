package dev.miuin.app;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure JVM tests for ToolCatalog and ToolPolicy: modes, per-tool rules, grants, precedence,
 * budgets, persistence JSON and reset semantics.
 */
public final class ToolPolicyTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertFalse(String name, boolean cond) {
        assertTrue(name, !cond);
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=[" + expected
                    + "] actual=[" + actual + "]");
        }
        passed++;
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static Map<String, ToolPolicy.Grant> session(String... tools) {
        Map<String, ToolPolicy.Grant> map = new LinkedHashMap<String, ToolPolicy.Grant>();
        for (String tool : tools) {
            map.put(tool, ToolPolicy.Grant.SESSION);
        }
        return map;
    }

    private static ToolPolicy.Decision decide(ToolPolicy p, String tool,
                                              Map<String, ToolPolicy.Grant> session) {
        return ToolPolicy.evaluate(p, tool, session).decision;
    }

    public static void main(String[] args) throws Exception {
        testDefaults();
        testEnumParsing();
        testModeDefaultsMatrix();
        testAlwaysConfirm();
        testBlockRule();
        testAllowAndAskRules();
        testGrantsAndRevocation();
        testReadonlyDisabledOverrideGrants();
        testBudgets();
        testStoreJson();
        testPublicJsonAndGrantsView();
        testReset();
        System.out.println("ToolPolicyTest PASSED: " + passed + " assertions.");
    }

    private static void testDefaults() {
        ToolPolicy p = ToolPolicy.defaults();
        assertEquals("default mode", ToolPolicy.Mode.STRICT, p.mode);
        assertEquals("default timeout", 60, p.timeoutSeconds);
        assertEquals("default max model calls", 24, p.maxModelCalls);
        assertEquals("default max tool calls", 16, p.maxToolCalls);
        assertTrue("default no rules", p.rules().isEmpty());
        assertTrue("default no grants", p.permanentGrants().isEmpty());
        assertEquals("strict label", "严格", ToolPolicy.Mode.STRICT.label);
        assertEquals("wire strict", "strict", ToolPolicy.Mode.STRICT.wire);
        assertEquals("control tool known", true, ToolCatalog.isKnownTool("tool_policy"));
        assertFalse("todo_list is JS only", ToolCatalog.isKnownTool("todo_list"));
        assertFalse("unknown tool not known", ToolCatalog.isKnownTool("nope"));
        assertFalse("null tool not known", ToolCatalog.isKnownTool(null));
        assertEquals("tool id valid", true, ToolCatalog.isValidToolId("tool-abc_1-2"));
        assertFalse("tool id bare prefix", ToolCatalog.isValidToolId("tool-"));
        assertFalse("tool id wrong prefix", ToolCatalog.isValidToolId("linux-abc"));
        assertFalse("tool id 65 chars",
                ToolCatalog.isValidToolId("tool-" + repeat("a", 60)));
        assertTrue("tool id 64 chars",
                ToolCatalog.isValidToolId("tool-" + repeat("a", 59)));
        assertFalse("tool id unicode", ToolCatalog.isValidToolId("tool-中文"));
        assertTrue("session 1 char", ToolCatalog.isValidSessionId("a"));
        assertTrue("session 96 chars", ToolCatalog.isValidSessionId(repeat("a", 96)));
        assertFalse("session 97 chars", ToolCatalog.isValidSessionId(repeat("a", 97)));
        assertFalse("session empty", ToolCatalog.isValidSessionId(""));
        assertFalse("session null", ToolCatalog.isValidSessionId(null));
        assertFalse("session quote", ToolCatalog.isValidSessionId("a'b"));
        assertFalse("session space", ToolCatalog.isValidSessionId("a b"));
        assertEquals("general id valid", true, ToolCatalog.isValidGeneralId("A_b-9"));
        assertFalse("general id null", ToolCatalog.isValidGeneralId(null));
    }

    private static void testEnumParsing() {
        for (ToolPolicy.Mode m : ToolPolicy.Mode.values()) {
            assertEquals("mode roundtrip " + m.wire, m, ToolPolicy.Mode.fromWire(m.wire));
        }
        assertEquals("unknown mode null", null, ToolPolicy.Mode.fromWire("bogus"));
        assertEquals("null mode null", null, ToolPolicy.Mode.fromWire(null));
        for (ToolPolicy.Rule r : ToolPolicy.Rule.values()) {
            assertEquals("rule roundtrip " + r.wire, r, ToolPolicy.Rule.fromWire(r.wire));
        }
        assertEquals("unknown rule null", null, ToolPolicy.Rule.fromWire("x"));
        for (ToolPolicy.Grant g : ToolPolicy.Grant.values()) {
            assertEquals("grant roundtrip", g, ToolPolicy.Grant.fromWire(g.wire));
        }
        assertEquals("unknown grant null", null, ToolPolicy.Grant.fromWire("once"));
    }

    private static void testModeDefaultsMatrix() {
        Map<String, ToolPolicy.Grant> none = Collections.emptyMap();

        // STRICT: everything asks (except control + ask_user) and delete/import/export confirm.
        ToolPolicy strict = ToolPolicy.defaults();
        for (String tool : new String[] {"list_directory", "read_file", "file_info",
                "search_files", "grep", "write_file", "edit_file", "move_file",
                "execute_python", "linux_shell", "get_environment"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(strict, tool, none);
            assertEquals("strict ask " + tool, ToolPolicy.Decision.ASK, o.decision);
            assertTrue("strict grantable " + tool, o.grantable);
            assertFalse("strict not always confirm " + tool, o.alwaysConfirm);
        }
        for (String tool : new String[] {"delete_file", "import_file", "export_file"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(strict, tool, none);
            assertEquals("strict confirm " + tool, ToolPolicy.Decision.ASK, o.decision);
            assertFalse("always confirm not grantable " + tool, o.grantable);
            assertTrue("always confirm flag " + tool, o.alwaysConfirm);
        }
        for (String tool : new String[] {"tool_policy", "manage_policy", "session_changed"}) {
            assertEquals("strict control allow " + tool, ToolPolicy.Decision.ALLOW,
                    decide(strict, tool, none));
        }
        assertEquals("strict ask_user allow", ToolPolicy.Decision.ALLOW,
                decide(strict, "ask_user", none));
        assertEquals("unknown tool denied", ToolPolicy.Decision.DENY,
                decide(strict, "todo_list", none));
        assertTrue("unknown tool message", ToolPolicy.evaluate(strict, "todo_list", none)
                .message.contains("不支持"));

        // DISABLED: control still allowed, everything else denied incl ask_user/safe reads.
        ToolPolicy disabled = ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED);
        for (String tool : ToolCatalog.CONFIGURABLE_TOOLS) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(disabled, tool, none);
            assertEquals("disabled deny " + tool, ToolPolicy.Decision.DENY, o.decision);
            assertTrue("disabled message " + tool, o.message.contains("禁用"));
        }
        for (String tool : new String[] {"tool_policy", "manage_policy", "session_changed"}) {
            assertEquals("disabled control allow " + tool, ToolPolicy.Decision.ALLOW,
                    decide(disabled, tool, none));
        }

        // READONLY: safe reads + ask_user allowed, all mutations/exec/SAF denied.
        ToolPolicy readonly = ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY);
        for (String tool : new String[] {"list_directory", "read_file", "file_info",
                "search_files", "grep", "get_environment", "ask_user"}) {
            assertEquals("readonly allow " + tool, ToolPolicy.Decision.ALLOW,
                    decide(readonly, tool, none));
        }
        for (String tool : new String[] {"write_file", "edit_file", "move_file",
                "delete_file", "import_file", "export_file", "execute_python",
                "linux_shell"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(readonly, tool, none);
            assertEquals("readonly deny " + tool, ToolPolicy.Decision.DENY, o.decision);
            assertTrue("readonly message " + tool, o.message.contains("只读"));
        }

        // STANDARD: auto safe reads + write_file/edit_file; asks move/import/shell/python;
        // delete/import/export always confirm.
        ToolPolicy standard = ToolPolicy.defaults().withMode(ToolPolicy.Mode.STANDARD);
        for (String tool : new String[] {"list_directory", "read_file", "file_info",
                "search_files", "grep", "get_environment", "write_file", "edit_file",
                "ask_user"}) {
            assertEquals("standard allow " + tool, ToolPolicy.Decision.ALLOW,
                    decide(standard, tool, none));
        }
        for (String tool : new String[] {"move_file", "execute_python", "linux_shell"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(standard, tool, none);
            assertEquals("standard ask " + tool, ToolPolicy.Decision.ASK, o.decision);
            assertTrue("standard grantable " + tool, o.grantable);
        }
        for (String tool : new String[] {"delete_file", "import_file", "export_file"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(standard, tool, none);
            assertEquals("standard confirm " + tool, ToolPolicy.Decision.ASK, o.decision);
            assertTrue("standard always confirm " + tool, o.alwaysConfirm);
            assertFalse("standard not grantable " + tool, o.grantable);
        }

        // AUTO: all remaining tools auto-allowed, except always-confirm tools.
        ToolPolicy auto = ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO);
        for (String tool : new String[] {"list_directory", "read_file", "file_info",
                "search_files", "grep", "write_file", "edit_file", "move_file",
                "execute_python", "linux_shell", "get_environment", "ask_user"}) {
            assertEquals("auto allow " + tool, ToolPolicy.Decision.ALLOW,
                    decide(auto, tool, none));
        }
        for (String tool : new String[] {"delete_file", "import_file", "export_file"}) {
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(auto, tool, none);
            assertEquals("auto still confirm " + tool, ToolPolicy.Decision.ASK, o.decision);
            assertTrue("auto alwaysConfirm " + tool, o.alwaysConfirm);
            assertFalse("auto not grantable " + tool, o.grantable);
        }
    }

    private static void testAlwaysConfirm() {
        for (ToolPolicy.Mode mode : ToolPolicy.Mode.values()) {
            ToolPolicy base = ToolPolicy.defaults().withMode(mode);
            for (String tool : new String[] {"delete_file", "import_file", "export_file"}) {
                ToolPolicy p = base
                        .withPermanentGrant(tool)
                        .withRule(tool, ToolPolicy.Rule.ALLOW);
                Map<String, ToolPolicy.Grant> ses = session(tool);
                ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(p, tool, ses);
                if (mode == ToolPolicy.Mode.DISABLED || mode == ToolPolicy.Mode.READONLY) {
                    assertEquals("always confirm denied in " + mode + " " + tool,
                            ToolPolicy.Decision.DENY, o.decision);
                } else {
                    assertEquals("always confirm asks in " + mode + " " + tool,
                            ToolPolicy.Decision.ASK, o.decision);
                    assertTrue("always confirm flag " + mode + " " + tool, o.alwaysConfirm);
                    assertFalse("always confirm not grantable " + mode + " " + tool,
                            o.grantable);
                }
            }
        }
    }

    private static void testBlockRule() {
        for (ToolPolicy.Mode mode : new ToolPolicy.Mode[] {ToolPolicy.Mode.STRICT,
                ToolPolicy.Mode.STANDARD, ToolPolicy.Mode.AUTO, ToolPolicy.Mode.READONLY}) {
            ToolPolicy p = ToolPolicy.defaults().withMode(mode)
                    .withRule("read_file", ToolPolicy.Rule.BLOCK)
                    .withRule("write_file", ToolPolicy.Rule.BLOCK)
                    .withPermanentGrant("read_file");
            ToolPolicy.DecisionOutcome o1 = ToolPolicy.evaluate(p, "read_file",
                    session("read_file"));
            assertEquals("block overrides grant " + mode, ToolPolicy.Decision.DENY,
                    o1.decision);
            assertTrue("block message " + mode, o1.message.contains("禁止"));
            assertEquals("block write " + mode, ToolPolicy.Decision.DENY,
                    decide(p, "write_file", session("write_file")));
        }
        ToolPolicy disabled = ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED)
                .withRule("write_file", ToolPolicy.Rule.BLOCK);
        assertTrue("disabled message precedes block",
                ToolPolicy.evaluate(disabled, "write_file", null).message.contains("禁用"));
        // Blocking ask_user also denies it.
        ToolPolicy p = ToolPolicy.defaults().withRule("ask_user", ToolPolicy.Rule.BLOCK);
        assertEquals("block ask_user", ToolPolicy.Decision.DENY,
                decide(p, "ask_user", null));
    }

    private static void testAllowAndAskRules() {
        // Explicit ALLOW auto-approves in strict for normal tools.
        for (String tool : new String[] {"read_file", "write_file", "edit_file", "move_file",
                "execute_python", "linux_shell", "import_file", "export_file", "ask_user"}) {
            ToolPolicy p = ToolPolicy.defaults()
                    .withRule(tool, ToolPolicy.Rule.ALLOW);
            ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(p, tool, null);
            if (ToolCatalog.isAlwaysConfirm(tool)) {
                assertEquals("ALLOW rule cannot skip confirm " + tool,
                        ToolPolicy.Decision.ASK, o.decision);
            } else {
                assertEquals("ALLOW rule auto allows " + tool, ToolPolicy.Decision.ALLOW,
                        o.decision);
            }
        }
        // Explicit ASK forces confirmation in standard and auto for otherwise auto tools.
        for (ToolPolicy.Mode mode : new ToolPolicy.Mode[] {ToolPolicy.Mode.STANDARD,
                ToolPolicy.Mode.AUTO}) {
            ToolPolicy p = ToolPolicy.defaults().withMode(mode)
                    .withRule("write_file", ToolPolicy.Rule.ASK)
                    .withRule("read_file", ToolPolicy.Rule.ASK)
                    .withRule("execute_python", ToolPolicy.Rule.ASK);
            for (String tool : new String[] {"write_file", "read_file", "execute_python"}) {
                ToolPolicy.DecisionOutcome o = ToolPolicy.evaluate(p, tool, null);
                assertEquals("ASK rule asks in " + mode + " " + tool,
                        ToolPolicy.Decision.ASK, o.decision);
                assertTrue("ASK rule grantable " + mode + " " + tool, o.grantable);
            }
        }
        // A grant satisfies an explicit ASK rule (user approved it and granted access).
        ToolPolicy p = ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withRule("read_file", ToolPolicy.Rule.ASK);
        assertEquals("session grant overrides ASK rule", ToolPolicy.Decision.ALLOW,
                decide(p, "read_file", session("read_file")));
        ToolPolicy pp = p.withPermanentGrant("read_file");
        assertEquals("permanent grant overrides ASK rule", ToolPolicy.Decision.ALLOW,
                decide(pp, "read_file", Collections.<String, ToolPolicy.Grant>emptyMap()));
        // Removing a rule returns to mode default.
        ToolPolicy cleared = p.withRule("read_file", null);
        assertEquals("rule removed returns to auto", ToolPolicy.Decision.ALLOW,
                decide(cleared, "read_file", null));
        assertEquals("rule removal absent", null, cleared.ruleFor("read_file"));
        // READONLY override beats ALLOW rule.
        ToolPolicy ro = ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY)
                .withRule("write_file", ToolPolicy.Rule.ALLOW);
        assertEquals("readonly overrides allow rule", ToolPolicy.Decision.DENY,
                decide(ro, "write_file", null));
        // Non-configurable control tools ignore rules/grants.
        ToolPolicy cp = ToolPolicy.defaults().withRule("tool_policy", ToolPolicy.Rule.BLOCK)
                .withPermanentGrant("tool_policy");
        assertTrue("control rule ignored", cp.rules().isEmpty());
        assertTrue("control grant ignored", cp.permanentGrants().isEmpty());
        assertEquals("control always allow", ToolPolicy.Decision.ALLOW,
                decide(cp, "tool_policy", null));
    }

    private static void testGrantsAndRevocation() {
        ToolPolicy strict = ToolPolicy.defaults();
        for (String tool : new String[] {"read_file", "write_file", "execute_python",
                "linux_shell"}) {
            assertEquals("session grant allows " + tool, ToolPolicy.Decision.ALLOW,
                    decide(strict, tool, session(tool)));
        }
        Map<String, ToolPolicy.Grant> other = session("write_file");
        assertEquals("grant is per-tool", ToolPolicy.Decision.ASK,
                decide(strict, "read_file", other));
        ToolPolicy p = strict.withPermanentGrant("read_file");
        assertEquals("permanent grant stored", ToolPolicy.Grant.PERMANENT,
                p.permanentGrantFor("read_file"));
        assertEquals("permanent grant allows", ToolPolicy.Decision.ALLOW,
                decide(p, "read_file", null));
        assertTrue("permanent gone after revoke",
                p.revokePermanentGrant("read_file").permanentGrants().isEmpty());
        assertEquals("revoked asks again", ToolPolicy.Decision.ASK,
                decide(p.revokePermanentGrant("read_file"), "read_file", null));
        assertTrue("revoke all clears", p.withPermanentGrant("write_file")
                .revokeAllPermanentGrants().permanentGrants().isEmpty());
        // Grants for non-configurable/unknown tools are ignored.
        ToolPolicy invalid = strict.withPermanentGrant("unknown_tool");
        assertTrue("unknown grant ignored", invalid.permanentGrants().isEmpty());
        ToolPolicy nullPolicy = ToolPolicy.of(null, 0, 0, 0, null, null);
        assertEquals("null mode defaults strict", ToolPolicy.Mode.STRICT, nullPolicy.mode);
        assertEquals("clamped min budgets", 60, nullPolicy.timeoutSeconds);
        assertEquals("clamped min model", 1, nullPolicy.maxModelCalls);
        assertEquals("clamped min tools", 1, nullPolicy.maxToolCalls);
        assertEquals("evaluate null policy", ToolPolicy.Decision.ASK,
                ToolPolicy.evaluate(null, "read_file", null).decision);
    }

    private static void testReadonlyDisabledOverrideGrants() {
        ToolPolicy ro = ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY)
                .withPermanentGrant("write_file")
                .withRule("execute_python", ToolPolicy.Rule.ALLOW);
        assertEquals("readonly overrides permanent write", ToolPolicy.Decision.DENY,
                decide(ro, "write_file", session("write_file")));
        assertEquals("readonly overrides allow exec", ToolPolicy.Decision.DENY,
                decide(ro, "execute_python", session("execute_python")));
        assertEquals("readonly respects explicit prompt", ToolPolicy.Decision.ASK,
                decide(ro.withRule("grep", ToolPolicy.Rule.ASK), "grep", null));
        assertEquals("readonly safe read allowed", ToolPolicy.Decision.ALLOW,
                decide(ro, "grep", null));
        ToolPolicy dis = ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED)
                .withPermanentGrant("read_file")
                .withRule("read_file", ToolPolicy.Rule.ALLOW);
        assertEquals("disabled overrides permanent read", ToolPolicy.Decision.DENY,
                decide(dis, "read_file", session("read_file")));
    }

    private static void testBudgets() {
        assertEquals("valid budgets", null, ToolPolicy.validateBudgets(60, 24, 16));
        assertEquals("valid max budgets", null, ToolPolicy.validateBudgets(600, 24, 16));
        assertEquals("valid min budgets", null, ToolPolicy.validateBudgets(60, 1, 1));
        assertTrue("timeout too low", ToolPolicy.validateBudgets(59, 24, 16) != null);
        assertTrue("timeout too high", ToolPolicy.validateBudgets(601, 24, 16) != null);
        assertTrue("model too low", ToolPolicy.validateBudgets(60, 0, 16) != null);
        assertTrue("model too high", ToolPolicy.validateBudgets(60, 25, 16) != null);
        assertTrue("tools too low", ToolPolicy.validateBudgets(60, 24, 0) != null);
        assertTrue("tools too high", ToolPolicy.validateBudgets(60, 24, 17) != null);
        ToolPolicy clamped = ToolPolicy.defaults().withBudgets(5, 999, -3);
        assertEquals("timeout clamp low", 60, clamped.timeoutSeconds);
        assertEquals("model clamp high", 24, clamped.maxModelCalls);
        assertEquals("tools clamp low", 1, clamped.maxToolCalls);
        ToolPolicy high = ToolPolicy.defaults().withBudgets(9999, 1, 1);
        assertEquals("timeout clamp high", 600, high.timeoutSeconds);
        assertEquals("model 1", 1, high.maxModelCalls);
        assertEquals("tools 1", 1, high.maxToolCalls);
    }

    private static void testStoreJson() {
        ToolPolicy p = ToolPolicy.defaults()
                .withMode(ToolPolicy.Mode.STANDARD)
                .withBudgets(120, 12, 8)
                .withRule("execute_python", ToolPolicy.Rule.ASK)
                .withRule("read_file", ToolPolicy.Rule.ALLOW)
                .withRule("write_file", ToolPolicy.Rule.BLOCK)
                .withPermanentGrant("edit_file")
                .withPermanentGrant("move_file");
        String json = ToolPolicy.encodeStoreJson(p);
        ToolPolicy decoded = ToolPolicy.decodeStoreJson(json);
        assertEquals("store mode", p.mode, decoded.mode);
        assertEquals("store timeout", 120, decoded.timeoutSeconds);
        assertEquals("store model", 12, decoded.maxModelCalls);
        assertEquals("store tools", 8, decoded.maxToolCalls);
        assertEquals("store rule ask", ToolPolicy.Rule.ASK, decoded.ruleFor("execute_python"));
        assertEquals("store rule allow", ToolPolicy.Rule.ALLOW, decoded.ruleFor("read_file"));
        assertEquals("store rule block", ToolPolicy.Rule.BLOCK, decoded.ruleFor("write_file"));
        assertEquals("store rule default absent", null, decoded.ruleFor("read_file2"));
        assertEquals("store permanent edit", ToolPolicy.Grant.PERMANENT,
                decoded.permanentGrantFor("edit_file"));
        assertEquals("store permanent move", ToolPolicy.Grant.PERMANENT,
                decoded.permanentGrantFor("move_file"));
        assertEquals("store re-encode deterministic", json, ToolPolicy.encodeStoreJson(decoded));

        // Tolerant decode of malformed/partial/hostile content.
        assertEquals("empty json defaults", ToolPolicy.Mode.STRICT,
                ToolPolicy.decodeStoreJson("").mode);
        assertEquals("null json defaults", 60,
                ToolPolicy.decodeStoreJson(null).timeoutSeconds);
        assertEquals("garbage json defaults", ToolPolicy.Mode.STRICT,
                ToolPolicy.decodeStoreJson("{not json").mode);
        assertEquals("array json defaults", ToolPolicy.Mode.STRICT,
                ToolPolicy.decodeStoreJson("[]").mode);
        assertEquals("unknown mode strict", ToolPolicy.Mode.STRICT,
                ToolPolicy.decodeStoreJson("{\"mode\":\"wideopen\"}").mode);
        ToolPolicy weird = ToolPolicy.decodeStoreJson(
                "{\"mode\":\"auto\",\"timeoutSeconds\":99999,\"maxModelCalls\":-5,"
                        + "\"maxToolCalls\":999,\"rules\":{\"read_file\":\"allow\","
                        + "\"nope\":\"block\",\"write_file\":\"bogus\"},"
                        + "\"permanentGrants\":{\"read_file\":\"permanent\","
                        + "\"nope\":\"permanent\",\"edit_file\":\"session\"}}");
        assertEquals("weird mode", ToolPolicy.Mode.AUTO, weird.mode);
        assertEquals("weird timeout clamp", 600, weird.timeoutSeconds);
        assertEquals("weird model clamp", 1, weird.maxModelCalls);
        assertEquals("weird tools clamp", 16, weird.maxToolCalls);
        assertEquals("weird valid rule", ToolPolicy.Rule.ALLOW, weird.ruleFor("read_file"));
        assertEquals("weird invalid rule ignored", null, weird.ruleFor("write_file"));
        assertEquals("weird unknown rule ignored", null, weird.ruleFor("nope"));
        assertEquals("weird permanent grant", ToolPolicy.Grant.PERMANENT,
                weird.permanentGrantFor("read_file"));
        assertEquals("weird session grant ignored", null, weird.permanentGrantFor("edit_file"));
        assertFalse("weird unknown grant ignored", weird.hasPermanentGrant("nope"));
        // Non-numeric budget values fall back safely.
        ToolPolicy badNum = ToolPolicy.decodeStoreJson(
                "{\"timeoutSeconds\":\"fast\",\"maxModelCalls\":true,\"maxToolCalls\":null}");
        assertEquals("bad timeout fallback", 60, badNum.timeoutSeconds);
        assertEquals("bad model fallback", 24, badNum.maxModelCalls);
        assertEquals("bad tools fallback", 16, badNum.maxToolCalls);
    }

    private static void testPublicJsonAndGrantsView() throws Exception {
        ToolPolicy p = ToolPolicy.defaults().withMode(ToolPolicy.Mode.STANDARD)
                .withBudgets(300, 10, 5)
                .withPermanentGrant("edit_file");
        Map<String, ToolPolicy.Grant> ses = session("read_file", "edit_file");
        String json = ToolPolicy.toPublicJson(p, ses, true);
        Map<String, Object> obj = MiniJson.parseObject(json);
        assertEquals("public mode", "standard", obj.get("mode"));
        assertEquals("public timeout", Long.valueOf(300L), obj.get("timeoutSeconds"));
        assertEquals("public model", Long.valueOf(10L), obj.get("maxModelCalls"));
        assertEquals("public tools", Long.valueOf(5L), obj.get("maxToolCalls"));
        assertEquals("public runtimeReady", Boolean.TRUE, obj.get("runtimeReady"));
        @SuppressWarnings("unchecked")
        Map<String, Object> grants = (Map<String, Object>) obj.get("grants");
        assertEquals("grants size", 2, grants.size());
        assertEquals("permanent grant view", "permanent", grants.get("edit_file"));
        assertEquals("session grant view", "session", grants.get("read_file"));
        Map<String, String> view = ToolPolicy.grantsView(p, ses);
        assertEquals("view sorted first", "edit_file", view.keySet().iterator().next());
        String runtimeFalse = ToolPolicy.toPublicJson(p, ses, false);
        assertTrue("runtime false in json",
                runtimeFalse.contains("\"runtimeReady\":false"));
        // Session grants JSON helpers for native settings.
        String sesJson = ToolPolicy.encodeSessionGrantsJson(ses);
        assertEquals("session decode set",
                true, ToolPolicy.decodeGrantToolList(sesJson).contains("read_file"));
        assertEquals("session decode set size", 2,
                ToolPolicy.decodeGrantToolList(sesJson).size());
        assertEquals("session decode bad json empty", 0,
                ToolPolicy.decodeGrantToolList("{bad").size());
        assertEquals("session decode null empty", 0,
                ToolPolicy.decodeGrantToolList(null).size());
        assertEquals("empty session encode", "{}",
                ToolPolicy.encodeSessionGrantsJson(null));
    }

    private static void testReset() {
        ToolPolicy p = ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withBudgets(500, 3, 2)
                .withRule("read_file", ToolPolicy.Rule.BLOCK)
                .withPermanentGrant("write_file");
        ToolPolicy reset = ToolPolicy.defaults();
        assertEquals("reset mode", ToolPolicy.Mode.STRICT, reset.mode);
        assertEquals("reset budgets", 60, reset.timeoutSeconds);
        assertEquals("reset no rules", 0, reset.rules().size());
        assertEquals("reset no grants", 0, reset.permanentGrants().size());
        assertEquals("reset differs from modified", false, p.mode == reset.mode);
        // Reset through mode/grant/rule removal helpers as SettingsActivity does.
        ToolPolicy viaHelpers = p.withMode(ToolPolicy.Mode.STRICT)
                .withBudgets(60, 24, 16)
                .withRule("read_file", null)
                .revokeAllPermanentGrants();
        assertEquals("helper reset json", ToolPolicy.encodeStoreJson(reset),
                ToolPolicy.encodeStoreJson(viaHelpers));
    }
}
