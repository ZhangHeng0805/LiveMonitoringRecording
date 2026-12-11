/**
 * HTML 转义：所有来自接口/平台的数据在拼接进 innerHTML 前必须经过它
 * 覆盖 &、<、>、"、'、`，可同时安全用于文本节点与属性值
 * @param {*} value
 * @returns {string}
 */
function escapeHtml(value) {
    if (value === null || value === undefined) return "";
    return String(value)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;")
        .replace(/'/g, "&#39;")
        .replace(/`/g, "&#96;");
}

/**
 * 安全 URL 校验，返回**原始**字符串（不做 HTML 转义）。
 * 专供 setAttribute("src", ...) / el.src = ... / el.href = ... 这类不过 HTML 解析的场景：
 * 这些地方塞进转义后的 &amp;，浏览器会原样发给服务器，带签名的 CDN 图片（抖音封面）直接 403。
 * @param {*} value
 * @param {string} [fallback="#"]
 * @returns {string} 通过协议白名单的原始 URL
 */
function safeUrlRaw(value, fallback) {
    const fb = fallback || "#";
    if (!value) return fb;
    const url = String(value).trim();
    if (/^(https?:)?\/\//i.test(url) ||
        /^(\.|\.\.)?\//.test(url) ||
        url.startsWith("data:image/") ||
        url.startsWith("blob:")) {
        return url;
    }
    return fb;
}

/**
 * 安全 URL：只放行 http/https/相对路径/data/blob，其它协议（javascript:、file: 等）一律降级
 * 返回值已做 HTML 转义，**只能用于拼 innerHTML / 模板字符串**；
 * 走 JS 赋值的地方请用 safeUrlRaw。
 * @param {*} value
 * @param {string} [fallback="#"]
 * @returns {string} 可直接写入 innerHTML 的转义后字符串
 */
function safeUrl(value, fallback) {
    return escapeHtml(safeUrlRaw(value, fallback));
}

/**
 * 是否是可直接加载的远程图片地址（http/https 且像域名）
 * 后端历史脏数据可能把头像写成 "url_list" 之类的字面量，这类值不能直接塞给 <img>，
 * 否则只会显示一个破图图标；调用方应退回占位图。
 * @param {*} value
 * @returns {boolean}
 */
function isRemoteImageUrl(value) {
    if (typeof value !== "string") return false;
    const url = value.trim();
    if (!/^https?:\/\/[^\/\s]+\.[^\/\s]+/i.test(url)) return false;
    return !url.includes("\\");
}

/* 令牌的存取/换取已抽到公共 js/auth.js（必须先加载 auth.js），此处只保留接口鉴权规则 */

/* ==========================================================================
 * 接口鉴权规则表（前端可配置，与后端三级鉴权一一对应）
 * --------------------------------------------------------------------------
 * 每条规则 = {match: "接口路径前缀", mode: "public" | "normal" | "private"}
 *   public  ：公开接口，完全不带头、不弹框（换令牌、埋点、线程/计数）
 *   normal  ：普通接口，带普通令牌（公开签发）；普通令牌不够时才升级秘钥令牌
 *   private ：私密接口，直接带秘钥令牌（没有秘钥就弹「操作验证」）
 * 兼容旧写法：lazy → normal，required → private
 * 匹配规则：先比路径前缀，多条命中时取最长前缀；都没命中用 API_AUTH_DEFAULT_MODE
 *
 * 运行期覆盖（不改代码即可调整）：
 *   localStorage.setItem("lmr.api.authRules", '[{"match":"action/","mode":"private"}]')
 *   或 {"action/":"private","api/rooms":"optional-secret"} 这种 map 写法
 *   覆盖项优先级高于内置表；mode 写 "auto" 表示撤销该条覆盖
 * 控制台调试：LmrAuthRules.list() / .set("action/monitor","private") / .resolve(url)
 * ========================================================================== */
const API_AUTH_MODE = {
    PUBLIC: "public",
    NORMAL: "normal",
    PRIVATE: "private",
    // 本次会话验证过秘钥、且秘钥令牌有效时，静默带秘钥令牌；否则退回普通鉴权。
    // 用于“普通接口 + 按秘钥令牌决定是否脱敏”的场景，不会弹验证框。
    OPTIONAL_SECRET: "optional-secret"
};
const API_AUTH_RULES_KEY = "lmr.api.authRules";
const API_AUTH_DEFAULT_MODE = API_AUTH_MODE.NORMAL;

/**
 * 内置规则：显式声明每个接口的鉴权级别，与后端注解保持一致。
 * 普通接口缺省即可；这里额外列出：
 * - public：公开匿名接口，绝不能带秘钥令牌；
 * - optional-secret：后端调用 CheckUtils.needDesensitize 的接口，按接口单独开启可选秘钥；
 * - private：必须秘钥令牌的接口。
 */
const API_AUTH_RULES = [
    {match: "action/auth", mode: API_AUTH_MODE.PUBLIC},              // 秘钥换秘钥令牌，本身必须公开
    {match: "action/token", mode: API_AUTH_MODE.PUBLIC},             // 公开签发普通令牌
    // 会话刷新端点已停用（只回 200，不再下发 Cookie/令牌）；保留 PUBLIC 规则，
    // 免得浏览器里缓存的旧脚本请求它时落到默认 NORMAL 规则上触发 403
    {match: "client-info/index", mode: API_AUTH_MODE.PUBLIC},
    // {match: "client-info/log", mode: API_AUTH_MODE.PRIVATE},         // 埋点日志原文含 IP，属私密
    {match: "client-info/", mode: API_AUTH_MODE.PUBLIC},             // 埋点上报
    {match: "api/videoParsing", mode: API_AUTH_MODE.NORMAL},         // 抖音作品解析：普通令牌
    {match: "api/rooms", mode: API_AUTH_MODE.OPTIONAL_SECRET},        // 房间列表：验证过秘钥给全量，否则脱敏
    // 普通接口，但携带秘钥令牌时后端返回未脱敏数据；未验证/令牌过期则保持脱敏
    {match: "info/browser", mode: API_AUTH_MODE.OPTIONAL_SECRET},
    {match: "info/cpolar", mode: API_AUTH_MODE.OPTIONAL_SECRET},
    {match: "device/", mode: API_AUTH_MODE.OPTIONAL_SECRET},         // 设备监控：验证秘钥给完整信息，否则路径/主机名等脱敏
    {match: "action/refresh", mode: API_AUTH_MODE.NORMAL},
    {match: "action/parseDouYinLink", mode: API_AUTH_MODE.NORMAL},
    // 直播记录：普通口令可看监听统计图；带秘钥令牌时后端才返回录像并可下载
    {match: "fileRes", mode: API_AUTH_MODE.OPTIONAL_SECRET},
    {match: "room-recycle/", mode: API_AUTH_MODE.PRIVATE},           // 回收站管理
    {match: "action/", mode: API_AUTH_MODE.PRIVATE},                 // 其余动作默认私密
];

function normalizeApiAuthMode(mode) {
    if (!mode) return null;
    const m = String(mode).trim().toLowerCase();
    // 兼容旧版规则表写法
    if (m === "lazy") return API_AUTH_MODE.NORMAL;
    if (m === "required") return API_AUTH_MODE.PRIVATE;
    if (m === "secret-if-verified") return API_AUTH_MODE.OPTIONAL_SECRET;
    if (m === "public" || m === "normal" || m === "private" || m === "optional-secret") return m;
    return null;
}

/**
 * 规范化接口路径：去掉 MainUrl 前缀、协议域名、query、hash、前导斜杠
 * @param {string} url
 * @returns {string} 形如 "action/monitor"
 */
function normalizeApiPath(url) {
    let u = String(url === null || url === undefined ? "" : url);
    const root = window.MainUrl || "";
    if (root && u.indexOf(root) === 0) {
        u = u.substring(root.length);
    }
    if (/^https?:\/\//i.test(u)) {
        try {
            u = new URL(u).pathname;
        } catch (e) {
            // 非法 URL 保持原样，交给后续前缀匹配
        }
    }
    u = u.split("#")[0].split("?")[0];
    return u.replace(/^\/+/, "");
}

/**
 * 规则里的前缀也去掉首尾斜杠：写 "fileRes/" 和 "fileRes" 等价，
 * 避免 URL 不带尾斜杠时匹配不上
 */
function normalizeApiRuleMatch(match) {
    return normalizeApiPath(match).replace(/\/+$/, "");
}

/**
 * 读取运行期覆盖规则（localStorage）
 * @returns {Array<{match:string, mode:string}>}
 */
function readApiAuthRuleOverrides() {
    try {
        const raw = window.localStorage.getItem(API_AUTH_RULES_KEY);
        if (!raw) return [];
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
            return parsed
                .filter(r => r && r.match)
                .map(r => ({match: String(r.match), mode: String(r.mode || "")}));
        }
        if (parsed && typeof parsed === "object") {
            return Object.keys(parsed).map(k => ({match: k, mode: String(parsed[k])}));
        }
    } catch (e) {
        console.warn("[authRules] 覆盖规则解析失败，已忽略：", e);
    }
    return [];
}

/**
 * 取生效规则表：覆盖项在前（优先），内置表在后
 */
function listApiAuthRules() {
    return readApiAuthRuleOverrides().concat(API_AUTH_RULES);
}

/**
 * 按 URL 解析鉴权模式
 * @param {string} url 请求地址（可带 MainUrl 前缀）
 * @param {string} [explicitMode] 调用处显式指定，优先级最高
 * @returns {string} public | lazy | required
 */
function resolveApiAuthMode(url, explicitMode) {
    const explicit = normalizeApiAuthMode(explicitMode);
    if (explicit) return explicit;
    const path = normalizeApiPath(url).replace(/\/+$/, "");
    let best = null;
    listApiAuthRules().forEach(function (rule) {
        const match = normalizeApiRuleMatch(rule.match);
        if (!match) return;
        // 按“路径段”匹配：action 不会误伤 actionXxx；action 命中 action 本身和 action/xxx
        const hit = path === match || path.startsWith(match + "/");
        if (!hit) return;
        if (!best || match.length > best.match.length) {
            best = {match: match, mode: normalizeApiAuthMode(rule.mode)};
        }
    });
    return best && best.mode ? best.mode : API_AUTH_DEFAULT_MODE;
}

/**
 * 写一条覆盖规则（mode 传 "auto" 表示撤销覆盖，回到内置表）
 * @param {string} match 路径前缀
 * @param {string} mode public | lazy | required | auto
 */
function setApiAuthRule(match, mode) {
    const m = String(match || "").trim();
    if (!m) throw new Error("match 不能为空");
    const overrides = readApiAuthRuleOverrides().filter(r => normalizeApiRuleMatch(r.match) !== normalizeApiRuleMatch(m));
    if (normalizeApiAuthMode(mode)) {
        overrides.push({match: m, mode: normalizeApiAuthMode(mode)});
    }
    try {
        window.localStorage.setItem(API_AUTH_RULES_KEY, JSON.stringify(overrides));
    } catch (e) {
        throw new Error("localStorage 不可用，无法保存鉴权规则");
    }
    return listApiAuthRules();
}

// 控制台/其它脚本可用的入口
window.LmrAuthRules = {
    modes: API_AUTH_MODE,
    list: listApiAuthRules,
    resolve: resolveApiAuthMode,
    set: setApiAuthRule,
    remove: function (match) {
        return setApiAuthRule(match, "auto");
    },
    reset: function () {
        try {
            window.localStorage.removeItem(API_AUTH_RULES_KEY);
        } catch (e) {
        }
        return listApiAuthRules();
    }
};

/**
 * 从请求地址的查询参数里取操作秘钥（操作确认框会把 actionKey 带在 URL 上）
 * @param {string} url
 * @returns {string|null}
 */
function extractActionKey(url) {
    try {
        return new URL(String(url || ""), window.location.href).searchParams.get("actionKey") || null;
    } catch (e) {
        return null;
    }
}

/**
 * 去掉地址里的 actionKey 参数：
 * 秘钥只在本地当「预设秘钥」参与换取令牌，绝不随请求发出，
 * 否则会进浏览器历史、Referer、反向代理日志和后端 operations.log。
 * @param {string} url
 * @returns {string}
 */
function stripActionKeyParam(url) {
    const s = String(url || "");
    if (s.indexOf("actionKey") < 0) return s;
    return s
        .replace(/([?&])actionKey=[^&#]*/g, "$1")
        .replace(/\?&/g, "?")
        .replace(/&&+/g, "&")
        .replace(/[?&]+(?=#|$)/, "");
}

/**
 * 从参数对象里摘出 actionKey（GET 会拼进 URL、POST 会进请求体，两者都不该上线）
 * @param {Object} params
 * @returns {{presetKey: string, params: Object, changed: boolean}}
 */
function pickActionKey(params) {
    const result = {presetKey: "", params: params, changed: false};
    if (!params || typeof params !== "object" || Array.isArray(params)) return result;
    if (!Object.prototype.hasOwnProperty.call(params, "actionKey")) return result;
    const copy = Object.assign({}, params);
    result.presetKey = copy.actionKey ? String(copy.actionKey) : "";
    delete copy.actionKey;
    result.params = copy;
    result.changed = true;
    return result;
}

/**
 * 带令牌的 fetch，按接口规则决定行为（与后端三级鉴权对应）：
 *   public  ：直接匿名请求，不带头、永不弹框
 *   normal  ：带普通令牌（公开接口自动获取）；被 403 时先换普通令牌，
 *             仍不够再升级秘钥令牌（有 actionKey 静默换，没有才弹秘钥框）
 *   private ：直接确保秘钥令牌再发；令牌被拒→重新换一次
 * 用户在任何一次验证框点 ✕/取消 → 抛 cancelled，调用方中止操作，不再回退请求。
 * @param {string} url
 * @param {RequestInit} [options]
 * @param {string} [authMode] 显式指定 public | normal | private，省略则按规则表匹配
 * @param {string} [presetKey] 调用方已收集到的操作秘钥（只在本地参与换令牌，不上传）
 * @returns {Promise<Response>}
 */
async function authFetch(url, options, authMode, presetKey) {
    options = options || {};
    // 安全：URL 上的 actionKey 只当预设秘钥用，发出去之前摘掉
    const preset = presetKey || extractActionKey(url);
    if (preset) url = stripActionKeyParam(url);
    let mode = resolveApiAuthMode(url, authMode);
    const exec = async function (token) {
        const headers = Object.assign({}, options.headers || {});
        if (token) headers["Authorization"] = "Bearer " + token;
        return fetch(url, Object.assign({}, options, {headers: headers}));
    };
    const needAuth = function (res) {
        return res.status === 401 || res.status === 403;
    };

    // 0) 可选秘钥：有有效秘钥令牌就直接带；令牌过期但记住着秘钥时静默续期。
    //    两种情况都不弹验证框，续期失败才退回普通请求（后端按 needDesensitize 返回脱敏数据）
    if (mode === API_AUTH_MODE.OPTIONAL_SECRET) {
        let secret = isTokenValid(TOKEN_KIND.SECRET) ? readToken(TOKEN_KIND.SECRET).token : null;
        if (!secret) {
            let remembered = "";
            try {
                remembered = (window.localStorage && window.localStorage.getItem("actionKey")) || "";
            } catch (e) {
                remembered = "";
            }
            if (remembered || preset) {
                try {
                    secret = await ensureSecretToken(false, preset || undefined);
                } catch (e) {
                    secret = null;
                }
            }
        }
        if (secret) {
            const res = await exec(secret);
            if (!needAuth(res)) {
                markSecretVerified();
                return res;
            }
            clearToken(TOKEN_KIND.SECRET);
        }
        mode = API_AUTH_MODE.NORMAL;
    }

    // 1) 公开接口：不带头、不走鉴权流程
    if (mode === API_AUTH_MODE.PUBLIC) {
        return exec(null);
    }

    // 2) 私密接口：先用秘钥令牌，被拒则清掉重换一次
    if (mode === API_AUTH_MODE.PRIVATE) {
        // 操作确认框刚输入的秘钥已经摘到 preset 里，直接拿它换令牌，避免二次弹框
        let token = isTokenValid(TOKEN_KIND.SECRET) ? readToken(TOKEN_KIND.SECRET).token : null;
        if (!token) token = await ensureSecretToken(false, preset || undefined);
        const res = await exec(token);
        if (!needAuth(res)) {
            // 私密操作已用秘钥令牌成功执行，说明本次会话确实持有有效秘钥：
            // 允许面板展示真实值，避免用户“验证/操作过后还要再输一次秘钥”
            markSecretVerified();
            return res;
        }
        clearToken(TOKEN_KIND.SECRET);
        const retry = await exec(await ensureSecretToken(true, preset || undefined));
        if (!needAuth(retry)) markSecretVerified();
        return retry;
    }

    // 3) 普通接口：普通令牌即可，普通令牌不够再升级秘钥令牌
    let token = null;
    try {
        token = await ensurePublicToken(false);
    } catch (e) {
        // 被拉黑：匿名请求也一样换不到令牌，直接中断，别把 401/403 噪音放大
        if (e && e.blocked) throw e;
        // 普通令牌签发失败（服务端关闭了公开签发/网络异常）不阻断：匿名先试，403 再升级
        console.warn("[token] 普通令牌获取失败：", e && e.message ? e.message : e);
    }
    let res = await exec(token);
    if (!needAuth(res)) return res;

    // 令牌可能失效（如后端重启换了签名密钥）：清掉重新换普通令牌再试一次
    if (token) {
        clearToken(TOKEN_KIND.NORMAL);
        try {
            token = await ensurePublicToken(true);
        } catch (e) {
            if (e && e.blocked) throw e;
            token = null;
        }
        res = await exec(token);
        if (!needAuth(res)) return res;
    }

    // 普通令牌仍不够（该接口实际是私密接口）：升级秘钥令牌
    const secret = await ensureSecretToken(false, preset || undefined);
    res = await exec(secret);
    if (!needAuth(res)) return res;
    clearToken(TOKEN_KIND.SECRET);
    return exec(await ensureSecretToken(true, preset || undefined));
}

/**
 * 公开只读 fetch：先不带令牌直接请求（陌生人也能看到页面数据）
 * 若后端把该接口划成普通/私密（返回 403），自动退回带令牌请求
 * @param {string} url
 * @param {RequestInit} [options]
 * @returns {Promise<Response>}
 */
async function publicFetch(url, options) {
    const mode = resolveApiAuthMode(url);
    // 规则表里明确标 public 的接口：就是纯匿名，不升级鉴权
    if (mode === API_AUTH_MODE.PUBLIC) {
        return fetch(url, options || {});
    }
    // 可选秘钥接口不能先匿名试：匿名请求只能拿到脱敏数据（NORMAL 级就放行），
// 这时按 403 升级的逻辑永远不会触发。直接走可选秘钥解析，验证过就带秘钥令牌。
    // （同源 Cookie 会话已下线，匿名请求现在会直接 403，但这里仍然按需先带秘钥，
    //   避免陌生人模板下多发一次"先脱敏再重取"的往返）
    if (mode === API_AUTH_MODE.OPTIONAL_SECRET) {
        return authFetch(url, options, mode);
    }
    const res = await fetch(url, options || {});
    if (res.status === 401 || res.status === 403) {
        return authFetch(url, options);
    }
    return res;
}

// 无法带请求头的地址（<a>/<img>/<video>）用查询参数携带令牌：
// 录制文件属私密接口，优先秘钥令牌；只拿到普通令牌时也带上，服务端会明确拒绝
function withApiToken(url) {
    // 文件 URL 要比接口请求留更多余量（长视频可能播很久），优先用 media 档阈值
    const mediaMinLeft = typeof window.API_TOKEN_MEDIA_MIN_LEFT === "number"
        ? window.API_TOKEN_MEDIA_MIN_LEFT
        : 5 * 60 * 1000;
    const pick = function (kind) {
        const t = readToken(kind);
        return (t.token && t.exp - Date.now() > mediaMinLeft) ? t.token : null;
    };
    const token = pick(TOKEN_KIND.SECRET) || pick(TOKEN_KIND.NORMAL);
    if (!token) return url;
    return url + (url.indexOf("?") > -1 ? "&" : "?") + "token=" + encodeURIComponent(token);
}

// 单页（如抖音作品解析）没有加载 RoomAction.js 时的兜底秘钥输入；
// 首页会由 RoomAction.js 覆盖为统一的「操作验证」弹窗
if (typeof window.promptActionKey !== "function") {
    window.promptActionKey = function () {
        if (!window.UI) {
            return Promise.resolve(window.prompt("请输入操作秘钥（设备标识 ID）"))
                .then(function (value) { return value && value.trim() ? value.trim() : null; });
        }
        return UI.prompt("请输入操作秘钥（设备标识 ID）", {
            title: "操作验证",
            placeholder: "设备标识 ID",
            required: true,
            requiredMessage: "操作秘钥不能为空",
            strong: true
        }).then(function (value) {
            return value ? value.trim() : null;
        });
    };
}

/**
 * 安全格式化时间：无效/空值返回“未知”，避免出现 Invalid Date
 * @param {number|string|Date} value
 * @returns {string}
 */
function formatDateSafe(value) {
    if (value === null || value === undefined || value === "" || value === 0) {
        return "未知";
    }
    const date = value instanceof Date ? value : new Date(value);
    if (isNaN(date.getTime())) return "未知";
    return formatDate(date);
}

//统一提示/确认：优先使用自绘 UI，脚本未加载时退回原生弹窗
function notifyDialog(message, opts) {
    if (window.UI) return UI.alert(message, opts);
    window.alert(message);
}

function confirmDialog(message, opts) {
    if (window.UI) return UI.confirm(message, opts);
    return Promise.resolve(window.confirm(message));
}

/* ---------------- 来源 IP 被拉黑：全局横幅 + 一次性提示 ---------------- */

let ipBlockedNoticeAt = 0;

/**
 * 页面顶部红色横幅：解释「为什么所有操作都失败」，并提供重试入口。
 * 重复命中只更新文案，不重复创建节点。
 */
function showIpBlockedBanner(ip, message) {
    try {
        let el = document.getElementById("ipBlockedBanner");
        if (!el) {
            el = document.createElement("div");
            el.id = "ipBlockedBanner";
            el.style.cssText = "position:fixed;left:0;right:0;top:0;z-index:99998;display:flex;align-items:center;gap:10px;" +
                "background:#dc2626;color:#fff;font-size:13px;line-height:1.5;padding:8px 12px;" +
                "box-shadow:0 2px 10px rgba(0,0,0,.2);";
            el.innerHTML =
                '<i class="fa fa-ban" style="flex:none;"></i>' +
                '<span id="ipBlockedBannerText" style="flex:1;min-width:0;"></span>' +
                '<button type="button" id="ipBlockedRetry" style="flex:none;background:rgba(255,255,255,.18);' +
                'border:1px solid rgba(255,255,255,.5);color:#fff;border-radius:6px;padding:2px 10px;font-size:12px;cursor:pointer;">重试</button>' +
                '<button type="button" id="ipBlockedClose" style="flex:none;background:transparent;border:0;color:#fff;' +
                'font-size:18px;line-height:1;cursor:pointer;">×</button>';
            const retry = el.querySelector("#ipBlockedRetry");
            retry.addEventListener("click", function () {
                retry.disabled = true;
                retry.textContent = "重试中…";
                // 清掉「拉黑记忆」后整页重载，重新走一次签发
                if (typeof window.clearIpBlocked === "function") window.clearIpBlocked();
                window.location.reload();
            });
            el.querySelector("#ipBlockedClose").addEventListener("click", function () {
                el.remove();
                if (document.body.dataset.ipBannerPad) {
                    document.body.style.paddingTop = "";
                    delete document.body.dataset.ipBannerPad;
                }
            });
            document.body.appendChild(el);
            // 顶部横幅会盖住页面头部，补一段上边距；关闭时还原
            if (!document.body.dataset.ipBannerPad) {
                document.body.dataset.ipBannerPad = "1";
                const current = parseFloat(window.getComputedStyle(document.body).paddingTop) || 0;
                document.body.style.paddingTop = (current + 38) + "px";
            }
        }
        const textEl = document.getElementById("ipBlockedBannerText");
        if (textEl) {
            textEl.textContent = message || ("当前 IP" + (ip ? "（" + ip + "）" : "") + " 已被限制获取令牌，页面上的操作都会失败。");
        }
    } catch (e) {
        // 横幅只是提示，异常不影响请求流程
    }
}

window.showIpBlockedBanner = showIpBlockedBanner;

/**
 * 被拉黑时统一提示：横幅常驻，弹窗 5 分钟最多一次，避免轮询把它刷成连环弹窗
 */
function notifyIpBlockedOnce(error) {
    const ip = (error && error.ip) || "";
    const brief = "当前 IP" + (ip ? "（" + ip + "）" : "") + " 已被限制获取令牌，页面上的操作都会失败。";
    showIpBlockedBanner(ip, brief);
    const now = Date.now();
    if (now - ipBlockedNoticeAt < 5 * 60 * 1000) return;
    ipBlockedNoticeAt = now;
    notifyDialog(brief + " 解除方式：在服务端用 127.0.0.1 打开「令牌管理 → IP 黑名单」移除该规则，再点页面顶部的「重试」。",
        {title: "访问受限", tone: "danger"});
}

//发起GET请求
/**
 * @param {string} path 接口路径（如 "action/monitor"）
 * @param {Object} [params] URL 参数
 * @param {number} [timeoutMs] 超时毫秒，默认 10000
 * @param {string} [authMode] 鉴权模式 public | normal | private，省略则按接口规则表匹配
 */
async function getRequest(path, params, timeoutMs, authMode) {
    const limit = typeof timeoutMs === "number" && timeoutMs > 0 ? timeoutMs : 10000;
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), limit); // 默认 10 秒，可按接口放宽
    try {
        // 安全：参数里的 actionKey 只当预设秘钥用，不拼进 URL
        let preset = "";
        const picked = pickActionKey(params);
        if (picked.changed) {
            preset = picked.presetKey;
            params = picked.params;
        }
        let requestParam = "";
        if (params) {
            const query = objectToUrlParams(params);
            if (query) requestParam = `?${query}`;
        }
        path = path.startsWith("/") ? path.substring(1) : path;
        let root = window.MainUrl ? window.MainUrl : "";
        let url = `${root}${path}${requestParam}`;
        // 跨站访问带 Bearer 令牌；鉴权模式按接口规则表决定（也可由 authMode 显式指定）
        const res = await authFetch(url, {
            signal: controller.signal,
            method: "GET",
            // 同源时仍可携带 Cookie 会话（跨站浏览器会自动忽略）
            credentials: "include"
        }, authMode, preset || undefined);
        if (res.status === 401 || res.status === 403) {
            throw new Error("鉴权失败，请重新输入操作秘钥");
        }
        if (!res.ok) {
            throw new Error(`网络响应错误: ${res.status} ${res.statusText}`);
        }
        const desensitizedHeader = res.headers.get("X-LMR-Desensitized");
        const mockData = await res.json();
        if (desensitizedHeader !== null && mockData && typeof mockData === "object") {
            mockData.desensitized = desensitizedHeader === "true";
        }
        console.log(path + "获取的数据:", mockData);
        return mockData;
    } catch (error) {
        // 来源 IP 被拉黑属于不可恢复错误：横幅常驻 + 只提示一次，不进「请求失败」那段
        if (error && error.blocked) {
            notifyIpBlockedOnce(error);
            throw error;
        }
        // 用户在「操作验证」弹窗里点了 ✕/取消：明确告知本次操作没执行，不再发请求
        if (error && error.cancelled) {
            console.warn("[request] 已取消操作秘钥验证，本次请求未发送");
            notifyDialog("已取消操作秘钥验证，本次操作未执行", {title:"操作未执行"});
            throw error;
        }
        let errorMessage = "请求失败";
        let timeoutError = null;
        if (error.name === "AbortError") {
            // 浏览器对 abort 的默认 message 是「signal is aborted without reason」，这里换成可读文案
            errorMessage = `请求超时（${Math.round(limit / 1000)} 秒），请检查后端服务是否可达`;
            timeoutError = new Error(errorMessage);
            timeoutError.name = "TimeoutError";
            timeoutError.timeout = true;
        } else if (error.message) {
            errorMessage = error.message;
        }
        console.error(errorMessage, error);
        notifyDialog("请求失败 - " + errorMessage, {title:"请求失败", tone:"danger"});
        throw timeoutError || error; // 抛出给调用方处理
    } finally {
        // 无论成功失败，都清除定时器，防止内存残留
        clearTimeout(timeoutId);
    }
}

/**
 * 通用的“可选秘钥”GET 请求：
 * - 本次会话验证过操作秘钥且秘钥令牌有效时，静默带秘钥令牌，后端 needDesensitize=false；
 * - 未验证 / 令牌过期 / 秘钥被拒时自动退回普通请求，后端保持脱敏，不会弹验证框。
 * 返回值里的 msg.desensitized 表示后端实际是否脱敏（来自 X-LMR-Desensitized 响应头）。
 *
 * @param {string} path 接口路径
 * @param {Object} [params] URL 参数
 * @param {number} [timeoutMs] 超时毫秒
 * @returns {Promise<Object>}
 */
async function getOptionalSecretRequest(path, params, timeoutMs) {
    return getRequest(path, params, timeoutMs, API_AUTH_MODE.OPTIONAL_SECRET);
}

//发起POST请求
/**
 * @param {string} path 接口路径（如 "action/record"）
 * @param {Object} [params] JSON 请求体
 * @param {number} [timeoutMs] 超时毫秒，默认 10000
 * @param {string} [authMode] 鉴权模式 public | normal | private，省略则按接口规则表匹配
 */
async function postRequest(path, params, timeoutMs, authMode) {
    const limit = typeof timeoutMs === "number" && timeoutMs > 0 ? timeoutMs : 10000;
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), limit); // 默认 10 秒，可按接口放宽
    try {
        // 处理接口路径
        path = path.startsWith("/") ? path.slice(1) : path;
        const root = window.MainUrl ?? "";
        const url = `${root}${path}`;

        // 安全：请求体里的 actionKey 只当预设秘钥用，不发给服务端
        let preset = "";
        const picked = pickActionKey(params);
        if (picked.changed) {
            preset = picked.presetKey;
            params = picked.params;
        }

        // 只序列化一次参数
        let body;
        if (params !== undefined && params !== null) {
            body = JSON.stringify(params);
        }

        const res = await authFetch(url, {
            signal: controller.signal,
            method: "POST",
            // 同源时仍可携带 Cookie 会话（跨站浏览器会自动忽略）
            credentials: "include",
            headers: {
                "Content-Type": "application/json"
            },
            body
        }, authMode, preset || undefined);

        if (res.status === 401 || res.status === 403) {
            throw new Error("鉴权失败，请重新输入操作秘钥");
        }
        if (!res.ok) {
            throw new Error(`网络响应错误: ${res.status} ${res.statusText}`);
        }

        const desensitizedHeader = res.headers.get("X-LMR-Desensitized");
        const mockData = await res.json();
        if (desensitizedHeader !== null && mockData && typeof mockData === "object") {
            mockData.desensitized = desensitizedHeader === "true";
        }
        console.log(path + "获取的数据:", mockData);
        return mockData;
    } catch (error) {
        // 来源 IP 被拉黑属于不可恢复错误：横幅常驻 + 只提示一次，不进「请求失败」那段
        if (error && error.blocked) {
            notifyIpBlockedOnce(error);
            throw error;
        }
        // 用户在「操作验证」弹窗里点了 ✕/取消：明确告知本次操作没执行，不再发请求
        if (error && error.cancelled) {
            console.warn("[request] 已取消操作秘钥验证，本次请求未发送");
            notifyDialog("已取消操作秘钥验证，本次操作未执行", {title:"操作未执行"});
            throw error;
        }
        let errorMessage = "请求失败";
        let timeoutError = null;
        if (error.name === "AbortError") {
            // 浏览器对 abort 的默认 message 是「signal is aborted without reason」，这里换成可读文案
            errorMessage = `请求超时（${Math.round(limit / 1000)} 秒），请检查后端服务是否可达`;
            timeoutError = new Error(errorMessage);
            timeoutError.name = "TimeoutError";
            timeoutError.timeout = true;
        } else if (error.message) {
            errorMessage = error.message;
        }
        console.error(errorMessage, error);
        notifyDialog("请求失败 - " + errorMessage, {title:"请求失败", tone:"danger"});
        throw timeoutError || error; // 抛出给调用方处理
    } finally {
        // 无论成功失败，都清除定时器，防止内存残留
        clearTimeout(timeoutId);
    }
}

//将对象转为请求参数
function objectToUrlParams(obj) {
    if (obj === null || typeof obj !== "object") {
        return "";
    }

    const searchParams = new URLSearchParams();
    for (const key in obj) {
        if (!obj.hasOwnProperty(key)) continue;

        const value = obj[key];
        if (value === undefined || value === null) continue;

        // 直接 append 键值对，内部会自动编码
        searchParams.append(key, value);
    }

    // 转换为查询字符串（已包含编码）
    return searchParams.toString();
}

// 数字格式化（如10000 -> 10,000或10万）
function formatNumber(num) {
    if (!num && num !== 0) return "0";
    // 处理字符串类型的数字
    if (typeof num === "string") {
        if (num.indexOf("万") > 0) {
            return num;
        }
        num = parseInt(num);
        if (isNaN(num)) return num;
    }

    if (num >= 1000000) {
        return (num / 1000000).toFixed(1) + "百万";
    } else if (num >= 10000) {
        return (num / 10000).toFixed(1) + "万";
    } else if (num >= 1000) {
        return num.toLocaleString();
    }
    return num;
}

// 数字变化动画
function updateCounter(elementId, targetValue) {
    const element = document.getElementById(elementId);
    if (!element) return;

    const startValue = parseInt(element.textContent) || 0;
    const duration = 500; // 动画持续时间（毫秒）
    const frameDuration = 16; // 每帧持续时间（约16ms = 60fps）
    const totalFrames = Math.round(duration / frameDuration);
    let frame = 0;

    const counter = setInterval(() => {
        frame++;
        const progress = frame / totalFrames;
        const currentValue = Math.round(
            startValue + (targetValue - startValue) * progress
        );

        element.textContent = currentValue;

        if (frame === totalFrames) {
            clearInterval(counter);
            element.textContent = targetValue; // 确保最终值正确
        }
    }, frameDuration);
}

// 提取日期格式化函数
function formatDate(date) {
    return date
        .toLocaleString("zh-CN", {
            year: "numeric",
            month: "2-digit",
            day: "2-digit",
            hour: "2-digit",
            minute: "2-digit",
            second: "2-digit",
        })
        .replace(/\//g, "-");
}

// 格式化文件大小
function formatFileSize(bytes) {
    if (isNaN(bytes)) return bytes;
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB', "TB"];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(2)) + ' ' + sizes[i];
}

/**
 * 防抖函数
 * 频繁触发时，延迟执行目标函数；支持立即执行模式，适用于搜索输入、按钮防重复点击等场景
 * @param {Function} func - 需要防抖处理的目标函数
 * @param {number} wait - 防抖等待延迟时间，单位：毫秒
 * @param {boolean} [immediate=false] - 是否立即执行
 *        false：延迟执行，停止触发后等待 wait ms 再执行函数（搜索输入推荐）
 *        true：首次触发立即执行，后续 wait ms 内重复触发全部拦截（提交按钮防重复点击推荐）
 * @returns {Function} 包装后的防抖函数，自带 cancel 取消方法
 */
function debounce(func, wait, immediate) {
    // 闭包存储定时器标识，持久保存不会随每次调用销毁
    let timer;
    // 保存原函数执行返回值（immediate模式下可获取返回结果）
    let result;

    /**
     * 防抖包装执行函数
     * @returns {*} 原函数执行返回值（仅immediate模式同步执行时有效）
     */
    const debounced = function () {
        // 保存事件上下文this（DOM绑定事件时指向触发元素）
        const context = this;
        // 保存调用时传入的全部参数（如event事件对象）
        const args = arguments;

        // 核心防抖逻辑：存在未完成定时器则清空，重新计时
        if (timer) clearTimeout(timer);

        // 立即执行模式
        if (immediate) {
            // timer为空代表无冷却计时，判定为首次触发，可以执行函数
            const callNow = !timer;
            // 创建冷却定时器，等待wait毫秒后重置timer标识，解除冷却
            timer = setTimeout(() => {
                timer = null;
            }, wait);
            // 满足首次触发条件，同步执行原函数并缓存返回值
            if (callNow) result = func.apply(context, args);
        } else {
            // 延迟执行模式：停止触发wait毫秒后再执行原函数
            timer = setTimeout(() => {
                result = func.apply(context, args);
            }, wait);
        }
        // 返回原函数执行结果
        return result;
    };

    /**
     * 取消防抖，清空定时器、重置状态
     * 使用场景：组件销毁、弹窗关闭、页面跳转，防止定时器延迟执行产生异常逻辑
     */
    debounced.cancel = function () {
        clearTimeout(timer);
        timer = null;
    };

    return debounced;
}

/**
 * 复制文本到剪贴板
 * @param {string} text
 * @returns {Promise<boolean>}
 */
async function copyToClipboard(text) {
    if (!text) return false;
    try {
        await navigator.clipboard.writeText(text);
        console.log("已复制：", text);
        return true;
    } catch (err) {
        console.error("复制失败", err);
        // 降级方案，兼容老浏览器
        const input = document.createElement('input');
        input.value = text;
        document.body.appendChild(input);
        input.select();
        document.execCommand('copy');
        document.body.removeChild(input);
        return true;
    }
}