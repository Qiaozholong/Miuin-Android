package dev.miuin.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Native encrypted storage for chat history state.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Encrypted with a dedicated AndroidKeyStore AES-256-GCM key under its own alias,
 *       completely separate from the model API key alias.</li>
 *   <li>Only ciphertext + random IV are written to an app-private file ({@code allowBackup=false}
 *       keeps it out of Android backup); WebView DOM storage stays disabled.</li>
 *   <li>Writes are atomic (temp file + atomic replace) so a failed save never truncates or
 *       corrupts the previously stored history. Reads never modify the file.</li>
 *   <li>Plaintext JSON is bounded to 2 MiB and validated before encryption and after decryption.</li>
 * </ul>
 *
 * <p>Callers serialize access on a single background executor; the static lock is a second
 * layer of safety.
 */
final class HistoryStore {

    static final String KEY_ALIAS = "miuin_history_key_v1";
    static final String FILE_NAME = "miuin-history.bin";

    private static final HistoryStore HISTORY = new HistoryStore(FILE_NAME, KEY_ALIAS);
    static final HistoryStore PREFERENCES =
            new HistoryStore("miuin-preferences.bin", "miuin_preferences_key_v1");
    static final HistoryStore SEARCH =
            new HistoryStore("miuin-search.bin", "miuin_search_key_v1");
    private final String fileName;
    private final String alias;
    // Ciphertext (<= 2 MiB + 16 B tag) base64-expanded plus IV; 3 MiB is a safe upper bound.
    private static final int MAX_FILE_BYTES = 3 * 1024 * 1024;
    private static final int MAX_IV_LENGTH = 64;
    private static final Object LOCK = new Object();

    private HistoryStore(String fileName, String alias) {
        this.fileName = fileName;
        this.alias = alias;
    }

    /**
     * Loads and decrypts the stored history JSON. Returns an empty string when no history has
     * been stored yet. Throws {@link IOException} when an existing store cannot be read/decrypted
     * or is invalid, so callers report a load failure instead of overwriting the data.
     */
    static String load(Context context) throws IOException {
        return HISTORY.read(context);
    }

    String read(Context context) throws IOException {
        synchronized (LOCK) {
            File file = new File(context.getFilesDir(), fileName);
            if (!file.isFile()) {
                return "";
            }
            byte[] data = readFileBounded(file, MAX_FILE_BYTES);
            if (data == null || data.length == 0) {
                throw new IOException("history store unreadable");
            }
            try {
                String text = new String(data, StandardCharsets.US_ASCII);
                String[] lines = text.split("\n");
                if (lines.length < 2) {
                    throw new IOException("history store malformed");
                }
                byte[] iv = Base64.decode(lines[0].trim(), Base64.NO_WRAP);
                byte[] ct = Base64.decode(lines[1].trim(), Base64.NO_WRAP);
                if (iv.length < 12 || iv.length > MAX_IV_LENGTH || ct.length == 0) {
                    throw new IOException("history store malformed");
                }
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                if (!ks.containsAlias(alias)) {
                    throw new IOException("history key missing");
                }
                SecretKey key = (SecretKey) ks.getKey(alias, null);
                if (key == null) {
                    throw new IOException("history key missing");
                }
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                byte[] plain = cipher.doFinal(ct);
                String json;
                try {
                    json = new String(plain, StandardCharsets.UTF_8);
                } finally {
                    java.util.Arrays.fill(plain, (byte) 0);
                }
                try {
                    validate(json);
                } catch (IllegalArgumentException e) {
                    throw new IOException("history store invalid");
                }
                return json;
            } catch (IOException e) {
                throw e;
            } catch (Throwable t) {
                throw new IOException("history decrypt failed");
            }
        }
    }

    /**
     * Encrypts and atomically writes validated history JSON. Throws
     * {@link IllegalArgumentException} for invalid/oversized input (existing data untouched) and
     * {@link IOException} when encryption or storage fails (existing data untouched).
     */
    static void save(Context context, String json) throws IOException {
        HISTORY.write(context, json);
    }

    void write(Context context, String json) throws IOException {
        validate(json);
        byte[] plain = json.getBytes(StandardCharsets.UTF_8);
        byte[] encrypted;
        try {
            encrypted = encrypt(context, plain);
        } catch (Throwable t) {
            throw new IOException("history encrypt failed");
        } finally {
            java.util.Arrays.fill(plain, (byte) 0);
        }
        synchronized (LOCK) {
            writeAtomic(context, encrypted);
        }
    }

    private void validate(String json) {
        if (this == HISTORY) {
            HistoryCodec.validate(json);
            return;
        }
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > 512 * 1024) {
            throw new IllegalArgumentException("invalid settings size");
        }
        try {
            MiniJson.parseObject(json);
        } catch (MiniJson.JsonException e) {
            throw new IllegalArgumentException("invalid settings");
        }
    }

    private byte[] encrypt(Context context, byte[] plain) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(alias)) {
            KeyGenerator kg = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    alias,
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
        SecretKey key = (SecretKey) ks.getKey(alias, null);
        if (key == null) {
            throw new IllegalStateException("keystore key unavailable");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain);
        String encoded = Base64.encodeToString(iv, Base64.NO_WRAP)
                + "\n" + Base64.encodeToString(ct, Base64.NO_WRAP);
        return encoded.getBytes(StandardCharsets.US_ASCII);
    }

    private void writeAtomic(Context context, byte[] data) throws IOException {
        File dir = context.getFilesDir();
        File tmp = new File(dir, fileName + ".tmp");
        File target = new File(dir, fileName);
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
        boolean moved = false;
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } catch (Throwable ignored) {
        }
        if (!moved) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                moved = true;
            } catch (Throwable ignored) {
            }
        }
        if (!moved) {
            try {
                tmp.delete();
            } catch (Throwable ignored) {
            }
            throw new IOException("history replace failed");
        }
    }

    private static byte[] readFileBounded(File file, int maxBytes) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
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
