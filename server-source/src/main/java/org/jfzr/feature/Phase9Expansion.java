package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;
import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;
import org.jfzr.physics.ServerPhysicsWorld;

/** Opt-in, local policy only. Every destructive operation is conditional on server-owned state. */
final class Phase9Expansion {
    private final Phase9Endgame game;
    private final long owner;
    private final long now;
    final Phase9ResponseData data=new Phase9ResponseData();

    Phase9Expansion(Phase9Endgame game) {
        this.game=game;
        owner=game.who;
        now=game.now();
    }

    static void install(Statement s) throws SQLException {
        for(String sql:List.of(
                "p9_force_stats(owner INTEGER,k INTEGER,name TEXT,applied INTEGER NOT NULL,pending INTEGER NOT NULL,"
                        +"PRIMARY KEY(owner,k,name))",
                "p9_cube_roll(owner INTEGER,slot INTEGER,name TEXT,value REAL NOT NULL,PRIMARY KEY(owner,slot))",
                "p9_cubes(owner INTEGER,slot INTEGER,locked INTEGER,grade INTEGER,PRIMARY KEY(owner,slot))",
                "p9_pet_repeat(owner INTEGER,slot INTEGER,PRIMARY KEY(owner,slot))",
                "p9_traits(owner INTEGER,k TEXT,v INTEGER NOT NULL CHECK(v>=0),PRIMARY KEY(owner,k))",
                "p9_souls(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,kind TEXT,identified INTEGER DEFAULT 0,"
                        +"equipped INTEGER DEFAULT 0,lvl INTEGER DEFAULT 0)",
                "p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,item TEXT,qty INTEGER CHECK(qty>=0),"
                        +"price INTEGER CHECK(price>0),expires INTEGER)",
                "p9_tickets(id INTEGER PRIMARY KEY,owner INTEGER,created INTEGER,title TEXT,content TEXT,category INTEGER)",
                "p9_pet_storage(oid INTEGER PRIMARY KEY,owner INTEGER,kind TEXT,n INTEGER)",
                "p9_selection(owner INTEGER PRIMARY KEY,kind INTEGER,id TEXT,active INTEGER,expires INTEGER)",
                "p9_wire_statistics(owner INTEGER,op INTEGER,accepted INTEGER,denied INTEGER,last_at INTEGER,"
                        +"PRIMARY KEY(owner,op))"))
            s.execute("CREATE TABLE IF NOT EXISTS "+sql);
        s.execute("CREATE INDEX IF NOT EXISTS p9_soul_owner ON p9_souls(owner)");
        s.execute("CREATE INDEX IF NOT EXISTS p9_product_owner ON p9_trades(owner,expires)");
    }

    static void observe(Phase9Endgame g,int opcode,boolean success) throws Exception {
        g.write(c->exec(c,"INSERT INTO p9_wire_statistics VALUES(?,?,?,?,?) ON CONFLICT(owner,op) DO UPDATE SET "
                +"accepted=accepted+excluded.accepted,denied=denied+excluded.denied,last_at=excluded.last_at",
                g.who,opcode,success?1:0,success?0:1,g.now()));
    }

    private static String text(Connection c,String sql,Object... args) throws SQLException {
        try(var q=c.prepareStatement(sql)){
            for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);
            try(var r=q.executeQuery()){require(r.next());String s=r.getString(1);require(s!=null);return s;}
        }
    }

    private void add(Connection c,String k,int delta) throws SQLException {
        if(delta<0) {
            require(exec(c,"UPDATE p9_traits SET v=v+? WHERE owner=? AND k=? AND v>=?",delta,owner,k,-delta)==1);
        } else {
            exec(c,"INSERT INTO p9_traits VALUES(?,?,?) ON CONFLICT(owner,k) DO UPDATE SET v=v+excluded.v",
                    owner,k,delta);
        }
    }

    private String take(Connection c,int slot,int tab,int n,String pattern) throws Exception {
        require(slot>=0 && slot<4096 && n>=1 && n<=9999);
        String sql="SELECT id,item_id,tab FROM character_inventory WHERE character_id=? AND slot_index=?"
                +" AND equipped=0 AND stack_count>=? AND item_id GLOB ?";
        long id=0;String item=null;
        try(var q=c.prepareStatement(sql)){
            q.setLong(1,owner);q.setInt(2,slot);q.setInt(3,n);q.setString(4,pattern);
            try(var r=q.executeQuery()){
                while(r.next()){
                    if(tab>=0 && r.getInt(3)!=tab)continue;
                    require(item==null);item=r.getString(2);id=r.getLong(1);
                }
            }
        }
        require(item!=null);
        if(exec(c,"DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",id,owner,n)==0)
            require(exec(c,"UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?"
                    +" AND character_id=? AND stack_count>?",n,id,owner,n)==1);
        return item;
    }

    private int materials(Connection c,List<Phase9Wire.Trace> list,String pattern) throws Exception {
        require(!list.isEmpty());int total=0;
        for(var t:list){
            total=Math.addExact(total,t.count());require(total<=100);
            take(c,t.slot(),t.tab(),t.count(),pattern);
        }
        return total;
    }

    int execute(Phase9Wire.Request r,ServerPhysicsWorld world,int actor,long nanos) throws Exception {
        int op=r.shape().opcode();
        switch(op){
            case 0x3C1B:
                require(world!=null && world.canFish(actor,nanos));
                return game.write(c->{
                    long t=one(c,"SELECT at FROM p9_fishing WHERE owner=? AND actor=?",owner,actor);
                    require(now>=t && now-t<=20 && r.i(1)>=0);
                    for(int slot:r.<Integer>list(0))
                        require(one(c,"SELECT count(*) FROM character_inventory WHERE character_id=?"
                                +" AND slot_index=? AND item_id LIKE '%Bait%' AND stack_count>0",owner,slot)>0);
                    return 1;
                });
            case 0xD652:
                var catalog=game.forces();
                return game.write(c->activate(c,r,catalog));
            case 0x1192:
                game.change(r.i(0),r.i(1),data);
                // The local profile stores one pending roll. It does not claim a stat until it has been saved.
                data.forceSaved=false;
                return r.i(1);
            case 0x0C24:game.uproot(r.i(0));return r.i(0);
            case 0xCCEF:return game.write(c->explore(c,r));
            case 0x3356:
                if(r.oid(0)>0){game.buy(r.oid(0),r.i(1),UUID.randomUUID());return r.i(1);}
                break;
            case 0x4498,0x5D37,0xB1CA,0x3894:
                data.market=new Phase9Auction(game).lookup(r);
                return data.market.rows().size();
            default:break;
        }
        return game.write(c->switch(r.shape().system()){
            case "Collection" -> collection(c,r);
            case "Market" -> trade(c,r);
            case "Plant" -> garden(c,r);
            case "Petition" -> petition(c,r);
            default -> throw new IllegalArgumentException("unsupported endgame operation");
        });
    }

    private int activate(Connection c,Phase9Wire.Request r,Phase9ForceCatalog catalog) throws Exception {
        int cube=r.i(0),lockedSlot=r.i(1),locked=r.i(2);
        // CubeIndex is a slot, not ForceIdHash. Limits: PowerOfChaosInfo.xml, MaxCubeCount=5.
        require(cube>=0 && cube<5 && lockedSlot>=-1 && lockedSlot<5);
        require(one(c,"SELECT count(*) FROM p9_force WHERE owner=?",owner)>0);
        exec(c,"INSERT INTO p9_cubes VALUES(?,?,?,1) ON CONFLICT(owner,slot) DO UPDATE SET locked=excluded.locked",
                owner,cube,locked!=0?lockedSlot:-1);
        // The original CLI models one active force per unlocked cube. Bind only if not already assigned.
        if(one(c,"SELECT count(*) FROM p9_force WHERE owner=? AND cube=?",owner,cube)==0){
            exec(c,"UPDATE p9_force SET cube=? WHERE owner=? AND k=(SELECT k FROM p9_force"
                    +" WHERE owner=? AND cube<0 ORDER BY k LIMIT 1)",cube,owner,owner);
        }
        catalog.activate(c,owner,cube,locked!=0);
        try(var q=c.prepareStatement("SELECT a.slot,a.grade,coalesce(r.name,''),coalesce(r.value,0) FROM p9_cubes a"
                +" LEFT JOIN p9_cube_roll r ON r.owner=a.owner AND r.slot=a.slot WHERE a.owner=? ORDER BY a.slot")){
            q.setLong(1,owner);
            try(var rows=q.executeQuery()){
                while(rows.next())data.cubes.add(new Phase9ResponseData.Cube(rows.getInt(1),rows.getInt(2),
                        rows.getString(3),rows.getFloat(4)));
            }
        }
        return cube;
    }
    private Phase9ResponseData.Pet pet(Connection c,int slot,int tier,long ready,boolean repeat) throws Exception {
        String id=text(c,"SELECT collection_id FROM p4_account_collection WHERE category='PET'"
                +" AND account_id=(SELECT account_id FROM game_character WHERE id=?) ORDER BY collection_id LIMIT 1 OFFSET ?",
                owner,slot);
        long serial=one(c,"SELECT coalesce(max(item_serial),0) FROM character_inventory"
                +" WHERE character_id=? AND item_id=? AND tab=11",owner,id);
        return new Phase9ResponseData.Pet(serial,id,tier,ready,repeat);
    }
    private int explore(Connection c,Phase9Wire.Request r) throws Exception {
        int tier=r.i(0),slot=r.i(1);boolean repeat=r.i(2)==1;
        require(tier>=1 && tier<=5 && slot>=0 && slot<3);
        require(one(c,"SELECT level FROM game_character WHERE id=?",owner)>=tier*5);
        long ready=now+600*tier;
        data.pet=pet(c,slot,tier,ready,repeat);
        require(exec(c,"INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",owner,slot,tier,ready)==1);
        exec(c,"DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?",owner,slot);
        if(repeat)exec(c,"INSERT INTO p9_pet_repeat VALUES(?,?)",owner,slot);
        return slot;
    }

    private int garden(Connection c,Phase9Wire.Request r) throws Exception {
        switch(r.shape().opcode()){
            case 0xB4D4 -> {
                int n=materials(c,r.list(0),"*Plant*Food*");
                require(exec(c,"UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND ready>?",
                        now,n*15,owner,r.i(1),now)==1);
                return n;
            }
            case 0xF077 -> {
                require(r.i(1)>=0 && r.i(2)>=0);
                require(exec(c,"UPDATE p9_garden SET ready=? WHERE owner=? AND slot=? AND ready<?",
                        now+60,owner,r.i(0),now-86400)==1);
                game.gold(c,-5);return 1;
            }
            case 0xFCA0 -> {
                require(r.i(0)>=1 && r.i(0)<=100);
                require(one(c,"SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k='harvests'",owner)
                        >=r.i(0)*5L);
                claim(c,"garden:"+r.i(0));return 1;
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void claim(Connection c,String key) throws Exception {
        require(exec(c,"INSERT OR IGNORE INTO p9_traits VALUES(?,?,1)",owner,"claim:"+key)==1);
        game.credit(c,"P9_Essence",1);
    }

    private int petition(Connection c,Phase9Wire.Request r) throws Exception {
        switch(r.shape().opcode()){
            case 0xC50F -> {
                require(!r.text(0).isBlank() && !r.text(1).isBlank() && r.text(0).length()<=120
                        && r.i(2)>=0 && r.i(2)<=100);
                require(one(c,"SELECT count(*) FROM p9_tickets WHERE owner=? AND created>?",owner,now-60)==0);
                return exec(c,"INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
                        owner,now,r.text(0),r.text(1),r.i(2));
            }
            case 0x54C1 -> {
                Map<Integer,Integer> pets=r.map(1);require(!pets.isEmpty() && pets.size()<=3);
                int result=0;
                for(int slot:pets.keySet()){
                    int tier=(int)one(c,"SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                            owner,slot,now);
                    require(exec(c,"DELETE FROM p9_explore WHERE owner=? AND slot=?",owner,slot)==1);
                    boolean repeat=one(c,"SELECT count(*) FROM p9_pet_repeat WHERE owner=? AND slot=?",owner,slot)>0;
                    if(repeat){
                        long next=now+600*tier;
                        data.pet=pet(c,slot,tier,next,true);
                        require(exec(c,"INSERT INTO p9_explore VALUES(?,?,?,?)",owner,slot,tier,next)==1);
                    }
                    result+=tier;
                }
                game.credit(c,"P9_Essence",result);game.gold(c,25L*result);return result;
            }
            case 0xDF8A -> {
                String item=text(c,"SELECT kind FROM p9_pet_storage WHERE oid=? AND owner=?",r.oid(0),owner);
                int n=(int)one(c,"SELECT n FROM p9_pet_storage WHERE oid=? AND owner=?",r.oid(0),owner);
                require(exec(c,"DELETE FROM p9_pet_storage WHERE oid=? AND owner=?",r.oid(0),owner)==1);
                if(r.i(1)==1)game.credit(c,item,n);
                return n;
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private int trade(Connection c,Phase9Wire.Request r) throws Exception {
        if(r.shape().opcode()==0x7373)return new Phase9Auction(game).register(c,r);
        long oid=r.oid(0);require(oid<0 && oid!=Long.MIN_VALUE);oid=-oid;
        String item=text(c,"SELECT item FROM p9_trades WHERE oid=? AND qty>0",oid);
        long seller=one(c,"SELECT owner FROM p9_trades WHERE oid=?",oid);
        if(r.shape().opcode()==0x9E6C){
            require(seller==owner);int n=(int)one(c,"SELECT qty FROM p9_trades WHERE oid=?",oid);
            require(exec(c,"DELETE FROM p9_trades WHERE oid=? AND owner=?",oid,owner)==1);
            game.credit(c,item,n);return n;
        }
        require(seller!=owner);int n=r.i(1);require(n>0 && n<=12);
        long cost=Math.multiplyExact(one(c,"SELECT price FROM p9_trades WHERE oid=?",oid),n);
        require(exec(c,"UPDATE p9_trades SET qty=qty-? WHERE oid=? AND qty>=? AND expires>?",n,oid,n,now)==1);
        game.gold(c,-cost);require(exec(c,"UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
                cost,seller,cost)==1);
        game.credit(c,item,n);return n;
    }

    private int collection(Connection c,Phase9Wire.Request r) throws Exception {
        int op=r.shape().opcode();long acct=one(c,"SELECT account_id FROM game_character WHERE id=?",owner);
        return switch(op){
            case 0x24FC,0x3913,0x0BA8,0x4C4B,0x9D6A,0x632F,0x4496 -> soul(c,r);
            case 0x2267,0xAA10,0x70E6,0xB7E4,0x5B01 -> crest(c,r);
            case 0xE292,0x70F6,0xE9F1,0x31E4,0x9631 -> appearance(c,r,acct);
            case 0x38E8 -> {
                require(one(c,"SELECT count(*) FROM p4_account_collection WHERE account_id=? AND collection_id=?"
                        +" AND category='NPC_SUMMON'",acct,r.text(1))==1);
                claim(c,"npc:"+r.text(1));yield 1;
            }
            default -> cards(c,r,acct);
        };
    }

    private int appearance(Connection c,Phase9Wire.Request r,long acct) throws Exception {
        switch(r.shape().opcode()){
            case 0xE292 -> {
                require(exec(c,"UPDATE p9_selection SET active=? WHERE owner=? AND expires>?",r.i(0),owner,now)==1);
                return r.i(0);
            }
            case 0x70F6 -> {return exec(c,"DELETE FROM p9_selection WHERE owner=? AND expires<=?",owner,now);}
            case 0xE9F1 -> {
                require(one(c,"SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                        +" AND collection_id=? AND category='TRANSFORM'",acct,r.text(0))>0);
                return exec(c,"INSERT OR REPLACE INTO p9_selection VALUES(?,?,?,0,?)",owner,r.i(1),r.text(0),Long.MAX_VALUE);
            }
            default -> {
                String id=take(c,r.i(0),-1,1,"*Transform*");
                return exec(c,"INSERT OR REPLACE INTO p9_selection VALUES(?,0,?,?,?)",
                        owner,id,r.shape().opcode()==0x9631?1:0,now+3600);
            }
        }
    }

    private String fromItem(Connection c,String item,String key) throws SQLException {
        return text(c,"SELECT UsableInfo_Params_value FROM ItemInfo WHERE Id=? AND UsableInfo_Params_key=?"
                +" AND coalesce(UsableInfo_Params_value,'')!='' ORDER BY rowid LIMIT 1",item,key);
    }

    private int crest(Connection c,Phase9Wire.Request r) throws Exception {
        int op=r.shape().opcode();String item;
        if(op==0xB7E4){
            int a=org.jfzr.util.InventoryTabIndex.of(r.text(0)),b=org.jfzr.util.InventoryTabIndex.of(r.text(2));
            require(a<12 && b<12);
            String first=take(c,r.i(1),a,1,"Material_Crest_NormalGrowth*");
            require(first.startsWith("Material_Crest_NormalGrowth"));
            take(c,r.i(3),b,1,"Material_Crest_AdvancedGrowth*");
            data.crest=text(c,"SELECT Id FROM ItemInfo WHERE UsableInfo_Params_key='CrestId'"
                    +" AND Id GLOB 'CrestMaker_*_Bind' ORDER BY Id LIMIT 1");
            game.credit(c,data.crest,1);return 1;
        }
        if(op==0x5B01){
            item=take(c,r.i(0),1,1,"*Crest*");
            data.crest=fromItem(c,item,"CrestId");
            add(c,"crest:"+data.crest,1);return 1;
        }
        item=r.text(op==0x2267?1:0);
        require(one(c,"SELECT v FROM p9_traits WHERE owner=? AND k=?",owner,"crest:"+item)>0);
        if(op==0x2267){
            int n=materials(c,r.list(0),"Material_Crest_*Growth*");add(c,"enhance:"+item,n);return n;
        }
        if(op==0x70E6)return exec(c,"DELETE FROM p9_traits WHERE owner=? AND k=?",owner,"growth:"+item);
        require(r.i(2)>0 && r.i(2)<=10 && r.i(1)>=0 && r.i(1)<=3);
        game.consume(c,"P9_Essence",r.i(2));add(c,"growth:"+item,r.i(2));return r.i(2);
    }

    private Phase9ResponseData.Soul readSoul(Connection c,long id) throws SQLException {
        try(var q=c.prepareStatement("SELECT kind,lvl,identified,equipped FROM p9_souls WHERE owner=? AND oid=?")){
            q.setLong(1,owner);q.setLong(2,id);
            try(var rows=q.executeQuery()){
                require(rows.next());
                return new Phase9ResponseData.Soul(id,owner,rows.getString(1),rows.getInt(2),
                        rows.getInt(3)==1,rows.getInt(4)==1);
            }
        }
    }
    private void createSoul(Connection c,String kind,int level) throws SQLException {
        require(one(c,"SELECT count(*) FROM SoulInfo WHERE Id=?",kind)>0);
        exec(c,"INSERT INTO p9_souls(owner,kind,lvl) VALUES(?,?,?)",owner,kind,level);
        data.added.add(readSoul(c,one(c,"SELECT last_insert_rowid()")));
    }
    private int openStones(Connection c,Phase9Wire.Request r) throws Exception {
        int n=r.i(1);require(n>=1 && n<=20);
        require(one(c,"SELECT count(*) FROM p9_souls WHERE owner=?",owner)+n<=256);
        String item=take(c,r.i(0),1,n,"*Soul*");
        String kind=fromItem(c,item,"SoulId");
        for(int i=0;i<n;i++){
            String id=kind.equals("RANDOM")?text(c,"SELECT Id FROM SoulInfo WHERE Grade="
                    +"(SELECT Grade FROM ItemInfo WHERE Id=? LIMIT 1) ORDER BY random() LIMIT 1",item):kind;
            createSoul(c,id,0);
        }
        return n;
    }
    private int singleSoul(Connection c,Phase9Wire.Request r) throws Exception {
        int op=r.shape().opcode();long id=r.oid(0);
        if(op==0x0BA8){
            game.consume(c,"P9_Essence",1);
            require(exec(c,"UPDATE p9_souls SET lvl=lvl+1 WHERE owner=? AND oid=? AND lvl<15",owner,id)==1);
            data.points=(int)one(c,"SELECT n FROM p9_goods WHERE owner=? AND item='P9_Essence'",owner);
        } else {
            int enabled=op==0x4C4B?1:0;
            if(enabled==1)exec(c,"UPDATE p9_souls SET equipped=0 WHERE owner=?",owner);
            require(exec(c,"UPDATE p9_souls SET equipped=? WHERE owner=? AND oid=? AND identified=1",
                    enabled,owner,id)==1);
        }
        data.added.add(readSoul(c,id));
        return 1;
    }
    private int identify(Connection c,Phase9Wire.Request r) throws SQLException {
        List<Long> ids=r.list(0);
        if(r.i(1)==1){
            ids=new ArrayList<>();
            try(var q=c.prepareStatement("SELECT oid FROM p9_souls WHERE owner=? AND identified=0 ORDER BY oid LIMIT 257")){
                q.setLong(1,owner);
                try(var rows=q.executeQuery()){while(rows.next())ids.add(rows.getLong(1));}
            }
        }
        require(!ids.isEmpty() && ids.size()<=256);
        for(long id:ids){
            require(exec(c,"UPDATE p9_souls SET identified=1 WHERE owner=? AND oid=? AND identified=0",owner,id)==1);
            data.added.add(readSoul(c,id));
        }
        return ids.size();
    }
    private int soul(Connection c,Phase9Wire.Request r) throws Exception {
        int op=r.shape().opcode();
        if(op==0x4496)return openStones(c,r);
        if(op==0x4C4B || op==0x9D6A || op==0x0BA8)return singleSoul(c,r);
        if(op==0x632F)return identify(c,r);
        List<Long> ids;
        if(op==0x24FC){
            Map<Integer,List<Long>> groups=r.map(0);
            require(groups.size()==1);
            data.group=groups.keySet().iterator().next();
            ids=groups.get(data.group);require(ids.size()==3);
        }else ids=r.list(0);
        require(!ids.isEmpty() && ids.size()<=64);
        String kind=null;
        for(long oid:ids){
            var row=readSoul(c,oid);
            require(!row.equipped() && (op!=0x24FC || kind==null || kind.equals(row.kind())));
            kind=row.kind();data.deleted.add(row);
            require(exec(c,"DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0",owner,oid)==1);
        }
        if(op==0x24FC)createSoul(c,kind,1);
        if(op==0x3913)game.credit(c,"P9_Essence",ids.size());
        return ids.size();
    }

    private void mint(Connection c,long acct,String key,int n) throws SQLException {
        require(n>=1 && n<=999);
        exec(c,"INSERT INTO account_login_card(account_id,card_id,count) VALUES(?,?,?)"
                +" ON CONFLICT(account_id,card_id) DO UPDATE SET count=count+excluded.count",acct,key,n);
    }

    private int cards(Connection c,Phase9Wire.Request r,long acct) throws Exception {
        int op=r.shape().opcode();
        if(op==0x544F || op==0x9510){
            int n=r.i(1);require(n>0 && n<=999);
            if(op==0x544F){
                require(exec(c,"UPDATE account_login_card SET count=count-?,level=level+1 WHERE account_id=?"
                        +" AND card_id=? AND count>? AND level<15 AND level+1=?",n,acct,r.text(0),n,n)==1);
            } else {
                require(exec(c,"UPDATE account_login_card SET count=count-? WHERE account_id=? AND card_id=?"
                        +" AND count>=?",n,acct,r.text(0),n)==1);
                add(c,"points",n);
            }
            return n;
        }
        if(op==0x4FBB){
            String card=take(c,r.i(0),1,r.i(1),"Card_*");mint(c,acct,card,r.i(1));return r.i(1);
        }
        if(op==0x7151 || op==0x135B){
            int n=r.i(1);require(n>0 && n<=50);
            String id=text(c,"SELECT Id FROM RandomCardInfo WHERE Id=? LIMIT 1",r.text(0));
            add(c,"points",-n*3);
            if(op==0x135B)id=text(c,"SELECT Id FROM RandomCardInfo ORDER BY random() LIMIT 1");
            mint(c,acct,id,n);return n;
        }
        if(op==0xF3B8 || op==0x1CDC){
            String[] grades={"LOW","MIDDLE","HIGH","RARE","LEGENDARY","MYTH"};
            require(r.i(0)>=0 && r.i(0)<grades.length);
            String grade=grades[r.i(0)];
            if(op==0x1CDC)return confirm(c,acct,grade,null);
            int total=0;
            try(var q=c.prepareStatement("SELECT card_id,count FROM account_login_card WHERE account_id=?"
                    +" AND count>1 AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)")){
                q.setLong(1,acct);q.setString(2,grade);
                try(var rows=q.executeQuery()){while(rows.next())total=Math.addExact(total,rows.getInt(2)-1);}
            }
            require(total>0);
            exec(c,"UPDATE account_login_card SET count=1 WHERE account_id=? AND count>1"
                    +" AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)",acct,grade);
            add(c,"points",total);return total;
        }
        if(op==0x9077)return confirm(c,acct,null,r.oid(0));
        require(op==0xB5E2);
        add(c,"points",-1);
        String id=text(c,"SELECT Id FROM RandomCardInfo ORDER BY random() LIMIT 1");
        require(exec(c,"UPDATE account_login_redraw_card SET card_hash=?,redraw_count=redraw_count+1"
                +" WHERE account_id=? AND oid_card=? AND redraw_count<5 AND expiration_time IS NULL",
                OpcodeHash.hash(id),acct,r.oid(0))==1);
        return 1;
    }

    private int confirm(Connection c,long acct,String grade,Long oid) throws SQLException {
        Map<Long,String> cards=new HashMap<>();Map<Long,String> ids=new LinkedHashMap<>();
        try(var q=c.prepareStatement("SELECT DISTINCT Id FROM RandomCardInfo WHERE ? IS NULL OR Grade=?")){
            q.setString(1,grade);q.setString(2,grade);
            try(var rows=q.executeQuery()){
                while(rows.next()){
                    String id=rows.getString(1);long key=OpcodeHash.hash(id);
                    require(cards.put(key,id)==null);
                }
            }
        }
        try(var q=c.prepareStatement("SELECT oid_card,card_hash FROM account_login_redraw_card"
                +" WHERE account_id=? AND expiration_time IS NULL AND (? IS NULL OR oid_card=?)")){
            q.setLong(1,acct);q.setObject(2,oid);q.setObject(3,oid);
            try(var rows=q.executeQuery()){
                while(rows.next()){
                    String id=cards.get(rows.getLong(2));if(id!=null)ids.put(rows.getLong(1),id);
                }
            }
        }
        require(!ids.isEmpty());
        for(var e:ids.entrySet()){
            require(exec(c,"DELETE FROM account_login_redraw_card WHERE account_id=? AND oid_card=?",acct,e.getKey())==1);
            mint(c,acct,e.getValue(),1);
        }
        return ids.size();
    }
}
