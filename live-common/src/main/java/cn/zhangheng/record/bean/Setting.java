package cn.zhangheng.record.bean;

import cn.hutool.core.util.StrUtil;
import cn.zhangheng.common.jmx.JmxAttribute;
import cn.zhangheng.common.setting.PropertiesConfig;
import cn.zhangheng.common.setting.PropertyValue;
import cn.zhangheng.record.bean.enums.RecordQuality;
import cn.zhangheng.record.bean.enums.RecordType;
import cn.zhangheng.record.bean.enums.RunMode;

import com.zhangheng.file.FileUtil;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * @author: ZhangHeng
 * @email: zhangheng_0805@163.com
 * @date: 2025/06/03 星期二 02:03
 * @version: 1.0
 * @description: 配置类
 */
@Data
@Slf4j
@PropertiesConfig(path = Constant.Setting_Name)
public class Setting {

    private Setting() {
    }

    /**
     * 程序运行模式
     */
    @PropertyValue(value = "server.runMode", required = true)
    private RunMode runMode = RunMode.FILE;
    /**
     * 默认监听平台服务端口
     */
    @JmxAttribute(desc = "监听平台服务端口")
    @PropertyValue(value = "server.monitor.port", regex = "^(6553[0-5]|655[0-2][0-9]|65[0-4][0-9]{2}|6[0-4][0-9]{3}|[1-5][0-9]{4}|[1-9][0-9]{0,3})$", regexMessage = "端口号范围1-65535")
    private int monitorServerPort = 8005;

    /**
     * 是否单实例运行：true 时同一目录只允许一个实例，重复启动会提示并退出；false 允许同时开多个
     */
    @JmxAttribute(desc = "单实例运行")
    @PropertyValue(value = "app.singleInstance",allowEmpty = false)
    private boolean singleInstance = true;

    /**
     * api接口会话有效期
     */
    @PropertyValue(value = "server.api.expireSec",allowEmpty = false)
    private long apiExpireSec = Constant.apiExpireSec;

    /**
     * 是否允许公开获取普通令牌（action/token）
     * 关闭后普通接口也必须先用操作秘钥换秘钥令牌才能访问
     */
    @JmxAttribute(desc = "允许公开获取普通令牌")
    @PropertyValue(value = "server.auth.publicTokenEnabled",allowEmpty = false)
    private boolean publicTokenEnabled = true;

    /**
     * 普通令牌有效期（秒），默认 30 分钟
     * 普通令牌由公开接口签发，只覆盖只读接口，短有效期可降低泄露风险
     */
    @JmxAttribute(desc = "普通令牌有效期（秒）")
    @PropertyValue(value = "server.auth.publicTokenExpireSec",allowEmpty = false)
    private long publicTokenExpireSec = Constant.publicTokenExpireSec;

    /**
     * 是否允许「明文操作秘钥」校验（action/auth?actionKey=xxx）
     * 默认开启：兼容老页面、老脚本和第三方调用方，明文与挑战-响应两条路并存；
     * 新前端始终走挑战-响应（nonce + HMAC proof），秘钥不上传。
     * 确认没有老客户端后再设为 false，明文秘钥就不会再进 URL、历史、Referer 和代理日志。
     */
    @JmxAttribute(desc = "允许明文秘钥校验（兼容老客户端）")
    @PropertyValue("server.auth.allowLegacyActionKey")
    private boolean allowLegacyActionKey = true;

    /**
     * 普通令牌签发接口的限流阈值（每个来源 IP 每分钟允许次数，0 表示不限制）
     */
    @JmxAttribute(desc = "普通令牌签发每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.publicTokenPerMinute")
    private int publicTokenPerMinute = 30;

    /**
     * 秘钥令牌签发接口的限流阈值（每个来源 IP 每分钟允许次数，0 表示不限制）
     * 虽然拿令牌要先过操作秘钥，但签发会往令牌注册表里写记录，
     * 定期签发一下就够用，没必要无限刷
     */
    @JmxAttribute(desc = "秘钥令牌签发每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.secretTokenPerMinute")
    private int secretTokenPerMinute = 10;

    /**
     * 抖音作品解析接口的限流阈值（每个来源 IP 每分钟允许的调用次数）
     * 该接口对外公开且会占用本机浏览器解析资源，0 表示不限制
     */
    @JmxAttribute(desc = "作品解析每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.parsePerMinute")
    private int parsePerMinute = 3;

    /**
     * 直播间链接解析接口（action/parseDouYinLink）的限流阈值
     * 每个来源 IP 每分钟允许调用次数，0 表示不限制
     */
    @JmxAttribute(desc = "直播间链接解析每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.parseLinkPerMinute")
    private int parseLinkPerMinute = 10;
    /**
     * 微信客户端通用对象
     * 仅用于直播开始/结束通知，录制故障等告警不会发到这里
     */
    @PropertyValue("notice.weChat.target")
    private String weChatTarget;
    /**
     * 微信搜索结果里需要跳过的非联系人条目数。
     * 微信搜索面板第一项是「搜一搜」，默认 1 表示按一次下方向键跳到第一个联系人；
     * 不同微信版本条目数可能不同，可在此微调。
     */
    @PropertyValue(value = "notice.weChat.searchSkip", regex = "^[0-9]$", regexMessage = "只能是 0-9 的整数")
    private int weChatSearchSkip = 1;
    /**
     * 息知通知地址
     * 仅用于直播开始/结束通知（房间设置里可单独覆盖），录制故障等告警不会发到这里
     * 详情查看：https://xz.qqoq.net/
     */
    @PropertyValue("notice.xiZhi.url")
    @JmxAttribute(desc = "息知通知地址")
    private String xiZhiUrl;
    /**
     * 是否转换录制的视频
     */
    @JmxAttribute(desc = "是否转换录制的视频")
    @PropertyValue("record.FlvToMp4")
    private boolean convertFlvToMp4;
    /**
     * 录制类型：
     * 0-使用java编写的录制，
     * 1-使用ffmpeg工具录制
     */
    @PropertyValue(value = "record.type", required = true)
    private RecordType recordType;
    /**
     * ffmpeg工具的路径
     */
    @PropertyValue(value = "record.ffmpegPath",allowEmpty = false)
    private String ffmpegPath = Constant.FFmpegExePath;
    /**
     * 录制画质：最高 / 中等 / 最低。
     * 直播间文件里的 setting.recordQuality 优先；没写时沿用这里的全局默认。
     */
    @JmxAttribute(desc = "录制画质")
    @PropertyValue(value = "record.quality", regex = "^(HIGH|MIDDLE|LOW)$",
            regexMessage = "只能是：HIGH（最高）/ MIDDLE（中等）/ LOW（最低）")
    private RecordQuality recordQuality = RecordQuality.HIGH;
    /**
     * 激活凭证文件的路径
     */
    @PropertyValue(value = "activation.filePath", required = true)
    private String activateVoucherPath = Constant.ActivateVoucherFilePath;
    /**
     * 首次使用试用天数：没有激活文件时可用，小于等于 0 表示不开放试用
     */
    @JmxAttribute(desc = "首次使用试用天数（没有激活文件时生效）")
    @PropertyValue("activation.trialDays")
    private int trialDays = Constant.TrialDays;
    /**
     * 是否循环监听直播（直播结束后，重新监听）
     */
    @JmxAttribute(desc = "是否循环监听直播（直播结束后，重新监听）")
    @PropertyValue("record.isLoop")
    private boolean isLoop;
    /**
     * 是否开启弹幕记录
     */
    @JmxAttribute(desc = "是否开启弹幕记录")
    @PropertyValue("record.openSubtitle")
    private boolean openSubtitle;

    /**
     * 录制文件存储目录（录制视频、监听日志都放在这里）。
     * 默认「【星曦向荣】直播监听工具」；相对路径基于程序目录，也可填绝对路径（如 D:/直播录屏）。
     * 修改后新录制的文件写到新目录，已有录制文件不会被迁移。
     */
    @JmxAttribute(desc = "录制文件存储目录")
    @PropertyValue(value = "record.saveDir", allowEmpty = false)
    private String recordSaveDir = Constant.Application;

    /**
     * 是否隐藏监听浏览器，默认隐藏
     */
    @PropertyValue("monitor.browser.headless")
    private volatile Boolean browserHeadless;

    /**
     * 浏览器每日低峰重启：关闭所有 BrowserContext 并重启 Chromium，
     * 避免长时间运行后上下文、临时文件和页面状态累积。
     */
    @JmxAttribute(desc = "浏览器每日低峰重启")
    @PropertyValue(value = "monitor.browser.dailyRestartEnabled",allowEmpty = false)
    private boolean browserDailyRestartEnabled = true;

    /**
     * 浏览器每日低峰重启时间，格式 HH:mm（24 小时制），默认凌晨 04:00。
     */
    @JmxAttribute(desc = "浏览器每日低峰重启时间(HH:mm)")
    @PropertyValue(value = "monitor.browser.dailyRestartTime",
            regex = "^([01]?[0-9]|2[0-3]):[0-5][0-9]$", regexMessage = "格式必须为 HH:mm，例如 04:00")
    private String browserDailyRestartTime = "04:00";

    /**
     * 浏览器每日低峰重启的 Cron 表达式（Quartz 风格，6 或 7 段）。
     * 配置后优先于 dailyRestartTime；例如 {@code 0 0 4 * * ?} 表示每天 04:00:00。
     * 不配置时按 dailyRestartTime 生成每天一次的表达式。
     */
    @JmxAttribute(desc = "浏览器每日低峰重启Cron表达式")
    @PropertyValue("monitor.browser.dailyRestartCron")
    private String browserDailyRestartCron;

    /**
     * cpolar工具每日更新Git的 Cron 表达式（Quartz 风格，6 或 7 段）。
     * 未配置 或 cpolar未运行 则不生效
     */
    @JmxAttribute(desc = "浏览器每日低峰重启Cron表达式")
    @PropertyValue("monitor.cpolar.updateGitCron")
    private String  cpolarUpdateGitCron;

    /**
     * 监听间隔延时（秒）
     */
    @JmxAttribute(desc = "监听间隔延时（秒）")
    @PropertyValue(value = "monitor.delayIntervalSec", regex = "^([1-9][0-9]+)$", regexMessage = "必须大于等于10")
    private int delayIntervalSec = Constant.minDelayIntervalSec;

    /**
     * 最大监听线程数
     */
    @PropertyValue(value = "monitor.maxMonitorThreads", regex = "^(100|[1-9][0-9]?)$", regexMessage = "必须大于1，小于等于100")
    private int maxMonitorThreads = Constant.maxMonitorThreads;

    /**
     * 直播开始时触发的快捷键
     */
    @PropertyValue("living.start.shortcut")
    private String livingStartShortcut;
    /**
     * 直播结束时触发的快捷键
     */
    @PropertyValue("living.end.shortcut")
    private String livingEndShortcut;

    /**
     * B站的Cookie
     */
    @PropertyValue("Cookie.Bilibili")
//    @ToString.Exclude
    private String cookieBili;


    /**
     * 解析 Cookie 配置：{@code file:} 引用读文件，其余按 Cookie 正文处理。
     * <p>
     * 文件被删/改名/读不了时返回 null（当成「没配置」），由各平台回落到游客 Cookie；
     * 这里绝不能抛异常——调用点在房间初始化与请求头组装里，抛出去会让整个房间停摆。
     */
    public static String parseCookie(String cookie) {
        if (StrUtil.isBlank(cookie)) {
            return null;
        }
        if (!cookie.startsWith("file:")) {
            return cookie;
        }
        String path = cookie.substring("file:".length()).trim();
        if (path.isEmpty()) {
            return null;
        }
        File file = new File(path);
        if (!file.isFile()) {
            log.warn("Cookie 文件不存在，按未配置处理：{}", path);
            return null;
        }
        try {
            String text = FileUtil.readString(file, StandardCharsets.UTF_8);
            return StrUtil.isBlank(text) ? null : text.trim();
        } catch (Exception e) {
            log.warn("读取 Cookie 文件失败，按未配置处理：{}（{}）", path, e.getMessage());
            return null;
        }
    }

    /**
     * 房间级 Cookie 的哨兵值：表示这个房间<b>不使用任何账号 Cookie</b>，按游客身份请求。
     * <p>
     * 不能直接用空串表示——空串的语义是「沿用全局/平台默认 Cookie」，两者必须区分开。
     * Cookie 串里一定带 {@code =}，所以 {@code guest} 不会和真实 Cookie 撞车。
     * 由 {@link RoomSetting#from(Setting, Room.Platform)} 翻译成 {@code guestOnly}，
     * 不会真的当作 Cookie 发出去。
     */
    public static final String COOKIE_GUEST = "guest";

    /** 判断房间 Cookie 配置是不是「仅游客」哨兵值 */
    public static boolean isGuestCookie(String cookie) {
        return cookie != null && COOKIE_GUEST.equalsIgnoreCase(cookie.trim());
    }


    /**
     * 抖音的Cookie
     */
    @PropertyValue("Cookie.DouYin")
//    @ToString.Exclude
    private String cookieDouYin;


    /**
     * 快手的Cookie
     */
    @PropertyValue("Cookie.KuaiShou")
//    @ToString.Exclude
    private String cookieKuaiShou;

    /**
     * B站 Cookie：配置里不写就用「获取B站登录信息.bat」生成的默认文件（文件存在才生效），
     * 这样登录脚本跑完无需再改 xxxr.setting
     */
    public String getCookieBili() {
        return StrUtil.isNotBlank(cookieBili) ? cookieBili : defaultCookieFile(Constant.DefaultBiliCookieFile);
    }

    /**
     * 抖音 Cookie：配置里不写就用「获取抖音登录信息.bat」生成的默认文件（文件存在才生效）
     */
    public String getCookieDouYin() {
        return StrUtil.isNotBlank(cookieDouYin) ? cookieDouYin : defaultCookieFile(Constant.DefaultDouYinCookieFile);
    }

    /** 默认 Cookie 文件存在时返回 file: 前缀写法，交给 {@link #parseCookie(String)} 读取 */
    private static String defaultCookieFile(String path) {
        return new File(path).isFile() ? "file:" + path : null;
    }

    /**
     * 抖音游客身份（游客上下文）复用上限：同一个游客脸用满这么多次页面抓取后换一张新的。
     * 游客请求量太集中在同一张脸上容易被风控，轮换能摊薄单张脸的请求密度；0 表示不轮换。
     */
    @JmxAttribute(desc = "抖音游客身份复用上限（次）")
    @PropertyValue(value = "monitor.douyin.guestRotateTimes", regex = "^(0|[1-9][0-9]{0,3})$", regexMessage = "必须为0~9999的整数")
    private int douyinGuestRotateTimes = 30;

    // ---------------------------------------------------------------- 场次与指标存储

    /**
     * 是否把每场直播的开播时间、在线人数曲线、录制产物写入本地 SQLite。
     * 关闭后历史页为空，录制与监听行为不受影响
     */
    @JmxAttribute(desc = "开启场次与指标存储")
    @PropertyValue(value = "storage.enabled",allowEmpty = false)
    private boolean storageEnabled = true;

    /**
     * SQLite 数据库文件路径，相对路径按程序工作目录解析
     */
    @JmxAttribute(desc = "场次存储数据库路径")
    @PropertyValue(value = "storage.path",allowEmpty = false)
    private String storagePath = "data/live-storage.db";

    /**
     * 指标采样最小间隔（秒）。监听周期可能短至 10 秒，这里节流避免把库写爆
     */
    @JmxAttribute(desc = "指标采样间隔（秒）")
    @PropertyValue(value = "storage.sampleIntervalSec",allowEmpty = false)
    private int storageSampleIntervalSec = 30;

    /**
     * 采样点保留天数（场次与录制记录长期保留），0 或负数表示永久保留
     */
    @JmxAttribute(desc = "指标保留天数（0为永久）")
    @PropertyValue("storage.retentionDays")
    private int storageRetentionDays = 180;

    // ---------------------------------------------------------------- 告警推送（多渠道）

    /**
     * 告警总开关：关闭后只写本地日志与托盘提示，不再往任何外部渠道推送
     */
    @JmxAttribute(desc = "开启告警推送")
    @PropertyValue("notice.enabled")
    private boolean noticeEnabled = true;

    /**
     * 最低推送级别：INFO / WARN / ERROR。
     * 开播、下播属于 INFO，默认 INFO 才能保持原来的开播提醒；只想收故障时改成 WARN
     */
    @JmxAttribute(desc = "告警最低推送级别(INFO/WARN/ERROR)")
    @PropertyValue(value = "notice.minLevel", regex = "^(INFO|WARN|ERROR)$", regexMessage = "只能是 INFO / WARN / ERROR")
    private String noticeMinLevel = "INFO";

    /**
     * 同一条告警（同房间同类型）的冷却秒数，避免录制反复异常时刷屏
     */
    @JmxAttribute(desc = "同一告警冷却秒数")
    @PropertyValue(value = "notice.cooldownSec", regex = "^\\d+$", regexMessage = "必须是不小于0的整数")
    private int noticeCooldownSec = 600;

    /**
     * 单个进程每天最多推送多少条，0 表示不限制
     */
    @JmxAttribute(desc = "告警每日上限（0为不限）")
    @PropertyValue(value = "notice.dailyLimit", regex = "^\\d+$", regexMessage = "必须是不小于0的整数")
    private int noticeDailyLimit = 200;

    /**
     * 只在指定渠道推送，逗号分隔：xizhi,wecom,dingtalk,feishu,webhook,bark,mail,wechat。
     * 留空表示「配了哪个地址就推哪个」
     */
    @JmxAttribute(desc = "告警渠道白名单（逗号分隔，空=按配置自动）")
    @PropertyValue("notice.channels")
    private String noticeChannels;

    /**
     * 各渠道接收的通知类型：system=系统通知，monitor=监听通知，live=直播通知。
     * 支持逗号分隔多选；留空使用默认值。
     * 默认：息知、微信客户端只收 live，其余渠道 system,monitor,live 全收。
     */
    @PropertyValue(value = "notice.xiZhi.types",allowEmpty = false)
    private String xizhiNoticeTypes = "live";

    @PropertyValue(value = "notice.weChat.types",allowEmpty = false)
    private String wechatNoticeTypes = "live";

    @PropertyValue(value = "notice.wecom.types",allowEmpty = false)
    private String wecomNoticeTypes = "system,monitor,live";

    @PropertyValue(value = "notice.dingtalk.types",allowEmpty = false)
    private String dingtalkNoticeTypes = "system,monitor,live";

    @PropertyValue(value = "notice.feishu.types",allowEmpty = false)
    private String feishuNoticeTypes = "system,monitor,live";

    @PropertyValue(value = "notice.webhook.types",allowEmpty = false)
    private String webhookNoticeTypes = "system,monitor,live";

    @PropertyValue(value = "notice.bark.types",allowEmpty = false)
    private String barkNoticeTypes = "system,monitor,live";

    @PropertyValue(value = "notice.mail.types",allowEmpty = false)
    private String mailNoticeTypes = "system,monitor,live";

    /**
     * 钉钉群机器人 Webhook；配置即启用
     */
    @JmxAttribute(desc = "钉钉机器人 Webhook")
    @PropertyValue("notice.dingtalk.webhook")
    private String dingtalkWebhook;

    /**
     * 钉钉机器人「加签」密钥（安全设置里选加签时填写，选自定义关键词则留空）
     */
    @PropertyValue("notice.dingtalk.secret")
    private String dingtalkSecret;

    /**
     * 企业微信群机器人 Webhook
     */
    @JmxAttribute(desc = "企业微信机器人 Webhook")
    @PropertyValue("notice.wecom.webhook")
    private String wecomWebhook;

    /**
     * 飞书群机器人 Webhook
     */
    @JmxAttribute(desc = "飞书机器人 Webhook")
    @PropertyValue("notice.feishu.webhook")
    private String feishuWebhook;

    /**
     * Bark 推送地址，形如 https://api.day.app/你的Key
     */
    @JmxAttribute(desc = "Bark 推送地址")
    @PropertyValue("notice.bark.url")
    private String barkUrl;

    /**
     * 通用 Webhook：POST JSON {title, content, level, category, source, ts}，可对接自建服务
     */
    @JmxAttribute(desc = "通用告警 Webhook")
    @PropertyValue("notice.webhook.url")
    private String webhookUrl;

    /**
     * 通用 Webhook 的鉴权令牌，非空时带 Authorization: Bearer <token>
     */
    @PropertyValue("notice.webhook.token")
    private String webhookToken;

    @JmxAttribute(desc = "告警邮件 SMTP 服务器")
    @PropertyValue(value = "notice.mail.host")
    private String mailHost;

    @JmxAttribute(desc = "告警邮件 SMTP 端口")
    @PropertyValue(value = "notice.mail.port",allowEmpty = false)
    private int mailPort = 465;

    /**
     * SMTP 是否使用 SSL（465 端口一般开，587 端口一般用 STARTTLS 关掉此项）
     */
    @PropertyValue(value = "notice.mail.ssl",allowEmpty = false)
    private boolean mailSsl = true;

    @PropertyValue(value = "notice.mail.username",allowEmpty = false)
    private String mailUsername;

    @PropertyValue(value = "notice.mail.password",allowEmpty = false)
    private String mailPassword;

    /**
     * 发件人，留空时用 username
     */
    @PropertyValue(value = "notice.mail.from",allowEmpty = false)
    private String mailFrom;

    /**
     * 收件人，多个用逗号分隔
     */
    @JmxAttribute(desc = "告警邮件收件人（逗号分隔）")
    @PropertyValue(value = "notice.mail.to")
    private String mailTo;

    // ---------------------------------------------------------------- 录制健康检查

    /**
     * 录制健康检查总开关
     */
    @JmxAttribute(desc = "开启录制健康检查")
    @PropertyValue("record.health.enabled")
    private boolean recordHealthEnabled = true;

    /**
     * 检查周期（秒）
     */
    @JmxAttribute(desc = "录制健康检查周期（秒）")
    @PropertyValue(value = "record.health.intervalSec", regex = "^([1-9][0-9]{0,3})$", regexMessage = "必须是 1-9999 的整数")
    private int recordHealthIntervalSec = 60;

    /**
     * 开播后录制器迟迟没建起来的判定时长（秒）
     */
    @JmxAttribute(desc = "录制启动超时（秒）")
    @PropertyValue(value = "record.health.startupTimeoutSec",allowEmpty = false)
    private int recordHealthStartupTimeoutSec = 180;

    /**
     * 录制体积在这段时间内没有增长，判定为停滞（秒）
     */
    @JmxAttribute(desc = "录制停滞判定窗口（秒）")
    @PropertyValue(value = "record.health.stallWindowSec",allowEmpty = false)
    private int recordHealthStallWindowSec = 180;

    /**
     * 判定增长的最小字节数：小于该增量视为没在写盘
     */
    @PropertyValue(value = "record.health.stallMinBytes",allowEmpty = false)
    private long recordHealthStallMinBytes = 65536L;

    /**
     * 停滞时是否自动重启录制（先停再走原来的启动流程，保持画质与文件命名逻辑不变）
     */
    @JmxAttribute(desc = "录制停滞时自动重启")
    @PropertyValue(value = "record.health.autoRestart",allowEmpty = false)
    private boolean recordHealthAutoRestart = true;

    /**
     * 录制目录剩余空间低于该值（GB）时告警，低于 1GB 升级为 ERROR
     */
    @JmxAttribute(desc = "录制盘剩余空间告警阈值（GB）")
    @PropertyValue(value = "record.health.diskFreeGb",allowEmpty = false)
    private int recordHealthDiskFreeGb = 5;

    /**
     * 一段时间内录制异常次数达到该值，判定为异常循环
     */
    @JmxAttribute(desc = "录制异常次数阈值")
    @PropertyValue(value = "record.health.errorLimit",allowEmpty = false)
    private int recordHealthErrorLimit = 3;

    /**
     * 统计录制异常次数的时间窗口（秒）
     */
    @PropertyValue(value = "record.health.errorWindowSec",allowEmpty = false)
    private int recordHealthErrorWindowSec = 600;

    // ---------------------------------------------------------------- 弹幕连接健康检查

    /**
     * 弹幕连接健康检查总开关
     */
    @JmxAttribute(desc = "开启弹幕连接健康检查")
    @PropertyValue("danmaku.health.enabled")
    private boolean danmakuHealthEnabled = true;

    /**
     * 检查周期（秒）
     */
    @JmxAttribute(desc = "弹幕健康检查周期（秒）")
    @PropertyValue(value = "danmaku.health.intervalSec", regex = "^([1-9][0-9]{0,3})$", regexMessage = "必须是 1-9999 的整数")
    private int danmakuHealthIntervalSec = 60;

    /**
     * 开播并开启弹幕后，超过该时长仍未连上判定为连接异常（秒）
     */
    @JmxAttribute(desc = "弹幕连接超时（秒）")
    @PropertyValue(value = "danmaku.health.startupTimeoutSec",allowEmpty = false)
    private int danmakuHealthStartupTimeoutSec = 120;

    /**
     * 已连接但在这段时间内没有任何数据（含心跳回复），判定为连接假死（秒）
     */
    @JmxAttribute(desc = "弹幕无数据判定窗口（秒）")
    @PropertyValue(value = "danmaku.health.stallWindowSec",allowEmpty = false)
    private int danmakuHealthStallWindowSec = 600;

    /**
     * 连接异常/假死时是否自动重连（B站、抖音重建 WebSocket，快手重新拉起轮询）
     */
    @JmxAttribute(desc = "弹幕异常时自动重连")
    @PropertyValue(value = "danmaku.health.autoReconnect",allowEmpty = false)
    private boolean danmakuHealthAutoReconnect = true;

    // ---------------------------------------------------------------- 监听刷新健康检查

    /**
     * 监听刷新健康检查总开关
     */
    @JmxAttribute(desc = "开启监听刷新健康检查")
    @PropertyValue("refresh.health.enabled")
    private boolean refreshHealthEnabled = true;

    /**
     * 检查周期（秒）
     */
    @JmxAttribute(desc = "监听刷新健康检查周期（秒）")
    @PropertyValue(value = "refresh.health.intervalSec", regex = "^([1-9][0-9]{0,3})$", regexMessage = "必须是 1-9999 的整数")
    private int refreshHealthIntervalSec = 60;

    /**
     * 连续刷新失败达到该次数即告警
     */
    @JmxAttribute(desc = "监听刷新连续失败阈值")
    @PropertyValue(value = "refresh.health.failureLimit",allowEmpty = false)
    private int refreshHealthFailureLimit = 3;

    /**
     * 超过该时长没有一次刷新成功即告警（秒），兜底「偶尔成功一次、实际上一直坏着」
     */
    @JmxAttribute(desc = "监听刷新超时（秒）")
    @PropertyValue(value = "refresh.health.stallTimeoutSec",allowEmpty = false)
    private int refreshHealthStallTimeoutSec = 180;

    // ---------------------------------------------------------------- 带宽测速 / 画质推荐

    /**
     * 带宽测速源：逗号（或换行）分隔的静态大文件地址，留空使用内置镜像。
     * 必须是能直接下载的 http(s) 文件（支持 Range 更好），不能填直播流地址——
     * 直播流按码率匀速输出，测出来的只是直播码率，不是带宽上限。
     */
    @PropertyValue("server.speedTest.urls")
    private String speedTestUrls;

    /**
     * 测速并发连接数：单条连接受 TCP 窗口与单机限速影响，多连接汇总才接近真实下行上限，1-8
     */
    @JmxAttribute(desc = "带宽测速并发连接数")
    @PropertyValue(value = "server.speedTest.threads", regex = "^[1-8]$", regexMessage = "只能是 1-8 的整数")
    private int speedTestThreads = 4;

    /**
     * 单条连接最多下载的数据量（字节），默认 10MB。
     * 总流量约等于「连接数 × 该值」，数值越大越准，但也越耗时、越占带宽。
     */
    @JmxAttribute(desc = "带宽测速单连接下载量（字节）")
    @PropertyValue(value = "server.speedTest.bytes", regex = "^\\d+$", regexMessage = "必须是不小于0的整数")
    private long speedTestBytes = 10_000_000L;

    /**
     * 单次测速的总超时（秒），到点即用已下载的数据估算速度
     */
    @JmxAttribute(desc = "带宽测速超时（秒）")
    @PropertyValue(value = "server.speedTest.timeoutSec", regex = "^([1-9][0-9]{0,2})$", regexMessage = "必须是 1-999 的整数")
    private int speedTestTimeoutSec = 20;

    /**
     * 最高画质单路直播流需要的下行带宽（Mbps）：每路可用带宽达到它才推荐最高画质
     */
    @JmxAttribute(desc = "最高画质单路需要带宽（Mbps）")
    @PropertyValue(value = "server.speedTest.highMbps", regex = "^\\d+$", regexMessage = "必须是不小于0的整数")
    private int speedTestHighMbps = 8;

    /**
     * 中等画质单路直播流需要的下行带宽（Mbps）：低于它只能推荐最低画质
     */
    @JmxAttribute(desc = "中等画质单路需要带宽（Mbps）")
    @PropertyValue(value = "server.speedTest.middleMbps", regex = "^\\d+$", regexMessage = "必须是不小于0的整数")
    private int speedTestMiddleMbps = 4;

    /**
     * 测速接口每个来源 IP 每分钟允许次数，0 表示不限制
     */
    @JmxAttribute(desc = "带宽测速每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.speedTestPerMinute")
    private int speedTestPerMinute = 6;

    /**
     * 埋点上报接口（公开、只写日志）每个来源 IP 每分钟允许次数，0 表示不限制。
     * <p>
     * 正常访客一次页面加载只上报一条，远低于该阈值；不限制则任意脚本都能无限灌注，
     * 把真实的访问数据挤出日志（单文件 10MB 滚动），报表统计随之失真。
     */
    @JmxAttribute(desc = "埋点上报每IP每分钟次数（0为不限）")
    @PropertyValue("server.api.clientInfoPerMinute")
    private int clientInfoPerMinute = 60;

    /**
     * 单条埋点请求体允许的最大字节数，超过直接丢弃（不解析、不落日志）。
     * <p>
     * 正常埋点约 1-2KB，超限基本是恶意灌注；有了它，单个请求也不可能把内存吃掉。
     */
    @JmxAttribute(desc = "埋点请求体字节上限")
    @PropertyValue(value = "server.api.clientInfoMaxBytes", regex = "^([1-9][0-9]{2,6})$", regexMessage = "必须是 100-9999999 的整数")
    private int clientInfoMaxBytes = 16384;

}
