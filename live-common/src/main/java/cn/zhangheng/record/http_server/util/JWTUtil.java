package cn.zhangheng.record.http_server.util;

import cn.hutool.core.map.MapUtil;
import cn.hutool.jwt.JWT;
import cn.zhangheng.record.bean.Constant;

import java.util.Map;
import java.util.UUID;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/06/10 星期三 07:08
 * @version: 1.0
 * @description:
 */
public class JWTUtil {
    // 秘钥令牌类型标识（用操作秘钥换取，权限最高）
    public static final String API_TOKEN_TYPE = "api";
    // 普通令牌类型标识（公开接口签发，只够访问只读接口）
    public static final String PUBLIC_TOKEN_TYPE = "public";
    // 密钥，生产环境放在配置文件，长度尽量长
    private static final byte[] SECRET_KEY = Constant.deviceUniqueId.getBytes();


    // 生成token
    public static String generateToken(Map<String, Object> payload, long expireSec) {
        return generateToken(payload, expireSec, null, null);
    }

    /**
     * 生成token，并登记到 {@link TokenRegistry}，令牌管理面板才能列出「有哪些令牌可吊销」
     *
     * @param ip 签发来源 IP（可空）
     * @param ua 签发来源 User-Agent（可空）
     */
    public static String generateToken(Map<String, Object> payload, long expireSec, String ip, String ua) {

        long now = System.currentTimeMillis() / 1000;
        // jti：令牌唯一标识，用于单点吊销
        String jti = UUID.randomUUID().toString().replace("-", "");
        long version = TokenRegistry.currentVersion();
        JWT jwt = JWT.create();
        payload.forEach(jwt::setPayload);
        String token = jwt
                .setPayload("jti", jti)
                // ver：签发时的令牌版本，吊销全部后旧版本一律失效
                .setPayload("ver", version)
                .setPayload("exp", now + expireSec)
                .setPayload("iat", now)
                .setPayload("nbf", now)
                .setPayload("iss", "xxxr")
                .setKey(SECRET_KEY)
                .sign(); // 自动用 HS256
        Object typ = payload.get("typ");
        TokenRegistry.register(jti, typ == null ? "" : typ.toString(), version, now, now + expireSec, ip, ua);
        return token;
    }

    /**
     * 生成秘钥令牌：必须先用操作秘钥验证才能拿到，可访问私密接口
     *
     * @param expireSec 有效期（秒）
     */
    public static String generateApiToken(long expireSec) {
        return generateApiToken(expireSec, null, null);
    }

    /**
     * 生成秘钥令牌（带签发来源，便于在令牌列表里区分设备）
     */
    public static String generateApiToken(long expireSec, String ip, String ua) {
        return generateToken(MapUtil.of("typ", API_TOKEN_TYPE), expireSec, ip, ua);
    }

    /**
     * 生成普通令牌：由公开接口直接签发，无需秘钥，但只能访问普通（只读）接口
     *
     * @param expireSec 有效期（秒）
     */
    public static String generatePublicToken(long expireSec) {
        return generatePublicToken(expireSec, null, null);
    }

    /**
     * 生成普通令牌（带签发来源）
     */
    public static String generatePublicToken(long expireSec, String ip, String ua) {
        return generateToken(MapUtil.of("typ", PUBLIC_TOKEN_TYPE), expireSec, ip, ua);
    }

    /**
     * 校验秘钥令牌：签名有效、未过期、且类型为秘钥（兼容旧版 api 类型）
     */
    public static boolean checkApiToken(String token) {
        return API_TOKEN_TYPE.equals(getTokenType(token));
    }

    /**
     * 校验普通令牌：签名有效、未过期、且类型为 public
     */
    public static boolean checkPublicToken(String token) {
        return PUBLIC_TOKEN_TYPE.equals(getTokenType(token));
    }

    /**
     * 令牌是否达到普通级别（普通令牌或秘钥令牌都算）
     */
    public static boolean checkNormalToken(String token) {
        String type = getTokenType(token);
        return API_TOKEN_TYPE.equals(type) || PUBLIC_TOKEN_TYPE.equals(type);
    }

    /**
     * 取令牌类型；签名/有效期不通过返回 null
     */
    public static String getTokenType(String token) {
        if (!checkToken(token)) return null;
        try {
            Object typ = JWT.of(token).setKey(SECRET_KEY).getPayload("typ");
            return typ == null ? null : typ.toString();
        } catch (Exception e) {
            return null;
        }
    }

    //校验token
    public static boolean checkToken(String token) {
        if (token == null || token.isEmpty()) return false;
        try {
            JWT jwt = JWT.of(token).setKey(SECRET_KEY);
            // 先校验签名，再校验时间
            boolean signOk = jwt.verify();
            if (!signOk) {
                System.err.println("jwt签名校验失败");
                return false;
            }
            // 校验exp/iat时间
            if (!jwt.validate(0)) {
                return false;
            }
            // 版本号：签发过「吊销全部」之后，旧版本令牌一律作废
            if (!TokenRegistry.acceptVersion(readLong(jwt, "ver"))) {
                return false;
            }
            // 单点吊销：jti 在黑名单里直接拒绝
            Object jti = jwt.getPayload("jti");
            return jti == null || !TokenRegistry.isRevoked(jti.toString());
        } catch (Exception e) {
            // 打印完整异常，看清到底是签名/过期/格式问题
            e.printStackTrace();
            return false;
        }
    }

    /**
     * 取令牌标识，用于单点吊销时定位
     */
    public static String getJti(String token) {
        Object jti = getClaim(token, "jti");
        return jti == null ? null : jti.toString();
    }

    /**
     * 取令牌过期时间（秒级时间戳）
     */
    public static long getExpireAt(String token) {
        Object exp = getClaim(token, "exp");
        return exp == null ? 0L : readLong(JWT.of(token).setKey(SECRET_KEY), "exp");
    }

    private static long readLong(JWT jwt, String key) {
        Object value = jwt.getPayload(key);
        if (value == null) return 0L;
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 获取载荷值
     */
    public static Object getClaim(String token, String key) {
        if (!checkToken(token)) return null;
        JWT jwt = cn.hutool.jwt.JWTUtil.parseToken(token);
        return jwt.getPayload(key);
    }

    public static String getValeStr(String token, String key) {
        Object value = getClaim(token, key);
        return value == null ? null : (String) value;
    }
}
