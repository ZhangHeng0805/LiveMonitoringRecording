package cn.zhangheng.douyin.service;

import cn.zhangheng.browser.factory.PlaywrightBrowserFactory;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.douyin.bean.DouYinRoom;
import com.zhangheng.util.ThrowableUtil;

import java.util.Objects;


/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 04:50
 * @version: 1.0
 * @description:
 */
public class DouYinMain extends MonitorMain<DouYinRoom, DouYinRoomMonitor> {

    public DouYinMain(Setting setting) {
        super(setting);
        // 浏览器是否无头属于全局配置，在监听启动时统一应用，房间级配置不再携带
        PlaywrightBrowserFactory.setHeadless(!Objects.equals(setting == null ? null : setting.getBrowserHeadless(), Boolean.FALSE));
    }

    @Override
    protected DouYinRoomMonitor getRoomMonitor(DouYinRoom room) {
        return new DouYinRoomMonitor(room);
    }

    @Override
    public String statistics(LogUtil logUtil, DouYinRoom room) {
        if (room.isLiving() || room.getUserCountStr() != null) {
            String info = "在线人数：" + room.getUserCountStr() + "，最高在线人数：" + room.getMaxOnlineCount() + "，点赞数：" + room.getLikeCount() + "，总观看人数：" + room.getTotalUserStr();
            if (room.getCounter() != null) info += ", " + room.getCounter();
            if (logUtil != null) {
                try {
                    logUtil.log(info);
                } catch (Exception e) {
                    log.warn("{} #统计日志产生异常：{}", info, ThrowableUtil.getAllCauseMessage(e));
                }
            }
            return info;
        }
        return "";
    }
}
