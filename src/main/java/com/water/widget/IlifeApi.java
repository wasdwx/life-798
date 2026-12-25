package com.water.widget;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Random;

/**
 * 服务端 API 封装。
 *
 * 统一请求头：
 *   Content-Type: application/json
 *   ApplicationType: 1,5 或 1,1
 *   Authorization: <token>
 */
public class IlifeApi {
    static final String GATEWAY = BuildConfig.API_GATEWAY;
    static final String CID = BuildConfig.API_CID;
    private static final String SIGN_SALT = BuildConfig.SIGN_SALT;
    private static final String UA = OfficialProtocol.APP_UA;
    /** App 端（ApplicationType 1,1）版本号；服务端按此头判断客户端版本，缺失或不匹配时接水会提示"请升级最新版APP"。 */
    private static final String VERSION_CODE = OfficialProtocol.APP;
    /** 小程序端（ApplicationType 1,5）设备控制接口使用的版本号；与 App 端混用会被服务端判定为版本过旧。 */
    private static final String MINI_VERSION_CODE = OfficialProtocol.MINI_LOGIN;
    private static volatile long appClockOffsetMillis;
    private static final String DEVICE_LOGIN_REJECTED_MESSAGE =
            "设备登录信息未被接受，请检查是否填反或重新完成设备登录";

    public interface ImgCallback {
        void onResult(byte[] bytes, String err);
    }

    public interface JsonCallback {
        void onResult(JSONObject json, String err);
    }

    public interface TextCallback {
        void onResult(String text, String err);
    }

    // ====== 签名 ======

    /**
     * 积分任务签名。
     * 实际算法通过 BuildConfig 注入的参数完成，源码中不含具体实现。
     * 本地构建时需在项目根目录创建 secrets.properties 并填入：
     *   API_GATEWAY=https://example.com/api/v1
     *   SIGN_SALT=your_salt_here
     *   API_CID=your_cid_here
     */
    public static String sign(String adId, String token, String uid) {
        if (SIGN_SALT == null || SIGN_SALT.isEmpty()) {
            return "";
        }
        return Signer.sign(adId, token, uid, SIGN_SALT);
    }

    // ====== 登录流程 ======

    public static String newCaptchaKey() {
        String chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder sb = new StringBuilder();
        Random r = new Random();
        for (int i = 0; i < 10; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }

    public static void captcha(final String s, final ImgCallback cb) {
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                String u = GATEWAY + "/captcha/?s=" + URLEncoder.encode(s, "UTF-8")
                        + "&r=" + System.currentTimeMillis();
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setRequestMethod("GET");
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("VersionCode", VERSION_CODE);
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                InputStream is = c.getInputStream();
                updateAppClockOffset(c.getDate());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
                cb.onResult(out.toByteArray(), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    public static void sendSms(final String phone, final String graphCode, final String s,
                               final JsonCallback cb) {
        sendSms(phone, graphCode, s, false, cb);
    }

    /**
     * 发送短信验证码。
     * 身份必须与随后的登录请求一致：App 端（1,1）用 3.1.11，小程序端（1,5）用 2.0.83，
     * 否则服务端会把两个身份的验证码会话当成不同的客户端。
     */
    public static void sendSms(final String phone, final String graphCode, final String s,
                               final boolean asApp, final JsonCallback cb) {
        JSONObject body = new JSONObject();
        try {
            body.put("un", phone);
            body.put("authCode", graphCode);
            body.put("s", s);
        } catch (Exception ignored) {}
        final String appType = asApp ? "1,1" : "1,5";
        new Thread(() -> {
            try {
                String resp = httpRawApp("POST", GATEWAY + "/acc/login/code",
                        body.toString(), null, appType);
                cb.onResult(new JSONObject(resp), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    public static void login(final String phone, final String smsCode, final JsonCallback cb) {
        login(phone, smsCode, false, cb);
    }

    /**
     * 登录。
     * @param asApp true=用 App 通道登录（ApplicationType=1,1，3.1.11 OctSignature 签名）
     *              false=用小程序通道登录（ApplicationType=1,5，保留供协议对照）
     */
    public static void login(final String phone, final String smsCode,
                             final boolean asApp, final JsonCallback cb) {
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("authCode", smsCode);
                body.put("un", phone);
                String url = GATEWAY + "/acc/login";
                if (asApp) {
                    long serverTime = System.currentTimeMillis() + appClockOffsetMillis;
                    url += "?sign=" + enc(ProtocolSign.login(phone, smsCode, serverTime));
                } else {
                    body.put("openCode", "");
                    body.put("cid", CID);
                }
                final String appType = asApp ? "1,1" : "1,5";
                final String versionCode = asApp ? OfficialProtocol.APP : OfficialProtocol.MINI_LOGIN;
                String resp = httpRawApp("POST", url, body.toString(), null, appType, versionCode);
                cb.onResult(new JSONObject(resp), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    // ====== 账户信息 ======

    /** 取账户信息，含 uid（id 字段）。用于补全 Account.uid。 */
    public static void viewInfo(Context ctx, final JsonCallback cb) {
        get(ctx, "/acc/view-info", cb);
    }

    // ====== 积分任务 ======

    public static void missionLst(Context ctx, final JsonCallback cb) {
        get(ctx, "/acc/score/mission-lst", cb);
    }

    /** 用指定 token 获取任务列表（用于双平台合并）。 */
    public static void missionLstWithToken(final String token, final JsonCallback cb) {
        missionLstWithToken(token, TaskPlatform.MAIN, cb);
    }

    public static void missionLstWithToken(final String token, final TaskPlatform platform, final JsonCallback cb) {
        new Thread(() -> {
            try {
                String body = httpRawApp("GET", GATEWAY + "/acc/score/mission-lst", null, token,
                        TaskProtocol.appType(platform), TaskProtocol.version(platform));
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /** 获取积分明细（用于校验任务是否已完成）。 */
    public static void scoreLst(final Context ctx, final JsonCallback cb) {
        get(ctx, "/acc/score/score-lst?page=0&size=200&hasCount=1", cb);
    }

    /** 用指定 token 获取账户信息（uid/eid/手机号），默认走 App 通道。 */
    public static void viewInfoWithToken(final String token, final JsonCallback cb) {
        viewInfoWithToken(token, "1,1", OfficialProtocol.APP, cb);
    }

    /**
     * 用指定 token + 指定客户端身份获取账户信息。
     * 供登录态检查（账户页 checkLogins）使用：检查必须使用与失败请求相同的身份头，
     * 否则"身份不一致"本身就会导致检查失败，把误判坐实。
     */
    public static void viewInfoWithToken(final String token, final String appType,
                                         final String versionCode, final JsonCallback cb) {
        new Thread(() -> {
            try {
                String body = httpRawApp("GET", GATEWAY + "/acc/view-info", null, token, appType, versionCode);
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /**
     * 只读检查一条登录信息当前是否仍然有效。
     *
     * 只打 /acc/view-info（与失败请求使用同一身份头），不轮换、不写入、不删除本地登录信息，
     * 因此可以在账户页放心地批量调用。
     *
     * 注意：这里刻意不复用上游的 /acc/stat 签名链路——那需要独立的时间桶签名盐值，
     * 而当前只用只读账户信息做「是否还能读到自己的账户」这一层判定，足够区分
     * 「登录真的失效」与「网关 401 / 签名跨桶 / 服务端抖动」这类误判。
     */
    public static void checkLoginStatus(final String token, final String appType,
                                       final String versionCode, final JsonCallback cb) {
        if (token == null || token.isEmpty()) {
            cb.onResult(null, "登录信息为空");
            return;
        }
        viewInfoWithToken(token, appType, versionCode, cb);
    }

    /**
     * 只读探测一条手动导入的登录信息。
     * 同时检查两种请求头下的账户信息、任务目录和设备首页，供本地判断登录平台。
     */
    public static void probeToken(final String token, final JsonCallback cb) {
        new Thread(() -> {
            JSONObject result = new JSONObject();
            String firstError = null;
            String[][] requests = new String[][] {
                    {"viewMain", "/acc/view-info", "1,5"},
                    {"viewApp", "/acc/view-info", "1,1"},
                    {"missionMain", "/acc/score/mission-lst", "1,5"},
                    {"masterApp", "/ui/app/master", "1,1"}
            };
            for (String[] request : requests) {
                try {
                    String body = httpRawApp("GET", GATEWAY + request[1], null, token, request[2]);
                    result.put(request[0], new JSONObject(body));
                } catch (Exception e) {
                    if (firstError == null) firstError = e.getMessage();
                }
            }
            cb.onResult(result, firstError);
        }).start();
    }

    /** 用指定 token 获取积分明细。未说明通道时保持小程序请求头。 */
    public static void scoreLstWithToken(final String token, final JsonCallback cb) {
        scoreLstWithToken(token, false, cb);
    }

    /** useApp 为 true 时跟随 App 通道，避免把 App token 固定发成 1,5。 */
    public static void scoreLstWithToken(final String token, final boolean useApp, final JsonCallback cb) {
        new Thread(() -> {
            try {
                String body = httpRawApp(
                        "GET",
                        GATEWAY + "/acc/score/score-lst?page=0&size=200&hasCount=1",
                        null,
                        token,
                        useApp ? "1,1" : "1,5",
                        useApp ? OfficialProtocol.APP : OfficialProtocol.MINI_TASK
                );
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /** 用设备控制登录信息获取最近账单；cata=6 为饮水消费（含钱包 91、支付宝免密 21 等渠道）。 */
    public static void billListWithToken(final String token, final JsonCallback cb) {
        billListWithToken(token, 0, cb);
    }

    /**
     * 分页读取账单；page 从 0 开始，每页 20 条。
     *
     * 分页只影响「取第几页」，不影响「哪一页算最新」：调用方第一次翻页必须从 page=0 开始，
     * 否则会跳过最近的记录。
     */
    public static void billListWithToken(final String token, final int page, final JsonCallback cb) {
        final int safePage = Math.max(0, page);
        new Thread(() -> {
            try {
                String body = httpRawApp(
                        "GET",
                        GATEWAY + "/bill/lst-owner?page=" + safePage + "&size=20",
                        null,
                        token,
                        "1,1"
                );
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /** 使用设备控制登录信息获取账户钱包。 */
    public static void walletOwnerWithToken(final String appToken, final JsonCallback cb) {
        requestApp("GET", "/acc/wallet/owner", null, appToken, cb);
    }

    /** 使用设备登录信息读取可用积分。 */
    public static void accountScoreWithToken(final String appToken, final JsonCallback cb) {
        requestApp("GET", "/acc/score/acc-score", null, appToken, cb);
    }

    /** 兑换仅提交一次；网络结果不明确时由调用方核验，不自动重试。 */
    public static void exchangeScoreWithToken(final String appToken, final String endpointId,
                                              final int score, final JsonCallback cb) {
        requestApp("POST", "/acc/score/score-use",
                ScoreExchangeParser.INSTANCE.requestBody(endpointId, score), appToken, cb);
    }

    public static void billViewFullWithToken(final String appToken, final String billId,
                                             final JsonCallback cb) {
        requestApp("GET", "/bill/view-full?id=" + enc(billId), null, appToken, cb);
    }

    /** 获取指定钱包端点的充值产品。 */
    public static void rechargeProductsWithToken(final String appToken,
                                                 final String endpointId,
                                                 final JsonCallback cb) {
        String path = "/prd/lst?eid=" + enc(endpointId)
                + "&type=1&status=1&all=false&did=&page=0&size=100&hasCount=false";
        requestApp("GET", path, null, appToken, cb);
    }

    /** 为指定钱包和充值产品创建订单。 */
    public static void createRechargeOrderWithToken(final String appToken,
                                                    final String endpointId,
                                                    final String ownerId,
                                                    final String productId,
                                                    final JsonCallback cb) {
        requestApp(
                "POST",
                "/bill/save",
                rechargeOrderBody(endpointId, ownerId, productId),
                appToken,
                cb
        );
    }

    /** 获取支付宝 SDK 所需的支付字符串。 */
    public static void prepayAlipayWithToken(final String appToken,
                                             final String orderId,
                                             final JsonCallback cb) {
        requestApp("GET", "/trans/prepay/21?id=" + enc(orderId), null, appToken, cb);
    }

    static JSONObject rechargeOrderBody(String endpointId, String ownerId, String productId) {
        try {
            return new JSONObject()
                    .put("cata", 1)
                    .put("contact", new JSONObject().put("id", ownerId))
                    .put("ep", new JSONObject().put("id", endpointId))
                    .put("note", "钱包充值")
                    .put("owner", new JSONObject().put("id", ownerId))
                    .put("prds", new org.json.JSONArray().put(
                            new JSONObject().put("id", productId).put("count", 1)
                    ));
        } catch (JSONException e) {
            throw new IllegalStateException("无法创建充值订单请求", e);
        }
    }

    /** 用指定 token 执行积分任务（用于双平台合并）。 */
    public static void scoreSendWithToken(final String token, final String uid,
                                          final String adId, final int score,
                                          final TaskPlatform platform, final JsonCallback cb) {
        new Thread(() -> {
            try {
                boolean app = platform == TaskPlatform.APP;
                String effectiveUid = ensureUidAndClock(token, uid, app);
                String resp = sendScore(token, effectiveUid, adId,
                        TaskProtocol.missionBody(adId, score, platform), platform);
                cb.onResult(new JSONObject(resp), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /** 每日签到。weekDay: 1=周一...7=周日, signAdId: 签到adId(通常为"DAILY_CHECK_IN")。 */
    public static void scoreSendSignIn(final String token, final String uid,
                                       final int weekDay, final String signAdId,
                                       final int baseScore, final TaskPlatform platform,
                                       final JsonCallback cb) {
        new Thread(() -> {
            try {
                boolean app = platform == TaskPlatform.APP;
                String effectiveUid = ensureUidAndClock(token, uid, app);
                String resp = sendScore(token, effectiveUid, signAdId,
                        TaskProtocol.signInBody(signAdId, weekDay, baseScore, platform), platform);
                cb.onResult(new JSONObject(resp), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static String sendScore(String token, String uid, String adId, JSONObject body,
                                    TaskPlatform platform) throws Exception {
        boolean app = platform == TaskPlatform.APP;
        if (uid == null || uid.length() < 8) {
            throw new IllegalStateException("无法获取账户 UID，请重新登录");
        }
        final String signature;
        if (app) {
            signature = ProtocolSign.score(adId, token, uid,
                    System.currentTimeMillis() + appClockOffsetMillis);
        } else {
            String salt = BuildConfig.MINI_SIGN_SALT;
            if (salt.isEmpty()) throw new IllegalStateException("未配置 MINI_SIGN_SALT");
            signature = Signer.signAt(adId, token, uid, salt, System.currentTimeMillis());
        }
        if (signature.isEmpty()) throw new IllegalStateException("任务签名生成失败");
        return httpRawApp("POST", GATEWAY + "/acc/score/score-send?sign=" + enc(signature) + (app ? "&s=1" : ""),
                body.toString(), token, TaskProtocol.appType(platform), TaskProtocol.version(platform));
    }

    /** 补全 uid，并在 App 通道尚未校准过服务端时钟时顺手完成校准。 */
    private static String ensureUidAndClock(String token, String uid, boolean useApp) {
        String effectiveUid = uid == null ? "" : uid;
        if (effectiveUid.length() >= 8 && (!useApp || appClockOffsetMillis != 0L)) {
            return effectiveUid;
        }
        String fetched = fetchUidSync(token, useApp);
        return effectiveUid.length() >= 8 ? effectiveUid : fetched;
    }

    /** 同步获取 uid（从 view-info）。 */
    private static String fetchUidSync(String token, boolean useApp) {
        try {
            String resp = useApp
                    ? httpRawApp("GET", GATEWAY + "/acc/view-info", null, token, "1,1", OfficialProtocol.APP)
                    : httpRaw("GET", GATEWAY + "/acc/view-info", null, token);
            JSONObject json = new JSONObject(resp);
            if (json.optInt("code", -999) == 0) {
                JSONObject data = json.optJSONObject("data");
                if (data != null) return data.optString("id", "");
            }
        } catch (Exception ignored) {}
        return "";
    }

    // ====== 设备与账号偏好 ======

    public static void master(Context ctx, final JsonCallback cb) {
        Account acc = AccountStore.getCurrent(ctx);
        boolean useApp = acc != null && acc.hasAppToken();
        String token = acc == null ? "" : (useApp ? acc.appToken : acc.token);
        masterWithToken(token, useApp, cb);
    }

    public static void masterWithToken(final String token, final boolean useApp, final JsonCallback cb) {
        String appType = useApp ? "1,1" : "1,5";
        new Thread(() -> {
            try {
                String body = httpRawApp("GET", GATEWAY + "/ui/app/master", null, token, appType);
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /**
     * 设置服务端账号的「使用积分」偏好（POST /acc/upt {useScore:0|1}）。
     * 服务端在结算时据此决定是否优先抵扣积分，与 dev/start 的 ptype 无关。
     */
    public static void setUseScore(final String appToken, final boolean enabled, final JsonCallback cb) {
        new Thread(() -> {
            if (appToken == null || appToken.isEmpty()) {
                cb.onResult(null, "需要用水登录信息，请先完成用水登录");
                return;
            }
            try {
                JSONObject body = new JSONObject();
                body.put("useScore", enabled ? 1 : 0);
                String response = httpRawApp("POST", GATEWAY + "/acc/upt", body.toString(),
                        appToken, "1,1", OfficialProtocol.APP);
                cb.onResult(new JSONObject(response), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /** 读取服务端账号主数据（原始 master 响应），供 UseScoreSync 解析 data.account.useScore。 */
    public static void readUseScore(final String appToken, final JsonCallback cb) {
        masterWithToken(appToken, true, cb);
    }

    public static void devStart(Context ctx, final String did, final TextCallback cb) {
        Account acc = AccountStore.getCurrent(ctx);
        if (acc == null || (!acc.hasToken() && !acc.hasAppToken())) {
            cb.onResult(null, "未登录");
            return;
        }
        if (!acc.hasAppToken()) {
            cb.onResult(null, "需要设备控制登录信息，请先在账户中添加");
            return;
        }
        devStartWithToken(acc.appToken, acc.uid, did, cb);
    }

    /**
     * 使用调用时冻结的设备控制 Token 启动设备，避免异步请求期间切换当前账户后串用凭据。
     */
    public static void devStartWithToken(
            final String appToken,
            final String did,
            final TextCallback cb
    ) {
        devStartWithToken(appToken, "", did, cb);
    }

    /** uid 为空时先读取账号信息，再用校准后的服务端时间签名。 */
    public static void devStartWithToken(
            final String appToken,
            final String uid,
            final String did,
            final TextCallback cb
    ) {
        new Thread(() -> {
            if (appToken == null || appToken.isEmpty()) {
                cb.onResult(null, "需要设备控制登录信息，请先在账户中添加");
                return;
            }
            try {
                JSONObject json = executeDeviceCommand(appToken, uid, did, true);
                deliverDevStartResult(json, cb);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static void deliverDevStartResult(JSONObject json, TextCallback cb) {
        int code = json.optInt("code", -999);
        String msg = json.optString("msg", "");
        if (code == 0) {
            cb.onResult("成功 ✓", null);
        } else if (code == -99) {
            cb.onResult(null, "TOKEN_EXPIRED");
        } else if (code == -21) {
            cb.onResult(null, DEVICE_LOGIN_REJECTED_MESSAGE);
        } else if (code == -88) {
            cb.onResult(null, "未签约代扣协议，请在服务端完成签约后再使用");
        } else if (code == -87) {
            cb.onResult(null, "签约已过期，请重新签约");
        } else if (code == -52) {
            cb.onResult(null, "账户欠费，请充值后使用");
        } else if (code == -20) {
            cb.onResult(null, "未绑定一卡通账号，请先完成账户绑定");
        } else if (code == -19) {
            cb.onResult(null, "设备准备中，请稍后");
        } else if (code == -82) {
            cb.onResult(null, "需要支付");
        } else {
            cb.onResult(null, msg.isEmpty() ? "code=" + code : msg);
        }
    }

    /** 结束出水。 */
    public static void devEnd(Context ctx, final String did, final TextCallback cb) {
        Account acc = AccountStore.getCurrent(ctx);
        if (acc == null || !acc.hasAppToken()) {
            cb.onResult(null, "请先完成设备登录");
            return;
        }
        devEndWithToken(acc.appToken, acc.uid, did, cb);
    }

    /** Only the service's frozen session token may stop that device. Never retry a control request. */
    public static void devEndWithToken(final String appToken, final String did, final TextCallback cb) {
        devEndWithToken(appToken, "", did, cb);
    }

    public static void devEndWithToken(final String appToken, final String uid, final String did, final TextCallback cb) {
        new Thread(() -> {
            if (appToken == null || appToken.isEmpty()) {
                cb.onResult(null, "需要设备控制登录信息，请先在账户中添加");
                return;
            }
            try {
                JSONObject json = executeDeviceCommand(appToken, uid, did, false);
                if (json.optInt("code", -999) == 0) {
                    cb.onResult("设备已停止", null);
                } else {
                    cb.onResult(null, TaskProtocol.INSTANCE.failure(json, null, appToken));
                }
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static JSONObject executeDeviceCommand(String token, String uid, String did, boolean start)
            throws Exception {
        String effectiveUid = uid == null ? "" : uid;
        if (effectiveUid.length() < 8 || appClockOffsetMillis == 0L) {
            JSONObject info = new JSONObject(httpRawApp("GET", GATEWAY + "/acc/view-info",
                    null, token, "1,1", OfficialProtocol.APP));
            if (info.optInt("code", -999) != 0) {
                return info;
            }
            if (effectiveUid.length() < 8) {
                JSONObject data = info.optJSONObject("data");
                effectiveUid = data != null ? data.optString("id", "") : "";
            }
        }
        if (effectiveUid.length() < 8) {
            throw new java.io.IOException("无法签名：缺少账号标识，请重新完成用水登录");
        }
        java.util.LinkedHashMap<String, String> query = new java.util.LinkedHashMap<>();
        query.put("did", did);
        if (start) {
            query.put("upgrade", "true");
            query.put("ptype", "91");
            query.put("rcp", "false");
            query.put("cnt", "1");
        } else {
            query.put("rcp", "false");
        }
        long serverTime = System.currentTimeMillis() + appClockOffsetMillis;
        String endpoint = start ? ProtocolSign.START : ProtocolSign.END;
        String sign = ProtocolSign.device(query, token, effectiveUid, endpoint, serverTime);
        if (sign == null) {
            throw new java.io.IOException("无法签名：缺少服务端时间或登录信息");
        }
        StringBuilder url = new StringBuilder(GATEWAY).append(start ? "/dev/start" : "/dev/end").append('?');
        boolean first = true;
        for (java.util.Map.Entry<String, String> entry : query.entrySet()) {
            if (!first) url.append('&');
            first = false;
            url.append(entry.getKey()).append('=').append(enc(entry.getValue()));
        }
        url.append("&sign=").append(enc(sign));
        return new JSONObject(httpRawApp("GET", url.toString(), null, token, "1,1", OfficialProtocol.APP));
    }

    /**
     * 查询设备实时状态（App 通道）。用于在运行中确认设备侧退出/待机。
     * GET /ui/app/dev/status?did=&more=false
     */
    public static void deviceStatus(final String appToken, final String did, final JsonCallback cb) {
        new Thread(() -> {
            if (appToken == null || appToken.isEmpty()) {
                cb.onResult(null, "需要设备控制登录信息，请先在账户中添加");
                return;
            }
            try {
                String url = GATEWAY + "/ui/app/dev/status?did=" + enc(did) + "&more=false";
                String body = httpRawApp("GET", url, null, appToken, "1,1", OfficialProtocol.APP);
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /**
     * 按设备编号查询设备详情（读取官方设备名称、所属单位与位置等），走 App 通道且无需签名。
     */
    public static void deviceDetailWithToken(final String appToken, final String did,
                                             final JsonCallback cb) {
        new Thread(() -> {
            if (appToken == null || appToken.isEmpty()) {
                cb.onResult(null, "未登录");
                return;
            }
            if (did == null || did.trim().isEmpty()) {
                cb.onResult(null, "设备编号为空");
                return;
            }
            try {
                String url = GATEWAY + "/ui/app/dev/home/1?did=" + enc(did.trim()) + "&apply=6";
                String body = httpRawApp("GET", url, null, appToken, "1,1", OfficialProtocol.APP);
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    /**
     * 收藏设备到官方云端常用列表（remove=0）。acc 由调用方在发起时冻结。
     */
    public static void addFavoriteDevice(final Account acc, final String did,
                                         final TextCallback cb) {
        setFavoriteDevice(acc, did, false, cb);
    }

    /**
     * 取消账户收藏设备（remove=1）。acc 由调用方在发起时冻结，
     * 避免请求期间切换账户后拿别的账户的凭据去取消收藏。
     */
    public static void removeFavoriteDevice(final Account acc, final String did,
                                            final TextCallback cb) {
        setFavoriteDevice(acc, did, true, cb);
    }

    private static void setFavoriteDevice(final Account acc, final String did,
                                          final boolean remove, final TextCallback cb) {
        new Thread(() -> {
            if (acc == null || !acc.hasAppToken()) {
                cb.onResult(null, "未登录");
                return;
            }
            if (did == null || did.trim().isEmpty()) {
                cb.onResult(null, "设备编号为空");
                return;
            }
            String url = GATEWAY + "/dev/favo?did=" + enc(did.trim()) + "&remove=" + (remove ? "1" : "0");
            try {
                JSONObject json = new JSONObject(
                        httpRawApp("GET", url, null, acc.appToken, "1,1", OfficialProtocol.APP)
                );
                int code = json.optInt("code", -999);
                if (code == 0) {
                    cb.onResult(remove ? "已移除" : "已同步收藏", null);
                } else if (code == -99) {
                    cb.onResult(null, "TOKEN_EXPIRED");
                } else {
                    String msg = json.optString("msg", "");
                    cb.onResult(null, msg.isEmpty() ? "code=" + code : msg);
                }
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    // ====== 通用请求 ======

    private static void get(Context ctx, final String path, final JsonCallback cb) {
        new Thread(() -> {
            Account acc = AccountStore.getCurrent(ctx);
            String token = acc != null ? acc.token : "";
            try {
                String body = httpRaw("GET", GATEWAY + path, null, token);
                cb.onResult(new JSONObject(body), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static void post(final String path, final JSONObject body, final String token,
                             final JsonCallback cb) {
        new Thread(() -> {
            try {
                String resp = httpRaw("POST", GATEWAY + path,
                        body != null ? body.toString() : null, token);
                cb.onResult(new JSONObject(resp), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static void requestApp(final String method, final String path,
                                   final JSONObject body, final String appToken,
                                   final JsonCallback cb) {
        new Thread(() -> {
            try {
                String response = httpRawApp(
                        method,
                        GATEWAY + path,
                        body != null ? body.toString() : null,
                        appToken,
                        "1,1"
                );
                cb.onResult(new JSONObject(response), null);
            } catch (Exception e) {
                cb.onResult(null, e.getMessage());
            }
        }).start();
    }

    private static String httpRaw(String method, String urlStr, String body, String token)
            throws Exception {
        return httpRawApp(method, urlStr, body, token, "1,5");
    }

    /** 同 httpRaw，但可指定 ApplicationType；版本号必须与该身份匹配，否则接水/停水会被提示升级。 */
    private static String httpRawApp(String method, String urlStr, String body,
                                     String token, String appType) throws Exception {
        return httpRawApp(method, urlStr, body, token, appType,
                "1,1".equals(appType) ? VERSION_CODE : MINI_VERSION_CODE);
    }

    /** 幂等 GET 的重试退避（毫秒）。写操作与设备控制一律不重试。 */
    private static final long[] RETRY_DELAYS_MS = {3000L, 8000L, 20000L};

    private static String httpRawApp(String method, String urlStr, String body,
                                     String token, String appType, String versionCode)
            throws Exception {
        final int maxAttempts = isRetryable(method, urlStr) ? RETRY_DELAYS_MS.length + 1 : 1;
        Exception last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (attempt > 0) {
                long delay = RETRY_DELAYS_MS[attempt - 1];
                try {
                    DiagLog.INSTANCE.warn("RETRY " + attempt + "/" + (maxAttempts - 1)
                            + " in " + delay + "ms " + method + " "
                            + AuthRedactor.INSTANCE.maskUrl(urlStr));
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("请求被中断");
                }
            }
            try {
                return httpRawAppOnce(method, urlStr, body, token, appType, versionCode);
            } catch (Exception ex) {
                last = ex;
                if (!isRetryableError(ex)) throw ex;
            }
        }
        throw last != null ? last : new java.io.IOException("请求失败");
    }

    /** 只重试幂等 GET；/dev/ 是设备控制（GET 但有副作用），绝不重试。 */
    private static boolean isRetryable(String method, String url) {
        if (!"GET".equalsIgnoreCase(method)) return false;
        return url == null || !url.contains("/dev/");
    }

    /** 只重试连接层失败；HTTP 4xx/5xx 是服务端明确应答，不重试。 */
    private static boolean isRetryableError(Exception ex) {
        if (ex instanceof HttpStatusException) return false;
        return ex instanceof java.io.IOException;
    }

    /** HTTP 状态错误：服务端有明确应答，与连接层异常区分，避免被误重试。 */
    static final class HttpStatusException extends java.io.IOException {
        final int status;

        HttpStatusException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** 单次尝试，不含重试。 */
    private static String httpRawAppOnce(String method, String urlStr, String body,
                                         String token, String appType, String versionCode)
            throws Exception {
        // 登录态诊断（是否落盘由 DiagLog 开关决定）；记录失败绝不影响主流程。
        final long diagStartedAt = System.currentTimeMillis();
        final boolean[] diagRecorded = new boolean[1];
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "1,5".equals(appType) && OfficialProtocol.MINI_TASK.equals(versionCode)
                    ? "WaterWidget/" + BuildConfig.VERSION_NAME + " (Android)" : UA);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("ApplicationType", appType);
            c.setRequestProperty("VersionCode", versionCode);
            c.setRequestProperty("Accept-Language", "zh-Hans-CN;q=1");
            if (token != null && !token.isEmpty()) {
                c.setRequestProperty("Authorization", token);
            }
            if (body != null) {
                c.setDoOutput(true);
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.flush();
                os.close();
            }
            int http = c.getResponseCode();
            if ("1,1".equals(appType) && OfficialProtocol.APP.equals(versionCode)) {
                updateAppClockOffset(c.getDate());
            }
            if (http == 401) {
                String expired = new JSONObject().put("code", -99).put("msg", "登录已过期（HTTP 401）").toString();
                recordDiagnostics(method, urlStr, appType, versionCode, body, http, expired, diagStartedAt);
                diagRecorded[0] = true;
                return expired;
            }
            InputStream stream = http >= 400 ? c.getErrorStream() : c.getInputStream();
            if (stream == null) throw new HttpStatusException(http, "HTTP " + http + "，响应为空");
            BufferedReader rd = new BufferedReader(new InputStreamReader(
                    stream, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = rd.readLine()) != null) sb.append(line);
            rd.close();
            String response = sb.toString();
            recordDiagnostics(method, urlStr, appType, versionCode, body, http, response, diagStartedAt);
            diagRecorded[0] = true;
            if (http >= 400) {
                try { new JSONObject(response); }
                catch (JSONException ex) { throw new HttpStatusException(http, "HTTP " + http + "，服务端响应异常"); }
            }
            return response;
        } catch (Exception ex) {
            if (!diagRecorded[0]) {
                recordDiagnostics(method, urlStr, appType, versionCode, body, -1,
                        "EXCEPTION " + ex.getClass().getSimpleName() + ": " + ex.getMessage(), diagStartedAt);
            }
            throw ex;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 记录一次 HTTP 往返（是否落盘由 DiagLog 的开关决定：正式版默认关闭、debug 默认开启）。
     * 敏感字段（手机号/短信码/token/uid 等）在 AuthRedactor 内部统一脱敏，绝不落原文。
     */
    private static void recordDiagnostics(String method, String url, String appType, String versionCode,
                                          String requestBody, int http, String response, long startedAt) {
        try {
            DiagLog.INSTANCE.record(method, url, appType, versionCode,
                    requestBody, http, response, startedAt);
        } catch (Throwable ignored) {
        }
    }

    private static void updateAppClockOffset(long serverDateMillis) {
        if (serverDateMillis <= 0L) return;
        long offset = serverDateMillis - System.currentTimeMillis();
        // Reject implausible intermediaries' dates instead of poisoning every subsequent signature.
        if (Math.abs(offset) <= 24 * 60 * 60_000L) appClockOffsetMillis = offset;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
