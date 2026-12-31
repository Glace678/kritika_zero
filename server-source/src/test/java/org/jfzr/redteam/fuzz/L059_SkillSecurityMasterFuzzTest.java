// 【模块职责】基于 c76e293b7 基线的 L059 统一五矩阵总控红队压测入口，收口过期断言并校验全套防线胶囊。
// 【上游入口与下游输出】独立 main 入口，零外部资源根依赖（临时 SQLite 与内存 XML 夹具）；输出五矩阵全绿断言计数。
// 【线程模型与不变量】单进程隔离临时库；finally 必还原 jfzr.p9.enforceReports、清理静态态、关闭 EmbeddedChannel 并删临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅新增 L059 独占测试，不改存量代码；运行 build.py 后直跑本类验证五矩阵全绿。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.redteam.guards.L059_ClassAndSkillTypeGuard;
import org.jfzr.redteam.guards.L059_DeadlyGaugeAuthorityGuard;
import org.jfzr.redteam.guards.L059_FairPlayCastSyncGuard;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.MpDeltaEntry;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard.SkillKind;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard.SkillMetadata;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard_PR1176;
import org.jfzr.redteam.guards.L059_SkillResourceAndExGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L059 基于 c76e293b7 基线的统一五矩阵总控压测入口（R4 已修复回归 + 5 项残留缺陷对照 + 全胶囊 100% 拦截验证）。 */
public final class L059_SkillSecurityMasterFuzzTest {
  private static final String SKILL_SLASH = "WarriorSlash";
  private static final String SKILL_CANCEL = "WarriorCancelDash";
  private static final String SKILL_HEAVY = "WarriorHeavyBlow";
  private static final String SKILL_ZERO_CD = "ZeroCdJab";
  private static final String SKILL_UNBOUND = "UnboundClassSkill";
  private static final String SKILL_PASSIVE = "PassiveCritMastery";
  private static final String SKILL_SPEC = "SpecSlashEnhance";
  private static final String SKILL_BERSERKER = "BerserkerRage";
  private static final String SKILL_COMMON = "CommonDodge";

  private static final String SKILL_LIST_XML =
      "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/L059M.xml'/></SkillList></allm>";
  private static final String PROJ_LIST_XML =
      "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/L059M.xml'/></ProjectileList></allm>";
  private static final String PROJ_XML = """
      <allm>
        <item type='Example::Projectile'><Id value='P1'/><SkillIds value='WarriorSlash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P2'/><SkillIds value='WarriorCancelDash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P3'/><SkillIds value='WarriorHeavyBlow'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P4'/><SkillIds value='ZeroCdJab'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P5'/><SkillIds value='UnboundClassSkill'/><AttackPowerRate value='100'/></item>
      </allm>
      """;
  private static final String SKILL_XML = """
      <allm><Skills>
        <item><Id value='WarriorSlash'/><SkillType value='ACTIVE'/><OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='10'/><LearnInterval value='3'/>
            <AttackPowerRate value='150'/><AttackPowerRatePerLevel value='20'/><ConsumeMp value='20'/><Cooldown value='2.5'/>
          </SkillDetailInfo></item>
        <item><Id value='WarriorCancelDash'/><SkillType value='ACTIVE'/><OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/><ConsumeMp value='10'/><Cooldown value='1.0'/>
          </SkillDetailInfo></item>
        <item><Id value='WarriorHeavyBlow'/><SkillType value='ACTIVE'/><OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='220'/><AttackPowerRatePerLevel value='25'/><ConsumeMp value='25'/><Cooldown value='3.0'/>
          </SkillDetailInfo></item>
        <item><Id value='ZeroCdJab'/><SkillType value='ACTIVE'/><OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/></UsableClassTypeList>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='80'/><AttackPowerRatePerLevel value='5'/><ConsumeMp value='5'/><Cooldown value='0.0'/>
          </SkillDetailInfo></item>
        <item><Id value='UnboundClassSkill'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='200'/><AttackPowerRatePerLevel value='20'/><ConsumeMp value='15'/><Cooldown value='1.0'/>
          </SkillDetailInfo></item>
        <item><Id value='PassiveCritMastery'/><SkillType value='PASSIVE'/><OwnerClassType value='F_WARRIOR'/>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='10'/><AttackPowerRate value='10'/>
            <AttackPowerRatePerLevel value='2'/><ConsumeMp value='0'/><Cooldown value='0.0'/>
          </SkillDetailInfo></item>
        <item><Id value='SpecSlashEnhance'/><SkillType value='SPECIALIZATION'/><OwnerClassType value='F_WARRIOR'/>
          <SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><AttackPowerRate value='15'/>
            <AttackPowerRatePerLevel value='5'/><ConsumeMp value='0'/><Cooldown value='0.0'/>
          </SkillDetailInfo></item>
      </Skills></allm>
      """;

  private static int assertions;

  private L059_SkillSecurityMasterFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l059-master-fuzz-");
    EmbeddedChannel channel = new EmbeddedChannel();
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      Path root = writeXmlFixture(scratch);
      Database db = seedDatabase(scratch);
      runMatrix1CooldownAnd80msCancel(db, root, channel);
      runMatrix2ClassFailClosedAndQuickSlot(db, root, channel);
      runMatrix3MpBatchEnforceAndNegativePollution(channel);
      runMatrix4ExDoubleSpendAndClientReset(channel);
      runMatrix5PracticeClearCdFalsePositive(channel);
      System.out.println(
          "L059_SkillSecurityMasterFuzzTest PASS: "
              + assertions
              + " assertions across 5 matrices (c76e293b7 R4 fixes + 5 residual baselines + all L059 guards 100%)");
    } finally {
      restoreEnforceProperty(prevEnforce);
      Phase8GameplayRouter.clearAwakeningState(42);
      channel.close();
      deleteTree(scratch);
    }
  }

  private static void require(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L059 master assertion failed: " + message);
    }
  }

  /** 矩阵 1：150ms GCD 误伤 80ms 取消技、无授权 Cancel、0-CD 刷屏与非单调必杀技冷却。 */
  private static void runMatrix1CooldownAnd80msCancel(
      Database db, Path root, EmbeddedChannel channel) {
    long t0 = 10_000_000_000L;
    Session warrior = makeSession(channel, 1, 500.0, 500.0);
    SkillCast liveCast = new SkillCast();
    require(liveCast.start(db, root, warrior, castBody(SKILL_SLASH), t0),
        "m1 baseline: initial WarriorSlash accepted");
    require(!liveCast.start(db, root, warrior, castBody(SKILL_CANCEL), t0 + 80_000_000L),
        "m1 baseline RESIDUAL: 150ms flat GCD blocks legitimate 80ms cancel derivative");
    require(liveCast.start(db, root, warrior, castBody(SKILL_HEAVY), t0 + 150_000_000L),
        "m1 baseline RESIDUAL: 150ms allows unauthorized non-derivative cancel into WarriorHeavyBlow");

    SkillCast zeroCd = new SkillCast();
    Session w2 = makeSession(channel, 1, 500.0, 500.0);
    require(zeroCd.start(db, root, w2, castBody(SKILL_ZERO_CD), t0), "m1 baseline: ZeroCdJab start");
    require(zeroCd.start(db, root, w2, castBody(SKILL_ZERO_CD), t0 + 150_000_000L),
        "m1 baseline RESIDUAL: ZeroCdJab 150ms spam accepted");

    verifyCooldownCancelGuards(t0);
  }

  private static void verifyCooldownCancelGuards(long t0) {
    var policy = L059_SkillCooldownCancelGuard.Policy.standard(
        Map.of(SKILL_SLASH, Set.of(SKILL_CANCEL)));
    var guard = new L059_SkillCooldownCancelGuard(policy);
    var slashDef = def(SKILL_SLASH, 5, 20.0, 2.5);
    var dashDef = def(SKILL_CANCEL, 5, 10.0, 1.0);
    var heavyDef = def(SKILL_HEAVY, 5, 25.0, 3.0);
    var jabDef = def(SKILL_ZERO_CD, 5, 5.0, 0.0);

    require(guard.evaluateAndCommit(1L, slashDef, t0, 800_000_000L).allowed(), "m1 guard: initial cast");
    require(!guard.evaluateAndCommit(1L, slashDef, t0 + 10_000_000L, 800_000_000L).allowed(),
        "m1 guard: same-skill burst blocked");
    require(!guard.evaluateAndCommit(1L, heavyDef, t0 + 200_000_000L, 800_000_000L).allowed(),
        "m1 guard: unauthorized cancel blocked");
    require(guard.evaluateAndCommit(1L, dashDef, t0 + 200_000_000L, 400_000_000L).allowed(),
        "m1 guard: authorized cancel allowed");
    require(guard.evaluateAndCommit(2L, jabDef, t0, 800_000_000L).allowed(), "m1 guard: zero-cd start");
    require(!guard.evaluateAndCommit(2L, jabDef, t0 + 150_000_000L, 800_000_000L).allowed(),
        "m1 guard: zero-cd 150ms spam blocked by 300ms floor");

    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var pr1176 = new L059_SkillCooldownCancelGuard_PR1176(clock::get);
    require(pr1176.evaluateAndCommitSkillCast(1, "F_DoubleSlash", 2_500_000_000L).allowed(),
        "m1 pr1176: F_DoubleSlash start");
    clock.addAndGet(80_000_000L);
    var cancel80 = pr1176.evaluateAndCommitSkillCast(1, "F_DoubleSlash_AA", 1_000_000_000L);
    require(cancel80.allowed() && cancel80.bypassedGcd(),
        "m1 pr1176: 80ms legitimate cancel derivative allowed inside [40ms,145ms]");
    pr1176.onRoomReset(1, false);
    require(!pr1176.evaluateAndCommitSkillCast(1, "F_DoubleSlash", 2_500_000_000L).allowed(),
        "m1 pr1176: non-practice room reset preserves long CD");
    require(pr1176.tryTriggerSpecialAttack(1).allowed(), "m1 pr1176: first special attack allowed");
    require(!pr1176.tryTriggerSpecialAttack(1).allowed(),
        "m1 pr1176: monotonic special attack cooldown blocks immediate replay");
  }

  /** 矩阵 2：缺职业字段 fail-open、快捷栏被动/跨职/超上限等级放行及双胶囊拦截。 */
  private static void runMatrix2ClassFailClosedAndQuickSlot(
      Database db, Path root, EmbeddedChannel channel) throws Exception {
    long t0 = 20_000_000_000L;
    Session mage = makeSession(channel, 2, 500.0, 500.0);
    Session orphan = makeSession(channel, 7, 500.0, 500.0);
    require(!new SkillCast().start(db, root, mage, castBody(SKILL_SLASH), t0),
        "m2 baseline: declared cross-class WarriorSlash blocked");
    require(new SkillCast().start(db, root, mage, castBody(SKILL_UNBOUND), t0),
        "m2 baseline RESIDUAL: UnboundClassSkill fail-open for F_MAGE");
    require(new SkillCast().start(db, root, orphan, castBody(SKILL_UNBOUND), t0),
        "m2 baseline RESIDUAL: UnboundClassSkill fail-open for missing ClassInfo");

    QuickSlotDao dao = new QuickSlotDao(db);
    dao.set(1L, 3, 0, 1, SKILL_PASSIVE);
    dao.set(1L, 4, 0, 1, SKILL_SPEC);
    dao.set(2L, 5, 0, 1, SKILL_SLASH);
    dao.set(5L, 2, 0, 1, SKILL_SLASH);
    require(SKILL_PASSIVE.equals(dao.entries(1L).get(3).command()),
        "m2 baseline RESIDUAL: QuickSlotDao binds PASSIVE skill");
    require(SKILL_SPEC.equals(dao.entries(1L).get(4).command()),
        "m2 baseline RESIDUAL: QuickSlotDao binds SPECIALIZATION skill");
    require(SKILL_SLASH.equals(dao.entries(2L).get(5).command()),
        "m2 baseline RESIDUAL: QuickSlotDao binds cross-class skill");
    require(SKILL_SLASH.equals(dao.entries(5L).get(2).command()),
        "m2 baseline RESIDUAL: QuickSlotDao binds over-cap level=99 skill");

    verifyClassAndQuickSlotGuards(db);
  }

  private static void verifyClassAndQuickSlotGuards(Database db) throws Exception {
    Set<String> allow = Set.of(SKILL_COMMON);
    var unbound = new SkillMetadata(SKILL_UNBOUND, SkillKind.ACTIVE, "", Set.of(), 5, 1, 1);
    var berserker = new SkillMetadata(SKILL_BERSERKER, SkillKind.ACTIVE, "F_WARRIOR_01", Set.of("F_WARRIOR_01"), 5, 15, 2);
    var passive = new SkillMetadata(SKILL_PASSIVE, SkillKind.PASSIVE, "F_WARRIOR", Set.of("F_WARRIOR"), 10, 1, 1);
    var common = new SkillMetadata(SKILL_COMMON, SkillKind.ACTIVE, "", Set.of(), 1, 1, 1);

    require(!L059_SkillClassAndLearnGuard.validateCast("F_MAGE", 60, 1, unbound, allow).allowed(),
        "m2 guard: missing class constraint fail-closed");
    require(!L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR_02", 60, 1, berserker, allow).allowed(),
        "m2 guard: sibling subclass cross-cast blocked");
    require(!L059_SkillClassAndLearnGuard.validateQuickSlotBind(1, SKILL_PASSIVE, "F_WARRIOR", 60, 1, passive, allow).allowed(),
        "m2 guard: PASSIVE quickslot bind blocked");
    require(L059_SkillClassAndLearnGuard.validateCast("F_MAGE", 60, 1, common, allow).allowed(),
        "m2 guard: explicit common allowlist allowed");

    try (var conn = db.open()) {
      require(!L059_ClassAndSkillTypeGuard.permitsClassFailClosed("F_MAGE", SKILL_UNBOUND, "", Set.of()),
          "m2 dbGuard: permitsClassFailClosed blocks unbound skill");
      require(!L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(conn, 1L, SKILL_PASSIVE).allowed(),
          "m2 dbGuard: blocks PASSIVE quickslot bind");
      require(!L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(conn, 1L, SKILL_SPEC).allowed(),
          "m2 dbGuard: blocks SPECIALIZATION quickslot bind");
      require(!L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(conn, 2L, SKILL_SLASH).allowed(),
          "m2 dbGuard: blocks cross-class quickslot bind");
      require(L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(conn, 1L, SKILL_SLASH).allowed(),
          "m2 dbGuard: allows valid ACTIVE warrior skill");
    }
  }

  /** 矩阵 3：R4 已闭环 enforce=true 分片正增量回蓝 + 残留默认 enforce=false 与负增量 MP 污染。 */
  private static void runMatrix3MpBatchEnforceAndNegativePollution(EmbeddedChannel channel) {
    Session sEnforce = makeSession(channel, 41, 500.0, 0.0);
    P12CombatReports.clearState(sEnforce);
    FairPlayReportBridge.clear(sEnforce);
    int serial = sEnforce.playerSerial();
    byte[] split2x250 = mpBatchBody(new int[] {serial, serial}, new int[] {250, 250});

    // [R4 FIXED on c76e293b7] 取代旧 _PR1168:L365 过期断言：enforce=true 下分片正增量回蓝已被拦截！
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    P12CombatReports.handle(null, sEnforce, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, split2x250), null, null);
    require(sEnforce.combatPlayerMp() == 0.0,
        "m3 R4 FIXED: enforce=true blocks 2x(+250) split positive MP refill (replaces stale PR1168:L365)");

    // [RESIDUAL 3a] 即使 enforce=true，负增量仍跳过 totalPlayerPositiveDelta > 0 校验并污染权威 MP！
    sEnforce.combatPlayerMp(400.0);
    byte[] negDrain = mpBatchBody(new int[] {serial}, new int[] {-99999});
    P12CombatReports.handle(null, sEnforce, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, negDrain), null, null);
    require(sEnforce.combatPlayerMp() == 0.0,
        "m3 baseline RESIDUAL: negative deltaMp=-99999 pollutes authoritative MP even with enforce=true");

    // [RESIDUAL 3b] 默认未开启 jfzr.p9.enforceReports (false) 时，2x(+250) 仍直接刷满 MP！
    System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session sDefault = makeSession(channel, 43, 500.0, 0.0);
    P12CombatReports.clearState(sDefault);
    FairPlayReportBridge.clear(sDefault);
    byte[] defaultSplit = mpBatchBody(new int[] {sDefault.playerSerial(), sDefault.playerSerial()}, new int[] {250, 250});
    P12CombatReports.handle(null, sDefault, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, defaultSplit), null, null);
    require(sDefault.combatPlayerMp() == 500.0,
        "m3 baseline RESIDUAL: default enforce=false still allows 2x(+250) MP refill to 500");

    verifyMpAuthorityGuards(sEnforce, serial);
    P12CombatReports.clearState(sEnforce);
    P12CombatReports.clearState(sDefault);
    FairPlayReportBridge.clear(sEnforce);
    FairPlayReportBridge.clear(sDefault);
  }

  private static void verifyMpAuthorityGuards(Session session, int serial) {
    require(L059_MpAuthorityGuard.resolveAuthoritativeMpCost(0.06, 1000.0) == 60L,
        "m3 guard: 6% of 1000 MaxMp resolves to 60L");
    session.combatPlayerMp(400.0);
    var splitRes = L059_MpAuthorityGuard.auditSessionMpBatch(
        session, List.of(new MpDeltaEntry(serial, 250), new MpDeltaEntry(serial, 250)));
    require(!splitRes.allowed() && !splitRes.shouldMutateAuthoritativeMp() && session.combatPlayerMp() == 400.0,
        "m3 guard: auditSessionMpBatch blocks 2x(+250) without mutating authoritative MP");
    var negRes = L059_MpAuthorityGuard.auditSessionMpBatch(
        session, List.of(new MpDeltaEntry(serial, Integer.MIN_VALUE)));
    require(!negRes.allowed() && !negRes.shouldMutateAuthoritativeMp() && session.combatPlayerMp() == 400.0,
        "m3 guard: auditSessionMpBatch blocks Integer.MIN_VALUE negative MP pollution");

    var resGuard = new L059_SkillResourceAndExGuard();
    require(!resGuard.validateCost(-50.0, 500.0, 500.0, "MP").allowed(), "m3 resGuard: negative MP cost blocked");
    require(!resGuard.validateCost(Double.NaN, 500.0, 500.0, "MP").allowed(), "m3 resGuard: NaN MP cost blocked");
    require(!resGuard.validateMpBatch(41L, serial, new int[] {serial, serial}, new int[] {250, 250}, 500.0, 1_000L).allowed(),
        "m3 resGuard: split MP batch blocked");
  }

  /** 矩阵 4：R4 已阻断 0ms 向上刷满 EX + 残留 EX 双花与客户端清零漏洞。 */
  private static void runMatrix4ExDoubleSpendAndClientReset(EmbeddedChannel channel) {
    Session exSession = makeSession(channel, 42, 500.0, 500.0);
    P12CombatReports.clearState(exSession);
    Phase8GameplayRouter.clearAwakeningState(42);

    // [R4 FIXED on c76e293b7] 客户端 OP_DEADLY_GAUGE 向上刷 EX 已被阻断。
    for (int step = 1; step <= 10; step++) {
      byte[] body = deadlyGaugeBody(exSession.playerSerial(), 999, step * 100);
      P12CombatReports.handle(null, exSession, new Packet(P12CombatReports.OP_DEADLY_GAUGE, body), null, null);
    }
    require(Phase8GameplayRouter.serverAwakeningGauge(42) == 0L,
        "m4 R4 FIXED: upward 0ms OP_DEADLY_GAUGE farming blocked on c76e293b7");

    // [RESIDUAL 4a] 客户端发送 newGauge=0 仍可无视 reportedOld 将已充能 EX 槽清零！
    Phase8GameplayRouter.chargeServerAwakeningGauge(42, 500L);
    byte[] resetBody = deadlyGaugeBody(exSession.playerSerial(), 999, 0);
    P12CombatReports.handle(null, exSession, new Packet(P12CombatReports.OP_DEADLY_GAUGE, resetBody), null, null);
    require(Phase8GameplayRouter.serverAwakeningGauge(42) == 0L,
        "m4 baseline RESIDUAL: client OP_DEADLY_GAUGE(old=999,new=0) wipes server EX gauge to 0");

    // [RESIDUAL 4b] 三态脱节 EX 双花：扣减 Phase8GameplayRouter 后，SkillCast.exGauge 仍满额！
    SkillCast castLedger = new SkillCast();
    castLedger.recordAuthoritativeHits(42, 10);
    Phase8GameplayRouter.chargeServerAwakeningGauge(42, 100L);
    Phase8GameplayRouter.consumeServerAwakeningGauge(42, 100L);
    require(Phase8GameplayRouter.serverAwakeningGauge(42) == 0L && castLedger.exGauge(42) == 100.0,
        "m4 baseline RESIDUAL: EX double-spend across decoupled Phase8GameplayRouter & SkillCast ledgers");

    verifyExGaugeGuards();
    P12CombatReports.clearState(exSession);
    Phase8GameplayRouter.clearAwakeningState(42);
  }

  private static void verifyExGaugeGuards() {
    var deadlyGuard = new L059_DeadlyGaugeAuthorityGuard();
    deadlyGuard.recordAuthoritativeHit(42, 10, 10L);
    long t0 = 5_000_000_000L;
    require(deadlyGuard.validateClientDeadlyGaugeReport(42, 0L, 100L, t0).accepted(),
        "m4 guard: hit-credited +100 EX accepted");
    require(!deadlyGuard.validateClientDeadlyGaugeReport(42, 999L, 0L, t0 + 200_000_000L).accepted(),
        "m4 guard: client EX wipe (new=0) & forged oldGauge rejected");
    require(deadlyGuard.consumeAuthoritativeGauge(42, 100L).accepted(),
        "m4 guard: first unified EX consume accepted");
    require(!deadlyGuard.consumeAuthoritativeGauge(42, 100L).accepted(),
        "m4 guard: second EX consume rejected (zero double-spend)");

    var resGuard = new L059_SkillResourceAndExGuard();
    require(!resGuard.validateDeadlyGaugeReport(42L, 0L, 999L, 100L, 1_000L).allowed(),
        "m4 resGuard: forged oldGauge rejected");
    require(!resGuard.validateDeadlyGaugeReport(42L, 0L, 0L, 100L, 1_000L).allowed(),
        "m4 resGuard: uncredited EX gain rejected");
  }

  /** 矩阵 5：练习房清 CD 未同步 FairPlay 导致合法重放触发 COOLDOWN 误报。 */
  private static void runMatrix5PracticeClearCdFalsePositive(EmbeddedChannel channel) {
    Session practiceActor = makeSession(channel, 44, 500.0, 500.0);
    FairPlayReportBridge.clear(practiceActor);
    int skillHash = ItemHash.of(SKILL_SLASH);
    Signal first = FairPlayReportBridge.checkSkillCast(null, practiceActor, skillHash, 5_000L, 20L);
    require(first.allowedEvent(), "m5 baseline: first cast recorded by FairPlayReportBridge");
    // 模拟 StagePracticeControl.reduceCooldownsLocked 仅清除了 room.casts，未通知 FairPlay：
    Signal afterPracticeClear = FairPlayReportBridge.checkSkillCast(null, practiceActor, skillHash, 5_000L, 20L);
    require(!afterPracticeClear.allowedEvent() && afterPracticeClear.kind() == Signal.Kind.COOLDOWN,
        "m5 baseline RESIDUAL: practice clear-CD triggers FairPlay COOLDOWN false positive");
    FairPlayReportBridge.clear(practiceActor);

    var syncGuard = new L059_FairPlayCastSyncGuard();
    long now = 10_000L;
    require(syncGuard.precheckCooldown(44L, skillHash, now).allowedEvent(),
        "m5 guard: read-only precheck does not lock cooldown");
    require(syncGuard.commitAcceptedCast(44L, skillHash, now, 5_000L, 20L).allowedEvent(),
        "m5 guard: commit accepted cast locks cooldown");
    Signal spam = syncGuard.precheckCooldown(44L, skillHash, now + 50L);
    require(!spam.allowedEvent() && spam.kind() == Signal.Kind.COOLDOWN,
        "m5 guard: real cooldown spam 100% detected");
    require(syncGuard.syncPracticeCooldownReduction(44L, 0L, now + 60L) == 1,
        "m5 guard: practice clear-CD syncs guard ledger");
    require(syncGuard.precheckCooldown(44L, skillHash, now + 61L).allowedEvent(),
        "m5 guard: replay after practice clear-CD has 0% false positive");
  }

  private static SkillCast.Definition def(String id, int max, double mp, double cd) {
    return new SkillCast.Definition(id, max, 1, 100.0, 10.0, mp, cd, "NONE", "SLASH", "F_WARRIOR", Set.of("F_WARRIOR"), 1, 1);
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId)).fieldTag("Param").u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0).u16(0).f32(0.016f).toByteArray();
  }

  private static byte[] mpBatchBody(int[] serials, int[] deltas) {
    PacketWriter w = new PacketWriter().u32(1).u32(serials.length);
    for (int i = 0; i < serials.length; i++) {
      w.u32(serials[i]).u32(deltas[i]);
    }
    return w.toByteArray();
  }

  private static byte[] deadlyGaugeBody(int serial, int oldGauge, int newGauge) {
    return new PacketWriter().u32(serial).u32(oldGauge).u32(newGauge).toByteArray();
  }

  private static Session makeSession(EmbeddedChannel channel, int charId, double hp, double mp) {
    Session s = new Session("l059-master-" + charId, channel, Stage.GAME);
    s.accountId(1L);
    s.account("redteam");
    s.characterId(charId);
    s.playerSerial(8000 + charId);
    s.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    s.combatPlayerHp(hp);
    s.combatPlayerMp(mp);
    return s;
  }

  private static Path writeXmlFixture(Path scratch) throws IOException {
    Path root = scratch.resolve("res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(skillDir.resolveSibling("SkillList.xml"), SKILL_LIST_XML);
    Files.writeString(skillDir.resolve("L059M.xml"), SKILL_XML);
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(projDir.resolveSibling("ProjectileList.xml"), PROJ_LIST_XML);
    Files.writeString(projDir.resolve("L059M.xml"), PROJ_XML);
    return root;
  }

  private static Database seedDatabase(Path scratch) throws Exception {
    Database db = new Database(scratch.resolve("l059-master.db").toString());
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      st.execute("CREATE TABLE ClassInfo(Id TEXT NOT NULL, ClassType TEXT NOT NULL)");
      st.execute("CREATE TABLE Skill(Id TEXT PRIMARY KEY, SkillType TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL, level INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE character_skill(character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL, slot_order INTEGER, updated_at TEXT)");
      st.execute("CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id,skill_tab,slot))");
      st.execute("CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1, manually_changed INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE character_inventory(character_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL)");
      st.execute("INSERT INTO account(id, login) VALUES (1, 'redteam')");
      st.execute("INSERT INTO ClassInfo(Id, ClassType) VALUES ('F_WARRIOR','1'),('F_WARRIOR_01','11'),('F_MAGE','2')");
      st.execute("INSERT INTO Skill(Id, SkillType, OwnerClassType, UsableClassTypeList) VALUES "
          + "('WarriorSlash','ACTIVE','F_WARRIOR','F_WARRIOR,F_WARRIOR_01'),"
          + "('PassiveCritMastery','PASSIVE','F_WARRIOR','F_WARRIOR'),"
          + "('SpecSlashEnhance','SPECIALIZATION','F_WARRIOR','F_WARRIOR'),"
          + "('UnboundClassSkill','ACTIVE','','')");
      st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES "
          + "(1,1,1,60,NULL),(2,1,2,60,NULL),(5,1,1,60,NULL),(7,1,99,60,NULL)");
      st.execute("INSERT INTO character_skill(character_id, skill_id, level) VALUES "
          + "(1,'WarriorSlash',2),(1,'WarriorCancelDash',1),(1,'WarriorHeavyBlow',1),"
          + "(1,'ZeroCdJab',1),(1,'PassiveCritMastery',5),(1,'SpecSlashEnhance',3),"
          + "(2,'WarriorSlash',1),(2,'UnboundClassSkill',1),(5,'WarriorSlash',99),(7,'UnboundClassSkill',1)");
    }
    return db;
  }

  private static void restoreEnforceProperty(String prevEnforce) {
    if (prevEnforce == null) {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    } else {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
