// 【模块职责】验证 GuildExpeditionService 双模载荷归一化与 5 处解析器在 10 条高阶公会路由下的线级兼容性。
// 【上游入口与下游输出】经 P12WaveRouter 与 GuildExpeditionService 注入真实 3B CRC 尾、无尾与畸形报文并校验回包及 SQLite 状态。
// 【线程模型与不变量】每次运行使用独立临时库与本地 Netty LocalChannel，结束时关闭批处理引擎并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会双模归一化或 5 处解析器后运行本测试及既有 3 组公会回归。
package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildDualModePayloadNormalizationRegression {
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int checks = 0;

  private GuildDualModePayloadNormalizationRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-dual-mode-norm-");
    try {
      verifySkillAndRenameRoutes(dir.resolve("skill-rename.db"));
      verifyDiaAndAuthorityRoutes(dir.resolve("dia-auth.db"));
      verifySiegeRoutes(dir.resolve("siege.db"));
      if (Boolean.getBoolean("jfzr.test.legacyUplinks")) {
        verifySyntheticTrailerMode(dir.resolve("synthetic.db"));
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS GuildDualModePayloadNormalizationRegression (" + checks + " checks)");
  }

  private static void verifySkillAndRenameRoutes(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      Session master = session(101, "MasterAcct", null);
      try {
        // 0x3C2D: 真实 3B 尾（1 参 + 2 参）、无尾与篡改/截断负例
        dispatchP12(db, master, 0x3C2D, withCrcTrailer(0x3C2D, wstr("GUILD_ATK_01"), 1));
        check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
            "0x3C2D 3B CRC 1-arg learned Lv1");
        dispatchP12(db, master, 0x3C2D, withCrcTrailer(0x3C2D, wstr("AlphaGuild", "GUILD_ATK_01"), 2));
        check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
            "0x3C2D 3B CRC 2-arg learned Lv2");
        dispatchP12(db, master, 0x3C2D, withBadTrailer(0x3C2D, wstr("AlphaGuild", "GUILD_DEF_01")));
        check(queryInt(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_DEF_01'") == 0,
            "0x3C2D tampered 3B trailer on 2-arg rejected");
        dispatchP12(db, master, 0x3C2D, truncate(wstr("GUILD_DEF_01"), 2));
        check(queryInt(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_DEF_01'") == 0,
            "0x3C2D truncated wide arg rejected");

        // 0x3D31: 真实 3B 尾、无尾与篡改尾负例
        Packet ext3b = dispatchP12(db, master, 0x3D31, withCrcTrailer(0x3D31, wstr("GUILD_ATK_01"), 3));
        check(Long.valueOf(0L).equals(decodeReply(0x3D31, ext3b).get("Result")), "0x3D31 3B CRC succeeds");
        Packet extRaw = dispatchP12(db, master, 0x3D31, wstr("GUILD_ATK_01"));
        check(Long.valueOf(0L).equals(decodeReply(0x3D31, extRaw).get("Result")), "0x3D31 trailerless succeeds");
        Packet extBad = dispatchP12(db, master, 0x3D31, withBadTrailer(0x3D31, wstr("GUILD_ATK_01")));
        check(Long.valueOf(1L).equals(decodeReply(0x3D31, extBad).get("Result")), "0x3D31 tampered 3B rejected");

        // 0x5CBC: 真实 3B 尾与篡改尾负例
        exec(db, "UPDATE guild_skill_state SET expiration_time_ms=" + (System.currentTimeMillis() - 60_000L));
        dispatchP12(db, master, 0x5CBC, withBadTrailer(0x5CBC, wstr("GUILD_ATK_01")));
        check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
            "0x5CBC tampered 3B does not mutate buff_active");
        dispatchP12(db, master, 0x5CBC, withCrcTrailer(0x5CBC, wstr("GUILD_ATK_01"), 4));
        check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
            "0x5CBC 3B CRC clears expired buff");

        // 0x78E9: 0 字节业务载荷 + 真实 3B 尾、无尾与篡改 3B 尾
        Packet resetBad = dispatchP12(db, master, 0x78E9, withBadTrailer(0x78E9, new byte[0]));
        check(Long.valueOf(1L).equals(decodeReply(0x78E9, resetBad).get("Result")), "0x78E9 tampered 3B rejected");
        Packet reset3b = dispatchP12(db, master, 0x78E9, withCrcTrailer(0x78E9, new byte[0], 5));
        check(Long.valueOf(0L).equals(decodeReply(0x78E9, reset3b).get("Result")), "0x78E9 3B CRC succeeds");
        check(queryInt(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10 AND level>0") == 0,
            "0x78E9 cleared active skills");
        Packet resetRaw = dispatchP12(db, master, 0x78E9, new byte[0]);
        check(Long.valueOf(0L).equals(decodeReply(0x78E9, resetRaw).get("Result")), "0x78E9 trailerless succeeds");

        // 0xD288: 真实 3B 尾、篡改尾、无尾
        Packet renBad = dispatchP12(db, master, 0xD288, withBadTrailer(0xD288, wstr("BadRename")));
        check(Long.valueOf(1L).equals(decodeReply(0xD288, renBad).get("Result")), "0xD288 tampered 3B rejected");
        Packet ren3b = dispatchP12(db, master, 0xD288, withCrcTrailer(0xD288, wstr("Alpha3B"), 6));
        Map<String, Object> ren3bDec = decodeReply(0xD288, ren3b);
        check(Long.valueOf(0L).equals(ren3bDec.get("Result")) && "Alpha3B".equals(ren3bDec.get("GuildId")),
            "0xD288 3B CRC renames guild");
        exec(db, "UPDATE guild_rename_cooldown SET block_expiration_ms=1 WHERE guild_id=10");
        Packet renRaw = dispatchP12(db, master, 0xD288, wstr("AlphaRaw"));
        Map<String, Object> renRawDec = decodeReply(0xD288, renRaw);
        check(Long.valueOf(0L).equals(renRawDec.get("Result")) && "AlphaRaw".equals(renRawDec.get("GuildId")),
            "0xD288 trailerless renames guild");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyDiaAndAuthorityRoutes(Path dbPath) throws Exception {
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var channel = new LocalChannel();
    loop.register(channel).syncUninterruptibly();
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      GuildExpeditionService.depositGuildTreasuryDia(dao, 10, 500L);
      Session onlineMaster = session(101, "MasterAcct", channel);
      try {
        verifyDistributeDiaCases(db, dao, onlineMaster);
        verifyUpdateAuthorityCases(db, dao, onlineMaster);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void verifyDistributeDiaCases(Database db, P12WaveStateDao dao, Session master) throws Exception {
    int op = GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA;
    byte[] withKey = GuildExpeditionService.encodeDistributeDiaRequest(103, 100L, "dist-3b-key");
    Packet rep3b = dispatchP12(db, master, op, withCrcTrailer(op, withKey, 7));
    check("OK".equals(decodeReply(op, rep3b).get("Result")), "0xDABA 3B CRC with key succeeds");

    byte[] autoKey = new PacketWriter().u32(103L).u64(50L).toByteArray();
    Packet repAuto3b = dispatchP12(db, master, op, withCrcTrailer(op, autoKey, 8));
    check("OK".equals(decodeReply(op, repAuto3b).get("Result")), "0xDABA 3B CRC without key succeeds");

    byte[] rawBody = GuildExpeditionService.encodeDistributeDiaRequest(103, 25L, "dist-raw-key");
    Packet repRaw = dispatchP12(db, master, op, rawBody);
    check("OK".equals(decodeReply(op, repRaw).get("Result")), "0xDABA trailerless succeeds");

    Packet repBad = dispatchP12(db, master, op, withBadTrailer(op, autoKey));
    check("INVALID_PAYLOAD".equals(decodeReply(op, repBad).get("Result")), "0xDABA tampered 3B rejected");
    Packet repTrunc = dispatchP12(db, master, op, truncate(withKey, 4));
    check("INVALID_PAYLOAD".equals(decodeReply(op, repTrunc).get("Result")), "0xDABA truncated rejected");
    byte[] loneSurrogateKey = new PacketWriter().u32(103L).u64(10L)
        .bytes(new byte[] {0x02, 0x00, 0x00, (byte) 0xD8, 0x00, 0x00}).toByteArray();
    Packet repSurr = dispatchP12(db, master, op, loneSurrogateKey);
    check("INVALID_PAYLOAD".equals(decodeReply(op, repSurr).get("Result")),
        "0xDABA lone UTF-16LE surrogate requestKey rejected");
    byte[] embeddedNulKey = new PacketWriter().u32(103L).u64(10L)
        .bytes(new byte[] {0x04, 0x00, 0x41, 0x00, 0x00, 0x00, 0x42, 0x00, 0x00, 0x00}).toByteArray();
    Packet repNul = dispatchP12(db, master, op, embeddedNulKey);
    check("INVALID_PAYLOAD".equals(decodeReply(op, repNul).get("Result")),
        "0xDABA embedded NUL requestKey rejected");
    check(GuildExpeditionService.readGuildTreasuryDia(db, 10) == 325L, "0xDABA treasury conserved at 325");
  }

  private static void verifyUpdateAuthorityCases(Database db, P12WaveStateDao dao, Session master) throws Exception {
    int op = GuildExpeditionService.OP_GUILD_UPDATE_AUTH;
    Map<Integer, Integer> matrix = new LinkedHashMap<>();
    matrix.put(GuildExpeditionService.AUTH_KEY_KICK, GuildExpeditionService.AUTH_MASK_MASTER);
    matrix.put(GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA,
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER);
    byte[] authBody = GuildExpeditionService.encodeUpdateAuthorityRequest(matrix);

    // 负例：篡改尾、截断载荷、带合法 3B 尾的空业务载荷 -> 显式返回错误回包且不静默抑制、零写库
    verifyAuthorityMalformedNotSuppressed(db, dao, master, withBadTrailer(op, authBody), "tampered 3B");
    verifyAuthorityMalformedNotSuppressed(db, dao, master, truncate(authBody, 3), "truncated");
    verifyAuthorityMalformedNotSuppressed(db, dao, master, withCrcTrailer(op, new byte[0], 9), "3B empty");
    check(queryInt(db, "SELECT count(*) FROM guild_management_authority") == 0,
        "0xCA1A malformed payloads write 0 rows");

    // 正例：真实 3B 尾经在线 LocalChannel 正确回包 0x976E 并落库
    Packet ok3b = dispatchP12(db, master, op, withCrcTrailer(op, authBody, 10));
    check(ok3b != null && ok3b.opcode() == 0x976E, "0xCA1A 3B CRC emits 0x976E");
    check(P12BinaryWireCodec.decodeFixedMapS2c(0x976E, ok3b.body(), 4, 4).size() == 2,
        "0xCA1A 3B CRC persisted 2 authority entries");

    // 正例：无尾载荷兼容
    matrix.put(GuildExpeditionService.AUTH_KEY_NOTICE, GuildExpeditionService.AUTH_MASK_MASTER);
    Packet okRaw = dispatchP12(db, master, op, GuildExpeditionService.encodeUpdateAuthorityRequest(matrix));
    check(okRaw != null && P12BinaryWireCodec.decodeFixedMapS2c(0x976E, okRaw.body(), 4, 4).size() == 3,
        "0xCA1A trailerless persisted 3 authority entries");
  }

  private static void verifyAuthorityMalformedNotSuppressed(
      Database db, P12WaveStateDao dao, Session master, byte[] body, String label) {
    int op = GuildExpeditionService.OP_GUILD_UPDATE_AUTH;
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 101, master, new Packet(op, body), ov);
    check(Integer.valueOf(1).equals(ov.get("Result")), "0xCA1A " + label + " sets Result=1");
    check(!Boolean.TRUE.equals(ov.get("zenith.suppressUnresolvedReply")),
        "0xCA1A " + label + " must not suppress reply");
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, master, new Packet(op, body), replies::add),
        "0xCA1A " + label + " dispatched");
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1 && replies.get(0).opcode() == 0x976E,
        "0xCA1A " + label + " online channel emits explicit 0x976E reply");
  }

  private static void verifySiegeRoutes(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      GuildExpeditionService.occupySiegeZone(dao, 10, 101, true);
      GuildExpeditionService.occupySiegeZone(dao, 10, 102, true);
      GuildExpeditionService.occupySiegeZone(dao, 10, 103, true);
      GuildExpeditionService.recordSiegeAttendance(dao, 10, 103, 101);
      GuildExpeditionService.recordSiegeAttendance(dao, 10, 103, 102);
      GuildExpeditionService.recordSiegeAttendance(dao, 10, 103, 103);
      Session master = session(101, "MasterAcct", null);
      Session member = session(103, "NormalAcct", null);
      try {
        verifySiegeZoneRoutes(db, master, member);
        verifySiegeBanSkillsRoute(db, dao, master);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifySiegeZoneRoutes(Database db, Session master, Session member) throws Exception {
    int opReward = GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD;
    int opWithdraw = GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE;

    // 0x021F 负例：篡改尾宽串与截断宽串不得把前缀长度误作区 ID，必须返回 Result=1 且零领奖写入
    Packet rewBadWstr = dispatchP12(db, member, opReward, withBadTrailer(opReward, wstr("Zone_101")));
    check(Long.valueOf(1L).equals(decodeReply(opReward, rewBadWstr).get("Result")),
        "0x021F tampered 3B wide zone rejected");
    Packet rewTruncWstr = dispatchP12(db, member, opReward, truncate(wstr("Zone_101"), 2));
    check(Long.valueOf(1L).equals(decodeReply(opReward, rewTruncWstr).get("Result")),
        "0x021F truncated wide zone rejected");
    Packet rewBadU32 = dispatchP12(db, member, opReward, withBadTrailer(opReward, encodeU32(101)));
    check(Long.valueOf(1L).equals(decodeReply(opReward, rewBadU32).get("Result")),
        "0x021F tampered 3B u32 zone rejected");
    check(queryInt(db, "SELECT count(*) FROM guild_siege_reward_claim") == 0, "0x021F malformed writes 0 claims");

    // 0x021F 正例：3B 尾宽串、3B 尾 u32、无尾 u32
    Packet rew3bWstr = dispatchP12(db, member, opReward, withCrcTrailer(opReward, wstr("Zone_101"), 11));
    check(Long.valueOf(0L).equals(decodeReply(opReward, rew3bWstr).get("Result")), "0x021F 3B wide zone succeeds");
    Packet rew3bU32 = dispatchP12(db, member, opReward, withCrcTrailer(opReward, encodeU32(102), 12));
    check(Long.valueOf(0L).equals(decodeReply(opReward, rew3bU32).get("Result")), "0x021F 3B u32 zone succeeds");
    Packet rewRaw = dispatchP12(db, member, opReward, encodeU32(103));
    check(Long.valueOf(0L).equals(decodeReply(opReward, rewRaw).get("Result")), "0x021F trailerless succeeds");

    // 0x47C9 负例与正例
    Packet wdBadWstr = dispatchP12(db, master, opWithdraw, withBadTrailer(opWithdraw, wstr("Zone_101")));
    check("INVALID_PAYLOAD".equals(decodeReply(opWithdraw, wdBadWstr).get("Result")),
        "0x47C9 tampered 3B wide zone rejected");
    Packet wdTrunc = dispatchP12(db, master, opWithdraw, truncate(wstr("Zone_101"), 3));
    check("INVALID_PAYLOAD".equals(decodeReply(opWithdraw, wdTrunc).get("Result")),
        "0x47C9 truncated wide zone rejected");
    check(queryInt(db, "SELECT count(*) FROM guild_siege_zone WHERE state='WITHDRAWN'") == 0,
        "0x47C9 malformed does not withdraw any zone");

    Packet wd3bWstr = dispatchP12(db, master, opWithdraw, withCrcTrailer(opWithdraw, wstr("Zone_101"), 13));
    check("OK".equals(decodeReply(opWithdraw, wd3bWstr).get("Result")), "0x47C9 3B wide zone succeeds");
    Packet wd3bU32 = dispatchP12(db, master, opWithdraw, withCrcTrailer(opWithdraw, encodeU32(102), 14));
    check("OK".equals(decodeReply(opWithdraw, wd3bU32).get("Result")), "0x47C9 3B u32 zone succeeds");
    Packet wdRaw = dispatchP12(db, master, opWithdraw, encodeU32(103));
    check("OK".equals(decodeReply(opWithdraw, wdRaw).get("Result")), "0x47C9 trailerless succeeds");
    check(queryInt(db, "SELECT count(*) FROM guild_siege_zone WHERE state='WITHDRAWN'") == 3,
        "0x47C9 withdrew zones 101/102/103 cleanly");
  }

  private static void verifySiegeBanSkillsRoute(Database db, P12WaveStateDao dao, Session master) throws Exception {
    int op = GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS;
    byte[] prefixed = new PacketWriter().u32(2).u32(3002).u32(1005).toByteArray();
    byte[] truncPrefixed = new PacketWriter().u32(3).u32(6001).u32(6002).toByteArray();
    byte[] arrayContainer = new PacketWriter()
        .u16(1).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(2).u32(2002).u32(2001).toByteArray();

    // 负例：篡改尾前缀数组与截断前缀数组不得将数组长度写入禁技表
    Map<String, Object> badOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 101, master, new Packet(op, withBadTrailer(op, prefixed)), badOv);
    check(Integer.valueOf(1).equals(badOv.get("Result")), "0xE0A1 tampered 3B rejected with Result=1");
    Map<String, Object> truncOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, 101, master, new Packet(op, truncPrefixed), truncOv);
    check(Integer.valueOf(1).equals(truncOv.get("Result")), "0xE0A1 truncated count-prefixed rejected");
    check(queryInt(db, "SELECT count(*) FROM guild_siege_ban_skill") == 0,
        "0xE0A1 malformed payloads write 0 rows");

    // 正例：3B 尾前缀数组、3B 尾容器数组、无尾原始列表
    dispatchP12(db, master, op, withCrcTrailer(op, prefixed, 15));
    check("1005,3002".equals(queryString(db, "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=10")),
        "0xE0A1 3B CRC count-prefixed writes 1005,3002 without count prefix");
    dispatchP12(db, master, op, withCrcTrailer(op, arrayContainer, 16));
    check("2001,2002".equals(queryString(db, "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=10")),
        "0xE0A1 3B CRC container array writes 2001,2002");
    dispatchP12(db, master, op, new PacketWriter().u32(4002).u32(4001).toByteArray());
    check("4001,4002".equals(queryString(db, "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=10")),
        "0xE0A1 trailerless raw list writes 4001,4002");
  }

  private static void verifySyntheticTrailerMode(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      Session master = session(101, "MasterAcct", null);
      try {
        byte[] raw = wstr("GUILD_ATK_01");
        byte[] synthetic = Arrays.copyOf(raw, raw.length + 3);
        synthetic[raw.length] = 0x01;
        synthetic[raw.length + 1] = (byte) 0xAA;
        synthetic[raw.length + 2] = 0x55;
        dispatchP12(db, master, 0x3C2D, synthetic);
        check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
            "synthetic 0xAA55 trailer strips cleanly under legacyUplinks mode");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO guild_rule VALUES('MaxGuildIdLength','16','test')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, "
          + "level INTEGER NOT NULL DEFAULT 70, dia INTEGER NOT NULL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,level,dia) VALUES"
          + "(101,'MasterChar',70,100),(102,'ManagerChar',70,100),(103,'NormalChar',70,100)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 5, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(10,'AlphaGuild',101,5,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) "
          + "VALUES(101,10,'MASTER'),(102,10,'MANAGER'),(103,10,'NORMAL')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,2,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_DEF_01',2,1,2,1)");
    }
  }

  private static byte[] withCrcTrailer(int opcode, byte[] payload, int seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static byte[] withBadTrailer(int opcode, byte[] payload) {
    byte[] valid = withCrcTrailer(opcode, payload, 1);
    valid[valid.length - 1] ^= (byte) 0xFF;
    return valid;
  }

  private static byte[] truncate(byte[] data, int dropBytes) {
    return Arrays.copyOf(data, Math.max(1, data.length - dropBytes));
  }

  private static int crcStep(int value, int input) {
    return (value << 8 & 65535) ^ CRC16_TABLE[(value >>> 8) ^ (input & 255)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 65535;
      }
      table[i] = value;
    }
    return table;
  }

  private static Session session(int charId, String account, LocalChannel channel) {
    Session s = new Session("dual-mode-" + charId, channel, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static byte[] wstr(String... values) {
    PacketWriter w = new PacketWriter();
    for (String v : values) {
      w.bytes(RoleListBuilder.wstr(v));
    }
    return w.toByteArray();
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  private static Packet dispatchP12(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "P12WaveRouter handled 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies.isEmpty() ? null : replies.get(0);
  }

  private static Map<String, Object> decodeReply(int c2sOpcode, Packet reply) {
    check(reply != null, "reply must not be null for 0x" + Integer.toHexString(c2sOpcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(c2sOpcode), reply.body());
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError("GuildDualModePayloadNormalizationRegression failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
