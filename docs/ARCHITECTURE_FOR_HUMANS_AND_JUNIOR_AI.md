# 服务端：先找到负责这项行为的代码

从仓库根操作。**启动或测性能**先看启动、静态表和关卡三行；**修业务**从具体用户操作开始，不要先改报文或改数值。

| 用户看到的行为 | 先看这里 | 要守住什么 |
|---|---|---|
| 启动、停服、三端口是否就绪 | [启动器](../start-server.cmd)、[启动次序](../server-source/src/main/java/org/jfzr/game/GameStartupData.java)、[正常停服](../stop-server.cmd) | 世界状态 23333、网关 23332、游戏 23331 都须由新 JVM 监听；监听成功不是登录成功。 |
| SQLite 首启、旧表迁移或二次开服 | [建表与索引](../server-source/src/main/java/org/jfzr/data/DatabaseSchema.java)、[玩法迁移](../server-source/src/main/java/org/jfzr/data/GameplayMigration.java) | 用隔离库。相同种子首次装新索引与同一已迁移库重启分开记时。 |
| 商店显示商品、任务目录显示金币/称号 | [公共目录 DAO](../server-source/src/main/java/org/jfzr/data/dao/P12ContentCatalogDao.java) → [实际 SQL](../server-source/src/main/java/org/jfzr/data/dao/ContentOfferQueries.java) | 保留内容表和原静态表的顺序；Quest 两列奖励独立，缺一列不能抹掉另一列。 |
| 拆堆、合并、整件移动、钱包变化 | [交易入口](../server-source/src/main/java/org/jfzr/economy/TradeModels.java) → [背包行与 UID](../server-source/src/main/java/org/jfzr/economy/TradeInventory.java) | 同一事务内守住总量、归属、整件 UID；落盘后重新打开核验。 |
| 接交任务、可选奖励 | [任务存储](../server-source/src/main/java/org/jfzr/data/dao/QuestRuntimeDao.java)、[普通选奖回归](../server-source/src/test/java/org/jfzr/data/dao/QuestSelectableRewardRegression.java) | 区分静态奖励定义与实际发奖；未提交的任务不得残留库存或金币变化。 |
| 副本入口、波次、道场怪物行动 | [完整关卡目录](../server-source/src/main/java/org/jfzr/world/stage/UniversalStageCatalog.java) → [房间波次视图](../server-source/src/main/java/org/jfzr/protocol/WaveSpawner.java)；[道场分档 AI](../server-source/src/main/java/org/jfzr/feature/dojo/TieredMonsterBrain.java) | 静态图可共享，房间随机与存活状态不共享；不要把道场探针当所有玩法主循环。 |
| 银行存取、个人/共享仓、冠名与染色 | [银行事务入口](../server-source/src/main/java/org/jfzr/economy/BankService.java) → [五个物品动作](../server-source/src/main/java/org/jfzr/economy/BankInventoryMoves.java) → [持久化扩展属性](../server-source/src/main/java/org/jfzr/economy/BankItemAttributes.java) | 八类属性跟随真实物品序列号；取出失败必须保留原仓位与全部属性。 |
| 创角名、外观表单和可读回执 | [角色事务入口](../server-source/src/main/java/org/jfzr/handler/CharacterLifecycle.java) → [创角输入规则](../server-source/src/main/java/org/jfzr/handler/CharacterCreationInput.java)；[自有 TCP 客户端](../server-source/tools/local_qa.py) | 正常凭据注册后选择自己的角色；数据库已有同名角色不等同于本次创角成功。 |
| 角色槽位、删除冷静期与恢复 | [角色 DAO](../server-source/src/main/java/org/jfzr/data/dao/CharacterDao.java) → [槽位与落盘](../server-source/src/main/java/org/jfzr/data/dao/CharacterCreationStore.java)、[软删与到期清理](../server-source/src/main/java/org/jfzr/data/dao/CharacterDeletion.java)、[恢复](../server-source/src/main/java/org/jfzr/data/dao/CharacterRestoration.java) | 截止时刻本身不能恢复；按 ID 和按名同一规则。已购槽位来自实际权益，不因数据库读错而冒充免费档。 |
| 师徒申请、解除、通关加分 | [对外入口](../server-source/src/main/java/org/jfzr/feature/P12FriendMentorService.java) → [请求分发](../server-source/src/main/java/org/jfzr/feature/MentorRequests.java)、[登记与申请](../server-source/src/main/java/org/jfzr/feature/MentorApplications.java)、[解除](../server-source/src/main/java/org/jfzr/feature/MentorBreaks.java)、[通关回执](../server-source/src/main/java/org/jfzr/feature/MentorPartyProgress.java) | 首次表结构成功提交后才复用。每名师徒每次通关的积分与回执同进同退；重复通知不能再发。 |
| 商店赎回 / 分解找回 | `MerchantRecoveryVault`、`SalvageVaultSnapshot` → `StockIdentity`；共同夹具 `GearRecoveryFixture` | 售出可能同时有一个合法商店窗口投影和一个保险箱快照。还原背包后，在同一事务移除快照，再校验背包唯一身份；失败须整笔回滚。 |
| 同库经济写入排队、取消 | [事务与提交后审计](../server-source/src/main/java/org/jfzr/economy/EconomyTransaction.java) → [单库写轮次](../server-source/src/main/java/org/jfzr/data/Database.java)；[中断回归](../server-source/src/test/java/org/jfzr/economy/EconomyWriterTurnRegression.java) | 准备好连接后才排队；只把 BEGIN 到 COMMIT/ROLLBACK 放在写轮次内。不改变外部进程的 SQLite 仲裁、事务持久化或提交后审计。 |
| 丢弃整堆后的附属状态、现金选项 | [库存业务入口](../server-source/src/main/java/org/jfzr/data/dao/InventoryActionDao.java) → [道具实例元数据](../server-source/src/main/java/org/jfzr/data/dao/InventoryItemMetadata.java) | 只有最后一件丢弃时清一次，和删主行共用事务。兼容缺表与旧低位序号；同一条 SQL 含目录与列信息两种元数据来源，绝非零扫描。 |

## 怎么验证

1. 在 Win11 的新 PowerShell 会话先运行 `. D:\AstraTools\env_init.ps1`。用 [JDK 21 构建入口](../server-source/build.py)：`python server-source/build.py --build-dir <独立构建目录>`。
2. 用上表对应的回归与真实静态库副本。需要运行时就走原有启动/停服脚本；改性能保留同机三组成对原始数值。不要修改第三方客户端。
3. 工具入口 [kritika_ctl.py](../tools/kritika_ctl.py)。[Phase 23 基线](PHASE23_BASELINE.json) 是分项证据，不是最终验收。Git 只推 `feat/p23-astra-ultimate-perf`，不动 main。

[展开完整职责索引](ARCHITECTURE_MAP.md) · [原五分钟手册与截至 CP017 的逐项故障/证据，完整保留](ENGINEERING_NOTES_THROUGH_P23_CP017.md)

### CP027：SQLite 队列取消与回执

SqliteWriteBatchEngine 管理队列和事务批次，SqliteBatchReaders 管查询租约，SqliteBatchRequest 决定单条命令是否已领取。排队时可以取消，数据库和提交回调都不动；保存点开始后，中断不等于撤销，调用方等待真实提交结果并恢复中断标记，不中断公共写入线程。

### CP028：原始 XML 的字节序与调用方边界

ResourceXmlText 只识别 BOM 和默认 UTF-8。图鉴保留原前缀/替换语义，战斗表严格解码；StageXml 先识别自己的 UTF-32 和带声明的无 BOM UTF-16，再调用共用 BOM 入口。字段与 DOM 解析仍归各业务模块。

### CP029：商城时段与真实奖励投递
背包发新物品前同一事务一次读出当时存在的托管表和序号列。旧背包单列能存完整 64 位 UID；高位非零的现存物品不挤占低 32 位发号空间。新事务重读结构，不缓存另一个存档的表。PetInventoryCosts 管金币和堆栈扣除，先按槽号再按行号；PetRosterInventory 保留随从所有权与活跃物品的查询次序。
远征先按原条件取本账号可用宠物，再从完整候选中选符合区域魅力的那只，不要提前只留第一只。旧背包序号只有低字；新背包才有高低字。满包给系统信时，同一来源同一正文重试必须沿用原附件的 UID，再逐字段核对；不能重复分配，也不能放松比较。
宠物详情和出战宠物共用 PetInstanceRows 的十四列映射。读取失败要保留原 SQLite 原因；旧库缺表时读操作不能顺手建表。两条索引与四张表由 PetLifecycleSchema 在调用者原本的写事务内补齐，回滚时也必须一起撤销。
个人活动排行用同一条 SQLite 查询取积分和名次。切勿改回先查角色、再统计前面的人：两个查询之间若有积分到账，第一名会被错误地排到自己后面。榜单顺序仍是积分降序、更新时间升序、角色号升序。
组队档案投影在 PartyMemberProfiles，入口资格在 PartyStageEntry。正式启动的一次持锁确认直接复用本次资格，但不可跨成员变动缓存。查看活动排行榜用 readExisting，不会仅为打开空页建新表；写入仍走原有事务。
GameCatalogStep 管理已有的三段启动批次：战斗规则、职业/怪物成长、玩家默认数据。每段共用一个连接、每步单独提交；副本进度仍在成长和玩家默认数据之间运行。不要把多步合成一个事务，也不要跳过原有单项公开入口。
P12 宠物单查与召唤页按同一持久化远征记录显示状态；详情、整页和重开库的同一只宠物不能报不同的状态。商城测试会话绑定本角色所属账号的登录名，不是角色显示名。实例仍按原规则隔离账号和角色。
师徒解约查已生效的关系时，两种既有协议都使用 L009MentorBreakGuardStore，先检查角色所属的关系编号，再找对手；各协议的同意、拒绝和冷却分开。DatabaseSchema.tableExists 只认同名实体表；玩家和账号设置的 CompressedOption 按原始压缩字节回传，普通文本规则不变。商城回归使用 DirectPurchaseMigration.apply 真实装载商品；钱包通知不是客户端协议字段。
GuildExpeditionService 保留旧公会接口与记录类型。GuildExpeditionRuns 管远征，GuildSiegePresence 管占城和出席，GuildBossStages / GuildBossProgress 管首领，GuildBattleSettlement 管一场战斗的一次结算。多人攻城同一事务只准备一次表，每个人仍单独核对所属公会。
固定 SOURCE_DATE_EPOCH 的构建由 server-source/build.py 原地读本轮生成的 .class，和私有资源树按实际归档名称合并；同名文件取新类，目录/文件冲突报错，旧 JAR 保持完整。无固定时间的 JDK jar 路径不变。
单只宠物的背包关系由 PetRosterInventory 检查。完全没有绑定或库存痕迹的旧存档照常显示；一旦有历史痕迹，须有本角色且未到期的有效库存。一次请求只读一次库存布局，下一次事务重新取。
关卡许可登记分两遍：先读全字节查是否变化；有变化时再用同一事务的六条 SQL 保存，从解析器实际读过的字节独立核对指纹。单个文档只用自己的 reader。当前文件失败时，前面文件不会先提交。
组队小游戏从 PartyMiniGameService 的原公开入口进入。按工作找 Lobby（匹配/准备）、Board（行棋/圈速）、Roster（离队/顺序）、Packets（应答/广播）或 Timeouts（正常定时器）。落在奖励格只记待结物，结算写包后才同步槽位；重播结算不能重复发奖。
领域测试在 SqliteFixture 按用途选单语句、无记录取零或同连接逐句执行。后者不是事务：前一条已提交时下一条错误必须抛出，后面的语句不能运行。业务断言与原先失败的两套测试未替换。
奖励经验集中在 RewardExperience，分级/城镇、狩猎、塔首通传各自原事件键和来源。完整库写原经验账本；旧库在同一连接按真实等级曲线逐级扣经验。列名每笔仅选一次，不跨事务缓存、不改150条原始曲线或当前75级上限。
在线小游戏队员结算时收当前钱包快照，即使奖励为零；它只同步余额，不发钱。团本邀请在同一事务复查入队门槛；业务层留具体拒绝原因，原有 0x1BC4 回包仍只写协议中已有的字段。团灭即撤销进行中投票，再开团也清理历史残留。
启动用 start-server.cmd 与 stop-server.cmd 测真实三端口，分别记从命令和 JVM 到三个端口可连的时长。三对均从同一静态底库出发，六套独立数据库各自先冷启再热启；30–40 秒空载不是十会话五分钟内存。
消耗品与道具包安装：先查静态库存在哪些定义，完整文件仍按原编码顺序扫描到末尾；缺定义的文件保留完整 DOM 和原序列化，交给同一事务落库。每次导入独享一个可复用读取缓冲区，不跨次保留。
组队小游戏：PartyMiniGameService 接正常入房和回合；PartyMiniGameSettlement 在同一事务按原排名与历史限额落金币、道具和结算行；PartyMiniGameSchema 原地补齐旧存档列。重复结算只读已有排名。
宠物消耗口粮或材料后，槽同步只标记受影响的页与槽，获得数量是零，不是堆叠剩余量。整服启动用正常 cmd 同时记录 JVM 和批处理到三端口两种时钟。
登录配置只修真实 XML 属性；CDATA、注释与处理指令内容保持原样。副本战力、结算、NPC 生命和两项掉落导入复用一个连接，按原顺序分五次独立提交；中途失败不撤销先前的成功步骤。
比较消耗品导入候选时，必须分别核对完整静态物品、任务树与已写入的迁移回执，不按组件加速推算整服启动。
消耗品冷导入需分开核对已有定义和迁移回执：完整静态源库中已有 20,675 道具定义和 9,291 礼包定义，不等于已有启动完成标记。
公会远征战绩由 GuildExpeditionRecords 读取。本周、本公会的已结算场次才查贡献；同一关按玩家去重、每场耗时只算一次。在线服在同一读事务取概要与关卡，独立只读快照不发起写事务。功能回归夹具用明确的资源根目录，不把空临时目录当 Lua 目录。
公会钻石账本：GuildTreasuryLedger 统一收支，正入账先检查整数上限，再把精确的新数额写入同一事务；SQLite 实际类型不对、余额写入被忽略或被改写都不能发出成功凭据。流水和余额共同回滚，不改公会正常权限与价格。
团本战斗贡献：L008RaidContributionLedger 持有同一张表的增量与读取；RaidParticipationContributions 保留窄参与分数的名单和上限。窄接口读取已有宽分数会饱和，但后来的窄写入绝不冲掉老分数；走位存活由同一个生命状态入口判断。
竞技读侧按资料分开：PvpMatchViews 保留榜单与公共记录，PvpRoomCatalog 是大厅，PvpSpectatorViews 是旁观，PvpTournamentViews / Queries 是赛事展示和查询，PvpRoomWire 只管格式。邀请名单按在线顺序保留首个合法角色，按当季分批读取积分；未知角色为零，不写入玩家。
平行迷宫的两种路线只共享 SQLite 账本，不互换奖励公式。外层事务存在时，结算只用自己的保存点；外层取消后以持久收据判断是否已领，不信内存标记。绝对进度和封顶累加是两种操作。
购买权益只保留正式商店实际使用的四种入口：额度、偏好、交付回调、按时长购买。四者都传当前账号并在原事务内结算。跑碰撞契约用 Phase10GeometryContracts，可单跑 legacy、scene、layout 或无参全跑；原门禁仍分别出具三个回执。
查积分流水用 CashPointHistory：购买按实际领取时间、返还按入账时间，合并成同一条时间线后才按页截取。不要先截各自的前 200 条，否则老购买的新领取和后续页都会丢。限时活动、入侵货架、折扣券、购买日志和角色权益分别在同名业务类中。
商城预检从 CashPurchasePreview 进入，CashOfferAvailability 决定展示或拒绝原因，CashPreviewSession 管理同一事务内的两条商品目录查询。第二条准备失败或后续元数据不可用，已准备的查询也在回滚前关闭。
商品清单按数值 OID 查询。FeatureStorageLayout 给老库补齐字段以后再建非唯一索引；购买预检仅在同一事务内重复利用已经查过的目录，缺字段的历史库继续如实报错。

SaleSchedule 统一按周几、时段和跨午夜边界判断是否开售。RewardItemCatalog 读取原物品与分页映射，不把 PENDING 或缺失表当作可投放。签到轮盘在同一事务里发金币、入包、写签到日与流水；真实库存或物品不可用时不占用当天次数，修复后可重试。

### 团队副本：从玩家动作定位

建团/开战、申请审批、邀请、伤害进度、周锁和掉落分别看 RaidFormation、RaidApplications、RaidInvitations、RaidCombatProgress、RaidLootSettlement。RaidDirectory 读大厅，RaidPackets 只编解码，不替服务写库；全局招募不等于向某团发申请。

RaidTables 维护 9 张表和旧成员的 5 列。P12WaveStateDao.runRaidAtomic 只在提交后共享已核实的表版本。团队成员列表和单个成员共用 RaidRosterStore 的一次带索引查询；老库缺输出、战力或登出时间时照旧给零，普通查询不建表。

表查询按用途找：RaidEntryStore 查准入和周锁；RaidRosterStore 查名册/资料；RaidLeadershipStore 负责离队交接与重连；RaidApplicationStore 负责报名邀请；RaidStageStore 负责开团、重试、关卡与战利品；RaidVoteStore 持久化票数；RaidInstanceStore 保留目录和快照。指定团本 0 的报名与查询角色最近一份报名不是同一语义。普通报名仍使用调用方事务。

### 称号续期与 SQLite 夹具

TitleLifecycle 把到期秒数限制在可转有符号毫秒的范围，TitleSelection 写入真实元数据；RoleSnapshotProjector 单独负责 8002 和 0x23b5 的到期微秒投影。运行 LoopG09TitleSnapshotCombatPowerRegression 和 L149TitleSaturationAndCleanupTest，两边单位不要混用。普通 SQLite 回归可复用 SqliteFixture.executeSql；跨语句事务仍由该场景自己控制。

### PvP 房间存储怎么找

PvpSchemaStore 管建表和旧赛季迁移；加入与排座在 PvpRoomJoinStore，倒计时、分队和开局在 PvpRoundStore，换频道与配对在 PvpMatchmakingStore。观战、房间设置和席位控制在 PvpRoomControlStore；评分与赛季在 PvpSeasonStore，锦标赛在 PvpTournamentStore，攻城在 PvpSiegeStore。PvpMatchStore 保留跨模块返回类型、每日领奖、钱包和结算归房。调用方沿用原事务，别在子模块再打开写事务。

SQLite 测试夹具的 longOrZero、longOrMinusOne、intOrMinusOne、textOrNull、textOrEmpty 说的是“无记录”时的结果。返回的条目本身可能含 SQL NULL，不能将其当成无记录，也不能把真正的查询错误转换为零。

### 启动迁移中的延迟事务
世界/频道默认值、键位、会话数值、副本返程列、设置和角色数据依次使用 PlayerSetupStep。在同一连接上，每一步单独提交；若副本登记表缺失，前面三个步骤保留，后两个不会执行。单项迁移仍只执行自己的工作。
迁移步骤已取得连接时，用 MigrationTransaction.run 把原有 SQL 放在一次 JDBC 延迟事务内。成功只提交一次；失败保留原异常后回滚，回滚失败作为附带原因。不要用它替换需要 BEGIN IMMEDIATE 的业务写事务，也不要包住会提前提交或返回的旧迁移。

### 排行榜为什么保留一个入口
RankingPersistenceService 保留现有公开记录和入口。先按业务分发，再到计分、赛季、榜单查询、工会或领奖等对应实现。世界首领奖励只走正常领奖服务，不在排行榜里复制另一份发奖逻辑；活跃首领的 Hp 和 HpPercent 不等同，不能只为匹配旧测试而互换。

### NPC 目录初始化
三个目录的事务提交和错误归属必须独立。复用一次物理连接的候选在同机三组成对热启中只赢一组，未部署。正常启动仍分别初始化体力、掉落和目录。

### 新服团本和宠物远征名单
新库在功能事务中先装团本表才开放监听；查看空队伍名单应成功返回第一页，而不是由读取请求建表。宠物单查与整页登录名单共用 PetExpeditionBindings；有 state 的表只认 ACTIVE，保留三种历史角色列与零序列图鉴宠物。PetInstanceRows 统一十四个字段，旧表没有换形时按本次规则还原默认值，查询不补写。

### 宠物名单与真实背包
两份名单先在本次连接上读一次背包字段，再把“仍在本人有效格中，或确实没有绑定/实物的历史宠物”直接放进同一排序查询。PetRosterInventory 负责普通单序列、拆分高低位及旧行号三种形态；未迁完的表仍按单只路径处理，不能把真 SQL 错误当空名单。不要缓存跨库元数据或改动过期、数量和槽位规则。

### 宠物状态何时复制
PetInstance 的出生、成长、外形、天赋、状态百分比和召唤标记各有一个具名复制方法；业务只写改变的字段，保留同一实例的主人、序列和其余状态。两种孵化路径共用同一条 INSERT 和影响行数校验。服务内配置和商店桥接的扣费边界不同，不能把两处合并成重复收费；历史静态表可选、正常新库必需的差异也应保留。

### 旧背包首次启动即能按槽位查询
EquipmentMigration 在槽位字段齐全时安装四列索引；旧存档的 tab 要到 FeatureStorageLayout 才补上，因此后者从同一次列检查得到完整字段后也调用同一索引定义。不要提前虚构页签，也不应让玩家重启两遍才出现索引。LegacySaveMigrationMatrixTest 统一覆盖十代存档与两个独立背包夹具；L124LegacySchemaCompatMatrixTest 保留装备耐久缺列的独立契约。

### 消耗品来源与旧存档回归入口
当前保留原有生产解析器，不以孤立组件耗时替代同机整机数据。已有定义也不等于来源可不做完整校验。 有管理员覆盖且后半段损坏的 UTF-8 BOM / UTF-16LE XML 不能写下迁移完成标记。python server-source/test.py --suite legacy-saves --resource-root [资源根] 在隔离 SQLite 中跑装备耐久、十代存档、背包两次启动；默认 recovery 及其网络选项不变。

### 世界首领：展示窗口、奖励归属与血量单位
WorldBossWindows 管活动期，WorldBossStandings 管榜单，WorldBossDamageStore 管伤害与结算。没有待领奖励的访客看当前或下一期，不会把上一期已击倒的首领当成预告；有资格且仍可领取的上期奖励先行。下一期已开启时，旧奖励按原协议返回 7。所有领奖路线复用 WorldBossRewards 的档次、物品顺序与入包规则，段位和数值不变。0x7C2B 与 0x9ED3 均以万分比表示血量；满血是 10000，不发原始生命值。

### 强化材料：缺表和缺物品是两种结果
强化石、保护材料与符文在调用方当前事务内只查一次 ItemInfo 布局。缺整张表沿用原基础规则；有表但缺目标行不按名字补造。按行号读取时仍核对物品 ID；按 ID 则按 row_id 取首行。不同数据库、DDL 事务与回滚不共享缓存。

### 公会远征的周字段和排行
已有数据库的四个周字段必须各自检查，不能因为成员周期已存在就跳过公会周期；迁移不覆盖历史值或积分。个人名次和关卡前 20 由 GuildExpeditionRankRead 读取。先按远征计算用时，再按不同角色汇总贡献，避免把一场多人远征的时间重复相加。个人名次不截断；只有展示列表最多 20 项。

### Boss 与隐藏波次的发包入口
StageDynamicEventPushCodec 负责七种 Boss 消息和六种隐藏波次/召唤消息。0x7EAE 的 Buffer 只写一个目录定义的数组头，之后是连续原字节；不要把每个字节包装成对象。五种限时挑战消息仍由独立计时器路径处理。

### 晋级导师与天气快照
晋级导师由 Npc.ActionListId 查询，再按 PopInfo.NpcId 找出关卡的实际生成位置。promotion_defaults.sql 只补查询索引，不代替已有导师配置。权威八通道天气与 GM 四通道预览同属 L022ClampedAtmosphere；两个枚举调色板按原语义分别维护。

### 背包启动顺序与事务边界
GameplayMigration 用 InventoryStartupStep.applyAll 按技能、直购、扩容、宠物、装备顺序拿同一个连接。每一步单独提交；失败只回滚当步并中断之后的步骤。独立调用这五个迁移仍会自行打开和关闭连接。EquipmentClassDefaultsRegression.java 同时保留原来的两个测试主类入口。

### 公会占城榜与远征奖励
GuildExpeditionService 仍是对外入口。GuildSiegeBoard 用一次分区查询构建占领和历史列表，再处理投标；区名比较由原数据库执行。GuildExpeditionRewards 按贡献和角色顺序分配余数，乘法可能溢出时用 BigInteger 精确计算，不改变奖励总额。

### 静态 SQL 安装与任务拓扑
关卡执照导入保留完整文件摘要和逐表回读。AcceptReward 与 CompleteReward 只采纳第一个直接 LicensesToGive，奖励里其他业务字段不建对象，但仍完整读过并校验层级。
关卡任务与召唤物击杀用独立存档测试。先建立真实字段 Npc.ActionListId（可空 TEXT），再执行既有职业数据 SQL；不要为了让建索引通过而在生产侧跳过建表或放宽规则。同一条普通断言可直接使用 GameAssertions.require。
Database.executeStatements 只供自有脚本调用，沿用 SqlScript 对引号、注释和触发器的完整解析。P12 安装只在读入口统一换行，保持 Windows 上原有 SQLite 结构文本不变；业务表和事务仍由调用方管理。QuestCatalogInspector export-topology 只写新建的诊断库，来源摘要由调用方独立提供，不能当作任务可接取证明。

### SQL 分句与宠物外观落盘
SqlScript 只在识别语句前三个词或触发器内分句边界时生成大写关键字；SQL 原文、引号、注释和触发器正文都不改写。PetAndServantLifecycleService 决定物品、费用和进化条件，再把同一事务交给 PetAppearanceStore 更新外观、百分比或天赋；不要从库层另开连接，也不要把旧表的基础外观和投影表的缺省策略混为一谈。

### 任务原表和物理验收入口
拆解产出要区分原表里同名的配方声明与同一配方的多份材料，保留顺序和数量，并与原 XML 独立核验。
商店报价必须区分同物品、同价与同一条来源记录；本检查点的证据索引逐项标明实际采用与尚待验证的候选。
经济报价先在目标目录内写完临时文件，再以不覆盖方式公布最终名；编码或写盘出错时重试同一路径，不需要删半份报告。
普通业务回归共享 require 只替换完全相同的布尔断言。JDK 编译后逐类核对符号指令、跳转、常量和异常表；只允许约定的私有断言所有者改变，不能删例子压数字。
PvP 的结构版本只在写事务提交后缓存。活跃赛季是数据，不是表结构，即使结构版本未变也要检查；回滚不能留下新版本。
启动时任务资格索引只需要接取与完成条件。必须保留两者才能识别会拒绝接取的 NPC、承伤规则；奖励与完整规则可以在实际查询时读取。
PvpTournamentEntry 管公会资格和入场，PvpTournamentBracket 管轮次和结果，PvpTeamSettlement 管组队结算。改准入时，用正常公会成长触发器验证等级，不要直接改库填资格。
公会创建成功不等于攻城资格已满。先核对真实入会、行会等级和规则来源；同机多轮角色内存要分空载、十会话及独立诊断三栏记录。
报名、预赛晋级、决赛对阵和整队评分要分别对照；合法攻城主办人必须先取得真实公会成员身份，报错不能靠放宽成员校验变绿。
读取原版宠物商店时，应以当前连接真实目录和角色条件决定报价；数据库投影上的静态正例与认证 TCP 实际购入须分别记账，不能替代。
奇雷诺斯两套在用协议的排名区间相同，但档位 ID、等级、金币、称号和账本 JSON 不同；核对时必须保留两套实际回执，不能用其中一套覆盖另一套。
副本事件快照按怪物、队员生命和掉落分开保留不可变有序视图；每份视图仅在对应状态真正变化时失效，不复用可变集合。
PartySnapshotRead 在锁外读取角色资料，但仅对仍属于原队伍、原成员和原会话的对象应用结果。普通重建队伍时的旧资料绝不写进新队伍。
StockShopAccess 只从本会话可见的 NPC 解析正规商店，在事务内一次核对两张登记表。无法确读的点数或等级要求不按零办理。
原表 0 金币不等于领养免费。StockPetCatalog 解析当前角色与商店可用货单；PetShopCrests 从 SellItem 的原始子表读取实体代币及角色物品栏；PetInventoryCosts 在同一事务按 UID 扣栈，宠物新生和双分录全部同成同败。离线兼容目录由 OfflinePetOffers 负责，不供在线回退。
宠物离开库存后的远征保留状态使用 PetExpeditionBindings.bySerial，现役表只认 ACTIVE，没有 state 的旧表不臆造结束记录。乘骑写入、解除与读取归 ServantRideStore，沿用原事务与权限判断。
城镇木桩由 VillageTrainingDps 决定已验证战力，WaveCharacterState 在同一事务写当前值和峰值，提交后发布缓存；重置同理。SQLite 导出从 L120SqliteEvidenceExporter 进入，与内存导出复用 L120EvidenceBundleModels 和 L120EvidenceBundleCodec。
StageLobbyStateStore 保留公开入口与三种 record；按场景识别、业务选择、重挑战、怪物变身、乱入、训练木桩和表结构分别维护。变身在同一 SQLite 事务写场次形态与现役进度标志；提交后才修改存活怪的血量与形态，原任务击杀归属不变。
观战从城镇的 OP_WATCH_STAGE 进入；实名会话所有权与当前角色校验仍由原路由负责。StageWatchRooms 管持久化，StageWatchRoster 管成员；只有关房写入提交成功，才移除成员并通知对应观众。GameHandler 只在当前拥有连接断开时释放它自己的观战登记。
怪物主循环只在目标提供器边界处理单帧观察故障，必须记录错误并允许下一帧重获目标；不要清空怪物状态，也不要吞掉处理目标列表时的异常。回归同时看状态事件、AI 同步包和清场，不能只看帧数。
三维朝向由 Orient3 给出符号；p10_geometry_orient.py 用独立整数有理数基准核对 Java 和 C++，Phase10GeometryPredicates --self-test 跑穿透和方向的极值回归。SahBvh 的查询工作区可复用，但每个盒子的三轴时间区间要重新开始；单侧坐标溢出时只缩放该端点。
QuestXmlCorpus 对明文行都检查直接 Id/Category，只为真正启用的任务保留完整值树；同一串行导入使用一个 XML writer，每个成功定义仍保存原样片段。没有把任务可达当作玩家可接取。
Phase10FluidParity 无参数仍只写原始双精度水流二进制；加 --check-native 比较 Java 和 MinGW 的完整输出。L036PhysicsKernelBoundaryTest 的可选参数是 geometry-cases 可执行文件，提供它才额外比对双端几何及 CLI；原 BVH 原生编译和严格断言始终保留。
