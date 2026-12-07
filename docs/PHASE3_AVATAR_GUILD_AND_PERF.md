# Phase 3 Track 4: offline appearance, companions and a one-person guild

Baseline: `main@3f2a92796166dda5b103bc8a07f8c73a019f7ccb`. The three offline assets passed the provided SHA-256 manifest. No catalog, client executable, SQLite database, JAR or server log belongs in this change.

## Data ownership and packet path

* `p3_worn` keys by character, native wear tab and slot, with one unique inventory instance. BASIC equipment keeps its original representation. AVATAR, AVATAR_LOOK and the primary PET slot never alias a BASIC slot or another player. A swap, equip or recall takes a SQLite IMMEDIATE transaction; an invalid bag, class, level, slot, quantity or expiry rolls back. Look-only slots do not grant stats. Visibility never removes the underlying equipment bonus.
* The pinned client wear-tab initializer at `0x0236E6A0` distinguishes BASIC=0, AVATAR=1, AVATAR_LOOK=2 and PET=3. The per-tab part initializer near `0x0236ED00` is distinct from the global item EquipPart enumeration. Named slots are checked against actual ItemInfo and ClassInfo rows, not a generic integer offset. Item stats and matching equipped-set thresholds come from ItemInfo, EquipmentSetInfo, EquipEffectInfo and IncreaseStatus.
* Uplink `0x3F91` uses the native VisibleInfos nested associative map; unowned, duplicate or non-avatar slots are rejected. The stored visibility and dye values are projected into the selection equipment locations/items/settings and the scene's native RenderItem structures. Only authoritative snapshots in the current GameBatch scope can register a wardrobe; the recipient's role is never treated as the owner of all rendered actors. Existing empty-wardrobe frames are returned without decoding or rewriting.
* DyeAvatar `0xB566` uses the typed DyeAvatarInfos vector of EquipTabType, SlotIndex, DyeChannelInfos. Only validated normal-palette colors in AvatarDyePaletteInfo and AvatarDyeColorInfo.xml are accepted. Previously selected colors do not charge twice. The materialized RTTI class is nested, but the actual field type tag is **not** its C++ name hash: both native writer routines (0x017A80F0 / 0x017ADB10) load the same type-name object initialized at 0x023DAAF0 from `7ce804c3ad055c82c36ff80e34bab0c5` (0xB566). Changes to requested channels, the account debit and insufficient-balance rollback are atomic. No premium entitlement guessing.
* GuildInfo.xml provides XP thresholds, daily login and spent-fatigue XP plus skill points per level. Solo guild membership, name/fee/level validation and info/floating query packets reuse the original GuildDao/GuildHandler. Login is receipted once per character per UTC day; committed fatigue increases credit a non-novice guild. The explicit solo policy auto-invests available SP in the first skill listed in GuildInfo.xml, capped by Skill/Guild.xml; rank effects come from matching IncreaseStatusInfo ranges. This is not a reconstruction of the original multiplayer guild skill shop. The pinned baseline reads/resets character_fatigue but does not debit fatigue on most ordinary gameplay paths; these paths do not generate additional guild XP simply for calling a query or entering a free stage. The level-boundary test credits real daily login XP rather than claiming a normal playthrough grinded 22,500 XP.
* Opening the real deterministic CN_Growth_PetPresentBox_01_Bind input via 0xB11E consumes the box and generates the catalog pet. The primary pet uses the actual PET_TAB instance, class eligibility and catalog PetInfoId. Recalling it returns the same instance to its bag. Combat stats use the same typed panel calculation as equipped avatars.

## Performance and verification

See [measured performance](MEASURED_PERFORMANCE.md). The Phase 3 loopback harness supports a full gate, `--benchmark-only` for the identical baseline path, and `--features-only` for diagnosis. Game actions use an isolated copy, never the supplied live DB. The harness labels the limited fixtures for dye points, the input pet box and the guild creation/next-level boundaries. Existing selection/scene codecs remain the authority for all unspecified fields.

In the final Phase 3 gate a loopback character earned 72 ordinary cash through a dungeon, spent 72 points under the native checkout policy, claimed and wore a catalog avatar, hid, dyed and restored it; replaying the dye did not debit twice. A genuine pet box produced one persistent native pet; equip and recall preserved the item. The test explicitly left the automatic novice guild, paid the normal creation fee for a one-member guild and crossed the catalog's 22,500 XP threshold with credited login XP. Relog did not double-credit. A separate native decoder read the HTTP-free loopback selection and actor packet fields (item hashes, persisted dye palette, channel RGBA, actual pet ID, guild passive rank and SP); observed actor panel changes on taking items off matched the original ItemInfo values. In the separate final systems regression the dungeon award was 96 ordinary cash and 64 bound cash. The final merge target remains draft until the performance target is met or its ownership is widened.

The stress helper executed two separate reads on the same event loop and checked that their bind variables, result sets and old statement handles did not leak to the second request. A write retired the physical handle; checked-out, idle and cached-handle counters were all zero after shutdown. Native interactive UI, premium palettes, free-roaming pet actor AI and multiplayer guild elections are not asserted by the offline test. A successful build or a service transaction alone is not a successful end-to-end test.

## Reproduce the isolated gate

Set `JFZR_PROBE_JAVA` to Java 25; the server build targets Java 21. For a built candidate and a clean local clone of the verified offline seed:

```sh
python3 server-source/tools/p3_avatar_guild_perf_e2e.py --jar "$BASE_JAR" --db "$SEED" --resource-root "$RESOURCE" --work-dir "$TMP/before" --benchmark-only
python3 server-source/tools/p3_avatar_guild_perf_e2e.py --jar "$CANDIDATE_JAR" --db "$SEED" --resource-root "$RESOURCE" --work-dir "$TMP/after" --baseline-report "$TMP/before/timings.json"
```

Each path must be new; never point it at the seed itself. Add `--require-targets` to the second command for release-performance acceptance. All published measurements distinguish the stricter performance target from functional success. In the owned SQLite code the two remaining explicit deferred transactions, EquipmentDao's read snapshot and BackpackSender's snapshot, are read-only; this is not a claim about other tracks' DAO ownership. A separate scratch regression split a real stackable item across three inventory slots and then verified that an intentionally oversized addition rolled back every change.

## Ordered release-gate receipt

Candidate source `cb48b7167de0b9ee2e87f8dcdd52696afd09cde7`; the subsequent documentation-only update does not change runtime code. All mandatory commands used fresh work directories on the SHA-256-verified seed with the golden probes running on Java 25. Original benchmark limits were not relaxed.

| Ordered gate | Exit | Checked on this run |
|---|---:|---|
| test.py --require-probes | 0 | 18/18 golden outputs equal; original and recovered TA negative probe both exit 1 |
| gameplay_e2e.py | 0 | zero server errors; 99 normal hits; 2 settlements |
| concurrency_e2e.py, first then second | 0 / 0 | zero server errors in each run; 156 / 158 normal hits on three independent roles |
| systems_and_balance_e2e.py | 0 | zero server errors; 17,781 native formula vectors |
| track4_promotion_and_perf_e2e.py | 1 | 19/19 promotion branches; zero server errors: True; independent all-branch handshake median 5099.387 ms vs unchanged 1500 ms gate |
| identical baseline bench, then p3_avatar_guild_perf_e2e.py candidate | 0 / 0 | 40/200 per version; full candidate feature+log gate: PASS; separate quantitative thresholds below |

Strict paired targets from that same run: full handshake improvement >60%: **NOT MET**; no hit P99 regression: **PASS**. See the [paired timing, RSS and adverse repetitions](MEASURED_PERFORMANCE.md#release-verification-consecutive-equal-affinity-pair). These functional and performance rows are intentionally reported separately.
