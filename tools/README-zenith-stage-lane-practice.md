# 波次序号与本地陪练

## 波次序号

房间事件循环先分配 NPC 序号，再按原顺序下发、登记。只有登记成功才会计入本扇区的波次计数；旁观线程只读已经发布的数字。换扇区清计数、不回卷序号，新房间建立独立序号。原有战斗锁、Boss 结算 epoch 与脚本许可不变。

`StageWaveOwnerLaneRegression` 从 Java 21 运行，传入 `server-source/src/test/fixtures/stage-wave-owner`。测试以两个真正的 Netty 本地事件循环驱动，自建 NPC 定义不含游戏资产。当前版本必须加 `-DexpectedGuard=true`，对照上一轮成品时用 `false`。它检查原生编码的 NPC 身份、波次应答序、清图和跨线程只读计数，不替代完整实服测试。

## 威胁预告与自然梯度陪练

使用成品 JAR：`java -cp server.jar org.jfzr.pvp.arena.PracticeSeason --adaptive <seed> <rounds>`。每次先收到 `WARN` 再输入 48 个本地练习动作字。该模式把最近一回合的实际闪避方向纳入下一回合的概率分布；未触发真实闪避，不更新策略。实际招式经过同一 `DuelTimeline`，`FRAME` 尾部给出累计命中、闪避及左席生命。默认无参数的双席训练赛季二进制输入不变；没有对接副本 Boss、账号、存档或网络。

`tools/test_zenith_adaptive_practice.py` 接收 `--java`、`--jar`、`--output`、`--temp`。六个新 JVM 通过此 CLI 逐字验证预告后才有动作、真实扣血、有/无闪避对照，并用独立线性系统和熵复算核对概率。它不证明实战压制率或屏幕上可感知的预警。

## 工坊和级联阴影

工坊仅在自建球体、用户主动选择“仅正面，保守跳过背面簇”时才缩减提交三角形。原始双面模式、导入模型和动态姿态不裁剪。独立的 `tools/zenith_optics_cascade.py <new.npz>` 在 Linux 软件 GLES 复测两级深度图与同一 PCSS 光照核心，不代表原游戏或 D3D9 渲染。
