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
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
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
  private static final String RATIO_BLOOD_SKILL = "RatioBloodSacrifice";
  private static final String RATIO_MP_SKILL = "RatioManaSlash";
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
        <item type='Example::Projectile'><Id value='RatioBloodSacrificeHit'/>
          <SkillIds value='RatioBloodSacrifice'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='RatioManaSlashHit'/>
          <SkillIds value='RatioManaSlash'/><AttackPowerRate value='100'/></item>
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
          <Id value='RatioBloodSacrifice'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='220'/><AttackPowerRatePerLevel value='20'/>
            <ConsumeMp value='10'/><ConsumeHp value='0.10'/><Cooldown value='2.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='RatioManaSlash'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='3'/>
            <AttackPowerRate value='180'/><AttackPowerRatePerLevel value='15'/>
            <ConsumeMp value='0.06'/><Cooldown value='2.0'/>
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
            + "Armor_BaseProbability = 0.0;\n"
            + "Armor_DeltaPerValueDiff = 0.0;\n"
            + "Armor_Min = 0.0;\n"
            + "Armor_Max = 0.9;\n"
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

      var zeroEffectiveAttacker = new Actor(1, true, "PLAYER",
          Map.of("AttackPower", 1000d, "DamagePlusRate", -1.0d));
      var negEffectiveAttacker = new Actor(1, true, "PLAYER",
          Map.of("AttackPower", 1000d, "DamagePlusRate", -1.5d));
      require(engine.roll(zeroEffectiveAttacker, baseTarget, Attack.ORDINARY, 0, 1).amount() == 1L,
          "Zenith DamagePlusRate=-1.0 must settle to 1L without throwing");
      require(engine.roll(negEffectiveAttacker, baseTarget, Attack.ORDINARY, 0, 1).amount() == 1L,
          "Zenith DamagePlusRate=-1.5 must settle to 1L without throwing");
      rejectNonFinite(engine,
          new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000d, "DamagePlusRate", Double.NaN)),
          baseTarget, Attack.ORDINARY);
      rejectNonFinite(engine,
          new Actor(1, true, "PLAYER", Map.of("AttackPower", Double.MAX_VALUE, "DamagePlusRate", Double.MAX_VALUE)),
          baseTarget, Attack.ORDINARY);

      checkOrdinaryFormulaBoundaries(tables);
    } finally {
      deleteTree(resourceRoot);
    }
  }

  private static void checkOrdinaryFormulaBoundaries(FormulaTables tables) {
    var ordinary = new DamageFormulaEngine(tables);
    var boss = new Actor(1, false, "BOSS", Map.of("AttackPower", 10000d));
    var doubleReducedPlayer = new Actor(1, true, "PLAYER",
        Map.of("Armor", 0d, "DamageMinusRate", 1.5d, "DamageMinusRateFromBossMonster", 1.5d));
    long npcToPlayer = ordinary.roll(boss, doubleReducedPlayer, Attack.ORDINARY, 1, 1).amount();
    require(npcToPlayer == 1L,
        "double 1.5 damage reduction must clamp to 1L instead of flipping positive, got " + npcToPlayer);

    var debuffedPlayer = new Actor(1, true, "PLAYER",
        Map.of("AttackPower", 10000d, "DamagePlusRate", -1.5d));
    var reducedBoss = new Actor(1, false, "BOSS", Map.of("Armor", 0d, "DamageMinusRate", 1.5d));
    long playerToNpc = ordinary.roll(debuffedPlayer, reducedBoss, Attack.ORDINARY, 1, 1).amount();
    require(playerToNpc == 1L,
        "negative plusRate and over-1.0 minusRate must clamp to 1L, got " + playerToNpc);

    var noShieldPlayer = new Actor(1, true, "PLAYER", Map.of("Armor", 0d));
    var negShieldPlayer = new Actor(1, true, "PLAYER",
        Map.of("Armor", 0d, "IceShield_RemainArmor", -500d));
    var posShieldPlayer = new Actor(1, true, "PLAYER",
        Map.of("Armor", 0d, "IceShield_RemainArmor", 500d));
    long baseTaken = ordinary.roll(boss, noShieldPlayer, Attack.ORDINARY, 1, 1).amount();
    long negShieldTaken = ordinary.roll(boss, negShieldPlayer, Attack.ORDINARY, 1, 1).amount();
    long posShieldTaken = ordinary.roll(boss, posShieldPlayer, Attack.ORDINARY, 1, 1).amount();
    require(negShieldTaken == baseTaken,
        "negative IceShield_RemainArmor must not amplify damage: " + negShieldTaken + " vs " + baseTaken);
    require(posShieldTaken == baseTaken - 500L,
        "positive IceShield_RemainArmor must still reduce damage: " + posShieldTaken + " vs " + baseTaken);

    var negInfAttacker = new Actor(1, true, "PLAYER",
        Map.of("AttackPower", Double.MAX_VALUE, "BackAtkDmgRate", -2.0d));
    var backAttack = new Attack(1.0, true, false);
    boolean threw = false;
    try {
      ordinary.roll(negInfAttacker, new Actor(1, false, "NORMAL", Map.of("Armor", 0d)), backAttack, 1, 1);
    } catch (ArithmeticException expected) {
      threw = true;
    }
    require(threw, "-Infinity damage overflow must throw ArithmeticException instead of clamping to 1L");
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

  private static void clearPersistedSkillState(Database db) {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_skill_cooldown");
      st.execute("DELETE FROM character_combat_mp");
    } catch (Exception ignored) {
      // Tables are lazily initialized on first SkillCast invocation.
    }
  }

  private static void assertRatesAndPulse(Database db, Path root, double... expectedPerHit) {
    clearPersistedSkillState(db);
    Session session = actor();
    SkillCast caster = new SkillCast();
    long now = 1_000_000_000L;
    require(caster.start(db, root, session, castBody(MULTI_SKILL), now), "cast should open");
    SkillCast.Contact first = caster.take(now);
    require(first != null && first.segment() == 0, "first hit immediately eligible");
    require(Math.abs(first.rate() - expectedPerHit[0]) < 1e-9, "unexpected hit 0 rate " + first.rate());
    require(caster.take(now) == null, "same nanosecond must not drain segment 1");
    require(
        caster.take(now + 10_000_000L) == null,
        "10ms interval must be rejected under raised fallback pulse floor");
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
      checkProjectileCatalogFiltering(scratch, db);
    } finally {
      try (var walk = Files.walk(scratch)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static String typedProjectileRow(String id, String type, String rate) {
    String typeTag = type == null ? "" : "<Type value='" + type + "'/>";
    return "<item type='Test::Projectile'><Id value='" + id + "'/>"
        + typeTag + "<SkillIds value='" + MULTI_SKILL + "'/>"
        + "<AttackPowerRate value='" + rate + "'/></item>";
  }

  private static void checkProjectileCatalogFiltering(Path scratch, Database db) throws Exception {
    String imprintingOnlyXml = "<allm>"
        + typedProjectileRow("Foo_Imprinting_01", "ATTACK", "300")
        + typedProjectileRow("Foo_Imprinting_02", "ATTACK", "300")
        + typedProjectileRow("Foo_Imprinting_03", "ATTACK", "300")
        + typedProjectileRow("Foo_Imprinting_04", "ATTACK", "300")
        + typedProjectileRow("AuxDummy", "DUMMY", "9999")
        + "</allm>";
    Path imprintingOnly = skillRoot(scratch, "imprinting-only", imprintingOnlyXml);
    require(
        RegisteredProjectileCatalog.rates(imprintingOnly)
            .getOrDefault(MULTI_SKILL, java.util.List.of()).isEmpty(),
        "DUMMY and _Imprinting_ must be filtered out of XML catalog");
    require(!RegisteredProjectileCatalog.isUntrusted(imprintingOnly, MULTI_SKILL), "filtered clean");
    assertRatesAndPulse(db, imprintingOnly, 2.0d, 2.0d, 2.0d, 2.0d);

    String mixedXml = "<allm>"
        + typedProjectileRow("AuxDummy", "DUMMY", "0")
        + typedProjectileRow("Hit0", "ATTACK", "75")
        + typedProjectileRow("Foo_Imprinting_01", "ATTACK", "500")
        + typedProjectileRow("Hit1", "ATTACK", "125")
        + typedProjectileRow("Hit2", null, "50")
        + typedProjectileRow("Hit3", "ATTACK", "150")
        + "</allm>";
    Path mixed = skillRoot(scratch, "mixed-attack", mixedXml);
    require(!RegisteredProjectileCatalog.isUntrusted(mixed, MULTI_SKILL), "mixed attack clean");
    assertRatesAndPulse(db, mixed, 1.5d, 2.5d, 1.0d, 3.0d);

    String extremeXml = "<allm>"
        + typedProjectileRow("Hit0", "ATTACK", "50")
        + typedProjectileRow("Hit1", "ATTACK", "1e9")
        + typedProjectileRow("Hit2", "ATTACK", "50")
        + typedProjectileRow("Hit3", "ATTACK", "50")
        + "</allm>";
    Path extreme = skillRoot(scratch, "extreme-rate", extremeXml);
    require(RegisteredProjectileCatalog.isUntrusted(extreme, MULTI_SKILL), "1e9 rate untrusted");
    assertRatesAndPulse(db, extreme, 0.5d, 0.5d, 0.5d, 0.5d);

    checkLegacySqlProjectileFiltering(scratch);
  }

  private static void checkLegacySqlProjectileFiltering(Path scratch) throws Exception {
    Path noXmlRoot = skillRoot(scratch, "legacy-sql-filter", null);
    Path legacyDbFile = scratch.resolve("legacy-filter.sqlite");
    try (Database legacyDb = new Database(legacyDbFile.toString())) {
      try (var conn = legacyDb.open(); var sql = conn.createStatement()) {
        sql.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
        sql.execute("INSERT INTO account VALUES (1, 'caster')");
        sql.execute("CREATE TABLE game_character"
            + " (id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER, level INTEGER, delete_at TEXT)");
        sql.execute("INSERT INTO game_character VALUES (1, 1, 1, 60, NULL)");
        sql.execute("CREATE TABLE character_skill (character_id INTEGER, skill_id TEXT, level INTEGER)");
        sql.execute("INSERT INTO character_skill VALUES (1, '" + MULTI_SKILL + "', 1)");
        sql.execute("CREATE TABLE Projectile"
            + " (Id TEXT, Type TEXT, AttackPowerRate REAL, SkillIds TEXT,"
            + " src_file TEXT, _ordinal INTEGER, row_id INTEGER)");
        sql.execute("INSERT INTO Projectile VALUES"
            + " ('Foo_Imprinting_01', 'ATTACK', 300, '" + MULTI_SKILL + "', 'a.xml', 1, 1),"
            + " ('Foo_Imprinting_02', 'ATTACK', 300, '" + MULTI_SKILL + "', 'a.xml', 2, 2),"
            + " ('Foo_Imprinting_03', 'ATTACK', 300, '" + MULTI_SKILL + "', 'a.xml', 3, 3),"
            + " ('Foo_Imprinting_04', 'ATTACK', 300, '" + MULTI_SKILL + "', 'a.xml', 4, 4),"
            + " ('AuxDummy', 'DUMMY', 9999, '" + MULTI_SKILL + "', 'a.xml', 5, 5)");
      }
      assertRatesAndPulse(legacyDb, noXmlRoot, 2.0d, 2.0d, 2.0d, 2.0d);

      try (var conn = legacyDb.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO Projectile VALUES"
            + " ('Hit0', 'ATTACK', 75, '" + MULTI_SKILL + "', 'b.xml', 1, 10),"
            + " ('Hit1', 'ATTACK', 125, '" + MULTI_SKILL + "', 'b.xml', 2, 11),"
            + " ('Hit2', '', 50, '" + MULTI_SKILL + "', 'b.xml', 3, 12),"
            + " ('Hit3', NULL, 150, '" + MULTI_SKILL + "', 'b.xml', 4, 13)");
      }
      assertRatesAndPulse(legacyDb, noXmlRoot, 1.5d, 2.5d, 1.0d, 3.0d);

      try (var conn = legacyDb.open(); var sql = conn.createStatement()) {
        sql.execute("UPDATE Projectile SET AttackPowerRate = 1e9 WHERE Id = 'Hit1'");
      }
      assertRatesAndPulse(legacyDb, noXmlRoot, 0.5d, 0.5d, 0.5d, 0.5d);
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
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    StringBuilder npcLua = new StringBuilder("NpcStatus[\"MaxHp\"][1].Basis = 1000;\n")
        .append("NpcStatus[\"MaxHp\"].NORMAL = 1;\n");
    for (String stat : new String[] {
        "AttackPower", "Armor", "HitRating", "CriticalRating",
        "EvadeCriticalRating", "DamageFloatingRange", "EvadeRating",
        "Resist_Fire", "Resist_Ice", "Resist_Elec", "Resist_Dark", "Resist_Poison"}) {
      double basis = "AttackPower".equals(stat) ? 100.0 : 0.0;
      npcLua.append("NpcStatus[\"").append(stat).append("\"].Basis = ").append(basis).append(";\n")
          .append("NpcStatus[\"").append(stat).append("\"].Increment = 0;\n")
          .append("NpcStatus[\"").append(stat).append("\"].NORMAL = 1;\n");
    }
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), npcLua.toString(), StandardCharsets.ISO_8859_1);
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"),
        "RequiredArmorList[1] = 100;\n"
            + "RequiredArmorList[15] = 100;\n"
            + "Armor_BaseProbability = 0.05;\n"
            + "Armor_DeltaPerValueDiff = 0.05;\n"
            + "Armor_Min = 0.0;\n"
            + "Armor_Max = 0.8;\n"
            + "RequiredCriticalRatingList[1] = 100;\n"
            + "RequiredCriticalRatingList[15] = 100;\n"
            + "CriticalRating_BaseProbability = 0.05;\n"
            + "CriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "CriticalRating_Min = 0.0;\n"
            + "CriticalRating_Max = 1.0;\n"
            + "RequiredEvadeCriticalRatingList[1] = 100;\n"
            + "RequiredEvadeCriticalRatingList[15] = 100;\n"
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
      st.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_type TEXT, "
          + "Rank TEXT, ClassType TEXT, Level INTEGER, DeltaLevel INTEGER, RaceId TEXT, "
          + "src_file TEXT, Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      st.execute("CREATE TABLE NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
      st.execute("CREATE TABLE RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute("CREATE TABLE npc_vital_default(npc_id TEXT, absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      st.execute("CREATE TABLE npc_vital_race(race_id TEXT, hp_rate REAL)");
      st.execute("INSERT INTO Npc VALUES (1, 'GoblinFighter', '', 'NORMAL', 'NORMAL', 1, 0, "
          + "'GOBLIN', '', 'false', 'false', 'goblin.ai', '1')");
      st.execute("INSERT INTO npc_vital_default VALUES ('GoblinFighter', 50000.0, 1.0, 0)");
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
          + "(1, 'RatioBloodSacrifice', 1), (1, 'RatioManaSlash', 1),"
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

    clearPersistedSkillState(db);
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

  private static void checkGlobalCooldownGuard(
      Database db, Path root, EmbeddedChannel channel) {
    clearPersistedSkillState(db);
    byte[] warriorBody = castBody(WARRIOR_SKILL);
    byte[] genericBody = castBody(GENERIC_SKILL);
    long now = 3_000_000_000L;

    Session actor = makeSession(channel, 1, 250.0);
    SkillCast cast = new SkillCast();
    require(cast.start(db, root, actor, warriorBody, now), "first skill cast should succeed");
    require(actor.combatPlayerMp() == 480.0, "first skill cast debits MP");
    SkillCast.Contact firstPaid = cast.paidContact();
    require(firstPaid != null && WARRIOR_SKILL.equals(firstPaid.skillId()), "first window opened");
    require(firstPaid.castStartNanos() == now, "first paid contact must record castStartNanos");

    require(
        !cast.start(db, root, actor, genericBody, now + 1_000_000L),
        "second skill within 1ms must be rejected by GCD");
    require(actor.combatPlayerMp() == 480.0, "GCD rejection must not debit MP");
    require(
        cast.paidContact() == firstPaid,
        "GCD rejection must not overwrite active cast window");
    require(
        !cast.start(db, root, actor, genericBody, now + SkillCast.GLOBAL_COOLDOWN_NANOS - 1L),
        "second skill 1ns before GCD expiry must be rejected");
    require(actor.combatPlayerMp() == 480.0, "pre-expiry GCD rejection must not debit MP");

    SkillCast.Contact takenFirst = cast.take(now + 1_000_000L);
    require(
        takenFirst != null && WARRIOR_SKILL.equals(takenFirst.skillId()),
        "first cast window must remain consumable after rejected recast");
    require(takenFirst.castStartNanos() == now, "taken contact must preserve castStartNanos");

    require(
        cast.start(db, root, actor, genericBody, now + SkillCast.GLOBAL_COOLDOWN_NANOS),
        "second skill at GCD expiry must succeed");
    require(actor.combatPlayerMp() == 470.0, "second skill debits its own MP after GCD");
    require(
        cast.paidContact() != null && GENERIC_SKILL.equals(cast.paidContact().skillId()),
        "second skill opens its own window after GCD");
    require(
        cast.paidContact().castStartNanos() == now + SkillCast.GLOBAL_COOLDOWN_NANOS,
        "second cast must record its own castStartNanos");

    cast.reset();
    clearPersistedSkillState(db);
    long nearWrap = Long.MAX_VALUE - 50_000_000L;
    require(cast.start(db, root, actor, warriorBody, nearWrap), "wrap-around first cast succeeds");
    require(
        !cast.start(db, root, actor, genericBody, nearWrap + 100_000_000L),
        "wrap-safe GCD must reject across Long.MAX_VALUE overflow");
    require(
        cast.start(db, root, actor, genericBody, nearWrap + SkillCast.GLOBAL_COOLDOWN_NANOS),
        "wrap-safe GCD must release after GLOBAL_COOLDOWN_NANOS");
  }

  private static void checkNativeLaunchClockScaling() {
    NativeLaunchClock base = new NativeLaunchClock(300_000_000L, 100_000_000L, 600_000_000L);
    require(base.scaled(1.0d) == base, "1.0 attack speed must return identical clock instance");

    NativeLaunchClock faster = base.scaled(1.5d);
    require(faster.first() == 200_000_000L, "1.5x first launch must scale proportionally");
    require(faster.period() == 66_666_667L, "1.5x period must scale proportionally");
    require(faster.end() == 400_000_000L && faster.end() > faster.first(), "1.5x end must scale");

    NativeLaunchClock slower = base.scaled(0.5d);
    require(slower.first() == 600_000_000L, "0.5x first launch must double");
    require(slower.period() == 200_000_000L, "0.5x period must double");
    require(slower.end() == 1_200_000_000L && slower.end() > slower.first(), "0.5x end must double");

    NativeLaunchClock clampedSlow = base.scaled(0.1d);
    require(clampedSlow.equals(slower), "sub-minimum attack speed must clamp to 0.5x");

    NativeLaunchClock extremeFast = base.scaled(100.0d);
    require(extremeFast.first() == 120_000_000L, "100x attack speed must clamp to 2.5x first");
    require(
        extremeFast.period() == 40_000_000L
            && extremeFast.period() >= NativeLaunchClock.MIN_SCALED_PULSE_NANOS,
        "100x attack speed must clamp period and never degrade to 0ms");
    require(
        extremeFast.end() == 240_000_000L && extremeFast.end() > extremeFast.first(),
        "100x attack speed must clamp end");

    NativeLaunchClock shortPeriod = new NativeLaunchClock(100_000_000L, 30_000_000L, 200_000_000L);
    NativeLaunchClock floored = shortPeriod.scaled(100.0d);
    require(
        floored.period() == NativeLaunchClock.MIN_SCALED_PULSE_NANOS,
        "scaled period must respect MIN_SCALED_PULSE_NANOS floor");
    require(floored.end() > floored.first(), "floored clock must preserve end > first");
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

    // 进图满血哨兵 -1.0 释放固定扣血与比例扣血技能应按权威 MaxHp 结算并写回新血量
    Session sentinelFlatHp = makeSession(channel, 1, -1.0);
    SkillCast sentinelFlatCast = new SkillCast();
    require(sentinelFlatCast.start(db, root, sentinelFlatHp, bloodBody, now),
        "-1.0 满血哨兵释放固定扣血技能应成功");
    require(sentinelFlatHp.combatPlayerHp() == 900.0,
        "-1.0 满血哨兵固定扣血应按 MaxHp(1000)-100=900 写回，实际=" + sentinelFlatHp.combatPlayerHp());
    require(sentinelFlatHp.combatPlayerMp() == 485.0, "-1.0 满血哨兵固定扣血应同步扣除 MP");

    byte[] ratioBloodBody = castBody(RATIO_BLOOD_SKILL);
    Session sentinelRatioHp = makeSession(channel, 1, -1.0);
    SkillCast sentinelRatioCast = new SkillCast();
    require(sentinelRatioCast.start(db, root, sentinelRatioHp, ratioBloodBody, now),
        "-1.0 满血哨兵释放比例扣血技能应成功");
    require(sentinelRatioHp.combatPlayerHp() == 900.0,
        "-1.0 满血哨兵比例扣血应按 MaxHp(1000)-100=900 写回，实际=" + sentinelRatioHp.combatPlayerHp());
    require(sentinelRatioHp.combatPlayerMp() == 490.0, "-1.0 满血哨兵比例扣血应同步扣除 MP");

    Session sentinelInsufficientMaxHp = makeSession(channel, 1, -1.0);
    sentinelInsufficientMaxHp.actorStatusValues(Map.of("MaxHp", 100.0, "MaxMp", 500.0));
    require(!new SkillCast().start(db, root, sentinelInsufficientMaxHp, bloodBody, now),
        "-1.0 满血哨兵若 MaxHp-hpCost 低于安全血线必须拒绝");
    require(sentinelInsufficientMaxHp.combatPlayerHp() == -1.0
        && sentinelInsufficientMaxHp.combatPlayerMp() == 500.0,
        "被拒的 -1.0 扣血技能不得改动 HP 或 MP");

    Session sentinelMissingMaxHp = makeSession(channel, 1, -1.0);
    sentinelMissingMaxHp.actorStatusValues(Map.of("MaxMp", 500.0));
    require(!new SkillCast().start(db, root, sentinelMissingMaxHp, bloodBody, now),
        "-1.0 满血哨兵缺少权威 MaxHp 时必须拒绝扣血技能");
    require(sentinelMissingMaxHp.combatPlayerHp() == -1.0
        && sentinelMissingMaxHp.combatPlayerMp() == 500.0,
        "缺少 MaxHp 被拒时不得改动 HP 或 MP");
  }

  private static void checkResetSentinelMpAndRatioMpCost(
      Database db, Path root, EmbeddedChannel channel) {
    byte[] warriorBody = castBody(WARRIOR_SKILL);
    long now = 4_000_000_000L;
    Session actor = makeSession(channel, 1, -1.0);
    SkillCast cast = new SkillCast();
    require(cast.start(db, root, actor, warriorBody, now), "首局施法应成功");
    require(actor.combatPlayerMp() == 480.0, "首局施法后应余 480 MP");

    cast.reset();
    actor.combatPlayerMp(-1.0);
    require(cast.start(db, root, actor, warriorBody, now + 100_000L),
        "reset 后跨局 -1.0 MP 哨兵应允许立即施法");
    require(actor.combatPlayerMp() == 480.0,
        "reset 后 -1.0 MP 必须按 MaxMp(500) 重置而非复用上局残蓝 480，实际=" + actor.combatPlayerMp());

    int ratioHash = ItemHash.of(RATIO_MP_SKILL);
    int warriorHash = ItemHash.of(WARRIOR_SKILL);
    require(SkillCast.mpCost(root, ratioHash, 500.0) == 30L,
        "比例蓝耗 0.06 * 500 应换算为 30L");
    require(SkillCast.mpCost(root, ratioHash, 505.0) == 31L,
        "比例蓝耗 0.06 * 505 应向上取整为 31L");
    require(SkillCast.mpCost(root, ratioHash, 0.0) == 0L,
        "缺少有效 MaxMp 时比例蓝耗应返回 0L");
    require(SkillCast.mpCost(root, warriorHash, 500.0) == 20L,
        "固定蓝耗 20 应保持 20L");
    require(SkillCast.mpCost(root, warriorHash) == 20L,
        "旧 2 参数固定蓝耗重载应保持 20L");
  }

  private static void checkBlessingsSentinelAndExpiredRenewal(Path scratch, Path root)
      throws Exception {
    Path soloDbPath = scratch.resolve("blessing-sentinel.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database soloDb = new Database(soloDbPath.toString(), solo)) {
      try (var conn = soloDb.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL, "
            + "level INTEGER NOT NULL, delete_at TEXT)");
        st.execute("CREATE TABLE character_skill("
            + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL)");
        st.execute("CREATE TABLE StageInfo("
            + "Id TEXT NOT NULL, StageType TEXT NOT NULL, IsPractice TEXT, Practice_Enable TEXT)");
        st.execute("INSERT INTO account(id, login) VALUES (1, 'hero')");
        st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) "
            + "VALUES (1, 1, 1, 15, NULL)");
        st.execute("INSERT INTO character_skill(character_id, skill_id, level) "
            + "VALUES (1, 'WarriorSlash', 2)");
        st.execute("INSERT INTO StageInfo(Id, StageType, IsPractice, Practice_Enable) "
            + "VALUES ('Ep01Stage01', 'STAGE', 'false', 'false')");
      }

      Session session = makeSession(channel, 1, -1.0);
      session.currentStage("Ep01Stage01");
      session.dungeonRunId("run-sentinel-1");
      session.dungeonDifficulty(0);

      SkillBlessingBook.Row row = new SkillBlessingBook.Row(
          WARRIOR_SKILL, "Use.xml", "F_WARRIOR", "Act1", 10, 3, 5, 1,
          "F_WARRIOR", "Act1", 0.05, 0.20, "Buff_Test", "Buff.xml", "icon", "name",
          "Delta_Test", "AttackPower", 100.0);
      SkillBlessingBook.Entry entry = new SkillBlessingBook.Entry(row, Map.of("AttackPower", 100.0));
      Constructor<SkillBlessingBook> bookCtor =
          SkillBlessingBook.class.getDeclaredConstructor(Database.class, Path.class, Map.class);
      bookCtor.setAccessible(true);
      SkillBlessingBook book = bookCtor.newInstance(
          soloDb, root.toAbsolutePath().normalize(), Map.of(WARRIOR_SKILL, entry));

      Field currentField = SkillBlessings.class.getDeclaredField("current");
      currentField.setAccessible(true);
      SkillBlessings blessings = new SkillBlessings(session.stageRoom().combat(), session);
      SkillCast.Contact contact = new SkillCast.Contact(1.0, "", "", WARRIOR_SKILL, 1L, 0);
      List<Packet> emitted = new ArrayList<>();

      // 死亡状态 (hp == 0.0) 仍应被拒绝
      session.combatPlayerHp(0.0);
      long t0 = System.nanoTime();
      blessings.paid(soloDb, root, session, contact, book, t0, emitted::add);
      require(currentField.get(blessings) == null, "hp == 0.0 时不得挂载祝福");

      // 满血哨兵 (hp == -1.0) 应允许挂载祝福
      session.combatPlayerHp(-1.0);
      blessings.paid(soloDb, root, session, contact, book, t0, emitted::add);
      Object firstEffect = currentField.get(blessings);
      require(firstEffect != null, "hp == -1.0 满血哨兵应允许挂载祝福");

      // 未过期前重复施法保持单层上限，不得覆盖 current
      long beforeEnd = t0 + 100_000_000L;
      blessings.paid(soloDb, root, session, contact, book, beforeEnd, emitted::add);
      require(currentField.get(blessings) == firstEffect, "未过期祝福期间不得重复挂载覆盖");

      // 超过 end（delay 0.05s + duration 0.20s = 0.25s）后应先清理过期槽位并允许立即续杯
      long afterEnd = t0 + 300_000_000L;
      blessings.paid(soloDb, root, session, contact, book, afterEnd, emitted::add);
      Object renewedEffect = currentField.get(blessings);
      require(renewedEffect != null && renewedEffect != firstEffect,
          "旧祝福过期后应清理过期槽位并允许立即续杯");
      blessings.clear();
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static byte[] buildHitReport(int[]... targetAttackerPairs) {
    PacketWriter writer = new PacketWriter()
        .u32(CombatHandler.HIT_MAGIC)
        .u32(targetAttackerPairs.length);
    for (int[] pair : targetAttackerPairs) {
      byte[] entry = new byte[109];
      java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(entry).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      buf.putInt(8, pair[0]);
      buf.putInt(12, pair[1]);
      writer.bytes(entry);
    }
    return writer.u8(0).u16(0).toByteArray();
  }

  private static void checkHitReportExGaugeCharging(
      Database db, Path root, EmbeddedChannel channel) throws InterruptedException {
    NpcClassifier.bindSources(root.toString(), db);
    Session session = makeSession(channel, 1, 10000.0);
    session.villageEntry(false);
    session.currentStage("ExChargeStage");
    session.dungeonRunId("ex-charge-run");
    session.actorStatusValues(Map.of(
        "MaxHp", 10000.0, "MaxMp", 500.0, "AttackPower", 500.0, "Armor", 0.0, "AttackSpeed", 1.0));
    StageCombatState combat = session.stageRoom().combat();
    combat.bindCombat(db, root, session, 1, 15, "NORMAL");

    int playerSerial = session.playerSerial();
    int monsterSerial = 9001;
    session.scenePosition(new float[] {100f, 0f, 100f});
    session.lootPosition(monsterSerial, new float[] {150f, 0f, 100f});
    session.questNpc(monsterSerial, "GoblinFighter");
    CombatHandler.noteFrame(
        session, 1, 0xF704, CombatHandler.buildCreatePopInfoNpc(0, monsterSerial, 0, 50000L, 50000L));

    long awakeningBefore = Phase8GameplayRouter.serverAwakeningGauge(1);
    double hpBefore = session.combatPlayerHp();
    int monsterHits = CombatHandler.onHitReport(
        session, buildHitReport(new int[] {playerSerial, monsterSerial}), (op, body) -> {});
    require(monsterHits == 1, "monster hit against player should apply");
    require(session.combatPlayerHp() < hpBefore, "monster hit should reduce player HP");
    require(CombatHandler.exGauge(session) == 0.0,
        "monster hit against player must not charge EX gauge, got " + CombatHandler.exGauge(session));
    require(Phase8GameplayRouter.serverAwakeningGauge(1) == awakeningBefore,
        "monster hit against player must not charge awakening gauge");

    require(combat.useSkill(session, castBody(WARRIOR_SKILL)), "normal skill cast should succeed");
    int normalHits = CombatHandler.onHitReport(
        session, buildHitReport(new int[] {monsterSerial, playerSerial}), (op, body) -> {});
    require(normalHits == 1, "normal skill hit against monster should apply");
    require(CombatHandler.exGauge(session) == 10.0,
        "normal player hit should charge +10.0 EX gauge, got " + CombatHandler.exGauge(session));
    require(Phase8GameplayRouter.serverAwakeningGauge(1) == awakeningBefore + 10L,
        "normal player hit should charge +10 awakening gauge");

    double hpBeforeMixed = session.combatPlayerHp();
    int mixedHits = CombatHandler.onHitReport(
        session,
        buildHitReport(
            new int[] {monsterSerial, playerSerial},
            new int[] {playerSerial, monsterSerial}),
        (op, body) -> {});
    require(mixedHits == 2, "mixed packet should apply both player and monster hits");
    require(session.combatPlayerHp() < hpBeforeMixed, "mixed packet monster hit should reduce player HP");
    require(CombatHandler.exGauge(session) == 20.0,
        "mixed packet should charge only +10.0 for player hit, got " + CombatHandler.exGauge(session));
    require(Phase8GameplayRouter.serverAwakeningGauge(1) == awakeningBefore + 20L,
        "mixed packet should charge only +10 awakening gauge for player hit");

    byte[] playerHitPacket = buildHitReport(new int[] {monsterSerial, playerSerial});
    for (int i = 0; i < 8; i++) {
      if (i % 2 == 0) {
        Thread.sleep(110L);
      }
      require(CombatHandler.onHitReport(session, playerHitPacket, (op, body) -> {}) == 1,
          "charging hit " + i + " should apply");
    }
    require(CombatHandler.exGauge(session) == 100.0,
        "10 total non-EX player hits should reach 100.0 EX gauge");
    require(Phase8GameplayRouter.serverAwakeningGauge(1) == awakeningBefore + 100L,
        "10 total non-EX player hits should charge +100 awakening gauge");

    Thread.sleep(160L);
    require(combat.useSkill(session, castBody(EX_SKILL)), "EX skill cast at 100.0 gauge should succeed");
    require(CombatHandler.exGauge(session) == 0.0, "EX skill cast must debit EX gauge to 0.0");
    int exHits = CombatHandler.onHitReport(session, playerHitPacket, (op, body) -> {});
    require(exHits == 1, "EX skill hit against monster should apply");
    require(CombatHandler.exGauge(session) == 0.0,
        "EX skill hit must not self-recharge EX gauge, got " + CombatHandler.exGauge(session));
    require(Phase8GameplayRouter.serverAwakeningGauge(1) == awakeningBefore + 100L,
        "EX skill hit must not charge awakening gauge");
  }

  private static void checkCastGuards() throws Exception {
    Path scratch = Files.createTempDirectory("zenith-cast-boundary-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Path root = writeSkillFixture(scratch);
      Database db = seedCastDatabase(scratch);
      checkHpGuards(db, root, channel);
      checkClassLevelAndCooldownGuards(db, root, channel);
      checkGlobalCooldownGuard(db, root, channel);
      checkNativeLaunchClockScaling();
      checkExGaugeAndNonMpCostGuards(db, root, channel);
      checkResetSentinelMpAndRatioMpCost(db, root, channel);
      checkBlessingsSentinelAndExpiredRenewal(scratch, root);
      checkHitReportExGaugeCharging(db, root, channel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void checkProjectileSpecAndCastStartNanos() throws Exception {
    require(
        new SkillCast.Contact(1.0, "Fire", "Slash").castStartNanos() == 0L,
        "3-arg Contact constructor defaults castStartNanos to 0");
    require(
        new SkillCast.Contact(1.0, "Fire", "Slash", "SK_SNIPE", 1L, 0).castStartNanos() == 0L,
        "6-arg Contact constructor defaults castStartNanos to 0");

    Path scratch = Files.createTempDirectory("proj-spec-boundary-");
    try {
      Path missingDir = scratch.resolve("does-not-exist");
      require(
          RegisteredProjectileCatalog.spec(missingDir, "SK_SNIPE")
              .equals(RegisteredProjectileCatalog.ProjectileSpec.CONSERVATIVE),
          "missing root directory must return CONSERVATIVE spec");

      Path badManifest = scratch.resolve("bad-manifest");
      Files.createDirectories(badManifest.resolve("Common/Database"));
      Files.writeString(
          badManifest.resolve("Common/Database/ProjectileList.xml"),
          "<allm><broken",
          StandardCharsets.UTF_8);
      require(
          RegisteredProjectileCatalog.spec(badManifest, "SK_SNIPE")
              .equals(RegisteredProjectileCatalog.ProjectileSpec.CONSERVATIVE),
          "broken ProjectileList.xml must not throw ISE and must return CONSERVATIVE spec");

      Path malformedRoot = skillRoot(scratch, "spec-malformed", "<allm><broken");
      require(
          RegisteredProjectileCatalog.spec(malformedRoot, "SK_SNIPE")
              .equals(RegisteredProjectileCatalog.ProjectileSpec.CONSERVATIVE),
          "malformed projectile XML must return CONSERVATIVE spec");

      String untrustedXml =
          "<allm><item type='Test::Projectile'><Id value='BadRate'/><SkillIds value='SK_SNIPE'/>"
              + "<AttackPowerRate value='0'/><MaxHitCount value='16'/><Range value='3000'/></item></allm>";
      Path untrustedRoot = skillRoot(scratch, "spec-untrusted", untrustedXml);
      require(
          RegisteredProjectileCatalog.spec(untrustedRoot, "SK_SNIPE")
              .equals(RegisteredProjectileCatalog.ProjectileSpec.CONSERVATIVE),
          "untrusted skill must return CONSERVATIVE spec");

      String snipeXml =
          "<allm>"
              + "<item type='Test::Projectile'><Id value='SnipeMain'/><SkillIds value='SK_SNIPE'/>"
              + "<AttackPowerRate value='100'/><MaxHitCount value='1'/>"
              + "<Range value='500'/><LifeTime value='1.0'/></item>"
              + "<item type='Test::Projectile'><Id value='SnipeAux'/><SkillIds value='SK_SNIPE'/>"
              + "<AttackPowerRate value='100'/></item>"
              + "</allm>";
      Path snipeRoot = skillRoot(scratch, "spec-snipe", snipeXml);
      var snipeSpec = RegisteredProjectileCatalog.spec(snipeRoot, "SK_SNIPE");
      require(
          snipeSpec.maxPierce() == 1
              && snipeSpec.maxRange() == 500.0
              && snipeSpec.lifeTime() == 1.0
              && snipeSpec.speed() == 0.0,
          "auxiliary projectile omitting fields must not inflate main spec, got " + snipeSpec);
    } finally {
      deleteTree(scratch);
    }
  }

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native mode required");
    checkEnvelope();
    checkMap();
    checkZenithDamageBoundaries();
    checkFallbackAndPulse();
    checkProjectileSpecAndCastStartNanos();
    checkCastGuards();
    System.out.println("PASS ZenithCastBoundaryRegression: all cast, damage, pulse, and guard boundaries");
  }
}
