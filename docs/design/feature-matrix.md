# 功能对照表（草稿）

起草于 2026-11-02，供 M1 定范围、M2 排批次用（见 [dev-plan.md](dev-plan.md)「阶段 4 之后」、[HANDOFF.md](../HANDOFF.md) §3、§6）。

## 怎么标频率

请 Milton 在每行的 **频率** 一列填一个字：

| 填 | 意思 | 用在哪 |
|---|---|---|
| **高** | 几乎每次玩都会用到 | 进 M1，没有它手机上就玩不下去 |
| **中** | 每周会用几次，或者写卡、整理时一定要用 | M2 第一批 |
| **低** | 偶尔用，没有也能忍 | M2 后面几批 |
| **不用** | 不打算在手机上用 | 只留后端，或者不做 |

- 拿不准就空着，或者写「？」，我们再问。
- 想补一句的，直接写在 **备注** 里，例如「只在写卡时用」「rikkahub 里天天用」。
- 表里没有、但你日常在用的功能，加在最后一节「作者补充」里。

## 各列的意思

- **后端**：安卓 `core` 门面（`core/api/.../SimpleTavernCore.kt`）有没有对应接口。
  - **有**：括号里是接口名。
  - **部分**：能拼出来，但缺一块，备注里写缺什么。
  - **无**：要先补后端。
  - **前端**：纯界面上的事，不需要后端。
- **移动端现状**：
  - **牌桌已有**：新前端（`app/.../stage/`）已经能用。
  - **旧前端有**：只在旧 Compose 前端（`MainActivity`，M1 后删除）里有，牌桌还没有。
  - **没有**：两套前端都没有。
- **演出**：`scene-spec.md` 里写了这个功能的牌桌演出，填节号；空着表示 scene-spec 没写，M1/M2 先用账簿纸普通页面。
- **备注** 里的方括号是 HANDOFF §3 的现行取舍：**[必须有]**、**[不打磨]**、**[暂不露出]**（后端保留，UI 暂不露出）、**[不搬]**。频率标完后，§3 会照着重排。备注里的 **R-编号** 指向文末「Rikkahub 定制」一节。

---

## 1. 会话与消息

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| S01 | 会话列表：按角色分行浏览 | 会话 | 有（`observeChats`、`listChats`） | 牌桌已有（地面网格）；旧前端有（牌架） | §3 |  | 活跃度做旧（§3 末条）还没做 |
| S02 | 新建会话（带开场白） | 会话 | 有（`createChat`、`characterOpeningMessages`） | 牌桌已有 | §6 |  | 新建时选开场白、选 Persona 还没有入口 |
| S03 | 进入 / 退出会话（含预测性返回） | 会话 | 前端 | 牌桌已有 | §6、§8、§18 |  |  |
| S04 | 会话重命名 | 会话 | 有（`saveChat` 的 `title`） | 没有 |  |  | 牌背上写会话名（§1） |
| S05 | 删除会话 | 会话 | 有（`deleteChat`） | 旧前端有（长按出暗格） | §7 |  |  |
| S06 | 发送消息，流式出字 | 消息 | 有（`startGeneration`、`observeGeneration`） | 牌桌已有 | §10、§16 |  | [必须有] |
| S07 | 停止生成 | 消息 | 有（`stopTask`） | 牌桌已有 |  |  | [必须有]；牌桌上是手牌「停止」 |
| S08 | 重新生成（重写） | 消息 | 有（`startRegeneration`） | 牌桌已有；旧前端有 | §11 |  | [必须有] |
| S09 | 切换候选版本 | 消息 | 有（`selectCandidate`） | 牌桌已有；旧前端有 | §11 |  | [必须有] |
| S10 | 重试：最后一条是自己的消息时直接要回复 | 消息 | 有（`startGeneration(chatId, null)`） | 牌桌已有 |  |  | 左滑触发 |
| S11 | 思考内容展示（展开 / 收起、用时） | 消息 | 有（候选的 `reasoningContent`） | 牌桌已有 |  |  |  |
| S12 | Markdown 排版 | 消息 | 前端 | 牌桌已有 | §1 |  |  |
| S13 | 长消息：牌内滚动、全屏阅读 | 消息 | 前端 | 牌桌已有 | §12 |  | 全屏时斜体变淡的问题未修 |
| S14 | 编辑消息正文 | 消息 | 有（`editSelected`） | 没有 | §13 |  | [必须有] |
| S15 | 编辑消息：改发言角色（系统 / 角色 / 用户）、改思考 | 消息 | 有（`editSelected(nodeId, MessageCandidate)`） | 没有 | §13 |  | 桌面消息编辑弹窗里有 |
| S16 | 编辑后「保存并发送」（编辑并截断后续，再生成） | 消息 | 有（`editSelectedAndTruncate` + `startGeneration`） | 没有 | §13 |  |  |
| S17 | 删除一条消息 | 消息 | 有（`deleteMessageNode`） | 没有 | §13（烧牌） |  | 桌面要确认；不截断后续 |
| S18 | 删除某一个候选版本 | 消息 | 有（`deleteCandidate`） | 没有 |  |  | 桌面没有单独入口 |
| S19 | 截断：删掉某条之后的全部消息 | 消息 | 有（`truncateMessagesAfter`） | 没有 |  |  | 桌面没有单独入口 |
| S20 | 分叉：从某条消息起开一个新会话 | 会话 | 有（`forkChat`） | 没有 | §13（封条新牌） |  | [必须有] |
| S21 | 分叉血缘：跳回源会话、查看某条消息的子分叉 | 会话 | 有（`forkLineage`） | 没有 |  |  | 桌面顶部横幅和消息上的分叉数 |
| S22 | 创建分支：完整复制整个会话 | 会话 | 有（`branchChat`） | 没有 |  |  | 和 S20 不同：带全部历史、记忆、MVU 快照 |
| S23 | 手动锚点截断（上下文起点 + 向前保留 N 条） | 上下文 | 有（`saveChat` 的 `contextStartMessageId`、`contextStartKeepBeforeMessages`） | 没有 | §13（封存的牌捆） |  | 作者的主要上下文管理方式（HANDOFF §2） |
| S24 | 手工追加一条消息（不生成） | 消息 | 有（`appendMessage`） | 没有 |  |  | 桌面没有单独入口 |
| S25 | 回到最新 | 消息 | 前端 | 牌桌已有（上滑把翻开的牌盖回） | §9 |  |  |
| S26 | 消息上的缓存读 / 写、Fast 未生效标记 | 消息 | 有（候选的 usage / 生成元数据） | 没有 |  |  |  |
| S27 | 缓存命中率（全会话汇总） | 用量 | 有（`usageSummary`） | 没有 |  |  | 有意只做汇总（HANDOFF §10） |
| S28 | 本局模型：换预设和模型 | 模型 | 有（`saveChat` 的 `presetId`、`paramsJson.model`） | 牌桌已有（模型面板）；旧前端有（选预设） |  |  |  |
| S29 | 本局思考深度 | 模型 | 有（`paramsJson.reasoning_effort`） | 牌桌已有（模型面板） |  |  |  |
| S30 | Fast 模式（约 2 倍计费） | 模型 | 有（参数 `speed` / `service_tier`） | 没有 |  |  | 桌面模型面板里有 |
| S31 | 会话生成参数：温度、top_p、最大输出、上下文长度、条数上限 | 会话设置 | 有（`saveChat` 的 `paramsJson`、`contextMessageLimit`） | 没有 | §15 |  |  |
| S32 | 会话系统提示（追加 / 覆盖全局） | 会话设置 | 有（`overrides.prompt`、`sessionSystemPromptMode`） | 没有 | §15 |  |  |
| S33 | 纯 AI 模式 | 会话设置 | 有（`overrides.pureAiMode`、`createChat(pureAiMode)`） | 没有 |  |  |  |
| S34 | 群聊：新建、群设置、成员设置（概率、延迟、成员模型） | 群聊 | 有（`createChat(isGroup, memberIds)`、`ChatSession.memberSettings`） | 没有 |  |  | [暂不露出]；`LiveSession` 已按群聊写好但没跑过 |
| S35 | 群聊：暂停 / 继续轮次、让某个成员插话 | 群聊 | 有（`startGroupGeneration`、`startGeneration(interjectCharacterId)`、`stopTask`） | 没有 |  |  | [暂不露出] |
| S36 | 单聊复制成群聊 | 群聊 | 有（`promoteChatToGroup`） | 没有 |  |  | [暂不露出] |
| S37 | 写作辅助：帮我写、润色并扩写草稿 | 输入 | 无 | 没有 |  |  | 桌面输入区有 |
| S38 | 快捷消息 | 输入 | 无 | 没有 | §15（拓展） |  | rikkahub 上游功能，作者加过长按编辑（R-08） |
| S39 | 长消息全屏编辑、编辑框内查找 | 输入 | 前端 | 没有（牌桌输入牌只有普通输入框） |  |  | R-11 |
| S40 | 离开会话 / 切后台时继续生成 | 消息 | 有（前台服务，`observeActiveTasks`） | 牌桌已有（后端自带通知） |  |  | rikkahub 另有悬浮窗进度 |

## 2. 角色

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| C01 | 角色列表 | 角色 | 有（`observeCharacters`） | 牌桌已有（地面 A 列）；旧前端有 | §3 |  |  |
| C02 | 新建角色 | 角色 | 有（`saveCharacter`） | 旧前端有 | §4、§5 |  | [必须有] |
| C03 | 编辑角色字段：名称、简介、详细设定、世界背景、回复格式、开场白、示例对话 | 角色 | 有（`saveCharacter`） | 旧前端有 | §5 |  | [必须有]，写卡要顺手；牌桌上从哪里进入编辑还没定（scene-spec §22） |
| C04 | 额外开场白（追加、草稿、移除） | 角色 | 有（`extraJson.extraFirstMessageEntries`、`characterOpeningMessages`） | 旧前端有 |  |  |  |
| C05 | 角色头像：更换、裁剪 | 角色 | 有（`setCharacterAvatar`、`clearCharacterAvatar`）；裁剪是前端 | 旧前端有（换头像，无裁剪） |  |  |  |
| C06 | 点头像放大预览 | 角色 | 前端 | 没有 |  |  |  |
| C07 | 删除角色（连带删除其会话） | 角色 | 有（`deleteCharacter`） | 没有 |  |  |  |
| C08 | 角色挂世界书（加入、排序、移除） | 角色 | 有（`attachWorldBookToCharacter`、`detachWorldBookFromCharacter`） | 没有 |  |  | [不打磨] |
| C09 | 角色 MVU：启用、模式、指令、初始状态表 | 角色 | 有（`saveCharacter` 的 MVU 字段） | 没有 |  |  | [暂不露出] |
| C10 | AI 写卡助手（角色编辑里提要求，助手改卡） | 角色 | 有（`beginWorkspaceCharacterCard`、`patchWorkspaceCharacterCard`、`publishWorkspaceCharacterCard`） | 没有 |  |  | [暂不露出]（属于助手） |

## 3. Persona

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| P01 | Persona 列表、选默认 Persona | Persona | 有（`observePersonas`、`AppSettings.selectedPersonaId`） | 没有 |  |  | [必须有] |
| P02 | 新建 / 编辑 Persona（名称、描述） | Persona | 有（`savePersona`） | 没有 |  |  | [必须有] |
| P03 | Persona 头像 | Persona | 有（`setPersonaAvatar`、`clearPersonaAvatar`） | 没有 |  |  |  |
| P04 | 删除 Persona | Persona | 有（`deletePersona`） | 没有 |  |  |  |
| P05 | 会话绑定 Persona：新建时指定、会话中切换（切换确认：仍然继续 / 新建会话） | Persona | 有（`createChat(userPersonaId)`、`saveChat` 的 `userPersonaId`） | 没有 |  |  | R-04：作者在 rikkahub 里专门加了会话身份绑定 |

## 4. 预设与模型

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| M01 | 预设列表、新建、编辑 | 预设 | 有（`listPresets`、`savePreset`） | 牌桌已有（模型面板）；旧前端有 |  |  | [必须有]；只问协议、端点、key、模型 |
| M02 | 删除预设 | 预设 | 有（`deletePreset`） | 牌桌已有；旧前端有 | §17（警示风格确认） |  |  |
| M03 | API key 遮罩 + 显示开关 | 预设 | 有（`setProviderCredential`、`getProviderCredential`） | 牌桌已有 |  |  |  |
| M04 | 测试连接（手动点按钮） | 预设 | 有（`testConnection`） | 牌桌已有；旧前端有 |  |  | [必须有]；会产生真实费用，不能自动发 |
| M05 | 从 API 拉模型列表、预设里增删多个模型 | 预设 | 有（`listProviderModels`） | 牌桌已有（模型面板） |  |  |  |
| M06 | 复制预设 | 预设 | 前端（`savePreset` 存新 ID） | 没有 |  |  |  |
| M07 | 供应商目录：名称下拉、按供应商分组搜索 | 预设 | 有（`getProviderCatalog`、`getModelCatalog`） | 没有 |  |  |  |
| M08 | 高级连接字段（自定义头、`maxTokenField` 等） | 预设 | 有（预设 `configJson`） | 没有 |  |  |  |
| M09 | Prompt 缓存设置：缓存模式、断点、显式缓存标记；缓存教学 | 预设 | 有（预设 `configJson`） | 没有 |  |  | 教学是桌面多步弹窗 |
| M10 | 回传思考内容（`reasoning_content`） | 预设 | 有（预设 `configJson`） | 没有 |  |  | DeepSeek 带工具时必须开 |
| M11 | 解析预览：看实际会用的协议、地址、模型能力 | 预设 | 有（`previewProvider`、`getModelCapabilities`） | 没有 |  |  |  |
| M12 | 全局默认连接（不走预设时的 URL / key / 模型） | 预设 | 有（`AppSettings.llm`） | 没有 |  |  | 牌桌只按预设选 |
| M13 | OAuth / 订阅登录（设备码、浏览器回调）、订阅用量 | 预设 | 有（`startProviderDeviceLogin`、`startProviderBrowserLogin`、`getProviderSubscriptionUsage` 等） | 没有 |  |  | [暂不露出] |
| M14 | Vertex / Bedrock 凭据 | 预设 | 有（`configureGoogleVertexPreset`、`setBedrockAwsCredentials`） | 没有 |  |  |  |
| M15 | 模型定价规则、成本目录 | 用量 | 有（`getPricingRules`、`installModelPricingCatalog`） | 没有 |  |  | 桌面也没有设置页入口 |

## 5. 世界书

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| W01 | 世界书列表 | 世界书 | 有（`observeWorldBooks`） | 没有 | §14、§15 |  | 世界书只在账簿纸上管理，不上牌桌 |
| W02 | 导入世界书文件（SimpleTavern / SillyTavern lorebook JSON） | 世界书 | 有（`importWorldBook`） | 没有 |  |  | [不打磨]；导入后不自动启用 |
| W03 | 新建、重命名、删除世界书 | 世界书 | 有（`saveWorldBook`、`deleteWorldBook`） | 没有 |  |  |  |
| W04 | 条目编辑：标题、关键词（正则）、内容、启用、顺序、复制、删除 | 世界书 | 有（`saveWorldBook`） | 没有 | §15（长按进管理界面） |  | [不打磨]，「做小改」 |
| W05 | 条目试匹配 | 世界书 | 无（桌面在前端本地算） | 没有 |  |  |  |
| W06 | 挂到会话、卸下、排序、会话扫描深度 | 世界书 | 有（`attachWorldBook`、`detachWorldBook`、`reorderWorldBookAttachments`、`updateWorldBookAttachment`） | 没有 | §15（盖章） |  | [不打磨]；作者习惯进会话后按需手动挂 |
| W07 | 设为全局、某会话里排除全局书 | 世界书 | 有（`saveWorldBook` 的 `globalActive`、`setWorldBookGlobalExclusion`） | 没有 |  |  |  |
| W08 | 选择模式：合并 / 只用角色的 / 只用会话的 | 世界书 | 有（`setWorldBookSelectionMode`） | 没有 |  |  | 桌面界面上没找到入口 |
| W09 | 查看当前会话实际生效的世界书 | 世界书 | 有（`activeWorldBooks`） | 没有 |  |  |  |

## 6. 记忆

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| Me01 | 查看 / 编辑长期记忆 | 记忆 | 有（`getMemory`、`editMemory`） | 没有 | §14（A 列左侧的牌堆） |  | [必须有] |
| Me02 | 手动总结（增量，接在已有记忆后） | 记忆 | 有（`startMemorySummary`、`getMemorySummaryProgress`） | 没有 |  |  |  |
| Me03 | 从头重建总结 | 记忆 | 有（`startMemorySummary(rebuild = true)`） | 没有 |  |  |  |
| Me04 | 自动总结（每 N 条；静默或先问） | 记忆 | 有（`autoMemorySummaryEveryN`、`pendingMemorySummary`、`confirmMemorySummary`） | 没有 |  |  | 作者从不开自动总结（HANDOFF §2） |
| Me05 | 从已存记忆处截断 / 恢复完整上下文 | 记忆 | 有（`saveChat` 的 `contextStartMessageId`，与 S23 同一组字段） | 没有 | §13 |  | 桌面「当前会话」页里的按钮 |
| Me06 | 压缩历史：总结后删掉旧消息，或建新分支再压缩 | 记忆 | 部分（有总结 + `branchChat` + 锚点截断，没有「总结后删历史并把总结插在开头」） | 没有 | §15（「压缩历史」，保留原文） |  | R-03：作者在 rikkahub 里恢复并扩展过这个功能 |
| Me07 | 情景关联记忆：挂到某条消息上 | 记忆 | 无 | 没有 | §14（牌面装饰封线） |  | 见文末待确认 |
| Me08 | 在会话设置里「挂载记忆」 | 记忆 | 部分（记忆是每个会话一份，没有可挂载的记忆库；助手另有记忆池 `getAssistantMemoryPool`） | 没有 | §15（盖章） |  | 见文末待确认 |

## 7. 导入、导出、备份

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| I01 | 从桌面 ZIP 导入（含进度、导入报告） | 导入 | 有（`startImport`、`runImport`、`observeImportTaskProgress`、`getImportReport`） | 旧前端有 | §4（导入后牌组落满地面） |  | [必须有] |
| I02 | 原生备份导出（可选带凭据，另设密码） | 备份 | 有（`startBackup`、`exportBackup`） | 没有 |  |  | [必须有] |
| I03 | 原生备份恢复 | 备份 | 有（`preflightNativeBackup`、`inspectNativeRestore`、`startNativeRestore`） | 没有 |  |  | [必须有] |
| I04 | RikkaHub 备份导入 | 导入 | 有（`startImport`，来源 rikkahub） | 没有 |  |  | [暂不露出] |
| I05 | SillyTavern 单张角色卡导入（PNG 内嵌 / JSON；可选只用头像） | 导入 | 有（`previewCharacterCardImport`、`commitCharacterCardImport`） | 没有 |  |  | 作者角色基本原创，可能用得少 |
| I06 | SillyTavern 整批数据导入 | 导入 | 无 | 没有 |  |  | 桌面有 |
| I07 | JanitorAI 聊天 / 角色抓取 | 导入 | 无 | 没有 |  |  | 桌面有 |
| I08 | 导出会话 TXT / JSON / JSONL | 导出 | 无 | 没有 |  |  | 桌面导出弹窗 |
| I09 | 导出会话 Markdown、导出供应商请求 JSON | 导出 | 无（`buildContext` 只给诊断，不给请求体） | 没有 |  |  | R-09 |
| I10 | 消息多选、批量导出 | 导出 | 无 | 没有 |  |  | R-10 |
| I11 | 导出角色 JSON / 角色 + 世界书 ZIP | 导出 | 无 | 没有 |  |  |  |
| I12 | 启动时数据完整性扫描与修复 | 数据 | 无 | 没有 |  |  | 桌面启动时自动跑 |
| I13 | 清理附件文件（只清会话附件 / 全部） | 数据 | 无 | 没有 |  |  | R-13 |
| I14 | 测试用：数据库存档 / 读档、一键重置测试数据 | 数据 | 部分（`TestDataImport` 只在模拟器上跑） | 没有 |  |  | M0 正在做，不算日用功能，不用标 |

## 8. 搜索与附件

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| F01 | 会话内搜索：关键字、上一个 / 下一个、命中摘要 | 搜索 | 有（`searchMessages`、`getMessageNodeForCandidate`） | 没有 |  |  | R-01：作者做过精确定位、高亮、三行上下文预览 |
| F02 | 全局搜索（跨会话） | 搜索 | 无（`searchMessages` 必须给 `chatId`） | 没有 |  |  | R-01 |
| F03 | 发图片：选图、移除、发送 | 附件 | 有（`importChatAttachment`、`startGeneration(attachmentIds)`） | 没有 | §14（蜡封） |  |  |
| F04 | 聊天图片预览 | 附件 | 有（`getChatAttachmentContent`） | 没有 |  |  |  |
| F05 | 发 txt 等文件 | 附件 | 有（`importChatAttachment`，按 MIME） | 没有 | §14（蜡封）、§15（上传） |  | 桌面只有图片 |
| F06 | 从已存过的附件里再选一次 | 附件 | 无（没有列出已有附件的接口） | 没有 |  |  | R-12 |
| F07 | 从工作区选文件当附件 | 附件 | 有（`exportSandboxFileToChatAttachment`） | 没有 |  |  | R-05；工作区本身是 [暂不露出] |
| F08 | 网络搜索开关（打开后每次发送都搜） | 搜索 | 有（`startGeneration(webSearch = WebSearchOptions)`） | 没有 | §15（开关） |  |  |
| F09 | Gemini 搜索来源：原生 Google Search / 第三方 | 搜索 | 有（`WebSearchOptions`） | 没有 |  |  |  |
| F10 | 搜索服务配置（Tavily / 博查 / Brave 的 key）与剩余额度 | 搜索 | 有（`saveWebSearchConfiguration`、`getWebSearchStatus`） | 没有 |  |  |  |

## 9. 设置

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| G01 | 全局系统提示词、预填充（prefill）及开关 | 提示词 | 有（`AppSettings.prompts`） | 没有 |  |  |  |
| G02 | 全局生成默认值：温度、top_p、最大输出、上下文长度 | 提示词 | 有（`AppSettings.generationDefaults`） | 没有 |  |  |  |
| G03 | 流式输出开关 | 设置 | 有（`AppSettings.streamEnabled`） | 没有 |  |  |  |
| G04 | 世界书默认扫描深度 | 设置 | 有（`AppSettings.worldBookEntryScanDepthDefault`） | 没有 |  |  |  |
| G05 | 主题 / 色系 | 外观 | 有（`AppSettings.themeId`） | 没有 | §16（主题色进背景光） |  | 牌桌上可能变成「角色主题色」 |
| G06 | 字号、自定义字体 | 外观 | 无 | 没有 |  |  | 牌面固定思源宋体 |
| G07 | 页面背景图、透明度、模糊 | 外观 | 无 | 没有 |  |  | 牌桌有自己的背景幕，可能不需要 |
| G08 | WebGPU 背景与着色器编辑 | 外观 | 无 | 没有 |  |  | [不搬] |
| G09 | 用量与成本摘要（按范围、时间） | 用量 | 有（`usageSummary`、`usageEventsPage`） | 没有 |  |  |  |
| G10 | HTTP 请求日志 | 诊断 | 无 | 没有 |  |  |  |
| G11 | 报错详情：复制错误、跳到设置 | 诊断 | 前端 | 没有 | §17 |  |  |
| G12 | 检查更新 | 应用 | 无 | 没有 |  |  | 安卓自己装包，可能不需要 |
| G13 | 后台任务通知权限提示 | 应用 | 有（`taskNotificationsEnabled`） | 没有 |  |  |  |
| G14 | 设置入口（手牌抽出一张挡在镜头前） | 应用 | 前端 | 没有（现在手牌只有「收牌」「停止」） | §1、§2 |  | scene-spec §22 待定 |
| G15 | 首次打开（没有数据时的开场） | 应用 | 前端 | 没有 | §4 |  |  |

## 10. 其他（正则、MVU、KG、TTS、助手等）

HANDOFF §3 里这些都是 [暂不露出]。如果其中某项你其实常用，标出来就会挪进 M2。

| 编号 | 功能 | 类别 | 后端 | 移动端现状 | 演出 | 频率 | 备注 |
|---|---|---|---|---|---|---|---|
| X01 | 正文正则：会话 / 角色规则的启用、编辑、排序、试运行 | 正则 | 有（`saveSessionContentRegexRules`、`saveCharacterContentRegexRules`、`previewContentRegex`） | 没有 |  |  | [暂不露出] |
| X02 | MVU 状态栏、MVU 面板、工作日志 | MVU | 有（`getMvu`、`saveMvu`、`listMvuLogs`、`startMvuUpdate`） | 没有 |  |  | [暂不露出] |
| X03 | 群聊 MVU（锚定成员、模板成员） | MVU | 有（`overrides.groupMvuEnabled` 等） | 没有 |  |  | [暂不露出] |
| X04 | MVU / 图谱历史重建 | MVU | 有（`startStateHistoryRebuild`） | 没有 |  |  | 桌面没有单独入口 |
| X05 | 知识图谱：开关、查看、增删实体和关系、清空 | KG | 有（`getKg`、`saveKg`、`upsertKgEntity`、`upsertKgRelation`、`startKgUpdate`） | 没有 |  |  | [暂不露出] |
| X06 | TTS：朗读消息、播放队列、暂停、终止 | TTS | 有（`startSpeechTask`、`startSpeechPlaylist`、`pauseSpeechPlayback` 等） | 没有 |  |  | [暂不露出] |
| X07 | TTS 预设与音色：拉音色列表、克隆、音色设计、试听 | TTS | 有（`getSpeechDirectory`、`startSpeechVoiceClone`、`startSpeechVoiceDesign`、`previewSpeech`） | 没有 |  |  | [暂不露出]；桌面本地 GLM / Qwen3 / OmniVoice 启动不适用于手机 |
| X08 | 会话 TTS：自动朗读、文本后处理、情绪标签、音色 | TTS | 有（`overrides.ttsJson`、`preprocessSpeech`） | 没有 |  |  | [暂不露出] |
| X09 | TTS 缓存统计与清空 | TTS | 有（`getSpeechCacheStats`、`clearSpeechCache`） | 没有 |  |  |  |
| X10 | 聊天助手（记忆写入、网络搜索、破坏性工具开关；重写、编辑、删除助手消息） | 助手 | 有（`startAssistantGeneration`、`saveAssistantConfig`、助手记忆接口） | 没有 |  |  | [暂不露出] |
| X11 | 工作区（沙箱）：挂载、更换、文件读写、shell | 助手 | 有（`createSandbox`、`sandboxRead`、`runShell` 等） | 没有 | §15（工作区） |  | [暂不露出] |
| X12 | MCP 服务器 | 助手 | 有（`configureAssistantMcpServers` 等） | 没有 |  |  | [暂不露出] |
| X13 | Skill：安装、编辑、启用 | 助手 | 有（`installAssistantSkill`、`setAssistantEnabledSkills` 等） | 没有 | §15（skill） |  | [暂不露出] |
| X14 | 工具调用审批、模型向用户提问（ask_user） | 助手 | 有（`pendingApprovals`、`approve`、`reject`、`getUserQuestion`、`submitUserAnswers`） | 没有 |  |  | R-07 |
| X15 | 提示词注入（rikkahub 的模式注入） | 提示词 | 部分（导入时转成常驻世界书条目，没有单独的数据和接口） | 没有 | §15（拓展） |  | 见文末待确认 |
| X16 | Gemini 显式缓存管理 | 缓存 | 有（`startGeminiCacheCreate`、`geminiCacheResourcesPage` 等） | 没有 |  |  |  |
| X17 | 清理会话：删除全部思考内容和工具调用 | 会话 | 无 | 没有 | §15（「清理会话」，警示确认）、§17 |  | R-06 |
| X18 | 报错演出：单张牌像素化、全屏滤镜 | 诊断 | 前端 | 没有 | §17 |  |  |

---

## Rikkahub 定制

来源：`E:\Rikkahub\rikkahub`，远端 `DuoHBshuijiao/rikkahub`，相对 `upstream/master` 领先 45 个提交，其中作者 DuoHBshuijiao 自己的有 25 个（2026-10-22 至 10-30），其余是同步上游。下面按功能归并，去掉了纯构建、测试和格式化的提交（`575a1ee4`、`53384899` 等）。

| 编号 | 定制内容 | 提交 | 对应本表 | SimpleTavern 后端 |
|---|---|---|---|---|
| R-01 | 会话内搜索与全局搜索：关键词精确定位、高亮动画、三行上下文预览；修复聊天记录搜索列名歧义 | `54ef71f9`、`4ea0d5e7`、`36605e1c`（合并时整合增量搜索索引） | F01、F02 | 会话内有，全局无 |
| R-02 | Markdown 换成 BetterText，保留精确搜索和文字选择；修流式解析时选择文字崩溃 | `2c208373`、`31dd0e4d`、`ac0c3f82` | S12、F01 | 前端 |
| R-03 | 压缩上下文后清理历史；新增「创建新分支并压缩」（保留原会话完整历史，新分支以总结开头，后接最近消息） | `c66ab8d8` | Me06、S22 | 部分 |
| R-04 | 多用户身份（Persona）管理、会话绑定身份、`{{user}}` 占位符同步 | `aa60ff28` | P01–P05 | 有 |
| R-05 | 从工作区选文件当聊天附件；修跨包名的文件地址、明确工作区默认目录 | `2bfe4055`、`56c6d6a2` | F07、X11 | 有 |
| R-06 | 会话内容清理：选择删除思考内容和 / 或工具调用（所有候选版本） | `70484546` | X17 | 无 |
| R-07 | ask_user 提问：单选多选统一为可编辑选项、草稿恢复 | `1240d184`、`91c5fd07` | X14 | 有 |
| R-08 | 长按编辑拓展（快捷消息、提示词），全屏编辑 | `edd77861` | S38、X15 | 无 |
| R-09 | 会话导出 Markdown、导出供应商请求 JSON | `bad212db` | I09 | 无 |
| R-10 | 独立的消息多选界面、批量导出 | `1e9e2c9f` | I10 | 无 |
| R-11 | 长文本全屏编辑、查找定位；编辑长消息时输入法动画不打乱列表（未提交，`docs/performance/chat-editor-ime.md`） | `2b2a2d7e` + 工作区未提交改动 | S39、S14 | 前端 |
| R-12 | 从内部存储复用历史附件 | `4ee7ca39` | F06 | 无 |
| R-13 | 附件清理：新增「仅清理会话附件」范围，统一引用检查，保护共享附件 | `7c566d50`、`0bff25d4` | I13 | 无 |
| R-14 | 修复切到 ChatGPT 登录端点时外来思考内容导致请求失败 | `7fd609b6` | M13 | 订阅登录 [暂不露出] |
| R-15 | 去掉赞助推广和内置预设、反色图标、个人包名与签名；媒体保存提示随语言切换 | `52bab5c3`、`70484546`、`97fc2ec2` | — | 不是功能，不用标 |

从这些改动看出来的习惯（供排优先级参考，请作者纠正）：

- **找旧内容很频繁**：搜索做了三轮，要求精确跳到那一句、带上下文。
- **长文本多**：消息和提示词都需要全屏编辑和查找，键盘弹出时不能乱跳。
- **手动管上下文**：压缩时要保留原历史（建分支），和 HANDOFF 里「手动锚点截断、不开自动总结」一致。
- **会话要干净**：会删思考和工具内容、清附件，导出成 Markdown 存档。
- **常用多个身份**，每个会话固定一个。

---

## 需要作者确认

1. **压缩历史（Me06）**：手机上要不要 rikkahub 那种「总结后删掉旧消息」？还是只用锚点截断（S23）加「建分支后再截断」就够？scene-spec §15 写的是「压缩历史保留原文」，和 rikkahub 默认删历史不一样。
2. **清理会话（X17）**：scene-spec §15 的「清理会话」是指 rikkahub 那种删思考和工具内容（R-06），还是清空整个会话的消息？两者后端都没有。
3. **挂载记忆（Me08）、情景关联记忆（Me07）**：现在每个会话只有一份长期记忆，没有可以挂载的记忆库，也没有挂到某条消息上的记忆。这两处 scene-spec 里的设想还要不要？要的话需要先定数据模型。
4. **快捷消息（S38）、提示词注入（X15）**：rikkahub 里常用吗？SimpleTavern 后端都没有；提示词注入能不能直接用「常驻的世界书条目」代替？
5. **删除消息（S17）和截断（S19）**：桌面只有删单条；rikkahub 习惯里有没有「从这里往后全删」？
6. **群聊（S34–S36）**：HANDOFF 写的是暂不露出，但牌桌的 `LiveSession` 已经按群聊写好。手机上真的不玩群聊吗？
7. **TTS（X06–X09）**：桌面有整套 TTS，rikkahub 上游也有朗读。手机上会听吗？
8. **导出（I08–I11）**：手机上要哪几种？桌面的 TXT / JSON / JSONL，还是 rikkahub 里加的 Markdown 和请求 JSON？
9. **外观（G05–G07）**：牌桌有固定的牌面字体和背景幕，桌面的主题、字号、背景图在手机上还要不要？字号可能仍然需要。
10. **写作辅助（S37）**：桌面输入区的「帮我写 / 润色扩写」在桌面上常用吗？后端没有，要补。
11. **SillyTavern / Janitor 导入（I05–I07）**：角色基本原创，这几项是不是都可以标「不用」？
12. **助手、工作区、MCP、skill（X10–X13）**：rikkahub 上游以这些为卖点，作者定制里也碰过工作区附件（R-05）和 ask_user（R-07）。在角色扮演之外，手机上会用 SimpleTavern 当通用助手吗？还是继续用 rikkahub 做这件事？
13. **W05、W08**：世界书条目试匹配、世界书选择模式在桌面上用过吗？

## 作者补充

（表里没有、但日常在用的功能写在这里。）

| 功能 | 在哪里用（桌面 / rikkahub / 其他） | 频率 | 备注 |
|---|---|---|---|
|  |  |  |  |
