# Phase 3 / Track 3：任务、通关结算与终局掉落

基线 `main@3f2a92796166dda5b103bc8a07f8c73a019f7ccb`。数据是三个 SHA-256 清单校验通过的私有离线包。本改动不含数据库、资源包、编译器/JAR 或原始日志，也不更改共享处理器、关卡自动推进开关或公共强化方法。

## 任务：原版图能走到哪里

- 从实际 `ClassInfo.DefaultQuest` 出发，按 Lv1→75 逐级做前置关系不动点，区分 AND / OR、排斥条件、原版职业与转职切换。以 CN XML 的 1,095 个 ID 对照导入器的有效定义（含跨日期版本的补表）：总共 2,067 条。过滤出 7 个原版基本系列、19 个有真实 `ChangeClass` 奖励的分支；不把没有晋升任务的模板槽计作一次转职。
- 每支可到 1,049–1,062 个图节点，其中 304–307 个主线节点、22 个 Lv75 主线节点。这里是**静态剧情前置可达**，不是 19 次 TCP 从 1 级打到 75 级，不假设活动道具、许可或特殊地图自动发放。主/支线图中没有未知 `StageIds`；全定义中的悬空前置引用为 `Ep02Stage01_001_SIDECHARACTER5_Uh`、`Rg05_Raid05_001`、`RgEx_St03_001`，审计逐项保留，不伪造 ID 或强制满足。
- 任务物品按生效的 `QuestItemDropInfos` 匹配角色已接取的任务、NPC、关卡与最低难度，先看当前背包和这一区域还可拾取的地面数量。原表 205 条规则，其中 204 条关联收集目标；不存在的 `Rg09_MandrakeBomb_A` 不补造。原版概率为 1 的匹配条目必掉；已足量不额外发放。拾取时物品与任务状态一起提交；仅打死怪但未拾取不能让复合收集任务变为可交。提交时归并本任务掉落收集品与已声明的 `ItemsToRemove`，同一数量不重复扣除；合法选奖、奖励、历史与收集品同一事务。无效选奖、重复提交均不改变资产。
- 角色/副本/任务范围内去重的阶段事件支持原版多杀组及通关受击上限；带具体 NPC 但没有能辨认攻击者的服务器证据时不授予成绩。保留原版纯对话、每日/每周/重复任务周期与选奖协议。接取/写入使用 `BEGIN IMMEDIATE` 并在异常时回滚；来回查询不提升为写锁。
- 实际 TCP 例：新建角色进入教程，合法交付职业选奖后在村庄接 `Ep01Stage03_009`；穿过 4 扇区，由 `GoblinKulten` 掉落 `Ep01Stage03_009_QuestItem_001`。包中为零时一直 ACCEPTED，拾取一次才变 COMPLETABLE；重复拾取仍是 1。空选奖被拒且材料保留；用原版重甲选项提交后材料归零、装备新增 1 件、奖励历史恰 1 条，重复提交不再新增。
- 两组明示的**难度专用测试夹具**只安装原版任务的初始未计数目标、等级和入场许可，不写击杀或奖励。对同一真实敌人的加密 TCP 击杀：`Ep02Stage01_004_Uh` 的 `Parliament_Gun` 在 NORMAL 计 0、CHALLENGE 计 1；`Ep03Stage01_006_Uh` 的 `HobGoblinMiner` 在 CHALLENGE 计 0、MASTER 计 1。服务层另对 NORMAL/CHALLENGE/MASTER/HELL 实际任务逐项断言低一档拒绝、达到门槛接受。

### 位置条件边界

2,067 条有效任务定义中没有可绑定到任务 ID 的 `LocationCondition`。数据库内的单人 `ENTER_LOCATION` 是 **7 条关卡扇区事件条件**，不是七个可交的任务。按真实 stage/sector、合法位置、中心和范围计算，7 个中心正例与对应远离区域负例均通过。原来只有记录用途的 `GameHandler.onLocationConditionAchieve(0xD67A)` 不在文件所有权内；也没有上行字段到任务目标的可验证绑定。本分支在真实连接上验证了无效位置报告不会发任务进度，**没有**声称 Windows 客户端原生位置消息已正向完成一个任务。

## 评分、原生收入与对账

`RunMetrics` 属于房间。保留已有无时间参数的评分接口；计分时读取真实权重，把服务端杀怪节奏、战斗时间、受击/死亡与难度送入评分。SSS/SS/S/A/B 是本地经济分档，SSS 仅向原版显示 SS。打开面板仍要求本房间 Boss 扇区已正式结束，和 Track 1 共用调用签名不存在中间楼层自领奖路径。没有在两个分支合并前冒充全塔集成测试。

- 卡位预抽只记录备选，不记账。领取时在一个 `BEGIN IMMEDIATE` 内落选中的物品/金币、`StageInfo.ClearExp/ClearGold`、`StageDifficultySettingInfo.StageClearBonus_ExpBonusRate/GoldBonusRate`、首通/单机补贴和领卡标记。先对 `base × (1+rate)` 作十进制向下取整，再只对经验应用已有启动倍率。血条或 UI 估算不当作收入来源。
- 原表 NORMAL/CHALLENGE/MASTER/HELL 经验相对调整：−49%、−30%、−15%、+2%；金币：0%、+20%、+50%、+100%。测试角色按 3×经验，实际 Ep01Stage01 / 02 / 03 基础值 240 / 800 / 1,200，本次账中原版经验分别 366 / 1,224 / 1,836。单机补贴另列，不与原版经验混为一项。
- `p3_stage_ledger` 四种资产：XP（含跨级累计量）、GOLD、CASH、BOUND。每种资产逐项断言 `before + stage_base + difficulty_delta + card_delta + solo_delta + cap_delta == after`； `p3_stage_posting` 同一角色、场次、资产有 PLAYER/WORLD 两笔反向分录和为零。唯一键和已领奖状态共同防重，失败时账户、背包、进度、明细一并回滚。实际三场产生 12 行明细，三次重发领奖后，玩家钱包、经验和明细均未再次变化。

## 终局与复验

详见 [单机平衡模型](../SINGLEPLAYER_BALANCE_DESIGN.md)。22 个 Ep04–06 关卡（7/9/6 个，含 0A–0D）对应 22 张原版图的 5 怪物级别 × 4 难度全部可解析。它们复用 5 个掉落规则，合计 100 份独立难度/品阶定义；解析随机与必掉分支，逐项核查 4,209 个装备部位、品质、指定物品与分类的权重条目，并记录各图合法套装的全部部位。原版指定物品引用 `TreasureBox_4` 在 ItemInfo 中没有直接行，报告保留这个未解析引用，不把它替换成虚构的箱子。关卡/等级/职业过滤、背包/装备去重来自服务端 Java；毕业曲线分母采用**合格的已选卡位**，不冒充所有副本的平均通关数。另用内存中的假想职业背包直接调用 Java 抽取器，确认未齐同套优先、无池不补造及高难度才可取得对应传说。这是生产代码实际抽取，不是线上爆率统计。

复验时使用不同的空目录，设置 `ECJ_JAR`、Java 25 `JFZR_PROBE_JAVA`、`JFZR_RESOURCE_ROOT`。和既有脚本一样，各项 TCP 测试显式传入 `--jar`、`--db`、`--resource-root`、`--work-dir`；`systems_and_balance_e2e.py` 还需 `--client-overlay`。新脚本也支持从环境读取 `JFZR_JAR/JFZR_TEST_DB/JFZR_RESOURCE_ROOT`；默认使用新临时目录，不传工作目录不会覆盖真实存档。

| 检查 | 验收依据 |
|---|---|
| `server-source/test.py --require-probes` | Java 25 原物与重建物 18/18 输出/约定退出状态相同 |
| `gameplay_e2e.py` / `concurrency_e2e.py` | 独立角色、加密原生 TCP；无服务错误及 SQLite 锁错误 |
| `systems_and_balance_e2e.py` | 客户端公式 17,781 向量、死亡/复活、原生消费及防重放 |
| `track3_balance_simulation_e2e.py` | 旧模型和真实玩法/商店回归维持有效 |
| `p3_quest_and_settlement_e2e.py` | 生成 `p3-quest-settlement.json`，含分职业图、逐图来源、模拟、真实物品/账本和难度夹具结果；`--audit-only` 不可代替 TCP 验收 |

不以“能解析”为 Windows 客户端视觉验收；未对 2,067 个任务逐条实机通关，不把缺失定义、特殊 NPC 的受击者身份或未证实的网络字段编造成已实现。

**最终同构建串行结果。** 上表所列六个命令均退出 0；18 个黄金探针全部 `equal: true`，其余五个 TCP 脚本均为 `zero_server_errors: true`。普通玩法回归从 Lv1 到 Lv5，记录正常命中 89 次、开门 4 次和结算 2 场；专项回归另有三场领奖/重放与上述两组难度夹具。原版掉落审计与实际 TCP 是同一专项命令的两个阶段。
