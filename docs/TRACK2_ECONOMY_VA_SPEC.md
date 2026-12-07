# Track 2：城镇经济与交互的验收台账（部分实现）
> **三期更新（固定基线 `3f2a927`）：** 以下为二期的历史验收台账，其中“商店回购选择器”和“邮件领取/删除报文”已不再是未核明项。三期从目标 PE 独立确认了 `Both::ShopSystem::RebuyItem (BF00)` 及 `1561` 列表、`3096/074C` 领取和 `28F6/E0D1` 删除，并增加 `E4E4` 锻造、`2845/9B5E` 普通鉴定、`D1E1/176E` 穿戴维修。当前字段、证据、未覆盖边界、测试输入与重跑步骤以 [三期经济验收说明](PHASE3_CRAFTING_AND_ECONOMY.md) 为准。二期套件的 `--implemented-only` 不取代三期 TCP 测试；默认模式仍对剩余三项（原生身上强化选择、原生分解、双客户端原生聊天）返回 2。

目标客户端 SHA-256：

`89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9`。

基线：`feat/astra-complete-server`，`d078b9ae43367afcfa4d98c9926284869150b008`。本文只针对本次指定的离线客户端与本地单人服务端。仅以正常本地角色验证功能；没有连接运营服务，没有使用真人账号/邮件，也没有进行 Windows 图形界面验收。

## 能复现的客户端显示链
下列四项通过目标可执行文件里的 RTTI → vtable → 类型 ID accessor → 静态初始化器 → 本版内置 digest 独立复核。类名哈希表仅用来交叉核对，不作为本版 opcode 的推测依据。地址皆为本版 32 位 PE 的 VA，不是文件偏移。

|消息全名|本版 ID|Serialize VA|Deserialize VA|类型 ID 初始化器|
|---|---:|---:|---:|---:|
|Apple::Protocol::ToServer::MailSystem::MailList|0xF150|0x01626D40|0x01626D60|0x023CC1B0|
|Apple::Protocol::FromServer::MailSystem::MailList|0x95D3|0x016298E0|0x0162A780|0x023CC4E0|
|Apple::Protocol::ToServer::MailSystem::MailContents|0x9CCC|0x01626D80|0x01626DC0|0x023CC1F0|
|Apple::Protocol::FromServer::MailSystem::MailContents|0xCB66|0x016293F0|0x01629480|0x023CC520|

其中显示对象 `Apple::MailHeader` 为 `0x01626040 / 0x016264C0`，`Apple::MailContents` 为 `0x01626210 / 0x01626C20`。前者是逐项标题、发件显示名、已读位及附件预览；后者携带信件、正文、三类币值、物品列表和发送日期。列表显示与正文使用不同结构，不能将列表条目当作完整附件。物品预览由数据库的物品定义、数量和绑定类型生成，不提前创建背包实例。真正的金币/道具领取另有事务。以上回包经过不依赖发送端代码的 TCP 客户端断言；实际 Windows 界面渲染未验收。

## 已实现及覆盖层次
|工作|实测到哪里|尚不能据此证明|
|---|---|---|
|穿戴强化|以当前角色真实穿戴槽和数据库映射选中实例；事务验证绑定石、强化费和物品状态。同一副本后角色保持武器在身上，面板攻击从 109 变为 111；通过已提交结果的内嵌会话，实际读取了装备刷新、本人攻击 111 和城镇战力三个即时输出帧。背包强化旧 TCP 路径保持通过。|原 Windows 控件是否支持直接选择身上的格子，以及实时收到的客户端面板。|
|装备分解|读取安装资源的四份 Lua，解析价格表和费率/规则，根据 SQLite 配方为精确实例结算。批量命令在一个 `BEGIN IMMEDIATE` 中清实例与状态、扣金币、发材料；单人额外绑石。失败回滚。验证中既有副本实际掉落，也有单独标注的合成夹具。|原生分解按钮、结果/完成通知。|
|商店回购|真实 TCP 卖出后立即产生角色/商人名下的受限条目。用相同价格回购，保留原完整装备的实例、强化、耐久、附加属性及祝福；拒绝他人和不匹配的商人。对拆分堆叠分配新实例；角色库存中序号已被复用时不会重号。|原生回购选择器/购买类型和相应 UI 列表。|
|里程碑邮件|3/10/30 级幂等补给。真实本地 TCP 通关达到第一个里程碑后能列出、打开、读到金币与绑定石。并发领取仅成功一次；删信后不会反复补发。|客户端领取/删除按钮的完整请求结果链；未向真正玩家发送邮件。|
|区域聊天|服务端身份核验、昵称来自选中角色，长度/字符校验，5 秒至多 4 条；发送与送达时复核场景。两个合成会话的内嵌频道实测同村可达、异村与同名不同副本房间不可达。|两个真正客户端的原生聊天输入和回显；内嵌频道不是 TCP 聊天验收。|
|跨平台公式|优先加载本机 Lua 5.4；缺库时真实解析、执行两份脚本后与 Java 核对全部 17,781 项。强制无 DLL 路径和系统原生库一致；改动测试副本的公式系数会触发失败。|未在 Windows 11 本机运行。|

### 分解公式数值对照
在真实 Lua 5.4 独立执行 `PriceTable.lua`、`GetPrice.lua`、`GetDisassembleFee.lua`、`GetDisassembleOutputId.lua`；对 21,375 组可分解装备定义，分别用固定随机取值 0.0125、0.9375，以相同的正整数金币规则比较返回配方键和手续费。42,750/42,750 个输出一致，没有任何一方拒绝，对照文本 SHA-256 `4a1811a89ae582a48d5b16f99bd3ff032f4ef30fcafd94ccfe191ad7054fbc2b`。同一套件加 `--salvage-vectors-only` 可以从原始安装资源和数据库重跑这 42,750 个输出（需要可用 Lua 5.4 动态库）；不同资源版本项数可能变化。这不是分布统计，也不是每个实际客户端操作都通过。价格/强化两套后端对应 17,781 项的共同 SHA-256 是 `b44d97fa2aa615880e5da8432527818a9fc3939cae32906a615742f574700d0d`。

## 未核明项，禁止猜测
- 客户端常规强化控件查询背包来源位置；没有证据将背包的空格或特殊负数解释成身上正在穿的装备。不能凭“这个槽没有背包物品”转而操作武器。
- `ItemTransformSystem::Disassembly` 和 `OnDisassemblyFinished` 名称存在，但名称不等于单件/批量布局与结果时序已验证。客户端另有收藏卡、灵魂等不相关分解功能，不混用。
- 商店存在 `AddRebuyList`，不能据此虚构独立的回购请求。聊天也不能凭单独出现的 `ChatCryptor` 推断房间/城镇传输层。上述入口在映射可信前不会对猜测的报文执行交易、发奖或广播。
- 新套件支持 `--implemented-only`，明确区分原有 TCP 业务、服务层事务、内嵌会话和本版未验收路径。默认必须在上述五项仍缺时以非零退出，不使用夹具绕过原生验收。依赖资料不入仓。不推未达标的 PR。

## 本地重跑
使用隔离的 `$WORK`、已校验的资源根、可用的 Java 21+ 构建工具；黄金 legacy 探针另用支持其 class 版本的 Java 25。先构建，然后复测：
```sh
python server-source/test.py --require-probes --resource-root "$WORK/runtime/Resource" --build-dir "$WORK/build"
python server-source/tools/track2_economy_e2e.py --jar "$WORK/build/server.jar" --db "$WORK/runtime/jfzr.db" --resource-root "$WORK/runtime/Resource" --client-overlay "$WORK/local-client-overlay" --work-dir "$WORK/track2-full"
```
`local-client-overlay` 是 owner 自有安装所用的独立离线公式覆层（包含 `Resource/Common/Script/Formula` 下的两个脚本；具体以 `check_client_formulas.py` 读取路径为准）。原版 `gameplay_e2e.py`、`concurrency_e2e.py`、`systems_and_balance_e2e.py` 分配独立临时目录、只连回环地址。不要对正在玩的数据库或正式服务运行测试。回归汇总只报告退出状态、可验证的服务错误和关键断言，不包含账户/资产。

### 本次退出状态
`test.py --require-probes`：退出 0，在 Java 25 下 18/18 的输出和进程退出状态与原版相等（含原版规定的一项非零）。`gameplay_e2e.py`、`concurrency_e2e.py`、`systems_and_balance_e2e.py` 均退出 0，三次服务日志均无错误。`track2_economy_e2e.py --implemented-only` 退出 0；默认完整模式退出 **2**，两种模式下服务日志均无错误。可复现的 `--salvage-vectors-only` 退出 0。
