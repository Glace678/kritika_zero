package org.jfzr.feature;

import org.jfzr.protocol.*;
import static org.jfzr.protocol.Phase9Wire.wide;
import static org.jfzr.feature.Phase9Payloads.*;

/** Only fungible unbound materials are accepted as new player listings. */
final class Phase9MarketPayloads {
    private Phase9MarketPayloads(){ }
    static void write(PacketWriter w,Phase9Wire.Request request,int status,Phase9Auction.View view,long now){
        int op=request.shape().opcode();
        switch(op){
            case 0x3356,0x7373 -> {
                time(w,"BlockExpiration",0);
                if(op==0x7373)w.u32(0);
            }
            case 0xB1CA -> object(w.u64(request.i(0)).u32(status),"Product","BuyProductStatistics")
                    .u64(view.price()).u32(view.quantity()).f64(view.mean()).u32(view.contracts()).f64(0).u64(0);
            case 0x5D37 -> object(w,"Product","ProductStatistics").f64(view.mean()).u32(view.contracts())
                    .u64(view.minimum()).f64(0).u64(0);
            case 0x3894,0x4498 -> {
                if(op==0x4498)w.u32(view.pages());
                time(w,"CurrentServerDate",micros(now));
                group(w,"Products",false,view.rows().size());
                int index=0;
                for(var row:view.rows())product(w,index++,row);
            }
            default -> throw new IllegalArgumentException("market reply");
        }
    }
    private static void product(PacketWriter w,int i,Phase9Auction.Product p){
        // One binary serializer pass, not the joined 67-row writer + reader + request dump.
        object(w,"item_"+i,"MarketProductInfo").u64(p.id());
        wide(w,p.seller());wide(w,p.category());wide(w,p.item());
        wide(w.u32(p.level()).u32(p.level()),p.item()).u32(p.stock()).f32(0).u32(p.grade()).u32(0);
        wide(w,"");wide(w,"");wide(w,"");
        group(w,"EnchantIds",true,0);
        wide(w,"").u8(0).u8(0).u8(0).u8(1).u8(0);
        time(w,"ExpirationTime",0).u64(p.price());
        time(w,"ExpireDate",micros(p.expires()));
        wide(w,"");wide(w,"");wide(w,"");
        group(w,"DyePartColors",true,0).u32(0);
        group(w,"TalismanStatus",true,0);
        object(w,"StarEngraveInfo","Item::StarEngraveData").u32(0);
        group(w,"Pieces",true,0);
    }
}
