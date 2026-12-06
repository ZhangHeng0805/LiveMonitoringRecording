/**
 * 监听面板 · 系统配置（xxxr.setting）
 * 读取 / 编辑 / 保存工作目录下的配置文件：
 * - 读取、保存都走私密接口（需操作秘钥验证）
 * - 优先走 ConfigCrypto 加密接口，配置里的邮箱授权码、机器人 token、Cookie 不以明文过网
 * - 保存前由后端校验 Properties 格式并备份 .bak，保存后立即重载配置
 * - 编辑器使用本地 CodeMirror：properties 语法高亮、行号、长行自动换行；续行没有行号
 */
(function () {
    var currentKey = null;
    var originalContent = "";
    var currentPath = "";
    var saving = false;
    var codeMirror = null;
    var fitTimer = null;
    var allowPlainFallback = false;

    var EDITOR_STYLE = `
<style>
  .cfg-editor { border: 1px solid #e5e7eb; border-radius: .5rem; overflow: hidden; background: #fff; max-height: 52vh; }
  .cfg-editor:focus-within { border-color: #3b82f6; box-shadow: 0 0 0 3px rgba(59,130,246,.12); }
  .cfg-editor .CodeMirror { border: 0; height: 300px; background: #fff;
    font-family: "JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, "Liberation Mono", monospace;
    font-size: 13px; line-height: 21px; color: #1f2937; }
  .cfg-editor .CodeMirror-gutters { background: #f7f7f7; border-right: 1px solid #e3e6ea; min-width: 3.2rem; }
  .cfg-editor .CodeMirror-linenumber { color: #9ca3af; padding: 0 .6rem 0 .4rem; font-size: 12px; }
  .cfg-editor .CodeMirror-lines { padding: 12px 0; }
  .cfg-editor .CodeMirror pre.CodeMirror-line,
  .cfg-editor .CodeMirror pre.CodeMirror-line-like { padding: 0 14px; }
  .cfg-editor .CodeMirror-activeline-background { background: #f5f8fc; }
  .cfg-editor .CodeMirror-activeline-gutter { background: #f1f3f5; }
  .cfg-editor .cm-comment { color: #8c8c8c; font-style: italic; }
  .cfg-editor .cm-def { color: #0033b3; }
  .cfg-editor .cm-quote { color: #067d17; }
  .cfg-editor .cm-header { color: #0033b3; font-weight: 600; }
  .cfg-editor .CodeMirror-cursor { border-left: 2px solid #2f5fbf; }
  .cfg-editor .CodeMirror-vscrollbar::-webkit-scrollbar { width: 8px; }
  .cfg-textarea { width: 100%; height: 52vh; padding: 12px 14px; border: 0; outline: none; resize: none;
    box-sizing: border-box; background: #fff; color: #374151;
    font-family: "JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, "Liberation Mono", monospace;
    font-size: 13px; line-height: 21px; white-space: pre-wrap; overflow-wrap: break-word; word-break: break-word; }
  .cfg-legend { display: flex; flex-wrap: wrap; gap: .35rem 1rem; align-items: center; margin-top: .5rem;
    font-size: 11px; line-height: 1.5; color: #9ca3af; }
  .cfg-legend .num { display: inline-block; min-width: 1.1rem; padding: 0 .2rem; border-radius: .2rem;
    background: #f3f4f6; color: #6b7280; font-family: ui-monospace, Consolas, monospace; font-size: 10px; text-align: center; }
  .cfg-count { margin-left: auto; color: #9ca3af; }
</style>`;

    function modalBody() {
        return document.getElementById("modalBody");
    }

    function updateLineCount() {
        var count = document.getElementById("systemConfigLineCount");
        if (count && codeMirror) count.textContent = "共 " + codeMirror.lineCount() + " 行";
    }

    // 内容少时自动收缩，内容多时限制在 52vh 内由 CodeMirror 自己滚动
    function fitEditorHeight() {
        if (!codeMirror) return;
        if (!document.getElementById("systemConfigText")) return;
        var maxHeight = Math.max(220, Math.round(window.innerHeight * 0.52));
        var maxVisibleHeight = Math.max(170, maxHeight - 49);
        codeMirror.refresh();
        var contentHeight = codeMirror.getScrollInfo().height;
        var visibleHeight = Math.min(maxVisibleHeight, Math.max(144, contentHeight));
        // CodeMirror 内部滚动区有约 49px 的滚动条占位，补回后可视高度才准确
        codeMirror.setSize("100%", (visibleHeight + 49) + "px");
    }

    function scheduleFit() {
        if (fitTimer) clearTimeout(fitTimer);
        fitTimer = setTimeout(function () {
            if (!codeMirror) return;
            codeMirror.refresh();
            fitEditorHeight();
            updateLineCount();
        }, 80);
    }

    function readEditor() {
        if (codeMirror) return codeMirror.getValue();
        var textarea = document.getElementById("systemConfigText");
        return textarea ? textarea.value : null;
    }

    function initEditor(textarea) {
        if (!window.CodeMirror) {
            // 极端兜底：CodeMirror 资源缺失时仍可编辑保存
            textarea.className = "cfg-textarea";
            return;
        }
        codeMirror = window.CodeMirror.fromTextArea(textarea, {
            mode: "properties",
            lineNumbers: true,
            lineWrapping: true,
            styleActiveLine: true,
            indentUnit: 4,
            tabSize: 4,
            indentWithTabs: false,
            viewportMargin: 20,
            gutters: ["CodeMirror-linenumbers"],
            lineNumberFormatter: function (line) {
                return String(line);
            }
        });
        codeMirror.setValue(originalContent);
        codeMirror.on("change", scheduleFit);
        updateLineCount();

        if (window.requestAnimationFrame) {
            requestAnimationFrame(function () {
                if (!codeMirror) return;
                codeMirror.refresh();
                fitEditorHeight();
            });
        }
        setTimeout(function () {
            if (!codeMirror) return;
            codeMirror.refresh();
            fitEditorHeight();
        }, 160);
    }

    function renderEditor(content, path, lastModified, charset) {
        var body = modalBody();
        if (!body) return;
        if (codeMirror) {
            try {
                codeMirror.toTextArea();
            } catch (e) {
                // 页面已替换时忽略
            }
            codeMirror = null;
        }
        originalContent = content || "";
        currentPath = path || "";
        var timeText = lastModified ? new Date(Number(lastModified)).toLocaleString() : "-";
        var charsetText = charset || "UTF-8";
        body.innerHTML = EDITOR_STYLE +
            '<div class="mb-2 text-xs text-gray-500 leading-5">' +
            '<div>文件：<span class="break-all text-gray-700">' + escapeHtml(currentPath || "-") + '</span></div>' +
            '<div>文件编码：' + escapeHtml(charsetText) +
            (charsetText.toUpperCase() !== "UTF-8" ? '<span class="text-orange-500">（保存后统一转为 UTF-8）</span>' : '') +
            '</div>' +
            '<div>最后修改：' + escapeHtml(timeText) + '<span class="mx-2 text-gray-300">|</span>' +
            '保存后立即重载配置，端口、运行模式等需重启程序生效</div>' +
            '</div>' +
            '<div class="cfg-editor">' +
            '<textarea id="systemConfigText" spellcheck="false" autocomplete="off"></textarea>' +
            '</div>' +
            '<div class="cfg-legend">' +
            '<span><span class="num">1</span><span class="num">2</span> 行号递增：手动换行</span>' +
            '<span><span class="num" style="background:#fff;color:#cbd5e1;">&nbsp;</span> 行号空白：超长自动换行续行</span>' +
            '<span id="systemConfigLineCount" class="cfg-count"></span>' +
            '</div>';
        var textarea = document.getElementById("systemConfigText");
        textarea.value = originalContent;
        initEditor(textarea);
    }

    function canEncrypt() {
        return !!(window.ConfigCrypto && window.ConfigCrypto.supported());
    }

    async function ensureTransport() {
        if (canEncrypt()) return true;
        if (allowPlainFallback) return true;
        var ok = await confirmDialog(
            "当前页面不是 HTTPS 或 localhost，浏览器不提供配置加密能力。\n\n" +
            "继续保存/读取将以明文传输配置内容，其中的邮箱授权码、机器人 token、Cookie 可能被同网络的人看到。\n" +
            "建议改用 http://localhost:端口 或 HTTPS 地址访问。\n\n是否仍要以明文继续？",
            {title: "配置加密不可用", tone: "warn"}
        );
        if (ok) allowPlainFallback = true;
        return ok;
    }

    function renderLoadError(text) {
        var body = modalBody();
        if (body) {
            body.innerHTML = '<div class="py-8 text-center text-gray-400">' + escapeHtml(text || "读取配置失败") + '</div>';
        }
    }

    async function loadConfig(showError) {
        if (!await ensureTransport()) {
            renderLoadError("未启用加密传输，已取消读取配置");
            return;
        }
        try {
            var msg;
            if (canEncrypt()) {
                msg = await ConfigCrypto.read(currentKey, 15000);
            } else {
                msg = await getRequest("config/raw", {actionKey: currentKey}, 10000, "private");
            }
            if (!msg || !msg.success) {
                var errText = (msg && msg.message) || "读取配置文件失败";
                renderLoadError(errText);
                if (showError) notifyDialog(errText, {title: "系统配置", tone: "danger"});
                return;
            }
            renderEditor((msg.data && msg.data.content) || "", msg.data && msg.data.path, msg.data && msg.data.lastModified, msg.data && msg.data.charset);
        } catch (e) {
            var catchText = "读取配置文件失败 - " + (e && e.message ? e.message : e);
            renderLoadError(catchText);
            if (showError) notifyDialog(catchText, {title: "系统配置", tone: "danger"});
        }
    }

    async function saveConfig() {
        if (saving) return;
        var content = readEditor();
        if (content === null) return;
        if (!content.trim()) {
            notifyDialog("配置内容不能为空", {title: "无法保存", tone: "warn"});
            return;
        }
        if (!await ensureTransport()) return;
        saving = true;
        try {
            var msg;
            if (canEncrypt()) {
                msg = await ConfigCrypto.save(currentKey, content, 20000);
            } else {
                msg = await postRequest("config/save?actionKey=" + encodeURIComponent(currentKey),
                    {content: content}, 15000, "private");
            }
            if (msg && msg.success) {
                notifyDialog(msg.message || "保存成功", {title: "保存成功", tone: "success"});
                await loadConfig(false);
            } else {
                notifyDialog((msg && msg.message) || "保存失败", {title: "保存失败", tone: "danger"});
            }
        } catch (e) {
            notifyDialog("保存失败 - " + (e && e.message ? e.message : e), {title: "保存失败", tone: "danger"});
        } finally {
            saving = false;
        }
    }

    async function reloadWithConfirm() {
        var content = readEditor();
        if (content !== null && content !== originalContent) {
            var ok = await confirmDialog("刷新会丢弃当前未保存的修改，继续刷新吗？", {title: "刷新配置"});
            if (!ok) return;
        }
        await loadConfig(true);
    }

    window.addEventListener("resize", function () {
        if (codeMirror) scheduleFit();
    });

    window.systemConfig = function () {
        // 与回收站一致：已验证过直接打开；没验证过只弹一次秘钥，取消静默退出，不做二次确认
        requireVerified(function (key) {
            currentKey = key || "";
            allowPlainFallback = false;
            setModalContent(
                "系统配置（xxxr.setting）",
                '<div class="py-8 text-center text-gray-400">正在读取配置文件…</div>',
                [
                    {
                        text: "刷新",
                        className: "bg-gray-200 text-gray-800 hover:bg-gray-300 focus:ring-gray-400",
                        onClick: reloadWithConfirm
                    },
                    {
                        text: "保存并重载",
                        className: "bg-primary text-white hover:bg-primary/90 focus:ring-primary",
                        onClick: saveConfig
                    }
                ],
                {maxWidth: "min(72rem, 96vw)", hint: "私密操作 · 需操作秘钥"}
            );
            loadConfig(true);
        });
    };
})();
