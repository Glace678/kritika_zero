# 普通副本入场与原地重开

普通房间没有塔状态时，由当前房间的事件循环绑定战斗数据、加载扇区和推送演员。进入或离开塔房仍按原有同步路径处理塔的可变对象。此改动不接管击杀、掉落或副本结算。

回归从同版本起始区的只读原版资源与已授权的零玩家静态投影新建临时库。普通首进和 restart=true 都通过原入口，接收端在独立 Netty 事件循环解帧。每轮检查 8 条原版演员、6 只 45 HP 敌怪、新局标识及旧代际回调作废。持锁对照能区分前一版本的塔监视器等待与当前普通房间的完成路径；它不是房间性能压测。

用 JDK 21 构建后，在仓库外的空工作目录运行：

    bash server-source/tools/zenith_ordinary_entry_regression.sh \
      "$JAVA_HOME" "$JAR" "$JAR_SHA256" "$APP_LIB" "$STATIC_SEED" \
      "$ORIGINAL_RESOURCE" "$PROJECTED_RUNTIME" "$EMPTY_WORK" false

脚本拒绝非预期静态库，运行三次并保留日志。只有刚创建、运行结束的测试库副本会被清理。对照上一版本时应传入确切旧 JAR 及其摘要，并把末尾改为 true。这里未覆盖真实塔房、商业客户端、TCP、领主结算或 Win11。
