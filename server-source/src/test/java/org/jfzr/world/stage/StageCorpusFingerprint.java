/*
 * 【模块职责】把真实编译目录投影成逐源路径的规范摘要，独立对照 Python 直读 XML，不输出素材正文。
 * 【上游入口与下游输出】UniversalStageRegression 提供不可变图；输出每份 XML 的身份、波次与生成顺序指纹。
 * 【线程模型与不变量】单次调用独立哈希，数值使用纳秒和原始浮点位；输入顺序和双索引不可重排。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增加字段须在独立解析器同步增加定义，跑 tools/zenith_stages_verify.py。
 */
package org.jfzr.world.stage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

final class StageCorpusFingerprint {
  private final MessageDigest digest;

  private StageCorpusFingerprint() throws Exception {
    digest = MessageDigest.getInstance("SHA-256");
  }

  static String compute(UniversalStageCatalog catalog, UniversalStageCatalog.Source source) throws Exception {
    var hash = new StageCorpusFingerprint();
    var auxiliary = catalog.references().auxiliary().get(source.path());
    if (auxiliary != null) {
      auxiliary.ids().forEach(id -> hash.line("aux", id));
    } else {
      for (var stage : catalog.records()) {
        if (stage.source().equals(source.path())) {
          hash.graph(stage);
        }
      }
    }
    return HexFormat.of().formatHex(hash.digest.digest());
  }

  private void graph(StageGraph stage) {
    line("stage", stage.id(), stage.type(), stage.category(), stage.level(), stage.start(),
        stage.randomLimit(), stage.maxActive(), stage.timeAttackSeconds(), bits(stage.overtimeDropDecrease()),
        stage.fatalPlayerDeaths());
    stage.difficulties().stream().sorted().forEach(id -> line("difficulty", id));
    stage.stageObjects().stream().sorted().forEach(id -> line("stage-object", id));
    stage.defendedObjects().keySet().stream().sorted()
        .forEach(id -> line("protected", id, stage.defendedObjects().get(id)));
    stage.sectorDeadlines().keySet().stream().sorted()
        .forEach(id -> line("deadline", id, stage.sectorDeadlines().get(id)));
    for (var link : stage.links()) {
      line("link", link.endpoints().size());
      for (var end : link.endpoints()) {
        line("end", end.stage(), end.sector(), end.gate());
      }
    }
    for (var area : stage.sectors().values()) {
      line("sector", area.id(), area.map(), area.boss(), bits(area.centerY()));
      for (var gate : area.gates().values()) {
        var pos = gate.position();
        var dir = gate.direction();
        line("gate", gate.id(), bits(pos.x()), bits(pos.z()), bits(dir.x()), bits(dir.y()),
            bits(dir.z()), bits(gate.radius()));
      }
      area.initial().forEach(this::population);
      area.triggers().values().forEach(this::trigger);
      for (var event : area.locations()) {
        line("location", event.id(), bits(event.center().x()), bits(event.center().z()),
            bits(event.range().x()), bits(event.range().z()), event.users(), event.monsters());
        event.actors().forEach(this::population);
      }
    }
  }

  private void trigger(StageGraph.Trigger trigger) {
    var condition = trigger.condition();
    line("trigger", trigger.key().group(), trigger.key().info(), trigger.repeats(),
        trigger.intervalNanos(), trigger.ignoreSectorLimit(), trigger.ignoreCountSafetyLock(),
        trigger.withoutReplacement(), condition.delayNanos(), condition.minimumNanos(),
        condition.maximumAlive(), condition.quest(), condition.destroyed(), condition.endDestroyed(),
        condition.startEvent(), condition.killCount(), condition.notifyKills(), condition.notifyDelay());
    condition.killTargets().stream().sorted().forEach(id -> line("kill", id));
    for (var pool : trigger.pools()) {
      line("pool", bits(pool.weight()), pool.population().size());
      pool.population().forEach(this::population);
    }
  }

  private void population(StageGraph.Population pop) {
    line("actor", pop.ordinal(), pop.npc(), pop.action(), pop.team(), pop.location(),
        pop.sourcePosition(), pop.sourceDirection(), pop.repeatedTransform());
  }

  private static String bits(Double value) {
    return value == null ? "" : Long.toUnsignedString(Double.doubleToRawLongBits(value));
  }

  private void line(Object... fields) {
    var row = new StringBuilder();
    for (int i = 0; i < fields.length; i++) {
      if (i != 0) {
        row.append('\t');
      }
      row.append(fields[i]);
    }
    digest.update(row.append('\n').toString().getBytes(StandardCharsets.UTF_8));
  }
}
