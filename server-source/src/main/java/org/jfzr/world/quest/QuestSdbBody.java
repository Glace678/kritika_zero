/*
 * 【模块职责】逐字段读取 QuestList 的完成条件、静态奖项描述、掉落、角色生成、演出和转场记录。
 * 【上游入口与下游输出】QuestSdbRules 传入已校验 ID/接取条件的游标；返回只读描述，不产生角色事件。
 * 【线程模型与不变量】离线顺序读取；保留未知数值为原始字段，保留区必须逐字验证，不能推定经济语义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改布局后运行 QuestSdbRegression，对全部行独立回编码并检查末尾填充。
 */
package org.jfzr.world.quest;

import java.util.List;

public record QuestSdbBody(
    Completion completion, RewardDescriptor acceptance, RewardDescriptor submission,
    List<Drop> drops, List<Spawn> spawns, Scenes scenes, Travel travel) {

  public record Quantity(String id, int amount) {}

  public record Pair(String key, String value) {}

  public record Threshold(int threshold, int amount) {}

  public record Target(String type, String key, int count) {}

  public record NpcGoal(Target target, List<String> stages) {}

  public record SkillGoal(String type, String key, List<Quantity> skills) {}

  public record StageGoal(String stage, float clockField, List<Threshold> chains,
      List<Threshold> multikills, List<Target> limits, boolean clearAll, List<SkillGoal> skills) {}

  public record RaidGoal(String region, int step, int clears) {}

  public record Completion(
      List<String> classes, float minimum, float maximum, String awakening, String secondary,
      List<Quantity> items, List<String> exclusive, boolean flag, List<String> preceding,
      List<String> alternatives, String difficulty, String firstMode, String secondMode,
      List<NpcGoal> npcs, List<StageGoal> stages, List<Quantity> buffs, int powerMinimum,
      int powerMaximum, List<RaidGoal> raids, String forceDescription) {}

  public record RewardDescriptor(int numericFieldOne, int numericFieldTwo, List<Quantity> items,
      List<Quantity> removals, List<Pair> licenses, String changeClass, boolean awakeningFlag,
      List<String> basicSlots, String title, String stepStage) {}

  public record Drop(String type, String key, String item, float probability, List<String> stages) {}

  public record Location(String stage, String sector, String difficulty) {}

  public record Vector(float first, float second, float third) {}

  public record Actor(String npc, Vector position, Vector direction, String team) {}

  public record Prop(String npc, Vector position, Vector direction, Vector scale) {}

  public record Spawn(Location location, List<Actor> actors, List<String> removed, List<Prop> props) {}

  public record SectorScene(Location location, String script) {}

  public record Scenes(String accept, String complete, List<SectorScene> entered,
      List<SectorScene> cleared, List<Pair> killed) {
    public int count() {
      int total = entered.size() + cleared.size() + killed.size();
      if (!accept.isEmpty()) {
        total++;
      }
      if (!complete.isEmpty()) {
        total++;
      }
      return total;
    }
  }

  public record Destination(String region, Vector position, Vector direction) {}

  public record Movement(String name, boolean flag, String mode) {}

  public record Travel(String first, String second, String epic, Destination onAccept,
      Destination onComplete, boolean firstFlag, boolean secondFlag, Movement enter, Movement exit) {}

  static QuestSdbBody read(QuestSdbReader reader) {
    var completion = completion(reader);
    var acceptance = reward(reader);
    var submission = reward(reader);
    var drops = reader.array(() -> new Drop(reader.text(), reader.text(), reader.text(),
        reader.decimal(), reader.array(reader::text)));
    var spawns = reader.array(() -> spawn(reader));
    reader.expect(0);
    var scenes = new Scenes(reader.text(), reader.text(), reader.array(() -> scene(reader)),
        reader.array(() -> scene(reader)), reader.array(() -> new Pair(reader.text(), reader.text())));
    return new QuestSdbBody(completion, acceptance, submission, drops, spawns, scenes, travel(reader));
  }

  private static Completion completion(QuestSdbReader reader) {
    // The two conditions have the same fixed extension slots. Non-default bytes require a new layout.
    reader.zeroes(68);
    reader.expect(-1);
    reader.expect(-1);
    reader.expect(0);
    reader.expect(-1);
    reader.expect(-1);
    reader.zeroes(25);
    var classes = reader.array(reader::text);
    float minimum = reader.decimal();
    float maximum = reader.decimal();
    reader.expect(0);
    reader.expect(-1);
    reader.expect(-1);
    String awakening = reader.text();
    String secondary = reader.text();
    reader.zeroes(12);
    var items = reader.array(() -> quantity(reader));
    reader.expect(1);
    reader.zeroes(1);
    var exclusive = reader.array(reader::text);
    boolean flag = reader.flag();
    var preceding = reader.array(reader::text);
    var alternatives = reader.array(reader::text);
    String difficulty = reader.text();
    String firstMode = reader.text();
    String secondMode = reader.text();
    var npcs = reader.array(() -> npc(reader));
    reader.zeroes(16);
    var stages = reader.array(() -> stage(reader));
    reader.zeroes(32);
    var buffs = reader.array(() -> quantity(reader));
    reader.zeroes(8);
    int powerMinimum = reader.integer();
    int powerMaximum = reader.integer();
    var raids = reader.array(() -> new RaidGoal(reader.text(), reader.integer(), reader.integer()));
    reader.expect(-1);
    reader.expect(-1);
    reader.zeroes(25);
    return new Completion(classes, minimum, maximum, awakening, secondary, items, exclusive, flag,
        preceding, alternatives, difficulty, firstMode, secondMode, npcs, stages, buffs, powerMinimum,
        powerMaximum, raids, reader.text());
  }

  private static Quantity quantity(QuestSdbReader reader) {
    return new Quantity(reader.text(), reader.integer());
  }

  private static Target target(QuestSdbReader reader) {
    return new Target(reader.text(), reader.text(), reader.integer());
  }

  private static NpcGoal npc(QuestSdbReader reader) {
    var target = target(reader);
    reader.zeroes(20);
    var stages = reader.array(reader::text);
    reader.expect(0);
    return new NpcGoal(target, stages);
  }

  private static StageGoal stage(QuestSdbReader reader) {
    String stage = reader.text();
    reader.expect(1);
    reader.zeroes(2);
    float clockField = reader.decimal();
    reader.zeroes(5);
    var chains = reader.array(() -> new Threshold(reader.integer(), reader.integer()));
    var multikills = reader.array(() -> new Threshold(reader.integer(), reader.integer()));
    reader.expect(0);
    var limits = reader.array(() -> target(reader));
    reader.zeroes(12);
    boolean clear = reader.flag();
    var skills = reader.array(() -> new SkillGoal(reader.text(), reader.text(),
        reader.array(() -> quantity(reader))));
    reader.zeroes(12);
    for (int slot = 0; slot < 6; slot++) {
      reader.expect(-1);
    }
    return new StageGoal(stage, clockField, chains, multikills, limits, clear, skills);
  }

  private static RewardDescriptor reward(QuestSdbReader reader) {
    reader.expect(0);
    int first = reader.integer();
    int second = reader.integer();
    reader.zeroes(12);
    var items = reader.array(() -> quantity(reader));
    reader.expect(0);
    var removals = reader.array(() -> quantity(reader));
    reader.zeroes(8);
    var licenses = reader.array(() -> new Pair(reader.text(), reader.text()));
    reader.expect(0);
    String change = reader.text();
    boolean awakening = reader.flag();
    reader.expect(0);
    var slots = reader.array(reader::text);
    reader.expect(0);
    String title = reader.text();
    reader.zeroes(12);
    String step = reader.text();
    reader.zeroes(9);
    return new RewardDescriptor(first, second, items, removals, licenses, change, awakening, slots, title, step);
  }

  private static Vector vector(QuestSdbReader reader) {
    return new Vector(reader.decimal(), reader.decimal(), reader.decimal());
  }

  private static Location location(QuestSdbReader reader) {
    return new Location(reader.text(), reader.text(), reader.text());
  }

  private static Spawn spawn(QuestSdbReader reader) {
    var place = location(reader);
    var actors = reader.array(() -> new Actor(reader.text(), vector(reader), vector(reader), reader.text()));
    var removed = reader.array(reader::text);
    var props = reader.array(() -> new Prop(reader.text(), vector(reader), vector(reader), vector(reader)));
    return new Spawn(place, actors, removed, props);
  }

  private static SectorScene scene(QuestSdbReader reader) {
    return new SectorScene(location(reader), reader.text());
  }

  private static Destination destination(QuestSdbReader reader) {
    return new Destination(reader.text(), vector(reader), vector(reader));
  }

  private static Movement movement(QuestSdbReader reader) {
    return new Movement(reader.text(), reader.flag(), reader.text());
  }

  private static Travel travel(QuestSdbReader reader) {
    reader.zeroes(8);
    String first = reader.text();
    String second = reader.text();
    String epic = reader.text();
    var onAccept = destination(reader);
    var onComplete = destination(reader);
    reader.zeroes(14);
    boolean firstFlag = reader.flag();
    boolean secondFlag = reader.flag();
    reader.zeroes(2);
    return new Travel(first, second, epic, onAccept, onComplete,
        firstFlag, secondFlag, movement(reader), movement(reader));
  }
}
