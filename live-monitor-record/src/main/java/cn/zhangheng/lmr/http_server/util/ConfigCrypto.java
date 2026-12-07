package cn.zhangheng.lmr.http_server.util;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用于配置读写接口的应用层加密：RSA-OAEP(SHA-256) 保护一次性 AES 密钥，AES-256-GCM 保护配置正文。
 * <p>
 * 在 HTTPS 或 localhost 等安全上下文下，可避免 xxxr.setting 里的邮箱授权码、机器人 token、
 * 平台 Cookie 等敏感值以明文出现在 HTTP 请求/响应体里；它不能替代 HTTPS，普通 HTTP 内网地址
 * 浏览器通常不提供 Web Crypto，需要前端提示后再决定是否回退明文接口。
 * 公钥每次进程启动重新生成，私钥只留在服务端内存。
 *
 * @author: ZhangHeng
 */
public final class ConfigCrypto {

    /** 浏览器 Web Crypto 与 Java 端保持一致的算法标识 */
    public static final String ALGORITHM = "RSA-OAEP-256+A256GCM";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile KeyPair KEY_PAIR;

    private ConfigCrypto() {
    }

    /**
     * 当前进程的 RSA 公钥（SPKI DER 的 Base64），前端用 Web Crypto 导入
     */
    public static String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(keyPair().getPublic().getEncoded());
    }

    /**
     * 解密前端用 RSA-OAEP(SHA-256) 加密的一次性 AES 密钥
     */
    public static byte[] decryptRsa(String base64) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(Cipher.DECRYPT_MODE, keyPair().getPrivate(),
                new OAEPParameterSpec("SHA-256", "MGF1",
                        new MGF1ParameterSpec("SHA-256"), PSource.PSpecified.DEFAULT));
        return cipher.doFinal(Base64.getDecoder().decode(base64));
    }

    /**
     * 用请求带来的 AES 密钥加密响应正文，返回 iv/data 两个 Base64 字段
     */
    public static Map<String, Object> encryptAes(byte[] key, String plaintext) throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("alg", "A256GCM");
        result.put("iv", Base64.getEncoder().encodeToString(iv));
        result.put("data", Base64.getEncoder().encodeToString(encrypted));
        return result;
    }

    /**
     * 解密前端 AES-256-GCM 加密的请求正文
     */
    public static String decryptAes(byte[] key, String ivBase64, String dataBase64) throws Exception {
        byte[] iv = Base64.getDecoder().decode(ivBase64);
        byte[] data = Base64.getDecoder().decode(dataBase64);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private static KeyPair keyPair() {
        KeyPair pair = KEY_PAIR;
        if (pair == null) {
            synchronized (ConfigCrypto.class) {
                pair = KEY_PAIR;
                if (pair == null) {
                    try {
                        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                        generator.initialize(2048, RANDOM);
                        pair = generator.generateKeyPair();
                        KEY_PAIR = pair;
                    } catch (Exception e) {
                        throw new IllegalStateException("初始化配置加密密钥失败", e);
                    }
                }
            }
        }
        return pair;
    }
}
