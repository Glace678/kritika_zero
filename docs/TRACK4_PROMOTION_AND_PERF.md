# Track 4: promotion, safe scheduling and stage loading

Pinned server base: `d078b9ae43367afcfa4d98c9926284869150b008`. The client was inspected as a file; no binary, game assets, database, packet captures, real-account records or client modifications are included. All active tests used private synthetic roles and encrypted TCP on loopback only.

## Actual promotion population and behavior

The release supplies 19 distinct `CompleteReward/ChangeClass` quests across seven base families, not 15 classes across four families. The class-creation flag is not evidence of a promotion path. A concrete counterexample is `F_SCYTHE_02`: it exists in ClassInfo (class type 15, not directly creatable) but no supplied quest changes to it. No fictional trial or target was invented.

* A scripted trainer must first be requested from the visible, matching authorized mentor. Register the **actual emitted trainer serial** as a quest actor; do not authorize talking to arbitrary named NPCs. Monk trials instead use their XML fixed trainer. The tested tasks are the real acceptance and submission flow; this does not claim every trial has a combat objective if its native definition does not.
* Directly after a successful class change, the class, default grants, SP and starter quick slots are published. Returning to character select and physically entering a scene are **separate** checks. The latter exposed an error when the advanced class has no valid `ClassInfo.DefaultStage`: a character with no saved tutorial route could select successfully but fail on JoinVillage. The transaction now retains the original base class's valid stage. The migration also repairs existing promotion records where appropriate, never marks the tutorial completed, and never replaces an existing nonempty route or village.
* Native `UseItem` accepts a catalogued `RESET_SKILLS` stone at the selected character's actual inventory slot. The IMMEDIATE transaction restores the paid baseline of the current class, refunds recorded SP only once, preserves free class/growth skills, maintains quick slots, decrements the item, and records the ledger watermark. A promotion establishes a new spending window. Ambiguous or interrupted histories, unsupported item restrictions, expired/unverified items, and a stone with no paid levels to refund are not treated as a successful reset. No free-reset command or invented opcode.
* One real role per branch was created through TCP. The isolated starting fixture supplied level 15, 40 SP and one catalogued reset stone. Where every level-15 skill was already granted, a disconnected, post-promotion level fixture was used to test the next legitimate learning tier (FIGHTER 18, GALAXYLORD 20). No quest acceptance, NPC status, awarded class, paid skill level, refund or quick slot was prewritten. A relog verifies the character's class and *all* slotted skill IDs in the selection response; a second scene load verifies the owner's character name **and promoted class** in its own appearance packet. This is wire-visible appearance, not a rendered Windows screenshot.

|Base → target|Trainer|Granted skills|Paid skill tested|SP refunded|Learning tier|
|---|---|---:|---|---:|---:|
|F_WARRIOR → F_DOOMBLADE|scripted_summon|9|F_XSlash|2|15|
|F_WARRIOR → F_GIGONGSA|scripted_summon|9|OneBigPunch|2|15|
|MONK → GALAXYLORD|fixed|7|GalaxySpace|2|20|
|MONK → BLACKLORD|fixed|8|Danta|2|15|
|MONK → FIGHTER|fixed|7|BinderAttack|2|18|
|MAGICGUNNER → DARKSTALKER|scripted_summon|9|ScratchUpper|2|15|
|MAGICGUNNER → ARCHITECT|scripted_summon|9|SmallMeteor|2|15|
|MAGICGUNNER → ICEMAGICIAN|scripted_summon|12|IcePick|2|15|
|F_LOLITA_00 → F_LOLITA_01|scripted_summon|9|SledgeHammer|2|15|
|F_LOLITA_00 → F_LOLITA_02|scripted_summon|8|F_Lolita_02_Passive|4|15|
|F_LOLITA_00 → F_LOLITA_03|scripted_summon|9|CommonSkill01|2|15|
|F_SCYTHE_00 → F_SCYTHE_03|scripted_summon|10|LeapSlash|2|15|
|F_SCYTHE_00 → F_SCYTHE_01|scripted_summon|14|BloodyCross|2|15|
|THIEF → RIPPER|scripted_summon|11|HalfMoonKick|2|15|
|THIEF → ASSASSIN|scripted_summon|12|3Shuriken|2|15|
|THIEF → MISTRESSOFFENRIR|scripted_summon|11|LightningCharge|2|15|
|WARRIOR → GLADIBERSERKER|scripted_summon|11|DoubleSlash|2|15|
|WARRIOR → GIGONGSA|scripted_summon|11|HandShot|2|15|
|WARRIOR → DOOMBLADE|scripted_summon|9|XSlash|2|15|

## Pinned-build protocol evidence

Complete machine-readable evidence is in [native-receivers.json](local-catalog-audit/native-receivers.json): RTTI virtual table, writer, reader, actual opcode accessor/initializers, embedded type digest and application callback registration sites. Base VAs refer to the supplied 32-bit PE, SHA-256 `89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9`. In a function with multiple application subscribers the listed handler is just one; see the JSON for the full set. Uplinks have a client writer/reader but no client gameplay receive callback is asserted.

|Actual opcode|Native operation|Writer VA|Reader VA|One receive callback VA|
|---|---|---|---|---|
|0x0138|ToServer::QuestSystem::Complete|0x01820890|0x018216C0|uplink|
|0x04B2|ToServer::QuestSystem::Accept|0x01820820|0x01821650|uplink|
|0x187B|FromServer::ActorSystem::SetQuickSlot|0x0157E9C0|0x0157EA70|0x01F3A560|
|0x1AA5|FromServer::ActorSystem::SetSkill|0x0157F5F0|0x0158B070|0x00BAC400|
|0x1DD9|FromServer::StageSystem::CreatePlayer|0x01455460|0x01459E10|0x00B55EB0|
|0x2465|FromServer::ActorSystem::PlayerInfoChange|0x0157E360|0x01581320|0x00A788C0|
|0x3725|FromServer::InventorySystem::UseItem|0x017E8510|0x017F6CF0|0x01DE9B70|
|0x3BB9|ToServer::ActorSystem::CreateNpcByClient|0x017FFCA0|0x01801840|uplink|
|0x419F|FromServer::ShopSystem::NewSkillLearned|0x01660880|0x01660D10|0x00BFBC20|
|0x6D54|FromServer::StageSystem::CreateNpc|0x0143CC30|0x01441730|0x00B5D080|
|0xBBC1|ToServer::InventorySystem::UseItem|0x01472E60|0x01472EB0|uplink|
|0xE9FA|FromServer::QuestSystem::ActiveQuestChanged|0x01612440|0x01618D70|0x00B55F00|
|0xF395|ToServer::ShopSystem::LearnSkillMultiple|0x0165D280|0x0165D620|uplink|
|0xF8F0|ToServer::ShopSystem::LearnSkill|0x0165C9D0|0x0165CA10|uplink|
|0xFE35|FromServer::InventorySystem::ResetSkill|0x017DE900|0x017DE960|0x01D9EA10|
|0xFEDA|ToServer::ActorSystem::SetQuickSlot|0x017FFC30|0x018017D0|uplink|
**Why CSV name hashes are not enough:** this build's JoinVillage type embeds a digest which yields **0xA425**; hashing only the qualified class name yields **0x4BDE**. Likewise the actual CreateNpc and CreatePlayer scene messages are **0x6D54** and **0x1DD9**, not the formula-only IDs in the CSV. The scanner follows the type's own virtual name/hash accessors and both CRT initializers to the pinned executable's UTF-16 digest before computing the hash. All 77 reported types independently match the expected *actual* IDs; all 61 scheduled types have real typed receiver registrations.

### Disposition of the previous 99 fallback positions

There are 99 **schedule positions** (38 structured/61 scalar), representing 61 distinct message types, not 99 distinct packets. All 61 now have anchored native I/O and at least one real receiver: 152 registration sites, 145 distinct callback functions, zero unresolved typed registrations found by the scanner. [The per-type decision table](local-catalog-audit/track4-policy.tsv) and [the per-position inventory](local-catalog-audit/scheduled-frames.tsv) connect each old entry to its actual receiver and current behavior.

* **92 positions / 56 types:** no authoritative operation or state for this old schedule slot, so the generic catalog emits no packet. This applies to resets, messages, positions, sale/repair/award replies, unsupported snapshots and scene changes. Actual gameplay senders remain responsible for genuine effects (e.g. native JoinVillage/ChangeSector/ReturnVillage and real licenses). This is deliberately **not** a claim that all 56 would crash or have the same client effect.
* **7 positions / 5 types:** begin role list with the authenticated account (0x906E); successful selection only after the server actually selects that role, no block deadline (0x15BC); real computed village power only for a selected character (0x140C); an incremental plant update with Reset=false and no elements, *not* a full reset (0xF512); and an empty channel list, because this offline server advertises no auto-battle channels (0xDB71).
* Specific binary cross-checks: plant receiver `0x00A6A3E0` compares Reset at `0x00A6A3F1` and takes the non-reset branch on false; the auto-battle receiver `0x018EEE50` passes its actual channel-list field at `0x018EEEA4`. The begin-list receiver at `0x008D5670` passes the account string at offset +4. In contrast the repair receiver at `0x00BF24B0` invokes its result dispatch even when its numeric value is zero; accordingly no unrequested success is sent. `ResetSkill` receiver `0x01D9EA10` gates on result and actor serial.
* Pointer/handler identification and conservative server emission decisions are not equivalent to an exhaustive dynamic test of every field and UI permutation of the **whole** 744-row catalog. For the 56 omitted types this work proves receiver identity and absence of an authoritative scheduled payload; it is not an exhaustive dynamic field-by-field test of what the binary would do if those omitted payloads were sent. The global `independent_native_field_certification` flag intentionally remains false.

Run the supplied offline scanner with local capstone and pefile:
```
python docs/local-catalog-audit/native_receivers.py --client /private/path/JFZR.exe --schedule docs/local-catalog-audit/scheduled-frames.tsv --catalog server-source/src/main/resources/opcodes.csv --out docs/local-catalog-audit/native-receivers.json
python server-source/tools/frame_inventory.py --output-dir docs/local-catalog-audit
```

## Performance and verification

* Only read-only JDBC leases can reuse a connection during a Netty event-loop turn. Writes, session-changing calls, escaping handles and exceptional work retire the physical handle. Nested requests are independent; no handle waits for another. The end-of-turn task drops the idle reader even if `close()` is never called by the process lifecycle. `Database.close()` also closes outstanding off-loop and loop connections. The test used a tiny separate database and checked nested reads, stale handles, implicit rollback, foreign keys on the next connection, shutdown with an open statement and zero matching Linux file descriptors after shutdown.
* SDB sector lookups use an explicit parent table plus its indexed TEXT parent id, not a nonselective global Sector01 search. Static boss IDs are cached per DAO and per database. Targeted imported-catalog indexes cover numeric class type used by the per-quest role join and sector parent + id. Transfer planning now reads and validates one set of sector geometry/populations, rather than repeating the same reads; no role state, room state, rewards or database file are shared between players.
* [Paired measurements and their limitations](MEASURED_PERFORMANCE.md). Historical 6.23 s / 87 ms numbers are not an interchangeable baseline. The original benchmark deliberately waits for two quiet socket drains of at least 0.75 s each. Its raw `load_first_sector` cannot be below 1.5 s even with a zero-time server. The new no-drain handshake is a separate scope: from the actual load request through its acknowledgement and the loaded response; it does **not** pad its timer with a read-until-idle call. Nor does it measure Windows rendering or final texture loading.


Observed: 19/19 native promotion paths, 1070.484 ms median initial trial handshake (19 branches; first process after startup, not 19 cold JVMs), zero server errors. The original strict probe comparator matched 18/18 under Java 25, including the original TA exit convention. Public gameplay and concurrent synthetic journeys also returned 0 and reported no server errors. Test limits: no Windows UI acceptance, no network game service, and no F_SCYTHE_02 trial exists in these data.
