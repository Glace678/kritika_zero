package org.jfzr.balance;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.launcher.ExperiencePolicy;

/** Read-only offline evidence adapter; emits only aggregates. Pity trial transactions live in
 * a separate in-memory SQLite database. Not loaded by the game or registered as a network action. */
public final class WorldBalanceAudit {
  private WorldBalanceAudit(){}
  public static void main(String[] args)throws Exception{
    if(args.length!=2)throw new IllegalArgumentException("WorldBalanceAudit <catalog.db> <actual-config.properties>");
    Properties props=new Properties();
    try(var in=java.nio.file.Files.newInputStream(Path.of(args[1]))){props.load(in);}
    WorldTuning t=WorldTuning.from(props);
    String url="jdbc:sqlite:"+Path.of(args[0]).toAbsolutePath().toUri().toASCIIString()+"?mode=ro&immutable=1";
    Class.forName("org.sqlite.JDBC");
    try(var cat=DriverManager.getConnection(url);var ledger=DriverManager.getConnection("jdbc:sqlite::memory:")){
      try(var s=cat.createStatement()){s.execute("PRAGMA query_only=ON");s.execute("PRAGMA temp_store=MEMORY");}
      SoloProgressionPolicy.init(ledger,true);
      var cls=new ArrayList<Integer>();try(var s=cat.createStatement();var r=s.executeQuery("SELECT DISTINCT CAST(ClassType AS INTEGER) FROM ClassInfo WHERE lower(IsCreateableClass) IN ('true','1') ORDER BY 1")){while(r.next())cls.add(r.getInt(1));}
      int cap=SoloProgressionPolicy.maxLevel(cat),launch=ExperiencePolicy.get(cat);
      if(cls.isEmpty()||cap<2)throw new IllegalStateException("Missing class or progression catalog");
      var loot=new SoloLootPolicy();var random=new Random(0x35dbbdL);
      int own=0,biasedOwn=0,guarantees=0,maxDry=0,high=0;
      var tierCounts=new TreeMap<String,Integer>();int[][] diff=new int[4][3];int[] streak=new int[cls.size()];
      for(int n=0;n<1000;n++){
        int i=n%cls.size(),level=1+(n*17)%cap,d=(n/cls.size())%4;
        int miss=SoloLootPolicy.misses(ledger,1+i);
        if(miss!=streak[i])throw new AssertionError("Pity session mismatch");
        var ticket=SoloLootPolicy.ticket(random,t,d,0,miss,true);
        var g=loot.pick(cat,new SoloLootPolicy.Owner(level,cls.get(i)),level,ticket,random);
        if(g==null||g.level()>level||g.stats().isEmpty())throw new AssertionError("Missing native template at level "+level+", class "+cls.get(i));
        if(g.wearable())own++;
        if(ticket.guaranteed())guarantees++;else if(g.wearable())biasedOwn++;
        boolean good=g.wearable()&&SoloLootPolicy.premium(g.grade());
        if(ticket.guaranteed()&&!good)throw new AssertionError("Invalid guarantee");
        if(good)high++;
        streak[i]=good?0:miss+1;maxDry=Math.max(maxDry,streak[i]);
        if(streak[i]>=t.pityLimit())throw new AssertionError("Unbounded dry streak");
        SoloLootPolicy.record(ledger,1+i,miss,good,t.pityLimit());
        tierCounts.merge(g.grade(),1,Integer::sum);diff[d][0]++;if(g.wearable())diff[d][1]++;if(good)diff[d][2]++;
      }
      // Independent rollback and persistence checks: neither a failed award nor another owner may spend an accrued guarantee.
      int prior=SoloLootPolicy.misses(ledger,1);ledger.setAutoCommit(false);
      SoloLootPolicy.record(ledger,1,prior,true,t.pityLimit());ledger.rollback();ledger.setAutoCommit(true);
      if(SoloLootPolicy.misses(ledger,1)!=prior||SoloLootPolicy.misses(ledger,100001)!=0)throw new AssertionError("Rollback/isolation");
      for(var cl:cls)for(int level=1;level<=cap;level++){
        var ticket=SoloLootPolicy.ticket(random,t,0,0,t.pityLimit()-1,true);
        var gear=loot.pick(cat,new SoloLootPolicy.Owner(level,cl),level,ticket,random);
        if(gear==null||!gear.wearable()||!SoloLootPolicy.premium(gear.grade()))throw new AssertionError("Guarantee pool coverage");
      }
      int[][] storageCases={{1,35},{14,35},{15,48},{34,48},{35,64},{54,64},{55,80},{cap,80}};
      for(var row:storageCases)if(SoloCatalogPolicy.storage(35,row[0])!=row[1]||SoloCatalogPolicy.storage(100,row[0])!=100)throw new AssertionError("Storage tier or entitlement regression");
      System.out.println("CHECKS\t"+(cap*cls.size())+"\t"+storageCases.length);
      System.out.println("BOSS\t1000\t"+own+"\t"+biasedOwn+"\t"+guarantees+"\t"+maxDry+"\t"+high+"\t"+t.pityLimit()+"\t"+t.smartPercent());
      tierCounts.forEach((k,v)->System.out.println("GRADE\t"+k+"\t"+v));
      for(int d=0;d<4;d++)System.out.println("DIFF\t"+d+"\t"+diff[d][0]+"\t"+diff[d][1]+"\t"+diff[d][2]);
      System.out.println("GLOBAL\t"+cap+"\t"+launch+"\t"+cls.size()+"\t"+t.mainPercent()+"\t"+t.sidePercent());
      for(int l=1;l<=cap;l++){
        long required=CharacterProgressionDao.required(cat,l);
        var row=new StringBuilder("XP\t").append(l).append('\t').append(required);
        for(int delta=-5;delta<=3;delta++){
          int npc=Math.clamp(l+delta,1,cap);long base;
          try(var q=cat.prepareStatement("SELECT base_exp FROM monster_exp_curve WHERE level=?")){
            q.setInt(1,npc);try(var r=q.executeQuery()){if(!r.next())throw new SQLException("Missing NPC XP");base=r.getLong(1);}
          }
          row.append('\t').append(Math.multiplyExact(launch,SoloProgressionPolicy.kill(base,required,l,npc,cap,launch,t)));
        }
        System.out.println(row);
      }
    }
  }
}
