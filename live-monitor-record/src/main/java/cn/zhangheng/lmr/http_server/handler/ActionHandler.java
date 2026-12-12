package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.browser.cookie.CookieFileCatalog;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.douyin.browser.DouYinUrlParse;
import cn.zhangheng.record.activation.TrialState;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.http_server.annotation.OperationLog;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RateLimit;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.http_server.util.HandlerUtils;
import cn.zhangheng.record.http_server.util.IpBlacklist;
import cn.zhangheng.record.http_server.util.JWTUtil;
import cn.zhangheng.record.http_server.util.TokenRegistry;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.service.RoomMonitor;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.enums.MonitorStatus;
import cn.zhangheng.record.record.Recorder;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.Main;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.lmr.bean.RoomJson;
import cn.zhangheng.lmr.http_server.util.AuthChallenge;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.http_server.util.RateLimitResolvers;
import cn.zhangheng.lmr.service.CpolarToolStarter;
import com.sun.net.httpserver.HttpExchange;
import com.zhangheng.bean.Message;
import com.zhangheng.util.ThrowableUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.zhangheng.record.http_server.util.HandlerUtils.parseRequestBodyStr;
import static cn.zhangheng.lmr.http_server.util.CheckUtils.*;


/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/09/27 星期六 21:22
 * @version: 1.0
 * @description:
 */
public class ActionHandler extends AnnotationHandler {

    private static final Logger log = LoggerFactory.getLogger(ActionHandler.class);

    /** 抖音直播间地址，捕获其中的数字房间号 */
    private static final Pattern DOUYIN_LIVE_URL_PATTERN = Pattern.compile("live\\.douyin\\.com/(\\d{5,20})");
    /** 纯数字房间号 */
    private static final Pattern ROOM_ID_PATTERN = Pattern.compile("^\\d{5,20}$");

    /**
     * 房间级锁：同一个房间的启停/录制/刷新/设置串行，不同房间之间互不阻塞。
     * 锁数量与房间数一致，不做回收（回收会让并发线程拿到不同锁）。
     */
    private static final ConcurrentHashMap<String, Object> KEY_LOCKS = new ConcurrentHashMap<>();

    private static Object lockOf(String key) {
        return KEY_LOCKS.computeIfAbsent(key == null ? "" : key, k -> new Object());
    }

    public ActionHandler(String prefix) {
        // 鉴权/限流规则交给项目自己的实现，路由框架不关心具体怎么验、怎么读配置
        super(prefix, AuthResolvers.defaults(), RateLimitResolvers.defaults());
    }

    // ======================= 接口定义（路径/鉴权/限流由注解声明） =======================

    /**
     * 换秘钥令牌前的「挑战码」：一次性 nonce，前端拿它算 HMAC，秘钥本身不上传。
     * 接口必须公开，否则会死循环。限流与 /auth 共用同一阈值。
     */
    @Endpoint(value = "/challenge", auth = AuthPolicy.PUBLIC)
    @RateLimit(configKey = "server.api.secretTokenPerMinute", limit = 10)
    public void challenge(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        if (rejectBlockedIp(ctx, msg)) {
            return;
        }
        String ip = clientIp(ctx);
        String nonce = AuthChallenge.issue(ip);
        JSONObject data = new JSONObject();
        data.set("nonce", nonce);
        data.set("ts", System.currentTimeMillis());
        data.set("ttlMs", AuthChallenge.NONCE_TTL_MS);
        data.set("algo", "HmacSHA256");
        data.set("v", 2);
        msg.setData(data);
        msg.setMessage("挑战码签发成功");
    }

    /**
     * 换秘钥令牌：用操作秘钥校验，接口本身必须公开，否则会死循环。
     * <p>
     * 支持两种方式：
     * <ul>
     *   <li>v2（推荐，前端默认走这条）：nonce + ts + proof，秘钥不出浏览器，
     *       令牌也用秘钥派生的流密钥掩码后返回（tokenMasked）；</li>
     *   <li>v1（兼容）：?actionKey=明文秘钥，默认关闭，
     *       需要 server.auth.allowLegacyActionKey=true 才放行。</li>
     * </ul>
     */
    @Endpoint(value = "/auth", auth = AuthPolicy.PUBLIC)
    @RateLimit(configKey = "server.api.secretTokenPerMinute", limit = 10)
    public void auth(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        // 黑名单只拦「发牌」这一步：被拉黑的来源拿不到新令牌
        if (rejectBlockedIp(ctx, msg)) {
            return;
        }
        Map<String, String> query = ctx.query();
        String nonce = StrUtil.trimToEmpty(query.get("nonce"));
        String proof = StrUtil.trimToEmpty(query.get("proof"));
        String version = StrUtil.trimToEmpty(query.get("v"));
        boolean challengeMode = StrUtil.isNotBlank(nonce) || StrUtil.isNotBlank(proof) || "2".equals(version);

        String matchedKey;
        if (challengeMode) {
            long ts = parseLong(query.get("ts"));
            if (StrUtil.isBlank(nonce) || StrUtil.isBlank(proof) || ts <= 0) {
                msg.setCode(1);
                msg.setMessage("验证参数不完整，请刷新页面后重试");
                return;
            }
            // 先消费再验：一次一用，重复提交（含重放）直接失败
            if (AuthChallenge.consume(nonce) == null) {
                msg.setCode(1);
                msg.setMessage("验证已过期，请重新验证");
                return;
            }
            matchedKey = matchActionKey(nonce, ts, proof);
            if (matchedKey == null) {
                log.warn("操作秘钥校验失败（challenge）：ip={} ua={}", clientIp(ctx), userAgent(ctx));
                msg.setCode(1);
                msg.setMessage("操作秘钥错误！");
                return;
            }
        } else {
            Setting setting = ConfigKit.get(Setting.class);
            if (!setting.isAllowLegacyActionKey()) {
                // 明文秘钥通道默认关闭：它会进 URL、历史记录和日志
                msg.setCode(1);
                msg.setMessage("当前版本已停用明文秘钥校验，请刷新页面后重试");
                JSONObject data = new JSONObject();
                data.set("legacyDisabled", true);
                msg.setData(data);
                return;
            }
            if (!checkActionKey(query, msg)) {
                return;
            }
            matchedKey = query.get("actionKey");
        }

        long expireSec = ConfigKit.get(Setting.class).getApiExpireSec();
        String token = JWTUtil.generateApiToken(expireSec, clientIp(ctx), userAgent(ctx));
        msg.setMessage("秘钥令牌签发成功！");
        JSONObject data = new JSONObject();
        data.set("type", JWTUtil.API_TOKEN_TYPE);
        data.set("expireSec", expireSec);
        data.set("expireAt", System.currentTimeMillis() + expireSec * 1000);
        if (challengeMode) {
            // 令牌不明文下发：只有掌握操作秘钥的一方才能解出
            data.set("tokenMasked", AuthChallenge.maskToken(matchedKey, nonce, token));
            data.set("nonce", nonce);
            data.set("v", 2);
        } else {
            data.set("token", token);
        }
        msg.setData(data);
    }

    /**
     * 用当前/历史秘钥依次校验 proof，返回命中的那把秘钥（掩码必须用同一把）
     */
    private static String matchActionKey(String nonce, long ts, String proof) {
        String current = Constant.deviceUniqueId;
        if (StrUtil.isNotBlank(current)
                && AuthChallenge.safeEquals(AuthChallenge.proof(current, nonce, ts), proof)) {
            return current;
        }
        String legacy = Constant.legacyDeviceUniqueId();
        if (StrUtil.isNotBlank(legacy) && !legacy.equals(current)
                && AuthChallenge.safeEquals(AuthChallenge.proof(legacy, nonce, ts), proof)) {
            return legacy;
        }
        return null;
    }

    private static long parseLong(String value) {
        if (StrUtil.isBlank(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 换普通令牌：公开接口，不需要秘钥，任何人可获取；只能访问普通（只读）接口，
     * 有效期短（server.auth.publicTokenExpireSec），按来源 IP 限流避免被刷
     */
    @Endpoint(value = "/token", auth = AuthPolicy.PUBLIC)
    @RateLimit(configKey = "server.api.publicTokenPerMinute", limit = 30)
    public void token(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        if (rejectBlockedIp(ctx, msg)) {
            return;
        }
        Setting setting = ConfigKit.get(Setting.class);
        if (!setting.isPublicTokenEnabled()) {
            msg.setCode(1);
            msg.setMessage("普通令牌签发已关闭，请先通过操作秘钥换取秘钥令牌");
            return;
        }
        long expireSec = setting.getPublicTokenExpireSec();
        String token = JWTUtil.generatePublicToken(expireSec, clientIp(ctx), userAgent(ctx));
        msg.setMessage("普通接口令牌签发成功！");
        JSONObject data = new JSONObject();
        data.set("token", token);
        data.set("type", JWTUtil.PUBLIC_TOKEN_TYPE);
        data.set("expireSec", expireSec);
        data.set("expireAt", System.currentTimeMillis() + expireSec * 1000);
        msg.setData(data);
    }

    /**
     * 令牌状态：当前版本号、已单点吊销的令牌数、注册表文件位置
     */
    @Endpoint(value = "/tokenStatus", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT)
    public void tokenStatus(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        msg.setData(TokenRegistry.stats());
        msg.setMessage("令牌状态获取成功");
    }

    /**
     * 已签发令牌列表：单点吊销前先看清「有哪些令牌」，再挑一条吊销。
     * 只返回 jti/类型/时间/来源等元信息，不返回令牌本体。
     */
    @Endpoint(value = "/tokenList", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT)
    public void tokenList(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        int limit = 50;
        String raw = StrUtil.trimToEmpty(ctx.query().get("limit"));
        if (StrUtil.isNotBlank(raw)) {
            try {
                limit = Math.max(1, Math.min(300, Integer.parseInt(raw)));
            } catch (NumberFormatException ignored) {
                limit = 50;
            }
        }
        JSONObject data = new JSONObject();
        data.set("version", TokenRegistry.currentVersion());
        // 标出本次请求携带的令牌，前端好标「本机」
        data.set("currentJti", StrUtil.trimToEmpty(JWTUtil.getJti(bearerToken(ctx))));
        JSONArray listArr = new JSONArray();
        for (Map<String, Object> row : TokenRegistry.list(limit)) {
            listArr.add(JSONUtil.parseObj(row));
        }
        data.set("list", listArr);
        msg.setData(data);
        msg.setMessage("令牌列表获取成功");
    }

    /**
     * IP 黑名单：被拉黑的来源无法获取令牌（普通令牌和秘钥令牌都拦）
     */
    @Endpoint(value = "/ipBlacklist", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT)
    public void ipBlacklist(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        JSONArray arr = new JSONArray();
        for (Map<String, Object> row : IpBlacklist.list()) {
            arr.add(JSONUtil.parseObj(row));
        }
        JSONObject data = new JSONObject();
        data.set("selfIp", clientIp(ctx));
        data.set("stats", JSONUtil.parseObj(IpBlacklist.stats()));
        data.set("list", arr);
        msg.setData(data);
        msg.setMessage("IP 黑名单获取成功");
    }

    /**
     * 拉黑一个 IP / 通配 / 网段
     */
    @OperationLog(value = "拉黑 IP", module = "安全")
    @Endpoint(value = "/addIpBlacklist", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void addIpBlacklist(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        String rule = StrUtil.trimToEmpty(query.get("ip"));
        String reason = StrUtil.trimToEmpty(query.get("reason"));
        String minutesRaw = StrUtil.trimToEmpty(query.get("minutes"));
        if (StrUtil.isBlank(rule) || StrUtil.isBlank(minutesRaw)) {
            try {
                JSONObject body = JSONUtil.parseObj(ctx.body());
                if (StrUtil.isBlank(rule)) rule = StrUtil.trimToEmpty(body.getStr("ip"));
                if (StrUtil.isBlank(reason)) reason = StrUtil.trimToEmpty(body.getStr("reason"));
                if (StrUtil.isBlank(minutesRaw)) minutesRaw = StrUtil.trimToEmpty(body.getStr("minutes"));
            } catch (Exception ignored) {
                // 没有请求体就按 query 处理
            }
        }
        long minutes = 0L;
        if (StrUtil.isNotBlank(minutesRaw)) {
            try {
                minutes = Math.max(0L, Long.parseLong(minutesRaw.trim()));
            } catch (NumberFormatException e) {
                minutes = 0L;
            }
        }
        String err = IpBlacklist.add(rule, reason, minutes, clientIp(ctx));
        if (StrUtil.isNotBlank(err)) {
            msg.setCode(1);
            msg.setMessage(err);
            return;
        }
        JSONObject data = new JSONObject();
        data.set("ip", rule);
        msg.setData(data);
        msg.setMessage(minutes > 0
                ? "已拉黑 " + rule + "，" + minutes + " 分钟后自动解除"
                : "已拉黑 " + rule + "，该来源将无法获取令牌");
    }

    /**
     * 解除拉黑
     */
    @OperationLog(value = "解除 IP 黑名单", module = "安全")
    @Endpoint(value = "/removeIpBlacklist", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void removeIpBlacklist(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        String rule = StrUtil.trimToEmpty(ctx.query().get("ip"));
        if (StrUtil.isBlank(rule)) {
            try {
                rule = StrUtil.trimToEmpty(JSONUtil.parseObj(ctx.body()).getStr("ip"));
            } catch (Exception ignored) {
                // 没有请求体就按 query 处理
            }
        }
        if (StrUtil.isBlank(rule)) {
            msg.setCode(1);
            msg.setMessage("缺少参数 ip");
            return;
        }
        if (!IpBlacklist.remove(rule)) {
            msg.setCode(1);
            msg.setMessage("黑名单里没有 " + rule);
            return;
        }
        JSONObject data = new JSONObject();
        data.set("ip", rule);
        msg.setData(data);
        msg.setMessage("已解除 " + rule + " 的拉黑");
    }

    /**
     * 黑名单拦截：命中就写回统一响应并通知调用方提前返回
     */
    private static boolean rejectBlockedIp(RequestContext ctx, Message<Object> msg) {
        String ip = clientIp(ctx);
        if (!IpBlacklist.isBlocked(ip)) {
            return false;
        }
        log.warn("已拒绝黑名单 IP {} 获取令牌：{}", ip, ctx.routePath());
        msg.setCode(1);
        msg.setMessage("当前 IP（" + ip + "）已被限制, 暂时无法获取服务!");
        // data.blocked 让前端区分「秘钥输错」和「来源被拉黑」：前者可重试，后者换秘钥也没用
        JSONObject data = new JSONObject();
        data.set("blocked", true);
        data.set("ip", ip);
        msg.setData(data);
        return true;
    }

    /**
     * 吊销全部令牌（单点失效的反面）：版本号 +1，所有已签发令牌立即作废，
     * 包括调用本接口的这台浏览器，需要重新输入操作秘钥。
     */
    @OperationLog(value = "吊销全部令牌", module = "安全")
    @Endpoint(value = "/revokeAllTokens", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void revokeAllTokens(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        long version = TokenRegistry.revokeAll();
        JSONObject data = new JSONObject();
        data.set("version", version);
        msg.setData(data);
        msg.setMessage("已吊销全部令牌（版本 " + version + "），所有设备需重新验证");
    }

    /**
     * 单点吊销：只让指定的 jti 失效，其它设备不受影响。
     * jti 可以传参，也可以省略——省略时吊销「本次请求携带的令牌」。
     */
    @OperationLog(value = "吊销指定令牌", module = "安全")
    @Endpoint(value = "/revokeToken", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void revokeToken(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        String jti = StrUtil.trimToEmpty(query.get("jti"));
        String expRaw = StrUtil.trimToEmpty(query.get("exp"));
        if (StrUtil.isBlank(jti) || StrUtil.isBlank(expRaw)) {
            try {
                JSONObject body = JSONUtil.parseObj(ctx.body());
                if (StrUtil.isBlank(jti)) jti = StrUtil.trimToEmpty(body.getStr("jti"));
                if (StrUtil.isBlank(expRaw)) expRaw = StrUtil.trimToEmpty(body.getStr("exp"));
            } catch (Exception ignored) {
                // 没有请求体就按 query 处理
            }
        }
        if (StrUtil.isBlank(jti)) {
            // 不传 jti 时默认吊销「本次请求携带的令牌」，方便做「退出当前设备」
            String token = bearerToken(ctx);
            if (StrUtil.isNotBlank(token)) {
                jti = StrUtil.trimToEmpty(JWTUtil.getJti(token));
                if (StrUtil.isBlank(expRaw)) {
                    long expAt = JWTUtil.getExpireAt(token);
                    if (expAt > 0) expRaw = String.valueOf(expAt);
                }
            }
        }
        if (StrUtil.isBlank(jti)) {
            msg.setCode(1);
            msg.setMessage("缺少参数 jti（令牌标识）");
            return;
        }
        long exp = 0L;
        if (StrUtil.isNotBlank(expRaw)) {
            try {
                exp = Long.parseLong(expRaw.trim());
            } catch (NumberFormatException e) {
                exp = 0L;
            }
        }
        TokenRegistry.revoke(jti, exp);
        JSONObject data = new JSONObject();
        data.set("jti", jti);
        msg.setData(data);
        msg.setMessage("已吊销该令牌，其它设备不受影响");
    }

    /**
     * 从 Authorization: Bearer 头取令牌
     */
    private static String bearerToken(RequestContext ctx) {
        String header = ctx.exchange().getRequestHeaders().getFirst("Authorization");
        if (StrUtil.isBlank(header)) return null;
        String value = header.trim();
        if (!value.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        return value.substring(7).trim();
    }

    /** 签发来源 IP，用于令牌列表区分设备 */
    private static String clientIp(RequestContext ctx) {
        try {
            return HandlerUtils.getClientIP(ctx.exchange());
        } catch (Exception e) {
            return "";
        }
    }

    /** 签发来源 UA，截断后入库，避免一条超长 UA 把列表撑爆 */
    private static String userAgent(RequestContext ctx) {
        String ua = ctx.exchange().getRequestHeaders().getFirst("User-Agent");
        if (StrUtil.isBlank(ua)) return "";
        ua = ua.trim();
        return ua.length() > 120 ? ua.substring(0, 120) : ua;
    }

    /**
     * 开始/停止监听：私密接口，必须有秘钥令牌
     */
    @OperationLog(value = "启动/停止监听", module = "直播监听")
    @Endpoint(value = "/monitor", auth = AuthPolicy.PRIVATE)
    public void monitor(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            actionMonitor(msg, query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 开始/停止录制：私密接口
     */
    @OperationLog(value = "启动/停止录制", module = "录制控制")
    @Endpoint(value = "/record", auth = AuthPolicy.PRIVATE)
    public void record(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            actionRecord(msg, query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 开始/停止弹幕录制：私密接口，抖音、B 站支持
     */
    @OperationLog(value = "启动/停止弹幕录制", module = "弹幕录制")
    @Endpoint(value = "/subtitle", auth = AuthPolicy.PRIVATE)
    public void subtitle(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            actionSubtitle(msg, query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 新增监听房间：私密接口
     */
    @OperationLog(value = "新增监听房间", module = "房间管理")
    @Endpoint(value = "/addRoom", auth = AuthPolicy.PRIVATE)
    public void addRoom(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        addMonitor(msg, ctx.exchange());
    }

    /**
     * 删除监听房间：私密接口
     */
    @OperationLog(value = "删除监听房间", module = "房间管理")
    @Endpoint(value = "/delRoom", auth = AuthPolicy.PRIVATE)
    public void delRoom(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            delMonitor(msg, query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 房间设置里「选择已登录 Cookie」：列出 cookie/ 目录下该平台已保存的文件。
     * <p>
     * 只读、只返回文件元信息（文件名、账号标识、是否最新、是否仍带登录态），
     * <b>不返回 Cookie 正文</b>，所以走普通令牌即可。
     */
    @Endpoint(value = "/cookieFiles", auth = AuthPolicy.NORMAL, match = Endpoint.Match.EXACT)
    public void cookieFiles(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        String platformName = ctx.query().get("platform");
        CookiePlatform platform = CookiePlatform.of(platformName);
        if (platform == null) {
            msg.setCode(1);
            msg.setMessage("不支持的平台：" + platformName);
            return;
        }
        List<Map<String, Object>> files = CookieFileCatalog.list(platform);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("platform", platform.name());
        data.put("prefix", platform.getFilePrefix());
        data.put("files", files);
        msg.setData(data);
        msg.setMessage(files.isEmpty()
                ? "该平台还没有保存过 Cookie，可先用登录脚本登录一次"
                : "已找到 " + files.size() + " 份 Cookie 文件");
    }

    /**
     * 修改房间设置：私密接口
     */
    @OperationLog(value = "修改房间设置", module = "房间管理")
    @Endpoint(value = "/setting", auth = AuthPolicy.PRIVATE)
    public void setting(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            actionSetting(msg, ctx.exchange(), query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 刷新房间状态：只读操作，普通令牌即可（前端也不再前置弹框）
     */
    @Endpoint(value = "/refresh", auth = AuthPolicy.NORMAL)
    public void refresh(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        if (checkRoomKey(query, msg)) {
            actionRefresh(msg, query);
        } else {
            msg.setCode(1);
        }
    }

    /**
     * 抖音直播间链接解析：要开浏览器，成本高，普通令牌 + 按来源 IP 限流
     * 阈值读 server.api.parseLinkPerMinute（默认 10，0 为不限）
     */
    @Endpoint(value = "/parseDouYinLink", auth = AuthPolicy.NORMAL)
    @RateLimit(configKey = "server.api.parseLinkPerMinute", limit = 10)
    public void parseDouYinLink(RequestContext ctx) {
        parseDouYinRoomId(ctx.message(), ctx.query().get("shareLink"));
    }

    /**
     * 销毁浏览器实例：私密接口
     */
    @OperationLog(value = "销毁浏览器实例", module = "浏览器")
    @Endpoint(value = "/destroyBrowser", auth = AuthPolicy.PRIVATE)
    public void destroyBrowser(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        PlaywrightBrowserFactory.destroy();
        msg.setMessage("浏览器销毁成功！");
    }

    /**
     * 关闭浏览器实例：私密接口
     */
    @OperationLog(value = "关闭浏览器实例", module = "浏览器")
    @Endpoint(value = "/closeBrowser", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT)
    public void closeBrowser(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        PlaywrightBrowserFactory.closeBrowser();
        msg.setMessage("浏览器关闭成功！");
    }

    /**
     * 重启浏览器（关闭后按当前无头配置立即重新启动）：私密接口
     */
    @OperationLog(value = "重启浏览器", module = "浏览器")
    @Endpoint(value = "/restartBrowser", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT)
    public void restartBrowser(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        PlaywrightBrowserFactory.restart();
        msg.setMessage("浏览器已重启，当前模式：" + (PlaywrightBrowserFactory.isHeadless() ? "无头" : "有头") + "！");
    }

    /**
     * 切换浏览器无头/有头模式并重启（运行中修改不生效，必须重启才会按新配置启动）：私密接口
     * 参数：headless=true/false
     */
    @OperationLog(value = "切换浏览器无头模式", module = "浏览器")
    @Endpoint(value = "/setHeadless", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void setHeadless(RequestContext ctx) throws IOException {
        Message<Object> msg = ctx.message();
        String raw = ctx.query().get("headless");
        if (StrUtil.isBlank(raw)) {
            JSONObject body = JSONUtil.parseObj(ctx.body());
            raw = body.getStr("headless");
        }
        if (StrUtil.isBlank(raw)) {
            msg.setCode(1);
            msg.setMessage("缺少参数 headless（true/false）");
            return;
        }
        boolean headless = Boolean.parseBoolean(raw.trim());
        PlaywrightBrowserFactory.setHeadless(headless);
        PlaywrightBrowserFactory.restart();
        msg.setMessage("已切换为" + (headless ? "无头" : "有头") + "模式并重启浏览器");
    }

    /**
     * 启动内网穿透（cpolar）：私密接口
     * 后台线程启动，公网地址需要几秒后由 cpolar 输出解析得到
     */
    @OperationLog(value = "启动内网穿透", module = "内网穿透")
    @Endpoint(value = "/cpolarStart", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void cpolarStart(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        CpolarToolStarter starter = CpolarToolStarter.getInstance();
        if (starter == null) {
            msg.setCode(1);
            msg.setMessage("内网穿透组件尚未初始化");
            return;
        }
        if (!Files.exists(Paths.get("cpolar.setting"))) {
            msg.setCode(1);
            msg.setMessage("未配置内网穿透（缺少 cpolar.setting），无法启动");
            return;
        }
        try {
            starter.start();
            msg.setMessage("已下发启动指令，公网映射地址建立后会显示在组件面板");
        } catch (Exception e) {
            msg.setCode(1);
            msg.setMessage(ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /**
     * 停止内网穿透（cpolar）：私密接口
     */
    @OperationLog(value = "停止内网穿透", module = "内网穿透")
    @Endpoint(value = "/cpolarStop", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void cpolarStop(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        CpolarToolStarter starter = CpolarToolStarter.getInstance();
        if (starter == null || !starter.getIsRunning()) {
            msg.setCode(1);
            msg.setMessage("内网穿透当前未运行");
            return;
        }
        try {
            starter.stop();
            msg.setMessage("内网穿透已停止");
        } catch (Exception e) {
            msg.setCode(1);
            msg.setMessage(ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /**
     * 手动把当前公网地址同步到 Git 配置：私密接口（后台队列执行）
     */
    @OperationLog(value = "同步公网地址到 Git 配置", module = "内网穿透")
    @Endpoint(value = "/cpolarUpdateGit", auth = AuthPolicy.PRIVATE, match = Endpoint.Match.EXACT, methods = {"POST"})
    public void cpolarUpdateGit(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        CpolarToolStarter starter = CpolarToolStarter.getInstance();
        if (starter == null) {
            msg.setCode(1);
            msg.setMessage("内网穿透组件尚未初始化");
            return;
        }
        if (!starter.getIsRunning() || StrUtil.isBlank(starter.getPublicUrl())) {
            msg.setCode(1);
            msg.setMessage("内网穿透未运行或还没有拿到公网地址，无法同步 Git");
            return;
        }
        try {
            starter.updateGitURLFile();
            msg.setMessage("已提交 Git 同步任务，结果会显示在组件面板");
        } catch (Exception e) {
            msg.setCode(1);
            msg.setMessage(ThrowableUtil.getAllCauseMessage(e));
        }
    }

    /**
     * 退出程序：私密接口，仅凭秘钥令牌即可，不再额外要求 actionKey 参数
     */
    @OperationLog(value = "退出程序", module = "系统")
    @Endpoint(value = "/exit", auth = AuthPolicy.PRIVATE)
    public void exit(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        msg.setMessage("退出指令已接收，程序将在数秒内停止！");
        log.info("收到来自{}的退出指令，准备终止程序", ctx.exchange().getRemoteAddress());
        FileModeMain.shutdown("http:" + ctx.exchange().getRemoteAddress());
    }

    private void delMonitor(Message msg, Map<String, String> query) {
        String key = query.get("key");
        synchronized (lockOf(key)) {
            try {
                FileModeMain.delMain(key);
                msg.setMessage("直播监听删除成功");
            } catch (Exception e) {
                msg.setCode(1);
                msg.setMessage(e.getMessage());
            }
        }
    }

    private void addMonitor(Message msg, HttpExchange httpExchange) throws IOException {
        String bodyStr = parseRequestBodyStr(httpExchange, charset);
        try {
            RoomJson bean = JSONUtil.toBean(bodyStr, RoomJson.class);
            // 用与 FileModeMain 相同的房间标识加锁，保证同一房间的新增请求串行（避免并发重复新增）
            String lockKey = (bean.getPlatform() == null ? "?" : bean.getPlatform().name()) + "-" + bean.getId();
            synchronized (lockOf(lockKey)) {
                FileModeMain.addMain(bean);
            }
            msg.setMessage("直播监听新增成功");
        } catch (Exception e) {
            msg.setCode(1);
            msg.setMessage(e.getMessage());
        }
    }

    private void actionMonitor(Message msg, Map<String, String> query) {
        String key = query.get("key");
        boolean flag = Boolean.parseBoolean(query.get("flag"));
        synchronized (lockOf(key)) {
            RoomFileModel model = FileModeMain.getModelById(key);
            if (model == null) {
                msg.setCode(1);
                msg.setMessage("标识" + key + "不存在！");
                return;
            }
            Main main = model.getMain();
            MonitorMain<Room, ?> monitorMain = main.getMonitorMain();
            if (flag == monitorMain.getIsRunning()) {
                msg.setCode(1);
                msg.setMessage(StrUtil.format("监听状态已{},请勿重复操作！", flag ? "开启" : "关闭"));
                return;
            }
            if (flag) {
                try {
                    FileModeMain.restartMain(key);
                } catch (RuntimeException e) {
                    msg.setCode(1);
                    msg.setMessage(e.getMessage());
                    return;
                }
                msg.setMessage("监听启动成功！");
            } else {
                FileModeMain.stopMonitor(model);
                msg.setMessage("标识[" + key + "]的直播监听已关闭！");
            }
        }
    }

    private void actionRecord(Message msg, Map<String, String> query) {
        String key = query.get("key");
        boolean flag = Boolean.parseBoolean(query.get("flag"));
        synchronized (lockOf(key)) {
            RoomFileModel model = FileModeMain.getModelById(key);
            if (model == null) {
                msg.setCode(1);
                msg.setMessage("标识" + key + "不存在！");
                return;
            }
            Main main = model.getMain();

            MonitorMain<Room, ?> monitorMain = main.getMonitorMain();
            Recorder recorder = monitorMain.getRecorder();
            boolean isRecord = recorder != null && recorder.isRunning();
            if (flag == isRecord) {
                msg.setCode(1);
                msg.setMessage(StrUtil.format("录制状态已{},请勿重复操作！", flag ? "开启" : "停止"));
                return;
            }
            boolean res;
            if (flag) {
                res = monitorMain.startRecord();
                if (!res && TrialState.isTrialExpired()) {
                    msg.setCode(1);
                    msg.setMessage("试用期已结束，请获取激活码后再开启录制！");
                    return;
                }
                if (res) {
                    Recorder now = monitorMain.getRecorder();
                    boolean running = now != null && now.isRunning();
                    // 录制器创建是异步的，已提交但还没 run() 时不要报“成功”
                    msg.setMessage(running ? "开启录制成功！" : "录制正在启动，稍候生效！");
                    return;
                }
            } else {
                res = monitorMain.stopRecord();
            }
            msg.setMessage(StrUtil.format("{}录制{}！", flag ? "开启" : "停止", res ? "成功" : "失败"));
        }
    }

    /**
     * 弹幕录制启停：抖音、B 站支持；只操作运行状态，不改房间设置、不写房间文件。
     */
    private void actionSubtitle(Message msg, Map<String, String> query) {
        String key = query.get("key");
        boolean flag = Boolean.parseBoolean(query.get("flag"));
        synchronized (lockOf(key)) {
            RoomFileModel model = FileModeMain.getModelById(key);
            if (model == null) {
                msg.setCode(1);
                msg.setMessage("标识" + key + "不存在！");
                return;
            }
            Main main = model.getMain();
            MonitorMain<Room, ?> monitorMain = main.getMonitorMain();
            Room room = monitorMain.getRoom();
            String platform = room.getPlatform() == null ? null : room.getPlatform().name();
            if (!"DouYin".equals(platform) && !"Bili".equals(platform)) {
                msg.setCode(1);
                msg.setMessage("当前平台暂不支持弹幕录制！");
                return;
            }
            RoomMonitor<?, ?> roomMonitor = monitorMain.getRoomMonitor();
            boolean open = roomMonitor.getIsOpenSubtitle();
            if (flag == open) {
                msg.setCode(1);
                msg.setMessage(StrUtil.format("弹幕录制已{},请勿重复操作！", flag ? "开启" : "停止"));
                return;
            }
            if (flag && !room.isLiving()) {
                msg.setCode(1);
                msg.setMessage("直播间未开播，无法开启弹幕录制！");
                return;
            }
            // 和录制一样只操作运行状态：不改房间设置、不写房间文件
            if (flag) {
                roomMonitor.forceStartSubtitle();
            } else {
                roomMonitor.stopSubtitle();
            }
            boolean now = roomMonitor.getIsOpenSubtitle();
            if (flag && !now) {
                msg.setMessage("弹幕录制正在开启，弹幕连接建立后生效！");
            } else {
                msg.setMessage(StrUtil.format("弹幕录制{}！", now ? "已开启" : "已停止"));
            }
        }
    }

    private void actionRefresh(Message msg, Map<String, String> query) {
        String key = query.get("key");
        synchronized (lockOf(key)) {
            RoomFileModel model = FileModeMain.getModelById(key);
            if (model == null) {
                msg.setCode(1);
                msg.setMessage("标识" + key + "不存在！");
                return;
            }
            Main main = model.getMain();
            MonitorMain<Room, ?> monitorMain = main.getMonitorMain();
            if (monitorMain.getStatus() != MonitorStatus.RUNNING) {
                msg.setCode(1);
                msg.setMessage("该直播间没有启动监听!");
                return;
            }
            try {
                monitorMain.getRoomMonitor().nowRefresh();
                msg.setMessage("刷新成功!");
            } catch (Exception e) {
                msg.setCode(1);
                msg.setMessage("刷新失败!");
            }
        }
    }

    private void actionSetting(Message msg, HttpExchange httpExchange, Map<String, String> query) {
        String key = query.get("key");
        synchronized (lockOf(key)) {
            RoomFileModel model = FileModeMain.getModelById(key);
            if (model == null) {
                msg.setCode(1);
                msg.setMessage("标识" + key + "不存在！");
                return;
            }
            Main main = model.getMain();
            try {
                MonitorMain<Room, ?> monitorMain = main.getMonitorMain();
                String bodyStr = parseRequestBodyStr(httpExchange, charset);
                // 保存范围：true=写入房间配置文件（永久），false=仅本次运行生效
                boolean saveToFile = JSONUtil.parseObj(bodyStr).getBool("saveToFile", true);
                RoomJson bean = JSONUtil.toBean(bodyStr, RoomJson.class);
                Room room = monitorMain.getRoom();
                // 房间只持有裁剪后的房间级配置，运行时设置要合并进 MonitorMain 的完整配置（告警、健康检查共用）
                Setting setting = monitorMain.getSetting();
                bean.convert(setting);
                monitorMain.setAutoRecord(bean.isAutoRecord());
                if (saveToFile) {
                    // 写回监听文件，重启后设置不丢
                    FileModeMain.updateRoomSetting(key, bean);
                }
                room.setSetting(RoomSetting.from(setting, room.getPlatform()));
                msg.setMessage(saveToFile ? "设置成功，已保存到文件!" : "设置成功，仅本次运行生效（未写入文件）!");
            } catch (Exception e) {
                msg.setCode(1);
                msg.setMessage("设置错误! " + ThrowableUtil.getAllCauseMessage(e));
            }
        }
    }

    /**
     * 解析抖音分享链接为直播间号，并对结果做校验：
     * 1. 输入为空 → 提示缺少链接；
     * 2. 输入本身就是数字房间号 → 直接返回，不启动浏览器；
     * 3. 解析得到的地址必须是 live.douyin.com/{数字}，否则视为解析失败（不会把网页地址当房间号回填）。
     */
    private void parseDouYinRoomId(Message msg, String shareLink) {
        String raw = shareLink == null ? "" : shareLink.trim();
        if (StrUtil.isBlank(raw)) {
            msg.setCode(1);
            msg.setMessage("缺少分享链接，请粘贴抖音直播间分享文案或链接");
            return;
        }
        if (ROOM_ID_PATTERN.matcher(raw).matches()) {
            msg.setData(raw);
            msg.setMessage("输入已是直播间号，无需解析");
            return;
        }
        long start = System.currentTimeMillis();
        String url;
        try {
            url = DouYinUrlParse.parseDouyinShareLink(raw);
        } catch (Throwable e) {
            log.warn("抖音链接解析异常", e);
            msg.setCode(1);
            msg.setMessage("解析失败，请检查分享链接是否有效（" + ThrowableUtil.getAllCauseMessage(e) + "）");
            return;
        }
        String result = url == null ? "" : url.trim();
        log.info("抖音链接解析 {} -> {}（耗时 {} ms）",
                raw.length() > 80 ? raw.substring(0, 80) + "..." : raw, result,
                System.currentTimeMillis() - start);
        if (StrUtil.isBlank(result)) {
            msg.setCode(1);
            msg.setMessage("解析失败：未获取到直播间地址，分享链接可能已失效");
            return;
        }
        Matcher liveMatcher = DOUYIN_LIVE_URL_PATTERN.matcher(result);
        if (liveMatcher.find()) {
            msg.setData(liveMatcher.group(1));
            msg.setMessage("解析成功");
            return;
        }
        if (ROOM_ID_PATTERN.matcher(result).matches()) {
            msg.setData(result);
            msg.setMessage("解析成功");
            return;
        }
        msg.setCode(1);
        msg.setMessage("解析结果不是直播间地址（返回：" + briefUrl(result) + "），请确认是抖音直播间分享链接");
    }

    private static String briefUrl(String url) {
        String text = url.replaceAll("\\s+", " ").trim();
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }

}