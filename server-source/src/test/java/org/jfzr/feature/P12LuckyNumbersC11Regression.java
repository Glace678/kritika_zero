/* 【模块职责】端到端验证 ContractAndLuckyService 8 条 LuckyNumbersSystem 路由的扣币、发奖、锁词条、全服排行与过期拦截。
 * 【上游入口与下游输出】独立命令行回归入口，使用隔离临时 SQLite 库验证全部正反例并打印断言计数。
 * 【线程模型与不变量】单线程独占临时库并在 finally 清理；严禁免费抽奖、严禁重摇解锁已锁词条、严禁过期后继续抽奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ContractAndLuckyService 幸运数字逻辑后运行本回归与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.LuckyRankRow;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;

public final class P12LuckyNumbersC11Regression {
  private static int assertions;

  private P12LuckyNumbersC11Regression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12LuckyNumbersC11Regression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("p12-lucky-c11-");
    Path dbFile = tmpDir.resolve("lucky_c11.db");
    try (Database db = new Database(dbFile.toString())) {
      seedBaseSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long now = 1_760_000_000L;
      long nowMs = now * 1000L;

      verifyWindowGuardBeforeConfig(db, now);
      P12EventConfigStore.configureWindow(
          dao, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, true, nowMs - 60_000L, nowMs + 60_000L);

      verifyInsufficientTokenRejections(db, now);
      seedTokens(db, 101L, 5);
      seedTokens(db, 102L, 5);

      verifyChangeNumberAndDraws(db, now);
      verifyAffixLockAndReroll(db, now);
      verifyMultiCharacterRanks(db, now);
      verifyCustomConfigAndInventoryFullRollback(db, now);
      verifyEventExpiredBlocking(db, now);
      verifyUnsupportedAndPacketDispatch(db, now);
      verifyWindowDeactivationGuard(db, dao, now);
      verifyFailClosedRewardCatalogAndSchemaRollback(tmpDir, now);

      System.out.println("{\"p12LuckyNumbersC11Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)");
      st.execute("CREATE TABLE character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT DEFAULT 'HIGH', durability REAL NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 1, option_choice TEXT)");
      st.execute("CREATE TABLE character_inventory_expansion ("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo ("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('CONSUME_TAB', 1, 'ROLE'), ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO game_character VALUES (101, 1, 'LuckyAlpha', 70, 10000),"
          + " (102, 2, 'LuckyBeta', 70, 10000)");
      String[] items = {
        ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID,
        ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID,
        ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID,
        ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID,
        ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID,
        ContractAndLuckyService.DEFAULT_LANTERN_REWARD_ITEM_ID
      };
      for (int i = 0; i < items.length; i++) {
        st.execute("INSERT INTO ItemInfo VALUES (" + (9001 + i) + ",'" + items[i]
            + "','CONSUME_TAB',99,0,'HIGH',0.0)");
      }
    }
  }

  private static void seedTokens(Database db, long charId, int qty) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      RewardInventory.give(conn, charId, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID, qty);
      RewardInventory.give(conn, charId, ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID, qty);
      RewardInventory.give(conn, charId, ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID, qty);
      RewardInventory.give(conn, charId, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID, qty);
      tx.commit();
    }
  }

  private static void verifyWindowGuardBeforeConfig(Database db, long now) throws Exception {
    ActionResult rankBefore = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now);
    check(rankBefore.accepted(), "rank query succeeds read-only before config");
    check(Boolean.FALSE.equals(rankBefore.fields().get("SyncUI")), "SyncUI false when event unconfigured");
    int[] guarded = {
      ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER,
      ContractAndLuckyService.OP_LUCKY_DRAW,
      ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
      ContractAndLuckyService.OP_LUCKY_FIX_AFFIX,
      ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
    };
    for (int op : guarded) {
      ActionResult res = ContractAndLuckyService.handleLuckyOp(db, 101L, op, 7, now);
      check(!res.accepted() && "unconfigured".equals(res.reason()),
          "unconfigured event rejects op=0x" + Integer.toHexString(op));
    }
  }

  private static void verifyInsufficientTokenRejections(Database db, long now) throws Exception {
    int[] paidOps = {
      ContractAndLuckyService.OP_LUCKY_DRAW,
      ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
      ContractAndLuckyService.OP_LUCKY_FIX_AFFIX,
      ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
    };
    for (int op : paidOps) {
      ActionResult res = ContractAndLuckyService.handleLuckyOp(db, 101L, op, 5, now);
      check(!res.accepted() && "insufficient_token".equals(res.reason()),
          "zero token rejects op=0x" + Integer.toHexString(op));
      check(Integer.valueOf(1).equals(res.fields().get("Result")), "Result=1 on insufficient token");
    }
    check(ContractAndLuckyService.luckyLeaderboard(db, false, 10).isEmpty(), "no draw recorded on rejection");
    check(ContractAndLuckyService.luckyLeaderboard(db, true, 10).isEmpty(), "no lantern recorded on rejection");
  }

  private static void verifyChangeNumberAndDraws(Database db, long now) throws Exception {
    ActionResult change = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, 42, now);
    check(change.accepted() && Long.valueOf(42L).equals(change.fields().get("Number")), "0x1D57 sets 42");
    check(change.fields().get("LuckyNumbersRanks") instanceof ContainerPayload, "0x1D57 native ranks payload");
    Packet changeWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER), change.fields());
    check(changeWire.opcode() == 0xA7FC && changeWire.bodyLength() > 0, "0xA7FC encodes cleanly");

    long goldBefore = readGold(db, 101L);
    ActionResult draw = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now);
    check(draw.accepted(), "0x244C draw accepted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == 4L, "draw token deducted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID) == 1L, "draw reward granted");
    check(readGold(db, 101L) > goldBefore, "draw gold credited");
    check(Boolean.TRUE.equals(draw.fields().get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "gold sync flag set");
    check(draw.fields().get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
        "items sync list populated");
    check(draw.fields().get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> invSlots && !invSlots.isEmpty(),
        "removed token slots sync list populated");
    checkNonEmptyArray(draw.fields().get("Numbers"), "0xB48E Numbers non-empty");
    checkNonEmptyArray(draw.fields().get("LuckyNumbersHistroys"), "0xB48E LuckyNumbersHistroys non-empty");
    checkNonEmptyArray(draw.fields().get("LuckyNumbersRanks"), "0xB48E LuckyNumbersRanks non-empty");
    Packet drawWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW), draw.fields());
    check(drawWire.opcode() == 0xB48E && drawWire.bodyLength() > 20, "0xB48E encodes cleanly");

    long goldBeforeLantern = readGold(db, 101L);
    ActionResult lantern = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now + 1);
    check(lantern.accepted(), "0x42CB lantern draw accepted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID) == 4L, "lantern token deducted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_LANTERN_REWARD_ITEM_ID) == 1L,
        "lantern reward granted");
    check(readGold(db, 101L) > goldBeforeLantern, "lantern gold credited");
    check(Long.valueOf(1L).equals(lantern.fields().get("LuckyCount")), "0x87E1 LuckyCount=1");
    checkNonEmptyArray(lantern.fields().get("SuccessCounts"), "0x87E1 SuccessCounts non-empty");
    checkNonEmptyArray(lantern.fields().get("DrawResults"), "0x87E1 DrawResults non-empty");
    checkNonEmptyArray(lantern.fields().get("Ranks"), "0x87E1 Ranks non-empty");
    Packet lanternWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN), lantern.fields());
    check(lanternWire.opcode() == 0x87E1 && lanternWire.bodyLength() > 20, "0x87E1 encodes cleanly");
  }

  @SuppressWarnings("unchecked")
  private static void verifyAffixLockAndReroll(Database db, long now) throws Exception {
    int lockMask = 0b0101;
    ActionResult fix = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, lockMask, now + 2);
    check(fix.accepted(), "0xC15E fix affix accepted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID) == 4L, "fix token deducted");
    check(Boolean.TRUE.equals(fix.fields().get("IsFixed")), "0xD2E4 IsFixed=true");
    check(Integer.valueOf(lockMask).equals(fix.fields().get("AffixLockMask")), "lock mask persisted=5");
    check(fix.fields().get("BoardInfo") instanceof Map<?, ?>, "0xD2E4 BoardInfo present");
    long fixUpdateTime = ((Number) fix.fields().get("UpdateTime")).longValue();
    long expectedFixMicros = LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli((now + 2) * 1000L), ZoneOffset.UTC));
    check(fixUpdateTime >= 19_000_000_000_000_000L && fixUpdateTime == expectedFixMicros,
        "0xD2E4 UpdateTime matches 1400-epoch appleMicroseconds");
    List<Integer> slotsBefore = (List<Integer>) fix.fields().get("AffixSlots");
    check(slotsBefore != null && slotsBefore.size() == 4, "4 affix slots initialized");
    Packet fixWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_FIX_AFFIX), fix.fields());
    check(fixWire.opcode() == 0xD2E4 && fixWire.bodyLength() > 0, "0xD2E4 encodes cleanly");

    ActionResult reroll = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 2, now + 3);
    check(reroll.accepted(), "0xCD42 reroll accepted");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID) == 4L,
        "reroll token deducted");
    check(Boolean.TRUE.equals(reroll.fields().get("IsFixed")), "0xC562 preserves IsFixed=true");
    check(Integer.valueOf(lockMask).equals(reroll.fields().get("AffixLockMask")), "0xC562 preserves mask=5");
    check(Long.valueOf(1L).equals(reroll.fields().get("RerollCount")), "0xC562 RerollCount=1");
    long rerollUpdateTime = ((Number) reroll.fields().get("UpdateTime")).longValue();
    long expectedRerollMicros = LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli((now + 3) * 1000L), ZoneOffset.UTC));
    check(rerollUpdateTime >= 19_000_000_000_000_000L && rerollUpdateTime == expectedRerollMicros,
        "0xC562 UpdateTime matches 1400-epoch appleMicroseconds");
    check(reroll.fields().get("BoardInfo") instanceof Map<?, ?>, "0xC562 BoardInfo present");
    checkNonEmptyMap(reroll.fields().get("BoardData"), "0xC562 BoardData non-empty");
    checkNonEmptyMap(reroll.fields().get("RewardData"), "0xC562 RewardData non-empty");
    List<Integer> slotsAfter = (List<Integer>) reroll.fields().get("AffixSlots");
    check(slotsAfter.get(0).equals(slotsBefore.get(0)), "locked slot 0 preserved verbatim");
    check(slotsAfter.get(2).equals(slotsBefore.get(2)), "locked slot 2 preserved verbatim");
    check(!slotsAfter.get(1).equals(slotsBefore.get(1)), "unlocked slot 1 rerolled");
    check(!slotsAfter.get(3).equals(slotsBefore.get(3)), "unlocked slot 3 rerolled");
    check(readAffixLockMask(db, 101L) == lockMask, "DB affix_lock_mask preserved after reroll");
    Packet rerollWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX), reroll.fields());
    check(rerollWire.opcode() == 0xC562 && rerollWire.bodyLength() > 20, "0xC562 encodes cleanly");

    ActionResult lockAll = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 0b1111, now + 4);
    check(lockAll.accepted(), "lock all 4 slots accepted");
    ActionResult blockedReroll = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 1, now + 5);
    check(!blockedReroll.accepted() && "all_slots_locked".equals(blockedReroll.reason()),
        "all_slots_locked rejected without token loss");
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID) == 4L,
        "reroll token untouched when all slots locked");

    ActionResult unlock = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 0, now + 6);
    check(unlock.accepted() && Boolean.FALSE.equals(unlock.fields().get("IsFixed")),
        "explicit unlock clears IsFixed");
  }

  @SuppressWarnings("unchecked")
  private static void verifyMultiCharacterRanks(Database db, long now) throws Exception {
    for (int i = 0; i < 3; i++) {
      check(ContractAndLuckyService.handleLuckyOp(
          db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 10 + i).accepted(),
          "char 102 draw " + i);
      check(ContractAndLuckyService.handleLuckyOp(
          db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now + 20 + i).accepted(),
          "char 102 lantern " + i);
    }
    ActionResult luckyRank = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now + 30);
    check(luckyRank.accepted() && Boolean.TRUE.equals(luckyRank.fields().get("SyncUI")),
        "0x59DC SyncUI=true");
    List<LuckyRankRow> luckyRows = (List<LuckyRankRow>) luckyRank.fields().get("Rows");
    check(luckyRows.size() == 2 && luckyRows.get(0).score() >= luckyRows.get(1).score(),
        "0x59DC multi-char sorted descending");
    checkNonEmptyArray(luckyRank.fields().get("LuckyNumbersRanks"), "0x30D8 LuckyNumbersRanks non-empty");
    Packet rankWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_RANK_INFO), luckyRank.fields());
    check(rankWire.opcode() == 0x30D8 && rankWire.bodyLength() > 16, "0x30D8 encodes cleanly");

    ActionResult lanternRank = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_LANTERN_RANK, 0, now + 31);
    check(lanternRank.accepted() && Boolean.TRUE.equals(lanternRank.fields().get("SyncUI")),
        "0xCA27 SyncUI=true");
    List<LuckyRankRow> lanternRows = (List<LuckyRankRow>) lanternRank.fields().get("Rows");
    check(lanternRows.size() == 2 && lanternRows.get(0).score() >= lanternRows.get(1).score(),
        "0xCA27 multi-char sorted descending");
    checkNonEmptyArray(lanternRank.fields().get("LuckyLanternRanks"), "0x01C1 LuckyLanternRanks non-empty");
    Packet lanternRankWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_LANTERN_RANK), lanternRank.fields());
    check(lanternRankWire.opcode() == 0x01C1 && lanternRankWire.bodyLength() > 16, "0x01C1 encodes cleanly");
  }

  private static void verifyCustomConfigAndInventoryFullRollback(Database db, long now) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO ItemInfo VALUES (9099,'Event_Lucky_Limited_Box','CONSUME_TAB',1,1,'LEGEND',0.0)");
      st.execute("INSERT INTO e2_lucky_config VALUES('DRAW','"
          + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',2,'Event_Lucky_Limited_Box',1,500)");
    }
    long tokensBefore = countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID);
    check(tokensBefore == 2L, "char 102 has 2 draw tokens remaining");
    ActionResult first = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 35);
    check(first.accepted(), "custom config cost=2 draw succeeds");
    check(countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == 0L, "custom cost=2 deducted");
    check(countItem(db, 102L, "Event_Lucky_Limited_Box") == 1L, "custom limited reward granted");

    seedTokens(db, 102L, 2);
    ActionResult fullReject = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 36);
    check(!fullReject.accepted() && "inventory_full".equals(fullReject.reason()),
        "maxPossessionLimit=1 triggers inventory_full rejection");
    check(countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == 2L,
        "inventory_full rolls back token deduction atomically");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM e2_lucky_config WHERE config_key='DRAW'");
    }
  }

  private static void verifyWindowDeactivationGuard(Database db, P12WaveStateDao dao, long now)
      throws Exception {
    P12EventConfigStore.configureWindow(
        dao, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, false, 0L, 0L);
    ActionResult blocked = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 50);
    check(!blocked.accepted() && "event_expired".equals(blocked.reason()),
        "P12EventConfigStore disabled window blocks char 102 draw");
    ActionResult rankAfter = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now + 51);
    check(rankAfter.accepted() && Boolean.FALSE.equals(rankAfter.fields().get("SyncUI")),
        "rank query reflects SyncUI=false after window disabled");
  }

  private static void verifyEventExpiredBlocking(Database db, long now) throws Exception {
    long tokensBefore = countItem(db, 101L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID);
    ActionResult expired = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED, 0, now + 40);
    check(expired.accepted()
            && "expired".equals(expired.reason())
            && Boolean.FALSE.equals(expired.fields().get("EventActive"))
            && Integer.valueOf(1).equals(expired.fields().get("ExpiredRoundId")),
        "0x57F3 marks pure-token event inactive for round 1");
    ActionResult expiredAgain = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED, 0, now + 40);
    check(expiredAgain.accepted()
            && "already_expired".equals(expiredAgain.reason())
            && Boolean.FALSE.equals(expiredAgain.fields().get("EventActive"))
            && Integer.valueOf(1).equals(expiredAgain.fields().get("ExpiredRoundId")),
        "second 0x57F3 is idempotent with already_expired");
    ActionResult rankExpired = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now + 40);
    check(rankExpired.accepted() && Boolean.FALSE.equals(rankExpired.fields().get("SyncUI")),
        "post-0x57F3 rank query returns SyncUI=false");
    int[] blocked = {
      ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER,
      ContractAndLuckyService.OP_LUCKY_DRAW,
      ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
      ContractAndLuckyService.OP_LUCKY_FIX_AFFIX,
      ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
    };
    for (int op : blocked) {
      ActionResult res = ContractAndLuckyService.handleLuckyOp(db, 101L, op, 3, now + 41);
      check(!res.accepted() && "event_expired".equals(res.reason()),
          "post-0x57F3 rejects op=0x" + Integer.toHexString(op));
    }
    check(countItem(db, 101L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == tokensBefore,
        "expired draw does not consume token");
  }

  private static void verifyUnsupportedAndPacketDispatch(Database db, long now) throws Exception {
    ActionResult unsupported = ContractAndLuckyService.handlePacket(db, 101L, new Packet(0xFFFF, new byte[0]), now);
    check(!unsupported.accepted() && "unsupported".equals(unsupported.reason()), "unsupported opcode rejected");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO p12_lucky_config"
          + "(round_id, min_number, max_number, draw_cost_gold, fix_cost_gold, active)"
          + " VALUES(50, 1, 100, 100, 200, 1)");
    }
    byte[] argBody = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(77).array();
    ActionResult viaPacket = ContractAndLuckyService.handlePacket(
        db, 102L, new Packet(ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, argBody), now + 42);
    check(viaPacket.accepted() && Long.valueOf(77L).equals(viaPacket.fields().get("Number")),
        "handlePacket dispatches 0x1D57 cleanly");
  }

  private static void verifyFailClosedRewardCatalogAndSchemaRollback(Path tmpDir, long now)
      throws Exception {
    // Case A: Missing ItemInfo entries (unconfigured p12_lucky_reward_pool -> default placeholder IDs not in ItemInfo)
    Path missingItemDbPath = tmpDir.resolve("fail_closed_missing_item.db");
    try (Database db = new Database(missingItemDbPath.toString())) {
      seedBaseSchema(db);
      ContractAndLuckyService.ensureSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
            + " VALUES(60, 1, 99, 100, 200, 10, 1)");
      }
      int[] ops = {
        ContractAndLuckyService.OP_LUCKY_DRAW,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
      };
      for (int op : ops) {
        long goldBefore = readGold(db, 101L);
        long quotaBefore = countRows(db, "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation");
        long ledgerBefore = countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger");
        ActionResult res = ContractAndLuckyService.handleLuckyOp(db, 101L, op, 1, now + 100);
        check(!res.accepted() && res.reason().startsWith("lucky_reward_item_unavailable:"),
            "missing ItemInfo fails closed for gold op=0x" + Integer.toHexString(op));
        check(readGold(db, 101L) == goldBefore, "missing ItemInfo rolls back gold for op=0x" + Integer.toHexString(op));
        check(countRows(db, "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation") == quotaBefore,
            "missing ItemInfo rolls back daily quota for op=0x" + Integer.toHexString(op));
        check(countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger") == ledgerBefore,
            "missing ItemInfo writes 0 reward ledger rows for op=0x" + Integer.toHexString(op));
      }

      // Token-mode missing ItemInfo rollback check
      seedTokens(db, 102L, 3);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO e2_lucky_config VALUES('DRAW','"
            + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',1,'NonExistent_Reward_Item',1,500)");
      }
      long tokensBefore = countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID);
      long goldBeforeTok = readGold(db, 102L);
      ActionResult tokRes = ContractAndLuckyService.handleLuckyOp(
          db, 102L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 101);
      check(!tokRes.accepted() && "lucky_reward_item_unavailable: NonExistent_Reward_Item".equals(tokRes.reason()),
          "token-mode missing ItemInfo fails closed");
      check(countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == tokensBefore,
          "token-mode missing ItemInfo rolls back token deduction");
      check(readGold(db, 102L) == goldBeforeTok, "token-mode missing ItemInfo leaves gold untouched");
      check(countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE grant_mode='LEDGER_ONLY'") == 0L,
          "zero LEDGER_ONLY rows ever written");

      // Full inventory with mail tables still delivers via MailService.deliverEscrowedItem
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
        st.execute("DELETE FROM e2_lucky_config WHERE config_key='DRAW'");
        st.execute("INSERT INTO ItemInfo VALUES (9199,'Lucky_Mail_Test_Box','CONSUME_TAB',1,1,'EPIC',0.0)");
        st.execute("INSERT INTO p12_lucky_reward_pool(round_id,opcode,item_id,quantity,tier_code,active)"
            + " VALUES(60, 0, 'Lucky_Mail_Test_Box', 1, 1, 1)");
        st.execute("CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + " milestone INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
            + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
            + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL, PRIMARY KEY(owner, source_key))");
      }
      ActionResult firstMailSeed = ContractAndLuckyService.handleLuckyOp(
          db, 101L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 102);
      check(firstMailSeed.accepted(), "first draw fills maxPossessionLimit=1 item");
      ActionResult secondMailFallback = ContractAndLuckyService.handleLuckyOp(
          db, 101L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 103);
      check(secondMailFallback.accepted(), "second draw triggers MailService.deliverEscrowedItem fallback");
      check(countRows(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=101 AND item='Lucky_Mail_Test_Box'") == 1L,
          "MAIL_FALLBACK delivered reward to track2_mail");
      check(countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE character_id=101 AND grant_mode='MAIL_FALLBACK'") == 1L,
          "MAIL_FALLBACK recorded in e2_lucky_reward_ledger");
    } finally {
      Files.deleteIfExists(missingItemDbPath);
      Files.deleteIfExists(Path.of(missingItemDbPath + "-wal"));
      Files.deleteIfExists(Path.of(missingItemDbPath + "-shm"));
    }

    // Case B: Missing character_inventory table fails closed and rolls back gold/quota/ledger
    Path missingInvDbPath = tmpDir.resolve("fail_closed_missing_inv.db");
    try (Database db = new Database(missingInvDbPath.toString())) {
      ContractAndLuckyService.ensureSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)");
        st.execute("CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
        st.execute("INSERT INTO inventory_tab_map VALUES ('CONSUME_TAB', 1, 'CHAR')");
        st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
        st.execute("INSERT INTO ItemInfo VALUES (9201,'Lucky_Valid_Reward','CONSUME_TAB',99,0,'RARE',0.0)");
        st.execute("INSERT INTO game_character VALUES (201, 1, 'NoInvHero', 70, 10000)");
        st.execute("INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
            + " VALUES(70, 1, 99, 100, 200, 10, 1)");
        st.execute("INSERT INTO p12_lucky_reward_pool(round_id,opcode,item_id,quantity,tier_code,active)"
            + " VALUES(70, 0, 'Lucky_Valid_Reward', 1, 1, 1)");
      }
      int[] ops = {
        ContractAndLuckyService.OP_LUCKY_DRAW,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
      };
      for (int op : ops) {
        long goldBefore = readGold(db, 201L);
        long quotaBefore = countRows(db, "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation");
        long ledgerBefore = countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger");
        ActionResult res = ContractAndLuckyService.handleLuckyOp(db, 201L, op, 1, now + 200);
        check(!res.accepted() && "lucky_reward_item_unavailable: Lucky_Valid_Reward".equals(res.reason()),
            "missing character_inventory fails closed for op=0x" + Integer.toHexString(op));
        check(readGold(db, 201L) == goldBefore,
            "missing character_inventory rolls back gold for op=0x" + Integer.toHexString(op));
        check(countRows(db, "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation") == quotaBefore,
            "missing character_inventory rolls back daily quota for op=0x" + Integer.toHexString(op));
        check(countRows(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger") == ledgerBefore,
            "missing character_inventory writes 0 ledger rows for op=0x" + Integer.toHexString(op));
      }
    } finally {
      Files.deleteIfExists(missingInvDbPath);
      Files.deleteIfExists(Path.of(missingInvDbPath + "-wal"));
      Files.deleteIfExists(Path.of(missingInvDbPath + "-shm"));
    }
  }

  private static long countRows(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void checkNonEmptyArray(Object value, String label) {
    check(value instanceof ContainerPayload payload && !payload.arrayItems().isEmpty(), label);
  }

  private static void checkNonEmptyMap(Object value, String label) {
    check(value instanceof ContainerPayload payload && !payload.mapEntries().isEmpty(), label);
  }

  private static long countItem(Database db, long charId, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, charId, itemId);
    }
  }

  private static long readGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int readAffixLockMask(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT affix_lock_mask FROM e2_lucky_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }
}
