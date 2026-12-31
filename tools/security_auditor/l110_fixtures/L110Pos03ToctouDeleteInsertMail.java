package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 正样本 03：无事务保护下连续执行 DELETE 与 INSERT 邮件记录。 */
public final class L110Pos03ToctouDeleteInsertMail {
  public void replaceMailUnprotected(Database db, long charId, long mailId, String title) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement del = conn.prepareStatement("DELETE FROM character_mail WHERE id=? AND character_id=?")) {
        del.setLong(1, mailId);
        del.setLong(2, charId);
        del.executeUpdate();
      }
      try (PreparedStatement ins = conn.prepareStatement(
          "INSERT INTO character_mail(id, character_id, title, gold) VALUES(?,?,?,0)")) {
        ins.setLong(1, mailId);
        ins.setLong(2, charId);
        ins.setString(3, title);
        ins.executeUpdate();
      }
    }
  }
}
