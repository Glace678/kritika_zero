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
import java.sql.Statement;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.expansion.l016.L016ChestLedgerStore;
import org.jfzr.expansion.l016.L016ChestLootLedger;
import org.jfzr.expansion.l016.L016ChestLootLedger.ClaimRequest;
import org.jfzr.expansion.l016.L016ChestLootLedger.MemberLootTarget;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.jfzr.expansion.l016.L016PartyRoomBroadcaster;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenRequest;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenResult;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestStatus;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.DoorStatus;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestState;
import org.jfzr.expansion.l016.L016SharedRunKeyResolver;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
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

  public static void main(String[] args) throws Exception {
    testFourThreadConcurrentChestMutexAndBroadcast();
    testSoloFallbackAndHundredReplayFairPlay();
    testCrossRestartPersistenceIdempotency();
    testTransactionFailureRollbackAllowsRetry();
    testPreconditionDoorGateAndRunCompletionCleanup();
    testFourMemberGroundLootBridgeIndependentClaims();
    System.out.println("PASS: L016PartyConcurrentLootTest");
  }

  private static void testFourMemberGroundLootBridgeIndependentClaims() throws Exception {
    Path dbFile = Files.createTempFile("l016-party-ground-loot-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS monster_ground_loot("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "run_id TEXT NOT NULL,"
                + "sector_id TEXT NOT NULL,"
                + "npc_serial INTEGER NOT NULL,"
                + "ordinal INTEGER NOT NULL,"
                + "run_serial INTEGER,"
                + "item_id TEXT NOT NULL,"
                + "quantity INTEGER NOT NULL,"
                + "gold INTEGER NOT NULL,"
                + "grade TEXT NOT NULL,"
                + "status_xml TEXT NOT NULL,"
                + "x REAL NOT NULL,"
                + "y REAL NOT NULL,"
                + "z REAL NOT NULL,"
                + "npc_rank INTEGER NOT NULL,"
                + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                + "state TEXT NOT NULL DEFAULT 'GROUND',"
                + "inventory_id INTEGER,"
                + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
                + "UNIQUE(character_id,run_id,run_serial))");
        st.execute(
            "CREATE TABLE IF NOT EXISTS monster_ground_status("
                + "loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE,"
                + "status_key TEXT NOT NULL,"
                + "value REAL NOT NULL,"
                + "PRIMARY KEY(loot_id,status_key))");
        st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, 'p4', 'x')");
        for (int id = 601; id <= 604; id++) {
          st.execute(
              "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, gold)"
                  + " VALUES(" + id + ", 1, " + (id - 601) + ", 'PartyHero" + id + "', 500)");
        }
      }

      List<MemberLootTarget> recipients =
          List.of(
              new MemberLootTarget(601L, "party-run-601"),
              new MemberLootTarget(602L, "party-run-602"),
              new MemberLootTarget(603L, "party-run-603"),
              new MemberLootTarget(604L, "party-run-604"));
      ClaimRequest req =
          new ClaimRequest(
              "party:77:run-shared",
              "party-run-601",
              "Sector_Secret_A",
              "SECRET_CHEST",
              "Chest_Party_4",
              601L,
              93001,
              120.0F,
              0.0F,
              140.0F,
              recipients);
      L016ChestLootLedger lootLedger = new L016ChestLootLedger();
      var outcome =
          lootLedger.claimAndPersistDrops(
              db, req, List.of(new LootEntry("Gold", 1, 3000L, "COMMON", 0, 4, 0.0F)));
      check(outcome.claimed(), "4人全队掉落账本首次落库必须成功");
      check(outcome.drops().size() == 4, "4人队伍必须产出4条独立归属掉落");

      MonsterLootDao dao = new MonsterLootDao(db);
      for (MemberLootTarget member : recipients) {
        var memberDrops = outcome.dropsForCharacter(member.characterId());
        check(memberDrops.size() == 1, "每名队员必须有1条独立掉落");
        MonsterLootDao.Claim claim =
            dao.claim(
                member.characterId(),
                member.lootRunId(),
                "Sector_Secret_A",
                memberDrops.get(0).groundSerial());
        check(
            claim.result() == 0 && !claim.replay() && claim.afterGold() == claim.beforeGold() + 3000L,
            "队员 " + member.characterId() + " 必须成功拾取专属宝箱金币");
      }
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }
}
