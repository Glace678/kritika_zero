"""Track 2 acceptance. Only an ephemeral, self-started, loopback local server is supported.

--implemented-only runs the verified domain and TCP checks. Default also enforces the
unresolved native client gates; it must not report a fully green Track 2 by silently
substituting a direct SQL edit or a Java service call for pushing a button in-game.
"""

import argparse
import ctypes as C
import hashlib
import sqlite3
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
from concurrency_e2e import Runner
from gameplay_e2e import ROOT, SER, find_java, item_hash, op_hash16, read_wstr
from local_qa import LocalServer
from check_client_formulas import verify, native_lib

# A service fixture, deliberately labelled as such. Compile in the disposable test directory;
# this class cannot be reached through the game's network path and is not in server.jar.
JAVA = r"""
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.economy.*;
import org.jfzr.balance.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.*;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.StatusBundleCodec;

public class Track2LocalChecks {
    static void require(boolean x,String why){if(!x)throw new AssertionError(why);}
    interface Check{void run()throws Exception;}
    static void reject(Check v)throws Exception{try{v.run();}catch(IllegalArgumentException expected){return;}throw new AssertionError("Expected rejection");}
    static Object[] row(Database d,String sql,Object...args)throws Exception{
        try(var c=d.open();var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var r=q.executeQuery()){require(r.next(),"Fixture row missing");Object[] a=new Object[r.getMetaData().getColumnCount()];for(int i=0;i<a.length;i++)a[i]=r.getObject(i+1);return a;}}
    }
    static long n(Object o){return ((Number)o).longValue();}
    static long gold(Database d,long role)throws Exception{return n(row(d,"SELECT gold FROM game_character WHERE id=?",role)[0]);}
    static long count(Database d,long role,String item)throws Exception{return n(row(d,"SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0",role,item)[0]);}
    static void validRole(Database d,long role,String login)throws Exception{
        require(row(d,"SELECT a.login FROM account a JOIN game_character ch ON ch.account_id=a.id WHERE ch.id=?",role)[0].equals(login),"Not an isolated synthetic role");
    }
    static String gear(Database d,long role)throws Exception {
        String item="Eq_KS_001";
        // A synthetic escrow fixture, not claimed to be a dungeon drop. Do not write into a real player's inventory.
        try(var c=d.open();var tx=c.createStatement()){
            tx.execute("BEGIN IMMEDIATE");
            try{
                var grants=RewardInventory.give(c,role,item,1);long instance=grants.get(0).item().id();
                try(var q=c.prepareStatement("UPDATE character_inventory SET enhance_level=4,durability=19.75 WHERE id=? AND character_id=?")){q.setLong(1,instance);q.setLong(2,role);require(q.executeUpdate()==1,"Synthetic gear not found");}
                try(var q=c.prepareStatement("INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS','AttackPower',3.125,'synthetic-local-qa')")){q.setLong(1,instance);q.executeUpdate();}
                try(var q=c.prepareStatement("INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,2)")){q.setLong(1,instance);q.setLong(2,role);q.executeUpdate();}
                tx.execute("COMMIT");return Long.toString(instance);
            }catch(Exception|Error e){try{tx.execute("ROLLBACK");}catch(SQLException x){e.addSuppressed(x);}throw e;}
        }
    }
    static void testMail(Database d,long a,long b)throws Exception {
        var m=new MailService(d);var msgs=m.list(a);require(!msgs.isEmpty(),"Earned milestone mail missing");
        var h=msgs.get(0);require(!h.claimed(),"Preclaimed milestone");reject(()->m.read(b,h.id()));reject(()->m.remove(a,h.id()));
        m.read(a,h.id());reject(()->m.remove(a,h.id()));
        long g=gold(d,a),v=count(d,a,h.item());var barrier=new CyclicBarrier(2);var exec=Executors.newFixedThreadPool(2);
        try{
            Callable<Boolean> work=()->{barrier.await(5,TimeUnit.SECONDS);try{m.claim(a,h.id());return true;}catch(IllegalArgumentException denied){return false;}};
            var first=exec.submit(work);var second=exec.submit(work);
            require(first.get(10,TimeUnit.SECONDS)!=second.get(10,TimeUnit.SECONDS),"Concurrent mail claims did not deduplicate");
        }finally{exec.shutdownNow();}
        require(gold(d,a)==g+h.gold()&&count(d,a,h.item())==v+h.count(),"Attachment amounts");
        reject(()->m.claim(b,h.id()));reject(()->m.claim(a,h.id()));m.remove(a,h.id());
        require(m.list(a).stream().noneMatch(x->x.id()==h.id()),"Deleted milestone redelivered");
    }
    static String stats(Database d,long a,Path resources)throws Exception{
        var p=row(d,"SELECT ci.Id,ch.level FROM game_character ch JOIN ClassInfo ci ON cast(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1",a);
        var e=new EquipmentDao(d,resources.toString()).snapshot(a);
        var f=new PlayerStatusCalculator(d,resources.toString()).calculate((String)p[0],(int)n(p[1]),e);
        return f.values().get("AttackPower").toString();
    }
    static void worn(Database d,long a,Path resources)throws Exception{
        var gear=row(d,"SELECT e.instance_id,m.tab_index,m.slot_index,v.enhance_level FROM character_equipment e JOIN equipment_slot_map m ON m.slot=e.slot JOIN character_inventory v ON v.id=e.instance_id AND v.character_id=e.character_id AND v.equipped=1 WHERE e.character_id=? AND e.slot='MAIN_WEAPON'",a);
        long instance=n(gear[0]);String stone=EnhanceService.MATERIAL;
        var material=row(d,"SELECT slot_index FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 ORDER BY id LIMIT 1",a,stone);
        String before=stats(d,a,resources);long wallet=gold(d,a),stock=count(d,a,stone);
        var att=new EnhanceService(d,new Random(1701)).applyWorn(a,(int)n(gear[1]),(int)n(gear[2]),(int)n(material[0]),stone);
        require(att.item()==instance&&att.improved()&&att.level()==n(gear[3])+1&&"MAIN_WEAPON".equals(att.wornSlot()),"Worn enhancement not applied to exact item");
        require(wallet-att.fee()==gold(d,a)&&stock-1==count(d,a,stone),"Worn enhancement wrong costs");
        require(Double.parseDouble(stats(d,a,resources))>Double.parseDouble(before),"Worn panel attack did not improve");
        double after=Double.parseDouble(stats(d,a,resources));
        // Independent transport-layer observer. This verifies the normal outbound delta, not the unresolved native UI selector.
        try(var ctx=org.jfzr.game.GameContext.create(org.jfzr.config.ServerConfig.load())){
            var channel=new io.netty.channel.embedded.EmbeddedChannel();
            var self=new org.jfzr.session.Session("track2-worn-owner",channel,org.jfzr.session.Stage.GAME);
            try{
                self.account("qa_session_8701");self.characterId(Math.toIntExact(a));self.currentStage("Ep01Village");
                self.playerSerial(1701);self.villageEntry(true);
                org.jfzr.game.EnhanceSync.publishTarget(ctx,self,att,List.of());
                boolean equipment=false,panel=false,power=false;
                io.netty.buffer.ByteBuf packet;
                while((packet=channel.readOutbound())!=null){try{
                    int pos=packet.readerIndex();int size=packet.getUnsignedShortLE(pos),code=packet.getUnsignedShortLE(pos+4);
                    require(size==packet.readableBytes(),"Compressed test output unexpectedly");byte[] payload=new byte[size-6];packet.getBytes(pos+6,payload);
                    if(code==19427)equipment=true;
                    if(code==8730){var bundle=StatusBundleCodec.parse(payload);var value=bundle.values().get(ItemHash.of("attackpower"));
                        if(bundle.serial()==self.playerSerial()&&value!=null&&Double.compare(after,value)==0)panel=true;}
                    if(code==5132&&payload.length==8&&java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong()>0)power=true;
                }finally{packet.release();}}
                require(equipment&&panel&&power,"Worn publish omitted equipment, own attack, or town power");
            }finally{channel.finishAndReleaseAll();}
        }
        System.out.println("WORN="+before+"->"+after);
    }
    static void restore(Database d,long a,long b,long id)throws Exception{
        var svc=new BuyBackService(d);String v="Ep01VillageMerchant_Tanguri";
        var sale=svc.list(a,v).stream().filter(t->t.item().equals("Eq_KS_001")&&t.plus()==4).findFirst().orElseThrow();
        long g=gold(d,a);reject(()->svc.restore(b,v,sale.ticket()));reject(()->svc.restore(a,"absent-vendor",sale.ticket()));
        var restored=svc.restore(a,v,sale.ticket());require(restored.instance()==id&&restored.wallet()==g-sale.total(),"Escrow price/instance mismatch");
        var it=row(d,"SELECT enhance_level,durability,stack_count FROM character_inventory WHERE character_id=? AND id=?",a,id);
        require(n(it[0])==4&&((Number)it[1]).doubleValue()==19.75&&n(it[2])==sale.count(),"Equipment properties changed");
        require(((Number)row(d,"SELECT value FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND status_key='AttackPower'",id)[0]).doubleValue()==3.125,"Option lost");
        require(n(row(d,"SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?",id,a)[0])==2,"Blessing lost");
        reject(()->svc.restore(a,v,sale.ticket()));
    }
    static void salvage(Database d,long a,long b,Path resources,long candidate)throws Exception{
        var rec=row(d,"SELECT tab,slot_index FROM character_inventory WHERE id=? AND character_id=? AND equipped=0",candidate,a);
        var service=new DisassembleService(d,new SalvageFormulas(resources),new Random(1701));
        var slot=new DisassembleService.Slot((int)n(rec[0]),(int)n(rec[1]));
        long wallet=gold(d,a),old=count(d,a,EnhanceService.MATERIAL);
        reject(()->service.execute(a,List.of(slot,slot)));
        reject(()->service.execute(a,List.of(slot,new DisassembleService.Slot(0,99999))));
        require(gold(d,a)==wallet&&count(d,a,EnhanceService.MATERIAL)==old,"Rejected salvage was not atomic");
        var res=service.execute(a,List.of(slot));
        require(res.fee()>=1&&wallet-gold(d,a)==res.fee()&&count(d,a,EnhanceService.MATERIAL)>old,"Salvage fee or bonus");
        require(res.grants().stream().anyMatch(g->!g.item().itemId().equals(EnhanceService.MATERIAL)&&g.added()>0),"No canonical material granted");
        require(n(row(d,"SELECT count(*) FROM character_inventory WHERE id=? AND character_id=?",candidate,a)[0])==0,"Original equipment not consumed");
        System.out.println("SALVAGE=fee:"+res.fee()+",grant_changes:"+res.grants().size());
    }
    static void chat(Path data,long a,long b)throws Exception{
        System.setProperty("jfzr.config",data.getParent().resolve("test-only.properties").toString());
        try(var ctx=org.jfzr.game.GameContext.create(org.jfzr.config.ServerConfig.load())){
            var ca=new io.netty.channel.embedded.EmbeddedChannel();var cb=new io.netty.channel.embedded.EmbeddedChannel();
            var sa=new org.jfzr.session.Session("track2-test-a",ca,org.jfzr.session.Stage.GAME);
            var sb=new org.jfzr.session.Session("track2-test-b",cb,org.jfzr.session.Stage.GAME);
            try{
                int i=0;for(var peer:List.of(sa,sb)){i++;peer.account("qa_session_"+(8700+i));peer.characterId(Math.toIntExact(i==1?a:b));
                    peer.playerSerial(100+i);peer.currentStage("UnitTown");peer.villageEntry(true);ctx.sessions().add(peer);}
                var received=new HashSet<String>();
                ChatSync.Delivery deliver=(peer,display,message)->{require(!display.isBlank()&&message.equals("你好 &lt;"),"Unsafe event payload");received.add(peer.id());};
                require(ChatSync.broadcast(ctx,sa,"你好 <",deliver)==2&&received.equals(Set.of(sa.id(),sb.id())),"Same-town delivery");
                received.clear();sb.currentStage("OtherTown");
                require(ChatSync.broadcast(ctx,sa,"你好 <",deliver)==1&&received.equals(Set.of(sa.id())),"Other town received message");
                received.clear();for(var peer:List.of(sa,sb)){peer.villageEntry(false);peer.currentStage("SameMap");}
                require(ChatSync.broadcast(ctx,sa,"你好 <",deliver)==1&&received.equals(Set.of(sa.id())),"Independent dungeon rooms shared chat");
                received.clear();require(ChatSync.broadcast(ctx,sa,"你好 <",deliver)==1,"Fourth message not accepted");
                require(ChatSync.broadcast(ctx,sa,"你好 <",deliver)==0,"Flood limit failed");
            }finally{ctx.sessions().remove(sa);ctx.sessions().remove(sb);ca.finishAndReleaseAll();cb.finishAndReleaseAll();}
        }
        System.out.println("PASS=same-town,other-town,independent-rooms,flood");
    }
    public static void main(String[] args)throws Exception{
        if(args.length==2&&args[0].equals("--salvage-vectors")){
            var formulas=new SalvageFormulas(Path.of(args[1]));
            try(var r=new java.io.BufferedReader(new java.io.InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8))){
                for(String line;(line=r.readLine())!=null;){
                    String[] f=line.split("\\t",-1);if(f.length!=6)throw new IllegalArgumentException("Malformed test vector");
                    final double roll=Double.parseDouble(f[5]);
                    var fixed=new Random(1){public double nextDouble(){return roll;}};
                    var out=formulas.quote(f[0],Integer.parseInt(f[1]),f[2],f[3],f[4],fixed);
                    System.out.println(out.outputKey()+"\t"+out.fee());
                }
            }
            return;
        }
        Path file=Path.of(args[0]).toRealPath();require(file.getFileName().toString().equals("test-only.db")&&!Files.isSymbolicLink(Path.of(args[0])),"Requires fresh private test-only.db");
        System.setProperty("jfzr.config",file.getParent().resolve("test-only.properties").toString());
        var root=Path.of(args[1]).toRealPath();long a=Long.parseLong(args[2]),b=Long.parseLong(args[3]);String mode=args[4];
        var d=new Database(file.toString(),SoloBalance.from(new Properties()));validRole(d,a,"qa_session_8701");validRole(d,b,"qa_session_8702");
        if(mode.equals("chat")){chat(file,a,b);return;}
        if(mode.equals("seed")){System.out.println("FIXTURE="+gear(d,a));return;}
        if(mode.equals("salvage")){salvage(d,a,b,root,Long.parseLong(args[5]));return;}
        if(!mode.equals("complete"))throw new IllegalArgumentException("Unknown local QA mode");
        restore(d,a,b,Long.parseLong(args[5]));testMail(d,a,b);worn(d,a,root);
        require(ChatSync.plain(" 你好<& ").equals("你好&lt;&amp;"),"Chat escaping");
        reject(()->ChatSync.plain("x\nbad"));reject(()->ChatSync.plain("a".repeat(121)));
        System.out.println("SCOPE=service");System.out.println("PASS=escrow,mail,worn,chat-text");
    }
}
"""


def compile_checks(temporary, jar):
    src = temporary / "Track2LocalChecks.java"
    src.write_text(JAVA, encoding="utf-8")
    cp = os.pathsep.join([str(jar), *[str(p) for p in sorted((SER / "app/lib").glob("*.jar"))]])
    java = find_java()
    if javac := shutil.which("javac"):
        args = [javac, "-J-Xms256m", "-J-Xmx768m", "--release", "21"]
    else:
        args = [java, "-Xms256m", "-Xmx768m", "-jar", os.environ["ECJ_JAR"], "-21", "-nowarn"]
    cmd = [*args, "-encoding", "UTF-8", "-cp", cp, "-d", str(temporary), str(src)]
    subprocess.run(cmd, check=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return [
        java,
        "-Xms256m",
        "-Xmx768m",
        "-cp",
        os.pathsep.join([str(temporary), cp]),
        "Track2LocalChecks",
    ]


def initialize_salvage_reference(run, resources):
    run(
        "safety", b"io=nil;os=nil;debug=nil;require=nil;package=nil;load=nil;loadfile=nil;dofile=nil"
    )
    for name in ("PriceTable", "GetPrice", "GetDisassembleFee", "GetDisassembleOutputId"):
        f = resources / "Common/Script/Formula" / (name + ".lua")
        assert f.stat().st_size <= 1024 * 1024
        run(name, f.read_bytes())
    run(
        "quote",
        (
            b'function Random() return ROLL end; function Q(i,l,g,t,p,r) ROLL=r;re'
            b"turn GetDisassembleOutputId(i,l,g,t,p)..'\\t'..math.max(1,math.floor("
            b'GetDisassembleFee(i,l,g))) end'
        ),
    )


def get_native_quote(values, state, functions):
    get, pushtext, pushnum, pcall, tostr, settop = functions
    get(state, b"Q")
    for value in values:
        if isinstance(value, str):
            b = value.encode("utf-8")
            pushtext(state, b, len(b))
        else:
            pushnum(state, value)
    if pcall(state, 6, 1, 0, 0, None):
        raise ValueError("Invalid native salvage reference output")
    sz = C.c_size_t()
    addr = tostr(state, -1, C.byref(sz))
    if not addr:
        raise ValueError("Non-string reference quote")
    result = C.string_at(addr, sz.value).decode("utf-8")
    settop(state, 0)
    return result


def gather_salvage_vectors(database, quote):
    inputs = []
    reference = []
    con = sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        rows = con.execute("""SELECT DISTINCT Id,CAST(ItemLevel AS INTEGER),Grade,InventoryTab,EquipInfo_EquipPart FROM ItemInfo
                            WHERE InventoryTab='EQUIPMENT_TAB' AND Disassemblable='true' AND COALESCE(EquipInfo_EquipPart,'')<>''
                            AND COALESCE(Grade,'')<>'' AND CAST(ItemLevel AS INTEGER)>0 ORDER BY ItemLevel,Grade,Id""")
        for row in rows:
            for roll in (0.0125, 0.9375):
                values = (*row, roll)
                assert all(
                    not isinstance(v, str) or not any(c in v for c in "\t\r\n") for v in values
                )
                inputs.append("\t".join(map(str, values)))
                reference.append(quote(values))
    finally:
        con.close()
    return inputs, reference


def salvage_crosscheck(entry, database, resources):
    """Optional full definition check; the reference is the installed Lua runtime, not the Java code."""
    lib = native_lib()
    if lib is None:
        raise RuntimeError(
            "The optional independent salvage reference needs a real Lua 5.4 shared library"
        )
    ptr = C.c_void_p

    def sig(name, result, *args):
        fun = getattr(lib, name)
        fun.restype = result
        fun.argtypes = list(args)
        return fun

    new = sig("luaL_newstate", ptr)
    openlibs = sig("luaL_openlibs", None, ptr)
    close = sig("lua_close", None, ptr)
    load = sig("luaL_loadbufferx", C.c_int, ptr, C.c_char_p, C.c_size_t, C.c_char_p, C.c_char_p)
    pcall = sig("lua_pcallk", C.c_int, ptr, C.c_int, C.c_int, C.c_int, C.c_ssize_t, ptr)
    tostr = sig("lua_tolstring", ptr, ptr, C.c_int, C.POINTER(C.c_size_t))
    settop = sig("lua_settop", None, ptr, C.c_int)
    get = sig("lua_getglobal", C.c_int, ptr, C.c_char_p)
    pushtext = sig("lua_pushlstring", ptr, ptr, C.c_char_p, C.c_size_t)
    pushnum = sig("lua_pushnumber", None, ptr, C.c_double)
    state = new()
    if not state:
        raise MemoryError("Could not create a Lua reference runtime")
    try:
        openlibs(state)

        def run(name, src):
            if load(state, src, len(src), name.encode(), b"t") or pcall(state, 0, 0, 0, 0, None):
                raise RuntimeError("Lua could not initialize " + name)

        initialize_salvage_reference(run, resources)
        functions = get, pushtext, pushnum, pcall, tostr, settop
        def quote(values):
            return get_native_quote(values, state, functions)

        inputs, reference = gather_salvage_vectors(database, quote)
    finally:
        close(state)
    got = subprocess.check_output(
        [*entry, "--salvage-vectors", str(resources)], input="\n".join(inputs) + "\n", encoding="utf-8"
    ).splitlines()
    if not got or len(got) != len(reference) or got != reference:
        raise AssertionError("Salvage result differs from the installed Lua")
    return {
        "vectors": len(got),
        "definitions": len(got) // 2,
        "mismatches": 0,
        "sha256": hashlib.sha256("\n".join(got).encode()).hexdigest(),
    }


def list_headers(peer):
    # The same list request as the installed client. This harness cannot target a remote host.
    peer.send(61776, b"")
    b, _ = peer.until(38355)
    result, field, kind, count = struct.unpack_from("<IHHI", b)
    assert (result, field, kind) == (0, op_hash16("List"), 14652) and count <= 64
    pos = 12
    out = []
    for i in range(count):
        tag, typ, mid = struct.unpack_from("<HHQ", b, pos)
        pos += 12
        assert (tag, typ) == (op_hash16("item_" + str(i)), op_hash16("Apple::MailHeader"))
        title, pos = read_wstr(b, pos)
        sender, pos = read_wstr(b, pos)
        is_read, gold, dia, quartz = struct.unpack_from("<Bqqq", b, pos)
        pos += 25
        sample, pos = read_wstr(b, pos)
        claimed = b[pos]
        pos += 1
        category, pos = read_wstr(b, pos)
        dtf, dtt, expire = struct.unpack_from("<HHq", b, pos)
        pos += 12
        sealed = b[pos]
        pos += 1
        grade, pos = read_wstr(b, pos)
        assert (
            category == "SYSTEM"
            and (dtf, dtt) == (op_hash16("ExpireDate"), 30425)
            and expire > 0
            and dia == quartz == sealed == 0
        )
        out.append((mid, title, claimed, gold, sample))
    assert pos == len(b)
    return out


def read_local_mail(peer, mid):
    # This function is only called with our own LocalServer client and its own synthetic milestone.
    peer.send(0x9CCC, struct.pack("<Q", mid))
    body, _ = peer.until(0xCB66)
    result, member, clazz, serial, sender, kind = struct.unpack_from("<IHHQQi", body)
    assert (result, member, clazz, serial, sender, kind) == (
        0,
        op_hash16("Contents"),
        op_hash16("Apple::MailContents"),
        mid,
        0,
        0,
    )
    message, pos = read_wstr(body, 28)
    gold, dia, quartz, items, array, n = struct.unpack_from("<qqqHHI", body, pos)
    pos += 32
    assert (
        message
        and (gold, dia, quartz) == (90, 0, 0)
        and (items, array, n) == (op_hash16("Items"), 14652, 1)
    )
    elem, typ, flags, item, _preview, quantity = struct.unpack_from("<HHHIQi", body, pos)
    pos += 22
    assert (elem, typ, flags, item, quantity) == (
        op_hash16("item_0"),
        op_hash16("Apple::Item"),
        0,
        item_hash("Event_Bind_EnhanceStone"),
        1,
    )
    grade, _ = read_wstr(body, pos)
    assert grade == "MIDDLE"
    name, typ, date = struct.unpack_from("<HHq", body, len(body) - 12)
    assert (name, typ) == (op_hash16("SendDate"), 30425) and date > 0


# The companion p3_crafting_economy_e2e.py now exercises native RebuyItem, GetAttachments and MailRemove.
PENDING = (
    "equipped_enhancement_native_selector_and_immediate_packet",
    "native_disassembly",
    "two_client_native_chat",
)


def check_earned_milestone_mail(s, a, report):
    assert a.login() == (True, "Ep01Stage01")
    before = {
        row[0]
        for row in s.query("SELECT id FROM character_inventory WHERE character_id=?", (a.cid,))
    }
    a.visible_loot = set()
    a.dungeon("Ep01Stage01", True)
    assert s.query("SELECT level FROM game_character WHERE id=?", (a.cid,))[0][0] >= 3
    initial = list_headers(a.g)
    assert (
        initial
        and initial[0][2] == 0
        and initial[0][3] > 0
        and initial[0][4] == "Event_Bind_EnhanceStone"
    )
    read_local_mail(a.g, initial[0][0])
    report["native_mail_list_and_contents_for_real_milestone"] = True
    return before


def check_fixture_sale_and_salvage(s, a, report, before, cmd):
    fixture = int(next(l[8:] for l in cmd("seed") if l.startswith("FIXTURE=")))
    gear = s.query(
        "SELECT tab,slot_index FROM character_inventory WHERE character_id=? AND id=?",
        (a.cid, fixture),
    )[0]
    vendor = item_hash("Ep01VillageMerchant_Tanguri")
    a.g.send(0xBE87, struct.pack("<IIII", vendor, *gear, 1))
    ack, _ = a.g.until(0x8A17)
    assert struct.unpack_from("<I", ack)[0] == 0
    lines = cmd("complete", fixture)
    assert "PASS=escrow,mail,worn,chat-text" in lines
    report["native_equipment_sale"] = True
    report["domain"] = {
        "equipped_enhance": next(x[5:] for x in lines if x.startswith("WORN=")),
        "unchanged_rebuy_instance_and_modifiers": True,
        "immediate_embedded_equipment_own_attack_town_power": True,
        "one_claim_across_concurrent_calls": True,
        "delete_does_not_resend": True,
        "text_validation": True,
    }
    assert not list_headers(a.g)
    candidates = s.query(
        "SELECT v.id FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.equipped=0 AND v.stack_count=1 AND i.Disassemblable='true' AND i.InventoryTab='EQUIPMENT_TAB' AND COALESCE(i.EquipInfo_EquipPart,'')<>'' ORDER BY v.id",
        (a.cid,),
    )
    earned = next((x[0] for x in candidates if x[0] != fixture and x[0] not in before), None)
    lines = cmd("salvage", earned if earned is not None else fixture)
    report["domain"]["canonical_salvage"] = next(
        x[8:] for x in lines if x.startswith("SALVAGE=")
    )
    report["domain"]["salvage_source"] = (
        "earned_dungeon_drop" if earned is not None else "explicit_synthetic_fixture"
    )


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "client-overlay", "work-dir"):
        p.add_argument("--" + k, required=True, type=Path)
    p.add_argument(
        "--implemented-only",
        action="store_true",
        help="Return success for the explicitly implemented subset only",
    )
    p.add_argument(
        "--salvage-vectors-only",
        action="store_true",
        help="Only compare all database salvage definitions with a native Lua reference",
    )
    args = p.parse_args()
    work = args.work_dir.resolve()
    work.mkdir(exist_ok=True, parents=True)
    tmp = work / "track2-local-java"
    tmp.mkdir()
    jar = args.jar.resolve()
    entry = compile_checks(tmp, jar)
    if args.salvage_vectors_only:
        print(json.dumps(salvage_crosscheck(entry, args.db, args.resource_root.resolve())))
        return 0
    report = {
        "formula_python": verify(jar, args.client_overlay, "python"),
        "incomplete_native_acceptance": list(PENDING),
    }
    with LocalServer(jar, args.db, args.resource_root, work) as s:
        a = Runner(s, 8701)
        b = Runner(s, 8702)
        try:
            before = check_earned_milestone_mail(s, a, report)

            def cmd(mode, *extra):
                r = subprocess.run(
                    [
                        *entry,
                        str(s.db),
                        str(args.resource_root.resolve()),
                        str(a.cid),
                        str(b.cid),
                        mode,
                        *map(str, extra),
                    ],
                    check=True,
                    cwd=work,
                    encoding="utf-8",
                    errors="replace",
                    stdout=subprocess.PIPE,
                )
                return r.stdout.splitlines()

            check_fixture_sale_and_salvage(s, a, report, before, cmd)
        finally:
            a.close()
            b.close()
    s.verify_log()
    report["zero_server_errors"] = True
    chat_lines = cmd("chat")
    assert "PASS=same-town,other-town,independent-rooms,flood" in chat_lines
    report["domain"]["embedded_two_role_chat_scope_and_flood"] = True
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if args.implemented_only or not PENDING else 2


if __name__ == "__main__":
    sys.exit(main())
