# 原版运行目录清单：已核对的范围和未证实事项

## 判定

2026-12-21 在机主指定的独立明文运行资源备份 `jfzr_runtime_resource.tar.zst` 中找到了 `Resource/Common/Database/DBList.xml`。归档 SHA-256 为 `514cbc0d1e2f2347dc1dffcf790d01a58aba9f1e6673eec71faba9d8a2b0747b`；原清单 25,861 字节，SHA-256 为 `f945c5e7502c987f01f3d60ecde2911667728c14ba41bee1e7014e4b03aaeb3e`。本结果没有修改原文件，仅核对指定版本的机主备份；没有发行商签名或客户端实机验证。

服务端清单的 299 项（297 个不同的注册键值对）逐项与该备份的**标签、值和顺序**吻合，不等于两个 XML 字节一致。客户端 Turbo 覆盖清单有两个差异：从 1 起算的第 2 项和第 4 项在备份均指向 `/Database/ActionList.xml`，覆盖层分别指向 `ActionCommandList_Turbo.xml` 和 `OverrideCommandList_Turbo.xml`。这是确证的覆盖差异，尚不能断言运行时动作、判定或帧窗等价；本轮没有改动这三张表。

## 逐路径核验

299 项注册中，291 项有精确匹配，6 项仅大小写不同，2 项在这一份快照中找不到。仅大小写的项目为人数状态倍率、GM 事件、FreeType 字体纹理、染色颜色、染色调色板及覆盖装备基础属性。不因 Windows 常用大小写不敏感文件系统而把它们写作 Linux 精确匹配。找不到的两条为 `/Database/Item/EquipmentJewelSocketInfo.xml` 和 `/Database/Item/CategoryDropInfo_CN.xml`；不能推断原版客户端不包含或不使用它们。

|注册表|当前明文快照实际结果|
|---|---|
|ArmorGaugeInfo|结构可解析，4 个 item|
|ToughnessGaugeInfo|结构可解析，5 个 item|
|StageCorrectSettingInfo|结构可解析，854 个 item|
|RoleCombatInfo|结构可解析，16 个 item|
|EnhanceFailRewardInfo|结构可解析，1,741 个 item|
|InheritEnhanceInfo|结构可解析，43 个 item|
|AvatarDyePaletteInfo|路径大小写不同；对应文件可解析，31 个 item|
|PracticeStageInfo|结构可解析，312 个 item，不代表已跑过 312 个场景|
|ReturneeInfo|确实存在，28,536 字节；XML 解析器报告第 148 行错误。未丢弃原件、未默默跳过、未当作回归玩法验收通过|

## 复核方法

从项目根目录调用 `tools/p18_stock_catalog.py`，位置参数传授权的明文运行归档，以 `--expected-sha256` 指定上面的归档摘要，`--server-catalog`、`--client-catalog` 分别传两个候选清单，`--output` 传尚不存在的 JSON 路径。依赖 Python 3 与 zstandard。输出包括每个目标表的摘要和大小、八项路径例外、两份清单的逐项差异。只流式读取归档目录和指定明文表，不抽取整包、不解析受保护容器，源码仓库不收录游戏资源。

**尚未验证：**两项缺失注册的原版资源、回归奖励客户端全链路、任务与生活系统客户端全链路、硬件端实测。

## 后续取证：回归活动表的无损解析视图

原片段在第 148 行的 XML 注释前多了一个 UTF-16LE 的 `<`。原表为 **28,536 B**，SHA-256 `d519d66947ce1ca19c3a9523f25ecf91cf205cec0ec7f6e74a927f87b5e755b2`。旧服务在所有输入上全局替换相似字符序列，连今后合法 CDATA 中的原文字面值也可能被改。现在仅在整表长度和摘要都吻合时，在内存中过滤零基字节偏移 12,910 处的两个字节；不改归档、原表、技能、掉率、奖励或数据库协议。其余版本按原字节和 XML 自带编码交给正常解析器，不尝试「猜修」。现有安全 XML 解析设置保留。

独立证明 `Phase18ReturneeStockProof` 从机主提供的明文原表得到 28,534 B 的解析视图（SHA-256 `2258ca64f9b5c548e8cb5f40317d0b59a9e9d7690e6667a7f7dec1e95b2a3bb0`），39 个结构性 `item`。把已知两字节放回原偏移后得到逐字节相等的全部原文。不同摘要的等长输入与含相似字符的合法 CDATA 均未改动。生产回归政策从这一视图成功加载，磁盘原件前后相同。

同一份既有 `P14All23PillarsRegression` 分别在前后两个完整生产 JAR 上运行，输入仅为五个所有者授权的只读原版 XML。两边四行命名断言及结束行逐字一致：**1** 张练习相关 Stage XML，**0** 个样本特效，合成 AOI 场景附近 **34**，真实世界 Boss 目录 **4** 遭遇；原有裂隙／天气／训练等用例一致。本次编译 655 份服务端源码、1,621 个类。这里证明已有服务端代码路径和该输入的等价性，**不是** 568 张可玩实图、23/30 项游戏验收、回归奖励玩家全流程、或任意物理端运行结果。可令新旧 `java -cp` 指向待比较 JAR 并各自运行该回归类，实参相同的受控 `Resource` 目录，再对候选运行上述独立证明；对照需使用未经改写的原件。

原版动作表后续：对直接授权的明文 ActionList.xml 独立取证，555,676 B，SHA-256 `3148b078a77e1746d32af0484bd2eede94d681b87c60f5c914bceaa5ea2ae165`。真实 2,776 项（2,774 个不同路径），两份旧 Turbo 替代表各只有同序的 216、2 项，且都没有原来的 resource 类型属性，故内容确实不等价。新私有纯数据工作集保留全部原源字节及次序，未改旧安装行为；实机动作与判定帧仍未证实。
