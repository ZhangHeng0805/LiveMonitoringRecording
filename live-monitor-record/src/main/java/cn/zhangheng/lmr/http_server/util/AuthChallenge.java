package cn.zhangheng.lmr.http_server.util;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 操作秘钥「挑战-响应」校验 + 令牌掩码。
 * <p>
 * 背景：以前前端把操作秘钥直接拼在 {@code action/auth?actionKey=xxx} 上，
 * 明文秘钥会出现在 URL、浏览器历史、Referer、反向代理/抓包和操作日志里，等于长期裸奔。
 * <p>
 * 现在的做法（协议 v2）：
 * <ol>
 *   <li>{@code GET action/challenge} 下发一次性 nonce（16 字节随机、30 秒有效、用后即焚）；</li>
 *   <li>前端在本地算 {@code proof = HMAC-SHA256(秘钥, nonce + "." + ts)}，只把 proof 发上来，
 *       秘钥本身永不出浏览器；</li>
 *   <li>校验通过后签发的令牌也不明文下发，用同一把秘钥派生的流密钥做 XOR 掩码，
 *       链路上只有 {proof, tokenMasked}，被动抓包拿不到秘钥，也拿不到可用令牌。</li>
 * </ol>
 * 注意：这是应用层加密，能挡住「看日志 / 抓包 / 代理」这类被动泄露，
 * 挡不住能实时改写流量的主动中间人——那需要 HTTPS。
 * <p>
 * 与前端 js/auth.js 里的 sha256/hmac 实现严格对齐，改动任一侧都要同步另一侧。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 操作秘钥挑战-响应
 */
public final class AuthChallenge {

    /** nonce 有效期：30 秒，够一次「取挑战码 → 算 proof → 换令牌」的往返 */
    public static final long NONCE_TTL_MS = 30 * 1000L;

    /** nonce 池上限，防止被刷爆内存 */
    private static final int MAX_ENTRIES = 4096;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** nonce → 有效期/来源；一次性，consume 时立即删除 */
    private static final Map<String, Entry> NONCES = new ConcurrentHashMap<String, Entry>();

    private AuthChallenge() {
    }

    /** nonce 记录 */
    public static final class Entry {
        private final long expireAt;
        private final String ip;

        Entry(long expireAt, String ip) {
            this.expireAt = expireAt;
            this.ip = ip;
        }

        public long getExpireAt() {
            return expireAt;
        }

        public String getIp() {
            return ip;
        }
    }

    /**
     * 签发一次性 nonce
     *
     * @param ip 申请来源，仅用于排障，不强制绑定（手机切网会换 IP）
     */
    public static String issue(String ip) {
        purge();
        byte[] raw = new byte[16];
        RANDOM.nextBytes(raw);
        String nonce = toHex(raw);
        NONCES.put(nonce, new Entry(System.currentTimeMillis() + NONCE_TTL_MS, ip == null ? "" : ip));
        return nonce;
    }

    /**
     * 取用 nonce：无论成功与否都从池里删掉，保证一次一用（防重放）
     *
     * @return 命中且未过期返回记录，否则 null
     */
    public static Entry consume(String nonce) {
        if (nonce == null || nonce.isEmpty()) {
            return null;
        }
        Entry entry = NONCES.remove(nonce);
        if (entry == null) {
            return null;
        }
        if (entry.expireAt < System.currentTimeMillis()) {
            return null;
        }
        return entry;
    }

    /** 清理过期 nonce；万一被刷到超限，再丢一批最老的 */
    private static void purge() {
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<String, Entry>> it = NONCES.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue().expireAt < now) {
                it.remove();
            }
        }
        if (NONCES.size() > MAX_ENTRIES) {
            int drop = NONCES.size() - MAX_ENTRIES;
            for (String key : NONCES.keySet()) {
                if (drop-- <= 0) {
                    break;
                }
                NONCES.remove(key);
            }
        }
    }

    /**
     * 计算 proof：hex(HMAC-SHA256(秘钥, nonce + "." + ts))
     *
     * @param key   操作秘钥明文（只在服务端内存里用）
     * @param nonce 挑战码
     * @param ts    客户端拿到挑战码时的时间戳（服务端下发）
     * @return 小写十六进制字符串（64 位）
     */
    public static String proof(String key, String nonce, long ts) {
        return toHex(hmac(key, (nonce + "." + ts).getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 令牌掩码：token XOR keystream，Base64 输出。
     * <p>
     * 前端用同一把秘钥 + 同一个 nonce 生成同一段 keystream，XOR 回去即得令牌。
     */
    public static String maskToken(String key, String nonce, String token) {
        byte[] data = token.getBytes(StandardCharsets.UTF_8);
        byte[] stream = keystream(key, nonce, data.length);
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (data[i] ^ stream[i]);
        }
        return Base64.getEncoder().encodeToString(data);
    }

    /**
     * 兼容 {@link #maskToken} 的对称操作（服务端自测用）
     */
    public static String unmaskToken(String key, String nonce, String masked) {
        byte[] data = Base64.getDecoder().decode(masked);
        byte[] stream = keystream(key, nonce, data.length);
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (data[i] ^ stream[i]);
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    /**
     * 由秘钥派生流密钥：每 32 字节一块，块 i = HMAC(key, nonce + ".tk." + i)
     */
    public static byte[] keystream(String key, String nonce, int length) {
        byte[] out = new byte[length];
        int offset = 0;
        int counter = 0;
        while (offset < length) {
            byte[] block = hmac(key, (nonce + ".tk." + counter).getBytes(StandardCharsets.UTF_8));
            int n = Math.min(block.length, length - offset);
            System.arraycopy(block, 0, out, offset, n);
            offset += n;
            counter++;
        }
        return out;
    }

    /** HMAC-SHA256 */
    public static byte[] hmac(String key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 不可用", e);
        }
    }

    /**
     * 常量时间比较，避免根据响应耗时逐位试出 proof
     */
    public static boolean safeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
