# android_autopilot_app

文中的联调设备地址均为文档示例，实际连接时使用本机网络地址。

手机端高德导航数据采集 App 与车端接收/预览工具。手机采集相机、GNSS、IMU（含 heading/roll/pitch 姿态）和高德导航数据，经 Wi-Fi 或 USB（ADB 通道）发给 Windows 车端；车端接收落盘，并可用与手机同一个 Web 面板回放查看。

设计细节见 [docs/设计文档.md](docs/设计文档.md)。

## 当前状态

| 项目 | 状态 |
| --- | --- |
| Android 工程编译 | 通过，`app-debug.apk` 约 52 MB，含 arm64-v8a 与 x86_64 |
| 桌面预览（共享 Web 面板） | 通过，Edge 无头截图确认相机、曲线、状态、路径均渲染 |
| 车端接收 + 模拟发送 | 通过，IMU/GNSS/NAVI/ROUTE/IMAGE 五类帧 CRC 解码、落盘、首帧 PGM 还原 |
| Android 模拟器（API 33 x86_64） | 通过：App 启动、WebView 共享面板、虚拟相机 5 Hz 手动曝光、IMU/GNSS 注入、UDP/TCP 发送、接收落盘与回放 |
| 高德算路与诱导 | 通过：新 key（包名 `com.autopilot.sdk`）算路成功 243 点、19572 m，`startNavi(GPS)` 进入导航，移动定位时 `NaviInfo` 持续回调，ROUTE/NAVI 帧已落盘 |
| 导航界面与导航功能 | 通过（模拟器与真机）：`NaviActivity` + `AMapNaviView` 地图、地点搜索（联想与 POI）/地图选点/历史、可收起规划面板与路线全览、多方案列表与切换、GPS/模拟导航/巡航、暂停/继续/结束、手动重算、车道与语音文本回调、NAVI_STATE/NAVI_AUX 帧落盘与回放；已移除导航页手动输入经纬度规划，数据页已移除经纬度算路与全局路径卡片 |
| 真机运行（HUAWEI NOH-AN00，Android 10 API 29，USB 调试） | 通过：无标题栏竖屏单列卡片数据页、启动/停止采集、相机 1280×720 自动曝光约 4.5–4.6 帧/s 经 TCP 落盘、IMU 节流后实测约 100.0 Hz、GNSS 约 1 Hz、ATT 旋转矢量；导航页新规划卡片算路返回 3 方案并切换，模拟导航、暂停/继续、重算、结束导航全流程通过；同网 Wi-Fi 直连 PC（192.0.2.2）验证 UDP 小帧（IMU 平均 98–100 帧/s、NAVI_STATE、STATUS 1 Hz）与 TCP 图像（4.4 帧/s、约 3.9 MB/s、丢 0），算路返回 ROUTE 与 ROUTE_STEPS 分段元信息；模拟导航下 NAVI/NAVI_AUX 帧落盘并解码出车道、路口放大宽高（500×320）与 TTS 文本，数据页显示路口放大图；TTS 引擎连接成功（ready=true） |
| 电脑端实时接收软件（Tkinter） | 通过：`python tools/pc_receiver.py --self-test` 回环收发 9 类帧并校验 PONG、解码字段与落盘文件，输出 `self-test ok: 9 frames recorded, image 64x48, route 10 pts, steps 2`；本机回放图像 5 Hz、IMU、GNSS/NAVI 1 Hz、ROUTE/ROUTE_STEPS、NAVI_STATE/NAVI_AUX、STATUS 帧并用 PrintWindow 抓图核对，顶栏、相机、路径与自车、导航反馈、传感器曲线、链路统计均正常显示，无裁切或重叠 |
| 电脑端真机联调（地图底图与自车位置） | 通过：手机 192.0.2.8 直连 PC 192.0.2.2，PC 接收 IMU 约 99 帧/s、图像约 3–4.6 帧/s、NAVI 约 1 帧/s、STATE/AUX 变化时、ROUTE/ROUTE_STEPS 约 0.5 帧/s（重发），PING/PONG 正常、坏帧 0；全局路径卡片叠加高德栅格瓦片底图并与路线对齐；模拟导航时橙色“自车”标记位于路线起点附近并随 NAVI 剩余距离更新，导航反馈显示当前路→下一路、本段/全程剩余、车道、语音文本 |
| 手机 APK 图标 | 通过：由 `assets/ico.ico` 生成 `res/mipmap-mdpi..xxxhdpi/ic_launcher.png`（48/72/96/144/192），`AndroidManifest` 设置 `android:icon` 与 `android:roundIcon`；`gradle assembleDebug` 通过，`aapt dump badging` 显示五档 `application-icon-*` 指向 `res/mipmap-*/ic_launcher.png`，`adb install -r` 安装成功 |
| 图像彩色化与延迟优化 | 通过（已安装新 APK）：手机改发 1280×720 彩色 JPEG（fmt=2，质量 70）；图像发送队列 8→1 帧，TCP 收发缓冲 1 MB→256 KB；电脑端刷新 50 ms（20 Hz）并支持 fmt=2 彩色解码，相机左下角显示延迟读数。真机实测 PC 彩色画面 4.4–4.9 帧/s，延迟读数 71 ms（启动 10 s）与 141 ms（约 30 s 时）；录制 58 帧图像单帧 15,446–15,610 B（室内纯色场景）、平均 15.51 KB，约 0.5 Mbps；用户时钟对照旧版灰度链路延迟约 2.38 s |
| ROS 2 与 Foxglove 输出 | 通过（本机回环模拟帧与手机实时数据）：`tools/ros2_bridge.py` 在 `ros2_lyrical` 环境发布 10 个 `/phone/*`、`/phone_bridge/*` ROS 2 话题，并内嵌 Foxglove WebSocket 服务（默认 `127.0.0.1:8765`）；导航与诊断话题使用 `ros2_ws/src/phone_msgs` 自定义消息（NaviInfo、NaviState、NaviAux、RouteStep、RouteMeta、PhoneStatus、StatCount、BridgeStats），图像/IMU/GNSS/路径使用 `sensor_msgs`、`nav_msgs` 标准消息；`ROUTE` 与 `ROUTE_STEPS` 在桥接节点按 path_id/revision 合并为 `/phone/navigation/route_meta`；`rclpy` 订阅端收到全部字段，事件类话题经桥接缓存周期重发 |

## 交付结构

```
android_autopilot_app/
├── README.md                       本文件
├── .env                            高德 key（已 ignore，不提交）
├── .env.example                    环境变量模板
├── docs/
│   ├── 设计文档.md                  架构、协议、标定、风险与实现说明
│   └── 过程记录.md                  真机调试、验证与文档更新记录
├── shared/
│   └── panel.html                  手机与桌面共用的唯一一份界面（HTML/CSS/JS）
├── android/
│   ├── build.gradle / settings.gradle / gradle.properties / local.properties
│   ├── keystore/amap.keystore      签名（已 ignore）
│   └── app/
│       ├── build.gradle            构建时读取 ../.env，注入高德 key，打包 shared/
│       ├── libs/navi-3dmap-9.8.3_3dmap9.8.3.jar   高德导航 SDK（已 ignore，含 arm64）
│       ├── libs/amap-search-9.8.1.jar             高德搜索 SDK（已 ignore）
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── res/mipmap-*/ic_launcher.png       启动图标（由 assets/ico.ico 生成的 48–192 px 五档）
│           ├── assets/Localizable/servers/        搜索 SDK 主机配置 Localizable.url
│           └── java/com/senseauto/amapapp/
│               ├── MainActivity.java      WebView 数据页 + AndroidBridge 原生桥
│               ├── NaviActivity.java      原生导航页（AMapNaviView、地点搜索、目的地、方案、可收起面板、操作）
│               ├── CaptureService.java    前台服务、曲线历史、JSON 快照
│               ├── CameraCollector.java   主摄 1280×720 彩色 JPEG 5 Hz（fmt=2）+ 彩色预览
│               ├── GnssCollector.java     原生 GPS_PROVIDER WGS-84 1 Hz
│               ├── ImuCollector.java      加速度/陀螺/磁力/旋转矢量 + 姿态（约 100 Hz 节流）
│               ├── InsTracker.java        手机端轻量 INS：GCJ-02 定位观测 + IMU 航向/速度 50 Hz 递推
│               ├── AmapCollector.java     进程级导航核心：算路、多方案、诱导、车道、路口、语音、重算
│               ├── NetTransport.java      UDP/TCP 发送、PING/PONG 对时
│               ├── Protocol.java          帧编码与 CRC32
│               └── TimeSource.java        单调时钟统一打戳
└── tools/
    ├── pc_receiver.py              电脑端实时接收界面（Tkinter）：接收并实时显示图像、传感器与导航反馈，可选录制
    ├── ros2_bridge.py              手机帧转 ROS 2 话题并内嵌 Foxglove WebSocket 服务（运行于 ros2_lyrical 环境）
    ├── start_ros2.ps1              启动 ros2_bridge.py 的 PowerShell 脚本（加载 ROS 2 与 ros2_ws）
    ├── stop_ros2.ps1               停止 ros2_bridge.py 与 ros2 daemon 的 PowerShell 脚本
    ├── run_ros2_bridge.ps1         旧启动入口，转发到 start_ros2.ps1
    ├── adb_reverse.ps1             建立/移除 ADB 通道的 adb reverse tcp:9101 映射（USB 直连时使用）
├── ros2_ws/
│   └── src/phone_msgs/            自定义 ROS 2 消息包（NaviInfo/NaviState/NaviAux/RouteStep/RouteMeta/PhoneStatus/StatCount/BridgeStats）
    ├── receiver.py                 车端 UDP/TCP 接收、解码校验、落盘、统计（pc_receiver 复用其解码与 Recorder）
    ├── mock_sender.py              无手机时的协议自测发送端
    ├── make_demo.py                生成 8 秒示例录播
    └── desktop_preview.py          本地 HTTP 服务 + 共享面板浏览器预览
```

## 系统与数据流

```
                  ┌─────────────────────────────────────────────────────┐
                  │                  手机（Android App）                 │
                  │                                                     │
                  │   shared/panel.html ◀─ WebView ─ MainActivity       │
                  │          ▲  window.updatePanel(JSON 快照, 200ms)      │
                  │          │            数据页    │ 导航按钮            │
                  │          │                     ▼                     │
                  │          │              NaviActivity                 │
                  │          │              AMapNaviView（原生导航页）    │
                  │          │                     │ 读状态/操作          │
                  │          │                     ▼                     │
                  │   AmapCollector（进程级单例）                        │
                  │    算路/多方案/诱导/车道/路口/语音/重算                │
                  │          ▲                     │                    │
                  │          │ 挂载 NetTransport   │                    │
                  │   CaptureService                ▼                    │
                  │    ├─ CameraCollector  主摄彩色 JPEG 1280×720 5Hz    │
                  │    ├─ GnssCollector    GPS_PROVIDER WGS-84 1 Hz      │
                  │    ├─ ImuCollector     a/g/m + heading/roll/pitch    │
                  │    └─ NetTransport                               │
                  │         Wi-Fi: UDP 小帧 + TCP 图像与路径             │
                  │         ADB  : 全部帧走一条 TCP（PONG 同连接回读）    │
                  └────────────────────────┬────────────────────────────┘
                          Wi-Fi            │            USB + adb reverse
                     UDP 9100 / TCP 9101   │            TCP 9101
                                           ▼
                  ┌─────────────────────────────────────────────────────┐
                  │              车端（Windows，conda py312）            │
                  │                                                     │
                  │   tools/receiver.py                                 │
                  │    ├─ UDP 线程  IMU/GNSS/NAVI/NAVI_STATE/NAVI_AUX/   │
                  │    │            STATUS/PING → PONG                  │
                  │    ├─ TCP 线程  IMAGE/ROUTE（4 字节小端长度前缀）      │
                  │    │            ADB 通道下 IMU/GNSS 等小帧也在其中    │
                  │    └─ 校验 magic/长度/CRC32 → recordings/<run>/      │
                  │          imu.bin gnss.bin navi.bin navi_state.bin    │
                  │          navi_aux.bin image.bin route.bin            │
                  │          status.bin index.jsonl image_first.pgm      │
                  │   tools/pc_receiver.py（Tkinter 实时界面）          │
                  │    复用 receiver 解码与 Recorder，显示图像/路径/反馈  │
                  └────────────────────────┬────────────────────────────┘
                                           │ 离线回放
                                           ▼
                  ┌─────────────────────────────────────────────────────┐
                  │   tools/desktop_preview.py（本地 HTTP 127.0.0.1）    │
                  │    GET /          → shared/panel.html               │
                  │    GET /snapshot  → JSON 快照（页面每 200ms 拉取）    │
                  │    GET /cmd       → toggle / restart                │
                  └────────────────────────┬────────────────────────────┘
                                           │ 浏览器打开
                                           ▼
                        与手机端同一份 panel.html 渲染，界面一致
```

## 快速开始

依赖：Windows，Python conda 环境 `py312`（含 tkinter 与 Pillow；桌面预览用浏览器），JDK 17，Android SDK（`C:\Android`），Gradle 8.5。

### 1 电脑端实时接收软件（Tkinter）

```
python tools/pc_receiver.py                        # 打开界面，填端口后点“开始接收”
python tools/pc_receiver.py --autostart --record   # 启动即监听，并自动录制
python tools/pc_receiver.py --self-test            # 无界面回环自测
```

默认 UDP 9100、TCP 9101；顶栏显示本机 IP，手机端“车端 IP”填该地址。窗口内容：

- 顶栏：UDP/TCP 端口输入、“开始接收/停止接收”、“保存录制”复选框与录制目录（默认 `recordings`）、“浏览”按钮、状态标签（未接收/监听中/接收中）、本机 IP。
- 左列：前视相机图像（真机为 1280×720 彩色 JPEG，fmt=2；旧录播与自测的 fmt=1 灰度 Y 平面仍兼容显示；按画布比例缩放，标题栏显示分辨率、图像格式、帧率、帧号、曝光毫秒与 ISO，画布左下角叠加帧号与估算延迟）；全局路径与自车位置（高德栅格瓦片底图 + ROUTE 折线、起点/终点、自车点与航向箭头；标题栏显示 path_id、revision、坐标系、点数、总长、总时与分段数）。
  - 延迟读数：PC 用 PING 帧的 `t_mono_ns` 与接收时刻之差估算手机与电脑的时钟偏移，图像延迟 =（本机当前时间 + 偏移 − 图像曝光时间戳 `t_exp_ns`），包含曝光、拍照读取、JPEG 编码、发送队列、TCP 传输与界面刷新等待；偏移估算受一个 PING 单程时延影响（数 ms 至数十 ms）。
  - 底图：按路线包围盒与画布尺寸在 z3–z18 自动选层，向 `wprd01–04.is.autonavi.com` 请求 style=7 路网图瓦片（GCJ-02，与 ROUTE 同坐标系），后台线程下载并缓存到 `~/.cache/pc_receiver_map`，画布左下角标注“© 高德地图”；无网络或瓦片不可用时只显示路线折线。
  - 自车点：导航中/暂停且收到 NAVI 帧时，用路线几何长度减去 `path_retain_dist` 在 ROUTE 点列上插值并取线段航向，随 NAVI 回调（约 1 Hz）沿路线移动；非导航状态回退为 GNSS 位置（要求 fix=1 且位于路线包围盒扩展 50% 范围内，ROUTE 为 GCJ-02 时先把 WGS-84 GNSS 转为 GCJ-02）。
- 右列：导航反馈（状态与导航方式、方案数与已选方案、当前路→下一路、本段/全程剩余距离与时间、车道方块且推荐车道高亮、语音文本、选中路径与路口放大宽高）；传感器（IMU 加速度/角速度/姿态及姿态来源、GNSS 位置/速度/航向/精度/卫星，10 s 滚动曲线 ax 与车速）；链路与帧统计（UDP 来源、TCP 连接数、PING/PONG、坏帧、各类型最近 2.5 s 窗口速率与累计计数、手机 STATUS 文本）。
- 底栏：监听状态、端口、录制目录；停止接收后保留最后画面。

勾选“保存录制”后，每次开始接收在录制根目录下新建 `pc_YYYYMMDD_HHMMSS` 子目录，落盘文件与 `receiver.py` 相同（`imu.bin gnss.bin navi.bin navi_state.bin navi_aux.bin image.bin route.bin route_steps.bin status.bin index.jsonl`，首帧为 `image_first.jpg`（fmt=2）或 `image_first.pgm`（fmt=1））。程序启动时开启进程 DPI 感知，按系统缩放比例调整窗口尺寸、字号与画布图形。

`--self-test` 使用本机回环端口 19100/19101，发送 PING、IMU、GNSS、NAVI、NAVI_STATE、NAVI_AUX、STATUS 与 64×48 图像（经 TCP 连同 ROUTE、ROUTE_STEPS），校验 PONG 的 24 字节载荷、各类型解码字段与落盘文件，通过后输出 `self-test ok: 9 frames recorded, image 64x48, route 10 pts, steps 2` 并删除临时目录。界面上也可通过 `--udp-port`、`--tcp-port`、`--autostart`、`--record` 指定。

### 1.1 ROS 2 与 Foxglove

`tools/ros2_bridge.py` 接收手机 UDP 9100 / TCP 9101 帧，解码后发布到 ROS 2 话题，同时在进程内用 `foxglove-sdk` 启动 WebSocket 服务（默认 `127.0.0.1:8765`），Foxglove 直接连接即可查看，不需要另装 `foxglove_bridge`。

运行环境为本机安装的 ROS 2 Lyrical（`C:\dev\ros2_lyrical`，conda 环境 `ros2_lyrical`；该环境已安装 `foxglove-sdk`），不是 `py312`。导航与诊断消息定义在 `ros2_ws/src/phone_msgs`，已编译到 `ros2_ws/install`。启动脚本会自动加载 ROS 2 与 `ros2_ws`：

```
# 先激活包含 ROS 2 依赖的 conda 环境
powershell -ExecutionPolicy Bypass -File tools\start_ros2.ps1
# 停止桥接与 ros2 daemon，并检查端口释放
powershell -ExecutionPolicy Bypass -File tools\stop_ros2.ps1
# 或手动设置 ros2_lyrical 环境，加载 C:\dev\ros2_lyrical\local_setup.ps1 与
# ros2_ws\install\local_setup.ps1 后：
python tools/ros2_bridge.py --udp-port 9100 --tcp-port 9101 --foxglove-host 127.0.0.1 --foxglove-port 8765
```

旧启动入口 `tools\run_ros2_bridge.ps1` 保留，参数与 `start_ros2.ps1` 相同。

Foxglove 操作：打开 Foxglove → Open connection → Foxglove WebSocket → 地址填 `ws://127.0.0.1:8765` → 订阅需要的频道。远程查看时用 `--foxglove-host 0.0.0.0`。桥接进程重启、消息定义或话题名变化后，Foxglove 需要断开再重连以重新获取频道与 schema，旧布局里绑定的旧话题需要重新选择。

| 话题 | 类型 | 源帧 | 说明 |
| --- | --- | --- | --- |
| `/phone/camera/front/image/compressed` | `sensor_msgs/msg/CompressedImage` | IMAGE | `frame_id=phone_camera`；fmt=2 原样 JPEG；fmt=1 灰度转为 PNG（编码 `png`） |
| `/phone/imu/data` | `sensor_msgs/msg/Imu` | IMU | `frame_id=phone_imu`，陀螺 rad/s、加速度 m/s²；heading/roll/pitch 按 Android 约定转 ENU 四元数 |
| `/phone/gnss/fix` | `sensor_msgs/msg/NavSatFix` | GNSS | `frame_id=gnss`；WGS-84，`position_covariance` 取 h_acc²、v_acc²，fix=0 时 status 为 -1；仅在手机收到定位更新时发送 |
| `/phone/navigation/info` | `phone_msgs/msg/NaviInfo` | NAVI | header、cur_step、cur_link、icon、step_dist、step_time、link_dist（当前恒 0）、path_dist、path_time、cur_road、next_road |
| `/phone/navigation/state` | `phone_msgs/msg/NaviState` | NAVI_STATE | header、state、navi_type、plan_count、error_code、selected_path_id、route_length_m、route_time_s、selected_index、state_name、mode_name |
| `/phone/navigation/aux` | `phone_msgs/msg/NaviAux` | NAVI_AUX | header、lane_count、lane_recommended、cross_width、cross_height、tts_text、lane_back[]、lane_front[] |
| `/phone/navigation/route` | `nav_msgs/msg/Path` | ROUTE | `frame_id=route_enu`，以路线首点为原点的局部平面坐标（米），姿态四元数取路线切向；源坐标 GCJ-02 |
| `/phone/navigation/route_meta` | `phone_msgs/msg/RouteMeta` | ROUTE + ROUTE_STEPS | 桥接节点按 path_id/revision 配对合并：header、path_id、revision、coord_sys、points、`RouteStep[] steps`（start/end/length/time/lights/road）；原 route_info 的 chunk 字段与重复点数已去掉 |
| `/phone/location/gcj02` | `phone_msgs/msg/GcjLocation` | GCJ_LOC | `frame_id=gcj02`，`coord_sys=GCJ-02`；utc_ms、latitude、longitude、altitude_m、speed_mps、bearing_deg、h_acc_m、source（1 高德，2 GNSS 转 GCJ-02）；随高德定位回调实时发送 |
| `/phone/localization/ins` | `phone_msgs/msg/InsState` | INS | `frame_id=gcj02`，`coord_sys=GCJ-02`；约 50 Hz，utc_ms、latitude、longitude、v_north_mps、v_east_mps、heading_deg、accuracy_est_m、age_s、status（1 高德校正、2 GNSS 校正、3 无定位递推） |
| `/phone/diagnostics/status` | `phone_msgs/msg/PhoneStatus` | STATUS | header、text（手机 1 Hz 状态文本） |
| `/phone_bridge/stats` | `phone_msgs/msg/BridgeStats` | 桥接内部统计 | header、udp_source、tcp_clients[]、bad_frames、pings、last_ping_phone_uptime_s、counts[]（StatCount：name、count） |

话题命名与合并说明：

- 2026-12-21 起话题由 `/app/*` 迁移为 `/phone/*` 与 `/phone_bridge/*`，消息包由 `app_msgs` 改为 `phone_msgs`。旧话题 `/app/route_info` 与 `/app/route_steps` 合并为 `/phone/navigation/route_meta`，其余为改名：`/app/image/compressed`→`/phone/camera/front/image/compressed`、`/app/imu`→`/phone/imu/data`、`/app/gnss`→`/phone/gnss/fix`、`/app/navi`→`/phone/navigation/info`、`/app/navi_state`→`/phone/navigation/state`、`/app/navi_aux`→`/phone/navigation/aux`、`/app/route`→`/phone/navigation/route`、`/app/status`→`/phone/diagnostics/status`、`/app/stats`→`/phone_bridge/stats`。
- `ROUTE` 与 `ROUTE_STEPS` 仍按原协议分两帧到达，桥接节点缓存两者并在 path_id 与 revision 一致时合并发布 `RouteMeta`；新 revision 到达后自动重新配对，旧分段不会与新路径混发。
- `/phone/camera/front/image_capture` 只发布曝光时间可换算的 `bgr8` 图像。相机时钟来源未知时，手机发送 `t_exp_ns=0`，图像仍可通过 `image_raw` 预览。压缩图像与相机元数据保留接收时间。
- IMU 和 INS 使用手机采样时刻换算后的 ROS 时间。桥从同一发送端近 30 秒的 PING 估算时钟偏移。最近 PING 超过 3 秒或样本换算后比接收时刻早超过 500 ms、晚超过 5 ms 时，该样本不发到感知或定位话题。估算精度受 PING 的单程传输时间影响。
- `/phone/navigation/state`、`/phone/navigation/aux`、`/phone/navigation/route_meta` 由桥接节点缓存最后一条并每秒重发一次；手机端新版 APK 另外每 2 s 重发 NAVI_STATE/NAVI_AUX，避免中途接入时无数据。`/phone/navigation/info` 随高德回调约 1 Hz，`/phone/diagnostics/status` 与 `/phone_bridge/stats` 为 1 Hz。
- `/phone/gnss/fix` 依赖手机定位更新，室内无 GPS 定位时手机不产生新 GNSS 帧，对应话题无新消息；室外装车后恢复约 1 Hz。
- 同一进程发布的话题可用 `ros2 topic list`、`ros2 topic echo` 在已加载 `local_setup.ps1` 与 `ros2_ws/install/local_setup.ps1` 的 `ros2_lyrical` 终端中查看；Foxglove 频道名与 ROS 2 话题同名同类型（schema 编码 `ros2msg`、消息编码 `cdr`），自定义消息的 schema 由桥接节点内置定义生成。
- 端口与 `pc_receiver.py`、`desktop_preview.py` 的默认端口（9100/9101/8765）重叠，同一时间只能运行其中一个，或用 `--udp-port`、`--tcp-port`、`--foxglove-port` 改端口（`--foxglove-port 0` 只发 ROS 2 话题、不开 Foxglove 服务）。

Foxglove 面板绑定：

| 面板 | 话题 | 设置 |
| --- | --- | --- |
| Image | `/phone/camera/front/image/compressed` | 直接选话题即可显示 JPEG/PNG |
| Plot | `/phone/imu/data`，或 `/phone/navigation/info` 的 `path_dist` 等数值字段 | 添加角速度、加速度或导航数值曲线 |
| 3D | `/phone/navigation/route` | Display frame 填 `route_enu` |
| Raw Messages | `/phone/navigation/info`、`/phone/navigation/state`、`/phone/navigation/aux`、`/phone/navigation/route_meta`、`/phone/location/gcj02`、`/phone/localization/ins`、`/phone/diagnostics/status`、`/phone_bridge/stats` | 以字段树显示结构化消息，展开所需字段；`/phone/localization/ins` 还可在 Plot 面板画 latitude、longitude、v_north_mps、v_east_mps、accuracy_est_m、age_s |

- 重新编译自定义消息（源码变动时）：在安装有 VS 2022 BuildTools 的 PowerShell 中加载 `Microsoft.VisualStudio.DevShell.dll` 进入 x64 开发环境，加载 ROS 2 与 `ros2_lyrical` 环境后，在 `ros2_ws` 目录执行 `colcon build --packages-select phone_msgs`。

#### 1.1.1 启动、退出与开机自启

ROS 2 在本机是普通的命令行节点集合，没有系统服务，每次开机后需要手动启动：

| 操作 | 命令或做法 |
| --- | --- |
| 启动桥接节点（含 Foxglove WebSocket） | 在 `android_autopilot_app` 目录执行 `powershell -ExecutionPolicy Bypass -File tools\start_ros2.ps1`（旧入口 `tools\run_ros2_bridge.ps1` 转发到同一脚本），先激活包含 ROS 2 依赖的 conda 环境，脚本加载两个 `local_setup.ps1`；可选参数 `-UdpPort`、`-TcpPort`、`-FoxglovePort`、`-FoxgloveHost` |
| 手动使用 `ros2` 命令 | `conda activate ros2_lyrical`；`. C:\dev\ros2_lyrical\local_setup.ps1`；`. .\ros2_ws\install\local_setup.ps1` |
| 退出前台节点（talker、rviz2、桥接脚本） | 窗口内 `Ctrl+C`，无响应则关闭窗口 |
| 停止桥接节点与 ROS 2 daemon | 在 `android_autopilot_app` 目录执行 `powershell -ExecutionPolicy Bypass -File tools\stop_ros2.ps1`；脚本按命令行结束 `ros2_bridge.py` 与 `ros2-daemon` 进程，并检查 9100/9101/8765 端口是否释放；自定义端口时加 `-UdpPort`、`-TcpPort`、`-FoxglovePort` |
| 手动结束后台桥接进程 | `Get-CimInstance Win32_Process \| Where-Object { $_.Name -eq 'python.exe' -and $_.CommandLine -match 'ros2_bridge\.py' } \| ForEach-Object { Stop-Process -Id $_.ProcessId -Force }` |
| 停止 ROS 2 CLI 守护进程 | 已加载环境的终端执行 `ros2 daemon stop` |
| 开机自启 | 当前未配置；Windows 启动文件夹、注册表 Run 项、计划任务均无相关条目，重启后需手动启动桥接 |

后台任务被中止时可能只结束外层 PowerShell，子进程 Python 仍占用 9100/9101/8765，此时用上表命令按命令行查找并结束该 Python 进程，再用 `Get-NetTCPConnection -LocalPort 9101` 等确认端口释放。

### 2 桌面回放预览（无需手机、无需模拟器）

```
# 从仓库根目录执行以下命令
python tools/desktop_preview.py
```

首次运行会自动生成 `recordings/demo` 并打开浏览器 `http://127.0.0.1:8765/`。页面显示：

- 页面卡片依次为：诱导横幅、前视相机图（真机彩色 JPEG；旧灰度录播兼容）、帧数汇总、采集与连接（桌面预览隐藏）、IMU 与车速曲线（ax、gz、speed 三栏加红色时间游标）、全局路径与当前位置（仅桌面预览显示，手机数据页隐藏）、状态详情（链路/帧数/IMU/GNSS/ATT/CAM/AMAP/诱导）

其他用法：

```
python tools/desktop_preview.py --rec recordings/run1    # 回放真实录播
python tools/desktop_preview.py --smoke                  # 自测后退出
python tools/make_demo.py --out recordings/demo --seconds 8
```

### 3 车端接收（命令行）与协议自测

终端 A 启动接收：

```
python tools/receiver.py --out recordings/run1 --udp-port 9100 --tcp-port 9101
```

终端 B 发送模拟帧：

```
python tools/mock_sender.py
```

`recordings/run1` 下应出现 `imu.bin gnss.bin navi.bin route.bin image.bin status.bin index.jsonl image_first.pgm`。

### 4 构建 APK

```
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

构建读取 `android_autopilot_app/.env` 中的 `amap_andriod_key`，也可 `-PamapKey=xxx` 覆盖。APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`。

### 4.1 模拟器开发（无需手机）

本机已安装 `emulator` 与 `system-images;android-33;google_apis;x86_64`，AVD 名 `autopilot` 位于工作区 `.android_avd`，APK 已包含 `arm64-v8a` 与 `x86_64`。

```
$env:ANDROID_HOME='C:\Android'
$env:ANDROID_AVD_HOME = Join-Path $PWD '.android_avd'
C:\Android\emulator\emulator.exe -avd autopilot    # 去掉 -no-window 可显示窗口
```

常用注入与验证命令：

```
adb -s emulator-5554 emu geo fix 114.170620 30.533215
adb -s emulator-5554 emu sensor set acceleration 0.05:0.1:9.81
adb -s emulator-5554 emu sensor set gyroscope 0.0:0.01:0.15
adb -s emulator-5554 emu sensor set magnetic-field 25:0:40
adb -s emulator-5554 exec-out screencap -p > ui.png
```

模拟器内手机访问 Windows 车端时，目标 IP 填 `10.0.2.2`（指向主机），端口仍为 UDP 9100 / TCP 9101。相机用 `-camera-back emulated` 虚拟场景；GNSS 用 `geo fix`，静止时速度与航向为 0；IMU 采样约 50 Hz，旋转矢量可用；高德算路需先登记 key 的 SHA1。

### 5 手机端操作

1. 车端运行 `tools/pc_receiver.py`（实时界面，点“开始接收”）或 `tools/receiver.py`（命令行落盘）。
2. 打开 App，授权相机、定位、通知。
3. 数据页选通道：`网络` 填车端 IP、UDP 9100、TCP 9101，点“启动采集”；`ADB` 见下节，要先执行 `adb_reverse.ps1`，车端 IP 固定 127.0.0.1。停止采集只停止相机/IMU/GNSS/网络发送，不影响导航。
4. 数据页“导航”按钮进入原生导航页。底部“路线规划”面板与地图上下排布：搜索框输入关键词会出现联想结果，点“搜索”或键盘“搜索”键做 POI 检索，点选结果即设为目的地并自动算路；也可点击地图选点或点历史目的地；选择策略后点“算路”。导航页不提供手动输入经纬度规划。
5. 算路成功后地图显示整条路线，面板自动收起只留方案与操作按钮，点“展开”可回到完整面板。方案列表给出里程、耗时、红绿灯、收费、主要道路，点击方案切换并重发 ROUTE 帧；点“开始导航”进入导航，无真实移动时可点“模拟导航”，无目的地可点“巡航”。
6. 导航中顶部操作栏与高德内置诱导条分列上下显示诱导、车道、路况、路口放大；顶栏提供全览、语音开关、重算、暂停/继续、结束导航；“数据”按钮切回数据页，采集和导航都不中断。
7. 数据页不提供算路入口与经纬度输入，也不显示全局路径卡片；算路在导航页选择目的地点“算路”，只进入方案预览，不自动开始导航。页面卡片实时显示链路、导航状态、方案、车道、语音文本与诱导；停止采集后，用 `desktop_preview.py --rec recordings/<run>` 回放。

### 6 ADB 通道（USB 直连）

Wi-Fi 转发与共享网络会带来额外排队时延，USB 直连可以绕开这段路径。做法是用 `adb reverse` 把电脑上的 TCP 端口映射到手机，手机 App 连 `127.0.0.1` 即可，数据从 USB 走。`adb` 只转发 TCP，所以 ADB 通道下 App 不再建 UDP socket，IMU/GNSS/PING 等小帧与图像、路径一起走同一条 TCP，帧格式不变。

```
手机 App（通道=ADB）                电脑
  TCP 127.0.0.1:9101  ──USB──▶  adb reverse tcp:9101  ──▶  接收端监听 :9101
  所有帧都在这一条连接上           PONG 在同一连接上按长度前缀回写
```

操作步骤：

1. 手机用 USB 连电脑，允许 USB 调试，`adb devices` 能看到 `device`。
2. 电脑执行 `powershell -ExecutionPolicy Bypass -File tools\adb_reverse.ps1`，脚本先删掉同名旧映射再建立 `tcp:9101 -> tcp:9101`，并打印当前映射；`-Status` 只查看，`-Remove` 移除，`-TcpPort 9102` 改端口（接收端要同步改）。
3. 启动接收端（`tools/pc_receiver.py`、`tools/receiver.py` 或 `tools/start_ros2.ps1`），端口用 adb reverse 里那个 TCP 端口。
4. 手机数据页通道选“ADB”：车端 IP 自动变 127.0.0.1 并锁定，UDP 端口置灰不参与，点“启动采集”。界面链路行显示 `ADB(USB,单TCP)`，`pc_receiver.py` 链路行显示 `ADB(TCP)`。

限制：USB 断开、换线或 adb server 重启后 reverse 映射会失效，需要重跑脚本；同一台电脑同时只能映射一个端口到同一处；ADB 通道没有 UDP，收不到 UDP 小帧的就绪判断，接收端改用“无 UDP 来源 + 有 TCP 客户端”识别通道。

## 接口速览

端口：网络通道下 UDP 9100（IMU/GNSS/NAVI/NAVI_STATE/NAVI_AUX/STATUS/PING/PONG），TCP 9101（ROUTE/IMAGE，4 字节小端长度前缀）；ADB 通道下所有帧都在 TCP 9101，PONG 也从这条连接回写。

帧头 24 字节：`magic u16 | version u8 | type u8 | seq u32 | t_mono_ns i64 | payload_len u32 | crc32 u32`，小端序，CRC32 覆盖帧头前 20 字节与载荷。

下表“传输”列写的是网络通道的去向；ADB 通道下所有类型（含 PING）都并入 TCP 9101 的同一连接，序号与帧格式不变。

| 类型 | 名称 | 传输 | 频率 | 说明 |
| --- | --- | --- | --- | --- |
| 0x01 | IMU | UDP | 约 100 Hz | ax/ay/az、gx/gy/gz、flags、heading/roll/pitch（度，手机机体系）、可选磁力计 |
| 0x02 | GNSS | UDP | 约 1 Hz | WGS-84 经纬度、海拔、速度、航向、各项精度、卫星数、fix |
| 0x03 | NAVI | UDP | 随高德 `onNaviInfoUpdate` 回调，GPS 与模拟导航约 1 Hz（真机模拟导航约 6 min 收 314 帧，约 0.9 Hz） | 当前/下一路名、转向图标、step 剩余距离与时间、路线剩余距离与时间 |
| 0x04 | ROUTE | TCP | 路径变化时立即发送（算路成功、切换方案、重算/重规划成功），另每 2 s 重发一次（0.5 Hz，revision 不变） | path_id、revision、GCJ-02 点数组 |
| 0x05 | IMAGE | TCP | 5 Hz（真机约 4.4–4.9 帧/s） | 1280×720 彩色 JPEG（fmt=2，质量 70；兼容 fmt=1 灰度 Y 平面）、曝光时间戳/时长、ISO |
| 0x06 | STATUS | UDP | 1 Hz | 文本状态（采集/帧数/导航状态/链路） |
| 0x07 | NAVI_STATE | UDP | 状态变化、选方案、重算成功、暂停/继续、到达时立即发送，另每 2 s 重发一次 | 导航状态（idle/calculating/route_ready/navigating/paused/arrived/error）、方式（GPS/模拟/巡航）、方案数、选中方案、总长总时、错误码 |
| 0x08 | NAVI_AUX | UDP | 车道、路口放大、语音文本变化时立即发送，另每 2 s 重发一次 | 车道数、推荐车道、各车道背景/高亮类型、路口放大宽高、最新语音文本 |
| 0x09 | ROUTE_STEPS | TCP | 与 ROUTE 同次发送（同 path_id/revision），同样每 2 s 重发 | 每段起止点下标、长度、耗时、红绿灯数、路名 |
| 0x0A | GCJ_LOC | UDP | 随高德定位回调约 1 Hz，GNSS 有效时另加约 1 Hz | GCJ-02 实时定位：utc_ms、lat、lon、alt、speed、bearing、h_acc、source（1 高德融合，2 原生 GNSS 转 GCJ-02） |
| 0x0B | INS | UDP | 约 50 Hz | 手机端 INS 高频位姿，GCJ-02：utc_ms、lat、lon、v_north、v_east、heading、accuracy_est、age_s、status（1 高德校正、2 GNSS 校正、3 无定位递推） |
| 0x10/0x11 | PING/PONG | UDP；ADB 通道为 TCP | 1 Hz | 手机端估算时钟偏移与 RTT；ADB 通道下电脑端在同一 TCP 连接按长度前缀回 PONG |

频率说明：全局路径 ROUTE 与 ROUTE_STEPS 在算路成功、切换方案、重算/重规划成功时立即发送，revision 递增；之后由 `AmapCollector` 每 2 s 以同一 revision 重发一次（0.5 Hz），用于电脑端中途接入或个别帧丢失后自动对齐路线，真机实测相邻间隔 1.24–2.99 s、平均约 2.0 s，接收端统计约 0.5 帧/s。实时导航 NAVI 随高德诱导信息回调发送，GPS 与模拟导航约 1 Hz；NAVI_STATE 与 NAVI_AUX 在变化时立即发送，新版 App 另在同一 2 s 循环中重发当前值（相关代码已改，新版 APK 已编译，尚未安装到真机；真机当前运行旧版时仍只变化触发）。

IMU 姿态字段：

- `flags` bit0 含磁力计；bit1-2 姿态来源：0 无、1 旋转矢量、2 加计+磁力、3 仅加计。
- `heading` 度，0 为正北顺时针；`roll`、`pitch` 度，按 Android `SensorManager.getOrientation` 约定，均为手机机体系，装车后需与车体坐标做一次外参旋转。
- GNSS 帧自带运动航向 `course`，低速段不可靠，可与 IMU/旋转矢量 heading 互补。

## 高德 key 与签名

- 包名固定 `com.autopilot.sdk`，必须与高德控制台登记的 PackageName 一致。
- 自定义签名：在 `.env` 中填写 `amap_keystore_path`、`amap_store_password`、`amap_key_alias` 和 `amap_key_password`。路径相对于 `android/`；四项均留空时，调试构建使用默认调试签名，发布构建不签名。
- 查看本地签名证书的 SHA-1：`keytool -list -v -keystore <keystore-path> -alias <key-alias>`，按提示输入口令。
- 换 key 时同步检查控制台的 PackageName 与证书 SHA1；算路前需等高德定位首次定位成功（面板高德定位经纬度非 0），否则可能返回 `code=3 起点不在支持范围内`。

## 已知限制

- 真机已验证手机界面、采集、同网 Wi-Fi 的 UDP/TCP 传输与高德规划/模拟导航流程；同网测试手机显示 PING/PONG RTT 158.3 ms 偏高，待排查。相机 FOV/畸变、卷帘快门、真实 IMU 噪声与磁干扰、发热降频仍需装车实测；室外 GNSS 与真实 GPS 导航待实测。
- 相机默认自动曝光；仅设备声明 `MANUAL_SENSOR` 时使用 5 ms / ISO 200 手动曝光。真机 NOH-AN00 实测为自动曝光，暗光运动拖影需实测评估。
- 手机 `GPS_PROVIDER` 只提供 GNSS 定位，不提供系统级 IMU 推算位置；高德融合定位（GCJ-02）在手机端实时输出为 `GCJ_LOC` 帧，手机端另以 GCJ-02 定位为观测、IMU 航向与定位速度递推输出 50 Hz `INS` 帧。INS 未用轮速与加速度计二次积分，精度未经实车标定，仅作独立参考输出；可靠融合仍在车端进行。
- 图像为 5 Hz × 1280×720 彩色 JPEG（质量 70）：当前室内纯色场景实测 15.5 KB/帧、约 0.5 Mbps；画面复杂时代码体积会增大（仍远低于未压缩灰度 921.6 KB/帧 × 5 Hz ≈ 36.9 Mbps）。旧版未压缩灰度链路下实测显示延迟约 0.35–2.4 s（TCP 图像队列 8 帧积压所致），改为 JPEG + 队列 1 帧 + 256 KB 缓冲后实测约 70–140 ms。JPEG 压缩损失对视觉感知算法的影响、以及不同场景/光照下的实际帧大小需装车评估。
- 网络抖动时图像队列只保留最新一帧，帧号可能不连续（丢旧帧换低延迟）；需要完整无丢帧图像序列时应降低帧率或提升链路，当前协议不支持重传与分片重组。
- 延迟读数为按 PING/PONG 估算时钟偏移后的曝光起始→显示时刻，误差约一个单程时延（数 ms 至数十 ms）；延迟值只用于监视，车端控制应使用帧内 `t_exp_ns`/`t_mono_ns` 并做延迟补偿。
- 未声明后台定位权限，App 需保持前台常亮；真机测试中手机息屏后 IMU 频率从约 100 Hz 降到约 25 Hz，演示时需保持亮屏。
- `receiver.py` 与 `pc_receiver.py` 逐帧存原始流；fmt=2 图像按 JPEG 实际大小落盘（当前室内场景约 15.5 KB/帧），旧灰度录制约 900 KB/帧、每分钟约 270 MB。
- `pc_receiver.py` 使用 Tkinter，界面刷新 50 ms（20 Hz；路径图 10 Hz、曲线 5 Hz），帧率按最近约 2.5 s 窗口的平均计数计算，开始接收后约 0.4 s 起显示速率。地图底图依赖外网访问高德瓦片服务，无网络时仅显示路线折线；地图缩放按路线范围自动选择，不支持手动缩放/拖动；自车位置在导航中由 ROUTE 几何与 NAVI 剩余距离推算（错误键名已修正为 `path_dist`），随 NAVI 约 1 Hz 更新，导航引擎原始坐标未单独发送。ROUTE 为 GCJ-02、GNSS 为 WGS-84，非导航时把 GNSS 自车点按 WGS-84→GCJ-02 近似转换后叠加（境外不转换），属于显示用途的近似换算，未做网格式纠偏。
- 模拟导航时手机真实 GNSS 不移动（室内卫星 0、速度 0、hAcc 约 30 m），电脑端沿路线移动的自车标记由 NAVI 的 `path_retain_dist` 推算，不是真实定位。
- 高德路线坐标外发给车端用于控制是否在授权范围内，需向高德确认。
- 目的地支持关键词搜索（联想与 POI）、地图选点和历史记录，不提供手动输入经纬度。搜索依赖 `amap-search-9.8.1.jar` 与 `assets/Localizable/servers/Localizable.url`，assets 缺失时检索请求主机为 `null`，返回错误码 1804；检索走系统 DNS，本机无法解析 HTTPDNS 调度域名。
- 模拟器镜像没有可用中文系统 TTS 语音，语音文本已在界面显示并写入 `NAVI_AUX`，真机需确认实际播报；模拟器路线触发过车道回调（3 条），未触发路口放大回调，需要选有放大图的路线或真机确认。
- 导航中内置诱导布局由 `AMapNaviView` 绘制，规划态与巡航态关闭内置布局，导航态打开；顶部操作栏在导航视图上方，不遮挡内置诱导条。内置底栏“退出/中速/暂停”与自定义按钮并存，内置暂停不更新自定义导航状态。
- 路径分段元信息由 `ROUTE_STEPS` 帧单独发送；`NAVI` 帧中 `link_retain_dist` 仍填 0（SDK 9.8.3 无对应接口）。
- 真机 TTS 引擎已连接并就绪，导航文本回调正常，尚未实际试听扬声器播报；GPS 真实导航与偏航重算需户外实测。

## 文档

- [docs/设计文档.md](docs/设计文档.md)：需求边界、数据源、协议、时间同步、标定、风险、实施顺序、交付图与用法。
- [docs/过程记录.md](docs/过程记录.md)：真机调试与验证过程、测量数据、修复项与未决项。
