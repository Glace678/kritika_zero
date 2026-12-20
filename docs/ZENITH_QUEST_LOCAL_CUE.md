# Private local cue after an ordinary quest completion

The ordinary handoffs currently supported are `Information_001_Uh` at Ep02Village01
and `Ep01Stage03_009_F_WARRIOR` at Ep01Village01 for F_WARRIOR, plus
`Ep02Stage06_007_SIDECHARACTER4_Uh` at Ep03Village01 for SIDECHARACTER4. The normal single-request path may emit the optional metadata
event only after a newly inserted completion reward receipt commits. This neither changes the quest reward nor
adds a packet, and no archived or batch request can emit a cue.

By default both the feature and JFR event are off. A local owner who explicitly
starts the feature sets `jfzr.p14.questLocalCues=true` and configures
`jfzr.p14.questLocalCueOwner` in a private configuration. The server bind address
and both actual socket addresses must be loopback, the active session's owned
character must be current on the owning game event loop, and the authored quest
binding must match. Programs using a separately opted-in conformance harness
can exercise a real in-process Netty LocalChannel pair; this is not TCP and a
null or Embedded address is never treated as loopback.

Enable just `org.jfzr.QuestCinematicCue` in a private JFR recording. The event's
payload is only the quest, phase, class and script identity; it has no stack
trace, character, account or subtitle. Do not distribute a general-purpose JFR
capture (other JVM events may reveal unrelated information). The offline first-party
inspector accepts `check-recorded-cinematic` or `view-recorded-cinematic` followed by
`<Resource> <Sdb> <QuestList SHA> <CinematicDialogInfo SHA> <SubMissionInfo SHA>
<FontConfig_zh-Hans SHA> <private.jfr> <zh-Hans>`. Exactly one supported cue is
required; the original sources and class and Chinese dictionary are verified again.
Record each quest completion separately. The first event has a supported
single-lane preview. For the Kahlen handoff the inspector verifies the four
original lines, then reports their authored order, lanes and individual
duration fields. Manual reading does not infer how overlapping lanes play
in the original cinematic. Viewing is interactive local only; exiting cannot
reach quests or rewards.

The isolated smoke uses the known closed empty catalog projection and two local
Netty channels, normal game application calls and an independent read-only CLI.
It does not exercise the retail client, native cinematic or skip packets, or real
player state. Do not count it as full GV-87.

## Timed single-lane terminal mode

Replace `view-recorded-cinematic` with `play-single-cinematic` and keep exactly the same private source
and recording operands. Only the explicitly reviewed routes with one verified 0–4000 ms cue enter
this timing mode: the original `Information_001_Uh / CD_Ep02Stage03_004`
and the later SIDECHARACTER4 handoff listed below. It requires a compatible private interactive terminal,
uses the alternate screen, and restores it once when playback ends or is interrupted.
Do not use a recorded remote terminal. Metadata checks and manual reading remain available.
The mode does not expose an HTTP endpoint or write a transcript. It does not time the four cues of the two-lane
example or change game state, rewards, or the original client.

The Linux PTY smoke used only an authored test sentence: clear at approximately 4 seconds,
and once again after a separate ordinary Ctrl+C trial. The results retained only timing and the
count of screen restorations. These terminal checks do not independently reverify native dialogue,
multi-lane timing, Windows, or full GV-87.

### Positive run with the original single-lane inputs

The reviewed archive supplied the actual QuestList, CinematicDialogInfo and SubMissionInfo SDB tables.
On a zero-player source projection, an isolated fixture role at the appropriate level took the normal
Isnard-to-Vinsharin task handoff through the real local Netty application path. It produced one metadata
cue. The production inspector then verified the original XML, binary and zh-Hans inputs and showed the
single cue through a private terminal. The measured display time was 4006 ms and the screen restored
once; the process exited 0. The transcript was not kept or shared. This was not a test of the stock game
client, of TCP quest delivery, or of multi-lane rendering; it does not certify full GV-87.


### 一次录制回顾不同任务

用同一本机检查器运行 `list-recorded-cinematics <private.jfr>` 只列任务 ID、
剧本 ID 与职业。列表不认证台词，且不显示原始正文或玩家身份。若文件有多条已知
任务，原有 `check-recorded-cinematic` 或 `view-recorded-cinematic` 的全部参数
不变，只在最后追加列表中的任务 ID。查看前仍验证原始资源摘要和双源剧本关系；
同一任务重复、缺失或不支持的事件一律拒绝。旧单条录制可继续省略任务 ID。

### 普通村庄推进与新对白仍未核定

另一条原版普通村庄交付和已核的上一条都经隔离的 Netty 应用通路成功。
资格来自预设为 5 级的合成角色。两条各发 2,520 经验和 163 金币，第二条把
角色推到 6 级、剩余经验 1,201；重复交付不重发，重新加载仍有两条完成记录。
这不是新角从 1 级推图、TCP 通关或原版客户端播放。

新任务完成后的另一个单轨剧本虽然在两份 XML 中匹配，独立 SDB 未证成相同、
唯一的完成触发关系。原双源检查拒绝是正确行为，未添加该事件绑定，
未改普通任务或奖励。这个未核实的候选对白仍不开放。


### Class 31 的真实跨村交付与新许可

原来的两条女战士对白之外，私有记录器还允许
`Ep02Stage06_007_SIDECHARACTER4_Uh` 在 `Ep03Village01` 交付时
记录 `CD_Ep03Stage01_002`。必须是正常完成并提交了新收据的
`SIDECHARACTER4` 所属会话；默认仍关闭，原先的本机、角色所有权与
防重条件不放宽。没有接入未证实的 023 对白，也不改变任务奖励。

专用合成角色起点已符合 17 级门槛。实际从原前村的 Cliff 正常接任务，
在原村交不了。随后使用普通城镇入口到已满足 17 级要求的
`Ep03Village01`，由该处原始 Kayle 交付。此前角色无 Ep03Stage01
许可，交付后数据库确有且只有一条由该任务取得的 NORMAL 许可；
重复已完成不发，关闭后重新只读仍唯一。不是从 1 级自然升到 17 级，
也没有把获许可当作通过了目标副本。

真实的同次私有记录经独立查看器与同版 XML、QuestList、对白 SDB 及
授权简体中文来源核实：只有一条 0–4,000 ms 的有据字幕。这里只验源及
读取元数据，不把它当成原版播放器、实际 TCP、Windows 或多轨实况。


### 第二条已核实单轨可在私有终端计时显示

新支持的另一条是已实际普通交付的
`Ep02Stage06_007_SIDECHARACTER4_Uh / CD_Ep03Stage01_002`。
同样只接受默认关闭的既有本机记录器产生的任务类型，
再次核对所记任务、剧本、职业、同版双源与 `zh-Hans`。
必须恰有一条合法终端文本、起止为 0 和 4,000 ms。
不是该路线、先前未获双源的 023 或多轨都不进入计时播放。

用真实合成角色此前留下的已核磁盘记录复跑，授权原输入只读；
私有终端显示 4,001 毫秒，切辅助屏和恢复各恰好一次，退出 0。
没有输出字幕给测试日志或包。旧已知路线在代码中照常保留，
本轮实际执行的是新路线，而不是原版 JFZR、Windows 或多轨播放。

### 真实混合记录可显式选择一段已核对白

同一个私有录制内有不同已验证任务时，`play-single-cinematic` 的原有参数
不变，在语言 `zh-Hans` 后显式追加任务 ID。两条单段的白名单、职业、
双源、文本和计时条件不变；没选任务时保留原来的歧义拒绝。手动四行多轨
路线不会成为计时路线；未知任务或文件中没有所选任务仍不显示任何文本。

Linux 冒烟在一个 JVM 的真录制中依次跑过两个真实通路：分别在静态资料
的隔离小库开正常 GameHandler/Netty LocalChannel，闭合第一组后再启动
第二组。是两名预先满足条件的合成角色真实提交的两条完成事件，而不是拼接
录像或人工提交事件。独立进程核实旧路线自己的单段元数据，另一私有 PTY
显式选中第二条并实际显示 4,003 毫秒，辅助屏恢复一次，退出 0。
混合文件不选、选未知、选不存在依次被拒。原始 JFR 和文本不分发；
不把它当成一个角色连续剧情、原版客户端播放、联网实测或多轨验收。
