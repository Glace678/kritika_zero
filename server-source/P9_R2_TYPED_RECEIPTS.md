# Phase 9 R2｜终局协议的验证边界和复核路径

本表面向维护者。先启用单机重平衡，再按需启用 -Phase9。普通网络路径在 GameHandler.handlePacket 最前面进入
Phase9GameplayRouter.handle，使用 Phase9Wire.supports 的全部 57 个键。分派函数内部的 12 项旧路径只是
复用既有业务，不是总支持数。会话仍必须已选角；R2 不能代替正式 Windows 客户端验收。

## 覆盖数字如何复查

* 提供的字段字典是 kritika-tier2-wire-schemas-v2，共 57 上行、66 下行、19 种嵌套类型。
  本次逐一按方向、系统、命令名、数值标识检查了 57 个入口。字典文件的 SHA-256：
  **3c3747c72a7ff877a411e37fc2854b75f66225444666c5c7ae63f13a55f785b5**。未把附件中的原始资产纳入仓库。
* Phase9EndgameAndWaterRegression 调用 Phase9RoundTwoRegression。在隔离 SQLite 库构造合法角色、
  岸边状态和可消费物品，测试分派、事务和重读（owner=1 的成功计数覆盖 57 个不同的入口），不是仅数枚举。
  56 条带应答的路径由独立的 Phase9BinaryVerifier 以小端 ByteBuffer 解到帧末；
  SaveForce 只保存，没有回包。56 条路径涉及 54 种不同的直接应答，不是 66 种推送全覆盖。
* 先验收 CRC 封套，再按类型解析。整数字段按小端；有符号约束由业务复核。数量和字节范围在读前检查，
  未读完的字节、重复键和非法枚举不得偷偷转成默认值。端序、容器类型、字段标签、宽窄字符串不能混用。
* roundtwo_tcp.py 通过真正的本地加密登录、建角、选角和正常教程，再查本人货架、商品统计、买方统计、
  分页列表并重登。phase9full.py 是 100 个独立的本机加密连接，不是 100 次调用同一个 Java 方法。
  完整 57 项的证据来自进程内分派和存盘，不能据此写成 57 项都已用图形客户端点过。

## 关键结构为何这样写

1. 以所有者提供的只读样本和字段表为准；样本 SHA-256：
   89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9。
   下列地址只用于核对该构建的字段证据。没有修改可执行文件或使用官方在线服务。
2. Soul 写入 0x00812820、对应读取 0x008139D0。显示接口另有字符串 SoulId，报文使用的是资源哈希、
   两个 OID、等级、已鉴定选项容器和状态位。资源哈希用 ItemHash.of（乘数 65599，0x00484090），
   不能误用报文标签哈希。SoulId/CrestId 由 ItemInfo 的 UsableInfo 参数关联资源表。
   CombineSoul 的分组嵌套数组按 item_second_i（0x020B4AB0）编号。
3. 卡片的成对记录和重抽列表分别见 0x020C4000、0x00506D10、0x020C1C00。纹章容器 0x020C0900、
   0x020C0950。灵魂新增、删除、鉴定、合成容器分别为 0x020C2060、0x020C20B0、0x020C2110、0x020C2160。
   不能把单个 Soul（0x020C0E70、0x020C0FE0、0x020C1110）当成另一层 map。
4. Force（0x015AD660）直接写对象，选项映射见 0x00813E60。混沌立方体
   （0x015AD830、0x014CEAE0）有索引与两类锁定位。原始表上实测 7 组原力解锁共 1300 万，
   21 组选项，5 个立方体；本地骰值取 MIDDLE 分段，不冒充线上概率复现。宠物探索直接写对象
   （0x015B2530、0x006E4D70）。
5. 市场日期字段 0x0161FE30、0x016201F0；普通统计 0x0161FF60 → 0x0161D4E0，
   依次为 f64/u32/u64/f64/u64。收购统计 0x01620090 → 0x0161D5F0，
   顺序为 u64/u32/f64/u32/f64/u64。分页 0x01620570、0x01620630 包含日期
   （0x00494CE0）和商品写入结构 0x0161D720。不要把紧跟着的读取函数 0x0161DBD0
   也算进报文。实测托管只开放未绑定的可堆叠材料，验证两个角色购买、撤回、数量和余额；
   不推导出任意装备词缀均可托管。
6. SoloRaidDirector 只对 RaidInfo 真实列出的区域激活；七种是本地辅助策略，不伪造队友、
   不发虚假通关包，绝非七类原生联机机关的画面或整周目实测。

## 入口与直接响应对照

I / L / H 为 32 / 64 / 16 位；B 为布尔，W 为计数并带终止符的 UTF-16LE，S 为计数字节串。
O 为 OID 列表，M 为嵌套 OID 分组，T / F 为材料轨迹 / 饲料，A 为选项映射，P 为槽位映射，
X 为饵位。短签名不含公共帧头和尾部校验。容器没有固定有效载荷长度。具体以 Phase9Wire.java 为准。

| 模块 | 上行 | 命令 | 短签名 | 直接响应 |
|---|---|---|---|---|
| Collection | 0x544F | CardLevelUp | WI | 0xEFE9 CardLevelUp |
| Collection | 0xE292 | ChangeAppearance | B | 0x7E74 ChangeAppearance |
| Collection | 0x70F6 | CheckAppearanceChangeSlotExpired | 空 | 0x3E7F CheckAppearanceChangeSlotExpired |
| Collection | 0x24FC | CombineSoul | M | 0xE795 CombineSoul |
| Collection | 0x1CDC | DecisionAllCard | I | 0xEBB3 DecisionAllCard |
| Collection | 0x9077 | DecisionCard | L | 0x59CC DecisionCard |
| Collection | 0xF3B8 | DisassembleAllCard | I | 0x9E36 DisassembleAllCard |
| Collection | 0x9510 | DisassembleCard | WI | 0x7D12 DisassembleCard |
| Collection | 0x3913 | DisassembleSoul | O | 0xF340 DisassembleSoul |
| Collection | 0x2267 | EnhanceCrestItem | TW | 0x6AE5 EnhanceCrestItem |
| Collection | 0x0BA8 | EnhanceSoul | L | 0xE932 EnhanceSoul |
| Collection | 0x4C4B | EquipSoul | L | 0x1AD1 EquipSoul |
| Collection | 0xAA10 | GrowthCrest | WII | 0x1AA4 GrowthCrest |
| Collection | 0x70E6 | GrowthResetCrest | W | 0xAD16 GrowthResetCrest |
| Collection | 0x632F | IdentifySoul | OB | 0xF460 IdentifySoul |
| Collection | 0x7151 | MakeCard | WI | 0x1DF1 MakeCard |
| Collection | 0xB7E4 | MakeCrestItem | WIWI | 0x2F0B MakeCrestItem |
| Collection | 0x135B | MakeRandomCard | WI | 0x9888 MakeRandomCard |
| Collection | 0x12A6 | MarkingItemCollection | WB | 0x16D2 MarkingItemCollection |
| Collection | 0xB5E2 | RedrawCard | L | 0xC5C5 RedrawCard |
| Collection | 0xE9F1 | RegisterAppearanceChangeSlot | WI | 0x73DA RegisterAppearanceChangeSlot |
| Collection | 0x31E4 | RegisterAppearanceChangeSlotByUseItem | I | 0xE5EA RegisterAppearanceChangeSlotByUseItem |
| Collection | 0xE990 | RegisterItemCollection | WWWWII | 0x39E2 RegisterItemCollection |
| Collection | 0x38E8 | RequestNpcSummonCollectionReward | BW | 0xCBDD RequestNpcSummonCollectionReward |
| Collection | 0x9D6A | UnequipSoul | L | 0x1460 UnequipSoul |
| Collection | 0x9631 | UseAppearanceChangeItem | I | 0xC085 UseAppearanceChangeItem |
| Collection | 0x4FBB | UseCardItem | II | 0x6FF0 UseCardItem |
| Collection | 0x5B01 | UseCrestItem | I | 0x7B99 UseCrestItem |
| Collection | 0x4496 | UseSoulStone | II | 0xD47C UseSoulStone |
| Fishing | 0x402B | CancelFishing | 空 | 0x4F35 CancelFishingResult |
| Fishing | 0xCB98 | CancelPrepareFishing | 空 | 0x5D21 CancelPrepareFishingResult |
| Fishing | 0x1893 | CatchingFish | 空 | 0x92AD CatchingFishResult |
| Fishing | 0x5A69 | PrepareFishing | 空 | 0x99D6 PrepareFishingResult |
| Fishing | 0x3C1B | StartFishing | XIB | 0x7899 StartFishingResult |
| Force | 0xD652 | ActiveCube | IIB | 0x1306 ActiveCubeResult |
| Force | 0x1192 | ChangeForce | II | 0xE3FD ChangeForce |
| Force | 0x389B | EnhanceTolerance | I | 0xAE3A EnhanceTolerance |
| Force | 0xE6AA | SaveForce | I | 单向保存 |
| Force | 0x1259 | UnlockForce | I | 0xA342 UnlockForce |
| Market | 0x3356 | BuyProduct | LH | 0x5380 BuyProduct |
| Market | 0x7373 | RegisterProduct | SIILII | 0x2887 RegisterProduct |
| Market | 0xB1CA | RequestBuyProductInfo | I | 0x2FAA RequestBuyProductInfo |
| Market | 0x3894 | RequestMyProductList | 空 | 0x930F RequestMyProductList |
| Market | 0x5D37 | RequestProductInfo | II | 0x6D87 RequestProductInfo |
| Market | 0x4498 | RequestProductList | IISIIIIISIAB | 0x004F RequestProductList |
| Market | 0x9E6C | UnregisterProduct | L | 0xE8AD UnregisterProduct |
| Petition | 0x54C1 | CompletePetExplore | IP | 0x9FD5 SyncExplorePet |
| Petition | 0xDF8A | DeletePetStorage | LB | 0x911E DeletePetStorage |
| Petition | 0xCCEF | ExplorePet | IIB | 0x9FD5 SyncExplorePet |
| Petition | 0xC50F | RequestSendPetition | WWI | 0x48CE RequestSendPetition |
| Plant | 0xFCA0 | GetCollectionReward | I | 0xBBD2 GetCollectionReward |
| Plant | 0xB4D4 | GiveFood | FI | 0xAC03 GiveFood |
| Plant | 0x4C03 | RecieveReward | I | 0x044B RecieveReward |
| Plant | 0xC84E | Remove | I | 0x4D7B Remove |
| Plant | 0xF077 | Revive | III | 0xB928 Revive |
| Plant | 0x848B | SummonObject | W | 0x9EDB SummonObject |
| Plant | 0x0C24 | UnsummonObject | I | 0x4D7B Remove |

以下下行不在“57 项请求应答配对”的断言内，不能从该组结果推断其原生行为：

- 0x08E5 ChangeSoulEquipSets
- 0x5C06 ContinueFishingResult
- 0x822A SyncSoulAccountInfo
- 0x9912 UpdatePetStorage
- 0x9FB5 SyncItemCollectionInfo
- 0xA9EC SummonNpcCollectCountsChanged
- 0xBDC2 OnChangeFeverMode
- 0xC911 SyncAccountInfo
- 0xE093 SyncAppearanceChangeCollectionInfo
- 0xE0D0 SyncPowerOfChaos
- 0xE772 SyncTolerance
- 0xF512 SyncPlantInfos
