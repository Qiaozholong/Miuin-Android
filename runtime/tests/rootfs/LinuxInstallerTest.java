package dev.miuin.runtime;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-JVM independent verification suite for {@link LinuxInstaller}.
 *
 * <p>Tests synthetic archives on real disk (modes, links-last, atomic staging, rollback,
 * idempotency, upgrade, workspace preservation, integrity, path validation, bounds, and
 * forbidden entry types) as well as end-to-end streaming extraction of the built
 * {@code libs/rootfs.gz} inside a simulated APK ({@code ZIP_STORED}).
 */
public final class LinuxInstallerTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        File realRootfsGz = (args.length > 0 && !args[0].isEmpty()) ? new File(args[0]) : null;

        testFreshInstallIdempotentAndUpgrade();
        testCrashRecoveryAndCorruptedState();
        testIntegrityAndFormatRejections();
        testPathAndModeAndLinksLastRejections();
        testBoundsEnforcement();
        testWorkspaceMountpointCollisionRejected();

        if (realRootfsGz != null) {
            testRealRootfsStreamingFromApk(realRootfsGz);
        }

        System.out.println("[ALL PASS] LinuxInstallerTest: " + passed + " test groups passed.");
    }

    // --- Test 1: Fresh install, idempotency, upgrade, and workspace preservation ---

    private static void testFreshInstallIdempotentAndUpgrade() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t1-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            File workspaceDir = new File(linuxDir, "workspace");
            assertTrue(workspaceDir.mkdirs(), "create pre-existing workspace");
            File userFile = new File(workspaceDir, "keep.csv");
            writeAscii(userFile, "k,v\na,1\n");

            byte[] archiveV1 =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.dir("etc", 0755),
                                EntrySpec.dir("ro", 0555),
                                EntrySpec.dir("usr", 0755),
                                EntrySpec.dir("usr/bin", 0755),
                                EntrySpec.dir("workspace", 0755),
                                EntrySpec.file("etc/os-release", 0644, "Ubuntu 24.04.3\n"),
                                EntrySpec.file("ro/secret.txt", 0444, "immutable\n"),
                                EntrySpec.file("usr/bin/python3.12", 0755, "ELF-PY-V1"),
                                EntrySpec.hardlink("usr/bin/python3.12-hl", "usr/bin/python3.12"),
                                EntrySpec.symlink("usr/bin/python3", "python3.12"),
                                EntrySpec.symlink("bin", "usr/bin"),
                            });
            File apkV1 = new File(temp, "app-v1.apk");
            writeApk(apkV1, archiveV1, sha256Hex(archiveV1));

            RecordingDiskFsOps fs = new RecordingDiskFsOps();
            List<String> msgs = new ArrayList<String>();
            LinuxInstaller.ensureFromApk(apkV1, linuxDir, msgs::add, fs);

            File rootfs = new File(linuxDir, "rootfs");
            assertTrue(rootfs.isDirectory(), "rootfs exists");
            assertTrue(new File(rootfs, "workspace").isDirectory(), "rootfs/workspace mountpoint");
            assertEquals("Ubuntu 24.04.3\n", readAscii(new File(rootfs, "etc/os-release")));
            assertEquals("ELF-PY-V1", readAscii(new File(rootfs, "usr/bin/python3.12")));
            assertEquals("ELF-PY-V1", readAscii(new File(rootfs, "usr/bin/python3.12-hl")));
            assertEquals("immutable\n", readAscii(new File(rootfs, "ro/secret.txt")));
            assertEquals(Integer.valueOf(0755), fs.lastMode(new File(rootfs, "usr/bin/python3.12")));
            assertEquals(Integer.valueOf(0444), fs.lastMode(new File(rootfs, "ro/secret.txt")));
            assertEquals(Integer.valueOf(0555), fs.lastMode(new File(rootfs, "ro")));
            assertEquals("python3.12", fs.symlinks.get(relKey(rootfs, "usr/bin/python3")));
            assertEquals("usr/bin", fs.symlinks.get(relKey(rootfs, "bin")));
            assertEquals("k,v\na,1\n", readAscii(userFile));
            assertNoStagingOrOldDirs(linuxDir);
            assertTrue(!msgs.isEmpty(), "progress messages reported");

            // Idempotent second call (including null progress callback)
            int opensBefore = fs.fileOpens;
            LinuxInstaller.ensureFromApk(apkV1, linuxDir, null, fs);
            assertEquals(opensBefore, fs.fileOpens);
            assertEquals("k,v\na,1\n", readAscii(userFile));

            // Upgrade to v2: replaces rootfs atomically and NEVER wipes workspace
            byte[] archiveV2 =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.dir("usr", 0755),
                                EntrySpec.dir("usr/bin", 0755),
                                EntrySpec.file("usr/bin/python3.12", 0755, "ELF-PY-V2"),
                            });
            File apkV2 = new File(temp, "app-v2.apk");
            writeApk(apkV2, archiveV2, sha256Hex(archiveV2));
            LinuxInstaller.ensureFromApk(apkV2, linuxDir, msgs::add, fs);

            assertEquals("ELF-PY-V2", readAscii(new File(rootfs, "usr/bin/python3.12")));
            assertTrue(!new File(rootfs, "etc/os-release").exists(), "v1 file removed on upgrade");
            assertTrue(new File(rootfs, "workspace").isDirectory(), "mountpoint ensured even if omitted");
            assertEquals("k,v\na,1\n", readAscii(userFile));
            assertNoStagingOrOldDirs(linuxDir);

            pass("testFreshInstallIdempotentAndUpgrade");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 2: Crash recovery, stale staging cleanup, corrupted state reinstall ---

    private static void testCrashRecoveryAndCorruptedState() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t2-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            File workspaceDir = new File(linuxDir, "workspace");
            assertTrue(workspaceDir.mkdirs(), "mkdir workspace");
            File userFile = new File(workspaceDir, "notes.txt");
            writeAscii(userFile, "do-not-delete");

            // Create leftover staging and old dirs from a simulated crash
            File staleStaging = new File(linuxDir, "rootfs.staging-deadbeef");
            File staleOld = new File(linuxDir, "rootfs.old-cafebabe");
            assertTrue(staleStaging.mkdirs() && staleOld.mkdirs(), "create stale dirs");
            writeAscii(new File(staleStaging, "partial.bin"), "partial");
            writeAscii(new File(staleOld, "old.bin"), "old");

            // Create stale state file pointing to wrong hash
            writeAscii(new File(linuxDir, LinuxInstaller.STATE_FILE_NAME), "format=MIUINRF1\nsha256=0000\n");

            byte[] archive =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.dir("etc", 0755),
                                EntrySpec.file("etc/ok", 0644, "recovered"),
                            });
            File apk = new File(temp, "app.apk");
            writeApk(apk, archive, sha256Hex(archive));

            RecordingDiskFsOps fs = new RecordingDiskFsOps();
            LinuxInstaller.ensureFromApk(apk, linuxDir, null, fs);

            assertTrue(!staleStaging.exists(), "stale staging cleaned");
            assertTrue(!staleOld.exists(), "stale backup cleaned");
            assertEquals("recovered", readAscii(new File(linuxDir, "rootfs/etc/ok")));
            assertEquals("do-not-delete", readAscii(userFile));

            // Now corrupt internal marker inside rootfs and ensure it repairs cleanly
            writeAscii(new File(linuxDir, "rootfs/" + LinuxInstaller.ROOTFS_MARKER_NAME), "bad");
            int opensBefore = fs.fileOpens;
            LinuxInstaller.ensureFromApk(apk, linuxDir, null, fs);
            assertTrue(fs.fileOpens > opensBefore, "corrupted marker triggered reinstall");
            assertEquals("recovered", readAscii(new File(linuxDir, "rootfs/etc/ok")));
            assertEquals("do-not-delete", readAscii(userFile));

            pass("testCrashRecoveryAndCorruptedState");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 3: Integrity and framing rejections ---

    private static void testIntegrityAndFormatRejections() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t3-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            // Install a known-good v1 first to prove failures never corrupt existing rootfs or workspace
            File workspaceFile = new File(linuxDir, "workspace/persist.txt");
            assertTrue(workspaceFile.getParentFile().mkdirs(), "mkdir workspace");
            writeAscii(workspaceFile, "precious");

            byte[] good =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.file("hello.txt", 0644, "good-v1"),
                            });
            File goodApk = new File(temp, "good.apk");
            writeApk(goodApk, good, sha256Hex(good));
            RecordingDiskFsOps fs = new RecordingDiskFsOps();
            LinuxInstaller.ensureFromApk(goodApk, linuxDir, null, fs);

            // 3a. Missing sha256 entry
            File noShaApk = new File(temp, "nosha.apk");
            writeRawApk(noShaApk, Collections.singletonMap(LinuxInstaller.APK_ROOTFS_ENTRY, good));
            expectReject(noShaApk, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, "missing sha256");

            // 3b. Missing rootfs.gz entry
            File noGzApk = new File(temp, "nogz.apk");
            writeRawApk(
                    noGzApk,
                    Collections.singletonMap(
                            LinuxInstaller.APK_SHA256_ENTRY,
                            sha256Hex(good).getBytes(StandardCharsets.US_ASCII)));
            expectReject(noGzApk, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, "missing rootfs.gz");

            // 3c. Uppercase / invalid sha256
            File badHexApk = new File(temp, "badhex.apk");
            writeApk(badHexApk, good, sha256Hex(good).toUpperCase());
            expectReject(badHexApk, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, "uppercase hex");

            // 3d. Outer SHA-256 mismatch (valid archive bytes, wrong miuin/rootfs.sha256)
            String wrongOuterSha =
                    "0000000000000000000000000000000000000000000000000000000000000000";
            File outerMismatch = new File(temp, "outer-mismatch.apk");
            writeApk(outerMismatch, good, wrongOuterSha);
            expectReject(outerMismatch, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, "outer sha mismatch");

            // 3d2. Corrupted GZIP byte (with matching wrong outer SHA so fast-path isn't hit)
            byte[] flipped = good.clone();
            flipped[flipped.length - 1] ^= 0x01;
            File corruptGzip = new File(temp, "corrupt-gzip.apk");
            writeApk(corruptGzip, flipped, sha256Hex(flipped));
            expectReject(corruptGzip, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, "corrupted gzip byte");

            // 3e. Bad magic
            byte[] badMagic = gzip(rawPayload("BADMAGIC", 1, 0, 0, new byte[0], 0, 0, null));
            expectRejectArchive(temp, "badmagic", badMagic, linuxDir, fs);

            // 3f. Unsupported version
            byte[] badVer = gzip(rawPayload("MIUINRF1", 2, 0, 0, new byte[0], 0, 0, null));
            expectRejectArchive(temp, "badver", badVer, linuxDir, fs);

            // 3g. Non-zero flags
            byte[] badFlags = gzip(rawPayload("MIUINRF1", 1, 1, 0, new byte[0], 0, 0, null));
            expectRejectArchive(temp, "badflags", badFlags, linuxDir, fs);

            // 3h. Inner content SHA-256 mismatch
            byte[] wrongDigest = new byte[32];
            wrongDigest[0] = 0x55;
            byte[] badInner = gzip(rawPayload("MIUINRF1", 1, 0, 0, new byte[0], 0, 0, wrongDigest));
            expectRejectArchive(temp, "badinner", badInner, linuxDir, fs);

            // 3i. Footer entry count mismatch
            byte[] badCount = gzip(rawPayload("MIUINRF1", 1, 0, 0, new byte[0], 99, 0, null));
            expectRejectArchive(temp, "badcount", badCount, linuxDir, fs);

            // 3j. Footer total bytes mismatch
            byte[] badBytes = gzip(rawPayload("MIUINRF1", 1, 0, 0, new byte[0], 0, 123, null));
            expectRejectArchive(temp, "badbytes", badBytes, linuxDir, fs);

            // 3k. Trailing uncompressed bytes after TYPE_END
            byte[] validUncomp = rawPayload("MIUINRF1", 1, 0, 0, new byte[0], 0, 0, null);
            ByteArrayOutputStream withTrail = new ByteArrayOutputStream();
            withTrail.write(validUncomp);
            withTrail.write(0x42);
            expectRejectArchive(temp, "uncomp-trail", gzip(withTrail.toByteArray()), linuxDir, fs);

            // 3l. Truncated stream (missing TYPE_END)
            ByteArrayOutputStream trunc = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(trunc);
            dos.write("MIUINRF1".getBytes(StandardCharsets.US_ASCII));
            dos.writeShort(1);
            dos.writeShort(0);
            dos.writeInt(0);
            expectRejectArchive(temp, "truncated", gzip(trunc.toByteArray()), linuxDir, fs);

            // Confirm existing rootfs and workspace are completely unscathed!
            assertEquals("good-v1", readAscii(new File(linuxDir, "rootfs/hello.txt")));
            assertEquals("precious", readAscii(workspaceFile));
            assertNoStagingOrOldDirs(linuxDir);

            pass("testIntegrityAndFormatRejections");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 4: Path validation, mode sanitization, special devices, links-last ---

    private static void testPathAndModeAndLinksLastRejections() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t4-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            RecordingDiskFsOps fs = new RecordingDiskFsOps();

            // 4a. Bad relative paths
            String[] badPaths = {
                "/etc/passwd",
                "../escape",
                "a/../b",
                "a/./b",
                "a//b",
                "a\\b",
                "dir/",
                "bad\0name",
                LinuxInstaller.ROOTFS_MARKER_NAME,
            };
            for (int i = 0; i < badPaths.length; i++) {
                byte[] rec = encodeRawFile(0644, badPaths[i].getBytes(StandardCharsets.UTF_8), "x");
                byte[] gz = gzip(rawPayload("MIUINRF1", 1, 0, 0, rec, 1, 1, null));
                expectRejectArchive(temp, "badpath-" + i, gz, linuxDir, fs);
            }

            // 4b. Invalid UTF-8 in path
            byte[] badUtf8 = new byte[] {'a', (byte) 0xFF, (byte) 0xFE};
            byte[] recUtf8 = encodeRawFile(0644, badUtf8, "x");
            expectRejectArchive(
                    temp,
                    "badutf8",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, recUtf8, 1, 1, null)),
                    linuxDir,
                    fs);

            // 4c. Duplicate path
            ByteArrayOutputStream dup = new ByteArrayOutputStream();
            dup.write(encodeRawFile(0644, "same.txt".getBytes(StandardCharsets.UTF_8), "1"));
            dup.write(encodeRawFile(0644, "same.txt".getBytes(StandardCharsets.UTF_8), "2"));
            expectRejectArchive(
                    temp,
                    "dup",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, dup.toByteArray(), 2, 2, null)),
                    linuxDir,
                    fs);

            // 4d. Privileged mode bits (setuid, setgid, sticky)
            int[] badModes = {04755, 02755, 01777, 0100755};
            for (int m : badModes) {
                byte[] rec = encodeRawFile(m, "priv".getBytes(StandardCharsets.UTF_8), "x");
                expectRejectArchive(
                        temp,
                        "priv-" + Integer.toOctalString(m),
                        gzip(rawPayload("MIUINRF1", 1, 0, 0, rec, 1, 1, null)),
                        linuxDir,
                        fs);
            }

            // 4e. Forbidden / special device entry type tags
            int[] badTags = {0x00, 0x05, 0x06, 0xFE};
            for (int tag : badTags) {
                byte[] rec = new byte[] {(byte) tag};
                expectRejectArchive(
                        temp,
                        "tag-" + tag,
                        gzip(rawPayload("MIUINRF1", 1, 0, 0, rec, 1, 0, null)),
                        linuxDir,
                        fs);
            }

            // 4f. Links-last violation: FILE after SYMLINK
            ByteArrayOutputStream linkOrder1 = new ByteArrayOutputStream();
            linkOrder1.write(encodeRawSymlink("lnk", "/usr/bin"));
            linkOrder1.write(encodeRawFile(0644, "after.txt".getBytes(StandardCharsets.UTF_8), "x"));
            expectRejectArchive(
                    temp,
                    "file-after-sym",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, linkOrder1.toByteArray(), 2, 1, null)),
                    linuxDir,
                    fs);

            // 4g. Links-last violation: DIR after HARDLINK
            ByteArrayOutputStream linkOrder2 = new ByteArrayOutputStream();
            linkOrder2.write(encodeRawFile(0644, "base.txt".getBytes(StandardCharsets.UTF_8), "x"));
            linkOrder2.write(encodeRawHardlink("hl.txt", "base.txt"));
            linkOrder2.write(encodeRawDir(0755, "late_dir"));
            expectRejectArchive(
                    temp,
                    "dir-after-hl",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, linkOrder2.toByteArray(), 3, 1, null)),
                    linuxDir,
                    fs);

            // 4h. Hardlink to missing target / directory / traversal
            byte[] hlMiss = encodeRawHardlink("hl", "missing.txt");
            expectRejectArchive(
                    temp,
                    "hl-miss",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, hlMiss, 1, 0, null)),
                    linuxDir,
                    fs);

            ByteArrayOutputStream hlDir = new ByteArrayOutputStream();
            hlDir.write(encodeRawDir(0755, "adir"));
            hlDir.write(encodeRawHardlink("hl", "adir"));
            expectRejectArchive(
                    temp,
                    "hl-dir",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, hlDir.toByteArray(), 2, 0, null)),
                    linuxDir,
                    fs);

            byte[] hlEsc = encodeRawHardlink("hl", "../outside");
            expectRejectArchive(
                    temp,
                    "hl-esc",
                    gzip(rawPayload("MIUINRF1", 1, 0, 0, hlEsc, 1, 0, null)),
                    linuxDir,
                    fs);

            assertNoStagingOrOldDirs(linuxDir);
            pass("testPathAndModeAndLinksLastRejections");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 5: Bounds enforcement (gzip bomb, entry limit, single file, path depth) ---

    private static void testBoundsEnforcement() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t5-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            RecordingDiskFsOps fs = new RecordingDiskFsOps();

            // 5a. Max entries exceeded
            byte[] threeFiles =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.file("f1", 0644, "a"),
                                EntrySpec.file("f2", 0644, "b"),
                                EntrySpec.file("f3", 0644, "c"),
                            });
            File apkEntries = new File(temp, "entries.apk");
            writeApk(apkEntries, threeFiles, sha256Hex(threeFiles));
            LinuxInstaller.Bounds max2Entries =
                    new LinuxInstaller.Bounds(1024 * 1024, 1024 * 1024, 1024 * 1024, 2, 1024, 1024, 64);
            expectReject(apkEntries, linuxDir, fs, max2Entries, "max entries");

            // 5b. Max single file bytes exceeded
            byte[] bigFile =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.file("big.bin", 0644, new String(new char[2048])),
                            });
            File apkSingle = new File(temp, "single.apk");
            writeApk(apkSingle, bigFile, sha256Hex(bigFile));
            LinuxInstaller.Bounds max1kFile =
                    new LinuxInstaller.Bounds(1024 * 1024, 1024 * 1024, 1024, 100, 1024, 1024, 64);
            expectReject(apkSingle, linuxDir, fs, max1kFile, "max single file");

            // 5c. Gzip bomb / max uncompressed bytes exceeded
            byte[] zeros = new byte[64 * 1024];
            byte[] bombArchive =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.fileBytes("zeros.bin", 0644, zeros),
                            });
            File apkBomb = new File(temp, "bomb.apk");
            writeApk(apkBomb, bombArchive, sha256Hex(bombArchive));
            LinuxInstaller.Bounds max16kUncomp =
                    new LinuxInstaller.Bounds(1024 * 1024, 16 * 1024, 1024 * 1024, 100, 1024, 1024, 64);
            expectReject(apkBomb, linuxDir, fs, max16kUncomp, "gzip bomb uncompressed limit");

            // 5d. Max path depth exceeded
            byte[] deepArchive =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.file("a/b/c/d/e/f.txt", 0644, "deep"),
                            });
            File apkDeep = new File(temp, "deep.apk");
            writeApk(apkDeep, deepArchive, sha256Hex(deepArchive));
            LinuxInstaller.Bounds maxDepth3 =
                    new LinuxInstaller.Bounds(1024 * 1024, 1024 * 1024, 1024 * 1024, 100, 1024, 1024, 3);
            expectReject(apkDeep, linuxDir, fs, maxDepth3, "max path depth");

            assertNoStagingOrOldDirs(linuxDir);
            pass("testBoundsEnforcement");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 6: Workspace mountpoint collision ---

    private static void testWorkspaceMountpointCollisionRejected() throws Exception {
        File temp = Files.createTempDirectory("miuin-inst-t6-").toFile();
        try {
            File linuxDir = new File(temp, "linux");
            RecordingDiskFsOps fs = new RecordingDiskFsOps();

            byte[] badWsFile =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.file("workspace", 0644, "not-a-dir"),
                            });
            expectRejectArchive(temp, "ws-file", badWsFile, linuxDir, fs);

            byte[] badWsSym =
                    buildValidArchive(
                            new EntrySpec[] {
                                EntrySpec.symlink("workspace", "/tmp"),
                            });
            expectRejectArchive(temp, "ws-sym", badWsSym, linuxDir, fs);

            assertNoStagingOrOldDirs(linuxDir);
            pass("testWorkspaceMountpointCollisionRejected");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Test 7: Real 36.7 MiB libs/rootfs.gz streamed from simulated APK ---

    private static void testRealRootfsStreamingFromApk(File rootfsGz) throws Exception {
        assertTrue(rootfsGz.isFile(), "Real libs/rootfs.gz must exist: " + rootfsGz);
        File temp = Files.createTempDirectory("miuin-inst-real-").toFile();
        try {
            File apk = new File(temp, "simulated-miuin.apk");
            String expectedSha = sha256File(rootfsGz);
            writeApkFromFile(apk, rootfsGz, expectedSha);

            File linuxDir = new File(temp, "linux");
            File workspaceKeep = new File(linuxDir, "workspace/existing.json");
            assertTrue(workspaceKeep.getParentFile().mkdirs(), "mkdir workspace");
            writeAscii(workspaceKeep, "{\"ok\":true}\n");

            StreamingAuditFsOps fs = new StreamingAuditFsOps();
            List<String> progressMsgs = new ArrayList<String>();
            LinuxInstaller.ensureFromApk(apk, linuxDir, progressMsgs::add, fs);

            assertTrue(fs.filesWritten > 3500, "Expected >3500 files, got " + fs.filesWritten);
            assertTrue(fs.symlinks.size() > 200, "Expected >200 symlinks, got " + fs.symlinks.size());
            assertTrue(fs.hardlinks.size() >= 2, "Expected >=2 hardlinks, got " + fs.hardlinks.size());
            assertTrue(fs.totalFileBytes > 120L * 1024L * 1024L, "Expected >120 MiB payload");
            assertEquals(0, fs.privilegedModeCount);
            assertTrue(fs.seenRelPaths.contains("usr/bin/python3.12"), "python3.12 extracted");
            assertTrue(fs.seenRelPaths.contains("usr/lib/python3.12/json/__init__.py"), "json stdlib extracted");
            assertTrue(fs.seenRelPaths.contains("usr/lib/python3.12/csv.py"), "csv stdlib extracted");
            assertEquals(Integer.valueOf(0755), fs.modesByRel.get("usr/bin/python3.12"));
            assertEquals("python3.12", fs.symlinks.get("usr/bin/python3"));
            assertEquals("usr/bin", fs.symlinks.get("bin"));
            assertTrue(new File(linuxDir, "rootfs/workspace").isDirectory(), "mountpoint exists");
            assertEquals("{\"ok\":true}\n", readAscii(workspaceKeep));
            assertTrue(progressMsgs.size() >= 3, "expected streaming progress updates");
            assertNoStagingOrOldDirs(linuxDir);

            // Idempotent second ensure() skips re-extraction
            int before = fs.filesWritten;
            LinuxInstaller.ensureFromApk(apk, linuxDir, null, fs);
            assertEquals(before, fs.filesWritten);

            System.out.println(
                    "  [INFO] Real APK stream stats: files="
                            + fs.filesWritten
                            + ", symlinks="
                            + fs.symlinks.size()
                            + ", hardlinks="
                            + fs.hardlinks.size()
                            + ", bytes="
                            + fs.totalFileBytes
                            + ", progressEvents="
                            + progressMsgs.size());
            pass("testRealRootfsStreamingFromApk");
        } finally {
            deleteQuietly(temp);
        }
    }

    // --- Helpers ---

    private static void expectRejectArchive(
            File temp, String name, byte[] gzBytes, File linuxDir, LinuxInstaller.FsOps fs)
            throws Exception {
        File apk = new File(temp, name + ".apk");
        writeApk(apk, gzBytes, sha256Hex(gzBytes));
        expectReject(apk, linuxDir, fs, LinuxInstaller.Bounds.DEFAULT, name);
    }

    private static void expectReject(
            File apk,
            File linuxDir,
            LinuxInstaller.FsOps fs,
            LinuxInstaller.Bounds bounds,
            String label) {
        try {
            LinuxInstaller.ensureFromApk(apk, linuxDir, null, fs, bounds);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected IOException for case: " + label);
    }

    private static final class EntrySpec {
        final int kind;
        final String path;
        final int mode;
        final byte[] data;
        final String target;

        EntrySpec(int kind, String path, int mode, byte[] data, String target) {
            this.kind = kind;
            this.path = path;
            this.mode = mode;
            this.data = data;
            this.target = target;
        }

        static EntrySpec dir(String path, int mode) {
            return new EntrySpec(LinuxInstaller.TYPE_DIR, path, mode, null, null);
        }

        static EntrySpec file(String path, int mode, String utf8) {
            return new EntrySpec(
                    LinuxInstaller.TYPE_FILE,
                    path,
                    mode,
                    utf8.getBytes(StandardCharsets.UTF_8),
                    null);
        }

        static EntrySpec fileBytes(String path, int mode, byte[] bytes) {
            return new EntrySpec(LinuxInstaller.TYPE_FILE, path, mode, bytes, null);
        }

        static EntrySpec hardlink(String path, String target) {
            return new EntrySpec(LinuxInstaller.TYPE_HARDLINK, path, 0, null, target);
        }

        static EntrySpec symlink(String path, String target) {
            return new EntrySpec(LinuxInstaller.TYPE_SYMLINK, path, 0, null, target);
        }
    }

    private static byte[] buildValidArchive(EntrySpec[] specs) throws Exception {
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        long totalFileBytes = 0L;
        for (EntrySpec e : specs) {
            if (e.kind == LinuxInstaller.TYPE_DIR) {
                records.write(encodeRawDir(e.mode, e.path));
            } else if (e.kind == LinuxInstaller.TYPE_FILE) {
                records.write(encodeRawFileBytes(e.mode, e.path.getBytes(StandardCharsets.UTF_8), e.data));
                totalFileBytes += e.data.length;
            } else if (e.kind == LinuxInstaller.TYPE_HARDLINK) {
                records.write(encodeRawHardlink(e.path, e.target));
            } else if (e.kind == LinuxInstaller.TYPE_SYMLINK) {
                records.write(encodeRawSymlink(e.path, e.target));
            }
        }
        return gzip(
                rawPayload(
                        "MIUINRF1",
                        1,
                        0,
                        0,
                        records.toByteArray(),
                        specs.length,
                        totalFileBytes,
                        null));
    }

    private static byte[] encodeRawDir(int mode, String path) throws IOException {
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(LinuxInstaller.TYPE_DIR);
        dos.writeShort(mode);
        dos.writeShort(p.length);
        dos.write(p);
        return out.toByteArray();
    }

    private static byte[] encodeRawFile(int mode, byte[] pathBytes, String content) throws IOException {
        return encodeRawFileBytes(mode, pathBytes, content.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] encodeRawFileBytes(int mode, byte[] pathBytes, byte[] content)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(LinuxInstaller.TYPE_FILE);
        dos.writeShort(mode);
        dos.writeShort(pathBytes.length);
        dos.write(pathBytes);
        dos.writeLong(content.length);
        dos.write(content);
        return out.toByteArray();
    }

    private static byte[] encodeRawHardlink(String path, String target) throws IOException {
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        byte[] t = target.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(LinuxInstaller.TYPE_HARDLINK);
        dos.writeShort(p.length);
        dos.write(p);
        dos.writeShort(t.length);
        dos.write(t);
        return out.toByteArray();
    }

    private static byte[] encodeRawSymlink(String path, String target) throws IOException {
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        byte[] t = target.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(LinuxInstaller.TYPE_SYMLINK);
        dos.writeShort(p.length);
        dos.write(p);
        dos.writeShort(t.length);
        dos.write(t);
        return out.toByteArray();
    }

    private static byte[] rawPayload(
            String magic,
            int version,
            int flags,
            int reserved,
            byte[] records,
            int entryCount,
            long totalFileBytes,
            byte[] overrideDigest)
            throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(body);
        dos.write(magic.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(version);
        dos.writeShort(flags);
        dos.writeInt(reserved);
        dos.write(records);
        dos.writeByte(LinuxInstaller.TYPE_END);
        dos.writeInt(entryCount);
        dos.writeLong(totalFileBytes);
        dos.flush();

        byte[] prefix = body.toByteArray();
        byte[] digest =
                overrideDigest != null
                        ? overrideDigest
                        : MessageDigest.getInstance("SHA-256").digest(prefix);
        ByteArrayOutputStream full = new ByteArrayOutputStream(prefix.length + 32);
        full.write(prefix);
        full.write(digest);
        return full.toByteArray();
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private static void writeApk(File apk, byte[] rootfsGz, String sha256Hex) throws IOException {
        Map<String, byte[]> entries = new HashMap<String, byte[]>();
        entries.put(LinuxInstaller.APK_ROOTFS_ENTRY, rootfsGz);
        entries.put(
                LinuxInstaller.APK_SHA256_ENTRY,
                (sha256Hex + "\n").getBytes(StandardCharsets.US_ASCII));
        writeRawApk(apk, entries);
    }

    private static void writeRawApk(File apk, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                byte[] data = e.getValue();
                ZipEntry ze = new ZipEntry(e.getKey());
                ze.setMethod(ZipEntry.STORED);
                ze.setSize(data.length);
                ze.setCompressedSize(data.length);
                CRC32 crc = new CRC32();
                crc.update(data);
                ze.setCrc(crc.getValue());
                zos.putNextEntry(ze);
                zos.write(data);
                zos.closeEntry();
            }
        }
    }

    private static void writeApkFromFile(File apk, File rootfsGz, String sha256Hex)
            throws IOException {
        CRC32 crc = new CRC32();
        long size = 0L;
        byte[] buf = new byte[65536];
        try (FileInputStream fis = new FileInputStream(rootfsGz)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                crc.update(buf, 0, n);
                size += n;
            }
        }
        byte[] shaBytes = (sha256Hex + "\n").getBytes(StandardCharsets.US_ASCII);
        CRC32 shaCrc = new CRC32();
        shaCrc.update(shaBytes);

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
            ZipEntry gzEntry = new ZipEntry(LinuxInstaller.APK_ROOTFS_ENTRY);
            gzEntry.setMethod(ZipEntry.STORED);
            gzEntry.setSize(size);
            gzEntry.setCompressedSize(size);
            gzEntry.setCrc(crc.getValue());
            zos.putNextEntry(gzEntry);
            try (FileInputStream fis = new FileInputStream(rootfsGz)) {
                int n;
                while ((n = fis.read(buf)) != -1) {
                    zos.write(buf, 0, n);
                }
            }
            zos.closeEntry();

            ZipEntry shaEntry = new ZipEntry(LinuxInstaller.APK_SHA256_ENTRY);
            shaEntry.setMethod(ZipEntry.STORED);
            shaEntry.setSize(shaBytes.length);
            shaEntry.setCompressedSize(shaBytes.length);
            shaEntry.setCrc(shaCrc.getValue());
            zos.putNextEntry(shaEntry);
            zos.write(shaBytes);
            zos.closeEntry();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        return toHex(d);
    }

    private static String sha256File(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (FileInputStream fis = new FileInputStream(f)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    private static String toHex(byte[] d) {
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static void writeAscii(File f, String s) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readAscii(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void assertNoStagingOrOldDirs(File linuxDir) {
        File[] list = linuxDir.listFiles();
        if (list == null) {
            return;
        }
        for (File f : list) {
            String n = f.getName();
            assertTrue(
                    !n.startsWith(LinuxInstaller.STAGING_PREFIX)
                            && !n.startsWith(LinuxInstaller.BACKUP_PREFIX),
                    "Leftover temp dir found: " + n);
        }
    }

    private static String relKey(File rootfs, String rel) {
        return rel.replace('\\', '/');
    }

    private static String normalizeUnderRoot(File file) {
        String p = file.getPath().replace('\\', '/');
        int idx = p.indexOf("/rootfs.staging-");
        if (idx >= 0) {
            int slash = p.indexOf('/', idx + 1);
            if (slash >= 0) {
                return p.substring(slash + 1);
            }
            return "";
        }
        idx = p.indexOf("/rootfs/");
        if (idx >= 0) {
            return p.substring(idx + "/rootfs/".length());
        }
        return p;
    }

    private static void deleteQuietly(File root) {
        if (root == null || !root.exists()) {
            return;
        }
        if (root.isDirectory()) {
            File[] children = root.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteQuietly(c);
                }
            }
        }
        root.delete();
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void pass(String name) {
        passed++;
        System.out.println("[PASS] " + name);
    }

    /**
     * Real-disk FsOps for synthetic JVM tests (works without Windows admin symlink privilege by
     * recording symlinks as sentinel files while faithfully tracking chmod/symlink/hardlink calls).
     */
    private static final class RecordingDiskFsOps implements LinuxInstaller.FsOps {
        final Map<String, Integer> modes = new HashMap<String, Integer>();
        final Map<String, String> symlinks = new HashMap<String, String>();
        final Set<String> symlinkAbsPaths = new HashSet<String>();
        int fileOpens = 0;

        Integer lastMode(File path) {
            return modes.get(normalizeUnderRoot(path));
        }

        @Override
        public OutputStream openFileForWrite(File path) throws IOException {
            fileOpens++;
            return new FileOutputStream(path);
        }

        @Override
        public void chmod(File path, int mode) {
            modes.put(normalizeUnderRoot(path), mode);
        }

        @Override
        public void symlink(String target, File linkPath) throws IOException {
            symlinks.put(normalizeUnderRoot(linkPath), target);
            symlinkAbsPaths.add(linkPath.getAbsolutePath());
            // Write a small sentinel file so exists()/collision checks behave realistically.
            try (FileOutputStream fos = new FileOutputStream(linkPath)) {
                fos.write(("SYMLINK:" + target).getBytes(StandardCharsets.UTF_8));
            }
        }

        @Override
        public void hardlink(File existingTarget, File linkPath) throws IOException {
            Files.createLink(linkPath.toPath(), existingTarget.toPath());
        }

        @Override
        public boolean isSymbolicLink(File path) {
            return symlinkAbsPaths.contains(path.getAbsolutePath())
                    || Files.isSymbolicLink(path.toPath());
        }
    }

    /**
     * Streaming audit FsOps for testing the real 36.7 MiB Ubuntu+Python rootfs on Windows JVM
     * (handles POSIX filenames containing ':' without hitting NTFS ADS restrictions while still
     * executing 100% of LinuxInstaller's ZIP, GZIP, SHA-256, MIUINRF1, and atomic staging logic).
     */
    private static final class StreamingAuditFsOps implements LinuxInstaller.FsOps {
        int filesWritten = 0;
        long totalFileBytes = 0L;
        int privilegedModeCount = 0;
        final Set<String> seenRelPaths = new HashSet<String>();
        final Map<String, Integer> modesByRel = new HashMap<String, Integer>();
        final Map<String, String> symlinks = new HashMap<String, String>();
        final Map<String, String> hardlinks = new HashMap<String, String>();

        @Override
        public OutputStream openFileForWrite(File path) {
            filesWritten++;
            seenRelPaths.add(normalizeUnderRoot(path));
            return new OutputStream() {
                @Override
                public void write(int b) {
                    totalFileBytes++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    totalFileBytes += len;
                }
            };
        }

        @Override
        public void chmod(File path, int mode) {
            if ((mode & ~0777) != 0) {
                privilegedModeCount++;
            }
            modesByRel.put(normalizeUnderRoot(path), mode);
        }

        @Override
        public void symlink(String target, File linkPath) {
            symlinks.put(normalizeUnderRoot(linkPath), target);
        }

        @Override
        public void hardlink(File existingTarget, File linkPath) {
            hardlinks.put(normalizeUnderRoot(linkPath), normalizeUnderRoot(existingTarget));
        }

        @Override
        public boolean isSymbolicLink(File path) {
            return symlinks.containsKey(normalizeUnderRoot(path));
        }
    }
}
