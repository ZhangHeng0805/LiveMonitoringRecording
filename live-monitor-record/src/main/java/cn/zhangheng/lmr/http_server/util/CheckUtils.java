package cn.zhangheng.lmr.http_server.util;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.http_server.util.JWTUtil;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.bean.RoomFileModel;
import com.sun.net.httpserver.HttpExchange;
import com.zhangheng.bean.Message;

import java.util.Map;

import static cn.zhangheng.record.http_server.util.HandlerUtils.parseQuery;

/**
 * 接口鉴权工具：三级令牌体系
 * <p>
 * 1. 公开（PUBLIC）：完全不校验；
 * 2. 普通（NORMAL）：需要普通令牌，普通令牌由公开接口 action/token 直接签发，无需秘钥；
 * 3. 私密（PRIVATE）：需要秘钥令牌，只能由 action/auth?actionKey=&lt;操作秘钥&gt; 换取。
 * <p>
 * 令牌来源（按顺序尝试）：Authorization: Bearer &lt;token&gt; → URL 参数 token=&lt;token&gt;。
 * <p>
 * 早期还有一条「同源 Cookie 会话」兜底（client-info/index 下发 _token），
 * 现已移除：前端所有接口统一走 Bearer 令牌、媒体地址走 ?token=，
 * 那份 Cookie 令牌没有任何消费者，却每次都登记进令牌注册表（typ 为空），
 * 既污染令牌列表又占 300 条上限，故整条链路一起下线。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/07/06 星期一 14:30
 * @version: 1.0
 * @description:
 */
public class CheckUtils {

    /** 未通过任何鉴权 */
    public static final int LEVEL_NONE = 0;
    /** 通过普通令牌（只读权限） */
    public static final int LEVEL_NORMAL = 1;
    /** 通过秘钥令牌（完整权限） */
    public static final int LEVEL_SECRET = 2;

    /**
     * 普通接口鉴权：普通令牌、秘钥令牌都放行
     */
    public static boolean checkNormalAuth(HttpExchange httpExchange) {
        return authenticate(httpExchange, false);
    }

    /**
     * 私密接口鉴权：只认秘钥令牌，普通令牌一律拒绝
     */
    public static boolean checkSecretAuth(HttpExchange httpExchange) {
        return authenticate(httpExchange, true);
    }

    private static boolean authenticate(HttpExchange httpExchange, boolean secretOnly) {
        String token = resolveToken(httpExchange);
        if (StrUtil.isNotBlank(token)) {
            if (JWTUtil.checkApiToken(token)) {
                return true;
            }
            if (!secretOnly && JWTUtil.checkPublicToken(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取请求携带的令牌：Authorization: Bearer → ?token=
     */
    private static String resolveToken(HttpExchange httpExchange) {
        String token = getBearerToken(httpExchange);
        if (StrUtil.isNotBlank(token)) {
            return token;
        }
        String query = httpExchange.getRequestURI().getQuery();
        if (StrUtil.isNotBlank(query)) {
            return parseQuery(query, java.nio.charset.StandardCharsets.UTF_8).get("token");
        }
        return null;
    }

    /**
     * 当前请求携带的凭证能达到的鉴权级别：0 无 / 1 普通 / 2 秘钥。
     * <p>
     * 注意：这里必须每次从请求本身重新判定，不能把等级写到 {@code HttpExchange} 的 attribute 里缓存。
     * JDK8 的 {@code sun.net.httpserver.ExchangeImpl#getAttribute} 在首次访问时会退化为
     * <b>同一个 HttpContext 共享的属性表</b>，一旦某个请求（同一 context、任意连接）用秘钥令牌打过标记，
     * 之后所有普通令牌请求都会读到秘钥级，等于把私密接口永久提权。
     */
    public static int authLevel(HttpExchange httpExchange) {
        String token = resolveToken(httpExchange);
        if (StrUtil.isNotBlank(token)) {
            if (JWTUtil.checkApiToken(token)) {
                return LEVEL_SECRET;
            }
            if (JWTUtil.checkPublicToken(token)) {
                return LEVEL_NORMAL;
            }
        }
        return LEVEL_NONE;
    }

    /**
     * 是否已达到秘钥级（普通令牌不算，用于决定敏感字段是否脱敏）
     */
    private static boolean isSecretAuthenticated(HttpExchange httpExchange) {
        return authLevel(httpExchange) >= LEVEL_SECRET;
    }

    /**
     * 判断请求本身是否携带有效的秘钥令牌（不依赖鉴权阶段写入的等级标记）。
     * 用于脱敏判断的双保险：等级可能因路由异常判定不出来，
     * 但请求头/参数里的令牌可以独立校验。
     */
    private static boolean hasSecretToken(HttpExchange httpExchange) {
        String token = resolveToken(httpExchange);
        return StrUtil.isNotBlank(token) && JWTUtil.checkApiToken(token);
    }
    /**
     * 是否需要脱敏：鉴权等级未到秘钥级，或请求里根本没有携带秘钥令牌，都按脱敏处理。
     * 只看等级不够——若等级因路由异常算错，会直接泄露本地路径。
     * 调用本方法的接口需在前端 util.js 的 API_AUTH_RULES 中单独标为 optional-secret，
     * 不要影响其他普通接口的普通令牌策略。
     */
    public static boolean needDesensitize(RequestContext ctx) {
        boolean need = !CheckUtils.isSecretAuthenticated(ctx.exchange())
                || !CheckUtils.hasSecretToken(ctx.exchange());
        // 挂在 per-request 的 ctx 上，AnnotationHandler 会统一回写 X-LMR-Desensitized 响应头。
        // 不能再用 exchange.setAttribute：JDK8 的 attribute 表在同一 context 内共享，会串到别的请求上。
        ctx.setDesensitize(need);
        return need;
    }
    /**
     * 是否已通过任意令牌校验（普通级即可）
     */
    public static boolean isAuthenticated(HttpExchange httpExchange) {
        return authLevel(httpExchange) >= LEVEL_NORMAL;
    }

    private static String getBearerToken(HttpExchange httpExchange) {
        String header = httpExchange.getRequestHeaders().getFirst("Authorization");
        if (header == null) return null;
        header = header.trim();
        if (header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return header.substring(7).trim();
        }
        return null;
    }

    public static boolean checkActionKey(Map<String, String> query, Message msg) {
        String actionKey = query.get("actionKey");
        if (StrUtil.isBlank(actionKey)) {
            msg.setMessage("操作秘钥不能为空！");
            return false;
        }
        if (!actionKey.equals(Constant.deviceUniqueId)
                && !actionKey.equals(Constant.legacyDeviceUniqueId())) {
            msg.setMessage("操作秘钥错误！");
            return false;
        }
        return true;
    }

    public static boolean checkRoomKey(Map<String, String> query, Message msg) {
        String key = query.get("key");
        if (StrUtil.isBlank(key)) {
            msg.setMessage("直播间标识不能为空！");
            return false;
        }
        RoomFileModel model = FileModeMain.getModelById(key);
        if (model == null) {
            msg.setCode(1);
            msg.setMessage("直播间标识[" + key + "]不存在！");
            return false;
        }
        return true;
    }
}
