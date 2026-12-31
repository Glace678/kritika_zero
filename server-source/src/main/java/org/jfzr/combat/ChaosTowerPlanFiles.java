// 【模块职责】从明文配置读取混沌塔层级、候选房间、奖励和增益。
// 【上游入口与下游输出】ChaosTower.plan 在按资源目录缓存前调用，接收不可变 Plan。
// 【线程模型与不变量】不持有玩家、副本或随机源；解析失败不发布半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】逐层比对倍率、奖励与候选池顺序；不改原塔的玩法数值。

package org.jfzr.combat;

import io.netty.buffer.Unpooled;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.ChaosTower.Floor;
import org.jfzr.combat.ChaosTower.Plan;
import org.jfzr.combat.ChaosTower.Source;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import static org.jfzr.combat.ChaosTower.ID;

public final class ChaosTowerPlanFiles {
  private static final Logger log = LoggerFactory.getLogger(ChaosTowerPlanFiles.class);
  private static final Map<Path, NavigableSet<Integer>> DIFFICULTY_CACHE = new ConcurrentHashMap<>();
  private static volatile NavigableSet<Integer> lastLoadedDifficulties =
      Collections.emptyNavigableSet();

  private ChaosTowerPlanFiles() {}

  public static NavigableSet<Integer> validDifficulties() {
    Path root = resolveConfiguredRoot();
    if (root != null) {
      return validDifficulties(root);
    }
    return lastLoadedDifficulties;
  }

  public static NavigableSet<Integer> validDifficulties(Path root) {
    if (root == null) {
      return Collections.emptyNavigableSet();
    }
    Path normalized = root.toAbsolutePath().normalize();
    NavigableSet<Integer> cached = DIFFICULTY_CACHE.get(normalized);
    if (cached != null) {
      return cached;
    }
    Path xmlPath = normalized.resolve("Common/Database/ChaosTowerInfo_CN.xml");
    if (!Files.isRegularFile(xmlPath)) {
      log.warn("[chaos-tower] Missing ChaosTowerInfo_CN.xml at {}; valid difficulties unavailable", xmlPath);
      return Collections.emptyNavigableSet();
    }
    try {
      Plan plan = ChaosTower.plan(normalized);
      NavigableSet<Integer> tiers =
          Collections.unmodifiableNavigableSet(new TreeSet<>(plan.floors().keySet()));
      DIFFICULTY_CACHE.put(normalized, tiers);
      lastLoadedDifficulties = tiers;
      return tiers;
    } catch (RuntimeException failure) {
      log.warn(
          "[chaos-tower] Unable to load ChaosTowerInfo_CN.xml difficulties from {}: {}",
          xmlPath,
          failure.getMessage());
      return Collections.emptyNavigableSet();
    }
  }

  private static Path resolveConfiguredRoot() {
    String prop = System.getProperty("jfzr.resourceRoot");
    if (prop == null || prop.isBlank()) {
      prop = System.getProperty("jfzr.resource.root");
    }
    if (prop != null && !prop.isBlank()) {
      return Path.of(prop);
    }
    try {
      String configured = ServerConfig.load().effectiveResourceRoot();
      return configured == null || configured.isBlank() ? null : Path.of(configured);
    } catch (RuntimeException failure) {
      log.warn("[chaos-tower] Failed to resolve resource root from ServerConfig: {}", failure.getMessage());
      return null;
    }
  }

  static int loadSelectedDifficulty(Database db, int characterId) {
    return loadProgressionLevel(db, characterId, "chaos_tower_difficulty");
  }

  static int loadMaxUnlockedDifficulty(Database db, int characterId) {
    return loadProgressionLevel(db, characterId, "chaos_tower_max_difficulty");
  }

  private static int loadProgressionLevel(Database db, int characterId, String stateKey) {
    if (db == null || characterId <= 0 || stateKey == null || stateKey.isBlank()) {
      return 0;
    }
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ? LIMIT 1";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (SQLException failure) {
      log.warn(
          "[chaos-tower] Could not read persisted {} for character {}: {}",
          stateKey,
          characterId,
          failure.getMessage());
      return 0;
    }
  }

  public static int loadMaxUnlockedDifficulty(Database db, int characterId, int minDifficulty) {
    int floor = Math.max(1, minDifficulty);
    int raw = loadProgressionLevel(db, characterId, "chaos_tower_max_difficulty");
    return raw > 0 ? raw : floor;
  }

  public static int loadMaxUnlockedDifficulty(
      Database db, int characterId, int minDifficulty, int maxDifficulty) {
    if (db == null || characterId <= 0 || minDifficulty > maxDifficulty) {
      return 0;
    }
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = 'chaos_tower_max_difficulty' LIMIT 1";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        int raw = rs.next() ? rs.getInt(1) : minDifficulty;
        return Math.clamp(raw <= 0 ? minDifficulty : raw, minDifficulty, maxDifficulty);
      }
    } catch (SQLException failure) {
      String message = failure.getMessage();
      if (message != null && message.contains("no such table")) {
        return minDifficulty;
      }
      log.warn(
          "[chaos-tower] Could not read chaos_tower_max_difficulty for character {}: {}",
          characterId,
          message);
      return 0;
    }
  }

  public static int resolveAuthorizedDifficulty(
      Database db, Plan plan, int characterId, int requested) {
    if (plan == null || plan.floors().isEmpty()) {
      throw new IllegalArgumentException("empty chaos tower plan");
    }
    if (characterId <= 0) {
      return plan.floors().containsKey(requested) ? requested : -1;
    }
    TreeSet<Integer> tiers = new TreeSet<>(plan.floors().keySet());
    int minDifficulty = tiers.first();
    int maxDifficulty = tiers.last();
    int maxUnlocked =
        Math.clamp(
            loadMaxUnlockedDifficulty(db, characterId, minDifficulty), minDifficulty, maxDifficulty);
    if (requested <= 0 || requested == minDifficulty) {
      return resolveDefaultDifficulty(db, tiers, characterId, minDifficulty, maxUnlocked);
    }
    if (!plan.floors().containsKey(requested) || requested > maxUnlocked) {
      return -1;
    }
    return requested;
  }

  static int clampDifficultyToUnlocked(
      Database db, Plan plan, int characterId, int requested) {
    if (plan == null || plan.floors().isEmpty() || characterId <= 0) {
      return requested;
    }
    TreeSet<Integer> tiers = new TreeSet<>(plan.floors().keySet());
    int minDifficulty = tiers.first();
    int maxDifficulty = tiers.last();
    int maxUnlocked =
        Math.clamp(
            loadMaxUnlockedDifficulty(db, characterId, minDifficulty), minDifficulty, maxDifficulty);
    if (requested <= 0 || requested == minDifficulty) {
      return resolveDefaultDifficulty(db, tiers, characterId, minDifficulty, maxUnlocked);
    }
    Integer clamped = tiers.floor(Math.min(requested, maxUnlocked));
    return clamped != null ? clamped : minDifficulty;
  }

  private static int resolveDefaultDifficulty(
      Database db, TreeSet<Integer> tiers, int characterId, int minDifficulty, int maxUnlocked) {
    int persisted = loadSelectedDifficulty(db, characterId);
    if (persisted <= 0) {
      return minDifficulty;
    }
    int capped = Math.min(persisted, maxUnlocked);
    Integer floor = tiers.floor(capped);
    return floor != null ? floor : minDifficulty;
  }

  static Packet buildSyncPacket(
      int changeType,
      int difficulty,
      int floor,
      long playSeconds,
      int bossHp,
      int claimedBuffCount,
      long lastFloorClearTime) {
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("Season", 1L);
    info.put("BossType", 0L);
    info.put("Difficulty", Integer.toUnsignedLong(Math.max(0, difficulty)));
    info.put("Floor", (long) Math.max(1, floor));
    info.put("PlaySeconds", Math.min((long) Integer.MAX_VALUE, Math.max(0L, playSeconds)));
    info.put("BossHp", (long) Math.clamp(bossHp, 0, Short.MAX_VALUE));
    info.put("Buffs", (long) Math.clamp(claimedBuffCount, 0, Short.MAX_VALUE));
    info.put("LastFloorClearTime", Math.max(0L, lastFloorClearTime));
    info.put("Players", List.of());
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("ChangeType", Integer.toUnsignedLong(Math.max(0, changeType)));
    payload.put("Info", info);
    byte[] encoded = NativeStructuredCodec.encode(ChaosTower.OP_SYNC_CHAOS_TOWER, payload);
    return new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, encoded);
  }

  static void deliverSyncPacket(Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.channel() == null || !clientSession.channel().isActive()) {
      return;
    }
    Runnable send = () -> writeSyncFrame(clientSession, packet);
    if (clientSession.channel().eventLoop().inEventLoop()) {
      send.run();
    } else {
      clientSession.channel().eventLoop().execute(send);
    }
  }

  private static void writeSyncFrame(Session clientSession, Packet packet) {
    if (!clientSession.channel().isActive()) {
      return;
    }
    byte[] body = packet.body();
    if (clientSession.gate() != null && clientSession.gate().intercept(packet.opcode(), body)) {
      return;
    }
    byte[] frame = FrameCodec.packetBuffer(21984, packet.opcode(), body);
    if (clientSession.cryptEnabled()) {
      clientSession.enc().encodeInPlace(frame, 4, frame.length - 4);
    }
    clientSession.countTx(frame.length);
    clientSession.countTxFrame();
    clientSession.channel().writeAndFlush(Unpooled.wrappedBuffer(frame));
  }

  static Plan readPlan(Path path) {
    Path normalized = path.toAbsolutePath().normalize();
    Path xmlPath = normalized.resolve("Common/Database/ChaosTowerInfo_CN.xml");
    try {
      if (!Files.isRegularFile(xmlPath)) {
        log.warn("[chaos-tower] Missing ChaosTowerInfo_CN.xml at {}", xmlPath);
      }
      Element cfg = CombatXml.child(CombatXml.load(xmlPath), "ChaosTowerInfo");
      if (!ID.equals(CombatXml.val(cfg, "StageId"))
          || !Boolean.parseBoolean(CombatXml.val(cfg, "Enable"))) {
        throw new IllegalArgumentException("disabled tower");
      }

      int level = Integer.parseInt(CombatXml.val(cfg, "NpcLevel"));
      var pool = new ArrayList<Source>();
      for (var it : CombatXml.children(CombatXml.child(cfg, "CandidateStageInfos"), "item")) {
        pool.add(new Source(CombatXml.val(it, "key"), CombatXml.val(it, "value")));
      }

      Map<Integer, List<Floor>> routes = readRoutes(cfg);
      Map<String, List<TowerSettlement.Reward>> rewards = readRewards(cfg);
      if (pool.isEmpty()
          || level < 1
          || routes.values().stream()
              .flatMap(Collection::stream)
              .anyMatch(inputFloor -> !rewards.containsKey(inputFloor.reward()))) {
        throw new IllegalArgumentException("Incomplete CN tower reward or geometry data");
      }

      NavigableSet<Integer> tiers =
          Collections.unmodifiableNavigableSet(new TreeSet<>(routes.keySet()));
      DIFFICULTY_CACHE.put(normalized, tiers);
      lastLoadedDifficulties = tiers;
      return new Plan(
          level,
          List.copyOf(pool),
          Map.copyOf(routes),
          new TowerBuffs(path, cfg),
          Map.copyOf(rewards));
    } catch (Exception failure) {
      log.warn(
          "[chaos-tower] Failed to load ChaosTowerInfo_CN.xml at {}: {}",
          xmlPath,
          failure.getMessage());
      throw new IllegalStateException("Invalid ChaosTowerInfo_CN.xml", failure);
    }
  }

  private static Map<Integer, List<Floor>> readRoutes(Element cfg) {
    Map<Integer, List<Floor>> routes = new HashMap<>();
    for (var tier : CombatXml.children(CombatXml.child(cfg, "FloorInfos"), "item")) {
      List<Floor> levels = parseFloors(tier);
      routes.put(Integer.valueOf(CombatXml.val(tier, "key")), List.copyOf(levels));
    }
    return routes;
  }

  private static List<Floor> parseFloors(Element tier) {
    List<Floor> levels = new ArrayList<>();
    for (var it : CombatXml.children(CombatXml.child(tier, "value"), "item")) {
      if (Integer.parseInt(CombatXml.val(it, "key")) != levels.size() + 1) {
        throw new IllegalArgumentException("nonconsecutive floor");
      }

      var currentFloor = parseFloor(CombatXml.child(it, "value"));
      levels.add(currentFloor);
    }
    if (levels.size() != 20) {
      throw new IllegalArgumentException("incomplete tower");
    }
    return levels;
  }

  private static Floor parseFloor(Element element) {
    Map<String, Double> mods = new HashMap<>();
    for (var mod : CombatXml.children(CombatXml.child(element, "NpcStatusBonus"), "item")) {
      mods.put(CombatXml.val(mod, "key"), Double.valueOf(CombatXml.val(mod, "value")));
    }

    var currentFloor =
        new Floor(
            mods.getOrDefault("AttackPower", 1d),
            mods.getOrDefault("MaxHp", 1d),
            mods.getOrDefault("DamageMinusRate", 0d),
            CombatXml.val(element, "RewardId"));
    if (!Double.isFinite(currentFloor.hp())
        || !Double.isFinite(currentFloor.attack())
        || !Double.isFinite(currentFloor.reduction())
        || currentFloor.hp() <= 0
        || currentFloor.attack() <= 0
        || currentFloor.reduction() < 0.0
        || currentFloor.reduction() > 1.0
        || currentFloor.reward().isBlank()) {
      throw new IllegalArgumentException("invalid tower floor");
    }
    return currentFloor;
  }

  private static Map<String, List<TowerSettlement.Reward>> readRewards(Element cfg) {
    Map<String, List<TowerSettlement.Reward>> rewards = new HashMap<>();
    for (var definition : CombatXml.children(CombatXml.child(cfg, "RewardTable"), "item")) {
      var rs = new ArrayList<TowerSettlement.Reward>();
      for (var item : CombatXml.children(CombatXml.child(definition, "value"), "item")) {
        String id = CombatXml.val(item, "key");
        int count = Integer.parseInt(CombatXml.val(item, "value"));
        if (id.isBlank() || count < 1) {
          throw new IllegalArgumentException("Invalid tower reward");
        }

        rs.add(new TowerSettlement.Reward(id, count));
      }
      if (!rs.isEmpty()) {
        rewards.put(CombatXml.val(definition, "key"), List.copyOf(rs));
      }
    }
    return rewards;
  }
}
