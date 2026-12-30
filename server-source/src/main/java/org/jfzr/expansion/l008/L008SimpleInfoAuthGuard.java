// 【模块职责】拦截 0xF20B 团本简略信息查询并执行只读成员与公开招募鉴权。
// 【上游入口与下游输出】L008RaidExpansionModule 派发至此；通过后委派 RaidInstanceService.handlePacket，拒绝时返回空成员错误包。
// 【线程模型与不变量】只读查询走 P12WaveStateDao.runRead；空库不建 raid_* 表，非成员不得读取进行中团本标题或成员列表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改放行条件后同步回归 L008KickOpcodeAndBroadcastTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L008SimpleInfoAuthGuard {
  public static final int OP_REQ_SIMPLE_INFO = RaidInstanceService.OP_REQ_SIMPLE_INFO;
  public static final int S2C_REQ_SIMPLE_INFO = 58073;

  private L008SimpleInfoAuthGuard() {}

  public static Packet handleSimpleInfo(
      P12WaveStateDao dao, Session session, Packet packet, Consumer<Packet> replySink) {
    if (session != null) {
      L008RaidS2cBroadcaster.registerSession(session);
    }
    int characterId = session == null ? 0 : session.characterId();
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    int raidSerial = decodeRequiredSerial(body);
    if (dao == null || raidSerial <= 0 || !isAuthorized(dao, raidSerial, characterId)) {
      Packet denied = encodeDeniedReply();
      emitReply(replySink, denied);
      return denied;
    }
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, session, packet, overrides);
    Packet reply = P12BinaryWireCodec.encodeS2c(S2C_REQ_SIMPLE_INFO, overrides);
    emitReply(replySink, reply);
    return reply;
  }

  public static boolean isAuthorized(P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0) {
      return false;
    }
    return Boolean.TRUE.equals(dao.runRead(conn -> checkAccess(conn, raidSerial, characterId)));
  }

  private static boolean checkAccess(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return false;
    }
    String sql = "SELECT state, is_recruit FROM raid_instance WHERE raid_serial=?";
    String state;
    boolean isRecruit;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        state = rs.getString(1);
        isRecruit = rs.getInt(2) != 0;
      }
    }
    if ("RECRUITING".equals(state) && isRecruit) {
      return true;
    }
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "raid_member")) {
      return false;
    }
    return isMember(conn, raidSerial, characterId);
  }

  private static boolean isMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int decodeRequiredSerial(byte[] body) {
    if (body == null || body.length != 4) {
      return 0;
    }
    int serial = (int) new PacketReader(body).u32();
    return Math.max(0, serial);
  }

  private static Packet encodeDeniedReply() {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 1);
    overrides.put("Serial", 0);
    overrides.put("Title", "");
    overrides.put(
        "Members",
        ContainerPayload.arrayOf(List.of(), RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16));
    overrides.put("MemberCount", 0);
    return P12BinaryWireCodec.encodeS2c(S2C_REQ_SIMPLE_INFO, overrides);
  }

  private static void emitReply(Consumer<Packet> replySink, Packet reply) {
    if (replySink != null && reply != null) {
      replySink.accept(reply);
    }
  }
}
