/**
 * 令牌管理面板：展示已签发令牌列表，支持「单点吊销」和「吊销全部」。
 * - ver：签发时写入版本号，吊销全部把版本 +1，此前所有令牌立即失效；
 * - jti：每个令牌唯一，单点吊销只让指定令牌失效，可精确到某一台设备。
 * 接口（均为私密，需要秘钥令牌）：action/tokenStatus、action/tokenList、action/revokeAllTokens、action/revokeToken
 */
(function () {
    var state = {
        status: null,
        tokens: [],
        tokenFilter: "",
        // 列表默认只显示还能用的令牌；已吊销/已过期/旧版本的记录要点开关才出来
        showDead: false,
        currentJti: "",
        payload: null,
        blacklist: [],
        blacklistStats: null,
        selfIp: "",
        busy: false
    };

    function root() {
        return document.getElementById("tokenAdminRoot");
    }

    /** 本地解析当前秘钥令牌的载荷，只用于展示，不参与任何判断 */
    function readSecretPayload() {
        try {
            if (typeof readToken !== "function" || typeof TOKEN_KIND === "undefined") return null;
            var stored = readToken(TOKEN_KIND.SECRET);
            if (!stored || !stored.token) return null;
            var part = stored.token.split(".")[1];
            if (!part) return null;
            var padded = part.replace(/-/g, "+").replace(/_/g, "/");
            while (padded.length % 4) padded += "=";
            return JSON.parse(atob(padded));
        } catch (e) {
            return null;
        }
    }

    function fmtTime(sec) {
        var n = Number(sec || 0);
        if (!n) return "-";
        try {
            return new Date(n * 1000).toLocaleString("zh-CN", {hour12: false});
        } catch (e) {
            return "-";
        }
    }

    /** 剩余时间：只写到分钟，超过一天写天 */
    function fmtLeft(sec) {
        var n = Number(sec || 0);
        if (n <= 0) return "已过期";
        if (n >= 86400) return Math.floor(n / 86400) + " 天 " + Math.floor((n % 86400) / 3600) + " 小时";
        if (n >= 3600) return Math.floor(n / 3600) + " 小时 " + Math.floor((n % 3600) / 60) + " 分";
        return Math.max(1, Math.floor(n / 60)) + " 分钟";
    }

    /** jti 太长，列表里只显示首尾，完整值放 title */
    function shortJti(jti) {
        var s = String(jti || "");
        if (s.length <= 14) return s;
        return s.slice(0, 8) + "…" + s.slice(-4);
    }

    function statCard(label, value, sub, cls) {
        return '<div class="rounded-xl border border-gray-200 bg-white px-3 py-2.5">' +
            '<p class="text-[11px] text-gray-500 mb-1">' + escapeHtml(label) + '</p>' +
            '<p class="text-base font-semibold break-all ' + (cls || "text-gray-800") + '">' + value + '</p>' +
            (sub ? '<p class="text-[11px] text-gray-400 mt-0.5">' + escapeHtml(sub) + '</p>' : '') +
            '</div>';
    }

    function tokenRow(t) {
        var selfJti = (state.payload && state.payload.jti) || state.currentJti;
        var isSelf = !!selfJti && selfJti === t.jti;
        var dead = isDeadToken(t);

        var badge = t.typ === "api"
            ? '<span class="px-1.5 py-0.5 rounded bg-indigo-100 text-indigo-700">秘钥</span>'
            : '<span class="px-1.5 py-0.5 rounded bg-gray-200 text-gray-600">普通</span>';

        var flags = "";
        if (isSelf) flags += '<span class="px-1.5 py-0.5 rounded bg-blue-50 text-blue-600">本机</span>';
        if (t.revoked) flags += '<span class="px-1.5 py-0.5 rounded bg-red-50 text-red-600">已吊销</span>';
        else if (t.expired) flags += '<span class="px-1.5 py-0.5 rounded bg-gray-100 text-gray-500">已过期</span>';
        else if (t.staleVersion) flags += '<span class="px-1.5 py-0.5 rounded bg-amber-50 text-amber-600">旧版本</span>';
        else flags += '<span class="px-1.5 py-0.5 rounded bg-green-50 text-green-600">有效</span>';

        var ua = t.ua ? escapeHtml(String(t.ua)) : "";
        var ip = t.ip ? escapeHtml(String(t.ip)) : "-";

        var btn = '<button type="button" data-revoke-jti="' + escapeHtml(t.jti) + '" data-revoke-exp="' + Number(t.exp || 0) + '"' +
            (dead ? ' disabled' : '') +
            ' class="shrink-0 px-2.5 py-1 rounded-lg text-xs ' +
            (dead ? 'bg-gray-100 text-gray-400 cursor-not-allowed' :
                'bg-gray-800 text-white hover:bg-gray-900 disabled:opacity-60') + '">' +
            (dead ? "已失效" : "吊销") + '</button>';

        return '<div class="flex items-start gap-2 px-3 py-2 border-b border-gray-100 last:border-b-0' +
            (dead ? ' opacity-65' : '') + '">' +
            '<div class="flex-1 min-w-0">' +
            '<div class="flex items-center gap-1.5 flex-wrap text-[11px]">' + badge +
            '<span class="font-mono text-gray-700" title="' + escapeHtml(t.jti) + '">' + escapeHtml(shortJti(t.jti)) + '</span>' +
            flags + '</div>' +
            '<div class="text-[11px] text-gray-500 mt-1">签发 ' + escapeHtml(fmtTime(t.iat)) +
            ' · 剩余 ' + escapeHtml(fmtLeft(t.leftSec)) +
            ' · ' + ip + '</div>' +
            (ua ? '<div class="text-[11px] text-gray-400 truncate mt-0.5" title="' + ua + '">' + ua + '</div>' : '') +
            '</div>' + btn +
            '</div>';
    }

    /** 失效判定：已吊销 / 已过期 / 旧版本，tokenRow 与列表过滤共用一份，避免两处漂移 */
    function isDeadToken(t) {
        return !!(t.revoked || t.expired || t.staleVersion);
    }

    /**
     * 列表过滤：默认只留还能用的令牌，失效记录由「含已失效」开关控制；
     * 在此基础上再按 jti / IP / UA / 类型做关键字匹配。顺序仍由后端决定。
     */
    function filterTokens(list) {
        var showDead = !!state.showDead;
        var q = String(state.tokenFilter || "").trim().toLowerCase();
        return list.filter(function (t) {
            if (!showDead && isDeadToken(t)) return false;
            if (!q) return true;
            var kind = t.typ === "api" ? "秘钥 api secret" : "普通 public";
            var hay = [t.jti, t.ip, t.ua, kind].join(" ").toLowerCase();
            return hay.indexOf(q) >= 0;
        });
    }

    /**
     * 列表区 HTML：初始渲染、输入过滤、切换开关共用。
     * 只换这块 innerHTML，不重绘整个面板，输入框和复选框才不会失焦/回弹。
     */
    function tokenListHtml() {
        var all = state.tokens || [];
        var list = filterTokens(all);
        if (list.length) return list.map(tokenRow).join("");
        if (!all.length) {
            return '<div class="px-3 py-6 text-center text-xs text-gray-400">暂无记录（重启前签发的令牌不会出现在这里）</div>';
        }
        var keyword = String(state.tokenFilter || "").trim();
        if (!keyword) {
            // 数据还在，只是失效记录被藏起来了：说清楚去哪儿看，别让人以为列表丢了东西
            var hidden = all.filter(isDeadToken).length;
            return '<div class="px-3 py-6 text-center text-xs text-gray-400">当前没有可用的令牌' +
                (hidden > 0 ? '，另有 ' + hidden + ' 条已失效记录已隐藏（勾选「含已失效」可查看）' : '') +
                '</div>';
        }
        return '<div class="px-3 py-6 text-center text-xs text-gray-400">没有匹配「' +
            escapeHtml(keyword) + '」的令牌</div>';
    }

    /** 黑名单一行 */
    function blackRow(b) {
        var dead = !!b.expired;
        var leftText = b.permanent ? "永久" : (b.expired ? "已过期" : "剩余 " + fmtLeft(b.leftSec));
        var leftCls = b.permanent ? "bg-red-50 text-red-600" : (b.expired ? "bg-gray-100 text-gray-500" : "bg-amber-100 text-amber-700");
        return '<div class="flex items-start gap-2 px-3 py-2 border-b border-gray-100 last:border-b-0' +
            (dead ? ' opacity-60' : '') + '">' +
            '<div class="flex-1 min-w-0">' +
            '<div class="flex items-center gap-1.5 flex-wrap">' +
            '<span class="font-mono text-[11px] text-gray-800">' + escapeHtml(b.rule) + '</span>' +
            '<span class="px-1.5 py-0.5 rounded text-[10px] ' + leftCls + '">' + escapeHtml(leftText) + '</span>' +
            '</div>' +
            '<div class="text-[11px] text-gray-500 mt-0.5">' + escapeHtml(b.reason || "无备注") +
            ' · 添加 ' + escapeHtml(fmtTime(Math.round(Number(b.createdAt || 0) / 1000))) +
            ' · 来自 ' + escapeHtml(b.addedBy || "-") + '</div>' +
            '</div>' +
            '<button type="button" data-unblock-ip="' + escapeHtml(b.rule) + '" ' +
            'class="shrink-0 px-2.5 py-1 rounded-lg border border-gray-300 text-xs text-gray-600 hover:bg-gray-50">解除</button>' +
            '</div>';
    }

    function render() {
        var el = root();
        if (!el) return;
        var s = state.status || {};
        var p = state.payload;
        var html = "";

        html += '<div class="grid grid-cols-2 md:grid-cols-4 gap-3 mb-3">' +
            statCard("令牌版本", "v" + Number(s.version || 0), "吊销全部后 +1") +
            statCard("有效令牌", Number(s.issuedCount || 0) + " 个", "可单点吊销") +
            statCard("已吊销 jti", Number(s.revokedCount || 0) + " 个", "单点失效中的令牌") +
            statCard("注册表", s.persisted ? "已落盘" : "仅内存",
                s.registryFile ? String(s.registryFile).split(/[\\/]/).pop() : "-",
                s.persisted ? "text-green-600" : "text-amber-600") +
            '</div>';

        if (p) {
            var left = Math.max(0, Math.round(Number(p.exp || 0) - Date.now() / 1000));
            html += '<div class="rounded-xl border border-gray-200 bg-gray-50/60 px-4 py-3 mb-3 text-xs leading-6">' +
                '<div class="flex flex-wrap items-center gap-2 mb-1">' +
                '<span class="text-gray-500">当前秘钥令牌</span>' +
                '<span class="px-1.5 py-0.5 rounded bg-gray-200 text-gray-700">' +
                (p.typ === "api" ? "秘钥" : "普通") + '</span>' +
                '<span class="text-gray-400">ver ' + escapeHtml(String(p.ver === undefined ? 0 : p.ver)) + '</span>' +
                '<span class="text-gray-400">剩余 ' + Math.floor(left / 60) + ' 分钟</span>' +
                '</div>' +
                '<div><span class="text-gray-400">jti：</span>' +
                '<span class="break-all font-mono text-[11px] text-gray-700">' + escapeHtml(p.jti || "（旧令牌没有 jti）") + '</span></div>' +
                '<div><span class="text-gray-400">到期：</span>' + escapeHtml(fmtTime(p.exp)) + '</div>' +
                '</div>';
        } else {
            html += '<div class="rounded-xl border border-gray-200 bg-gray-50/60 px-4 py-3 mb-3 text-xs text-gray-500">' +
                '本地没有可用的秘钥令牌，或令牌已被吊销；刷新页面后会重新走验证。</div>';
        }

        // ---- 已签发令牌列表：单点吊销的「目标选择器」
        html += '<div class="rounded-xl border border-gray-200 bg-white mb-3">' +
            '<div class="flex items-center justify-between gap-2 px-3 py-2 border-b border-gray-100">' +
            '<div class="min-w-0"><p class="text-sm font-semibold text-gray-800">已签发令牌</p>' +
            '<p class="text-[11px] text-gray-500 mt-0.5">默认只显示还能用的，秘钥优先、剩余时间长的排前面</p></div>' +
            '<div class="flex items-center gap-2 shrink-0">' +
            '<label class="flex items-center gap-1 text-[11px] text-gray-500 cursor-pointer select-none whitespace-nowrap" ' +
            'title="勾选后显示已吊销、已过期和旧版本的记录">' +
            '<input id="tokenShowDead" type="checkbox"' + (state.showDead ? ' checked' : '') +
            ' class="w-3 h-3 cursor-pointer">含已失效</label>' +
            '<input id="tokenSearchInput" type="text" autocomplete="off" value="' + escapeHtml(state.tokenFilter || "") + '" ' +
            'class="w-36 sm:w-56 px-2.5 py-1 rounded-lg border border-gray-300 text-xs bg-white" ' +
            'placeholder="搜索 jti / IP / UA / 类型">' +
            '<button type="button" id="tokenRefreshBtn" class="px-2.5 py-1 rounded-lg border border-gray-300 text-xs text-gray-600 hover:bg-gray-50">刷新</button>' +
            '</div>' +
            '</div>' +
            '<div class="max-h-72 overflow-auto" id="tokenListBox">' + tokenListHtml() + '</div>' +
            '</div>';

        // ---- IP 黑名单：拉黑后该来源拿不到新令牌
        var bl = state.blacklist || [];
        var blStats = state.blacklistStats || {};
        html += '<div class="rounded-xl border border-amber-200 bg-amber-50/50 px-4 py-3 mb-3">' +
            '<div class="flex items-start justify-between gap-2">' +
            '<div>' +
            '<p class="text-sm font-semibold text-amber-800">IP 黑名单</p>' +
            '<p class="text-[11px] text-amber-700/80 leading-5 mt-0.5">被拉黑的来源<strong>无法获取令牌</strong>（普通/秘钥都拦）。' +
            '支持精确 IP、通配 <span class="font-mono">192.168.1.*</span>、网段 <span class="font-mono">10.0.0.0/8</span>。' +
            '当前 IP：<span class="font-mono">' + escapeHtml(state.selfIp || "-") + '</span>' +
            (blStats.count ? ' · 生效 ' + Number(blStats.count) + ' 条' : '') +
            '</p></div></div>' +
            '<div class="flex flex-wrap gap-2 mt-2">' +
            '<input id="ipBlackRule" class="flex-1 min-w-[12rem] px-3 py-1.5 rounded-lg border border-amber-300 text-xs font-mono bg-white" placeholder="IP / 192.168.1.* / 10.0.0.0/8">' +
            '<input id="ipBlackMinutes" class="w-40 px-3 py-1.5 rounded-lg border border-amber-300 text-xs bg-white" placeholder="时长(分钟,0=永久)">' +
            '<input id="ipBlackReason" class="flex-1 min-w-[10rem] px-3 py-1.5 rounded-lg border border-amber-300 text-xs bg-white" placeholder="原因（可空）">' +
            '<button type="button" id="ipBlackAddBtn" class="px-3 py-1.5 rounded-lg bg-amber-600 text-white text-xs hover:bg-amber-700 disabled:opacity-60">拉黑</button>' +
            '</div>' +
            '<div class="mt-2 max-h-40 overflow-auto rounded-lg bg-white border border-amber-200" id="ipBlackListBox">' +
            (bl.length ? bl.map(blackRow).join("") :
                '<div class="px-3 py-5 text-center text-xs text-gray-400">还没有拉黑任何 IP</div>') +
            '</div>' +
            '<p class="text-[11px] text-amber-700/70 mt-2">回环地址（127.0.0.1 / ::1）不会被拦截，避免把自己锁在门外；' +
            '已经发出去的令牌不受影响，到期后自然失效，想立刻踢干净请配合「吊销全部」。</p>' +
            '</div>';

        html += '<div class="rounded-xl border border-red-200 bg-red-50/60 px-4 py-3 mb-3">' +
            '<p class="text-sm font-semibold text-red-700">吊销全部令牌</p>' +
            '<p class="text-xs text-red-600/80 leading-5 mt-1">版本号 +1，此前签发的普通令牌和秘钥令牌全部立即失效，' +
            '包括当前这台浏览器。适合怀疑秘钥泄露、要一键把所有人踢下线。</p>' +
            '<button type="button" id="tokenRevokeAllBtn" class="mt-2 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg bg-red-600 text-white text-xs hover:bg-red-700 disabled:opacity-60">' +
            '<i class="fa fa-ban"></i>吊销全部令牌</button>' +
            '</div>';

        // ---- 手动吊销兜底：列表里没有的令牌（比如重启前签发的）只能靠 jti
        html += '<details class="rounded-xl border border-gray-200 bg-white px-4 py-3 mb-3">' +
            '<summary class="text-sm font-semibold text-gray-800 cursor-pointer">手动吊销（列表里没有的旧令牌）</summary>' +
            '<p class="text-xs text-gray-500 leading-5 mt-1 mb-2">粘贴 jti 直接吊销，其它设备不受影响，直到该令牌自然过期。</p>' +
            '<div class="flex flex-wrap gap-2">' +
            '<input id="tokenRevokeJti" class="flex-1 min-w-[14rem] px-3 py-1.5 rounded-lg border border-gray-300 text-xs font-mono" placeholder="粘贴要吊销的 jti">' +
            '<button type="button" id="tokenRevokeOneBtn" class="px-3 py-1.5 rounded-lg bg-gray-800 text-white text-xs hover:bg-gray-900 disabled:opacity-60">吊销</button>' +
            '</div>' +
            '<p class="text-[11px] text-gray-400 mt-2">服务端会按 2 小时兜底记录黑名单，到点自动清理，不需要填到期时间。</p>' +
            '</details>';

        html += '<p class="text-[11px] text-gray-400 leading-5">' +
            '令牌是无状态的，靠 jti（唯一标识）和 ver（版本号）实现事后撤销：' +
            '版本号挡住「一刀切」，jti 黑名单做「单点失效」，状态存在程序目录的 token-registry.json，重启后仍有效。' +
            '吊销后旧令牌一旦被拒，前端会自动清缓存并重新要求输入操作秘钥。</p>';

        el.innerHTML = html;
        bind();
    }

    function setBusy(busy, btn) {
        state.busy = busy;
        if (!btn) return;
        btn.disabled = busy;
        if (busy) {
            btn.dataset.origin = btn.innerHTML;
            btn.innerHTML = '<i class="fa fa-spinner fa-spin"></i>处理中…';
        } else if (btn.dataset.origin) {
            btn.innerHTML = btn.dataset.origin;
        }
    }

    async function loadStatus() {
        var tasks = [
            getRequest("action/tokenStatus", null, 15000, "private").catch(function (e) {
                console.warn("读取令牌状态失败", e);
                return null;
            }),
            getRequest("action/tokenList", {limit: 300}, 15000, "private").catch(function (e) {
                console.warn("读取令牌列表失败", e);
                return null;
            }),
            getRequest("action/ipBlacklist", null, 15000, "private").catch(function (e) {
                console.warn("读取 IP 黑名单失败", e);
                return null;
            })
        ];
        var res = await Promise.all(tasks);
        if (res[0] && res[0].success) {
            state.status = res[0].data || {};
        }
        if (res[1] && res[1].success) {
            var d = res[1].data || {};
            state.tokens = d.list || [];
            state.currentJti = d.currentJti || "";
        }
        if (res[2] && res[2].success) {
            var b = res[2].data || {};
            state.blacklist = b.list || [];
            state.blacklistStats = b.stats || {};
            state.selfIp = b.selfIp || "";
        }
        state.payload = readSecretPayload();
        render();
    }

    /** 只刷新黑名单，避免面板整体重绘 */
    async function reloadBlacklist() {
        try {
            var msg = await getRequest("action/ipBlacklist", null, 15000, "private");
            if (msg && msg.success) {
                var b = msg.data || {};
                state.blacklist = b.list || [];
                state.blacklistStats = b.stats || {};
                state.selfIp = b.selfIp || "";
            }
        } catch (e) {
            console.warn("读取 IP 黑名单失败", e);
        }
        render();
    }

    /** 只刷新列表，避免面板整体闪一下 */
    async function reloadList() {
        try {
            var msg = await getRequest("action/tokenList", {limit: 300}, 15000, "private");
            if (msg && msg.success) {
                var d = msg.data || {};
                state.tokens = d.list || [];
                state.currentJti = d.currentJti || "";
            }
        } catch (e) {
            console.warn("读取令牌列表失败", e);
        }
        render();
    }

    function clearLocalTokens() {
        try {
            if (typeof clearToken === "function" && typeof TOKEN_KIND !== "undefined") {
                clearToken(TOKEN_KIND.SECRET);
                clearToken(TOKEN_KIND.NORMAL);
            }
        } catch (e) {
            // 清理失败不影响吊销结果
        }
    }

    async function revokeAll(btn) {
        if (state.busy) return;
        var ok = await confirmDialog("确定吊销全部令牌？所有设备（包括当前浏览器）都需要重新输入操作秘钥。", {
            title: "吊销全部令牌",
            tone: "danger",
            danger: true,
            okText: "确认吊销",
            cancelText: "取消"
        });
        if (!ok) return;
        setBusy(true, btn);
        try {
            var msg = await postRequest("action/revokeAllTokens", {}, 15000, "private");
            if (!msg || !msg.success) {
                notifyDialog((msg && msg.message) || "吊销失败", {title: "令牌管理", tone: "danger"});
                return;
            }
            // 本地令牌已作废，直接清掉，避免后续请求拿旧令牌反复 403
            clearLocalTokens();
            // 这里不再回查接口：旧令牌已失效，回查会立刻弹「操作验证」，反而打断操作
            state.payload = null;
            state.tokens = [];
            state.currentJti = "";
            state.status = Object.assign({}, state.status || {}, {
                version: (msg.data && msg.data.version) || ((state.status && state.status.version) || 0) + 1,
                revokedCount: 0,
                issuedCount: 0,
                issuedTotal: 0
            });
            render();
            notifyDialog("已吊销全部令牌（版本 " + ((msg.data && msg.data.version) || "-") + "），下次请求会重新验证", {
                title: "令牌管理",
                tone: "success"
            });
        } catch (e) {
            notifyDialog("吊销失败：" + (e && e.message ? e.message : e), {title: "令牌管理", tone: "danger"});
        } finally {
            setBusy(false, btn);
        }
    }

    /**
     * 吊销单个令牌
     *
     * @param {string} jti 令牌标识
     * @param {number} exp 到期时间戳（秒），用于黑名单到点清理
     * @param {HTMLElement} btn 触发按钮，用于 loading
     * @param {string} hint 确认框里的补充说明（列表行会带上 IP/剩余时间）
     */
    async function revokeOne(jti, exp, btn, hint) {
        if (state.busy) return;
        if (!jti) {
            notifyDialog("请先选择或填写要吊销的 jti", {title: "令牌管理", tone: "warn"});
            return;
        }
        var selfJti = (state.payload && state.payload.jti) || state.currentJti;
        var isSelf = !!selfJti && selfJti === jti;
        var ok = await confirmDialog(
            "确定吊销该令牌？只影响这一个令牌，其它设备不受影响。" +
            (isSelf ? "这就是当前浏览器正在用的令牌，吊销后需要重新验证。" : "") +
            (hint ? hint + "。" : ""),
            {
                title: isSelf ? "吊销本机令牌" : "单点吊销",
                tone: "danger",
                danger: true,
                okText: "确认吊销",
                cancelText: "取消"
            });
        if (!ok) return;
        setBusy(true, btn);
        try {
            var params = {jti: jti};
            if (exp && Number(exp) > 0) params.exp = String(exp);
            var msg = await postRequest("action/revokeToken", params, 15000, "private");
            if (!msg || !msg.success) {
                notifyDialog((msg && msg.message) || "吊销失败", {title: "令牌管理", tone: "danger"});
                return;
            }
            if (isSelf) {
                // 吊销的就是当前这台设备：清掉本地令牌并直接刷新展示，避免回查接口时又被拦一次
                clearLocalTokens();
                state.payload = null;
                state.tokens = (state.tokens || []).map(function (t) {
                    return t.jti === jti ? Object.assign({}, t, {revoked: true, leftSec: 0}) : t;
                });
                state.status = Object.assign({}, state.status || {}, {
                    revokedCount: ((state.status && state.status.revokedCount) || 0) + 1
                });
                render();
            } else {
                await loadStatus();
            }
            notifyDialog(isSelf ? "当前设备令牌已失效，下次请求会重新验证" : "该令牌已失效",
                {title: "令牌管理", tone: "success"});
        } catch (e) {
            notifyDialog("吊销失败：" + (e && e.message ? e.message : e), {title: "令牌管理", tone: "danger"});
        } finally {
            setBusy(false, btn);
        }
    }

    /** 拉黑一个 IP / 网段 */
    async function addBlack(btn) {
        if (state.busy) return;
        var ruleEl = document.getElementById("ipBlackRule");
        var minEl = document.getElementById("ipBlackMinutes");
        var reasonEl = document.getElementById("ipBlackReason");
        var rule = ruleEl ? ruleEl.value.trim() : "";
        var minRaw = minEl ? minEl.value.trim() : "";
        var reason = reasonEl ? reasonEl.value.trim() : "";
        if (!rule) {
            notifyDialog("请先填写要拉黑的 IP 或网段", {title: "IP 黑名单", tone: "warn"});
            return;
        }
        var minutes = 0;
        if (minRaw) {
            if (!/^\d{1,7}$/.test(minRaw)) {
                notifyDialog("时长要填分钟数，0 或留空表示永久", {title: "IP 黑名单", tone: "warn"});
                return;
            }
            minutes = Number(minRaw);
        }
        var isSelf = !!state.selfIp && rule === state.selfIp;
        var ok = await confirmDialog(
            "拉黑后该来源将无法获取新令牌（已持有的令牌仍可用到过期）。" +
            (isSelf ? "注意：这就是你当前的 IP，确认后本机会拿不到新令牌，需要用 127.0.0.1 或换网络才能再拉回来。" : "") +
            "规则：" + rule + "，时长：" + (minutes > 0 ? minutes + " 分钟" : "永久") + "。",
            {
                title: isSelf ? "拉黑当前 IP" : "拉黑 IP",
                tone: "danger",
                danger: true,
                okText: "确认拉黑",
                cancelText: "取消"
            });
        if (!ok) return;
        setBusy(true, btn);
        try {
            var msg = await postRequest("action/addIpBlacklist",
                {ip: rule, minutes: String(minutes), reason: reason}, 15000, "private");
            if (!msg || !msg.success) {
                notifyDialog((msg && msg.message) || "拉黑失败", {title: "IP 黑名单", tone: "danger"});
                return;
            }
            if (ruleEl) ruleEl.value = "";
            if (minEl) minEl.value = "";
            if (reasonEl) reasonEl.value = "";
            await reloadBlacklist();
            notifyDialog(msg.message || "已拉黑", {title: "IP 黑名单", tone: "success"});
        } catch (e) {
            notifyDialog("拉黑失败：" + (e && e.message ? e.message : e), {title: "IP 黑名单", tone: "danger"});
        } finally {
            setBusy(false, btn);
        }
    }

    /** 解除拉黑 */
    async function removeBlack(rule, btn) {
        if (state.busy) return;
        var ok = await confirmDialog("解除 " + rule + " 的拉黑？该来源可以重新获取令牌。", {
            title: "解除拉黑",
            tone: "question",
            okText: "解除",
            cancelText: "取消"
        });
        if (!ok) return;
        setBusy(true, btn);
        try {
            var msg = await postRequest("action/removeIpBlacklist", {ip: rule}, 15000, "private");
            if (!msg || !msg.success) {
                notifyDialog((msg && msg.message) || "解除失败", {title: "IP 黑名单", tone: "danger"});
                return;
            }
            await reloadBlacklist();
            notifyDialog(msg.message || "已解除", {title: "IP 黑名单", tone: "success"});
        } catch (e) {
            notifyDialog("解除失败：" + (e && e.message ? e.message : e), {title: "IP 黑名单", tone: "danger"});
        } finally {
            setBusy(false, btn);
        }
    }

    /** 列表行里的「解除」按钮 */
    function onBlackClick(ev) {
        var btn = ev.target.closest ? ev.target.closest("[data-unblock-ip]") : null;
        if (!btn) return;
        removeBlack(btn.getAttribute("data-unblock-ip") || "", btn);
    }

    /** 列表行里的「吊销」按钮：事件委托，避免每次渲染重复绑定 */
    function onListClick(ev) {
        var btn = ev.target.closest ? ev.target.closest("[data-revoke-jti]") : null;
        if (!btn || btn.disabled) return;
        var jti = btn.getAttribute("data-revoke-jti") || "";
        var exp = btn.getAttribute("data-revoke-exp") || "";
        var row = state.tokens.filter(function (t) { return t.jti === jti; })[0];
        var hint = row
            ? "类型：" + (row.typ === "api" ? "秘钥" : "普通") +
              " · 来源：" + (row.ip || "-") +
              " · 剩余：" + fmtLeft(row.leftSec)
            : "";
        revokeOne(jti, exp, btn, hint);
    }

    function bind() {
        var all = document.getElementById("tokenRevokeAllBtn");
        if (all) all.addEventListener("click", function () { revokeAll(all); });

        var refresh = document.getElementById("tokenRefreshBtn");
        if (refresh) refresh.addEventListener("click", function () { loadStatus(); });

        var search = document.getElementById("tokenSearchInput");
        if (search) {
            search.addEventListener("input", function () {
                state.tokenFilter = search.value;
                // 只换列表内容：输入框本身不重建，光标位置和输入法状态都保住
                var box = document.getElementById("tokenListBox");
                if (box) box.innerHTML = tokenListHtml();
            });
        }

        var showDead = document.getElementById("tokenShowDead");
        if (showDead) {
            showDead.addEventListener("change", function () {
                state.showDead = showDead.checked;
                // 同样只换列表，复选框自身不重建，勾选状态不会被回弹
                var box = document.getElementById("tokenListBox");
                if (box) box.innerHTML = tokenListHtml();
            });
        }

        var listEl = document.getElementById("tokenListBox");
        if (listEl) listEl.addEventListener("click", onListClick);

        var blBox = document.getElementById("ipBlackListBox");
        if (blBox) blBox.addEventListener("click", onBlackClick);

        var blAdd = document.getElementById("ipBlackAddBtn");
        if (blAdd) blAdd.addEventListener("click", function () { addBlack(blAdd); });

        var one = document.getElementById("tokenRevokeOneBtn");
        if (one) one.addEventListener("click", function () {
            var jtiEl = document.getElementById("tokenRevokeJti");
            var jti = jtiEl ? jtiEl.value.trim() : "";
            if (!jti) {
                notifyDialog("请先填写要吊销的 jti", {title: "令牌管理", tone: "warn"});
                return;
            }
            // 不再让用户填到期时间：服务端按 2 小时兜底，黑名单到点自动清理
            revokeOne(jti, "", one, "");
        });
    }

    window.tokenAdminPanel = function () {
        setModalContent(
            "令牌管理",
            '<div id="tokenAdminRoot" class="text-sm text-gray-700">' +
            '<div class="py-8 text-center text-gray-400">正在读取令牌状态…</div></div>',
            [
                {
                    text: "关闭",
                    className: "bg-gray-200 text-gray-800 hover:bg-gray-300 focus:ring-gray-400",
                    onClick: function () {
                        closeModal();
                    }
                }
            ],
            {maxWidth: "min(46rem, 94vw)", hint: "吊销操作需要秘钥令牌，会记入操作日志"}
        );
        loadStatus();
    };
})();