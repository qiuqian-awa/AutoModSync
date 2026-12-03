AutoModSync 3.2.1 — NeoForge 1.21.1 移植版

运行环境
- Minecraft 1.21.1
- NeoForge 21.1.268（本分支编译与验证的版本；依赖范围为 21.1.268 <= 版本 < 21.2）
- Java 21
- 客户端与专用服务器均安装本分支构建的 AutoModSync。
- 此分支不能直接用于 Forge 1.20.1，也不负责迁移 Minecraft、加载器或 Java。

构建
Windows: .\gradlew.bat build
Linux/macOS: ./gradlew build
产物: build/libs/AutoModSync-1.21.1-3.2.1-neoforge.jar
开发运行: gradlew runClient / gradlew runServer（服务器 EULA 由使用者自行确认）。
构建使用 Gradle 9.2.1、ModDevGradle 2.0.149 和 Java 21。

基本使用
1. 把模组放进客户端与服务器的 mods 目录。
2. 在服务器 config/automodsync-common.toml 设置 serverPort（默认8899）和客户端可访问的 syncUrl。
3. 服务器启动时读取实际已加载的顶层 JAR 并生成版本。已有安装的内容变化会成为待管理员验证候选。
4. 使用正式整合包的管理员进入服务器；稳定连接后自动验证客户端与服务端的模组关系。
5. 客户端断连或模组不匹配页面右上角可以打开同步界面；首次连接前也可手动填写同步地址。
6. 按同步计划下载、校验并应用变更，完成后退出并重启游戏，再连接服务器确认快照。

服务端存储
- automodsync_server_storage/manifests/: 版本清单和验证状态。
- warehouse/sha1/<SHA-1>/: 按内容哈希保存的模组和自定义文件。
- warehouse/metadata/download_sources.json: 按 SHA-1 配置下载源；支持 modrinthUrl / curseForgeUrl。
- custom_sync/mods/add/: 新增或替换客户端模组的 JAR。
- custom_sync/mods/delete/: 与要删除模组同名的标记文件。
- custom_sync/mods/ignore/: 文件名或文件内容填写忽略的 modId 或文件名片段。
- custom_sync/files/: 自定义文件和 rules.json。
- custom_sync/history.json: 自动生成的自定义变更历史。
服务器启动成功提交规则后会清空操作区，生效规则保存在版本清单中。
旧 forced_sync 目录仅首次迁移，后续请使用 custom_sync。详细规则示例会在服务器首次启动后自动生成。

下载与文件校验
服务器按 SHA-1 向 Modrinth 查询官方下载地址；也可手动维护 download_sources.json。
客户端先查自己的本地仓库。未命中时，默认先从服务器仓库下载，失败后再尝试清单中的 CurseForge 或 Modrinth 下载源。
在服务端 config/automodsync-common.toml 的 [general] 下设置 preferExternalDownloads = true，
可将外部下载源排到服务器仓库之前。默认值为 false。
当前实现使用 SHA-1 与文件大小校验；下载先暂存，应用前备份，失败时尝试回滚。
此分支未实现 CurseForge API 自动识别、SHA-256 校验或 official_sources.json。

NeoForge 移植说明
网络已改用 NeoForge 定向 CustomPacketPayload 与 StreamCodec；协议与旧 Forge 分支不互通。
JAR 元数据优先读取 META-INF/neoforge.mods.toml，兼容读取旧 META-INF/mods.toml。
NeoForge 1.21.1 不提供旧 Forge 的运行时 DisplayTest 扩展；自动侧别判定使用已有元数据、
保守要求及管理员成功进服验证。错误声明或没有侧别声明的服务端模组可以用 IGNORE 排除。
升级整合包前请保留存档与配置备份；已有的同步快照不是跨 Minecraft/加载器迁移工具。
