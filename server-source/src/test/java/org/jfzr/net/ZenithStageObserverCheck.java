// 【模块职责】用本地 Netty 通道核对阶段回调、字节计数、引用释放与断开清理。
// 【上游入口与下游输出】使用新建目录中的只含静态数据的测试副本，直接驱动生产处理器及断开失败对照。
// 【线程模型与不变量】每次仅一条事件循环；不打开对外端口、不接收真实账号或玩家数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】不把局部回归当作客户端实机结果；新增阶段必须列出订阅边界。
package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.handler.StageHandler;
import org.jfzr.handler.WorldStatusHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithStageObserverCheck {
  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  public static void main(String[] args) throws Exception {
    Path destination = Files.createDirectory(Path.of(args[0]).toAbsolutePath()).toRealPath();
    Path file = destination.resolve("isolated.sqlite");
    Path resources = Path.of(args[1]).toRealPath();
    Path seed = Path.of(args[2]).toRealPath();
    check(Files.isRegularFile(seed), "static catalogue required");
    String expected = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a";
    check(Files.getFileStore(destination).getUsableSpace() > Files.size(seed) + (800L << 20), "free space");
    check(hash(seed).equals(expected), "not the reviewed static catalogue");
    // 输入文件本身是只读的，按流复制到不存在的新文件，不继承只读权限位。
    try (var input = Files.newInputStream(seed)) {
      Files.copy(input, file);
    }
    check(Files.isWritable(file), "new isolated file is not writable");
    check(hash(file).equals(expected) && !Files.isSameFile(file, seed), "independent copy");
    System.setProperty("jfzr.db.path", file.toString());
    System.setProperty("jfzr.resource.root", resources.toString());
    System.setProperty("jfzr.resourceRoot", resources.toString());
    System.setProperty("jfzr.frame.mode", "dump");
    var config = ServerConfig.load();
    check(Path.of(config.databasePath()).equals(file) && file.toRealPath().equals(file), "require a new fixture");
    try (var ctx = GameContext.create(config)) {
      check(ctx.frameCodec().mode() == FrameCodec.Mode.DUMP, "diagnostic mode");
      ordinary(ctx, new WorldStatusHandler(ctx), true, false);
      ordinary(ctx, new GatewayHandler(ctx), true, true);
      ordinary(ctx, new GameHandler(ctx), false, true);
      closeAfterFailure(ctx);
    }
    check(hash(seed).equals(expected), "input changed");
    System.out.println("3 production stages, exact counts, no retained input, cleanup after failure");
  }

  private static String hash(Path path) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[64 * 1024];
    try (var in = Files.newInputStream(path)) {
      for (int count; (count = in.read(buffer)) != -1; ) {
        digest.update(buffer, 0, count);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void ordinary(GameContext ctx, StageHandler handler, boolean raw, boolean close) {
    check((handler instanceof StageHandler.RawObserver) == raw, "raw subscription");
    check((handler instanceof StageHandler.DisconnectObserver) == close, "disconnect subscription");
    var inbound = new ConnectionHandler(ctx, handler.stage(), handler);
    var channel = new EmbeddedChannel(inbound);
    try {
      check(ctx.sessions().size() == 1, "registration");
      var session = ctx.sessions().all().iterator().next();
      send(channel, 0);
      send(channel, 5);
      send(channel, 17);
      check(session.receivedBytes() == 22, "counted more than once");
      check(channel.isActive(), "unexpected close");
    } finally {
      channel.finishAndReleaseAll();
    }
    check(ctx.sessions().size() == 0, "registration leaked");
  }

  private static void send(EmbeddedChannel channel, int count) {
    ByteBuf source = Unpooled.buffer(32).writeZero(count);
    source.retain();
    try {
      channel.writeInbound(source);
      check(source.readableBytes() == 0, "not consumed");
      check(source.refCnt() == 1, "unbalanced buffer reference");
    } finally {
      source.release();
    }
  }

  private static void closeAfterFailure(GameContext ctx) {
    var probe = new CloseProbe();
    var inbound = new ConnectionHandler(ctx, probe.stage(), probe);
    var channel = new EmbeddedChannel(inbound);
    try {
      send(channel, 7);
      check(probe.rawBytes == 7, "wrong raw size");
      var context = channel.pipeline().context(inbound);
      try {
        inbound.channelInactive(context);
        throw new AssertionError("cleanup fault disappeared");
      } catch (IllegalStateException expected) {
        check("cleanup probe".equals(expected.getMessage()), "wrong exception");
      }
      check(ctx.sessions().size() == 0, "cleanup failure leaked owner");
      inbound.channelInactive(context);
    } finally {
      channel.finishAndReleaseAll();
    }
    check(probe.closed == 1, "duplicate local cleanup");
  }

  private static final class CloseProbe implements StageHandler.RawObserver, StageHandler.DisconnectObserver {
    private Session opened;
    private int closed;
    private int rawBytes;

    @Override
    public Stage stage() {
      return Stage.WORLD_STATUS;
    }

    @Override
    public void onConnect(Session session) {
      opened = session;
    }

    @Override
    public void onRawData(Session session, byte[] payload, int count) {
      check(session == opened && count == payload.length, "raw owner or size");
      rawBytes += count;
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      throw new AssertionError("decoded packet in dump mode");
    }

    @Override
    public void onDisconnect(Session session) {
      check(session == opened, "disconnect owner");
      closed++;
      throw new IllegalStateException("cleanup probe");
    }
  }
}
