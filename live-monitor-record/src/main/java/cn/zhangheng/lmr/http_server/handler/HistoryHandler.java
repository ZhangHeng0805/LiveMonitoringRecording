package cn.zhangheng.lmr.http_server.handler;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.lmr.FileModeMain;
import cn.zhangheng.lmr.bean.RoomFileModel;
import cn.zhangheng.lmr.http_server.util.AuthResolvers;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.http_server.router.AnnotationHandler;
import cn.zhangheng.record.http_server.router.AuthPolicy;
import cn.zhangheng.record.http_server.router.Endpoint;
import cn.zhangheng.record.http_server.router.RequestContext;
import cn.zhangheng.record.record.Recorder;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.service.SessionRecorder;
import cn.zhangheng.storage.LiveStorage;
import cn.zhangheng.storage.bean.LiveSession;
import cn.zhangheng.storage.bean.MetricPoint;
import cn.zhangheng.storage.bean.RecordFileInfo;
import com.zhangheng.bean.Message;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 历史数据接口：场次列表、场次详情（含在线曲线与录制文件）、区间汇总。
 * 全部只读，普通令牌即可访问；写库动作只发生在监听过程埋点里。
 */
public class HistoryHandler extends AnnotationHandler {

    /** 单页最大条数，避免前端误传 limit=100000 把内存打满 */
    private static final int MAX_LIMIT = 500;

    public HistoryHandler(String prefix) {
        super(prefix, AuthResolvers.defaults());
    }

    /**
     * 场次列表：支持按房间、平台、时间范围、关键词筛选与分页
     */
    @Endpoint(value = "/sessions", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void sessions(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        Map<String, String> q = ctx.query();
        String roomId = StrUtil.trimToNull(q.get("roomId"));
        String platform = StrUtil.trimToNull(q.get("platform"));
        String keyword = StrUtil.trimToNull(q.get("keyword"));
        if (keyword != null && keyword.length() > 100) {
            keyword = keyword.substring(0, 100);
        }
        long[] range = resolveRange(q, 7);
        int limit = clamp(intParam(q, "limit", 50), 1, MAX_LIMIT);
        int offset = Math.max(0, intParam(q, "offset", 0));
        try {
            List<LiveSession> list = store.listSessions(roomId, platform, keyword, range[0], range[1], limit, offset);
            enrichLiveRecording(list);
            int total = store.countSessions(roomId, platform, keyword, range[0], range[1]);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("total", total);
            data.put("limit", limit);
            data.put("offset", offset);
            data.put("from", range[0]);
            data.put("to", range[1]);
            data.put("keyword", keyword);
            data.put("list", list);
            msg.setData(data);
            msg.setMessage("共 " + total + " 场");
        } catch (Exception e) {
            fail(msg, e);
        }
    }

    /**
     * 场次详情：场次信息 + 采样点 + 录制产物，一次请求给齐详情页需要的全部数据
     */
    @Endpoint(value = "/detail", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void detail(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        long id = longParam(ctx.query(), "id", 0);
        if (id <= 0) {
            msg.setCode(1);
            msg.setMessage("缺少场次 id");
            return;
        }
        try {
            LiveSession session = store.findSession(id);
            if (session == null) {
                msg.setCode(1);
                msg.setMessage("场次不存在：" + id);
                return;
            }
            enrichLiveRecording(java.util.Collections.singletonList(session));
            List<MetricPoint> metrics = store.listMetrics(id, 0);
            List<RecordFileInfo> records = store.listRecordFiles(id);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("session", session);
            data.put("metrics", metrics);
            data.put("records", records);
            msg.setData(data);
            msg.setMessage("场次详情获取成功");
        } catch (Exception e) {
            fail(msg, e);
        }
    }

    /**
     * 区间汇总：场次数、总时长、录制总量、峰值、平台分布、按天趋势
     */
    @Endpoint(value = "/overview", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void overview(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        Map<String, String> q = ctx.query();
        String roomId = StrUtil.trimToNull(q.get("roomId"));
        String platform = StrUtil.trimToNull(q.get("platform"));
        String keyword = StrUtil.trimToNull(q.get("keyword"));
        if (keyword != null && keyword.length() > 100) {
            keyword = keyword.substring(0, 100);
        }
        long[] range = resolveRange(q, 30);
        try {
            Map<String, Object> data = store.overview(roomId, platform, keyword, range[0], range[1]);
            data.put("from", range[0]);
            data.put("to", range[1]);
            msg.setData(data);
            msg.setMessage("汇总获取成功");
        } catch (Exception e) {
            fail(msg, e);
        }
    }

    /**
     * 房间候选：历史里出现过的直播间，供筛选下拉使用
     */
    @Endpoint(value = "/rooms", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void rooms(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        try {
            msg.setData(store.listRooms(clamp(intParam(ctx.query(), "limit", 50), 1, MAX_LIMIT)));
            msg.setMessage("房间列表获取成功");
        } catch (Exception e) {
            fail(msg, e);
        }
    }

    /**
     * 告警记录：按时间、级别筛选，供历史页「告警」区展示
     */
    @Endpoint(value = "/alerts", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void alerts(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        Map<String, String> q = ctx.query();
        long[] range = resolveRange(q, 7);
        String level = StrUtil.trimToNull(q.get("level"));
        String category = StrUtil.trimToNull(q.get("category"));
        String keyword = StrUtil.trimToNull(q.get("keyword"));
        if (keyword != null && keyword.length() > 100) {
            keyword = keyword.substring(0, 100);
        }
        int limit = clamp(intParam(q, "limit", 100), 1, MAX_LIMIT);
        int offset = Math.max(0, intParam(q, "offset", 0));
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("total", store.countAlerts(range[0], range[1], level, category, keyword));
            data.put("byLevel", store.countAlertsByLevel(range[0], range[1], category, keyword));
            data.put("categories", store.listAlertCategories(range[0], range[1]));
            data.put("limit", limit);
            data.put("offset", offset);
            data.put("from", range[0]);
            data.put("to", range[1]);
            data.put("list", store.listAlerts(range[0], range[1], level, category, keyword, limit, offset));
            msg.setData(data);
            msg.setMessage("告警记录获取成功");
        } catch (Exception e) {
            fail(msg, e);
        }
    }

    /**
     * 存储状态：页面顶部展示「记录中/未开启」与库文件位置
     */    @Endpoint(value = "/status", match = Endpoint.Match.EXACT, auth = AuthPolicy.NORMAL)
    public void status(RequestContext ctx) {
        Message<Object> msg = ctx.message();
        LiveStorage store = storeOrNull(msg);
        if (store == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", true);
        data.put("dbFile", store.getDbFile().getAbsolutePath());
        data.put("dbSizeBytes", store.getDbFile().length());
        data.put("sampleIntervalSec", store.getConfig().getSampleIntervalSec());
        data.put("retentionDays", store.getConfig().getRetentionDays());
        msg.setData(data);
        msg.setMessage("存储运行中");
    }

    /**
     * 场次时长、录制列不能只看库里：进行中的场次 duration_sec 还是 NULL，
     * 录制文件也要等切片结束才落库。这里按当前内存里的录制器补一份实时状态，
     * 让历史页能显示「已播多久、正在录制多久 / 已写多少」。
     */
    private static void enrichLiveRecording(List<LiveSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        Map<Long, RecordingState> states = liveRecordingStates();
        if (states.isEmpty()) {
            return;
        }
        for (LiveSession session : sessions) {
            if (session == null || !session.isOngoing()) {
                continue;
            }
            RecordingState state = states.get(session.getId());
            if (state == null) {
                continue;
            }
            session.setRecording(state.running);
            session.setRecordingPending(state.pending);
            session.setRecordingMs(state.timeMs);
            session.setRecordingBytes(state.bytes);
            session.setRecordingDefinition(state.definition);
        }
    }

    /**
     * 当前正在监听/录制的房间，按场次 id 建索引；只读内存状态，不阻塞录制线程
     */
    private static Map<Long, RecordingState> liveRecordingStates() {
        Map<Long, RecordingState> states = new HashMap<>();
        for (RoomFileModel model : FileModeMain.getRoomFileMap().values()) {
            try {
                if (model == null || model.getMain() == null) {
                    continue;
                }
                MonitorMain<?, ?> monitor = model.getMain().getMonitorMain();
                if (monitor == null) {
                    continue;
                }
                Room room = monitor.getRoom();
                if (room == null) {
                    continue;
                }
                long sessionId = SessionRecorder.currentSessionId(room);
                if (sessionId <= 0) {
                    continue;
                }
                Recorder recorder = monitor.getRecorder();
                boolean running = recorder != null && recorder.isRunning();
                boolean pending = monitor.isRecordPending();
                if (!running && !pending) {
                    continue;
                }
                RecordingState state = new RecordingState();
                state.running = running;
                state.pending = pending;
                if (running && recorder != null) {
                    state.timeMs = Math.max(0L, recorder.getTimeMs());
                    state.bytes = Math.max(0L, recorder.getDownloadSize());
                    state.definition = recorder.getDefinition();
                }
                states.put(sessionId, state);
            } catch (Exception ignored) {
                // 房间可能正在启停，取不到状态时跳过，不影响历史列表
            }
        }
        return states;
    }

    private static final class RecordingState {
        private boolean running;
        private boolean pending;
        private long timeMs;
        private long bytes;
        private String definition;
    }

    /**
     * 懒启动存储；未开启或启动失败时直接把错误写进响应，不再往下走
     */
    private LiveStorage storeOrNull(Message<Object> msg) {
        LiveStorage store = SessionRecorder.storage();
        if (store == null) {
            msg.setCode(1);
            msg.setMessage("场次存储未开启（配置项 storage.enabled=false 或数据库初始化失败）");
        }
        return store;
    }

    /**
     * 时间范围：days 优先算「最近 N 天」，也允许显式 from/to（毫秒时间戳）
     */
    private static long[] resolveRange(Map<String, String> q, int defaultDays) {
        long from = longParam(q, "from", 0);
        long to = longParam(q, "to", 0);
        if (from <= 0 && to <= 0) {
            int days = clamp(intParam(q, "days", defaultDays), 1, 3650);
            long now = System.currentTimeMillis();
            from = now - TimeUnit.DAYS.toMillis(days);
            to = now;
        }
        return new long[]{from, to};
    }

    private static int intParam(Map<String, String> q, String key, int def) {
        String v = q.get(key);
        if (StrUtil.isBlank(v)) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long longParam(Map<String, String> q, String key, long def) {
        String v = q.get(key);
        if (StrUtil.isBlank(v)) {
            return def;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void fail(Message<Object> msg, Exception e) {
        msg.setCode(1);
        msg.setMessage("历史数据查询失败：" + e.getMessage());
    }
}
