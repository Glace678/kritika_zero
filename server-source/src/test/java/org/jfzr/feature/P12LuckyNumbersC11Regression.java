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
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.LuckyRankRow;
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
      verifyUnregisteredRewardFailClosedRollback(db, now);
      verifyRerollGoldRewardAndSync(db, now);
      verifyEventExpiredBlocking(db, now);
      verifyUnsupportedAndPacketDispatch(db, now);
      verifyWindowDeactivationGuard(db, dao, now);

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
    check(((Number) fix.fields().get("UpdateTime")).longValue() >= 1_000_000_000_000_000L,
        "0xD2E4 UpdateTime in microseconds");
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
    check(((Number) reroll.fields().get("UpdateTime")).longValue() >= 1_000_000_000_000_000L,
        "0xC562 UpdateTime in microseconds");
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

  private static void verifyUnregisteredRewardFailClosedRollback(Database db, long now) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO inventory_tab_map VALUES ('PENDING', 99, 'ROLE')");
      st.execute("INSERT INTO ItemInfo VALUES (9199,'Pending_Lucky_Item','PENDING',99,0,'RARE',0.0)");
      st.execute("INSERT OR REPLACE INTO e2_lucky_config VALUES('DRAW','"
          + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',1,'Missing_Lucky_Item',1,500)");
    }
    assertDrawUnregisteredRejected(db, 102L, now + 37, "missing DRAW item");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE e2_lucky_config SET reward_item_id='Pending_Lucky_Item' WHERE config_key='DRAW'");
    }
    assertDrawUnregisteredRejected(db, 102L, now + 38, "PENDING DRAW item");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM e2_lucky_config WHERE config_key='DRAW'");
      st.execute("INSERT OR REPLACE INTO e2_lucky_config VALUES('REROLL_AFFIX','"
          + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "',1,'Missing_Lucky_Item',1,500)");
    }
    assertRerollUnregisteredRejected(db, 102L, now + 39, "missing REROLL_AFFIX item");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE e2_lucky_config SET reward_item_id='Pending_Lucky_Item' WHERE config_key='REROLL_AFFIX'");
    }
    assertRerollUnregisteredRejected(db, 102L, now + 40, "PENDING REROLL_AFFIX item");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM e2_lucky_config WHERE config_key='REROLL_AFFIX'");
    }
  }

  private static void assertDrawUnregisteredRejected(Database db, long charId, long now, String label)
      throws Exception {
    long tokensBefore = countItem(db, charId, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID);
    long goldBefore = readGold(db, charId);
    long scoreBefore = readLong(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", charId);
    long drawsBefore = readLong(db, "SELECT draw_count FROM e2_lucky_state WHERE character_id=?", charId);
    long quotaBefore = readQuotaUsed(db, charId, "lucky_numbers:draw");

    ActionResult rejected = ContractAndLuckyService.handleLuckyOp(
        db, charId, ContractAndLuckyService.OP_LUCKY_DRAW, 0, now);
    check(!rejected.accepted() && "unregistered_reward_item".equals(rejected.reason()),
        label + " rejected with unregistered_reward_item");
    check(Integer.valueOf(1).equals(rejected.fields().get("Result")), label + " Result=1");
    check(countItem(db, charId, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID) == tokensBefore,
        label + " rolls back draw tokens");
    check(readGold(db, charId) == goldBefore, label + " rolls back gold");
    check(readLong(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", charId) == scoreBefore,
        label + " rolls back score");
    check(readLong(db, "SELECT draw_count FROM e2_lucky_state WHERE character_id=?", charId) == drawsBefore,
        label + " rolls back draw_count");
    check(readQuotaUsed(db, charId, "lucky_numbers:draw") == quotaBefore,
        label + " rolls back daily draw quota");
    check(readLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE grant_mode='LEDGER_ONLY'") == 0L,
        label + " writes zero LEDGER_ONLY rows");
  }

  private static void assertRerollUnregisteredRejected(Database db, long charId, long now, String label)
      throws Exception {
    long tokensBefore = countItem(db, charId, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID);
    long goldBefore = readGold(db, charId);
    long scoreBefore = readLong(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", charId);
    long rerollsBefore = readLong(db, "SELECT reroll_count FROM e2_lucky_state WHERE character_id=?", charId);
    long quotaBefore = readQuotaUsed(db, charId, "lucky_numbers:reroll");

    ActionResult rejected = ContractAndLuckyService.handleLuckyOp(
        db, charId, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 1, now);
    check(!rejected.accepted() && "unregistered_reward_item".equals(rejected.reason()),
        label + " rejected with unregistered_reward_item");
    check(Integer.valueOf(1).equals(rejected.fields().get("Result")), label + " Result=1");
    check(countItem(db, charId, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID) == tokensBefore,
        label + " rolls back reroll tokens");
    check(readGold(db, charId) == goldBefore, label + " rolls back gold");
    check(readLong(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", charId) == scoreBefore,
        label + " preserves score");
    check(readLong(db, "SELECT reroll_count FROM e2_lucky_state WHERE character_id=?", charId) == rerollsBefore,
        label + " rolls back reroll_count");
    check(readQuotaUsed(db, charId, "lucky_numbers:reroll") == quotaBefore,
        label + " rolls back daily reroll quota");
    check(readLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE grant_mode='LEDGER_ONLY'") == 0L,
        label + " writes zero LEDGER_ONLY rows");
  }

  private static void verifyRerollGoldRewardAndSync(Database db, long now) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO e2_lucky_config VALUES('REROLL_AFFIX','"
          + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "',1,'',0,500)");
    }
    long goldBefore = readGold(db, 102L);
    long tokensBefore = countItem(db, 102L, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID);
    ActionResult pureGoldReroll = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 1, now + 41);
    check(pureGoldReroll.accepted(), "pure gold REROLL_AFFIX accepted");
    check(countItem(db, 102L, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID) == tokensBefore - 1L,
        "pure gold REROLL_AFFIX deducts 1 token");
    check(readGold(db, 102L) == goldBefore + 500L, "pure gold REROLL_AFFIX credits exact 500 gold");
    check(Boolean.TRUE.equals(pureGoldReroll.fields().get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "pure gold REROLL_AFFIX sets STOCK_GOLD_SYNC_KEY=true");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE e2_lucky_config SET reward_item_id='"
          + ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID
          + "', reward_qty=1, reward_gold=500 WHERE config_key='REROLL_AFFIX'");
    }
    long goldBeforeCombo = readGold(db, 102L);
    long boxBefore = countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID);
    ActionResult comboReroll = ContractAndLuckyService.handleLuckyOp(
        db, 102L, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 1, now + 42);
    check(comboReroll.accepted(), "item+gold REROLL_AFFIX accepted");
    check(readGold(db, 102L) == goldBeforeCombo + 500L, "item+gold REROLL_AFFIX credits exact 500 gold");
    check(countItem(db, 102L, ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID) == boxBefore + 1L,
        "item+gold REROLL_AFFIX grants reward item");
    check(Boolean.TRUE.equals(comboReroll.fields().get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "item+gold REROLL_AFFIX sets STOCK_GOLD_SYNC_KEY=true");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM e2_lucky_config WHERE config_key='REROLL_AFFIX'");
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
    check(expired.accepted() && Boolean.FALSE.equals(expired.fields().get("EventActive")),
        "0x57F3 marks event inactive");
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

  private static long readLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readQuotaUsed(Database db, long charId, String quotaKey) throws Exception {
    return readLong(db,
        "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation WHERE character_id=? AND event_key=?",
        charId, quotaKey);
  }
}
