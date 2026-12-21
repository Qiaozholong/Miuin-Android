package dev.miuin.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure validation and canonicalisation of native tool request arguments.
 *
 * <p>Only the exact fields defined by the cross-team tool contract are kept; unknown fields are
 * dropped so the Runtime receives a canonical, bounded JSON object. Every error message is a
 * fixed user-safe Chinese string and never echoes argument values.
 */
final class ToolArgumentValidator {

    /** Matches RuntimeProtocol.MAX_WORKSPACE_ARGS_UTF8_BYTES (400 KiB). */
    static final int MAX_ARGS_JSON_UTF8_BYTES = 400 * 1024;
    static final int MAX_PATH_UTF8_BYTES = 1024;
    static final int MAX_PATH_SEGMENTS = 64;
    static final int MAX_SEGMENT_UTF8_BYTES = 255;
    static final int MAX_TEXT_UTF8_BYTES = 64 * 1024;
    static final int MAX_EDIT_TOTAL_UTF8_BYTES = 128 * 1024;
    static final int MAX_PYTHON_UTF8_BYTES = 12 * 1024;
    static final int MAX_QUERY_UTF8_BYTES = 2048;
    static final int MAX_QUESTION_UTF8_BYTES = 4096;
    static final int MAX_OPTIONS = 8;
    static final int MAX_OPTION_UTF8_BYTES = 1024;
    static final int MAX_READ_LIMIT = 64 * 1024;
    static final int MAX_OFFSET = 10_000_000;

    private static final String ERR_ARGS_TOO_LARGE = "工具参数超过大小限制。";
    private static final String ERR_ARGS_FORMAT = "工具参数必须是合法的 JSON 对象。";
    private static final String ERR_BAD_TYPE = "工具参数格式无效。";
    private static final String ERR_PATH_EMPTY = "路径不能为空。";
    private static final String ERR_PATH_ABSOLUTE = "路径必须是工作区相对路径，不能以 / 开头。";
    private static final String ERR_PATH_BACKSLASH = "路径不能包含反斜杠。";
    private static final String ERR_PATH_SEGMENT = "路径不能包含 . 或 .. 段、空段或过多层级。";
    private static final String ERR_PATH_CHARS = "路径包含无效字符或控制字符。";
    private static final String ERR_PATH_TOO_LONG = "路径超过长度限制。";
    private static final String ERR_TEXT_TOO_LARGE = "文本内容超过 64 KiB UTF-8 限制。";
    private static final String ERR_CODE_TOO_LARGE = "Python 代码超过 12 KiB UTF-8 限制。";
    private static final String ERR_CODE_EMPTY = "Python 代码不能为空。";
    private static final String ERR_CODE_CHARS = "Python 代码包含无效的控制或不可见字符。";
    private static final String ERR_QUERY_EMPTY = "查询内容不能为空。";
    private static final String ERR_QUERY_TOO_LARGE = "查询内容超过 2048 字节 UTF-8 限制。";
    private static final String ERR_QUESTION_EMPTY = "提问内容不能为空。";
    private static final String ERR_QUESTION_TOO_LARGE = "提问内容超过 4096 字节 UTF-8 限制。";

    static final class Result {
        final boolean ok;
        final String error;
        final Map<String, Object> args;
        final String canonicalArgsJson;

        private Result(boolean ok, String error, Map<String, Object> args,
                       String canonicalArgsJson) {
            this.ok = ok;
            this.error = error;
            this.args = args;
            this.canonicalArgsJson = canonicalArgsJson;
        }

        static Result ok(Map<String, Object> args) {
            return new Result(true, null, args, MiniJson.stringify(args));
        }

        static Result error(String message) {
            return new Result(false, message, null, null);
        }
    }

    private ToolArgumentValidator() {
    }

    static Result validate(String tool, String argsJson) {
        if (tool == null || !ToolCatalog.isKnownTool(tool)) {
            return Result.error("不支持的工具。");
        }
        String raw = argsJson == null ? "" : argsJson.trim();
        if (raw.isEmpty()) {
            raw = "{}";
        }
        int rawBytes = utf8Size(raw);
        if (rawBytes < 0 || rawBytes > MAX_ARGS_JSON_UTF8_BYTES) {
            return Result.error(ERR_ARGS_TOO_LARGE);
        }
        Map<String, Object> map;
        try {
            map = MiniJson.parseObject(raw);
        } catch (MiniJson.JsonException e) {
            return Result.error(ERR_ARGS_FORMAT);
        }

        if (ToolCatalog.CONTROL_TOOLS.contains(tool)) {
            return Result.ok(new LinkedHashMap<String, Object>());
        }
        if (ToolCatalog.LIST_DIRECTORY.equals(tool)) {
            return validateListDirectory(map);
        }
        if (ToolCatalog.READ_FILE.equals(tool)) {
            return validateReadFile(map);
        }
        if (ToolCatalog.FILE_INFO.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = optString(map, "path", "");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String err = validatePath(path, true);
            if (err != null) {
                return Result.error(err);
            }
            out.put("path", path);
            return Result.ok(out);
        }
        if (ToolCatalog.SEARCH_FILES.equals(tool) || ToolCatalog.GREP.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = optString(map, "path", "");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String err = validatePath(path, true);
            if (err != null) {
                return Result.error(err);
            }
            String query = requireString(map, "query");
            if (query == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String qerr = validateSimpleText(query, ERR_QUERY_EMPTY, ERR_QUERY_TOO_LARGE,
                    MAX_QUERY_UTF8_BYTES, false);
            if (qerr != null) {
                return Result.error(qerr);
            }
            out.put("path", path);
            out.put("query", query);
            return Result.ok(out);
        }
        if (ToolCatalog.WRITE_FILE.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = requireString(map, "path");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String perr = validatePath(path, false);
            if (perr != null) {
                return Result.error(perr);
            }
            String text = requireString(map, "text");
            if (text == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String terr = validateText(text, MAX_TEXT_UTF8_BYTES, ERR_TEXT_TOO_LARGE);
            if (terr != null) {
                return Result.error(terr);
            }
            out.put("path", path);
            out.put("text", text);
            return Result.ok(out);
        }
        if (ToolCatalog.EDIT_FILE.equals(tool)) {
            return validateEditFile(map);
        }
        if (ToolCatalog.MOVE_FILE.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = requireString(map, "path");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String to = requireString(map, "to");
            if (to == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String perr = validatePath(path, false);
            if (perr != null) {
                return Result.error(perr);
            }
            String terr = validatePath(to, false);
            if (terr != null) {
                return Result.error(terr);
            }
            if (path.equals(to)) {
                return Result.error("源路径与目标路径相同。");
            }
            out.put("path", path);
            out.put("to", to);
            return Result.ok(out);
        }
        if (ToolCatalog.DELETE_FILE.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = requireString(map, "path");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String perr = validatePath(path, false);
            if (perr != null) {
                return Result.error(perr);
            }
            out.put("path", path);
            return Result.ok(out);
        }
        if (ToolCatalog.EXECUTE_PYTHON.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String code = requireString(map, "code");
            if (code == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String cerr = validateCode(code);
            if (cerr != null) {
                return Result.error(cerr);
            }
            out.put("code", code);
            return Result.ok(out);
        }
        if (ToolCatalog.LINUX_SHELL.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String command = requireString(map, "command");
            if (command == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            LinuxApprovalPolicy.ValidationResult vr =
                    LinuxApprovalPolicy.validateCommand(command);
            if (!vr.valid) {
                return Result.error(vr.errorMessage);
            }
            out.put("command", vr.command);
            return Result.ok(out);
        }
        if (ToolCatalog.GET_ENVIRONMENT.equals(tool)
                || ToolCatalog.IMPORT_FILE.equals(tool)) {
            return Result.ok(new LinkedHashMap<String, Object>());
        }
        if (ToolCatalog.EXPORT_FILE.equals(tool)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            String path = requireString(map, "path");
            if (path == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            String perr = validatePath(path, false);
            if (perr != null) {
                return Result.error(perr);
            }
            out.put("path", path);
            return Result.ok(out);
        }
        if (ToolCatalog.ASK_USER.equals(tool)) {
            return validateAskUser(map);
        }
        return Result.error("不支持的工具。");
    }

    private static Result validateListDirectory(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String path = optString(map, "path", "");
        if (path == null) {
            return Result.error(ERR_BAD_TYPE);
        }
        String err = validatePath(path, true);
        if (err != null) {
            return Result.error(err);
        }
        out.put("path", path);
        if (map.containsKey("offset")) {
            Integer offset = optInt(map, "offset", 0, MAX_OFFSET);
            if (offset == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            out.put("offset", Integer.valueOf(offset.intValue()));
        }
        return Result.ok(out);
    }

    private static Result validateReadFile(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String path = requireString(map, "path");
        if (path == null) {
            return Result.error(ERR_BAD_TYPE);
        }
        String err = validatePath(path, false);
        if (err != null) {
            return Result.error(err);
        }
        out.put("path", path);
        if (map.containsKey("offset")) {
            Integer offset = optInt(map, "offset", 0, MAX_OFFSET);
            if (offset == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            out.put("offset", Integer.valueOf(offset.intValue()));
        }
        if (map.containsKey("limit")) {
            Integer limit = optInt(map, "limit", 1, MAX_READ_LIMIT);
            if (limit == null) {
                return Result.error(ERR_BAD_TYPE);
            }
            out.put("limit", Integer.valueOf(limit.intValue()));
        }
        return Result.ok(out);
    }

    private static Result validateEditFile(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String path = requireString(map, "path");
        if (path == null) {
            return Result.error(ERR_BAD_TYPE);
        }
        String perr = validatePath(path, false);
        if (perr != null) {
            return Result.error(perr);
        }
        String oldText = requireString(map, "oldText");
        String newText = requireString(map, "newText");
        if (oldText == null || newText == null) {
            return Result.error(ERR_BAD_TYPE);
        }
        if (oldText.isEmpty()) {
            return Result.error("旧文本不能为空。");
        }
        String oldErr = validateText(oldText, MAX_TEXT_UTF8_BYTES, ERR_TEXT_TOO_LARGE);
        if (oldErr != null) {
            return Result.error(oldErr);
        }
        String newErr = validateText(newText, MAX_TEXT_UTF8_BYTES, ERR_TEXT_TOO_LARGE);
        if (newErr != null) {
            return Result.error(newErr);
        }
        int oldBytes = utf8Size(oldText);
        int newBytes = utf8Size(newText);
        if (oldBytes + newBytes > MAX_EDIT_TOTAL_UTF8_BYTES) {
            return Result.error("编辑内容总大小超过 128 KiB UTF-8 限制。");
        }
        out.put("path", path);
        out.put("oldText", oldText);
        out.put("newText", newText);
        return Result.ok(out);
    }

    private static Result validateAskUser(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String question = requireString(map, "question");
        if (question == null) {
            return Result.error(ERR_BAD_TYPE);
        }
        String qerr = validateQuestion(question);
        if (qerr != null) {
            return Result.error(qerr);
        }
        out.put("question", question);
        Object optionsObj = map.get("options");
        if (optionsObj != null) {
            if (!(optionsObj instanceof List)) {
                return Result.error(ERR_BAD_TYPE);
            }
            List<?> raw = (List<?>) optionsObj;
            if (raw.isEmpty() || raw.size() > MAX_OPTIONS) {
                return Result.error("提问选项数量必须在 1–8 个之间。");
            }
            List<String> options = new ArrayList<String>();
            for (Object item : raw) {
                if (!(item instanceof String)) {
                    return Result.error(ERR_BAD_TYPE);
                }
                String opt = (String) item;
                String oerr = validateSimpleText(opt, "提问选项不能为空。", "提问选项过长。",
                        MAX_OPTION_UTF8_BYTES, false);
                if (oerr != null) {
                    return Result.error(oerr);
                }
                options.add(opt);
            }
            out.put("options", options);
        }
        return Result.ok(out);
    }

    static String validatePath(String path, boolean allowRoot) {
        if (path == null) {
            return ERR_PATH_CHARS;
        }
        if (path.isEmpty()) {
            return allowRoot ? null : ERR_PATH_EMPTY;
        }
        if (path.charAt(0) == '/') {
            return ERR_PATH_ABSOLUTE;
        }
        int len = path.length();
        int bytes = 0;
        for (int i = 0; i < len; ) {
            char c = path.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(path.charAt(i + 1))) {
                    return ERR_PATH_CHARS;
                }
                cp = Character.toCodePoint(c, path.charAt(i + 1));
                step = 2;
            } else if (Character.isLowSurrogate(c)) {
                return ERR_PATH_CHARS;
            } else {
                cp = c;
                step = 1;
            }
            if (cp == '\\') {
                return ERR_PATH_BACKSLASH;
            }
            if (cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)
                    || cp == 0x2028 || cp == 0x2029
                    || LinuxApprovalPolicy.isDisallowedBidiOrZeroWidth(cp)
                    || Character.getType(cp) == Character.LINE_SEPARATOR
                    || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                    || Character.getType(cp) == Character.CONTROL) {
                return ERR_PATH_CHARS;
            }
            bytes += utf8Length(cp);
            if (bytes > MAX_PATH_UTF8_BYTES) {
                return ERR_PATH_TOO_LONG;
            }
            i += step;
        }
        if (path.indexOf("//") >= 0 || path.charAt(path.length() - 1) == '/') {
            return ERR_PATH_SEGMENT;
        }
        String[] parts = path.split("/", -1);
        if (parts.length > MAX_PATH_SEGMENTS) {
            return ERR_PATH_SEGMENT;
        }
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return ERR_PATH_SEGMENT;
            }
            int segBytes = utf8Size(part);
            if (segBytes < 0 || segBytes > MAX_SEGMENT_UTF8_BYTES) {
                return ERR_PATH_TOO_LONG;
            }
        }
        return null;
    }

    static boolean isValidPath(String path, boolean allowRoot) {
        return validatePath(path, allowRoot) == null;
    }

    private static String validateText(String text, int maxBytes, String tooLargeMessage) {
        int bytes = utf8Size(text);
        if (bytes < 0) {
            return "文本包含无效字符编码。";
        }
        if (bytes > maxBytes) {
            return tooLargeMessage;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\u0000') {
                return "文本不能包含空字符。";
            }
        }
        return null;
    }

    private static String validateCode(String code) {
        int bytes = utf8Size(code);
        if (bytes < 0) {
            return ERR_CODE_CHARS;
        }
        if (bytes > MAX_PYTHON_UTF8_BYTES) {
            return ERR_CODE_TOO_LARGE;
        }
        boolean hasNonWhitespace = false;
        int len = code.length();
        for (int i = 0; i < len; ) {
            char c = code.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                cp = Character.toCodePoint(c, code.charAt(i + 1));
                step = 2;
            } else {
                cp = c;
                step = 1;
            }
            if (cp == '\n' || cp == '\r' || cp == '\t') {
                i += step;
                continue;
            }
            if (cp == 0x2028 || cp == 0x2029 || LinuxApprovalPolicy.isDisallowedBidiOrZeroWidth(cp)
                    || cp <= 0x1F || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)
                    || Character.getType(cp) == Character.LINE_SEPARATOR
                    || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                    || Character.getType(cp) == Character.CONTROL) {
                return ERR_CODE_CHARS;
            }
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                hasNonWhitespace = true;
            }
            i += step;
        }
        return hasNonWhitespace ? null : ERR_CODE_EMPTY;
    }

    private static String validateQuestion(String question) {
        int bytes = utf8Size(question);
        if (bytes < 0) {
            return "提问内容包含无效字符编码。";
        }
        if (question.trim().isEmpty()) {
            return ERR_QUESTION_EMPTY;
        }
        if (bytes > MAX_QUESTION_UTF8_BYTES) {
            return ERR_QUESTION_TOO_LARGE;
        }
        int len = question.length();
        for (int i = 0; i < len; ) {
            char c = question.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                cp = Character.toCodePoint(c, question.charAt(i + 1));
                step = 2;
            } else {
                cp = c;
                step = 1;
            }
            if (cp == '\n' || cp == '\r' || cp == '\t') {
                i += step;
                continue;
            }
            if (LinuxApprovalPolicy.isDisallowedBidiOrZeroWidth(cp)
                    || cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)
                    || cp == 0x2028 || cp == 0x2029
                    || Character.getType(cp) == Character.LINE_SEPARATOR
                    || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                    || Character.getType(cp) == Character.CONTROL) {
                return "提问内容包含禁止的控制或不可见字符。";
            }
            i += step;
        }
        return null;
    }

    private static String validateSimpleText(String text, String emptyMsg, String tooLargeMsg,
                                             int maxBytes, boolean allowEmpty) {
        if (text == null) {
            return ERR_BAD_TYPE;
        }
        if (!allowEmpty && text.trim().isEmpty()) {
            return emptyMsg;
        }
        int bytes = utf8Size(text);
        if (bytes < 0) {
            return "文本包含无效字符编码。";
        }
        if (bytes > maxBytes) {
            return tooLargeMsg;
        }
        int len = text.length();
        for (int i = 0; i < len; ) {
            char c = text.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                cp = Character.toCodePoint(c, text.charAt(i + 1));
                step = 2;
            } else {
                cp = c;
                step = 1;
            }
            if (cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)
                    || cp == 0x2028 || cp == 0x2029
                    || LinuxApprovalPolicy.isDisallowedBidiOrZeroWidth(cp)
                    || Character.getType(cp) == Character.LINE_SEPARATOR
                    || Character.getType(cp) == Character.PARAGRAPH_SEPARATOR
                    || Character.getType(cp) == Character.CONTROL) {
                return "内容包含禁止的控制或不可见字符。";
            }
            i += step;
        }
        return null;
    }

    private static String requireString(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static String optString(Map<String, Object> map, String key, String fallback) {
        if (!map.containsKey(key)) {
            return fallback;
        }
        Object value = map.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static Integer optInt(Map<String, Object> map, String key, int min, int max) {
        Object value = map.get(key);
        if (value == null) {
            return null;
        }
        long number;
        if (value instanceof Long || value instanceof Integer) {
            number = ((Number) value).longValue();
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                return null;
            }
            number = (long) d;
        } else {
            return null;
        }
        if (number < min || number > max) {
            return null;
        }
        return Integer.valueOf((int) number);
    }

    /** Returns UTF-8 byte length, or -1 when the string contains unpaired surrogates. */
    static int utf8Size(String text) {
        if (text == null) {
            return 0;
        }
        int len = text.length();
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return -1;
                }
                bytes += 4;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return -1;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private static int utf8Length(int cp) {
        if (cp < 0x80) {
            return 1;
        }
        if (cp < 0x800) {
            return 2;
        }
        if (cp < 0x10000) {
            return 3;
        }
        return 4;
    }

    static int utf8Bytes(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }
}
