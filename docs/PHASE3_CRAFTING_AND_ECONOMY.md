# Track 2 | 制作、耐久、鉴定与城镇经济

基线：`Glace678/kritika_zero@3f2a92796166dda5b103bc8a07f8c73a019f7ccb`。目标是本机单人服务端。本文分开列出经过加密回环验证的报文、仅服务层覆盖的操作及不能从现有资源确认的行为。没有运行 Windows 原版 UI，也没有使用线上账号或连接运营服务。

## 配方来源与事务

- 以安装版 `Common/Database/ShopInfoList.xml` 的活动引用为准，而不是遍历所有旧 XML 或拼接 SQLite 中扁平化的关联数组。实际制作数据位于活动 NPC 商店的 `CraftItems → Apple::Sdb::ShopInfo::CraftItem`。同一数值 ID 在不同商店具有各自含义；主键为 **商店 ID + 本店配方 ID**。注释掉的基础商店表不是第二套可用配方。
- 独立的 ElementTree 审计与 Java 解析均覆盖 **15 家商店、1,626 条配方**；校验产出、数量、材料种类/数量、金币、角色等级、战力区间，并通过 `ItemInfo` 和实际背包页映射核实所有引用。排序后逐项数据的 SHA-256 是 `d96f0ee56af0f4e46e68f84aa1e2721f3507a9aaeec686fd8d04c82d85649227`。这些制作记录没有职业筛选字段；不人为禁止其他职业制作，穿戴仍走已有职业/位置校验。未知制作条件拒绝加载而非忽略。
- `CraftingSync` 只接受当前角色、当前城镇已经发布的真实 NPC，再由数据库完成固定 NPC → canonical 商店映射。玩家提供的是配方键和批次数，不是产出和价格。批次上限取自 `GeneralInfo_CN.xml/MaxCraftAndBuyCount`。一次 `BEGIN IMMEDIATE` 内扣除金币、精确扣减多栈材料、计算腾出的空间、校验持有上限、生成/堆叠产出；任何步骤失败整体回滚。装备使用独立序号、模板品阶和最大耐久；初始强化取自模板，待鉴定装备不会被提前发放鉴定结果。提交后才同步背包及钱包。
- 副本测试实际拾取并分解可分解装备，将产出的材料用于 Tony 的 3150 号配方。因为它是 45 级头部装备，测试只补足尚缺的材料和金币，并单独提高测试角色等级以穿戴；这些是隔离夹具，不冒充完整自然养成过程。

## 耐久与随机属性

- 数据源：`GeneralInfo_CN.xml` 的三类每击耐久损耗系数及 `RepairFeeRateOfEquipmentPrice`；`ItemInfo.EquipInfo_MaxDurability`；实际安装的 `GetPrice.lua`、`PriceTable.lua`。支持一件指定实例或一次修好全部身上装备。先读同一事务中的品阶/等级、现有耐久与钱包，逐件计价，余额不足不修复任何一件。
- 本地计价为 `ceil(GetSellPrice(level,grade,"EQUIPMENT") × rate × ((max-current)/max))`，全身费用为逐件求整后之和。价格本身由原资源导出；此资源没有可单独执行的原版维修总价脚本，比例及向上取整是明确的本地政策，而非臆称还原原版 UI。测试用独立 Python 解释原价格表，并在原生 Lua 可用时执行原脚本，与 Java 逐项核对。损耗服务只按装备类别和服务器事件扣减，不让请求指定损耗量；固定基线尚无跨 Track 的已结算打击回调，**没有把任意客户端命中消息当成自动扣耐久的权威事件**。
- 由 `IdentifyOptionList.xml` 的活动资源按部位、品阶、物品等级、普通/优质池选取 `StatusCountRange`、权重和区间。服务端给定的种子只控制确定性抽样，客户端不提供种子。按权重不放回选取普通 ADD 属性，叠加模板基数与等级倍率；冲突回滚，不覆盖其他来源的实例状态。首次鉴定按 `Item/IdentifyUnsealCostInfo.xml` 扣材料与金币，已鉴定实例不能再走首次鉴定。普通优质重铸要求合法 `REIDENTIFY_ALL_GOOD / TargetItemType=ALL` 消耗品，成功减一。穿戴后由已有装备快照与 actor-status 增量发布，对背包与穿戴实例分别同步。
- 特殊/指定表、事件/专精属性、锁词条、有选择/保护/比较确认的重铸及复杂付费变体未建立一一对应的客户端事务。不会退回通用奖池、接受客户端数值或自行扣费。并非所有原版随机词条家族均已验证。

## 原生报文证据

目标 PE SHA-256：`89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9`。下表 VA 为序列化/反序列化函数，用仓库的 `native_receivers.py` 方法对该文件离线核对字段和数值 ID。`opcodes.csv` 的名称不是字段证据；`native-receivers.json` 只覆盖有限的登录接收器。请求中提到的 `docs/uplink_dump/uplink.jsonl` 未收录在精确基线中，没有把合成测试帧说成历史抓包。

|业务|本版消息和字段顺序|VA 或额外边界|
|---|---|---|
|邮件领取/删除|C2S `3096/28F6`：u64 MailSerial、bool IsFirst；S2C `074C/E0D1`：u32 Result、u64 MailSerial、带标签的 BlockExpiration:DateTime|领取 `01626E00/01626E50 → 01629520/016295D0`；删除 `01626EA0/01626EF0 → 01629680/01629730`。测试读真实里程碑信，领到已知物品及金币，拒绝重复领取后删除。|
|锻造|`E4E4`：wstring TargetFixedNpc、wstring CraftId、u32 Count| `017A5DE0/017A9160`；成功发布现有背包、金币消息，没有虚构 CraftResult 或消息通知订阅。|
|普通鉴定|`2845`：u32 TargetTabIndex、u16 TargetSlotIndex、bool IsOldTypeCostItem；`9B5E`：u32 Result、带标签的 BlockExpiration:DateTime| `01472FF0/01473050 → 017E0340/017E03D0`。只支持现代费用表（false）。在写事务中由角色与页格解析目标，而非信任外部实例序号。|
|维修|`D1E1`：bool IsEquipmentRepair；`176E`：u32 Result| `0165CB30/0165CB70 → 016603E0/01660420`。true 修复穿戴装备；该包没有单实例 ID，未把 false 猜成背包任一物品。单件修复另有服务层回归。|
|回购|`Both::ShopSystem::RebuyItem BF00`：u32 ItemIndex、u32 Result；`1561` 为角色回购列表，含账户、角色、RebuyItems 数组，每项有 Item 对象及 Price|Both 序列化 `0165FEF0/0165FF40`；本 PE digest `2338b0daba231518379aa7ca4487bd49`，初始化 `023D4820/023D4840`。成功接收器 `00BF1E30` 以零基列表索引删除，非数据库主键。列表 `0145EA80/0146BFA0`，元素 `006E4AA0`。卖出时在原事务内保存展示快照，回购只使用该会话实际发布给该角色与商人的票据。不是 `BuyItem` 的特制参数。|

**未接通原生完整流程：** 分解 `6F6B`（`017A7D30/017ADAC0`）含数量/分页格的嵌套项（`017A6190`）以及 DisassemblyType。已确认 `4BD5/BDF0` 结果/完成消息名，但没有充分证据把普通分解模式的枚举值、子结果和特殊类型安全地合并为一个收据。仅记录或拒绝不会改变资产；走实际分解服务及其原 Lua 校验。重铸存在 `DAFF` 的多道具/选择字段、`3234` 的预览以及后续确认；单纯的 `CA0C` 两格字段不能被当作通用重铸。未验证的申请、锁定和确认不会执行重铸。商店回购预览仅针对有出售快照且已向本会话发布的记录；历史没有展示快照的记录不伪造。意外变体不会由错误请求触发交易。

## 回归方式

保持 `gateway.auto.advance=false`，从校验过 SHA-256 的本地离线输入建立**不同的空临时目录**。角色/余额、SQLite、JAR、安装资源、二进制、日志、解包脚本输出等都不随提交分发。`OVERLAY` 指向 `Glace678/kritika123@6a5c487f71708318c526f55e7adc04aefe33c3e9` 的两份独立公式文件所在目录（其下有 `Resource/Common/Script/Formula`）。

```sh
export JFZR_PROBE_JAVA=/path/to/jdk-25/bin/java
python3 server-source/test.py --require-probes --resource-root "$RESOURCE" --build-dir "$WORK/build"
JAR="$WORK/build/server.jar"
for tool in gameplay_e2e concurrency_e2e; do
  python3 "server-source/tools/$tool.py" --jar "$JAR" --db "$DB" --resource-root "$RESOURCE" --work-dir "$WORK/$tool" || exit $?
done
python3 server-source/tools/systems_and_balance_e2e.py --jar "$JAR" --db "$DB" --resource-root "$RESOURCE" --client-overlay "$OVERLAY" --work-dir "$WORK/systems"
python3 server-source/tools/track2_economy_e2e.py --implemented-only --jar "$JAR" --db "$DB" --resource-root "$RESOURCE" --client-overlay "$OVERLAY" --work-dir "$WORK/legacy-economy"
python3 server-source/tools/p3_crafting_economy_e2e.py --jar "$JAR" --db "$DB" --resource-root "$RESOURCE" --work-dir "$WORK/p3"
```

新套件分开报告 TCP 与服务事务：真实地面掉落、制作、邮件、首次鉴定、穿戴并刷新角色状态、全身维修、出售和回购走加密回环；分解、普通优质重铸、单件损耗和并发事务走与服务端相同的实现。争用时四个独立 SQLite 连接同时使用最后一份材料、最后一栈待售物、同一回购票、邮件附件或损伤装备；购买/恢复数量、余额和票据一次结算，未出现负数量及重复序号。不得据此宣称 Windows UI 或未证实报文通过验收。

## 本次运行结果

以下为同一发布候选的连续运行，使用全新数据库副本；五个端到端套件独立检查服务日志，均为 `zero_server_errors: true`。

|命令|退出|观察到的结果|
|---|---:|---|
|`test.py --require-probes`|0|Java 25，18/18 `equal: true`，同时比较标准输出和退出状态。|
|`gameplay_e2e.py`|0|新角色、自然通关、任务接受/放弃/重新接受以及重登持久化。|
|`concurrency_e2e.py`|0|三个角色，多房同时运行期间仍可进行普通城镇购买/出售与穿戴。|
|`systems_and_balance_e2e.py`|0|孤立数据库、独立客户端公式覆层。|
|`track2_economy_e2e.py --implemented-only`|0|17,781 价格/强化向量，原有里程碑邮件、回购保留状态等。|
|`p3_crafting_economy_e2e.py`|0|1,626 条配方独立摘要；175 个维修向量（包含原生 Lua）；两次同种子优质重铸结果一致；三项随机属性与实际 8730 角色报文逐字段一致；缺金币、材料不足、装备页满不改变资产，四线程争用守恒。|

补测：`track2_economy_e2e.py --salvage-vectors-only` 退出 0，21,375 项装备 × 两个随机取值 = 42,750 项全部一致，SHA-256 `4a1811a89ae582a48d5b16f99bd3ff032f4ef30fcafd94ccfe191ad7054fbc2b`。初次扩展检查曾报整体对照不符，逐项诊断及原命令复跑均无法复现。早先一次 gameplay 检查也在既有的支线任务状态断言处失败；未修改该套件或放宽断言，最终同一候选按表中顺序重跑通过。上述结果并非宣称测试毫无间歇性，或未确认功能已通过。
