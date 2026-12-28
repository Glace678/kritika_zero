// 【模块职责】核对两种天使宠物的原版动作、投射物演员和地面领域三段静态接线。
// 【上游入口与下游输出】ServerEntry 的只读检查入口读取静态 SDB，输出不可变时间线，不启动房间或颁发增益。
// 【线程模型与不变量】逐行绑定主键、演员和版本摘要；未命名字段不猜用法，原始 Radius 不换算成米。
// 【安全修改指南】新版要先核对动作、作用对象和时钟；静态结果不替代原生输入、房间扣血或缺失的国服掉落源。
package org.jfzr.combat;

import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.ItemHash;

public final class PetFloorActions {
  private static final String ACTOR = "Projectile_Pet";
  private static final Set<String> CLOCK = Set.of("ActionPlayTime", "StartTime", "EndTime");
  private static final Set<String> FLOOR_KEYS = Set.of("ActionPlayTime", "BuffId", "Center", "Duration",
      "EffectDir", "EffectPos", "EffectScale", "EndTime", "OnTerrainHeight", "Radius", "Relative", "StartTime");

  // Version pins protect fields outside the verified slices, not substitutes for decoding those slices.
  private static final List<Signature> SUPPORTED = List.of(
      new Signature("Pet_Skill_BabyAngel_01",
          "84228d774927165a03b0fbcc1cb1d337654de14b1047e3d21afff7a29e641300",
          "895eeff7b3759f2afdc59e94b43e97a20a688d08efe9a8ec0aaba5679de862da",
          "ebb620a051013d691025285437ff67908bb51ff4c34ede1252b29f66d5506d22"),
      new Signature("Pet_Skill_GuardianAngel_01",
          "dca8277eee9d8b49e7b284a1262f4e758aff3ba3f0b6e619ecceae15ca354ee2",
          "6c21903364503dc9e79248738451b3b9ebe70c4f6b84bb5c64388a78a5bb7dca",
          "d4ae63fba848aa8fbed7d94fd4a59afadca818f71f561d43e0ec25224f5f67ba"));

  public record Floor(String id, float radiusNative, float durationSeconds,
      float startRaw, float endRaw, boolean onTerrain, boolean relative, String buffId, int buffLevel) {}

  public record Timeline(String actionId, String projectileId, String projectileActor,
      float castSeconds, float launchSeconds, float projectileActionSeconds, List<Floor> floors) {
    public Timeline {
      floors = List.copyOf(floors);
    }
  }

  private record Signature(String action, String commonSha, String actorSha, String projectileSha) {}

  private record ActionState(String name, float start, float end, float play, Map<String, String> values) {}

  private PetFloorActions() {}

  public static List<Timeline> load(Path folder) throws Exception {
    var result = new ArrayList<Timeline>();
    for (var signature : SUPPORTED) {
      result.add(timeline(folder.toAbsolutePath().normalize(), signature));
    }
    return List.copyOf(result);
  }

  public static void inspect(Path folder, PrintStream output) throws Exception {
    var entries = load(folder);
    output.println("pet_floor_chains=" + entries.size());
    for (var entry : entries) {
      output.println("action=" + entry.actionId() + " projectile=" + entry.projectileId()
          + " actor=" + entry.projectileActor() + " cast_seconds=" + entry.castSeconds()
          + " launch_seconds=" + entry.launchSeconds()
          + " projectile_action_seconds=" + entry.projectileActionSeconds());
      for (var floor : entry.floors()) {
        output.println("floor=" + floor.id() + " radius_native=" + floor.radiusNative()
            + " duration_seconds=" + floor.durationSeconds() + " start_raw=" + floor.startRaw()
            + " end_raw=" + floor.endRaw() + " on_terrain=" + floor.onTerrain()
            + " relative=" + floor.relative() + " buff=" + floor.buffId() + " level=" + floor.buffLevel());
      }
    }
  }

  private static Timeline timeline(Path folder, Signature signature) throws Exception {
    String name = signature.action();
    var common = BlessingSdb.read(folder, "ActionList", "COMMON" + name, "COMMON");
    checkSha(common, signature.commonSha());
    var first = action(common, name, "PASSIVE", "SetPositionForPetSkill", 2);
    var launch = launch(first, name);
    var projectile = BlessingSdb.read(folder, "ProjectileList", name);
    checkSha(projectile, signature.projectileSha());
    require(NativeEffectReader.wide(projectile).equals(name) && NativeEffectReader.wide(projectile).equals("ATTACK"));
    BlessingSdb.unique(projectile, BlessingSdb.words(ACTOR, name));
    var actor = BlessingSdb.read(folder, "ActionList", ACTOR + name, ACTOR);
    checkSha(actor, signature.actorSha());
    var states = action(actor, name, "ALL", "DoBuffFloor", 3);
    var buff = floor(folder, states.get(0), name + "_Buff");
    var heal = floor(folder, states.get(1), name + "_Heal");
    var destroy = states.get(2);
    require(destroy.name().equals("Destroy") && destroy.values().keySet().equals(CLOCK));
    require(destroy.start() == -1 && destroy.end() == -1);
    require(buff.durationSeconds() == destroy.play() && heal.durationSeconds() == destroy.play());
    return new Timeline(name, launch.values().get("ProjectileId"), ACTOR, launch.play(), launch.start(),
        destroy.play(), List.of(buff, heal));
  }

  private static void checkSha(ByteBuffer data, String expected) throws Exception {
    var hash = MessageDigest.getInstance("SHA-256");
    hash.update(data.asReadOnlyBuffer());
    require(HexFormat.of().formatHex(hash.digest()).equals(expected));
  }

  private static List<ActionState> action(ByteBuffer data, String name, String type, String first, int count) {
    require(NativeEffectReader.wide(data).equals(name) && NativeEffectReader.wide(data).equals(type));
    require(NativeEffectReader.wide(data).equals("NONE"));
    var raw = first.getBytes(StandardCharsets.US_ASCII);
    var prefix = ByteBuffer.allocate(raw.length + 9).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putInt(count).putInt(raw.length + 1).put(raw).put((byte) 0);
    int boundary = BlessingSdb.unique(data, prefix) - prefix.position();
    // Decode contiguously from the count, not by searching independently for each ground ID.
    data.position(boundary + Integer.BYTES);
    var result = new ArrayList<ActionState>(count);
    for (int index = 0; index < count; index++) {
      result.add(state(data));
    }
    return List.copyOf(result);
  }

  private static ActionState state(ByteBuffer data) {
    String name = narrow(data);
    float start = data.getFloat();
    float end = data.getFloat();
    require(Float.isFinite(start) && Float.isFinite(end) && data.get() == 1);
    int count = data.getInt();
    require(count > 0 && count <= 32);
    var fields = new java.util.HashMap<String, String>();
    for (int index = 0; index < count; index++) {
      String key = narrow(data);
      require(!key.isBlank() && fields.putIfAbsent(key, narrow(data)) == null);
    }
    require(start == number(fields, "StartTime") && end == number(fields, "EndTime"));
    return new ActionState(name, start, end, positive(fields, "ActionPlayTime", 60), Map.copyOf(fields));
  }

  private static String narrow(ByteBuffer data) {
    int count = data.getInt();
    require(count > 0 && count <= 1024 && count <= data.remaining());
    var text = new StringBuilder(count - 1);
    for (int index = 1; index < count; index++) {
      byte letter = data.get();
      require(letter >= 32 && letter < 127);
      text.append((char) letter);
    }
    require(data.get() == 0);
    return text.toString();
  }

  private static ActionState launch(List<ActionState> states, String projectile) {
    var position = states.getFirst();
    var shot = states.getLast();
    require(position.name().equals("SetPositionForPetSkill") && shot.name().equals("CreateProjectileForPetSkill"));
    require(position.values().keySet().equals(Set.of("ActionPlayTime", "StartTime", "EndTime", "Offset")));
    require(shot.values().keySet().equals(Set.of("ActionPlayTime", "StartTime", "EndTime", "ProjectileId")));
    require("(0, 0, 1)".equals(position.values().get("Offset")));
    require(position.start() == -1 && position.end() == -1 && shot.start() >= 0
        && shot.end() == -1 && shot.start() <= shot.play() && position.play() == shot.play());
    require(projectile.equals(shot.values().get("ProjectileId")));
    return shot;
  }

  private static Floor floor(Path folder, ActionState state, String id) throws Exception {
    var values = state.values();
    require(state.name().equals("DoBuffFloor") && values.keySet().equals(FLOOR_KEYS));
    require(id.equals(values.get("BuffId")) && "(0, 0)".equals(values.get("Center")));
    require(state.start() == -1 && state.end() == -1);
    require("true".equals(values.get("OnTerrainHeight")) && "false".equals(values.get("Relative")));
    float duration = positive(values, "Duration", 60);
    float radius = positive(values, "Radius", 100);
    require(state.play() == duration);
    var payload = BlessingSdb.read(folder, "BuffFloorInfo", id);
    var definition = NativeFloor.decode(payload, ItemHash.of(id));
    var scope = new NativeFloor.Scope("ALL", "PLAYER", "", "", false);
    var grant = new NativeFloor.Grant(id, 1);
    var target = new NativeFloor.Target(scope, List.of(grant), List.of(), List.of(), List.of(grant));
    require(definition.id().equals(id) && definition.targets().equals(List.of(target)));
    return new Floor(id, radius, duration, state.start(), state.end(), true, false, grant.id(), grant.level());
  }

  private static float number(Map<String, String> fields, String key) {
    String source = fields.get(key);
    require(source != null && source.matches("-?[0-9]{1,10}([.][0-9]{1,10})?"));
    float value = Float.parseFloat(source);
    require(Float.isFinite(value));
    return value;
  }

  private static float positive(Map<String, String> fields, String key, float max) {
    float value = number(fields, key);
    require(value > 0 && value <= max);
    return value;
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Unverified native pet floor chain");
    }
  }
}
