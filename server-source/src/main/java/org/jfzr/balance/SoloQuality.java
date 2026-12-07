package org.jfzr.balance;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;

public final class SoloQuality {
  private SoloQuality(){}
  public static void activate(Database db){
    try(var c=db.open();var q=c.prepareStatement("INSERT INTO solo_runtime_policy(id,enabled) VALUES(1,?) ON CONFLICT(id) DO UPDATE SET enabled=excluded.enabled")){
      q.setInt(1,db.solo().enabled()?1:0);q.executeUpdate();
      SoloProgressionPolicy.init(c,db.solo().enabled());
    }catch(SQLException e){throw new IllegalStateException("Cannot apply local balance profile",e);}
  }
  public static boolean active(Connection c)throws SQLException{
    // Legacy probes may open a pre-migration DB directly.
    try(var q=c.createStatement();var r=q.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='solo_runtime_policy'")){if(!r.next())return false;}
    try(var q=c.createStatement();var r=q.executeQuery("SELECT enabled FROM solo_runtime_policy WHERE id=1")){return r.next()&&r.getInt(1)==1;}
  }
  public static String effectiveMembership(Database db,long acct,String actual) {
    if(!db.solo().enabled())return actual;
    try(var c=db.open()){return effectiveMembership(c,db.solo(),acct,actual);}
    catch(SQLException e){throw new IllegalStateException("Cannot read earned membership",e);}
  }
  public static String effectiveMembership(Connection c,SoloBalance rules,long account,String actual)throws SQLException {
    if(!rules.enabled())return actual;
    try(var q=c.prepareStatement("SELECT 1 FROM game_character WHERE account_id=? AND level>=? AND delete_at IS NULL LIMIT 1")){
      q.setLong(1,account);q.setInt(2,rules.membershipLevel());try(var r=q.executeQuery()){if(!r.next())return actual;}
    }
    // A virtual entitlement, never overwrite a purchased expiry. Returning to vanilla restores it.
    var end=LocalDateTime.now().plusDays(31).withNano(0);var paid=FeaturePackets.parseExpire(actual);
    if(paid!=null && paid.isAfter(end))return actual;
    return end.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
  }
}
