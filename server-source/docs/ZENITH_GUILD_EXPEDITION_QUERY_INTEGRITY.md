# 正常浏览不应改变公会远征成绩

服务端第一方目录把远征的四个查看动作交给 P12 兼容路由。原行为是：每打开一次页面，
就向 `p12_guild_competition` 写入分数 100 或 50、通关数 1；已有成绩被覆盖，没玩过的角色
也会凭空增加通关。该表的更新不是比赛结算事件的凭据。

修复只阻止这四个查看动作改动成绩。已有应答和普通路由计数保留，不更改真实玩家数据库、
历史记录、War/Competition 模式或入场规则。不会把曾写入的假成绩当作可信成绩自动清理。
目前尚不能从此表回答真实远征名次或还原其他公会玩家的成绩。兼容目录与静态名称目录对
部分下行编号并不一致；本项不猜测或替换下行编号，也不宣称 Windows 客户端显示已通过。

在空库创建普通账号、两个角色；只为其中一名角色预置远征 913 分、7 次通关与竞争模式
421 分、4 次通关，先后浏览四页。回归对每次操作后的远征全行（含更新时间）断言，并检查
无关模式不变。以前的服务器会把空角色的记录写出，把已有成绩覆盖为 100/1 再 50/1。
对原、新发布包分别运行同一回归，逐个比对应答体 SHA；这是当前互通布局对照，不是原生客户端截图。
实际入口为进程内的 GameHandler 分派选择与 P12、Netty LocalChannel 和独立 SQLite。

~~~sh
python -B server-source/build.py --build-dir "$WORK/build"
CP="$WORK/tests:$WORK/build/server.jar:app/lib/*"
mkdir -p "$WORK/tests"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$WORK/tests" \
  server-source/src/test/java/org/jfzr/handler/GuildExpeditionQueryRegression.java
java -cp "$CP" org.jfzr.handler.GuildExpeditionQueryRegression "$WORK/empty.db"
~~~
