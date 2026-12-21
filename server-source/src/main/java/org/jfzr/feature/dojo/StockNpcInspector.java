// 【模块职责】以可复核 JSON 展示原版 NPC 选招条件，不生成命中或伤害。
// 【上下游】私有目录的派生索引、独立摘要及 NPC 标识输入，结构化原版数据输出。
// 【线程模型与不变量】本地单线程、只读、无网络，顺序与原表一致。
// 【修改指南】区分存在的注册项、文件名推测与确证帧窗；缺证据就留空。
package org.jfzr.feature.dojo;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminSupport;

public final class StockNpcInspector {
  private StockNpcInspector() {}

  static Map<String, Object> describe(StockNpcDecisionBook.Actor actor) {
    var row = new LinkedHashMap<String, Object>();
    row.put("id", actor.id());
    row.put("source", actor.source());
    row.put("ordinal", actor.order());
    row.put("rank", actor.rank());
    row.put("sight", actor.sight());
    row.put("radius", actor.radius());
    row.put("height", actor.height());
    row.put("action_list", actor.actionList());
    row.put("default_action", actor.defaultAction());
    var opts = new ArrayList<Map<String, Object>>();
    for (var c : actor.options()) {
      var item = new LinkedHashMap<String, Object>();
      item.put("band", c.band());
      item.put("distance", c.distance());
      item.put("order", c.order());
      item.put("action", c.action());
      item.put("probability", c.probability());
      opts.add(item);
    }
    row.put("options", opts);
    var refs = new ArrayList<Map<String, Object>>();
    for (var file : actor.references()) {
      refs.add(
          Map.of(
              "path",
              file.path(),
              "explicit_tag",
              file.explicitTag(),
              "loose_exact",
              file.looseExact(),
              "link_kind",
              file.linkKind()));
    }
    row.put("action_file_registrations", refs);
    row.put("verified_damage_windows", List.of());
    return row;
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 3 || args.length > 12) {
      throw new IllegalArgumentException(
          "StockNpcInspector INDEX SHA256 NPC[:/Database/NpcList/file.xml] ...");
    }
    var result = new ArrayList<Map<String, Object>>();
    try (var book = new StockNpcDecisionBook(Path.of(args[0]), args[1])) {
      for (int i = 2; i < args.length; i++) {
        String[] choice = args[i].split(":", 2);
        String source = choice.length == 2 ? choice[1] : null;
        result.add(describe(book.find(choice[0], source)));
      }
    }
    System.out.println(AdminSupport.json(result));
  }
}
