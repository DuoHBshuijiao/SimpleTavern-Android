# 传统安卓版与桌面端功能核对

> 本页保留初始核对结果。最新进度见[开发路线](classic-roadmap.md)，本批验证见 [classic-14](../builds/classic-14.md)。
>
> **知识图谱进展**　[classic-14](../builds/classic-14.md) 参照 SettingsDrawerChatTab、MvuPanel、KnowledgeGraphModal 和 kgVisNetwork，加入会话开关、实体和关系、文字客体、五种插入位置与清空。手机另提供类型筛选、属性搜索、关系编辑、画布定位与上下文预览。大图优先显示选中实体和邻近关系。桌面的重绘网络与安卓的历史重建 X04 是两种操作。
>
> **角色状态进展**　[classic-13](../builds/classic-13.md) 对照 MvuCapabilityEditor、InitialStateEditor、StateVariablesBar 和 MvuPanel，补充角色配置、新会话初始表、首表摘要、跨表搜索与编辑、更新设置和工作日志。原安卓版 C09、X02 现在可用。历史重建 X04、图谱管理 X05、独立助手和语音仍需补齐。
>
> **正文正则进展**　[classic-12](../builds/classic-12.md) 已对照 SettingsDrawerChatRegexSection、SettingsDrawerRegexRuleEditorModal 和角色卡编辑页补齐规则管理、继承、试运行与消息生效路径。桌面支持的部分语法超出 RE2/J 范围。导入档案按来源隔离，不能直接在本机全局页修改另一来源的规则库。

> **附录进展**　下文记载 classic-01 的缺口。[classic-09](../builds/classic-09.md) 已补联网控制和来源，[classic-11](../builds/classic-11.md) 已接订阅登录。两端用量代码都没有可核实的订阅额度数值。真实账号、设备恢复和套餐限制另验。

**基线为 [classic-01](../builds/classic-01.md)**，含传统版工作区改动。桌面基线取同级 `SimpleTavern-Desktop` 工作区（`b11fbe8`），以 [前端功能与可见控件清单](../../../SimpleTavern-Desktop/docs/specs/FRONTEND-FEATURES.md) 和实际组件为准。本文固定起点，新批次另记验收结果。

按桌面清单的 **9 个功能区** 统计，**8 区已有部分路径，第 6 区缺少对应的完整界面，未判定任何一区全部对齐**。另列订阅登录与原生联网附录，均缺端到端入口。分区大小相差很大，不能折算为完成百分比。逐文件控件索引用于查证交互，弹窗与原功能重复出现时只安排一次实现。[原安卓矩阵](feature-matrix.md) 的编号用于定位，表中也列出矩阵没有独立编号的桌面行为。这里只做源码核对，不把核心接口、旧版界面、静态截图或模拟模型测试当作真机验收。

**优先顺序**　先保护草稿、凭据、历史和附件，再打磨单聊、搜索、外观与设置。情景记忆贯穿每批数据回归。原安卓矩阵暂缓的群聊、状态、助手、语音和社区导出仍列出差距，作为后续独立功能评估。移动端体验专项见 [RikkaHub 对照](classic-mobile-benchmark.md)。

## 证据路径

- 桌面路径相对 [frontend/src](../../../SimpleTavern-Desktop/frontend/src/)，组件名相对其 `components/`，省略 `.vue`。
- 安卓路径相对 [应用源码](../../app/src/main/java/com/simpletavern/app/)，页面名相对 `stage/pages/`，会话组件相对 `stage/session/`，省略 `.kt`。共享旧页面只在传统版能进入时计入已有路径。
- 核心方法见 [SimpleTavernCore.kt](../../core/api/src/main/java/com/simpletavern/core/api/SimpleTavernCore.kt)，数据结构见 [Domain.kt](../../core/model/src/main/java/com/simpletavern/core/model/Domain.kt)。列出的方法是接入起点，具体协议、生命周期和错误恢复需单独验证。

## 1. 应用壳 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `composables/useAppearance.ts`、`useAppFont.ts`、`settings-drawer/SettingsDrawerGlobalAppearanceSection` · G05–08 | `ui/MainActivity`、`stage/ledger/LedgerPage`、`SettingsPage` 有玫瑰色、浅色、深色、跟随系统、阅读字号和统计。主题色、界面字体与阅读字体分离、行高、壁纸预览未齐。 | 对照[桌面亮色规范](../../../SimpleTavern-Desktop/docs/specs/DESKTOP-LIGHT-THEME.md)，统一底色、留白、焦点、占位头像与图标。字体与行高可重置，代码保留等宽。壁纸透明度、模糊预览可取消，跟随背景亮度单独提供，静态图 L* ≥ 58 才切亮，无图回暗。低端设备测模糊开销。 |
| `App.vue`、`StartupIntegrityWatcher`、`AppNotificationHost` · G11–12、G15 | 有空列表、提示、确认、错误详情复制与模型入口。缺启动扫描后的修复引导、版本提示和按错误定位字段。 | 提供只读检查结果、备份入口、显式确认修复和失败恢复。桌面打包版显示数据提示，网页分支有更新卡。安卓按分发渠道处理更新，返回键每次只关最上层。 |

## 2. 聊天页顶栏 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `views/ChatPage.vue`、`composables/useChatSearch.ts` · F01–02、R-01 | `ui/Conversation` 可返回、搜索、进会话设置。`MemoryPage` 会话搜索取前 100 条、全局取 200 条，能从片段跳转。`ui/MainActivity` 定位非当前候选会调用 `swipe` 切版本。 | 用 `searchMessages(limit, offset)` 续页，上一条、下一条、计数、高亮同步。截断时显示实际上限加「+」，桌面为 300+。浏览历史候选时保留当前版本，显式选择后才改变后续上下文。验证取消、跨会话和候选已删除。 |
| `chat/ForkLineageBanner`、`chat/MessageList` · S20–22 | 菜单可从消息分叉或复制整段会话。返回源消息、查同一节点的子分叉缺入口。 | 用 `forkLineage` 和会话来源 ID 补父子导航。原消息被截断、来源会话已删时说明原因，保留当前阅读位置。 |
| `views/ChatPage.vue` · F03、S34 | 单聊入口可用。图片绑定异常缺专门的处理解释，群成员顶栏待接。 | 绑定失效时保留草稿，允许返回、更换或明确移除后重试。群聊成员行收展与列表顶部同步，切回单聊不跳行。 |

## 3. 侧栏 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `chat/ChatSidebar`、`chat/SidebarPersonas` · S01–05、C01–07、P01–05 | `ui/Library`、`PersonaPage`、`CharacterPage` 可管理身份、角色与历史，切身份可继续或新建。窄屏列表进详情，宽屏双栏，低矮横屏合并滚动。 | 保留原生分栏，补长列表的当前项定位、收起列表和恢复焦点。切身份后用占位符、封面和下一次请求核对绑定，删除角色明确列出受影响会话。 |
| `modals/GroupCreatorModal`、`GroupSettingsModal`、`MemberSettingsModal` · S34–36 | `ui/Library` 用 `filterNot { it.isGroup }` 排除群聊。导入群聊可能在列表不可见，全局搜索另走查询。 | 先用导入样本核对搜索、列表、导出的一致性。再接 `createChat`、`promoteChatToGroup`、`saveChat`，保留原单聊。成员顺序、延迟、模型、思考、Fast 与概率保存才生效。概率手填保留精度，留空恢复 100%，拖动松手按 0.05 吸附。 |
| `chat/ChatInput` · S35 | 无群轮次控制。 | 通过 `startGroupGeneration`、`getGroupGenerationProgress` 与 `interjectCharacterId` 接轮次和单次插话。单独验证暂停、继续与进程恢复能否续接原轮次，避免重复发言或再次计费。 |

## 4. 消息列表 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `chat/MessageList`、`chat/ReasoningBubble` · S06–13、S25–27、F04 | `ui/Conversation` 有逆序懒列表、长回复起始定位、回到底部、思考和工具展开。`ui/Markdown` 有正文、叙述和等宽代码，链接交互、局部选文、头像及气泡内图片放大不足。 | 保持首字与回底定位，支持系统选文、可辨识链接、图片预览缩放和返回。仅成功加载的头像可放大。用长代码、流式半段 Markdown、失败图片验证不崩溃、不挤掉操作。 |
| `chat/MessageList` · S06、S09、S25、S40 | `LiveSession` 进入会话会分批读完历史，之后监听末尾并更新投影。长会话首屏延迟与内存尚未量化。候选箭头即时切换。 | 用相同设备和数据记录千条、万条历史的首屏、峰值内存和长帧。评估只读可见窗口及末尾、按需补页，保留搜索锚点。上滑即停跟，回底再跟，图片晚到仅在原来贴底时跟。只有手动切版本让正文按方向滑入，重写、流式、减少动态效果时关闭。 |
| `common/InlineConfirmButton`、`modals/MessageEditorModal` · S07–10、S14–19、S23–24 | `ui/MainActivity` 消息菜单有编辑正文、复制、重写、重试、版本或整条删除、锚点等，删除有二次确认。手工追加能指定角色，编辑现有消息的角色和思考仍需补齐。 | 用 `editSelected`、`editSelectedAndTruncate` 区分保存与截断后再生成，提交前说明丢失范围。生成期间拦截冲突操作，结束恢复。保留触屏二次确认，若改用原地确认，3 秒超时、失焦、返回都须复位。 |
| `chat/MessageList` · S11、S26–27 | `CardStats` 可选 token、字符、速度、缓存等统计，输出被截断或 Fast 实际未生效时提示不足。 | 核对 `MessageCandidate.reasoningDurationSec`、`UsageTokens`、`GenerationMetadata`，区分缓存读写、实际生效和请求值。缺字段显示未知，超过一万可缩写 K，点开看原值。 |

## 5. 输入区 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `chat/ChatInput` · S06–07、S37–39、F03–07 | `ui/Conversation` 输入高度 48–130 dp，常驻附件、复用、快捷消息、模型和发送或停止。`ui/MainActivity` 用 `remember` 分会话保存本次草稿，重建存在丢失风险。 | 优先恢复文本、选区和待发附件引用，发送失败不清空，成功只清本次提交。按键盘剩余空间限高，验证小横屏、多行、大字和长文编辑。写作辅助 S37 旧矩阵明确搁置，单列候选，若恢复需支持中止、保留、重写、放弃。 |
| `chat/ModelControlPanel` · S28–30、M11 | `ModelPanel` 可换预设、模型与思考选项，档位来自固定列表，供应商目录搜索不能替代当前可用模型搜索。 | 接 `getModelCapabilities`、`previewProvider`，按实际连接筛档位、解释 Fast 不可用及计费影响，保留继承值。补常驻搜索、最近 5 项、当前连接标记，窄屏用选择列表。联网与来源见附录。 |

## 6. 状态栏、MVU、助手、TTS · 缺完整入口

| 桌面基准与索引 | classic-01 的缺口 | 可复用能力与边界 |
|---|---|---|
| `chat/MvuPanel`、`MvuCapabilityEditor`、`modals/KnowledgeGraphModal` · C09、X02–05 | 看不到状态栏、初始表、更新日志和图谱，无法从传统界面控制重建。 | 先接 `getMvu`、`listMvuLogs`、`getKg` 只读视图，再接 `saveMvu`、`upsertKgEntity`、`upsertKgRelation`、`startStateHistoryRebuild`。重建说明范围与调用成本。验证单聊关闭后停止注入和维护，群聊遵循独立开关。 |
| `chat/AssistantPanel`、`AssistantThread`、`modals/AssistantSettingsModal` · C10、X10–14 | `AgentPages` 的角色工具、沙箱、审批和提问可复用，缺独立助手消息、模型配置、重置与写卡流程。 | 接 `getAssistantConfig`、`createAssistantChat`、`startAssistantGeneration`。主聊天和角色工作区共用模型配置，隔离消息、附件和删除范围。写卡用 `beginWorkspaceCharacterCard`、`publishWorkspaceCharacterCard`，发布前对照差异，检测并发修改。 |
| `chat/TtsPlaybackFab`、`settings-drawer/SettingsDrawerChatTtsSection`、`utils/apiPresetKind.ts` · X06–09 | 缺语音预设、音色分配、试听、手动或自动朗读、队列与缓存管理。 | 先验 `previewSpeech`、`getSpeechDirectory`、`startSpeechPlaylist`、暂停恢复、`getSpeechCacheStats` 与清理。再验音色设计和克隆。单独核实 DeepSeek 海星与暗潮、整段 WAV 就绪再播放、来电打断、终止网络和后台音频焦点。 |

## 7. 设置抽屉 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `SettingsDrawer`、`settings-drawer/SettingsDrawerChatTab`、`SettingsDrawerGlobalPromptsSection` · S31–33、G01–03 | `SettingsPage`、`SessionExtraPages`、`ModelPanel` 分页管理全局、预设和会话，有提示词、模式、锚点与预算等。未统一待保存状态、继承来源和退回草稿。 | 增补默认连接、生成参数、流式和纯 AI 等缺失字段。展示「当前」「保存后」，清空表示继承，上下文长度 0 表示关闭限制。记忆处截断与恢复先改草稿。子页往返保留滚动和输入，返回有未保存提示。 |
| `settings-drawer/SettingsDrawerPresetsTab`、`LlmConnectionAdvancedSection` · M01–12 | `ModelPanel.PresetEditor` 支持增删复制、手动测试、密钥遮罩、目录搜索、自定义头和回传思考。拉模型和测试均先 `saveAll()`，会写入未确认改动。模型列表仅取首批。 | **优先**用草稿请求，受限于已存预设时明确保存并确认。用 `listProviderModels(pageToken)` 续页、去重和重试，不静默覆盖。补多选、解析预览、缓存策略与教学。区分提示词缓存与 `startGeminiCacheCreate` 显式资源。 |
| `settings-drawer/VertexServiceAccountFields`、`SettingsDrawerGlobalConnectionSection` · M08、M14 | 手动协议列表有 OpenAI Chat、Responses、Anthropic、Gemini，Vertex 有文件导入。Bedrock Converse、Mistral Conversations 的直达选项与 Vertex 粘贴流程未齐。 | 先核对协议适配，再接 `setBedrockAwsCredentials`、`configureGoogleVertexPreset`。私钥重开用占位符，日志和预览脱敏，切换鉴权方式不误用旧凭据。 |
| `settings-drawer/SettingsDrawerChatWorldBookSection`、`SettingsDrawerChatRegexSection` · C08、W01–09、X01 | `WorldBookPages` 可导入、浏览、编辑或复制条目、挂卸、看来源。整书管理、试匹配、扫描深度、排序、全局排除和正文正则仍有缺口。 | 接 `saveWorldBook`、`deleteWorldBook`、`reorderWorldBookAttachments`、`updateWorldBookAttachment`、`setWorldBookGlobalExclusion`、`setWorldBookSelectionMode`。用 `previewContentRegex` 预览后写入 `saveSessionContentRegexRules`，验证多来源优先级。 |
| 全局应用与日志 · G09–11、M15 | `SessionExtraPages`、`HttpLogPage` 有分时段用量和日志查看复制。需核实成本覆盖范围、异常定位与复制脱敏。 | 按连接、时间和缺价样本验证总量。桌面前端也未提供独立定价规则或用量 events 编辑器，另列增强。 |

## 8. 弹窗 · 部分可用

| 桌面基准与索引 | classic-01 的用户体验 | 下一步与验收 |
|---|---|---|
| `components/modals/` 角色、身份、导入与 `AvatarCropper` · C03–06、P02–05、I05 | `CharacterPage`、`PersonaPage`、`MessagePages` 有基础字段、额外问候、头像、PNG 或 JSON 角色卡预览与导入。 | 补裁剪、只取头像或整卡、MVU 选择、角色附件及已保存 JSON 导出。用 `previewCharacterCardImport`、`commitCharacterCardImport` 分步验证，取消不改角色，导出不夹带未保存草稿。 |
| 导入导出、错误栈、HTTP 日志 · I01–11、G10–11 | `DataPage`、`SessionFiles` 有桌面 ZIP、RikkaHub、原生备份恢复及 Markdown、TXT、JSON、JSONL 和请求 JSON。备份与恢复的凭据密码用普通 `LedgerField`，可直接看见。 | **优先**默认遮罩并使用密码输入语义。空备份、错密码、导入失败、重复恢复和附件缺失分别验证，预览清楚说明覆盖范围。错误可跳到对应字段。其他业务弹窗随各区验收。 |

## 9. 复用控件 · 部分可用

桌面 `ThemedCheckbox`、`ThemedRadioTags`、`ModernSelect`、`DraggableRadioTags`、`ConfirmPopover` 和 `CodeViewer` 对应传统版 `stage/ledger/LedgerPage`、`OptionMenu` 与各编辑页。保留触屏列表、底部操作和系统返回。供应商和音色选择器支持搜索、清空及展开。补选中、不可用、忙碌和错误状态的读屏语义，图标按钮有可读名称。大字与键盘弹起时仍能触及保存，关闭最上层后焦点回到触发项。长 JSON 可折叠、复制。抽屉和弹窗分开处理遮罩与内容动画，遵循系统减少动态效果设置。

## 清单附录 · 订阅登录与原生联网

- **账号与额度（M13）**　桌面 `settings-drawer/OAuthLoginModal`、`SubscriptionUsagePanel`。传统版 `ModelPanel` 目录会过滤大部分要求 OAuth 的选项。核实 `startProviderBrowserLogin`、`completeProviderBrowserLogin` 适配系统浏览器回调，Grok 接 `startProviderDeviceLogin`、轮询与取消。登录前仅保存指定预设，保留其他草稿。区分官方 ChatGPT、历史 Codex、xAI 授权。用 `getProviderSubscriptionUsage` 显示真实数据，前台可见时自动刷新间隔至少 60 秒，允许手动刷新，失败标旧，换号清空并丢弃旧请求结果。
- **搜索、网页读取与来源（F08–10）**　桌面 `settings-drawer/SettingsDrawerGlobalWebSearchSection`、`chat/MessageWebSources`。传统版 `LiveSession` 缺用户控制的联网选择。先用 `getWebSearchConfiguration`、`saveWebSearchConfiguration`、`getWebSearchStatus` 管理原生与 Tavily、博查、Brave，再把 `WebSearchOptions` 传入发送、重写和群聊。主聊天、助手分别控制，默认状态可见。区分搜索与读取进度，保留正文引用，末尾来源按网址去重、折叠。用模拟请求验证关掉联网后不发搜索请求。

## 安卓补充与平台取舍

**情景记忆单独验收。** `MemoryPage` 和 `Scenario` 已提供独立情景数据，角色卡的 `scenario` 描述与会话的 `ChatOverrides.scenarioId` 需分开保留。用 `listScenarios`、`saveScenario(expectedVersion)`、`mountScenario` 回归同角色多会话共享、切换与卸载、阻止跨角色误挂、并发修改冲突。分叉、摘要、清理、桌面导入和原生备份恢复后，逐项比对角色归属、挂载关系、正文及实际送给模型的上下文。桌面缺字段时明确导入报告，避免把缺值当成删除指令。

**原生替代。** 列表与详情代替窄屏常驻侧栏，长按或明确操作按钮承接悬停，系统返回承接 Esc，系统文件选择器承接文件路径，系统浏览器承接登录。Windows 安装程序、WebGPU 着色器编辑、本地 CUDA 语音服务进程和浏览器扩展抓取不计入移动端必做界面。背景、语音、数据导入的用户目标仍需通过静态图、系统语音或远程网关、可导入文件分别验证。

**回归入口。** [WorkspaceTest](../../app/src/test/java/com/simpletavern/app/ui/WorkspaceTest.kt) 覆盖紧凑手机、深色、宽屏、横屏大字及 Markdown，[LiveSessionTest](../../app/src/test/java/com/simpletavern/app/stage/session/LiveSessionTest.kt) 可扩充生成、停止、重写、重试用例。另测真机键盘、读屏、后台回收、长列表帧耗时和数据往返。涉及真实供应商的测试需用户主动触发，并提示可能产生费用。

