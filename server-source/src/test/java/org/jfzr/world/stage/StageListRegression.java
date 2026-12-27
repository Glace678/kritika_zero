/* 【模块职责】逐个核对原生关卡图与在线 XML 的交点、缺口和差异，不把同名直接判为同版。
 * 【上游入口与下游输出】UniversalStageRegression 提供真实目录和独立输出；生成每行申明边界和语义摘要。
 * 【线程模型与不变量】只读不可变装载结果；跨版本差异按来源分类，不改原库、不写客户端、不自动推断门。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增语义字段时同步独立 Python 校验和负例，禁止删异常行换取一致。
 */

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.BiConsumer;

final class StageListRegression {
  private final UniversalStageCatalog catalog;
  private final Map<String, StageReferences.Identity> nativeIds;
  private final BiConsumer<String, Integer> count;

  private StageListRegression(UniversalStageCatalog value, BiConsumer<String, Integer> counts) {
    catalog = value;
    nativeIds = catalog.references().binary();
    count = counts;
  }

  static void run(
      UniversalStageCatalog catalog, Path output, BiConsumer<String, Integer> counts) throws Exception {
    var test = new StageListRegression(catalog, counts);
    test.manifest(output);
    test.dependencyRows(output);
    test.negatives();
  }

  private void dependencyRows(Path output) throws Exception {
    var rows = new StringBuilder();
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    for (var identity : nativeIds.values()) {
      String stage = identity.id();
      for (var area : identity.graph().sectors().keySet()) {
        String head = stage + "\t" + area + "\t";
        var graph = catalog.references().nativeWaves(stage, area).dependencies();
        int depth = 0;
        for (var layer : graph.layers()) {
          for (var node : layer) {
            rows.append("node\t").append(head).append(key(node)).append('\t').append(depth).append('\n');
          }
          depth++;
        }
        for (var node : graph.blocked()) {
          rows.append("node\t").append(head).append(key(node)).append("\t-1\n");
        }
        for (var edge : graph.edges()) {
          byte[] actor = edge.npc().getBytes(java.nio.charset.StandardCharsets.UTF_8);
          String hash = actor.length == 0 ? "-" : java.util.HexFormat.of().formatHex(digest.digest(actor));
          rows.append("edge\t").append(head).append(edge.source()).append('\t').append(key(edge.producer()))
              .append('\t').append(key(edge.consumer())).append('\t').append(hash).append('\t')
              .append(edge.killCounter() ? 1 : 0).append('\n');
        }
      }
    }
    Files.writeString(output.resolve("native_dag.tsv"), rows);
  }

  private static String key(StageGraph.Key key) {
    return key == null ? "-" : key.group() + ":" + key.info();
  }

  private void manifest(Path output) throws Exception {
    try (var writer = Files.newBufferedWriter(output.resolve("native.tsv"))) {
      for (var row : nativeIds.values()) {
        var graph = row.graph();
        String fingerprint = StageListFingerprint.compute(row);
        writer.write(String.join("\t", row.id(), graph.sourceSha256(), Integer.toString(graph.decodedBytes()),
            Integer.toString(graph.remainingBytes()), fingerprint) + "\n");
        count.accept("native_prefix_bytes", graph.decodedBytes());
        count.accept("native_tail_bytes", graph.remainingBytes());
        count.accept("native_links", graph.links().size());
        graph.links().forEach(link -> link.endpoints().forEach(this::endpoint));
        graph.sectors().values().forEach(area -> sector(row.id(), area));
      }
    }
  }

  private void endpoint(StageGraph.Endpoint end) {
    var target = nativeIds.get(end.stage());
    var area = target == null ? null : target.graph().sectors().get(end.sector());
    if (area == null || !area.gates().containsKey(end.gate())) {
      count.accept("native_unresolved_endpoints", 1);
    } else {
      count.accept("native_resolved_endpoints", 1);
    }
  }

  private void sector(String stage, StageListGraph.Sector area) {
    count.accept("native_sectors", 1);
    count.accept("native_gates", area.gates().size());
    count.accept("native_start_gates", area.startGates().size());
    count.accept("native_initial", area.initial().size());
    count.accept("native_groups", area.groups().size());
    count.accept("native_fishing", area.details().fishing());
    count.accept("native_fixed", area.details().fixed());
    count.accept("native_specific", area.details().specific());
    for (var group : area.groups()) {
      count.accept("native_infos", group.entries().size());
      group.entries().forEach(this::waves);
    }
    var index = catalog.references().nativeWaves(stage, area.id());
    var dag = index.dependencies();
    var reachable = dag.layers().stream().mapToInt(java.util.List::size).sum();
    UniversalStageRegression.require(reachable + dag.blocked().size() == index.infos().size(),
        "native trigger not accounted for");
    count.accept("native_trigger_reachable", reachable);
    count.accept("native_trigger_blocked", dag.blocked().size());
    count.accept("native_trigger_missing_ids", dag.missingDestroyedIds().size() + dag.missingKillIds().size());
    dag.edges().forEach(edge -> count.accept("native_edge_" + edge.source(), 1));
    if (catalog.ambiguousIds().contains(stage)) {
      count.accept("native_ambiguous_sectors", 1);
      count.accept("native_ambiguous_triggers", index.infos().size());
      return;
    }
    var xml = catalog.sector(stage, area.id());
    if (xml == null) {
      count.accept("native_only_sectors", 1);
      count.accept("native_only_triggers", index.infos().size());
      return;
    }
    count.accept("native_common_sectors", 1);
    compare("map", area.map().equals(xml.map()));
    compare("boss", area.boss() == xml.boss());
    compare("gate_ids", area.gates().keySet().equals(xml.gates().keySet()));
    compare("initial_ids", area.initial().stream().map(StageListGraph.Actor::npc).toList()
        .equals(xml.initial().stream().map(StageGraph.Population::npc).toList()));
    compare("wave_ids", sameWaves(area, xml));
    for (var key : index.infos().keySet()) {
      var trigger = xml.triggers().get(key);
      boolean match = index.matches(trigger);
      compare("whole_trigger", match);
      compare("first_projection", index.matchesProjection(trigger));
      if (match) {
        triggerNegative(index, trigger);
      }
    }
  }

  private void triggerNegative(StageListWaves index, StageGraph.Trigger source) {
    var flipped = new StageGraph.Trigger(source.key(), source.repeats(), source.intervalNanos(),
        !source.ignoreSectorLimit(), source.ignoreCountSafetyLock(), source.withoutReplacement(),
        source.condition(), source.pools());
    var changed = new java.util.ArrayList<>(source.pools());
    var original = changed.getFirst();
    changed.set(0, new StageGraph.Pool(original.weight() * 1.25, original.population()));
    var alternate = new StageGraph.Trigger(source.key(), source.repeats(), source.intervalNanos(),
        source.ignoreSectorLimit(), source.ignoreCountSafetyLock(), source.withoutReplacement(),
        source.condition(), changed);
    UniversalStageRegression.require(!index.matches(flipped) && !index.matches(alternate),
        "same NPC names incorrectly masked a changed flag or weight");
    count.accept("native_trigger_negatives", 2);
  }

  private void waves(StageListGraph.Info entry) {
    count.accept("native_pools", entry.pools().size());
    for (var pool : entry.pools()) {
      count.accept("native_wave_objects", pool.actors().size());
    }
  }

  private static boolean sameWaves(StageListGraph.Sector area, StageGraph.Sector xml) {
    int checked = 0;
    for (int g = 0; g < area.groups().size(); g++) {
      var entries = area.groups().get(g).entries();
      for (int j = 0; j < entries.size(); j++) {
        if (!samePools(entries.get(j), xml.trigger(g, j))) {
          return false;
        }
        checked++;
      }
    }
    return xml.triggers().size() == checked;
  }

  private static boolean samePools(StageListGraph.Info entry, StageGraph.Trigger xml) {
    if (xml == null || entry.pools().size() != xml.pools().size()) {
      return false;
    }
    for (int k = 0; k < entry.pools().size(); k++) {
      var raw = entry.pools().get(k).actors().stream().map(StageListGraph.Actor::npc).toList();
      var ids = xml.pools().get(k).population().stream().map(StageGraph.Population::npc).toList();
      if (!raw.equals(ids)) {
        return false;
      }
    }
    return true;
  }

  private void compare(String field, boolean equal) {
    count.accept("native_" + field + (equal ? "_match" : "_drift"), 1);
  }

  public static void main(String[] args) {
    if (args.length != 1 || !"--native-strings".equals(args[0])) {
      throw new IllegalArgumentException("Expected --native-strings");
    }
    orderedNativeStrings();
    System.out.println("PASS native empty, Chinese, surrogate pair, and terminator ordering");
  }

  private static void orderedNativeStrings() {
    var fields = java.util.List.of("", "关卡", "A", "", "\uD83C\uDF3F", "", "sector_01");
    var bytes = java.nio.ByteBuffer.allocate(180).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    for (String field : fields) {
      bytes.putInt(field.length() + 1);
      bytes.put(field.getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
      bytes.putShort((short) 0);
    }
    var source = java.util.Arrays.copyOf(bytes.array(), bytes.position());
    var input = new StageListInput(source);
    for (String expected : fields) {
      UniversalStageRegression.require(expected.equals(input.string()), "ordered level text changed");
    }
    UniversalStageRegression.require(input.remaining() == 0, "empty string did not consume its terminator");
    String error = invalidMessage(() -> new StageListInput(new byte[] {1, 0, 0, 0, 65, 0}).string());
    UniversalStageRegression.require(error.equals("Invalid UTF-16 terminator at StageList offset 6"),
        "malformed empty string did not report its exact consumed offset");
  }

  private void negatives() {
    orderedNativeStrings();
    reject(() -> new StageListInput(new byte[] {2}).bool());
    reject(() -> new StageListInput(new byte[] {2, 0, 0, 0, 65, 0}).string());
    reject(() -> new StageListInput(new byte[] {2, 0, 0, 0, 65, 0, 1, 0}).string());
    reject(() -> new StageListInput(new byte[] {2, 0, 0, 0, 0, (byte) 216, 0, 0}).string());
    reject(() -> new StageListInput(new byte[] {2, 0, 0, 0, 0, 0, 0, 0}).string());
    reject(() -> new StageListInput(new byte[] {0, 0, (byte) 128, 127}).number());
    reject(() -> new StageListInput(new byte[] {0, 0, (byte) 192, 127}).number());
    reject(() -> new StageListInput(new byte[] {-1, -1, -1, -1}).count(1));
    reject(() -> new StageListInput(new byte[] {2, 0, 0, 0, 1, 2}).count(1));
    reject(() -> new StageListInput(new byte[] {1}).zero(1));
    reject(() -> new StageListInput(new byte[] {0}).fixed(Integer.MAX_VALUE));
  }

  private static String invalidMessage(Runnable operation) {
    try {
      operation.run();
      throw new AssertionError("Native structural negative control unexpectedly accepted");
    } catch (IllegalArgumentException expected) {
      return expected.getMessage();
    }
  }

  private void reject(Runnable operation) {
    invalidMessage(operation);
    count.accept("native_negative_controls", 1);
  }
}
