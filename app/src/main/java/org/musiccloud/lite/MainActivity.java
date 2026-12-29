package org.musiccloud.lite;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MusicCloudLite 唯一 Activity：登录 → 曲库 + 迷你播放条 → 播放页（封面/歌词共用舞台） / 离线缓存页（位置与空间）。
 * 页面均为平台 View，按需 inflate、关闭即移除；不引入 Compose/Material/AppCompat/第三方歌词库。
 */
public final class MainActivity extends Activity {
    static final String EXTRA_OPEN_CACHE = "open_cache";
    static final int REQUEST_OPEN_TREE = 1002;
    private static final int REQUEST_NOTIFICATIONS = 1001;
    private static final int STATE_CONTENT = 0;
    private static final int STATE_LOADING = 1;
    private static final int STATE_EMPTY = 2;
    private static final int STATE_SEARCH_EMPTY = 3;
    private static final int STATE_ERROR = 4;
    private static final int STATE_OFFLINE_EMPTY = 5;
    private static final int LYRIC_UNKNOWN = 0;
    private static final int LYRIC_LOADING = 1;
    private static final int LYRIC_LOADED = 2;
    private static final int LYRIC_EMPTY = 3;
    private static final int LYRIC_FAILED = 4;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lite-ui-io");
        thread.setDaemon(true);
        return thread;
    });
    /** 歌词独立线程：后端首次抓取可能较慢，不能阻塞曲库/音质/缓存刷新。 */
    private final ExecutorService lyricsIo = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lite-lyrics");
        thread.setDaemon(true);
        return thread;
    });
    /** 旧缓存歌词/封面回填线程（仅 Wi-Fi）。 */
    private final ExecutorService assetsIo = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lite-assets-backfill");
        thread.setDaemon(true);
        return thread;
    });
    private final DownloadEvents.Listener downloadListener = (type, progress) -> main.post(() -> {
        if (type == DownloadEvents.TYPE_PROGRESS) applyDownloadProgress(progress);
        else if (type == DownloadEvents.TYPE_CLEAR_RESULT) {
            handleServiceClearResult();
        }
        else scheduleCacheRefresh();
    });

    private ApiClient api;
    private DownloadStore store;
    private ImageLoader images;
    private SharedPreferences prefs;
    private FrameLayout root;

    // 启动/重连状态
    private View bootView;
    private ProgressBar bootProgress;
    private TextView bootMessage;
    private TextView bootError;
    private View bootActions;
    private TextView bootRetry;
    private TextView bootRelogin;
    private boolean restoreInProgress;

    // 登录页
    private View loginView;
    private EditText loginUsername;
    private EditText loginPassword;
    private TextView loginError;
    private TextView loginButton;
    private boolean loginInProgress;
    private int loginGeneration;

    // 首页
    private View homeView;
    private TextView homeSubtitle;
    private ImageButton homeRefresh;
    private ImageButton homeCache;
    private ImageButton homeLogout;
    private ImageButton searchClear;
    private EditText searchInput;
    private TextView offlineBanner;
    private ListView songList;
    private View homeState;
    private ProgressBar homeLoading;
    private ImageView homeStateIcon;
    private TextView homeStateTitle;
    private TextView homeStateBody;
    private TextView homeRetryButton;
    private View miniPlayerContainer;
    private View miniPlayer;
    private ImageView miniCover;
    private ImageView miniCoverPlaceholder;
    private TextView miniTitle;
    private TextView miniArtist;
    private ProgressBar miniProgress;
    private ImageButton miniToggle;
    private ImageButton miniNext;
    private SongAdapter songAdapter;

    // 播放页
    private View playerView;
    private View playerCoverFrame;
    private ImageView playerCover;
    private ImageView playerCoverPlaceholder;
    private TextView playerTitle;
    private TextView playerArtist;
    private TextView playerSourceTag;
    private SeekBar playerSeek;
    private TextView playerPosition;
    private TextView playerDuration;
    private TextView playerStatus;
    private ImageButton playerPrev;
    private ImageButton playerToggle;
    private ImageButton playerNext;
    private View playerQualityRow;
    private TextView playerQualityLabel;
    private View playerCacheRow;
    private TextView playerCacheLabel;
    private TextView playerTrackIndex;
    private TextView playerLyricsToggle;
    private View playerLyricsContainer;
    private ListView playerLyrics;
    private TextView playerLyricsStatus;
    private LyricAdapter lyricAdapter;
    private boolean showLyrics;
    private int lyricState = LYRIC_UNKNOWN;
    private int lyricRequestSeq;
    private long lyricSongId = -1;
    private Lyrics currentLyrics = Lyrics.EMPTY;
    private int lyricActiveIndex = -1;
    private boolean playerVisible;
    private long playerDisplayedSongId = -1;
    private boolean seeking;
    private AlertDialog qualityDialog;

    // 缓存页
    private View cacheView;
    private TextView cacheClear;
    private TextView cacheSummary;
    private ListView cacheList;
    private View cacheEmpty;
    private CacheAdapter cacheAdapter;
    private View cacheLocationRow;
    private TextView cacheLocationName;
    private TextView cacheLocationDetail;
    private TextView cacheLocationChange;
    private boolean cacheVisible;

    // 会话与数据
    private PlaybackService playbackService;
    private boolean bound;
    private boolean loggedIn;
    private boolean offlineMode;
    private boolean activityStarted;
    private boolean destroyed;
    private boolean downloadListenerRegistered;
    private long owner;
    private String preferredQuality = AudioQuality.ORIGINAL;
    private String query = "";
    private List<Song> allSongs = Collections.emptyList();
    private List<Song> visibleSongs = Collections.emptyList();
    private List<CacheEntry> cacheEntries = Collections.emptyList();
    private Map<Long, Integer> rowStatuses = new HashMap<>();
    private Map<Long, CacheAdapter.RowInfo> cacheRowInfos = Collections.emptyMap();
    private CacheModel cacheModel;
    private final Set<Long> assetBackfillRequested = new HashSet<>();
    private String libraryErrorMessage = "";
    private int libraryGeneration;
    private boolean loadingSongs;
    private boolean retryInProgress;
    private boolean cacheRefreshInFlight;
    private boolean cacheRefreshAgain;
    private boolean clearingCache;

    // 播放快照
    private PlayerSnapshot snapshot;
    private long lastPlayingSongId = -1;
    private String lastPlaybackError = "";
    private boolean tickerScheduled;

    // 音质信息
    private SongInfo qualityInfo = SongInfo.EMPTY;
    private long qualityInfoSongId = -1;
    private long qualityLoadingSongId = -1;
    private boolean qualityLoading;
    private boolean showQualityAfterLoad;
    private int qualityRequestSeq;

    // 待处理动作
    private List<Song> pendingQueue;
    private int pendingIndex;
    private boolean pendingCacheOnly;
    private boolean pendingOpenPlayer;
    private boolean pendingOpenCache;

    private final Runnable tickerRunnable = new Runnable() {
        @Override
        public void run() {
            tickerScheduled = false;
            tick();
        }
    };

    private final ServiceConnection playbackConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (destroyed || !(service instanceof PlaybackService.LocalBinder)) return;
            playbackService = ((PlaybackService.LocalBinder) service).service();
            playbackService.setListener(MainActivity.this::onPlaybackChanged);
            if (pendingQueue != null && !pendingQueue.isEmpty()) {
                List<Song> queue = pendingQueue;
                int index = pendingIndex;
                boolean cacheOnly = pendingCacheOnly;
                pendingQueue = null;
                pendingIndex = 0;
                pendingCacheOnly = false;
                playbackService.play(queue, index, preferredQuality, cacheOnly);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            playbackService = null;
        }
    };

    /** 一次缓存对账/界面刷新所需的完整快照（在 IO 线程构建，主线程应用）。 */
    private static final class CacheModel {
        final long owner;
        final ArrayList<CacheEntry> entries;
        final Map<Long, CacheAdapter.RowInfo> rowInfos;
        final Map<Long, DownloadStore.AssetState> assetStates;
        final String locationName;
        final String locationDetail;
        final int doneCount;
        final int runningCount;
        final int queuedCount;
        final int waitingWifiCount;
        final int waitingStorageCount;
        final int unavailableCount;
        final long totalDoneBytes;

        CacheModel(long owner, List<CacheEntry> entries, Map<Long, CacheAdapter.RowInfo> rowInfos,
                   Map<Long, DownloadStore.AssetState> assetStates, String locationName, String locationDetail,
                   int doneCount, int runningCount, int queuedCount, int waitingWifiCount,
                   int waitingStorageCount, int unavailableCount, long totalDoneBytes) {
            this.owner = owner;
            this.entries = new ArrayList<>(entries);
            this.rowInfos = rowInfos;
            this.assetStates = assetStates;
            this.locationName = locationName;
            this.locationDetail = locationDetail;
            this.doneCount = doneCount;
            this.runningCount = runningCount;
            this.queuedCount = queuedCount;
            this.waitingWifiCount = waitingWifiCount;
            this.waitingStorageCount = waitingStorageCount;
            this.unavailableCount = unavailableCount;
            this.totalDoneBytes = totalDoneBytes;
        }
    }

    // ───────────────────────── 生命周期 ─────────────────────────

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        root = findViewById(R.id.root);
        applyWindowEdgeToEdge();
        api = ApiClient.get(this);
        store = DownloadStore.get(this);
        images = ImageLoader.get(this);
        prefs = getSharedPreferences(Prefs.FILE, MODE_PRIVATE);
        preferredQuality = AudioQuality.normalize(prefs.getString(Prefs.QUALITY, AudioQuality.ORIGINAL));
        readIntent(getIntent());
        if (api.hasLocalSession()) restoreSession();
        else showLogin("");
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        if (!loggedIn || homeView == null) return;
        if (!api.hasLocalSession()) {
            handleSessionExpired();
            return;
        }
        registerDownloadEvents();
        handleServiceClearResult();
        bindPlayback();
        if (snapshot != null && !snapshot.idle()) onPlaybackChanged(snapshot);
        else if (playbackService != null) {
            PlayerSnapshot current = playbackService.snapshot();
            if (current != null) onPlaybackChanged(current);
        }
        if (playerVisible && showLyrics) {
            if (lyricState == LYRIC_UNKNOWN || lyricState == LYRIC_LOADING) ensureLyricsLoadedForCurrent(true);
            else if (lyricState == LYRIC_LOADED && currentLyrics.timed) {
                int index = currentLyrics.indexAt(snapshot == null ? 0 : snapshot.positionMs);
                lyricActiveIndex = index;
                if (lyricAdapter != null) lyricAdapter.setActiveIndex(index);
                scrollLyricsTo(index);
            }
        }
        scheduleCacheRefresh();
        resumeDownloadsIfNeeded();
        if (pendingOpenCache) {
            pendingOpenCache = false;
            openCache();
        }
    }

    @Override
    protected void onStop() {
        activityStarted = false;
        stopTicker();
        lyricRequestSeq++;
        if (lyricState == LYRIC_LOADING) lyricState = LYRIC_UNKNOWN;
        unregisterDownloadEvents();
        unbindPlayback();
        hideKeyboard();
        images.trim();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopTicker();
        unregisterDownloadEvents();
        unbindPlayback();
        dismissQualityDialog();
        io.shutdownNow();
        lyricsIo.shutdownNow();
        assetsIo.shutdownNow();
        images.trim();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readIntent(intent);
        if (pendingOpenCache && loggedIn && homeView != null) {
            pendingOpenCache = false;
            openCache();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_OPEN_TREE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                handleTreeSelection(data.getData(), data.getFlags());
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) images.trim();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (cacheVisible) {
            closeCache();
            return;
        }
        if (playerVisible) {
            closePlayer();
            return;
        }
        super.onBackPressed();
    }

    private void readIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_OPEN_CACHE, false)) {
            pendingOpenCache = true;
            intent.removeExtra(EXTRA_OPEN_CACHE);
        }
    }

    private void applyWindowEdgeToEdge() {
        Window window = getWindow();
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (Build.VERSION.SDK_INT >= 30) {
            Api30Insets.apply(window, root, dark);
        } else {
            // Android 8–10 不强制 edge-to-edge：使用实体色条，避免透明栏图标对比度问题。
            window.setStatusBarColor(getColor(R.color.surface));
            if (Build.VERSION.SDK_INT >= 27) {
                window.setNavigationBarColor(getColor(R.color.surface));
            } else {
                window.setNavigationBarColor(getColor(R.color.primary));
            }
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 27) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            window.getDecorView().setSystemUiVisibility(flags);
        }
    }

    /** 把 API 30+ 的 edge-to-edge 调用隔离到独立类，避免旧系统验证主类时解析新 API。 */
    private static final class Api30Insets {
        static void apply(Window window, View root, boolean dark) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
            }
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return WindowInsets.CONSUMED;
            });
        }
    }

    private void hideKeyboard() {
        InputMethodManager manager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (manager == null) return;
        View focus = getCurrentFocus();
        if (focus != null) manager.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        else if (root != null) manager.hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    // ───────────────────────── 启动与登录 ─────────────────────────

    private void restoreSession() {
        if (restoreInProgress) return;
        restoreInProgress = true;
        showBoot(getString(R.string.boot_restoring));
        long expectedOwner = api.userId();
        io.execute(() -> {
            try {
                api.restoreOnline();
                main.post(() -> {
                    restoreInProgress = false;
                    if (destroyed) return;
                    loggedIn = true;
                    owner = api.userId();
                    enterHome(false);
                    requestNotificationPermissionIfNeeded();
                });
            } catch (SessionExpiredException expired) {
                main.post(() -> {
                    restoreInProgress = false;
                    if (destroyed) return;
                    showLogin(getString(R.string.session_expired));
                });
            } catch (Exception error) {
                String message = ApiClient.describe(error);
                boolean offlineAvailable = false;
                if (api.hasLocalSession() && api.userId() == expectedOwner) {
                    try {
                        offlineAvailable = !store.doneEntries(expectedOwner).isEmpty();
                    } catch (RuntimeException ignored) {
                        offlineAvailable = false;
                    }
                }
                final boolean canGoOffline = offlineAvailable;
                main.post(() -> {
                    restoreInProgress = false;
                    if (destroyed) return;
                    if (canGoOffline) {
                        loggedIn = true;
                        owner = expectedOwner;
                        enterHome(true);
                    } else {
                        showConnectionError(message);
                    }
                });
            }
        });
    }

    private void showBoot(String message) {
        stopTicker();
        root.removeAllViews();
        clearOverlayRefs();
        clearHomeRefs();
        loginView = null;
        bootView = getLayoutInflater().inflate(R.layout.view_boot, root, false);
        bindBoot();
        root.addView(bootView);
        bootProgress.setVisibility(View.VISIBLE);
        bootMessage.setText(message);
        bootError.setVisibility(View.GONE);
        bootActions.setVisibility(View.GONE);
    }

    private void bindBoot() {
        bootProgress = bootView.findViewById(R.id.bootProgress);
        bootMessage = bootView.findViewById(R.id.bootMessage);
        bootError = bootView.findViewById(R.id.bootError);
        bootActions = bootView.findViewById(R.id.bootActions);
        bootRetry = bootView.findViewById(R.id.bootRetry);
        bootRelogin = bootView.findViewById(R.id.bootRelogin);
        bootRetry.setOnClickListener(view -> {
            if (!restoreInProgress) restoreSession();
        });
        bootRelogin.setOnClickListener(view -> {
            resetSessionState();
            showLogin("");
        });
    }

    private void showConnectionError(String detail) {
        if (bootView == null || bootMessage == null) {
            showBoot(getString(R.string.connection_error_title));
        }
        bootProgress.setVisibility(View.GONE);
        bootMessage.setText(R.string.connection_error_title);
        bootError.setText(detail);
        bootError.setVisibility(View.VISIBLE);
        bootActions.setVisibility(View.VISIBLE);
    }

    private void showLogin(String message) {
        stopTicker();
        dismissQualityDialog();
        closePlayer();
        closeCache();
        unbindPlayback();
        unregisterDownloadEvents();
        loggedIn = false;
        loginInProgress = false;
        restoreInProgress = false;
        retryInProgress = false;
        loadingSongs = false;
        loginGeneration++;
        cacheModel = null;
        cacheRowInfos = Collections.emptyMap();
        cacheEntries = Collections.emptyList();
        assetBackfillRequested.clear();
        root.removeAllViews();
        clearOverlayRefs();
        clearHomeRefs();
        bootView = null;
        loginView = getLayoutInflater().inflate(R.layout.view_login, root, false);
        bindLogin();
        root.addView(loginView);
        String saved = prefs.getString(Prefs.USERNAME, "");
        loginUsername.setText(saved);
        loginPassword.setText("");
        loginButton.setEnabled(true);
        loginButton.setText(R.string.login);
        loginError.setVisibility(View.GONE);
        if (message != null && !message.isEmpty()) showLoginError(message);
    }

    private void bindLogin() {
        loginUsername = loginView.findViewById(R.id.loginUsername);
        loginPassword = loginView.findViewById(R.id.loginPassword);
        loginError = loginView.findViewById(R.id.loginError);
        loginButton = loginView.findViewById(R.id.loginButton);
        loginButton.setOnClickListener(view -> submitLogin());
        loginUsername.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                loginPassword.requestFocus();
                return true;
            }
            return false;
        });
        loginPassword.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitLogin();
                return true;
            }
            return false;
        });
    }

    private void showLoginError(String message) {
        if (loginError == null) return;
        loginError.setText(message);
        loginError.setVisibility(View.VISIBLE);
    }

    private void submitLogin() {
        if (loginInProgress || loginView == null) return;
        String name = loginUsername.getText().toString().trim();
        String secret = loginPassword.getText().toString();
        if (name.isEmpty()) {
            showLoginError(getString(R.string.login_required_username));
            loginUsername.requestFocus();
            return;
        }
        if (secret.isEmpty()) {
            showLoginError(getString(R.string.login_required_password));
            loginPassword.requestFocus();
            return;
        }
        hideKeyboard();
        loginInProgress = true;
        int generation = ++loginGeneration;
        loginButton.setEnabled(false);
        loginButton.setText(R.string.logging_in);
        loginError.setVisibility(View.GONE);
        prefs.edit().putString(Prefs.USERNAME, name).apply();
        io.execute(() -> {
            try {
                api.signIn(name, secret);
                main.post(() -> {
                    if (destroyed || generation != loginGeneration) return;
                    loginInProgress = false;
                    loggedIn = true;
                    owner = api.userId();
                    enterHome(false);
                    requestNotificationPermissionIfNeeded();
                });
            } catch (Exception error) {
                String message = ApiClient.describe(error);
                main.post(() -> {
                    if (destroyed || generation != loginGeneration || loginView == null) return;
                    loginInProgress = false;
                    loginButton.setEnabled(true);
                    loginButton.setText(R.string.login);
                    showLoginError(message);
                });
            }
        });
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        if (prefs.getBoolean(Prefs.NOTIFICATIONS_ASKED, false)) return;
        prefs.edit().putBoolean(Prefs.NOTIFICATIONS_ASKED, true).apply();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
    }

    // ───────────────────────── 首页与曲库 ─────────────────────────

    private void enterHome(boolean offline) {
        stopTicker();
        dismissQualityDialog();
        closePlayer();
        closeCache();
        clearHomeRefs();
        clearOverlayRefs();
        libraryGeneration++;
        libraryErrorMessage = "";
        loadingSongs = false;
        retryInProgress = false;
        cacheRefreshInFlight = false;
        cacheRefreshAgain = false;
        clearingCache = false;
        cacheEntries = Collections.emptyList();
        cacheRowInfos = Collections.emptyMap();
        cacheModel = null;
        assetBackfillRequested.clear();
        rowStatuses = new HashMap<>();
        allSongs = Collections.emptyList();
        visibleSongs = Collections.emptyList();
        snapshot = null;
        lastPlayingSongId = -1;
        lastPlaybackError = "";
        playerDisplayedSongId = -1;
        qualityInfo = SongInfo.EMPTY;
        qualityInfoSongId = -1;
        qualityLoadingSongId = -1;
        qualityLoading = false;
        showQualityAfterLoad = false;
        qualityRequestSeq++;
        query = "";
        pendingQueue = null;
        pendingIndex = 0;
        pendingCacheOnly = false;
        pendingOpenPlayer = false;
        offlineMode = offline;
        loggedIn = true;
        owner = api.userId();
        preferredQuality = AudioQuality.normalize(prefs.getString(Prefs.QUALITY, AudioQuality.ORIGINAL));
        resetLyricsStateInternal();

        loginView = null;
        bootView = null;
        homeView = getLayoutInflater().inflate(R.layout.view_home, root, false);
        bindHome();
        root.removeAllViews();
        root.addView(homeView);
        registerDownloadEvents();
        bindPlayback();
        scheduleCacheRefresh();
        resumeDownloadsIfNeeded();
        if (offlineMode) {
            loadingSongs = true;
            applyFilter();
        } else {
            loadOnlineLibrary();
        }
        if (pendingOpenCache) {
            pendingOpenCache = false;
            openCache();
        }
    }

    private void clearHomeRefs() {
        homeView = null;
        homeSubtitle = null;
        homeRefresh = null;
        homeCache = null;
        homeLogout = null;
        searchClear = null;
        searchInput = null;
        offlineBanner = null;
        songList = null;
        homeState = null;
        homeLoading = null;
        homeStateIcon = null;
        homeStateTitle = null;
        homeStateBody = null;
        homeRetryButton = null;
        miniPlayerContainer = null;
        miniPlayer = null;
        miniCover = null;
        miniCoverPlaceholder = null;
        miniTitle = null;
        miniArtist = null;
        miniProgress = null;
        miniToggle = null;
        miniNext = null;
        songAdapter = null;
    }

    private void clearOverlayRefs() {
        playerView = null;
        playerVisible = false;
        playerDisplayedSongId = -1;
        seeking = false;
        playerCoverFrame = null;
        playerCover = null;
        playerCoverPlaceholder = null;
        playerTitle = null;
        playerArtist = null;
        playerSourceTag = null;
        playerSeek = null;
        playerPosition = null;
        playerDuration = null;
        playerStatus = null;
        playerPrev = null;
        playerToggle = null;
        playerNext = null;
        playerQualityRow = null;
        playerQualityLabel = null;
        playerCacheRow = null;
        playerCacheLabel = null;
        playerTrackIndex = null;
        playerLyricsToggle = null;
        playerLyricsContainer = null;
        playerLyrics = null;
        playerLyricsStatus = null;
        lyricAdapter = null;
        showLyrics = false;
        resetLyricsStateInternal();
        cacheView = null;
        cacheVisible = false;
        cacheAdapter = null;
        cacheClear = null;
        cacheSummary = null;
        cacheList = null;
        cacheEmpty = null;
        cacheLocationRow = null;
        cacheLocationName = null;
        cacheLocationDetail = null;
        cacheLocationChange = null;
    }

    private void bindHome() {
        homeSubtitle = homeView.findViewById(R.id.homeSubtitle);
        homeRefresh = homeView.findViewById(R.id.homeRefresh);
        homeCache = homeView.findViewById(R.id.homeCache);
        homeLogout = homeView.findViewById(R.id.homeLogout);
        searchInput = homeView.findViewById(R.id.searchInput);
        searchClear = homeView.findViewById(R.id.searchClear);
        offlineBanner = homeView.findViewById(R.id.offlineBanner);
        songList = homeView.findViewById(R.id.songList);
        homeState = homeView.findViewById(R.id.homeState);
        homeLoading = homeView.findViewById(R.id.homeLoading);
        homeStateIcon = homeView.findViewById(R.id.homeStateIcon);
        homeStateTitle = homeView.findViewById(R.id.homeStateTitle);
        homeStateBody = homeView.findViewById(R.id.homeStateBody);
        homeRetryButton = homeView.findViewById(R.id.homeRetryButton);
        miniPlayerContainer = homeView.findViewById(R.id.miniPlayerContainer);
        miniPlayer = homeView.findViewById(R.id.miniPlayer);
        miniCover = homeView.findViewById(R.id.miniCover);
        miniCoverPlaceholder = homeView.findViewById(R.id.miniCoverPlaceholder);
        miniTitle = homeView.findViewById(R.id.miniTitle);
        miniArtist = homeView.findViewById(R.id.miniArtist);
        miniProgress = homeView.findViewById(R.id.miniProgress);
        miniToggle = homeView.findViewById(R.id.miniToggle);
        miniNext = homeView.findViewById(R.id.miniNext);

        songAdapter = new SongAdapter(this, images, owner, !offlineMode, this::handleCacheClickForSong);
        songList.setAdapter(songAdapter);
        songList.setEmptyView(null);
        songList.setOnItemClickListener((parent, view, position, id) -> {
            if (!loggedIn || position < 0 || position >= visibleSongs.size()) return;
            Song song = visibleSongs.get(position);
            if (song == null) return;
            requestPlay(new ArrayList<>(visibleSongs), position, false, true);
        });

        homeRefresh.setOnClickListener(view -> {
            if (loadingSongs || retryInProgress) return;
            if (offlineMode) retryOnline();
            else loadOnlineLibrary();
        });
        homeCache.setOnClickListener(view -> openCache());
        homeLogout.setOnClickListener(view -> confirmLogout());
        homeRetryButton.setOnClickListener(view -> {
            if (offlineMode) retryOnline();
            else loadOnlineLibrary();
        });
        searchClear.setOnClickListener(view -> searchInput.setText(""));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) { }

            @Override
            public void afterTextChanged(Editable s) {
                query = s == null ? "" : s.toString();
                if (searchClear != null) searchClear.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
                applyFilter();
            }
        });
        searchInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard();
                applyFilter();
                return true;
            }
            return false;
        });
        miniPlayer.setOnClickListener(view -> openPlayer());
        miniToggle.setOnClickListener(view -> {
            if (playbackService == null) {
                toast(R.string.player_not_ready);
                return;
            }
            playbackService.toggle();
        });
        miniNext.setOnClickListener(view -> {
            if (playbackService == null) {
                toast(R.string.player_not_ready);
                return;
            }
            playbackService.next();
        });
    }

    private void loadOnlineLibrary() {
        if (!loggedIn || loadingSongs) return;
        loadingSongs = true;
        libraryErrorMessage = "";
        libraryGeneration++;
        final int generation = libraryGeneration;
        final long expectedOwner = owner;
        applyFilter();
        io.execute(() -> {
            try {
                List<Song> songs = api.songs();
                main.post(() -> {
                    if (destroyed || !loggedIn || owner != expectedOwner || generation != libraryGeneration) return;
                    loadingSongs = false;
                    offlineMode = false;
                    libraryErrorMessage = "";
                    allSongs = songs;
                    if (songAdapter != null) songAdapter.setAllowNetworkCovers(true);
                    applyFilter();
                    if (playerVisible && snapshot != null && !snapshot.idle()) {
                        requestQualityInfo(snapshot.song, false);
                    }
                    scheduleCacheRefresh();
                    resumeDownloadsIfNeeded();
                });
            } catch (SessionExpiredException expired) {
                main.post(() -> {
                    if (destroyed || generation != libraryGeneration || !loggedIn) return;
                    loadingSongs = false;
                    handleSessionExpired();
                });
            } catch (Exception error) {
                String message = ApiClient.describe(error);
                CacheModel model = loadCacheModel(expectedOwner);
                final boolean offlineAvailable = model.doneCount > 0;
                main.post(() -> {
                    if (destroyed || !loggedIn || owner != expectedOwner || generation != libraryGeneration) return;
                    loadingSongs = false;
                    if (offlineAvailable) {
                        offlineMode = true;
                        dismissQualityDialog();
                        if (songAdapter != null) songAdapter.setAllowNetworkCovers(false);
                        applyCacheModel(model);
                    } else {
                        offlineMode = false;
                        libraryErrorMessage = message;
                        applyFilter();
                    }
                });
            }
        });
    }

    /** 离线模式下点击刷新：先验证会话，再重新拉取曲库。 */
    private void retryOnline() {
        if (!loggedIn || retryInProgress || loadingSongs) return;
        retryInProgress = true;
        updateRefreshBusy();
        final long expectedOwner = owner;
        io.execute(() -> {
            try {
                api.restoreOnline();
                main.post(() -> {
                    retryInProgress = false;
                    if (destroyed || !loggedIn || owner != expectedOwner) return;
                    offlineMode = false;
                    if (songAdapter != null) songAdapter.setAllowNetworkCovers(true);
                    loadOnlineLibrary();
                });
            } catch (SessionExpiredException expired) {
                main.post(() -> {
                    retryInProgress = false;
                    if (destroyed) return;
                    handleSessionExpired();
                });
            } catch (Exception error) {
                main.post(() -> {
                    retryInProgress = false;
                    updateRefreshBusy();
                    if (destroyed || !loggedIn || owner != expectedOwner) return;
                    toast(R.string.offline_retry_failed);
                });
            }
        });
    }

    private void applyFilter() {
        if (homeView == null) return;
        String needle = query.trim();
        if (needle.isEmpty()) {
            visibleSongs = allSongs;
        } else {
            List<Song> filtered = new ArrayList<>();
            for (Song song : allSongs) {
                if (song.matches(needle)) filtered.add(song);
            }
            visibleSongs = filtered;
        }
        rebuildRowStatuses();
        if (songAdapter != null) {
            songAdapter.setAllowNetworkCovers(!offlineMode);
            songAdapter.setData(visibleSongs, rowStatuses, playingSongId());
        }
        if (offlineBanner != null) offlineBanner.setVisibility(offlineMode ? View.VISIBLE : View.GONE);
        if (searchClear != null) searchClear.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);

        int state;
        if (loadingSongs && allSongs.isEmpty()) {
            state = STATE_LOADING;
        } else if (!libraryErrorMessage.isEmpty() && !offlineMode) {
            state = STATE_ERROR;
        } else if (offlineMode && allSongs.isEmpty()) {
            state = STATE_OFFLINE_EMPTY;
        } else if (allSongs.isEmpty()) {
            state = STATE_EMPTY;
        } else if (visibleSongs.isEmpty()) {
            state = STATE_SEARCH_EMPTY;
        } else {
            state = STATE_CONTENT;
        }
        if (homeSubtitle != null) {
            if (state == STATE_LOADING) homeSubtitle.setText(R.string.loading_more);
            else if (state == STATE_ERROR) homeSubtitle.setText(R.string.library_error);
            else if (offlineMode) {
                homeSubtitle.setText(needle.isEmpty()
                        ? getString(R.string.library_cached, allSongs.size())
                        : getString(R.string.library_filtered, visibleSongs.size()));
            } else if (needle.isEmpty()) {
                homeSubtitle.setText(getString(R.string.library_all, allSongs.size()));
            } else {
                homeSubtitle.setText(getString(R.string.library_filtered, visibleSongs.size()));
            }
        }
        applyLibraryState(state);
        updateRefreshBusy();
    }

    private void applyLibraryState(int state) {
        if (homeState == null) return;
        if (state == STATE_CONTENT) {
            homeState.setVisibility(View.GONE);
            songList.setVisibility(View.VISIBLE);
            return;
        }
        homeState.setVisibility(View.VISIBLE);
        songList.setVisibility(View.GONE);
        homeLoading.setVisibility(state == STATE_LOADING ? View.VISIBLE : View.GONE);
        homeStateIcon.setVisibility(state == STATE_LOADING ? View.GONE : View.VISIBLE);
        homeStateBody.setVisibility(View.GONE);
        homeStateBody.setText("");
        homeRetryButton.setVisibility(View.GONE);
        int tint = getColor(R.color.outline);
        switch (state) {
            case STATE_LOADING:
                homeStateTitle.setText(R.string.loading_more);
                break;
            case STATE_EMPTY:
                homeStateIcon.setImageResource(R.drawable.ic_music_note);
                homeStateIcon.setImageTintList(ColorStateList.valueOf(tint));
                homeStateTitle.setText(R.string.library_empty);
                break;
            case STATE_SEARCH_EMPTY:
                homeStateIcon.setImageResource(R.drawable.ic_search);
                homeStateIcon.setImageTintList(ColorStateList.valueOf(tint));
                homeStateTitle.setText(R.string.search_empty);
                break;
            case STATE_ERROR:
                homeStateIcon.setImageResource(R.drawable.ic_error);
                homeStateIcon.setImageTintList(null);
                homeStateTitle.setText(R.string.library_error);
                homeStateBody.setText(libraryErrorMessage);
                homeStateBody.setVisibility(View.VISIBLE);
                homeRetryButton.setVisibility(View.VISIBLE);
                break;
            case STATE_OFFLINE_EMPTY:
                homeStateIcon.setImageResource(R.drawable.ic_download);
                homeStateIcon.setImageTintList(ColorStateList.valueOf(tint));
                homeStateTitle.setText(R.string.cache_empty_title);
                homeStateBody.setText(R.string.offline_empty_body);
                homeStateBody.setVisibility(View.VISIBLE);
                homeRetryButton.setVisibility(View.VISIBLE);
                break;
            default:
                break;
        }
    }

    private void updateRefreshBusy() {
        if (homeRefresh == null) return;
        boolean busy = loadingSongs || retryInProgress;
        homeRefresh.setEnabled(!busy);
        homeRefresh.setAlpha(busy ? 0.4f : 1f);
    }

    private void resumeDownloadsIfNeeded() {
        if (!loggedIn || !api.hasLocalSession() || clearingCache) return;
        final long expectedOwner = owner;
        io.execute(() -> {
            boolean pending;
            try {
                pending = store.hasUnfinished(expectedOwner);
            } catch (RuntimeException ignored) {
                pending = false;
            }
            if (!pending) return;
            main.post(() -> {
                if (!destroyed && loggedIn && owner == expectedOwner && !clearingCache) ensureDownloadsStarted();
            });
        });
    }

    // ───────────────────────── 播放器连接与界面 ─────────────────────────

    private void bindPlayback() {
        if (bound || !loggedIn) return;
        Intent intent = new Intent(this, PlaybackService.class);
        try {
            bound = bindService(intent, playbackConnection, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException failure) {
            bound = false;
        }
        if (!bound) toast(R.string.player_not_ready);
    }

    private void unbindPlayback() {
        if (!bound) {
            playbackService = null;
            return;
        }
        if (playbackService != null) {
            try {
                playbackService.setListener(null);
            } catch (RuntimeException ignored) {
                // 服务已断开。
            }
        }
        try {
            unbindService(playbackConnection);
        } catch (IllegalArgumentException ignored) {
            // 已经解除绑定。
        }
        bound = false;
        playbackService = null;
    }

    private void requestPlay(List<Song> songs, int index, boolean cacheOnly, boolean openPlayerAfter) {
        if (!loggedIn || songs == null || songs.isEmpty()) return;
        if (!api.hasLocalSession()) {
            main.post(this::handleSessionExpired);
            return;
        }
        if (playbackService == null) {
            pendingQueue = new ArrayList<>(songs);
            pendingIndex = Math.max(0, Math.min(index, songs.size() - 1));
            pendingCacheOnly = cacheOnly;
            pendingOpenPlayer = openPlayerAfter;
            bindPlayback();
            toast(R.string.player_not_ready);
            return;
        }
        pendingOpenPlayer = openPlayerAfter;
        playbackService.play(new ArrayList<>(songs), index, preferredQuality, cacheOnly);
    }

    private void onPlaybackChanged(PlayerSnapshot next) {
        if (destroyed) return;
        if (loggedIn && !api.hasLocalSession()) {
            main.post(this::handleSessionExpired);
            return;
        }
        snapshot = next;
        if (next == null || next.idle()) {
            lastPlayingSongId = -1;
            lastPlaybackError = "";
            if (playerVisible) closePlayer();
            if (homeView != null) {
                if (miniPlayerContainer != null) miniPlayerContainer.setVisibility(View.GONE);
                updateRowStatusesAndAdapter();
            }
            stopTicker();
            return;
        }
        long songId = next.song.id;
        if (songId != lastPlayingSongId) {
            lastPlayingSongId = songId;
            lastPlaybackError = "";
            updateRowStatusesAndAdapter();
        }
        updateMiniPlayer(next);
        if (playerVisible) updatePlayerOverlay(next);
        updatePositions(next);
        if (!next.error.isEmpty() && !next.error.equals(lastPlaybackError)) {
            lastPlaybackError = next.error;
            toast(next.error);
        } else if (next.error.isEmpty()) {
            lastPlaybackError = "";
        }
        if (pendingOpenPlayer) {
            pendingOpenPlayer = false;
            openPlayer();
        }
        startTickerIfNeeded();
    }

    private void updateRowStatusesAndAdapter() {
        if (homeView == null) return;
        rebuildRowStatuses();
        if (songAdapter != null) songAdapter.setData(visibleSongs, rowStatuses, playingSongId());
    }

    private long playingSongId() {
        return snapshot != null && !snapshot.idle() ? snapshot.song.id : -1;
    }

    private void updateMiniPlayer(PlayerSnapshot state) {
        if (miniPlayerContainer == null) return;
        if (state == null || state.idle()) {
            miniPlayerContainer.setVisibility(View.GONE);
            return;
        }
        miniPlayerContainer.setVisibility(View.VISIBLE);
        miniTitle.setText(state.song.title);
        miniArtist.setText(state.song.artist);
        int coverPx = Math.round(56 * getResources().getDisplayMetrics().density);
        images.loadSong(owner, state.song.id, state.song.cover, miniCover, miniCoverPlaceholder, coverPx, !offlineMode);
        miniToggle.setImageResource(state.playWhenReady ? R.drawable.ic_pause : R.drawable.ic_play);
        miniToggle.setContentDescription(getString(state.playWhenReady ? R.string.content_pause : R.string.content_play));
    }

    private void openPlayer() {
        if (!loggedIn || snapshot == null || snapshot.idle() || homeView == null) return;
        if (playerView == null) {
            playerView = getLayoutInflater().inflate(R.layout.view_player, root, false);
            bindPlayer();
            root.addView(playerView);
            if (cacheView != null) cacheView.bringToFront();
        }
        playerVisible = true;
        playerDisplayedSongId = -1;
        seeking = false;
        showLyrics = false;
        resetLyricsStateInternal();
        setLyricsVisible(false);
        PlayerSnapshot fresh = playbackService != null ? playbackService.snapshot() : snapshot;
        if (fresh != null) snapshot = fresh;
        updatePlayerOverlay(snapshot);
        startTickerIfNeeded();
    }

    private void closePlayer() {
        lyricRequestSeq++;
        if (playerView != null) root.removeView(playerView);
        playerView = null;
        playerVisible = false;
        playerDisplayedSongId = -1;
        seeking = false;
        pendingOpenPlayer = false;
        playerCoverFrame = null;
        playerCover = null;
        playerCoverPlaceholder = null;
        playerTitle = null;
        playerArtist = null;
        playerSourceTag = null;
        playerSeek = null;
        playerPosition = null;
        playerDuration = null;
        playerStatus = null;
        playerPrev = null;
        playerToggle = null;
        playerNext = null;
        playerQualityRow = null;
        playerQualityLabel = null;
        playerCacheRow = null;
        playerCacheLabel = null;
        playerTrackIndex = null;
        playerLyricsToggle = null;
        playerLyricsContainer = null;
        playerLyrics = null;
        playerLyricsStatus = null;
        lyricAdapter = null;
        showLyrics = false;
        lyricState = LYRIC_UNKNOWN;
        lyricSongId = -1;
        currentLyrics = Lyrics.EMPTY;
        lyricActiveIndex = -1;
    }

    private void bindPlayer() {
        ImageButton playerBack = playerView.findViewById(R.id.playerBack);
        playerCoverFrame = playerView.findViewById(R.id.playerCoverFrame);
        playerCover = playerView.findViewById(R.id.playerCover);
        playerCoverPlaceholder = playerView.findViewById(R.id.playerCoverPlaceholder);
        playerTitle = playerView.findViewById(R.id.playerTitle);
        playerArtist = playerView.findViewById(R.id.playerArtist);
        playerSourceTag = playerView.findViewById(R.id.playerSourceTag);
        playerSeek = playerView.findViewById(R.id.playerSeek);
        playerPosition = playerView.findViewById(R.id.playerPosition);
        playerDuration = playerView.findViewById(R.id.playerDuration);
        playerStatus = playerView.findViewById(R.id.playerStatus);
        playerPrev = playerView.findViewById(R.id.playerPrev);
        playerToggle = playerView.findViewById(R.id.playerToggle);
        playerNext = playerView.findViewById(R.id.playerNext);
        playerQualityRow = playerView.findViewById(R.id.playerQualityRow);
        playerQualityLabel = playerView.findViewById(R.id.playerQualityLabel);
        playerCacheRow = playerView.findViewById(R.id.playerCacheRow);
        playerCacheLabel = playerView.findViewById(R.id.playerCacheLabel);
        playerTrackIndex = playerView.findViewById(R.id.playerTrackIndex);
        playerLyricsToggle = playerView.findViewById(R.id.playerLyricsToggle);
        playerLyricsContainer = playerView.findViewById(R.id.playerLyricsContainer);
        playerLyrics = playerView.findViewById(R.id.playerLyrics);
        playerLyricsStatus = playerView.findViewById(R.id.playerLyricsStatus);

        lyricAdapter = new LyricAdapter(this);
        playerLyrics.setAdapter(lyricAdapter);
        playerLyrics.setOnItemClickListener((parent, view, position, id) -> setLyricsVisible(false));
        playerLyricsStatus.setOnClickListener(view -> setLyricsVisible(false));
        playerCoverFrame.setOnClickListener(view -> setLyricsVisible(true));
        playerLyricsToggle.setOnClickListener(view -> setLyricsVisible(!showLyrics));
        playerQualityRow.setContentDescription(getString(R.string.player_quality_row_desc));
        playerCacheRow.setContentDescription(getString(R.string.player_cache_row_desc));

        playerBack.setOnClickListener(view -> closePlayer());
        playerPrev.setOnClickListener(view -> {
            if (playbackService != null) playbackService.previous();
        });
        playerToggle.setOnClickListener(view -> {
            if (playbackService == null) {
                toast(R.string.player_not_ready);
                return;
            }
            playbackService.toggle();
        });
        playerNext.setOnClickListener(view -> {
            if (playbackService != null) playbackService.next();
        });
        playerQualityRow.setOnClickListener(view -> {
            if (snapshot == null || snapshot.idle()) return;
            if (offlineMode) {
                showQualityDialog(snapshot.song);
                return;
            }
            requestQualityInfo(snapshot.song, true);
        });
        playerCacheRow.setOnClickListener(view -> {
            if (snapshot != null && !snapshot.idle()) handleCacheClickForSong(snapshot.song);
        });
        playerSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || snapshot == null || snapshot.idle() || snapshot.durationMs <= 0) return;
                long preview = snapshot.durationMs * progress / 1000;
                playerPosition.setText(Formats.clock(preview));
                if (showLyrics) syncLyricsTo(preview, false);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                seeking = false;
                if (snapshot == null || snapshot.idle() || playbackService == null || snapshot.durationMs <= 0) return;
                playbackService.seekTo(snapshot.durationMs * seekBar.getProgress() / 1000);
            }
        });
    }

    private void updatePlayerOverlay(PlayerSnapshot state) {
        if (!playerVisible || playerView == null || state == null || state.idle()) return;
        Song song = state.song;
        if (playerDisplayedSongId != song.id) {
            playerDisplayedSongId = song.id;
            playerTitle.setText(song.title);
            playerArtist.setText(song.artist);
            qualityInfo = SongInfo.EMPTY;
            qualityInfoSongId = -1;
            qualityLoadingSongId = -1;
            qualityLoading = false;
            showQualityAfterLoad = false;
            qualityRequestSeq++;
            prepareLyricsForSong(song);
            int coverPx = Math.min(640, Math.round(240 * getResources().getDisplayMetrics().density));
            images.loadSong(owner, song.id, song.cover, playerCover, playerCoverPlaceholder, coverPx, !offlineMode);
            playerSeek.setProgress(0);
            playerPosition.setText(Formats.clock(0));
            if (!offlineMode) requestQualityInfo(song, false);
            if (showLyrics) ensureLyricsLoadedForCurrent(true);
        }
        playerTitle.setText(song.title);
        playerArtist.setText(song.artist);
        playerSourceTag.setText(sourceLine(state));
        playerSourceTag.setVisibility(View.VISIBLE);
        playerToggle.setImageResource(state.playWhenReady ? R.drawable.ic_pause : R.drawable.ic_play);
        playerToggle.setContentDescription(getString(state.playWhenReady ? R.string.content_pause : R.string.content_play));

        String status = "";
        boolean errorStatus = false;
        if (!state.error.isEmpty()) {
            status = state.error;
            errorStatus = true;
        } else if (state.buffering && state.playWhenReady) {
            status = getString(R.string.player_loading);
        } else if (state.usingCache && state.cacheFallback) {
            status = getString(R.string.playback_cache_fallback_note);
        } else if (!state.usingCache && AudioQuality.isKnown(state.actualQuality)
                && !state.actualQuality.equals(state.onlinePreference)) {
            status = getString(R.string.playback_quality_fallback_pref,
                    AudioQuality.shortLabel(state.onlinePreference), AudioQuality.shortLabel(state.actualQuality));
        } else if (qualityLoading && qualityLoadingSongId == song.id) {
            status = getString(R.string.quality_info_loading);
        }
        if (status.isEmpty()) {
            playerStatus.setText("");
            playerStatus.setVisibility(View.INVISIBLE);
        } else {
            playerStatus.setText(status);
            playerStatus.setTextColor(getColor(errorStatus ? R.color.error : R.color.on_variant));
            playerStatus.setVisibility(View.VISIBLE);
        }

        playerQualityLabel.setText(getString(R.string.player_quality_pref_format,
                AudioQuality.shortLabel(state.onlinePreference)));
        updatePlayerCacheUi(state);

        if (state.queueSize > 0 && state.index >= 0) {
            playerTrackIndex.setText(getString(R.string.player_track_index, state.index + 1, state.queueSize));
            playerTrackIndex.setVisibility(View.VISIBLE);
        } else {
            playerTrackIndex.setVisibility(View.GONE);
        }
        updatePositions(state);
    }

    private String sourceLine(PlayerSnapshot state) {
        String source;
        if (state.usingCache) {
            source = state.localOriginal()
                    ? getString(R.string.player_source_local_original)
                    : getString(R.string.player_source_local_legacy, AudioQuality.shortLabel(state.actualQuality));
            String format = state.localFormatLabel();
            if (!format.isEmpty()) source += getString(R.string.player_source_format_suffix, format);
            if (state.cacheFallback) source += getString(R.string.player_source_fallback_suffix);
        } else {
            String effective = AudioQuality.shortLabel(state.effectiveQuality());
            if (AudioQuality.isKnown(state.actualQuality)
                    && !state.actualQuality.equals(state.onlinePreference)) {
                source = getString(R.string.player_source_online_actual,
                        AudioQuality.shortLabel(state.actualQuality), AudioQuality.shortLabel(state.onlinePreference));
            } else {
                source = getString(R.string.player_source_online, effective);
            }
        }
        return source;
    }

    private void updatePlayerCacheUi(PlayerSnapshot state) {
        if (playerCacheLabel == null) return;
        if (state == null || state.idle()) {
            playerCacheLabel.setText(R.string.player_cache_short_action);
            return;
        }
        long songId = state.song.id;
        CacheEntry original = findOriginalEntry(songId);
        CacheEntry legacy = anyLegacyDoneEntry(songId);
        String label;
        if (original != null) {
            if (original.done()) {
                CacheAdapter.RowInfo info = rowInfoFor(original.id);
                label = info != null && !info.available
                        ? getString(R.string.player_cache_short_unavailable)
                        : getString(R.string.player_cache_short_cached);
            } else if (original.state == CacheEntry.RUNNING) {
                label = getString(R.string.player_cache_short_running, percentText(original));
            } else if (original.state == CacheEntry.QUEUED) {
                label = getString(R.string.player_cache_short_queued);
            } else if (original.state == CacheEntry.WAITING_WIFI) {
                label = getString(R.string.player_cache_short_waiting_wifi);
            } else if (original.state == CacheEntry.WAITING_STORAGE) {
                label = getString(R.string.player_cache_short_waiting_storage);
            } else if (legacy != null) {
                label = getString(R.string.player_cache_short_legacy);
            } else {
                label = getString(R.string.player_cache_short_failed);
            }
        } else if (legacy != null) {
            label = getString(R.string.player_cache_short_legacy);
        } else {
            label = getString(R.string.player_cache_short_action);
        }
        playerCacheLabel.setText(label);
    }

    private static String percentText(CacheEntry entry) {
        int percent = entry.percent();
        return percent >= 0 ? percent + "%" : "…";
    }

    private void updatePositions(PlayerSnapshot state) {
        if (state == null) return;
        int progress = state.durationMs > 0
                ? (int) Math.max(0, Math.min(1000, state.positionMs * 1000 / state.durationMs))
                : 0;
        if (playerVisible && playerView != null) {
            if (!seeking) {
                playerSeek.setProgress(progress);
                playerPosition.setText(Formats.clock(state.positionMs));
            }
            playerDuration.setText(Formats.clock(state.durationMs));
        }
        if (miniProgress != null) miniProgress.setProgress(progress);
        if (playerVisible && showLyrics && !seeking && !state.idle() && lyricState == LYRIC_LOADED
                && currentLyrics.timed) {
            syncLyricsTo(state.positionMs, true);
        }
    }

    private void startTickerIfNeeded() {
        if (tickerScheduled || destroyed || !activityStarted || !loggedIn) return;
        if (snapshot == null || snapshot.idle() || playbackService == null) return;
        if (!snapshot.playing && !(snapshot.buffering && snapshot.playWhenReady)) return;
        tickerScheduled = true;
        main.postDelayed(tickerRunnable, 500);
    }

    private void stopTicker() {
        tickerScheduled = false;
        main.removeCallbacks(tickerRunnable);
    }

    private void tick() {
        if (destroyed || !activityStarted || !loggedIn || playbackService == null || snapshot == null || snapshot.idle()) return;
        PlayerSnapshot fresh = playbackService.snapshot();
        snapshot = fresh;
        updatePositions(fresh);
        if (fresh.playing || (fresh.buffering && fresh.playWhenReady)) {
            if (!tickerScheduled) {
                tickerScheduled = true;
                main.postDelayed(tickerRunnable, 500);
            }
        }
    }

    // ───────────────────────── 歌词 ─────────────────────────

    private void resetLyricsStateInternal() {
        lyricRequestSeq++;
        lyricSongId = -1;
        currentLyrics = Lyrics.EMPTY;
        lyricState = LYRIC_UNKNOWN;
        lyricActiveIndex = -1;
        if (lyricAdapter != null) lyricAdapter.setLyrics(Lyrics.EMPTY);
        if (playerLyrics != null) playerLyrics.setVisibility(View.GONE);
        if (playerLyricsStatus != null) {
            playerLyricsStatus.setText(R.string.lyrics_empty);
            playerLyricsStatus.setVisibility(View.VISIBLE);
        }
    }

    private void prepareLyricsForSong(Song song) {
        lyricRequestSeq++;
        lyricSongId = song == null ? -1 : song.id;
        currentLyrics = Lyrics.EMPTY;
        lyricState = LYRIC_UNKNOWN;
        lyricActiveIndex = -1;
        if (lyricAdapter != null) lyricAdapter.setLyrics(Lyrics.EMPTY);
        if (showLyrics && playerView != null) {
            showLyricsPlaceholder(getString(R.string.lyrics_loading));
        } else if (playerLyrics != null) {
            playerLyrics.setVisibility(View.GONE);
            if (playerLyricsStatus != null) playerLyricsStatus.setVisibility(View.GONE);
        }
    }

    private void setLyricsVisible(boolean visible) {
        if (playerView == null || playerCoverFrame == null || playerLyricsContainer == null
                || playerLyricsToggle == null) return;
        if (showLyrics == visible) {
            if (visible) ensureLyricsLoadedForCurrent(true);
            return;
        }
        showLyrics = visible;
        playerCoverFrame.setVisibility(visible ? View.GONE : View.VISIBLE);
        playerLyricsContainer.setVisibility(visible ? View.VISIBLE : View.GONE);
        playerLyricsToggle.setText(visible ? R.string.lyrics_hide : R.string.lyrics_show);
        playerLyricsToggle.setContentDescription(getString(visible ? R.string.content_show_cover : R.string.content_show_lyrics));
        if (visible) {
            ensureLyricsLoadedForCurrent(true);
            if (lyricState == LYRIC_LOADED && currentLyrics.timed && snapshot != null && !snapshot.idle()) {
                int next = currentLyrics.indexAt(snapshot.positionMs);
                lyricActiveIndex = next;
                if (lyricAdapter != null) lyricAdapter.setActiveIndex(next);
                scrollLyricsTo(next);
            }
        }
    }

    private void showLyricsPlaceholder(String text) {
        if (playerLyrics != null) playerLyrics.setVisibility(View.GONE);
        if (playerLyricsStatus != null) {
            playerLyricsStatus.setText(text);
            playerLyricsStatus.setVisibility(View.VISIBLE);
        }
    }

    private void ensureLyricsLoadedForCurrent(boolean allowRetry) {
        if (destroyed || !activityStarted || !loggedIn || !playerVisible || !showLyrics) return;
        if (snapshot == null || snapshot.idle()) return;
        Song song = snapshot.song;
        if (lyricSongId != song.id) prepareLyricsForSong(song);
        if (lyricState == LYRIC_LOADED) {
            if (playerLyrics != null) playerLyrics.setVisibility(View.VISIBLE);
            if (playerLyricsStatus != null) playerLyricsStatus.setVisibility(View.GONE);
            return;
        }
        if (lyricState == LYRIC_EMPTY || (lyricState == LYRIC_FAILED && !allowRetry) || lyricState == LYRIC_LOADING) return;
        final long expectedOwner = owner;
        final long songId = song.id;
        final boolean offlineSnapshot = offlineMode;
        final int sequence = ++lyricRequestSeq;
        lyricSongId = songId;
        lyricState = LYRIC_LOADING;
        showLyricsPlaceholder(getString(R.string.lyrics_loading));
        lyricsIo.execute(() -> {
            String cached = OfflineAssets.readLyrics(MainActivity.this, expectedOwner, songId);
            if (cached != null && !cached.trim().isEmpty()) {
                main.post(() -> applyLyricsIfCurrent(sequence, expectedOwner, songId, cached, false));
                return;
            }
            DownloadStore.AssetState assetState;
            try {
                assetState = store.assetState(expectedOwner, songId);
            } catch (RuntimeException failure) {
                assetState = new DownloadStore.AssetState(DownloadStore.ASSET_UNKNOWN, DownloadStore.ASSET_UNKNOWN);
            }
            if (offlineSnapshot || !api.hasLocalSession()
                    || assetState.lyricsState == DownloadStore.ASSET_NONE) {
                main.post(() -> applyLyricsIfCurrent(sequence, expectedOwner, songId, "", false));
                return;
            }
            try {
                String text = api.lyrics(songId, null);
                main.post(() -> applyLyricsIfCurrent(sequence, expectedOwner, songId, text, false));
            } catch (SessionExpiredException expired) {
                main.post(() -> {
                    if (sequence == lyricRequestSeq && expectedOwner == owner && loggedIn) handleSessionExpired();
                });
            } catch (Exception failure) {
                main.post(() -> applyLyricsIfCurrent(sequence, expectedOwner, songId, null, true));
            }
        });
    }

    private void applyLyricsIfCurrent(int sequence, long expectedOwner, long songId, String text, boolean failed) {
        if (destroyed || sequence != lyricRequestSeq || expectedOwner != owner || !loggedIn) return;
        if (snapshot == null || snapshot.idle() || snapshot.song.id != songId) return;
        if (!playerVisible || !activityStarted) return;
        if (failed) {
            lyricState = LYRIC_FAILED;
            currentLyrics = Lyrics.EMPTY;
            lyricActiveIndex = -1;
            if (lyricAdapter != null) lyricAdapter.setLyrics(Lyrics.EMPTY);
            showLyricsPlaceholder(getString(R.string.lyrics_failed));
            return;
        }
        Lyrics parsed = Lyrics.parse(text);
        if (parsed.isEmpty()) {
            lyricState = LYRIC_EMPTY;
            currentLyrics = Lyrics.EMPTY;
            lyricActiveIndex = -1;
            if (lyricAdapter != null) lyricAdapter.setLyrics(Lyrics.EMPTY);
            showLyricsPlaceholder(getString(R.string.lyrics_empty));
            return;
        }
        lyricState = LYRIC_LOADED;
        currentLyrics = parsed;
        lyricActiveIndex = -1;
        if (lyricAdapter != null) lyricAdapter.setLyrics(parsed);
        if (playerLyrics != null) playerLyrics.setVisibility(View.VISIBLE);
        if (playerLyricsStatus != null) playerLyricsStatus.setVisibility(View.GONE);
        if (showLyrics && parsed.timed) {
            int index = parsed.indexAt(snapshot.positionMs);
            lyricActiveIndex = index;
            if (lyricAdapter != null) lyricAdapter.setActiveIndex(index);
            scrollLyricsTo(index);
        }
    }

    private void syncLyricsTo(long positionMs, boolean allowScroll) {
        if (destroyed || !activityStarted || !loggedIn || !playerVisible || !showLyrics) return;
        if (lyricState != LYRIC_LOADED || currentLyrics == null || !currentLyrics.timed) return;
        if (snapshot == null || snapshot.idle() || snapshot.song.id != lyricSongId) return;
        if (lyricAdapter == null || lyricAdapter.getCount() == 0) return;
        int next = currentLyrics.indexAt(positionMs);
        if (next == lyricActiveIndex) return;
        lyricActiveIndex = next;
        lyricAdapter.setActiveIndex(next);
        if (allowScroll && next >= 0) scrollLyricsTo(next);
    }

    private void scrollLyricsTo(int index) {
        if (playerLyrics == null || lyricAdapter == null || index < 0 || index >= lyricAdapter.getCount()) return;
        int height = playerLyrics.getHeight();
        if (height <= 0) {
            playerLyrics.post(() -> {
                if (playerLyrics == null || !playerVisible || !showLyrics || lyricActiveIndex != index) return;
                int measured = playerLyrics.getHeight();
                playerLyrics.setSelectionFromTop(index, Math.max(0, measured / 3));
            });
            return;
        }
        playerLyrics.setSelectionFromTop(index, Math.max(0, height / 3));
    }

    // ───────────────────────── 音质 ─────────────────────────

    private void requestQualityInfo(Song song, boolean openDialogWhenDone) {
        if (song == null) return;
        if (offlineMode) {
            if (openDialogWhenDone) showQualityDialog(song);
            return;
        }
        if (qualityInfoSongId == song.id && !qualityLoading) {
            if (openDialogWhenDone) showQualityDialog(song);
            return;
        }
        if (qualityLoading && qualityLoadingSongId == song.id) {
            if (openDialogWhenDone) showQualityAfterLoad = true;
            return;
        }
        final long expectedOwner = owner;
        final int sequence = ++qualityRequestSeq;
        qualityLoading = true;
        qualityLoadingSongId = song.id;
        showQualityAfterLoad = openDialogWhenDone;
        if (openDialogWhenDone) toast(R.string.quality_info_loading);
        if (playerVisible) updatePlayerOverlay(snapshot);
        io.execute(() -> {
            try {
                SongInfo info = api.songInfo(song.id);
                main.post(() -> {
                    if (destroyed || !loggedIn || owner != expectedOwner || sequence != qualityRequestSeq) return;
                    qualityLoading = false;
                    qualityLoadingSongId = -1;
                    qualityInfo = info;
                    qualityInfoSongId = song.id;
                    boolean open = showQualityAfterLoad;
                    showQualityAfterLoad = false;
                    if (playerVisible && snapshot != null && !snapshot.idle()) updatePlayerOverlay(snapshot);
                    if (open && snapshot != null && !snapshot.idle() && snapshot.song.id == song.id) showQualityDialog(song);
                });
            } catch (SessionExpiredException expired) {
                main.post(() -> {
                    if (destroyed || sequence != qualityRequestSeq) return;
                    qualityLoading = false;
                    qualityLoadingSongId = -1;
                    showQualityAfterLoad = false;
                    handleSessionExpired();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (destroyed || sequence != qualityRequestSeq) return;
                    qualityLoading = false;
                    qualityLoadingSongId = -1;
                    boolean open = showQualityAfterLoad;
                    showQualityAfterLoad = false;
                    if (playerVisible && snapshot != null && !snapshot.idle()) updatePlayerOverlay(snapshot);
                    if (open) toast(R.string.quality_info_failed);
                });
            }
        });
    }

    private void showQualityDialog(Song song) {
        if (snapshot == null || snapshot.idle() || snapshot.song.id != song.id) return;
        List<CacheEntry> local = new ArrayList<>();
        for (CacheEntry entry : cacheEntries) {
            if (entry.songId == song.id && entry.done() && rowAvailable(entry.id)) local.add(entry);
        }
        Collections.sort(local, (first, second) -> {
            boolean a = first.isOriginalCache();
            boolean b = second.isOriginalCache();
            if (a != b) return a ? -1 : 1;
            return Long.compare(second.id, first.id);
        });
        List<String> online = Collections.emptyList();
        if (!offlineMode && qualityInfoSongId == song.id) {
            online = AudioQuality.available(qualityInfo);
        }
        List<String> labels = new ArrayList<>();
        int selected = -1;
        for (int i = 0; i < local.size(); i++) {
            CacheEntry entry = local.get(i);
            String format = PlayerSnapshot.formatForMime(entry.mime);
            String label;
            if (entry.isOriginalCache()) {
                label = format.isEmpty()
                        ? getString(R.string.quality_option_local_original_plain)
                        : getString(R.string.quality_option_local_original, format);
            } else {
                label = format.isEmpty()
                        ? getString(R.string.quality_option_local_legacy_plain, AudioQuality.shortLabel(entry.actualQuality))
                        : getString(R.string.quality_option_local_legacy,
                        AudioQuality.shortLabel(entry.actualQuality), format);
            }
            labels.add(label);
            if (snapshot.usingCache && snapshot.localEntryId == entry.id) selected = i;
        }
        for (int i = 0; i < online.size(); i++) {
            String key = online.get(i);
            String label = key.equals(snapshot.onlinePreference)
                    ? getString(R.string.quality_option_online_current, AudioQuality.label(key, qualityInfo))
                    : getString(R.string.quality_option_online, AudioQuality.label(key, qualityInfo));
            labels.add(label);
            if (!snapshot.usingCache && key.equals(snapshot.requestedQuality)) selected = local.size() + i;
        }
        if (labels.isEmpty()) {
            toast(offlineMode ? R.string.quality_offline_note : R.string.quality_info_failed);
            return;
        }
        if (selected < 0) {
            if (!offlineMode && !online.isEmpty()) {
                int preferenceIndex = online.indexOf(snapshot.onlinePreference);
                selected = local.size() + (preferenceIndex >= 0 ? preferenceIndex : 0);
            } else if (!local.isEmpty()) {
                selected = 0;
            } else {
                selected = 0;
            }
        }
        String message;
        if (offlineMode) {
            message = getString(R.string.quality_dialog_offline_note);
        } else if (online.isEmpty()) {
            message = getString(R.string.quality_info_unavailable);
        } else {
            message = getString(R.string.quality_dialog_note_online);
        }
        final List<CacheEntry> localChoices = local;
        final List<String> onlineChoices = online;
        final int selectedIndex = selected;
        dismissQualityDialog();
        qualityDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.quality_dialog_title)
                .setMessage(message)
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), selectedIndex, (dialog, which) -> {
                    dialog.dismiss();
                    if (which < localChoices.size()) {
                        chooseLocalEntry(song, localChoices.get(which));
                    } else {
                        int onlineIndex = which - localChoices.size();
                        if (onlineIndex >= 0 && onlineIndex < onlineChoices.size()) {
                            chooseOnlineQuality(song, onlineChoices.get(onlineIndex));
                        }
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener(dialog -> qualityDialog = null)
                .create();
        qualityDialog.show();
    }

    private void chooseLocalEntry(Song song, CacheEntry entry) {
        if (snapshot == null || snapshot.idle() || snapshot.song.id != song.id || entry == null) return;
        if (snapshot.usingCache && snapshot.localEntryId == entry.id && snapshot.error.isEmpty()) return;
        if (playbackService == null) {
            toast(R.string.player_not_ready);
            return;
        }
        playbackService.selectLocalEntry(song.id, entry.id);
    }

    private void chooseOnlineQuality(Song song, String quality) {
        if (offlineMode) {
            toast(R.string.quality_offline_note);
            return;
        }
        if (snapshot == null || snapshot.idle() || snapshot.song.id != song.id) return;
        String selected = AudioQuality.normalize(quality);
        if (!snapshot.usingCache && selected.equals(snapshot.onlinePreference)
                && selected.equals(snapshot.requestedQuality) && snapshot.error.isEmpty()) return;
        preferredQuality = selected;
        prefs.edit().putString(Prefs.QUALITY, selected).apply();
        updateRowStatusesAndAdapter();
        if (playbackService == null) {
            toast(R.string.player_not_ready);
            return;
        }
        playbackService.selectOnlineQuality(song.id, selected);
    }

    private void dismissQualityDialog() {
        if (qualityDialog != null) {
            try {
                qualityDialog.dismiss();
            } catch (RuntimeException ignored) {
                // 对话框已关闭。
            }
            qualityDialog = null;
        }
    }

    // ───────────────────────── 离线缓存页与缓存位置 ─────────────────────────

    private void openCache() {
        if (!loggedIn || homeView == null) return;
        if (cacheView == null) {
            cacheView = getLayoutInflater().inflate(R.layout.view_cache, root, false);
            cacheAdapter = new CacheAdapter(this, images, this::confirmDeleteCache);
            cacheAdapter.setAllowNetworkCovers(!offlineMode);
            cacheList = cacheView.findViewById(R.id.cacheList);
            cacheList.setAdapter(cacheAdapter);
            cacheList.setOnItemClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= cacheEntries.size()) return;
                onCacheRowClicked(cacheEntries.get(position));
            });
            cacheBack().setOnClickListener(view -> closeCache());
            cacheClear = cacheView.findViewById(R.id.cacheClear);
            cacheClear.setOnClickListener(view -> confirmClearCache());
            cacheSummary = cacheView.findViewById(R.id.cacheSummary);
            cacheEmpty = cacheView.findViewById(R.id.cacheEmpty);
            cacheLocationRow = cacheView.findViewById(R.id.cacheLocationRow);
            cacheLocationName = cacheView.findViewById(R.id.cacheLocationName);
            cacheLocationDetail = cacheView.findViewById(R.id.cacheLocationDetail);
            cacheLocationChange = cacheView.findViewById(R.id.cacheLocationChange);
            cacheLocationRow.setOnClickListener(view -> showCacheLocationDialog());
            root.addView(cacheView);
        }
        cacheVisible = true;
        if (cacheView.getParent() != root) root.addView(cacheView);
        cacheView.bringToFront();
        updateCacheUi();
        scheduleCacheRefresh();
    }

    private ImageButton cacheBack() {
        return cacheView.findViewById(R.id.cacheBack);
    }

    private void closeCache() {
        if (cacheView != null) root.removeView(cacheView);
        cacheView = null;
        cacheAdapter = null;
        cacheVisible = false;
        cacheClear = null;
        cacheSummary = null;
        cacheList = null;
        cacheEmpty = null;
        cacheLocationRow = null;
        cacheLocationName = null;
        cacheLocationDetail = null;
        cacheLocationChange = null;
    }

    private CacheModel loadCacheModel(long expectedOwner) {
        CacheRefresh.Snapshot scan = null;
        try {
            // 单次扫描：索引查询、位置/树根探测复用一次、DONE 文件只查一次并在锁外检查。
            scan = CacheRefresh.load(this, expectedOwner);
            OfflineAssets.cleanupOrphans(this, expectedOwner);
        } catch (RuntimeException ignored) {
            // 对账失败时仍展示已有记录，不误删索引。
        }
        List<CacheEntry> entries;
        if (scan != null) {
            entries = scan.entries;
        } else {
            try {
                entries = store.entries(expectedOwner);
            } catch (RuntimeException failure) {
                entries = Collections.emptyList();
            }
        }
        Map<Long, DownloadStore.AssetState> assetStates;
        if (scan != null) {
            assetStates = scan.assetStates;
        } else {
            try {
                assetStates = store.assetStates(expectedOwner);
            } catch (RuntimeException failure) {
                assetStates = Collections.emptyMap();
            }
        }
        CacheFiles.Probe probe = scan != null ? scan.probe : new CacheFiles.Probe(this, expectedOwner);
        Map<Long, CacheAdapter.RowInfo> rowInfos = new HashMap<>();
        int done = 0;
        int running = 0;
        int queued = 0;
        int waitingWifi = 0;
        int waitingStorage = 0;
        int unavailable = 0;
        long totalBytes = 0;
        String target = CacheLocation.currentTarget(this, expectedOwner);
        long targetUsed = 0;
        for (CacheEntry entry : entries) {
            CacheLocation.Availability availability = probe.availability(entry.location);
            boolean available = availability.readable;
            String unavailableReason = availability.reason(this);
            if (entry.done()) {
                CacheFiles.EntryState fileState = scan != null ? scan.fileStates.get(entry.id) : null;
                if (fileState == null) fileState = probe.inspect(entry);
                available = fileState.ready();
                if (!available) {
                    unavailableReason = fileState.detail.isEmpty() ? availability.reason(this) : fileState.detail;
                }
            }
            boolean lyricsSaved = OfflineAssets.hasLyricsFile(this, expectedOwner, entry.songId);
            boolean coverSaved = OfflineAssets.hasCoverFile(this, expectedOwner, entry.songId);
            rowInfos.put(entry.id, new CacheAdapter.RowInfo(
                    CacheLocation.shortLabel(this, entry.location), lyricsSaved, coverSaved, available, unavailableReason));
            switch (entry.state) {
                case CacheEntry.DONE:
                    done++;
                    totalBytes += entry.bytes;
                    if (entry.location.equals(target)) targetUsed += entry.bytes;
                    break;
                case CacheEntry.RUNNING:
                    running++;
                    break;
                case CacheEntry.QUEUED:
                    queued++;
                    break;
                case CacheEntry.WAITING_WIFI:
                    waitingWifi++;
                    break;
                case CacheEntry.WAITING_STORAGE:
                    waitingStorage++;
                    break;
                default:
                    break;
            }
            if (!availability.readable) unavailable++;
        }
        CacheLocation.Availability targetState = probe.availability(target);
        long free = CacheLocation.freeBytes(this, expectedOwner, target);
        String usedText = Formats.bytes(targetUsed);
        String detail;
        if (!targetState.readable) {
            detail = getString(R.string.cache_location_detail_unavailable, usedText, targetState.reason(this));
        } else if (free >= 0) {
            detail = getString(R.string.cache_location_detail_format, usedText, Formats.bytes(free));
        } else {
            detail = getString(R.string.cache_location_detail_unknown_free, usedText);
        }
        String path = CacheLocation.directoryText(this, expectedOwner, target);
        detail += "\n" + getString(R.string.cache_location_path_format, path);
        String name = getString(R.string.cache_location_name_format, CacheLocation.label(this, target));
        return new CacheModel(expectedOwner, entries, rowInfos, assetStates, name, detail,
                done, running, queued, waitingWifi, waitingStorage, unavailable, totalBytes);
    }

    private void updateCacheUi() {
        if (cacheView == null) return;
        if (cacheAdapter == null) {
            cacheAdapter = new CacheAdapter(this, images, this::confirmDeleteCache);
            cacheAdapter.setAllowNetworkCovers(!offlineMode);
            cacheList.setAdapter(cacheAdapter);
        }
        CacheModel model = cacheModel != null && cacheModel.owner == owner ? cacheModel : null;
        if (model != null) {
            if (cacheLocationName != null) cacheLocationName.setText(model.locationName);
            if (cacheLocationDetail != null) cacheLocationDetail.setText(model.locationDetail);
            if (cacheLocationRow != null) {
                cacheLocationRow.setContentDescription(model.locationName + " " + model.locationDetail);
            }
            StringBuilder summary = new StringBuilder(getString(R.string.cache_summary, model.doneCount, Formats.bytes(model.totalDoneBytes)));
            int activeCount = model.runningCount + model.queuedCount;
            int waitingCount = model.waitingWifiCount + model.waitingStorageCount;
            if (activeCount > 0) summary.append(" · ").append(getString(R.string.cache_count_active, activeCount));
            if (waitingCount > 0) summary.append(" · ").append(getString(R.string.cache_count_waiting, waitingCount));
            if (model.unavailableCount > 0) {
                summary.append(" · ").append(getString(R.string.cache_count_unavailable, model.unavailableCount));
            }
            if (cacheSummary != null) cacheSummary.setText(summary.toString());
            cacheAdapter.setAllowNetworkCovers(!offlineMode);
            cacheAdapter.setData(model.entries, model.rowInfos);
            boolean empty = model.entries.isEmpty();
            if (cacheEmpty != null) cacheEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
            if (cacheList != null) cacheList.setVisibility(empty ? View.GONE : View.VISIBLE);
        } else {
            cacheAdapter.setData(cacheEntries, cacheRowInfos);
            boolean empty = cacheEntries.isEmpty();
            if (cacheEmpty != null) cacheEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
            if (cacheList != null) cacheList.setVisibility(empty ? View.GONE : View.VISIBLE);
        }
        boolean canClear = !cacheEntries.isEmpty() && !clearingCache;
        if (cacheClear != null) {
            cacheClear.setEnabled(canClear);
            cacheClear.setAlpha(canClear ? 1f : 0.4f);
        }
        ImageButton back = cacheBack();
        if (back != null) back.setEnabled(!clearingCache);
    }

    private void scheduleCacheRefresh() {
        if (!loggedIn || !activityStarted || destroyed) return;
        if (cacheRefreshInFlight) {
            cacheRefreshAgain = true;
            return;
        }
        cacheRefreshInFlight = true;
        final long expectedOwner = owner;
        io.execute(() -> {
            CacheModel model = loadCacheModel(expectedOwner);
            main.post(() -> {
                cacheRefreshInFlight = false;
                if (destroyed || !loggedIn || owner != expectedOwner) return;
                applyCacheModel(model);
                if (cacheRefreshAgain) {
                    cacheRefreshAgain = false;
                    scheduleCacheRefresh();
                }
            });
        });
    }

    private void applyCacheModel(CacheModel model) {
        if (!loggedIn || destroyed || model == null || model.owner != owner) return;
        cacheModel = model;
        cacheEntries = model.entries;
        cacheRowInfos = model.rowInfos;
        rebuildRowStatuses();
        if (offlineMode) {
            loadingSongs = false;
            rebuildOfflineLibrary();
            applyFilter();
        } else if (songAdapter != null) {
            songAdapter.setAllowNetworkCovers(true);
            songAdapter.setData(visibleSongs, rowStatuses, playingSongId());
        }
        if (cacheView != null) updateCacheUi();
        if (playerView != null) updatePlayerCacheUi(snapshot);
        maybeBackfillOfflineAssets();
        updateRefreshBusy();
        // 清空结果只能由服务结果事件确认，不能因为某次刷新读到空列表就当作清空完成：
        // 否则旧刷新可能先到并吞掉“旧版文件已保留”的提示。
        handleServiceClearResult();
    }

    /**
     * 下载进度增量更新：只在内存替换 RUNNING 行并重绘当前行，不触发 CacheRefresh、文件检查或数据库扫描。
     * 结构变化（完成/失败/等待/清空等）仍由 TYPE_CHANGED 触发一次完整刷新。
     */
    private void applyDownloadProgress(CacheEntry progress) {
        if (destroyed || !loggedIn || progress == null || progress.owner != owner) return;
        CacheModel model = cacheModel;
        if (model == null || model.owner != owner || model.entries.isEmpty()) return;
        int index = -1;
        for (int i = 0; i < model.entries.size(); i++) {
            if (model.entries.get(i).id == progress.id) {
                index = i;
                break;
            }
        }
        if (index < 0 || progress.state != CacheEntry.RUNNING) return;
        CacheEntry current = model.entries.get(index);
        if (current.done()) return;
        model.entries.set(index, progress);
        cacheEntries = model.entries;
        if (cacheAdapter != null) cacheAdapter.setData(cacheEntries, cacheRowInfos);
        if (playerView != null) updatePlayerCacheUi(snapshot);
    }

    private void rebuildRowStatuses() {
        Map<Long, CacheEntry> originalBySong = new HashMap<>();
        Set<Long> legacyDone = new HashSet<>();
        for (CacheEntry entry : cacheEntries) {
            if (AudioQuality.ORIGINAL.equals(entry.quality) && !originalBySong.containsKey(entry.songId)) {
                originalBySong.put(entry.songId, entry);
            } else if (entry.done() && !AudioQuality.ORIGINAL.equals(entry.actualQuality)) {
                legacyDone.add(entry.songId);
            }
        }
        Map<Long, Integer> statuses = new HashMap<>();
        for (Song song : allSongs) {
            CacheEntry original = originalBySong.get(song.id);
            int status;
            if (original != null) {
                if (original.done()) {
                    CacheAdapter.RowInfo info = cacheRowInfos.get(original.id);
                    status = info != null && !info.available ? SongAdapter.STATUS_UNAVAILABLE : SongAdapter.STATUS_CACHED;
                } else if (original.waiting()) {
                    status = SongAdapter.STATUS_WAITING;
                } else if (original.active()) {
                    status = SongAdapter.STATUS_ACTIVE;
                } else if (legacyDone.contains(song.id)) {
                    status = SongAdapter.STATUS_LEGACY;
                } else {
                    status = SongAdapter.STATUS_NONE;
                }
            } else if (legacyDone.contains(song.id)) {
                status = SongAdapter.STATUS_LEGACY;
            } else {
                status = SongAdapter.STATUS_NONE;
            }
            statuses.put(song.id, status);
        }
        rowStatuses = statuses;
    }

    private void rebuildOfflineLibrary() {
        LinkedHashMap<Long, CacheEntry> unique = new LinkedHashMap<>();
        for (CacheEntry entry : cacheEntries) {
            if (!entry.done() || !rowAvailable(entry.id)) continue;
            CacheEntry existing = unique.get(entry.songId);
            if (existing == null || (entry.isOriginalCache() && !existing.isOriginalCache())) {
                unique.put(entry.songId, entry);
            }
        }
        List<Song> songs = new ArrayList<>(unique.size());
        for (CacheEntry entry : unique.values()) songs.add(entry.asSong());
        allSongs = songs;
    }

    private CacheEntry findOriginalEntry(long songId) {
        for (CacheEntry entry : cacheEntries) {
            if (entry.songId == songId && AudioQuality.ORIGINAL.equals(entry.quality)) return entry;
        }
        return null;
    }

    private CacheEntry anyLegacyDoneEntry(long songId) {
        for (CacheEntry entry : cacheEntries) {
            if (entry.songId == songId && entry.done() && !entry.isOriginalCache() && rowAvailable(entry.id)) {
                return entry;
            }
        }
        return null;
    }

    private CacheAdapter.RowInfo rowInfoFor(long entryId) {
        return cacheRowInfos.get(entryId);
    }

    private boolean rowAvailable(long entryId) {
        CacheAdapter.RowInfo info = cacheRowInfos.get(entryId);
        return info == null || info.available;
    }

    private void maybeBackfillOfflineAssets() {
        if (destroyed || !loggedIn || offlineMode || cacheModel == null || !api.hasLocalSession()) return;
        Network wifi = activeWifiNetwork();
        if (wifi == null) return;
        final long expectedOwner = owner;
        CacheModel model = cacheModel;
        List<Song> todo = new ArrayList<>();
        for (CacheEntry entry : model.entries) {
            if (!entry.done() || !rowAvailable(entry.id)) continue;
            DownloadStore.AssetState state = model.assetStates.get(entry.songId);
            if (state == null) state = new DownloadStore.AssetState(DownloadStore.ASSET_UNKNOWN, DownloadStore.ASSET_UNKNOWN);
            boolean needsLyrics = state.lyricsState == DownloadStore.ASSET_UNKNOWN;
            boolean needsCover = state.coverState == DownloadStore.ASSET_UNKNOWN && !entry.cover.isEmpty();
            if (!needsLyrics && !needsCover) continue;
            if (assetBackfillRequested.add(entry.songId)) todo.add(entry.asSong());
        }
        for (Song song : todo) {
            final Song targetSong = song;
            assetsIo.execute(() -> {
                if (destroyed || !loggedIn || owner != expectedOwner || api.userId() != expectedOwner) return;
                OfflineAssets.capture(api, MainActivity.this, expectedOwner, targetSong, wifi);
                main.post(() -> {
                    if (!destroyed && loggedIn && owner == expectedOwner) scheduleCacheRefresh();
                });
            });
        }
    }

    private void showCacheLocationDialog() {
        if (!loggedIn || cacheView == null) return;
        final String current = CacheLocation.currentTarget(this, owner);
        List<CacheLocation.Choice> externals = CacheLocation.externalChoices(this);
        final List<String> labels = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        labels.add(getString(R.string.cache_location_option_internal));
        keys.add(CacheLocation.INTERNAL);
        for (CacheLocation.Choice choice : externals) {
            labels.add(getString(R.string.cache_location_option_external, choice.label));
            keys.add(choice.key);
        }
        boolean currentTree = CacheLocation.kind(current) == CacheLocation.KIND_TREE;
        if (currentTree) {
            Uri uri = CacheLocation.treeUri(current);
            String name = uri == null ? "" : CacheLocation.treeDisplayName(this, uri);
            labels.add(getString(R.string.cache_location_option_tree_current, name));
        } else {
            labels.add(getString(R.string.cache_location_option_tree));
        }
        keys.add(null);
        int checked = 0;
        if (currentTree) {
            checked = labels.size() - 1;
        } else if (CacheLocation.kind(current) == CacheLocation.KIND_EXTERNAL) {
            int index = keys.indexOf(current);
            if (index >= 0) checked = index;
        }
        String currentSummary;
        if (cacheModel != null && cacheModel.owner == owner) {
            currentSummary = cacheModel.locationName + "；" + cacheModel.locationDetail.replace('\n', ' ');
        } else {
            currentSummary = CacheLocation.label(this, current);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.cache_location_dialog_title)
                .setMessage(getString(R.string.cache_location_dialog_message, currentSummary))
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), checked, (dialog, which) -> {
                    dialog.dismiss();
                    String key = keys.get(which);
                    if (key == null) launchTreePicker();
                    else applyCacheLocation(key);
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void applyCacheLocation(String locationKey) {
        if (!loggedIn || locationKey == null) return;
        if (locationKey.equals(CacheLocation.currentTarget(this, owner))) return;
        CacheLocation.Availability availability = CacheLocation.inspect(this, owner, locationKey);
        if (!availability.writable()) {
            showAlert(getString(R.string.cache_location_change_failed), availability.reason(this));
            return;
        }
        final long expectedOwner = owner;
        io.execute(() -> {
            CacheLocation.setTarget(MainActivity.this, expectedOwner, locationKey);
            int moved = 0;
            try {
                moved = store.retargetPending(expectedOwner, locationKey);
            } catch (RuntimeException ignored) {
                moved = 0;
            }
            final int movedCount = moved;
            main.post(() -> {
                if (destroyed || !loggedIn || owner != expectedOwner) return;
                toast(R.string.cache_location_changed);
                scheduleCacheRefresh();
                if (movedCount > 0) ensureDownloadsStarted();
            });
        });
    }

    private void launchTreePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_OPEN_TREE);
        } catch (ActivityNotFoundException missing) {
            showAlert(getString(R.string.cache_location_no_picker_title), getString(R.string.cache_location_no_picker_body));
        } catch (RuntimeException failure) {
            showAlert(getString(R.string.cache_location_no_picker_title), getString(R.string.cache_location_no_picker_body));
        }
    }

    private void handleTreeSelection(Uri uri, int flags) {
        if (uri == null || !DocumentsContract.isTreeUri(uri)) {
            showAlert(getString(R.string.cache_location_tree_rejected_title), getString(R.string.cache_location_tree_rejected_body));
            return;
        }
        int takeFlags = flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (takeFlags == 0) takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        boolean hadPermission = hasPersistedTreePermission(uri);
        try {
            getContentResolver().takePersistableUriPermission(uri, takeFlags);
        } catch (SecurityException denied) {
            showAlert(getString(R.string.cache_location_tree_rejected_title), getString(R.string.cache_location_tree_rejected_body));
            return;
        }
        final long expectedOwner = owner;
        final int grantedFlags = takeFlags;
        io.execute(() -> {
            boolean ok = validateTreeWritable(uri);
            if (!ok) {
                if (!hadPermission) {
                    try {
                        getContentResolver().releasePersistableUriPermission(uri, grantedFlags);
                    } catch (RuntimeException ignored) {
                        // 未持有或 release 失败不影响。
                    }
                }
                main.post(() -> {
                    if (!destroyed) {
                        showAlert(getString(R.string.cache_location_tree_rejected_title), getString(R.string.cache_location_tree_rejected_body));
                    }
                });
                return;
            }
            String key = CacheLocation.treeKey(uri);
            CacheLocation.setTarget(MainActivity.this, expectedOwner, key);
            int moved = 0;
            try {
                moved = store.retargetPending(expectedOwner, key);
            } catch (RuntimeException ignored) {
                moved = 0;
            }
            final int movedCount = moved;
            main.post(() -> {
                if (destroyed || !loggedIn || owner != expectedOwner) return;
                toast(R.string.cache_location_changed);
                scheduleCacheRefresh();
                if (movedCount > 0) ensureDownloadsStarted();
            });
        });
    }

    private boolean hasPersistedTreePermission(Uri treeUri) {
        try {
            for (android.content.UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
                if (permission.getUri().toString().equals(treeUri.toString())
                        && permission.isReadPermission() && permission.isWritePermission()) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            return false;
        }
        return false;
    }

    /** 仅创建/写入/删除一个探针文件，并验证可定位读取；不触碰文件夹里已有文件。 */
    private boolean validateTreeWritable(Uri treeUri) {
        String key = CacheLocation.treeKey(treeUri);
        CacheLocation.Availability availability = CacheLocation.inspect(this, owner, key);
        if (!availability.writable()) return false;
        Uri parent;
        try {
            parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        } catch (RuntimeException invalid) {
            return false;
        }
        Uri probe = null;
        try {
            probe = DocumentsContract.createDocument(getContentResolver(), parent, "application/octet-stream",
                    "MCL_probe_" + System.nanoTime() + ".tmp");
            if (probe == null) return false;
            try (OutputStream output = getContentResolver().openOutputStream(probe, "w")) {
                if (output == null) return false;
                output.write(new byte[]{1, 2, 3, 4});
                output.flush();
            }
            try (AssetFileDescriptor descriptor = getContentResolver().openAssetFileDescriptor(probe, "r")) {
                if (descriptor == null) return false;
                if (descriptor.getLength() != 4) return false;
            } catch (IOException | RuntimeException failure) {
                return false;
            }
            try (Cursor cursor = getContentResolver().query(probe,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) return false;
                String name = cursor.getString(0);
                if (name == null || !name.startsWith("MCL_probe_")) return false;
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        } finally {
            if (probe != null) {
                try {
                    DocumentsContract.deleteDocument(getContentResolver(), probe);
                } catch (Exception ignored) {
                    // 探针清理失败不影响已有文件，但会在文件夹中留下极小的 MCL_probe_ 临时文件。
                }
            }
        }
    }

    private void updateCacheUiFromEntries() {
        CacheModel model = cacheModel != null && cacheModel.owner == owner ? cacheModel : null;
        if (model != null) {
            cacheEntries = model.entries;
            cacheRowInfos = model.rowInfos;
        }
        rebuildRowStatuses();
        if (songAdapter != null) songAdapter.setData(visibleSongs, rowStatuses, playingSongId());
        if (cacheView != null) updateCacheUi();
    }

    private void onCacheRowClicked(CacheEntry entry) {
        if (clearingCache) {
            toast(R.string.cache_busy);
            return;
        }
        CacheAdapter.RowInfo info = rowInfoFor(entry.id);
        if (entry.done()) {
            if (info != null && !info.available) {
                toast(getString(R.string.cache_play_unavailable_toast, info.unavailableReason));
                return;
            }
            playCachedEntry(entry);
            return;
        }
        if (entry.state == CacheEntry.FAILED) {
            retryEntry(entry);
            return;
        }
        if (entry.state == CacheEntry.RUNNING) {
            toast(R.string.cache_no_action);
            return;
        }
        if (entry.state == CacheEntry.QUEUED || entry.state == CacheEntry.WAITING_WIFI
                || entry.state == CacheEntry.WAITING_STORAGE) {
            if (info != null && !info.available) {
                toast(info.unavailableReason);
                return;
            }
            ensureDownloadsStarted();
            if (entry.state == CacheEntry.WAITING_WIFI) toast(R.string.download_wait_wifi);
            else if (entry.state == CacheEntry.WAITING_STORAGE) toast(R.string.cache_state_waiting_storage);
            else toast(R.string.cache_no_action);
        }
    }

    private void playCachedEntry(CacheEntry clicked) {
        LinkedHashMap<Long, CacheEntry> unique = new LinkedHashMap<>();
        for (CacheEntry entry : cacheEntries) {
            if (!entry.done() || !rowAvailable(entry.id)) continue;
            if (entry.songId == clicked.songId) {
                unique.put(entry.songId, clicked);
                continue;
            }
            CacheEntry existing = unique.get(entry.songId);
            if (existing == null || (entry.isOriginalCache() && !existing.isOriginalCache())) {
                unique.put(entry.songId, entry);
            }
        }
        if (!unique.containsKey(clicked.songId)) unique.put(clicked.songId, clicked);
        List<Song> queue = new ArrayList<>(unique.size());
        int target = -1;
        for (CacheEntry entry : unique.values()) {
            if (entry.songId == clicked.songId) target = queue.size();
            queue.add(entry.asSong());
        }
        if (target < 0) return;
        closeCache();
        requestPlay(queue, target, true, true);
    }

    private void confirmDeleteCache(CacheEntry entry) {
        if (cacheView == null || clearingCache) return;
        if (entry.state == CacheEntry.RUNNING) {
            toast(R.string.cache_no_action);
            return;
        }
        CacheAdapter.RowInfo info = rowInfoFor(entry.id);
        if (info != null && !info.available) {
            toast(getString(R.string.cache_delete_unavailable_toast, info.unavailableReason));
            return;
        }
        if (snapshot != null && !snapshot.idle() && snapshot.usingCache && snapshot.song.id == entry.songId && entry.done()) {
            toast(R.string.cache_delete_playing_block);
            return;
        }
        boolean legacySaf = isLegacyRecordOnlyCandidate(entry);
        String body = getString(legacySaf
                        ? R.string.cache_delete_confirm_body_location_legacy
                        : R.string.cache_delete_confirm_body_location,
                entry.title, CacheLocation.shortLabel(this, entry.location), Formats.bytes(entry.bytes));
        new AlertDialog.Builder(this)
                .setTitle(R.string.cache_delete_confirm_title)
                .setMessage(body)
                .setPositiveButton(R.string.delete, (dialog, which) -> deleteCacheEntry(entry))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * 只有确实会走“保留文件、仅移除记录”的旧版登记才显示旧版确认文案：
     *  - DONE 行：唯一路径指向无 token/摘要的旧 FINAL 登记，且没有残留 partial_path；
     *  - pending 行：无最终路径，partial_path 指向无检查点(size<0)的旧 PARTIAL 登记。
     * 新式临时文件仍按完整长度+摘要核验后删除，不能误标为“保留文件”。
     */
    private boolean isLegacyRecordOnlyCandidate(CacheEntry entry) {
        if (entry == null || CacheLocation.kind(entry.location) != CacheLocation.KIND_TREE) return false;
        String path = entry.path == null ? "" : entry.path;
        String partial = entry.partialPath == null ? "" : entry.partialPath;
        try {
            if (entry.state == CacheEntry.DONE) {
                if (!partial.isEmpty() || path.isEmpty()) return false;
                DownloadStore.TrackedDocument document = store.findTrackedSafDocument(
                        entry.owner, entry.location, path);
                return document != null && document.role == DownloadStore.DOC_FINAL
                        && document.token.isEmpty() && document.digest.isEmpty();
            }
            if (!path.isEmpty() || partial.isEmpty()) return false;
            DownloadStore.TrackedDocument document = store.findTrackedSafDocument(
                    entry.owner, entry.location, partial);
            return document != null && document.role == DownloadStore.DOC_PARTIAL
                    && document.size < 0 && document.digest.isEmpty();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private void deleteCacheEntry(CacheEntry entry) {
        final long expectedOwner = owner;
        io.execute(() -> {
            String failure = null;
            String notice = null;
            boolean deleted = false;
            try {
                CacheEntry current = store.find(expectedOwner, entry.id);
                if (current == null) {
                    deleted = true;
                } else if (current.state == CacheEntry.RUNNING) {
                    failure = getString(R.string.cache_no_action);
                } else {
                    CacheLocation.Availability availability = CacheLocation.inspect(this, expectedOwner, current.location);
                    if (!availability.readable) {
                        failure = getString(R.string.cache_delete_unavailable_toast, availability.reason(this));
                    } else if (current.state == CacheEntry.QUEUED || current.state == CacheEntry.WAITING_WIFI
                            || current.state == CacheEntry.WAITING_STORAGE) {
                        boolean hasFiles = !current.partialPath.isEmpty() || !current.path.isEmpty();
                        CacheFiles.DeleteResult fileResult = hasFiles
                                ? CacheFiles.deleteEntryChecked(this, expectedOwner, current) : null;
                        if (fileResult != null && !fileResult.ok) {
                            failure = fileResult.detail;
                        } else {
                            CacheEntry removed = store.removeIfUnchanged(expectedOwner, current);
                            if (removed == null) {
                                failure = getString(R.string.cache_busy);
                            } else {
                                deleted = true;
                                if (fileResult != null && fileResult.recordOnly) {
                                    notice = getString(R.string.cache_delete_legacy_kept, fileResult.retainedFile);
                                }
                            }
                        }
                    } else {
                        CacheFiles.DeleteResult fileResult = CacheFiles.deleteEntryChecked(this, expectedOwner, current);
                        if (!fileResult.ok) {
                            failure = fileResult.detail;
                        } else {
                            CacheEntry removed = store.removeIfUnchanged(expectedOwner, current);
                            if (removed == null) failure = getString(R.string.cache_busy);
                            else {
                                deleted = true;
                                if (fileResult.recordOnly) {
                                    notice = getString(R.string.cache_delete_legacy_kept, fileResult.retainedFile);
                                }
                            }
                        }
                    }
                    if (deleted) {
                        try {
                            if (!store.hasDone(expectedOwner, entry.songId)) {
                                OfflineAssets.deleteSong(this, expectedOwner, entry.songId);
                            }
                        } catch (RuntimeException ignored) {
                            // 资源清理失败由下次对账处理。
                        }
                    }
                }
            } catch (RuntimeException crash) {
                failure = getString(R.string.cache_busy);
            }
            final String message = failure;
            final String successNotice = notice;
            final boolean ok = deleted;
            main.post(() -> {
                if (destroyed) return;
                if (message != null && !message.isEmpty()) {
                    toast(message);
                    scheduleCacheRefresh();
                    return;
                }
                if (ok) DownloadEvents.notifyChanged();
                if (successNotice != null && !successNotice.isEmpty()) toast(successNotice);
                scheduleCacheRefresh();
            });
        });
    }

    private void confirmClearCache() {
        if (cacheView == null || clearingCache || cacheEntries.isEmpty()) return;
        int blocking = cacheModel != null && cacheModel.owner == owner ? cacheModel.unavailableCount : 0;
        if (blocking > 0) {
            showAlert(getString(R.string.cache_clear_unavailable_title), getString(R.string.cache_clear_unavailable));
            return;
        }
        boolean active = false;
        for (CacheEntry entry : cacheEntries) {
            if (entry.pending()) {
                active = true;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.cache_clear_confirm_title)
                .setMessage(active ? R.string.cache_clear_confirm_body : R.string.cache_clear_confirm_body_idle)
                .setPositiveButton(R.string.cache_clear, (dialog, which) -> clearCacheNow())
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void clearCacheNow() {
        if (clearingCache) return;
        clearingCache = true;
        if (snapshot != null && !snapshot.idle() && snapshot.usingCache && playbackService != null) {
            // 避免删掉正在被 ExoPlayer 读取的缓存文件；清空缓存是用户明确确认的破坏性操作。
            playbackService.stopPlayback();
            closePlayer();
        }
        updateCacheUi();
        final long expectedOwner = owner;
        DownloadService running = DownloadService.instance();
        if (running != null) {
            int result = running.clearAndStop(expectedOwner);
            if (result == DownloadService.CLEAR_STARTED) {
                // 服务清空属于异步操作；真实结果会通过不可变 ClearResult 事件/恢复时补发。
                // 兜底只恢复界面，不在缺少结果时猜测“已清空/部分失败”；读取大文件摘要可能超过 20 秒。
                main.postDelayed(() -> {
                    if (destroyed || !clearingCache) return;
                    handleServiceClearTimeout();
                }, 120_000);
                return;
            }
            clearingCache = false;
            updateCacheUi();
            if (result == DownloadService.CLEAR_BLOCKED_UNAVAILABLE) {
                showAlert(getString(R.string.cache_clear_unavailable_title), getString(R.string.cache_clear_unavailable));
            } else {
                toast(R.string.cache_busy);
            }
            scheduleCacheRefresh();
            return;
        }
        io.execute(() -> {
            // 0=成功, 1=位置不可用, 2=部分失败, 3=错误, 4=归属无法核实,
            // 5=旧版文件保留且仅移除记录, 6=部分失败且旧版文件已保留
            int outcome = 0;
            List<String> legacyRetainedFiles = new ArrayList<>();
            try {
                List<CacheEntry> all = store.entries(expectedOwner);
                for (CacheEntry entry : all) {
                    if (!CacheLocation.readable(this, expectedOwner, entry.location)) {
                        outcome = 1;
                        break;
                    }
                }
                if (outcome == 0) {
                    Map<String, List<CacheEntry>> byLocation = new LinkedHashMap<>();
                    for (CacheEntry entry : all) {
                        byLocation.computeIfAbsent(entry.location, key -> new ArrayList<>()).add(entry);
                    }
                    List<CacheEntry> succeeded = new ArrayList<>();
                    boolean allOk = true;
                    boolean ownershipUnverified = false;
                    for (Map.Entry<String, List<CacheEntry>> group : byLocation.entrySet()) {
                        List<CacheEntry> groupEntries = group.getValue();
                        CacheFiles.ClearOutcome clearOutcome = CacheFiles.clearLocationChecked(
                                this, expectedOwner, group.getKey(), groupEntries);
                        List<Long> failed = clearOutcome.failed;
                        ownershipUnverified |= clearOutcome.ownershipUnverified;
                        legacyRetainedFiles.addAll(clearOutcome.legacyRetainedFiles);
                        for (CacheEntry entry : groupEntries) {
                            if (failed.contains(entry.id)) allOk = false;
                            else succeeded.add(entry);
                        }
                    }
                    store.deleteIdsIfUnchanged(expectedOwner, succeeded);
                    List<CacheEntry> remaining = store.entries(expectedOwner);
                    // 以数据库真实剩余行为准：并发刷新可能已先移除部分行，只要本账号确实清空即可；
                    // 未删净或出现并发新行时绝不能提示“已清空”或删除其离线资源。
                    if (!remaining.isEmpty()) allOk = false;
                    if (allOk) {
                        OfflineAssets.deleteOwner(this, expectedOwner);
                    } else {
                        OfflineAssets.invalidate();
                        OfflineAssets.cleanupOrphans(this, expectedOwner);
                    }
                    if (!allOk) {
                        if (!legacyRetainedFiles.isEmpty()) outcome = 6;
                        else outcome = ownershipUnverified ? 4 : 2;
                    } else {
                        DownloadEvents.notifyChanged();
                        if (!legacyRetainedFiles.isEmpty()) outcome = 5;
                        else if (ownershipUnverified) outcome = 4;
                    }
                }
            } catch (RuntimeException failure) {
                outcome = 3;
            }
            final int result = outcome;
            // 本地清空（无下载服务）也发布统一的不可变结果：活动退后台/被销毁后可在恢复时补发保留名单；
            // 只有“位置不可用/数据库异常”保留当前 Activity 的一次性告警。
            final boolean viaClearResult = result == 0 || result == 2 || result == 4 || result == 5 || result == 6;
            if (viaClearResult) {
                boolean allOkResult = result == 0 || result == 5;
                boolean ownershipResult = result == 4 || result == 5 || result == 6;
                DownloadEvents.notifyClearResult(new DownloadEvents.ClearResult(expectedOwner,
                        allOkResult, ownershipResult, allOkResult ? 0 : 1, legacyRetainedFiles));
            }
            main.post(() -> {
                clearingCache = false;
                if (destroyed) return;
                if (!viaClearResult && result == 1) {
                    showAlert(getString(R.string.cache_clear_unavailable_title), getString(R.string.cache_clear_unavailable));
                } else if (!viaClearResult && result == 3) {
                    toast(R.string.cache_busy);
                }
                scheduleCacheRefresh();
            });
        });
    }

    /**
     * 消费服务异步清空的不可变结果：只在结果事件/恢复时确认完成，不再由通用刷新猜测“已清空”。
     * 结果在 Activity 退后台或重建期间会保留，待重新回到前台且账号匹配时补发。
     */
    private void handleServiceClearResult() {
        if (destroyed || !loggedIn || owner <= 0) return;
        DownloadEvents.ClearResult result = DownloadEvents.pendingClearResult(owner);
        if (result == null) return;
        DownloadEvents.acknowledgeClearResult(result);
        boolean wasClearing = clearingCache;
        clearingCache = false;
        if (wasClearing) updateCacheUi();
        if (!result.legacyRetainedFiles.isEmpty()) {
            showLegacyRetained(result.allOk, result.legacyRetainedFiles);
        } else if (!result.allOk || result.ownershipUnverified) {
            if (!result.allOk && !result.ownershipUnverified) {
                toast(R.string.cache_clear_partial);
            } else {
                toast(R.string.cache_clear_ownership);
            }
        } else {
            toast(R.string.cache_cleared);
        }
        scheduleCacheRefresh();
    }

    /** 服务清空长时间未回传结果时的兜底：不猜测成功/失败，只恢复界面；真实结果到达后仍会提示。 */
    private void handleServiceClearTimeout() {
        if (destroyed || !loggedIn || owner <= 0) return;
        DownloadEvents.ClearResult result = DownloadEvents.pendingClearResult(owner);
        if (result != null) {
            handleServiceClearResult();
            return;
        }
        if (!clearingCache) return;
        clearingCache = false;
        updateCacheUi();
        scheduleCacheRefresh();
        toast(R.string.cache_clear_pending);
    }

    private void showLegacyRetained(boolean allOk, List<String> files) {
        if (files == null || files.isEmpty()) return;
        String names = formatRetainedFiles(files);
        showAlert(getString(R.string.cache_clear_legacy_title),
                getString(allOk ? R.string.cache_clear_legacy_kept : R.string.cache_clear_legacy_partial,
                        files.size(), names));
    }

    private static String formatRetainedFiles(List<String> files) {
        int limit = Math.min(12, files.size());
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) text.append('\n');
            text.append("• ").append(files.get(i) == null || files.get(i).isEmpty() ? "（未命名文件）" : files.get(i));
        }
        if (files.size() > limit) {
            text.append('\n').append("… 共 ").append(files.size()).append(" 个文件");
        }
        return text.toString();
    }

    private void handleCacheClickForSong(Song song) {
        if (song == null || !loggedIn) return;
        if (clearingCache) {
            toast(R.string.cache_busy);
            return;
        }
        CacheEntry original = findOriginalEntry(song.id);
        if (original != null) {
            if (original.done()) {
                CacheAdapter.RowInfo info = rowInfoFor(original.id);
                if (info != null && !info.available) {
                    toast(R.string.download_cached_unavailable);
                } else {
                    toast(R.string.download_cached);
                }
                openCache();
                return;
            }
            if (original.pending()) {
                openCache();
                return;
            }
            if (original.state == CacheEntry.FAILED) {
                retryEntry(original);
                return;
            }
        }
        enqueueOriginalForSong(song);
    }

    private void enqueueOriginalForSong(Song song) {
        if (!loggedIn || song == null) return;
        if (!api.hasLocalSession()) {
            main.post(this::handleSessionExpired);
            return;
        }
        final long expectedOwner = owner;
        final String target = CacheLocation.currentTarget(this, expectedOwner);
        final String title = song.title;
        io.execute(() -> {
            int result;
            try {
                result = store.enqueueOriginal(expectedOwner, song, target);
            } catch (RuntimeException failure) {
                result = DownloadStore.ENQUEUE_ERROR;
            }
            final int outcome = result;
            main.post(() -> {
                if (destroyed || !loggedIn || owner != expectedOwner) return;
                if (outcome == DownloadStore.ENQUEUE_ADDED || outcome == DownloadStore.ENQUEUE_REQUEUED) {
                    boolean wifi = activeWifiNetwork() != null;
                    if (wifi) toast(getString(R.string.download_started, title));
                    else toast(R.string.download_queued_wait_wifi);
                    scheduleCacheRefresh();
                    ensureDownloadsStarted();
                } else if (outcome == DownloadStore.ENQUEUE_DONE) {
                    toast(R.string.download_cached);
                    scheduleCacheRefresh();
                    openCache();
                } else if (outcome == DownloadStore.ENQUEUE_UNAVAILABLE) {
                    toast(R.string.download_cached_unavailable);
                    scheduleCacheRefresh();
                    openCache();
                } else if (outcome == DownloadStore.ENQUEUE_ACTIVE) {
                    toast(R.string.download_exists);
                    scheduleCacheRefresh();
                    openCache();
                } else {
                    toast(R.string.cache_enqueue_failed);
                }
            });
        });
    }

    private void retryEntry(CacheEntry entry) {
        if (!loggedIn || entry == null) return;
        if (!api.hasLocalSession()) {
            main.post(this::handleSessionExpired);
            return;
        }
        if (entry.state == CacheEntry.RUNNING || entry.state == CacheEntry.QUEUED) {
            toast(R.string.cache_no_action);
            return;
        }
        final long expectedOwner = owner;
        final String target = CacheLocation.currentTarget(this, expectedOwner);
        final boolean legacy = !AudioQuality.ORIGINAL.equals(entry.quality);
        io.execute(() -> {
            int outcome;
            if (legacy) {
                try {
                    outcome = store.enqueueOriginal(expectedOwner, entry.asSong(), target);
                    if (outcome != DownloadStore.ENQUEUE_ERROR && entry.state == CacheEntry.FAILED) {
                        // 旧低音质失败任务改为入队原声后移除旧失败行；DONE 旧缓存绝不改名/删除。
                        store.remove(expectedOwner, entry.id);
                    }
                } catch (RuntimeException failure) {
                    outcome = DownloadStore.ENQUEUE_ERROR;
                }
            } else {
                boolean queued;
                try {
                    queued = store.requeue(expectedOwner, entry.id, target);
                } catch (RuntimeException failure) {
                    queued = false;
                }
                outcome = queued ? DownloadStore.ENQUEUE_REQUEUED : DownloadStore.ENQUEUE_ERROR;
            }
            final int result = outcome;
            main.post(() -> {
                if (destroyed || !loggedIn || owner != expectedOwner) return;
                if (result == DownloadStore.ENQUEUE_ERROR) {
                    toast(R.string.cache_busy);
                    return;
                }
                if (result == DownloadStore.ENQUEUE_DONE || result == DownloadStore.ENQUEUE_UNAVAILABLE) {
                    toast(result == DownloadStore.ENQUEUE_DONE
                            ? R.string.download_cached : R.string.download_cached_unavailable);
                    scheduleCacheRefresh();
                    ensureDownloadsStarted();
                    return;
                }
                toast(R.string.download_retry_queued);
                scheduleCacheRefresh();
                ensureDownloadsStarted();
            });
        });
    }

    private void ensureDownloadsStarted() {
        if (!loggedIn || !api.hasLocalSession() || clearingCache) return;
        try {
            DownloadService.start(this, owner);
        } catch (RuntimeException failure) {
            toast(R.string.cache_busy);
        }
    }

    private void registerDownloadEvents() {
        if (!activityStarted || downloadListenerRegistered) return;
        DownloadEvents.register(downloadListener);
        downloadListenerRegistered = true;
    }

    private void unregisterDownloadEvents() {
        if (!downloadListenerRegistered) return;
        DownloadEvents.unregister(downloadListener);
        downloadListenerRegistered = false;
    }

    private Network activeWifiNetwork() {
        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (manager == null) return null;
        Network network = manager.getActiveNetwork();
        if (network == null) return null;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        if (capabilities == null) return null;
        boolean wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        return wifi ? network : null;
    }

    // ───────────────────────── 退出与会话失效 ─────────────────────────

    private void confirmLogout() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.logout_confirm_title)
                .setMessage(R.string.logout_confirm_body)
                .setPositiveButton(R.string.logout, (dialog, which) -> {
                    resetSessionState();
                    showLogin("");
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void handleSessionExpired() {
        if (destroyed || !loggedIn) return;
        resetSessionState();
        showLogin(getString(R.string.session_expired));
    }

    private void resetSessionState() {
        loggedIn = false;
        restoreInProgress = false;
        retryInProgress = false;
        loadingSongs = false;
        clearingCache = false;
        loginInProgress = false;
        stopTicker();
        dismissQualityDialog();
        closePlayer();
        closeCache();
        if (playbackService != null) {
            try {
                playbackService.setListener(null);
                playbackService.stopPlayback();
            } catch (RuntimeException ignored) {
                // 服务已断开。
            }
        }
        unbindPlayback();
        unregisterDownloadEvents();
        DownloadService.stop(this);
        api.signOut();
        owner = 0;
        libraryGeneration++;
        libraryErrorMessage = "";
        cacheRefreshInFlight = false;
        cacheRefreshAgain = false;
        cacheEntries = Collections.emptyList();
        cacheRowInfos = Collections.emptyMap();
        cacheModel = null;
        assetBackfillRequested.clear();
        rowStatuses = new HashMap<>();
        allSongs = Collections.emptyList();
        visibleSongs = Collections.emptyList();
        snapshot = null;
        lastPlayingSongId = -1;
        lastPlaybackError = "";
        playerDisplayedSongId = -1;
        pendingQueue = null;
        pendingIndex = 0;
        pendingCacheOnly = false;
        pendingOpenPlayer = false;
        lyricRequestSeq++;
        lyricState = LYRIC_UNKNOWN;
        lyricSongId = -1;
        currentLyrics = Lyrics.EMPTY;
        lyricActiveIndex = -1;
        showLyrics = false;
    }

    private void showAlert(String title, String message) {
        if (destroyed) return;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.confirm, null)
                .show();
    }

    private void toast(int message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
    }

    private void toast(String message) {
        if (message == null || message.isEmpty()) return;
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
    }

    // ───────────────────────── 仅测试可见的轻量探针（不改变生产逻辑） ─────────────────────────

    boolean tickerScheduledForTests() {
        return tickerScheduled;
    }

    boolean lyricsVisibleForTests() {
        return showLyrics;
    }

    int lyricActiveIndexForTests() {
        return lyricActiveIndex;
    }
}
