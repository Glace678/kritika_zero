/* 【模块职责】端到端验证全部 7 条世界领主 P12 路由经 P12WaveRouter.tryHandle 的真实线协议与原子发奖。
 * 【上游入口与下游输出】构造隔离 SQLite 库、临时 WorldBossInfo_CN.xml、GameContext 与 EmbeddedChannel，逐条解包断言。
 * 【线程模型与不变量】单 JVM 临时目录运行并自动清理；空库零建表，0x7C2B 仅在真实发奖成功时返回 Result=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改世界领主路由、字段映射或发奖错误码后运行本回归。
 */

package org.jfzr.world.zenithboss;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class WorldBossP12RouteRegression {
  private WorldBossP12RouteRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-p12-routes-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevResRoot = System.getProperty("jfzr.resource.root");
    String prevLegacyRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resDir = tmpDir.resolve("res");
      writeCatalogXml(resDir);
      Path dbFile = tmpDir.resolve("wb_p12.db");
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      System.setProperty("jfzr.resourceRoot", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        db.applySchema();
        seedInventoryCatalog(db);
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext context = ctor.newInstance(config, db)) {
          try {
            runAllScenarios(context, db);
          } finally {
            P12WaveRouter.shutdownBatchEngine(db);
          }
        }
      }
      System.out.println("PASS WorldBossP12RouteRegression: all 7 P12 routes verified end-to-end");
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevResRoot);
      restoreProperty("jfzr.resourceRoot", prevLegacyRoot);
      deleteTree(tmpDir);
    }
  }

  private static void runAllScenarios(GameContext context, Database db) throws Exception {
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chD = new EmbeddedChannel();
    try {
      Session sA = createPlayerSession(context, chA, "wb_a", "HeroA");
      Session sB = createPlayerSession(context, chB, "wb_b", "HeroB");
      Session sD = createPlayerSession(context, chD, "wb_d", "HeroD");

      verifyEmptyDbScenario(context, db, sA);
      Instant now = Instant.now();
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 2000L, now.minusSeconds(60), now.plusSeconds(600), now);
      WorldBossService.recordDamage(db, inst.instanceId(), sA.characterId(), "HeroA", 10L, 1, 400L, now);
      WorldBossService.recordDamage(db, inst.instanceId(), sB.characterId(), "HeroB", 20L, 2, 600L, now);
      WorldBossService.recordDamage(db, inst.instanceId(), 9001L, "HeroC", 10L, 3, 500L, now);

      verifyActiveWindowScenario(context, sA, sB);

      var kill = WorldBossService.recordDamage(
          db, inst.instanceId(), sB.characterId(), "HeroB", 20L, 2, 500L, now.plusSeconds(5));
      check(kill.applied() && kill.killedNow(), "boss killed by HeroB");

      verifySettlementAndClaimScenario(context, db, inst.instanceId(), sA, sB, sD);
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chD.finishAndReleaseAll();
    }
  }

  private static void verifyEmptyDbScenario(GameContext context, Database db, Session sA) throws Exception {
    List<Packet> refresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(refresh.size() == 2 && refresh.get(0).opcode() == 0xD479 && refresh.get(1).opcode() == 0x9ED3,
        "empty 0x1ABF must push 0xD479 and 0x9ED3");
    check(Arrays.equals(refresh.get(0).body(), Phase8EconomyCodec.worldBossInfoEmpty().body()),
        "empty 0x1ABF info body mismatch");
    check(Arrays.equals(refresh.get(1).body(), Phase8EconomyCodec.worldBossRewardEmpty().body()),
        "empty 0x1ABF reward body mismatch");

    Map<String, Object> indiv = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_INDIV_RANK, new byte[0]);
    check(Long.valueOf(0L).equals(indiv.get("TotalCount")), "empty 0x0547 TotalCount=0");
    Map<String, Object> guild = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]);
    check(Long.valueOf(0L).equals(guild.get("TotalCount")), "empty 0x0806 TotalCount=0");
    Map<String, Object> myRank = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_INDIV_MY, new byte[0]);
    check(Long.valueOf(0L).equals(myRank.get("TotalCount")), "empty 0x1032 TotalCount=0");
    Map<String, Object> contrib = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_CONTRIB, new byte[0]);
    check(Long.valueOf(0L).equals(contrib.get("Type")), "empty 0x8C25 Type=0");
    Map<String, Object> result = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(0L).equals(result.get("Rank")) && Long.valueOf(0L).equals(result.get("Rank_14")),
        "empty 0xB010 ranks=0");
    Map<String, Object> claim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(!Long.valueOf(0L).equals(claim.get("Result")), "empty 0x7C2B must return non-zero Result");

    try (Connection conn = db.open()) {
      check(!WorldBossService.hasSchema(conn), "empty routes must not create wb_instances");
    }
    System.out.println("Case 1 (empty DB zero-table & non-zero 0x7C2B): PASS");
  }

  private static void verifyActiveWindowScenario(GameContext context, Session sA, Session sB) {
    List<Packet> refresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(refresh.size() == 2 && refresh.get(0).opcode() == 0xD479 && refresh.get(1).opcode() == 0x9ED3,
        "active 0x1ABF pushes 0xD479 and 0x9ED3");
    check(readLeLong(refresh.get(0).body(), 16) == 500L && readLeLong(refresh.get(0).body(), 24) == 400L,
        "active 0xD479 reports remainingHp=500 and playerDamage=400");
    check(refresh.get(1).body()[16] == 0 && refresh.get(1).body()[17] == 0,
        "active 0x9ED3 not receivable yet");

    Map<String, Object> indiv = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_INDIV_RANK, new byte[0]);
    check(Long.valueOf(3L).equals(indiv.get("TotalCount")) && Long.valueOf(1L).equals(indiv.get("PageIndex")),
        "active 0x0547 TotalCount=3 PageIndex=1");
    Map<String, Object> guild = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]);
    check(Long.valueOf(2L).equals(guild.get("TotalCount")) && Long.valueOf(1L).equals(guild.get("PageCount")),
        "active 0x0806 TotalCount=2 PageCount=1");
    Map<String, Object> myRank = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_INDIV_MY, new byte[0]);
    check(Long.valueOf(3L).equals(myRank.get("TotalCount")) && Long.valueOf(1L).equals(myRank.get("PageIndex")),
        "active 0x1032 TotalCount=3 PageIndex=1");
    Map<String, Object> contrib = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_CONTRIB,
        new PacketWriter().u32(2).toByteArray());
    check(Long.valueOf(2L).equals(contrib.get("Type")), "active 0x8C25 echoes Type=2");

    Map<String, Object> resA = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(0L).equals(resA.get("Index")) && Long.valueOf(25L).equals(resA.get("HpPercent")),
        "active 0xB010 Index=0 HpPercent=25");
    check(Boolean.FALSE.equals(resA.get("IsOvercome")), "active 0xB010 IsOvercome=false");
    check(Long.valueOf(3L).equals(resA.get("Rank"))
        && Long.valueOf(3L).equals(resA.get("TotalRank"))
        && Long.valueOf(400L).equals(resA.get("Contribute")),
        "active 0xB010 HeroA Individual rank=3/3 dmg=400");
    check(Long.valueOf(1L).equals(resA.get("Rank_14"))
        && Long.valueOf(2L).equals(resA.get("TotalRank_15"))
        && Long.valueOf(900L).equals(resA.get("Contribute_16")),
        "active 0xB010 HeroA Guild rank=1/2 dmg=900");

    Map<String, Object> resB = sendAndDecode(context, sB, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(1L).equals(resB.get("Rank")) && Long.valueOf(600L).equals(resB.get("Contribute")),
        "active 0xB010 HeroB Individual rank=1 dmg=600");
    check(Long.valueOf(2L).equals(resB.get("Rank_14")) && Long.valueOf(600L).equals(resB.get("Contribute_16")),
        "active 0xB010 HeroB Guild rank=2 dmg=600");

    Map<String, Object> earlyClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(3L).equals(earlyClaim.get("Result")) && Long.valueOf(2500L).equals(earlyClaim.get("Hp")),
        "active 0x7C2B rejected with Result=3 and basis-point Hp=2500");
    System.out.println("Case 2 (active window ranks, Individual vs Guild 0xB010, early 0x7C2B reject): PASS");
  }

  private static void verifySettlementAndClaimScenario(
      GameContext context, Database db, long instanceId, Session sA, Session sB, Session sD)
      throws Exception {
    Map<String, Object> settledB = sendAndDecode(context, sB, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Boolean.TRUE.equals(settledB.get("IsOvercome")) && Long.valueOf(0L).equals(settledB.get("HpPercent")),
        "killed 0xB010 IsOvercome=true HpPercent=0");
    check("HeroB".equals(settledB.get("PlayerName")) && Long.valueOf(2L).equals(settledB.get("ClassType")),
        "killed 0xB010 finisher HeroB class=2");
    check(Long.valueOf(1L).equals(settledB.get("Rank")) && Long.valueOf(1100L).equals(settledB.get("Contribute")),
        "killed 0xB010 HeroB Individual rank=1 dmg=1100");
    check(Long.valueOf(1L).equals(settledB.get("Rank_14")) && Long.valueOf(1100L).equals(settledB.get("Contribute_16")),
        "killed 0xB010 HeroB Guild rank=1 dmg=1100");

    Map<String, Object> nonParticipant = sendAndDecode(context, sD, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(4L).equals(nonParticipant.get("Result")), "non-participant 0x7C2B Result=4");

    fillInventorySlots(db, sA.characterId(), 4);
    Map<String, Object> fullClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(5L).equals(fullClaim.get("Result")), "full-inventory 0x7C2B Result=5");
    check(claimCount(db, instanceId, sA.characterId()) == 0, "full-inventory rolled back wb_reward_claims");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 0, "full-inventory granted 0 items");

    freeInventorySlot(db, sA.characterId(), 3);
    Map<String, Object> okClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(0L).equals(okClaim.get("Result")), "valid 0x7C2B returns Result=0");
    check(claimCount(db, instanceId, sA.characterId()) == 1, "wb_reward_claims written once");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 1, "RewardInventory granted item");

    List<Packet> postRefresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(postRefresh.size() == 2 && postRefresh.get(1).opcode() == 0x9ED3, "post-claim 0x1ABF pushes 0x9ED3");
    check(postRefresh.get(1).body()[16] == 0 && postRefresh.get(1).body()[17] == 1,
        "post-claim 0x9ED3 IsReceivable=0 IsRankRewardReceived=1");

    Map<String, Object> dupClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(2L).equals(dupClaim.get("Result")), "duplicate 0x7C2B returns Result=2");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 1, "duplicate 0x7C2B grants no extra item");
    System.out.println("Case 3 (killed settlement, non-participant, full rollback, real claim & duplicate): PASS");
  }

  private static Session createPlayerSession(
      GameContext context, EmbeddedChannel channel, String login, String charName) throws Exception {
    Session session = new Session("p12-" + login, channel, Stage.GAME);
    long acctId = context.accounts().findOrCreate(login, "").id();
    session.account(login);
    session.accountId(acctId);
    context.sessions().claimAccountOwnership(session);
    var role = context.characters().create(acctId, 0, charName, 1);
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    return session;
  }

  private static List<Packet> sendAndDrain(
      GameContext context, Session session, int opcode, byte[] body) {
    boolean handled = P12WaveRouter.tryHandle(context, session, new Packet(opcode, body));
    check(handled, "P12WaveRouter.tryHandle must handle 0x" + Integer.toHexString(opcode));
    List<Packet> out = new ArrayList<>();
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        byte[] payload = new byte[len - FrameCodec.HEADER_LEN];
        buf.readBytes(payload);
        out.add(new Packet(op, payload));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static Map<String, Object> sendAndDecode(
      GameContext context, Session session, int opcode, byte[] body) {
    List<Packet> replies = sendAndDrain(context, session, opcode, body);
    check(replies.size() == 1, "expected 1 S2C reply for 0x" + Integer.toHexString(opcode)
        + ", got " + replies.size());
    var schema = P12BinaryWireCodec.route(opcode);
    check(replies.get(0).opcode() == schema.s2cOpcode(), "S2C opcode mismatch for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(schema, replies.get(0).body());
  }

  private static void seedInventoryCatalog(Database db) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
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
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 4, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(7101, 'Item_WB_E2E', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
    }
  }

  private static void fillInventorySlots(Database db, long charId, int count) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=" + charId + " AND tab=1");
      for (int slot = 0; slot < count; slot++) {
        st.execute("INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab) VALUES(" + charId + ","
            + SlotKey.of(slot) + "," + slot + "," + (500 + slot) + ",0,'Filler_" + slot
            + "',9000,'LOW',0,1,0,1)");
      }
    }
  }

  private static void freeInventorySlot(Database db, long charId, int slot) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=" + charId
          + " AND tab=1 AND slot_index=" + slot);
    }
  }

  private static int claimCount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryItemCount(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void writeCatalogXml(Path resDir) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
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
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='2000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='R_Main'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_E2E'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static long readLeLong(byte[] buf, int off) {
    return ByteBuffer.wrap(buf, off, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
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
