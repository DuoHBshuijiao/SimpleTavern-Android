# SimpleTavern Android 传统版 01

版本 `0.1.0-classic`，versionCode `518297`。产物 [SimpleTavern-classic-01-profile.apk](../../build/SimpleTavern-classic-01-profile.apk)，最低 Android 8.0。

[角色与会话](../../app/build/outputs/roborazzi/list.png) · [手机聊天](../../app/build/outputs/roborazzi/chat.png) · [宽屏双栏](../../app/build/outputs/roborazzi/wide.png) · [横屏大字号](../../app/build/outputs/roborazzi/landscape.png)

## 安装

profile 测试包使用现有开发版应用 ID `com.simpletavern.app.debug`。同签名时会覆盖牌桌测试版并继续使用原数据库，两版无法同时安装。安装前请先做原生备份。若签名不匹配，请保留已安装版本和数据，避免卸载。

## 主要变化

- 窄屏默认打开身份、角色与历史会话列表。点角色查看历史，点右侧更多按钮管理，或长按。宽屏并排显示列表和聊天。横屏低高度时，角色与历史记录一起滚动。
- 聊天使用左右气泡、头像、Markdown、可展开的思考和工具记录。点击或长按消息进入编辑、复制、重新生成、分叉、上下文起点和删除操作。多版本消息使用左右箭头切换。
- 输入区常驻，提供附件、复用附件、快捷消息、模型选择与发送。生成期间可停止。会话之间的草稿相互独立，保留到本次界面退出。无需开场白即可打开新会话。
- 全局设置沿用预设、身份、角色、世界书、提示词、备份与恢复等入口。会话标题和更多按钮打开会话设置。外观支持浅色、深色与跟随系统，字号和消息统计可单独调整。
- 启动图标来自桌面项目 `desktop/icons/icon.png`，操作图标来自桌面项目使用的 Lucide 0.562.0，许可见 `third_party/lucide/LICENSE`。

## 五分钟手测

1. 确认原有角色和历史会话可见。切换角色后打开旧会话，检查身份、头像、历史和消息版本。
2. 写一段草稿，返回列表，切换到其他会话，再回来核对草稿。展开思考，长按消息查看操作，返回时不做修改。
3. 打开设置切换主题、调整字号。新建角色，填写名称后关闭，确认出现放弃修改提示。
4. 用测试预设检查发消息、流式回复和停止。测试连接只在手动点击时执行。使用真实模型会产生请求费用。
5. 检查软键盘、手势返回和横竖屏切换，尤其是键盘弹出时的输入栏与底部按钮。

## 验证范围

本次运行 `unitTests :app:assembleProfile :app:assembleDebug` 成功，162 项测试通过，跳过 0 项。APK 签名验证通过，启动入口为 `com.simpletavern.app.ui.MainActivity`。

自动测试使用本地假模型和临时数据库。界面截图由 Robolectric 和 Roborazzi 在 Android 35 下生成，位于 `app/build/outputs/roborazzi`。覆盖 320 dp 小屏、393 dp 手机、740 × 320 dp 横屏大字号及 1024 dp 宽屏。未在真实设备上覆盖安装，未访问个人聊天记录或调用真实模型。群聊、语音等仍沿用此前 Android 端的范围。
