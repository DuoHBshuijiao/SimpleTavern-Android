# SimpleTavern Android 传统版 10

[下载测试包](../../build/SimpleTavern-classic-10-profile.apk) · [逐项进度](../design/classic-progress.md) · [开发路线](../design/classic-roadmap.md) · [上一版](classic-09.md)

**覆盖安装前请先备份。** 与之前的 debug 和 profile 共用 com.simpletavern.app.debug。相同签名可覆盖安装并沿用本地数据。签名不同时请保留旧安装与数据。本轮未安装到用户设备。

## G07　页面背景

[预览和调节](../../app/build/outputs/roborazzi/background-preview.png) · [全屏取景](../../app/build/outputs/roborazzi/background-focus.png) · [主页](../../app/build/outputs/roborazzi/background-library.png) · [对话](../../app/build/outputs/roborazzi/background-chat.png)

1. 打开设置，在「外观」中点「页面背景」。选择一张本地 JPEG、PNG 或 WebP。默认不透明度 30%，模糊 0 px。
2. 滑动、点击滑轨，或用左右按钮微调。不透明度范围为 0% 到 100%，模糊范围为 0 到 64 px。调节时预览保留在上方，横屏时保留在左边。「重置」同时恢复不透明度、模糊和位置。
3. 点预览右上角放大图标或「全屏调整位置」。图片等比铺满，拖动裁剪超出屏幕的方向。位置按可移动范围的比例保存。可随时「恢复居中」。点「完成」回到编辑页，点「保存」才生效。
4. 点「移除图片」并保存即可改回纯色。关闭未保存的修改时，可继续编辑或放弃。取消系统选图或导入失败会保留当前草稿。

| 想改变的范围 | 入口和结果 |
|---|---|
| 主页和默认会话 | 设置里的「页面背景」。全局图用于主页和所有「跟随全局」的对话 |
| 同一个角色的单聊 | 长按角色选「角色背景」，或在单聊的会话设置中进入。新建单聊沿用此选择 |
| 一个群聊 | 在会话设置中选「群聊背景」。群成员的单聊背景不受影响 |
| 单独保留纯色 | 选择「单独设置」，如有图片先移除，再保存。恢复「跟随全局」并保存可撤销这个例外 |

### 外观和设备

[320 dp 大字深色](../../app/build/outputs/roborazzi/background-small-dark.png) · [横屏操作](../../app/build/outputs/roborazzi/background-landscape.png) · [平板双栏](../../app/build/outputs/roborazzi/background-group-wide.png) · [两倍字号滑轨](../../app/build/outputs/roborazzi/background-controls-large-light.png)

「跟随背景亮度」为可选外观。以可见像素按透明度加权的平均相对亮度判断，达到 0.30 时采用浅色，低于阈值、无图或完全透明时采用深色。这是手机端的阈值。原有跟随系统、浅色、深色和主题色可继续使用。

对照桌面 DESIGN.md、SettingsDrawerGlobalAppearanceSection.vue 与 usePageBackground.ts，保持用户设定的图片亮度。主页列表使用半透明面板，聊天姓名、统计、空会话提示等小字各自衬底。没有额外的整页遮罩。参考本地 RikkaHub 的 AssistantBasicPage 与 BackgroundPositionDialog，将全局图、角色覆盖和裁剪位置分开处理。背景显示在主页与对话底层，编辑和管理页保留实色底。

### 文件与性能

- 图片放在应用的本机私有目录，不加入会话附件、卡片或模型请求，不随数据库导出和系统自动备份迁移。角色与群聊按类型、原始来源和本地 ID 分开。配置提交时检查原始记录，避免覆盖其他编辑窗口刚保存的内容。
- 文件上限 32 MiB，输入长边最多 32,768 像素，总像素最多 1.28 亿。按尺寸采样并校正方向，移除原始元数据，存储图最长边不超过 2560 像素，总像素不超过 320 万。带有额外视频数据的动态照片可能需要先另存为静态图。
- 复用已解码图片。模糊由后台任务计算，滑动时合并连续变化。模糊工作图不超过 80 万像素。按作用域和图片标识复用已显示的帧，避免输入或回复时重复解码。损坏或丢失时回到主题底色，可重新选图或移除。

## I05　只用头像

[选择角色](../../app/build/outputs/roborazzi/avatar-targets.png) · [确认替换](../../app/build/outputs/roborazzi/avatar-confirm.png) · [目标变更时重新选择](../../app/build/outputs/roborazzi/avatar-conflict-land.png)

从「设置」进入「导入角色卡」，选取带头像的 SillyTavern PNG。读完预览后选「只用头像」，选择已有角色，列表超过 6 个时可按名称查找，对照新旧头像，确认设置或替换。取消时原角色不变。普通 PNG 角色卡和 JSON 仍可按原流程整卡导入，JSON 没有独立取图入口。

- 仅使用预览时读入的 PNG。校验图片完整性、尺寸和像素量，缩小到最长边不超过 1536 像素，再编码为不带卡内文本的图片。
- 保存时再次检查目标。角色已改变或删除时要求重选。保留角色资料、会话、世界书和情景记忆，不创建新角色或附带的书，也不切换正在使用的会话。
- 历史消息或其他角色仍引用的旧头像继续保留。失去最后一处引用后，按附件清理规则处理。

## 构建与验证

- **安装包**　0.10.0-classic，versionCode 518579，最低 Android 8.0。debug 和 profile 均通过 APK v2 签名验证，与 classic-09 证书一致。启动入口为 com.simpletavern.app.ui.MainActivity。
- **profile**　15,954,746 字节，SHA-256 为 72b67f7f77646e103fe40dd4f51c913a55b09ec9ecc065ad6843a3c8cc3ff035。
- **全量回归**　unitTests、assembleDebug、assembleProfile 均通过。79 个测试类共 591 项，较上一版增加 42 项，失败、错误、跳过均为 0。本次测试报告未发现 SQLite 连接未关闭警告。

- **背景**　图片处理 12 项、存储 8 项、滑轨 5 项、页面和定位 6 项。包含独立角色、群聊、重开、替换、放弃、丢失恢复、异常和并发写入。Android 9 和 15 的本地模拟环境覆盖旋转和透明边缘，Android 8 仍待设备验证。
- **头像**　核心 6 项、页面 5 项，包含确认、取消、空列表、目标变更、卡片损坏、历史引用与整卡导入回归。
- **既有路径**　继续覆盖[多工具和气泡](classic-07.md)、[提示缓存](classic-08.md)、[联网和来源](classic-09.md)、群聊、分支、情景记忆和草稿。使用本地数据、模拟模型和合成测试图。未访问真实供应商。
- **待验**　真实相册与云端选图、系统栏对比度、进程被回收后返回、低内存设备、大库首屏与滚动帧时间。与 RikkaHub 的同机性能结论仍需实测。
