package cn.zhangheng.bilibili;

import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.bilibili.service.BiliMonitor;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.LogUtil;
import com.zhangheng.util.ThrowableUtil;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/26 星期一 22:30
 * @version: 1.0
 * @description:
 */
public class BiliMain extends MonitorMain<BiliRoom, BiliMonitor> {


    public BiliMain(Setting setting) {
        super(setting);
    }

    @Override
    protected BiliMonitor getRoomMonitor(BiliRoom room) {
        return new BiliMonitor(room);
    }

    @Override
    public String statistics(LogUtil logUtil, BiliRoom room) {
        if (room.isLiving() || room.getOnlineCount() > 0) {
            String info = "在线人数：" + room.getOnlineCount()
                    + "，最高在线人数：" + room.getMaxOnlineCount()
                    + "，人气：" + room.getViewers()
                    + "，点赞数：" + room.getLikeCount();
            if (room.getGiftCount() > 0) {
                info += "，礼物数：" + room.getGiftCount();
            }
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
