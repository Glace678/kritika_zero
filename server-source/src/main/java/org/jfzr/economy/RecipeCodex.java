// 【模块职责】为同一商人配方簿建立只读产物索引与有界依赖图。
// 【上游入口与下游输出】RecipeCodexExport 供本地界面访问，返回排序稳定、带明确来源状态的逻辑视图。
// 【线程模型与不变量】配方和映射均不可变；图按最小深度遍历，每个节点最多展开一次。
// 【安全修改指南】不得用此视图代替制作许可或推断掉率；缺定义和缺页签须分开保留。
package org.jfzr.economy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class RecipeCodex {
  private record Visit(String id, int depth) {}
  private static final int MAX_DEPTH = 12;
  private static final int MAX_NODES = 1200;
  private static final int MAX_EDGES = 10000;

  public record ItemMapping(int rows, int mappedRows) {}

  record Source(String path, String sha256) {}

  private final Map<String, List<Map<String, Object>>> byProduct;
  private final Map<String, ItemMapping> mapping;
  private final boolean catalogAvailable;
  private final boolean tabsAvailable;

  RecipeCodex(Map<CraftingService.Key, CraftingService.Recipe> recipes, Map<String, ItemMapping> mapping,
      boolean catalog, boolean tabs, Map<CraftingService.Key, Source> sources) {
    this.mapping = Map.copyOf(mapping);
    catalogAvailable = catalog;
    tabsAvailable = tabs;
    var ordered = new ArrayList<>(recipes.entrySet());
    Comparator<Map.Entry<CraftingService.Key, CraftingService.Recipe>> order =
        Comparator.comparing(e -> e.getKey().shop());
    ordered.sort(order.thenComparingInt(e -> e.getKey().id()));
    var products = new TreeMap<String, List<Map<String, Object>>>();
    for (var entry : ordered) {
      var recipe = entry.getValue();
      var row = project(entry.getKey(), recipe, sources.get(entry.getKey()));
      products.computeIfAbsent(recipe.output(), unused -> new ArrayList<>()).add(row);
    }
    products.replaceAll((id, rows) -> List.copyOf(rows));
    byProduct = Collections.unmodifiableMap(products);
  }

  private Map<String, Object> project(CraftingService.Key key, CraftingService.Recipe recipe, Source source) {
    var row = new LinkedHashMap<String, Object>();
    row.put("product", recipe.output());
    row.put("productStatus", definition(recipe.output()));
    row.put("shop", key.shop());
    row.put("recipeId", key.id());
    row.put("quantity", recipe.count());
    row.put("gold", recipe.gold());
    row.put("level", List.of(recipe.level().lo(), recipe.level().hi()));
    row.put("tier", List.of(recipe.tier().lo(), recipe.tier().hi()));
    if (source != null) {
      row.put("source", source.path());
      row.put("sourceSha256", source.sha256());
    }
    var materials = new ArrayList<Map<String, Object>>();
    new TreeMap<>(recipe.materials()).forEach((id, count) -> materials.add(input(id, count)));
    row.put("inputs", List.copyOf(materials));
    return Collections.unmodifiableMap(row);
  }

  private Map<String, Object> input(String id, int quantity) {
    var value = new LinkedHashMap<String, Object>();
    String status = definition(id);
    value.put("code", id);
    value.put("qty", quantity);
    value.put("resolved", "CATALOG_MAPPED".equals(status));
    value.put("status", status);
    return Collections.unmodifiableMap(value);
  }

  public String definition(String id) {
    if (!catalogAvailable) {
      return "CATALOG_NOT_SUPPLIED";
    }
    ItemMapping item = mapping.get(id);
    if (item == null) {
      return "DEFINITION_NOT_FOUND";
    }
    if (!tabsAvailable) {
      return "TAB_MAP_NOT_AVAILABLE";
    }
    if (item.mappedRows() == 0) {
      return "TAB_NOT_MAPPED";
    }
    if (item.rows() != 1) {
      return "MULTIPLE_DEFINITIONS";
    }
    return "CATALOG_MAPPED";
  }

  public Map<String, List<Map<String, Object>>> products() {
    return byProduct;
  }

  public Map<String, Object> graph(String product) {
    if (!byProduct.containsKey(product)) {
      throw new IllegalArgumentException("Unknown output in the approved recipe set");
    }
    var nodes = new TreeMap<String, Integer>();
    var agenda = new ArrayDeque<Visit>();
    var edges = new ArrayList<List<Object>>();
    boolean truncated = false;
    nodes.put(product, 0);
    agenda.add(new Visit(product, 0));
    while (!agenda.isEmpty()) {
      var from = agenda.remove();
      truncated |= expand(from, new GraphWork(nodes, agenda, edges));
    }
    var result = new LinkedHashMap<String, Object>();
    result.put("root", product);
    result.put("nodes", nodes);
    result.put("edges", edges);
    result.put("truncated", truncated);
    return result;
  }

  private record GraphWork(Map<String, Integer> nodes, ArrayDeque<Visit> agenda, List<List<Object>> edges) {}

  private boolean expand(Visit from, GraphWork graph) {
    boolean truncated = false;
    for (var recipe : byProduct.getOrDefault(from.id(), List.of())) {
      var requirements = (List<?>) recipe.get("inputs");
      for (var value : requirements) {
        String to = (String) ((Map<?, ?>) value).get("code");
        if (!link(from, graph, recipe, to)) {
          truncated = true;
        }
      }
    }
    return truncated;
  }

  private static boolean link(Visit from, GraphWork graph, Map<String, Object> recipe, String to) {
    if (graph.edges().size() >= MAX_EDGES) {
      return false;
    }
    if (!graph.nodes().containsKey(to)) {
      if (from.depth() >= MAX_DEPTH || graph.nodes().size() >= MAX_NODES) {
        return false;
      }
      int next = from.depth() + 1;
      graph.nodes().put(to, next);
      graph.agenda().add(new Visit(to, next));
    }
    graph.edges().add(List.of(from.id(), to, recipe.get("shop"), recipe.get("recipeId")));
    return true;
  }
}
