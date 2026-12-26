# SimpleTavern 交接文档

> **传统版分支说明**　当前开发入口为 `ui/MainActivity.kt`。请先看 [开发进度与路线图](design/classic-roadmap.md)、[当前构建](builds/classic-14.md) 和 [产品范围](PRODUCT.md)。以下旧分工、场景开发计划、Filament 构建和测试参数仅适用于原工作树。

写给接手本仓库的任何工具或人（Claude Code、Codex 等）。更新于 2026-11-02。

**分工**：
- 安卓前端（`app`）由 Claude 做。
- 后端（`core/*`、`runtime/*`）原由 GPT/Codex 编写。2026-10-31 起，前端工作中发现的后端问题由我们自己修，修法记进 `E:\SimpleTavern\问题报告.md`。桌面端的后端修复提交到 `SimpleTavern-Desktop` 自己的仓库。

## 1. 项目初衷

- 作者 Milton 自用，角色和世界观基本都是原创，不依赖社区角色卡。
- 原来用 JanitorAI，图的是多端云同步。离开的原因：
  - 旧 tokenizer 高估 token，实际七八万就按 128K 截断。
  - 滚动窗口截断让 API 缓存命中不了。
  - 每几十句就得手动总结、开新会话。
- 没有转向 SillyTavern：
  - 设置拆得很碎，看不出是否已保存。
  - 添加 API 时参数繁多，"测试"总报错。
  - 世界书、正则对原创玩法是负担。
  - 安卓上要靠 termux。
- 所以自己做：比纯 chatbot 多出角色管理和记忆，其他功能"好用就行"。先写了桌面端（`SimpleTavern-Desktop`：Vue 3 + FastAPI + JSON），边写边玩，前后四五个月。

## 2. 定位

- **手机是主力**，桌面端退居二线。安卓端的目标是替代作者现在日常用的 rikkahub（作者定制过的 fork 在 `E:\Rikkahub`）。
- **同步暂不做**：把桌面数据一次性完整迁移到手机，之后以手机为准。
- 上下文由作者手动管理，从不开自动总结或自动上下文管理。
  - 支持滚动截断和手动锚点截断两种模式。
  - 手动锚点保留锚点之前 N 条。N 不含锚点本身，缺省或 0 时不保留。两端一致。
- 缓存命中率**有意**只做全会话汇总，不需要逐轮明细或导出。

## 3. 功能取舍（决定 UI 露出什么）

2026-11-02 作者在 [design/feature-matrix.md](design/feature-matrix.md) 里给 143 项功能标了频率，并回答了文末的问题。以那张表为准，这里只记大方向：

| 级别 | 功能 |
|---|---|
| 高频，M1 做完 | 会话与消息的全部日常操作（编辑、删消息、删候选、从某处重新生成、分叉、创建分支、长消息全屏编辑）、角色编辑（含额外开场白）、Persona 整套、预设（含复制预设、供应商目录、Vertex JSON 密钥；**"测试连接"必须由用户手动点**）、长期记忆查看编辑与手动总结、世界书导入与查看挂载、会话内搜索与全局搜索、图片和文件附件、桌面 ZIP 与 RikkaHub 导入、原生备份与恢复、导出 Markdown 与请求 JSON、HTTP 日志、清理会话（删思考 / 工具内容）、提示词注入、情景记忆（新功能）、字号 |
| 中、低频，M2 | 会话重命名、手动锚点截断、保存并发送、会话系统提示、世界书挂载细节、主题与背景图、用量、附件清理等 |
| 现在不做 | 群聊、TTS、MVU、知识图谱、内置陪伴助手（配置软件、辅助写卡、侧边提问、整理记忆的那个 Agent）、MCP、skill、全局提示词、写作辅助（作者明确不要）、解析预览、SillyTavern 整批导入、JanitorAI、WebGPU 背景 |

几条作者定下的行为：
- **截断**：不做「往后全删」按钮。选一个位置重新生成，先删掉后面的再生成。
- **世界书**：会话默认继承角色挂的书；单个会话里可以卸下、挂上，状态独立保存。
- **情景**：用来隔离同一角色下的不同故事线。挂哪个情景就用哪个情景的记忆，不挂就没有记忆。已有记忆的角色，其会话默认归入一个「导入数据」情景。
- **提示词注入**不能用常驻世界书条目代替。
- **角色即 Agent**：角色挂上工作区、开了工具就是 Agent。提问（ask_user）是角色可选开启的普通工具，和工作区一起放在 M1c。工具开关放在角色卡上，工作区按每一局挂载。不要和上面「现在不做」的内置陪伴助手混为一谈。

## 4. 工程现状

- 仓库：`E:\SimpleTavern\SimpleTavern-Android`，本地 `main`，**从不推送**。
  - compileSdk/targetSdk 35，minSdk 26。
  - Kotlin 2.0.21，AGP 8.7.3，Gradle 8.11.1。
  - Android SDK 在 `E:/SimpleTavern/.android-sdk`（见 `local.properties`）。
- 后端：`core/*` 8 个模块、`runtime/*` 2 个模块。
  - 门面是单例 `SimpleTavernCore.get(context)`，没有 DI 框架。
  - 前端用到的接口在 [`docs/android/FRONTEND_API.md`](android/FRONTEND_API.md)，更完整的说明在 `docs/android/CORE_API.md`。
- 流式：
  - `observeGeneration(chatId)` 是 SharedFlow，按会话重放最近 256 条事件（含 Done）。新一轮生成会清空旧窗口。
  - 正文落库后以 `observeMessages` 为准。
- 正在生成：`observeActiveTasks()` 按 `chatId` 和 `TaskKind.CHAT_GENERATION / GROUP_GENERATION` 过滤。停止用 `stopTask(taskId)`。
- 重新生成：后端先在会话末尾追加一条新节点边写边存（每 500 ms 落库一次），写完由 `commitRegeneration` 并进目标消息成为新候选。前端在这期间要忽略目标之后的节点（见 `LiveSession.publish`）。
- `startGeneration(chatId, null)`：不加新的用户消息，直接要一次回复。前端的"重试"用它。

## 5. 前端现状

### 两套前端

- **新前端（牌桌）**：Filament 三维场景，代码在 `app/src/main/java/com/simpletavern/app/stage/`，入口 `StageActivity`，桌面图标「牌桌」。这是现在开发的前端。
- **旧前端**：Compose 2.5D，原入口 `MainActivity`。2026-10-29 停止开发，记录在 [FRONTEND_STATUS.md](FRONTEND_STATUS.md)。M1b 已整体删除（`ui/` 包、`MainActivity`、它的截图测试），牌桌 `StageActivity` 是唯一的启动入口。

### 设计文档

- [design/scene-spec.md](design/scene-spec.md)：场景设定，每个演出的样子。
- [design/dev-plan.md](design/dev-plan.md)：开发顺序。每个阶段下面的「进度」和「真机反馈」块是流水账，记着改了哪些文件、为什么这样定、真机读数。**接手前先读它。**
- `docs/design/deck-prototype.html`、`rack-prototype.html`、`sketch-*.png`：早期原型和草图，部分已被 scene-spec 取代。

### 进度

| 阶段 | 内容 | 状态 | 提交 |
|---|---|---|---|
| 0 | Filament 地基：不透明 SurfaceView、背景作为第一个 view、硬阴影（DPCF 在 13 Ultra 上太贵）、离线 IBL | 验收 | 79ba591 |
| 1 | 牌与牌面：弯曲与厚度（`card_bend.inc`）、牌组、整边掀牌、衬线中文字体、牌面排版（点数 = 消息序号，花色 = 发言角色，Markdown） | 验收 | 79ba591、be24694、8dbed72 |
| 2 | 会话牌列（只读）：真实会话翻牌、牌内滚动与滚动记忆、全屏阅读（推拉镜头 + 两层正文） | 验收 | 3b1bf20、c48749d |
| 3 | 写牌与生成：抽输入牌、键盘时镜头下压、上甩发送、流式出字与金光、停止、换版本与重新生成、思考内容 | 验收 | 2f96951 |
| 4 | 牌桌首页与转场：地面网格（行 = 角色，A 列 = 角色牌组，其后是会话）、升起与收牌转场、新会话、预测性返回；提前做了本局模型面板（`ModelPanel`） | 验收 | 2f96951、734f1fc，stage4c 修正见下 |
| M0 | 测试底座：测试台（存档与读档、测试数据重置）、应用内假模型、门面层与会话层自动测试（`gradlew unitTests`）、全屏斜体变淡修好 | 待真机验收（`build/SimpleTavern-stage-m0-profile.apk`，说明 [builds/stage-m0.md](builds/stage-m0.md)） | f34a29a（桌面端 d36078f） |
| M1a | 日常操作：长按牌组和牌的选项、「设置」「本局」按钮、角色卡编辑、身份（Persona）、消息编辑删除与从这里重新生成、分叉、整局分支、全屏编辑与查找、报错详情、牌面字号、选开场 | 真机大部分正常；测到的三个问题（断流多一张牌、思考中停止丢牌、报错后一直省略号）在 stage-m1a2 修了，待真机复测（`build/SimpleTavern-stage-m1a2-profile.apk`，说明 [builds/stage-m1a2.md](builds/stage-m1a2.md)） | 6a41446 |
| M1b | 资料与连接：预设复制、供应商目录、Vertex 服务账号；世界书书库与本局挂载（作者裁定的「跟着角色、单独记」）；记忆与手动总结；会话内搜索；附件发送与查看；导入、备份、恢复；开张页；删旧前端 | 真机全部正常（作者 2026-11-03） | 5cb756c |
| M1c 前一半 | 回传思考、全局搜索、附件复用、清理会话、导出与导入一局、HTTP 日志 | 真机全部正常（作者 2026-11-04；说明 [builds/stage-m1c1.md](builds/stage-m1c1.md)） | 667529e |
| M1c 后一半 | 情景记忆（一局挂一个情景，旧记忆一局一个情景）、提示词注入库、角色的工具开关与每局工作区、审批与提问页、附件复用改引用、假模型 fake-tool | 待真机验收（`build/SimpleTavern-stage-m1c2-profile.apk`，说明 [builds/stage-m1c2.md](builds/stage-m1c2.md)）；模拟器上看过除工作区外的页面 | 667529e |
| M1c 修正 | 角色卡的工具对 RikkaHub 导入的角色也生效（`AssistantToolSession.plus` 合并）；工作区页说明模型能不能用，挂工作区时自动打开开关；HTTP 日志把流式返回拼成完整响应（`StreamedResponse`） | 待真机验收（`build/SimpleTavern-stage-m1c4-profile.apk`，说明 [builds/stage-m1c4.md](builds/stage-m1c4.md)、[builds/stage-m1c3.md](builds/stage-m1c3.md)） | ae2efd6 |
| M2 第一批 | 牌下小字（`session/CardStats.kt`）、上下文起点、保存并发送、本局系统提示、用量（`pages/SessionExtraPages.kt`）、清理附件（`core/api/AttachmentCleaner.kt`） | 待真机验收（`build/SimpleTavern-stage-m2a-profile.apk`，说明 [builds/stage-m2a.md](builds/stage-m2a.md)） | 06ebcf9 |
| 思考和工具方框 | 一次回复的思考、工具调用按顺序排在一张牌上，方框点开查看（`session/CardProcess.kt`、`CardMarkdown.ProcessBox`、`LiveSession.publish` 的 run、`SessionScene.tapProcess`） | 待真机验收（`build/SimpleTavern-stage-m2b-profile.apk`，说明 [builds/stage-m2b.md](builds/stage-m2b.md)） | 06ebcf9 |
| M2 第二批 | 新局继承模型、上下文总长、缓存命中率、追加消息、快捷消息、导入角色卡、世界书条目编辑、通知、请求头、挑几条导出（`pages/MessagePages.kt`） | 待真机验收（`build/SimpleTavern-stage-m2c-profile.apk`，说明 [builds/stage-m2c.md](builds/stage-m2c.md)） | 未提交 |

stage4c（`build/SimpleTavern-stage4c-profile.apk`）是 stage4b 真机反馈的修正：
- 牌组升到离地 55 cm，会话就站在那里。进场 3.4 秒，收牌 2.6 秒。
- 空白牌留在空中牌组底部，最后才落下。
- 收牌时输入牌一起合拢。
- 预测性返回不再和到场弹簧抢进度。
- 重新生成不再多出一张牌，换版本不再闪旧正文。
- 最后一条是自己的消息且没有回复时，可以左滑重试。

2026-11-02 真机复测通过，只剩下面"已知问题"第一条。

### 已知问题

1. **进入全屏阅读时，斜体文字颜色突然变淡一截**：M0 已修，待真机确认。
   - 原因：牌上的正文 = 墨色 × 场景光照，再经过色调映射；全屏后 `session/FullText.kt` 直接用原始墨色画。
   - 修法：全屏改用 `CardPrint.FULL_INK`，是按量出来的光照（`FULL_LIGHT`）和 PBR Neutral 算出来的墨色。光照或全屏姿态变了，用 `tools/stage-shots/lit-ink.py` 重新量。
2. **帧率**：会话里约 90 fps，牌桌约 110 fps（13 Ultra，目标 120）。作者打算在真机上集中优化。HUD 有「补光」开关做对比。
3. **群聊没测**：后端支持，牌桌暂无入口。`LiveSession` 已按 `startGroupGeneration` 写好，但没跑过。
4. **测试数据**：Abelard 新建会话的开场白显示 "None"。原因是桌面端 JanitorAI 导入的 bug，已修（问题报告 16）。数据里已经存进去的 "None" 要在角色编辑里清掉。
5. **模拟器测不了**的：转场掉帧，只能拿到头尾两帧；系统返回手势触发不了。这两项每次都要在手机上看。

### 新前端的文件（`app/src/main/java/com/simpletavern/app/stage/`）

| 文件 | 内容 |
|---|---|
| `StageActivity.kt` | 入口，Compose 叠层（页眉、手牌、模型面板、全屏文字、输入框），预测性返回，调试用的 intent 参数 |
| `scene/StageRenderer.kt` | Filament 引擎、两场景切换、到场进度 `arrive`（升起/收牌/跟手）、阴影与补光开关 |
| `scene/TableScene.kt` | 牌桌地面网格，角色行和会话牌组，拖动与选中 |
| `scene/SessionScene.kt` | 会话牌列：布局、翻牌、抽输入牌、发送、换版本、重新生成、重试、全屏阅读、升起与收牌 |
| `scene/CardBody.kt`、`CardGeometry.kt` | 牌的网格、弯曲、厚度、牌堆 |
| `scene/CardPrint.kt`、`CardMarkdown.kt`、`CardType.kt` | 牌面和牌背的印刷、Markdown 排版、字体 |
| `scene/FacePool.kt` | 牌面贴图池 |
| `scene/ColumnLayout.kt`、`Motion.kt` | 牌列几何，缓动工具 |
| `scene/BackdropPass.kt`、`StudioLight.kt` | 背景、影棚光 |
| `scene/FullOverlay.kt` + `session/FullText.kt` | 全屏阅读时由 Android 直接画在屏幕上的正文 |
| `session/LiveSession.kt` | 会话数据层：消息、流式、生成状态、发送、停止、换版本、重新生成、重试 |
| `session/SessionPlay.kt`、`SessionSource.kt`、`SessionHeader.kt` | 打开会话、牌桌数据、页眉 |
| `session/ModelPanel.kt` | 本局模型与思考深度面板，照桌面端 `ModelControlPanel`（key 遮罩加显示开关） |
| `layers/ForegroundLayer.kt` | 屏幕边缘光（生成开始时自下而上扫一次，之后只留顶部极光） |
| `table/TableOverlay.kt` | 牌桌上的文字叠层 |
| `src/main/materials/*.mat` | Filament 材质（`card.mat` 里有正文窗口和 sRGB 混合） |
| `stage/ledger/LedgerPage.kt` | 账簿纸页面框架（页面、分节、行、按钮、说明、输入框、确认），M1 的普通页面都用它；有 `onSave` 的页面没保存就关会先问 |
| `stage/ledger/OptionMenu.kt`、`FullEditor.kt` | 长按弹出的选项（删东西要点两下）；全屏编辑与查找 |
| `stage/pages/AgentPages.kt` | 提示词注入库、本局工作区、工具审批和提问页；角色工具开关在 `CharacterPage.kt`，情景在 `MemoryPage.kt`（后端 `core/api/CharacterTools.kt`、`MemoryStore` 的情景部分） |
| `stage/pages/SessionFiles.kt`、`HttpLogPage.kt` | 会话导出、文件导入成一局；HTTP 日志页面（数据在 `core/llm/HttpLog`） |
| `stage/pages/` | M1 的账簿纸页面：`CharacterPage`（角色卡，含挂书）、`PersonaPage`（身份）、`SettingsPage.kt`（设置、这一局、开张、报错详情、字号 `ReaderPrefs`）、`WorldBookPages.kt`（书库、本局世界书，规则在 `SessionBooks`）、`MemoryPage.kt`（记忆、会话内搜索 `SearchPage`）、`AttachmentPages.kt`（附件导入、查看、键盘上方的附件栏）、`DataPage.kt`（导入、备份、恢复） |
| `app/.../dev/`（不在 stage 下） | 测试台：`DevTools`（假模型、预设「假模型」）、`DevSnapshots`（存档与读档）、`DevTestData`（测试数据）、`DevRestart`（重启进程）、`TestBench`（页面，长按帧率 HUD 进入，只在 debug、profile 包里有） |
| `testing/fakes`（独立模块） | `FakeLlmServer`（应用和测试共用的假模型）、`FakeAndroidKeyStore`（给 Robolectric 用的 Keystore 替身） |

## 6. 下一步

按 dev-plan「阶段 4 之后」：

1. **M0 测试底座**：做完了，等真机验收（手测清单见 [builds/stage-m0.md](builds/stage-m0.md)）。
2. **M1 能日常用的 MVP**（进行中）。范围是 [design/feature-matrix.md](design/feature-matrix.md) 里标「高」的 68 项，分三批出包，见 dev-plan「M1」：
   - M1a 日常操作：入口、角色、Persona、消息操作、全屏编辑、报错详情、字号。
   - M1b 资料与连接：预设、世界书、记忆、搜索、附件、导入备份、首次打开，旧前端已删。做完了，等真机验收（[builds/stage-m1b.md](builds/stage-m1b.md)）。
   - M1c 先补后端的：回传思考（从 M1b 挪来，后端没实现）、全局搜索、附件复用、清理会话、导出、HTTP 日志、提示词注入、情景记忆，以及角色的工具开关和每局挂工作区。
3. **M2 功能补齐**：对照桌面端和 `E:\Rikkahub` 整理功能对照表，按作者标的频率成批接入。
4. **M3 起**：按使用频率把入口逐个换成 scene-spec 里的演出。

M1 的新页面都用 `stage/ledger/LedgerPage.kt`。每加一种行为，就在 `FakeModelConversationTest` 或 `LiveSessionTest` 里补一个用例。

## 7. 工作约定

- **语言**：作者写中文，回复、文档、提交说明都用中文。
- **提交**：只在作者要求时提交，提交到本地 `main`，不推送。提交说明末尾加 `Co-Authored-By`。
- **发包**：
  - 不为一两处修改单独发包。攒够 10–20 个需要手测的点再发一版。
  - 每版附一份说明：版本号、改了什么、五分钟以内的手测项、自动测试覆盖了什么。
  - 发给作者的是 profile 包：和 debug 同包名、同签名，但不可调试，测得出真实帧率。复制到 `build/SimpleTavern-<tag>-profile.apk`。
  - 发包前先跑 `gradlew unitTests`，全部通过才发。说明放在 `docs/builds/<tag>.md`。
  - versionCode 是 2026-01-01 起的分钟数。HyperOS 安装器对同版本号只给「打开」，所以不要发旧包。
- **动画自己先测**：
  - 录屏后逐帧看，模拟器上用冻结进度截图（`--ef enterAt`、`--ef pos` 等，见 `tools/stage-shots/`）。
  - 作者能一眼看出运动中的瑕疵，单帧看不出的接缝也算问题。
- **信息怎么展示跟桌面端走**（`SimpleTavern-Desktop/frontend/src`）。不要自作主张隐藏信息，比如 API key 是遮罩加显示开关。
- **真实生成链路**用本地假模型测：`python -u tools/mock-llm/server.py`，再 `adb reverse tcp:8765 tcp:8765`。模拟器上已有预设「Mock」。

## 8. 安全红线

- `E:\SimpleTavern\.tools\testdata\desktop-export.zip` 里有 10 个明文 API key。不要分享、发布，也不要推到手机上。
- 手机上的 `com.simpletavern.app.debug` 有真实聊天数据。**不要卸载、不要清数据**；connected test 已配置为保留安装。
- `TestDataImport` 会写应用数据。只在模拟器上、显式传 `importTestData=true` 时运行，不要对手机运行。
- 能放到手机上的测试数据只有 `desktop-export-test.zip`：它由 `tools/testdata/strip-keys.py` 去掉了 key，脚本也扫描确认过。测试台同样会拒绝带 key 字段的数据包。
- 测试台的「重置为测试数据」会清空数据，虽然之前会自动存档，手测清单里仍然要求先手动存一份，最后读回来。
- `core:api` 的 `connectedDebugAndroidTest` 跑在自己的测试包 `com.simpletavern.core.api.test` 里，有独立数据，对手机也安全。
- 不要往应用里输入任何真实 API key，聊天里贴过的也不行，也不要写进文件。模拟器上导入的预设（DeepSeek、Google AI Studio、Minimax、OpenRouter）带真实 key，不要打开它们的编辑页。

## 9. 构建与工具

- 国内网络下 Gradle 拉 Google/Maven Central 时常 TLS 中断。用本机 init 脚本 `E:/SimpleTavern/.tools/mirrors.init.gradle.kts`（阿里云镜像，内容也在 `FRONTEND_STATUS.md` §6），依赖进缓存后加 `--offline`：
  ```powershell
  .\gradlew.bat --offline -q -I E:/SimpleTavern/.tools/mirrors.init.gradle.kts :app:assembleProfile
  ```
- Filament 固定 1.75.1（1.76 起要 compileSdk 37）。工具在 `E:/SimpleTavern/.tools/filament-1.75.1/bin/`：
  - matc：`local.properties` 里的 `filament.matc`，构建时重编材质。
  - matinfo：查看生成的着色器。
  - cmgen：`tools/studio-light/studio.py` 用它重新生成 IBL。
- 模拟器：AVD `st34` 在 `E:/SimpleTavern/.tools/avd`（API 34，1179×2619，`-gpu host`）。画面发灰、HUD 不见时，是主机 GPU 管道卡住了：`adb emu kill` 后重启。模拟器上的 GPU 耗时没有参考价值。
- 截图与录屏（`tools/stage-shots/`）：
  - `shot.sh`：冻结时间截图。应用启动要 10–16 秒，用 `WAIT=10~16`。
  - `rec.sh`：录屏并切帧。模拟器会降到 720×1280。
  - `grid.py`、`sheet.py`：拼图。
  - Git Bash 下 adb 的 `/sdcard` 路径要加 `MSYS_NO_PATHCONV=1`。
- 测试：
  - `gradlew unitTests`：全部 JVM 测试，包括用假模型驱动的门面层和会话层测试。
  - `gradlew :core:api:connectedDebugAndroidTest`：在设备上完成一次真实生成。
  - Robolectric 里跑整套后端的做法见 `FakeModelConversationTest` 的注释：Keystore 替身、扮演前台服务、`nativeLibraryDir`。
- 会话调试参数：
  - `--ei chat N`：打开第 N 个会话，按最近游玩排序，logcat 里是 `session N:`。
  - `--ef pos P`、`--ez live true`、`--es draft X`、`--ef enterAt a`、`--ef swing p`、`--ef fullAt`（大于 1 时打开全屏但不冻结，用来截交接之后的画面）。
- 模拟器上手势的坐标：从牌上正文起手的滑动会滚动正文。换版本和抽牌要从正文下方（y≈1880–1945）起手。

## 10. 已被作者否定的结论，不要再提

- "两端都只有滚动窗口，重现了 Janitor 的问题"：支持手动锚点截断。
- "总结和截断脱钩是高危问题"：作者不用自动总结。
- "命中率应该按会话、按轮次细化"：汇总是有意的设计。
