# 从玩家操作找到服务端实现

| 从哪条路径看 | 第一站 | 真正改动的位置或边界 |
|---|---|---|
| 启动与网络连接 | `server-source/src/main/java/org/jfzr/ServerEntry.java` | `org/jfzr/handler/` 负责连接阶段；`org/jfzr/session/` 持有会话状态 |
| 游戏内上行、聊天与功能指令 | `org/jfzr/handler/GameHandler.java` | 先查既有分派，再进 `org/jfzr/feature/` 或 `org/jfzr/game/` 的具体服务 |
| 进副本、怪物血量、房间所有权 | `org/jfzr/protocol/StageCombatState.java` | `org/jfzr/combat/`、`org/jfzr/world/stage/`；不可破坏单房间串行修改与断线清理 |
| 任务登记与结算 | `org/jfzr/game/QuestSync.java` | `org/jfzr/data/dao/Quest*Dao.java` 保存状态；原版表决定条件 |
| 功能持久层 | `org/jfzr/feature/FeatureDb.java` | 变更 SQL 或持久格式前先核对旧数据读取与事务边界 |

表中的 `org/` 相对 `server-source/src/main/java/`。构建入口为 `python3 server-source/build.py --build-dir <外部输出目录>`。运行主类 `org.jfzr.ServerEntry`。可读性门禁为 `tools/readability_lint.py`；仓库对照与输出属于该入口，语法访问器在 `tools/readability_ast.py`，跨文件规则在 `tools/readability_phase18.py`。不能把“编译过”写成“玩家场景通过”。
