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
                            ? `<img src="${safeUrl(room.avatar)}" alt="${escapeHtml(room.nickname || "未知主播")}" class="lml-avatar" loading="lazy" referrerpolicy="no-referrer">`
                            : `<div class="lml-avatar"><i class="fa fa-user"></i></div>`}
                        <div class="lml-author-meta">
                            <h3 class="lml-nickname" title="${escapeHtml(room.nickname || "未知主播")}">${escapeHtml(room.nickname || "未知主播")}</h3>
                            <div class="lml-chips">
                                <span class="lml-chip is-platform ${PLATFORM_CHIP_CLASS[room.platform] || ""}">${escapeHtml(platformName[room.platform] || "未知平台")}</span>
                                <span class="lml-chip">房间ID ${escapeHtml(room.id || "未知")}</span>
                                <span class="lml-chip">更新于 ${formatDateSafe(room.updateTime)} · 频率 ${delay ? escapeHtml(delay) + "s" : "未知"}</span>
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

// 创建直播中房间元素
function createLivingRoomElement(item, index) {
    const room = item.room || {};
    const recorder = item.recorder || {};
    const key = escapeHtml(item.key);
    // 弹幕录制：抖音、B 站支持，标识取运行时真实状态（弹幕连接是否在跑）
    const subtitleSupported = item.subtitleSupported !== undefined ? !!item.subtitleSupported : (room.platform === "DouYin" || room.platform === "Bili");
    const subtitleOn = subtitleSupported && !!item.isOpenSubtitle;

    // 创建元素
    const div = document.createElement("div");
    const isRecord = !!recorder.isRecord;
    // 已提交创建、尚未进入运行状态的启动空窗期
    const recordPending = !isRecord && (!!recorder.pending || !!item.recordPending);
    div.className = "lml-card is-live" + (isRecord ? " is-recording" : "");
    div.dataset.key = item.key;
    div.dataset.search = buildSearchText(item);
    div.style.animationDelay = `${Math.min(index, 10) * 0.04}s`;

    // 统一信息网格（开始时间、当前在线、最高在线、总观看、点赞数）
    let infoGridItems = createLivingStatsGridItems(room);

    // 确定当前显示的观众数（用于封面显示）
    let displayViewers = 0;
    //纯享播放按钮
    let platVideoButton = getPlayVideoSelectButton("纯享播放", room.streams);
    if (room.platform === "Bili") {
        displayViewers = room.onlineCount || 0;
        // B 站 CDN 校验 Referer，直接用 FLVPlayer 会 403；
        // 这里走本机 /proxy 补 Referer，并使用 AVC FLV 播放流（flv.js 不支持 HEVC/HLS）
        platVideoButton = getPlayVideoSelectButton("纯享播放", room.playStreams, true);
    } else if (room.platform === "DouYin") {
        displayViewers = room.userCountStr || 0;
    }
    div.innerHTML = `${createRoomHeadElement(item)}
                    <div class="lml-card-body">
                        <!-- 直播封面与信息 -->
                        <div class="lml-main" title="${escapeHtml(room.statistics || "")}">
                            <div class="lml-cover">
                                ${room.cover
                                    ? `<img src="${safeUrl(room.cover)}" alt="直播封面" loading="lazy" referrerpolicy="no-referrer">`
                                    : `<div class="lml-cover-empty"><i class="fa fa-television"></i></div>`}
                                <div class="viewer-count">${formatNumber(displayViewers)} 观众</div>
                            </div>

                            <div class="lml-detail">
                                <h4 class="lml-room-title" title="${escapeHtml(room.title || "无标题")}">${escapeHtml(room.title || "无标题")}</h4>
                                <div class="lml-info-grid is-live-stats">
                                    ${infoGridItems}
                                </div>
                            </div>
                        </div>

                        <!-- 录制信息 -->
                        <div class="lml-record ${isRecord ? "is-recording" : ""}">
                            <div class="lml-record-head">
                                <span class="lml-record-name">
                                    <i class="fa fa-film"></i>录制状态: ${isRecord ? escapeHtml(recorder.definition || "-") : (recordPending ? "启动中" : "未开启录制")}
                                </span>
                                <span class="lml-badge ${isRecord ? "is-recording" : "is-offline"}">
                                    <i class="fa fa-circle"></i>${isRecord ? "正在录制" : (recordPending ? "录制启动中" : "未录制")}
                                </span>
                                ${subtitleSupported ? `<span class="lml-badge ${subtitleOn ? "is-recording" : "is-offline"}">
                                    <i class="fa fa-commenting"></i>弹幕${subtitleOn ? "已开启" : "未开启"}
                                </span>` : ""}
                            </div>
                            ${isRecord ? `<div class="lml-record-grid">
                                ${infoItem("fa-clock-o", `<span class="record-time">${escapeHtml(recordField(recorder.msg, 0))}</span>`)}
                                ${infoItem("fa-file-video-o", escapeHtml(recordField(recorder.msg, 1)))}
                                ${infoItem("fa-film", escapeHtml(recordField(recorder.msg, 2)))}
                                ${infoItem("fa-signal", escapeHtml(recordField(recorder.msg, 3)))}
                            </div>

                            <div class="lml-path" title="${escapeHtml(recorder.path || "无路径信息")}">
                                <i class="fa fa-folder-open"></i>
                                <span>保存路径: ${escapeHtml(recorder.path || "无路径信息")}</span>
                            </div>` : ""}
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
                            ${subtitleSupported ? `<button type="button" data-act="subtitle" data-key="${key}" data-flag="${!subtitleOn}"
                                    class="lml-act ${subtitleOn ? "is-off" : "is-on"}" title="弹幕录制${subtitleOn ? "进行中，点击停止" : "未开启，点击开始"}">
                                <i class="fa ${subtitleOn ? "fa-comment-o" : "fa-commenting"}"></i>
                                <span>${subtitleOn ? "停止弹幕" : "开启弹幕"}</span>
                            </button>` : ""}
                            <button type="button" data-act="record" data-key="${key}" data-flag="${!isRecord}"
                                    class="lml-act ${isRecord ? "is-off" : "is-on"}" ${recordPending ? "disabled" : ""}
                                    title="${recordPending ? "录制正在启动，请稍候" : (isRecord ? "停止当前录制" : "开始录制当前直播")}">
                                <i class="fa ${isRecord ? "fa-stop" : (recordPending ? "fa-spinner fa-pulse" : "fa-video-camera")}"></i>
                                <span>${isRecord ? "停止录制" : (recordPending ? "录制启动中" : "开始录制")}</span>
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
                                    ? `<img src="${safeUrl(room.cover)}" alt="直播封面" loading="lazy" referrerpolicy="no-referrer">`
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
    let html = `<div class="lml-drop">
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
