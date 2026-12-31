// 【模块职责】独立 SQLite 回归普通公会创建后成员管理、移交、编辑及新手会状态。
// 【上下游】同一现有 ZenithGuildStageRegression 入口按模式调用；所有合成角色与表本地独立。
// 【不变量】正常业务和拒绝码、一次事务的成员与附属标记不得在写失败后部分提交。
// 【复核】使用真实 GuildDao 与明确故障，核对原归属、正常重试和另一公会保持不变。
package org.jfzr.game;

final class GuildGovernanceRegression {
  private GuildGovernanceRegression() {}

  static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  static void seedGovernance(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String sql : java.util.List.of(
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
              + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
          "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,title,"
              + "memo,joined_at,contribution,coin)",
          "CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER)",
          "CREATE TABLE guild_invitation(guild_id INTEGER,character_id INTEGER,inviter_id INTEGER,"
              + "created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name,level,class_id,delete_at TEXT)",
          "CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT)",
          "CREATE TABLE character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
          "CREATE TABLE character_novice_guild(character_id INTEGER PRIMARY KEY,state,updated_at)",
          "CREATE TABLE guild_rule(key,value)",
          "INSERT INTO game_guild VALUES(1,'Practice','',10,1,8,0,0,'','','',0),"
              + "(2,'Other','',20,1,8,0,0,'','','',0)",
          "INSERT INTO guild_member VALUES(10,1,'MASTER','','',0,0,0),(11,1,'NORMAL','','',0,0,0),"
              + "(20,2,'MASTER','','',0,0,0),(40,1,'NORMAL','','',0,0,0)",
          "INSERT INTO guild_application VALUES(1,12),(2,22)",
          "INSERT INTO guild_invitation VALUES(1,13,10,0),(2,23,20,0)",
          "INSERT INTO game_character(id,name,level,class_id) VALUES(10,'Owner',99,1),(11,'Member',99,1),(20,'Other',99,1)",
          "INSERT INTO guild_rule VALUES('novice_leave_level','20'),('novice_join_level','1'),"
              + "('MaxNoticeTitle','20'),('MaxNoticeContent','80'),('MaxPromotion','32')")) {
        statement.execute(sql);
      }
    }
  }

  static void commandSql(org.jfzr.data.Database db, String sql) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  static int guildCount(org.jfzr.data.Database db, String table, int guild) throws Exception {
    String column = table.equals("game_guild") ? "id" : "guild_id";
    try (var connection = db.open(); var query = connection.prepareStatement(
        "SELECT count(*) FROM " + table + " WHERE " + column + "=?")) {
      query.setInt(1, guild);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing count");
        return rows.getInt(1);
      }
    }
  }

  private static void verifyGuildDynamic(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store) throws Exception {
    require(store.dynamic(10).equals(java.util.Map.of(
        "OidGuild", 1L, "GradeInGuild", "MASTER", "NoviceGuildJoin", "LEAVED")), "master view");
    require(store.dynamic(11).equals(java.util.Map.of(
        "OidGuild", 1L, "GradeInGuild", "NORMAL", "NoviceGuildJoin", "LEAVED")), "member view");
    require(store.dynamic(40).equals(java.util.Map.of(
        "OidGuild", 0L, "GradeInGuild", "UNKNOWN", "NoviceGuildJoin", "NONE")), "pruned orphan view");
    assertMemberCount(db, 2);
    require(store.dynamic(99).equals(java.util.Map.of(
        "OidGuild", 0L, "GradeInGuild", "UNKNOWN", "NoviceGuildJoin", "NONE")), "empty view");
    System.out.println("PASS ordinary guild dynamic master, member, orphan and empty");
  }

  private static void assertMemberCount(org.jfzr.data.Database db, int expected) throws Exception {
    require(guildCount(db, "guild_member", 1) == expected, "ordinary membership count changed");
    require(guildCount(db, "guild_member", 2) == 1, "another guild changed");
  }

  private static void memberWrite(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    String trigger = mode.equals("leave-ignore")
        ? "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_member WHEN old.character_id=11"
            + " BEGIN SELECT RAISE(IGNORE); END"
        : "CREATE TRIGGER fixture_write AFTER DELETE ON guild_member WHEN old.character_id=11"
            + " BEGIN INSERT INTO guild_member VALUES(old.character_id,old.guild_id,old.grade,"
            + "old.title,old.memo,old.joined_at,old.contribution,old.coin); END";
    commandSql(db, trigger);
    requireFailure(() -> store.leave(11, "Practice"));
    assertMemberCount(db, 3);
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.leave(11, "Practice").changed(), "normal leave retry");
    assertMemberCount(db, 1); // The successful transaction also prunes the unrelated orphan.
    require(store.current(11) == null && store.current(40) == null, "left and orphan both absent");
    System.out.println("PASS guild membership actual receipt " + mode);
  }

  private static void requireFailure(Runnable operation) {
    try {
      operation.run();
      throw new AssertionError("unwritten ordinary guild change reported success");
    } catch (IllegalStateException failure) {
      require(failure.getCause() instanceof java.sql.SQLException, "missing SQLite failure");
    }
  }

  private static void verifyDissolvedCounts(org.jfzr.data.Database db, boolean dissolved)
      throws Exception {
    for (String table : java.util.List.of("game_guild", "guild_member", "guild_application", "guild_invitation")) {
      int original = table.equals("guild_member") ? 3 : 1;
      require(guildCount(db, table, 1) == (dissolved ? 0 : original), "partial dissolution: " + table);
      require(guildCount(db, table, 2) == 1, "other guild changed: " + table);
    }
  }

  private static void dissolutionWrite(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store, String table) throws Exception {
    var wrongGuild = store.breakup(10, "WrongGuild");
    require(wrongGuild.result() == 1 && !wrongGuild.changed() && wrongGuild.members().isEmpty(),
        "mismatched guild dissolution must return result=1 and empty members");
    var outsider = store.breakup(99, "Practice");
    require(outsider.result() == 1 && !outsider.changed() && outsider.members().isEmpty(),
        "outsider dissolution must return result=1 and empty members");
    verifyDissolvedCounts(db, false);
    String column = table.equals("game_guild") ? "id" : "guild_id";
    commandSql(db, "CREATE TRIGGER fixture_write BEFORE DELETE ON " + table + " WHEN old."
        + column + "=1 BEGIN SELECT RAISE(IGNORE); END");
    requireFailure(() -> store.breakup(10, "Practice"));
    verifyDissolvedCounts(db, false);
    commandSql(db, "DROP TRIGGER fixture_write");
    var nonMaster = store.breakup(11, "Practice");
    require(nonMaster.result() == 2 && !nonMaster.changed() && nonMaster.members().isEmpty(),
        "non-master dissolution must return result=2 and empty members");
    var dissolution = store.breakup(10, "Practice");
    require(dissolution.result() == 0 && dissolution.changed(), "normal dissolution retry");
    require(dissolution.guild() != null && dissolution.guild().oid() == 1L
        && "Practice".equals(dissolution.guild().id()), "dissolution guild snapshot");
    require(dissolution.members().equals(java.util.List.of(
        new org.jfzr.data.dao.GuildDao.DissolvedMember(10L, "Owner"),
        new org.jfzr.data.dao.GuildDao.DissolvedMember(11L, "Member"))),
        "dissolution members must include [10/Owner, 11/Member] and exclude orphan 40 / other 20");
    verifyDissolvedCounts(db, true);
    System.out.println("PASS ordinary guild dissolution actual receipt " + table);
  }

  private static void approvalWrite(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    commandSql(db, "INSERT INTO game_character(id,name,level,class_id)"
        + " VALUES(12,'Applicant',99,1),(13,'Invitee',99,1),(22,'Other Applicant',99,1),(23,'Other Invitee',99,1)");
    commandSql(db, "INSERT INTO guild_invitation VALUES(1,12,10,0)");
    String trigger = approvalTrigger(mode);
    commandSql(db, trigger);
    boolean accepted = !mode.startsWith("reject-");
    requireFailure(() -> store.approve(10, "Practice", 12, accepted));
    require(store.current(12) == null, "failed approval left membership");
    require(guildCount(db, "guild_application", 1) == 1
        && guildCount(db, "guild_invitation", 1) == 2, "failed approval consumed pending records");
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.approve(10, "Practice", 12, accepted).changed(), "normal decision retry");
    require((store.current(12) != null) == accepted, "normal approval decision changed");
    require(guildCount(db, "guild_application", 1) == 0, "normal request remained pending");
    require(guildCount(db, "guild_invitation", 1) == (accepted ? 1 : 2), "normal invitation state");
    require(guildCount(db, "guild_application", 2) == 1
        && guildCount(db, "guild_invitation", 2) == 1, "unrelated requests changed");
    System.out.println("PASS ordinary guild approval actual receipt " + mode);
  }

  private static String approvalTrigger(String mode) {
    if (mode.equals("join-ignore")) {
      return "CREATE TRIGGER fixture_write BEFORE INSERT ON guild_member WHEN new.character_id=12"
          + " BEGIN SELECT RAISE(IGNORE); END";
    }
    if (mode.equals("join-delete")) {
      return "CREATE TRIGGER fixture_write AFTER INSERT ON guild_member WHEN new.character_id=12"
          + " BEGIN DELETE FROM guild_member WHERE character_id=12; END";
    }
    if (mode.equals("join-invitation-ignore")) {
      return "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_invitation WHEN old.character_id=12"
          + " BEGIN SELECT RAISE(IGNORE); END";
    }
    if (mode.equals("reject-reinsert")) {
      return "CREATE TRIGGER fixture_write AFTER DELETE ON guild_application WHEN old.character_id=12"
          + " BEGIN INSERT INTO guild_application VALUES(old.guild_id,old.character_id); END";
    }
    return "CREATE TRIGGER fixture_write BEFORE DELETE ON guild_application WHEN old.character_id=12"
        + " BEGIN SELECT RAISE(IGNORE); END";
  }

  private static void verifyNoviceTransitions(org.jfzr.data.Database db,
      org.jfzr.data.dao.GuildDao store) throws Exception {
    seedNovice(db);
    require(store.current(50) == null && store.reconcile(50).changed(), "ordinary novice joins");
    require(store.current(50).oid() == 3 && !store.reconcile(50).changed(), "repeat novice join");
    commandSql(db, "UPDATE game_character SET level=20 WHERE id=50");
    require(store.reconcile(50).changed() && store.current(50) == null, "normal novice exits");
    commandSql(db, "UPDATE game_character SET level=10 WHERE id=50");
    require(!store.reconcile(50).changed() && store.current(50) == null, "left novice stays left");
    System.out.println("PASS ordinary novice join, repeat, exit and no reenrollment");
  }

  private static void seedNovice(org.jfzr.data.Database db) throws Exception {
    commandSql(db, "INSERT INTO game_guild VALUES(3,'Novice','',50,1,8,1,0,'','','',0)");
    commandSql(db, "INSERT INTO guild_rule VALUES('novice_id','Novice')");
    commandSql(db, "INSERT INTO game_character(id,name,level,class_id) VALUES(50,'Newbie',10,1)");
  }

  private static void noviceMarkerFault(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    seedNovice(db);
    boolean joining = mode.startsWith("novice-join"), manual = mode.startsWith("novice-manual");
    if (!joining) {
      require(store.reconcile(50).changed(), "seed ordinary novice member");
      if (!manual) {
        commandSql(db, "UPDATE game_character SET level=20 WHERE id=50");
      }
    }
    String event = joining ? "INSERT" : "UPDATE";
    String action = mode.endsWith("ignore") ? "SELECT RAISE(IGNORE)"
        : "UPDATE character_novice_guild SET state='WRONG' WHERE character_id=50";
    String when = (mode.endsWith("ignore") ? "BEFORE " : "AFTER ") + event;
    commandSql(db, "CREATE TRIGGER fixture_write " + when
        + " ON character_novice_guild WHEN NEW.character_id=50 BEGIN " + action + "; END");
    Runnable attempt = manual ? () -> store.leave(50, "Novice") : () -> store.reconcile(50);
    requireFailure(attempt);
    require(guildCount(db, "guild_member", 3) == (joining ? 0 : 1), "membership fault partly committed");
    commandSql(db, "DROP TRIGGER fixture_write");
    require(manual ? store.leave(50, "Novice").changed() : store.reconcile(50).changed(), "normal retry");
    require(guildCount(db, "guild_member", 3) == (joining ? 1 : 0), "retry membership");
    require(store.dynamic(50).get("NoviceGuildJoin").equals(joining ? "JOINED" : "LEAVED"), "retry marker");
    require(!store.reconcile(50).changed(), "ordinary novice replay");
    System.out.println("PASS actual novice marker " + mode + " rollback, retry and replay");
  }

  private static void verifyMasterTransfer(org.jfzr.data.dao.GuildDao store, int master) {
    require(store.current(10).master() == master && store.current(11).master() == master, "master row");
    require(store.dynamic(10).get("GradeInGuild").equals(master == 10 ? "MASTER" : "NORMAL")
        && store.dynamic(11).get("GradeInGuild").equals(master == 11 ? "MASTER" : "NORMAL"), "member grades");
  }

  private static void delegateFault(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    String trigger = switch (mode) {
      case "delegate-grade-ignore" -> "BEFORE UPDATE ON guild_member WHEN NEW.character_id=11 "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "delegate-grade-rewrite" -> "AFTER UPDATE ON guild_member WHEN NEW.character_id=11 "
          + "BEGIN UPDATE guild_member SET grade='NORMAL' WHERE character_id=11; END";
      case "delegate-master-ignore" -> "BEFORE UPDATE ON game_guild WHEN NEW.id=1 BEGIN SELECT RAISE(IGNORE); END";
      case "delegate-master-rewrite" -> "AFTER UPDATE ON game_guild WHEN NEW.id=1 "
          + "BEGIN UPDATE game_guild SET master_character_id=10 WHERE id=1; END";
      default -> throw new IllegalArgumentException(mode);
    };
    commandSql(db, "CREATE TRIGGER fixture_write " + trigger);
    requireFailure(() -> store.delegate(10, "Practice", "Owner", "Member"));
    verifyMasterTransfer(store, 10);
    commandSql(db, "DROP TRIGGER fixture_write");
    require(store.delegate(10, "Practice", "Owner", "Member").changed(), "ordinary transfer retry");
    verifyMasterTransfer(store, 11);
    require(!store.delegate(10, "Practice", "Owner", "Member").changed(), "former master not repeated");
    System.out.println("PASS ordinary master transfer " + mode + " rollback and retry");
  }

  private static void editCase(org.jfzr.data.Database db, org.jfzr.data.dao.GuildDao store,
      String mode) throws Exception {
    String action = mode.split("-")[1];
    if (!mode.endsWith("normal")) {
      commandSql(db, "CREATE TRIGGER fixture_edit " + editTrigger(action, mode.endsWith("ignore")));
      requireFailure(() -> edit(store, action));
      verifyEdit(db, action, false);
      commandSql(db, "DROP TRIGGER fixture_edit");
    }
    require(edit(store, action).changed(), "ordinary edit retry");
    verifyEdit(db, action, true);
    require(store.current(20).oid() == 2, "another guild changed");
    System.out.println("PASS ordinary guild edit " + mode + " rollback and exact fields");
  }

  private static org.jfzr.data.dao.GuildDao.Change edit(org.jfzr.data.dao.GuildDao store, String action) {
    return store.edit(10, "Practice", "Member", action,
        action.equals("grade") ? "MANAGER" : "owned text", "owned title");
  }

  private static String editTrigger(String action, boolean ignore) {
    boolean guild = action.equals("notice") || action.equals("promotion");
    String table = guild ? "game_guild" : "guild_member";
    String key = guild ? "id=1" : "character_id=11";
    String condition = " ON " + table + " WHEN NEW." + key;
    if (ignore) {
      return "BEFORE UPDATE" + condition + " BEGIN SELECT RAISE(IGNORE); END";
    }
    String column = switch (action) {
      case "notice" -> "notice_content";
      case "promotion" -> "promotion";
      case "memo" -> "memo";
      case "grade" -> "title";
      default -> throw new IllegalArgumentException(action);
    };
    return "AFTER UPDATE" + condition + " BEGIN UPDATE " + table + " SET "
        + column + "='wrong' WHERE " + key + "; END";
  }

  private static void verifyEdit(org.jfzr.data.Database db, String action, boolean changed) throws Exception {
    String query = switch (action) {
      case "notice" -> "SELECT notice_title,notice_content,notice_writer,notice_time FROM game_guild WHERE id=1";
      case "promotion" -> "SELECT promotion FROM game_guild WHERE id=1";
      case "memo" -> "SELECT memo FROM guild_member WHERE character_id=11";
      case "grade" -> "SELECT grade,title FROM guild_member WHERE character_id=11";
      default -> throw new IllegalArgumentException(action);
    };
    String[] expected = switch (action) {
      case "notice" -> changed ? new String[] {"owned text", "owned title", "Owner"} : new String[] {"", "", ""};
      case "promotion", "memo" -> new String[] {changed ? "owned text" : ""};
      default -> changed ? new String[] {"MANAGER", "owned title"} : new String[] {"NORMAL", ""};
    };
    try (var connection = db.open();
        var queryStatement = connection.createStatement();
        var row = queryStatement.executeQuery(query)) {
      require(row.next(), "ordinary edit row");
      for (int i = 0; i < expected.length; i++) {
        require(expected[i].equals(row.getString(i + 1)), "ordinary edit changed or lost field " + i);
      }
      if (action.equals("notice")) {
        require(changed ? row.getLong(4) > 0 : row.getLong(4) == 0, "ordinary notice timestamp");
      }
    }
  }

  static void run(String mode) throws Exception {
    var directory = java.nio.file.Files.createTempDirectory("owned-guild-governance-");
    String file = directory.resolve("practice.db").toString();
    try (var db = mode.startsWith("novice-manual")
        ? new org.jfzr.data.Database(file, new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0))
        : new org.jfzr.data.Database(file)) {
      seedGovernance(db);
      var store = new org.jfzr.data.dao.GuildDao(db);
      if (mode.startsWith("edit-")) {
        editCase(db, store, mode);
      } else if (mode.equals("dynamic")) {
        verifyGuildDynamic(db, store);
      } else if (mode.equals("novice")) {
        verifyNoviceTransitions(db, store);
      } else if (mode.startsWith("novice-")) {
        noviceMarkerFault(db, store, mode);
      } else if (mode.startsWith("delegate-")) {
        delegateFault(db, store, mode);
      } else if (mode.startsWith("join-") || mode.startsWith("reject-")) {
        approvalWrite(db, store, mode);
      } else if (mode.startsWith("leave-")) {
        memberWrite(db, store, mode);
      } else {
        dissolutionWrite(db, store, mode);
      }
    }
  }
}
