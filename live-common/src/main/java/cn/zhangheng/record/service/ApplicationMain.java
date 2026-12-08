package cn.zhangheng.record.service;

import cn.hutool.core.util.StrUtil;
import cn.hutool.log.Log;
import cn.hutool.log.LogFactory;
import cn.zhangheng.common.setting.ConfigKit;
import cn.zhangheng.record.activation.ActivationResult;
import cn.zhangheng.record.activation.ActivationUtil;
import cn.zhangheng.record.activation.TrialState;
import cn.zhangheng.record.activation.TrialWatcher;
import cn.zhangheng.record.bean.Constant;
import cn.zhangheng.record.bean.Room;
import cn.zhangheng.record.bean.RoomSetting;
import cn.zhangheng.record.bean.Setting;
import cn.zhangheng.record.util.TrayIconUtil;
import com.zhangheng.util.ThrowableUtil;
import lombok.Getter;

import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.Scanner;
import java.util.concurrent.TimeUnit;
import java.util.jar.Manifest;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/05/27 星期二 10:30
 * @version: 1.0
 * @description: 应用启动核心
 */
public abstract class ApplicationMain<R extends Room> {
    private static final Log log = LogFactory.get();
    @Getter
    protected R room;
    @Getter
    protected MonitorMain<R, ?> monitorMain;


    private String getBanner() {
        return "\n" +
                "            ***************       ***       ***\n" +
                "            **************        ***       ***\n" +
                "                    ***           ***       ***\n" +
                "                  ***             *************\n" +
                "                ***               *************\n" +
                "              ***                 ***       ***\n" +
                "            ***************       ***       ***\n" +
                "           ****************       ***       ***\n" +
                "\n" +
                "*****   程序：" + Constant.Application + " " + getProjectVersion() + "\n" +
                "*****   默认配置文件：" + Constant.Setting_Name + "\n" +
                "*****   默认激活文件：" + Constant.ActivateVoucherFilePath + "\n" +
                "*****   作者：星曦向荣       邮箱：zhangheng_0805@163.com\n" +
                "*****   作者GitHub主页：https://github.com/ZhangHeng0805";
    }

    public void start(Setting setting, String[] args) {
        System.out.println(getBanner());
        Setting config = ConfigKit.get(Setting.class);
        ActivationResult activation = ActivationUtil.checkActivation(Constant.deviceUniqueId,
                config.getActivateVoucherPath(), config.getTrialDays());
        if (activation.isBlocked()) {
            String message = activation.getMessage();
            log.error(message);
            System.out.println(message);
            try {
                System.out.println("程序即将自动退出......");
                TimeUnit.SECONDS.sleep(3);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            System.exit(0);
        } else if (activation.hasMessage()) {
            log.warn(activation.getMessage());
            System.out.println(activation.getMessage());
        }
        TrialState.update(activation);
        // 命令模式没有常驻托盘：提醒只走日志与控制台
        TrialWatcher.setNotifier((message, error) -> {
            if (error) {
                log.error(message);
            } else {
                log.warn(message);
            }
            System.out.println(message);
        });
        TrialWatcher.start(Constant.deviceUniqueId, config.getActivateVoucherPath(), config.getTrialDays());
        Room.Platform[] platforms = supportedPlatforms();
        String platformsStr = supportedPlatformsStr(platforms);
        System.out.println(Constant.Application + " - " + platformsStr);
        // 检查是否有参数传递
        if (args.length == 0) {
            Scanner scanner = new Scanner(System.in);
            // 提示用户输入
            while (true) {
                Room.Platform platform = null;
                if (platforms.length > 1) {
                    System.out.print("请输入要监听的直播间平台(" + platformsStr + "): ");
                    String p = scanner.nextLine();
                    // 读取一行文本
                    if (StrUtil.isBlank(p)) {
                        continue;
                    }
                    try {
                        platform = Room.Platform.valueOf(p);
                    } catch (Exception e) {
                        continue;
                    }
                    int indexOf = new ArrayList<>(Arrays.asList(platforms)).indexOf(platform);
                    if (indexOf < 0) {
                        System.out.println("错误: " + platform.getName() + " 不支持该平台");
                        continue;
                    }
                }

                System.out.print("请输入要监听的直播间ID: ");
                String roomID = scanner.nextLine(); // 读取一行文本
                if (StrUtil.isBlank(roomID)) {
                    continue;
                }
                System.out.print("是否录制需要监听的抖音直播间视频？(y:是/n:否): ");
                String isRecord = scanner.nextLine(); // 读取一行文本

                R room = getRoom(platform, roomID);
                if (isRecord.equalsIgnoreCase("y")) {
                    listen(room, setting, true);
                } else {
                    listen(room, setting, false);
                }
                break;
            }
        } else {
            //参数[直播间ID 是否录屏 平台]
            String id = args[0];
            boolean isRecord = args.length >= 2 && Boolean.parseBoolean(args[1]);
            Room.Platform platform = null;
            if (args.length >= 3) {
                String pla = args[2];
                try {
                    platform = Room.Platform.valueOf(pla);
                } catch (Exception e) {
                    log.error(pla + " 直播平台错误！支持的平台有: " + platformsStr, e);
                    return;
                }
                int indexOf = new ArrayList<>(Arrays.asList(platforms)).indexOf(platform);
                if (indexOf < 0) {
                    log.error("错误: " + platform.getName() + " 不支持该平台");
                }
            }
            R room = getRoom(platform, id);
            listen(room, setting, isRecord);
        }
    }

    public void start(Setting setting, String id, Room.Platform platform, boolean isRecord) {
        R room = getRoom(platform, id);
        listen(room, setting, isRecord);
    }

    protected abstract MonitorMain<R, ?> getMonitorMain(R room, Setting setting);

    protected abstract R getRoom(Room.Platform platform, String id);

    protected abstract Room.Platform[] supportedPlatforms();

    private String supportedPlatformsStr(Room.Platform[] platforms) {
        StringBuilder notice = new StringBuilder();
        for (int i = 0; i < platforms.length; i++) {
            if (i == platforms.length - 1) {
                notice.append(platforms[i].name()).append(":").append(platforms[i].getName());
            } else {
                notice.append(platforms[i].name()).append(":").append(platforms[i].getName()).append(" / ");
            }
        }
        return notice.toString();
    }

    private void listen(R room, Setting setting, boolean isRecord) {
        boolean isLoop;
        this.room = room;
        //是否循环监听
        TrayIconUtil iconUtil = TrayIconUtil.getInstance(Constant.Application + " - " + room.getPlatform().getName() + ":" + room.getId());
        try {
            TrayIconUtil.getThreadInstance().set(iconUtil);
            do {
                if (setting == null) {
                    try {
                        setting = ConfigKit.get(Setting.class, true);
                    } catch (Exception e) {
                        log.warn("读取配置文件异常：" + ThrowableUtil.getAllCauseMessage(e));
                    }
                }
                room.reset();//重置直播间
                // 房间只持有裁剪后的房间级配置，完整全局配置留给 MonitorMain（告警、健康检查要用）
                room.setSetting(RoomSetting.from(setting, room.getPlatform()));
                monitorMain = getMonitorMain(room, setting);
                monitorMain.start(room, isRecord);
                // 以本次监听实际使用的 setting 为准，避免 room.setting 被其他路径替换后
                // 把“关闭循环监听”误判成开启；forceStop 后绝不再进入下一轮
                isLoop = !monitorMain.getIsForceStop() && setting != null && setting.isLoop();
                log.debug("直播监听本轮结束：forceStop={}, isLoop={}", monitorMain.getIsForceStop(),
                        setting != null && setting.isLoop());
            } while (isLoop);
        } finally {
            iconUtil.shutdown();
            TrayIconUtil.getThreadInstance().remove();
        }
        log.info("{}直播间 {}[{}]监听结束！", room.getPlatform().getName(), room.getNickname(), room.getId());
    }

    public String getProjectVersion() {
        // 通过当前类的类加载器获取 MANIFEST.MF
        try {
            // 获取当前类所在的 JAR 包路径
            String className = getClass().getName().replace('.', '/') + ".class";
            String classPath = Objects.requireNonNull(getClass().getClassLoader().getResource(className)).toString();

            // 仅在 JAR 包中有效（shade 打包后是一个独立 JAR）
            if (classPath.startsWith("jar:")) {
                // 截取 MANIFEST.MF 的路径
                String manifestPath = classPath.substring(0, classPath.lastIndexOf('!') + 1) + "/META-INF/MANIFEST.MF";
                Manifest manifest = new Manifest(new URL(manifestPath).openStream());

                // 读取自定义的 Project-Version 属性
                String version = manifest.getMainAttributes().getValue("Project-Version");
                if (version == null) {
                    // 备选：读取标准的 Implementation-Version
                    version = manifest.getMainAttributes().getValue("Implementation-Version");
                }
                return version != null ? version : " ";
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return " ";
    }

}
