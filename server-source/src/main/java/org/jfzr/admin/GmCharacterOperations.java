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
              Map<String, Double> current = services.tuning().snapshot();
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

  Map<String, Object> editCharacter(AdminAuth.Login user, Map<String, String> args)
      throws Exception {
    long charId = number(args, "id", 1, Integer.MAX_VALUE);
    String tok = "rb_char_" + AdminAuth.random(12);
    Map<String, Object> response =
        services.sql().write(
            true,
            connection -> persistCharacterEdit(connection, user, args, charId, tok));
    if (response == null) {
      throw new AdminAuth.Denied(403);
    }
    return response;
  }

  private Map<String, Object> persistCharacterEdit(
      Connection connection,
      AdminAuth.Login user,
      Map<String, String> args,
      long charId,
      String tok)
      throws Exception {
    GmDataOperations.ensureSchema(connection);
    if (user.role() != AdminAuth.Role.SUPER_ADMIN
        && GmEnforcementGuards.isProtectedCharacter(connection, services.sessions(), charId)) {
      services.audit().append(
          connection,
          user,
          "gm_denied",
          "char:" + charId,
          Map.of("id", charId, "role", user.role().name()),
          Map.of(
              "action",
              "edit_character",
              "denied",
              true,
              "reason",
              "protected_super_admin_target"),
          null);
      return null;
    }
    var snapshot = characterSnapshot(connection, charId);
    var before = snapshot.fields();
    var values = requestedFields(args, before, snapshot.vipBefore());
    long accId =
        applyCharacterUpdates(connection, charId, before, values, snapshot.hasVipTable(), args);
    var after = characterAfterState(charId, accId, values, snapshot.hasVipTable());
    long auditId =
        services.audit().append(
            connection, user, "edit_character", "char:" + charId, before, after, tok);
    return characterResponse(after, auditId, tok);
  }

  private static long applyCharacterUpdates(
      Connection connection,
      long charId,
      Map<String, Object> before,
      CharacterFields values,
      boolean hasVipTable,
      Map<String, String> args)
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
    Object rawAccId = before.get("account_id");
    check(rawAccId instanceof Number, "account_not_found");
    long accId = ((Number) rawAccId).longValue();
    check(
        update(connection, "UPDATE account SET cash_point=? WHERE id=?", values.cash(), accId)
            == 1,
        "account_not_found");
    if (hasVipTable && args.containsKey("vip_step") && !args.get("vip_step").isBlank()) {
      int updated =
          update(
              connection,
              "UPDATE character_vip SET vip_step=? WHERE character_id=?",
              values.vip(),
              charId);
      if (updated == 0) {
        update(
            connection,
            "INSERT INTO character_vip(character_id,vip_step) VALUES(?,?)",
            charId,
            values.vip());
      }
    }
    return accId;
  }

  private static Map<String, Object> characterAfterState(
      long charId, long accId, CharacterFields values, boolean hasVipTable) {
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
}
