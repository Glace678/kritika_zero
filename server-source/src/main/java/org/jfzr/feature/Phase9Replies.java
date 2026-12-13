package org.jfzr.feature;

import static org.jfzr.feature.Phase9Payloads.*;
import org.jfzr.protocol.*;
import static org.jfzr.protocol.Phase9Wire.wide;

/** Binary branch descriptors cross-checked with the supplied offline client reference. */
final class Phase9Replies {
    private Phase9Replies() {}
    static Packet encode(Phase9Endgame g,Phase9Wire.Request r,int actor,int status,int value,
                         Phase9ResponseData data) throws Exception {
        int op=r.shape().opcode();
        PacketWriter w=new PacketWriter();
        if(op!=0x70F6 && op!=0x38E8 && op!=0xCCEF && op!=0x54C1 && op!=0xB1CA)w.u32(status);
        switch(op) {
            case 0x3C1B -> wide(w.u32(value).u32(0),"").u32(0).u32(0).u32(0).u32(0).u8(0);
            case 0x0C24,0xFCA0 -> w.u32(r.i(0));
            case 0xB4D4 -> w.u8(0).u8(0);
            case 0xF077,0x9E6C -> { }
            case 0xDF8A -> w.u8(r.i(1)).u64(r.oid(0));
            case 0xC50F -> w.f32(status==0?60:0);
            case 0x70F6 -> w.u8(value>0?1:0);
            case 0x38E8 -> wide(w,r.text(1)).u32(status);
            case 0x544F,0x1CDC,0x9077,0x9510,0xF3B8,0x7151,0x135B,0x4FBB -> {
                if(op==0x1CDC)w.u32(r.i(0));
                if(op==0x9077)w.u64(r.oid(0));
                cards(g,w,status==0);
                if(op==0x7151 || op==0x135B || op==0x4FBB)redrawn(g,w,"RedrawCardCollectionCards",status==0);
                if(op==0x9510 || op==0xF3B8 || op==0x7151 || op==0x135B) {
                    long points=g.write(c->Phase9Endgame.one(c,"SELECT coalesce(sum(v),0) FROM p9_traits"
                            +" WHERE owner=? AND k='points'",g.who));
                    w.u32(points).u32(0).u32(0);
                }
            }
            case 0x70E6 -> wide(w,r.text(0));
            case 0x2267 -> wide(w,r.text(1)).u32(value);
            case 0xAA10 -> {
                group(wide(w,r.text(0)).u32(value).u32(value),"DetailGrowthRate",false,value);
                for(int i=0;i<value;i++)w.u32(1);
            }
            case 0xB5E2 -> redrawn(g,w,"Cards",status==0);
            case 0xE292,0xE9F1,0x31E4,0x9631 -> {
                int kind=0,active=0;String id="";long exp=0;
                try(var c=g.db.open();var q=c.prepareStatement("SELECT kind,active,id,expires FROM p9_selection WHERE owner=?")){
                    q.setLong(1,g.who);
                    try(var rs=q.executeQuery()){
                        if(rs.next()){
                            kind=rs.getInt(1);active=rs.getInt(2);id=rs.getString(3);
                            long seconds=rs.getLong(4);
                            if(seconds!=Long.MAX_VALUE)exp=LoginProtocolCodec.appleMicroseconds(
                                    java.time.LocalDateTime.ofEpochSecond(seconds,0,java.time.ZoneOffset.UTC));
                        }
                    }
                }
                w.u32(kind);if(op==0xE292)w.u8(active).u32(actor);
                wide(w,id);
                if(op==0xE292 || op==0x31E4)time(w,"ExpireTime",exp);
                if(op!=0x9631)time(w,"CoolDownEndTime",0);
            }
            case 0x5B01,0xB7E4 -> wide(w,data.crest);
            case 0x24FC,0x3913,0x4496,0x632F,0x0BA8,0x4C4B,0x9D6A -> souls(w,op,data);
            case 0xD652 -> cubes(w,r.i(0),data);
            case 0x1192 -> change(w,r.i(0),data);
            case 0xCCEF,0x54C1 -> explore(w,op,status,data);
            case 0x3356,0x7373,0xB1CA,0x5D37,0x3894,0x4498 ->
                    Phase9MarketPayloads.write(w,r,status,data.market,g.now());
            default -> throw new IllegalArgumentException("no P9 response schema");
        }
        Phase9Endgame.require(w.size()<65520);
        return new Packet(r.shape().response(),w.toByteArray());
    }
}
