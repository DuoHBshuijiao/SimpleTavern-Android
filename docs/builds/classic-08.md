# SimpleTavern Android 传统版 08

[下载测试包](../../build/SimpleTavern-classic-08-profile.apk) · [逐项进度](../design/classic-progress.md) · [下一批计划](../design/classic-roadmap.md) · [上一版的批量工具与连接](classic-07.md)

**覆盖安装前请备份。** 测试包沿用 com.simpletavern.app.debug。签名相同时会覆盖原来的 debug 或 profile 并沿用本地数据。若签名不同，请保留原安装及数据。本轮未安装到用户设备。

## 一轮调用多个工具

[收起摘要](../../app/build/outputs/roborazzi/tools-compact.png) · [展开同轮调用](../../app/build/outputs/roborazzi/tools-open.png) · [查看参数与结果](../../app/build/outputs/roborazzi/tool-details.png) · [深色大字](../../app/build/outputs/roborazzi/tools-dark.png)

沿用 07 的 DeepSeek 1214 兼容 Chat 和 Gemini 原生协议实现。模型可在一轮中请求多次调用。手机会按原顺序逐项审批和执行，同名调用各自匹配结果。点开气泡可见每项状态，单项详情里分别查看参数和返回值。长结果默认折叠。

本次把多工具回合加入缓存测试。百炼的消息标记不会改变工具结果顺序或泄漏思考内容。Gemini 截取历史时会保留本轮整组调用和返回，避免拆开。无法安全还原的工具回合不会作为有效缓存发送。

## M09　提示缓存

[预设设置](../../app/build/outputs/roborazzi/cache-gemini.png) · [窄屏深色大字](../../app/build/outputs/roborazzi/cache-narrow.png) · [会话策略](../../app/build/outputs/roborazzi/cache-overview.png) · [回复用量](../../app/build/outputs/roborazzi/message-usage.png)

在「默认连接」或「编辑预设」展开「提示缓存」，选择继承、自动、关闭、隐式、显式或尽力缓存。可用选项随协议、地址和模型变化。关闭会停止应用主动发送缓存控制参数，服务商仍可能自动复用相同的内容。保存后到「会话设置 → 提示缓存」核对实际使用的策略。是否命中看每条回复的缓存读写用量。

下表描述本版构造请求的行为。实际服务是否接受相应参数取决于连接、账号和模型。

| 接口 | 本版处理 |
|---|---|
| OpenAI 与 Azure | 根据模型与接口选择分组键和保留时间。按桌面规则，GPT-5.6 及以后模型的 Responses 可在系统内容标记 30 分钟断点。较旧模型和 Chat 走前缀复用。普通兼容网关不自动添加官方专属字段 |
| 百炼 Chat | 可对首条系统消息和末条用户消息的文本末块添加 5 分钟标记。读取服务报告的缓存写入量。没有适用文本时保持媒体内容原样 |
| Claude 与 Bedrock | 可按能力选择系统、工具和历史末尾断点。Claude 官方隐式模式使用顶层控制。Bedrock InvokeModel 按内容块写入，Converse 使用 cachePoint。Nova 不提供工具断点与 1 小时选项 |
| Gemini 原生接口 | 仅对支持的 Developer API、Vertex 地址提供显式资源操作。未指定策略时可手动选用。显式模式在发送时可自动创建或复用。其余模式不使用手选资源，已建资源仍按原有效期保留 |

## X16　管理 Gemini 显式缓存

[创建前预览](../../app/build/outputs/roborazzi/cache-create.png) · [缓存详情](../../app/build/outputs/roborazzi/cache-resource.png) · [云端列表](../../app/build/outputs/roborazzi/cache-cloud.png) · [单价试算](../../app/build/outputs/roborazzi/cache-prices.png) · [选择清理项](../../app/build/outputs/roborazzi/cache-cleanup.png) · [横屏大字](../../app/build/outputs/roborazzi/cache-landscape.png)

**发送前注意费用和隐私。** 显式缓存会向服务商发送前缀，写入和存储都可能收费。只希望查看现状时，打开「会话设置 → 提示缓存」即可。首页只读本机记录。打开该页或预览时不会自动列举账号资源，也不会联网刷新凭据或发现 MCP 工具。

1. **确认连接。** 群聊可切换发言成员。不同成员各自管理。进入「云端列表」后点「查询云端」才查询账号，每次最多 25 项。这里可能列出其他会话或模型的缓存，只能查看。离开时清除当前页面的列表，返回需再次点按查询。
2. **预览再创建。** 默认包含系统提示和工具定义。历史需主动加入，保留最后一条消息或完整工具组供本轮发送。检查字数、工具、消息、附件数量、估算 token 和时长，点「创建缓存」再确认。可填 1 到 604800 秒。预览后更改内容、身份或价格会使原确认失效。启用需要联网发现的 MCP 工具时，手工预览会提示限制。
3. **选择使用。** 本次运行中保留原始前缀的资源可以选用。发送时重新核对前缀，不匹配时会中止。取消选择保留云端资源。重启或换凭据后，需重新核对才能修改。重新核对只更新状态，不能找回已丢失的前缀。
4. **核对费用。** 「价格与试算」按本会话范围填写固定创建费、每百万 token 写入单价与每百万 token 每小时存储单价。空白代表未知，明确免费才填 0。详情中的存储费以操作时记录和价格为依据，区分已用与剩余时段。实际以服务商账单为准。
5. **续期与清理。** 改时长从当前时间重新计算，可能缩短有效期。清理页仅允许勾选当前连接下已核对、已过期、未选用且未在用的资源。确认后逐项删除，遇到冲突或停止时不再提交后续项。已发请求仍可能完成，结果未知时请先核对。没有自动重试删除。

## 构建与验证

- **安装包**　0.8.0-classic，versionCode 518531，最低 Android 8.0。debug 和 profile 均通过 APK v2 签名验证，与 classic-07 证书一致。启动入口为 com.simpletavern.app.ui.MainActivity。
- **profile**　15,741,706 字节，SHA-256 为 92014cae287c584ccd90929f1cda54894df26161459e9521efd3d95ac7446a89。
- **全量回归**　unitTests、assembleDebug、assembleProfile 均通过。65 个测试类共 494 项，较上一版增加 53 项，失败、错误、跳过均为 0。本次测试报告未发现 SQLite 连接未关闭警告。

- **协议和上下文**　使用本机回环服务、拦截响应、临时数据库和测试密钥库。验证请求正文、缓存读写、明确关闭、连接试用与正常生成的隔离、身份变更、覆盖价格、历史工具整组、单聊和群成员隔离。
- **资源生命周期**　验证手动和自动缓存、生成期间的使用保护、过期和重启、云端与本机分页、条件删除、任务恢复、过期 OAuth 凭据与 MCP 工具的离线行为。批量清理页在首个失败处停止。
- **手机布局**　使用 Android 35 的 Robolectric 和 Roborazzi 截图，覆盖 320 dp 窄屏、横屏、大字和深浅色。已检查创建与取消、选择与解绑、续期和删除确认、返回重查、清理中断和成员切换。

## 待验范围

本次未向真实供应商发送请求，账号可用性、最小缓存量、命中率、计费与实时额度须实测。未在真机验证软键盘、读屏、后台回收和长会话表现。将按[同机方案](../design/classic-mobile-benchmark.md)与 RikkaHub 比较帧时间、内存、长消息和工具操作。下一批优先打通联网开关、Gemini 搜索来源、搜索服务配置和额度。
