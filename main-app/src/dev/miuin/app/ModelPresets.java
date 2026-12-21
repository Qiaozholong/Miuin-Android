package dev.miuin.app;

/**
 * Built-in OpenAI-compatible provider presets shown on the native settings page.
 * Pure constants so they are unit-testable on the JVM; users may still edit the Base URL
 * and model ID to any custom endpoint/model.
 */
final class ModelPresets {

    static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com";
    static final String DEEPSEEK_MODEL = "deepseek-flash";

    static final String OPENAI_BASE_URL = "https://api.openai.com/v1";
    static final String OPENAI_MODEL = "gpt-4o-mini";

    private ModelPresets() {
    }
}
