# VisionSort Forge bridge

A small Java program that lets [VisionSort](https://github.com/RobertJBosch/VisionSort-releases),
a Magic: The Gathering collection app, play games with [Forge](https://github.com/Card-Forge/forge),
the open-source Magic rules engine. VisionSort uses it to test Commander decks against Forge's AI.

It is licensed under the **GNU GPL v3.0 or later** (see `LICENSE` at the root of this repository),
because it links Forge, which is GPL-3.0. VisionSort itself only starts it as a separate program
and talks to it over stdin / stdout.

## What it does

- Starts Forge headless. It doesn't use Forge's own `forge.view.Main`, so Forge's Sentry crash
  reporting is never switched on and nothing is sent anywhere.
- Reads one JSON request per line on stdin and writes one JSON reply per line on stdout. Everything
  Forge prints goes to stderr. See `Protocol.java` and `PlayCommand.java` for the messages.
- Re-seeds Forge's random generator before every game, so one process (Forge takes ~30 s to start)
  can play game after game, each repeatable from its seed.
- Gives each seat its own AI skill (`Skills`): one of Forge's profiles (Default, Cautious, Reckless,
  Experimental, Hard, Hardest), overrides of any of Forge's AI settings, and look-ahead off / on /
  max. `{"cmd":"profiles"}` lists every setting with Forge's own explanation and the values of
  Forge's profiles. A seat's look-ahead is bounded by its search counts, not by time, so its games
  repeat (with the work clock, 0.10.0); Forge's own "max" mode isn't used ("max" here uses its counts).
- Routes every AI decision through a hook (`DecisionHook`): it can log each one (what was asked,
  what was chosen) and let a policy change the answer. `MistakePolicy` gives a seat deliberate,
  always-legal mistakes at set rates, for VisionSort's "Novice" skill: skipped lands and spells,
  wrong targets, attackers held back or sent in, blocks skipped or added, other options, declined
  "may"s - each checked with Forge's own rules where it could be illegal. Without one, a seat plays
  exactly as Forge's own AI.
- `"first"` names the seat that plays first (otherwise Forge flips for it).
- `{"cmd":"resolve","names":[...]}` gives the name Forge knows each card by (a split card keeps
  "Fire // Ice"; double-faced, adventure and flip cards go by their front face), or null for a
  card this Forge version doesn't have - so a decklist can be checked before Forge silently drops
  a card from it.
- Records games (`"record": "steps"` or `"snapshots"`): one step per top-level decision, with
  Forge's own game events since the last step and a checksum of the game state as the decision
  was asked (`StateSnapshot`). `"stop_at": k` replays the same game to step k and returns the
  state there plus every checksum along the way. Games are a pure function of their seed, decks
  and settings, so the checksums match the recording exactly, in the same process or a new one.
- Seats a person against the AI (`{"cmd":"play_human"}`, see `HumanGame.java`). The human seat is
  Forge's own human player (`PlayerControllerHuman`), so Forge keeps every rule. Its GUI
  (`HumanSeat`) turns everything Forge asks a player into a decision message: priority with the
  actions you can take, paying mana, targets, attackers, blockers, confirmations, mulligans,
  choices, numbers and dividing combat damage. Each decision carries the game as that player may
  see it (`ViewState`). Answers come back as `{"cmd":"answer"}` and are applied the way a click
  on Forge's own table would be. An answer Forge won't take comes back "refused", with its
  reason. `concede`, `stops` (where you get priority) and `end` control the running game; one
  such game runs at a time. A practice option lets you redraw the opening hand for free before
  any mulligan. "ended" carries your answers, so the game can be replayed from its seed.
- Walks back and resumes games against a person (0.7.0): the same `play_human` request with
  `"replay"` (the recorded answers) plays the game again silently to where they run out, checking
  each decision's state checksum, then sends `resumed` (the state and the whole log) and goes on
  live. If the game went differently somewhere, it goes on live from there and says it wasn't exact.
- 0.7.1: dividing an amount among targets (damage, counters, shields) is a decision ("divide"), a
  phyrexian symbol can be paid with 2 life, and scry / surveil / "any number to the bottom" ask which
  cards and in what order.
- 0.8.0: play_human seats up to three AIs (a 4-seat table): you block only what attacks you, a player
  who loses is out while the others play on, and "ended" names the winner and how you went out.
- 0.9.0: `{"cmd":"watch"}` plays an AI-only game again and streams it like play_human (every hand
  shown), so a Test game can be stepped through on VisionSort's table.
- 0.9.1: a confirmation or choice about a card says which ("card", "card_name"), e.g. scry 1's top or
  bottom (the card is usually in the library, so not in the state).
- 0.9.2: fixes from an audit: a game stopped at its time limit is a draw (Forge called every player
  still in it a winner), and stays a draw if its thread throws while stopping; a dialog asked just as a
  game ends no longer waits for good; the next game starts only after the last one let go of its AI
  profiles; the combat-damage answer is checked like the divide answer; walking back is lighter.
- 0.9.3: "name a card" (Pithing Needle, Brain Pry, Meddling Mage...) is a "name_card" decision answered
  {"name": ...} and checked against the names Forge allows, instead of a list of every card Forge knows
  (~30,000); the combat-damage prompt names a token attacker.
- 0.9.4: a game against you says who plays first in its state ("first": the seat), from the coin toss on.
- 0.10.0: the AI's clock counts work, not time (`WorkClock`, loaded with `-javaagent:` the bridge jar):
  Forge 2.0.16's look-ahead also stops at time limits (10 s a decision however high a profile sets it,
  60 s a turn, a deadline per rollout, a first rollout timed to size the search), so Hard and Hardest
  games played differently from run to run and PC to PC. With the agent, only Forge's AI classes
  (forge/ai) read a counter that moves a fixed step each time they ask it the time, so those limits are
  reached after the same work everywhere; the ready message says `"work_clock": true`. Each priority
  action also says whether it can be paid for now (`"pay"`: `"yes"`; `"no"`, proven: even every mana
  source at its most can't cover the cost; or `"unsure"`) and whether it has a legal target
  (`"targets"`), so a table can keep what you can't do out of the way (`Affordable`). Built for Java 25.
- 0.11.0: two cheats an AI seat can be given, for VisionSort's "Cheater" skill. `"peek": {"hand": true,
  "library": 3}` lets it see every opponent's hand and the top cards of their libraries (`Peek`): around
  each of its decisions those cards get Forge's own temporary "may look", so its look-ahead plans against
  them instead of shuffling them as unknown; nobody else's view changes. `"lucky": true` arranges every
  shuffle of its own library (`Lucky`): an opening hand of 3 lands and 4 spells of mana value 3 or less,
  then land and spell in turn until it has 7 lands, then one land in three; otherwise Forge's own order.
  `"lucky": "opening"` arranges only the opening hand. Both leave a game repeatable from its seed.
- 0.12.0: `"facts": true` (on play, and on play_human, where they come with "ended") asks Forge, as the game
  goes, what VisionSort's blunder survey judges (`Facts`): each time an AI seat ends its turn (passes in its
  second main phase with nothing on the stack), the lands it could still legally play, the lands it played, its
  untapped lands and the spells it could pay for (with their timing and whether the cost has X); and every
  combat's attackers and blockers with their power, toughness, combat keywords and whether each is a commander,
  each defending player's life and commander damage, who survived, and the damage that reached players. Asking
  changes nothing: the same seed gives the same game, checksum for checksum. The game record's events now keep
  every item of their lists and maps (an 18-blocker combat was recorded as 12 and "...": 6); the decision log
  still shortens long lists.
- 0.12.1: fixes from a cleanup pass. Looking at abilities only to describe them (the facts, the "can't do now"
  actions) no longer moves Forge's ability-number counters, which order the AI's choices: a game is numbered as
  without them (`GameIds.mark` / `restore`). A replay whose last answer Forge refuses says it wasn't exact. A
  stops change is checked before it's recorded (an unknown phase made a save impossible to resume). A dialog
  answer that doesn't parse is refused instead of ending the game. A watched game stopped at its time limit is a
  draw. The facts keep the combat that ends the game. Player-facing text: no Java exception names, the card named
  instead of "it".
- 0.12.2: trample follows rule 702.19b (lethal damage before trample; numbered 702.19c in older rules). A combat-damage decision carries each blocker's lethal damage (`"lethal":
  {"<blocker id>": n}`: Forge's count - toughness less damage already marked or assigned - and 1 from a deathtouch
  source), and an answer that sends damage past the blockers before each has it is refused. Forge splits freely
  among blockers here (its orderCombatants rule is off: no damage assignment order).
- 0.13.0: a running AI game can be stopped (`{"cmd":"stop"}`, below), for VisionSort's Test runs: the bridge keeps
  reading requests while a `play` game runs (it answers `ping`, takes `stop` and `quit`, and refuses anything else
  with "A game is running"). The game ends at a decision, by whose turn it is: at once on the turn of a seat named in
  `now_on`, otherwise as the turn ends (at the first decision of the next turn) - or, if the turn is still going
  after `grace_s`, from outside, the way the time limit ends a game. A game that isn't stopped plays exactly as before.
- 0.13.1: `"turns": true` on a `play` request announces each turn as it begins
  (`{"type":"turn","game":<the play's id>,"turn":7,"owner":"B"}`), so whoever sends a stop knows whose turn it will
  land on - a play game says nothing else until its result. Announcing changes nothing in the game.
- 0.14.0: a game against you says more in its state, for VisionSort's play table. Each player has `"counters"`, their
  counters other than poison by Forge's name (`{"Energy": 2}`). Each player has `"can_make"`: the most mana they could
  make now from untapped sources (Forge's own estimate, the one its AI plays by, less any floating mana) and the
  colors those sources can make, in WUBRGC order. Each seat's zones have `"library"`: the cards in that library the
  viewer may look at or play (Courser of Kruphix's or Future Sight's revealed top card, Bolas's Citadel's), each
  in `cards` with its `"from_top"` (0: the top). All of it only reads the game: seeds, checksums and replays are
  unchanged.
- 0.15.0: blocking, for VisionSort's play table (its reports #7 and #8). A blockers decision has `"cant_block"`: for
  each of your creatures that can block, the attackers it can't block on its own, each with why
  (`{"<blocker id>": {"<attacker id>": "Emeria Angel has flying"}}`; also "... can't be blocked", "... is tapped",
  otherwise "the rules don't allow it") - Forge's own pairwise rule, checked before any of your blocks is made. A
  pair not listed may be blocked; rules about the whole set of blocks (menace, "blocks each combat if able") are
  still checked when the blocks are answered, as before. A refusal of a block now always gives its reason. A
  `play_human` request without stops stops at your declare-blockers step too (`"mine": ["main1", "blockers",
  "main2"]`). All of it only reads the game: seeds, checksums and replays are unchanged.
- 0.16.0: for VisionSort 0.3.4's play table: four additions, its combat rules sweep, and an optional stop for your own
  spells. The four additions only read the game: seeds, checksums and replays are unchanged. Saves whose answers
  covered the combat cases fixed below may replay differently from there on; the rest replay as they were.
  - Every play Forge allows (VisionSort's report #11: Ragavan, Nimble Pilferer exiled an opponent's Rose, Cutthroat
    Raider that the human player could then cast, and it was never offered). A priority decision's actions now include
    the plays on other players' cards that Forge lets you make - a may-play permission for you, or an ability any
    player may activate on a card you can see - in any player's battlefield, graveyard, exile, command zone, library
    or hand: Mnemonic Betrayal's graveyards, Havengul Lich's target, a card exiled face down for you. They come after
    the actions listed before, which keep their numbers and labels, and say where they are: "Cast Rose, Cutthroat
    Raider from Caesar, Legion's Emperor's exile", "... from the top of Isamaru's library"; a card you may play but
    not look at is "a face-down card". One you can't make now is listed with `"playable": false` and why, as before.
    Hidden cards stay hidden: a card in an opponent's hand or library that you may not see or play is never asked
    about. Asking changes nothing in the game (each ability's activating player, the ids handed out and the timestamp
    counter are put back); a pick asks the card again and plays the ability with the same text and cost, or is refused
    "Forge won't play that now". A play that lets you spend mana as though it were any type (Mnemonic Betrayal) is no
    longer ruled out as unpayable.
  - Combat's requirements. An attackers decision may have `"must_attack"` (`{"<creature id>": "goaded by Caesar"}`:
    goad, "attacks each combat if able" - never when attacking costs something), `"cant_attack"` (`{"<creature id>":
    {"<defender index>": "Goaded by Caesar: attack another player"}}`, also "Blazing Archon: creatures can't attack
    Caesar", "Pramikon, Sky Rampart: attack only Caesar (left)") and `"attack_cost"` (`{"<creature id>": {"<defender
    index>": {"cost": "{2}", "from": ["Ghostly Prison"]}}}`). A blockers decision may have `"block_most"`
    (`{"<creature id>": n}`, 0 for any number), `"must_be_blocked"` and `"must_block"`; its `"cant_block"` offers a
    creature that can block several the attackers it may block once it blocks a lure (the rules spike's F2), and names
    a card or protection where it can ("Black Knight has protection from white"). Blocks are accepted in any order
    (the pairs Forge refuses are tried again after the rest). A refused attack names the creature ("Grizzly Bears must
    attack: goaded by Caesar"), and an attack cost's payment says what it's for ("Pay {2} for Grizzly Bears to attack
    Caesar: Ghostly Prison"). The state's cards may have `"goaded_by"` (seats), `"direction"` ("left" / "right") and,
    on your creatures on your turn before attacks, `"must_attack"`. Each field is sent only when it has something to
    say.
  - Cards as they are now (Kenrith's Transformation turned a creature into a 3/3 Elk with no abilities, and the table
    showed the printed card). A card on the battlefield or the stack that differs from its printed card carries, only
    then, `"printed"`: the printed values it differs by (`name`, `types`, `power`, `toughness`, `keywords`, only
    those), and `"text_now"` when its abilities changed: its rules text as Forge's own card panel words it now, with
    hidden keywords such as a Lure's, one ability a line, `""` for none. The baseline is Forge's current state before
    effects, so a copy differs by its name alone (a Clone of a Serra Angel: `"printed": {"name": "Clone"}`), and a
    characteristic-defining power or toughness (Tarmogoyf's) isn't compared. `keywords` says more: protection,
    landwalk, prowess, infect, wither and the evasion keywords, by their titles ("Protection from creature", "Ward
    {2}", "Swampwalk"), and the lure family ("Lure", "Must be blocked"). A card whose text Forge can't give logs one
    line per game and sends no `text_now`.
  - Taxes. A decision asked while Forge asks you to pay "unless" (`payCostToPreventEffect`: Rhystic Study, Smothering
    Tithe, Mana Leak, Power Sink, cumulative upkeep, echo) has `"unless"`: `{"ask": 3, "card": 108, "name": "Rhystic
    Study", "cost": "{1}", "otherwise": "Taxes draws a card", "repeats": true, "can_pay": true}` - `ask` counts the
    questions in the game, `cost` is mana or life ("2 life"), `otherwise` says what happens if you don't pay,
    `repeats` that the card will ask again (a permanent's trigger), `can_pay` false when your sources provably can't
    pay it. A mana tax is the payment itself (cancel: you don't pay), a cost of life Forge's Yes / No. Attack costs
    (Ghostly Prison) are not marked. When Forge settles a tax without asking you, the log says so ("You can't pay {1}
    for Rhystic Study, so ..."), and bridge.log has a `tax:` line for each tax asked and how it ended. A `stops`
    command may carry `skip_taxes` (the app's own choice; the bridge ignores it).
  - Combat damage: `"trample"` is true only for an attacker with trample (or trample over planeswalkers) - Forge
    passes the defender for every attacker it asks about, and a non-trampler blocked by two or more creatures could
    send damage to the player. A new `"divide": true` marks damage divided as its controller chooses (Butcher Orgg,
    when they said yes), which may go to the player with no lethal-first rule, and `"defender"` (a player or card
    reference) names who gets the damage past the blockers. A planeswalker in the blockers (trample over
    planeswalkers) has its loyalty less damage already assigned as its lethal amount, and Auto gives it that.
    Lethal damage before trample is rule 702.19b (702.19c is trample over planeswalkers).
  - Blocking: `"cant_block"` no longer refuses every other attacker to your creatures while a lure that one or two
    blockers meet ("must be blocked if able": Canopy Stalker) stands unblocked, when other creatures of yours could
    meet it. A blockers decision may have `"min_blockers"` (`{"<attacker id>": {"n": 2, "why": "menace"}}`, or the
    ability's words) and `"cant_block_any"` (`{"<creature id>": "Grizzly Bears is tapped"}`, "Pacifism: enchanted
    creature can't attack or block", "... can't block this combat"). A refused set of blocks is said in plain words
    from Forge's state ("Foriysian Brigade must block Prized Unicorn", "Boggart Brute has menace: block it with two or
    more creatures, or none", "Mogg Flunkies can't block alone"), with Forge's own text beside it in bridge.log. A
    card's own "can't block" words name it once ("Battlefield Percher can block only creatures with flying"), and
    landwalk is named ("Bog Raiders can't be blocked: it has swampwalk").
  - The state's attacks have `"blocked": true` when Forge counts an attacker blocked, sent only then: one whose
    blockers all left stays blocked.
  - Stops: `"own_spells": true` gives you priority with your own spell, ability or trigger on top of the stack, to
    respond to it (Forge gives the caster priority again; the bridge passed it). Absent means off, as before; it is
    kept in the answers with the other stops.
  - The `ready` message has `"bridge"`: the jar's own version (from its manifest), so a save names the bridge that
    played it. bridge.log has a line for every refused answer, with the decision and why.
- 0.16.1: a priority play listed as not playable now (`"playable": false`, with its why) is refused with that why
  ("Forge won't play that now: <why>"), and the same decision is asked again. The bridge used to take it: Forge's priority input finds out only while playing it, so the try failed
  with nothing said and priority came again as a new decision - or, where Forge's play doesn't ask again what its
  offer asked, the play went through (Rootwalla's "Activate only once each turn", activated twice: a 6/6). The
  protocol is unchanged: such an answer gets the refusal any wrong answer gets. Also a tidy of the combat and statics
  code that changes no decision, action number, word or checksum. Seeds, checksums and replays are unchanged: no saved
  game in VisionSort's replay corpus plays such an action, and its 43 files replay as on 0.16.0.
- 0.17.0: day and night, for VisionSort's play table (its report #15: daybound werewolves did transform, but nothing
  said so). A game against you says in its state whether it's day or night (`"day"`: `"day"` or `"night"` once the
  game has day and night, null before - read with Forge's `isDay()` / `isNight()`). And Forge's own game log now says
  what it didn't (`DayNightLog`): "It becomes night." / "It becomes day." when it changes (once: Forge fires its event
  on every change asked, day to day too), "Hound Tamer transforms into Untamed Pup." when a permanent transforms,
  "Wolfkin Outcast enters transformed as Wedding Crasher." for one that enters on its back face, and "Bruna, the
  Fading Light and Gisela, the Broken Blade meld into Brisela, Voice of Nightmares." (the two in alphabetical order).
  A morph turned face up, a copy and a meld card are not transforms. The lines are part of the game's log, so a
  resumed, walked-back, watched or replayed game, and a Test game's log, have them too. Seeds, checksums and replays
  are unchanged: writing to the log fires no game event and the checksums never read it (the checksum's own label for
  day / night is the other way round - "day" at night - and stays so, for saved games' checksums). The state also says
  who has the initiative (`"initiative"`: a seat or null, as `"monarch"`), and each player's city's blessing
  (`"blessing"`: true / false) and speed (`"speed"`: 0 for none yet, then 1-4), read as the checksums read them, for
  VisionSort's seat panels.
- 0.19.0: why each play was allowed, for the log of VisionSort's play table. `"update"` and `"resumed"` have `"why"`
  beside `"log"`: the facts of the lines that have any, each with `"at"`, its line's place in this message's `"log"`.
  - `"kind"`: `"cast"`, `"activate"` or `"land"` (a play), `"trigger"`, `"copy"`, or `"card"`, any other line about one
    card. `"name"`, and for a card the viewer may see `"card"` (its id), `"set"`, `"number"` and `"token"` (true, or left
    out). Any other card is "a face-down card", with none of these: the state's own test decides (`ViewState.sees`).
  - A play, trigger or copy has `"seat"`; an ability or trigger its words, `"text"`.
  - A play has `"timing"`, the first of Forge's tests that lets it be played now: `"instant"`, `"flash"`, `"flash_self"`
    (its own text, for this cast), `"main"`, `"flash_from"`, `"effect"` (cast as something resolved), `"ability"`,
    `"sorcery_speed"` or `"loyalty"`, or `""` when none explains it; `"timing_from"`, the card that gave it; `"zone"` and
    `"zone_seat"`, where it was played from; `"by"` (`"command"`, `"self"`, `"permission"`, `"effect"` or a keyword's name)
    and `"by_card"`, what allowed that. A land has `"land"`: [this turn's how-manieth, how many are allowed (0: any number)].
  - A cast, and an ability that costs mana, has `"cost"` as printed, `"paid"`, `"x"`, and `"cost_why"`: a list of `{"why",
    "name", "amount"}`. What was chosen or owed: `"tax"` and `"additional"` (both with `"times"`), `"alternative"`, `"free"`.
    What changed it: `"less"`, `"more"` or `"set"` (Trinisphere), with the ability's words, `"text"`, `"own"` (true: the
    spell's own) and `"keyword"` (affinity, and `"name"` is who gives it). What paid in place of mana: `"tap"` (convoke,
    improvise, waterbend) and `"sacrificed"` (emerge) with `"cards"`, and `"exile"` (delve). `"over"`: `"generic"` when the
    discounts came to more than the generic mana there was, `"least"` when a discount's own limit stopped it.
  - `"unexplained": true` when all of that together doesn't give what was paid (offering, assist, a Defiler's symbols): then
    no change is named, and nothing is guessed. `CostChanges` follows each payment through the controller's own questions.
  - A trigger has `"cause"`, what set it off (`TriggerCause`): `{"why", "card"?, "cards"?, "seat"?, "amount"?, "to"?,
    "to_seat"?, "step"?}`, `"why"` a code such as `"entered"`, `"died"`, `"attacked"`, `"cast"`, `"damage"` or `"step"`. A
    drawn card isn't named. A kind of trigger without a code has no `"cause"`.
  - `Moves`: a line in the game's log for every card that changes zones, "Birthing Pod put Junji, the Midnight Sky onto
    the battlefield from Konstari's library.", but for those another line tells: a spell cast or resolving, a land played, a
    draw. (Forge logs only the battlefield to the graveyard or exile; those lines, its discards and its "milled" get the
    facts too.) Cards moved together share a line; a card the viewer may not see is counted, not named. It replaces the
    line of 0.18.0 for a card put onto the battlefield from a hand.
  - That line's `"kind"` is `"move"`: the first card's fields as above, `"cards"` (all of them, when several), `"hidden"` (how
    many more), `"from"`, `"from_seat"`, `"to"`, `"to_seat"` (-1: nobody's), `"how"` (`"sacrificed"`, `"destroyed"`, `"discarded"`,
    `"hand_size"`, `"milled"`, `"countered"`, `"created"`, `"commander"`), `"paying"` (true: for a cost), `"via"` (the card that
    sent it there instead), `"exiled_with"` (whose exile ended) and `"by"`, what moved it: `{"kind", "name", "card"?, "seat",
    "text"?, "cause"?, "n"?}`, left out when the game doesn't say. `"n"` numbers each play, trigger and copy, on its own line
    and here. `WorkClock`'s agent has `GameAction.changeZone` tell `Moves` the cause, which its event leaves out.
  - `Changes`: lines for what changed on the board, "Burst of Strength put a +1/+1 counter on Spike Feeder (now 3).", in a Test
    game's log as well. `"kind"` is `"change"`; the first card's fields, `"cards"` and `"hidden"` as a move's (none for a line
    about a player); `"what"`; `"seat"`, whom it's about; `"by"` and `"paying"` as a move's. With each `"what"`:
    - `"counters"`: `"type"`, `"amount"` (below 0: taken off), `"now"` (each of `"cards"` has its own) and `"entered"` (true: the
      card came with them). `"player_counters"`: the same for a player; poison and radiation have Forge's lines.
    - `"control"`: `"from_seat"`, and `"back"` (true: its owner's again, because what gave it away ended).
    - `"attached"` and `"unattached"`: `"to"` and `"from"`, `{"name", "card"?}`, or `"to_seat"` / `"from_seat"` for a player.
    - `"copy"`: `"of"`, `"was"` (the card's own name) and `"over"` (true: it ended). `"phased"`: `"out"`. `"regenerated"`.
    - `"coin"`: `"heads"`. `"dice"`: `"sides"`, `"rolls"`. `"monarch"`, `"initiative"`: `"from_seat"`. `"speed"`: `"was"`, `"now"`.
    - Sent with facts only, for a log that can leave them out: `"shuffled"`; `"tapped"` and `"untapped"`, by an effect, not a cost;
      `"stats"`: `"change"` ("+3/+3"), or `"size"` ("2/2") for what became a creature, `"gained"` and `"lost"` (keywords).
  - What caused a change isn't in Forge's events. `WorkClock`'s agent has `AbilityUtils.resolveApiAbility`, the one method that
    carries out abilities, tell `Changes` which; a change looks up the call stack for the nearest: that, a cost being paid,
    the end of an effect, or a static ability. When there's none, `"by"` is left out. The same agent has Forge's own methods
    tell of control, copies, the monarch and the initiative, which fire no event, and of who rolls dice.
  - `"kind"` `"step"` and `"mana"`: a step's name, a card tapped for mana. Nothing else is sent with them.
  - A question is always asked with its own text and buttons. While an opponent took its time, Forge's "Waiting for
    Konstari..." could be sent in its place on a busy PC, with nothing to pick, or a resumed game went another way.
    `-Dvisionsort.asks.held=<ms>` holds up the thread that asks, for VisionSort's test of that.
  - Two fixes for the seat VisionSort plays. Convoke, improvise and waterbend are asked as a `"choose"` with every card that
    could help (`"min"`: 0; `TapsForCost`), and a creature of several colors asks what it pays for when that matters; before,
    it was a `"confirm"` with only OK, and a saved game that answered that goes on as it did. Auto pays for an emerge cost
    or an offering; before, it paid nothing.
  - The timing, the zone and what allowed it are read when the play is chosen, before anything of it happens
    (`playChosenSpellAbility`, for people and AIs alike), and the cost once it's on the stack (`PlayReasons`). It only
    looks: ids it uses up are given back, no random number is drawn, and the checksums don't read it or the log. An error leaves the line with its card only, and one line in bridge.log for each kind of
    play. `-Dvisionsort.why.fail=<kind>` makes the facts of a kind fail, for VisionSort's test that a game goes on
    unchanged. A Test run doesn't gather them.
- 0.18.0: what cards keep (VisionSort's report #19) and what players chose and paid (its report #17), for
  VisionSort's play table.
  - Who may see a face-down card is Forge's own rule now (`CardView.canFaceDownBeShownTo`), whoever owns the card: a
    player something lets look at it, or its controller on the battlefield and the stack. Your own card under
    Necropotence, or under an opponent's Gonti, is `"hidden"`; an opponent's card you exiled with Gonti is named, and its
    play reads "Cast Grizzly Bears from Bears's exile" (the name was blank, as it was for your own foretold card:
    "Cast  from exile"). One you may look at in exile is sent as the
    card it is (its own cost, types and text, not a face-down 2/2's). Choices, and the messages about dividing combat
    damage, call any other "a face-down card" (they had no name, or - a refused division of damage among blockers - the
    opponent's morph's real one). One function decides it all, `ViewState.sees` / `nameOf`.
  - A permanent in the state of a game against you says what it keeps, each field only when there's something:
    `"exiled_cards"`, the ids of the cards it exiled that are still in exile (Forge's `getExiledCards`, so Bojuka Bog's
    too: whether its text uses them again is the reader's to judge); `"encoded"` (cipher) and `"haunted_by"`, ids;
    `"paired_with"`, an id (soulbond); `"merged_with"`, the names of the other cards it's mutated with; and `"chosen"`,
    what was chosen for it: `"type"`, `"colors"` and `"name"` (lists), `"player"` (a seat), `"number"` (text), `"cards"`
    (ids), `"even_odd"` (`"odd"` / `"even"`) and `"mode"` ("Khans"). A card in exile says why it's there in
    `"exile_status"`: `"foretold"`, `"plotted"` or `"adventure"`.
  - None of it names a hidden card: it's sent as an id, and the card's own object says `"hidden"`. A hidden card in exile
    also sends its `"exile_status"` and `"counters"`, which everyone can see. Choices are read from the card's view,
    where Forge leaves out a secret one (Emissary of Grudges, Stalking Leonin) until it's revealed; it doesn't for
    secretly chosen cards (Speedbrood Stalker), so a card that chooses in secret sends no `"cards"`.
  - What players chose and paid, in Forge's own game log (VisionSort's report #17: an AI chose for Dr. Eggman six
    times and nothing said so). Three kinds of line Forge has no event for:
    - a villainous choice (`ChoiceLog`): `Konstari chose for your Dr. Eggman: "Opponent discards a card."`, with
      "(no cards in hand)" or "(nothing to sacrifice)" when the option can do nothing;
    - an "unless" cost, once for each player asked: "Athreos, God of Passage: Konstari paid 3 life", "Rhystic Study:
      Konstari didn't pay {1} - you draw a card", "You can't pay 3 life for ..." when Forge doesn't ask. None for a
      player asked after another one paid, nor for "you may pay. If you do, ..." (`UnlessSwitched`). What happens is
      worded for whoever pays, so it's right for an AI too, and for cards whose script Forge words badly (Athreos). The
      note the bridge sent the player for a cost they can't pay is this line now;
    - a card an effect puts onto the battlefield from a hand (`ExtraLog`, which was `DayNightLog`): "Cityscape Leveler
      was put onto the battlefield from Konstari's hand." A card that enters face down isn't named; a spell that
      resolves and a land that's played have no such line.
    An AI that looks ahead plays choices in a copy of the game, and those aren't said. A villainous choice you're asked
    carries `"card"`, `"card_name"` and `"villainous": {"by": seat}`, who gives it (a `choose` with no card before).
    The lines are part of the game's log, so a resumed, walked-back, watched or replayed game has them, one played on an
    older bridge too.
  - A library card is in the state only if Forge lets you look at it, or something lets you play it from there
    (VisionSort's report #20): an option that only changes a spell's cost no longer counts. Demon of Fate's Design puts
    its pay-life option on every enchantment you own in every zone, library included, marked as granting no zone
    (`MayPlayDontGrantZonePermissions`); with it out, a Curses deck's ~30 library enchantments came in the state and
    in priority's "can't do now" plays, none of them castable. Forge's own check (`SpellAbilityRestriction`) lets such
    an option count only in your own hand; `ViewState.mayPlayThere` is the bridge's, for the state and the plays.
  - Seeds, checksums and replays are unchanged: nothing here is read by the checksums, writing to the log fires no
    game event, and a saved answer names an action by its number, not its label.

- 0.20.0: `"ready"` has `"contract"`: 1, and so has the jar's manifest (`VisionSort-Contract`, with `VisionSort-Forge`, the
  Forge version it's built for). VisionSort can then update the bridge without a new version of itself: it runs only a
  bridge that says its own number ("The contract", below). Nothing else changes: seeds, checksums and replays are as in
  0.19.0.

- 0.21.0:
  - A refused answer leaves nothing behind. Two targets were picked, Forge refused the second, and the player then chose
    none: Forge exiled the first, still selected (VisionSort's game #42). Now everything the answer had selected is taken
    back before the question is asked again: cards, players, targets, and the amounts asked for while a spell with
    divided damage gets new targets. What a refused attack or set of blocks declared is taken out of the combat too. The
    combat is in the checksum, so until now a game with one of those parted there when it was replayed.
  - A refused target comes with Forge's reason: "Forge won't take Grizzly Bears: Cannot target this card (must have
    different controllers)". It was in the text of the question asked again.
  - A replay isn't stopped any more by the number Forge gives a hidden effect of its own ("Static Effect #50347294"). It
    counts every ability built, the AI's look-ahead included, and that can differ between two runs of the same game. When
    a checksum doesn't fit, the number that makes it fit is searched for (`ReplayMatch`), up to 10,000 either way. The
    checksum itself is unchanged, so games recorded on any bridge gain from this.
  - `resumed` has `"checksums"`, this run's for each answer replayed, and `"numbers"`, how many such numbers differed (left
    out when none did). The log says each number put right, and for a replay that stops: where, the kind of decision
    asked and recorded, both checksums, and how many numbers were tried. `-Dvisionsort.effects.off=<n>` puts the numbers
    off by n and up to 4 more in every checksum, for VisionSort's test of all this.
  - A replay says how far it is: `{"type": "replaying", "done": 120, "of": 257}`, the answers without the changes of stops,
    at most twice a second and not in the first half second. It needs no answer, so the contract stays 1.
  - A replay that reaches the game's end with answers left over isn't exact any more: that's not the game recorded.
  - Why each creature could attack or block, or had to (`CombatReasons`). `"why"` has two more kinds, `"attack"` and
    `"block"`, for one declaration, however many lines of text its log entry has: `"seat"`, and `"creatures"`, each with
    `"card"?`, `"name"`, `"set"?`, `"number"?`, `"token"?`, `"to_seat"?` (the player attacked) or `"to"?` (the names of the
    planeswalker or battle attacked, or of what it blocked), and `"why"`: a list, empty when nothing was unusual. A creature
    whose reasons couldn't be read has `"unread": true` in its place. Nobody blocking has no `"why"`.
    - A reason's `"code"`: `"haste"`, when it needed it; `"goad"`; `"must"`; `"attack_cost"` with `"cost"`; `"defender"`;
      `"reach"`, against a flier, with `"keyword"` `"reach"` or `"flying"`; `"blocks_more"`; `"must_block"`, with `"to"` for
      an attacker that must be blocked. `"words"` are the attack and block decisions' own.
    - `"from"`: the cards behind it, by their own static ability. `"given": true`: something gave it that Forge doesn't
      keep, such as Act of Treason. Neither: the creature's own. `"as_though": true`: a card only lets it act as though it had
      haste or reach.
    - Noted as the player has chosen, sent on Forge's event: by then the attackers are tapped, and nothing says any more
      that they had to attack.
    - The attack decision's words name no card you can't see (Kardur turned face down), and leave out a requirement that
      only the creature's own controller would meet.
    - `-Dvisionsort.why.fail` takes several kinds: `cast,attack,block`.
  - Conceding with three or more players left lets the others play on. Forge releases what it was asking you only when the
    game is over, so the game waited for good. Now what you're asked is given up, and Forge takes you out at its next
    check of state-based actions; `ended` says "Konstari won (you were out: you conceded)". With two players left nothing
    changes: that's the game.
  - Another player's hand shows the cards something lets you look at (Telepathy, Revelation), by Forge's own rule, as
    libraries do. They were `"hidden"` unless the practice option showed the hand.
  - `play` waits for a game just left to stop, as `watch` and `play_human` do. A Test run started while an AI was still
    thinking in the game just left had its games refused until it was done.
  - A watched game that Forge won't stop at its time limit ends `"failed"` with `"restart_required"` 10 seconds later, and the
    process exits. Until now it said nothing, and every game after it was refused.
  - A replay takes a change of stops when it was made. The record has it between two answers and doesn't say more: it was
    applied at the first of them, a decision early if it was made with the second one open, so a stop turned off at the
    decision it had led to lost that decision and every answer after it. Now it waits for the next decision; where the
    stops before and after it disagree, you're asked if this is the state the next recorded answer was given in. Nothing
    new is recorded, so older saves gain from this too. After the last answer there's nothing to compare with: you're
    asked wherever either would. If the game really is another one just there, the replay ends at the next decision both
    agree on, which can be later than before.
  - The log says a land or an artifact that got a keyword got it ("Heroic Intervention gave Forest hexproof and
    indestructible"), not that it was made "a noncreature permanent".
  - Seeds and checksums are unchanged.

- 0.21.1: "name a card" takes the name on a card's printing as well as Forge's own. Forge knows Mathise, Surge Channeler as
  Simon, Wild Magic Sorcerer, and answered "can't be named here". A name that's another card's own stays that card's. Seeds,
  checksums and replays are unchanged.

The hooked controller is generated from Forge's jar, since Forge's ~113 decision methods change
between releases. After upgrading Forge, regenerate it:

```
java -cp <forge>/forge-gui-desktop-<version>-jar-with-dependencies.jar tools/GenerateHookedController.java src/main/java/visionsort/bridge/HookedControllerAi.java
```

## The contract

A fix to this bridge reaches VisionSorts that are already installed, so a new bridge talks to older apps. The contract
is a number for what the two say to each other. A VisionSort runs only a bridge with its own number.

**It goes up** when a VisionSort built for the current number would play wrong with the new bridge:
- a command or a field that's removed or renamed
- a field whose meaning changes
- a new kind of decision, or a new message, that the app has to answer

**It stays** for a bug fix, for a new field, and for a new message the app needn't answer: VisionSort passes over what it
doesn't know. When in doubt, raise it: that only means the bridge waits for the next version of VisionSort.

The number is in two places that must agree: `Protocol.CONTRACT`, which `"ready"` says, and `bridge.contract` in `pom.xml`,
for the jar's manifest. Bridges before 0.20.0 have none.

## Requirements

- Forge **2.0.16** (`forge-installer-2.0.16.tar.bz2` from Forge's GitHub releases), unpacked.
- Java **25 or newer** to run it (VisionSort uses Temurin 25 LTS; the work clock uses
  `java.lang.classfile`). A JDK 25 and Maven 3.9 to build it.

## Building

Forge's desktop jar isn't published to a Maven repository, so install it into your local one
first. `forge/forge-gui-desktop.pom` describes it; the pom inside the jar can't be used, because
it names a parent that isn't published.

```
mvn install:install-file -Dfile=<forge>/forge-gui-desktop-2.0.16-jar-with-dependencies.jar -DpomFile=forge/forge-gui-desktop.pom
mvn package
```

That gives `target/visionsort-forge-bridge-<version>.jar` (the version in `pom.xml`).

`ReplayMatch` has a check of its own, on made-up states (`src/test`; a plain `main`, so there's no test library to get).
Run it after a build that changed it; it takes a second and says what's wrong, if anything:

```
java -cp "target/classes;target/test-classes;<forge>/forge-gui-desktop-2.0.16-jar-with-dependencies.jar" visionsort.bridge.ReplayMatchCheck
```

`GameCheck` plays real games over the protocol: conceding at a table of four, a hand a card reveals, changes of stops
replayed, games that are slow to stop or never do. Run it from Forge's folder with the command under "Running", with `<path>/target/test-classes` added to
`-cp` and `visionsort.bridge.GameCheck <a folder for its decks>` in place of `visionsort.bridge.Main`. It takes under a
minute. `GameCheck <folder> limit` is right when the process ends with 3.

## Running

Put a `forge.profile.properties` in Forge's folder that points `userDir` and `cacheDir` at folders
of your choice. Otherwise Forge keeps its data under `%APPDATA%\Forge` (see Forge's
`forge.profile.properties.example`).

Then, from Forge's folder (Forge finds `res/` relative to the working directory). This is the
Windows form: on Linux / macOS use `:` between the jars and `\` to continue the line.

```
java -XX:+UnlockExperimentalVMOptions -XX:hashCode=2 -XX:ActiveProcessorCount=1 -Xmx4096m -Dfile.encoding=UTF-8 ^
     -javaagent:<path>/visionsort-forge-bridge-<version>.jar ^
     -cp "forge-gui-desktop-2.0.16-jar-with-dependencies.jar;<path>/visionsort-forge-bridge-<version>.jar" ^
     visionsort.bridge.Main
```

**`-XX:hashCode=2` matters.** Without it, a seeded game repeats exactly only as the first game in a
fresh process: Forge's AI iterates some sets ordered by Java identity hashes, which depend on
everything the process did before. With it, every game is a pure function of its seed, decks and
settings. **`-XX:ActiveProcessorCount=1` matters too:** Forge's AI weighs attackers on a thread pool,
whose order otherwise varies from run to run. **`-javaagent:` the bridge jar** gives the AI its work
clock, without which games with look-ahead (Hard, Hardest) don't repeat. The `ready` message reports
`"repeatable": true` when both flags are set and `"work_clock": true` with the agent, and every game's reply says whether that game is. The bridge also lifts Forge's 5-second limit on each AI decision to the game's own
timeout, so a busy PC can't turn a slow decision into a pass.

Then send a request - one JSON object per line, for example:

```
{"cmd":"play","id":1,"seed":101,"format":"Commander","lookahead":"off","log":true,"players":[{"name":"A","deck":"X:/decks/a.dck","profile":"Default"},{"name":"B","deck":"X:/decks/b.dck","profile":"Hardest"}]}
```

With `"turns": true` in the request, each turn is announced as it begins, while the game plays:

```
{"type":"turn","game":1,"turn":8,"owner":"B"}
```

While that game plays, a stop names it by the play's id and the seats whose turn ends it at once:

```
{"cmd":"stop","game":1,"now_on":["A"],"grace_s":60}
```

The stop has no reply of its own: the game's result says it was stopped, on which turn and whose, how it ended
(`at_once`, `after_turn` or `grace`) and how long after the stop, and names no winner:

```
{"type":"result","id":1,"seed":101,"stopped":true,"end_reason":"Stopped","turns":9,"stop":{"turn_owner":"B","turn":8,"how":"after_turn","ms_after_stop":48},...}
```

A stop for a game that isn't running (it has just ended) is ignored.

A game against you (`play_human`) sends each decision with the game as you may see it (`ViewState`). From a real
one, with Courser of Kruphix in play: your player (`counters` and `can_make` from 0.14.0), and the card on top of your
library, which every player may see.

```
{"seat":0,"name":"You","human":true,"life":20,"poison":0,"library":51,"hand":4,"mana":{},"commander_damage":{},"lost":false,"lands_played":1,"counters":{"Energy":1},"can_make":{"total":1,"colors":"WUBRGC"}}
"zones":{"0":{"hand":[47,48,21,55],"battlefield":[16,14,2,35,57],"graveyard":[],"exile":[],"command":[],"library":[12]},...}
{"id":12,"owner":0,"zone":"library","name":"Aether Hub","set":"M3C","number":"317","controller":0,"tapped":false,"types":["Land"],"cost":"","text":"...","damage":0,"token":false,"face_down":false,"commander":false,"counters":{},"attached_to":null,"keywords":[],"from_top":0}
```

A bad request gets `{"type":"error","message":...}` and the bridge carries on. A reply with
`"restart_required": true` (a game that wouldn't stop, or the JVM out of memory) is the last
one: the process exits after it, so start a new one.
