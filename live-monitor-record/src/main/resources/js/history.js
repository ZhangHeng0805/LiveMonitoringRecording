/**
 * 直播历史数据页
 * 数据来源：live-monitor-record 的 /history/* 接口（只读，普通令牌即可）
 * 依赖：js/mainURL.js（设置 window.MainUrl）、js/util.js（getRequest / notifyDialog）
 */
(function () {
    "use strict";

    // 页面状态：筛选条件与分页都集中在这里，渲染函数只读不改
    const state = {
        days: 7,
        platform: "",
        roomId: "",
        keyword: "",
        page: 0,
        size: 10,
        total: 0,
        alertPage: 0,
        alertSize: 10,
        alertTotal: 0,
        list: [],
        loading: false
    };

    // 图表点按/悬停时共用的浮层，移动端不依赖 SVG <title> 的 hover
    let chartTip = null;

    const PLATFORM_CLASS = {
        "抖音": "douyin",
        "Bilibili": "bili",
        "快手": "kuaishou"
    };

    document.addEventListener("DOMContentLoaded", function () {
        getMainUrl();
        initChartTip();
        // 回首页必须带上 root，否则跨域/反向代理访问时会跳回 localhost:8005
        const backBtn = document.getElementById("backBtn");
        if (backBtn) {
            const root = window.MainUrl || getMainUrl();
            backBtn.href = "index.html?root=" + encodeURIComponent(root);
        }
        bindEvents();
        // 进行中的场次每秒走一次时长，页面放着不动也不会停在 0秒
        setInterval(tickLiveDurations, 1000);
        loadStatus().then(function () {
            return loadRooms();
        }).then(refreshAll).catch(function (e) {
            console.error(e);
        });
    });

    function bindEvents() {
        const seg = document.getElementById("rangeSeg");
        seg.addEventListener("click", function (e) {
            const btn = e.target.closest("button[data-days]");
            if (!btn) return;
            Array.prototype.forEach.call(seg.children, function (b) {
                b.classList.toggle("on", b === btn);
            });
            state.days = parseInt(btn.getAttribute("data-days"), 10) || 0;
            state.page = 0;
            state.alertPage = 0;
            refreshAll();
        });

        document.getElementById("platformFilter").addEventListener("change", function (e) {
            state.platform = e.target.value;
            state.page = 0;
            refreshAll();
        });

        document.getElementById("roomFilter").addEventListener("change", function (e) {
            state.roomId = e.target.value;
            state.page = 0;
            refreshAll();
        });

        // 场次检索：输入停顿 300ms 自动查，回车立即查；只刷新场次表
        const sessionSearch = document.getElementById("sessionSearch");
        let sessionTimer = null;
        function reloadSessions() {
            if (sessionTimer) {
                clearTimeout(sessionTimer);
                sessionTimer = null;
            }
            // 关键词筛选同时刷新顶部汇总和按天趋势，避免图表与明细不一致
            Promise.all([loadOverview(), loadSessions()]).catch(function (e) {
                console.error(e);
            });
        }
        if (sessionSearch) {
            sessionSearch.addEventListener("input", function () {
                state.keyword = sessionSearch.value.trim();
                state.page = 0;
                if (sessionTimer) clearTimeout(sessionTimer);
                sessionTimer = setTimeout(reloadSessions, 300);
            });
            sessionSearch.addEventListener("keydown", function (e) {
                if (e.key === "Enter") {
                    e.preventDefault();
                    state.keyword = sessionSearch.value.trim();
                    state.page = 0;
                    reloadSessions();
                }
            });
        }

        document.getElementById("refreshBtn").addEventListener("click", refreshAll);
        document.getElementById("exportBtn").addEventListener("click", exportCsv);

        // 告警筛选：分类 / 级别 / 关键词，只刷新告警区，不重新拉场次
        const alertCategory = document.getElementById("alertCategory");
        const alertLevel = document.getElementById("alertLevel");
        const alertSearch = document.getElementById("alertSearch");
        const alertReset = document.getElementById("alertReset");
        let alertTimer = null;
        function reloadAlerts(resetPage) {
            if (alertTimer) {
                clearTimeout(alertTimer);
                alertTimer = null;
            }
            if (resetPage !== false) {
                state.alertPage = 0;
            }
            loadAlerts();
        }
        if (alertCategory) alertCategory.addEventListener("change", function () { reloadAlerts(true); });
        if (alertLevel) alertLevel.addEventListener("change", function () { reloadAlerts(true); });
        if (alertSearch) {
            alertSearch.addEventListener("input", function () {
                state.alertPage = 0;
                if (alertTimer) clearTimeout(alertTimer);
                alertTimer = setTimeout(loadAlerts, 300);
            });
            alertSearch.addEventListener("keydown", function (e) {
                if (e.key === "Enter") {
                    e.preventDefault();
                    reloadAlerts(true);
                }
            });
        }
        if (alertReset) {
            alertReset.addEventListener("click", function () {
                if (alertCategory) alertCategory.value = "";
                if (alertLevel) alertLevel.value = "";
                if (alertSearch) alertSearch.value = "";
                reloadAlerts(true);
            });
        }

        document.getElementById("prevPage").addEventListener("click", function () {
            if (state.page > 0) {
                state.page--;
                loadSessions();
            }
        });

        document.getElementById("nextPage").addEventListener("click", function () {
            if ((state.page + 1) * state.size < state.total) {
                state.page++;
                loadSessions();
            }
        });

        document.getElementById("alertPrevPage").addEventListener("click", function () {
            if (state.alertPage > 0) {
                state.alertPage--;
                loadAlerts();
            }
        });

        document.getElementById("alertNextPage").addEventListener("click", function () {
            if ((state.alertPage + 1) * state.alertSize < state.alertTotal) {
                state.alertPage++;
                loadAlerts();
            }
        });

        document.getElementById("listBody").addEventListener("click", function (e) {
            const tr = e.target.closest("tr[data-id]");
            if (tr) {
                openDetail(tr.getAttribute("data-id"));
            }
        });

        // 概览柱状图：桌面悬停、手机点按都能看当天场次
        const trendBox = document.getElementById("trend");
        trendBox.addEventListener("pointermove", onTrendPointer);
        trendBox.addEventListener("pointerdown", onTrendPointer);
        trendBox.addEventListener("pointerleave", function (e) {
            if (e.pointerType !== "touch") hideChartTip();
        });
        trendBox.addEventListener("pointercancel", hideChartTip);

        // 抽屉滚动或页面滚动时，浮层不能停在旧位置
        document.getElementById("dwBody").addEventListener("scroll", hideChartTip, {passive: true});
        window.addEventListener("scroll", hideChartTip, {passive: true});

        document.getElementById("dwClose").addEventListener("click", closeDetail);
        document.getElementById("drawerMask").addEventListener("click", closeDetail);
        document.addEventListener("keydown", function (e) {
            if (e.key === "Escape") closeDetail();
        });
    }

    // ------------------------------------------------------------------ 请求

    function rangeParams() {
        const params = {};
        // 「全部」不能省略 days：服务端两个时间都为空时会按默认 7 天处理，这里用 10 年表示不限
        params.days = state.days > 0 ? state.days : 3650;
        if (state.platform) {
            params.platform = state.platform;
        }
        if (state.roomId) {
            params.roomId = state.roomId;
        }
        if (state.keyword) {
            params.keyword = state.keyword;
        }
        return params;
    }

    async function request(path, params) {
        const msg = await getRequest(path, params || {}, 15000);
        if (!msg || typeof msg !== "object") {
            return null;
        }
        if (msg.code !== 0) {
            return {error: msg.message || "查询失败"};
        }
        return msg.data;
    }

    async function loadStatus() {
        const badge = document.getElementById("storageBadge");
        const text = document.getElementById("storageText");
        try {
            const data = await request("history/status");
            if (!data || data.error) {
                badge.classList.remove("ok");
                badge.classList.add("err");
                text.textContent = "存储未开启";
                document.getElementById("hdSub").textContent = (data && data.error) || "场次存储不可用";
                return;
            }
            badge.classList.remove("err");
            badge.classList.add("ok");
            text.textContent = "存储运行中";
            document.getElementById("hdSub").textContent =
                "采样间隔 " + data.sampleIntervalSec + " 秒 · 数据库 " + shortPath(data.dbFile);
        } catch (e) {
            badge.classList.add("err");
            text.textContent = "存储状态未知";
        }
    }

    async function loadRooms() {
        const data = await request("history/rooms", {limit: 100});
        const roomSel = document.getElementById("roomFilter");
        const platSel = document.getElementById("platformFilter");
        if (!data || data.error || !Array.isArray(data)) {
            return;
        }
        // 平台下拉按实际数据填充，避免出现没有任何场次的平台
        const platforms = {};
        const roomHtml = ['<option value="">全部直播间</option>'];
        data.forEach(function (r) {
            if (r.platform) platforms[r.platform] = true;
            const label = (r.roomName || r.roomId) + "（" + (r.platform || "未知") + "）";
            roomHtml.push('<option value="' + esc(r.roomId) + '">' + esc(label) + "</option>");
        });
        roomSel.innerHTML = roomHtml.join("");
        const platHtml = ['<option value="">全部平台</option>'];
        Object.keys(platforms).forEach(function (p) {
            platHtml.push('<option value="' + esc(p) + '">' + esc(p) + "</option>");
        });
        platSel.innerHTML = platHtml.join("");
    }

    function refreshAll() {
        if (state.loading) return;
        state.loading = true;
        document.getElementById("refreshBtn").disabled = true;
        Promise.all([loadOverview(), loadSessions(), loadAlerts()]).catch(function (e) {
            console.error(e);
        }).then(function () {
            state.loading = false;
            document.getElementById("refreshBtn").disabled = false;
        });
    }

    // ------------------------------------------------------------------ 告警

    const LEVEL_LABEL = {INFO: "提示", WARN: "警告", ERROR: "严重"};

    /**
     * 告警记录：按分类 / 级别 / 关键词筛选，正文按 Markdown 渲染
     */
    async function loadAlerts() {
        const box = document.getElementById("alertList");
        const hint = document.getElementById("alertHint");
        if (!box) return;
        const catSel = document.getElementById("alertCategory");
        const lvSel = document.getElementById("alertLevel");
        const searchEl = document.getElementById("alertSearch");
        const category = catSel ? catSel.value : "";
        const level = lvSel ? lvSel.value : "";
        const keyword = searchEl ? searchEl.value.trim() : "";
        const params = {
            days: state.days > 0 ? state.days : 3650,
            limit: state.alertSize,
            offset: state.alertPage * state.alertSize
        };
        if (category) params.category = category;
        if (level) params.level = level;
        if (keyword) params.keyword = keyword;
        const data = await request("history/alerts", params);
        if (!data || data.error) {
            box.innerHTML = '<div class="empty" style="padding:26px 0">'
                + esc((data && data.error) || "告警记录不可用") + "</div>";
            if (hint) hint.textContent = "";
            renderPager("alertPager", "alertPageInfo", "alertPrevPage", "alertNextPage",
                state.alertPage, 1, 0, state.alertSize);
            return;
        }
        renderAlertCategories(data.categories || [], category);
        const list = data.list || [];
        const total = data.total || 0;
        const byLevel = data.byLevel || {};
        state.alertTotal = total;
        const pageCount = Math.max(1, Math.ceil(total / state.alertSize));
        if (state.alertPage >= pageCount) {
            state.alertPage = pageCount - 1;
            return loadAlerts();
        }
        const parts = [];
        ["ERROR", "WARN", "INFO"].forEach(function (lv) {
            if (byLevel[lv]) parts.push(LEVEL_LABEL[lv] + " " + byLevel[lv]);
        });
        if (hint) {
            let text = "共 " + total + " 条" + (parts.length ? " · " + parts.join(" / ") : "");
            if (keyword) text += " · 搜索「" + keyword + "」";
            hint.textContent = text;
        }
        renderPager("alertPager", "alertPageInfo", "alertPrevPage", "alertNextPage",
            state.alertPage, pageCount, total, state.alertSize);
        if (!list.length) {
            const filtered = category || level || keyword;
            box.innerHTML = '<div class="empty" style="padding:26px 0">'
                + (filtered ? "没有匹配的告警，试试调整分类或关键词" : "这段时间没有告警，一切正常")
                + "</div>";
            return;
        }
        box.innerHTML = list.map(alertHtml).join("");
    }

    /**
     * 场次 / 告警共用分页条：页码从 0 开始，显示时从 1 开始。
     */
    function renderPager(pagerId, infoId, prevId, nextId, page, pageCount, total, pageSize) {
        const pager = document.getElementById(pagerId);
        if (!pager) return;
        const info = document.getElementById(infoId);
        const prev = document.getElementById(prevId);
        const next = document.getElementById(nextId);
        pager.style.display = total > 0 ? "flex" : "none";
        if (info) info.textContent = "第 " + (page + 1) + " / " + pageCount + " 页 · 每页 " + pageSize + " 条";
        if (prev) prev.disabled = page <= 0;
        if (next) next.disabled = page >= pageCount - 1;
    }

    function renderAlertCategories(categories, selected) {
        const sel = document.getElementById("alertCategory");
        if (!sel) return;
        const keep = selected || sel.value;
        const html = ['<option value="">全部类别</option>'];
        categories.forEach(function (c) {
            html.push('<option value="' + esc(c) + '">' + esc(c) + "</option>");
        });
        sel.innerHTML = html.join("");
        sel.value = categories.indexOf(keep) >= 0 ? keep : "";
    }

    function alertHtml(a) {
        const level = (a.level || "INFO").toUpperCase();
        const cls = level === "ERROR" ? "error" : (level === "WARN" ? "warn" : "info");
        const time = a.timeStr || fmtTime(a.ts);
        // 推送标题自带【警告】前缀，列表里已有级别徽章，去掉避免重复
        const title = String(a.title || "-").replace(/^【[^】]*】/, "");
        const category = a.category ? '<span class="a-cat">' + esc(a.category) + "</span>" : "";
        const meta = [a.source, a.channels].filter(function (v) {
            return v !== null && v !== undefined && v !== "";
        }).join(" · ");
        return '<details class="alert-item">'
            + "<summary>"
            + '<span class="lvl ' + cls + '">' + esc(LEVEL_LABEL[level] || level) + "</span>"
            + category
            + '<span class="a-title">' + esc(title) + "</span>"
            + '<span class="a-time">' + esc(time) + "</span>"
            + "</summary>"
            + '<div class="a-body">' + mdToHtml(a.content || "")
            + (meta ? '<div class="a-meta">' + esc(meta) + "</div>" : "")
            + "</div>"
            + "</details>";
    }

    /**
     * 轻量 Markdown 渲染：标题、加粗、链接、行内代码、列表、引用、分割线。
     * 先转义 HTML 再插标签，链接只允许 http(s)，避免告警正文注入脚本。
     */
    function mdToHtml(src) {
        if (!src) return "";
        const lines = String(src).replace(/\r\n?/g, "\n").split("\n");
        const out = [];
        let para = [];
        let listType = null;
        let inCode = false;
        const codeBuf = [];

        function closeList() {
            if (listType) {
                out.push("</" + listType + ">");
                listType = null;
            }
        }

        function flushPara() {
            if (!para.length) return;
            out.push("<p>" + para.map(mdInline).join("<br>") + "</p>");
            para = [];
        }

        lines.forEach(function (raw) {
            const line = raw.trim();
            if (/^```/.test(line)) {
                if (inCode) {
                    out.push("<pre><code>" + esc(codeBuf.join("\n")) + "</code></pre>");
                    codeBuf.length = 0;
                    inCode = false;
                } else {
                    flushPara();
                    closeList();
                    inCode = true;
                }
                return;
            }
            if (inCode) {
                codeBuf.push(raw);
                return;
            }
            if (!line) {
                flushPara();
                closeList();
                out.push('<div class="md-gap"></div>');
                return;
            }
            const head = line.match(/^(#{1,6})\s+(.*)$/);
            if (head) {
                flushPara();
                closeList();
                out.push('<div class="md-h md-h' + head[1].length + '">' + mdInline(head[2]) + "</div>");
                return;
            }
            if (/^(-{3,}|\*{3,}|_{3,})$/.test(line)) {
                flushPara();
                closeList();
                out.push("<hr>");
                return;
            }
            const quote = line.match(/^>\s?(.*)$/);
            if (quote) {
                flushPara();
                closeList();
                out.push("<blockquote>" + mdInline(quote[1]) + "</blockquote>");
                return;
            }
            const li = line.match(/^[-*+]\s+(.*)$/);
            const oli = line.match(/^\d+[.)]\s+(.*)$/);
            if (li || oli) {
                flushPara();
                const type = li ? "ul" : "ol";
                if (listType !== type) {
                    closeList();
                    out.push("<" + type + ">");
                    listType = type;
                }
                out.push("<li>" + mdInline((li || oli)[1]) + "</li>");
                return;
            }
            closeList();
            para.push(line);
        });
        if (inCode) {
            out.push("<pre><code>" + esc(codeBuf.join("\n")) + "</code></pre>");
        }
        flushPara();
        closeList();
        return out.join("");
    }

    function mdInline(value) {
        let text = esc(value);
        const codes = [];
        text = text.replace(/`([^`]+)`/g, function (m, code) {
            codes.push(code);
            return "\u0000" + (codes.length - 1) + "\u0000";
        });
        text = text.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, function (m, label, url) {
            return '<a href="' + url + '" target="_blank" rel="noopener noreferrer">' + label + "</a>";
        });
        text = text.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
        text = text.replace(/\u0000(\d+)\u0000/g, function (m, i) {
            return "<code>" + codes[Number(i)] + "</code>";
        });
        return text;
    }

    // ------------------------------------------------------------------ 汇总

    async function loadOverview() {
        const data = await request("history/overview", rangeParams());
        if (!data || data.error) {
            setStat("statSessions", "-");
            return;
        }
        setStat("statSessions", num(data.sessionCount));
        setStat("statDuration", fmtDuration(data.totalDurationSec));
        setStat("statBytes", fmtBytes(data.totalRecordBytes));
        setStat("statPeak", num(data.peakOnline));
        setStat("statFiles", num(data.recordFileCount));
        renderTrend(data.days || []);
    }

    function setStat(id, value) {
        const el = document.getElementById(id);
        if (el) el.textContent = value;
    }

    // ------------------------------------------------------------------ 图表交互

    /**
     * 图表浮层：桌面悬停、移动端点按都走同一套逻辑。
     * SVG <title> 在触屏上不会稳定弹出，所以不再依赖原生 tooltip。
     */
    function initChartTip() {
        chartTip = document.getElementById("chartTip");
        if (!chartTip) return;
        document.addEventListener("pointerdown", function (e) {
            if (!chartTip || chartTip.hidden) return;
            if (e.target && e.target.closest && e.target.closest("#trend, .curve")) return;
            hideChartTip();
        }, true);
    }

    function resetCurveMark(svg) {
        if (!svg) return;
        const guide = svg.querySelector(".chart-guide");
        const dot = svg.querySelector(".chart-dot");
        if (guide) guide.style.display = "none";
        if (dot) dot.style.display = "none";
    }

    function clearChartMarks() {
        document.querySelectorAll("#trend rect.bar.active").forEach(function (el) {
            el.classList.remove("active");
        });
        document.querySelectorAll(".curve svg").forEach(resetCurveMark);
    }

    function hideChartTip() {
        if (chartTip) {
            chartTip.classList.remove("show", "below");
            chartTip.hidden = true;
        }
        clearChartMarks();
    }

    function showChartTip(clientX, clientY, title, value, sub) {
        if (!chartTip) return;
        chartTip.innerHTML = "";
        const titleEl = document.createElement("div");
        titleEl.className = "ct-title";
        titleEl.textContent = title || "";
        const valueEl = document.createElement("div");
        valueEl.className = "ct-value";
        valueEl.textContent = value || "";
        chartTip.appendChild(titleEl);
        chartTip.appendChild(valueEl);
        if (sub) {
            const subEl = document.createElement("div");
            subEl.className = "ct-sub";
            subEl.textContent = sub;
            chartTip.appendChild(subEl);
        }
        chartTip.hidden = false;
        chartTip.classList.add("show");

        const margin = 8;
        const half = chartTip.offsetWidth / 2;
        const height = chartTip.offsetHeight;
        const maxLeft = Math.max(half + margin, window.innerWidth - half - margin);
        const left = Math.min(Math.max(clientX, half + margin), maxLeft);
        const below = clientY - height - 10 < margin;
        chartTip.classList.toggle("below", below);
        chartTip.style.left = Math.round(left) + "px";
        chartTip.style.top = Math.round(below ? clientY + 14 : clientY - 10) + "px";
    }

    /**
     * 概览柱状图：按横向位置找最近的柱子；触屏点按也能看到当天场次。
     */
    function onTrendPointer(e) {
        const box = document.getElementById("trend");
        const info = box && box._trendInfo;
        if (!info || !info.days || !info.days.length) return;
        const svg = box.querySelector("svg");
        if (!svg) return;
        const rect = svg.getBoundingClientRect();
        if (!rect.width || !rect.height) return;
        const ratio = (e.clientX - rect.left) / rect.width;
        let idx = Math.floor((ratio * info.width - info.padX) / info.slot);
        idx = Math.max(0, Math.min(info.days.length - 1, idx));
        const day = info.days[idx] || {};
        const bar = info.bars[idx] || {y: info.height - info.padB};
        clearChartMarks();
        const bars = box.querySelectorAll("rect.bar");
        if (bars[idx]) bars[idx].classList.add("active");
        const cx = info.padX + info.slot * idx + info.slot / 2;
        showChartTip(
            rect.left + cx / info.width * rect.width,
            rect.top + bar.y / info.height * rect.height,
            day.date || "",
            (day.sessionCount || 0) + " 场",
            "按天场次分布"
        );
    }

    /**
     * 场次详情里的曲线：点按/悬停显示时间 + 数值。
     * kind: online（在线人数）/ retention（区间留存 %）/ views（每分钟新增观看）
     * range: {min, max} 给定纵轴范围；不传则按 online 自适应
     */
    function bindCurve(svg, points, kind, range) {
        if (!svg || !points || points.length < 2) return;
        const W = 520, H = 150, PL = 6, PR = 6, PT = 14, PB = 18;
        const innerW = W - PL - PR;
        const innerH = H - PT - PB;
        const field = kind === "retention" ? "pct" : (kind === "views" ? "rate" : "online");
        let min = 0, max = 1;
        if (range) {
            min = Number(range.min) || 0;
            max = Number(range.max) || 1;
        } else {
            const values = points.map(function (p) {
                return Number(p.online) || 0;
            });
            min = Math.min.apply(null, values);
            max = Math.max.apply(null, values);
        }
        if (max === min) max = min + 1;

        function update(e) {
            const rect = svg.getBoundingClientRect();
            if (!rect.width || !rect.height) return;
            const x = (e.clientX - rect.left) / rect.width * W;
            let idx = Math.round(((x - PL) / innerW) * (points.length - 1));
            idx = Math.max(0, Math.min(points.length - 1, idx));
            const p = points[idx] || {};
            const px = PL + innerW * (idx / (points.length - 1));
            const raw = (Number(p[field]) || 0);
            const clamped = Math.max(min, Math.min(max, raw));
            const py = PT + innerH * (1 - (clamped - min) / (max - min));

            clearChartMarks();
            const guide = svg.querySelector(".chart-guide");
            const dot = svg.querySelector(".chart-dot");
            if (guide) {
                guide.setAttribute("x1", px.toFixed(1));
                guide.setAttribute("x2", px.toFixed(1));
                guide.setAttribute("y1", String(PT));
                guide.setAttribute("y2", String(H - PB));
                guide.style.display = "";
            }
            if (dot) {
                dot.setAttribute("cx", px.toFixed(1));
                dot.setAttribute("cy", py.toFixed(1));
                dot.style.display = "";
            }

            const time = p.timeStr || fmtTime(p.ts);
            if (kind === "retention") {
                showChartTip(
                    rect.left + px / W * rect.width,
                    rect.top + py / H * rect.height,
                    tipTime(time),
                    "区间留存 " + fmtPct(p.pct),
                    "在线 " + num(p.onlineFrom) + " → " + num(p.onlineTo) + " · 新增 " + num(p.deltaView)
                );
            } else if (kind === "views") {
                showChartTip(
                    rect.left + px / W * rect.width,
                    rect.top + py / H * rect.height,
                    tipTime(time),
                    "每分钟新增 " + num(Math.round(p.rate)),
                    "该段新增 " + num(p.deltaView) + " · " + Math.round(p.minutes) + " 分钟"
                );
            } else {
                showChartTip(
                    rect.left + px / W * rect.width,
                    rect.top + py / H * rect.height,
                    tipTime(time),
                    "在线 " + num(p.online),
                    "第 " + (idx + 1) + " / " + points.length + " 个采样点"
                );
            }
        }

        svg.addEventListener("pointermove", update);
        svg.addEventListener("pointerdown", update);
        svg.addEventListener("pointerleave", function (e) {
            if (e.pointerType !== "touch") {
                resetCurveMark(svg);
                hideChartTip();
            }
        });
        svg.addEventListener("pointercancel", hideChartTip);
    }

    function bindCurveCharts(metrics, retention) {
        const onlineSvg = document.querySelector('#dwBody svg[data-chart="online"]');
        if (onlineSvg) bindCurve(onlineSvg, onlinePoints(metrics), "online");
        if (!retention) return;
        const retentionSvgEl = document.querySelector('#dwBody svg[data-chart="retention"]');
        if (retentionSvgEl) {
            bindCurve(retentionSvgEl, retention.points, "retention",
                {min: retention.negative ? -retention.yMax : 0, max: retention.yMax});
        }
        const viewsSvgEl = document.querySelector('#dwBody svg[data-chart="views"]');
        if (viewsSvgEl) {
            const peak = retention.points.reduce(function (m, p) {
                return Math.max(m, p.rate);
            }, 1);
            bindCurve(viewsSvgEl, retention.points, "views", {min: 0, max: peak});
        }
    }

    function onlinePoints(metrics) {
        return (metrics || []).filter(function (m) {
            return m.online !== null && m.online !== undefined;
        });
    }

    /**
     * 按天柱状图：纯 SVG，无第三方图表库，避免多引一个 js 资源
     */
    function renderTrend(days) {
        hideChartTip();
        const box = document.getElementById("trend");
        const hint = document.getElementById("trendHint");
        if (!days.length) {
            box._trendInfo = null;
            box.innerHTML = '<div class="empty" style="padding:26px 0">该时间段没有场次</div>';
            hint.textContent = "";
            return;
        }
        const width = 760, height = 104, padX = 8, padB = 18, padT = 8;
        const max = Math.max.apply(null, days.map(function (d) {
            return d.sessionCount || 0;
        })) || 1;
        const slot = (width - padX * 2) / days.length;
        const barW = Math.max(4, Math.min(26, slot * 0.56));
        const barBoxes = [];
        let bars = "";
        days.forEach(function (d, i) {
            const v = d.sessionCount || 0;
            const h = Math.max(2, (height - padB - padT) * (v / max));
            const x = padX + slot * i + (slot - barW) / 2;
            const y = height - padB - h;
            barBoxes.push({x: x, y: y, height: h});
            bars += '<rect class="bar" data-index="' + i + '" x="' + x.toFixed(1) + '" y="' + y.toFixed(1)
                + '" width="' + barW.toFixed(1) + '" height="' + h.toFixed(1) + '" rx="3" fill="#6366f1" opacity="'
                + (0.35 + 0.55 * (v / max)).toFixed(2) + '"></rect>';
            // 日期只在首尾和稀疏位置标注，避免挤成一团
            if (days.length <= 10 || i === 0 || i === days.length - 1 || i % Math.ceil(days.length / 6) === 0) {
                bars += '<text x="' + (x + barW / 2).toFixed(1) + '" y="' + (height - 5)
                    + '" font-size="9" fill="#8b93a7" text-anchor="middle">' + esc(shortDate(d.date)) + "</text>";
            }
        });
        const hitY = padT;
        const hitH = height - padB - padT;
        box.innerHTML = '<svg viewBox="0 0 ' + width + " " + height + '" preserveAspectRatio="none">'
            + '<line x1="0" y1="' + (height - padB) + '" x2="' + width + '" y2="' + (height - padB)
            + '" stroke="#e9ebf2" stroke-width="1"/>' + bars
            + '<rect x="' + padX + '" y="' + hitY + '" width="' + (width - padX * 2) + '" height="' + hitH
            + '" fill="transparent" pointer-events="all" style="cursor:pointer"></rect></svg>';
        box._trendInfo = {
            days: days,
            bars: barBoxes,
            width: width,
            height: height,
            padX: padX,
            padB: padB,
            slot: slot
        };
        const totalSessions = days.reduce(function (a, d) {
            return a + (d.sessionCount || 0);
        }, 0);
        hint.textContent = days.length + " 天 · 共 " + totalSessions + " 场 · 点按柱子看明细";
    }

    // ------------------------------------------------------------------ 列表

    async function loadSessions() {
        const params = rangeParams();
        params.limit = state.size;
        params.offset = state.page * state.size;
        const data = await request("history/sessions", params);
        const body = document.getElementById("listBody");
        const empty = document.getElementById("emptyTip");
        const pager = document.getElementById("pager");
        const hint = document.getElementById("listHint");

        if (!data || data.error) {
            body.innerHTML = "";
            empty.style.display = "block";
            empty.textContent = (data && data.error) || "查询失败";
            pager.style.display = "none";
            hint.textContent = "";
            return;
        }
        state.list = data.list || [];
        state.total = data.total || 0;
        const pageCount = Math.max(1, Math.ceil(state.total / state.size));
        if (state.page >= pageCount) {
            state.page = pageCount - 1;
            return loadSessions();
        }

        if (!state.list.length) {
            body.innerHTML = "";
            empty.style.display = "block";
            empty.textContent = state.keyword
                ? "没有匹配的场次，试试更换关键词或调整筛选条件"
                : "暂无场次记录";
            hint.textContent = state.keyword ? "共 0 场 · 搜索「" + state.keyword + "」" : "";
            renderPager("pager", "pageInfo", "prevPage", "nextPage",
                state.page, pageCount, 0, state.size);
            return;
        }

        empty.style.display = "none";
        let hintText = "共 " + state.total + " 场";
        if (state.keyword) hintText += " · 搜索「" + state.keyword + "」";
        hint.textContent = hintText;
        body.innerHTML = state.list.map(rowHtml).join("");

        renderPager("pager", "pageInfo", "prevPage", "nextPage",
            state.page, pageCount, state.total, state.size);
    }

    function rowHtml(s) {
        const cls = PLATFORM_CLASS[s.platform] || "";
        const ongoing = s.endedAt === null || s.endedAt === undefined;
        const statusChip = ongoing
            ? '<span class="chip live">直播中</span>'
            : '<span class="chip done">已结束</span>';
        const liveDuration = ongoing && s.startedAt;
        const durationCell = liveDuration
            ? '<span class="live-dur" data-start="' + (s.startedAt || 0) + '">'
                + esc(fmtDuration(effectiveDurationSec(s))) + "</span>"
            : esc(s.durationStr || fmtDuration(effectiveDurationSec(s)));
        return '<tr data-id="' + s.id + '">'
            + '<td data-label="平台"><span class="chip ' + cls + '">' + esc(s.platform || "未知") + "</span></td>"
            + '<td data-label="直播间"><div class="room-cell"><span class="name">'
            + esc(s.roomName || s.title || "-") + '</span><span class="id">' + esc(s.roomId || "") + "</span></div></td>"
            + '<td data-label="开播时间">' + esc(s.startedAtStr || fmtTime(s.startedAt)) + "</td>"
            + '<td data-label="时长">' + durationCell + "</td>"
            + '<td data-label="峰值在线">' + (s.peakOnline == null ? '<span class="muted">—</span>' : num(s.peakOnline)) + "</td>"
            + '<td data-label="录制">' + recordingHtml(s) + "</td>"
            + '<td data-label="状态">' + statusChip + "</td>"
            + "</tr>";
    }

    /**
     * 进行中的场次按 startedAt 实时算时长；已结束的场次直接用库里时长。
     * 进行中场次即使库里误写了 0 也以开始时间为准，避免再次出现「0秒」。
     */
    function effectiveDurationSec(s) {
        const ongoing = s.endedAt === null || s.endedAt === undefined;
        if (ongoing && s.startedAt) {
            return Math.max(0, Math.floor((Date.now() - Number(s.startedAt)) / 1000));
        }
        if (s.durationSec !== null && s.durationSec !== undefined) {
            return Math.max(0, Number(s.durationSec) || 0);
        }
        if (!s.startedAt) {
            return 0;
        }
        return Math.max(0, Math.floor((Date.now() - Number(s.startedAt)) / 1000));
    }

    /**
     * 录制列：优先显示实时录制器状态（录制中/启动中），没有实时状态时退回已落库的录制文件统计
     */
    function recordingHtml(s) {
        if (s.recording) {
            const parts = [];
            if (s.recordingDefinition) {
                parts.push(s.recordingDefinition);
            }
            if (s.recordingMs !== null && s.recordingMs !== undefined) {
                parts.push(fmtDuration(Math.round(Number(s.recordingMs) / 1000)));
            }
            if (s.recordingBytes) {
                parts.push(fmtBytes(s.recordingBytes));
            }
            if (s.recordCount > 0) {
                parts.push("已存 " + s.recordCount + " 个");
            }
            return '<div class="rec-cell"><span class="rec-live"><i></i>录制中</span>'
                + (parts.length ? '<span class="rec-sub">' + esc(parts.join(" · ")) + "</span>" : "")
                + "</div>";
        }
        if (s.recordingPending) {
            return '<div class="rec-cell"><span class="rec-pending"><i></i>启动中</span></div>';
        }
        if (s.recordCount > 0) {
            return s.recordCount + " 个 · " + fmtBytes(s.recordBytes);
        }
        return '<span class="muted">未录制</span>';
    }

    /**
     * 每秒刷新进行中场次的时长，避免停在打开页面那一刻
     */
    function tickLiveDurations() {
        document.querySelectorAll(".live-dur[data-start]").forEach(function (el) {
            const startedAt = Number(el.getAttribute("data-start"));
            if (!startedAt) {
                return;
            }
            el.textContent = fmtDuration(Math.max(0, Math.floor((Date.now() - startedAt) / 1000)));
        });
    }

    // ------------------------------------------------------------------ 详情

    async function openDetail(id) {
        hideChartTip();
        document.getElementById("drawerMask").classList.add("show");
        document.getElementById("drawer").classList.add("show");
        document.getElementById("dwTitle").textContent = "场次 #" + id;
        document.getElementById("dwSub").textContent = "加载中…";
        document.getElementById("dwBody").innerHTML = '<div class="loading">正在读取场次详情…</div>';

        const data = await request("history/detail", {id: id});
        if (!data || data.error) {
            document.getElementById("dwSub").textContent = "";
            document.getElementById("dwBody").innerHTML =
                '<div class="empty">' + esc((data && data.error) || "详情加载失败") + "</div>";
            return;
        }
        const s = data.session || {};
        document.getElementById("dwTitle").textContent = s.roomName || ("场次 #" + id);
        document.getElementById("dwSub").textContent = (s.platform || "") + " · " + (s.startedAtStr || "");

        const records = data.records || [];
        const metrics = data.metrics || [];
        const durationHtml = s.endedAt == null
            ? '<span class="live-dur" data-start="' + (s.startedAt || 0) + '">'
                + esc(fmtDuration(effectiveDurationSec(s))) + "</span>"
            : esc(s.durationStr || fmtDuration(effectiveDurationSec(s)));
        let recStatus = "";
        if (s.recording) {
            const bits = [];
            if (s.recordingDefinition) {
                bits.push(s.recordingDefinition);
            }
            if (s.recordingMs !== null && s.recordingMs !== undefined) {
                bits.push(fmtDuration(Math.round(Number(s.recordingMs) / 1000)));
            }
            if (s.recordingBytes) {
                bits.push(fmtBytes(s.recordingBytes));
            }
            recStatus = kv("录制状态", "录制中" + (bits.length ? " · " + bits.join(" · ") : ""));
        } else if (s.recordingPending) {
            recStatus = kv("录制状态", "启动中");
        }

        let html = '<div class="kv">'
            + kv("开播时间", s.startedAtStr || fmtTime(s.startedAt))
            + kv("下播时间", s.endedAt == null ? "直播中" : (s.endedAtStr || fmtTime(s.endedAt)))
            + '<div class="k">时长</div><div class="v">' + durationHtml + "</div>"
            + kv("峰值在线", s.peakOnline == null ? "—" : num(s.peakOnline))
            + kv("最后在线", s.lastOnline == null ? "—" : num(s.lastOnline))
            + kv("累计观看", s.totalView == null ? "—" : num(s.totalView))
            + kv("点赞", s.likeCount == null ? "—" : num(s.likeCount))
            + recStatus
            + kv(s.recording ? "已完成录制" : "录制产物", records.length + " 个 · " + fmtBytes(s.recordBytes))
            + (s.closeReason ? kv("结束原因", s.closeReason) : "")
            + "</div>";

        if (s.title) {
            html += '<div class="sec-title">直播标题</div><div class="rec"><div class="n">' + esc(s.title) + "</div></div>";
        }

        html += '<div class="sec-title">在线人数曲线 <span class="hint muted">' + metrics.length + " 个采样点 · 点按查看</span></div>";
        html += '<div class="curve">' + curveSvg(metrics) + "</div>";

        const retention = retentionData(metrics);
        html += '<div class="sec-title">观众区间留存 <span class="hint muted">10 分钟一段 · Δ在线 ÷ Δ新增观看 · 点按查看</span></div>';
        if (retention) {
            html += '<div class="curve">' + retentionSvg(retention) + "</div>";
            html += '<div class="ret-stats">'
                + "<span>整体 <b>" + fmtPct(retention.overall) + "</b></span>"
                + "<span>末段 <b>" + fmtPct(retention.end) + "</b></span>"
                + "<span>峰值 <b>" + fmtPct(retention.maxPct) + "</b></span>"
                + (retention.minPct < 0 ? "<span>最低 <b>" + fmtPct(retention.minPct) + "</b></span>" : "")
                + '<span class="muted">= 该段在线净增 ÷ 该段新增观看</span>'
                + "</div>";
            html += '<div class="sec-title">每分钟新增观看 <span class="hint muted">同一 10 分钟区间 · 点按查看</span></div>';
            html += '<div class="curve">' + newViewSvg(retention.points) + "</div>";
        } else {
            html += '<div class="empty" style="padding:26px 0">'
                + (hasTotalView(metrics) ? "采样点不足，无法计算区间留存" : "该场次没有累计观看数据，无法计算区间留存")
                + "</div>";
        }

        html += '<div class="sec-title">录制文件</div>';
        if (!records.length) {
            html += '<div class="empty" style="padding:18px 0">'
                + (s.recording ? "当前正在录制，切片结束后会出现在这里" : "该场次没有录制文件")
                + "</div>";
        } else {
            html += records.map(function (r) {
                return '<div class="rec"><div class="n">' + esc(r.fileName || r.filePath) + "</div>"
                    + '<div class="m">' + esc(r.sizeStr || fmtBytes(r.sizeBytes))
                    + (r.durationMs ? " · " + fmtDuration(Math.round(r.durationMs / 1000)) : "")
                    + (r.definition ? " · " + esc(r.definition) : "")
                    + " · " + esc(r.createdAtStr || fmtTime(r.createdAt)) + "</div>"
                    + '<div class="m" style="margin-top:4px;word-break:break-all">' + esc(r.filePath) + "</div></div>";
            }).join("");
        }

        document.getElementById("dwBody").innerHTML = html;
        bindCurveCharts(metrics, retention);
    }

    function kv(k, v) {
        return '<div class="k">' + esc(k) + '</div><div class="v">' + esc(String(v)) + "</div>";
    }

    function closeDetail() {
        hideChartTip();
        document.getElementById("drawerMask").classList.remove("show");
        document.getElementById("drawer").classList.remove("show");
    }

    /**
     * 在线曲线：折线 + 面积填充，自动忽略平台未提供的空采样点
     */
    function curveSvg(metrics) {
        const points = onlinePoints(metrics);
        if (points.length < 2) {
            return '<div class="empty" style="padding:30px 0">采样点不足，无法绘制曲线</div>';
        }
        const width = 520, height = 150, padL = 6, padR = 6, padT = 14, padB = 18;
        const values = points.map(function (p) {
            return p.online;
        });
        let min = Math.min.apply(null, values);
        let max = Math.max.apply(null, values);
        if (max === min) {
            max = min + 1;
        }
        const innerW = width - padL - padR;
        const innerH = height - padT - padB;
        const xOf = function (i) {
            return padL + innerW * (i / (points.length - 1));
        };
        const yOf = function (v) {
            return padT + innerH * (1 - (v - min) / (max - min));
        };

        let line = "";
        points.forEach(function (p, i) {
            line += (i === 0 ? "M" : "L") + xOf(i).toFixed(1) + " " + yOf(p.online).toFixed(1) + " ";
        });
        const area = line + "L" + xOf(points.length - 1).toFixed(1) + " " + (height - padB)
            + " L" + padL + " " + (height - padB) + " Z";

        return '<svg data-chart="online" viewBox="0 0 ' + width + " " + height + '" preserveAspectRatio="none">'
            + '<defs><linearGradient id="g1" x1="0" y1="0" x2="0" y2="1">'
            + '<stop offset="0%" stop-color="#6366f1" stop-opacity="0.26"/>'
            + '<stop offset="100%" stop-color="#6366f1" stop-opacity="0.02"/></linearGradient></defs>'
            + '<path d="' + area + '" fill="url(#g1)"/>'
            + '<path d="' + line + '" fill="none" stroke="#6366f1" stroke-width="1.8" stroke-linejoin="round"/>'
            + '<text x="' + padL + '" y="' + (padT - 3) + '" font-size="10" fill="#8b93a7">峰值 ' + num(max) + "</text>"
            + '<text x="' + padL + '" y="' + (height - 4) + '" font-size="10" fill="#8b93a7">'
            + esc(shortTime(points[0].timeStr || points[0].ts)) + "</text>"
            + '<text x="' + (width - padR) + '" y="' + (height - 4)
            + '" font-size="10" fill="#8b93a7" text-anchor="end">'
            + esc(shortTime(points[points.length - 1].timeStr || points[points.length - 1].ts)) + "</text>"
            + '<line class="chart-guide" x1="0" y1="' + padT + '" x2="0" y2="' + (height - padB)
            + '" style="display:none"/>'
            + '<circle class="chart-dot" cx="0" cy="0" r="3.5" style="display:none"/>'
            + '<rect class="chart-hit" x="' + padL + '" y="' + padT + '" width="' + innerW
            + '" height="' + innerH + '" fill="transparent" pointer-events="all" style="cursor:crosshair"></rect>'
            + "</svg>";
    }

    /**
     * 留存/新增的聚合粒度：10 分钟一段。
     * 30 秒采样下在线人数的抖动（±几个整数）会被 ΔV 放大成几十个百分点，
     * 拉长区间才能让 ΔO/ΔV 稳定；同时丢弃新增太少的区间（分母太小，除出来没意义）。
     */
    const RETENTION_BUCKET_MS = 10 * 60000;
    const RETENTION_MIN_DELTA_VIEW = 50;

    /**
     * 区间留存：相邻 5 分钟区间「在线净增 ÷ 该区间新增观看」。
     * ΔV 为这段时间进来看过的人数增量，ΔO 为在线人数净变化，
     * 于是 ΔO/ΔV 近似「这批新进来的人里留下来的比例」：
     * 100% = 进来的人一个没走，0 = 进多少走多少，负数 = 净流失超过新增。
     */
    function retentionData(metrics) {
        const points = (metrics || []).filter(function (m) {
            return m.online !== null && m.online !== undefined && m.online >= 0
                && m.totalView !== null && m.totalView !== undefined && m.totalView > 0;
        });
        if (points.length < 3) {
            return null;
        }
        // 按时间分桶，每桶记录首末采样；跨桶求增量
        const buckets = [];
        points.forEach(function (p) {
            let cur = buckets[buckets.length - 1];
            if (!cur || p.ts - cur.startTs >= RETENTION_BUCKET_MS) {
                buckets.push({startTs: p.ts, first: p, last: p});
            } else {
                cur.last = p;
            }
        });
        if (buckets.length < 2) {
            return null;
        }

        const list = [];
        for (let i = 1; i < buckets.length; i++) {
            const a = buckets[i - 1].last, b = buckets[i].last;
            const minutes = Math.max(1 / 6, (b.ts - a.ts) / 60000);
            const deltaView = b.totalView - a.totalView;
            const deltaOnline = b.online - a.online;
            if (deltaView < RETENTION_MIN_DELTA_VIEW) {
                continue;
            }
            const pct = Math.max(-100, Math.min(100, Math.round(deltaOnline / deltaView * 1000) / 10));
            list.push({
                ts: b.ts,
                timeStr: b.timeStr,
                onlineFrom: a.online,
                onlineTo: b.online,
                deltaView: deltaView,
                deltaOnline: deltaOnline,
                minutes: minutes,
                pct: pct,
                rate: deltaView / minutes
            });
        }
        if (!list.length) {
            return null;
        }

        const pcts = list.map(function (p) {
            return p.pct;
        });
        const maxPct = Math.max.apply(null, pcts);
        const minPct = Math.min.apply(null, pcts);
        // 整体留存按区间合并算，避免小流量区间把平均值拉偏
        const totalDeltaOnline = list.reduce(function (s, p) {
            return s + p.deltaOnline;
        }, 0);
        const totalDeltaView = list.reduce(function (s, p) {
            return s + p.deltaView;
        }, 0);
        // 纵轴按 85 分位取，避免个别尖刺把整条曲线压成贴地直线；超出范围的点绘制时截断
        const absSorted = pcts.map(function (v) {
            return Math.abs(v);
        }).sort(function (a, b) {
            return a - b;
        });
        const p85 = absSorted[Math.min(absSorted.length - 1, Math.floor(absSorted.length * 0.85))];
        return {
            points: list,
            yMax: Math.min(100, niceCeil(Math.max(p85, 10) * 1.1)),
            negative: minPct < 0,
            overall: Math.max(-100, Math.min(100, Math.round(totalDeltaOnline / totalDeltaView * 1000) / 10)),
            end: list[list.length - 1].pct,
            maxPct: maxPct,
            minPct: minPct
        };
    }

    /** 各平台的累计观看是否可用：抖音/B站有，快手等可能没有 */
    function hasTotalView(metrics) {
        return (metrics || []).some(function (m) {
            return m.totalView !== null && m.totalView !== undefined && Number(m.totalView) > 0;
        });
    }

    /** 纵轴上界取「好看」的刻度：1 / 2 / 2.5 / 5 × 10^n */
    function niceCeil(value) {
        const v = Number(value);
        if (!(v > 0)) return 1;
        const exp = Math.floor(Math.log(v) / Math.LN10);
        const base = Math.pow(10, exp);
        const steps = [1, 2, 2.5, 5, 10];
        for (let i = 0; i < steps.length; i++) {
            const candidate = steps[i] * base;
            if (candidate >= v - 1e-9) return candidate;
        }
        return 10 * base;
    }

    /** 百分比文本：≥10% 保留一位，其余两位，去掉末尾多余的 0 */
    function fmtPct(value) {
        if (value === null || value === undefined) return "—";
        const n = Number(value) || 0;
        const s = n >= 10 ? n.toFixed(1) : n.toFixed(2);
        return s.replace(/\.?0+$/, "") + "%";
    }

    /**
     * 区间留存曲线：百分比纵轴，负留存时把 0 线抬到中间
     */
    function retentionSvg(retention) {
        const points = retention.points;
        const yMax = retention.yMax;
        const yMin = retention.negative ? -yMax : 0;
        const width = 520, height = 150, padL = 6, padR = 6, padT = 14, padB = 18;
        const innerW = width - padL - padR;
        const innerH = height - padT - padB;
        const xOf = function (i) {
            return padL + innerW * (i / (points.length - 1));
        };
        const yOf = function (v) {
            // 超出纵轴范围的点截断在边框上，tooltip 里仍显示真实值
            const c = Math.max(yMin, Math.min(yMax, v));
            return padT + innerH * (1 - (c - yMin) / (yMax - yMin));
        };

        let line = "";
        points.forEach(function (p, i) {
            line += (i === 0 ? "M" : "L") + xOf(i).toFixed(1) + " " + yOf(p.pct).toFixed(1) + " ";
        });
        const area = line + "L" + xOf(points.length - 1).toFixed(1) + " " + yOf(yMin).toFixed(1)
            + " L" + padL + " " + yOf(yMin).toFixed(1) + " Z";

        let grid = "";
        const marks = [yMin, yMin / 2, 0, yMax / 2, yMax].filter(function (v, i, arr) {
            return arr.indexOf(v) === i && v !== yMin && v !== yMax;
        });
        marks.forEach(function (v) {
            const y = yOf(v).toFixed(1);
            const zero = v === 0;
            grid += '<line x1="' + padL + '" y1="' + y + '" x2="' + (width - padR) + '" y2="' + y
                + '" stroke="' + (zero ? "#dfe3ec" : "#eef0f6") + '" stroke-dasharray="3 4"/>'
                + '<text x="' + (padL + 2) + '" y="' + (y - 2)
                + '" stroke="#fff" stroke-width="2" paint-order="stroke" font-size="9" fill="#b3b9c9">'
                + fmtPct(v) + "</text>";
        });

        return '<svg data-chart="retention" viewBox="0 0 ' + width + " " + height + '" preserveAspectRatio="none">'
            + '<defs><linearGradient id="g2" x1="0" y1="0" x2="0" y2="1">'
            + '<stop offset="0%" stop-color="#10b981" stop-opacity="0.24"/>'
            + '<stop offset="100%" stop-color="#10b981" stop-opacity="0.02"/></linearGradient></defs>'
            + grid
            + '<path d="' + area + '" fill="url(#g2)"/>'
            + '<path d="' + line + '" fill="none" stroke="#10b981" stroke-width="1.8" stroke-linejoin="round"/>'
            + '<text x="' + (width - padR) + '" y="' + (padT - 3)
            + '" font-size="10" fill="#8b93a7" text-anchor="end">峰值 ' + fmtPct(retention.maxPct) + "</text>"
            + '<text x="' + padL + '" y="' + (height - 4) + '" font-size="10" fill="#8b93a7">'
            + esc(shortTime(points[0].timeStr || points[0].ts)) + "</text>"
            + '<text x="' + (width - padR) + '" y="' + (height - 4)
            + '" font-size="10" fill="#8b93a7" text-anchor="end">'
            + esc(shortTime(points[points.length - 1].timeStr || points[points.length - 1].ts)) + "</text>"
            + '<line class="chart-guide" x1="0" y1="' + padT + '" x2="0" y2="' + (height - padB)
            + '" style="display:none"/>'
            + '<circle class="chart-dot retention" cx="0" cy="0" r="3.5" style="display:none"/>'
            + '<rect class="chart-hit" x="' + padL + '" y="' + padT + '" width="' + innerW
            + '" height="' + innerH + '" fill="transparent" pointer-events="all" style="cursor:crosshair"></rect>'
            + "</svg>";
    }

    /** 每分钟新增观看：和留存同一批 5 分钟区间，看「来了多少」 */
    function newViewSvg(points) {
        const width = 520, height = 150, padL = 6, padR = 6, padT = 14, padB = 18;
        const innerW = width - padL - padR;
        const innerH = height - padT - padB;
        const values = points.map(function (p) {
            return p.rate;
        });
        const max = Math.max.apply(null, values) || 1;
        const xOf = function (i) {
            return padL + innerW * (i / (points.length - 1));
        };
        const yOf = function (v) {
            return padT + innerH * (1 - v / max);
        };

        let line = "";
        points.forEach(function (p, i) {
            line += (i === 0 ? "M" : "L") + xOf(i).toFixed(1) + " " + yOf(p.rate).toFixed(1) + " ";
        });
        const area = line + "L" + xOf(points.length - 1).toFixed(1) + " " + (height - padB)
            + " L" + padL + " " + (height - padB) + " Z";
        const mid = yOf(max / 2).toFixed(1);

        return '<svg data-chart="views" viewBox="0 0 ' + width + " " + height + '" preserveAspectRatio="none">'
            + '<defs><linearGradient id="g3" x1="0" y1="0" x2="0" y2="1">'
            + '<stop offset="0%" stop-color="#f59e0b" stop-opacity="0.24"/>'
            + '<stop offset="100%" stop-color="#f59e0b" stop-opacity="0.02"/></linearGradient></defs>'
            + '<line x1="' + padL + '" y1="' + mid + '" x2="' + (width - padR) + '" y2="' + mid
            + '" stroke="#eef0f6" stroke-dasharray="3 4"/>'
            + '<text x="' + (padL + 2) + '" y="' + (mid - 2)
            + '" stroke="#fff" stroke-width="2" paint-order="stroke" font-size="9" fill="#b3b9c9">'
            + num(Math.round(max / 2)) + "/分</text>"
            + '<path d="' + area + '" fill="url(#g3)"/>'
            + '<path d="' + line + '" fill="none" stroke="#f59e0b" stroke-width="1.8" stroke-linejoin="round"/>'
            + '<text x="' + (width - padR) + '" y="' + (padT - 3)
            + '" font-size="10" fill="#8b93a7" text-anchor="end">峰值 ' + num(Math.round(max)) + "/分</text>"
            + '<text x="' + padL + '" y="' + (height - 4) + '" font-size="10" fill="#8b93a7">'
            + esc(shortTime(points[0].timeStr || points[0].ts)) + "</text>"
            + '<text x="' + (width - padR) + '" y="' + (height - 4)
            + '" font-size="10" fill="#8b93a7" text-anchor="end">'
            + esc(shortTime(points[points.length - 1].timeStr || points[points.length - 1].ts)) + "</text>"
            + '<line class="chart-guide" x1="0" y1="' + padT + '" x2="0" y2="' + (height - padB)
            + '" style="display:none"/>'
            + '<circle class="chart-dot views" cx="0" cy="0" r="3.5" style="display:none"/>'
            + '<rect class="chart-hit" x="' + padL + '" y="' + padT + '" width="' + innerW
            + '" height="' + innerH + '" fill="transparent" pointer-events="all" style="cursor:crosshair"></rect>'
            + "</svg>";
    }

    // ------------------------------------------------------------------ 导出

    function exportCsv() {
        if (!state.list.length) {
            notifyDialog("当前没有可导出的场次数据", {title: "导出 CSV"});
            return;
        }
        const header = ["平台", "直播间", "房间ID", "开播时间", "下播时间", "时长(秒)", "峰值在线", "最后在线", "累计观看", "点赞", "录制文件数", "录制总量(字节)", "状态", "结束原因"];
        const rows = state.list.map(function (s) {
            return [
                s.platform || "",
                s.roomName || "",
                s.roomId || "",
                s.startedAtStr || "",
                s.endedAt == null ? "" : (s.endedAtStr || ""),
                s.endedAt == null ? effectiveDurationSec(s) : (s.durationSec || 0),
                s.peakOnline == null ? "" : s.peakOnline,
                s.lastOnline == null ? "" : s.lastOnline,
                s.totalView == null ? "" : s.totalView,
                s.likeCount == null ? "" : s.likeCount,
                s.recordCount || 0,
                s.recordBytes || 0,
                s.endedAt == null ? "直播中" : "已结束",
                s.closeReason || ""
            ];
        });
        const csv = [header].concat(rows).map(function (cols) {
            return cols.map(function (c) {
                return '"' + String(c).replace(/"/g, '""') + '"';
            }).join(",");
        }).join("\r\n");

        // 加 BOM，Excel 打开中文不乱码
        const blob = new Blob(["\ufeff" + csv], {type: "text/csv;charset=utf-8"});
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = "直播场次_" + new Date().toISOString().slice(0, 10) + ".csv";
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        setTimeout(function () {
            URL.revokeObjectURL(url);
        }, 2000);
    }

    // ------------------------------------------------------------------ 工具

    function esc(value) {
        if (value === null || value === undefined) return "";
        return String(value)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;")
            .replace(/'/g, "&#39;");
    }

    function num(value) {
        if (value === null || value === undefined || value === "") return "—";
        const n = Number(value);
        if (!isFinite(n)) return "—";
        return n.toLocaleString("zh-CN");
    }

    function fmtBytes(bytes) {
        const n = Number(bytes) || 0;
        if (n <= 0) return "0 B";
        const units = ["B", "KB", "MB", "GB", "TB"];
        let i = 0, v = n;
        while (v >= 1024 && i < units.length - 1) {
            v /= 1024;
            i++;
        }
        return (i === 0 ? v.toFixed(0) : v.toFixed(1)) + " " + units[i];
    }

    function fmtDuration(sec) {
        const s = Math.max(0, Math.round(Number(sec) || 0));
        const h = Math.floor(s / 3600);
        const m = Math.floor((s % 3600) / 60);
        if (h > 0) return h + "小时" + pad(m) + "分";
        if (m > 0) return m + "分" + pad(s % 60) + "秒";
        return s + "秒";
    }

    function fmtTime(ms) {
        if (!ms) return "—";
        const d = new Date(Number(ms));
        return d.getFullYear() + "-" + pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " "
            + pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
    }

    function shortDate(date) {
        return date ? String(date).slice(5) : "";
    }

    function shortTime(value) {
        if (value === null || value === undefined) return "";
        if (typeof value === "number") {
            const d = new Date(value);
            return pad(d.getHours()) + ":" + pad(d.getMinutes());
        }
        const s = String(value).trim().replace("T", " ");
        // 兼容 "2026-12-10 23:02:00" 这种完整时间串，否则 slice(0,5) 会只剩 "2026-"
        if (s.length >= 16 && s.charAt(4) === "-") {
            return s.slice(11, 16);
        }
        return s.slice(0, 5);
    }

    /** tooltip 用的时间：带月日，跨零点的场次也能分清是哪天 */
    function tipTime(value) {
        if (value === null || value === undefined || value === "") return "";
        if (typeof value === "number") {
            const d = new Date(value);
            return pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " "
                + pad(d.getHours()) + ":" + pad(d.getMinutes());
        }
        const s = String(value).trim().replace("T", " ");
        if (s.length >= 16 && s.charAt(4) === "-") {
            return s.slice(5, 10) + " " + s.slice(11, 16);
        }
        return s.slice(0, 5);
    }

    function shortPath(path) {
        if (!path) return "-";
        return path.length > 42 ? "…" + path.slice(path.length - 40) : path;
    }

    function pad(n) {
        return n < 10 ? "0" + n : "" + n;
    }
})();
