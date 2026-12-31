/* 【模块职责】复现 L073 P4 实弹逃跑洗分探针、验证待领结算回执建房/入房拦截与随机状态模糊测试。
 * 【上游入口与下游输出】创建临时 SQLite 与合成 AutoBattleInfo.xml，调用 AutoBattleRooms 与 L073_AutoBattleStateGuard 断言状态。
 * 【线程模型与不变量】单 JVM 串行执行，所有临时目录与系统属性在 finally 中完整清理，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】接线 L073 守卫或调整自动对战状态机后运行本类 main 校验红队回归。
 */

package org.jfzr.redteam.fuzz;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.redteam.guards.L073_AutoBattleStateGuard;
import org.jfzr.session.Session;

public final class PvpArenaBettingFuzzTest_PR1312 {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_RedTeam";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";

  private PvpArenaBettingFuzzTest_PR1312() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l073-pvp-arena-fuzz-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyP4StartNextRoundEvadeForfeitProbe(work.resolve("p4-exploit.db"));
      verifyGuardedForfeitPathRecordsPenalty(work.resolve("p4-guarded.db"));
      verifyPendingReceiptCreateAndJoinGuard(work.resolve("pending-receipt.db"));
      int fuzzCases = verifyFuzzStateTransitionMatrix();
      System.out.println(
          "PASS: PvpArenaBettingFuzzTest (P4 probe + guarded forfeit + pending receipt + "
              + fuzzCases + " fuzz cases passed)");
    } finally {
      restoreResourceRoot(prevRoot);
      deleteTree(work);
    }
  }

  /**
   * 实弹复现 P4_AUTOBATTLE_START_NEXT_ROUND_EVADE_FORFEIT：
   * 1) 将对局推进至 BATTLE_ACTIVE + 双方 POSITIONED；
   * 2) 校验 L073_AutoBattleStateGuard 对当前阶段（BATTLE_ACTIVE / POSITIONED）100% 拒绝 StartNextRound；
   * 3) 在未接线的 7762519c 基线上发送 0xD121 + 退房，验证原漏洞现象（guestStateAfterNext=READY,
   *    phaseAfterNext=CARD_SELECT, forfeitBattleLogs=0）以便次日接线前后对照。
   */
  private static void verifyP4StartNextRoundEvadeForfeitProbe(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(301, 3001L, "OwnerP4");
      Session guest = actor(302, 3002L, "GuestP4");
      advanceToBattleActive(dao, owner, guest);

      String phaseBeforeNext = scalar(db, "SELECT phase FROM p14_auto_room LIMIT 1");
      String guestStateBeforeNext = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=302");
      check("BATTLE_ACTIVE".equals(phaseBeforeNext), "expected BATTLE_ACTIVE before probe");
      check("POSITIONED".equals(guestStateBeforeNext), "expected POSITIONED before probe");

      // L073 守卫必须 100% 拒绝 BATTLE_ACTIVE 与 POSITIONED 阶段的 StartNextRound
      check(!L073_AutoBattleStateGuard.canStartNextRound(phaseBeforeNext, true, true),
          "L073 guard must reject StartNextRound in BATTLE_ACTIVE");
      check(!L073_AutoBattleStateGuard.canStartNextRound(guestStateBeforeNext, true, true),
          "L073 guard must reject StartNextRound in POSITIONED");
      check(L073_AutoBattleStateGuard.isCombatLocked(guestStateBeforeNext, phaseBeforeNext),
          "L073 guard must keep combat locked in BATTLE_ACTIVE/POSITIONED");

      // 在当前未接线基线上复现 P4 实弹探针，确认存在漏洞且可复现
      Map<String, Object> nextReply = applyRaw(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      if (!isRejected(nextReply)) {
        String phaseAfterNext = scalar(db, "SELECT phase FROM p14_auto_room LIMIT 1");
        String guestStateAfterNext = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=302");
        check("CARD_SELECT".equals(phaseAfterNext),
            "unpatched P4 probe expected phaseAfterNext=CARD_SELECT, got " + phaseAfterNext);
        check("READY".equals(guestStateAfterNext),
            "unpatched P4 probe expected guestStateAfterNext=READY, got " + guestStateAfterNext);
        applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
        int forfeitLogs = countBattleLogs(db);
        check(forfeitLogs == 0,
            "unpatched P4 probe expected forfeitBattleLogs=0, got " + forfeitLogs);
      } else {
        // 若已完成次日单行接线，则 0xD121 被拒，随后退房必须触发判负结算
        applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
        check(countBattleLogs(db) == 1,
            "wired L073 guard must record forfeit battle log after rejected 0xD121");
      }
    }
  }

  /**
   * 对照验证：当 L073 守卫拦截 0xD121 后，房间维持 BATTLE_ACTIVE/POSITIONED，
   * 败方强退或断线必定触发判负日志与 ELO 扣分。
   */
  private static void verifyGuardedForfeitPathRecordsPenalty(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(301, 3001L, "OwnerP4");
      Session guest = actor(302, 3002L, "GuestP4");
      advanceToBattleActive(dao, owner, guest);

      String phase = scalar(db, "SELECT phase FROM p14_auto_room LIMIT 1");
      boolean allowed = L073_AutoBattleStateGuard.canStartNextRound(phase, true, true);
      check(!allowed, "guard must block 0xD121 during BATTLE_ACTIVE");

      // 守卫拦截 0xD121 后不重置席位，访客随后断线必走判负结算
      AutoBattleRooms.onDisconnect(dao, 302);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE winner_id=301 AND loser_id=302"
              + " AND seed_hex='FORFEIT_DISCONNECT'")),
          "guarded disconnect must record FORFEIT_DISCONNECT battle log");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=301"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=302"));
      check(ownerRating > 1000 && guestRating < 1000,
          "guarded disconnect must update ELO ratings");
    }
  }

  /**
   * 验证未领结算回执（hasPendingReceipt=true）时的建房/入房守卫拦截，
   * 以及领取回执后恢复正常建房/入房放行。
   */
  private static void verifyPendingReceiptCreateAndJoinGuard(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(301, 3001L, "OwnerP4");
      Session guest = actor(302, 3002L, "GuestP4");
      advanceToBattleActive(dao, owner, guest);

      // 房主先结算并离房，访客处于无席位但持有未领结算回执状态
      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
      boolean hasPendingBeforeClaim =
          "1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=302"));
      check(hasPendingBeforeClaim, "guest must hold unclaimed pending receipt");
      check(!L073_AutoBattleStateGuard.canEnterOrCreateRoom(hasPendingBeforeClaim),
          "L073 guard must reject CreateRoom/JoinRoom while hasPendingReceipt=true");

      // 访客正常领取结算回执后，hasPendingReceipt 归零，守卫放行建房/入房
      applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      boolean hasPendingAfterClaim =
          "1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=302"));
      check(!hasPendingAfterClaim, "pending receipt must be cleared after OP_AUTOBATTLE_END claim");
      check(L073_AutoBattleStateGuard.canEnterOrCreateRoom(hasPendingAfterClaim),
          "L073 guard must allow CreateRoom/JoinRoom once receipt is claimed");
    }
  }

  /**
   * 确定性种子模糊测试：对随机阶段字符串、双方就绪组合与回执状态进行 600 次随机探针，
   * 断言仅终态白名单且双方就绪时放行 StartNextRound，且 hasPendingReceipt=true 永不放行。
   */
  private static int verifyFuzzStateTransitionMatrix() {
    List<String> phasePool = List.of(
        "LOBBY", "CARD_SELECT", "POSITIONED", "BATTLE_ACTIVE",
        "SETTLED", "ROUND_ENDED", "ROUND_FINISHED",
        "LOCKED", "WAITING", "READY", "SETTLED_PENDING:42",
        "settled", "battle_active", "positioned", "", "   ", "FUZZ_INVALID");
    Random rng = new Random(0x1073_2026L);
    int total = 600;
    for (int i = 0; i < total; i++) {
      String phase = (i % 19 == 0) ? null : phasePool.get(rng.nextInt(phasePool.size()));
      boolean actorReady = rng.nextBoolean();
      boolean opponentReady = rng.nextBoolean();
      boolean hasPending = rng.nextBoolean();

      boolean terminal = L073_AutoBattleStateGuard.isTerminalPhase(phase);
      boolean expectedNext = terminal && actorReady && opponentReady;
      check(L073_AutoBattleStateGuard.canStartNextRound(phase, actorReady, opponentReady) == expectedNext,
          "fuzz StartNextRound mismatch at iter=" + i + ", phase=" + phase);
      check(L073_AutoBattleStateGuard.canEnterOrCreateRoom(hasPending) == !hasPending,
          "fuzz canEnterOrCreateRoom mismatch at iter=" + i + ", hasPending=" + hasPending);
    }
    return total;
  }

  private static void advanceToBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("RedTeamRoom")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    int roomId = ((Number) applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq)
        .get("RoomNumber")).intValue();
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
  }

  private static int countBattleLogs(Database db) throws Exception {
    if ("0".equals(scalar(db,
        "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'"))) {
      return 0;
    }
    return Integer.parseInt(scalar(db, "SELECT count(*) FROM p14_auto_battle_log"));
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static Map<String, Object> applyRaw(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    return reply;
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    check(!isRejected(reply), "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static boolean isRejected(Map<String, Object> reply) {
    Object result = reply.get("Result");
    return result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("fuzz-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Database openDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(3001,'OwnerP4'),(3002,'GuestP4')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(301,3001,0,'HeroOwnerP4',50),(302,3002,0,'HeroGuestP4',50)");
    }
    return db;
  }

  private static Path writeSyntheticCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, STAGE);
    Files.writeString(dir.resolve("AutoBattleInfo.xml"), xml);
    return root;
  }

  private static String scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private static void restoreResourceRoot(String prevRoot) {
    if (prevRoot == null) {
      System.clearProperty("jfzr.resourceRoot");
    } else {
      System.setProperty("jfzr.resourceRoot", prevRoot);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
