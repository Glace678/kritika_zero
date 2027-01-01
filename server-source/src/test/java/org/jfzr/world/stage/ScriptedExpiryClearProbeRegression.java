/* 【模块职责】在真实 Netty 事件循环和 GameHandler 下验证脚本对象到期补探清场与双路径派发。
 * 【上游入口与下游输出】自写临时关卡与动作库；捕获出站 0x3D5E/0x43D1/0xBA2A 帧并核对状态。
 * 【线程模型与不变量】真实 LocalChannel 事件循环单写；验证普通/领主/多波次/换区隔离与在线无锁探测。
 * 【安全修改指南（供人类与轻量 AI 阅读）】结束时清理静态分发器与临时目录，不碰真实库与生产资产。
 */

package org.jfzr.world.stage;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ScriptedExpiryClearProbeRegression {
  private static final String STAGE = "ExpiryProbeStage";
  private static final String ORD_SECTOR = "Sector01";
  private static final String MULTI_SECTOR = "Sector02";
  private static final String BOSS_SECTOR = "Sector03";
  private static final String MOB = "HostileGrunt";
  private static final String BOSS = "StageBossMob";
  private static final String TIMER_A = "TimerGateObjA";
  private static final String TIMER_B = "TimerGateObjB";
  private static final int OP_SECTOR_CLEAR = 0x3D5E;
  private static final int OP_ENABLE_GATE = 0x43D1;
  private static final int OP_STAGE_CLEAR = StageSettlementCodec.CLEAR;
  private static final int PLAYER_SERIAL = 7001;

  private ScriptedExpiryClearProbeRegression() {}

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void waitUntil(BooleanSupplier check, long timeoutMs, String failure) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (System.nanoTime() < deadline) {
      if (check.getAsBoolean()) {
        return;
      }
      Thread.sleep(15);
    }
    need(check.getAsBoolean(), failure);
  }

  private static long countOpcode(List<Integer> opcodes, int opcode) {
    return opcodes.stream().filter(op -> op == opcode).count();
  }

  private static void writeStageFiles(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Path formulaDir = resources.resolve("Common/Script/Formula");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.createDirectories(formulaDir);
    try (var luaFiles = Files.list(Path.of("resource-minimal/Common/Script/Formula"))) {
      for (Path lua : luaFiles.toList()) {
        Files.copy(lua, formulaDir.resolve(lua.getFileName()));
      }
    }
    Files.writeString(dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MAX_HP\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("Stage/ExpiryProbeStage.xml"), stageXml());
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/ExpiryProbeStage.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("ActionList.xml"),
        "<allm><ActionList>"
            + "<item type=\"resource\" value=\"/Database/Action/TimerGateObjA.xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Action/TimerGateObjB.xml\"/>"
            + "</ActionList></allm>");
    Files.writeString(dbDir.resolve("NpcList/ExpiryProbeNpcs.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"" + MOB + "\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"" + BOSS + "\"/><RaceId value=\"MONSTER\"/><Rank value=\"BOSS\"/></item>"
            + "<item><Id value=\"" + TIMER_A + "\"/><RaceId value=\"Destructibleobject\"/><Ignorable value=\"true\"/></item>"
            + "<item><Id value=\"" + TIMER_B + "\"/><RaceId value=\"Destructibleobject\"/><Ignorable value=\"true\"/></item>"
            + "</Npc></allm>");
    writeNativeActionListDb(dbDir.resolve("Sdb/ActionList.db"));
  }

  private static void writeNativeActionListDb(Path dbPath) throws Exception {
    Files.createDirectories(dbPath.getParent());
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        var stmt = db.createStatement()) {
      stmt.execute("CREATE TABLE ActionList(Hash INTEGER, ClassId TEXT, SerializedBinary BLOB)");
      insertActionRow(db, TIMER_A, "BeginTimer", "ALL", "NONE", 0.15f, "SelfDestroy");
      insertActionRow(db, TIMER_A, "SelfDestroy", "PASSIVE", "NONE", 0.15f, "");
      insertActionRow(db, TIMER_B, "BeginTimer", "ALL", "NONE", 0.15f, "SelfDestroy");
      insertActionRow(db, TIMER_B, "SelfDestroy", "PASSIVE", "NONE", 0.15f, "");
    }
  }

  private static void insertActionRow(
      Connection db, String owner, String action, String type, String speed,
      float seconds, String next) throws SQLException {
    try (var ps = db.prepareStatement("INSERT INTO ActionList(Hash, ClassId, SerializedBinary) VALUES (?,?,?)")) {
      ps.setInt(1, ItemHash.of(owner + action));
      ps.setString(2, owner);
      var out = new ByteArrayOutputStream();
      writeUtf16(out, action);
      writeUtf16(out, type);
      writeUtf16(out, speed);
      writeUtf16(out, "");
      out.writeBytes(new byte[20]);
      writeUtf16(out, "NONE");
      out.writeBytes(new byte[26]);
      writeUtf16(out, "OLD");
      out.writeBytes(new byte[102]);
      out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(seconds).array());
      out.writeBytes(new byte[4]);
      writeUtf16(out, next);
      ps.setBytes(3, out.toByteArray());
      ps.executeUpdate();
    }
  }

  private static void writeUtf16(ByteArrayOutputStream out, String text) {
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(text.length() + 1).array());
    if (!text.isEmpty()) {
      out.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
    }
    out.write(0);
    out.write(0);
  }

  private static String stageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="ExpiryProbeStage"/><StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/><StartingPosition value="(0,0)"/><Level value="10"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/ExpS1"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="HostileGrunt"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
                </item>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TimerGateObjA"/><DefaultActionId value="BeginTimer"/>
                  <Position value="(4,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
              <AdditionalNpcPopInfos>
                <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                  <Condition><MaxNpcCount value="-1"/><ActivateDelay value="0"/><MinSectorTime value="0"/></Condition>
                  <EndCondition><DestroyedNpcId value="TimerGateObjA"/></EndCondition>
                  <PopGroupInfos>
                    <item><RateValue value="1"/><PopInfos>
                      <item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="HostileGrunt"/><Position value="(3,0)"/><Direction value="(0,0,1)"/></item>
                    </PopInfos></item>
                  </PopGroupInfos>
                </item>
              </AdditionalNpcPopInfos>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/><SectorPath value="/Test/ExpS2"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="HostileGrunt"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
                </item>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="HostileGrunt"/><Position value="(3,0)"/><Direction value="(0,0,1)"/>
                </item>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TimerGateObjA"/><DefaultActionId value="BeginTimer"/>
                  <Position value="(4,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
              <AdditionalNpcPopInfos>
                <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                  <Condition><MaxNpcCount value="-1"/><ActivateDelay value="0"/><MinSectorTime value="0"/></Condition>
                  <EndCondition><DestroyedNpcId value="TimerGateObjA"/></EndCondition>
                  <PopGroupInfos>
                    <item><RateValue value="1"/><PopInfos>
                      <item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="HostileGrunt"/><Position value="(5,0)"/><Direction value="(0,0,1)"/></item>
                    </PopInfos></item>
                  </PopGroupInfos>
                </item>
                <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                  <Condition>
                    <MaxNpcCount value="-1"/><ActivateDelay value="0"/><MinSectorTime value="0"/>
                    <DestroyedNpcId value="TimerGateObjB"/>
                    <KillCount value="99"/><KillCountConditionPassType value="MULTIPLE"/>
                    <KillCountTargetNpcIds><item value="HostileGrunt"/></KillCountTargetNpcIds>
                  </Condition>
                  <PopGroupInfos>
                    <item><RateValue value="1"/><PopInfos>
                      <item type="Apple::Sdb::SectorInfo::PopInfo">
                        <NpcId value="TimerGateObjB"/><DefaultActionId value="BeginTimer"/>
                        <Position value="(6,0)"/><Direction value="(0,0,1)"/>
                      </item>
                    </PopInfos></item>
                  </PopGroupInfos>
                </item>
              </AdditionalNpcPopInfos>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector03"/><SectorPath value="/Test/ExpS3"/><SectorCenterPosition value="(0,0,0)"/>
              <IsBossSector value="true"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="StageBossMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
                </item>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TimerGateObjA"/><DefaultActionId value="BeginTimer"/>
                  <Position value="(4,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
              <AdditionalNpcPopInfos>
                <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                  <Condition><MaxNpcCount value="-1"/><ActivateDelay value="0"/><MinSectorTime value="0"/></Condition>
                  <EndCondition><DestroyedNpcId value="TimerGateObjA"/></EndCondition>
                  <PopGroupInfos>
                    <item><RateValue value="1"/><PopInfos>
                      <item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="HostileGrunt"/><Position value="(3,0)"/><Direction value="(0,0,1)"/></item>
                    </PopInfos></item>
                  </PopGroupInfos>
                </item>
              </AdditionalNpcPopInfos>
            </item>
          </Sectors></item></Stage></allm>
        """;
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT, DifficultyInfos TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, ActionListId TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ActionInfo(row_id INTEGER, src_file TEXT, Id TEXT, ActionType TEXT, SpeedDependency TEXT, PlayTime TEXT, NextActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL UNIQUE, source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, PRIMARY KEY(stage_id,difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id,run_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, oid INTEGER NOT NULL, license_type INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id,stage_id,difficulty), UNIQUE(oid))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, clear_rank TEXT NOT NULL, rule_id TEXT NOT NULL, stage_level INTEGER NOT NULL, vip_active INTEGER NOT NULL, reward_count INTEGER NOT NULL, card_count INTEGER NOT NULL, chosen_index INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT, PRIMARY KEY(character_id,run_id))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, card_index INTEGER NOT NULL, reward_index INTEGER NOT NULL, reward_type INTEGER NOT NULL, kind TEXT NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, item_level INTEGER NOT NULL, inventory_id INTEGER, PRIMARY KEY(character_id,run_id,card_index,reward_index))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_settlement_reward_status(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, card_index INTEGER NOT NULL, reward_index INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(character_id,run_id,card_index,reward_index,status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_clear_performance(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, score INTEGER NOT NULL, clear_rank TEXT NOT NULL, kills INTEGER NOT NULL, hits_taken INTEGER NOT NULL, deaths INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id,run_id))");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT, Category TEXT, MinLevel TEXT, MaxLevel TEXT, AcceptNpcId TEXT, CompleteNpcId TEXT, StageId TEXT, PreQuestId TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, Name TEXT, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, NpcId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Visible TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, UNIQUE(character_id,title_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id,status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, source_quest TEXT NOT NULL, PRIMARY KEY(character_id,equip_part))");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL, source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_license_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id,run_id))");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 0, 'test')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('ExpiryProbeStage', 'NORMAL')");
      s.execute("INSERT OR IGNORE INTO stage_settlement_policy VALUES('default_clear_rank', 'SS', 'test')");
      s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level,DifficultyInfos) VALUES(1,'ExpiryProbeStage','STAGE','Sector01','(0,0)','10','NORMAL')");
      s.execute("INSERT INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/ExpS1','false')");
      s.execute("INSERT INTO Sector VALUES(2,'StageInfo','1','1','Sector02','(0,0,0)','/Test/ExpS2','false')");
      s.execute("INSERT INTO Sector VALUES(3,'StageInfo','1','2','Sector03','(0,0,0)','/Test/ExpS3','true')");
      s.execute("INSERT INTO Npc VALUES(1,'','HostileGrunt','HostileGrunt','MONSTER','WARRIOR','NORMAL','false','0','10','AI_Mob','','','false')");
      s.execute("INSERT INTO Npc VALUES(2,'','StageBossMob','StageBossMob','MONSTER','WARRIOR','BOSS','false','0','10','AI_Boss','','','false')");
      s.execute("INSERT INTO Npc VALUES(3,'','TimerGateObjA','TimerGateObjA','Destructibleobject','','NORMAL','true','0','10','AI_Object','','','false')");
      s.execute("INSERT INTO Npc VALUES(4,'','TimerGateObjB','TimerGateObjB','Destructibleobject','','NORMAL','true','0','10','AI_Object','','','false')");
      s.execute("INSERT INTO ActionInfo VALUES(1,'Action/TimerGateObjA.xml','BeginTimer','ALL','NONE','0.15','SelfDestroy')");
      s.execute("INSERT INTO ActionInfo VALUES(2,'Action/TimerGateObjA.xml','SelfDestroy','PASSIVE','NONE','0.15','')");
      s.execute("INSERT INTO ActionInfo VALUES(3,'Action/TimerGateObjB.xml','BeginTimer','ALL','NONE','0.15','SelfDestroy')");
      s.execute("INSERT INTO ActionInfo VALUES(4,'Action/TimerGateObjB.xml','SelfDestroy','PASSIVE','NONE','0.15','')");
      s.execute("INSERT INTO npc_vital_default VALUES('HostileGrunt',0,100,1.0,0.0),('StageBossMob',0,500,1.0,0.0)");
    }
  }

  private static void seedBossSettlementBoard(Database db, long charId, String runId) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,"
          + "rule_id,stage_level,vip_active,reward_count,card_count) VALUES("
          + charId + ",'" + runId + "','ExpiryProbeStage','NORMAL','SS','TEST_RULE',10,0,1,4)");
      for (int i = 0; i < 4; i++) {
        s.execute("INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,"
            + "reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES("
            + charId + ",'" + runId + "'," + i + ",0,1,'GOLD','',0,0,100,'NORMAL',10)");
      }
    }
  }

  private static Channel listen(MultiThreadIoEventLoopGroup server, LocalAddress address, List<Integer> opcodes) {
    return new ServerBootstrap().group(server).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel child) {
            child.pipeline().addLast(new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                try {
                  if (msg instanceof ByteBuf buf) {
                    decodeOpcodes(buf, opcodes);
                  } else if (msg instanceof Packet pkt) {
                    opcodes.add(pkt.opcode());
                  }
                } finally {
                  ReferenceCountUtil.release(msg);
                }
              }
            });
          }
        }).bind(address).syncUninterruptibly().channel();
  }

  private static void decodeOpcodes(ByteBuf buf, List<Integer> opcodes) {
    while (buf.readableBytes() >= 6) {
      int totalLen = buf.getUnsignedShortLE(buf.readerIndex());
      if (totalLen < 6 || buf.readableBytes() < totalLen) {
        break;
      }
      int opcode = buf.getUnsignedShortLE(buf.readerIndex() + 4);
      opcodes.add(opcode);
      buf.skipBytes(totalLen);
    }
  }

  private static Session createSession(
      GameContext ctx, Channel ch, String accountName, String sector, boolean boss, String runId, Path resources) {
    var account = ctx.accounts().findOrCreate(accountName, "");
    var role = ctx.characters().create(account.id(), 0, accountName + "Hero", 10);
    need(role != null, "character creation failed");
    var session = new Session(accountName, ch, Stage.GAME);
    session.account(accountName);
    session.accountId(account.id());
    session.selectCharacter(role);
    session.playerSerial(PLAYER_SERIAL);
    session.currentStage(STAGE);
    session.combatSector(sector);
    session.combatBossSector(boss);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(0);
    var combat = session.stageRoom().combat();
    combat.bindCombat(ctx.database(), resources, session, 10, 0, "NORMAL");
    byte[] identity = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(PLAYER_SERIAL).array();
    combat.noteFrame(session, 0, 0x1DD9, identity);
    combat.setCurrentSector(session, sector);
    return session;
  }

  private static Packet spawnBase(Session session, int ordinal, String npcId) {
    var combat = session.stageRoom().combat();
    int serial = combat.baseSerial(ordinal);
    session.questNpc(serial, npcId);
    byte[] body = StageCombatState.buildCreatePopInfoNpc(ordinal, serial, PLAYER_SERIAL, 100, 100);
    combat.noteFrame(session, ordinal, 0xF704, body);
    return new Packet(0xF704, body);
  }

  private static void verifyOrdinarySector(
      GameContext ctx, Channel ch, UniversalStageCatalog catalog, StageActionCatalog scripts,
      Path resources, List<Integer> opcodes) throws Exception {
    opcodes.clear();
    var session = ch.eventLoop().submit(() -> {
      var s = createSession(ctx, ch, "ord-expiry", ORD_SECTOR, false, "run-ord-1", resources);
      var combat = s.stageRoom().combat();
      var waves = s.stageRoom().waves();
      List<Packet> init = List.of(spawnBase(s, 0, MOB), spawnBase(s, 1, TIMER_A));
      waves.bind(s, catalog, System.nanoTime());
      waves.registerScripts(s, scripts, init);
      waves.onAllLoaded(s).run();
      need(waves.blocksClear(s, Map.of()), "ordinary sector must be blocked before timer expiry");
      int mobSerial = combat.baseSerial(0);
      s.combatMonsterHp(mobSerial, 0);
      need(!combat.onMonsterDeath(s, mobSerial), "killing last mob while blocked must not open door");
      need(s.clearedSectors().isEmpty(), "clearedSectors must stay empty while blocked");
      return s;
    }).get(5, TimeUnit.SECONDS);

    waitUntil(() -> countOpcode(opcodes, OP_SECTOR_CLEAR) == 1 && countOpcode(opcodes, OP_ENABLE_GATE) == 1,
        2500, "ordinary sector did not open door after scripted expiry; opcodes=" + opcodes);

    // Verify idempotency and no duplicate frames + online lock-free probe while holding monitor.
    synchronized (session.stageRoom().combat()) {
      ch.eventLoop().submit(() -> {
        var combat = session.stageRoom().combat();
        need(session.clearedSectors().contains(STAGE + "/" + ORD_SECTOR), "sector missing from clearedSectors");
        need(!combat.isBossSector(session), "ordinary sector reported as boss");
        need(!combat.sendSectorClearProbe(session, "REPEAT_CHECK"), "repeat clear probe must return false");
      }).get(3, TimeUnit.SECONDS);
    }
    Thread.sleep(200);
    need(countOpcode(opcodes, OP_SECTOR_CLEAR) == 1 && countOpcode(opcodes, OP_ENABLE_GATE) == 1,
        "duplicate gate packets emitted: " + opcodes);
  }

  private static void verifyBossSector(
      GameContext ctx, Channel ch, UniversalStageCatalog catalog, StageActionCatalog scripts,
      Path resources, List<Integer> opcodes) throws Exception {
    opcodes.clear();
    var session = ch.eventLoop().submit(() -> {
      var s = createSession(ctx, ch, "boss-expiry", BOSS_SECTOR, true, "run-boss-1", resources);
      try {
        seedBossSettlementBoard(ctx.database(), s.characterId(), "run-boss-1");
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
      var combat = s.stageRoom().combat();
      var waves = s.stageRoom().waves();
      List<Packet> init = List.of(spawnBase(s, 0, BOSS), spawnBase(s, 1, TIMER_A));
      int bossSerial = combat.baseSerial(0);
      combat.setBossSerial(bossSerial);
      waves.bind(s, catalog, System.nanoTime());
      waves.registerScripts(s, scripts, init);
      waves.onAllLoaded(s).run();
      need(waves.blocksClear(s, Map.of()), "boss sector must be blocked before timer expiry");
      s.combatMonsterHp(bossSerial, 0);
      need(!combat.onMonsterDeath(s, bossSerial), "boss death while blocked must defer settlement");
      need(!combat.settlementDone(), "settlement must not be done before timer expiry");
      return s;
    }).get(5, TimeUnit.SECONDS);

    waitUntil(() -> countOpcode(opcodes, OP_STAGE_CLEAR) == 1,
        2500, "boss sector did not emit 0xBA2A settlement after scripted expiry; opcodes=" + opcodes);

    ch.eventLoop().submit(() -> {
      need(session.stageRoom().combat().settlementDone(), "settlementDone must be true");
      need(countOpcode(opcodes, OP_SECTOR_CLEAR) == 0 && countOpcode(opcodes, OP_ENABLE_GATE) == 0,
          "boss sector must never emit warp gate frames: " + opcodes);
    }).get(3, TimeUnit.SECONDS);
  }

  private static void verifyMultiWaveScriptedObjects(
      GameContext ctx, Channel ch, UniversalStageCatalog catalog, StageActionCatalog scripts,
      Path resources, List<Integer> opcodes) throws Exception {
    opcodes.clear();
    var session = ch.eventLoop().submit(() -> {
      var s = createSession(ctx, ch, "multi-expiry", MULTI_SECTOR, false, "run-multi-1", resources);
      var combat = s.stageRoom().combat();
      var waves = s.stageRoom().waves();
      List<Packet> init = List.of(spawnBase(s, 0, MOB), spawnBase(s, 1, MOB), spawnBase(s, 2, TIMER_A));
      waves.bind(s, catalog, System.nanoTime());
      waves.registerScripts(s, scripts, init);
      waves.onAllLoaded(s).run();
      int mob0 = combat.baseSerial(0);
      s.combatMonsterHp(mob0, 0);
      need(!combat.onMonsterDeath(s, mob0), "killing 1 of 2 mobs must not clear");
      return s;
    }).get(5, TimeUnit.SECONDS);

    // Wait for wave-1 scripted object A to expire while 1 hostile mob is still alive.
    waitUntil(() -> {
      try {
        return ch.eventLoop().submit(() -> !session.stageRoom().waves().blocksClear(session, Map.of()))
            .get(2, TimeUnit.SECONDS);
      } catch (Exception e) {
        return false;
      }
    }, 2500, "wave-1 scripted object did not expire");
    Thread.sleep(100);
    need(countOpcode(opcodes, OP_SECTOR_CLEAR) == 0 && session.clearedSectors().isEmpty(),
        "sector must remain closed while 1 hostile mob is still alive");

    // Emit wave-2 scripted object B, then kill last hostile mob while blocked by B.
    ch.eventLoop().submit(() -> {
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      int serialB = room.waveSerials().next();
      var npcB = new WaveSpawner.WaveNpc(TIMER_B, 5, 0, 0, 0, 1, 0, "BeginTimer", 0, 0, 0, 0);
      byte[] payloadB = WaveSpawner.buildCreateNpc(npcB, serialB, PLAYER_SERIAL);
      combat.noteFrame(session, 0, 0x6D54, payloadB);
      room.waveSerials().emitted(serialB);
      try {
        var objectsField = StageWaveRuntime.class.getDeclaredField("objects");
        objectsField.setAccessible(true);
        StageObjectTimeline timeline = (StageObjectTimeline) objectsField.get(waves);
        timeline.emitted(serialB, TIMER_B, "BeginTimer");
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
      need(waves.blocksClear(session, Map.of()), "wave-2 scripted object must re-block clear");
      int mob1 = combat.baseSerial(1);
      session.combatMonsterHp(mob1, 0);
      need(!combat.onMonsterDeath(session, mob1), "killing last mob while wave-2 object active must stay blocked");
    }).get(5, TimeUnit.SECONDS);

    waitUntil(() -> countOpcode(opcodes, OP_SECTOR_CLEAR) == 1 && countOpcode(opcodes, OP_ENABLE_GATE) == 1,
        2500, "wave-2 scripted expiry did not open door; opcodes=" + opcodes);
  }

  private static void verifyResetIsolation(
      GameContext ctx, Channel ch, UniversalStageCatalog catalog, StageActionCatalog scripts,
      Path resources, List<Integer> opcodes) throws Exception {
    opcodes.clear();
    var session = ch.eventLoop().submit(() -> {
      var s = createSession(ctx, ch, "reset-expiry", ORD_SECTOR, false, "run-reset-1", resources);
      var combat = s.stageRoom().combat();
      var waves = s.stageRoom().waves();
      List<Packet> init = List.of(spawnBase(s, 0, MOB), spawnBase(s, 1, TIMER_A));
      waves.bind(s, catalog, System.nanoTime());
      waves.registerScripts(s, scripts, init);
      waves.onAllLoaded(s).run();
      int mobSerial = combat.baseSerial(0);
      s.combatMonsterHp(mobSerial, 0);
      need(!combat.onMonsterDeath(s, mobSerial), "blocked before reset");
      waves.reset(s);
      combat.enterSectorAfterGate(s, MULTI_SECTOR);
      return s;
    }).get(5, TimeUnit.SECONDS);

    Thread.sleep(500);
    need(countOpcode(opcodes, OP_SECTOR_CLEAR) == 0 && countOpcode(opcodes, OP_ENABLE_GATE) == 0,
        "stale expiry after reset/sector-change emitted packets: " + opcodes);
    need(session.clearedSectors().isEmpty(), "stale expiry mutated clearedSectors");
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    } catch (Exception ignored) {
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("scripted-expiry-clear-probe-");
    Path resources = root.resolve("resources");
    Path dbPath = root.resolve("test.db");
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var opcodes = new CopyOnWriteArrayList<Integer>();
    GameContext ctx = null;
    Database db = null;
    try {
      writeStageFiles(resources);
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedDatabase(db);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      var config = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      new GameHandler(ctx); // Binds StageWaveRuntime.setClearProbeDispatcher

      var catalog = ctx.stageInfos().catalog();
      StageActionCatalog scripts;
      try (var conn = db.open()) {
        scripts = StageActionCatalog.compile(conn, UniversalStageCatalog.load(resources, null));
      }
      need(scripts.get(STAGE, ORD_SECTOR, TIMER_A, "BeginTimer") != null,
          "TimerGateObjA program missing; root=" + catalog.root()
              + " active=" + catalog.activeStages().size() + " size=" + scripts.size());
      need(scripts.get(STAGE, MULTI_SECTOR, TIMER_B, "BeginTimer") != null, "TimerGateObjB program missing");
      var address = new LocalAddress("scripted-expiry-clear-probe");
      var listener = listen(server, address, opcodes);
      var channel = new Bootstrap().group(owner).channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
      try {
        verifyOrdinarySector(ctx, channel, catalog, scripts, resources, opcodes);
        verifyBossSector(ctx, channel, catalog, scripts, resources, opcodes);
        verifyMultiWaveScriptedObjects(ctx, channel, catalog, scripts, resources, opcodes);
        verifyResetIsolation(ctx, channel, catalog, scripts, resources, opcodes);
      } finally {
        channel.close().syncUninterruptibly();
        listener.close().syncUninterruptibly();
      }
      System.out.println("SCRIPTED_EXPIRY_CLEAR_PROBE_REGRESSION passed (4/4 scenarios + lock-free online probe)");
    } finally {
      StageWaveRuntime.setClearProbeDispatcher(null);
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteTree(root);
    }
  }
}
