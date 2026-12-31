/* 【模块职责】离线端到端验证 L017 世界 Boss 7 条权威协议路由、类型化排行编解码、空目录守卫与 L004 隔离边界。
 * 【上游入口与下游输出】独立 main() 回归测试，使用临时 SQLite 库与临时 WorldBossInfo_CN.xml，不修改生产库。
 * 【线程模型与不变量】单 JVM 串行断言空库零建表、非空 Ranks 往返一致、catalog==null 零写入以及 0x1018/0x385F 未被劫持。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L017 路由器、编解码器或目录守卫后必须运行本测试确认全绿。
 */

package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017CatalogGuard;
import org.jfzr.expansion.l017.L017WorldBossProtocolRouter;
import org.jfzr.expansion.l017.L017WorldBossProtocolRouter.RouteResult;
import org.jfzr.expansion.l017.L017WorldBossRankCodec;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankPage;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankPage;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017ProtocolRoutingTest {
  private static int assertions;

  private L017ProtocolRoutingTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-wb-routing-test-");
    try {
      verifyL004IsolationAndOpcodeTable();
      verifyEmptyDatabaseZeroTableSafety(tmpDir.resolve("empty.db"));
      verifyRankCodecAndRoutingRoundTrip(tmpDir);
      verifyCatalogGuardAndZeroFalseSuccess(tmpDir);
      verifyFeatureFlagRollback(tmpDir.resolve("empty.db"));
      verifyFiftyLeechersExcludedAndRejected(tmpDir);
      verifyDualChannelIndependentConcurrentAndCrossRestartIdempotency(tmpDir);
      verifyFrozenSnapshotImmuneToPostFreezeWritesAndUnfrozenFallback(tmpDir);
      System.out.println("PASS L017ProtocolRoutingTest: assertions=" + assertions);
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyL004IsolationAndOpcodeTable() {
    // 7 条权威码 + 3 条历史兼容码均被支持且归一正确
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0xB804) == 0xB804, "0xB804 authoritative");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0xC356) == 0xB804, "0xC356 -> 0xB804");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0xE45A) == 0xE45A, "0xE45A authoritative");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0x4BB9) == 0xE45A, "0x4BB9 -> 0xE45A");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0xB3CB) == 0xB3CB, "0xB3CB authoritative");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0x7C2B) == 0xB3CB, "0x7C2B -> 0xB3CB");
    check(L017WorldBossProtocolRouter.supportsOpcode(0x0547), "0x0547 supported");
    check(L017WorldBossProtocolRouter.supportsOpcode(0x0806), "0x0806 supported");
    check(L017WorldBossProtocolRouter.supportsOpcode(0x1032), "0x1032 supported");
    check(L017WorldBossProtocolRouter.supportsOpcode(0x1ABF), "0x1ABF supported");

    // L004 负责的 0x1018 与 0x385F（以及旧码 0xB010 / 0x8C25）严禁被 L017 劫持
    check(!L017WorldBossProtocolRouter.supportsOpcode(0x1018), "0x1018 must not be hijacked");
    check(!L017WorldBossProtocolRouter.supportsOpcode(0x385F), "0x385F must not be hijacked");
    check(!L017WorldBossProtocolRouter.supportsOpcode(0xB010), "0xB010 must not be hijacked");
    check(!L017WorldBossProtocolRouter.supportsOpcode(0x8C25), "0x8C25 must not be hijacked");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0x1018) == -1, "0x1018 canonical == -1");
    check(L017WorldBossProtocolRouter.canonicalizeOpcode(0x385F) == -1, "0x385F canonical == -1");
    System.out.println("Case 1 (opcode canonicalization & L004 0x1018/0x385F isolation): PASS");
  }

  private static void verifyEmptyDatabaseZeroTableSafety(Path dbPath) throws Exception {
    Instant now = Instant.parse("2026-06-06T13:46:00Z");
    try (Database db = new Database(dbPath.toString())) {
      RouteResult infoAuth = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0xB804, new byte[0]), null, now);
      RouteResult infoLegacy = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0xC356, new byte[0]), null, now);
      check(infoAuth.handled() && infoAuth.outboundPackets().size() == 1, "empty 0xB804 handled");
      check(infoAuth.outboundPackets().get(0).opcode() == 0xD479, "0xB804 -> 0xD479");
      check(Arrays.equals(infoAuth.outboundPackets().get(0).body(),
          Phase8EconomyCodec.worldBossInfoEmpty().body()), "empty 0xD479 body");
      check(Arrays.equals(infoAuth.outboundPackets().get(0).body(),
          infoLegacy.outboundPackets().get(0).body()), "0xC356 matches 0xB804");

      RouteResult rewardAuth = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0xE45A, new byte[] {0}), null, now);
      RouteResult rewardLegacy = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x4BB9, new byte[] {1}), null, now);
      check(rewardAuth.handled() && rewardAuth.outboundPackets().get(0).opcode() == 0x9ED3,
          "0xE45A -> 0x9ED3");
      check(Arrays.equals(rewardAuth.outboundPackets().get(0).body(),
          Phase8EconomyCodec.worldBossRewardEmpty().body()), "empty 0x9ED3 body");
      check(Arrays.equals(rewardAuth.outboundPackets().get(0).body(),
          rewardLegacy.outboundPackets().get(0).body()), "0x4BB9 matches 0xE45A");

      RouteResult indiv = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x0547, new byte[0]), null, now);
      IndividualRankPage indivPage =
          L017WorldBossRankCodec.decodeIndividualRankPacket(indiv.outboundPackets().get(0));
      check(indivPage.result() == 0 && indivPage.totalCount() == 0 && indivPage.ranks().isEmpty(),
          "empty 0x0547 -> 0x979A");

      RouteResult guild = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x0806, new byte[0]), null, now);
      GuildRankPage guildPage =
          L017WorldBossRankCodec.decodeGuildRankPacket(guild.outboundPackets().get(0));
      check(guildPage.result() == 0 && guildPage.totalCount() == 0 && guildPage.ranks().isEmpty(),
          "empty 0x0806 -> 0x921A");

      RouteResult myRank = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x1032, new byte[0]), null, now);
      IndividualRankPage myPage =
          L017WorldBossRankCodec.decodeIndividualRankPacket(myRank.outboundPackets().get(0));
      check(myPage.result() == 0 && myPage.totalCount() == 0 && myPage.ranks().isEmpty(),
          "empty 0x1032 -> 0xCDCA");

      RouteResult refresh = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x1ABF, new byte[0]), null, now);
      check(refresh.handled() && refresh.outboundPackets().size() == 2, "empty 0x1ABF 2 frames");
      check(refresh.outboundPackets().get(0).opcode() == 0xD479
          && refresh.outboundPackets().get(1).opcode() == 0x9ED3, "0x1ABF pushes 0xD479+0x9ED3");

      RouteResult claimNullCat = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0xB3CB, new byte[0]), null, now);
      check(claimNullCat.outboundPackets().get(0).opcode() == 0x138C, "0xB3CB -> 0x138C");
      check(readU32(claimNullCat.outboundPackets().get(0).body(), 0)
          == WorldBossQueries.ERR_CATALOG_UNAVAILABLE, "empty 0xB3CB null catalog -> 8");

      // 验证 L004 操作码在真实 route() 调用下也返回 unhandled
      check(!L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x1018, new byte[0]), null, now).handled(), "route(0x1018) unhandled");
      check(!L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0x385F, new byte[0]), null, now).handled(), "route(0x385F) unhandled");

      // 断言零建表（含存量表与全部 L017 扩展表）
      check(!tableExists(db, "wb_instances"), "empty DB must not create wb_instances");
      check(!tableExists(db, "wb_damage_log"), "empty DB must not create wb_damage_log");
      check(!tableExists(db, "wb_reward_claims"), "empty DB must not create wb_reward_claims");
      check(!tableExists(db, "l017_wb_rank_snapshot_meta"), "empty DB must not create snapshot meta");
      check(!tableExists(db, "l017_wb_rank_snapshots"), "empty DB must not create snapshots");
      check(!tableExists(db, "l017_wb_reward_ledger"), "empty DB must not create reward ledger");
      check(!tableExists(db, "l017_wb_finisher_claims"), "empty DB must not create finisher claims");
    }
    System.out.println("Case 2 (empty DB read-only zero-table & all 7 protocols): PASS");
  }

  private static void verifyRankCodecAndRoutingRoundTrip(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("rank_roundtrip.db");
    Instant now = Instant.parse("2026-06-06T13:46:00Z");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildMetadata(db);
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 10_000L, now.minusSeconds(60), now.plusSeconds(600), now);

      // 4 名正常玩家分布在 3 个公会（每人 >=3 次有效命中），便于验证 3+ 玩家、2+ 公会与分页定位
      hitMulti(db, inst.instanceId(), 1001L, "Alpha", 10L, 1, 1200L, 3, now);
      hitMulti(db, inst.instanceId(), 1002L, "Beta", 20L, 2, 2500L, 3, now.plusSeconds(1));
      hitMulti(db, inst.instanceId(), 1003L, "Gamma", 10L, 3, 1800L, 3, now.plusSeconds(2));
      hitMulti(db, inst.instanceId(), 1004L, "Delta", 30L, 4, 900L, 3, now.plusSeconds(3));

      // 0xB804 实时血量与个人伤害校验
      RouteResult infoRes = L017WorldBossProtocolRouter.route(
          db, 1002, new Packet(0xB804, new byte[0]), null, now.plusSeconds(4));
      Packet infoPkt = infoRes.outboundPackets().get(0);
      check(infoPkt.opcode() == 0xD479, "active 0xB804 -> 0xD479");
      check(readU64(infoPkt.body(), 16) == 3600L, "remainingHp=10000-6400=3600");
      check(readU64(infoPkt.body(), 24) == 2500L, "Beta dealtDamage=2500");

      // 0x0547 -> 0x979A 个人排位全量页（4 玩家）与 P12BinaryWireCodec 字节级对齐
      RouteResult indivAll = L017WorldBossProtocolRouter.route(
          db, 1002, new Packet(0x0547, new PacketWriter().u32(1).u32(10).toByteArray()), null, now);
      Packet indivPkt = indivAll.outboundPackets().get(0);
      check(indivPkt.opcode() == 0x979A, "0x0547 -> 0x979A");
      IndividualRankPage decodedIndiv = L017WorldBossRankCodec.decodeIndividualRankPacket(indivPkt);
      check(decodedIndiv.result() == 0 && decodedIndiv.pageIndex() == 1
          && decodedIndiv.pageCount() == 1 && decodedIndiv.totalCount() == 4, "0x979A page meta");
      check(decodedIndiv.ranks().size() == 4, "0x979A has 4 typed entries");
      check(decodedIndiv.ranks().get(0).playerName().equals("Beta")
          && decodedIndiv.ranks().get(0).totalDamage() == 2500L
          && decodedIndiv.ranks().get(0).rank() == 1, "rank 1 is Beta");
      check(decodedIndiv.ranks().get(1).playerName().equals("Gamma")
          && decodedIndiv.ranks().get(1).totalDamage() == 1800L, "rank 2 is Gamma");
      check(decodedIndiv.ranks().get(2).playerName().equals("Alpha")
          && decodedIndiv.ranks().get(2).totalDamage() == 1200L, "rank 3 is Alpha");
      check(decodedIndiv.ranks().get(3).playerName().equals("Delta")
          && decodedIndiv.ranks().get(3).totalDamage() == 900L, "rank 4 is Delta");

      // 验证与 P12BinaryWireCodec.encodeReply 字节级完全一致
      Map<String, Object> overrides = new LinkedHashMap<>();
      overrides.put("Result", 0);
      overrides.put("PageIndex", 1L);
      overrides.put("PageCount", 1L);
      overrides.put("TotalCount", 4L);
      overrides.put("Ranks", L017WorldBossRankCodec.encodeIndividualContainer(decodedIndiv.ranks()));
      Packet p12Encoded = P12BinaryWireCodec.encodeReply(P12BinaryWireCodec.route(0x0547), overrides);
      check(Arrays.equals(indivPkt.body(), p12Encoded.body()),
          "0x979A body must be byte-identical to P12BinaryWireCodec.encodeReply");

      // 0x1032 -> 0xCDCA 个人定位分页（pageSize=2 时，第 4 名 Delta 必须定位在第 2 页）
      RouteResult myRes = L017WorldBossProtocolRouter.route(
          db, 1004, new Packet(0x1032, new PacketWriter().u32(2).toByteArray()), null, now);
      Packet myPkt = myRes.outboundPackets().get(0);
      check(myPkt.opcode() == 0xCDCA, "0x1032 -> 0xCDCA");
      IndividualRankPage decodedMy = L017WorldBossRankCodec.decodeIndividualRankPacket(myPkt);
      check(decodedMy.pageIndex() == 2 && decodedMy.pageCount() == 2 && decodedMy.totalCount() == 4,
          "0xCDCA Delta positioned on page 2/2");
      check(decodedMy.ranks().size() == 2
          && decodedMy.ranks().get(0).playerName().equals("Alpha")
          && decodedMy.ranks().get(1).playerName().equals("Delta"), "0xCDCA page 2 contains Alpha & Delta");

      // 0x0806 -> 0x921A 公会排位（3 个公会：guild 10=3000, guild 20=2500, guild 30=900）
      RouteResult guildRes = L017WorldBossProtocolRouter.route(
          db, 1001, new Packet(0x0806, new PacketWriter().u32(1).u32(10).toByteArray()), null, now);
      Packet guildPkt = guildRes.outboundPackets().get(0);
      check(guildPkt.opcode() == 0x921A, "0x0806 -> 0x921A");
      GuildRankPage decodedGuild = L017WorldBossRankCodec.decodeGuildRankPacket(guildPkt);
      check(decodedGuild.result() == 0 && decodedGuild.pageIndex() == 1
          && decodedGuild.pageCount() == 1 && decodedGuild.totalCount() == 3, "0x921A page meta");
      check(decodedGuild.ranks().size() == 3, "0x921A has 3 guilds");
      GuildRankEntry g1 = decodedGuild.ranks().get(0);
      GuildRankEntry g2 = decodedGuild.ranks().get(1);
      GuildRankEntry g3 = decodedGuild.ranks().get(2);
      check(g1.rank() == 1 && g1.guildId() == 10L && g1.guildName().equals("CrimsonBlade")
          && g1.guildLevel() == 8 && g1.totalDamage() == 3000L && g1.memberCount() == 2,
          "guild rank 1 is CrimsonBlade");
      check(g2.rank() == 2 && g2.guildId() == 20L && g2.guildName().equals("AzureSky")
          && g2.totalDamage() == 2500L && g2.memberCount() == 1, "guild rank 2 is AzureSky");
      check(g3.rank() == 3 && g3.guildId() == 30L && g3.guildName().equals("IronGuard")
          && g3.totalDamage() == 900L && g3.memberCount() == 1, "guild rank 3 is IronGuard");

      // 验证 0x921A 与 P12BinaryWireCodec.encodeReply 字节级完全一致
      Map<String, Object> guildOverrides = new LinkedHashMap<>();
      guildOverrides.put("Result", 0);
      guildOverrides.put("PageIndex", 1L);
      guildOverrides.put("PageCount", 1L);
      guildOverrides.put("TotalCount", 3L);
      guildOverrides.put("Ranks", L017WorldBossRankCodec.encodeGuildContainer(decodedGuild.ranks()));
      Packet p12Guild = P12BinaryWireCodec.encodeReply(P12BinaryWireCodec.route(0x0806), guildOverrides);
      check(Arrays.equals(guildPkt.body(), p12Guild.body()),
          "0x921A body must be byte-identical to P12BinaryWireCodec.encodeReply");
    }
    System.out.println("Case 3 (0x979A/0x921A/0xCDCA typed non-empty Ranks round-trip & pagination): PASS");
  }

  private static void verifyCatalogGuardAndZeroFalseSuccess(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("catalog_guard.db");
    Path validRes = tmpDir.resolve("res_valid");
    Path disabledRes = tmpDir.resolve("res_disabled");
    writeCatalogXml(validRes, true, 1);
    writeCatalogXml(disabledRes, false, 1);

    WorldBossCatalog validCatalog = L017CatalogGuard.loadCatalog(validRes).orElseThrow();
    WorldBossCatalog disabledCatalog = L017CatalogGuard.loadCatalog(disabledRes).orElseThrow();
    Instant now = Instant.parse("2026-06-06T13:46:00Z");

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedInventoryCatalog(db);
      long acctId = new org.jfzr.data.dao.AccountDao(db).findOrCreate("l017_claimer", "").id();
      int charId = Math.toIntExact(
          new org.jfzr.data.dao.CharacterDao(db).create(acctId, 0, "ClaimerA", 1).id());
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 2000L, now.minusSeconds(60), now.plusSeconds(600), now);
      WorldBossService.recordDamage(db, inst.instanceId(), charId, "ClaimerA", 10L, 1, 2000L, now);

      // 1) catalog == null：0xB3CB 与 0x7C2B 均返回 ERR_CATALOG_UNAVAILABLE(8) 且 wb_reward_claims 写入 0 行
      for (int op : new int[] {0xB3CB, 0x7C2B}) {
        RouteResult res = L017WorldBossProtocolRouter.route(
            db, charId, new Packet(op, new byte[0]), null, now.plusSeconds(10));
        check(res.handled() && res.canonicalC2sOpcode() == 0xB3CB, "canonical claim opcode 0xB3CB");
        Packet pkt = res.outboundPackets().get(0);
        check(pkt.opcode() == 0x138C, "claim reply opcode 0x138C");
        check(readU32(pkt.body(), 0) == WorldBossQueries.ERR_CATALOG_UNAVAILABLE,
            "null catalog returns ERR_CATALOG_UNAVAILABLE=8 for op=0x" + Integer.toHexString(op));
        check(readU32(pkt.body(), 4) == 0L, "null catalog Hp=0");
      }
      check(claimRowCount(db, inst.instanceId(), charId) == 0, "null catalog wrote 0 rows");

      // 2) disabled catalog：返回 ERR_CATALOG_UNAVAILABLE(8) 且 0 写入
      RouteResult disabledResPkt = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xB3CB, new byte[0]), disabledCatalog, now.plusSeconds(10));
      check(readU32(disabledResPkt.outboundPackets().get(0).body(), 0)
          == WorldBossQueries.ERR_CATALOG_UNAVAILABLE, "disabled catalog -> ERR_CATALOG_UNAVAILABLE");
      check(claimRowCount(db, inst.instanceId(), charId) == 0, "disabled catalog wrote 0 rows");

      // 3) 缺少对应 bossLevel 档位：校验 L017CatalogGuard.validateForBossLevel(validCatalog, 2) 拒绝
      L017CatalogGuard.ValidationResult missingTier =
          L017CatalogGuard.validateForBossLevel(validCatalog, 2);
      check(!missingTier.allowed()
          && missingTier.errorCode() == WorldBossQueries.ERR_CATALOG_UNAVAILABLE,
          "missing bossLevel tier rejected with ERR_CATALOG_UNAVAILABLE=8");

      // 4) 恢复有效 catalog 后，0xB3CB 正常领奖成功，l017_wb_reward_ledger 写入 DAMAGE_TIER 1 行，道具入包
      RouteResult okClaim = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xB3CB, new byte[0]), validCatalog, now.plusSeconds(10));
      check(readU32(okClaim.outboundPackets().get(0).body(), 0) == WorldBossQueries.RESULT_OK,
          "valid catalog 0xB3CB returns RESULT_OK=0");
      check(ledgerRowCount(db, inst.instanceId(), charId, "DAMAGE_TIER") == 1,
          "valid 0xB3CB wrote 1 DAMAGE_TIER ledger row");
      int afterDamageItems = inventoryTotalStack(db, charId, "Item_WB_L017");
      check(afterDamageItems >= 1, "valid 0xB3CB granted damage-tier item");

      // 5) 重复领取（使用历史兼容码 0x7C2B）返回 ERR_ALREADY_CLAIMED(5) 且不重复发道具
      RouteResult dupClaim = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0x7C2B, new byte[0]), validCatalog, now.plusSeconds(11));
      check(readU32(dupClaim.outboundPackets().get(0).body(), 0)
          == WorldBossQueries.ERR_ALREADY_CLAIMED, "duplicate 0x7C2B -> ERR_ALREADY_CLAIMED=5");
      check(inventoryTotalStack(db, charId, "Item_WB_L017") == afterDamageItems,
          "duplicate 0x7C2B granted 0 extra items");

      // 6) 仅领完 DAMAGE_TIER 时，0xE45A(IsSync=1) 仍显示 RANK_SETTLEMENT 可领；执行 0xE45A(IsSync=0) 领取后置为已领
      RouteResult preRankStatus = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xE45A, new byte[] {1}), validCatalog, now.plusSeconds(12));
      byte[] preBody = preRankStatus.outboundPackets().get(0).body();
      check(readU32(preBody, 0) == WorldBossQueries.RESULT_OK && preBody[16] == 1 && preBody[17] == 0,
          "before RANK_SETTLEMENT claim 0x9ED3 receivable=1 claimed=0");

      RouteResult rankClaim = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xE45A, new byte[] {0}), validCatalog, now.plusSeconds(13));
      byte[] rankBody = rankClaim.outboundPackets().get(0).body();
      check(readU32(rankBody, 0) == WorldBossQueries.RESULT_OK && rankBody[16] == 0 && rankBody[17] == 1,
          "0xE45A(IsSync=0) RANK_SETTLEMENT claim returns RESULT_OK receivable=0 claimed=1");
      check(ledgerRowCount(db, inst.instanceId(), charId, "RANK_SETTLEMENT") == 1,
          "0xE45A(IsSync=0) wrote 1 RANK_SETTLEMENT ledger row");
      check(inventoryTotalStack(db, charId, "Item_WB_L017") > afterDamageItems,
          "RANK_SETTLEMENT granted independent reward items");

      RouteResult postStatus = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xE45A, new byte[] {1}), validCatalog, now.plusSeconds(14));
      byte[] postBody = postStatus.outboundPackets().get(0).body();
      check(postBody[16] == 0 && postBody[17] == 1, "post-claim 0x9ED3 receivable=0 claimed=1");
      RouteResult postRefresh = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0x1ABF, new byte[0]), validCatalog, now.plusSeconds(14));
      byte[] refreshRewardBody = postRefresh.outboundPackets().get(1).body();
      check(refreshRewardBody[16] == 0 && refreshRewardBody[17] == 1,
          "post-claim 0x1ABF 0x9ED3 receivable=0 claimed=1");
    }
    System.out.println("Case 4 (L017CatalogGuard null/disabled/missing-tier zero-write & valid claim): PASS");
  }

  private static void verifyFeatureFlagRollback(Path dbPath) throws Exception {
    String prev = System.getProperty(L017WorldBossProtocolRouter.FLAG_KEY);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty(L017WorldBossProtocolRouter.FLAG_KEY, "false");
      check(!L017WorldBossProtocolRouter.isEnabled(), "router flag disabled");
      RouteResult res = L017WorldBossProtocolRouter.route(
          db, 101, new Packet(0xB804, new byte[0]), null, Instant.now());
      check(!res.handled(), "disabled router returns unhandled");
    } finally {
      if (prev == null) {
        System.clearProperty(L017WorldBossProtocolRouter.FLAG_KEY);
      } else {
        System.setProperty(L017WorldBossProtocolRouter.FLAG_KEY, prev);
      }
    }
    System.out.println("Case 5 (feature-flag rollback -Djfzr.l017.router=false): PASS");
  }

  private static void verifyFiftyLeechersExcludedAndRejected(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("fifty_leechers.db");
    Path resDir = tmpDir.resolve("res_leech");
    writeCatalogXml(resDir, true, 1);
    WorldBossCatalog catalog = L017CatalogGuard.loadCatalog(resDir).orElseThrow();
    Instant now = Instant.parse("2026-06-06T13:46:00Z");

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedInventoryCatalog(db);
      seedGuildMetadata(db);
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 10_000_000L, now.minusSeconds(60), now.plusSeconds(600), now);

      // 50 个 1 伤害划水号（前 25 个在公会 999，后 25 个无公会）
      for (int i = 1; i <= 50; i++) {
        long altId = 5000L + i;
        long guildId = i <= 25 ? 999L : 0L;
        WorldBossService.recordDamage(db, inst.instanceId(), altId, "Alt_" + i, guildId, 1, 1L, now.plusSeconds(i));
      }
      // 5 名正常玩家（每人 4 次命中），先打掉 9,000,000 验证活跃期过滤，再补刀击杀验证终态过滤与拒领
      long[] damages = {4_000_000L, 3_000_000L, 1_500_000L, 1_000_000L, 499_950L};
      long[] guilds = {10L, 10L, 20L, 20L, 20L};
      for (int i = 0; i < 4; i++) {
        hitMulti(db, inst.instanceId(), 100L + i, "Hero_" + i, guilds[i], i + 1, damages[i], 4,
            now.plusSeconds(60 + i));
      }
      // 活跃期验证：0x0547 / 0x0806 / 0x1032 不含 50 个划水号与划水公会 999
      IndividualRankPage activeIndiv = L017WorldBossRankCodec.decodeIndividualRankPacket(
          L017WorldBossProtocolRouter.route(
              db, 100, new Packet(0x0547, new PacketWriter().u32(1).u32(100).toByteArray()),
              catalog, now.plusSeconds(70)).outboundPackets().get(0));
      check(activeIndiv.totalCount() == 4 && activeIndiv.ranks().size() == 4,
          "active 0x0547 must exclude all 50 leechers");
      GuildRankPage activeGuild = L017WorldBossRankCodec.decodeGuildRankPacket(
          L017WorldBossProtocolRouter.route(
              db, 100, new Packet(0x0806, new PacketWriter().u32(1).u32(100).toByteArray()),
              catalog, now.plusSeconds(70)).outboundPackets().get(0));
      check(activeGuild.totalCount() == 2 && activeGuild.ranks().stream().noneMatch(g -> g.guildId() == 999L),
          "active 0x0806 must exclude leech-only guild 999");

      // 第 5 名正常玩家击杀 Boss 进入终态
      hitMulti(db, inst.instanceId(), 104L, "Hero_4", guilds[4], 5, damages[4], 4, now.plusSeconds(80));
      Instant afterKill = now.plusSeconds(90);

      IndividualRankPage termIndiv = L017WorldBossRankCodec.decodeIndividualRankPacket(
          L017WorldBossProtocolRouter.route(
              db, 100, new Packet(0x0547, new PacketWriter().u32(1).u32(100).toByteArray()),
              catalog, afterKill).outboundPackets().get(0));
      check(termIndiv.totalCount() == 5 && termIndiv.ranks().size() == 5,
          "terminal 0x0547 must only list 5 effective contributors");
      GuildRankPage termGuild = L017WorldBossRankCodec.decodeGuildRankPacket(
          L017WorldBossProtocolRouter.route(
              db, 100, new Packet(0x0806, new PacketWriter().u32(1).u32(100).toByteArray()),
              catalog, afterKill).outboundPackets().get(0));
      check(termGuild.totalCount() == 2 && termGuild.ranks().stream().noneMatch(g -> g.guildId() == 999L),
          "terminal 0x0806 must exclude guild 999");

      // 全部 50 个划水号：0x1032 不上榜，0xE45A(IsSync=1) receivable=0，0xB3CB 与 0xE45A(IsSync=0) 均非 0 拒绝
      for (int i = 1; i <= 50; i++) {
        int altId = 5000 + i;
        IndividualRankPage myPage = L017WorldBossRankCodec.decodeIndividualRankPacket(
            L017WorldBossProtocolRouter.route(
                db, altId, new Packet(0x1032, new PacketWriter().u32(10).toByteArray()),
                catalog, afterKill).outboundPackets().get(0));
        check(myPage.pageIndex() == 0 && myPage.ranks().isEmpty() && myPage.totalCount() == 5,
            "leecher " + altId + " must not appear in 0x1032");

        byte[] syncBody = L017WorldBossProtocolRouter.route(
            db, altId, new Packet(0xE45A, new byte[] {1}), catalog, afterKill)
            .outboundPackets().get(0).body();
        check(syncBody[16] == 0 && syncBody[17] == 0, "leecher " + altId + " 0xE45A receivable=0");

        byte[] dmgBody = L017WorldBossProtocolRouter.route(
            db, altId, new Packet(0xB3CB, new byte[0]), catalog, afterKill)
            .outboundPackets().get(0).body();
        check(readU32(dmgBody, 0) == WorldBossQueries.ERR_NO_CONTRIBUTION,
            "leecher " + altId + " 0xB3CB must reject with ERR_NO_CONTRIBUTION");

        byte[] rankBody = L017WorldBossProtocolRouter.route(
            db, altId, new Packet(0xE45A, new byte[] {0}), catalog, afterKill)
            .outboundPackets().get(0).body();
        check(readU32(rankBody, 0) == WorldBossQueries.ERR_NO_CONTRIBUTION
            && rankBody[16] == 0 && rankBody[17] == 0,
            "leecher " + altId + " 0xE45A(claim) must reject with ERR_NO_CONTRIBUTION");
      }
      check(!tableExists(db, "l017_wb_reward_ledger"),
          "50 rejected leechers must leave zero ledger rows/tables");
    }
    System.out.println("Case 6 (50 leechers excluded from 0x0547/0x0806/0x1032 & rejected on 0xB3CB/0xE45A): PASS");
  }

  private static void verifyDualChannelIndependentConcurrentAndCrossRestartIdempotency(Path tmpDir)
      throws Exception {
    Path dbPath = tmpDir.resolve("dual_channel_idempotent.db");
    Path resDir = tmpDir.resolve("res_dual");
    writeCatalogXml(resDir, true, 1);
    WorldBossCatalog catalog = L017CatalogGuard.loadCatalog(resDir).orElseThrow();
    Instant now = Instant.parse("2026-06-06T13:46:00Z");

    int charId;
    long instanceId;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedInventoryCatalog(db);
      long acctId = new org.jfzr.data.dao.AccountDao(db).findOrCreate("l017_dual", "").id();
      charId = Math.toIntExact(
          new org.jfzr.data.dao.CharacterDao(db).create(acctId, 0, "DualHero", 1).id());
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 10_000L, now.minusSeconds(60), now.plusSeconds(600), now);
      instanceId = inst.instanceId();
      hitMulti(db, instanceId, charId, "DualHero", 10L, 1, 10_000L, 4, now);

      // 10 线程并发重放 0xB3CB (DAMAGE_TIER) 与 0xE45A(IsSync=0) (RANK_SETTLEMENT)
      int threads = 10;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        int dmgOk = runConcurrentClaims(pool, threads, db, charId, new Packet(0xB3CB, new byte[0]),
            catalog, now.plusSeconds(5));
        check(dmgOk == 1, "concurrent 0xB3CB must succeed exactly once, got " + dmgOk);
        int afterDmgStack = inventoryTotalStack(db, charId, "Item_WB_L017");
        check(afterDmgStack == 1, "DAMAGE_TIER must grant exactly 1 item, got " + afterDmgStack);

        int rankOk = runConcurrentClaims(pool, threads, db, charId, new Packet(0xE45A, new byte[] {0}),
            catalog, now.plusSeconds(6));
        check(rankOk == 1, "concurrent 0xE45A(claim) must succeed exactly once, got " + rankOk);
        int afterRankStack = inventoryTotalStack(db, charId, "Item_WB_L017");
        check(afterRankStack > afterDmgStack, "RANK_SETTLEMENT must independently grant items");
        check(ledgerRowCount(db, instanceId, charId, "DAMAGE_TIER") == 1
            && ledgerRowCount(db, instanceId, charId, "RANK_SETTLEMENT") == 1,
            "both DAMAGE_TIER and RANK_SETTLEMENT must be recorded independently");
      } finally {
        pool.shutdownNow();
      }
    }

    // 模拟跨重启：重新打开 SQLite 连接，重放 0xB3CB/0x7C2B 与 0xE45A/0x4BB9 必须 100% 幂等拒发
    try (Database reopened = new Database(dbPath.toString())) {
      int stackBefore = inventoryTotalStack(reopened, charId, "Item_WB_L017");
      for (int op : new int[] {0xB3CB, 0x7C2B}) {
        byte[] body = L017WorldBossProtocolRouter.route(
            reopened, charId, new Packet(op, new byte[0]), catalog, now.plusSeconds(20))
            .outboundPackets().get(0).body();
        check(readU32(body, 0) == WorldBossQueries.ERR_ALREADY_CLAIMED,
            "cross-restart 0x" + Integer.toHexString(op) + " must return ERR_ALREADY_CLAIMED");
      }
      for (int op : new int[] {0xE45A, 0x4BB9}) {
        byte[] body = L017WorldBossProtocolRouter.route(
            reopened, charId, new Packet(op, new byte[] {0}), catalog, now.plusSeconds(21))
            .outboundPackets().get(0).body();
        check(readU32(body, 0) == WorldBossQueries.ERR_ALREADY_CLAIMED
            && body[16] == 0 && body[17] == 1,
            "cross-restart 0x" + Integer.toHexString(op) + " must return ERR_ALREADY_CLAIMED");
      }
      check(inventoryTotalStack(reopened, charId, "Item_WB_L017") == stackBefore,
          "cross-restart replay must grant 0 extra items");
    }
    System.out.println("Case 7 (independent DAMAGE_TIER & RANK_SETTLEMENT + 10-thread concurrency + cross-restart): PASS");
  }

  private static void verifyFrozenSnapshotImmuneToPostFreezeWritesAndUnfrozenFallback(Path tmpDir)
      throws Exception {
    Path dbPath = tmpDir.resolve("frozen_snapshot_router.db");
    Path resDir = tmpDir.resolve("res_frozen");
    writeCatalogXml(resDir, true, 1);
    WorldBossCatalog catalog = L017CatalogGuard.loadCatalog(resDir).orElseThrow();
    Instant now = Instant.parse("2026-06-06T13:46:00Z");

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedInventoryCatalog(db);
      seedGuildMetadata(db);
      long acctId = new org.jfzr.data.dao.AccountDao(db).findOrCreate("l017_snap", "").id();
      int heroA = Math.toIntExact(
          new org.jfzr.data.dao.CharacterDao(db).create(acctId, 0, "SnapAlpha", 1).id());
      int heroB = Math.toIntExact(
          new org.jfzr.data.dao.CharacterDao(db).create(acctId, 1, "SnapBeta", 2).id());

      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 10_000L, now.minusSeconds(60), now.plusSeconds(600), now);
      hitMulti(db, inst.instanceId(), heroA, "SnapAlpha", 10L, 1, 6_000L, 3, now);
      hitMulti(db, inst.instanceId(), heroB, "SnapBeta", 20L, 2, 4_000L, 3, now.plusSeconds(1));
      Instant settledAt = now.plusSeconds(5);

      // 1) 终态尚未冻结前，0x0547/0x0806/0x1032 平滑回退至实时过滤视图，且零建表
      IndividualRankPage preFreeze = L017WorldBossRankCodec.decodeIndividualRankPacket(
          L017WorldBossProtocolRouter.route(
              db, heroA, new Packet(0x0547, new PacketWriter().u32(1).u32(10).toByteArray()),
              catalog, settledAt).outboundPackets().get(0));
      check(preFreeze.totalCount() == 2 && preFreeze.ranks().get(0).characterId() == heroA,
          "unfrozen terminal 0x0547 falls back cleanly");
      check(!tableExists(db, "l017_wb_rank_snapshot_meta"),
          "unfrozen terminal read-only query must not create snapshot tables");

      // 2) 通过 0xB3CB 首次领奖触发不可变快照冻结
      RouteResult firstClaim = L017WorldBossProtocolRouter.route(
          db, heroA, new Packet(0xB3CB, new byte[0]), catalog, settledAt);
      check(readU32(firstClaim.outboundPackets().get(0).body(), 0) == WorldBossQueries.RESULT_OK,
          "SnapAlpha 0xB3CB freezes snapshot and succeeds");

      // 3) 冻结后向 wb_damage_log 恶意补写入侵者并篡改 SnapAlpha 伤害为 1
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO wb_damage_log VALUES(" + inst.instanceId()
            + ", 9999, 'Intruder', 30, 1, 9999999, 10, " + settledAt.plusSeconds(5).toEpochMilli() + ")");
        st.execute("UPDATE wb_damage_log SET total_damage=1 WHERE instance_id="
            + inst.instanceId() + " AND character_id=" + heroA);
      }

      // 4) 0x0547 / 0x0806 / 0x1032 必须严格读取冻结快照，完全不受补写影响
      IndividualRankPage frozenIndiv = L017WorldBossRankCodec.decodeIndividualRankPacket(
          L017WorldBossProtocolRouter.route(
              db, heroA, new Packet(0x0547, new PacketWriter().u32(1).u32(10).toByteArray()),
              catalog, settledAt.plusSeconds(10)).outboundPackets().get(0));
      check(frozenIndiv.totalCount() == 2 && frozenIndiv.ranks().size() == 2,
          "frozen 0x0547 must ignore post-freeze intruder");
      check(frozenIndiv.ranks().get(0).characterId() == heroA
          && frozenIndiv.ranks().get(0).totalDamage() == 6_000L,
          "frozen 0x0547 rank 1 must remain SnapAlpha with 6000 damage");

      GuildRankPage frozenGuild = L017WorldBossRankCodec.decodeGuildRankPacket(
          L017WorldBossProtocolRouter.route(
              db, heroA, new Packet(0x0806, new PacketWriter().u32(1).u32(10).toByteArray()),
              catalog, settledAt.plusSeconds(10)).outboundPackets().get(0));
      check(frozenGuild.totalCount() == 2
          && frozenGuild.ranks().get(0).guildId() == 10L
          && frozenGuild.ranks().stream().noneMatch(g -> g.guildId() == 30L),
          "frozen 0x0806 must remain guild 10 #1 and ignore guild 30 intruder");

      IndividualRankPage intruderMyRank = L017WorldBossRankCodec.decodeIndividualRankPacket(
          L017WorldBossProtocolRouter.route(
              db, 9999, new Packet(0x1032, new PacketWriter().u32(10).toByteArray()),
              catalog, settledAt.plusSeconds(10)).outboundPackets().get(0));
      check(intruderMyRank.pageIndex() == 0 && intruderMyRank.ranks().isEmpty()
          && intruderMyRank.totalCount() == 2,
          "frozen 0x1032 must exclude post-freeze intruder");
    }
    System.out.println("Case 8 (frozen snapshot immune to post-freeze wb_damage_log writes & unfrozen fallback): PASS");
  }

  private static int runConcurrentClaims(
      ExecutorService pool,
      int threads,
      Database db,
      int charId,
      Packet req,
      WorldBossCatalog catalog,
      Instant now)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Long>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      futures.add(pool.submit(() -> {
        ready.countDown();
        start.await();
        RouteResult r = L017WorldBossProtocolRouter.route(db, charId, req, catalog, now);
        return readU32(r.outboundPackets().get(0).body(), 0);
      }));
    }
    ready.await();
    start.countDown();
    int okCount = 0;
    int dupCount = 0;
    for (Future<Long> f : futures) {
      long code = f.get();
      if (code == WorldBossQueries.RESULT_OK) {
        okCount++;
      } else if (code == WorldBossQueries.ERR_ALREADY_CLAIMED) {
        dupCount++;
      } else {
        throw new AssertionError("Unexpected concurrent claim error code=" + code);
      }
    }
    check(okCount == 1 && dupCount == threads - 1,
        "expected 1 OK + " + (threads - 1) + " ALREADY_CLAIMED, got ok=" + okCount + " dup=" + dupCount);
    return okCount;
  }

  private static void hitMulti(
      Database db,
      long instanceId,
      long charId,
      String name,
      long guildId,
      int classType,
      long totalDamage,
      int hits,
      Instant start)
      throws SQLException {
    long perHit = totalDamage / hits;
    long rem = totalDamage - perHit * hits;
    for (int i = 0; i < hits; i++) {
      long dmg = perHit + (i == hits - 1 ? rem : 0L);
      WorldBossService.recordDamage(
          db, instanceId, charId, name, guildId, classType, dmg, start.plusMillis(i * 10L));
    }
  }

  private static void seedGuildMetadata(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO game_guild VALUES(10, 'CrimsonBlade', 8)");
      st.execute("INSERT INTO game_guild VALUES(20, 'AzureSky', 6)");
      st.execute("INSERT INTO game_guild VALUES(30, 'IronGuard', 5)");
    }
  }

  private static void seedInventoryCatalog(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 8, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES(8101, 'Item_WB_L017', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
    }
  }

  private static void writeCatalogXml(Path resDir, boolean enabled, int bossLevel) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='%s'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='%d'/><value value='2000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(%d,%d)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='R_Main'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_L017'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(enabled, bossLevel, bossLevel, bossLevel);
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int claimRowCount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int ledgerRowCount(
      Database db, long instanceId, long charId, String channel) throws SQLException {
    if (!tableExists(db, "l017_wb_reward_ledger")) {
      return 0;
    }
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM l017_wb_reward_ledger WHERE instance_id=? AND character_id=? AND channel=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      ps.setString(3, channel);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryTotalStack(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readU32(byte[] buf, int offset) {
    PacketReader reader = new PacketReader(buf);
    if (offset > 0) {
      reader.bytes(offset);
    }
    return reader.u32();
  }

  private static long readU64(byte[] buf, int offset) {
    return ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
  }

  private static void check(boolean ok, String msg) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL L017ProtocolRoutingTest: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
