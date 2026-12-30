// 【模块职责】以本机 JFR 项记录一项已核对剧情的完成提示，不记录人物或翻译正文。
// 【上游入口与下游输出】普通 QuestSync 成功且新收据已提交；独立只读检查器只用作剧情索引。
// 【线程模型与不变量】无网络、无额外写库、无文件路径或进程派发；JFR 默认禁用。
// 【安全修改指南】保留本机选角与明确拥有者条件；旧记录、批量交付和未知角色不发事件。

package org.jfzr.world.quest;

import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.consumer.RecordingFile;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestCinematicRecording implements QuestCinematicSink {
  public static final String EVENT_TYPE = "org.jfzr.QuestCinematicCue";
  public static final QuestCinematicRecording INSTANCE = new QuestCinematicRecording();
  private static final Set<String> LOOPBACK_BINDS = Set.of("127.0.0.1", "::1");
  private static final long MAX_RECORDING = 16L << 20;
  private static final int MAX_EVENTS = 50_000;

  private QuestCinematicRecording() {}

  @Name(EVENT_TYPE)
  @Enabled(false)
  @StackTrace(false)
  static final class Cue extends Event {
    String quest;
    String phase;
    String profession;
    String script;
  }

  @Override
  public void emit(QuestCinematicSink.Context ctx, QuestCinematicDispatcher.DispatchCue dispatchCue) {
    if (!Boolean.getBoolean("jfzr.p14.questLocalCues") || ctx == null || !ctx.fresh() || dispatchCue == null) {
      return;
    }
    Cue cue = new Cue();
    if (!cue.isEnabled() || !scope(ctx.gameContext(), ctx.session(), ctx.character())) {
      return;
    }
    cue.quest = dispatchCue.questId();
    cue.phase = dispatchCue.phase().name();
    cue.profession = dispatchCue.profession();
    cue.script = dispatchCue.scriptId();
    cue.commit();
  }

  public static void completed(GameContext context, Session session, CharacterDao.Character role,
      String quest, boolean fresh) {
    QuestCinematicDispatcher.shared().dispatchCompleted(context, session, role, quest, fresh);
  }

  private static boolean scope(GameContext context, Session session, CharacterDao.Character role) {
    String owner = System.getProperty("jfzr.p14.questLocalCueOwner", "");
    if (context == null || session == null || owner.isBlank() || !owner.equals(session.account())
        || session.accountId() <= 0 || role == null || session.accountId() != role.accountId()
        || session.characterId() != role.id()
        || !LOOPBACK_BINDS.contains(context.config().bindAddress())) {
      return false;
    }
    var channel = session.channel();
    if (channel == null || !channel.isActive() || !channel.eventLoop().inEventLoop()) {
      return false;
    }
    SocketAddress local = channel.localAddress();
    SocketAddress peer = channel.remoteAddress();
    if (channel instanceof LocalChannel) {
      return Boolean.getBoolean("jfzr.p14.questLocalCueTestChannel")
          && local instanceof LocalAddress && peer instanceof LocalAddress;
    }
    return loopback(local) && loopback(peer);
  }

  private static boolean loopback(SocketAddress address) {
    return address instanceof InetSocketAddress endpoint && endpoint.getAddress() != null
        && endpoint.getAddress().isLoopbackAddress();
  }

  record Selection(String quest, String script, String profession) {}

  static Selection selection(Path file) throws Exception {
    return selection(file, null);
  }

  static Selection selection(Path file, String quest) throws Exception {
    if (quest != null && quest.isBlank()) {
      throw new IllegalArgumentException("Unknown private cinematic task");
    }
    List<Selection> rows = selections(file);
    if (quest != null) {
      return rows.stream().filter(row -> quest.equals(row.quest())).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("Requested cue is absent from recording"));
    }
    if (rows.size() != 1) {
      throw new IllegalArgumentException("Select a task from the private cinematic list");
    }
    return rows.getFirst();
  }

  static List<Selection> selections(Path file) throws Exception {
    Path expected = file.toAbsolutePath().normalize();
    if (!Files.isRegularFile(expected, LinkOption.NOFOLLOW_LINKS)
        || !expected.toRealPath().equals(expected) || Files.size(expected) > MAX_RECORDING) {
      throw new IllegalArgumentException("Expected a small private JFR recording");
    }
    try (var recording = new RecordingFile(expected)) {
      return find(recording);
    }
  }

  private static List<Selection> find(RecordingFile recording) throws Exception {
    var found = new LinkedHashMap<String, Selection>();
    int count = 0;
    while (recording.hasMoreEvents() && count < MAX_EVENTS) {
      var row = recording.readEvent();
      count++;
      if (!EVENT_TYPE.equals(row.getEventType().getName())) {
        continue;
      }
      String quest = row.getString("quest");
      String phase = row.getString("phase");
      String profession = row.getString("profession");
      String script = row.getString("script");
      if (!validCueIdentity(quest, phase, profession, script)) {
        throw new IllegalArgumentException("Invalid private cinematic cue identity");
      }
      var selection = new Selection(quest, script, profession);
      if (found.putIfAbsent(quest, selection) != null) {
        throw new IllegalArgumentException("Duplicate cinematic task in recording");
      }
    }
    if (found.isEmpty() || recording.hasMoreEvents()) {
      throw new IllegalArgumentException("Missing cue or recording exceeds event limit");
    }
    return List.copyOf(found.values());
  }

  private static boolean validCueIdentity(String quest, String phase, String profession, String script) {
    if (quest == null || quest.isBlank() || script == null || script.isBlank()
        || profession == null || phase == null || phase.isBlank()) {
      return false;
    }
    try {
      QuestSceneIndex.When.valueOf(phase);
      return true;
    } catch (IllegalArgumentException invalidPhase) {
      return false;
    }
  }
}
