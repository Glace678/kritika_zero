// 【模块职责】验证练习房双源门禁、GM 测试图门禁、无伪计数与免疫防回显闭环。
// 【上游入口与下游输出】通过进程内 Netty LocalChannel 驱动 P12WaveRouter，核验房间状态与 DB 零副作用。
// 【线程模型与不变量】所有实时派发在通道事件循环执行；隔离临时库与临时 XML，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 P12CombatStageService、StageVisitRequests 或 StagePracticeControl 后运行本用例。

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StagePracticeControl;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PracticeResetGateAndGmGuardsRegression {
  private static int checks = 0;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.toughness.enabled", "false");
    Path tempDir = Files.createTempDirectory("jfzr-practice-gm-guards-");
    Path resRoot = prepareTempResources(tempDir);
    Path dbPath = tempDir.resolve("practice-guards.db");
    Properties props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    MultiThreadIoEventLoopGroup loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    try {
      db.applySchema();
      seedSchemaAndAccounts(db);

      LocalAddress addr = new LocalAddress("practice-guards-" + UUID.randomUUID());
      Channel server =
          new ServerBootstrap()
              .group(loop)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                      ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                  })
              .bind(addr)
              .sync()
              .channel();
      Channel chPractice = connectLocal(loop, addr);
      Channel chDungeon = connectLocal(loop, addr);
      Channel chGm = connectLocal(loop, addr);
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db);

        Session practiceUser =
            onLoop(
                chPractice,
                () -> bindCombatSession(db, resRoot, chPractice, 101, 10L, 41001, "normal_user", "RgEvent_Training01"));
        Session dungeonUser =
            onLoop(
                chDungeon,
                () -> bindCombatSession(db, resRoot, chDungeon, 102, 10L, 41002, "normal_user", "Ep01Stage01"));
        Session gmUser =
            onLoop(
                chGm,
                () -> bindCombatSession(db, resRoot, chGm, 103, 20L, 41003, "gm_admin", "Ep01Stage01"));

        verifyPracticeRoomLoop(db, dao, practiceUser);
        verifyNonPracticeAndVillageIsolation(db, dao, dungeonUser, practiceUser);
        verifyBuffImmuneGuards(db, dao, dungeonUser);
        verifyEventOptionVerification(db, dao, practiceUser);
        verifyTestMapGmGuardsAndValidation(db, dao, dungeonUser, gmUser);
        verifyGmOverridesInDungeon(db, dao, gmUser);
        verifyZeroFakeProgressionRows(db);

        System.out.println("{\"practiceAndGmGuardAssertions\":" + checks + ",\"status\":\"PASS\"}");
      } finally {
        chPractice.close().sync();
        chDungeon.close().sync();
        chGm.close().sync();
        server.close().sync();
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      loop.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
      db.close();
      deleteTree(tempDir);
    }
  }

  private static void verifyPracticeRoomLoop(Database db, P12WaveStateDao dao, Session practiceUser)
      throws Exception {
    onLoop(
        practiceUser.channel(),
        () -> {
          StageCombatState room = practiceUser.stageRoom().combat();
          check(
              StagePracticeControl.isAuthorizedPractice(room, db, practiceUser),
              "practice room passes PracticeResetGate");

          // 1. 0x92D2 ApplyPracticeStatus with whitelisted stats
          byte[] validStatusBody =
              buildStatusMapBody(
                  Map.of(
                      StatusBundleCodec.statusKey("AttackPower"), 500.0,
                      StatusBundleCodec.statusKey("CriticalRate"), 15.0));
          List<Packet> statusReplies =
              dispatch(db, practiceUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, validStatusBody);
          check(statusReplies.size() == 1, "practice 0x92D2 emits reply");
          var decodedStatus =
              P12BinaryWireCodec.decodeFixedMapS2c(
                  P12CombatStageService.OP_APPLY_PRACTICE_STATUS, statusReplies.get(0).body(), 4, 8);
          check(decodedStatus.size() == 2, "practice 0x92D2 returns 2 applied status entries");
          Map<String, Double> panel = StagePracticeControl.effectiveStatusPanel(room, practiceUser);
          check(
              Math.abs(panel.getOrDefault("AttackPower", 0.0) - 1500.0) < 0.001,
              "practice 0x92D2 applies AttackPower +500 to room modifiers");

          // 0x92D2 invalid (NaN / overflow / unknown key) rejected & suppressed
          byte[] nanBody =
              buildStatusMapBody(Map.of(StatusBundleCodec.statusKey("AttackPower"), Double.NaN));
          check(
              dispatch(db, practiceUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, nanBody).isEmpty(),
              "practice 0x92D2 rejects NaN and suppresses reply");
          byte[] overflowBody =
              buildStatusMapBody(Map.of(StatusBundleCodec.statusKey("AttackPower"), 9_000_000.0));
          check(
              dispatch(db, practiceUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, overflowBody).isEmpty(),
              "practice 0x92D2 rejects out-of-range value");
          byte[] unknownKeyBody =
              buildStatusMapBody(Map.of(StatusBundleCodec.statusKey("FakeStat"), 10.0));
          check(
              dispatch(db, practiceUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, unknownKeyBody).isEmpty(),
              "practice 0x92D2 rejects non-whitelisted status key");

          // 2. 0xEE0B RequestChangeMp in practice room
          byte[] mpMinus =
              new PacketWriter().u32(practiceUser.playerSerial()).u32(-250).u32(1).u8(1).toByteArray();
          List<Packet> mpReplies =
              dispatch(db, practiceUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, mpMinus);
          check(mpReplies.size() == 1 && mpReplies.get(0).opcode() == 1201, "practice 0xEE0B emits ChangeMpResults");
          check(Math.abs(practiceUser.combatPlayerMp() - 750.0) < 0.001, "practice 0xEE0B updates MP to 750");
          check(verifyChangeMpReply(mpReplies.get(0).body(), practiceUser.playerSerial(), 750.0, true),
              "practice 0xEE0B encodes ChangeMpTable and ShowUi=true");

          // Clamp to MaxMp and 0
          byte[] mpOverflow =
              new PacketWriter().u32(practiceUser.playerSerial()).u32(5000).u32(1).u8(0).toByteArray();
          dispatch(db, practiceUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, mpOverflow);
          check(Math.abs(practiceUser.combatPlayerMp() - 1000.0) < 0.001, "practice 0xEE0B clamps MP to MaxMp");

          // Mismatched serial rejected
          byte[] wrongSerial =
              new PacketWriter().u32(practiceUser.playerSerial() + 99).u32(-300).u32(1).u8(1).toByteArray();
          check(
              dispatch(db, practiceUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, wrongSerial).isEmpty(),
              "practice 0xEE0B rejects mismatched serial");
          check(Math.abs(practiceUser.combatPlayerMp() - 1000.0) < 0.001, "mismatched serial leaves MP unchanged");

          // 3. 0x961B ReduceCooldowns in practice room
          long now = System.currentTimeMillis();
          check(room.verifySkillCooldown(practiceUser.playerSerial(), 777, now, 60_000L), "initial skill cooldown");
          check(!room.verifySkillCooldown(practiceUser.playerSerial(), 777, now + 10L, 60_000L), "skill on cooldown");
          dispatch(db, practiceUser, P12CombatStageService.OP_REDUCE_COOLDOWNS, new byte[0]);
          check(
              room.verifySkillCooldown(practiceUser.playerSerial(), 777, now + 20L, 60_000L),
              "practice 0x961B clears active room cooldown");

          // 4. 0xDBCD RenewPractice in practice room
          int dummySerial = 900123;
          room.monsterHp(dummySerial, 5000.0);
          room.monsterHp(dummySerial, 1200.0);
          // Also seed maximum via monsterHealth via direct field or verify cooldown + modifier clear
          check(room.verifySkillCooldown(practiceUser.playerSerial(), 888, now, 60_000L), "seed 2nd cooldown");
          check(!room.verifySkillCooldown(practiceUser.playerSerial(), 888, now + 10L, 60_000L), "2nd skill on cd");
          List<Packet> renewReplies =
              dispatch(db, practiceUser, P12CombatStageService.OP_RENEW_PRACTICE, new byte[0]);
          check(renewReplies.size() == 1 && renewReplies.get(0).opcode() == 0x6DF5, "practice 0xDBCD emits 0x6DF5");
          check(
              room.verifySkillCooldown(practiceUser.playerSerial(), 888, now + 20L, 60_000L),
              "practice 0xDBCD resets cooldowns");
          Map<String, Double> clearedPanel = StagePracticeControl.effectiveStatusPanel(room, practiceUser);
          check(
              Math.abs(clearedPanel.getOrDefault("AttackPower", 0.0) - 1000.0) < 0.001,
              "practice 0xDBCD clears practice status modifiers");
          return null;
        });
  }

  private static void verifyNonPracticeAndVillageIsolation(
      Database db, P12WaveStateDao dao, Session dungeonUser, Session practiceUser) throws Exception {
    onLoop(
        dungeonUser.channel(),
        () -> {
          StageCombatState room = dungeonUser.stageRoom().combat();
          check(
              !StagePracticeControl.isAuthorizedPractice(room, db, dungeonUser),
              "ordinary dungeon fails PracticeResetGate");

          long now = System.currentTimeMillis();
          check(room.verifySkillCooldown(dungeonUser.playerSerial(), 555, now, 60_000L), "dungeon seed cd");
          dispatch(db, dungeonUser, P12CombatStageService.OP_REDUCE_COOLDOWNS, new byte[0]);
          check(
              !room.verifySkillCooldown(dungeonUser.playerSerial(), 555, now + 10L, 60_000L),
              "dungeon 0x961B rejected with zero cooldown change");

          byte[] statusBody =
              buildStatusMapBody(Map.of(StatusBundleCodec.statusKey("AttackPower"), 500.0));
          check(
              dispatch(db, dungeonUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, statusBody).isEmpty(),
              "dungeon 0x92D2 rejected and suppressed");
          check(
              Math.abs(StagePracticeControl.effectiveStatusPanel(room, dungeonUser).get("AttackPower") - 1000.0) < 0.001,
              "dungeon 0x92D2 has zero status side effect");

          byte[] mpBody =
              new PacketWriter().u32(dungeonUser.playerSerial()).u32(-400).u32(1).u8(1).toByteArray();
          check(
              dispatch(db, dungeonUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, mpBody).isEmpty(),
              "dungeon 0xEE0B rejected and suppressed for non-GM");
          check(Math.abs(dungeonUser.combatPlayerMp() - 1000.0) < 0.001, "dungeon 0xEE0B leaves MP unchanged");

          check(
              dispatch(db, dungeonUser, P12CombatStageService.OP_RENEW_PRACTICE, new byte[0]).isEmpty(),
              "dungeon 0xDBCD rejected and suppressed");
          check(
              !room.verifySkillCooldown(dungeonUser.playerSerial(), 555, now + 20L, 60_000L),
              "dungeon 0xDBCD leaves cooldown intact");
          return null;
        });

    // Village isolation on practiceUser
    onLoop(
        practiceUser.channel(),
        () -> {
          practiceUser.villageEntry(true);
          try {
            byte[] statusBody =
                buildStatusMapBody(Map.of(StatusBundleCodec.statusKey("AttackPower"), 200.0));
            byte[] mpBody =
                new PacketWriter().u32(practiceUser.playerSerial()).u32(-100).u32(1).u8(1).toByteArray();
            check(
                dispatch(db, practiceUser, P12CombatStageService.OP_APPLY_PRACTICE_STATUS, statusBody).isEmpty(),
                "village 0x92D2 rejected");
            check(
                dispatch(db, practiceUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, mpBody).isEmpty(),
                "village 0xEE0B rejected");
            check(
                dispatch(db, practiceUser, P12CombatStageService.OP_RENEW_PRACTICE, new byte[0]).isEmpty(),
                "village 0xDBCD rejected");
          } finally {
            practiceUser.villageEntry(false);
          }
          return null;
        });
  }

  private static void verifyBuffImmuneGuards(Database db, P12WaveStateDao dao, Session dungeonUser)
      throws Exception {
    onLoop(
        dungeonUser.channel(),
        () -> {
          byte[] forged =
              new PacketWriter()
                  .u32(dungeonUser.playerSerial())
                  .u32(dungeonUser.playerSerial())
                  .u32(9999)
                  .u32(1)
                  .u32(1)
                  .toByteArray();
          check(
              dispatch(db, dungeonUser, P12CombatStageService.OP_BUFF_IMMUNE, forged).isEmpty(),
              "0xABEE forged packet without immune state suppressed on live channel");
          byte[] truncated = new PacketWriter().u32(dungeonUser.playerSerial()).toByteArray();
          check(
              dispatch(db, dungeonUser, P12CombatStageService.OP_BUFF_IMMUNE, truncated).isEmpty(),
              "0xABEE truncated packet suppressed without default forging");

          // Grant authoritative BuffImmune status in room and verify accepted
          dungeonUser.stageRoom().combat().statusEffect("test_immune", Map.of("BuffImmune", 1.0), System.nanoTime() + 60_000_000_000L);
          List<Packet> validReplies =
              dispatch(db, dungeonUser, P12CombatStageService.OP_BUFF_IMMUNE, forged);
          check(validReplies.size() == 1, "0xABEE permitted when target has authoritative BuffImmune");
          Map<String, Object> dec =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12CombatStageService.OP_BUFF_IMMUNE), validReplies.get(0).body());
          check(((Number) dec.get("Hash")).intValue() == 9999, "0xABEE verified Hash returned");
          return null;
        });
  }

  private static void verifyEventOptionVerification(
      Database db, P12WaveStateDao dao, Session practiceUser) throws Exception {
    dao.upsertProgressionState(practiceUser.characterId(), "event_option_7001", "ACTIVE", 1);
    onLoop(
        practiceUser.channel(),
        () -> {
          List<Packet> emptyRes =
              dispatch(db, practiceUser, P12CombatStageService.OP_VERIFY_EVENT_OPTION, new byte[0]);
          check(emptyRes.size() == 1, "0x2765 empty body returns empty Results reply");
          var emptyItems =
              P12BinaryWireCodec.decodeFixedArrayS2c(16922, emptyRes.get(0).body(), 1, false);
          check(emptyItems.isEmpty(), "0x2765 empty body has 0 Results");

          byte[] reqBody =
              new PacketWriter()
                  .u16(32568)
                  .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
                  .u32(3)
                  .u32(7001)
                  .u32(9999)
                  .u32(-5)
                  .toByteArray();
          List<Packet> res =
              dispatch(db, practiceUser, P12CombatStageService.OP_VERIFY_EVENT_OPTION, reqBody);
          check(res.size() == 1, "0x2765 returns VerifyEventOptionResult");
          var items = P12BinaryWireCodec.decodeFixedArrayS2c(16922, res.get(0).body(), 1, false);
          check(
              items.size() == 3 && items.get(0)[0] == 1 && items.get(1)[0] == 0 && items.get(2)[0] == 0,
              "0x2765 evaluates [7001=true, 9999=false, -5=false]");
          return null;
        });
  }

  private static void verifyTestMapGmGuardsAndValidation(
      Database db, P12WaveStateDao dao, Session regularUser, Session gmUser) throws Exception {
    // Register watchable room for regularUser
    regularUser.combatSector("Sector01");
    P12CombatReports.handle(
        db, regularUser, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
    long roomNo = StageG12LifecycleBridge.resolveWatchableRoomNumber(regularUser, regularUser.characterId());

    onLoop(
        regularUser.channel(),
        () -> {
          dispatch(db, regularUser, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
          check(
              "".equals(dao.loadProgressionValue(regularUser.characterId(), "last_test_village", "")),
              "regular online account blocked from OP_JOIN_TEST_VILLAGE");
          byte[] stageBody =
              new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector09")).u32(2).toByteArray();
          dispatch(db, regularUser, P12CombatStageService.OP_JOIN_TEST_STAGE, stageBody);
          check(
              "".equals(dao.loadProgressionValue(regularUser.characterId(), "last_test_stage", "")),
              "regular online account blocked from OP_JOIN_TEST_STAGE");
          return null;
        });

    // Verify watchable room was NOT closed by rejected regularUser call
    Session spectator = new Session("spec", null, null);
    spectator.characterId(999);
    spectator.account("spectator");
    List<Packet> watchReplies =
        dispatch(
            db,
            spectator,
            P12CombatStageService.OP_WATCH_STAGE,
            new PacketWriter().u32((int) roomNo).toByteArray());
    Map<String, Object> watchDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12CombatStageService.OP_WATCH_STAGE), watchReplies.get(0).body());
    check(((Number) watchDec.get("RoomNumber")).longValue() == roomNo, "regular 0x584E does not close watchable room");

    // GM account allowed with valid args, rejected with bad args
    onLoop(
        gmUser.channel(),
        () -> {
          dispatch(db, gmUser, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("../evil;drop"));
          check(
              "".equals(dao.loadProgressionValue(gmUser.characterId(), "last_test_village", "")),
              "GM 0x584E rejects invalid village identifier");
          dispatch(db, gmUser, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
          check(
              "Ep01Village01".equals(dao.loadProgressionValue(gmUser.characterId(), "last_test_village", "")),
              "GM 0x584E allows valid village identifier");

          byte[] badDiff =
              new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector05")).u32(99).toByteArray();
          dispatch(db, gmUser, P12CombatStageService.OP_JOIN_TEST_STAGE, badDiff);
          check(
              "".equals(dao.loadProgressionValue(gmUser.characterId(), "last_test_stage", "")),
              "GM 0xACDF rejects out-of-range difficulty");

          byte[] goodStage =
              new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector05")).u32(3).toByteArray();
          dispatch(db, gmUser, P12CombatStageService.OP_JOIN_TEST_STAGE, goodStage);
          check(
              "Sector05".equals(dao.loadProgressionValue(gmUser.characterId(), "last_test_stage", "")),
              "GM 0xACDF allows valid test stage");
          return null;
        });
  }

  private static void verifyGmOverridesInDungeon(
      Database db, P12WaveStateDao dao, Session gmUser) throws Exception {
    onLoop(
        gmUser.channel(),
        () -> {
          StageCombatState room = gmUser.stageRoom().combat();
          long now = System.currentTimeMillis();
          check(room.verifySkillCooldown(gmUser.playerSerial(), 321, now, 60_000L), "GM seed cd");
          dispatch(db, gmUser, P12CombatStageService.OP_REDUCE_COOLDOWNS, new byte[0]);
          check(
              room.verifySkillCooldown(gmUser.playerSerial(), 321, now + 10L, 60_000L),
              "GM 0x961B allowed in ordinary dungeon");

          byte[] mpBody =
              new PacketWriter().u32(gmUser.playerSerial()).u32(-300).u32(1).u8(1).toByteArray();
          List<Packet> mpReplies =
              dispatch(db, gmUser, P12CombatStageService.OP_REQUEST_CHANGE_MP, mpBody);
          check(mpReplies.size() == 1, "GM 0xEE0B allowed in ordinary dungeon");
          check(Math.abs(gmUser.combatPlayerMp() - 700.0) < 0.001, "GM 0xEE0B updates MP to 700");
          return null;
        });
  }

  private static void verifyZeroFakeProgressionRows(Database db) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    String[] forbiddenKeys = {
      "action_verify_options",
      "cooldown_reduces",
      "buff_immune_hits",
      "practice_status_applies",
      "mp_delta_requests",
      "stage_event_dbcd"
    };
    try (var conn = db.open();
        var stmt = conn.prepareStatement("SELECT COUNT(*) FROM p12_progression_state WHERE state_key = ?")) {
      for (String key : forbiddenKeys) {
        stmt.setString(1, key);
        try (var rs = stmt.executeQuery()) {
          check(rs.next() && rs.getInt(1) == 0, "zero fake progression rows for " + key);
        }
      }
    }
  }

  private static byte[] buildStatusMapBody(Map<Integer, Double> values) {
    PacketWriter w = new PacketWriter();
    w.u16(31937).u16(P12BinaryWireCodec.MAP_TYPE_TAG).u32(values.size());
    for (Map.Entry<Integer, Double> entry : values.entrySet()) {
      w.u32(entry.getKey()).f64(entry.getValue());
    }
    return w.toByteArray();
  }

  private static boolean verifyChangeMpReply(
      byte[] body, int expectedSerial, double expectedMp, boolean expectedShowUi) {
    PacketReader r = new PacketReader(body);
    if (r.u16() != 56955 || r.u16() != P12BinaryWireCodec.MAP_TYPE_TAG || r.u32() != 1L) {
      return false;
    }
    int serial = (int) r.u32();
    double mp = Double.longBitsToDouble(r.u64());
    boolean showUi = r.u8() == 1;
    return serial == expectedSerial
        && Math.abs(mp - expectedMp) < 0.001
        && showUi == expectedShowUi
        && r.remaining() == 0;
  }

  private static List<Packet> dispatch(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    return replies;
  }

  private static Session bindCombatSession(
      Database db,
      Path resRoot,
      Channel ch,
      int charId,
      long accountId,
      int serial,
      String login,
      String stageId) {
    Session s = new Session("test-" + charId, ch, Stage.GAME);
    s.account(login);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSerial(serial);
    s.currentStage(stageId);
    s.dungeonRunId(UUID.randomUUID().toString());
    s.dungeonDifficulty(0);
    s.actorStatusValues(Map.of("MaxHp", 5000.0, "MaxMp", 1000.0, "AttackPower", 1000.0));
    s.combatPlayerHp(5000.0);
    s.combatPlayerMp(1000.0);
    s.stageRoom().combat().bindCombat(db, resRoot, s, 70, 70, "NORMAL");
    return s;
  }

  private static Path prepareTempResources(Path tempDir) throws Exception {
    Path resRoot = tempDir.resolve("res");
    Path srcMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    copyDirectory(srcMinimal, resRoot);
    Path stageRoot = resRoot.resolve("Common/Database/Stage");
    Files.createDirectories(stageRoot);
    Files.writeString(
        stageRoot.resolve("StageDifficultySettings.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <Root>
          <StageDifficultySettings>
            <item>
              <Id value="NORMAL"/>
              <StatusIncreaseRate>
                <item><key value="MaxHp"/><value value="1.0"/></item>
              </StatusIncreaseRate>
            </item>
          </StageDifficultySettings>
        </Root>
        """);
    Path stageDir = stageRoot.resolve("EpEvent");
    Files.createDirectories(stageDir);
    Files.writeString(
        stageDir.resolve("RgEvent_Training01.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <Root>
          <Stage>
            <item type="Apple::Sdb::StageInfo">
              <Id value="RgEvent_Training01"/>
              <StageType value="STAGE"/>
              <IsPractice type="bool" value="false"/>
              <Practice>
                <Enable type="bool" value="true"/>
              </Practice>
            </item>
          </Stage>
        </Root>
        """);
    Files.writeString(
        stageDir.resolve("Ep01Stage01.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <Root>
          <Stage>
            <item type="Apple::Sdb::StageInfo">
              <Id value="Ep01Stage01"/>
              <StageType value="STAGE"/>
              <IsPractice type="bool" value="false"/>
              <Practice>
                <Enable type="bool" value="false"/>
              </Practice>
            </item>
          </Stage>
        </Root>
        """);
    return resRoot;
  }

  private static void seedSchemaAndAccounts(Database db) throws Exception {
    try (var c = db.open();
        var s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(Id TEXT PRIMARY KEY, StageType TEXT, src_file TEXT, Practice_Enable TEXT, IsPractice TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS p12_gm_privilege(account_login TEXT PRIMARY KEY, gm_level INTEGER)");
      s.execute("INSERT OR REPLACE INTO account(id, login, banned) VALUES (10, 'normal_user', 0), (20, 'gm_admin', 0)");
      s.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES (101, 10, 0, 'PracHero', 10, 70, 0), (102, 10, 1, 'DungHero', 10, 70, 0), (103, 20, 0, 'GmHero', 10, 70, 0)");
      s.execute("INSERT OR REPLACE INTO StageInfo(Id, StageType, src_file, Practice_Enable, IsPractice) VALUES ('RgEvent_Training01', 'STAGE', 'Stage/EpEvent/RgEvent_Training01.xml', 'true', 'false')");
      s.execute("INSERT OR REPLACE INTO StageInfo(Id, StageType, src_file, Practice_Enable, IsPractice) VALUES ('Ep01Stage01', 'STAGE', 'Stage/EpEvent/Ep01Stage01.xml', 'false', 'false')");
      s.execute("INSERT OR REPLACE INTO p12_gm_privilege(account_login, gm_level) VALUES ('gm_admin', 1)");
    }
  }

  private static Channel connectLocal(MultiThreadIoEventLoopGroup loop, LocalAddress addr) throws Exception {
    return new Bootstrap()
        .group(loop)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(addr)
        .sync()
        .channel();
  }

  private static <T> T onLoop(Channel ch, Callable<T> task) throws Exception {
    return ch.eventLoop().submit(task).get(10, TimeUnit.SECONDS);
  }

  private static void copyDirectory(Path src, Path dst) throws Exception {
    try (var walk = Files.walk(src)) {
      for (Path p : walk.toList()) {
        Path target = dst.resolve(src.relativize(p));
        if (Files.isDirectory(p)) {
          Files.createDirectories(target);
        } else {
          Files.createDirectories(target.getParent());
          Files.copy(p, target);
        }
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
