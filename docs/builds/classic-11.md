# SimpleTavern Android 传统版 11

[下载测试包](../../build/SimpleTavern-classic-11-profile.apk) · [逐项进度](../design/classic-progress.md) · [开发路线](../design/classic-roadmap.md) · [上一版](classic-10.md)

**覆盖安装前请备份。** 本版沿用 com.simpletavern.app.debug 和上版测试签名。已有同签名的 debug 或 profile 安装会被覆盖并沿用本地数据。若签名不同，请保留旧安装与数据。本轮未在个人设备上安装，未向真实供应商登录或发送计费请求。

## M13　订阅登录

[选择账号类型](../../app/build/outputs/roborazzi/account-chooser.png) · [新建 ChatGPT 预设](../../app/build/outputs/roborazzi/account-new.png) · [会话模型列表](../../app/build/outputs/roborazzi/account-session.png)

1. 在「设置 → 模型预设」或聊天输入栏的模型面板中选择「订阅登录」，再选择服务。也可从「新建预设」的供应商目录进入。已有订阅预设可点右侧「账号」。
2. 名称可改，模型每行一个，首行是默认模型。可以先留空，登录后再填写。点右上角「保存」只保存配置，点「保存并登录」一类的按钮会先保存当前预设，再开始授权。原来编辑的其他连接仍保留草稿。
3. 浏览器登录会打开系统浏览器，授权后返回应用检查结果。使用设备码时，请核对账号，按需复制设备码，在授权页输入。点击「取消登录」会保留已经保存的预设。
4. 登录后可刷新授权、重新登录、退出或管理模型。可拉取列表的服务由用户主动请求，实际返回取决于账号权限。也可以手动填写模型 ID。保存后回到会话模型列表选择具体模型。
5. 「测试连接」会二次确认，明确点「发送测试」后才会发送一条模型请求，可能消耗额度。仅测试已保存的配置。复制预设需要在副本中单独授权。退出会保留本机配置和聊天，切换账号请先退出。

| 服务 | 手机授权流程 | 模型与请求 |
|---|---|---|
| ChatGPT | 浏览器登录，本机回调。自动回调没有完成时可手动提交本次返回的完整地址。未授予订阅使用权限时提示重新授权 | 使用 ChatGPT 订阅的 Responses 路径，支持主动拉取列表。独立于 API Key 和旧版 Codex |
| Grok | xAI 设备码。允许输入已注册的公开客户端 ID。内置选项属于兼容路径，账号权限和服务可用性待实测 | 使用 xAI 的 Responses 路径，支持手动填写或拉取模型 |
| GitHub Copilot | GitHub.com 设备码兼容路径。按授权结果使用个人、商业或企业服务地址 | 可拉取模型。协议可选自动、Chat、Responses 或 Claude Messages，具体可用模型按账号确定 |
| Codex（旧版） | 设备码或手动浏览器回调。浏览器提示无法访问 localhost 时，复制地址栏中的完整回调地址，回到本次授权页提交 | 使用旧版 Codex 的独立连接。模型需手填，授权不转为 ChatGPT 登录 |

[小屏大字号](../../app/build/outputs/roborazzi/account-narrow.png) · [深色用量提示](../../app/build/outputs/roborazzi/account-usage-dark.png) · [横屏退出确认](../../app/build/outputs/roborazzi/account-signout-land.png) · [Copilot 协议](../../app/build/outputs/roborazzi/account-copilot.png)

### 用量、隐私与恢复

- 桌面 backend/app/routes/oauth.py 与当前安卓核心均未提供可核实的订阅用量窗口或套餐。应用区分「未登录」与「暂不提供」，ChatGPT 和 Grok 可主动打开管理页。不会把本机 Token、账单或请求次数当作剩余额度。
- 账号页前台可见时自动检查用量的间隔至少 60 秒，支持主动刷新。若供应商将来提供可核实的数据，可展示分时用量窗口。查询失败会标明上次结果。测试中的示例额度来自离线数据。换号、退出及其他预设的迟到结果不会覆盖当前显示。
- 账号标识部分遮挡。授权等待页启用系统安全窗口，手动回调使用密码输入，提交时清空。只有主动点按才会复制设备码，剪贴板条目标记为敏感内容。请勿向他人发送设备码或回调地址。应用不会自动读取剪贴板。
- 授权页关闭、授权过期、预设变更和拒绝都有独立处理。切到后台会暂停界面的轮询，本机回调可由核心继续接收。返回前台后继续检查同一次授权。临时授权只保存在内存，应用进程结束后需要重新发起。关闭授权页不会撤销浏览器中已经完成的授权。
- 手机端实现参考 [RFC 8252 的原生应用浏览器授权](https://www.rfc-editor.org/rfc/rfc8252.html)、[RFC 8628 的设备授权流程](https://www.rfc-editor.org/rfc/rfc8628.html)和 [OpenAI 的 Sign in with ChatGPT 说明](https://developers.openai.com/siwc/token-sharing-open-source)。这些参考资料不能证明任何具体账号已获授权。

## R-14　切换连接时的历史消息

切到订阅连接后，提供商、预设、请求地址或登录发生变化时，会退回正文与可还原的工具历史。原有消息和本机思考记录保留。每次新授权分配随机标识，刷新时沿用。历史中只记录来源摘要。旧记录无法确认来源时保守处理。Copilot 的 Claude 签名块按同样的范围隔离。

ChatGPT 和旧 Codex 在传输层使用流式请求并关闭服务端存储。关闭界面流式输出时，在本机等待完成后再展示正文、思考和工具。ChatGPT 的本地函数调用带独立命名空间，托管搜索沿用其原始结构。Grok 保留普通 Responses 的 JSON 和流式路径。上述登录连接均使用授权适配器提供的请求头，避免带入旧预设的项目、组织等自定义头。

这部分回归覆盖[多工具与调用气泡](classic-07.md)、[缓存确认](classic-08.md)、[联网和来源](classic-09.md)等已有路径。

## 构建和验收

- **安装包**　0.11.0-classic，versionCode 518607，最低 Android 8.0。debug 和 profile 均通过 APK v2 签名验证，与 classic-10 证书一致。启动入口为 com.simpletavern.app.ui.MainActivity。
- **profile**　16,015,030 字节，SHA-256 为 858200413946ea0f2166aae5804b42494e3b5d380005d9ad6b3539a06ed83067。
- **全量回归**　unitTests、assembleDebug、assembleProfile 均通过。85 个测试类共 643 项，较上一版增加 52 项，失败、错误、跳过均为 0。本次测试报告未发现 SQLite 连接未关闭警告。

- **验证范围**　离线 HTTP 拦截器、测试签名材料、本机回环、临时数据库和模拟活动。测试覆盖授权中途取消、过期、拒绝和预设更改，退出时取消刷新，旧登录兼容，来源隔离、批量工具与签名，以及窄屏、横屏、草稿和切后台返回。
- **待验**　真实供应商权限与套餐、外部浏览器行为、系统回收、低内存和多窗口，真实设备上的流畅度与耗电。详见[账号与手机恢复对照](../design/classic-mobile-benchmark.md)。原安卓日常入口已齐，桌面端正文正则、状态、图谱、助手和语音仍需继续补齐。
