// 【模块职责】提供移动上行（含 0x1E82 全条目严审）与 0xD67A 位置事件前置统一门控门面，消除 GameHandler TOCTOU 倒挂并在屏障扇区执行 Fail-Closed 异常隔离。
// 【上游入口与下游输出】供 GameHandler 与 FeatureCommandRouter 两行接线调用；委托 L016WallclipGatekeeper 执行判定。
// 【线程模型与不变量】默认实例支持原子替换注册表；所有异常在门面边界隔离，绝不向 Netty EventLoop 抛出未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整报文解码或默认实例接线签名后运行 L016WallclipGatekeeperTest 并同步 L016_wiring.md。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified pre-dispatch gate facade for movement uplinks and {@code 0xD67A} location condition
 * triggers. Designed for minimal 2-line registration into {@code GameHandler} and {@code
 * FeatureCommandRouter}.
 */
public final class L016MovementAndLocationGate {
  private static final Logger log = LoggerFactory.getLogger(L016MovementAndLocationGate.class);
  private static final float[] INVALID_COORDS = new float[] {Float.NaN, Float.NaN, Float.NaN};

  private static final AtomicReference<L016MovementAndLocationGate> DEFAULT_GATE =
      new AtomicReference<>(
          fromRegistry(L016StageBarrierLoader.loadConfiguredOrDefault()));

  private final L016WallclipGatekeeper gatekeeper;

  public L016MovementAndLocationGate(L016WallclipGatekeeper gatekeeper) {
    this.gatekeeper = Objects.requireNonNull(gatekeeper, "gatekeeper");
  }

  public static L016MovementAndLocationGate defaultGate() {
    return DEFAULT_GATE.get();
  }

  public static void installDefaultGate(L016MovementAndLocationGate gate) {
    DEFAULT_GATE.set(Objects.requireNonNull(gate, "gate"));
  }

  public static void installDefaultRegistry(L016SecretRoomBarrierRegistry registry) {
    installDefaultGate(fromRegistry(registry));
  }

  public static void installDefaultRegistry(
      L016SecretRoomBarrierRegistry registry,
      L016WallclipGatekeeper.SpawnAnchorResolver spawnResolver) {
    installDefaultGate(fromRegistry(registry, spawnResolver));
  }

  public static L016MovementAndLocationGate fromRegistry(L016SecretRoomBarrierRegistry registry) {
    return new L016MovementAndLocationGate(new L016WallclipGatekeeper(registry));
  }

  public static L016MovementAndLocationGate fromRegistry(
      L016SecretRoomBarrierRegistry registry,
      L016WallclipGatekeeper.SpawnAnchorResolver spawnResolver) {
    return new L016MovementAndLocationGate(new L016WallclipGatekeeper(registry, spawnResolver));
  }

  public L016WallclipGatekeeper gatekeeper() {
    return gatekeeper;
  }

  /**
   * Wiring entry #1 for {@code GameHandler.dispatchTarget} before {@code
   * TownServiceRouter.notePosition}. Returns {@code false} when the movement packet must be
   * short-circuited.
   */
  public static boolean preCheckPacket(Database db, Session session, Packet packet) {
    return DEFAULT_GATE.get().preCheckPacketInternal(db, session, packet, System.currentTimeMillis());
  }

  /**
   * Wiring entry #2 for {@code FeatureCommandRouter.onLocationConditionAchieve} ({@code 0xD67A}).
   * Returns {@code false} when the secret-room location trigger must be blocked.
   */
  public static boolean allowLocationTrigger(Database db, Session session, Packet packet) {
    return DEFAULT_GATE
        .get()
        .allowLocationTriggerInternal(db, session, packet, System.currentTimeMillis());
  }

  public boolean preCheckMovement(Database db, Session session, float[] pos, long nowMs) {
    if (session == null || session.villageEntry()) {
      return true;
    }
    String stageId = null;
    String sectorId = null;
    try {
      stageId = session.currentStage();
      sectorId = resolveSector(session);
      return gatekeeper.evaluateMovement(db, session, stageId, sectorId, pos, nowMs).allowed();
    } catch (RuntimeException failure) {
      log.warn("[l016] preCheckMovement error (fail-closed in barrier sector): {}", failure.getMessage());
      return !isBarrierSectorSafe(stageId, sectorId);
    }
  }

  public boolean allowLocationEvent(
      Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs) {
    if (session == null || session.villageEntry()) {
      return true;
    }
    try {
      float[] effectivePos = pos != null ? pos : session.scenePosition();
      return gatekeeper
          .evaluateLocationEvent(db, session, stageId, sectorId, effectivePos, nowMs)
          .allowed();
    } catch (RuntimeException failure) {
      log.warn("[l016] allowLocationEvent error (fail-closed in barrier sector): {}", failure.getMessage());
      return !isBarrierSectorSafe(stageId, sectorId);
    }
  }

  public void clearSession(Session session) {
    try {
      gatekeeper.clearSession(session);
    } catch (RuntimeException failure) {
      log.warn("[l016] clearSession error: {}", failure.getMessage());
    }
  }

  public void clearRun(String runKey) {
    try {
      gatekeeper.clearRun(runKey);
    } catch (RuntimeException failure) {
      log.warn("[l016] clearRun error: {}", failure.getMessage());
    }
  }

  public void markPrerequisiteUnlocked(String runKey, String prerequisiteKey) {
    try {
      gatekeeper.markPrerequisiteUnlocked(runKey, prerequisiteKey);
    } catch (RuntimeException failure) {
      log.warn("[l016] markPrerequisiteUnlocked error: {}", failure.getMessage());
    }
  }

  public void syncAuthorizedAnchor(
      Session session, String stageId, String sectorId, float[] spawnPos, long nowMs) {
    try {
      gatekeeper.syncAuthorizedAnchor(session, stageId, sectorId, spawnPos, nowMs);
    } catch (RuntimeException failure) {
      log.warn("[l016] syncAuthorizedAnchor error: {}", failure.getMessage());
    }
  }

  public boolean preCheckPacket(Database db, Session session, Packet packet, long nowMs) {
    return preCheckPacketInternal(db, session, packet, nowMs);
  }

  boolean preCheckPacketInternal(Database db, Session session, Packet packet, long nowMs) {
    if (session == null || packet == null || session.villageEntry()) {
      return true;
    }
    String stageId;
    String sectorId;
    try {
      stageId = session.currentStage();
      sectorId = resolveSector(session);
    } catch (RuntimeException failure) {
      log.warn("[l016] preCheckPacket session context error (fail-closed): {}", failure.getMessage());
      return false;
    }
    if (!gatekeeper.registry().hasBarriers(stageId, sectorId)) {
      return true;
    }
    int opcode = packet.opcode();
    if (!VillagePositionStream.isMovementUplink(opcode) && !LootPositionCodec.supports(opcode)) {
      return true;
    }
    try {
      List<float[]> positions = decodeMovementPositions(session, packet);
      if (positions.isEmpty()) {
        log.warn(
            "[l016] preCheckPacket empty/unmatched decode in barrier sector stage={} sector={} op={} (fail-closed)",
            stageId,
            sectorId,
            packet.opcodeHex());
        return false;
      }
      for (float[] pos : positions) {
        if (!preCheckMovement(db, session, pos, nowMs)) {
          return false;
        }
      }
      return true;
    } catch (IllegalArgumentException badWire) {
      preCheckMovement(db, session, INVALID_COORDS, nowMs);
      return false;
    } catch (RuntimeException failure) {
      log.warn(
          "[l016] preCheckPacket error op={} in barrier sector (fail-closed): {}",
          packet.opcodeHex(),
          failure.getMessage());
      return false;
    }
  }

  boolean allowLocationTriggerInternal(Database db, Session session, Packet packet, long nowMs) {
    if (session == null || session.villageEntry()) {
      return true;
    }
    try {
      String stageId = session.currentStage();
      String sectorId = resolveSector(session);
      return allowLocationEvent(db, session, stageId, sectorId, session.scenePosition(), nowMs);
    } catch (RuntimeException failure) {
      log.warn("[l016] allowLocationTrigger error (fail-closed): {}", failure.getMessage());
      return false;
    }
  }

  private boolean isBarrierSectorSafe(String stageId, String sectorId) {
    try {
      return gatekeeper.registry().hasBarriers(stageId, sectorId);
    } catch (RuntimeException ignored) {
      return true;
    }
  }

  private static List<float[]> decodeMovementPositions(Session session, Packet packet) {
    int opcode = packet.opcode();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (VillagePositionStream.isMovementUplink(opcode)) {
      float[] single = decodeVillageMovement(session, opcode, body);
      return single == null ? List.of() : List.of(single);
    }
    List<LootPositionCodec.Position> positions = LootPositionCodec.read(opcode, body);
    if (positions.isEmpty()) {
      return List.of();
    }
    int expectedSerial = session.playerSerial();
    List<float[]> matched = new ArrayList<>(positions.size());
    for (LootPositionCodec.Position entry : positions) {
      if (expectedSerial <= 0 || entry.serial() == expectedSerial) {
        matched.add(entry.vector());
      }
    }
    return matched;
  }

  private static float[] decodeVillageMovement(Session session, int opcode, byte[] body) {
    int expectedSerial = session.playerSerial();
    if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
      var decoded = VillagePositionStream.decodePositionSync(body);
      return matchesSerial(expectedSerial, decoded.serial())
          ? new float[] {decoded.x(), decoded.y(), decoded.z()}
          : null;
    }
    if (opcode == VillagePositionStream.OP_ACTION_SYNC) {
      var decoded = VillagePositionStream.decodeActionSync(body);
      return matchesSerial(expectedSerial, decoded.serial())
          ? new float[] {decoded.x(), decoded.y(), decoded.z()}
          : null;
    }
    var decoded = VillagePositionStream.decodeDirectionSync(body);
    return matchesSerial(expectedSerial, decoded.serial())
        ? new float[] {decoded.x(), decoded.y(), decoded.z()}
        : null;
  }

  private static boolean matchesSerial(int expectedSerial, int actualSerial) {
    return expectedSerial <= 0 || actualSerial == expectedSerial;
  }

  private static String resolveSector(Session session) {
    String combatSector = session.combatSector();
    if (combatSector != null && !combatSector.isBlank()) {
      return combatSector;
    }
    return session.entrySector();
  }
}
