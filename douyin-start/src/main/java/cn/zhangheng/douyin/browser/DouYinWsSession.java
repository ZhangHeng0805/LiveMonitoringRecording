package cn.zhangheng.douyin.browser;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.browser.cookie.CookieJar;
import cn.zhangheng.browser.cookie.CookiePlatform;
import cn.zhangheng.douyin.bean.DouYinRoom;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抖音弹幕「单账号独占」闸门。
 * <p>
 * 抖音的弹幕 WebSocket 与登录态是一对一的：同一个账号在第二个直播间连上弹幕，
 * 前一个直播间的连接会被服务端踢掉（表现为莫名其妙断流、消息不再推送），
 * 两个房间都拿不到完整弹幕。所以这里做进程级串行：<b>同一账号同一时刻只允许一个房间用登录态连弹幕</b>。
 * <p>
 * 抢不到的房间不排队等，而是直接用<b>游客 Cookie</b> 连（游客身份不绑定账号，不会互相踢），
 * 面板上会标出当前是「用户」还是「游客」；等持有者断开、账号空闲后，游客房间会自动升级回登录态。
 * <p>
 * 另外，每个房间的 wss 都必须用<b>自己上下文</b>的 Cookie 快照（{@code DouYinBrowserUtil.buildWebcastWss}
 * 取的是本房间 page.context().cookies()），不能把 A 房间的 Cookie 拿去连 B 房间的 ws——
 * 那等于让账号同时出现在两个直播间，必然被踢。
 * <p>
 * 租约带 TTL：持有者崩溃（没来得及 release）时，超时后其它房间可以接管，避免永久占坑。
 *
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2026/12/11 星期五
 * @version: 1.0
 * @description: 抖音弹幕单账号占用
 */
@Slf4j
public final class DouYinWsSession {

    /**
     * 无续约时的租约时长。
     * <p>
     * 健康检查（默认 60 秒一轮）会续约，所以正常在线时永远不会过期；
     * 这个值只用来兜住「持有者崩了没交还」的情况。不能太短：健康检查被关掉时，
     * 游客房间不应该在几分钟内就判定对方已死、抢走一个其实还连着的会话（抢了就是互踢）。
     */
    private static final long LEASE_TTL_MS = 10 * 60_000L;

    private static final Map<String, Holder> HOLDERS = new ConcurrentHashMap<>();

    private DouYinWsSession() {
    }

    /** 当前占用者 */
    public static final class Holder {
        private final String roomKey;
        private volatile long lastActiveAt;
        private final long since;

        private Holder(String roomKey) {
            this.roomKey = roomKey;
            this.lastActiveAt = System.currentTimeMillis();
            this.since = this.lastActiveAt;
        }

        public String getRoomKey() {
            return roomKey;
        }

        public long getSince() {
            return since;
        }
    }

    /**
     * 这个房间用哪个账号连弹幕：优先房间自己配的 Cookie，其次平台主 Cookie；
     * 没有账号时退化为 ttwid（游客态各房间指纹不同，不该互相串行），再没有就用房间自己。
     */
    public static String ownerOf(DouYinRoom room) {
        String cookie = room == null ? null : room.getCookie();
        if (StrUtil.isBlank(cookie)) {
            cookie = CookieJar.get(CookiePlatform.DouYin);
        }
        String account = CookiePlatform.DouYin.accountId(cookie);
        if (StrUtil.isNotBlank(account)) {
            return "acc-" + account;
        }
        String ttwid = valueOf(cookie, "ttwid");
        if (StrUtil.isNotBlank(ttwid)) {
            return "ttwid-" + ttwid;
        }
        return room == null ? "anon" : "room-" + room.getRoomKey();
    }

    /**
     * 尝试占用弹幕会话
     *
     * @return true 表示这个房间可以连接；false 表示同账号已有别的房间在连（或租约未过期）
     */
    public static boolean tryAcquire(String owner, String roomKey) {
        if (StrUtil.isBlank(owner) || StrUtil.isBlank(roomKey)) {
            return true;
        }
        final Holder[] result = new Holder[1];
        HOLDERS.compute(owner, (key, current) -> {
            long now = System.currentTimeMillis();
            if (current == null || current.roomKey.equals(roomKey)) {
                result[0] = current == null ? new Holder(roomKey) : current;
                result[0].lastActiveAt = now;
                return result[0];
            }
            if (now - current.lastActiveAt > LEASE_TTL_MS) {
                log.warn("账号[{}]的弹幕会话原持有者[{}]已超过 {} 秒无续约，交由[{}]接管",
                        owner, current.roomKey, LEASE_TTL_MS / 1000, roomKey);
                result[0] = new Holder(roomKey);
                return result[0];
            }
            result[0] = current;
            return current;
        });
        return result[0] != null && roomKey.equals(result[0].roomKey);
    }

    /** 续约：连接期间由健康检查定期调用，证明这个房间还活着 */
    public static void renew(String owner, String roomKey) {
        if (StrUtil.isBlank(owner) || StrUtil.isBlank(roomKey)) {
            return;
        }
        Holder holder = HOLDERS.get(owner);
        if (holder != null && roomKey.equals(holder.roomKey)) {
            holder.lastActiveAt = System.currentTimeMillis();
        }
    }

    /** 释放：下播/断开/线程退出时调用，别的房间就能立刻接管 */
    public static void release(String owner, String roomKey) {
        if (StrUtil.isBlank(owner) || StrUtil.isBlank(roomKey)) {
            return;
        }
        HOLDERS.computeIfPresent(owner, (key, current) -> current.roomKey.equals(roomKey) ? null : current);
    }

    /** 当前占用者房间 key，没人占用返回 null */
    public static String holder(String owner) {
        Holder holder = StrUtil.isBlank(owner) ? null : HOLDERS.get(owner);
        return holder == null ? null : holder.roomKey;
    }

    /**
     * 会话是否空闲：没人持有，或持有者的租约已经过期（对方崩了没来得及交还）。
     * 只用于「游客态能否升级成登录态」的判断，不做占位。
     */
    public static boolean isFree(String owner) {
        if (StrUtil.isBlank(owner)) {
            return true;
        }
        Holder holder = HOLDERS.get(owner);
        return holder == null || System.currentTimeMillis() - holder.lastActiveAt > LEASE_TTL_MS;
    }

    private static String valueOf(String cookieStr, String name) {
        if (StrUtil.isBlank(cookieStr)) {
            return null;
        }
        for (String part : cookieStr.split(";")) {
            String item = part.trim();
            if (item.startsWith(name + "=")) {
                return item.substring(name.length() + 1).trim();
            }
        }
        return null;
    }
}
