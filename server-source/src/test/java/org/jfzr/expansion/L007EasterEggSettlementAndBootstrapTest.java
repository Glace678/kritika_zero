// 【模块职责】定向验证 L007 挂机归零、输入与溢出防护、事务化彩蛋落库幂等及 Bootstrap 默认关闭冲突 0x76AE 推送钩子。
// 【上游入口与下游输出】独立 main 回归测试类，在临时 SQLite 与 EmbeddedChannel 上驱动 L007 结算器、提交器与装配器。
// 【线程模型与不变量】每次运行使用隔离临时库，退出前调用 shutdown/resetClock 还原全局静态钩子。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 java -ea org.jfzr.expansion.L007EasterEggSettlementAndBootstrapTest 运行全部用例。
package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007EasterEggSettlementCommitter;
import org.jfzr.expansion.l007.L007EasterEggSettlementCommitter.CommittedMatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.AntiFarmContext;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.MatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerRunRecord;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerSettlement;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeKind;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot.DecodedEndPayload;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot.PlayerEndRewardEntry;
import org.jfzr.expansion.l007.L007PartyMiniGameBootstrap;
import org.jfzr.expansion.l007.L007TileRewardEscrow;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class L007EasterEggSettlementAndBootstrapTest {
  private static final String STONE = L007TileRewardEscrow.ENHANCE_STONE_ITEM_ID;
  private static final long BASE_NOW_MS = Instant.parse("2026-06-15T06:00:00Z").toEpochMilli();
  private static int assertions;

  private L007EasterEggSettlementAndBootstrapTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l007-easter-egg-test-");
    Path dbPath = tempDir.resolve("l007_easter_egg.db");
    Path resDir = tempDir.resolve("res");
    Files.createDirectories(resDir);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedItemAndCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testAfkZeroingAcrossAllModes();
      testInputValidationAndOverflowClamping();
      testTransactionalCommitIdempotencyAndDegradation(db, dao);
      try (GameContext ctx = openMinimalContext(dbPath, resDir, db)) {
        testBootstrapDefaultDisablesConflictingTilePushHook(ctx, dao);
      }
      System.out.println(
          "PASS: L007EasterEggSettlementAndBootstrapTest (" + assertions + " assertions passed)");
    } finally {
      L007PartyMiniGameBootstrap.shutdown();
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetPacketSender();
      deleteTree(tempDir);
    }
  }

  private static void testAfkZeroingAcrossAllModes() {
    AntiFarmContext okGate = validGate(BASE_NOW_MS);
    for (ModeConfig mode : L007MiniGameModeCatalog.allModes()) {
      check(STONE.equals(mode.easterEggChestItemId()) && mode.easterEggChestCount() == 1,
          mode.modeCode() + " uses verified Event_Bind_EnhanceStone with count 1");

      int activeRaw = mode.kind() == ModeKind.TEAM_COOP ? 520 : 300;
      int activeTeam = mode.kind() == ModeKind.TEAM_COOP ? 120 : 0;
      PlayerRunRecord active = new PlayerRunRecord(
          1001, 10001, "ActiveHero", activeRaw, activeTeam, 25_000L, 7, 0, 0, true, okGate);
      PlayerRunRecord afk = new PlayerRunRecord(
          1002, 10002, "AfkLeecher", 0, 0, 0L, 0, 3, 0, false, okGate);

      MatchSettlement settlement =
          L007MiniGameEasterEggSettler.settle(mode, List.of(active, afk), BASE_NOW_MS);
      if (mode.kind() == ModeKind.TEAM_COOP) {
        check(settlement.teamMilestoneReached(), "TEAM_COOP milestone reached by active teammate");
      }

      PlayerSettlement activeRow = findByChar(settlement, 1001);
      PlayerSettlement afkRow = findByChar(settlement, 1002);
      check(!activeRow.rewardGated() && activeRow.rewardGold() > 0L && activeRow.activityPoints() > 0
          && activeRow.perfectFinish() && activeRow.easterEggChests().size() == 1,
          mode.modeCode() + ": active teammate receives full gold, activity, and EnhanceStone");
      check(afkRow.rewardGold() == 0L && afkRow.activityPoints() == 0
          && !afkRow.perfectFinish() && afkRow.easterEggChests().isEmpty()
          && afkRow.rewardGated() && "AFK_INACTIVE".equals(afkRow.gateRejectReason()),
          mode.modeCode() + ": AFK player strictly zeroed with AFK_INACTIVE");
    }
  }

  private static void testInputValidationAndOverflowClamping() {
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);
    AntiFarmContext okGate = validGate(BASE_NOW_MS);
    PlayerRunRecord validA = new PlayerRunRecord(
        11, 110, "ValidA", 200, 0, 25_000L, 7, 0, 0, true, okGate);
    PlayerRunRecord validB = new PlayerRunRecord(
        12, 120, "ValidB", 180, 0, 28_000L, 7, 0, 0, true, okGate);

    expectIllegalArg(
        () -> L007MiniGameEasterEggSettler.settle(obstacle, Arrays.asList(validA, null), BASE_NOW_MS),
        "rejects null element in runs");
    expectIllegalArg(
        () -> L007MiniGameEasterEggSettler.settle(obstacle, List.of(validA, validA), BASE_NOW_MS),
        "rejects duplicate characterId");
    PlayerRunRecord badId = new PlayerRunRecord(
        0, 130, "ZeroId", 200, 0, 25_000L, 7, 0, 0, true, okGate);
    expectIllegalArg(
        () -> L007MiniGameEasterEggSettler.settle(obstacle, List.of(validA, badId), BASE_NOW_MS),
        "rejects characterId <= 0");
    PlayerRunRecord negSteps = new PlayerRunRecord(
        13, 130, "NegSteps", 200, 0, 25_000L, -1, 0, 0, true, okGate);
    expectIllegalArg(
        () -> L007MiniGameEasterEggSettler.settle(obstacle, List.of(validA, negSteps), BASE_NOW_MS),
        "rejects negative stepsTaken");

    // Overflow clamping in both standard and 1.5x sprint modes
    PlayerRunRecord maxScoreA = new PlayerRunRecord(
        21, 210, "MaxA", Integer.MAX_VALUE, 1000, 20_000L, 7, 0, 0, true, okGate);
    PlayerRunRecord maxScoreB = new PlayerRunRecord(
        22, 220, "MaxB", Integer.MAX_VALUE, 500, 22_000L, 7, 0, 0, true, okGate);
    MatchSettlement overflowSprint =
        L007MiniGameEasterEggSettler.settle(sprint, List.of(maxScoreA, maxScoreB), BASE_NOW_MS);
    check(overflowSprint.totalTeamScore() == Integer.MAX_VALUE,
        "totalTeamScore saturates at Integer.MAX_VALUE without negative wraparound");
    for (PlayerSettlement row : overflowSprint.rankings()) {
      check(row.finalScore() == Integer.MAX_VALUE,
          "effectiveScore saturates at Integer.MAX_VALUE under 1.5x sprint multiplier");
      check(row.activityPoints() == Integer.MAX_VALUE,
          "activityPoints saturates at Integer.MAX_VALUE without negative wraparound");
    }
    check(validB.characterId() == 12, "fixture sanity");
  }

  private static void testTransactionalCommitIdempotencyAndDegradation(
      Database db, P12WaveStateDao dao) throws Exception {
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    AntiFarmContext okGate = validGate(BASE_NOW_MS);

    // Match 9001: char 501 (perfect, open bag) + char 502 (AFK)
    long matchId = 9001L;
    long goldBefore501 = queryLong(dao, "SELECT gold FROM game_character WHERE id=501");
    int stonesBefore501 = countInventory(dao, 501, STONE);

    List<PlayerRunRecord> runs = List.of(
        new PlayerRunRecord(501, 5010, "Winner501", 320, 0, 35_000L, 8, 0, 0, true, okGate),
        new PlayerRunRecord(502, 5020, "Afk502", 0, 0, 0L, 0, 2, 0, false, okGate));
    CommittedMatchSettlement first =
        L007EasterEggSettlementCommitter.settleAndCommit(dao, matchId, obstacle, runs, BASE_NOW_MS);
    check(first.newlyCommitted(), "first commit reports newlyCommitted=true");

    PlayerSettlement p501 = findByChar(first.persistedSettlement(), 501);
    PlayerSettlement p502 = findByChar(first.persistedSettlement(), 502);
    check(p501.rewardGold() > 0L && p501.easterEggChests().size() == 1
        && STONE.equals(p501.easterEggChests().getFirst().itemId()),
        "persisted settlement records gold and Event_Bind_EnhanceStone for winner 501");
    check(p502.rewardGold() == 0L && p502.rewardGated() && "AFK_INACTIVE".equals(p502.gateRejectReason()),
        "persisted settlement zeros AFK player 502");

    long goldAfter501 = queryLong(dao, "SELECT gold FROM game_character WHERE id=501");
    long goldAfter502 = queryLong(dao, "SELECT gold FROM game_character WHERE id=502");
    check(goldAfter501 - goldBefore501 == p501.rewardGold(),
        "game_character.gold delta exactly matches persistedSettlement.rewardGold()");
    check(goldAfter502 == 0L, "AFK player 502 receives 0 gold in DB");

    // Verify double-entry journal paired entries and zero algebraic sum
    verifyDoubleEntryJournal(dao, 501, p501.rewardGold());

    // Verify inventory matches 0x52B8 encoded packet
    int stonesAfter501 = countInventory(dao, 501, STONE);
    Packet endPacket = L007MiniGameProtocolSnapshot.encodeEndPacket(
        PartyMiniGameBroadcaster.END_TYPE_NORMAL, first.persistedSettlement());
    DecodedEndPayload decoded = L007MiniGameProtocolSnapshot.decodeEndPacket(endPacket);
    PlayerEndRewardEntry entry501 = decoded.rewards().get(0);
    check(STONE.equals(entry501.easterEggChestItemId())
        && entry501.easterEggChestCount() == (stonesAfter501 - stonesBefore501)
        && entry501.easterEggChestCount() == 1,
        "0x52B8 easterEggChestCount exactly matches character_inventory Event_Bind_EnhanceStone delta");
    check(first.syncedSlotsByChar().containsKey(501) && !first.syncedSlotsByChar().get(501).isEmpty(),
        "syncedSlotsByChar contains inventory slot sync for char 501");

    // Idempotency: repeat commit with same matchId must be a no-op
    CommittedMatchSettlement duplicate =
        L007EasterEggSettlementCommitter.settleAndCommit(dao, matchId, obstacle, runs, BASE_NOW_MS + 1000L);
    check(!duplicate.newlyCommitted(), "duplicate commit returns newlyCommitted=false");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=501") == goldAfter501,
        "duplicate commit does not re-credit gold");
    check(countInventory(dao, 501, STONE) == stonesAfter501,
        "duplicate commit does not re-grant EnhanceStone");

    // Full inventory graceful degradation (char 503 has completely full MATERIAL tab)
    fillMaterialBag(db, 503);
    int stonesBefore503 = countInventory(dao, 503, STONE);
    long matchFullBag = 9002L;
    CommittedMatchSettlement fullBagRes = L007EasterEggSettlementCommitter.settleAndCommit(
        dao,
        matchFullBag,
        obstacle,
        List.of(
            new PlayerRunRecord(503, 5030, "FullBag503", 320, 0, 35_000L, 8, 0, 0, true, okGate),
            new PlayerRunRecord(504, 5040, "Peer504", 200, 0, 45_000L, 9, 0, 1, true, okGate)),
        BASE_NOW_MS);
    check(fullBagRes.newlyCommitted(), "full-bag match still commits cleanly without throwing");
    PlayerSettlement p503 = findByChar(fullBagRes.persistedSettlement(), 503);
    check(p503.rewardGold() > 0L && p503.easterEggChests().isEmpty(),
        "full-bag player still gets gold while easterEggChests degrades to empty");
    check(countInventory(dao, 503, STONE) == stonesBefore503,
        "full-bag player receives 0 Event_Bind_EnhanceStone in DB");
    DecodedEndPayload fullBagDecoded = L007MiniGameProtocolSnapshot.decodeEndPacket(
        L007MiniGameProtocolSnapshot.encodeEndPacket(
            PartyMiniGameBroadcaster.END_TYPE_NORMAL, fullBagRes.persistedSettlement()));
    check(fullBagDecoded.rewards().get(0).easterEggChestCount() == 0
        && "".equals(fullBagDecoded.rewards().get(0).easterEggChestItemId()),
        "0x52B8 degrades full-bag chest count to 0 to match DB inventory");

    // Wallet cap degradation (char 505 already at Integer.MAX_VALUE gold)
    long matchCap = 9003L;
    CommittedMatchSettlement capRes = L007EasterEggSettlementCommitter.settleAndCommit(
        dao,
        matchCap,
        obstacle,
        List.of(
            new PlayerRunRecord(505, 5050, "Capped505", 300, 0, 36_000L, 8, 0, 0, true, okGate),
            new PlayerRunRecord(506, 5060, "Peer506", 200, 0, 45_000L, 9, 0, 1, true, okGate)),
        BASE_NOW_MS);
    PlayerSettlement p505 = findByChar(capRes.persistedSettlement(), 505);
    check(p505.rewardGold() == 0L
        && L007EasterEggSettlementCommitter.REJECT_GOLD_DEGRADED.equals(p505.gateRejectReason()),
        "wallet-capped player gold degrades to 0L instead of over-reporting");
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=505") == 2_147_483_647L,
        "wallet-capped player gold remains at cap without overflow");
  }

  private static void testBootstrapDefaultDisablesConflictingTilePushHook(
      GameContext ctx, P12WaveStateDao dao) throws Exception {
    L007PartyMiniGameBootstrap.shutdown();
    PartyMiniGameService.resetClock();

    var report = L007PartyMiniGameBootstrap.install(ctx, dao, 250L, 70_000L);
    check(report.newlyInstalled(), "default bootstrap install succeeds");
    check(queryLong(dao,
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='l007_easter_egg_settlement_ledger'") == 1L,
        "bootstrap install initializes l007_easter_egg_settlement_ledger schema");

    EmbeddedChannel ch601 = new EmbeddedChannel();
    EmbeddedChannel ch602 = new EmbeddedChannel();
    Session s601 = registerOnlineSession(ctx, ch601, 601, "TileRunner601", 6010);
    Session s602 = registerOnlineSession(ctx, ch602, 602, "TilePeer602", 6020);

    long matchId = PartyMiniGameService.autoMatch(dao, 601, "TileRunner601", 1);
    check(PartyMiniGameService.autoMatch(dao, 602, "TilePeer602", 1) == matchId, "matched 601 & 602");
    check(PartyMiniGameService.setReady(dao, matchId, 601, true), "601 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 602, true), "602 ready");
    check(PartyMiniGameService.startMatch(dao, matchId, 601, 70_000L), "tile match started");
    drainChannel(ch601);
    drainChannel(ch602);

    // Choose timestamp so dice roll is strictly 6 -> lands on tile 6 (in {0, 6, 12, 18})
    long rollSixTs = findTimestampForDice6(601, 71_000L);
    PartyMiniGameService.setClock(() -> rollSixTs);
    Map<String, Object> overrides = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(
        dao, 601, s601, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), overrides);

    check(Integer.valueOf(0).equals(overrides.get("Result")), "OP_ACTION succeeded");
    check(Long.valueOf(6L).equals(overrides.get("NewPosition")), "actor landed on tile 6");

    // Default install must NOT push an early unicast 0x76AE directly onto actor's EmbeddedChannel
    int directActorFrames = countOutboundFrames(ch601);
    check(directActorFrames == 0,
        "default bootstrap must not unicast conflicting early 0x76AE to actor channel (got "
            + directActorFrames + ")");

    // Overrides queue has at most one 0x76AE from mainline publishTileRewardIfEarned (no dual conflict)
    int queued76ae = countQueuedOpcode(overrides.get(WorldBossQueries.PUSH_PACKETS_KEY), 0x76AE);
    check(queued76ae == 1,
        "only single mainline 0x76AE exists in overrides queue without duplicate hook push");

    PartyMiniGameService.onDisconnect(dao, 601);
    PartyMiniGameService.onDisconnect(dao, 602);
    ctx.sessions().remove(s601);
    ctx.sessions().remove(s602);
    ch601.finishAndReleaseAll();
    ch602.finishAndReleaseAll();

    L007PartyMiniGameBootstrap.shutdown();
    check(!L007PartyMiniGameBootstrap.isInstalled(), "shutdown clears installed state");
  }

  private static void verifyDoubleEntryJournal(
      P12WaveStateDao dao, int charId, long expectedGold) {
    dao.runRead(conn -> {
      String sink = "character:" + charId;
      String sql = "SELECT COUNT(*), COALESCE(SUM(delta_amount), 999), "
          + "COALESCE(SUM(CASE WHEN side = 1 THEN delta_amount ELSE 0 END), 0) "
          + "FROM economy_double_entry_journal "
          + "WHERE source_account = 'system:minigame_easter_egg' AND sink_account = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, sink);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "journal query returned row");
          check(rs.getInt(1) == 2, "double-entry journal contains paired debit+credit rows");
          check(rs.getLong(2) == 0L, "double-entry journal algebraic sum is strictly 0");
          check(rs.getLong(3) == expectedGold, "credit leg equals persisted rewardGold");
        }
      }
      return null;
    });
  }

  private static void fillMaterialBag(Database db, int charId) throws Exception {
    try (Connection conn = db.open()) {
      int capacity = InventoryCapacityDao.capacity(conn, charId, 1);
      String sql = "INSERT INTO character_inventory "
          + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
          + "item_row_id, grade, durability, stack_count, equipped, tab, enhance_level, option_choice, expire_time) "
          + "VALUES (?, ?, ?, ?, 0, 'Dummy_Filler_Item', 999, 'COMMON', 0, 1, 0, 1, 0, '', '')";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int slot = 0; slot < capacity; slot++) {
          ps.setInt(1, charId);
          ps.setInt(2, (1 << 16) | slot);
          ps.setInt(3, slot);
          ps.setLong(4, 900_000L + slot);
          ps.executeUpdate();
        }
      }
    }
  }

  private static void seedItemAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map ("
          + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL DEFAULT 'CHAR')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(tab_value, code, scope) VALUES (1, 'MATERIAL', 'CHAR')");

      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");

      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, BindType TEXT DEFAULT 'BIND', "
          + "InventoryTab TEXT NOT NULL, MarketCategory TEXT DEFAULT '', "
          + "ItemLevel INTEGER DEFAULT 1, Grade TEXT DEFAULT 'RARE', "
          + "MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 0, "
          + "EquipInfo_MaxDurability REAL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount) "
          + "VALUES (1, 'Event_Bind_EnhanceStone', 'MATERIAL', 'RARE', 999)");

      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
          + "grade TEXT DEFAULT '', durability REAL DEFAULT 0, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER DEFAULT 0, "
          + "tab INTEGER NOT NULL, enhance_level INTEGER DEFAULT 0, "
          + "option_choice TEXT DEFAULT '', expire_time TEXT DEFAULT '')");

      int[] ids = {501, 502, 503, 504, 505, 506, 601, 602};
      for (int id : ids) {
        long accountId = 20_000L + id;
        long initialGold = id == 505 ? 2_147_483_647L : 0L;
        try (PreparedStatement acc = conn.prepareStatement(
            "INSERT OR IGNORE INTO account(id, login) VALUES(?,?)")) {
          acc.setLong(1, accountId);
          acc.setString(2, "l007_acct_" + id);
          acc.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, gold, dia) "
                + "VALUES(?,?,0,?,1,?,0)")) {
          ps.setInt(1, id);
          ps.setLong(2, accountId);
          ps.setString(3, "L007Hero_" + id);
          ps.setLong(4, initialGold);
          ps.executeUpdate();
        }
      }
    }
  }

  private static long findTimestampForDice6(int charId, long startMs) {
    for (long t = startMs; t < startMs + 64L; t++) {
      int dice = 1 + (int) (Math.abs((t ^ (charId * 31L)) % 6L));
      if (dice == 6) {
        return t;
      }
    }
    throw new AssertionError("Unable to find timestamp producing dice=6");
  }

  private static int countQueuedOpcode(Object pushListObj, int opcode) {
    if (!(pushListObj instanceof List<?> list)) {
      return 0;
    }
    int count = 0;
    for (Object item : list) {
      if (item instanceof Packet pkt && pkt.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private static PlayerSettlement findByChar(MatchSettlement settlement, int charId) {
    for (PlayerSettlement row : settlement.rankings()) {
      if (row.characterId() == charId) {
        return row;
      }
    }
    throw new AssertionError("Character not found in settlement: " + charId);
  }

  private static AntiFarmContext validGate(long nowMs) {
    return new AntiFarmContext(45_000L, nowMs - 120_000L, 0, nowMs, false);
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static Session registerOnlineSession(
      GameContext ctx, EmbeddedChannel ch, int charId, String name, int serial) {
    Session session = new Session("l007-s-" + charId, ch, Stage.GAME);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(serial);
    ctx.sessions().add(session);
    return session;
  }

  private static void drainChannel(EmbeddedChannel channel) {
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static int countOutboundFrames(EmbeddedChannel channel) {
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      count++;
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
    return count;
  }

  private static int countInventory(P12WaveStateDao dao, int charId, String itemId) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
              + "WHERE character_id=? AND item_id=?")) {
        ps.setInt(1, charId);
        ps.setString(2, itemId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    });
  }

  private static long queryLong(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(false, conn -> {
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    });
  }

  private static GameContext openMinimalContext(Path dbPath, Path resDir, Database db)
      throws Exception {
    ServerConfig base = ServerConfig.load();
    ServerConfig cfg = new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(),
        base.soloBalance());
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory
    }
  }
}
