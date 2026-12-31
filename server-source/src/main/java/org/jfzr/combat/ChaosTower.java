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
  public static final int OP_SYNC_CHAOS_TOWER = 0x73D2;
  public static final int SYNC_ENTER = 0;
  public static final int SYNC_BUFF = 1;
  public static final int SYNC_CLEAR = 2;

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
  private final Plan plan;
  private Database db;
  private List<Floor> floors;
  private final List<Room> itinerary;
  private final int level;
  private int difficulty, index, wave;
  private int requestedDifficulty, boundCharacterId, clearSyncedFloor;
  private long lastFloorClearTimeMillis;
  private boolean delivered, servicePublished;
  private final TowerBuffs buffs;
  private final Map<String, List<TowerSettlement.Reward>> rewards;
  private final Set<Integer> claimed = new HashSet<>();

  public boolean claim(CombatModifiers combatModifiers, long now) {
    return buffs.claim(
        number(), claimed, combatModifiers, now, java.util.concurrent.ThreadLocalRandom.current());
  }

  public int difficulty() {
    return difficulty;
  }

  public int claimedBuffCount() {
    return claimed.size();
  }

  public void markFloorCleared(long clearTimeMillis) {
    if (clearTimeMillis > 0L) {
      lastFloorClearTimeMillis = clearTimeMillis;
    }
  }

  public int bindOwnerDifficulty(Session owner) {
    if (owner == null) {
      return difficulty;
    }
    int ownerCharacterId = owner.characterId();
    if (boundCharacterId <= 0
        && ownerCharacterId > 0
        && db != null
        && plan != null
        && !plan.floors().isEmpty()) {
      int resolved = resolveDifficulty(db, plan, ownerCharacterId, requestedDifficulty);
      List<Floor> targetFloors = plan.floors().get(resolved);
      if (targetFloors != null && targetFloors.size() == itinerary.size()) {
        this.floors = targetFloors;
        this.difficulty = resolved;
        this.boundCharacterId = ownerCharacterId;
      }
    }
    if (this.difficulty > 0) {
      owner.dungeonDifficulty(this.difficulty);
    }
    return this.difficulty;
  }

  private int effectiveDifficulty(Session clientSession) {
    if (difficulty > 0) {
      return difficulty;
    }
    return clientSession != null ? clientSession.dungeonDifficulty() : 0;
  }

  private boolean claimClearSync() {
    int floor = number();
    if (clearSyncedFloor == floor) {
      return false;
    }
    clearSyncedFloor = floor;
    return true;
  }

  public Packet syncPacket(Session clientSession, int changeType) {
    int tier = effectiveDifficulty(clientSession);
    long started = clientSession != null ? clientSession.dungeonRunStartedAtMillis() : 0L;
    long playSeconds =
        started > 0L ? Math.max(0L, (System.currentTimeMillis() - started) / 1000L) : 0L;
    int bossHp = changeType == SYNC_CLEAR ? 0 : 100;
    return ChaosTowerPlanFiles.buildSyncPacket(
        changeType, tier, number(), playSeconds, bossHp, claimed.size(), lastFloorClearTimeMillis);
  }

  public Packet syncSnapshot(Session clientSession) {
    return syncSnapshot(clientSession, SYNC_ENTER);
  }

  public Packet syncSnapshot(Session clientSession, int changeType) {
    Packet packet = syncPacket(clientSession, changeType);
    if (changeType == SYNC_CLEAR && !claimClearSync()) {
      return packet;
    }
    ChaosTowerPlanFiles.deliverSyncPacket(clientSession, packet);
    return packet;
  }

  private ChaosTower(List<Floor> floors, List<Room> route, int level, Plan plan) {
    this.plan = plan;
    this.buffs = plan.buffs;
    this.rewards = plan.rewards;
    this.floors = floors;
    itinerary = List.copyOf(route);
    this.level = level;
  }

  public void prepareSettlement(GameContext ctx, Session clientSession) {
    if (last()) {
      TowerSettlement.prepare(
          ctx, clientSession, rule().reward(), rewards.get(rule().reward()), level, difficulty);
      markFloorCleared(System.currentTimeMillis());
      if (claimClearSync()) {
        ctx.sendPacket(clientSession, syncPacket(clientSession, SYNC_CLEAR));
      }
    }
  }

  public Packet geometry(Session clientSession) {
    float[] pos = center();
    syncSnapshot(clientSession, SYNC_ENTER);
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
    fields.put("Difficulty", (long) effectiveDifficulty(clientSession));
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

    float[] point = servicePosition(ctx.database(), source(), center());
    String id = ctx.stageInfos().optionalSetting("stage.quick_service_npc");
    if (id == null || id.isBlank()) {
      return;
    }

    NpcClassifier.markQuestNpcs(ctx.database(), List.of(id));
    int actor = clientSession.stageRoom().combat().nextWaveSerial();
    clientSession.questNpc(actor, id);
    var npc =
        NpcSpawnCodec.wave(id, "", actor, clientSession.playerSerial(), point[0], point[1], 0, 0, 1, 1, 1, 1, 1);
    ctx.sendPacket(clientSession, new Packet(27988, NpcSpawnCodec.encode(npc)));
    servicePublished = true;
  }

  private static float[] servicePosition(Database db, Source room, float[] center) {
    String sql = """
        SELECT COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),t.QuickServiceNpcPosition)
        FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, room.stage());
      query.setString(2, room.sector());
      try (var rows = query.executeQuery()) {
        double[] override = rows.next() ? SdbSectorReader.parseVec(rows.getString(1)) : null;
        if (override != null && override.length == 2) {
          return new float[] {(float) override[0], (float) override[1]};
        }
      }
      return new float[] {center[0], center[2]};
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read projected service location", failure);
    }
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
    return catalog.computeIfAbsent(root.toAbsolutePath().normalize(), ChaosTowerPlanFiles::readPlan);
  }

  public static ChaosTower create(Database db, Path root, int difficulty, RandomGenerator rng) {
    return create(db, root, 0, difficulty, rng);
  }

  public static ChaosTower create(
      Database db, Path root, int characterId, int difficulty, RandomGenerator rng) {
    var currentPlan = plan(root);
    int resolvedDifficulty = resolveDifficulty(db, currentPlan, characterId, difficulty);
    var fs = currentPlan.floors.get(resolvedDifficulty);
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
    ChaosTower tower = new ChaosTower(fs, route, currentPlan.level, currentPlan);
    tower.db = db;
    tower.requestedDifficulty = difficulty;
    tower.boundCharacterId = Math.max(0, characterId);
    tower.difficulty = resolvedDifficulty;
    return tower;
  }

  private static int resolveDifficulty(Database db, Plan plan, int characterId, int requested) {
    if (characterId <= 0 || plan == null || plan.floors().isEmpty()) {
      return requested;
    }
    int persisted = ChaosTowerPlanFiles.loadSelectedDifficulty(db, characterId);
    int maxUnlocked = ChaosTowerPlanFiles.loadMaxUnlockedDifficulty(db, characterId);
    NavigableSet<Integer> tiers = new TreeSet<>(plan.floors().keySet());
    int target = selectTargetDifficulty(requested, persisted, tiers);
    if (maxUnlocked > 0 && target > maxUnlocked) {
      target = maxUnlocked;
    }
    return clampToAvailableTier(target, tiers);
  }

  private static int selectTargetDifficulty(
      int requested, int persisted, NavigableSet<Integer> tiers) {
    if ((requested <= 0 || requested == 1) && persisted > 0) {
      return persisted;
    }
    if (requested > 0) {
      return requested;
    }
    return persisted > 0 ? persisted : tiers.first();
  }

  private static int clampToAvailableTier(int target, NavigableSet<Integer> tiers) {
    if (tiers.contains(target)) {
      return target;
    }
    Integer floor = tiers.floor(target);
    return floor != null ? floor : tiers.first();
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

  private record WeightedMob(Mob mob, double weight) {}

  private static List<List<Mob>> projectWaves(
      Connection connection,
      Source src,
      java.util.function.Predicate<String> hittable,
      RandomGenerator rng)
      throws SQLException {
    var waves = new ArrayList<List<Mob>>();
    for (var group : SdbSectorReader.waveGroups(connection, src.stage, src.sector)) {
      var choices = waveChoices(group.entries(), hittable);
      if (choices.isEmpty()) {
        continue;
      }
      double weight = choices.stream().mapToDouble(WeightedMob::weight).sum();
      if (!Double.isFinite(weight) || weight <= 0) {
        continue;
      }
      int count = Math.clamp(group.repeatCount(), 1, 64);
      for (int wave = 0; wave < count; wave++) {
        waves.add(List.of(drawMob(choices, rng.nextDouble(weight))));
      }
    }
    return waves;
  }

  private static List<WeightedMob> waveChoices(
      List<SdbSectorReader.WaveEntry> entries, java.util.function.Predicate<String> hittable) {
    var result = new ArrayList<WeightedMob>();
    for (var entry : entries) {
      if (!Double.isFinite(entry.rate()) || entry.rate() <= 0) {
        continue;
      }
      Mob mob = mob(entry.npcId(), entry.position(), null);
      if (mob != null && hittable.test(mob.id())) {
        result.add(new WeightedMob(mob, entry.rate()));
      }
    }
    return result;
  }

  private static Mob drawMob(List<WeightedMob> choices, double remaining) {
    for (var choice : choices) {
      remaining -= choice.weight();
      if (remaining < 0) {
        return choice.mob();
      }
    }
    return choices.getLast().mob();
  }

  private static float[] readStartPosition(Connection connection, long row) throws SQLException {
    String sql = "SELECT SectorCenterPosition,SectorRebirthPosition FROM Sector WHERE row_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, row);
      try (var result = query.executeQuery()) {
        return result.next() ? startPosition(result.getString(1), result.getString(2)) : null;
      }
    }
  }

  private static float[] startPosition(String centerText, String rebirthText) {
    var center = SdbSectorReader.parseVec(centerText);
    var start = SdbSectorReader.parseVec(rebirthText);
    boolean hasCenter = center != null && center.length == 3;
    if (start != null && start.length >= 2) {
      float height = hasCenter ? (float) center[1] : 0;
      return new float[] {(float) start[0], height, (float) start[start.length - 1]};
    }
    return hasCenter ? new float[] {(float) center[0], (float) center[1], (float) center[2]} : null;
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
