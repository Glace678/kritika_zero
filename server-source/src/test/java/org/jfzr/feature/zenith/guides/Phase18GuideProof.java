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

  private static org.jfzr.session.Session selected(
      org.jfzr.game.GameContext game, io.netty.channel.embedded.EmbeddedChannel channel,
      int id, String account) {
    var session = new org.jfzr.session.Session("guide-test-" + id, channel, org.jfzr.session.Stage.GAME);
    session.account(account);
    session.characterId(id);
    session.playerSerial(id + 10);
    session.currentStage("GuideTestTown");
    session.villageEntry(true);
    session.equipmentSnapshot(game.equipment().snapshot(id));
    game.sessions().add(session);
    game.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<String> privateCommand(org.jfzr.game.GameContext game,
      org.jfzr.session.Session owner, io.netty.channel.embedded.EmbeddedChannel other,
      String text, int wanted) throws Exception {
    var owned = (io.netty.channel.embedded.EmbeddedChannel) owner.channel();
    var lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var result = org.jfzr.economy.ChatSync.dispatchSlashCommand(game, owner, text,
        (recipient, channel, author, line, design) -> {
          check(recipient == owner && author.equals("GUIDE"), "reply only to the requesting role");
          lines.add(line);
        });
    check(result.status() == org.jfzr.economy.ChatSync.Status.OK, "ordinary chat accepted");
    long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
    while (lines.size() < wanted && System.nanoTime() < until) {
      owned.runPendingTasks();
      other.runPendingTasks();
      Thread.sleep(5);
    }
    check(other.readOutbound() == null, "no public role output");
    check(lines.size() == wanted, "expected " + wanted + " private application replies, observed " + lines.size());
    return lines;
  }

  private static int publicHandlerFrames(org.jfzr.handler.GameHandler handler, org.jfzr.session.Session owner,
      io.netty.channel.embedded.EmbeddedChannel other, String text, int wanted) throws Exception {
    var owned = (io.netty.channel.embedded.EmbeddedChannel) owner.channel();
    handler.handleSlashOrGmCommand(owner, text);
    long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
    int count = 0;
    while (count < wanted && System.nanoTime() < until) {
      owned.runPendingTasks();
      other.runPendingTasks();
      Object message;
      while ((message = owned.readOutbound()) != null) {
        try {
          check(message instanceof io.netty.buffer.ByteBuf bytes && bytes.isReadable(), "nonempty ordinary transport output");
          count++;
        } finally {
          io.netty.util.ReferenceCountUtil.release(message);
        }
      }
      Thread.sleep(5);
    }
    check(count == wanted && other.readOutbound() == null, "public handler delivered only to the sender");
    return count;
  }

  private static void selectedChat(Path out) throws Exception {
    try (var game = org.jfzr.game.GameContext.create(org.jfzr.config.ServerConfig.load());
        var db = game.database().open(); var sql = db.createStatement()) {
      int accounts;
      try (var existing = sql.executeQuery("SELECT count(*) FROM account")) {
        check(existing.next(), "staged account count");
        accounts = existing.getInt(1);
      }
      if (accounts == 0) {
        sql.execute("INSERT INTO account(id,login) VALUES(62101,'guide-a'),(62102,'guide-b')");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
            + "SELECT 2101,62101,0,'GuideOne',CAST(ClassType AS INTEGER),70 FROM ClassInfo WHERE Id='WARRIOR'");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
            + "SELECT 2102,62102,0,'GuideTwo',CAST(ClassType AS INTEGER),70 FROM ClassInfo WHERE Id='WARRIOR'");
      } else {
        try (var fixture = sql.executeQuery("SELECT count(*) FROM account WHERE "
            + "(id=62101 AND login='guide-a') OR (id=62102 AND login='guide-b')")) {
          check(accounts == 2 && fixture.next() && fixture.getInt(1) == 2, "only the existing private fixture may resume");
        }
      }
      var first = new io.netty.channel.embedded.EmbeddedChannel();
      var second = new io.netty.channel.embedded.EmbeddedChannel();
      try {
        var alice = selected(game, first, 2101, "guide-a");
        var bob = selected(game, second, 2102, "guide-b");
        var handler = new org.jfzr.handler.GameHandler(game);
        var listing = privateCommand(game, alice, second, "/build list", 2);
        check(listing.getFirst().contains("WARRIOR") && listing.getLast().contains("stock"), "native guide list");
        var stages = privateCommand(game, alice, second, "/build show stock", 4);
        check(stages.getFirst().contains("原表三阶段参考") && stages.getLast().contains("70"), "three real stages");
        var tracking = privateCommand(game, bob, first, "/build track", 3);
        check(tracking.getFirst().contains("仅已穿装备"), "selected equipment scope");
        var ratings = privateCommand(game, alice, second, "/coach HandShot 1 70 500 8", 6);
        check(ratings.getFirst().contains("HandShot") && ratings.getFirst().contains("不等于实战 DPS"),
            "selected panel, explicitly hypothetical target");
        check(ratings.get(1).contains("attack") && ratings.getLast().contains("cooldown"), "five marginals");
        Thread.sleep(5100); // Second pass uses the unchanged real chat rate limiter.
        int frames = publicHandlerFrames(handler, alice, second, "/build list", 2)
            + publicHandlerFrames(handler, alice, second, "/build show stock", 4)
            + publicHandlerFrames(handler, bob, first, "/build track", 3)
            + publicHandlerFrames(handler, alice, second, "/coach HandShot 1 70 500 8", 6);
        Path shelves = Path.of(System.getProperty("jfzr.guide.shelves"));
        check(Files.isRegularFile(shelves.resolve("character-2101.sqlite"))
            && Files.isRegularFile(shelves.resolve("character-2102.sqlite")), "private shelves separated");
        org.jfzr.economy.ChatSync.ensureSchema(game.database());
        try (var audit = sql.executeQuery("SELECT count(*) FROM chat_audit_log")) {
          check(audit.next() && audit.getLong(1) == 0, "private commands absent from ordinary public chat history");
        }
        var receipt = Map.of("selected_test_characters", 2, "ordinary_game_handler_commands", 4,
            "private_owned_frames", frames, "application_replies_checked", 15, "unintended_other_frames", 0, "verified_marginals", 5,
            "separate_reopened_shelves", false, "separate_shelf_files", true,
            "physical_3d_client", false);
        Files.writeString(out, AdminSupport.json(receipt), StandardOpenOption.CREATE_NEW);
        System.out.println("GUIDE_SELECTED_OK characters=2 commands=4 private_frames=15 other=0");
      } finally {
        first.finishAndReleaseAll();
        second.finishAndReleaseAll();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--selected-chat".equals(args[0])) {
      selectedChat(Path.of(args[1]));
      return;
    }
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
