# android_autopilot_app

手机端高德导航数据采集 App 与车端接收/预览工具。手机采集相机、GNSS、IMU（含 heading/roll/pitch 姿态）和高德导航数据，经 Wi-Fi 发给 Windows 车端；车端接收落盘，并可用与手机同一个 Web 面板回放查看。

设计细节见 [docs/设计文档.md](docs/设计文档.md)。

## 当前状态

| 项目 | 状态 |
| --- | --- |
| Android 工程编译 | 通过，`app-debug.apk` 约 52 MB，含 arm64-v8a 与 x86_64 |
| 桌面预览（共享 Web 面板） | 通过，Edge 无头截图确认相机、曲线、状态、路径均渲染 |
| 车端接收 + 模拟发送 | 通过，IMU/GNSS/NAVI/ROUTE/IMAGE 五类帧 CRC 解码、落盘、首帧 PGM 还原 |
| Android 模拟器（API 33 x86_64） | 通过：App 启动、WebView 共享面板、虚拟相机 5 Hz 手动曝光、IMU/GNSS 注入、UDP/TCP 发送、接收落盘与回放 |
| 高德算路与诱导 | 通过：新 key（包名 `com.autopilot.sdk`）算路成功 243 点、19572 m，`startNavi(GPS)` 进入导航，移动定位时 `NaviInfo` 持续回调，ROUTE/NAVI 帧已落盘 |
| 导航界面与导航功能 | 通过（模拟器）：`NaviActivity` + `AMapNaviView` 地图、目的地经纬度/WGS-84/地图选点/历史、多方案列表与切换、GPS/模拟导航/巡航、暂停/继续/结束、手动重算、车道与语音文本回调、NAVI_STATE/NAVI_AUX 帧落盘与回放 |
| 真机运行 | 未验证，当前无手机连接 |

## 交付结构

```
android_autopilot_app/
├── README.md                       本文件
├── .env                            高德 key（已 ignore，不提交）
├── .env.example                    环境变量模板
├── docs/
│   └── 设计文档.md                  架构、协议、标定、风险与实现说明
├── shared/
│   └── panel.html                  手机与桌面共用的唯一一份界面（HTML/CSS/JS）
├── android/
│   ├── build.gradle / settings.gradle / gradle.properties / local.properties
│   ├── keystore/amap.keystore      签名（已 ignore）
│   └── app/
│       ├── build.gradle            构建时读取 ../.env，注入高德 key，打包 shared/
│       ├── libs/navi-3dmap-9.8.3_3dmap9.8.3.jar   高德导航 SDK（已 ignore，含 arm64）
│       └── src/main/
│           ├── AndroidManifest.xml
│           └── java/com/senseauto/amapapp/
│               ├── MainActivity.java      WebView 数据页 + AndroidBridge 原生桥
│               ├── NaviActivity.java      原生导航页（AMapNaviView、目的地、方案、操作）
│               ├── CaptureService.java    前台服务、曲线历史、JSON 快照
│               ├── CameraCollector.java   主摄 1280×720 灰度 5 Hz + JPEG 预览
│               ├── GnssCollector.java     原生 GPS_PROVIDER WGS-84 1 Hz
│               ├── ImuCollector.java      加速度/陀螺/磁力/旋转矢量 + 姿态
│               ├── AmapCollector.java     进程级导航核心：算路、多方案、诱导、车道、路口、语音、重算
│               ├── NetTransport.java      UDP/TCP 发送、PING/PONG 对时
│               ├── Protocol.java          帧编码与 CRC32
│               └── TimeSource.java        单调时钟统一打戳
└── tools/
    ├── receiver.py                 车端 UDP/TCP 接收、解码校验、落盘、统计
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
                  │    ├─ CameraCollector  主摄 Y 平面 1280×720 5 Hz     │
                  │    ├─ GnssCollector    GPS_PROVIDER WGS-84 1 Hz      │
                  │    ├─ ImuCollector     a/g/m + heading/roll/pitch    │
                  │    └─ NetTransport     UDP 小帧 / TCP 图像与路径      │
                  └────────────────────────┬────────────────────────────┘
                                           │ Wi-Fi
                     UDP 9100 ┌────────────┴────────────┐ TCP 9101
                              ▼                         ▼
                  ┌─────────────────────────────────────────────────────┐
                  │              车端（Windows，conda py312）            │
                  │                                                     │
                  │   tools/receiver.py                                 │
                  │    ├─ UDP 线程  IMU/GNSS/NAVI/NAVI_STATE/NAVI_AUX/   │
                  │    │            STATUS/PING → PONG                  │
                  │    ├─ TCP 线程  IMAGE/ROUTE（4 字节小端长度前缀）      │
                  │    └─ 校验 magic/长度/CRC32 → recordings/<run>/      │
                  │          imu.bin gnss.bin navi.bin navi_state.bin    │
                  │          navi_aux.bin image.bin route.bin            │
                  │          status.bin index.jsonl image_first.pgm      │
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

依赖：Windows，Python conda 环境 `py312`（tkinter 不需要；桌面预览用浏览器），JDK 17，Android SDK（`C:\Android`），Gradle 8.5。

### 1 桌面预览（无需手机、无需模拟器）

```
# 从仓库根目录执行以下命令
python tools/desktop_preview.py
```

首次运行会自动生成 `recordings/demo` 并打开浏览器 `http://127.0.0.1:8765/`。页面显示：

- 左侧：前视相机 640×360 灰度图、IMU 与车速曲线（ax、gz、speed 三栏加红色时间游标）
- 右侧：诱导横幅、状态面板（链路/帧数/IMU/GNSS/ATT/CAM/AMAP/诱导）、全局路径与当前位置

其他用法：

```
python tools/desktop_preview.py --rec recordings/run1    # 回放真实录播
python tools/desktop_preview.py --smoke                  # 自测后退出
python tools/make_demo.py --out recordings/demo --seconds 8
```

### 2 车端接收与协议自测

终端 A 启动接收：

```
python tools/receiver.py --out recordings/run1 --udp-port 9100 --tcp-port 9101
```

终端 B 发送模拟帧：

```
python tools/mock_sender.py
```

`recordings/run1` 下应出现 `imu.bin gnss.bin navi.bin route.bin image.bin status.bin index.jsonl image_first.pgm`。

### 3 构建 APK

```
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

构建读取 `android_autopilot_app/.env` 中的 `amap_andriod_key`，也可 `-PamapKey=xxx` 覆盖。APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`。

### 3.1 模拟器开发（无需手机）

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

### 4 手机端操作

1. 手机与车端同一 Wi-Fi，车端运行 `tools/receiver.py`。
2. 打开 App，授权相机、定位、通知。
3. 数据页填写车端 IP、UDP 9100、TCP 9101，点“启动采集”；停止采集只停止相机/IMU/GNSS/网络发送，不影响导航。
4. 点顶部“导航”进入原生导航页。目的地可输入经纬度（GCJ-02；勾选“输入为 WGS-84”会转换为 GCJ-02）、点击地图选点或点历史目的地；选择策略后点“算路”。
5. 算路成功后地图显示路线并列出多个方案（里程、耗时、红绿灯、收费、主要道路），点击方案切换并重发 ROUTE 帧；点“开始导航(GPS)”进入导航，无真实移动时可点“模拟导航”，无目的地可点“巡航”。
6. 导航中显示高德诱导、车道、路况、路口放大；顶栏提供全览、语音开关、重算、暂停/继续、结束导航；“数据”按钮切回数据页，采集和导航都不中断。
7. 数据页“算路”只算路并进入方案预览，不自动开始导航。页面右侧实时显示链路、导航状态、方案、车道、语音文本与诱导；停止采集后，用 `desktop_preview.py --rec recordings/<run>` 回放。

## 接口速览

端口：UDP 9100（IMU/GNSS/NAVI/NAVI_STATE/NAVI_AUX/STATUS/PING/PONG），TCP 9101（ROUTE/IMAGE，4 字节小端长度前缀）。

帧头 24 字节：`magic u16 | version u8 | type u8 | seq u32 | t_mono_ns i64 | payload_len u32 | crc32 u32`，小端序，CRC32 覆盖帧头前 20 字节与载荷。

| 类型 | 名称 | 传输 | 频率 | 说明 |
| --- | --- | --- | --- | --- |
| 0x01 | IMU | UDP | 约 100 Hz | ax/ay/az、gx/gy/gz、flags、heading/roll/pitch（度，手机机体系）、可选磁力计 |
| 0x02 | GNSS | UDP | 约 1 Hz | WGS-84 经纬度、海拔、速度、航向、各项精度、卫星数、fix |
| 0x03 | NAVI | UDP | 随回调 | 当前/下一路名、转向图标、step 剩余距离与时间、路线剩余距离与时间 |
| 0x04 | ROUTE | TCP | 算路/重算 | path_id、revision、GCJ-02 点数组 |
| 0x05 | IMAGE | TCP | 5 Hz | 1280×720 灰度 Y 平面、曝光时间戳/时长、ISO |
| 0x06 | STATUS | UDP | 1 Hz（预留） | 文本状态 |
| 0x07 | NAVI_STATE | UDP | 状态变化 | 导航状态（idle/calculating/route_ready/navigating/paused/arrived/error）、方式（GPS/模拟/巡航）、方案数、选中方案、总长总时、错误码 |
| 0x08 | NAVI_AUX | UDP | 回调变化 | 车道数、推荐车道、各车道背景/高亮类型、路口放大宽高、最新语音文本 |
| 0x10/0x11 | PING/PONG | UDP | 1 Hz | 手机端估算时钟偏移与 RTT |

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

- 真机未运行验证；模拟器可验证界面、传输与控制链路，但虚拟相机 FOV/畸变、卷帘快门、真实 IMU 噪声与磁干扰、手机发热降频需真机确认。
- 相机手动曝光默认 5 ms / ISO 200，需按实际光线调整；不支持 `MANUAL_SENSOR` 的机型回退自动曝光。
- 图像 5 Hz × 1280×720 灰度约 37 Mbps，Wi-Fi 余量待实测。
- 未声明后台定位权限，App 需保持前台常亮。
- `receiver.py` 逐帧存原始流，图像约 900 KB/帧，每分钟约 270 MB。
- 高德路线坐标外发给车端用于控制是否在授权范围内，需向高德确认。
- 第一版目的地不含 POI 关键词搜索，只有经纬度、WGS-84 转换、地图选点和历史记录；SDK jar 未包含 `com.amap.api.services` 搜索包，需要搜索时另加高德搜索 SDK。
- 模拟器镜像没有可用中文系统 TTS 语音，语音文本已在界面显示并写入 `NAVI_AUX`，真机需确认实际播报；模拟器路线触发过车道回调（3 条），未触发路口放大回调，需要选有放大图的路线或真机确认。
- 导航中内置诱导布局由 `AMapNaviView` 绘制；规划态会关闭内置布局，避免空白 HUD 遮挡顶部按钮与底部面板。

## 文档

- [docs/设计文档.md](docs/设计文档.md)：需求边界、数据源、协议、时间同步、标定、风险、实施顺序、交付图与用法。
