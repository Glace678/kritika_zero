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
    private boolean pendingGift(Connection c,long owner)throws SQLException {
        if (!db.solo().enabled()) return false;
        try (var q=c.prepareStatement("SELECT ch.level,m.milestone FROM game_character ch LEFT JOIN track2_mail m "
                + "ON m.owner=ch.id AND m.milestone>=0 WHERE ch.id=?")) {
            q.setLong(1,owner);
            try (var r=q.executeQuery()) {
                int level=0;var recorded=new java.util.HashSet<Integer>();
                while (r.next()) { level=r.getInt(1); int mark=r.getInt(2); if(!r.wasNull())recorded.add(mark); }
                for (Gift gift:GIFTS) if (gift.level<=level && !recorded.contains(gift.level)) return true;
                return false;
            }
        }
    }

    private static List<Message> visible(Connection c,long owner)throws SQLException {
        try (var q=c.prepareStatement("SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed "
                + "FROM track2_mail WHERE owner=? AND deleted=0 ORDER BY id DESC LIMIT 64")) {
            q.setLong(1,owner);
            try (var r=q.executeQuery()) { var out=new ArrayList<Message>();while(r.next())out.add(message(r));return List.copyOf(out); }
        }
    }

    public List<Message> list(long owner)throws Exception {
        require(owner,1);
        try (var c=db.open()) {
            c.setAutoCommit(false);
            if (!pendingGift(c,owner)) { var messages=visible(c,owner); c.commit(); return messages; }
            c.rollback();
        }
        return EconomyTransaction.write(db,c->{ ensure(c,owner); return visible(c,owner); });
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
    /**
     * Queue an authoritative local-system delivery. All retries of the same source key return
     * the original id, including after the recipient deleted the claimed mail from the UI.
     */
    public long deliver(long owner, String sourceKey, String title, String content,
                        int gold, String item, int count) throws Exception {
        require(owner, 1);
        if (!db.solo().enabled() || sourceKey == null || !sourceKey.matches("[A-Za-z0-9_.:-]{1,100}")
            || title == null || title.isBlank() || title.length() > 120 || title.indexOf(0) >= 0
            || content == null || content.length() > 2048 || content.indexOf(0) >= 0
            || gold < 0 || count < 0 || count > 10000
            || count > 0 && (item == null || !item.matches("[A-Za-z0-9_.:-]{1,160}"))
            || count == 0 && item != null && !item.isEmpty()) {
            throw new IllegalArgumentException("Invalid system mail grant");
        }
        return EconomyTransaction.write(db, connection -> {
            Long received = receipt(connection, owner, sourceKey);
            if (received != null) {
                var original = getAny(connection, owner, received);
                String itemId = Objects.requireNonNullElse(item, "");
                if (!original.title().equals(title) || !original.content().equals(content)
                    || original.gold() != gold || !original.item().equals(itemId) || original.count() != count) {
                    throw new IllegalArgumentException("Mail source key collision");
                }
                return received;
            }
            if (count > 0) requireKnownItem(connection, item);
            long id = insertSystemMail(connection, owner, title, content,
                gold, Objects.requireNonNullElse(item, ""), count);
            EconomyTransaction.change(connection,
                "INSERT INTO p4_mail_delivery(owner,source_key,mail_id) VALUES(?,?,?)", owner, sourceKey, id);
            return id;
        });
    }
    private static Long receipt(Connection connection, long owner, String key) throws SQLException {
        try (var query = connection.prepareStatement(
            "SELECT mail_id FROM p4_mail_delivery WHERE owner=? AND source_key=?")) {
            query.setLong(1, owner);
            query.setString(2, key);
            try (var result = query.executeQuery()) { return result.next() ? result.getLong(1) : null; }
        }
    }
    private static Message getAny(Connection connection, long owner, long id) throws SQLException {
        try (var query = connection.prepareStatement("""
            SELECT id,title,message,sent_at,gold,item,quantity,is_read,claimed FROM track2_mail
            WHERE owner=? AND id=?
            """)) {
            query.setLong(1, owner);
            query.setLong(2, id);
            try (var result = query.executeQuery()) {
                if (!result.next()) throw new SQLException("Mail receipt has no matching delivery");
                return message(result);
            }
        }
    }
    private static void requireKnownItem(Connection connection, String item) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1")) {
            query.setString(1, item);
            try (var result = query.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("Unknown system attachment");
            }
        }
    }
    private static long insertSystemMail(Connection connection, long owner, String title, String content,
                                         int gold, String item, int count) throws SQLException {
        // Negative milestone numbers are reserved for system deliveries; original milestones are positive.
        try (var statement = connection.prepareStatement("""
            INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity)
            SELECT id,(SELECT min(0,coalesce(min(milestone),0))-1 FROM track2_mail WHERE owner=?),
                ?,?,unixepoch(),?,?,? FROM game_character WHERE id=? AND delete_at IS NULL
            RETURNING id
            """)) {
            statement.setLong(1, owner);
            statement.setString(2, title);
            statement.setString(3, content);
            statement.setInt(4, gold);
            statement.setString(5, item);
            statement.setInt(6, count);
            statement.setLong(7, owner);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("System mail recipient is not active");
                return result.getLong(1);
            }
        }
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
