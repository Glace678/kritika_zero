package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterDao {
  private static final Logger log = LoggerFactory.getLogger(CharacterDao.class);
  private final Database db;
  public static final int DELETE_GRACE_HOURS = 72;
  public static final int MAX_ROLE_PER_ACCOUNT = 8;

  public CharacterDao(Database var1) {
    this.db = var1;
  }

  public List<CharacterDao.Character> listByLogin(String var1) {
    ArrayList var2 = new ArrayList();

    try {
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? ORDER BY ch.slot_index"
        );
      ) {
        var4.setString(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          while (var5.next()) {
            var2.add(read(var5));
          }
        }
      }

      return var2;
    } catch (Exception var14) {
      throw new IllegalStateException("\u6309\u767b\u5f55\u540d\u67e5\u89d2\u8272\u5931\u8d25: " + var1, var14);
    }
  }

  public CharacterDao.Character findByLoginAndName(String var1, String var2) {
    for (CharacterDao.Character var4 : this.listByLogin(var1)) {
      if (var4.name().equals(var2)) {
        return var4;
      }
    }

    return null;
  }

  public List<CharacterDao.Character> listByAccount(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT id, account_id, slot_index, name, class_id, level, exp, gold, dia, part_head, part_upper, part_lower, part_hand, part_foot, part_face, part_eye, color_head, color_upper, color_lower, color_hand, color_foot, color_face, color_eye FROM game_character WHERE account_id = ? ORDER BY slot_index"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(read(var6));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u67e5\u8be2\u89d2\u8272\u5931\u8d25: " + var1, var15);
    }
  }

  private static CharacterDao.Character read(ResultSet var0) throws Exception {
    int[] var1 = new int[7];
    int[] var2 = new int[7];

    for (int var3 = 0; var3 < 7; var3++) {
      var1[var3] = var0.getInt(10 + var3);
    }

    for (int var4 = 0; var4 < 7; var4++) {
      var2[var4] = var0.getInt(17 + var4);
    }

    return new CharacterDao.Character(
      var0.getLong(1),
      var0.getLong(2),
      var0.getInt(3),
      var0.getString(4),
      var0.getInt(5),
      var0.getInt(6),
      var0.getLong(7),
      var0.getLong(8),
      var0.getLong(9),
      var1,
      var2
    );
  }

  public CharacterDao.Character create(long var1, int var3, String var4, int var5) {
    String var6 = LocalDateTime.now().toString();

    try {
      try (
        Connection var7 = this.db.open();
        PreparedStatement var8 = var7.prepareStatement(
          "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia, created_at, updated_at) VALUES(?,?,?,?,1,0,0,0,?,?)", 1
        );
      ) {
        var8.setLong(1, var1);
        var8.setInt(2, var3);
        var8.setString(3, var4);
        var8.setInt(4, var5);
        var8.setString(5, var6);
        var8.setString(6, var6);
        var8.executeUpdate();

        try (ResultSet var9 = var8.getGeneratedKeys()) {
          if (var9.next()) {
            return this.findById(var9.getLong(1));
          }
        }
      }

      return null;
    } catch (Exception var18) {
      log.warn("\u521b\u5efa\u89d2\u8272\u843d\u5e93\u5931\u8d25 account_id={} slot={} name='{}': {}", new Object[]{var1, var3, var4, var18.toString()});
      return null;
    }
  }

  public CharacterDao.Character findById(long var1) {
    try {
      CharacterDao.Character var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch WHERE ch.id = ? LIMIT 1"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? read(var5) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u6309 id \u67e5\u89d2\u8272\u5931\u8d25: " + var1, var14);
    }
  }

  public int countVisible(String var1) {
    try {
      int var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT COUNT(*) FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.delete_at IS NULL"
        );
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? var4.getInt(1) : 0;
        }
      }

      return var5;
    } catch (Exception var13) {
      throw new IllegalStateException("\u7edf\u8ba1\u89d2\u8272\u6570\u5931\u8d25: " + var1, var13);
    }
  }

  public CharacterDao.Character findByName(String var1, String var2) {
    try {
      CharacterDao.Character var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.id, ch.account_id, ch.slot_index, ch.name, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia, ch.part_head, ch.part_upper, ch.part_lower, ch.part_hand, ch.part_foot, ch.part_face, ch.part_eye, ch.color_head, ch.color_upper, ch.color_lower, ch.color_hand, ch.color_foot, ch.color_face, ch.color_eye FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.name = ? LIMIT 1"
        );
      ) {
        var4.setString(1, var1);
        var4.setString(2, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? read(var5) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u6309\u540d\u67e5\u89d2\u8272\u5931\u8d25: " + var2, var14);
    }
  }

  public long deleteRemainingSeconds(String var1, String var2) {
    try {
      long var7;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.delete_at FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.name = ? LIMIT 1"
        );
      ) {
        var4.setString(1, var1);
        var4.setString(2, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return 0L;
          }

          String var6 = var5.getString(1);
          if (var6 != null && !var6.isBlank()) {
            LocalDateTime var20 = LocalDateTime.parse(var6);
            long var8 = Duration.between(LocalDateTime.now(), var20).getSeconds();
            return Math.max(0L, var8);
          }

          var7 = 0L;
        }
      }

      return var7;
    } catch (Exception var18) {
      return 0L;
    }
  }

  public boolean isDeleteExpired(String var1, String var2) {
    try {
      boolean var7;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT ch.delete_at FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.name = ? LIMIT 1"
        );
      ) {
        var4.setString(1, var1);
        var4.setString(2, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return false;
          }

          String var6 = var5.getString(1);
          if (var6 != null && !var6.isBlank()) {
            return !LocalDateTime.parse(var6).isAfter(LocalDateTime.now());
          }

          var7 = false;
        }
      }

      return var7;
    } catch (Exception var14) {
      return false;
    }
  }

  public boolean isDeletePending(String var1, String var2) {
    return this.deleteRemainingSeconds(var1, var2) > 0L;
  }

  public boolean markDeleted(String var1, String var2) {
    try {
      boolean var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "UPDATE game_character SET delete_at = ?, updated_at = ? WHERE id IN (SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.name = ?)"
        );
      ) {
        String var5 = LocalDateTime.now().toString();
        var4.setString(1, LocalDateTime.now().plusHours(72L).toString());
        var4.setString(2, var5);
        var4.setString(3, var1);
        var4.setString(4, var2);
        var6 = var4.executeUpdate() > 0;
      }

      return var6;
    } catch (Exception var11) {
      throw new IllegalStateException("\u6807\u8bb0\u5220\u9664\u5931\u8d25: " + var2, var11);
    }
  }

  public boolean restore(String var1, String var2) {
    try {
      boolean var5;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "UPDATE game_character SET delete_at = NULL, updated_at = ? WHERE id IN (SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE a.login = ? AND ch.name = ?)"
        );
      ) {
        var4.setString(1, LocalDateTime.now().toString());
        var4.setString(2, var1);
        var4.setString(3, var2);
        var5 = var4.executeUpdate() > 0;
      }

      return var5;
    } catch (Exception var11) {
      throw new IllegalStateException("\u64a4\u9500\u5220\u9664\u5931\u8d25: " + var2, var11);
    }
  }

  public int nextFreeSlot(String var1) {
    boolean[] var2 = new boolean[8];

    for (CharacterDao.Character var4 : this.listByLogin(var1)) {
      if (var4.slot() >= 0 && var4.slot() < var2.length) {
        var2[var4.slot()] = true;
      }
    }

    for (int var5 = 0; var5 < var2.length; var5++) {
      if (!var2[var5]) {
        return var5;
      }
    }

    return -1;
  }

  public void updateGender(long var1, int var3) {
    try (
      Connection var4 = this.db.open();
      PreparedStatement var5 = var4.prepareStatement("UPDATE game_character SET gender = ? WHERE id = ?");
    ) {
      var5.setInt(1, var3);
      var5.setLong(2, var1);
      var5.executeUpdate();
    } catch (Exception var12) {
      log.warn("\u66f4\u65b0\u6027\u522b\u5931\u8d25 id={}: {}", var1, var12.toString());
    }
  }

  public boolean nameExists(String var1, String var2) {
    return this.findByName(var1, var2) != null;
  }

  public CharacterDao.Character create(String var1, int var2, String var3, int var4, int var5, int[] var6, int[] var7) {
    Long var8 = null;

    try (
      Connection var9 = this.db.open();
      PreparedStatement var10 = var9.prepareStatement("SELECT id FROM account WHERE login = ? LIMIT 1");
    ) {
      var10.setString(1, var1);

      try (ResultSet var11 = var10.executeQuery()) {
        if (var11.next()) {
          var8 = var11.getLong(1);
        }
      }
    } catch (Exception var25) {
      throw new IllegalStateException("\u67e5\u8d26\u53f7\u5931\u8d25: " + var1, var25);
    }

    if (var8 == null) {
      return null;
    } else {
      CharacterDao.Character var26 = this.create(var8, var2, var3, var4);
      if (var26 == null) {
        return null;
      } else {
        try (
          Connection var27 = this.db.open();
          PreparedStatement var28 = var27.prepareStatement(
            "UPDATE game_character SET part_head=?, part_upper=?, part_lower=?, part_hand=?, part_foot=?, part_face=?, part_eye=?, color_head=?, color_upper=?, color_lower=?, color_hand=?, color_foot=?, color_face=?, color_eye=?, level=? WHERE id=?"
          );
        ) {
          for (int var12 = 0; var12 < 7; var12++) {
            var28.setInt(1 + var12, var6 != null && var12 < var6.length ? var6[var12] : 0);
          }

          for (int var29 = 0; var29 < 7; var29++) {
            var28.setInt(8 + var29, var7 != null && var29 < var7.length ? var7[var29] : 0);
          }

          var28.setInt(15, var5 > 0 ? var5 : 1);
          var28.setLong(16, var26.id());
          var28.executeUpdate();
        } catch (Exception var22) {
          throw new IllegalStateException("\u56de\u586b\u5916\u89c2\u5931\u8d25: " + var3, var22);
        }

        return this.findById(var26.id());
      }
    }
  }

  public static record Character(
    long id, long accountId, int slot, String name, int classId, int level, long exp, long gold, long dia, int[] partHash, int[] partColor
  ) {
    public static final String[] SLOTS = new String[]{"head", "upper", "lower", "hand", "foot", "face", "eye"};

    public boolean hasAppearance() {
      if (this.partHash == null) {
        return false;
      } else {
        for (int var4 : this.partHash) {
          if (var4 != 0) {
            return true;
          }
        }

        return false;
      }
    }
  }
}
