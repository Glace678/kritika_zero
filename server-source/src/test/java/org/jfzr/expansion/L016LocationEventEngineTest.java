// 【模块职责】自动化验收 L016 位置事件引擎：线格式往返、宽容 XML 解析、红队盲发/重放风控与 4 线程并发幂等。
// 【上游入口与下游输出】独立 main 测试入口，直接驱动 org.jfzr.expansion.l016 全套公开 API 与 FairPlayReportBridge。
// 【线程模型与不变量】每组用例清理 FairPlayReportBridge 状态，使用 CountDownLatch 精确制造 4 线程毫秒级并发争抢。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L016 协议码、宽容解析或风控阈值后必须全量运行本测试并确保退出码为 0。
package org.jfzr.expansion;

import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.expansion.l016.L016LenientEventCatalog;
import org.jfzr.expansion.l016.L016LocationEventCodec;
import org.jfzr.expansion.l016.L016LocationEventDispatcher;
import org.jfzr.expansion.l016.L016LocationEventDispatcher.DispatchOutcome;
import org.jfzr.expansion.l016.L016LocationEventDispatcher.LocationEffectBridge;
import org.jfzr.expansion.l016.L016LocationEventSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.BuffSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.SpawnSpec;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L016 位置事件引擎定向自动化验收测试。 */
public final class L016LocationEventEngineTest {
  private static final String MULTI_CONDITION_XML =
      """
      <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="StageL016"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector01"/>
            <SectorSpecificEvents>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="EvtSoloSpawn"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(10,10)"/><Range value="(6,6)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <CreateMonsterInfos>
                    <item><NpcId value="HiddenBoss"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos>
                </Achieve>
              </item>
            </SectorSpecificEvents>
          </item>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector04"/>
            <SectorSpecificEvents>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="EvtSecretVaultBuff"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="3"/>
                  <LocationConditions>
                    <item><Position value="(100,200)"/><Range value="(10,10)"/><UserCount value="4"/></item>
                    <item><Position value="(120,220)"/><Range value="(8,8)"/><UserCount value="4"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve>
                  <Buffs>
                    <item>
                      <BuffId value="VaultPowerBuff"/>
                      <Level value="2"/>
                      <Duration value="45"/>
                      <Params>
                        <item><key value="AttackPower"/><value value="150.0"/></item>
                      </Params>
                    </item>
                  </Buffs>
                </Achieve>
              </item>
            </SectorSpecificEvents>
          </item>
        </Sectors>
      </item></Stage></allm>
      """;

  public static void main(String[] args) throws Exception {
    testWireFormatRoundTripAndMalformedRejection();
    testLenientXmlCatalogAndXxeGuard();
    testRedTeam1CrossSectorBlindSend();
    testRedTeam2SinglePlayerHundredReplays();
    testFourThreadMillisecondConcurrencyIdempotency();
    testMultiUserGatheringAndBuffEffect();
    testLoadingGateRejection();
    testMonsterConditionChecksSectorAndPendingAlive();
    testNonEnterLocationConditionTypeRejectedWithoutCheatSignal();
    testDispatcherSpawnWaveSyncAndCasRollback();
    testPartyBuffDistributionAndNoSyntheticKey();
    testStageListDisambiguationNoBomEncodingsAndSqliteBuffs();
    System.out.println("L016LocationEventEngineTest ALL PASSED (12/12)");
  }

  /** 用例 1：0xD67A/0x7BCD 线格式往返、字节级比对与畸形包拒绝。 */
  private static void testWireFormatRoundTripAndMalformedRejection() {
    String eventId = "EvtSecretVaultBuff";
    byte[] reqBody = L016LocationEventCodec.encodeRequest(eventId);
    assertEquals(eventId, L016LocationEventCodec.decodeRequest(reqBody), "0xD67A 解码应还原 EventId");

    byte[] replyBody =
        L016LocationEventCodec.encodeResult(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, eventId);
    byte[] expectedWstr = RoleListBuilder.wstr(eventId);
    assertEquals(4 + expectedWstr.length, replyBody.length, "0x7BCD 长度应为 4B Result + wstr");
    assertEquals(2, replyBody[0] & 0xFF, "小端 Result byte[0]");
    assertEquals(0, replyBody[1] & 0xFF, "小端 Result byte[1]");
    assertEquals(0, replyBody[2] & 0xFF, "小端 Result byte[2]");
    assertEquals(0, replyBody[3] & 0xFF, "小端 Result byte[3]");
    assertTrue(
        Arrays.equals(
            Arrays.copyOfRange(replyBody, 4, replyBody.length), expectedWstr),
        "0x7BCD 后续字节必须与 RoleListBuilder.wstr(EventId) 逐字节一致");

    var decoded = L016LocationEventCodec.decodeResult(replyBody);
    assertTrue(decoded != null, "0x7BCD 解码不应为空");
    assertEquals(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, decoded.resultCode(), "解码 Result 一致");
    assertEquals(eventId, decoded.eventId(), "解码 EventId 一致");

    // 嵌入 NUL、截断载荷、空载荷、超长载荷均返回 null 且不抛未捕获异常
    byte[] embeddedNul = RoleListBuilder.wstr("Evt\0Inject");
    assertTrue(L016LocationEventCodec.decodeRequest(embeddedNul) == null, "必须拒绝嵌入 NUL 的 EventId");
    byte[] truncated = Arrays.copyOf(reqBody, reqBody.length - 3);
    assertTrue(L016LocationEventCodec.decodeRequest(truncated) == null, "必须拒绝截断载荷");
    assertTrue(L016LocationEventCodec.decodeRequest(new byte[0]) == null, "必须拒绝空载荷");
    assertTrue(L016LocationEventCodec.decodeRequest(null) == null, "必须拒绝 null 载荷");
    byte[] oversized = new byte[400];
    oversized[0] = (byte) 199;
    assertTrue(L016LocationEventCodec.decodeRequest(oversized) == null, "必须拒绝超长畸形载荷");
  }

  /** 用例 2：宽容解析器解析多区域/UserCount=4/MonsterCount=3/Buff/无刷怪 XML，并拦截 XXE。 */
  private static void testLenientXmlCatalogAndXxeGuard() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationEventSpec vaultSpec = catalog.find("StageL016", "Sector04", "EvtSecretVaultBuff", null);
    assertTrue(vaultSpec != null, "宽容解析器应成功加载 Sector04 位置事件");
    assertEquals("ENTER_LOCATION", vaultSpec.conditionType(), "ConditionType 应保留");
    assertEquals(2, vaultSpec.zones().size(), "应完整保留 2 个 LocationConditions");
    assertEquals(4, vaultSpec.zones().get(0).requiredUsers(), "UserCount 应为 4");
    assertEquals(3, vaultSpec.requiredMonsterCount(), "MonsterCount 应为 3");
    assertEquals(0, vaultSpec.createMonsters().size(), "允许空 CreateMonsterInfos");
    assertEquals(1, vaultSpec.buffs().size(), "应完整保留 Achieve/Buffs");
    assertEquals("VaultPowerBuff", vaultSpec.buffs().get(0).buffId(), "BuffId 应一致");

    String xxeXml =
        "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
            + "<allm><Stage/></allm>";
    boolean xxeBlocked = false;
    try {
      L016LenientEventCatalog.fromXmlBytes("xxe.xml", xxeXml.getBytes(StandardCharsets.UTF_8));
    } catch (Exception expected) {
      xxeBlocked = true;
    }
    assertTrue(xxeBlocked, "必须禁用 DOCTYPE/外部实体以防护 XXE");
  }

  /** 用例 3：红队 ① 1 号出生区盲发 4 号密室 0xD67A。 */
  private static void testRedTeam1CrossSectorBlindSend() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session attacker = createDungeonSession("red-1", 1001, "run-rt1", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(attacker);

    List<Packet> replies = new ArrayList<>();
    Packet blindPacket =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSecretVaultBuff"));

    DispatchOutcome outcome =
        L016LocationEventDispatcher.handle(
            null, null, catalog, guard, attacker, blindPacket, replies::add);

    assertEquals(
        L016LocationEventCodec.RESULT_OUT_OF_SECTOR,
        outcome.resultCode(),
        "跨区盲发必须返回 RESULT_OUT_OF_SECTOR");
    assertTrue(!outcome.triggered(), "跨区盲发不得触发事件");
    assertTrue(
        !FairPlayReportBridge.lastSignal(attacker).allowedEvent(),
        "跨区盲发必须触发 FairPlay 非 OK 风险信号");
    assertEquals(1, replies.size(), "必须回发 1 条 0x7BCD 拒绝包");
    assertEquals(
        L016LocationEventCodec.OP_LOCATION_CONDITION_RESULT,
        replies.get(0).opcode(),
        "回包 opcode 必须为 0x7BCD");
    FairPlayReportBridge.clear(attacker);
  }

  /** 用例 4：红队 ② 单人连续重放 100 次合法 0xD67A。 */
  private static void testRedTeam2SinglePlayerHundredReplays() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session cheater = createDungeonSession("red-2", 1002, "run-rt2", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(cheater);

    Packet validPacket =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSoloSpawn"));

    int triggeredCount = 0;
    int rejectedCount = 0;
    LocationEffectBridge okBridge = alwaysOkBridge();
    for (int i = 0; i < 100; i++) {
      DispatchOutcome outcome =
          L016LocationEventDispatcher.handle(
              null, null, null, catalog, guard, okBridge, cheater, validPacket, null);
      if (i == 0) {
        assertEquals(L016LocationEventCodec.RESULT_OK, outcome.resultCode(), "首次合法请求应返回 RESULT_OK");
        assertTrue(outcome.triggered(), "首次合法请求应触发效果");
      } else {
        assertTrue(
            outcome.resultCode() == L016LocationEventCodec.RESULT_ALREADY_TRIGGERED
                || outcome.resultCode() == L016LocationEventCodec.RESULT_RATE_LIMITED,
            "后续 99 次重放必须返回幂等或限流拒绝码，实际=" + outcome.resultCode());
        assertTrue(!outcome.triggered(), "重放请求不得再次触发效果");
      }
      if (outcome.triggered()) {
        triggeredCount++;
      } else {
        rejectedCount++;
      }
    }
    assertEquals(1, triggeredCount, "100 次连续发送仅允许触发 1 次");
    assertEquals(99, rejectedCount, "后续 99 次必须全部被拦截");
    assertTrue(
        FairPlayReportBridge.isHighRisk(cheater),
        "单人百次重放后 FairPlayReportBridge.isHighRisk 必须为 true");
    FairPlayReportBridge.clear(cheater);
  }

  /** 用例 5：4 人毫秒级并发争抢同一 (dungeonRunId, stageId, sectorId, eventId)，零双刷。 */
  private static void testFourThreadMillisecondConcurrencyIdempotency() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSoloSpawn"));

    int threads = 4;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successCount = new AtomicInteger();
    AtomicInteger alreadyCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>();
    List<Session> sessions = new ArrayList<>();

    for (int i = 0; i < threads; i++) {
      Session member =
          createDungeonSession(
              "party-" + i, 2000 + i, "run-party-4", "StageL016", "Sector01", 10f, 10f);
      FairPlayReportBridge.clear(member);
      sessions.add(member);
      futures.add(
          pool.submit(
              () -> {
                ready.countDown();
                try {
                  start.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                  Thread.currentThread().interrupt();
                  return;
                }
                DispatchOutcome outcome =
                    L016LocationEventDispatcher.handle(
                        null, null, null, catalog, guard, alwaysOkBridge(), member, packet, null);
                if (outcome.triggered() && outcome.resultCode() == L016LocationEventCodec.RESULT_OK) {
                  successCount.incrementAndGet();
                } else if (outcome.resultCode()
                    == L016LocationEventCodec.RESULT_ALREADY_TRIGGERED) {
                  alreadyCount.incrementAndGet();
                }
              }));
    }

    assertTrue(ready.await(5, TimeUnit.SECONDS), "4 个并发线程应就绪");
    start.countDown();
    for (Future<?> f : futures) {
      f.get(5, TimeUnit.SECONDS);
    }
    pool.shutdownNow();
    for (Session s : sessions) {
      FairPlayReportBridge.clear(s);
    }

    assertEquals(1, successCount.get(), "4 线程毫秒级并发仅允许恰好 1 次成功触发");
    assertEquals(3, alreadyCount.get(), "其余 3 线程必须返回 RESULT_ALREADY_TRIGGERED");
  }

  /** 用例 6：多人集合（UserCount=4）与 Buff 奖励经 StageCombatState.statusEffect 施加。 */
  private static void testMultiUserGatheringAndBuffEffect() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSecretVaultBuff"));

    Session[] team = new Session[4];
    for (int i = 0; i < 4; i++) {
      team[i] =
          createDungeonSession(
              "vault-" + i, 3000 + i, "run-vault", "StageL016", "Sector04", 100f, 200f);
      FairPlayReportBridge.clear(team[i]);
    }
    for (int i = 0; i < 3; i++) {
      DispatchOutcome wait =
          L016LocationEventDispatcher.handle(null, null, catalog, guard, team[i], packet, null);
      assertEquals(
          L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
          wait.resultCode(),
          "人数未满 4 人前应返回 RESULT_CONDITION_NOT_MET");
      assertTrue(!wait.triggered(), "人数未满 4 人前不得触发");
    }
    DispatchOutcome fourth =
        L016LocationEventDispatcher.handle(null, null, catalog, guard, team[3], packet, null);
    assertEquals(L016LocationEventCodec.RESULT_OK, fourth.resultCode(), "第 4 人就位后应触发成功");
    assertTrue(fourth.triggered(), "第 4 人就位后应标记 triggered=true");
    assertEquals(1, fourth.appliedBuffs(), "应通过 statusEffect 施加 1 个 Buff");
    for (Session s : team) {
      FairPlayReportBridge.clear(s);
    }
  }

  /** 用例 7：加载门打开期间拒绝位置事件请求。 */
  private static void testLoadingGateRejection() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session loading =
        createDungeonSession("load-1", 4001, "run-load", "StageL016", "Sector01", 10f, 10f);
    loading.gate().open("test-loading");

    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSoloSpawn"));
    DispatchOutcome outcome =
        L016LocationEventDispatcher.handle(null, null, catalog, guard, loading, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        outcome.resultCode(),
        "加载窗口打开时必须拒绝触发");
    assertTrue(!outcome.triggered(), "加载窗口打开时不得触发");
  }

  /** 用例 8（Criterion 2a）：清怪门禁同时计入 sectorAliveCount 与 pendingAliveCount。 */
  private static void testMonsterConditionChecksSectorAndPendingAlive() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session player =
        createDungeonSession("alive-1", 5001, "run-alive", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(player);
    setSectorAliveEntries(player.stageRoom().combat(), Map.of(9001, Boolean.TRUE));
    assertEquals(1, player.stageRoom().combat().sectorAliveCount(), "前置应有 1 只已分类存活怪");
    assertEquals(0, player.stageRoom().combat().pendingAliveCount(), "前置未分类存活怪应为 0");

    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSoloSpawn"));
    LocationEffectBridge bridge = alwaysOkBridge();

    DispatchOutcome blocked =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, bridge, player, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        blocked.resultCode(),
        "存在已分类存活怪时必须拒绝 MonsterCount==0 地点事件");
    assertTrue(!blocked.triggered(), "清怪未完成不得触发");
    assertTrue(
        !guard.isClaimed("run-alive", "StageL016", "Sector01", "EvtSoloSpawn"),
        "清怪未完成不得消费 CAS 锁");

    setSectorAliveEntries(player.stageRoom().combat(), Map.of());
    assertEquals(0, player.stageRoom().combat().sectorAliveCount(), "清怪后已分类存活怪应为 0");

    DispatchOutcome cleared =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, bridge, player, packet, null);
    assertEquals(L016LocationEventCodec.RESULT_OK, cleared.resultCode(), "清怪后再次请求应放行");
    assertTrue(cleared.triggered(), "清怪后应触发成功");
    assertTrue(
        guard.isClaimed("run-alive", "StageL016", "Sector01", "EvtSoloSpawn"),
        "放行后应持有 CAS 锁");
    FairPlayReportBridge.clear(player);
  }

  /** 用例 9（Criterion 2b）：非 ENTER_LOCATION 的 conditionType 被拒绝且不记作跨区作弊。 */
  private static void testNonEnterLocationConditionTypeRejectedWithoutCheatSignal()
      throws Exception {
    String killXml =
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="StageL016"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="EvtKillOnly"/>
                  <Condition>
                    <SpecificConditionType value="KILL_MONSTER"/>
                    <MonsterCount value="-1"/>
                    <LocationConditions>
                      <item><Position value="(10,10)"/><Range value="(6,6)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                </item>
              </SectorSpecificEvents>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageKill.xml", killXml.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session player =
        createDungeonSession("cond-1", 5002, "run-cond", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(player);

    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtKillOnly"));
    DispatchOutcome outcome =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, alwaysOkBridge(), player, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        outcome.resultCode(),
        "非 ENTER_LOCATION 必须返回 RESULT_CONDITION_NOT_MET");
    assertTrue(!outcome.triggered(), "非 ENTER_LOCATION 不得触发");
    assertTrue(
        FairPlayReportBridge.lastSignal(player).allowedEvent(),
        "非 ENTER_LOCATION 不应误报跨区作弊信号");
    assertTrue(
        !guard.isClaimed("run-cond", "StageL016", "Sector01", "EvtKillOnly"),
        "非 ENTER_LOCATION 不得进入 CAS 抢占");
    FairPlayReportBridge.clear(player);
  }

  /** 用例 10（Criterion 3）：派发器刷怪/波次同步桥接未就绪或失败时回滚 CAS 锁，成功时正常提交。 */
  private static void testDispatcherSpawnWaveSyncAndCasRollback() throws Exception {
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session player =
        createDungeonSession("bridge-1", 5003, "run-bridge", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(player);

    Packet packet =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtSoloSpawn"));

    // (a) 未注入桥接
    DispatchOutcome unbound =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, null, player, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        unbound.resultCode(),
        "未注入桥接必须返回非零拒绝码");
    assertTrue(!unbound.triggered(), "未注入桥接不得标记 triggered");
    assertTrue(
        !guard.isClaimed("run-bridge", "StageL016", "Sector01", "EvtSoloSpawn"),
        "未注入桥接必须回滚 CAS 锁");

    // (b1) 刷怪抛异常
    LocationEffectBridge throwingBridge =
        new LocationEffectBridge() {
          @Override
          public int spawnMonsters(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            throw new IllegalStateException("spawn failure");
          }

          @Override
          public boolean syncWaveLocation(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            return true;
          }
        };
    DispatchOutcome spawnFail =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, throwingBridge, player, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        spawnFail.resultCode(),
        "刷怪抛异常必须返回非零拒绝码");
    assertTrue(!spawnFail.triggered(), "刷怪异常不得标记 triggered");
    assertTrue(
        !guard.isClaimed("run-bridge", "StageL016", "Sector01", "EvtSoloSpawn"),
        "刷怪异常必须回滚 CAS 锁");

    // (b2) 刷怪成功但波次同步失败
    LocationEffectBridge unsyncedBridge =
        new LocationEffectBridge() {
          @Override
          public int spawnMonsters(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            return spec.createMonsters().size();
          }

          @Override
          public boolean syncWaveLocation(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            return false;
          }
        };
    DispatchOutcome syncFail =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, unsyncedBridge, player, packet, null);
    assertEquals(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        syncFail.resultCode(),
        "波次同步失败必须返回非零拒绝码");
    assertTrue(!syncFail.triggered(), "波次同步失败不得标记 triggered");
    assertTrue(
        !guard.isClaimed("run-bridge", "StageL016", "Sector01", "EvtSoloSpawn"),
        "波次同步失败必须回滚 CAS 锁");

    // (c) 正常桥接成功：验证此前回滚无软锁，且收到预期 SpawnSpec 与 syncWaveLocation 调用
    List<SpawnSpec> capturedSpawns = new ArrayList<>();
    AtomicBoolean waveSynced = new AtomicBoolean(false);
    LocationEffectBridge successBridge =
        new LocationEffectBridge() {
          @Override
          public int spawnMonsters(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            capturedSpawns.addAll(spec.createMonsters());
            return spec.createMonsters().size();
          }

          @Override
          public boolean syncWaveLocation(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            waveSynced.set(true);
            return true;
          }
        };
    DispatchOutcome ok =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, successBridge, player, packet, null);
    assertEquals(L016LocationEventCodec.RESULT_OK, ok.resultCode(), "正常桥接应返回 RESULT_OK");
    assertTrue(ok.triggered(), "正常桥接应标记 triggered=true");
    assertEquals(1, capturedSpawns.size(), "桥接应收到 1 条 SpawnSpec");
    assertEquals("HiddenBoss", capturedSpawns.get(0).npcId(), "刷怪 NPC 应为 HiddenBoss");
    assertTrue(waveSynced.get(), "必须调用 syncWaveLocation");
    assertTrue(
        guard.isClaimed("run-bridge", "StageL016", "Sector01", "EvtSoloSpawn"),
        "成功后应持有 CAS 锁");
    FairPlayReportBridge.clear(player);
  }

  /** 用例 11（Criterion 4）：同扇区 4 人全队生效 AttackPower 增量，异扇区队友不受影响，且无 L016Buff: 假键。 */
  private static void testPartyBuffDistributionAndNoSyntheticKey() throws Exception {
    String buffXml =
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="StageL016"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector04"/>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="EvtTeamBuff"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="3"/>
                    <LocationConditions>
                      <item><Position value="(100,200)"/><Range value="(10,10)"/><UserCount value="4"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve>
                    <Buffs>
                      <item>
                        <BuffId value="VaultPowerBuff"/>
                        <Level value="2"/>
                        <Duration value="45"/>
                        <Params>
                          <item><key value="AttackPower"/><value value="150.0"/></item>
                        </Params>
                      </item>
                    </Buffs>
                  </Achieve>
                </item>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="EvtEmptyParamBuff"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="-1"/>
                    <LocationConditions>
                      <item><Position value="(100,200)"/><Range value="(10,10)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve>
                    <Buffs>
                      <item>
                        <BuffId value="DecorativeBuff"/>
                        <Level value="1"/>
                        <Duration value="30"/>
                      </item>
                    </Buffs>
                  </Achieve>
                </item>
              </SectorSpecificEvents>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageBuffs.xml", buffXml.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();

    List<Session> sameSectorTeam = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      Session member =
          createDungeonSession(
              "team-buff-" + i, 6000 + i, "run-team-buff", "StageL016", "Sector04", 100f, 200f);
      FairPlayReportBridge.clear(member);
      sameSectorTeam.add(member);
    }
    Session otherSectorTeammate =
        createDungeonSession(
            "team-other", 6099, "run-team-buff", "StageL016", "Sector02", 10f, 10f);
    FairPlayReportBridge.clear(otherSectorTeammate);

    List<Session> allParty = new ArrayList<>(sameSectorTeam);
    allParty.add(otherSectorTeammate);
    AtomicInteger notifyCount = new AtomicInteger();
    LocationEffectBridge partyBridge =
        new LocationEffectBridge() {
          @Override
          public int spawnMonsters(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            return 0;
          }

          @Override
          public boolean syncWaveLocation(
              GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
            return true;
          }

          @Override
          public List<Session> resolvePartyRecipients(GameContext ctx, Session triggerSession) {
            List<Session> matched = new ArrayList<>();
            for (Session s : allParty) {
              if (!s.isRevoked()
                  && triggerSession.dungeonRunId().equals(s.dungeonRunId())
                  && triggerSession.currentStage().equals(s.currentStage())
                  && triggerSession.combatSector().equals(s.combatSector())) {
                matched.add(s);
              }
            }
            return matched;
          }

          @Override
          public void notifyBuffApplied(
              GameContext ctx, Session recipient, L016LocationEventSpec spec, BuffSpec buff) {
            notifyCount.incrementAndGet();
          }
        };

    Packet teamBuffPacket =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtTeamBuff"));
    for (int i = 0; i < 3; i++) {
      DispatchOutcome wait =
          L016LocationEventDispatcher.handle(
              null, null, null, catalog, guard, partyBridge, sameSectorTeam.get(i), teamBuffPacket, null);
      assertEquals(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, wait.resultCode(), "未满 4 人等待");
    }
    DispatchOutcome fourth =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, partyBridge, sameSectorTeam.get(3), teamBuffPacket, null);
    assertEquals(L016LocationEventCodec.RESULT_OK, fourth.resultCode(), "4 人集合触发应成功");
    assertEquals(4, notifyCount.get(), "同扇区 4 名队友均应收到 Buff 应用通知");

    long now = System.nanoTime();
    for (Session member : sameSectorTeam) {
      Map<String, Double> effective =
          readModifiers(member.stageRoom().combat()).apply(Map.of("AttackPower", 100.0), now);
      assertTrue(
          Math.abs(effective.getOrDefault("AttackPower", 0.0) - 250.0) < 1e-6,
          "同扇区队友 AttackPower 应增加 150.0，实际=" + effective.get("AttackPower"));
    }
    Map<String, Double> otherEffective =
        readModifiers(otherSectorTeammate.stageRoom().combat())
            .apply(Map.of("AttackPower", 100.0), now);
    assertTrue(
        Math.abs(otherEffective.getOrDefault("AttackPower", 0.0) - 100.0) < 1e-6,
        "异扇区队友不应受到 Buff 影响，实际=" + otherEffective.get("AttackPower"));

    // 验证无 Params 的 Buff 不写入 L016Buff: 合成假键
    L016LocationEventSpec emptyBuffSpec =
        catalog.find("StageL016", "Sector04", "EvtEmptyParamBuff", null);
    assertTrue(emptyBuffSpec != null && emptyBuffSpec.buffs().size() == 1, "应解析出空参数 Buff");
    assertTrue(!emptyBuffSpec.buffs().get(0).hasEffectiveDeltas(), "无 Params Buff 不得有有效增量");
    assertTrue(emptyBuffSpec.buffs().get(0).statusDeltas().isEmpty(), "无 Params Buff 映射应为空");

    Packet emptyBuffPacket =
        new Packet(
            L016LocationEventCodec.OP_LOCATION_CONDITION,
            L016LocationEventCodec.encodeRequest("EvtEmptyParamBuff"));
    DispatchOutcome emptyOutcome =
        L016LocationEventDispatcher.handle(
            null, null, null, catalog, guard, partyBridge, sameSectorTeam.get(0), emptyBuffPacket, null);
    assertEquals(L016LocationEventCodec.RESULT_OK, emptyOutcome.resultCode(), "空 Buff 事件可正常结束");
    assertEquals(0, emptyOutcome.appliedBuffs(), "无有效增量的 Buff 应跳过写入");
    for (Session member : sameSectorTeam) {
      Map<String, Double> allDeltas =
          readModifiers(member.stageRoom().combat()).apply(Map.of(), System.nanoTime());
      for (String key : allDeltas.keySet()) {
        assertTrue(!key.startsWith("L016Buff:"), "CombatModifiers 不得包含 L016Buff: 假键: " + key);
      }
      FairPlayReportBridge.clear(member);
    }
    FairPlayReportBridge.clear(otherSectorTeammate);
  }

  /** 用例 12（Criterion 5）：StageList.xml 重名关卡消歧、无 BOM UTF-16LE/UTF-32LE 解析与 SQLite Buff 读取。 */
  private static void testStageListDisambiguationNoBomEncodingsAndSqliteBuffs() throws Exception {
    // 1. StageList.xml 重名关卡消歧
    Path tempRoot = Files.createTempDirectory("l016-catalog-test");
    try {
      Path stageDir = tempRoot.resolve("Common/Database/Stage");
      Files.createDirectories(stageDir);
      String oldDupXml = singleEventStageXml("StageDup", "Sector01", "EvtOldLegacy");
      String activeDupXml = singleEventStageXml("StageDup", "Sector01", "EvtActiveRegistered");
      String unreg1Xml = singleEventStageXml("StageUnregDup", "Sector01", "EvtUnreg1");
      String unreg2Xml = singleEventStageXml("StageUnregDup", "Sector01", "EvtUnreg2");
      Files.writeString(stageDir.resolve("a_legacy.xml"), oldDupXml, StandardCharsets.UTF_8);
      Files.writeString(stageDir.resolve("z_active.xml"), activeDupXml, StandardCharsets.UTF_8);
      Files.writeString(stageDir.resolve("u1.xml"), unreg1Xml, StandardCharsets.UTF_8);
      Files.writeString(stageDir.resolve("u2.xml"), unreg2Xml, StandardCharsets.UTF_8);
      String stageListXml =
          """
          <allm><StageList>
            <item type="resource" value="/Database/Stage/z_active.xml"/>
          </StageList></allm>
          """;
      Files.writeString(
          tempRoot.resolve("Common/Database/StageList.xml"), stageListXml, StandardCharsets.UTF_8);

      L016LenientEventCatalog catalog = L016LenientEventCatalog.loadFromResourceRoot(tempRoot);
      assertTrue(
          catalog.find("StageDup", "Sector01", "EvtActiveRegistered", null) != null,
          "StageList.xml 注册版本必须生效");
      assertTrue(
          catalog.find("StageDup", "Sector01", "EvtOldLegacy", null) == null,
          "字典序靠前但未在 StageList.xml 注册的重名版本不得生效");
      assertTrue(
          catalog.find("StageUnregDup", "Sector01", "EvtUnreg1", null) == null
              && catalog.find("StageUnregDup", "Sector01", "EvtUnreg2", null) == null,
          "未在 StageList.xml 注册的重名关卡必须被排除");
    } finally {
      try (var walk = Files.walk(tempRoot)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }

    // 2. 无 BOM UTF-16LE 与 无 BOM UTF-32LE 解析 + XXE 依然拦截
    String utf16Xml =
        "<?xml version=\"1.0\" encoding=\"UTF-16LE\"?>\n"
            + singleEventStageXml("StageU16", "Sector01", "EvtUtf16");
    L016LenientEventCatalog u16Catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageU16.xml", utf16Xml.getBytes(StandardCharsets.UTF_16LE));
    assertTrue(
        u16Catalog.find("StageU16", "Sector01", "EvtUtf16", null) != null,
        "无 BOM UTF-16LE XML 应正常解析");

    String utf32Xml =
        "<?xml version=\"1.0\" encoding=\"UTF-32LE\"?>\n"
            + singleEventStageXml("StageU32", "Sector01", "EvtUtf32");
    L016LenientEventCatalog u32Catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageU32.xml", utf32Xml.getBytes(Charset.forName("UTF-32LE")));
    assertTrue(
        u32Catalog.find("StageU32", "Sector01", "EvtUtf32", null) != null,
        "无 BOM UTF-32LE XML 应正常解析");

    String xxeUtf32 =
        "<?xml version=\"1.0\" encoding=\"UTF-32LE\"?>"
            + "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><allm><Stage/></allm>";
    boolean xxeBlocked = false;
    try {
      L016LenientEventCatalog.fromXmlBytes(
          "xxe32.xml", xxeUtf32.getBytes(Charset.forName("UTF-32LE")));
    } catch (Exception expected) {
      xxeBlocked = true;
    }
    assertTrue(xxeBlocked, "UTF-32LE XML 中的 XXE 必须仍被拦截");

    // 3. 内存 SQLite 读取事件与 Buff 子表
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE Sector (row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE SectorSpecificEventInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT, Condition_SpecificConditionType TEXT,"
              + " Condition_MonsterCount TEXT)");
      st.execute(
          "CREATE TABLE LocationConditionInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, _ordinal TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      st.execute(
          "CREATE TABLE SectorSpecificEventBuffInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, _ordinal TEXT, BuffId TEXT, Level TEXT, Duration TEXT)");
      st.execute(
          "CREATE TABLE BuffParamInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, key TEXT, value TEXT)");

      st.execute("INSERT INTO StageInfo VALUES (1, 'StageSql')");
      st.execute("INSERT INTO Sector VALUES (10, 'StageInfo', '1', 'Sector01')");
      st.execute(
          "INSERT INTO SectorSpecificEventInfo VALUES"
              + " (100, 'Sector', '10', 'EvtSqlBuff', 'ENTER_LOCATION', '0')");
      st.execute(
          "INSERT INTO LocationConditionInfo VALUES"
              + " (200, 'SectorSpecificEventInfo', '100', '0', '(10,10)', '(6,6)', '1')");
      st.execute(
          "INSERT INTO SectorSpecificEventBuffInfo VALUES"
              + " (300, 'SectorSpecificEventInfo', '100', '0', 'SqlPowerBuff', '3', '60')");
      st.execute(
          "INSERT INTO BuffParamInfo VALUES"
              + " (400, 'SectorSpecificEventBuffInfo', '300', 'AttackPower', '200.0')");

      L016LenientEventCatalog sqlCatalog = L016LenientEventCatalog.loadFromSqlite(conn);
      L016LocationEventSpec spec = sqlCatalog.find("StageSql", "Sector01", "EvtSqlBuff", null);
      assertTrue(spec != null, "SQLite 应成功加载位置事件");
      assertEquals(1, spec.buffs().size(), "SQLite 应加载出 1 条 Buff");
      BuffSpec buff = spec.buffs().get(0);
      assertEquals("SqlPowerBuff", buff.buffId(), "SQLite BuffId 应匹配");
      assertEquals(3, buff.level(), "SQLite Buff Level 应匹配");
      assertTrue(buff.hasEffectiveDeltas(), "SQLite Buff 应含有效属性增量");
      assertTrue(
          Math.abs(buff.statusDeltas().getOrDefault("AttackPower", 0.0) - 200.0) < 1e-6,
          "SQLite Buff AttackPower 应为 200.0");
    }
  }

  private static String singleEventStageXml(String stageId, String sectorId, String eventId) {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\"><Id value=\""
        + stageId
        + "\"/><Sectors><item type=\"Apple::Sdb::Sector\"><Id value=\""
        + sectorId
        + "\"/><SectorSpecificEvents><item><Id value=\""
        + eventId
        + "\"/><Condition><SpecificConditionType value=\"ENTER_LOCATION\"/>"
        + "<MonsterCount value=\"-1\"/><LocationConditions>"
        + "<item><Position value=\"(10,10)\"/><Range value=\"(6,6)\"/><UserCount value=\"1\"/></item>"
        + "</LocationConditions></Condition></item></SectorSpecificEvents>"
        + "</item></Sectors></item></Stage></allm>";
  }

  private static LocationEffectBridge alwaysOkBridge() {
    return new LocationEffectBridge() {
      @Override
      public int spawnMonsters(
          GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
        return spec.createMonsters().size();
      }

      @Override
      public boolean syncWaveLocation(
          GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
        return true;
      }
    };
  }

  @SuppressWarnings("unchecked")
  private static void setSectorAliveEntries(StageCombatState combat, Map<Integer, Boolean> entries)
      throws Exception {
    Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field aliveField = sectors.getClass().getDeclaredField("alive");
    aliveField.setAccessible(true);
    Map<Integer, Boolean> aliveMap = (Map<Integer, Boolean>) aliveField.get(sectors);
    aliveMap.clear();
    aliveMap.putAll(entries);
  }

  private static CombatModifiers readModifiers(StageCombatState combat) throws Exception {
    Field modField = StageCombatState.class.getDeclaredField("modifiers");
    modField.setAccessible(true);
    return (CombatModifiers) modField.get(combat);
  }

  private static Session createDungeonSession(
      String sessionId,
      int charId,
      String runId,
      String stageId,
      String sectorId,
      float x,
      float z) {
    Session session = new Session(sessionId, null, Stage.GAME);
    session.account("acc_" + sessionId);
    session.accountId(10_000L + charId);
    session.characterId(charId);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.scenePosition(new float[] {x, 0.0f, z});
    return session;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " | expected=" + expected + ", actual=" + actual);
    }
  }

  private static void assertEquals(String expected, String actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " | expected=" + expected + ", actual=" + actual);
    }
  }
}
