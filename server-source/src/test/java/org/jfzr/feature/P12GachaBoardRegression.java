/* 【模块职责】专项回归扭蛋翻牌板（0xE93B/0x8001/0x5F92）不重复抽格、满盘拒绝、重置上限、重登保持、库存发奖与事务回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上通过 P12WaveRouter 派发真实字节包并解码 S2C 回执，输出断言汇总。
 * 【线程模型与不变量】每次运行独占临时目录并在 finally 清理；不接触线上存档数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展扭蛋板规则或发奖路径后同步补齐正反例并运行 java -ea org.jfzr.feature.P12GachaBoardRegression。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12GachaBoardRegression {
  private static int assertions;

  private P12GachaBoardRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12GachaBoardRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("gacha-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 1000);
    session.account(account);
    return session;
  }

  private static Packet dispatchSingleReply(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply emitted op=0x" + Integer.toHexString(opcode));
    Packet reply = sink.get(0);
    check(
        reply.opcode() == P12BinaryWireCodec.route(opcode).s2cOpcode(),
        "S2C opcode matches schema op=0x" + Integer.toHexString(opcode));
    return reply;
  }

  private static Map<String, Object> decodePick(Packet reply) {
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_PICK), reply.body());
  }

  private static int queryScalarInt(Database database, String sql) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      check(rows.next(), "scalar query returned a row: " + sql);
      return rows.getInt(1);
    }
  }

  private static void verifyReadOnlyGetAndFull16PickCycle(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("gacha-minimal.db");
    String eventId = "EVENT_SPRING_GACHA";
    byte[] eventBody = RoleListBuilder.wstr(eventId);
    Set<Integer> openedIndices = new HashSet<>();

    Database database = new Database(dbPath.toString());
    try {
      Session session = makeSession(5001, "GachaHero");

      // 1. Read-only 0xE93B before any write: must return 16 unopened cells and NOT write to DB.
      Packet getReply0 =
          dispatchSingleReply(database, session, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
      P12GachaBoardService.DecodedBoardReply board0 =
          P12GachaBoardService.decodeBoardReply(getReply0.body(), false);
      check(board0.result() == P12GachaBoardService.RESULT_OK, "initial 0xE93B Result=0");
      check(board0.cells().size() == 16, "initial 0xE93B returns 16 cells");
      check(board0.rewardInfos().size() == 4, "initial 0xE93B returns 4 reward tiers");
      for (int i = 0; i < 16; i++) {
        P12GachaBoardService.CellState cell = board0.cells().get(i);
        check(cell.index() == i && !cell.isOpened(), "initial cell " + i + " unopened");
      }
      int tableCountBeforeWrite =
          queryScalarInt(
              database,
              "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_gacha_board'");
      check(tableCountBeforeWrite == 0, "0xE93B is strictly read-only and does not mutate DB");

      // 2. Premature reset on untouched board must be rejected.
      Packet earlyResetReply =
          dispatchSingleReply(
              database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody);
      P12GachaBoardService.DecodedBoardReply earlyReset =
          P12GachaBoardService.decodeBoardReply(earlyResetReply.body(), true);
      check(
          earlyReset.result() == P12GachaBoardService.RESULT_RESET_NOT_ELIGIBLE,
          "reset rejected before opening any cell");
      check(earlyReset.resetCount() == 0, "reset count stays 0 on rejected reset");

      // 3. Pick a non-grand-prize cell explicitly, then confirm reset is still rejected.
      int nonGrandIdx = -1;
      for (P12GachaBoardService.CellState cell : board0.cells()) {
        if (cell.rewardLevel() != 1) {
          nonGrandIdx = cell.index();
          break;
        }
      }
      check(nonGrandIdx >= 0, "found non-grand-prize cell");
      byte[] pickExplicitBody =
          new PacketWriter().bytes(RoleListBuilder.wstr(eventId)).u32(nonGrandIdx).toByteArray();
      Map<String, Object> firstPick =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, pickExplicitBody));
      check(((Number) firstPick.get("Result")).intValue() == 0, "first explicit pick succeeds");
      check(((Number) firstPick.get("Index")).intValue() == nonGrandIdx, "explicit index matched");
      check(Boolean.TRUE.equals(firstPick.get("IsOpened")), "first pick IsOpened=true");
      check(!((String) firstPick.get("ItemId")).isEmpty(), "first pick ItemId non-empty");
      check(((Number) firstPick.get("ItemStackCount")).intValue() > 0, "first pick stack > 0");
      openedIndices.add(nonGrandIdx);

      // Duplicate pick on already-opened cell must be rejected.
      Map<String, Object> dupPick =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, pickExplicitBody));
      check(
          ((Number) dupPick.get("Result")).intValue()
              == P12GachaBoardService.RESULT_CELL_ALREADY_OPENED,
          "duplicate explicit cell pick rejected");
      check(Boolean.FALSE.equals(dupPick.get("IsOpened")), "rejected pick IsOpened=false");

      // Out-of-range cell index must be rejected.
      byte[] badIdxBody =
          new PacketWriter().bytes(RoleListBuilder.wstr(eventId)).u32(99).toByteArray();
      Map<String, Object> badIdxPick =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, badIdxBody));
      check(
          ((Number) badIdxPick.get("Result")).intValue()
              == P12GachaBoardService.RESULT_INVALID_CELL_INDEX,
          "out-of-range cell index rejected");

      // Reset still ineligible (only 1 non-grand-prize cell opened).
      P12GachaBoardService.DecodedBoardReply midReset =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody)
                  .body(),
              true);
      check(
          midReset.result() == P12GachaBoardService.RESULT_RESET_NOT_ELIGIBLE,
          "reset rejected when neither grand prize nor full clear reached");
      check(midReset.resetCount() == 0, "reset count stays 0");

      // 4. Complete remaining 15 picks randomly (total 16 picks -> 16 unique indices).
      for (int step = 1; step < 16; step++) {
        Map<String, Object> pick =
            decodePick(
                dispatchSingleReply(
                    database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody));
        check(((Number) pick.get("Result")).intValue() == 0, "pick #" + (step + 1) + " Result=0");
        check(Boolean.TRUE.equals(pick.get("IsOpened")), "pick #" + (step + 1) + " IsOpened=true");
        int idx = ((Number) pick.get("Index")).intValue();
        check(idx >= 0 && idx < 16, "picked index in [0,15]: " + idx);
        check(openedIndices.add(idx), "picked index " + idx + " is unique (step " + step + ")");
        check(((Number) pick.get("RewardLevel")).intValue() >= 1, "RewardLevel >= 1");
        check(!((String) pick.get("ItemId")).isEmpty(), "ItemId present");
        check(((Number) pick.get("ItemStackCount")).intValue() > 0, "ItemStackCount > 0");
      }
      check(openedIndices.size() == 16, "all 16 unique cells opened");

      // 5. 17th pick on full board MUST be rejected.
      Map<String, Object> pick17 =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody));
      check(
          ((Number) pick17.get("Result")).intValue() == P12GachaBoardService.RESULT_BOARD_FULL,
          "17th pick rejected with RESULT_BOARD_FULL");
      check(Boolean.FALSE.equals(pick17.get("IsOpened")), "17th pick IsOpened=false");

      P12WaveRouter.flushBatchEngine(database);
      int ledgerCount =
          queryScalarInt(
              database,
              "SELECT count(*) FROM p12_gacha_board_reward_ledger WHERE character_id=5001");
      check(ledgerCount == 16, "reward ledger recorded exactly 16 unique rewards");

      // 6. Reset #1 (after full clear) succeeds, clears opened_mask, increments reset_count to 1.
      P12GachaBoardService.DecodedBoardReply reset1 =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody)
                  .body(),
              true);
      check(reset1.result() == P12GachaBoardService.RESULT_OK, "reset #1 succeeds after full clear");
      check(reset1.resetCount() == 1, "reset #1 increments GachaBoardResetCount to 1");
      check(reset1.cells().size() == 16, "reset #1 returns 16 fresh cells");
      int grandIdxRound1 = -1;
      for (P12GachaBoardService.CellState cell : reset1.cells()) {
        check(!cell.isOpened(), "reset #1 cell " + cell.index() + " is unopened");
        if (cell.rewardLevel() == 1) {
          grandIdxRound1 = cell.index();
        }
      }
      check(grandIdxRound1 >= 0, "reset #1 has a grand prize cell");

      // 7. Open ONLY the grand prize cell in round 1, then reset #2 must succeed!
      byte[] pickGrand1 =
          new PacketWriter().bytes(RoleListBuilder.wstr(eventId)).u32(grandIdxRound1).toByteArray();
      Map<String, Object> grandPickReply =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, pickGrand1));
      check(((Number) grandPickReply.get("Result")).intValue() == 0, "grand prize pick succeeds");
      check(
          ((Number) grandPickReply.get("RewardLevel")).intValue() == 1,
          "grand prize RewardLevel=1");

      P12GachaBoardService.DecodedBoardReply reset2 =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody)
                  .body(),
              true);
      check(reset2.result() == P12GachaBoardService.RESULT_OK, "reset #2 succeeds after grand prize");
      check(reset2.resetCount() == 2, "reset #2 increments GachaBoardResetCount to 2");

      // 8. Open grand prize in round 2 -> reset #3 (reaches max_reset_count = 3).
      int grandIdxRound2 =
          reset2.cells().stream()
              .filter(c -> c.rewardLevel() == 1)
              .findFirst()
              .orElseThrow()
              .index();
      decodePick(
          dispatchSingleReply(
              database,
              session,
              P12EventSessionService.OP_EVENT_GACHA_PICK,
              new PacketWriter()
                  .bytes(RoleListBuilder.wstr(eventId))
                  .u32(grandIdxRound2)
                  .toByteArray()));
      P12GachaBoardService.DecodedBoardReply reset3 =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody)
                  .body(),
              true);
      check(reset3.result() == P12GachaBoardService.RESULT_OK, "reset #3 succeeds (3/3)");
      check(reset3.resetCount() == 3, "reset #3 reaches max_reset_count=3");

      // 9. Open grand prize in round 3 -> reset #4 MUST be rejected with RESULT_RESET_LIMIT_REACHED!
      int grandIdxRound3 =
          reset3.cells().stream()
              .filter(c -> c.rewardLevel() == 1)
              .findFirst()
              .orElseThrow()
              .index();
      decodePick(
          dispatchSingleReply(
              database,
              session,
              P12EventSessionService.OP_EVENT_GACHA_PICK,
              new PacketWriter()
                  .bytes(RoleListBuilder.wstr(eventId))
                  .u32(grandIdxRound3)
                  .toByteArray()));
      P12GachaBoardService.DecodedBoardReply reset4 =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      database, session, P12EventSessionService.OP_EVENT_GACHA_RESET, eventBody)
                  .body(),
              true);
      check(
          reset4.result() == P12GachaBoardService.RESULT_RESET_LIMIT_REACHED,
          "reset #4 rejected at max_reset_count");
      check(reset4.resetCount() == 3, "reset #4 leaves reset_count unchanged at 3");
      P12WaveRouter.flushBatchEngine(database);
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      database.close();
    }

    // 10. Re-login / reopened Database + fresh Session: 0xE93B must return identical persisted state.
    Database reopened = new Database(dbPath.toString());
    try {
      Session reloginSession = makeSession(5001, "GachaHero");
      Packet reloginGet =
          dispatchSingleReply(
              reopened, reloginSession, P12EventSessionService.OP_EVENT_GACHA_GET, eventBody);
      P12GachaBoardService.DecodedBoardReply reloginBoard =
          P12GachaBoardService.decodeBoardReply(reloginGet.body(), false);
      check(reloginBoard.result() == P12GachaBoardService.RESULT_OK, "relogin 0xE93B Result=0");
      long openedCountAfterRelogin =
          reloginBoard.cells().stream().filter(P12GachaBoardService.CellState::isOpened).count();
      check(openedCountAfterRelogin == 1, "relogin preserves exact opened cell count (1)");
      P12GachaBoardService.BoardSnapshot snap =
          P12GachaBoardService.queryBoard(new P12WaveStateDao(reopened), 5001, eventId);
      check(snap.resetCount() == 3, "relogin preserves reset_count=3");
      check(Integer.bitCount(snap.openedMask()) == 1, "relogin preserves opened_mask bitcount=1");

      // 11. Malformed payloads must return non-zero Result without throwing or mutating DB.
      byte[] badPayload = new byte[] {0x05, 0x00, 0x41, 0x00, 0x42, 0x00};
      P12GachaBoardService.DecodedBoardReply badGet =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      reopened, reloginSession, P12EventSessionService.OP_EVENT_GACHA_GET, badPayload)
                  .body(),
              false);
      check(
          badGet.result() == P12GachaBoardService.RESULT_INVALID_REQUEST,
          "malformed 0xE93B rejected");
      Map<String, Object> badPick =
          decodePick(
              dispatchSingleReply(
                  reopened, reloginSession, P12EventSessionService.OP_EVENT_GACHA_PICK, badPayload));
      check(
          ((Number) badPick.get("Result")).intValue()
              == P12GachaBoardService.RESULT_INVALID_REQUEST,
          "malformed 0x8001 rejected");
      P12GachaBoardService.DecodedBoardReply badReset =
          P12GachaBoardService.decodeBoardReply(
              dispatchSingleReply(
                      reopened,
                      reloginSession,
                      P12EventSessionService.OP_EVENT_GACHA_RESET,
                      badPayload)
                  .body(),
              true);
      check(
          badReset.result() == P12GachaBoardService.RESULT_INVALID_REQUEST,
          "malformed 0x5F92 rejected");
    } finally {
      P12WaveRouter.shutdownBatchEngine(reopened);
      reopened.close();
    }
  }

  private static void verifyRewardInventoryAndRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("gacha-inventory.db");
    Database database = new Database(dbPath.toString());
    try {
      // Set up RewardInventory-compatible schema (character_inventory + ItemInfo + inventory_tab_map).
      try (Connection connection = database.open();
          Statement statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE inventory_tab_map("
                + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
        statement.execute("INSERT INTO inventory_tab_map VALUES('CONSUME', 0, 'SHARED')");
        statement.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "Id TEXT NOT NULL,"
                + "InventoryTab TEXT NOT NULL,"
                + "MaxStackCount INTEGER NOT NULL,"
                + "MaxPossessionLimit INTEGER NOT NULL,"
                + "Grade TEXT NOT NULL,"
                + "EquipInfo_MaxDurability REAL NOT NULL)");
        statement.execute(
            "INSERT INTO ItemInfo(Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
                + "('Event_GachaBoard_Ticket','CONSUME',99,0,'COMMON',100.0),"
                + "('Event_GachaBoard_Reward_Lv1','CONSUME',1,0,'LEGEND',100.0),"
                + "('Event_GachaBoard_Reward_Lv2','CONSUME',99,0,'EPIC',100.0),"
                + "('Event_GachaBoard_Reward_Lv3','CONSUME',99,0,'RARE',100.0),"
                + "('Event_GachaBoard_Reward_Lv4','CONSUME',99,0,'COMMON',100.0)");
        statement.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "slot_key INTEGER NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL,"
                + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
                + "item_id TEXT NOT NULL,"
                + "item_row_id INTEGER NOT NULL,"
                + "grade TEXT NOT NULL,"
                + "durability REAL NOT NULL,"
                + "stack_count INTEGER NOT NULL,"
                + "equipped INTEGER NOT NULL DEFAULT 0,"
                + "tab INTEGER NOT NULL DEFAULT 0,"
                + "option_choice TEXT)");
      }

      Session session = makeSession(6001, "InvHero");
      byte[] eventBody = RoleListBuilder.wstr("INV_EVENT");

      // 1. Pick without ticket -> rejected with RESULT_INSUFFICIENT_TICKET and opened_mask stays 0.
      Map<String, Object> noTicket =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody));
      check(
          ((Number) noTicket.get("Result")).intValue()
              == P12GachaBoardService.RESULT_INSUFFICIENT_TICKET,
          "pick without ticket rejected with RESULT_INSUFFICIENT_TICKET");
      int boardRowsAfterReject =
          queryScalarInt(database, "SELECT count(*) FROM p12_gacha_board WHERE character_id=6001");
      check(boardRowsAfterReject == 0, "rejected pick rolled back initial board creation");

      // 2. Grant 3 tickets and pick once -> ticket becomes 2, reward item exists in character_inventory.
      try (Connection connection = database.open()) {
        RewardInventory.give(connection, 6001, P12GachaBoardService.DEFAULT_TICKET_ITEM_ID, 3);
      }
      Map<String, Object> okPick =
          decodePick(
              dispatchSingleReply(
                  database, session, P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody));
      check(((Number) okPick.get("Result")).intValue() == 0, "pick with ticket succeeds");
      String grantedItem = (String) okPick.get("ItemId");
      int grantedCount = ((Number) okPick.get("ItemStackCount")).intValue();
      P12WaveRouter.flushBatchEngine(database);
      try (Connection connection = database.open()) {
        check(
            RewardInventory.count(connection, 6001, P12GachaBoardService.DEFAULT_TICKET_ITEM_ID)
                == 2L,
            "ticket count decremented from 3 to 2");
        check(
            RewardInventory.count(connection, 6001, grantedItem) == grantedCount,
            "reward item granted into character_inventory");
      }
      int maskBeforeAbort =
          queryScalarInt(
              database,
              "SELECT opened_mask FROM p12_gacha_board WHERE character_id=6001 AND event_id='INV_EVENT'");
      check(Integer.bitCount(maskBeforeAbort) == 1, "opened_mask has 1 bit set");

      // 3. Simulate reward-granting failure via SQLite trigger on reward ledger -> full rollback!
      try (Connection connection = database.open();
          Statement statement = connection.createStatement()) {
        statement.execute(
            "CREATE TRIGGER trg_fail_gacha_ledger BEFORE INSERT ON p12_gacha_board_reward_ledger "
                + "BEGIN SELECT RAISE(ABORT, 'simulated_reward_grant_failure'); END");
      }
      boolean threw = false;
      try {
        P12WaveRouter.dispatch(
            database,
            session,
            new Packet(P12EventSessionService.OP_EVENT_GACHA_PICK, eventBody),
            p -> {});
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "unexpected reward-granting DB exception is NOT swallowed");

      // Verify full atomic rollback: opened_mask, ticket count, and ledger count unchanged!
      int maskAfterAbort =
          queryScalarInt(
              database,
              "SELECT opened_mask FROM p12_gacha_board WHERE character_id=6001 AND event_id='INV_EVENT'");
      check(maskAfterAbort == maskBeforeAbort, "opened_mask rolled back on reward exception");
      int ledgerAfterAbort =
          queryScalarInt(
              database,
              "SELECT count(*) FROM p12_gacha_board_reward_ledger WHERE character_id=6001");
      check(ledgerAfterAbort == 1, "reward ledger rolled back on reward exception");
      try (Connection connection = database.open()) {
        check(
            RewardInventory.count(connection, 6001, P12GachaBoardService.DEFAULT_TICKET_ITEM_ID)
                == 2L,
            "ticket consumption rolled back on reward exception");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(database);
      database.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-gacha-regression-");
    try {
      verifyReadOnlyGetAndFull16PickCycle(tempDir);
      verifyRewardInventoryAndRollback(tempDir);
      System.out.println("{\"p12GachaBoardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var stream = Files.list(tempDir)) {
        for (Path entry : stream.toList()) {
          Files.deleteIfExists(entry);
        }
      }
      Files.deleteIfExists(tempDir);
    }
  }
}
