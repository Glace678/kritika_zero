/*
 * 【模块职责】保存单次入口内用于组装角色、外观及原帧的上下文。
 * 【上游入口与下游输出】GameHandler 与 GatewayHandler 都使用 forSession；GuildSync 登记本次外观投影。
 * 【线程模型与不变量】上下文绑定线程并随 Scope 恢复；线程切换不能继承上一次请求数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改作用域或外观字段时跑 Phase8PlayabilityRegression 并复验登录选角。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class GameBatch {
  private static final ThreadLocal<GameBatch.Request> CURRENT = new ThreadLocal<>();

  private GameBatch() {}

  public static GameBatch.Scope forSession(GameContext gameContext, Session inputPrevious) {
    GameBatch.Request currentRequest = CURRENT.get();
    CURRENT.set(
        new GameBatch.Request(
            Objects.requireNonNull(gameContext),
            Objects.requireNonNull(inputPrevious),
            new ServerFrameCatalog(gameContext),
            new java.util.HashMap<>()));
    return new GameBatch.Scope(currentRequest);
  }

  /** Registered only by the authoritative role snapshot. Lives solely in the current request. */
  public static void registerWardrobe(GameContext ctx, long cid) {
    var currentRequest = CURRENT.get();
    if (currentRequest == null
        || currentRequest.context() != ctx
        || org.jfzr.feature.SoloGuildProgress.catalog(ctx.database()) == null) {
      return;
    }

    var items = org.jfzr.feature.Phase3Gear.worn(ctx.database(), cid);
    if (items.isEmpty()) {
      currentRequest
          .wardrobe()
          .values()
          .removeIf(inputWardrobe -> inputWardrobe.character() == cid);
      return;
    }
    var ch = ctx.characters().findById(cid);
    if (ch != null) {
      currentRequest.wardrobe().put(ch.name(), new RoleListBuilder.Wardrobe(cid, items));
    }
  }

  static byte[] appearance(int op, byte[] body) {
    if (op != 48117 && op != 16326 && op != 56648 && op != 7641 && op != 24299) {
      return body;
    }

    var currentRequest = CURRENT.get();
    if (currentRequest == null || currentRequest.wardrobe().isEmpty()) {
      return body;
    }

    return RoleListBuilder.withWardrobe(
        currentRequest.context(), currentRequest.wardrobe(), op, body);
  }

  static GameContext context() {
    return request().context;
  }

  static Session session() {
    return request().session;
  }

  private static GameBatch.Request request() {
    GameBatch.Request currentRequest = CURRENT.get();
    if (currentRequest == null) {
      throw new IllegalStateException("Frame operations require an active server/session scope");
    } else {
      return currentRequest;
    }
  }

  public static List<GameBatch.Frame> load() {
    GameBatch.Request currentRequest = request();
    ServerFrameCatalog serverFrameCatalog =
        currentRequest.catalog.readOnlyBurst(currentRequest.session);
    ArrayList entries = new ArrayList();

    for (ServerFrameCatalog.Definition definition : ServerFrameCatalog.metadata()) {
      int currentOpcode = definition.opcode();
      if (currentOpcode != 36249
          && currentOpcode != 40805
          && currentOpcode != 7641
          && currentOpcode != 39432) {
        GameBatch.Frame frame =
            serverFrameCatalog.frame(currentRequest.session, definition.referenceId());
        if (frame != null) {
          entries.add(frame);
        }
      }
    }

    return List.copyOf(entries);
  }

  public static List<GameBatch.Frame> all() {
    return new ArrayList<>(load());
  }

  public static GameBatch.Frame byIdx(int byIdxIndex) {
    GameBatch.Request currentRequest = request();
    return ServerFrameCatalog.opcodeAt(byIdxIndex) < 0
        ? byOpcode(byIdxIndex)
        : currentRequest.catalog.frame(currentRequest.session, byIdxIndex);
  }

  public static GameBatch.Frame byOpcode(int byOpcodeIndex) {
    GameBatch.Request currentRequest = request();
    Packet packet = currentRequest.catalog.packet(currentRequest.session, byOpcodeIndex);
    if (packet == null) {
      return null;
    } else {
      int number = Indices.BY_OPCODE.getOrDefault(byOpcodeIndex, 0);
      return new GameBatch.Frame(number, byOpcodeIndex, packet.body(), "server business protocol");
    }
  }

  private static final class Indices {
    static final java.util.Map<Integer, Integer> BY_OPCODE = build();

    static java.util.Map<Integer, Integer> build() {
      var lookup = new java.util.HashMap<Integer, Integer>();
      for (var definition : ServerFrameCatalog.metadata()) {
        lookup.putIfAbsent(definition.opcode(), definition.referenceId());
      }
      return java.util.Map.copyOf(lookup);
    }
  }

  public static record Frame(int idx, int opcode, byte[] body, String name) {
    public String opcodeHex() {
      return "0x" + Integer.toHexString(this.opcode).toUpperCase();
    }
  }

  private static record Request(
      GameContext context,
      Session session,
      ServerFrameCatalog catalog,
      java.util.Map<String, RoleListBuilder.Wardrobe> wardrobe) {}

  public static final class Scope implements AutoCloseable {
    private final GameBatch.Request previous;

    private Scope(GameBatch.Request inputPrevious) {
      this.previous = inputPrevious;
    }

    @Override
    public void close() {
      if (this.previous == null) {
        GameBatch.CURRENT.remove();
      } else {
        GameBatch.CURRENT.set(this.previous);
      }
    }
  }
}
