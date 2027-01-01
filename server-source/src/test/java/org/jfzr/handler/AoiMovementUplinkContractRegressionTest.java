// 【模块职责】回归验证 AOI 移动上行返回契约（UplinkOutcome）、前置边界守卫与 recordVerifiedPositionSync 防御性校验。
// 【上游入口与下游输出】直接驱动 VillagePositionStream、GameHandler.checkAndDispatchAoiMovement、GameHandler.dispatchTarget 与 P12CombatReports。
// 【线程模型与不变量】单 JVM 临时 SQLite 与 EmbeddedChannel 隔离执行，默认 enforceReports=false，不污染生产配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 AOI 上行契约、擂台 AABB 或世界边界守卫后须运行本测试。

package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.UplinkOutcome;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class AoiMovementUplinkContractRegressionTest {
  private static int checks;

  private AoiMovementUplinkContractRegressionTest() {}

  public static void main(String[] args) throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      check(!FairPlayReportBridge.enforceReportsEnabled(), "默认 enforceReports 应为 false");
      testCaseAInboundsTeleportDoesNotOverwrite();
      testCaseBOutOfBoundsAndNonFiniteNoPollutionNoCircuitBreak();
      testCaseCSoloThrottledMoveAndArenaVsTownBounds();
      testDirectRecordVerifiedPositionSyncGuards();
    } finally {
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
    }
    System.out.println("AoiMovementUplinkContractRegressionTest PASS (" + checks + " checks)");
  }

  /** 用例 A：边界内超速瞬移（(10.5,0,10.5) -> 50ms 后 (50000,0,50000)）拉回后不覆写权威坐标。 */
  private static void testCaseAInboundsTeleportDoesNotOverwrite() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> sent.add(pkt), clock::get, 10.0);
    Session sender = makeSession(sm, "case-a", 101, 2001, true, "TOWN_01", "Sector_01", 10.5f, 0f, 10.5f);
    try {
      float[] anchor = new float[] {10.5f, 0f, 10.5f};
      Packet anchorPkt = VillagePositionStream.encodePositionSync(sender.playerSerial(), anchor, 1000);
      check(
          GameHandler.checkAndDispatchAoiMovement(null, sender, anchorPkt, stream, null),
          "用例 A 初始锚点上行应被接受");
      sent.clear();

      clock.addAndGet(50_000_000L);
      Packet tpPkt =
          VillagePositionStream.encodePositionSync(
              sender.playerSerial(), new float[] {50000f, 0f, 50000f}, 1050);
      boolean accepted = GameHandler.checkAndDispatchAoiMovement(null, sender, tpPkt, stream, null);
      check(!accepted, "用例 A 边界内瞬移应返回 false");
      check(sent.size() == 1, "用例 A 应下发 1 个拉回包, 实际=" + sent.size());
      check(
          Arrays.equals(anchor, sender.scenePosition()),
          "用例 A session.scenePosition 必须保持 [10.5, 0.0, 10.5]");
      check(
          Arrays.equals(anchor, P12CombatReports.stateOf(sender).lastPosition),
          "用例 A ActorReportState.lastPosition 必须保持 [10.5, 0.0, 10.5]");
    } finally {
      P12CombatReports.clearState(sender);
    }
  }

  /** 用例 B：经 GameHandler.dispatchTarget 连续发送越界与 NaN 的 0xA8B2，不污染状态且不触发熔断。 */
  private static void testCaseBOutOfBoundsAndNonFiniteNoPollutionNoCircuitBreak() throws Exception {
    Path work = Files.createTempDirectory("aoi-contract-case-b-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = prepareMinimalResources(work);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActor(ctx.database());
      GameHandler handler = new GameHandler(ctx);
      EmbeddedChannel channel = new EmbeddedChannel();
      Session session = createDispatchSession(ctx, channel, actor);
      try {
        float[] anchor = new float[] {10.5f, 0f, 10.5f};
        P12CombatReports.recordVerifiedPositionSync(session, anchor, 1000L);
        Target<GameHandler> aoiTarget =
            GameHandler.buildRoutes().resolve(VillagePositionStream.OP_POSITION_SYNC, true, false);
        check(aoiTarget != null && "aoi.movement".equals(aoiTarget.name()), "应解析到 aoi.movement 路由");

        for (int i = 0; i < 6; i++) {
          Packet oob = rawPositionSyncPacket(session.playerSerial(), 200000f, 0f, 200000f, 1100 + i * 50);
          Packet nan = rawPositionSyncPacket(session.playerSerial(), Float.NaN, 0f, 0f, 1125 + i * 50);
          check(handler.dispatchTarget(session, oob, aoiTarget, true), "越界包第 " + i + " 次不应引发路由异常");
          check(handler.dispatchTarget(session, nan, aoiTarget, true), "NaN 包第 " + i + " 次不应引发路由异常");
        }
        check(
            Arrays.equals(anchor, P12CombatReports.stateOf(session).lastPosition),
            "用例 B ActorReportState.lastPosition 必须保持合法锚点");
        check(
            Arrays.equals(anchor, session.scenePosition()),
            "用例 B session.scenePosition 必须保持合法锚点");
        check(handler.consecutiveRouteFailures(session) == 0, "用例 B 连续路由失败次数必须保持 0");
        check(!session.isRevoked(), "用例 B 会话不得被熔断吊销");
      } finally {
        P12CombatReports.clearState(session);
        channel.finishAndReleaseAll();
      }
    }
  }

  /** 用例 C：0 观察者 + 50ms 扇出节流合法位移不被误拒；Arena01 AABB 生效且不误伤普通城镇。 */
  private static void testCaseCSoloThrottledMoveAndArenaVsTownBounds() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(2_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    Session solo = makeSession(sm, "case-c-solo", 201, 3001, true, "TOWN_01", "Sector_01", 10f, 0f, 10f);
    Session arena = makeSession(sm, "case-c-arena", 202, 3002, false, "Arena01", "ArenaSec", 10f, 0f, 10f);
    Session town = makeSession(sm, "case-c-town", 203, 3003, true, "TOWN_01", "Sector_02", 4995f, 0f, 5000f);
    try {
      verifySoloThrottledMove(stream, clock, solo);
      verifyArenaAndTownBounds(stream, clock, arena, town);
    } finally {
      P12CombatReports.clearState(solo);
      P12CombatReports.clearState(arena);
      P12CombatReports.clearState(town);
    }
  }

  private static void verifySoloThrottledMove(
      VillagePositionStream stream, AtomicLong clock, Session solo) {
    Packet p1 = VillagePositionStream.encodePositionSync(solo.playerSerial(), new float[] {10f, 0f, 10f}, 100);
    UplinkOutcome o1 = stream.onMovementUplinkWithOutcome(solo, p1);
    check(o1.accepted() && o1.fanoutCount() == 0, "0 观察者首帧应返回 accepted=true, fanoutCount=0");

    clock.addAndGet(10_000_000L);
    float[] next = new float[] {10.5f, 0f, 10f};
    Packet p2 = VillagePositionStream.encodePositionSync(solo.playerSerial(), next, 110);
    UplinkOutcome o2 = stream.onMovementUplinkWithOutcome(solo, p2);
    check(o2.accepted() && o2.fanoutCount() == 0, "10ms 节流窗内合法位移应 accepted=true, fanoutCount=0");

    clock.addAndGet(10_000_000L);
    float[] next2 = new float[] {11.0f, 0f, 10f};
    Packet p3 = VillagePositionStream.encodePositionSync(solo.playerSerial(), next2, 120);
    check(
        GameHandler.checkAndDispatchAoiMovement(null, solo, p3, stream, null),
        "单人节流帧经 GameHandler 应返回 true");
    check(Arrays.equals(next2, solo.scenePosition()), "单人节流帧应更新 session.scenePosition");
    check(
        Arrays.equals(next2, P12CombatReports.stateOf(solo).lastPosition),
        "单人节流帧应更新 ActorReportState.lastPosition");
  }

  private static void verifyArenaAndTownBounds(
      VillagePositionStream stream, AtomicLong clock, Session arena, Session town) {
    check(L073_ArenaPositionGuard.isRegisteredArenaStage("Arena01"), "Arena01 应识别为已注册擂台");
    check(!L073_ArenaPositionGuard.isRegisteredArenaStage("TOWN_01"), "TOWN_01 不应识别为擂台");

    float[] arenaOrigin = new float[] {10f, 0f, 10f};
    P12CombatReports.recordVerifiedPositionSync(arena, arenaOrigin, 100L);
    List<Packet> arenaPullbacks = new ArrayList<>();
    Packet arenaOob =
        VillagePositionStream.encodePositionSync(arena.playerSerial(), new float[] {5000f, 0f, 5000f}, 200);
    check(
        !GameHandler.checkAndDispatchAoiMovement(
            null, arena, arenaOob, stream, (s, pkt) -> arenaPullbacks.add(pkt)),
        "Arena01 发送 (5000,0,5000) 应被 L073 擂台盒拒绝");
    check(arenaPullbacks.size() == 1, "Arena01 越界应发出 1 个安全拉回包");
    check(Arrays.equals(arenaOrigin, arena.scenePosition()), "Arena01 越界后应保持原坐标");

    float[] townStep = new float[] {5000f, 0f, 5000f};
    Packet townAnchor =
        VillagePositionStream.encodePositionSync(town.playerSerial(), new float[] {4995f, 0f, 5000f}, 100);
    check(GameHandler.checkAndDispatchAoiMovement(null, town, townAnchor, stream, null), "城镇锚点应接受");
    clock.addAndGet(500_000_000L);
    Packet townMove = VillagePositionStream.encodePositionSync(town.playerSerial(), townStep, 600);
    check(
        GameHandler.checkAndDispatchAoiMovement(null, town, townMove, stream, null),
        "普通城镇合法步进至 (5000,0,5000) 不得被擂台盒误拒");
    check(Arrays.equals(townStep, town.scenePosition()), "普通城镇合法步进应更新 session.scenePosition");
    check(
        Arrays.equals(townStep, P12CombatReports.stateOf(town).lastPosition),
        "普通城镇合法步进应更新 ActorReportState.lastPosition");
  }

  private static void testDirectRecordVerifiedPositionSyncGuards() {
    Session s = new Session("direct-p12-guard", null, Stage.GAME);
    s.characterId(301);
    s.playerSerial(4001);
    try {
      float[] anchor = new float[] {25f, 1f, -30f};
      P12CombatReports.recordVerifiedPositionSync(s, anchor, 100L);
      anchor[0] = 999f;
      check(
          P12CombatReports.stateOf(s).lastPosition[0] == 25f,
          "recordVerifiedPositionSync 写入时应拷贝数组防止外部篡改");

      P12CombatReports.recordVerifiedPositionSync(s, new float[] {200000f, 0f, 0f}, 200L);
      P12CombatReports.recordVerifiedPositionSync(s, new float[] {Float.NaN, 0f, 0f}, 300L);
      P12CombatReports.recordVerifiedPositionSync(s, new float[] {0f, Float.POSITIVE_INFINITY, 0f}, 400L);
      float[] expected = new float[] {25f, 1f, -30f};
      check(
          Arrays.equals(expected, P12CombatReports.stateOf(s).lastPosition),
          "非法坐标直调 recordVerifiedPositionSync 不得污染 lastPosition");
      check(
          Arrays.equals(expected, s.scenePosition()),
          "非法坐标直调 recordVerifiedPositionSync 不得修改 scenePosition");
    } finally {
      P12CombatReports.clearState(s);
    }
  }

  private static Session makeSession(
      SessionManager sm,
      String id,
      int charId,
      int serial,
      boolean village,
      String stage,
      String sector,
      float x,
      float y,
      float z) {
    Session s = new Session(id, new EmbeddedChannel(), Stage.GAME);
    s.characterId(charId);
    s.account("acct_" + charId);
    s.playerSerial(serial);
    s.villageEntry(village);
    s.currentStage(stage);
    s.combatSector(sector);
    s.identityFrameSent(true);
    s.scenePosition(new float[] {x, y, z});
    sm.add(s);
    return s;
  }

  private static Packet rawPositionSyncPacket(int serial, float x, float y, float z, int ts) {
    PacketWriter w = new PacketWriter();
    w.u32(serial);
    w.u32(Float.floatToRawIntBits(x));
    w.u32(Float.floatToRawIntBits(y));
    w.u32(Float.floatToRawIntBits(z));
    w.u32(ts);
    return new Packet(VillagePositionStream.OP_POSITION_SYNC, w.toByteArray());
  }

  private static Path prepareMinimalResources(Path work) throws Exception {
    Path resourceRoot = work.resolve("resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static CharacterDao.Character seedActor(Database db) {
    var account = new AccountDao(db).findOrCreate("aoi_contract_fixture", "");
    var actor = new CharacterDao(db).create(account.id(), 0, "AoiContractHero", 1);
    check(actor != null && actor.id() > 0, "应成功创建测试角色");
    return actor;
  }

  private static Session createDispatchSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("aoi-contract-dispatch", channel, Stage.GAME);
    session.account("aoi_contract_fixture");
    session.selectCharacter(actor);
    session.playerSerial(9001);
    session.villageEntry(true);
    session.currentStage("TOWN_01");
    session.combatSector("Sector_01");
    session.identityFrameSent(true);
    session.combatPlayerHp(100.0);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void check(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
