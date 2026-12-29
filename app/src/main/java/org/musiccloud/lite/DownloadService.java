package org.musiccloud.lite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;

/**
 * 单线程、单任务的原声缓存前台服务。
 *
 * 关键约束：
 *  - 新任务固定请求 quality=original；响应必须 HTTP 200、audio/*、X-MusicCloud-Quality==original、
 *    Content-Length>0 且实际写入字节等于长度，任何不符都明确失败、不标 DONE。
 *  - 只允许在 Wi-Fi 下传输：使用 ConnectivityManager 网络回调获取/绑定 Wi-Fi 网络，
 *    通过 Network.openConnection 建立连接（失败不回退默认网络）；下载前与读循环中检查 Wi-Fi 与 VALIDATED；
 *    断网会断开连接、清理 .part、任务转为 WAITING_WIFI，释放 WakeLock 与工作线程，恢复后自动继续。
 *  - 目标位置（SD 卡应用专属目录/SAF 文件夹）不可用或空间不足时进入 WAITING_STORAGE / FAILED，
 *    绝不静默写回内置存储；不覆盖用户已有文件，清空不递归删除用户目录。
 *  - 整首重下，不做字节级断点续传（服务端无 ETag/Last-Modified，无法保证分段版本一致）。
 */
public final class DownloadService extends Service {
    static final String CHANNEL_ID = "lite_downloads";
    static final int NOTICE_ID = 5201;
    static final String ACTION_START = "org.musiccloud.lite.action.START_DOWNLOAD";
    static final String EXTRA_OWNER = "owner";
    static final int CLEAR_BUSY = 0;
    static final int CLEAR_STARTED = 1;
    static final int CLEAR_BLOCKED_UNAVAILABLE = 2;

    private static final long PROGRESS_INTERVAL_MS = 500;
    private static final long SPACE_RESERVE_BYTES = 1024 * 1024;
    private static final int WIFI_REQUEST_TIMEOUT_MS = 15_000;
    private static final int MODE_NONE = 0;
    private static final int MODE_ACTIVE = 1;
    private static final int MODE_PASSIVE = 2;

    private static volatile DownloadService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lite-download");
        thread.setDaemon(true);
        return thread;
    });
    /** 歌词/小封面抓取独立于音频队列，避免网易云慢查阻塞后续歌曲下载。 */
    private final ExecutorService assetWorker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lite-assets");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean workerBusy = new AtomicBoolean(false);
    private final AtomicBoolean workerAgain = new AtomicBoolean(false);
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    /** 已提交但尚未结束的歌词/封面抓取任务；服务必须等这些任务结束再停止。 */
    private final AtomicInteger pendingAssetTasks = new AtomicInteger();

    private ApiClient api;
    private DownloadStore store;
    private NotificationManager notifications;
    private PendingIntent openApp;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager connectivity;
    private NetworkRequest wifiRequest;
    private Network wifiNetwork;
    private int wifiCallbackMode = MODE_NONE;

    private volatile long owner;
    private volatile long activeId;
    private volatile ApiClient.StreamConnection active;
    private volatile HttpURLConnection opening;
    private volatile boolean stopping;
    private volatile boolean clearing;
    private volatile boolean pauseRequested;
    private boolean foreground;
    private long startGeneration;

    private final ConnectivityManager.NetworkCallback activeWifiCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            onWifiCallbackAvailable(network);
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            onWifiCallbackCapabilities(network, capabilities);
        }

        @Override
        public void onLost(Network network) {
            onWifiCallbackLost(network);
        }

        @Override
        public void onUnavailable() {
            onActiveUnavailable();
        }
    };

    private final ConnectivityManager.NetworkCallback passiveWifiCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            onWifiCallbackAvailable(network);
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            onWifiCallbackCapabilities(network, capabilities);
        }

        @Override
        public void onLost(Network network) {
            onWifiCallbackLost(network);
        }
    };

    private final BroadcastReceiver storageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            // 插回 SD 卡或卷状态变化时重新探测；回调只触发一次 drain，不轮询。
            requestDrain();
        }
    };

    /** Android 9 的 AppComponentFactory 通过 Class.newInstance() 创建 Service，必须是 public 无参构造器。 */
    public DownloadService() {
        super();
    }

    static void start(Context context, long owner) {
        Intent intent = new Intent(context, DownloadService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_OWNER, owner);
        context.startForegroundService(intent);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, DownloadService.class));
    }

    /** 仅用于同一进程内的“清空缓存”协作；跨进程时调用方会直接清理磁盘。 */
    static DownloadService instance() {
        return instance;
    }

    long owner() {
        return owner;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        api = ApiClient.get(this);
        store = DownloadStore.get(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                getString(R.string.notification_channel_downloads), NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_CACHE, true);
        openApp = PendingIntent.getActivity(this, NOTICE_ID, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        connectivity = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connectivity != null) {
            wifiRequest = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    // VALIDATED/CAPTIVE_PORTAL 属于不可请求能力，只能在能力回调中检查，不能写入 NetworkRequest。
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
        }
        registerStorageReceiver();
        instance = this;
    }

    private void registerStorageReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        filter.addAction(Intent.ACTION_MEDIA_EJECT);
        filter.addAction(Intent.ACTION_MEDIA_REMOVED);
        filter.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        filter.addDataScheme("file");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(storageReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(storageReceiver, filter);
            }
        } catch (RuntimeException ignored) {
            // 注册失败不影响 Wi-Fi/用户重试恢复路径。
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // startForegroundService 要求无论参数是否有效都尽快进入前台，避免触发 ANR。
        startForegroundCompat(buildPreparingNotification());
        long requested = intent.getLongExtra(EXTRA_OWNER, 0);
        if (requested <= 0 || api.userId() != requested || !api.hasLocalSession()
                || (owner != 0 && owner != requested) || clearing || stopping) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        owner = requested;
        startGeneration++;
        pauseRequested = false;
        ensureWifiWatch();
        requestDrain();
        return START_NOT_STICKY;
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTICE_ID, notification);
        }
        foreground = true;
    }

    // ───────────────────────── Wi-Fi 网络回调 ─────────────────────────

    private boolean isWifiCapabilities(NetworkCapabilities capabilities) {
        if (capabilities == null) return false;
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    }

    private boolean isWifiUsable(Network network) {
        if (network == null || connectivity == null) return false;
        try {
            return isWifiCapabilities(connectivity.getNetworkCapabilities(network));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private boolean wifiUsable() {
        Network current = wifiNetwork;
        return current != null && isWifiUsable(current);
    }

    private void seedActiveWifi() {
        if (connectivity == null) return;
        try {
            Network activeNetwork = connectivity.getActiveNetwork();
            if (isWifiUsable(activeNetwork)) wifiNetwork = activeNetwork;
        } catch (RuntimeException ignored) {
            // 保持等待。
        }
    }

    /** 首次请求 Wi-Fi 时使用带 15s 超时的 requestNetwork，并绑定该网络；超时后改用被动回调等待，避免长期持有请求。 */
    private void ensureWifiWatch() {
        if (stopping || connectivity == null || wifiRequest == null || wifiCallbackMode != MODE_NONE) return;
        try {
            connectivity.requestNetwork(wifiRequest, activeWifiCallback, main, WIFI_REQUEST_TIMEOUT_MS);
            wifiCallbackMode = MODE_ACTIVE;
        } catch (SecurityException | IllegalArgumentException failure) {
            wifiCallbackMode = MODE_NONE;
            switchToPassiveWatch();
        }
    }

    private void switchToPassiveWatch() {
        if (stopping || connectivity == null || wifiRequest == null || wifiCallbackMode != MODE_NONE) return;
        try {
            connectivity.registerNetworkCallback(wifiRequest, passiveWifiCallback, main);
            wifiCallbackMode = MODE_PASSIVE;
        } catch (SecurityException | IllegalArgumentException failure) {
            wifiCallbackMode = MODE_NONE;
        }
    }

    private void releaseWifiWatch() {
        if (connectivity == null || wifiCallbackMode == MODE_NONE) {
            wifiCallbackMode = MODE_NONE;
            wifiNetwork = null;
            return;
        }
        int mode = wifiCallbackMode;
        wifiCallbackMode = MODE_NONE;
        wifiNetwork = null;
        try {
            if (mode == MODE_ACTIVE) connectivity.unregisterNetworkCallback(activeWifiCallback);
            else if (mode == MODE_PASSIVE) connectivity.unregisterNetworkCallback(passiveWifiCallback);
        } catch (RuntimeException ignored) {
            // 已超时/已释放。
        }
    }

    private void onWifiCallbackAvailable(Network network) {
        if (isWifiUsable(network)) {
            wifiNetwork = network;
            if (!stopping && !clearing) requestDrain();
        }
    }

    private void onWifiCallbackCapabilities(Network network, NetworkCapabilities capabilities) {
        if (isWifiCapabilities(capabilities)) {
            if (!network.equals(wifiNetwork)) {
                wifiNetwork = network;
                if (!stopping && !clearing) requestDrain();
            }
        } else if (network.equals(wifiNetwork)) {
            wifiNetwork = null;
            cancelActive();
            if (!stopping && !clearing) requestDrain();
        }
    }

    private void onWifiCallbackLost(Network network) {
        if (network.equals(wifiNetwork) || wifiNetwork == null) {
            wifiNetwork = null;
            cancelActive();
            if (!stopping && !clearing) requestDrain();
        }
    }

    private void onActiveUnavailable() {
        // 15 秒内没有可用 Wi-Fi：主动请求自动释放；转为被动回调等待 Wi-Fi 出现（不轮询）。
        if (wifiCallbackMode == MODE_ACTIVE) wifiCallbackMode = MODE_NONE;
        wifiNetwork = null;
        if (!stopping && !clearing) {
            switchToPassiveWatch();
            requestDrain();
        }
    }

    // ───────────────────────── 调度 ─────────────────────────

    private void requestDrain() {
        // 队列因空间/鉴权/网络错误暂停时，不再响应网络/挂载回调启动新任务；等待已提交的资源任务收尾后停服务。
        if (stopping || clearing || pauseRequested) return;
        if (!workerBusy.compareAndSet(false, true)) {
            workerAgain.set(true);
            return;
        }
        worker.execute(() -> {
            try {
                runDrain();
            } catch (RuntimeException failure) {
                // 单个运行时异常不应使服务永久卡在 RUNNING：回队等待下次触发。
                if (!stopping && !clearing && owner > 0) {
                    try {
                        store.requeueRunning(owner);
                        DownloadEvents.notifyChanged();
                    } catch (RuntimeException ignored) {
                        // 数据库不可用时交由下次启动恢复。
                    }
                }
                pauseRequested = true;
                main.post(() -> {
                    finishOrWait(startGeneration, owner);
                });
            } finally {
                workerBusy.set(false);
                if (workerAgain.getAndSet(false) && !stopping && !clearing) requestDrain();
            }
        });
    }

    private void runDrain() {
        final long currentOwner = owner;
        if (currentOwner <= 0 || stopping || clearing) return;
        if (api.userId() != currentOwner || !api.hasLocalSession()) {
            main.post(() -> {
                if (!stopping && !clearing) {
                    pauseRequested = true;
                    finishOrWait(startGeneration, currentOwner);
                }
            });
            return;
        }
        List<CacheEntry> entries = store.entries(currentOwner);
        CacheFiles.cleanupPartials(this, currentOwner, entries);
        if (initialized.compareAndSet(false, true)) {
            CacheFiles.cleanupLocationPartials(this, currentOwner, CacheLocation.currentTarget(this, currentOwner));
        }
        if (store.requeueRunning(currentOwner) > 0) DownloadEvents.notifyChanged();

        // 已挂载/授权恢复的 WAITING_STORAGE 任务重新排队；不可用的保持等待。
        Set<String> checkedLocations = new HashSet<>();
        for (CacheEntry entry : entries) {
            if (entry.state != CacheEntry.WAITING_STORAGE) continue;
            if (!checkedLocations.add(entry.location)) continue;
            if (CacheLocation.writable(this, currentOwner, entry.location)) {
                if (store.requeueWaitingStorage(currentOwner, entry.location) > 0) DownloadEvents.notifyChanged();
            }
        }

        seedActiveWifi();
        ensureWifiWatch();
        boolean wifi = wifiUsable();
        if (!wifi) {
            ensureWifiWatch();
            if (store.markAllQueuedWaitingWifi(currentOwner, getString(R.string.download_wait_wifi)) > 0) {
                DownloadEvents.notifyChanged();
            }
            main.post(() -> finishOrWait(startGeneration, currentOwner));
            return;
        }
        if (store.requeueWaitingWifi(currentOwner) > 0) DownloadEvents.notifyChanged();

        boolean pauseQueue = false;
        wakeLock = acquireWakeLock();
        try {
            while (!stopping && !clearing) {
                if (api.userId() != currentOwner || !api.hasLocalSession()) break;
                Network network = wifiNetwork;
                if (network == null || !isWifiUsable(network)) {
                    if (store.markAllQueuedWaitingWifi(currentOwner, getString(R.string.download_wait_wifi)) > 0) {
                        DownloadEvents.notifyChanged();
                    }
                    break;
                }
                CacheEntry item = store.nextQueued(currentOwner);
                if (item == null) break;
                CacheLocation.Availability availability = CacheLocation.inspect(this, currentOwner, item.location);
                if (!availability.writable()) {
                    store.markWaitingStorage(currentOwner, item.id, availability.reason(this));
                    DownloadEvents.notifyChanged();
                    continue;
                }
                if (!store.markRunning(currentOwner, item.id, item.quality)) continue;
                // markRunning 之后重新读取：进度通知副本必须是 RUNNING 行，避免 UI 以旧状态丢弃增量进度。
                CacheEntry runningItem = store.find(currentOwner, item.id);
                if (runningItem != null && runningItem.state == CacheEntry.RUNNING) item = runningItem;
                activeId = item.id;
                DownloadEvents.notifyChanged();
                try {
                    download(item, currentOwner, network);
                } catch (WifiLostException loss) {
                    if (!stopping && !clearing) {
                        if (store.markWaitingWifi(currentOwner, item.id, getString(R.string.download_wait_wifi))) {
                            DownloadEvents.notifyChanged();
                        }
                    }
                    break;
                } catch (CacheFiles.UnavailableException unavailable) {
                    if (!stopping && !clearing) {
                        store.markWaitingStorage(currentOwner, item.id, unavailable.getMessage());
                        DownloadEvents.notifyChanged();
                    }
                    break;
                } catch (CacheFiles.NoSpaceException space) {
                    if (!stopping && !clearing) {
                        store.finishFailed(currentOwner, item.id, getString(R.string.download_failed_space));
                        DownloadEvents.notifyChanged();
                        pauseQueue = true;
                    }
                    break;
                } catch (SessionExpiredException expired) {
                    if (!stopping && !clearing) {
                        store.finishFailed(currentOwner, item.id, getString(R.string.session_expired));
                        DownloadEvents.notifyChanged();
                        pauseQueue = true;
                    }
                    break;
                } catch (HttpStatusException httpFailure) {
                    if (!stopping && !clearing) {
                        store.finishFailed(currentOwner, item.id, ApiClient.describe(httpFailure));
                        DownloadEvents.notifyChanged();
                        if (httpFailure.status == 401 || httpFailure.status == 403) {
                            pauseQueue = true;
                            break;
                        }
                    }
                } catch (DownloadValidationException invalid) {
                    if (!stopping && !clearing) {
                        store.finishFailed(currentOwner, item.id, invalid.getMessage());
                        DownloadEvents.notifyChanged();
                    }
                } catch (Exception failure) {
                    if (stopping || clearing) {
                        // 取消或清空：不写 FAILED；清空任务会删除记录，服务销毁时 requeueRunning 兜底。
                    } else if (!wifiUsable() || !network.equals(wifiNetwork) || failure instanceof WifiLostException) {
                        if (store.markWaitingWifi(currentOwner, item.id, getString(R.string.download_wait_wifi))) {
                            DownloadEvents.notifyChanged();
                        }
                        break;
                    } else if (!CacheLocation.writable(this, currentOwner, item.location)) {
                        // 写入过程中拔卡/撤销授权/目录被移除：暂停并保留任务，不静默改写到内置目录。
                        CacheLocation.Availability target = CacheLocation.inspect(this, currentOwner, item.location);
                        store.markWaitingStorage(currentOwner, item.id, target.reason(this));
                        DownloadEvents.notifyChanged();
                        break;
                    } else {
                        boolean noSpace = isNoSpace(failure);
                        String message = noSpace ? getString(R.string.download_failed_space) : ApiClient.describe(failure);
                        store.finishFailed(currentOwner, item.id, message);
                        DownloadEvents.notifyChanged();
                        if (noSpace || isNetworkFailure(failure)) {
                            pauseQueue = true;
                            break;
                        }
                    }
                } finally {
                    active = null;
                    activeId = 0;
                    opening = null;
                }
                if (pauseQueue) break;
            }
        } finally {
            releaseWakeLock();
            final long generation = startGeneration;
            final boolean pause = pauseQueue;
            // 先在工作线程发布暂停标志，避免 workerBusy 释放后、主线程尚未处理 post 时被 workerAgain/回调重入。
            if (pause) pauseRequested = true;
            main.post(() -> {
                finishOrWait(generation, currentOwner);
            });
        }
    }

    private void finishOrWait(long generation, long currentOwner) {
        if (stopping || clearing || generation != startGeneration || owner != currentOwner) return;
        if (pauseRequested) {
            int assets = pendingAssetTasks.get();
            if (assets > 0) {
                // 队列已暂停，但前序音频的歌词/封面抓取可能仍在进行：保持前台并等它结束，不能立即销毁服务。
                releaseWifiWatch();
                updateAssetNotification(assets);
                return;
            }
            if (workerBusy.get()) {
                // 音频线程可能正处于收尾、即将提交随后的资源任务。
                main.postDelayed(() -> {
                    if (!stopping && !clearing) finishOrWait(generation, currentOwner);
                }, 50);
                return;
            }
            pauseRequested = false;
            stopServiceInternal();
            return;
        }
        List<CacheEntry> entries;
        try {
            entries = store.entries(currentOwner);
        } catch (RuntimeException failure) {
            stopServiceInternal();
            return;
        }
        int queued = 0;
        int waitingWifi = 0;
        int waitingStorage = 0;
        int running = 0;
        String storageReason = "";
        for (CacheEntry entry : entries) {
            switch (entry.state) {
                case CacheEntry.QUEUED:
                    queued++;
                    break;
                case CacheEntry.RUNNING:
                    running++;
                    break;
                case CacheEntry.WAITING_WIFI:
                    waitingWifi++;
                    break;
                case CacheEntry.WAITING_STORAGE:
                    waitingStorage++;
                    if (storageReason.isEmpty() && !entry.error.isEmpty()) storageReason = entry.error;
                    break;
                default:
                    break;
            }
        }
        int assets = pendingAssetTasks.get();
        int audioPending = queued + waitingWifi + waitingStorage + running;
        if (audioPending == 0 && assets == 0) {
            // 音频线程可能刚写成 DONE、尚未提交随后的歌词/封面任务；此时不能抢先停服务。
            if (workerBusy.get()) {
                main.postDelayed(() -> {
                    if (!stopping && !clearing) finishOrWait(generation, currentOwner);
                }, 50);
                return;
            }
            stopServiceInternal();
            return;
        }
        boolean needsWifi = queued > 0 || waitingWifi > 0;
        if (needsWifi) ensureWifiWatch();
        else releaseWifiWatch();
        if (audioPending == 0) {
            // 音频已全部完成，但歌词/小封面仍在抓取：保持前台服务与进度通知，完成后自动停止。
            updateAssetNotification(assets);
        } else {
            updateWaitingNotification(needsWifi, queued + waitingWifi, waitingStorage, storageReason);
        }
    }

    private void stopServiceInternal() {
        releaseWifiWatch();
        foreground = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void updateWaitingNotification(boolean needsWifi, int wifiCount, int storageCount, String storageReason) {
        if (stopping || clearing) return;
        Notification.Builder builder = baseNotification();
        if (needsWifi && storageCount > 0) {
            builder.setContentTitle(getString(R.string.notification_download_wait_both_title))
                    .setContentText(getString(R.string.notification_download_wait_both_text, wifiCount, storageCount));
        } else if (needsWifi) {
            builder.setContentTitle(getString(R.string.notification_download_wait_wifi_title))
                    .setContentText(getString(R.string.notification_download_wait_wifi_text, wifiCount));
        } else {
            String reason = storageReason == null || storageReason.isEmpty()
                    ? getString(R.string.location_reason_provider) : storageReason;
            builder.setContentTitle(getString(R.string.notification_download_wait_storage_title))
                    .setContentText(getString(R.string.notification_download_wait_storage_text, reason, storageCount));
        }
        builder.setProgress(0, 0, false);
        Notification notification = builder.build();
        if (!foreground) startForegroundCompat(notification);
        else notifications.notify(NOTICE_ID, notification);
    }

    private void updateAssetNotification(int pendingAssets) {
        if (stopping || clearing) return;
        Notification notification = baseNotification()
                .setContentTitle(getString(R.string.notification_assets_title))
                .setContentText(getString(R.string.notification_assets_text, Math.max(1, pendingAssets)))
                .setProgress(0, 0, false)
                .build();
        if (!foreground) startForegroundCompat(notification);
        else notifications.notify(NOTICE_ID, notification);
    }

    // ───────────────────────── 下载与严格校验 ─────────────────────────

    private void download(CacheEntry item, long currentOwner, Network network) throws IOException {
        if (!isWifiUsable(network) || !network.equals(wifiNetwork)) throw new WifiLostException();
        ApiClient.StreamConnection response = api.openDownloadStream(item.songId, network, connection -> opening = connection);
        boolean committed = false;
        try (ApiClient.StreamConnection stream = response) {
            if (stream.status != 200) throw new DownloadValidationException(getString(R.string.download_failed_incomplete));
            active = stream;
            opening = null;
            if (stopping || clearing || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
            if (!stream.hasQualityHeader) {
                throw new DownloadValidationException(getString(R.string.download_failed_quality_missing));
            }
            if (!AudioQuality.ORIGINAL.equals(stream.rawQuality)) {
                String returned = AudioQuality.isKnown(stream.rawQuality)
                        ? AudioQuality.shortLabel(stream.rawQuality) : stream.rawQuality;
                throw new DownloadValidationException(getString(R.string.download_failed_not_original, returned));
            }
            if (!stream.hasContentLength || stream.contentLength <= 0) {
                throw new DownloadValidationException(getString(R.string.download_failed_length_missing));
            }
            long total = stream.contentLength;
            String mime = stream.mime;
            CacheLocation.Availability availability = CacheLocation.inspect(this, currentOwner, item.location);
            if (!availability.writable()) throw new CacheFiles.UnavailableException(availability.reason(this));
            long free = CacheFiles.freeBytes(this, currentOwner, item.location);
            if (free >= 0 && free < total + SPACE_RESERVE_BYTES) {
                throw new CacheFiles.NoSpaceException(getString(R.string.download_failed_space));
            }
            CacheFiles.Writer writer = CacheFiles.openWriter(this, currentOwner, item.location, item.songId, mime,
                    path -> store.updatePartialPath(currentOwner, item.id, path));
            long written = 0;
            try {
                OutputStream output = writer.outputStream();
                byte[] buffer = new byte[32 * 1024];
                long lastNotify = 0;
                int read;
                while (true) {
                    try {
                        read = stream.input.read(buffer);
                    } catch (IOException readFailure) {
                        if (stopping || clearing || Thread.currentThread().isInterrupted()) {
                            throw new InterruptedIOException("cancelled");
                        }
                        if (!isWifiUsable(network) || !network.equals(wifiNetwork)) {
                            throw new WifiLostException();
                        }
                        throw new DownloadValidationException(getString(R.string.download_failed_incomplete));
                    }
                    if (read == -1) break;
                    if (stopping || clearing || Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("cancelled");
                    }
                    if (!isWifiUsable(network) || !network.equals(wifiNetwork)) throw new WifiLostException();
                    output.write(buffer, 0, read);
                    written += read;
                    if (written > total) {
                        throw new DownloadValidationException(getString(R.string.download_failed_incomplete));
                    }
                    long now = SystemClock.uptimeMillis();
                    if (lastNotify == 0 || now - lastNotify >= PROGRESS_INTERVAL_MS) {
                        lastNotify = now;
                        store.updateProgress(item.id, written, total, AudioQuality.ORIGINAL);
                        writer.checkpointPartialIdentity();
                        updateNotification(item, written, total);
                        // 进度只通知 UI 原地更新 RUNNING 行；不触发缓存页全量扫描。
                        DownloadEvents.notifyProgress(item.withProgress(written, total, AudioQuality.ORIGINAL));
                    }
                }
                if (written <= 0 || written != total) {
                    if (!isWifiUsable(network) || !network.equals(wifiNetwork)) throw new WifiLostException();
                    throw new DownloadValidationException(getString(R.string.download_failed_incomplete));
                }
                if (stopping || clearing || Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("cancelled");
                }
                if (!isWifiUsable(network) || !network.equals(wifiNetwork)) throw new WifiLostException();
                String finalPath;
                try {
                    finalPath = writer.commit(written);
                } catch (CacheFiles.UnavailableException | CacheFiles.NoSpaceException storageFailure) {
                    throw storageFailure;
                } catch (IOException failure) {
                    if (isNoSpace(failure)) throw new CacheFiles.NoSpaceException(getString(R.string.download_failed_space));
                    throw failure;
                }
                committed = true;
                active = null;
                if (!store.finishDone(currentOwner, item.id, finalPath, written, mime, AudioQuality.ORIGINAL)) {
                    CacheFiles.deleteOwnedPath(this, currentOwner, item.location, finalPath, false);
                    throw new IOException("无法更新缓存记录。");
                }
                DownloadEvents.notifyChanged();
                final Song song = item.asSong();
                try {
                    pendingAssetTasks.incrementAndGet();
                    assetWorker.execute(() -> {
                        try {
                            if (!stopping && !clearing) OfflineAssets.capture(api, this, owner, song, network);
                        } finally {
                            if (pendingAssetTasks.decrementAndGet() == 0) {
                                main.post(() -> {
                                    if (!stopping && !clearing) finishOrWait(startGeneration, owner);
                                });
                            }
                        }
                    });
                } catch (RuntimeException ignored) {
                    pendingAssetTasks.decrementAndGet();
                    // 歌词/封面是尽力而为，不影响已完成的音频缓存。
                }
            } catch (IOException | RuntimeException failure) {
                if (!committed) writer.discard();
                throw failure;
            }
        } finally {
            active = null;
            opening = null;
        }
    }

    private void updateNotification(CacheEntry item, long bytes, long total) {
        int percent = total > 0 ? (int) Math.max(0, Math.min(100, bytes * 100 / total)) : -1;
        Notification.Builder builder = baseNotification()
                .setContentTitle(getString(R.string.notification_download_title, item.title))
                .setContentText(percent >= 0
                        ? getString(R.string.notification_download_text, percent)
                        : getString(R.string.notification_download_text_unknown));
        if (percent >= 0) builder.setProgress(100, percent, false);
        else builder.setProgress(0, 0, true);
        notifications.notify(NOTICE_ID, builder.build());
    }

    private Notification buildPreparingNotification() {
        return baseNotification()
                .setContentTitle(getString(R.string.notification_download_preparing))
                .setContentText(getString(R.string.notification_download_text_unknown))
                .setProgress(0, 0, true)
                .build();
    }

    private Notification.Builder baseNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentIntent(openApp)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
    }

    // ───────────────────────── 清空、取消与生命周期 ─────────────────────────

    /**
     * 取消当前下载并清空当前账号的缓存；完成后停止服务。
     * 任一记录所在位置当前不可读时拒绝清空，保留索引与文件，避免误删或误清索引。
     */
    int clearAndStop(long expectedOwner) {
        if (expectedOwner != owner || owner <= 0 || clearing || stopping) return CLEAR_BUSY;
        List<CacheEntry> entries;
        try {
            entries = store.entries(owner);
        } catch (RuntimeException failure) {
            return CLEAR_BUSY;
        }
        for (CacheEntry entry : entries) {
            if (!CacheLocation.readable(this, owner, entry.location)) return CLEAR_BLOCKED_UNAVAILABLE;
        }
        final long currentOwner = owner;
        clearing = true;
        pauseRequested = false;
        cancelActive();
        main.post(() -> {
            if (foreground) {
                notifications.notify(NOTICE_ID, baseNotification()
                        .setContentTitle(getString(R.string.notification_download_clearing))
                        .setContentText(getString(R.string.notification_download_text_unknown))
                        .setProgress(0, 0, true).build());
            }
        });
        worker.execute(() -> {
            boolean allOk = true;
            boolean ownershipUnverified = false;
            int failedCount = 0;
            List<CacheEntry> succeeded = new ArrayList<>();
            List<String> legacyRetainedFiles = new ArrayList<>();
            try {
                List<CacheEntry> all = store.entries(currentOwner);
                Map<String, List<CacheEntry>> byLocation = new LinkedHashMap<>();
                for (CacheEntry entry : all) {
                    byLocation.computeIfAbsent(entry.location, key -> new ArrayList<>()).add(entry);
                }
                for (Map.Entry<String, List<CacheEntry>> group : byLocation.entrySet()) {
                    List<CacheEntry> groupEntries = group.getValue();
                    CacheFiles.ClearOutcome outcome = CacheFiles.clearLocationChecked(
                            this, currentOwner, group.getKey(), groupEntries);
                    List<Long> failed = outcome.failed;
                    failedCount += failed.size();
                    ownershipUnverified |= outcome.ownershipUnverified;
                    legacyRetainedFiles.addAll(outcome.legacyRetainedFiles);
                    for (CacheEntry entry : groupEntries) {
                        if (failed.contains(entry.id)) {
                            allOk = false;
                        } else {
                            succeeded.add(entry);
                        }
                    }
                }
                store.deleteIdsIfUnchanged(currentOwner, succeeded);
                List<CacheEntry> remaining = store.entries(currentOwner);
                // 并发刷新可能已先移除同批行；以本账号真实剩余行为准，避免“空列表却报部分失败”。
                if (!remaining.isEmpty()) {
                    allOk = false;
                    failedCount += remaining.size();
                }
                if (allOk) {
                    OfflineAssets.deleteOwner(this, currentOwner);
                } else {
                    OfflineAssets.invalidate();
                    OfflineAssets.cleanupOrphans(this, currentOwner);
                }
            } catch (RuntimeException failure) {
                allOk = false;
                failedCount = Math.max(failedCount, 1);
                OfflineAssets.invalidate();
            } finally {
                DownloadEvents.notifyClearResult(new DownloadEvents.ClearResult(
                        currentOwner, allOk, ownershipUnverified, failedCount, legacyRetainedFiles));
                DownloadEvents.notifyChanged();
                main.post(() -> {
                    clearing = false;
                    // 清空结果事件会先于本回调送达 UI；正常全部清空由 UI 的刷新结果提示“已清空”。
                    releaseWifiWatch();
                    foreground = false;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
            }
        });
        return CLEAR_STARTED;
    }

    private void cancelActive() {
        ApiClient.StreamConnection connection = active;
        if (connection != null) {
            try {
                connection.close();
            } catch (RuntimeException ignored) {
                // 连接已关闭。
            }
        }
        HttpURLConnection openingConnection = opening;
        if (openingConnection != null) {
            try {
                openingConnection.disconnect();
            } catch (RuntimeException ignored) {
                // 连接已断开。
            }
        }
    }

    private PowerManager.WakeLock acquireWakeLock() {
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        if (manager == null) return null;
        PowerManager.WakeLock lock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MusicCloudLite:cache");
        lock.setReferenceCounted(false);
        lock.acquire();
        return lock;
    }

    private void releaseWakeLock() {
        PowerManager.WakeLock lock = wakeLock;
        wakeLock = null;
        if (lock != null) {
            try {
                if (lock.isHeld()) lock.release();
            } catch (RuntimeException ignored) {
                // 已释放。
            }
        }
    }

    private static boolean isNoSpace(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CacheFiles.NoSpaceException) return true;
            String message = cause.getMessage();
            if (message == null) continue;
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("enospc") || lower.contains("no space left") || lower.contains("no space")) return true;
        }
        return false;
    }

    private static boolean isNetworkFailure(Throwable failure) {
        if (failure instanceof DownloadValidationException || failure instanceof CacheFiles.UnavailableException
                || failure instanceof CacheFiles.NoSpaceException) {
            return false;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof ConnectException
                    || cause instanceof SocketTimeoutException || cause instanceof SSLException
                    || cause instanceof SocketException) {
                return true;
            }
        }
        String message = failure.getMessage();
        return failure instanceof IOException && (message == null || !message.matches(".*[\\u4E00-\\u9FFF].*"));
    }

    private static final class WifiLostException extends IOException {
        WifiLostException() {
            super("wifi lost");
        }
    }

    private static final class DownloadValidationException extends IOException {
        DownloadValidationException(String message) {
            super(message);
        }
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        stopping = true;
        cancelActive();
        if (owner > 0) store.requeueRunning(owner);
        releaseWakeLock();
        main.post(() -> {
            releaseWifiWatch();
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        stopping = true;
        cancelActive();
        if (owner > 0 && !clearing) {
            try {
                store.requeueRunning(owner);
            } catch (RuntimeException ignored) {
                // 数据库关闭时由下次启动恢复。
            }
        }
        releaseWakeLock();
        releaseWifiWatch();
        try {
            unregisterReceiver(storageReceiver);
        } catch (RuntimeException ignored) {
            // 未注册或已注销。
        }
        if (instance == this) instance = null;
        main.removeCallbacksAndMessages(null);
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        worker.shutdownNow();
        assetWorker.shutdownNow();
        super.onDestroy();
    }
}
