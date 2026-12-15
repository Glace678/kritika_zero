/*
 * 【模块职责】消费原生扇区间的变长地形、固定角色、任务场景、钓点与特定事件表，保证下一扇区的真实起点。
 * 【上游入口与下游输出】StageListReader 调用；返回辅助对象数，不把固定角色或事件实体混入初始战斗序号。
 * 【线程模型与不变量】实例只持同一行的专用游标；未支持的保留块必须符合零值，不吞掉未知数组。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改布局后复查村镇、水上活动和首章条件事件，逐行对照声明的各扇区。
 */
package org.jfzr.world.stage;

final class StageListSections {
  record Properties(int fixed, int corpses, int quests, int fishing) {}

  private final StageListInput in;

  StageListSections(StageListInput in) {
    this.in = in;
  }

  void polygon() {
    in.numbers(in.count(65536) * 2);
  }

  void space() {
    polygon();
    in.each(4096, () -> {
      in.bool();
      in.numbers(in.count(65536) * 3);
    });
    in.each(4096, () -> {
      in.string();
      in.numbers(in.count(65536) * 3);
    });
  }

  Properties properties() {
    int fixedCount = in.each(4096, this::fixedNpc);
    int corpses = in.each(4096, () -> {
      in.string();
      in.numbers(8);
    });
    int quests = in.each(4096, this::quest);
    in.zero(12);
    int fishing = in.each(4096, this::fishingPoint);
    in.zero(21);
    return new Properties(fixedCount, corpses, quests, fishing);
  }

  private void fixedNpc() {
    in.string();
    in.numbers(10);
    in.zero(Integer.BYTES);
    in.string();
  }

  private void quest() {
    in.fixed(8);
    in.string();
    in.string();
    in.string();
    in.bool();
    in.each(4096, this::fixedNpc);
  }

  private void fishingPoint() {
    in.string();
    in.string();
    in.numbers(7);
    in.bool();
    polygon();
  }

  StageListGraph.Details complete(Properties props) {
    int events = nativeEvents();
    in.numbers(5);
    in.each(1024, in::string);
    in.string();
    in.each(1024, in::string);
    in.fixed(16);
    int specific = in.each(1024, this::specificEvent);
    in.each(1024, in::string);
    in.fixed(26);
    return new StageListGraph.Details(props.fixed(), props.corpses(), props.quests(), props.fishing(),
        events, specific, in.key());
  }

  private int nativeEvents() {
    in.string();
    in.string();
    in.integer();
    in.string();
    in.number();
    in.string();
    in.numbers(12);
    in.string();
    in.string();
    in.integer();
    return in.each(4096, () -> {
      in.string();
      in.string();
      in.string();
    });
  }

  private void specificEvent() {
    in.string();
    in.string();
    in.integer();
    in.each(1024, () -> {
      in.numbers(4);
      in.integer();
    });
    in.zero(Integer.BYTES);
    in.each(1024, () -> {
      in.string();
      in.numbers(5);
      in.string();
    });
    in.fixed(12);
  }
}
