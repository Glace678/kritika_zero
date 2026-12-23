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
    GuideDocument.require(line.length() < 24500, "command too long");
    if (line.startsWith("/coach ")) {
      GuideDocument.require(coach != null, "supply verified ordinary formula resources for /coach");
      return coach.evaluate(role, line);
    }
    String[] w = line.strip().split(" +", 3);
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

  public static void main(String[] args) throws Exception {
    GuideDocument.require(
        (args.length == 4 || args.length == 5),
        "BuildGuideConsole REGISTERED_CATALOG SHA256 PRIVATE_SHELF CLASS [FORMULA_RESOURCE]");
    // Windows terminal text follows its actual console encoding; a redirected pipe is UTF-8 JSONL.
    Console terminal = System.console();
    Reader source = terminal == null ? new InputStreamReader(System.in, StandardCharsets.UTF_8) : terminal.reader();
    PrintWriter output = terminal == null ? new PrintWriter(System.out, true, StandardCharsets.UTF_8) : terminal.writer();
    try (var book = ZenithPillarHub.openRegisteredBuildBook(Path.of(args[0]), args[1]);
        var shelf = new CommunityBuildGuideService(book, Path.of(args[2]));
        var input = new BufferedReader(source)) {
      var c = new BuildGuideConsole(shelf, args[3]);
      if (args.length == 5) {
        c.coach =
            new GuideCoachConsole(
                book, new BuildCoachService(org.jfzr.combat.FormulaTables.load(Path.of(args[4]))));
      }
      c.readCommands(input, output);
    }
  }
}
