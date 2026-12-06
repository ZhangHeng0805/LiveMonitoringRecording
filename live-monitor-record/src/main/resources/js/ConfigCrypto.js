/**
 * 配置接口加密（浏览器端）
 * - 从 /config/crypto 拿本次进程的 RSA 公钥；
 * - 每次请求生成一次性 AES-256-GCM 密钥，用 RSA-OAEP(SHA-256) 包装后发给后端；
 * - 配置正文（可能含邮箱授权码、机器人 token、Cookie）只以 AES 密文传输。
 *
 * 依赖 Web Crypto，仅在 HTTPS 或 localhost 等安全上下文可用；
 * 普通 HTTP 内网地址无法使用，调用方会提示用户改用 HTTPS/localhost。
 */
(function () {
    var publicKeyPromise = null;
    var publicKeyActionKey = null;

    function supported() {
        return !!(window.crypto && window.crypto.subtle && window.TextEncoder && window.TextDecoder);
    }

    function requireSupported() {
        if (!supported()) {
            throw new Error("当前页面不是 HTTPS/localhost，浏览器不提供加密能力，无法安全传输配置");
        }
    }

    function bytesToBase64(buffer) {
        var bytes = new Uint8Array(buffer);
        var binary = "";
        for (var i = 0; i < bytes.length; i++) {
            binary += String.fromCharCode(bytes[i]);
        }
        return window.btoa(binary);
    }

    function base64ToBytes(value) {
        var binary = window.atob(value);
        var bytes = new Uint8Array(binary.length);
        for (var i = 0; i < binary.length; i++) {
            bytes[i] = binary.charCodeAt(i);
        }
        return bytes;
    }

    function utf8Bytes(text) {
        return new window.TextEncoder().encode(text);
    }

    function utf8Text(buffer) {
        return new window.TextDecoder().decode(new Uint8Array(buffer));
    }

    async function loadPublicKey(actionKey) {
        if (publicKeyPromise && publicKeyActionKey === actionKey) {
            return publicKeyPromise;
        }
        publicKeyActionKey = actionKey;
        publicKeyPromise = (async function () {
            var msg = await getRequest("config/crypto", {actionKey: actionKey}, 10000, "private");
            if (!msg || !msg.success || !msg.data || !msg.data.publicKey) {
                throw new Error((msg && msg.message) || "获取配置加密公钥失败");
            }
            var spki = base64ToBytes(msg.data.publicKey);
            return window.crypto.subtle.importKey(
                "spki",
                spki.buffer,
                {name: "RSA-OAEP", hash: "SHA-256"},
                false,
                ["encrypt"]
            );
        })();
        publicKeyPromise.catch(function () {
            publicKeyPromise = null;
            publicKeyActionKey = null;
        });
        return publicKeyPromise;
    }

    async function newAesKey() {
        return window.crypto.subtle.generateKey(
            {name: "AES-GCM", length: 256},
            true,
            ["encrypt", "decrypt"]
        );
    }

    function resetPublicKey() {
        publicKeyPromise = null;
        publicKeyActionKey = null;
    }

    async function wrapAesKey(rsaKey, aesKey) {
        var raw = await window.crypto.subtle.exportKey("raw", aesKey);
        var wrapped = await window.crypto.subtle.encrypt({name: "RSA-OAEP"}, rsaKey, raw);
        return bytesToBase64(wrapped);
    }

    async function encryptText(aesKey, text) {
        var iv = window.crypto.getRandomValues(new Uint8Array(12));
        var cipher = await window.crypto.subtle.encrypt(
            {name: "AES-GCM", iv: iv, tagLength: 128},
            aesKey,
            utf8Bytes(text)
        );
        return {iv: bytesToBase64(iv), data: bytesToBase64(cipher)};
    }

    async function decryptText(aesKey, ivBase64, dataBase64) {
        var plain = await window.crypto.subtle.decrypt(
            {name: "AES-GCM", iv: base64ToBytes(ivBase64), tagLength: 128},
            aesKey,
            base64ToBytes(dataBase64).buffer
        );
        return utf8Text(plain);
    }

    async function read(actionKey, timeoutMs) {
        requireSupported();
        var rsaKey = await loadPublicKey(actionKey);
        var aesKey = await newAesKey();
        var wrappedKey = await wrapAesKey(rsaKey, aesKey);
        var msg = await postRequest(
            "config/rawEncrypted?actionKey=" + encodeURIComponent(actionKey),
            {key: wrappedKey, ts: Date.now()},
            timeoutMs || 15000,
            "private"
        );
        if (!msg || !msg.success) {
            // 服务端重启后旧公钥会失效，下一次点击自动重新取公钥
            resetPublicKey();
            return msg;
        }
        if (!msg.data || !msg.data.iv || !msg.data.data) {
            resetPublicKey();
            throw new Error((msg && msg.message) || "配置读取响应缺少密文");
        }
        var plain = await decryptText(aesKey, msg.data.iv, msg.data.data);
        msg.data = JSON.parse(plain);
        return msg;
    }

    async function save(actionKey, content, timeoutMs) {
        requireSupported();
        var rsaKey = await loadPublicKey(actionKey);
        var aesKey = await newAesKey();
        var wrappedKey = await wrapAesKey(rsaKey, aesKey);
        var encrypted = await encryptText(aesKey, JSON.stringify({
            content: content,
            ts: Date.now()
        }));
        var msg = await postRequest(
            "config/saveEncrypted?actionKey=" + encodeURIComponent(actionKey),
            {key: wrappedKey, iv: encrypted.iv, data: encrypted.data},
            timeoutMs || 15000,
            "private"
        );
        if (!msg || !msg.success) {
            // 可能是服务端重启导致旧公钥失效；下次点击重新取公钥
            resetPublicKey();
        }
        return msg;
    }

    window.ConfigCrypto = {
        supported: supported,
        read: read,
        save: save
    };
})();
