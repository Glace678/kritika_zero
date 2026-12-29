# 五分钟定位，十分钟改对一处

这份手册写给第一次接手本项目的人。先选一个能重放的操作，只改一个行为，保留失败前的证据。
两仓路径分别以服务端或客户端仓库根目录为起点。目录规划和现有实现有差异时，以实际文件和调用关系为准。

**开始前**：记录两仓的提交、未提交差异与启用的选项。准备新的测试目录，不在游戏目录、正式数据库或原始备份上运行写操作。
看日志先找第一条失败，不要先改阈值或清掉失败记录。上行指玩家请求，下行指服务器回应；UID 指某个物品实例的唯一标识。

## 从玩家的操作定位代码

例如，角色强化后攻击力没有变化。先对比“强化前、服务器提交后、重登后”的物品 UID、等级、装备位和面板值。
如果等级没变，先查第 6、7、10 行；如果等级已变但伤害没变，转第 4 行；如果只在重登后丢失，转第 1、6 行。
先写一个能复现差异的断言，再动对应的一层。这样可以避免一处错误被多层补丁掩盖。

下表的左列是**职责名称**，右列是**本版本的真实入口**。前缀省略服务端的
`server-source/src/main/java/org/jfzr/`，类名省略 `.java`。没有把逻辑分区说成全部物理迁移完毕。

| 领域（按需求编号） | 看哪里、如何改 | 最小验证与不能丢的行为 |
|---|---|---|
| 01 `gateway` | 用 `handler/GatewayHandler` 和 `handler/GameHandler.onPacket` 区分登录服与游戏服。新上行在 `buildRoutes` 选正确的会话、村庄或战斗前置条件，通过 `gateway/UnifiedOpcodeDispatcher` 绑定，不在入口重复消费。 | 先用 `ZenithDispatchRegression` 复查四种开关组合，再对照新建与重登快照；过期移交不得创建第二份角色。查表计时不等于完整响应。 |
| 02 `world.town` | 从 `game/TownTravelSync` 查落点，再沿 `net/aoi/VillagePositionStream`、`SpatialAoiGrid`、`TieredInterestGrid` 查观察者。先明确位置单位和有效村庄，再改兴趣半径。 | 运行 `PositionStreamTest`、`TieredGridTest`。同村两端实收，异村不得收到；跨边界、重登、离村逐个看列表。 |
| 03 `world.stage` | `handler/StageHandler` 管入口与生命周期；`world/stage/StageGraphReader` 读结构，`StageWaveRuntime` 推进，`StageWaveProtocol` 编解码，`StagePortals` 查门。先核对事件、扇区、目标，再处理条件。结算源缺失时先查 `data/StageSettlementMigration` 的启动拒绝，再用 `tools/zenith_settlement_source_audit.py` 查看只读证据。 | `tools/test_zenith_settlement_source_audit.py`、`StageWaveRegression`、`StageRoomIntegrationRegression`、`ZenithStageObserverCheck`；点亮过门、失败、掉线和二次进图。结构遍历成功不代表全部关卡可通。核对资源版本、重复规则与正常导入；不补空 XML、不跳过启动迁移。 |
| 04 `combat.engine` | 查 `combat/SkillCast` 的施法上下文、`HitFeedbackValidator` 的命中证据，再到 `DamageFormulaEngine`、`ZenithImpact`、`ToughnessEngine` 和 `game/PlayerStatusCalculator`。先约定时间与倍率单位，再改公式。 | `ZenithDamageLimits`、`P12CombatReportRegression`；对比白板与强化装备。核对实际扣血、耗蓝、拒绝分支和帧序，不把普通攻击当已归因技能。 |
| 05 `pvp.arena` | 从 `pvp/arena/DuelFrame` 追至 `DuelMotion`、`DuelTimeline`，结算前核对 `PracticeRating` 与 `PracticeSeason`；训练、匹配和赛季统计分别处理。 | `DuelReplay`、`RatingCheck`；比较按帧摘要，覆盖修正窗口两侧、重复帧和断开。离线回放不等于联网竞技。 |
| 06 `character.inventory` | `feature/InventoryActions` 分流，`data/dao/InventoryActionDao`、`InventoryDao` 与 `InventoryCapacityDao` 决定实例归属、槽位和容量，`protocol/InventoryBuilder` 生成视图。先检查同一物品是否只是换页。 | `ZenithIdentityRegression`；测满包、跨页、穿脱和重登。物品 UID 是实例标识，不等于模板 ID 或格号。失败不能留下空位、重复物品或多扣钱。 |
| 07 `economy.market` | 商店从 `game/TownShopSync` 下钻；回购与分解看 `economy/BuyBackService`、`DisassembleService`；回购恢复状态查 `data/dao/EquipmentDao`。双录由 `economy/zenith/UnifiedGameLedgerRepository` 处理，拍卖看 `AuctionEscrow`。用同一事务、同一 UID 和交易键核对转出与转入。 | `MerchantRepurchaseWireRegression` 对照预览、交付和重登后的耐久及有序状态。`ZenithLedgerRegression`、`ZenithLedgerProperties`、`ZenithShopNetworkProperties`；中途失败、重复确认、余额和 UID 对账。未走主账的路径不能靠补一行日志冒充已接入。 |
| 08 `social.community` | `social/community/FriendRequests` 解析请求，`CommunityIdentity` 判定对象，`FriendLedger` 维护关系；聊天另见 `economy/ChatSync`。先标清账号、角色、房间各自作用域。 | `ZenithSocialRegression`、`ZenithSocialLoopback`；依次检查双端好友状态、重发、拒绝与分属不同房间的消息隔离。 |
| 09 `progression` | 从 `world/quest/QuestXmlCorpus` 和 `QuestSdbRules` 读要求，`QuestNpcScope` 收窄目标，`data/dao/QuestRuntimeDao` 与 `QuestDao` 判进度，`game/QuestSync` 回放。变动前先找前置任务和奖励来源。 | `QuestNpcScopeRegression`、`QuestCompletionRegression`、`QuestGuideSessionRegression`；覆盖接取、错误 NPC、重登、领取两次。缺少触发语义不能推定任务已完成。 |
| 10 `balance.design` | `balance/SingleplayerBalanceProfile` 是配置入口；升级与掉落看 `SoloProgressionPolicy`、`SoloLootPolicy`，强化看 `balance/EnhanceService` 和 `economy/zenith/EnhancementPrd`。先改一处参数，再测关闭开关的原始结果。 | `BalanceVectors` 对照 Lua 与 Java；`server-source/tools/zenith_forge_loopback.py` 验证重登后的保底进度。报告逐次抽取和失败连长，不把仿真路径数写成网络样本数。 |
| 11 `fairplay.authority` | `fairplay/SessionObservations` 收集观测，`CombatConsistencyValidator`、`MovementConsistencyValidator`、`EconomyAndProtocolValidator` 判定各自不变量；`fairplay/telemetry/SequentialMonitor` 汇总。 | 只在隔离样本上运行 `FairPlayValidatorRegression`，保留正常延迟与乱序重放对照，不对真实账号施加操作。模拟零误差不等于线上零误判。 |
| 12 `admin.console` | 从 `admin/AdminControlPlane`、`AdminAuth` 看权限边界，`ConsoleData` 负责数据，`LiveGmOperator`、`SqliteWriteBatchEngine` 涉及受控写入。默认选择只读入口。 | `AdminControlPlaneRegression` 只用新建的隔离测试库；确认匿名拒绝、失败不落库、受控成功只有一次。不能拿真实玩家档验证管理功能。 |

### 操作如何到达玩家

```text
连接 → net/ConnectionHandler.dispatch
  ├─ 登录或选角 → handler/GatewayHandler
  └─ 游戏服 → handler/GameHandler.onPacket → GameBatch → 已冻结的路由表
      ├─ 内存状态：房间、施法、位置 → 约束核验 → 有效的观察者集合
      └─ 持久状态：检查角色和物品 → 同一事务改余额、实例与配对记录
         ├─ 完成提交 → 业务结果与客户端快照 → 客户端显示
         └─ 失败回滚 → 用相同身份重新读取，确认没有半次变更
```

这张图是排查顺序，不代表每条消息都要写库。先在相应处理器检查实际接入。
协议层负责字段顺序和消息边界，业务规则不应散落在编码函数中。新增处理器需要旧模式、成功、拒绝与重放四类对照。

## 客户端：先看输入与输出，再动算法

以下路径从客户端仓根开始。先执行 `python -B -m kritika_client_toolkit -h`，
再用 `python -B -m kritika_client_toolkit 子命令 -h` 确认当前参数。凡是写结果的步骤，都使用空的隔离目录。
命令入口是 `kritika_client_toolkit/cli.py`，它将参数交给显式注册的处理函数；并非所有工具都在此注册。

| 职责与现存入口 | 最小修改步骤 | 失败时先查 |
|---|---|---|
| 归档与地图：`tools/zenith_map_depot.py`、`tools/zenith_build_ground.py`、`tools/zenith_stage_ground.py` | 先确认目录索引、成员长度和摘要，再跑 `stage-ground` 的定位与碰撞查询。保留无法唯一匹配的地名作为拒绝样本。 | 场景能读、门不通时，从 `tools/zenith_portal_trace.py` 回查目标门、扇区编号和服务器许可。不能用最近邻猜落点。 |
| 预加载：`kritika_client_toolkit/fast_streaming/`、`tools/zenith_preload_ahead.py` | 用 `preload` 先估算块大小；看 `chd_catalog.py` 的键与 `chd_blocks.py` 的数据。做精确预算及少一字节对照。 | 少一字节须拒绝且无半份缓存。相同输入的块、索引和键应逐字节相同。缓存命中不是实机首帧。 |
| 本地化：`kritika_client_toolkit/localization_polisher/` | `localization-polish` 只输出新目录；`localization-flash` 读取现有字形；`localization-typography` 检查完整轮廓与实际宽度。改字后逐条对照文本和格式占位。 | 文本相同仍出方块，先看 `outlines.py` 和 `typefaces.py`；用 `symbols.py` 与 `test_symbols.py` 核查原文和字体双证，不把原生方符号当坏字。静态轮廓存在不是运行时指定字体已生效。 |
| 角色与预览：`zenith/mesh/`、`model_viewer_upgrade/` | 网格调整先查 `partition.py` 分簇、`oct.py` 法线、`dqs.py` 蒙皮、`face.py` 面部数据；检查绑定和极端姿态。 | 分簇后核对顶点、骨数、UV 与边界一致性。用 `zenith.html` 的相同镜头做参考；预览不能代替原客户端。 |
| 光学：`zenith/optics/`、`tools/zenith_optics_oracle.py` | 改共享 `optics_math.hlsl` 后验证 `rig_pixels.hlsl` 与 `gles_pixels.py` 的同源计算。关注零色差、退化切线和相机切换。 | GLES 3.0 要测独立顶点与片段链接，不能拿 3.1 计算路径代替。MSL 文本、DXIL 编译和在设备上渲染是三种证据。 |
| 物理、动作与特效：`engine_physics_next/`、`zenith/physics/`、`vfx_engine_next/` | 从 `physics` 选择实际入口，固定时间步与随机种子，再对照标量与向量路径；用 `tools/zenith_physics_tests/` 下的接触、水域、时间线与回放检查。 | 看 `zenith_bridge.def` 与结构尺寸；同批输入分别看水域、刚体、布料及全房间，不能拿单核计时当整帧。 |
| 镜头与提示：`native_runtime_bridge/camera_director/` | 视锥、碰撞与构图分别查 `lens_query.hpp`、`whisker_spring_arm.hpp`、`dual_focus_framing.hpp`。改 HUD 再核对 `caption_msdf.hlsl`。 | 用相同轨迹重放角落退让、锁定切换、字幕重叠；避免开始绘制后再推进游戏状态。 |
| 声音：`zenith/audio/`、`tools/zenith_audio.py` | `audio` 先核对声道、采样率及块长；检查 `callback.cpp`、`spatial.hpp`、`lagrange.hpp` 的延迟和声像。 | 先测静音、脉冲、移动声源及多次回调；静态输出无削顶并不证明实机无卡音。 |
| 桌面、手柄与触控：`cross_platform_runtimes/`、`tools/zenith_pad_command.py` | `fold` 校验目录映射，不直接修改游戏目录；`pad` 比较按压、释放、切页。Android 查看 `TouchController.java` 和 `DuelPad.java`。 | 先查坐标变换和页面焦点，再看指针取消、断开后释放。主机回放不是四系统真机验收。 |
| 启动和管理：`kritika_test/tools/KritikaLauncher.cs`、`gm_app/KritikaGM.cs` | C# 5、.NET 4.0、x86 编译，逐项检查 PE 头、导入和桥导出；管理写测试只能指向新建的测试库。 | 查配置来源和工作目录；检查 `tools/zenith_install_tests/` 下的安装与回滚脚本时用隔离副本。用 `tools/find_zenith_cn_settlement.py` 清点授权资源候选，运行 `tools/test_find_zenith_cn_settlement.py`，不改玩家目录。 |

### 两端同时改时

1. **先写对照表。** 一行一个真实输入，列明接口版本、字段宽度、单位、坐标系、无效值、更新时机。
2. **分开固定输入。** 服务端保留收到的业务值、结算前后和实际输出；客户端保留解码、呈现值及调用时刻。
3. **确认最早分歧。** 首个不同字段通常比最后的画面症状更有用。先查编解码与精度，再查数值或显示。
4. **做回退验证。** 用同一输入比较新旧开关、异常拒绝、重连及重放。只接受能从当前源码复现的记录。

### 从任务 NPC 查到实际目标

`QuestDao.npcForPopInfo(stage, sector, ordinal)` 是公开入口，`QuestObjectiveStore.PopLocation` 保存缓存的三个独立字段。不要把 ID 用冒号拼成一串：`Town:North / Gate` 和 `Town / North:Gate` 不是同一地点。查不到 NPC 不缓存，以便后续真实数据生效。

接任务由 `QuestObjectiveStore.accept` 负责同一 SQLite 事务。状态变更成功后才重建目标、登记提示；目标写入失败时，连同任务状态一起回滚。目标很多时复用一条预编译语句，仍逐行执行，不跳过触发器。`Phase18QuestDaoParity` 的两个独立位置用来复查这个边界。

### 静态库导入和商城预热，别把两种“通过”混为一谈

- **导入中途失败**：正常的 `--import-sdb` 必须单独运行，目标是不存在的新库。[ServerEntry](../server-source/src/main/java/org/jfzr/ServerEntry.java) 在目标同盘新建暂存目录；[SdbImporter](../server-source/src/main/java/org/jfzr/data/sdb/SdbImporter.java) 复用一次连接和 XML 工厂，但每份源 XML 单独提交。坏文件只回滚自己的写入，此后的文件不再处理。先看错误标出的源文件和暂存目录，不要当作正式库已经发布，也不要拿旧存档覆盖重试。
- **什么时候才有正式库**：本地化、关系重建和完整性校验都结束，且没有未并入的 WAL 时，入口才发布新文件。三个文件中间故障、空批次及重跑的持久化行为看 [ZenithSdbLifetimeCheck](../server-source/src/test/java/org/jfzr/data/sdb/ZenithSdbLifetimeCheck.java)。
- **商城跳过预热**：[CatalogSeedStamp](../server-source/src/main/java/org/jfzr/feature/CatalogSeedStamp.java) 比的是所选文件的相对名、字节数和修改时间，并核对 SQLite 里的目录版本及失效触发器。普通销量变化无需重建，静态价格变化需要；用 [VipLevelSeedProof](../server-source/src/test/java/org/jfzr/feature/VipLevelSeedProof.java) 复查。这个标记不是全量 XML 的正文哈希，更不能代替客户端 SBF4 逐字节回读。

## 修改前后按这个顺序重跑

先准备两个干净的测试副本。以下是 Linux 或其他兼容 Bash 终端的示例。每个变量都要设为绝对路径。
`SERVER` 与 `CLIENT` 指两仓副本，`OUTPUT` 指两仓以外的新建空目录，`RESOURCE` 指只读资源副本的 Resource 层。
`SPEC` 为收到的完整总纲原件。用受信的本地工具链，不要从日志中复制陌生的可执行命令。

```bash
set -euo pipefail
: "${SERVER:?}" "${CLIENT:?}" "${OUTPUT:?}" "${RESOURCE:?}"
(cd "$SERVER/server-source" && python3 -B test.py --build-dir "$OUTPUT/build" \
  --resource-root "$RESOURCE" --require-probes)
(cd "$CLIENT" && python3 -B -m kritika_client_toolkit -h)
for side in server client; do
  project="$SERVER"
  if [ "$side" = client ]; then
    project="$CLIENT"
  fi
  (cd "$project" && git diff --check && python3 -B tools/test_readability_lint.py)
  python3 -B "$project/tools/readability_lint.py" --root "$project" \
    --output "$OUTPUT/$side-lint.json"
done
```

- 服务端用 JDK 21；先保证有只读参考包、依赖和完整的脚本目录。黄金探针对比同一输入的**两端返回与内容**。
  同样拒绝非法样本也可能一致；不要把每次子调用的返回码都当作 0。
- 每仓先看 8 个单测是否都实际执行，再核对 13 项指标及逐文件清单。若历史引用不可用，
  用 `--reference` 明确给出对应仓库独立、未经修改的基线副本，不能把当前目录作为自己的基准。
- 上表的回归类名用于在项目内定位用例。把相应场景加入回归，不要假设运行基础套件就执行了所有扩展入口。
- 手写脚本只用 Python 3.11 或更新兼容版本，需项目规定的语法分析依赖。所有生成物放到仓外；
  编译完成后用新进程跑正例、拒绝、回退、重连四类测试，保存原始命令、时间、输入摘要、输出和返回码。

### 冷编、复查与交付是三件事

```bash
CHECK="$SERVER/tools/VERIFY_ZENITH_DELIVERY.py"
python3 -B "$CHECK" index --spec "${SPEC:?}"
python3 -B "$CHECK" rehearse --server "$SERVER" --client "$CLIENT" --work "$OUTPUT/cold"
python3 -B "$CHECK" review --server "$SERVER" --client "$CLIENT" --work "$OUTPUT/cold"
```

第一次演练前 `cold` 不能存在。演练需要 Linux 的 C++ 与 i686 交叉编译器、
支持 .NET 4.0 的 C# 工具、Java、着色器工具，以及两仓匹配的本地只读依赖。
演练先把指定源文件装入仅用于自测的压缩包，分离只读外部输入，再从空目录解开、逐项构建。
复查会重新比对源文件、二进制、参数和日志。两步均成功只说明该组输入可构建，**不证明**玩家设备可用。
只有完整的正式证据目录存在时，才运行：

```bash
python3 -B "$CHECK" audit --server "$SERVER" --client "$CLIENT" --work "${EVIDENCE:?}"
```

查看首个失败的锁、对应的实测和证据缺口。不能用演练目录代替正式证据；没有独立判定器的要求必须保持未通过。
记录性能时保留所有轮次、样本总数、中位数、尾部和范围，并注明设备、后端与测试入口。
每次实际替换前须在独立副本上确认清单、安装、完整回滚、重复回滚和故障回滚。禁止写入真实存档或覆盖原始资源。

### 排障速查表

| 现象 | 先核对 | 下一步 |
|---|---|---|
| 同一操作响应两次 | 会话、路由、交易键、重试次数 | 对比第二次请求前后的余额、UID 与流水。只修最早重复执行的那层。 |
| 过门后怪物消失 | 关卡、扇区、触发条件、门目标 | 从同一角色重进，检查触发与创建记录；没有正向链接时不要猜。 |
| 出现乱码或断字 | 源编码、替换占位、字体轮廓及字宽 | 比较原字节、解析值、映射值和实际呈现，按首次分歧排查。 |
| 编译通过，启动失败 | 目标架构、依赖路径、PE 导入与运行平台 | 在目标环境复现，保留启动日志。静态兼容结果不能替代启动。 |
| 单项计时正常，整帧超时 | 输入规模、争用、内存和各层计时口径 | 先在无其他负载的独立进程重复相同场景；保留每个慢样本。 |
| 回执不一致 | 两仓摘要、参考版本、构建与样本标识 | 新建隔离目录，从最近未变更的输入重跑；不要改旧回执。 |

### Windows 普通启动与可选类共享

优先使用项目的 `runtime\bin\java.exe`。只有安装目录没有自带 JVM 时，才会读取操作员明确设置的 `JAVA_HOME`；不会从不明目录查找 Java。
若使用兼容的 HotSpot JDK 21+，可在当前 PowerShell 设置 `$env:JFZR_FAST_START = '1'` 后像平常一样运行 `.\start-server.cmd`。也可以直接调用 `server-source\manage-server.ps1 Start -FastStart`。正常停止后 JVM 才会完成首次归档；下一次启动由 JVM 检查类路径与版本。归档只写到本安装的 `server-source/build/server-startup.jsa`，不随工程分发。
不启用时没有类归档开关。在同一 Windows 实例的 ZGC 测试中，该选项缩短了启动，但工作集没有下降；内存优先请沿用默认设置。撤销本次设置用 `Remove-Item Env:JFZR_FAST_START`。

### 符文强化与裂隙奖励：从回包查到钱包

- 强化：从 `org.jfzr.game.EnhanceSync` 追请求、回复及玩家看到的等级；`RuneEnhancement` 在同一连接结算费用、材料、结果和祝福。每笔应命中一行的写入交给 `EnhanceInventoryWrites.updateOne`；不要把“SQL 没抛错”当作钱或物品已经改变。普通未保护降级与保护失败的提示必须不同。
- 附魔：`EnchantService` 的使用/移除动作都在 `WriteTxn` 中完成。事务必须先于可变库存读取，不要在成功提交之前发包。
- 裂隙：`EndlessRiftSessionService` 将金币和该层的既有碎片权益回执一起提交。重复领取应回“已经领取”，不存在的回执不能充当重复。不要将权益行冒写成背包实体物品。
- 改动前后先在新建 SQLite 上跑既有 `PhaseDProgressionRegression`、`PhaseEWorldBossEndgameRegression`；检查普通成功、写入失败后重试和重复确认。它们不是原版客户端登录或全系统 TCP 验收。

### 静态游戏目录：确认实际写入再确认来源

- 战力、经验、NPC 和职业默认值都是静态游戏资料，不是玩家存档。导入器应在自己的事务内写入完整规则，再保存来源标记；标记存在却缺少整个规则表时必须从已核实原始资料恢复，不能以标记替代内容。
- `ClassActorStatusMigration` 将同一份原始 XML 字节用于解析和 SHA-256。热启动从已有来源标记一次查询尚未导入的职业文件；标记只在默认值确实可读后提交。已有同键的本地调整不覆盖。
- `StageLicenseRulesImporter` 先核对关卡、任务和通用 XML 的原始摘要，变更才调用 `StageLicenseDocument`。后者保持原难度、任务、默认规则三个批次的顺序：零更新只有在同键实际存在时才合法，新插入的字段必须与写入相同。整份来源失败则回滚，不能先写完成标记。
- `QuestCatalogMigration` 只补缺失的启用任务定义；新记录的目录、等级、树和来源应与原作者数据一致，已有自定义条目不重写。完成标记也必须在同一连接中读回验证。
- 回归用 `StageRuleSourceRace`、`RecoveryRegression` 的职业默认值入口及 `QuestCorpusRegression`。在新隔离库模拟 SQLite 忽略写、改写或规则表丢失，检查完整回滚及一次干净重试，再核原始静态源的字段值与摘要。不要在实际玩家库注入这些故障。以上属于普通自有生产模块验证，不代表原版游戏 TCP 全系统或热启动 <2.5 秒。

### 静态投影的单一输入和字典生命周期（CP223–CP226）

- `PlayerStatusCalculator` 的真实静态职业资料与装备状态计算不交织解析逻辑；按职业和状态项分阶段投影。CP223 原关卡目录 568/181/1037 项以及 32 职业、585 个静态元数据项和 256 个隔离装备面板完全相同；后者不是原版 32 职业实战。
- `StageCombatPowerCalculator` 依原三条数据库读取的建立顺序计算职业/等级战力，不将不同语义列强行合并。CP224 32×150 个完整输出保持逐字节相同；JOIN 及 tagged UNION 速度不满足选择标准，未发布。优先保持正常业务数值不变。
- `Locale` 的字典解析只在单份字典内共享相同的文本对象，索引键依原始顺序和全部文本内容，与其他字典无跨实例可变状态。CP225 真实中/英文分别 130660/264592 键、55366/110266 个不同文本；按实际进程字典组件净堆中位减少约 21.3%/23.6%，完整键/文本摘要一致；这不是服务端整机 RSS 或启动 <2.5 秒证据。更改共享对象生命周期时必须复用原冷、热、并发、缺源和自定义字典回归。
- `StageProgressMigration` 中新安装的 QuickService NPC 默认配置先按明确原始值和来源写入，再从同一连接读回；不存在定义、忽略写、改写值/来源均回滚；既有本地合法设置不覆盖。原 `GeneralInfo_CN.xml` 的 Yolana_QuickService 和四个私有 SQLite 故障用例已有实际证据。不要拿玩家库执行故障回归。
- CP223–226 每轮已通过正常 W03 12 项定向业务回归；不意味着完整18系统 TCP 或原版客户端通过。CP226 完整模式本节撰写时仍在独立冻结双仓运行，验收状态等正式完成回执。

### 装备等级静态系数投影

`EquipmentLevelFactors` 只由 `EquipmentMigration` 在其本次私有 SQLite 连接和事务中调用。暖启动核对来源 SHA 及覆盖索引上的有序键集合摘要；发现缺键或旧格式回执即从确切原始 XML 重新补洞，来源变更才替换旧原始数据。临时预期表保留合法已有调整，实际表用两侧复合主键索引精确核对全部值和键，成功才提交回执；无额外后台工作或原版数值变化。六种私有故障旧红新绿、12,200原始真实系数投影完全一致。已拒绝三个冷开销超过预设的候选；最终 R5 12个交错原生过程，冷组件中位 515.954→628.250ms、暖14.227→26.770ms（较最初正确候选61.620ms降低）。这是验证完整性引入的可量化小额暖开销，不代表整机启动 <2.5秒；原W03定向12/12通过。

### 正式启动验证的真实静态数据边界（CP226–CP229）

CP226 冻结双仓正常完整模式完成23项，22项退出0；只读4,653份源原始路径/字节/SHA运行前、实际消费及运行后完全一致，但仍存在W07/W09失败、G54超限，W10依用户明确要求未运行。CP228静态装备等级系数原始12,200行已按同事务完整核验。不可把这类组件测试解读成整机热启动达标。

已复核历史的CP127零玩家启动种子：ActionInfo、AddBuffInfo、Buff、CreateProjectileIds、CreateProjectileInfo、Projectile、SkillTooltipInfo、StatusDeltaInfo 八张静态表全空。既有普通启动观测可反映该明确隔离种子的启动，但不能证明含有实际可用战斗册的开服语义或优化收益。下轮真正运行新的正向静态投影时，仅投影上述八张明确原始静态表的列与行，保留零玩家种子，逐表完整源/目标摘要对齐，再由正常入口验证两份战斗册正向计数、关卡/任务预载先于三个监听及实测启动和工作集。当前这一正向冻结测试尚未完成，不签收任何新的启动改善。

### 启动基准必须包含有效原生静态战斗目录（CP230）

由已验证不含玩家的 CP127 私有种子投影八个实际原生静态表，逐行摘要与只读静态母本一致：126146 条 ActionInfo、5465 AddBuffInfo、4074 Buff、1095 CreateProjectileIds、538 CreateProjectileInfo、16421 Projectile、983 SkillTooltipInfo、1567 StatusDeltaInfo。普通 Windows 启动入口必须在三个实际本地监听就绪前完成真实目录、2067 任务规则与 587 关卡投影；当前实验为正样本 1/1 blessing、3/3 base launch，不等同原先空八表基准。

同一全静态私有库，两个独立暖身剔除后六次交错普通入口：基线有效 3/3，候选有效 3/3；中位秒数 82.23639470001217→49.18130500000552；稳态工作集 551247872→574402560 B，私有字节 163196928→163291136 B。候选按预设真实延时／私有内存门槛入选；这并非 <2.5s 已满足。所有八表全量摘要前后一致。

GameStartupData 利用现有启动任务作用域加载不可变祝福与原生技能目录；GameContext 在构造和阶段投影以前等待该任务，所有启动任务在发布监听前完成，未延期必需工作。既有双参数私有测试入口保留。

### 正静态战斗目录真实查询规划（CP231）

在已确认无实际玩家的同一 CP229 私有正样本只读库上，当前生产 SQL 使用 SQLite 3.45.1 实际 EXPLAIN QUERY PLAN：祝福候选 2115.330ms，原生投射候选 4597.946ms；前者依靠 SkillType 自动临时覆盖索引、已有 AddBuffInfo 父键索引，后者扫描完整 Projectile、临时 GROUP BY；三个变体 SQL 都扫描 Projectile 并临时排序。为下一轮热路径选择确定索引候选，不将 Python SQLite 组件单次耗时等同 Java 整机启动。

同一实际静态库八个独立 Windows JVM、两暖身剔除，三个原生投射规则全部字段摘要一致；组件中位 476.342→549.304ms，执行线程分配字节 43069624→42921016。普通 W03 与六真实私有原生表拒收及恢复为定向证据，候选按预设门槛未入选。非整机 <2.5 秒证据。

### 两个可自动命中的真实静态热点索引（CP232）

在已核验不含实际玩家的同一静态正样本副本上，SQLite 3.45.1 每组八交错、剔除两暖身；Projectile(SkillIds,Id,AttackPowerRate) 有明确非空谓词的部分覆盖索引，实际聚合候选11.623→1.128ms并去掉GROUP BY临时树；Skill(ActionListInfo_StartActionId) WHERE SkillType=ACTIVE 的部分索引祝福299.189→1.188ms。其他单项及联合方案更慢，避免多装无意义索引。现有 Database.applySchema 既有事务及真实表/列检查安装，仅静态数据、不读实际玩家记录。真实 JDK21 SQLite 五查询的完整结果摘要相同，全部自动命中，不强制提示；旧祝福453.293→新暖3.268ms，旧投射989.337→新暖1.408ms。首次建索引schema组件141.650ms，暖schema 69.841→69.835ms并保持schema_version。普通W03 12/12和现有大小写/缺列视图/原回滚启动用例验证。

同一初始私有DB字节的两隔离站真实三端口普通启动，剔除两暖身后各有效3/3，中位 9.124→8.644s、RSS 705122304→710471680 B、private 172015616→175116288 B；未达到预设7%相对整机性能选择及绝对<2.5s门槛。八张真实静态表前后逐行一致，1祝福/3投射、587关卡与2067任务在所有监听前完成。仅按已独立满足的真实 SQLite 索引/等价查询要求保留，不把整机目标记为通过。

### 五个现役普通玩法投影与显示边界的可读性重构（CP233）

MonsterLootSync 先以清晰无效高度条件落回原地面值；SkillResetSync 将已有实付消耗行汇总从遍历中独立出来，事务与槽位、石头规则不变；TownCombatPowerSync、StageMonsterRoster 的现有普通显示投影改为卫语句；GameMessageDelivery 拆开已有教程展示、诊断准备与已捕获经验的条件，不改变传输门禁或对外格式。固定同口径扫描这五类11→0（深度7、长函数1、长代码行3全部清零），均≤450行。实际JDK21 -Xlint:all -Werror编译，W03既有12/12；旧与新私有GroundDropFramesRegression、SkillRefundLedgerRegression四运行4/4。这里是自有组件与普通业务回归，并非原客户端全系统验收。

### 七个普通静态/业务投影的批量简化（CP234）

StageSpawnQueries 按原 SQL 和锁发布不可变首领名称集合，拆出首次加载；原生分类查询仍可重试，NamedNpc 可选，大小写、去重、未知值和已发布快照语义不变。SkillInstanceDao、SkillGrowthDao、QuestCollectionProgress、SoloSetLootCatalog 分离实际行遍历与 SQL 绑定，既有顺序、事务、选择公式不变；RoleLifecycleValues 消除无意义嵌套/raw类型而保持原13空页及VIP查询条件，CombatFloorEffects逐次读取位置和方向，未改字段顺序或效果。固定同口径这七类AST 9→0（深度7/长行2），JDK21 -Xlint:all -Werror原生产字节码精确覆盖，普通W03 12/12；另四既有私有用例每次旧/新各运行共8/8，首领快照已有回归增加明确源表缺失修复后重试、可选NamedNpc、大小写及快照不变五个控制。并非原版游戏或18系统TCP。

### 五个普通原始战斗/外观投影逻辑的批量清理（CP235）

StageCombatLoadout 在原有房间拥有者串行/离线原监视器里，分离原始公式加载、塔属性和独立团本属性调整；既有减伤、生命、韧性和初始化顺序不变。TowerBuffs 按楼层候选、原源表定义和效果解析分开；ToughnessCatalog 独立抽取原生默认状态, StageTowerSession 拆开长表达式，RoleWardrobeView 从原角色衣橱快照生成既有穿戴展示的分离方法。固定同口径五类AST6→0（长函数2、深度2、长行2），JDK21 -Xlint:all -Werror精确编译；W03 12/12；两个普通装备状态、既有真实原静态NPC/房间韧性3000与240向量，每组旧新各运行共6/6，向量逐字节一致，首次私有种子Npc实际0行导致旧既有测试夹具失败，保留原失败证明；另从母本只读明确投影3个实际所需Npc且90列源目标SHA相等的新零玩家私有种子，旧新均实际运行；所用阳性私有静态库无真实玩家、原私有静态母样本SHA不变。不是原版客户端实机或全18系统。

### 外观部位与肤色同事务真实补齐（CP236）

现役普通 RoleBusinessFrames.saveCustomizing 旧实现先提交部位再用第二连接写skin，正常合法请求的第二步失败会留下半套外观，忽略行和重写值也可能不拒绝。一次连接/事务写全部部位与skin，实际每次部位/skin写及源字段按原有值复验，正值/零值和原始次序、部位单独入口、角色身份及认证行为不变；真实异常回滚由原TransactionRollback。生产和一个既有回归固定AST1→0，JDK21 -Xlint:all -Werror，原W03 12/12、两普通装备状态旧新4/4。正常GameContext和RoleBusinessFrames原入口、两次独立全新同静态源SHA，原SQLite skin ABORT/IGNORE/重写、部位IGNORE/重写共五故障旧基线真实全部红，候选五组全部拒绝且整套外观保持，再次合法写入与部位独立更新正常，旧新最终合法值相同。仅自建一个合成测试账号和角色。两份已关闭合成私有DB持久D路径、逐字节SHA与源不变均有原始回执；C只释放自己新建并已完整持久化的副本。不是原版客户端或18系统实机。

### 旧普通商店测试与纯公式实证（CP237）

清理现有 Phase18StoreParity 夹具 6 项固定AST（挤行2、机器初字1、深度1、长行2）至0，保留现有默认普通商店事务入口且新增两种独立纯公式回归模式，不新增外部校验器。严格真实JDK21编译四个当前生产纯公式类、其余JAR成员完全一致；新版原商店测试普通缺货/余额不足/回滚/限额/成功 cash9、bound4、storage1、log1，实际 SoloEconomy 22,308卖价+3,900强化费+504概率与既有Lua/数字oracle 26,712行逐字节相同（强化费两种Lua7,800调用，含整数端点）；清理夹具之后重新严格编译并执行默认入口和全Solo表字节一致。拆解当前原版与安装纯函数基于同一只读静态投影21,375行，42,750报价全部与当前Lua和旧黄金摘要相同，72价格、1,700特殊费用也一致。仅限普通纯公式与隔离夹具，五处原版公式源库存SHA/额外文件差异不取消旧严格门禁，不是完整G24、365/730日CPI或原版硬件。生产公式数值未改。

### 普通角色技能、属性和教程数据读路径（CP238）

本次五个现役DAO固定同口径AST6→0（深度5、长行1），改为清晰的具名查询、早返回和实际泛型。ClassSkillDao 对有默认槽的角色一次预编译并有序检查手动更新记录，空槽表不做额外SQL；不改变默认槽、已有用户调整、Skill成长或事务语义。ClassSkillCatalog 保留转职列表原SQL过滤和顺序；ClassSkillSlots 区分清空与占位交换。角色属性的真实 ResultSet 流和教程标记同事务读取不变。严格JDK21 -Xlint:all -Werror，原W03 12/12；现有SkillGrowthGrantRegression默认入口旧新2/2，新增同一既有测试普通视图模式旧新2/2，手动槽保留/默认/交换/清空/再初始化、转职列表、独立角色普通属性更新、完成/未完成/缺失教程和重复报告/派生标记，最终合成四业务表投影完全相同。仅自建普通业务夹具，不是原版或18系统TCP全部通过。

### 普通装备强化完整持久回执（CP239）

现役EnhanceService过去保底旧表UPSERT未查实际写入，正常事务可报告成功却丢祝福，旧legacy金币/材料/等级只查行数，写后重写仍可能确认。保持原价格、随机概率、两种既有合法模式、原装备身份和保底上限；主祝福写必须一行且同连接真实新值，已有现代账本本身已核对库存/金币/等级，补其完整保底同连接精确回读；仅传统无现代账本路径加等价最终普通库存/金币/等级回执，避免重复核验。复用原TransactionRollback保留真正SQLite主故障，移除原业务深套. 三现役类固定AST1→0且严格JDK21全-Xlint:all -Werror；既有ForgeWalReopen新增普通自建业务模式，测试编译仅对既存宽泛AutoCloseable close排除try warning、其余仍Werror。真实现代6组+旧常规8组共14故障（祝福插入/更新忽略/重写、现代完整保底重写、传统金币/材料/等级重写、异常主动ROLLBACK）旧全红，新全拒且整状态不变、原主因保留、全部正常再次合法成功结算。原WAL入口从+0至+15真实旧新各51尝试/36失败，51真实持久检查行字节完全相同；原W03 12/12，合成普通业务，不是原版/18全TCP。

### 自有时间房的真实幽灵保存与资源生命周期修复（CP240）

现役PracticeGhostStore过去孤立INSERT未验生效，真实本机PracticeTimeConsole遇忽略插入或回写改坏DLR/投影/帧界/摘要仍回复已保存。现在现有WriteTxn即时事务内检查容量、一次存原样缓存、同连接逐字段BLOB及摘要原文核对提交，只在真实落盘后返回SHA，不修改原动作/帧/上限，普通ABORT/ROLLBACK仍保留原故障。控制台启动失败关闭时钟/库，关闭被中断时调用者仍收到原中断为因、恢复中断标记并真实关闭SQLite。两生产源AST3→0，真实全JDK21 -Xlint:all -Werror，W03 12/12；原真实CLI五故障旧全误报→新全部明确拒且无残行、正常再存独立摘要、播放、重复名拒绝，另两原负向旧新同样正确。私有真实JVM中断启动旧留1线程→新0，中断关闭旧库仍开/中断丢失→新关闭且恢复。真实原有Edge入口完整600帧保存/10秒倒带/分叉1/幽灵重播及238足IK；自有独立库600帧一条实际原始DLR和投影SHA相符。仅自有匿名离线两席练习，不验证原版W10。

### 原生NPC修正静态读取与本地计分（CP241）

普通NativeNpcModifiers将整树DOM改为逐条SAX暂存所需字段再按原文档顺序完成修正，保留直接子元素、重复字段/分组覆盖顺序、全文件先严格XML和禁DTD验证，再解析数值的语义。原只读Race/NpcList 217文件70,663,798B前后SHA清单一致；真实5,127行、883组非空、1,806因子、1拒绝组八次交错独立JVM均逐字节一致。独立9份自有边界XML/13查询及RunMetrics原8,207普通计分向量旧新也一致。真实组件中位1.6870462→1.04907705s（-37.82%），线程分配400,869,408→45,527,316B（-88.64%），过预设双7%且采纳；这不是整机预热/就绪计时或稳态RSS。两生产源AST2→0，JDK21精确全生产编译和现有W03 12/12。没有修改原怪物数值或原件。

### 静态中文词典原事务的准确落盘（CP242）

LocaleTextCatalog的批量UPSERT不再把仅调用成功当成字典实际持久成功，在已有同一WriteTxn提交前单次扫描现役locale_text，输入键逐字段译文完全相同且全部存在才提交；保留非本次输入的定制键、正常热启动已有表直接跳过。未改变任何原文字典。现有LocaleImportRegression增5种真正SQLite故障（忽略插/更新、回写破坏插/更新、写后删除）：旧均误报提交成功，新全部拒绝并实际回滚，合法重试、重复及重开正确；普通ABORT旧新正确。真实原只读14,361,450B简中词典130,660条实际全读，新隔离静态SQLite也130,660行，现有8条本地化及冷/热管理员定制保留回归通过。此阶段JDK21严格精确编译、W03 12/12，未接触任何原玩家库，非整机启动性能证据。

### 静态普通经验曲线、等级上限和称号实际落盘（CP243）

现有ProgressionMigration原只查新增曲线数量与上限键，遇普通SQLite回写改坏经验/原来源/上限/上限来源仍假成功；现同一事务一次扫描核对所有新增行的精确值与来源，原管理员覆盖仍直接保留且正常热启动零重复写。QuestAuxiliaryMigration先按原顺序选唯一缺失称号，现仅新增、逐完整XML和来源核对，原称号覆盖不重写。现有QuestRawXmlImportRegression真实原三份只读静态XML六种回写故障旧红→新全部拒且无部分落盘，原五正/负对照维持、正常重试/重复，实际150档/最大75、1081称号完整旧新已成功SQLite投影摘要全相同；真实JDK21精准编译、既有W03 12/12。本次不改变原数值/原件，未访问原玩家库。

### 普通公会、玩家登记与SQLite租约（CP244）

GuildMembership统一现有入会/退新手会标记的精确落盘回执，保留已离开不重复写及显式单机退会刷新语义；GuildGovernance普通移交同一原WriteTxn内更新两成员职级与会长行并核对最终三项，原身份归属/职级权限和拒绝码不改，扁平处理普通移出。PlayerSubmissionStore仅登记举报和输入，重复键在原即时事务内先识别，确实新增后逐字段原样核对，不把SQLite忽略或回写改坏当登记或重复，绝不擅发未经授权物品。DatabaseLease及自身ReadLeaseCheck拆分生命周期，保留原回收策略，关闭遗留资源失败按既有Database策略debug并丢弃租约，清晰释放顺序。五生产类AST长函数1、深嵌套7→0、两已有测试既有三处长行不增加，物理382/426/160/307/137行。真实19个普通SQLite故障旧红→新均拒且原状态完整，合法重试/重复，24次已有普通及错误控制旧新绿，正常踢出/会长移交、合成举报/输入重复与实际租约1/2/3行旧新23行结果全相同，既有W03 12/12。仅隔离合成业务数据，无原玩家、真实兑换码或原版联机验证。

### 普通公会精确编辑与既有内部回归（CP245）

GuildGovernance在已有即时事务内对普通公告、职称、成员备注和职级更新验证真实影响行及最后精确字段，公告同时检查修改时间；原职级权限、拒绝码、内容限制及正常值不变。真实隔离SQLite对四项各两种ignore/回写错字段共8种旧报成功→新回滚并合法重试，20次原有及四项正常编辑控制旧新均绿。原ZenithGuildStageRegression拆出内聚的GuildGovernanceRegression内部支撑（187/334行），现有win22_business_fixtures.py显式编译但不另增运行项，精确冻结源W03 12/12。生产类383行，固定扫描没有增加历史三处测试长行。另一独立GameStartupData两静态书并行仅前置候选，未经同一正常三端口整机有效A/B不并入，不把局部重构报作<2.5秒。

### 普通公会远征贡献与守恒落盘（CP246）

GuildExpeditionService只保留原入口、只读规则和业务记录；GuildExpeditionWrites在原同一WriteTxn管理建立、普通Boss贡献与血量、成员分配、两钱包及最终结算，真实写入和业务关键值不一致即回滚，原Hamilton最大余数法/并列顺序、有效伤害、分数、正常可选角色钱包及重复结算行为不改。实际自建合成库14个ignore/回写错误测试旧红→新拒、完整前状态原样、合法重试并重新打开库仍101分钻（40/61）/金币不变、重复结算不二次发放；3个正常控制及原Phase E七套、普通四座原新均绿，当前既有W03 12/12。生产215/328行，固定AST深嵌套1→0，现有测试430行无新违规；仅正常隔离组件和业务，不是18系统或原版真机。

### 普通托管恢复与钱包持久回执（CP247）

TradeModels 原资格、UID身份规则、槽位和价格不改；EscrowInventoryReceipts只核对正常restore、全量扣除、拆分序列的真实事务写入，部分扣除保留原行所有业务字段；EconomyTransaction及TradeModels正常钱款读回确值。10个普通隔离SQLite忽略后的错写/删写/回写旧红→新全部拒绝回滚，合法重试与32个已有正常/ignore回归都绿；原现役普通交易/邮件/拍卖分别使用原既有入口，没有运行非普通用例。生产418/72/93行、两现有内部测试443/211行，固定扫描深嵌套3→1，无其它新增，W03 12/12。

CP247真实旧CP232隔离库获单独授权，一次D独立222,126,080B逐字节备份并真实正常三端口交错起停，两暖机外正式stock 5.446s/candidate 14.608s，每侧仅1个稳定有效样本，C原reserve使第三测量启动前停止。候选未达到最低2/侧、硬<2.5及性能门槛，绝不合入；原唯一授权库及D独立副本已逐字节复原原SHA，原旧站配置/JAR不变、零玩家/无控制/WAL/SHM，各自真实回执保留。

### 普通事务回滚、静态卡组与SAH BVH可读性（CP248）

EconomyTransaction将ROLLBACK和原异常suppressed聚合成单独语义方法，原异常类型与真实失败时回滚保留；实际原新正常后再次写入1/3两行一致，SQL异常原对象及rollback失败附加因果一致。AutoBattleRules只把普通配置resource.root读取移为清晰方法，原路径优先、合法根、XML配置校验及静态玩法值不变；真实原只读XML56卡/3地图投影SHA 06b601478e6aa2d9b9d892734c04e28994758d0500c3e826cb4c5444c3c5bf38完全相同，已有真实自建资源根回归均绿。SahBvhBuilder将原三层tile打包状态分为持有正/逆映射和明确packTile职责的短生命周期结构，原节点/叶序/相交搜索不变，既有独立几何布局/Scene/Legacy输出都相同。三生产97/195/307行、固定深嵌套3→0，普通经济回归和W03 12/12，无身份/保护逻辑改动。

### 普通装备制作初始强化持久闭环（CP249）

CraftingService 将配方筛选、材料消耗、产物创建和初始化分出明确短职责，原配方/等级/Tier/材料/金币及事务顺序不变；新装备初始强化写入必须真实影响一行，并同事务回读与原静态ItemInfo等级一致。Windows JDK21/SQLite隔离库分别实测真实IGNORE和AFTER UPDATE重写，旧实现各误提交，新实现均使材料、金币和装备完整撤销；撤除故障后各正常成功一次，500金币/2矿石/+7装备，重开仍相同。既有普通制作不足回滚和正常控制、原静态配方目录6输入/1626配方/744产物回归新旧均过；W03 12/12。生产391行，原长函数1→0，本次涉改生产及测试固定AST全0。原业务数据库、游戏身份逻辑与玩法数值未变；非完整TCP或原版游戏验收。

### 普通分解配方与邮件标签边界（CP250）

DisassembleService将查询、行量解析与原随机取数职责分开，维持配方、手续费、行序、逐随机取数策略和库存事务；源表NULL数量现在明确报域错误而不是NPE，两版本实际独立SQLite负例均完整回滚。原静态公式+现役普通分解入口64轮（3故障回滚）旧新每笔非时延账本记录完全相同，SHA 8c21fef6cb9938b0c2a8c2f9b1352e29a3acd99d207a8456af30f6f4ef0bdc13，最终角色资产投影ORDINARY SALVAGE 64 999939 61 618；MailRows普通标签查询改早返回，实际私有表有/无、空/不存在标签等16控制相同，既有普通邮箱领取和中断后库存回滚复测均过。两生产物理行347,294，固定深嵌套2→0；JDK21全部改产文件-Xlint:all/-Werror、旧测试AutoCloseable历史try提示单独限范围兼容；W03 12/12，不是真实用户业务或全系统TCP验收。

### CP250 冻结实机阶段回执（CP251 仅记录）

原生产Windows入口完整模式 quick=false，源双SHA 28544ba6ddd935e9e6184b39194819855d66b77d / 246a1becf3ed95c0bf58a38cf83631c0c15700ba，一共23步22退出0；唯一W07 compile-all-xml exit1、总exit2。原4,653 XML /2,186,356,632B 前置/实际消耗/后置逐文件SHA完全一致（整树0cc351f7063a981f3c5ea4429706e52e048e8d4392651cfaeec2e038aacf9a1c）。W07 4109持久回读/6明文/538严格拒收，ReturneeInfo 6815B完全同定向证据。G54真实Edge稳态0.255ms、短0.380ms，仍大于0.080ms，W09失败。W02 passed，W01/03/04/06/08 partial，W07/09 failed，W05/W10 not_run。服务端全仓固定AST 646+历史缺失1、933生产Java无超450物理行；客户端325，不能声称清零。四件实际交付均在CP250本机持久验SHA；本检查点同步真实冻结事实；新增普通定向变更另有独立回归，不是新完整矩阵，不补写真机通过。原版JFZR/Playable/原只读资源、main始终未触碰。

普通里程碑邮件查询提取已记录礼物判定方法，原SQL、等级、金币和石头不变。Windows JDK21/SQLite真实隔离8等级和无角色/停用控制、3份原礼物值及重复领取均原新完全一致；固定AST深嵌套1→0，W03已有12/12。

### 空本地化键真正延迟装载及普通整机启动对照（CP252）

Locale空/null键无需读词典，原先会在真正查找前触发完整延迟文件装载；已有隔离根原红新绿，原文件130660条排序内容SHA d57d1ed233594494933798509272a108b83706bbcb2ef959c3234ef5ddc44a57完全相同，原Windows真实冷导入、跨根、共享文本、小字典均同。实际原14.36MB词典的无键调用分配 78940464→0B、耗时272.044→0.005ms（单次真实组件），16种标准语系及大小写空白规则原样，用固定标准Tag查表避免逐次16个标准名反复小写。每24万次组件4旧/4新共24/24测量中位58.832→17.769ms、分配109440000→11520000B、全结果同一。既有W03 12/12。

新独立C零玩家静态222,126,080B副本来自只读D历史备份，未使用CP232原站。当前普通启动未绑定事件组与必要静态目录并行候选，8次正常start/stop；2预热排除，6正式原4.100/4.006/4.110s、候选3.830/3.939/3.989s（仅原1合格、候选0合格，严格CPU门槛不变）。真实三TCP、原必要加载在先、587阶段、2067任务及八静态表原样；新库与D备份最终逐字节相同、进程与WAL关闭。无合格A/B对且所有候选>2.5s，不合入该组合、无整机提速结论；Locale组件改动不等于整机/G02过门。

### 等价经验查表及商人保险箱列表简化（CP253）

P12ContentCatalogDao 的原版经验范围读取改为无行提前返回，保留正值、零、负值和无法解析语义；MerchantRecoveryVault 的表存在性与列表查询分离，保留原 SQL、一致顺序、64上限、锁与授权判断不变。新临时库正常接口旧新实际八种经验查询、空表及64条完整商人报价逐字节相同，SHA c2c18363110aaaad6ef8ed3d9b4ff65290a9e0ab4c8bae1e71e9dad8f72d3c7a。两生产文件固定扫描违规2→0，JDK21精确编译，既有W03 12/12。未合入另一个QuestRewardCommit方法拆分：现有QuestCompletion在原版本上即因隔离静态种子缺原职业奖励索引证明而在发奖前报 Invalid class reward；不将前置阻塞当成成功或修改后的回归。原库、保护路径及玩法值不动。

### 只读任务诊断筛选与历史任务完整事务种子资格（CP254）

QuestDeadlockDoctor 的当前任务状态由数据库仅返回 ACCEPTED/COMPLETABLE，保留二进制大小写规则和原非法 NULL 拒绝，不改变角色归属、历史、背包或任务诊断语义。独立真实SQLite 2071条自有合成任务中仅2条当前任务，旧新状态/历史/库存/等级完全相同；显式 NOCASE 列上的错误大小写仍不纳入，NULL负对照两侧拒绝。每300次正常 readState，4旧/4新，共24/24份，耗时中位697.956→235.978ms、线程分配106207276→1850672B；P95 793.757→266.147ms。固定扫描1→0，精确JDK21编译及W03 12/12。不是完整整机、全原版或G02通过。

CP253的旧版本QuestCompletion前置失败经只读查明：已验证静态备份 ClassType=27 原任务存在，而对应奖励装备表记录缺失且class_equip_category全空。另检查五个历史空角色静态种子的57张相关表，仅查询计数和静态奖励连接，五份均没有该原任务装备分类匹配，不复制任何老种子，不虚补原值。完整旧测试尚无合格种子，继续保留QuestRewardCommit未选候选。

### 道场录像所有权与中止后完整回收（CP255）

真实自有Room在标准Zstd可执行程序 SHA 5bacb3464d79d0db5151d8f371560a1aecddd8a0a1b366e60d040d6bb3d6aab9 压缩期间产生128帧实际队列积压。旧录制撤销 clear 丢弃已借帧，两次旧错误只归还384/512，两个新进程均512/512，全部写线程关闭、废弃目标不发布，原Room实际41帧重录4次100B KD2完全同 SHA 8df9bb27b191b39d800c592b134c46f915f601dc529939f486f02ca319cddd21。修改仅明确每帧生命周期、取消移除时归还，并令finish的IOException亦执行释放；未改变压缩算法、超时或帧率。具体finish入队超时未制造为实测，撤销回归是真实标准工具与独立教学室，不是真实原版游戏。固定扫描1→0，JDK21编译、既有W03 12/12。

CP254正式全量23步骤22出口0，完整原目录before/consumed/after 4653文件、2186356632B SHA表一致；实际W07 4110读回/6原样/537拒收、W09 P95 0.225ms仍高于0.08，W10明确未运行。

### 普通静态启动分部诊断及独立副本保全（CP256，仅实证文档检查点）

正常自有start/stop、独立新C零玩家库、固定前置587阶段、2067任务、八静态投影、三loopback TCP全部实证。原未插桩 21.557s，两次普通静态迁移内单调时钟探针 38.273s / 9.772s；本机多处非稳定延迟，例一次上下文到三监听逾22秒，故都不是可比热启动性能选择样本且全>2.5，不纳入任何硬门签收。两次探针仅25个常规静态迁移，最大阶段StageLicenseRulesImporter 331.014/2236.882ms、QuestRulesMigration 200.578/212.021ms、ProgressionMigration 115.478/116.143ms。原有必要检查及业务行为完全未改，探针仅私有诊断JAR不选入生产，三次正常关停，新库恢复及独立D备份SHA d2f3eea14e42d6b71662410a347c5c0cd94612d0779eaccee8651c71f7dc5830一致、零玩家无边车，旧CP232不访问。

完整XML流式经验曲线候选（固定原DOM首次目标及直接item、全文件语法检查、禁止DTD/外部实体、原SQL事务和回滚不变）已只做固定静态扫描0→0、源码哈希固定；未编译或执行新回归，因C盘原储备实际不足。不得把候选当选入。诊断前C10,119,962,624B，整个新增CP256暂存文件约268.6MB逻辑；C现7130165248B，原绝对8,713,412,608B缺1583247360B，精确JDK最低8,763,744,256B缺1633579008B，D现21714702336B。只读页面文件分配元数据显示15:20与15:24两次皆2432MiB，C卷存储保留5,370,904,576B，缺诊断前同口径快照，不能断言增长或卷保留所致。两份已核自身可复建DB副本实际444,252,160B、旧纯detached跟踪体积仅112,226,304B上限，全部也达不到JDK门槛；没有删除、迁移、缩减门槛或更改系统。

### 经验表流式解析候选仅保留静态证据（CP257文档检查点）

在CP256文档提交不改生产源码的前提下，新经验曲线候选基准已精确重绑双仓SHA：只保留原DOM首次非前缀元素、其直接item及精确未限定的value属性语义，读到文件尾才交值，仍拒DTD、外部实体；原落库、事务顺序和回滚路径不变。固定扫描0→0，文件SHA固定；原储备不足，本CP不选择、不编译或声明任何JDK/Windows性能改进。C盘实测7120678912B，相对原绝对8,713,412,608B差1592733696B、JDK 8,763,744,256B差1643065344B，D实测21714190336B。CP256已核实的安全重复副本444,252,160B和旧纯检出跟踪大小上限112,226,304B合计仍不足，没有删除或迁移、降低门槛或修改系统。

### 启动源读取重叠及C原储备现状（CP258）

由独立、验SHA、零玩家D静态库，只投影 StageInfo、Quest 普通源文件路径；原StageLicense 591阶段文件+13任务文件+1公共，605个文件共77,584,899B；Quest指纹10个文件22,056,798B，其中8个22,054,266B重叠（其余仅2,532B）。这是一项实际输入体积普查，不是性能采样。未来可考虑在同一明确的源一致性边界合并读取，仍须保留两种原SHA及中间源改写检测，不能用早先摘要替代后续必要验证或推定加速；没有改初始化时序、取消摘要或访问玩家记录。经验流式候选保持原精确源码，原始C储备未满足，未选入并不宣称编译或性能成功。C现7109459968B，原8,713,412,608B缺1603952640B、定向JDK8,763,744,256B缺1654284288B，D现21713686528B，旧安全候选全部释放也不足，未删除迁移或降低储备。

### 普通任务来源指纹并行候选仅作源码保全（CP259）

CP258实际22,056,798B任务来源的最大两文件为11,273,220与8,436,028B，尝试将各文件独立SHA读取交给现有OrderedXmlBatch有界工作线程，保留原QuestList首先摘要、作者优先序、逐项文件名UTF8+0+ASCII摘要、每次实际读前路径边界、跨迁移独立重验及必须先初始化再监听。Windows当前8逻辑核，既有worker规则最多3线程。私有候选固定扫描0→0，未编译或测量；须原有全量任务来源、错误/事务、分配和交错正常启动回归才决定。经验XML候选同样未编译选入，原储备不足。C实测7118798848B，原绝对8,713,412,608B缺1594613760B、精确JDK8,763,744,256B缺1644945408B，D实测21713063936B。按用户选择先作轻量工作，不迁移、不删除、不降低门槛。

### 低空间等待三项既有验收前置（CP260）

经验XML流式候选、任务SHA有界并行候选、客户端Title计数元数据候选均从CP259精确重绑，证实服务端仅文档差异、客户端前一批改动不触及SBF4源码与五套回归。三个专用轻量等待进程只有实际达到原储备才获取原公共测试锁并执行JDK/原SBF4 CLI；任务有界并行还保留完整40次原SHA一致、分配/进程内存独立区分和原静态四类默认值回归、W03等既有门签，不以调用线程分配冒充并行总分配，更无整机热启动声明。当前C只有7115038720B，原绝对缺1598373888B、定向JDK缺1648705536B，任务并行试验要求8,780,521,472B以上，D21712396288B。按用户选择继续轻量实修、等待空间恢复，不删迁、降低门槛或启动原客户端。

### C恢复后真实XML经验曲线流式生产选择（CP261）

实际原两份XML SHA锁定，普通ProgressionMigration原首次元素/直接item/未前缀value语义保持；14个已有异常写回/回滚/热态模式和11个合法/非法XML边界旧新等价，等级150、最高75、管理员原值123456，热写0，事务与DTD拒绝不变。JDK21交错4+4独立进程各6组40次热迁移中组件P50分配 40301460→8086820B（-79.93%）、调用线程CPU 328.125→242.188ms、段耗时 362.799→251.514ms，真实通过既有7/5门签，W03当前12/12。为普通自有生产组件，不是整机热启<2.5或原游戏验证。同批任务来源有界SHA候选仍未取得组件结论及普通启动交错，未选入。

C实际恢复27388469248B、D36328153088B，原储备未降低；将启动冻结双仓计划内完整矩阵，暂不声称完整通过，W10仍未运行。

### 暂存CP262、CP261正常完整矩阵实证收尾

CP261冻结双HEAD未改，正式控制器与CP254完全相同，C/D实际预检原储备不降；原4653 XML/2186356632B逐份SHA表 0cc351f7063a981f3c5ea4429706e52e048e8d4392651cfaeec2e038aacf9a1c 和CP254字节同。CP262签收时CP261控制器状态running、当前记录10项/9个真实exit0；仅此时刻快照，不把进行中项或独立组件当完整通过。W10仍原进程未运行。

CP261任务源并行SHA的40次真实新旧2273939c… 与CP211实际原回执完全同，先前守门写错历史引用，源树非变化；20/20日志P50 45.558→40.367ms、调用线程分配287752→214064B。完整进程峰值未持久化及普通整机启动未交错，仍未选。CP262普通对战结算事务单次预期持久写回、原有回归的隔离写失败恢复，以及两处三元清理候选已逐份SHA保存在D，定向JDK排正式矩阵/固定AST后，不提前合入。

### CP261冻结完整实证与CP263定向生产交付

CP261实际控制器22步21 exit0、总exit2，原4653 XML/2186356632B前/消费/后逐份完全同 SHA 0cc351f7063a981f3c5ea4429706e52e048e8d4392651cfaeec2e038aacf9a1c；W07 4111持久回读/6明文/536拒收，G54真实Edge20s 89样本P95 0.200000018ms仍高于0.080。固定AST服务端641+1历史、客户端334，934生产Java无>450物理行；本CP新定向扫描不冒称完整数字。W09正式少1步因C旧包装器后的固定公共TRC缺失，原回执如实保留；同一冻结JDK/native、原TRC SHA fb2757ff…独立正常Edge补测exit0，实际600帧倒带分叉幽灵与238帧IK 0.00cm，截图464a9915…；不能和正式步数合并。W10依用户要求未启动，main/原目录/独立未发布提交均不动。

自有免费对战实际持久事务所有预期单行写必须成功（保留多行删卡等原语义）；五种真实隔离SQLite写失败分别完整回滚战果、评级、金币、通关进度、卡组和左右席位，解除故障后正常提交与原有重复请求拒绝均通过。原正常654断言，加入故障控制旧红、新732通过；测试SQL动作拉平后同样实JDK旧红新732绿，消除新增深度；两个生产多三元分开，无玩法数值变更。真实既有PhaseEWorldBossEndgame旧新都通过，W03定向12/12；仅自有合成业务/普通实际SQLite，不是全18系统TCP。

### CP264 定向实机：启动、普通状态落盘与原生声学

仍不是最终验收。CP261 冻结全量22步21 exit0、W07 4111持久回读/6明文/536拒收、G54真实Edge20s P95 0.200000018ms；CP263 BuildingEvent +1仅单文件实证未入正式矩阵。CP264 八次 CP260/CP263 实机正常 start/stop、本机三端口 TCP、587 stage/2067任务，同一新独立零玩家静态库最终逐字节恢复 SHA d2f3eea14e42d6b71662410a347c5c0cd94612d0779eaccee8651c71f7dc5830；去掉头两次暖机后旧 4.036/3.958/4.276 秒、现 3.828/3.760/4.646 秒。旧有测量帮助文件不可用，本轮保守 CPU 门槛仅旧0/新1样本符合，不能声称同口径性能改善，全部当前实际样本皆不满足 <2.5s。不变更启动条件、原始目录、main 或未授权独立本机提交；W10 根据用户明示未运行。

自有P12偏好、普通成长快照、自动战斗状态三个必需单行写，未真实持久化不能返回正常。既有PhaseD定向JDK测试独立 SQLite 与 WAL 批模式旧各在首个故障断言红，新两条各6种INSERT/UPDATE实际写入未发生的真实故障与恢复后6次正常写均通过；两种通道既有144×3增长计数回执独立保持。将原有并发角色状态回归挪到同一测试辅助类，原Java生产与受影响测试固定定向 AST 全零，私有零实际玩家库，不是完整TCP/W10。原始业务数值、访问检查、调用语义保持。

### CP264真实完整矩阵与CP265普通装备回执

CP264冻结原入口quick=false，23步22 exit0、总exit2；4653原源/消费/后逐文件2,186,356,632B与总SHA 0cc351f7063a981f3c5ea4429706e52e048e8d4392651cfaeec2e038aacf9a1c 一致。W07正式4112持久独立读回/6明文/535拒收。G54实际Edge159.0.4402.78 20秒89样本 P95 0.275000006ms（短0.370），超过0.080。W09同一正式矩阵公共TRC核对完成，600帧保存、10秒倒带分叉幽灵、238帧IK骨盆0.00cm真实回执，墙钟错槽10按实保存；W09整体仍失败，W10原JFZR按授权不运行。原始只读资源和main及独立未发布本机提交保持不动。
固定CP264扫描服务端639+1历史缺件，客户端322；生产Java934个>450 0。

自有初始装备及装备实例修复 1 个超长函数拆解，无类型列表和Object[]改为明确业务记录，保持同样查询/排序/角色所有者筛选。实际JDK21正常旧新均通过，原有起始武器测试保持绿；旧真实SQL故障首项红、新5种必要的建实例/序号/槽位/复用未标记/过时标记清除写未发生均完整回滚，正常重试再过。已满足标记不要求无意义写。定向固定AST1→0，不是全仓AST清零、原版/18系统TCP或原版玩家存档。

### CP266 自有工程阶段核对：拒绝不足速的候选并简化手柄重启

最近正式完整模式仍为CP264：23步22 exit0（总exit2），W07 4112持久读回/6明文/535拒收、G54真Edge P95 0.275ms超0.080，W09仍失败、W10原JFZR按授权不运行。CP266是普通自有组件和性能定位回执，不是正式新全矩阵；原始源、main、独立未发布本机提交都不动。

普通真实入口三个监听完整就绪的独立零玩家静态库作启动阶段定位：无探针预热样本12.1957s且CPU不合格，私有探针4.149/3.957s只用于定位，不作为公平AB或热启门禁；主路径GameplayMigration约1224ms，后台stage prep约1647ms；原库不曾用于运行，独立测试库关闭后原SHA复原。2067普通静态任务签名候选SQL拼接在Unicode/边界数据字节一致，原有旧新真实三类回滚修复测试均绿，实际组件墙钟改善5.22%、分配减少4.02%，不满足预定双7%阈值，未进入生产；没有将组件测试冒充启动达标。保留完整实测回执。

### CP267 普通实做：关卡许可落盘与批量编译覆盖路径

最近正式全量仍为CP264 23步22 exit0、总exit2；4,653原XML前/消费/后SHA一致，W07 4112持久读回/6明文/535拒收。G54正式0.275ms高于0.080；W09失败、W10原JFZR按授权不运行。以下均本CP真实定向工程，不替代全量、实体手机或原版客户端；原件、main和独立本机提交保持不动。

普通许可刷新实际发现已配置项被真实SQLite忽略或插后移除时旧入口仍提交其它许可。新入口保留合法未配置跳过和已存在属主记录，确认已配置行实际持久化，否则整个刷新写事务回滚；两个旧负对照红、新受控故障均完整回滚并重试正常，普通/重复/其他角色记录不变。原StageClearRewards旧新均全绿，现有Phase18RewardTransfers正常入口合并此直接DAO回归且新绿；只是自有新合成角色，不是18系统真实TCP。新回归是原W03奖励用例编译依赖，不改变12个独立用例计数。固定本批生产+回归+工具AST0→0。

### CP268 普通生产批量与原完整门禁

CP267冻结原入口quick=false，23步22 exit0、总exit2；4653原输入/2186356632B前/消费/后逐份SHA 0cc351f7063a981f3c5ea4429706e52e048e8d4392651cfaeec2e038aacf9a1c 一致，W07 4112持久读回/6明文/535拒收。W09状态failed；实际G54与其它详细证据属同一正式回执，W10用户明确原JFZR不运行。
固定CP267全扫描服务端638+1历史缺件、客户端321，生产Java934个>450 0；本轮定向扫描另计。
原main、只读原件和独立未发布本机提交不动；普通自有合成或组件实际不代替原版、实体手机或真实18系统多连接。
普通公会邀请、更新、拒绝真实两个写端产生5类既有SQLite写未落盘/撤回或改写，新要求实际正确存储；旧5负对照红、新均完整回滚、重试、其它公会均保持；普通名牌含重复/新手覆盖与空名、出发旧新两种原真实SQLite、WAL和独立普通原子写两个拒绝回滚及正常重试、既有偏好6故障和144×3计数两通道均通过。四个生产文件定向AST4→0，原出发回归独立小类仍由原W03公会用例作为依赖，整体本批AST5→0。原普通权限、价格、难度数值均未改。

### CP269 自有背包、规则、存档及布局

最新CP267正式冻结原入口quick=false，23步22 exit0，总exit2；4653原XML逐份前/消费/后SHA一致；W07 4112独立持久读回/6明文/535拒收；G54真实Edge P95 .200ms仍高于.080，W09整体未过，W10用户明确原JFZR不运行。全量扫描CP267服务端638+1历史缺件、客户端321、934生产Java物理超450为0；本轮有真实定向改善，不移作全量当前通过。原main、只读原件与独立本机提交均不动。
普通SQLite背包空格识别宽整数、浮点、文本三个旧实际错误均修复，正常和其它组合不变；原完整背包、每日日期及关卡结算旧新均过。每日规则完成条件和收藏目标列表三个生产文件定向多处分支扁平并拆出真实模型，AST 长函数1+深度2→0；6份原真实静态源SHA读前后相同，日常6条/754不支持、收藏170条旧新完整投影摘要相同；完整当前基线JDK编译和候选3类javac -Xlint:all -Werror及普通完整定向回归通过。真实合成隔离库不代表真实玩家/TCP端到端。
