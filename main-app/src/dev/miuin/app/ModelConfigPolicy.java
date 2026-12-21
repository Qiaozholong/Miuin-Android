package dev.miuin.app;

/**
 * Pure policy helpers for the native model settings page.
 *
 * <p>The stored API key is bound to the endpoint it was configured for. Saving (or testing)
 * a different endpoint while keeping the previously saved key requires explicit user
 * confirmation so a key can never be silently forwarded to a new host.
 */
final class ModelConfigPolicy {

    private ModelConfigPolicy() {
    }

    /**
     * Returns true when the normalized base URLs differ. Invalid/unparseable URLs fall back to
     * their trimmed text so any change still counts as a change (fail-closed).
     */
    static boolean endpointsDiffer(String savedBaseUrl, String newBaseUrl) {
        return !normalizeOrTrim(savedBaseUrl).equals(normalizeOrTrim(newBaseUrl));
    }

    private static String normalizeOrTrim(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        try {
            return ModelEndpoint.normalizeBaseUrl(trimmed);
        } catch (IllegalArgumentException e) {
            return trimmed;
        }
    }

    /**
     * Returns true when the user is about to reuse an already saved API key for a changed
     * endpoint without typing a new key, so an explicit confirmation dialog is required.
     */
    static boolean needsEndpointKeyConfirmation(String savedBaseUrl, boolean hasSavedKey,
                                                String newBaseUrl, String enteredKey) {
        if (!hasSavedKey) {
            return false;
        }
        if (enteredKey != null && !enteredKey.trim().isEmpty()) {
            return false;
        }
        String candidate = newBaseUrl == null ? "" : newBaseUrl.trim();
        if (candidate.isEmpty()) {
            return false;
        }
        // Invalid URLs are rejected by the store with a specific validation message.
        try {
            ModelEndpoint.normalizeBaseUrl(candidate);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String saved = savedBaseUrl == null ? "" : savedBaseUrl.trim();
        if (saved.isEmpty()) {
            return true;
        }
        return endpointsDiffer(saved, candidate);
    }
}
