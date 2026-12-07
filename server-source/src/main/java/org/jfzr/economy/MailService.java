package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;

/** Only locally generated milestone mail. There is no write/send-as-another-user API. */
public final class MailService {
    public record Message(long id,String title,String content,long sentAt,int gold,String item,int count,boolean read,boolean claimed){}
    public record Claim(long wallet,List<FeatureDb.InventoryChange> grants){}
    private record Gift(int level,String title,int gold,int stones){}
    private static final List<Gift> GIFTS=List.of(new Gift(3,"初次通关补给",90,1),new Gift(10,"成长补给",300,2),new Gift(30,"冒险者补给",900,4));
    private static final String STONE="Event_Bind_EnhanceStone";
    private final Database db;
    public MailService(Database db){this.db=db;}
    private int ensure(Connection c,long owner)throws SQLException{
        if(!db.solo().enabled())return 0;
        int granted=0;for(Gift g:GIFTS){
            granted+=EconomyTransaction.change(c,"""
                INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)
                SELECT id,?,?,?,unixepoch(),?,?,? FROM game_character WHERE id=? AND level>=?
                ON CONFLICT(owner,milestone) DO NOTHING""",g.level,g.title,"这是本地单人冒险的里程碑补给。",g.gold,STONE,g.stones,owner,g.level);
        }return granted;
    }
    public int ensureMilestones(long owner)throws Exception{
        require(owner,1);return EconomyTransaction.write(db,c->ensure(c,owner));
    }
    public List<Message> list(long owner)throws Exception{
        require(owner,1);
        return EconomyTransaction.write(db,c->{
            ensure(c,owner);try(var q=c.prepareStatement("SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed FROM track2_mail WHERE owner=? AND deleted=0 ORDER BY id DESC LIMIT 64")){
                q.setLong(1,owner);try(var r=q.executeQuery()){var out=new ArrayList<Message>();while(r.next())out.add(message(r));return List.copyOf(out);}
            }
        });
    }
    public Message read(long owner,long id)throws Exception{
        require(owner,id);return EconomyTransaction.write(db,c->{
            if(EconomyTransaction.change(c,"UPDATE track2_mail SET is_read=1 WHERE owner=? AND id=? AND deleted=0",owner,id)!=1)throw new IllegalArgumentException("No such mail");
            return get(c,owner,id);
        });
    }
    public Claim claim(long owner,long id)throws Exception{
        require(owner,id);return EconomyTransaction.write(db,c->{
            var mail=get(c,owner,id);
            if(mail.claimed())throw new IllegalArgumentException("Mail is already claimed");
            if(EconomyTransaction.change(c,"UPDATE track2_mail SET claimed=1,is_read=1 WHERE id=? AND owner=? AND deleted=0 AND claimed=0",id,owner)!=1)
                throw new IllegalArgumentException("Mail is no longer claimable");
            long gold=EconomyTransaction.gold(c,owner,mail.gold());
            List<FeatureDb.InventoryChange> grants=mail.count()==0?List.of():RewardInventory.give(c,owner,mail.item(),mail.count());
            return new Claim(gold,List.copyOf(grants));
        });
    }
    public void remove(long owner,long id)throws Exception{
        require(owner,id);EconomyTransaction.write(db,c->{
            if(EconomyTransaction.change(c,"UPDATE track2_mail SET deleted=1 WHERE owner=? AND id=? AND is_read=1 AND deleted=0 AND (claimed=1 OR (gold=0 AND quantity=0))",owner,id)!=1)
                throw new IllegalArgumentException("Read the mail and collect its contents before deleting it");
            return null;
        });
    }
    private static void require(long owner,long id){if(owner<=0||id<=0)throw new IllegalArgumentException("Invalid mail owner or id");}
    private static Message get(Connection c,long owner,long id)throws SQLException{
        try(var q=c.prepareStatement("SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed FROM track2_mail WHERE owner=? AND id=? AND deleted=0")){
            q.setLong(1,owner);q.setLong(2,id);try(var r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("No such mail");return message(r);}
        }
    }
    private static Message message(ResultSet r)throws SQLException{return new Message(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getInt(5),r.getString(6),r.getInt(7),r.getInt(8)!=0,r.getInt(9)!=0);}
}
