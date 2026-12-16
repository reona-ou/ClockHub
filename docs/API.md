# API 与接口速查（ClockHub）

> 本文件只收集**外部接口、平台 API、依赖坐标、协议字段**这类"查一下就够"的事实，不含产品决策与交互规格（那些见项目指引）。
> 所有示例报文均为**按协议规则推演**，非实机抓包，仅用于说明字节序。

---

## 1. 依赖坐标（唯一白名单）

```kotlin
implementation("androidx.core:core-ktx:1.13.1")
implementation("androidx.appcompat:appcompat:1.7.0")
implementation("com.google.android.material:material:1.12.0")
implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
```

无注解处理器（无 KSP / KAPT），无 Google Play Services。

---

## 2. HTTP：Open-Meteo 天气

- **端点**（GET，免鉴权、无 API Key）：
  ```text
  https://api.open-meteo.com/v1/forecast
    ?latitude={lat}&longitude={lon}
    &current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code
    &daily=temperature_2m_max,temperature_2m_min
    &timezone=auto&forecast_days=1
  ```

- **响应结构**（只取以下字段，其余忽略）：
  ```json
  {
    "current": {
      "temperature_2m": 9.4,
      "relative_humidity_2m": 52,
      "apparent_temperature": 7.1,
      "weather_code": 3
    },
    "daily": {
      "temperature_2m_max": [12.1],
      "temperature_2m_min": [4.8]
    }
  }
  ```

| 字段 | 类型 | 含义 |
| :-- | :-- | :-- |
| `current.temperature_2m` | float | 室外温度 ℃ |
| `current.relative_humidity_2m` | int | 室外相对湿度 % |
| `current.apparent_temperature` | float | 体感温度 ℃ |
| `current.weather_code` | int | WMO 天气码，见 §6 |
| `daily.temperature_2m_max[0]` | float | 今日最高 ℃ |
| `daily.temperature_2m_min[0]` | float | 今日最低 ℃ |

- **调用约束**：`HttpURLConnection`，`connectTimeout = 8000`、`readTimeout = 8000`，`org.json.JSONObject` 解析；`daily` 为数组，取下标 `0`。

### 2.1 反向地理编码（OpenStreetMap Nominatim 优先 → 系统 `Geocoder` → BigDataCloud 兜底）

- **Nominatim 端点**（GET，需带 `User-Agent: ClockHub/1.0`）：
  ```text
  https://nominatim.openstreetmap.org/reverse
    ?format=jsonv2&lat={lat}&lon={lon}&zoom=14&addressdetails=1&accept-language=zh-CN,ja,en
  ```
- **BigDataCloud 兜底端点**（GET，免鉴权）：
  ```text
  https://api.bigdatacloud.net/data/reverse-geocode-client
    ?latitude={lat}&longitude={lon}&localityLanguage={lang}
  ```
- **解析字段**：取 `address.city` + `address.city_district`/`suburb`（无空格拼接如 `某市某区`）与 `country_code`；按 `0.001°`（约 110 m）精度缓存至本地。

### 2.2 公共节日（Nager.Date）

- **端点**（GET，免鉴权、无 API Key）：
  ```text
  https://date.nager.at/api/v3/PublicHolidays/{year}/{countryCode}
  ```
- **响应字段**：数组每项取 `date`（`YYYY-MM-DD`）与 `localName`（回退 `name`），按 `(year, countryCode)` 整年缓存在本地。

---

## 3. BLE 被动广播：BTHome v2

- **Service Data UUID**：`0000fcd2-0000-1000-8000-00805f9b34fb`（16 位短 UUID `0xFCD2`）
- **读取方式**：`scanResult.scanRecord?.getServiceData(ParcelUuid.fromString("0000fcd2-..."))`
- **首字节 `deviceInfo` 校验**：`(b and 0xE0) == 0x40`（BTHome v2）且 `(b and 0x01) == 0`（未加密）；不满足则整包丢弃。
- **TLV 结构**：`[objectId:1B][data:N B]` 顺序排列，多字节均为**小端序**。

| objectId | 字段 | 类型 | 长度 | 换算 |
| :-- | :-- | :-- | :-- | :-- |
| `0x00` | packet id | uint8 | 1 | 采样周期递增，用于去重 |
| `0x01` | 电量 | uint8 | 1 | ×1 % |
| `0x02` | 温度 | sint16 LE | 2 | ×0.01 ℃（负温需按有符号解析） |
| `0x03` | 湿度 | uint16 LE | 2 | ×0.01 % |
| `0x0C` | 电池电压 | uint16 LE | 2 | ×0.001 V |
| `0x2E` | 湿度（备用） | uint8 | 1 | ×1 % |

- **参考设备**：支持明文 BTHome v2（`0xFCD2`）广播的温湿度计（例如 `MJWSD06MMC` / pvvx 等，示例 MAC `AA:BB:CC:DD:EE:FF`、关闭加密）。
- **报文示意**（非实机抓包）：

  ```text
  data1  40 2A 01 57 02 24 09 03 26 16
         └v2  └pid └87% └23.40℃  └56.70%

  data2  40 2B 01 57 0C 81 0B
         └v2  └pid └87% └2.945 V
  ```

  两包字段不重叠，解析后需按 objectId 增量合并。

- **未解码对象**：长度已知的 objectId（`0x04` 气压、`0x05` 光照、`0x0A` 能量、`0x12` CO₂、`0x14` 水分、`0x3F` 旋转等，见 `BTHomeParser.SKIPPABLE_OBJECT_LENGTHS`）按长度跳过并继续解析后续字段；只有长度未知的 objectId 才终止该帧尾部解析（避免错位读出脏数据）。

---

## 4. Android 平台 API 速查

| 能力 | API | 关键点 |
| :-- | :-- | :-- |
| BLE 扫描 | `BluetoothAdapter.getBluetoothLeScanner().startScan(filters, settings, callback)` | 已绑定 MAC 时用 `ScanFilter.Builder().setDeviceAddress(mac)` 下沉过滤；监听用 `ScanSettings.SCAN_MODE_LOW_LATENCY`（2.5 s 广播间隔 + 常亮插电场景，优先不漏包），发现用同为 LOW_LATENCY 的无过滤扫描；系统限后台 30 s 内启停 ≤ 5 次，故只在 `ON_START`/`ON_STOP` 启停 |
| 扫描结果 | `ScanResult.getDevice().getAddress()` / `.getName()` / `getRssi()` / `getScanRecord()` | Android 12+ 读设备名需 `BLUETOOTH_CONNECT` |
| 定位 | `LocationManager.getLastKnownLocation(provider)`、`getCurrentLocation(provider, cancelSignal, executor, consumer)`（API 30+）、`requestSingleUpdate(provider, listener, looper)`（API 26–29，已废弃仍可用） | provider 取 `NETWORK_PROVIDER` / `PASSIVE_PROVIDER`；`Location` 提供 `latitude` / `longitude` / `time` / `accuracy` |
| 通知使用权 | `NotificationListenerService`，`onListenerConnected()` 内取 `notificationManager` 状态；授权状态读 `Settings.Secure.getString(cr, "enabled_notification_listeners")` | Manifest 需 `BIND_NOTIFICATION_LISTENER_SERVICE` + `<action android:name="android.service.notification.NotificationListenerService"/>` |
| 媒体会话 | `MediaSessionManager.getActiveSessions(ComponentName(ctx, <NotificationListenerService 子类>::class.java))` → `List<MediaController>` | `playbackState?.state` 判 `STATE_PLAYING` / `STATE_PAUSED`；`metadata?.getString(METADATA_KEY_TITLE / METADATA_KEY_ARTIST)`；控制走 `controller.transportControls` 的 `play() / pause() / skipToNext() / skipToPrevious()` |
| 媒体音量 | `AudioManager.getStreamMaxVolume(STREAM_MUSIC)` / `getStreamVolume(STREAM_MUSIC)` / `setStreamVolume(STREAM_MUSIC, index, 0)` | 档位是 `0..max` 的整数，非 0–100；读无需权限，写 `STREAM_MUSIC` 无需运行时权限（`MODIFY_AUDIO_SETTINGS` 为普通权限）；勿扰只约束铃声流；固定音量设备会抛异常，需 `runCatching` 兜底 |
| 光感 | `SensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)`，`SensorEvent.values[0]` | 单位 lux；无该传感器时 `getDefaultSensor` 返回 null，需兜底 |
| 电池 | `registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))` 返回的 sticky intent | `BatteryManager.EXTRA_TEMPERATURE` 为 **0.1 ℃ 的整数**（`380` = 38.0 ℃）；`EXTRA_STATUS` / `EXTRA_PLUGGED` / `EXTRA_LEVEL` / `EXTRA_SCALE` |
| 时钟 | `TextClock` + `android:fontFeatureSettings="tnum"` | 用 `format24Hour` / `format12Hour` 控制格式 |
| 窗口亮度 | `window.attributes = window.attributes.apply { screenBrightness = f }`（`0.01f..1.0f`） | 仅当前窗口生效，不改系统设置 |
| 全屏常亮 | `WindowCompat.setDecorFitsSystemWindows(window, false)` + `WindowInsetsControllerCompat` 隐藏系统栏；`FLAG_KEEP_SCREEN_ON` | 横屏锁 `sensorLandscape` |

---

## 5. 权限 ↔ API 对应

| 权限 | 版本约束 | 对应 API |
| :-- | :-- | :-- |
| `BLUETOOTH` / `BLUETOOTH_ADMIN` | `maxSdkVersion="30"` | Android 8–11 的 `BluetoothLeScanner` |
| `BLUETOOTH_SCAN` | API 31+ | 扫描 `0xFCD2` 广播 |
| `BLUETOOTH_CONNECT` | API 31+ | 读取 `ScanResult` 的设备名；BLE 建链 / 断链（§7.4） |
| `BLUETOOTH_ADVERTISE` | API 31+ | `BluetoothLeAdvertiser.startAdvertising`（通用 BLE 广播，见 §8） |
| `ACCESS_COARSE_LOCATION` + `ACCESS_FINE_LOCATION` | 全版本 | `LocationManager`；同时是 Android 8–11 BLE 扫描前置条件 |
| `INTERNET` + `ACCESS_NETWORK_STATE` | 全版本 | Open-Meteo 请求与联网状态判断 |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | 全版本（service 级） | `MediaSessionManager.getActiveSessions` |
| `WRITE_SECURE_SETTINGS` | 全版本（development 级） | 写 `bluetooth_disabled_profiles` 释放 A2DP / HFP（§7.5）；需 `pm grant` 一次性授予 |

---

## 6. WMO 天气码映射（`WeatherIconMapper`）

| weather_code | 天气 | 图标语义 |
| :-- | :-- | :-- |
| `0` | 晴 | `wb_sunny` |
| `1` / `2` | 大部晴 / 局部多云 | `partly_cloudy_day` |
| `3` | 阴 | `cloud` |
| `45` / `48` | 雾 / 雾凇 | `foggy` |
| `51` / `53` / `55` | 毛毛雨（弱/中/强） | `grain` |
| `56` / `57` | 冻毛毛雨 | `weather_mix` |
| `61` / `63` / `65` | 雨（小/中/大） | `rainy` |
| `66` / `67` | 冻雨 | `weather_mix` |
| `71` / `73` / `75` | 雪（小/中/大） | `weather_snowy` |
| `77` | 米雪 | `weather_snowy` |
| `80` / `81` / `82` | 阵雨（弱/中/强） | `showers` |
| `85` / `86` | 阵雪 | `snowing` |
| `95` | 雷阵雨 | `thunderstorm` |
| `96` / `99` | 雷阵雨伴冰雹 | `thunderstorm` |

未匹配的码统一回退到 `cloud`。

---

## 7. Home Assistant 集成

### 7.1 上报（ClockHub → HA，出站 REST）

- **认证**：`Authorization: Bearer <长期访问令牌>`；请求体 `Content-Type: application/json`
- **接口**：`POST {baseUrl}/api/states/{entity_id}`
  ```json
  {"state":"23.45","attributes":{"unit_of_measurement":"°C","device_class":"temperature","state_class":"measurement"}}
  ```
- **连通性测试**：`GET {baseUrl}/api/` → `{"message":"API running."}`；`401/403` 表示令牌无效
- **实体**（REST 创建，HA 重启后会消失，下一次推送自动重建）：

| entity_id | state 格式 | device_class | 单位 |
| :-- | :-- | :-- | :-- |
| `sensor.clockhub_indoor_temperature` | `%.2f` | `temperature` | `°C` |
| `sensor.clockhub_indoor_humidity` | `%.1f` | `humidity` | `%` |
| `sensor.clockhub_indoor_battery` | 整数 | `battery` | `%` |
| `sensor.clockhub_indoor_rssi` | 负整数 | `signal_strength` | `dBm` |
| `sensor.clockhub_illuminance` | 整数 | `illuminance` | `lx` |
| `sensor.clockhub_media` | 曲名 / `无媒体` | — | — |
| `binary_sensor.clockhub_media_playing` | `on` / `off` | `running` | — |
| `sensor.clockhub_volume` | `0`–`100` | — | `%` |
| `binary_sensor.clockhub_audio_released` | `on` / `off` | — | — |
| `sensor.clockhub_ip` | IPv4 字符串 | — | — |

- `sensor.clockhub_illuminance` 来自**手机自带光感**（`TYPE_LIGHT`），不是 BLE 温湿度计；无光感的机型不会创建该实体。属性里额外带 `raw_lux`（未平滑的单帧值）、`threshold_lux`（手机夜间模式阈值）与 `is_dark`（是否低于阈值），方便自动化直接引用。
- 光感在进程存活期间**常驻采样**（`AmbientLightMonitor`），不随界面前后台切换停更；上报值取 3 点滑动平均，`raw_lux` 保留原值。
- 媒体 / 音量 / 蓝牙释放 / IP 四个实体让 HA **不必轮询固定 IP**：状态全由手机推送。`sensor.clockhub_ip` 的属性 `base_url` = `http://<当前IPv4>:<端口>`，正是 `rest_command` 里 `url` 要模板化的那个前缀（动作类命令仍需 HA 拨手机）。
- 属性：媒体带 `title` / `artist` / `app` / `available` / `playing`；音量带 `volume`（平台档位）/ `max` / `muted`；蓝牙带 `audio_mask` / `secure_settings`；IP 带 `port` / `base_url` / `control_enabled`。

- **节奏**：3 s 判定一次。传感器：距上次满 30 s 必发；温变 ≥ 0.2 ℃ 或湿变 ≥ 1 % 且距上次 ≥ 10 s 立即补发；电量 / RSSI 仅在变化或满 10 min 时随包发送。环境光独立计时：最多 60 s 一次，变化 ≥ 10 lx 或跨过 `lightThresholdLux` 且距上次 ≥ 10 s 立即补发。设备通道（媒体 / 音量 / 蓝牙 / IP）：**变化即发**，另有 60 s 心跳（内容不变时 HA 不产生新的 state change，只用于 HA 重启后重建实体）。三条通道互不阻塞，没绑温湿度计时光感与媒体照常上报。
- **重试**：失败按 5 → 10 → 30 → 60 s 退避；令牌类错误不阻断循环，只反映在设置页状态

### 7.2 入站控制（HA → ClockHub，本机 HTTP 服务）

- **监听**：`0.0.0.0:8765`（默认，设置页可改 1024–65535），仅在「允许 HA 控制本机」开启时启动
- **鉴权**（三选一，`MessageDigest.isEqual` 恒定时间比较）：
  - `X-ClockHub-Token: <配对令牌>`
  - `Authorization: Bearer <配对令牌>`
  - `?token=<配对令牌>`
  - 不匹配返回 `401 {"ok":false,"error":"unauthorized"}`

| 方法 | 路径 | 说明 |
| :-- | :-- | :-- |
| `GET` | `/api/clockhub/ping` | 存活检查：`{"ok":true,"name":"ClockHub"}` |
| `GET` | `/api/clockhub/status` | 传感器 + 环境光 + 媒体 + 音量 + 通知使用权快照 |
| `POST` | `/api/clockhub/media/playpause` | 播放 / 暂停（`playpause` / `play_pause` / `toggle` 同义） |
| `POST` | `/api/clockhub/media/next` | 下一曲 |
| `POST` | `/api/clockhub/media/previous` | 上一曲（`previous` / `prev` 同义） |
| `POST`/`GET` | `/api/clockhub/volume?value=0-100` | 按百分比设置媒体音量（`STREAM_MUSIC`） |
| `POST`/`GET` | `/api/clockhub/volume?step=n` | 相对调节 n 档，`step` 也接受 `up` / `down`（等价 ±1） |
| `POST`/`GET` | `/api/clockhub/ble/advertise` | 发送通用 BLE 广播（§8）：支持 `service_uuids`、`service_data`、`manufacturer_data` 与 `{mac}` 模板占位符 |
| `GET` | `/api/clockhub/ble/links` | 当前持有的 BLE 链路；带 `?mac=` 时只查一台并返回 `linked` 布尔 |
| `GET` | `/api/clockhub/ble/paired` | 手机已配对的蓝牙设备（HA 从这里取 MAC） |
| `POST` | `/api/clockhub/ble/connect?mac=…` | 建立并保持 GATT 链路（§7.4），`?timeout_ms=3000-15000` 默认 8000 |
| `POST` | `/api/clockhub/ble/disconnect?mac=…` | 断开并释放链路 |
| `POST` | `/api/clockhub/bluetooth/audio?state=release\|restore` | 释放 / 收回经典音频链路（A2DP + HFP），BLE 不受影响（§7.5） |

- **status 响应**：
  ```json
  {
    "ok": true,
    "sensor": {"mac": "AA:BB:CC:DD:EE:FF", "name": "BTHome_Sensor", "temperature": 23.45,
               "humidity": 56.7, "battery": 87, "rssi": -61, "online": true, "age_seconds": 2},
    "light": {"available": true, "lux": 42.6, "raw_lux": 40, "age_seconds": 1},
    "media": {"available": true, "playing": true, "title": "Don't say \"lazy\"",
              "artist": "平沢唯", "app": "com.spotify.music"},
    "audio": {"volume": 8, "max": 15, "percent": 53, "muted": false},
    "notification_access": true,
    "uptime_seconds": 128
  }
  ```
- **音量语义**：`volume` / `max` 是 `AudioManager.STREAM_MUSIC` 的平台档位与档位上限；`percent` 为 `volume/max` 四舍五入的整数百分比，`muted` 等价于 `volume == 0`（不读系统勿扰标记）。写入按百分比换算成档位并钳制在 `0..max`，响应的 `audio` 是**改动后的真实状态**；固定音量设备（部分电视 / 车机）会拒绝 `setStreamVolume`，此时 HTTP 仍返回 `200`，`volume` 保持原值。缺参或 `value` 超出 `0-100` 返回 `400`（`missing_value` / `bad_value` / `bad_step`）
- **通用 BLE 广播端点**：`POST /api/clockhub/ble/advertise`（支持 JSON Body 或 Query 参数），可传入 `mac`、`service_uuids`、`service_data`、`manufacturer_data`、`duration_ms`、`connectable`、`include_name`、`include_tx_power`、`mode`（`low_power` / `balanced` / `low_latency`）。实现见 `ble/BleAdvertiser.kt` 与 `ble/BlePayloadTemplate.kt`。
  - **模板占位符**：当提供 `mac`（支持 `AA:BB:CC:DD:EE:FF` / `AA-BB-…` / 12 位十六进制）时，可在 `service_uuids`、`service_data[].uuid`、`service_data[].hex`、`manufacturer_data[].hex` 中使用 `{mac}`、`{mac_upper}`、`{mac_rev}`、`{mac_rev_upper}` 及切片 `{mac[start:end]}` / `{mac_rev[start:end]}`。若包含占位符但未传 `mac` 返回 `400 missing_mac`；MAC 非法返回 `400 bad_mac`；占位符语法错误返回 `400 bad_template`。
  - **返回语义**：广播**启动确认**后立即返回 `200`，不等广播结束；缺权限 `403`、蓝牙关闭 / 无 BLE 广播能力 `503`、启动失败或确认超时 `500`，body 为 `{"ok":false,"error":"...","code":<ADVERTISE_FAILED_* 或 null>}`。
- **约束**：请求头按 2 KB 上限逐行读取；请求体上限 16 KB（仅 `/api/clockhub/ble/advertise` 使用 JSON Body，其余参数走 query，`step` 解析前会 `trim`，故裸 `+1` 也安全）；响应后即 `Connection: close`；单线程串行处理，单连接读超时 4 s
- **HA 侧配置示例**见 `docs/HA.md`

### 7.3 明文 HTTP 与凭证

- HA 局域网地址通常是 `http://<ip>:8123`，`AndroidManifest.xml` 已设置 `android:usesCleartextTraffic="true"`
- HA 长期访问令牌用 Android Keystore（AES-GCM，密钥不可导出）加密后写入 `SharedPreferences`，不以明文落盘
- 手机配对令牌是本地共享密钥，明文存放以便设置页展示/复制；仅在手机热点或家庭局域网内使用

### 7.4 BLE 链路连接 / 断开

- **只做链路层**：`connectGatt(autoConnect = false, TRANSPORT_LE)` 建链并保持，`disconnect()` + `close()` 释放；**不读也不写任何 characteristic**，因此不需要厂商协议，也控制不了设备功能。
- **目标必须是已配对设备**：MAC 不在 `BluetoothAdapter.getBondedDevices()` 里返回 `404 not_bonded`；`DEVICE_TYPE_CLASSIC` 返回 `400 classic_not_supported`——Android 没有公开的 A2DP / HFP 连接 API（`BluetoothA2dp.connect` 是 `@SystemApi` + `BLUETOOTH_PRIVILEGED`），第三方 App 无法建经典蓝牙链路。
- **并发上限 4 条**，第 5 条返回 `409 too_many_links`；`connect` 与 `disconnect` 都是幂等的，对已持有 / 未持有的 MAC 重复调用同样回 `200`。
- **超时**：`timeout_ms` 钳制在 `3000-15000`（非数字才回 `400 bad_timeout`）；超时回 `500 connect_timeout`，其余失败带 `gatt_status_<n>`。
- **动作只认 `POST`**，避免浏览器预取或图片标签误触发；查询用 `GET`。

| 端点 | 成功响应 |
| :-- | :-- |
| `POST /ble/connect` | `{"ok":true,"action":"ble_connect","link":{"mac":"…","name":"…","age_seconds":0}}` |
| `POST /ble/disconnect` | `{"ok":true,"action":"ble_disconnect","mac":"…"}` |
| `GET /ble/links` | `{"ok":true,"count":1,"links":[…]}`；带 `?mac=` 时 `{"ok":true,"mac":"…","linked":true,"link":{…}}` |
| `GET /ble/paired` | `{"ok":true,"count":2,"devices":[{"mac":"…","name":"…","type":"le\|dual\|classic","bond_state":"bonded","linked":false,"connectable":true}]}` |

- **错误码**：`400 bad_mac / classic_not_supported / missing_mac / bad_timeout`、`403 missing_bluetooth_connect_permission`、`404 not_bonded`、`409 too_many_links`、`503 bluetooth_disabled / bluetooth_adapter_null`、`500` 其余（`connect_timeout`、`gatt_status_133` 等）。
- **两条限制**：链路随进程存活，App 被杀后由系统回收，HA 应把「已连接」当易失状态；后台直连在部分 OEM 上会被降级（`133`），本机常亮前台运行不受影响。

### 7.5 释放经典音频链路（A2DP / HFP）

手机长期占着一台经典蓝牙音箱时，其他主机（如投影仪 / 电视）连不上它。目标是「让手机松手，且不碰 BLE」。

- **机制**：写 `Settings.Global.bluetooth_disabled_profiles` 位掩码（bit1 = HFP，bit2 = A2DP，合计 `6`）。Bluetooth 栈**实时响应**：立刻断开对应配置文件的链路，但适配器保持开启，GATT / LE 完全不受影响——BLE 温湿度计与通用 BLE 广播照常。
- **为什么不是关射频**：`cmd bluetooth_manager disable` 会停掉整颗蓝牙，BLE 扫描与广播一起消失，不满足「断开音箱但保留 BLE」（实测确认）。
- **为什么不是 `BluetoothA2dp.disconnect()`**：该方法 `@hide` + `BLUETOOTH_PRIVILEGED`，第三方 App 调不了，即便有 root 也要走系统签名或 hook。
- **权限**：`WRITE_SECURE_SETTINGS` 是 development 级权限，一次性授予（HyperOS 上 shell 没有 `GRANT_RUNTIME_PERMISSIONS`，需要 root）：

  ```bash
  adb shell su -c 'pm grant com.reona.clockhub android.permission.WRITE_SECURE_SETTINGS'
  ```

  未授予时自动回退到 `su -c settings put …`；两条路都不通则回 `500 secure_settings_not_granted`。
- **路由**：`POST /api/clockhub/bluetooth/audio?state=release|restore`（只认 POST，幂等）

  ```json
  {"ok": true, "state": "release", "profile_mask": 6}
  ```

  `release` 写 `6`（断开 HFP + A2DP），`restore` 写 `0`（系统随即自动回连最后一台 A2DP 设备，实测 6 s 内）；`state` 其他值 `400 bad_state`。
- **状态**：`/status` 增加 `"bluetooth": {"audio_mask": 6, "audio_released": true, "secure_settings": true}`。
- **注意**：这是**持久**的系统设置，重启后依然生效。HA 必须在投影仪关闭时显式 `restore`，否则手机会一直不连音箱；HA 掉线时可在手机上 root 执行 `settings put global bluetooth_disabled_profiles 0` 兜底。

---

## 8. 通用 BLE 广播与 MAC 模板（含设备唤醒示例）

`POST /api/clockhub/ble/advertise` 支持直接发送原始十六进制载荷，也支持通过 `mac` + 模板占位符动态生成设备所需的 Service UUID、Service Data 或 Manufacturer Data（解析实现见 `ble/BlePayloadTemplate.kt`）：

| 占位符 | 示例输入 `11:22:33:44:55:66` 的展开结果 | 说明 |
| :-- | :-- | :-- |
| `{mac}` / `{mac_upper}` | `112233445566` / `112233445566`（大写） | 去分隔符 12 位十六进制 |
| `{mac_rev}` / `{mac_rev_upper}` | `665544332211` / `665544332211`（大写） | 按字节倒序 |
| `{mac[start:end]}` / `{mac_rev[start:end]}` | `{mac[0:6]}` → `112233` | 0 基左闭右开切片（`start` 默认 0、`end` 默认 12） |

### 示例：小米 / 红米投影仪 BLE 唤醒

- **触发前提**：投影仪关机断网后，通过可连接 Legacy BLE 广播的 128-bit Service UUID 唤醒（协议规则：固定前缀 `00 01 02 01 05 03 ff 00 01` + 蓝牙 MAC 倒序 + `00`，对应 UUID 字符串 `00<mac[0:6]>-<mac[6:10]>-<mac[10:12]>01-00ff-030501020100`）。
- **请求体示例**：

  ```json
  {
    "mac": "11:22:33:44:55:66",
    "service_uuids": ["00{mac[0:6]}-{mac[6:10]}-{mac[10:12]}01-00ff-030501020100"],
    "duration_ms": 8000,
    "connectable": true,
    "mode": "balanced"
  }
  ```

  服务端展开为 `00112233-4455-6601-00ff-030501020100` 后交由 `BleAdvertiser` 发送。

- **Android 侧构造**（`BleAdvertiser`）：

  | 项 | 取值 | 说明 |
  | :-- | :-- | :-- |
  | `AdvertiseSettings` | `ADVERTISE_MODE_BALANCED` / `TX_POWER_HIGH` / `setConnectable(true)` / `setTimeout(1–15 s)` | BALANCED 对应 ~250 ms 间隔；`connectable` 会自动带上 `02 01 02` |
  | `AdvertiseData` | 按请求写入 `serviceUuids` / `serviceData` / `manufacturerData` | 需避免在自定义短包中额外开启 `include_name` / `include_tx_power` 导致超长 |
  | 返回时机 | `onStartSuccess` 即返回，最长等 1.5 s | HA `rest_command` 超时 4 s，不能等 5–10 s 广播结束 |
  | 并发 | 每次先 `stopAdvertising` 上一次 | 否则第二次触发得到 `ADVERTISE_FAILED_ALREADY_STARTED`(3) |


