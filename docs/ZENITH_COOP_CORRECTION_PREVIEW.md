# Read-only cross-level correction preview

Use the standalone server option `--preview-coop-correction <Resource> <DBList SHA>
<table SHA> <Stage-relative XML> <Stage SHA> <stage-id> <difficulty> <first-level>
<second-level>`. This deliberately bypasses **starting a server**, not any gameplay
eligibility rule: it opens no database, authentication, network listener or session.
There is no default behavior change.

The preview pins the actual DBList, its sole StageCorrectSettingInfo reference and a
specific original stage XML. It requires an exact ID and authored difficulty in a
non-PvP Abyss stage. The proposed levels must match actual table rows 15–75. All 13
field values are displayed as written. Only AttackPower, Armor and MaxHp also show
the arithmetic first-to-second table ratio. This ratio is not effective damage,
damage share, damage reduction or permission to enter. In particular the authored
`DamagePlusRate` field is displayed but not interpreted as a multiplier.

The stage's suggested level is reported separately; the preview does not imply
unlocked difficulty, a legitimate invite, admission or a shared battle owner. The
current per-character Party compatibility records are not evidence that two
characters can enter, synchronize or act in one authoritative room. A future
runtime component needs proof of those transitions plus independent original
formula semantics before applying any temporary correction. No PvP, permanent
attributes, equipment, drop tables or rewards are changed here.
