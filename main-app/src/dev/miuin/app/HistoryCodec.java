package dev.miuin.app;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure validation for the native history bridge contract (JVM unit-testable).
 *
 * <p>State shape:
 * <pre>{"version":1,"activeId":"","sessions":[{"id":"...","title":"...","updatedAt":0,
 * "messages":[{"role":"user"|"assistant","text":"..."}]}]}</pre>
 *
 * <p>Bounds: UTF-8 JSON <= 2 MiB, <= 30 sessions, <= 100 messages per session. Unknown extra
 * fields are tolerated for forward compatibility; required fields and types are strict.
 */
final class HistoryCodec {

    static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_SESSIONS = 30;
    static final int MAX_MESSAGES_PER_SESSION = 100;
    static final int MAX_ID_FIELD_LENGTH = 128;

    private static final Pattern HISTORY_ID_PATTERN = Pattern.compile("^history-[A-Za-z0-9-]{1,56}$");

    private HistoryCodec() {
    }

    /** Bridge request IDs must be "history-" plus ASCII alphanumerics or hyphens, <= 64 chars total. */
    static boolean isValidId(String id) {
        return id != null && HISTORY_ID_PATTERN.matcher(id).matches();
    }

    /**
     * Validates serialized history state. Throws {@link IllegalArgumentException} with a short
     * user-safe Chinese message when invalid; error messages never embed history content.
     */
    static void validate(String json) {
        if (json == null || json.isEmpty()) {
            throw new IllegalArgumentException("历史记录内容不能为空。");
        }
        if (json.length() > MAX_JSON_BYTES || ModelClient.utf8Length(json) > MAX_JSON_BYTES) {
            throw new IllegalArgumentException("历史记录超过 2 MiB 限制。");
        }
        Map<String, Object> root;
        try {
            root = MiniJson.parseObject(json);
        } catch (MiniJson.JsonException e) {
            throw new IllegalArgumentException("历史记录格式无效。");
        }
        Object versionObj = root.get("version");
        if (!(versionObj instanceof Number) || ((Number) versionObj).intValue() != 1) {
            throw new IllegalArgumentException("历史记录版本不受支持。");
        }
        Object activeIdObj = root.get("activeId");
        if (!(activeIdObj instanceof String)
                || ((String) activeIdObj).length() > MAX_ID_FIELD_LENGTH) {
            throw new IllegalArgumentException("历史记录活动会话无效。");
        }
        Object sessionsObj = root.get("sessions");
        if (!(sessionsObj instanceof List)) {
            throw new IllegalArgumentException("历史记录会话列表无效。");
        }
        List<?> sessions = (List<?>) sessionsObj;
        if (sessions.size() > MAX_SESSIONS) {
            throw new IllegalArgumentException("历史记录会话数量超过 30 个限制。");
        }
        for (Object sessionObj : sessions) {
            if (!(sessionObj instanceof Map)) {
                throw new IllegalArgumentException("历史记录会话格式无效。");
            }
            Map<?, ?> session = (Map<?, ?>) sessionObj;
            Object idObj = session.get("id");
            if (!(idObj instanceof String) || ((String) idObj).isEmpty()
                    || ((String) idObj).length() > MAX_ID_FIELD_LENGTH) {
                throw new IllegalArgumentException("历史记录会话编号无效。");
            }
            if (!(session.get("title") instanceof String)) {
                throw new IllegalArgumentException("历史记录会话标题无效。");
            }
            if (!(session.get("updatedAt") instanceof Number)) {
                throw new IllegalArgumentException("历史记录会话时间无效。");
            }
            Object messagesObj = session.get("messages");
            if (!(messagesObj instanceof List)) {
                throw new IllegalArgumentException("历史记录消息列表无效。");
            }
            List<?> messages = (List<?>) messagesObj;
            if (messages.size() > MAX_MESSAGES_PER_SESSION) {
                throw new IllegalArgumentException("历史记录单会话消息超过 100 条限制。");
            }
            for (Object messageObj : messages) {
                if (!(messageObj instanceof Map)) {
                    throw new IllegalArgumentException("历史记录消息格式无效。");
                }
                Map<?, ?> message = (Map<?, ?>) messageObj;
                Object roleObj = message.get("role");
                if (!"user".equals(roleObj) && !"assistant".equals(roleObj)) {
                    throw new IllegalArgumentException("历史记录消息角色无效。");
                }
                if (!(message.get("text") instanceof String)) {
                    throw new IllegalArgumentException("历史记录消息内容无效。");
                }
            }
        }
    }
}
