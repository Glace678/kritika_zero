package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;
import static org.jfzr.protocol.Phase9Wire.wide;
import static org.jfzr.feature.Phase9Endgame.require;

/**
 * Local Tier-2 binary shape encoders. A vector label in the combined audit is sometimes
 * the generic object overload. Only the concrete binary writer next to that field is used.
 */
final class Phase9Payloads {
    private Phase9Payloads(){ }
    static PacketWriter group(PacketWriter w,String key,boolean map,int count){
        return w.fieldTag(key).u16(map?Phase8EconomyCodec.MAP_TAG:Phase8EconomyCodec.ARRAY_TAG).u32(count);
    }
    static PacketWriter time(PacketWriter w,String key,long micros){
        return w.fieldTag(key).fieldTag("Apple::DateTime").u64(micros);
    }
    static long micros(long seconds){
        return seconds<=0 || seconds==Long.MAX_VALUE?0:LoginProtocolCodec.appleMicroseconds(
                java.time.LocalDateTime.ofEpochSecond(seconds,0,java.time.ZoneOffset.UTC));
    }
    static PacketWriter object(PacketWriter w,String key,String type){
        return w.fieldTag(key).fieldTag("Apple::"+type);
    }
    private record Card(String key,int count,int level){}
    static void cards(Phase9Endgame g,PacketWriter w,boolean success) throws SQLException {
        var records=new ArrayList<Card>();
        if(success){
            try(var c=g.db.open();var q=c.prepareStatement("SELECT card_id,count,level FROM account_login_card"
                    +" WHERE account_id=(SELECT account_id FROM game_character WHERE id=?) ORDER BY card_id LIMIT 256")){
                q.setLong(1,g.who);
                try(var rs=q.executeQuery()){
                    while(rs.next())records.add(new Card(rs.getString(1),rs.getInt(2),rs.getInt(3)));
                }
            }
        }
        group(w,"Cards",true,records.size());
        int i=0;
        for(var card:records){
            wide(w,card.key()).fieldTag("item_second_"+i++).fieldTag("pair").u32(card.count()).u32(card.level());
        }
    }
    private record Redraw(long id,int hash,long until,int count){}
    static void redrawn(Phase9Endgame g,PacketWriter w,String key,boolean success) throws SQLException {
        var rows=new ArrayList<Redraw>();
        if(success){
            try(var c=g.db.open();var q=c.prepareStatement("SELECT oid_card,card_hash,expiration_time,redraw_count"
                    +" FROM account_login_redraw_card WHERE account_id=(SELECT account_id FROM game_character WHERE id=?)"
                    +" ORDER BY oid_card LIMIT 64")){
                q.setLong(1,g.who);
                try(var rs=q.executeQuery()){
                    while(rs.next())rows.add(new Redraw(rs.getLong(1),rs.getInt(2),rs.getLong(3),rs.getInt(4)));
                }
            }
        }
        group(w,key,false,rows.size());
        int i=0;
        for(var r:rows){
            object(w,"item_"+i++,"RedrawCardCollectionCardInfo").u64(r.id()).u32(r.hash());
            time(w,"ExpirationTime",r.until()).u32(r.count());
        }
    }

    private static void soul(PacketWriter w,String label,Phase9ResponseData.Soul s){
        object(w,label,"Soul");
        // Binary branch: only SoulHash for a missing entry. SoulId is a GFx-only field.
        if(s==null){w.u32(0);return;}
        int hash=ItemHash.of(s.kind());require(hash!=0);
        w.u32(hash).u64(s.id()).u64(s.owner()).u32(s.level());
        group(w,"IdentifiedOptions",false,0).u8(s.identified()?1:0).u8(s.equipped()?1:0);
    }
    private static void list(PacketWriter w,String label,List<Phase9ResponseData.Soul> rows){
        group(w,label,false,rows.size());
        int index=0;
        for(var s:rows)soul(w,"item_"+index++,s);
    }
    static void souls(PacketWriter w,int op,Phase9ResponseData data){
        switch(op){
            case 0x24FC -> {
                group(w,"AddSouls",true,data.added.size());
                int index=0;
                for(var s:data.added)soul(w.u32(data.group),"item_second_"+index++,s);
                list(w,"DeleteSouls",data.deleted);
            }
            case 0x3913 -> {
                list(w,"DeleteSouls",data.deleted);
                w.u32(data.deleted.size());
            }
            case 0x4496 -> list(w,"AddSouls",data.added);
            case 0x632F -> list(w,"IdentifiedSouls",data.added);
            case 0x0BA8,0x4C4B,0x9D6A -> {
                soul(w,"Soul",data.added.isEmpty()?null:data.added.getFirst());
                if(op==0x0BA8)w.u32(data.points);
            }
            default -> throw new IllegalArgumentException("soul reply");
        }
    }
    static void cubes(PacketWriter w,int selected,Phase9ResponseData data){
        // Cube position is the vector offset; carry unoccupied earlier slots explicitly.
        int n=data.cubes.isEmpty()?0:data.cubes.getLast().index()+1;
        group(w,"Infos",false,n);
        int entry=0;
        for(int i=0;i<n;i++){
            var record=data.cubes.get(entry);
            boolean present=record.index()==i;
            if(present)entry++;
            object(w,"item_"+i,"PowerOfChaosInfo").u32(present?record.grade():0);
            boolean active=present && !record.stat().isEmpty();
            group(w,"Status",false,active?1:0);
            if(active)wide(object(w,"item_0","CubeStatusInfo").u32(record.grade()),record.stat()).f32(record.value());
        }
        w.u32(selected);
    }
    static void change(PacketWriter w,int id,Phase9ResponseData data){
        object(w.u32(id),"NewForce","Force");
        group(w,"IncreaseStatuses",true,data.currentForce.size());
        for(var e:data.currentForce.entrySet())wide(w,e.getKey()).f32(e.getValue());
        group(w,"TempIncreaseStatuses",true,data.forceOptions.size());
        for(var e:data.forceOptions.entrySet())wide(w,e.getKey()).f32(e.getValue());
        w.u8(data.forceSaved?1:0);
    }
    static void explore(PacketWriter w,int op,int status,Phase9ResponseData data){
        var pet=data.pet;
        object(w.u32(op==0xCCEF?0:1).u32(status),"Info","PetExplorationInfo");
        w.u64(pet==null?0:pet.serial()).u32(pet==null?0:ItemHash.of(pet.id())).u32(pet==null?0:pet.level());
        time(w,"CompleteTime",pet==null?0:micros(pet.ready())).u8(pet!=null && pet.repeat()?1:0);
        // The solo ledger grants essence and gold, not inventory instances. Do not emit phantom Apple::Items.
        group(w,"Rewards",false,0);
        group(w,"SpecialRewards",false,0);
    }
}
