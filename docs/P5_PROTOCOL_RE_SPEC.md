# Phase 5 (S03) 协议互操作逆向闭环与防御性解析器鲁棒性审计报告

- **审计日期**：`2026-12-09`
- **负责子代理**：`S03 (Proto-Reverser)`
- **合规边界**：100% 纯只读本地 PE32/RTTI/Capstone 互操作性序列化研究 + 进程内/`127.0.0.1` 本地回环防御性解析器鲁棒性验证（零二进制修改、零外部网络访问、零攻击载荷）。
- **统一挂载入口**：`org.jfzr.feature.p5.P5ProtocolRouter::handle(GameContext context, Session session, Packet packet)`（与 `OpcodeDispatcher.registerExtensionRouter` 函数式接口签名 1:1 匹配）。

## 1. 只读二进制基线与 `AllM::Serializer` 虚表映射

- **`JFZR.exe`**：`/var/tmp/kritika_work/runtime/client_ref/JFZR.exe`
  - SHA-256：`89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9`
  - ImageBase：`0x00400000`，`.text` 段范围：`0x00401000 .. 0x02440C00`
- **`allmCommonDLL_NoOpt.dll`**：`/var/tmp/kritika_work/zero_ref/kritika_test/allmCommonDLL_NoOpt.dll`
  - SHA-256：`877e621b0317bd38c9688f8f001abfa8ef0379b270a820f21fe6d0dabe292afd`
  - ImageBase：`0x10000000`
  - `AllM::Serializer::BinaryStreamWriter`：TypeDescriptor `0x100CC140`，COL `0x100B57E0`，VTable `0x100AEEBC`
  - `AllM::Serializer::BinaryStreamReader`：TypeDescriptor `0x100CC174`，COL `0x100B584C`，VTable `0x100AEF54`

| Writer VTable 偏移 | 函数 VA (`allmCommonDLL_NoOpt.dll`) | 线协议类型 | 字节编码规范 |
| :--- | :--- | :--- | :--- |
| `+0x18` | `0x10059850` | `begin_struct` | 结构体起始标记（不占独立标量体字节） |
| `+0x1C` | `0x10059780` | `wstring` | `u16_le(len + 1) + UTF-16LE(len * 2) + 0x0000` |
| `+0x20` | `0x10059760` | `string` | `u16_le(len + 1) + ASCII/MBCS + 0x00` |
| `+0x24` | `0x1005C3E0` | `wcstr_len` | `wcstr_len` |
| `+0x28` | `0x10059860` | `serializable_object` | `u16_le(hash16(fieldName)) + u16_le(hash16(typeName)) + 子字段序列` |
| `+0x2C` | `0x1005C710` | `cstr` | `cstr` |
| `+0x30` | `0x1005C300` | `wcstr` | `wcstr` |
| `+0x34` | `0x10059910` | `vec2f` | `vec2f` |
| `+0x38` | `0x10059950` | `vec4f` | `vec4f` |
| `+0x3C` | `0x10059950` | `quat` | `quat` |
| `+0x40` | `0x10059930` | `vec3f` | `3 × IEEE-754 float32_le (12B)` |
| `+0x44` | `0x10059910` | `vec2f_alt` | `vec2f_alt` |
| `+0x48` | `0x100598D0` | `f32` | `IEEE-754 float32_le (4B)` |
| `+0x4C` | `0x100598F0` | `f64` | `IEEE-754 float64_le (8B)` |
| `+0x50` | `0x100598F0` | `u64` | `uint64_le (8B)` |
| `+0x54` | `0x100598F0` | `i64` | `int64_le (8B)` |
| `+0x58` | `0x100598D0` | `u32` | `uint32_le (4B)` |
| `+0x5C` | `0x100598D0` | `i32` | `int32_le (4B)` |
| `+0x60` | `0x100598B0` | `u16` | `uint16_le (2B)` |
| `+0x64` | `0x100598B0` | `i16` | `int16_le (2B)` |
| `+0x68` | `0x10059890` | `u8` | `uint8 (1B)` |
| `+0x6C` | `0x10059890` | `i8` | `int8 (1B)` |
| `+0x70` | `0x10059890` | `bool8` | `uint8 (0x00 / 0x01, 1B)` |

## 2. 新增 12 个高价值 C2S 上行协议与 14 个配套 S2C 响应总表

| 编号 | 方向 | Opcode (Hex / Dec) | C++ RTTI 类名 | VTable VA | Writer VA | Reader VA | Opcode Init VA | 线协议字段序列 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `P5-01` | **C2S** | `0xC452` (`50258`) | `Apple::Protocol::ToServer::InventorySystem::RequestSetAutoConsumePetFood` | `0x025E6798` | `0x01472860` | `0x01477200` | `0x023B0190` | `PetFoodItemId:wstring` |
| `P5-01` | S2C | `0xE215` (`57877`) | `Apple::Protocol::FromServer::InventorySystem::RequestSetAutoConsumePetFood` | `0x0264E4CC` | `0x017DEE20` | `0x017E5390` | `0x023DE1C0` | `Result:u32` → `PetFoodItemId:wstring` |
| `P5-02` | **C2S** | `0x3213` (`12819`) | `Apple::Protocol::ToServer::InventorySystem::RequestItemLockState` | `0x025E639C` | `0x01473F60` | `0x01474000` | `0x023B0210` | `ItemLockInfo:object<Apple::ChangItemLockInfo>` → `IsItemLock:bool8` |
| `P5-02` | S2C | `0xECA2` (`60578`) | `Apple::Protocol::FromServer::InventorySystem::RequestItemLockStateResult` | `0x0264E040` | `0x017DEF90` | `0x017DEFD0` | `0x023DE280` | `Result:u32` |
| `P5-02` | S2C | `0xC652` (`50770`) | `Apple::Protocol::FromServer::InventorySystem::ItemLockStateChangeList` | `0x0264E994` | `0x017E2540` | `0x017E8760` | `0x023DE2C0` | `ItemLockInfos:vector<T> (tag=14652)` → `ItemLockStates:vector<T> (tag=14652)` |
| `P5-03` | **C2S** | `0x0F06` (`3846`) | `Apple::Protocol::ToServer::InventorySystem::GetAvatarQuickSlotList` | `0x025E68E8` | `0x01472CD0` | `0x01472D20` | `0x023B0790` | `PageIndex:i32` → `CountPerPage:i32` |
| `P5-03` | S2C | `0x0FBB` (`4027`) | `Apple::Protocol::FromServer::InventorySystem::GetAvatarQuickSlotList` | `0x0264EC28` | `0x017E2720` | `0x017F0800` | `0x023DE840` | `Result:u32` → `PageIndex:i32` → `CountPerPage:i32` → `Capacity:i32` → `AvatarQuickSlots:map<K,V> (tag=52878)` |
| `P5-04` | **C2S** | `0x2483` (`9347`) | `Apple::Protocol::ToServer::InventorySystem::RegistAvatarQuickSlot` | `0x025E6EF8` | `0x01475E50` | `0x01480B40` | `0x023B0750` | `Index:i32` → `RegistSlotInfos:vector<T> (tag=14652)` |
| `P5-04` | S2C | `0x9031` (`36913`) | `Apple::Protocol::FromServer::InventorySystem::RegistAvatarQuickSlot` | `0x0264E9CC` | `0x017E26C0` | `0x017E2F00` | `0x023DE800` | `Result:u32` → `Index:i32` → `RegistSerialInfos:map<K,V> (tag=52878)` |
| `P5-05` | **C2S** | `0x12A6` (`4774`) | `Apple::Protocol::ToServer::CollectionSystem::MarkingItemCollection` | `0x0266345C` | `0x020B07A0` | `0x020B2230` | `0x023F0460` | `CollectionId:wstring` → `IsBookMark:bool8` |
| `P5-05` | S2C | `0x16D2` (`5842`) | `Apple::Protocol::FromServer::CollectionSystem::MarkingItemCollection` | `0x026EA7B8` | `0x020C0B60` | `0x020C0BC0` | `0x023F0E20` | `Result:u32` → `IsBookMark:bool8` → `CollectionIdHash:u32` |
| `P5-06` | **C2S** | `0xF391` (`62353`) | `Apple::Protocol::ToServer::FriendSystem::RequestAddBlockingInfo` | `0x02683034` | `0x0208C960` | `0x0208F0E0` | `0x023EC300` | `CharacterName:wstring` |
| `P5-06` | S2C | `0x784B` (`30795`) | `Apple::Protocol::FromServer::FriendSystem::RequestAddBlockingInfo` | `0x0268327C` | `0x02095E00` | `0x02095E90` | `0x023ECCC0` | `Result:u32` → `BlockingInfo:object<Apple::BlockingInfo>` |
| `P5-07` | **C2S** | `0x2A79` (`10873`) | `Apple::Protocol::ToServer::FriendSystem::RequestDeleteBlockingInfo` | `0x02683050` | `0x0208C9A0` | `0x0208F120` | `0x023EC340` | `CharacterName:wstring` |
| `P5-07` | S2C | `0x5379` (`21369`) | `Apple::Protocol::FromServer::FriendSystem::RequestDeleteBlockingInfo` | `0x02682DF0` | `0x02095400` | `0x02099820` | `0x023ECD00` | `Result:u32` → `CharacterName:wstring` |
| `P5-08` | **C2S** | `0xE95A` (`59738`) | `Apple::Protocol::ToServer::FriendSystem::RequestChangeMemo` | `0x02683018` | `0x0208C8D0` | `0x0208F090` | `0x023EC280` | `CharacterName:wstring` → `Memo:wstring` |
| `P5-08` | S2C | `0x798A` (`31114`) | `Apple::Protocol::FromServer::FriendSystem::RequestChangeMemo` | `0x02682E0C` | `0x02095450` | `0x02099920` | `0x023ECD80` | `Result:u32` → `CharacterName:wstring` → `Memo:wstring` |
| `P5-09` | **C2S** | `0xA1F5` (`41461`) | `Apple::Protocol::ToServer::BankSystem::PutGoldIntoBank` | `0x0251D3B0` | `0x015FD460` | `0x015FD4B0` | `0x023C7250` | `BankCategory:u32` → `Gold:u32` |
| `P5-09` | S2C | `0x36F4` (`14068`) | `Apple::Protocol::FromServer::BankSystem::PutGoldIntoBank` | `0x0251D4B8` | `0x01600130` | `0x016001C0` | `0x023C7750` | `Result:u32` → `BlockExpiration:date_time` |
| `P5-09` | S2C | `0x9566` (`38246`) | `Apple::Protocol::FromServer::BankSystem::SetBankGold` | `0x0251D560` | `0x015FFBA0` | `0x015FFBF0` | `0x023C75D0` | `BankCategory:u32` → `Gold:u32` |
| `P5-10` | **C2S** | `0xBD4D` (`48461`) | `Apple::Protocol::ToServer::BankSystem::TakeGoldOutOfBank` | `0x0251D3CC` | `0x015FD500` | `0x015FD550` | `0x023C7290` | `BankCategory:u32` → `Gold:u32` |
| `P5-10` | S2C | `0x6724` (`26404`) | `Apple::Protocol::FromServer::BankSystem::TakeGoldOutOfBank` | `0x0251D4D4` | `0x01600260` | `0x016002F0` | `0x023C7790` | `Result:u32` → `BlockExpiration:date_time` |
| `P5-10` | S2C | `0x9566` (`38246`) | `Apple::Protocol::FromServer::BankSystem::SetBankGold` | `0x0251D560` | `0x015FFBA0` | `0x015FFBF0` | `0x023C75D0` | `BankCategory:u32` → `Gold:u32` |
| `P5-11` | **C2S** | `0xC356` (`50006`) | `Apple::Protocol::ToServer::RankSystem::GetWorldBossInfo` | `0x0265078C` | `0x017F8690` | `0x017F86B0` | `0x023DFDA0` | `(empty 0B payload)` |
| `P5-11` | S2C | `0xD479` (`54393`) | `Apple::Protocol::FromServer::RankSystem::GetWorldBossInfo` | `0x02656AC8` | `0x01827B30` | `0x01827C70` | `0x023E2A90` | `Index:i32` → `Level:i32` → `Weakness:u32` → `Weakness2:u32` → `Hp:i64` → `DealtDamage:i64` → `FinishPlayer:object<Apple::WorldBossPlayerData>` → `StartTime:date_time` → `EndTime:date_time` |
| `P5-12` | **C2S** | `0x29DD` (`10717`) | `Apple::Protocol::ToServer::ActorSystem::PressInteractiveNpc` | `0x026516CC` | `0x017FF7D0` | `0x017FF810` | `0x023E03C0` | `Serial:u32` |
| `P5-12` | S2C | `0x64E7` (`25831`) | `Apple::Protocol::FromServer::ActorSystem::PressInteractiveNpc` | `0x026038A4` | `0x0157E3E0` | `0x0157E440` | `0x023B8D10` | `Result:u32` → `NpcSerial:u32` → `ActivateOwner:u32` |

## 3. 逐协议 RTTI / MD5 / 反汇编调用点详情与 SQLite 持久化映射

### P5-01 · `PetSystem` — Persist automatic pet food item consumption setting per character

- **SQLite 持久化落点**：`p5_pet_auto_food (character_id, pet_food_item_id, updated_at)`
- **C2S 上行 `0xC452` (`50258`)**：`Apple::Protocol::ToServer::InventorySystem::RequestSetAutoConsumePetFood`
  - Mangled RTTI：`.?AURequestSetAutoConsumePetFood@InventorySystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02E56008` | COL：`0x0280C2D0` | VTable：`0x025E6798`
  - MD5：`c057254a00f3fcc998f92f3d47061b24` (Literal `0x025EC6C0`, DigestInit `0x023B0170`, OpcodeInit `0x023B0190`, Accessor `0x01474B40`)
  - 字段 `[0]` `PetFoodItemId`：`wstring` @ CallSite `0x0147288E` (`vtable+0x1C`)
- **S2C 响应 `0xE215` (`57877`)**：`Apple::Protocol::FromServer::InventorySystem::RequestSetAutoConsumePetFood`
  - TypeDescriptor：`0x02F9CDE0` | COL：`0x02889074` | VTable：`0x0264E4CC` | Writer：`0x017DEE20` | Reader：`0x017E5390`
  - MD5：`eafb3eb516a984c53ff48ba17af31891` (Literal `0x0264F9C0`, OpcodeInit `0x023DE1C0`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x017DEE4E` (`vtable+0x58`)
  - 字段 `[1]` `PetFoodItemId`：`wstring` @ CallSite `0x017DEE60` (`vtable+0x1C`)

### P5-02 · `InventoryLockSystem` — Lock or unlock owned bag/equipped item instance and broadcast state delta

- **SQLite 持久化落点**：`p5_item_lock_state (character_id, oid_item, is_equipped, tap_index, slot_index, is_locked, lock_change_type, updated_at)`
- **C2S 上行 `0x3213` (`12819`)**：`Apple::Protocol::ToServer::InventorySystem::RequestItemLockState`
  - Mangled RTTI：`.?AURequestItemLockState@InventorySystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02E54F50` | COL：`0x0280B6D8` | VTable：`0x025E639C`
  - MD5：`3304c4ecb8aa75bb21fa8ef2f101ddd9` (Literal `0x025EC750`, DigestInit `0x023B01F0`, OpcodeInit `0x023B0210`, Accessor `0x01473EA0`)
  - 字段 `[0]` `ItemLockInfo`：`object<Apple::ChangItemLockInfo>` @ CallSite `0x01473FC4` (`vtable+0x28 (wrapper=0x025E5F40)`)
  - 字段 `[1]` `IsItemLock`：`bool8` @ CallSite `0x01473FE5` (`vtable+0x70`)
- **S2C 响应 `0xECA2` (`60578`)**：`Apple::Protocol::FromServer::InventorySystem::RequestItemLockStateResult`
  - TypeDescriptor：`0x02F9BFC8` | COL：`0x02888544` | VTable：`0x0264E040` | Writer：`0x017DEF90` | Reader：`0x017DEFD0`
  - MD5：`d86987c5e39c627ad69d530df6836c2e` (Literal `0x0264FA98`, OpcodeInit `0x023DE280`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x017DEFBE` (`vtable+0x58`)
- **S2C 响应 `0xC652` (`50770`)**：`Apple::Protocol::FromServer::InventorySystem::ItemLockStateChangeList`
  - TypeDescriptor：`0x02F9D578` | COL：`0x02889628` | VTable：`0x0264E994` | Writer：`0x017E2540` | Reader：`0x017E8760`
  - MD5：`ffd1c4a85f819f4464ccc6c38f003f06` (Literal `0x0264FAE0`, OpcodeInit `0x023DE2C0`)
  - 字段 `[0]` `ItemLockInfos`：`vector(typeTag=14652):.?AV?$ContainerSerialize@V?$vector@UChangItemLockInfo@Apple@@V?$allocator@UChangItemLockInfo@Apple@@@std@@@std@@@PrivateFlat@Serializer@AllM@@` @ CallSite `0x017E2569` (`helper@0x01474370`)
  - 字段 `[1]` `ItemLockStates`：`vector(typeTag=14652):.?AV?$ContainerSerialize@V?$vector@UChangeItemLockState@Apple@@V?$allocator@UChangeItemLockState@Apple@@@std@@@std@@@PrivateFlat@Serializer@AllM@@` @ CallSite `0x017E2579` (`helper@0x017E16B0`)

### P5-03 · `AvatarWardrobeSystem` — Paginated query of saved avatar quick-change wardrobe presets

- **SQLite 持久化落点**：`p5_avatar_quick_slots` 分页聚合查询 (`map<i32, map<i32, u64>>`)
- **C2S 上行 `0x0F06` (`3846`)**：`Apple::Protocol::ToServer::InventorySystem::GetAvatarQuickSlotList`
  - Mangled RTTI：`.?AUGetAvatarQuickSlotList@InventorySystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02E563B0` | COL：`0x0280C6C0` | VTable：`0x025E68E8`
  - MD5：`b36611f92166e810100a94c019acdb1f` (Literal `0x025ECD80`, DigestInit `0x023B0770`, OpcodeInit `0x023B0790`, Accessor `0x01474CC0`)
  - 字段 `[0]` `PageIndex`：`i32` @ CallSite `0x01472CFE` (`vtable+0x5C`)
  - 字段 `[1]` `CountPerPage`：`i32` @ CallSite `0x01472D10` (`vtable+0x5C`)
- **S2C 响应 `0x0FBB` (`4027`)**：`Apple::Protocol::FromServer::InventorySystem::GetAvatarQuickSlotList`
  - TypeDescriptor：`0x02F9DF90` | COL：`0x02889BE8` | VTable：`0x0264EC28` | Writer：`0x017E2720` | Reader：`0x017F0800`
  - MD5：`da363c44189365435ab1f697577b011b` (Literal `0x02650110`, OpcodeInit `0x023DE840`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x017E274E` (`vtable+0x58`)
  - 字段 `[1]` `PageIndex`：`i32` @ CallSite `0x017E2760` (`vtable+0x5C`)
  - 字段 `[2]` `CountPerPage`：`i32` @ CallSite `0x017E2772` (`vtable+0x5C`)
  - 字段 `[3]` `Capacity`：`i32` @ CallSite `0x017E2784` (`vtable+0x5C`)
  - 字段 `[4]` `AvatarQuickSlots`：`map(typeTag=52878):.?AV?$KeyedContainerSerialize@V?$map@HV?$map@H_KU?$less@H@std@@V?$allocator@U?$pair@$$CBH_K@std@@@2@@std@@U?$less@H@2@V?$allocator@U?$pair@$$CBHV?$map@H_KU?$less@H@std@@V?$allocator@U?$pair@$$CBH_K@std@@@2@@std@@@std@@@2@@std@@@PrivateFlat@Serializer@AllM@` @ CallSite `0x017E2791` (`helper@0x006E7430`)

### P5-04 · `AvatarWardrobeSystem` — Register avatar quick-change preset slots from owned inventory items

- **SQLite 持久化落点**：`p5_avatar_quick_slots (character_id, preset_index, equip_part, item_serial, bag_slot, updated_at)` 事务写入/清除
- **C2S 上行 `0x2483` (`9347`)**：`Apple::Protocol::ToServer::InventorySystem::RegistAvatarQuickSlot`
  - Mangled RTTI：`.?AURegistAvatarQuickSlot@InventorySystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02E574A0` | COL：`0x0280D3AC` | VTable：`0x025E6EF8`
  - MD5：`6c76e721e0b2bfcc0c9baac5151a51f1` (Literal `0x025ECD38`, DigestInit `0x023B0730`, OpcodeInit `0x023B0750`, Accessor `0x0147BFE0`)
  - 字段 `[0]` `Index`：`i32` @ CallSite `0x01475E7E` (`vtable+0x5C`)
  - 字段 `[1]` `RegistSlotInfos`：`vector(typeTag=14652):.?AV?$ContainerSerialize@V?$vector@U?$pair@HH@std@@V?$allocator@U?$pair@HH@std@@@2@@std@@@PrivateFlat@Serializer@AllM@@` @ CallSite `0x01475E8B` (`helper@0x007E90B0`)
- **S2C 响应 `0x9031` (`36913`)**：`Apple::Protocol::FromServer::InventorySystem::RegistAvatarQuickSlot`
  - TypeDescriptor：`0x02F9D618` | COL：`0x028896C8` | VTable：`0x0264E9CC` | Writer：`0x017E26C0` | Reader：`0x017E2F00`
  - MD5：`4aac032786ecd5cab4db814a30af8a8b` (Literal `0x026500C8`, OpcodeInit `0x023DE800`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x017E26EE` (`vtable+0x58`)
  - 字段 `[1]` `Index`：`i32` @ CallSite `0x017E2700` (`vtable+0x5C`)
  - 字段 `[2]` `RegistSerialInfos`：`map(typeTag=52878):.?AV?$KeyedContainerSerialize@V?$map@H_KU?$less@H@std@@V?$allocator@U?$pair@$$CBH_K@std@@@2@@std@@@PrivateFlat@Serializer@AllM@@` @ CallSite `0x017E270D` (`helper@0x006EA910`)

### P5-05 · `CollectionSystem` — Bookmark or unbookmark item collection entry for account catalog tracking

- **SQLite 持久化落点**：`p5_collection_bookmarks (character_id, collection_id, collection_hash, is_bookmarked, updated_at)`
- **C2S 上行 `0x12A6` (`4774`)**：`Apple::Protocol::ToServer::CollectionSystem::MarkingItemCollection`
  - Mangled RTTI：`.?AUMarkingItemCollection@CollectionSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02FD35E0` | COL：`0x028A6B08` | VTable：`0x0266345C`
  - MD5：`bb4b6c74207692cc68418c04dccc3ee8` (Literal `0x026EA538`, DigestInit `0x023F0440`, OpcodeInit `0x023F0460`, Accessor `0x018F6DC0`)
  - 字段 `[0]` `CollectionId`：`wstring` @ CallSite `0x020B07CE` (`vtable+0x1C`)
  - 字段 `[1]` `IsBookMark`：`bool8` @ CallSite `0x020B07E1` (`vtable+0x70`)
- **S2C 响应 `0x16D2` (`5842`)**：`Apple::Protocol::FromServer::CollectionSystem::MarkingItemCollection`
  - TypeDescriptor：`0x02FD61A0` | COL：`0x02925C28` | VTable：`0x026EA7B8` | Writer：`0x020C0B60` | Reader：`0x020C0BC0`
  - MD5：`3b3f1be389af63926f0320b676dec5ea` (Literal `0x026EB870`, OpcodeInit `0x023F0E20`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x020C0B8E` (`vtable+0x58`)
  - 字段 `[1]` `IsBookMark`：`bool8` @ CallSite `0x020C0BA1` (`vtable+0x70`)
  - 字段 `[2]` `CollectionIdHash`：`u32` @ CallSite `0x020C0BB3` (`vtable+0x58`)

### P5-06 · `FriendSocialSystem` — Add target character to persistent social blocklist and return BlockingInfo struct

- **SQLite 持久化落点**：`p5_social_block_list` 写入并关联 `game_character` + `class_template` 返回完整 `Apple::BlockingInfo`
- **C2S 上行 `0xF391` (`62353`)**：`Apple::Protocol::ToServer::FriendSystem::RequestAddBlockingInfo`
  - Mangled RTTI：`.?AURequestAddBlockingInfo@FriendSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x03010F20` | COL：`0x028C7660` | VTable：`0x02683034`
  - MD5：`2196ef5ec15128b1c110781f6b3ddd36` (Literal `0x026E4648`, DigestInit `0x023EC2E0`, OpcodeInit `0x023EC300`, Accessor `0x01B50F60`)
  - 字段 `[0]` `CharacterName`：`wstring` @ CallSite `0x0208C98E` (`vtable+0x1C`)
- **S2C 响应 `0x784B` (`30795`)**：`Apple::Protocol::FromServer::FriendSystem::RequestAddBlockingInfo`
  - TypeDescriptor：`0x030115C8` | COL：`0x028C7D7C` | VTable：`0x0268327C` | Writer：`0x02095E00` | Reader：`0x02095E90`
  - MD5：`ea397a66994a98f6dce0d398d007ddea` (Literal `0x026E5838`, OpcodeInit `0x023ECCC0`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x02095E50` (`vtable+0x58`)
  - 字段 `[1]` `BlockingInfo`：`object<Apple::BlockingInfo>` @ CallSite `0x02095E76` (`vtable+0x28 (wrapper=0x024C6F38)`)

### P5-07 · `FriendSocialSystem` — Remove target character from persistent social blocklist

- **SQLite 持久化落点**：`p5_social_block_list` 按 `(character_id, target_name)` 精确移除
- **C2S 上行 `0x2A79` (`10873`)**：`Apple::Protocol::ToServer::FriendSystem::RequestDeleteBlockingInfo`
  - Mangled RTTI：`.?AURequestDeleteBlockingInfo@FriendSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x03010F70` | COL：`0x028C76B0` | VTable：`0x02683050`
  - MD5：`c4159b623ed19014f5329ece99f80b28` (Literal `0x026E4690`, DigestInit `0x023EC320`, OpcodeInit `0x023EC340`, Accessor `0x01B50F80`)
  - 字段 `[0]` `CharacterName`：`wstring` @ CallSite `0x0208C9CE` (`vtable+0x1C`)
- **S2C 响应 `0x5379` (`21369`)**：`Apple::Protocol::FromServer::FriendSystem::RequestDeleteBlockingInfo`
  - TypeDescriptor：`0x03010888` | COL：`0x028C6FBC` | VTable：`0x02682DF0` | Writer：`0x02095400` | Reader：`0x02099820`
  - MD5：`580e87af534942b1b1cf81f54600550c` (Literal `0x026E5880`, OpcodeInit `0x023ECD00`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x0209542E` (`vtable+0x58`)
  - 字段 `[1]` `CharacterName`：`wstring` @ CallSite `0x02095440` (`vtable+0x1C`)

### P5-08 · `FriendSocialSystem` — Update persistent social memo on friend or blocked character entry

- **SQLite 持久化落点**：`p5_social_memos` 幂等更新并同步 `p5_social_block_list.memo`
- **C2S 上行 `0xE95A` (`59738`)**：`Apple::Protocol::ToServer::FriendSystem::RequestChangeMemo`
  - Mangled RTTI：`.?AURequestChangeMemo@FriendSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x03010ED8` | COL：`0x028C7610` | VTable：`0x02683018`
  - MD5：`eea049d256c1bcf055e2ef4793db6fe4` (Literal `0x026E45B8`, DigestInit `0x023EC260`, OpcodeInit `0x023EC280`, Accessor `0x01B50F40`)
  - 字段 `[0]` `CharacterName`：`wstring` @ CallSite `0x0208C8FE` (`vtable+0x1C`)
  - 字段 `[1]` `Memo`：`wstring` @ CallSite `0x0208C910` (`vtable+0x1C`)
- **S2C 响应 `0x798A` (`31114`)**：`Apple::Protocol::FromServer::FriendSystem::RequestChangeMemo`
  - TypeDescriptor：`0x030108D8` | COL：`0x028C700C` | VTable：`0x02682E0C` | Writer：`0x02095450` | Reader：`0x02099920`
  - MD5：`ab88b6c8a4e9786ab6f6842b11b247a7` (Literal `0x026E5910`, OpcodeInit `0x023ECD80`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x0209547E` (`vtable+0x58`)
  - 字段 `[1]` `CharacterName`：`wstring` @ CallSite `0x02095490` (`vtable+0x1C`)
  - 字段 `[2]` `Memo`：`wstring` @ CallSite `0x020954A2` (`vtable+0x1C`)

### P5-09 · `BankVaultSystem` — Atomically deposit character wallet gold into character bank vault category

- **SQLite 持久化落点**：`game_character.gold` 扣减 + `p5_bank_gold` 增加（单事务防下溢/防 `2,000,000,000` 溢出 + `SetBankGold` + `GoldSender`）
- **C2S 上行 `0xA1F5` (`41461`)**：`Apple::Protocol::ToServer::BankSystem::PutGoldIntoBank`
  - Mangled RTTI：`.?AUPutGoldIntoBank@BankSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02D615D0` | COL：`0x02791158` | VTable：`0x0251D3B0`
  - MD5：`67d92c5dbbb75a46b291990895329d37` (Literal `0x02614258`, DigestInit `0x023C7230`, OpcodeInit `0x023C7250`, Accessor `0x00B39EC0`)
  - 字段 `[0]` `BankCategory`：`u32` @ CallSite `0x015FD48E` (`vtable+0x58`)
  - 字段 `[1]` `Gold`：`u32` @ CallSite `0x015FD4A0` (`vtable+0x58`)
- **S2C 响应 `0x36F4` (`14068`)**：`Apple::Protocol::FromServer::BankSystem::PutGoldIntoBank`
  - TypeDescriptor：`0x02D61930` | COL：`0x02791474` | VTable：`0x0251D4B8` | Writer：`0x01600130` | Reader：`0x016001C0`
  - MD5：`88a9b94842063760cdd9b37e33d87115` (Literal `0x02614868`, OpcodeInit `0x023C7750`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x01600180` (`vtable+0x58`)
  - 字段 `[1]` `BlockExpiration`：`date_time` @ CallSite `0x016001A6` (`vtable+0x28 (wrapper=0x0248BED8)`)
- **S2C 响应 `0x9566` (`38246`)**：`Apple::Protocol::FromServer::BankSystem::SetBankGold`
  - TypeDescriptor：`0x02D61AD8` | COL：`0x02791654` | VTable：`0x0251D560` | Writer：`0x015FFBA0` | Reader：`0x015FFBF0`
  - MD5：`80b25d23eb49aaa47590793c5fcb6523` (Literal `0x026146B8`, OpcodeInit `0x023C75D0`)
  - 字段 `[0]` `BankCategory`：`u32` @ CallSite `0x015FFBCE` (`vtable+0x58`)
  - 字段 `[1]` `Gold`：`u32` @ CallSite `0x015FFBE0` (`vtable+0x58`)

### P5-10 · `BankVaultSystem` — Atomically withdraw gold from character bank vault category into character wallet

- **SQLite 持久化落点**：`p5_bank_gold` 扣减 + `game_character.gold` 增加（单事务防下溢/防溢出 + `SetBankGold` + `GoldSender`）
- **C2S 上行 `0xBD4D` (`48461`)**：`Apple::Protocol::ToServer::BankSystem::TakeGoldOutOfBank`
  - Mangled RTTI：`.?AUTakeGoldOutOfBank@BankSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02D61618` | COL：`0x027911A8` | VTable：`0x0251D3CC`
  - MD5：`c52bca679f1eba08bb0d7526eef60e58` (Literal `0x026142A0`, DigestInit `0x023C7270`, OpcodeInit `0x023C7290`, Accessor `0x00B39EE0`)
  - 字段 `[0]` `BankCategory`：`u32` @ CallSite `0x015FD52E` (`vtable+0x58`)
  - 字段 `[1]` `Gold`：`u32` @ CallSite `0x015FD540` (`vtable+0x58`)
- **S2C 响应 `0x6724` (`26404`)**：`Apple::Protocol::FromServer::BankSystem::TakeGoldOutOfBank`
  - TypeDescriptor：`0x02D61978` | COL：`0x027914C4` | VTable：`0x0251D4D4` | Writer：`0x01600260` | Reader：`0x016002F0`
  - MD5：`19bc02b5f643e20afb10692e4772427c` (Literal `0x026148B0`, OpcodeInit `0x023C7790`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x016002B0` (`vtable+0x58`)
  - 字段 `[1]` `BlockExpiration`：`date_time` @ CallSite `0x016002D6` (`vtable+0x28 (wrapper=0x0248BED8)`)
- **S2C 响应 `0x9566` (`38246`)**：`Apple::Protocol::FromServer::BankSystem::SetBankGold`
  - TypeDescriptor：`0x02D61AD8` | COL：`0x02791654` | VTable：`0x0251D560` | Writer：`0x015FFBA0` | Reader：`0x015FFBF0`
  - MD5：`80b25d23eb49aaa47590793c5fcb6523` (Literal `0x026146B8`, OpcodeInit `0x023C75D0`)
  - 字段 `[0]` `BankCategory`：`u32` @ CallSite `0x015FFBCE` (`vtable+0x58`)
  - 字段 `[1]` `Gold`：`u32` @ CallSite `0x015FFBE0` (`vtable+0x58`)

### P5-11 · `WorldBossRankSystem` — Upgrade ClientUplinkTable disposition=0 WorldBoss arena/rank info query to full S2C reply

- **SQLite 持久化落点**：`p5_world_boss_state` + `p5_world_boss_contributions`（补齐 `ClientUplinkTable` 中 `disposition=0` 的 `GetWorldBossInfo`）
- **C2S 上行 `0xC356` (`50006`)**：`Apple::Protocol::ToServer::RankSystem::GetWorldBossInfo`
  - Mangled RTTI：`.?AUGetWorldBossInfo@RankSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02F9FBD0` | COL：`0x0288ABB8` | VTable：`0x0265078C`
  - MD5：`4f1efd9b3147e8c55c80f5131485edf3` (Literal `0x026512B0`, DigestInit `0x023DFD80`, OpcodeInit `0x023DFDA0`, Accessor `0x017F8F10`)
  - 字段：空包体（0B 原始体 / 3B 含 `[seq_u8, crc16_hi, crc16_lo]` 校验尾帧）
- **S2C 响应 `0xD479` (`54393`)**：`Apple::Protocol::FromServer::RankSystem::GetWorldBossInfo`
  - TypeDescriptor：`0x02FAE918` | COL：`0x02893B2C` | VTable：`0x02656AC8` | Writer：`0x01827B30` | Reader：`0x01827C70`
  - MD5：`adbef20386c9a6ef5c7f40910b85ed83` (Literal `0x02657480`, OpcodeInit `0x023E2A90`)
  - 字段 `[0]` `Index`：`i32` @ CallSite `0x01827B80` (`vtable+0x5C`)
  - 字段 `[1]` `Level`：`i32` @ CallSite `0x01827B92` (`vtable+0x5C`)
  - 字段 `[2]` `Weakness`：`u32` @ CallSite `0x01827BA4` (`vtable+0x58`)
  - 字段 `[3]` `Weakness2`：`u32` @ CallSite `0x01827BB6` (`vtable+0x58`)
  - 字段 `[4]` `Hp`：`i64` @ CallSite `0x01827BCC` (`vtable+0x54`)
  - 字段 `[5]` `DealtDamage`：`i64` @ CallSite `0x01827BE2` (`vtable+0x54`)
  - 字段 `[6]` `FinishPlayer`：`object<Apple::WorldBossPlayerData>` @ CallSite `0x01827C08` (`vtable+0x28 (wrapper=0x02656254)`)
  - 字段 `[7]` `StartTime`：`date_time` @ CallSite `0x01827C2E` (`vtable+0x28 (wrapper=0x0248BED8)`)
  - 字段 `[8]` `EndTime`：`date_time` @ CallSite `0x01827C54` (`vtable+0x28 (wrapper=0x0248BED8)`)

### P5-12 · `StageInteractiveNpcSystem` — Trigger and persist interactive dungeon/village NPC mechanism activation

- **SQLite 持久化落点**：`p5_stage_interactive_npcs (character_id, stage_id, npc_serial, activate_owner, press_count, updated_at)`
- **C2S 上行 `0x29DD` (`10717`)**：`Apple::Protocol::ToServer::ActorSystem::PressInteractiveNpc`
  - Mangled RTTI：`.?AUPressInteractiveNpc@ActorSystem@ToServer@Protocol@Apple@@`
  - TypeDescriptor：`0x02FA0E78` | COL：`0x0288B644` | VTable：`0x026516CC`
  - MD5：`20a8476de9b292045142cd5eb2d21ced` (Literal `0x026520D8`, DigestInit `0x023E03A0`, OpcodeInit `0x023E03C0`, Accessor `0x017FFF10`)
  - 字段 `[0]` `Serial`：`u32` @ CallSite `0x017FF7FE` (`vtable+0x58`)
- **S2C 响应 `0x64E7` (`25831`)**：`Apple::Protocol::FromServer::ActorSystem::PressInteractiveNpc`
  - TypeDescriptor：`0x02EB64F0` | COL：`0x0282F598` | VTable：`0x026038A4` | Writer：`0x0157E3E0` | Reader：`0x0157E440`
  - MD5：`809d35b0637048b9c8dd70d03694adb2` (Literal `0x02604640`, OpcodeInit `0x023B8D10`)
  - 字段 `[0]` `Result`：`u32` @ CallSite `0x0157E40E` (`vtable+0x58`)
  - 字段 `[1]` `NpcSerial`：`u32` @ CallSite `0x0157E420` (`vtable+0x58`)
  - 字段 `[2]` `ActivateOwner`：`u32` @ CallSite `0x0157E432` (`vtable+0x58`)

## 4. 共享嵌套 `ISerializable` 结构体 VA 与 `hash16` 类型标签表

| 结构体类名 | `hash16` TypeTag | TypeDescriptor VA | VTable VA | Writer VA | Reader VA | 子字段序列 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `Apple::DateTime` | `30425` (`0x76D9`) | `0x02C6D9D8` | `0x0248BED8` | `0x0041C580` | `0x0041C610` | `Ticks:u64`（自 `1400-01-01 00:00:00` UTC 起算的微秒计数，与 `NativeStructuredCodec` / `RoleProtocolDefaults` 严格一致） |

## 5. 单元测试与 58,048 帧防御性解析器鲁棒性实测结果

### 5.1 `P5ProtocolTest` 往返编解码、安全状态机与持久化单测

- **测试结果**：`PASS`（**173 项断言全部通过**）
- **覆盖维度**：
  1. 8 项 `OpcodeHash.hash16` 原生容器与嵌套结构体标签一致性校验；
  2. 12 个 C2S 上行协议在裸包体模式与 3 字节 `0x8005` 多项式 CRC-16 尾帧模式下的双向往返编解码及单比特篡改拦截；
  3. 16 类边界攻击拦截（`NULL_PAYLOAD`、超 `2048B` 包体、0 字节截断包、UTF-16LE 奇数截断/缺失 `0x0000` 终止符/孤立高低代理项/内嵌 `NUL` 控制字符/超大字符串长度前缀、`0xFFFFFFFF` 负数与 `0x7FFFFFFF` 超大数组计数预分配阻断、错误 `fieldTag`/`typeTag`、非法 `bool8`、尾部多余垃圾字节）；
  4. 未登录会话越权拦截、跨账号 `characterId` 伪造归属拦截，以及全部 12 条业务链路的 SQLite 持久化与事务回滚校验。

### 5.2 `p5_protocol_fuzzer.py` 58,048 帧防御性鲁棒性套件实测指标

| 指标项 | 实测值 | 验收标准 |
| :--- | :--- | :--- |
| 总测试帧数 (`total_frames_tested`) | **58,048** (`56,000` 进程内 + `2,048` `127.0.0.1` 回环 TCP) | `>= 50,000` |
| 未捕获异常 (`uncaught_exceptions`) | **0** | `0` |
| 内存溢出错误 (`out_of_memory_errors`) | **0** | `0` |
| 连接挂死 (`connection_hangs`) | **0** | `0` |
| `FrameCodec` 解码通过 / 干净拦截 | `48,062` / `7,938` | 全量无崩溃分流 |
| `P5DecodeGuard` 合法放行 / 畸形拦截 | `15,681` / `32,381` | 零超大数组分配 |
| 已认证路由执行 / 未认证乱序阻断 | `41,062` / `7,000` | 零未授权状态变更 |
| 总耗时 / 吞吐率 | `3,067 ms` (**18,926.6 frames/s**) | `-Xmx768m` 受限锁内完成 |
| JVM 峰值堆内存 (`peak_jvm_heap_mib`) | **66.06 MiB** | `< 768 MiB` |

#### `P5DecodeGuard` 畸形帧拦截分类统计

| 拦截码 (`RejectCode`) | 拦截帧数 |
| :--- | :--- |
| `UNSUPPORTED_OPCODE` | `11,742` |
| `TRUNCATED_FIELD` | `1,572` |
| `BAD_ENVELOPE_CHECKSUM` | `1,427` |
| `NEGATIVE_OR_OVERSIZED_CONTAINER` | `4,740` |
| `PAYLOAD_TOO_SHORT` | `2,679` |
| `PAYLOAD_TOO_LARGE` | `2,219` |
| `WRONG_TYPE_TAG` | `1,646` |
| `MALFORMED_UTF16` | `4,401` |
| `WRONG_FIELD_TAG` | `1,748` |
| `VALUE_OUT_OF_RANGE` | `2,904` |
| `EMBEDDED_NUL_OR_CONTROL` | `1,186` |
| `TRAILING_BYTES` | `1,254` |
| `OVERSIZED_STRING` | `1,121` |
