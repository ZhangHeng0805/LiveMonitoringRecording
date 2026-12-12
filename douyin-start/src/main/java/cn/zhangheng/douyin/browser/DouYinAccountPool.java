package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抖音账号池 + 账号租约。
 * <p>
 * 一个抖音账号的登录态同一时间只能被一个直播间使用：同时出现在两个直播间里，
 * 平台侧会把前一个的会话顶掉（弹幕断流、接口被踢）。所以这里把「账号」当成独占资源：
 * <ul>
 *   <li><b>池</b>：{@code cookie/DouYin*.cookie} 里保存的登录账号，按账号 ID 去重（同账号只留最新一份）；</li>
 *   <li><b>租约</b>：直播间开播时 {@link #acquireFor} 抢一个空闲账号，用于获取直播流与弹幕 ws；</li>
 *   <li><b>释放</b>：只在弹幕结束（或整个监听结束）时释放，期间账号一直被这个直播间占着；</li>
 *   <li>抢不到账号的房间不排队，整场用游客 Cookie（数据刷新、直播流、弹幕都用游客）。</li>
 * </ul>
 * 租约没有超时回收：释放点覆盖了正常的下播、停弹幕、停监听；进程崩溃时表随进程一起消失，不会留下僵尸占用。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 抖音账号池与账号租约
 */
@Slf4j
public final class DouYinAccountPool {

    /** 池缓存：登录脚本刚保存的账号要尽快能被抢到，一分钟重扫一次目录（只有几个文件，成本很低） */
    private static final long RELOAD_INTERVAL_MS = 60_000L;
    /** accountId -> 占用者房间 key */
    private static final Map<String, Lease> LEASES = new ConcurrentHashMap<>();
    /** 已经提示过「本场没有空闲账号」的房间，避免每轮刷新刷一条日志 */
    private static final java.util.Set<String> NO_ACCOUNT_NOTIFIED = ConcurrentHashMap.newKeySet();
    private static volatile List<Account> cached = null;
    private static volatile long loadedAt = 0L;

    private DouYinAccountPool() {
    }

    /** 池里的一个账号 */
    public static final class Account {
        @Getter
        private final String id;
        @Getter
        private final String cookie;
        @Getter
        private final String source;

        Account(String id, String cookie, String source) {
            this.id = id;
            this.cookie = cookie;
            this.source = source;
        }

        @Override
        public String toString() {
            return id + "@" + source;
        }
    }

    private static final class Lease {
        private final String roomKey;
        private final String cookie;
        private final long since;

        private Lease(String roomKey, String cookie) {
            this.roomKey = roomKey;
            this.cookie = cookie;
            this.since = System.currentTimeMillis();
        }
    }

    /**
     * 当前可用账号（按文件最新优先），同账号只出现一次
     */
    public static List<Account> accounts() {
        long now = System.currentTimeMillis();
        List<Account> list = cached;
        if (list != null && now - loadedAt < RELOAD_INTERVAL_MS) {
            return list;
        }
        synchronized (DouYinAccountPool.class) {
            list = cached;
            if (list != null && now - loadedAt < RELOAD_INTERVAL_MS) {
                return list;
            }
            list = load();
            cached = list;
            loadedAt = now;
            return list;
        }
    }

    /** 强制重新扫盘（登录脚本刚保存完账号时调用） */
    public static void reload() {
        synchronized (DouYinAccountPool.class) {
            cached = load();
            loadedAt = System.currentTimeMillis();
        }
    }

    private static List<Account> load() {
        LinkedHashMap<String, Account> map = new LinkedHashMap<>();
        // 1. 主 Cookie（内存里那份最新）
        add(map, CookieJar.get(CookiePlatform.DouYin), "jar");
        // 2. 账号快照
        Path dir = Paths.get(CookieJar.COOKIE_DIR);
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, CookiePlatform.DouYin.getFilePrefix() + "-*" + CookieJar.COOKIE_SUFFIX)) {
                for (Path path : stream) {
                    try {
                        String content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
                        add(map, content, path.getFileName().toString());
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException e) {
                log.debug("扫描抖音账号文件失败：{}", e.getMessage());
            }
        }
        // 3. 配置里内联的 Cookie（用户自己维护的那份）
        try {
            Setting setting = ConfigKit.get(Setting.class);
            if (setting != null) {
                add(map, Setting.parseCookie(setting.getCookieDouYin()), "config");
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>(map.values());
    }

    private static void add(Map<String, Account> map, String cookie, String source) {
        if (StrUtil.isBlank(cookie)) {
            return;
        }
        String id = CookiePlatform.DouYin.accountId(cookie);
        if (StrUtil.isBlank(id) || map.containsKey(id)) {
            // 游客 Cookie（只有 ttwid）不是账号；同账号已收过更新的那份就跳过
            return;
        }
        map.put(id, new Account(id, cookie.trim(), source));
    }

    /**
     * 给直播间抢一个空闲账号；抢到就把账号写进房间（后续直播流、弹幕都用它）。
     *
     * @return true 表示房间拿到了账号；false 表示没有可用账号，整场用游客
     */
    public static boolean acquireFor(DouYinRoom room) {
        if (room == null) {
            return false;
        }
        if (StrUtil.isNotBlank(room.getLeasedCookie())) {
            return true;
        }
        String roomKey = room.getRoomKey();
        // 房间设置里选了「仅游客」：不抢账号、不占账号，整场用游客 Cookie
        RoomSetting roomSetting = room.getSetting();
        if (roomSetting != null && roomSetting.isGuestOnly()) {
            if (NO_ACCOUNT_NOTIFIED.add(roomKey)) {
                log.info("直播间[{}]配置为仅游客身份，不占用抖音账号（{}）", room.getId(), roomKey);
            }
            return false;
        }
        // 房间自己配了 Cookie：只要它是个账号且没人占，优先用它
        String configured = room.getCookie();
        String configuredId = CookiePlatform.DouYin.accountId(configured);
        if (StrUtil.isNotBlank(configuredId) && tryLease(configuredId, configured, roomKey)) {
            apply(room, configuredId, configured);
            log.info("直播间[{}]使用房间配置的抖音账号[{}]（{}）", room.getId(), configuredId, roomKey);
            return true;
        }
        for (Account account : accounts()) {
            if (tryLease(account.getId(), account.getCookie(), roomKey)) {
                apply(room, account.getId(), account.getCookie());
                NO_ACCOUNT_NOTIFIED.remove(roomKey);
                log.info("直播间[{}]抢到空闲抖音账号[{}]，用于获取直播流与弹幕", room.getId(), account.getId());
                return true;
            }
        }
        if (NO_ACCOUNT_NOTIFIED.add(roomKey)) {
            log.info("直播间[{}]没有空闲的抖音账号（占用中：[{}]），本场使用游客 Cookie", room.getId(), busySummary());
        }
        return false;
    }

    private static void apply(DouYinRoom room, String accountId, String cookie) {
        room.setAccountId(accountId);
        room.setLeasedCookie(cookie);
    }

    private static boolean tryLease(String accountId, String cookie, String roomKey) {
        final boolean[] ok = new boolean[1];
        LEASES.compute(accountId, (key, current) -> {
            if (current == null || current.roomKey.equals(roomKey)) {
                // 同房间重入：刷新一下 Cookie（续期后可能是新值）
                ok[0] = true;
                return new Lease(roomKey, cookie);
            }
            return current;
        });
        return ok[0];
    }

    /**
     * 释放直播间占用的账号（弹幕结束/监听结束调用，重复调用安全）
     */
    public static void releaseFor(DouYinRoom room) {
        if (room == null) {
            return;
        }
        String accountId = room.getAccountId();
        if (StrUtil.isNotBlank(accountId)) {
            LEASES.computeIfPresent(accountId, (key, current) -> {
                if (current.roomKey.equals(room.getRoomKey())) {
                    log.info("直播间[{}]释放抖音账号[{}]", room.getId(), accountId);
                    return null;
                }
                return current;
            });
        }
        room.setAccountId(null);
        room.setLeasedCookie(null);
        room.setDanmakuAccount(null);
        NO_ACCOUNT_NOTIFIED.remove(room.getRoomKey());
    }

    /** 按房间 key 兜底释放（拿不到房间对象时用） */
    public static void releaseRoom(String roomKey) {
        if (StrUtil.isBlank(roomKey)) {
            return;
        }
        LEASES.entrySet().removeIf(entry -> entry.getValue().roomKey.equals(roomKey));
    }

    /** 账号当前被哪个房间占着，空闲返回 null */
    public static String holder(String accountId) {
        Lease lease = StrUtil.isBlank(accountId) ? null : LEASES.get(accountId);
        return lease == null ? null : lease.roomKey;
    }

    public static boolean isBusy(String accountId) {
        return holder(accountId) != null;
    }

    /** 最近一次租到的 Cookie（续期后的新值，供弹幕/接口使用） */
    public static String leasedCookie(DouYinRoom room) {
        if (room == null) {
            return null;
        }
        String accountId = room.getAccountId();
        Lease lease = StrUtil.isBlank(accountId) ? null : LEASES.get(accountId);
        if (lease != null && lease.roomKey.equals(room.getRoomKey())) {
            return lease.cookie;
        }
        return room.getLeasedCookie();
    }

    /** 占用情况摘要，日志与面板用 */
    public static String busySummary() {
        if (LEASES.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Lease> entry : LEASES.entrySet()) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append(entry.getKey()).append("→").append(entry.getValue().roomKey);
        }
        return sb.toString();
    }
}
