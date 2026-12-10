package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.util.SlotKey;

/** Server-owned sale history. Never accepts a price, item definition, or enhancement data from a client. */
public final class BuyBackService {
    public static final int LIMIT=16;
    public record Offer(long ticket,String item,int count,int plus,long total) {}
    public record Restored(long instance,int tab,int slot,long wallet) {}
    private final Database db;
    public BuyBackService(Database db){this.db=db;}
    /** Called inside the same reserved transaction, BEFORE the original bag sale consumes its source. */
    public static long remember(Connection c,long owner,String vendor,long instance,int n,long unit)throws SQLException{
        if(owner<=0||vendor==null||vendor.isBlank()||n<1||unit<=0)throw new IllegalArgumentException("Ineligible sale");
        long total=Math.multiplyExact(n,unit);
        int changed=EconomyTransaction.change(c,"""
            INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,item_id,item_row_id,
               serial_lo,serial_hi,grade,durability,enhance_level,amount,option_choice,expire_time,created_at,misses)
            SELECT v.character_id,?,?,v.id,v.stack_count=?,v.tab,v.slot_index,v.item_id,v.item_row_id,v.item_serial,COALESCE(v.item_serial_hi,0),
               v.grade,v.durability,v.enhance_level,?,v.option_choice,v.expire_time,v.created_at,COALESCE(b.misses,0)
            FROM character_inventory v LEFT JOIN solo_enhance_blessing b ON b.character_id=v.character_id AND b.instance_id=v.id
            WHERE v.character_id=? AND v.id=? AND v.equipped=0 AND v.stack_count>=? AND v.slot_index>=0""",vendor,total,n,n,owner,instance,n);
        if(changed!=1)throw new IllegalArgumentException("Sale item disappeared");
        long ticket=EconomyTransaction.lastId(c);
        EconomyTransaction.change(c,"""
            INSERT INTO track2_merchant_status(sale,kind,status_key,value,source)
            SELECT ?,kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?""",ticket,instance);
        EconomyTransaction.change(c,"""
            DELETE FROM track2_merchant_sale WHERE owner=? AND id NOT IN
            (SELECT id FROM track2_merchant_sale WHERE owner=? ORDER BY id DESC LIMIT 16)""",owner,owner);
        return ticket;
    }
    public List<Offer> list(long owner,String vendor)throws SQLException{
        try(var c=db.open();var q=c.prepareStatement("SELECT id,item_id,amount,enhance_level,sold_for FROM track2_merchant_sale WHERE owner=? AND vendor=? ORDER BY id DESC LIMIT 16")){
            q.setLong(1,owner);q.setString(2,vendor);try(var r=q.executeQuery()){List<Offer> out=new ArrayList<>();while(r.next())out.add(new Offer(r.getLong(1),r.getString(2),r.getInt(3),r.getInt(4),r.getLong(5)));return List.copyOf(out);}
        }
    }
    @FunctionalInterface interface Snapshot<T> { T capture(Connection c, Restored item) throws Exception; }
    public Restored restore(long owner,String vendor,long ticket)throws Exception {
        return restore(owner, vendor, ticket, (c,item) -> item);
    }
    <T> T restore(long owner,String vendor,long ticket,Snapshot<T> snapshot)throws Exception {
        if(owner<=0||vendor==null||vendor.isBlank()||ticket<=0)throw new IllegalArgumentException("Invalid repurchase");
        return EconomyTransaction.write(db,c->{
            long original,serialHi,serialLo,price;int tab,preferred,count,misses;boolean full;String item;
            try(var q=c.prepareStatement("SELECT original_instance,original_tab,original_slot,serial_hi,serial_lo,amount,sold_for,was_full,item_id,misses FROM track2_merchant_sale WHERE owner=? AND vendor=? AND id=?")){
                q.setLong(1,owner);q.setString(2,vendor);q.setLong(3,ticket);try(var r=q.executeQuery()){
                    if(!r.next())throw new IllegalArgumentException("No such sale");original=r.getLong(1);tab=r.getInt(2);preferred=r.getInt(3);serialHi=r.getLong(4);serialLo=r.getLong(5);count=r.getInt(6);price=r.getLong(7);full=r.getInt(8)!=0;item=r.getString(9);misses=r.getInt(10);
                }
            }
            try(var q=c.prepareStatement("""
                SELECT CAST(i.MaxPossessionLimit AS INTEGER),CAST(i.MaxStackCount AS INTEGER),
                    (SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=i.Id)
                FROM track2_merchant_sale s JOIN ItemInfo i ON i.row_id=s.item_row_id AND i.Id=s.item_id WHERE s.id=?""")){
                q.setLong(1,owner);q.setLong(2,ticket);try(var r=q.executeQuery()){
                    if(!r.next()||count>Math.max(1,r.getInt(2))||(r.getLong(1)>0&&Math.addExact(r.getLong(3),count)>r.getLong(1)))
                        throw new IllegalArgumentException("Item definition or quantity limit changed");
                }
            }
            int capacity=InventoryCapacityDao.capacity(c,owner,tab);Set<Integer> used=new HashSet<>();
            try(var q=c.prepareStatement("SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0")){
                q.setLong(1,owner);q.setInt(2,tab);try(var r=q.executeQuery()){while(r.next())used.add(r.getInt(1));}
            }
            int slot=preferred;if(slot<0||slot>=capacity||used.contains(slot)){slot=0;while(slot<capacity&&used.contains(slot))slot++;}
            if(slot>=capacity)throw new IllegalArgumentException("Backpack is full");
            long wallet=EconomyTransaction.gold(c,owner,-price);
            // On split stacks the still-owned remainder keeps its ID/serial. For a fully sold item preserve its ID.
            // Other inventory producers allocate MAX(serial)+1: if they recycled a sold serial, allocate a new display serial.
            try(var q=c.prepareStatement("SELECT EXISTS(SELECT 1 FROM character_inventory WHERE id=?),EXISTS(SELECT 1 FROM character_inventory WHERE COALESCE(item_serial_hi,0)=? AND item_serial=?)")){
                q.setLong(1,original);q.setLong(2,serialHi);q.setLong(3,serialLo);try(var r=q.executeQuery()){r.next();
                    if(full&&r.getInt(1)!=0)throw new IllegalArgumentException("Instance identity conflict");
                    if(!full||r.getInt(2)!=0){
                        try(var z=c.createStatement();var a=z.executeQuery("SELECT COALESCE(MAX(item_serial),0)+1 FROM character_inventory WHERE COALESCE(item_serial_hi,0)=0")){
                            a.next();serialLo=a.getLong(1);serialHi=0;if(serialLo>0xffffffffL)throw new IllegalArgumentException("Inventory serial limit");
                        }
                    }
                }
            }
            int changes=EconomyTransaction.change(c,"""
               INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,
                    stack_count,equipped,created_at,enhance_level,option_choice,expire_time,tab)
               SELECT ?,owner,?,?,?,?,item_id,item_row_id,grade,durability,amount,0,created_at,enhance_level,option_choice,expire_time,original_tab
               FROM track2_merchant_sale WHERE id=? AND owner=?""",full?original:null,SlotKey.of(slot),slot,serialLo,serialHi,ticket,owner);
            if(changes!=1)throw new SQLException("Sale restoration incomplete");
            long instance=EconomyTransaction.lastId(c);
            EconomyTransaction.change(c,"""
                 INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
                 SELECT ?,kind,status_key,value,source FROM track2_merchant_status WHERE sale=?""",instance,ticket);
            if(misses>0)EconomyTransaction.change(c,"INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",instance,owner,misses);
            if(EconomyTransaction.change(c,"DELETE FROM track2_merchant_sale WHERE id=? AND owner=? AND vendor=?",ticket,owner,vendor)!=1)throw new SQLException("Repurchase ledger changed");
            return snapshot.capture(c,new Restored(instance,tab,slot,wallet));
        });
    }
}
