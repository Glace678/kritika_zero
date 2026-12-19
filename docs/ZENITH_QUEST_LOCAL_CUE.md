# Private local cue after an ordinary quest completion

The only current authored event is the `Information_001_Uh` ordinary village
handoff on `F_WARRIOR`. On the normal single-request successful path, a newly
inserted completion reward receipt must actually have committed before the
optional metadata event is eligible. This neither changes the quest reward nor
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
Viewing is interactive local only, and exiting cannot reach quests or rewards.

The isolated smoke uses the known closed empty catalog projection and two local
Netty channels, normal game application calls and an independent read-only CLI.
It does not exercise the retail client, native cinematic or skip packets, or real
player state. Do not count it as full GV-87.
