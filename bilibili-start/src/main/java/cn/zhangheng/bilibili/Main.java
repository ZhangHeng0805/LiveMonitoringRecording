package cn.zhangheng.bilibili;

import cn.zhangheng.bilibili.bean.BiliRoom;
import cn.zhangheng.record.service.ApplicationMain;
import cn.zhangheng.record.service.MonitorMain;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.Setting;

public class Main extends ApplicationMain<BiliRoom> {


    public static void main(String[] args) {
        new Main().start(null, args);
    }

    @Override
    protected MonitorMain<BiliRoom, ?> getMonitorMain(BiliRoom room, Setting setting) {
        return new BiliMain(setting);
    }

    @Override
    protected BiliRoom getRoom(Room.Platform platform, String id) {
        return new BiliRoom(id);
    }

    @Override
    protected Room.Platform[] supportedPlatforms() {
        return new Room.Platform[]{Room.Platform.Bili};
    }

}