# android_autopilot_app

手机端高德导航数据采集 App 与车端接收/预览工具。手机采集相机、GNSS、IMU（含 heading/roll/pitch 姿态）和高德导航数据，经 Wi-Fi 发给 Windows 车端；车端接收落盘，并可用与手机同一个 Web 面板回放查看。

设计细节见 [docs/设计文档.md](docs/设计文档.md)。

## 当前状态

| 项目 | 状态 |
| --- | --- |
| Android 工程编译 | 通过，`app-debug.apk` 约 52 MB，arm64-v8a |
| 桌面预览（共享 Web 面板） | 通过，Edge 无头截图确认相机、曲线、状态、路径均渲染 |
| 车端接收 + 模拟发送 | 通过，IMU/GNSS/NAVI/ROUTE/IMAGE 五类帧 CRC 解码、落盘、首帧 PGM 还原 |
| 真机运行 | 未验证，当前无手机连接 |
| 高德 key 校验 | 包名 `com.test.sdk` 一致，新 keystore 的 SHA1 需在高德控制台登记 |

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
│               ├── MainActivity.java      WebView 面板 + AndroidBridge 原生桥
│               ├── CaptureService.java    前台服务、曲线历史、JSON 快照
│               ├── CameraCollector.java   主摄 1280×720 灰度 5 Hz + JPEG 预览
│               ├── GnssCollector.java     原生 GPS_PROVIDER WGS-84 1 Hz
│               ├── ImuCollector.java      加速度/陀螺/磁力/旋转矢量 + 姿态
│               ├── AmapCollector.java     高德算路、路线点、NaviInfo 诱导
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
                  │   shared/panel.html  ◀── WebView ── MainActivity     │
                  │          ▲  window.updatePanel(JSON 快照, 200ms)      │
                  │          │                                          │
                  │   CaptureService                                    │
                  │    ├─ CameraCollector  主摄 Y 平面 1280×720 5 Hz     │
                  │    ├─ GnssCollector    GPS_PROVIDER WGS-84 1 Hz      │
                  │    ├─ ImuCollector     a/g/m + heading/roll/pitch    │
                  │    ├─ AmapCollector    算路 + 路线点 + NaviInfo       │
                  │    └─ NetTransport     UDP 小帧 / TCP 图像与路径      │
                  └────────────────────────┬────────────────────────────┘
                                           │ Wi-Fi
                     UDP 9100 ┌────────────┴────────────┐ TCP 9101
                              ▼                         ▼
                  ┌─────────────────────────────────────────────────────┐
                  │              车端（Windows，conda py312）            │
                  │                                                     │
                  │   tools/receiver.py                                 │
                  │    ├─ UDP 线程  IMU/GNSS/NAVI/STATUS/PING → PONG     │
                  │    ├─ TCP 线程  IMAGE/ROUTE（4 字节小端长度前缀）      │
                  │    └─ 校验 magic/长度/CRC32 → recordings/<run>/      │
                  │          imu.bin gnss.bin navi.bin image.bin         │
                  │          route.bin status.bin index.jsonl            │
                  │          image_first.pgm                            │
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

### 4 手机端操作

1. 手机与车端同一 Wi-Fi，车端运行 `tools/receiver.py`。
2. 打开 App，授权相机、定位、通知。
3. 填写车端 IP、UDP 9100、TCP 9101，点“启动采集”。
4. 填写目的地经纬度（GCJ-02），点“算路”；算路成功后调用 `startNavi(NaviType.GPS)` 进入导航并上报 `NaviInfo`。
5. 页面右侧实时显示状态；停止采集后，用 `desktop_preview.py --rec recordings/<run>` 回放。

## 接口速览

端口：UDP 9100（IMU/GNSS/NAVI/STATUS/PING/PONG），TCP 9101（ROUTE/IMAGE，4 字节小端长度前缀）。

帧头 24 字节：`magic u16 | version u8 | type u8 | seq u32 | t_mono_ns i64 | payload_len u32 | crc32 u32`，小端序，CRC32 覆盖帧头前 20 字节与载荷。

| 类型 | 名称 | 传输 | 频率 | 说明 |
| --- | --- | --- | --- | --- |
| 0x01 | IMU | UDP | 约 100 Hz | ax/ay/az、gx/gy/gz、flags、heading/roll/pitch（度，手机机体系）、可选磁力计 |
| 0x02 | GNSS | UDP | 约 1 Hz | WGS-84 经纬度、海拔、速度、航向、各项精度、卫星数、fix |
| 0x03 | NAVI | UDP | 随回调 | 当前/下一路名、转向图标、step 剩余距离与时间、路线剩余距离与时间 |
| 0x04 | ROUTE | TCP | 算路/重算 | path_id、revision、GCJ-02 点数组 |
| 0x05 | IMAGE | TCP | 5 Hz | 1280×720 灰度 Y 平面、曝光时间戳/时长、ISO |
| 0x06 | STATUS | UDP | 1 Hz（预留） | 文本状态 |
| 0x10/0x11 | PING/PONG | UDP | 1 Hz | 手机端估算时钟偏移与 RTT |

IMU 姿态字段：

- `flags` bit0 含磁力计；bit1-2 姿态来源：0 无、1 旋转矢量、2 加计+磁力、3 仅加计。
- `heading` 度，0 为正北顺时针；`roll`、`pitch` 度，按 Android `SensorManager.getOrientation` 约定，均为手机机体系，装车后需与车体坐标做一次外参旋转。
- GNSS 帧自带运动航向 `course`，低速段不可靠，可与 IMU/旋转矢量 heading 互补。

## 高德 key 与签名

- 包名固定 `com.test.sdk`，必须与高德控制台登记的 PackageName 一致。
- 自定义签名：在 `.env` 中填写 `amap_keystore_path`、`amap_store_password`、`amap_key_alias` 和 `amap_key_password`。路径相对于 `android/`；四项均留空时，调试构建使用默认调试签名，发布构建不签名。
- 查看本地签名证书的 SHA-1：`keytool -list -v -keystore <keystore-path> -alias <key-alias>`，按提示输入口令。
- 新 keystore 的 SHA1 需在高德控制台为 `com.test.sdk` 登记，或新建 key 后替换 `.env` 的 `amap_andriod_key`，否则算路/定位报 key 校验错误。

## 已知限制

- 真机未运行验证；Android 模拟器未安装（本机 SDK 无 emulator/system-images）。
- 相机手动曝光默认 5 ms / ISO 200，需按实际光线调整；不支持 `MANUAL_SENSOR` 的机型回退自动曝光。
- 图像 5 Hz × 1280×720 灰度约 37 Mbps，Wi-Fi 余量待实测。
- 未声明后台定位权限，App 需保持前台常亮。
- `receiver.py` 逐帧存原始流，图像约 900 KB/帧，每分钟约 270 MB。
- 高德路线坐标外发给车端用于控制是否在授权范围内，需向高德确认。

## 文档

- [docs/设计文档.md](docs/设计文档.md)：需求边界、数据源、协议、时间同步、标定、风险、实施顺序、交付图与用法。
