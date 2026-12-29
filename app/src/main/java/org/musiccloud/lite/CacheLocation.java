package org.musiccloud.lite;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 缓存位置：内置应用目录、可移除卷应用专属目录、SAF 自选文件夹。
 * 位置 key 记录在每条缓存索引中；当前账号的目标位置另存 SharedPreferences。
 * 这里只做只读探测，不创建目录、不删除任何文件。
 */
final class CacheLocation {
    static final String INTERNAL = "internal";
    static final String EXTERNAL_PREFIX = "external:";
    static final String TREE_PREFIX = "tree:";

    static final int KIND_INTERNAL = 0;
    static final int KIND_EXTERNAL = 1;
    static final int KIND_TREE = 2;

    private static final String EXTERNAL_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents";

    private CacheLocation() { }

    enum Code {
        READY,
        VOLUME_ABSENT,
        VOLUME_UNMOUNTED,
        READ_ONLY,
        PERMISSION_LOST,
        TREE_MISSING,
        PROVIDER_ERROR,
        INVALID
    }

    static final class Availability {
        final Code code;
        final boolean readable;
        final boolean writable;
        final String detail;

        Availability(Code code, boolean readable, boolean writable, String detail) {
            this.code = code;
            this.readable = readable;
            this.writable = writable;
            this.detail = detail == null ? "" : detail;
        }

        boolean available() {
            return readable;
        }

        boolean readable() {
            return readable;
        }

        boolean writable() {
            return writable;
        }

        String reason(Context context) {
            switch (code) {
                case VOLUME_ABSENT:
                    return context.getString(R.string.location_reason_absent);
                case VOLUME_UNMOUNTED:
                    return context.getString(R.string.location_reason_unmounted);
                case READ_ONLY:
                    return context.getString(R.string.location_reason_read_only);
                case PERMISSION_LOST:
                    return context.getString(R.string.location_reason_permission);
                case TREE_MISSING:
                    return context.getString(R.string.location_reason_tree_missing);
                case PROVIDER_ERROR:
                    return context.getString(R.string.location_reason_provider);
                case INVALID:
                    return context.getString(R.string.location_reason_invalid);
                default:
                    return "";
            }
        }
    }

    static final class Choice {
        final String key;
        final String label;

        Choice(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    static int kind(String location) {
        String value = location == null ? "" : location;
        if (value.startsWith(TREE_PREFIX)) return KIND_TREE;
        if (value.startsWith(EXTERNAL_PREFIX)) return KIND_EXTERNAL;
        return KIND_INTERNAL;
    }

    static String externalKey(File baseDir) {
        return EXTERNAL_PREFIX + baseDir.getAbsolutePath();
    }

    static String externalBase(String location) {
        return location != null && location.startsWith(EXTERNAL_PREFIX)
                ? location.substring(EXTERNAL_PREFIX.length()) : "";
    }

    static String treeKey(Uri treeUri) {
        return TREE_PREFIX + treeUri.toString();
    }

    static Uri treeUri(String location) {
        if (location == null || !location.startsWith(TREE_PREFIX)) return null;
        try {
            Uri uri = Uri.parse(location.substring(TREE_PREFIX.length()));
            return DocumentsContract.isTreeUri(uri) ? uri : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    static String currentTarget(Context context, long owner) {
        SharedPreferences prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE);
        String value = prefs.getString(Prefs.CACHE_LOCATION_PREFIX + owner, INTERNAL);
        if (value == null || value.isEmpty()) return INTERNAL;
        if (!value.equals(INTERNAL) && !value.startsWith(EXTERNAL_PREFIX) && !value.startsWith(TREE_PREFIX)) {
            return INTERNAL;
        }
        return value;
    }

    static void setTarget(Context context, long owner, String location) {
        context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .edit().putString(Prefs.CACHE_LOCATION_PREFIX + owner, location == null ? INTERNAL : location)
                .apply();
    }

    /** 当前系统中可作为“应用专属缓存目录”的卷（仅可移除、非主卷）。 */
    static List<Choice> externalChoices(Context context) {
        List<Choice> choices = new ArrayList<>();
        File[] dirs = externalFilesDirs(context);
        if (dirs == null) return choices;
        for (File dir : dirs) {
            if (dir == null) continue;
            StorageVolume volume = storageVolume(context, dir);
            boolean removable = volume != null
                    ? volume.isRemovable() && !volume.isPrimary()
                    : Environment.isExternalStorageRemovable(dir);
            if (!removable) continue;
            String base = new File(dir, CacheStorage.ROOT).getAbsolutePath();
            String label = volume != null ? volume.getDescription(context) : context.getString(R.string.location_sd_card);
            if (label == null || label.trim().isEmpty()) label = context.getString(R.string.location_sd_card);
            choices.add(new Choice(EXTERNAL_PREFIX + base, label.trim()));
        }
        return choices;
    }

    static Availability inspect(Context context, long owner, String location) {
        String value = location == null || location.isEmpty() ? INTERNAL : location;
        if (value.equals(INTERNAL)) return new Availability(Code.READY, true, true, "");
        if (value.startsWith(EXTERNAL_PREFIX)) return inspectExternal(context, owner, value);
        if (value.startsWith(TREE_PREFIX)) return inspectTree(context, value);
        return new Availability(Code.INVALID, false, false, "");
    }

    private static Availability inspectExternal(Context context, long owner, String location) {
        String basePath = externalBase(location);
        if (basePath.isEmpty()) return new Availability(Code.INVALID, false, false, "");
        File targetBase = new File(basePath);
        File matchDir = null;
        File matchBase = null;
        File[] dirs = externalFilesDirs(context);
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir == null) continue;
                File candidate = new File(dir, CacheStorage.ROOT);
                if (sameFile(candidate, targetBase)) {
                    matchDir = dir;
                    matchBase = candidate;
                    break;
                }
            }
        }
        if (matchBase == null) {
            return new Availability(Code.VOLUME_ABSENT, false, false, "");
        }
        StorageVolume volume = storageVolume(context, matchDir);
        if (volume != null) {
            String state = volume.getState();
            if (Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) {
                return new Availability(Code.READ_ONLY, true, false, "");
            }
            if (!Environment.MEDIA_MOUNTED.equals(state)) {
                return new Availability(Code.VOLUME_UNMOUNTED, false, false, "");
            }
        }
        // 卷已挂载；目录首次使用时由 CacheFiles 创建。
        boolean writable = true;
        File ownerDir = new File(matchBase, Long.toString(owner));
        if (ownerDir.exists() && !ownerDir.canWrite()) {
            // 已有文件仍可读，但不能再写入；区分只读卷与目录权限异常。
            String state = volume == null ? "" : volume.getState();
            if (Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) {
                return new Availability(Code.READ_ONLY, true, false, "");
            }
            return new Availability(Code.PROVIDER_ERROR, true, false, "");
        }
        return new Availability(Code.READY, true, writable, "");
    }

    private static Availability inspectTree(Context context, String location) {
        Uri treeUri = treeUri(location);
        if (treeUri == null) return new Availability(Code.INVALID, false, false, "");
        boolean read = false;
        boolean write = false;
        try {
            for (android.content.UriPermission permission :
                    context.getContentResolver().getPersistedUriPermissions()) {
                if (permission.getUri().toString().equals(treeUri.toString())) {
                    read |= permission.isReadPermission();
                    write |= permission.isWritePermission();
                }
            }
        } catch (RuntimeException invalid) {
            return new Availability(Code.PERMISSION_LOST, false, false, "");
        }
        if (!read) return new Availability(Code.PERMISSION_LOST, false, false, "");

        // AOSP ExternalStorageProvider 的树文档 ID 以卷 ID 开头（primary:... 或 1A2B-3C4D:...）。
        if (EXTERNAL_DOCUMENTS_AUTHORITY.equals(treeUri.getAuthority())) {
            String volumeId = treeVolumeId(treeUri);
            if (volumeId != null && !"primary".equalsIgnoreCase(volumeId)) {
                StorageVolume volume = findVolume(context, volumeId);
                if (volume == null) return new Availability(Code.VOLUME_ABSENT, false, write, "");
                String state = volume.getState();
                if (Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) {
                    return new Availability(Code.READ_ONLY, isTreePresent(context, treeUri), false, "");
                }
                if (!Environment.MEDIA_MOUNTED.equals(state)) {
                    return new Availability(Code.VOLUME_UNMOUNTED, false, false, "");
                }
            }
        }
        Uri root;
        try {
            root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        } catch (RuntimeException invalid) {
            return new Availability(Code.INVALID, false, false, "");
        }
        try (android.database.Cursor cursor = context.getContentResolver().query(root,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor == null) return new Availability(Code.PROVIDER_ERROR, false, false, "");
            if (!cursor.moveToFirst()) return new Availability(Code.TREE_MISSING, false, false, "");
            return new Availability(Code.READY, true, write, "");
        } catch (SecurityException denied) {
            return new Availability(Code.PERMISSION_LOST, false, false, "");
        } catch (RuntimeException failure) {
            // 部分 provider 在拔卡后会抛 IllegalArgumentException / IllegalStateException。
            String text = failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
            if (text.contains("unmounted") || text.contains("not found") || text.contains("eject")) {
                return new Availability(Code.VOLUME_UNMOUNTED, false, false, "");
            }
            return new Availability(Code.PROVIDER_ERROR, false, false, "");
        }
    }

    private static boolean isTreePresent(Context context, Uri treeUri) {
        try {
            Uri root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            try (android.database.Cursor cursor = context.getContentResolver().query(root,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                return cursor != null && cursor.moveToFirst();
            }
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private static String treeVolumeId(Uri treeUri) {
        try {
            String id = DocumentsContract.getTreeDocumentId(treeUri);
            int colon = id.indexOf(':');
            return colon > 0 ? id.substring(0, colon) : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** 缓存位置是否可用（只读）。 */
    static boolean readable(Context context, long owner, String location) {
        return inspect(context, owner, location).readable;
    }

    /** 是否能作为下载目标（需要可写）。 */
    static boolean writable(Context context, long owner, String location) {
        return inspect(context, owner, location).writable;
    }

    static String label(Context context, String location) {
        int kind = kind(location);
        if (kind == KIND_TREE) {
            Uri uri = treeUri(location);
            String name = uri == null ? "" : treeDisplayName(context, uri);
            return name.isEmpty() ? context.getString(R.string.location_tree)
                    : context.getString(R.string.location_tree_label, name);
        }
        if (kind == KIND_EXTERNAL) {
            Choice choice = findExternalChoice(context, location);
            String name = choice == null ? context.getString(R.string.location_sd_card) : choice.label;
            return context.getString(R.string.location_external_label, name);
        }
        return context.getString(R.string.location_internal_label);
    }

    static String shortLabel(Context context, String location) {
        int kind = kind(location);
        if (kind == KIND_TREE) return context.getString(R.string.location_tree_short);
        if (kind == KIND_EXTERNAL) return context.getString(R.string.location_external_short);
        return context.getString(R.string.location_internal_short);
    }

    /** 当前目录的完整展示文本（路径或 content URI）。 */
    static String directoryText(Context context, long owner, String location) {
        int kind = kind(location);
        if (kind == KIND_TREE) {
            Uri uri = treeUri(location);
            return uri == null ? "" : uri.toString();
        }
        if (kind == KIND_EXTERNAL) {
            File base = new File(externalBase(location));
            return new File(base, Long.toString(owner)).getAbsolutePath();
        }
        // 应用私有目录对用户没有可操作意义；展示稳定的逻辑路径，避免暴露沙箱/临时路径。
        return "应用内部存储/audio_cache/" + owner;
    }

    static String treeDisplayName(Context context, Uri treeUri) {
        try {
            Uri root = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            try (android.database.Cursor cursor = context.getContentResolver().query(root,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (name != null && !name.trim().isEmpty()) return name.trim();
                }
            }
        } catch (RuntimeException ignored) {
            // 授权失效或 provider 不可用时退回 URI 末段。
        }
        String path = treeUri.getLastPathSegment();
        return path == null ? "" : path;
    }

    static Choice findExternalChoice(Context context, String location) {
        for (Choice choice : externalChoices(context)) {
            if (choice.key.equals(location)) return choice;
        }
        return null;
    }

    /** 可获取的剩余空间；未知返回 -1。 */
    static long freeBytes(Context context, long owner, String location) {
        int kind = kind(location);
        try {
            if (kind == KIND_INTERNAL) {
                File dir = CacheStorage.ownerDirectory(context, owner);
                return (dir.exists() ? dir : context.getFilesDir()).getUsableSpace();
            }
            if (kind == KIND_EXTERNAL) {
                Availability availability = inspect(context, owner, location);
                if (!availability.readable) return -1;
                File base = new File(externalBase(location));
                File ownerDir = new File(base, Long.toString(owner));
                return (ownerDir.exists() ? ownerDir : base).getUsableSpace();
            }
            Uri treeUri = treeUri(location);
            if (treeUri == null) return -1;
            if (EXTERNAL_DOCUMENTS_AUTHORITY.equals(treeUri.getAuthority())) {
                String volumeId = treeVolumeId(treeUri);
                if (volumeId == null || "primary".equalsIgnoreCase(volumeId)) {
                    return context.getFilesDir().getUsableSpace();
                }
                // 同一张 SD 卡上的应用专属目录可用空间最接近可写余量。
                File[] dirs = externalFilesDirs(context);
                if (dirs != null) {
                    for (File dir : dirs) {
                        if (dir == null) continue;
                        StorageVolume volume = storageVolume(context, dir);
                        if (volume != null && volume.getUuid() != null
                                && volume.getUuid().equalsIgnoreCase(volumeId)) {
                            long usable = dir.getUsableSpace();
                            if (usable > 0) return usable;
                        }
                    }
                }
                StorageVolume volume = findVolume(context, volumeId);
                if (volume != null && volume.getUuid() != null) {
                    try {
                        StorageManager manager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
                        if (manager != null) {
                            return manager.getAllocatableBytes(UUID.fromString(volume.getUuid()));
                        }
                    } catch (IOException | RuntimeException ignored) {
                        // 无法获取时按未知处理。
                    }
                }
            }
        } catch (RuntimeException ignored) {
            return -1;
        }
        return -1;
    }

    private static File[] externalFilesDirs(Context context) {
        try {
            return context.getExternalFilesDirs(null);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static StorageVolume storageVolume(Context context, File dir) {
        if (dir == null) return null;
        try {
            StorageManager manager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
            return manager == null ? null : manager.getStorageVolume(dir);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static StorageVolume findVolume(Context context, String volumeId) {
        try {
            StorageManager manager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
            if (manager == null) return null;
            for (StorageVolume volume : manager.getStorageVolumes()) {
                String uuid = volume.getUuid();
                if (uuid != null && uuid.equalsIgnoreCase(volumeId)) return volume;
            }
        } catch (RuntimeException ignored) {
            // 某些测试/定制系统不提供 StorageManager 卷列表。
        }
        return null;
    }

    private static boolean sameFile(File first, File second) {
        if (first == null || second == null) return false;
        try {
            return first.getCanonicalFile().equals(second.getCanonicalFile());
        } catch (IOException invalid) {
            return first.getAbsoluteFile().equals(second.getAbsoluteFile());
        }
    }
}
