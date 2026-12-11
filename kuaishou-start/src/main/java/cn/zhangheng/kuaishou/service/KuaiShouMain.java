package cn.zhangheng.kuaishou.service;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.LogUtil;
import cn.zhangheng.kuaishou.bean.KuaiShouRoom;
import com.zhangheng.util.ThrowableUtil;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/08/28 星期四 19:12
 * @version: 1.0
 * @description:
 */
public class KuaiShouMain extends MonitorMain<KuaiShouRoom, KuaiShouMonitor> {
    public KuaiShouMain(Setting setting) {
        super(setting);
    }

    @Override
    protected KuaiShouMonitor getRoomMonitor(KuaiShouRoom room) {
        return new KuaiShouMonitor(room);
    }

    @Override
    public String statistics(LogUtil logUtil, KuaiShouRoom room) {
        if (room.isLiving() || room.getLikeCount() != null) {
            String info = "粉丝数：" + StrUtil.blankToDefault(room.getFollowers(), "-")
                    + "，点赞数：" + StrUtil.blankToDefault(room.getLikeCount(), "-");
            if (room.getOnlineCount() != null) {
                info += "，在线：" + room.getOnlineCount();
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
