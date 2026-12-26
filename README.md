# SimpleTavern Android · 传统界面

本地工作树 `SimpleTavern-Android-Classic` 在 `classic-ui` 分支上，基于牌桌版 `9dc93ae`。原目录 `SimpleTavern-Android` 继续保留牌桌版和它的未提交修改。两个工作树共用 Git 对象，源码和构建目录分开。请保留原目录的 `.git`。

默认启动 `ui/MainActivity.kt`。窄屏先选择角色和会话，宽屏同时显示列表与聊天。默认使用桌面版雾玫瑰，提供全部七套主题色，支持深色、浅色及跟随系统。继续使用原生 Kotlin 核心和既有 Room 数据结构。

- [144 项功能进度](docs/design/classic-progress.md) · [开发路线图](docs/design/classic-roadmap.md) · [当前测试包与验收](docs/builds/classic-14.md) · [角色和会话状态](docs/builds/classic-13.md) · [正文正则](docs/builds/classic-12.md) · [订阅登录与账号](docs/builds/classic-11.md) · [页面背景和单卡头像](docs/builds/classic-10.md) · [联网、来源与额度](docs/builds/classic-09.md) · [缓存与云端资源](docs/builds/classic-08.md) · [批量工具和连接](docs/builds/classic-07.md) · [世界书和参数](docs/builds/classic-06.md) · [群聊和发言控制](docs/builds/classic-05.md) · [记忆压缩与分支](docs/builds/classic-04.md) · [草稿与附件](docs/builds/classic-03.md) · [情景记忆与阅读](docs/builds/classic-02.md) · [传统版初版](docs/builds/classic-01.md)
- [桌面端功能对照](docs/design/classic-desktop-audit.md) · [原安卓功能对照](docs/design/classic-feature-audit.md) · [RikkaHub 对照](docs/design/classic-mobile-benchmark.md)
- [产品范围](docs/PRODUCT.md) · [桌面端设计基准](../SimpleTavern-Desktop/docs/DESIGN.md)
- 原 `docs/design/scene-spec.md`、`dev-plan.md` 和历次 stage 构建记录仅用于回看牌桌版。

## 构建

使用 JDK 17 或 21、Android SDK 35 和 Build Tools 35。在 `local.properties` 设置 `sdk.dir`。已缓存依赖的本机可运行以下命令。

```powershell
.\gradlew.bat --offline -I ../.tools/mirrors.init.gradle.kts unitTests :app:assembleProfile
```

其他环境可省略本机镜像脚本和 `--offline`。产物为 `app/build/outputs/apk/profile/app-profile.apk`。profile 与原 debug/profile 的应用 ID 和签名相同，覆盖安装会沿用同一份本地数据。切换版本前请备份，勿卸载或清除数据。

## 文档

维护进度表时，在路线图对应批次的变更表使用原编号，多个编号用顿号分隔。对新增主要入口，在状态列末尾写「→ 入口」。用 `python tools/classic_progress.py` 更新逐项进度，加 `--check` 可只校验。初版核对表保留作对照。

- [当前状态与限制](docs/android/STATUS.md) · [验证记录](docs/android/VERIFICATION.md) · [验收清单](docs/android/ACCEPTANCE.md)
- [公开接口](docs/android/CORE_API.md) · [数据需求与映射](docs/android/DATA_MODEL.md) · [原生备份格式](docs/android/NATIVE_BACKUP_V1.md)
- [聊天与媒体](docs/android/CHAT.md) · [提供商与模型](docs/android/PROVIDERS.md) · [Gemini/Vertex 缓存](docs/android/GEMINI_CACHE.md)
- [助手与工具](docs/android/ASSISTANT.md) · [语音](docs/android/SPEECH.md) · [用量与搜索](docs/android/ACCOUNTING.md) · [沙箱](docs/android/SANDBOX.md)

`docs/specs/` 与知识图谱/分支需求为桌面行为参考；本地参考源码在同级 `SimpleTavern-Desktop`。第三方来源与许可说明保留在 `third_party/`。
