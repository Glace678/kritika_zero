/*
 * 【模块职责】对实际解码的原生拓扑、门坐标、动作、波次、池权重与辅助对象数生成可重现摘要。
 * 【上游入口与下游输出】StageListRegression 逐行调用；Python 从原始小端数据独立计算，任何次序或位差均失败。
 * 【线程模型与不变量】每行独立 SHA-256，数值按原单精度有符号位模式处理，不依赖浮点格式化或区域设置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新字段加入对应语义行；禁止把输入字节摘要拿来代替输出对象摘要。
 */
package org.jfzr.world.stage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

final class StageListFingerprint {
  private final MessageDigest digest;

  private StageListFingerprint() throws Exception {
    digest = MessageDigest.getInstance("SHA-256");
  }

  static String compute(StageReferences.Identity value) throws Exception {
    var writer = new StageListFingerprint();
    writer.stage(value);
    return HexFormat.of().formatHex(writer.digest.digest());
  }

  private void stage(StageReferences.Identity value) {
    var graph = value.graph();
    line("header", value.hash(), value.type(), value.id(), graph.start(), graph.links().size());
    for (var link : graph.links()) {
      for (var endpoint : link.endpoints()) {
        line("end", endpoint.stage(), endpoint.sector(), endpoint.gate());
      }
    }
    line("sectors", graph.sectors().size());
    graph.sectors().values().forEach(this::sector);
  }

  private void sector(StageListGraph.Sector area) {
    line("sector", area.id(), area.map(), flag(area.boss()), area.gates().size());
    for (var gate : area.gates().values()) {
      fields("gate", gate.id());
      transform(gate.position(), gate.direction());
    }
    line("starts", area.startGates().size());
    area.startGates().forEach(gate -> line("start", gate));
    actors(area.initial());
    line("groups", area.groups().size());
    for (var group : area.groups()) {
      line("group", flag(group.flag()), group.entries().size());
      group.entries().forEach(this::entry);
    }
    var info = area.details();
    line("sections", info.fixed(), info.corpses(), info.questScenes(), info.fishing(),
        info.events(), info.specific(), info.mode());
  }

  private void entry(StageListGraph.Info row) {
    fields("info", row.repeats(), bits(row.interval()), bits(row.delay()), row.event(),
        flag(row.notifyDelay()), row.maxAlive(), bits(row.minimumTime()), row.destroyed(),
        row.threshold(), row.targets().size());
    row.targets().forEach(target -> fields(target));
    line(row.comparison(), flag(row.notifyKills()), row.quest(), row.endDestroyed(), row.pools().size());
    for (var pool : row.pools()) {
      line("pool", bits(pool.weight()));
      actors(pool.actors());
    }
    line("selection", row.selection(), flag(row.flag()));
  }

  private void actors(List<StageListGraph.Actor> actors) {
    line("population", actors.size());
    for (var actor : actors) {
      fields("actor", actor.npc(), actor.action(), actor.location(), actor.team());
      transform(actor.position(), actor.direction());
    }
  }

  private void transform(StageGraph.Point point, StageGraph.Vector vector) {
    line(bits(point.x()), bits(point.z()), bits(vector.x()), bits(vector.y()), bits(vector.z()));
  }

  private static int bits(double value) {
    return Float.floatToRawIntBits((float) value);
  }

  private static int flag(boolean value) {
    return value ? 1 : 0;
  }

  private void line(Object... values) {
    fields(values);
    digest.update((byte) '\n');
  }

  private void fields(Object... values) {
    for (var field : values) {
      digest.update(field.toString().getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
    }
  }
}
