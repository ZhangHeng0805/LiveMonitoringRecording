package cn.zhangheng.browser.bean;

import cn.zhangheng.browser.header.BrowserHeader;
import cn.zhangheng.browser.util.BrowserUtil;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.jmx.JmxOperation;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.zhangheng.util.TimeUtil;
import lombok.Getter;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/03/30 星期一 18:57
 * @version: 1.0
 * @description:
 */
public class BrowserContent {
    private final BrowserContext context;
    /**
     * 这个上下文完整的浏览器身份（UA + Client Hints + 视口）。
     * 接口请求、ws 直连都必须取这里的值，不能各自再随机一个 UA，否则 Cookie 里的 ttwid 会和请求头打架。
     */
    @Getter
    private final BrowserHeader header;
    @Getter
    @JmxAttribute(desc = "线程名")
    private String threadName;
    @Getter
    @JmxAttribute(desc = "浏览器实例Cookie")
    private String cookie;
    /** 注入时来自主 Cookie 池的版本号，-1 表示不是池里那份（房间自带 Cookie） */
    @Getter
    private volatile long cookieVersion = -1L;
    /** 当前 Cookie 是否来自平台主 Cookie 池：只有这种上下文才允许把页面轮换出的值回写 */
    @Getter
    private volatile boolean cookieFromJar = false;

    // 🔥 修复：改用原子类型，保证线程安全
    private final AtomicLong lastUsedTimestamp = new AtomicLong(0);
    private final AtomicInteger counter = new AtomicInteger(0);
    private final Consumer<Page> handler;

    @JmxOperation(desc = "设置浏览器实例cookie", paramDesc = {"cookie作用域", "cookie信息(为空时代表清空Cookie)"})
    public void setCookie(String targetDomain, String cookie) {
        if (cookie.isEmpty()) cookie = null;
        this.cookie = cookie;
        if (cookie != null) {
            context.addCookies(BrowserUtil.parseCookieString(targetDomain, cookie));
        } else {
            context.clearCookies();
        }
    }

    /**
     * 记录本次 Cookie 的来源与版本：决定后续能不能把页面轮换出的 Cookie 回写到平台主 Cookie 池。
     *
     * @param cookie   实际注入的 Cookie 串
     * @param version  主 Cookie 池版本号，房间自带 Cookie 时传 -1
     * @param fromJar  是否来自平台主 Cookie 池
     */
    public void markCookieSource(String cookie, long version, boolean fromJar) {
        this.cookie = cookie;
        this.cookieVersion = version;
        this.cookieFromJar = fromJar;
    }

    public BrowserContent(BrowserContext context, BrowserHeader header) {
        this.context = context;
        this.header = header == null ? BrowserHeader.random() : header;

        // 监听：新页面创建
        handler = page -> {
            // 更新最后使用时间
            lastUsedTimestamp.set(System.currentTimeMillis());
            // 计数+1
            counter.incrementAndGet();
            if (!Objects.equals(threadName, Thread.currentThread().getName())) {
                threadName = Thread.currentThread().getName();
            }
        };
        context.onPage(handler);
    }

    public void off() {
        context.offPage(handler);
    }

    @JmxAttribute(desc = "浏览器实例UA")
    public String getUserAgent() {
        return header.getUserAgent();
    }

    // --- 提供外部获取方法 ---
    public long getLastUsedTimestamp() {
        return lastUsedTimestamp.get();
    }

    @JmxAttribute(name = "lastTime", desc = "上次使用时间")
    public String getLastUsedTime() {
        return TimeUtil.toTime(getLastUsedTimestamp());
    }

    @JmxAttribute(name = "pageCount", desc = "使用页面次数")
    public int getPageCount() {
        return counter.get();
    }

    public synchronized BrowserContext getContext() {
        return context;
    }
}
