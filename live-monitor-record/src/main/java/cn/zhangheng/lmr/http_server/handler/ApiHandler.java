package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.zhangheng.common.cache.CacheWithOnceLoadHelper;
import cn.zhangheng.douyin.bean.work.DouYinWork;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.http_server.annotation.OperationLog;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RateLimit;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.record.Recorder;
import cn.zhangheng.douyin.browser.DouYinVideoParse;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.Main;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.lmr.http_server.util.CheckUtils;
import cn.zhangheng.lmr.http_server.util.RateLimitResolvers;
import com.zhangheng.bean.Message;
import com.zhangheng.util.ThrowableUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;


/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/09/26 星期五 11:31
 * @version: 1.0
 * @description:
 */
@Slf4j
public class ApiHandler extends AnnotationHandler {
    private final CacheWithOnceLoadHelper<String, List<Map<String, Object>>> roomsQueryHelper;

    public ApiHandler(String prefix) {
        super(prefix, AuthResolvers.defaults(), RateLimitResolvers.defaults());
        roomsQueryHelper = CacheWithOnceLoadHelper.<String, List<Map<String, Object>>>builder(
                        key -> getRooms()
                )
                .cacheExpireMs(10_000)
                .cacheMaxSize(1)
                .loadTimeoutMs(5000)
                .pool(1, 2, 10)
                .holderMapMaxSize(10)
                .build();
    }

    private static List<Map<String, Object>> getRooms() {
//        long sta = System.currentTimeMillis();
        List<Map<String, Object>> list = FileModeMain.getRoomFileMap().values().stream()
                .map(ApiHandler::getRoomsMap)
                .filter(m -> m != null && !m.isEmpty())
                .sorted(Comparator.comparing(m -> m.get("isRunning").equals(false)))
                .collect(Collectors.toList());
//        log.debug("getRooms耗时:{}ms", System.currentTimeMillis() - sta);
        return list;
    }

    /**
     * 房间列表：普通接口（普通令牌即可查看，但自动脱敏）；
     * 带秘钥令牌时返回全量数据
     */
    @Endpoint(value = "/rooms", auth = AuthPolicy.NORMAL)
    public void rooms(RequestContext ctx) throws Exception {
        // 房间列表是实时状态，禁止浏览器缓存
        ctx.exchange().getResponseHeaders().set("Cache-Control", "no-store");
        Message<Object> msg = ctx.message();
        String roomsKey = "rooms";
        Map<String, String> query = ctx.query();
        if ("true".equalsIgnoreCase(query.get("manual"))) {
            roomsQueryHelper.invalidate(roomsKey);
        }
        List<Map<String, Object>> collect = roomsQueryHelper.get(roomsKey, 5000);
        // 普通令牌（含匿名获取的）一律脱敏：只有秘钥令牌/同源会话才给全量
        msg.setData(CheckUtils.needDesensitize(ctx) ? maskForPublic(collect) : collect);
    }

    /**
     * 抖音作品解析：普通令牌即可访问，按来源 IP 做轻量限流，阈值实时读 server.api.parsePerMinute（0 为不限）
     */
    @OperationLog(value = "抖音作品解析", module = "抖音解析")
    @Endpoint(value = "/videoParsing", auth = AuthPolicy.NORMAL)
    @RateLimit(configKey = "server.api.parsePerMinute", limit = 3)
    public void videoParsing(RequestContext ctx) throws Exception {
        Message<Object> msg = ctx.message();
        Map<String, String> query = ctx.query();
        parseVideo(msg, query);
    }

    private static Map<String, Object> getRoomsMap(RoomFileModel model) {
        try {
            Map<String, Object> map = new HashMap<>();
            map.put("key", model.getId());
            Main main = model.getMain();
            map.put("isRunning", model.isRunning());
            map.put("startTime", model.getStartTime());
            map.put("endTime", model.getEndTime());
            map.put("status", main.getMonitorMain().getStatus());
            map.put("room-status", main.getMonitorMain().getRoomMonitor().getState());
            Room room = main.getMonitorMain().getRoom();
            // 弹幕录制：抖音、B 站支持，取运行时真实状态（弹幕连接是否在跑），供卡片显示标识与启停按钮
            String platform = room.getPlatform() == null ? null : room.getPlatform().name();
            boolean subtitleSupported = "DouYin".equals(platform) || "Bili".equals(platform);
            boolean subtitleRunning = subtitleSupported && main.getMonitorMain().getRoomMonitor().getIsOpenSubtitle();
            map.put("subtitleSupported", subtitleSupported);
            map.put("isOpenSubtitle", subtitleRunning);
            JSONObject entries = JSONUtil.parseObj(room);
            entries.remove("cookie");
            entries.append("statistics", main.getMonitorMain().statistics(null, room));
            // 房间配置在运行时已是精简的 RoomSetting，直接按字段取，避免再解析一遍 JSON
            RoomSetting roomSetting = room.getSetting();
            Map<String, Object> settingMap = new HashMap<>();
            if (roomSetting != null) {
                String cookie = roomSetting.getCookie();
                if (StrUtil.isNotBlank(cookie) && !"null".equalsIgnoreCase(cookie)) {
                    settingMap.put("cookie", cookie.length() > 100 ? cookie.substring(0, 100) + "......" : cookie);
                }
                // 房间是否显式选了「仅游客」：面板据此回显开关状态
                settingMap.put("guestOnly", roomSetting.isGuestOnly());
                settingMap.put("delayIntervalSec", roomSetting.getDelayIntervalSec());
                settingMap.put("isLoop", roomSetting.isLoop());
                settingMap.put("openSubtitle", roomSetting.isOpenSubtitle());
                settingMap.put("convertFlvToMp4", roomSetting.isConvertFlvToMp4());
                settingMap.put("recordQuality", roomSetting.getRecordQuality());
            }

            settingMap.put("isAutoRecord", main.getMonitorMain().isAutoRecord());
            if (roomSetting == null || !roomSetting.isNotice()) {
                settingMap.put("isNotice", Boolean.FALSE);
            } else {
                settingMap.put("isNotice", Boolean.TRUE);
                settingMap.put("xiZhiUrl", StrUtil.replace(roomSetting.getXiZhiUrl(), 25, 50, "***"));
            }
            entries.set("setting", settingMap);
            map.put("room", entries);
            Recorder recorder = main.getMonitorMain().getRecorder();
            if (recorder != null) {
                Map<String, Object> record = new HashMap<>();
                record.put("msg", recorder.getProgressMsg());
                record.put("definition", recorder.getDefinition());
                record.put("path", recorder.getCurrentFilePath());
                record.put("isRecord", recorder.isRunning());
                // 已提交创建、还没进入运行状态
                record.put("pending", main.getMonitorMain().isRecordPending());
                map.put("recorder", record);
            }
            // 首次启动时 recorder 还没创建，用顶层字段补上启动中状态
            map.put("recordPending", main.getMonitorMain().isRecordPending());
            return map;
        } catch (Exception e) {
            if (!(e instanceof NullPointerException)) {
                log.error(ThrowableUtil.getAllCauseMessage(e), e);
            }
        }
        return null;
    }

    /**
     * 匿名只读脱敏：不修改缓存对象，逐层复制后剔除隐私字段
     * - recorder.path：本机录制文件绝对路径（暴露磁盘结构与用户名）
     * - room.setting.cookie：平台 Cookie 片段
     * - room.setting.xiZhiUrl：息知通知地址
     */
    private static List<Map<String, Object>> maskForPublic(List<Map<String, Object>> source) {
        List<Map<String, Object>> out = new ArrayList<>(source == null ? 0 : source.size());
        if (source == null) return out;
        for (Map<String, Object> item : source) {
            Map<String, Object> copy = new HashMap<>(item);
            Object recorder = copy.get("recorder");
            if (recorder instanceof Map) {
                Map<String, Object> rec = new HashMap<>((Map<String, Object>) recorder);
                rec.remove("path");
                copy.put("recorder", rec);
            }
            Object room = copy.get("room");
            if (room instanceof JSONObject) {
                // 深拷贝，避免污染缓存里的共享对象
                JSONObject roomCopy = JSONUtil.parseObj(((JSONObject) room).toString());
                JSONObject setting = roomCopy.getJSONObject("setting");
                if (setting != null) {
                    setting.remove("cookie");
                    setting.remove("xiZhiUrl");
                }
                copy.put("room", roomCopy);
            }
            out.add(copy);
        }
        return out;
    }

    private void parseVideo(Message msg, Map<String, String> query) {
        try {
            String url = query.get("url");
            String isRefresh = query.get("isRefresh");
            if (StrUtil.isBlank(url)) {
                throw new IllegalArgumentException("缺少解析链接，请粘贴抖音作品分享内容");
            }
            DouYinWork parse = DouYinVideoParse.parse(url, "true".equals(isRefresh));
            if (parse == null) {
                throw new IllegalStateException("未解析到作品信息，请确认链接是否为抖音视频/图文作品");
            }
            msg.setData(parse);
            msg.setMessage("解析成功！");
        } catch (Throwable e) {
            // 线程池包装的异常要剥到最内层，否则前端只能看到 ExecutionException 这种无意义信息
            msg.setCode(1);
            msg.setMessage(describe(e));
            msg.setData(briefChain(e));
        }
    }

    /**
     * 取最内层异常的具体原因；原因为空时退回异常类名，保证前端永远有可读提示
     */
    private static String describe(Throwable e) {
        Throwable root = ThrowableUtil.getRootCause(e);
        if (root == null) root = e;
        String text = root.getMessage();
        if (StrUtil.isBlank(text) && root.getCause() != null) {
            text = root.getCause().getMessage();
        }
        if (StrUtil.isBlank(text)) {
            text = root.getClass().getSimpleName();
        }
        text = text.replaceAll("\\s+", " ").trim();
        return text.length() > 240 ? text.substring(0, 240) + "…" : text;
    }

    /**
     * 精简异常链（类名: 原因），最多保留三层，便于贴日志又不刷屏
     */
    private static String briefChain(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 3) {
            if (depth > 0) sb.append(" <- ");
            sb.append(cur.getClass().getSimpleName());
            String m = cur.getMessage();
            if (StrUtil.isNotBlank(m)) {
                m = m.replaceAll("\\s+", " ").trim();
                sb.append(": ").append(m.length() > 120 ? m.substring(0, 120) + "…" : m);
            }
            cur = cur.getCause();
            depth++;
        }
        return sb.toString();
    }

}
