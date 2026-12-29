package org.musiccloud.lite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.KeyEvent;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

import java.io.IOException;
import java.net.URL;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.SSLException;

/**
 * 精简播放服务：ExoPlayer 内核 + 平台 MediaSession / 前台通知 + 进程内 Binder。
 *
 * 播放策略：
 *  - 用户主动播放离线队列（queueCacheOnly）→ 始终使用可用本地文件；
 *  - 否则默认优先播放可用的本地“原声”缓存；没有原声时在线按用户偏好播放；
 *  - 已缓存本地原声时仍可主动选择在线音质（forceOnline 仅作用于当前曲，不删除本地原声）；
 *  - 在线流失败时当前曲临时回退到可用本地文件（cacheFallback），不会把后续歌曲锁在缓存模式；
 *  - 旧版低音质缓存保留可用：离线或在线失败时可回退，但不冒充原声，默认在线时不优先播放。
 * 断网回退保留播放进度与暂停意图，并用 loadGeneration + MediaItem id 丢弃过期的错误回调。
 * 上一首/下一首（含实体键）每次只切一首；专用上一首键短按也直接切到上一首。
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlaybackService extends Service {
    interface Listener {
        void onPlaybackChanged(PlayerSnapshot snapshot);
    }

    final class LocalBinder extends android.os.Binder {
        PlaybackService service() {
            return PlaybackService.this;
        }
    }

    private static final String CHANNEL_ID = "lite_playback";
    private static final int NOTICE_ID = 5200;
    private static final String ACTION_TOGGLE = "org.musiccloud.lite.action.TOGGLE";
    private static final String ACTION_NEXT = "org.musiccloud.lite.action.NEXT";
    private static final String ACTION_PREVIOUS = "org.musiccloud.lite.action.PREVIOUS";
    private static final String ACTION_STOP = "org.musiccloud.lite.action.STOP";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LocalBinder binder = new LocalBinder();
    private final List<Song> queue = new ArrayList<>();

    private ApiClient api;
    private DownloadStore store;
    private NotificationManager notifications;
    private SharedPreferences prefs;
    private PendingIntent openApp;
    private PendingIntent previousAction;
    private PendingIntent nextAction;
    private PendingIntent toggleAction;
    private PendingIntent stopAction;
    private ExoPlayer player;
    private MediaSession mediaSession;
    private MediaSession.Callback sessionCallback;
    private DefaultLoadErrorHandlingPolicy loadErrorPolicy;
    private Listener listener;

    private boolean foreground;
    private int index = -1;
    private Song current;
    private String onlinePreference = AudioQuality.ORIGINAL;
    private String requestedQuality = AudioQuality.ORIGINAL;
    private String actualQuality = "";
    private String error = "";
    private boolean usingCache;
    private boolean playing;
    private boolean playWhenReady;
    private boolean buffering;
    private boolean itemAttached;
    private boolean forceOnline;
    private boolean queueCacheOnly;
    private boolean cacheFallback;
    private long localEntryId = -1;
    private String localMime = "";
    private int loadGeneration;
    private String currentMediaId = "";
    private boolean attemptedOriginalFallback;
    private boolean attemptedCacheFallback;
    private boolean attemptedOnlineAfterCacheFailure;
    /** 在线失败后回退本地时的原始在线错误，用于本地回退也失败时给出准确原因。 */
    private String fallbackOnlineError = "";
    private long durationMs;

    /** Android 9 的 AppComponentFactory 通过 Class.newInstance() 创建 Service，必须是 public 无参构造器。 */
    public PlaybackService() {
        super();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        api = ApiClient.get(this);
        store = DownloadStore.get(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                getString(R.string.notification_channel_playback), NotificationManager.IMPORTANCE_LOW));
        prefs = getSharedPreferences(Prefs.FILE, MODE_PRIVATE);
        onlinePreference = AudioQuality.normalize(prefs.getString(Prefs.QUALITY, AudioQuality.ORIGINAL));
        requestedQuality = onlinePreference;

        openApp = PendingIntent.getActivity(this, 5300,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        previousAction = actionIntent(ACTION_PREVIOUS, 5301);
        toggleAction = actionIntent(ACTION_TOGGLE, 5302);
        nextAction = actionIntent(ACTION_NEXT, 5303);
        stopAction = actionIntent(ACTION_STOP, 5304);

        mediaSession = new MediaSession(this, "MusicCloudLite");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setSessionActivity(openApp);
        sessionCallback = new MediaSession.Callback() {
            @Override
            public void onPlay() {
                resume();
            }

            @Override
            public void onPause() {
                pause();
            }

            @Override
            public void onStop() {
                stopPlayback();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                previous();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo(pos);
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent event = mediaButtonIntent == null ? null
                        : mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT
                        || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PREVIOUS)) {
                    // 专用上一首/下一首键只在这里处理一次：仅 ACTION_DOWN(repeatCount=0) 切歌，
                    // 长按自动重复与 ACTION_UP 一律消费但不动作；不再调用 super，避免平台再次分派造成双跳。
                    // 通知动作使用独立 Service PendingIntent；Activity 不拦截按键，因此不存在第二条按键路径。
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        if (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT) next();
                        else previous();
                    }
                    return true;
                }
                // 播放/暂停、耳机单键/双击等仍交给平台默认逻辑，保留其音频焦点与双击语义。
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
        };
        mediaSession.setCallback(sessionCallback);

        loadErrorPolicy = new DefaultLoadErrorHandlingPolicy(3) {
            @Override
            public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {
                int status = httpStatus(loadErrorInfo.exception);
                if (status == 401 || status == 403 || status == 503 || isTerminalFailure(loadErrorInfo.exception)) {
                    return C.TIME_UNSET;
                }
                return super.getRetryDelayMsFor(loadErrorInfo);
            }
        };

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(8_000, 24_000, 800, 1_500)
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        DefaultMediaSourceFactory initialSource = new DefaultMediaSourceFactory(
                new LiteDataSource.Factory(api, this, this::onQualityObserved));
        initialSource.setLoadErrorHandlingPolicy(loadErrorPolicy);
        player = new ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(initialSource)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(), true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) {
                    main.post(PlaybackService.this::handleEnded);
                    return;
                }
                refreshFromPlayer();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                refreshFromPlayer();
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                refreshFromPlayer();
            }

            @Override
            public void onPlayerError(PlaybackException failure) {
                // 在错误发生的一刻记录代次与 MediaItem id；处理时若已切歌则丢弃，避免旧错误影响新歌。
                final int generation = loadGeneration;
                final String mediaId = player == null ? "" : mediaIdOf(player.getCurrentMediaItem());
                main.post(() -> handlePlayerError(failure, generation, mediaId));
            }
        });
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        listener = null;
        return false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return START_NOT_STICKY;
        switch (action) {
            case ACTION_TOGGLE:
                toggle();
                break;
            case ACTION_NEXT:
                next();
                break;
            case ACTION_PREVIOUS:
                previous();
                break;
            case ACTION_STOP:
                stopPlayback();
                return START_NOT_STICKY;
            default:
                stopSelf();
                return START_NOT_STICKY;
        }
        if (current == null) stopSelf();
        return START_NOT_STICKY;
    }

    // ───────────────────────── 供 Activity 调用的主线程接口 ─────────────────────────

    void setListener(Listener listener) {
        this.listener = listener;
        if (listener != null) listener.onPlaybackChanged(snapshot());
    }

    PlayerSnapshot snapshot() {
        long position = 0;
        long duration = durationMs;
        if (player != null) {
            position = Math.max(0, player.getCurrentPosition());
            long value = player.getDuration();
            if (value != C.TIME_UNSET && value > 0) duration = value;
        }
        return new PlayerSnapshot(current, index, queue.size(), playWhenReady, playing, buffering,
                usingCache, requestedQuality, actualQuality, error, position, duration,
                onlinePreference, cacheFallback, queueCacheOnly, localEntryId, localMime);
    }

    void play(List<Song> songs, int startIndex, String quality, boolean cacheOnly) {
        if (songs == null || songs.isEmpty()) return;
        if (!api.hasLocalSession()) {
            stopPlayback();
            return;
        }
        int start = Math.max(0, Math.min(startIndex, songs.size() - 1));
        queue.clear();
        queue.addAll(songs);
        index = start;
        current = queue.get(index);
        onlinePreference = AudioQuality.normalize(quality);
        prefs.edit().putString(Prefs.QUALITY, onlinePreference).apply();
        forceOnline = false;
        queueCacheOnly = cacheOnly;
        cacheFallback = false;
        requestedQuality = onlinePreference;
        loadCurrent(0, true, true);
    }

    void toggle() {
        if (current == null) {
            resume();
            return;
        }
        if (!error.isEmpty() || player == null || player.getPlayerError() != null) {
            resume();
            return;
        }
        // 按“期望播放状态”判断：通话等临时音频焦点抑制期间也允许用户真正暂停。
        if (player.getPlayWhenReady() || player.isPlaying()) {
            pause();
        } else {
            resume();
        }
    }

    private void pause() {
        if (player == null) return;
        player.pause();
    }

    private void resume() {
        if (current == null) {
            if (!queue.isEmpty() && index >= 0) loadCurrent(0, true, true);
            return;
        }
        if (!api.hasLocalSession()) {
            handleSessionExpired();
            return;
        }
        if (player == null) return;
        if (!error.isEmpty() || player.getPlayerError() != null) {
            long position = Math.max(0, player.getCurrentPosition());
            loadCurrent(position, true, true);
            return;
        }
        ensureForeground();
        if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        player.setPlayWhenReady(true);
        player.play();
        refreshFromPlayer();
    }

    /** 下一首：每次调用只前进一首；单曲队列不重载，避免实体键出现无意义重启。 */
    void next() {
        skip(1);
    }

    /** 上一首：无论当前播放多久都直接切到上一首（专用实体键短按也走这里）。 */
    void previous() {
        skip(-1);
    }

    private void skip(int delta) {
        if (queue.isEmpty() || queue.size() <= 1 || current == null || player == null) return;
        // 正常暂停时保持暂停；错误状态下按下一首/上一首则直接播放新曲，便于跳出不可播曲目。
        boolean autoPlay = playWhenReady || !error.isEmpty();
        index = (index + delta + queue.size()) % queue.size();
        current = queue.get(index);
        forceOnline = false;
        loadCurrent(0, autoPlay, true);
    }

    void seekTo(long positionMs) {
        if (current == null || player == null || !error.isEmpty()) return;
        long max = durationMs > 0 ? durationMs : (current.durationMs > 0 ? current.durationMs : Long.MAX_VALUE);
        long target = Math.max(0, Math.min(positionMs, max));
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        player.seekTo(target);
        updateSessionAndNotification();
        notifyListener();
    }

    /**
     * 用户主动切换在线音质：更新并持久化在线偏好，仅当前曲强制在线流（不删除/覆盖本地原声）。
     * 保持当前进度与暂停意图；从离线队列模式切换后队列恢复普通模式。
     */
    void selectOnlineQuality(long songId, String quality) {
        if (current == null || current.id != songId) return;
        String selected = AudioQuality.normalize(quality);
        onlinePreference = selected;
        prefs.edit().putString(Prefs.QUALITY, selected).apply();
        forceOnline = true;
        queueCacheOnly = false;
        long position = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        boolean autoPlay = playWhenReady || !error.isEmpty();
        loadCurrent(position, autoPlay, true);
    }

    /** 兼容旧调用：等同于选择在线音质（会触发当前曲在线流）。 */
    void setPreferredQuality(String quality) {
        if (current == null) {
            onlinePreference = AudioQuality.normalize(quality);
            prefs.edit().putString(Prefs.QUALITY, onlinePreference).apply();
            requestedQuality = onlinePreference;
            notifyListener();
            return;
        }
        selectOnlineQuality(current.id, quality);
    }

    /** 用户主动选择某个本地缓存条目（原声或旧版可用低音质）；保持在线偏好不变。 */
    void selectLocalEntry(long songId, long entryId) {
        if (current == null || current.id != songId || player == null) return;
        CacheEntry entry = store.find(api.userId(), entryId);
        if (entry == null || entry.songId != songId || !entry.done()) return;
        forceOnline = false;
        cacheFallback = false;
        attemptedOriginalFallback = false;
        attemptedCacheFallback = false;
        attemptedOnlineAfterCacheFailure = false;
        fallbackOnlineError = "";
        long position = Math.max(0, player.getCurrentPosition());
        boolean autoPlay = playWhenReady || !error.isEmpty();
        int generation = beginLoad(autoPlay);
        startLocal(entry, position, autoPlay, false, generation);
    }

    void stopPlayback() {
        loadGeneration++;
        queue.clear();
        index = -1;
        current = null;
        requestedQuality = onlinePreference;
        actualQuality = "";
        error = "";
        usingCache = false;
        cacheFallback = false;
        queueCacheOnly = false;
        forceOnline = false;
        localEntryId = -1;
        localMime = "";
        itemAttached = false;
        currentMediaId = "";
        playing = false;
        playWhenReady = false;
        buffering = false;
        durationMs = 0;
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        updateSession();
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        stopSelf();
        notifyListener();
    }

    // ───────────────────────── 加载与播放 ─────────────────────────

    private int beginLoad(boolean autoPlay) {
        int generation = ++loadGeneration;
        requestedQuality = onlinePreference;
        error = "";
        actualQuality = "";
        usingCache = false;
        cacheFallback = false;
        localEntryId = -1;
        localMime = "";
        buffering = true;
        playing = false;
        playWhenReady = autoPlay;
        itemAttached = false;
        durationMs = current == null ? 0 : current.durationMs;
        currentMediaId = current == null ? "" : current.id + ":" + generation;
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        return generation;
    }

    private void loadCurrent(long startPositionMs, boolean autoPlay, boolean freshAttempt) {
        if (current == null || player == null) return;
        if (freshAttempt) {
            attemptedOriginalFallback = false;
            attemptedCacheFallback = false;
            attemptedOnlineAfterCacheFailure = false;
            fallbackOnlineError = "";
        }
        int generation = beginLoad(autoPlay);
        long position = Math.max(0, startPositionMs);
        // 主线程只读索引候选，不在此处查询 provider/文件系统；文件有效性由 ExoPlayer 加载线程验证。
        List<CacheEntry> cached = store.cachedCandidatesForSong(api.userId(), current.id);
        CacheEntry originalLocal = firstOriginal(cached);
        CacheEntry bestLocal = bestLocal(cached);

        if (queueCacheOnly) {
            // 用户主动播放离线队列：只使用可用本地文件，不发起在线请求；这不是错误回退。
            if (bestLocal == null) {
                failBeforePlayback(getString(R.string.play_failed_cache_missing), false);
                return;
            }
            startLocal(bestLocal, position, autoPlay, false, generation);
            return;
        }

        boolean online = networkAvailable();
        if (!online) {
            if (bestLocal == null) {
                failBeforePlayback(getString(R.string.play_failed_offline), false);
                return;
            }
            startLocal(bestLocal, position, autoPlay, false, generation);
            return;
        }

        if (forceOnline) {
            startStream(current, onlinePreference, position, autoPlay, generation);
            return;
        }

        // 默认：有效本地原声优先；旧版低音质默认不优先，仅离线/在线失败时回退。
        if (originalLocal != null) {
            startLocal(originalLocal, position, autoPlay, false, generation);
            return;
        }
        startStream(current, onlinePreference, position, autoPlay, generation);
    }

    /** 用于非原声音质 503 降级：本次仅请求 original，不改变用户在线偏好，也不写回本地缓存。 */
    private void loadStreamOverride(String quality, long position, boolean autoPlay) {
        if (current == null || player == null) return;
        int generation = beginLoad(autoPlay);
        startStream(current, quality, Math.max(0, position), autoPlay, generation);
    }

    private static CacheEntry firstOriginal(List<CacheEntry> entries) {
        for (CacheEntry entry : entries) {
            if (entry.done() && AudioQuality.ORIGINAL.equals(entry.actualQuality)) return entry;
        }
        return null;
    }

    private static CacheEntry bestLocal(List<CacheEntry> entries) {
        CacheEntry original = firstOriginal(entries);
        if (original != null) return original;
        for (CacheEntry entry : entries) {
            if (entry.done()) return entry;
        }
        return null;
    }

    private void startStream(Song song, String quality, long position, boolean autoPlay, int generation) {
        if (player == null || current == null) return;
        String normalized = AudioQuality.normalize(quality);
        requestedQuality = normalized;
        usingCache = false;
        cacheFallback = false;
        localEntryId = -1;
        localMime = "";
        actualQuality = "";
        error = "";
        URL uri;
        try {
            uri = api.streamUri(song.id, normalized, generation);
        } catch (IOException failure) {
            failBeforePlayback(ApiClient.describe(failure), autoPlay);
            return;
        }
        if (autoPlay || foreground) ensureForeground();
        MediaItem item = new MediaItem.Builder()
                .setMediaId(currentMediaId)
                .setUri(uri.toString())
                .setMediaMetadata(mediaMetadata(song))
                .build();
        player.setMediaItem(item, position);
        itemAttached = true;
        player.prepare();
        player.setPlayWhenReady(autoPlay);
        updateSessionAndNotification();
        notifyListener();
    }

    private void startLocal(CacheEntry entry, long position, boolean autoPlay, boolean fallback, int generation) {
        if (player == null || current == null || entry == null) return;
        // 懒校验：主线程不执行 provider.query/文件检查；缺失、损坏或授权失效由 ExoPlayer 加载失败后处理。
        Uri uri = CacheFiles.playableUri(entry);
        if (uri == null) {
            failBeforePlayback(getString(R.string.cache_play_failed), autoPlay);
            return;
        }
        String quality = AudioQuality.normalize(entry.actualQuality);
        requestedQuality = quality;
        actualQuality = quality;
        usingCache = true;
        cacheFallback = fallback;
        localEntryId = entry.id;
        localMime = entry.mime;
        error = "";
        durationMs = entry.durationMs > 0 ? entry.durationMs : (current == null ? 0 : current.durationMs);
        if (autoPlay || foreground) ensureForeground();
        MediaItem.Builder builder = new MediaItem.Builder()
                .setMediaId(currentMediaId)
                .setUri(uri)
                .setMediaMetadata(mediaMetadata(current));
        if (!entry.mime.isEmpty()) builder.setMimeType(entry.mime);
        player.setMediaItem(builder.build(), Math.max(0, position));
        itemAttached = true;
        player.prepare();
        player.setPlayWhenReady(autoPlay);
        updateSessionAndNotification();
        notifyListener();
    }

    private void failBeforePlayback(String message, boolean autoPlay) {
        error = message;
        buffering = false;
        playing = false;
        playWhenReady = false;
        usingCache = false;
        cacheFallback = false;
        localEntryId = -1;
        localMime = "";
        actualQuality = "";
        itemAttached = false;
        currentMediaId = "";
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        updateSessionAndNotification();
        notifyListener();
    }

    private static androidx.media3.common.MediaMetadata mediaMetadata(Song song) {
        return new androidx.media3.common.MediaMetadata.Builder()
                .setTitle(song.title)
                .setArtist(song.artist)
                .setAlbumTitle(song.album.isEmpty() ? null : song.album)
                .setDurationMs(song.durationMs > 0 ? song.durationMs : C.TIME_UNSET)
                .setIsPlayable(true)
                .build();
    }

    private void onQualityObserved(int generation, long songId, String actual) {
        main.post(() -> {
            if (!itemAttached || generation != loadGeneration || current == null || current.id != songId || usingCache) return;
            if (!AudioQuality.isKnown(actual)) return;
            if (!actual.equals(actualQuality)) {
                actualQuality = actual;
                updateSessionAndNotification();
                notifyListener();
            }
        });
    }

    // ───────────────────────── 播放器事件与错误降级 ─────────────────────────

    private static String mediaIdOf(MediaItem item) {
        return item == null || item.mediaId == null ? "" : item.mediaId;
    }

    private void refreshFromPlayer() {
        if (player == null || current == null || !itemAttached) return;
        String mediaId = mediaIdOf(player.getCurrentMediaItem());
        if (!currentMediaId.isEmpty() && !mediaId.isEmpty() && !currentMediaId.equals(mediaId)) return;
        int state = player.getPlaybackState();
        playing = player.isPlaying();
        playWhenReady = player.getPlayWhenReady();
        buffering = state == Player.STATE_BUFFERING
                || (state == Player.STATE_IDLE && error.isEmpty() && playWhenReady);
        long value = player.getDuration();
        if (value != C.TIME_UNSET && value > 0) durationMs = value;
        updateSessionAndNotification();
        notifyListener();
    }

    private void handleEnded() {
        if (current == null || queue.isEmpty() || player == null || !error.isEmpty() || !itemAttached
                || player.getPlaybackState() != Player.STATE_ENDED) return;
        String mediaId = mediaIdOf(player.getCurrentMediaItem());
        if (!currentMediaId.isEmpty() && !mediaId.isEmpty() && !currentMediaId.equals(mediaId)) return;
        index = (index + 1) % queue.size();
        current = queue.get(index);
        forceOnline = false;
        // 自动下一首重新按默认策略选择载体：A 曲断网回退本地后，B 曲没有缓存仍应走在线播放。
        loadCurrent(0, true, true);
    }

    private void handlePlayerError(PlaybackException failure, int generation, String mediaId) {
        if (current == null || player == null) return;
        if (!itemAttached || generation != loadGeneration || currentMediaId.isEmpty()
                || !currentMediaId.equals(mediaId)) {
            return;
        }
        if (isAuthFailure(failure)) {
            handleSessionExpired();
            return;
        }
        long position = Math.max(0, player.getCurrentPosition());
        int status = httpStatus(failure);
        boolean wasCache = usingCache;
        // 错误发生时的期望播放状态：已暂停的歌回退后仍保持暂停，不突然开播。
        boolean autoPlay = playWhenReady;

        // 非原声音质返回 503：仅当前曲降级 original，不改变用户偏好；保持暂停意图与进度。
        if (!wasCache && status == 503 && !AudioQuality.ORIGINAL.equals(requestedQuality)
                && !attemptedOriginalFallback) {
            attemptedOriginalFallback = true;
            loadStreamOverride(AudioQuality.ORIGINAL, position, autoPlay);
            return;
        }
        // 在线流失败（断网、超时、服务不可用等）：当前曲临时回退到本地缓存候选，保持进度与暂停意图。
        // 候选只取自索引；本地文件是否可读由 ExoPlayer 加载线程验证，失败后再回到在线（若网络可用）。
        if (!wasCache && !attemptedCacheFallback) {
            List<CacheEntry> cached = store.cachedCandidatesForSong(api.userId(), current.id);
            CacheEntry local = bestLocal(cached);
            if (local != null) {
                attemptedCacheFallback = true;
                fallbackOnlineError = status == 503
                        ? getString(R.string.play_failed_quality) : ApiClient.describe(failure);
                int nextGeneration = beginLoad(autoPlay);
                startLocal(local, position, autoPlay, true, nextGeneration);
                return;
            }
        }

        // 本地缓存加载失败（文件缺失/损坏/位置不可用）：在线可用且不是用户指定的离线队列时回退在线流。
        // 已尝试过在线回退的情形不重复尝试，避免网络异常时在线/本地来回切换。
        if (wasCache && !cacheFallback && !queueCacheOnly && networkAvailable()
                && !attemptedOnlineAfterCacheFailure) {
            attemptedOnlineAfterCacheFailure = true;
            attemptedCacheFallback = true;
            loadStreamOverride(onlinePreference, position, autoPlay);
            return;
        }

        if (wasCache) {
            error = cacheFallback && !fallbackOnlineError.isEmpty()
                    ? fallbackOnlineError : getString(R.string.play_failed_cache_file);
        } else if (status == 503) {
            error = getString(R.string.play_failed_quality);
        } else {
            error = ApiClient.describe(failure);
        }
        playing = false;
        playWhenReady = false;
        buffering = false;
        cacheFallback = false;
        player.pause();
        player.setPlayWhenReady(false);
        updateSessionAndNotification();
        notifyListener();
    }

    private void handleSessionExpired() {
        api.signOut();
        loadGeneration++;
        itemAttached = false;
        error = getString(R.string.session_expired_playback);
        playing = false;
        playWhenReady = false;
        buffering = false;
        usingCache = false;
        cacheFallback = false;
        if (player != null) {
            player.pause();
            player.setPlayWhenReady(false);
        }
        updateSession();
        refreshNotification();
        notifyListener();
        stopPlayback();
    }

    private static int httpStatus(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpStatusException) return ((HttpStatusException) cause).status;
        }
        return 0;
    }

    private static boolean isAuthFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SessionExpiredException) return true;
            if (cause instanceof HttpStatusException) {
                int status = ((HttpStatusException) cause).status;
                if (status == 401 || status == 403) return true;
            }
        }
        return false;
    }

    private static boolean isTerminalFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SessionExpiredException || cause instanceof SSLException
                    || cause instanceof CertificateException) return true;
        }
        return false;
    }

    private boolean networkAvailable() {
        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (manager == null) return true;
        Network network = manager.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    // ───────────────────────── 会话状态与通知 ─────────────────────────

    private void updateSessionAndNotification() {
        updateSession();
        refreshNotification();
    }

    private void updateSession() {
        if (mediaSession == null) return;
        if (current == null) {
            mediaSession.setActive(false);
            mediaSession.setMetadata(new MediaMetadata.Builder().build());
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0, 0f)
                    .build());
            return;
        }
        boolean active = foreground || error.isEmpty();
        mediaSession.setActive(active);
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, current.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, current.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0, durationMs));
        if (!current.album.isEmpty()) metadata.putString(MediaMetadata.METADATA_KEY_ALBUM, current.album);
        mediaSession.setMetadata(metadata.build());

        long position = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        long buffered = player == null ? position : Math.max(position, player.getBufferedPosition());
        int state;
        if (!error.isEmpty()) state = PlaybackState.STATE_ERROR;
        else if (buffering && playWhenReady) state = PlaybackState.STATE_BUFFERING;
        else if (playing) state = PlaybackState.STATE_PLAYING;
        else state = PlaybackState.STATE_PAUSED;

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SEEK_TO;
        if (queue.size() > 1) {
            actions |= PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        }
        PlaybackState.Builder playback = new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, position, playing ? 1.0f : 0.0f)
                .setBufferedPosition(buffered);
        if (!error.isEmpty()) playback.setErrorMessage(error);
        mediaSession.setPlaybackState(playback.build());
    }

    private void refreshNotification() {
        if (!foreground || mediaSession == null || current == null) return;
        notifications.notify(NOTICE_ID, buildNotification());
    }

    private void ensureForeground() {
        if (mediaSession == null) return;
        if (!foreground) {
            startForegroundService(new Intent(this, PlaybackService.class));
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTICE_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTICE_ID, buildNotification());
            }
            foreground = true;
        } else {
            notifications.notify(NOTICE_ID, buildNotification());
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setColor(getColor(R.color.primary))
                .setContentIntent(openApp)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setSubText(getString(R.string.app_name));
        if (current != null) {
            String artist = current.artist;
            String text = artist + " · " + notificationSource();
            if (!error.isEmpty()) text = artist + " · " + getString(R.string.notification_play_error);
            builder.setContentTitle(current.title).setContentText(text);
        } else {
            builder.setContentTitle(getString(R.string.app_name))
                    .setContentText(getString(R.string.notification_preparing));
        }
        int toggleIcon = playWhenReady ? R.drawable.ic_stat_pause : R.drawable.ic_stat_play;
        String toggleLabel = getString(playWhenReady ? R.string.notification_pause : R.string.notification_play);
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_prev),
                getString(R.string.notification_prev), previousAction).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, toggleIcon), toggleLabel, toggleAction).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_next),
                getString(R.string.notification_next), nextAction).build());
        builder.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_stop),
                getString(R.string.notification_stop), stopAction).build());
        builder.setStyle(new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return builder.build();
    }

    private String notificationSource() {
        if (usingCache) {
            String base = localOriginal() ? getString(R.string.notification_local_original)
                    : getString(R.string.notification_local_legacy, AudioQuality.shortLabel(effectiveQuality()));
            return cacheFallback ? base + " · " + getString(R.string.player_cache_fallback) : base;
        }
        String base = AudioQuality.shortLabel(effectiveQuality());
        if (AudioQuality.isKnown(actualQuality) && !actualQuality.equals(onlinePreference)) {
            base += " · " + getString(R.string.player_preference_short, AudioQuality.shortLabel(onlinePreference));
        }
        return base;
    }

    private boolean localOriginal() {
        return usingCache && AudioQuality.ORIGINAL.equals(actualQuality);
    }

    private String effectiveQuality() {
        return AudioQuality.isKnown(actualQuality) ? actualQuality : requestedQuality;
    }

    private void notifyListener() {
        if (listener != null) listener.onPlaybackChanged(snapshot());
    }

    // ───────────────────────── 仅测试可见的 inspection 入口 ─────────────────────────

    MediaSession.Callback mediaSessionCallbackForTests() {
        return sessionCallback;
    }

    MediaSession mediaSessionForTests() {
        return mediaSession;
    }

    PendingIntent previousActionForTests() {
        return previousAction;
    }

    PendingIntent nextActionForTests() {
        return nextAction;
    }

    PendingIntent toggleActionForTests() {
        return toggleAction;
    }

    PendingIntent stopActionForTests() {
        return stopAction;
    }

    PendingIntent contentIntentForTests() {
        return openApp;
    }

    String debugErrorStateForTests() {
        String playerState = player == null ? "null"
                : "state=" + player.getPlaybackState() + " pwr=" + player.getPlayWhenReady()
                + " err=" + player.getPlayerError();
        return playerState;
    }

    @Override
    public void onDestroy() {
        loadGeneration++;
        listener = null;
        main.removeCallbacksAndMessages(null);
        if (player != null) {
            player.release();
            player = null;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.setCallback(null);
            mediaSession.release();
            mediaSession = null;
        }
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        super.onDestroy();
    }
}
