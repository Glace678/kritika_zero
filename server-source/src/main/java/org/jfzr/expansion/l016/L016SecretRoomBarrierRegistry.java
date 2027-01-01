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
  /** Player collision hull half-extents aligned with {@code ServerPhysicsWorld.HULL}. */
  public static final Vec HULL = new Vec(0.2, 0.35, 0.2);

  public static final String DEFAULT_STAGE_ID = "L016_SecretVault";
  public static final String DEFAULT_SECTOR_ID = "Sector_Secret_01";
  public static final String DEFAULT_PREREQUISITE_KEY = "l016:secret_door_01";

  public static final double DEFAULT_CAP_THICKNESS = 2.0;
  public static final double DEFAULT_CAP_OVERHANG = 1.0;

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
      staticWalls = ensureSixSidedEnclosure(roomVolume, sealedDoors, Objects.requireNonNull(staticWalls, "staticWalls"));
    }

    /**
     * Checks whether {@code point} intersects this secret room volume inflated by {@link #HULL},
     * closing boundary-grazing and Y-axis clipping gaps.
     */
    public boolean containsPoint(Vec point) {
      if (point == null) {
        return false;
      }
      Vec min = roomVolume.min();
      Vec max = roomVolume.max();
      return point.x() >= min.x() - HULL.x()
          && point.x() <= max.x() + HULL.x()
          && point.y() >= min.y() - HULL.y()
          && point.y() <= max.y() + HULL.y()
          && point.z() >= min.z() - HULL.z()
          && point.z() <= max.z() + HULL.z();
    }

    public boolean hasTopAndBottomCaps() {
      return hasCeilingCap(roomVolume, staticWalls) && hasFloorCap(roomVolume, staticWalls);
    }

    private static List<SweptColliderCCD.Box> ensureSixSidedEnclosure(
        SweptColliderCCD.Box volume,
        List<SweptColliderCCD.Box> doors,
        List<SweptColliderCCD.Box> walls) {
      List<SweptColliderCCD.Box> completed = new ArrayList<>(walls.size() + 2);
      int maxId = Math.max(0, volume.id());
      for (SweptColliderCCD.Box door : doors) {
        Objects.requireNonNull(door, "sealedDoor");
        maxId = Math.max(maxId, door.id());
      }
      for (SweptColliderCCD.Box wall : walls) {
        Objects.requireNonNull(wall, "staticWall");
        completed.add(wall);
        maxId = Math.max(maxId, wall.id());
      }
      Vec min = volume.min();
      Vec max = volume.max();
      if (!hasCeilingCap(volume, completed)) {
        maxId++;
        completed.add(
            new SweptColliderCCD.Box(
                maxId,
                new Vec(min.x() - DEFAULT_CAP_OVERHANG, max.y(), min.z() - DEFAULT_CAP_OVERHANG),
                new Vec(
                    max.x() + DEFAULT_CAP_OVERHANG,
                    max.y() + DEFAULT_CAP_THICKNESS,
                    max.z() + DEFAULT_CAP_OVERHANG)));
      }
      if (!hasFloorCap(volume, completed)) {
        maxId++;
        completed.add(
            new SweptColliderCCD.Box(
                maxId,
                new Vec(
                    min.x() - DEFAULT_CAP_OVERHANG,
                    min.y() - DEFAULT_CAP_THICKNESS,
                    min.z() - DEFAULT_CAP_OVERHANG),
                new Vec(max.x() + DEFAULT_CAP_OVERHANG, min.y(), max.z() + DEFAULT_CAP_OVERHANG)));
      }
      return List.copyOf(completed);
    }

    private static boolean hasCeilingCap(
        SweptColliderCCD.Box volume, List<SweptColliderCCD.Box> walls) {
      Vec min = volume.min();
      Vec max = volume.max();
      for (SweptColliderCCD.Box wall : walls) {
        if (coversFootprint(wall, min, max)
            && wall.min().y() <= max.y() + 1e-6
            && wall.max().y() >= max.y()) {
          return true;
        }
      }
      return false;
    }

    private static boolean hasFloorCap(
        SweptColliderCCD.Box volume, List<SweptColliderCCD.Box> walls) {
      Vec min = volume.min();
      Vec max = volume.max();
      for (SweptColliderCCD.Box wall : walls) {
        if (coversFootprint(wall, min, max)
            && wall.max().y() >= min.y() - 1e-6
            && wall.min().y() <= min.y()) {
          return true;
        }
      }
      return false;
    }

    private static boolean coversFootprint(SweptColliderCCD.Box box, Vec min, Vec max) {
      return box.min().x() <= min.x() + 1e-6
          && box.max().x() >= max.x() - 1e-6
          && box.min().z() <= min.z() + 1e-6
          && box.max().z() >= max.z() - 1e-6;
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

  public int sectorCount() {
    return roomsBySector.size();
  }

  public int roomCount() {
    int total = 0;
    for (List<SecretRoomDefinition> list : roomsBySector.values()) {
      total += list.size();
    }
    return total;
  }

  public List<SecretRoomDefinition> allDefinitions() {
    List<SecretRoomDefinition> all = new ArrayList<>();
    for (List<SecretRoomDefinition> list : roomsBySector.values()) {
      all.addAll(list);
    }
    return List.copyOf(all);
  }

  public L016SecretRoomBarrierRegistry merge(L016SecretRoomBarrierRegistry other) {
    if (other == null || other.roomsBySector.isEmpty()) {
      return this;
    }
    if (this.roomsBySector.isEmpty()) {
      return other;
    }
    List<SecretRoomDefinition> combined = new ArrayList<>(this.roomCount() + other.roomCount());
    combined.addAll(this.allDefinitions());
    combined.addAll(other.allDefinitions());
    return new L016SecretRoomBarrierRegistry(combined);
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
