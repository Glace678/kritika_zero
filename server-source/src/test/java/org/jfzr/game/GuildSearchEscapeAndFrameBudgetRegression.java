// 【模块职责】对抗回归公会搜索 LIKE 通配符转义、搜索词上限、转义后长度封顶与 24556 帧字节预算。
// 【上游入口与下游输出】使用独立临时 SQLite 与 EmbeddedChannel 驱动 GuildDao、GuildHandler 与 FrameCodec；验证查询结果与 24556 出站帧。
// 【线程模型与不变量】主线程顺序驱动虚拟会话并排空出站帧；不触碰真实存档或线上配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会搜索上限、转义策略或 24556 帧预算时同步复跑本回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSearchEscapeAndFrameBudgetRegression {
  private static final String HTML_PAYLOAD = "<script>alert(1)</script><font color='#f00'>";
  private static final String HTML_ESCAPED =
      "&lt;script&gt;alert(1)&lt;/script&gt;&lt;font color='#f00'&gt;";

  private GuildSearchEscapeAndFrameBudgetRegression() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static Session onlineSession(GameContext ctx, String id, int charId) {
    var session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.characterId(charId);
    ctx.sessions().add(session);
    return session;
  }

  private static List<byte[]> drainRawFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    var frames = new ArrayList<byte[]>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      var buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        frames.add(frame);
      } finally {
        buf.release();
      }
    }
    return frames;
  }

  private static void sendGuildSearch(GuildHandler handler, Session session, String searchWord) {
    byte[] encoded = GuildCodec.encode(65315, GuildSync.m(
        "SearchWord", searchWord,
        "SearchType", 0L,
        "AlignType", 0L,
        "MinimumLevel", 0L,
        "MaximumLevel", 0L));
    boolean handled = handler.handle(session, 65315, Arrays.copyOf(encoded, encoded.length + 3));
    require(handled, "guild search opcode 65315 not handled");
  }

  private static byte[] firstFrameForOpcode(List<byte[]> frames, int opcode) {
    for (byte[] frame : frames) {
      int frameOpcode = (frame[4] & 0xFF) | ((frame[5] & 0xFF) << 8);
      if (frameOpcode == opcode) {
        return frame;
      }
    }
    throw new AssertionError("missing frame opcode " + opcode);
  }

  private static void seedBaseFixture(Path dir, Database db) throws Exception {
    var formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n"
            + "function CalculatePlayerStatus(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n");
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,"
            + "master_character_id,level,capacity,novice,hidden,notice_title,notice_content,"
            + "notice_writer,notice_time)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,"
            + "grade TEXT,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
            + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER,character_id INTEGER,"
            + "memo TEXT,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER,character_id INTEGER,"
            + "inviter_id INTEGER,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
            + "state TEXT,updated_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
            + "Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,"
            + "player_serial INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,"
            + "equip_id INTEGER,instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
            + "character_id INTEGER,equipped INTEGER,item_row_id INTEGER,item_serial INTEGER,"
            + "item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,"
            + "enhance_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,"
            + "item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,"
            + "panel_attack_power INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,"
            + "EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
            + "StatusType TEXT,Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,"
            + "required_rating REAL)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,"
            + "vip_step TEXT,step_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,"
            + "sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,"
            + "vip_point INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
            + "status_key TEXT,value INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY,fatigue INTEGER,"
            + "sp INTEGER,skill TEXT)",
        "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT INTO stage_combat_power_critical_requirement VALUES(99,100.0)",
        "INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),"
            + "('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),"
            + "('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),"
            + "('critical_Min','0'),('critical_Max','1')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'sec12-guild','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(10,1,0,'MasterAlpha',1,99,0,500000),"
            + "(11,1,1,'MasterWild',1,99,0,500000),"
            + "(12,1,2,'MasterSlash',1,99,0,500000),"
            + "(13,1,3,'FounderOne',1,99,0,500000),"
            + "(14,1,4,'FounderTwo',1,99,0,500000),"
            + "(15,1,5,'Searcher',1,99,0,500000)",
        "INSERT INTO guild_rule VALUES"
            + "('novice_leave_level','20','test'),"
            + "('novice_join_level','1','test'),"
            + "('MaxGuildIdLength','16','test'),"
            + "('MaxPromotion','80','test'),"
            + "('MaxNoticeTitle','60','test'),"
            + "('MaxNoticeContent','200','test'),"
            + "('GuildCreatableLevel','10','test'),"
            + "('CostToCreateGuild','1000','test'),"
            + "('DefaultMaxGuildMember','20','test'),"
            + "('MaxApplicantCount','10','test')")) {
      execSql(db, sql);
    }
  }

  private static ServerConfig testConfig(Path dir, String dbName) {
    return new ServerConfig("127.0.0.1", 39148, 39146, 39145,
        dir.resolve(dbName).toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "OK", "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15,
        false, "", SoloBalance.VANILLA);
  }

  private static void verifyCase1WildcardLiteralAndKeyLength(Database db, GuildDao dao)
      throws Exception {
    execSql(db, "INSERT INTO game_guild VALUES"
        + "(101,'AlphaGuild','NormalPromo',10,1,20,0,0,'','','',0),"
        + "(102,'100%_Guild','WildPromo',11,1,20,0,0,'','','',0),"
        + "(103,'Back\\Slash','SlashPromo',12,1,20,0,0,'','','',0)");
    execSql(db, "INSERT INTO guild_member VALUES"
        + "(10,101,'MASTER','','',0,0,0),"
        + "(11,102,'MASTER','','',0,0,0),"
        + "(12,103,'MASTER','','',0,0,0)");

    var pctMatches = dao.search("%", 0, 0, 0, 0);
    require(pctMatches.size() == 1 && "100%_Guild".equals(pctMatches.getFirst().id()),
        "'%' search must match only literal 100%_Guild, got " + pctMatches.size());

    var underscoreMatches = dao.search("_", 0, 0, 0, 0);
    require(underscoreMatches.size() == 1 && "100%_Guild".equals(underscoreMatches.getFirst().id()),
        "'_' search must match only literal 100%_Guild, got " + underscoreMatches.size());

    var slashMatches = dao.search("\\", 0, 0, 0, 0);
    require(slashMatches.size() == 1 && "Back\\Slash".equals(slashMatches.getFirst().id()),
        "'\\' search must match only literal Back\\Slash, got " + slashMatches.size());

    var oversizedKeyMatches = dao.search("a".repeat(65), 0, 0, 0, 0);
    require(oversizedKeyMatches.isEmpty(),
        "oversized searchKey (>64 chars) must return empty list");

    System.out.println("PASS Case 1: LIKE wildcard literal matching and searchKey length cap");
  }

  private static void verifyCase2PostEscapeLengthBoundary(GuildDao dao) {
    String eightyAmps = "&".repeat(80);
    var createOverflow = dao.create(13, "AmpOverflow", eightyAmps);
    require(createOverflow.result() == 11 && !createOverflow.changed(),
        "80 '&' promotion create must be rejected with code 11, got " + createOverflow.result());

    var editOverflow = dao.edit(10, "AlphaGuild", "", "promotion", eightyAmps, "");
    require(editOverflow.result() == 3 && !editOverflow.changed(),
        "80 '&' promotion edit must be rejected with code 3, got " + editOverflow.result());

    // 16 '&' expands to 80 chars == MaxPromotion(80), must succeed.
    var exactBoundary = dao.create(13, "ExactAmp80", "&".repeat(16));
    require(exactBoundary.result() == 0 && exactBoundary.changed()
        && "&amp;".repeat(16).equals(exactBoundary.guild().promotion()),
        "16 '&' (80 escaped chars) must succeed");

    // 16 '&' + 'a' expands to 81 chars > MaxPromotion(80), must fail.
    var overByOne = dao.edit(10, "AlphaGuild", "", "promotion", "&".repeat(16) + "a", "");
    require(overByOne.result() == 3 && !overByOne.changed(),
        "81 escaped chars must be rejected with code 3");

    // Valid HTML-tagged text whose escaped length is 62 <= 80 must succeed.
    var htmlPromoCreate = dao.create(14, "HtmlValid", HTML_PAYLOAD);
    require(htmlPromoCreate.result() == 0 && HTML_ESCAPED.equals(htmlPromoCreate.guild().promotion()),
        "62-char escaped HTML promotion create must succeed");
    var htmlPromoEdit = dao.edit(10, "AlphaGuild", "", "promotion", HTML_PAYLOAD, "");
    require(htmlPromoEdit.result() == 0 && HTML_ESCAPED.equals(htmlPromoEdit.guild().promotion()),
        "62-char escaped HTML promotion edit must succeed");

    // MaxNoticeTitle=60 must reject 62-char escaped HTML payload.
    var noticeTitleOverflow = dao.edit(10, "AlphaGuild", "", "notice", HTML_PAYLOAD, "ok");
    require(noticeTitleOverflow.result() == 3 && !noticeTitleOverflow.changed(),
        "62-char escaped notice title must be rejected when MaxNoticeTitle=60");

    System.out.println("PASS Case 2: post-escape length boundary enforcement");
  }

  private static void verifyCase3FrameBudgetAndLimit(
      Path dir, int guildCount, int promotionLen, int expectedMaxCount, String label)
      throws Exception {
    Path subDir = dir.resolve(label);
    var cfg = testConfig(subDir, label + ".db");
    try (var db = new Database(cfg.databasePath())) {
      seedBaseFixture(subDir, db);
      String legacyPromo = "X".repeat(promotionLen);
      try (var conn = db.open();
          var insertGuild = conn.prepareStatement(
              "INSERT INTO game_guild VALUES(?,?,?,10,1,20,0,0,'','','',0)")) {
        for (int i = 1; i <= guildCount; i++) {
          insertGuild.setLong(1, 1000L + i);
          insertGuild.setString(2, String.format("Legacy%03d", i));
          insertGuild.setString(3, legacyPromo);
          insertGuild.addBatch();
        }
        insertGuild.executeBatch();
      }
      try (var ctx = new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(subDir.toString()))) {
        var handler = new GuildHandler(ctx);
        Session searcher = onlineSession(ctx, "searcher-" + label, 15);
        sendGuildSearch(handler, searcher, "");
        byte[] frame = firstFrameForOpcode(drainRawFrames(searcher), 24556);
        require(frame.length <= 65535,
            label + ": outbound 24556 frame exceeds 65535 bytes: " + frame.length);

        byte[] body = Arrays.copyOfRange(frame, 6, frame.length);
        byte[] tail = new byte[2 + body.length];
        tail[0] = (byte) (24556 & 0xFF);
        tail[1] = (byte) ((24556 >>> 8) & 0xFF);
        System.arraycopy(body, 0, tail, 2, body.length);
        byte[] reassembled = FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 24556, tail);
        require(reassembled.length <= 65535,
            label + ": FrameCodec.assemble length exceeds 65535: " + reassembled.length);

        var decoded = GuildCodec.decode(24556, body).values();
        require(((Number) decoded.get("Result")).longValue() == 0L,
            label + ": 24556 Result must be 0");
        @SuppressWarnings("unchecked")
        var guildList = (List<Map<String, Object>>) decoded.get("GuildList");
        require(!guildList.isEmpty() && guildList.size() <= expectedMaxCount,
            label + ": expected 1.." + expectedMaxCount + " guilds, got " + guildList.size());
        System.out.println("PASS Case 3 (" + label + "): returned " + guildList.size()
            + " guilds, total frame=" + reassembled.length + " bytes (<= 65535)");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-search-escape-frame-budget-");
    var cfg = testConfig(dir, "main.db");
    try (var db = new Database(cfg.databasePath())) {
      seedBaseFixture(dir, db);
      var dao = new GuildDao(db);
      verifyCase1WildcardLiteralAndKeyLength(db, dao);
      verifyCase2PostEscapeLengthBoundary(dao);
    }
    // 80 legacy guilds with 400-char promotions: bounded by SQL LIMIT=50 & frame <= 65535.
    verifyCase3FrameBudgetAndLimit(dir, 80, 400, 50, "legacy-80x400");
    // 40 legacy guilds with 2000-char promotions (~4074 B/entry): actively truncated by 58KB budget.
    verifyCase3FrameBudgetAndLimit(dir, 40, 2000, 20, "legacy-40x2000");
    System.out.println("PASS: GuildSearchEscapeAndFrameBudgetRegression");
  }
}
