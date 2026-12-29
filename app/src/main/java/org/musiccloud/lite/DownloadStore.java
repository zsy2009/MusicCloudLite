package org.musiccloud.lite;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 离线缓存队列与索引（数据库 v4）。
 * 状态流转：QUEUED → RUNNING → DONE / FAILED；无 Wi-Fi/目标位置不可用时进入 WAITING_WIFI / WAITING_STORAGE。
 * 1.1.0 起新任务固定请求 original；旧版 DONE（含低音质）原样保留，不清库不改写。
 * 1.0.0 的 v1 数据库在本类 onUpgrade 中原地 ALTER 加列并新增 cache_assets 表，不重建、不删行。
 * 1.1.1 起新增 cache_docs：只记录本应用在自选 SAF 目录中创建/改名得到的精确文档 URI，
 * 删除操作必须命中该归属记录，禁止按文件名前缀推断归属。
 * 1.1.2 起 cache_docs 增加一次性 token、最终大小与内容 SHA-256（临时文档记录已写入前缀的检查点），
 * cache.doc_token 关联当前 DONE 行的文档身份；删除/清空前须核对行、归属、token 与当前文件内容。
 */
final class DownloadStore extends SQLiteOpenHelper {
    static final int ENQUEUE_ACTIVE = 0;
    static final int ENQUEUE_ADDED = 1;
    static final int ENQUEUE_REQUEUED = 2;
    static final int ENQUEUE_DONE = 3;
    /** 已有完整原声记录，但所在位置（SD 卡/授权）当前不可用；不重复下载、不写回内置。 */
    static final int ENQUEUE_UNAVAILABLE = 4;
    static final int ENQUEUE_ERROR = -1;

    static final int ASSET_UNKNOWN = 0;
    static final int ASSET_SAVED = 1;
    static final int ASSET_NONE = 2;

    /** cache_docs.role：下载中的临时文档 / 已完成并重命名或复制得到的最终文档。 */
    static final int DOC_PARTIAL = 1;
    static final int DOC_FINAL = 2;
    static final long DOC_SIZE_UNKNOWN = -1L;

    static final String DB_NAME = "lite_cache.db";
    static final int DB_VERSION = 4;
    private static final String TABLE = "cache";
    private static final String ASSETS = "cache_assets";
    private static final String DOCS = "cache_docs";
    private static final String COLUMNS =
            "id,owner,song_id,title,artist,album,cover,duration_ms,quality,actual_quality,state,bytes,total,path,mime,error,created_at,updated_at,location,partial_path,doc_token";
    private static final String[] COLUMN_ARRAY = COLUMNS.split(",");

    private static volatile DownloadStore instance;

    private final Context context;

    static DownloadStore get(Context context) {
        DownloadStore local = instance;
        if (local == null) {
            synchronized (DownloadStore.class) {
                local = instance;
                if (local == null) {
                    local = new DownloadStore(context.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    /** 仅测试使用：关闭并丢弃进程内单例，避免同一类多个测试方法复用旧 SQLite 句柄。 */
    static void resetForTests() {
        synchronized (DownloadStore.class) {
            if (instance != null) {
                try {
                    instance.close();
                } catch (RuntimeException ignored) {
                    // 已关闭。
                }
                instance = null;
            }
        }
    }

    DownloadStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        this.context = context.getApplicationContext() == null ? context : context.getApplicationContext();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createCacheTable(db);
        createAssetsTable(db);
        createDocsTable(db);
        createIndexes(db);
        createDocsIndexes(db);
    }

    private static void createCacheTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "owner INTEGER NOT NULL,"
                + "song_id INTEGER NOT NULL,"
                + "title TEXT NOT NULL,"
                + "artist TEXT NOT NULL,"
                + "album TEXT NOT NULL DEFAULT '',"
                + "cover TEXT NOT NULL DEFAULT '',"
                + "duration_ms INTEGER NOT NULL DEFAULT 0,"
                + "quality TEXT NOT NULL,"
                + "actual_quality TEXT NOT NULL,"
                + "state INTEGER NOT NULL DEFAULT 0,"
                + "bytes INTEGER NOT NULL DEFAULT 0,"
                + "total INTEGER NOT NULL DEFAULT 0,"
                + "path TEXT NOT NULL DEFAULT '',"
                + "mime TEXT NOT NULL DEFAULT '',"
                + "error TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL,"
                + "updated_at INTEGER NOT NULL,"
                + "location TEXT NOT NULL DEFAULT '" + CacheLocation.INTERNAL + "',"
                + "partial_path TEXT NOT NULL DEFAULT '',"
                + "doc_token TEXT NOT NULL DEFAULT '')");
    }

    private static void createAssetsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + ASSETS + " ("
                + "owner INTEGER NOT NULL,"
                + "song_id INTEGER NOT NULL,"
                + "lyrics_state INTEGER NOT NULL DEFAULT 0,"
                + "cover_state INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(owner,song_id))");
    }

    private static void createDocsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + DOCS + " ("
                + "uri TEXT PRIMARY KEY,"
                + "owner INTEGER NOT NULL,"
                + "location TEXT NOT NULL,"
                + "role INTEGER NOT NULL,"
                + "created_at INTEGER NOT NULL,"
                + "token TEXT NOT NULL DEFAULT '',"
                + "size INTEGER NOT NULL DEFAULT -1,"
                + "digest TEXT NOT NULL DEFAULT '')");
    }

    private static void createIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS cache_owner_song_quality ON " + TABLE + "(owner,song_id,quality)");
        db.execSQL("CREATE INDEX IF NOT EXISTS cache_queue ON " + TABLE + "(owner,state,id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS cache_owner_location ON " + TABLE + "(owner,location,state,id)");
    }

    private static void createDocsIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS cache_docs_owner_location ON " + DOCS
                + "(owner, location, role)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 1 || oldVersion > DB_VERSION) {
            throw new IllegalStateException("Unknown lite cache database version " + oldVersion + " -> " + newVersion);
        }
        if (oldVersion < 2) {
            // 1.0.0 → 1.1.0：只加列/加表/修正语义，不删除任何已完成缓存与文件。
            db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN location TEXT NOT NULL DEFAULT '" + CacheLocation.INTERNAL + "'");
            db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN partial_path TEXT NOT NULL DEFAULT ''");
            createAssetsTable(db);
            createIndexes(db);
            long now = System.currentTimeMillis();
            // 若 v1 曾把“返回低音质的 original 回退”记成 quality=original，则按已记录的实际音质重新归类，
            // 让真正的原声可以重新缓存；不会把低音质改名为原声。
            demoteMislabeledOriginalRows(db, now);
            // 旧版未完成的低音质任务不能继续下载低音质：改为失败并提示重新缓存原声。
            db.execSQL("UPDATE " + TABLE + " SET state=?, error=?, bytes=0, total=0, path='', mime='', partial_path='', updated_at=? "
                            + "WHERE state IN (?,?) AND quality<>?",
                    new Object[]{CacheEntry.FAILED,
                            "旧版低音质缓存任务已取消，请重新缓存原声。", now,
                            CacheEntry.QUEUED, CacheEntry.RUNNING, AudioQuality.ORIGINAL});
            // 旧版运行中的原声任务恢复为排队，由服务按新规则重新请求 original。
            db.execSQL("UPDATE " + TABLE + " SET state=?, actual_quality=quality, bytes=0, total=0, path='', mime='', error='', partial_path='', updated_at=? "
                            + "WHERE state=? AND quality=?",
                    new Object[]{CacheEntry.QUEUED, now, CacheEntry.RUNNING, AudioQuality.ORIGINAL});
        }
        if (oldVersion < 3) {
            // 1.1.0 → 1.1.1：为已存在的 SAF 路径补记精确归属；不触碰任何未登记文件。
            createDocsTable(db);
            createDocsIndexes(db);
            registerExistingSafDocuments(db);
        }
        if (oldVersion < 4) {
            // 1.1.1 → 1.1.2：只新增身份/关联列；旧行与旧归属保持原样（未知身份按保守规则处理）。
            addColumnIfMissing(db, TABLE, "doc_token", "TEXT NOT NULL DEFAULT ''");
            addColumnIfMissing(db, DOCS, "token", "TEXT NOT NULL DEFAULT ''");
            addColumnIfMissing(db, DOCS, "size", "INTEGER NOT NULL DEFAULT -1");
            addColumnIfMissing(db, DOCS, "digest", "TEXT NOT NULL DEFAULT ''");
        }
    }

    private static void addColumnIfMissing(SQLiteDatabase db, String table, String column, String definition) {
        if (hasColumn(db, table, column)) return;
        db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String column) {
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            int nameIndex = cursor.getColumnIndex("name");
            while (cursor.moveToNext()) {
                if (nameIndex >= 0 && column.equals(cursor.getString(nameIndex))) return true;
            }
        }
        return false;
    }

    /** 迁移时只登记旧索引中已经记录的 SAF URI（path / partial_path），不扫描目录、不按名称推断。 */
    private static void registerExistingSafDocuments(SQLiteDatabase db) {
        long now = System.currentTimeMillis();
        try (Cursor cursor = db.query(TABLE,
                new String[]{"owner", "location", "path", "partial_path"},
                "location LIKE ?", new String[]{CacheLocation.TREE_PREFIX + "%"}, null, null, null)) {
            while (cursor.moveToNext()) {
                long owner = cursor.getLong(0);
                String location = cursor.getString(1);
                String path = cursor.isNull(2) ? "" : cursor.getString(2);
                String partial = cursor.isNull(3) ? "" : cursor.getString(3);
                insertLegacyDocument(db, owner, location, path, DOC_FINAL, now);
                insertLegacyDocument(db, owner, location, partial, DOC_PARTIAL, now);
            }
        }
    }

    private static void insertLegacyDocument(SQLiteDatabase db, long owner, String location,
                                             String uri, int role, long now) {
        if (uri == null || uri.isEmpty() || !CacheFiles.isUnderTree(location, uri)) return;
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("owner", owner);
        values.put("location", location);
        values.put("role", role);
        values.put("created_at", now);
        db.insertWithOnConflict(DOCS, null, values, SQLiteDatabase.CONFLICT_IGNORE);
    }

    // ───────────────────────── SAF 文档归属记录 ─────────────────────────

    /**
     * 兼容旧调用/测试：登记一个未密封（无摘要）归属；同归属重复调用幂等。
     * 生产写入使用 {@link #registerSafDocument}，以便保存 token、大小与内容摘要。
     */
    synchronized boolean trackSafDocument(long owner, String location, String uri, int role) {
        if (owner <= 0 || location == null || !location.startsWith(CacheLocation.TREE_PREFIX)
                || uri == null || uri.isEmpty() || !CacheFiles.isUnderTree(location, uri)
                || (role != DOC_PARTIAL && role != DOC_FINAL)) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor cursor = db.query(DOCS, new String[]{"owner", "location", "role"},
                "uri=?", new String[]{uri}, null, null, null)) {
            if (cursor.moveToFirst()) {
                return cursor.getLong(0) == owner && location.equals(cursor.getString(1))
                        && cursor.getInt(2) == role;
            }
        }
        ContentValues values = new ContentValues();
        values.put("uri", uri);
        values.put("owner", owner);
        values.put("location", location);
        values.put("role", role);
        values.put("created_at", System.currentTimeMillis());
        values.put("token", UUID.randomUUID().toString());
        values.put("size", DOC_SIZE_UNKNOWN);
        values.put("digest", "");
        return db.insert(DOCS, null, values) != -1;
    }

    /**
     * 为本次创建/复制的文档建立新的归属身份（token + 大小 + 摘要/前缀检查点）。
     * 已存在同一 URI 时：不同账号/位置或仍被缓存行引用/被近期记录引用则拒绝，绝不覆盖活记录；
     * 仅当旧记录已确认无任何缓存行引用时才在同一事务中替换。返回新身份，失败返回 null。
     */
    synchronized TrackedDocument registerSafDocument(long owner, String location, String uri, int role,
                                                     long size, String digest) {
        if (!validDocumentIdentity(owner, location, uri, role, size, digest)) return null;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            TrackedDocument existing = findTrackedSafDocumentLocked(db, uri);
            if (existing != null) {
                if (existing.owner != owner || !existing.location.equals(location)) return null;
                if (isSafRegistrationLiveLocked(db, existing)) return null;
                if (db.delete(DOCS, exactDocumentWhere(existing), exactDocumentArgs(existing)) != 1) return null;
            }
            TrackedDocument created = new TrackedDocument(uri, owner, location, role,
                    UUID.randomUUID().toString(), size, digest == null ? "" : digest, System.currentTimeMillis());
            if (db.insert(DOCS, null, documentValues(created)) == -1) return null;
            db.setTransactionSuccessful();
            return created;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Writer rename 成功后提交：把 PARTIAL 来源登记迁移为 FINAL。
     * 目标 URI 已存在时只允许替换“没有任何缓存行引用的旧 FINAL 记录”；活引用、角色不符或来源不匹配则回滚。
     * 不删除未知文件，不覆盖其它账号或仍有索引引用的记录；provider 返回同一 URI 时只迁移角色/更新身份。
     */
    synchronized TrackedDocument finalizeSafRename(long owner, String location, String oldUri, String newUri,
                                                   long size, String digest) {
        if (owner <= 0 || location == null || !location.startsWith(CacheLocation.TREE_PREFIX)
                || oldUri == null || newUri == null
                || !CacheFiles.isUnderTree(location, oldUri) || !CacheFiles.isUnderTree(location, newUri)
                || size <= 0 || !validDigest(digest)) {
            return null;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            TrackedDocument source = findTrackedSafDocumentLocked(db, oldUri);
            if (source == null || source.owner != owner || !source.location.equals(location)
                    || source.role != DOC_PARTIAL || source.token.isEmpty()) {
                return null;
            }
            long now = System.currentTimeMillis();
            if (oldUri.equals(newUri)) {
                ContentValues update = new ContentValues();
                update.put("role", DOC_FINAL);
                update.put("size", size);
                update.put("digest", digest);
                if (db.update(DOCS, update, exactDocumentWhere(source), exactDocumentArgs(source)) != 1) return null;
                db.setTransactionSuccessful();
                return new TrackedDocument(newUri, owner, location, DOC_FINAL, source.token, size, digest, source.createdAt);
            }
            TrackedDocument target = findTrackedSafDocumentLocked(db, newUri);
            if (target != null) {
                if (target.owner != owner || !target.location.equals(location) || target.role != DOC_FINAL) return null;
                if (isSafRegistrationLiveLocked(db, target)) return null;
                if (db.delete(DOCS, exactDocumentWhere(target), exactDocumentArgs(target)) != 1) return null;
            }
            if (db.delete(DOCS, exactDocumentWhere(source), exactDocumentArgs(source)) != 1) return null;
            TrackedDocument finalized = new TrackedDocument(newUri, owner, location, DOC_FINAL,
                    source.token, size, digest, now);
            if (db.insert(DOCS, null, documentValues(finalized)) == -1) return null;
            db.setTransactionSuccessful();
            return finalized;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * 兼容旧 API（测试与同 URI 角色迁移）：目标 URI 已被登记时一律拒绝，不替换、不覆盖。
     */
    synchronized boolean moveSafDocument(long owner, String location, String oldUri, String newUri, int role) {
        if (owner <= 0 || location == null || !location.startsWith(CacheLocation.TREE_PREFIX)
                || oldUri == null || oldUri.isEmpty() || newUri == null || newUri.isEmpty()
                || !CacheFiles.isUnderTree(location, newUri)
                || (role != DOC_PARTIAL && role != DOC_FINAL)) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            TrackedDocument source = findTrackedSafDocumentLocked(db, oldUri);
            if (source == null || source.owner != owner || !source.location.equals(location)) return false;
            if (oldUri.equals(newUri)) {
                ContentValues roleOnly = new ContentValues();
                roleOnly.put("role", role);
                boolean updated = db.update(DOCS, roleOnly, "uri=? AND owner=? AND location=?",
                        new String[]{oldUri, Long.toString(owner), location}) == 1;
                if (updated) db.setTransactionSuccessful();
                return updated;
            }
            if (findTrackedSafDocumentLocked(db, newUri) != null) return false;
            if (db.delete(DOCS, exactDocumentWhere(source), exactDocumentArgs(source)) != 1) return false;
            TrackedDocument moved = new TrackedDocument(newUri, owner, location, role,
                    UUID.randomUUID().toString(), source.size, source.digest, System.currentTimeMillis());
            if (db.insert(DOCS, null, documentValues(moved)) == -1) return false;
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    /** 临时文档检查点：按 token 与 PARTIAL 角色精确更新已写入字节数/前缀摘要，不触碰新登记。 */
    synchronized boolean updateSafPartialIdentity(long owner, String location, String uri, String token,
                                                  long size, String digest) {
        if (owner <= 0 || location == null || !location.startsWith(CacheLocation.TREE_PREFIX)
                || uri == null || uri.isEmpty() || token == null || token.isEmpty()
                || size < 0 || (size > 0 && !validDigest(digest))
                || (size == 0 && digest != null && !digest.isEmpty())) {
            return false;
        }
        ContentValues values = new ContentValues();
        values.put("size", size);
        values.put("digest", digest == null ? "" : digest);
        return getWritableDatabase().update(DOCS, values,
                "uri=? AND owner=? AND location=? AND role=? AND token=?",
                new String[]{uri, Long.toString(owner), location, Integer.toString(DOC_PARTIAL), token}) == 1;
    }

    synchronized boolean untrackSafDocument(long owner, String location, String uri) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty()) return false;
        return getWritableDatabase().delete(DOCS, "uri=? AND owner=? AND location=?",
                new String[]{uri, Long.toString(owner), location}) == 1;
    }

    /** 仅当归属记录仍完全是扫描时看到的那一条（URI/账号/位置/角色/token/大小/摘要）才解除。 */
    synchronized boolean untrackSafDocumentExact(long owner, String location, String uri, int role,
                                                 String token, long size, String digest) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty()) return false;
        return getWritableDatabase().delete(DOCS,
                "uri=? AND owner=? AND location=? AND role=? AND token=? AND size=? AND digest=?",
                new String[]{uri, Long.toString(owner), location, Integer.toString(role),
                        token == null ? "" : token, Long.toString(size), digest == null ? "" : digest}) == 1;
    }

    synchronized boolean isTrackedSafDocument(long owner, String location, String uri, int role) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty()) return false;
        try (Cursor cursor = getReadableDatabase().query(DOCS, new String[]{"role"},
                "uri=? AND owner=? AND location=?", new String[]{uri, Long.toString(owner), location},
                null, null, null)) {
            return cursor.moveToFirst() && cursor.getInt(0) == role;
        }
    }

    synchronized boolean isTrackedSafDocument(long owner, String location, String uri, int role, String token) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty() || token == null || token.isEmpty()) {
            return false;
        }
        try (Cursor cursor = getReadableDatabase().query(DOCS, new String[]{"role"},
                "uri=? AND owner=? AND location=? AND role=? AND token=?",
                new String[]{uri, Long.toString(owner), location, Integer.toString(role), token},
                null, null, null)) {
            return cursor.moveToFirst();
        }
    }

    synchronized boolean isTrackedSafDocument(long owner, String location, String uri) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty()) return false;
        try (Cursor cursor = getReadableDatabase().query(DOCS, new String[]{"role"},
                "uri=? AND owner=? AND location=?", new String[]{uri, Long.toString(owner), location},
                null, null, null)) {
            return cursor.moveToFirst();
        }
    }

    synchronized TrackedDocument findTrackedSafDocument(long owner, String location, String uri) {
        if (owner <= 0 || location == null || uri == null || uri.isEmpty()) return null;
        try (Cursor cursor = getReadableDatabase().query(DOCS,
                new String[]{"uri", "owner", "location", "role", "token", "size", "digest", "created_at"},
                "uri=? AND owner=? AND location=?", new String[]{uri, Long.toString(owner), location},
                null, null, null)) {
            return cursor.moveToFirst() ? readTrackedDocument(cursor) : null;
        }
    }

    synchronized List<TrackedDocument> trackedSafDocuments(long owner, String location, int role) {
        List<TrackedDocument> result = new ArrayList<>();
        if (owner <= 0 || location == null) return result;
        String selection = "owner=? AND location=?";
        List<String> args = new ArrayList<>();
        args.add(Long.toString(owner));
        args.add(location);
        if (role == DOC_PARTIAL || role == DOC_FINAL) {
            selection += " AND role=?";
            args.add(Integer.toString(role));
        }
        try (Cursor cursor = getReadableDatabase().query(DOCS,
                new String[]{"uri", "owner", "location", "role", "token", "size", "digest", "created_at"},
                selection, args.toArray(new String[0]), null, null, null)) {
            while (cursor.moveToNext()) result.add(readTrackedDocument(cursor));
        }
        return result;
    }

    static final class TrackedDocument {
        final String uri;
        final long owner;
        final String location;
        final int role;
        final String token;
        final long size;
        final String digest;
        final long createdAt;

        TrackedDocument(String uri, long owner, String location, int role, String token,
                        long size, String digest, long createdAt) {
            this.uri = uri == null ? "" : uri;
            this.owner = owner;
            this.location = location == null ? "" : location;
            this.role = role;
            this.token = token == null ? "" : token;
            this.size = size;
            this.digest = digest == null ? "" : digest;
            this.createdAt = createdAt;
        }
    }

    private static TrackedDocument readTrackedDocument(Cursor cursor) {
        return new TrackedDocument(cursor.getString(0), cursor.getLong(1), cursor.getString(2),
                cursor.getInt(3), cursor.getString(4), cursor.getLong(5), cursor.getString(6), cursor.getLong(7));
    }

    private static TrackedDocument findTrackedSafDocumentLocked(SQLiteDatabase db, String uri) {
        if (uri == null || uri.isEmpty()) return null;
        try (Cursor cursor = db.query(DOCS,
                new String[]{"uri", "owner", "location", "role", "token", "size", "digest", "created_at"},
                "uri=?", new String[]{uri}, null, null, null)) {
            return cursor.moveToFirst() ? readTrackedDocument(cursor) : null;
        }
    }

    private static boolean isSafRegistrationLiveLocked(SQLiteDatabase db, TrackedDocument document) {
        String owner = Long.toString(document.owner);
        if (document.role == DOC_FINAL) {
            try (Cursor cursor = db.query(TABLE, new String[]{"id"}, "owner=? AND state=? AND path=?",
                    new String[]{owner, Integer.toString(CacheEntry.DONE), document.uri},
                    null, null, null, "1")) {
                if (cursor.moveToFirst()) return true;
            }
            if (!document.token.isEmpty()) {
                try (Cursor cursor = db.query(TABLE, new String[]{"id"}, "owner=? AND doc_token=?",
                        new String[]{owner, document.token}, null, null, null, "1")) {
                    if (cursor.moveToFirst()) return true;
                }
            }
            return false;
        }
        try (Cursor cursor = db.query(TABLE, new String[]{"id"}, "owner=? AND (partial_path=? OR path=?)",
                new String[]{owner, document.uri, document.uri}, null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    private static boolean validDocumentIdentity(long owner, String location, String uri, int role,
                                                 long size, String digest) {
        if (owner <= 0 || location == null || !location.startsWith(CacheLocation.TREE_PREFIX)
                || uri == null || uri.isEmpty() || !CacheFiles.isUnderTree(location, uri)) {
            return false;
        }
        if (role == DOC_FINAL) return size > 0 && validDigest(digest);
        if (role == DOC_PARTIAL) {
            if (size < 0) return false;
            return size == 0 ? digest == null || digest.isEmpty() : validDigest(digest);
        }
        return false;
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

    private static ContentValues documentValues(TrackedDocument document) {
        ContentValues values = new ContentValues();
        values.put("uri", document.uri);
        values.put("owner", document.owner);
        values.put("location", document.location);
        values.put("role", document.role);
        values.put("created_at", document.createdAt);
        values.put("token", document.token);
        values.put("size", document.size);
        values.put("digest", document.digest);
        return values;
    }

    private static String exactDocumentWhere(TrackedDocument document) {
        return "uri=? AND owner=? AND location=? AND role=? AND token=? AND size=? AND digest=? AND created_at=?";
    }

    private static String[] exactDocumentArgs(TrackedDocument document) {
        return new String[]{document.uri, Long.toString(document.owner), document.location,
                Integer.toString(document.role), document.token, Long.toString(document.size),
                document.digest, Long.toString(document.createdAt)};
    }

    private static void demoteMislabeledOriginalRows(SQLiteDatabase db, long now) {
        List<Object[]> candidates = new ArrayList<>();
        try (Cursor cursor = db.query(TABLE, new String[]{"id", "owner", "song_id", "actual_quality"},
                "state=? AND quality=? AND actual_quality IS NOT NULL AND actual_quality<>'' AND actual_quality<>?",
                new String[]{Integer.toString(CacheEntry.DONE), AudioQuality.ORIGINAL, AudioQuality.ORIGINAL},
                null, null, null)) {
            while (cursor.moveToNext()) {
                candidates.add(new Object[]{cursor.getLong(0), cursor.getLong(1), cursor.getLong(2), cursor.getString(3)});
            }
        }
        for (Object[] row : candidates) {
            long id = (Long) row[0];
            long owner = (Long) row[1];
            long songId = (Long) row[2];
            String actual = (String) row[3];
            if (!AudioQuality.isKnown(actual) || AudioQuality.ORIGINAL.equals(actual)) continue;
            try (Cursor conflict = db.query(TABLE, new String[]{"id"}, "owner=? AND song_id=? AND quality=? AND id<>?",
                    new String[]{Long.toString(owner), Long.toString(songId), actual, Long.toString(id)},
                    null, null, null, "1")) {
                if (conflict.moveToFirst()) continue;
            }
            ContentValues values = new ContentValues();
            values.put("quality", actual);
            values.put("updated_at", now);
            db.update(TABLE, values, "id=?", new String[]{Long.toString(id)});
        }
    }

    // ───────────────────────── 入队与查询 ─────────────────────────

    /**
     * 兼容旧调用：新任务一律请求 original，忽略传入的在线音质；位置使用该账号当前选择。
     */
    int enqueue(long owner, Song song, String requestedQuality) {
        return enqueueOriginal(owner, song, CacheLocation.currentTarget(context, owner));
    }

    /**
     * 入队一首原声缓存。已有完整原声时不重复下载；旧版低音质 DONE 行保留，允许另存原声。
     * 对既有 DONE 原声的文件健康检查在对象锁外进行，避免慢 provider 阻塞其它索引/播放查询。
     */
    int enqueueOriginal(long owner, Song song, String targetLocation) {
        if (owner <= 0 || song == null) return ENQUEUE_ERROR;
        String location = targetLocation == null || targetLocation.isEmpty()
                ? CacheLocation.currentTarget(context, owner) : targetLocation;
        CacheFiles.Probe probe = new CacheFiles.Probe(context, owner);
        CacheFiles.EntryState probed = null;
        long probedId = -1;
        String probedPath = "";
        long probedBytes = -1;
        for (int attempt = 0; attempt < 3; attempt++) {
            CacheEntry snapshot = null;
            synchronized (this) {
                SQLiteDatabase db = getWritableDatabase();
                long now = System.currentTimeMillis();
                CacheEntry existing = find(owner, song.id, AudioQuality.ORIGINAL);
                if (existing == null) {
                    return insertOriginalLocked(db, owner, song, location, now);
                }
                if (existing.pending()) return ENQUEUE_ACTIVE;
                if (!existing.done()) {
                    // FAILED（包括旧版非原声失败任务）：按当前选择的位置重新入队 original。
                    return requeueFailedOriginalLocked(db, existing, owner, song, location, now)
                            ? ENQUEUE_REQUEUED : ENQUEUE_ERROR;
                }
                if (!AudioQuality.ORIGINAL.equals(existing.actualQuality)) {
                    // 旧版误标 original 的低音质 DONE：先按实际音质降级，再另存真正原声。
                    if (!demoteLegacyOriginalRow(db, existing, now)) return ENQUEUE_ERROR;
                    return insertOriginalLocked(db, owner, song, location, now);
                }
                if (probed != null && probedId == existing.id && probedBytes == existing.bytes
                        && probedPath.equals(existing.path)) {
                    if (probed.ready()) return ENQUEUE_DONE;
                    if (probed.status == CacheFiles.EntryStatus.LOCATION_UNAVAILABLE) {
                        return ENQUEUE_UNAVAILABLE;
                    }
                    return requeueLostOriginalLocked(db, existing, owner, song, location, now,
                                    probed.status == CacheFiles.EntryStatus.MISSING)
                            ? ENQUEUE_REQUEUED : ENQUEUE_ERROR;
                }
                snapshot = existing;
                probed = null;
            }
            // 文件检查放在对象锁外。
            probed = probe.inspect(snapshot);
            probedId = snapshot.id;
            probedPath = snapshot.path;
            probedBytes = snapshot.bytes;
        }
        return ENQUEUE_ERROR;
    }

    private int insertOriginalLocked(SQLiteDatabase db, long owner, Song song, String location, long now) {
        ContentValues values = metadata(owner, song, AudioQuality.ORIGINAL);
        values.put("state", CacheEntry.QUEUED);
        values.put("actual_quality", AudioQuality.ORIGINAL);
        values.put("location", location);
        values.put("partial_path", "");
        values.put("created_at", now);
        values.put("updated_at", now);
        long row = db.insert(TABLE, null, values);
        return row == -1 ? ENQUEUE_ERROR : ENQUEUE_ADDED;
    }

    private boolean requeueFailedOriginalLocked(SQLiteDatabase db, CacheEntry existing, long owner,
                                                Song song, String location, long now) {
        ContentValues retry = metadata(owner, song, AudioQuality.ORIGINAL);
        retry.put("state", CacheEntry.QUEUED);
        retry.put("actual_quality", AudioQuality.ORIGINAL);
        retry.put("bytes", 0);
        retry.put("total", 0);
        retry.put("path", "");
        retry.put("mime", "");
        retry.put("partial_path", "");
        retry.put("error", "");
        retry.put("location", location);
        retry.put("doc_token", "");
        retry.put("updated_at", now);
        return db.update(TABLE, retry, "id=? AND state=?",
                new String[]{Long.toString(existing.id), Integer.toString(CacheEntry.FAILED)}) == 1;
    }

    private boolean requeueLostOriginalLocked(SQLiteDatabase db, CacheEntry existing, long owner,
                                              Song song, String location, long now,
                                              boolean revokeConfirmedMissingDocument) {
        db.beginTransaction();
        try {
            ContentValues retry = metadata(owner, song, AudioQuality.ORIGINAL);
            retry.put("state", CacheEntry.QUEUED);
            retry.put("actual_quality", AudioQuality.ORIGINAL);
            retry.put("bytes", 0);
            retry.put("total", 0);
            retry.put("path", "");
            retry.put("mime", "");
            retry.put("partial_path", "");
            retry.put("error", "");
            retry.put("doc_token", "");
            retry.put("location", location);
            retry.put("updated_at", now);
            if (db.update(TABLE, retry, "id=? AND state=?",
                    new String[]{Long.toString(existing.id), Integer.toString(CacheEntry.DONE)}) != 1) {
                return false;
            }
            if (revokeConfirmedMissingDocument && existing.location != null
                    && existing.location.startsWith(CacheLocation.TREE_PREFIX)
                    && existing.path != null && !existing.path.isEmpty()) {
                String oldToken = existing.docToken == null ? "" : existing.docToken;
                boolean stillReferenced;
                try (Cursor cursor = db.query(TABLE, new String[]{"id"},
                        "owner=? AND state=? AND (path=? OR (doc_token<>'' AND doc_token=?))",
                        new String[]{Long.toString(owner), Integer.toString(CacheEntry.DONE),
                                existing.path, oldToken}, null, null, null, "1")) {
                    stillReferenced = cursor.moveToFirst();
                }
                if (!stillReferenced) {
                    if (!oldToken.isEmpty()) {
                        db.delete(DOCS, "uri=? AND owner=? AND location=? AND role=? AND token=?",
                                new String[]{existing.path, Long.toString(owner), existing.location,
                                        Integer.toString(DOC_FINAL), oldToken});
                    } else {
                        db.delete(DOCS, "uri=? AND owner=? AND location=? AND role=? AND token='' AND size=-1 AND digest=''",
                                new String[]{existing.path, Long.toString(owner), existing.location,
                                        Integer.toString(DOC_FINAL)});
                    }
                }
            }
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static boolean demoteLegacyOriginalRow(SQLiteDatabase db, CacheEntry entry, long now) {
        String actual = entry.actualQuality;
        if (!AudioQuality.isKnown(actual) || AudioQuality.ORIGINAL.equals(actual)) return false;
        try (Cursor conflict = db.query(TABLE, new String[]{"id"}, "owner=? AND song_id=? AND quality=? AND id<>?",
                new String[]{Long.toString(entry.owner), Long.toString(entry.songId), actual, Long.toString(entry.id)},
                null, null, null, "1")) {
            if (conflict.moveToFirst()) return false;
        }
        ContentValues values = new ContentValues();
        values.put("quality", actual);
        values.put("updated_at", now);
        return db.update(TABLE, values, "id=?", new String[]{Long.toString(entry.id)}) == 1;
    }

    private static ContentValues metadata(long owner, Song song, String quality) {
        ContentValues values = new ContentValues();
        values.put("owner", owner);
        values.put("song_id", song.id);
        values.put("title", song.title);
        values.put("artist", song.artist);
        values.put("album", song.album);
        values.put("cover", song.cover);
        values.put("duration_ms", song.durationMs);
        values.put("quality", quality);
        values.put("actual_quality", quality);
        return values;
    }

    synchronized CacheEntry nextQueued(long owner) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY, "owner=? AND state=?",
                new String[]{Long.toString(owner), Integer.toString(CacheEntry.QUEUED)}, null, null, "id ASC", "1")) {
            return cursor.moveToFirst() ? read(cursor) : null;
        }
    }

    synchronized List<CacheEntry> entries(long owner) {
        List<CacheEntry> result = new ArrayList<>();
        String order = "CASE state WHEN 1 THEN 0 WHEN 0 THEN 1 WHEN 4 THEN 2 WHEN 5 THEN 3 WHEN 2 THEN 4 ELSE 5 END, id DESC";
        try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY, "owner=?",
                new String[]{Long.toString(owner)}, null, null, order)) {
            while (cursor.moveToNext()) result.add(read(cursor));
        }
        return result;
    }

    synchronized List<CacheEntry> entriesForLocation(long owner, String location) {
        List<CacheEntry> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY, "owner=? AND location=?",
                new String[]{Long.toString(owner), location == null ? CacheLocation.INTERNAL : location},
                null, null, "id ASC")) {
            while (cursor.moveToNext()) result.add(read(cursor));
        }
        return result;
    }

    synchronized CacheEntry find(long owner, long songId, String requestedQuality) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY,
                "owner=? AND song_id=? AND quality=?",
                new String[]{Long.toString(owner), Long.toString(songId), AudioQuality.normalize(requestedQuality)},
                null, null, null, "1")) {
            return cursor.moveToFirst() ? read(cursor) : null;
        }
    }

    synchronized CacheEntry find(long owner, long id) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY, "owner=? AND id=?",
                new String[]{Long.toString(owner), Long.toString(id)}, null, null, null, "1")) {
            return cursor.moveToFirst() ? read(cursor) : null;
        }
    }

    /** 当前账号某首歌的 original 记录（存在与否都返回，供入队/UI 判断）。 */
    synchronized CacheEntry findOriginal(long owner, long songId) {
        return find(owner, songId, AudioQuality.ORIGINAL);
    }

    /** 仅从索引取指定歌曲的 DONE 候选（不触碰 provider/文件），供播放线程快速决策。 */
    List<CacheEntry> cachedCandidatesForSong(long owner, long songId) {
        List<CacheEntry> result = new ArrayList<>();
        synchronized (this) {
            try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY,
                    "owner=? AND song_id=? AND state=?",
                    new String[]{Long.toString(owner), Long.toString(songId), Integer.toString(CacheEntry.DONE)},
                    null, null, "CASE WHEN actual_quality='original' THEN 0 ELSE 1 END, id DESC")) {
                while (cursor.moveToNext()) result.add(read(cursor));
            }
        }
        return result;
    }

    /** 播放/离线库只返回文件实际可读的 DONE 记录；锁外检查文件，位置暂不可用时保留行供界面展示。 */
    List<CacheEntry> cachedForSong(long owner, long songId) {
        List<CacheEntry> candidates = cachedCandidatesForSong(owner, songId);
        if (candidates.isEmpty()) return candidates;
        CacheFiles.Probe probe = new CacheFiles.Probe(context, owner);
        List<CacheEntry> result = new ArrayList<>();
        for (CacheEntry entry : candidates) {
            if (probe.inspect(entry).ready()) result.add(entry);
        }
        return result;
    }

    List<CacheEntry> doneCandidates(long owner) {
        List<CacheEntry> result = new ArrayList<>();
        synchronized (this) {
            try (Cursor cursor = getReadableDatabase().query(TABLE, COLUMN_ARRAY,
                    "owner=? AND state=?", new String[]{Long.toString(owner), Integer.toString(CacheEntry.DONE)},
                    null, null, "id DESC")) {
                while (cursor.moveToNext()) result.add(read(cursor));
            }
        }
        return result;
    }

    List<CacheEntry> doneEntries(long owner) {
        List<CacheEntry> candidates = doneCandidates(owner);
        if (candidates.isEmpty()) return candidates;
        CacheFiles.Probe probe = new CacheFiles.Probe(context, owner);
        List<CacheEntry> result = new ArrayList<>();
        for (CacheEntry entry : candidates) {
            if (probe.inspect(entry).ready()) result.add(entry);
        }
        return result;
    }

    synchronized boolean hasUnfinished(long owner) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, new String[]{"COUNT(*)"},
                "owner=? AND state IN (?,?,?,?)",
                new String[]{Long.toString(owner),
                        Integer.toString(CacheEntry.QUEUED), Integer.toString(CacheEntry.RUNNING),
                        Integer.toString(CacheEntry.WAITING_WIFI), Integer.toString(CacheEntry.WAITING_STORAGE)},
                null, null, null)) {
            return cursor.moveToFirst() && cursor.getLong(0) > 0;
        }
    }

    synchronized boolean hasDone(long owner, long songId) {
        try (Cursor cursor = getReadableDatabase().query(TABLE, new String[]{"COUNT(*)"},
                "owner=? AND song_id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(songId), Integer.toString(CacheEntry.DONE)},
                null, null, null)) {
            return cursor.moveToFirst() && cursor.getLong(0) > 0;
        }
    }

    // ───────────────────────── 状态流转 ─────────────────────────

    synchronized boolean markRunning(long owner, long id, String requestedQuality) {
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.RUNNING);
        values.put("actual_quality", AudioQuality.normalize(requestedQuality));
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("error", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        int changed = getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.QUEUED)});
        return changed == 1;
    }

    synchronized boolean updatePartialPath(long owner, long id, String partialPath) {
        ContentValues values = new ContentValues();
        values.put("partial_path", partialPath == null ? "" : partialPath);
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.RUNNING)}) == 1;
    }

    /**
     * 自动清理在确认临时文档不存在或已安全删除后，按完整行快照清除对应的过期 partial_path；
     * 并发更新/重试复用同一行时不覆盖新状态。只处理非 DONE 行。
     */
    synchronized boolean clearPartialPathIfUnchanged(long owner, CacheEntry expected) {
        if (expected == null || expected.owner != owner || expected.state == CacheEntry.DONE
                || expected.partialPath == null || expected.partialPath.isEmpty()) {
            return false;
        }
        ContentValues values = new ContentValues();
        values.put("partial_path", "");
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values,
                "owner=? AND id=? AND state=? AND location=? AND path=? AND partial_path=? AND bytes=? AND updated_at=? AND doc_token=?",
                new String[]{Long.toString(owner), Long.toString(expected.id), Integer.toString(expected.state),
                        expected.location, expected.path, expected.partialPath, Long.toString(expected.bytes),
                        Long.toString(expected.updatedAt), expected.docToken}) == 1;
    }

    synchronized void updateProgress(long id, long bytes, long total, String actualQuality) {
        ContentValues values = new ContentValues();
        values.put("bytes", Math.max(0, bytes));
        values.put("total", Math.max(0, total));
        values.put("actual_quality", AudioQuality.normalize(actualQuality));
        values.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(TABLE, values, "id=? AND state=?",
                new String[]{Long.toString(id), Integer.toString(CacheEntry.RUNNING)});
    }

    synchronized boolean finishDone(long owner, long id, String path, long bytes, String mime, String actualQuality) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.DONE);
        values.put("actual_quality", AudioQuality.normalize(actualQuality));
        values.put("bytes", Math.max(0, bytes));
        values.put("total", Math.max(0, bytes));
        values.put("path", path == null ? "" : path);
        values.put("mime", mime == null ? "" : mime);
        values.put("error", "");
        values.put("partial_path", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        String location = "";
        try (Cursor cursor = db.query(TABLE, new String[]{"location"}, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.RUNNING)},
                null, null, null, "1")) {
            if (!cursor.moveToFirst()) return false;
            location = cursor.getString(0);
        }
        if (location != null && location.startsWith(CacheLocation.TREE_PREFIX) && path != null && !path.isEmpty()) {
            TrackedDocument document = findTrackedSafDocumentLocked(db, path);
            if (document != null && document.owner == owner && location.equals(document.location)
                    && document.role == DOC_FINAL && document.size == bytes && !document.token.isEmpty()) {
                values.put("doc_token", document.token);
            }
        }
        return db.update(TABLE, values, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.RUNNING)}) == 1;
    }

    synchronized boolean finishFailed(long owner, long id, String error) {
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.FAILED);
        values.put("error", error == null ? "" : error);
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.RUNNING)}) == 1;
    }

    /** QUEUED/RUNNING → WAITING_WIFI；同时清理半成品标记（文件由调用方清理）。 */
    synchronized boolean markWaitingWifi(long owner, long id, String error) {
        ContentValues values = waitingValues(CacheEntry.WAITING_WIFI, error);
        return getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state IN (?,?)",
                new String[]{Long.toString(owner), Long.toString(id),
                        Integer.toString(CacheEntry.QUEUED), Integer.toString(CacheEntry.RUNNING)}) == 1;
    }

    synchronized int markAllQueuedWaitingWifi(long owner, String error) {
        ContentValues values = waitingValues(CacheEntry.WAITING_WIFI, error);
        return getWritableDatabase().update(TABLE, values, "owner=? AND state=?",
                new String[]{Long.toString(owner), Integer.toString(CacheEntry.QUEUED)});
    }

    synchronized boolean markWaitingStorage(long owner, long id, String error) {
        ContentValues values = waitingValues(CacheEntry.WAITING_STORAGE, error);
        return getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state IN (?,?)",
                new String[]{Long.toString(owner), Long.toString(id),
                        Integer.toString(CacheEntry.QUEUED), Integer.toString(CacheEntry.RUNNING)}) == 1;
    }

    private static ContentValues waitingValues(int state, String error) {
        ContentValues values = new ContentValues();
        values.put("state", state);
        values.put("error", error == null ? "" : error);
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        return values;
    }

    synchronized int requeueWaitingWifi(long owner) {
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.QUEUED);
        values.put("error", "");
        values.put("actual_quality", AudioQuality.ORIGINAL);
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND state=?",
                new String[]{Long.toString(owner), Integer.toString(CacheEntry.WAITING_WIFI)});
    }

    synchronized int requeueWaitingStorage(long owner, String location) {
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.QUEUED);
        values.put("error", "");
        values.put("actual_quality", AudioQuality.ORIGINAL);
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND state=? AND location=?",
                new String[]{Long.toString(owner), Integer.toString(CacheEntry.WAITING_STORAGE),
                        location == null ? CacheLocation.INTERNAL : location});
    }

    /** 服务重启或应用被杀后，把残留的 RUNNING 恢复为 QUEUED。 */
    synchronized int requeueRunning(long owner) {
        try (SQLiteStatement statement = getWritableDatabase().compileStatement(
                "UPDATE " + TABLE + " SET state=?, actual_quality=quality, bytes=0, total=0, path='', mime='', partial_path='', error='', doc_token='', updated_at=? "
                        + "WHERE owner=? AND state=?")) {
            statement.bindLong(1, CacheEntry.QUEUED);
            statement.bindLong(2, System.currentTimeMillis());
            statement.bindLong(3, owner);
            statement.bindLong(4, CacheEntry.RUNNING);
            return statement.executeUpdateDelete();
        }
    }

    /** 重试失败任务：固定重新入队原声，并使用当前选择的缓存位置。 */
    synchronized boolean requeue(long owner, long id, String targetLocation) {
        String location = targetLocation == null || targetLocation.isEmpty()
                ? CacheLocation.currentTarget(context, owner) : targetLocation;
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.QUEUED);
        values.put("quality", AudioQuality.ORIGINAL);
        values.put("actual_quality", AudioQuality.ORIGINAL);
        values.put("location", location);
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("error", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND id=? AND state=?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.FAILED)}) == 1;
    }

    /** 修改缓存位置：尚未开始（排队/等待）的任务改投新位置；DONE 与 RUNNING 不动。 */
    synchronized int retargetPending(long owner, String targetLocation) {
        if (targetLocation == null || targetLocation.isEmpty()) return 0;
        ContentValues values = new ContentValues();
        values.put("state", CacheEntry.QUEUED);
        values.put("location", targetLocation);
        values.put("error", "");
        values.put("quality", AudioQuality.ORIGINAL);
        values.put("actual_quality", AudioQuality.ORIGINAL);
        values.put("bytes", 0);
        values.put("total", 0);
        values.put("path", "");
        values.put("mime", "");
        values.put("partial_path", "");
        values.put("doc_token", "");
        values.put("updated_at", System.currentTimeMillis());
        return getWritableDatabase().update(TABLE, values, "owner=? AND state IN (?,?,?)",
                new String[]{Long.toString(owner), Integer.toString(CacheEntry.QUEUED),
                        Integer.toString(CacheEntry.WAITING_WIFI), Integer.toString(CacheEntry.WAITING_STORAGE)});
    }

    synchronized CacheEntry remove(long owner, long id) {
        CacheEntry entry = find(owner, id);
        if (entry == null || entry.state == CacheEntry.RUNNING) return null;
        int changed = getWritableDatabase().delete(TABLE, "owner=? AND id=? AND state<>?",
                new String[]{Long.toString(owner), Long.toString(id), Integer.toString(CacheEntry.RUNNING)});
        return changed == 1 ? entry : null;
    }

    /** 仅当行仍与调用方看到的快照完全一致时才删除，避免并发重下/重试复用同一 id 时误删新行。 */
    synchronized CacheEntry removeIfUnchanged(long owner, CacheEntry expected) {
        if (expected == null || expected.owner != owner || expected.state == CacheEntry.RUNNING) return null;
        CacheEntry current = find(owner, expected.id);
        if (current == null || current.state == CacheEntry.RUNNING || !sameRowSnapshot(current, expected)) return null;
        int changed = getWritableDatabase().delete(TABLE,
                "owner=? AND id=? AND state=? AND location=? AND path=? AND partial_path=? AND bytes=? AND updated_at=? AND doc_token=?",
                new String[]{Long.toString(owner), Long.toString(expected.id), Integer.toString(expected.state),
                        expected.location, expected.path, expected.partialPath, Long.toString(expected.bytes),
                        Long.toString(expected.updatedAt), expected.docToken});
        return changed == 1 ? current : null;
    }

    /** 清空时按 id 删除本账号记录；仅应在对应文件已确认删除后调用。 */
    synchronized int deleteIds(long owner, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        int deleted = 0;
        SQLiteDatabase db = getWritableDatabase();
        for (Long id : ids) {
            if (id == null) continue;
            deleted += db.delete(TABLE, "owner=? AND id=?", new String[]{Long.toString(owner), Long.toString(id)});
        }
        return deleted;
    }

    /** 清空时只删除仍与调用方快照一致的记录；并发完成/重试的新行保留给后续刷新。 */
    synchronized int deleteIdsIfUnchanged(long owner, Collection<CacheEntry> entries) {
        if (entries == null || entries.isEmpty()) return 0;
        int deleted = 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (CacheEntry entry : entries) {
                if (entry == null || entry.owner != owner) continue;
                deleted += db.delete(TABLE,
                        "owner=? AND id=? AND state=? AND location=? AND path=? AND partial_path=? AND bytes=? AND updated_at=? AND doc_token=?",
                        new String[]{Long.toString(owner), Long.toString(entry.id), Integer.toString(entry.state),
                                entry.location, entry.path, entry.partialPath, Long.toString(entry.bytes),
                                Long.toString(entry.updatedAt), entry.docToken});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return deleted;
    }

    private static boolean sameRowSnapshot(CacheEntry first, CacheEntry second) {
        return first != null && second != null
                && first.id == second.id && first.owner == second.owner && first.state == second.state
                && first.bytes == second.bytes && first.updatedAt == second.updatedAt
                && equalText(first.location, second.location) && equalText(first.path, second.path)
                && equalText(first.partialPath, second.partialPath) && equalText(first.docToken, second.docToken);
    }

    private static boolean equalText(String first, String second) {
        return (first == null ? "" : first).equals(second == null ? "" : second);
    }

    synchronized void deleteAll(long owner) {
        SQLiteDatabase db = getWritableDatabase();
        db.delete(TABLE, "owner=?", new String[]{Long.toString(owner)});
        db.delete(ASSETS, "owner=?", new String[]{Long.toString(owner)});
        db.delete(DOCS, "owner=?", new String[]{Long.toString(owner)});
    }

    // ───────────────────────── 对账与离线资源状态 ─────────────────────────

    /**
     * 只清理“位置健康可读且文件确实不存在/为空”的 DONE 记录；拔卡/授权失效/provider 异常时保留索引。
     * 文件检查在对象锁外进行，避免慢 provider 阻塞播放/入队等短查询。
     */
    List<CacheEntry> pruneMissing(long owner) {
        List<CacheEntry> candidates = doneCandidates(owner);
        if (candidates.isEmpty()) return new ArrayList<>();
        CacheFiles.Probe probe = new CacheFiles.Probe(context, owner);
        List<CacheEntry> missing = new ArrayList<>();
        for (CacheEntry entry : candidates) {
            if (probe.inspect(entry).status == CacheFiles.EntryStatus.MISSING) missing.add(entry);
        }
        return removeConfirmedMissing(owner, missing);
    }

    /**
     * 删除一次扫描中已确认缺失的 DONE 行，并在同一事务内撤销与“该行当前身份”完全匹配的 cache_docs 归属。
     * 重新进入对象锁后按 owner/id/state/location/path/bytes/updated_at/doc_token 条件核对；
     * 若期间已重新下载/重新登记，行或 token 任一变化即不删除、不撤销新归属。返回值只包含真正被删除的行。
     */
    synchronized List<CacheEntry> removeConfirmedMissing(long owner, List<CacheEntry> confirmedMissing) {
        List<CacheEntry> removed = new ArrayList<>();
        if (confirmedMissing == null || confirmedMissing.isEmpty()) return removed;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (CacheEntry entry : confirmedMissing) {
                if (entry == null || entry.owner != owner) continue;
                String location = entry.location == null ? "" : entry.location;
                String docToken = entry.docToken == null ? "" : entry.docToken;
                int deleted = db.delete(TABLE,
                        "owner=? AND id=? AND state=? AND location=? AND path=? AND bytes=? AND updated_at=? AND doc_token=?",
                        new String[]{Long.toString(owner), Long.toString(entry.id),
                                Integer.toString(CacheEntry.DONE), location, entry.path,
                                Long.toString(entry.bytes), Long.toString(entry.updatedAt), docToken});
                if (deleted != 1) continue;
                if (location.startsWith(CacheLocation.TREE_PREFIX) && entry.path != null && !entry.path.isEmpty()) {
                    if (!docToken.isEmpty()) {
                        db.delete(DOCS, "uri=? AND owner=? AND location=? AND role=? AND token=?",
                                new String[]{entry.path, Long.toString(owner), location,
                                        Integer.toString(DOC_FINAL), docToken});
                    } else {
                        // 旧版记录只有 token='' 的未密封登记；绝不能撤销 1.1.2 新登记的非空 token。
                        db.delete(DOCS, "uri=? AND owner=? AND location=? AND role=? AND token='' AND size=-1 AND digest=''",
                                new String[]{entry.path, Long.toString(owner), location,
                                        Integer.toString(DOC_FINAL)});
                    }
                }
                removed.add(entry);
                if (!hasDone(owner, entry.songId)) deleteAssetRow(owner, entry.songId);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return removed;
    }

    synchronized AssetState assetState(long owner, long songId) {
        try (Cursor cursor = getReadableDatabase().query(ASSETS,
                new String[]{"lyrics_state", "cover_state"}, "owner=? AND song_id=?",
                new String[]{Long.toString(owner), Long.toString(songId)}, null, null, null, "1")) {
            if (cursor.moveToFirst()) return new AssetState(cursor.getInt(0), cursor.getInt(1));
        }
        return new AssetState(ASSET_UNKNOWN, ASSET_UNKNOWN);
    }

    synchronized Map<Long, AssetState> assetStates(long owner) {
        Map<Long, AssetState> result = new HashMap<>();
        try (Cursor cursor = getReadableDatabase().query(ASSETS,
                new String[]{"song_id", "lyrics_state", "cover_state"}, "owner=?",
                new String[]{Long.toString(owner)}, null, null, null)) {
            while (cursor.moveToNext()) result.put(cursor.getLong(0), new AssetState(cursor.getInt(1), cursor.getInt(2)));
        }
        return result;
    }

    synchronized void saveLyricsState(long owner, long songId, int state) {
        ensureAssetRow(owner, songId);
        ContentValues values = new ContentValues();
        values.put("lyrics_state", state);
        values.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(ASSETS, values, "owner=? AND song_id=?",
                new String[]{Long.toString(owner), Long.toString(songId)});
    }

    synchronized void saveCoverState(long owner, long songId, int state) {
        ensureAssetRow(owner, songId);
        ContentValues values = new ContentValues();
        values.put("cover_state", state);
        values.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().update(ASSETS, values, "owner=? AND song_id=?",
                new String[]{Long.toString(owner), Long.toString(songId)});
    }

    private void ensureAssetRow(long owner, long songId) {
        ContentValues initial = new ContentValues();
        initial.put("owner", owner);
        initial.put("song_id", songId);
        initial.put("lyrics_state", ASSET_UNKNOWN);
        initial.put("cover_state", ASSET_UNKNOWN);
        initial.put("updated_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict(ASSETS, null, initial, SQLiteDatabase.CONFLICT_IGNORE);
    }

    synchronized void deleteAssetRow(long owner, long songId) {
        getWritableDatabase().delete(ASSETS, "owner=? AND song_id=?",
                new String[]{Long.toString(owner), Long.toString(songId)});
    }

    synchronized void deleteAllAssetRows(long owner) {
        getWritableDatabase().delete(ASSETS, "owner=?", new String[]{Long.toString(owner)});
    }

    static final class AssetState {
        final int lyricsState;
        final int coverState;

        AssetState(int lyricsState, int coverState) {
            this.lyricsState = lyricsState;
            this.coverState = coverState;
        }
    }

    private static CacheEntry read(Cursor row) {
        return new CacheEntry(
                row.getLong(0), row.getLong(1), row.getLong(2),
                row.getString(3), row.getString(4), row.getString(5), row.getString(6), row.getLong(7),
                row.getString(8), row.getString(9), row.getInt(10), row.getLong(11), row.getLong(12),
                row.getString(13), row.getString(14), row.getString(15), row.getLong(16), row.getLong(17),
                row.getString(18), row.getString(19), row.getString(20));
    }
}
