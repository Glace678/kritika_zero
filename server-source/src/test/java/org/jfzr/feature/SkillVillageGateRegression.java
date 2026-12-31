// 【模块职责】验证洗点石与学技协议的城镇态、存活态、账号归属门控及非洗点消耗品透传契约。
// 【上游入口与下游输出】直接调用 SkillResetSync.handle 与 SkillActions.onPacket；核验 0x3725 与 16799 回包与 SQLite 状态。
// 【线程模型与不变量】使用隔离临时 SQLite 与 EmbeddedChannel；任一门控拒绝不得修改 SP、技能或洗点石数量。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试库，不改动仓库内资产；验证入口为本类 main(dbPath)。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.config.ServerConfig;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillVillageGateRegression {
  private static final int RESET_TAB = 1;
  private static final int RESET_SLOT = 3;
  private static final int POTION_SLOT = 4;

  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  private static GameContext openContext(Path dbPath) throws Exception {
    Path cfgPath = dbPath.resolveSibling(dbPath.getFileName() + ".properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "skill village gate regression");
    }
    String previous = System.getProperty("jfzr.config");
    ServerConfig config;
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      config = ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection c = db.open()) {
      seedSchemaAndData(c);
    }
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedSchemaAndData(Connection c) throws Exception {
    try (Statement sql = c.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,
            skill_points INTEGER DEFAULT 0, updated_at TEXT)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT,
            UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn INTEGER,
            SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER,
            SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER,
            SkillDetailInfo_LimitedLevel INTEGER, IsCatalapisSkill TEXT,
            IncompatibleSkills TEXT, BeAwakenToLearn TEXT, IsAwakeningSkill TEXT,
            IsDeadlySkill TEXT, IsOvercome TEXT, SkillDetailInfo_AwakeningPointToLearn INTEGER,
            SkillDetailInfo_TierAttackPowerToLearn INTEGER, UseEventOptionInPvp TEXT)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS PrecedingSkill(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
            _parent_row_id TEXT, SkillId TEXT, Level INTEGER)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS OverrideSkillInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
            _parent_row_id TEXT, SkillLevelRange TEXT, SpToLearn INTEGER)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
            _parent_row_id TEXT, Id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER, skill_id TEXT, event_id TEXT, UNIQUE(character_id, skill_id, event_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INTEGER, skill_id TEXT,
            old_level INTEGER, new_level INTEGER)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER, sp_cost INTEGER)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS character_skill_reset_mark(character_id INTEGER PRIMARY KEY, last_id INTEGER)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER, skill_id TEXT,
            bonus_point INTEGER DEFAULT 0, bonus_cooldown INTEGER DEFAULT 0,
            catalapis_consume_count INTEGER DEFAULT 0, overclock_point INTEGER DEFAULT 0,
            UNIQUE(character_id, skill_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,
            item_row_id INTEGER, item_id TEXT, stack_count INTEGER, option_choice TEXT,
            expire_time TEXT, tab INTEGER, slot_index INTEGER, equipped INTEGER,
            enhance_level INTEGER DEFAULT 0)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT, definition_xml TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER, paid_expand_level INTEGER)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER,
            SlotSize INTEGER, CashInventoryNumber INTEGER)
          """);
      sql.execute("INSERT INTO account(id,login) VALUES(1,'owner_acc'),(2,'other_acc')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(71,1,0,'HeroOne',3,20,0)");
      sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(71,20)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'Warrior',3)");
      sql.execute("""
          INSERT INTO Skill VALUES
            (1,'SlashTest','Warrior','','ACTIVE',3,1,1,10,0,0,'false','','false','false','false','false',0,0,'true'),
            (2,'MultiTest','Warrior','','ACTIVE',2,1,1,10,0,0,'false','','false','false','false','false',0,0,'true')
          """);
      sql.execute("INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS'),
            (102,'hp-potion','OWNED_CONSUMABLES','RECOVER_HP')
          """);
      sql.execute("""
          INSERT INTO character_inventory VALUES
            (501,71,101,'own-reset',2,'','0',1,3,0,0),
            (502,71,102,'hp-potion',5,'','0',1,4,0,0)
          """);
      sql.execute("""
          INSERT INTO consumable_item_definition VALUES
            ('own-reset','<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>'),
            ('hp-potion','<item><UsableInfo><UseEffect value="RECOVER_HP"/></UsableInfo></item>')
          """);
    }
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var out = new ArrayList<Packet>();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        byte[] body = new byte[len - 6];
        buf.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static Packet learnSinglePacket(String skillId) {
    byte[] body = new PacketWriter().u32(Integer.toUnsignedLong(ItemHash.of(skillId))).u16(0).u8(0).toByteArray();
    return new Packet(SkillActionCodec.LEARN, body);
  }

  private static Packet learnMultiplePacket(String skillId, int targetLevel) {
    long listTag = (long) OpcodeHash.hash16("associative_array") << 16
        | (long) OpcodeHash.hash16("RequestLearnSkillList");
    long pairTag = (long) OpcodeHash.hash16("pair") << 16
        | (long) OpcodeHash.hash16("item_second_0");
    byte[] body = new PacketWriter()
        .u32(0)
        .u32(listTag)
        .u32(1)
        .u32(Integer.toUnsignedLong(ItemHash.of(skillId)))
        .u32(pairTag)
        .u32(targetLevel)
        .u16(0)
        .u16(0)
        .u8(0)
        .toByteArray();
    return new Packet(SkillActionCodec.LEARN_MULTIPLE, body);
  }

  private static Packet useItemPacket(int tab, int slot) {
    byte[] body = new PacketWriter().u32(tab).u16(slot).toByteArray();
    return new Packet(0xBBC1, body);
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void assertLearnRejected(
      SkillActions actions, Session session, EmbeddedChannel channel, Packet packet, String label) {
    require(actions.onPacket(session, packet), label + ": must consume learn opcode");
    var packets = drain(channel);
    require(packets.size() == 1 && packets.getFirst().opcode() == SkillActionCodec.LEARN_RESULT,
        label + ": expected single 16799 reject packet");
    long code = new PacketReader(packets.getFirst().body()).u32();
    require(code == 4L, label + ": expected result code 4, got " + code);
  }

  private static void assertResetRejected(
      GameContext ctx, Session session, EmbeddedChannel channel, String label) {
    require(SkillResetSync.handle(ctx, session, useItemPacket(RESET_TAB, RESET_SLOT)),
        label + ": reset stone must be handled");
    var packets = drain(channel);
    require(packets.size() == 1 && packets.getFirst().opcode() == 0x3725,
        label + ": expected single 0x3725 reject packet");
    long code = new PacketReader(packets.getFirst().body()).u32();
    require(code == 47L, label + ": expected INVALID_DATA(47), got " + code);
  }

  private static void verifySkillActionsGates(
      GameContext ctx, SkillActions actions, Session session, EmbeddedChannel channel) throws Exception {
    Packet single = learnSinglePacket("SlashTest");
    Packet multi = learnMultiplePacket("MultiTest", 1);

    session.account("owner_acc");
    session.villageEntry(false);
    session.combatPlayerHp(100.0);
    assertLearnRejected(actions, session, channel, single, "dungeon single learn");
    assertLearnRejected(actions, session, channel, multi, "dungeon multi learn");

    session.villageEntry(true);
    session.combatPlayerHp(0.0);
    assertLearnRejected(actions, session, channel, single, "dead single learn");
    assertLearnRejected(actions, session, channel, multi, "dead multi learn");

    session.combatPlayerHp(-3.0);
    assertLearnRejected(actions, session, channel, single, "negative hp single learn");

    session.combatPlayerHp(100.0);
    session.account("other_acc");
    assertLearnRejected(actions, session, channel, single, "unowned single learn");
    assertLearnRejected(actions, session, channel, multi, "unowned multi learn");

    require(queryInt(ctx.database(), "SELECT skill_points FROM character_progression WHERE character_id=71") == 20,
        "SP changed after rejected learn attempts");
    require(queryInt(ctx.database(), "SELECT count(*) FROM character_skill WHERE character_id=71") == 0,
        "character_skill mutated after rejected learn attempts");

    session.account("owner_acc");
    session.villageEntry(true);
    session.combatPlayerHp(-1.0);
    require(actions.onPacket(session, single), "town sentinel HP single learn must succeed");
    var singleOut = drain(channel);
    Packet singleResult = singleOut.getLast();
    require(singleResult.opcode() == SkillActionCodec.LEARN_RESULT
        && new PacketReader(singleResult.body()).u32() == 0L, "expected 16799 OK for single learn");
    require(queryInt(ctx.database(), "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='SlashTest'") == 1,
        "SlashTest not learned");
    require(queryInt(ctx.database(), "SELECT skill_points FROM character_progression WHERE character_id=71") == 17,
        "SP not deducted for SlashTest");

    session.combatPlayerHp(100.0);
    require(actions.onPacket(session, multi), "town living HP multi learn must succeed");
    var multiOut = drain(channel);
    Packet multiResult = multiOut.getLast();
    require(multiResult.opcode() == SkillActionCodec.LEARN_RESULT
        && new PacketReader(multiResult.body()).u32() == 0L, "expected 16799 OK for multi learn");
    require(queryInt(ctx.database(), "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='MultiTest'") == 1,
        "MultiTest not learned");
    require(queryInt(ctx.database(), "SELECT skill_points FROM character_progression WHERE character_id=71") == 15,
        "SP not deducted for MultiTest");
  }

  private static void verifyResetGatesAndPassthrough(
      GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    session.account("other_acc");
    session.villageEntry(false);
    session.combatPlayerHp(0.0);
    require(!SkillResetSync.handle(ctx, session, useItemPacket(RESET_TAB, POTION_SLOT)),
        "non-reset consumable must pass through even for unowned/dungeon/dead session");
    require(drain(channel).isEmpty(), "non-reset passthrough must not emit packets");

    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    assertResetRejected(ctx, session, channel, "unowned reset stone");

    session.account("owner_acc");
    session.villageEntry(false);
    assertResetRejected(ctx, session, channel, "dungeon reset stone");

    session.villageEntry(true);
    session.combatPlayerHp(0.0);
    assertResetRejected(ctx, session, channel, "dead reset stone");

    session.combatPlayerHp(-2.0);
    assertResetRejected(ctx, session, channel, "invalid negative hp reset stone");

    require(queryInt(ctx.database(), "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
        "reset stone consumed on rejected attempts");
    require(queryInt(ctx.database(), "SELECT skill_points FROM character_progression WHERE character_id=71") == 15,
        "SP changed on rejected reset attempts");
  }

  public static void main(String[] args) throws Exception {
    Path dbPath = Path.of(args[0]).toAbsolutePath();
    require(!Files.exists(dbPath), "new disposable DB required");
    var channel = new EmbeddedChannel();
    try (GameContext ctx = openContext(dbPath)) {
      var session = new Session("skill-gate-test", channel, Stage.GAME);
      session.account("owner_acc");
      session.accountId(1L);
      session.characterId(71);
      session.playerSerial(31071);
      var actions = new SkillActions(ctx);
      verifySkillActionsGates(ctx, actions, session, channel);
      verifyResetGatesAndPassthrough(ctx, session, channel);
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("PASS skill learn and reset village/living/ownership gates + non-reset passthrough");
  }
}
