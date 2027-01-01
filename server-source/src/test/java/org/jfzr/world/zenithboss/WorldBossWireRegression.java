/* 【模块职责】直接对冻结 JAR 的现有登记、只读包布局与应用层校验做离线回归。
 * 【上游入口与下游输出】P4FeatureRouter 输出登记范围；原生编码器回读为紧凑风险边界回执。
 * 【线程模型与不变量】单冷 JVM，无数据库、会话、网络或活动；响应哈希只代表字节合同。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得据此声称选角已过、真实路由发包、奖励处理或客户端完成验证。
 */

package org.jfzr.world.zenithboss;

import static org.jfzr.world.zenithboss.WorldBossCatalogRegression.need;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;

public final class WorldBossWireRegression {
  private static final int WB_INFO = 0xc356;
  private static final int WB_REWARD = 0x4bb9;
  private static final int WEEKLY_DPS = 0xa135;

  private record Registration(String domain, Scope scope) {}

  private WorldBossWireRegression() {}

  public static void main(String[] args) throws Exception {
    var binder = registered();
    var columns = new ArrayList<String>();
    for (int opcode : List.of(WB_INFO, WB_REWARD, WEEKLY_DPS)) {
      var entry = binder.get(opcode);
      need(entry != null && entry.scope() == Scope.SOLO && entry.domain().equals("social.queries"),
          "World boss query moved to an unverified registration");
      columns.add("binding\t" + Integer.toHexString(opcode) + "\t" + entry.domain() + "\t" + entry.scope());
    }
    var parsed = checkedEnvelopes();
    columns.add("envelopes\t" + parsed);
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (int repeat = 0; repeat < 16; repeat++) {
      timed(columns, "info", Phase8EconomyCodec.worldBossInfoEmpty(), digest);
      timed(columns, "reward", Phase8EconomyCodec.worldBossRewardEmpty(), digest);
    }
    Files.write(Path.of(args[0]), columns, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    System.out.println("BOSS_CODEC pid=" + ProcessHandle.current().pid() + " checks=" + columns.size()
        + " native_registration=true runtime_session=false malformed_envelopes=" + parsed);
  }

  private static Map<Integer, Registration> registered() {
    var found = new HashMap<Integer, Registration>();
    P4FeatureRouter.register((domain, scope, handler, codes) -> {
      need(handler != null, "Query missing registered handler");
      for (int request : codes) {
        var old = found.putIfAbsent(request, new Registration(domain, scope));
        need(old == null, "Duplicate route registration");
      }
    });
    return found;
  }

  private static void timed(List<String> rows, String tag, Packet wire, MessageDigest digest) {
    long start = System.nanoTime();
    var back = NativeStructuredCodec.decode(wire.opcode(), wire.body());
    var fields = NativeStructuredCodec.absentState(wire.opcode());
    byte[] returned = NativeStructuredCodec.encode(wire.opcode(), fields);
    long elapsed = System.nanoTime() - start;
    need(Arrays.equals(wire.body(), returned), "Absent state layouts differ");
    need(back.values().keySet().equals(fields.keySet()), "Unknown opcode field");
    String hash = HexFormat.of().formatHex(digest.digest(wire.body()));
    rows.add(tag + "\t" + elapsed + "\t" + hash);
  }

  private static int checkedEnvelopes() {
    need(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "Legacy fixture switch is not valid here");
    Packet info = checked(WB_INFO, new byte[0]);
    need(NativeRequestEnvelope.payload(info, 0, 0).length == 0, "Wrong world boss info request length");
    for (byte enabled : new byte[] {0, 1}) {
      Packet flag = checked(WB_REWARD, new byte[] {enabled});
      byte[] body = NativeRequestEnvelope.payload(flag, 1, 1);
      need(body[0] == enabled, "IsSync field drift");
    }
    Packet invalid = checked(WB_INFO, new byte[0]);
    invalid.body()[2] ^= 1;
    reject(invalid, 0);
    reject(checked(WB_INFO, new byte[] {0}), 0);
    reject(checked(WB_REWARD, new byte[0]), 1);
    reject(checked(WB_REWARD, new byte[] {0, 0}), 1);
    return 4;
  }

  private static Packet checked(int opcode, byte[] fields) {
    int whole = FrameCodec.HEADER_LEN + fields.length + 3;
    var buffer = ByteBuffer.allocate(whole).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putShort((short) whole).putShort((short) FrameCodec.HASH_NETSTREAM);
    buffer.putShort((short) opcode).put(fields).put((byte) 40);
    int check = checksum(buffer.array(), buffer.position());
    buffer.put((byte) (check >>> 8)).put((byte) check);
    return new Packet(opcode, Arrays.copyOfRange(buffer.array(), FrameCodec.HEADER_LEN, whole));
  }

  private static int checksum(byte[] wire, int limit) {
    int crc = 0;
    for (int i = 0; i < limit; i++) {
      crc ^= (wire[i] & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int carried = crc >>> 15;
        crc = ((crc << 1) ^ (carried * 0x8005)) & 0xffff;
      }
    }
    return crc;
  }

  private static void reject(Packet packet, int length) {
    try {
      NativeRequestEnvelope.payload(packet, length, length);
      throw new AssertionError("Wrong native length/checksum was accepted");
    } catch (IllegalArgumentException failure) {
      need(failure.getMessage() != null, "Unchecked failure");
    }
  }

  record RewardView(
      int result, long bossHp, int bossLevel, int points, int receivable, int claimed) {}

  static RewardView decodeReward(Packet packet) {
    need(packet.opcode() == 0x9ED3 && packet.body().length == 18,
        "unexpected reward packet opcode/length");
    ByteBuffer buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    return new RewardView(
        buf.getInt(),
        Integer.toUnsignedLong(buf.getInt()),
        buf.getInt(),
        buf.getInt(),
        Byte.toUnsignedInt(buf.get()),
        Byte.toUnsignedInt(buf.get()));
  }
}
