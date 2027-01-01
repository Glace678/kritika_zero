/* 【模块职责】验证 RefreshWorldBoss (0x1ABF) 闭环推送与 6 条 RankSystem 世界领主装配及反假成功契约。
 * 【上游入口与下游输出】调用 RaidInstanceService.handlePacket、WorldBossQueries.handleRankSystemPacket 与 P12BinaryWireCodec。
 * 【线程模型与不变量】隔离临时 SQLite 库与 Netty EmbeddedChannel；空库零建表，0x7C2B 失败全返回非零错误码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动世界领主刷新、排行装配或领奖映射后重跑本测试与全部既有 WorldBoss 回归。
 */

package org.jfzr.world.zenithboss;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class WorldBossRefreshAndRankRegression {
  private WorldBossRefreshAndRankRegression() {}

  public static void main(String[] args) throws Exception {
    verifyRefreshWorldBossEmptyActiveAndOverdue();
    verifyRefreshWorldBossEncryptedAndNullChannel();
    verifyRankSystemPaginationAndResultIsolation();
    verifyDamageRewardAntiFakeSuccessAndAuthoritativeClaim();
    verifyPureFutureScheduledRefresh();
    verifyExpiredUpdateTimeAndHighHpBasisPoints();
    verifyBoundaryHpPercentSupersededWindowAndRewardFallback();
    System.out.println("PASS WorldBossRefreshAndRankRegression: all 7 suites passed");
  }

  private static void verifyRefreshWorldBossEmptyActiveAndOverdue() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-refresh-1abf-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      EmbeddedChannel channel = new EmbeddedChannel();
      Session session = new Session("wb-test", channel, Stage.GAME);
      Packet req = new Packet(RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);

      // 1. Empty DB: Result=0, INACTIVE, no table created, 0xD479 & 0x9ED3 pushed.
      Map<String, Object> emptyOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, session, req, emptyOv);
      check(Integer.valueOf(0).equals(emptyOv.get("Result")), "empty 0x1ABF Result=0");
      check("INACTIVE".equals(emptyOv.get("WindowStatus")), "empty WindowStatus=INACTIVE");
      check(Long.valueOf(0L).equals(emptyOv.get("RemainingSeconds")), "empty RemainingSeconds=0");
      check(Long.valueOf(0L).equals(emptyOv.get("Hp")), "empty Hp=0");
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "empty 0x1ABF must not create wb_instances");
      }
      Packet[] emptyFrames = readTwoFrames(channel);
      check(emptyFrames[0].opcode() == 0xD479 && emptyFrames[1].opcode() == 0x9ED3,
          "empty 0x1ABF must push 0xD479 then 0x9ED3");
      var emptyInfo = NativeStructuredCodec.decode(0xD479, emptyFrames[0].body());
      var emptyRew = NativeStructuredCodec.decode(0x9ED3, emptyFrames[1].body());
      check(Long.valueOf(0L).equals(emptyInfo.values().get("Hp")), "empty 0xD479 Hp=0");
      check(Long.valueOf(0L).equals(emptyRew.values().get("IsReceivable")), "empty 0x9ED3 not receivable");

      // 2. Active instance: live Hp, RemainingSeconds > 0, WindowStatus=ACTIVE.
      Instant now = Instant.now();
      var active = WorldBossService.spawnInstance(
          db, 2, 70, "StageWB", "NpcWB", 10_000L,
          now.minusSeconds(30), now.plusSeconds(600), now);
      WorldBossService.recordDamage(
          db, active.instanceId(), 101L, "Hero101", 500L, 3, 2_500L, now);

      Map<String, Object> activeOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, session, req, activeOv);
      check(Integer.valueOf(0).equals(activeOv.get("Result")), "active 0x1ABF Result=0");
      check(Integer.valueOf(2).equals(activeOv.get("BossIndex")), "active BossIndex=2");
      check(Integer.valueOf(70).equals(activeOv.get("BossLevel")), "active BossLevel=70");
      check(Long.valueOf(7_500L).equals(activeOv.get("Hp")), "active Hp=7500");
      check("ACTIVE".equals(activeOv.get("WindowStatus")), "active WindowStatus=ACTIVE");
      long rem = ((Number) activeOv.get("RemainingSeconds")).longValue();
      check(rem > 500L && rem <= 600L, "active RemainingSeconds in (500,600], got " + rem);

      Packet[] activeFrames = readTwoFrames(channel);
      check(activeFrames[0].opcode() == 0xD479 && activeFrames[1].opcode() == 0x9ED3,
          "active 0x1ABF pushes 0xD479 & 0x9ED3");
      var activeInfo = NativeStructuredCodec.decode(0xD479, activeFrames[0].body());
      check(Long.valueOf(7_500L).equals(activeInfo.values().get("Hp")), "0xD479 Hp=7500");
      check(Long.valueOf(2_500L).equals(activeInfo.values().get("DealtDamage")),
          "0xD479 DealtDamage=2500");

      // 3. Overdue active instance: lazily transitions to EXPIRED and pushes receivable 0x9ED3.
      Instant pastStart = now.minusSeconds(1200);
      Instant pastEnd = now.minusSeconds(60);
      var overdue = WorldBossService.spawnInstance(
          db, 3, 75, "StageOld", "NpcOld", 5_000L, pastStart, pastEnd, pastStart.plusSeconds(10));
      // Expire active first so latestInstance sees overdue after we clear active.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM wb_instances WHERE instance_id=" + active.instanceId());
      }
      WorldBossService.recordDamage(
          db, overdue.instanceId(), 101L, "Hero101", 500L, 3, 1_200L, pastStart.plusSeconds(20));

      Map<String, Object> expOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, session, req, expOv);
      check(Integer.valueOf(0).equals(expOv.get("Result")), "overdue 0x1ABF Result=0");
      check("EXPIRED".equals(expOv.get("WindowStatus")), "overdue WindowStatus=EXPIRED");
      check(Long.valueOf(0L).equals(expOv.get("RemainingSeconds")), "overdue RemainingSeconds=0");
      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, overdue.instanceId()).orElseThrow();
        check("EXPIRED".equals(reloaded.status()), "wb_instances lazily updated to EXPIRED");
      }
      Packet[] expFrames = readTwoFrames(channel);
      var expRew = NativeStructuredCodec.decode(0x9ED3, expFrames[1].body());
      check(Long.valueOf(1L).equals(expRew.values().get("IsReceivable")),
          "overdue 0x9ED3 must be receivable for contributor");
      channel.close();
      System.out.println("Suite 1 (0x1ABF empty/active/overdue closure): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyRefreshWorldBossEncryptedAndNullChannel() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-refresh-crypt-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Packet req = new Packet(RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);

      // Null session and null channel must not throw NPE.
      Map<String, Object> noChanOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, null, req, noChanOv);
      check(Integer.valueOf(0).equals(noChanOv.get("Result")), "null session safe");
      Session nullChanSession = new Session("no-chan", null, Stage.GAME);
      Map<String, Object> noChanOv2 = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, nullChanSession, req, noChanOv2);
      check(Integer.valueOf(0).equals(noChanOv2.get("Result")), "null channel safe");

      // Encrypted channel: verify frames are encrypted at CRYPT_OFFSET and decrypt cleanly.
      EmbeddedChannel channel = new EmbeddedChannel();
      Session encSession = new Session("wb-crypt", channel, Stage.GAME);
      encSession.enableCrypt(12345, 67890);
      ICryptor clientDec = CryptorFactory.clientUplink(67890);

      Map<String, Object> encOv = new LinkedHashMap<>();
      RaidInstanceService.handlePacket(dao, 101, encSession, req, encOv);
      check(Integer.valueOf(0).equals(encOv.get("Result")), "encrypted 0x1ABF Result=0");
      for (int expectedOp : new int[] {0xD479, 0x9ED3}) {
        ByteBuf buf = channel.readOutbound();
        check(buf != null, "expected encrypted frame for 0x" + Integer.toHexString(expectedOp));
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        buf.release();
        clientDec.decodeInPlace(raw, FrameCodec.CRYPT_OFFSET, raw.length - FrameCodec.CRYPT_OFFSET);
        check(FrameCodec.peekOpcode(raw) == expectedOp,
            "decrypted opcode must match 0x" + Integer.toHexString(expectedOp));
      }
      channel.close();
      System.out.println("Suite 2 (0x1ABF encrypted & null-channel safety): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyRankSystemPaginationAndResultIsolation() throws Exception {
    for (int op : WorldBossQueries.RANK_SYSTEM_OPCODES) {
      check(WorldBossQueries.supportsRankSystemOpcode(op), "supports 0x" + Integer.toHexString(op));
    }
    check(!WorldBossQueries.supportsRankSystemOpcode(0x0492), "must not claim non-WB opcode");

    Path tmpDir = Files.createTempDirectory("wb-rank-pack-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-22T12:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 4, 65, "StageR", "NpcR", 100_000L, t0, t0.plusSeconds(600), t0);

      // Seed 12 players across 3 guilds; char 102 is individual rank #2 (dmg 9000) in guild 200
      // whose guild total is #1 (25000 = 8000+9000+8000), while guild 100 has 10000 (#2)
      // and guild 300 has 5000 (#3).
      WorldBossService.recordDamage(db, inst.instanceId(), 101L, "P1", 100L, 1, 10_000L, t0.plusSeconds(1));
      WorldBossService.recordDamage(db, inst.instanceId(), 102L, "P2", 200L, 2, 9_000L, t0.plusSeconds(2));
      WorldBossService.recordDamage(db, inst.instanceId(), 103L, "P3", 200L, 3, 8_000L, t0.plusSeconds(3));
      WorldBossService.recordDamage(db, inst.instanceId(), 104L, "P4", 200L, 4, 8_000L, t0.plusSeconds(4));
      WorldBossService.recordDamage(db, inst.instanceId(), 105L, "P5", 300L, 5, 5_000L, t0.plusSeconds(5));
      for (int i = 6; i <= 11; i++) {
        WorldBossService.recordDamage(
            db, inst.instanceId(), 100L + i, "P" + i, 0L, 1, 1_000L - i * 10L, t0.plusSeconds(i));
      }
      // Finisher char 112 kills the boss (remaining HP = 54,490 -> deals 54,490 and becomes rank #1).
      var kill = WorldBossService.recordDamage(
          db, inst.instanceId(), 112L, "Finisher", 0L, 7, 100_000L, t0.plusSeconds(20));
      check(kill.killedNow(), "boss killed by char 112");

      // 0x0547 Individual rank page 2 of 2 (12 total -> 2 items on page 2).
      Map<String, Object> indivOv = new LinkedHashMap<>();
      Packet indivReq = new Packet(WorldBossQueries.OP_WB_INDIV_RANK, new PacketWriter().u32(2).toByteArray());
      WorldBossQueries.handleRankSystemPacket(dao, 102, null, indivReq, indivOv, null, t0.plusSeconds(30));
      var indivDec = roundTripRankPage(WorldBossQueries.OP_WB_INDIV_RANK, indivOv, false);
      check(Long.valueOf(0L).equals(indivDec.get("Result")), "0x0547 Result=0");
      check(Long.valueOf(2L).equals(indivDec.get("PageIndex")), "0x0547 PageIndex=2");
      check(Long.valueOf(2L).equals(indivDec.get("PageCount")), "0x0547 PageCount=2");
      check(Long.valueOf(12L).equals(indivDec.get("TotalCount")), "0x0547 TotalCount=12");
      check(Long.valueOf(2L).equals(indivDec.get("RanksCount")), "0x0547 page 2 has 2 items");

      // 0x0806 Guild rank (3 guilds -> 1 page).
      Map<String, Object> guildOv = new LinkedHashMap<>();
      Packet guildReq = new Packet(WorldBossQueries.OP_WB_GUILD_RANK, new PacketWriter().u32(1).toByteArray());
      WorldBossQueries.handleRankSystemPacket(dao, 102, null, guildReq, guildOv, null, t0.plusSeconds(30));
      var guildDec = roundTripRankPage(WorldBossQueries.OP_WB_GUILD_RANK, guildOv, true);
      check(Long.valueOf(0L).equals(guildDec.get("Result")), "0x0806 Result=0");
      check(Long.valueOf(1L).equals(guildDec.get("PageIndex")), "0x0806 PageIndex=1");
      check(Long.valueOf(1L).equals(guildDec.get("PageCount")), "0x0806 PageCount=1");
      check(Long.valueOf(3L).equals(guildDec.get("TotalCount")), "0x0806 TotalCount=3");
      check(Long.valueOf(3L).equals(guildDec.get("RanksCount")), "0x0806 has 3 guild items");

      // 0x1032 Individual my rank (char 111 is rank #12 -> page 2).
      Map<String, Object> myOv = new LinkedHashMap<>();
      Packet myReq = new Packet(WorldBossQueries.OP_WB_INDIV_MY, new byte[0]);
      WorldBossQueries.handleRankSystemPacket(dao, 111, null, myReq, myOv, null, t0.plusSeconds(30));
      var myDec = roundTripRankPage(WorldBossQueries.OP_WB_INDIV_MY, myOv, false);
      check(Long.valueOf(0L).equals(myDec.get("Result")), "0x1032 Result=0");
      check(Long.valueOf(2L).equals(myDec.get("PageIndex")), "0x1032 PageIndex=2 for rank #12");
      check(Long.valueOf(12L).equals(myDec.get("TotalCount")), "0x1032 TotalCount=12");
      check(Long.valueOf(2L).equals(myDec.get("RanksCount")), "0x1032 page 2 has 2 items");

      // 0x8C25 Contribution list (Type=1 -> 12 players, 0 guilds).
      Map<String, Object> contribOv = new LinkedHashMap<>();
      Packet contribReq = new Packet(WorldBossQueries.OP_WB_CONTRIB, new PacketWriter().u32(1).toByteArray());
      WorldBossQueries.handleRankSystemPacket(dao, 102, null, contribReq, contribOv, null, t0.plusSeconds(30));
      var contribDec = roundTripContrib(contribOv);
      check(Long.valueOf(1L).equals(contribDec.get("Type")), "0x8C25 Type=1");
      check(Long.valueOf(12L).equals(contribDec.get("PlayerRank")), "0x8C25 12 PlayerRank items");
      check(Long.valueOf(0L).equals(contribDec.get("GuildRank")), "0x8C25 empty GuildRank for Type=1");

      // 0xB010 GetWorldBossResult: Individual (rank 3, total 12, dmg 9000) vs Guild (rank 1, total 3, dmg 25000).
      Map<String, Object> resOv = new LinkedHashMap<>();
      Packet resReq = new Packet(WorldBossQueries.OP_WB_RESULT, new byte[0]);
      WorldBossQueries.handleRankSystemPacket(dao, 102, null, resReq, resOv, null, t0.plusSeconds(30));
      var resDec = roundTrip(WorldBossQueries.OP_WB_RESULT, resOv);
      check(Long.valueOf(4L).equals(resDec.get("Index")), "0xB010 Index=4");
      check(Long.valueOf(65L).equals(resDec.get("Level")), "0xB010 Level=65");
      check(Long.valueOf(0L).equals(resDec.get("HpPercent")), "0xB010 HpPercent=0");
      check("Finisher".equals(resDec.get("PlayerName")), "0xB010 FinishData.PlayerName=Finisher");
      check(Long.valueOf(7L).equals(resDec.get("ClassType")), "0xB010 ClassType=7");
      check(Boolean.TRUE.equals(resDec.get("IsOvercome")), "0xB010 IsOvercome=true");
      // Individual fields (indices 10,11,12 -> first occurrence uses base name in decodeFields)
      check(Long.valueOf(3L).equals(resDec.get("Rank")), "0xB010 Individual.Rank=3");
      check(Long.valueOf(12L).equals(resDec.get("TotalRank")), "0xB010 Individual.TotalRank=12");
      check(Long.valueOf(9_000L).equals(resDec.get("Contribute")), "0xB010 Individual.Contribute=9000");
      // Guild fields (indices 14,15,16 -> duplicate names use indexedKey in decodeFields)
      check(Long.valueOf(1L).equals(resDec.get("Rank_14")), "0xB010 Guild.Rank=1 (no collision)");
      check(Long.valueOf(3L).equals(resDec.get("TotalRank_15")), "0xB010 Guild.TotalRank=3");
      check(Long.valueOf(25_000L).equals(resDec.get("Contribute_16")), "0xB010 Guild.Contribute=25000");
      System.out.println("Suite 3 (RankSystem 0x0547/0x0806/0x1032/0x8C25/0xB010 wire): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyDamageRewardAntiFakeSuccessAndAuthoritativeClaim() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Reward", 2);
    Path tmpDir = Files.createTempDirectory("wb-claim-7c2b-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-22T14:00:00Z");
      Packet claimReq = new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]);

      // 1. Invalid character -> non-zero.
      assertClaimCode(dao, 0, claimReq, catalog, t0, WorldBossQueries.ERR_INVALID_CHARACTER);
      // 2. Missing catalog -> non-zero (never fake success!).
      assertClaimCode(dao, 101, claimReq, null, t0, WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
      // 3. Empty DB -> ERR_NOT_FOUND and no schema created.
      assertClaimCode(dao, 101, claimReq, catalog, t0, WorldBossQueries.ERR_NOT_FOUND);
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "empty 0x7C2B must not create schema");
      }

      // 4. Active boss -> ERR_NOT_FINISHED.
      var wb1 = WorldBossService.spawnInstance(
          db, 0, 1, "S1", "N1", 1000L, t0, t0.plusSeconds(300), t0);
      WorldBossService.recordDamage(db, wb1.instanceId(), 101L, "Hero101", 0L, 1, 400L, t0.plusSeconds(5));
      WorldBossService.recordDamage(db, wb1.instanceId(), 102L, "Hero102", 0L, 1, 200L, t0.plusSeconds(6));
      assertClaimCode(dao, 101, claimReq, catalog, t0.plusSeconds(10), WorldBossQueries.ERR_NOT_FINISHED);

      // Kill wb1.
      WorldBossService.recordDamage(db, wb1.instanceId(), 101L, "Hero101", 0L, 1, 400L, t0.plusSeconds(20));

      // 5. Non-contributor -> ERR_NO_CONTRIBUTION.
      assertClaimCode(dao, 999, claimReq, catalog, t0.plusSeconds(25), WorldBossQueries.ERR_NO_CONTRIBUTION);

      // 6. Inventory full -> ERR_INVENTORY_FULL + atomic rollback.
      seedInventory(db, 101L, 1);
      seedItem(db, 5101L, "Item_WB_Reward", "CONSUME_TAB", 99);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab) VALUES(101,"
            + SlotKey.of(0) + ",0,10,0,'Filler',9001,'LOW',0,1,0,1)");
      }
      assertClaimCode(dao, 101, claimReq, catalog, t0.plusSeconds(30), WorldBossQueries.ERR_INVENTORY_FULL);
      check(inventoryCount(db, 101L, "Item_WB_Reward") == 0, "no item granted on inventory_full");

      // 7. Free slot -> normal claim succeeds with Result=0 and item granted in character_inventory.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM character_inventory WHERE character_id=101 AND slot_index=0");
      }
      assertClaimCode(dao, 101, claimReq, catalog, t0.plusSeconds(35), WorldBossQueries.RESULT_OK);
      check(inventoryCount(db, 101L, "Item_WB_Reward") == 1, "reward item granted via RewardInventory");

      // 8. Duplicate claim -> ERR_ALREADY_CLAIMED, item not duplicated.
      assertClaimCode(dao, 101, claimReq, catalog, t0.plusSeconds(40), WorldBossQueries.ERR_ALREADY_CLAIMED);
      check(inventoryCount(db, 101L, "Item_WB_Reward") == 1, "duplicate claim must not add items");

      // 9. Superseded window: char 102 did not claim wb1, then wb2 spawns -> ERR_WINDOW_SUPERSEDED.
      Instant t2 = t0.plusSeconds(600);
      WorldBossService.spawnInstance(db, 0, 1, "S2", "N2", 1000L, t2, t2.plusSeconds(300), t2);
      assertClaimCode(dao, 102, claimReq, catalog, t2.plusSeconds(10), WorldBossQueries.ERR_WINDOW_SUPERSEDED);
      System.out.println("Suite 4 (0x7C2B anti-fake-success & authoritative claim): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyPureFutureScheduledRefresh() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-refresh-scheduled-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      EmbeddedChannel channel = new EmbeddedChannel();
      Session session = new Session("wb-sched", channel, Stage.GAME);
      Instant t0 = Instant.parse("2026-12-25T10:00:00Z");
      Instant bStart = t0.plusSeconds(1800);
      Instant bEnd = bStart.plusSeconds(600);
      WorldBossService.spawnInstance(db, 1, 50, "StageFut", "NpcFut", 20_000L, bStart, bEnd, t0);

      // Before B.windowStart: WindowStatus="SCHEDULED", RemainingSeconds=0, 0x9ED3 IsReceivable=0.
      Map<String, Object> schedOv = new LinkedHashMap<>();
      WorldBossQueries.refreshWorldBoss(dao, 101, session, schedOv, t0.plusSeconds(60));
      check(Integer.valueOf(WorldBossQueries.RESULT_OK).equals(schedOv.get("Result")),
          "scheduled 0x1ABF Result=0");
      check("SCHEDULED".equals(schedOv.get("WindowStatus")),
          "scheduled 0x1ABF WindowStatus=SCHEDULED, got " + schedOv.get("WindowStatus"));
      check(Long.valueOf(0L).equals(schedOv.get("RemainingSeconds")),
          "scheduled 0x1ABF RemainingSeconds=0, got " + schedOv.get("RemainingSeconds"));
      Packet[] schedFrames = readTwoFrames(channel);
      var schedRew = NativeStructuredCodec.decode(0x9ED3, schedFrames[1].body());
      check(Long.valueOf(0L).equals(schedRew.values().get("IsReceivable")),
          "scheduled 0x9ED3 IsReceivable=0");

      // Inside [B.windowStart, B.windowEnd): WindowStatus="ACTIVE", RemainingSeconds == B.windowEnd - now.
      Instant inWindow = bStart.plusSeconds(120);
      Map<String, Object> activeOv = new LinkedHashMap<>();
      WorldBossQueries.refreshWorldBoss(dao, 101, session, activeOv, inWindow);
      check("ACTIVE".equals(activeOv.get("WindowStatus")),
          "in-window 0x1ABF WindowStatus=ACTIVE, got " + activeOv.get("WindowStatus"));
      check(Long.valueOf(bEnd.getEpochSecond() - inWindow.getEpochSecond())
          .equals(activeOv.get("RemainingSeconds")),
          "in-window 0x1ABF RemainingSeconds must equal windowEnd - now");
      readTwoFrames(channel);
      channel.close();
      System.out.println("Suite 5 (pure future scheduled 0x1ABF SCHEDULED -> ACTIVE): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyExpiredUpdateTimeAndHighHpBasisPoints() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_HiHp", 1);
    Path tmpDir = Files.createTempDirectory("wb-time-hp-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedInventory(db, 101L, 8);
      seedItem(db, 5201L, "Item_WB_HiHp", "CONSUME_TAB", 99);

      Instant nowWall = Instant.now();
      Instant start = nowWall.minusSeconds(900);
      Instant end = nowWall.minusSeconds(300);
      long maxHp = 1_000_000_000_000_000L;
      long damage = 500_000_000_000_000L;
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "StageHi", "NpcHi", maxHp, start, end, start.plusSeconds(5));
      WorldBossService.recordDamage(
          db, inst.instanceId(), 101L, "Hero101", 0L, 1, damage, start.plusSeconds(10));
      WorldBossService.expireOverdue(db, end.plusSeconds(1));

      long expectedTicks = WorldBossQueries.toDotNetTicks(end.getEpochSecond());
      Packet resReq = new Packet(WorldBossQueries.OP_WB_RESULT, new byte[0]);

      // Assembly path at windowEnd + 10s and windowEnd + 300s.
      Map<String, Object> ov10 = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, resReq, ov10, catalog, end.plusSeconds(10));
      var dec10 = roundTrip(WorldBossQueries.OP_WB_RESULT, ov10);
      check(Long.valueOf(expectedTicks).equals(dec10.get("UpdateTime")),
          "0xB010 at windowEnd+10s UpdateTime must equal toDotNetTicks(windowEndEpoch)");

      Map<String, Object> ov300 = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, resReq, ov300, catalog, end.plusSeconds(300));
      var dec300 = roundTrip(WorldBossQueries.OP_WB_RESULT, ov300);
      check(Long.valueOf(expectedTicks).equals(dec300.get("UpdateTime")),
          "0xB010 at windowEnd+300s UpdateTime must equal toDotNetTicks(windowEndEpoch)");

      // WorldBossRankRoutes path (uses wall clock, which is > end) must also anchor to windowEndEpoch.
      Map<String, Object> routeResOv = new LinkedHashMap<>();
      WorldBossRankRoutes.handleRankSystemPacket(dao, 101, null, resReq, routeResOv, catalog, end.plusSeconds(300), false);
      var routeResDec = roundTrip(WorldBossQueries.OP_WB_RESULT, routeResOv);
      check(Long.valueOf(expectedTicks).equals(routeResDec.get("UpdateTime")),
          "WorldBossRankRoutes 0xB010 unkilled UpdateTime must equal toDotNetTicks(windowEndEpoch)");

      // 0x9ED3 BossHp basis-point encoding for 5e14 / 1e15 == 5000.
      Packet rewPkt = WorldBossQueries.rewardPacket(db, 101L, end.plusSeconds(10));
      var rewDec = NativeStructuredCodec.decode(0x9ED3, rewPkt.body());
      check(Long.valueOf(5_000L).equals(rewDec.values().get("BossHp")),
          "0x9ED3 BossHp for 5e14/1e15 must be 5000, got " + rewDec.values().get("BossHp"));

      // 0x7C2B Assembly path returns Hp=5000 on successful claim.
      Packet claimReq = new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]);
      Map<String, Object> claimOv = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, claimReq, claimOv, catalog, end.plusSeconds(10));
      var claimDec = roundTrip(WorldBossQueries.OP_WB_DMG_REWARD, claimOv);
      check(Long.valueOf(0L).equals(claimDec.get("Result"))
          && Long.valueOf(5_000L).equals(claimDec.get("Hp")),
          "0x7C2B assembly must return Result=0 and Hp=5000, got " + claimDec);

      // 0x7C2B WorldBossRankRoutes path also encodes Hp=5000 (Result=2 already claimed).
      Map<String, Object> routeClaimOv = new LinkedHashMap<>();
      WorldBossRankRoutes.handleRankSystemPacket(dao, 101, null, claimReq, routeClaimOv, catalog, end.plusSeconds(10), false);
      var routeClaimDec = roundTrip(WorldBossQueries.OP_WB_DMG_REWARD, routeClaimOv);
      check(Long.valueOf(5_000L).equals(routeClaimDec.get("Hp")),
          "0x7C2B WorldBossRankRoutes must encode Hp=5000, got " + routeClaimDec);

      System.out.println("Suite 6 (0xB010 stable UpdateTime & 1e15 HP basis-point 0x7C2B/0x9ED3): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyBoundaryHpPercentSupersededWindowAndRewardFallback() throws Exception {
    WorldBossCatalog catalog = singleItemCatalog("Item_WB_Boundary", 1);
    String multiLevelXml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel>
            <item><key value='1'/><value value='1000'/></item>
            <item><key value='2'/><value value='2000'/></item>
            <item><key value='3'/><value value='3000'/></item>
            <item><key value='4'/><value value='4000'/></item>
            <item><key value='5'/><value value='10000'/></item>
          </HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,5)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='FinishR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='FinishR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='FinishR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_WB_Boundary'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    WorldBossCatalog multiLevelCatalog = WorldBossXml.read(multiLevelXml.getBytes(StandardCharsets.UTF_8));
    Path tmpDir = Files.createTempDirectory("wb-boundary-");
    try (Database db = openDb(tmpDir)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-27T10:00:00Z");

      // 1) 0xB010 HpPercent overflow safety (Long.MAX_VALUE / 2) and residual HP lower bound (1 / 10_000).
      check(WorldBossRankRoutes.encodeHpPercent(Long.MAX_VALUE / 2L, Long.MAX_VALUE) == 50L,
          "encodeHpPercent must not overflow for Long.MAX_VALUE / 2");
      check(WorldBossRankRoutes.encodeHpPercent(1L, 10_000L) == 1L,
          "encodeHpPercent must keep 1% lower bound for non-zero residual HP");
      check(WorldBossRankRoutes.encodeHpPercent(0L, 10_000L) == 0L,
          "encodeHpPercent must return 0 for zero HP");

      var bigHp = WorldBossService.spawnInstance(
          db, 0, 1, "StageBig", "NpcBig", Long.MAX_VALUE, t0, t0.plusSeconds(600), t0);
      try (Connection conn = db.open();
          var ps = conn.prepareStatement("UPDATE wb_instances SET current_hp=?, window_end=0 WHERE instance_id=?")) {
        ps.setLong(1, Long.MAX_VALUE / 2L);
        ps.setLong(2, bigHp.instanceId());
        ps.executeUpdate();
      }
      Packet resReq = new Packet(WorldBossQueries.OP_WB_RESULT, new byte[0]);
      Map<String, Object> bigOv = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, resReq, bigOv, catalog, t0.plusSeconds(10));
      var bigDec = roundTrip(WorldBossQueries.OP_WB_RESULT, bigOv);
      check(Long.valueOf(50L).equals(bigDec.get("HpPercent")),
          "0xB010 HpPercent for Long.MAX_VALUE/2 must be 50, got " + bigDec.get("HpPercent"));
      check(Long.valueOf(0L).equals(bigDec.get("UpdateTime")),
          "0xB010 UpdateTime must be 0 when updateEpoch <= 0, got " + bigDec.get("UpdateTime"));

      try (Connection conn = db.open();
          var ps = conn.prepareStatement("UPDATE wb_instances SET max_hp=10000, current_hp=1 WHERE instance_id=?")) {
        ps.setLong(1, bigHp.instanceId());
        ps.executeUpdate();
      }
      Map<String, Object> tinyOv = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, resReq, tinyOv, catalog, t0.plusSeconds(10));
      var tinyDec = roundTrip(WorldBossQueries.OP_WB_RESULT, tinyOv);
      check(Long.valueOf(1L).equals(tinyDec.get("HpPercent")),
          "0xB010 HpPercent for 1/10000 must preserve 1% lower bound, got " + tinyDec.get("HpPercent"));

      // 2) Non-monotonic instance_id vs window_start + 0x9ED3 fallback to latestInstance.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM wb_instances");
      }
      Instant oldStart = t0;
      Instant oldEnd = t0.plusSeconds(300);
      Instant newStart = t0.plusSeconds(600);
      Instant newEnd = t0.plusSeconds(900);
      // Spawn newer window FIRST (smaller instance_id) and older window SECOND (larger instance_id).
      var newer = WorldBossService.spawnInstance(
          db, 0, 5, "StageNew", "NpcNew", 10_000L, newStart, newEnd, t0);
      var older = WorldBossService.spawnInstance(
          db, 0, 1, "StageOld", "NpcOld", 1_000L, oldStart, oldEnd, oldStart);
      check(older.instanceId() > newer.instanceId(), "fixture must have non-monotonic instance_id");
      WorldBossService.recordDamage(db, older.instanceId(), 701L, "Hero701", 0L, 1, 1_000L, oldStart.plusSeconds(10));

      Instant atNew = newStart.plusSeconds(30);
      try (Connection conn = db.open()) {
        var olderLoaded = WorldBossService.findById(conn, older.instanceId()).orElseThrow();
        var latestLoaded = WorldBossService.latestInstance(conn, atNew).orElseThrow();
        check(latestLoaded.instanceId() == newer.instanceId(), "latestInstance at newStart+30 must be newer");
        check(WorldBossRewards.isSuperseded(conn, olderLoaded, atNew),
            "isSuperseded must be true for older window_start even with larger instance_id");
        check(WorldBossService.hasSupersededUnclaimedContribution(conn, latestLoaded, 701L, atNew),
            "hasSupersededUnclaimedContribution must agree with isSuperseded by window_start");
      }
      Packet claimReq = new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]);
      assertClaimCode(dao, 701, claimReq, multiLevelCatalog, atNew, WorldBossQueries.ERR_WINDOW_SUPERSEDED);

      // 0x9ED3 must fall back to newer latestInstance (bossLevel=5, BossHp=10000, points=0, receivable=0).
      Packet rewPkt = WorldBossQueries.rewardPacket(db, 701L, atNew);
      var rewDec = NativeStructuredCodec.decode(0x9ED3, rewPkt.body());
      check(Long.valueOf(5L).equals(rewDec.values().get("Level")),
          "superseded 0x9ED3 must fall back to latest Level=5, got " + rewDec.values());
      check(Long.valueOf(10_000L).equals(rewDec.values().get("BossHp")),
          "superseded 0x9ED3 must fall back to latest BossHp=10000, got " + rewDec.values());
      check(Long.valueOf(0L).equals(rewDec.values().get("RewardPoint")),
          "superseded 0x9ED3 must report RewardPoint=0 for non-participant of latest, got " + rewDec.values());
      check(Long.valueOf(0L).equals(rewDec.values().get("IsReceivable")),
          "superseded 0x9ED3 must report IsReceivable=0, got " + rewDec.values());
      check(Long.valueOf(0L).equals(rewDec.values().get("IsRankRewardReceived")),
          "superseded 0x9ED3 must report IsRankRewardReceived=0, got " + rewDec.values());

      // 3) loadConfiguredCatalog(configuredResourceRoot) prefers runtime configured path over system properties.
      Path runtimeRes = tmpDir.resolve("runtime-res");
      Path xmlPath = runtimeRes.resolve("Common/Database/WorldBossInfo_CN.xml");
      Files.createDirectories(xmlPath.getParent());
      Files.writeString(xmlPath, """
          <allm><WorldBossInfo>
            <Enable value='true'/>
            <Schedules>
              <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
              <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
              <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
              <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
                <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
            </Schedules>
            <BossList><item><key value='0'/><value>
              <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
              <BackImagePath value=''/><BossImagePath value=''/>
            </value></item></BossList>
            <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
            <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
            <UpdateInterval value='1'/>
            <RewardPerLevel><item>
              <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
              <DamageRewards><item><key value='0'/><value value='FinishR'/></item></DamageRewards>
              <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
              <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='FinishR'/></item></PlayerRankRewards>
              <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='FinishR'/></item></PlayerRankPercentRewards>
            </item></RewardPerLevel>
            <RewardItems>
              <item><key value='FinishR'/><value><key value='Item_Runtime'/><value value='1'/></value></item>
            </RewardItems>
          </WorldBossInfo></allm>
          """, StandardCharsets.UTF_8);
      String prevProp = System.getProperty("jfzr.resourceRoot");
      try {
        System.setProperty("jfzr.resourceRoot", tmpDir.resolve("missing-prop-dir").toString());
        var loaded = WorldBossRankRoutes.loadConfiguredCatalog(runtimeRes.toString());
        check(loaded.isPresent() && loaded.get().enabled()
            && loaded.get().items().containsKey("FinishR"),
            "loadConfiguredCatalog(configuredRoot) must prefer runtime config over system property");
      } finally {
        if (prevProp == null) {
          System.clearProperty("jfzr.resourceRoot");
        } else {
          System.setProperty("jfzr.resourceRoot", prevProp);
        }
      }
      System.out.println("Suite 7 (0xB010 HpPercent bounds, non-monotonic window_start, 0x9ED3 fallback & runtime root): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void assertClaimCode(
      P12WaveStateDao dao, int characterId, Packet req,
      WorldBossCatalog catalog, Instant now, int expectedCode) {
    Map<String, Object> ov = new LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(dao, characterId, null, req, ov, catalog, now);
    var dec = roundTrip(WorldBossQueries.OP_WB_DMG_REWARD, ov);
    long actual = ((Number) dec.get("Result")).longValue();
    check(actual == expectedCode,
        "0x7C2B expected Result=" + expectedCode + ", got " + actual + " (ov=" + ov + ")");
  }

  private static Map<String, Object> roundTrip(int c2sOpcode, Map<String, Object> overrides) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && schema.emitsReply(), "schema must exist for 0x" + Integer.toHexString(c2sOpcode));
    Packet encoded = P12BinaryWireCodec.encodeReply(schema, overrides);
    return P12BinaryWireCodec.decodeReply(schema, encoded.body());
  }

  private static Map<String, Object> roundTripRankPage(
      int c2sOpcode, Map<String, Object> overrides, boolean guild) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && schema.emitsReply(), "schema must exist for 0x" + Integer.toHexString(c2sOpcode));
    Packet encoded = P12BinaryWireCodec.encodeReply(schema, overrides);
    PacketReader reader = new PacketReader(encoded.body());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", reader.u32());
    out.put("PageIndex", reader.u32());
    out.put("PageCount", reader.u32());
    out.put("TotalCount", reader.u32());
    out.put("RanksCount", readRankArrayCount(reader, guild));
    check(reader.remaining() == 0, "rank page trailing bytes: " + reader.remaining());
    return out;
  }

  private static Map<String, Object> roundTripContrib(Map<String, Object> overrides) {
    var schema = P12BinaryWireCodec.route(WorldBossQueries.OP_WB_CONTRIB);
    check(schema != null && schema.emitsReply(), "schema must exist for 0x8C25");
    Packet encoded = P12BinaryWireCodec.encodeReply(schema, overrides);
    PacketReader reader = new PacketReader(encoded.body());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Type", reader.u32());
    out.put("PlayerRank", readRankArrayCount(reader, false));
    out.put("GuildRank", readRankArrayCount(reader, true));
    check(reader.remaining() == 0, "contrib trailing bytes: " + reader.remaining());
    return out;
  }

  private static long readRankArrayCount(PacketReader reader, boolean guild) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type tag");
    long count = reader.u32();
    int expectedElem = guild
        ? WorldBossRankRoutes.GUILD_RANK_ELEM_TYPE16
        : WorldBossRankRoutes.INDIV_RANK_ELEM_TYPE16;
    for (long i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == expectedElem, "rank elem type16");
      reader.u32();
      reader.u64();
      int units = reader.u16();
      reader.bytes(units * 2);
      reader.u32();
      reader.u64();
      if (guild) {
        reader.u32();
      } else {
        reader.u64();
      }
    }
    return count;
  }

  private static Packet[] readTwoFrames(EmbeddedChannel channel) {
    Packet[] out = new Packet[2];
    for (int i = 0; i < 2; i++) {
      ByteBuf buf = channel.readOutbound();
      check(buf != null, "expected outbound frame #" + i);
      byte[] raw = new byte[buf.readableBytes()];
      buf.readBytes(raw);
      buf.release();
      int op = FrameCodec.peekOpcode(raw);
      byte[] body = new byte[raw.length - FrameCodec.HEADER_LEN];
      System.arraycopy(raw, FrameCodec.HEADER_LEN, body, 0, body.length);
      out[i] = new Packet(op, body);
    }
    check(channel.readOutbound() == null, "expected exactly 2 frames");
    return out;
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedInventory(Database db, long characterId, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(" + characterId + ", 1, 'Hero', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static void seedItem(Database db, long rowId, String id, String tabCode, int maxStack)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?,?,0,'HIGH',0)")) {
      ps.setLong(1, rowId);
      ps.setString(2, id);
      ps.setString(3, tabCode);
      ps.setInt(4, maxStack);
      ps.executeUpdate();
    }
  }

  private static int inventoryCount(Database db, long characterId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static WorldBossCatalog singleItemCatalog(String itemId, int qty) {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='NoneR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='NoneR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='NoneR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='%s'/><value value='%d'/></value></item>
            <item><key value='NoneR'/><value><key value='%s'/><value value='%d'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(itemId, qty, itemId, qty);
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
