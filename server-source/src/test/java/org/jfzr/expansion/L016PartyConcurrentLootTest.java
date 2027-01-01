// 【模块职责】红队验证 L016 共享房间 CAS 锁、SQLite 幂等账本、全队跨 EventLoop 广播与风控上报。
// 【上游入口与下游输出】独立 main 入口驱动 4 线程并发开箱、单人 100 次重放、跨重启兜底、事务回退与门禁清理回归。
// 【线程模型与不变量】使用临时 SQLite 文件与独立 EmbeddedChannel，不污染仓库存档与线上运行态。
// 【安全修改指南（供人类与轻量 AI 阅读）】通过 javac --release 21 编译并以 java org.jfzr.expansion.L016PartyConcurrentLootTest 运行。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016ChestLedgerStore;
import org.jfzr.expansion.l016.L016PartyRoomBroadcaster;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenRequest;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenResult;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestStatus;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.DoorStatus;
import org.jfzr.expansion.l016.L016SecretRoomRouter;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestState;
import org.jfzr.expansion.l016.L016SharedRunKeyResolver;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Red-team concurrency, idempotency, restart-durability, and rollback regression suite for L016. */
public final class L016PartyConcurrentLootTest {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String soloRunId) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("l016-s-" + charId, ch, Stage.GAME);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(2000 + charId);
    session.villageEntry(false);
    session.currentStage("Stage_Secret_01");
    session.combatSector("Sector_Secret_A");
    session.dungeonRunId(soloRunId);
    session.identityFrameSent(true);
    session.villageASent(true);
    sm.add(session);
    return session;
  }

  private static PartyRuntimeService makePartyService(
      SessionManager sessions, BiConsumer<Session, Packet> sink, LongSupplier clockNs) {
    try {
      Constructor<PartyRuntimeService> ctor =
          PartyRuntimeService.class.getDeclaredConstructor(
              SessionManager.class,
              RoomInviteLobbyService.class,
              Predicate.class,
              BiConsumer.class,
              LongSupplier.class);
      ctor.setAccessible(true);
      return ctor.newInstance(
          sessions,
          new RoomInviteLobbyService(),
          (Predicate<String>) st -> true,
          sink,
          clockNs);
    } catch (Exception ex) {
      throw new AssertionError("构造测试 PartyRuntimeService 失败", ex);
    }
  }

  private static PartyModels.PartySnapshot buildFourPlayerParty(
      PartyRuntimeService parties, List<Session> members) {
    Session leader = members.get(0);
    var created =
        parties.createParty(leader, "L016Team", "TownA", 201, "Stage_Secret_01", 1, 4, "", true);
    check(created.status() == PartyModels.Status.OK, "队长创建 4 人队伍应成功");
    for (int i = 1; i < members.size(); i++) {
      var joined = parties.requestJoinParty(members.get(i), leader.account(), "");
      check(joined.status() == PartyModels.Status.OK, "队员加入队伍应成功: idx=" + i);
    }
    PartyModels.PartySnapshot snap = parties.getMyPartyInfo(leader.characterId());
    check(snap != null && snap.members().size() == 4, "队伍成员数必须等于 4");
    return snap;
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static void testFourThreadConcurrentChestMutexAndBroadcast() throws Exception {
    Path dbFile = Files.createTempFile("l016-party-concurrent-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
      BiConsumer<Session, Packet> sink =
          (peer, pkt) ->
              rx.computeIfAbsent(peer.characterId(), k -> new CopyOnWriteArrayList<>()).add(pkt);
      AtomicLong clockNs = new AtomicLong(1_000_000_000L);
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, clockNs::get);

      List<Session> members = new ArrayList<>();
      for (int i = 1; i <= 4; i++) {
        members.add(makeSession(sessions, 100 + i, "Member" + i, "isolated-solo-" + i));
      }
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);
      PartyDungeonSync.RunSnapshot run =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_Secret_A", 1, 0);
      check(run != null && !run.completed(), "beginRun 应启动活跃组队副本运行");

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016PartyRoomBroadcaster broadcaster = new L016PartyRoomBroadcaster(sessions, sink);
      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, ledger, broadcaster);

      var doorRes = coordinator.triggerSecretDoor(members.get(0), "Sector_Secret_A");
      check(doorRes.status() == DoorStatus.UNLOCKED_NOW, "暗门首次触发应成功解锁");
      check(doorRes.broadcastedCount() == 4, "暗门解锁应向 4 名在线队员广播");

      AtomicInteger settlementCount = new AtomicInteger(0);
      CountDownLatch ready = new CountDownLatch(4);
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(4);
      ChestOpenRequest req = new ChestOpenRequest("Sector_Secret_A", "Chest_01", "ITEM_SECRET_GEM", 1);
      try {
        List<Future<ChestOpenResult>> futures = new ArrayList<>();
        for (Session member : members) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return coordinator.openSecretChest(
                        member,
                        req,
                        (conn, rk, r, opener) -> settlementCount.incrementAndGet());
                  }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "4 并发线程应全部就绪");
        start.countDown();

        int claimed = 0;
        int alreadyClaimed = 0;
        for (Future<ChestOpenResult> f : futures) {
          ChestOpenResult res = f.get(10, TimeUnit.SECONDS);
          if (res.status() == ChestStatus.CLAIMED_NOW) {
            claimed++;
          } else if (res.status() == ChestStatus.ALREADY_CLAIMED) {
            alreadyClaimed++;
          }
        }
        check(claimed == 1, "4 线程并发开箱恰好只能有 1 次 CLAIMED_NOW，实际=" + claimed);
        check(alreadyClaimed == 3, "其余 3 线程必须返回 ALREADY_CLAIMED，实际=" + alreadyClaimed);
      } finally {
        pool.shutdownNow();
      }

      check(settlementCount.get() == 1, "奖励落库回调必须严格执行 1 次");
      PartyDungeonSync.RunSnapshot afterRun = parties.dungeonSync().snapshot(party.partySerial());
      check(afterRun != null && afterRun.drops().size() == 1, "PartyDungeonSync.drops 必须严格为 1");
      String sharedKey = L016SharedRunKeyResolver.partyRunKey(party.partySerial(), run.runId());
      int rows = ledger.countRows(db, sharedKey, "Sector_Secret_A", "Chest_01");
      check(rows == 1, "l016_secret_chest_ledger 行数必须严格等于 1，实际=" + rows);

      List<byte[]> chestPayloads = new ArrayList<>();
      for (Session member : members) {
        List<Packet> inbox = rx.getOrDefault(member.characterId(), List.of());
        check(
            countOpcode(inbox, L016PartyRoomBroadcaster.OP_S2C_SECRET_DOOR_UNLOCKED) == 1,
            "队员应收到 1 条暗门解锁广播: charId=" + member.characterId());
        check(
            countOpcode(inbox, L016PartyRoomBroadcaster.OP_S2C_SECRET_CHEST_STATE) == 1,
            "队员应收到 1 条宝箱状态广播: charId=" + member.characterId());
        for (Packet pkt : inbox) {
          if (pkt.opcode() == L016PartyRoomBroadcaster.OP_S2C_SECRET_CHEST_STATE) {
            chestPayloads.add(pkt.body());
          }
        }
      }
      check(chestPayloads.size() == 4, "4 名队员应各收到 1 份宝箱广播");
      for (int i = 0; i < chestPayloads.size(); i++) {
        for (int j = i + 1; j < chestPayloads.size(); j++) {
          check(chestPayloads.get(i) != chestPayloads.get(j), "跨 EventLoop 广播包字节数组不得共享引用");
        }
      }
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testSoloFallbackAndHundredReplayFairPlay() throws Exception {
    Path dbFile = Files.createTempFile("l016-solo-replay-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      List<Packet> soloRx = new CopyOnWriteArrayList<>();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      Session solo = makeSession(sessions, 201, "SoloHero", "solo-run-uuid-001");
      FairPlayReportBridge.clear(solo);

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016PartyRoomBroadcaster broadcaster =
          new L016PartyRoomBroadcaster(sessions, (peer, pkt) -> soloRx.add(pkt));
      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, ledger, broadcaster);

      check(
          coordinator.triggerSecretDoor(solo, "Sector_Solo_1").status() == DoorStatus.UNLOCKED_NOW,
          "单人模式暗门应正常解锁");
      long obsBefore = SessionObservations.revision(db);
      AtomicInteger settleCount = new AtomicInteger(0);
      ChestOpenRequest req = new ChestOpenRequest("Sector_Solo_1", "Chest_Solo", "ITEM_SOLO_RING", 1);

      int claimed = 0;
      int rejected = 0;
      for (int i = 0; i < 100; i++) {
        ChestOpenResult res =
            coordinator.openSecretChest(
                solo, req, (conn, rk, r, opener) -> settleCount.incrementAndGet());
        if (res.status() == ChestStatus.CLAIMED_NOW) {
          claimed++;
        } else if (res.status() == ChestStatus.ALREADY_CLAIMED) {
          rejected++;
        }
      }
      long obsAfter = SessionObservations.revision(db);
      check(claimed == 1 && rejected == 99, "单人 100 次开箱必须 1 次成功 + 99 次幂等拒绝");
      check(settleCount.get() == 1, "单人 100 次重放结算回调必须严格执行 1 次");
      check(obsAfter > obsBefore, "单人高频重放必须触发 FairPlayReportBridge 风控观测记录增长");
      check(
          ledger.countRows(db, "solo:solo-run-uuid-001", "Sector_Solo_1", "Chest_Solo") == 1,
          "单人模式账本主键记录必须为 1");
      check(countOpcode(soloRx, L016PartyRoomBroadcaster.OP_S2C_SECRET_CHEST_STATE) == 1, "单人态仅下发 1 次宝箱广播");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testCrossRestartPersistenceIdempotency() throws Exception {
    Path dbFile = Files.createTempFile("l016-restart-idempotent-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      Session solo = makeSession(sessions, 301, "RestartHero", "solo-run-restart-01");
      ChestOpenRequest req = new ChestOpenRequest("Sector_R", "Chest_R", "ITEM_CORE", 1);

      L016SecretRoomCoordinator firstCoordinator =
          new L016SecretRoomCoordinator(db, parties, new L016ChestLedgerStore(), null);
      check(
          firstCoordinator.triggerSecretDoor(solo, "Sector_R").status() == DoorStatus.UNLOCKED_NOW,
          "首次启动暗门应开启");
      AtomicInteger firstSettle = new AtomicInteger(0);
      ChestOpenResult firstRes =
          firstCoordinator.openSecretChest(
              solo, req, (conn, rk, r, opener) -> firstSettle.incrementAndGet());
      check(firstRes.status() == ChestStatus.CLAIMED_NOW && firstSettle.get() == 1, "首次开箱应成功落盘");

      // 模拟服务端进程重启：全新 Coordinator（内存 ConcurrentHashMap 为空）连接同一 SQLite 文件
      L016SecretRoomCoordinator restartedCoordinator =
          new L016SecretRoomCoordinator(db, parties, new L016ChestLedgerStore(), null);
      check(
          restartedCoordinator.triggerSecretDoor(solo, "Sector_R").status() == DoorStatus.UNLOCKED_NOW,
          "重启后重新触发暗门进入开箱路径");
      AtomicInteger secondSettle = new AtomicInteger(0);
      ChestOpenResult secondRes =
          restartedCoordinator.openSecretChest(
              solo, req, (conn, rk, r, opener) -> secondSettle.incrementAndGet());
      check(secondRes.status() == ChestStatus.ALREADY_CLAIMED, "重启后同键二次开箱必须被 SQLite 主键阻断");
      check(secondSettle.get() == 0, "重启后二次开箱奖励回调执行次数必须严格为 0");
      check(
          restartedCoordinator.chestState("solo:solo-run-restart-01", "Sector_R", "Chest_R")
              == ChestState.CLAIMED,
          "SQLite 冲突后内存宝箱态必须同步修正为 CLAIMED");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testTransactionFailureRollbackAllowsRetry() throws Exception {
    Path dbFile = Files.createTempFile("l016-txn-rollback-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      List<Session> members = List.of(
          makeSession(sessions, 401, "LeaderR", "s-401"),
          makeSession(sessions, 402, "MateR1", "s-402"),
          makeSession(sessions, 403, "MateR2", "s-403"),
          makeSession(sessions, 404, "MateR3", "s-404"));
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);
      PartyDungeonSync.RunSnapshot run =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_Fail", 1, 0);
      String sharedKey = L016SharedRunKeyResolver.partyRunKey(party.partySerial(), run.runId());

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, ledger, null);
      check(
          coordinator.triggerSecretDoor(members.get(0), "Sector_Fail").status()
              == DoorStatus.UNLOCKED_NOW,
          "失败回退测试暗门应开启");

      ChestOpenRequest req = new ChestOpenRequest("Sector_Fail", "Chest_Retry", "ITEM_RUBY", 2);
      ChestOpenResult failed =
          coordinator.openSecretChest(
              members.get(0),
              req,
              (conn, rk, r, opener) -> {
                throw new RuntimeException("simulated-sqlite-or-reward-failure");
              });
      check(failed.status() == ChestStatus.FAILED_ROLLED_BACK, "回调抛异常必须返回 FAILED_ROLLED_BACK");
      check(ledger.countRows(db, sharedKey, "Sector_Fail", "Chest_Retry") == 0, "事务回滚后账本表行数必须为 0");
      check(
          coordinator.chestState(sharedKey, "Sector_Fail", "Chest_Retry") == ChestState.UNLOCKED,
          "事务回滚后内存状态必须原子回退为 UNLOCKED");
      check(
          parties.dungeonSync().snapshot(party.partySerial()).drops().isEmpty(),
          "事务回滚后 PartyDungeonSync.drops 不得残留脏掉落");

      AtomicInteger retryCount = new AtomicInteger(0);
      ChestOpenResult retried =
          coordinator.openSecretChest(
              members.get(1), req, (conn, rk, r, opener) -> retryCount.incrementAndGet());
      check(retried.status() == ChestStatus.CLAIMED_NOW, "恢复正常回调后重试开箱必须成功");
      check(retryCount.get() == 1, "重试成功时奖励回调执行 1 次");
      check(ledger.countRows(db, sharedKey, "Sector_Fail", "Chest_Retry") == 1, "重试成功后账本行数为 1");
      check(parties.dungeonSync().snapshot(party.partySerial()).drops().size() == 1, "重试成功后掉落为 1");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testPreconditionDoorGateAndRunCompletionCleanup() throws Exception {
    Path dbFile = Files.createTempFile("l016-gate-cleanup-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      List<Session> members = List.of(
          makeSession(sessions, 501, "GateLeader", "s-501"),
          makeSession(sessions, 502, "GateMate1", "s-502"),
          makeSession(sessions, 503, "GateMate2", "s-503"),
          makeSession(sessions, 504, "GateMate3", "s-504"));
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);
      PartyDungeonSync.RunSnapshot run1 =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_Gate", 1, 0);

      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, new L016ChestLedgerStore(), null);
      parties.setDungeonEventListener(coordinator);

      long obsBefore = SessionObservations.revision(db);
      ChestOpenRequest req = new ChestOpenRequest("Sector_Gate", "Chest_Gate", "ITEM_KEY", 1);
      ChestOpenResult lockedAttempt = coordinator.openSecretChest(members.get(0), req, null);
      check(lockedAttempt.status() == ChestStatus.REJECTED_DOOR_LOCKED, "暗门未开启时直接开箱必须被拒绝");
      check(SessionObservations.revision(db) > obsBefore, "越权跳步开箱必须触发 FairPlay 风控观测");

      check(
          coordinator.triggerSecretDoor(members.get(0), "Sector_Gate").status()
              == DoorStatus.UNLOCKED_NOW,
          "解锁暗门后应允许开箱");
      check(
          coordinator.openSecretChest(members.get(0), req, null).status() == ChestStatus.CLAIMED_NOW,
          "第一局开箱应成功");
      check(coordinator.activeRoomCount() == 1, "清理前应存在 1 个活跃内存房间条目");

      coordinator.onRunCompleted(run1);
      check(coordinator.activeRoomCount() == 0, "触发 onRunCompleted 后内存运行键条目必须被清理");

      parties.dungeonSync().endRun(party.partySerial());
      PartyDungeonSync.RunSnapshot run2 =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_Gate", 1, 0);
      check(run2 != null && !run2.runId().equals(run1.runId()), "下一局必须生成全新 runId");
      check(
          coordinator.triggerSecretDoor(members.get(0), "Sector_Gate").status()
              == DoorStatus.UNLOCKED_NOW,
          "下一局新 runId 暗门应可重新解锁");
      check(
          coordinator.openSecretChest(members.get(0), req, null).status() == ChestStatus.CLAIMED_NOW,
          "下一局新 runId 宝箱应可正常开箱");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static String readLenPrefixedUtf8(PacketReader reader) {
    int len = reader.u16();
    return new String(reader.bytes(len), java.nio.charset.StandardCharsets.UTF_8);
  }

  /**
   * 用例 A（退队/踢人/结本防复领）：4 人队完成 beginRun、开暗门并由队员 1 成功开箱后，
   * 队员 2 退队、队员 3 被踢、队伍 completeRun，4 人携带各自 dungeonRunId 重放开箱必须全部 REJECTED_NO_RUN，
   * 账本总行数严格为 1，无 solo: 脏行，风控观测递增。
   */
  private static void testPartyLeaveKickAndCompleteRunBlocksSoloFallback() throws Exception {
    Path dbFile = Files.createTempFile("l016-case-a-leave-kick-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      List<Session> members =
          List.of(
              makeSession(sessions, 601, "AlphaLeader", "solo-a-601"),
              makeSession(sessions, 602, "AlphaLeave", "solo-a-602"),
              makeSession(sessions, 603, "AlphaKicked", "solo-a-603"),
              makeSession(sessions, 604, "AlphaStay", "solo-a-604"));
      for (Session m : members) {
        FairPlayReportBridge.clear(m);
      }
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, ledger, null);
      parties.addDungeonEventListener(coordinator);

      PartyDungeonSync.RunSnapshot run =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_Secret_A", 1, 0);
      check(run != null && !run.completed(), "Case A: beginRun 应成功启动活跃副本");
      check(
          coordinator.triggerSecretDoor(members.get(0), "Sector_Secret_A").status()
              == DoorStatus.UNLOCKED_NOW,
          "Case A: 暗门首次触发应成功解锁");

      ChestOpenRequest req =
          new ChestOpenRequest("Sector_Secret_A", "Chest_CaseA", "ITEM_LEGIT_A", 1);
      AtomicInteger settleCount = new AtomicInteger(0);
      ChestOpenResult first =
          coordinator.openSecretChest(
              members.get(0), req, (conn, rk, r, opener) -> settleCount.incrementAndGet());
      check(first.status() == ChestStatus.CLAIMED_NOW, "Case A: 队员 1 首次开箱应返回 CLAIMED_NOW");
      check(settleCount.get() == 1, "Case A: 首次开箱结算回调应执行 1 次");

      // 队员 2 退队、队员 3 被踢、队伍结本
      check(
          parties.leave(members.get(1)).status() == PartyModels.Status.OK,
          "Case A: 队员 2 退队应成功");
      check(
          parties.kick(members.get(0), members.get(2).account()).status() == PartyModels.Status.OK,
          "Case A: 队长踢出队员 3 应成功");
      PartyDungeonSync.RunSnapshot completed =
          parties.dungeonSync().completeRun(party.partySerial());
      check(completed != null && completed.completed(), "Case A: completeRun 后快照必须标记 completed=true");

      long obsBefore = SessionObservations.revision(db);
      for (Session member : members) {
        ChestOpenResult replay =
            coordinator.openSecretChest(
                member, req, (conn, rk, r, opener) -> settleCount.incrementAndGet());
        check(
            replay.status() == ChestStatus.REJECTED_NO_RUN,
            "Case A: 退队/被踢/结本后成员 " + member.characterId() + " 复领必须返回 REJECTED_NO_RUN，实际=" + replay.status());
      }
      long obsAfter = SessionObservations.revision(db);
      check(settleCount.get() == 1, "Case A: 全程有效结算次数必须严格等于 1，实际=" + settleCount.get());
      check(
          queryInt(db, "SELECT COUNT(*) FROM l016_secret_chest_ledger") == 1,
          "Case A: l016_secret_chest_ledger 总行数必须严格为 1");
      check(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM l016_secret_chest_ledger WHERE shared_run_key LIKE 'solo:%'")
              == 0,
          "Case A: 严禁产生 solo: 前缀脏记录");
      check(obsAfter > obsBefore, "Case A: 退队/结本重放必须触发 FairPlay 风控观测递增");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  /**
   * 用例 B（客户端伪造物品/数量与越界坐标拦截）：经 L016SecretRoomRouter.handlePacket 构造 0xF972，
   * 分别验证 (2) 未注册 chestId、(3) 坐标越界、(4) 扇区不匹配 均被拒绝并记风控，
   * 以及 (1) 合法扇区坐标但伪造 itemId/quantity 时服务端忽略客户端值并按权威目录落库与广播。
   */
  private static void testRouterAuthoritativeCatalogSpatialGateAndDefaultSettlement()
      throws Exception {
    Path dbFile = Files.createTempFile("l016-case-b-router-auth-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
      BiConsumer<Session, Packet> sink =
          (peer, pkt) ->
              rx.computeIfAbsent(peer.characterId(), k -> new CopyOnWriteArrayList<>()).add(pkt);
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);

      List<Session> members = new ArrayList<>();
      for (int i = 1; i <= 4; i++) {
        Session s = makeSession(sessions, 700 + i, "AuthMate" + i, "solo-b-" + i);
        s.currentStage(L016StageEasterEggCatalog.FIXTURE_STAGE_ID);
        s.combatSector(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR);
        s.scenePosition(new float[] {330.0F, 0.0F, 150.0F});
        FairPlayReportBridge.clear(s);
        members.add(s);
      }
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);
      PartyDungeonSync.RunSnapshot run =
          parties
              .dungeonSync()
              .beginRun(
                  party,
                  L016StageEasterEggCatalog.FIXTURE_STAGE_ID,
                  L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
                  1,
                  0);
      check(run != null && !run.completed(), "Case B: beginRun 应启动权威测试副本");

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016PartyRoomBroadcaster broadcaster = new L016PartyRoomBroadcaster(sessions, sink);
      L016SecretRoomCoordinator coordinator =
          L016SecretRoomRouter.createCoordinator(db, parties, ledger, broadcaster);
      parties.addDungeonEventListener(coordinator);

      // 经 0xF971 触发暗门
      Packet doorPkt =
          new Packet(
              L016SecretRoomRouter.OP_C2S_TRIGGER_SECRET_DOOR,
              new PacketWriter()
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR)
                  .toByteArray());
      L016SecretRoomRouter.handlePacket(coordinator, members.get(0), doorPkt);
      String sharedKey = L016SharedRunKeyResolver.partyRunKey(party.partySerial(), run.runId());
      check(
          coordinator.doorState(sharedKey, L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR)
              == org.jfzr.expansion.l016.L016SharedRoomState.DoorState.UNLOCKED,
          "Case B: 0xF971 应解锁密室暗门");

      // (2) 未注册 chestId
      long obs2 = SessionObservations.revision(db);
      Packet unknownChestPkt =
          new Packet(
              L016SecretRoomRouter.OP_C2S_OPEN_SECRET_CHEST,
              new PacketWriter()
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR)
                  .lenPrefixedUtf8("UNKNOWN_CHEST_999")
                  .lenPrefixedUtf8("HACK_SWORD_999")
                  .u32(99999)
                  .toByteArray());
      L016SecretRoomRouter.handlePacket(coordinator, members.get(0), unknownChestPkt);
      check(SessionObservations.revision(db) > obs2, "Case B(2): 未注册 chestId 必须记录风控");
      check(
          ledger.countRows(
                  db,
                  sharedKey,
                  L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
                  "UNKNOWN_CHEST_999")
              == 0,
          "Case B(2): 未注册 chestId 账本行数必须为 0");

      // (3) 玩家坐标在 ChestRule.interactionArea 之外
      long obs3 = SessionObservations.revision(db);
      members.get(1).scenePosition(new float[] {999.0F, 0.0F, 999.0F});
      Packet outOfBoundsPkt =
          new Packet(
              L016SecretRoomRouter.OP_C2S_OPEN_SECRET_CHEST,
              new PacketWriter()
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR)
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_CHEST_ID)
                  .lenPrefixedUtf8("HACK_SWORD_999")
                  .u32(99999)
                  .toByteArray());
      L016SecretRoomRouter.handlePacket(coordinator, members.get(1), outOfBoundsPkt);
      check(SessionObservations.revision(db) > obs3, "Case B(3): 越界坐标必须记录风控");
      check(
          ledger.countRows(
                  db,
                  sharedKey,
                  L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
                  L016StageEasterEggCatalog.FIXTURE_CHEST_ID)
              == 0,
          "Case B(3): 越界坐标开箱账本行数必须为 0");

      // (4) sectorId 与 session.combatSector() 不匹配
      long obs4 = SessionObservations.revision(db);
      Packet wrongSectorPkt =
          new Packet(
              L016SecretRoomRouter.OP_C2S_OPEN_SECRET_CHEST,
              new PacketWriter()
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_SECTOR_1)
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_CHEST_ID)
                  .lenPrefixedUtf8("HACK_SWORD_999")
                  .u32(99999)
                  .toByteArray());
      L016SecretRoomRouter.handlePacket(coordinator, members.get(2), wrongSectorPkt);
      check(SessionObservations.revision(db) > obs4, "Case B(4): 跨扇区 sectorId 必须记录风控");
      check(
          queryInt(db, "SELECT COUNT(*) FROM l016_secret_chest_ledger") == 0,
          "Case B(4): 全部非法请求后账本总行数必须为 0");

      // (1) 合法扇区坐标但客户端伪造 itemId="HACK_SWORD_999", quantity=99999
      Packet forgedLootPkt =
          new Packet(
              L016SecretRoomRouter.OP_C2S_OPEN_SECRET_CHEST,
              new PacketWriter()
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR)
                  .lenPrefixedUtf8(L016StageEasterEggCatalog.FIXTURE_CHEST_ID)
                  .lenPrefixedUtf8("HACK_SWORD_999")
                  .u32(99999)
                  .toByteArray());
      L016SecretRoomRouter.handlePacket(coordinator, members.get(0), forgedLootPkt);

      check(
          ledger.countRows(
                  db,
                  sharedKey,
                  L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR,
                  L016StageEasterEggCatalog.FIXTURE_CHEST_ID)
              == 1,
          "Case B(1): 合法坐标开箱应写入 1 行幂等账本");
      check(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM l016_chest_drop_items WHERE item_id = 'HACK_SWORD_999' OR quantity = 99999")
              == 0,
          "Case B(1): l016_chest_drop_items 严禁出现客户端伪造道具或数量");
      check(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM l016_chest_drop_items WHERE item_id = 'L016_SecretRelicBlade' AND quantity = 1")
              == 1,
          "Case B(1): 默认 L016ChestLootLedger 结算回调必须落库权威装备 L016_SecretRelicBlade x1");
      check(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM l016_chest_drop_items WHERE item_id = 'Gold' AND gold = 5000")
              == 1,
          "Case B(1): 默认 L016ChestLootLedger 结算回调必须落库权威金币 5000");

      PartyDungeonSync.RunSnapshot afterRun = parties.dungeonSync().snapshot(party.partySerial());
      check(afterRun != null && afterRun.drops().size() == 1, "Case B(1): PartyDungeonSync.drops 必须为 1");
      PartyDungeonSync.DropAssignment drop = afterRun.drops().get(0);
      check(
          "L016_SecretRelicBlade".equals(drop.itemId()) && drop.quantity() == 1,
          "Case B(1): PartyDungeonSync 分配物品必须为权威目录值，实际=" + drop);

      // 校验 0xF974 广播帧载荷严格为权威物品与数量
      List<Packet> leaderInbox = rx.getOrDefault(members.get(0).characterId(), List.of());
      Packet chestBroadcast =
          leaderInbox.stream()
              .filter(p -> p.opcode() == L016PartyRoomBroadcaster.OP_S2C_SECRET_CHEST_STATE)
              .findFirst()
              .orElse(null);
      check(chestBroadcast != null, "Case B(1): 应收到 0xF974 宝箱状态广播");
      PacketReader r = new PacketReader(chestBroadcast.body());
      String bRunKey = readLenPrefixedUtf8(r);
      String bSector = readLenPrefixedUtf8(r);
      String bChest = readLenPrefixedUtf8(r);
      r.u8(); // state
      r.u32(); // openerCharId
      r.u32(); // dropOwnerCharId
      readLenPrefixedUtf8(r); // dropId
      String bItemId = readLenPrefixedUtf8(r);
      int bQty = (int) r.u32();
      check(sharedKey.equals(bRunKey), "Case B(1): 广播运行键不匹配");
      check(L016StageEasterEggCatalog.FIXTURE_SECRET_SECTOR.equals(bSector), "Case B(1): 广播扇区不匹配");
      check(L016StageEasterEggCatalog.FIXTURE_CHEST_ID.equals(bChest), "Case B(1): 广播宝箱 ID 不匹配");
      check(
          "L016_SecretRelicBlade".equals(bItemId) && bQty == 1,
          "Case B(1): 0xF974 广播载荷必须为权威掉落，实际 itemId=" + bItemId + " qty=" + bQty);
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  /**
   * 用例 C（事务回滚零撕裂与无跨锁嵌套）：RewardSettlementCallback 抛出 SQLException 模拟事务失败，
   * 验证 WriteTxn 持有期间零调用 PartyDungeonSync、回滚后 drops 为空、ROUND_ROBIN 游标未前进、
   * chestSlot 回退 UNLOCKED、账本为 0，随后重试恰成功 1 次且游标从 0 开始分配。
   */
  private static void testTwoPhaseCommitRollbackZeroTearAndNoCrossLock() throws Exception {
    Path dbFile = Files.createTempFile("l016-case-c-twophase-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      SessionManager sessions = new SessionManager();
      PartyRuntimeService parties = makePartyService(sessions, (p, pkt) -> {}, System::nanoTime);
      List<Session> members =
          List.of(
              makeSession(sessions, 801, "TwoPhase0", "s-801"),
              makeSession(sessions, 802, "TwoPhase1", "s-802"),
              makeSession(sessions, 803, "TwoPhase2", "s-803"),
              makeSession(sessions, 804, "TwoPhase3", "s-804"));
      PartyModels.PartySnapshot party = buildFourPlayerParty(parties, members);
      check(
          parties.setLootRule(members.get(0), PartyModels.LootRule.ROUND_ROBIN).status()
              == PartyModels.Status.OK,
          "Case C: 切换 ROUND_ROBIN 拾取规则应成功");
      party = parties.getMyPartyInfo(members.get(0).characterId());
      PartyDungeonSync.RunSnapshot run =
          parties.dungeonSync().beginRun(party, "Stage_Secret_01", "Sector_TwoPhase", 1, 0);
      String sharedKey = L016SharedRunKeyResolver.partyRunKey(party.partySerial(), run.runId());

      AtomicBoolean insideDbTxn = new AtomicBoolean(false);
      AtomicBoolean assignedDuringDbTxn = new AtomicBoolean(false);
      AtomicInteger dropAssignedEvents = new AtomicInteger(0);
      parties.addDungeonEventListener(
          new PartyDungeonSync.DungeonEventListener() {
            @Override
            public void onDropAssigned(
                PartyDungeonSync.RunSnapshot snap, PartyDungeonSync.DropAssignment drop) {
              dropAssignedEvents.incrementAndGet();
              if (insideDbTxn.get()) {
                assignedDuringDbTxn.set(true);
              }
            }
          });

      L016ChestLedgerStore ledger = new L016ChestLedgerStore();
      L016SecretRoomCoordinator coordinator =
          new L016SecretRoomCoordinator(db, parties, ledger, null);
      parties.addDungeonEventListener(coordinator);

      check(
          coordinator.triggerSecretDoor(members.get(0), "Sector_TwoPhase").status()
              == DoorStatus.UNLOCKED_NOW,
          "Case C: 暗门解锁应成功");

      ChestOpenRequest req =
          new ChestOpenRequest("Sector_TwoPhase", "Chest_TwoPhase", "ITEM_PHASE_CORE", 1);
      ChestOpenResult failed =
          coordinator.openSecretChest(
              members.get(0),
              req,
              (conn, rk, r, opener) -> {
                insideDbTxn.set(true);
                try {
                  throw new SQLException("simulated-sqlite-write-failure");
                } finally {
                  insideDbTxn.set(false);
                }
              });

      check(failed.status() == ChestStatus.FAILED_ROLLED_BACK, "Case C: 抛 SQLException 必须返回 FAILED_ROLLED_BACK");
      check(
          coordinator.chestState(sharedKey, "Sector_TwoPhase", "Chest_TwoPhase")
              == ChestState.UNLOCKED,
          "Case C: 回滚后 chestSlot 必须回退至 UNLOCKED");
      check(
          ledger.countRows(db, sharedKey, "Sector_TwoPhase", "Chest_TwoPhase") == 0,
          "Case C: 回滚后 l016_secret_chest_ledger 行数必须为 0");
      check(
          parties.dungeonSync().snapshot(party.partySerial()).drops().isEmpty(),
          "Case C: 回滚后 PartyDungeonSync.drops 必须保持为空");
      check(dropAssignedEvents.get() == 0, "Case C: 事务回滚时不得触发任何 onDropAssigned 回调");
      check(!assignedDuringDbTxn.get(), "Case C: 持有 DB 写事务期间严禁调用 PartyDungeonSync");

      AtomicInteger retrySettleCount = new AtomicInteger(0);
      ChestOpenResult retried =
          coordinator.openSecretChest(
              members.get(1),
              req,
              (conn, rk, r, opener) -> {
                insideDbTxn.set(true);
                try {
                  retrySettleCount.incrementAndGet();
                } finally {
                  insideDbTxn.set(false);
                }
              });
      check(retried.status() == ChestStatus.CLAIMED_NOW, "Case C: 正常回调重试必须成功返回 CLAIMED_NOW");
      check(retrySettleCount.get() == 1, "Case C: 重试结算回调执行 1 次");
      check(dropAssignedEvents.get() == 1, "Case C: 提交后应恰触发 1 次 onDropAssigned");
      check(!assignedDuringDbTxn.get(), "Case C: 阶段二 assignDrop 必须在 WriteTxn 关闭后执行，零跨锁嵌套");
      check(
          ledger.countRows(db, sharedKey, "Sector_TwoPhase", "Chest_TwoPhase") == 1,
          "Case C: 重试成功后账本行数必须为 1");
      PartyDungeonSync.RunSnapshot afterRetry =
          parties.dungeonSync().snapshot(party.partySerial());
      check(afterRetry != null && afterRetry.drops().size() == 1, "Case C: 重试成功后 drops 数量为 1");
      check(
          afterRetry.drops().get(0).ownerCharId() == members.get(0).characterId(),
          "Case C: ROUND_ROBIN 游标在失败回滚时未前进，重试首次分配归属应为首位队员 "
              + members.get(0).characterId()
              + "，实际="
              + afterRetry.drops().get(0).ownerCharId());
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  public static void main(String[] args) throws Exception {
    testFourThreadConcurrentChestMutexAndBroadcast();
    testSoloFallbackAndHundredReplayFairPlay();
    testCrossRestartPersistenceIdempotency();
    testTransactionFailureRollbackAllowsRetry();
    testPreconditionDoorGateAndRunCompletionCleanup();
    testPartyLeaveKickAndCompleteRunBlocksSoloFallback();
    testRouterAuthoritativeCatalogSpatialGateAndDefaultSettlement();
    testTwoPhaseCommitRollbackZeroTearAndNoCrossLock();
    System.out.println("PASS: L016PartyConcurrentLootTest");
  }
}
