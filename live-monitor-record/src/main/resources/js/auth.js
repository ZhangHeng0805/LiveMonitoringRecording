/**
 * 公共鉴权模块：普通令牌 / 秘钥令牌的存取、换取与输入弹窗。
 * <p>
 * 之前每个页面（首页、历史、设备监控、操作日志、访问日志…）都各自复制一份
 * 「读 localStorage → 换令牌 → 弹秘钥框 → 记住秘钥」的代码，改一处要改多页。
 * 现在统一收口到这里：
 * <ul>
 *   <li>util.js 只保留接口鉴权规则表和请求封装，令牌相关全部转调本文件；</li>
 *   <li>不加载 util.js 的独立页面（operation-log / client-info-report）直接引用本文件；</li>
 *   <li>页面自定义弹窗时覆盖 {@code window.promptActionKey}，本文件会优先使用它。</li>
 * </ul>
 * 加载顺序：mainURL.js → auth.js → util.js。
 * <p>
 * 存储键与旧版完全一致，首页换到的令牌其它页面可直接复用。
 */
(function (window, document) {
    "use strict";

    const TOKEN_KIND = {NORMAL: "normal", SECRET: "secret"};
    const TOKEN_KEYS = {
        normal: {token: "lmr.api.pubToken", exp: "lmr.api.pubTokenExp"},
        // legacy* 是旧版单一令牌的存储键，读到后迁移成秘钥令牌（后端仍认旧令牌类型）
        secret: {
            token: "lmr.api.secretToken",
            exp: "lmr.api.secretTokenExp",
            legacyToken: "lmr.api.token",
            legacyExp: "lmr.api.tokenExp"
        }
    };
    /** 接口请求用：剩余不足 1 分钟才续期。之前是 5 分钟，多个标签页交替打开会各续一次，白签发一堆 */
    const TOKEN_MIN_LEFT = 60 * 1000;
    /** 文件 URL 用（<img>/<video>/<a> 的 ?token=）：留足 5 分钟，长视频播到一半不能过期 */
    const MEDIA_TOKEN_MIN_LEFT = 5 * 60 * 1000;
    const ACTION_KEY_STORE = "actionKey";

    /* ---------------- 跨标签页续期互斥 ---------------- */

    /** 续期软锁：抢到锁的标签页去签，其它标签页等它把令牌写进 localStorage */
    const RENEW_LOCK_PREFIX = "lmr.api.renewLock.";
    const RENEW_LOCK_TTL = 15 * 1000;

    /** 本次页面会话是否已验证过操作秘钥 */
    window.lmrSecretVerified = false;

    let publicTokenTask = null;
    let secretTokenTask = null;

    /* ---------------- 来源 IP 被拉黑 ---------------- */

    /** 记住「被限制」的时长：期间不再反复打签发接口，也不弹「操作验证」 */
    const IP_BLOCK_TTL = 5 * 60 * 1000;
    let ipBlocked = null;

    function markIpBlocked(ip, message) {
        ipBlocked = {ip: ip || "", at: Date.now(), message: message || ""};
        const text = ipBlocked.message || ("当前 IP" + (ipBlocked.ip ? "（" + ipBlocked.ip + "）" : "") + " 已被限制获取令牌。");
        if (typeof window.showIpBlockedBanner === "function") {
            try {
                window.showIpBlockedBanner(ipBlocked.ip, ipBlocked.message);
            } catch (e) {
                // 横幅只是提示，失败不影响请求流程
            }
        } else {
            // 独立页面（操作日志、客户端上报）不一定加载 util.js，这里给一个极简横幅兜底
            fallbackBanner(text);
        }
    }

    function fallbackBanner(text) {
        try {
            let el = document.getElementById("ipBlockedBanner");
            if (!el) {
                el = document.createElement("div");
                el.id = "ipBlockedBanner";
                el.style.cssText = "position:fixed;left:0;right:0;top:0;z-index:99998;background:#dc2626;color:#fff;" +
                    "font-size:13px;line-height:1.5;padding:8px 12px;box-shadow:0 2px 10px rgba(0,0,0,.2);";
                document.body.appendChild(el);
            }
            el.textContent = text;
        } catch (e) {
            // 页面结构异常时静默
        }
    }

    function isIpBlocked() {
        if (!ipBlocked) return false;
        if (Date.now() - ipBlocked.at > IP_BLOCK_TTL) {
            ipBlocked = null;
            return false;
        }
        return true;
    }

    function blockedError() {
        const err = new Error((ipBlocked && ipBlocked.message) || "当前 IP 已被限制获取令牌");
        err.blocked = true;
        err.ip = (ipBlocked && ipBlocked.ip) || "";
        return err;
    }

    /* ---------------- 令牌存取 ---------------- */

    function readToken(kind) {
        const keys = TOKEN_KEYS[kind];
        try {
            let token = window.localStorage.getItem(keys.token);
            let exp = Number(window.localStorage.getItem(keys.exp) || 0);
            if (!token && keys.legacyToken) {
                token = window.localStorage.getItem(keys.legacyToken);
                exp = Number(window.localStorage.getItem(keys.legacyExp) || 0);
            }
            return {token: token, exp: exp};
        } catch (e) {
            return {token: null, exp: 0};
        }
    }

    function saveToken(kind, token, expireSec) {
        const keys = TOKEN_KEYS[kind];
        try {
            window.localStorage.setItem(keys.token, token);
            window.localStorage.setItem(keys.exp, String(Date.now() + expireSec * 1000));
        } catch (e) {
            // 隐私模式下 localStorage 不可用，退化为每次现取
        }
    }

    function clearToken(kind) {
        const keys = TOKEN_KEYS[kind];
        if (kind === TOKEN_KIND.SECRET) window.lmrSecretVerified = false;
        try {
            window.localStorage.removeItem(keys.token);
            window.localStorage.removeItem(keys.exp);
            if (keys.legacyToken) {
                window.localStorage.removeItem(keys.legacyToken);
                window.localStorage.removeItem(keys.legacyExp);
            }
        } catch (e) {
        }
    }

    function isTokenValid(kind) {
        const t = readToken(kind);
        return !!t.token && t.exp - Date.now() > TOKEN_MIN_LEFT;
    }

    /**
     * 文件 URL 场景的可用性判断：要求更长余量，避免长视频播放途中令牌过期
     */
    function isTokenUsableForMedia(kind) {
        const t = readToken(kind);
        return !!t.token && t.exp - Date.now() > MEDIA_TOKEN_MIN_LEFT;
    }

    /** 令牌本身尚未过期（不预留续期余量），用于判断「本次会话是否已持有令牌」 */
    function isTokenUnexpired(kind) {
        const t = readToken(kind);
        return !!t.token && t.exp > Date.now();
    }

    /** 抢续期锁；localStorage 不可用（隐私模式）时退化为各自签发 */
    function tryRenewLock(kind) {
        try {
            const key = RENEW_LOCK_PREFIX + kind;
            const now = Date.now();
            const held = Number(window.localStorage.getItem(key) || 0);
            if (held > 0 && now - held < RENEW_LOCK_TTL) return false;
            window.localStorage.setItem(key, String(now));
            return true;
        } catch (e) {
            return true;
        }
    }

    function releaseRenewLock(kind) {
        try {
            window.localStorage.removeItem(RENEW_LOCK_PREFIX + kind);
        } catch (e) {
            // 释放失败只影响下一次续期的互斥效果，不会卡死
        }
    }

    /**
     * 等别的标签页把令牌写进来（最多等 timeoutMs），等不到返回 null
     */
    function waitTokenFromOtherTab(kind, timeoutMs) {
        return new Promise(function (resolve) {
            if (isTokenValid(kind)) return resolve(readToken(kind).token);
            const deadline = Date.now() + timeoutMs;
            const tick = function () {
                if (isTokenValid(kind)) return resolve(readToken(kind).token);
                if (Date.now() >= deadline) return resolve(null);
                setTimeout(tick, 150);
            };
            setTimeout(tick, 150);
        });
    }

    /**
     * 续期统一入口：抢到锁自己签，抢不到等别的标签页签完复用
     *
     * @param {string} kind normal | secret
     * @param {Function} request 真正去换令牌的函数
     */
    function renewWithLock(kind, request) {
        if (tryRenewLock(kind)) {
            return request().then(function (token) {
                releaseRenewLock(kind);
                return token;
            }, function (e) {
                releaseRenewLock(kind);
                throw e;
            });
        }
        return waitTokenFromOtherTab(kind, 4000).then(function (token) {
            return token || request();
        });
    }

    function isSecretVerified() {
        return window.lmrSecretVerified === true;
    }

    function markSecretVerified() {
        window.lmrSecretVerified = true;
    }

    function readActionKey() {
        try {
            return window.localStorage.getItem(ACTION_KEY_STORE) || null;
        } catch (e) {
            return null;
        }
    }

    function saveActionKey(key) {
        try {
            if (key) window.localStorage.setItem(ACTION_KEY_STORE, key);
            else window.localStorage.removeItem(ACTION_KEY_STORE);
        } catch (e) {
        }
    }

    // 页面加载时如果已有未过期的秘钥令牌，直接视为本次已验证
    // （这里不按「预留续期余量」判断，否则令牌剩几分钟时页面会误判成未验证、退回脱敏展示）
    window.lmrSecretVerified = isTokenUnexpired(TOKEN_KIND.SECRET);

    /* ---------------- 接口地址 ---------------- */

    function baseUrl() {
        const main = window.MainUrl;
        if (typeof main === "string" && main) return main;
        if (typeof window.getMainUrl === "function") {
            try {
                const url = window.getMainUrl();
                if (url) {
                    // getMainUrl 在没拿到根地址时可能返回页面地址（.../history.html/），取其目录
                    return String(url).replace(/\/[^\/]*\.html?\/?$/i, "/");
                }
            } catch (e) {
            }
        }
        return "";
    }

    function resolveUrl(path) {
        let base = baseUrl();
        if (!base) return path;
        if (!base.endsWith("/")) base += "/";
        return base + path;
    }

    /* ---------------- SHA-256 / HMAC-SHA256（纯 JS） ----------------
       页面通常以 http://内网IP:8006 打开，不属于安全上下文，crypto.subtle 不可用；
       而操作秘钥又不能明文上网，所以这里自带一份同步实现。
       与后端 AuthChallenge.java 严格对齐，改任何一侧都要同步另一侧：
         proof   = hex(HMAC-SHA256(key, nonce + "." + ts))
         keystream 第 i 块 = HMAC-SHA256(key, nonce + ".tk." + i)
    */
    const SHA256_K = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
    ];

    function utf8Bytes(text) {
        const str = String(text == null ? "" : text);
        if (typeof TextEncoder === "function") return new TextEncoder().encode(str);
        const utf8 = unescape(encodeURIComponent(str));
        const bytes = new Uint8Array(utf8.length);
        for (let i = 0; i < utf8.length; i++) bytes[i] = utf8.charCodeAt(i);
        return bytes;
    }

    function bytesToText(bytes) {
        if (typeof TextDecoder === "function") return new TextDecoder("utf-8").decode(bytes);
        let bin = "";
        for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
        return decodeURIComponent(escape(bin));
    }

    function bytesToHex(bytes) {
        let hex = "";
        for (let i = 0; i < bytes.length; i++) {
            const b = bytes[i];
            hex += (b < 16 ? "0" : "") + b.toString(16);
        }
        return hex;
    }

    function base64ToBytes(b64) {
        const bin = window.atob(String(b64 || "").replace(/-/g, "+").replace(/_/g, "/"));
        const out = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
        return out;
    }

    function sha256(bytes) {
        const K = SHA256_K;
        const H = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
        const len = bytes.length;
        const bitLenHi = Math.floor(len / 0x20000000);
        const bitLenLo = (len << 3) >>> 0;
        const total = (((len + 8) >> 6) + 1) << 6;
        const buf = new Uint8Array(total);
        buf.set(bytes);
        buf[len] = 0x80;
        buf[total - 8] = (bitLenHi >>> 24) & 0xff;
        buf[total - 7] = (bitLenHi >>> 16) & 0xff;
        buf[total - 6] = (bitLenHi >>> 8) & 0xff;
        buf[total - 5] = bitLenHi & 0xff;
        buf[total - 4] = (bitLenLo >>> 24) & 0xff;
        buf[total - 3] = (bitLenLo >>> 16) & 0xff;
        buf[total - 2] = (bitLenLo >>> 8) & 0xff;
        buf[total - 1] = bitLenLo & 0xff;

        const w = new Array(64);
        const rotr = function (x, n) {
            return (x >>> n) | (x << (32 - n));
        };

        for (let off = 0; off < total; off += 64) {
            for (let t = 0; t < 16; t++) {
                const i = off + t * 4;
                w[t] = ((buf[i] << 24) | (buf[i + 1] << 16) | (buf[i + 2] << 8) | buf[i + 3]) | 0;
            }
            for (let t = 16; t < 64; t++) {
                const x = w[t - 15];
                const y = w[t - 2];
                const s0 = rotr(x, 7) ^ rotr(x, 18) ^ (x >>> 3);
                const s1 = rotr(y, 17) ^ rotr(y, 19) ^ (y >>> 10);
                w[t] = (w[t - 16] + s0 + w[t - 7] + s1) | 0;
            }
            let a = H[0], b = H[1], c = H[2], d = H[3], e = H[4], f = H[5], g = H[6], h = H[7];
            for (let t = 0; t < 64; t++) {
                const s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
                const ch = (e & f) ^ (~e & g);
                const t1 = (h + s1 + ch + K[t] + w[t]) | 0;
                const s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
                const maj = (a & b) ^ (a & c) ^ (b & c);
                const t2 = (s0 + maj) | 0;
                h = g;
                g = f;
                f = e;
                e = (d + t1) | 0;
                d = c;
                c = b;
                b = a;
                a = (t1 + t2) | 0;
            }
            H[0] = (H[0] + a) | 0;
            H[1] = (H[1] + b) | 0;
            H[2] = (H[2] + c) | 0;
            H[3] = (H[3] + d) | 0;
            H[4] = (H[4] + e) | 0;
            H[5] = (H[5] + f) | 0;
            H[6] = (H[6] + g) | 0;
            H[7] = (H[7] + h) | 0;
        }
        const out = new Uint8Array(32);
        for (let i = 0; i < 8; i++) {
            out[i * 4] = (H[i] >>> 24) & 0xff;
            out[i * 4 + 1] = (H[i] >>> 16) & 0xff;
            out[i * 4 + 2] = (H[i] >>> 8) & 0xff;
            out[i * 4 + 3] = H[i] & 0xff;
        }
        return out;
    }

    function hmacSha256(keyBytes, msgBytes) {
        const BLOCK = 64;
        let key = keyBytes;
        if (key.length > BLOCK) key = sha256(key);
        const pad = new Uint8Array(BLOCK);
        pad.set(key);
        const inner = new Uint8Array(BLOCK + msgBytes.length);
        const outer = new Uint8Array(BLOCK + 32);
        for (let i = 0; i < BLOCK; i++) {
            inner[i] = pad[i] ^ 0x36;
            outer[i] = pad[i] ^ 0x5c;
        }
        inner.set(msgBytes, BLOCK);
        outer.set(sha256(inner), BLOCK);
        return sha256(outer);
    }

    /**
     * 解开服务端掩码令牌：tokenMasked XOR keystream
     * @param {string} maskedBase64
     * @param {Uint8Array} keyBytes
     * @param {string} nonce
     * @returns {string} 明文令牌
     */
    function unsealToken(maskedBase64, keyBytes, nonce) {
        const data = base64ToBytes(maskedBase64);
        const out = new Uint8Array(data.length);
        let offset = 0;
        let counter = 0;
        while (offset < data.length) {
            const block = hmacSha256(keyBytes, utf8Bytes(nonce + ".tk." + counter));
            const n = Math.min(block.length, data.length - offset);
            for (let i = 0; i < n; i++) out[offset + i] = data[offset + i] ^ block[i];
            offset += n;
            counter++;
        }
        return bytesToText(out);
    }

    /** 限流响应统一成可识别的错误，避免每个签发接口各写一遍 */
    function rateLimitedError(res) {
        const retry = res.headers.get("Retry-After");
        const err = new Error("令牌签发过于频繁" + (retry ? "，请 " + retry + " 秒后再试" : "，请稍后再试"));
        err.rateLimited = true;
        return err;
    }

    /* ---------------- 令牌换取 ---------------- */

    /**
     * 用「公开签发」或「操作秘钥」换令牌，成功即落盘
     * @param {string} kind normal | secret
     * @param {string} [actionKey] 仅 secret 需要；只在本地参与 HMAC，不会出现在任何请求里
     * @returns {Promise<string>} 令牌
     */
    async function requestToken(kind, actionKey) {
        if (kind === TOKEN_KIND.SECRET) return requestSecretToken(actionKey);

        const res = await fetch(resolveUrl("action/token"), {cache: "no-store", credentials: "omit"});
        if (res.status === 429) {
            // 签发接口限流：换秘钥重试也没用，直接给出可读提示
            throw rateLimitedError(res);
        }
        if (!res.ok) {
            const err = new Error("获取普通接口令牌失败：" + res.status);
            err.status = res.status;
            throw err;
        }
        const msg = await res.json();
        if (!msg || msg.code !== 0 || !msg.data || !msg.data.token) {
            const err = new Error((msg && msg.message) || "普通接口令牌签发失败");
            // 来源 IP 被拉黑：换任何秘钥都拿不到令牌，标记成不可恢复错误，交给上层中断流程
            if (msg && msg.data && msg.data.blocked) {
                markIpBlocked(msg.data.ip, msg.message || "当前 IP 已被限制获取令牌");
                err.blocked = true;
                err.ip = msg.data.ip || "";
            }
            throw err;
        }
        saveToken(kind, msg.data.token, msg.data.expireSec || 1800);
        return msg.data.token;
    }

    /**
     * 秘钥令牌：挑战-响应换取（协议 v2），操作秘钥全程不出浏览器。
     * <ol>
     *   <li>GET action/challenge 取一次性 nonce（30 秒有效、用后即焚）；</li>
     *   <li>本地算 proof = HMAC-SHA256(秘钥, nonce + "." + ts)，请求里只带 nonce/ts/proof；</li>
     *   <li>服务端下发掩码令牌 tokenMasked，用同一把秘钥派生 keystream 解出来。</li>
     * </ol>
     * 结果：URL、浏览器历史、Referer、代理日志、抓包里都不会出现秘钥明文。
     * @param {string} actionKey 操作秘钥
     * @returns {Promise<string>} 令牌
     */
    async function requestSecretToken(actionKey) {
        const key = String(actionKey || "");
        if (!key) {
            throw new Error("操作秘钥不能为空！");
        }

        // 1) 取挑战码
        const cRes = await fetch(resolveUrl("action/challenge"), {cache: "no-store", credentials: "omit"});
        if (cRes.status === 429) throw rateLimitedError(cRes);
        if (!cRes.ok) {
            const err = new Error("获取验证挑战码失败：" + cRes.status);
            err.status = cRes.status;
            throw err;
        }
        const cMsg = await cRes.json();
        if (!cMsg || cMsg.code !== 0 || !cMsg.data || !cMsg.data.nonce) {
            const err = new Error((cMsg && cMsg.message) || "获取验证挑战码失败");
            if (cMsg && cMsg.data && cMsg.data.blocked) {
                markIpBlocked(cMsg.data.ip, cMsg.message || "当前 IP 已被限制获取令牌");
                err.blocked = true;
                err.ip = cMsg.data.ip || "";
            }
            throw err;
        }

        // 2) 本地计算 proof（秘钥只参与计算，不上传）
        const nonce = String(cMsg.data.nonce);
        const ts = cMsg.data.ts || Date.now();
        const keyBytes = utf8Bytes(key);
        const proof = bytesToHex(hmacSha256(keyBytes, utf8Bytes(nonce + "." + ts)));

        const url = resolveUrl("action/auth?v=2"
            + "&nonce=" + encodeURIComponent(nonce)
            + "&ts=" + encodeURIComponent(String(ts))
            + "&proof=" + proof);
        const res = await fetch(url, {cache: "no-store", credentials: "omit"});
        if (res.status === 429) throw rateLimitedError(res);
        if (!res.ok) {
            const err = new Error("获取秘钥令牌失败：" + res.status);
            err.status = res.status;
            throw err;
        }
        const msg = await res.json();
        if (!msg || msg.code !== 0 || !msg.data) {
            const err = new Error((msg && msg.message) || "操作秘钥错误");
            if (msg && msg.data && msg.data.blocked) {
                markIpBlocked(msg.data.ip, msg.message || "当前 IP 已被限制获取令牌");
                err.blocked = true;
                err.ip = msg.data.ip || "";
            }
            throw err;
        }

        // 3) 解掩码令牌（兼容老服务端直接回明文 token 的情况）
        let token = msg.data.token || null;
        if (!token && msg.data.tokenMasked) {
            try {
                token = unsealToken(msg.data.tokenMasked, keyBytes, nonce);
            } catch (e) {
                token = null;
            }
        }
        if (!token) {
            throw new Error("令牌解析失败，请刷新页面后重试");
        }
        saveToken(TOKEN_KIND.SECRET, token, msg.data.expireSec || 3600);
        markSecretVerified();
        return token;
    }

    /**
     * 确保拿到可用的普通令牌（公开接口签发，失败不弹秘钥框）
     * @param {boolean} [force] 强制重新换取（令牌被拒时使用）
     * @returns {Promise<string>}
     */
    function ensurePublicToken(force) {
        if (!force && isTokenValid(TOKEN_KIND.NORMAL)) return Promise.resolve(readToken(TOKEN_KIND.NORMAL).token);
        // 已被拉黑：5 分钟内不再打签发接口，直接给出可识别的错误
        if (isIpBlocked()) return Promise.reject(blockedError());
        if (publicTokenTask) return publicTokenTask;
        // force 说明手里的令牌被拒了，必须签新的，不能等别的标签页复用；
        // 普通续期则先抢锁，抢不到就在等对方签完（避免多页面各签一份）
        const task = force
            ? requestToken(TOKEN_KIND.NORMAL)
            : renewWithLock(TOKEN_KIND.NORMAL, function () {
                return requestToken(TOKEN_KIND.NORMAL);
            });
        publicTokenTask = task.then(function (token) {
            publicTokenTask = null;
            return token;
        }, function (e) {
            publicTokenTask = null;
            throw e;
        });
        return publicTokenTask;
    }

    /**
     * 操作秘钥输入弹窗：优先用页面自定义的 window.promptActionKey，
     * 否则使用带 #authMask 的通用弹窗（日志类独立页面），最后退回浏览器 prompt。
     * @param {string} [message] 顶部错误提示
     * @returns {Promise<{key:string, remember:boolean}|null>} 取消返回 null
     */
    async function askActionKey(message) {
        if (typeof window.promptActionKey === "function" && !document.getElementById("authMask")) {
            const key = await window.promptActionKey();
            return key ? {key: String(key).trim(), remember: true} : null;
        }
        const mask = document.getElementById("authMask");
        if (!mask) {
            const key = window.prompt(message || "请输入操作秘钥（设备标识 ID）");
            return key ? {key: key.trim(), remember: true} : null;
        }
        const input = document.getElementById("authKey");
        const tip = document.getElementById("authTip");
        const okBtn = document.getElementById("authOk");
        const cancelBtn = document.getElementById("authCancel");
        const rememberBox = document.getElementById("authRemember");
        return new Promise(function (resolve) {
            tip.textContent = message || "";
            tip.hidden = !message;
            // 有记住的秘钥就回填，只让用户确认/微调，不要求重新输入
            try {
                input.value = readActionKey() || "";
            } catch (e) {
                input.value = "";
            }
            mask.hidden = false;
            setTimeout(function () {
                input.focus();
            }, 30);

            function close(value) {
                mask.hidden = true;
                okBtn.onclick = cancelBtn.onclick = input.onkeydown = mask.onclick = null;
                resolve(value);
            }

            okBtn.onclick = function () {
                const key = input.value.trim();
                if (!key) {
                    tip.textContent = "请输入操作秘钥（设备标识 ID）";
                    tip.hidden = false;
                    input.focus();
                    return;
                }
                // 只把输入结果交回去，校验成功后再写 localStorage，避免错误秘钥覆盖已记住的
                close({key: key, remember: !rememberBox || rememberBox.checked});
            };
            cancelBtn.onclick = function () {
                close(null);
            };
            mask.onclick = function (e) {
                if (e.target === mask) close(null);
            };
            input.onkeydown = function (e) {
                if (e.key === "Enter") {
                    e.preventDefault();
                    okBtn.click();
                }
                if (e.key === "Escape") close(null);
            };
        });
    }

    /**
     * 确保拿到可用的秘钥令牌：没有秘钥时弹「操作验证」输入框。
     * 保持旧 util.js 的调用契约（含 presetKey / persistPendingActionKey）。
     * @param {boolean} [force]
     * @param {string} [presetKey] 调用方已收集到的操作秘钥，优先使用，避免二次弹框
     * @returns {Promise<string>}
     */
    function ensureSecretToken(force, presetKey) {
        if (!force && isTokenValid(TOKEN_KIND.SECRET)) return Promise.resolve(readToken(TOKEN_KIND.SECRET).token);
        // 已被拉黑：不要再弹「操作验证」，输了秘钥也换不到令牌
        if (isIpBlocked()) return Promise.reject(blockedError());
        if (secretTokenTask) return secretTokenTask;
        secretTokenTask = (async function () {
            let key = presetKey || readActionKey();
            if (!key && typeof window.promptActionKey === "function") {
                key = await window.promptActionKey();
            }
            if (!key) {
                // 用户关掉验证框：抛“已取消”，让调用方中止本次操作，而不是静默退回 Cookie 继续请求
                const err = new Error("已取消操作秘钥验证");
                err.cancelled = true;
                throw err;
            }
            const persistKey = function () {
                // 「记住秘钥」等校验通过后再落盘，错误秘钥不会覆盖已记住的正确值
                if (typeof window.persistPendingActionKey === "function") {
                    window.persistPendingActionKey(key);
                }
            };
            // 非强制续期时，先看别的标签页是不是正在签（秘钥令牌更贵，重复签发最浪费）
            if (!force) {
                const shared = await waitTokenFromOtherTab(TOKEN_KIND.SECRET, 1000);
                if (shared) {
                    persistKey();
                    return shared;
                }
            }
            const token = await renewWithLock(TOKEN_KIND.SECRET, function () {
                return requestToken(TOKEN_KIND.SECRET, key);
            });
            persistKey();
            return token;
        })();
        secretTokenTask.then(function () {
            secretTokenTask = null;
        }, function () {
            secretTokenTask = null;
        });
        return secretTokenTask;
    }

    /**
     * 带交互控制的秘钥令牌获取（独立日志页用）：
     * 有有效令牌直接用；没有则先用记住的秘钥静默换，失败再弹窗，直到成功或用户取消。
     * @param {{interactive?:boolean, message?:string, force?:boolean, presetKey?:string}} [options]
     * @returns {Promise<string|null>} 非交互且无令牌时返回 null
     */
    async function acquireSecretToken(options) {
        const opts = options || {};
        if (!opts.force && isTokenValid(TOKEN_KIND.SECRET)) return readToken(TOKEN_KIND.SECRET).token;
        // 已被拉黑：直接失败，不要在这里循环弹框
        if (isIpBlocked()) throw blockedError();
        if (opts.interactive === false) return null;
        let key = opts.presetKey || readActionKey();
        let remember = true;
        let asked = false;
        let message = opts.message;
        while (true) {
            if (!key) {
                const answer = await askActionKey(message);
                if (!answer) return null;
                key = answer.key;
                remember = answer.remember !== false;
                asked = true;
            }
            try {
                const token = await requestToken(TOKEN_KIND.SECRET, key);
                if (asked) saveActionKey(remember ? key : null);
                return token;
            } catch (e) {
                // 被拉黑时重输秘钥也没用，直接中断，避免死循环
                if (e && e.blocked) throw e;
                message = (e && e.message) || "操作秘钥错误";
            }
            // 静默尝试失败（记住的秘钥已改）→ 弹窗重输
            key = null;
        }
    }

    // 兼容旧调用名：老代码里的「接口令牌」就是秘钥令牌
    function ensureApiToken(force) {
        return ensureSecretToken(force);
    }

    /* ---------------- 对外暴露（保持旧全局函数名，util.js/各页面零改动） ---------------- */

    window.LmrAuth = {
        TOKEN_KIND: TOKEN_KIND,
        TOKEN_KEYS: TOKEN_KEYS,
        TOKEN_MIN_LEFT: TOKEN_MIN_LEFT,
        readToken: readToken,
        saveToken: saveToken,
        clearToken: clearToken,
        isTokenValid: isTokenValid,
        isSecretVerified: isSecretVerified,
        markSecretVerified: markSecretVerified,
        readActionKey: readActionKey,
        saveActionKey: saveActionKey,
        requestToken: requestToken,
        ensurePublicToken: ensurePublicToken,
        ensureSecretToken: ensureSecretToken,
        ensureApiToken: ensureApiToken,
        acquireSecretToken: acquireSecretToken,
        askActionKey: askActionKey,
        baseUrl: baseUrl,
        resolveUrl: resolveUrl,
        // 仅供自检/排障：验证挑战-响应用到的哈希实现是否与后端一致
        _crypto: {
            sha256: sha256,
            hmacSha256: hmacSha256,
            utf8Bytes: utf8Bytes,
            bytesToHex: bytesToHex,
            unsealToken: unsealToken
        }
    };

    window.TOKEN_KIND = TOKEN_KIND;
    window.TOKEN_KEYS = TOKEN_KEYS;
    window.API_TOKEN_MIN_LEFT = TOKEN_MIN_LEFT;
    // 文件 URL 的令牌余量（比接口请求更长）
    window.API_TOKEN_MEDIA_MIN_LEFT = MEDIA_TOKEN_MIN_LEFT;
    window.isTokenUsableForMedia = isTokenUsableForMedia;
    window.isTokenUnexpired = isTokenUnexpired;
    window.readToken = readToken;
    window.saveToken = saveToken;
    window.clearToken = clearToken;
    window.isTokenValid = isTokenValid;
    window.isSecretVerified = isSecretVerified;
    window.markSecretVerified = markSecretVerified;
    window.ensurePublicToken = ensurePublicToken;
    window.ensureSecretToken = ensureSecretToken;
    window.ensureApiToken = ensureApiToken;
    // 顶部横幅「重试」用：清掉拉黑记忆，下次请求重新尝试签发
    window.clearIpBlocked = function () {
        ipBlocked = null;
    };
    window.isIpBlocked = isIpBlocked;
})(window, document);
