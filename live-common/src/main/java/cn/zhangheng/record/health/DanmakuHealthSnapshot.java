package cn.zhangheng.record.health;

import lombok.Data;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @version: 1.0
 * @description: 某一时刻的弹幕连接健康快照。由各平台的弹幕服务（B站/抖音 WebSocket、快手轮询）实现并给出，
 * 检查器只认这份纯数据，不直接碰客户端，方便单测与后续接入新平台。
 */
@Data
public class DanmakuHealthSnapshot {

    /** 本场次是否应保持弹幕连接（已开启弹幕记录且还没主动停止） */
    private boolean enabled;
    /** 弹幕客户端/轮询线程是否还活着 */
    private boolean running;
    /** 连接是否可用：WebSocket 已打开且鉴权通过，或轮询能正常拿到响应 */
    private boolean connected;
    /** 当前连接的建立时间，0 表示未连接 */
    private long connectedSinceMs;
    /** 最近一次收到数据/心跳响应的时间，0 表示还没收到过 */
    private long lastActiveMs;
    /** 累计重连次数 */
    private int reconnectCount;
    /** 状态描述，直接展示在面板与告警正文里 */
    private String state;
}
