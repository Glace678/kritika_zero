/* 【模块职责】只用已提交的原版任务收据重建丢失的旧完成快照。
 * 【上游入口与下游输出】首次普通 ActorsLoaded 在可接取任务扫描前调用，最多补一条原有事实。
 * 【线程模型与不变量】先只读鉴别；SQLite 即时写事务内重验同一角色、原始规则、收据与空缺。
 * 【安全修改指南】未核准任务、奖励变化、收据冲突一律不修；不得发奖或按客户端声明补历史。
 */

package org.jfzr.world.quest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.HexFormat;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.feature.WriteTxn;

public final class QuestHistoryRepair {
  private static final String QUEST = "Jem_Guide_001";
  private static final String SOURCE = "Quest/Quest_CN.xml";
  private static final String ROOT_DIGEST = "1de3b5b426b6fcb88ab55afd6f66f94c7700294206ba6a7ca118af7588a1b5ae";
  private static final DateTimeFormatter SQLITE_UTC = DateTimeFormatter
      .ofPattern("uuuu-MM-dd HH:mm:ss")
      .withResolverStyle(ResolverStyle.STRICT);

  private record Proof(String accepted, String completed) {}

  private QuestHistoryRepair() {}

  public static boolean restoreCommitted(Database database, int owner, long account, String login)
      throws Exception {
    if (!database.solo().enabled() || owner <= 0 || account <= 0 || login == null || login.isBlank()) {
      return false;
    }
    try (var db = database.open()) {
      if (proof(db, owner, account, login) == null) {
        return false;
      }
      try (var write = new WriteTxn(db)) {
        Proof confirmed = proof(db, owner, account, login);
        if (confirmed == null) {
          return false;
        }
        insertHistory(db, owner, confirmed);
        write.commit();
        return true;
      }
    }
  }

  private static Proof proof(Connection db, int owner, long account, String login) throws Exception {
    Proof receipt = pairedReceipts(db, owner, account, login);
    if (receipt == null || !originalRule(db)) {
      return null;
    }
    return receipt;
  }

  private static Proof pairedReceipts(Connection db, int owner, long account, String login) throws SQLException {
    String sql = """
        SELECT e.event,e.cycle,e.selected_item,e.created_at
        FROM character_quest_reward_event e
        JOIN game_character ch ON ch.id=e.character_id
        JOIN account a ON a.id=ch.account_id
        WHERE e.character_id=? AND ch.account_id=? AND a.login=? AND a.banned=0 AND e.quest_id=?
          AND NOT EXISTS(SELECT 1 FROM character_quest_history h
                         WHERE h.character_id=e.character_id AND h.quest_id=e.quest_id)
          AND NOT EXISTS(SELECT 1 FROM character_quest q
                         WHERE q.character_id=e.character_id AND q.quest_id=e.quest_id)
          AND NOT EXISTS(SELECT 1 FROM character_quest_objective o
                         WHERE o.character_id=e.character_id AND o.quest_id=e.quest_id)
          AND NOT EXISTS(SELECT 1 FROM character_quest_counter c
                         WHERE c.character_id=e.character_id AND c.quest_id=e.quest_id)
        ORDER BY e.event,e.cycle LIMIT 3
        """;
    try (var lookup = db.prepareStatement(sql)) {
      lookup.setInt(1, owner);
      lookup.setLong(2, account);
      lookup.setString(3, login);
      lookup.setString(4, QUEST);
      try (var rows = lookup.executeQuery()) {
        String accepted = readReceipt(rows, "ACCEPT");
        String completed = readReceipt(rows, "COMPLETE");
        if (accepted == null || completed == null || rows.next() || !ordered(accepted, completed)) {
          return null;
        }
        return new Proof(accepted, completed);
      }
    }
  }

  private static String readReceipt(java.sql.ResultSet rows, String type) throws SQLException {
    if (!rows.next() || !type.equals(rows.getString(1)) || !"once".equals(rows.getString(2))
        || !"".equals(rows.getString(3))) {
      return null;
    }
    return rows.getString(4);
  }

  private static boolean ordered(String accepted, String completed) {
    try {
      return !LocalDateTime.parse(completed, SQLITE_UTC).isBefore(LocalDateTime.parse(accepted, SQLITE_UTC));
    } catch (DateTimeParseException malformed) {
      return false;
    }
  }

  private static boolean originalRule(Connection db) throws Exception {
    String sql = """
        SELECT r.definition_xml FROM quest_rule_definition r
        JOIN Quest q ON q.Id=r.quest_id
        WHERE r.quest_id=? AND r.category='SIDE' AND r.level=1 AND q.Category='SIDE'
          AND CAST(q.Level AS INTEGER)=1 AND q.src_file=? AND r.source IN (?, 'Quest_CN.xml')
          AND length(r.definition_xml) BETWEEN 1 AND 8192
          AND EXISTS(SELECT 1 FROM quest_reward_by_level
                     WHERE level=1 AND exp=0 AND gold=0 AND source='QuestRewardByLevel.xml')
        LIMIT 2
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, QUEST);
      query.setString(2, SOURCE);
      query.setString(3, SOURCE);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String document = rows.getString(1);
        return !rows.next() && exactDefinition(document);
      }
    }
  }

  private static boolean exactDefinition(String document) throws Exception {
    QuestRulesDao.Value root;
    try {
      root = QuestRulesDao.parse(document);
    } catch (Exception malformed) {
      // Log only the cause type: a diagnostic should never include a saved quest document.
      System.getLogger(QuestHistoryRepair.class.getName()).log(System.Logger.Level.DEBUG,
          "Skipped unreadable quest history definition ({0})", malformed.getClass().getSimpleName());
      return false;
    }
    var digest = MessageDigest.getInstance("SHA-256");
    addNode(digest, root);
    return ROOT_DIGEST.equals(HexFormat.of().formatHex(digest.digest()));
  }

  private static void addNode(MessageDigest digest, QuestRulesDao.Value node) {
    addText(digest, node.name());
    addText(digest, node.type());
    addText(digest, node.text());
    addLength(digest, node.children().size());
    for (var child : node.children()) {
      addNode(digest, child);
    }
  }

  private static void addText(MessageDigest digest, String text) {
    byte[] value = text.getBytes(StandardCharsets.UTF_8);
    addLength(digest, value.length);
    digest.update(value);
  }

  private static void addLength(MessageDigest digest, int length) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(length).array());
  }

  private static void insertHistory(Connection db, int owner, Proof proof) throws SQLException {
    String sql = """
        INSERT INTO character_quest_history(character_id,quest_id,state,reward,
          accepted_at,completed_at,submitted_at,archived_at,source,quest_type)
        VALUES(?,?,'COMPLETED','',?,?,?,?,'verified-quest-receipt',
               (SELECT zh FROM quest_category_zh WHERE category='SIDE'))
        """;
    try (var write = db.prepareStatement(sql)) {
      write.setInt(1, owner);
      write.setString(2, QUEST);
      write.setString(3, proof.accepted());
      for (int index = 4; index <= 6; index++) {
        write.setString(index, proof.completed());
      }
      if (write.executeUpdate() != 1) {
        throw new SQLException("Unable to rehydrate committed quest history");
      }
    }
  }
}
