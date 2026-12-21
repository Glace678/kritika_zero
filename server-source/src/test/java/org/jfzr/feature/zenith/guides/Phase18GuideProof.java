// 【模块职责】用真实职业索引逐职业验证参考卡、私有收藏、常规导师与跨进程恢复。
// 【上下游】只接私有派生索引、明文公式和新的测试目录，输出独立的公开统计。
// 【不变量】角色数值均为测试的假设场景，严禁读取真实账号；常规源与跨端实测分开记。
// 【修改指南】校验原生不可用或前置不足是业务规则测试，不把工具过检写成游戏内实测。
package org.jfzr.feature.zenith.guides;

import java.nio.file.*;
import java.util.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.combat.*;
import org.jfzr.feature.zenith.*;

public final class Phase18GuideProof {
  static void check(boolean v, String what) {
    if (!v) {
      throw new AssertionError(what);
    }
  }

  static List<Integer> allStock(StockBuildCatalog book) throws Exception {
    var counts = new int[5];
    var roles = book.roles();
    check(roles.size() == 32, "32 native classes");
    for (var c : roles) {
      var g = book.verify(c, book.preset(c));
      for (var step : g.stages()) {
        counts[0]++;
        counts[1] += step.skills().size();
        counts[2] += step.items().size();
        counts[3] += step.imprints().size();
        counts[4] += step.sets().size();
      }
    }
    return Arrays.stream(counts).boxed().toList();
  }

  static void refusals(CommunityBuildGuideService s, StockBuildCatalog book) throws Exception {
    String nativeCard = book.preset("WARRIOR");
    String[][] cases = {
      {"DoubleSlash", "P18_NoOriginalDefinition"},
      {"DoubleSlash", "3Shuriken"},
      {"DoubleSlash", "DoubleSlashSpecialCombo"},
      {"Default_Equip_SWORD", "Default_Equip_KNIFE"},
      {"Default_Equip_SWORD", "Quest_Lapisium_Alchemist"},
      {"MinLevel_017_SET01", "E141211_Acc_Set_A"},
      {"[15,", "[71,"},
      {"[\"DoubleSlash\",1]", "[\"DoubleSlash\",99]"}
    };
    for (var bad : cases) {
      String changed = nativeCard.replace(bad[0], bad[1]);
      check(!changed.equals(nativeCard), "negative value exists in test source: " + bad[0]);
      try {
        s.save("WARRIOR", changed);
        throw new AssertionError("unexpected valid reference: " + bad[1]);
      } catch (IllegalArgumentException expected) {
        check(!expected.getMessage().isBlank(), "named reason");
      }
    }
    try {
      s.importCode("THIEF", GuideShareCode.encode(nativeCard));
      throw new AssertionError("cross-class import");
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage().contains("different class"), "class reason");
    }
  }

  static Map<String, Object> learnShelf(StockBuildCatalog book, Path dir) throws Exception {
    String id;
    String code;
    Path file = dir.resolve("local-guides.sqlite");
    try (var s = new CommunityBuildGuideService(book, file)) {
      var w = new BuildGuideConsole(s, "WARRIOR");
      String own = book.preset("WARRIOR").replace("原表三阶段参考", "地面配装练习");
      id = (String) w.command("/build create " + own);
      code = (String) w.command("/build export " + id);
      check(w.command("/build import " + code).equals(id), "share roundtrip");
      check(w.command("/build like " + id).equals(true), "like");
      w.command("/build like " + id);
      w.command("/build pin " + id);
      var track = (Map<?, ?>) w.command("/build track 12 Default_Equip_SWORD");
      check(
          track.get("typed_as_owned").equals(List.of("Default_Equip_SWORD")),
          "guide highlights actual selection");
      var t = new BuildGuideConsole(s, "THIEF");
      check(
          ((List<?>) t.command("/build list")).size() == 1 && s.current("THIEF").equals("stock"),
          "separate classes");
      refusals(s, book);
      check(s.list("WARRIOR").size() == 2, "rejects did not create copies");
      Files.writeString(
          dir.resolve("canonical.json"),
          s.read("WARRIOR", id).canonical(),
          StandardOpenOption.CREATE_NEW);
      Files.writeString(dir.resolve("share.txt"), code, StandardOpenOption.CREATE_NEW);
    }
    try (var s = new CommunityBuildGuideService(book, file)) {
      check(
          id.equals(s.current("WARRIOR")) && code.equals(s.export("WARRIOR", id)),
          "reopen pin and export");
      var first = s.list("WARRIOR").getFirst();
      check(
          ((Number) first.get("liked")).intValue() == 1 && id.equals(first.get("id")),
          "order and local like");
    }
    return collectionReceipt(code);
  }

  static Map<String, Object> collectionReceipt(String code) {
    return Map.of(
        "warrior_count",
        2,
        "thief_count",
        1,
        "checked_rejections",
        9,
        "title",
        "地面配装练习",
        "code_characters",
        code.length(),
        "persistent_pin",
        true,
        "local_like_idempotent",
        true,
        "highlight",
        true);
  }

  static Map<String, Object> coaching(StockBuildCatalog book, Path resource) throws Exception {
    var nativeTables = FormulaTables.load(resource);
    var actual = new BuildCoachService(nativeTables);
    var cmd = new GuideCoachConsole(book, actual);
    String common = "/coach HandShot 1 70 70 1000 ";
    var high = (Map<?, ?>) cmd.evaluate("WARRIOR", common + "1.50 1.50 15 500 8");
    var low = (Map<?, ?>) cmd.evaluate("WARRIOR", common + "0.20 1.50 15 500 8");
    check(
        ((Number) high.get("crit_overflow_percentage_points")).doubleValue() > 0,
        "genuine ordinary crit overflow");
    var grad = (Map<?, ?>) high.get("marginals");
    var crit = (Map<?, ?>) grad.get("crit");
    check(
        ((Number) crit.get("expected_damage_difference")).doubleValue() == 0,
        "no marginal for capped crit");
    var lowCrit = (Map<?, ?>) ((Map<?, ?>) low.get("marginals")).get("crit");
    check(
        ((Number) lowCrit.get("expected_damage_difference")).doubleValue() > 0,
        "uncapped crit positive");
    check(
        high.get("measured_combat_dps") == null && high.get("verified_gold_route") == null,
        "no fake scene or price");
    return Map.of("saturated", high, "unsaturated", low);
  }

  public static void main(String[] args) throws Exception {
    var out = Path.of(args[3]);
    var start = System.nanoTime();
    try (var b = ZenithPillarHub.openRegisteredBuildBook(Path.of(args[0]), args[1])) {
      var r = new LinkedHashMap<String, Object>();
      r.put("roles", b.roles().size());
      r.put("stages_skill_item_imprint_set_refs", allStock(b));
      r.put("collection", learnShelf(b, out));
      long mid = System.nanoTime();
      r.put("coach", coaching(b, Path.of(args[2])));
      r.put("coach_including_first_formula_load_ms", (System.nanoTime() - mid) / 1e6);
      r.put("java_seconds", (System.nanoTime() - start) / 1e9);
      Files.writeString(
          out.resolve("java-witness.json"), AdminSupport.json(r), StandardOpenOption.CREATE_NEW);
      System.out.println(AdminSupport.json(r));
    }
  }
}
