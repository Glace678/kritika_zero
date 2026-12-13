package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import java.sql.*;
import java.util.*;
import org.jfzr.protocol.Phase9Wire.Request;
import org.jfzr.util.InventoryTabIndex;

/** Prices and quantities come only from the local exchange. No payment or external service. */
final class Phase9Auction {
    record Product(long id,String seller,String category,String item,int level,int grade,long price,int stock,long expires) { }
    record View(List<Product> rows,int pages,long id,int contracts,long price,int quantity,double mean,long minimum) {
        static View none(){return new View(List.of(),0,0,0,0,0,0,0);}
    }
    private final Phase9Endgame game;
    private final long owner,now;

    Phase9Auction(Phase9Endgame game) {
        this.game=game;
        owner=game.who;
        now=game.now();
    }

    private record Entry(String item,int qty,long row) { }
    private Entry entry(Connection c,int tab,int slot) throws SQLException {
        require(tab==InventoryTabIndex.of("MATERIAL_TAB") && slot>=0 && slot<4096);
        String sql="SELECT v.item_id,v.stack_count,v.id FROM character_inventory v"
            +" WHERE v.character_id=? AND v.slot_index=? AND v.tab=3 AND v.equipped=0"
            +" AND v.stack_count>0 AND coalesce(v.enhance_level,0)=0 AND v.expire_time IS NULL"
            +" AND v.option_choice IS NULL AND EXISTS (SELECT 1 FROM ItemInfo i WHERE i.Id=v.item_id"
            +" AND i.Id GLOB 'Material_*' AND i.BindType='NONE' AND length(i.MarketCategory)>0"
            +" AND i.MarketCategory!='NONE' AND i.InventoryTab='MATERIAL_TAB')";
        try(var q=c.prepareStatement(sql)){
            q.setLong(1,owner);q.setInt(2,slot);
            try(var r=q.executeQuery()){
                require(r.next());
                var result=new Entry(r.getString(1),r.getInt(2),r.getLong(3));
                require(!r.next());
                return result;
            }
        }
    }
    int register(Connection c,Request r) throws Exception {
        int n=r.i(5),period=r.i(4);long price=r.oid(3);
        require(n>0 && n<=12 && price>=1 && price<=1_000_000 && period>=0 && period<3);
        var e=entry(c,r.i(1),r.i(2));
        require(e.qty()>=n && one(c,"SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0",owner)<32);
        // Name is display metadata, never inventory authority. Restrict listings to fungible unbound materials.
        if(n==e.qty()){
            require(exec(c,"DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
                    e.row(),owner,e.qty())==1);
        } else {
            require(exec(c,"UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?"
                    +" AND character_id=? AND stack_count=?",n,e.row(),owner,e.qty())==1);
        }
        long duration=new long[]{86400,172800,259200}[period];
        return exec(c,"INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)",
                owner,e.item(),n,price,now+duration);
    }
    private List<Product> products(Connection c,boolean mine) throws SQLException {
        String sql="WITH offers AS (SELECT -t.oid AS id,g.name AS seller,t.item,t.price,t.qty AS stock,t.expires"
            +" FROM p9_trades t JOIN game_character g ON t.owner=g.id"
            +" WHERE (?=1 AND t.owner=?) OR (?=0 AND t.expires>?)"
            +" UNION ALL SELECT oid,'P9',item,price,stock,(epoch+1)*1800 FROM p9_market WHERE epoch=? AND ?=0)"
            +" SELECT o.id,o.seller,o.item,o.price,o.stock,o.expires,coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade"
            +" FROM offers o JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
            +" WHERE o.stock>0 ORDER BY o.id LIMIT 256";
        var out=new ArrayList<Product>();
        try(var q=c.prepareStatement(sql)){
            int own=mine?1:0;
            q.setInt(1,own);q.setLong(2,owner);q.setInt(3,own);q.setLong(4,now);
            q.setLong(5,now/1800);q.setInt(6,own);
            try(var r=q.executeQuery()){
                while(r.next()){
                    int grade=List.of("LOW","MIDDLE","HIGH","RARE","LEGENDARY","MYTH")
                            .indexOf(Objects.toString(r.getString(9),"LOW"));
                    out.add(new Product(r.getLong(1),r.getString(2),r.getString(7),r.getString(3),
                            r.getInt(8),Math.max(0,grade),r.getLong(4),r.getInt(5),r.getLong(6)));
                }
            }
        }
        return out;
    }
    private static View stats(List<Product> all,String item,long id,long asking,int qty){
        var prices=all.stream().filter(p->item.equals(p.item())).mapToLong(Product::price).summaryStatistics();
        return new View(List.of(),0,id,(int)prices.getCount(),asking,qty,prices.getAverage(),
                prices.getCount()>0?prices.getMin():0);
    }
    private static boolean visible(Product p,Request r){
        String term=r.text(8).trim().toLowerCase(Locale.ROOT);
        String key=p.item().toLowerCase(Locale.ROOT);
        return (r.text(2).isEmpty() || p.category().startsWith(r.text(2)))
                && (r.i(3)<=0 || p.grade()==r.i(3))
                && (r.i(4)<=0 || p.level()>=r.i(4)) && (r.i(5)<=0 || p.level()<=r.i(5))
                && (r.i(6)<=0 && r.map(10).isEmpty())
                && (term.isEmpty() || (r.i(11)!=0?key.contains(term):term.equals(key)));
    }
    private static View page(List<Product> list,int page,int size){
        int pages=(list.size()+size-1)/size;
        int start=Math.min(list.size(),size*(page-1)),end=Math.min(list.size(),start+size);
        return new View(List.copyOf(list.subList(start,end)),pages,0,0,0,0,0,0);
    }
    View lookup(Request r) throws Exception {
        int op=r.shape().opcode();
        if(op!=0x3894)game.market();
        return game.read(c->{
            if(op==0x3894 && one(c,"SELECT count(*) FROM p9_trades WHERE owner=? AND qty>0",owner)==0)
                return View.none();
            var all=products(c,op==0x3894);
            if(op==0x3894)return page(all,1,32);
            if(op==0xB1CA){
                for(var p:all)if(p.id()==r.i(0))return stats(all,p.item(),p.id(),p.price(),p.stock());
                throw new IllegalArgumentException("expired product");
            }
            if(op==0x5D37){
                var e=entry(c,r.i(0),r.i(1));return stats(all,e.item(),0,0,e.qty());
            }
            int size=r.i(0),number=r.i(1);
            require(size>=1 && size<=24 && number>=1 && number<=4096 && r.i(9)>=0 && r.i(9)<=3);
            all.removeIf(p->!visible(p,r));
            Comparator<Product> sort=r.i(9)<2?Comparator.comparingLong(Product::price):Comparator.comparingInt(Product::level);
            all.sort((r.i(9)%2==1?sort.reversed():sort).thenComparingLong(Product::id));
            return page(all,number,size);
        });
    }
}
