/*
 * 【模块职责】经真实 GameHandler 的原生查询路由核对两名独立合成角色的世界领主空态。
 * 【上游入口与下游输出】仅启用嵌入频道和带私有标志的新建库；保留响应摘要、耗时和协议负对照。
 * 【线程模型与不变量】每冷进程新建资源缓存；排队不授权开赛或创建账本，选角失败无响应。
 * 【安全修改指南（供人类与轻量 AI 阅读）】绝不使用真存档、伪造授权状态、做外网协议探针或改正常校验尾。
 */
package org.jfzr.world.zenithboss;

import static org.jfzr.world.zenithboss.WorldBossCatalogRegression.need;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class WorldBossQueryRegression {
  private static final int INF = 0xc356;
  private static final int REWARD = 0x4bb9;
  private static final int WEEKLY = 0xa135;
  private final GameContext context;
  private final GameHandler handler;
  private final List<String> evidence = new ArrayList<>();
  private final MessageDigest digest;

  private WorldBossQueryRegression(GameContext context) throws Exception {
    this.context = context;
    handler = new GameHandler(context);
    digest = MessageDigest.getInstance("SHA-256");
  }

  public static void main(String[] args) throws Exception {
    var config = ServerConfig.load();
    verifyFixture(config);
    try (var context = GameContext.create(config)) {
      var trial = new WorldBossQueryRegression(context);
      trial.run(Path.of(args[0]));
    }
  }

  private static void verifyFixture(ServerConfig config) throws Exception {
    Path db = Path.of(config.databasePath()).toAbsolutePath().normalize();
    need(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "Test must use correct checksums");
    need(db.getFileName().toString().equals("boss-fixture.sqlite") && Files.isRegularFile(db)
        && !Files.isSymbolicLink(db) && db.getParent().toRealPath().equals(Path.of(".").toRealPath()),
        "Not a new isolated fixture");
    try (var sql = DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=ro&immutable=1");
        var statement = sql.createStatement();
        var result = statement.executeQuery("SELECT allowed FROM worldboss_isolated_fixture")) {
      need(result.next() && result.getInt(1) == 1 && !result.next(), "Not an empty private workspace");
    }
  }

  private void run(Path output) throws Exception {
    var socketA = new EmbeddedChannel();
    var socketB = new EmbeddedChannel();
    try {
      var first = peer(socketA, "boss-fixture-a");
      var second = peer(socketB, "boss-fixture-b");
      var before = counts();
      need(first.characterId() != second.characterId(), "Fixture roles overlap");
      for (int iteration = 0; iteration < 16; iteration++) {
        confirmed(INF, first, Phase8EconomyCodec.worldBossInfoEmpty(), "info");
        confirmed(REWARD, second, Phase8EconomyCodec.worldBossRewardEmpty(), "sync", (byte) (iteration % 2));
      }
      rollup(first);
      controls(first, second);
      var now = Instant.parse("2026-12-19T13:45:00Z");
      var ready = awaitCatalog(now);
      need(ready.disposition() == WorldBossQueries.Disposition.SCHEDULED_NOT_AUTHORIZED,
          "The actual production router did not bind the CN catalog");
      need(counts().equals(before), "Read-only routes modified game state");
      Files.write(output, evidence, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
      System.out.println("BOSS_ROUTES pid=" + ProcessHandle.current().pid() + " checks=" + evidence.size()
          + " static_schedule=true active_permission=false mail_mutations=0");
    } finally {
      socketB.finishAndReleaseAll();
      socketA.finishAndReleaseAll();
    }
  }

  private Session peer(EmbeddedChannel channel, String login) {
    var session = new Session("boss-route-fixture", channel, Stage.GAME);
    long owner = context.accounts().findOrCreate(login, "").id();
    session.account(login);
    session.accountId(owner);
    var role = context.characters().create(owner, 0, login.endsWith("-a") ? "试首领甲" : "试首领乙", 1);
    need(role != null, "Cannot create synthetic role");
    var valid = context.characters().findByLoginAndName(login, role.name());
    need(valid != null && valid.id() == role.id(), "Unexpected ownership");
    session.selectCharacter(valid);
    session.playerSerial(Math.toIntExact(valid.id()));
    session.villageEntry(true);
    return session;
  }

  private List<Integer> counts() throws Exception {
    try (var db = context.database().open(); var sql = db.createStatement()) {
      var results = new ArrayList<Integer>();
      for (String name : List.of("account", "game_character", "track2_mail", "p4_mail_delivery")) {
        try (var rows = sql.executeQuery("SELECT count(*) FROM " + name)) {
          need(rows.next(), "Missing fixture table");
          results.add(rows.getInt(1));
        }
      }
      return results;
    }
  }

  private WorldBossQueries.ReadView awaitCatalog(Instant now) throws InterruptedException {
    var view = WorldBossQueries.readView(context, now);
    for (int spin = 0; view.disposition() == WorldBossQueries.Disposition.LOADING && spin < 600; spin++) {
      Thread.sleep(5);
      view = WorldBossQueries.readView(context, now);
    }
    return view;
  }

  private void rollup(Session session) {
    byte[] value = {1, 0, 0};
    var out = invoke(session, checked(WEEKLY, value));
    check(out, "weekly");
    var body = out.getFirst().body();
    need(out.getFirst().opcode() == 0xcd04 && body.length == 12, "Weekly DPS route changed");
    var reader = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    need(Short.toUnsignedInt(reader.getShort()) == 47281 && Short.toUnsignedInt(reader.getShort()) == 45978,
        "Verified weekly pair tag changed");
    need(reader.getInt() == 1 && reader.getInt() == 1, "Unexpected weekly synthetic winner");
    evidence.add("weekly\t" + HexFormat.of().formatHex(digest.digest(body)));
  }

  private void confirmed(int opcode, Session session, Packet baseline, String tag, byte... data) {
    long start = System.nanoTime();
    List<Packet> out = invoke(session, checked(opcode, data));
    long elapsed = System.nanoTime() - start;
    check(out, tag);
    Packet packet = out.getFirst();
    need(packet.opcode() == baseline.opcode() && Arrays.equals(packet.body(), baseline.body()),
        "Inactive native serialization changed");
    var nativeFields = NativeStructuredCodec.decode(packet.opcode(), packet.body()).values();
    if (opcode == INF) {
      need(((Number) nativeFields.get("Hp")).longValue() == 0 && !nativeFields.containsKey("Hit"),
          "Invented info");
    } else {
      need(packet.body().length == 18 && packet.body()[16] == 0 && packet.body()[17] == 0, "Invented reward");
    }
    evidence.add(tag + "\t" + elapsed + "\t" + HexFormat.of().formatHex(digest.digest(packet.body())));
  }

  private static void check(List<Packet> values, String what) {
    need(values.size() == 1, what + " emitted an unexpected packet count: " + values.size());
  }

  private void controls(Session first, Session second) {
    Packet damaged = checked(INF, new byte[0]);
    damaged.body()[2] ^= 1;
    invalid(first, damaged, "bad_checksum");
    invalid(second, checked(REWARD, new byte[] {2}), "not_boolean");
    invalid(first, checked(INF, new byte[] {0}), "too_long");
    invalid(second, checked(REWARD, new byte[0]), "too_short");

    var socket = new EmbeddedChannel();
    try {
      var noRole = new Session("boss-no-role", socket, Stage.GAME);
      noRole.account(first.account());
      noRole.accountId(first.accountId());
      invalid(noRole, checked(INF, new byte[0]), "no_owned_role");
    } finally {
      socket.finishAndReleaseAll();
    }
  }

  private void invalid(Session session, Packet request, String tag) {
    need(invoke(session, request).isEmpty(), "Rejected world boss request emitted a frame: " + tag);
    evidence.add("rejected\t" + tag);
  }

  private List<Packet> invoke(Session session, Packet uplink) {
    handler.onPacket(session, uplink);
    var out = new ArrayList<Packet>();
    var channel = (EmbeddedChannel) session.channel();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "Partial native frame");
        byte[] body = new byte[length - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static Packet checked(int opcode, byte[] payload) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int check = 0;
    for (byte data : input.array()) {
      check ^= (data & 255) << 8;
      for (int index = 0; index < 8; index++) {
        int poly = (check & 32768) == 0 ? 0 : 0x8005;
        check = ((check << 1) ^ poly) & 65535;
      }
    }
    body.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, body.array());
  }
}
