/* 【模块职责】在 Netty EmbeddedChannel 上复现 c76e293b7 偏移 6 容器走私基线，并模糊验证 L051_R2ContainerAllowlistGuard 拦截率。
 * 【上游入口与下游输出】无外部资产独立运行，依赖 server.jar 与 app/lib，断言全部走私拦截率 100% 且合法容器还原率 100%。
 * 【线程模型与不变量】纯内存单线程测试；EmbeddedChannel 写入的 ByteBuf 须 0 泄漏（refCnt == 0），并验证心跳帧 0x0237 兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L051_R2ContainerAllowlistGuard 或容器策略后须全量运行本套件。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_R2ContainerAllowlistGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.SessionManager;

public final class L051_R2ContainerSmuggleFuzzTest {
  private static final long FUZZ_SEED = 0x4C30_3531_5232L;
  private static final int FUZZ_ROUNDS = 1_000;
  private static final int PROBE5_OUTER_OPCODE = 0x1111;
  private static final int PROBE5_S2C_TARGET = 0x945D; // SessionSystem::WhoAreYou (S2C)

  private L051_R2ContainerSmuggleFuzzTest() {}

  public static void main(String[] args) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int[] pureC2sOpcodes = collectOpcodesByPolicy(opcodes, true);
    int[] blockedRegisteredOpcodes = collectOpcodesByPolicy(opcodes, false);
    require(pureC2sOpcodes.length >= 600, "纯 C2S Opcode 数量异常: " + pureC2sOpcodes.length);
    require(blockedRegisteredOpcodes.length >= 800, "非 C2S/冲突 Opcode 数量异常: " + blockedRegisteredOpcodes.length);

    verifyBaselineProbe5SmuggleOnEmbeddedChannel(opcodes);
    verifyHeartbeatCompatibilityOnEmbeddedChannel(opcodes);

    Random rng = new Random(FUZZ_SEED);
    verifyRandomDisallowedOuterSmuggleBlocked(rng, opcodes, pureC2sOpcodes, blockedRegisteredOpcodes);
    verifyRandomDisallowedInnerSmuggleBlocked(rng, opcodes, blockedRegisteredOpcodes);
    verifyRandomGarbagePrefixAndTrailerBlocked(rng, opcodes, pureC2sOpcodes);
    verifyLegitimateAllowlistedContainersRestored(rng, opcodes, pureC2sOpcodes);
    verifyCustomPredicateAndFailClosedBounds(opcodes, pureC2sOpcodes[0]);

    System.out.printf(
        "L051_R2ContainerSmuggleFuzzTest PASS: baseline_probe5_smuggle=1, "
            + "guard_outer_smuggle_blocked=%d/%d (100%%), "
            + "guard_s2c_inner_blocked=%d/%d (100%%), "
            + "guard_garbage_prefix_blocked=%d/%d (100%%), "
            + "legit_restored=%d/%d (100%%)%n",
        FUZZ_ROUNDS, FUZZ_ROUNDS,
        FUZZ_ROUNDS, FUZZ_ROUNDS,
        FUZZ_ROUNDS, FUZZ_ROUNDS,
        FUZZ_ROUNDS, FUZZ_ROUNDS);
  }

  /**
   * 在 EmbeddedChannel + ConnectionHandler 上复现提交 c76e293b7 的 PROBE-5 偏移 6 走私基线：
   * 外层 0x73DE / 0x1111 + 偏移 6 精确长度 0x55E0 / 0x945D 在未接线防线时仍会改派成功。
   */
  private static void verifyBaselineProbe5SmuggleOnEmbeddedChannel(OpcodeRegistry opcodes) {
    byte[] payload = new byte[] {(byte) 0xCA, (byte) 0xFE, 0x05, 0x51};
    byte[] innerFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, PROBE5_S2C_TARGET, payload);
    byte[] probe5Frame = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, PROBE5_OUTER_OPCODE, innerFrame);

    RecordingStageHandler recorder = new RecordingStageHandler();
    EmbeddedChannel channel = newEmbeddedConnection(opcodes, recorder);
    try {
      ByteBuf buf = Unpooled.wrappedBuffer(probe5Frame);
      channel.writeInbound(buf);
      require(buf.refCnt() == 0, "PROBE-5 基线写入后 ByteBuf 发生泄漏");

      int structuredArbitraryOpcodeSmuggle = 0;
      for (Packet pkt : recorder.received) {
        if (pkt.opcode() == PROBE5_S2C_TARGET && Arrays.equals(payload, pkt.body())) {
          structuredArbitraryOpcodeSmuggle++;
        }
      }
      require(
          structuredArbitraryOpcodeSmuggle == 1,
          "基线 c76e293b7 应复现 PROBE-5 structuredArbitraryOpcodeSmuggle=1，实际="
              + structuredArbitraryOpcodeSmuggle);
    } finally {
      channel.finishAndReleaseAll();
    }

    Packet guarded = L051_R2ContainerAllowlistGuard.safeUnwrapStrict(probe5Frame, opcodes);
    require(guarded == null, "L051_R2ContainerAllowlistGuard 必须 100% 拦截 PROBE-5 偏移 6 走私");
  }

  /** 验证原版 0x73DE / 0x0237 心跳帧在 EmbeddedChannel 与防线中均保持保活契约。 */
  private static void verifyHeartbeatCompatibilityOnEmbeddedChannel(OpcodeRegistry opcodes) {
    byte[] hbEmpty = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    require(FrameCodec.isHeartbeat(hbEmpty), "空载荷 0x73DE/0x0237 必须识别为心跳");
    require(
        L051_R2ContainerAllowlistGuard.safeUnwrapStrict(hbEmpty, opcodes) == null,
        "心跳帧在默认策略下必须返回 null");
    require(
        L051_R2ContainerAllowlistGuard.safeUnwrapStrict(hbEmpty, opcodes, op -> true, op -> true) == null,
        "心跳帧即使在宽松自定义谓词下也必须返回 null");

    RecordingStageHandler recorder = new RecordingStageHandler();
    EmbeddedChannel channel = newEmbeddedConnection(opcodes, recorder);
    try {
      ByteBuf buf = Unpooled.wrappedBuffer(hbEmpty);
      channel.writeInbound(buf);
      require(buf.refCnt() == 0, "心跳帧 ByteBuf 发生泄漏");
      require(channel.isActive(), "心跳帧不应触发断链");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 1,000 组随机非白名单外层 Opcode（偏移 6 精确长度内层帧）：拦截率必须 100%。 */
  private static void verifyRandomDisallowedOuterSmuggleBlocked(
      Random rng, OpcodeRegistry opcodes, int[] pureC2sOpcodes, int[] blockedRegisteredOpcodes) {
    int blocked = 0;
    for (int i = 0; i < FUZZ_ROUNDS; i++) {
      int outerOp = nextDisallowedOuterOpcode(rng);
      int innerOp =
          (i & 1) == 0
              ? pureC2sOpcodes[rng.nextInt(pureC2sOpcodes.length)]
              : blockedRegisteredOpcodes[rng.nextInt(blockedRegisteredOpcodes.length)];
      byte[] body = randomBytes(rng, rng.nextInt(33));
      byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOp, body);
      byte[] container = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOp, inner);

      require(FrameCodec.unwrapContainer(container) != null, "基线 FrameCodec 应仍放行偏移 6 任意外层");
      if (L051_R2ContainerAllowlistGuard.safeUnwrapStrict(container, opcodes) == null) {
        blocked++;
      }
    }
    require(blocked == FUZZ_ROUNDS, "随机非白名单外层走私未 100% 拦截: " + blocked);
  }

  /** 1,000 组白名单外层 + 随机 S2C/冲突/未注册内层 Opcode：拦截率必须 100%。 */
  private static void verifyRandomDisallowedInnerSmuggleBlocked(
      Random rng, OpcodeRegistry opcodes, int[] blockedRegisteredOpcodes) {
    int blocked = 0;
    for (int i = 0; i < FUZZ_ROUNDS; i++) {
      int outerOp =
          (i & 1) == 0
              ? L051_R2ContainerAllowlistGuard.OUTER_CONTAINER_STANDARD
              : L051_R2ContainerAllowlistGuard.OUTER_CONTAINER_EMPTY_BODY;
      int innerOp =
          (i % 5 == 0)
              ? nextUnregisteredOpcode(rng, opcodes)
              : blockedRegisteredOpcodes[rng.nextInt(blockedRegisteredOpcodes.length)];
      byte[] body = randomBytes(rng, rng.nextInt(33));
      byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOp, body);
      byte[] container = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOp, inner);

      if (L051_R2ContainerAllowlistGuard.safeUnwrapStrict(container, opcodes) == null) {
        blocked++;
      }
    }
    require(blocked == FUZZ_ROUNDS, "随机 S2C/未注册内层走私未 100% 拦截: " + blocked);
  }

  /** 1,000 组随机垃圾前缀（含旧版偏移 8/10/12 移位）及尾字节污染：拦截率必须 100%。 */
  private static void verifyRandomGarbagePrefixAndTrailerBlocked(
      Random rng, OpcodeRegistry opcodes, int[] pureC2sOpcodes) {
    int blocked = 0;
    for (int i = 0; i < FUZZ_ROUNDS; i++) {
      int innerOp = pureC2sOpcodes[rng.nextInt(pureC2sOpcodes.length)];
      byte[] body = randomBytes(rng, rng.nextInt(25));
      byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOp, body);

      byte[] mutatedBody;
      if (i % 3 == 0) {
        int prefixLen = (i % 2 == 0) ? 2 : 4; // 复现旧防线偏移 10/12 移位场景
        mutatedBody = concat(randomBytes(rng, prefixLen), inner);
      } else if (i % 3 == 1) {
        int prefixLen = 1 + rng.nextInt(16);
        mutatedBody = concat(randomBytes(rng, prefixLen), inner);
      } else {
        int trailerLen = 1 + rng.nextInt(8);
        mutatedBody = concat(inner, randomBytes(rng, trailerLen));
      }

      byte[] container =
          FrameCodec.packetBuffer(
              FrameCodec.HASH_COMPRESSED,
              L051_R2ContainerAllowlistGuard.OUTER_CONTAINER_STANDARD,
              mutatedBody);
      if (L051_R2ContainerAllowlistGuard.safeUnwrapStrict(container, opcodes) == null) {
        blocked++;
      }
    }
    require(blocked == FUZZ_ROUNDS, "垃圾前缀/尾字节容器走私未 100% 拦截: " + blocked);
  }

  /** 1,000 组白名单外层 + 纯 C2S 内层合法容器帧（含空载荷与随机载荷）：还原率必须 100%。 */
  private static void verifyLegitimateAllowlistedContainersRestored(
      Random rng, OpcodeRegistry opcodes, int[] pureC2sOpcodes) {
    int restored = 0;
    for (int i = 0; i < FUZZ_ROUNDS; i++) {
      int outerOp =
          (i & 1) == 0
              ? L051_R2ContainerAllowlistGuard.OUTER_CONTAINER_STANDARD
              : L051_R2ContainerAllowlistGuard.OUTER_CONTAINER_EMPTY_BODY;
      int innerOp = pureC2sOpcodes[rng.nextInt(pureC2sOpcodes.length)];
      byte[] expectedBody = (i % 4 == 0) ? new byte[0] : randomBytes(rng, 1 + rng.nextInt(64));
      byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOp, expectedBody);
      byte[] container = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOp, inner);

      Packet actual = L051_R2ContainerAllowlistGuard.safeUnwrapStrict(container, opcodes);
      if (actual != null
          && actual.opcode() == innerOp
          && Arrays.equals(expectedBody, actual.body())) {
        restored++;
      }
    }
    require(restored == FUZZ_ROUNDS, "合法白名单容器帧未 100% 还原: " + restored);
  }

  private static void verifyCustomPredicateAndFailClosedBounds(
      OpcodeRegistry opcodes, int sampleC2sOp) {
    byte[] payload = new byte[] {0x0A, 0x0B, 0x0C};
    byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, sampleC2sOp, payload);
    byte[] customOuter = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x2222, inner);

    require(L051_R2ContainerAllowlistGuard.safeUnwrapStrict(customOuter, opcodes) == null, "默认策略应拒绝 0x2222");
    Packet allowed =
        L051_R2ContainerAllowlistGuard.safeUnwrapStrict(
            customOuter, opcodes, op -> op == 0x2222, op -> op == sampleC2sOp);
    require(allowed != null && allowed.opcode() == sampleC2sOp && Arrays.equals(payload, allowed.body()),
        "自定义双白名单应精确放行");

    byte[] nonContainer = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, sampleC2sOp, inner);
    require(L051_R2ContainerAllowlistGuard.safeUnwrapStrict(nonContainer, opcodes) == null, "非 0x73DE 流应返回 null");

    byte[] nestedCompressed =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x1001, inner);
    byte[] doubleWrapped =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x1001, nestedCompressed);
    require(L051_R2ContainerAllowlistGuard.safeUnwrapStrict(doubleWrapped, opcodes) == null, "嵌套 0x73DE 必须拦截");

    byte[] wrongOuterLen = Arrays.copyOf(customOuter, customOuter.length);
    wrongOuterLen[0] = (byte) ((customOuter.length + 2) & 0xFF);
    require(
        L051_R2ContainerAllowlistGuard.safeUnwrapStrict(wrongOuterLen, opcodes, op -> true, op -> true) == null,
        "外层长度头篡改必须拦截");
  }

  private static EmbeddedChannel newEmbeddedConnection(
      OpcodeRegistry opcodes, StageHandler stageHandler) {
    SessionManager sessions = new SessionManager();
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    ConnectionHandler handler =
        new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, stageHandler, clock::get);
    return new EmbeddedChannel(handler);
  }

  private static int[] collectOpcodesByPolicy(OpcodeRegistry opcodes, boolean wantAllowedC2s) {
    List<Integer> list = new ArrayList<>();
    for (Integer id : opcodes.all().keySet()) {
      boolean allowed = L051_R2ContainerAllowlistGuard.isDefaultAllowedInnerOpcode(id);
      if (allowed == wantAllowedC2s) {
        list.add(id);
      }
    }
    int[] result = new int[list.size()];
    for (int i = 0; i < list.size(); i++) {
      result[i] = list.get(i);
    }
    return result;
  }

  private static int nextDisallowedOuterOpcode(Random rng) {
    int op;
    do {
      op = rng.nextInt(0x10000);
    } while (L051_R2ContainerAllowlistGuard.isDefaultAllowedOuterOpcode(op)
        || op == FrameCodec.OP_HEARTBEAT);
    return op;
  }

  private static int nextUnregisteredOpcode(Random rng, OpcodeRegistry opcodes) {
    int op;
    do {
      op = rng.nextInt(0x10000);
    } while (opcodes.contains(op));
    return op;
  }

  private static byte[] randomBytes(Random rng, int len) {
    byte[] out = new byte[len];
    rng.nextBytes(out);
    return out;
  }

  private static byte[] concat(byte[] first, byte[] second) {
    byte[] out = new byte[first.length + second.length];
    System.arraycopy(first, 0, out, 0, first.length);
    System.arraycopy(second, 0, out, first.length, second.length);
    return out;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051_R2ContainerSmuggleFuzzTest 失败: " + message);
    }
  }

  private static final class RecordingStageHandler implements StageHandler {
    private final List<Packet> received = new ArrayList<>();

    @Override
    public Stage stage() {
      return Stage.GAME;
    }

    @Override
    public void onConnect(Session clientSession) {}

    @Override
    public void onPacket(Session clientSession, Packet packet) {
      this.received.add(packet);
    }
  }
}
