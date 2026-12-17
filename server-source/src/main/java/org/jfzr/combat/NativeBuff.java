// 【模块职责】拆解 BuffList 的层数、等级、行为、叠加规则、视效和实际属性引用。不能把动作名当属性引用。
// 【上游入口与下游输出】BlessingSdb 在启动时核对已支持的施法；测试还会独立遍历静态原表。
// 【线程模型与不变量】每行按顺序解码并验尾，块与容器均不可变；只有结构成立，不保证所有效果已经接入房间。
// 【安全修改指南（供人类与轻量 AI 阅读）】未确定语义的槽保留原值；有版本差异或规则冲突时不能自动授予效果。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

record NativeBuff(String id, Labels labels, Display display, Lifecycle lifecycle, List<Level> levels,
    List<Visual> visuals, String timer, List<OverrideRule> overrides, Limits limits, Rules rules, int used) {
  record Labels(String locale, String group, String type, String global, String addition, float maxDuration) {}

  record Display(boolean iconVisible, boolean timerVisible, String state, String icon) {}

  record Lifecycle(int stacks, boolean sector, boolean death, boolean stage, boolean level, boolean resurrect) {}

  record Level(int level, float success, float duration, Map<String, String> parameters, String action) {}

  record Visual(String file, String position, String direction, String scale, int slot, float begin, float end,
      String stop, boolean optionA, boolean animate, boolean optionB, boolean optionC) {}

  record OverrideRule(String skill, int minimum, int maximum, int stacks, int extra, float success,
      float duration, int option, String kind) {}

  record Limits(boolean option, String gauge, int minimum, int maximum, String excepted,
      String including, String drops, float multiplier) {}

  record Rules(boolean preventRemoval, boolean preventAddition, String target, boolean option, String hpKey,
      int hpLimit, boolean timed, String deltaId) {}

  static NativeBuff decode(ByteBuffer source, int key) {
    var in = new NativeEffectReader(source);
    String id = in.id(key);
    var labels = new Labels(in.wide(), in.wide(), in.wide(), in.wide(), in.wide(), in.scalar());
    var display = new Display(in.flag(), in.flag(), in.narrow(), in.wide());
    var life = new Lifecycle(in.between(1, 65535), in.flag(), in.flag(), in.flag(), in.flag(), in.flag());
    var seen = new HashSet<Integer>();
    var levels = in.sequence(1, 256, () -> level(in, seen));
    var visuals = in.sequence(0, 32, () -> visual(in));
    String timer = in.wide();
    var overrides = in.sequence(0, 32, () -> override(in));
    var limits = new Limits(in.flag(), in.wide(), in.integer(), in.integer(), in.wide(),
        in.wide(), in.wide(), in.scalar());
    var rules = new Rules(in.flag(), in.flag(), in.wide(), in.flag(),
        in.wide(), in.integer(), in.flag(), in.wide());
    return new NativeBuff(id, labels, display, life, levels, visuals, timer,
        overrides, limits, rules, in.finish());
  }

  private static Level level(NativeEffectReader in, HashSet<Integer> seen) {
    int rank = in.between(1, 65535);
    NativeEffectReader.require(seen.add(rank));
    return new Level(rank, in.scalar(), in.scalar(), in.dictionary(in::narrow, in::narrow), in.wide());
  }

  private static Visual visual(NativeEffectReader in) {
    return new Visual(in.wide(), in.wide(), in.wide(), in.wide(), in.integer(), in.scalar(), in.scalar(),
        in.wide(), in.flag(), in.flag(), in.flag(), in.flag());
  }

  private static OverrideRule override(NativeEffectReader in) {
    return new OverrideRule(in.wide(), in.integer(), in.integer(), in.integer(), in.integer(), in.scalar(),
        in.scalar(), in.integer(), in.wide());
  }
}
