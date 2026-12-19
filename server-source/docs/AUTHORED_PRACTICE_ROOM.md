# Training02 原创物理间（Phase 14）

此可选 Linux x86-64 预览只接已通过原版 Training02 正常许可与真实扣蓝的一级女战士双斩。第一段和第二段的可用期来自启动期冻结的原版动作/投射描述。只有精确新房间、角色、局号、世代及原点符合时，第二段生效期才会委托独立原生线程计算两个**自制**石柱接触。发回结果时仍须经过当前房间的所有者事件循环。已关闭、离开原点、死亡或更换房间的角色不发布过期结果。没有发送未知网络帧、生成原版 NPC、发奖、修改真实存档或改变默认启动。

原创布局以米为局部单位，结果关联到当前房间 origin：站姿原点取已核实的原版出生帧；石柱、世界换算、原生控制轨迹都不声称是游戏商业资源。房间内原生碎片快照不是客户端画面。没有实测 Win11、真实登录/TCP、原版骨骼或战斗目标，不晋升 GV-28/29。

## 独立编译与本地回归

1. 按客户端 `engine_physics_next/AUTHORED_SCENE_ABI.md` 冷建受信的本地原生库，保留固定名字和已审 SHA。
2. 先按服务端常规方式构建 JDK21 JAR，默认 JAR **不含** Java21 预览实现。两份预览源码只有显式编译才进单独 classpath。原版资源只读。
3. `python -B server-source/tools/zenith_live_authored_practice.py --help` 给出所有输入。使用已核实空玩家投影、原版资源路径以及独立新输出路径。回归用真实 Netty 本地通道和两个独立事件循环，验证三个实付案例、禁用、未安装组件和提前断开。
4. 本地手工启动预览需要 `--enable-preview --enable-native-access=ALL-UNNAMED`、单独预览 classpath，及三个明确开关 `jfzr.p14.verifiedPracticeEntry`、`jfzr.p14.verifiedPracticeDoubleSlash`、`jfzr.p14.authoredPracticeScene`。另须配置已核实的 `jfzr.p14.practiceNativeSdb` 和部署者控制的 `jfzr.p14.authoredPracticeDeployment` 路径。未启用时不加载原生库。
