# Private local cue after an ordinary quest completion

The current authored events are ordinary `F_WARRIOR` handoffs:
`Information_001_Uh` at Ep02Village01 and `Ep01Stage03_009_F_WARRIOR` at
Ep01Village01. The normal single-request path may emit the optional metadata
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
and recording operands. Only the confirmed `Information_001_Uh / CD_Ep02Stage03_004` event and its
single 0–4000 ms cue enter this timing mode. It requires a compatible private interactive terminal,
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
