/*
 * 【模块职责】把完整 Stage 图中的波次池投影成客户端 0x6D54 实体，保留动作、阵营、位置、方向及护送对象标志。
 * 【上游入口与下游输出】GameContext 绑定资源根，StageInfoDao 解析双下标；StageWaveRuntime 按房间状态选池。
 * 【线程模型与不变量】启动时一次发布目录及外观快照；不同数据库保有原快照；不缓存任何房间存活或重放状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段对照 NpcSpawnCodec，运行 tools/zenith_stages_verify.py 全量回读。
 */
package org.jfzr.protocol;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class WaveSpawner {
  private static final Pattern SCALE = Pattern.compile("<Scale type=\"float3\" value=\"\\(([^)]+)\\)\"");
  private static final Pattern LIFE = Pattern.compile(
      "<(?:MaxHp|MaxHP|Hp) type=\"(?:float|int|uint32|int64)\" value=\"([^\"]+)\"");
  private static volatile View current;

  private WaveSpawner() {}

  public static synchronized void bindResourceRoot(String root) {
    Path path = Path.of(root).toAbsolutePath().normalize();
    if (current == null || !path.equals(current.catalog().root())) {
      current = new View(UniversalStageCatalog.load(path));
    }
  }

  public static View view() {
    var selected = current;
    if (selected == null) {
      bindResourceRoot(org.jfzr.config.ServerConfig.load().effectiveResourceRoot());
      selected = current;
    }
    return selected;
  }

  public static List<WaveGroup> groups(String stage, String sector) {
    return view().groups(stage, sector);
  }

  private record Traits(float sx, float sy, float sz, long explicitHp) {}

  private record Identity(String stage, String sector, StageGraph.Key key) {}

  private record LocationKey(String stage, String sector, String event) {}

  public static final class View {
    private final UniversalStageCatalog catalog;
    private final Map<Identity, WaveGroup> waves;
    private final Map<LocationKey, List<WaveNpc>> locations;

    public View(UniversalStageCatalog catalog) {
      this.catalog = catalog;
      var visuals = new HashMap<String, Traits>();
      var compiled = new HashMap<Identity, WaveGroup>();
      var events = new HashMap<LocationKey, List<WaveNpc>>();
      for (var stage : catalog.records()) {
        if (catalog.ambiguousIds().contains(stage.id())) {
          continue;
        }
        for (var sector : stage.sectors().values()) {
          for (var event : sector.locations()) {
            var key = new LocationKey(stage.id(), sector.id(), event.id());
            events.put(key, projectActors(stage, event.actors(), 1.0, visuals));
          }
          for (var trigger : sector.triggers().values()) {
            var id = new Identity(stage.id(), sector.id(), trigger.key());
            compiled.put(id, project(stage, trigger, visuals));
          }
        }
      }
      waves = Map.copyOf(compiled);
      locations = Map.copyOf(events);
    }

    public UniversalStageCatalog catalog() {
      return catalog;
    }

    public List<WaveGroup> groups(String stage, String sector) {
      var definition = catalog.sector(stage, sector);
      if (definition == null) {
        return List.of();
      }
      return definition.triggers().keySet().stream()
          .map(key -> waves.get(new Identity(stage, sector, key))).toList();
    }

    public WaveGroup group(String stage, String sector, int group, int info) {
      var trigger = catalog.trigger(stage, sector, group, info);
      if (trigger == null) {
        return null;
      }
      return waves.get(new Identity(stage, sector, trigger.key()));
    }

    public List<WaveNpc> location(String stage, String sector, String event) {
      return locations.getOrDefault(new LocationKey(stage, sector, event), List.of());
    }

    private WaveGroup project(StageGraph stage, StageGraph.Trigger trigger, Map<String, Traits> visuals) {
      var pools = new ArrayList<List<WaveNpc>>();
      for (var pool : trigger.pools()) {
        pools.add(projectActors(stage, pool.population(), pool.weight(), visuals));
      }
      return new WaveGroup(trigger, pools);
    }

    private List<WaveNpc> projectActors(
        StageGraph stage, List<StageGraph.Population> actors, double weight, Map<String, Traits> visuals) {
      var entries = new ArrayList<WaveNpc>();
      for (var spawn : actors) {
        var traits = visuals.computeIfAbsent(spawn.npc(), id -> readTraits(catalog.root().toString(), id));
        entries.add(new WaveNpc(spawn, stage, weight, traits));
      }
      return List.copyOf(entries);
    }
  }

  /** 仅解析 NpcXmlCatalog 已隔离过的直属标量，不用文本截取关卡或扇区。 */
  public static String npcSeg(String id) {
    return NpcXmlCatalog.segment(view().catalog().root().toString(), id);
  }

  private static Traits readTraits(String root, String npc) {
    String segment = NpcXmlCatalog.segment(root, npc);
    float[] scale = {1f, 1f, 1f};
    long hp = 0L;
    if (segment != null) {
      var transform = SCALE.matcher(segment);
      if (transform.find()) {
        String[] vector = transform.group(1).split(",", -1);
        if (vector.length != 3) {
          throw new IllegalArgumentException("Invalid NPC scale: " + npc);
        }
        for (int index = 0; index < vector.length; index++) {
          scale[index] = Float.parseFloat(vector[index].strip());
          if (!Float.isFinite(scale[index])) {
            throw new IllegalArgumentException("Nonfinite NPC scale: " + npc);
          }
        }
      }
      var life = LIFE.matcher(segment);
      if (life.find()) {
        double value = Double.parseDouble(life.group(1));
        if (value > 0 && value < 0x1p63) {
          hp = (long) value;
        }
      }
    }
    return new Traits(scale[0], scale[1], scale[2], hp);
  }

  public static float[] scaleOf(String id) {
    var traits = readTraits(view().catalog().root().toString(), id);
    return new float[] {traits.sx(), traits.sy(), traits.sz()};
  }

  /** 未声明独立生命值时留零；正式出站按 NpcVitalSync / StageCombatState.bindSpawn 填入房间公式值。 */
  public static long hpOf(String id) {
    return readTraits(view().catalog().root().toString(), id).explicitHp();
  }

  public static byte[] buildCreateNpc(
      String npc, String action, int serial, int owner, float x, float z,
      float dx, float dy, float dz, long hp, float sx, float sy, float sz) {
    return NpcSpawnCodec.encode(
        NpcSpawnCodec.wave(npc, action, serial, owner, x, z, dx, dy, dz, hp, sx, sy, sz));
  }

  public static byte[] buildCreateNpc(WaveNpc npc, int serial, int owner) {
    var base = NpcSpawnCodec.wave(
        npc.npcId, npc.action, serial, owner, npc.x, npc.z, npc.dx, npc.dy,
        npc.dz, npc.hp, npc.sx, npc.sy, npc.sz);
    var flags = base.flags();
    return NpcSpawnCodec.encode(new NpcSpawnCodec.CreateNpc(
        npc.npcId, npc.team, npc.action, npc.location, serial, base.masterSerial(),
        base.requestSerial(), owner, base.hp(), base.mp(), base.maxHp(), base.maxMp(),
        base.randomSeed(), base.level(), base.miscIndex(), base.position(), base.direction(), base.scale(),
        new NpcSpawnCodec.Flags(
            flags.dropItemWhenDie(), flags.giveExpWhenDie(), flags.requestFromClient(),
            flags.requestFromPlayer(), flags.attachEffectWhenCreated(), flags.controllable(),
            npc.stageObject, npc.stageFailObject, flags.uninfluencedByQuest(),
            flags.intrusionNpcDropItem(), flags.createByClient()),
        base.statusBundle(), base.buffs()));
  }

  public static final class WaveGroup {
    public final int triggeredIndex;
    public final int infoIndex;
    public final int repeatCount;
    public final double interval;
    public final String destroyedNpcId;
    public final List<List<WaveNpc>> pools;
    public final StageGraph.Trigger trigger;

    private WaveGroup(StageGraph.Trigger trigger, List<List<WaveNpc>> pools) {
      this.trigger = trigger;
      this.triggeredIndex = trigger.key().group();
      this.infoIndex = trigger.key().info();
      this.repeatCount = trigger.repeats();
      this.interval = trigger.intervalNanos() / 1_000_000_000d;
      this.destroyedNpcId = trigger.condition().destroyed();
      this.pools = List.copyOf(pools);
    }

    public boolean hasWeights() {
      return pools.size() > 1;
    }
  }

  public static final class WaveNpc {
    public final String npcId, action, team, location;
    public final float x, z, dx, dy, dz, sx, sy, sz;
    public final double rate;
    public final long hp;
    public final boolean stageObject, stageFailObject;

    private WaveNpc(StageGraph.Population pop, StageGraph stage, double rate, Traits traits) {
      this(pop.npc(), (float) pop.position().x(), (float) pop.position().z(),
          (float) pop.direction().x(), (float) pop.direction().y(), (float) pop.direction().z(),
          rate, pop.action(), traits.sx(), traits.sy(), traits.sz(), traits.explicitHp(),
          pop.team(), pop.location(), stage.stageObjects().contains(pop.npc()),
          stage.defendedObjects().containsKey(pop.npc()));
    }

    public WaveNpc(
        String id, float x, float z, float dx, float dy, float dz, double rate, String action,
        float sx, float sy, float sz, long hp) {
      this(id, x, z, dx, dy, dz, rate, action, sx, sy, sz, hp, "NPC", "", true, false);
    }

    private WaveNpc(
        String id, float x, float z, float dx, float dy, float dz, double rate, String action,
        float sx, float sy, float sz, long hp, String team, String location,
        boolean stageObject, boolean stageFailObject) {
      this.npcId = id;
      this.x = x;
      this.z = z;
      this.dx = dx;
      this.dy = dy;
      this.dz = dz;
      this.rate = rate;
      this.action = action == null ? "" : action;
      this.sx = sx;
      this.sy = sy;
      this.sz = sz;
      this.hp = hp;
      this.team = team;
      this.location = location;
      this.stageObject = stageObject;
      this.stageFailObject = stageFailObject;
    }
  }
}
