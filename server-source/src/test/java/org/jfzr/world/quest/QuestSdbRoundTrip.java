/*
 * 【模块职责】仅从解析后的结构重建小端记录，证明没有把未知尾部或二进制差异直接透传。
 * 【上游入口与下游输出】QuestSdbRegression 提供只读目录和内存索引；重读任务、演出和支线三库逐行比对，不保存载荷。
 * 【线程模型与不变量】单线程流式验证；不用原记录作回编码模板，填充全从零生成。
 * 【安全修改指南（供人类与轻量 AI 阅读）】布局变动后运行 QuestSdbRegression，检查长度、保留位与错误尾部反例。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class QuestSdbRoundTrip {
  private final ByteArrayOutputStream output = new ByteArrayOutputStream();

  private QuestSdbRoundTrip() {}

  static void compare(Path root, Map<String, QuestSdbRules.Entry> catalog) throws Exception {
    Path file = root.resolve("QuestList.db").toRealPath();
    String url = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    int matched = 0;
    int totalBytes = 0;
    int[] counts = new int[5];
    try (var connection = DriverManager.getConnection(url);
        var query = connection.createStatement();
        var rows = query.executeQuery("SELECT Hash,SerializedBinary FROM QuestList ORDER BY Hash DESC")) {
      while (rows.next()) {
        byte[] bytes = rows.getBytes(2);
        String id = new QuestSdbReader(bytes).identity(rows.getInt(1));
        var entry = catalog.get(id);
        require(entry != null, "missing binary record");
        byte[] rebuilt = new QuestSdbRoundTrip().encode(id, entry);
        require(Arrays.equals(bytes, rebuilt), "re-encoding differed for " + id);
        if (matched == 0) {
          rejectChangedBody(bytes, rows.getInt(1), entry);
        }
        matched++;
        totalBytes += bytes.length;
        counts[0] += entry.body().completion().npcs().size();
        counts[1] += entry.body().completion().stages().size();
        counts[2] += entry.body().drops().size();
        counts[3] += entry.body().spawns().size();
        counts[4] += entry.body().scenes().count();
      }
    }
    require(matched == catalog.size(), "lost quest record");
    require(Arrays.equals(counts, new int[] {315, 66, 62, 89, 187}), "nested quest coverage");
    System.out.printf("questRoundTrip=%d bytes=%d npcs=%d stageGoals=%d drops=%d spawns=%d scenes=%d%n",
        matched, totalBytes, counts[0], counts[1], counts[2], counts[3], counts[4]);
  }

  private static void rejectChangedBody(byte[] bytes, int hash, QuestSdbRules.Entry entry) {
    byte[] nonzero = bytes.clone();
    nonzero[nonzero.length - 1] = 1;
    reject(nonzero, hash);
    reject(Arrays.copyOf(bytes, entry.fields() - 1), hash);
  }

  private static void reject(byte[] bytes, int hash) {
    var reader = new QuestSdbReader(bytes);
    reader.identity(hash);
    try {
      QuestSdbRules.entry(reader);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Invalid quest body accepted");
  }

  private byte[] encode(String id, QuestSdbRules.Entry entry) {
    text(id);
    header(entry.header());
    acceptance(entry.acceptance());
    var body = entry.body();
    completion(body.completion());
    reward(body.acceptance());
    reward(body.submission());
    array(body.drops(), this::drop);
    array(body.spawns(), this::spawn);
    word(0);
    scenes(body.scenes());
    travel(body.travel());
    require(output.size() == entry.fields(), "reconstructed size mismatch");
    return padded();
  }

  // The three verified SDB tables use the next power-of-two buffer, starting at 1 KiB.
  private byte[] padded() {
    int capacity = 1024;
    while (capacity < output.size()) {
      capacity = Math.multiplyExact(capacity, 2);
    }
    zero(capacity - output.size());
    return output.toByteArray();
  }

  static void compareScripts(Path root, Map<String, List<QuestCinematics.Line>> catalog) throws Exception {
    compareExtra(root, QuestSdbReader.Table.CinematicDialogInfo, catalog, QuestSdbRoundTrip::script);
  }

  static void compareMissions(Path root, Map<String, QuestSubMissions.Mission> catalog) throws Exception {
    compareExtra(root, QuestSdbReader.Table.SubMissionInfo, catalog, QuestSdbRoundTrip::mission);
  }

  private static <T> void compareExtra(Path root, QuestSdbReader.Table table, Map<String, T> catalog,
      BiConsumer<QuestSdbRoundTrip, T> encode) throws Exception {
    var file = root.resolve(table.name() + ".db").toRealPath();
    String url = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    String sql = "SELECT Hash,SerializedBinary FROM " + table.name() + " ORDER BY Hash DESC";
    int count = 0;
    int fields = 0;
    int bytes = 0;
    try (var connection = DriverManager.getConnection(url);
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        byte[] data = rows.getBytes(2);
        String id = new QuestSdbReader(data).identity(rows.getInt(1));
        require(catalog.containsKey(id), "Missing source " + id);
        var writer = new QuestSdbRoundTrip();
        writer.text(id);
        encode.accept(writer, catalog.get(id));
        fields += writer.output.size();
        byte[] rebuilt = writer.padded();
        require(Arrays.equals(data, rebuilt), "Encoding mismatch " + table + ":" + id);
        bytes += rebuilt.length;
        count++;
      }
    }
    require(count == catalog.size(), "Missing binary source " + table);
    System.out.printf("auxiliaryTable=%s rows=%d fields=%d padding=%d bytes=%d%n",
        table, count, fields, bytes - fields, bytes);
  }

  private void script(List<QuestCinematics.Line> lines) {
    array(lines, this::dialog);
  }

  private void dialog(QuestCinematics.Line line) {
    text(line.teller());
    word(line.position());
    text(line.text());
    array(line.variants(), this::variant);
    text(line.portrait());
    text(line.sound());
    decimal(line.seconds());
    array(line.removals(), this::word);
    text(line.bubble());
    text(line.animation());
  }

  private void variant(QuestCinematics.Variant value) {
    text(value.classId());
    text(value.text());
    text(value.teller());
    text(value.sound());
    text(value.portrait());
    text(value.bubble());
    text(value.animation());
  }

  private void mission(QuestSubMissions.Mission rule) {
    text(rule.category());
    text(rule.description());
    word(rule.value());
    word(rule.party().minimum());
    word(rule.party().maximum());
    strings(rule.requiredClasses());
    strings(rule.excludedClasses());
    array(rule.npcs(), this::counter);
    array(rule.statuses(), this::counter);
    counter(rule.action());
    text(rule.finalClass());
    strings(rule.lastSkills());
    text(rule.skill().id());
    word(rule.skill().level());
    word(rule.skill().bossHits());
    word(rule.skill().uses());
    array(rule.requiredItems(), this::counter);
    array(rule.limitedItems(), this::counter);
    word(rule.rewardPoints());
  }

  private void counter(QuestSubMissions.Counter pair) {
    text(pair.id());
    word(pair.count());
  }

  private void header(QuestSdbRules.Header value) {
    strings(value.stages());
    text(value.title());
    text(value.subtitle());
    text(value.category());
    text(value.expandedCategory());
    word(value.level());
    text(value.beginDescription());
    text(value.endDescription());
    strings(value.begin());
    strings(value.end());
    strings(value.continuous());
    text(value.acceptNpc());
    text(value.completeNpc());
  }

  private void acceptance(QuestSdbRules.Acceptance value) {
    word(1);
    zero(2);
    text(value.notice());
    word(value.repeatCount());
    zero(2);
    word(127);
    zero(1);
    strings(value.classes());
    decimal(value.minimum());
    decimal(value.maximum());
    zero(4);
    word(-1);
    word(-1);
    text(value.awakening());
    text(value.secondFlag());
    zero(16);
    word(1);
    zero(1);
    strings(value.exclusive());
    flag(value.exclusiveFlag());
    strings(value.preceding());
    strings(value.alternatives());
    text("NONE");
    text("AND");
    text("AND");
  }

  private void completion(QuestSdbBody.Completion value) {
    zero(68);
    word(-1);
    word(-1);
    zero(4);
    word(-1);
    word(-1);
    zero(25);
    strings(value.classes());
    decimal(value.minimum());
    decimal(value.maximum());
    zero(4);
    word(-1);
    word(-1);
    text(value.awakening());
    text(value.secondary());
    zero(12);
    array(value.items(), this::quantity);
    word(1);
    zero(1);
    strings(value.exclusive());
    flag(value.flag());
    strings(value.preceding());
    strings(value.alternatives());
    text(value.difficulty());
    text(value.firstMode());
    text(value.secondMode());
    array(value.npcs(), this::npc);
    zero(16);
    array(value.stages(), this::stage);
    zero(32);
    array(value.buffs(), this::quantity);
    zero(8);
    word(value.powerMinimum());
    word(value.powerMaximum());
    array(value.raids(), this::raid);
    word(-1);
    word(-1);
    zero(25);
    text(value.forceDescription());
  }

  private void stage(QuestSdbBody.StageGoal value) {
    text(value.stage());
    word(1);
    zero(2);
    decimal(value.clockField());
    zero(5);
    array(value.chains(), this::threshold);
    array(value.multikills(), this::threshold);
    zero(4);
    array(value.limits(), this::target);
    zero(12);
    flag(value.clearAll());
    array(value.skills(), this::skill);
    zero(12);
    for (int index = 0; index < 6; index++) {
      word(-1);
    }
  }

  private void reward(QuestSdbBody.RewardDescriptor value) {
    zero(4);
    word(value.numericFieldOne());
    word(value.numericFieldTwo());
    zero(12);
    array(value.items(), this::quantity);
    zero(4);
    array(value.removals(), this::quantity);
    zero(8);
    array(value.licenses(), this::pair);
    zero(4);
    text(value.changeClass());
    flag(value.awakeningFlag());
    zero(4);
    strings(value.basicSlots());
    zero(4);
    text(value.title());
    zero(12);
    text(value.stepStage());
    zero(9);
  }

  private void quantity(QuestSdbBody.Quantity value) {
    text(value.id());
    word(value.amount());
  }

  private void target(QuestSdbBody.Target value) {
    text(value.type());
    text(value.key());
    word(value.count());
  }

  private void npc(QuestSdbBody.NpcGoal value) {
    target(value.target());
    zero(20);
    strings(value.stages());
    zero(4);
  }

  private void raid(QuestSdbBody.RaidGoal value) {
    text(value.region());
    word(value.step());
    word(value.clears());
  }

  private void threshold(QuestSdbBody.Threshold value) {
    word(value.threshold());
    word(value.amount());
  }

  private void skill(QuestSdbBody.SkillGoal value) {
    text(value.type());
    text(value.key());
    array(value.skills(), this::quantity);
  }

  private void drop(QuestSdbBody.Drop value) {
    text(value.type());
    text(value.key());
    text(value.item());
    decimal(value.probability());
    strings(value.stages());
  }

  private void spawn(QuestSdbBody.Spawn value) {
    location(value.location());
    array(value.actors(), this::actor);
    strings(value.removed());
    array(value.props(), this::prop);
  }

  private void location(QuestSdbBody.Location value) {
    text(value.stage());
    text(value.sector());
    text(value.difficulty());
  }

  private void vector(QuestSdbBody.Vector value) {
    decimal(value.first());
    decimal(value.second());
    decimal(value.third());
  }

  private void actor(QuestSdbBody.Actor value) {
    text(value.npc());
    vector(value.position());
    vector(value.direction());
    text(value.team());
  }

  private void prop(QuestSdbBody.Prop value) {
    text(value.npc());
    vector(value.position());
    vector(value.direction());
    vector(value.scale());
  }

  private void pair(QuestSdbBody.Pair value) {
    text(value.key());
    text(value.value());
  }

  private void sector(QuestSdbBody.SectorScene value) {
    location(value.location());
    text(value.script());
  }

  private void scenes(QuestSdbBody.Scenes value) {
    text(value.accept());
    text(value.complete());
    array(value.entered(), this::sector);
    array(value.cleared(), this::sector);
    array(value.killed(), this::pair);
  }

  private void travel(QuestSdbBody.Travel value) {
    zero(8);
    text(value.first());
    text(value.second());
    text(value.epic());
    destination(value.onAccept());
    destination(value.onComplete());
    zero(14);
    flag(value.firstFlag());
    flag(value.secondFlag());
    zero(2);
    movement(value.enter());
    movement(value.exit());
  }

  private void destination(QuestSdbBody.Destination value) {
    text(value.region());
    vector(value.position());
    vector(value.direction());
  }

  private void movement(QuestSdbBody.Movement value) {
    text(value.name());
    flag(value.flag());
    text(value.mode());
  }

  private void strings(List<String> values) {
    array(values, this::text);
  }

  private <T> void array(List<T> list, Consumer<T> write) {
    word(list.size());
    list.forEach(write);
  }

  private void text(String value) {
    word(value.length() + 1);
    output.writeBytes(value.getBytes(StandardCharsets.UTF_16LE));
    zero(2);
  }

  private void zero(int bytes) {
    output.writeBytes(new byte[bytes]);
  }

  private void flag(boolean value) {
    output.write(value ? 1 : 0);
  }

  private void decimal(float value) {
    word(Float.floatToRawIntBits(value));
  }

  private void word(int value) {
    output.write(value);
    output.write(value >>> 8);
    output.write(value >>> 16);
    output.write(value >>> 24);
  }
}
