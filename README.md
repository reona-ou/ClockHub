# ClockHub

将闲置 Android OLED 手机横置插电常亮，作为桌面时钟、室内温湿度、室外天气、本机媒体控制与 Home Assistant 局域网联动中控屏。

## 核心功能

- **桌面时钟与日程**：自适应大号时间显示、日期、星期与节假日提示、电池供电/温度状态。
- **OLED 防烧屏保护**：
  - 随机 9 点像素位移 + 亚像素微抖；
  - 像素级子像素轮换抖动（Android 13+）；
  - 环境光感 / 定时夜间模式、夜间极简布局、亮度上限与定时深度休眠；
  - 待机低刷新率锁定与整数像素对齐。
- **室内温湿度（BLE BTHome v2）**：支持扫描并绑定 BTHome v2 温湿度计，实时展示温度、湿度、电量与信号状态。
- **室外天气（Open-Meteo）**：支持自动定位或手动经纬度坐标，展示当前天气、体感温度与高低温预报。
- **媒体控制与快捷入口**：通过通知使用权桥接本机媒体播放状态、专辑封面与上一曲/播放暂停/下一曲控制；无媒体会话时自动在原位置显示音乐 App 快捷方式。
- **手势调节**：左侧上下滑动调节屏幕亮度，右侧上下滑动调节媒体音量，长按屏幕或双击右下角进入设置。
- **Home Assistant 局域网双向集成**：
  - **出站上报**：定时将温湿度、光照、媒体、音量、蓝牙音频状态与本机 IP 上报至 Home Assistant；
  - **入站控制**：内置轻量 HTTP 控制服务（`X-ClockHub-Token` 鉴权），支持媒体控制、音量调节、经典蓝牙音频链路释放/恢复、已配对 BLE 连接管理以及通用 BLE 广播发包。

## 环境与构建

- **技术栈**：Kotlin + 原生 XML + ViewBinding + Material 3（Dark）+ Coroutines / StateFlow
- **SDK 要求**：`minSdk = 26`、`targetSdk = 34`、`compileSdk = 34`、JDK 17、Gradle Kotlin DSL

```bash
# 编译 Debug APK
./gradlew :app:assembleDebug

# 运行本地单元测试
./gradlew :app:testDebugUnitTest

# 部署到已连接的 ADB 设备
./gradlew :app:installDebug
```

## Home Assistant 集成

### 方式一：自定义集成（推荐）

仓库内提供了标准 Home Assistant 自定义集成：[ha_integration/custom_components/clockhub](ha_integration/custom_components/clockhub)，可在 HA 中自动生成一个完整的 **ClockHub 设备**，包含：
- 全部状态传感器（温度、湿度、电量、信号、光照、媒体状态、音量）；
- 媒体/音量/蓝牙音频控制实体；
- 可自定义参数（目标 MAC、Service UUID、厂商 ID、Hex 载荷、广播时长）的 BLE 广播实体及 `clockhub.ble_advertise` 服务。

将 `ha_integration/custom_components/clockhub` 复制到 Home Assistant 配置目录的 `custom_components/` 下并重启 HA，随后在「设置 → 设备与服务 → 添加集成」中搜索 **ClockHub** 即可完成配对。

### 方式二：HTTP 控制接口

开启「允许 HA 控制本机」后，ClockHub 默认监听 `8765` 端口，常用端点如下（请求头携带 `X-ClockHub-Token`）：

- `GET /api/clockhub/ping`：连通性与令牌校验
- `GET /api/clockhub/status`：获取传感器、光照、媒体、音量与蓝牙状态快照
- `POST /api/clockhub/media/{playpause|next|previous}`：媒体播放控制
- `POST /api/clockhub/volume?percent=0..100`（或 `step=±1`）：调节媒体音量
- `POST /api/clockhub/ble/advertise`：发送自定义 BLE 广播（支持 JSON Body 传入 `service_uuids`、`service_data`、`manufacturer_data`、`duration_ms`、`connectable`、`mode`）
- `POST /api/clockhub/bluetooth/audio?state={release|restore}`：释放/恢复经典蓝牙音频链路（需一次性授予 `WRITE_SECURE_SETTINGS`：`adb shell pm grant com.reona.clockhub android.permission.WRITE_SECURE_SETTINGS`）

## 开源协议

本项目采用 [MIT License](LICENSE) 开源。
