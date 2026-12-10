/**
 * 监听面板 · 带宽测速组件
 * 在运行录制程序的这台电脑上真实下载一段数据，用实测下行速度推荐录制画质：
 * - 只读查询走 info/speedTest（普通令牌），不产生流量；
 * - info/speedTest?run=true 才真正测速，单次最多 10MB、约 20 秒。
 * 测速在服务端执行，因为决定录制画质的是录制端的下行带宽，不是打开网页那台设备的带宽。
 */
(function () {
    var REQUEST_TIMEOUT_MS = 60000;
    var requesting = false;
    var startBtn = null;

    function panelRoot() {
        return document.getElementById("netSpeedPanelRoot");
    }

    function qualityText(code) {
        if (code === "HIGH") return "最高画质";
        if (code === "MIDDLE") return "中等画质";
        return "最低画质";
    }

    function qualityTone(code) {
        if (code === "HIGH") {
            return {
                box: "border-green-200 bg-green-50/70",
                title: "text-green-700",
                desc: "text-green-700/80"
            };
        }
        if (code === "MIDDLE") {
            return {
                box: "border-amber-200 bg-amber-50/70",
                title: "text-amber-700",
                desc: "text-amber-700/80"
            };
        }
        return {
            box: "border-red-200 bg-red-50/70",
            title: "text-red-600",
            desc: "text-red-600/80"
        };
    }

    function statCard(label, value, sub, valueClass) {
        return '<div class="rounded-xl border border-gray-200 bg-white px-3 py-2.5">' +
            '<p class="text-[11px] text-gray-500 mb-1">' + escapeHtml(label) + '</p>' +
            '<p class="text-base font-semibold break-all ' + (valueClass || "text-gray-800") + '">' +
            value + '</p>' +
            (sub ? '<p class="text-[11px] text-gray-400 mt-0.5">' + escapeHtml(sub) + '</p>' : '') +
            '</div>';
    }

    function emptyState(text) {
        return '<div class="py-10 text-center text-gray-400 text-sm">' + escapeHtml(text) + '</div>';
    }

    /**
     * 渲染面板：未测速 / 测速中 / 有结果 三种状态
     */
    function render(data) {
        var root = panelRoot();
        if (!root) return;
        var d = data || {};
        var body = "";

        if (d.running) {
            body += '<div class="rounded-xl border border-blue-200 bg-blue-50/70 px-4 py-6 mb-4 text-center">' +
                '<p class="text-sm font-semibold text-blue-700">正在测速…</p>' +
                '<p class="text-xs text-blue-600/80 mt-1">在这台电脑上多连接下载公网镜像数据，最多 40MB / 20 秒</p></div>';
        } else if (!d.tested) {
            body += emptyState("还没有测过速，点下面的「开始测速」");
        } else {
            var tone = qualityTone(d.recommendation);
            var mbps = Number(d.mbps || 0);
            var latency = Number(d.latencyMs || 0);
            var conns = Number(d.connections || 0);
            var threads = Number(d.threads || 0);
            body +=
                '<div class="grid grid-cols-2 md:grid-cols-3 gap-3 mb-3">' +
                statCard("下载速度", mbps.toFixed(1) + " Mbps",
                    "样本 " + Number(d.sampledMb || 0).toFixed(1) + " MB · "
                    + conns + "/" + threads + " 条连接",
                    mbps >= 8 ? "text-green-600" : (mbps >= 4 ? "text-amber-600" : "text-red-500")) +
                statCard("首字节延迟", latency + " ms", "越低越稳",
                    latency <= 80 ? "text-green-600" : (latency <= 200 ? "text-amber-600" : "text-red-500")) +
                statCard("并发录制", Number(d.concurrency || 1) + " 路",
                    "每路约 " + Number(d.perStreamMbps || 0).toFixed(1) + " Mbps") +
                '</div>' +
                '<div class="rounded-xl border ' + tone.box + ' px-4 py-3 mb-4">' +
                '<div class="flex flex-wrap items-center gap-2">' +
                '<span class="text-xs text-gray-500">推荐录制画质</span>' +
                '<span class="text-lg font-semibold ' + tone.title + '">' + escapeHtml(qualityText(d.recommendation)) + '</span>' +
                '</div>' +
                '<p class="text-xs leading-5 mt-1 ' + tone.desc + '">' + escapeHtml(d.reason || "") + '</p>' +
                '</div>' +
                '<div class="rounded-xl border border-gray-200 bg-gray-50/60 px-4 py-3 text-xs text-gray-600 leading-6">' +
                '<div><span class="text-gray-400">测速源：</span>' + escapeHtml(d.source || "-") +
                '<span class="mx-2 text-gray-300">|</span><span class="text-gray-400">主机：</span>' +
                '<span class="break-all">' + escapeHtml(d.host || "-") + '</span></div>' +
                '<div><span class="text-gray-400">判定阈值：</span>最高 ≥ ' + Number(d.highMbps || 0) +
                ' Mbps/路，中等 ≥ ' + Number(d.middleMbps || 0) + ' Mbps/路，其余按最低画质</div>' +
                '<div><span class="text-gray-400">测速时间：</span>' + escapeHtml(d.time || "-") + '</div>' +
                '</div>';
        }

        body += '<p class="text-[11px] text-gray-400 mt-3 leading-5">' +
            '测速在运行录制程序的这台电脑上执行，走公网静态文件多连接下载，不吃浏览器的带宽；' +
            '合计最多约 40MB 下行（录制中测速影响很小）。直播间 CDN 是实时推流，' +
            '拉流速度约等于直播码率，不能当带宽上限，所以不参与测速。' +
            '采用建议：打开房间「监听设置 → 录制画质」，点「测速推荐」即可自动选中。</p>';

        root.innerHTML = body;
    }

    function setStartButtonBusy(busy) {
        if (!startBtn) return;
        startBtn.disabled = busy;
        startBtn.textContent = busy ? "测速中…" : "开始测速";
        startBtn.style.opacity = busy ? "0.6" : "";
        startBtn.style.cursor = busy ? "not-allowed" : "";
    }

    /**
     * @param {boolean} run 是否真正发起测速；false 只读上次结果
     */
    async function load(run) {
        if (run && requesting) return;
        requesting = run;
        if (run) {
            setStartButtonBusy(true);
            var root = panelRoot();
            if (root) {
                root.innerHTML = '<div class="py-10 text-center text-gray-400 text-sm">正在测速，请稍候…</div>';
            }
        }
        try {
            var msg = await getRequest("info/speedTest", run ? {run: "true"} : null, REQUEST_TIMEOUT_MS, "private");
            if (!msg || !msg.success) {
                // 失败时后端也会带上「上次结果」或 true/false 状态，先渲染再提示原因
                render((msg && msg.data) || {tested: false});
                if (msg && msg.message) {
                    notifyDialog(msg.message, {title: "带宽测速", tone: "danger"});
                }
                return;
            }
            render(msg.data || {});
            if (run && typeof window.refreshNetSpeedComponentBadge === "function") {
                window.refreshNetSpeedComponentBadge();
            }
        } catch (e) {
            console.warn("带宽测速请求失败", e);
            render({tested: false});
        } finally {
            requesting = false;
            setStartButtonBusy(false);
        }
    }

    window.netSpeedPanel = function () {
        var btns = setModalContent(
            "带宽测速",
            '<div id="netSpeedPanelRoot" class="text-sm text-gray-700">' +
            '<div class="py-8 text-center text-gray-400">正在读取上次测速结果…</div></div>',
            [
                {
                    text: "关闭",
                    className: "bg-gray-200 text-gray-800 hover:bg-gray-300 focus:ring-gray-400",
                    onClick: function () {
                        closeModal();
                    }
                },
                {
                    text: "开始测速",
                    className: "bg-primary text-white hover:bg-primary/90 focus:ring-primary",
                    onClick: function () {
                        load(true);
                    }
                }
            ],
            {maxWidth: "min(46rem, 94vw)", hint: "测速在服务端执行，推荐结果按当前并发录制路数折算"}
        );
        startBtn = btns && btns[1] ? btns[1] : null;
        load(false);
    };
})();