// 【模块职责】自动化验收 L016 位置事件引擎：线格式往返、宽容 XML 解析、红队盲发/重放风控与 4 线程并发幂等。
// 【上游入口与下游输出】独立 main 测试入口，直接驱动 org.jfzr.expansion.l016 全套公开 API 与 FairPlayReportBridge。
// 【线程模型与不变量】每组用例清理 FairPlayReportBridge 状态，使用 CountDownLatch 精确制造 4 线程毫秒级并发争抢。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L016 协议码、宽容解析或风控阈值后必须全量运行本测试并确保退出码为 0。
package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.expansion.l016.L016LenientEventCatalog;
import org.jfzr.expansion.l016.L016LocationEventCodec;
import org.jfzr.expansion.l016.L016LocationEventDispatcher;
import org.jfzr.expansion.l016.L016LocationEventDispatcher.DispatchOutcome;
import org.jfzr.expansion.l016.L016LocationEventSpec;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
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
    testNativeThreeByteTrailerAcceptedAndFourByteRejected();
    testLenientXmlCatalogAndXxeGuard();
    testRedTeam1CrossSectorBlindSend();
    testRedTeam2SinglePlayerHundredReplays();
    testFourThreadMillisecondConcurrencyIdempotency();
    testMultiUserGatheringAndBuffEffect();
    testLoadingGateRejection();
    System.out.println("L016LocationEventEngineTest ALL PASSED (8/8)");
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

  /** 用例 1b：0xD67A 携带原生 3 字节 seq/CRC16 trailer 正常放行，超过 3 字节尾随垃圾严格拒绝。 */
  private static void testNativeThreeByteTrailerAcceptedAndFourByteRejected() throws Exception {
    String eventId = "EvtSoloSpawn";
    byte[] bareBody = L016LocationEventCodec.encodeRequest(eventId);
    byte[] nativeSignedBody = appendNativeTrailer(L016LocationEventCodec.OP_LOCATION_CONDITION, bareBody, (byte) 0x2A);
    assertEquals(
        eventId,
        L016LocationEventCodec.decodeRequest(nativeSignedBody),
        "decodeRequest 应放行 3 字节原生 trailer");

    Packet nativePacket =
        new Packet(L016LocationEventCodec.OP_LOCATION_CONDITION, nativeSignedBody);
    assertEquals(
        eventId,
        L016LocationEventCodec.decodeRequestPacket(nativePacket),
        "decodeRequestPacket 应通过 NativeRequestEnvelope 剥离 3 字节原生 trailer");

    byte[] fourByteTrailing = Arrays.copyOf(bareBody, bareBody.length + 4);
    fourByteTrailing[bareBody.length] = 0x01;
    fourByteTrailing[bareBody.length + 1] = 0x02;
    fourByteTrailing[bareBody.length + 2] = 0x03;
    fourByteTrailing[bareBody.length + 3] = 0x04;
    assertTrue(
        L016LocationEventCodec.decodeRequest(fourByteTrailing) == null,
        "decodeRequest 必须拒绝超过 3 字节的尾随垃圾字节");
    Packet fourBytePacket =
        new Packet(L016LocationEventCodec.OP_LOCATION_CONDITION, fourByteTrailing);
    assertTrue(
        L016LocationEventCodec.decodeRequestPacket(fourBytePacket) == null,
        "decodeRequestPacket 必须拒绝超过 3 字节的尾随垃圾字节");

    L016LenientEventCatalog catalog =
        L016LenientEventCatalog.fromXmlBytes(
            "StageL016.xml", MULTI_CONDITION_XML.getBytes(StandardCharsets.UTF_8));
    L016LocationFairPlayGuard guard = new L016LocationFairPlayGuard();
    Session player =
        createDungeonSession("native-trailer-1", 5001, "run-native-trailer", "StageL016", "Sector01", 10f, 10f);
    FairPlayReportBridge.clear(player);

    List<Packet> replies = new ArrayList<>();
    DispatchOutcome okOutcome =
        L016LocationEventDispatcher.handle(null, null, catalog, guard, player, nativePacket, replies::add);
    assertEquals(
        L016LocationEventCodec.RESULT_OK,
        okOutcome.resultCode(),
        "带 3 字节原生 trailer 的 0xD67A 经 Dispatcher 应返回 RESULT_OK");
    assertTrue(okOutcome.triggered(), "带 3 字节原生 trailer 的合法 0xD67A 应成功触发");
    assertEquals(1, replies.size(), "应下发 1 条 0x7BCD 成功回包");

    DispatchOutcome badOutcome =
        L016LocationEventDispatcher.handle(null, null, catalog, guard, player, fourBytePacket, null);
    assertEquals(
        L016LocationEventCodec.RESULT_INVALID_PAYLOAD,
        badOutcome.resultCode(),
        "带 4 字节尾随垃圾的 0xD67A 经 Dispatcher 必须返回 RESULT_INVALID_PAYLOAD");
    assertTrue(!badOutcome.triggered(), "带 4 字节尾随垃圾的 0xD67A 不得触发");
    FairPlayReportBridge.clear(player);
  }

  private static byte[] appendNativeTrailer(int opcode, byte[] payload, byte seq) {
    byte[] out = Arrays.copyOf(payload, payload.length + 3);
    out[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + out.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crcStep(crc, total);
    crc = crcStep(crc, total >>> 8);
    crc = crcStep(crc, stream);
    crc = crcStep(crc, stream >>> 8);
    crc = crcStep(crc, opcode);
    crc = crcStep(crc, opcode >>> 8);
    for (int i = 0; i < out.length - 2; i++) {
      crc = crcStep(crc, out[i]);
    }
    out[out.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    out[out.length - 1] = (byte) (crc & 0xFF);
    return out;
  }

  private static int crcStep(int value, int input) {
    int cur = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      cur = ((cur << 1) ^ ((cur & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ cur;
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
    for (int i = 0; i < 100; i++) {
      DispatchOutcome outcome =
          L016LocationEventDispatcher.handle(null, null, catalog, guard, cheater, validPacket, null);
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
                        null, null, catalog, guard, member, packet, null);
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
