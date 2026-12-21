package dev.miuin.runtime;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Offline streaming installer for the Miuin ARM64 Linux rootfs ({@code miuin/rootfs.gz}).
 *
 * <p>Reads {@code miuin/rootfs.gz} directly from the installed APK without making a compressed
 * copy on disk, verifies both the outer {@code miuin/rootfs.sha256} and inner {@code MIUINRF1}
 * content digest, enforces strict path/mode/links-last/bounds invariants, stages into a sibling
 * temporary directory, and commits atomically to {@code filesDir/linux/rootfs}.
 *
 * <p>The persistent host directory {@code filesDir/linux/workspace} is created if missing and is
 * never wiped or modified on install, upgrade, or failure.
 */
public final class LinuxInstaller {

    public static final String APK_ROOTFS_ENTRY = "miuin/rootfs.gz";
    public static final String APK_SHA256_ENTRY = "miuin/rootfs.sha256";

    static final String LINUX_DIR_NAME = "linux";
    static final String ROOTFS_DIR_NAME = "rootfs";
    static final String WORKSPACE_DIR_NAME = "workspace";
    static final String STATE_FILE_NAME = ".rootfs-state";
    static final String ROOTFS_MARKER_NAME = ".miuin-rootfs-sha256";
    static final String STAGING_PREFIX = "rootfs.staging-";
    static final String BACKUP_PREFIX = "rootfs.old-";

    static final byte[] MAGIC = new byte[] {'M', 'I', 'U', 'I', 'N', 'R', 'F', '1'};
    static final int FORMAT_VERSION = 1;

    static final int TYPE_DIR = 0x01;
    static final int TYPE_FILE = 0x02;
    static final int TYPE_HARDLINK = 0x03;
    static final int TYPE_SYMLINK = 0x04;
    static final int TYPE_END = 0xFF;

    static final int MODE_MASK = 0777;

    static final long DEFAULT_MAX_COMPRESSED_BYTES = 256L * 1024L * 1024L;
    static final long DEFAULT_MAX_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L;
    static final long DEFAULT_MAX_SINGLE_FILE_BYTES = 128L * 1024L * 1024L;
    static final int DEFAULT_MAX_ENTRIES = 65536;
    static final int DEFAULT_MAX_PATH_BYTES = 1024;
    static final int DEFAULT_MAX_LINK_TARGET_BYTES = 1024;
    static final int DEFAULT_MAX_PATH_DEPTH = 64;

    private static final int IO_BUFFER_SIZE = 65536;
    private static final int MAX_SHA_ENTRY_BYTES = 256;
    private static final Object INSTALL_LOCK = new Object();

    private LinuxInstaller() {}

    public static File getLinuxDir(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        return new File(context.getFilesDir(), LINUX_DIR_NAME);
    }

    public static File getRootfsDir(Context context) {
        return new File(getLinuxDir(context), ROOTFS_DIR_NAME);
    }

    public static File getWorkspaceDir(Context context) {
        return new File(getLinuxDir(context), WORKSPACE_DIR_NAME);
    }

    /**
     * Verifies an existing rootfs installation or extracts a fresh copy from the APK.
     * Blocking method intended to run on a background thread.
     */
    public static void ensure(Context context, Consumer<String> progress) throws IOException {
        if (context == null) {
            throw new IOException("Context is null");
        }
        File filesDir = context.getFilesDir();
        if (filesDir == null) {
            throw new IOException("Context.getFilesDir() returned null");
        }
        String sourceDir =
                context.getApplicationInfo() != null ? context.getApplicationInfo().sourceDir : null;
        if (sourceDir == null || sourceDir.isEmpty()) {
            throw new IOException("ApplicationInfo.sourceDir is unavailable");
        }
        File apkFile = new File(sourceDir);
        File linuxDir = new File(filesDir, LINUX_DIR_NAME);
        ensureFromApk(apkFile, linuxDir, progress, AndroidFsOps.INSTANCE, Bounds.DEFAULT);
    }

    /**
     * Returns the lowercase SHA-256 hex of the bundled {@code miuin/rootfs.gz} entry declared in
     * {@code miuin/rootfs.sha256} inside the installed APK, or {@code null} on any error.
     */
    public static String getBundledRootfsSha256(Context context) {
        if (context == null || context.getApplicationInfo() == null) {
            return null;
        }
        String sourceDir = context.getApplicationInfo().sourceDir;
        if (sourceDir == null || sourceDir.isEmpty()) {
            return null;
        }
        try (ZipFile zipFile = new ZipFile(sourceDir)) {
            ZipEntry shaEntry = zipFile.getEntry(APK_SHA256_ENTRY);
            if (shaEntry == null) {
                return null;
            }
            return readExpectedSha256(zipFile, shaEntry);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Reports whether the persistent rootfs is already installed and matches the bundled SHA-256.
     * Never extracts or modifies anything; safe to call from Binder threads.
     */
    public static boolean isInstalled(Context context) {
        if (context == null) {
            return false;
        }
        String expected = getBundledRootfsSha256(context);
        if (expected == null) {
            return false;
        }
        File linuxDir = getLinuxDir(context);
        File stateFile = new File(linuxDir, STATE_FILE_NAME);
        File rootfsDir = new File(linuxDir, ROOTFS_DIR_NAME);
        try {
            return isInstalledAndValid(stateFile, rootfsDir, expected, AndroidFsOps.INSTANCE);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Package-private testable entry point operating directly on an APK file and target linux dir.
     */
    static void ensureFromApk(
            File apkFile, File linuxDir, Consumer<String> progress, FsOps fsOps)
            throws IOException {
        ensureFromApk(apkFile, linuxDir, progress, fsOps, Bounds.DEFAULT);
    }

    static void ensureFromApk(
            File apkFile, File linuxDir, Consumer<String> progress, FsOps fsOps, Bounds bounds)
            throws IOException {
        if (apkFile == null || !apkFile.isFile()) {
            throw new IOException("APK file not found: " + apkFile);
        }
        if (linuxDir == null) {
            throw new IOException("Target linux directory is null");
        }
        if (fsOps == null) {
            throw new IOException("FsOps is null");
        }
        if (bounds == null) {
            throw new IOException("Bounds is null");
        }

        synchronized (INSTALL_LOCK) {
            ensureDirectory(linuxDir, 0755, fsOps);
            File workspaceDir = new File(linuxDir, WORKSPACE_DIR_NAME);
            ensureDirectory(workspaceDir, 0755, fsOps);

            cleanupLeftoverDirs(linuxDir, fsOps);

            File rootfsDir = new File(linuxDir, ROOTFS_DIR_NAME);
            File stateFile = new File(linuxDir, STATE_FILE_NAME);

            try (ZipFile zipFile = new ZipFile(apkFile)) {
                ZipEntry shaEntry = zipFile.getEntry(APK_SHA256_ENTRY);
                if (shaEntry == null) {
                    throw new IOException("APK is missing " + APK_SHA256_ENTRY);
                }
                ZipEntry gzEntry = zipFile.getEntry(APK_ROOTFS_ENTRY);
                if (gzEntry == null) {
                    throw new IOException("APK is missing " + APK_ROOTFS_ENTRY);
                }

                String expectedSha256 = readExpectedSha256(zipFile, shaEntry);
                report(progress, "Checking Linux rootfs installation...");

                if (isInstalledAndValid(stateFile, rootfsDir, expectedSha256, fsOps)) {
                    ensureWorkspaceMountpoint(rootfsDir, fsOps);
                    ensureDirectory(workspaceDir, 0755, fsOps);
                    report(progress, "Linux rootfs ready.");
                    return;
                }

                long declaredCompressedSize = gzEntry.getSize();
                if (declaredCompressedSize > bounds.maxCompressedBytes) {
                    throw new IOException(
                            "Rootfs archive exceeds compressed size limit: "
                                    + declaredCompressedSize);
                }

                String nonce = UUID.randomUUID().toString().replace("-", "");
                File stagingDir = new File(linuxDir, STAGING_PREFIX + nonce);
                if (stagingDir.exists() || fsOps.isSymbolicLink(stagingDir)) {
                    deleteRecursively(stagingDir, fsOps);
                }
                if (!stagingDir.mkdir()) {
                    throw new IOException("Failed to create staging directory: " + stagingDir);
                }
                fsOps.chmod(stagingDir, 0755);

                ExtractResult result;
                boolean committed = false;
                try {
                    report(progress, "Extracting offline Linux rootfs...");
                    result =
                            extractAndVerify(
                                    zipFile,
                                    gzEntry,
                                    expectedSha256,
                                    stagingDir,
                                    progress,
                                    fsOps,
                                    bounds);

                    ensureWorkspaceMountpoint(stagingDir, fsOps);
                    writeRootfsMarker(stagingDir, expectedSha256, fsOps);
                    applyDeferredDirModes(result.deferredDirModes, fsOps);

                    report(progress, "Finalizing Linux rootfs...");
                    commitAtomically(
                            linuxDir,
                            stagingDir,
                            rootfsDir,
                            stateFile,
                            expectedSha256,
                            result.entryCount,
                            nonce,
                            fsOps);
                    committed = true;
                } finally {
                    if (!committed) {
                        deleteRecursivelyQuietly(stagingDir, fsOps);
                    }
                }

                // Double-check persistent host workspace and guest mountpoint after commit.
                ensureDirectory(workspaceDir, 0755, fsOps);
                ensureWorkspaceMountpoint(rootfsDir, fsOps);
                report(progress, "Linux rootfs ready.");
            }
        }
    }

    private static String readExpectedSha256(ZipFile zipFile, ZipEntry shaEntry)
            throws IOException {
        long size = shaEntry.getSize();
        if (size > MAX_SHA_ENTRY_BYTES) {
            throw new IOException("Invalid " + APK_SHA256_ENTRY + " length: " + size);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[256];
        try (InputStream in = zipFile.getInputStream(shaEntry)) {
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_SHA_ENTRY_BYTES) {
                    throw new IOException(APK_SHA256_ENTRY + " exceeds maximum length");
                }
                baos.write(buf, 0, n);
            }
        }
        String raw = new String(baos.toByteArray(), StandardCharsets.US_ASCII).trim();
        if (!isLowercaseSha256Hex(raw)) {
            throw new IOException("Invalid SHA-256 hex in " + APK_SHA256_ENTRY);
        }
        return raw;
    }

    private static boolean isLowercaseSha256Hex(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInstalledAndValid(
            File stateFile, File rootfsDir, String expectedSha256, FsOps fsOps) {
        if (!stateFile.isFile() || fsOps.isSymbolicLink(stateFile)) {
            return false;
        }
        if (!rootfsDir.isDirectory() || fsOps.isSymbolicLink(rootfsDir)) {
            return false;
        }
        File marker = new File(rootfsDir, ROOTFS_MARKER_NAME);
        if (!marker.isFile() || fsOps.isSymbolicLink(marker)) {
            return false;
        }
        try {
            String format = null;
            String sha = null;
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(
                                    new FileInputStream(stateFile), StandardCharsets.US_ASCII))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        String k = line.substring(0, eq).trim();
                        String v = line.substring(eq + 1).trim();
                        if ("format".equals(k)) {
                            format = v;
                        } else if ("sha256".equals(k)) {
                            sha = v;
                        }
                    }
                }
            }
            if (!"MIUINRF1".equals(format) || !expectedSha256.equals(sha)) {
                return false;
            }
            String markerSha = readSmallAsciiFile(marker, 128).trim();
            return expectedSha256.equals(markerSha);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String readSmallAsciiFile(File file, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[128];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            int total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Marker file exceeds max length");
                }
                out.write(buf, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static ExtractResult extractAndVerify(
            ZipFile zipFile,
            ZipEntry gzEntry,
            String expectedCompressedSha256,
            File stagingDir,
            Consumer<String> progress,
            FsOps fsOps,
            Bounds bounds)
            throws IOException {
        long declaredCompressedSize = gzEntry.getSize();
        byte[] ioBuf = new byte[IO_BUFFER_SIZE];

        Set<String> seenPaths = new HashSet<String>();
        Set<String> regularFiles = new HashSet<String>();
        long linkBudget = 64L * 1024 * 1024;
        List<DeferredMode> deferredDirModes = new ArrayList<DeferredMode>();
        boolean linksPhase = false;
        int entryCount = 0;
        long totalFileBytes = 0L;
        long lastProgressBytes = 0L;
        int lastProgressEntries = 0;

        try (InputStream rawEntryStream = zipFile.getInputStream(gzEntry)) {
            BoundedDigestInputStream compressedStream =
                    new BoundedDigestInputStream(
                            rawEntryStream,
                            bounds.maxCompressedBytes,
                            "Compressed archive exceeds limit");

            NonClosingInputStream nonClosingCompressed =
                    new NonClosingInputStream(compressedStream);

            try (GZIPInputStream gzipStream =
                    new GZIPInputStream(nonClosingCompressed, IO_BUFFER_SIZE)) {
                BoundedDigestInputStream innerStream =
                        new BoundedDigestInputStream(
                                gzipStream,
                                bounds.maxUncompressedBytes,
                                "Uncompressed archive exceeds limit");

                // 1. Validate 16-byte MIUINRF1 header.
                byte[] header = new byte[16];
                readFully(innerStream, header, 0, 16);
                for (int i = 0; i < MAGIC.length; i++) {
                    if (header[i] != MAGIC[i]) {
                        throw new IOException("Invalid rootfs archive magic");
                    }
                }
                int version = readU16BE(header, 8);
                int flags = readU16BE(header, 10);
                long reserved = readU32BE(header, 12);
                if (version != FORMAT_VERSION) {
                    throw new IOException("Unsupported rootfs archive version: " + version);
                }
                if (flags != 0 || reserved != 0L) {
                    throw new IOException(
                            "Unsupported rootfs archive flags/reserved: "
                                    + flags
                                    + "/"
                                    + reserved);
                }

                // 2. Stream records until TYPE_END.
                boolean sawEnd = false;
                while (true) {
                    int tag = innerStream.read();
                    if (tag == -1) {
                        throw new EOFException("Unexpected EOF before TYPE_END");
                    }

                    if (tag == TYPE_END) {
                        byte[] footerMeta = new byte[12];
                        readFully(innerStream, footerMeta, 0, 12);
                        long recEntries = readU32BE(footerMeta, 0);
                        long recFileBytes = readI64BE(footerMeta, 4);

                        byte[] actualContentDigest = innerStream.finishDigest();
                        byte[] expectedContentDigest = new byte[32];
                        readFully(innerStream, expectedContentDigest, 0, 32);

                        if (innerStream.read() != -1) {
                            throw new IOException("Trailing uncompressed data after TYPE_END");
                        }
                        if (recEntries != entryCount) {
                            throw new IOException(
                                    "Archive entry count mismatch: footer="
                                            + recEntries
                                            + " actual="
                                            + entryCount);
                        }
                        if (recFileBytes != totalFileBytes) {
                            throw new IOException(
                                    "Archive total file bytes mismatch: footer="
                                            + recFileBytes
                                            + " actual="
                                            + totalFileBytes);
                        }
                        if (!MessageDigest.isEqual(actualContentDigest, expectedContentDigest)) {
                            throw new IOException("Archive content SHA-256 verification failed");
                        }
                        sawEnd = true;
                        break;
                    }

                    entryCount++;
                    if (entryCount > bounds.maxEntries) {
                        throw new IOException(
                                "Archive entry count exceeds limit: " + bounds.maxEntries);
                    }

                    if (tag == TYPE_DIR) {
                        if (linksPhase) {
                            throw new IOException(
                                    "Links-last violation: directory record after link");
                        }
                        byte[] meta = new byte[4];
                        readFully(innerStream, meta, 0, 4);
                        int mode = validateMode(readU16BE(meta, 0));
                        int pathLen = readU16BE(meta, 2);
                        String relPath =
                                readValidatedPath(
                                        innerStream, pathLen, bounds.maxPathBytes, bounds.maxDepth);
                        if (!seenPaths.add(relPath)) {
                            throw new IOException("Duplicate archive path: " + relPath);
                        }
                        File targetDir = resolveStagingChild(stagingDir, relPath);
                        ensureParentDirsInStaging(stagingDir, targetDir.getParentFile(), fsOps);
                        if (targetDir.exists() || fsOps.isSymbolicLink(targetDir)) {
                            if (!targetDir.isDirectory() || fsOps.isSymbolicLink(targetDir)) {
                                throw new IOException(
                                        "Directory collides with non-directory: " + relPath);
                            }
                        } else if (!targetDir.mkdir()) {
                            throw new IOException("Failed to create directory: " + relPath);
                        }
                        if ((mode & 0700) != 0700) {
                            fsOps.chmod(targetDir, 0700);
                            deferredDirModes.add(new DeferredMode(relPath, targetDir, mode));
                        } else {
                            fsOps.chmod(targetDir, mode);
                        }
                    } else if (tag == TYPE_FILE) {
                        if (linksPhase) {
                            throw new IOException("Links-last violation: file record after link");
                        }
                        byte[] meta = new byte[4];
                        readFully(innerStream, meta, 0, 4);
                        int mode = validateMode(readU16BE(meta, 0));
                        int pathLen = readU16BE(meta, 2);
                        String relPath =
                                readValidatedPath(
                                        innerStream, pathLen, bounds.maxPathBytes, bounds.maxDepth);
                        if (!seenPaths.add(relPath)) {
                            throw new IOException("Duplicate archive path: " + relPath);
                        }
                        byte[] sizeBuf = new byte[8];
                        readFully(innerStream, sizeBuf, 0, 8);
                        long fileSize = readI64BE(sizeBuf, 0);
                        if (fileSize < 0L || fileSize > bounds.maxSingleFileBytes) {
                            throw new IOException(
                                    "File size out of bounds for " + relPath + ": " + fileSize);
                        }
                        totalFileBytes += fileSize;
                        if (totalFileBytes < 0L || totalFileBytes > bounds.maxUncompressedBytes) {
                            throw new IOException("Total extracted file bytes exceed limit");
                        }

                        File targetFile = resolveStagingChild(stagingDir, relPath);
                        ensureParentDirsInStaging(stagingDir, targetFile.getParentFile(), fsOps);
                        if (targetFile.exists() || fsOps.isSymbolicLink(targetFile)) {
                            throw new IOException("File target already exists: " + relPath);
                        }
                        try (OutputStream fos = fsOps.openFileForWrite(targetFile)) {
                            long remaining = fileSize;
                            while (remaining > 0L) {
                                int toRead = (int) Math.min(remaining, ioBuf.length);
                                int n = innerStream.read(ioBuf, 0, toRead);
                                if (n == -1) {
                                    throw new EOFException(
                                            "Unexpected EOF while reading file: " + relPath);
                                }
                                fos.write(ioBuf, 0, n);
                                remaining -= n;
                            }
                        }
                        fsOps.chmod(targetFile, mode);
                        regularFiles.add(relPath);
                    } else if (tag == TYPE_HARDLINK) {
                        linksPhase = true;
                        byte[] lenBuf = new byte[2];
                        readFully(innerStream, lenBuf, 0, 2);
                        int pathLen = readU16BE(lenBuf, 0);
                        String relPath =
                                readValidatedPath(
                                        innerStream, pathLen, bounds.maxPathBytes, bounds.maxDepth);
                        if (!seenPaths.add(relPath)) {
                            throw new IOException("Duplicate archive path: " + relPath);
                        }
                        readFully(innerStream, lenBuf, 0, 2);
                        int targetLen = readU16BE(lenBuf, 0);
                        String targetRelPath =
                                readValidatedPath(
                                        innerStream,
                                        targetLen,
                                        bounds.maxLinkTargetBytes,
                                        bounds.maxDepth);
                        if (!regularFiles.contains(targetRelPath)) {
                            throw new IOException(
                                    "Hardlink target is not an extracted regular file: "
                                            + targetRelPath);
                        }
                        File linkFile = resolveStagingChild(stagingDir, relPath);
                        File targetFile = resolveStagingChild(stagingDir, targetRelPath);
                        ensureParentDirsInStaging(stagingDir, linkFile.getParentFile(), fsOps);
                        if (linkFile.exists() || fsOps.isSymbolicLink(linkFile)) {
                            throw new IOException("Hardlink path already exists: " + relPath);
                        }
                        // Bound disk amplification even when Android requires independent copies.
                        linkBudget -= targetFile.length();
                        if (linkBudget < 0) throw new IOException("Hardlink expansion exceeds 64 MiB");
                        fsOps.hardlink(targetFile, linkFile);
                    } else if (tag == TYPE_SYMLINK) {
                        linksPhase = true;
                        byte[] lenBuf = new byte[2];
                        readFully(innerStream, lenBuf, 0, 2);
                        int pathLen = readU16BE(lenBuf, 0);
                        String relPath =
                                readValidatedPath(
                                        innerStream, pathLen, bounds.maxPathBytes, bounds.maxDepth);
                        if (!seenPaths.add(relPath)) {
                            throw new IOException("Duplicate archive path: " + relPath);
                        }
                        readFully(innerStream, lenBuf, 0, 2);
                        int targetLen = readU16BE(lenBuf, 0);
                        String target =
                                readValidatedSymlinkTarget(
                                        innerStream, targetLen, bounds.maxLinkTargetBytes);
                        File linkFile = resolveStagingChild(stagingDir, relPath);
                        ensureParentDirsInStaging(stagingDir, linkFile.getParentFile(), fsOps);
                        if (linkFile.exists() || fsOps.isSymbolicLink(linkFile)) {
                            throw new IOException("Symlink path already exists: " + relPath);
                        }
                        fsOps.symlink(target, linkFile);
                    } else {
                        throw new IOException(
                                String.format(
                                        Locale.US,
                                        "Unsupported or forbidden archive entry tag: 0x%02x",
                                        tag));
                    }

                    if (progress != null
                            && (entryCount - lastProgressEntries >= 500
                                    || totalFileBytes - lastProgressBytes >= 8L * 1024L * 1024L)) {
                        lastProgressEntries = entryCount;
                        lastProgressBytes = totalFileBytes;
                        long mb = totalFileBytes / (1024L * 1024L);
                        report(
                                progress,
                                "Extracting Linux rootfs ("
                                        + entryCount
                                        + " entries, "
                                        + mb
                                        + " MiB)...");
                    }
                }

                if (!sawEnd) {
                    throw new IOException("Archive ended without TYPE_END marker");
                }
            }

            // Reject any unconsumed trailing bytes after the GZIP member.
            if (compressedStream.read() != -1) {
                throw new IOException("Trailing bytes after GZIP stream in " + APK_ROOTFS_ENTRY);
            }
            if (declaredCompressedSize >= 0L
                    && compressedStream.getBytesRead() != declaredCompressedSize) {
                throw new IOException(
                        "Compressed size mismatch: read="
                                + compressedStream.getBytesRead()
                                + " expected="
                                + declaredCompressedSize);
            }
            String actualCompressedSha256 = toHexLower(compressedStream.finishDigest());
            if (!expectedCompressedSha256.equals(actualCompressedSha256)) {
                throw new IOException(
                        "Rootfs archive SHA-256 mismatch: expected="
                                + expectedCompressedSha256
                                + " actual="
                                + actualCompressedSha256);
            }
        }

        return new ExtractResult(entryCount, totalFileBytes, deferredDirModes);
    }

    private static void ensureWorkspaceMountpoint(File rootfsDir, FsOps fsOps) throws IOException {
        File mountpoint = new File(rootfsDir, WORKSPACE_DIR_NAME);
        if (fsOps.isSymbolicLink(mountpoint)) {
            throw new IOException("Rootfs /workspace mountpoint must not be a symlink");
        }
        if (mountpoint.exists()) {
            if (!mountpoint.isDirectory()) {
                throw new IOException("Rootfs /workspace mountpoint is not a directory");
            }
            return;
        }
        if (!mountpoint.mkdir()) {
            throw new IOException("Failed to create rootfs /workspace mountpoint: " + mountpoint);
        }
        fsOps.chmod(mountpoint, 0755);
    }

    private static void writeRootfsMarker(File stagingDir, String sha256, FsOps fsOps)
            throws IOException {
        File marker = new File(stagingDir, ROOTFS_MARKER_NAME);
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            fos.write((sha256 + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        fsOps.chmod(marker, 0644);
    }

    private static void applyDeferredDirModes(List<DeferredMode> deferred, FsOps fsOps)
            throws IOException {
        if (deferred.isEmpty()) {
            return;
        }
        Collections.sort(
                deferred,
                new Comparator<DeferredMode>() {
                    @Override
                    public int compare(DeferredMode a, DeferredMode b) {
                        int depthDiff =
                                Integer.compare(countSlashes(b.relPath), countSlashes(a.relPath));
                        if (depthDiff != 0) {
                            return depthDiff;
                        }
                        return b.relPath.compareTo(a.relPath);
                    }
                });
        for (DeferredMode item : deferred) {
            fsOps.chmod(item.file, item.mode);
        }
    }

    private static int countSlashes(String s) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '/') {
                count++;
            }
        }
        return count;
    }

    private static void commitAtomically(
            File linuxDir,
            File stagingDir,
            File rootfsDir,
            File stateFile,
            String sha256,
            int entryCount,
            String nonce,
            FsOps fsOps)
            throws IOException {
        if (stateFile.exists() && !stateFile.delete()) {
            throw new IOException("Failed to clear previous rootfs state file: " + stateFile);
        }

        File backupDir = null;
        if (rootfsDir.exists() || fsOps.isSymbolicLink(rootfsDir)) {
            backupDir = new File(linuxDir, BACKUP_PREFIX + nonce);
            if (!rootfsDir.renameTo(backupDir)) {
                throw new IOException(
                        "Failed to move previous rootfs aside for atomic swap: " + rootfsDir);
            }
        }

        if (!stagingDir.renameTo(rootfsDir)) {
            if (backupDir != null && backupDir.exists()) {
                // Best-effort restore of previous installation.
                backupDir.renameTo(rootfsDir);
            }
            throw new IOException(
                    "Failed to atomically rename staging directory into place: " + rootfsDir);
        }

        File tmpState = new File(linuxDir, STATE_FILE_NAME + ".tmp-" + nonce);
        try {
            String content =
                    "format=MIUINRF1\n"
                            + "sha256="
                            + sha256
                            + "\n"
                            + "entries="
                            + entryCount
                            + "\n";
            try (FileOutputStream fos = new FileOutputStream(tmpState)) {
                fos.write(content.getBytes(StandardCharsets.US_ASCII));
                fos.getFD().sync();
            }
            fsOps.chmod(tmpState, 0644);
            Files.move(
                    tmpState.toPath(),
                    stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            tmpState.delete();
            throw e;
        }

        if (backupDir != null) {
            deleteRecursivelyQuietly(backupDir, fsOps);
        }
    }

    private static void ensureDirectory(File dir, int mode, FsOps fsOps) throws IOException {
        if (fsOps.isSymbolicLink(dir)) {
            throw new IOException("Expected directory but found symlink: " + dir);
        }
        if (dir.exists()) {
            if (!dir.isDirectory()) {
                throw new IOException("Expected directory but found file: " + dir);
            }
            return;
        }
        if (!dir.mkdirs()) {
            if (!dir.isDirectory()) {
                throw new IOException("Failed to create directory: " + dir);
            }
        }
        fsOps.chmod(dir, mode);
    }

    private static void ensureParentDirsInStaging(File stagingRoot, File parentDir, FsOps fsOps)
            throws IOException {
        if (parentDir == null || parentDir.equals(stagingRoot)) {
            return;
        }
        List<File> chain = new ArrayList<File>();
        File cursor = parentDir;
        while (cursor != null && !cursor.equals(stagingRoot)) {
            chain.add(cursor);
            cursor = cursor.getParentFile();
        }
        if (cursor == null) {
            throw new IOException("Parent directory escaped staging root: " + parentDir);
        }
        for (int i = chain.size() - 1; i >= 0; i--) {
            File dir = chain.get(i);
            if (fsOps.isSymbolicLink(dir)) {
                throw new IOException("Refusing to traverse symlink inside staging: " + dir);
            }
            if (dir.exists()) {
                if (!dir.isDirectory()) {
                    throw new IOException("Parent path is not a directory: " + dir);
                }
            } else {
                if (!dir.mkdir()) {
                    throw new IOException("Failed to create parent directory: " + dir);
                }
                fsOps.chmod(dir, 0755);
            }
        }
    }

    private static File resolveStagingChild(File stagingRoot, String relPath) throws IOException {
        File cur = stagingRoot;
        int start = 0;
        int len = relPath.length();
        while (start <= len) {
            int slash = relPath.indexOf('/', start);
            int end = (slash < 0) ? len : slash;
            String seg = relPath.substring(start, end);
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IOException("Invalid path segment in: " + relPath);
            }
            cur = new File(cur, seg);
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        String rootAbs = stagingRoot.getAbsolutePath();
        String candAbs = cur.getAbsolutePath();
        String prefix = rootAbs.endsWith(File.separator) ? rootAbs : rootAbs + File.separator;
        if (!candAbs.startsWith(prefix)) {
            throw new IOException("Path escapes staging root: " + relPath);
        }
        return cur;
    }

    private static int validateMode(int mode) throws IOException {
        if ((mode & ~MODE_MASK) != 0) {
            throw new IOException(
                    "Disallowed permission bits (setuid/setgid/sticky forbidden): 0"
                            + Integer.toOctalString(mode));
        }
        return mode;
    }

    private static String readValidatedPath(
            InputStream in, int pathLen, int maxPathBytes, int maxDepth) throws IOException {
        if (pathLen <= 0 || pathLen > maxPathBytes) {
            throw new IOException("Path length out of bounds: " + pathLen);
        }
        byte[] bytes = new byte[pathLen];
        readFully(in, bytes, 0, pathLen);
        String path = decodeStrictUtf8(bytes);
        validateRelPath(path, maxDepth);
        if (ROOTFS_MARKER_NAME.equals(path)) {
            throw new IOException("Reserved marker path forbidden in archive: " + path);
        }
        return path;
    }

    private static String readValidatedSymlinkTarget(InputStream in, int targetLen, int maxBytes)
            throws IOException {
        if (targetLen <= 0 || targetLen > maxBytes) {
            throw new IOException("Symlink target length out of bounds: " + targetLen);
        }
        byte[] bytes = new byte[targetLen];
        readFully(in, bytes, 0, targetLen);
        String target = decodeStrictUtf8(bytes);
        if (target.isEmpty() || target.indexOf('\0') >= 0) {
            throw new IOException("Invalid symlink target");
        }
        return target;
    }

    private static void validateRelPath(String path, int maxDepth) throws IOException {
        if (path.isEmpty()) {
            throw new IOException("Empty relative path");
        }
        if (path.charAt(0) == '/' || path.charAt(path.length() - 1) == '/') {
            throw new IOException("Path must be relative without leading/trailing '/': " + path);
        }
        if (path.indexOf('\0') >= 0 || path.indexOf('\\') >= 0) {
            throw new IOException("Illegal character in path: " + path);
        }
        int depth = 0;
        int start = 0;
        int len = path.length();
        while (start <= len) {
            int slash = path.indexOf('/', start);
            int end = (slash < 0) ? len : slash;
            int segLen = end - start;
            if (segLen == 0) {
                throw new IOException("Empty path segment in: " + path);
            }
            if (segLen == 1 && path.charAt(start) == '.') {
                throw new IOException("Dot segment not allowed in: " + path);
            }
            if (segLen == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.') {
                throw new IOException("Parent traversal segment not allowed in: " + path);
            }
            depth++;
            if (depth > maxDepth) {
                throw new IOException("Path depth exceeds limit (" + maxDepth + "): " + path);
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
    }

    private static String decodeStrictUtf8(byte[] bytes) throws IOException {
        CharsetDecoder decoder =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Invalid UTF-8 in archive string", e);
        }
    }

    private static void cleanupLeftoverDirs(File linuxDir, FsOps fsOps) {
        File[] children = linuxDir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(STAGING_PREFIX)
                    || name.startsWith(BACKUP_PREFIX)
                    || name.startsWith(STATE_FILE_NAME + ".tmp-")) {
                deleteRecursivelyQuietly(child, fsOps);
            }
        }
    }

    private static void deleteRecursivelyQuietly(File target, FsOps fsOps) {
        try {
            deleteRecursively(target, fsOps);
        } catch (IOException ignored) {
            // Best-effort cleanup of staging/old artifacts.
        }
    }

    static void deleteRecursively(File target, FsOps fsOps) throws IOException {
        if (target == null) {
            return;
        }
        boolean isSymlink = fsOps.isSymbolicLink(target);
        if (!isSymlink && !target.exists()) {
            return;
        }
        if (!isSymlink && target.isDirectory()) {
            try {
                fsOps.chmod(target, 0700);
            } catch (IOException ignored) {
                // Best effort before listing children.
            }
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child, fsOps);
                }
            }
        }
        if (!target.delete()) {
            // On some filesystems, read-only files/dirs need owner write before unlink.
            if (!isSymlink) {
                try {
                    fsOps.chmod(target, target.isDirectory() ? 0700 : 0600);
                } catch (IOException ignored) {
                    // Ignore and retry delete.
                }
                if (target.delete()) {
                    return;
                }
            }
            if (target.exists() || fsOps.isSymbolicLink(target)) {
                throw new IOException("Failed to delete path: " + target);
            }
        }
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int remaining = len;
        int pos = off;
        while (remaining > 0) {
            int n = in.read(buf, pos, remaining);
            if (n == -1) {
                throw new EOFException("Unexpected end of stream (needed " + remaining + " bytes)");
            }
            pos += n;
            remaining -= n;
        }
    }

    private static int readU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long readU32BE(byte[] b, int off) {
        return (((long) (b[off] & 0xFF)) << 24)
                | (((long) (b[off + 1] & 0xFF)) << 16)
                | (((long) (b[off + 2] & 0xFF)) << 8)
                | ((long) (b[off + 3] & 0xFF));
    }

    private static long readI64BE(byte[] b, int off) {
        return (((long) (b[off] & 0xFF)) << 56)
                | (((long) (b[off + 1] & 0xFF)) << 48)
                | (((long) (b[off + 2] & 0xFF)) << 40)
                | (((long) (b[off + 3] & 0xFF)) << 32)
                | (((long) (b[off + 4] & 0xFF)) << 24)
                | (((long) (b[off + 5] & 0xFF)) << 16)
                | (((long) (b[off + 6] & 0xFF)) << 8)
                | ((long) (b[off + 7] & 0xFF));
    }

    private static String toHexLower(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private static void report(Consumer<String> progress, String message) {
        if (progress != null) {
            progress.accept(message);
        }
    }

    private static final class DeferredMode {
        final String relPath;
        final File file;
        final int mode;

        DeferredMode(String relPath, File file, int mode) {
            this.relPath = relPath;
            this.file = file;
            this.mode = mode;
        }
    }

    private static final class ExtractResult {
        final int entryCount;
        final long totalFileBytes;
        final List<DeferredMode> deferredDirModes;

        ExtractResult(int entryCount, long totalFileBytes, List<DeferredMode> deferredDirModes) {
            this.entryCount = entryCount;
            this.totalFileBytes = totalFileBytes;
            this.deferredDirModes = deferredDirModes;
        }
    }

    static final class Bounds {
        static final Bounds DEFAULT =
                new Bounds(
                        DEFAULT_MAX_COMPRESSED_BYTES,
                        DEFAULT_MAX_UNCOMPRESSED_BYTES,
                        DEFAULT_MAX_SINGLE_FILE_BYTES,
                        DEFAULT_MAX_ENTRIES,
                        DEFAULT_MAX_PATH_BYTES,
                        DEFAULT_MAX_LINK_TARGET_BYTES,
                        DEFAULT_MAX_PATH_DEPTH);

        final long maxCompressedBytes;
        final long maxUncompressedBytes;
        final long maxSingleFileBytes;
        final int maxEntries;
        final int maxPathBytes;
        final int maxLinkTargetBytes;
        final int maxDepth;

        Bounds(
                long maxCompressedBytes,
                long maxUncompressedBytes,
                long maxSingleFileBytes,
                int maxEntries,
                int maxPathBytes,
                int maxLinkTargetBytes,
                int maxDepth) {
            this.maxCompressedBytes = maxCompressedBytes;
            this.maxUncompressedBytes = maxUncompressedBytes;
            this.maxSingleFileBytes = maxSingleFileBytes;
            this.maxEntries = maxEntries;
            this.maxPathBytes = maxPathBytes;
            this.maxLinkTargetBytes = maxLinkTargetBytes;
            this.maxDepth = maxDepth;
        }
    }

    private static final class NonClosingInputStream extends FilterInputStream {
        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
            // Intentionally keep wrapped stream open so caller can verify EOF & digest.
        }
    }

    private static final class BoundedDigestInputStream extends FilterInputStream {
        private final long limit;
        private final String limitMessage;
        private final MessageDigest digest;
        private long bytesRead;
        private boolean hashing = true;

        BoundedDigestInputStream(InputStream in, long limit, String limitMessage) throws IOException {
            super(in);
            this.limit = limit;
            this.limitMessage = limitMessage;
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b != -1) {
                addBytes(1L);
                if (hashing) {
                    digest.update((byte) b);
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                addBytes(n);
                if (hashing) {
                    digest.update(b, off, n);
                }
            }
            return n;
        }

        private void addBytes(long count) throws IOException {
            bytesRead += count;
            if (bytesRead > limit) {
                throw new IOException(limitMessage + " (" + bytesRead + " > " + limit + ")");
            }
        }

        long getBytesRead() {
            return bytesRead;
        }

        byte[] finishDigest() {
            hashing = false;
            return digest.digest();
        }
    }

    interface FsOps {
        OutputStream openFileForWrite(File path) throws IOException;

        void chmod(File path, int mode) throws IOException;

        void symlink(String target, File linkPath) throws IOException;

        void hardlink(File existingTarget, File linkPath) throws IOException;

        boolean isSymbolicLink(File path);
    }

    private static final class AndroidFsOps implements FsOps {
        static final AndroidFsOps INSTANCE = new AndroidFsOps();

        @Override
        public OutputStream openFileForWrite(File path) throws IOException {
            return new FileOutputStream(path);
        }

        @Override
        public void chmod(File path, int mode) throws IOException {
            try {
                Os.chmod(path.getPath(), mode);
            } catch (ErrnoException e) {
                throw new IOException(
                        "chmod 0" + Integer.toOctalString(mode) + " failed for " + path, e);
            }
        }

        @Override
        public void symlink(String target, File linkPath) throws IOException {
            try {
                Os.symlink(target, linkPath.getPath());
            } catch (ErrnoException e) {
                throw new IOException(
                        "symlink failed for " + linkPath + " -> " + target, e);
            }
        }

        @Override
        public void hardlink(File existingTarget, File linkPath) throws IOException {
            try {
                Os.link(existingTarget.getPath(), linkPath.getPath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EPERM && e.errno != OsConstants.EACCES
                        && e.errno != OsConstants.EOPNOTSUPP) {
                    throw new IOException("Hardlink failed: " + e.getMessage(), e);
                }
                try {
                    StructStat st = Os.lstat(existingTarget.getPath());
                    if (!OsConstants.S_ISREG(st.st_mode)) throw new IOException("Expected regular file");
                    Files.copy(existingTarget.toPath(), linkPath.toPath());
                    chmod(linkPath, st.st_mode & 0777);
                } catch (ErrnoException statError) {
                    throw new IOException("Cannot verify hardlink source", statError);
                }
            }
        }

        @Override
        public boolean isSymbolicLink(File path) {
            try {
                StructStat st = Os.lstat(path.getPath());
                return OsConstants.S_ISLNK(st.st_mode);
            } catch (ErrnoException e) {
                return false;
            }
        }
    }
}
