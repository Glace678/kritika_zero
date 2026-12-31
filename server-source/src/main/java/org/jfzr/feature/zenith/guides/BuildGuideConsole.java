// 【模块职责】让机主用正常本机入口输入 /build 的列举、创建、分享、收藏、置顶与高亮命令。
// 【上下游】行动只落当前机主选择的攻略柜；原始身份、角色区服和玩家行情不进入分享。
// 【不变量】不打开网络、原客户端、其他玩家或管理后台；参考与实测最优始终分开。
// 【修改指南】保留单行 JSON 回执；后续游戏内接线仍要复用原本会话所有权，不能改协议上限。
package org.jfzr.feature.zenith.guides;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.zenith.*;

public final class BuildGuideConsole {
  private final CommunityBuildGuideService shelf;
  private final String role;
  private GuideCoachConsole coach;

  public BuildGuideConsole(CommunityBuildGuideService shelf, String role) throws SQLException {
    this.shelf = shelf;
    this.role = role;
    shelf.ensureReference(role);
  }

  public Object command(String line) throws SQLException, IOException {
    GuideDocument.require(line != null && line.length() < 24500, "command too long");
    String trimmed = line.strip();
    if (trimmed.startsWith("/coach ")) {
      GuideDocument.require(coach != null, "supply verified ordinary formula resources for /coach");
      return coach.evaluate(role, trimmed);
    }
    String[] w = trimmed.split(" +", 3);
    GuideDocument.require(w.length >= 2 && w[0].equals("/build"), "expected /build command");
    String arg = w.length == 3 ? w[2] : "";
    return switch (w[1]) {
      case "list" -> shelf.list(role);
      case "pin" -> shelf.pin(role, GuideDocument.safeId(arg));
      case "like" -> shelf.like(role, GuideDocument.safeId(arg), true);
      case "unlike" -> shelf.like(role, GuideDocument.safeId(arg), false);
      case "import" -> shelf.importCode(role, arg);
      case "create" -> shelf.save(role, arg);
      case "show" -> shelf.read(role, selected(arg)).canonical();
      case "export" -> shelf.export(role, selected(arg));
      case "track" -> highlight(arg);
      default -> throw new IllegalArgumentException("unknown guide operation");
    };
  }

  private String selected(String input) throws SQLException {
    return input.isEmpty() ? shelf.current(role) : GuideDocument.safeId(input);
  }

  private Object highlight(String args) throws SQLException {
    String[] fields = args.split(" +");
    int level = Integer.parseInt(fields[0]);
    GuideDocument.require(
        level >= 1 && level <= 150 && fields.length <= 49, "supply level and observed item IDs");
    Set<String> owned = new HashSet<>();
    for (int n = 1; n < fields.length; n++) {
      owned.add(GuideDocument.safeId(fields[n]));
    }
    var stages = shelf.read(role, shelf.current(role)).stages();
    var current = stages.getLast();
    for (var step : stages) {
      if (level <= step.level()) {
        current = step;
        break;
      }
    }
    var matched = current.items().stream().filter(owned::contains).toList();
    var waiting = current.items().stream().filter(id -> !owned.contains(id)).toList();
    return Map.of(
        "checkpoint_level",
        current.level(),
        "typed_as_owned",
        matched,
        "listed_not_reported",
        waiting,
        "skills",
        current.skills().stream().map(p -> List.of(p.id(), p.rank())).toList(),
        "imprints",
        current.imprints(),
        "sets",
        current.sets());
  }

  private void readCommands(BufferedReader input, PrintWriter output) throws IOException {
    for (String line; (line = input.readLine()) != null; ) {
      try {
        output.println(AdminSupport.json(Map.of("ok", true, "result", command(line))));
      } catch (IllegalArgumentException | IOException | SQLException error) {
        output.println(
            AdminSupport.json(Map.of("ok", false, "error", String.valueOf(error.getMessage()))));
      }
    }
  }

  // Windows launches Java argv through the active code page; child-only environment entries
  // reach Java as Unicode. This keeps a private shelf outside the current locale representable.
  private static String[] desktopArguments(String mode) {
    var env = System.getenv();
    String book = env.get("KRITIKA_GUIDE_BOOK");
    String digest = env.get("KRITIKA_GUIDE_DIGEST");
    if (mode.equals("--desktop-roles")) {
      return new String[] {"--roles", book, digest};
    }
    GuideDocument.require(mode.equals("--desktop-command"), "unknown native guide operation");
    return new String[] {book, digest, env.get("KRITIKA_GUIDE_SHELF"),
        env.get("KRITIKA_GUIDE_ROLE"), env.get("KRITIKA_GUIDE_RESOURCE")};
  }

  private static PrintWriter writer(Console terminal) {
    if (terminal != null) {
      return terminal.writer();
    }
    return new PrintWriter(System.out, true, StandardCharsets.UTF_8);
  }

  public static void main(String[] args) throws Exception {
    Console terminal = System.console();
    PrintWriter output = writer(terminal);
    if (terminal != null) {
      execute(args, terminal, output);
      return;
    }
    // A child library can log to stdout while opening SQLite. Keep such diagnostics visible on
    // stderr; the captured writer is the only owner of the redirected JSON-lines stream.
    PrintStream original = System.out;
    try {
      System.setOut(System.err);
      execute(args, null, output);
    } finally {
      System.setOut(original);
    }
  }

  private static void execute(String[] args, Console terminal, PrintWriter output)
      throws Exception {
    if (args.length == 1 && args[0].startsWith("--desktop-")) {
      args = desktopArguments(args[0]);
    }
    if (args.length == 3 && args[0].equals("--roles")) {
      try (var book = ZenithPillarHub.openRegisteredBuildBook(Path.of(args[1]), args[2])) {
        output.println(AdminSupport.json(Map.of("ok", true, "result", book.roles())));
      }
      return;
    }
    GuideDocument.require(
        args.length == 4 || args.length == 5,
        "BuildGuideConsole REGISTERED_CATALOG SHA256 PRIVATE_SHELF CLASS [FORMULA_RESOURCE]");
    Reader source =
        terminal == null ? new InputStreamReader(System.in, StandardCharsets.UTF_8) : terminal.reader();
    try (var book = ZenithPillarHub.openRegisteredBuildBook(Path.of(args[0]), args[1]);
        var shelf = new CommunityBuildGuideService(book, Path.of(args[2]));
        var input = new BufferedReader(source)) {
      var interactive = new BuildGuideConsole(shelf, args[3]);
      if (args.length == 5) {
        interactive.coach = new GuideCoachConsole(
            book, new BuildCoachService(org.jfzr.combat.FormulaTables.load(Path.of(args[4]))));
      }
      interactive.readCommands(input, output);
    }
  }
}
