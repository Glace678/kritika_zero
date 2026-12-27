/* 【模块职责】逐一核对原版 NPC 的缩放与生命字段，并从真实 WaveSpawner 出站编码回读波次投影。
 * 【上游入口与下游输出】独立 XML 读者输出 TSV；本类在 JDK 独立进程进行对照，不发送网络包。
 * 【线程模型与不变量】静态原件只读，人工边界用独立临时目录；未知 NPC 单独统计，不冒充已绑定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】直属字段、具名继承、大整数与未知归属须分开验证。
 */

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.WaveSpawner;

public final class NpcSpawnTraitsRegression {
  private record Expected(int x, int y, int z, long hp) {
    void check(float sx, float sy, float sz, long life, String id) {
      require(Float.floatToRawIntBits(sx) == x && Float.floatToRawIntBits(sy) == y
          && Float.floatToRawIntBits(sz) == z && life == hp, "traits differ for " + id);
    }
  }

  private static final Expected UNKNOWN = new Expected(0x3f800000, 0x3f800000, 0x3f800000, 0);

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static void fixture(Path root) throws Exception {
    Path npc = Files.createDirectories(root.resolve("Common/Database/NpcList"));
    String xml = """
        <root>
          <item type="Apple::Sdb::Npc">
            <Id value="Stone"/><Scale type="float3" value="(2, 3, 4)"/>
            <Nested><Hp type="int" value="99"/></Nested><MaxHP type="int64" value="9007199254740993"/>
          </item>
          <item type="Apple::Sdb::NamedNpc"><Id value="StoneAlias"/><BaseNpcId value="Stone"/></item>
          <item type="Apple::Sdb::Npc"><Id value="U32"/><Hp type="uint32" value="4294967295"/></item>
          <item type="Apple::Sdb::Npc"><Id value="Bad"/>
            <Hp type="int" value="41"/><MaxHp type="int" value="73"/></item>
        </root>
        """;
    Files.writeString(npc.resolve("generated.xml"), xml, StandardCharsets.UTF_8);
    WaveSpawner.bindResourceRoot(root.toString());
    for (String id : List.of("Stone", "StoneAlias")) {
      float[] axes = WaveSpawner.scaleOf(id);
      require(axes[0] == 2 && axes[1] == 3 && axes[2] == 4, "wrong owner");
      require(WaveSpawner.hpOf(id) == 9_007_199_254_740_993L, "int64 life was rounded");
      axes[0] = -20;
      require(WaveSpawner.scaleOf(id)[0] == 2, "mutable public scale array entered snapshot");
    }
    require(WaveSpawner.hpOf("U32") == 4_294_967_295L && WaveSpawner.hpOf("absent") == 0, "life markers");
    try {
      WaveSpawner.hpOf("Bad");
      throw new AssertionError("contradictory explicit life must not be selected by map order");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("Conflicting"), "unrelated parse failure");
    }
    System.out.println("NPC_FIXTURE_OK");
  }

  private static void retryAfterBrokenStage(Path root) throws Exception {
    Path directory = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Path stage = directory.resolve("owned-boundary.xml");
    Files.writeString(stage, "<invalid", StandardCharsets.UTF_8);
    try {
      WaveSpawner.prepareResourceRoot(root.toString());
      throw new AssertionError("invalid stage should prevent startup");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().contains("Could not compile stage catalog"), "unexpected preload failure");
    }

    // The rejected stage must not retain the earlier warmed NPC generation for the next attempt.
    Path npc = root.resolve("Common/Database/NpcList/retry.xml");
    var before = Files.getLastModifiedTime(npc);
    String original = Files.readString(npc);
    String revised = original.replace("value=\"41\"", "value=\"59\"");
    require(!original.equals(revised) && original.length() == revised.length(), "wrong private source");
    Files.writeString(npc, revised);
    Files.setLastModifiedTime(npc, before);
    Files.delete(stage);
    Files.delete(directory);
    WaveSpawner.bindResourceRoot(root.toString());
    require(WaveSpawner.hpOf("WarmMarker") == 59, "rejected view leaked its old NPC snapshot");
    System.out.println("NPC_STAGE_FAILURE_RETRY_OK");
  }

  private static Map<String, Expected> read(Path oracle) throws Exception {
    var values = new HashMap<String, Expected>();
    for (var line : Files.readAllLines(oracle, StandardCharsets.UTF_8)) {
      var fields = line.split("\t", -1);
      require(fields.length == 5 && !fields[0].isEmpty(), "invalid independent row");
      var expected = new Expected(Integer.parseUnsignedInt(fields[1], 16), Integer.parseUnsignedInt(fields[2], 16),
          Integer.parseUnsignedInt(fields[3], 16), Long.parseLong(fields[4]));
      require(values.put(fields[0], expected) == null, "duplicate independent id");
    }
    require(!values.isEmpty(), "empty NPC oracle");
    return values;
  }

  private static boolean verifyWave(WaveSpawner.WaveNpc npc, Map<String, Expected> values, int serial) {
    var reply = NpcSpawnCodec.decodeCreateNpc(WaveSpawner.buildCreateNpc(npc, serial, 1)).value();
    require(reply.npcId().equals(npc.npcId), "wave NPC identity changed");
    var spec = values.getOrDefault(npc.npcId, UNKNOWN);
    var scale = reply.scale();
    spec.check(scale.x(), scale.y(), scale.z(), reply.hp(), npc.npcId);
    require(reply.maxHp() == reply.hp(), "wave advertised two different life values");
    return values.containsKey(npc.npcId);
  }

  private static void corpus(Path root, Path oracle) throws Exception {
    var values = read(oracle);
    WaveSpawner.bindResourceRoot(root.toString());
    var view = WaveSpawner.view();
    for (var row : values.entrySet()) {
      float[] a = WaveSpawner.scaleOf(row.getKey());
      row.getValue().check(a[0], a[1], a[2], WaveSpawner.hpOf(row.getKey()), row.getKey());
    }
    int[] counts = new int[3];
    for (var stage : view.catalog().records()) {
      if (view.catalog().ambiguousIds().contains(stage.id())) {
        counts[0]++;
        continue;
      }
      for (var sector : stage.sectors().values()) {
        for (var wave : view.groups(stage.id(), sector.id())) {
          verifyPools(wave, values, counts);
        }
      }
    }
    System.out.printf("NPC_CORPUS %d %d %d %d %d %d%n", ProcessHandle.current().pid(), values.size(),
        view.catalog().sources().size(), counts[0], counts[1], counts[2]);
  }

  private static void verifyPools(WaveSpawner.WaveGroup wave, Map<String, Expected> values, int[] counts) {
    for (var pool : wave.pools) {
      for (var npc : pool) {
        boolean known = verifyWave(npc, values, counts[1] + 1);
        counts[1]++;
        if (!known) {
          counts[2]++;
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 4 && "--read-hp".equals(args[0])) {
      WaveSpawner.bindResourceRoot(Path.of(args[1]).toString());
      long value = WaveSpawner.hpOf(args[2]);
      require(value == Long.parseLong(args[3]), "projection disagrees with source life");
      System.out.println("NPC_CURRENT_HP " + value);
      return;
    }
    if (args.length == 2 && "--failed-stage-retry".equals(args[0])) {
      retryAfterBrokenStage(Path.of(args[1]));
      return;
    }
    if (args.length == 2 && "--fixture".equals(args[0])) {
      fixture(Path.of(args[1]));
      return;
    }
    require(args.length == 2, "expected private Resource root and independent TSV");
    corpus(Path.of(args[0]), Path.of(args[1]));
  }
}
