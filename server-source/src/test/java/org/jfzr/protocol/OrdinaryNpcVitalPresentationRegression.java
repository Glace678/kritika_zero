// 【职责】在全新自有隔离数据库用真实最大生命读取和初始/显式怪物展示回写验证满血精度。
// 【输入输出】原有已校验零玩家静态投影、仅本测试创建的 NPC 静态行和自造展示帧。
// 【不变量】已满血必须仍满血、部分生命沿用原公式、输入帧不改、无配置不猜值。
// 【复核】不打开真实玩家库，不监听网络，不启动原版客户端。
package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.dao.NpcVitalDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class OrdinaryNpcVitalPresentationRegression {
  private static final String NPC = "CP344OwnedNpcVitalFixture";
  private static final long MAXIMUM = 1_000_008L;
  private static final long OLD_MAXIMUM = 1_000_017_000_136L;

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static void fixture(GameContext context) throws Exception {
    try (Connection connection = context.database().open();
         var npc = connection.prepareStatement("INSERT INTO Npc(src_file,_parent_type,Id,RaceId,ClassType,"
             + "Rank,Ignorable,DeltaLevel,Level) VALUES('owned-cp344','','" + NPC
             + "','Ordinary','Ordinary','NORMAL','true','0','1')");
         var vital = connection.prepareStatement("INSERT INTO npc_vital_default"
             + "(npc_id,hit_counter,absolute_hp,hp_rate,little_hp,source) VALUES(?,NULL,?,1,0,'owned-cp344')")) {
      require(npc.executeUpdate() == 1, "one exclusively synthetic static NPC row");
      vital.setString(1, NPC);
      vital.setLong(2, MAXIMUM);
      require(vital.executeUpdate() == 1, "one exclusively synthetic static vital row");
    }
    var dao = new NpcVitalDao(context.database());
    require(dao.maximum(NPC, "Owned").orElseThrow() == MAXIMUM, "exact authoritative SQLite HP");
  }

  private static Packet indexed(long oldCurrent, long oldMaximum) {
    var data = new NpcSpawnCodec.CreatePopInfoNpc(0, 100, 90, 7, -1, oldMaximum, oldCurrent,
        null, NpcSpawnCodec.Buffs.empty(), Map.of());
    return new Packet(63236, NpcSpawnCodec.encode(data));
  }

  private static Packet explicit(String npc, long oldCurrent, long oldMaximum) {
    var actor = NpcSpawnCodec.wave(npc, "OwnedIdle", 100, 0, 1, 2, 0, 1, 0,
        oldMaximum, 1, 1, 1);
    byte[] bytes = NpcSpawnCodec.encode(actor);
    PacketReader reader = new PacketReader(bytes);
    for (int index = 0; index < 4; index++) {
      QuestCodec.readString(reader);
    }
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(reader.position() + 16, oldCurrent);
    return new Packet(27988, bytes);
  }

  private static long actual(GameContext context, Session session, Packet source) {
    byte[] before = source.body().clone();
    Packet result = NpcVitalSync.rewrite(context, session, source);
    require(Arrays.equals(before, source.body()) && result != source && result.opcode() == source.opcode(),
        "original ordinary packet must stay unchanged");
    if (source.opcode() == 63236) {
      var decoded = NpcSpawnCodec.decodeCreatePopInfoNpc(result.body()).value();
      require(decoded.maxHp() == MAXIMUM && decoded.serial() == 100 && decoded.index() == 0,
          "indexed packet only HP field changes");
      return decoded.hp();
    }
    var decoded = NpcSpawnCodec.decodeCreateNpc(result.body()).value();
    require(decoded.maxHp() == MAXIMUM && decoded.npcId().equals(NPC) && decoded.serial() == 100,
        "explicit packet only HP field changes");
    return decoded.hp();
  }

  private static void checked(GameContext context) throws Exception {
    fixture(context);
    var session = new Session("owned-vital-display", null, Stage.GAME);
    session.villageEntry(false);
    session.currentStage("Owned");
    session.baseNpcIds(List.of(NPC));
    long indexedFull = actual(context, session, indexed(OLD_MAXIMUM, OLD_MAXIMUM));
    long explicitFull = actual(context, session, explicit(NPC, OLD_MAXIMUM, OLD_MAXIMUM));
    long half = OLD_MAXIMUM / 2;
    long previousPartial = (long) ((double) MAXIMUM * (double) half / (double) OLD_MAXIMUM);
    require(actual(context, session, indexed(half, OLD_MAXIMUM)) == previousPartial
        && actual(context, session, explicit(NPC, half, OLD_MAXIMUM)) == previousPartial,
        "partial historical ratio stays unchanged");
    require(actual(context, session, indexed(0, OLD_MAXIMUM)) == 0
        && actual(context, session, explicit(NPC, 0, OLD_MAXIMUM)) == 0,
        "zero HP stays zero");
    require(actual(context, session, indexed(0, 0)) == MAXIMUM, "historical absent maximum semantics");
    Packet unknown = explicit("CP344NoSuchNpc", 100, 100);
    require(NpcVitalSync.rewrite(context, session, unknown) == unknown, "unknown NPC does not guess");
    Packet shortFrame = new Packet(63236, new byte[20]);
    require(NpcVitalSync.rewrite(context, session, shortFrame) == shortFrame, "short indexed guard");
    session.villageEntry(true);
    require(NpcVitalSync.rewrite(context, session, unknown) == unknown, "village guard");
    System.out.println("OWNED_NPC_VITAL ordinary indexedFull=" + indexedFull + " explicitFull="
        + explicitFull + " maximum=" + MAXIMUM + " unchangedPartialAndGuards=true");
    require(indexedFull == MAXIMUM && explicitFull == MAXIMUM, "Full NPC HP must stay exactly full");
  }

  public static void main(String[] args) throws Exception {
    ServerConfig config = ServerConfig.load();
    Path path = Path.of(config.databasePath()).toAbsolutePath().normalize();
    if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)
        || !path.getFileName().toString().equals("npc-vital-isolated.sqlite")
        || !path.getParent().toRealPath().equals(Path.of(".").toRealPath())) {
      throw new IllegalArgumentException("Run only on an exclusive ordinary fixture");
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
         var query = db.createStatement();
         var rows = query.executeQuery("SELECT allow_local FROM npc_vital_isolated_fixture")) {
      require(rows.next() && rows.getInt(1) == 1 && !rows.next(), "not a private synthetic fixture");
    }
    try (var context = GameContext.create(config)) {
      checked(context);
    }
  }
}
