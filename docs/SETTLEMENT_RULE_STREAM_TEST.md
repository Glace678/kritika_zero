# 流式结算和怪物掉落规则回归

在服务器仓库根目录执行。用本次源码已构建的 JDK 21 服务端 JAR
替代下文 `JAR`；不要用原版参考包 `app/server.jar`。测试只写
以下新建的私有暂存目录，不需要真实游戏文件、SQLite 或启动服务器。

```sh
JDK=/path/to/jdk-21
JAR=/absolute/path/to/current-built/server.jar
SCRATCH=/absolute/path/to/writable/workdisk
WORK="$(mktemp -d "$SCRATCH/rule-subtree-check.XXXXXX")"
mkdir "$WORK/classes" "$WORK/fixtures"
"$JDK/bin/javac" -encoding UTF-8 -cp "$JAR" -d "$WORK/classes" \
  server-source/src/test/java/org/jfzr/data/RuleSubtreesRegression.java
"$JDK/bin/java" -Xms256m -Xmx768m -Djava.io.tmpdir="$WORK" \
  -cp "$WORK/classes:$JAR" org.jfzr.data.RuleSubtreesRegression "$WORK/fixtures"
```

预期退出码为 0，并输出 `3 ordered byte-exact rules and 2 rejection controls`。
比较通过真实 `QuestRulesDao.xml` 完成，包含前缀属性、CDATA、注释、
处理指令和嵌套规则。回归不测整服启动、国服内容覆盖或掉落发放。
