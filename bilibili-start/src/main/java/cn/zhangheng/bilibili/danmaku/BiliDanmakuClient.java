package cn.zhangheng.bilibili.danmaku;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.common.policy.count.CountPolicy;
import cn.zhangheng.common.policy.count.ExponentialCountPolicy;
import cn.zhangheng.common.policy.count.JitterCountPolicy;
import cn.zhangheng.common.util.TimeSleepUtil;
import cn.zhangheng.record.okhttp.OkHttpUtil;
import com.zhangheng.util.ThrowableUtil;
import com.zhangheng.util.UserAgentUtil;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.InflaterInputStream;

/**
 * B 站直播弹幕 WebSocket 客户端。
 *
 * <p>协议说明：16 字节包头（包长度、头长度、协议版本、操作码、序号）+ 包体。
 * 鉴权包 op=7、版本=1；心跳包 op=2、版本=1；服务端通知 op=5。
 * 为了不引入 brotli 依赖，鉴权时请求 protover=2，服务端通知包体用 zlib 压缩。</p>
 */
@Slf4j
public class BiliDanmakuClient {
    private static final int OP_HEARTBEAT = 2;
    private static final int OP_HEARTBEAT_REPLY = 3;
    private static final int OP_NOTIFICATION = 5;
    private static final int OP_AUTH = 7;
    private static final int OP_AUTH_REPLY = 8;
    private static final int HEADER_LENGTH = 16;
    private static final int PROTOCOL_VERSION = 2;
    private static final String HEARTBEAT_BODY = "[object Object]";

    private final BiliRoom room;
    private final Map<String, String> headers;
    @Setter
    private Listener listener;
    @Getter
    private volatile boolean running = false;
    private volatile boolean open = false;
    private volatile boolean authenticated = false;
    /** 当前连接建立时间，0 表示未连接 */
    @Getter
    private volatile long connectedSinceMs = 0L;
    /** 最近一次收到任意数据帧（弹幕推送、心跳回复）的时间，0 表示还没收到过 */
    @Getter
    private volatile long lastMessageMs = 0L;
    private volatile WebSocket webSocket;
    private volatile CountDownLatch closedLatch;
    private volatile String token;
    private volatile String websocketUrl;
    private Thread worker;
    private final OkHttpClient client;
    private final ScheduledExecutorService heartbeatExecutor;
    private ScheduledFuture<?> heartbeatFuture;
    private final Object sendLock = new Object();
    private final AtomicInteger reconnectCount = new AtomicInteger(0);
    /** 配置失败和断线重连共用；指数退避 5→10→20→30 秒，并加 ±2 秒抖动打散多房间同时重连 */
    private final CountPolicy reconnectDelayPolicy =
            new JitterCountPolicy(new ExponentialCountPolicy(5, 2, 30), 2);

    public BiliDanmakuClient(BiliRoom room, Listener listener) {
        this.room = room;
        this.listener = listener;
        this.headers = room.getRequestHead();
        this.client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(0, TimeUnit.SECONDS)
                .build();
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, room.getNickname() + "[" + room.getId() + "]B站弹幕心跳");
            t.setDaemon(true);
            return t;
        });
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        worker = new Thread(this::runLoop, room.getNickname() + "[" + room.getId() + "]B站弹幕监听");
        worker.setDaemon(true);
        worker.start();
    }

    private void runLoop() {
        try {
            if (!room.isLiving()) {
                log.info("B站直播间未开播，跳过弹幕连接：{}", room.getNickname());
                return;
            }
            while (running) {
                try {
                    if (!fetchDanmakuConfig()) {
                        try {
                            long delay = TimeSleepUtil.sleep(reconnectDelayPolicy, TimeUnit.SECONDS);
                            log.warn("B站弹幕配置获取失败，等待 {} 秒后重试：{}", delay, room.getNickname());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                    connectOnce();
                } catch (Exception e) {
                    log.error("B站弹幕连接异常：{}", ThrowableUtil.getAllCauseMessage(e));
                }
                if (!running) {
                    break;
                }
                int count = reconnectCount.incrementAndGet();
                try {
                    long delay = TimeSleepUtil.sleep(reconnectDelayPolicy, TimeUnit.SECONDS);
                    log.info("B站弹幕等待 {} 秒后进行第 {} 次重连：{}", delay, count, room.getNickname());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            running = false;
            open = false;
            authenticated = false;
            room.setSubtitleRunning(false);
        }
    }

    private boolean fetchDanmakuConfig() {
        String roomId = getRoomId();
        String url = "https://api.live.bilibili.com/room/v1/Danmu/getConf?room_id=" + roomId + "&platform=pc&player=web";
        try {
            String body = OkHttpUtil.getResponseBody(url, headers);
            if (body == null || !JSONUtil.isTypeJSON(body)) {
                log.warn("B站弹幕配置请求失败：{}", body);
                return false;
            }
            JSONObject json = JSONUtil.parseObj(body);
            if (json.getInt("code", -1) != 0) {
                log.warn("B站弹幕配置获取失败：({}) {}", json.getInt("code"), json.getStr("message"));
                return false;
            }
            JSONObject data = json.getJSONObject("data");
            if (data == null) {
                log.warn("B站弹幕配置为空");
                return false;
            }
            token = data.getStr("token");
            websocketUrl = chooseWebSocketUrl(data);
            if (token == null || token.isEmpty() || websocketUrl == null) {
                log.warn("B站弹幕地址或token为空，roomId={}", roomId);
                return false;
            }
            log.debug("B站弹幕配置获取成功：{}", websocketUrl);
            return true;
        } catch (Exception e) {
            log.error("B站弹幕配置获取异常：{}", ThrowableUtil.getAllCauseMessage(e));
            return false;
        }
    }

    /**
     * 从 host_server_list 里挑一个域名地址；优先 wss。
     * 不用 IP 直连，避免 TLS 证书主机名校验失败。
     */
    private String chooseWebSocketUrl(JSONObject data) {
        JSONArray hosts = data.getJSONArray("host_server_list");
        if (hosts != null && !hosts.isEmpty()) {
            for (int i = 0; i < hosts.size(); i++) {
                JSONObject host = hosts.getJSONObject(i);
                if (host == null) continue;
                String name = host.getStr("host");
                int port = host.getInt("wss_port", 0);
                if (name != null && !name.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") && port > 0) {
                    return "wss://" + name + ":" + port + "/sub";
                }
            }
        }
        String host = data.getStr("host");
        int port = data.getInt("port", 0);
        if (host != null && port > 0) {
            return "wss://" + host + ":" + port + "/sub";
        }
        return null;
    }

    private void connectOnce() {
        closedLatch = new CountDownLatch(1);
        open = false;
        authenticated = false;
        Request request = new Request.Builder()
                .url(websocketUrl)
                .header("User-Agent", headers.getOrDefault("User-Agent", UserAgentUtil.getRandomPc()))
                .header("Origin", "https://live.bilibili.com")
                .header("Referer", room.getRoomUrl())
                .header("Cookie", headers.getOrDefault("Cookie", ""))
                .build();

        log.info("B站弹幕连接中：{} {}", room.getNickname(), websocketUrl);
        webSocket = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                open = true;
                connectedSinceMs = System.currentTimeMillis();
                lastMessageMs = connectedSinceMs;
                log.info("B站弹幕连接成功：{}", room.getNickname());
                sendAuth(ws);
                startHeartbeat();
                if (listener != null) {
                    listener.onOpen();
                }
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                lastMessageMs = System.currentTimeMillis();
                try {
                    parsePackets(bytes.toByteArray(), 0);
                } catch (Exception e) {
                    log.warn("B站弹幕解析异常：{}", ThrowableUtil.getAllCauseMessage(e));
                }
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                lastMessageMs = System.currentTimeMillis();
                try {
                    handleMessage(text);
                } catch (Exception e) {
                    log.warn("B站弹幕文本解析异常：{}", ThrowableUtil.getAllCauseMessage(e));
                }
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                open = false;
                authenticated = false;
                connectedSinceMs = 0L;
                stopHeartbeat();
                log.info("B站弹幕正在关闭：{} {} {}", room.getNickname(), code, reason);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                open = false;
                authenticated = false;
                connectedSinceMs = 0L;
                stopHeartbeat();
                log.info("B站弹幕连接关闭：{} {} {}", room.getNickname(), code, reason);
                countDownLatch();
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                open = false;
                authenticated = false;
                connectedSinceMs = 0L;
                stopHeartbeat();
                if (running) {
                    log.error("B站弹幕连接失败：{}", ThrowableUtil.getAllCauseMessage(t));
                }
                countDownLatch();
            }
        });

        try {
            closedLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stopHeartbeat();
            WebSocket ws = webSocket;
            if (ws != null) {
                ws.cancel();
            }
            webSocket = null;
        }
    }

    private void countDownLatch() {
        CountDownLatch latch = closedLatch;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void sendAuth(WebSocket ws) {
        JSONObject auth = new JSONObject();
        auth.set("uid", getUid());
        try {
            auth.set("roomid", Long.parseLong(getRoomId()));
        } catch (NumberFormatException e) {
            auth.set("roomid", getRoomId());
        }
        auth.set("protover", PROTOCOL_VERSION);
        auth.set("platform", "web");
        auth.set("type", 2);
        auth.set("key", token);
        sendPacket(ws, OP_AUTH, 1, auth.toString());
    }

    private void startHeartbeat() {
        stopHeartbeat();
        heartbeatFuture = heartbeatExecutor.scheduleAtFixedRate(() -> {
            if (!running || !open) return;
            WebSocket ws = webSocket;
            if (ws == null) return;
            sendPacket(ws, OP_HEARTBEAT, 1, HEARTBEAT_BODY);
        }, 20, 30, TimeUnit.SECONDS);
    }

    private void stopHeartbeat() {
        ScheduledFuture<?> future = heartbeatFuture;
        if (future != null) {
            future.cancel(false);
            heartbeatFuture = null;
        }
    }

    private void sendPacket(WebSocket ws, int operation, int version, String body) {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] packet = new byte[HEADER_LENGTH + bodyBytes.length];
        writeInt(packet, 0, packet.length);
        writeShort(packet, 4, HEADER_LENGTH);
        writeShort(packet, 6, version);
        writeInt(packet, 8, operation);
        writeInt(packet, 12, 1);
        System.arraycopy(bodyBytes, 0, packet, HEADER_LENGTH, bodyBytes.length);
        synchronized (sendLock) {
            if (ws != null) {
                ws.send(ByteString.of(packet));
            }
        }
    }

    private void parsePackets(byte[] data, int depth) {
        if (data == null || data.length < HEADER_LENGTH || depth > 4) return;
        int offset = 0;
        while (offset + HEADER_LENGTH <= data.length) {
            int packetLength = readInt(data, offset);
            int headerLength = readShort(data, offset + 4);
            int version = readShort(data, offset + 6);
            int operation = readInt(data, offset + 8);
            if (packetLength < HEADER_LENGTH || headerLength < HEADER_LENGTH
                    || headerLength > packetLength || offset + packetLength > data.length) {
                log.debug("B站弹幕包长度非法：packetLength={}, headerLength={}, offset={}", packetLength, headerLength, offset);
                break;
            }
            byte[] body = Arrays.copyOfRange(data, offset + headerLength, offset + packetLength);
            handlePacket(version, operation, body, depth);
            offset += packetLength;
        }
    }

    private void handlePacket(int version, int operation, byte[] body, int depth) {
        if (operation == OP_NOTIFICATION) {
            if (version == 2) {
                byte[] inflated = inflate(body);
                if (inflated != null && inflated.length > 0) {
                    parsePackets(inflated, depth + 1);
                }
            } else if (version == 0 || version == 1) {
                handleMessage(new String(body, StandardCharsets.UTF_8));
            } else {
                log.debug("B站弹幕暂不支持的压缩版本：{}", version);
            }
        } else if (operation == OP_AUTH_REPLY) {
            String text = new String(body, StandardCharsets.UTF_8);
            try {
                JSONObject json = JSONUtil.parseObj(text);
                int code = json.getInt("code", 0);
                if (code == 0) {
                    authenticated = true;
                    reconnectCount.set(0);
                    reconnectDelayPolicy.reset();
                    log.info("B站弹幕鉴权成功：{}", room.getNickname());
                } else {
                    log.warn("B站弹幕鉴权失败：{} {}", code, json.getStr("message"));
                }
            } catch (Exception e) {
                log.debug("B站弹幕鉴权响应解析失败：{}", text);
            }
        } else if (operation == OP_HEARTBEAT_REPLY) {
            String text = new String(body, StandardCharsets.UTF_8);
//            log.debug("B站弹幕心跳回复：{}", text);
        }
    }

    private byte[] inflate(byte[] body) {
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(body));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(body.length * 2, 64))) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = in.read(buffer)) != -1) {
                out.write(buffer, 0, len);
            }
            return out.toByteArray();
        } catch (IOException e) {
            log.warn("B站弹幕zlib解压失败：{}", e.getMessage());
            return null;
        }
    }

    private void handleMessage(String text) {
        if (text == null || text.isEmpty()) return;
        JSONObject json;
        try {
            json = JSONUtil.parseObj(text);
        } catch (Exception e) {
            log.debug("B站弹幕消息不是JSON：{}", text);
            return;
        }
        String cmd = json.getStr("cmd");
        if (cmd == null) return;
        Object dataObj = json.get("data");
        JSONObject data = dataObj instanceof JSONObject ? (JSONObject) dataObj : null;

        if (cmd.startsWith("DANMU_MSG")) {
            handleDanmu(json);
        } else if (cmd.startsWith("SEND_GIFT") || cmd.startsWith("UNIVERSAL_EVENT_GIFT") || "GUARD_BUY".equals(cmd)) {
            handleGift(cmd, data);
        } else if ("INTERACT_WORD_V2".equals(cmd)) {
            handleInteractV2(data);
        } else if ("INTERACT_WORD".equals(cmd)) {
            handleInteract(data);
        } else if ("LIKE_INFO_V3_CLICK".equals(cmd)) {
            handleLike(data);
        } else if ("LIKE_INFO_V3_UPDATE".equals(cmd)) {
            if (data != null) {
                long count = data.getLong("click_count", 0L);
                if (count >= 0) room.setLikeCount(count);
            }
        } else if ("ONLINE_RANK_COUNT".equals(cmd)) {
            if (data != null) {
                int count = data.getInt("online_count", data.getInt("count", 0));
                if (count > 0) {
                    room.setOnlineCount(count);
                    event("【在线】人数：" + count);
                }
            }
        } else if ("ROOM_REAL_TIME_MESSAGE_UPDATE".equals(cmd)) {
            if (data != null) {
                int fans = data.getInt("fans", 0);
                if (fans > 0) {
                    room.setFollowers(fans);
                    if (listener != null) listener.onFollowers(fans);
                }
            }
        } else if ("SUPER_CHAT_MESSAGE".equals(cmd)) {
            handleSuperChat(data);
        } else if ("ROOM_CHANGE".equals(cmd)) {
            if (data != null) {
                String title = data.getStr("title");
                if (title != null && !title.isEmpty()) {
                    room.setTitle(title);
                    event("【标题】" + title);
                }
            }
        } else if ("LIVE".equals(cmd)) {
            event("【状态】直播开始");
        } else if ("PREPARING".equals(cmd)) {
            event("【状态】直播结束");
            Listener l = listener;
            if (l != null) {
                l.onLiveEnd();
            }
        }
    }

    private void handleDanmu(JSONObject json) {
        JSONArray info = json.getJSONArray("info");
        if (info == null || info.size() < 3) return;
        String message = String.valueOf(info.get(1));
        JSONArray user = info.getJSONArray(2);
        String uname = "未知用户";
        if (user != null && !user.isEmpty()) {
            Object name = user.get(1);
            if (name != null && !"null".equals(String.valueOf(name))) {
                uname = String.valueOf(name);
            }
        }
        if (listener != null) {
            listener.onChat(uname + " : " + message);
        }
    }

    private void handleGift(String cmd, JSONObject data) {
        if (data == null) return;
        String uname = data.getStr("uname");
        if (uname == null || uname.isEmpty()) uname = data.getStr("username");
        String giftName = data.getStr("giftName");
        if (giftName == null || giftName.isEmpty()) giftName = data.getStr("gift_name");
        int num = data.getInt("num", 1);

        // 新版 SEND_GIFT_V2 只给 base64 protobuf：field2=用户名，field10=礼物信息（field2=礼物名，field3=数量）
        if ((uname == null || uname.isEmpty() || giftName == null || giftName.isEmpty()) && data.getStr("pb") != null) {
            try {
                byte[] pb = Base64.getDecoder().decode(data.getStr("pb"));
                if (uname == null || uname.isEmpty()) uname = readProtoString(pb, 2);
                byte[] gift = readProtoBytes(pb, 10);
                if (gift != null) {
                    if (giftName == null || giftName.isEmpty()) giftName = readProtoString(gift, 2);
                    int parsedNum = readProtoVarint(gift, 3);
                    if (parsedNum > 0) num = parsedNum;
                }
            } catch (Exception e) {
                log.debug("B站礼物protobuf解析失败：{}", e.getMessage());
            }
        }
        if (uname == null || uname.isEmpty()) uname = "观众";
        if (giftName == null || giftName.isEmpty()) giftName = "礼物";
        room.addGiftCount(num);
        if ("GUARD_BUY".equals(cmd)) {
            event("【上舰】" + uname + " 开通了 " + giftName + " x" + num);
        } else {
            event("【礼物】" + uname + " 送出 " + giftName + " x" + num);
        }
    }

    private void handleInteract(JSONObject data) {
        if (data == null) return;
        String uname = data.getStr("uname");
        int type = data.getInt("msg_type", 0);
        if (type == 1) {
            event("【进场】" + uname);
        } else if (type == 2) {
            event("【关注】" + uname + " 关注了主播");
        } else {
            event("【互动】" + uname);
        }
    }

    /**
     * 新版互动消息只给一段 base64 的 protobuf：field1=uid，field2=用户名，field4=互动类型。
     * 这里不引入 protobuf 依赖，用最小解析器取出用户名和类型。
     */
    private void handleInteractV2(JSONObject data) {
        if (data == null) return;
        String pb = data.getStr("pb");
        if (pb == null || pb.isEmpty()) return;
        try {
            byte[] bytes = Base64.getDecoder().decode(pb);
            String uname = readProtoString(bytes, 2);
            int type = readProtoVarint(bytes, 4);
            if (uname == null || uname.isEmpty()) uname = "观众";
            if (type == 1) {
                event("【进场】" + uname);
            } else if (type == 2) {
                event("【关注】" + uname + " 关注了主播");
            } else {
                event("【互动】" + uname);
            }
        } catch (Exception e) {
            log.debug("B站互动protobuf解析失败：{}", e.getMessage());
        }
    }

    private String readProtoString(byte[] data, int targetField) {
        int offset = 0;
        while (offset < data.length) {
            int[] fieldInfo = readProtoField(data, offset);
            if (fieldInfo == null) return null;
            int field = fieldInfo[0];
            int wireType = fieldInfo[1];
            offset = fieldInfo[2];
            if (wireType == 0) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null) return null;
                offset = result[1];
            } else if (wireType == 2) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null || result[1] + result[0] > data.length) return null;
                int length = result[0];
                offset = result[1];
                if (field == targetField) {
                    return new String(data, offset, length, StandardCharsets.UTF_8);
                }
                offset += length;
            } else if (wireType == 5) {
                offset += 4;
            } else if (wireType == 1) {
                offset += 8;
            } else {
                return null;
            }
        }
        return null;
    }

    /** 返回指定 field 的 bytes 内容（wireType=2），找不到返回 null */
    private byte[] readProtoBytes(byte[] data, int targetField) {
        int offset = 0;
        while (offset < data.length) {
            int[] fieldInfo = readProtoField(data, offset);
            if (fieldInfo == null) return null;
            int field = fieldInfo[0];
            int wireType = fieldInfo[1];
            offset = fieldInfo[2];
            if (wireType == 0) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null) return null;
                offset = result[1];
            } else if (wireType == 2) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null || result[1] + result[0] > data.length) return null;
                int length = result[0];
                offset = result[1];
                if (field == targetField) {
                    return Arrays.copyOfRange(data, offset, offset + length);
                }
                offset += length;
            } else if (wireType == 5) {
                offset += 4;
            } else if (wireType == 1) {
                offset += 8;
            } else {
                return null;
            }
        }
        return null;
    }

    /** 返回指定 field 的 varint 值，找不到返回 0 */
    private int readProtoVarint(byte[] data, int targetField) {
        int offset = 0;
        while (offset < data.length) {
            int[] fieldInfo = readProtoField(data, offset);
            if (fieldInfo == null) return 0;
            int field = fieldInfo[0];
            int wireType = fieldInfo[1];
            offset = fieldInfo[2];
            if (wireType == 0) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null) return 0;
                if (field == targetField) return result[0];
                offset = result[1];
            } else if (wireType == 2) {
                int[] result = readProtoVarintValue(data, offset);
                if (result == null || result[1] + result[0] > data.length) return 0;
                offset = result[1] + result[0];
            } else if (wireType == 5) {
                offset += 4;
            } else if (wireType == 1) {
                offset += 8;
            } else {
                return 0;
            }
        }
        return 0;
    }

    /** 返回 [字段号, wireType, 下一个偏移]，失败返回 null */
    private int[] readProtoField(byte[] data, int offset) {
        int value = 0;
        int shift = 0;
        while (offset < data.length && shift < 32) {
            int b = data[offset++] & 0xFF;
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new int[]{value >>> 3, value & 0x7, offset};
            }
            shift += 7;
        }
        return null;
    }

    /** 返回 [varint值, 下一个偏移]，失败返回 null */
    private int[] readProtoVarintValue(byte[] data, int offset) {
        long value = 0;
        int shift = 0;
        while (offset < data.length && shift < 64) {
            int b = data[offset++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new int[]{(int) value, offset};
            }
            shift += 7;
        }
        return null;
    }

    private void handleLike(JSONObject data) {
        if (data == null) return;
        String uname = data.getStr("uname");
        String text = data.getStr("like_text");
        if (text == null || text.isEmpty()) text = "点赞了直播间";
        event("【点赞】" + uname + " " + text);
    }

    private void handleSuperChat(JSONObject data) {
        if (data == null) return;
        String message = data.getStr("message");
        int price = data.getInt("price", 0);
        String uname = null;
        JSONObject userInfo = data.getJSONObject("user_info");
        if (userInfo != null) uname = userInfo.getStr("uname");
        event("【醒目留言】" + uname + " ¥" + price + "：" + message);
    }

    private void event(String text) {
        if (listener != null) {
            listener.onEvent(text);
        }
    }

    private String getRoomId() {
        String roomId = room.getRoom_id();
        return roomId == null || roomId.isEmpty() ? room.getId() : roomId;
    }

    private int getUid() {
        String cookie = room.getCookie();
        if (cookie == null || cookie.isEmpty()) return 0;
        String[] parts = cookie.split(";");
        for (String part : parts) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && "DedeUserID".equals(kv[0])) {
                try {
                    return Integer.parseInt(kv[1]);
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    /**
     * 连接是否可用：线程在跑、WebSocket 已打开、鉴权已通过。
     * 供弹幕健康检查判断「连没连上」，不能阻塞。
     */
    public boolean isConnected() {
        return running && open && authenticated;
    }

    public int getReconnectCount() {
        return reconnectCount.get();
    }

    /**
     * 主动断开当前连接，交给 runLoop 按退避策略重连。
     * 用于连接假死（TCP 还在但收不到数据）时由健康检查触发，不销毁日志与字幕流程。
     */
    public void forceReconnect() {
        WebSocket ws = webSocket;
        if (!running || ws == null) {
            return;
        }
        log.warn("B站弹幕连接疑似假死，主动断开以触发重连：{}", room.getNickname());
        // cancel 会回调 onFailure → 释放 closedLatch → runLoop 重新走配置获取与连接
        ws.cancel();
    }

    public void stop() {
        running = false;
        countDownLatch();
        stopHeartbeat();
        WebSocket ws = webSocket;
        if (ws != null) {
            // 直接 cancel：close 会安排 60 秒后的强制关闭任务，导致 WebSocket 的
            // 非守护 ScheduledThreadPoolExecutor 在停止后继续存活一分钟。
            ws.cancel();
        }
        Thread w = worker;
        if (w != null && w != Thread.currentThread()) {
            w.interrupt();
        }
        heartbeatExecutor.shutdownNow();
        client.dispatcher().executorService().shutdownNow();
        client.connectionPool().evictAll();
    }

    private static void writeInt(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 24);
        data[offset + 1] = (byte) (value >>> 16);
        data[offset + 2] = (byte) (value >>> 8);
        data[offset + 3] = (byte) value;
    }

    private static void writeShort(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 8);
        data[offset + 1] = (byte) value;
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private static int readShort(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    public interface Listener {
        default void onOpen() {}

        /** 聊天弹幕（用户 : 内容） */
        void onChat(String text);

        /** 进场、礼物、点赞、状态等非聊天事件 */
        void onEvent(String text);

        /** 粉丝数变化 */
        default void onFollowers(int fans) {}

        /** 服务端通知直播结束 */
        default void onLiveEnd() {}
    }
}
