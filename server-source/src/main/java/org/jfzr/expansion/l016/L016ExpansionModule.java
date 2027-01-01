// 【模块职责】L016 密室彩蛋引擎的唯一对外只读/调度门面与路由注册入口。
// 【上游入口与下游输出】GameHandler.buildRoutes() 调用 register 完成一键挂载；运行期各钩子转发至 L016SecretRoomEngine。
// 【线程模型与不变量】内部引擎引用使用 volatile 保证可见性，默认初始化离线夹具并在绑定数据库后无缝加载只读规则表。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此处抢占既有已注册 opcode 避免 UnifiedOpcodeDispatcher 冲突；变更后跑全量构建与 L016 测试。

package org.jfzr.expansion.l016;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016ChestLootLedger.MemberLootTarget;
import org.jfzr.expansion.l016.L016SecretRoomEngine.EngineResult;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;

/** Single public registration and runtime hook facade for the L016 secret room engine. */
public final class L016ExpansionModule {
  private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
  private static volatile L016SecretRoomEngine ENGINE = L016SecretRoomEngine.createOffline();

  private L016ExpansionModule() {}

  /**
   * Registers the L016 module during {@code GameHandler.buildRoutes()}.
   *
   * <p>Existing C2S opcodes {@code 0xD67A} and {@code 0x2997} remain owned by {@code
   * FeatureCommandRouter} and {@code StageVisitRequests} so no duplicate-owner conflict occurs;
   * runtime events are forwarded via the static hooks on this facade.
   */
  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    Objects.requireNonNull(index, "index");
    REGISTERED.set(true);
  }

  public static boolean isRegistered() {
    return REGISTERED.get();
  }

  public static void bindDatabaseCatalog(Database db) {
    bindDatabaseCatalog(db, null);
  }

  public static void bindDatabaseCatalog(Database db, Path resourceRoot) {
    L016StageEasterEggCatalog catalog = L016StageEasterEggCatalog.load(db, resourceRoot);
    ENGINE = new L016SecretRoomEngine(catalog, new L016SharedRunState(), new L016ChestLootLedger());
  }

  public static L016SecretRoomEngine engine() {
    return ENGINE;
  }

  public static EngineResult onVerifiedPosition(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      float fromX,
      float fromY,
      float fromZ,
      float toX,
      float toY,
      float toZ) {
    return ENGINE.onVerifiedPosition(
        db, session, partySharedRunId, stageId, sectorId, fromX, fromY, fromZ, toX, toY, toZ);
  }

  public static EngineResult onLocationConditionHint(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String actualSectorId,
      String claimedSectorId,
      String claimedEventId) {
    return ENGINE.onLocationConditionHint(
        db, session, partySharedRunId, stageId, actualSectorId, claimedSectorId, claimedEventId);
  }

  public static EngineResult spawnSectorStatues(
      String partySharedRunId, Session session, String stageId, String sectorId) {
    return ENGINE.spawnSectorStatues(partySharedRunId, session, stageId, sectorId);
  }

  public static EngineResult onStatueDestroyed(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int statueSerial) {
    return ENGINE.onStatueDestroyed(db, session, partySharedRunId, stageId, sectorId, statueSerial);
  }

  public static EngineResult onSectorChangeAttempt(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String targetSectorId) {
    return ENGINE.onSectorChangeAttempt(db, session, partySharedRunId, stageId, targetSectorId);
  }

  public static EngineResult onIntrusionRequest(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String requestedId) {
    return ENGINE.onIntrusionRequest(db, session, partySharedRunId, stageId, sectorId, requestedId);
  }

  public static EngineResult onIntrusionNpcKilled(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int npcSerial,
      float x,
      float y,
      float z) {
    return ENGINE.onIntrusionNpcKilled(
        db, session, partySharedRunId, stageId, sectorId, npcSerial, x, y, z);
  }

  public static EngineResult onIntrusionNpcKilled(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int npcSerial,
      float x,
      float y,
      float z,
      List<MemberLootTarget> recipients) {
    return ENGINE.onIntrusionNpcKilled(
        db, session, partySharedRunId, stageId, sectorId, npcSerial, x, y, z, recipients);
  }

  public static EngineResult onChestOpen(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String chestId,
      float playerX,
      float playerY,
      float playerZ) {
    return ENGINE.onChestOpen(
        db, session, partySharedRunId, stageId, sectorId, chestId, playerX, playerY, playerZ);
  }

  public static EngineResult onChestOpen(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String chestId,
      float playerX,
      float playerY,
      float playerZ,
      List<MemberLootTarget> recipients) {
    return ENGINE.onChestOpen(
        db,
        session,
        partySharedRunId,
        stageId,
        sectorId,
        chestId,
        playerX,
        playerY,
        playerZ,
        recipients);
  }

  public static void onRunEnded(String sharedRunId) {
    ENGINE.runState().clearRun(sharedRunId);
  }
}
