// 【模块职责】验证 L051_R2PreAuthFrameAdmissionGuard 对预认证超大帧头快速拒收与 WORLD_STATUS 16/17 帧粘包分片调度的 100% 准确性。
// 【上游入口与下游输出】独立 main 入口执行确定性与随机模糊压测，输出断言汇总并非零码退出报告任何回归。
// 【线程模型与不变量】单线程确定性时钟与固定随机种子，无外部网络或磁盘副作用，严格不修改存量类。
// 【修改后的验证入口】编译 server-source 后运行 org.jfzr.redteam.fuzz.L051_R2PreAuthAdmissionFuzzTest。
package org.jfzr.redteam.fuzz;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.redteam.guards.L051_R2PreAuthFrameAdmissionGuard;
import org.jfzr.redteam.guards.L051_R2PreAuthFrameAdmissionGuard.Decision;
import org.jfzr.session.Stage;

public final class L051_R2PreAuthAdmissionFuzzTest {
  private static final int PRE_AUTH_CAP = ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES;
  private static final int UNAUTH_PER_READ = InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH;
  private static final int WORLD_STATUS_LIMIT = InboundRateLimiter.DEFAULT_MAX_PPS_WORLD_STATUS;

  private L051_R2PreAuthAdmissionFuzzTest() {}

  public static void main(String[] args) {
    int checks = 0;
    checks += testPreAuthOversizedHeaders();
    checks += testBoundaryLegalAndPostAuthHeaders();
    checks += testWorldStatusCoalesced16And17Frames();
    checks += testRandomizedCoalescedBurstFuzz();
    checks += testFailClosedInvalidInputs();
    System.out.println("L051_R2_PREAUTH_ADMISSION_FUZZ_OK checks=" + checks);
  }

  private static int testPreAuthOversizedHeaders() {
    int checks = 0;
    int[] probeLengths = {4097, 8192, 32768, 65535};
    for (int declared : probeLengths) {
      byte[] header6 = buildSixByteHeader(declared, FrameCodec.HASH_NETSTREAM, 0x0001);
      FrameCodec.Verdict verdict = FrameCodec.validate(header6, 0, header6.length);
      require(
          verdict.reject() == FrameCodec.Reject.INCOMPLETE && verdict.header() != null,
          "6B header should parse as INCOMPLETE for len=" + declared);
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(declared, PRE_AUTH_CAP, true)
              == Decision.REJECT_CLOSE,
          "preAuth declared=" + declared + " must REJECT_CLOSE");
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkIncompleteVerdict(verdict, PRE_AUTH_CAP, true)
              == Decision.REJECT_CLOSE,
          "incomplete verdict declared=" + declared + " must REJECT_CLOSE");
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(
                  declared, InboundRateLimiter.DEFAULT_MAX_ACC_BYTES, true)
              == Decision.REJECT_CLOSE,
          "preAuth ceiling must hold even with post-auth maxAccBytes for len=" + declared);
      checks += 4;
    }

    // Exhaustive sweep across 4097..65535: 100% REJECT_CLOSE in pre-auth
    for (int declared = PRE_AUTH_CAP + 1; declared <= FrameCodec.MAX_FRAME_U16; declared++) {
      Decision decision =
          L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(declared, PRE_AUTH_CAP, true);
      if (decision != Decision.REJECT_CLOSE) {
        throw new AssertionError("expected REJECT_CLOSE for preAuth declared=" + declared);
      }
    }
    checks++;
    return checks;
  }

  private static int testBoundaryLegalAndPostAuthHeaders() {
    int checks = 0;
    int[] legalPreAuth = {FrameCodec.HEADER_LEN, 7, 256, 4095, PRE_AUTH_CAP};
    for (int declared : legalPreAuth) {
      byte[] header6 = buildSixByteHeader(declared, FrameCodec.HASH_NETSTREAM, 0x0002);
      FrameCodec.Verdict verdict = FrameCodec.validate(header6, 0, header6.length);
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(declared, PRE_AUTH_CAP, true)
              == Decision.ALLOW,
          "preAuth legal declared=" + declared + " must ALLOW");
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkIncompleteVerdict(verdict, PRE_AUTH_CAP, true)
              == Decision.ALLOW,
          "preAuth legal verdict declared=" + declared + " must ALLOW");
      checks += 2;
    }

    for (int declared = FrameCodec.HEADER_LEN; declared <= PRE_AUTH_CAP; declared++) {
      if (L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(declared, PRE_AUTH_CAP, true)
          != Decision.ALLOW) {
        throw new AssertionError("expected ALLOW for preAuth legal len=" + declared);
      }
    }
    checks++;

    int postAuthMax = InboundRateLimiter.DEFAULT_MAX_ACC_BYTES;
    int[] postAuthLegal = {4097, 8192, 32768, FrameCodec.MAX_FRAME_U16};
    for (int declared : postAuthLegal) {
      require(
          L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(declared, postAuthMax, false)
              == Decision.ALLOW,
          "postAuth declared=" + declared + " within maxAccBytes must ALLOW");
      checks++;
    }
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(8193, 8192, false)
            == Decision.REJECT_CLOSE,
        "postAuth declared > effectiveMaxAccBytes must REJECT_CLOSE");
    checks++;

    FrameCodec.Verdict needMore = FrameCodec.validate(new byte[3], 0, 3);
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkIncompleteVerdict(needMore, PRE_AUTH_CAP, true)
            == Decision.ALLOW,
        "NEED_MORE (<6B) should not trigger declared length reject");
    checks++;
    return checks;
  }

  private static int testWorldStatusCoalesced16And17Frames() {
    int checks = 0;
    InboundRateLimiter limiter = new InboundRateLimiter(Stage.WORLD_STATUS);
    long now = TimeUnit.SECONDS.toNanos(20);

    // 16 coalesced frames: 8 dispatched -> DEFER_PUMP (+1ms) -> 8 dispatched, channel stays open
    BatchResult batch16 = simulateCoalescedRead(limiter, now, WORLD_STATUS_LIMIT);
    require(batch16.dispatched == 16, "expected 16 dispatched, got " + batch16.dispatched);
    require(batch16.deferredCount == 1, "expected 1 DEFER_PUMP, got " + batch16.deferredCount);
    require(!batch16.closed, "16-frame WORLD_STATUS batch must keep channel open");
    checks += 3;

    // 17th frame 500ms later in same 1s window must REJECT_CLOSE immediately
    long halfSecLater = now + TimeUnit.MILLISECONDS.toNanos(500);
    BatchResult frame17Later = simulateCoalescedRead(limiter, halfSecLater, 1);
    require(frame17Later.dispatched == 0, "17th frame in 1s window must not dispatch");
    require(frame17Later.closed, "17th frame in 1s window must REJECT_CLOSE");
    checks += 2;

    // Fresh limiter: single TCP read with 17 coalesced frames -> 16 allowed, 17th REJECT_CLOSE
    InboundRateLimiter burst17Limiter = new InboundRateLimiter(Stage.WORLD_STATUS);
    BatchResult burst17 = simulateCoalescedRead(burst17Limiter, now, WORLD_STATUS_LIMIT + 1);
    require(burst17.dispatched == 16, "expected 16 before 17th reject, got " + burst17.dispatched);
    require(burst17.deferredCount == 1, "expected 1 DEFER_PUMP before 17th reject");
    require(burst17.closed, "17th coalesced frame must trigger REJECT_CLOSE");
    checks += 3;

    // After 1s window reset, another 16-frame coalesced batch succeeds
    long nextWindow = now + TimeUnit.SECONDS.toNanos(1) + TimeUnit.MILLISECONDS.toNanos(10);
    BatchResult secondBatch16 = simulateCoalescedRead(limiter, nextWindow, WORLD_STATUS_LIMIT);
    require(secondBatch16.dispatched == 16 && !secondBatch16.closed, "post-reset 16 frames failed");
    checks++;
    return checks;
  }

  private static int testRandomizedCoalescedBurstFuzz() {
    int checks = 0;
    SplittableRandom rng = new SplittableRandom(0x0051_2026L);
    Stage[] unauthStages = {Stage.WORLD_STATUS, Stage.GATEWAY};
    long baseTime = TimeUnit.SECONDS.toNanos(100);

    for (int trial = 0; trial < 500; trial++) {
      Stage stage = unauthStages[trial % unauthStages.length];
      InboundRateLimiter limiter = new InboundRateLimiter(stage);
      int effectiveBurstCap = Math.min(limiter.maxFramesPerSec(), limiter.maxBurstFramesPer100Ms());
      int framesInBatch = 1 + rng.nextInt(32);
      BatchResult result = simulateCoalescedRead(limiter, baseTime + trial * 1000L, framesInBatch);

      if (framesInBatch <= effectiveBurstCap) {
        require(!result.closed && result.dispatched == framesInBatch, "legal unauth batch failed");
        int expectedDefers = (framesInBatch - 1) / UNAUTH_PER_READ;
        require(result.deferredCount == expectedDefers, "unexpected DEFER_PUMP count");
      } else {
        require(result.closed && result.dispatched == effectiveBurstCap, "overflow batch not closed");
      }
      checks++;
    }
    return checks;
  }

  private static int testFailClosedInvalidInputs() {
    int checks = 0;
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(0, PRE_AUTH_CAP, true)
            == Decision.REJECT_CLOSE,
        "len=0 must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(5, PRE_AUTH_CAP, true)
            == Decision.REJECT_CLOSE,
        "len=5 must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(65536, 131070, false)
            == Decision.REJECT_CLOSE,
        "len=65536 must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkDeclaredLength(64, 0, true)
            == Decision.REJECT_CLOSE,
        "effectiveMaxAccBytes=0 must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkIncompleteVerdict(null, PRE_AUTH_CAP, true)
            == Decision.REJECT_CLOSE,
        "null verdict must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(-1, 8, 16, 16)
            == Decision.REJECT_CLOSE,
        "negative dispatchedInPump must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(0, 0, 16, 16)
            == Decision.REJECT_CLOSE,
        "perReadLimit=0 must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(8, 8, 0, 8)
            == Decision.REJECT_CLOSE,
        "exhausted 1s window must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(8, 8, 8, 0)
            == Decision.REJECT_CLOSE,
        "exhausted 100ms burst must REJECT_CLOSE");
    require(
        L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(8, 8, null)
            == Decision.REJECT_CLOSE,
        "null rateLimiter must REJECT_CLOSE");
    checks += 10;
    return checks;
  }

  private static BatchResult simulateCoalescedRead(
      InboundRateLimiter limiter, long startNanos, int totalFrames) {
    int remaining = totalFrames;
    int totalDispatched = 0;
    int deferredCount = 0;
    long now = startNanos;
    if (!limiter.tryConsumeBytes(now, totalFrames * 8)) {
      return new BatchResult(0, 0, true);
    }

    while (remaining > 0) {
      int dispatchedInPump = 0;
      boolean deferredThisPump = false;
      while (remaining > 0) {
        Decision decision =
            L051_R2PreAuthFrameAdmissionGuard.checkUnauthPerReadBudget(
                dispatchedInPump, UNAUTH_PER_READ, limiter);
        if (decision == Decision.REJECT_CLOSE) {
          return new BatchResult(totalDispatched, deferredCount, true);
        }
        if (decision == Decision.DEFER_PUMP) {
          deferredCount++;
          deferredThisPump = true;
          now += TimeUnit.MILLISECONDS.toNanos(1);
          break;
        }
        if (!limiter.tryConsumeFrame(now)) {
          return new BatchResult(totalDispatched, deferredCount, true);
        }
        dispatchedInPump++;
        totalDispatched++;
        remaining--;
      }
      if (!deferredThisPump && remaining > 0) {
        throw new AssertionError("pump exited without defer while frames remained");
      }
    }
    return new BatchResult(totalDispatched, deferredCount, false);
  }

  private static byte[] buildSixByteHeader(int totalLength, int streamHash, int opcode) {
    byte[] header = new byte[FrameCodec.HEADER_LEN];
    header[0] = (byte) (totalLength & 0xFF);
    header[1] = (byte) ((totalLength >>> 8) & 0xFF);
    header[2] = (byte) (streamHash & 0xFF);
    header[3] = (byte) ((streamHash >>> 8) & 0xFF);
    header[4] = (byte) (opcode & 0xFF);
    header[5] = (byte) ((opcode >>> 8) & 0xFF);
    return header;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record BatchResult(int dispatched, int deferredCount, boolean closed) {}
}
