package org.jfzr.data.dao;

import java.sql.SQLException;
import org.jfzr.data.Database;

/** An exact death ordinal can debit a character only once, including duplicate packets. */
public final class ReviveDao {
  private final Database db;
  public ReviveDao(Database database){db=database;}
  public record Receipt(boolean allowed,int freeLeft,int daily,int owned){}
  public Receipt claim(long id,String run,long death) {
    if(id<1||run==null||run.isBlank()||death<1)return new Receipt(false,0,0,0);
    try(var c=db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try{
        int freeTotal=db.solo().enabled()?2:0;
        int freeUsed=0,daily=0,owned=0;
        try(var q=c.prepareStatement("SELECT count(*) FROM solo_revive_history WHERE character_id=? AND run_id=? AND source='RUN_ALLOWANCE'")){
          q.setLong(1,id);q.setString(2,run);try(var r=q.executeQuery()){if(r.next())freeUsed=r.getInt(1);}
        }
        try(var q=c.prepareStatement("SELECT revive_stone_daily,revive_stone FROM game_character WHERE id=?")){
          q.setLong(1,id);try(var r=q.executeQuery()){if(!r.next())throw new IllegalStateException("Unknown revive owner");daily=r.getInt(1);owned=r.getInt(2);}
        }
        String source=freeUsed<freeTotal?"RUN_ALLOWANCE":daily>0?"DAILY":owned>0?"OWNED":"";
        if(source.isEmpty()){tx.execute("ROLLBACK");return new Receipt(false,0,daily,owned);}
        try(var q=c.prepareStatement("INSERT OR IGNORE INTO solo_revive_history(character_id,run_id,death_ordinal,source) VALUES(?,?,?,?)")){
          q.setLong(1,id);q.setString(2,run);q.setLong(3,death);q.setString(4,source);
          if(q.executeUpdate()!=1){tx.execute("ROLLBACK");return new Receipt(false,Math.max(0,freeTotal-freeUsed),daily,owned);}
        }
        if(source.equals("RUN_ALLOWANCE")){freeUsed++;} else {
          boolean d=source.equals("DAILY");String col=d?"revive_stone_daily":"revive_stone";
          try(var q=c.prepareStatement("UPDATE game_character SET "+col+"="+col+"-1 WHERE id=? AND "+col+">0")){
            q.setLong(1,id);if(q.executeUpdate()!=1)throw new IllegalStateException("Revive inventory changed");
          }
          if(d)daily--;else owned--;
        }
        tx.execute("COMMIT");
        return new Receipt(true,Math.max(0,freeTotal-freeUsed),daily,owned);
      }catch(Exception e){tx.execute("ROLLBACK");throw e;}
    }catch(SQLException e){throw new IllegalStateException("Revive transaction failed",e);}
  }
}
