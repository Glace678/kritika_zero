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
