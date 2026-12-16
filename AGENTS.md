# AGENTS.md（ClockHub）

> 本文件为项目级规范与协作契约。**接口 / 平台 API / 依赖坐标 / 协议字段**统一见 `docs/API.md`，此处不复述；具体实现规格由项目指引单独提供。
> 全局插件（`agy-fast`、`rtk`、`modelscope-qwen`、`android-cli-plugin`）安装后会自动注入各自的详细规则或 `SKILL.md`，此处仅保留项目级规范与简洁协作契约，避免上下文重复膨胀。

---

## 1. 项目概览

- **项目名称 / 用途**：ClockHub —— 旧款 OLED 屏 Android 手机横置插电常亮，作为桌面时钟 + 室内温湿度 + 室外天气 + 本机媒体控制 + 投影仪 BLE 开机的中控屏。包名 `com.reona.clockhub`。
- **技术栈与运行时**：Kotlin + 原生 XML + ViewBinding + Material 3（Dark）+ Coroutines / StateFlow；构建为 Gradle Kotlin DSL + AGP（不使用 Maven）；JDK 17；`minSdk = 26`、`targetSdk = 34`、`compileSdk = 34`，零注解处理器。
- **常用命令**：
  - 环境自检：`android info`
  - 依赖同步：`./gradlew :app:dependencies`
  - 编译构建：`./gradlew :app:assembleDebug` / `./gradlew :app:assembleRelease`（或 `android build`）
  - 部署启动：`android run` / `android install`（增量部署优先；备选 `./gradlew :app:installDebug` 或 `adb install -r app/build/outputs/apk/debug/app-debug.apk`）
  - 体积核验：`android analyze app/build/outputs/apk/release/app-release.apk`
  - 单元测试：`./gradlew :app:testDebugUnitTest`
  - 静态检查：`./gradlew :app:lintDebug`
- **关键目录**：
  - `app/src/main/java/com/reona/clockhub/`：核心源码（按 `model` / `sensor` / `ble` / `weather` / `media` / `ui` / `util` 分包）
  - `app/src/main/res/`：`drawable`（矢量图标）、`layout`、`values`（色板与主题）
  - `app/src/test/`：本地单元测试
  - `docs/`：接口速查（`API.md`）、HA 对接（`HA.md`）与排障报告
  - `tmp/`：临时草稿、子代理输出（建议加入 `.gitignore`）

---

## 2. 开发与协作硬性规则

1. **改前可回滚**：修改关键配置或跨文件大改前，保持 Git 工作区干净或做本地备份（`*.bak-YYYYMMDD-HHMMSS`）；交付时写清「改了什么 / 如何回滚 / 验证结果」。
2. **严禁明文密钥**：不在源码、文档、报告、日志或提交中写入真实 API Key、Token、密码或内网凭据；统一使用环境变量或被 `.gitignore` 忽略的本地配置。
3. **高风险操作先确认**：涉及删库/迁移、批量删文件、强推 Git、改系统/服务级配置时，先列出「待执行操作与影响范围」，获确认后再执行。
4. **实跑验证再汇报**：仅在最终编辑后亲眼运行并看到通过输出后，才报告测试/构建通过；引用的文件路径、符号名与行号须与当前文件实况一致。
5. **复杂排障报告结构（按需）**：`现象 → 根因（附 文件:行 证据）→ 已实施 → 待执行 → 验证`。

---

## 3. 插件 / MCP / Skill 工具协作契约

| 组件 | 提供的能力 | 使用要点 |
| :--- | :--- | :--- |
| **`agy-fast`** | MCP `fast`（`batch_search`、`apply_edits`、`read_slices`、`quick_outline`、`run_checks`）+ `SessionStart` 快照 | 多查询合并 `batch_search`，多处/跨文件编辑用 `apply_edits`，并发短命令用 `run_checks`；1–2 个已知范围小读直接用内置 `read_file` |
| **`rtk`** | `PreToolUse` (`run_command`) 终端输出压缩 | 自动生效省 Token；仅当输出被过度裁剪（空输出/乱码/与退出码矛盾）时改用 `rtk bypass <cmd>` |
| **`modelscope-qwen`** | MCP `modelscope-qwen-subagent`（`ask_qwen_subagent`、`reset_qwen_session`）+ Skill `qwen-subagent` + `PreToolUse` 自动放行 | 读 `>=2` 文件、单文件 `>150` 行、跨目录梳理、`>100` 行日志、看图（`image_paths`）或生成 `>40` 行草稿时委派；调用时务必传入当前项目根目录到 `workspace_root`，优先用 `preload_files` 减少 API 轮次，长草稿落 `tmp/` 后局部回读，遇 429 冷却立即停用 |
| **`android-cli-plugin`** | 官方 Skill `android-cli` + `android` CLI 工具链（`build`、`install`、`run`、`analyze`、`describe`、`device`、`emulator`、`layout`、`screen`、`input`、`docs`、`sdk`、`skills`、`studio`） | 设备增量部署/启动/模拟交互与 UI 调试优先用 `android install` / `run` / `layout` / `screen` / `input`；查官方 API 用 `android docs`；用 `android analyze` 核验 Release APK 体积；**本项目为纯 XML（无 Compose），不调用 `android preview`**，视觉验收走 `android layout` + `android screen`（截屏审阅可交 `modelscope-qwen`）；需补充领域技能时用 `android skills list/add` 按需安装；首次使用前确认宿主机已安装 `android` CLI 本体（`android info`） |
| **`agy-sync-dashboard`** | Sidecar 用量/配额面板 + `Stop` 同步 Hook | 自动记录与同步多设备统计，无需 agent 主动调用 |
| **Antigravity 内置** | `swarm` + 内置 Skills（`agy-customizations`、`plugin`、`run-workflow`、`generative_ui`、`antigravity-guide` 等） | 涉及复杂工作流、插件管理或交互式可视化时按需读取对应内置 `SKILL.md` |

### 项目级扩展位（按需）
- 项目专属 Skill：`.agents/skills/<skill-name>/SKILL.md`
- 项目专属 Rule：`.agents/rules/*.md`
- 项目专属 Plugin：`.agents/plugins/<plugin-name>/`