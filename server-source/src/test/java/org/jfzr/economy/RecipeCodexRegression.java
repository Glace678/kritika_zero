// 【模块职责】验证原版配方入口、顺序稳定和循环/截断；人工图不作为原版目录证据。
// 【上游入口与下游输出】有授权资料时输入 Resource；默认仅断言内存无交易图。
// 【线程模型与不变量】不复制或修改原版目录，不启世界、不写 SQLite。
// 【安全修改指南】保留实际-source与人工环的范围区分，不用合成数据替换原版计数。
package org.jfzr.economy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public final class RecipeCodexRegression {
  private static CraftingService.Recipe recipe(String out, String ingredient) {
    var range = new SdbEconomyXml.Range(1, 80);
    return new CraftingService.Recipe(out, 1, 0, range, range, Map.of(ingredient, 1));
  }

  public static void main(String[] args) throws Exception {
    authoredGraph();
    boundedGraph();
    if (args.length == 1) {
      original(Path.of(args[0]));
    }
  }

  private static void authoredGraph() {
    var catalog = Map.of(
        new CraftingService.Key("shop-b", 3), recipe("A", "B"),
        new CraftingService.Key("shop-a", 1), recipe("A", "C"),
        new CraftingService.Key("shop-a", 2), recipe("B", "A"));
    var view = new RecipeCodex(catalog, Map.of(), false, false, Map.of());
    var recipes = view.products().get("A");
    if (!"shop-a".equals(recipes.get(0).get("shop")) || recipes.size() != 2
        || !"CATALOG_NOT_SUPPLIED".equals(view.definition("A"))) {
      throw new AssertionError("Unstable product alternatives or unproven definition");
    }
    var tree = view.graph("A");
    if (!tree.get("nodes").equals(Map.of("A", 0, "B", 1, "C", 1))
        || ((List<?>) tree.get("edges")).size() != 3 || !Boolean.FALSE.equals(tree.get("truncated"))) {
      throw new AssertionError("Cycle or alternate recipe lost");
    }
  }

  private static void boundedGraph() {
    var rules = new java.util.LinkedHashMap<CraftingService.Key, CraftingService.Recipe>();
    for (int i = 0; i < 18; i++) {
      rules.put(new CraftingService.Key("depth_fixture", i + 1), recipe("item-" + i, "item-" + (i + 1)));
    }
    var view = new RecipeCodex(rules, Map.of(), true, false, Map.of());
    var graph = view.graph("item-0");
    if (!Boolean.TRUE.equals(graph.get("truncated")) || ((Map<?, ?>) graph.get("nodes")).size() != 13
        || !"DEFINITION_NOT_FOUND".equals(view.definition("item-0"))) {
      throw new AssertionError("Bounded expansion or missing definition was misstated");
    }
  }

  private static void original(Path resource) throws Exception {
    var sources = new RecipeCodexExport.Sources(resource.resolve("Common/Database"));
    var nativeBook = CraftingService.readRecipeBook(sources);
    if (sources.complete().size() != 6 || nativeBook.size() != 1626 || sources.recipeSources().size() != 1626) {
      throw new AssertionError("Wrong approved edition");
    }
    var codex = new RecipeCodex(nativeBook, Map.of(), false, false, sources.recipeSources());
    if (codex.products().size() != 744) {
      throw new AssertionError("Wrong approved output coverage");
    }
    String first = RecipeCodexExport.export(resource, "-", "");
    String second = RecipeCodexExport.export(resource, "-", "");
    if (!first.equals(second) || !first.contains("\"dropSourcesVerified\":false")) {
      throw new AssertionError("Unstable or overstated original export");
    }
  }

  private RecipeCodexRegression() {}
}
