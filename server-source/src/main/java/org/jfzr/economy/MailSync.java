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
        int op=p.opcode();
        if((op!=0xF150&&op!=0x9CCC&&op!=0x59D4)||!ctx.database().solo().enabled())return false;
        if(op==0x59D4){
            handleSend(ctx,s,p);
            return true;
        }
        boolean listing=op==0xF150;
        int expected=listing?0:8;
        int owner;
        byte[] payload;
        try {
            owner=EconomySession.owner(ctx,s,false);
            payload=NativeRequestEnvelope.payload(p,expected,expected);
        }catch(IllegalArgumentException denied){return true;}
        try{
            var service=new MailService(ctx.database());
            if(listing)ctx.sendPacket(s,new Packet(0x95D3,headers(service.list(owner))));
            else{
                long id=new PacketReader(payload).u64();
                // Never disclose whether a foreign message ID exists.
                if(id<=0)return true;
                try{var mail=service.read(owner,id);ctx.sendPacket(s,new Packet(0xCB66,contents(ctx,mail)));}
                catch(IllegalArgumentException notOwned){return true;}
            }
        }catch(Exception e){throw new IllegalStateException("Local mailbox listing failed",e);}
        return true;
    }
    /** Native 0x59D4 -> 0xE628 local character-to-character mail delivery (text + optional gold transfer). */
    private static void handleSend(GameContext ctx,Session s,Packet p){
        try{
            int senderId=EconomySession.owner(ctx,s,true);
            var req=Phase8EconomyCodec.readMailSend(p);
            if(req.receiverId()==null||req.receiverId().isBlank()||req.title()==null||req.title().isBlank()
                ||req.gold()<0||req.gold()>Integer.MAX_VALUE||req.dia()!=0||req.quartz()!=0||!req.items().isEmpty()){
                ctx.sendPacket(s,Phase8EconomyCodec.mailSendResult(1));
                return;
            }
            long recipientId=-1;
            try(var c=ctx.database().open();var q=c.prepareStatement(
                "SELECT id FROM game_character WHERE name=? AND delete_at IS NULL LIMIT 1")){
                q.setString(1,req.receiverId().trim());
                try(var r=q.executeQuery()){if(r.next())recipientId=r.getLong(1);}
            }
            if(recipientId<=0||recipientId==senderId){
                ctx.sendPacket(s,Phase8EconomyCodec.mailSendResult(1));
                return;
            }
            long walletAfter=EconomyTransaction.write(ctx.database(),c->{
                long w=req.gold()>0?EconomyTransaction.gold(c,senderId,-req.gold()):EconomyTransaction.gold(c,senderId,0);
                return w;
            });
            String key="p8-mail:"+senderId+":"+System.nanoTime();
            new MailService(ctx.database()).deliver(recipientId,key,req.title().trim(),req.message()==null?"":req.message(),(int)req.gold(),"",0);
            if(EconomySession.same(s,senderId)){
                if(req.gold()>0)org.jfzr.feature.GoldSender.send(ctx,s,walletAfter);
                ctx.sendPacket(s,Phase8EconomyCodec.mailSendResult(0));
            }
        }catch(IllegalArgumentException bad){
            ctx.sendPacket(s,Phase8EconomyCodec.mailSendResult(1));
        }catch(Exception e){
            throw new IllegalStateException("Local mail send failed",e);
        }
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
