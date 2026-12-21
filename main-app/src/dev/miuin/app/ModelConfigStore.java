package dev.miuin.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Native-only model configuration and Android Keystore protection for the user API key.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>API key is encrypted with an AES-256-GCM key held in AndroidKeyStore (never exportable);
 *       only ciphertext + random IV are stored in app-private files.</li>
 *   <li>Non-secret metadata (base URL, model, max output tokens, enabled) is stored separately;
 *       {@code allowBackup=false} keeps both out of Android backup.</li>
 *   <li>API key is never exposed to WebView, prompts, tools, logs, or the Runtime package.</li>
 *   <li>Endpoint validation is enforced here via {@link ModelEndpoint}.</li>
 * </ul>
 */
final class ModelConfigStore {

    static final String KEY_ALIAS = "miuin_model_key_v1";
    static final int DEFAULT_MAX_TOKENS = 1024;
    private static final String CONFIG_FILE = "miuin-model.json";
    private static final String SECRET_FILE = "miuin-model-secret.bin";
    private static final int MAX_CONFIG_BYTES = 8 * 1024;
    private static final int MAX_SECRET_BYTES = 8 * 1024;
    private static final int MAX_KEY_LENGTH = 512;

    static final class Config {
        final ModelProfile profile;
        final String baseUrl;
        final String model;
        final int maxTokens;
        final boolean enabled;
        final boolean hasKey;

        Config(String baseUrl, String model, int maxTokens, boolean enabled, boolean hasKey, ModelProfile profile) {
            this.profile = profile;
            this.baseUrl = baseUrl == null ? "" : baseUrl;
            this.model = model == null ? "" : model;
            this.maxTokens = maxTokens;
            this.enabled = enabled;
            this.hasKey = hasKey;
        }
    }

    private ModelConfigStore() {
    }

    private static Config readMetadata(Context context) {
        context = ProfileStore.scope(context);
        String baseUrl = "";
        String model = "";
        int maxTokens = DEFAULT_MAX_TOKENS;
        boolean enabled = false;
        try {
            File file = new File(context.getFilesDir(), CONFIG_FILE);
            if (file.isFile()) {
                byte[] data = readFileBounded(file, MAX_CONFIG_BYTES);
                if (data != null) {
                    JSONObject obj = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    baseUrl = obj.optString("baseUrl", "");
                    model = obj.optString("model", "");
                    maxTokens = ModelEndpoint.clampMaxTokens(obj.optInt("maxTokens", DEFAULT_MAX_TOKENS));
                    enabled = obj.optBoolean("enabled", false);
                }
            }
        } catch (Throwable ignored) {
        }
        return new Config(baseUrl, model, maxTokens, enabled, hasSecretFile(context),
                ProfileStore.options(context, ProfileStore.scope(context).id));
    }

    private static boolean hasSecretFile(Context context) {
        try {
            File f = new File(context.getFilesDir(), SECRET_FILE);
            return f.isFile() && f.length() > 0 && f.length() <= MAX_SECRET_BYTES;
        } catch (Throwable t) {
            return false;
        }
    }

    static Config load(Context context) {
        return readMetadata(context);
    }

    static Config summaryConfig(Context context) {
        String id = ProfileStore.prefs(context).getString("summary", "");
        return id.isEmpty() ? null : readMetadata(new ProfileStore(context, id));
    }

    static ModelClient.Config clientConfig(Config c) {
        return new ModelClient.Config(c.baseUrl, c.model, c.maxTokens, c.profile);
    }

    static synchronized String keyFor(Context context, Config expected) {
        ProfileStore scope = new ProfileStore(context, expected.profile.id);
        Config now = readMetadata(scope);
        if (!now.baseUrl.equals(expected.baseUrl) || !now.model.equals(expected.model)) return null;
        return readApiKey(scope);
    }

    static boolean isReady(Context context) {
        Config c = readMetadata(context);
        if (!c.enabled || !c.hasKey) {
            return false;
        }
        try {
            ModelEndpoint.normalizeBaseUrl(c.baseUrl);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return ModelEndpoint.isValidModelName(c.model);
    }

    /**
     * Saves metadata and optionally replaces the API key. {@code newKey == null} keeps any existing
     * stored secret. Throws {@link IllegalArgumentException} with a user-safe message on invalid
     * input; never includes key material in messages.
     */
    static synchronized void save(Context context, String rawBaseUrl, String rawModel, int maxTokens,
                     boolean enabled, String newKey) {
        save(context, rawBaseUrl, rawModel, maxTokens, enabled, newKey, false);
    }

    /**
     * Same as {@link #save(Context, String, String, int, boolean, String)} but when
     * {@code confirmKeyReuseForNewEndpoint} is true the caller has explicitly confirmed reusing
     * the previously stored API key with a changed Base URL. Without that confirmation a changed
     * endpoint with an existing key is rejected so the saved key is never silently forwarded.
     */
    static synchronized void save(Context context, String rawBaseUrl, String rawModel, int maxTokens,
                     boolean enabled, String newKey, boolean confirmKeyReuseForNewEndpoint) {
        context = ProfileStore.scope(context);
        String baseUrl = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        String model = rawModel == null ? "" : rawModel.trim();
        int tokens = ModelEndpoint.clampMaxTokens(maxTokens);

        boolean replacingKey = newKey != null && !newKey.isEmpty();
        boolean willHaveKey = replacingKey || hasSecretFile(context);

        if (!baseUrl.isEmpty()) {
            baseUrl = ModelEndpoint.normalizeBaseUrl(baseUrl);
        }
        if (!model.isEmpty() && !ModelEndpoint.isValidModelName(model)) {
            throw new IllegalArgumentException("模型名称无效（不能包含空白或路径字符，最多 128 字符）。");
        }
        if (!replacingKey && !baseUrl.isEmpty() && willHaveKey
                && !confirmKeyReuseForNewEndpoint) {
            String oldBaseUrl = "";
            try {
                File file = new File(context.getFilesDir(), CONFIG_FILE);
                if (file.isFile()) {
                    byte[] data = readFileBounded(file, MAX_CONFIG_BYTES);
                    if (data != null) {
                        oldBaseUrl = new JSONObject(new String(data, StandardCharsets.UTF_8))
                                .optString("baseUrl", "");
                    }
                }
            } catch (Throwable ignored) {
            }
            if (ModelConfigPolicy.endpointsDiffer(oldBaseUrl, baseUrl)) {
                throw new IllegalArgumentException(
                        "服务地址已变更，沿用已保存的 API Key 需要明确确认，或请输入新的 API Key。");
            }
        }
        if (enabled) {
            if (baseUrl.isEmpty()) {
                throw new IllegalArgumentException("启用模型服务前必须填写 HTTPS Base URL。");
            }
            if (model.isEmpty()) {
                throw new IllegalArgumentException("启用模型服务前必须填写模型名称。");
            }
            if (!willHaveKey) {
                throw new IllegalArgumentException("启用模型服务前必须填写 API Key。");
            }
        }
        if (replacingKey) {
            newKey = newKey.trim();
            validateKey(newKey);
            try {
                byte[] encrypted = encryptKey(context, newKey);
                writeFileAtomic(context, SECRET_FILE, encrypted);
            } catch (Throwable t) {
                throw new IllegalArgumentException("无法使用 Android Keystore 保存 API Key，请重试。");
            }
        }
        try {
            JSONObject obj = new JSONObject();
            obj.put("baseUrl", baseUrl);
            obj.put("model", model);
            obj.put("maxTokens", tokens);
            obj.put("enabled", enabled);
            writeFileAtomic(context, CONFIG_FILE,
                    obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            throw new IllegalArgumentException("保存模型配置失败，请重试。");
        }
    }

    static void validateKey(String key) {
        if (key == null) {
            throw new IllegalArgumentException("API Key 无效。");
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("API Key 长度无效（1–512 字符）。");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new IllegalArgumentException("API Key 只能包含可见 ASCII 字符，不能包含空白或控制字符。");
            }
        }
    }

    static synchronized void clearKey(Context context) {
        context = ProfileStore.scope(context);
        try {
            context.deleteFile(SECRET_FILE);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Decrypts the stored API key into memory for a single request. Returns {@code null} when no
     * key is stored or decryption fails (e.g. Keystore key invalidated).
     */
    static synchronized String readApiKey(Context context) {
        context = ProfileStore.scope(context);
        try {
            File file = new File(context.getFilesDir(), SECRET_FILE);
            if (!file.isFile()) {
                return null;
            }
            byte[] data = readFileBounded(file, MAX_SECRET_BYTES);
            if (data == null) {
                return null;
            }
            String text = new String(data, StandardCharsets.US_ASCII);
            String[] lines = text.split("\n");
            if (lines.length < 2) {
                return null;
            }
            byte[] iv = Base64.decode(lines[0].trim(), Base64.NO_WRAP);
            byte[] ct = Base64.decode(lines[1].trim(), Base64.NO_WRAP);
            if (iv.length < 12 || ct.length == 0) {
                return null;
            }
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (!ks.containsAlias(ProfileStore.alias(context))) {
                return null;
            }
            SecretKey key = (SecretKey) ks.getKey(ProfileStore.alias(context), null);
            if (key == null) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(ct);
            try {
                return new String(plain, StandardCharsets.UTF_8);
            } finally {
                java.util.Arrays.fill(plain, (byte) 0);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] encryptKey(Context context, String plainKey) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ProfileStore.alias(context))) {
            KeyGenerator kg = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    ProfileStore.alias(context),
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build();
            kg.init(spec);
            kg.generateKey();
        }
        SecretKey key = (SecretKey) ks.getKey(ProfileStore.alias(context), null);
        if (key == null) {
            throw new IllegalStateException("keystore key unavailable");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plainKey.getBytes(StandardCharsets.UTF_8));
        String encoded = Base64.encodeToString(iv, Base64.NO_WRAP)
                + "\n" + Base64.encodeToString(ct, Base64.NO_WRAP);
        return encoded.getBytes(StandardCharsets.US_ASCII);
    }

    private static void writeFileAtomic(Context context, String name, byte[] data) throws IOException {
        File dir = context.getFilesDir();
        File tmp = new File(dir, name + ".tmp");
        File target = new File(dir, name);
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.flush();
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        if (!tmp.renameTo(target)) {
            // Fallback for filesystems without atomic rename-over.
            FileOutputStream fallback = new FileOutputStream(target);
            try {
                fallback.write(data);
                fallback.flush();
            } finally {
                try {
                    fallback.close();
                } catch (IOException ignored) {
                }
            }
            try {
                tmp.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static byte[] readFileBounded(File file, int maxBytes) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
