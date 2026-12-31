/* 【模块职责】提供师徒解约协议 0x394F/0xA7D6/0x1A76 的线协议编解码与 0x3DD6 碰撞保护，全部事务委托至单一状态机。
 * 【上游入口与下游输出】L009ExtensionRegistrar 路由进入；事务与冷却/推送闭环统一委托至 L009MentorPeacefulBreakGuard。
 * 【线程模型与不变量】无会话可变状态；与 L009MentorPeacefulBreakGuard 共享同一时钟与原子事务，杜绝双状态机分叉。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整回包开关或校验逻辑后运行 L009MentorBreakProtocolTest 与 L009ExtensionAssemblyTest。
 */

package org.jfzr.expansion.l009;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009MentorBreakRouter {
  private static final Logger log = LoggerFactory.getLogger(L009MentorBreakRouter.class);

  public static final int OP_C2S_BREAK_MENTOR = P12FriendMentorService.OP_BREAK_MENTOR; // 0x1A76
  public static final int OP_C2S_BREAK_MENTOR_AGREE_IG5 = 0x394F; // 14671
  public static final int OP_C2S_BREAK_MENTOR_AGREE_LEGACY =
      P12FriendMentorService.OP_BREAK_MENTOR_AGREE; // 0xA7D6 (42966)

  public static final int OP_S2C_BREAK_AGREE_DEFAULT = 0xF2DE; // 62174
  public static final int OP_S2C_BREAK_AGREE_IG5_COLLISION = 0x3DD6; // 15830 (PartySystem::SetLeader)

  public static final String PROP_ENABLED = L009ExtensionRegistrar.PROP_ENABLED;
  public static final String PROP_BREAK_AGREE_REPLY_OPCODE = "jfzr.l009.breakAgreeReplyOpcode";

  private static final AtomicBoolean COLLISION_WARNED = new AtomicBoolean(false);

  private L009MentorBreakRouter() {}

  public static boolean isEnabled() {
    return L009ExtensionRegistrar.isEnabled();
  }

  public static void setClockForTest(Clock testClock) {
    L009MentorPeacefulBreakGuard.setClock(testClock);
  }

  public static int resolveBreakAgreeReplyOpcode() {
    String raw = System.getProperty(PROP_BREAK_AGREE_REPLY_OPCODE, "").trim();
    if (raw.isEmpty()) {
      return OP_S2C_BREAK_AGREE_DEFAULT;
    }
    int parsed = parseOpcode(raw);
    if (parsed == OP_S2C_BREAK_AGREE_IG5_COLLISION) {
      if (COLLISION_WARNED.compareAndSet(false, true)) {
        log.warn(
            "[L009] BreakMentorAgreeRequest 回包已切换至 0x3DD6 (15830)，"
                + "与 PartySystem::SetLeader (p12_s2c_catalog.tsv:L580, NewLeader|wstring) 存在 16-bit 哈希碰撞；"
                + "已启用显式 Result|i32 编码保护，请抓包核实客户端解包无误");
      }
      return OP_S2C_BREAK_AGREE_IG5_COLLISION;
    }
    if (parsed == OP_S2C_BREAK_AGREE_DEFAULT) {
      return OP_S2C_BREAK_AGREE_DEFAULT;
    }
    log.warn(
        "[L009] 未识别的 {}={}，回退至默认 0xF2DE",
        PROP_BREAK_AGREE_REPLY_OPCODE,
        raw);
    return OP_S2C_BREAK_AGREE_DEFAULT;
  }

  public static Packet encodeBreakAgreeReply(int resultCode) {
    int replyOpcode = resolveBreakAgreeReplyOpcode();
    if (replyOpcode == OP_S2C_BREAK_AGREE_IG5_COLLISION) {
      // 显式按 Result|i32 编码 4 字节，避免误用 15830 的 PartySystem::SetLeader (NewLeader|wstring) 布局。
      byte[] body = new PacketWriter().u32(resultCode).toByteArray();
      return new Packet(replyOpcode, body);
    }
    return P12BinaryWireCodec.encodeS2c(replyOpcode, Map.of("Result", resultCode));
  }

  public static boolean supports(int opcode) {
    return opcode == OP_C2S_BREAK_MENTOR_AGREE_IG5
        || opcode == OP_C2S_BREAK_MENTOR_AGREE_LEGACY
        || opcode == OP_C2S_BREAK_MENTOR;
  }

  public static boolean handlePacket(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    if (!isEnabled() || dao == null || session == null || packet == null || replySender == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (opcode == OP_C2S_BREAK_MENTOR_AGREE_IG5 || opcode == OP_C2S_BREAK_MENTOR_AGREE_LEGACY) {
      handleBreakAgree(dao, session, packet, replySender);
      return true;
    }
    if (opcode == OP_C2S_BREAK_MENTOR) {
      handleBreakRequest(dao, session, packet, replySender);
      return true;
    }
    return false;
  }

  public static void handleBreakAgree(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    try {
      Packet business = SocialBody.businessPacket(session, packet);
      SocialBody body = new SocialBody(business);
      long bindingId = body.oid();
      boolean agree = body.bit();
      body.done();

      L009MentorPeacefulBreakGuard.BreakAgreeOutcome committed =
          L009MentorPeacefulBreakGuard.executeBreakAgree(dao, null, session, bindingId, agree);
      replySender.accept(encodeBreakAgreeReply(0));
      L009MentorPeacefulBreakGuard.emitPostAgreePushes(committed);
    } catch (BusinessRejectionException rejected) {
      log.debug("[L009] BreakMentorAgreeRequest 拒绝: {}", rejected.getMessage());
      replySender.accept(encodeBreakAgreeReply(1));
    }
  }

  public static void handleBreakRequest(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySender) {
    var schema = P12BinaryWireCodec.route(OP_C2S_BREAK_MENTOR);
    try {
      Packet business = SocialBody.businessPacket(session, packet);
      SocialBody body = new SocialBody(business);
      int requestType = body.number();
      long targetId = body.oid();
      body.done();
      SocialBody.require(
          requestType == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
              || requestType == P12FriendMentorService.BREAK_REQUEST_FORCE,
          "invalid_break_request_type");

      L009MentorPeacefulBreakGuard.BreakRequestOutcome committed =
          L009MentorPeacefulBreakGuard.executeBreakRequest(
              dao, null, session, requestType, targetId);
      Map<String, Object> replyFields = new LinkedHashMap<>();
      replyFields.put("Result", 0);
      replyFields.put("RequestType", committed.requestType());
      replyFields.put("PenaltyExpireTime", committed.penaltyMicros());
      replySender.accept(P12BinaryWireCodec.encodeReply(schema, replyFields));
      L009MentorPeacefulBreakGuard.emitPostRequestPushes(committed);
    } catch (BusinessRejectionException rejected) {
      log.debug("[L009] BreakMentor 拒绝: {}", rejected.getMessage());
      Map<String, Object> errFields = new LinkedHashMap<>();
      errFields.put("Result", 1);
      errFields.put("RequestType", 0);
      errFields.put("PenaltyExpireTime", 0L);
      replySender.accept(P12BinaryWireCodec.encodeReply(schema, errFields));
    }
  }

  private static int parseOpcode(String raw) {
    try {
      if (raw.startsWith("0x") || raw.startsWith("0X")) {
        return Integer.parseInt(raw.substring(2), 16);
      }
      return Integer.parseInt(raw);
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }
}
