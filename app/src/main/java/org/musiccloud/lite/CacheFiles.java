package org.musiccloud.lite;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 所有缓存文件/SAF 文档的读写与清理。
 * 规则：文件型只操作本账号 owner 目录内的记录；SAF 只依据 cache_docs 精确归属并通过完整身份核验后操作；
 * 清空不递归删除用户选择的目录，也不删除其它账号的文件；旧版无摘要文件只保留并移除记录。
 */
final class CacheFiles {
    private CacheFiles() { }

    static final class UnavailableException extends IOException {
        UnavailableException(String message) {
            super(message);
        }
    }

    static final class NoSpaceException extends IOException {
        NoSpaceException(String message) {
            super(message);
        }
    }

    enum EntryStatus {
        READY,
        MISSING,
        CORRUPT,
        LOCATION_UNAVAILABLE,
        IO_ERROR
    }

    static final class EntryState {
        final EntryStatus status;
        final String detail;

        EntryState(EntryStatus status, String detail) {
            this.status = status;
            this.detail = detail == null ? "" : detail;
        }

        boolean ready() {
            return status == EntryStatus.READY;
        }
    }

    interface PartialCallback {
        void onPartialPath(String pathOrUri);
    }

    /** 单条删除结果：区分位置不可用、归属无法核实与普通失败，供 UI 提示。 */
    static final class DeleteResult {
        final boolean ok;
        final String detail;
        final boolean ownershipUnverified;
        /** true 表示磁盘文件无法确认归属而已保留，只允许移除缓存记录；调用方显示 retainedFile。 */
        final boolean recordOnly;
        final String retainedFile;

        DeleteResult(boolean ok, String detail, boolean ownershipUnverified) {
            this(ok, detail, ownershipUnverified, false, "");
        }

        DeleteResult(boolean ok, String detail, boolean ownershipUnverified,
                     boolean recordOnly, String retainedFile) {
            this.ok = ok;
            this.detail = detail == null ? "" : detail;
            this.ownershipUnverified = ownershipUnverified;
            this.recordOnly = recordOnly;
            this.retainedFile = retainedFile == null ? "" : retainedFile;
        }

        static DeleteResult success() {
            return new DeleteResult(true, "", false);
        }

        static DeleteResult legacyRecordOnly(String file) {
            return new DeleteResult(true, "", true, true, file);
        }
    }

    /** 清空结果：failed 为未清理条目；ownershipUnverified 表示存在被替换/身份无法核实的文件。 */
    static final class ClearOutcome {
        final List<Long> failed;
        final boolean ownershipUnverified;
        /** 因旧版缺少历史摘要而保留的文件显示名；对应记录已仅移除索引/归属。 */
        final List<String> legacyRetainedFiles;

        ClearOutcome(List<Long> failed, boolean ownershipUnverified) {
            this(failed, ownershipUnverified, null);
        }

        ClearOutcome(List<Long> failed, boolean ownershipUnverified, List<String> legacyRetainedFiles) {
            this.failed = failed == null ? new ArrayList<>() : failed;
            this.ownershipUnverified = ownershipUnverified;
            this.legacyRetainedFiles = legacyRetainedFiles == null ? new ArrayList<>() : legacyRetainedFiles;
        }
    }

    /**
     * 同一进程内 SAF 归属修改/删除的串行锁：Writer 创建/重命名/清理与用户删除/清空/临时清理互斥，
     * 避免在校验身份与物理删除之间插入新的登记或复用同一 URI。数据库层另有 token/行条件事务保护。
     */
    private static final Object SAF_OWNERSHIP_LOCK = new Object();
    private static final String SHA_256 = "SHA-256";

    static final class Writer {
        private final Context context;
        private final long owner;
        private final String location;
        private final int kind;
        private final File partialFile;
        private final File finalFile;
        private final Uri partialUri;
        private final Uri rootDocumentUri;
        private final String mime;
        private final String finalName;
        private final OutputStream output;
        private final String partialName;
        private final MessageDigest digest;
        private String finalPath = "";
        private long bytesWritten;
        private boolean firstCheckpointRecorded;
        private String contentDigest = "";
        /** 仅 SAF：已登记归属的临时文档/最终文档 URI；清理时只按这些精确 URI 操作。 */
        private String trackedPartialUri = "";
        private String trackedPartialToken = "";
        private String trackedFinalUri = "";
        private String trackedFinalToken = "";
        /** 在途最终文档当前已知的完整内容身份（提交完整内容，或复制失败时已写入的完整前缀）。 */
        private String trackedFinalExpectedDigest = "";
        private long trackedFinalExpectedSize = -1;
        private boolean finished;

        private Writer(Context context, long owner, String location, int kind, File partialFile, File finalFile,
                       Uri partialUri, Uri rootDocumentUri, String mime, String finalName, String partialName,
                       OutputStream rawOutput, MessageDigest digest) {
            this.context = context;
            this.owner = owner;
            this.location = location;
            this.kind = kind;
            this.partialFile = partialFile;
            this.finalFile = finalFile;
            this.partialUri = partialUri;
            this.rootDocumentUri = rootDocumentUri;
            this.mime = mime;
            this.finalName = finalName;
            this.partialName = partialName == null ? "" : partialName;
            this.digest = digest;
            this.output = (kind == CacheLocation.KIND_TREE && rawOutput != null && digest != null)
                    ? new TrackedOutputStream(rawOutput) : rawOutput;
            if (kind == CacheLocation.KIND_TREE && partialUri != null) {
                this.trackedPartialUri = partialUri.toString();
            }
        }

        /** SAF 写入流包装：统计字节与 SHA-256，并在首次写入/刷新/关闭时记录临时文档前缀检查点。 */
        private final class TrackedOutputStream extends OutputStream {
            private final OutputStream raw;
            private boolean closed;

            TrackedOutputStream(OutputStream raw) {
                this.raw = raw;
            }

            @Override
            public void write(int value) throws IOException {
                raw.write(value);
                digest.update((byte) value);
                bytesWritten++;
                afterWrite();
            }

            @Override
            public void write(byte[] buffer, int offset, int length) throws IOException {
                raw.write(buffer, offset, length);
                if (length > 0) {
                    digest.update(buffer, offset, length);
                    bytesWritten += length;
                    afterWrite();
                }
            }

            private void afterWrite() {
                if (!firstCheckpointRecorded && bytesWritten > 0) {
                    firstCheckpointRecorded = true;
                    checkpointPartialIdentity();
                }
            }

            @Override
            public void flush() throws IOException {
                raw.flush();
                checkpointPartialIdentity();
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    raw.flush();
                } finally {
                    raw.close();
                }
                checkpointPartialIdentity();
            }
        }

        /** 供下载进度与流刷新调用；按 token 精确记录已写入前缀，不触碰任何新登记。 */
        void checkpointPartialIdentity() {
            if (kind != CacheLocation.KIND_TREE || digest == null || trackedPartialToken.isEmpty()
                    || trackedPartialUri.isEmpty()) {
                return;
            }
            try {
                MessageDigest snapshot = (MessageDigest) digest.clone();
                DownloadStore.get(context).updateSafPartialIdentity(owner, location, trackedPartialUri,
                        trackedPartialToken, bytesWritten, hex(snapshot.digest()));
            } catch (Exception ignored) {
                // 检查点失败不应阻断下载；提交时会完整校验摘要，无法核实的临时文件只会被保守保留。
            }
        }

        OutputStream outputStream() {
            return output;
        }

        /** 校验长度、落盘并提交；返回最终路径（绝对路径或 content:// URI）。 */
        String commit(long expectedBytes) throws IOException {
            if (finished) throw new IOException("缓存文件已经处理。");
            finished = true;
            try {
                finishOutput();
            } catch (IOException failure) {
                throw failure;
            }
            if (expectedBytes <= 0) throw new IOException("下载的文件不完整。");
            if (kind == CacheLocation.KIND_TREE) {
                if (digest == null || bytesWritten != expectedBytes) {
                    throw new IOException("下载的文件不完整。");
                }
                // 保留原始 MessageDigest 供失败回滚时再次核对完整临时内容，不在此重置。
                contentDigest = snapshotDigest(digest);
                return commitTree(expectedBytes);
            }
            try {
                long length = partialFile.length();
                if (length != expectedBytes) throw new IOException("下载的文件不完整。");
                // 绝不删除/覆盖已存在的最终文件：旧版误标 original 的低音质缓存可能仍占用同名路径，
                // 其它文件也可能恰好同名。冲突时改用 "_2"、"_3"… 命名，旧记录继续指向旧文件。
                File target = moveWithoutReplacing(partialFile, finalFile);
                if (target.length() != expectedBytes) {
                    target.delete();
                    throw new IOException("下载的文件不完整。");
                }
                finalPath = target.getAbsolutePath();
                return finalPath;
            } catch (SecurityException failure) {
                throw new UnavailableException(context.getString(R.string.location_reason_provider));
            }
        }

        /** 以不覆盖语义移动临时文件；如目标已存在则尝试带序号的新名称。 */
        private File moveWithoutReplacing(File partial, File preferred) throws IOException {
            for (int attempt = 0; attempt < 1000; attempt++) {
                File target = attempt == 0 ? preferred : numberedFile(preferred, attempt + 1);
                if (target.exists()) continue;
                try {
                    Files.move(partial.toPath(), target.toPath());
                    return target;
                } catch (FileAlreadyExistsException collision) {
                    // 并发/竞态：换下一个序号，绝不覆盖。
                } catch (IOException failure) {
                    if (target.exists()) continue;
                    throw failure;
                }
            }
            throw new IOException("无法保存缓存文件。");
        }

        private File numberedFile(File preferred, int sequence) {
            String name = preferred.getName();
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String extension = dot > 0 ? name.substring(dot) : "";
            return new File(preferred.getParentFile(), stem + "_" + sequence + extension);
        }

        /** 放弃本次写入并清理临时文件/文档；提交成功后调用无副作用。 */
        void discard() {
            if (finished && !finalPath.isEmpty()) return;
            finished = true;
            try {
                output.close();
            } catch (IOException | RuntimeException ignored) {
                // 连接/流可能已关闭。
            }
            try {
                if (kind == CacheLocation.KIND_TREE) {
                    if (!trackedFinalUri.isEmpty()) {
                        boolean cleaned = deleteInFlightSafDocument(context, owner, location, trackedFinalUri,
                                DownloadStore.DOC_FINAL, trackedFinalToken,
                                trackedFinalExpectedDigest, trackedFinalExpectedSize);
                        if (cleaned) {
                            trackedFinalUri = "";
                            trackedFinalToken = "";
                            trackedFinalExpectedDigest = "";
                            trackedFinalExpectedSize = -1;
                        }
                    }
                    if (!trackedPartialUri.isEmpty()) {
                        // 本进程知道实际写入的全部字节与摘要；仍由 deleteInFlight 完整重读核对，避免误删替换文件。
                        boolean cleaned = deleteInFlightSafDocument(context, owner, location, trackedPartialUri,
                                DownloadStore.DOC_PARTIAL, trackedPartialToken, writtenDigest(), bytesWritten);
                        if (cleaned) {
                            trackedPartialUri = "";
                            trackedPartialToken = "";
                        }
                    }
                } else if (partialFile != null && partialFile.exists()) {
                    partialFile.delete();
                }
            } catch (RuntimeException ignored) {
                // 清理失败时由下次启动/清空兜底。
            }
        }

        private String writtenDigest() {
            return digest == null ? "" : snapshotDigest(digest);
        }

        private String snapshotDigest(MessageDigest source) {
            if (source == null) return "";
            try {
                return hex(((MessageDigest) source.clone()).digest());
            } catch (CloneNotSupportedException failure) {
                return "";
            }
        }

        private void finishOutput() throws IOException {
            try {
                output.flush();
                if (output instanceof FileOutputStream) {
                    try {
                        ((FileOutputStream) output).getFD().sync();
                    } catch (IOException | RuntimeException ignored) {
                        // SAF provider 的流可能不支持 sync；关闭时仍会提交。
                    }
                }
                output.close();
            } catch (IOException failure) {
                throw new IOException("写入缓存文件失败：" + failure.getMessage(), failure);
            }
        }

        private String commitTree(long expectedBytes) throws IOException {
            synchronized (SAF_OWNERSHIP_LOCK) {
                return commitTreeLocked(expectedBytes);
            }
        }

        private String commitTreeLocked(long expectedBytes) throws IOException {
            ContentResolver resolver = context.getContentResolver();
            if (trackedPartialUri.isEmpty() || trackedPartialToken.isEmpty()) {
                throw new IOException("缓存临时文件缺少归属记录，已停止提交。");
            }
            DownloadStore store;
            DownloadStore.TrackedDocument partialDocument;
            try {
                store = DownloadStore.get(context);
                partialDocument = store.findTrackedSafDocument(owner, location, trackedPartialUri);
            } catch (RuntimeException failure) {
                throw new IOException("无法核对缓存临时文件归属。", failure);
            }
            if (partialDocument == null || partialDocument.role != DownloadStore.DOC_PARTIAL
                    || !trackedPartialToken.equals(partialDocument.token)) {
                throw new IOException("缓存临时文件归属校验失败，已停止提交。");
            }
            long actual = queryDocumentSize(resolver, partialUri);
            if (actual >= 0 && actual != expectedBytes) {
                throw new IOException("下载的文件不完整（长度 " + actual + "/" + expectedBytes + "）。");
            }
            // 提交前核对当前临时文档仍是我们写入的内容（长度相同也不能只靠长度）。
            DocumentRead partialRead = readSafDocumentContent(context, owner, location, trackedPartialUri, -1);
            if (partialRead.status != EntryStatus.READY) {
                throw new IOException("无法在提交前核实缓存临时文件，已保留文件。");
            }
            if (partialRead.bytes != expectedBytes || !contentDigest.equals(partialRead.digest)) {
                throw new IOException("缓存临时文件在提交前发生变化，已保留文件。");
            }
            Uri renamed = null;
            // 先确认目标文件名未被占用；存在同名文件（例如用户个人文件或旧缓存）时绝不 rename，
            // 改走 createDocument 新建 + 复制，由 provider 生成不冲突的文档名。
            boolean nameTaken = treeChildNameExists(context, CacheLocation.treeUri(location), finalName);
            if (!nameTaken) {
                try {
                    renamed = DocumentsContract.renameDocument(resolver, partialUri, finalName);
                } catch (SecurityException denied) {
                    throw new UnavailableException(context.getString(R.string.location_reason_permission));
                } catch (RuntimeException ignored) {
                    renamed = null;
                }
            }
            if (renamed != null) {
                String newUri = renamed.toString();
                DownloadStore.TrackedDocument finalized = null;
                try {
                    // 重命名后把 PARTIAL 身份迁移为 FINAL；目标若已有“无缓存行引用的旧 FINAL”才允许在事务内替换。
                    finalized = store.finalizeSafRename(owner, location, trackedPartialUri, newUri,
                            expectedBytes, contentDigest);
                } catch (RuntimeException failure) {
                    finalized = null;
                }
                if (finalized == null) {
                    // 冲突/身份不符：尝试把物理重命名还原，避免在 live 冲突 URI 上留下新文件；不覆盖旧登记。
                    try {
                        DocumentsContract.renameDocument(resolver, renamed, partialName);
                    } catch (RuntimeException ignored) {
                        // 还原失败时保留现场；后续清理只处理仍登记且内容匹配的 URI。
                    }
                    throw new IOException("无法记录重命名后的缓存文档归属。");
                }
                trackedPartialUri = "";
                trackedPartialToken = "";
                trackedFinalUri = newUri;
                trackedFinalToken = finalized.token;
                trackedFinalExpectedDigest = contentDigest;
                trackedFinalExpectedSize = expectedBytes;
                long finalSize = queryDocumentSize(resolver, renamed);
                if (finalSize >= 0 && finalSize != expectedBytes) {
                    boolean cleaned = deleteInFlightSafDocument(context, owner, location, newUri,
                            DownloadStore.DOC_FINAL, finalized.token, contentDigest, expectedBytes);
                    if (cleaned) {
                        trackedFinalUri = "";
                        trackedFinalToken = "";
                        trackedFinalExpectedDigest = "";
                        trackedFinalExpectedSize = -1;
                    }
                    throw new IOException("下载的文件不完整。");
                }
                finalPath = newUri;
                return finalPath;
            }
            // 目标名已占用或 provider 不支持 rename：复制到新建文档，校验后删除临时文档。
            Uri created = null;
            try {
                created = DocumentsContract.createDocument(resolver, rootDocumentUri, mime, finalName);
            } catch (SecurityException denied) {
                throw new UnavailableException(context.getString(R.string.location_reason_permission));
            } catch (RuntimeException failure) {
                throw new IOException("无法保存缓存文件。", failure);
            }
            if (created == null) throw new IOException("无法保存缓存文件。");
            String createdUri = created.toString();
            DownloadStore.TrackedDocument createdDocument;
            try {
                createdDocument = store.registerSafDocument(owner, location, createdUri,
                        DownloadStore.DOC_FINAL, expectedBytes, contentDigest);
            } catch (RuntimeException failure) {
                createdDocument = null;
            }
            if (createdDocument == null) {
                // 登记失败可能意味着 URI 已被其它 active 记录占用或数据库异常：不删除未知/冲突文件。
                throw new IOException("无法记录最终缓存文档归属。");
            }
            trackedFinalUri = createdUri;
            trackedFinalToken = createdDocument.token;
            boolean ok = false;
            long copied = 0;
            MessageDigest copyDigest = null;
            try {
                copyDigest = newSha256();
                try (InputStream input = resolver.openInputStream(partialUri);
                     OutputStream target = resolver.openOutputStream(created, "w")) {
                    if (input == null || target == null) throw new IOException("无法保存缓存文件。");
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        copied += read;
                        if (copied > expectedBytes) throw new IOException("下载的文件不完整。");
                        target.write(buffer, 0, read);
                        copyDigest.update(buffer, 0, read);
                    }
                    target.flush();
                    if (target instanceof FileOutputStream) {
                        try {
                            ((FileOutputStream) target).getFD().sync();
                        } catch (IOException | RuntimeException ignored) {
                            // 同上。
                        }
                    }
                    if (copied != expectedBytes) throw new IOException("下载的文件不完整。");
                }
                if (!contentDigest.equals(snapshotDigest(copyDigest))) {
                    throw new IOException("缓存文件复制校验失败。");
                }
                long finalSize = queryDocumentSize(resolver, created);
                if (finalSize >= 0 && finalSize != expectedBytes) throw new IOException("下载的文件不完整。");
                if (deleteInFlightSafDocument(context, owner, location, trackedPartialUri,
                        DownloadStore.DOC_PARTIAL, trackedPartialToken, contentDigest, expectedBytes)) {
                    trackedPartialUri = "";
                    trackedPartialToken = "";
                }
                finalPath = createdUri;
                ok = true;
                return finalPath;
            } catch (SecurityException denied) {
                throw new UnavailableException(context.getString(R.string.location_reason_permission));
            } finally {
                if (!ok) {
                    // 仅清理刚创建且 token 仍匹配的文档；若复制内容已完整则同时核对摘要，
                    // 未完成或已被外部替换的文件保留现场，不做无依据删除。
                    String copiedDigest = copyDigest == null || copied == 0 ? "" : snapshotDigest(copyDigest);
                    trackedFinalExpectedDigest = copiedDigest;
                    trackedFinalExpectedSize = copied;
                    boolean cleaned = deleteInFlightSafDocument(context, owner, location, createdUri,
                            DownloadStore.DOC_FINAL, createdDocument.token, copiedDigest, copied);
                    if (cleaned) {
                        trackedFinalUri = "";
                        trackedFinalToken = "";
                        trackedFinalExpectedDigest = "";
                        trackedFinalExpectedSize = -1;
                    }
                }
            }
        }

        /**
         * 目标文件夹中是否已有同名文档。查询失败时返回 true（保守地改走 createDocument，避免误覆盖）。
         */
        private boolean treeChildNameExists(Context context, Uri treeUri, String displayName) {
            if (treeUri == null) return true;
            try {
                String treeId = DocumentsContract.getTreeDocumentId(treeUri);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId);
                try (Cursor cursor = context.getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                    if (cursor == null) return true;
                    while (cursor.moveToNext()) {
                        String name = cursor.isNull(0) ? "" : cursor.getString(0);
                        if (displayName.equals(name)) return true;
                    }
                    return false;
                }
            } catch (RuntimeException failure) {
                return true;
            }
        }
    }

    static Writer openWriter(Context context, long owner, String location, long songId, String mime,
                             PartialCallback callback) throws IOException {
        CacheLocation.Availability availability = CacheLocation.inspect(context, owner, location);
        if (!availability.writable()) {
            throw new UnavailableException(availability.reason(context));
        }
        int kind = CacheLocation.kind(location);
        String extension = HttpRanges.extensionForMime(mime);
        String finalName = saFileName(owner, songId, extension, false);
        if (kind == CacheLocation.KIND_TREE) {
            synchronized (SAF_OWNERSHIP_LOCK) {
                Uri treeUri = CacheLocation.treeUri(location);
                if (treeUri == null) throw new UnavailableException(context.getString(R.string.location_reason_invalid));
                Uri root;
                try {
                    root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                } catch (RuntimeException invalid) {
                    throw new UnavailableException(context.getString(R.string.location_reason_invalid));
                }
                String partialName = saFileName(owner, songId, extension, true);
                ContentResolver resolver = context.getContentResolver();
                Uri partial;
                try {
                    partial = DocumentsContract.createDocument(resolver, root, mime, partialName);
                } catch (SecurityException denied) {
                    throw new UnavailableException(locationReasonAfterFailure(context, owner, location));
                } catch (FileNotFoundException missing) {
                    CacheLocation.Availability now = CacheLocation.inspect(context, owner, location);
                    if (!now.writable()) throw new UnavailableException(now.reason(context));
                    throw new IOException("无法在所选文件夹创建缓存文件。", missing);
                } catch (RuntimeException failure) {
                    throw new IOException("无法在所选文件夹创建缓存文件。", failure);
                }
                if (partial == null) {
                    CacheLocation.Availability now = CacheLocation.inspect(context, owner, location);
                    if (!now.writable()) throw new UnavailableException(now.reason(context));
                    throw new IOException("无法在所选文件夹创建缓存文件。");
                }
                DownloadStore.TrackedDocument partialDocument;
                try {
                    partialDocument = DownloadStore.get(context).registerSafDocument(
                            owner, location, partial.toString(), DownloadStore.DOC_PARTIAL, 0, "");
                } catch (RuntimeException failure) {
                    partialDocument = null;
                }
                if (partialDocument == null) {
                    // 归属冲突/数据库异常时无法确认新文档身份：不删除可能是冲突对象的文件。
                    throw new IOException("无法记录缓存临时文件归属。");
                }
                if (callback != null) callback.onPartialPath(partial.toString());
                OutputStream stream;
                MessageDigest digest = newSha256();
                try {
                    stream = resolver.openOutputStream(partial, "w");
                    if (stream == null) throw new IOException("无法写入所选文件夹。");
                } catch (SecurityException denied) {
                    deleteInFlightSafDocument(context, owner, location, partial.toString(),
                            DownloadStore.DOC_PARTIAL, partialDocument.token, "", 0);
                    throw new UnavailableException(locationReasonAfterFailure(context, owner, location));
                } catch (RuntimeException | IOException failure) {
                    deleteInFlightSafDocument(context, owner, location, partial.toString(),
                            DownloadStore.DOC_PARTIAL, partialDocument.token, "", 0);
                    CacheLocation.Availability now = CacheLocation.inspect(context, owner, location);
                    if (!now.writable()) throw new UnavailableException(now.reason(context));
                    if (failure instanceof IOException) throw (IOException) failure;
                    throw new IOException("无法写入所选文件夹。", failure);
                }
                Writer writer = new Writer(context, owner, location, kind, null, null, partial, root, mime,
                        finalName, partialName, stream, digest);
                writer.trackedPartialToken = partialDocument.token;
                return writer;
            }
        }

        File directory = ownerDirectory(context, owner, location);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new UnavailableException(context.getString(R.string.location_reason_provider));
        }
        if (!directory.isDirectory() || !directory.canWrite()) {
            throw new UnavailableException(context.getString(R.string.location_reason_provider));
        }
        File partial = new File(directory, songId + "_original." + extension + ".part");
        File target = new File(directory, songId + "_original." + extension);
        if (partial.exists() && !partial.delete()) throw new IOException("无法准备缓存文件。");
        try {
            if (!partial.createNewFile()) throw new IOException("无法准备缓存文件。");
        } catch (SecurityException denied) {
            throw new UnavailableException(locationReasonAfterFailure(context, owner, location));
        }
        if (callback != null) callback.onPartialPath(partial.getAbsolutePath());
        try {
            OutputStream stream = new FileOutputStream(partial, false);
            return new Writer(context, owner, location, kind, partial, target, null, null, mime, finalName,
                    null, stream, null);
        } catch (FileNotFoundException failure) {
            partial.delete();
            throw new UnavailableException(locationReasonAfterFailure(context, owner, location));
        }
    }

    static String saFileName(long owner, long songId, String extension, boolean partial) {
        return "MCLite_" + owner + "_" + songId + "_original." + extension + (partial ? ".part" : "");
    }

    static String treeOwnerPrefix(long owner) {
        return "MCLite_" + owner + "_";
    }

    static File ownerDirectory(Context context, long owner, String location) {
        if (owner <= 0) throw new IllegalArgumentException("owner must be positive");
        if (CacheLocation.kind(location) == CacheLocation.KIND_EXTERNAL) {
            return new File(CacheLocation.externalBase(location), Long.toString(owner));
        }
        return CacheStorage.ownerDirectory(context, owner);
    }

    /**
     * 一次刷新/对账内的文件探测上下文：同一位置 key 的授权、卷与树根查询只做一次，后续条目复用它。
     * 只在单次短生命周期扫描内缓存，不跨用户操作/挂载变化复用，避免授权收回或拔卡后读到陈旧状态。
     */
    static final class Probe {
        private final Context context;
        private final long owner;
        private final Map<String, CacheLocation.Availability> locationStates = new HashMap<>();

        Probe(Context context, long owner) {
            this.context = context;
            this.owner = owner;
        }

        CacheLocation.Availability availability(String location) {
            String key = location == null || location.isEmpty() ? CacheLocation.INTERNAL : location;
            CacheLocation.Availability state = locationStates.get(key);
            if (state == null) {
                state = CacheLocation.inspect(context, owner, key);
                locationStates.put(key, state);
            }
            return state;
        }

        EntryState inspect(CacheEntry entry) {
            if (entry == null) return new EntryState(EntryStatus.MISSING, "");
            CacheLocation.Availability availability = availability(entry.location);
            if (!availability.readable) {
                return new EntryState(EntryStatus.LOCATION_UNAVAILABLE, availability.reason(context));
            }
            String path = entry.path;
            if (path == null || path.isEmpty() || entry.bytes <= 0) {
                return new EntryState(EntryStatus.MISSING, context.getString(R.string.cache_state_missing_file));
            }
            if (CacheLocation.kind(entry.location) == CacheLocation.KIND_TREE || path.startsWith("content://")) {
                EntryState state = inspectTreeEntry(context, entry, path);
                if (state.status == EntryStatus.MISSING) {
                    // 扫描期间拔卡/撤权/树根消失时，空的文档查询不能当作“用户删除了缓存”：
                    // 重新核对位置；若已不可读则保留索引与归属，下一轮恢复后再判断。
                    CacheLocation.Availability fresh = CacheLocation.inspect(context, owner, entry.location);
                    String locationKey = entry.location == null || entry.location.isEmpty()
                            ? CacheLocation.INTERNAL : entry.location;
                    locationStates.put(locationKey, fresh);
                    if (!fresh.readable) {
                        return new EntryState(EntryStatus.LOCATION_UNAVAILABLE, fresh.reason(context));
                    }
                }
                return state;
            }
            File file = new File(path);
            File ownerDir = ownerDirectory(context, entry.owner, entry.location);
            if (!isInside(ownerDir, file)) {
                return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_invalid_path));
            }
            if (!file.exists()) return new EntryState(EntryStatus.MISSING, context.getString(R.string.cache_state_missing_file));
            if (!file.isFile()) return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_corrupt));
            long length = file.length();
            if (length <= 0) return new EntryState(EntryStatus.MISSING, context.getString(R.string.cache_state_missing_file));
            if (length != entry.bytes) return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_corrupt));
            return new EntryState(EntryStatus.READY, "");
        }
    }

    static EntryState inspectEntry(Context context, CacheEntry entry) {
        if (entry == null) return new EntryState(EntryStatus.MISSING, "");
        return new Probe(context, entry.owner).inspect(entry);
    }

    private static EntryState inspectTreeEntry(Context context, CacheEntry entry, String path) {
        if (!isUnderTree(entry.location, path)) {
            return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_invalid_path));
        }
        Uri uri = Uri.parse(path);
        ContentResolver resolver = context.getContentResolver();
        try (Cursor cursor = resolver.query(uri, new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (cursor == null) return new EntryState(EntryStatus.IO_ERROR, "");
            if (!cursor.moveToFirst()) return new EntryState(EntryStatus.MISSING, context.getString(R.string.cache_state_missing_file));
            String name = cursor.isNull(0) ? "" : cursor.getString(0);
            if (!name.startsWith(treeOwnerPrefix(entry.owner))) {
                return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_invalid_path));
            }
            if (!cursor.isNull(1)) {
                long size = cursor.getLong(1);
                if (size <= 0) return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_corrupt));
                if (size != entry.bytes) return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_corrupt));
                return new EntryState(EntryStatus.READY, "");
            }
        } catch (SecurityException denied) {
            return new EntryState(EntryStatus.LOCATION_UNAVAILABLE, context.getString(R.string.location_reason_permission));
        } catch (RuntimeException failure) {
            return new EntryState(EntryStatus.IO_ERROR, "");
        }
        // provider 不报告大小：打开输入流读 1 字节确认可读且非空。
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) return new EntryState(EntryStatus.IO_ERROR, "");
            if (input.read() == -1) return new EntryState(EntryStatus.CORRUPT, context.getString(R.string.cache_state_corrupt));
            return new EntryState(EntryStatus.READY, "");
        } catch (SecurityException denied) {
            return new EntryState(EntryStatus.LOCATION_UNAVAILABLE, context.getString(R.string.location_reason_permission));
        } catch (FileNotFoundException missing) {
            // 元数据查询已确认文档存在；打开内容流时报告不存在属于读取失败，不能当作“已删除”去剪索引/归属。
            return new EntryState(EntryStatus.IO_ERROR, "");
        } catch (IOException | RuntimeException failure) {
            return new EntryState(EntryStatus.IO_ERROR, "");
        }
    }

    static boolean entryReadable(Context context, CacheEntry entry) {
        return inspectEntry(context, entry).ready();
    }

    static Uri playableUri(CacheEntry entry) {
        if (entry == null || entry.path == null || entry.path.isEmpty()) return null;
        if (entry.path.startsWith("content://") || entry.path.startsWith("file://")) return Uri.parse(entry.path);
        return Uri.fromFile(new File(entry.path));
    }

    private enum VerifyStatus {
        VERIFIED,
        MISSING,
        /** 旧版正式缓存无历史摘要：不能确认归属，保留文件；允许只移除缓存记录。 */
        LEGACY_UNVERIFIED,
        ORPHAN_UNVERIFIED,
        UNVERIFIED,
        UNAVAILABLE,
        IO_ERROR
    }

    private static final class VerifyResult {
        final VerifyStatus status;
        final String name;

        VerifyResult(VerifyStatus status) {
            this(status, "");
        }

        VerifyResult(VerifyStatus status, String name) {
            this.status = status;
            this.name = name == null ? "" : name;
        }
    }

    private static boolean sameEntrySnapshot(CacheEntry first, CacheEntry second) {
        return first != null && second != null
                && first.id == second.id && first.owner == second.owner && first.state == second.state
                && first.bytes == second.bytes && first.updatedAt == second.updatedAt
                && equal(first.location, second.location) && equal(first.path, second.path)
                && equal(first.partialPath, second.partialPath) && equal(first.docToken, second.docToken);
    }

    private static boolean equal(String first, String second) {
        String a = first == null ? "" : first;
        String b = second == null ? "" : second;
        return a.equals(b);
    }

    /**
     * 正式文件核验：
     *  - 只有当前缓存行唯一、DONE、owner/location/URI/token/bytes 匹配，且实际完整内容摘要与登记一致才 VERIFIED；
     *  - 旧版迁移记录没有历史摘要，一律 LEGACY_UNVERIFIED：保留磁盘文件，只允许移除缓存记录；
     *    大小与修改时间都可被外部改写，不能作为身份依据；
     *  - 元数据明确不存在且位置可读 => MISSING；查询/读取失败 => IO_ERROR；权限/挂载不可用 => UNAVAILABLE；
     *    这些状态都不得物理删除；
     *  - 同长度不同内容、空文件、大小不符、行/token 不符一律保留。
     */
    private static VerifyResult verifyFinalTrackedDocument(Context context, long owner, String location,
                                                           DownloadStore.TrackedDocument document,
                                                           CacheEntry row, List<CacheEntry> rows) {
        if (document.role != DownloadStore.DOC_FINAL || !isUnderTree(location, document.uri)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        if (row == null || row.owner != owner || row.state != CacheEntry.DONE
                || !location.equals(row.location) || row.path == null || !row.path.equals(document.uri)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        if (document.token.isEmpty()) {
            if (!row.docToken.isEmpty()) return new VerifyResult(VerifyStatus.UNVERIFIED);
        } else if (!document.token.equals(row.docToken)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        int matchingRows = 0;
        for (CacheEntry candidate : rows) {
            if (candidate.owner == owner && location.equals(candidate.location)
                    && candidate.state == CacheEntry.DONE && document.uri.equals(candidate.path)) {
                matchingRows++;
            }
        }
        if (matchingRows != 1) return new VerifyResult(VerifyStatus.UNVERIFIED);

        if (!CacheLocation.readable(context, owner, location)) {
            return new VerifyResult(VerifyStatus.UNAVAILABLE);
        }
        DocumentMeta meta = querySafDocumentMeta(context, document.uri);
        if (meta.status == DocumentMeta.PERMISSION) return new VerifyResult(VerifyStatus.UNAVAILABLE);
        if (meta.status == DocumentMeta.ERROR) {
            return new VerifyResult(CacheLocation.readable(context, owner, location)
                    ? VerifyStatus.IO_ERROR : VerifyStatus.UNAVAILABLE);
        }
        if (meta.status == DocumentMeta.MISSING) {
            return new VerifyResult(CacheLocation.readable(context, owner, location)
                    ? VerifyStatus.MISSING : VerifyStatus.UNAVAILABLE);
        }

        boolean legacy = document.token.isEmpty() && document.digest.isEmpty();
        if (legacy) {
            // 旧版无历史摘要：即使长度和 mtime 看似符合也不能证明是原缓存文件。
            // 保留磁盘文件，由调用方仅移除缓存记录/失效归属，并明确列出保留的文件名。
            return new VerifyResult(VerifyStatus.LEGACY_UNVERIFIED, meta.name);
        }

        long expectedBytes = row.bytes;
        if (expectedBytes <= 0) return new VerifyResult(VerifyStatus.UNVERIFIED);
        if (document.size >= 0 && document.size != expectedBytes) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        if (meta.size == 0) return new VerifyResult(VerifyStatus.UNVERIFIED);
        if (meta.size > 0 && meta.size != expectedBytes) return new VerifyResult(VerifyStatus.UNVERIFIED);
        if (document.digest.isEmpty() || !validDigest(document.digest)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        DocumentRead content = readSafDocumentContent(context, owner, location, document.uri, -1);
        if (content.status != EntryStatus.READY) return new VerifyResult(mapReadStatus(content.status));
        if (content.bytes != expectedBytes || !document.digest.equals(content.digest)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        return new VerifyResult(VerifyStatus.VERIFIED);
    }

    private static VerifyResult verifyFinalAgainstRows(Context context, long owner, String location,
                                                       DownloadStore.TrackedDocument document,
                                                       List<CacheEntry> rows) {
        List<CacheEntry> matches = new ArrayList<>();
        boolean referenced = false;
        for (CacheEntry row : rows) {
            if (row.owner != owner || !location.equals(row.location)) continue;
            if (row.state == CacheEntry.DONE && document.uri.equals(row.path)) matches.add(row);
            if (document.uri.equals(row.partialPath)
                    || (!document.token.isEmpty() && document.token.equals(row.docToken))) {
                referenced = true;
            }
        }
        if (matches.size() > 1) return new VerifyResult(VerifyStatus.UNVERIFIED);
        if (matches.isEmpty()) {
            return new VerifyResult(referenced ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
        }
        return verifyFinalTrackedDocument(context, owner, location, document, matches.get(0), rows);
    }

    private static VerifyResult verifyTempTrackedDocument(Context context, long owner, String location,
                                                          DownloadStore.TrackedDocument document,
                                                          List<CacheEntry> rows) {
        return verifyTempTrackedDocument(context, owner, location, document, rows, -1, "");
    }

    /**
     * 临时文件核验：角色必须为 PARTIAL；优先核对 cache 行 partial_path 的创建记录。
     * 自动删除前必须读到文件末尾并确认“实际完整长度 + 完整内容摘要”都与已记录身份一致：
     *  - 新版本有检查点时，文件必须恰好等于检查点长度且摘要一致；比检查点长、短、内容不符都保留；
     *  - 旧版本（size<0）没有可靠内容凭据，一律不自动删除；有行时保留，无行时只撤销孤儿登记；
     *  - 写入端在途文件可传入本次写入的完整长度/摘要（known*），用于提交失败回滚；仍按完整内容核对；
     *  - 元数据明确不存在且位置可读 => MISSING；查询/读取失败/权限不可用 => 保留文件与记录。
     */
    private static VerifyResult verifyTempTrackedDocument(Context context, long owner, String location,
                                                          DownloadStore.TrackedDocument document,
                                                          List<CacheEntry> rows,
                                                          long knownSize, String knownDigest) {
        if (document.role != DownloadStore.DOC_PARTIAL || !isUnderTree(location, document.uri)) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        List<CacheEntry> partialRows = new ArrayList<>();
        boolean referencedAsFinal = false;
        for (CacheEntry row : rows) {
            if (row.owner != owner || !location.equals(row.location)) continue;
            if (document.uri.equals(row.partialPath)) partialRows.add(row);
            if (document.uri.equals(row.path)
                    || (!document.token.isEmpty() && document.token.equals(row.docToken))) {
                referencedAsFinal = true;
            }
        }
        if (partialRows.size() > 1) return new VerifyResult(VerifyStatus.UNVERIFIED);
        boolean hasRow = partialRows.size() == 1;
        if (hasRow) {
            CacheEntry row = partialRows.get(0);
            if (row.state == CacheEntry.DONE || referencedAsFinal) {
                return new VerifyResult(VerifyStatus.UNVERIFIED);
            }
        } else if (referencedAsFinal) {
            return new VerifyResult(VerifyStatus.UNVERIFIED);
        }
        if (!CacheLocation.readable(context, owner, location)) {
            return new VerifyResult(VerifyStatus.UNAVAILABLE);
        }
        DocumentMeta meta = querySafDocumentMeta(context, document.uri);
        if (meta.status == DocumentMeta.PERMISSION) return new VerifyResult(VerifyStatus.UNAVAILABLE);
        if (meta.status == DocumentMeta.ERROR) {
            return new VerifyResult(CacheLocation.readable(context, owner, location)
                    ? VerifyStatus.IO_ERROR : VerifyStatus.UNAVAILABLE);
        }
        if (meta.status == DocumentMeta.MISSING) {
            return new VerifyResult(CacheLocation.readable(context, owner, location)
                    ? VerifyStatus.MISSING : VerifyStatus.UNAVAILABLE);
        }

        if (document.size < 0) {
            // 旧版（v3 及更早）临时登记没有内容检查点，不能凭 cache 行 + 路径证明文档身份。
            return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED, meta.name);
        }

        boolean known = knownSize >= 0;
        long expectedSize = known ? knownSize : document.size;
        String expectedDigest = known ? (knownDigest == null ? "" : knownDigest) : document.digest;
        if (document.token.isEmpty()) {
            return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
        }
        if (meta.size >= 0 && meta.size != expectedSize) {
            return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
        }
        if (expectedSize == 0) {
            if (!expectedDigest.isEmpty()) {
                return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
            }
            DocumentRead empty = readSafDocumentContent(context, owner, location, document.uri, -1);
            if (empty.status != EntryStatus.READY) return new VerifyResult(mapReadStatus(empty.status));
            if (empty.bytes == 0) return new VerifyResult(VerifyStatus.VERIFIED);
            return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
        }
        if (!validDigest(expectedDigest)) {
            return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
        }
        // 必须一直读到文件末尾；仅前缀一致不能证明整个文档仍属于本应用。
        DocumentRead content = readSafDocumentContent(context, owner, location, document.uri, -1);
        if (content.status != EntryStatus.READY) return new VerifyResult(mapReadStatus(content.status));
        if (content.bytes == expectedSize && expectedDigest.equals(content.digest)) {
            return new VerifyResult(VerifyStatus.VERIFIED);
        }
        return new VerifyResult(hasRow ? VerifyStatus.UNVERIFIED : VerifyStatus.ORPHAN_UNVERIFIED);
    }

    private static VerifyStatus mapReadStatus(EntryStatus status) {
        if (status == EntryStatus.MISSING) return VerifyStatus.MISSING;
        if (status == EntryStatus.LOCATION_UNAVAILABLE) return VerifyStatus.UNAVAILABLE;
        if (status == EntryStatus.IO_ERROR) return VerifyStatus.IO_ERROR;
        return VerifyStatus.UNVERIFIED;
    }

    private static boolean validDigest(String digest) {
        if (digest == null || digest.length() != 64) return false;
        for (int i = 0; i < digest.length(); i++) {
            char c = digest.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * 调用前必须已通过 verify* 核验或确认 MISSING；删除成功或 provider 明确报告不存在后，
     * 仅按原归属的完整字段 CAS 解除登记。失败/未知时保留文件与登记。
     */
    private static boolean deleteVerifiedSafDocument(Context context, long owner, String location,
                                                     DownloadStore.TrackedDocument document) {
        boolean gone;
        try {
            Uri uri = Uri.parse(document.uri);
            boolean deleted = DocumentsContract.deleteDocument(context.getContentResolver(), uri);
            if (deleted) {
                gone = true;
            } else {
                DocumentMeta meta = querySafDocumentMeta(context, document.uri);
                gone = meta.status == DocumentMeta.MISSING
                        && CacheLocation.readable(context, owner, location);
            }
        } catch (FileNotFoundException missing) {
            DocumentMeta meta = querySafDocumentMeta(context, document.uri);
            gone = meta.status == DocumentMeta.MISSING && CacheLocation.readable(context, owner, location);
        } catch (RuntimeException failure) {
            return false;
        }
        if (!gone) return false;
        try {
            DownloadStore.get(context).untrackSafDocumentExact(owner, location, document.uri, document.role,
                    document.token, document.size, document.digest);
        } catch (RuntimeException ignored) {
            // 文件已确认删除；解除登记失败由后续孤儿对账收敛，不会继续删除其它文件。
        }
        return true;
    }

    private static void untrackExactQuietly(DownloadStore store, long owner, String location,
                                            DownloadStore.TrackedDocument document) {
        try {
            store.untrackSafDocumentExact(owner, location, document.uri, document.role,
                    document.token, document.size, document.digest);
        } catch (RuntimeException ignored) {
            // 保留待下次清理；不删除任何文件。
        }
    }

    /** 已确认文档不存在：只按原归属完整字段 CAS 撤销过期登记，不调用 deleteDocument。 */
    private static boolean untrackExpiredSafDocument(Context context, long owner, String location,
                                                     DownloadStore.TrackedDocument document) {
        try {
            return DownloadStore.get(context).untrackSafDocumentExact(owner, location, document.uri,
                    document.role, document.token, document.size, document.digest);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /** 对调用方已知完整内容的在途文档重新读取到 EOF，长度与 SHA-256 都匹配才 VERIFIED。 */
    private static VerifyResult verifyKnownContent(Context context, long owner, String location,
                                                   String uri, long expectedSize, String expectedDigest) {
        if (expectedSize < 0) return new VerifyResult(VerifyStatus.UNVERIFIED);
        if (expectedSize == 0) {
            if (expectedDigest != null && !expectedDigest.isEmpty()) {
                return new VerifyResult(VerifyStatus.UNVERIFIED);
            }
            DocumentRead empty = readSafDocumentContent(context, owner, location, uri, -1);
            if (empty.status != EntryStatus.READY) return new VerifyResult(mapReadStatus(empty.status));
            return new VerifyResult(empty.bytes == 0 ? VerifyStatus.VERIFIED : VerifyStatus.UNVERIFIED);
        }
        if (!validDigest(expectedDigest)) return new VerifyResult(VerifyStatus.UNVERIFIED);
        DocumentRead content = readSafDocumentContent(context, owner, location, uri, -1);
        if (content.status != EntryStatus.READY) return new VerifyResult(mapReadStatus(content.status));
        return new VerifyResult(content.bytes == expectedSize && expectedDigest.equals(content.digest)
                ? VerifyStatus.VERIFIED : VerifyStatus.UNVERIFIED);
    }

    /** 在途清理只允许 VERIFIED -> 物理删除；MISSING -> 仅撤销过期登记；其余保留文件与登记。 */
    private static boolean finishInFlightCleanup(Context context, long owner, String location,
                                                 DownloadStore.TrackedDocument document, VerifyResult check) {
        if (check.status == VerifyStatus.VERIFIED) {
            return deleteVerifiedSafDocument(context, owner, location, document);
        }
        if (check.status == VerifyStatus.MISSING) {
            return untrackExpiredSafDocument(context, owner, location, document);
        }
        return false;
    }

    /**
     * 清理 Writer 本次刚创建/改名得到的文档（下载失败、取消、提交校验失败）：
     * 只处理 token 仍匹配、未被 DONE 行引用的在途记录；必须读到 EOF 并核对完整长度 + 摘要。
     * 未提供可靠完整身份、读取失败、内容变化均保留文件；确认不存在时仅撤销登记，不调用删除接口。
     */
    private static boolean deleteInFlightSafDocument(Context context, long owner, String location, String uri,
                                                     int role, String token, String expectedDigest, long expectedSize) {
        if (uri == null || uri.isEmpty() || token == null || token.isEmpty() || !isUnderTree(location, uri)) {
            return false;
        }
        synchronized (SAF_OWNERSHIP_LOCK) {
            DownloadStore store;
            DownloadStore.TrackedDocument document;
            List<CacheEntry> rows;
            try {
                store = DownloadStore.get(context);
                document = store.findTrackedSafDocument(owner, location, uri);
                rows = store.entriesForLocation(owner, location);
            } catch (RuntimeException failure) {
                return false;
            }
            if (document == null || document.role != role || !token.equals(document.token)) return false;
            if (role == DownloadStore.DOC_FINAL) {
                for (CacheEntry row : rows) {
                    if (row.state == CacheEntry.DONE && (uri.equals(row.path) || token.equals(row.docToken))) {
                        return false;
                    }
                }
                VerifyResult known = verifyKnownContent(context, owner, location, uri,
                        expectedSize, expectedDigest);
                return finishInFlightCleanup(context, owner, location, document, known);
            }
            VerifyResult check = verifyTempTrackedDocument(context, owner, location, document, rows,
                    expectedSize >= 0 ? expectedSize : -1, expectedSize >= 0 ? expectedDigest : "");
            boolean cleaned = finishInFlightCleanup(context, owner, location, document, check);
            if (cleaned) clearMissingPartialPaths(store, owner, rows, uri);
            return cleaned;
        }
    }

    /**
     * 删除一条已记录的缓存（含临时文件）；返回调用方是否可安全移除缓存记录：
     * 文件已删除或确认不存在，或旧版无摘要文件已保留且仅允许移除记录。UI 使用 deleteEntryChecked 获取详情。
     */
    static boolean deleteEntry(Context context, long owner, CacheEntry entry) {
        return deleteEntryChecked(context, owner, entry).ok;
    }

    static DeleteResult deleteEntryChecked(Context context, long owner, CacheEntry entry) {
        if (entry == null || entry.owner != owner) {
            return new DeleteResult(false, context.getString(R.string.cache_delete_snapshot_changed), false);
        }
        if (CacheLocation.kind(entry.location) == CacheLocation.KIND_TREE) {
            synchronized (SAF_OWNERSHIP_LOCK) {
                return deleteTreeEntryChecked(context, owner, entry);
            }
        }
        if (entry.state == CacheEntry.RUNNING) {
            return new DeleteResult(false, context.getString(R.string.cache_no_action), false);
        }
        boolean ok = true;
        if (entry.partialPath != null && !entry.partialPath.isEmpty()) {
            ok = deleteOwnedPath(context, owner, entry.location, entry.partialPath, true);
        }
        if (entry.path != null && !entry.path.isEmpty()) {
            ok &= deleteOwnedPath(context, owner, entry.location, entry.path, false);
        }
        return ok ? DeleteResult.success()
                : new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
    }

    private static DeleteResult deleteTreeEntryChecked(Context context, long owner, CacheEntry entry) {
        CacheLocation.Availability availability = CacheLocation.inspect(context, owner, entry.location);
        if (!availability.readable) {
            return new DeleteResult(false,
                    context.getString(R.string.cache_delete_unavailable_toast, availability.reason(context)), false);
        }
        DownloadStore store;
        CacheEntry current;
        List<CacheEntry> rows;
        try {
            store = DownloadStore.get(context);
            current = store.find(owner, entry.id);
            rows = store.entriesForLocation(owner, entry.location);
        } catch (RuntimeException failure) {
            return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
        }
        if (current == null || !sameEntrySnapshot(current, entry)) {
            return new DeleteResult(false, context.getString(R.string.cache_delete_snapshot_changed), false);
        }
        if (current.state == CacheEntry.RUNNING) {
            return new DeleteResult(false, context.getString(R.string.cache_no_action), false);
        }
        String path = current.path == null ? "" : current.path;
        String partialPath = current.partialPath == null ? "" : current.partialPath;
        if (!partialPath.isEmpty()) {
            DownloadStore.TrackedDocument partialDoc;
            try {
                partialDoc = store.findTrackedSafDocument(owner, entry.location, partialPath);
            } catch (RuntimeException failure) {
                partialDoc = null;
            }
            if (partialDoc == null) {
                return new DeleteResult(false, context.getString(R.string.cache_delete_ownership_unverified), true);
            }
            VerifyResult partialCheck = verifyTempTrackedDocument(context, owner, entry.location, partialDoc, rows);
            if (partialCheck.status == VerifyStatus.VERIFIED) {
                if (!deleteVerifiedSafDocument(context, owner, entry.location, partialDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
            } else if (partialCheck.status == VerifyStatus.MISSING) {
                // 已确认不存在：只撤销过期登记，不向 provider 发起删除请求。
                if (!untrackExpiredSafDocument(context, owner, entry.location, partialDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
            } else if (partialCheck.status == VerifyStatus.UNVERIFIED
                    && current.state != CacheEntry.DONE && path.isEmpty()
                    && isLegacyTempDocument(partialDoc)
                    && hasSinglePendingPartialRow(rows, owner, entry.location, partialDoc.uri, partialDoc.token)) {
                // 旧版临时文件无可靠内容凭据：不物理删除；用户显式取消该 pending 任务时保留文件，
                // 仅移除缓存记录/失效归属，让重试能分配新文档。
                if (!untrackExpiredSafDocument(context, owner, entry.location, partialDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
                return DeleteResult.legacyRecordOnly(retainedFileName(partialCheck, partialDoc.uri));
            } else {
                return deleteFailure(context, owner, entry.location, partialCheck);
            }
        }
        if (current.state == CacheEntry.DONE && !path.isEmpty()) {
            DownloadStore.TrackedDocument finalDoc;
            try {
                finalDoc = store.findTrackedSafDocument(owner, entry.location, path);
            } catch (RuntimeException failure) {
                finalDoc = null;
            }
            if (finalDoc == null) {
                return new DeleteResult(false, context.getString(R.string.cache_delete_ownership_unverified), true);
            }
            VerifyResult finalCheck = verifyFinalTrackedDocument(context, owner, entry.location, finalDoc, current, rows);
            if (finalCheck.status == VerifyStatus.VERIFIED) {
                if (!deleteVerifiedSafDocument(context, owner, entry.location, finalDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
            } else if (finalCheck.status == VerifyStatus.MISSING) {
                // 文件已确认不存在：仅撤销过期登记；调用方随后按快照移除索引，不调用物理删除。
                if (!untrackExpiredSafDocument(context, owner, entry.location, finalDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
            } else if (finalCheck.status == VerifyStatus.LEGACY_UNVERIFIED) {
                // 旧版无历史摘要：始终保留磁盘文件，只允许移除缓存记录/失效归属，并告知保留的文件名。
                if (!untrackExpiredSafDocument(context, owner, entry.location, finalDoc)) {
                    return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
                }
                return DeleteResult.legacyRecordOnly(retainedFileName(finalCheck, finalDoc.uri));
            } else {
                return deleteFailure(context, owner, entry.location, finalCheck);
            }
        } else if (current.state == CacheEntry.DONE && !partialPath.isEmpty()) {
            // DONE 行残留 partial_path 视为身份不完整：不猜测、不删除。
            return new DeleteResult(false, context.getString(R.string.cache_delete_ownership_unverified), true);
        } else if (current.state != CacheEntry.DONE && !path.isEmpty()) {
            // 非 DONE 行不应持有最终文件；无法用 DONE 行核实时保留文件并提示。
            return new DeleteResult(false, context.getString(R.string.cache_delete_ownership_unverified), true);
        }
        return DeleteResult.success();
    }

    private static DeleteResult deleteFailure(Context context, long owner, String location, VerifyResult check) {
        if (check.status == VerifyStatus.UNAVAILABLE) {
            String reason = CacheLocation.inspect(context, owner, location).reason(context);
            return new DeleteResult(false,
                    context.getString(R.string.cache_delete_unavailable_toast, reason), false);
        }
        if (check.status == VerifyStatus.UNVERIFIED || check.status == VerifyStatus.ORPHAN_UNVERIFIED
                || check.status == VerifyStatus.IO_ERROR || check.status == VerifyStatus.LEGACY_UNVERIFIED) {
            return new DeleteResult(false, context.getString(R.string.cache_delete_ownership_unverified), true);
        }
        return new DeleteResult(false, context.getString(R.string.cache_delete_failed), false);
    }

    /**
     * 删除本应用创建、属于当前账号的文件。自选目录必须命中 cache_docs 并核实当前行/内容身份；
     * 仅有同名前缀而没有登记的文件一律拒绝并保留。文件型位置仍限制在本账号应用目录内。
     */
    static boolean deleteOwnedPath(Context context, long owner, String location, String path, boolean partial) {
        if (path == null || path.isEmpty()) return true;
        CacheLocation.Availability availability = CacheLocation.inspect(context, owner, location);
        if (!availability.readable) return false;
        int kind = CacheLocation.kind(location);
        if (kind == CacheLocation.KIND_TREE || path.startsWith("content://")) {
            if (!isUnderTree(location, path)) return false;
            synchronized (SAF_OWNERSHIP_LOCK) {
                DownloadStore store;
                DownloadStore.TrackedDocument document;
                List<CacheEntry> rows;
                try {
                    store = DownloadStore.get(context);
                    document = store.findTrackedSafDocument(owner, location, path);
                    rows = store.entriesForLocation(owner, location);
                } catch (RuntimeException failure) {
                    return false;
                }
                if (document == null) return false;
                VerifyResult check = partial
                        ? verifyTempTrackedDocument(context, owner, location, document, rows)
                        : verifyFinalAgainstRows(context, owner, location, document, rows);
                if (check.status == VerifyStatus.VERIFIED) {
                    return deleteVerifiedSafDocument(context, owner, location, document);
                }
                if (check.status == VerifyStatus.MISSING) {
                    return untrackExpiredSafDocument(context, owner, location, document);
                }
                if (check.status == VerifyStatus.ORPHAN_UNVERIFIED) {
                    untrackExactQuietly(store, owner, location, document);
                }
                return false;
            }
        }
        File ownerDir = ownerDirectory(context, owner, location);
        File file = new File(path);
        if (!isInside(ownerDir, file)) return false;
        if (!file.exists()) return true;
        if (file.isDirectory()) return false;
        return file.delete();
    }

    /** 清空某个位置下当前账号的全部缓存；失败条目返回给调用方保留索引。 */
    static ClearOutcome clearLocationChecked(Context context, long owner, String location, List<CacheEntry> entries) {
        List<CacheEntry> group = new ArrayList<>();
        if (entries != null) {
            for (CacheEntry entry : entries) {
                if (entry.owner == owner && location.equals(entry.location)) group.add(entry);
            }
        }
        CacheLocation.Availability availability = CacheLocation.inspect(context, owner, location);
        if (!availability.readable) {
            List<Long> failed = new ArrayList<>();
            for (CacheEntry entry : group) failed.add(entry.id);
            return new ClearOutcome(failed, false);
        }
        if (CacheLocation.kind(location) == CacheLocation.KIND_TREE) {
            synchronized (SAF_OWNERSHIP_LOCK) {
                return clearTreeLocationChecked(context, owner, location, group);
            }
        }
        File ownerDir = ownerDirectory(context, owner, location);
        File[] children = ownerDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isFile()) child.delete();
            }
        }
        // 只删除空目录；如果还有子目录/未知文件则保留，绝不递归。
        ownerDir.delete();
        List<Long> failed = new ArrayList<>();
        for (CacheEntry entry : group) {
            if (entry.path == null || entry.path.isEmpty()) continue;
            EntryState state = inspectEntry(context, entry);
            if (state.status != EntryStatus.MISSING && state.status != EntryStatus.LOCATION_UNAVAILABLE) {
                failed.add(entry.id);
            }
        }
        return new ClearOutcome(failed, false);
    }

    private static ClearOutcome clearTreeLocationChecked(Context context, long owner, String location,
                                                         List<CacheEntry> group) {
        DownloadStore store;
        List<DownloadStore.TrackedDocument> tracked;
        List<CacheEntry> rows;
        try {
            store = DownloadStore.get(context);
            tracked = store.trackedSafDocuments(owner, location, 0);
            rows = store.entriesForLocation(owner, location);
        } catch (RuntimeException failure) {
            List<Long> failed = new ArrayList<>();
            for (CacheEntry entry : group) failed.add(entry.id);
            return new ClearOutcome(failed, false);
        }
        Set<Long> groupIds = new HashSet<>();
        Map<Long, CacheEntry> groupById = new HashMap<>();
        for (CacheEntry entry : group) {
            groupIds.add(entry.id);
            groupById.put(entry.id, entry);
        }
        // 已完成处理的 URI：物理删除成功、确认不存在后撤销登记，或旧版仅移除记录但保留文件。
        Set<String> released = new HashSet<>();
        Set<Long> failedIds = new HashSet<>();
        boolean ownershipUnverified = false;
        List<String> legacyRetainedFiles = new ArrayList<>();
        // DONE 行仍残留 partial_path 时身份不完整：与单删一致，保留文件/归属与记录，不猜测删除。
        for (CacheEntry entry : group) {
            if (entry.state == CacheEntry.DONE && entry.partialPath != null && !entry.partialPath.isEmpty()) {
                failedIds.add(entry.id);
                ownershipUnverified = true;
            }
        }
        for (DownloadStore.TrackedDocument document : tracked) {
            if (!isUnderTree(location, document.uri)) continue;
            // 本次清空只处理调用方快照中仍保持原样的行；并发完成/重试产生的新行留给下次刷新/清空，
            // 不在旧快照的清理里删除新文件或撤销新归属。
            boolean skipBecauseRowOutsideSnapshot = false;
            for (CacheEntry row : rows) {
                boolean references = document.uri.equals(row.path) || document.uri.equals(row.partialPath)
                        || (!document.token.isEmpty() && document.token.equals(row.docToken));
                if (!references) continue;
                CacheEntry snapshot = groupById.get(row.id);
                if (snapshot == null || !sameEntrySnapshot(row, snapshot)) {
                    skipBecauseRowOutsideSnapshot = true;
                    break;
                }
                if (snapshot.state == CacheEntry.DONE && snapshot.partialPath != null
                        && !snapshot.partialPath.isEmpty()) {
                    skipBecauseRowOutsideSnapshot = true;
                    break;
                }
            }
            if (skipBecauseRowOutsideSnapshot) continue;
            VerifyResult check;
            if (document.role == DownloadStore.DOC_FINAL) {
                check = verifyFinalAgainstRows(context, owner, location, document, rows);
                if (check.status == VerifyStatus.VERIFIED) {
                    if (deleteVerifiedSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                    } else {
                        markFinalRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                } else if (check.status == VerifyStatus.MISSING) {
                    // 已确认不存在：绝不调用 deleteDocument，只撤销过期登记并允许调用方移除索引。
                    if (untrackExpiredSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                    } else {
                        markFinalRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                } else if (check.status == VerifyStatus.LEGACY_UNVERIFIED) {
                    // 旧版没有历史摘要：保留磁盘文件，只移除归属/索引；明确记录被保留的文件名。
                    if (untrackExpiredSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                        legacyRetainedFiles.add(retainedFileName(check, document.uri));
                    } else {
                        markFinalRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                    ownershipUnverified = true;
                } else if (check.status == VerifyStatus.ORPHAN_UNVERIFIED) {
                    ownershipUnverified = true;
                    if (!document.token.isEmpty() && validDigest(document.digest)
                            && hasRunningRow(rows, owner, location)) {
                        // commit 已完成但 finishDone 尚未写入 DONE 行的窗口：本成品可能是某个 RUNNING 行即将绑定的文件。
                        // 不得按孤儿撤销归属，否则 finishDone 只能写出无 token 的 DONE 行而永久无法清理。
                        markRunningRowsFailed(rows, groupIds, failedIds, owner, location);
                    } else {
                        // 无行引用的旧登记：仅撤销失效归属，保留磁盘文件；CAS 失败则保留登记待下次清理。
                        boolean untracked = untrackExpiredSafDocument(context, owner, location, document);
                        if (untracked && isLegacyFinalDocument(document)) {
                            legacyRetainedFiles.add(retainedFileName(check, document.uri));
                        }
                    }
                } else {
                    markFinalRowsFailed(rows, groupIds, failedIds, document.uri);
                    if (check.status == VerifyStatus.UNVERIFIED || check.status == VerifyStatus.IO_ERROR) {
                        ownershipUnverified = true;
                    }
                }
            } else {
                check = verifyTempTrackedDocument(context, owner, location, document, rows);
                if (check.status == VerifyStatus.VERIFIED) {
                    if (deleteVerifiedSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                    } else {
                        markPartialRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                } else if (check.status == VerifyStatus.MISSING) {
                    if (untrackExpiredSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                    } else {
                        markPartialRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                } else if (check.status == VerifyStatus.ORPHAN_UNVERIFIED) {
                    ownershipUnverified = true;
                    boolean untracked = untrackExpiredSafDocument(context, owner, location, document);
                    if (untracked && isLegacyTempDocument(document)) {
                        legacyRetainedFiles.add(retainedFileName(check, document.uri));
                    }
                } else if (check.status == VerifyStatus.UNVERIFIED
                        && isLegacyTempDocument(document)
                        && hasSinglePendingPartialRow(rows, owner, location, document.uri, document.token)) {
                    // 旧版临时文件无内容凭据：不能物理删除；用户显式清空时保留文件，仅移除对应任务/归属记录。
                    // 自动启动清理不走此分支，仍保留文件与任务等待重排。
                    if (untrackExpiredSafDocument(context, owner, location, document)) {
                        released.add(document.uri);
                        legacyRetainedFiles.add(retainedFileName(check, document.uri));
                    } else {
                        markPartialRowsFailed(rows, groupIds, failedIds, document.uri);
                    }
                    ownershipUnverified = true;
                } else {
                    markPartialRowsFailed(rows, groupIds, failedIds, document.uri);
                    if (check.status == VerifyStatus.UNVERIFIED || check.status == VerifyStatus.IO_ERROR) {
                        ownershipUnverified = true;
                    }
                }
            }
        }
        List<Long> failed = new ArrayList<>();
        for (CacheEntry entry : group) {
            boolean ok = failedIds.contains(entry.id);
            if (!ok && entry.path != null && !entry.path.isEmpty()) ok = !released.contains(entry.path);
            if (!ok && entry.partialPath != null && !entry.partialPath.isEmpty()) {
                ok = !released.contains(entry.partialPath);
            }
            if (ok) failed.add(entry.id);
        }
        return new ClearOutcome(failed, ownershipUnverified, legacyRetainedFiles);
    }

    static List<Long> clearLocation(Context context, long owner, String location, List<CacheEntry> entries) {
        return clearLocationChecked(context, owner, location, entries).failed;
    }

    /**
     * 清理上次中断留下的临时文件。自选目录只清理 cache_docs 中登记为当前账号的精确临时 URI；
     * 数据库中没有登记的文件（即使同名、同前缀、同 .part 后缀）一律保留。文件型应用目录保持目录内清理。
     */
    static void cleanupPartials(Context context, long owner, List<CacheEntry> entries) {
        if (entries == null) return;
        Map<String, List<CacheEntry>> byLocation = new LinkedHashMap<>();
        for (CacheEntry entry : entries) {
            if (entry.owner != owner) continue;
            byLocation.computeIfAbsent(entry.location, key -> new ArrayList<>()).add(entry);
        }
        for (Map.Entry<String, List<CacheEntry>> group : byLocation.entrySet()) {
            String location = group.getKey();
            CacheLocation.Availability availability = CacheLocation.inspect(context, owner, location);
            if (!availability.readable) continue;
            if (CacheLocation.kind(location) == CacheLocation.KIND_TREE) {
                cleanupTrackedPartials(context, owner, location);
                continue;
            }
            for (CacheEntry entry : group.getValue()) {
                if (entry.partialPath != null && !entry.partialPath.isEmpty()) {
                    deleteOwnedPath(context, owner, location, entry.partialPath, true);
                }
            }
            File ownerDir = ownerDirectory(context, owner, location);
            File[] files = ownerDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isFile() && file.getName().endsWith(".part")) file.delete();
                }
            }
        }
    }

    /** 清理某个位置下已登记的临时文档；自选目录不再扫描目录或按前缀兜底。 */
    static void cleanupLocationPartials(Context context, long owner, String location) {
        CacheLocation.Availability availability = CacheLocation.inspect(context, owner, location);
        if (!availability.readable) return;
        if (CacheLocation.kind(location) == CacheLocation.KIND_TREE) {
            cleanupTrackedPartials(context, owner, location);
            return;
        }
        File ownerDir = ownerDirectory(context, owner, location);
        File[] files = ownerDir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && file.getName().endsWith(".part")) file.delete();
            }
        }
    }

    private static void cleanupTrackedPartials(Context context, long owner, String location) {
        synchronized (SAF_OWNERSHIP_LOCK) {
            DownloadStore store;
            List<DownloadStore.TrackedDocument> partials;
            List<CacheEntry> rows;
            try {
                store = DownloadStore.get(context);
                partials = store.trackedSafDocuments(owner, location, DownloadStore.DOC_PARTIAL);
                rows = store.entriesForLocation(owner, location);
            } catch (RuntimeException failure) {
                return;
            }
            for (DownloadStore.TrackedDocument partial : partials) {
                if (!isUnderTree(location, partial.uri)) continue;
                VerifyResult check = verifyTempTrackedDocument(context, owner, location, partial, rows);
                if (check.status == VerifyStatus.VERIFIED) {
                    if (deleteVerifiedSafDocument(context, owner, location, partial)) {
                        clearMissingPartialPaths(store, owner, rows, partial.uri);
                    }
                } else if (check.status == VerifyStatus.MISSING) {
                    // 已确认不存在：只撤销过期登记/清理过期的 partial_path，绝不调用 deleteDocument。
                    if (untrackExpiredSafDocument(context, owner, location, partial)) {
                        clearMissingPartialPaths(store, owner, rows, partial.uri);
                    }
                } else if (check.status == VerifyStatus.ORPHAN_UNVERIFIED) {
                    // 无创建记录且身份无法核实的孤儿登记：只撤销失效归属，绝不删除可能被替换的文件。
                    untrackExactQuietly(store, owner, location, partial);
                }
            }
        }
    }

    /** 临时文档已删除/确认不存在后，清理仍指向该 URI 的过期 partial_path（按完整行快照 CAS）。 */
    private static void clearMissingPartialPaths(DownloadStore store, long owner, List<CacheEntry> rows,
                                                 String uri) {
        for (CacheEntry row : rows) {
            if (row.state == CacheEntry.DONE || row.owner != owner) continue;
            if (uri.equals(row.partialPath) && !uri.equals(row.path)) {
                store.clearPartialPathIfUnchanged(owner, row);
            }
        }
    }

    private static void markFinalRowsFailed(List<CacheEntry> rows, Set<Long> groupIds, Set<Long> failedIds,
                                            String uri) {
        for (CacheEntry row : rows) {
            if (row.state == CacheEntry.DONE && uri.equals(row.path) && groupIds.contains(row.id)) {
                failedIds.add(row.id);
            }
        }
    }

    private static void markPartialRowsFailed(List<CacheEntry> rows, Set<Long> groupIds, Set<Long> failedIds,
                                              String uri) {
        for (CacheEntry row : rows) {
            if (uri.equals(row.partialPath) && groupIds.contains(row.id)) failedIds.add(row.id);
        }
    }

    private static boolean hasRunningRow(List<CacheEntry> rows, long owner, String location) {
        for (CacheEntry row : rows) {
            if (row.owner == owner && location.equals(row.location) && row.state == CacheEntry.RUNNING) {
                return true;
            }
        }
        return false;
    }

    /**
     * 保留在途最终文档归属时，任何仍在 RUNNING 的缓存行都不能被这次清空当作已清除；
     * 特别是复制回退会提前清掉 partial_path，不能仅凭路径为空就移除运行中任务。
     */
    private static void markRunningRowsFailed(List<CacheEntry> rows, Set<Long> groupIds, Set<Long> failedIds,
                                              long owner, String location) {
        for (CacheEntry row : rows) {
            if (row.owner == owner && location.equals(row.location) && row.state == CacheEntry.RUNNING
                    && groupIds.contains(row.id)) {
                failedIds.add(row.id);
            }
        }
    }

    /** 旧版临时登记只有在唯一关联行仍是普通 pending 任务（不是 DONE、未引用最终路径/token）时才可仅移除记录。 */
    private static boolean hasSinglePendingPartialRow(List<CacheEntry> rows, long owner, String location,
                                                      String uri, String token) {
        int references = 0;
        for (CacheEntry row : rows) {
            if (row.owner != owner || !location.equals(row.location)) continue;
            boolean pathRef = uri.equals(row.path);
            boolean tokenRef = !token.isEmpty() && token.equals(row.docToken);
            boolean partialRef = uri.equals(row.partialPath);
            if (!pathRef && !tokenRef && !partialRef) continue;
            references++;
            if (row.state == CacheEntry.DONE || pathRef || tokenRef) return false;
        }
        return references == 1;
    }

    private static boolean isLegacyFinalDocument(DownloadStore.TrackedDocument document) {
        return document.token.isEmpty() && document.digest.isEmpty();
    }

    private static boolean isLegacyTempDocument(DownloadStore.TrackedDocument document) {
        return document.size < 0 && document.digest.isEmpty();
    }

    private static String retainedFileName(VerifyResult check, String uri) {
        if (check != null && check.name != null && !check.name.isEmpty()) return check.name;
        try {
            String id = DocumentsContract.getDocumentId(Uri.parse(uri));
            int slash = id.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < id.length()) return id.substring(slash + 1);
            if (!id.isEmpty()) return id;
        } catch (RuntimeException ignored) {
            // 回退到 URI 本身，至少让用户知道保留了哪个条目。
        }
        return uri == null ? "" : uri;
    }

    static long freeBytes(Context context, long owner, String location) {
        return CacheLocation.freeBytes(context, owner, location);
    }

    static boolean isUnderTree(String location, String path) {
        Uri treeUri = CacheLocation.treeUri(location);
        if (treeUri == null || path == null || !path.startsWith("content://")) return false;
        try {
            Uri document = Uri.parse(path);
            if (!treeUri.getAuthority().equals(document.getAuthority())) return false;
            return path.startsWith(treeUri.toString() + "/");
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String locationReasonAfterFailure(Context context, long owner, String location) {
        CacheLocation.Availability now = CacheLocation.inspect(context, owner, location);
        return now.writable() ? context.getString(R.string.location_reason_provider) : now.reason(context);
    }

    private static boolean isInside(File directory, File file) {
        if (directory == null || file == null) return false;
        try {
            String root = directory.getCanonicalPath() + File.separator;
            String target = file.getCanonicalPath();
            return target.startsWith(root);
        } catch (IOException invalid) {
            return false;
        }
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance(SHA_256);
        } catch (NoSuchAlgorithmException failure) {
            throw new IOException("无法初始化内容校验。", failure);
        }
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) return "";
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            out[i * 2] = digits[value >>> 4];
            out[i * 2 + 1] = digits[value & 0x0F];
        }
        return new String(out);
    }

    private static final class DocumentMeta {
        static final int MISSING = 0;
        static final int PRESENT = 1;
        static final int PERMISSION = 2;
        static final int ERROR = 3;

        int status = ERROR;
        long size = -1;
        String name = "";
    }

    private static DocumentMeta querySafDocumentMeta(Context context, String uri) {
        DocumentMeta meta = new DocumentMeta();
        try (Cursor cursor = context.getContentResolver().query(Uri.parse(uri), new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (cursor == null) return meta;
            if (!cursor.moveToFirst()) {
                meta.status = DocumentMeta.MISSING;
                return meta;
            }
            meta.status = DocumentMeta.PRESENT;
            meta.name = cursor.isNull(0) ? "" : cursor.getString(0);
            meta.size = cursor.isNull(1) ? -1 : cursor.getLong(1);
            return meta;
        } catch (SecurityException denied) {
            meta.status = DocumentMeta.PERMISSION;
            return meta;
        } catch (RuntimeException failure) {
            return meta;
        }
    }

    private static final class DocumentRead {
        final EntryStatus status;
        final long bytes;
        final String digest;

        DocumentRead(EntryStatus status, long bytes, String digest) {
            this.status = status;
            this.bytes = bytes;
            this.digest = digest == null ? "" : digest;
        }
    }

    /** 明确区分“确实不存在”与权限/挂载/查询异常；空文档也会读出 bytes=0，由调用方按不匹配处理。 */
    private static DocumentRead readSafDocumentContent(Context context, long owner, String location,
                                                       String uri, long maxBytes) {
        if (!CacheLocation.readable(context, owner, location)) {
            return new DocumentRead(EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        }
        DocumentMeta meta = querySafDocumentMeta(context, uri);
        if (meta.status == DocumentMeta.PERMISSION) {
            return new DocumentRead(EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        }
        if (meta.status == DocumentMeta.ERROR) {
            return new DocumentRead(CacheLocation.readable(context, owner, location)
                    ? EntryStatus.IO_ERROR : EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        }
        if (meta.status == DocumentMeta.MISSING) {
            return new DocumentRead(CacheLocation.readable(context, owner, location)
                    ? EntryStatus.MISSING : EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        }
        MessageDigest digest = null;
        try {
            digest = newSha256();
        } catch (IOException failure) {
            return new DocumentRead(EntryStatus.IO_ERROR, 0, "");
        }
        long total = 0;
        try (InputStream input = context.getContentResolver().openInputStream(Uri.parse(uri))) {
            if (input == null) return new DocumentRead(EntryStatus.IO_ERROR, 0, "");
            byte[] buffer = new byte[32 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read == 0) continue;
                if (maxBytes >= 0 && total + read > maxBytes) {
                    int keep = (int) Math.max(0, maxBytes - total);
                    if (keep > 0) digest.update(buffer, 0, keep);
                    total = maxBytes + 1;
                    break;
                }
                digest.update(buffer, 0, read);
                total += read;
            }
        } catch (SecurityException denied) {
            return new DocumentRead(EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        } catch (FileNotFoundException missing) {
            // 查询已确认元数据存在；随后打开/读取内容流报告不存在属于读取失败，保留文件与记录待重试。
            return new DocumentRead(CacheLocation.readable(context, owner, location)
                    ? EntryStatus.IO_ERROR : EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        } catch (IOException | RuntimeException failure) {
            return new DocumentRead(CacheLocation.readable(context, owner, location)
                    ? EntryStatus.IO_ERROR : EntryStatus.LOCATION_UNAVAILABLE, 0, "");
        }
        return new DocumentRead(EntryStatus.READY, total, hex(digest.digest()));
    }

    private static long queryDocumentSize(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getLong(0);
        } catch (RuntimeException ignored) {
            // provider 不报告大小时返回 -1。
        }
        return -1;
    }

}
