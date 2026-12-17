# 强化充能：从服务端结算到面板核对

## 玩家实际收到什么

当单机模式启用逐件经济账本时，强化失败仍保留原装备与原等级。
失败结果包（`0x18AE`）维持 32 字节，后面的旧系统消息通道（十进制 3695）显示本件装备的连续失败数、
充能百分比和下一次成功率。充满时不显示近似概率，而是明确提示下一次必定成功。
未启用逐件账本时保留旧提示。本改动不改变收费、扣料、掉落或成功率的随机源。

`EnhancementPrd.profile(level)` 的 level 是尝试前等级。目标 +1 到 +15 分别读取下标 0 到 14。
目标综合成功率是长期每次尝试的成功比例，**不能当作第一发的成功概率**。
例如目标 +15 的综合概率为 8%，失败越多下一次成功率越高，第 18 发强制成功。
第 17 次失败的充能是 100%。旧祝福表最多存 10，按物品保存的账本才是完整计数。
成功后换级且连续失败归零。+16 及以后不套用这 15 档预测。

## 改动入口

1. `EnhanceService.applyLocked` 从原事务读取失败数，用未舍入的 double 抽取；
   扣款、扣石和计数入账后才返回通知数据。百分比仅在显示时四舍五入到万分位。
2. `EnhanceSync.failureNotice` 组装旧通知文本，禁止仅凭旧表的 10 次镜像重新计算。
3. 客户端 `Enhance.lua` 的两参数入口仍是旧显示。明确有逐件账本时可传第三参数 true；
   `SoloZenithEnhanceCharge` 和 `SoloZenithEnhanceChance` 返回未舍入比例。不能拿 Lua 作服务端结算权威。
4. 若改动公式，需同步审核客户端 `overlay.sha256` 中对应行，不得以当前安装目录为来源。
   `kritika_test/systemconfig.xml` 只使用 `tools/templates/systemconfig.xml` 的干净模板校验。

## 独立核验

需 JDK 21、Python 3.11+、Lua 5.1、已从此分支构建的服务端 JAR 和两个空输出路径。
下述命令从服务端仓库根目录执行。CLIENT 是同批次客户端仓库，SEED 是已脱敏且四张玩家表全空的
`static-only.db`，RESOURCE 为只读资源根。不要提供正式数据库、安装目录或现存玩家库。

```sh
python3 "$CLIENT/tools/verify-overlay-parity.py" --self-test
python3 "$CLIENT/tools/verify-overlay-parity.py" --zenith-enhance \
    --server-repo "$PWD" --server-jar "$JAR" --lua "$LUA51" --output "$RESULT"
python3 server-source/tools/zenith_forge_loopback.py --jar "$JAR" \
    --seed "$SEED" --resources "$RESOURCE" --display "$RESULT/display.tsv" --output "$LOOPBACK"
```

- 第一层核对全部 285 个显示状态，包括理论保底后的饱和区间。由独立前向生存概率求一、二阶矩。
  设 T 为尝试次数，E[T] 是各项 P(T>i) 的和；E[T²] 对同一项加权 2i+1。失败次数 T−1 的方差不变。
  与综合概率相同的几何分布逐级比较，目标 +8 至 +12 方差降幅至少 65%。
- 第二层每轮 1,000 件独立测试装备逐次实调服务，核对主表、旧镜像、完整计数、余额、唯一编号和双录，
  保留逐次原始记录。只清理由本进程独占新建的临时空库目录。
- 第三层每轮另做 10,000 次求根和 100,000 条完整路径蒙特卡洛。尾部指标用每次完整升级过程中
  最长连败的 99 分位数，不能与逐级理论方差互换。三轮均单独断言，不能只挑表现最好的一轮。
- 环回专项独立启动本机服务、完成教学关，使用新造角色、一次性装备和材料，实走 0xE61E。
  抽取使用实际游戏随机源，每次样本长度不固定。高阶首次失败后退出重登，回读库存、充能和余额。
  未采到重登所需失败时按未验证处理，绝不凭模拟宣称通过。

这些检查不能证明原生窗口已绘制新控件、+13 以上面板增幅达标、全游戏产销平衡或硬件性能通过。
