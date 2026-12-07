package org.jfzr.combat;

import java.sql.*;
import java.time.LocalDateTime;
import java.nio.file.Path;
import java.util.*;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

/** StageInfo describes the tower as NO_REWARD. Its terminal award is instead named in
 * the CN floor's RewardId -> RewardTable; never roll an unrelated chapter reward rule. */
final class TowerSettlement {
    record Reward(String item,int count){}
    private TowerSettlement(){}
    static void prepare(GameContext ctx,Session s,String id,List<Reward> items,int level){
        if(items==null||items.isEmpty()||items.size()>16||s.dungeonRunId()==null
            ||!ChaosTower.ID.equals(s.currentStage())||!s.stageRoom().combat().settlementDone())
            throw new IllegalStateException("Tower settlement requires earned floor and configured rewards");
        var db=ctx.database();String difficulty=ctx.stageLicenses().difficulty(s.dungeonDifficulty());
        long elapsed=s.dungeonRunStartedAtMillis()>0?Math.max(0L,System.currentTimeMillis()-s.dungeonRunStartedAtMillis()):0L;
        RunMetrics.Snapshot metrics=db.solo().enabled()
            ?s.stageRoom().metrics().snapshot(
                RunMetrics.Weights.load(Path.of(ctx.config().effectiveResourceRoot())),
                elapsed,
                org.jfzr.balance.SoloLootPolicy.difficulty(difficulty)):null;
        String rank=metrics==null?new StageSettlementDao(db).defaultRank():metrics.nativeRank();
        int owner=s.characterId();String run=s.dungeonRunId();final int cards=4;
        try(Connection c=db.open();Statement tx=c.createStatement()){
            tx.execute("PRAGMA busy_timeout=5000");tx.execute("BEGIN IMMEDIATE");
            try{
                try(PreparedStatement q=c.prepareStatement("SELECT stage_id,difficulty,rule_id FROM stage_settlement_run WHERE character_id=? AND run_id=?")){
                    q.setInt(1,owner);q.setString(2,run);try(var rs=q.executeQuery()){
                        if(rs.next()){
                            if(!ChaosTower.ID.equals(rs.getString(1))||!difficulty.equals(rs.getString(2))||!id.equals(rs.getString(3)))
                                throw new IllegalStateException("Tower settlement identity conflict");
                            tx.execute("COMMIT");return;
                        }
                    }
                }
                boolean vip;
                try(var q=c.prepareStatement("SELECT ch.account_id,v.membership_expire FROM game_character ch LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")){
                    q.setInt(1,owner);try(var rs=q.executeQuery()){if(!rs.next())throw new IllegalStateException("Unknown tower owner");
                        var end=FeaturePackets.parseExpire(SoloQuality.effectiveMembership(c,db.solo(),rs.getLong(1),rs.getString(2)));
                        vip=end!=null&&end.isAfter(LocalDateTime.now());}
                }
                try(var q=c.prepareStatement("INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)")){
                    q.setInt(1,owner);q.setString(2,run);q.setString(3,ChaosTower.ID);q.setString(4,difficulty);q.setString(5,rank);
                    q.setString(6,id);q.setInt(7,level);q.setInt(8,vip?1:0);q.setInt(9,items.size());q.setInt(10,cards);q.executeUpdate();
                }
                if(metrics!=null)try(var q=c.prepareStatement("INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) VALUES(?,?,?,?,?,?,?)")){
                    q.setInt(1,owner);q.setString(2,run);q.setLong(3,metrics.kills());q.setLong(4,metrics.hitsTaken());
                    q.setLong(5,metrics.deaths());q.setLong(6,metrics.score());q.setString(7,metrics.tier());q.executeUpdate();
                }
                // The normal native UI offers four choices. Each represents the SAME configured tower
                // award. Its existing claim transaction permits exactly one selection and one receipt.
                try(var q=c.prepareStatement("INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) SELECT ?,?,?,?,0,'ITEM',Id,row_id,?,0,COALESCE(Grade,''),COALESCE(CAST(ItemLevel AS INTEGER),1) FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")){
                    for(int i=0;i<cards;i++)for(int j=0;j<items.size();j++){
                        Reward r=items.get(j);q.setInt(1,owner);q.setString(2,run);q.setInt(3,i);q.setInt(4,j);q.setInt(5,r.count);q.setString(6,r.item);
                        if(q.executeUpdate()!=1)throw new IllegalStateException("Unknown configured tower reward: "+r.item);
                    }
                }
                tx.execute("COMMIT");
            }catch(SQLException|RuntimeException|Error ex){try{tx.execute("ROLLBACK");}catch(SQLException rollback){ex.addSuppressed(rollback);}throw ex;}
        }catch(SQLException ex){throw new IllegalStateException("Cannot prepare tower settlement",ex);}
    }
}
