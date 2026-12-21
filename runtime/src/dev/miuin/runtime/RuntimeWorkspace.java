package dev.miuin.runtime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java workspace filesystem engine for the Miuin Runtime (zero {@code android.*} imports).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>All paths are relative to the app-private workspace root, using {@code /} separators.
 *       Absolute paths, {@code .}/{@code ..}, backslashes, control characters, colons, empty
 *       segments, and over-long paths are rejected.</li>
 *   <li>Every existing component is checked with {@code NOFOLLOW_LINKS}; symbolic links (and other
 *       link-like special files such as Windows junctions) are rejected for direct access and
 *       skipped during traversal. No operation can escape the workspace root.</li>
 *   <li>Writes are bounded ({@code write_file} create-only up to 64 KiB UTF-8, unique literal
 *       {@code edit_file} bounded to 256 KiB), atomic or no-clobber where applicable, and temp
 *       files under {@code .miuin/tmp} are always cleaned up.</li>
 *   <li>Directory listings page at 100 entries; reads are bounded to 32 KiB per call; searches
 *       and grep use bounded breadth, match counts, file sizes, and total scanned bytes.</li>
 *   <li>All failures throw {@link WorkspaceToolException} with concise Chinese messages that never
 *       include host paths or file contents.</li>
 * </ul>
 */
final class RuntimeWorkspace {

    /** Cooperative cancellation signal shared with the Binder transaction. */
    interface CancelSignal {
        boolean isCancelled();
    }

    static final int MAX_PATH_UTF8_BYTES = 512;
    static final int MAX_SEGMENT_UTF8_BYTES = 255;
    static final int LIST_PAGE_SIZE = 100;
    static final int DEFAULT_READ_LIMIT_BYTES = 16 * 1024;
    static final int MAX_READ_LIMIT_BYTES = 32 * 1024;
    static final int MAX_WRITE_TEXT_UTF8_BYTES = 64 * 1024;
    static final int MAX_EDIT_OLD_UTF8_BYTES = 64 * 1024;
    static final int MAX_EDIT_NEW_UTF8_BYTES = 64 * 1024;
    static final int MAX_EDIT_FILE_UTF8_BYTES = 256 * 1024;
    static final int MAX_SEARCH_QUERY_UTF8_BYTES = 512;
    static final int MAX_SEARCH_DEPTH = 12;
    static final int MAX_SEARCH_ENTRIES = 2000;
    static final int MAX_SEARCH_BYTES = 8 * 1024 * 1024;
    static final int MAX_SEARCH_MATCHES = 100;
    static final int MAX_GREP_LINE_CHARS = 240;
    static final int MAX_GREP_FILE_BYTES = 2 * 1024 * 1024;
    static final int BINARY_SNIFF_BYTES = 4096;

    static final int MAX_LOG_UTF8_BYTES = 512 * 1024;
    static final int MAX_LOG_FILES = 16;
    static final long MAX_LOG_TOTAL_BYTES = 4L * 1024L * 1024L;
    static final String LOG_TRUNCATED_PREFIX = "[日志超过 512 KiB，已截断并保留末尾内容]\n";

    static final String INTERNAL_DIR_NAME = ".miuin";
    static final String INTERNAL_TMP_NAME = "tmp";
    static final String INTERNAL_LOGS_NAME = "logs";
    static final String LOGS_RELATIVE_DIR = ".miuin/logs";

    private static final int READ_CHUNK_SIZE = 8192;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path rootPath;
    private final AtomicLong sequence = new AtomicLong(0L);

    RuntimeWorkspace(File workspaceRoot) throws IOException {
        if (workspaceRoot == null) {
            throw new IOException("workspace root missing");
        }
        Path root = workspaceRoot.toPath().toAbsolutePath().normalize();
        Files.createDirectories(root);
        BasicFileAttributes attrs = Files.readAttributes(
                root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (isLinkLike(attrs) || !attrs.isDirectory()) {
            throw new IOException("workspace root is not a plain directory");
        }
        this.rootPath = root;
    }

    Path getRootPath() {
        return rootPath;
    }

    static void checkCancelled(CancelSignal signal) throws WorkspaceToolException {
        if (signal != null && signal.isCancelled()) {
            throw WorkspaceToolException.cancelled("已取消本次操作。");
        }
    }

    // -------------------------------------------------------------------------
    // Tool operations
    // -------------------------------------------------------------------------

    Map<String, Object> listDirectory(String path, long offset) throws WorkspaceToolException {
        if (offset < 0L) {
            throw WorkspaceToolException.error("偏移量不能为负数。");
        }
        Resolved dir = resolveExisting(path, true);
        if (!dir.attrs.isDirectory()) {
            throw WorkspaceToolException.error("目标不是目录。");
        }
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir.path)) {
            for (Path child : stream) {
                names.add(child.getFileName().toString());
            }
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法读取目录。");
        }
        Collections.sort(names);
        List<Map<String, Object>> entries = new ArrayList<Map<String, Object>>();
        for (String name : names) {
            Path child = dir.path.resolve(name);
            BasicFileAttributes attrs;
            try {
                attrs = readAttrsNoFollow(child);
            } catch (IOException e) {
                continue;
            }
            if (isLinkLike(attrs)) {
                continue;
            }
            String type;
            long size;
            if (attrs.isDirectory()) {
                type = "dir";
                size = 0L;
            } else if (attrs.isRegularFile()) {
                type = "file";
                size = attrs.size();
            } else {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("name", name);
            entry.put("path", joinRelative(dir.normalized, name));
            entry.put("type", type);
            entry.put("size", Long.valueOf(size));
            entries.add(entry);
        }
        long total = entries.size();
        List<Map<String, Object>> page = new ArrayList<Map<String, Object>>();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        if (offset < total) {
            int start = (int) offset;
            int end = Math.min((int) total, start + LIST_PAGE_SIZE);
            for (int i = start; i < end; i++) {
                page.add(entries.get(i));
            }
            result.put("entries", page);
            if (end < total) {
                result.put("nextOffset", Long.valueOf(end));
            }
        } else {
            result.put("entries", page);
        }
        return result;
    }

    Map<String, Object> readFile(String path, long offset, int limit) throws WorkspaceToolException {
        if (offset < 0L) {
            throw WorkspaceToolException.error("偏移量不能为负数。");
        }
        if (limit <= 0) {
            throw WorkspaceToolException.error("读取上限必须为正整数。");
        }
        int effectiveLimit = Math.min(limit, MAX_READ_LIMIT_BYTES);
        Resolved file = resolveExisting(path, false);
        if (!file.attrs.isRegularFile()) {
            throw WorkspaceToolException.error(
                    file.attrs.isDirectory() ? "目标不是普通文件。" : "不支持的文件类型。");
        }
        try (SeekableByteChannel channel = Files.newByteChannel(
                file.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            long start = offset;
            if (start > size) {
                throw WorkspaceToolException.error("偏移量超出文件大小。");
            }
            if (start == size) {
                return readResult("", size, -1L);
            }
            if (start > 0L) {
                int probeLen = (int) Math.min(4L, size - start);
                byte[] probe = readRange(channel, start, probeLen);
                int skip = 0;
                while (skip < probe.length && ((probe[skip] & 0xC0) == 0x80)) {
                    skip++;
                }
                start += skip;
                if (start >= size) {
                    return readResult("", size, -1L);
                }
            }
            long remaining = size - start;
            int want = (int) Math.min((long) effectiveLimit, remaining);
            byte[] raw = readRange(channel, start, want);
            int valid = raw.length;
            boolean more = start + raw.length < size;
            if (more) {
                valid = trimIncompleteTrailingUtf8Length(raw, raw.length);
                if (valid == 0) {
                    int extraWant = (int) Math.min(4L, size - start);
                    if (extraWant > raw.length) {
                        raw = readRange(channel, start, extraWant);
                        valid = (start + raw.length < size)
                                ? trimIncompleteTrailingUtf8Length(raw, raw.length)
                                : raw.length;
                    }
                    if (valid == 0) {
                        valid = Math.min(raw.length, 1);
                    }
                }
            }
            String text = new String(raw, 0, valid, StandardCharsets.UTF_8);
            long next = start + valid;
            return readResult(text, size, next < size ? next : -1L);
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法读取文件。");
        }
    }

    private static Map<String, Object> readResult(String text, long size, long nextOffset) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("text", text);
        result.put("size", Long.valueOf(size));
        if (nextOffset >= 0L) {
            result.put("nextOffset", Long.valueOf(nextOffset));
        }
        return result;
    }

    Map<String, Object> fileInfo(String path) throws WorkspaceToolException {
        Resolved resolved = resolveExisting(path, true);
        String type;
        long size;
        if (resolved.attrs.isDirectory()) {
            type = "dir";
            size = 0L;
        } else if (resolved.attrs.isRegularFile()) {
            type = "file";
            size = resolved.attrs.size();
        } else {
            throw WorkspaceToolException.error("不支持的文件类型。");
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", resolved.normalized);
        result.put("type", type);
        result.put("size", Long.valueOf(size));
        result.put("modifiedMs", Long.valueOf(resolved.attrs.lastModifiedTime().toMillis()));
        return result;
    }

    Map<String, Object> writeFile(String path, String text, CancelSignal signal)
            throws WorkspaceToolException {
        checkCancelled(signal);
        byte[] bytes = encodeUtf8(text, MAX_WRITE_TEXT_UTF8_BYTES, "文件内容", "64 KiB");
        Resolved target = resolveParentForCreate(path);
        if (target.attrs != null) {
            if (isLinkLike(target.attrs)) {
                throw WorkspaceToolException.error("不支持符号链接路径。");
            }
            throw WorkspaceToolException.error("文件已存在，不能覆盖。");
        }
        checkCancelled(signal);
        Path tmp = null;
        try {
            Path tmpDir = ensureInternalDir(INTERNAL_TMP_NAME);
            tmp = tmpDir.resolve("w-" + nonce() + ".tmp");
            writeBytesExclusiveNew(tmp, bytes);
            boolean installed = false;
            try {
                Files.createLink(target.path, tmp);
                installed = true;
            } catch (FileAlreadyExistsException e) {
                throw WorkspaceToolException.error("文件已存在，不能覆盖。");
            } catch (UnsupportedOperationException e) {
                // Fall through to exclusive create fallback.
            } catch (IOException e) {
                if (Files.exists(target.path, LinkOption.NOFOLLOW_LINKS)) {
                    throw WorkspaceToolException.error("文件已存在，不能覆盖。");
                }
            }
            if (!installed) {
                try {
                    writeBytesExclusiveNew(target.path, bytes);
                } catch (FileAlreadyExistsException e) {
                    throw WorkspaceToolException.error("文件已存在，不能覆盖。");
                }
            }
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("写入文件失败。");
        } finally {
            if (tmp != null) {
                deleteQuietly(tmp);
            }
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", target.normalized);
        result.put("size", Long.valueOf(bytes.length));
        return result;
    }

    Map<String, Object> editFile(String path, String oldText, String newText, CancelSignal signal)
            throws WorkspaceToolException {
        checkCancelled(signal);
        if (oldText == null || oldText.isEmpty()) {
            throw WorkspaceToolException.error("要替换的文本不能为空。");
        }
        encodeUtf8(oldText, MAX_EDIT_OLD_UTF8_BYTES, "要替换的文本", "64 KiB");
        if (newText == null) {
            throw WorkspaceToolException.error("新文本不能为空。");
        }
        encodeUtf8(newText, MAX_EDIT_NEW_UTF8_BYTES, "新文本", "64 KiB");
        Resolved target = resolveExisting(path, false);
        if (!target.attrs.isRegularFile()) {
            throw WorkspaceToolException.error(
                    target.attrs.isDirectory() ? "目标不是普通文件。" : "不支持的文件类型。");
        }
        if (target.attrs.size() > MAX_EDIT_FILE_UTF8_BYTES) {
            throw WorkspaceToolException.error("文件超过 256 KiB 上限，无法编辑。");
        }
        byte[] fileBytes = readAllBytesNoFollow(
                target.path, MAX_EDIT_FILE_UTF8_BYTES, "文件超过 256 KiB 上限，无法编辑。");
        if (containsNul(fileBytes)) {
            throw WorkspaceToolException.error("文件不是有效的 UTF-8 文本。");
        }
        String content;
        try {
            content = decodeStrictUtf8(fileBytes);
        } catch (CharacterCodingException e) {
            throw WorkspaceToolException.error("文件不是有效的 UTF-8 文本。");
        }
        int first = content.indexOf(oldText);
        if (first < 0) {
            throw WorkspaceToolException.error("未找到要替换的文本。");
        }
        if (content.indexOf(oldText, first + oldText.length()) >= 0) {
            throw WorkspaceToolException.error("找到多处要替换的文本，无法唯一替换。");
        }
        String updated = content.substring(0, first)
                + newText
                + content.substring(first + oldText.length());
        byte[] updatedBytes = updated.getBytes(StandardCharsets.UTF_8);
        if (updatedBytes.length > MAX_EDIT_FILE_UTF8_BYTES) {
            throw WorkspaceToolException.error("编辑后的文件超过 256 KiB 上限。");
        }
        checkCancelled(signal);
        Resolved recheck = resolveExisting(path, false);
        if (!recheck.attrs.isRegularFile()) {
            throw WorkspaceToolException.error("目标不是普通文件。");
        }
        Path tmp = null;
        try {
            Path tmpDir = ensureInternalDir(INTERNAL_TMP_NAME);
            tmp = tmpDir.resolve("e-" + nonce() + ".tmp");
            writeBytesExclusiveNew(tmp, updatedBytes);
            try {
                Files.move(tmp, recheck.path,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, recheck.path, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("保存编辑后的文件失败。");
        } finally {
            if (tmp != null) {
                deleteQuietly(tmp);
            }
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", target.normalized);
        result.put("size", Long.valueOf(updatedBytes.length));
        result.put("replacements", Long.valueOf(1L));
        return result;
    }

    Map<String, Object> moveFile(String path, String to, CancelSignal signal)
            throws WorkspaceToolException {
        checkCancelled(signal);
        Resolved source = resolveExisting(path, false);
        String type;
        if (source.attrs.isDirectory()) {
            type = "dir";
        } else if (source.attrs.isRegularFile()) {
            type = "file";
        } else {
            throw WorkspaceToolException.error("不支持的文件类型。");
        }
        Resolved destination = resolveParentForCreate(to);
        if (destination.normalized.equals(source.normalized)) {
            throw WorkspaceToolException.error("目标路径已存在。");
        }
        if (destination.attrs != null) {
            if (isLinkLike(destination.attrs)) {
                throw WorkspaceToolException.error("不支持符号链接路径。");
            }
            throw WorkspaceToolException.error("目标路径已存在。");
        }
        if (source.attrs.isDirectory() && destination.path.startsWith(source.path)) {
            throw WorkspaceToolException.error("不能将目录移动到其自身内部。");
        }
        checkCancelled(signal);
        try {
            Files.move(source.path, destination.path);
        } catch (FileAlreadyExistsException e) {
            throw WorkspaceToolException.error("目标路径已存在。");
        } catch (IOException e) {
            if (Files.exists(destination.path, LinkOption.NOFOLLOW_LINKS)) {
                throw WorkspaceToolException.error("目标路径已存在。");
            }
            throw WorkspaceToolException.error("移动失败。");
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", destination.normalized);
        result.put("from", source.normalized);
        result.put("type", type);
        return result;
    }

    Map<String, Object> deleteFile(String path, CancelSignal signal) throws WorkspaceToolException {
        checkCancelled(signal);
        Resolved target = resolveExisting(path, false);
        if (target.attrs.isDirectory()) {
            throw WorkspaceToolException.error("只能删除普通文件，不能删除目录。");
        }
        if (!target.attrs.isRegularFile()) {
            throw WorkspaceToolException.error("只能删除普通文件。");
        }
        checkCancelled(signal);
        try {
            Files.delete(target.path);
        } catch (NoSuchFileException e) {
            throw WorkspaceToolException.error("文件不存在。");
        } catch (IOException e) {
            throw WorkspaceToolException.error("删除文件失败。");
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("path", target.normalized);
        return result;
    }

    Map<String, Object> searchFiles(String path, String query, CancelSignal signal)
            throws WorkspaceToolException {
        validateQuery(query);
        SearchState state = new SearchState(query, false, signal);
        runSearch(path, state);
        return searchResult(state);
    }

    Map<String, Object> grep(String path, String query, CancelSignal signal)
            throws WorkspaceToolException {
        validateQuery(query);
        SearchState state = new SearchState(query, true, signal);
        runSearch(path, state);
        return searchResult(state);
    }

    private static void validateQuery(String query) throws WorkspaceToolException {
        if (query == null || query.isEmpty()) {
            throw WorkspaceToolException.error("搜索文本不能为空。");
        }
        encodeUtf8(query, MAX_SEARCH_QUERY_UTF8_BYTES, "搜索文本", "512 字节");
    }

    private static Map<String, Object> searchResult(SearchState state) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("matches", state.matches);
        result.put("truncated", Boolean.valueOf(state.truncated));
        return result;
    }

    private void runSearch(String path, final SearchState state) throws WorkspaceToolException {
        Resolved start = resolveExisting(path, true);
        if (start.attrs.isDirectory()) {
            walkDirectory(start.path, start.normalized, 0, state);
        } else if (start.attrs.isRegularFile()) {
            String name = start.path.getFileName().toString();
            processSearchFile(start.path, start.normalized, name, start.attrs.size(), state);
        } else {
            throw WorkspaceToolException.error("不支持的文件类型。");
        }
    }

    private void walkDirectory(Path dir, String dirRel, int depth, SearchState state)
            throws WorkspaceToolException {
        if (state.stop) {
            return;
        }
        checkCancelled(state.signal);
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                names.add(child.getFileName().toString());
            }
        } catch (IOException e) {
            state.truncated = true;
            return;
        }
        Collections.sort(names);
        for (String name : names) {
            if (state.stop) {
                return;
            }
            checkCancelled(state.signal);
            if (state.entries >= MAX_SEARCH_ENTRIES) {
                state.truncated = true;
                return;
            }
            state.entries++;
            Path child = dir.resolve(name);
            BasicFileAttributes attrs;
            try {
                attrs = readAttrsNoFollow(child);
            } catch (IOException e) {
                state.truncated = true;
                continue;
            }
            if (isLinkLike(attrs)) {
                continue;
            }
            String rel = joinRelative(dirRel, name);
            if (attrs.isDirectory()) {
                if (depth + 1 > MAX_SEARCH_DEPTH) {
                    state.truncated = true;
                    continue;
                }
                walkDirectory(child, rel, depth + 1, state);
            } else if (attrs.isRegularFile()) {
                processSearchFile(child, rel, name, attrs.size(), state);
            }
        }
    }

    private void processSearchFile(Path file, String rel, String name, long size, SearchState state)
            throws WorkspaceToolException {
        if (state.stop) {
            return;
        }
        checkCancelled(state.signal);
        if (!state.grep) {
            if (name.contains(state.query)) {
                if (state.matches.size() >= MAX_SEARCH_MATCHES) {
                    state.truncated = true;
                    state.stop = true;
                    return;
                }
                Map<String, Object> match = new LinkedHashMap<String, Object>();
                match.put("path", rel);
                state.matches.add(match);
                if (state.matches.size() >= MAX_SEARCH_MATCHES) {
                    state.truncated = true;
                    state.stop = true;
                }
            }
            return;
        }
        if (size > MAX_GREP_FILE_BYTES) {
            state.truncated = true;
            return;
        }
        if (state.bytes + size > MAX_SEARCH_BYTES) {
            state.truncated = true;
            state.stop = true;
            return;
        }
        byte[] data;
        try {
            data = readFileBytesForSearch(file, MAX_GREP_FILE_BYTES);
        } catch (IOException e) {
            state.truncated = true;
            return;
        }
        if (data == null) {
            state.truncated = true;
            return;
        }
        state.bytes += data.length;
        if (isBinary(data)) {
            return;
        }
        String text = new String(data, StandardCharsets.UTF_8);
        int lineNumber = 1;
        int startIdx = 0;
        int length = text.length();
        while (startIdx <= length) {
            if (state.stop) {
                return;
            }
            checkCancelled(state.signal);
            int newline = text.indexOf('\n', startIdx);
            int endIdx = newline < 0 ? length : newline;
            String line = text.substring(startIdx, endIdx);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.contains(state.query)) {
                if (state.matches.size() >= MAX_SEARCH_MATCHES) {
                    state.truncated = true;
                    state.stop = true;
                    return;
                }
                Map<String, Object> match = new LinkedHashMap<String, Object>();
                match.put("path", rel);
                match.put("line", Long.valueOf(lineNumber));
                match.put("text", truncateLine(line));
                state.matches.add(match);
                if (state.matches.size() >= MAX_SEARCH_MATCHES) {
                    state.truncated = true;
                    state.stop = true;
                    return;
                }
            }
            if (newline < 0) {
                break;
            }
            startIdx = newline + 1;
            lineNumber++;
        }
    }

    private static String truncateLine(String line) {
        if (line.length() <= MAX_GREP_LINE_CHARS) {
            return line;
        }
        return line.substring(0, MAX_GREP_LINE_CHARS) + "…";
    }

    private static boolean isBinary(byte[] data) {
        int sniff = Math.min(data.length, BINARY_SNIFF_BYTES);
        for (int i = 0; i < sniff; i++) {
            if (data[i] == 0) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Execution log storage
    // -------------------------------------------------------------------------

    /**
     * Saves an execution output log inside {@code .miuin/logs} on a best-effort basis. The content
     * is bounded; older logs are pruned. Returns the workspace-relative path or {@code null}.
     */
    String saveLog(String content) {
        String safeContent = content == null ? "" : content;
        try {
            byte[] bytes = safeContent.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_LOG_UTF8_BYTES) {
                safeContent = capUtf8PreserveTail(
                        safeContent, MAX_LOG_UTF8_BYTES, LOG_TRUNCATED_PREFIX);
                bytes = safeContent.getBytes(StandardCharsets.UTF_8);
            }
            Path logsDir = ensureInternalDir(INTERNAL_LOGS_NAME);
            SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            String stamp = format.format(new Date());
            long seq = sequence.incrementAndGet() % 100000L;
            String name = "exec-" + stamp + "-"
                    + String.format(Locale.US, "%05d", Long.valueOf(seq))
                    + "-" + Integer.toHexString(RANDOM.nextInt(0x10000))
                    + ".log";
            Path file = logsDir.resolve(name);
            writeBytesExclusiveNew(file, bytes);
            pruneLogs(logsDir);
            return LOGS_RELATIVE_DIR + "/" + name;
        } catch (Throwable t) {
            return null;
        }
    }

    private void pruneLogs(Path logsDir) {
        try {
            List<Path> files = new ArrayList<Path>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(logsDir)) {
                for (Path child : stream) {
                    String name = child.getFileName().toString();
                    if (!name.startsWith("exec-") || !name.endsWith(".log")) {
                        continue;
                    }
                    BasicFileAttributes attrs;
                    try {
                        attrs = readAttrsNoFollow(child);
                    } catch (IOException e) {
                        continue;
                    }
                    if (isLinkLike(attrs) || !attrs.isRegularFile()) {
                        continue;
                    }
                    files.add(child);
                }
            }
            Collections.sort(files, new Comparator<Path>() {
                @Override
                public int compare(Path left, Path right) {
                    return left.getFileName().toString()
                            .compareTo(right.getFileName().toString());
                }
            });
            while (files.size() > MAX_LOG_FILES
                    || (totalLogBytes(files) > MAX_LOG_TOTAL_BYTES && files.size() > 1)) {
                Path oldest = files.remove(0);
                try {
                    Files.deleteIfExists(oldest);
                } catch (IOException ignored) {
                    // Best effort pruning.
                }
            }
        } catch (Throwable ignored) {
            // Best effort pruning.
        }
    }

    private static long totalLogBytes(List<Path> files) {
        long total = 0L;
        for (Path file : files) {
            try {
                BasicFileAttributes attrs = readAttrsNoFollow(file);
                if (!isLinkLike(attrs) && attrs.isRegularFile()) {
                    total += attrs.size();
                }
            } catch (IOException ignored) {
                // Ignore.
            }
        }
        return total;
    }

    // -------------------------------------------------------------------------
    // Path validation and containment
    // -------------------------------------------------------------------------

    private static final class Resolved {
        final Path path;
        final String normalized;
        final BasicFileAttributes attrs;

        Resolved(Path path, String normalized, BasicFileAttributes attrs) {
            this.path = path;
            this.normalized = normalized;
            this.attrs = attrs;
        }
    }

    private Resolved resolveExisting(String raw, boolean allowRoot) throws WorkspaceToolException {
        String[] parts = parseSegments(raw, allowRoot);
        String normalized = joinSegments(parts);
        try {
            BasicFileAttributes rootAttrs = readAttrsNoFollow(rootPath);
            if (isLinkLike(rootAttrs) || !rootAttrs.isDirectory()) {
                throw WorkspaceToolException.error("工作区目录无效，请重新初始化 Miuin Runtime。");
            }
            Path current = rootPath;
            BasicFileAttributes last = rootAttrs;
            for (int i = 0; i < parts.length; i++) {
                current = current.resolve(parts[i]);
                BasicFileAttributes attrs;
                try {
                    attrs = readAttrsNoFollow(current);
                } catch (NoSuchFileException e) {
                    throw WorkspaceToolException.error("文件或目录不存在。");
                }
                if (isLinkLike(attrs)) {
                    throw WorkspaceToolException.error("不支持符号链接路径。");
                }
                if (i < parts.length - 1 && !attrs.isDirectory()) {
                    throw WorkspaceToolException.error("路径不是目录。");
                }
                last = attrs;
            }
            return new Resolved(current, normalized, last);
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法访问文件或目录。");
        }
    }

    private Resolved resolveParentForCreate(String raw) throws WorkspaceToolException {
        String[] parts = parseSegments(raw, false);
        String normalized = joinSegments(parts);
        try {
            BasicFileAttributes rootAttrs = readAttrsNoFollow(rootPath);
            if (isLinkLike(rootAttrs) || !rootAttrs.isDirectory()) {
                throw WorkspaceToolException.error("工作区目录无效，请重新初始化 Miuin Runtime。");
            }
            Path parent = rootPath;
            for (int i = 0; i < parts.length - 1; i++) {
                parent = parent.resolve(parts[i]);
                BasicFileAttributes attrs;
                try {
                    attrs = readAttrsNoFollow(parent);
                } catch (NoSuchFileException e) {
                    throw WorkspaceToolException.error("父目录不存在。");
                }
                if (isLinkLike(attrs)) {
                    throw WorkspaceToolException.error("不支持符号链接路径。");
                }
                if (!attrs.isDirectory()) {
                    throw WorkspaceToolException.error("父路径不是目录。");
                }
            }
            Path target = parent.resolve(parts[parts.length - 1]);
            BasicFileAttributes existing = null;
            try {
                existing = readAttrsNoFollow(target);
            } catch (NoSuchFileException e) {
                existing = null;
            }
            return new Resolved(target, normalized, existing);
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法访问目标路径。");
        }
    }

    private static String[] parseSegments(String raw, boolean allowRoot) throws WorkspaceToolException {
        if (raw == null) {
            throw WorkspaceToolException.error("路径不能为空。");
        }
        if (raw.isEmpty()) {
            if (allowRoot) {
                return new String[0];
            }
            throw WorkspaceToolException.error("路径不能为空。");
        }
        if (raw.charAt(0) == '/') {
            throw WorkspaceToolException.error("不支持绝对路径。");
        }
        int totalBytes = 0;
        int length = raw.length();
        int i = 0;
        while (i < length) {
            char c = raw.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= length || !Character.isLowSurrogate(raw.charAt(i + 1))) {
                    throw WorkspaceToolException.error("路径包含无效字符。");
                }
                cp = Character.toCodePoint(c, raw.charAt(i + 1));
                step = 2;
            } else if (Character.isLowSurrogate(c)) {
                throw WorkspaceToolException.error("路径包含无效字符。");
            } else {
                cp = c;
                step = 1;
            }
            if (cp == '\\') {
                throw WorkspaceToolException.error("路径不能包含反斜杠。");
            }
            if (cp == ':') {
                throw WorkspaceToolException.error("路径包含非法字符。");
            }
            if (cp < 0x20 || cp == 0x7F) {
                throw WorkspaceToolException.error("路径包含控制字符。");
            }
            totalBytes += utf8ByteLengthOfCodePoint(cp);
            if (totalBytes > MAX_PATH_UTF8_BYTES) {
                throw WorkspaceToolException.error("路径过长。");
            }
            i += step;
        }
        if (raw.endsWith("/")) {
            throw WorkspaceToolException.error("路径格式无效。");
        }
        String[] parts = raw.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                throw WorkspaceToolException.error("路径格式无效。");
            }
            if (part.equals(".") || part.equals("..")) {
                throw WorkspaceToolException.error("路径不能包含 . 或 ..。");
            }
            if (part.getBytes(StandardCharsets.UTF_8).length > MAX_SEGMENT_UTF8_BYTES) {
                throw WorkspaceToolException.error("路径片段过长。");
            }
        }
        return parts;
    }

    private static String joinSegments(String[] parts) {
        if (parts.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                builder.append('/');
            }
            builder.append(parts[i]);
        }
        return builder.toString();
    }

    private static String joinRelative(String dir, String name) {
        if (dir == null || dir.isEmpty()) {
            return name;
        }
        return dir + "/" + name;
    }

    private static BasicFileAttributes readAttrsNoFollow(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isLinkLike(BasicFileAttributes attrs) {
        return attrs.isSymbolicLink() || attrs.isOther();
    }

    private Path ensureInternalDir(String name) throws WorkspaceToolException {
        try {
            BasicFileAttributes rootAttrs = readAttrsNoFollow(rootPath);
            if (isLinkLike(rootAttrs) || !rootAttrs.isDirectory()) {
                throw WorkspaceToolException.error("工作区目录无效，请重新初始化 Miuin Runtime。");
            }
            Path internal = ensureChildDirectory(rootPath.resolve(INTERNAL_DIR_NAME));
            return ensureChildDirectory(internal.resolve(name));
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法准备内部目录。");
        }
    }

    private static Path ensureChildDirectory(Path dir) throws IOException, WorkspaceToolException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(dir);
            } catch (FileAlreadyExistsException e) {
                // Re-verified below.
            }
        }
        BasicFileAttributes attrs;
        try {
            attrs = readAttrsNoFollow(dir);
        } catch (NoSuchFileException e) {
            throw WorkspaceToolException.error("内部目录无效，请重新初始化 Miuin Runtime。");
        }
        if (isLinkLike(attrs) || !attrs.isDirectory()) {
            throw WorkspaceToolException.error("内部目录无效，请重新初始化 Miuin Runtime。");
        }
        return dir;
    }

    private String nonce() {
        return Long.toHexString(System.nanoTime())
                + "-" + Long.toHexString(sequence.incrementAndGet() & 0xFFFFL)
                + "-" + Integer.toHexString(RANDOM.nextInt());
    }

    // -------------------------------------------------------------------------
    // Text, UTF-8, and low-level file helpers
    // -------------------------------------------------------------------------

    static byte[] encodeUtf8(String text, int maxBytes, String label, String limitLabel)
            throws WorkspaceToolException {
        if (text == null) {
            throw WorkspaceToolException.error(label + "不能为空。");
        }
        int bytes = 0;
        int length = text.length();
        int i = 0;
        while (i < length) {
            char c = text.charAt(i);
            int cp;
            int step;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= length || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    throw WorkspaceToolException.error("文本包含无效字符。");
                }
                cp = Character.toCodePoint(c, text.charAt(i + 1));
                step = 2;
            } else if (Character.isLowSurrogate(c)) {
                throw WorkspaceToolException.error("文本包含无效字符。");
            } else {
                cp = c;
                step = 1;
            }
            bytes += utf8ByteLengthOfCodePoint(cp);
            if (bytes > maxBytes) {
                throw WorkspaceToolException.error(label + "超过 " + limitLabel + " 上限。");
            }
            i += step;
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static int utf8ByteLengthOfCodePoint(int cp) {
        if (cp < 0x80) {
            return 1;
        }
        if (cp < 0x800) {
            return 2;
        }
        if (cp < 0x10000) {
            return 3;
        }
        return 4;
    }

    static boolean containsNul(byte[] data) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                return true;
            }
        }
        return false;
    }

    static String decodeStrictUtf8(byte[] data) throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(data)).toString();
    }

    static int trimIncompleteTrailingUtf8Length(byte[] data, int length) {
        if (data == null || length <= 0) {
            return 0;
        }
        int last = data[length - 1] & 0xFF;
        if ((last & 0x80) == 0) {
            return length;
        }
        int continuations = 0;
        int idx = length - 1;
        while (idx >= 0 && continuations < 3 && (data[idx] & 0xC0) == 0x80) {
            continuations++;
            idx--;
        }
        if (idx < 0) {
            return length;
        }
        int lead = data[idx] & 0xFF;
        int expected;
        if ((lead & 0xE0) == 0xC0) {
            expected = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            expected = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            expected = 4;
        } else {
            return length;
        }
        int actual = length - idx;
        if (actual < expected) {
            return idx;
        }
        return length;
    }

    /**
     * Caps text to at most {@code maxUtf8Bytes} UTF-8 bytes, preserving the tail on clean Unicode
     * code-point boundaries. Prepends {@code prefix} when it fits.
     */
    static String capUtf8PreserveTail(String output, int maxUtf8Bytes, String prefix) {
        if (output == null || output.isEmpty() || maxUtf8Bytes <= 0) {
            return "";
        }
        if (output.getBytes(StandardCharsets.UTF_8).length <= maxUtf8Bytes) {
            return output;
        }
        String safePrefix = prefix == null ? "" : prefix;
        int prefixBytes = safePrefix.getBytes(StandardCharsets.UTF_8).length;
        int tailBudget;
        if (prefixBytes < maxUtf8Bytes) {
            tailBudget = maxUtf8Bytes - prefixBytes;
        } else {
            safePrefix = "";
            tailBudget = maxUtf8Bytes;
        }
        int startIdx = output.length();
        int keptBytes = 0;
        int i = output.length();
        while (i > 0) {
            int cpStart;
            int cpBytes;
            char c = output.charAt(i - 1);
            if (Character.isLowSurrogate(c) && i - 2 >= 0
                    && Character.isHighSurrogate(output.charAt(i - 2))) {
                cpStart = i - 2;
                cpBytes = 4;
            } else if (Character.isSurrogate(c)) {
                cpStart = i - 1;
                cpBytes = 3;
            } else if (c < 0x80) {
                cpStart = i - 1;
                cpBytes = 1;
            } else if (c < 0x800) {
                cpStart = i - 1;
                cpBytes = 2;
            } else {
                cpStart = i - 1;
                cpBytes = 3;
            }
            if (keptBytes + cpBytes > tailBudget) {
                break;
            }
            keptBytes += cpBytes;
            startIdx = cpStart;
            i = cpStart;
        }
        return safePrefix + output.substring(startIdx);
    }

    private static byte[] readRange(SeekableByteChannel channel, long position, int length)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        channel.position(position);
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer);
            if (n <= 0) {
                break;
            }
        }
        int got = buffer.position();
        if (got == buffer.capacity()) {
            return buffer.array();
        }
        byte[] trimmed = new byte[got];
        System.arraycopy(buffer.array(), 0, trimmed, 0, got);
        return trimmed;
    }

    private static byte[] readAllBytesNoFollow(Path path, int maxBytes, String tooLargeMessage)
            throws WorkspaceToolException {
        try (SeekableByteChannel channel = Files.newByteChannel(
                path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size > maxBytes) {
                throw WorkspaceToolException.error(tooLargeMessage);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    (int) Math.min(size, (long) READ_CHUNK_SIZE));
            ByteBuffer buffer = ByteBuffer.allocate(READ_CHUNK_SIZE);
            while (true) {
                buffer.clear();
                int n = channel.read(buffer);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                if (out.size() + n > maxBytes) {
                    throw WorkspaceToolException.error(tooLargeMessage);
                }
                out.write(buffer.array(), 0, n);
            }
            return out.toByteArray();
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法读取文件。");
        }
    }

    private static byte[] readFileBytesForSearch(Path path, int maxBytes) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(
                path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size > maxBytes) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    (int) Math.min(size, (long) READ_CHUNK_SIZE));
            ByteBuffer buffer = ByteBuffer.allocate(READ_CHUNK_SIZE);
            while (true) {
                buffer.clear();
                int n = channel.read(buffer);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                if (out.size() + n > maxBytes) {
                    return null;
                }
                out.write(buffer.array(), 0, n);
            }
            return out.toByteArray();
        }
    }

    static void writeBytesExclusiveNew(Path target, byte[] bytes) throws IOException {
        FileChannel channel = FileChannel.open(
                target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        boolean completed = false;
        try {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
            completed = true;
        } finally {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Closing.
            }
            if (!completed) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException ignored) {
                    // Best effort cleanup.
                }
            }
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort cleanup.
        }
    }

    private static final class SearchState {
        final String query;
        final boolean grep;
        final CancelSignal signal;
        final List<Map<String, Object>> matches = new ArrayList<Map<String, Object>>();
        boolean truncated;
        boolean stop;
        int entries;
        long bytes;

        SearchState(String query, boolean grep, CancelSignal signal) {
            this.query = query;
            this.grep = grep;
            this.signal = signal;
        }
    }
}
