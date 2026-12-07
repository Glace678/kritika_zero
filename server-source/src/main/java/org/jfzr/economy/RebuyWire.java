package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Bind an unsigned zero-based native index to the exact sale advertised to this session.
 * Never interpret an index as a ticket or index a freshly reordered SQL query on redemption. */
public final class RebuyWire {
    private record Ref(long ticket,byte[] preview,int price){}
    private record Shown(int owner,String vendor,List<Long> tickets){}
    private static final Map<Session,Shown> VIEW=Collections.synchronizedMap(new WeakHashMap<>());

    /** Called only in the sale's BEGIN IMMEDIATE while the instance still exists. */
    public static void capture(Connection c,long sale,long owner,long instance,int quantity)throws SQLException{
        byte[] preview;
        try(var q=c.prepareStatement("SELECT slot_index,tab,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE id=? AND character_id=? AND equipped=0")){
            q.setLong(1,instance);q.setLong(2,owner);try(var r=q.executeQuery()){
                if(!r.next())throw new IllegalArgumentException("Sale source no longer in bag");
                var row=new FeatureDb.InvRow(instance,r.getInt(1),r.getInt(2),r.getLong(3),r.getString(4),r.getInt(5),false,r.getString(6));
                preview=NativeItemCodec.encode(InventoryItemBusiness.inventory(c,row,quantity));
            }
        }
        try(var s=c.createStatement()){s.execute("CREATE TABLE IF NOT EXISTS track2_merchant_preview(sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, item BLOB NOT NULL)");}
        EconomyTransaction.change(c,"INSERT INTO track2_merchant_preview(sale,item) VALUES(?,?)",sale,preview);
    }
    /** Full replacement: stale indexes or another merchant's rows cannot be revived by a request. */
    public static void publish(GameContext c,Session s,String vendor)throws SQLException{
        int owner=EconomySession.owner(c,s,true);var role=c.characters().findById(owner);if(role==null)return;
        if(!vendor.equals(s.visibleNpc(ItemHash.of(vendor))))return;
        var rows=new ArrayList<Ref>();
        try(var db=c.database().open();var q=db.prepareStatement("""
                SELECT s.id,p.item,s.sold_for FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id
                WHERE s.owner=? AND s.vendor=? ORDER BY s.id""")){
            q.setLong(1,owner);q.setString(2,vendor);try(var r=q.executeQuery()){while(r.next())rows.add(new Ref(r.getLong(1),r.getBytes(2),r.getInt(3)));}
        }
        var w=new PacketWriter().bytes(RoleListBuilder.wstr(s.account())).bytes(RoleListBuilder.wstr(role.name())).fieldTag("RebuyItems").u16(14652).u32(rows.size());
        for(int i=0;i<rows.size();i++){var item=rows.get(i);w.fieldTag("item_"+i).fieldTag("Apple::PlayerInfo::RebuyInfo").fieldTag("Item").bytes(item.preview).u32(item.price);}
        if(!EconomySession.same(s,owner))return;
        VIEW.put(s,new Shown(owner,vendor,rows.stream().map(Ref::ticket).toList()));c.sendPacket(s,new Packet(0x1561,w.toByteArray()));
    }
    static void clear(Session s){VIEW.remove(s);}
    static void restore(GameContext c,Session s,long index, long result)throws Exception{
        int owner=EconomySession.owner(c,s,true);var v=VIEW.get(s);
        if(result!=0||v==null||v.owner!=owner||index<0||index>=v.tickets.size()||!v.vendor.equals(s.visibleNpc(ItemHash.of(v.vendor))))throw new IllegalArgumentException("No matching advertised sale");
        BuyBackSync.restore(c,s,ItemHash.of(v.vendor),v.tickets.get((int)index));
        if(EconomySession.same(s,owner)){
            VIEW.remove(s);
            c.sendPacket(s,new Packet(0xBF00,new PacketWriter().u32(index).u32(0).toByteArray()));
            publish(c,s,v.vendor);
        }
    }
    private RebuyWire(){}
}
