# 【星曦向荣】直播监听工具使用说明

> 面向使用者的操作手册：环境准备、监听文件写法、启动命令、托盘与界面操作。开发/架构细节见 [README.md](README.md)。

## 环境依赖

- **JDK 版本**：JDK 1.8 或更高
- **操作系统**：Java 跨平台语言，理论上支持 Windows / macOS / Linux，目前只验证了 Windows
- **运行目录必须包含**：
    - 配置文件 [xxxr.setting](xxxr.setting)
    - 激活凭证文件 [xxxr-activation.lic](xxxr-activation.lic)（可选，与设备绑定，联系作者获取；没有时进入首次试用期，默认 7 天）
    - ffmpeg 工具（可选，FFmpeg 录制与转 MP4 时需要），下载后把路径配到 `record.ffmpegPath`

## 启动准备

### 运行目录

![运行目录](image/Snipaste_2026-01-05_16-16-38.png)

### 环境依赖目录

![环境依赖目录](image/Snipaste_2026-01-05_16-23-55.png)

### 直播监听文件

创建一个 `room` 目录专门存放直播监听文件，一个直播间对应一个 `.room.json` 文件，程序启动后自动读取目录内全部文件。

![直播监听文件](image/Snipaste_2026-01-05_17-33-50.png)

参考示例：

```json
{
  "id": "172730382391",
  "name": "麦小鼠大王",
  "platform": "DouYin",
  "isAutoRecord": true,
  "isEnable": true,
  "setting": {
    "delayIntervalSec": 30,
    "isLoop": true,
    "openSubtitle": true,
    "convertFlvToMp4": true
  },
  "savePath": ""
}
```

**字段说明**

| 字段                         |  必填  | 说明                                       |
| -------------------------- | :--: | ---------------------------------------- |
| `id`                       |  ✅   | 直播间 ID，为空会报「直播ID不能为空」并跳过该文件              |
| `platform`                 |  ✅   | 平台枚举：`DouYin` 抖音 / `Bili` B站 / `KuaiShou` 快手 |
| `setting`                  |  ✅   | 配置对象，缺失会导致该文件运行异常被跳过                     |
| `name`                     |  —   | 昵称，程序停止监听时自动回写为实际昵称，可留空                  |
| `isAutoRecord`             |  —   | 是否开播自动录制，默认 `false`                      |
| `isEnable`                 |  —   | 是否启用，默认 `true`，置 `false` 可临时停用该房间        |
| `setting.delayIntervalSec` |  —   | 该房间轮询间隔（秒），不填沿用全局配置                      |
| `setting.isLoop`           |  —   | 该房间下播后是否重新监听，不填沿用全局                      |
| `setting.openSubtitle`     |  —   | 该房间是否记录弹幕（目前仅抖音），不填沿用全局                  |
| `setting.convertFlvToMp4`  |  —   | 该房间录制是否转 MP4，不填沿用全局                      |
| `setting.cookie`           |  —   | 该房间单独使用的 Cookie，会按 `platform` 自动写入对应平台   |
| `setting.xiZhiUrl`         |  —   | 该房间单独的息知推送地址，默认只推直播通知；故障类是否也推由全局 `notice.xiZhi.types` 决定 |
| `savePath`                 |  —   | 录制目录，程序停止时按昵称重命名并回写，一般无需手改               |

> `setting` 内的四个开关/数值字段不写就沿用 `xxxr.setting` 的全局值；只有显式写 `0` / `false` 才会覆盖（例如 `"delayIntervalSec": 0` 会造成极高频轮询，切勿这样填）。

## 配置文件说明

`xxxr.setting` 为 `key=value` 结构，`#` 为注释，支持 `\uXXXX` 转义，**修改后需重启程序生效**。

**必填三项**（缺失会导致启动校验失败）

| 配置                    | 示例                    | 说明                                       |
| --------------------- | --------------------- | ---------------------------------------- |
| `server.runMode`      | `FILE`                | 运行模式：`COMMAND` 命令行单房间 / `FILE` 读取监听文件（多房间） |
| `record.type`         | `FFMPEG`              | 录制类型，枚举 `JAVA`（原生）/ `FFMPEG`（外部工具），大写    |
| `activation.filePath` | `xxxr-activation.lic` | 激活凭证路径                                   |

> `activation.trialDays`：首次使用试用天数，默认 `7`；激活文件缺失时生效，`0` 或负数表示不开放试用。激活文件存在但过期/损坏时不会退回试用。
>
> 试用提醒：剩 3 天以内文案升级并每小时自检一次、每天最多提醒一次；到期当天提醒"重启后无法启动"，但不打断已在运行的监听；到期后不能再新增监听、重启监听或手动开启录制（开播自动录制照常）。自检间隔可用 `-Dxxxr.trial.checkIntervalMs=毫秒` 覆盖。

**常用项**

| 配置                                       | 默认               | 说明                             |
| ---------------------------------------- | ---------------- | ------------------------------ |
| `server.monitor.port`                    | 8005             | 可视化界面端口，占用时自动累加                |
| `record.isLoop`                          | true             | 下播后是否重新监听                      |
| `record.openSubtitle`                    | true             | 是否记录弹幕（仅抖音）                    |
| `record.FlvToMp4`                        | true             | 录制结束是否转 MP4                    |
| `record.ffmpegPath`                      | `bin/ffmpeg.exe` | FFmpeg 路径                      |
| `monitor.delayIntervalSec`               | 20               | 轮询间隔（秒），须 ≥10                  |
| `notice.xiZhi.url`                       | 空                | 息知推送地址，多个用逗号分隔；默认只收直播通知，类型可用 `notice.xiZhi.types` 调整 |
| `notice.weChat.target`                   | 空                | PC 微信发送对象，建议填唯一备注名或微信号；默认只收直播通知，类型可用 `notice.weChat.types` 调整 |
| `notice.<channel>.types`                 | 见说明             | 每个渠道接收的通知类型：`system` 系统通知、`monitor` 监听通知、`live` 直播通知，逗号分隔。默认息知/微信=`live`，其他渠道=`system,monitor,live` |
| `notice.weChat.searchSkip`               | 1                | 微信搜索时跳过「搜一搜」等条目的次数（0-5），落错联系人时微调 |
| `notice.enabled` / `notice.minLevel`     | true / INFO      | 告警总开关与最低级别（INFO/WARN/ERROR）             |
| `notice.cooldownSec` / `notice.dailyLimit` | 600 / 200      | 同类告警冷却秒数 / 每天最多推送条数（0=不限）           |
| `notice.dingtalk.webhook` / `notice.feishu.webhook` / `notice.wecom.webhook` | 空 | 钉钉、飞书、企业微信群机器人地址，配置即启用 |
| `notice.bark.url` / `notice.webhook.url` | 空                | Bark 地址 / 通用 Webhook（POST JSON）             |
| `notice.mail.host` / `notice.mail.to`    | 空                | 告警邮件 SMTP 与收件人，QQ 邮箱密码填授权码            |
| `storage.enabled` / `storage.path`       | true / `data/live-storage.db` | 是否记录场次历史及 SQLite 路径             |
| `record.health.enabled` / `record.health.intervalSec` | true / 60 | 录制健康检查开关与检查周期（秒）                |
| `danmaku.health.enabled` / `danmaku.health.intervalSec` | true / 60 | 弹幕连接健康检查开关与检查周期（秒）              |
| `refresh.health.enabled` / `refresh.health.intervalSec` | true / 60 | 监听刷新健康检查开关与检查周期（秒）              |
| `Cookie.Bilibili` / `Cookie.DouYin` / `Cookie.KuaiShou` | 空                | 平台 Cookie，支持 `file:xxx.txt` 引用 |

完整配置项、进阶项与房间级覆盖规则见 [README 配置说明](README.md#配置说明)。

## 运行启动

- 启动命令

  ```bash
  java -cp live-monitor-record-x.x.jar cn.zhangheng.lmr.FileModeMain [监听文件目录]
  ```

- 示例

  ```bash
  java -cp live-monitor-record-3.7.1.jar cn.zhangheng.lmr.FileModeMain ./room
  ```

- Windows 后台启动（无命令窗口）

  ```bash
  start "middle" javaw -cp live-monitor-record-3.7.1.jar cn.zhangheng.lmr.FileModeMain ./room
  ```

  ![Windows启动脚本命令](image/Snipaste_2026-01-05_17-46-59.png)

- Windows 启动脚本（个人使用的完整命令）

  ```bash
  start "live-monitor-record" javaw -Xms256m -Xmx512m -Dsun.java2d.d3d=false -Dsun.java2d.noddraw=true -Dsun.awt.disablegrab=true -Dsun.awt.noerasebackground=true -Dsun.awt.enableExtraMouseInfo=false -Djava.awt.suppressSwingDropSupport=true -Dfile.encoding=utf-8 -Dcom.sun.management.jmxremote -cp live-monitor-record-3.7.1.jar cn.zhangheng.lmr.FileModeMain ./room
  ```

> `-Dcom.sun.management.jmxremote` 会开启 JMX，可用 JConsole 查看各房间的监听与录制状态。

## 使用说明

- 程序启动成功后，每个直播间都会在系统托盘（任务栏）生成对应图标

  ![程序运行图标](image/Snipaste_2026-01-05_18-15-01.png)

- 每个房间一个托盘图标，菜单顶部标题为「平台名 + 直播间昵称」

- 托盘图标右键菜单

| 菜单项         | 说明                                       |
| ----------- | ---------------------------------------- |
| 监控界面        | 打开直播监听可视化界面（`COMMAND` 单房间模式不显示此项）        |
| 退出监听        | 结束当前房间的监听任务，进程继续常驻（`COMMAND` 模式则直接退出整个进程） |
| 进入直播间       | 用浏览器打开当前直播间页面                            |
| FLV播放器      | 打开 `FLVPlayer.html`：直播中自动带上当前直播源直接看画面，未开播则打开空白播放器（`COMMAND` 模式不显示此项） |
| 抖音作品解析      | 打开抖音作品解析页 `/DouYinVideoPares.html`，粘贴作品链接即可解析下载信息 |
| 开始录制 / 停止录制 | 二者按录制状态**互斥显示**：未录制时显示「开始录制」，录制中显示「停止录制」，点击即时生效 |
| （悬停提示）      | 鼠标停在图标上会显示直播状态统计与录制进度（清晰度、下载大小、耗时）       |

- 托盘图标三态（`live-common/src/main/resources` 下三张图）

| 状态       | 图标                                       | 触发条件                                     |
| -------- | ---------------------------------------- | ---------------------------------------- |
| 未开播 / 待机 | <img src="live-common/src/main/resources/logo.png" width="36" alt="logo"> | 三条海豚环绕的原始 Logo，无角标；直播间未开播，仅等待轮询          |
| 直播中（未录制） | <img src="live-common/src/main/resources/logo-running.png" width="36" alt="logo-running"> | 右下角绿色实心圆角标；已检测到开播，正在监听弹幕/统计              |
| 录制中      | <img src="live-common/src/main/resources/logo-recording.png" width="36" alt="logo-recording"> | 右下角绿环包红心角标；录制结束且仍开播时回到 <img src="live-common/src/main/resources/logo-running.png" width="36" alt="logo-recording"> |

- 左键单击图标：打开该房间的录制保存目录（目录还不存在时打开程序运行目录）

> **停止运行说明：**
>
> 1. **退出整个程序** —— 监控界面右上角的电源按钮（刷新按钮右侧）：点击后先二次确认，再输入**操作秘钥**（即设备标识 ID，与页面其它操作同一套秘钥），校验通过后程序按「停全部监听 → 关浏览器 → 收线程池 → 停 HTTP/cpolar 服务」顺序优雅退出；
> 2. **接口方式退出** —— `action/exit` 是私密接口，先用 `GET action/auth?actionKey=<设备标识 ID>` 换取秘钥令牌，再带 `Authorization: Bearer <令牌>` 调用 `GET/POST action/exit`，适合远程或脚本调用；
> 3. **只停单个房间** —— 托盘菜单「退出监听」，进程继续待命，可随时再新增或恢复监听；
> 4. 使用 FFmpeg 录制时，**优先用界面/接口正常退出**，直接 `taskkill` 结束 JVM 可能残留 `ffmpeg.exe` 子进程。

## 直播监听可视化界面说明

- 界面操作说明

  ![界面操作说明](image/Snipaste_2026-01-05_18-40-23.png)

- 设置操作说明

  ![设置操作说明](image/Snipaste_2026-01-05_19-06-04.png)

- 访问方式：浏览器打开 `http://localhost:8005`（端口被占用时自动向后累加，以启动日志中的实际端口为准），**操作秘钥为设备标识 ID**
- 设备标识 ID 获取：

  ```bash
  java -cp live-monitor-record-3.7.1.jar cn.zhangheng.record.activation.ActivationUtil
  pause
  ```

- **远程访问（页面托管在 GitHub Pages + cpolar 映射后端）**

  - 页面地址：`https://你的用户名.github.io/项目名/?url=https://xxxx.cpolar.cn`（或 `?redirect=配置键`，由 `config.json` 里的 `redirectUrl` 决定后端地址）
  - **陌生人打开页面就能看到实时监视面板**（房间列表、直播/录制状态、观众统计），不会一进来就被要求输秘钥；录制路径、Cookie、通知地址等隐私字段对匿名访问自动隐藏
  - 真正需要秘钥的是**敏感操作**：新增/修改/删除房间、开始或停止监听、关闭浏览器实例、录制文件下载、监听回收站、退出程序——点这些按钮时才会弹「操作验证」，输入秘钥后勾选「记住秘钥」即可；刷新房间属只读操作，普通令牌即可完成
  - 抖音作品解析页（`api/videoParsing`）需要普通令牌，页面会自动获取；同一 IP 每分钟最多 3 次（`server.api.parsePerMinute` 可调，`0` 为不限），超限会提示「解析请求过于频繁，请 N 秒后再试」
  - 接口按三级鉴权：**公开**（页面、`info/*`、埋点）不需要令牌；**普通**（房间列表、刷新、链接解析、抖音作品解析）用 `action/token` 公开签发的普通令牌；**私密**（写操作、录制文件、回收站、埋点日志、退出）必须用 `action/auth?actionKey=<设备标识 ID>` 换取的秘钥令牌
  - 普通令牌有效期 30 分钟（`server.auth.publicTokenExpireSec` 可调），秘钥令牌有效期 2 小时（`server.api.expireSec` 可调），页面都会自动续期
  - 想彻底关闭公开签发（普通接口也必须先换秘钥令牌），在 `xxxr.setting` 里设 `server.auth.publicTokenEnabled=false`
  - 跨站场景靠 `Authorization: Bearer` 令牌鉴权，不依赖 Cookie，因此浏览器拦截第三方 Cookie 也不影响使用
  - 录制文件下载链接会自动带上秘钥令牌的 `token` 参数，可直接右键另存
  - 系统配置面板默认走应用层加密：浏览器生成一次性 AES-256-GCM 密钥，用服务端 RSA-2048 公钥（RSA-OAEP/SHA-256）包装后传输，响应同样加密；需要 HTTPS 或 localhost，普通 HTTP 内网会明确提示后才回退明文接口

## 历史数据与告警

- **打开历史页**：监控面板「其他链接 → 直播历史数据」。上方是场次总数、总时长、录制总量和按天分布，中间是场次明细，底部是告警记录。场次明细支持按直播间 / 房间号 / 标题检索并分页；告警记录也按页展示；顶部汇总和按天分布会跟随平台、房间、关键词和时间范围一起刷新。
- **场次详情**：点任意一行，右侧抽屉显示开播 / 下播、峰值在线、累计观看、录制文件、在线人数曲线和观众留存曲线。
- **进行中场次**：列表与详情的时长按开播时间实时走秒；录制列优先显示录制器实时状态（清晰度、已录时长、已写大小），录制文件以切片落库为准。
- **留存口径**：留存率 = 该采样点在线人数 ÷ 本场采样峰值在线，采样峰值记为 100%；摘要给出平均留存、30 分钟留存和收尾留存。不足 30 分钟的场次不显示 30 分钟值。
- **告警记录**：每条包含级别、分类、来源、推送渠道；列表支持按分类、级别筛选和按标题 / 内容 / 来源检索，正文按 Markdown 渲染（加粗、链接、列表等）。通知分为 **系统通知 / 监听通知 / 直播通知** 三类，渠道发送失败时会在渠道文本里写明原因，没配外部渠道也会以「本地日志」记录。下播告警只在本场成功发出过开播通知后触发，程序启动时房间本来未开播不会误报。
- **配置告警**：在 `xxxr.setting` 里配 `notice.*`。每个渠道可用 `notice.<channel>.types` 选择接收 `system` / `monitor` / `live` 中的一种或多种；默认息知、微信客户端只收直播通知，其他渠道三类全收。配好后可调一次 `POST /alert/test`（需要操作秘钥换取的令牌）验证各渠道是否都能收到，测试会忽略类型过滤、发给所有已配置渠道。
- **录制健康检查**：默认每 60 秒检查一次，覆盖启动超时、体积停滞、反复异常和磁盘不足；停滞时默认自动重启录制，每场最多 3 次、间隔 5 分钟。阈值都在 `record.health.*` 里调整。
- **弹幕连接健康检查**：默认每 60 秒检查一次，覆盖「开了弹幕却连不上」和「连接还在但长时间没有数据（含心跳回复）」两种情况；异常时默认自动重连弹幕，每场最多 3 次、间隔 5 分钟，B 站 / 抖音重建 WebSocket，快手轮询只告警不重建。阈值都在 `danmaku.health.*` 里调整。
- **监听刷新健康检查**：每个监听周期都会刷新直播间数据，连续失败达到 `refresh.health.failureLimit` 次、或超过 `refresh.health.stallTimeoutSec` 没有一次成功，就发告警并带上最近失败原因；恢复后再补一条恢复通知。

## 其他说明

- 修改 `xxxr.setting` 或任意 `*.room.json` 后需重启监听才生效（删除/启用房间可在可视化界面操作，无需重启）
- 直播间 ID 获取方法：进入直播间复制链接地址
    - 抖音：`https://live.douyin.com/622216334529?...` → ID 为 `622216334529`
    - 快手：`https://live.kuaishou.cn/u/yst30429340` → ID 为 `yst30429340`
- 弹幕记录（`record.openSubtitle` / 房间级 `openSubtitle`）目前仅抖音有效，且礼物信息需要配置账号 Cookie
- 录制的文件超过 15G 或直播切换清晰度会自动分段，录制结束后按 `record.FlvToMp4` 决定是否转 MP4
