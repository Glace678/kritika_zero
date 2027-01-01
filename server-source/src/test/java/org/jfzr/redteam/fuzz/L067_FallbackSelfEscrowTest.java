// 【模块职责】独立回归验证 L067 回退交易自托管守卫，覆盖非正数对手、同角色自托管、重复换人覆盖与合法异角色注册。
// 【上游入口与下游输出】直接调用 L067_FallbackTradeStateGuard 与隔离临时 SQLite 下的 P12SocialService 离线回退路径。
// 【线程模型与不变量】单线程隔离临时库运行；拒绝非法注册时原 existing 会话状态与托管物品严格不变，结束清理全部索引。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 assertPartnerRegistrationSafe 规则后，执行 build.py 并运行本类 main 复测。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L067_FallbackTradeStateGuard;
import org.jfzr.session.Session;

public final class L067_FallbackSelfEscrowTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L067_FallbackSelfEscrowTest() {}

  public static void main(String[] args) throws Exception {
    verifyNonPositivePartnerRejected();
    verifySelfEscrowRejected();
    verifyPartnerOverwriteRejected();
    verifyLegitimateDistinctPartnerAllowed();
    verifyOfflineEscrowStatePreservedOnRejection();
    System.out.println("PASS L067_FallbackSelfEscrowTest checks=" + CHECKS.get());
  }

  private static void verifyNonPositivePartnerRejected() {
    int[] invalidPartners = {0, -1, -999, Integer.MIN_VALUE};
    for (int partnerId : invalidPartners) {
      expectThrows(
          IllegalArgumentException.class,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, partnerId),
          "2-arg guard must reject partnerId=" + partnerId);
      expectThrows(
          IllegalArgumentException.class,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 0, partnerId),
          "3-arg existingPartner guard must reject partnerId=" + partnerId);
      expectThrows(
          IllegalArgumentException.class,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, partnerId, false),
          "3-arg busy guard must reject partnerId=" + partnerId);
      expectThrows(
          IllegalArgumentException.class,
          () ->
              L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(
                  101, 0, partnerId, false),
          "4-arg guard must reject partnerId=" + partnerId);
    }
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(0, 202),
        "2-arg guard must reject initiatorId=0");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(-7, 202),
        "2-arg guard must reject negative initiatorId");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, -3, 202),
        "3-arg guard must reject negative existingPartnerId");
  }

  private static void verifySelfEscrowRejected() {
    int[] actorIds = {1, 101, 70671, Integer.MAX_VALUE};
    for (int actorId : actorIds) {
      expectThrows(
          IllegalStateException.class,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(actorId, actorId),
          "C07 2-arg guard must block self-escrow actorId=" + actorId);
      expectThrows(
          IllegalStateException.class,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(actorId, 0, actorId),
          "C07 3-arg guard must block self-escrow actorId=" + actorId);
      expectThrows(
          IllegalStateException.class,
          () ->
              L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(actorId, actorId, false),
          "C07 3-arg busy guard must block self-escrow actorId=" + actorId);
      expectThrows(
          IllegalStateException.class,
          () ->
              L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(
                  actorId, 0, actorId, false),
          "C07 4-arg guard must block self-escrow actorId=" + actorId);
    }
  }

  private static void verifyPartnerOverwriteRejected() {
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 303),
        "Guard must block swapping bound partner 202 -> 303");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 303, false),
        "4-arg guard must block swapping bound partner 202 -> 303");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 101),
        "Guard must block self-escrow even when partner already bound");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 0, 202, true),
        "4-arg guard must block partner already active in another trade");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 202, true),
        "4-arg guard must block busy flag even for same partner");
  }

  private static void verifyLegitimateDistinctPartnerAllowed() {
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202);
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 0, 202);
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 202);
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, false);
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 0, 202, false);
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 202, 202, false);
    CHECKS.addAndGet(6);
  }

  private static void verifyOfflineEscrowStatePreservedOnRejection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-self-escrow-");
    int charA = 76701;
    int charB = 76702;
    int charC = 76703;
    try (Database db = new Database(dir.resolve("l067_self_escrow.db").toString())) {
      try {
        db.applySchema();
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        runOfflineEscrowScenarios(dao, charA, charB, charC);
      } finally {
        P12SocialService.onCharacterDisconnect(null, charA);
        P12SocialService.onCharacterDisconnect(null, charB);
        P12SocialService.onCharacterDisconnect(null, charC);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void runOfflineEscrowScenarios(
      P12WaveStateDao dao, int charA, int charB, int charC) {
    Session sessionA = offlineSession(charA, "L067InitA");
    Session sessionB = offlineSession(charB, "L067PartB");
    verifyPendingRejectionPreservesState(dao, sessionA, charA);
    verifyEscrowRejectionAndLegitimateFlow(dao, sessionA, sessionB, charA, charB, charC);
  }

  private static void verifyPendingRejectionPreservesState(
      P12WaveStateDao dao, Session sessionA, int charA) {
    dispatch(dao, charA, sessionA, P12SocialService.OP_TRADE_BEGIN, wide("L067PartB"));
    var pending = P12SocialService.currentTrade(charA);
    check(pending != null && "PENDING".equals(pending.status()), "begin -> PENDING");

    check(
        !guardedRegisterPartnerEscrow(dao, charA, 0, 50L, Set.of(91001L)),
        "guarded registration must reject partnerId=0");
    check(
        !guardedRegisterPartnerEscrow(dao, charA, charA, 50L, Set.of(91001L)),
        "guarded registration must reject self-escrow on PENDING");
    var afterPendingReject = P12SocialService.currentTrade(charA);
    check(
        afterPendingReject != null
            && "PENDING".equals(afterPendingReject.status())
            && afterPendingReject.partnerId() == 0,
        "PENDING trade must remain unchanged after rejected self-escrow");
  }

  private static void verifyEscrowRejectionAndLegitimateFlow(
      P12WaveStateDao dao, Session sessionA, Session sessionB, int charA, int charB, int charC) {
    dispatch(
        dao, charB, sessionB, P12SocialService.OP_TRADE_ANSWER, new PacketWriter().u32(0).toByteArray());
    dispatch(
        dao,
        charA,
        sessionA,
        P12SocialService.OP_TRADE_PUT_ITEM,
        new PacketWriter().u64(90001L).toByteArray());
    var beforeReject = P12SocialService.currentTrade(charA);
    check(
        beforeReject != null
            && beforeReject.partnerId() == charB
            && beforeReject.itemsA().contains(90001L),
        "initiator item escrowed and partner B bound");

    check(
        !guardedRegisterPartnerEscrow(dao, charA, charA, 100L, Set.of(90002L)),
        "guarded registration must reject self-escrow after putItem");
    check(
        !guardedRegisterPartnerEscrow(dao, charA, charC, 100L, Set.of(90002L)),
        "guarded registration must reject partner swap B -> C");
    var afterReject = P12SocialService.currentTrade(charA);
    check(
        afterReject != null
            && afterReject.partnerId() == charB
            && afterReject.itemsA().equals(beforeReject.itemsA())
            && afterReject.itemsB().isEmpty()
            && afterReject.partnerGold() == 0L,
        "existing session state and initiator items must remain intact after rejection");

    verifyLegitimatePartnerRegistration(dao, charA, charB);
  }

  private static void verifyLegitimatePartnerRegistration(
      P12WaveStateDao dao, int charA, int charB) {
    check(
        guardedRegisterPartnerEscrow(dao, charA, charB, 250L, Set.of(90002L)),
        "guarded registration must allow legitimate distinct partner B");
    var escrowed = P12SocialService.currentTrade(charA);
    check(
        escrowed != null
            && "ESCROW".equals(escrowed.status())
            && escrowed.initiatorId() == charA
            && escrowed.partnerId() == charB
            && escrowed.partnerGold() == 250L
            && escrowed.itemsA().contains(90001L)
            && escrowed.itemsB().contains(90002L),
        "legitimate bilateral escrow must preserve both parties and items");

    check(
        guardedRegisterPartnerEscrow(dao, charA, charB, 300L, Set.of(90002L, 90003L)),
        "same bound partner B updating escrow offer must remain allowed");
    var updated = P12SocialService.currentTrade(charA);
    check(
        updated != null && updated.partnerGold() == 300L && updated.itemsB().size() == 2,
        "same partner escrow update reflected");
  }

  private static boolean guardedRegisterPartnerEscrow(
      P12WaveStateDao dao, int initiatorId, int partnerId, long partnerGold, Set<Long> partnerItems) {
    var existing = P12SocialService.currentTrade(initiatorId);
    if (existing == null) {
      return false;
    }
    try {
      L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(
          existing.initiatorId(), existing.partnerId(), partnerId);
    } catch (IllegalArgumentException | IllegalStateException blocked) {
      return false;
    }
    return P12SocialService.registerPartnerEscrow(
        dao, initiatorId, partnerId, partnerGold, partnerItems);
  }

  private static Session offlineSession(int characterId, String account) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, int characterId, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    Packet packet = new Packet(opcode, body);
    P12SocialService.handleWave3(dao, characterId, session, "TradeSystem", packet, overrides);
    return overrides;
  }

  private static byte[] wide(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    return new PacketWriter().u16(text.length() + 1).bytes(utf16).u16(0).toByteArray();
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String context) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        CHECKS.incrementAndGet();
        return;
      }
      throw new AssertionError(context + " threw unexpected " + thrown.getClass().getName(), thrown);
    }
    throw new AssertionError(context + " expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
