# SimpleTavern Android 传统版 14

[下载测试包](../../build/SimpleTavern-classic-14-profile.apk) · [逐项进度](../design/classic-progress.md) · [开发路线](../design/classic-roadmap.md) · [上一版](classic-13.md)

**覆盖安装前请备份。** 包名为 com.simpletavern.app.debug。同签名的 debug 和 profile 测试版共用安装位置和本地数据。若签名不同，请保留原安装及数据。本轮未安装到个人设备，未使用私人凭据或向线上模型发送数据。

## 从会话进入知识图谱

单聊在角色卡中打开「启用状态更新」，群聊在「群聊成员与设置」中启用状态维护。回到「会话设置」或「会话状态」，点「知识图谱」一行查看数据。右侧开关可以单独启停，确认后对当前会话生效。

**启用状态维护后，知识图谱默认开启。** 图谱内容会按设置加入对话上下文。回复后可能自动调用模型维护图谱，产生额外费用。只想手工整理资料时，可以关闭图谱开关，保留本地查看和编辑功能，同时停用图谱注入和自动维护。状态维护已关闭但有图谱数据的会话，以及与角色来源不符的导入会话，提供只读查看。

## 试着记录一座灯塔

[实体列表](../../app/build/outputs/roborazzi/graph-list.png) · [窄屏搜索](../../app/build/outputs/roborazzi/graph-list-narrow.png) · [实体详情](../../app/build/outputs/roborazzi/graph-entity.png) · [编辑属性](../../app/build/outputs/roborazzi/graph-editor-entity.png) · [大字模式](../../app/build/outputs/roborazzi/graph-editor-large.png)

1. 从「实体」页点加号，创建人物「林岚」和地点「北岸灯塔」。也可以记录物品、势力和事件。同类实体名称需要唯一。属性可以逐条修改或删除。
2. 从「关系」页点加号，建立「林岚 → 驻守 → 北岸灯塔」。再用文字作为目标，记下「北岸灯塔 → 始建于 → 1912 年」。文字目标随备份恢复，无需另建一个年份实体。
3. 搜索名称、类型或属性，在关系页搜索两端名称、关系名称或文字目标。打开灯塔的详情，检查指向灯塔和从灯塔出发的关系。返回列表时保留查询和阅读位置。
4. 修改已有关系可直接替换原记录。编辑保留实体首次出现时间和关系建立时间。若维护任务已改写图谱，页面会保留草稿并提示重新核对，避免用旧数据覆盖新结果。旋转屏幕时保留编辑草稿，进程被系统终止后未保存的编辑可能丢失。

[选择目标](../../app/build/outputs/roborazzi/graph-editor-picker.png) · [编辑关系](../../app/build/outputs/roborazzi/graph-editor-relation.png) · [删除前核对](../../app/build/outputs/roborazzi/graph-editor-delete.png)

删除实体前会列出受影响的关系。确认后同时移除指向它和从它出发的关系，并保留实体删除标记。「图谱设置 → 清空图谱」需再次确认，会清除该会话全部实体、关系及删除标记，图谱版本递增。消息、状态表、情景记忆和图谱开关都会保留。保持开启时，后续维护仍可能重新生成数据。

## 查看关系方向

[手机视图](../../app/build/outputs/roborazzi/graph-map.png) · [宽屏并排](../../app/build/outputs/roborazzi/graph-map-wide.png) · [深色](../../app/build/outputs/roborazzi/graph-network-dark.png) · [竖屏](../../app/build/outputs/roborazzi/graph-network-tall.png) · [局部图](../../app/build/outputs/roborazzi/graph-network-local.png)

箭头从关系起点指向目标，虚线边框表示文字目标。拖动平移，双指缩放，或使用底部按钮。点实体后可以聚焦附近关系，也可以复位。手机在图下查看选中内容，宽屏将图和列表并排显示。

局部图一次最多绘制 25 个节点和 36 条连线，文字目标也占节点。同向关系可合并显示数量，拥挤时隐藏部分线上的文字。用列表查看和搜索完整数据，换一个实体聚焦即可切换局部范围。

## 核对模型将看到的内容

[图谱设置](../../app/build/outputs/roborazzi/graph-settings.png) · [预览上下文](../../app/build/outputs/roborazzi/graph-preview.png)

从齿轮进入「图谱设置」。可以明确开启、关闭或「恢复默认开启」。默认放在末条助手消息后，也可选系统提示词前、系统提示词后、按深度插入或指定角色的最新消息前。深度默认为 5，可填 0 至 10000。角色可以选助手、用户或系统。

保存前可点「预览上下文」。预览在本机使用实际消息组装流程，显示图谱内容、所在消息的位置和相邻角色，不发请求、不写设置。未找到指定目标时会提示未插入。组装过程保留同一轮工具调用与结果的顺序和完整性。

### 一轮调用多个工具时

[收起摘要](../../app/build/outputs/roborazzi/tools-compact.png) · [展开批次](../../app/build/outputs/roborazzi/tools-open.png) · [单项详情](../../app/build/outputs/roborazzi/tool-details.png) · [深色窄屏](../../app/build/outputs/roborazzi/tools-dark.png) · [协议和权限说明](classic-07.md)

DeepSeek 1214 和 Gemini 的一轮多项工具调用沿用紧凑摘要。点摘要按模型声明顺序查看各项，再点一项查看和复制参数或结果。工具仍逐项审批、执行。图谱按深度插入时会保护工具请求和成组结果，避免在调用与回执之间插入一条额外消息。

## 单独更新一次图谱

[发送前确认](../../app/build/outputs/roborazzi/graph-update-confirm.png) · [已完成](../../app/build/outputs/roborazzi/graph-update-done.png) · [窄屏任务](../../app/build/outputs/roborazzi/graph-update-narrow.png) · [已停止](../../app/build/outputs/roborazzi/graph-update-stopped.png)

1. 在「工作记录」核对状态模型和连接。保存图谱设置后，进入「图谱更新与任务」，点「更新图谱」。
2. 核对模型和范围后点「确认更新」。模型会收到最近 50 条消息窗口中已完成的正文、归属和当前有效图谱，排除已删除实体、原始思考、工具输出与私有元数据。手动任务只提供图谱工具，不改写状态表、情景记忆或消息，也不重建全部历史。
3. 当前任务和最近的独立图谱任务在此页展示。自动联动维护可在状态「工作记录」中查看。「停止」需要确认，停止后不提交本次图谱草稿。已经发出的请求仍可能计费，重试会再次请求模型。

单个图谱上限为 2,000 个实体（含删除标记）、5,000 条关系，序列化后最多 1 MiB。每个实体可有 64 项属性。名称和关系名最长 200 个字符，属性值与文字目标最长 4,000 个字符，置信度范围为 0 至 1。更新提示超过 100,000 个字符时会提示超限，避免静默截断。

## 构建和验收

- **安装包**　0.14.0-classic，versionCode 518712，最低 Android 8.0。debug 和 profile 均通过 APK v2 签名验证，与 classic-13 证书一致。启动入口为 com.simpletavern.app.ui.MainActivity。
- **profile**　16,449,566 字节，SHA-256 为 05dceacc3ed83aa4f9ddffbd78c1e904b23fe1ab47c5e5a7b60fae36741cc193。
- **全量回归**　unitTests、assembleDebug、assembleProfile 均通过。102 个测试类共 766 项，较上一版增加 42 项，失败、错误、跳过均为 0。最终报告未发现 SQLite 连接未关闭警告。

- **数据和界面**　用 Room、Robolectric 和本机模拟模型服务检查编辑、冲突、文字目标恢复、预览、独立更新和停止。上图为 Roborazzi 渲染结果，重新清理构建目录后需运行相应测试生成。
- **批量工具**　回归覆盖 8 项协议检查、7 项本机模拟服务会话测试、5 项气泡和详情测试。另检查图谱消息与同轮多项工具结果的位置。
- **测试稳定性**　首次全量回归中，订阅预设测试在编辑页退出时提前匹配了「账号」标题和输入框。改为等待列表操作按钮和保存后的两项模型摘要。测试结束时还会等界面观察任务和 Room 事务退出，再关闭测试数据库。
- **长列表和大图**　从 500 条搜索结果的末行进入详情再返回，检查查询和滚动位置。使用 2,000 个实体、5,000 条关系检查索引和查询，另用 10,000 个合成节点检查局部布局的绘制范围。合成布局测试不涉及将超限数据写入会话。
- **仍需验证**　真机手势、软键盘、读屏、进程回收、连续滚动帧耗时和实际模型兼容性。与 RikkaHub 的速度比较还需在同一设备和相同数据下开展。
