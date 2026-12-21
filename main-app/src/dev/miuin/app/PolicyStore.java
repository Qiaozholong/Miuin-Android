package dev.miuin.app;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Native-only persistence for {@link ToolPolicy} (mode, per-tool rules, budgets, permanent
 * grants). Stored separately from model configuration so model connection settings and user data
 * are untouched. Never contains credentials, file contents, commands, or logs.
 */
final class PolicyStore {

    static final String FILE_NAME = "miuin-policy.json";
    private static final int MAX_STORE_BYTES = 64 * 1024;

    private PolicyStore() {
    }

    static ToolPolicy load(Context context) {
        if (context == null) {
            return ToolPolicy.defaults();
        }
        try {
            File file = new File(context.getFilesDir(), FILE_NAME);
            if (!file.isFile()) {
                return ToolPolicy.defaults();
            }
            if (file.length() <= 0 || file.length() > MAX_STORE_BYTES) {
                return ToolPolicy.defaults();
            }
            byte[] data = readBounded(file, MAX_STORE_BYTES);
            if (data == null) {
                return ToolPolicy.defaults();
            }
            return ToolPolicy.decodeStoreJson(new String(data, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return ToolPolicy.defaults();
        }
    }

    static void save(Context context, ToolPolicy policy) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        ToolPolicy safe = policy == null ? ToolPolicy.defaults() : policy;
        byte[] data = ToolPolicy.encodeStoreJson(safe).getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_STORE_BYTES) {
            throw new IllegalArgumentException("policy store too large");
        }
        try {
            writeAtomic(context, FILE_NAME, data);
        } catch (IOException e) {
            throw new IllegalStateException("policy save failed");
        }
    }

    private static byte[] readBounded(File file, int maxBytes) {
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

    private static void writeAtomic(Context context, String name, byte[] data) throws IOException {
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
}
