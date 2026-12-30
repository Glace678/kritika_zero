/* 【模块职责】只在环回端口检验合成用户的 TCP 帧、业务路由、SQLite 因果与拒绝出口。
 * 【上游入口与下游输出】Socket → FrameCodec → P12WaveRouter → 原生 S2C；逐帧输出合成十六进制回执。
 * 【线程模型与不变量】独立 Netty 事件循环和数据库；仅接受本测试已绑定的本地端口，不启动登录或游戏服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅限短期合成会话，输出不是实机、加密链或完整 GameHandler 的证据。
 */

package org.jfzr.feature;

import static org.jfzr.protocol.RoleListBuilder.wstr;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class ZenithSocialLoopback {
  private static final String EFFECT = "DoubleSlash_Increase_Skill_Damage";
  private static final long TARGET = 4294967337L;
  private static final int TIMEOUT_MS = 10000;
  private static final byte[] EMPTY = new byte[0];
  private final Database db;
  private final Socket socket;
  private final DataInputStream input;
  private int requests;
  private int replies;

  private ZenithSocialLoopback(Database db, Socket socket) throws IOException {
    this.db = db;
    this.socket = socket;
    this.input = new DataInputStream(socket.getInputStream());
  }

  private static void check(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static Packet decode(byte[] bytes, int length) {
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 0);
    var decoded = codec.tryDecode(bytes, length);
    check(decoded.consumed() == length && decoded.frame() != null, "frame decode");
    return decoded.frame();
  }

  private static final class Peer extends SimpleChannelInboundHandler<ByteBuf> {
    private final Database database;
    private final Session actor;
    private final AtomicReference<Throwable> failure;
    private final byte[] frame = new byte[FrameCodec.MAX_FRAME_U16];
    private int received;

    private Peer(Database database, Channel channel, AtomicReference<Throwable> failure) {
      this.database = database;
      this.failure = failure;
      actor = new Session("synthetic-loopback", channel, null);
      actor.characterId(301);
      actor.accountId(341L);
      actor.account("North");
      actor.playerSerial(8301);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext context, ByteBuf incoming) {
      while (incoming.isReadable()) {
        int target = received < FrameCodec.HEADER_LEN
            ? FrameCodec.HEADER_LEN : FrameCodec.peekTotalLength(frame);
        check(target >= FrameCodec.HEADER_LEN && target >= received, "invalid frame size");
        int chunk = Math.min(target - received, incoming.readableBytes());
        incoming.readBytes(frame, received, chunk);
        received += chunk;
        if (received >= FrameCodec.HEADER_LEN && received == FrameCodec.peekTotalLength(frame)) {
          Packet request = decode(frame, received);
          received = 0;
          check(P12WaveRouter.dispatch(database, actor, request, reply -> {
            byte[] bytes = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, reply.opcode(), reply.body());
            context.writeAndFlush(Unpooled.wrappedBuffer(bytes));
          }), "unrouted packet");
        }
      }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
      failure.compareAndSet(null, cause);
      context.close();
    }
  }

  private static void trace(String direction, int sequence, int opcode, byte[] frame) {
    String hex = HexFormat.of().formatHex(frame);
    System.out.printf("{\"direction\":\"%s\",\"sequence\":%d,\"opcode\":\"0x%04X\",\"wire\":\"%s\"}%n",
        direction, sequence, opcode, hex);
  }

  // 与仓内 P4 合成回环样本相同，仅构造本测试内的普通业务帧。
  static byte[] businessWire(int opcode, byte[] payload, int sequence) {
    switch (opcode) {
      case 0x136A, 0xDDCD, 0xD41F, 0xD2A3, 0x3BAC, 0xCE20 -> {
        byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
        body[payload.length] = (byte) sequence;
        byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
        int checksum = 0;
        for (int offset = 0; offset < frame.length - 2; offset++) {
          checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
          for (int bit = 0; bit < Byte.SIZE; bit++) {
            int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
            checksum = (checksum << 1 ^ polynomial) & 65535;
          }
        }
        body[payload.length + 1] = (byte) (checksum >>> 8);
        body[payload.length + 2] = (byte) checksum;
        return body;
      }
      default -> throw new IllegalArgumentException("outside the synthetic social cases");
    }
  }

  private void send(int opcode, byte[] payload) throws IOException {
    byte[] wire = businessWire(opcode, payload, requests);
    byte[] bytes = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, wire);
    socket.getOutputStream().write(bytes);
    trace("C2S", ++requests, opcode, bytes);
  }

  private Map<String, Object> exchange(int opcode, byte[] payload, boolean accepted) throws IOException {
    send(opcode, payload);
    byte[] header = new byte[FrameCodec.HEADER_LEN];
    input.readFully(header);
    int length = FrameCodec.peekTotalLength(header);
    check(length >= header.length, "response length");
    byte[] frame = java.util.Arrays.copyOf(header, length);
    input.readFully(frame, header.length, length - header.length);
    Packet reply = decode(frame, length);
    trace("S2C", ++replies, reply.opcode(), frame);
    var route = P12BinaryWireCodec.route(opcode);
    check(reply.opcode() == route.s2cOpcode(), "wrong reply or speculative response");
    var fields = P12BinaryWireCodec.decodeReply(route, reply.body());
    if (opcode != 0x136A) {
      check((((Number) fields.get("Result")).intValue() == 0) == accepted, "incorrect status");
    }
    return fields;
  }

  private int count(String sql) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      check(rows.next(), "missing SQL result");
      return rows.getInt(1);
    }
  }

  private void friends(P12WaveStateDao dao) throws Exception {
    var lookup = exchange(0xD41F, wstr("South"), true);
    check(((Number) lookup.get("TargetOidAccount")).longValue() == TARGET, "identity truncation");
    check(dao.loadFriendRelations(301).isEmpty(), "unexpected initial relation");
    exchange(0xD2A3, wstr("South"), false);
    check(dao.loadFriendRelations(301).isEmpty(), "absent OID created relation");
    exchange(0xD2A3, new PacketWriter().bytes(wstr("South")).u64(TARGET).toByteArray(), true);
    check(count("SELECT count(*) FROM p12_best_friend_relation WHERE character_id=301"
        + " AND target_login='South'") == 1, "missing relation");
    System.out.println("{\"op\":\"0xD2A3\",\"relations\":[0,0,1]}");
  }

  private void progression(P12WaveStateDao dao) throws Exception {
    exchange(0x3BAC, wstr(EFFECT), false);
    check(dao.loadProgressionLevel(301, "ability_level", 0) == 0, "unearned level");
    dao.upsertProgressionState(301, "ability_points", EFFECT, 1);
    exchange(0x3BAC, EMPTY, false);
    check(dao.loadProgressionLevel(301, "ability_points", -1) == 1, "empty effect charged");
    var effect = exchange(0x3BAC, wstr(EFFECT), true);
    check(((Number) effect.get("Level")).intValue() == 1, "wrong effective level");
    check(((Number) effect.get("AbilityPoint")).intValue() == 0, "wrong remaining points");
    exchange(0x3BAC, wstr(EFFECT), false);
    check(dao.loadProgressionLevel(301, "ability_points", -1) == 0, "point balance");
    check(dao.loadProgressionLevel(301, "ability:" + EFFECT, 0) == 1, "double charge");
    System.out.println("{\"op\":\"0x3BAC\",\"synthetic_grant\":1,\"remaining\":0,\"level\":1}");
  }

  private void unconfirmed() throws Exception {
    byte[] open = new PacketWriter().bytes(wstr("Idle")).u32(0).bytes(wstr(""))
        .bytes(wstr("RgCd01_St01")).toByteArray();
    var room = exchange(0xCE20, open, true);
    check(((Number) room.get("RoomNumber")).intValue() > 0, "no room");
    send(0xDDCD, EMPTY);
    send(0x136A, new PacketWriter().bytes(wstr("Frost")).bytes(wstr("Done")).toByteArray());
    send(0x136A, new PacketWriter().bytes(wstr("Wave")).bytes(wstr("Absent")).toByteArray());
    byte[] tutorial = new PacketWriter().bytes(wstr("Wave")).bytes(wstr("Done")).toByteArray();
    var known = exchange(0x136A, tutorial, true);
    check("Done".equals(known.get("TutorialId")) && "Wave".equals(known.get("PlayerId")), "tutorial");
    exchange(0xD41F, wstr("South"), true);
    P12WaveRouter.flushBatchEngine(db);
    check(count("SELECT hit_count FROM p12_wave_audit_log WHERE character_id=301 AND c2s_opcode=56781")
        == 1, "round not audited");
    check(count("SELECT hit_count FROM p12_wave_audit_log WHERE character_id=301 AND c2s_opcode=4970")
        == 3, "tutorial audit");
    check(count("SELECT count(*) FROM p12_autobattle_session WHERE character_id=301 AND clear_count=0")
        == 1, "false win");
    check(count("SELECT count(*) FROM character_tutorial_state WHERE character_id=301 AND tutorial_id='Done'")
        == 1, "tutorial lost");
    check(count("SELECT count(*) FROM character_tutorial_state") == 1, "tutorial invented");
  }

  private void verify() throws Exception {
    var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    friends(dao);
    progression(dao);
    unconfirmed();
    check(requests == 13 && replies == 10, "frame counts");
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "WAL error");
    check(count("SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign key error");
    System.out.printf("{\"transport\":\"loopback-framed\",\"c2s\":%d,\"s2c\":%d,"
        + "\"withheld\":%d,\"result\":\"PASS\"}%n", requests, replies, requests - replies);
  }

  private static void seed(Database database) throws Exception {
    database.applySchema();
    try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
      statement.execute("INSERT INTO account(id,login) VALUES(341,'North'),(4294967337,'South')");
      statement.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(301,341,0,'Wave',37),(302,4294967337,0,'Frost',49)");
      statement.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,"
          + "tutorial_id TEXT NOT NULL,PRIMARY KEY(character_id,tutorial_id))");
      statement.execute("INSERT INTO character_tutorial_state(character_id,tutorial_id) VALUES(301,'Done')");
    }
  }

  private static void exercise(Database database) throws Exception {
    InetAddress loopback = InetAddress.getLoopbackAddress();
    var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    var failure = new AtomicReference<Throwable>();
    try (Socket socket = new Socket()) {
      socket.bind(new InetSocketAddress(loopback, 0));
      var initializer = new ChannelInitializer<SocketChannel>() {
        @Override
        protected void initChannel(SocketChannel channel) {
          if (!channel.remoteAddress().equals(socket.getLocalSocketAddress())) {
            channel.close();
            return;
          }
          channel.pipeline().addLast(new Peer(database, channel, failure));
        }
      };
      Channel listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
          .childHandler(initializer).bind(loopback, 0).sync().channel();
      try {
        socket.connect(listener.localAddress(), TIMEOUT_MS);
        socket.setSoTimeout(TIMEOUT_MS);
        new ZenithSocialLoopback(database, socket).verify();
      } catch (Exception problem) {
        if (failure.get() != null) {
          throw new AssertionError("peer failed", failure.get());
        }
        throw problem;
      } finally {
        listener.close().sync();
      }
    } finally {
      group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
    }
    if (failure.get() != null) {
      throw new AssertionError("late peer failure", failure.get());
    }
  }

  public static void main(String[] args) throws Exception {
    boolean setRoot = false;
    if (System.getProperty("jfzr.resourceRoot") == null
        && System.getProperty("jfzr.resource.root") == null
        && !Files.isRegularFile(Path.of("../Resource/Common/Database/AutoBattleInfo.xml"))) {
      for (Path cand : java.util.List.of(Path.of("../../Resource"), Path.of("Resource"))) {
        if (Files.isRegularFile(cand.resolve("Common/Database/AutoBattleInfo.xml"))) {
          System.setProperty("jfzr.resourceRoot", cand.toAbsolutePath().normalize().toString());
          setRoot = true;
          break;
        }
      }
    }
    Path directory = Files.createTempDirectory("zenith-loopback-");
    Path path = directory.resolve("synthetic.db");
    try (Database database = new Database(path.toString())) {
      try {
        seed(database);
        exercise(database);
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      if (setRoot) {
        System.clearProperty("jfzr.resourceRoot");
      }
      Files.deleteIfExists(path);
      Files.deleteIfExists(Path.of(path + "-wal"));
      Files.deleteIfExists(Path.of(path + "-shm"));
      Files.deleteIfExists(directory);
    }
  }
}
