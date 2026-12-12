# LiveMonitoringRecording

> 直播监控录制工具 —— 一个 Java 进程，同时值守多个直播间：开播自动录制、下播自动转码归档，弹幕实时落盘并生成字幕，本地可视化界面随时查看与操作。

<p>
  <img src="https://img.shields.io/badge/JDK-1.8%2B-orange" alt="JDK 1.8+">
  <img src="https://img.shields.io/badge/平台-抖音%20%7C%20B站%20%7C%20快手-critical" alt="平台">
  <img src="https://img.shields.io/badge/控制台端口-8005-informational" alt="控制台端口">
  <img src="https://img.shields.io/badge/部署-单机单进程-success" alt="部署">
</p>

支持 **抖音 / B站 / 快手** 的直播间监控与录制，开播、下播和录制故障可通过 **息知 / 钉钉 / 飞书 / 企业微信 / Bark / 通用 Webhook / 邮件 / 微信客户端** 推送。提供本地可视化控制台，可在不重启进程的前提下增删、启停直播间监听，并支持内网穿透远程访问；每场直播的在线人数、留存曲线和告警记录都会落到本地 SQLite，随时回看。

## 目录

- [功能特性](#功能特性)
- [界面预览](#界面预览)
- [程序架构](#程序架构)
- [快速开始](#快速开始)
- [控制台操作](#控制台操作)
- [使用说明](#使用说明)
- [接口鉴权与远程访问](#接口鉴权与远程访问)
- [配置说明](#配置说明)
- [常见问题](#常见问题)
- [目录结构](#目录结构)
- [开发者信息](#开发者信息)

## 功能特性

| 能力                                       |  抖音  |  B站  |  快手  |
| ---------------------------------------- | :--: | :--: | :--: |
| 直播状态监控（开播状态 / 观看人数 / 封面）                 |  ✔   |  ✔   |  ✔   |
| 自动录制（Java 原生 / FFmpeg 两种方式）              |  ✔   |  ✔   |  ✔   |
| 循环监听（下播后自动重新等待下一场）                       |  ✔   |  ✔   |  ✔   |
| 开播 / 下播通知（息知、微信客户端）                      |  ✔   |  ✔   |  ✔   |
| 多渠道录制告警（钉钉 / 飞书 / 企微 / Bark / Webhook / 邮件） |  ✔   |  ✔   |  ✔   |
| 录制健康检查（启动超时 / 体积停滞 / 反复异常 / 磁盘不足）        |  ✔   |  ✔   |  ✔   |
| 弹幕连接健康检查（连不上 / 长时间无数据自动重连）               |  ✔   |  ✔   |  ✔   |
| 监听刷新健康检查（连续失败 / 长时间无成功，告警附失败原因）          |  ✔   |  ✔   |  ✔   |
| 场次历史、在线人数与观众留存曲线                         |  ✔   |  ✔   |  ✔   |
| 弹幕实时采集与本地持久化                             |  ✔   |  ✔   |  —   |
| ASS / SRT 字幕自动生成                         |  ✔   |  ✔   |  —   |
| 可视化控制台 + 录制文件在线回放                        |  ✔   |  ✔   |  ✔   |

**能力说明**

- **直播监控**：实时获取直播间状态（观看人数、是否开播、封面、清晰度等），未开播按 `monitor.delayIntervalSec` 间隔轮询，最小 20 秒。
- **直播录制**：提供两种录制方式 —— `Java 原生录制`不依赖任何外部程序，`FFmpeg 录制`支持读取录制进度；单文件超过 15G 或直播切换清晰度时自动分段，录制结束可自动转 MP4 并把源文件移入回收站。
- **弹幕采集**：抖音与 B站 都能实时获取聊天、进场、点赞、统计、在线、排名、关注、状态、送礼等消息并本地持久化；直播结束后可自动转换成**顶部飘动形式的 ASS 字幕**。`礼物信息需要配置账号 Cookie`。
- **通知功能**：开播 / 下播通过息知（可多地址）或 PC 微信客户端推送；微信发送会先清空搜索框、跳过「搜一搜」再进联系人会话，进错会话会中止发送，不会把消息粘到搜索页。
- **告警与健康检查**：通知统一分为 **系统通知 / 监听通知 / 直播通知** 三类，每个渠道可用 `notice.<channel>.types` 选择接收哪些类型。开播、下播属于直播通知；手动停止、监听异常退出、录制健康属于监听通知；磁盘不足、测试等属于系统通知。所有渠道都受级别过滤、同类型告警冷却、每日上限约束；录制健康守护会检查启动超时、录制体积停滞、反复异常和磁盘空间，停滞时可按配置自动重启录制（每场最多 3 次）。默认为保持原有行为：息知、微信客户端只收直播通知，钉钉、飞书、企业微信、Bark、Webhook、邮件三类全收。下播告警只在本场成功发出过开播通知后触发，程序启动时房间本来未开播不会误报。
- **历史数据**：每场直播写入本地 SQLite（`data/live-storage.db`），记录开播 / 下播、峰值在线、录制产物和告警；面板「其他链接 → 直播历史数据」可查。场次详情除了在线人数曲线，还会按「该时刻在线 ÷ 采样峰值」绘制**观众留存曲线**，并给出平均、30 分钟、收尾三个留存值。
- **FLV 播放页**：控制台内置 `/FLVPlayer.html` 页面，可直接预览直播源；历史版本使用的独立 8000 端口已合并进控制台服务，无需额外端口。
- **可视化界面**：实时查看各平台直播状态与录制信息，`默认端口 8005，端口占用时自动向后累加`，操作秘钥为**设备标识 ID**。

## 界面预览

### 操作演示

新增监听 → 房卡更多菜单 → 房间设置 → 健康总览 → 监听回收站，整套操作都在同一个页面里完成，不用重启进程。

![界面操作演示](image/demo.gif)

### 面板全貌

顶部三张统计卡（总监控 / 直播中 / 录制中）+ 直播、离线两个分区，房卡上直接完成进直播间、开弹幕、起录制，底部是浏览器与内网穿透组件入口。下图是同时挂着一个录制中的抖音直播和一个 B 站赛事直播的状态。

![直播监控面板](image/ui-panel.png)

## [程序架构](https://zhangheng0805.github.io/LiveMonitoringRecording/%E7%9B%B4%E6%92%AD%E7%9B%91%E6%8E%A7%E5%BD%95%E5%88%B6-%E7%A8%8B%E5%BA%8F%E6%9E%B6%E6%9E%84%E5%9B%BE.html)

整体是**单进程常驻的多直播间值守程序**：一个房间一条监听线程，轮询探测是否开播，开播后并行拉起弹幕采集与录制，同时把控制面和录制文件通过本地 HTTP 服务（含内网穿透）对外暴露。

### 分层结构

![分层架构](image/architecture.png)

### 核心运行链路

![核心运行链路](image/run-flow.png)

### 设计要点

- **取数双通道**：抖音优先走 Playwright 模拟真实页面拿 `dataUrl`，再切 OkHttp 请求；B站 / 快手直接走接口或页面内嵌 State，不常驻浏览器。
- **录制双实现**：`FlvStreamRecorder` 纯 Java 拉流写文件，无外部依赖；`FFmpegFlvRecorder` 走 ffmpeg 子进程，可读录制进度。二者由 `record.type`（`JAVA` / `FFMPEG`）切换。
- **控制面与文件面同端口**：`/api`、`/action` 管理监听，`/fileRes` 提供带 Range 分片的录制文件下载，`/room-recycle` 管理回收站，鉴权按「公开 / 普通令牌 / 秘钥令牌」三级收敛。
- **弹幕与录制解耦**：弹幕连接只在开播期间建立，录制异常由 `RecorderTask` 重试恢复，两者互不阻塞。
- **线程模型**：业务侧使用 `record.bean.Task` 的可重建线程池（每个监听 / 录制任务一个池），队列侧使用 `common.task.AsyncTaskQueue`，二者语义不同，改动时注意区分。

<details>
<summary>模块职责明细（11 个 Maven 模块）</summary>

| 模块                          | 性质   | 职责                                       |
| --------------------------- | ---- | ---------------------------------------- |
| live-monitor-record         | 主程序  | 集成入口（FileModeMain / Main）、本地 HTTP 控制台、服务与隧道编排 |
| live-common                 | 核心   | 监听生命周期、录制、HTTP 基类、通知托盘、授权、Room 模型        |
| douyin-start                | 平台适配 | 抖音取数、弹幕服务、字幕生成、统计表                       |
| bilibili-start              | 平台适配 | B站接口取数 + 登录 Cookie                       |
| kuaishou-start              | 平台适配 | 快手页面 InitialState 提取直播信息                 |
| browser-utils               | 基础能力 | Playwright 浏览器 / 上下文池、定时清理、登录取 Cookie    |
| douyin-fetcher              | 基础能力 | 抖音弹幕协议：WebSocket、protobuf 解码、消息分发        |
| common-libs                 | 基础设施 | 配置注入、JMX 动态 MBean、单飞缓存、优先级任务队列、通用工具      |
| cpolar-tool                 | 基础能力 | 内网穿透进程管理与公网地址解析                          |
| activation-tool             | 独立工具 | 激活码生成，不参与主程序运行                           |
| smart-video-frame-extractor | 独立工具 | 视频抽帧与画面质量评分，主程序未依赖                       |

</details>

## 快速开始

### 1. 环境准备

| 依赖     | 要求                    | 说明                                       |
| ------ | --------------------- | ---------------------------------------- |
| JDK    | 1.8 或更高               | 开发与运行均为 JDK 8 验证通过                       |
| 操作系统   | Windows（已验证）          | Java 跨平台，理论支持 macOS / Linux，但仅 Windows 实测 |
| 配置文件   | `xxxr.setting`        | 仓库内已提供模板，放在 jar 同目录                      |
| 激活凭证   | `xxxr-activation.lic` | 可选；与设备绑定，[联系作者获取](https://github.com/ZhangHeng0805/LiveMonitoringRecording)。缺失时进入首次试用期（默认 7 天） |
| ffmpeg | 可选                    | 使用 FFmpeg 录制或转 MP4 时需要，放在 `bin/` 下并配置路径  |

### 2. 编译打包

```bash
mvn -DskipTests package
```

打包后会在 `target/` 目录生成可执行 JAR（fat jar，约 185MB，内含全部依赖）。

### 3. 配置与激活

1. 把 `xxxr.setting`、`bin/`（含 ffmpeg）与 jar 放在同一目录。
2. 首次使用可以直接启动，不需要激活凭证：程序会进入试用期（默认 7 天，由 `activation.trialDays` 控制），并在启动日志与托盘提示剩余天数。
3. 想正式使用或试用结束，先获取设备标识 ID 发给作者：

   ```bash
   java -cp live-monitor-record-x.x.jar cn.zhangheng.record.activation.ActivationUtil
   pause
   ```
4. 拿到 `xxxr-activation.lic` 后放到 jar 同一目录（或按 `activation.filePath` 指定路径），重启即生效。

### 4. 启动

> 从源码编译、打包 fat jar、生成免安装 exe 发行包的完整步骤见 [docs/构建与打包流程.md](docs/构建与打包流程.md)。

**推荐方式：监听文件模式**（一个进程监听多个直播间，一个直播间一个 `.room.json`）

```bash
java -cp live-monitor-record-x.x.jar cn.zhangheng.lmr.FileModeMain ./room
```

示例：

```bash
java -cp live-monitor-record-3.7.2.jar cn.zhangheng.lmr.FileModeMain ./room
```

**命令行单房间模式**

```bash
java -cp live-monitor-record-x.x.jar cn.zhangheng.lmr.Main [直播间ID] [是否录制] [平台]
```

示例：

```bash
java -cp live-monitor-record-3.7.2.jar cn.zhangheng.lmr.Main 622216334529 true DouYin
```

<details>
<summary>其他启动方式（平台专用模块 / 交互式 / 已弃用的 java -jar）</summary>

- **平台专用模块**：只打包单个平台时使用，通用于调试与二次开发。

  ```bash
  java -jar 平台-start-x.x.jar [直播间ID] [是否录制]
  ```

- **交互式启动**：不带参数运行，按命令行提示输入直播间信息。

- **~~java -jar 集成模块~~**（已弃用，保留兼容）：

  ```bash
  java -jar live-monitor-record-x.x.jar [直播间ID] [是否录制] [平台]
  ```

</details>

### 5. 打开可视化界面

浏览器访问 `http://localhost:8005`（端口被占用会自动累加，实际端口见启动日志），操作秘钥为**设备标识 ID**。若需公网访问，可搭配 `cpolar` 内网穿透（见 [配置说明](#配置说明)）。

**免安装发行版（给不需要自己装 Java 的人）**

`dist/星曦向荣直播监听-3.7.2-win64.zip` 是可直接分发的绿色包：解压后双击 `直播监听.exe` 即可运行，内置 JRE8、ffmpeg、fat jar 与配置模板，目标机器不需要安装 Java。压缩包不含 `tools` 目录（激活工具涉及私钥，单独分发），解压后也没有 `activation.trialDays` 配置项，试用期默认 7 天。

- 启动器行为：定位内置 jre 与 `lib` 下的 jar（不写死版本）、单实例检查（已在运行则提示并打开面板）、首次缺少 Playwright 浏览器时询问并自动安装、stdout/stderr 落 `logs/launcher.log`，异常用弹窗提示而不是静默退出。
- 进程显示：真正干活的 JVM 由 `jre/bin/直播监听内核.exe`（`javaw.exe` 的副本，已用 rcedit 写入中文版本信息与图标）拉起，任务管理器里显示为“直播监听内核 / 星曦向荣直播监听内核”，不再显示 javaw 或 JDK 字样；`javaw.exe` 仍保留在 jre 里作为兜底。
- 首次运行需联网下载监听浏览器（约 150MB），也可以先双击 `安装监听浏览器.bat`。
- 需要登录态时，双击 `获取抖音登录信息.bat` / `获取B站登录信息.bat` / `获取快手登录信息.bat` 扫码登录：三个脚本走同一套登录流程（jar 里的 `LoginMain` / `DouYinLogin` / `BiliLogin` / `KuaiShouLogin`），把 cookie 存成 `cookie/DouYin.cookie`、`cookie/Bili.cookie`、`cookie/KuaiShou.cookie`（同时留一份 `-<账号>.cookie` 快照），**不改 `xxxr.setting`**——`Setting` 在 `Cookie.DouYin` / `Cookie.Bilibili` 未配置时会自动回退到对应默认文件（文件存在才生效），快手则直接读平台 Cookie 池。脚本内置 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`，避免浏览器版本不匹配时静默下载 150MB 而看起来卡死。
- 一份 Cookie 三个平台通用：同一平台的多个直播间共用一份主 Cookie（`CookieJar`），页面刷新轮换出的 `ttwid` / `msToken` 会节流回写，不会出现「一份 Cookie 只能在一个直播间用」。
- 重新生成发行包：双击 `build-tools\构建发行包.bat`，或执行 `powershell -NoProfile -ExecutionPolicy Bypass -File build-tools\build-release.ps1`（没装 PowerShell 7 时不要用 `pwsh`；`-SkipBuild` 复用已构建 jar，`-SkipZip` 只生成目录）；模板与启动器源码在 `build-tools/`。
- 发行包默认不带内网穿透：没有 `cpolar.setting` 时程序会跳过 cpolar，不再打印误导性的启动失败。

监听文件目录为空或不存在时也能正常启动：程序会自动建目录、照常开启网页接口并保持常驻，同时常驻一个"面板入口"托盘图标（右键 →「监控界面」或点图标直接打开），启动时还会自动用浏览器打开面板，不会出现"托盘没图标、又不知道面板地址"的情况。所有监听都停止后，这个入口图标会自动补回来。

## 控制台操作

浏览器打开 `http://localhost:8005`（端口被占用会自动累加，以启动日志为准）。不输秘钥也能看面板：房间列表、直播与录制状态、观众数据都是只读可见的，录制路径、Cookie、通知地址等字段对匿名访问自动脱敏。**涉及写操作时会弹「操作验证」**，输入操作秘钥（设备标识 ID）并勾选「记住秘钥」，同一把秘钥不会重复询问。

### 面板结构

- **顶部**：最后更新时间、手动刷新按钮、右上角电源按钮（退出整个程序）。
- **统计卡**：总监控房间数 / 正在直播房间数 / 正在录制房间数。
- **工具条**：新增直播监听、监听回收站、房间搜索（昵称 / 房间 ID / 平台，模糊匹配）。
- **分区**：「直播房间」带一个健康徽标，异常时徽标变色；「离线房间」放未开播或已停止的房间。
- **底部**：组件栏（带宽测速、Playwright 浏览器、内网穿透），页脚是其它页面入口。

数据默认每 30 秒自动刷新，也可以点刷新按钮立即拉取（会绕过服务端 10 秒缓存）。

### 新增监听

点「新增直播监听」，粘贴直播间链接或直接填房间 ID，立即加入监听，不用重启。

- **平台**：抖音 / B站 / 快手；粘贴链接后自动识别平台和房间号，抖音分享口令点「解析」跳转取号。
- **监听频率**：最小 30 秒，默认 60 秒，数值越大越省资源、开播检测越慢。
- **录制画质**：最高 / 中等 / 最低，按接口返回的清晰度档位取，只影响本项目录制。
- **行为开关**：自动录制、弹幕记录（抖音 / B 站）、转 MP4、循环监听。
- **通知与凭据**（选填）：该房间单独的息知地址与 Cookie。

![新增直播监听](image/ui-add-room.png)

### 房卡操作

房卡显示昵称、平台、房间 ID、更新时间和轮询频率；直播中的卡片还会显示封面、当前/总观看、点赞和录制进度（清晰度、已录时长、已写大小、码率、保存路径）。

- **进入直播间**：浏览器打开原始直播间页面。
- **纯享播放**：按清晰度下拉选择（原画 / 蓝光 / 高清 / 标清…），用 FLV 播放器打开纯视频流，没有页面杂项；B 站流会走本机 `proxy` 补 Referer，避开 403 和 HEVC 流。
- **直播记录**：打开该房间的录制目录。
- **开启/停止弹幕**：仅抖音、B站显示，按运行时真实状态标识。
- **开始/停止录制**：二者互斥显示，点击即时生效。
- **更多**：房间设置、停止监控（直播中）或删除监听（离线）。

![房卡更多菜单](image/ui-more-menu.png)

### 房间设置

「更多 → 房间设置」可改监听频率、录制画质、四个行为开关、息知地址和 Cookie。勾选「永久保存」会把设置写回该房间的 `*.room.json`，重启后仍生效；不勾选则只在本次监听有效。

![房间设置](image/ui-room-setting.png)

### 带宽测速与画质推荐

底部组件栏点「带宽测速」，会在**运行录制程序的这台电脑**上，用多条并发连接从公网镜像下载静态大文件，用实测下行速度推荐录制画质。测速在服务端执行，不走浏览器的带宽——决定录制画质的是录制端的下行带宽。

- **为什么不测直播间 CDN**：直播流是实时推流，CDN 只会按直播码率匀速吐数据，拉得再快也只有当前清晰度那一档码率。拿它测出来的是「这条流的实时码率」，不是带宽上限，会把千兆宽带误判成最低画质，所以测速只走静态文件（支持 Range 分段下载）。
- **多连接汇总**：单条连接受 TCP 窗口和单机限速影响，默认开 4 条连接、尽量分散到不同镜像站（`server.speedTest.threads`，1-8），汇总后的速度才接近真实下行上限。单连接最多下 10MB，总流量约「连接数 × 10MB」。
- **测速源**：`server.speedTest.urls` 留空时用内置镜像（腾讯云 → 华为云 → 南大 → 阿里云 → Cloudflare 兜底）；只接受 http(s) 静态文件地址，填直播流无效。
- **按并发折算**：当前有 N 个房间在录制时，实测带宽要按 N 路均分，再留 20% 余量；每路可用带宽 ≥ `server.speedTest.highMbps`（默认 8 Mbps）推荐最高画质，≥ `server.speedTest.middleMbps`（默认 4 Mbps）推荐中等画质，否则推荐最低画质。
- **一键采用**：房间「监听设置 → 录制画质」里点「测速推荐」，测完会自动选中推荐档位，点「保存设置」后生效（永久保存写回房间配置文件）。
- **需要秘钥**：`info/speedTest` 是私密接口，第一次点开面板会弹「操作验证」要求输入操作秘钥（勾选「记住秘钥」后免输）。底部徽标只用已缓存的秘钥令牌查询，没有就显示「需秘钥」，不会反复弹框。
- 组件徽标显示上次结果，如 `42.3M · 建议最高`；测速接口按 IP 限流，阈值 `server.api.speedTestPerMinute`（默认 6 次/分钟）。

### 健康总览

点「直播房间」旁的徽标打开。每个房间给出录制、弹幕连接、监听刷新三项状态，异常行会写明原因（停滞次数、自动重启次数、最近一次失败原因），点任意一行看明细。

![健康总览](image/ui-health.png)

### 监听回收站

删除的监听先落到回收站（文件改名为 `.room.json.del`），可以搜索、展开看房间详情，再选择**恢复**（恢复后自动启用）或**彻底删除**。

![监听回收站](image/ui-recycle.png)

### 组件

- **Playwright 浏览器**：查看浏览器状态、运行模式（无头 / 有头）、上下文缓存和累计取数次数；支持切换有头窗口（排查取数问题）、刷新状态、启动或重启浏览器。Playwright 版本和 Chromium 路径需要秘钥才显示。
- **内网穿透**：查看 cpolar 穿透状态、公网地址、Git 同步结果与最近同步时间；支持启动/停止穿透、手动同步 Git（把公网地址写回页面配置）。

![Playwright 浏览器组件](image/ui-browser-panel.png)

![内网穿透组件](image/ui-cpolar-panel.png)

### 其它页面

页脚「相关链接」里是独立页面：抖音作品解析、FLV 视频播放器、访问日志可视化、操作日志、设备监控、直播历史数据，以及系统配置。

- **直播历史数据**：场次总数、总时长、录制总量、最高在线汇总，按天分布、场次明细（可按平台 / 直播间 / 关键词 / 时间范围筛选）、告警记录，支持导出 CSV；点某一行打开右侧抽屉看在线人数曲线与观众留存曲线。
- **操作日志**：记录写操作接口的来源、参数、结果与耗时，可按模块 / 操作 / 结果 / 日期筛选，点行展开请求体和异常。
- **设备监控**：CPU、物理内存、JVM 堆、磁盘剩余与程序目录分布，磁盘低于 `record.health.diskFreeGb` 时标红。
- **系统配置**：在线编辑 `xxxr.setting`，保存后立即重载，端口和运行模式仍需重启生效。

![直播历史数据](image/ui-history.png)

![场次详情与观众留存曲线](image/ui-history-detail.png)

![操作日志](image/ui-operation-log.png)

![设备监控](image/ui-device-monitor.png)

### 退出程序

右上角电源按钮 → 二次确认 → 输入操作秘钥，程序按「停监听 → 关浏览器 → 收线程池 → 停 HTTP / cpolar」顺序优雅退出。用 FFmpeg 录制时优先走这个入口，直接 `taskkill` 结束 JVM 可能残留 `ffmpeg.exe`。

## 使用说明

界面上的增删监听、录制、健康检查等操作见 [控制台操作](#控制台操作)，这一节讲监听文件与命令行侧的用法。

### 监听文件格式

一个直播间一个监听文件，文件名后缀为 `.room.json`，统一放入同一目录（如 `./room`），程序启动后自动读取。格式示例：[示例文件](room/小兰花.room.json.del)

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
    "convertFlvToMp4": true,
    "cookie": "",
    "xiZhiUrl": ""
  },
  "savePath": ""
}
```

### 获取设备标识 ID

```bash
java -cp live-monitor-record-x.x.jar cn.zhangheng.record.activation.ActivationUtil
pause
```

平台专用模块同理：`java -cp 平台-start-x.x.jar cn.zhangheng.record.activation.ActivationUtil`

### 获取登录 Cookie

三个平台共用一套登录流程（`LoginFlow`），登录成功会写入 `cookie/<平台>.cookie`（最新）+ `cookie/<平台>-<账号>.cookie`（快照）+ `<平台>.json`（账号与时间），并直接进入进程内 Cookie 池。

```bash
# 统一入口，参数为 DouYin / Bili / KuaiShou；不带参数会提示选择
java -cp live-monitor-record-x.x.jar cn.zhangheng.lmr.tool.LoginMain DouYin
pause
```

也可以直接调各平台入口（等价）：

```bash
java -cp live-monitor-record-x.x.jar cn.zhangheng.douyin.browser.DouYinLogin
java -cp live-monitor-record-x.x.jar cn.zhangheng.browser.login.BiliLogin
java -cp live-monitor-record-x.x.jar cn.zhangheng.kuaishou.browser.KuaiShouLogin
pause
```

登录判定不依赖易变的 DOM：抖音看 `sessionid`、B站看 `SESSDATA`、快手看 `passToken` + 真实 `userId`，元素选择器只作兜底，页面改版也不会直接失效。

快照文件按**账号 ID** 命名，保存后会自动清掉同一账号的旧快照（含早期用昵称命名的文件），所以同一个账号反复登录、改昵称，`cookie/` 里始终只有它最新的一份，抖音账号池不会把同一账号当成两个号去分配。

#### 同一账号并发监听多个直播间

同一个 Cookie 账号同时出现在两个直播间是正常用法，`CookieJar` 用四条规则保证互不干扰：

1. **每个房间一个独立上下文**，建上下文时整份注入主 Cookie，从同一份登录态起步。
2. **回写是合并、不是覆盖**：页面刷新轮换出的 `ttwid` / `msToken` 等全量更新到主 Cookie（新房间能拿到最新设备指纹），但不会把运行中的另一个房间的上下文改掉。
3. **运行中只同步账号级键**：`sessionid` / `SESSDATA` / `passToken` / `userId` 这类续期、重登才会变的值会同步过去；设备指纹保持不变，避免一个上下文里的指纹来回横跳。
4. **账号不一致一律不动**：回写时发现页面 Cookie 的账号和池里不同（换了号登录），只记一条 WARN 并跳过；注入时同理，不会把 A 账号的登录态灌进 B 账号的房间。

另外主 Cookie 的落盘是原子的（`.tmp` + 原子替换）且按平台串行写入，两个房间同时回写不会写出半截文件；回写节流按房间各算 30 秒，一个房间写得勤也不会把另一个饿死。

#### 抖音弹幕：一个账号同一时刻只能进一个直播间

抖音的弹幕 WebSocket 和登录态是一对一的：同账号在第二个直播间连上弹幕，前一个连接会被服务端踢掉，两边都收不全。所以把「账号」做成了进程级独占资源（`DouYinAccountPool`），按**租约**分配，而不是用完一次抢一次：

- **开播即抢账号**：房间从未开播转为开播的那一次刷新，先去账号池抢一个空闲账号（房间自己配的 Cookie 若是账号、且没人占，优先用它）；抢到就写进房间，直播流、弹幕 ws、弹幕连接全程用这同一个账号；
- **抢不到不排队**：池里没有空闲账号就直接用**开播时那份游客 Cookie**跑完整场（数据刷新、拉流、弹幕都是游客），日志和面板都会标「游客」；
- **租到弹幕结束才释放**：停弹幕、下播、手动停监听、监听自然结束（`RoomService.onMonitorStop`）都会释放；`forceReconnect` 重连**不释放**，避免升级/重连缝隙里被别的房间抢走；
- **面板标身份**：房间卡片在「弹幕已开启」旁显示蓝色「用户」（账号态）或橙色「游客」（游客态），游客态没有礼物/进场数据是正常的；
- **账号去重**：登录保存时按账号 ID 落快照（`cookie/DouYin-<账号>.cookie`），同账号的旧快照（含早期用昵称命名的文件）会被自动清掉，池里同一账号只留最新一份。

**监听刷新始终走游客**：直播间页面的数据刷新（开播状态、标题、封面、在线人数）一律用游客上下文（`GuestDouYin-<房间>`），不注入任何账号，同账号挂多个直播间时各房间页面是不同游客身份，不会互相顶号。这个游客上下文**按房间复用**（同一个房间短期内是同一个游客身份，页面轮换出的 ttwid/msToken 在上下文里滚动），但不会一直用同一张脸：`monitor.douyin.guestRotateTimes`（默认 30）规定了同一张游客脸最多抓多少次页面，用满就重建上下文换新游客，把请求密度摊到多个身份上。除此之外，上下文空闲超过 `delayIntervalSec × 3` 秒被回收、整个浏览器空闲 10 分钟被关闭、同一上下文开满 50 个页面，也都会换成新游客。只有开播那一次抓流、以及游客页拿不到 enter 接口地址时，才会用房间租到的账号页兜底一次（拿到地址就关闭）。

注意：抖音游客页偶尔会弹登录/验证码，如果某个房间长期「抓取失败」，把该房间的 Cookie 填上或换个出口 IP 即可，登录态本身仍是完好的。

#### 作品解析与接口抓取用哪份 Cookie

- **作品解析页**（`DouYinVideoParse`）**只用游客 Cookie**：从 `DouYinAPITools.guestCookie(header)` 取一份游客 Cookie（30 分钟内复用），取的是**签名页那张脸**签发的那份，请求头和浏览器上下文用同一份，既不占用账号，也不会干扰正在跑弹幕的直播间。
- **直播间接口抓取**（`DouYinAPITools`）默认用游客 Cookie（首页现场取），只有游客态被拦（空 body / 验证页 / 正文里没有房间数据）才临时改用登录 Cookie 重试一次；登录态重试全局限速 5 秒一次，避免多个房间同时被拦时一起拿同一个账号去打接口，反倒把账号送进风控。

#### 浏览器身份统一（UA / Client Hints / 视口）

Cookie 里的 `ttwid`、`msToken`、`s_v_web_id` 这些设备 token 是**签发时就和浏览器身份绑定的**：UA 大跳变（比如浏览器里是 Chrome 131，接口请求却换成 Chrome 146）会让抖音重新签 token 甚至直接弹验证码。为了让整条链路的身份是同一份，代码里用 `BrowserHeader` / `BrowserHeaderStore` 收口：

- **一份身份包含什么**：UA、`sec-ch-ua`（含主版本以及 Chrome/Edge 品牌）、`sec-ch-ua-platform`、`sec-ch-ua-mobile`、`Accept-Language`、视口、locale、时区。全部由 UA 推导，**同一个 UA 永远得到同一份结果**（含视口，避免分辨率在指纹里来回跳；macOS 的 UA 不会配到 Windows 笔记本分辨率）。
- **按 key 固定一张脸**：`BrowserHeaderStore.getOrCreate(key)` 以房间/上下文 key 为粒度取身份，落盘在 `cookie/browser-headers.json`，重启程序不会换脸；`DouYin-ws-123`、`DouYin-data-123` 这类 key 会继承平台级（`DouYin`）身份，游客 key（`GuestDouYin-*`）不继承，各自一张脸——这正好和「游客用满 N 次换脸」配套：换脸时 UA、Client Hints、视口和游客 Cookie 一起换。
- **链路怎么共用**：上下文由 `header.applyTo(options)` 一次性设 UA/视口/locale/时区/Client Hints；接口抓取用 `header.requestHeaders()` 整批写进请求头（Cookie 单独注入）；弹幕 ws 直连的 UA 取自上下文那份（`browser.getContent().getUserAgent()`）；登录流程（`LoginFlow`）也取平台级身份，登录签发的 Cookie 和之后直播间上下文的 UA 属于同一套指纹。
- **不再中途轮换 UA**：以前接口链路每 50~100 次请求会重新 `UserAgentUtil.get()` 换一个 UA 而 Cookie 不换，现在 `refresh()` 只重取 Cookie、不动身份（快手接口同样改为固定身份）。

**身份粒度与更新方式**（不是「一个房间一个 header」，是一个上下文 key 一张脸）：

| key | 典型值 | 身份来源 | 什么时候变 |
| --- | --- | --- | --- |
| 平台级 | `DouYin` / `KuaiShou` / `Bilibili` | 第一张随机脸，登录脚本与监控共用 | 基本不变；换掉之后老账号 Cookie 的 ttwid 会失配，需要重新登录 |
| 平台别名 | `DouYin-ws-<账号>`、`DouYin-data-<账号>` | **不单独存**，永远等于平台级 | 跟着平台级一起变 |
| 游客 | `GuestDouYin-<平台-房间号>` | 每个房间一张独立的随机脸 | 用满 `monitor.douyin.guestRotateTimes` 次自动换一张（`BrowserHeaderStore.rotate`），换脸时 UA / Client Hints / 视口 / 游客 Cookie 一起换 |

- 别名 key 之所以不单独落盘：它们的上下文装的是账号 Cookie，Cookie 里的设备指纹是**平台级那张脸**签发的，单独换脸反而会让「旧 ttwid + 新 UA」对不上；老版本存过的别名条目会在启动读盘时被清掉。
- 换脸（`rotate`）新取的 UA 会优先避开当前已被别的 key 占用的脸，房间多到超过 UA 池上限（22 条）时才允许重复；`remove(key)` 只在房间被清理时用来删条目，别名 key 调它不会误删平台脸。
- 同一个房间重建上下文（空闲回收、每日重启、`forceRefresh`）**不会换脸**，这是故意的：UA 跳变会让 Cookie 失效，只有游客「用满次数」这一条路径才换。

#### 频率与风控

- **轮询错峰**：每个房间的刷新间隔是 `monitor.delayIntervalSec` 再加 0~20% 的随机抖动（只变慢不变快）。以前固定 sleep，同时启动的房间相位长期一致，每分钟会堆出几个「全体一起请求」的尖峰；风控看的是短窗口密度，脉冲比均匀更容易被判成机器。
- **兜底账号冷却**：游客 Cookie 被拦时会临时借一个登录账号重试，借号规则是「跳过正在跑弹幕的账号（同账号又看播又调接口最容易异常）+ 跳过 10 分钟内刚被拦过的账号」；重试仍被拦就把该账号冷 10 分钟。全局 5 秒限速只防并发，账号级冷却防的是「同一个号被不同房间轮流打」。
- **调低频率的直接手段**：把 `monitor.delayIntervalSec` 从 30 提到 45~60，请求量直接砍三分之一到一半，代价只是开播感知慢一点；房间数受单出口 IP 限制，测过再往上加。

#### 风控命中率指标与自动退避

改参数是「事前预防」，这一节是「事中观测 + 自动踩刹车」。以前只看日志里零散的「触发验证码」，看不出整体命中率，也不知道该不该降频。

统计口径（`cn.zhangheng.record.health.RiskControlMonitor`，进程级、不落盘）分四类：

| 类型 | 含义 | 埋点位置 |
| --- | --- | --- |
| `CAPTCHA` | 页面/接口返回验证码页 | `DouYinBrowserUtil.extractRoomInfo`（导航标题、源码 `<title>验证码`） |
| `EMPTY_BODY` | 返回空内容或内容不完整 | 同上（`pageSource未获取到有效内容`）、`DouYinAPITools.fetchBody` |
| `HTTP_BLOCKED` | HTTP 403 / 429 | `DouYinAPITools.doFetch` 读响应码；`KuaiShouService` 页面码 |
| `RISK_TEXT` | 页面文案命中风控（「请求过快」「请求频繁」） | `KuaiShouService.enterFrequentCooldown` |

规则：

1. **每分钟汇总一条日志**（仅观测）：每跨过一个 60 秒窗口，如果这一分钟有命中，打一条 WARN，含总数、按类型分布、各平台拦截比例；整分钟安静就不打，不刷屏。日志统计不参与任何判定。
2. **同一次命中不重复计数**：同一房间同一类型 3 秒内只算一次（一次抓取会被导航、源码解析、接口兜底多处判定，各记一笔会把连续分瞬间刷满）。
3. **房间级：连续被拦才暂停**。判定口径是「连续多少轮刷新被风控命中」，与 `monitor.delayIntervalSec` 无关——30 秒一轮和 3 分钟一轮的房间，判罚标准完全一致。验证码权重 2，空内容 / HTTP 拦截 / 风控文案权重 1，累计满 3 分就暂停该房间刷新 5 分钟；再犯翻倍（10、20 分钟封顶）。**任意一轮刷新没被拦就清零**，所以偶发一次不会累积成暂停。
4. **平台级：按拦截比例降频**。每个平台维护最近 40 轮刷新的命中/未命中记录，样本达到 12 轮且拦截比例超过 50% 时，只把**该平台**所有房间的间隔 ×2，持续 5 分钟。抖音被降频不会拖累快手和 B 站。用比例而不是每分钟次数，是因为窗口里快房间贡献样本多、慢房间少，但比例可比。
5. 暂停/降频只影响刷新节奏，正在录制的流和弹幕连接不受影响。

阈值目前是 `RiskControlMonitor` 里的类内常量（`ROOM_STREAK_LIMIT`、`ROOM_COOL_BASE_MS`、`PLATFORM_WINDOW`、`PLATFORM_SAMPLE_MIN`、`PLATFORM_BLOCK_RATIO`、`PLATFORM_SLOWDOWN_MS`、`PLATFORM_SLOWDOWN_FACTOR`）。如果发现正常波动也会触发暂停，先看汇总日志里各平台的比例是否集中在某几个房间，再决定是放宽比例阈值还是调大这些房间的间隔。

### 仅抓取抖音弹幕

启动后按命令行提示输入即可。注意命令行窗口文字编码问题；Cookie 可直接输入，也可用文件引用形式 `file:douyin-cookie.txt`。**没有账号 Cookie 获取不到礼物信息**。

```bash
java -cp live-monitor-record-x.x.jar cn.zhangheng.douyin.browser.DouYinWebcast
pause
```

### 停止运行

程序默认**常驻**：所有监听结束（下播、停止监控）后不再自动退出，网页服务与接口继续运行，可以随时再新增或恢复监听。

1. **网页「退出程序」（推荐）**：监控界面右上角的电源按钮，需二次确认并输入**操作秘钥**（即设备唯一 ID，与页面其它操作同一套秘钥）；确认后程序按「停监听 → 关浏览器 → 收线程池 → 停 HTTP/cpolar 服务」的顺序优雅退出。用 FFmpeg 录制时建议走这个入口，直接 `taskkill` 结束 JVM 可能残留 `ffmpeg.exe`。
2. **接口调用**：`action/exit` 是私密接口，先按 v2 挑战-响应换秘钥令牌（`action/challenge` 取 nonce → 本地 HMAC-SHA256 算 proof → `action/auth?v=2&nonce=&ts=&proof=`，拿掩码令牌本地解出），再带 `Authorization: Bearer <令牌>` 调用 `GET/POST action/exit`。适合远程或脚本调用；明文 `?actionKey=` 通道为兼容老脚本默认保留，可把 `server.auth.allowLegacyActionKey` 置 `false` 关闭。
3. **托盘「退出监听」**：只结束当前房间的监听，进程继续常驻（`COMMAND` 模式除外）。
4. **强制结束**：`taskkill /f /im javaw.exe`，仅在前几种方式失效时使用，结束后需检查是否有残留的 `ffmpeg.exe` / `chromium` 进程。

### 历史数据与告警

- **入口**：监控面板「其他链接 → 直播历史数据」（`history.html`）。页面展示场次总数、总时长、录制总量、按天场次分布、场次明细和告警记录；场次明细支持按直播间 / 房间号 / 标题检索并分页展示，告警记录同样分页展示。顶部汇总和按天分布会跟随平台、房间、关键词和时间范围一起刷新。
- **数据来源**：每场直播的开播 / 下播、在线采样和录制产物都会写入本地 SQLite（`storage.path`，默认 `data/live-storage.db`）；开播后按 `storage.sampleIntervalSec` 采样在线人数。`storage.enabled=false` 时历史页为空，录制与监听不受影响。
- **场次详情**：点任意场次打开右侧抽屉，展示开播 / 下播、时长、峰值在线、累计观看、点赞、录制文件和**在线人数曲线**；下方是**观众留存曲线**。
- **进行中场次**：列表与详情的时长按开播时间实时走秒；录制列优先显示录制器实时状态（清晰度、已录时长、已写大小），录制文件仍以切片落库为准。
- **留存口径**：留存率 = 该采样点在线人数 ÷ 本场采样峰值在线，采样峰值记为 100%。摘要行给出平均留存、30 分钟留存（不足 30 分钟的场次不显示）和收尾留存。这里用采样峰值而不是平台统计的 `peakOnline` 做分母，因为真实峰值常落在两个采样点之间，曲线会永远到不了 100%。
- **告警分类**：统一为「系统通知 / 监听通知 / 直播通知」三类；开播、下播属于直播通知，手动停止、监听异常退出、录制健康属于监听通知，磁盘不足与测试推送属于系统通知。启动时会把旧库里的「直播事件 / 监听事件 / 录制健康 / 系统」自动归一，历史页按新分类筛选也能命中。
- **告警记录**：历史页底部按时间倒序分页展示告警，级别与分类以徽章展示；支持按分类、级别筛选和关键词检索（标题 / 内容 / 来源），正文按 Markdown 渲染（标题、加粗、链接、行内代码、列表），链接只允许 `http(s)`。渠道发送失败时会在渠道文本里写明原因，没配外部渠道也会以「本地日志」记录。
- **测试推送**：`POST /alert/test` 是私密接口（先换秘钥令牌），请求体可带 `{"title":"...","content":"..."}`，同步返回各渠道的发送结果，适合配好渠道后先验证一遍。该接口不受级别、冷却和每日上限限制，但受 `notice.enabled` 总开关控制。
- **房间通知边界**：房间设置里的息知地址默认只覆盖直播通知（开播 / 下播）；手动停止监听、监听异常退出、录制故障、磁盘不足等是否发到息知，由全局 `notice.xiZhi.types` 决定，默认不发。其他渠道同理，各自按 `notice.<channel>.types` 订阅。

#### 主动告警：风控退避与内网穿透

除了录制/弹幕/刷新这类「房间内」异常，还有两类问题以前只能翻日志才发现，现在会主动推：

| 事件 | 分类 | 级别 | 去重键 | 触发点 |
| --- | --- | --- | --- | --- |
| 直播间被风控暂停 | 监听通知 | WARN | `risk-room-paused` + 房间 | 连续 3 轮刷新被拦（验证码算 2 分）→ 暂停该房间刷新 5 分钟（再犯 10 / 20 分钟） |
| 房间风控暂停结束 | 监听通知 | INFO | `risk-room-recovered` + 房间 | 暂停到期后第一次刷新门禁检查 |
| 平台风控命中率过高、降频 | 监听通知 | WARN | `risk-slowdown-<平台>`（每平台一条） | 该平台最近 40 轮里拦截比例 ≥50% 且样本 ≥12 轮 → 该平台房间间隔 ×2 持续 5 分钟 |
| 平台降频结束 | 监听通知 | INFO | `risk-slowdown-recovered-<平台>` | 降频到期后 |
| 内网穿透自动停止 | 系统通知 | ERROR | `cpolar-stopped` | cpolar 进程非主动退出（退出码、最后公网地址、最近 Git 状态一并带上） |
| 公网地址 Git 更新失败 | 系统通知 | ERROR | `cpolar-git-fail` | 队列重试耗尽仍失败（含尝试次数、失败原因、当前公网地址、cpolar 状态） |

几点实现约定：

1. **风控告警走监听通知**，不新增配置项；是否真的推送仍由 `notice.enabled`、`notice.minLevel` 和各渠道的 `notice.<channel>.types` 决定。房间级告警以房间标识做冷却作用域，不同房间互不压制；平台级降频以 `risk-slowdown-<平台>` 做作用域，每个平台在一个降频周期内只推一条，不会按房间刷屏。
2. **只在「新进入」时告警**：暂停期间继续命中不会重复推，恢复时补一条 INFO，形成闭环。
3. **内网穿透由守护线程巡检**：每 20 秒看一次进程状态与 Git 失败时间。主动 `stop()`（面板停止、程序退出）不告警，只有自行退出才报；启动即失败（例如 `exePath` 不存在）也会报。
4. cpolar 相关告警在当前环境没配置 `cpolar.setting` 时不会出现——`CpolarToolStarter` 本来就会跳过启动。


## 接口鉴权与远程访问

控制台支持两种访问形态，鉴权统一收敛成三级令牌：

| 形态   | 前端位置                              | 鉴权方式                                     |
| ---- | --------------------------------- | ---------------------------------------- |
| 本地直连 | 后端自带页面 `http://127.0.0.1:8005/`   | `Authorization: Bearer <令牌>`（页面自动换取）     |
| 跨站远程 | GitHub Pages / 任意静态托管 + cpolar 域名 | `Authorization: Bearer <令牌>`（浏览器会拦截第三方 Cookie，不能依赖 Cookie） |

两种形态走的是同一套令牌，没有"同源靠 Cookie"的特殊路径：早期 `client-info/index` 会下发 `_sid/_cid/_token` 会话 Cookie 作为同源兜底，但那份额外令牌没有实际消费者，每次下发还会往令牌注册表塞一条 `typ` 为空的记录，现已整条下线（端点保留、直接回 `200`，仅为兼容浏览器缓存的旧脚本）。

`js/client-info.js` 是**纯埋点脚本**：页面加载时采集一次访问者信息并上报，不对外暴露任何函数或命名空间，也不做会话续期、令牌签发之类的第二件事。

埋点写入端只开一个口子：`POST client-info`（路径精确匹配，带不带结尾斜杠都行）。它按 IP 限流 `server.api.clientInfoPerMinute`（默认 60 次/分钟），请求体超过 `server.api.clientInfoMaxBytes`（默认 16384 字节）直接回 `413` 且不入日志；`GET client-info` 返回 `405`，`client-info/任意子路径` 走"接口路径不存在"，都不会写日志。各字段另有长度上限（`cid` 64、标题 200、URL 512、系统/浏览器等 64），避免一条记录写进几十 KB 撑坏日志与报表。

**三级鉴权**

| 级别           | 访问凭证  | 凭怎么拿                                     | 覆盖接口                                     |
| ------------ | ----- | ---------------------------------------- | ---------------------------------------- |
| 公开 `PUBLIC`  | 不需要令牌 | —                                        | 页面/脚本/皮肤、`action/token`、`action/auth`、`client-info`（埋点，仅 `POST`） |
| 普通 `NORMAL`  | 普通令牌  | `action/token` 公开签发，无需秘钥                 | `info/getThread`（线程池与监听上限）、`api/rooms`（返回体自动脱敏）、`api/videoParsing`（抖音作品解析）、`action/refresh`、`action/parseDouYinLink` |
| 私密 `PRIVATE` | 秘钥令牌  | `action/challenge` + `action/auth?v=2`（挑战-响应）用操作秘钥换取 | `action/*` 写操作（监听/录制/新增/删除/设置/浏览器/退出）、`fileRes/*`、`room-recycle/*`、`client-info/log`、`config/*` |

秘钥令牌也能访问普通接口；普通令牌访问私密接口一律 403。页面本身可公开分享，陌生人拿到普通令牌即可看实时面板，但敏感字段已脱敏。

**令牌怎么来的**

1. 普通令牌：`GET action/token` → `{token, type:"public", expireSec, expireAt}`，有效期 `server.auth.publicTokenExpireSec`（默认 1800 秒），按来源 IP 限流 `server.api.publicTokenPerMinute`（默认 30 次/分钟，`0` 为不限）；
2. 秘钥令牌（v2 挑战-响应，秘钥不出浏览器）：`GET action/challenge` 取一次性 nonce（30 秒有效、用后即焚）→ 本地算 `proof = hex(HMAC-SHA256(秘钥, nonce + "." + ts))` → `GET action/auth?v=2&nonce=&ts=&proof=`，响应只给掩码令牌 `tokenMasked`（`base64(令牌 XOR keystream)`，keystream 由 `HMAC-SHA256(秘钥, nonce + ".tk." + i)` 派生），前端用同一把秘钥解回 `{type:"api", expireSec, expireAt}`。有效期 `server.api.expireSec`（默认 7200 秒），按来源 IP 限流 `server.api.secretTokenPerMinute`（默认 10 次/分钟，`0` 为不限）。老式 `GET action/auth?actionKey=<设备标识ID>` 会明文暴露秘钥，为兼容老页面/老脚本默认仍放行（`server.auth.allowLegacyActionKey`，默认 `true`），确认无老客户端后可置 `false` 关掉；
3. 两种令牌都由 `JWT` 签发，前端缓存在 `localStorage`（跨页面、跨标签页共享），接口调用剩不足 60 秒、文件 URL 剩不足 5 分钟才续期；
4. 续期前先在 `localStorage` 抢一把软锁（`lmr.api.renewLock.<kind>`，TTL 15 秒），抢到才真的去签发，抢不到就最多等 4 秒读取别的标签页刚写进来的令牌，避免多开几个页面各自签一份、把签发限流和注册表挤爆；
5. 普通接口用普通令牌访问，失败/被拒时自动升级秘钥令牌；私密接口弹「操作验证」输入框，用刚输入的秘钥换取秘钥令牌（同一把秘钥不会重复弹框）；
6. `img` / `video` / `<a>` 这类无法带请求头的地址（如录制文件下载），用查询参数 `token=<令牌>` 携带，录制文件需要秘钥令牌。

**令牌载荷与吊销**

令牌是 HS256 签名的 JWT，签名密钥为设备唯一 ID，载荷只有：`typ`（`api` / `public`）、`jti`（令牌唯一标识）、`ver`（令牌版本）、`exp` / `iat` / `nbf`、`iss`。没有用户身份，权限级别完全由 `typ` 决定。

- **吊销全部（踢所有设备下线）**：`POST action/revokeAllTokens`，令牌版本 +1，此前签发的普通/秘钥令牌全部立即失效（包括发起请求的这台浏览器，需要重新输入操作秘钥）；`GET action/tokenStatus` 可看当前版本、有效令牌数、已吊销数。
- **令牌列表（吊销前先看有哪些）**：`GET action/tokenList?limit=100`，返回 `{version, currentJti, list:[{jti, typ, ver, iat, exp, ip, ua, revoked, expired, staleVersion, leftSec}]}`，按「有效优先 + 新签发在前」排序，只给元信息、不返回令牌本体。签发记录最多保留 300 条（普通令牌签发频繁，超出按先过期先淘汰），过期后还多留 1 小时便于核对。
- **单点失效**：`POST action/revokeToken`，参数 `jti`（可选）与 `exp`（可选，秒级时间戳，不填按 2 小时兜底），只让该令牌失效，其它设备不受影响；不传 `jti` 时吊销「本次请求携带的令牌」，可用来做「退出当前设备」。页面底部「令牌管理」会直接列出已签发令牌（类型/来源 IP/UA/剩余时间），点行内「吊销」即可，列表里没有的旧令牌可在「手动吊销」里粘贴 jti。列表上方有搜索框（按 jti / IP / UA / 类型过滤），并默认只显示还能用的令牌——已吊销、已过期、旧版本的记录要点「含已失效」才会列出来。
- 状态存在程序目录的 `token-registry.json`（`{"version":N,"revoked":{"<jti>":<exp>},"issued":[...]}`），重启后依然生效；签发登记走 2 秒合并落盘，避免每个令牌都写一次文件；写盘失败时退化为内存态，接口不报错。
- **自动清理（按需启停）**：`CronTask` 每 5 分钟跑一次（`0 0/5 * * * ?`），清掉已过期的 jti、过期超 1 小时的无用签发记录。任务不是常驻的：注册表里没有记录时根本不启动，第一次签发/吊销才懒加载；表被清空后任务自己 `stop()`，下次有令牌再拉起。清理只在真的移除记录时才写盘，没有变化就不产生 IO。令牌校验路径（`isRevoked`）只做一次 map 查询，不做清理、不碰 IO。
- 升级前签发的旧令牌没有 `jti` / `ver` 字段，按 `ver=0`、不可单点吊销处理，仍然可用，直到第一次「吊销全部」。

**IP 黑名单**

被拉黑的来源无法获取令牌：`action/auth`（秘钥令牌）和 `action/token`（普通令牌）在签发前先查黑名单，命中直接返回 `code=1`，不会发出任何令牌。

- `GET action/ipBlacklist` → `{selfIp, stats:{count,total,max,persisted,...}, list:[{rule, reason, createdAt, expireAt, addedBy, permanent, expired, leftSec}]}`，秘钥接口；
- `POST action/addIpBlacklist`，参数 `ip`（必填）、`minutes`（可选，0 或空=永久）、`reason`（可选，备注），秘钥接口，记操作日志；
- `POST action/removeIpBlacklist`，参数 `ip`，秘钥接口，记操作日志；
- 规则支持精确 IP（`1.2.3.4`）、通配（`192.168.1.*`）、IPv4 网段（`10.0.0.0/8`）；IPv6 支持精确与通配，不做前缀计算。
- 回环地址（`127.x`、`::1`）永远不会被拦截，防止在面板上把自己锁死；把当前 IP 拉黑时面板会额外确认并提示可能拿不到新令牌。
- 最多 500 条规则，到点自动清理；状态落在程序目录的 `ip-blacklist.json`，重启后仍生效。清理同样由 `CronTask` 每 5 分钟跑一次（`0 0/5 * * * ?`），并且**按需启停**：黑名单为空时不启动，第一次拉黑才拉起，解到空（或到期清空）后任务自动 `stop()`；只有真的移除规则时才写盘。`isBlocked` 只做内存匹配，命中判断还会按 `expireAt` 跳过到期规则，即使清理还没跑也不会误伤。
- 注意：黑名单只拦「发牌」这一步，**已经签发的令牌仍可用到自然过期**。要立刻踢干净，先拉黑再「吊销全部」。

**本地存储键**

| 键                                        | 说明                        |
| ---------------------------------------- | ------------------------- |
| `actionKey`                              | 操作秘钥（设备标识 ID），勾选「记住秘钥」后写入 |
| `lmr.api.pubToken` / `lmr.api.pubTokenExp` | 普通令牌及其到期时间戳（毫秒）           |
| `lmr.api.secretToken` / `lmr.api.secretTokenExp` | 秘钥令牌及其到期时间戳（毫秒）           |
| `lmr.api.token` / `lmr.api.tokenExp`     | 旧版单一令牌键，读取后自动迁移为秘钥令牌      |

**接口侧规则**

- 鉴权失败返回 `403` + JSON 提示（私密接口提示需要秘钥令牌，普通接口提示可调用 `action/token` 获取）；前端收到 403 会自动换令牌并重试一次，仍失败才提示；
- 签发接口被限流返回 `429` + `Retry-After`，前端直接给出「令牌签发过于频繁，请 N 秒后再试」，不会拿同一个秘钥反复重试（重试只会继续撞限流）；
- 服务端按顺序尝试：`Authorization: Bearer` → `?token=`，任一通过即放行（`_token` Cookie 通道已下线）；
- `api/rooms` 匿名/普通令牌访问时自动脱敏（剔除录制路径、平台 Cookie、通知地址），只有秘钥令牌返回全量；`api/videoParsing`（抖音作品解析）需要普通令牌，按来源 IP 限流（`server.api.parsePerMinute`，默认 3 次/分钟，超限返回 `429` + `Retry-After`）；
- `info/speedTest` 是带宽测速，**私密接口**（只认秘钥令牌）：不带参数只回上次结果（组件徽标轮询用，不产生流量），`?run=true` 才在本机多连接下载公网静态文件并返回推荐画质；按来源 IP 限流 `server.api.speedTestPerMinute`（默认 6 次/分钟），同一时刻只允许一个测速在跑；
- 跨域响应已放开 `Authorization`、`Range` 请求头与 `Content-Range`、`Content-Length` 等响应头，录制文件的分片下载/断点续传在跨站下同样可用；`OPTIONS` 预检直接返回 `204`；
- 退出接口 `action/exit` 是私密接口，只认秘钥令牌，不再额外校验 `actionKey` 参数，避免令牌泄露后被人远程关停；
- `action/parseDouYinLink?shareLink=` 会对解析结果做校验：入参是纯数字时直接原样返回并提示「已是直播间号」；启动无头浏览器跳转后，只有最终地址命中 `live.douyin.com/{数字}`（或本身是纯数字）才回填房间号，否则返回 `code=1` 并说明返回内容，不会把普通网页地址当房间号写入；
- `/proxy` 流媒体代理拒绝远程客户端访问内网/本机地址（本机请求不受限），避免被当作内网探测跳板。

**配置接口加密**

- 系统配置面板默认走 `POST /config/rawEncrypted`、`POST /config/saveEncrypted`：前端每次生成一次性 AES-256-GCM 密钥，用 `GET /config/crypto` 返回的 RSA-2048 公钥（RSA-OAEP/SHA-256）包装后上传；配置正文只以 AES 密文传输，响应也用同一把 AES 密钥加密。
- RSA 密钥对每个进程启动重新生成，私钥只保存在服务端内存；服务重启后前端会自动重新获取公钥。
- 浏览器加密依赖 Web Crypto，需要 `https://` 或 `localhost` 安全上下文。用普通 HTTP 内网 IP 打开时，面板会明确提示并让用户确认后才回退到旧 `/config/raw`、`/config/save` 明文接口；建议正式使用配 HTTPS。
- 旧的明文接口保留用于兼容脚本/旧前端，但不要把含邮箱授权码、机器人 token、平台 Cookie 的配置通过不可信网络直接调用明文接口。

**部署到 GitHub Pages 的用法**

把 `index.html`、`js/`、`css/`、`fonts/`、`img/` 上传到 Pages 仓库，用下面任一方式指向后端：

```
https://你的用户名.github.io/项目名/?url=https://xxxx.cpolar.cn
https://你的用户名.github.io/项目名/?redirect=<配置键>
```

`?redirect=` 会读取 `LiveMonitoringRecordingPage/redirect/json/config.json` 中的 `redirectUrl`（缓存 10 分钟），适合 cpolar 免费版域名会变的情况；只换 `redirectUrl` 就能让所有页面跟着切换。

## 配置说明

全局配置为 `xxxr.setting`（放在 jar 同目录，`key=value` 结构，`#` 为注释，支持 `\uXXXX` 转义）。**配置在启动时加载，修改后需重启程序生效。**

> 图例：标 **✅ 必填** 的三项由程序启动时强校验，缺失或为空会直接启动失败；其余项留空/删除即走默认值。

```properties
# 监控平台服务端口，占用自动累加
server.monitor.port=8005
# [必填] 运行模式：COMMAND-命令行交互（单房间），FILE-读取监听文件（多房间）
server.runMode=FILE
# 单实例运行：true=同一目录只允许开一个，重复启动会提示并打开已有实例面板；false=允许同时开多个
app.singleInstance=true
# 微信客户端通用对象（默认仅开播 / 下播；可用 notice.weChat.types 调整）
#notice.weChat.target=文件传输助手
# 息知通知地址（默认仅开播 / 下播；可用 notice.xiZhi.types 调整），多个地址用逗号分隔
#notice.xiZhi.url=https://xizhi.qqoq.net/***.send
#notice.xiZhi.url=https://xizhi.qqoq.net/***.channel
# 是否转换录制的视频（需要配置 ffmpeg）
record.FlvToMp4=true
# [必填] 录制类型：JAVA-使用 java 编写的录制，FFMPEG-使用 ffmpeg 工具录制
record.type=FFMPEG
# 抖音清晰度：直接按接口返回的分辨率/帧率/码率自动选最高，不写死档位名
# 录制画质：HIGH=最高 / MIDDLE=中等 / LOW=最低，房间设置里可单独覆盖
#record.quality=HIGH
# ffmpeg 的路径
record.ffmpegPath=bin/ffmpeg.exe
# [必填] 激活凭证文件路径，默认 xxxr-activation.lic
activation.filePath=xxxr-activation.lic
# 试用天数不写即默认 7 天；需要调整时才加下面这行
#activation.trialDays=7
# 是否循环监听直播（直播结束后，重新监听）
record.isLoop=true
# 是否开启弹幕记录（抖音 / B站）
record.openSubtitle=true
# 监听间隔时长（秒）
monitor.delayIntervalSec=30
# 是否隐藏监听浏览器
#monitor.browser.headless=false
# 直播开始时触发的快捷键(小写，多个组合之间逗号分割，例：alt+tab,ctrl+s)
living.start.shortcut=
# 直播结束时触发的快捷键
living.end.shortcut=
# B站 Cookie，也可以指定文本文件 file:cookie/Bili.cookie
Cookie.Bilibili=
# 抖音 Cookie
Cookie.DouYin=
# 快手 Cookie
Cookie.KuaiShou=
# ===== 场次与指标存储（历史页）=====
storage.enabled=true
storage.path=data/live-storage.db
storage.sampleIntervalSec=30
storage.retentionDays=180
# ===== 告警推送（多渠道）=====
notice.enabled=true
notice.minLevel=INFO
notice.cooldownSec=600
notice.dailyLimit=200
# 留空=配了哪个地址就推哪个；可选 xizhi,wecom,dingtalk,feishu,webhook,bark,mail,wechat
#notice.channels=
# ===== 通知类型路由 =====
# 三类：system=系统通知，monitor=监听通知，live=直播通知
# 每个渠道可接收一种或多种类型，逗号分隔；不写/留空使用默认值
# 默认：息知、微信客户端只收 live；其他渠道三类全收
#notice.xiZhi.types=live
#notice.weChat.types=live
#notice.wecom.types=system,monitor,live
#notice.dingtalk.types=system,monitor,live
#notice.feishu.types=system,monitor,live
#notice.webhook.types=system,monitor,live
#notice.bark.types=system,monitor,live
#notice.mail.types=system,monitor,live
# 各渠道地址（配置即启用；xizhi / wechat 默认只收直播通知）
#notice.dingtalk.webhook=
#notice.dingtalk.secret=
#notice.wecom.webhook=
#notice.feishu.webhook=
#notice.bark.url=
#notice.webhook.url=
#notice.webhook.token=
#notice.mail.host=smtp.qq.com
#notice.mail.port=465
#notice.mail.ssl=true
#notice.mail.username=
#notice.mail.password=
#notice.mail.to=
# 微信搜索时跳过「搜一搜」等非联系人条目的次数（0-5）
#notice.weChat.searchSkip=1
# ===== 录制健康检查 =====
record.health.enabled=true
record.health.intervalSec=60
record.health.startupTimeoutSec=180
record.health.stallWindowSec=180
record.health.stallMinBytes=65536
record.health.autoRestart=true
record.health.diskFreeGb=5
record.health.errorLimit=3
record.health.errorWindowSec=600
# ===== 弹幕连接健康检查 =====
danmaku.health.enabled=true
danmaku.health.intervalSec=60
danmaku.health.startupTimeoutSec=120
danmaku.health.stallWindowSec=600
danmaku.health.autoReconnect=true
# ===== 监听刷新健康检查 =====
refresh.health.enabled=true
refresh.health.intervalSec=60
refresh.health.failureLimit=3
refresh.health.stallTimeoutSec=180
# 模板未包含、代码仍支持的可选项，需要时手动添加
#monitor.maxMonitorThreads=10
#server.api.expireSec=7200
```

| 配置                                       |  必填  | 默认                                       | 说明                                       |
| ---------------------------------------- | :--: | ---------------------------------------- | ---------------------------------------- |
| `server.runMode`                         |  ✅   | `COMMAND`                                | 运行模式，枚举 `COMMAND` / `FILE`。多房间文件监听必须为 `FILE`，否则只监听单个房间 |
| `record.type`                            |  ✅   | 无                                        | 录制类型，枚举 `JAVA` / `FFMPEG`（**大写**，不是 0/1） |
| `record.quality`                         |  —   | `HIGH`                                   | 录制画质，枚举 `HIGH`（最高）/ `MIDDLE`（中等）/ `LOW`（最低）：取清晰度排序的对应档位（中等取中间档），房间设置里可单独覆盖 |
| `activation.filePath`                    |  ✅   | `xxxr-activation.lic`                    | 激活凭证路径；凭证与设备绑定，文件存在但过期/损坏会导致启动校验不通过（不会退回试用） |
| `activation.trialDays`                   |  —   | 7                                        | 首次使用试用天数；激活文件缺失时生效，0 或负数表示不开放试用          |
| `server.monitor.port`                    |  —   | 8005                                     | 可视化控制台端口，范围 1-65535，占用时自动向后累加            |
| `app.singleInstance`                     |  —   | true                                     | 单实例运行；`true` 时同一目录重复启动会直接打开已运行实例的面板并退出，`false` 允许同时跑多个（锁文件为 `logs/instance.lock`，进程退出自动释放） |
| `record.FlvToMp4`                        |  —   | true                                     | 录制结束转 MP4，需 `record.ffmpegPath` 可用       |
| `record.ffmpegPath`                      |  —   | `bin/ffmpeg.exe`                         | FFmpeg 可执行文件路径                           |
| `record.isLoop`                          |  —   | true                                     | 下播后是否重新等待下一场                             |
| `record.openSubtitle`                    |  —   | true                                     | 是否开启弹幕记录，抖音 / B站有效                       |
| `monitor.delayIntervalSec`               |  —   | 20                                       | 轮询间隔秒数，须 ≥10                             |
| `monitor.browser.headless`               |  —   | true                                     | 是否隐藏监听浏览器，排查取数问题时设为 `false`              |
| `storage.enabled`                        |  —   | true                                     | 是否把场次、在线采样、录制产物写入本地 SQLite；关闭后历史页为空，录制不受影响 |
| `storage.path`                           |  —   | `data/live-storage.db`                   | 数据库文件路径，相对路径按程序工作目录解析，首次开播自动建库           |
| `storage.sampleIntervalSec`              |  —   | 30                                       | 在线人数采样最短间隔（秒），避免监听间隔很短时把库写爆              |
| `storage.retentionDays`                  |  —   | 180                                      | 采样点保留天数，`0` 或负数表示永久保留；场次与录制记录长期保留        |
| `notice.enabled`                         |  —   | true                                     | 告警总开关；关闭后只写本地日志与托盘，不向任何外部渠道推送            |
| `notice.minLevel`                        |  —   | INFO                                     | 最低推送级别，枚举 `INFO` / `WARN` / `ERROR`；开播、下播属于 INFO，只想收故障改成 `WARN` |
| `notice.cooldownSec`                     |  —   | 600                                      | 同一条告警（同房间、同类型）的冷却秒数，`0` 表示不冷却            |
| `notice.dailyLimit`                      |  —   | 200                                      | 单进程每天最多推送条数，`0` 表示不限                     |
| `notice.channels`                        |  —   | 空                                        | 渠道白名单，逗号分隔：`xizhi,wecom,dingtalk,feishu,webhook,bark,mail,wechat`；留空表示配了哪个地址就推哪个 |
| `notice.<channel>.types`                 |  —   | xizhi/wechat=`live`，其余=`system,monitor,live` | 每个渠道接收的通知类型，逗号分隔。`system`=系统通知，`monitor`=监听通知，`live`=直播通知；支持中文名。例如 `notice.dingtalk.types=system,monitor`、`notice.mail.types=monitor,live` |
| `notice.xiZhi.url`                       |  —   | 空                                        | 息知推送地址，多个地址用逗号分隔；**默认只收直播通知**，可用 `notice.xiZhi.types` 调整 |
| `notice.weChat.target`                   |  —   | 空                                        | PC 微信自动发送的聊天对象（建议填唯一备注名或微信号）；**默认只收直播通知**，可用 `notice.weChat.types` 调整 |
| `notice.weChat.searchSkip`               |  —   | 1                                        | 微信搜索结果里跳过「搜一搜」等非联系人条目的次数，范围 0-5；实测落错条目时微调 |
| `notice.dingtalk.webhook`                |  —   | 空                                        | 钉钉群机器人 Webhook；安全设置选「加签」时再配 `notice.dingtalk.secret` |
| `notice.wecom.webhook`                   |  —   | 空                                        | 企业微信群机器人 Webhook                         |
| `notice.feishu.webhook`                  |  —   | 空                                        | 飞书群机器人 Webhook                           |
| `notice.bark.url`                        |  —   | 空                                        | Bark 推送地址，形如 `https://api.day.app/你的Key` |
| `notice.webhook.url` / `notice.webhook.token` |  —   | 空                                        | 通用 Webhook：POST JSON `{title,content,level,category,source,ts}`；token 非空时带 `Authorization: Bearer` |
| `notice.mail.host` / `port` / `ssl` / `username` / `password` / `from` / `to` |  —   | 空 / 465 / true                           | 告警邮件 SMTP；`to` 多个收件人用逗号分隔，QQ 邮箱的 `password` 填授权码 |
| `record.health.enabled`                  |  —   | true                                     | 录制健康检查总开关                                |
| `record.health.intervalSec`              |  —   | 60                                       | 检查周期（秒），最小 15                            |
| `record.health.startupTimeoutSec`        |  —   | 180                                      | 开播后录制器超过该时长仍未就绪即告警，最小 30                 |
| `record.health.stallWindowSec`           |  —   | 180                                      | 录制体积在该窗口内增长小于阈值即判定停滞，最小 60               |
| `record.health.stallMinBytes`            |  —   | 65536                                    | 判定「仍在写盘」的最小增量字节数                         |
| `record.health.autoRestart`              |  —   | true                                     | 停滞时是否自动重启录制；每场最多 3 次、间隔 5 分钟             |
| `record.health.diskFreeGb`               |  —   | 5                                        | 录制盘剩余空间告警阈值（GB），低于 1GB 自动升级为 ERROR       |
| `record.health.errorLimit` / `record.health.errorWindowSec` |  —   | 3 / 600                                  | 统计窗口内录制异常达到该次数即判定「反复异常」并告警               |
| `danmaku.health.enabled`                 |  —   | true                                     | 弹幕连接健康检查总开关                              |
| `danmaku.health.intervalSec`             |  —   | 60                                       | 检查周期（秒），最小 15                            |
| `danmaku.health.startupTimeoutSec`       |  —   | 120                                      | 开播且开启弹幕后，超过该时长仍未连上即告警，最小 30              |
| `danmaku.health.stallWindowSec`          |  —   | 600                                      | 已连接但该窗口内收不到任何数据（含心跳回复）即判定假死，最小 60        |
| `danmaku.health.autoReconnect`           |  —   | true                                     | 异常/假死时自动重连；每场最多 3 次、间隔 5 分钟。快手为轮询模式，只告警不重建 |
| `refresh.health.enabled`                 |  —   | true                                     | 监听刷新健康检查总开关                              |
| `refresh.health.intervalSec`             |  —   | 60                                       | 检查周期（秒），最小 15                            |
| `refresh.health.failureLimit`            |  —   | 3                                        | 连续刷新失败达到该次数即告警，最小 1                      |
| `refresh.health.stallTimeoutSec`         |  —   | 180                                      | 超过该时长没有一次刷新成功即告警，最小 60                   |
| `Cookie.Bilibili` / `Cookie.DouYin` / `Cookie.KuaiShou` |  —   | 空                                        | 支持 `file:xxx.txt` 文件引用，按平台分别配置           |
| `living.start.shortcut` / `living.end.shortcut` |  —   | 空                                        | 开播 / 下播触发的快捷键，小写、多个用逗号分隔（如 `alt+tab,ctrl+s`） |
| `monitor.maxMonitorThreads`              |  —   | 10                                       | 同时在监听的路数上限，1-100，模板未列出需手动添加；新增、从回收站恢复、重新开启监听都会先校验，超限直接拒绝并提示当前占用 |
| `server.api.expireSec`                   |  —   | 7200                                     | 秘钥令牌有效期（秒），模板未列出需手动添加                    |
| `server.auth.publicTokenEnabled`         |  —   | true                                     | 是否允许公开签发普通令牌；设 `false` 后普通接口也必须先换秘钥令牌    |
| `server.auth.publicTokenExpireSec`       |  —   | 1800                                     | 普通令牌有效期（秒），模板未列出需手动添加                    |
| `server.api.publicTokenPerMinute`        |  —   | 30                                       | 普通令牌签发限流：同一 IP 每分钟最多次数，`0` 为不限，模板未列出需手动添加 |
| `server.api.secretTokenPerMinute`        |  —   | 10                                       | 秘钥令牌签发限流（`action/challenge`、`action/auth`）：同一 IP 每分钟最多次数，`0` 为不限，模板未列出需手动添加 |
| `server.auth.allowLegacyActionKey`       |  —   | true                                     | 明文秘钥校验 `action/auth?actionKey=xxx` 是否放行；默认开启以兼容老页面/脚本，设为 `false` 后只认挑战-响应，秘钥不再进 URL、历史、Referer 与日志 |
| `server.api.parsePerMinute`              |  —   | 3                                        | 抖音作品解析限流：同一 IP 每分钟最多调用次数，`0` 为不限，模板未列出需手动添加 |
| `server.api.speedTestPerMinute`          |  —   | 6                                        | 带宽测速限流：同一 IP 每分钟最多测速次数，`0` 为不限           |
| `server.api.clientInfoPerMinute`         |  —   | 60                                       | 埋点上报限流（`client-info`）：同一 IP 每分钟最多次数，`0` 为不限 |
| `server.api.clientInfoMaxBytes`          |  —   | 16384                                    | 单条埋点请求体上限（字节），超限直接 `413` 且不落日志           |
| `server.speedTest.urls`                  |  —   | 空                                        | 测速源（逗号分隔的静态大文件），留空用内置镜像：腾讯云 → 华为云 → 南大 → 阿里云 → Cloudflare；填直播流无效 |
| `server.speedTest.threads`               |  —   | 4                                        | 测速并发连接数，1-8；多连接汇总才接近真实下行上限               |
| `server.speedTest.bytes`                 |  —   | 10000000                                 | 单连接最多下载的字节数，总流量约「连接数 × 该值」               |
| `server.speedTest.timeoutSec`            |  —   | 20                                       | 单次测速总超时（秒），到点按已下载数据估算                    |
| `server.speedTest.highMbps`              |  —   | 8                                        | 推荐最高画质的阈值：每路可用带宽 ≥ 该值（Mbps）              |
| `server.speedTest.middleMbps`            |  —   | 4                                        | 推荐中等画质的阈值：每路可用带宽 ≥ 该值（Mbps），再低按最低画质      |

> 浏览器上下文清理策略已改为代码内置固定值（`isPageClear=false`、`updateContextCounts=50`），不再提供配置项。

### 房间级配置（覆盖全局）

`*.room.json` 中的 `setting` 覆盖全局配置，当前格式：

> 规则：`setting` 内的四个字段是包装类型，**不写该字段就沿用全局配置**（`xxxr.setting` 的值）；只有显式写 `0` / `false` 才会覆盖全局（例如写 `"delayIntervalSec": 0` 会导致极高频轮询）。

```json
{
  "id": "172730382391",
  "name": "麦小鼠大王",
  "platform": "DouYin",
  "isAutoRecord": false,
  "isEnable": true,
  "setting": {
    "delayIntervalSec": 60,
    "isLoop": true,
    "openSubtitle": false,
    "convertFlvToMp4": true
  },
  "savePath": "【星曦向荣】直播监听工具/抖音/麦小鼠大王[172730382391]"
}
```

| 字段                         |  必填  | 说明                                       |
| -------------------------- | :--: | ---------------------------------------- |
| `id`                       |  ✅   | 直播间 ID，为空会抛出「直播ID不能为空」并跳过该文件             |
| `name`                     |  —   | 昵称，程序停止监听时自动回写为实际昵称，可留空                  |
| `platform`                 |  ✅   | 平台枚举：`DouYin` / `Bili` / `KuaiShou`，为空会导致该文件解析失败 |
| `isAutoRecord`             |  —   | 是否开播自动录制，默认 `false`                      |
| `isEnable`                 |  —   | 是否启用，默认 `true`，置 `false` 则跳过该文件          |
| `setting`                  |  ✅   | 配置对象，缺失会导致该文件运行异常并被跳过                    |
| `setting.delayIntervalSec` |  —   | 该房间轮询间隔（秒）；不填沿用全局                        |
| `setting.isLoop`           |  —   | 该房间下播后是否重新监听；不填沿用全局                      |
| `setting.openSubtitle`     |  —   | 该房间是否记录弹幕（抖音）；不填沿用全局                     |
| `setting.convertFlvToMp4`  |  —   | 该房间录制是否转 MP4；不填沿用全局                      |
| `setting.cookie`           |  —   | 该房间单独使用的 Cookie，会按 `platform` 自动写入对应平台   |
| `setting.xiZhiUrl`         |  —   | 该房间单独的息知推送地址，默认只推直播通知；故障类是否也推由全局 `notice.xiZhi.types` 决定 |
| `savePath`                 |  —   | 录制目录，程序停止时按昵称重命名目录并回写，一般无需手改             |

> 文件监听模式下程序会强制 `runMode=FILE`，房间文件中即使填了 `COMMAND` 也会被改回 `FILE`。

## 常见问题

**升级打包时提示 jar 被占用**
程序正在运行，jar 文件被 JVM 锁定。先在网页点「退出程序」（或调用 `action/exit`），必要时 `taskkill /f /im javaw.exe`，再执行打包。

**提示激活失败或凭证无效**
`xxxr-activation.lic` 与设备绑定，换机、重装系统都会失效；确认文件与 jar 同目录，或检查 `activation.filePath` 配置。若还没有凭证，删掉（或改名）lic 文件后重启即可进入试用期。

**试用期结束提示**
试用天数由 `activation.trialDays` 控制（默认 7 天）。试用记录在工作目录 `xxxr-trial.dat`、用户目录 `.xxxr-trial.dat`、`%ProgramData%\XingXiXiangRong\LiveMonitoringRecording\xxxr-trial.dat` 和注册表（`HKCU\Software\JavaSoft\Prefs`）各存一份，取最早的首次使用时间，删掉单份不会重置试用。

提醒方式：试用期内每次启动提示剩余天数；剩 3 天以内（含 1 天）文案升级为催激活，并每小时自检一次、每天最多提醒一次；到期当天提醒"重启后将无法启动"，但不会打断正在运行的监听，到期后不再允许新增监听、重启监听和开启新的录制。

**可视化界面打不开**
默认 8005 起，端口被占用会自动向后累加，请以启动日志里的实际端口为准；确认防火墙未拦截，或改用 `http://127.0.0.1:端口`。

**监控界面提示操作秘钥错误**
秘钥即**设备标识 ID**，用 `ActivationUtil` 生成的值，注意区分大小写。

**取不到直播状态 / Cookie 失效**
登录态过期是常见原因。重新执行 `LoginMain DouYin|Bili|KuaiShou`（或对应的 `DouYinLogin` / `BiliLogin` / `KuaiShouLogin`）更新 Cookie；文件写入后无需改 `xxxr.setting`，正在运行的监听下一轮自会从 Cookie 池取到新值。

**录制文件为 0 字节或没有画面**
先检查 `record.type`：`FFMPEG` 需要 `record.ffmpegPath` 指向可执行文件；没有 ffmpeg 的环境改成 `JAVA` 用原生录制。同时确认直播确实在推流。

**弹幕里没有送礼信息**
需要配置抖音账号 Cookie，未登录只能拿到聊天、点赞等公开消息。

**退出后仍有 ffmpeg 进程**
必须走网页「退出程序」或 `action/exit` 接口（内部会先停录制再退出）；直接杀 JVM 会留下子进程，可手动结束 `ffmpeg.exe`。

## 目录结构

```
├─ bilibili-start   [B站监控录制模块]
├─ douyin-start     [抖音监控录制模块]
├─ kuaishou-start   [快手监控录制模块]
├─ live-common      [公共模块，包含核心功能、告警与健康检查工具类]
├─ live-storage     [场次、在线采样与告警的 SQLite 存储层]
├─ browser-utils    [浏览器模块，以浏览器模拟请求]
├─ douyin-fetcher   [抖音直播弹幕模块，获取抖音直播弹幕]
├─ live-monitor-record [主程序模块，集成所有平台功能]
├─ common-libs      [通用基础设施：配置注入 / JMX / 缓存 / 任务队列]
├─ cpolar-tool      [内网穿透工具封装，公网访问可视化界面]
├─ activation-tool  [激活码生成工具，不参与主程序运行]
├─ smart-video-frame-extractor [视频抽帧分析工具，独立使用]
├─ image/           [README 配图与架构图]
├─ bin/             [ffmpeg、cpolar 等外部可执行程序]
└─ room/            [直播间监听文件目录（*.room.json）]
```

更多细节见 [说明文档](instructions.md)。

## 开发者信息

- **作者**：ZhangHeng0805（星曦向荣）
- **项目地址**：[Gitee 仓库](https://gitee.com/ZhangHeng0805/LiveMonitoringRecording) | [GitHub 仓库](https://github.com/ZhangHeng0805/LiveMonitoringRecording)
- **演示视频**：[bilibili](https://www.bilibili.com/video/BV1nPC4zqE8g/) | [抖音](https://www.douyin.com/video/7717946099394219314)
- **交流 QQ 群**：573648936 ![573648936](image/4a074f80d4f2ed6935e084f768857458.jpg)
