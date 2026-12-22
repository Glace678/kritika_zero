# 从玩家操作找到服务端实现

| 从哪条路径看 | 第一站 | 真正改动的位置或边界 |
|---|---|---|
| 启动与网络连接 | `server-source/src/main/java/org/jfzr/ServerEntry.java` | `org/jfzr/handler/` 负责连接阶段；`org/jfzr/session/` 持有会话状态 |
| 游戏内上行、聊天与功能指令 | `org/jfzr/handler/GameHandler.java` | 先查既有分派，再进 `org/jfzr/feature/` 或 `org/jfzr/game/` 的具体服务 |
| 进副本、怪物血量、房间所有权 | `org/jfzr/protocol/StageCombatState.java` | `org/jfzr/combat/`、`org/jfzr/world/stage/`；不可破坏单房间串行修改与断线清理 |
| 任务登记与结算 | `org/jfzr/game/QuestSync.java` | `org/jfzr/data/dao/Quest*Dao.java` 保存状态；原版表决定条件 |
| 功能持久层 | `org/jfzr/feature/FeatureDb.java` | 变更 SQL 或持久格式前先核对旧数据读取与事务边界 |

表中的 `org/` 相对 `server-source/src/main/java/`。构建入口为 `python3 server-source/build.py --build-dir <外部输出目录>`。运行主类 `org.jfzr.ServerEntry`。可读性门禁为 `tools/readability_lint.py`；仓库对照与输出属于该入口，语法访问器在 `tools/readability_ast.py`，跨文件规则在 `tools/readability_phase18.py`。不能把“编译过”写成“玩家场景通过”。

## GameHandler 分派之后

`handler/GameHandler.java` 保留原来两种构造器、连接与身份交接检查、唯一冻结分派表、每会话批发送和退出回调。文件位于 `server-source/src/main/java/org/jfzr/`。

| 想改什么 | 到哪里找 |
|---|---|
| 原版编号与入口路由 | `handler/OpcodeCatalog.java`；领域注册器直接把实际业务方法放进同一张表 |
| 换线、角色创建或选择 | `SessionGatewayRouter`、`CharacterLifecycle`、`RoleSelection` |
| 入场与区块切换 | `StageLifecycleRouter`、`StageLoadRouter`、`StageSectorRouter` |
| 实际命中、击杀与结算 | `CombatActionRouter` |
| 主城、购物、位置与入村 | `TownServiceRouter` |
| 原版活动、任务和命令 | `FeatureCommandRouter` |
| 角色身份、装备、场景帧 | `RoleIdentityFrames`、`RoleEquipmentFrames`、`StagePresentationFrames` |

改协议前运行同包的 `ZenithDispatchRegression`。它穷举全部 65,536 编号 × 4 种模式，与独立冻结归属对照；这不能替代玩家行为或真机联调。

## 同一个房间，三个有状态对象

`protocol/StageCombatState.java` 保留原签名和同步边界。实时房间仍在归属的 Netty 事件循环写入，离线会话仍用原房间监视器；不可改成锁某个子对象。

- `StageMonsterRoster` 持有序号、已登记 NPC、待分类及死亡名单。`StageActorObservation` 解读原帧后填入这一份名册。
- `StageSectorProgress` 持有当前区块、进入代次、存活与分类数；`StageTowerSession` 单独保存爬塔会话。
- `StageCombatCoordinator` 管理移动、已受理技能和练习状态。`StageProjectileContact` 与 `StageTargetDamage` 区分命中判断与扣血。`StageCombatWire` 只负责原版字节布局。

## 商店、钱包与背包

`feature/FeatureDb.java` 只保留已有 DAO 调用约定和返回记录。买入找 `CashShopStore`；展示查 `CashCatalogQueries`（商品列只定义一次）。保存箱、堆叠与格位分别在 `InventoryStorageStore`、`CashStorageStacks`、`InventoryBagStore`；每日复活与长期奖励分属 `DailyReviveStore`、`ProgressionRewardStore`。即时事务由 `SqliteTx` 调用原 `WriteTxn` 获取写锁，不复制锁或编造额外事务层次。

**找任务逻辑：**现有调用入口是 `data/dao/QuestDao` 与 `QuestRuntimeDao`。改 NPC/关卡任务定义看 `QuestDefinitionStore`；改接取前置条件看 `QuestEligibilityRules`；改副本进度看 `QuestStageObjectives`；改角色状态/追踪/放弃看 `QuestProgressStore`；改交付事务看 `QuestRewardCommit` 与 `QuestRewardGrantor`。查规则与发奖不能绕过原来源和角色所有权。

**查怪物原版决策条件：**`feature/dojo/StockNpcDecisionBook` 读取由配对 CLI `codex-npcs` 构建的只读索引。按 NPC 和可选来源精确查，碰到重名拒绝猜测。原始动作引用、触发距离与打击帧是不同对象，详见 [原版 NPC 决策证据](PHASE18_STOCK_NPC_DECISIONS.md)。

**改独立道场怪物：**`feature/zenith/DojoAndQolService.openSparring` → `feature/dojo/SparringRoom`。等级/预测只在 `TieredMonsterBrain`，占槽在 `MonsterSpatialSlotter`，只取已完成闪避的历史在 `BossHabitEstimator`。见 [道场实测与边界](PHASE18_DOJO_SPARRING.md)。

**改终局和生活：**既有公开入口 → `Phase9HomesteadActivities`（钓鱼、种植、远征）或 `Phase9MarketActivities`（库存、采购、托管）；解码后的城镇操作 → `Phase9WireTown`。其余领域及对应文件见[终局领域图](PHASE18_ENDGAME_DOMAINS.md)。

**不要在召出或收回时拔除植物：**正常显示在 `PlantPresentation + PlantViewSession`；持久显式移除仍在 `Phase9HomesteadActivities.uproot`。原数值由 `StockGardenDisplayRules` 核 DBList 后读取。

- 独立道场提交 → `DojoReplayCapture` → `feature.replay.MatchReplayArchiveService`（单后台写入）；关键帧／解压互认、私有历史与观战见 [回放档案](PHASE18_REPLAY_ARCHIVE.md)。

- `ZenithPillarHub.openRegisteredBuildBook` → `guides.StockBuildCatalog`；`CommunityBuildGuideService` 管独立收藏，`BuildCoachService` 复用普通 PvE 伤害与冷却。[攻略路径与证据](PHASE18_BUILD_GUIDES.md)。

- 声音与手柄：读原 DBList 下五张明表，原始事件数值不改。实际几何音频 DSP 位于客户端自有单声源，非管理、登录或战斗分支。[原表和独立声场](PHASE18_ACOUSTIC_ROOM.md)。

### 自有几何、姿态与回滚

[带孔道具剖面](PHASE18_PROP_SECTIONS.md)：原生半边几何、体积惯量与本机展示。 [倒带与幽灵](PHASE18_TIMEBOX_AND_FOOT_IK.md)：独立 60 Hz Java 所有者、原生 DLR1 复算、专用 SQLite 录像及非战斗双足 IK。均不修改正式会话或游戏资产。


## Phase 20 快查

- 上行去向先看 `handler/GameHandler.java` 与各注册器；`protocol/*UplinkDefinitions.java` 只给诊断名和旧备注，不授予功能，更不替代处理器。
- 在 `data/dao/`，地图几何归 `StageGeometryDao`，出怪配置归 `StagePopulationDao`，具名等级可选表归 `StageBossRanks`。空表、缺表和真实 SQL 失败不可混同。
- 静态需求与前置证据：`python tools/p20_quest_catalog.py --db <只读库> --xml-root <Database> --private-report <新 JSON>`。缺失前置保留原条件，仅向操作员展示缺失链；要接回必须有同版本、登记并可达的定义。不因旧版本的同名行发奖、跳步或改变原 XML。道具定义存在不代表掉落、获得与交付成功。
- 八类运维的配对入口是 `python tools/kritika_ctl.py`；默认查找同级 `client/`，也可设 `KRITIKA_CLIENT_ROOT`。检查该仓来源和 Phase 20 分支后才执行。

### Phase 20：商城迁移与经济报价
- `feature/FeatureSchema` 管理迁移事务；`CatalogSeedStamp` 管理本地原件标记；`CashCatalogSeed` 和 `CashShopCategories` 在同一连接内生成商品和分类。出售数量不使缓存失效。
- `protocol/CashProductCodec` 读取结束日期优先、缺省时取开始日期。无时间的有效日期按当日 00:00 的既有游戏纪元单位编码，不拿永久有效哨兵替代日期。
- `tools/p20_economy_inputs.py --help` 是离线报价生成器。传入静止只读库、原件 Lua 目录、配套客户端 `formula-source-sha256.json`、原始任务/GeneralInfo XML 和 Lua 可执行文件。只写全新私有 JSON，不提交原数据。

### Phase 20：怪物表可选不等于普通怪可选

普通怪优先，具名条目只覆写自己声明的字段。游戏房间的生命与攻防走
`NpcCombatStatsResolver`，韧性走 `ToughnessCatalog`，掉落走
`GroundLootCatalog`，同房首领换阶段走 `StageBossRanks`。
`StaticSdbTables.contains` 只查当前 SQLite 连接中是否有表或视图，不跨库缓存。
缺少 `NamedNpc` 不得让普通怪消失，也不能给未知怪凭空生成掉落。
基础表损坏、既有具名条目的父项丢失等真实数据错误仍需报告。

复核入口在 `server-source/src/test/java/org/jfzr/`：
`combat/NpcOptionalAliasRegression`、`combat/NpcGaugeAliasRegression`、
`data/dao/NpcDropAliasRegression`、`data/dao/GroundOwnershipRegression` 与
`data/dao/StageBossRanksRegression`。夹具使用全新临时库，分别验证普通表、视图和无具名表。
地上物品读取保留角色、场次、扇区、未拾取状态和物件顺序；不用玩家存档测试。
