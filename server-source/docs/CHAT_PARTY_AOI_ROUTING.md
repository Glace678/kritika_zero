# Chat, Party 17-op & Town AOI/Movement Routing (Phase C1)

## 1. Chat Routing & `wire_v2` Gap Note
- Verified against `protocol_wire_v2_closed.json` and Flash `external/ChatProtocol.as`:
  - `ChatSystem` does **not** exist in `JFZR.exe`'s native `Apple::Protocol` table.
  - Flash `ChatProtocol.as` sends normal/party/guild/friend/whisper/raid/pvp chat through `ExternalInterface` (`BroadcastToSector`, `BroadcastToParty`, `BroadcastToGuild`, `BroadcastToFriend`, `BroadcastToPvpTeam`, `BroadcastToRaid`, `MessageToPlayer`) and receives `OnMessage`, `OnMessageFail`, `OnSendMessageFailed`, `BroadcastToWorld`.
  - **Only native wire chat opcodes confirmed in `wire_v2`**:
    - C2S `0xFE79` (65145) `ToServer::InventorySystem::UseMegaphone`: `tabCategory:int32, slotIndex:int16, message:wstring, designType:wstring`
    - S2C `0x4E4A` (20042) `FromServer::InventorySystem::BroadcastToWorld`: `ChannelName:wstring, PlayerId:wstring, Message:wstring, PremiumType:wstring, SenderVipStepType:int32`
- `org.jfzr.economy.ChatSync` supports `GLOBAL`, `VILLAGE`, `PARTY`, `GUILD`, `WHISPER`, and `MEGAPHONE` (`0xFE79 -> 0x4E4A`), with profanity masking, GFx markup escaping, length guard (<=120 code points / <=480 raw chars), sliding-window rate limits (4/5s normal, 6/5s whisper, 2/10s megaphone), target/party/guild lookup, and SQLite `chat_audit_log` persistence. No fabricated opcodes are claimed as original protocol for non-megaphone channels.

## 2. PartySystem 17 C2S Opcodes (`org.jfzr.party.PartyRuntimeService`)
| C2S | Name | S2C Reply / Push |
|---|---|---|
| `0x082F` (2095) | `RequestCreateParty` | `0x6E21` `CreatePartyResult` + `0x901F` `PartyInfoResult` |
| `0x22E3` (8931) | `ChangePartyEnterWaitingState` | `0x6C94` `ChangePartyEnterWaitingState` |
| `0x327F` (12927) | `Invite` | `0xE1DD` `Invite` |
| `0x4063` (16483) | `RequestMyPartyInfo` | `0x901F` `PartyInfoResult` |
| `0x4247` (16967) | `StartPartyEnterWaiting` | `0xBF48` + `0xD68F` (when all ready) |
| `0x4350` (17232) | `Accept` | `0x16FD` `Accept` + `0xF224` `Add` (or `0xAD82` `Cancel`) |
| `0x6ED8` (28376) | `RequestChangePartyInfo` | `0x8175` `ChangePartyInfoResult` + `0x901F` |
| `0x6FCB` (28619) | `RequestJoinParty` | `0x1C29` + `0x860F` (+ `0xF224` if autoAccept) |
| `0x77D2` (30674) | `AcceptJoinParty` | `0x519F` + `0xC167` (+ `0xF224` if accepted) |
| `0x8192` (33170) | `RequestPlayerListForInvite` | `0xFE29` `PlayerListForInviteResult` |
| `0x8674` (34420) | `Kick` | `0xA060` `Leave` (`IsKicked=true`) |
| `0x8712` (34578) | `ChangeLeader` | `0x3DD6` `SetLeader` |
| `0xA12B` (41259) | `CancelPartyEnterWaiting` | `0x79B2` `CancelPartyEnterWaiting` |
| `0xC01A` (49178) | `RequestPartyInfoList` | `0x1691` `PartyInfoListResult` |
| `0xC3A1` (50081) | `RequestPartyInfo` | `0x901F` `PartyInfoResult` |
| `0xEA01` (59905) | `StepInWarpGate` | `0x7B67` `StepInWarpGate` |
| `0xF0B6` (61622) | `Leave` | `0xA060` `Leave` (+ `0x3DD6` on leader transfer) |

- Additional S2C sync pushes: `0x05C5` (`MemberSyncPosition`), `0x56A4` (`MemberChangeVillage`).
- Note: nested element layouts for `Apple::PartyInfo` and `Apple::PlayerInfoForInvite` are marked `raw` in `kritika_protocol_structs.hpp`; sub-element fields inside `array` tags (`14652`) use deterministic private-server framing (`item_N`, type `4027`) pending sub-struct offset verification.

## 3. Town AOI & Movement Sync (`org.jfzr.net.aoi.VillagePositionStream`)
- Defaults enabled:
  - `-Djfzr.p14.aoi.enabled=true`
  - `-Djfzr.p14.aoi.unitsPerMetre=10.0` (override per calibrated map scale)
  - `-Djfzr.p9.aoi=true` via `VillagePositionStream.spatialAoiEnabled()`
- Wire opcodes (`Both` in `protocol_wire_v2_closed.json`):
  - `0x0F20` (3872) `StageSystem::VillagePositionSync`: existing coalesced 60/20/5 Hz update stream (`introduced` / `changed`)
  - `0x66DC` (26332) `ActionSystem::ActionSyncPacket`
  - `0xA8B2` (43186) `ActionSystem::PositionSyncPacket`
  - `0x1379` (4985) `ActionSystem::DirectionSyncPacket`
- Security: `onMovementUplink` rejects packets whose wire `Serial != sender.playerSerial()`, non-finite coordinates, inactive sessions, and cross-town/cross-sector/out-of-range peers (>90m * `unitsPerMetre`).

## 4. `@route-integrator` Wiring Summary
1. `GameHandler.java:70-71`: change `Boolean.getBoolean("jfzr.p9.aoi")` to `VillagePositionStream.spatialAoiEnabled()`.
2. Instantiate one `PartyRuntimeService partyService = new PartyRuntimeService(ctx);` per `GameContext`/`GameHandler` and call `ChatSync.setPartyResolver(partyService::memberIdsOf);`.
3. Route `ChatSync.OP_USE_MEGAPHONE` (`0xFE79`) to `ChatSync.handleUseMegaphone(ctx, session, packet, verifier)`.
4. Route `PartyModels.PARTY_C2S_OPCODES` (all 17 opcodes) to `partyService.handle(session, packet)` and call `partyService.onDisconnect(session)` in `onDisconnect`. Remove the 17 `PartySystem` exempt entries from `ClientUplinkTable.java:554-621` / `P12WaveRouter.java`.
5. Call `if (game.villagePositions != null && VillagePositionStream.isMovementUplink(packet.opcode())) { game.villagePositions.onMovementUplink(session, packet); }` on movement uplinks (`0x66DC`, `0xA8B2`, `0x1379`).
