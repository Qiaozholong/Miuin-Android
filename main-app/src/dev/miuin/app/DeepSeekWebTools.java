package dev.miuin.app;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java guard, request tool builder, and Chat Completions response parser for DeepSeek
 * native server web tools ({@code deepseek_web_search} and {@code deepseek_read_url}).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Only enabled when explicitly opted in via {@link ModelClient.Config#nativeWeb} AND the
 *       endpoint is EXACT {@code https://api.deepseek.com} root or {@code /v1} (optionally
 *       trailing {@code /chat/completions}), port 443/default, and model {@code deepseek-flash}.</li>
 *   <li>Client web functions ({@code web_search}, {@code web_fetch}, {@code download_file}) are
 *       filtered out when native web mode is active; non-web functions are preserved.</li>
 *   <li>Reserved server tool names cannot be injected by JS as client function tools.</li>
 *   <li>Only validated HTTPS {@code {url, title}} sources and aggregate
 *       {@code {search, fetch, failed}} counts are exposed; {@code signature}, encrypted payloads,
 *       snippets, raw server metadata, and provider errors are never stored or exposed.</li>
 * </ul>
 */
final class DeepSeekWebTools {

    static final String TOOL_WEB_SEARCH = "deepseek_web_search";
    static final String TOOL_READ_URL = "deepseek_read_url";
    static final String ALLOWED_HOST = "api.deepseek.com";
    static final String ALLOWED_MODEL = "deepseek-flash";

    static final int MAX_NATIVE_WEB_LINE_CHARS = 512 * 1024;
    static final int MAX_NATIVE_WEB_NON_SSE_BYTES = 512 * 1024;
    static final int MAX_SERVER_STEPS = 32;
    static final int MAX_SERVER_CALLS = 64;
    static final int MAX_SOURCES_PER_CALL = 32;
    static final int MAX_ANNOTATIONS = 64;
    static final int MAX_SOURCES = 16;
    static final int MAX_TITLE_CHARS = 180;

    static final class Source {
        final String url;
        final String title;

        Source(String url, String title) {
            this.url = url;
            this.title = title;
        }
    }

    static final class ServerWebStats {
        final int search;
        final int fetch;
        final int failed;

        ServerWebStats(int search, int fetch, int failed) {
            this.search = search;
            this.fetch = fetch;
            this.failed = failed;
        }

        boolean hasAny() {
            return search > 0 || fetch > 0 || failed > 0;
        }
    }

    private DeepSeekWebTools() {
    }

    /**
     * Returns true iff native DeepSeek server web tools may be enabled for this normal chat config.
     */
    static boolean isAllowed(ModelClient.Config config) {
        return config != null && config.nativeWeb && isAllowedTarget(config.baseUrl, config.model);
    }

    /**
     * Strict endpoint + model guard: EXACT {@code https://api.deepseek.com} root or {@code /v1}
     * (optionally trailing {@code /chat/completions}), port 443/default, model
     * {@code deepseek-flash} only.
     */
    static boolean isAllowedTarget(String baseUrl, String model) {
        if (baseUrl == null || model == null) {
            return false;
        }
        if (!ALLOWED_MODEL.equals(model.trim())) {
            return false;
        }
        String trimmed = baseUrl.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String normalized;
        try {
            normalized = ModelEndpoint.normalizeBaseUrl(trimmed);
        } catch (IllegalArgumentException e) {
            return false;
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || !ALLOWED_HOST.equals(host.toLowerCase(Locale.ROOT))) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            String rawPath = uri.getRawPath();
            if (rawPath != null && rawPath.contains("//")) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        return "https://api.deepseek.com".equals(normalized)
                || "https://api.deepseek.com/v1".equals(normalized)
                || "https://api.deepseek.com/chat/completions".equals(normalized)
                || "https://api.deepseek.com/v1/chat/completions".equals(normalized);
    }

    /** Returns true for Miuin's client-side web function tools that must be filtered in native mode. */
    static boolean isClientWebFunction(String name) {
        return "web_search".equals(name)
                || "web_fetch".equals(name)
                || "download_file".equals(name);
    }

    /** Returns true for DeepSeek's reserved native server tool identifiers. */
    static boolean isReservedServerToolName(String name) {
        return TOOL_WEB_SEARCH.equals(name) || TOOL_READ_URL.equals(name);
    }

    /** Appends the exact DeepSeek Chat Completions server tool declarations. */
    static void appendNativeTools(List<Object> oaTools) {
        Map<String, Object> searchTool = new LinkedHashMap<String, Object>();
        searchTool.put("type", TOOL_WEB_SEARCH);
        oaTools.add(searchTool);

        Map<String, Object> readUrlTool = new LinkedHashMap<String, Object>();
        readUrlTool.put("type", TOOL_READ_URL);
        oaTools.add(readUrlTool);
    }

    /**
     * Bounded per-response accumulator for DeepSeek Chat Completions {@code server_tool_event},
     * {@code server_tool_calls}, {@code annotations}, and {@code usage.server_tool_use}.
     *
     * <p>Deduplicates calls across streaming events and final {@code server_tool_calls} so counts
     * are never doubled, prioritizes actual {@code url_citation} annotations over fallback page/search
     * entries, strictly filters URLs to HTTPS via {@link WebUrl}, and discards {@code signature} and
     * all raw metadata immediately.
     */
    static final class Collector {
        private static final int CAT_UNKNOWN = 0;
        private static final int CAT_SEARCH = 1;
        private static final int CAT_FETCH = 2;

        private static final class CallState {
            int category = CAT_UNKNOWN;
            boolean completed = false;
            boolean failed = false;
        }

        private final List<CallState> orderedCalls = new ArrayList<CallState>();
        private final Map<String, CallState> callsByKey = new HashMap<String, CallState>();

        private final LinkedHashMap<String, String> citedSources = new LinkedHashMap<String, String>();
        private final LinkedHashMap<String, String> pageSources = new LinkedHashMap<String, String>();
        private final LinkedHashMap<String, String> searchSources = new LinkedHashMap<String, String>();
        private final Map<String, String> richTitlesByUrl = new HashMap<String, String>();
        private final Map<String, String> hostsByUrl = new HashMap<String, String>();

        private int usageToolSearch = 0;
        private int usageToolFetch = 0;
        private int usageToolImageSearch = 0;
        private boolean sawUsageServerToolUse = false;

        private int annotationsSeen = 0;

        void recordServerToolEvent(Object eventObj) {
            if (!(eventObj instanceof Map)) {
                return;
            }
            Map<?, ?> event = (Map<?, ?>) eventObj;
            Object typeObj = event.get("type");
            if (!(typeObj instanceof String)) {
                return;
            }
            String type = (String) typeObj;
            if ("step_reasoning_done".equals(type)) {
                return;
            }
            int step = nonNegInt(event.get("step"), 0);
            if (step >= MAX_SERVER_STEPS) {
                return;
            }
            Object callObj = event.get("call");
            if (!(callObj instanceof Map)) {
                return;
            }
            Map<?, ?> call = (Map<?, ?>) callObj;
            if ("call_started".equals(type)) {
                recordCall(step, 0, call, false);
            } else if ("call_completed".equals(type)) {
                recordCall(step, 0, call, true);
            }
        }

        void recordServerToolCalls(Object stepsObj) {
            if (!(stepsObj instanceof List)) {
                return;
            }
            List<?> steps = (List<?>) stepsObj;
            int stepLimit = Math.min(steps.size(), MAX_SERVER_STEPS);
            for (int i = 0; i < stepLimit; i++) {
                Object stepObj = steps.get(i);
                if (!(stepObj instanceof Map)) {
                    continue;
                }
                Map<?, ?> stepMap = (Map<?, ?>) stepObj;
                int stepIdx = nonNegInt(stepMap.get("index"), i);
                Object callsObj = stepMap.get("calls");
                if (!(callsObj instanceof List)) {
                    continue;
                }
                List<?> calls = (List<?>) callsObj;
                int callLimit = Math.min(calls.size(), MAX_SERVER_CALLS);
                for (int j = 0; j < callLimit; j++) {
                    Object callObj = calls.get(j);
                    if (callObj instanceof Map) {
                        recordCall(stepIdx, j, (Map<?, ?>) callObj, true);
                    }
                }
            }
        }

        void recordAnnotations(Object annotationsObj) {
            if (!(annotationsObj instanceof List)) {
                return;
            }
            List<?> list = (List<?>) annotationsObj;
            int limit = Math.min(list.size(), MAX_ANNOTATIONS);
            for (int i = 0; i < limit && annotationsSeen < MAX_ANNOTATIONS; i++) {
                annotationsSeen++;
                Object item = list.get(i);
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<?, ?> ann = (Map<?, ?>) item;
                Object typeObj = ann.get("type");
                if (!"url_citation".equals(typeObj)) {
                    continue;
                }
                Map<?, ?> citation = ann.get("url_citation") instanceof Map
                        ? (Map<?, ?>) ann.get("url_citation")
                        : ann;
                recordSourceEntry(citedSources, citation.get("url"), citation.get("title"), true);
            }
        }

        void recordUsageServerToolUse(Object serverToolUseObj) {
            if (!(serverToolUseObj instanceof Map)) {
                return;
            }
            Map<?, ?> stu = (Map<?, ?>) serverToolUseObj;
            int ts = nonNegInt(stu.get("tool_search"), -1);
            int tf = nonNegInt(stu.get("tool_fetch"), -1);
            int tis = nonNegInt(stu.get("tool_image_search"), -1);
            if (ts >= 0 || tf >= 0 || tis >= 0) {
                usageToolSearch = Math.max(0, ts);
                usageToolFetch = Math.max(0, tf);
                usageToolImageSearch = Math.max(0, tis);
                sawUsageServerToolUse = true;
            }
        }

        List<Source> buildSources() {
            if (citedSources.isEmpty() && pageSources.isEmpty() && searchSources.isEmpty()) {
                return Collections.emptyList();
            }
            LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>();
            appendSourcesWithLimit(merged, citedSources);
            appendSourcesWithLimit(merged, pageSources);
            appendSourcesWithLimit(merged, searchSources);
            if (merged.isEmpty()) {
                return Collections.emptyList();
            }
            List<Source> out = new ArrayList<Source>(merged.size());
            for (Map.Entry<String, String> e : merged.entrySet()) {
                String url = e.getKey();
                String title = e.getValue();
                if (title == null || title.isEmpty()) {
                    String rich = richTitlesByUrl.get(url);
                    if (rich != null && !rich.isEmpty()) {
                        title = rich;
                    } else {
                        String host = hostsByUrl.get(url);
                        title = host != null && !host.isEmpty() ? host : url;
                    }
                }
                out.add(new Source(url, title));
            }
            return Collections.unmodifiableList(out);
        }

        ServerWebStats buildStats() {
            if (!orderedCalls.isEmpty()) {
                int search = 0;
                int fetch = 0;
                int failed = 0;
                for (int i = 0; i < orderedCalls.size(); i++) {
                    CallState c = orderedCalls.get(i);
                    if (c.category == CAT_SEARCH) {
                        search++;
                    } else if (c.category == CAT_FETCH) {
                        fetch++;
                    }
                    if (c.failed || !c.completed) {
                        failed++;
                    }
                }
                ServerWebStats stats = new ServerWebStats(search, fetch, failed);
                return stats.hasAny() ? stats : null;
            }
            if (sawUsageServerToolUse) {
                int search = usageToolSearch + usageToolImageSearch;
                int fetch = usageToolFetch;
                ServerWebStats stats = new ServerWebStats(search, fetch, 0);
                return stats.hasAny() ? stats : null;
            }
            return null;
        }

        private void appendSourcesWithLimit(LinkedHashMap<String, String> target,
                                            LinkedHashMap<String, String> bucket) {
            for (Map.Entry<String, String> e : bucket.entrySet()) {
                if (target.size() >= MAX_SOURCES) {
                    return;
                }
                String url = e.getKey();
                if (!target.containsKey(url)) {
                    target.put(url, e.getValue());
                }
            }
        }

        private void recordCall(int stepIndex, int fallbackCallIndex, Map<?, ?> call, boolean finalOrCompleted) {
            int callIdx = nonNegInt(call.get("index"), fallbackCallIndex);
            String id = nonEmptyString(call.get("id"));
            String idKey = id != null ? "id:" + id : null;
            String posKey = "pos:" + stepIndex + ":" + callIdx;

            CallState state = null;
            if (idKey != null) {
                state = callsByKey.get(idKey);
            }
            if (state == null) {
                state = callsByKey.get(posKey);
            }
            if (state == null) {
                if (orderedCalls.size() >= MAX_SERVER_CALLS) {
                    return;
                }
                state = new CallState();
                orderedCalls.add(state);
            }
            if (idKey != null) {
                callsByKey.put(idKey, state);
            }
            callsByKey.put(posKey, state);

            int cat = classifyCall(call);
            if (cat != CAT_UNKNOWN) {
                state.category = cat;
            }

            if (finalOrCompleted) {
                String status = nonEmptyString(call.get("status"));
                boolean hasError = call.get("error") != null;
                if (hasError || "failed".equals(status)) {
                    state.completed = true;
                    state.failed = true;
                    return;
                }
                state.completed = true;
                state.failed = false;

                // Extract display URL/title only; discard signature, snippets, icons, timestamps, etc.
                Object pageObj = call.get("page");
                if (pageObj instanceof Map) {
                    Map<?, ?> page = (Map<?, ?>) pageObj;
                    recordSourceEntry(pageSources, page.get("url"), page.get("title"), false);
                }
                Object sourcesObj = call.get("sources");
                if (sourcesObj instanceof List) {
                    List<?> srcs = (List<?>) sourcesObj;
                    int limit = Math.min(srcs.size(), MAX_SOURCES_PER_CALL);
                    for (int i = 0; i < limit; i++) {
                        Object sObj = srcs.get(i);
                        if (sObj instanceof Map) {
                            Map<?, ?> s = (Map<?, ?>) sObj;
                            recordSourceEntry(searchSources, s.get("url"), s.get("title"), false);
                        }
                    }
                }
            }
        }

        private void recordSourceEntry(LinkedHashMap<String, String> bucket,
                                       Object rawUrlObj, Object rawTitleObj, boolean isCitation) {
            if (!(rawUrlObj instanceof String)) {
                return;
            }
            String rawUrl = ((String) rawUrlObj).trim();
            if (rawUrl.isEmpty()) {
                return;
            }
            WebUrl parsed;
            try {
                parsed = WebUrl.parse(rawUrl);
            } catch (WebException e) {
                return;
            }
            String normalizedUrl = parsed.normalized;
            hostsByUrl.put(normalizedUrl, parsed.host);

            String cleanTitle = sanitizeTitle(rawTitleObj, rawUrl, normalizedUrl);
            if (!cleanTitle.isEmpty()) {
                if (!richTitlesByUrl.containsKey(normalizedUrl) || !isCitation) {
                    richTitlesByUrl.put(normalizedUrl, cleanTitle);
                }
            }
            if (!bucket.containsKey(normalizedUrl)) {
                if (bucket.size() < MAX_ANNOTATIONS) {
                    bucket.put(normalizedUrl, cleanTitle);
                }
            } else if (!isCitation && !cleanTitle.isEmpty()) {
                // The first citation fixes position and title. If titleless, resolve from
                // page/search metadata before considering a subsequent citation label.
                String existing = bucket.get(normalizedUrl);
                if (existing == null || existing.isEmpty()) {
                    bucket.put(normalizedUrl, cleanTitle);
                }
            }
        }

        private static int classifyCall(Map<?, ?> call) {
            Object actionObj = call.get("action");
            if (actionObj instanceof Map) {
                String actionType = nonEmptyString(((Map<?, ?>) actionObj).get("type"));
                if ("search".equals(actionType)) {
                    return CAT_SEARCH;
                }
                if ("open_page".equals(actionType)
                        || "find_in_page".equals(actionType)
                        || "read_link".equals(actionType)) {
                    return CAT_FETCH;
                }
            }
            String kind = nonEmptyString(call.get("kind"));
            if ("read_link".equals(kind)) {
                return CAT_FETCH;
            }
            if ("search".equals(kind)
                    || "image_search".equals(kind)
                    || "deep_image_search".equals(kind)
                    || "deep_search".equals(kind)) {
                return CAT_SEARCH;
            }
            String toolType = nonEmptyString(call.get("type"));
            if (TOOL_READ_URL.equals(toolType)) {
                return CAT_FETCH;
            }
            if (TOOL_WEB_SEARCH.equals(toolType)) {
                return CAT_SEARCH;
            }
            return CAT_UNKNOWN;
        }

        private static String sanitizeTitle(Object rawTitleObj, String rawUrl, String normalizedUrl) {
            if (!(rawTitleObj instanceof String)) {
                return "";
            }
            String s = (String) rawTitleObj;
            StringBuilder sb = new StringBuilder(Math.min(s.length(), MAX_TITLE_CHARS));
            boolean lastSpace = true;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (WebText.isInvisibleFormat(c)) {
                    continue;
                }
                if (c <= 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) {
                    if (!lastSpace) {
                        sb.append(' ');
                        lastSpace = true;
                    }
                    continue;
                }
                sb.append(c);
                lastSpace = false;
                if (sb.length() >= MAX_TITLE_CHARS + 8) {
                    break;
                }
            }
            String cleaned = sb.toString().trim();
            cleaned = WebText.cap(cleaned, MAX_TITLE_CHARS).trim();
            if (cleaned.isEmpty() || cleaned.equals(rawUrl) || cleaned.equals(normalizedUrl)) {
                return "";
            }
            return cleaned;
        }

        private static String nonEmptyString(Object o) {
            if (o instanceof String) {
                String t = ((String) o).trim();
                if (!t.isEmpty()) {
                    return t;
                }
            }
            return null;
        }

        private static int nonNegInt(Object o, int fallback) {
            if (o instanceof Number) {
                int v = ((Number) o).intValue();
                if (v >= 0) {
                    return v;
                }
            }
            return fallback;
        }
    }
}
