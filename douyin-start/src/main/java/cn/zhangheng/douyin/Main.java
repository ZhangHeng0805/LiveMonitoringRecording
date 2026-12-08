package cn.zhangheng.douyin;

import cn.zhangheng.record.service.ApplicationMain;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.douyin.bean.DouYinRoom;
import cn.zhangheng.douyin.service.DouYinMain;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/20 星期二 12:35
 * @version: 1.0
 * @description:
 */
public class Main extends ApplicationMain<DouYinRoom> {

    public static void main(String[] args) {
        new Main().start(null, args);
    }

    @Override
    protected MonitorMain<DouYinRoom, ?> getMonitorMain(DouYinRoom room, Setting setting) {
        return new DouYinMain(setting);
    }

    @Override
    protected DouYinRoom getRoom(Room.Platform platform, String id) {
        return new DouYinRoom(id);
    }

    @Override
    protected Room.Platform[] supportedPlatforms() {
        return new Room.Platform[]{Room.Platform.DouYin};
    }
}
