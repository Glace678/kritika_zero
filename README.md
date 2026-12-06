# KRITIKA 本地服务端

当前已切换为可构建的 `server-source/build/server.jar`，运行与构建说明见 [server-source/README.md](server-source/README.md)。在客户端根目录双击 `启动服务端.cmd` / `停止服务端.cmd`；`启动游戏.cmd` 会先确认服务端就绪。日志现位于 `server-source/logs/server.log`，数据库仍为 `data/jfzr.db`。原 `app/server.jar` 保留作对照。

下文是切换前的历史说明，其中 `Kritika.exe`、旧世界列表和启动方式描述已过时；当前客户端入口是 `JFZR.exe --config systemconfig.xml`。

移植自 `E:\疾风之刃\bin32\ser` 的 JFZR 学习用服务端（同一 allm 引擎：WorldStatus → Gateway → Game 三段协议、opcode 按消息名哈希派生跨版本稳定）。服务端数据源与参考服务端相同：`E:\疾风之刃\Resource`（解包 XML）。

## 使用

1. 双击 `start-server.cmd` 开服（窗口保持开着；Ctrl+C 或直接关窗口即停服，也可用 `stop-server.cmd`）。
2. 启动 `kritika_test\Kritika.exe`。客户端配置无需改动：
   - `WorldList.xml` 的 World 2「China」已指向 `127.0.0.1:3333`，`PatchConfig.ini` 的 `[World] Current=2` 默认选它。
   - 注意走 `Kritika.exe` 直启；`KritikaPatcher.exe` 会尝试连官方 CDN（`kritika-cdn.qijisoft.com`）并失败。
3. 登录界面随意输入账号（首次登录自动建号，密码任意，服务端不校验）——本端未启用启动器票据模式（`jfzr.launcher.enabled=false`），走的是“旧服务端自动建号”逻辑。
4. 端口分配：WorldStatus=3333（客户端 WorldList 指定）、Gateway=3332、Game=3331，与参考服务端（39038/39036/39035）可同时运行互不冲突。
5. 排障看 `logs\server.log`（所有收发帧都有 opcode+hex 记录）；数据库在 `data\jfzr.db`。

## 与参考服务端的差异

| 项 | 参考端（bin32\ser） | 本端（kritika_test\ser） |
| --- | --- | --- |
| WorldStatus/Gateway/Game 端口 | 39038 / 39036 / 39035 | 3333 / 3332 / 3331 |
| 启动方式 | JFZRServer.exe（自带 .NET 宿主） | start-server.cmd（直接调 java，见下） |
| 启动器票据模式 | 开启（须走 JFZRLauncher 注册/登录） | 关闭（客户端原生 LogOn 直接收，任意账号自动建号） |
| 数据库 | bin32\ser\data\jfzr.db | 独立副本（初始状态为参考库整体拷贝，含其账号与角色，两服互不影响） |
| 资源根 | ../../Resource | ../../Resource（相同；服务端启动时需读其中的关卡规则 XML 与 FontConfig） |

不使用 JFZRServer.exe 宿主的原因：它会传 `-Djfzr.launcher.enabled=true`，网关会拒收无票据的原生登录；Kritika 客户端没有对应启动器，所以用 cmd 直启 java 并省掉该参数（省略即 false → 原生登录放行）。

## 重建/刷新数据

- `import-sdb.cmd`：从 `..\..\Resource` 重新导入 SDB 表（源文件有变化时；导入完成自动退出，不会监听端口）。
- 全新空库无法自举（`GameplayMigration` 在导入前就要读 `Quest` 表）；所以 `data\jfzr.db` 按参考库整体拷贝交付。若要彻底重置，从 `bin32\ser\data\jfzr.db` 重新拷贝即可。
- 两台服务端（bin32 与本目录）同用一个资源根但各自持有独立数据库副本，进度互不影响。

## 已知风险（首次用 Kritika.exe 实测时关注）

1. **客户端版本差**：本服务端按疾风之刃（tencent 1.5.93）客户端逆向；kritika_test 是 KRITIKA Zero（Steam/vfun，版本号 6771/2025-07）。opcode 名字哈希派生所以核心流程（登录/选角/进村）大概率兼容，但新版本消息可能缺失——服务端会记 `未实现 op=0x{} ` 或只记录，不致崩。
2. **GameGuard**：Kritika.exe 携带 nProtect（`GameGuard.des`），若它拦截本地连接或导致无法启动，需要另行处理（绕过/禁用）。
3. **登录/选角时序参数**：若客户端在登录批回放或角色列表阶段卡住，可调 `config.properties` 里的 `loginbatch.reply.indices` 与 `game.rolelist.from/to`（参考端对照实验得出的时序，见注释）。

## 目录

```text
kritika_test/
  Kritika.exe / WorldList.xml / PatchConfig.ini（客户端，无需改动）
  resource/            客户端自带打包资源（.db 格式，服务端不使用）
  ser/
    start-server.cmd    开服
    stop-server.cmd     停服
    import-sdb.cmd      重导入数据
    config.properties   端口/时序配置
    app/server.jar + app/lib/*.jar
    runtime/            自带 Java 运行时
    data/jfzr.db        SQLite（初始为参考库副本）
    logs/server.log
```
