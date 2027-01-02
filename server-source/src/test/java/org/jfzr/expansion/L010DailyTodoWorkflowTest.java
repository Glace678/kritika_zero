// 【模块职责】回归验证 L010 0x0E58 编码、并发扣费重抽、已领保护与 0xD3DA 双向通道过滤。
// 【上游入口与下游输出】在隔离 SQLite 与合成 DailyTodo XML 上驱动 L010DailyTodoResetService 与 EmbeddedChannel。
// 【线程模型与不变量】并发测试通过 CountDownLatch 同步起跑；严禁超额扣费、误删已领回执或跨通道领奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.expansion.L010DailyTodoWorkflowTest。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l010.L010DailyTodoConfig;
import org.jfzr.expansion.l010.L010DailyTodoResetService;
import org.jfzr.expansion.l010.L010DailyTodoResetService.PaymentMode;
import org.jfzr.expansion.l010.L010DailyTodoResetService.PaymentUsed;
import org.jfzr.expansion.l010.L010DailyTodoResetService.RejectReason;
import org.jfzr.expansion.l010.L010DailyTodoResetService.ResetOutcome;
import org.jfzr.expansion.l010.L010DailyTodoWireCodec;
import org.jfzr.expansion.l010.L010DailyTodoWireCodec.ConditionSnapshot;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L010DailyTodoWorkflowTest {
  private static final Instant FIXED_NOW = Instant.parse("2026-12-24T02:00:00Z");

  private record Harness(
      Path home, Database db, GameContext context, EmbeddedChannel channel,
      Session session, long owner, DailyMissionRules rules,
      L010DailyTodoConfig.ResetPolicy policy) implements AutoCloseable {
    @Override
    public void close() throws Exception {
      channel.finishAndReleaseAll();
      context.close();
      db.close();
      removeDir(home);
    }
  }

  private L010DailyTodoWorkflowTest() {}

  public static void main(String[] args) throws Exception {
    verify0x0E58WireAlignment();
    verifyMissingConfigAndInsufficientFunds();
    verifyConcurrentResetLimitAndFunds();
    verifyPaidResetPreservesClaimedAndPushesSequence();
    verifyBidirectionalLaneAndProgressPush();
    verifyHighGoldClaimAndOverflowGuard();
    verifyPaidResetSyncPackets();
    System.out.println(
        "PASS L010DailyTodoWorkflowTest: 0x0E58 wire, concurrency, paid reset, 0xD3DA lanes, 64-bit gold & sync");
  }

  private static void verify0x0E58WireAlignment() {
    var stageState = new DailyMissionService.State("Daily_Stage_A", false, Map.of("Stage_A", 2));
    var stageSnap = new ConditionSnapshot("Daily_Stage_A", false, Map.of("Stage_A", 2), 0, 0);
    var pkt = L010DailyTodoWireCodec.encodeActiveDailyTodoChanged("剑魔测试员", List.of(stageSnap));
    expect(pkt.opcode() == 0x0E58, "opcode must be 0x0E58");

    var reader = new PacketReader(pkt.body());
    expect("剑魔测试员".equals(QuestCodec.readString(reader)), "PlayerId wstring round-trip");
    expect(reader.u16() == 12906 && reader.u16() == 14652, "ChangeConditions tag 12906/14652");
    expect(reader.u32() == 1L, "ChangeConditions array size must be 1");

    byte[] acceptedBody = DailyMissionWire.accepted(List.of(stageState)).body();
    int playerBytes = RoleListBuilder.wstr("剑魔测试员").length;
    byte[] l010Slice = Arrays.copyOfRange(pkt.body(), playerBytes + 8, pkt.body().length);
    byte[] wireSlice = Arrays.copyOfRange(acceptedBody, 8, acceptedBody.length);
    expect(Arrays.equals(l010Slice, wireSlice), "0x0E58 ActiveCondition matches 0x8F32 byte-for-byte");

    var enhSnap = new ConditionSnapshot("Daily_Enhance_1", false, Map.of(), 2, 1);
    var multi = L010DailyTodoWireCodec.encodeActiveDailyTodoChanged("HeroA", List.of(stageSnap, enhSnap));
    var decoded = L010DailyTodoWireCodec.decodeActiveDailyTodoChanged(multi);
    expect("HeroA".equals(decoded.playerId()) && decoded.changeConditions().size() == 2, "multi decode");
    expect(decoded.changeConditions().get(1).remainAttemptEnhance() == 2, "attempt count mismatch");
    expect(decoded.changeConditions().get(1).remainInheritEnhance() == 1, "inherit count mismatch");
  }

  private static void verifyMissingConfigAndInsufficientFunds() throws Exception {
    try (var h = createHarness("l010-guards-", 50L)) {
      var missingPolicy = L010DailyTodoConfig.load(h.home.resolve("nonexistent"));
      expect(!missingPolicy.isResettable(), "missing XML must degrade to non-resettable");
      var missingSvc = new L010DailyTodoResetService(
          h.db, h.rules, missingPolicy, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      var missOut = missingSvc.resetDaily(h.owner, PaymentMode.AUTO);
      expect(!missOut.success() && missOut.reason() == RejectReason.CONFIG_MISSING, "CONFIG_MISSING");

      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      var poor = newService(h).resetDaily(h.owner, PaymentMode.AUTO);
      expect(!poor.success() && poor.reason() == RejectReason.INSUFFICIENT_FUNDS, "INSUFFICIENT_FUNDS");
      expect(readGold(h.db, h.owner) == 50L, "gold untouched on reject");
      expect(
          unclaimedMissions(h.db, h.owner, "2026-12-24").equals(Set.of("Daily_Stage_B", "Daily_Stage_C")),
          "old unclaimed missions preserved when funds insufficient");
    }
  }

  private static void verifyConcurrentResetLimitAndFunds() throws Exception {
    try (var h = createHarness("l010-conc-limit-", 500L)) {
      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      var outcomes = runConcurrentResets(newService(h), h.owner, 8, PaymentMode.GOLD_ONLY);
      long ok = outcomes.stream().filter(ResetOutcome::success).count();
      long limitHit = outcomes.stream().filter(o -> o.reason() == RejectReason.LIMIT_REACHED).count();
      expect(ok == 2L && limitHit == 6L, "concurrent limit race: ok=" + ok + " limit=" + limitHit);
      expect(readGold(h.db, h.owner) == 300L, "concurrent gold must be 300");
      expect(resetReceiptCount(h.db, h.owner, "2026-12-24") == 2, "must have 2 USER_RESET receipts");
    }
    try (var h = createHarness("l010-conc-funds-", 150L)) {
      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      var outcomes = runConcurrentResets(newService(h), h.owner, 6, PaymentMode.GOLD_ONLY);
      long ok = outcomes.stream().filter(ResetOutcome::success).count();
      long noFunds = outcomes.stream().filter(o -> o.reason() == RejectReason.INSUFFICIENT_FUNDS).count();
      expect(ok == 1L && noFunds == 5L, "concurrent funds race: ok=" + ok + " noFunds=" + noFunds);
      expect(readGold(h.db, h.owner) == 50L, "concurrent funds must leave 50 gold");
      expect(unclaimedMissions(h.db, h.owner, "2026-12-24").size() == 2, "active tasks preserved");
    }
  }

  private static void verifyPaidResetPreservesClaimedAndPushesSequence() throws Exception {
    try (var h = createHarness("l010-reset-seq-", 250L)) {
      var svc = newService(h);
      svc.recordProgress(h.owner, "ev_stage_a", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      expect(svc.claimBatch(h.owner, 2, List.of("Daily_Stage_A")).completedIds().equals(List.of("Daily_Stage_A")),
          "Daily_Stage_A claimed");
      expect(readGold(h.db, h.owner) == 300L, "gold after claim");

      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      expect(svc.tryHandle(h.context, h.session, checkedEnvelope(0x4719, new byte[0])), "0x4719 handled");
      var pkts = drain(h.channel);
      expect(pkts.size() == 4 && pkts.get(0).opcode() == 0x8671 && pkts.get(1).opcode() == 0x0069
          && pkts.get(2).opcode() == 0x0E58 && pkts.get(3).opcode() == 0x2465,
          "reset packet order 0x8671 -> 0x0069 -> 0x0E58 -> 0x2465");
      expect(new PacketReader(pkts.get(0).body()).u32() == 0L, "0x8671 resultCode == 0");
      expect("200".equals(NativeScalarCodec.decode(pkts.get(3)).get("Value")),
          "0x2465 carries updated gold 200");

      var decoded = L010DailyTodoWireCodec.decodeActiveDailyTodoChanged(pkts.get(2));
      expect("L010Hero".equals(decoded.playerId()), "0x0E58 PlayerId matches character");
      var newIds = unclaimedMissions(h.db, h.owner, "2026-12-24");
      expect(newIds.size() == 2 && !newIds.contains("Daily_Stage_A")
          && !newIds.equals(Set.of("Daily_Stage_B", "Daily_Stage_C")), "fresh pool drawn: " + newIds);
      expect(evidenceExists(h.db, h.owner, "ev_stage_a"), "p4_daily_evidence survives reset");
      expect(readGold(h.db, h.owner) == 200L, "gold 300 -> 200");

      try (var conn = h.db.open()) {
        RewardInventory.give(conn, h.owner, "Daily_Reset_Ticket", 1);
      }
      expect(svc.tryHandle(h.context, h.session, checkedEnvelope(0x4719, new byte[0])), "ticket reset");
      var ticketPkts = drain(h.channel);
      expect(ticketPkts.size() == 4 && ticketPkts.get(0).opcode() == 0x8671
          && ticketPkts.get(1).opcode() == 0x0069 && ticketPkts.get(2).opcode() == 0x0E58
          && ticketPkts.get(3).opcode() == 60812,
          "ticket reset pushes 0x8671 -> 0x0069 -> 0x0E58 -> 60812");
      expect(readGold(h.db, h.owner) == 200L && itemCount(h.db, h.owner, "Daily_Reset_Ticket") == 0L,
          "ticket consumed without gold deduction");
    }
  }

  private static void verifyBidirectionalLaneAndProgressPush() throws Exception {
    try (var h = createHarness("l010-lanes-", 100L)) {
      var legacy = new DailyMissionService(h.db, h.rules, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
      expect(!legacy.acceptOnce(h.owner, List.of("Once_Level_1")).isEmpty(), "accept Once_Level_1");

      var svc = newService(h);
      var enhOut = svc.recordProgressAndPush(
          h.context, h.session, h.owner, "enh_1", DailyMissionRules.Event.ATTEMPT_ENHANCE, "*");
      expect(enhOut.recorded(), "ATTEMPT_ENHANCE recorded");
      var enhPkts = drain(h.channel);
      expect(enhPkts.size() == 1 && enhPkts.get(0).opcode() == 0x0E58, "progress pushes 0x0E58");
      expect(L010DailyTodoWireCodec.decodeActiveDailyTodoChanged(enhPkts.get(0))
          .changeConditions().get(0).completable(), "Daily_Enhance_1 completable");

      svc.recordProgressAndPush(
          h.context, h.session, h.owner, "inh_1", DailyMissionRules.Event.INHERIT_ENHANCE, "*");
      drain(h.channel);

      expect(svc.tryHandle(h.context, h.session, buildClaimPacket(2, List.of("Once_Level_1", "Daily_Enhance_1"))),
          "0xD3DA lane 2 handled");
      var lane2Pkts = drain(h.channel);
      expect(decodeCompleteIds(findPacket(lane2Pkts, 0x5584)).equals(List.of("Daily_Enhance_1")),
          "lane 2 rejects Once_Level_1");
      expect(findPacket(lane2Pkts, 0x0E58) != null, "lane 2 pushes 0x0E58");

      expect(svc.tryHandle(h.context, h.session,
          buildClaimPacket(1, List.of("Daily_Inherit_1", "DailyBox_1", "Once_Level_1"))),
          "0xD3DA lane 1 handled");
      var lane1Pkts = drain(h.channel);
      expect(decodeCompleteIds(findPacket(lane1Pkts, 0x5584)).equals(List.of("Once_Level_1")),
          "lane 1 rejects GROUP/DailyBox");
      expect(findPacket(lane1Pkts, 0x0E58) != null, "lane 1 pushes 0x0E58");
    }
  }

  private static void verifyHighGoldClaimAndOverflowGuard() throws Exception {
    long startGold = 3_000_000_000L;
    try (var h = createHarness("l010-high-gold-", startGold)) {
      var svc = newService(h);
      svc.recordProgress(h.owner, "ev_zero", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Zero");
      var zeroOut = svc.claimBatch(h.owner, 2, List.of("Daily_ZeroGold_Stage"));
      expect(zeroOut.completedIds().equals(List.of("Daily_ZeroGold_Stage")),
          "high-gold character claims 0-gold daily mission");
      expect(readGold(h.db, h.owner) == startGold, "0-gold claim preserves 3,000,000,000 gold");

      svc.recordProgress(h.owner, "ev_stage_a_hi", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      var posOut = svc.claimBatch(h.owner, 2, List.of("Daily_Stage_A"));
      expect(posOut.completedIds().equals(List.of("Daily_Stage_A")),
          "high-gold character claims +50 gold daily mission");
      expect(readGold(h.db, h.owner) == startGold + 50L, "gold becomes 3,000,000,050");
    }

    long nearMax = Long.MAX_VALUE - 10L;
    try (var h = createHarness("l010-overflow-", nearMax)) {
      var svc = newService(h);
      svc.recordProgress(h.owner, "ev_stage_a_ovf", DailyMissionRules.Event.STAGE_CLEAR, "Stage_A");
      var ovfOut = svc.claimBatch(h.owner, 2, List.of("Daily_Stage_A"));
      expect(ovfOut.completedIds().isEmpty(), "64-bit gold overflow claim must be rejected");
      expect(readGold(h.db, h.owner) == nearMax, "overflow rejection preserves original gold");
      expect(unclaimedMissions(h.db, h.owner, "2026-12-24").contains("Daily_Stage_A"),
          "savepoint rollback leaves Daily_Stage_A unclaimed");

      svc.recordProgress(h.owner, "ev_zero_ovf", DailyMissionRules.Event.STAGE_CLEAR, "Stage_Zero");
      var zeroNearMax = svc.claimBatch(h.owner, 2, List.of("Daily_ZeroGold_Stage"));
      expect(zeroNearMax.completedIds().equals(List.of("Daily_ZeroGold_Stage")),
          "0-gold claim still succeeds near Long.MAX_VALUE");
      expect(readGold(h.db, h.owner) == nearMax, "0-gold claim near Long.MAX_VALUE keeps gold unchanged");
    }
  }

  private static void verifyPaidResetSyncPackets() throws Exception {
    try (var h = createHarness("l010-gold-sync-", 250L)) {
      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      var svc = newService(h);
      var goldOut = svc.handleResetDailyTodo(h.context, h.session, h.owner, PaymentMode.GOLD_ONLY);
      expect(goldOut.success() && goldOut.paymentUsed() == PaymentUsed.GOLD, "GOLD_ONLY reset succeeded");
      expect(goldOut.consumedItems().isEmpty(), "GOLD_ONLY consumedItems is empty");
      var pkts = drain(h.channel);
      expect(pkts.size() == 4 && pkts.get(0).opcode() == 0x8671 && pkts.get(1).opcode() == 0x0069
          && pkts.get(2).opcode() == 0x0E58 && pkts.get(3).opcode() == 0x2465,
          "GOLD_ONLY packet sequence 0x8671 -> 0x0069 -> 0x0E58 -> 0x2465");
      expect("150".equals(NativeScalarCodec.decode(pkts.get(3)).get("Value")),
          "0x2465 carries exact post-deduction gold 150");
    }

    try (var h = createHarness("l010-ticket-sync-", 50L)) {
      seedUnclaimed(h.db, h.owner, "2026-12-24", List.of("Daily_Stage_B", "Daily_Stage_C"));
      var svc = newService(h);
      var rejectOut = svc.handleResetDailyTodo(h.context, h.session, h.owner, PaymentMode.TICKET_ONLY);
      expect(!rejectOut.success() && rejectOut.reason() == RejectReason.INSUFFICIENT_FUNDS,
          "ticket reset rejected when no tickets");
      var rejectPkts = drain(h.channel);
      expect(rejectPkts.size() == 2 && rejectPkts.get(0).opcode() == 0x8671
          && rejectPkts.get(1).opcode() == 0x0069,
          "rejected reset sends only 0x8671 and 0x0069");

      try (var conn = h.db.open()) {
        RewardInventory.give(conn, h.owner, "Daily_Reset_Ticket", 2);
      }
      var partOut = svc.handleResetDailyTodo(h.context, h.session, h.owner, PaymentMode.TICKET_ONLY);
      expect(partOut.success() && partOut.paymentUsed() == PaymentUsed.TICKET
          && partOut.consumedItems().size() == 1 && partOut.consumedItems().get(0).after() != null,
          "2 -> 1 ticket reset records partial removal");
      var partPkts = drain(h.channel);
      expect(partPkts.size() == 4 && partPkts.get(0).opcode() == 0x8671
          && partPkts.get(1).opcode() == 0x0069 && partPkts.get(2).opcode() == 0x0E58
          && partPkts.get(3).opcode() == 60812,
          "2 -> 1 ticket reset pushes 60812");
      var afterRow = partOut.consumedItems().get(0).after();
      expect(afterRow.count() == 1 && Arrays.equals(partPkts.get(3).body(),
          BackpackSender.buildDefinition(afterRow, afterRow.count())),
          "2 -> 1 60812 packet matches BackpackSender.buildDefinition");

      var delOut = svc.handleResetDailyTodo(h.context, h.session, h.owner, PaymentMode.TICKET_ONLY);
      expect(delOut.success() && delOut.paymentUsed() == PaymentUsed.TICKET
          && delOut.consumedItems().size() == 1 && delOut.consumedItems().get(0).after() == null,
          "1 -> 0 ticket reset records full slot depletion");
      var delPkts = drain(h.channel);
      expect(delPkts.size() == 4 && delPkts.get(0).opcode() == 0x8671
          && delPkts.get(1).opcode() == 0x0069 && delPkts.get(2).opcode() == 0x0E58
          && delPkts.get(3).opcode() == 60812,
          "1 -> 0 ticket reset pushes 60812");
      var beforeRow = delOut.consumedItems().get(0).before();
      expect(beforeRow.count() == 1 && Arrays.equals(delPkts.get(3).body(),
          BackpackSender.buildDelete(beforeRow, beforeRow.count())),
          "1 -> 0 60812 packet matches BackpackSender.buildDelete");
    }
  }

  private static List<ResetOutcome> runConcurrentResets(
      L010DailyTodoResetService svc, long owner, int threads, PaymentMode mode) throws Exception {
    var pool = Executors.newFixedThreadPool(threads);
    var gate = new CountDownLatch(1);
    var futures = new ArrayList<Future<ResetOutcome>>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          gate.await();
          return svc.resetDaily(owner, mode);
        }));
      }
      gate.countDown();
      var outcomes = new ArrayList<ResetOutcome>(threads);
      for (var f : futures) {
        outcomes.add(f.get());
      }
      return outcomes;
    } finally {
      pool.shutdownNow();
    }
  }

  private static L010DailyTodoResetService newService(Harness h) {
    return new L010DailyTodoResetService(h.db, h.rules, h.policy, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
  }

  private static Harness createHarness(String prefix, long startGold) throws Exception {
    Path home = Files.createTempDirectory(prefix);
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      var rules = writeFixture(home);
      var policy = L010DailyTodoConfig.load(home);
      Path dbFile = home.resolve("fixture.db");
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", home.toAbsolutePath().toString());
      var config = ServerConfig.load();
      var db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
      db.applySchema();
      installTables(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var context = ctor.newInstance(config, db);
      var channel = new EmbeddedChannel();
      var session = new Session(prefix + "sess", channel, Stage.GAME);
      long acctId = context.accounts().findOrCreate("l010_user", "").id();
      session.account("l010_user");
      session.accountId(acctId);
      var role = context.characters().create(acctId, 0, "L010Hero", 1);
      try (var conn = db.open();
          var st = conn.prepareStatement("UPDATE game_character SET level=70,gold=? WHERE id=?")) {
        st.setLong(1, startGold);
        st.setLong(2, role.id());
        st.executeUpdate();
      }
      session.selectCharacter(role);
      session.playerSerial(Math.toIntExact(role.id()));
      return new Harness(home, db, context, channel, session, role.id(), rules, policy);
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevRes);
    }
  }

  private static void installTables(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('CONSUME',1,'SHARED')");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
          + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
          + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
          + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value REAL DEFAULT 0)");
      sql.execute("INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability)"
          + " VALUES(1,'Daily_Reset_Ticket','CONSUME',99,0,'NORMAL',0),(2,'Reward_Potion','CONSUME',99,0,'NORMAL',0)");
      sql.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,"
          + "item_def_id TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,"
          + "equip_part TEXT,base_status_id TEXT,attack_power REAL,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,"
          + "kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
          + "PRIMARY KEY(instance_id,kind,status_key))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
          + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
          + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + "mission TEXT NOT NULL,period TEXT NOT NULL,accepted_at INTEGER NOT NULL,claimed_at INTEGER,"
          + "points INTEGER NOT NULL DEFAULT 0 CHECK(points>=0),PRIMARY KEY(owner,mission,period))");
      sql.execute("CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL,mission TEXT NOT NULL,period TEXT NOT NULL,"
          + "target TEXT NOT NULL,count INTEGER NOT NULL CHECK(count>=1),PRIMARY KEY(owner,mission,period,target),"
          + "FOREIGN KEY(owner,mission,period) REFERENCES p4_daily_mission(owner,mission,period) ON DELETE CASCADE)");
      sql.execute("CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + "event_id TEXT NOT NULL,PRIMARY KEY(owner,event_id))");
    }
  }

  private static DailyMissionRules writeFixture(Path home) throws Exception {
    Path dir = home.resolve("Common/Database/DailyTodo");
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("DailyTodoInfo.xml"), """
        <allm><DailyTodoInfo>
          <item><Id value="Once_Level_1"/><MissionType value="ONCE"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><Level value="(1,150)"/></CompleteCondition><CompleteReward><Gold value="20"/></CompleteReward></item>
          <item><Id value="Daily_Stage_A"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_A"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="50"/><DailyTodoAchievementPoint value="2"/></CompleteReward></item>
          <item><Id value="Daily_Stage_B"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_B"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward></item>
          <item><Id value="Daily_Stage_C"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_C"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward></item>
          <item><Id value="Daily_Stage_D"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_D"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward></item>
          <item><Id value="Daily_Stage_E"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_E"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="30"/><DailyTodoAchievementPoint value="1"/></CompleteReward></item>
          <item><Id value="Daily_ZeroGold_Stage"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/><StageConditions><item><key value="Stage_Zero"/><value><ClearCount value="1"/></value></item></StageConditions></CompleteCondition><CompleteReward><Gold value="0"/><DailyTodoAchievementPoint value="1"/></CompleteReward></item>
          <item><Id value="Daily_Enhance_1"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><AttemptEnhanceCount value="1"/></CompleteCondition><CompleteReward><Gold value="40"/><DailyTodoAchievementPoint value="2"/></CompleteReward></item>
          <item><Id value="Daily_Inherit_1"/><MissionType value="GROUP"/><ResetType value="DAILY"/><AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition><ExcludeCondition><Enable value="false"/></ExcludeCondition><CompleteCondition><InheritEnhanceCount value="1"/></CompleteCondition><CompleteReward><Gold value="45"/><DailyTodoAchievementPoint value="2"/></CompleteReward></item>
        </DailyTodoInfo></allm>
        """);
    Files.writeString(dir.resolve("DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dir.resolve("DailyTodoSupportInfo.xml"), """
        <allm><DailyTodoSupportInfo>
          <MaxUserResetCount value="2"/><UserResetGold value="100"/>
          <UserResetItemId value="Daily_Reset_Ticket"/><UserResetItemCount value="1"/><DailyActiveSlotCount value="2"/>
          <DailyRewards><item><Id value="DailyBox_1"/><RequiredPoint value="2"/><CompleteReward><Gold value="25"/><ItemsToGive><item><key value="Reward_Potion"/><value value="1"/></item></ItemsToGive></CompleteReward></item></DailyRewards>
        </DailyTodoSupportInfo></allm>
        """);
    return DailyMissionRules.load(home);
  }

  private static void seedUnclaimed(Database db, long owner, String period, List<String> ids) throws Exception {
    try (var conn = db.open();
        var st = conn.prepareStatement("INSERT OR IGNORE INTO p4_daily_mission(owner,mission,period,accepted_at) VALUES(?,?,?,?)")) {
      for (String id : ids) {
        st.setLong(1, owner);
        st.setString(2, id);
        st.setString(3, period);
        st.setLong(4, FIXED_NOW.getEpochSecond());
        st.executeUpdate();
      }
    }
  }

  private static Set<String> unclaimedMissions(Database db, long owner, String period) throws Exception {
    var set = new TreeSet<String>();
    try (var conn = db.open();
        var st = conn.prepareStatement("SELECT mission FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NULL")) {
      st.setLong(1, owner);
      st.setString(2, period);
      try (var rs = st.executeQuery()) {
        while (rs.next()) {
          set.add(rs.getString(1));
        }
      }
    }
    return set;
  }

  private static int resetReceiptCount(Database db, long owner, String period) throws Exception {
    try (var conn = db.open();
        var st = conn.prepareStatement("SELECT count(*) FROM p4_daily_mission WHERE owner=? AND period=? AND claimed_at IS NOT NULL AND mission LIKE 'USER_RESET:%'")) {
      st.setLong(1, owner);
      st.setString(2, period);
      try (var rs = st.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean evidenceExists(Database db, long owner, String eventId) throws Exception {
    try (var conn = db.open();
        var st = conn.prepareStatement("SELECT 1 FROM p4_daily_evidence WHERE owner=? AND event_id=?")) {
      st.setLong(1, owner);
      st.setString(2, eventId);
      try (var rs = st.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long readGold(Database db, long owner) throws Exception {
    try (var conn = db.open(); var st = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      st.setLong(1, owner);
      try (var rs = st.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long itemCount(Database db, long owner, String itemId) throws Exception {
    try (var conn = db.open()) {
      return RewardInventory.count(conn, owner, itemId);
    }
  }

  private static Packet buildClaimPacket(int missionType, List<String> ids) {
    var writer = new PacketWriter().u32(missionType).fieldTag("CompleteIds").u16(14652).u32(ids.size());
    for (String id : ids) {
      writer.bytes(RoleListBuilder.wstr(id));
    }
    return checkedEnvelope(0xD3DA, writer.toByteArray());
  }

  private static Packet checkedEnvelope(int opcode, byte[] payload) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int check = 0;
    for (byte data : input.array()) {
      check ^= (data & 255) << 8;
      for (int i = 0; i < 8; i++) {
        check = ((check << 1) ^ ((check & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    body.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, body.array());
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[length - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static List<String> decodeCompleteIds(Packet pkt) {
    expect(pkt != null && pkt.opcode() == 0x5584, "0x5584 present");
    var reader = new PacketReader(pkt.body());
    reader.u16();
    reader.u16();
    int size = (int) reader.u32();
    var ids = new ArrayList<String>(size);
    for (int i = 0; i < size; i++) {
      ids.add(QuestCodec.readString(reader));
    }
    return ids;
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElse(null);
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void expect(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Failed assertion: " + label);
    }
  }

  private static void removeDir(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
