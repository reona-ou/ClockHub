# Home Assistant 对接（ClockHub）

> 手机端入口：设置 → **Home Assistant 集成**。填 HA 地址与长期访问令牌 → 「保存并测试连接」即可把**温湿度 / 环境光 / 媒体状态 / 音量 / 蓝牙释放状态 / 本机 IP** 全部推给 HA（`POST /api/states/…`），HA 侧不需要任何轮询配置，也不依赖手机固定 IP。
> 需要 HA 反向控制媒体（播放/切歌/音量）、让 HA 通过通用 BLE 广播唤醒设备（§7）、把蓝牙音频让给其他设备（§8），或建断 BLE 设备链路（§9）时，再打开「允许 HA 控制本机」——动作类命令仍要拨到手机，但地址同样用 `sensor.clockhub_ip` 模板化，见 §3。

---

## 1. 准备

| 项 | 从哪里拿 |
| :-- | :-- |
| HA 地址 | 例如 `http://192.168.1.10:8123`（默认端口 8123） |
| 长期访问令牌 | HA → 个人资料（左下角头像）→ 安全 → 长期访问令牌 → 创建令牌 |
| 手机配对令牌 | 设置页「HA 侧调用地址」区块里的 32 位十六进制，点「重新生成」会换新 |
| 手机 IP | **不用手动填**：手机每次上报都会带上 `sensor.clockhub_ip`（当前 LAN IPv4）与其 `base_url` 属性 |

> 状态是手机推、命令是 HA 拨。推的方向只认 HA 地址（手机主动出站），拨的方向要手机 IP——但那个 IP 由 `sensor.clockhub_ip` 自己汇报，DHCP 换了地址也会在 3 秒内被发现并重新上报，HA 模板跟着变，**不再需要路由器静态保留**（保留只是让切换更平滑，可选）。
>
> 手机端用 HTTP 明文访问局域网 HA，Manifest 已开启 `usesCleartextTraffic`；HA 令牌在手机本地用
> Android Keystore（AES-GCM）加密后才落盘。

---

## 2. `secrets.yaml`

```yaml
clockhub_token: "在 ClockHub 设置页复制的那串配对令牌"
```

---

## 3. `configuration.yaml`

### 3.1 动作命令（`rest_command`，地址用模板）

`url` 里不放 IP：`sensor.clockhub_ip` 的 `base_url` 属性已经是 `http://<当前IPv4>:<端口>`，换 IP、改端口都不用动 HA 配置。

```yaml
rest_command:
  clockhub_play_pause:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/media/playpause"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_next:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/media/next"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_previous:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/media/previous"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_volume_set:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/volume?value={{ volume }}"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_volume_up:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/volume?step=1"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_volume_down:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/volume?step=-1"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
```

- 不想用模板也可以把 `{{ … }}` 换成 `http://192.168.1.23:8765` 这类死地址，代价是换 IP 就要改 6 处。
- 模板渲染不出地址时（HA 刚重启、`sensor.clockhub_ip` 还没重建），`rest_command` 会报 `Unable to render` / 连接失败——手机端每 60 s 会重推一次，等一分钟即可；这也是**唯一**需要等推送的地方。
- 想要更好读的写法，可以加一个模板实体再引用：

```yaml
template:
  - sensor:
      - name: "ClockHub Base URL"
        unique_id: clockhub_base_url
        state: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}"
        icon: mdi:ip-network
```

### 3.2 状态：全部由手机推送

打开「启用上报」后，手机按 §7.1 的节奏主动 `POST /api/states/<entity_id>`，HA 里**不需要写任何 `sensor:` / `binary_sensor:` 平台**：

| entity_id | 类型 | state | 关键属性 |
| :-- | :-- | :-- | :-- |
| `sensor.clockhub_indoor_temperature` | 温度 | `23.45` | `source_mac`、`age_seconds` |
| `sensor.clockhub_indoor_humidity` | 湿度 | `56.7` | 同上 |
| `sensor.clockhub_indoor_battery` | 电量 | `87` | 同上（10 min 或变化时刷新） |
| `sensor.clockhub_indoor_rssi` | 信号 | `-61` | 同上 |
| `sensor.clockhub_illuminance` | 照度 | `120` | `raw_lux`、`threshold_lux`、`is_dark` |
| `sensor.clockhub_media` | 正在播放 | 曲名（无播放时为 `无媒体`） | `playing`、`artist`、`app`、`available` |
| `binary_sensor.clockhub_media_playing` | 是否在播 | `on` / `off` | `title`、`artist`、`app` |
| `sensor.clockhub_volume` | 媒体音量 | `0`–`100` | `volume`、`max`、`muted` |
| `binary_sensor.clockhub_audio_released` | 蓝牙音频已释放 | `on` / `off` | `audio_mask`、`secure_settings` |
| `sensor.clockhub_ip` | 本机地址 | `192.168.1.23` | `base_url`、`port`、`control_enabled` |

- **推送节奏**：传感器和照度按 §7.1 的节流规则；媒体 / 音量 / 蓝牙 / IP **变化即发**（3 s 内），另有 60 s 心跳。心跳发的是同一份内容，HA 不会因此产生新的历史记录，只用来在 **HA 重启后**把 REST 创建的非持久实体重建回来。
- `sensor.clockhub_media` 的 state 是曲名本身，仪表盘上直接显示曲名；想显示「谁在放」用 `binary_sensor.clockhub_media_playing` 的 `artist` / `app` 属性。
- `sensor.clockhub_volume` 与手机侧边按键调的是同一路（`STREAM_MUSIC`）；`muted` 在 0 档时为真。
- `binary_sensor.clockhub_audio_released` 和 §8 的旧拉取配置**同名**：如果你之前配过 `platform: rest` 的同名实体，请**删掉那段**，否则两边会互相覆盖（值一致，但状态会来回跳）。

> 推送实体在 HA 重启后不是立刻存在的：先 `unknown`，等手机下一次心跳（≤60 s）自动出现。写自动化时用 `numeric_state` / `state` 触发天然不会误动作；用 `condition` 判空也请把 `unavailable` / `unknown` 排除掉。

### 3.3 仍然需要拉取的只有 BLE 链路

§9 的「手机是否持有某条 BLE 链路」按 MAC 查询，属于点对点查询，仍走 `platform: rest`；但地址同样用 `resource_template` 模板化，不写死 IP（见 §9）。

---

## 4. 仪表盘按钮

```yaml
type: horizontal-stack
cards:
  - type: button
    name: 上一曲
    icon: mdi:skip-previous
    tap_action:
      action: perform-action
      perform_action: rest_command.clockhub_previous
  - type: button
    name: 播放 / 暂停
    icon: mdi:play-pause
    tap_action:
      action: perform-action
      perform_action: rest_command.clockhub_play_pause
  - type: button
    name: 下一曲
    icon: mdi:skip-next
    tap_action:
      action: perform-action
      perform_action: rest_command.clockhub_next
```

音量两个方向同理：

```yaml
type: horizontal-stack
cards:
  - type: button
    name: 音量 -
    icon: mdi:volume-minus
    tap_action:
      action: perform-action
      perform_action: rest_command.clockhub_volume_down
  - type: button
    name: 音量 +
    icon: mdi:volume-plus
    tap_action:
      action: perform-action
      perform_action: rest_command.clockhub_volume_up
```

> HA 2024.8 之前把 `perform-action` 写成 `call-service`（字段同名）。

---

## 5. 音量滑块（`input_number` + 自动化）

HA 没有 REST 版 `number` 平台，滑块只能用本地 `input_number` 做"控制面"，再由自动化把值发到手机。手机是唯一事实来源：滑块是**单向**的（HA → 手机），实际音量看 `sensor.clockhub_volume`。

```yaml
input_number:
  clockhub_volume:
    name: ClockHub 音量
    min: 0
    max: 100
    step: 5
    unit_of_measurement: "%"
    icon: mdi:volume-high

automation:
  - alias: ClockHub 音量滑块 → 手机
    triggers:
      - trigger: state
        entity_id: input_number.clockhub_volume
    conditions:
      - condition: template
        value_template: "{{ trigger.to_state.state not in ['unknown', 'unavailable'] }}"
    actions:
      - action: rest_command.clockhub_volume_set
        data:
          volume: "{{ trigger.to_state.state | int(0) }}"
```

- 设置的是 `STREAM_MUSIC` 的音量，与手机右侧上下滑动调的是同一路；百分比会换算成平台档位（老机器通常 15 档，5% 的滑块步长未必精确，取最接近档位）。
- 手机端若开着勿扰，媒体流不受影响；**固定音量设备**（部分电视/车机）会忽略写入，`sensor.clockhub_volume` 会如实停在原值。
- 遥控器/面板上想直接加减一档，用 `rest_command.clockhub_volume_up` / `_down`（等价 `?step=1` / `?step=-1`）。

---

## 6. 自动化示例

### 6.1 离家时暂停桌面音乐

```yaml
automation:
  - alias: 离家时暂停桌面音乐
    triggers:
      - trigger: state
        entity_id: person.me
        to: not_home
    actions:
      - action: rest_command.clockhub_play_pause
```

### 6.2 环境光自动开关灯

手机光感上报 `sensor.clockhub_illuminance`（单位 lx），直接拿它做开关灯触发即可。默认策略是**双阈值 + 持续时间**，避免一朵云飘过或人影晃一下就开关一次：

```yaml
automation:
  - alias: 环境变暗 → 开台灯
    triggers:
      - trigger: numeric_state
        entity_id: sensor.clockhub_illuminance
        below: 40
        for: "00:02:00"
    conditions:
      - condition: numeric_state
        entity_id: sensor.clockhub_illuminance
        above: 0
      - condition: state
        entity_id: light.desk
        state: "off"
    actions:
      - action: light.turn_on
        target:
          entity_id: light.desk

  - alias: 环境变亮 → 关台灯
    triggers:
      - trigger: numeric_state
        entity_id: sensor.clockhub_illuminance
        above: 150
        for: "00:05:00"
    conditions:
      - condition: state
        entity_id: light.desk
        state: "on"
    actions:
      - action: light.turn_off
        target:
          entity_id: light.desk
```

- **40 / 150 这条滞回带是关键**：开灯阈值和关灯阈值拉开，灯自己带来的亮度变化才不会被当成"天亮了"。先看几天 History 里你自己的典型值再定，室内桌面通常白天 100–500 lx、只开台灯 50–150 lx、关灯傍晚 5–30 lx。
- **小心反馈回路**：光感就在这台手机上，台灯照到屏幕会让 lux 立刻上升。如果灯和手机摆得近，会出现「开灯 → lux 升高 → 判为变亮 → 关灯 → 又变暗 → 开灯」的循环。三种解法，按代价从低到高：把手机转向避开灯光直射；把上面两条阈值再拉开；或加一个 `input_boolean` 锁，开灯后锁 30 分钟不再判断。
- **别忘了日落条件**：白天阴天也可能掉到 40 lx 以下。只想晚上开灯就加
  ```yaml
  - condition: sun
    after: sunset
    before: sunrise
  ```
- 推送实体的属性里已经带 `is_dark`（手机自己的夜间模式判定，阈值见 `threshold_lux`），想跟手机端的夜间亮度保持一致时可以直接用
  `value_template: "{{ state_attr('sensor.clockhub_illuminance', 'is_dark') }}"` 做个 template binary sensor。
- 手机端 App 重启后推送实体要等下一次上报（≤60 s）才重建，HA 重启后同理；这段时间实体是 `unknown`，`numeric_state` 触发不会误动作。

---

## 7. 通用 BLE 广播与设备唤醒示例（以投影仪单键开关为例）

部分设备关机后整机断电断网，只能靠特定 BLE 广播唤醒；开机联网后才有实体可查。ClockHub 提供通用的 `POST /api/clockhub/ble/advertise` 端点（支持 `{mac}`、`{mac_rev}`、`{mac[start:end]}` 等模板占位符），下面以小米 / 红米投影仪为例展示配置方式：

```yaml
rest_command:
  clockhub_ble_wake_demo:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/ble/advertise"
    method: post
    timeout: 4
    content_type: "application/json"
    headers:
      X-ClockHub-Token: !secret clockhub_token
    payload: >-
      {
        "mac": "AA:BB:CC:DD:EE:FF",
        "service_uuids": ["00{mac[0:6]}-{mac[6:10]}-{mac[10:12]}01-00ff-030501020100"],
        "duration_ms": 8000,
        "connectable": true,
        "mode": "balanced"
      }

template:
  - switch:
      - name: "投影仪电源"
        unique_id: projector_power_switch
        icon: mdi:projector
        value_template: >-
          {{ states('button.xiaomi_projector_turn_off')
             not in ('unavailable', 'unknown', 'none') }}
        turn_on:
          - action: rest_command.clockhub_ble_wake_demo
        turn_off:
          - action: button.press
            target:
              entity_id: button.xiaomi_projector_turn_off
```

仪表盘只放这一个磁贴即可单键开关；它同时是可被自动化引用的普通开关，离家保底关电器可以直接带上。

- 如果使用仓库自带的 `clockhub` 自定义集成，也可以直接在设备页填写「BLE 模板 MAC」`AA:BB:CC:DD:EE:FF` 和「BLE Service UUID」`00{mac[0:6]}-{mac[6:10]}-{mac[10:12]}01-00ff-030501020100`，或直接调用 `clockhub.ble_advertise` 服务。
- 实体 id 按自己 HA 里的实际值填；`button.xiaomi_projector_turn_off` 为关机按键占位示例。
- `200 advertising_started` 只代表手机**蓝牙广播已发出**；设备从收到广播到开机联网通常需要一段时间，期间开关会短暂显示为关，属正常。
- 手机端需已授予「附近的设备」权限并打开蓝牙总开关，设置页「蓝牙扫描/广播权限」一行会自检；`403` / `503` 的排查见 §10。

---

## 8. 让音箱让给投影仪（释放经典音频链路）

场景：音箱平时连着手机，看电影时要连投影仪——手机不松手，投影仪就连不上。经典蓝牙的 A2DP / HFP 无法由 App 主动断开，但可以按配置文件释放。

```yaml
rest_command:
  clockhub_audio_release:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/bluetooth/audio?state=release"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_audio_restore:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/bluetooth/audio?state=restore"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token

template:
  - switch:
      - name: "禁用蓝牙音频"
        unique_id: clockhub_audio_release_switch
        state: "{{ is_state('binary_sensor.clockhub_audio_released', 'on') }}"
        turn_on:
          - action: rest_command.clockhub_audio_release
        turn_off:
          - action: rest_command.clockhub_audio_restore
```

> 状态源 `binary_sensor.clockhub_audio_released` 现在由手机**推送**（§3.2），不再是拉取实体：命令发出后手机读到新的
> `bluetooth_disabled_profiles`，3 秒内把新状态推回来，开关自己就跟着翻，不需要 `homeassistant.update_entity`。
> 如果你还留着旧版那段 `platform: rest` 的配置，删掉它——同名实体两边写会互相覆盖。

跟投影仪联动（复用 §7 的 `switch.tou_ying_yi_dian_yuan`）：

```yaml
automation:
  - alias: 投影仪开 → 手机让出音箱
    triggers:
      - trigger: state
        entity_id: switch.tou_ying_yi_dian_yuan
        to: "on"
    actions:
      - action: rest_command.clockhub_audio_release
  - alias: 投影仪关 → 手机收回音箱
    triggers:
      - trigger: state
        entity_id: switch.tou_ying_yi_dian_yuan
        to: "off"
    actions:
      - action: rest_command.clockhub_audio_restore
```

- `release` 只关 HFP + A2DP 两个配置文件，**BLE 完全不受影响**：温湿度上报与自定义 BLE 广播照常，`bluetooth_on` 仍是 `1`；`restore` 后系统自动回连最后一台 A2DP 设备。
- 首次调用前要授予 `WRITE_SECURE_SETTINGS`（命令见 `API.md` §7.5）；没授予时返回 `500`，`/status` 的 `bluetooth.secure_settings` 为 `false`。
- 这是**持久**设置：HA 掉线没 restore，手机会一直不连音箱。手机端「设置 → Home Assistant 集成 → 禁用蓝牙音频」就是同一个开关（状态直接读系统设置，与 HA 完全一致），在手机上关掉即可恢复；命令行兜底是 `settings put global bluetooth_disabled_profiles 0`。
- 开关读的是系统设置，不是音箱电源；投影仪拿到音箱后，手机不会自动抢回。

---

## 9. BLE 设备链路连接 / 断开

只针对**已经和手机配对过**的 BLE 设备：HA 可以让手机建立或释放一条 GATT 链路，**不读写任何 characteristic**，所以它不负责让设备执行动作，只管“连着 / 断开”。经典蓝牙耳机、音箱走不了这条路（见 §10 表格最后几行），它们的释放走 §8。

先确认可连的 MAC（`type` 为 `classic` 的 `connectable` 是 `false`）：

```bash
curl -H "X-ClockHub-Token: <配对令牌>" "http://192.168.1.23:8765/api/clockhub/ble/paired"
```

（IP 从 HA 的 `sensor.clockhub_ip` 读，或直接照抄设置页「HA 侧调用地址」里拼好的那一串。）

```yaml
rest_command:
  clockhub_ble_connect:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF"
    method: post
    timeout: 12
    headers:
      X-ClockHub-Token: !secret clockhub_token
  clockhub_ble_disconnect:
    url: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/ble/disconnect?mac=AA:BB:CC:DD:EE:FF"
    method: post
    headers:
      X-ClockHub-Token: !secret clockhub_token

binary_sensor:
  - platform: rest
    name: ClockHub 蓝牙链路
    unique_id: clockhub_ble_link
    resource_template: "{{ state_attr('sensor.clockhub_ip', 'base_url') }}/api/clockhub/ble/links?mac=AA:BB:CC:DD:EE:FF"
    headers:
      X-ClockHub-Token: !secret clockhub_token
    value_template: "{{ value_json.linked }}"
    scan_interval: 15

template:
  - switch:
      - name: "桌面蓝牙设备"
        unique_id: clockhub_ble_link_switch
        state: "{{ is_state('binary_sensor.clockhub_ble_link', 'on') }}"
        turn_on:
          - action: rest_command.clockhub_ble_connect
        turn_off:
          - action: rest_command.clockhub_ble_disconnect
```

- 链路状态是**唯一**还走拉取的信息：它是按 MAC 的点对点查询，且只在你真用这个功能时才需要，所以没有做成全局推送。
- `resource_template` 支持模板，`resource` 不支持——这是这里能摆脱死 IP 的关键；`sensor.clockhub_ip` 暂时是 `unknown` 时，该实体也只是渲染失败、下一轮自动恢复。

- `timeout: 12` 是给建链留余量：默认等 8 s，HA `rest_command` 默认超时 10 s。急用可用 `?timeout_ms=3000-15000` 调。
- 开关状态是"手机此刻是否持有这条链路"，**不是设备电源**；App 重启后归零，HA 下一轮轮询变 off，点一下即重连。
- 一台手机最多同时保持 4 条链路，第 5 条返回 `409 too_many_links`；不用了就断，别拿它当保活。
- 只做建链/断链，不配对。没配对的设备先到系统蓝牙设置里配对一次。

---

## 10. 排障

| 现象 | 原因与处理 |
| :-- | :-- |
| `401 Unauthorized` | 配对令牌不一致；重新复制，或点「重新生成配对令牌」后同步改 `secrets.yaml` |
| `Connection refused` / 超时 | 「允许 HA 控制本机」没开；端口被占用（设置里换端口）；HA 与手机不在同一网段 |
| 上报实体在 HA 重启后消失 | REST 创建的实体不持久。温湿度 / 照度 ≤30–60 s 重建，媒体 / 音量 / 蓝牙 / IP 依赖 60 s 心跳重建，属预期行为；这段空窗里 `rest_command` 会因 `sensor.clockhub_ip` 为 `unknown` 而失败 |
| `sensor.clockhub_ip` 一直是 `unknown` | 手机没连上 Wi-Fi / 只有 IPv6；或「启用上报」没开。设置页「上报状态」里能看到最近一次成功时间 |
| 换了 Wi-Fi 后 `rest_command` 还拨旧地址 | 正常情况下 3 s 内手机就会重推新 IP；若 HA 侧的模板实体被手工改成了死地址，改回 `state_attr('sensor.clockhub_ip', 'base_url')` |
| `sensor.clockhub_media` / `sensor.clockhub_volume` 不出现 | 手机未授予「通知使用权」（媒体）或上报未开；音量与媒体都只在变化或每 60 s 心跳时发 |
| 媒体实体在 HA 里反复跳 `unknown` 再回来 | 通常是同一条状态被两个来源写：检查是否还留着旧的 `platform: rest` 同名配置（尤其 `binary_sensor.clockhub_audio_released`），删掉拉取那段 |
| 温度实体一直不出现 | 手机端未绑定温湿度计或蓝牙未开；设置页「上报状态」会给出具体原因 |
| 光照实体一直是 `unknown` | 先看 `/api/clockhub/status` 的 `light.available`：`false` 表示这台机器没有光感；`true` 但 `lux` 为 `null` 则是 App 刚启动、还没收到第一帧 |
| 光照值停在某个数很久不动 | 正常：上报只在变化 ≥ 10 lx / 跨阈值 / 满 60 s 时发生，传感器本身也只在光照变化时回调；`age_seconds` 会如实增长 |
| 按了播放/暂停没反应 | 手机未授予「通知使用权」；设置页权限自检里会标黄，`/api/clockhub/status` 的 `notification_access` 为 `false` |
| BLE 广播没触发目标设备 | 先看 `POST /api/clockhub/ble/advertise` 的状态码：`403` → 缺 `BLUETOOTH_ADVERTISE`（设置页点一下蓝牙权限行授权）；`503` → 手机蓝牙总开关没开；`400` → 检查 `mac` / 模板语法 / UUID / Hex 格式；`500` + `code:3` → 上一次广播还在，稍等再点；`200` 仍无反应 → 设备不在蓝牙范围，或模板与设备协议不匹配 |
| BLE 连接返回 `404 not_bonded` | 目标没和手机配对过；先在系统蓝牙设置里配对一次，或改用 `/api/clockhub/ble/paired` 里列出的 MAC |
| BLE 连接返回 `400 classic_not_supported` | 目标是经典蓝牙（耳机 / 音箱）。Android 没有公开的 A2DP / HFP 连接 API，第三方 App 建不了链路；要让它让给别的设备，用 §8 的音频释放接口 |
| BLE 连接返回 `500 gatt_status_133` | 设备已被别的手机 / 中心占用，或信号太差；先 disconnect 再重试，仍失败就把手机和设备靠近 |
| 开关显示 on 但设备毫无反应 | 预期行为：链路只代表 GATT 已连接，本功能不写 characteristic，不会让设备执行任何动作 |
| 音频释放返回 `500 secure_settings_not_granted` | 还没授予 `WRITE_SECURE_SETTINGS`，按 `API.md` §7.5 执行一次 `pm grant`；HyperOS 上需要 root 才能授 |
| 释放了但投影仪还是连不上音箱 | 先看 `bluetooth_disabled_profiles` 是否为 `6`；再确认音箱和投影仪本身配对过（手机这边只负责松手） |
| 手机之后再也不连音箱 | 忘了 `restore`。HA 里点一下「音箱让给投影仪」开关，或 root 执行 `settings put global bluetooth_disabled_profiles 0` |

---

## 11. 为什么 HA 里没有原生 `media_player` 实体

HA 的 `media_player` 只能由具体集成创建，没有模板/REST 版本；用 REST 只能得到 `rest_command` + `sensor`（本项目的
`sensor.clockhub_media` / `binary_sensor.clockhub_media_playing` / `sensor.clockhub_volume` 就是这套组合）。
若要在 HA 里得到一个真正可被自动化/语音助手调用的 `media_player`，需要给手机端加 MQTT discovery
（引入 MQTT 客户端依赖 + Broker），当前实现按「零新增依赖」的约定没有走这条路线。
同理 HA 也没有 REST 版 `number`，音量滑块只能按 §5 用 `input_number` + 自动化桥接。
