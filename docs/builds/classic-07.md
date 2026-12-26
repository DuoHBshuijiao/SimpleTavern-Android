# SimpleTavern Android 传统版 07

[下载测试包](../../build/SimpleTavern-classic-07-profile.apk) · [逐项进度](../design/classic-progress.md) · [下一批计划](../design/classic-roadmap.md) · [上一版](classic-06.md)

**覆盖安装前请备份。** 测试包沿用 com.simpletavern.app.debug。签名相同会覆盖原来的 debug 或 profile 并沿用本地数据。若签名不同，请保留原安装及数据。本轮未安装到用户设备。

## 一轮使用多个工具

[收起摘要](../../app/build/outputs/roborazzi/tools-compact.png) · [展开同轮调用](../../app/build/outputs/roborazzi/tools-open.png) · [逐项查看和复制](../../app/build/outputs/roborazzi/tool-details.png) · [320 dp 深色界面](../../app/build/outputs/roborazzi/tools-dark.png)

同一轮的工具默认合并为一条摘要。示例中，林岚读两份灯塔记录，随后请求写一份汇总。两次读取返回的顺序与请求相反，写入被拒绝。点「3 项工具调用」能按原次序看到北岸、南岸两个文件名和汇总文件的拒绝状态。单项调用直接点开详情。不同轮次分开显示，模型中途说的话和思考保留在原处。

- **详情**　参数和返回结果分开显示。文件内容、终端输出等都按纯文本展示。点击「复制」取得原始文本，当单段超过 65,536 个字符时可按需选择文字，隐藏整段复制按钮。长输出分块按需排版，首屏最多展开 6 行调用，继续点按可查看更多。中断后无结果显示「未完成」，无法一一对应时提示「无法匹配」。
- **启用**　在角色设置中开放需要的工具，文件操作需要可用的工作区。已有助手配置也可调用获准工具，独立助手管理页仍待补齐。沿用原有审批和次数上限。模型决定是否一次给出多个调用，不需要额外开关。批次通过校验后，按声明顺序逐项审批、执行和保存。拒绝只影响当前项，达到单轮上限后逐项返回跳过信息。取消会阻止后续调用，已执行的文件操作不会被自动撤销。
- **DeepSeek**　[官方 1214 发布说明](https://api-docs.deepseek.com/zh-cn/news/news261214/)介绍了并行工具调用。[官方接入页](https://api-docs.deepseek.com/zh-cn/)对应的模型 ID 为 `deepseek-flash`。在 OpenAI 兼容 Chat 接口，流式片段按 index 组装，非流式响应可按数组顺序读取。发往官方 HTTPS 接口的携带工具定义的请求会依照[思考模式要求](https://api-docs.deepseek.com/zh-cn/guides/thinking_mode/)回传历史 reasoning_content，保留明确的空串。通过第三方代理接入时，请按服务要求在预设中设置「回传思考内容」。单靠模型名称不会开启回传。
- **Gemini**　对应[一次请求多个函数](https://ai.google.dev/gemini-api/docs/function-calling#parallel_function_calling)的 generateContent 与流式接口。保存原生内容片段和思维签名，按原始调用顺序发送结果。服务端未给 ID 时，只在本地分配调用标识。相同工具名、不同轮次重复使用同一标识都按所属轮次查找。未主动请求可选的参数增量格式 partialArgs，收到这种格式会中止该批，不会执行残缺参数。
- **恢复**　重复 ID、畸形参数、未知工具或参数超限时，在执行首项前拒绝异常批次。调用中断、工具轮数用完、历史缺少结果等情况下，本机留存原记录。后续发送跳过无法还原的调用配对和相关原生调用元数据，保留可用正文，避免下一次发送再次请求执行。模型请求可同时声明多个动作，本地执行仍按序进行。

### 手机端对照

桌面端的 HttpRecordPreview.vue 将调用参数和工具返回分开。本地 RikkaHub 82ccadfc 的 ChatMessageCot.kt 与 ChatMessageTools.kt 将工具编排成可展开步骤，并区分审批、等待和拒绝。传统版把同轮的工具收在一条摘要里，长输出移入详情。审批和回答问题保留原有的专门页面。后续真机对照要记录从摘要找到第二个同名工具、处理一次拒绝、返回长聊天原位需要的点按次数和滚动距离。

## 默认连接与高级字段

[默认连接](../../app/build/outputs/roborazzi/connection.png) · [窄屏](../../app/build/outputs/roborazzi/connection-small.png) · [会话模型](../../app/build/outputs/roborazzi/connection-choices.png) · [搜索 201 个候选](../../app/build/outputs/roborazzi/model-search.png) · [高级字段](../../app/build/outputs/roborazzi/preset-advanced.png) · [大字号错误提示](../../app/build/outputs/roborazzi/preset-narrow.png)

1. 在「设置 → 默认连接」填写模型 ID、地址、协议和密钥。匿名服务需要明确选择「无需密钥」。测试使用当前草稿，只发送一条短请求，输出上限 32 token，不带聊天记录，不会保存草稿。请求可能产生费用，并记入用量。停止测试不会自动重试。截图中的回环地址仅用于测试。
2. 保存后，本机没有指定预设的会话使用默认连接。单聊沿用同角色最近仍有效的预设。群成员及助手各自指定的预设优先。带来源标记的导入会话须明确选择预设。会话模型面板支持按预设或模型名搜索、分次显示和回到默认连接。
3. 「高级连接」可以添加普通请求头。OpenAI 兼容 Chat 可选择 max_tokens 或 max_completion_tokens。模型输出长度数值仍在会话参数中设置。旧版平铺与嵌套 llm 设置均可读取，其他偏好保留。特殊认证及受保护请求头不直接覆盖。
4. 原密钥保存在本机加密存储中。更换地址或协议时，需要重新输入或明确移除原密钥。修改期间若原配置有变更，旧草稿不能直接覆盖。解除关联会保留可能被其他预设共用的旧凭据，无法撤销服务商端的密钥。

## Fast、缓存用量和价格

[确认开启](../../app/build/outputs/roborazzi/session-fast.png) · [逐条统计](../../app/build/outputs/roborazzi/message-usage.png) · [价格规则](../../app/build/outputs/roborazzi/pricing-rules.png) · [编辑](../../app/build/outputs/roborazzi/pricing-edit.png) · [目录](../../app/build/outputs/roborazzi/pricing-catalog.png) · [安装预览](../../app/build/outputs/roborazzi/pricing-preview.png) · [试算](../../app/build/outputs/roborazzi/pricing-estimate.png)

- 在「会话模型」或「会话设置」里查看 Fast 可用性。开启前有费用确认。更换模型、新建会话时不沿用旧会话主动开启的 Fast。明确关闭和服务本身的默认规则仍可能生效。群聊中单独设置的成员保留自己的选择。
- 回复统计随所选候选更新，可分别显示缓存读取、写入和 Fast 状态。点开可看具体数量和服务档位。发出优先处理请求后，供应商未返回档位时显示「Fast 未确认」，返回普通档位时显示「Fast 未生效」。
- 在「用量 → 模型价格」添加规则、预览离线价格目录、试算费用。参考目录保留高精度单价，超出本地账本精度时会提示，不会直接舍入安装。按连接限定的规则需在更换凭据后复核。试算不发请求、不写入账本，修改价格不重算历史账单。实际费用以服务商为准。

## 构建和验证

- **安装包**　0.7.0-classic，versionCode 518508，最低 Android 8.0。debug 和 profile 均通过 APK v2 签名验证，与 classic-06 证书一致。启动入口为 com.simpletavern.app.ui.MainActivity。
- **profile**　15,597,566 字节，SHA-256 为 298678785e5439a838bf25ddf496eb9b60918ad216aec4f85517876d4ab5d22e。
- **全量回归**　unitTests、assembleDebug、assembleProfile 均通过。58 个测试类共 441 项，较上一版增加 78 项，失败、错误、跳过均为 0。之前工作区测试偶发的 SQLite 连接警告在本次全量测试报告中未出现。会话列表的草稿标记在短暂切换时共用订阅，应用核心关闭时统一结束查询。

- **批量调用**　ParallelToolCallsTest 8 项、ToolReasoningTest 2 项、ToolHistoryTest 7 项、会话级新增 6 项、ToolBubbleTest 5 项。覆盖流式片段交错、非流式、同名、混合 ID、签名、空串、异常批次、逐项拒绝、超限和取消后继续对话。分页测试检查多个回合复用相同标识时，展开旧记录仍能找到正确结果。
- **连接与费用**　以临时数据库、测试密钥库和本机模拟服务核对草稿测试、请求正文、旧配置、并发修改、切换模型、价格规则、档位、候选切换和缓存读写。使用合成数据，不连接真实供应商，不读取用户聊天记录。

- **世界书回归**　首次全量测试中，保存默认扫描深度 0 后列表仍显示旧值。现在保存成功即在返回书库时同步显示已提交的值，避免重新载入整份书单。回归覆盖拒绝 501、设为 0、重新打开、恢复为 2 和数据库读回。

## 待验范围

尚未连接真机，未实测真实计费、云端兼容性、中文输入法、读屏和长任务在后台被系统收回后的行为。需按[同机方案](../design/classic-mobile-benchmark.md)与 RikkaHub 比较首屏、滚动帧时间、内存及长输出展开时的手势表现。下一批优先做提示缓存控制与 Gemini 显式资源管理。
