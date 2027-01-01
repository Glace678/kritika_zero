// 【模块职责】维护 L016 密室封闭体积、静态围墙与受前置门禁控制的暗门碰撞盒只读注册表。
// 【上游入口与下游输出】L016WallclipGatekeeper 按 (stageId, sectorId) 查询活跃障碍；复用 SweptColliderCCD.Box 与 Vec。
// 【线程模型与不变量】构建后完全不可变、无锁并发可读；默认始终生效，不读取 jfzr.p9.physics 系统开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改碰撞盒定义或包络半尺寸后运行 L016WallclipGatekeeperTest 与 PhysicsAuthorityRegressionTest。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;

/**
 * Immutable spatial registry of L016 secret room enclosures, static walls, and prerequisite-gated
 * sealed doors. Always active regardless of global P9 physics flags.
 */
public final class L016SecretRoomBarrierRegistry {
  /**
   * Player collision hull half-extents unified with {@link
   * L016SecretRoomEngine#DEFAULT_PLAYER_HALF_EXTENT} and {@code ServerPhysicsWorld.HULL}.
   */
  public static final Vec HULL = L016SecretRoomEngine.DEFAULT_PLAYER_HALF_EXTENT;

  public static final String DEFAULT_STAGE_ID = "L016_SecretVault";
  public static final String DEFAULT_SECTOR_ID = "Sector_Secret_01";
  public static final String DEFAULT_PREREQUISITE_KEY = "l016:secret_door_01";

  public record SecretRoomDefinition(
      String roomId,
      String stageId,
      String sectorId,
      String prerequisiteKey,
      SweptColliderCCD.Box roomVolume,
      List<SweptColliderCCD.Box> sealedDoors,
      List<SweptColliderCCD.Box> staticWalls) {

    public SecretRoomDefinition {
      roomId = requireText(roomId, "roomId");
      stageId = requireText(stageId, "stageId");
      sectorId = requireText(sectorId, "sectorId");
      prerequisiteKey = requireText(prerequisiteKey, "prerequisiteKey");
      Objects.requireNonNull(roomVolume, "roomVolume");
      sealedDoors = List.copyOf(Objects.requireNonNull(sealedDoors, "sealedDoors"));
      staticWalls = List.copyOf(Objects.requireNonNull(staticWalls, "staticWalls"));
    }

    public boolean containsPoint(Vec point) {
      if (point == null) {
        return false;
      }
      Vec min = roomVolume.min();
      Vec max = roomVolume.max();
      return point.x() >= min.x()
          && point.x() <= max.x()
          && point.y() >= min.y()
          && point.y() <= max.y()
          && point.z() >= min.z()
          && point.z() <= max.z();
    }
  }

  private record SectorKey(String stageId, String sectorId) {}

  private static final L016SecretRoomBarrierRegistry EMPTY =
      new L016SecretRoomBarrierRegistry(List.of());
  private static final L016SecretRoomBarrierRegistry DEFAULT = buildDefaultRegistry();

  private final Map<SectorKey, List<SecretRoomDefinition>> roomsBySector;

  public L016SecretRoomBarrierRegistry(List<SecretRoomDefinition> definitions) {
    Objects.requireNonNull(definitions, "definitions");
    Map<SectorKey, List<SecretRoomDefinition>> grouped = new HashMap<>();
    for (SecretRoomDefinition def : definitions) {
      Objects.requireNonNull(def, "definition");
      SectorKey key = new SectorKey(def.stageId(), def.sectorId());
      grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(def);
    }
    Map<SectorKey, List<SecretRoomDefinition>> frozen = new HashMap<>(grouped.size());
    for (Map.Entry<SectorKey, List<SecretRoomDefinition>> entry : grouped.entrySet()) {
      frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
    }
    this.roomsBySector = Map.copyOf(frozen);
  }

  public static L016SecretRoomBarrierRegistry empty() {
    return EMPTY;
  }

  public static L016SecretRoomBarrierRegistry of(List<SecretRoomDefinition> definitions) {
    return new L016SecretRoomBarrierRegistry(definitions);
  }

  public static L016SecretRoomBarrierRegistry defaultRegistry() {
    return DEFAULT;
  }

  public List<SecretRoomDefinition> barriersFor(String stageId, String sectorId) {
    if (isBlank(stageId) || isBlank(sectorId)) {
      return List.of();
    }
    List<SecretRoomDefinition> rooms = roomsBySector.get(new SectorKey(stageId, sectorId));
    return rooms == null ? List.of() : rooms;
  }

  public boolean hasBarriers(String stageId, String sectorId) {
    return !barriersFor(stageId, sectorId).isEmpty();
  }

  /**
   * Returns all currently solid barriers for the sector: static enclosure walls are always active,
   * while sealed doors are active only when their {@code prerequisiteKey} is not in {@code
   * unlockedKeys}.
   */
  public List<SweptColliderCCD.Box> activeClosedBarriers(
      String stageId, String sectorId, Set<String> unlockedKeys) {
    List<SecretRoomDefinition> rooms = barriersFor(stageId, sectorId);
    if (rooms.isEmpty()) {
      return List.of();
    }
    List<SweptColliderCCD.Box> barriers = new ArrayList<>();
    for (SecretRoomDefinition room : rooms) {
      barriers.addAll(room.staticWalls());
      boolean unlocked = unlockedKeys != null && unlockedKeys.contains(room.prerequisiteKey());
      if (!unlocked) {
        barriers.addAll(room.sealedDoors());
      }
    }
    return List.copyOf(barriers);
  }

  /**
   * Returns the first locked secret room in the given sector whose volume contains {@code point}.
   */
  public Optional<SecretRoomDefinition> findLockedRoomContaining(
      String stageId, String sectorId, Vec point, Set<String> unlockedKeys) {
    if (point == null) {
      return Optional.empty();
    }
    List<SecretRoomDefinition> rooms = barriersFor(stageId, sectorId);
    for (SecretRoomDefinition room : rooms) {
      boolean unlocked = unlockedKeys != null && unlockedKeys.contains(room.prerequisiteKey());
      if (!unlocked && room.containsPoint(point)) {
        return Optional.of(room);
      }
    }
    return Optional.empty();
  }

  private static L016SecretRoomBarrierRegistry buildDefaultRegistry() {
    SweptColliderCCD.Box roomVolume =
        new SweptColliderCCD.Box(1600, new Vec(100.0, -20.0, -50.0), new Vec(220.0, 40.0, 50.0));
    SweptColliderCCD.Box sealedDoor =
        new SweptColliderCCD.Box(1601, new Vec(99.0, -20.0, -15.0), new Vec(101.0, 40.0, 15.0));
    List<SweptColliderCCD.Box> staticWalls =
        List.of(
            new SweptColliderCCD.Box(
                1602, new Vec(99.0, -20.0, -52.0), new Vec(101.0, 40.0, -15.0)),
            new SweptColliderCCD.Box(
                1603, new Vec(99.0, -20.0, 15.0), new Vec(101.0, 40.0, 52.0)),
            new SweptColliderCCD.Box(
                1604, new Vec(219.0, -20.0, -52.0), new Vec(221.0, 40.0, 52.0)),
            new SweptColliderCCD.Box(
                1605, new Vec(99.0, -20.0, -52.0), new Vec(221.0, 40.0, -50.0)),
            new SweptColliderCCD.Box(
                1606, new Vec(99.0, -20.0, 50.0), new Vec(221.0, 40.0, 52.0)));
    SecretRoomDefinition vault =
        new SecretRoomDefinition(
            "l016_vault_01",
            DEFAULT_STAGE_ID,
            DEFAULT_SECTOR_ID,
            DEFAULT_PREREQUISITE_KEY,
            roomVolume,
            List.of(sealedDoor),
            staticWalls);
    return new L016SecretRoomBarrierRegistry(List.of(vault));
  }

  private static String requireText(String value, String field) {
    if (isBlank(value)) {
      throw new IllegalArgumentException(field + " must not be blank");
    }
    return value;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
