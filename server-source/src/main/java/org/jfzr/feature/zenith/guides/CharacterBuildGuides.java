/* 【模块职责】受理本角色的私有职业攻略、装备追踪和原生技能收益诊断，不广播攻略命令。
 * 【上游入口与下游输出】普通聊天先确认已选角色；本类在同一工作线程读已登记原表，仅回给发起者。
 * 【线程模型与不变量】短队列、单所有者 SQLite；角色分别落盘，装备快照必须属于本角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】原聊天限长不变；手填敌人和单段期望不是实战 DPS。
 */
package org.jfzr.feature.zenith.guides;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.zenith.BuildCoachService;
import org.jfzr.feature.zenith.CommunityBuildGuideService;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterBuildGuides implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(CharacterBuildGuides.class);
  private static final List<String> HELP = List.of(
      "/build list | show [编号] | track | pin/like/unlike 编号",
      "/build export [编号] 仅回本人；长分享码可在本机攻略柜完整导入。",
      "/coach 技能 等级 目标等级 目标护甲 目标抗性（用当前角色的装备面板）");
  private final GameContext game;
  private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
      1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(24),
      Thread.ofPlatform().daemon(true).name("character-build-guides").factory()) {
        @Override protected void terminated() {
          closeCatalog();
        }
      };
  private StockBuildCatalog stock;
  private BuildCoachService coach;

  public CharacterBuildGuides(GameContext game) {
    this.game = game;
  }

  public static boolean matches(String raw) {
    if (raw == null) {
      return false;
    }
    String text = raw.strip();
    return text.equals("/build") || text.startsWith("/build ")
        || text.equals("/coach") || text.startsWith("/coach ");
  }

  public boolean submit(CharacterDao.Character owner, EquipmentSnapshot equipped,
      String text, Consumer<List<String>> reply) {
    if (owner == null || owner.id() <= 0) {
      return false;
    }
    try {
      worker.execute(() -> respond(owner, equipped, text, reply));
      return true;
    } catch (RejectedExecutionException busy) {
      return false;
    }
  }

  private void respond(CharacterDao.Character owner, EquipmentSnapshot gear,
      String text, Consumer<List<String>> reply) {
    List<String> lines;
    try {
      lines = command(owner, gear, text);
    } catch (IllegalArgumentException error) {
      lines = List.of("未执行：" + error.getMessage());
    } catch (Exception failure) {
      LOG.warn("Character guide operation did not complete", failure);
      lines = List.of("本机攻略目录或收藏柜不可用；本次操作未确认。");
    }
    reply.accept(lines.stream().map(CharacterBuildGuides::chatLine).toList());
  }

  private List<String> command(CharacterDao.Character owner, EquipmentSnapshot gear, String text)
      throws Exception {
    GuideDocument.require(owner != null && owner.id() > 0, "有效角色身份未就绪");
    if (text.equals("/build") || text.equals("/coach") || text.equals("/build help")) {
      return HELP;
    }
    String role = game.classCodeOf(owner.classId());
    String[] words = text.split(" +", 3);
    StockBuildCatalog book = catalog();
    if (words[0].equals("/coach")) {
      return diagnose(owner, gear, role, text, book);
    }
    String arg = words.length == 3 ? words[2] : "";
    Path directory = Path.of(System.getProperty("jfzr.guide.shelves",
        Path.of(System.getProperty("user.home"), ".local", "share", "kritika", "build-guides").toString()));
    Files.createDirectories(directory);
    Path privateFile = directory.resolve("character-" + owner.id() + ".sqlite");
    try (var shelf = new CommunityBuildGuideService(book, privateFile)) {
      shelf.ensureReference(role);
      return browse(shelf, role, words[1], arg, owner, gear);
    }
  }

  private StockBuildCatalog catalog() throws Exception {
    if (stock == null) {
      String file = System.getProperty("jfzr.guide.catalog", "");
      String digest = System.getProperty("jfzr.guide.sha256", "");
      GuideDocument.require(!file.isBlank() && !digest.isBlank(),
          "服主尚未配置从明文目录生成的攻略库和独立摘要。");
      stock = new StockBuildCatalog(Path.of(file), digest);
    }
    return stock;
  }

  private static List<String> browse(CommunityBuildGuideService shelf, String role, String verb,
      String arg, CharacterDao.Character owner, EquipmentSnapshot gear) throws Exception {
    return switch (verb) {
      case "list" -> listing(shelf, role, arg);
      case "pin" -> List.of("已置顶 " + shelf.pin(role, GuideDocument.safeId(arg)));
      case "like", "unlike" -> {
        shelf.toggleLike(role, GuideDocument.safeId(arg), owner.id(),
            verb.equals("like"), System.currentTimeMillis());
        yield List.of("已保存本角色的偏好：" + arg);
      }
      case "show" -> {
        var card = shelf.read(role, selected(shelf, role, arg));
        var lines = new ArrayList<String>();
        lines.add(role + " · " + card.title());
        for (var stage : card.stages()) {
          lines.add(stage.level() + " 级：" + stage.skills().stream().map(s -> s.id()).toList()
              + "；装备 " + stage.items());
        }
        yield lines;
      }
      case "track" -> track(shelf, role, owner, gear);
      case "export" -> shareLines(shelf.export(role, selected(shelf, role, arg)));
      case "import" -> List.of("已存入本角色攻略柜：" + shelf.importCode(role, arg));
      default -> HELP;
    };
  }

  private static List<String> listing(CommunityBuildGuideService shelf, String role, String arg)
      throws SQLException {
    var cards = shelf.list(role);
    int page = arg.isBlank() ? 1 : Integer.parseInt(arg);
    int pages = Math.max(1, (cards.size() + 4) / 5);
    GuideDocument.require(page >= 1 && page <= pages, "攻略页码超出范围");
    var lines = new ArrayList<String>();
    lines.add(role + " · 本角色攻略 " + page + "/" + pages);
    int start = (page - 1) * 5;
    for (var card : cards.subList(start, Math.min(start + 5, cards.size()))) {
      lines.add(card.get("id") + " · " + card.get("title")
          + (((Number) card.get("pinned")).intValue() == 1 ? "（置顶）" : ""));
    }
    return lines;
  }

  private static String selected(CommunityBuildGuideService shelf, String role, String arg)
      throws SQLException {
    return arg.isBlank() ? shelf.current(role) : GuideDocument.safeId(arg);
  }

  private static List<String> track(CommunityBuildGuideService shelf, String role,
      CharacterDao.Character owner, EquipmentSnapshot gear) throws SQLException {
    requireOwnedGear(owner, gear);
    var stages = shelf.read(role, shelf.current(role)).stages();
    var current = stages.stream().filter(stage -> stage.level() >= owner.level())
        .findFirst().orElse(stages.getLast());
    var worn = gear.items().stream().map(EquipmentSnapshot.Item::definitionId)
        .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
    return List.of("本角色 " + owner.level() + " 级；对照 " + current.level() + " 级阶段（仅已穿装备）",
        "已穿：" + current.items().stream().filter(worn::contains).toList(),
        "未穿：" + current.items().stream().filter(item -> !worn.contains(item)).toList());
  }

  private static List<String> shareLines(String code) {
    if (code.length() > 1536) {
      return List.of("这份分享码太长，请从本机攻略柜完整导出，不占用聊天窗口。");
    }
    var lines = new ArrayList<String>();
    lines.add("仅发本人；按序连接以下各段，不含序号。");
    for (int start = 0; start < code.length(); start += 96) {
      lines.add((start / 96 + 1) + ": " + code.substring(start, Math.min(code.length(), start + 96)));
    }
    return lines;
  }

  private List<String> diagnose(CharacterDao.Character owner, EquipmentSnapshot gear,
      String role, String text, StockBuildCatalog book) throws Exception {
    String[] words = text.split(" +");
    GuideDocument.require(words.length == 6, HELP.getLast());
    requireOwnedGear(owner, gear);
    int rank = Integer.parseInt(words[2]);
    int targetLevel = Integer.parseInt(words[3]);
    GuideDocument.require(targetLevel >= 1 && targetLevel <= 150, "目标等级须为 1–150");
    var skill = book.ability(role, words[1], rank, owner.level());
    String attr = skill.element().strip().split(" +")[0];
    var target = new DamageFormulaEngine.Actor(targetLevel, false, "NORMAL",
        Map.of("Armor", GuideCoachConsole.number(words[4]), "Resist_" + attr, GuideCoachConsole.number(words[5])));
    var panel = game.playerStatuses().calculate(role, owner.level(), gear);
    if (coach == null) {
      coach = new BuildCoachService(FormulaTables.load(Path.of(game.config().resourceRoot())));
    }
    var result = coach.selected(panel, owner.level(), target, skill, rank);
    var lines = new ArrayList<String>();
    lines.add(String.format(Locale.ROOT, "%s · 本角色面板对指定假想敌，单段期望 %.2f（不等于实战 DPS）",
        skill.id(), result.get("expected_single_hit")));
    var comparisons = (Map<?, ?>) result.get("marginals");
    for (String key : List.of("attack", "crit", "crit_damage", "element", "cooldown")) {
      var metric = (Map<?, ?>) comparisons.get(key);
      lines.add(String.format(Locale.ROOT, "%s：预期伤害变化 %+.4f", key, metric.get("expected_damage_difference")));
    }
    return lines;
  }

  private static void requireOwnedGear(CharacterDao.Character owner, EquipmentSnapshot gear) {
    GuideDocument.require(gear != null && gear.characterId() == owner.id(), "当前角色装备快照尚未就绪");
  }

  public static String chatLine(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(text.length());
    boolean lastWasReplaced = false;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      i += Character.charCount(cp);
      int type = Character.getType(cp);
      if (Character.isISOControl(cp)
          || type == Character.FORMAT
          || type == Character.SURROGATE
          || cp == 0x2028
          || cp == 0x2029) {
        if (!lastWasReplaced) {
          out.append(' ');
          lastWasReplaced = true;
        }
        continue;
      }
      lastWasReplaced = false;
      if (cp == '<') {
        out.append("&lt;");
      } else if (cp == '>') {
        out.append("&gt;");
      } else {
        out.appendCodePoint(cp);
      }
    }
    String clean = out.toString();
    if (clean.codePointCount(0, clean.length()) <= 115) {
      return clean;
    }
    return clean.substring(0, clean.offsetByCodePoints(0, 114)) + "…";
  }

  @Override public void close() {
    worker.shutdown();
    try {
      if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
        worker.shutdownNow();
      }
    } catch (InterruptedException interrupted) {
      worker.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  private void closeCatalog() {
    if (stock == null) {
      return;
    }
    try {
      stock.close();
    } catch (SQLException failure) {
      LOG.warn("Could not close the private guide catalog", failure);
    }
  }
}
