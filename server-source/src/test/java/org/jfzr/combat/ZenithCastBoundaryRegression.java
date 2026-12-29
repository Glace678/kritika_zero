// 【模块职责】验证 0xA99E 在完整帧校验后只剥离一次尾部，保持旧直解器夹具兼容。
// 【上游入口与下游输出】首关自建角色 HandShot 与参数化技能合成请求；断言只读业务解码结果。
// 【线程模型与不变量】独立 JVM，关闭旧尾帧开关，不接触玩家数据或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】同时复跑 Phase8PlayabilityRegression 和首关正常施法 TCP 测试。
package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithCastBoundaryRegression {
  private static final int HAND_SHOT = 0x5c005829;
  // Independent local Python sender: learned HandShot, empty Param, tab zero, sequence 40.
  private static final String NORMAL = "2958005cefc78ece00000000000000000000286836";
  private static final String WARRIOR_SKILL = "WarriorSlash";
  private static final String GENERIC_SKILL = "GenericStrike";
  private static final String SKILL_LIST =
      "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/Use.xml'/>"
          + "</SkillList></allm>";
  private static final String PROJECTILE_LIST =
      "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/Use.xml'/>"
          + "</ProjectileList></allm>";
  private static final String PROJECTILE_XML = """
      <allm>
        <item type='Example::Projectile'><Id value='WarriorSlashHit'/>
          <SkillIds value='WarriorSlash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='GenericStrikeHit'/>
          <SkillIds value='GenericStrike'/><AttackPowerRate value='100'/></item>
      </allm>
      """;
  private static final String SKILL_XML = """
      <allm><Skills>
        <item>
          <Id value='WarriorSlash'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='10'/><LearnInterval value='3'/>
            <AttackPowerRate value='120'/><AttackPowerRatePerLevel value='15'/>
            <ConsumeMp value='20'/><Cooldown value='2.5'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='GenericStrike'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/>
            <ConsumeMp value='10'/><Cooldown value='1.5'/>
          </SkillDetailInfo>
        </item>
      </Skills></allm>
      """;

  private ZenithCastBoundaryRegression() {}

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void checkEnvelope() {
    byte[] frame = HexFormat.of().parseHex(NORMAL);
    byte[] body = NativeRequestEnvelope.payload(new Packet(0xA99E, frame), 18, 2048);
    require(Arrays.equals(body, Arrays.copyOf(frame, 18)), "unexpected payload");
    require(Integer.valueOf(HAND_SHOT).equals(SkillCast.readPayload(body)), "normal cast not decoded");
    require(SkillCast.readPayload(frame) == null, "payload must exclude the envelope");
    for (int i = 0; i < frame.length; i++) {
      try {
        NativeRequestEnvelope.payload(new Packet(0xA99E, Arrays.copyOf(frame, i)), 18, 2048);
        throw new AssertionError("incomplete frame length " + i);
      } catch (IllegalArgumentException rejected) {
        // The boundary must reject partial frames before invoking cast handling.
      }
    }
  }

  private static byte[] targeted(int tab, float dt) {
    return new PacketWriter()
        .u32(HAND_SHOT)
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(1)
        .bytes(RoleListBuilder.wstr("TargetPos"))
        .bytes(RoleListBuilder.wstr("100,200,0"))
        .u16(tab)
        .f32(dt)
        .toByteArray();
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId))
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0)
        .u16(0)
        .f32(0.016f)
        .toByteArray();
  }

  private static void checkMap() {
    Integer expected = HAND_SHOT;
    for (int tab = 0; tab < 4; tab++) {
      byte[] targeted = targeted(tab, 0.016f);
      require(expected.equals(SkillCast.readPayload(targeted)), "tab " + tab);
      byte[] oldFixture = new PacketWriter().bytes(targeted).u8(0).u16(0x55aa).toByteArray();
      require(expected.equals(SkillCast.read(oldFixture)), "direct legacy test retained");
      require(SkillCast.readPayload(oldFixture) == null, "extra bytes inside a decoded envelope");
    }
    require(SkillCast.readPayload(targeted(4, 0)) == null, "out of range tab");
    require(SkillCast.readPayload(targeted(1, Float.NaN)) == null, "non-finite delta");
  }

  private static Path writeSkillFixture(Path scratch) throws Exception {
    Path root = scratch.resolve("res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(skillDir.resolveSibling("SkillList.xml"), SKILL_LIST);
    Files.writeString(skillDir.resolve("Use.xml"), SKILL_XML);
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(projDir.resolveSibling("ProjectileList.xml"), PROJECTILE_LIST);
    Files.writeString(projDir.resolve("Use.xml"), PROJECTILE_XML);
    return root;
  }

  private static Database seedCastDatabase(Path scratch) throws Exception {
    Database db = new Database(scratch.resolve("cast-boundary.db").toString());
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      st.execute("CREATE TABLE ClassInfo(Id TEXT NOT NULL, ClassType TEXT NOT NULL)");
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL, "
          + "level INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE character_skill("
          + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO account(id, login) VALUES (1, 'hero'), (2, 'other')");
      st.execute("INSERT INTO ClassInfo(Id, ClassType) VALUES "
          + "('F_WARRIOR', '1'), ('F_WARRIOR_01', '11'), ('F_MAGE', '2')");
      st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES "
          + "(1, 1, 1, 15, NULL),"
          + "(2, 1, 2, 30, NULL),"
          + "(3, 1, 1, 12, NULL),"
          + "(4, 1, 11, 15, NULL),"
          + "(5, 1, 1, 30, '2026-01-01T00:00:00Z')");
      st.execute("INSERT INTO character_skill(character_id, skill_id, level) VALUES "
          + "(1, 'WarriorSlash', 2), (1, 'GenericStrike', 1),"
          + "(2, 'WarriorSlash', 1), (2, 'GenericStrike', 1),"
          + "(3, 'WarriorSlash', 2),"
          + "(4, 'WarriorSlash', 2),"
          + "(5, 'WarriorSlash', 1)");
    }
    return db;
  }

  private static Session makeSession(EmbeddedChannel channel, int characterId, double hp) {
    Session session = new Session("cast-boundary-" + characterId, channel, Stage.GAME);
    session.accountId(1L);
    session.account("hero");
    session.characterId(characterId);
    session.playerSerial(4000 + characterId);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(hp);
    session.combatPlayerMp(500.0);
    return session;
  }

  private static void checkHpGuards(Database db, Path root, EmbeddedChannel channel) {
    byte[] warriorBody = castBody(WARRIOR_SKILL);
    long now = 1_000_000_000L;
    for (double badHp : new double[] {
        Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -50.0, 0.0}) {
      Session session = makeSession(channel, 1, badHp);
      SkillCast cast = new SkillCast();
      require(!cast.start(db, root, session, warriorBody, now), "bad HP must be rejected: " + badHp);
      require(session.combatPlayerMp() == 500.0, "rejected cast must not debit MP");
    }

    Session sentinel = makeSession(channel, 1, -1.0);
    SkillCast sentinelCast = new SkillCast();
    require(sentinelCast.start(db, root, sentinel, warriorBody, now), "uninitialized -1.0 HP allowed");
    require(sentinel.combatPlayerMp() == 480.0, "sentinel HP cast debits MP");

    Session alive = makeSession(channel, 1, 250.0);
    SkillCast aliveCast = new SkillCast();
    require(aliveCast.start(db, root, alive, warriorBody, now), "positive HP allowed");
    require(alive.combatPlayerMp() == 480.0, "positive HP cast debits MP");
  }

  private static void checkClassLevelAndCooldownGuards(
      Database db, Path root, EmbeddedChannel channel) {
    byte[] warriorBody = castBody(WARRIOR_SKILL);
    byte[] genericBody = castBody(GENERIC_SKILL);
    long now = 2_000_000_000L;

    Session wrongClass = makeSession(channel, 2, 100.0);
    require(!new SkillCast().start(db, root, wrongClass, warriorBody, now), "cross-class rejected");
    require(wrongClass.combatPlayerMp() == 500.0, "cross-class rejection must not debit MP");
    require(new SkillCast().start(db, root, wrongClass, genericBody, now), "generic skill compatible");

    Session underLevel = makeSession(channel, 3, 100.0);
    require(!new SkillCast().start(db, root, underLevel, warriorBody, now), "under-level rejected");
    require(underLevel.combatPlayerMp() == 500.0, "under-level rejection must not debit MP");

    Session deleted = makeSession(channel, 5, 100.0);
    require(!new SkillCast().start(db, root, deleted, warriorBody, now), "soft-deleted rejected");

    Session wrongAccount = makeSession(channel, 1, 100.0);
    wrongAccount.accountId(2L);
    wrongAccount.account("other");
    require(!new SkillCast().start(db, root, wrongAccount, warriorBody, now), "wrong account rejected");

    Session promoted = makeSession(channel, 4, 100.0);
    SkillCast promotedCast = new SkillCast();
    require(promotedCast.start(db, root, promoted, warriorBody, now), "usable subclass accepted");

    int hash = ItemHash.of(WARRIOR_SKILL);
    long cooldownMs = SkillCast.cooldownMillis(root, hash);
    require(cooldownMs == 2500L, "catalog cooldownMs must match XML 2.5s");
    require(promotedCast.lastCooldownMillis() == 2500L, "lastCooldownMillis must match XML 2.5s");
    FairPlayReportBridge.clear(promoted);
    Signal first = FairPlayReportBridge.checkSkillCast(null, promoted, hash, cooldownMs, 20L);
    Signal second = FairPlayReportBridge.checkSkillCast(null, promoted, hash, cooldownMs, 20L);
    require(first.allowedEvent(), "first cast allowed by fairplay");
    require(!second.allowedEvent(), "immediate recast with real cooldownMs flagged by fairplay");
    FairPlayReportBridge.clear(promoted);
  }

  private static void checkCastGuards() throws Exception {
    Path scratch = Files.createTempDirectory("zenith-cast-boundary-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Path root = writeSkillFixture(scratch);
      Database db = seedCastDatabase(scratch);
      checkHpGuards(db, root, channel);
      checkClassLevelAndCooldownGuards(db, root, channel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native mode required");
    checkEnvelope();
    checkMap();
    checkCastGuards();
    System.out.println("PASS ZenithCastBoundaryRegression: native envelope, targeted choices, HP/class/level guards, and cooldown");
  }
}
