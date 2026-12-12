/**
 * 房间卡片渲染与操作分发
 * 约定：所有接口数据先 escapeHtml 再拼串；按钮统一走 data-act + 事件委托，
 * 避免在 onclick 里直接插值房间 key 造成属性逃逸。
 * 样式体系：卡片使用 lml- 前缀的类，样式定义在 index.html 的 <style> 中。
 */

// 当前一次渲染的数据快照，供委托事件按 key 反查房间对象
const roomCache = new Map();

// 平台 chip 配色（抖音靛 / B站粉 / 快手橙）
const PLATFORM_CHIP_CLASS = {
    DouYin: "is-douyin",
    Bili: "is-bili",
    KuaiShou: "is-ks",
};

// 卡片检索用的文本指纹：昵称、房间号、平台、标识、标题
function buildSearchText(item) {
    const room = item.room || {};
    return [
        room.nickname || "",
        room.id || "",
        platformName[room.platform] || "",
        room.platform || "",
        item.key || "",
        room.title || "",
    ].join(" ").toLowerCase();
}

// 记录信息形如 "时长 / 大小 / 状态 / 码率"，按下标安全取值
function recordField(msg, index) {
    if (!msg || typeof msg !== "string") return "-";
    const arr = msg.split(" / ");
    const value = arr[index];
    if (value === undefined || value === "") return "-";
    // 兜底：录制刚启动时后端可能还拿不到进度，出现 -1 这类占位值时显示成 0，不把负数摆到界面上
    return value.replace(/-\s*\d+(?:\.\d+)?/g, function (match) {
        return match.replace("-", "").replace(/^[\d.]+/, "0");
    });
}

//创建直播间卡片头部
function createRoomHeadElement(item) {
    const room = item.room || {};
    const living = !!room.living;
    const key = escapeHtml(item.key);
    const delay = room.setting && room.setting.delayIntervalSec;
    return `<!-- 卡片头部 -->
                <div class="lml-card-head">
                    <div class="lml-author">
                        ${isRemoteImageUrl(room.avatar)
                            ? `<img src="${safeUrl(room.avatar)}" alt="${escapeHtml(room.nickname || "未知主播")}" class="lml-avatar" loading="lazy" referrerpolicy="no-referrer" data-lml="avatar">`
                            : `<div class="lml-avatar"><i class="fa fa-user"></i></div>`}
                        <div class="lml-author-meta">
                            <h3 class="lml-nickname" title="${escapeHtml(room.nickname || "未知主播")}">${escapeHtml(room.nickname || "未知主播")}</h3>
                            <div class="lml-chips">
                                <span class="lml-chip is-platform ${PLATFORM_CHIP_CLASS[room.platform] || ""}">${escapeHtml(platformName[room.platform] || "未知平台")}</span>
                                <span class="lml-chip">房间ID ${escapeHtml(room.id || "未知")}</span>
                                <span class="lml-chip" data-lml="update-chip">更新于 ${formatDateSafe(room.updateTime)} · 频率 ${delay ? escapeHtml(delay) + "s" : "未知"}</span>
                            </div>
                        </div>
                    </div>
                    <span class="lml-badge ${living ? "is-live" : "is-offline"}">
                        <i class="fa fa-circle"></i>${living ? "直播中" : "未直播"}
                        <button type="button" class="lml-mini-refresh" data-act="refresh" data-key="${key}" title="刷新该房间">
                            <i class="fa fa-refresh"></i>
                        </button>
                    </span>
                </div>`;
}

// 视频信息项（直播中卡片的信息网格）
function infoItem(icon, text, extraClass) {
    return `<div class="lml-info-item">
                <i class="fa ${icon}${extraClass ? " " + extraClass : ""}"></i>
                <span>${text}</span>
            </div>`;
}

function livingStatValue(value) {
    if (value === undefined || value === null || value === "") return "—";
    // 开始时间是日期字符串，不能走数字格式化，否则 parseInt 会把年份截出来
    if (typeof value === "string" && /\d{4}-\d{2}-\d{2}/.test(value)) return value;
    if (typeof value === "string") {
        const cleaned = value.replace(/,/g, "").trim();
        // “—”以及“345.9万”这类带单位的展示值原样保留
        if (cleaned === "" || isNaN(Number(cleaned))) return value;
        value = cleaned;
    }
    return formatNumber(value);
}

function livingStatItem(icon, label, value, iconClass, valueClass, itemClass) {
    return `<div class="lml-info-item${itemClass ? " " + itemClass : ""}">
                <i class="fa ${icon}${iconClass ? " " + iconClass : ""}"></i>
                <span class="lml-info-label">${escapeHtml(label)}</span>
                <b class="lml-info-value${valueClass ? " " + valueClass : ""}">${escapeHtml(String(livingStatValue(value)))}</b>
            </div>`;
}

// 抖音 / B 站统一使用同一组直播数据，避免两边卡片字段和顺序不一致
// 快手网页不公开房间在线人数，在线人数由弹幕 WebSocket 的统计消息回填
function createLivingStatsGridItems(room) {
    const isBili = room.platform === "Bili";
    if (room.platform === "KuaiShou") {
        return livingStatItem("fa-calendar", "开始时间", formatDateSafe(room.startTime), "is-accent", "", "lml-info-item-wide")
            + livingStatItem("fa-eye", "当前在线", room.userCountStr || room.onlineCount, "is-accent")
            + livingStatItem("fa-line-chart", "最高在线", room.maxOnlineCount, "is-accent")
            + livingStatItem("fa-users", "粉丝数", room.followers, "is-accent")
            + livingStatItem("fa-heart", "点赞数", room.likeCount, "is-like", "is-like");
    }
    const current = isBili ? room.onlineCount : room.userCountStr;
    const maxOnlineRaw = room.maxOnlineCount !== undefined && room.maxOnlineCount !== null
        ? room.maxOnlineCount
        : (room.counter && room.counter.maxOnlineUsers);
    const maxOnline = Number(maxOnlineRaw) > 0 ? maxOnlineRaw : "";
    // B站官方赛事房没有“看过/总观看”，统一改展示房间人气；抖音仍展示总观看
    const watchedValue = isBili
        ? (Number(room.viewers) > 0 ? room.viewers : "")
        : (room.totalUserStr || room.totalUser);
    const watchedLabel = isBili ? "人气" : "总观看";
    const watchedIcon = isBili ? "fa-fire" : "fa-users";
    const likes = room.likeCount;

    return livingStatItem("fa-calendar", "开始时间", formatDateSafe(room.startTime), "is-accent", "", "lml-info-item-wide")
        + livingStatItem("fa-eye", "当前在线", current, "is-accent")
        + livingStatItem("fa-line-chart", "最高在线", maxOnline, "is-accent")
        + livingStatItem(watchedIcon, watchedLabel, watchedValue, "is-accent")
        + livingStatItem("fa-heart", "点赞数", likes, "is-like", "is-like");
}

// 封面上的观众数：B站取在线人数，抖音取“x.x万”字符串，快手不公开在线人数
function getDisplayViewers(room) {
    if (room.platform === "Bili") return room.onlineCount || 0;
    if (room.platform === "DouYin") return room.userCountStr || 0;
    return 0;
}

// 录制信息块：抽成独立函数，卡片重建时复用；刷新时只改其中可变的字段文本
function createRecordHtml(item) {
    const recorder = item.recorder || {};
    const isRecord = !!recorder.isRecord;
    const recordPending = !isRecord && (!!recorder.pending || !!item.recordPending);
    const subtitleSupported = item.subtitleSupported !== undefined ? !!item.subtitleSupported : (item.room && (item.room.platform === "DouYin" || item.room.platform === "Bili"));
    const subtitleOn = subtitleSupported && !!item.isOpenSubtitle;
    // 弹幕当前是哪个身份连的：抖音同账号只能进一个直播间，抢不到账号的房间会退化成游客
    const accountMode = (item.room && item.room.danmakuAccount) || "";
    const accountBadge = subtitleOn && accountMode
        ? `<span class="lml-badge ${accountMode === "GUEST" ? "is-guest" : "is-account"}" title="${accountMode === "GUEST" ? "该账号正在其它直播间使用登录态，本房间以游客身份接收弹幕（无礼物/进场数据）" : "以登录账号接收弹幕，礼物、进场数据完整"}">
                                    <i class="fa ${accountMode === "GUEST" ? "fa-user-secret" : "fa-user"}"></i>${accountMode === "GUEST" ? "游客" : "用户"}
                                </span>`
        : "";
    return `<div class="lml-record-head">
                                <span class="lml-record-name">
                                    <i class="fa fa-film"></i>录制状态: ${isRecord ? escapeHtml(recorder.definition || "-") : (recordPending ? "启动中" : "未开启录制")}
                                </span>
                                <span class="lml-badge ${isRecord ? "is-recording" : "is-offline"}">
                                    <i class="fa fa-circle"></i>${isRecord ? "正在录制" : (recordPending ? "录制启动中" : "未录制")}
                                </span>
                                ${subtitleSupported ? `<span class="lml-badge ${subtitleOn ? "is-recording" : "is-offline"}">
                                    <i class="fa fa-commenting"></i>弹幕${subtitleOn ? "已开启" : "未开启"}
                                </span>` : ""}
                                ${accountBadge}
                            </div>
                            ${isRecord ? `<div class="lml-record-grid">
                                ${infoItem("fa-clock-o", `<span class="record-time" data-lml="rec-field" data-idx="0">${escapeHtml(recordField(recorder.msg, 0))}</span>`)}
                                ${recordItem("fa-file-video-o", 1, recordField(recorder.msg, 1))}
                                ${recordItem("fa-film", 2, recordField(recorder.msg, 2))}
                                ${recordItem("fa-signal", 3, recordField(recorder.msg, 3))}
                            </div>

                            <div class="lml-path" title="${escapeHtml(recorder.path || "无路径信息")}">
                                <i class="fa fa-folder-open"></i>
                                <span>保存路径: ${escapeHtml(recorder.path || "无路径信息")}</span>
                            </div>` : ""}`;
}

// 录制信息里可单独更新的字段（时长/大小/帧率/码率），刷新时只改文本，不重建整块
function recordItem(icon, index, value) {
    return `<div class="lml-info-item">
                <i class="fa ${icon}"></i>
                <span data-lml="rec-field" data-idx="${index}">${escapeHtml(value)}</span>
            </div>`;
}

// 创建直播中房间元素
function createLivingRoomElement(item, index) {
    const room = item.room || {};
    const recorder = item.recorder || {};
    const key = escapeHtml(item.key);
    // 弹幕录制：抖音、B 站支持，标识取运行时真实状态（弹幕连接是否在跑）
    const subtitleSupported = item.subtitleSupported !== undefined ? !!item.subtitleSupported : (room.platform === "DouYin" || room.platform === "Bili");

    // 创建元素
    const div = document.createElement("div");
    const isRecord = !!recorder.isRecord;
    div.className = "lml-card is-live" + (isRecord ? " is-recording" : "");
    div.dataset.key = item.key;
    div.dataset.search = buildSearchText(item);
    div.style.animationDelay = `${Math.min(index, 10) * 0.04}s`;

    // 统一信息网格（开始时间、当前在线、最高在线、总观看、点赞数）
    let infoGridItems = createLivingStatsGridItems(room);

    // 纯享播放按钮
    let platVideoButton = getPlayVideoSelectButton("纯享播放", room.streams);
    if (room.platform === "Bili") {
        // B 站 CDN 校验 Referer，直接用 FLVPlayer 会 403；
        // 这里走本机 /proxy 补 Referer，并使用 AVC FLV 播放流（flv.js 不支持 HEVC/HLS）
        platVideoButton = getPlayVideoSelectButton("纯享播放", room.playStreams, true);
    }
    div.innerHTML = `${createRoomHeadElement(item)}
                    ${renderRoomHealthStrip(item.key)}
                    <div class="lml-card-body">
                        <!-- 直播封面与信息 -->
                        <div class="lml-main" data-lml="main" title="${escapeHtml(room.statistics || "")}">
                            <div class="lml-cover">
                                ${room.cover
                                    ? `<img src="${safeUrl(room.cover)}" alt="直播封面" loading="lazy" referrerpolicy="no-referrer" data-lml="cover">`
                                    : `<div class="lml-cover-empty"><i class="fa fa-television"></i></div>`}
                                <div class="viewer-count" data-lml="viewers">${formatNumber(getDisplayViewers(room))} 观众</div>
                            </div>

                            <div class="lml-detail">
                                <h4 class="lml-room-title" title="${escapeHtml(room.title || "无标题")}">${escapeHtml(room.title || "无标题")}</h4>
                                <div class="lml-info-grid is-live-stats" data-lml="stats">
                                    ${infoGridItems}
                                </div>
                            </div>
                        </div>

                        <!-- 录制信息 -->
                        <div class="lml-record ${isRecord ? "is-recording" : ""}" data-lml="record">
                            ${createRecordHtml(item)}
                        </div>
                        <!-- 操作按钮：常用动作平铺，低频/危险动作收进「更多」下拉 -->
                        <div class="lml-actions">
                            <a href="${safeUrl(room.roomUrl)}" target="_blank" rel="noopener noreferrer" class="lml-act is-primary">
                                <i class="fa fa-external-link"></i><span>进入直播间</span>
                            </a>
                            ${platVideoButton}
                            <button type="button" data-act="files" data-key="${key}" class="lml-act">
                                <i class="fa fa-folder is-folder"></i><span>直播记录</span>
                            </button>
                            <span class="lml-actions-spacer"></span>
                            ${subtitleSupported ? `<button type="button" data-act="subtitle" data-key="${key}" data-flag="${!subtitleOn(item)}"
                                    class="lml-act ${subtitleOn(item) ? "is-off" : "is-on"}" title="弹幕录制${subtitleOn(item) ? "进行中，点击停止" : "未开启，点击开始"}">
                                <i class="fa ${subtitleOn(item) ? "fa-comment-o" : "fa-commenting"}"></i>
                                <span>${subtitleOn(item) ? "停止弹幕" : "开启弹幕"}</span>
                            </button>` : ""}
                            <button type="button" data-act="record" data-key="${key}" data-flag="${!isRecord}"
                                    class="lml-act ${isRecord ? "is-off" : "is-on"}" ${(!isRecord && (!!recorder.pending || !!item.recordPending)) ? "disabled" : ""}
                                    title="${(!isRecord && (!!recorder.pending || !!item.recordPending)) ? "录制正在启动，请稍候" : (isRecord ? "停止当前录制" : "开始录制当前直播")}">
                                <i class="fa ${isRecord ? "fa-stop" : ((!!recorder.pending || !!item.recordPending) ? "fa-spinner fa-pulse" : "fa-video-camera")}"></i>
                                <span>${isRecord ? "停止录制" : ((!!recorder.pending || !!item.recordPending) ? "录制启动中" : "开始录制")}</span>
                            </button>
                            <div class="lml-more">
                                <button type="button" class="lml-act lml-more-toggle" data-more-toggle="1" title="更多操作">
                                    <i class="fa fa-ellipsis-h"></i><span>更多</span><i class="fa fa-chevron-down lml-more-caret"></i>
                                </button>
                                <div class="lml-more-menu">
                                    <div class="lml-more-label">房间</div>
                                    <button type="button" class="lml-more-item" data-act="setting" data-key="${key}">
                                        <i class="fa fa-cog"></i><span>房间设置</span>
                                    </button>
                                    <div class="lml-more-sep"></div>
                                    <div class="lml-more-label">监听</div>
                                    <button type="button" class="lml-more-item is-danger" data-act="monitor" data-key="${key}" data-flag="false">
                                        <i class="fa fa-stop-circle"></i><span>停止监控</span>
                                    </button>
                                </div>
                            </div>
                        </div>
                    </div>`;
    return div;
}

// 弹幕开关是否开启（兼容后端只给 isOpenSubtitle 的情况）
function subtitleOn(item) {
    const supported = item.subtitleSupported !== undefined ? !!item.subtitleSupported : true;
    return supported && !!item.isOpenSubtitle;
}

// 创建未直播房间元素
function createNotLivingRoomElement(item, index) {
    const room = item.room || {};
    const running = !!item.isRunning;
    const key = escapeHtml(item.key);
    const noticeOn = !!(room.setting && room.setting.isNotice);
    // 创建元素
    const div = document.createElement("div");
    div.className = "lml-card is-offline";
    div.dataset.key = item.key;
    div.dataset.search = buildSearchText(item);
    div.style.animationDelay = `${Math.min(index, 10) * 0.04}s`;

    // 平台特定信息网格
    let infoGridItems = `<div class="lml-info-item">
                            <i class="fa fa-key"></i>
                            <span>标识: ${escapeHtml(item.key || "未知")}</span>
                        </div>
                        <div class="lml-info-item" title="${running ? formatDateSafe(item.startTime) : formatDateSafe(item.endTime)}">
                            <i class="fa fa-refresh"></i>
                            <span>监控状态:<span class="lml-flagnum ${running ? "is-on" : "is-off"}">${running ? "运行中" : "已停止"}</span></span>
                        </div>
                        <div class="lml-info-item">
                            <i class="fa fa-bell"></i>
                            <span>开播提醒:<span class="lml-flagnum ${noticeOn ? "is-on" : "is-off"}">${noticeOn ? "已开启" : "未开启"}</span></span>
                        </div>`;
    // B 站未直播卡片不展示粉丝数，仅保留通用监控信息

    div.innerHTML = `${createRoomHeadElement(item)}
                    <!-- 卡片内容 -->
                    <div class="lml-card-body">
                        <!-- 直播封面与信息 -->
                        <div class="lml-main">
                            <div class="lml-cover">
                                ${room.cover
                                    ? `<img src="${safeUrl(room.cover)}" alt="直播封面" loading="lazy" referrerpolicy="no-referrer" data-lml="cover">`
                                    : `<div class="lml-cover-empty"><i class="fa fa-television"></i></div>`}
                            </div>

                            <div class="lml-detail">
                                <h4 class="lml-room-title is-offline">当前未开启直播</h4>
                                <div class="lml-info-grid">
                                    ${infoGridItems}
                                </div>
                            </div>
                        </div>
                        <!-- 操作按钮 -->
                        <div class="lml-actions">
                            <a href="${safeUrl(room.roomUrl)}" target="_blank" rel="noopener noreferrer" class="lml-act">
                                <i class="fa fa-external-link"></i><span>访问直播间</span>
                            </a>
                            <button type="button" data-act="files" data-key="${key}" class="lml-act">
                                <i class="fa fa-folder is-folder"></i><span>直播记录</span>
                            </button>
                            <span class="lml-actions-spacer"></span>
                            <button type="button" data-act="monitor" data-key="${key}" data-flag="${!running}"
                                    class="lml-act ${running ? "is-off" : "is-on"}">
                                <i class="fa ${running ? "fa-stop" : "fa-play"}"></i>
                                <span>${running ? "停止" : "开启"}监控</span>
                            </button>
                            <div class="lml-more">
                                <button type="button" class="lml-act lml-more-toggle" data-more-toggle="1" title="更多操作">
                                    <i class="fa fa-ellipsis-h"></i><span>更多</span><i class="fa fa-chevron-down lml-more-caret"></i>
                                </button>
                                <div class="lml-more-menu">
                                    <div class="lml-more-label">房间</div>
                                    <button type="button" class="lml-more-item" data-act="setting" data-key="${key}">
                                        <i class="fa fa-cog"></i><span>房间设置</span>
                                    </button>
                                    <div class="lml-more-sep"></div>
                                    <div class="lml-more-label">危险操作</div>
                                    <button type="button" class="lml-more-item is-danger" data-act="del" data-key="${key}">
                                        <i class="fa fa-trash-o"></i><span>删除监听</span>
                                    </button>
                                </div>
                            </div>
                        </div>
                    </div>`;
    return div;
}

//纯享播放下拉选择按钮
function getPlayVideoSelectButton(title, options, biliProxy) {
    if (!options || typeof options !== "object" || Object.keys(options).length === 0) {
        return "";
    }
    let html = `<div class="lml-drop" data-lml="play">
                        <button type="button" class="lml-drop-toggle">
                            ${escapeHtml(title)}
                            <i class="fa fa-chevron-down"></i>
                        </button>
                        <div class="lml-drop-menu">`;
    Object.keys(options).forEach((key) => {
        const url = options[key];
        if (!url) return;
        // FLVPlayer 优先按 base64 解析，非 ASCII 或编码失败时退回明文地址
        let param = url;
        let playerUrl = "https://zhangheng0805.github.io/FLVPlayer/";
        if (biliProxy) {
            // 同源代理补 Referer；播放地址必须是 AVC FLV，flv.js 才能解码
            // 代理接口统一取 MainUrl，兼容页面由外部入口打开、当前域名与主服务地址不一致的情况
            const mainUrl = (window.MainUrl && window.MainUrl.trim())
                ? window.MainUrl.trim()
                : (location.origin + "/");
            const proxyUrl = new URL(`proxy?url=${encodeURIComponent(url)}`
                + `&header_Referer=${encodeURIComponent("https://live.bilibili.com/")}`
                + `&header_Origin=${encodeURIComponent("https://live.bilibili.com")}`
                + `&header_User-Agent=${encodeURIComponent(navigator.userAgent)}`, mainUrl).toString();
            param = proxyUrl;
            playerUrl = "FLVPlayer.html";
        }
        try {
            param = btoa(param);
        } catch (e) {
            param = param;
        }
        html += `<a href="${playerUrl}?shared=${encodeURIComponent(param)}" class="lml-drop-item" target="_blank" rel="noopener noreferrer" title="${escapeHtml(url)}">
                    <i class="fa fa-video-camera"></i><span>${escapeHtml(key)}</span>
                </a>`;
    });
    html += `</div></div>`;
    return html;
}

/* ==========================================================================
 * 增量刷新
 * 房间列表每 30 秒拉一次，在线人数、点赞、录制时长这些字段每轮都在变；
 * 如果拿整份 JSON 当指纹，指纹永远不同，列表就会每 30 秒整体重建一次：
 * 封面重新加载、滚动位置跳动、入场动画重播、「更多」菜单被关掉。
 * 这里把“结构字段”和“易变字段”分开：
 * - 结构变了（上下播、开关录制、标题/清晰度变化）→ updateUI 整块重建；
 * - 只是数值变了 → patchRoomCards 原地更新，不动 DOM 结构和图片节点。
 * ========================================================================== */

// 结构指纹：不含在线人数、点赞、录制进度、更新时间、统计文案、封面/头像 URL
function buildRoomsSignature(list) {
    return JSON.stringify(list.map(function (item) {
        const room = item.room || {};
        const recorder = item.recorder || {};
        const setting = room.setting || {};
        return [
            item.key,
            item["room-status"],
            !!room.living,
            !!item.isRunning,
            room.platform || "",
            room.nickname || "",
            room.id || "",
            room.title || "",
            room.roomUrl || "",
            Object.keys(room.streams || {}).join("|"),
            Object.keys(room.playStreams || {}).join("|"),
            setting.delayIntervalSec,
            !!setting.isNotice,
            item.subtitleSupported !== undefined ? !!item.subtitleSupported : null,
            !!item.isOpenSubtitle,
            room.danmakuAccount || "",
            !!recorder.isRecord,
            !!recorder.pending,
            !!item.recordPending,
            recorder.definition || "",
            recorder.path || "",
        ];
    }));
}

// 原地更新卡片上的易变字段；结构变化交给 updateUI 重建
function patchRoomCards(list) {
    const byKey = new Map();
    document
        .querySelectorAll("#living-rooms-container .lml-card, #not-living-rooms-container .lml-card")
        .forEach(function (card) {
            if (card.dataset.key) byKey.set(card.dataset.key, card);
        });

    list.forEach(function (item) {
        const card = byKey.get(item.key);
        if (!card) return;
        const isLive = item["room-status"] === "LIVING";
        // 直播状态切换会改变卡片结构（录制区、下拉菜单都不同），交给下一次整体渲染
        if (isLive !== card.classList.contains("is-live")) return;

        const room = item.room || {};
        card.dataset.search = buildSearchText(item);

        const updateChip = card.querySelector('[data-lml="update-chip"]');
        if (updateChip) {
            const delay = room.setting && room.setting.delayIntervalSec;
            updateChip.textContent = "更新于 " + formatDateSafe(room.updateTime)
                + " · 频率 " + (delay ? delay + "s" : "未知");
        }

        const avatar = card.querySelector('[data-lml="avatar"]');
        if (avatar && room.avatar) {
            // setAttribute 不走 HTML 解析，必须用未转义的原始 URL：
            // 用 safeUrl 会把 &amp; 原样写进属性，下次请求带着错参数（签名 URL 直接 403）
            const next = safeUrlRaw(room.avatar);
            if (avatar.getAttribute("src") !== next) avatar.setAttribute("src", next);
        }
        const cover = card.querySelector('[data-lml="cover"]');
        if (cover && room.cover) {
            const next = safeUrlRaw(room.cover);
            if (cover.getAttribute("src") !== next) cover.setAttribute("src", next);
        }
        if (!isLive) return;

        const main = card.querySelector('[data-lml="main"]');
        if (main) main.setAttribute("title", room.statistics || "");

        const viewers = card.querySelector('[data-lml="viewers"]');
        if (viewers) viewers.textContent = formatNumber(getDisplayViewers(room)) + " 观众";

        const stats = card.querySelector('[data-lml="stats"]');
        if (stats) stats.innerHTML = createLivingStatsGridItems(room);

        const record = card.querySelector('[data-lml="record"]');
        if (record) {
            const isRecord = !!(item.recorder && item.recorder.isRecord);
            record.classList.toggle("is-recording", isRecord);
            // 只写文本节点：不重建录制区，避免每 30 秒打断用户选中/复制保存路径
            const msg = item.recorder && item.recorder.msg;
            record.querySelectorAll('[data-lml="rec-field"]').forEach(function (el) {
                const next = recordField(msg, Number(el.dataset.idx));
                if (el.textContent !== next) el.textContent = next;
            });
        }

        // 流地址可能带时效签名，每轮都按最新数据重算下拉项，但不重建整张卡片
        const play = card.querySelector('[data-lml="play"]');
        if (play) {
            const isBili = room.platform === "Bili";
            const html = getPlayVideoSelectButton("纯享播放", isBili ? room.playStreams : room.streams, isBili);
            if (html) {
                const holder = document.createElement("div");
                holder.innerHTML = html;
                const next = holder.firstElementChild;
                // 内容没变就不替换节点，避免鼠标正停在下拉上时被刷新打断
                if (next && next.innerHTML !== play.innerHTML) play.replaceWith(next);
            }
        }
    });
}

/* ==========================================================================
 * 房间健康检查展示
 * - 数据源：/alert/status 的 healthRooms（后端 RoomHealthMonitor.describe()）
 * - 卡片上一条健康状态条，点开看该房间详情；工具栏「健康总览」按严重程度列全部房间
 * - 与房间列表分开拉取：跟随 30 秒刷新顺带更新，失败静默保留上一次结果
 * ========================================================================== */

// 房间 key -> 健康条目；healthState 记录开关、周期与最近一次拉取结果
const roomHealthCache = new Map();
const healthState = {
    loaded: false,
    fetchFailed: false,
    checkedAt: 0,
    recordEnabled: false,
    danmakuEnabled: false,
    refreshEnabled: false,
    failureLimit: 3,
    intervals: {},
    // 平台级风控快照：{platforms:[], pausedRooms:[], ...}，健康总览顶部展示
    risk: null,
};
let healthFetching = false;

const HEALTH_LEVEL_WEIGHT = {off: 0, ok: 1, warn: 2, error: 3};

// 拉取健康状态：静默失败，不打断房间列表刷新
async function refreshHealthStatus() {
    if (healthFetching) return;
    healthFetching = true;
    try {
        const res = await authFetch((window.MainUrl || "") + "alert/status?_t=" + Date.now(), {
            method: "GET",
            credentials: "include",
            cache: "no-store"
        }, API_AUTH_MODE.NORMAL);
        if (!res.ok) throw new Error("HTTP " + res.status);
        const body = await res.json();
        if (!body || body.code !== 0 || !body.data) {
            throw new Error((body && body.message) || "返回数据异常");
        }
        const data = body.data;
        healthState.recordEnabled = !!data.healthEnabled;
        healthState.danmakuEnabled = !!data.danmakuHealthEnabled;
        healthState.refreshEnabled = !!data.refreshHealthEnabled;
        healthState.failureLimit = Math.max(1, healthNum(data.refreshHealthFailureLimit) || 3);
        healthState.intervals = {
            record: healthNum(data.healthIntervalSec),
            danmaku: healthNum(data.danmakuHealthIntervalSec),
            refresh: healthNum(data.refreshHealthIntervalSec),
        };
        healthState.loaded = true;
        healthState.fetchFailed = false;
        healthState.checkedAt = Date.now();
        healthState.risk = (data.risk && typeof data.risk === "object") ? data.risk : null;
        roomHealthCache.clear();
        (Array.isArray(data.healthRooms) ? data.healthRooms : []).forEach(function (item) {
            if (item && item.key) roomHealthCache.set(String(item.key), item);
        });
    } catch (e) {
        healthState.fetchFailed = true;
        console.warn("[health] 健康状态获取失败：", e && e.message ? e.message : e);
    } finally {
        healthFetching = false;
        applyHealthToCards();
        updateHealthToolbar();
    }
}

function healthNum(value) {
    const n = Number(value);
    return isFinite(n) ? n : 0;
}

function healthBytes(bytes) {
    const n = Number(bytes);
    if (!isFinite(n) || n <= 0) return "—";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let index = 0;
    let value = n;
    while (value >= 1024 && index < units.length - 1) {
        value /= 1024;
        index++;
    }
    return (index === 0 ? value : value.toFixed(value >= 100 ? 0 : 1)) + " " + units[index];
}

// 相对时间：健康状态看「多久之前」比看绝对时间更直观
function healthAgo(ms) {
    const time = healthNum(ms);
    if (time <= 0) return "未知";
    const diff = Date.now() - time;
    if (diff < 10000) return "刚刚";
    if (diff < 60000) return Math.round(diff / 1000) + " 秒前";
    if (diff < 3600000) return Math.round(diff / 60000) + " 分钟前";
    if (diff < 86400000) return Math.round(diff / 3600000) + " 小时前";
    return Math.round(diff / 86400000) + " 天前";
}

// 详情里空间有限，时间只留「月-日 时:分:秒」，完整日期放 title
function healthClock(ms) {
    const time = healthNum(ms);
    if (time <= 0) return "—";
    const d = new Date(time);
    if (isNaN(d.getTime())) return "—";
    const pad = function (n) {
        return (n < 10 ? "0" : "") + n;
    };
    return pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " "
        + pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
}

// 秒数转「m:ss」，用于风控暂停/降频的剩余时长
function healthDuration(sec) {
    const total = Math.max(0, Math.round(healthNum(sec)));
    const m = Math.floor(total / 60);
    const s = total % 60;
    if (m <= 0) return s + " 秒";
    return m + ":" + (s < 10 ? "0" : "") + s;
}

// data 里的房间名形如「昵称 [DouYin]」，展示时把平台换成中文
function healthRoomLabel(h, fallback) {
    const raw = String((h && h.room) || fallback || "");
    const matched = raw.match(/^(.*?)\s*\[([^\]]+)\]$/);
    if (!matched) return raw;
    const platform = (typeof platformName !== "undefined" && platformName[matched[2]]) || matched[2];
    return matched[1] + " [" + platform + "]";
}

/**
 * 把一条 healthRooms 原始数据翻译成展示模型
 * @returns {{level:string, summary:string, reason:string, checks:Array}}
 */
function buildHealthView(h) {
    if (!h) {
        return {level: "unknown", summary: "读取中…", reason: "", checks: []};
    }

    // ---------- 监听刷新 ----------
    const refresh = {
        id: "refresh", name: "刷新", icon: "fa-refresh",
        level: "off", short: "未启用", tip: "监听刷新健康检查未启用",
        details: [], reason: "",
    };
    if (healthState.refreshEnabled) {
        const attempts = healthNum(h.refreshAttempts);
        const failures = healthNum(h.refreshFailures);
        const consec = healthNum(h.refreshConsecutiveFailures);
        const limit = Math.max(1, healthNum(healthState.failureLimit) || 3);
        refresh.level = consec >= limit ? "error" : (consec > 0 ? "warn" : "ok");
        refresh.short = consec > 0 ? "失败 " + consec : "正常";
        refresh.tip = consec > 0
            ? "监听刷新连续失败 " + consec + " 次" + (h.refreshLastError ? "：" + h.refreshLastError : "")
            : "监听数据刷新正常" + (h.refreshLastSuccessMs ? "，最近一次成功在" + healthAgo(h.refreshLastSuccessMs) : "");
        refresh.details = [
            ["本场尝试", attempts + " 次"],
            ["累计失败", failures + " 次"],
            ["连续失败", consec + " 次（阈值 " + limit + "）"],
            ["最近成功", h.refreshLastSuccessMs ? healthClock(h.refreshLastSuccessMs) : "本场暂无"],
        ];
        if (h.refreshLastFailureMs) {
            refresh.details.push(["最近失败", healthClock(h.refreshLastFailureMs)]);
        }
        if (h.refreshLastCostMs) {
            refresh.details.push(["刷新耗时", healthNum(h.refreshLastCostMs) + " ms"]);
        }
        if (h.refreshLastError) {
            refresh.reason = h.refreshLastError;
        }
    }

    // ---------- 弹幕连接 ----------
    const danmaku = {
        id: "danmaku", name: "弹幕", icon: "fa-commenting",
        level: "off", short: "未启用", tip: "弹幕连接健康检查未启用",
        details: [], reason: "",
    };
    if (healthState.danmakuEnabled) {
        const connected = !!h.danmakuConnected;
        const stateText = (h.danmakuState && String(h.danmakuState).trim()) || "";
        if (!h.danmakuEnabled) {
            danmaku.level = "off";
            danmaku.short = "未开启";
            danmaku.tip = "本场未开启弹幕记录，不检查连接状态";
        } else if (connected) {
            danmaku.level = "ok";
            danmaku.short = "已连接";
            danmaku.tip = "弹幕连接正常" + (stateText ? "：" + stateText : "");
        } else {
            danmaku.level = "warn";
            danmaku.short = "未连接";
            danmaku.tip = stateText || "弹幕连接已断开";
            danmaku.reason = (stateText || "弹幕连接已断开") + "，健康检查会自动尝试重连（每场最多 3 次，间隔 5 分钟）";
        }
        danmaku.details = [
            ["本场弹幕", h.danmakuEnabled ? "已开启" : "未开启"],
            ["连接状态", connected ? "已连接" : "未连接"],
        ];
        if (h.danmakuConnectedSinceMs) {
            danmaku.details.push([connected ? "连接于" : "上次连接", healthAgo(h.danmakuConnectedSinceMs)]);
        }
        if (h.danmakuLastActiveMs) {
            danmaku.details.push(["最近数据", healthAgo(h.danmakuLastActiveMs)]);
        }
        if (healthNum(h.danmakuReconnectCount) > 0) {
            danmaku.details.push(["自动重连", healthNum(h.danmakuReconnectCount) + " 次"]);
        }
        if (healthNum(h.danmakuStallCount) > 0) {
            danmaku.details.push(["判定掉线", healthNum(h.danmakuStallCount) + " 次"]);
        }
    }

    // ---------- 录制 ----------
    const record = {
        id: "record", name: "录制", icon: "fa-video-camera",
        level: "off", short: "未启用", tip: "录制健康检查未启用",
        details: [], reason: "",
    };
    if (healthState.recordEnabled) {
        const stalls = healthNum(h.stallCount);
        const restarts = healthNum(h.restartCount);
        record.level = stalls > 0 ? "warn" : "ok";
        record.short = stalls > 0 ? "停滞 " + stalls : "正常";
        record.tip = stalls > 0
            ? "检测到录制停滞 " + stalls + " 次" + (restarts > 0 ? "，已自动重启 " + restarts + " 次" : "")
            : "录制状态正常" + (restarts > 0 ? "，本场自动重启 " + restarts + " 次" : "");
        record.details = [
            ["当前状态", h.recording ? "录制中" : "未录制"],
            ["录制文件", healthBytes(h.sizeBytes)],
            ["录制停滞", stalls + " 次"],
            ["自动重启", restarts + " 次"],
        ];
    }

    // ---------- 风控退避 ----------
    // 只在真的被暂停时出现。这不是「异常」，是主动退避，所以用 warn 而不是 error。
    let risk = null;
    const riskUntil = healthNum(h.riskUntilMs);
    const riskRemain = riskUntil > 0
        ? Math.max(0, Math.round((riskUntil - Date.now()) / 1000))
        : Math.max(0, Math.round(healthNum(h.riskRemainSec)));
    if (h.riskPaused && riskRemain > 0) {
        const riskReason = String(h.riskReason || "").trim();
        const streakLimit = healthNum(healthState.risk && healthState.risk.roomStreakLimit);
        risk = {
            id: "risk", name: "风控", icon: "fa-shield",
            level: "warn",
            short: "暂停 " + healthDuration(riskRemain),
            tip: "平台风控拦截，已暂停本房间刷新，剩余 " + healthDuration(riskRemain)
                + (riskReason ? "（最近一次命中：" + riskReason + "）" : ""),
            details: [
                ["剩余暂停", healthDuration(riskRemain)],
                ["最近命中", riskReason || "—"],
                ["累计暂停", healthNum(h.riskStrikes) + " 次"],
                ["连续被拦分", streakLimit > 0
                    ? healthNum(h.riskConsecutive) + " / " + streakLimit
                    : String(healthNum(h.riskConsecutive))],
                ["恢复时间", riskUntil > 0 ? healthClock(riskUntil) : "约 " + healthDuration(riskRemain) + "后"],
            ],
            reason: "连续多轮刷新被平台风控拦截，已暂停本房间刷新"
                + (riskReason ? "（最近一次：" + riskReason + "）" : "")
                + "；录制中的流与弹幕连接不受影响。",
        };
    }

    // 展示顺序：录制 → 弹幕 → 刷新（详情弹窗里刷新单独占整行），风控只在暂停时追加
    const checks = [record, danmaku, refresh];
    if (risk) checks.push(risk);

    // ---------- 汇总 ----------
    let level = "off";
    let warnCount = 0;
    let errorCount = 0;
    let reason = "";
    checks.forEach(function (check) {
        if (HEALTH_LEVEL_WEIGHT[check.level] > HEALTH_LEVEL_WEIGHT[level]) level = check.level;
        if (check.level === "warn") warnCount++;
        if (check.level === "error") errorCount++;
    });
    // 总览里只留一句原因：风控暂停最能解释「为什么这一轮没动」，其次是刷新失败、弹幕、录制
    [risk, refresh, danmaku, record].some(function (check) {
        if (!check || !check.reason) return false;
        reason = check.name + "：" + check.reason;
        return true;
    });
    let summary = "运行正常";
    if (level === "error") summary = errorCount + " 项异常";
    else if (level === "warn") summary = warnCount + " 项需关注";
    else if (level === "off") summary = "检查未启用";
    return {level: level, summary: summary, reason: reason, checks: checks};
}

// 卡片里的健康状态条（外层节点由 renderRoomHealthStrip 生成）
function healthStripInnerHtml(h, view) {
    if (!view) {
        return `<span class="lml-health-main">
                    <i class="fa fa-heartbeat"></i><b>健康</b>
                    <span class="lml-health-summary">读取中…</span>
                </span>`;
    }
    const pills = view.checks
        .filter(function (check) {
            return check.level !== "off";
        })
        .map(function (check) {
            return `<span class="lml-health-pill is-${check.level}" title="${escapeHtml(check.tip)}">${escapeHtml(check.name)}·${escapeHtml(check.short)}</span>`;
        })
        .join("");
    return `<span class="lml-health-main">
                <i class="fa fa-heartbeat"></i><b>健康</b>
                <span class="lml-health-summary">${escapeHtml(view.summary)}</span>
            </span>
            <span class="lml-health-pills">${pills || `<span class="lml-health-pill is-off">检查未启用</span>`}</span>
            <i class="fa fa-angle-right"></i>`;
}

function renderRoomHealthStrip(key) {
    const h = roomHealthCache.get(key);
    const view = h ? buildHealthView(h) : null;
    const level = view ? view.level : "unknown";
    const hidden = healthState.loaded && !h ? " is-hidden" : "";
    return `<button type="button" class="lml-health is-${level}${hidden}"
                    data-health-key="${escapeHtml(key)}" data-health-act="detail"
                    title="查看该房间的录制、弹幕连接、监听刷新与风控退避情况">
                ${healthStripInnerHtml(h, view)}
            </button>`;
}

// 房间列表刷新后，把最新健康状态贴回卡片（避免为健康数据重建整张卡片）
function applyHealthToCards() {
    document.querySelectorAll(".lml-health[data-health-key]").forEach(function (node) {
        const key = String(node.getAttribute("data-health-key"));
        const h = roomHealthCache.get(key);
        // 已经拉到过数据、但这份数据里没有该房间：多半未开播/未纳入检查，整条隐藏
        if (healthState.loaded && !h) {
            node.classList.add("is-hidden");
            return;
        }
        node.classList.remove("is-hidden");
        const view = h ? buildHealthView(h) : null;
        node.className = "lml-health is-" + (view ? view.level : "unknown");
        node.innerHTML = healthStripInnerHtml(h, view);
    });
}

function updateHealthToolbar() {
    const chip = document.getElementById("health-chip");
    const label = document.getElementById("health-summary");
    if (!chip || !label) return;
    const setState = function (level, text, tip) {
        chip.className = "lml-health-chip is-" + level;
        chip.title = "房间健康：" + (tip || text) + "，点击查看详情";
        label.textContent = text;
    };
    if (!healthState.loaded) {
        setState(healthState.fetchFailed ? "off" : "unknown", healthState.fetchFailed ? "不可用" : "检查中");
        return;
    }
    // 三类检查全部关掉时没有房间可统计，先报「未启用」，避免误读成没有房间
    if (!healthState.recordEnabled && !healthState.danmakuEnabled && !healthState.refreshEnabled) {
        setState("off", "检查未启用");
        return;
    }
    if (!roomHealthCache.size) {
        setState("off", "暂无房间");
        return;
    }
    let warn = 0;
    let error = 0;
    roomHealthCache.forEach(function (h) {
        const view = buildHealthView(h);
        if (view.level === "error") error++;
        else if (view.level === "warn") warn++;
    });
    // 具体数量放在悬停提示里，避免和右侧「N 个房间」两个数字并排互相干扰
    if (error > 0) {
        setState("error", "存在异常", error + " 个房间异常" + (warn > 0 ? "、" + warn + " 个房间需关注" : ""));
    } else if (warn > 0) {
        setState("warn", "需关注", warn + " 个房间需关注");
    } else {
        setState("ok", "全部正常");
    }
}

function healthCheckCardHtml(check) {
    const kvs = (check.details || []).map(function (pair) {
        return `<div><dt>${escapeHtml(pair[0])}</dt><dd title="${escapeHtml(pair[1])}">${escapeHtml(pair[1])}</dd></div>`;
    }).join("");
    const reason = check.reason
        ? `<p class="lml-hd-reason${check.level === "error" ? " is-error" : ""}"><i class="fa fa-info-circle"></i>${escapeHtml(check.reason)}</p>`
        : "";
    // 监听刷新字段最多，详情里单独占整行并排在最前
    const wide = check.id === "refresh" ? " is-wide" : "";
    return `<section class="lml-hd-check is-${check.level}${wide}">
                <header>
                    <i class="fa ${check.icon}"></i>${escapeHtml(check.name)}
                    <span class="lml-hd-check-state">${escapeHtml(check.short)}</span>
                </header>
                ${kvs ? `<dl class="lml-hd-kv">${kvs}</dl>` : ""}
                ${reason}
            </section>`;
}

// 单个房间的健康详情弹窗；从「健康总览」点进来时给一个返回按钮，不用关掉再重开
function openRoomHealthDetail(key, fromOverview) {
    const h = roomHealthCache.get(String(key));
    if (!h) {
        notifyDialog("该房间暂时没有健康检查数据，可能未开播或健康检查未启用。", {title: "房间健康", tone: "warn"});
        return;
    }
    const view = buildHealthView(h);
    const icon = view.level === "ok" ? "fa-heartbeat" : "fa-exclamation-triangle";
    const sub = [
        h.living ? "直播中" : "未直播",
        h.recording ? "录制中" : "未录制",
        h.danmakuEnabled ? "弹幕已开启" : "",
    ].filter(Boolean).join(" · ");
    const intervals = healthState.intervals || {};
    const cycle = [];
    if (healthState.recordEnabled && intervals.record) cycle.push("录制 " + intervals.record + " 秒");
    if (healthState.danmakuEnabled && intervals.danmaku) cycle.push("弹幕 " + intervals.danmaku + " 秒");
    if (healthState.refreshEnabled && intervals.refresh) cycle.push("刷新 " + intervals.refresh + " 秒");
    const html = `<div class="lml-hd">
            <div class="lml-hd-summary is-${view.level}">
                <div class="lml-hd-icon"><i class="fa ${icon}"></i></div>
                <div class="lml-hd-main">
                    <p class="lml-hd-title">${escapeHtml(view.summary)}</p>
                    <p class="lml-hd-sub">${escapeHtml(healthRoomLabel(h, String(key)))} · ${escapeHtml(sub)}</p>
                </div>
                <span class="lml-hd-updated">${escapeHtml(healthAgo(healthState.checkedAt))}更新</span>
            </div>
            <div class="lml-hd-checks">${view.checks.map(healthCheckCardHtml).join("")}</div>
            <p class="lml-hd-foot">
                健康检查由后端定时运行${cycle.length ? "（" + escapeHtml(cycle.join(" · ")) + "）" : ""}；异常会写入告警记录，可在「直播历史数据 → 告警记录」中查看完整原因。
            </p>
        </div>`;
    const footer = [];
    if (fromOverview) {
        footer.push({
            text: "返回总览",
            className: "bg-white text-gray-700 border border-gray-300 hover:bg-gray-50 focus:ring-gray-300",
            onClick: function () {
                openHealthOverview();
            },
        });
    }
    footer.push({
        text: "关闭",
        className: "bg-gray-200 text-gray-800 hover:bg-gray-300 focus:ring-gray-400",
        onClick: closeModal,
    });
    setModalContent("房间健康 · " + healthRoomLabel(h, key), html, footer, {maxWidth: "46rem"});
}

// 健康总览顶部的「平台风控」区块：各平台拦截比例 + 降频状态 + 当前暂停房间
function buildRiskOverviewHtml() {
    const risk = healthState.risk;
    if (!risk) return "";
    const platforms = Array.isArray(risk.platforms) ? risk.platforms : [];
    const paused = Array.isArray(risk.pausedRooms) ? risk.pausedRooms : [];
    if (!platforms.length && !paused.length) return "";

    const chips = platforms.map(function (p) {
        const samples = healthNum(p.samples);
        const blocked = healthNum(p.blocked);
        const sampleMin = healthNum(p.sampleMin);
        const ratio = samples > 0 ? Math.round(blocked * 100 / samples) : 0;
        const sampling = sampleMin > 0 && samples < sampleMin;
        const slowed = !!p.slowdown;
        const level = slowed ? "warn" : (sampling ? "off" : (ratio > 0 ? "warn" : "ok"));
        const tip = "最近 " + samples + " 轮监听刷新中 " + blocked + " 轮被平台风控拦截（" + ratio + "%）"
            + (sampling ? "；样本不足 " + sampleMin + " 轮，暂不判定降频" : "")
            + (slowed
                ? "；已把该平台房间的轮询间隔放慢 ×" + healthNum(p.slowdownFactor || 2)
                    + "，剩余 " + healthDuration(p.slowdownRemainSec)
                : "");
        const text = (p.name || p.platform) + " 拦截 " + blocked + "/" + samples + "（" + ratio + "%）"
            + (slowed ? " · 降频 " + healthDuration(p.slowdownRemainSec) : "");
        return `<span class="lml-health-pill is-${level}" title="${escapeHtml(tip)}">${escapeHtml(text)}</span>`;
    }).join("");

    const pausedHtml = paused.length
        ? `<p class="lml-ho-risk-note">${paused.length} 个房间暂停刷新：`
            + paused.map(function (r) {
                return `<b>${escapeHtml(String(r.key))}</b> ${escapeHtml(healthDuration(r.remainSec))}`;
            }).join("、")
            + `</p>`
        : "";

    return `<section class="lml-ho-risk">
                <div class="lml-ho-risk-head">
                    <span><i class="fa fa-shield"></i>平台风控</span>
                    <span class="lml-ho-risk-hint">按拦截比例判定，与各房间刷新间隔无关</span>
                </div>
                <div class="lml-ho-risk-pills">${chips || `<span class="lml-health-pill is-off">暂无拦截样本</span>`}</div>
                ${pausedHtml}
            </section>`;
}

// 全部房间的健康总览：按严重程度排序，点一行进单房间详情
function openHealthOverview() {
    if (!healthState.loaded && !roomHealthCache.size) {
        notifyDialog(healthState.fetchFailed
            ? "健康状态接口暂时不可用，请稍后重试。"
            : "健康状态还在读取，请稍候。", {title: "健康总览", tone: "warn"});
        return;
    }
    const order = {error: 0, warn: 1, ok: 2, off: 3, unknown: 4};
    const rows = Array.from(roomHealthCache.keys()).map(function (key) {
        const h = roomHealthCache.get(key);
        return {key: key, h: h, view: buildHealthView(h)};
    }).sort(function (a, b) {
        const wa = order[a.view.level] === undefined ? 9 : order[a.view.level];
        const wb = order[b.view.level] === undefined ? 9 : order[b.view.level];
        if (wa !== wb) return wa - wb;
        return String(a.h.room || a.key).localeCompare(String(b.h.room || b.key));
    });

    let error = 0;
    let warn = 0;
    rows.forEach(function (row) {
        if (row.view.level === "error") error++;
        else if (row.view.level === "warn") warn++;
    });
    const headline = error > 0
        ? `<span class="is-error">${error} 个房间异常</span>${warn ? " · " + warn + " 个需关注" : ""}`
        : (warn > 0 ? `<span class="is-warn">${warn} 个房间需关注</span>` : `<span class="is-ok">所有房间运行正常</span>`);

    const list = rows.map(function (row) {
        const h = row.h;
        const view = row.view;
        const pills = view.checks.map(function (check) {
            return `<span class="lml-health-pill is-${check.level}" title="${escapeHtml(check.tip)}">${escapeHtml(check.name)}·${escapeHtml(check.short)}</span>`;
        }).join("");
        const sub = view.reason
            ? `<span class="lml-ho-sub" title="${escapeHtml(view.reason)}">${escapeHtml(view.reason)}</span>`
            : `<span class="lml-ho-sub">${escapeHtml(h.recording ? "录制中" : (h.living ? "直播中，未录制" : "未直播"))}</span>`;
        return `<button type="button" class="lml-ho-row is-${view.level}" data-health-open="${escapeHtml(row.key)}">
                    <span class="lml-ho-dot"></span>
                    <span class="lml-ho-main">
                        <span class="lml-ho-name">${escapeHtml(healthRoomLabel(h, row.key))}</span>
                        ${sub}
                    </span>
                    <span class="lml-ho-pills">${pills}</span>
                    <i class="fa fa-angle-right"></i>
                </button>`;
    }).join("");

    const html = `<div class="lml-ho">
            <div class="lml-ho-head">
                <span class="lml-ho-headline">${headline}</span>
                <span class="lml-ho-time">${escapeHtml(healthAgo(healthState.checkedAt))}更新</span>
            </div>
            ${buildRiskOverviewHtml()}
            <div class="lml-ho-list">${list || `<div class="lml-ho-empty">当前没有纳入健康检查的房间</div>`}</div>
            <p class="lml-hd-foot">点任意一行查看明细；数据随房间列表每 30 秒刷新一次，拉取失败时保留上次结果。</p>
        </div>`;

    setModalContent("健康总览", html, [{
        text: "关闭",
        className: "bg-gray-200 text-gray-800 hover:bg-gray-300 focus:ring-gray-400",
        onClick: closeModal,
    }], {maxWidth: "48rem"});
}

/**
 * 卡片按钮统一事件委托：按钮只需带 data-act（可选 data-key/data-flag）
 * 房间对象从 roomCache 取，避免把 key 拼进 onclick 属性
 */
function initRoomCardActions() {
    // 「更多」下拉：点击展开，点空白/菜单项/滚动时收起
    function closeAllMoreMenus(except) {
        document.querySelectorAll(".lml-more.is-open").forEach(function (box) {
            if (box !== except) box.classList.remove("is-open");
        });
    }

    document.addEventListener("click", function (event) {
        // 健康状态：卡片状态条 / 工具栏总览 / 总览弹窗里的房间行
        const healthBtn = event.target.closest("[data-health-act]");
        if (healthBtn) {
            event.preventDefault();
            if (healthBtn.dataset.healthAct === "overview") {
                openHealthOverview();
            } else if (healthBtn.dataset.healthAct === "detail") {
                openRoomHealthDetail(healthBtn.dataset.healthKey);
            }
            return;
        }
        const healthRow = event.target.closest("[data-health-open]");
        if (healthRow) {
            event.preventDefault();
            openRoomHealthDetail(healthRow.dataset.healthOpen, true);
            return;
        }

        const toggle = event.target.closest("[data-more-toggle]");
        if (toggle) {
            const box = toggle.closest(".lml-more");
            const willOpen = !box.classList.contains("is-open");
            closeAllMoreMenus();
            box.classList.toggle("is-open", willOpen);
            return;
        }
        // 点在菜单外：全部收起（菜单项自身带 data-act，交给下面的委托处理）
        if (!event.target.closest(".lml-more-menu")) closeAllMoreMenus();

        const btn = event.target.closest("[data-act]");
        if (!btn) return;
        const act = btn.dataset.act;
        const key = btn.dataset.key;
        const item = roomCache.get(key);
        closeAllMoreMenus();
        switch (act) {
            case "refresh":
                actionRefresh(key);
                break;
            case "monitor":
                actionMonitor(key, btn.dataset.flag === "true");
                break;
            case "record":
                actionRecord(key, btn.dataset.flag === "true");
                break;
            case "subtitle":
                actionSubtitle(key, btn.dataset.flag === "true");
                break;
            case "del":
                delRoom(key);
                break;
            case "files":
                showFileSelectModal(key);
                break;
            case "setting":
                if (item) actionSetting(key, item.room);
                break;
        }
    });
}

// 记录本次渲染的房间，供事件委托查询
function cacheRooms(list) {
    roomCache.clear();
    (list || []).forEach((item) => roomCache.set(item.key, item));
}

/* ==========================================================================
 * 直播间模糊检索
 * - 子串命中优先；未命中时按「字符顺序包含」做子序列匹配（fzf 式）
 * - 空格分隔多个关键词时要求全部命中
 * - 只做 DOM 显隐，不重新请求、不重建卡片，定时刷新后自动保持过滤状态
 * ========================================================================== */

let roomFilterQuery = "";

// 单个关键词与单条文本的模糊匹配
function fuzzyMatch(text, query) {
    if (!query) return true;
    if (!text) return false;
    if (text.indexOf(query) > -1) return true;
    let qi = 0;
    for (let i = 0; i < text.length && qi < query.length; i++) {
        if (text[i] === query[qi]) qi++;
    }
    return qi === query.length;
}

function matchSearchText(text, tokens) {
    if (!tokens.length) return true;
    return tokens.every((t) => fuzzyMatch(text, t));
}

function setRoomFilter(query) {
    roomFilterQuery = query || "";
    applyRoomFilter();
}

// 按当前关键词过滤两个房间列表，并更新分区计数
function applyRoomFilter() {
    const tokens = String(roomFilterQuery || "")
        .toLowerCase()
        .split(/\s+/)
        .filter(Boolean);

    [
        { container: "living-rooms-container", count: "living-count" },
        { container: "not-living-rooms-container", count: "not-living-count" },
    ].forEach(function (section) {
        const box = document.getElementById(section.container);
        const countEl = document.getElementById(section.count);
        if (!box) return;

        const cards = Array.from(box.querySelectorAll(".lml-card"));
        let total = 0;
        let hit = 0;
        cards.forEach(function (card) {
            total++;
            const matched = matchSearchText(card.dataset.search || "", tokens);
            card.classList.toggle("is-hidden", !matched);
            if (matched) hit++;
        });

        if (countEl) {
            countEl.textContent = tokens.length
                ? `命中 ${hit} / ${total} 个房间`
                : `${total} 个房间`;
        }

        // 有数据但全部被过滤掉时给个提示（结构里的常驻空态不参与）
        let emptyTip = box.querySelector(".lml-filter-empty");
        // 注意：过滤提示自身也带 lml-empty 类，判断常驻空态时必须把它排除，
        // 否则一旦创建过提示，下一轮就会被当成“页面本身暂无房间”而提前 return，提示永远清不掉。
        const isEmptyState = box.querySelector(".lml-empty:not(.lml-filter-empty)");
        if (isEmptyState) return; // 页面本身已经显示“暂无房间”，无需再加一层

        if (tokens.length && total > 0 && hit === 0) {
            if (!emptyTip) {
                emptyTip = document.createElement("div");
                emptyTip.className = "lml-empty lml-filter-empty";
                box.appendChild(emptyTip);
            }
            emptyTip.textContent = `没有匹配「${roomFilterQuery.trim()}」的直播间`;
            emptyTip.classList.remove("is-hidden");
        } else if (emptyTip) {
            emptyTip.classList.add("is-hidden");
        }
    });
}

// 绑定搜索框：输入即过滤，✕ 清空，Esc 清空
function initRoomSearch() {
    const input = document.getElementById("room-search");
    const wrap = document.getElementById("room-search-wrap");
    const clearBtn = document.getElementById("room-search-clear");
    if (!input) return;

    let timer = null;
    input.addEventListener("input", function () {
        const value = input.value;
        if (wrap) wrap.classList.toggle("has-value", !!value);
        if (timer) clearTimeout(timer);
        timer = setTimeout(function () {
            setRoomFilter(value);
        }, 120);
    });

    function reset() {
        // 取消还没执行的防抖任务，否则清空后旧关键词可能被重新应用
        if (timer) {
            clearTimeout(timer);
            timer = null;
        }
        input.value = "";
        if (wrap) wrap.classList.remove("has-value");
        setRoomFilter("");
        input.focus();
    }

    if (clearBtn) clearBtn.addEventListener("click", reset);
    input.addEventListener("keydown", function (e) {
        if (e.key === "Escape") reset();
    });
}
