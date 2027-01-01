/* 【模块职责】离线端到端验证 L017 世界 Boss 7 条权威协议路由、类型化排行编解码、空目录守卫与 L004 隔离边界。
 * 【上游入口与下游输出】独立 main() 回归测试，使用临时 SQLite 库与临时 WorldBossInfo_CN.xml，不修改生产库。
 * 【线程模型与不变量】单 JVM 串行断言空库零建表、非空 Ranks 往返一致、catalog==null 零写入以及 0x1018/0x385F 未被劫持。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L017 路由器、编解码器或目录守卫后必须运行本测试确认全绿。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017CatalogGuard;
import org.jfzr.expansion.l017.L017WorldBossProtocolRouter;
import org.jfzr.expansion.l017.L017WorldBossProtocolRouter.RouteResult;
import org.jfzr.expansion.l017.L017WorldBossRankCodec;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankPage;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankPage;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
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
      verifyCatalogGuardFallbackAndInvalidPaths(tmpDir);
      verifyCatalogGuardCacheLifecycle(tmpDir);
      verifyTryHandleP12OnDemandCatalogLoading(tmpDir);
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

      // 断言零建表
      check(!tableExists(db, "wb_instances"), "empty DB must not create wb_instances");
      check(!tableExists(db, "wb_damage_log"), "empty DB must not create wb_damage_log");
      check(!tableExists(db, "wb_reward_claims"), "empty DB must not create wb_reward_claims");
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

      // 4 名玩家分布在 3 个公会，便于验证 3+ 玩家、2+ 公会与分页定位
      WorldBossService.recordDamage(db, inst.instanceId(), 1001L, "Alpha", 10L, 1, 1200L, now);
      WorldBossService.recordDamage(db, inst.instanceId(), 1002L, "Beta", 20L, 2, 2500L, now.plusSeconds(1));
      WorldBossService.recordDamage(db, inst.instanceId(), 1003L, "Gamma", 10L, 3, 1800L, now.plusSeconds(2));
      WorldBossService.recordDamage(db, inst.instanceId(), 1004L, "Delta", 30L, 4, 900L, now.plusSeconds(3));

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

      // 4) 恢复有效 catalog 后，0xB3CB 正常领奖成功，wb_reward_claims 写入 1 行，道具入包
      RouteResult okClaim = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xB3CB, new byte[0]), validCatalog, now.plusSeconds(10));
      check(readU32(okClaim.outboundPackets().get(0).body(), 0) == WorldBossQueries.RESULT_OK,
          "valid catalog 0xB3CB returns RESULT_OK=0");
      check(claimRowCount(db, inst.instanceId(), charId) == 1, "valid claim wrote 1 row");
      check(inventoryItemCount(db, charId, "Item_WB_L017") == 1, "valid claim granted item");

      // 5) 重复领取（使用历史兼容码 0x7C2B）返回 ERR_ALREADY_CLAIMED(5) 且不重复发道具
      RouteResult dupClaim = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0x7C2B, new byte[0]), validCatalog, now.plusSeconds(11));
      check(readU32(dupClaim.outboundPackets().get(0).body(), 0)
          == WorldBossQueries.ERR_ALREADY_CLAIMED, "duplicate 0x7C2B -> ERR_ALREADY_CLAIMED=5");
      check(inventoryItemCount(db, charId, "Item_WB_L017") == 1, "duplicate granted 0 extra items");

      // 6) 领奖后 0xE45A 与 0x1ABF 均正确反映 IsReceivable=0, IsRankRewardReceived=1
      RouteResult postReward = L017WorldBossProtocolRouter.route(
          db, charId, new Packet(0xE45A, new byte[] {0}), validCatalog, now.plusSeconds(12));
      byte[] rBody = postReward.outboundPackets().get(0).body();
      check(rBody[16] == 0 && rBody[17] == 1, "post-claim 0x9ED3 receivable=0 claimed=1");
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

  private static void verifyCatalogGuardFallbackAndInvalidPaths(Path tmpDir) throws Exception {
    Path fallbackRes = tmpDir.resolve("res_server_config_fallback");
    Path legacyPropRes = tmpDir.resolve("res_legacy_prop");
    writeCatalogXml(fallbackRes, true, 1);
    writeCatalogXml(legacyPropRes, false, 1);

    Path propsPath = tmpDir.resolve("server_fallback.properties");
    writeServerProperties(propsPath, tmpDir.resolve("fallback_unused.db"), fallbackRes);

    String prevConfig = System.getProperty("jfzr.config");
    String prevRoot = System.getProperty("jfzr.resource.root");
    String prevLegacy = System.getProperty("jfzr.resourceRoot");
    try {
      L017CatalogGuard.clearCache();
      System.clearProperty("jfzr.resource.root");
      System.clearProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.config", propsPath.toString());

      // 1) 未设置 JVM 属性时回退 ServerConfig.load().effectiveResourceRoot()
      Optional<WorldBossCatalog> fromConfig = L017CatalogGuard.loadConfiguredCatalog();
      check(fromConfig.isPresent() && fromConfig.get().enabled(),
          "loadConfiguredCatalog falls back to ServerConfig resource.root");

      // 2) jfzr.resourceRoot 优先于 ServerConfig，且 jfzr.resource.root 优先于 jfzr.resourceRoot
      System.setProperty("jfzr.resourceRoot", legacyPropRes.toString());
      Optional<WorldBossCatalog> fromLegacyProp = L017CatalogGuard.loadConfiguredCatalog();
      check(fromLegacyProp.isPresent() && !fromLegacyProp.get().enabled(),
          "jfzr.resourceRoot overrides ServerConfig");

      System.setProperty("jfzr.resource.root", fallbackRes.toString());
      Optional<WorldBossCatalog> fromPrimaryProp = L017CatalogGuard.loadConfiguredCatalog();
      check(fromPrimaryProp.isPresent() && fromPrimaryProp.get().enabled(),
          "jfzr.resource.root overrides jfzr.resourceRoot");

      // 3) 非法路径字符（如 NUL 字节）安全降级为 Optional.empty() 不抛异常
      System.setProperty("jfzr.resource.root", "bad\u0000path");
      check(L017CatalogGuard.loadConfiguredCatalog().isEmpty(),
          "invalid path with NUL degrades to Optional.empty()");

      // 4) ServerConfig.load() 抛出 RuntimeException 时安全降级为 Optional.empty()
      System.clearProperty("jfzr.resource.root");
      System.clearProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.config", tmpDir.resolve("missing_server.properties").toString());
      check(L017CatalogGuard.loadConfiguredCatalog().isEmpty(),
          "broken ServerConfig degrades to Optional.empty()");
    } finally {
      restoreProperty("jfzr.config", prevConfig);
      restoreProperty("jfzr.resource.root", prevRoot);
      restoreProperty("jfzr.resourceRoot", prevLegacy);
      L017CatalogGuard.clearCache();
    }
    System.out.println("Case 6 (ServerConfig fallback & InvalidPathException/RuntimeException guard): PASS");
  }

  private static void verifyCatalogGuardCacheLifecycle(Path tmpDir) throws Exception {
    Path cacheRes = tmpDir.resolve("res_cache_lifecycle");
    writeCatalogXml(cacheRes, true, 1);
    Path xmlPath = cacheRes.resolve("Common/Database/WorldBossInfo_CN.xml");
    try {
      L017CatalogGuard.clearCache();
      check(!L017CatalogGuard.hasCachedCatalog(), "cache empty after clearCache()");

      // 1) 同路径未变更：缓存命中返回同一实例，避免重复读盘/解析/SHA-256
      WorldBossCatalog first = L017CatalogGuard.loadCatalog(cacheRes).orElseThrow();
      WorldBossCatalog second = L017CatalogGuard.loadCatalog(cacheRes).orElseThrow();
      check(L017CatalogGuard.hasCachedCatalog(), "cache populated after loadCatalog");
      check(first == second, "unchanged XML hits cache and returns same instance");

      // 2) 热更新内容并推进 mtime：自动失效并重新加载
      long prevMtime = Files.getLastModifiedTime(xmlPath).toMillis();
      writeCatalogXml(cacheRes, false, 1);
      Files.setLastModifiedTime(xmlPath, FileTime.fromMillis(prevMtime + 2_000L));
      WorldBossCatalog updated = L017CatalogGuard.loadCatalog(cacheRes).orElseThrow();
      check(updated != first && !updated.enabled(), "updated mtime reloads catalog");

      // 3) 文件被删除：自动降级为 Optional.empty()
      Files.delete(xmlPath);
      check(L017CatalogGuard.loadCatalog(cacheRes).isEmpty(), "deleted XML degrades to empty");

      // 4) 文件恢复后可重新加载，clearCache() 强制重读
      writeCatalogXml(cacheRes, true, 1);
      WorldBossCatalog restored = L017CatalogGuard.loadCatalog(cacheRes).orElseThrow();
      check(restored.enabled(), "restored XML reloads enabled catalog");
      L017CatalogGuard.clearCache();
      WorldBossCatalog forcedReload = L017CatalogGuard.loadCatalog(cacheRes).orElseThrow();
      check(forcedReload != restored, "clearCache() forces reload from disk");
    } finally {
      L017CatalogGuard.clearCache();
    }
    System.out.println("Case 7 (mtime cache hit, hot-reload, delete degradation & clearCache): PASS");
  }

  private static void verifyTryHandleP12OnDemandCatalogLoading(Path tmpDir) throws Exception {
    check(!L017WorldBossProtocolRouter.requiresCatalog(0x0547), "0x0547 requiresCatalog=false");
    check(!L017WorldBossProtocolRouter.requiresCatalog(0x0806), "0x0806 requiresCatalog=false");
    check(!L017WorldBossProtocolRouter.requiresCatalog(0x1032), "0x1032 requiresCatalog=false");
    check(!L017WorldBossProtocolRouter.requiresCatalog(0x1ABF), "0x1ABF requiresCatalog=false");
    check(!L017WorldBossProtocolRouter.requiresCatalog(0xB804), "0xB804 requiresCatalog=false");
    check(!L017WorldBossProtocolRouter.requiresCatalog(0xE45A), "0xE45A requiresCatalog=false");
    check(L017WorldBossProtocolRouter.requiresCatalog(0xB3CB), "0xB3CB requiresCatalog=true");
    check(L017WorldBossProtocolRouter.requiresCatalog(0x7C2B), "0x7C2B requiresCatalog=true");

    Path p12Res = tmpDir.resolve("res_p12_ondemand");
    writeCatalogXml(p12Res, true, 1);
    Path dbPath = tmpDir.resolve("p12_ondemand.db");
    Path propsPath = tmpDir.resolve("p12_ondemand.properties");
    writeServerProperties(propsPath, dbPath, p12Res);

    String prevConfig = System.getProperty("jfzr.config");
    String prevRoot = System.getProperty("jfzr.resource.root");
    String prevLegacy = System.getProperty("jfzr.resourceRoot");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      System.clearProperty("jfzr.resource.root");
      System.clearProperty("jfzr.resourceRoot");
      System.setProperty("jfzr.config", propsPath.toString());

      Database db = new Database(dbPath.toString());
      db.applySchema();
      ServerConfig config = ServerConfig.load();
      try (GameContext ctx = newOfflineGameContext(config, db)) {
        Session session = new Session("l017-p12-test", channel, Stage.GAME);
        session.characterId(1001);

        // 只读查榜（0x0547/0x0806/0x1032）与刷新（0x1ABF）均不触发目录加载
        L017CatalogGuard.clearCache();
        for (int op : new int[] {0x0547, 0x0806, 0x1032, 0x1ABF}) {
          boolean handled =
              L017WorldBossProtocolRouter.tryHandleP12(ctx, session, new Packet(op, new byte[0]));
          check(handled, "tryHandleP12 handles read-only/refresh op=0x" + Integer.toHexString(op));
          check(!L017CatalogGuard.hasCachedCatalog(),
              "read-only/refresh op=0x" + Integer.toHexString(op) + " must not load catalog");
        }

        // 领奖协议 0xB3CB 与历史兼容码 0x7C2B 按需通过 ServerConfig 回退加载目录
        boolean claimAuth = L017WorldBossProtocolRouter.tryHandleP12(
            ctx, session, new Packet(0xB3CB, new byte[0]));
        check(claimAuth && L017CatalogGuard.hasCachedCatalog(),
            "0xB3CB triggers on-demand catalog load via ServerConfig fallback");

        L017CatalogGuard.clearCache();
        boolean claimLegacy = L017WorldBossProtocolRouter.tryHandleP12(
            ctx, session, new Packet(0x7C2B, new byte[0]));
        check(claimLegacy && L017CatalogGuard.hasCachedCatalog(),
            "0x7C2B triggers on-demand catalog load via ServerConfig fallback");

        // 非法路径下：只读查榜仍不受影响，领奖安全降级不抛异常
        L017CatalogGuard.clearCache();
        System.setProperty("jfzr.resource.root", "invalid\u0000root");
        check(L017WorldBossProtocolRouter.tryHandleP12(
            ctx, session, new Packet(0x0547, new byte[0])), "0x0547 unaffected by invalid root");
        check(!L017CatalogGuard.hasCachedCatalog(), "0x0547 still skips catalog load");
        check(L017WorldBossProtocolRouter.tryHandleP12(
            ctx, session, new Packet(0xB3CB, new byte[0])), "0xB3CB safely degrades on invalid root");
      }
    } finally {
      channel.finishAndReleaseAll();
      NpcClassifier.bindDatabase(null);
      restoreProperty("jfzr.config", prevConfig);
      restoreProperty("jfzr.resource.root", prevRoot);
      restoreProperty("jfzr.resourceRoot", prevLegacy);
      L017CatalogGuard.clearCache();
    }
    System.out.println("Case 8 (tryHandleP12 on-demand catalog loading & zero I/O for read-only): PASS");
  }

  private static GameContext newOfflineGameContext(ServerConfig config, Database db)
      throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void writeServerProperties(Path propsPath, Path dbPath, Path resourceRoot)
      throws Exception {
    String content =
        "db.path=" + escapePropsPath(dbPath) + "\n"
            + "resource.root=" + escapePropsPath(resourceRoot) + "\n";
    Files.writeString(propsPath, content, StandardCharsets.UTF_8);
  }

  private static String escapePropsPath(Path path) {
    return path.toAbsolutePath().normalize().toString().replace("\\", "\\\\");
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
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

  private static int inventoryItemCount(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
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
