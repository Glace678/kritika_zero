# KRITIKA 本地服务端

当前已切换为可构建的 `server-source/build/server.jar`，运行与构建说明见 [server-source/README.md](server-source/README.md)。在本目录使用 `start-server.cmd` / `stop-server.cmd`（或 `powershell -NoProfile -ExecutionPolicy Bypass -File server-source/manage-server.ps1 Status`）；客户端根目录的旧 `启动服务端.cmd` / `停止服务端.cmd` / `启动游戏.cmd` 已移除。日志位于 `server-source/logs/server.log`，数据库仍为 `data/jfzr.db`。原 `app/server.jar` 保留作对照。

当前客户端入口为 `JFZR.exe --config systemconfig.xml`。请注意二进制版本差异：
- `E:\疾风之刃\bin32\JFZR.exe`（47,505,920 B，SHA-256 `89c09408c06ae749`）与 `kritika_test\JFZR.exe.bak_orig` 一致，为**未打补丁原版**。
- `kritika_test\JFZR.exe`（47,510,016 B，SHA-256 `18a6aab2e41ee4b1`）为**已打补丁版**（含 15 处 `.text` 补丁及 RWX `.fast` 段）。
- `kritika_test\allmCommonDLL_NoOpt.dll`（889,344 B，SHA-256 `3cc3cc1e4edcbc5f`）亦含 11 处 `.text` 补丁及 RX `.fast` 段（原版备份 `.bak_orig` 为 `9efb402ebda4c2ed`）。回归验收应同时覆盖原版与补丁版客户端。

移植自 `E:\疾风之刃\bin32\ser` 的 JFZR 学习用服务端（同一 allm 引擎：WorldStatus → Gateway → Game 三段协议、opcode 按消息名哈希派生跨版本稳定）。服务端数据源与参考服务端相同：`E:\疾风之刃\Resource`（解包 XML）。

## 使用

1. 在本目录运行 `start-server.cmd` 开服（`stop-server.cmd` 平滑停服；其余辅助脚本包括 `import-sdb.cmd`、`rotate-logs.cmd`）。
2. 启动 `kritika_test\JFZR.exe --config systemconfig.xml`（或用 `JFZR.exe.bak_orig` 对照验收）。
   - `WorldList.xml` 已指向 `127.0.0.1:23333`。
   - 注意不要走 `KritikaPatcher.exe`（会尝试连接失效的官方 CDN）。
3. 鉴权要求：Phase A 已移除 loopback 无条件绕过与空密码自动建号；账号需已存在且通过加盐密码（`pbkdf2$` / `sha256$`）或启用启动器票据验证（`jfzr.launcher.enabled=true`）。仅本地测试可显式传 `-Djfzr.auth.allowTestAutoCreate=true`（默认严格为 `false`）。
4. 端口分配：WorldStatus=**23333**、Gateway=**23332**、Game=**23331**（避开 WinNAT 动态保留段），与参考服务端（39038/39036/39035）可同时运行互不冲突。
5. 排障看 `server-source/logs/server.log`；数据库在 `data/jfzr.db`（备份前须停服并确认 `.db-wal` 已 checkpoint）。

## 与参考服务端的差异

| 项 | 参考端（bin32\ser） | 本端（kritika_test\ser） |
| --- | --- | --- |
| WorldStatus/Gateway/Game 端口 | 39038 / 39036 / 39035 | 23333 / 23332 / 23331 |
| 启动方式 | JFZRServer.exe（自带 .NET 宿主） | start-server.cmd / manage-server.ps1 |
| 登录鉴权 | 启动器票据模式（`jfzr.launcher.enabled=true`） | 加盐密码验证或启动器票据；默认禁自动建号、禁 loopback 绕过 |
| 数据库 | bin32\ser\data\jfzr.db | 独立副本（初始状态为参考库整体拷贝，含其账号与角色，两服互不影响） |
| 资源根 | ../../Resource | ../../Resource（相同；服务端启动时需读其中的关卡规则 XML 与 FontConfig） |

不使用 JFZRServer.exe 宿主的原因：它会传 `-Djfzr.launcher.enabled=true`；若启用启动器模式需先签发一次性登录票据，否则需通过 Phase A 加盐密码鉴权登录（不再允许 loopback 绕过或空密码自动建号）。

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
  JFZR.exe / JFZR.exe.bak_orig / WorldList.xml / systemconfig.xml
  allmCommonDLL_NoOpt.dll / allmCommonDLL_NoOpt.dll.bak_orig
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
