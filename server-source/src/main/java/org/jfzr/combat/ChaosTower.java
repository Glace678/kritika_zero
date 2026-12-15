// 【模块职责】管理混沌塔层路线、刷波、服务入口及终层结算衔接。
// 【上游入口与下游输出】GameHandler 创建，StageCombatState 消费路径与刷波；读取塔规则及 Sector、StageInfo。
// 【线程模型与不变量】配置按资源根缓存；层、波及已领取标记由当前副本实例持有。
// 【安全修改指南（供人类与轻量 AI 阅读）】楼层奖励从 RewardId 查 RewardTable，不挪用章节奖励；改后复核实际原生进塔与终层回执。

package org.jfzr.combat;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.w3c.dom.Element;

/** A template is a source of geometry and NPCs, never the role's licensed or rewarded stage. */
public final class ChaosTower {
  public static final String ID = "ChaosTower_Rank";

  public record Source(String stage, String sector) {}

  public record Floor(double attack, double hp, double reduction, String reward) {}

  public record Plan(
      int level,
      List<Source> pool,
      Map<Integer, List<Floor>> floors,
      TowerBuffs buffs,
      Map<String, List<TowerSettlement.Reward>> rewards) {}

  public record Mob(String id, double x, double z, double dx, double dz) {}

  private record Room(
      Source source,
      List<Mob> initial,
      List<List<Mob>> waves,
      List<SdbSectorReader.Gate> gates,
      float[] center) {}

  private static final Map<Path, Plan> catalog = new ConcurrentHashMap<>();
  private final List<Floor> floors;
  private final List<Room> itinerary;
  private final int level;
  private int index, wave;
  private boolean delivered, servicePublished;
  private final TowerBuffs buffs;
  private final Map<String, List<TowerSettlement.Reward>> rewards;
  private final Set<Integer> claimed = new HashSet<>();

  public boolean claim(CombatModifiers combatModifiers, long now) {
    return buffs.claim(
        number(), claimed, combatModifiers, now, java.util.concurrent.ThreadLocalRandom.current());
  }

  private ChaosTower(List<Floor> floors, List<Room> route, int level, Plan plan) {
    this.buffs = plan.buffs;
    this.rewards = plan.rewards;
    this.floors = floors;
    itinerary = List.copyOf(route);
    this.level = level;
  }

  public void prepareSettlement(GameContext ctx, Session clientSession) {
    if (last()) {
      TowerSettlement.prepare(
          ctx, clientSession, rule().reward(), rewards.get(rule().reward()), level);
    }
  }

  public Packet geometry(Session clientSession) {
    float[] pos = center();
    return NativeScalarCodec.encode(
        39432,
        Map.of(
            "SectorId",
            source().sector(),
            "TimeStamp",
            System.currentTimeMillis() & 0xffffffffL,
            "ActorSerial",
            Integer.toUnsignedLong(clientSession.playerSerial()),
            "Position",
            List.of(pos[0], pos[1], pos[2]),
            "StageHashByParallelMaze",
            Integer.toUnsignedLong(ItemHash.of(source().stage()))));
  }

  public int number() {
    return index + 1;
  }

  public boolean last() {
    return index == floors.size() - 1;
  }

  public int level() {
    return level;
  }

  public Floor rule() {
    return floors.get(index);
  }

  public Source source() {
    return itinerary.get(index).source;
  }

  public boolean hasWave() {
    return wave < itinerary.get(index).waves.size();
  }

  public float[] center() {
    return itinerary.get(index).center.clone();
  }

  /**
   * Business start packet keeps the licensed tower hash and projects only configured sector IDs.
   */
  public Packet start(Session clientSession, StartStagePacket.Result result) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("StageHash", Integer.toUnsignedLong(ItemHash.of(ID)));
    fields.put("SectorId", source().sector());
    fields.put("Difficulty", (long) clientSession.dungeonDifficulty());
    fields.put("TimeStamp", System.currentTimeMillis() & 0xffffffffL);
    fields.put("IsRestart", result != null && result.restart() ? 1L : 0L);
    fields.put("SelectedRouteIndex", 0L);
    fields.put("IntrusionType", 0L);
    fields.put("UsingIntrusionItem", 0L);
    fields.put("SpecialType", 0L);
    fields.put("ChangeStageLevel", (long) level);
    fields.put("AffixLevel", 0L);
    fields.put(
        "WeekDay",
        (long)
            (java.time.LocalDate.now(java.time.ZoneOffset.ofHours(8)).getDayOfWeek().getValue()
                % 7));
    fields.put("AddStatusByQuest", List.of());
    fields.put("RandomSectorIds", sectorIds().stream().map(id -> Map.of("Value", id)).toList());
    fields.put("RandomSelectedRoles", List.of());
    fields.put("ParallelMazeStep", 0L);
    return new Packet(36249, StageLifecycleNativeCodec.encode(36249, fields));
  }

  public List<String> sectorIds() {
    return itinerary.stream().map(room -> room.source.sector()).toList();
  }

  /**
   * Shared claiming code looks up a static sector after saving its receipt. The tower has none;
   * handle only this optional scene NPC here, preserving the normal atomic claim and replay.
   */
  public void reserveServiceSlot(Session clientSession) {
    clientSession.lastServiceNpcKey(
        clientSession.characterId()
            + ":"
            + clientSession.dungeonRunId()
            + ":"
            + clientSession.combatSector());
  }

  public void publishService(GameContext ctx, Session clientSession) {
    if (servicePublished || !last() || clientSession.dungeonRunId() == null) {
      return;
    }

    var run =
        new org.jfzr.data.dao.StageSettlementDao(ctx.database())
            .find(clientSession.characterId(), clientSession.dungeonRunId());
    if (run == null || run.chosenIndex() == null || !ID.equals(run.stageId())) {
      return;
    }

    float x = center()[0], z = center()[2];
    try (Connection connection = ctx.database().open();
        PreparedStatement findSector =
            connection.prepareStatement(
                "SELECT COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),t.QuickServiceNpcPosition) FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1")) {
      findSector.setString(1, source().stage());
      findSector.setString(2, source().sector());
      try (ResultSet rows = findSector.executeQuery()) {
        if (rows.next()) {
          var amounts = SdbSectorReader.parseVec(rows.getString(1));
          if (amounts != null && amounts.length == 2) {
            x = (float) amounts[0];
            z = (float) amounts[1];
          }
        }
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read projected service location", sqlFailure);
    }
    String id = ctx.stageInfos().optionalSetting("stage.quick_service_npc");
    if (id == null || id.isBlank()) {
      return;
    }

    NpcClassifier.markQuestNpcs(List.of(id));
    int actor = clientSession.stageRoom().combat().nextWaveSerial();
    clientSession.questNpc(actor, id);
    var npc =
        NpcSpawnCodec.wave(id, "", actor, clientSession.playerSerial(), x, z, 0, 0, 1, 1, 1, 1, 1);
    ctx.sendPacket(clientSession, new Packet(27988, NpcSpawnCodec.encode(npc)));
    servicePublished = true;
  }

  public boolean advance(String gate) {
    if (!delivered
        || last()
        || hasWave()
        || itinerary.get(index).gates.stream()
            .noneMatch(inputGate -> Objects.equals(inputGate.id(), gate))) {
      return false;
    }

    index++;
    wave = 0;
    delivered = false;
    return true;
  }

  public List<Packet> spawn(Session clientSession, boolean nextWave) {
    List<Mob> mobs;
    if (nextWave) {
      if (!delivered || !hasWave()) {
        return List.of();
      }
      mobs = itinerary.get(index).waves.get(wave++);
    } else {
      if (delivered) {
        return List.of();
      }
      delivered = true;
      mobs = itinerary.get(index).initial;
    }
    List<Packet> out = new ArrayList<>();
    int i = 0;
    for (Mob currentMob : mobs) {
      int serial = clientSession.stageRoom().combat().baseSerial(wave * 10000 + i++);
      clientSession.questNpc(serial, currentMob.id);
      var npc =
          NpcSpawnCodec.wave(
              currentMob.id,
              "",
              serial,
              clientSession.playerSerial(),
              (float) currentMob.x,
              (float) currentMob.z,
              (float) currentMob.dx,
              0,
              (float) currentMob.dz,
              1,
              1,
              1,
              1);
      out.add(new Packet(27988, NpcSpawnCodec.encode(npc)));
    }
    return List.copyOf(out);
  }

  public static Plan plan(Path root) {
    return catalog.computeIfAbsent(root.toAbsolutePath().normalize(), ChaosTower::readPlan);
  }

  private static Plan readPlan(Path path) {
    try {
      Element cfg =
          CombatXml.child(
              CombatXml.load(path.resolve("Common/Database/ChaosTowerInfo_CN.xml")),
              "ChaosTowerInfo");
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

      return new Plan(
          level,
          List.copyOf(pool),
          Map.copyOf(routes),
          new TowerBuffs(path, cfg),
          Map.copyOf(rewards));
    } catch (Exception failure) {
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
    if (!Double.isFinite(currentFloor.hp + currentFloor.attack + currentFloor.reduction)
        || currentFloor.hp <= 0
        || currentFloor.attack <= 0
        || currentFloor.reward.isBlank()) {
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

  public static ChaosTower create(Database db, Path root, int difficulty, RandomGenerator rng) {
    var currentPlan = plan(root);
    var fs = currentPlan.floors.get(difficulty);
    if (fs == null) {
      throw new IllegalArgumentException("tower tier");
    }

    List<Room> all = new ArrayList<>();
    var stats =
        new NpcCombatStatsResolver(db, FormulaTables.load(root), currentPlan.level, "NORMAL", true);
    java.util.function.Predicate<String> hittable =
        id ->
            stats
                .get(id)
                .map(inputStats -> inputStats.actor().stats().getOrDefault("Unhitable", 0d) == 0)
                .orElse(false);
    collectRooms(db, currentPlan, hittable, rng, all);
    var through = all.stream().filter(room -> !room.gates.isEmpty()).toList();
    if (through.isEmpty()) {
      throw new IllegalStateException("No usable tower geometry");
    }

    var route = new ArrayList<Room>();
    var bag = new ArrayList<>(through);
    for (int i = 0; i < fs.size() - 1; i++) {
      if (bag.isEmpty()) {
        bag.addAll(through);
      }
      route.add(bag.remove(rng.nextInt(bag.size())));
    }
    route.add(all.get(rng.nextInt(all.size())));
    return new ChaosTower(fs, route, currentPlan.level, currentPlan);
  }

  private static void collectRooms(
      Database db,
      Plan currentPlan,
      java.util.function.Predicate<String> hittable,
      RandomGenerator rng,
      List<Room> all) {
    try (Connection connection = db.open()) {
      for (Source src : currentPlan.pool) {
        Room projected = projectRoom(connection, src, hittable, rng);
        if (projected != null) {
          all.add(projected);
        }
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot project tower", sqlFailure);
    }
  }

  private static Room projectRoom(
      Connection connection,
      Source src,
      java.util.function.Predicate<String> hittable,
      RandomGenerator rng)
      throws SQLException {
    long row = SdbSectorReader.sectorRowId(connection, src.stage, src.sector);
    if (row < 0) {
      return null;
    }

    var initial = new ArrayList<Mob>();
    for (var pop : SdbSectorReader.popInfos(connection, row)) {
      var currentMob = mob(pop.npcId(), pop.position(), pop.direction());
      if (currentMob != null && hittable.test(currentMob.id)) {
        initial.add(currentMob);
      }
    }
    if (initial.isEmpty()) {
      return null;
    }

    var waves = projectWaves(connection, src, hittable, rng);
    var gates = SdbSectorReader.gates(connection, row);
    float[] pos = readStartPosition(connection, row);
    if (pos != null) {
      return new Room(src, List.copyOf(initial), List.copyOf(waves), List.copyOf(gates), pos);
    }
    return null;
  }

  private static List<List<Mob>> projectWaves(
      Connection connection,
      Source src,
      java.util.function.Predicate<String> hittable,
      RandomGenerator rng)
      throws SQLException {
    var waves = new ArrayList<List<Mob>>();
    for (var waveGroup : SdbSectorReader.waveGroups(connection, src.stage, src.sector)) {
      var choices =
          waveGroup.entries().stream()
              .filter(
                  waveEntry ->
                      waveEntry.rate() > 0
                          && mob(waveEntry.npcId(), waveEntry.position(), null) != null
                          && hittable.test(waveEntry.npcId()))
              .toList();
      if (choices.isEmpty()) {
        continue;
      }

      double sum = choices.stream().mapToDouble(SdbSectorReader.WaveEntry::rate).sum();
      for (int j = 0; j < Math.min(64, Math.max(1, waveGroup.repeatCount())); j++) {
        double n = rng.nextDouble(sum);
        var selected = choices.getLast();
        for (var currentWaveEntry : choices) {
          if ((n -= currentWaveEntry.rate()) < 0) {
            selected = currentWaveEntry;
            break;
          }
        }

        waves.add(List.of(mob(selected.npcId(), selected.position(), null)));
      }
    }
    return waves;
  }

  private static float[] readStartPosition(Connection connection, long row) throws SQLException {
    float[] pos = null;
    try (PreparedStatement findSector =
        connection.prepareStatement(
            "SELECT SectorCenterPosition,SectorRebirthPosition FROM Sector WHERE row_id=?")) {
      findSector.setLong(1, row);
      try (var rs = findSector.executeQuery()) {
        if (rs.next()) {
          var center = SdbSectorReader.parseVec(rs.getString(1));
          var start = SdbSectorReader.parseVec(rs.getString(2));
          if (start != null && start.length >= 2) {
            pos =
                new float[] {
                  (float) start[0],
                  center != null && center.length == 3 ? (float) center[1] : 0,
                  (float) start[start.length - 1]
                };
          } else if (center != null && center.length == 3) {
            pos = new float[] {(float) center[0], (float) center[1], (float) center[2]};
          }
        }
      }
    }
    return pos;
  }

  private static Mob mob(String id, String pos, String facing) {
    if (NpcClassifier.kindOf(id) != NpcClassifier.Kind.HOSTILE) {
      return null;
    }

    double[] amounts = SdbSectorReader.parseVec(pos),
        currentAmounts = SdbSectorReader.parseVec(facing);
    if (amounts == null || amounts.length < 2) {
      return null;
    }

    return new Mob(
        id,
        amounts[0],
        amounts[amounts.length - 1],
        currentAmounts != null ? currentAmounts[0] : 0,
        currentAmounts != null ? currentAmounts[currentAmounts.length - 1] : 0);
  }
}
