# Highway Scan

A Meteor Client addon for Minecraft **1.21.11** (Meteor `1.21.11-SNAPSHOT`, Fabric Loader 0.18.2,
Yarn `1.21.11+build.3`, Loom 1.14, Gradle 9.2, Java 21). It flies nether highways, reads the chunks
that arrive for signs of earlier visitors, and follows those trails on foot. 

# HOW TO USE =======================================================================================

1. Get yourself on a highway in the deep nether 

2. Select your direction of travel

3. Make sure you're properly supplied, I recommend shulkers 2/3 full with XP bottles, 3 pickaxes, rest gapples (or a mix of food and gapples if you can't afford those) in the ender chest - configure settings in AutoRegear accordingly; Also, thorns armor and an axe for defense (so no zombie piglins get triggered from sweeping edge accidentally)

4. Turn on HighwayScan, log off immediately to reload chunks around you (it will get stuck immediately otherwise)

5. Turn on ChunkRadar in the HUD to see what's going on

6. Check once in a while to see if it has found a trail leading of the highway or got stuck

# ===================================================================================================


## What it does

The account flies a nether highway in the addon's ElytraFly **Bounce** mode while every chunk that
arrives is read:

- **old chunk or new chunk** -- from the chunk packet's palette, the "NewChunks" technique: a chunk
  generated for the account has a palette without unused entries, a chunk somebody had loaded
  before has not;
- **terrain age** -- from marker blocks introduced by known game updates: 1.19+ (ancient debris,
  nether gold ore, blackstone, ...), 1.12 (nether quartz ore, andesite, granite, ...) or ancient
  (none of them).

Where an old chunk or old terrain reaches the edge of what has been seen a **trail goal** is
written. A goal beside or behind the road is a trail crossing it: the flight stops, the account
turns for it with baritone on foot (digging where it has to), follows the trail goal by goal up to
`HW-max-investigate-range` from the road, then clears every trail goal within 320 blocks of where it
stopped -- so the trail it may not follow further is not turned for again -- walks back to where it
turned aside and flies on. With `log-on-investigate-max-range` it logs off instead once the trail has
led that far, and clears nothing.

Everything else is upkeep: worn elytras swapped,
a regear from the ender chest when something runs out, kill aura when hit at walking pace, the game clock
slowed down when the server's chunks fall behind, and Meteor's own AutoLog, AutoTotem, AutoEat,
AutoGap and AutoReconnect switched on with the hunt. Each module the hunt switches on has its own
switch in its "Companion modules" group, all on by default but `toggle-auto-timer`.

Beside the highway scan, `trail-follower` is the old stash hunt without its highway scan: it flies
after the trail goals themselves, in the nether and the overworld, and investigates the trails it
passes. See below.

## Modules

| Module | Purpose |
| --- | --- |
| `highway-scan` | The highway scan: flying, trail detection, investigation on foot, the way back, supplies and logoffs. Nether only. `travel-dir` is one of the eight highway headings and is what the flight and the pick of a trail to turn for go by; along a trail, the next goal is the one most in line with the way the trail has been going. The way back ends on the very block the account turned aside at, at the road's standing height. Following is the road: found on the ground, or with the flight off, more than three blocks from the nearest known road's centre line or from its standing height (ElytraFly's `yLevel` + 1) -- after a regear, a rejoin, a flight that started or ended beside the road, a walk another module took it on -- the account stops flying, turns for no trail, and takes the way back to the nearest point of the known network, its column and then the block to stand on there, under the way back's timeouts; it flies on from there. Trail goals in the return area -- the road's own ground ahead of where the account turned aside -- are never picked; an investigation ends when nothing else is left to follow. Outside the nether the hunt pauses; on arriving in a world it gives the inventory four seconds to come in, and an inventory with nothing in it at all is not judged for fifteen seconds. Ancient terrain is detected, saved and drawn like the rest; `filter-ancient` (off) keeps the ancient trail out of the investigation: turn it on when processing is slow, since a chunk the analysis read before all of its blocks arrived looks ancient when it is not. The hunt hides no goal, and deletes goals in one case only: an investigation that reaches `HW-max-investigate-range` without logging off clears every trail goal within 320 blocks (the follow range) of the account before the way back, so the trail it may not follow further is not turned for again; otherwise only the analysis takes a goal out, once the chunks around it have come in, which is what following a trail does to the goals along it; a goal gone that way counts as reached once the account is within `goal-near-chunks` (8) of it. A goal the account gets no nearer to for `timeout-seconds` logs it off, on the way to the trail and along it alike, and a next goal beyond `HW-max-investigate-range` ends the investigation as reaching that range does: a logoff with `log-on-investigate-max-range`, else the sweep and the way back. With `log-debug` on, every pass says why nothing was turned for. `pass-trails-left` and `pass-trails-right` let trails on that side of the road -- left and right as seen along the travel direction -- pass without turning for them; with both ticked the account only flies the highway. |
| `trail-follower` | Follows the trail goals across open country, nether and overworld, and investigates trails it passes; the other follow modes of the old stash hunt beside it. Baritone's elytra flies in the nether, `addon-elytra-fly` in Pitch40 elsewhere. `better-auto-log` is armed with it. Switching it on switches `highway-scan` off, and the other way round. See below. |
| `better-auto-log` | Meteor's AutoLog for an account nobody is watching: logs off on low health (`smart` included), on fewer than `min-totems` totems, on untrusted players, 32k and listed entities -- but only once there has been no real keyboard or mouse input for a minute, never in the login queue's waiting room, totems counted only once the server has sent the inventory and not while a regear runs. Every logoff goes through `remote-foundation` as `[AutoLog] <reason>` and switches the module off; `smart-toggle` switches it on again once health is back. The Coord log group is the old coord-log module: with `coord-log` ticked it logs off as `[CoordLog] <reason>` on crossing `log-coord-x`, `-y` or `-z` (each armed by its `log-on-*-coord`), whether the module is on or not and without the idle minute; firing unticks that wire and `coord-log` only, the module stays as it was. A new world (a join, a portal) is no crossing. |
| `addon-elytra-fly` | `mode`: **Bounce** (below) or **Pitch40**, the overworld's sawtooth glide between `pitch40-lower-bounds` and `pitch40-upper-bounds` -- the dive at `pitch-down` flattening to `pitch-soar` below `soar-below` (a climb that tops out below it likewise), the climb at `pitch-up`, one rocket per climb above `rocket-at` and one every 45 ticks below `emergency-rocket`, rockets from the hotbar or offhand only. Pitch40 leaves the yaw to whoever flies, takes off on its own (a jump, the elytra opened level on the way down) and climbs from a low start on the emergency rockets instead of switching off; it has no stuck detector or recovery. The module sets `mode` itself when it turns on and whenever the dimension changes, in flight too: Bounce in the nether, Pitch40 in the overworld and the end; changed by hand, it holds until then. In the login queue's waiting room (within 16 blocks of 0, 0 in the end), and until a new world has come in, it waits: no mode and no heading is picked and nothing is flown. Bounce: the highway stuck detector and the set-back recovery. The heading is its `travel-dir`, one of the eight highway headings, set with the mode: switched on by hand, the account's yaw snapped to the nearest heading; started by HighwayScan, HighwayScan's `travel-dir`. A world join with the module on keeps the `travel-dir` it had (unless HighwayScan runs): a fresh login faces north until the server turns it, and through the login queue the account comes out facing its waiting room's north. The pitch is the fixed `pitch`; the Dynamic pitch group is obstacle evasion only (flatter `obstacle-pitch` while a block sticks out of the floor ahead). The centre of the road comes from the highway definitions (`NetherHighways`). |
| `auto-regear` | Regears from a shulker box in the ender chest, in the nether or the overworld (never in the end). See below. |
| `chunk-analysis` | Reads chunks as they arrive: old/new chunk, terrain age, trail goals, the chunks with a nether portal in them, phase trails, and the deep pass behind portal-skip-detector and area-analysis (see below). `lite-mode` (off) keeps only the first five: no deep pass, so portal-skip-detector and area-analysis (and hiding-spot-finder through it) get nothing new. |
| `portal-skip-detector` | The old indicators' suspicion levels, mob counts, areas, terrain readings, combinations and portal check. Switched on with `trail-follower` (`toggle-portal-skip-detector`, on). See below. |
| `indicators` | Logs off or chimes (`LogOff`, `Ping`, `Ignore`) on `suspicious-item`, `sus-particle`, `mobs-below` and `sus-entity`, with the old lists and threshold; `adaptive-mode` and `deactivateOnHighway` as in the old indicators. Adds no weight and knows no suspicion level. The readings come from `entity-analysis`, which it switches on. Switched on with `trail-follower` (`toggle-indicators`, on). |
| `trail-finder` | The old indicators' Portals & Trails group: `unlinked-portal` (with `unlinkedPortalRadius`), `portal`, `phase-trail`, `unfollowed-old-trail` (a 1.12 goal written on ground nobody had loaded since 1.19, at most once a minute) and the unwired `new-trail`, each `LogOff`, `Ping` or `Ignore`, with `adaptive-mode` and `deactivateOnHighway`. Its readings come from chunk-analysis's portal scan and its edge scan for phase trails (see Phase trails), both of which run in `lite-mode` too. |
| `stash-alert` | Its own readings, whatever chunk-analysis does: storage blocks in a chunk as it arrives (chests, barrels, the rest; a chunk holding every one of `mansionBlocks` is a mansion and passed over), groups of `entityChestEntities`, `log-on-stash`, and block updates of `alert-blocks` (said in chat, the chunk marked as still flowing). Also the chest minecarts, scanned by the module itself whenever it is on: `minecart-in-nether` and `stacked-minecarts` (2 or more chest minecarts within a block of the first one seen, that one included; a stack alerts once), each `LogOff` (the default), `Ping` or `Ignore`, and `ping-sus-minecarts`, a toast for a minecart pushed off the middle of its block. Switched on with `highway-scan` and `trail-follower` (`toggle-stash-alert`, on in both). |
| `area-analysis` | The old area analysis: trail centres, thin ones (the diamond of thirteen chunks around a chunk old rather than the whole 5x5, nether) and 1.12 ones (and `trail-center-goals`, recent goals on them), packet, flow, 1.12 and spawnless areas, unusual chunk patterns, `log-on-1-12-area`, `log-on-sus-area`, `ping-sus-spots`, the combinations and the suspicion level for `portal-skip-detector`. Driven by `chunk-analysis` at the end of its tick. |
| `entity-analysis` | The old entity analysis: weighs and counts the mobs in chunks not yet within 60 blocks, spreads the counts over `mob-cons-radius`, keeps floor items and the positions of `position-relevant-entities`, mobs in lava, high striders, odd nether entities and rockets, and hands items, particles, deep mobs and suspicious entities to `indicators`. |
| `hiding-spot-finder` | Parks and logs off where nothing is likely to come looking: once the ground around the chunk underfoot is spawnless (area-analysis's spawn sphere, `spawn-sphere-diameter`, on newchunks as well as old ones -- not only its spawnless areas, which need an old-chunk trail centre), the account at least `border-distance` blocks inside it, no still-flowing chunk within `unfinished-radius` (diamond or square, `shape`) and none on the account's own trail within `trail-unfinished-radius`, it stops steering (trail-follower, both elytra flies and Baritone off) and brakes midair the way auto-regear does -- the glide left open and pitched steeply up, so the speed turns into height, turned towards the middle of the chunk the spot was found in -- and once it has come to a stop in the air logs off as `[HidingSpotFinder]`, switching itself off. Nothing is placed. Not gliding when it fires (standing, or falling with the wings shut), it logs off at once. `stop-the-hunt` leaves trail-follower off afterwards. Switches `chunk-analysis` and `area-analysis` on. The own trail is chunk-data-manager's: the diamond of chunks within 2 of every chunk the account enters, kept in the region files. |
| `auto-portal` | Builds a nether portal where the account is (on the ground `offsetForward` ahead, or in the air on a block of its own after the midair brake), lights it and walks in; switches off on any change of dimension. Needs 13 obsidian and flint and steel in the hotbar. `portal-skip-detector`'s portal check uses it. |
| `chunk-data-manager` | Saves and loads the chunk data as JSON region files under `addon-chunk-data/<Dimension>/`, unloading regions further than `region-max-dist`. |
| `auto-timer` | Slows the game down in proportion to how near the nearest unloaded chunk is; full speed in danger and for `join-grace-seconds` (8) after a join. With `on-server-backlog` (on) it also slows down while the web map server has more than 20 uploaded regions left to draw, to 20/queued of full speed. With `on-nearing-wall` (on) it also slows down while gliding at a wall: from twenty ticks before the hit on (40 blocks at 2 blocks a tick), in proportion to the ticks left, down to a quarter of full speed from five ticks before it, and back up over one second once the wall is out of the way. |
| `anchor-alert` | Warns (chat, sound, optionally a logoff) about an uncharged respawn anchor nearby. |
| `remote-foundation` | The addon's one connection to the web map server, and the one place the other modules go for anything remote: the player-state heartbeat, the website's connect/disconnect/restart commands, the session upkeep of an unattended client, and every module's logoff message. See below. |
| `advanced-stealer` | Marks items and shulker boxes in inventories by filters and moves the marked ones: Take and Put buttons in containers, a middle click, and an auto-take. See below. |
| `black-box` | The old flight recorder, without its shutdown and its resume: a trace in `debug/trace.log`, and a dump of the situation with the `HARDSTUCK.json` flag when a module logs the account off or a test condition fails. Switched on with `highway-scan` and `trail-follower` (`toggle-black-box`). See below. |
| `travel` | The old travel: gets the account to `goal-x` / `goal-z` in `goal-dimension` the cheapest way -- portals, the nether highways and the open nether priced against each other -- and covers the route leg by leg with the modules that do each part. Switched on by hand or by a website goal with Travel here. See below. |
| `clear-state` | A button: clears what the modules are in the middle of and switches itself off. Also holds the settings of what is kept across a disconnect. See below. |
| HUD `chunk-radar` | `main-chunk-radar` marks the one radar (of several on the HUD) whose colours draw the region pictures uploaded to the web map. Terrain age, old/new chunks, the three kinds of trail goals (and, over the 1.12 ones in `unfollowed-1-12-goal-color`, those of the unfollowed 1.12 trail), the hunt's goal and return area, the highway network, the account and its travel direction (`trail-follower`'s while it runs, else `highway-scan`'s), and (`show-ranges`, on) the ranges the hunt picks goals by. `render-filter` (on) draws `trail-follower`'s filter while its `use-filter` is on: a line (`filter-color`) along each bound, on the chunk edge between the chunks kept and those filtered out, trailing bounds where they have got to. While `highway-scan` is on: its investigate activation range as a circle round the account with the edges of the min-angle cone as lines. Otherwise `trail-follower`'s, as the web map draws them (all of these in full, beyond the element's square where they are wider than it): the follow range (green) and the backtrack range (blue, dashed) as circles, the band an investigation starts from (orange: further than `investigate-min-angle` off the heading, between `min-investigate-range` and `investigate-activation-range`), and while investigating `max-investigate-range` round the return spot (cyan); in Line mode, the line it follows instead, cut off at the element's edge (magenta: line-from to line-to, or the eight rays out of line-from). `render-nether-in-overworld` (on) draws the nether's chunks under the overworld's map: every layer switched on, each nether chunk eight by eight overworld chunks large and darkened, the overworld's own chunks thinned to 70% so it shows under them; not in the web map's pictures. The Analysis group brings back the old radar's layers for the deep analysis, with the old names, defaults and colours (Analysis colors): `render-spawnless-gap` (nether; opacity by gap, its own colours above `spawn-gap-threshold` and on 1.12 ground; drawn under the old and new chunks), `render-own-trail` (off by default), `render-trail-centers` and `render-thin-trail-centers` (nether) and `render-trail-centers-1-12`, `render-flow-area-centers`, `render-packet-area-centers`, `render-phase-trails` (the chunks a phase trail was found in, half as opaque once flown over) and `render-phase-predictions` (the ones it is predicted to run through, until flown over), `render-seen-maxdist` (chunks entity-analysis has counted), `render-mob-halo` (spread mob counts, three level colours), `render-mobs`, `render-unfinished-chunks`, `render-sus-lvl` (six colours by five thresholds, the level stretched by `terrainMobWeight` and raised by portal-skip-detector's closed rings, none on portaled chunks), `renderFloorItems`, `renderOnLavaEntities`, `render-1-12-area-centers`, `render-spawnless-areas`, and in the Other group, off by default with each colour under its layer, `render-cave-disturbances` and one layer per suspicious reading (`render-sus-air-low`, `render-sus-air-high`, `render-mob-clusters`, `render-high-striders`, `render-unusual-entities`, `render-rockets`, `render-shifted-minecarts`, `render-stacked-minecarts`, each kept in a region map of its own -- they shared one before, and old files' shared map is skipped on reading), `renderCheckoutGoals` and `render-checkout-route` (trail-follower's explore-areas: the spots, and the planned walk as squares with a line through the spots still to reach), `render-seen-in-overworld` (nether chunks whose overworld side has been seen), `render-skip-spots` and `render-skip-route` (overworld, in trail-follower's skip modes: what the nether data holds unseen, as squares of eight by eight chunks in the colours of their own layers, and the route through it), `render-portals`, `render-portaled` (the nine chunks round a portal), `render-phase-trails` (new: trail-finder's phase trail chunks) and `renderFlowSimulationRadius` (area-analysis's 6-chunk square round the account). `render-on-newchunks` (on) also draws the flow-free centres, counted chunks, still-flowing chunks, floor items, lava mobs and spawnless areas on chunks generated for the account. Those layers but the flow radius, `render-own-trail` and `render-phase-predictions` are part of the web map's pictures too. |

### Chat output

Each module that says anything in chat has a **Chat** settings group with a switch per stage it uses:

- `log-important` (on): findings, warnings, errors and why the account logs off.
- `log-debug` (off): the routine steps and what the module sees along the way.

| Module | Switches |
| --- | --- |
| `highway-scan`, `trail-follower`, `auto-regear`, `addon-elytra-fly`, `remote-foundation` | `log-important`, `log-debug` |
| `chunk-analysis`, `portal-skip-detector`, `auto-portal`, `hiding-spot-finder`, `travel` | `log-important`, `log-debug` |
| `anchor-alert`, `chunk-data-manager`, `indicators`, `trail-finder`, `stash-alert`, `area-analysis`, `entity-analysis`, `clear-state`, `black-box` | `log-important` |
| `auto-timer` | `log-debug` |

`better-auto-log` says nothing in chat: its reason is on the disconnect screen and in the game log.

They only switch the chat; the game log is written either way.

### Bounce on a strict server

A server whose anticheat predicts movement sets the account back when the bounce does something a
vanilla player cannot. The `addon-elytra-fly` settings that shape what the server sees:

- `midair-start` (on): the elytra is opened only in the air -- the glide is asked for once a jump
  has left the ground, never while standing on it.
- `recast-on-land` (on): the glide starts again on the tick it ends, so the speed survives the
  landing. This is what an anticheat that predicts ground friction catches. Off, every landing
  ends the glide and the next jump starts it again -- slower, but a vanilla sequence.
- `landing-delay` (0): ticks spent on the ground after a landing before the next jump. Only comes
  into play once `recast-on-land` is off.
- `sprint` (on): off sprints only on the ground; sprinting through the glide is another thing
  strict anticheats set the account back for.
- `restart` (on) / `restart-delay` (12): the set-back recovery. On a set-back the bounce stops where
  it is and the glide closes; the account stands still for `restart-delay` ticks facing the travel
  direction, takes one step down the road, jumps, and opens the elytra once it is in the air. Off,
  it stays stopped.

The stuck detector ends the same way: when less than `stuck-dist` (18 blocks) is covered in
`stuck-timeframe` (60 ticks, three seconds; looked at once per timeframe, and after a recovery the
first look waits a second timeframe for the takeoff), the account walks
(with baritone) to the exact block at the centre of the road `walk-distance` blocks ahead -- baritone
is given the column, so it stops neither a block short nor beside the centre, and the floor's height
is its to find -- turns to the travel direction, jumps, and opens the elytra in the air.

With `log-debug` on, every set-back is reported with how many ticks it came after the last glide
request and the last landing, whether the account was on the ground, gliding and sprinting at that
moment, and the speed it had. Every ten seconds the speed is reported as well -- blocks per second
over the last second and over the last twenty -- with the count of set-backs so far, so two settings
can be compared flight for flight.

### Trail follower

`trail-follower` is the old AutoStashHunt less its highway scan. Every `scan-trail-interval` ticks it
decides; in between it flies.

- **Modes** (`nether-follow-mode`, `overworld-follow-mode`, the end goes by the overworld's):
  `Recent`, `Old` (1.12) and `Ancient` follow that trail's goals; `OldUnfollowed` the 1.12 goals whose
  chunk nobody had loaded since 1.19 when it arrived (a 1.12 trail nobody has followed: the 1.12 goals
  the old/new chunk check marked new); `Phase` the phase trails, found and
  predicted (see Phase trails), a goal counting as reached within 5 chunks; `Area` the recent trail's goals
  nearest `area-x`/`area-z`; `PlayerGoal` flies to `player-goal-x`/`player-goal-z` and stays there;
  `Spiral` and `Grid` fly patterns round `area-x`/`area-z`, counting `spiral-step` / `grid-step` up at
  each corner reached; `Line` flies `line-predict` chunks ahead along the line of the Line group (the
  eight rays out of `line-from`, or `line-from` to `line-to`), ahead being the travel direction's way
  (going back and forth on it in the nether: see Stuck);
  `Passive` decides nothing and leaves the flight alone; `Stay` stands. The **Centre here** button
  sets `area-x`/`area-z` to the account and both steps to 0. The website's goal (remote-foundation)
  takes over from every mode unless `ignore-website-goal`.
- **Following** (trail modes): the goal best in line with the heading within `max-follow-range`
  (nether, 257) / `max-follow-range-ow` (320); with `use-close-goal-averaging`, the one nearest the
  average of the goals within `close-goal-average-radius` chunks of it. The heading is the way the
  account looks, or with `strict-travel-dir` the travel direction -- `travel-dir-nether` /
  `travel-dir-overworld`, or with `average-travel-dir` the average bearing from goal to goal over the
  last `travel-dir-average-count`, eased in from the setting; with `strict-travel-dir` that average
  stays within 45 degrees of the setting, and a goal followed more than 90 degrees off it counts as
  the setting, so goals flown to behind do not turn the travel direction (and lines) round. It only sorts the goals: one
  behind is followed when nothing lies better. Nothing in range: the nearest goal within
  `max-backtrack-range`, whichever way (Backtracking, given up after `backtrack-timeout-seconds` without getting nearer). Nothing there:
  **lost** -- `lost-behaviour` LogOff, Stay, PickRandom (a random heading until
  `lost-goals-to-follow` goals are in range), or NextPrio (the old hunt's: `increase-priority` is
  switched on, for good, and whichever priority level has something is followed; lost with it on
  already -- no level has anything -- it logs off as LogOff does).
- A goal counts as reached within 10 chunks in the nether, 13 elsewhere (taxicab), and is then set
  aside for the run, as is a goal that keeps coming back without being reached. Set aside is in
  memory only: the follower deletes no goal, the analysis alone takes goals out.
- **Investigate** (`use-investigate`): a goal more than `investigate-min-angle` off the heading,
  between `min-investigate-range` and `investigate-activation-range` away, is flown to and the trail
  followed on from it (`follow-investigated-trail`), the next goal being the one most in line with the
  way the trail has gone. The investigation goes back to where the account last plainly followed the
  trail when the trail runs out, leads into the return area (`investigate-return-area-radius`, centred
  `investigate-return-area-offset` chunks ahead along the travel direction), gets no nearer or stands
  in one chunk for `investigate-timeout-seconds`, or reaches `max-investigate-range` with nothing left
  inside it (a logoff with `log-on-investigate-max-range`). Going back sets aside the goals behind
  that spot within `max-investigate-range`, so the trail is not turned for again at once.
- **Flight**: in the nether Baritone's elytra process flies to the goal and the follower takes off
  for it -- a jump where three blocks overhead are free, the elytra opened level on the way down
  (started on the client as well as asked of the server, as vanilla does, so it is asked only once:
  the server shuts an elytra that is asked for again while it glides; the portal errand's takeoff
  and the lava escape open it the same way); elsewhere `addon-elytra-fly` in Pitch40 with the yaw turned at the goal. Both burn rockets: a stack
  goes into an empty hotbar slot when there is none in the hotbar. A flight Baritone could not plan
  ("Failed to compute path to destination", "...next segment", "Failed to recompute segment") leaves
  its elytra process on -- idle with no line, circling the end of the part it has -- so in the air
  the follower asks for it again from where the account is a quarter of a second after the first
  failure since it last asked, instead of gliding down to the floor or circling. While the follower is on, Baritone
  does not look for a landing spot within 48 blocks of a goal as it otherwise does ("Path complete,
  searching for safe landing spot..."): it circles there until the next goal comes
  (`ElytraLandingMixin`). Nor does it make its emergency landing, short of rockets or elytra
  durability -- the follower's regear sees to both (in a Baritone build with renamed classes that one
  stays). `portal-skip-detector`'s flights land as before, the follower being off for them.
- **Stuck**: the old stash hunt's stuck handling, whole (the helper `TrailUnstuck`). Every
  `stuck-interval` ticks the follower checks it has covered `stuck-distance`: three checks short is a
  soft stuck (status Stuck; the next decision follows afresh), nine short -- or less than
  `long-stuck-dist` over `long-stuck-interval` checks -- a hard stuck. Then a checkout spot being
  explored is given up and marked suspicious; otherwise an account in the air is sent
  `midair-stuck-blocks` along the travel direction -- in the nether stuck in the air again within 96
  blocks of that within three minutes, it lands instead and walks towards the goal from the ground,
  since the goal from the same spot is the same one Baritone could not plan before -- one high up in the nether (`dig-down-above-y`)
  digs down into the open space below it, one with Baritone's path within `dig-to-path-range` digs
  onto it, and failing those it walks to a spot within `unstuck-spot-chunks` with `unstuck-headroom`,
  open ground round it and room to glide -- or towards the goal when there is none -- for up to
  `unstuck-walk-duration` ticks, ending early once it can take off and walking on while still under a
  ceiling. Every takeoff is checked first: room overhead, an enclosure, Baritone's line in sight in the
  nether (`takeoff-needs-line`, given in to after `takeoff-line-tries`), walls all round; refused, the
  follower steps off a ledge, digs onto the line or walks somewhere better instead of jumping.
  Takeoffs that fail `takeoff-fail-limit` times from one place mark it enclosed, and the account walks,
  digs down, then digs towards the goal (`escape-dig-seconds`) until it is `escape-distance` out.
  Baritone failing to plan the nether flight for `segment-fail-walk-seconds` walks it somewhere else to
  ask again, a crack too low to stand up in is crawled out of, soul sand is mined on a walk
  (`dig-soul-sand-while-walking`, off), and a glide that hits a wall -- once the damage is taken;
  `auto-timer` only slows down for a wall ahead -- glides at open air for `wall-turn-seconds` (0.5),
  or until it gets there, before the flight is asked for again. The open air is found as the lava
  escape finds it: points every 3 blocks within 24 (9 under the eyes to 15 over them) with air on
  all six sides two blocks out, the furthest first (a steep line counts as shorter, the aim is held
  within 30 degrees up or down), the first with a line clear of blocks and fluids. With none, the
  elytra comes off for two seconds to kill the boost; with nowhere to put it, the glide turns back
  the way it came. In the nether the sixth wall hit within 10 seconds is not turned from: Baritone's flight is called
  off and held off till the account has landed -- and got out of any lava it fell into, the lava escape
  going first -- and it then walks `wall-walk-distance` (64) blocks towards the goal, no further than
  the goal, and takes off only there (or where Baritone stops walking, or after 40 s without getting
  anywhere). A wall walk the account falls into lava on is walked again after the escape. On the `Line` in the nether, a goal that comes back a fourth time among the last 60 the line
  has moved on to -- Baritone's way round something leading back along the line, the goal going back
  with the account -- is held and flown to (status Backtracking) instead of moving on; got no nearer
  to in `backtrack-timeout-seconds`, one `midair-stuck-blocks` further along the line is, once. If all of that still covers less than the `hardstuck-guard`'s distances in
  `short-window-minutes` / `long-window-minutes`, the account logs off (the old black box's guard,
  without its shutdown; `black-box` dumps the situation for it like for any logoff).
- **Lava**: the lava escape (below) has the account while it runs: Pitch40 goes off, the stuck
  handling drops what it had going and the follower stands aside, then carries on from wherever the
  escape left it.
- **Supplies**: as highway-scan -- AutoRegear's needs, plus firework rockets (both flights burn them;
  put them on `regear-items` so the regear fetches them) -- with `refill-on-empty` and
  `log-off-when-unsupplied`. A regear may start in the air: AutoRegear's midair brake stops the
  account and puts the ender chest under it. A worn elytra is swapped in the air for a fresh one the
  account carries; with none left it is a shortage like any other. No regear in the end.
- **Explore areas** (`explore-areas`, on; needs `area-analysis` on): in the nether, following the
  Recent trail, the follower goes to look at the spots worth checking out before following the trail
  on, status ExploreArea. area-analysis marks the spots -- the middle of every loaded area and every
  spawnless trail centre -- and takes them off again where lava is still flowing within two chunks,
  where a flow-free centre makes them a reading of their own, and once the account comes within
  three chunks. Portaled chunks (below) never hold one; chunk-analysis's `filterPortalSusSpots` rules
  them out two chunks round a portal.
  `ignore-on-1d12` (on) collects none on 1.12 or ancient ground. One area at a time is planned as a
  walk: from the spot within `checkoutDistance` (10) furthest off the heading, else the nearest within
  follow range, every spot reachable in steps of `checkout-cluster-gap` (6) chunks -- the ones behind
  the account first, nearest-first after that, out towards the next area, crossings taken out -- and
  flown to the end, then back to where the trail was left. A spot counts as seen within three
  chunks (Manhattan), or within 80 blocks while the account has glided slower than 6 b/s for two
  seconds: Baritone's elytra circles the last node it could plan to when it finds nowhere to land,
  which for a spot whose middle is in the ground lies a few chunks off it. A trail passed behind is
  investigated first. During an investigation, spots inside `max-investigate-range` are checked out too: the
  investigation is held, not ended -- its way back, return area and radius stay, and no trail passed
  behind starts another -- and once the area is done it goes on at the goal it had, its timeouts
  counted afresh; an investigation held this way survives a disconnect. A spot set off for four times, got no nearer to for `backtrack-timeout-seconds`, or got stuck
  on the way to is marked suspicious (portal-skip-detector's somewhat level, nothing answered for it)
  and passed over. A new 1.12 area area-analysis finds is flown to and explored from; during an
  investigation only one inside `max-investigate-range`, one further off waiting for the
  investigation to end. While an investigation is held the radar keeps its `max-investigate-range`
  circle. The chunk radar draws the spots (`renderCheckoutGoals`) and the plan
  (`render-checkout-route`).
- **Skip** (`overworld-follow-mode` Skip or SkipNew; in the nether and the end both are Recent): the
  overworld flown over what the nether data holds. A nether chunk stands for eight by eight overworld
  chunks; as soon as one of those arrives (chunk-analysis on) the nether chunk is marked *seen in the
  overworld*, for good, in its region's `seenInOverworld` map. A seen chunk is never a checkout spot,
  a suspicious spot or a goal of these modes again: nothing fires at it, no level or spot is written
  for it, and what is stored from before is passed over.
  - SkipNew's goals are the kinds switched on in the Skip group: `cluster-very-high-sus` (extremely and
    very suspicious), `cluster-high-sus` (over `high-sus-level`, 68), `cluster-checkout-spots` (these
    three on), `cluster-normal-sus` (over `normal-sus-level`, 2: the radar's yellow ones),
    `cluster-portaled` (the portaled chunks, see Deep analysis), `cluster-trail-centers` and `cluster-thin-trail-centers`. Levels are worked out as the chunk radar
    does, closed rings included. The trail centres are also worked out from the stored old chunks, so
    ground recorded without area-analysis has them. Skip's goals are the middles of 1.12 areas.
  - Goals within `skip-cluster-gap` (3 nether chunks) of each other are one cluster, flown over whole:
    in at the cell reached first, out towards the next cluster, a stop covering what lies within
    `skip-path-gap` (1) of it. From cluster to cluster the cheapest way is flown: every nether chunk
    costs its weight -- `weight-high-sus` 1.2, `weight-normal-sus` 1.5, `weight-checkout-spots` 1.5, `weight-portaled` 1.5,
    `weight-trail-centers` 2, `weight-thin-trail-centers` 3, `weight-gap` 5 for everything else and for
    seen ground, 1 for very and extremely suspicious; the cheapest where it holds several, whether or
    not that kind is clustered -- and the next cluster is the one cheapest to get to, not the nearest.
    Equal weights all round give straight lines.
  - The route is flown along its line, every turn of it, and drawn as it is flown: on the chunk radar
    (its `render-skip-route`) and in the world (trail-follower's `render-skip-route`, on, in the Skip
    group) -- the line still to fly from the account through the stops and turns to come, and an outline
    round every stop's eight by eight chunks, `skip-route-color` and dimmer `skip-route-color-done` once
    done, all at the account's height.
    A stop is done once it and what it covers have been seen. It is planned three clusters at a time
    within `skip-range` (128 nether chunks), off the game's thread, and added to at its end. It is only
    planned afresh when the skip settings change, the account is more than 768 blocks off it, or it got
    no nearer to a stop for `backtrack-timeout-seconds`, which leaves that stop out for the run. With
    nothing left in range `lost-behaviour` decides.
- **Filter** (`use-filter`, off; the old chunk-data-manager's range filter): nothing outside
  `filter-north`/`-east`/`-south`/`-west` (block coordinates, tested at a chunk's first block) is
  picked -- no trail goal of any mode or priority level, no Area goal, no checkout spot, no Skip or
  SkipNew target (tested at the middle of its eight by eight chunks) -- and `portal-skip-detector`,
  `indicators` and `trail-finder` neither weigh, mark nor react to a chunk outside it that they name
  (said in chat at most every half minute). `trailing-filter-north`/`-east`/`-south`/`-west` keep
  that bound `trailing-filter-offset` (2000) blocks behind the account, only ever moving towards it,
  in the dimensions switched on (`trailing-filter-in-overworld`/`-nether`/`-end`, all on: the bounds
  are the same numbers in every dimension). A goal from the website moves the trailing bounds as if
  the account stood there, backwards too, and they trail that goal until it is reached or dropped.
  The website's `useFilterInput` switches `use-filter`; the heartbeat reports the bounds. A skip route
  keeps the bounds it was planned with. highway-scan and the Line mode are not filtered.
- **Priority** (`increase-priority`, off): priority levels instead of the follow mode, the old hunt's
  priority system. Each mode gets a number per dimension (`priority-dimension` switches which ones the
  settings show; the end goes by the overworld's): `priority-unfollowed-1d12-*` (OldUnfollowed) 20,
  `priority-recent-*` and `priority-1d12-*` 10,
  `priority-ancient-*`, `priority-phase-*` and `priority-line-*` 0, and in the overworld
  `priority-old-skips-overworld` (Skip) 0 and `priority-new-skips-overworld` (SkipNew) 5. 0 leaves a
  mode out; the modes sharing a number are a level. With every decision: a higher level than the one
  being followed takes over once something of it is within `priority-promote-range-*` (512 blocks; 0
  is max-follow-range; never more than max-backtrack-range); otherwise the level being followed keeps
  its turn while it has anything left; and only then are the levels asked from the top. Within a level
  the trails go first, their goals in one pool, while any are within max-backtrack-range; then Skip and
  SkipNew, flown on one route when they share a number (whether one has a target is looked up in the
  background every 15 s); then the line, which always has something ahead, so no level below it is
  reached. With nothing at any level, the dimension's follow mode. A change of level drops whatever was
  going on and says so in chat; the module list shows the level as `P<n>`. The old separate trail-centre
  source is not here: the trail centres are SkipNew's.
- Not ported: MakePortal and the home dimension,
  explore-areas-overworld.

### Lava escape

The old lava escape, as a helper (`utils/LavaEscape`) rather than a module: no settings, its old
defaults as constants, running by itself whenever `highway-scan` or `trail-follower` is on and saying
things through that module's chat switches. When the account is still in lava below y 32 after three
seconds -- time for Baritone to walk out of a lake's edge by itself -- it cancels Baritone and works
down a ladder of ways out: first it rockets on the elytra towards open air it has a clear line to
(where the account was just before it fell in, the space overhead, Baritone's planned path, or any air
pocket a sweep finds nearby); failing that it swims to a surface spot it can take off from, then to a
shore within six chunks, then to a ledge where it places a block to stand on, and only last digs a
standing space into the ledge. A flight that comes out over nothing but lava flies on, for up to 45
seconds, to the nearest shore it has a clear line to, or straight on at its height when none is in
sight, so the top of a low roof over the lake is never taken for one. Lava above the pool, a flow over a ledge, is walked out of with Baritone
instead. It never takes the hand off an apple AutoGap is eating, gives an already-running Baritone
elytra flight a few seconds first, and lets go of the account briefly every few seconds. While it runs,
highway-scan and trail-follower stand aside (their elytra fly off, nothing else touched) and carry on
from wherever it left the account. After 90 seconds without success, or five escapes from the same lake
in a row, it hands the account back for a minute. Its digging keeps block breaking alive with the mouse
released (`BlockBreakingKeepAliveMixin`). The old water escape is not ported.

### AutoRegear

- **Midair brake**: a regear that starts while the account glides, with `highway-scan` not running
  (the trail follower's flights, a flight by hand), does not close the glide -- high up that is a
  fall. It brakes instead: pitch -80 and the yaw turned towards the centre of the block column below,
  by at most 45 degrees a tick, held every tick until the horizontal speed is under 0.08 and the
  account is no longer climbing (vertical speed under 0.15). Then the ender chest is air-placed two
  blocks under its feet and the account comes down onto it, looking straight down so the glide does
  not carry it off the chest's column; the regear goes on from there. With something already two
  blocks down the glide is simply closed over it. A chest that does not appear within a second, or no
  landing on it within three seconds, brakes again; five placements without a landing give the
  regear up. Landed beside it with no chest there, the chest is put down from the ground instead. Under `highway-scan` the glide is closed at once, as before: the bounce is a block or two
  off the road. The old midair-brake module's settings are constants here.
- `excluded-shulkers`: shulker box colours that are never taken; every other colour is a
  candidate.
- `regear-items`: what the account has to carry; HighwayScan's shortage checks go by this list and
  nothing else. A regear starts when one of them is missing from the inventory, armour and offhand,
  or when every copy the account has is worn down to `min-item-durability`; the first allowed shulker
  box holding what is missing is taken, else the one holding the most of it. The list starts as
  elytra, diamond pickaxe, enchanted golden apple, ender chest and totem of undying; firework rockets
  are not on it, so running out of them alone starts no regear.
- `regear-food` (on): food is something to carry too -- no food at all in the inventory starts a
  regear, and any food item in a box counts towards it. `gapples-are-food` (on) says whether
  enchanted golden apples count as food here.
- After a regear the hotbar is put back the way the account had it: each regear item, and food
  (enchanted golden apples among it only with `gapples-are-food`), goes to the hotbar slot it lived in
  before it ran out, one move per
  `tick-delay`, and what was in that slot takes its place. An item kept off the hotbar on purpose
  stays off, unless `replenish-hotbar` keeps it there.
- `replenish-hotbar` (on): every regear item but the totem of undying and the elytra is kept in the
  hotbar, and with `replenish-food` (on) food as well, considered before the list. One missing from the hotbar
  that the account carries elsewhere in the inventory is moved into it, at
  most one move a second and never while a container is open -- to the slot it lived in, else an
  empty slot, else one holding nothing the account has to carry, which takes its place. This is
  upkeep, done before anything counts as a shortage; a shortage is still only an item the account has
  nowhere at all.
- `force-replenish` (on): when every hotbar slot holds something the account has to carry, food or a
  regear item still gets one -- a slot held by anything not entitled to one is taken over, the item's
  own old slot first, and what was there goes where the item came from. Entitled are food (with
  `replenish-food`) and then the list's first regear items (the totem and the elytra aside), as many as
  the hotbar holds; the rest are moved in only when a slot is free.
- `swap-elytra`: a worn elytra (at or below `min-item-durability`) is swapped for a fresh one from
  the inventory, held and used. Nothing else: which box is taken is the regear-items list's business.
- `junk-items` (nether terrain: netherrack, soul sand and soil, basalt, blackstone, magma, gravel,
  nether bricks, the nether's ores, nylium, wart blocks, shroomlight, bone blocks, glowstone, stems,
  roots, fungi, vines, sprouts, quartz, gold nuggets, rotten flesh, cobblestone, stone, dirt): what
  may be thrown out when the mined box finds the inventory full. Once the account stands where the
  box would be picked up, one stack of these goes -- from the main inventory before the hotbar, never
  a regear item or food, listed or not -- and the box takes its slot. With nothing to throw, or a box
  that has not come in after fifteen seconds for any reason, the account logs off: a box is never
  left lying.
- `pause-for-mobs` / `mob-pause-radius` (3): monsters nearby pause the regear and switch kill aura
  on -- a zombified piglin or an enderman only once it has turned on something, since both are passive
  until provoked; once they are gone it goes off and the regear continues where it left off -- the chest or the
  box is walked to and reopened, and the inventory exchange carries on from the slot it had reached.
- Before the ender chest is opened, the first time and again after the box, whatever block sits on
  it -- one the projectile shield placed, say -- is mined off first: a chest does not open with one
  on top.
- The box, and anything else the regear has to hold to place, is carried in a hotbar slot holding
  nothing the account has to carry (an empty one first). The box goes back into the very ender chest
  slot it was taken from, whatever is there now -- what that hotbar slot held when the box came out,
  as a rule -- coming back out in its stead; nothing in the chest is picked over for it.
- Placement: the ender chest goes on the floor beside the account; with no floor beside, or after two
  placements that did not show, it is air-placed into a free block in reach around the account
  (beside the feet, below them, beside the head, two up -- never with a solid block on top of it,
  where it would not open). Before the chest is walked to or opened, it has to be there: a chest
  that has not shown within a second is put down again, five times at most. The shulker box is
  air-placed into the block right over the head, nothing to place it against needed, its lid opening
  downwards into the head space (to a free side, else upwards, when that is blocked), so the mined box
  drops onto the account. It goes nowhere else -- never beside or below the account. With that block
  taken it is mined first (not with lava about it), and the box goes there after all; when it is
  bedrock, the floor under the feet is dug out instead -- given solid ground below to land on, no lava
  beside, and the feet not over an edge -- so the account drops a block and the box goes into what was
  its head space, again right over the head. With no room to be made there the regear ends, and so do
  eight placements of the box that did not show.
- Every air-place selects its hotbar slot again once the turn towards the spot has gone out, a tick
  or more later, and places nothing if the slot no longer holds the item: the server places whatever
  is in hand, and a regear once put down netherrack where its ender chest was meant to go.
- Projectiles (`block-projectiles`, `projectile-range`, `projectile-miss`): a shot on its way to the
  account is blocked with a block from the hotbar put in its path, and the regear holds its step
  while the shot is in the air. The block is placed the air-place way -- swapped into the offhand by
  packet, placed from the offhand against the spot itself, swapped back -- so the spot may hang in
  the air between the account and the shot.

### Remote foundation

`remote-foundation` is the old addon's RemoteManager and RemoteControl in one module. Its requests
and their fields are the old client's, so the old web map server understands them. It runs at the
main menu too.

- `server-address` (empty): `host[:port]` of the server; plain http unless it starts with
  `https://`. Empty, nothing is sent or polled. Off, the module sends nothing and runs none of the
  session upkeep below.
- **Heartbeat** (`player-state-interval-ms`, 1000): `/postPlayerState` with position, view, speed and
  the hunt's state -- status (Following / Investigating / Backtracking), goal, return spot, travel
  direction, investigate settings. The old hunt's other fields carry what this hunt has (one mode,
  `ScanHighway`) or values that change nothing (no filter, keep-ahead 180, no errand); while
  `trail-follower` runs they carry its modes, travel directions, ranges and status instead. The status is
  `Regearing`, `Hunting` or `Online`; offline it is the logoff message, else `Offline`, sent once
  and again only when it changes.
- **Session commands** (`session-command-interval-ms`, 5000): `/getSessionCommand` --
  `connect` joins the server last connected to, `disconnect` leaves for the title screen (no
  disconnected screen, so nothing reconnects), `restart` logs off and stops the client 1.5 s later
  for whatever supervises it to start it again.
- **Session upkeep**: `rearm-auto-reconnect` switches Meteor's AutoReconnect on once at launch (a
  logoff left it off); `stop-on-stuck-disconnect-screen` stops the client after three minutes on a
  disconnected screen that nothing reconnects from and no module logged off to;
  `stop-on-invalid-session` stops it on an invalid-session login; `shorten-disconnect-reasons` cuts a
  reason that is a web page, or over 400 characters, to its start so the screen's button can be
  reached (the whole reason goes to the game log). The two stops close the game: they are for
  unattended clients.
- **Logoff messages**: `highway-scan`, `auto-regear` and `anchor-alert` log off through the
  foundation. It switches AutoReconnect off, records the reason and tells the website
  (`/postStatus`), then disconnects with `[Module] reason`. The reason is the heartbeat's offline
  status until the next join, and it is what keeps the stuck-screen stop away from a logoff somebody
  decided on. Meteor's AutoLog logs off on its own; its `[AutoLog]` reason is picked up from the
  disconnected screen and recorded the same way. A logoff works with the module off; only telling
  the website needs it on.
- For other modules: `post(path, json, onAnswer)` (off the client thread, only when on and
  configured), `body()` (a JSON object holding the player name), `message(answer)` (the server's
  `message` object), `postStatus(text)`, `logOff(who, why)`, `noteLogoff(text)`, and `url`/`request`/
  `jsonPost` with the timeouts (`timeout-seconds` 5, `upload-timeout-seconds` 30).

**The website** (`website-poll-interval-ms`, 1000):

- **Goals** (`accept-goals`, on; `/getGoal`, only in a world, since the server hands each goal out
  once): `highway-scan`'s `travel-dir` turns along the road the account is on -- of the headings the
  road runs along, the one most towards the goal; heading straight at a goal off the road would only
  have the hunt walk back to the road again and again. On the road the choice is looked at again
  every ten seconds, for a junction on the way. The goal is reached within 32 blocks, or once passed
  along that heading (a goal off the road is as near as the road goes when it lies abeam). With
  `executionPolicy` `now` the goal's settings apply at once; otherwise they wait for the arrival and
  the website is told when they ran (`/postRoutineCompleted`); `cancel` drops the waiting routine.
  Every goal sets `better-auto-log`'s `log-coord-x`/`-z`; with `logOffInput` the wire of the longer leg
  is armed and `coord-log` ticked (the module itself left alone), so the account logs off on crossing
  that coordinate; without, the X and Z wires are disarmed, as they are when the goal is cleared. The
  goal goes into the heartbeat's `playerGoalX/Z`. With `travelHereInput` the goal is `travelX` /
  `travelZ` in `travelDim` (the goal's own dimension; missing, the goal and the account's dimension)
  and `travel` takes the account there: the goal is reached when the travel arrives, and with
  `logOffInput` the travel arms the coord-log wire once it is in the goal's dimension with no portal
  left to take. A travel to the end is taken as an ordinary goal.
- **Settings** (`accept-settings`, on; `/getSettings`) and a goal's routine apply what this addon
  has: `autoHuntInput` (`highway-scan` on/off), `elytraFlyInput` (`addon-elytra-fly`),
  `useInvestigateInput` (`HW-use-investigate`), `travelDirYawNeInput` (else `travelDirYawOwInput`)
  snapped to the nearest highway heading, `pitchInput`, `yawInput`, `autoTimerRadiusInput`
  (`auto-timer` `sample-radius`), `viewLock` (Meteor's Rotation) and `useFilterInput`
  (`trail-follower`'s `use-filter`). The old client's other keys --
  follow modes, areas, priorities, portals, walking, home dimension -- are left alone,
  listed with `log-debug`. A value of `-`, empty or `null` means "unchanged".
- **Clears** (`/getClear`): the errand, the waiting routine and the goal, as the website says, through
  `clear-state`.
- **Signs** (`upload-signs`, on; `/postSigns`): every chunk that arrives with a sign written on (both
  sides, hanging signs too) sends its signs -- position and text -- and the server makes them a
  waypoint in its Signs group, or adds them to a signs waypoint nearby. Blank signs and the igloo
  basement's two arrows are left out, a chunk is sent once a session (again after a server error),
  and nothing goes in the login queue's waiting room.

**Buttons** at the top of the module:

- **Upload settings**: every system saved, then the meteor-client folder uploaded (`/uploadConfig`)
  under `upload-name` (empty: the server names it by account and time). What goes is the top-level
  `*.nbt` files and the `gui`, `profiles`, `waypoints` and `search-area` folders; never
  `accounts.nbt`, never `.bak`/`.backup` copies; at most 4000 files and 40 MB.
- **Download settings**: the newest stored config named `download-name` (empty: the newest of this
  account) fetched (`/getConfigBundle`), written over the folder -- after a copy of the current files
  and the accounts to `meteor-client-backups/<time>` with `backup-before-download` (on) -- and every
  system reloaded, as loading a profile does. That includes this module's own settings, the server
  address among them. Paths outside the allowed set, and the accounts, are refused.
- **Clear state**: the same as switching `clear-state` on, with its settings.

The website can ask for an upload or a download itself (`/getConfigJob`, polled with the session
commands, at the main menu too); the result goes back to it (`/postConfigResult`). The buttons need
the module on and a server set.

**Regions** -- the chunk data and the web map:

- `upload-regions` (on): every 2.5 s, each region written to since the last time (a chunk's terrain
  age or old/new verdict, a trail goal written or taken out) goes to the server twice: `/post` with
  the old flat map -- 1024 characters, x outer and z inner, a chunk's digit being its old-chunk value
  (1 old, 0 new, -1 unknown) plus `(2 - terrain age) * 2`, `-` while that is below 0, `7` for a
  recent trail goal -- with the player's position, view and hunt state; and `/postRegion` with the
  region file's own JSON plus a `render` block, a 32x32 picture of the region (`rgba8-hex`,
  `z*32+x`) drawn with the chunk radar's colours and layer switches, less the account's own trail
  and the predicted phase goals. The JSON carries only the maps the web map draws, and of the phase
  goals only the chunks a phase trail was found in on this machine and the ground flown over (0):
  a predicted phase goal is never sent. Which radar: the one with
  `main-chunk-radar` on, else the first on the HUD; with none, no picture, and the server colours the
  region itself. The server answers with how many regions it still has to draw (`{"queued":N}`),
  which `auto-timer`'s `on-server-backlog` slows down for.
- `download-regions` (off): every 2.5 s the regions within `region-max-dist` that are not held, or
  held empty, are fetched from the server (`/getRegion/<Dimension>/<regX>/<regZ>`), nearest first,
  each at most once a minute, and merged into the chunk data (the server's values win where both
  have one). A region loaded from outside that range is also asked of the server before this
  machine's file. What the server has counts like this account's own data: its chunks count as
  seen, so they write no trail goals when they arrive, and its trail goals are followed. Downloaded
  data is not sent back.

### Travel

`travel` is the old travel module. `TravelRoute` weighs three routes and takes the cheapest:
- flying it all in the overworld;
- flying across the open nether;
- riding the nether highways: every road of `NetherHighways` for each end, one road or two with a
  change where they run closest.

Ground is priced per overworld block covered (Costs group: `highway-cost` 1, `nether-cost` 3,
`overworld-cost` 12), plus `portal-cost` (1500) for each change of dimension, which keeps trips under
about three hundred blocks out of the nether. `use-highways` (on) lets it ride the roads at all. A
start within 96 blocks of a road plans no flight over to it. The route is planned when the module comes
on, afresh after every join, and said in chat. Each leg is handed on:

- **Portal**: `auto-portal` builds one where the account stands and walks in. Started again after 30 s
  when it is off and the dimension has not changed.
- **Open, nether**: `trail-follower` comes on and flies to the leg's end. It takes the leg's end as its
  goal over its mode and over the website's goal, so none of its settings change. A flight that gets
  16 blocks no nearer in 30 s is walked instead (Baritone), and a flight over to a road ends 96 blocks
  from it.
- **Open, overworld**: Baritone walks it. A portal can come out underground, and the walk climbs out,
  where `trail-follower`'s takeoff only looks for headroom.
- **Highway**: off the road (more than 2 blocks under its standing height, `addon-elytra-fly`'s
  `yLevel` + 1, more than 24 over it, or at that height more than 3 blocks from the centre line), the
  account walks to the road's nearest point within 96 blocks. After two walks that end off it, the leg
  is flown in the open instead. On the road `addon-elytra-fly` rides it in Bounce along the leg; its
  stuck detector puts a stalled ride back on the road. A worn elytra is swapped for a fresh one from
  the inventory (`auto-regear`'s `min-item-durability`); with none the account logs off on the road.

A leg ends within 64 blocks of its end. A ride also ends once past its end, and the last leg ends
within 24 blocks of the goal, or within 72 with the flight no nearer for 30 s. A portal that comes out
off the goal adds a last leg; a route that ends in the wrong dimension is planned again. On arrival the
module switches off, along with whatever it switched on. The hunts it switched off stay off; a website
routine waiting for the goal decides what runs next.

### Persistent state and clear-state

Meteor starts every active module over at each rejoin. What the modules that hand the account to each
other were in the middle of is therefore kept in `highway-scan-state.json` in the game folder, and
given back after a disconnect, a restart or a crash (`resume`, on; not when older than
`resume-max-age-hours`, 24, nor to another account or on another server). It is written whenever one
of them takes a step, every five seconds, and as the world is left.

- After a join the modules hold still until the account is in a real world (not the login limbo) and
  the chunks right around it have come in, a second at least and half a minute at most. Then they get
  their state back, and chat says what was picked up.
- `highway-scan`: the investigation or the way back it was on. `trail-follower`: status, goal, the spot
  to come back to, the goals set aside for the run, the averaged travel direction. Not after a logoff
  they decided on themselves, and not with the follow mode changed since.
- `auto-regear`: carries on at its step, with the chest and the shulker box looked for where they
  stood and the exchange as far as it had got, instead of putting down a second chest and leaving the
  box behind. The hunt waits for it as before.
- `auto-portal`: builds on at the same frame; walks into one already lit; switches off when the account
  has come out in another dimension.
- `portal-skip-detector`: the errand goes on from the dimension the account is in, with `trail-follower`
  off until it is done and back on then. An errand waiting for a takeoff waits again.
- `hiding-spot-finder`: goes on parking. `remote-foundation`: the website's goal and the routine waiting
  for it, after a restart. `travel`: plans its route afresh from wherever the account is, with the goal
  from the file after a crash that lost the settings.
- More than 512 blocks from where it was, or in another dimension, the hunts, the regear and the parking
  start afresh; an errand is dropped when the account was carried off within a dimension, and
  `trail-follower` goes back on.
- After a crash Meteor only knows the switches it saved the last time a world was left. The first six
  modules above and `travel` are switched to what they were, except those switched by hand since the launch.

`clear-state` clears, and switches itself off with the next tick; at the main menu it clears what waits
in the file. `clear-errand` (on): the portal errand, `auto-portal`'s build and the parking.
`clear-trail` (on): `highway-scan` and `trail-follower` start afresh where they are. `clear-regear`
(off): the regear; in the middle of one its shulker box stays in the world, and chat says where.
`clear-routine` and `clear-goal` (on): the website's, which is told so that it drops its own
(`/postClear`); `clear-goal` also ends a travel, whoever started it. No module is switched on by it: the follower an errand had switched off stays off. With
`adaptive-mode` (off) the errand, the routine and the goal are cleared as soon as real keyboard or mouse
input shows somebody is there. `resume` and `adaptive-mode` work while the module is off.

### Portal skip detector

`portal-skip-detector` is the old indicators module less what moved to `indicators`, `trail-finder`
and `stash-alert`, with the old setting names and defaults. Every chunk has a suspicion level:
`area-analysis` works it out for each trail centre from the mobs spread over it, the spawnless
area's weight (twice with a flow-free ring around it), `flowlessAreaWeight` and the floor-item gap,
and every indicator that fires at a chunk adds its weight. The groups:

- General: `adaptive-mode`, `deactivateOnHighway`, `filter-in-deep-nether`.
- Level: `high-sus-lvl`, `very-high-sus-lvl`, `extremely-high-sus-lvl` with their thresholds.
- Entities: `high-amount-of-entities`, `very-high-amount-of-entities`, `high-local-mob-density`,
  `high-amount-of-on-lava-entities`, `high-up-strider`.
- Area: the two rings `surrounded` / `surrounded-2` with radius, diamond and weight,
  `spawnless-area`, `gaps-in-floor-items`, `singular-old-chunk` (unwired).
- Terrain: `sus-lava`, `sus-blocks` (with `susBlocks`), `sus-pillar`.
- Combinations: `return-portal-spot`, `hidden-portal-spot`.
- Config: `flowlessAreaWeight`. Portal check: as before.

Each reaction is `LogOff`, `Portal`, `Ping`, `MarkHigh` / `MarkVeryHigh` / `MarkExtreme`, `WeightOnly`
or `Ignore`; every one but `Ignore` adds the weight. Anything but a Mark or `WeightOnly` writes the
chunk up as very suspicious, then chimes, logs off, or (`Portal`) goes to look: the account flies to
the spot whose 3x3 (`cover-radius`) holds the most suspicious chunks, kept `portal-clearance-chunks`
away from known portals; `trail-follower` goes off for the errand. `auto-portal` builds the portal;
on the overworld side the old ground within `check-radius` is counted once `loaded-fraction` of it
has arrived. `old-chunks-to-log-off` or more logs off; fewer, and the account steps out onto a block
in front of the frame, walks back in, steps clear of the portal on the nether side and
`trail-follower` comes back on. A leg that takes longer than `step-timeout-seconds` logs off. No
errand starts on the way to a goal somebody set (the website's, or PlayerGoal mode), without 13
obsidian, or (`no-portal-on-1.12`) on 1.12 ground. Switching the module on switches on
`chunk-data-manager`, `chunk-analysis`, `area-analysis` and `entity-analysis`.

`high-amount-of-entities` and `very-high-amount-of-entities` fire for an old chunk whose spread mob
count passes their threshold, once each per chunk (in the old addon they could never fire). The
counts are only on that scale with `entity-analysis`'s `height-pow` high -- 12 by default, the old
profile's value; at 1 a single enderman at y 32 weighs over 600. `hidden-portal-spot` is a trail
centre on a spawnless area with a cave disturbance (chunk-analysis's `cave-disturbances`, below) and
no flowing lava in the outer ring of its 5x5.

### Deep analysis

Portals are looked for in every chunk, in `lite-mode` too: only the sections whose palette lists a
portal block are read, block by block. A chunk with one has `ping-portals` chime and trail-finder's
`portal` and `unlinked-portal` react; the nine chunks round it are *portaled*, in the region's
`portaled` map: somebody has been there, which explains the ground, so a suspicion level or checkout
spot they have is removed and none is written there again. Indicators still react there, without
marking the chunk. Region files from before get the mark when they are read in.

`chunk-analysis`'s deep pass runs unless `lite-mode` is on (before, it ran only while
`portal-skip-detector`, `area-analysis`, `trail-finder` or `stash-alert` was on). Per chunk, from the
nether roof down:

- the least gap between two `spawnable-blocks` in any column, for the spawnless areas;
- `rotateable-blocks` lying on their side (pillars);
- flowing lava below y 32 (`check-sus-lava-in-1-12-chunks`, `flow-air-below`);
- air below y 32 or above `air-sus-above` in 1.19 nether chunks (`alert-sus-air-32`, `air-threshold-old-terrain`);
- cave disturbances (`cave-disturbances`, on), the old cave disturbance detector: in an old nether
  chunk, a single plain-air block against cave air with no other plain air in the 3x3x3 around it --
  a block somebody mined inside a cave, since the carvers leave cave air and a broken block leaves
  plain air. One above `cave-disturbance-sus-min-y` (32), or two anywhere, mark the chunk. The scan
  waits until the chunks around it are loaded, since it reads a block past the chunk's edge;
  `hidden-portal-spot` reads this mark;
- `susBlocks`;
- bastions (`bastionBlocks`), where no pillar counts.

Block updates of `new-chunk-blocks` (water, lava) mark a chunk as still flowing (not in `lite-mode`).
Mansions and `alert-blocks` moved to stash-alert. The block lists default to the old profile's values. The deep readings are kept
in the region files; the isolated-air and cave-air-hole markers, which only drew on the old radar,
are not ported, nor is the detector's own 3D rendering.

### Phase trails

`chunk-analysis`'s edge scan (Edge scan group) compares the blocks on both sides of the edges between
nether chunks: ground that does not line up was generated at different times. It runs on every chunk
while `advancedEdgeAnalysis` is on (the default), whatever else is on.

- **Finding**: the largest connected stretch of air meeting solid across an edge, bastions and
  fortresses aside, over `largestEdgeAreaSizeThresh` (240) blocks. `edge-candidates` draws it in the
  world. `trail-finder`'s `phase-trail` answers where there is no ground older than 1.19 in or beside
  the chunk. The old counting scan (`phase-chunk-cutoff`, the edge filter blocks, the overworld scan and
  the radar's edge layer) is gone.
- **Prediction** (`data/PhasePrediction`), from what was found alone: the found chunks
  within `phase-prediction-source-radius` that share a line with the one just found, four of them over
  ten chunks at least, carry the trail on past both its ends -- `phase-prediction-reach` chunks, but no
  more than `phase-prediction-reach-ratio` of its length -- and across gaps of up to
  `phase-prediction-max-gap-fill`. A clump is no line. Predictions are never made from predictions.
- **Flown over**: the goals within 6 chunks of the account are set to 0 and stay so. While predictions
  are made, the ground round the account is closed to them the same way, so a trail is not predicted
  back over it. What was found is kept apart (`phaseFound`), so a trail flown along still counts towards
  where it goes on, in later sessions as well.

Unlike in the old addon, a find does not turn the chunk's terrain age into 1.12: that kept
`trail-finder`'s `phase-trail` from ever answering to the advanced scan.

### Black box

`black-box` keeps what an unattended run did in the game folder's `debug` folder. It runs in the
menus too, so a client sitting at a disconnect screen is still traced.

- **trace.log**: the prefixed chat lines (`trace-chat`, on), the account's position every
  `trace-position-seconds` (5), the joins and leaves, and a line whenever the modules' state changes:
  trail-follower's status, mode and goal, highway-scan's status and goal, the website's goal, the
  regear, auto-portal's phase, the lava escape, the portal errand, the flight mode, Baritone's process
  and goal, and the player's state (flying, lava, water, riding, dimension). Over 50 MB it is moved to
  `trace.1.log` at the next start.
- **stuck-<time>.json.gz**, written with `logoff-trips` (on) when a module logs the account off
  through `remote-foundation` (better-auto-log, coord-log, the follower and its hardstuck guard, the
  hunt, the regear, a find; a disconnect or restart from the website is not one), before the
  disconnect so the world is still there: the player (position, motion, health, inventory, armour,
  offhand, effects), every addon module and every active Meteor module with its settings, the addon
  modules' own fields, Baritone's state, the chunk data's maps for the chunks within
  `chunk-data-radius-chunks` (12), the entities and the blocks within `dump-radius-chunks` (3) and
  `dump-y-range` (40) of the account -- palette-indexed and run-length encoded per chunk, with the
  block entities -- and the last 4000 trace lines. Dumps older than `keep-dumps-days` (7) and beyond
  `keep-dumps-max` (99) are deleted.
- **HARDSTUCK.json**, beside each dump: the reason, the account, the server, the position and the
  paths of the dump, the trace and the game log. Nothing here waits on it or stops the client.
- **test-condition.json** (`test-conditions`, on): a check written by whoever is fixing a problem,
  run once a second in a real world -- `startWhen`, `expect`, `never` and `withinSeconds`, each
  condition an AND of `minY`, `maxY`, `dimension`, `near`, `farFrom`, `moduleActive` (+`active`),
  `followStatus` (trail-follower's while on, else highway-scan's), `onHighway`, `onGround`,
  `movedAtLeast`, `traceContains` and `baritoneInControl`. Passing renames it to
  `test-condition.passed.json`; failing to `test-condition.failed.json`, with a dump and the flag.

Not ported: the old box's client shutdown (`shutdown-on-trip`, `shutdown-on-logoff`, a test's
`shutdownOnFail`) and its `resume.json`, which `PersistentState` covers. The hardstuck guard is
trail-follower's.

### Advanced stealer

`advanced-stealer` marks stacks and moves only the marked ones.

- **The filter** (Items group) is one for single items and for what shulker boxes hold: a stack fits when
  it is on `items` and has the `enchantments`, with `enchantment-combination` OR (the default) one of
  them, with AND every one; enchanted books count by the enchantments they store. Either list left empty
  is left out. `1.19-items` (off) adds every item that came after 1.12.2 to `items` (the name is older
  than the cutoff). `durability-min-percent` (0) holds an item that wears out to having at least that
  much of its durability left; items without durability are not held to it. With both lists empty it
  marks no single item on its own. `invert-filter` (off) comes last, for single items and shulker boxes
  alike, and turns the verdict round: what the rest would mark is left unmarked, and every other one is
  marked (single items: with both lists empty still none).
- **Single items**: with `single-items` (on) an item that fits the filter is marked; with both lists empty
  none is. Nothing in the Shulkers group applies to single items.
- **Shulker boxes**: with `shulkers` (on) a shulker box is marked by the stacks in it that fit the filter.
  They count together towards its fill, each as its share of a full stack, a full stack in each of its 27
  slots being 100%; the fill has to lie between `fill-min-percent` (0) and `fill-max-percent` (100). With
  `combination` OR (the default) at least one of the listed items has to be in it, with AND every one of
  them (with `1.19-items` on, all of those too). With no items listed every item counts, and every
  shulker box in the fill range is marked, an empty one too when the minimum is 0; with enchantments set
  it then has to hold at least one stack that has them. `same-item` (off) also wants one item of those
  counting towards the fill to fill `same-item-percent` (50) of the box on its own, measured as the fill
  is. `invert-filter` turns the verdict of all of that round, last. With `items` totems, fill 60 to 100 and
  `invert-filter` on, every box less than 60% full of totems is marked, one without totems included.
- **Items after 1.12.2**: a list kept in the addon (814 items), checked against 1.21.11's items --
  1.13's ocean items, stripped logs and wood blocks; 1.14's village blocks, new slabs, stairs and walls,
  signs and dyes; 1.15's bees; 1.16's nether woods, blackstone and netherite; 1.17's copper, amethyst,
  deepslate, candles and cave plants; the Wild Update's mangroves, mud, sculk and frogs; 1.20's cherry,
  bamboo, hanging signs, sherds, trims and sniffer; the trial chambers and tuff of 1.20.5 and 1.21; the
  pale garden, resin and coloured bundles of 1.21.2 and 1.21.4; the plants, harnesses, shelves and
  copper gear of 1.21.5 to 1.21.9; 1.21.11's spears and nautilus armour; the spawn eggs of the mobs
  those versions brought. Items 1.13 only renamed (dyes, fish, skulls, the dirt path), the carved pumpkin and the petrified oak slab are not on it.
- **Highlight** (on): marked slots are coloured in every inventory screen, `item-color` for items and
  `shulker-color` for shulker boxes.
- **Take and Put**, in the containers of `screens` (single and double chests, shulker boxes): `buttons`
  (on) puts Take and Put above the container's top right corner, clear of inventory-tweaks' Steal and Dump,
  and right of them an `Auto-take: on/off` button that switches `auto-take` for the containers opened after.
  Take moves the marked stacks out of the container into the player's inventory, Put the marked stacks of
  the player's inventory into the container. `middle-click` (on) takes, as Take does, and with shift held
  puts, as Put does; over a shulker box or ender chest the click is left to `better-tooltips` when that opens contents with it. `auto-take`
  (off) takes on its own `auto-take-delay` (250 ms) after the container opened, once per container.
- Stacks move one shift-click at a time, `delay` (20 ms) plus up to `random-delay` (50 ms) apart, as
  inventory-tweaks' steal does, but on the client thread. A stack that does not fit stays where it is. The
  move stops when the container closes.
- `max-take` (36) caps what Take moves, shulker boxes and stacks of single items together: it takes only
  as many as the player's inventory is short of that number. The inventory is counted once when the take
  starts -- every shulker box in it, marked or not, and every marked stack of single items, a stack
  counting as one, worn armour and the offhand left out; a kind switched off (`shulkers`, `single-items`) is not counted. After that the stacks
  moved are counted, as the inventory itself catches up with the clicks only later.

### Chunk data files

One JSON file per 32x32-chunk region, `addon-chunk-data/<Dimension>/<regX>.<regZ>.json`, holding
`regX`, `regZ`, `dimension` and a `maps` object with one object per populated map, each keyed
`"x,z"` by chunk: `terrainAge`, `oldChunks`, `goalsRecent`, `goals1d12`, `goalsAncient`, and the deep
analysis's maps (portals, still-flowing chunks, phase trails, the area scans' findings and suspicion
levels). Maps under other names are skipped when a file is read. Files are written when a region
leaves memory, when the world is left and when the game closes; an unchanged region is not
rewritten. The upload to the web map carries only the maps it draws -- the five above plus
`portals`, `unfinishedChunks` and `goalsPhase` -- with a `render` block added; the file never
carries one.

## Building

```
./gradlew build
```

The jar lands in `build/libs/`.

## Installing

Mods folder, Fabric Loader 0.18.2 or newer on Minecraft 1.21.11, Java 21:

- `meteor-client-1.21.11-*.jar` -- Meteor itself. It bundles everything else it needs (the Fabric
  API modules it uses, orbit, starscript and so on); a separate Fabric API is not required.
- Baritone for 1.21.11, any one of:
  - `baritone-api-fabric-1.17.0.jar` from a local build of Baritone's `1.21.11` branch
    (`./gradlew :fabric:build -Pavailable_loaders=fabric`, output in `dist/`). The `api` or the
    `unoptimized` jar; not the `standalone` jar, whose API classes are renamed, which this addon
    cannot call.
  - `baritone-fabric-<version>.jar` from a local build of the `Nevarielle/baritone-1.21.11` fork
    (`./gradlew :fabric:build`; the plain remapped jar in `fabric/build/libs/`, named after
    `git describe`, e.g. `baritone-fabric-0.1.0-1-g2f48d71b.jar`). The build ends in a failed
    ProGuard step, which only concerns the shrunk copies; the plain jar is complete.
  - `baritone-1.21.11-SNAPSHOT.jar`, Meteor's Baritone build, from
    https://maven.meteordev.org/snapshots/meteordevelopment/baritone/1.21.11-SNAPSHOT/.

  All three ship the same `baritone.api` package, which is all the addon calls; the mod id does not
  matter. The one thing changed inside Baritone is its landing at a goal (`ElytraLandingMixin`, in a
  mixin config of its own that may fail to apply). The elytra process is looked for by what is in it,
  as the `api` jar renames it; the log says at startup which class it was found in, or that this build
  has none, and then Baritone lands at trail-follower's goals as it always did.
  The addon keeps its Baritone calls in one class (`pathing.BaritoneBridge`) that is only
  loaded once a Baritone is found, so without one the addon still loads: `highway-scan`,
  `auto-regear` and `addon-elytra-fly` then switch themselves off again the moment they are turned
  on and say in chat that Baritone is missing. The other modules and the HUD work without it.
- `highway-scan-1.0.0.jar` -- this addon.

Optional and compatible: Sodium 0.8.7+, Lithium 0.21.3+, Iris, ModMenu, ViaFabricPlus. Meteor
refuses to load beside OptiFabric, Feather, Origins and MoreChatHistory.
