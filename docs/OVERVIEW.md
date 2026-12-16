# ClockHub 项目整体说明

ClockHub 是一款面向闲置 OLED Android 手机的**桌面信息中控屏**应用。将手机横置插电常亮，即可同时作为防烧屏桌面时钟、室内温湿度面板（BLE BTHome v2）、室外天气与日程看板、本机媒体控制面板，以及 Home Assistant（HA）局域网双向联动节点（状态推送 + 远程媒体/音量/蓝牙控制与通用 BLE 广播发射器）。

> 本文档面向项目整体理解与二次开发，涵盖架构设计、功能模块、OLED 保护策略、蓝牙能力、HA 集成、权限与安全机制以及构建发布流程；具体协议字节与接口细节见 [API.md](API.md)，Home Assistant YAML/排障手册见 [HA.md](HA.md)。

---

## 1. 技术栈与工程约束

| 维度 | 规格 / 约定 |
| :--- | :--- |
| **包名与版本** | `com.reona.clockhub` · `versionCode = 1` · `versionName = "1.0.0"` |
| **语言与 UI** | Kotlin + 原生 XML + ViewBinding + Material 3（Dark），纯视图无 Compose |
| **异步与状态** | Kotlin Coroutines + `StateFlow` |
| **SDK 与编译** | `minSdk = 26`（Android 8.0）、`targetSdk = 34`、`compileSdk = 34`、JDK 17、Gradle Kotlin DSL |
| **依赖白名单** | 仅 `core-ktx`、`appcompat`、`material`、`lifecycle-runtime-ktx`、`kotlinx-coroutines-android`；**无 KSP/KAPT 注解处理器，无 Google Play Services** |
| **持久化与网络** | 系统原生 `SharedPreferences` + Android Keystore（AES-GCM）；原生 `HttpURLConnection` / `ServerSocket` |

---

## 2. 整体架构与目录结构

### 2.1 模块协作关系

```mermaid
flowchart LR
    subgraph Android["Android 客户端 (com.reona.clockhub)"]
        UI["MainActivity / SettingsActivity"]
        AppC["AppContainer（进程级单例容器）"]
        Prefs["PrefsManager + SecretStore"]
        BLE_S["BleSensorManager + BTHomeParser"]
        Light["AmbientLightMonitor (TYPE_LIGHT)"]
        Media["DeskMediaListenerService"]
        Weather["OpenMeteoRepository + NativeLocationProvider + HolidayRepository"]
        Sync["HaSyncManager（出站推送）"]
        Srv["ControlServer (:8765 入站 HTTP)"]
        Nsd["NsdBroadcaster (mDNS _clockhub._tcp.)"]
        Adv["BleAdvertiser + BlePayloadTemplate"]
        Link["BleLinkManager (GATT 链路)"]
        AudioP["BluetoothAudioProfiles"]
    end

    Sensor["BTHome v2 温湿度计 (0xFCD2)"] -->|BLE 广播| BLE_S
    ExtAPI["Open-Meteo / Nominatim / BigDataCloud / Nager.Date"] <-->|HTTPS| Weather
    HA["Home Assistant"] <-->|出站 REST / 入站 HTTP| Sync
    HA -->|入站 HTTP| Srv

    UI --> AppC
    AppC --> Prefs
    AppC --> BLE_S
    AppC --> Light
    AppC --> Weather
    AppC --> Sync
    AppC --> Srv
    UI --> Media
    Srv --> Adv
    Srv --> Link
    Srv --> AudioP
    Srv --> Media
```

### 2.2 仓库目录结构

| 路径 | 职责说明 |
| :--- | :--- |
| [MainActivity.kt](../app/src/main/java/com/reona/clockhub/MainActivity.kt) | 桌面常亮主屏：时钟/天气/传感器/媒体渲染、滑动手势、OLED 保护与刷新率锁定 |
| [SettingsActivity.kt](../app/src/main/java/com/reona/clockhub/SettingsActivity.kt) | 设置页：BLE 扫描绑定、显示与 OLED 进阶调节、手动/自动定位、HA 配对与权限自检 |
| [ble/](../app/src/main/java/com/reona/clockhub/ble) | `BTHomeParser`、`BleSensorManager`、`BleAdvertiser`、`BleAdvertiseSpec`、`BlePayloadTemplate`、`BleLinkManager`、`BluetoothAudioProfiles` |
| [ha/](../app/src/main/java/com/reona/clockhub/ha) | `ControlServer`、`HaClient`、`HaSyncManager`、`NsdBroadcaster`、`AndroidBatteryReader` 及各 Android 桥接实现 |
| [media/](../app/src/main/java/com/reona/clockhub/media) | `DeskMediaListenerService`（基于 `NotificationListenerService` + `MediaSessionManager`） |
| [sensor/](../app/src/main/java/com/reona/clockhub/sensor) | `AmbientLightMonitor`（进程级常驻光感采样与 3 点滑动平均） |
| [weather/](../app/src/main/java/com/reona/clockhub/weather) | `NativeLocationProvider`、`OpenMeteoRepository`、`HolidayRepository` |
| [ui/](../app/src/main/java/com/reona/clockhub/ui) | `PixelDitherEffect`（API 33+ 运行时着色器抖动）、`WeatherIconMapper`（WMO 天气码映射） |
| [model/](../app/src/main/java/com/reona/clockhub/model) | `SensorState`、`WeatherState`、`MediaState`、`AmbientLightState` 不可变状态模型 |
| [util/](../app/src/main/java/com/reona/clockhub/util) | `AppContainer`、`PrefsManager`、`SecretStore` |
| [app/src/test/](../app/src/test/java/com/reona/clockhub) | 纯 JVM 单元测试（`BTHomeParserTest`、`BlePayloadTemplateTest`、`ControlServerTest`、`HaClientTest`、`HolidayAndLocationTest`） |
| [ha_integration/custom_components/clockhub/](../ha_integration/custom_components/clockhub) | 标准 Home Assistant 自定义集成（Config Flow、实体平台、`ble_advertise` 服务） |
| [.github/workflows/release.yml](../.github/workflows/release.yml) | GitHub Actions 自动测试、Lint、Release APK 签名与 HA 集成打包发布工作流 |

---

## 3. 核心功能模块

### 3.1 桌面主屏与手势交互（`MainActivity`）

- **时钟与日程**：等宽数字（`tnum`）大号时间、日期与星期；结合当前定位国家码从 Nager.Date 获取并整年缓存公共节日，在日期旁显示当日节日。
- **电池健康提示**：监听 `ACTION_BATTERY_CHANGED`；外接供电显示 `⚡ xx%`，当电池温度 `>= 38.0°C`（`380` tenths）时高亮橙色高温警告 `⚠ xx% · yy.y°C`。
- **室外天气与定位**：
  - 支持系统原生定位（`NETWORK_PROVIDER` / `PASSIVE_PROVIDER`）或手动经纬度输入；
  - 反向地理编码按「Nominatim → 系统 `Geocoder` → BigDataCloud」三级回退并按 `0.001°` 精度本地缓存；
  - Open-Meteo 天气每 30 分钟刷新一次（失败 5 分钟重试），支持离线缓存回显。
- **本机媒体控制与快捷方式**：
  - 授予通知使用权后，通过 `DeskMediaListenerService` 实时读取活跃媒体会话的歌名、歌手、专辑封面与播放状态，提供上一曲 / 播放暂停 / 下一曲控制与点击跳转原播放 App；
  - 未授权或无活跃媒体时，自动通过 `Intent.CATEGORY_APP_MUSIC` 解析本机音乐 App 显示快捷入口（无写死包名）。
- **触控手势**：
  - **左侧上下滑动**：调节应用窗口亮度（受「亮度上限」约束；开启「使用系统亮度」时弹出提示不强行覆盖）；
  - **右侧上下滑动**：调节系统媒体音量（`STREAM_MUSIC`）；
  - **长按屏幕**或**双击右下角隐形热区**：进入 [SettingsActivity](../app/src/main/java/com/reona/clockhub/SettingsActivity.kt)（主界面滑动会避开系统边缘手势区和媒体按钮区域）。

### 3.2 多层 OLED 防烧屏保护

针对旧 OLED 手机长期常亮场景，内置 5 层可独立开关的保护策略：

| 保护层 | 机制与参数范围 | 适用条件 |
| :--- | :--- | :--- |
| **1. 像素位移 + 微抖** | 每 2 分钟在 9 点网格（`±10 dp`）随机跳点，每 30 秒叠加 `±2 px` 随机抖动并对齐整数物理像素 | 全机型（可关闭） |
| **2. 像素级子像素抖动** | 通过 `RuntimeShader` + `RenderEffect` 将画面划分为网格，每个周期仅点亮单元内 1 个像素并轮换（7 档强度：2×1 竖条纹 `1/2` 至 4×4 `1/16`；轮换周期 10–300 秒，默认 120 秒）。采用预构建 `RenderEffect` 数组切换，规避部分 GPU 驱动 `setFloatUniform` 失效问题 | Android 13+（API 33+），低版本自动禁用 |
| **3. 光感 / 定时夜间模式** | 光感低于阈值（1–30 lx，默认 5 lx）持续 5 秒切入夜间，高于 `阈值 + 10 lx` 退出；或启用 23:00–07:00 定时夜间。夜间压低窗口亮度（1%–30%，默认 2%）与内容透明度（20%–90%，默认 42%），并可开启「夜间极简布局」隐藏次要卡片仅保留时钟日期 | 兼容无光感设备（自动回退定时模式或常亮） |
| **4. 亮度上限与深度休眠** | 日间手动亮度上限可设为 30%–100%（默认 80%）；可配置「定时深度休眠」时段（跨夜或日间均支持），时段内全黑遮罩（最低亮度）停止像素发光，轻触唤醒 20 秒 | 全机型（可选） |
| **5. 待机低刷新率锁定** | 主屏闲置时自动锁定同分辨率下最接近 `30 Hz` 的刷新率档位（如部分高刷机型的 60 Hz 最低档），避免微抖触发 120 Hz VRR；跳转设置页时临时恢复最高刷新率 600 ms | 取决于屏幕支持的显示模式 |

### 3.3 蓝牙与传感器能力（`ble/`）

1. **BTHome v2 被动温湿度监测（`BleSensorManager` + `BTHomeParser`）**
   - 扫描并解析标准未加密 BTHome v2（Service UUID `0xFCD2`）广播，自动合并同一传感器分包发送的温度（`0x02`）、湿度（`0x03` / `0x2E`）、电量（`0x01`）、电压（`0x0C`）等字段，安全跳过气压/光照/CO₂ 等已知长度对象；
   - 90 秒无有效包标记离线；内置扫描看门狗，若硬件地址过滤（`ADDRESS_FILTER`）连续无包则自动回退到全扫描软件过滤（`ANY_ADDRESS`），应对部分 OEM 后台扫描限制。
2. **通用 BLE 广播与 MAC 模板引擎（`BleAdvertiser` + `BlePayloadTemplate`）**
   - 通过 `POST /api/clockhub/ble/advertise` 发送任意 `service_uuids`（支持 16/32/128-bit）、`service_data`、`manufacturer_data`，支持配置 `duration_ms`（1000–15000 ms）、`connectable`、`include_name`、`include_tx_power` 与 `mode`（`low_power` / `balanced` / `low_latency`）；
   - 当传入 `mac` 参数时，支持在 UUID 与 Hex 载荷中使用 `{mac}`、`{mac_upper}`、`{mac_rev}`、`{mac_rev_upper}` 及切片 `{mac[start:end]}` / `{mac_rev[start:end]}` 占位符，可无代码改动适配各类依赖广播传 MAC 的设备唤醒或控制协议。
3. **已配对 BLE GATT 链路保持（`BleLinkManager`）**
   - 对手机已系统配对的 LE / Dual 设备按需建立并保持最多 4 条 GATT 链路（不读写 characteristic，纯链路占用/释放）。
4. **经典蓝牙音频释放（`BluetoothAudioProfiles`）**
   - 通过读写系统全局设置 `Settings.Global.bluetooth_disabled_profiles`（写入 `HFP (1 shl 1) | A2DP (1 shl 2) = 6`）断开已连接的蓝牙音箱/耳机，使其可被其他主机接管，同时保持蓝牙总开关与 BLE 扫描/广播正常运行；
   - 优先使用开发级权限 `WRITE_SECURE_SETTINGS`（`adb shell pm grant`），未授予时回退至 Root（`su -c`）；两者皆不可用时在设置页自动隐藏开关，不阻塞主功能。

---

## 4. Home Assistant 双向集成

ClockHub 支持两种互补的对接方式，可单独或配合使用（详细配置见 [HA.md](HA.md)）：

### 4.1 方式一：内置 HA 自定义集成（推荐）

集成目录位于 [ha_integration/custom_components/clockhub](../ha_integration/custom_components/clockhub)，复制到 HA 的 `custom_components/` 并重启后，支持通过 Android 原生 `NsdManager` 广播的 `_clockhub._tcp.local.` 在 HA 中**自动发现**（也可手动输入手机 IP、端口与配对令牌），生成以下实体与服务：

| 平台 | 实体 / 服务 | 说明 |
| :--- | :--- | :--- |
| **`sensor` (9)** | `indoor_temperature`、`indoor_humidity`、`indoor_battery`、`indoor_rssi`、`illuminance`、`media_state`、`media_volume`、`phone_battery`、`phone_battery_temperature` | 室内温湿度、光照、媒体状态与音量，以及手机本体电量与电池温度 |
| **`binary_sensor` (4)** | `indoor_online`、`media_playing`、`audio_released`、`phone_charging` | 温湿度计在线、媒体播放、蓝牙音频释放、手机外接供电状态 |
| **`button` (6)** | 上一曲、播放/暂停、下一曲、音量 +、音量 -、**发送 BLE 广播** | 快捷媒体/音量按钮，以及按草稿实体参数触发 BLE 广播的按钮 |
| **`switch` (3)** | 禁用蓝牙音频、强制深度休眠、强制夜间模式 | 切换 `bluetooth_disabled_profiles`、远程深度休眠黑屏与夜间模式覆盖 |
| **`number` (3)** | 媒体音量调节（0–100%）、屏幕亮度调节（1–100%）、BLE 广播时长（1000–15000 ms） | 滑块调音量/屏幕亮度 + 广播持续时间配置 |
| **`select` (1)** | BLE 广播模式 | 选择 `low_power`、`balanced`、`low_latency` |
| **`text` (4)** | `BLE 模板 MAC`、`BLE Service UUID`、`BLE 厂商 ID`、`BLE 自定义载荷 (Hex)` | 在 HA 面板持久化编辑通用 BLE 广播参数（支持 `{mac}` 模板） |
| **`service` (2)** | `clockhub.ble_advertise`、`clockhub.notify` | 通用 BLE 广播服务与桌面临时通知横幅服务 |

### 4.2 方式二：出站推送 + 入站 HTTP 控制（零配置轮询）

- **出站状态推送（`HaSyncManager`）**：填写 HA 地址与长期访问令牌后，每 3 秒判定一次并按需通过 `POST /api/states/<entity_id>` 推送 13 个实体（温湿度 4 个、照度 1 个、媒体 2 个、音量 1 个、蓝牙音频释放 1 个、本机 IP `sensor.clockhub_ip` 1 个、手机本体电量/温度/供电 3 个），带 60 秒心跳与 5–60 秒指数退避重试。
- **入站控制服务（`ControlServer`）**：开启「允许 HA 控制本机」后监听 `0.0.0.0:8765`（端口可调 1024–65535）并自动通过 mDNS 注册 `_clockhub._tcp.`，使用 `X-ClockHub-Token` / `Authorization: Bearer` / `?token=` 恒定时间校验（`MessageDigest.isEqual`），提供：
  - `GET /api/clockhub/ping`、`GET /api/clockhub/status`
  - `POST /api/clockhub/media/{playpause|next|previous}`
  - `POST /api/clockhub/volume?value=0..100` 或 `?step=±n|up|down`
  - `POST /api/clockhub/screen/{sleep|night|brightness|notify}`（远程深度休眠、夜间模式覆盖、亮度调节与临时横幅通知）
  - `POST /api/clockhub/ble/advertise`（支持 JSON/Query 与 `{mac}` 模板）
  - `GET /api/clockhub/ble/paired`、`GET /api/clockhub/ble/links`、`POST /api/clockhub/ble/connect`、`POST /api/clockhub/ble/disconnect`
  - `POST /api/clockhub/bluetooth/audio?state={release|restore}`

---

## 5. 权限、安全与设备兼容性

### 5.1 权限分级与降级行为

| 权限 | 用途 | 未授予时行为 |
| :--- | :--- | :--- |
| `BLUETOOTH_SCAN` / `CONNECT` / `ADVERTISE`（API 31+）或 `BLUETOOTH` / `ADMIN`（API 26–30） | BLE 温湿度扫描、GATT 链路与 BLE 广播 | 仅禁用对应 BLE 功能；时钟、天气、媒体正常工作 |
| `ACCESS_COARSE_LOCATION` / `ACCESS_FINE_LOCATION` | 原生定位与 Android 8–11 BLE 扫描 | 可在设置页切换为手动输入经纬度获取天气 |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | 读取与控制本机媒体会话 | 主屏自动隐藏媒体控制或仅展示音乐 App 快捷入口 |
| `WRITE_SECURE_SETTINGS`（开发级） | 免 Root 读写 `bluetooth_disabled_profiles` | 回退 `su -c`；均不可用时设置页隐藏「禁用蓝牙音频」开关 |

### 5.2 凭据安全

- **HA 长期访问令牌**：由 [SecretStore.kt](../app/src/main/java/com/reona/clockhub/util/SecretStore.kt) 使用 Android Keystore（AES-GCM）加密后才写入 `SharedPreferences`，不以明文落盘。
- **本机入站配对令牌**：本地随机生成 32 位十六进制密钥，用于局域网内鉴权，可在设置页随时点击「重新生成配对令牌」作废旧令牌。
- **构建签名隔离**：`keystore.properties`、`*.jks`、`*.keystore` 均已加入 [.gitignore](../.gitignore)，CI 签名通过 GitHub Secrets 注入。

---

## 6. 构建、测试与发布流程

### 6.1 本地常用命令

```bash
# 运行全部本地 JVM 单元测试
./gradlew :app:testDebugUnitTest

# 静态代码检查
./gradlew :app:lintDebug

# 编译 Debug / 签名 Release APK
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease

# 部署到已连接的 ADB 设备（Android CLI 或标准 ADB 二选一）
android install --apks=app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

### 6.2 单元测试覆盖

| 测试类 | 覆盖范围 |
| :--- | :--- |
| [BTHomeParserTest.kt](../app/src/test/java/com/reona/clockhub/ble/BTHomeParserTest.kt) | BTHome v2 解析、负温有符号解析、多包增量合并、跳过已知长度未知对象、90s 离线判定 |
| [BlePayloadTemplateTest.kt](../app/src/test/java/com/reona/clockhub/ble/BlePayloadTemplateTest.kt) | MAC 格式归一化、`{mac}` / `{mac_rev}` / 切片模板展开与非法模板错误码、UUID 扩展与 Hex 解析 |
| [ControlServerTest.kt](../app/src/test/java/com/reona/clockhub/ha/ControlServerTest.kt) | Socket 路由、恒定时间 Token 鉴权、状态快照、媒体/音量、模板 BLE 广播、GATT 链路与音频释放 |
| [HaClientTest.kt](../app/src/test/java/com/reona/clockhub/ha/HaClientTest.kt) | URL 归一化、出站状态 JSON 构造、HTTP 错误映射 |
| [HolidayAndLocationTest.kt](../app/src/test/java/com/reona/clockhub/weather/HolidayAndLocationTest.kt) | Nager.Date 节假日 JSON 解析、Nominatim / BigDataCloud 反向地理编码解析 |

### 6.3 GitHub Actions 自动发布

[.github/workflows/release.yml](../.github/workflows/release.yml) 在推送 `v*` Tag（或手动 `workflow_dispatch`）时自动执行：
1. `validate-ha`：编译检查 HA 自定义集成 Python 代码并运行 Home Assistant 官方 `hassfest` 校验；
2. `build`：运行 `./gradlew :app:testDebugUnitTest :app:lintDebug`，解码签名 Secrets 后构建 `:app:assembleRelease`（未配置 Secrets 时自动产出 `unsigned` 包）；
3. 打包 `ClockHub-<tag>-release.apk` 与 `clockhub-ha-integration-<tag>.zip` 并自动创建 GitHub Release。
