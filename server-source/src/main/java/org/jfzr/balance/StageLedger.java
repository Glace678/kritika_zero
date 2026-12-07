package org.jfzr.balance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.launcher.ExperiencePolicy;

/** Sole owner of the per-claim audit. Call only within the caller's BEGIN IMMEDIATE. */
public final class StageLedger {
  private StageLedger() {}
  public record Wallet(long gold,long cash,long bound,long xp) {}
  public record Native(long xp,long gold,long netXp,long netGold) {}
  public static Native read(Connection c,String stage,String difficulty) throws SQLException {
    String sql="""
      SELECT s.ClearExp,s.ClearGold,d.StageClearBonus_ExpBonusRate,d.StageClearBonus_GoldBonusRate,d.Id
      FROM StageInfo s LEFT JOIN StageDifficultySettingInfo d ON d.Id=?
      WHERE s.Id=? ORDER BY CASE s.StageType WHEN 'STAGE' THEN 0 ELSE 1 END,s.row_id,d.row_id LIMIT 1
      """;
    try(var q=c.prepareStatement(sql)){
      q.setString(1,difficulty);q.setString(2,stage);
      try(var r=q.executeQuery()){
        if(!r.next())throw new SQLException("Unknown settlement stage: "+stage);
        long xp=r.getLong(1), gold=r.getLong(2);
        if(xp<0||gold<0)throw new SQLException("Negative stage base income");
        if(r.getString(5)==null&&(xp!=0||gold!=0))throw new SQLException("Missing difficulty bonus for "+stage+"/"+difficulty);
        return new Native(xp,gold,net(xp,r.getString(3)),net(gold,r.getString(4)));
      }
    }
  }
  public static long net(long base,String rate){
    var factor=BigDecimal.ONE.add(rate==null||rate.isBlank()?BigDecimal.ZERO:new BigDecimal(rate));
    if(base<0||factor.signum()<0)throw new IllegalArgumentException("Invalid clear bonus");
    return factor.multiply(BigDecimal.valueOf(base)).setScale(0,RoundingMode.DOWN).longValueExact();
  }
  public static Wallet wallet(Connection c,long role) throws SQLException {
    try(var q=c.prepareStatement("""
      SELECT ch.gold,a.cash_point,a.bound_cash_point,ch.exp+COALESCE((
      SELECT SUM(required_exp) FROM character_exp_curve WHERE level<ch.level),0)
      FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=?
      """)){
      q.setLong(1,role);try(var r=q.executeQuery()){
        if(!r.next())throw new SQLException("Unknown settlement owner");
        return new Wallet(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4));
      }
    }
  }
  public static void write(Connection c,long role,String run,Wallet before,Wallet after,Native n,
      long cardGold,long soloGold,long soloCash,long soloBound,long soloBridge) throws Exception {
    try(var s=c.createStatement()){
      s.execute("""
        CREATE TABLE IF NOT EXISTS p3_stage_ledger(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,asset TEXT NOT NULL,
        before_value INTEGER NOT NULL,stage_base INTEGER NOT NULL,difficulty_delta INTEGER NOT NULL,card_delta INTEGER NOT NULL,
        solo_delta INTEGER NOT NULL,cap_delta INTEGER NOT NULL,after_value INTEGER NOT NULL,
        PRIMARY KEY(character_id,run_id,asset),CHECK(before_value+stage_base+difficulty_delta+card_delta+solo_delta+cap_delta=after_value))""");
      s.execute("""
        CREATE TABLE IF NOT EXISTS p3_stage_posting(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,asset TEXT NOT NULL,
        account TEXT NOT NULL CHECK(account IN ('PLAYER','WORLD')),amount INTEGER NOT NULL,
        PRIMARY KEY(character_id,run_id,asset,account))""");
    }
    int launch=ExperiencePolicy.get(c);
    long ceiling;
    try(var s=c.createStatement();var r=s.executeQuery("""
      SELECT SUM(required_exp) FROM character_exp_curve WHERE level BETWEEN 1 AND
      (SELECT CAST(value AS INTEGER) FROM gameplay_setting WHERE key='progression.max_level')""")){
      if(!r.next()||r.getObject(1)==null)throw new SQLException("Missing XP ceiling");ceiling=r.getLong(1);
    }
    long full=Math.addExact(before.xp,Math.addExact(Math.multiplyExact(n.netXp,launch),soloBridge));
    row(c,role,run,"XP",before.xp,Math.multiplyExact(n.xp,launch),Math.multiplyExact(n.netXp-n.xp,launch),0,soloBridge,
      -Math.max(0L,full-ceiling),after.xp);
    row(c,role,run,"GOLD",before.gold,n.gold,n.netGold-n.gold,cardGold,soloGold,0,after.gold);
    row(c,role,run,"CASH",before.cash,0,0,0,soloCash,0,after.cash);
    row(c,role,run,"BOUND",before.bound,0,0,0,soloBound,0,after.bound);
  }
  private static void row(Connection c,long role,String run,String asset,long before,long base,long rate,long card,long solo,long cap,long actual) throws SQLException {
    if(Math.addExact(Math.addExact(Math.addExact(before,base),rate),Math.addExact(card,Math.addExact(solo,cap)))!=actual)
      throw new SQLException("Unbalanced settlement for "+asset);
    try(var q=c.prepareStatement("INSERT INTO p3_stage_ledger VALUES(?,?,?,?,?,?,?,?,?,?)")){
      q.setLong(1,role);q.setString(2,run);q.setString(3,asset);q.setLong(4,before);q.setLong(5,base);q.setLong(6,rate);
      q.setLong(7,card);q.setLong(8,solo);q.setLong(9,cap);q.setLong(10,actual);q.executeUpdate();
    }
    long delta=Math.subtractExact(actual,before);
    try(var q=c.prepareStatement("INSERT INTO p3_stage_posting VALUES(?,?,?,?,?)")){
      q.setLong(1,role);q.setString(2,run);q.setString(3,asset);q.setString(4,"PLAYER");q.setLong(5,delta);q.executeUpdate();
      q.setString(4,"WORLD");q.setLong(5,Math.negateExact(delta));q.executeUpdate();
    }
  }
}
