# ClockHub HA 自定义集成部署与测试指南（`media_player`）

本文档用于将本次新增的 `media_player` 平台部署到 Home Assistant（D588），并完成端到端功能验收。

---

## 1. 部署前确认

- **Android 端（K40 Pro）**：已安装包含本次改动的正式签名版 APK（`ClockHub` 监听 `8765` 端口，通知使用权已开启）。
- **本轮变更文件（位于 `ha_integration/custom_components/clockhub/`）**：
  - `const.py`：在 `PLATFORMS` 中注册 `Platform.MEDIA_PLAYER`
  - `api.py`：新增 `async_get_bytes()`（拉取封面二进制，404 返回 `None`）
  - `media_player.py`（新增）：实现 `ClockHubMediaPlayer` 实体
- **兼容性**：原有 `sensor`、`binary_sensor`、`button`、`switch`、`number`、`select`、`text` 实体全部保留，不影响现有自动化。

---

## 2. 同步到 D588 并重启 HA

以下示例假设 D588 的 HA 配置目录为 `/config`（请按实际路径替换 `user@D588` 与 `/config`）。

### 方式 A：`scp` 同步（推荐）

```powershell
# 在 D:\Dev\ClockHub 下执行
scp ha_integration/custom_components/clockhub/const.py `
    ha_integration/custom_components/clockhub/api.py `
    ha_integration/custom_components/clockhub/media_player.py `
    user@D588:/config/custom_components/clockhub/
```

或者直接同步整个目录（注意不要覆盖你在 D588 上的其他自定义修改）：

```powershell
scp -r ha_integration/custom_components/clockhub/* user@D588:/config/custom_components/clockhub/
```

### 方式 B：检查文件与重启 HA

在 D588 终端确认文件已到位：

```bash
ls -la /config/custom_components/clockhub/
# 应看到 const.py、api.py、media_player.py 等文件
```

然后在 Home Assistant Web 界面执行重启：

1. **开发者工具 → 检查配置**（确认无语法/引用错误）。
2. **设置 → 系统 → 右上角电源图标 → 重新启动 Home Assistant**（首次新增 `Platform.MEDIA_PLAYER` 建议完整重启，而非仅重载集成）。

---

## 3. 验证实体已生成

重启完成后：

1. 进入 **开发者工具 → 状态**，搜索 `media_player.`，应看到类似：
   - 实体 ID：`media_player.<设备名>_媒体播放器`（如 `media_player.clockhub_媒体播放器`，实际取决于你的集成条目名称）
   - 友好名称：`媒体播放器`
2. 确认关键属性（手机有媒体会话时）：
   - `state`：`playing` / `paused` / `idle`
   - `media_title` / `media_artist`：当前曲名与歌手
   - `media_duration` / `media_position` / `media_position_updated_at`：时长、进度与更新时间戳（秒级）
   - `entity_picture`：HA 代理生成的封面 URL（如 `/api/media_player_proxy/...`）
   - `source` / `source_list`：当前音源与已安装音乐 App 列表（如 `YouTube Music`）
   - `volume_level` / `is_volume_muted`：`0.0–1.0` 音量比例与静音状态
   - `supported_features`：包含播放、暂停、停止、上下曲、拖动进度、音量调节/步进/静音、切换音源

---

## 4. 添加仪表盘卡片

编辑仪表盘 → **添加卡片 → 手动（YAML）**，粘贴以下配置（将 `entity` 替换为你的实际实体 ID）：

```yaml
type: media-control
entity: media_player.clockhub_mei_ti_bo_fang_qi
```

> 不确定实际 `entity_id` 时，直接选择可视化「媒体控制（Media Control）」卡片，在实体下拉框里搜索 `ClockHub 媒体播放器` 即可。

---

## 5. 端到端测试清单

| # | 测试项 | 操作 | 预期结果 |
| :-: | :--- | :--- | :--- |
| 1 | 专辑封面显示 | 在手机上播放任意歌曲 | 卡片显示封面；刷新页面或切换外网访问 HA 时封面仍正常显示（走 HA 代理） |
| 2 | 封面缓存稳定性 | 连续点击暂停 → 播放 → 拖动进度条 | 同一首歌的 `entity_picture` URL / hash 参数不变化，无反复闪烁重载 |
| 3 | 播放 / 暂停 / 停止 | 点击卡片上的播放、暂停、停止按钮 | 手机端播放器实时响应，HA 卡片状态在 1 个轮询周期（默认 ≤5s）内同步 |
| 4 | 上一曲 / 下一曲 | 点击上下曲按钮 | 手机切歌成功，曲名、歌手、封面、时长随之更新 |
| 5 | 进度条显示与拖动 | 等待播放数秒后，将进度条拖至 30s 处 | 进度条平滑推进；拖动后手机端跳转到对应位置 |
| 6 | 音量滑块与静音记忆 | 将音量调至 ~30% → 点静音 → 再取消静音 | 静音时音量变 0%；取消静音后恢复至静音前的 ~30% |
| 7 | 切换音源（App） | 在卡片音源下拉框选择其他已安装音乐 App | 暂停当前播放器、拉起目标 App（冷启动会自动尝试触发播放） |
| 8 | 无媒体兜底 | 停止播放器并关闭媒体通知 | 状态回到 `idle`，封面接口返回 404 不报错、HA 日志无未捕获异常 |
| 9 | 旧实体回归 | 检查原有温湿度、照度、音量、蓝牙按钮等实体 | 全部正常在线，现有自动化不受影响 |

---

## 6. 常见问题排查

- **看不到 `media_player` 实体**
  - 检查 **设置 → 系统 → 日志**，筛选 `clockhub`。
  - 确认 D588 上的 `const.py` 已包含 `Platform.MEDIA_PLAYER`，且已完成**完整重启**。
- **实体一直显示 `idle` 或无封面**
  - 确认手机上 ClockHub 的**通知使用权**已开启。
  - 若刚覆盖安装 APK，系统重绑 `NotificationListenerService` 需要数秒；等待后确认 `GET /api/clockhub/status` 中 `notification_access` 为 `true`。
- **操作报错 `Invalid ClockHub token`**
  - 检查 HA 集成配置中的配对 Token 是否与手机设置页一致；不要把真实 Token 写入仓库或日志。
- **音源列表只有 `YouTube Music`**
  - 正常现象：`AndroidMediaBridge` 会复用 `MusicShortcutPolicy` 仅列出机上已安装的受支持音乐 App（优先 YouTube Music / Apple Music / QQ 音乐 / 网易云音乐，若均未安装则回退通用音乐 App）。

---

## 7. 回滚方式

若 HA 侧需要回滚到本次改动前，在 D588 删除新增文件并恢复旧版 `const.py`、`api.py`，然后重启 HA：

```bash
rm -f /config/custom_components/clockhub/media_player.py
# 将旧版 const.py 与 api.py 放回 /config/custom_components/clockhub/ 后重启 HA
```

本地仓库回滚命令（如未提交）：

```powershell
git checkout -- ha_integration/custom_components/clockhub/const.py ha_integration/custom_components/clockhub/api.py
Remove-Item ha_integration/custom_components/clockhub/media_player.py
```
