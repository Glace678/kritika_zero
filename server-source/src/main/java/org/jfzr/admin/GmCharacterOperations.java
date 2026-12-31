// 【模块职责】处理已授权的角色字段、倍率设置和目录查询。
// 【上游入口与下游输出】现有 GM 路由先鉴权，再传入角色与配置对象。
// 【线程模型与不变量】读写沿用既有连接及结果发布顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查原有权限前置和配置落盘，不增加管理入口。
// Player fields, normal rate configuration and catalog reads. No external entry point is added.
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.sql.*;
import java.util.*;

final class GmCharacterOperations {
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(GmCharacterOperations.class);
  private final GmOperationServices services;

  GmCharacterOperations(GmOperationServices services) { this.services = services; }

  private record CharacterSnapshot(
      Map<String, Object> fields, boolean hasVipTable, long vipBefore) {}

  private record CharacterFields(long level, long exp, long gold, long cash, long vip) {}

  private record EditOutcome(Map<String, Object> response, int deniedStatus, String errorCode) {}

  List<Map<String, Object>> searchCatalog(String query) throws Exception {
    String currentText = query == null ? "" : query.strip();
    check(currentText.length() <= 60, "search_too_long");
    return services.sql().read(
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

  private record RateUpdateResult(double before, Map<String, Double> snapshot, long auditId) {}

  Map<String, Object> updateRate(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    String key = text(args, "key", 32);
    if (ServerTuning.isSecurityPolicyKey(key)
        && (user == null || user.role() != AdminAuth.Role.SUPER_ADMIN)) {
      String actor = user == null ? "unknown" : user.user();
      AdminAuth.Role role = user == null ? AdminAuth.Role.VIEWER : user.role();
      log.warn(
          "Denied FairPlay security policy rate update: actor={} role={} key={} reason=super_admin_required",
          actor,
          role,
          key);
      AdminAuth.Login auditActor =
          user != null ? user : new AdminAuth.Login(actor, role, "", now(), "unknown");
      services.sql().write(
          true,
          connection -> {
            GmDataOperations.ensureSchema(connection);
            return services.audit().append(
                connection,
                auditActor,
                "gm_denied",
                key,
                Map.of("key", key, "role", role.name()),
                Map.of("action", "rates", "key", key, "reason", "super_admin_required"),
                null);
          });
      throw new AdminAuth.Denied(403);
    }
    double value = Double.parseDouble(args.getOrDefault("value", "NaN"));
    String tok = "rb_rate_" + AdminAuth.random(12);
    RateUpdateResult result =
        services.sql().write(
            true,
            connection -> {
              GmDataOperations.ensureSchema(connection);
              ServerTuning.validateSingleValue(key, value);
              Map<String, Double> current = ServerTuning.snapshotInTx(connection);
              double before = current.getOrDefault(key, ServerTuning.DEFAULT.get(key));
              Map<String, Double> next = new LinkedHashMap<>(current);
              next.put(key, value);
              ServerTuning.validateSnapshot(next);
              update(
                  connection,
                  "INSERT INTO p9_server_live_config(key,value,updated_at,updated_by) VALUES(?,?,?,?) "
                      + "ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at,"
                      + "updated_by=excluded.updated_by",
                  key,
                  value,
                  now(),
                  user.user());
              long auditId =
                  services.audit().append(
                      connection,
                      user,
                      "rates",
                      key,
                      Map.of("key", key, "value", before),
                      Map.of("key", key, "value", value),
                      tok);
              return new RateUpdateResult(before, Map.copyOf(next), auditId);
            },
            updated -> services.tuning().replaceSnapshot(updated.snapshot()));
    return Map.of(
        "ok",
        true,
        "action",
        "rates",
        "key",
        key,
        "before",
        result.before(),
        "value",
        value,
        "auditId",
        result.auditId(),
        "rollbackToken",
        tok);
  }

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

  // Bound-check only supplied fields. Preserve the complete numeric range of untouched values.
  private static CharacterFields requestedFields(
      Map<String, String> args, Map<String, Object> before, long vipBefore) {
    long level =
        args.get("level") != null && !args.get("level").isBlank()
            ? number(args, "level", 1, Integer.MAX_VALUE)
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

  private static void validateRequestedLevel(Connection connection, long level) throws Exception {
    boolean hasSettingTable =
        scalar(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='gameplay_setting'")
            > 0;
    check(hasSettingTable, "level_cap_unavailable");
    var settingRows =
        rows(connection, "SELECT value FROM gameplay_setting WHERE key='progression.max_level'");
    check(
        !settingRows.isEmpty() && settingRows.getFirst().get("value") != null,
        "level_cap_unavailable");
    int maxLevel;
    try {
      maxLevel = Integer.parseInt(String.valueOf(settingRows.getFirst().get("value")).strip());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("level_cap_unavailable", ex);
    }
    check(maxLevel > 0, "level_cap_unavailable");
    check(level >= 1 && level <= maxLevel, "level_exceeds_max");
    boolean hasCurveTable =
        scalar(
                connection,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='character_exp_curve'")
            > 0;
    check(hasCurveTable, "level_curve_missing");
    long curveCount =
        scalar(
            connection,
            "SELECT COUNT(*) FROM character_exp_curve WHERE level=? AND required_exp > 0",
            level);
    check(curveCount == 1, "level_curve_missing");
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

  private static Map<String, Object> applyCharacterUpdates(
      Connection connection,
      Map<String, String> args,
      long charId,
      long accId,
      boolean hasVipTable,
      CharacterFields values)
      throws SQLException {
    check(
        update(
                connection,
                "UPDATE game_character SET level=?,exp=?,gold=? WHERE id=?",
                values.level(),
                values.exp(),
                values.gold(),
                charId)
            == 1,
        "character_update_failed");
    check(
        update(connection, "UPDATE account SET cash_point=? WHERE id=?", values.cash(), accId)
            == 1,
        "account_not_found");
    if (hasVipTable && args.containsKey("vip_step") && !args.get("vip_step").isBlank()) {
      int updatedVip =
          update(
              connection,
              "UPDATE character_vip SET vip_step=? WHERE character_id=?",
              values.vip(),
              charId);
      if (updatedVip == 0) {
        update(
            connection,
            "INSERT INTO character_vip(character_id,vip_step) VALUES(?,?)",
            charId,
            values.vip());
      }
    }
    var after = new LinkedHashMap<String, Object>();
    after.put("id", charId);
    after.put("account_id", accId);
    after.put("level", values.level());
    after.put("exp", values.exp());
    after.put("gold", values.gold());
    after.put("cash_point", values.cash());
    if (hasVipTable) {
      after.put("vip_step", values.vip());
    }
    return after;
  }

  private EditOutcome denyEditCharacter(
      Connection connection,
      AdminAuth.Login user,
      long charId,
      int status,
      String errorCode,
      Map<String, Object> after)
      throws Exception {
    services.audit().append(
        connection, user, "edit_character_denied", "char:" + charId, Map.of(), after, null);
    return new EditOutcome(null, status, errorCode);
  }

  private static String checkEditQuota(
      Connection connection,
      AdminAuth.Login user,
      long addGoldDelta,
      long addCashDelta,
      long nowSec)
      throws SQLException {
    long windowStartSec = nowSec - GmCharacterEditQuota.WINDOW_SECONDS;
    String actorKey = GmCharacterEditQuota.actorKey(user);
    var usageRows =
        rows(
            connection,
            "SELECT COUNT(*) AS used_requests,"
                + " COALESCE(SUM(gold_delta), 0) AS used_gold_delta,"
                + " COALESCE(SUM(cash_delta), 0) AS used_cash_delta"
                + " FROM p9_gm_character_edit_quota"
                + " WHERE actor = ? AND at_sec >= ?",
            actorKey,
            windowStartSec);
    if (usageRows.isEmpty()) {
      return GmCharacterEditQuota.checkRejection(user, 0L, 0L, 0L, addGoldDelta, addCashDelta);
    }
    var row = usageRows.getFirst();
    long usedRequests = ((Number) row.get("used_requests")).longValue();
    long usedGoldDelta = ((Number) row.get("used_gold_delta")).longValue();
    long usedCashDelta = ((Number) row.get("used_cash_delta")).longValue();
    return GmCharacterEditQuota.checkRejection(
        user, usedRequests, usedGoldDelta, usedCashDelta, addGoldDelta, addCashDelta);
  }

  private static void recordEditQuota(
      Connection connection,
      AdminAuth.Login user,
      long goldDelta,
      long cashDelta,
      long nowSec)
      throws SQLException {
    long windowStartSec = nowSec - GmCharacterEditQuota.WINDOW_SECONDS;
    String actorKey = GmCharacterEditQuota.actorKey(user);
    update(
        connection,
        "DELETE FROM p9_gm_character_edit_quota WHERE at_sec < ?",
        windowStartSec);
    update(
        connection,
        "INSERT INTO p9_gm_character_edit_quota(actor, at_sec, gold_delta, cash_delta)"
            + " VALUES(?,?,?,?)",
        actorKey,
        nowSec,
        goldDelta,
        cashDelta);
  }

  private EditOutcome commitEditCharacter(
      Connection connection,
      AdminAuth.Login user,
      Map<String, String> args,
      long charId,
      String tok)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    if (user.role() != AdminAuth.Role.SUPER_ADMIN
        && GmEnforcementGuards.isProtectedCharacter(connection, services.sessions(), charId)) {
      return denyEditCharacter(
          connection,
          user,
          charId,
          403,
          "protected_super_admin_target",
          Map.of("denied", true, "reason", "protected_super_admin_target"));
    }
    var snapshot = characterSnapshot(connection, charId);
    var before = snapshot.fields();
    var values = requestedFields(args, before, snapshot.vipBefore());
    if (args.get("level") != null && !args.get("level").isBlank()) {
      validateRequestedLevel(connection, values.level());
    }
    long goldDelta = Math.abs(values.gold() - ((Number) before.get("gold")).longValue());
    long cashDelta = Math.abs(values.cash() - ((Number) before.get("cash_point")).longValue());
    long nowSec = now();
    String quotaReason = checkEditQuota(connection, user, goldDelta, cashDelta, nowSec);
    if (quotaReason != null) {
      return denyEditCharacter(
          connection,
          user,
          charId,
          400,
          "edit_quota_exceeded",
          Map.of(
              "error", "edit_quota_exceeded",
              "reason", quotaReason,
              "goldDelta", goldDelta,
              "cashDelta", cashDelta));
    }
    Object rawAccId = before.get("account_id");
    check(rawAccId instanceof Number, "account_not_found");
    long accId = ((Number) rawAccId).longValue();
    var after =
        applyCharacterUpdates(connection, args, charId, accId, snapshot.hasVipTable(), values);
    long auditId =
        services.audit().append(
            connection, user, "edit_character", "char:" + charId, before, after, tok);
    recordEditQuota(connection, user, goldDelta, cashDelta, nowSec);
    return new EditOutcome(characterResponse(after, auditId, tok), 0, null);
  }

  Map<String, Object> editCharacter(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long charId = number(args, "id", 1, Integer.MAX_VALUE);
    String tok = "rb_char_" + AdminAuth.random(12);
    EditOutcome outcome =
        services.sql().write(
            true, connection -> commitEditCharacter(connection, user, args, charId, tok));
    if (outcome.deniedStatus() == 403) {
      throw new AdminAuth.Denied(403);
    }
    if (outcome.errorCode() != null) {
      throw new IllegalArgumentException(outcome.errorCode());
    }
    return outcome.response();
  }
}
