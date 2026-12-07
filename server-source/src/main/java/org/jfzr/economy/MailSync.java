package org.jfzr.economy;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Ordinary list display on an authenticated local character. Do not serialize unverified money/item request variants. */
public final class MailSync {
    private static final long NEVER=ChronoUnit.MICROS.between(LocalDateTime.of(1400,1,1,0,0),LocalDateTime.of(9999,12,31,0,0));
    private static final long UNIX=ChronoUnit.MICROS.between(LocalDateTime.of(1400,1,1,0,0),LocalDateTime.of(1970,1,1,0,0));
    private static final long NO_LOCK=ChronoUnit.MICROS.between(LocalDateTime.of(1400,1,1,0,0),LocalDateTime.of(1900,1,1,0,0));
    public static boolean handle(GameContext ctx,Session s,Packet p){
        boolean listing=p.opcode()==0xF150;
        if((!listing&&p.opcode()!=0x9CCC)||!ctx.database().solo().enabled())return false;
        int expected=listing?0:8, len=p.bodyLength();
        if(s.characterId()<=0||s.account().isEmpty()||(len!=expected&&len!=expected+3))return true;
        if(len==expected+3&&((p.body()[expected+1]&255)!=0xaa||(p.body()[expected+2]&255)!=0x55))return true;
        int owner;try{owner=EconomySession.owner(ctx,s,false);}catch(IllegalArgumentException denied){return true;}
        try{
            var service=new MailService(ctx.database());
            if(listing)ctx.sendPacket(s,new Packet(0x95D3,headers(service.list(owner))));
            else{
                long id=new PacketReader(p.body()).u64();
                // Never disclose whether a foreign message ID exists.
                if(id<=0)return true;
                try{var mail=service.read(owner,id);ctx.sendPacket(s,new Packet(0xCB66,contents(ctx,mail)));}
                catch(IllegalArgumentException notOwned){return true;}
            }
        }catch(Exception e){throw new IllegalStateException("Local mailbox listing failed",e);}
        return true;
    }
    public static byte[] headers(List<MailService.Message> rows){
        var w=new PacketWriter().u32(0).fieldTag("List").u16(14652).u32(rows.size());int index=0;
        for(var m:rows){
            w.fieldTag("item_"+index++).fieldTag("Apple::MailHeader").u64(m.id())
             .bytes(RoleListBuilder.wstr(m.title())).bytes(RoleListBuilder.wstr("冒险者协会")).u8(m.read()?1:0)
             .u64(m.claimed()?0:m.gold()).u64(0).u64(0).bytes(RoleListBuilder.wstr(m.claimed()?"":m.item()))
             .u8(m.claimed()?1:0).bytes(RoleListBuilder.wstr("SYSTEM"))
             .fieldTag("ExpireDate").u16(30425).u64(NEVER).u8(0).bytes(RoleListBuilder.wstr(""));
        }
        return w.toByteArray();
    }
    private static byte[] contents(GameContext ctx,MailService.Message m)throws java.sql.SQLException{
        var w=new PacketWriter().u32(0).fieldTag("Contents").fieldTag("Apple::MailContents")
            .u64(m.id()).u64(0).u32(0).bytes(RoleListBuilder.wstr(m.content()))
            .u64(m.claimed()?0:m.gold()).u64(0).u64(0);
        boolean attached=!m.claimed()&&m.count()>0;
        w.fieldTag("Items").u16(14652).u32(attached?1:0);
        if(attached){
            // The preview describes the attached grant, not a pre-existing bag instance.
            try(var c=ctx.database().open();var q=c.prepareStatement("SELECT Grade,BindType FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")){
                q.setString(1,m.item());try(var r=q.executeQuery()){
                    if(!r.next())throw new java.sql.SQLException("Unknown local mailbox attachment definition");
                    var item=NativeItemCodec.basic(ItemHash.of(m.item()),0,m.count(),r.getString(1),0,0,Map.of(),NO_LOCK,NEVER);
                    String bind=r.getString(2);if(bind!=null&&!bind.isBlank()){item.put("BindType",bind);if(bind.equals("BIND_ON_PICKUP"))item.put("IsTradable",0L);}
                    w.fieldTag("item_0").bytes(NativeItemCodec.encode(item));
                }
            }
        }
        return w.fieldTag("SendDate").u16(30425).u64(Math.addExact(UNIX,Math.multiplyExact(m.sentAt(),1000000L))).toByteArray();
    }
    /** Once a verified local control selected this specific letter, publish authoritative grants and currency. */
    public static MailService.Claim claimOwned(GameContext ctx,Session s,long id)throws Exception{
        int owner=EconomySession.owner(ctx,s,false);
        var result=new MailService(ctx.database()).claim(owner,id);
        if(EconomySession.same(s,owner)){
            EconomySession.grants(ctx,s,result.grants());org.jfzr.feature.GoldSender.send(ctx,s,result.wallet());
        }
        return result;
    }
    private MailSync(){}
}
