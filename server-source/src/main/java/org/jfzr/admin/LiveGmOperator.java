// 【模块职责】处理自有本机 GM 变更并维护操作记录。
// 【上游入口与下游输出】控制层把合法操作交给执行器，读取配置或向数据库提交受控变更。
// 【线程模型与不变量】数据库更新和操作记录应保持一致，运行态快照与提交顺序对应。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增操作时只用新建测试库复验正向执行和持久化。
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.sql.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/**
 * Production opt-in GM operational write engine (-AdminWrite). Every mutation is RBAC-checked,
 * parameterized, transactional, logged to an append-only SHA-256 audit chain (p9_admin_audit_log),
 * and paired with a rollback token where applicable.
 */
public final class LiveGmOperator {
  private static final String AUDIT_SELECT =
      "SELECT id,at,actor,role,action,target,before_json,after_json,rollback_token,previous,digest "
          + "FROM p9_admin_audit_log";
  private static volatile BiConsumer<Session, Packet> globalNoticeBroadcaster;
  private static volatile LiveGmOperator activeInstance;

  private final Database db;
  private final SessionManager sessions;
  private final SqliteWriteBatchEngine sql;
  private final ServerTuning tuning = new ServerTuning();
  private final java.util.concurrent.atomic.AtomicLong mailSeq =
      new java.util.concurrent.atomic.AtomicLong();
  private volatile BiConsumer<Session, Packet> noticeBroadcaster;

  public LiveGmOperator(Database db, SessionManager sessions, SqliteWriteBatchEngine sql)
      throws Exception {
    this.db = db;
    this.sessions = sessions;
    this.sql = sql;
    initSchemaAndLoadRates();
    ServerTuning.bind(db, tuning);
    activeInstance = this;
  }

  public void close() {
    if (activeInstance == this) {
      activeInstance = null;
    }
    ServerTuning.remove(db);
  }

  public void setNoticeBroadcaster(BiConsumer<Session, Packet> broadcaster) {
    this.noticeBroadcaster = broadcaster;
  }

  public static void setGlobalNoticeBroadcaster(BiConsumer<Session, Packet> broadcaster) {
    globalNoticeBroadcaster = broadcaster;
  }

  public static LiveGmOperator activeInstance() {
    return activeInstance;
  }

  private void initSchemaAndLoadRates() throws Exception {
    sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          FairPlayBanStore.ensureSchema(connection);
          for (var lookup : rows(connection, "SELECT key,value FROM p9_server_live_config")) {
            String currentKey = String.valueOf(lookup.get("key"));
            double v = ((Number) lookup.get("value")).doubleValue();
            if (ServerTuning.DEFAULT.containsKey(currentKey)) {
              try {
                tuning.validate(currentKey, v);
                tuning.values.put(currentKey, v);
              } catch (IllegalArgumentException ignored) {
              }
            }
          }
          return null;
        });
  }

  static void ensureSchema(Connection connection) throws SQLException {
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_server_live_config("
            + "key TEXT PRIMARY KEY, value REAL NOT NULL, updated_at INTEGER NOT NULL, updated_by TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_admin_audit_log("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "at INTEGER NOT NULL, actor TEXT NOT NULL, role TEXT NOT NULL,"
            + "action TEXT NOT NULL, target TEXT NOT NULL,"
            + "before_json TEXT NOT NULL, after_json TEXT NOT NULL,"
            + "rollback_token TEXT, previous TEXT NOT NULL, digest TEXT UNIQUE NOT NULL)");
    for (String op : List.of("UPDATE", "DELETE")) {
      update(
          connection,
          "CREATE TRIGGER IF NOT EXISTS p9_gm_audit_no_"
              + op
              + " BEFORE "
              + op
              + " ON p9_admin_audit_log BEGIN SELECT RAISE(ABORT,'append-only audit'); END");
    }
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_admin_announcements("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, actor TEXT NOT NULL, "
            + "message TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_gm_roles("
            + "account TEXT PRIMARY KEY, "
            + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
            + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
  }

  private static String auditDigest(
      long at,
      String actor,
      String role,
      String action,
      String target,
      String beforeJson,
      String afterJson,
      String token,
      String prev)
      throws Exception {
    return sha(
        json(
            List.of(
                at,
                actor,
                role,
                action,
                target,
                beforeJson,
                afterJson,
                token == null ? "" : token,
                prev)));
  }

  private static long appendAudit(
      Connection connection,
      AdminAuth.Login user,
      String action,
      String target,
      Object beforeObj,
      Object afterObj,
      String rollbackToken)
      throws Exception {
    var last = rows(connection, "SELECT digest FROM p9_admin_audit_log ORDER BY id DESC LIMIT 1");
    String prev = last.isEmpty() ? "0".repeat(64) : String.valueOf(last.getFirst().get("digest"));
    long at = now();
    String bJson = json(beforeObj);
    String aJson = json(afterObj);
    String dig =
        auditDigest(
            at, user.user(), user.role().name(), action, target, bJson, aJson, rollbackToken, prev);
    update(
        connection,
        "INSERT INTO p9_admin_audit_log(at,actor,role,action,target,before_json,after_json,"
            + "rollback_token,previous,digest) VALUES(?,?,?,?,?,?,?,?,?,?)",
        at,
        user.user(),
        user.role().name(),
        action,
        target,
        bJson,
        aJson,
        rollbackToken,
        prev,
        dig);
    return scalar(connection, "SELECT last_insert_rowid()");
  }

  static boolean verifyAuditChain(Connection connection) throws Exception {
    ensureSchema(connection);
    String prev = "0".repeat(64);
    for (var lookup : rows(connection, AUDIT_SELECT + " ORDER BY id")) {
      if (!prev.equals(lookup.get("previous"))) {
        return false;
      }

      String tok =
          lookup.get("rollback_token") == null ? "" : String.valueOf(lookup.get("rollback_token"));
      String expected =
          auditDigest(
              ((Number) lookup.get("at")).longValue(),
              String.valueOf(lookup.get("actor")),
              String.valueOf(lookup.get("role")),
              String.valueOf(lookup.get("action")),
              String.valueOf(lookup.get("target")),
              String.valueOf(lookup.get("before_json")),
              String.valueOf(lookup.get("after_json")),
              tok,
              prev);
      if (!expected.equals(lookup.get("digest"))) {
        return false;
      }

      prev = expected;
    }
    return true;
  }

  List<Map<String, Object>> recentAudit() throws Exception {
    return sql.read(
        connection -> {
          if (scalar(
                  connection,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_admin_audit_log'")
              == 0) {
            return List.of();
          }
          return rows(
              connection,
              "SELECT id,at AS time,actor,role,action AS event,target,rollback_token,digest,previous "
                  + "FROM p9_admin_audit_log ORDER BY id DESC LIMIT 200");
        });
  }

  List<Map<String, Object>> bans(boolean activeOnly) throws Exception {
    return sql.read(connection -> FairPlayBanStore.list(connection, activeOnly));
  }

  List<Map<String, Object>> searchCatalog(String query) throws Exception {
    String currentText = query == null ? "" : query.strip();
    check(currentText.length() <= 60, "search_too_long");
    return sql.read(
        connection -> {
          if (scalar(
                  connection,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='ItemInfo'")
              == 0) {
            return List.of();
          }
          boolean hasCn =
              scalar(
                      connection,
                      "SELECT COUNT(*) FROM pragma_table_info('ItemInfo') WHERE name='Name_cn'")
                  > 0;
          if (hasCn) {
            return rows(
                connection,
                "SELECT Id AS id, COALESCE(Name_cn, Name, Id) AS name, Grade AS grade, ItemLevel AS level "
                    + "FROM ItemInfo WHERE instr(lower(Id), lower(?))>0 "
                    + "OR instr(lower(COALESCE(Name_cn,'')), lower(?))>0 "
                    + "ORDER BY Id LIMIT 50",
                currentText,
                currentText);
          }
          return rows(
              connection,
              "SELECT Id AS id, COALESCE(Name, Id) AS name, Grade AS grade, ItemLevel AS level "
                  + "FROM ItemInfo WHERE instr(lower(Id), lower(?))>0 ORDER BY Id LIMIT 50",
              currentText);
        });
  }

  List<Map<String, Object>> recentMail(long owner) throws Exception {
    return sql.read(
        connection -> {
          if (scalar(
                  connection,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='track2_mail'")
              == 0) {
            return List.of();
          }
          if (owner > 0) {
            return rows(
                connection,
                "SELECT id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted "
                    + "FROM track2_mail WHERE owner=? ORDER BY id DESC LIMIT 100",
                owner);
          }
          return rows(
              connection,
              "SELECT id,owner,milestone,title,message,sent_at,gold,item,quantity,is_read,claimed,deleted "
                  + "FROM track2_mail WHERE milestone<0 ORDER BY id DESC LIMIT 100");
        });
  }

  Map<String, Object> execute(AdminAuth.Login user, Map<String, String> args) throws Exception {
    if (user.role() == AdminAuth.Role.VIEWER) {
      throw new AdminAuth.Denied(403);
    }

    String action = text(args, "action", 32);
    return switch (action) {
      case "rates" -> updateRate(user, args);
      case "edit_character" -> editCharacter(user, args);
      case "send_mail" -> sendMail(user, args);
      case "recall_mail" -> recallMail(user, args);
      case "kick" -> kickSession(user, args);
      case "mute" -> muteCharacter(user, args);
      case "ban" -> banTarget(user, args);
      case "unban" -> unbanTarget(user, args);
      case "broadcast" -> broadcastNotice(user, args);
      case "backup" -> {
        if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
          throw new AdminAuth.Denied(403);
        }

        yield triggerBackup(user);
      }
      case "rollback" -> {
        if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
          throw new AdminAuth.Denied(403);
        }

        yield rollbackByToken(user, args);
      }
      default -> throw new IllegalArgumentException("unknown_gm_action");
    };
  }

  private Map<String, Object> updateRate(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String key = text(args, "key", 32);
    double value = Double.parseDouble(args.getOrDefault("value", "NaN"));
    tuning.validate(key, value);
    double before = tuning.values.getOrDefault(key, ServerTuning.DEFAULT.get(key));
    String tok = "rb_rate_" + AdminAuth.random(12);
    long auditId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              update(
                  connection,
                  "INSERT INTO p9_server_live_config(key,value,updated_at,updated_by) VALUES(?,?,?,?) "
                      + "ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at,"
                      + "updated_by=excluded.updated_by",
                  key,
                  value,
                  now(),
                  user.user());
              return appendAudit(
                  connection,
                  user,
                  "rates",
                  key,
                  Map.of("key", key, "value", before),
                  Map.of("key", key, "value", value),
                  tok);
            });
    tuning.values.put(key, value);
    return Map.of(
        "ok",
        true,
        "action",
        "rates",
        "key",
        key,
        "before",
        before,
        "value",
        value,
        "auditId",
        auditId,
        "rollbackToken",
        tok);
  }

  private record CharacterSnapshot(
      Map<String, Object> fields, boolean hasVipTable, long vipBefore) {}

  // Read from the same transaction. A missing table and an existing step of zero are distinct.
  private static CharacterSnapshot characterSnapshot(Connection connection, long charId)
      throws Exception {
    var existing =
        rows(
            connection,
            "SELECT g.id,g.account_id,g.name,g.level,g.exp,g.gold,"
                + "COALESCE(a.cash_point,0) AS cash_point "
                + "FROM game_character g LEFT JOIN account a ON a.id=g.account_id "
                + "WHERE g.id=? AND g.delete_at IS NULL",
            charId);
    check(!existing.isEmpty(), "character_not_found");
    var before = new LinkedHashMap<>(existing.getFirst());
    boolean hasVipTable =
        scalar(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='character_vip'")
            > 0;
    long vipBefore = 0;
    if (hasVipTable) {
      var vRows =
          rows(connection, "SELECT vip_step FROM character_vip WHERE character_id=?", charId);
      if (!vRows.isEmpty() && vRows.getFirst().get("vip_step") != null) {
        vipBefore = ((Number) vRows.getFirst().get("vip_step")).longValue();
      }
      before.put("vip_step", vipBefore);
    }

    return new CharacterSnapshot(before, hasVipTable, vipBefore);
  }

  private record CharacterFields(long level, long exp, long gold, long cash, long vip) {}

  // Bound-check only supplied fields. Preserve the complete numeric range of untouched values.
  private static CharacterFields requestedFields(
      Map<String, String> args, Map<String, Object> before, long vipBefore) {
    long level =
        args.containsKey("level") && !args.get("level").isBlank()
            ? number(args, "level", 1, 100)
            : ((Number) before.get("level")).longValue();
    long exp =
        args.containsKey("exp") && !args.get("exp").isBlank()
            ? number(args, "exp", 0, 2_000_000_000L)
            : ((Number) before.get("exp")).longValue();
    long gold =
        args.containsKey("gold") && !args.get("gold").isBlank()
            ? number(args, "gold", 0, 2_000_000_000L)
            : ((Number) before.get("gold")).longValue();
    long cash =
        args.containsKey("cash_point") && !args.get("cash_point").isBlank()
            ? number(args, "cash_point", 0, 100_000_000L)
            : ((Number) before.get("cash_point")).longValue();
    long vip =
        args.containsKey("vip_step") && !args.get("vip_step").isBlank()
            ? number(args, "vip_step", 0, 15)
            : vipBefore;

    return new CharacterFields(level, exp, gold, cash, vip);
  }

  private static List<Long> mailRecipients(Connection connection, long owner) throws Exception {
    List<Long> recipients = new ArrayList<>();
    if (owner == 0) {
      for (var lookup :
          rows(
              connection,
              "SELECT id FROM game_character WHERE delete_at IS NULL ORDER BY id LIMIT 1000")) {
        recipients.add(((Number) lookup.get("id")).longValue());
      }
    } else {
      check(
          scalar(
                  connection,
                  "SELECT COUNT(*) FROM game_character WHERE id=? AND delete_at IS NULL",
                  owner)
              == 1,
          "recipient_not_found");
      recipients.add(owner);
    }
    check(!recipients.isEmpty(), "no_recipients");
    return recipients;
  }

  private static Map<String, Object> characterResponse(
      Map<String, Object> after, long auditId, String tok) {
    return Map.of(
        "ok",
        true,
        "action",
        "edit_character",
        "character",
        after,
        "auditId",
        auditId,
        "rollbackToken",
        tok);
  }

  private static Map<String, Object> mailResponse(List<Long> mailIds, long auditId) {
    return Map.of(
        "ok",
        true,
        "action",
        "send_mail",
        "sentCount",
        mailIds.size(),
        "mailIds",
        mailIds,
        "auditId",
        auditId);
  }

  private static Map<String, Object> rollbackResponse(
      String act, Map<String, String> flat, long auditId) {
    return Map.of(
        "ok",
        true,
        "action",
        "rollback",
        "rolledBackAction",
        act,
        "restored",
        flat,
        "auditId",
        auditId);
  }

  private static Map<String, Object> auditRecord(Connection connection, String token)
      throws Exception {
    var hit =
        rows(
            connection,
            "SELECT id,action,target,before_json FROM p9_admin_audit_log "
                + "WHERE rollback_token=? ORDER BY id DESC LIMIT 1",
            token);
    check(!hit.isEmpty(), "rollback_token_not_found");
    return hit.getFirst();
  }

  private Map<String, Object> editCharacter(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long charId = number(args, "id", 1, Integer.MAX_VALUE);
    String tok = "rb_char_" + AdminAuth.random(12);
    return sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          var snapshot = characterSnapshot(connection, charId);
          var before = snapshot.fields();
          boolean hasVipTable = snapshot.hasVipTable();
          long vipBefore = snapshot.vipBefore();
          var values = requestedFields(args, before, vipBefore);
          long level = values.level();
          long exp = values.exp();
          long gold = values.gold();
          long cash = values.cash();
          long vip = values.vip();
          check(
              update(
                      connection,
                      "UPDATE game_character SET level=?,exp=?,gold=? WHERE id=?",
                      level,
                      exp,
                      gold,
                      charId)
                  == 1,
              "character_update_failed");
          long accId = ((Number) before.get("account_id")).longValue();
          update(connection, "UPDATE account SET cash_point=? WHERE id=?", cash, accId);
          if (hasVipTable && args.containsKey("vip_step") && !args.get("vip_step").isBlank()) {
            if (update(
                    connection,
                    "UPDATE character_vip SET vip_step=? WHERE character_id=?",
                    vip,
                    charId)
                == 0) {
              update(
                  connection,
                  "INSERT INTO character_vip(character_id,vip_step) VALUES(?,?)",
                  charId,
                  vip);
            }
          }
          var after = new LinkedHashMap<String, Object>();
          after.put("id", charId);
          after.put("account_id", accId);
          after.put("level", level);
          after.put("exp", exp);
          after.put("gold", gold);
          after.put("cash_point", cash);
          if (hasVipTable) {
            after.put("vip_step", vip);
          }

          long auditId =
              appendAudit(connection, user, "edit_character", "char:" + charId, before, after, tok);
          return characterResponse(after, auditId, tok);
        });
  }

  private Map<String, Object> sendMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long owner = number(args, "owner", 0, Integer.MAX_VALUE); // 0 = all active characters
    String rawTitle = args.getOrDefault("title", "GM 发放奖励").strip();
    final String title = rawTitle.isEmpty() ? "GM 发放奖励" : rawTitle;
    check(title.length() <= 80, "title");
    String rawMsg = args.getOrDefault("message", "来自自建服管理员发放").strip();
    final String message = rawMsg.isEmpty() ? "来自自建服管理员发放" : rawMsg;
    check(message.length() <= 300, "message");
    long gold = number(args, "gold", 0, 1_000_000_000L);
    String item = args.getOrDefault("item", "").strip();
    check(item.length() <= 80 && item.codePoints().noneMatch(Character::isISOControl), "item");
    long qty = item.isEmpty() ? 0 : number(args, "qty", 1, 9999);
    check(gold > 0 || !item.isEmpty(), "empty_mail_attachment");

    return sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          update(
              connection,
              "CREATE TABLE IF NOT EXISTS track2_mail("
                  + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
                  + "title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
                  + "gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
                  + "quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
                  + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
          List<Long> recipients = mailRecipients(connection, owner);
          long at = now();
          long batchMilestone = -(at * 1000L + mailSeq.incrementAndGet());
          List<Long> mailIds = new ArrayList<>();
          for (long rid : recipients) {
            update(
                connection,
                "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                rid,
                batchMilestone,
                title,
                message,
                at,
                gold,
                item,
                qty);
            mailIds.add(scalar(connection, "SELECT last_insert_rowid()"));
          }
          long auditId =
              appendAudit(
                  connection,
                  user,
                  "send_mail",
                  owner == 0 ? "all:" + recipients.size() : "char:" + owner,
                  Map.of("recipients", recipients.size()),
                  Map.of(
                      "mailIds", mailIds, "gold", gold, "item", item, "qty", qty, "title", title),
                  null);
          return mailResponse(mailIds, auditId);
        });
  }

  private Map<String, Object> recallMail(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long mailId = number(args, "mail_id", 1, Integer.MAX_VALUE);
    return sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          int n =
              update(
                  connection,
                  "UPDATE track2_mail SET deleted=1 WHERE id=? AND claimed=0 AND deleted=0 AND milestone<0",
                  mailId);
          check(n == 1, "mail_not_recallable");
          long auditId =
              appendAudit(
                  connection,
                  user,
                  "recall_mail",
                  "mail:" + mailId,
                  Map.of("deleted", 0),
                  Map.of("deleted", 1),
                  null);
          return Map.of("ok", true, "action", "recall_mail", "mailId", mailId, "auditId", auditId);
        });
  }

  private Map<String, Object> kickSession(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String targetType =
        args.getOrDefault("target_type", "CHARACTER").trim().toUpperCase(Locale.ROOT);
    String targetValue = text(args, "target_value", 96);
    int kicked = FairPlayBanStore.kickMatching(sessions, targetType, targetValue);
    long auditId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              return appendAudit(
                  connection,
                  user,
                  "kick",
                  targetType + ":" + targetValue,
                  Map.of("connected", kicked > 0),
                  Map.of("kicked", kicked),
                  null);
            });
    return Map.of("ok", true, "action", "kick", "kicked", kicked, "auditId", auditId);
  }

  private Map<String, Object> muteCharacter(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long charId = number(args, "id", 1, Integer.MAX_VALUE);
    long seconds = number(args, "seconds", 0, 86400 * 30);
    long prev = tuning.mutes.getOrDefault(charId, 0L);
    long until = seconds == 0 ? 0L : now() + seconds;
    if (until == 0) {
      tuning.mutes.remove(charId);
    } else {
      tuning.mutes.put(charId, until);
    }

    long auditId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              return appendAudit(
                  connection,
                  user,
                  "mute",
                  "char:" + charId,
                  Map.of("mute_until", prev),
                  Map.of("mute_until", until),
                  null);
            });
    return Map.of(
        "ok",
        true,
        "action",
        "mute",
        "characterId",
        charId,
        "muteUntil",
        until,
        "auditId",
        auditId);
  }

  private Map<String, Object> banTarget(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String targetType = text(args, "target_type", 16).toUpperCase(Locale.ROOT);
    String targetValue = text(args, "target_value", 96);
    long duration = number(args, "duration", 0, 315_360_000L);
    String reason = args.getOrDefault("reason", "GM 停权处理").strip();
    if (reason.isEmpty()) {
      reason = "GM 停权处理";
    }

    check(reason.length() <= 200, "reason");
    String finalReason = reason;
    long banId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              long id =
                  FairPlayBanStore.ban(
                      connection, targetType, targetValue, duration, finalReason, user.user());
              appendAudit(
                  connection,
                  user,
                  "ban",
                  targetType + ":" + targetValue,
                  Map.of("active", 0),
                  Map.of("banId", id, "duration", duration, "reason", finalReason),
                  null);
              return id;
            });
    int kicked = FairPlayBanStore.kickMatching(sessions, targetType, targetValue);
    return Map.of(
        "ok",
        true,
        "action",
        "ban",
        "banId",
        banId,
        "kicked",
        kicked,
        "targetType",
        targetType,
        "targetValue",
        targetValue);
  }

  private Map<String, Object> unbanTarget(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long banId = number(args, "ban_id", 1, Integer.MAX_VALUE);
    return sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          boolean ok = FairPlayBanStore.unban(connection, banId, user.user());
          check(ok, "ban_not_active");
          long auditId =
              appendAudit(
                  connection,
                  user,
                  "unban",
                  "ban:" + banId,
                  Map.of("active", 1),
                  Map.of("active", 0),
                  null);
          return Map.of("ok", true, "action", "unban", "banId", banId, "auditId", auditId);
        });
  }

  public static Packet buildNoticePacket(String actor, String message) {
    Packet built = P12ProgressionMiscService.buildAnnoncePush(actor, 1, message);
    if (built != null) {
      return built;
    }
    var pw = new org.jfzr.protocol.PacketWriter().u32(1);
    org.jfzr.protocol.Phase9Wire.wide(pw, actor == null ? "" : actor);
    pw.u32(1);
    org.jfzr.protocol.Phase9Wire.wide(pw, message == null ? "" : message);
    pw.u32(0).u64(0L).u32(0);
    return new Packet(P12ProgressionMiscService.S2C_ANNONCE_WORLD_NOTICE, pw.toByteArray());
  }

  private Map<String, Object> broadcastNotice(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String msg = text(args, "message", 240);
    Packet noticePacket = buildNoticePacket(user.user(), msg);
    BiConsumer<Session, Packet> callback =
        noticeBroadcaster != null ? noticeBroadcaster : globalNoticeBroadcaster;
    Collection<Session> snapshot = sessions.all();
    int online = snapshot.size();
    int delivered = 0;
    if (callback != null) {
      for (Session target : snapshot) {
        if (target == null) {
          continue;
        }
        callback.accept(target, noticePacket);
        delivered++;
      }
    }
    int finalDelivered = delivered;
    long auditId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              update(
                  connection,
                  "INSERT INTO p9_admin_announcements(at,actor,message) VALUES(?,?,?)",
                  now(),
                  user.user(),
                  msg);
              return appendAudit(
                  connection,
                  user,
                  "broadcast",
                  "online:" + online,
                  Map.of(),
                  Map.of(
                      "message",
                      msg,
                      "sessions",
                      online,
                      "delivered",
                      finalDelivered,
                      "opcode",
                      noticePacket.opcode()),
                  null);
            });
    return Map.of(
        "ok",
        true,
        "action",
        "broadcast",
        "message",
        msg,
        "sessions",
        online,
        "delivered",
        delivered,
        "opcode",
        noticePacket.opcode(),
        "auditId",
        auditId);
  }

  public static void grantGmRole(Database db, String account, String role, String grantedBy)
      throws Exception {
    check(account != null && !account.isBlank() && account.length() <= 64, "gm_account");
    AdminAuth.Role parsed = AdminAuth.Role.valueOf(role.trim().toUpperCase(Locale.ROOT));
    String grantor = (grantedBy == null || grantedBy.isBlank()) ? "system" : grantedBy.trim();
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?) "
              + "ON CONFLICT(account) DO UPDATE SET role=excluded.role,granted_at=excluded.granted_at,granted_by=excluded.granted_by",
          account.trim(),
          parsed.name(),
          now(),
          grantor);
    }
  }

  public static Map<String, Object> dispatchInGameGmCommand(Session sender, String rawCommand)
      throws Exception {
    LiveGmOperator op = activeInstance;
    if (op == null) {
      return Map.of("ok", false, "error", "gm_operator_inactive");
    }
    return op.executeInGameCommand(sender, rawCommand);
  }

  public Map<String, Object> executeInGameCommand(Session sender, String rawCommand)
      throws Exception {
    if (rawCommand == null || !rawCommand.stripLeading().startsWith("/gm")) {
      return Map.of("ok", false, "error", "not_gm_command");
    }
    String account = (sender == null || sender.account() == null) ? "" : sender.account().trim();
    String[] parts = rawCommand.trim().split("\\s+", 3);
    String sub = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "status";
    AdminAuth.Role role = lookupGmRole(account);
    if (role == null || role == AdminAuth.Role.VIEWER) {
      recordDeniedGmAttempt(account, sub, rawCommand);
      return Map.of("ok", false, "error", "access_denied");
    }
    AdminAuth.Login login = new AdminAuth.Login(account, role, "", now() + 60, "in-game");
    return switch (sub) {
      case "notice" -> handleGmNotice(login, parts);
      case "kick" -> handleGmKick(login, parts);
      case "status" -> handleGmStatus(login);
      case "reload" -> handleGmReload(login);
      default -> Map.of("ok", false, "error", "unknown_gm_subcommand", "subcommand", sub);
    };
  }

  private AdminAuth.Role lookupGmRole(String account) throws Exception {
    if (account.isEmpty()) {
      return null;
    }
    return sql.read(
        conn -> {
          if (scalar(
                  conn,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'")
              == 0) {
            return null;
          }
          var found = rows(conn, "SELECT role FROM p9_gm_roles WHERE account=?", account);
          if (found.isEmpty()) {
            return null;
          }
          return AdminAuth.Role.valueOf(String.valueOf(found.getFirst().get("role")));
        });
  }

  private void recordDeniedGmAttempt(String account, String sub, String raw) throws Exception {
    AdminAuth.Login anon =
        new AdminAuth.Login(
            account.isEmpty() ? "anonymous" : account, AdminAuth.Role.VIEWER, "", now(), "in-game");
    String clipped = raw.length() > 120 ? raw.substring(0, 120) : raw;
    sql.write(
        true,
        conn -> {
          ensureSchema(conn);
          return appendAudit(
              conn, anon, "gm_denied", sub, Map.of(), Map.of("command", clipped), null);
        });
  }

  private Map<String, Object> handleGmNotice(AdminAuth.Login login, String[] parts)
      throws Exception {
    if (parts.length < 3 || parts[2].isBlank()) {
      return Map.of("ok", false, "error", "missing_message");
    }
    return broadcastNotice(login, Map.of("message", parts[2].trim()));
  }

  private Map<String, Object> handleGmKick(AdminAuth.Login login, String[] parts)
      throws Exception {
    if (parts.length < 3 || parts[2].isBlank()) {
      return Map.of("ok", false, "error", "missing_target");
    }
    String[] targetParts = parts[2].trim().split("\\s+", 2);
    String type = targetParts.length == 2 ? targetParts[0] : "CHARACTER";
    String value = targetParts.length == 2 ? targetParts[1] : targetParts[0];
    return kickSession(login, Map.of("target_type", type, "target_value", value));
  }

  private Map<String, Object> handleGmStatus(AdminAuth.Login login) throws Exception {
    int online = sessions.size();
    long auditId =
        sql.write(
            true,
            conn -> {
              ensureSchema(conn);
              return appendAudit(
                  conn, login, "gm_status", "online:" + online, Map.of(), Map.of("online", online), null);
            });
    return Map.of(
        "ok",
        true,
        "action",
        "status",
        "online",
        online,
        "rates",
        Map.copyOf(tuning.values),
        "auditId",
        auditId);
  }

  private Map<String, Object> handleGmReload(AdminAuth.Login login) throws Exception {
    int loaded =
        sql.read(
            conn -> {
              int count = 0;
              if (scalar(
                      conn,
                      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_server_live_config'")
                  == 0) {
                return 0;
              }
              for (var row : rows(conn, "SELECT key,value FROM p9_server_live_config")) {
                String k = String.valueOf(row.get("key"));
                double v = ((Number) row.get("value")).doubleValue();
                if (ServerTuning.DEFAULT.containsKey(k)) {
                  tuning.validate(k, v);
                  tuning.values.put(k, v);
                  count++;
                }
              }
              return count;
            });
    long auditId =
        sql.write(
            true,
            conn -> {
              ensureSchema(conn);
              return appendAudit(
                  conn, login, "gm_reload", "config", Map.of(), Map.of("reloaded", loaded), null);
            });
    return Map.of("ok", true, "action", "reload", "reloaded", loaded, "auditId", auditId);
  }

  private Map<String, Object> triggerBackup(AdminAuth.Login user) throws Exception {
    String manifest;
    try (var guard = new SaveGuardianService(db.file(), Integer.getInteger("jfzr.p9.keep", 5))) {
      manifest = guard.snapshot().getFileName().toString();
    }
    long auditId =
        sql.write(
            true,
            connection -> {
              ensureSchema(connection);
              return appendAudit(
                  connection,
                  user,
                  "backup",
                  manifest,
                  Map.of(),
                  Map.of("manifest", manifest),
                  null);
            });
    return Map.of("ok", true, "action", "backup", "manifest", manifest, "auditId", auditId);
  }

  private static long recordRollback(
      Connection connection,
      AdminAuth.Login user,
      String token,
      Object sourceId,
      Map<String, String> flat)
      throws Exception {
    return appendAudit(
        connection, user, "rollback", token, Map.of("sourceAuditId", sourceId), flat, null);
  }

  private Map<String, Object> rollbackByToken(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String token = text(args, "token", 64);
    return sql.write(
        true,
        connection -> {
          ensureSchema(connection);
          var row = auditRecord(connection, token);
          String act = String.valueOf(row.get("action"));
          String beforeJson = String.valueOf(row.get("before_json"));
          Map<String, String> flat = parseSimpleFlatJson(beforeJson);
          if ("rates".equals(act)) {
            String currentKey = flat.get("key");
            double v = Double.parseDouble(flat.get("value"));
            tuning.validate(currentKey, v);
            update(
                connection,
                "INSERT INTO p9_server_live_config(key,value,updated_at,updated_by) VALUES(?,?,?,?) "
                    + "ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at,"
                    + "updated_by=excluded.updated_by",
                currentKey,
                v,
                now(),
                user.user());
            tuning.values.put(currentKey, v);
          } else if ("edit_character".equals(act)) {
            long charId = Long.parseLong(flat.get("id"));
            long accId = Long.parseLong(flat.get("account_id"));
            long level = Long.parseLong(flat.get("level"));
            long exp = Long.parseLong(flat.get("exp"));
            long gold = Long.parseLong(flat.get("gold"));
            long cash = Long.parseLong(flat.get("cash_point"));
            update(
                connection,
                "UPDATE game_character SET level=?,exp=?,gold=? WHERE id=?",
                level,
                exp,
                gold,
                charId);
            update(connection, "UPDATE account SET cash_point=? WHERE id=?", cash, accId);
            if (flat.containsKey("vip_step")
                && scalar(
                        connection,
                        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='character_vip'")
                    > 0) {
              update(
                  connection,
                  "UPDATE character_vip SET vip_step=? WHERE character_id=?",
                  Long.parseLong(flat.get("vip_step")),
                  charId);
            }
          } else {
            throw new IllegalArgumentException("action_not_rollbackable");
          }
          long auditId = recordRollback(connection, user, token, row.get("id"), flat);
          return rollbackResponse(act, flat, auditId);
        });
  }

  /** Parses our own flat JSON object strings emitted by AdminSupport.json(Map). */
  private static Map<String, String> parseSimpleFlatJson(String simpleFlatJsonKey) {
    var out = new LinkedHashMap<String, String>();
    if (simpleFlatJsonKey == null) {
      return out;
    }

    String trimmed = simpleFlatJsonKey.trim();
    if (trimmed.length() < 2
        || trimmed.charAt(0) != '{'
        || trimmed.charAt(trimmed.length() - 1) != '}') {
      return out;
    }
    String inner = trimmed.substring(1, trimmed.length() - 1);
    int i = 0, n = inner.length();
    while (i < n) {
      while (i < n && (inner.charAt(i) == ' ' || inner.charAt(i) == ',')) {
        i++;
      }

      if (i >= n || inner.charAt(i) != '"') {
        break;
      }

      int kStart = ++i;
      while (i < n && inner.charAt(i) != '"') {
        if (inner.charAt(i) == '\\') {
          i++;
        }
        i++;
      }
      String key = inner.substring(kStart, i++);
      while (i < n && inner.charAt(i) != ':') {
        i++;
      }

      i++;
      while (i < n && inner.charAt(i) == ' ') {
        i++;
      }

      if (i < n && inner.charAt(i) == '"') {
        int vStart = ++i;
        while (i < n && inner.charAt(i) != '"') {
          if (inner.charAt(i) == '\\') {
            i++;
          }
          i++;
        }
        out.put(key, inner.substring(vStart, i++));
      } else {
        int vStart = i;
        while (i < n && inner.charAt(i) != ',' && inner.charAt(i) != '}') {
          i++;
        }

        out.put(key, inner.substring(vStart, i).trim());
      }
    }
    return out;
  }
}
