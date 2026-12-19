# Local preview of verified quest subtitles

The existing first-party `org.jfzr.world.quest.QuestCatalogInspector` now has
`check-cinematic` (metadata only) and `view-cinematic` (interactive terminal only).
Both use the enabled quest catalogue, its independently pinned QuestList, and matching
cinematic rows from the original XML and SDB. The exact event and its script must each
have one matching source occurrence. The pinned zh-Hans dictionary is checked for a
single exact entry per selected key. Class variants are exact, never substituted. Missing,
ambiguous, malformed and unsupported translations/time sequences fail before display,
without outputting original text to the check or test log.

Pass: `<command> <Resource> <Sdb> <QuestList SHA256> <CinematicDialogInfo SHA256>
<SubMissionInfo SHA256> <FontConfig_zh-Hans SHA256> <quest id> <when> <stage|-> <sector|->
<difficulty|-> <npc|-> <exact ClassId> <zh-Hans>`. Shared source pins are private deployment
configuration; the authored files themselves are not included. For example the known
`Information_001_Uh` event is `COMPLETED - - - - F_WARRIOR zh-Hans`. A verified cue
should be 0 to 4000 ms, represented separately from its translated speech. The viewing
mode shows one cue at a time; Enter advances and q exits. Never record the terminal
session when viewing original text.

The selected event is an exact **static authored phase**, not a claim about a character
save. Only the positive-duration same-slot sequential case is supported; no native
cinematic packets, visual effects, audio, automatic execution, player state, completion,
skip packets, or reward changes are implemented. Character-owned presentation still
requires a reviewed active event binding and an existing native/first-party gameplay
consumer; this offline preview does not count as full GV-87.
