// 【模块职责】将普通聊天限制在合法本地范围内并转义文本。
// 【上游入口与下游输出】经济路由传入已选角色与文本，Delivery 仅向同村庄或同房间发送。
// 【线程模型与不变量】共享限频桶受同步约束；发送者名称和范围来自服务器会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】改格式须复核转义、重复限频和跨房间隔离，不扩展为私聊权限。

package org.jfzr.economy;

import java.time.Duration;
import java.util.*;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Scope and flood control for ordinary chat. No global, cross-room, whisper or impersonation path.
 */
public final class ChatSync {
  public interface Delivery {
    void send(Session peer, String senderName, String safePlainText);
  }

  private record ScopeKey(boolean town, String area, Object room) {}

  private static final long WINDOW = Duration.ofSeconds(5).toNanos();
  private static final Map<GameContext, Map<Integer, ArrayDeque<Long>>> BUCKETS =
      new WeakHashMap<>();

  static ScopeKey scope(Session clientSession) {
    if (clientSession == null
        || clientSession.stage() != Stage.GAME
        || clientSession.playerSerial() == 0
        || clientSession.account().isEmpty()
        || clientSession.characterId() <= 0
        || clientSession.currentStage() == null
        || clientSession.currentStage().isBlank()
        || !clientSession.channel().isActive()) {
      return null;
    }

    return clientSession.villageEntry()
        ? new ScopeKey(true, clientSession.currentStage(), null)
        : new ScopeKey(false, clientSession.currentStage(), clientSession.stageRoom());
  }

  public static String plain(String text) {
    if (text == null || text.length() > 480) {
      throw new IllegalArgumentException("Chat is too long");
    }

    String value = text.strip();
    int n = value.codePointCount(0, value.length());
    if (n == 0
        || n > 120
        || value
            .codePoints()
            .anyMatch(
                c ->
                    Character.isISOControl(c)
                        || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.SURROGATE
                        || c == 0x2028
                        || c == 0x2029)) {
      throw new IllegalArgumentException("Invalid chat text");
    }

    // A GFx rich-text receiver must never interpret player-provided markup.
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static synchronized boolean allow(GameContext ctx, int role, long now) {
    var map = BUCKETS.computeIfAbsent(ctx, gameContext -> new HashMap<>());
    var arrayDeque = map.get(role);
    if (arrayDeque == null) {
      if (map.size() >= 512) {
        map.values()
            .removeIf(
                inputArrayDeque ->
                    inputArrayDeque.isEmpty() || now - inputArrayDeque.peekLast() >= WINDOW);
      }
      if (map.size() >= 512) {
        return false;
      }
      arrayDeque = new ArrayDeque<>();
      map.put(role, arrayDeque);
    }
    while (!arrayDeque.isEmpty() && now - arrayDeque.peekFirst() >= WINDOW) {
      arrayDeque.removeFirst();
    }
    if (arrayDeque.size() >= 4) {
      return false;
    }
    arrayDeque.addLast(now);
    return true;
  }

  public static int broadcast(GameContext ctx, Session sender, String raw, Delivery out) {
    Objects.requireNonNull(out);
    ScopeKey expected = scope(sender);
    if (expected == null) {
      return 0;
    }

    String message = plain(raw);
    int owner = sender.characterId();
    if (!allow(ctx, owner, System.nanoTime())) {
      return 0;
    }

    var selected = ctx.characters().findById(owner);
    var role =
        selected == null
            ? null
            : ctx.characters().findByLoginAndName(sender.account(), selected.name());
    if (role == null || role.id() != owner) {
      return 0;
    }

    // The established scope, throttle and server-selected ownership checks above stay unchanged.
    if (message.equals("/perf") || message.equals("/perf report")) {
      Runnable self = () -> {
        if (sender.characterId() != owner || !expected.equals(scope(sender))) {
          return;
        }
        out.send(sender, "PERF", "本会话：收帧 " + sender.receivedFrames()
            + "；收字节 " + sender.receivedBytes() + "；发字节 " + sender.sentBytes()
            + "。服务器不代报此设备的 GPU 或输入到光子延迟。");
      };
      if (sender.channel().eventLoop().inEventLoop()) {
        self.run();
      }
      else {
        sender.channel().eventLoop().execute(self);
      }
      return 1;
    }
    if (message.equals("/room") || message.startsWith("/room ")) {
      var view = ctx.roomInvites().act(owner, message, stage -> !ctx.stageInfos().sectors(stage).isEmpty(), System.nanoTime());
      Runnable deliver = () -> {
        if (sender.characterId() != owner || !expected.equals(scope(sender))) {
          return;
        }
        for (String row : view.chatLines()) {
          out.send(sender, "ROOM", plain(row));
        }
      };
      if (sender.channel().eventLoop().inEventLoop()) {
        deliver.run();
      }
      else {
        sender.channel().eventLoop().execute(deliver);
      }
      return 1;
    }
    String display = plain(role.name());
    int scheduled = 0;
    for (var peer : ctx.sessions().byStage(Stage.GAME)) {
      if (!expected.equals(scope(peer))) {
        continue;
      }

      int recipient = peer.characterId();
      scheduled++;
      Runnable deliver =
          () -> {
            if (sender.characterId() == owner
                && peer.characterId() == recipient
                && expected.equals(scope(sender))
                && expected.equals(scope(peer))) {
              out.send(peer, display, message);
            }
          };
      if (peer.channel().eventLoop().inEventLoop()) {
        deliver.run();
      } else {
        peer.channel().eventLoop().execute(deliver);
      }
    }
    return scheduled;
  }

  private ChatSync() {}
}
