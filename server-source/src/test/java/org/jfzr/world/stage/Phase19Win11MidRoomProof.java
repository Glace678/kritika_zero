// 【职责】证明房间防瞬移校验后的移动上报能够触发中段 LocationEffect 波次并拦截瞬移/重放。
// 【入口】由本机 Win11 回归运行；使用临时空目录和真实 Netty LocalChannel，不触碰玩家存档。
// 【不变量】只接受移动信用允许的步进坐标，同一位置事件最多触发一次，超速瞬移与 NaN 均被拒绝。
// 【复核】随全部 Phase19 证明测试一起运行，并与完整服务器冷编同步验证。
package org.jfzr.world.stage;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase19Win11MidRoomProof {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError(msg);
    }
  }

  private static Packet movePacket(int serial, float x, float y, float z) {
    byte[] body = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(serial).putFloat(x).putFloat(y).putFloat(z).putInt(0).array();
    return new Packet(43186, body);
  }

  private static String stageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="MidRoomStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors><item type="Apple::Sdb::Sector"><Id value="Sector01"/>
        <SectorPath value="/Test"/><SectorCenterPosition value="(0,5,0)"/>
        <Locations><item type="Apple::Sdb::SectorInfo::Location">
        <Id value="MidZone"/><Position value="(50,0)"/><Range value="(20,20)"/>
        </item></Locations>
        <SectorSpecificEvents><item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
        <Id value="MidZone"/><Condition><SpecificConditionType value="ENTER_LOCATION"/>
        <LocationConditions><item><Position value="(50,0)"/><Range value="(20,20)"/>
        <UserCount value="1"/></item></LocationConditions><MonsterCount value="0"/></Condition>
        <Achieve><CreateMonsterInfos>
        <item><NpcId value="MidMob"/><Position value="(52,0)"/><Direction value="(1,0,0)"/></item>
        </CreateMonsterInfos></Achieve></item></SectorSpecificEvents>
        </item></Sectors></item></Stage></allm>
        """;
  }

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]);
    Path res = root.resolve("res");
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/MidRoom.xml"), stageXml());
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/MidRoom.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/MidMob.xml"),
        "<allm><Npc><item><Id value=\"MidMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
    NpcClassifier.bindResourceRoot(res.toString());
    WaveSpawner.bindResourceRoot(res.toString());
    runNetty(root.resolve("mid.db"), res);
  }

  private static void runNetty(Path dbPath, Path res) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", res.toString());
    var cfg = ServerConfig.load();
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      seedDb(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var ctx = ctor.newInstance(cfg, db);
      var group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var srvGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var addr = new LocalAddress("p19-midroom-proof");
      try {
        var srv = new ServerBootstrap().group(srvGroup).channel(LocalServerChannel.class)
            .childHandler(new ChannelInitializer<LocalChannel>() {
              @Override protected void initChannel(LocalChannel ch) {}
            }).bind(addr).sync().channel();
        var ch = new Bootstrap().group(group).channel(LocalChannel.class)
            .handler(new ChannelInitializer<LocalChannel>() {
              @Override protected void initChannel(LocalChannel c) {}
            }).connect(addr).sync().channel();
        var err = new AtomicReference<Throwable>();
        var done = new CountDownLatch(1);
        ch.eventLoop().execute(() -> {
          try {
            verifyOnOwner(ctx, ch);
          } catch (Throwable t) {
            err.set(t);
          } finally {
            done.countDown();
          }
        });
        check(done.await(8, TimeUnit.SECONDS), "timed out");
        if (err.get() != null) {
          throw new AssertionError(err.get());
        }
        ch.close().sync();
        srv.close().sync();
      } finally {
        group.shutdownGracefully().sync();
        srvGroup.shutdownGracefully().sync();
      }
    }
    System.out.println("PASS mid-room LocationEffect: teleport rejected, valid walk triggers once, NaN rejected");
  }

  private static void seedDb(Database db) throws Exception {
    try (var c = db.open(); var s = c.createStatement()) {
      s.execute("CREATE TABLE StageInfo(row_id INT, Id TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT)");
      s.execute("INSERT INTO StageInfo VALUES(1,'MidRoomStage','Sector01','(0,0)','')");
      s.execute("CREATE TABLE Sector(row_id INT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorPath TEXT, SectorCenterPosition TEXT)");
      s.execute("INSERT INTO Sector VALUES(10,'StageInfo','1','0','Sector01','/Test','(0,5,0)')");
      s.execute("CREATE TABLE SectorSpecificEventInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, Id TEXT, Condition_SpecificConditionType TEXT)");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(30,'Sector','10','MidZone','ENTER_LOCATION')");
      s.execute("CREATE TABLE LocationConditionInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      s.execute("INSERT INTO LocationConditionInfo VALUES(20,'SectorSpecificEventInfo','30','(50,0)','(20,20)','1')");
      s.execute("CREATE TABLE CreateMonsterInfo(row_id INT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(40,'SectorSpecificEventInfo','30','0','MidMob','(52,0)','(1,0,0)','')");
      s.execute("CREATE TABLE Npc(row_id INT, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel INT, Level INT, AiScript TEXT, HpGaugeLine TEXT)");
      s.execute("INSERT INTO Npc VALUES(1,'','MidMob','MONSTER','NORMAL','NORMAL','false',0,1,'AI_Monster','1')");
      s.execute("CREATE TABLE npc_vital_default(npc_id TEXT, hit_counter REAL, absolute_hp REAL, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO npc_vital_default VALUES('MidMob',0,500,1,0)");
    }
  }

  private static void verifyOnOwner(GameContext ctx, io.netty.channel.Channel ch) {
    var session = new Session("midroom", ch, Stage.GAME);
    session.characterId(7);
    session.playerSerial(771);
    session.identityFrameSent(true);
    session.currentStage("MidRoomStage");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("mid-run-1");
    session.scenePosition(new float[]{0f, 5f, 0f});
    session.sceneDirection(new float[]{1f, 0f, 0f});
    var room = session.stageRoom();
    room.combat().setCurrentSector(session, "Sector01");
    byte[] id = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(771).array();
    room.combat().noteFrame(session, 0, 0x1DD9, id);
    room.waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    check(room.waves().serverLanding(ctx, session) == 0, "spawn outside zone must not fire");
    check(room.combat().observeMotion(session, movePacket(771, 5000f, 5f, 0f)) == null, "teleport must be rejected");
    var walked = room.combat().observeMotion(session, movePacket(771, 50f, 5f, 0f));
    check(walked != null, "valid walk into zone must be accepted");
    check(room.waves().onValidatedPosition(ctx, session, walked.x(), walked.z()) == 1, "mid-room location must fire");
    check(room.waves().onValidatedPosition(ctx, session, walked.x(), walked.z()) == 0, "must fire only once");
    check(room.waves().onValidatedPosition(ctx, session, Double.NaN, 0) == 0, "NaN must be rejected");
  }
}
