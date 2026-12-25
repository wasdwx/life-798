package com.water.widget;

import android.app.NotificationManager;
import android.app.Service;
import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.widget.RemoteViews;
import android.widget.Toast;

import com.water.widget.ui.UsageHistoryStore;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 启动饮水设备并监测本次消费流水。
 *
 * 设备需要通过实体按钮完成实际出水；服务端生成新的成功消费流水后，
 * 发送本次消费与预计水量通知。
 */
public class WaterService extends Service {
    public static final String EXTRA_DID = "extra_did";
    public static final String EXTRA_WIDGET_ID = "extra_widget_id";
    private static final String EXTRA_APP_TOKEN = "extra_app_token";
    private static final String EXTRA_UID = "extra_uid";
    private static final String EXTRA_SCORE_TOKEN = "extra_score_token";
    private static final String EXTRA_SCORE_TOKEN_IS_APP = "extra_score_token_is_app";
    private static final String EXTRA_ACCOUNT_KEY = "extra_account_key";

    private static final long BASELINE_TIMEOUT_MILLIS = 4_000L;
    private static final long FIRST_POLL_DELAY_MILLIS = 8_000L;
    private static final long POLL_INTERVAL_MILLIS = 10_000L;
    private static final long FAST_POLL_INTERVAL_MILLIS = 2_000L;
    private static final long FAST_POLL_WINDOW_MILLIS = 60_000L;
    private static final long MAX_MONITOR_MILLIS = 10 * 60_000L;
    /** 设备侧状态轮询：启动后先给设备 4s 离开 99（待机）的缓冲，再每 2s 查一次。 */
    private static final long DEVICE_STATUS_GRACE_MILLIS = 4_000L;
    private static final long DEVICE_STATUS_POLL_MILLIS = 2_000L;
    /** 停止后只再查这一段时间账单；不再长时间占用“同一时刻仅一个会话”的锁。 */
    private static final long SETTLEMENT_WINDOW_MILLIS = 60_000L;
    /**
     * 连续几轮「账单已结算但查不到消费」才判定为未实际接水。
     *
     * 账单和消费流水未必同一秒落库。真机实测账单在会话开始约 13 秒后出现，
     * 1轮给积分抵扣的那条 type=107 留出足够的落库时间，
     * 避免真实接水被误报成「没接水」——那个方向的错误更难受。
     */
    private static final int SESSION_END_CONFIRM_ROUNDS = 1;

    static final String ACTION_STOP_MONITORING = "com.water.widget.STOP_WATER_MONITORING";
    static final String ACTION_STOP_DEVICE = "com.water.widget.STOP_DEVICE";
    static final String EXTRA_RESERVATION_ID = "extra_reservation_id";
    private static final AtomicLong NEXT_RESERVATION_ID = new AtomicLong();
    private static final AtomicLong ACTIVE_RESERVATION_ID = new AtomicLong();
    /** 已停止、仅在做收尾账单查询的会话；它不占用 ACTIVE 锁，因此不会挡住再次启动。 */
    private static final AtomicLong SETTLING_RESERVATION_ID = new AtomicLong();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Session session;
    private long ownedReservationId;
    private int latestStartId;
    private PowerManager.WakeLock wakeLock;
    /** 常驻通知上显示的会话开始时刻。 */
    private long progressStartedAt;

    /**
     * 当前接水会话的状态文字，无会话时为 null。
     *
     * 桌面小部件和本服务在同一个进程，直接读这个字段就能显示实时状态，
     * 不必再引入一套跨进程状态存储。
     */
    private static volatile String activeStatus;

    public static String activeStatus() {
        return activeStatus;
    }

    public enum StartResult {
        STARTED,
        ALREADY_RUNNING,
        FAILED
    }

    /**
     * 同一进程同一时间只允许一个接水监测会话，避免连续点击后把 A 设备的流水归给 B。
     */
    public static StartResult start(Context context, String did, int widgetId) {
        if (did == null || did.trim().isEmpty()) return StartResult.FAILED;
        Account account = AccountStore.getCurrent(context);
        if (account == null || !account.hasAppToken()) return StartResult.FAILED;
        long reservationId = NEXT_RESERVATION_ID.incrementAndGet();
        if (!ACTIVE_RESERVATION_ID.compareAndSet(0L, reservationId)) {
            return StartResult.ALREADY_RUNNING;
        }
        String accountKey = account.phone != null && !account.phone.isEmpty()
                ? account.phone
                : account.uid;
        boolean scoreTokenIsApp = true;
        String scoreToken = account.appToken;
        WaterControl.start(reservationId, accountKey == null ? "" : accountKey, did);
        Intent intent = new Intent(context, WaterService.class)
                .putExtra(EXTRA_DID, did)
                .putExtra(EXTRA_WIDGET_ID, widgetId)
                .putExtra(EXTRA_APP_TOKEN, account.appToken)
                .putExtra(EXTRA_UID, account.uid == null ? "" : account.uid)
                .putExtra(EXTRA_SCORE_TOKEN, scoreToken == null ? "" : scoreToken)
                .putExtra(EXTRA_SCORE_TOKEN_IS_APP, scoreTokenIsApp)
                .putExtra(EXTRA_ACCOUNT_KEY, accountKey == null ? "" : accountKey)
                .putExtra(EXTRA_RESERVATION_ID, reservationId);
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, intent);
            return StartResult.STARTED;
        } catch (RuntimeException error) {
            releaseReservation(reservationId);
            return StartResult.FAILED;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        if (intent == null) {
            releaseReservation(ownedReservationId);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_MONITORING.equals(intent.getAction())) {
            stopMonitoring(intent.getLongExtra(EXTRA_RESERVATION_ID, 0L), startId);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_DEVICE.equals(intent.getAction())) {
            if (session == null) stopSelf(startId);
            else stopDevice(intent.getLongExtra(EXTRA_RESERVATION_ID, 0L));
            return START_NOT_STICKY;
        }
        long reservationId = intent.getLongExtra(EXTRA_RESERVATION_ID, 0L);
        if (
                reservationId <= 0L ||
                ACTIVE_RESERVATION_ID.get() != reservationId
        ) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        ownedReservationId = reservationId;
        if (session != null) {
            if (SETTLING_RESERVATION_ID.get() == session.reservationId) {
                // 旧会话只是在做停止后的账单收尾，已不持有 ACTIVE 锁；
                // 新的启动请求应当接管服务，避免关水后无法再次开水。
                mainHandler.removeCallbacksAndMessages(null);
                SETTLING_RESERVATION_ID.compareAndSet(session.reservationId, 0L);
                session = null;
            } else {
                return START_NOT_STICKY;
            }
        }

        final String did = intent.getStringExtra(EXTRA_DID);
        final int widgetId = intent.getIntExtra(
                EXTRA_WIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
        );
        final String appToken = intent.getStringExtra(EXTRA_APP_TOKEN);
        final String uid = intent.getStringExtra(EXTRA_UID);
        final String scoreToken = intent.getStringExtra(EXTRA_SCORE_TOKEN);
        final boolean scoreTokenIsApp = intent.getBooleanExtra(EXTRA_SCORE_TOKEN_IS_APP, false);
        final String accountKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY);
        AppNotifications.ensureChannels(this);
        progressStartedAt = System.currentTimeMillis();
        startAsForeground("正在准备设备…");
        publishStatus("正在准备…");

        if (
                did == null ||
                did.trim().isEmpty() ||
                appToken == null ||
                appToken.isEmpty()
        ) {
            finishImmediate(
                    "设备启动失败",
                    "请检查设备控制登录信息与当前设备",
                    true,
                    startId
            );
            return START_NOT_STICKY;
        }

        Session started = new Session(
                startId,
                widgetId,
                reservationId,
                did,
                appToken,
                uid,
                scoreToken,
                scoreTokenIsApp,
                accountKey == null ? "" : accountKey
        );
        session = started;
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "water:device-session");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(MAX_MONITOR_MILLIS + BASELINE_TIMEOUT_MILLIS + 60_000L);
        }
        captureBaselines(started);
        return START_NOT_STICKY;
    }

    /**
     * 在真正启动设备前获取现有账单与积分流水 ID。即使旧订单稍后更新状态，
     * 也不会被误认为本次接水；网络较慢时最多等待四秒，不长期阻塞设备使用。
     */
    private void captureBaselines(Session current) {
        mainHandler.postDelayed(
                () -> beginDeviceStart(current),
                BASELINE_TIMEOUT_MILLIS
        );

        if (!current.billToken.isEmpty()) {
            IlifeApi.billListWithToken(current.billToken, (json, err) ->
                    onMain(() -> {
                        if (!isActive(current) || current.baselineFrozen) return;
                        current.billBaseline = WaterBillParser.INSTANCE.recordKeys(json);
                        beginDeviceStart(current);
                    })
            );
        }
        if (!current.scoreToken.isEmpty()) {
            IlifeApi.scoreLstWithToken(current.scoreToken, current.scoreTokenIsApp, (json, err) ->
                    onMain(() -> {
                        if (!isActive(current) || current.baselineFrozen) return;
                        current.scoreBaseline = WaterConsumptionParser.INSTANCE.recordKeys(json);
                        current.scoreBaselineCaptured = json != null && json.optInt("code", -999) == 0;
                    })
            );
        }
        // The score endpoint is auxiliary: a slow request must not hold up device control.
        // Freeze both snapshots at start so a late response cannot exclude this session's usage.
        if (current.billToken.isEmpty()) beginDeviceStart(current);
    }

    /**
     * 启动前按当前账号偏好核对服务端 useScore（默认开启；若用户已明确关闭且已确认则不覆写）。
     * 读写失败不阻断出水，只在期望开启却未生效时提示本次可能不使用积分。
     */
    private void ensureUseScore(Session current, Runnable proceed) {
        final String token = current.billToken;
        final String accountKey = current.accountKey == null ? "" : current.accountKey;
        if (token.isEmpty()) {
            proceed.run();
            return;
        }
        final UseScorePreference.Status pref = UseScorePreference.INSTANCE.read(this, accountKey);
        if (!pref.getEnabled() && pref.getConfirmed()) {
            proceed.run();
            return;
        }
        final boolean desired = pref.getEnabled();
        IlifeApi.readUseScore(token, (beforeJson, beforeErr) -> onMain(() -> {
            if (!isActive(current) || current.settling) return;
            Integer before = UseScoreSync.INSTANCE.evaluateRead(beforeJson);
            if (UseScoreSync.INSTANCE.decide(before, desired)) {
                UseScorePreference.INSTANCE.markEnabled(this, accountKey, desired, true);
                proceed.run();
                return;
            }
            IlifeApi.setUseScore(token, desired, (writeJson, writeErr) -> onMain(() -> {
                if (!isActive(current) || current.settling) return;
                if (!UseScoreSync.INSTANCE.evaluateWrite(writeJson)) {
                    if (desired) notifyWaterProgress("积分偏好写入失败，本次可能不使用积分");
                    proceed.run();
                    return;
                }
                IlifeApi.readUseScore(token, (afterJson, afterErr) -> onMain(() -> {
                    if (!isActive(current) || current.settling) return;
                    Integer after = UseScoreSync.INSTANCE.evaluateRead(afterJson);
                    boolean ok = after != null && after == (desired ? 1 : 0);
                    UseScorePreference.INSTANCE.markEnabled(
                            this,
                            accountKey,
                            ok ? desired : (after != null && after == 1),
                            ok
                    );
                    if (desired && !ok) notifyWaterProgress("积分偏好未生效，本次可能不使用积分");
                    proceed.run();
                }));
            }));
        }));
    }

    private void beginDeviceStart(Session current) {
        if (!isActive(current) || current.baselineFrozen) return;
        current.baselineFrozen = true;
        ensureUseScore(current, () -> WaterApi.startWithToken(current.billToken, current.uid, current.did, status ->
                onMain(() -> {
                    if (!isActive(current)) return;
                    updateWidget(current.widgetId, status);
                    if (!isSuccessStatus(status)) {
                        finishWithResult(
                                current,
                                "设备启动失败",
                                startFailureDetail(status),
                                true
                        );
                        return;
                    }

                    // 服务端流水通常只精确到秒；启动前基线负责排除同秒旧记录。
                    current.monitoringStartedAt =
                            System.currentTimeMillis() / 1_000L * 1_000L;
                    current.monitoringStartedElapsed = SystemClock.elapsedRealtime();
                    WaterControl.setPhase(current.reservationId, WaterControlPhase.RUNNING);
                    notifyWaterProgress("设备已启动，接水结束后将显示本次花费");
                    publishStatus("等待接水…");
                    startDeviceStatusPolling(current);
                    mainHandler.postDelayed(
                            () -> pollConsumption(current),
                            FIRST_POLL_DELAY_MILLIS
                    );
                })
        ));
    }

    /**
     * 进入“已停止、仅查账单”阶段：立刻释放 ACTIVE 锁与 WaterControl，
     * 让 UI 变回「启动」并允许立即再次开水；收尾查询改由 SETTLING 锁维持最多 60s。
     */
    private void beginSettlement(Session current, String progressText) {
        if (!isActive(current) || current.settling) return;
        current.settling = true;
        current.deviceStopped = true;
        current.stopRequested = false;
        current.pollGeneration++;
        mainHandler.removeCallbacksAndMessages(null);
        releaseReservation(current.reservationId);
        SETTLING_RESERVATION_ID.set(current.reservationId);
        current.stopDeadlineElapsed = SystemClock.elapsedRealtime() + SETTLEMENT_WINDOW_MILLIS;
        current.fastPolls = 5;
        notifyWaterProgress(progressText);
        publishStatus(null);
        pollConsumption(current);
    }

    /**
     * 运行中轮询设备侧状态：水机接受 dev/start 后会离开 99（待机）进入 1/30/10/20；
     * 若之后重新回到 99，说明用户在设备本体按了退出，App 同步解锁并查消费。
     */
    private void startDeviceStatusPolling(Session current) {
        mainHandler.postDelayed(() -> pollDeviceStatus(current), DEVICE_STATUS_GRACE_MILLIS);
    }

    private void pollDeviceStatus(Session current) {
        if (!isActive(current) || current.settling || current.stopRequested || isExpired(current)) return;
        IlifeApi.deviceStatus(current.billToken, current.did, (json, err) -> onMain(() -> {
            if (!isActive(current) || current.settling || current.stopRequested || isExpired(current)) return;
            if (json != null && json.optInt("code", 0) == -99) {
                finishWithResult(current, "登录状态已过期", "请重新完成用水登录后再试", true);
                return;
            }
            DeviceStatusSnapshot snapshot = DeviceStatusParser.INSTANCE.parse(json, current.did);
            if (snapshot == null) {
                scheduleDeviceStatusPoll(current);
                return;
            }
            Integer status = snapshot.getStatus();
            if (DeviceStatus.INSTANCE.isAbnormal(status)) {
                finishWithResult(
                        current,
                        "设备状态异常",
                        "设备当前不可用（状态 " + status + "），请检查设备后再试",
                        true
                );
                return;
            }
            if (DeviceStatus.INSTANCE.isInUse(status)) {
                current.sawDeviceInUse = true;
                scheduleDeviceStatusPoll(current);
                return;
            }
            if (DeviceStatus.INSTANCE.isStandby(status) && current.sawDeviceInUse) {
                beginSettlement(current, "设备侧已退出，正在查询本次消费…");
                return;
            }
            scheduleDeviceStatusPoll(current);
        }));
    }

    private void scheduleDeviceStatusPoll(Session current) {
        if (!isActive(current) || current.settling || current.stopRequested || isExpired(current)) return;
        mainHandler.postDelayed(() -> pollDeviceStatus(current), DEVICE_STATUS_POLL_MILLIS);
    }

    private boolean isExpired(Session current) {
        long now = SystemClock.elapsedRealtime();
        if (current.settling) {
            return current.stopDeadlineElapsed > 0L && now >= current.stopDeadlineElapsed;
        }
        return current.monitoringStartedElapsed > 0L
                && now - current.monitoringStartedElapsed >= MAX_MONITOR_MILLIS;
    }

    private void pollConsumption(Session current) {
        if (!isActive(current)) return;
        final int pollGeneration = ++current.pollGeneration;
        if (isExpired(current)) {
            finishWithResult(
                    current,
                    "本次接水提醒已结束",
                    "暂未获取到本次花费，请稍后查看消费记录",
                    false
            );
            return;
        }
        if (!current.billToken.isEmpty()) {
            IlifeApi.billListWithToken(current.billToken, (billJson, billErr) ->
                    onMain(() -> {
                        if (!isPolling(current, pollGeneration)) return;
                        WaterConsumption bill = WaterBillParser.INSTANCE.latestSince(
                                billJson,
                                current.monitoringStartedAt,
                                current.did,
                                current.billBaseline
                        );
                        if (bill != null) {
                            finishBill(current, bill);
                        } else {
                            // 账单已结算但列表上金额为 0：可能是积分抵扣（列表不一定带抵扣字段），
                            // 也可能是启动后压根没接水。先拉账单详情补金额，再看积分流水。
                            String settledId = WaterBillParser.INSTANCE.settledBillIdSince(
                                    billJson,
                                    current.monitoringStartedAt,
                                    current.did,
                                    current.billBaseline
                            );
                            if (settledId == null) {
                                pollScoreConsumption(current, false, pollGeneration);
                            } else if (settledId.isEmpty()) {
                                pollScoreConsumption(current, true, pollGeneration);
                            } else {
                                pollBillDetail(current, settledId, pollGeneration);
                            }
                        }
                    })
            );
        } else {
            pollScoreConsumption(current, false, pollGeneration);
        }
    }

    private void pollBillDetail(Session current, String billId, int pollGeneration) {
        IlifeApi.billViewFullWithToken(current.billToken, billId, (json, err) ->
                onMain(() -> {
                    if (!isPolling(current, pollGeneration)) return;
                    WaterConsumption bill = WaterBillParser.INSTANCE.fromViewFull(
                            json,
                            billId,
                            current.monitoringStartedAt,
                            current.did,
                            true
                    );
                    if (bill != null) {
                        finishBill(current, bill);
                    } else {
                        // A failed/malformed detail response does not prove a zero-cost session.
                        pollScoreConsumption(current, false, pollGeneration);
                    }
                })
        );
    }

    private void finishBill(Session current, WaterConsumption bill) {
        if (bill.getScoreEquivalent() == 0) {
            finishWithResult(current, "设备使用已结束", "本次未产生费用", false);
            return;
        }
        // 台账按账单 id 与积分流水去重，账单合计总是要记。
        if (!current.accountKey.isEmpty()) {
            UsageHistoryStore.INSTANCE.record(this, current.accountKey, bill);
        }
        finishConsumption(current, bill);
    }

    private void pollScoreConsumption(Session current, boolean billSettled, int pollGeneration) {
        if (!isPolling(current, pollGeneration)) return;
        if (current.scoreToken.isEmpty()) {
            settleOrRetry(current, billSettled);
            return;
        }
        IlifeApi.scoreLstWithToken(current.scoreToken, current.scoreTokenIsApp, (json, err) ->
                onMain(() -> {
                    if (!isPolling(current, pollGeneration)) return;
                    if (json != null && json.optInt("code", 0) == -99 && !current.scoreTokenIsApp && !current.billToken.isEmpty()) {
                        IlifeApi.scoreLstWithToken(current.billToken, true, (fallbackJson, fallbackErr) ->
                                onMain(() -> handleScoreConsumption(current, billSettled, pollGeneration, fallbackJson))
                        );
                        return;
                    }
                    handleScoreConsumption(current, billSettled, pollGeneration, json);
                })
        );
    }

    private void handleScoreConsumption(Session current, boolean billSettled, int pollGeneration, org.json.JSONObject json) {
        if (!isPolling(current, pollGeneration)) return;
        WaterConsumption consumption =
                WaterConsumptionParser.INSTANCE.latestSince(
                        json,
                        scoreSinceMillis(current.monitoringStartedAt, current.scoreBaselineCaptured),
                        current.did,
                        current.scoreBaseline
                );
        if (consumption == null) {
            settleOrRetry(current, billSettled);
            return;
        }
        if (!current.accountKey.isEmpty()) {
            UsageHistoryStore.INSTANCE.mergeAndRead(
                    this,
                    current.accountKey,
                    json
            );
        }
        finishConsumption(current, consumption);
    }

    /**
     * 账单已结算、却始终查不到对应消费金额，说明这次启动后大概没有实际接水。
     *
     * 真机数据：启动后立刻物理停止，服务端仍会生成一条 cata=6 / status=3 /
     * payment=0 的账单（钱包 type=91 或支付宝免密 type=21 等）。只看金额的话这条记录会被跳过，监测只能空转到十分钟超时。
     */
    private void settleOrRetry(Session current, boolean billSettled) {
        if (!isActive(current)) return;
        if (!billSettled) {
            current.settledRounds = 0;
            scheduleNextPoll(current);
            return;
        }
        current.settledRounds++;
        if (current.settledRounds >= SESSION_END_CONFIRM_ROUNDS) {
            finishWithResult(
                    current,
                    "接水会话已结束",
                    "未查询到消费记录，可能没有实际接水",
                    false
            );
            return;
        }
        scheduleNextPoll(current);
    }

    private void scheduleNextPoll(Session current) {
        if (!isActive(current)) return;
        long interval = nextPollDelayMillis(
                SystemClock.elapsedRealtime() - current.monitoringStartedElapsed, current.fastPolls);
        if (current.fastPolls > 0) current.fastPolls--;
        mainHandler.postDelayed(
                () -> pollConsumption(current),
                interval
        );
    }

    static long nextPollDelayMillis(long elapsedMillis, int fastPolls) {
        return fastPolls > 0 || elapsedMillis < FAST_POLL_WINDOW_MILLIS
                ? FAST_POLL_INTERVAL_MILLIS : POLL_INTERVAL_MILLIS;
    }

    static long scoreSinceMillis(long startedAt, boolean baselineCaptured) {
        // Without a snapshot, second-resolution records from the start second are ambiguous.
        // Let the bill path resolve those instead of attributing a previous session's points.
        return baselineCaptured ? startedAt : startedAt + 1_000L;
    }

    private void finishConsumption(Session current, WaterConsumption consumption) {
        WaterEstimate estimate = WaterUsageSettings.INSTANCE.read(this);
        String detail = "本次消费 " + consumption.getMoneyText();
        if (estimate.getVisible()) {
            detail += " · 水量约 " + estimate.waterText(consumption.getScoreEquivalent());
        }
        finishWithResult(current, "接水完成", detail, false);
    }

    private void startAsForeground(String text) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                    AppNotifications.WATER_SESSION_ID,
                    progressNotification(text),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            );
        } else {
            startForeground(
                    AppNotifications.WATER_SESSION_ID,
                    progressNotification(text)
            );
        }
    }

    private void notifyWaterProgress(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        try {
            manager.notify(
                    AppNotifications.WATER_SESSION_ID,
                    progressNotification(text)
            );
        } catch (SecurityException ignored) {
            // 用户关闭通知时，前台服务仍可继续；最终结果会回退为 Toast。
        }
    }

    private android.app.Notification progressNotification(String text) {
        // 比监测上限多留一个轮询周期，正常情况下总是服务先收尾。
        return AppNotifications.waterProgress(
                this,
                text,
                ownedReservationId,
                progressStartedAt,
                MAX_MONITOR_MILLIS + FIRST_POLL_DELAY_MILLIS + POLL_INTERVAL_MILLIS,
                session != null && session.monitoringStartedAt > 0 && !session.stopRequested && !session.deviceStopped
        );
    }

    public static boolean stop(Context context, String did) {
        WaterControlSession control = WaterControl.current();
        Account account = AccountStore.getCurrent(context);
        if (control == null || account == null) return false;
        String key = account.phone == null || account.phone.isEmpty() ? account.uid : account.phone;
        if (!control.canStop(key, did)) return false;
        try {
            context.startService(new Intent(context, WaterService.class).setAction(ACTION_STOP_DEVICE)
                    .putExtra(EXTRA_RESERVATION_ID, control.getReservationId()));
            return true;
        } catch (RuntimeException error) {
            return false;
        }
    }

    private void stopDevice(long reservationId) {
        Session current = session;
        if (current == null || !isActive(current) || reservationId != current.reservationId
                || current.monitoringStartedAt == 0 || current.stopRequested || current.deviceStopped) return;
        current.stopRequested = true;
        current.pollGeneration++;
        mainHandler.removeCallbacksAndMessages(null);
        WaterControl.setPhase(reservationId, WaterControlPhase.STOPPING);
        notifyWaterProgress("正在停止设备…");
        // 小部件的按钮动作跟着阶段走，停止期间显示「停止中」而不是还能再点一次停止。
        publishStatus("正在停止设备…");
        IlifeApi.devEndWithToken(current.billToken, current.uid, current.did, (result, error) -> onMain(() -> {
            if (!isActive(current)) return;
            if (error == null) {
                beginSettlement(current, "设备已停止，正在查询本次消费…");
            } else {
                current.stopRequested = false;
                WaterControl.setPhase(reservationId, WaterControlPhase.RUNNING);
                Toast.makeText(this, "停止结果未确认：" + error + "，请检查设备", Toast.LENGTH_LONG).show();
                notifyWaterProgress("停止未确认，继续监测消费");
                publishStatus("等待接水…");
                current.fastPolls = 5;
                scheduleDeviceStatusPoll(current);
                pollConsumption(current);
            }
        }));
    }

    /** 用户点了通知上的「结束提醒」：只停监测，不发结果通知。 */
    private void stopMonitoring(long reservationId, int startId) {
        Session current = session;
        if (current == null) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return;
        }
        if (reservationId != current.reservationId || !isActive(current)) return;
        session = null;
        mainHandler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        releaseReservation(current.reservationId);
        stopForeground(STOP_FOREGROUND_REMOVE);
        publishStatus(null);
        stopSelf();
    }

    private void finishWithResult(
            Session current,
            String title,
            String text,
            boolean recovery
    ) {
        if (!isActive(current)) return;
        session = null;
        mainHandler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        releaseReservation(current.reservationId);
        stopForeground(STOP_FOREGROUND_REMOVE);
        showResult(title, text, recovery);
        // 会话结束，清空实时状态并通知小部件（widget_info 里 updatePeriodMillis=0，系统不会自己刷）
        publishStatus(null);
        stopSelf(latestStartId);
    }

    private void finishImmediate(
            String title,
            String text,
            boolean recovery,
            int startId
    ) {
        session = null;
        mainHandler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        releaseReservation(ownedReservationId);
        stopForeground(STOP_FOREGROUND_REMOVE);
        showResult(title, text, recovery);
        publishStatus(null);
        stopSelf(startId);
    }

    /** 更新接水会话的实时状态并推给桌面小部件。传 null 表示会话已结束。 */
    private void publishStatus(String status) {
        activeStatus = status;
        WidgetSupport.refreshAll(this);
    }


    private void showResult(String title, String text, boolean recovery) {
        boolean posted = false;
        if (AppNotifications.canPost(this, AppNotifications.CHANNEL_WATER_RESULT)) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                try {
                    manager.notify(
                            AppNotifications.WATER_RESULT_ID,
                            AppNotifications.waterResult(this, title, text, recovery)
                    );
                    posted = true;
                } catch (SecurityException ignored) {
                    // Android 13+ 用户拒绝通知权限时使用 Toast 回退。
                }
            }
        }
        // 需要用户处理的失败（如设备登录被拒绝）总是弹 Toast：
        // 用户多半正停留在刚点过启动的主页，只发通知容易被忽略。
        if (recovery || !posted) Toast.makeText(this, title + "：" + text, Toast.LENGTH_LONG).show();
    }

    private void updateWidget(int widgetId, String status) {
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return;
        RemoteViews views = WaterWidgetProvider.buildViews(this, widgetId, status);
        AppWidgetManager.getInstance(this).updateAppWidget(widgetId, views);
    }

    private boolean isActive(Session expected) {
        if (session != expected) return false;
        // 活动会话持有 ACTIVE 锁；停止后的收尾会话持有 SETTLING 锁。
        // 两者都允许异步回调继续跑，但只有 ACTIVE 会挡住新的启动。
        return ACTIVE_RESERVATION_ID.get() == expected.reservationId
                || SETTLING_RESERVATION_ID.get() == expected.reservationId;
    }

    private boolean isPolling(Session expected, int generation) {
        return isActive(expected) && expected.pollGeneration == generation && !expected.stopRequested;
    }

    private static void releaseReservation(long reservationId) {
        if (reservationId > 0L) {
            ACTIVE_RESERVATION_ID.compareAndSet(reservationId, 0L);
            SETTLING_RESERVATION_ID.compareAndSet(reservationId, 0L);
            WaterControl.clear(reservationId);
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void onMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }

    private static boolean isSuccessStatus(String status) {
        return status != null && status.contains("成功") && !status.contains("失败");
    }

    private static String startFailureDetail(String status) {
        if (status != null && status.startsWith("启动失败：")) {
            status = status.substring("启动失败：".length());
        }
        if (status == null || status.isBlank()) {
            return "请返回应用检查设备与登录信息";
        }
        return status;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Session current = session;
        // 只收尾自己那次会话；不是的话直接停服务，不发结果通知。
        if (current != null && isActive(current)) {
            finishWithResult(
                    current,
                    "本次接水提醒已结束",
                    "后台运行已结束，请稍后查看消费记录",
                    false
            );
        } else {
            session = null;
            mainHandler.removeCallbacksAndMessages(null);
            releaseReservation(ownedReservationId);
            stopForeground(STOP_FOREGROUND_REMOVE);
            publishStatus(null);
            stopSelf(startId);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉应用后，本进程随时会被系统杀掉，届时没人再通知
        // launcher 重绘，小部件会永远停在「等待接水…」。这里主动清空。
        // ponytail: 前台服务在原生 Android 上可能撑过任务移除，那种情况下小部件
        // 会提前退回待机；进行中的通知仍是权威来源，会话结束时也会再刷一次。
        publishStatus(null);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        session = null;
        mainHandler.removeCallbacksAndMessages(null);
        releaseWakeLock();
        releaseReservation(ownedReservationId);
        // 服务被系统杀掉时兜底，避免小部件永远停在「等待接水…」
        if (activeStatus != null) publishStatus(null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static final class Session {
        final int startId;
        final int widgetId;
        final long reservationId;
        final String did;
        final String billToken;
        final String uid;
        final String scoreToken;
        final boolean scoreTokenIsApp;
        final String accountKey;
        Set<String> billBaseline = Collections.emptySet();
        Set<String> scoreBaseline = Collections.emptySet();
        boolean baselineFrozen;
        boolean scoreBaselineCaptured;
        long monitoringStartedAt;
        long monitoringStartedElapsed;
        long stopDeadlineElapsed;
        int pollGeneration;
        int fastPolls;
        boolean stopRequested;
        boolean deviceStopped;
        boolean settling;
        boolean sawDeviceInUse;
        /** 连续几轮「账单已结算但查不到消费」，达到阈值即判定为未实际接水。 */
        int settledRounds;

        Session(
                int startId,
                int widgetId,
                long reservationId,
                String did,
                String billToken,
                String uid,
                String scoreToken,
                boolean scoreTokenIsApp,
                String accountKey
        ) {
            this.startId = startId;
            this.widgetId = widgetId;
            this.reservationId = reservationId;
            this.did = did;
            this.billToken = billToken == null ? "" : billToken;
            this.uid = uid == null ? "" : uid;
            this.scoreToken = scoreToken == null ? "" : scoreToken;
            this.scoreTokenIsApp = scoreTokenIsApp;
            this.accountKey = accountKey;
        }
    }
}
