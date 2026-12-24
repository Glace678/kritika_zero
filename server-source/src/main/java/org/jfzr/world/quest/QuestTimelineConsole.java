// 【模块职责】在已有任务检查器提供只读字幕查看，不将原始台词写入日志或自动化回执。
// 【上游入口与下游输出】用户显式选任务、阶段、职业和 zh-Hans；只在真实终端逐条显示已验证字幕。
// 【线程模型与不变量】同步无监控、无导出文件、无游戏套接字；跳过只退出本地查看。
// 【安全修改指南】保留宽松输出之前的严格全表校对；非交互模式只允许无正文检查。

package org.jfzr.world.quest;

import java.io.Console;
import java.io.PrintStream;
import java.nio.file.Path;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.When;

final class QuestTimelineConsole {
  private QuestTimelineConsole() {}

  static boolean handle(String[] args, Console console, PrintStream report) throws Exception {
    if (args.length == 2 && "list-recorded-cinematics".equals(args[0])) {
      var rows = QuestCinematicRecording.selections(Path.of(args[1]));
      for (var cue : rows) {
        report.printf(
            "quest=%s script=%s class=%s sourceVerification=required%n",
            cue.quest(), cue.script(), cue.profession());
      }
      return true;
    }
    if (args.length > 0 && "play-single-cinematic".equals(args[0])) {
      requireTerminal(console);
      if ((args.length != 9 && args.length != 10) || !"zh-Hans".equals(args[8])) {
        throw new IllegalArgumentException("Expected the private recorded cinematic inputs");
      }
      String quest = args.length == 10 ? args[9] : null;
      var cue = QuestCinematicRecording.selection(Path.of(args[7]), quest);
      if (!timedRoute(cue)) {
        throw new IllegalArgumentException("Only reviewed single cinematics are supported");
      }
      var verified = timeline(recordedArgs(args, cue));
      if (!cue.quest().equals(verified.quest()) || !cue.script().equals(verified.script())) {
        throw new IllegalArgumentException(
            "Recorded cue does not match the verified source script");
      }
      playSingle(console, verified);
      return true;
    }
    if ((args.length == 9 || args.length == 10)
        && ("check-recorded-cinematic".equals(args[0])
            || "view-recorded-cinematic".equals(args[0]))) {
      String quest = args.length == 10 ? args[9] : null;
      var cue = QuestCinematicRecording.selection(Path.of(args[7]), quest);
      if (!timedRoute(cue)) {
        showReadingOrder(args, cue, console, report);
      } else {
        showSelection(recordedArgs(args, cue), console, report, cue.script());
      }
      return true;
    }
    if (args.length > 0 && "check-cinematic-reading".equals(args[0])) {
      checkCatalogReading(args, report);
      return true;
    }
    if (args.length == 0
        || !("check-cinematic".equals(args[0]) || "view-cinematic".equals(args[0]))) {
      return false;
    }
    if (args.length != 15) {
      throw new IllegalArgumentException(
          "Expected resources, trusted digests and an exact cinematic event");
    }
    showSelection(args, console, report, null);
    return true;
  }

  private static void showSelection(
      String[] args, Console console, PrintStream report, String recordedScript) throws Exception {
    boolean play = "view-cinematic".equals(args[0]);
    if (play && console == null) {
      throw new IllegalArgumentException(
          "View requires a private interactive console; use check-cinematic");
    }
    var timeline = timeline(args);
    if (recordedScript != null && !recordedScript.equals(timeline.script())) {
      throw new IllegalArgumentException("Recorded cue does not match the verified source script");
    }
    if (play) {
      show(console, timeline);
    } else {
      report.printf(
          "quest=%s script=%s language=%s cues=%d startMs=%d endMs=%d readOnlyPreview=true%n",
          timeline.quest(),
          timeline.script(),
          timeline.language(),
          timeline.subtitles().size(),
          timeline.subtitles().getFirst().startMs(),
          timeline.subtitles().getLast().endMs());
    }
  }

  private static void showReadingOrder(
      String[] args, QuestCinematicRecording.Selection cue, Console console, PrintStream report)
      throws Exception {
    boolean play = "view-recorded-cinematic".equals(args[0]);
    if (play && console == null) {
      throw new IllegalArgumentException("View requires a private interactive console");
    }
    var event = new Event(cue.quest(), When.COMPLETED, "", "", "", "");
    var reading = reading(args, event, cue.profession(), args[8], cue.script());
    if (play) {
      showReading(console, reading.rows());
    } else {
      reportReading(report, event, args[8], reading, true);
    }
  }

  private static void checkCatalogReading(String[] args, PrintStream report) throws Exception {
    if (args.length != 15) {
      throw new IllegalArgumentException(
          "Expected resources, trusted digests and an exact cinematic event");
    }
    var event =
        new Event(
            args[7],
            When.valueOf(args[8]),
            empty(args[9]),
            empty(args[10]),
            empty(args[11]),
            empty(args[12]));
    reportReading(report, event, args[14], reading(args, event, args[13], args[14], null), false);
  }

  private record Reading(String script, java.util.List<QuestCinematicTimeline.ReadingCue> rows) {}

  private static Reading reading(
      String[] args, Event event, String profession, String language, String recordedScript)
      throws Exception {
    Path resource = Path.of(args[1]);
    var trust = new QuestReferenceIndex.Trust(args[3], args[4], args[5]);
    var snapshot =
        new QuestReferenceIndex()
            .load(resource.resolve("Common/Database"), Path.of(args[2]), trust);
    String script = QuestCinematicTimeline.verifiedScript(snapshot, event, language);
    if (recordedScript != null && !recordedScript.equals(script)) {
      throw new IllegalArgumentException("Recorded cue does not match the verified source script");
    }
    var localized = QuestLocalePreview.open(snapshot.scenes(), resource, args[6]);
    return new Reading(
        script,
        QuestCinematicTimeline.readingCues(
            snapshot.scenes(), localized, event, profession, script));
  }

  private static void reportReading(
      PrintStream report, Event event, String language, Reading reading, boolean recorded) {
    report.printf(
        "quest=%s script=%s language=%s cues=%d%n",
        event.quest(), reading.script(), language, reading.rows().size());
    report.printf(
        "readOnlyPreview=true authoredOrder=true nativeTiming=false recorded=%b%n", recorded);
    for (var row : reading.rows()) {
      report.printf(
          "lane=%d authoredDurationMs=%d authoredSeconds=%s removeDialogs=%s%n",
          row.lane(),
          Math.round(row.authoredSeconds() * 1000.0),
          row.authoredSeconds(),
          row.removals());
    }
  }

  private static void showReading(
      Console console, java.util.List<QuestCinematicTimeline.ReadingCue> rows) {
    if (rows.stream()
        .anyMatch(row -> !safeTerminalText(row.speaker()) || !safeTerminalText(row.text()))) {
      throw new IllegalArgumentException("Unsupported terminal text");
    }
    console.printf("原始对白顺序，仅供手动阅读，不表示原版播放时序。%n");
    for (var row : rows) {
      console.printf(
          "[原槽位 %d；原行时长 %s 秒；原移除字段 %s]%n", row.lane(), row.authoredSeconds(), row.removals());
      if (!row.speaker().isEmpty()) {
        console.printf("%s%n", row.speaker());
      }
      console.printf("%s%n", row.text());
      String input = console.readLine("回车查看下一行，输入 q 退出本地预览：");
      if (input == null || "q".equalsIgnoreCase(input.strip())) {
        return;
      }
    }
  }

  private static String[] recordedArgs(String[] args, QuestCinematicRecording.Selection cue) {
    String command = args[0].replace("-recorded", "");
    return new String[] {
      command,
      args[1],
      args[2],
      args[3],
      args[4],
      args[5],
      args[6],
      cue.quest(),
      "COMPLETED",
      "-",
      "-",
      "-",
      "-",
      cue.profession(),
      args[8]
    };
  }

  private static QuestCinematicTimeline.Timeline timeline(String[] args) throws Exception {
    Path resource = Path.of(args[1]);
    var trust = new QuestReferenceIndex.Trust(args[3], args[4], args[5]);
    var snapshot =
        new QuestReferenceIndex()
            .load(resource.resolve("Common/Database"), Path.of(args[2]), trust);
    var localized = QuestLocalePreview.open(snapshot.scenes(), resource, args[6]);
    var event =
        new Event(
            args[7],
            When.valueOf(args[8]),
            empty(args[9]),
            empty(args[10]),
            empty(args[11]),
            empty(args[12]));
    return QuestCinematicTimeline.project(snapshot, localized, event, args[13], args[14]);
  }

  private static void requireTerminal(Console console) {
    String terminal = System.getenv("TERM");
    if (console == null
        || terminal == null
        || !terminal.matches("(xterm|screen|tmux)(-[A-Za-z0-9]+)*")) {
      throw new IllegalArgumentException(
          "Playback requires a private compatible interactive terminal");
    }
  }

  private static boolean timedRoute(QuestCinematicRecording.Selection cue) {
    return switch (cue.quest()) {
      case "Information_001_Uh" ->
          "CD_Ep02Stage03_004".equals(cue.script()) && "F_WARRIOR".equals(cue.profession());
      case "Ep02Stage06_007_SIDECHARACTER4_Uh" ->
          "CD_Ep03Stage01_002".equals(cue.script()) && "SIDECHARACTER4".equals(cue.profession());
      default -> false;
    };
  }

  private static void playSingle(Console console, QuestCinematicTimeline.Timeline timeline)
      throws InterruptedException {
    requireTerminal(console);
    if (!"zh-Hans".equals(timeline.language()) || timeline.subtitles().size() != 1) {
      throw new IllegalArgumentException("Unsupported single cinematic");
    }
    var cue = timeline.subtitles().getFirst();
    if (cue.startMs() != 0
        || cue.endMs() != 4000
        || !safeTerminalText(cue.speaker())
        || !safeTerminalText(cue.text())) {
      throw new IllegalArgumentException("Unsupported cue timing or terminal text");
    }
    var screen = new PrivateScreen(console);
    var cleanup = new Thread(screen::close, "clear-private-cinematic");
    Runtime runtime = Runtime.getRuntime();
    runtime.addShutdownHook(cleanup);
    try {
      if (screen.open(cue)) {
        Thread.sleep(cue.endMs());
      }
    } finally {
      screen.close();
      removeCleanup(runtime, cleanup);
    }
  }

  private static void removeCleanup(Runtime runtime, Thread cleanup) {
    try {
      runtime.removeShutdownHook(cleanup);
    } catch (IllegalStateException shuttingDown) {
      System.getLogger(QuestTimelineConsole.class.getName())
          .log(
              System.Logger.Level.DEBUG,
              "Quest display cleanup is already scheduled during JVM shutdown",
              shuttingDown);
    }
  }

  private static boolean safeTerminalText(String text) {
    return text.codePoints().noneMatch(Character::isISOControl);
  }

  private static final class PrivateScreen {
    private final Console console;
    private boolean opened;
    private boolean closed;

    PrivateScreen(Console console) {
      this.console = console;
    }

    synchronized boolean open(QuestCinematicTimeline.Subtitle cue) {
      if (opened || closed) {
        return false;
      }
      opened = true;
      console.printf("\033[?1049h\033[2J\033[H%s%n%s%n", cue.speaker(), cue.text());
      console.flush();
      return true;
    }

    synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      if (opened) {
        console.printf("\033[2J\033[H\033[?1049l");
        console.flush();
      }
    }
  }

  private static String empty(String text) {
    return "-".equals(text) ? "" : text;
  }

  private static void show(Console console, QuestCinematicTimeline.Timeline timeline) {
    for (var subtitle : timeline.subtitles()) {
      console.printf("[%d–%d ms]%n", subtitle.startMs(), subtitle.endMs());
      if (!subtitle.speaker().isEmpty()) {
        console.printf("%s%n", subtitle.speaker());
      }
      console.printf("%s%n", subtitle.text());
      String input = console.readLine("回车查看下一行，输入 q 退出本地预览：");
      if (input == null || "q".equalsIgnoreCase(input.strip())) {
        return;
      }
    }
  }
}
