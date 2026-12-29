// 【模块职责】验证 0xA99E 在完整帧校验后只剥离一次尾部，保持旧直解器夹具兼容。
// 【上游入口与下游输出】首关自建角色 HandShot 与参数化技能合成请求；断言只读业务解码结果。
// 【线程模型与不变量】独立 JVM，关闭旧尾帧开关，不接触玩家数据或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】同时复跑 Phase8PlayabilityRegression 和首关正常施法 TCP 测试。
package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithCastBoundaryRegression {
  private static final int HAND_SHOT = 0x5c005829;
  private static final String MULTI_SKILL = "BoundaryMultiHit";
  // Independent local Python sender: learned HandShot, empty Param, tab zero, sequence 40.
  private static final String NORMAL = "2958005cefc78ece00000000000000000000286836";
  private static final String WARRIOR_SKILL = "WarriorSlash";
  private static final String GENERIC_SKILL = "GenericStrike";
  private static final String EX_SKILL = "DoomDownSlash_EX";
  private static final String BLOOD_SKILL = "BloodSacrifice";
  private static final String BAD_HP_COST_SKILL = "InvalidNegativeHpCost";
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
        <item type='Example::Projectile'><Id value='DoomDownSlashExHit'/>
          <SkillIds value='DoomDownSlash_EX'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='BloodSacrificeHit'/>
          <SkillIds value='BloodSacrifice'/><AttackPowerRate value='100'/></item>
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
        <item>
          <Id value='DoomDownSlash_EX'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='500'/><AttackPowerRatePerLevel value='50'/>
            <ConsumeMp value='30'/><Cooldown value='5.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='BloodSacrifice'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='250'/><AttackPowerRatePerLevel value='25'/>
            <ConsumeMp value='15'/><ConsumeHp value='100'/><Cooldown value='2.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='InvalidNegativeHpCost'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/>
            <ConsumeMp value='10'/><ConsumeHp value='-5'/><Cooldown value='1.0'/>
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

  private static Path createMinimalResourceRoot() throws IOException {
    Path root = Files.createTempDirectory("zenith-impact-regression-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n", StandardCharsets.ISO_8859_1);
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"),
        "RequiredArmorList[1] = 100;\n"
            + "RequiredCriticalRatingList[1] = 100;\n"
            + "CriticalRating_BaseProbability = 0.05;\n"
            + "CriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "CriticalRating_Min = 0.0;\n"
            + "CriticalRating_Max = 1.0;\n"
            + "RequiredEvadeCriticalRatingList[1] = 100;\n"
            + "EvadeCriticalRating_BaseProbability = 0.05;\n"
            + "EvadeCriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "EvadeCriticalRating_Min = 0.0;\n"
            + "EvadeCriticalRating_Max = 1.0;\n",
        StandardCharsets.ISO_8859_1);
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item>"
            + "</StageDifficultySettings></Root>\n",
        StandardCharsets.UTF_8);
    return root;
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void rejectNonFinite(
      DamageFormulaEngine engine, Actor source, Actor target, Attack attack) {
    try {
      engine.roll(source, target, attack, 0, 1);
    } catch (IllegalArgumentException | ArithmeticException expected) {
      return;
    }
    throw new AssertionError("non-finite DamageMinusRate must be rejected");
  }

  private static void checkZenithDamageBoundaries() throws IOException {
    Path resourceRoot = createMinimalResourceRoot();
    try {
      FormulaTables tables = FormulaTables.load(resourceRoot);
      var engine = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
      require(engine.usesZenith(), "zenith engine must be active");
      var attacker = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000d));
      var baseTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 0d));
      var halfTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 0.5d));
      var negativeTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", -0.5d));
      var fullTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 1.0d));
      var overTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 1.5d));

      long baseDmg = engine.roll(attacker, baseTarget, Attack.ORDINARY, 0, 1).amount();
      long halfDmg = engine.roll(attacker, halfTarget, Attack.ORDINARY, 0, 1).amount();
      long negDmg = engine.roll(attacker, negativeTarget, Attack.ORDINARY, 0, 1).amount();
      long fullDmg = engine.roll(attacker, fullTarget, Attack.ORDINARY, 0, 1).amount();
      long overDmg = engine.roll(attacker, overTarget, Attack.ORDINARY, 0, 1).amount();

      require(baseDmg == 1000L, "baseline DamageMinusRate=0.0 expected 1000, got " + baseDmg);
      require(halfDmg == 500L, "DamageMinusRate=0.5 must halve damage, got " + halfDmg);
      require(negDmg == baseDmg, "negative DamageMinusRate must not amplify damage, got " + negDmg);
      require(fullDmg == 1L, "DamageMinusRate=1.0 must floor at 1L, got " + fullDmg);
      require(overDmg == 1L, "DamageMinusRate>1.0 must not go negative or zero, got " + overDmg);

      var lowAttacker = new Actor(1, true, "PLAYER", Map.of("AttackPower", 50d));
      var guarded = new Attack(1.0, false, true);
      long guardedDmg = engine.roll(lowAttacker, baseTarget, guarded, 0, 1).amount();
      long guardedHalfDmg = engine.roll(lowAttacker, halfTarget, guarded, 0, 1).amount();
      require(guardedDmg >= 1L, "low-attack guarded hit must deal >= 1L, got " + guardedDmg);
      require(guardedHalfDmg >= 1L, "low-attack guarded reduced hit must deal >= 1L, got " + guardedHalfDmg);

      rejectNonFinite(engine, attacker,
          new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", Double.NaN)),
          Attack.ORDINARY);
      rejectNonFinite(engine, attacker,
          new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", Double.POSITIVE_INFINITY)),
          Attack.ORDINARY);
    } finally {
      deleteTree(resourceRoot);
    }
  }


  private static Session actor() {
    Session session = new Session("cast-boundary", null, Stage.GAME);
    session.accountId(1L);
    session.account("caster");
    session.characterId(1);
    session.playerSerial(101);
    session.combatPlayerHp(1000);
    session.combatPlayerMp(1000);
    session.actorStatusValues(Map.of("MaxHp", 1000d, "MaxMp", 1000d, "AttackSpeed", 1d));
    return session;
  }

  private static Path skillRoot(Path scratch, String name, String projectileXml) throws Exception {
    Path root = Files.createTempDirectory(scratch, name + "-");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(
        skillDir.resolve("Use.xml"),
        "<allm><Skills><item><Id value='" + MULTI_SKILL + "'/><SkillType value='ACTIVE'/>"
            + "<SkillDetailInfo><AttackNum value='4'/><MaxLevel value='5'/>"
            + "<AttackPowerRate value='200'/><AttackPowerRatePerLevel value='0'/>"
            + "<ConsumeMp value='10'/><Cooldown value='1.0'/></SkillDetailInfo></item>"
            + "</Skills></allm>");
    if (projectileXml != null) {
      Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
      Files.writeString(projDir.resolve("Table.xml"), projectileXml);
    }
    return root;
  }

  private static void initDb(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      sql.execute("INSERT OR IGNORE INTO account VALUES (1, 'caster')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS game_character"
              + " (id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER, level INTEGER, delete_at TEXT)");
      sql.execute("INSERT OR IGNORE INTO game_character VALUES (1, 1, 1, 60, NULL)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_skill"
              + " (character_id INTEGER, skill_id TEXT, level INTEGER)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Projectile"
              + " (AttackPowerRate REAL, SkillIds TEXT, src_file TEXT, _ordinal INTEGER, row_id INTEGER)");
      sql.execute(
          "INSERT INTO character_skill(character_id, skill_id, level) VALUES (1, '"
              + MULTI_SKILL + "', 1)");
    }
  }

  private static void assertRatesAndPulse(Database db, Path root, double... expectedPerHit) {
    Session session = actor();
    SkillCast caster = new SkillCast();
    long now = 1_000_000_000L;
    require(caster.start(db, root, session, castBody(MULTI_SKILL), now), "cast should open");
    SkillCast.Contact first = caster.take(now);
    require(first != null && first.segment() == 0, "first hit immediately eligible");
    require(Math.abs(first.rate() - expectedPerHit[0]) < 1e-9, "unexpected hit 0 rate " + first.rate());
    require(caster.take(now) == null, "same nanosecond must not drain segment 1");
    require(
        caster.take(now + SkillCast.MIN_MULTI_HIT_PULSE_NANOS - 1) == null,
        "sub-pulse interval must not drain segment 1");
    long at = now + SkillCast.MIN_MULTI_HIT_PULSE_NANOS;
    for (int i = 1; i < expectedPerHit.length; i++) {
      SkillCast.Contact hit = caster.take(at);
      require(hit != null && hit.segment() == i, "expected segment " + i);
      require(Math.abs(hit.rate() - expectedPerHit[i]) < 1e-9, "unexpected rate " + hit.rate());
      require(caster.take(at) == null, "same nanosecond after segment " + i);
      at += SkillCast.MIN_MULTI_HIT_PULSE_NANOS;
    }
    require(caster.take(at) == null, "budget must be exhausted after 4 hits");
  }

  private static String projectileRows(String... rates) {
    StringBuilder xml = new StringBuilder("<allm>");
    for (int i = 0; i < rates.length; i++) {
      xml.append("<item type='Test::Projectile'><Id value='p")
          .append(i)
          .append("'/><SkillIds value='")
          .append(MULTI_SKILL)
          .append("'/><AttackPowerRate value='")
          .append(rates[i])
          .append("'/></item>");
    }
    return xml.append("</allm>").toString();
  }

  private static void checkFallbackAndPulse() throws Exception {
    Path scratch = Files.createTempDirectory("cast-boundary-");
    Path dbFile = scratch.resolve("cast.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      initDb(db);
      Path matched = skillRoot(scratch, "matched", projectileRows("75", "125", "50", "150"));
      require(!RegisteredProjectileCatalog.isUntrusted(matched, MULTI_SKILL), "matched clean");
      assertRatesAndPulse(db, matched, 1.5d, 2.5d, 1.0d, 3.0d);
      Path mismatch = skillRoot(scratch, "mismatch", projectileRows("80", "80"));
      assertRatesAndPulse(db, mismatch, 0.5d, 0.5d, 0.5d, 0.5d);
      Path invalidNaN = skillRoot(scratch, "nan", projectileRows("50", "bad", "50", "50"));
      require(RegisteredProjectileCatalog.isUntrusted(invalidNaN, MULTI_SKILL), "NaN untrusted");
      assertRatesAndPulse(db, invalidNaN, 0.5d, 0.5d, 0.5d, 0.5d);
      Path invalidZero = skillRoot(scratch, "zero", projectileRows("50", "0", "50", "50"));
      require(RegisteredProjectileCatalog.isUntrusted(invalidZero, MULTI_SKILL), "zero untrusted");
      assertRatesAndPulse(db, invalidZero, 0.5d, 0.5d, 0.5d, 0.5d);
      Path malformed = skillRoot(scratch, "malformed", "<allm><broken");
      require(RegisteredProjectileCatalog.isUntrusted(malformed, MULTI_SKILL), "malformed untrusted");
      assertRatesAndPulse(db, malformed, 0.5d, 0.5d, 0.5d, 0.5d);
      Path minimal = skillRoot(scratch, "minimal", null);
      require(!RegisteredProjectileCatalog.isUntrusted(minimal, MULTI_SKILL), "clean minimal");
      assertRatesAndPulse(db, minimal, 2.0d, 2.0d, 2.0d, 2.0d);
    } finally {
      try (var walk = Files.walk(scratch)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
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
          + "(1, 'DoomDownSlash_EX', 1), (1, 'BloodSacrifice', 1),"
          + "(2, 'WarriorSlash', 1), (2, 'GenericStrike', 1),"
          + "(3, 'WarriorSlash', 2),"
          + "(4, 'WarriorSlash', 2), (4, 'DoomDownSlash_EX', 1),"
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

  private static void checkExGaugeAndNonMpCostGuards(
      Database db, Path root, EmbeddedChannel channel) {
    require("EX".equals(P6SkillTags.forSkill(EX_SKILL)), "DoomDownSlash_EX must have EX tag");
    require(!SkillCast.load(root).containsKey(ItemHash.of(BAD_HP_COST_SKILL)),
        "negative ConsumeHp skill must be omitted from catalog");

    byte[] exBody = castBody(EX_SKILL);
    byte[] bloodBody = castBody(BLOOD_SKILL);
    long now = 3_000_000_000L;

    Session exActor = makeSession(channel, 1, 500.0);
    SkillCast exCast = new SkillCast();
    require(!exCast.start(db, root, exActor, exBody, now), "EX skill at zero gauge must be rejected");
    require(exActor.combatPlayerMp() == 500.0, "rejected EX cast must not debit MP");
    require(exCast.take(now) == null, "rejected EX cast must not open contact window");

    exCast.recordAuthoritativeHits(exActor.characterId(), 9);
    require(exCast.exGauge(exActor.characterId()) == 90.0, "9 hits should charge 90 EX gauge");
    require(!exCast.start(db, root, exActor, exBody, now), "EX skill below threshold must be rejected");
    require(exActor.combatPlayerMp() == 500.0, "insufficient EX cast must not debit MP");

    exCast.recordAuthoritativeHits(exActor.characterId(), 1);
    require(exCast.exGauge(exActor.characterId()) == 100.0, "10 hits should reach EX threshold");
    require(exCast.start(db, root, exActor, exBody, now), "EX skill at full gauge must succeed");
    require(exActor.combatPlayerMp() == 470.0, "accepted EX cast must debit MP");
    require(exCast.exGauge(exActor.characterId()) == 0.0, "accepted EX cast must debit EX gauge");
    require(exCast.take(now) != null, "accepted EX cast must open contact window");
    require(exCast.exContactsTaken() == 1L, "taking EX contact must increment exContactsTaken");

    long afterCooldown = now + 6_000_000_000L;
    require(!exCast.start(db, root, exActor, exBody, afterCooldown),
        "second EX cast after cooldown without recharged gauge must be rejected");
    require(exActor.combatPlayerMp() == 470.0, "rejected second EX cast must not debit MP");

    exCast.chargeExGauge(exActor.characterId(), SkillCast.DEFAULT_EX_GAUGE_COST);
    Session otherCharacter = makeSession(channel, 4, 500.0);
    require(!exCast.start(db, root, otherCharacter, exBody, afterCooldown),
        "switching character must isolate EX gauge");
    require(exCast.exGauge(otherCharacter.characterId()) == 0.0, "new character starts at zero EX gauge");

    Session lowHp = makeSession(channel, 1, 100.0);
    SkillCast hpCast = new SkillCast();
    require(!hpCast.start(db, root, lowHp, bloodBody, now),
        "ConsumeHp skill leaving HP below safety floor must be rejected");
    require(lowHp.combatPlayerHp() == 100.0 && lowHp.combatPlayerMp() == 500.0,
        "rejected ConsumeHp cast must not debit HP or MP");

    Session sufficientHp = makeSession(channel, 1, 300.0);
    SkillCast okHpCast = new SkillCast();
    require(okHpCast.start(db, root, sufficientHp, bloodBody, now),
        "ConsumeHp skill with sufficient HP must succeed");
    require(sufficientHp.combatPlayerHp() == 200.0, "accepted ConsumeHp cast must debit HP");
    require(sufficientHp.combatPlayerMp() == 485.0, "accepted ConsumeHp cast must debit MP");
  }

  private static void checkCastGuards() throws Exception {
    Path scratch = Files.createTempDirectory("zenith-cast-boundary-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Path root = writeSkillFixture(scratch);
      Database db = seedCastDatabase(scratch);
      checkHpGuards(db, root, channel);
      checkClassLevelAndCooldownGuards(db, root, channel);
      checkExGaugeAndNonMpCostGuards(db, root, channel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native mode required");
    checkEnvelope();
    checkMap();
    checkZenithDamageBoundaries();
    checkFallbackAndPulse();
    checkCastGuards();
    System.out.println("PASS ZenithCastBoundaryRegression: all cast, damage, pulse, and guard boundaries");
  }
}
