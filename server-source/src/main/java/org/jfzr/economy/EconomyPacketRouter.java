package org.jfzr.economy;

import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Only consume proven local packet shapes once. Unknown variants never execute a transaction. */
public final class EconomyPacketRouter {
    private static final int CRAFT=0xE4E4,REPAIR=0xD1E1,CLAIM=0x3096,DELETE=0x28F6;
    private static void end(PacketReader r){
        if(r.remaining()==0)return;
        if(r.remaining()==3){r.u8();if(r.u16()==0x55aa)return;}
        throw new IllegalArgumentException("Unexpected trailer");
    }
    private static final String REJECT="本地交易未执行，请检查物品、条件及背包空间。";
    public static boolean tryHandle(GameContext ctx,Session s,Packet p){
        if(MailSync.handle(ctx,s,p))return true;
        if(!ctx.database().solo().enabled())return false;
        int op=p.opcode();
        if(op==0xD20F||op==0x67EE)RebuyWire.clear(s);
        if(op!=CRAFT&&op!=REPAIR&&op!=CLAIM&&op!=DELETE&&op!=0xBF00&&op!=0x6F6B&&op!=0x2845&&op!=0xCA0C&&op!=0xDAFF)return false;
        if(p.bodyLength()>2048)return true;
        try{
            int owner=EconomySession.owner(ctx,s,op!=CLAIM&&op!=DELETE);
            var r=new PacketReader(op==CLAIM||op==DELETE ? NativeRequestEnvelope.payload(p,9,9) : p.body());
            switch(op){
                case CLAIM,DELETE->{
                    long id=r.u64();int first=r.u8();end(r);if(id<=0||first>1)throw new IllegalArgumentException("Invalid mail selector");
                    if(op==CLAIM)MailSync.claimOwned(ctx,s,id);else new MailService(ctx.database()).remove(owner,id);
                    if(EconomySession.same(s,owner))ctx.sendPacket(s,new Packet(op==CLAIM?0x074C:0xE0D1,
                        new PacketWriter().u32(0).u64(id).fieldTag("BlockExpiration").u16(30425).u64(0).toByteArray()));
                }
                case CRAFT->{
                    String npc=QuestCodec.readString(r),key=QuestCodec.readString(r);long count=r.u32();end(r);
                    if(!key.matches("[1-9][0-9]{0,8}")||count<=0||count>Integer.MAX_VALUE)throw new IllegalArgumentException("Invalid craft selection");
                    CraftingSync.apply(ctx,s,npc,Integer.parseInt(key),(int)count);
                }
                case 0x2845->{
                    long tab=r.u32();int slot=r.u16(),old=r.u8();end(r);
                    if(tab>Integer.MAX_VALUE||old!=0)throw new IllegalArgumentException("Unverified legacy identification cost");
                    CraftingSync.identifyBag(ctx,s,(int)tab,slot);
                    if(EconomySession.same(s,owner))ctx.sendPacket(s,new Packet(0x9B5E,new PacketWriter().u32(0).fieldTag("BlockExpiration").u16(30425).u64(0).toByteArray()));
                }
                case 0xBF00->{long index=r.u32(),result=r.u32();end(r);RebuyWire.restore(ctx,s,index,result);}
                case REPAIR->{
                    int worn=r.u8();end(r);if(worn!=1)throw new IllegalArgumentException("Unverified non-equipped repair target");
                    CraftingSync.repair(ctx,s,null);ctx.sendPacket(s,new Packet(0x176E,new PacketWriter().u32(0).toByteArray()));
                }
                default->throw new IllegalArgumentException("Unverified transaction variant");
            }
        }catch(IndexOutOfBoundsException|IllegalArgumentException|ArithmeticException|RewardInventory.Full invalid){
            if(s.characterId()>0)ctx.sendPacket(s,new Packet(3695,RoleListBuilder.wstr(REJECT)));
        }catch(Exception e){throw new IllegalStateException("Local town transaction failed",e);}
        return true;
    }
    private EconomyPacketRouter(){}
}
