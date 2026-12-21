package dev.miuin.app;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Immutable, non-secret description of one saved model profile (provider endpoint + model +
 * opt-in advanced parameters + user supplied prices). The API key is never part of a profile; it
 * lives in a per-profile Android Keystore protected file managed by
 * {@link ModelProfileRepository}. Pure Java so it is unit-testable on the JVM.
 */
final class ModelProfile {

    static final String LEGACY_ID = "legacy";
    static final String PROVIDER_CUSTOM = "custom";
    static final String PROVIDER_DEEPSEEK = "deepseek";
    static final String PROVIDER_OPENAI = "openai";
    static final int MAX_NAME_LENGTH = 40;
    static final int MAX_CURRENCY_LENGTH = 8;
    static final int DEFAULT_MAX_TOKENS = 1024;
    static final int MAX_PRICE_SCALE = 6;
    static final BigDecimal MAX_PRICE = new BigDecimal("100000");
    static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9]{1,24}$");
    static final Pattern EFFORT_PATTERN = Pattern.compile("^[a-z]{3,12}$");
    static final Pattern PROVIDER_PATTERN = Pattern.compile("^[a-z0-9_-]{1,16}$");

    final String id;
    final String name;
    final String provider;
    final String baseUrl;
    final String model;
    final int maxTokens;
    final boolean enabled;
    /** Normalized endpoint the stored key is bound to; empty when no key is stored. */
    final String keyEndpoint;
    /** Opt-in advanced parameters: null/false/empty means "do not send". */
    final Double temperature;
    final Double topP;
    final boolean extendedMaxTokens;
    final boolean maxCompletionTokens;
    final String reasoningEffort;
    final boolean includeUsage;
    /** User supplied prices per 1,000,000 tokens; null means not set. */
    final BigDecimal inputPrice;
    final BigDecimal outputPrice;
    final BigDecimal cachedPrice;
    final String currency;

    private ModelProfile(Builder b) {
        this.id = b.id;
        this.name = b.name;
        this.provider = b.provider;
        this.baseUrl = b.baseUrl;
        this.model = b.model;
        this.maxTokens = b.maxTokens;
        this.enabled = b.enabled;
        this.keyEndpoint = b.keyEndpoint;
        this.temperature = b.temperature;
        this.topP = b.topP;
        this.extendedMaxTokens = b.extendedMaxTokens;
        this.maxCompletionTokens = b.maxCompletionTokens;
        this.reasoningEffort = b.reasoningEffort;
        this.includeUsage = b.includeUsage;
        this.inputPrice = b.inputPrice;
        this.outputPrice = b.outputPrice;
        this.cachedPrice = b.cachedPrice;
        this.currency = b.currency;
    }

    Builder toBuilder() {
        Builder b = new Builder();
        b.id = id;
        b.name = name;
        b.provider = provider;
        b.baseUrl = baseUrl;
        b.model = model;
        b.maxTokens = maxTokens;
        b.enabled = enabled;
        b.keyEndpoint = keyEndpoint;
        b.temperature = temperature;
        b.topP = topP;
        b.extendedMaxTokens = extendedMaxTokens;
        b.maxCompletionTokens = maxCompletionTokens;
        b.reasoningEffort = reasoningEffort;
        b.includeUsage = includeUsage;
        b.inputPrice = inputPrice;
        b.outputPrice = outputPrice;
        b.cachedPrice = cachedPrice;
        b.currency = currency;
        return b;
    }

    /** Normalized base URL, or "" when empty/invalid. */
    String normalizedBaseUrl() {
        return normalizeOrEmpty(baseUrl);
    }

    boolean hasAnyPrice() {
        return inputPrice != null || outputPrice != null || cachedPrice != null;
    }

    boolean hasAdvanced() {
        return temperature != null || topP != null || extendedMaxTokens || maxCompletionTokens
                || !reasoningEffort.isEmpty();
    }

    static String normalizeOrEmpty(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "";
        }
        try {
            return ModelEndpoint.normalizeBaseUrl(raw);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    // -------------------------------------------------------------------------
    // JSON mapping (values only; no secrets)
    // -------------------------------------------------------------------------

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("name", name);
        m.put("provider", provider);
        m.put("baseUrl", baseUrl);
        m.put("model", model);
        m.put("maxTokens", Long.valueOf(maxTokens));
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("keyEndpoint", keyEndpoint);
        if (temperature != null) {
            m.put("temperature", temperature);
        }
        if (topP != null) {
            m.put("topP", topP);
        }
        m.put("extendedMaxTokens", Boolean.valueOf(extendedMaxTokens));
        m.put("maxCompletionTokens", Boolean.valueOf(maxCompletionTokens));
        m.put("reasoningEffort", reasoningEffort);
        m.put("includeUsage", Boolean.valueOf(includeUsage));
        if (inputPrice != null) {
            m.put("inputPrice", inputPrice.toPlainString());
        }
        if (outputPrice != null) {
            m.put("outputPrice", outputPrice.toPlainString());
        }
        if (cachedPrice != null) {
            m.put("cachedPrice", cachedPrice.toPlainString());
        }
        m.put("currency", currency);
        return m;
    }

    /** Lenient decode of stored state. Returns null when the id is unusable. */
    static ModelProfile fromMap(Map<?, ?> m) {
        if (m == null) {
            return null;
        }
        String id = str(m.get("id"));
        if (!ID_PATTERN.matcher(id).matches()) {
            return null;
        }
        Builder b = new Builder();
        b.id = id;
        b.name = str(m.get("name"));
        b.provider = str(m.get("provider"));
        b.baseUrl = str(m.get("baseUrl"));
        b.model = str(m.get("model"));
        b.maxTokens = intOf(m.get("maxTokens"), DEFAULT_MAX_TOKENS);
        b.enabled = Boolean.TRUE.equals(m.get("enabled"));
        b.keyEndpoint = str(m.get("keyEndpoint"));
        b.temperature = dblOf(m.get("temperature"));
        b.topP = dblOf(m.get("topP"));
        b.extendedMaxTokens = Boolean.TRUE.equals(m.get("extendedMaxTokens"));
        b.maxCompletionTokens = Boolean.TRUE.equals(m.get("maxCompletionTokens"));
        b.reasoningEffort = str(m.get("reasoningEffort"));
        Object iu = m.get("includeUsage");
        b.includeUsage = iu instanceof Boolean && ((Boolean) iu).booleanValue();
        b.inputPrice = priceOf(m.get("inputPrice"));
        b.outputPrice = priceOf(m.get("outputPrice"));
        b.cachedPrice = priceOf(m.get("cachedPrice"));
        b.currency = str(m.get("currency"));
        return b.sanitized();
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : "";
    }

    private static int intOf(Object o, int def) {
        return o instanceof Number ? ((Number) o).intValue() : def;
    }

    private static Double dblOf(Object o) {
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                return Double.valueOf(d);
            }
        }
        return null;
    }

    private static BigDecimal priceOf(Object o) {
        try {
            if (o instanceof String && !((String) o).trim().isEmpty()) {
                return parsePrice((String) o, "价格");
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Parsing helpers shared with the settings UI
    // -------------------------------------------------------------------------

    /** Parses a user supplied per-1M-token price. Empty text means "not set" (null). */
    static BigDecimal parsePrice(String raw, String label) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        BigDecimal v;
        try {
            v = new BigDecimal(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + "必须是数字（每百万 tokens 的价格）。");
        }
        if (v.signum() < 0 || v.compareTo(MAX_PRICE) > 0) {
            throw new IllegalArgumentException(label + "必须在 0–100000 之间。");
        }
        if (v.scale() > MAX_PRICE_SCALE) {
            v = v.setScale(MAX_PRICE_SCALE, java.math.RoundingMode.HALF_UP);
        }
        return v.stripTrailingZeros().scale() < 0 ? v.setScale(0) : v.stripTrailingZeros();
    }

    static Double parseUnit(String raw, double min, double max, String label) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        double d;
        try {
            d = Double.parseDouble(t);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + "必须是数字。");
        }
        if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max) {
            throw new IllegalArgumentException(label + "必须在 " + trimNum(min) + "–" + trimNum(max) + " 之间。");
        }
        return Double.valueOf(d);
    }

    private static String trimNum(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    static boolean isValidName(String name) {
        if (name == null) {
            return false;
        }
        String t = name.trim();
        if (t.isEmpty() || t.length() > MAX_NAME_LENGTH) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            if (Character.isISOControl(t.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Builder
    // -------------------------------------------------------------------------

    static final class Builder {
        String id = "";
        String name = "";
        String provider = PROVIDER_CUSTOM;
        String baseUrl = "";
        String model = "";
        int maxTokens = DEFAULT_MAX_TOKENS;
        boolean enabled = false;
        String keyEndpoint = "";
        Double temperature = null;
        Double topP = null;
        boolean extendedMaxTokens = false;
        boolean maxCompletionTokens = false;
        String reasoningEffort = "";
        boolean includeUsage = true;
        BigDecimal inputPrice = null;
        BigDecimal outputPrice = null;
        BigDecimal cachedPrice = null;
        String currency = "USD";

        Builder id(String v) {
            id = v == null ? "" : v;
            return this;
        }

        Builder name(String v) {
            name = v == null ? "" : v.trim();
            return this;
        }

        Builder provider(String v) {
            provider = v == null ? PROVIDER_CUSTOM : v;
            return this;
        }

        Builder baseUrl(String v) {
            baseUrl = v == null ? "" : v.trim();
            return this;
        }

        Builder model(String v) {
            model = v == null ? "" : v.trim();
            return this;
        }

        Builder maxTokens(int v) {
            maxTokens = v;
            return this;
        }

        Builder enabled(boolean v) {
            enabled = v;
            return this;
        }

        Builder keyEndpoint(String v) {
            keyEndpoint = v == null ? "" : v;
            return this;
        }

        Builder temperature(Double v) {
            temperature = v;
            return this;
        }

        Builder topP(Double v) {
            topP = v;
            return this;
        }

        Builder extendedMaxTokens(boolean v) {
            extendedMaxTokens = v;
            return this;
        }

        Builder maxCompletionTokens(boolean v) {
            maxCompletionTokens = v;
            return this;
        }

        Builder reasoningEffort(String v) {
            reasoningEffort = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
            return this;
        }

        Builder includeUsage(boolean v) {
            includeUsage = v;
            return this;
        }

        Builder inputPrice(BigDecimal v) {
            inputPrice = v;
            return this;
        }

        Builder outputPrice(BigDecimal v) {
            outputPrice = v;
            return this;
        }

        Builder cachedPrice(BigDecimal v) {
            cachedPrice = v;
            return this;
        }

        Builder currency(String v) {
            currency = v == null ? "" : v.trim();
            return this;
        }

        /** Strict validation for user input. Throws a user-safe Chinese message. */
        ModelProfile build() {
            if (!id.isEmpty() && !ID_PATTERN.matcher(id).matches()) {
                throw new IllegalArgumentException("配置编号无效。");
            }
            if (name.isEmpty()) {
                throw new IllegalArgumentException("请填写配置名称（最多 " + MAX_NAME_LENGTH + " 字符）。");
            }
            if (!isValidName(name)) {
                throw new IllegalArgumentException("配置名称无效（最多 " + MAX_NAME_LENGTH + " 字符，不能含控制字符）。");
            }
            if (!PROVIDER_PATTERN.matcher(provider).matches()) {
                throw new IllegalArgumentException("服务商标识无效。");
            }
            String base = baseUrl.trim();
            if (!base.isEmpty()) {
                base = ModelEndpoint.normalizeBaseUrl(base);
            }
            String mdl = model.trim();
            if (!mdl.isEmpty() && !ModelEndpoint.isValidModelName(mdl)) {
                throw new IllegalArgumentException("模型名称无效（不能包含空白或路径字符，最多 128 字符）。");
            }
            int tokens = extendedMaxTokens
                    ? ModelEndpoint.clampMaxTokensExtended(maxTokens)
                    : ModelEndpoint.clampMaxTokens(maxTokens);
            if (temperature != null && !(temperature.doubleValue() >= 0 && temperature.doubleValue() <= 2)) {
                throw new IllegalArgumentException("temperature 必须在 0–2 之间。");
            }
            if (topP != null && !(topP.doubleValue() >= 0 && topP.doubleValue() <= 1)) {
                throw new IllegalArgumentException("top_p 必须在 0–1 之间。");
            }
            if (!reasoningEffort.isEmpty() && !EFFORT_PATTERN.matcher(reasoningEffort).matches()) {
                throw new IllegalArgumentException("推理强度只能是 3–12 个小写字母（例如 low、medium、high）。");
            }
            String cur = currency.trim();
            if (cur.length() > MAX_CURRENCY_LENGTH) {
                throw new IllegalArgumentException("币种标记最多 " + MAX_CURRENCY_LENGTH + " 字符。");
            }
            for (int i = 0; i < cur.length(); i++) {
                if (Character.isWhitespace(cur.charAt(i)) || Character.isISOControl(cur.charAt(i))) {
                    throw new IllegalArgumentException("币种标记不能包含空白或控制字符。");
                }
            }
            checkPrice(inputPrice, "输入价格");
            checkPrice(outputPrice, "输出价格");
            checkPrice(cachedPrice, "缓存命中价格");
            Builder c = copy();
            c.name = name.trim();
            c.baseUrl = base;
            c.model = mdl;
            c.maxTokens = tokens;
            c.currency = cur.isEmpty() ? "USD" : cur;
            c.keyEndpoint = keyEndpoint;
            return new ModelProfile(c);
        }

        /** Lenient normalization for stored/legacy state: invalid fields fall back to defaults. */
        ModelProfile sanitized() {
            Builder c = copy();
            String nm = name.trim();
            c.name = isValidName(nm) ? nm : "未命名配置";
            c.provider = PROVIDER_PATTERN.matcher(provider).matches() ? provider : PROVIDER_CUSTOM;
            c.baseUrl = normalizeOrEmpty(baseUrl);
            c.model = ModelEndpoint.isValidModelName(model) ? model.trim() : "";
            c.maxTokens = extendedMaxTokens
                    ? ModelEndpoint.clampMaxTokensExtended(maxTokens)
                    : ModelEndpoint.clampMaxTokens(maxTokens);
            c.temperature = temperature != null && temperature.doubleValue() >= 0
                    && temperature.doubleValue() <= 2 ? temperature : null;
            c.topP = topP != null && topP.doubleValue() >= 0 && topP.doubleValue() <= 1 ? topP : null;
            c.reasoningEffort = EFFORT_PATTERN.matcher(reasoningEffort).matches() ? reasoningEffort : "";
            String cur = currency.trim();
            boolean curOk = !cur.isEmpty() && cur.length() <= MAX_CURRENCY_LENGTH;
            for (int i = 0; curOk && i < cur.length(); i++) {
                if (Character.isWhitespace(cur.charAt(i)) || Character.isISOControl(cur.charAt(i))) {
                    curOk = false;
                }
            }
            c.currency = curOk ? cur : "USD";
            // A key binding is only meaningful when it is a valid normalized endpoint.
            c.keyEndpoint = normalizeOrEmpty(keyEndpoint);
            return new ModelProfile(c);
        }

        private Builder copy() {
            Builder c = new Builder();
            c.id = id;
            c.name = name;
            c.provider = provider;
            c.baseUrl = baseUrl;
            c.model = model;
            c.maxTokens = maxTokens;
            c.enabled = enabled;
            c.keyEndpoint = keyEndpoint;
            c.temperature = temperature;
            c.topP = topP;
            c.extendedMaxTokens = extendedMaxTokens;
            c.maxCompletionTokens = maxCompletionTokens;
            c.reasoningEffort = reasoningEffort;
            c.includeUsage = includeUsage;
            c.inputPrice = inputPrice;
            c.outputPrice = outputPrice;
            c.cachedPrice = cachedPrice;
            c.currency = currency;
            return c;
        }

        private static void checkPrice(BigDecimal v, String label) {
            if (v != null && (v.signum() < 0 || v.compareTo(MAX_PRICE) > 0)) {
                throw new IllegalArgumentException(label + "必须在 0–100000 之间。");
            }
        }
    }
}
