// 【模块职责】定义本地 P9 回复与查询采用的结构化视图。
// 【上游入口与下游输出】Phase9Endgame、Phase9Expansion 组织灵魂、魔方和宠物等值，供编码层读取。
// 【线程模型与不变量】视图数据不持有连接或自动修改实体。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展字段须核对编码顺序和原持久来源。

package org.jfzr.feature;

import java.util.*;

/** One request only. Discard on rollback. In particular, capture consumed rows before deletion. */
final class Phase9ResponseData {
  record Soul(long id, long owner, String kind, int level, boolean identified, boolean equipped) {}

  record Cube(int index, int grade, String stat, float value) {}

  record Pet(long serial, String id, int level, long ready, boolean repeat) {}

  String crest = "";
  int points, group;
  final List<Soul> added = new ArrayList<>();
  final List<Soul> deleted = new ArrayList<>();
  final List<Cube> cubes = new ArrayList<>();
  final Map<String, Float> forceOptions = new TreeMap<>();
  final Map<String, Float> currentForce = new TreeMap<>();
  boolean forceSaved;
  Phase9Auction.View market = Phase9Auction.View.none();
  Pet pet;
}
