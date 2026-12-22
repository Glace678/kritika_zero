# 本地服务端源码与运行说明

本目录是从现有本地服务端恢复并修复的可构建工程。它包含 254 个 Java 源文件，构建生成 466 个类；构建时不引用原 `app/server.jar`，只引用 `app/lib` 中的第三方库。源码由反编译结果整理，部分变量名和泛型仍有待改善。原 JAR 保留作对照。

## 使用

在 `ser` 目录运行 `start-server.cmd` 开服、`stop-server.cmd` 平滑退出（客户端根目录旧的 `启动服务端.cmd` / `停止服务端.cmd` / `启动游戏.cmd` 已移除）。

- WorldStatus：127.0.0.1:23333
- Gateway：127.0.0.1:23332
- Game：127.0.0.1:23331
- 运行库：`ser/runtime`，运行不需要另外安装 Java。
- 数据库：继续使用 `ser/data/jfzr.db`，保留原角色和进度（备份前先停服并完成 `.db-wal` checkpoint）。
- 服务端日志：`ser/server-source/logs/server.log`，自动按 20 MB 分卷，保留七天，上限 200 MB。
- 状态：在 `ser` 运行 `powershell -NoProfile -ExecutionPolicy Bypass -File server-source/manage-server.ps1 Status`。

启动管理器通过每次运行生成的令牌确认本服身份；重复启动返回已有 PID，停服经本机控制接口退出，不按端口任意结束其他进程。控制接口仅监听回环地址。不要分享 `run/control.json`。

## 构建

需要 JDK 21 或更新版本与 Python 3。在本目录运行：

```powershell
python build.py
python test.py
```

构建结果为 `build/server.jar`。先停服再重新构建和启动。`JAVA_HOME` 或 PATH 中的 `javac` 用于构建，运行时使用项目自带 Java。源码资源在 `src/main/resources`，客户端游戏资源在工作区的 `Resource`，两者保持原相对目录关系。

## 验证范围

已用独立 SQLite 快照与 4331/4332/4333 端口验证真实 TCP：世界列表、Gateway/Game 握手、Sbox 加解密、分包、粘包、账号登录、频道切换、角色列表、角色选择的数据及背包容量消息、重连与非法帧断开。结果在 `test-run/smoke.json`。

```powershell
python tools/protocol_smoke.py --select-from-db test-run/data/jfzr.db --output test-run/smoke.json
```

此命令默认连接测试端口，要求测试服已启动；它会选角并更新该测试库的登录状态。不要随意对正在游玩的账号运行。`test-run/config.properties` 配套独立测试库，从该目录启动时 classpath 为 `../build/server.jar;../../app/lib/*`。

`test.py` 还验证了 Lua 引号/注释解析、19 个实际公式脚本、嵌套角色字段修改、Sbox 和握手向量，并对照原 JAR 的 18 个探针输出。其中 17 个探针正常结束且结果一致，TA 在原版和新版中均以同样异常退出；该一致性不等于覆盖所有游戏功能。

## 已知限制

网络和角色数据链路通过测试；客户端主 UI/HUD 缺失仍是独立未解决问题。不能把本服务端描述为已完成全部游戏玩法。现有任务、装备、战斗、掉落等模块已恢复构建，但尚未逐项完成真实客户端端到端验收。

本轮真实 JFZR 客户端已发出 WorldStatus、LogOn 与 RequestChannelList，服务端成功返回；客户端画面停在开场/UI 状态，未取得正常选角游玩结果。正式端口重启后另以 TCP 测试客户端通过 10 项检查，见 `test-run/deployed-smoke.json`。隔离库额外验证了选角消息序列，共 11 项。

`E:\疾风之刃\bin32\JFZR.exe`（47,505,920 B，SHA-256 `89c09408c06ae749`）与 `kritika_test\JFZR.exe.bak_orig` SHA-256 一致，为未打补丁原版；而 `kritika_test\JFZR.exe`（47,510,016 B，SHA-256 `18a6aab2e41ee4b1`）为打补丁版本（含 15 处 `.text` 补丁与 RWX `.fast` 段），且 `kritika_test\allmCommonDLL_NoOpt.dll`（889,344 B，SHA-256 `3cc3cc1e4edcbc5f`）亦含 11 处 `.text` 补丁与 RX `.fast` 段（原版 `.bak_orig` 为 `9efb402ebda4c2ed`）。客户端配置已将不存在的 `WorldList.ktest.xml` 修正为 `WorldList.xml`。网关自动六秒推进默认关闭，按客户端请求切换。验收需同时覆盖原版与补丁版客户端。

## 修复与回退

修复了反编译造成的泛型丢失、字符串变量作用域、嵌套字段赋值、Lua 字符串扫描不前进等问题，增加启动预检查、启动失败清理、日志轮转与平滑停止。原 `app/server.jar` 未覆盖。

部署前数据库与配置备份路径记录在 `build/deployment-backup.txt`。回退前先停服，再从该目录恢复 `start-server.cmd`、`stop-server.cmd`、`config.properties`，并按需恢复 `systemconfig.xml`。数据库备份只用于需要时的恢复，会丢失备份后新增进度，不应例行覆盖。
