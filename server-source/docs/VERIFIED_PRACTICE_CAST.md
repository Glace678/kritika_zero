# 原生练习单技能冷启动核验

默认关闭。单机服显式设置 -Djfzr.p14.verifiedPracticeEntry=true 和
-Djfzr.p14.verifiedPracticeDoubleSlash=true 才执行构造期预检。
-Djfzr.p14.practiceNativeSdb 指向含经哈希核实的 ActionList.db 与
ProjectileList.db 的本地目录。原版 Resource 中的职业、技能文件也须核实。

每个服务端上下文保存独立的不可变计划。正常客户端请求不能选择文件或指标。
仅已正式绑定当前 Training02 局号的 F_WARRIOR 一级 F_DoubleSlash、且
AttackSpeed 为 1 时开启专项；复用已学确认、实际 MP 和冷却。时间窗为
[216,416) 与 [733,833) 毫秒，按原版序列使用 75% / 125%。预检失败时，
专项在扣钱或扣蓝前拒绝，而不是退回虚构数据。关闭时原路径不变。改变配置
后需要重启或构造新上下文；在第一发请求不打开动作、弹体或技能原文件。

在项目外选择一个不存在的输出目录，使用批准的空玩家投影；如只有批准的
完整静态源，使用 --catalog 手动重建同指纹的小投影。测试 Java 只构建
正常的应用入口数据，没有捕获包和网络请求。

    python3 server-source/tools/zenith_verified_practice_replay.py \
      --projection "$APPROVED_PRACTICE_DB" --resource "$RESOURCE" --sdb "$APPROVED_SDB" \
      --server-jar "$SERVER_JAR" --server-sha256 "$SERVER_SHA256" --lib "$SERVER_LIB_DIR" \
      --java-home "$JDK21" --output "$NEW_OUTPUT"

该受限验收核对 3 个 JVM 的普通入场与真实扣蓝（190→178）、关开关/缺资源、
预检后路径改变与毫秒窗口。未生成目标或命中，未认证 Windows 客户端或真实 TCP。
