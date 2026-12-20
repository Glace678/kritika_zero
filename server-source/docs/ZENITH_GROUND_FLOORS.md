# 地面领域：部署前先对静态定义，再验证房间（hot49）

`ServerEntry --inspect-floors <静态 Sdb 目录>` 只打开该目录中已关闭的 `BuffFloorInfo.db`；
不启动服务器、不导入或修改数据库，也不需要玩家存档。每行独立验证 SDBM 主键、四个
**有序且有方向**的增删列表、角色/阵营/条件、原始 5 个未命名尾槽与零填充。
禁止将尚未命名的槽强行解释为半径、寿命或伤害。

双仓配套复跑（JDK 21，Python 3.11+；`BUILD`、`OUTPUT` 用新的隔离目录）：

```sh
python -B server-source/build.py --build-dir "$BUILD"
python -B server-source/tools/zenith_floor_check.py --server "$SERVER" --client "$CLIENT" \
  --jar "$BUILD/server.jar" --folder "$STATIC_SDB" --xml "$DB_XML/BuffFloorInfo.xml" --output "$OUTPUT"
```

三轮分别新建 JVM 和 Python 进程，各自保存原始输出、标准错误和 PID。
`receipt.json` 记录两个实现逐字段重编码的 SHA-256；XML 全量对账单独记录严格退出码
（0=一致，3=有差异）。总程序退出 0 仅表示**两份观察一致、差异如实报告**，不是 GV-81。
输出不含原始游戏二进制、XML 行或存档。

本批：139 行、188 组目标、361 项转换；142,336 字节有效载荷中解析到 43,808 字节后为零填充。
进入时授予 188 / 移除 4，离开时授予 6 / 移除 163。XML 共 114 行：94 项在可比字段上一致、
15 项不同、4 项无对应、1 项另含无法安全解释的节点；另有 29 项仅在二进制表中。
按 Buff 和其等级查回，19 次引用缺 Buff（7 个不同键），另有 8 次所引等级不存在。
全量 XML 三轮均退出 3，不能用部分样本推断 139 项都可以在房间执行。

普通与守护天使这两个**增益**定义的目标都是 PLAYER、阵营 ALL；均为进入授予、离开移除、
等级 1，单次增益 10 秒。普通天使提供伤害减免 10% / 输出加成 5%，守护天使为 20% / 10%。
这不证明相邻的治疗、对 Boss 的持续伤害、地面几何、施放时钟、技能所有权或真实扣血。
装备事件 XML 的 120 秒是施放冷却，绝不是 120 秒地面寿命。不要因收到客户端提示就授予效果。
下一步：独立验证事件脚本产生的领域、权威位置与起止时间，再做房间真实进出和伤害回归。

## Hot50：按键、触发条件、动作、真实公式分别验证

1. 客户端的 `AppleMain/UI2/InputCommand.xml` 把副本内的默认按键 **6** 和 **7**
   分别连到 `PetSkill` 和 `PetSkill 1`。这是客户端可用的输入，不是服务端施法授权。
   国服 `CN_Pet.xml` 有三件装备关联这两个天使技能；随本次静态 SDB 的 `ItemList`
   **没有这三个精确物品 ID**。该表另有两个不同名称的天使宠物，不能在没有证据时自动映射。
2. `EventOption_PET.xml` 与 `EventOptionInfoList.db` 的两个事件在已解释字段上一致：
   监听站立按键、目标自身、次数 1、概率 1、冷却 120 秒。国服 XML 指定进图跳过初始冷却。
   使用原封不动的 `EventOption_Pet.lua` 在 Lua 5.1.5 受限环境实跑，两次都只观察到一次
   `GetSerial` 和一次对本人调用 `ChangeAction`。观察接口不是客户端或网络模拟器。
3. 服务端 `ServerEntry --inspect-pet-floors <Sdb>` 验证两个动作、各自的投射动作和四个领域。
   1.5 秒动作内第 0.2 秒生成；增益/治疗两个领域各持续 10 秒，原生 `Radius=7`。
   其与国服“直径 7 米”文案的换算未经实机验证；不得将描述改写为已证实的世界坐标阈值。
4. 从原始静态 SDB 取两个增益，运行生产 `DamageFormulaEngine` 和 `CombatModifiers`，
   用全新内存 SQLite 记录角色/怪物血量。原版与 Zenith 两种 PvE 公式，三轮独立 JVM：
   无增益的输出/承伤是 1000/1000，普通天使 1050/900，守护天使 1100/800；
   重复应用同一效果不叠加；第 10 秒或测试显式清空效果后回到 1000/1000。这是**公式与效果生命周期**测试，
   不是可操控客户端、真实同步房间或治疗计时器测试，也不算 GV-81 通过。

复现客户端半链（非零状态有意义：地区精确 ID 不同返回 3；未加严格开关时可正常生成 JSON）：

```sh
python -B tools/zenith_pet_event_audit.py --resource "$RESOURCE" --sdb "$STATIC_SDB" \
  --bundle "$BALANCE_AND_SDB_ZIP" --lua "$LUA51" --require-item-parity
```

Windows 11 真机补证只需正常游玩：使用临时测试角色，确认主宠槽装备匹配道具、面板无领域额外加成，
在普通单人关卡站好，使用设置中实际绑定的宠物技能键。记下时刻和可见动作；同一敌人与同类普攻，
分别记录施放前、中心、离开、回到中心、10 秒后双方实扣血。另记治疗增量与间隔；尽量稳定暴击等变量。
保存自有测试角色的游戏内只读日志和本地截屏，避免公开账号信息或真实存档。
未经这些证据，不把服务器日志计数、地区近似名、静态生命期或公式输出当作原生施放成功。

## Hot60：区分国服装备目录、取得与原生施放

`ItemList.db` 未收录三件精确国服物品，不代表本服务端的 SQL 装备目录缺物品。
对同一只读批准种子独立检查：`ItemInfo` 13,351 行（12,610 个唯一 ID），
`Item/CN_Pet.xml` 455 行。下面三个 ID 在同一 SQL 源各有且只有一行，在本次客户端静态
`ItemList.db` 各为 0。未用名字相近的其他地区物品作替换：

| 精确 CN ID | SQL 宠物定义 | 国服 XML 原始取得类型 |
| --- | --- | --- |
| `CN_PET_Special_BabyAngel_01_Bind` | `Pet32_BabyAngel` | 原版领养池产物 |
| `CN_PET_Special_GuardianAngel_01_Bind` | `Pet33_GuardianAngel` | 原版领养池产物 |
| `CN_PET_Kripet_GuardianAngel` | `Pet33_GuardianAngel` | 原版特定活动进化奖励 |

- 三件都是 `PET_TAB`、装备部位/类别 `PET`、Lv.1–150；两个对应 `PetInfo` 均唯一。
  正常 `EquipmentActions → Phase3Gear` 要求所选角色确实持有一件匹配背包格的实例，
  精确匹配 SQL row 与 ID；主宠是 tab 3/slot 0。通过后 `WearSync` 与重选角色使用同一
  `RoleBusinessFrames → GuildSync → GameBatch → Phase3Gear.worn` 路径投影物品与宠物 ID。
  这是源代码与静态数据相合，不是已经装备或原生客户端已经正确显示。
- 正常取得并未建立。批准种子五类直接来源均无精确匹配：现金表、交换、NPC 售卖/制作、
  任务掉落、任务发奖。既有商城迁移在独立空玩家副本产生 2,064 件上架商品；
  正常及单机商品视图的这三个 ID 都是 0。原版两项领养产物和一项进化产物
  能在国服 XML 查到，但现有兼容领养分支未消费该原版池，尚未证实进化奖励已接入。
  不把收藏目标、升级关联或兼容余额变化当作物品持有。
- 两项按键已定位到原版客户端自身动作通知，SQL 是两条 `EventOptionInfo`、零条普通
  `Skill`。原生 `UseSkill` 只经普通技能定义与角色已学技能授权；
  既有事件同步/验证入口未构成宠物领域施放。原版动作检查器是只读入口。
  正常移动可通过 `StageCombatState.observeMotion` 更新权威几何和房间物理，
  但未连到这两个宠物领域的进入、离开撤销或到期。未构造请求、库存或施放凭据。

独立复跑下列只读静态对账。其唯一允许的数据库版本来自独立冷导出；SQLite 仅打开
固定摘要的两个静态库（`mode=ro&immutable=1`），输出只含已指定身份、摘要与计数。
测试通过不代表已验证实际拥有、装备、施放或 GV-81。

```sh
python -B server-source/tools/test_zenith_pet_catalog_sources.py \
  --seed "$APPROVED_EMPTY_STATIC_SEED" --binary "$STATIC_SDB/ItemList.db" \
  --database-root "$ORIGINAL_RESOURCE/Common/Database"
```

## 普通宠物币来源：已核实配方，但未开启类型 2

同版 `GetDisassembleOutputId.lua` 对 PET_TAB 有专用路径，
原 `ItemDisassemblyInfo_CN.xml` 和标准零玩家 SQL 都能找到唯一
`PetCoin_Base`，产出 2 枚 `Token_PetCoin_01_ACBind`。
原材料属 `PET_MATERIAL_TAB`。现有真实库存映射只核到宠物与食物页，
尚无同版正常库存对照可以证明材料页的原生数值。通用枚举和商城
类目不是证据；奖励分配必须有实际映射。因此未放开类型 2，
未送宠物币、未验证原版开票或实际玩家宠物。

原版领养表是一组 134 个不同宠物奖励，当前空库的物品主键均唯一，
需要 20 个同款宠物币；按文本十进制相加，权重合计为 1.00072。
没有对应原版抽取归一规则或本地正常金币商店的代币来源，未归一、
未用假金币成本或普通客户端请求值接出宠物。领养、宠物分解、
主动施放/房间效果仍分别验收。
