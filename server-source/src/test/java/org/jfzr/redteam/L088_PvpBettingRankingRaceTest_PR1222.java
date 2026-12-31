/* 【模块职责】L088 自走棋状态一致、单向状态机、跨房回执隔离与 32 线程结算幂等性红队压测套件。
 * 【上游入口与下游输出】创建隔离 SQLite 与合成卡表，调用 AutoBattleRooms 与 L088_AutoBattleStateGuard 验证并发不变量。
 * 【线程模型与不变量】使用 CyclicBarrier 驱动双线程创房/断线 40 轮、16 线程非法回退与 32 线程并发结算，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L088_AutoBattleStateGuard 后独立编译并运行本类 main。
 */

package org.jfzr.redteam;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.redteam.guards.L088_AutoBattleStateGuard;
import org.jfzr.session.Session;

public final class L088_PvpBettingRankingRaceTest_PR1222 {
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";
  private static final int CONCURRENT_ROUNDS = 40;

  private L088_PvpBettingRankingRaceTest_PR1222() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l088-autobattle-guard-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyConcurrentCreateDisconnectZeroDesync(work.resolve("race-sync.db"));
      verifyUnidirectionalStateMachineAndConcurrentRollbackRejection();
      verifyOrphanReceiptRoomIsolation(work.resolve("orphan-receipt.db"));
      verify32ThreadConcurrentEndBattleIdempotency(work.resolve("end-idempotency.db"));
      System.out.println("PASS: L088_PvpBettingRankingRaceTest (4/4 suites, 0/"
          + CONCURRENT_ROUNDS + " desyncs)");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  /**
   * 场景 1（40 轮 >= 30 轮）：双线程并发 OP_AUTOBATTLE_CREATE 与 onDisconnect，
   * 经 L088_AutoBattleStateGuard.reconcileMemoryStateFromDb 同步后断言 0/40 脱节。
   */
  private static void verifyConcurrentCreateDisconnectZeroDesync(Path dbPath) throws Exception {
    int desyncCount = 0;
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      ConcurrentHashMap<Integer, String> memoryCache = new ConcurrentHashMap<>();
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        for (int round = 0; round < CONCURRENT_ROUNDS; round++) {
          AutoBattleRooms.onDisconnect(dao, 201);
          try (Connection conn = db.open()) {
            L088_AutoBattleStateGuard.reconcileMemoryStateFromDb(conn, 201, memoryCache);
          }
          CyclicBarrier barrier = new CyclicBarrier(2);
          final int roundIndex = round;
          Future<?> createTask = pool.submit(() -> {
            awaitBarrier(barrier);
            Map<String, Object> reply = new HashMap<>();
            AutoBattleRooms.apply(dao, 201, owner,
                new Packet(OP_AUTOBATTLE_CREATE, createRoomBody("Race-" + roundIndex)), reply);
            L088_AutoBattleStateGuard.reconcileMemoryStateFromDb(dao, 201, memoryCache);
          });
          Future<?> disconnectTask = pool.submit(() -> {
            awaitBarrier(barrier);
            AutoBattleRooms.onDisconnect(dao, 201);
            L088_AutoBattleStateGuard.reconcileMemoryStateFromDb(dao, 201, memoryCache);
          });
          createTask.get();
          disconnectTask.get();

          boolean dbHasSeat = Integer.parseInt(
              scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=201")) > 0;
          String memState = memoryCache.getOrDefault(201, L088_AutoBattleStateGuard.STATE_IDLE);
          boolean memInRoom = !L088_AutoBattleStateGuard.STATE_IDLE.equals(memState);
          if (dbHasSeat != memInRoom) {
            desyncCount++;
          }
        }
      } finally {
        pool.shutdownNow();
      }
    }
    check(desyncCount == 0,
        "并发创房/断线脱节轮数必须为 0/" + CONCURRENT_ROUNDS + "，实测=" + desyncCount);
  }

  /**
   * 场景 2：单向状态机迁跃矩阵与 16 线程并发 BATTLE_ACTIVE -> CARD_SELECT 非法回退 100% 拦截。
   */
  private static void verifyUnidirectionalStateMachineAndConcurrentRollbackRejection()
      throws Exception {
    check(L088_AutoBattleStateGuard.isValidTransition("IDLE", "LOBBY"), "IDLE->LOBBY 应合法");
    check(L088_AutoBattleStateGuard.isValidTransition("LOBBY", "CARD_SELECT"),
        "LOBBY->CARD_SELECT 应合法");
    check(L088_AutoBattleStateGuard.isValidTransition("CARD_SELECT", "BATTLE_ACTIVE"),
        "CARD_SELECT->BATTLE_ACTIVE 应合法");
    check(L088_AutoBattleStateGuard.isValidTransition("BATTLE_ACTIVE", "SETTLED"),
        "BATTLE_ACTIVE->SETTLED 应合法");
    check(L088_AutoBattleStateGuard.isValidTransition("SETTLED", "LOBBY"),
        "SETTLED->LOBBY 应合法");
    check(L088_AutoBattleStateGuard.isValidTransition("BATTLE_ACTIVE", "LEFT"),
        "BATTLE_ACTIVE->LEFT 应合法");

    check(!L088_AutoBattleStateGuard.isValidTransition("BATTLE_ACTIVE", "CARD_SELECT"),
        "BATTLE_ACTIVE->CARD_SELECT 必须拒绝");
    check(!L088_AutoBattleStateGuard.isValidTransition("BATTLE_ACTIVE", "LOBBY"),
        "BATTLE_ACTIVE->LOBBY 必须拒绝");
    check(!L088_AutoBattleStateGuard.isValidTransition("CARD_SELECT", "LOBBY"),
        "CARD_SELECT->LOBBY 必须拒绝");
    check(!L088_AutoBattleStateGuard.isValidTransition("LOBBY", "BATTLE_ACTIVE"),
        "LOBBY->BATTLE_ACTIVE 跳阶段必须拒绝");
    check(!L088_AutoBattleStateGuard.isValidTransition(null, "CARD_SELECT"), "null 状态必须拒绝");
    check(!L088_AutoBattleStateGuard.isValidTransition("UNKNOWN", "LOBBY"), "未知状态必须拒绝");

    int threads = 16;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger rejected = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          awaitBarrier(barrier);
          try {
            L088_AutoBattleStateGuard.requireValidTransition("BATTLE_ACTIVE", "CARD_SELECT");
          } catch (BusinessRejectionException expected) {
            rejected.incrementAndGet();
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(rejected.get() == threads,
        "16 线程并发 BATTLE_ACTIVE->CARD_SELECT 回退必须 100% 拒绝，实测=" + rejected.get());
  }

  /**
   * 场景 3：旧房孤儿 p14_auto_pending_receipt 按 room_id 隔离清理，不拦截新房 endBattle；
   * 同房合法回执保持可正常领取。
   */
  private static void verifyOrphanReceiptRoomIsolation(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "OwnerB", "HeroOwnerB");
      Session ownerA = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      Session ownerB = actor(203, 2003L, "OwnerB");

      // 房间 1 结算，房主 A 先 endBattle，给 guest 留下房间 1 的 pending receipt
      int room1 = playToBattleActive(dao, ownerA, guest);
      applyOk(dao, ownerA, OP_AUTOBATTLE_END, EMPTY);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202 AND room_id="
              + room1)),
          "guest 应持有 room1 的待领回执");

      // 同房校验必须返回 true 且保留回执
      boolean sameRoomMatch = dao.runAtomic(true,
          conn -> L088_AutoBattleStateGuard.assertReceiptMatchesRoomInTx(conn, 202, room1));
      check(sameRoomMatch, "同房回执校验必须返回 true");
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202 AND room_id="
              + room1)),
          "同房回执不得被误删");

      // 房主 A 断线解散 room1，guest 仍遗留旧房孤儿回执，随后在 room2 开战至 BATTLE_ACTIVE
      AutoBattleRooms.onDisconnect(dao, 201);
      int room2 = ((Number) applyOk(dao, ownerB, OP_AUTOBATTLE_CREATE, createRoomBody("Room2"))
          .get("RoomNumber")).intValue();
      byte[] joinRoom2 = new PacketWriter().u32(room2).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinRoom2);

      // 跨房守卫在事务内清理 room1 孤儿回执并返回 false，避免旧房回执阻塞 room2 准备与结算
      boolean crossRoomMatch = dao.runAtomic(true,
          conn -> L088_AutoBattleStateGuard.assertReceiptMatchesRoomInTx(conn, 202, room2));
      check(!crossRoomMatch, "旧房孤儿回执跨房校验必须返回 false");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "旧房孤儿回执必须在事务内被清理");

      // 随后 room2 正常准备、选卡、开战并由 guest 完成 endBattle，写入 room2 战报
      readyAndPlayToBattleActive(dao, ownerB, guest);
      applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + room2)),
          "room2 必须正常写入新房结算记录，不得被 room1 孤儿回执截断");
    }
  }

  /**
   * 场景 4：32 线程并发 OP_AUTOBATTLE_END 保持原有单次入账幂等性（仅 1 条战报、金币只发一次）。
   */
  private static void verify32ThreadConcurrentEndBattleIdempotency(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = playToBattleActive(dao, owner, guest);
      long ownerGoldBefore = Long.parseLong(
          scalar(db, "SELECT gold FROM game_character WHERE id=201"));
      long guestGoldBefore = Long.parseLong(
          scalar(db, "SELECT gold FROM game_character WHERE id=202"));

      int threads = 32;
      CyclicBarrier barrier = new CyclicBarrier(threads);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          final Session caller = (i % 2 == 0) ? owner : guest;
          futures.add(pool.submit(() -> {
            awaitBarrier(barrier);
            dao.runAtomic(true, conn -> {
              L088_AutoBattleStateGuard.assertReceiptMatchesRoomInTx(
                  conn, caller.characterId(), roomId);
              return null;
            });
            Map<String, Object> reply = new HashMap<>();
            AutoBattleRooms.apply(dao, caller.characterId(), caller,
                new Packet(OP_AUTOBATTLE_END, EMPTY), reply);
          }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId)),
          "32 线程并发 OP_AUTOBATTLE_END 必须仅产生 1 条战报");
      int winnerId = Integer.parseInt(
          scalar(db, "SELECT winner_id FROM p14_auto_battle_log WHERE room_id=" + roomId));
      int winnerReward = Integer.parseInt(
          scalar(db, "SELECT winner_reward_gold FROM p14_auto_battle_log WHERE room_id=" + roomId));
      int loserReward = Integer.parseInt(
          scalar(db, "SELECT loser_reward_gold FROM p14_auto_battle_log WHERE room_id=" + roomId));
      long ownerGoldAfter = Long.parseLong(
          scalar(db, "SELECT gold FROM game_character WHERE id=201"));
      long guestGoldAfter = Long.parseLong(
          scalar(db, "SELECT gold FROM game_character WHERE id=202"));
      long expectedOwnerDelta = winnerId == 201 ? winnerReward : loserReward;
      long expectedGuestDelta = winnerId == 202 ? winnerReward : loserReward;
      check(ownerGoldAfter - ownerGoldBefore == expectedOwnerDelta,
          "房主金币增量必须严格等于单次结算奖励");
      check(guestGoldAfter - guestGoldBefore == expectedGuestDelta,
          "访客金币增量必须严格等于单次结算奖励");
    }
  }

  private static int playToBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createRoomBody("Room"));
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    readyAndPlayToBattleActive(dao, owner, guest);
    return roomId;
  }

  private static void readyAndPlayToBattleActive(
      P12WaveStateDao dao, Session owner, Session guest) {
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

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static byte[] createRoomBody(String title) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title)).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static void seedExtraCharacter(
      Database db, int charId, long accountId, String login, String name) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(" + accountId + ",'" + login + "')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES("
          + charId + "," + accountId + ",0,'" + name + "',50)");
    }
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("test-" + characterId, null, null);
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
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),(202,2002,0,'HeroGuest',50)");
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
