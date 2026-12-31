# Trade Master

**[简体中文](README.md) ｜ [English](README.en.md)**

An automated **librarian enchanted-book trade rerolling pipeline** for Minecraft **1.18.2–26.3** (Fabric, **client-side only**): it summons a villager, waits for it to take the lectern, rerolls its profession until the trade you want shows up, locks the trade, (optionally) names the villager with an anvil, sends it away, and stores or recycles the books — every step configurable.

---

## Contents

[Overview](#overview) · [Requirements](#requirements) · [Installation](#installation) · [Quick start](#quick-start) · [The rig and coordinates](#the-rig-and-coordinates) · [Pipeline (12 phases)](#pipeline-12-phases) · [Reroll mechanisms](#reroll-mechanisms) · [Trade detection](#trade-detection) · [Matching and budget](#matching-and-budget) · [Locking](#locking) · [Naming](#naming) · [Storage](#storage) · [Arrival check and staging area](#arrival-check-and-staging-area) · [Special villagers](#special-villagers) · [Villagers (work block and profession)](#villagers-work-block-and-profession) · [Anti-stall and self-healing](#anti-stall-and-self-healing) · [Anti-cheat / legit mode](#anti-cheat--legit-mode) · [Settings reference](#settings-reference) · [Commands and hotkeys](#commands-and-hotkeys) · [Config entry points](#config-entry-points) · [Compatibility and risks](#compatibility-and-risks) · [Building](#building) · [License and credits](#license-and-credits)

---

## Overview

Set up a lectern and two buttons (summon / send-away) and the mod will:

1. detect the enchanted-book trades a villager offers, using the **detection mode** you pick;
2. **lock** the trade when it matches your targets, optionally **name** the villager with an anvil to record the price, then send the villager away;
3. if nothing matches, **break and replace the lectern** over and over to reroll the profession until your enchantment shows up;
4. when the inventory fills up, **store the books in chests** or **grind them back into plain books**, with cursed books handled separately.

## Requirements

| Item | Value |
|---|---|
| Game version | Minecraft **1.18.2–26.3** (10 Fabric nodes; Forge/NeoForge targets were removed) |
| Loader | Fabric Loader (version depends on the MC node) |
| maLiLib | Optional/recommended on every node (not bundled): with a maLiLib meeting that node's minimum, Mod Menu opens the maLiLib config screen; absent/too old → the built-in six-tab screen. Fabric may log a soft "recommends" warning |
| Java | **JDK 25 to build**; runtime Java follows the MC version (17+ for 1.18.2) |
| Side | **Client only** (`"environment": "client"`, no server installation) |
| Required | The matching **Fabric API** |
| Build | Gradle 9.6.1 + Stonecutter 0.9.8 + Modstitch 0.8.5 |
| Optional | clientcommands (coexistence probe only, **no API coupling**); **Mod Menu** (optional, opens the six-tab mod screen); **maLiLib** is also optional/recommended (not bundled): a satisfying version routes Mod Menu to its config screen, otherwise the built-in screen; the `V` hotkey always opens the built-in screen. The 26.2 `main` tree remains a single jar (requires maLiLib >= 0.29.3) |
| License | **GPL-3.0** |

## Installation

1. Install Fabric Loader and put **Fabric API** into `mods/`;
2. Put `trade-master-1.0.0.jar` into `mods/`;
3. Launch the game.

## Quick start

1. **Build the rig**: lectern + summon button + send-away button (optional: chests / grindstone + anvil + name tags);
2. **Fill in the coordinates**: press `V` to open the main menu → "Settings" tab → click the row's `[pick in game]` suffix to arm the picker, then right-click the target block (or press the `P` hotkey);
3. **Pick targets**: on the "Enchantments" tab, tick the enchantments you want and set **level** and **max price**;
4. **Start**: hotkey `R`, or `/trademaster start`.

## The rig and coordinates

| Coordinate | Purpose | Required | What clearing the field does |
|---|---|---|---|
| Lectern | The block broken/placed; also the anchor of the arrival check | Yes | **Not** clearable (guarded on purpose) |
| Summon button | Pressed to let the minecart grab a villager | Yes | Not clearable |
| Send-away button | Dispatches the current villager | Yes | Not clearable |
| Grindstone | Target of sand-wheel (grindstone) mode | No | **Clearing it disables sand-wheel mode** |
| Staging origin + extent | Two coordinates forming a box-shaped staging area (origin + signed extent, in blocks) | No | Clearing either one counts as "incomplete" |
| Staging sphere radius | Fallback when the region coordinates are incomplete: a sphere of this radius around the lectern | No | Default **8**, range 1–64 |
| Chests (multiple) | Tried in order when the inventory is full | No | Empty text does not clear; remove a row with the trailing `[remove]` |
| Curse drop yaw/pitch | Direction used to drop cursed books that no chest would take | No | Clearing it disables the direction (the live value is used at drop time) |

**Direction convention**: `yaw` −180 = north, −90 = east, 0 = south, 90 = west; `pitch` positive looks down (max ±90).
**Input behaviour**: coordinates accept relative `~` / `~n` syntax (relative to the player, same semantics as target selectors) — **the only exception is the "staging delta" row, which takes absolute integers only**; **every** text field commits when you click elsewhere or when the screen closes (an involuntary blur — a mouse-wheel scroll — only drops focus without committing, so a scroll never writes a half-typed value).

**Per-world/server scoping**: the coordinates and staging settings above are saved separately per world/server + dimension. The Settings tab automatically switches to the active world's values; a new world starts blank and must be configured. When upgrading from an older version, legacy global coordinates trigger a prompt on entering a world, where they can be assigned to the current world/server or discarded.


### Dispenser and minecart supply (the summon gate)

When a dispenser is configured, the mod **opens it before every summon** and checks that **at least one minecart** sits in its first nine slots. With no cart it does not summon; it re-checks every 60 seconds (refills are normally transient) and shows a notice. A position without a dispenser, or one that repeatedly refuses to open, **degrades this run to pressing the summon button directly** (cart check disabled); if the villager still does not arrive, it presses again about every 2 seconds until it does.

The mod **never crafts, dispenses or collects minecarts** — it only checks and presses buttons. The machinery behind the summon button (redstone / command blocks / the dispenser) delivers the villager, so you must keep **at least one minecart in the dispenser**. Common ways (pick one or combine):

- **Clone-command refill (what the rig used during development)**: keep a template dispenser full of carts and periodically clone it over the working dispenser. Cloning overwrites the working dispenser, so do not store anything there that you want to keep.
- **Hopper/dropper feed**: feed carts from an upstream chest into the dispenser; it is refilled after each summon consumes one.
- **Recycling loop**: unload the send-away cart at the end of its track with a hopper minecart or hopper and return it to the dispenser. If the cart can fall into the void or be destroyed, pair this with a clone/refill, or you will eventually run dry.
- **Manual/semi-automatic**: put a cart in before each run; only suitable for short unattended periods.

Requirements: the dispenser must be within the player's interaction range (about 4.5 blocks) and visible; the summon machinery must actually consume a cart (otherwise the check is meaningless); the send-away path should return the cart or a refill must replace it. With no cart the mod waits instead of failing, so an interrupted supply typically looks like **a run parked in the summon phase**.

**Reference wiring (from the author's 26.2 save)**: the working dispenser sits next to the summon button at `(17,-58,7)`; the template dispenser is at `(19,-59,8)` (holding one minecart). The command block at `(19,-60,8)` runs
`clone ~ ~1 ~ ~ ~1 ~ 17 -58 7 strict`, cloning the template onto the working dispenser; a second command block at `(20,-60,8)` summons a villager at `(19,-58,4)` unless one is present in the staging box:
`execute unless entity @e[x=17,y=-58,z=6,dx=1,dy=2,dz=-1,type=minecraft:villager] run summon minecraft:villager 19 -58 4`.
This is the **provide** method: after the summon button dispenses the working cart, the clone copies the template's cart back; the template itself is never consumed, so **no cart recycling is needed**. Point the dispenser coordinate at the **working** dispenser `(17,-58,7)`, not the template.


#### Reference configuration (from the 26.2 save)

**All coordinates written in the config file** (`positions` in `trade-master.json`):

| Config key | Position |
|---|---|
| lectern | `14, -60, 8` (air in the save; the mod re-places it) |
| summonButton | `17, -58, 8` |
| sendAwayButton | `15, -60, 8` |
| dispenser | `17, -58, 7` (added in the example config; the original file had no such key) |
| villagerRegionOrigin | `16, -58, 6` |
| villagerRegionDelta | `0, 2, 0` |
| chests | `14, -60, 11` |

No grindstone/naming positions are configured; the full file is [`examples/26.2-rig-save/trade-master.json`](https://github.com/najcjbd/TradeMaster/blob/multiversion/examples/26.2-rig-save/trade-master.json).

**Full configuration** (the example file):

- `configVersion: 1` (old layout, migrated on load); carries the obsolete `lockTarget: BOOK_TRADE` key (not read anymore)
- mechanism: `reroll=AXE`, `detection=PACKET`, `reserveCheaperTraders=false`, `minLockEmeralds=1`, `compatibleWithVisibleTraders=true`, `timeoutEnabled=false`, `timeoutTicks=1h`, `phaseTimeoutsEnabled=true`, `villagerCheckInterval=1s`, `lecternHealGrace=6s`, `professionHealCapEnabled=false`, `professionHealCap=3`, `autoDisableAfterLock=true`, `displayRolls=true`, `debugLog=true`
- naming: `enabled=false`, `forceNamePriceOne=true`, `customNames={}`
- antiCheat: `legitMode=true`, `slowMode=false`, `tpToVillager=true`, `preventAxeBreaking=false`, `stopOnPlayerMove=true`, `placeDelay=3`, `interactDelay=2` (no `tpToItem` key, so the default applies)
- hotkeys: `startStop=""`, `pickPosition=KP_3`
- enabled targets: bane of arthropods 5, binding curse 1, efficiency 5, feather falling 4, fire protection 4, impaling 5, piercing 4, power 5 (all others disabled, price cap 64)

**Minecart supply (what this save does)**: in the save world, the working dispenser `(17,-58,7)` sits next to the summon button; the template dispenser `(19,-59,8)` holds one minecart; the **repeating command block** at `(19,-60,8)` runs `clone ~ ~1 ~ ~ ~1 ~ 17 -58 7 strict`, continuously cloning the template onto the working dispenser; the repeating block at `(20,-60,8)` summons when the staging area has no villager. The working cart is dispensed and the clone puts the template's cart back; the template is never consumed, so **no cart recycling is needed**. Those are world-block coordinates, not config entries; the config only needs `dispenser` pointing at the working dispenser `[17,-58,7]`.

## Pipeline (12 phases)

| Phase | What it does |
|---|---|
| `IDLE` | Not running |
| `PRECHECK` | Global preconditions (coordinates / enabled targets / emeralds / books / lectern / axe); switches to storage when the inventory is full; enters waiting states as needed |
| `SUMMON` | Presses the summon button to bring a villager in |
| `AWAIT_VILLAGER` | Waits for the villager to arrive at the ray detection point; handles staging waits, baby freeze, nitwit/unusable dispatch |
| `ENSURE_LECTERN` | Verifies the lectern is present and re-places it from the offhand if missing (self-heal) |
| `WAIT_PROFESSION` | Waits for the villager to become a librarian (optional heal cap) |
| `CHECK_TRADE` | Interacts with the villager and arms the detection channel |
| `REROLL` | Miss: breaks the lectern to reroll the profession |
| `LOCK` | Buys the matched trade to lock it (including the unaffordable fallback) |
| `NAME` | Optional: anvil naming that records the price |
| `SEND_AWAY` | Presses the send-away button to dispatch the villager |
| `DEPOSIT` | Stores / recycles the enchanted books (chest mode or sand-wheel mode) |

## Reroll mechanisms

| Mechanism | How |
|---|---|
| **AXE** (default) | Repeatedly breaks the work block with the **derived tool** and re-places it from the offhand; `preventAxeBreaking` refuses to keep breaking on low durability |
| **TASK_CHAIN** | Break lectern → wait until the villager is unemployed → place lectern → wait for it to become a librarian (strictly waits for the profession state changes) |

Both mechanisms put the block's **derived tool** into the main hand before breaking; the `placeDelay` / `interactDelay` delays **only apply while `slowMode` is on** (otherwise a fixed cadence is used). With `slowMode` on, the outward contacts — **breaking the lectern, opening the anvil, applying the name tag** — are paced by `interactDelay` too, not just placement.

## Trade detection

| Mode | How it works |
|---|---|
| **PACKET** | Intercepts `ClientboundMerchantOffersPacket` and suppresses the merchant screen flash |
| **EVENT** | Container events (`initializeContents` + restock); delivers only once both packets arrived (mask == 3) |
| **BOTH** | Requires both channels and **cross-validates** the offer lists; a mismatch is treated as a miss and retried |

All three modes use a **3-second wall clock**; **containerId correlation** (and BOTH's cross-validation) applies only to the PACKET / BOTH channels — a pure **EVENT check has no packet channel**, so it has no defence against a merchant screen someone else opens during the armed window; only the LOCK-time fingerprint re-check covers that.

## Unusual offers (the Offers tab)

Datapack/modded servers often sell in shapes other than "emeralds + book". The fifth tab, **Offers**, describes them:

- **One row per enchantment**: `Cost A item` (default `minecraft:emerald`; its **amount** is always that enchantment's price from the enchantments tab), `Cost B item` (default `minecraft:book`) and `Cost B amount`.
- **Amount meaning**: `-1` = **no limit** (the default, matching the old behaviour of "any number of books"); `0` = **this slot is not required**; `1..64` = a cap. **Slot 1 (cost A) has no amount here**: it always equals that row’s price (an enchantment’s top price from the enchantments tab, a good’s own "price" field); a hand-edited number there is ignored and written back.
- **An empty item = that slot is not required** (same as an air item).
- **Air items (the header list)**: ids listed there (default `minecraft:air`) mean "this slot is free" on the OFFER side (some datapacks spell a free slot as air) and "not required" on the spec side, exactly like an empty field.
- **Matching rule = subset**: every item the offer charges must be listed for that row, and the total charged per item may not exceed what the row allows; a slot the row declares but the offer does not charge still matches (you pay less). So the **order of slots does not matter** — as long as nothing costs more, it buys.
  - Counter-examples: the offer charges an item the row never lists → **no match** (that item would be paid for nothing); an item exceeds its cap → **no match**.
- **Cost C and beyond**: the vanilla protocol carries only two cost slots, so slot 3+ is **config-file only** (`offers.specs.<enchantment>.costs`, append to the array; a save never drops or shifts a slot). If a mod or fork extends the trade object with more slots, they are read generically in declaration order and compared by the same subset rule.
- **Stock checks**: the materials precheck (and the one before each lock) covers these items and names the missing item and amount; a mid-run shortage goes through the emergency purchase first and stops only if that fails too.

### Goods (things you choose to reroll for)

The lower half of the Offers tab lets you **add goods**: the result does not have to be
an enchanted book — any item will do (useful when a datapack/modded server puts
something else into a librarian's trade).

- **One good = one stable key + one result item**: several NBT variants of the same
  result item are allowed (a new variant gets `trademaster:good_N`; legacy goods without
  an `id` keep using their result id as the key, preserving old aliases/deduction).
- Each row edits: the **amount** (the trade must yield at least this many), the **price
  cap** (slot 1's amount, the same notion as an enchantment's price: pay more and it is
  not bought, and it is the scale hunt/reservation compare on), the three cost fields
  (**cost A / cost B / B amount**; identical rules to the enchantment rows, including
  `-1 no limit / 0 not required` and the air-item list), plus **enable ▣** and
  **remove ✕** on the right.
- Five editable rows sit below each good (filters are optional):
  - **Result item**: change it in place; the stable key, trade shape and filters survive.
  - **Item name**: the result's custom name must equal this text exactly; blank = any.
  - **Enchantments**: `id` = presence (any level); `id:0` = **absent**; `id:N` = **exact N**; `id:N..` = **N or above**; `id:N..M` / `id:..M` / `id:0..M` = **inclusive N..M** (`..M`/`0..M` = present and ≤M; `0..` = present at any level); `!id...` excludes the same condition. A repeated id, an include/exclude conflict, or an unparseable range is invalid: the good is marked unusable and the Offers tab shows the original text for repair; changing the result item does not lose it, and it never degrades into matching everything. Extra enchantments are allowed.
  - **Raw NBT**: an SNBT compound matched as a **subset**. On 1.20.5+ the native form
    is the **component map** (e.g. `{"minecraft:enchantments":{"minecraft:sharpness":5}}`);
    on 1.20.4- it is the **item tag** (e.g.
    `{Enchantments:[{id:"minecraft:sharpness",lvl:5}]}`). For cross-version use, common
    fields (enchantments/damage/unbreakable) are also exposed in the other era's view;
    arbitrary mod-specific NBT remains native-only. Blank = no NBT filter; invalid
    text is shown in red and not saved.
  - **Exclude NBT**: the same subset match, but a hit makes the item **not** match.
    Prefer the structured name/enchantment fields for name cross-version.
  - If one offer matches several variants, the **most constrained** variant wins (more
    name/enchantment/NBT fields), so a generic variant cannot steal a specific one.
- Goods follow **exactly the same rules** as enchantments: hunt cheaper, disable after
  lock, naming and named-villager deduction (the villager is named with the **item's
  display name**; additional variants default to `Item (good_N)`, and the alias tab can
  give them any unique name).
- **Disposal**: a good is not an enchanted book, so the **grindstone cannot disenchant
  it**. A bought good is only ever stored in the bound chests; when every chest refuses
  it, the "custom good disposal" setting decides — **stop** (the default) or **drop it
  facing the configured drop direction**. While a good sits in the inventory AND (a chest
  is bound or the disposal setting is "drop"), the chest/drop path takes priority, even in
  grindstone mode; with no bound chest and disposal "stop" that path is skipped.
- Cost slots 3 and beyond are still config-file only (`offers.goods[].costs`); a save
  never shifts or drops them.

## Matching and budget

- Every **enabled** enchantment keeps a max-heap of acceptable prices (its "price slot").
- A single pass scans **every** offer — datapacks/mods can give one villager several enchanted-book trades, and one book can carry several enchantments.
- **Single-enchantment book**: price ≤ that enchantment's price slot.
- **One book with several enchantments, or several qualifying books on one villager**: the budget is the sum of the matched enchantments' price slots (capped at **64**), and only the **cheapest qualifying book** is bought — one purchase is enough to lock the villager, and the villager is what matters.
- **Keep looking for cheaper** (`reserveCheaperTraders`, same as the in-game label): leaves a "cheaper only" reservation slot behind after a match.
- **Hunt cheaper** (`huntCheaper`): after a lock, that enchantment only accepts strictly cheaper copies; on a multi-book villager **each qualifying book records its own price**. The configured `maxPrice` **caps** the hunt (lowering it mid-run applies at once, raising it never loosens the hunt) and the mark only ever moves down.
- **Mutual exclusion**: `huntCheaper` and `autoDisableAfterLock` are mutually exclusive — when both would be on, **auto-disable wins**; while running you may only **turn hunt off**, never on.
- **Emerald floor**: `emeraldFloor` = the largest `maxPrice` among enabled targets (at least `minLockEmeralds`); raised to `maxHuntBudget` when hunt is on; forced to ≥ **64** when "Multi-enchantment book safeguard" is on.

## Locking

- **Materials are re-checked** right before buying (emeralds and books); before buying, a **fingerprint** (slot, price, and the **book's full enchantment set**) must match the detection exactly — otherwise it is a drift and the run does a free reroll instead of buying the wrong book.
- **Retry cap**: `lockMaxRetries` (−1 = unlimited), for CLEAN pre-click failures only (e.g. the merchant menu vanished before the click); a click that was already sent is never re-sent — an unknown outcome is dispatched instead.
- **When the matched book is unaffordable**:
  - an affordable qualifying book exists → buy the cheapest one;
  - no qualifying book is affordable, but some other book is → **emergency-buy the cheapest affordable book** just to lock the villager (yellow chat note: "this is not one of your targets");
  - nothing at all is affordable → stop with an out-of-materials message; if a combo book caused it, an extra hint suggests enabling the 64 floor.
- **The server's receipt decides**: after the purchase click the run waits until the **server has put the book into the inventory** (up to 3 extra seconds). If no receipt ever arrives the outcome is **unknown** (the trade may or may not have happened): the purchase is then **not retried** (that would buy a second copy) — the villager is sent away and the run continues, with a chat message; the target stays on the list. If the run is force-stopped (death, dimension change) during that unconfirmed window, the **next run (same world and dimension) skips those targets once** to avoid a duplicate purchase; start again to retry. The skip is persisted under `pendingUnproven` in the config, so it survives a client restart and is cleared by a successful start.
- **After a successful lock**: **all** matched targets of that villager count as obtained → (optional) auto-disable them in the config, (optional) record each price into its price slot, (optional) naming.

## Naming

- Needs an **anvil + name tag** (optional feature, off by default).
- Name format: `enchantment roman-numeral price` (e.g. `Sharpness V 12`); several enchantments on one book are joined with `+`; several books on one villager are listed in trade-slot order.
- Custom enchantment names are supported; **digits in names become superscripts** (⁰¹²³⁴⁵⁶⁷⁸⁹) and `+` becomes `*` (so it cannot collide with the separator).
- Names longer than the anvil's **50-character** limit → **naming is skipped** (the lock is unaffected).
- Missing name tag / no XP / rename failure → degrades to a plain **send-away**, never a failed lock.
- **Named-villager deduction**: on start/refresh the mod scans named librarians and deducts the enchantments they already provide.

## Storage

### Chest mode
- **Only enchanted books are deposited** (cursed books are enchanted books and are stored too; once a chest has taken what it can, the **ungrindable** ones and self-chosen goods follow the "ungrindable disposal" setting, see Storage); nothing else is ever moved;
- multiple chests are tried **in order**; when every chest is full the run stops;
- the offhand swap has a **configurable retry** (`offhandSwapRetries`, −1 = forever); when retries are exhausted it stops through the normal flow.

### Sand-wheel (grindstone) mode
- Entry conditions (**four elements**): ① `grindstoneEnabled` ② grindstone coordinates ③ drop yaw ④ drop pitch;
- Each book is pushed into the grindstone to be **disenchanted** back into a plain book (every step waits for the server's slot sync so lag cannot make it destroy the wrong item);
- **Cursed books** (vanilla curse tag, or a curse id you configured) can never be disenchanted → they **go to a chest first**, and when every chest refuses them they are **dropped** while facing the configured direction;
- Opening the grindstone has a configurable retry (`grindstoneOpenRetries`);
- **Changing the enable flag or the grindstone position while running stops the run** through the normal flow (with a message); **the drop direction may be edited at any time** and is used immediately.

## Arrival check and staging area

- **Arrival check**: a **single ray** — player → lectern → one more block along that ray; the villager must stand on that point (within ~1.5 blocks).
- **Staging area** (what the minecart can reach):
  - region coordinates **complete** → the box formed by "origin + extent";
  - region coordinates **incomplete** → a **sphere of radius `villagerSphereRadius` around the lectern** (default 8).
- **Start confirmation**: with incomplete region coordinates the start is **refused** and you are asked to type **`/trademaster goon`** to confirm the sphere fallback; **at any other time that command does nothing** (it only prints a notice). After confirming, the run starts automatically.
- **While running**: completing the region coordinates **switches back automatically** on the next scan; making them incomplete again **stops the run normally** with a message.

## Special villagers

| Case | Handling |
|---|---|
| Baby villager | Present at the **arrival point** or in the **staging area** → **freeze and wait** (no summoning, no dispatch, no picking) until no babies remain |
| Nitwit | In the staging area it does not block summoning; detected at the **arrival point** → dispatched immediately |
| Unemployed | Can take the librarian profession → normal flow |
| Any other profession | Will **never** switch at this lectern → dispatched |
| Already-named villager | Participates in the named-villager deduction |

## Villagers (work block and profession)

The **Villagers** tab turns the whole rig from "lectern + librarian" into any **work block + profession** pair:

- **Work block**: the block the mod breaks / re-places / restocks from the **player's own inventory** (default `minecraft:lectern`). Its position stays on the Settings tab.
- **Profession**: the profession the villager should take (default `minecraft:librarian`). **If it sells enchanted books** → use the Enchantments tab and the offer shapes; **if it sells other items** → list those items in the Offers tab's **goods** table (a good's result may be any item), and do NOT enable enchantment targets (they only match enchanted-book results, so they would never match and the run would spin).
- **The breaking tool is derived**: the block's best tool among the player's items (slots 0-35 plus the offhand, highest destroy speed, and only one that would actually **drop** the block — a pickaxe-only block is never broken with an axe). If nothing beats the bare hand the legacy behaviour is kept (an axe is required); if the block only drops for a tool the player does NOT carry, the start is refused instead of destroying the block for nothing. Ties are broken by: **higher remaining durability → Unbreaking present → higher Unbreaking level → random**, and the pick is then **locked** (no tool flip-flopping).
- **Non-tradeable professions**: list the profession ids that can never sell a trade (the built-in nitwit always counts). **A villager with one is handled like a nitwit** (dispatched as a blocker), and the **selected target profession may not be in this list**, nor be a built-in non-tradeable one.
- **Dispenser minecart check**: with the Settings tab's "Dispenser position" set, the mod opens the dispenser **before each summon** to look for a minecart. Unset → the check is skipped with one warning per run; out of reach → treated as unset (warned); a position that holds **no dispenser** or **3 consecutive failed opens** → this run degrades to pressing the summon button directly (cart check disabled); **no cart → re-checked every minute** (the rig refills it, so that is a normal wait). Note: if the refill command **clones the working dispenser every tick**, the continuous block-entity replacement can make the open request fail; that takes the same fallback. Make the refill conditional/pulsed if you want the check to run.
- Start-time validation (yellow, does **not** block the start): the work block is not a job site for any profession, or not for THE configured profession, or the profession id is unknown, or the target profession is non-tradeable (it then degrades to the librarian), or the target is the unemployed profession (it never sells a trade), or a non-librarian profession is set with enchantment targets enabled (they only match enchanted-book results).

## Anti-stall and self-healing

- **Lectern self-heal**: after the lectern is lost/broken it is re-placed from the offhand within a grace period (`lecternHealGrace`, default 6 s).
- **Ghost blocks**: when the client thinks the placement succeeded but the server never got it, the lectern is verified every tick and re-placed when missing.
- **Material precheck timing**: at start, on every `PRECHECK`, before dispatching a villager, **before every reroll**, and after lock retries are exhausted.
- **Full inventory**: storage is attempted first; an ORDINARY enchanted book is never dropped, so with no chest (or all full) the run stops. Exception: **cursed books** (which cannot be ground) and the **goods this run produced** follow the "disposal of what cannot be ground" setting — with it set to *stop* the behaviour is as above, with it set to *drop* they are dropped facing the configured drop direction once every chest refuses them.
- **Idle wait**: with no villager in the staging area the run simply waits; that is **not** a stop, and it resumes as soon as someone shows up.
- **Timeouts**: `timeoutEnabled` (default **off**) is the global watchdog; `phaseTimeoutsEnabled` (default **on**) bounds a single phase; the wait-for-villager phase is exempt. Turning it OFF disables **every** phase limit (deliberately: off means off, even if something can then hang).
- **Stops the run on its own**: player moved (`stopOnPlayerMove`, the mod's own teleports are exempt), player died, **dimension change** (portal / server teleport; compared by dimension, so a same-dimension reconnect is fine), out of materials (emeralds / books / work block / name tags / derived tool or axe), a mid-run edit of the **work block / target profession / non-tradeable list**, an invalid mid-run config edit, or a **blocked container check** (an unreturnable carried stack, or a container the player opened).

## Anti-cheat / legit mode

| Setting | Default | Notes |
|---|---|---|
| `legitMode` | on | Human-like interaction: smooth rotation, no wasted swings |
| `slowMode` | off | Slower pacing (turning it on enables `legitMode`) |
| `preventAxeBreaking` | on | Refuses to keep breaking when the axe durability is too low |
| `stopOnPlayerMove` | on | Stops when the player moves (the mod's own teleports are exempt for a short window) |
| `placeDelay` / `interactDelay` | 3 / 2 | Delay between placement and interaction (ticks) — **only while `slowMode` is on** |
| `tpToVillager` | off | Teleports to the villager before interacting (**can be detected by anti-cheat**) |
| `tpToItem` | off | Teleports to the lectern drops after breaking; safe teleport prefers a landing spot and path clear of entities first, falling back to the normal route only when none exists and restoring any touched entity afterwards (**same risk**) |
| `safeTp` | on | Safe teleport: client and server step together (<=0.2 blocks/tick, straight path with detours when blocked) to avoid single-packet `moved wrongly`. On singleplayer/integrated servers the path checks block collisions only and touched entities are restored on landing; on remote servers the client cannot change authoritative server entities, so every safe teleport prefers entity-clear landing spots and paths, falls back to the normal route only when no clear route exists, and then pushes any touched villager/minecart back with small closed-loop player steps after landing (bounded, stops on timeout). Off uses the old fast raw teleport |
| `autoEat` | on | While running, eats the highest-saturation food in the inventory between actions (higher saturation first, then higher nutrition), then restores the original hotbar slot and items before continuing; never triggers during teleport, locking, naming or dispatch |
| `autoEatThreshold` | 14 | Auto-eat triggers when hunger is <= this level (1–19) |

## Settings reference

Grouped by topic (the grouping does not map one-to-one onto the in-game screen):

| Group | Setting | Default | Notes |
|---|---|---|---|
| Mechanism | Reroll mechanism / detection mode | AXE / PACKET | AXE, TASK_CHAIN / PACKET, EVENT, BOTH |
| Mechanism | Keep looking for cheaper | off | Leaves a "cheaper only" reservation slot |
| Mechanism | Min lock emeralds | 1 | 1–64 |
| Mechanism | Multi-enchantment book safeguard | off | Forces the floor to ≥ 64 (for datapacks that change the librarian profession) |
| Mechanism | Trade-preview compatibility | on | With a preview mod/plugin installed, matching/locking ignore offers that only preview still-locked future trades (menu wrappers, `maxUses=0` previews, and Trade Peek level gates) |
| Mechanism | Global timeout / duration | off / 1h | Accepts `1h`, `30min`, `1m`, `90s`; a bare number means ticks |
| Mechanism | Phase timeouts | on | Per-phase watchdog |
| Mechanism | Villager check interval | 1s | 1–72000 ticks |
| Mechanism | Lectern heal grace | 6s | 20–1200 ticks |
| Mechanism | Profession heal cap / count | off / 3 | 1–20 |
| Mechanism | Auto-disable after lock | off | Mutually exclusive with "hunt cheaper" (it wins) |
| Mechanism | Hunt cheaper | off | Can only be turned off while running |
| Mechanism | Lock retry cap | −1 | −1 = forever, ≤ 999 |
| Mechanism | Offhand swap retries | 3 | −1 = forever, ≤ 999 |
| Mechanism | Disposal of what cannot be ground | stop | Cursed books and custom goods when every chest refuses them: stop / drop (see Storage) |
| Mechanism | Post-dispatch break retry limit | 2 | How often the lectern break is retried after a villager was dispatched before the run stops with an error; −1 = forever, ≤ 999 |
| Mechanism | Sand-wheel (grindstone) mode | on | Only used when all four elements are set (see "Storage") |
| Mechanism | Grindstone open retries | 1 | −1 = forever, ≤ 999 |
| Mechanism | Custom curse enchantment ids | empty | Comma-separated; vanilla `minecraft:` ids are rejected (vanilla curses are tag-detected) |
| Display | Show roll count | on | HUD shows the current phase and the roll count |
| Display | Debug log | off | Written to the log file |
| Naming | Enable naming / force price 1 | off / off | — |
| Anti-cheat | see the table above | — | — |
| Positions | see "The rig and coordinates" | — | — |
| Chests | dynamic list | empty | add/remove rows |
| Hotkeys | start/stop, pick coordinate | — | edit in **vanilla Options → Controls → Key Binds** (the in-mod Keybinds tab is read-only) |

## Commands and hotkeys

| Input | Effect |
|---|---|
| `/trademaster` (alias `/tm`) | bare command = toggle start/stop |
| `/trademaster start` / `stop` / `status` | start / stop / show status |
| `/trademaster goon` | **only** valid after a start was refused for incomplete staging-region coordinates: confirms the lectern-sphere fallback and starts; does nothing otherwise |
| Hotkey `V` | Opens the main menu (six tabs: enchantments / settings / keybinds / **aliases** / **offers** / **villagers**) |
| Hotkeys `R` / `P` (Fabric key mappings) | start-stop / capture the looked-at block for the pending coordinate slot; rebindable in vanilla Controls |

> The **1.18.2 node registers hotkeys only**; the `/trademaster` command exists from 1.19.2 on.

## Config entry points

Two entry points: the in-game hotkey `V` **always** opens the built-in six-tab screen (touch-screen friendly); the **Mod Menu config button** opens the maLiLib config screen when a satisfying maLiLib is installed, otherwise the same built-in six-tab screen. Tabs: **enchantments / settings / keybinds / aliases / offers / villagers**. It shares the **same** `config/trade-master.json` with the other branches.

> The maLiLib screen mirrors the scalar settings (mechanism / positions / anti-cheat, including the dispenser position); the chest list, enchantment targets, goods, aliases, keybinds and villager settings (work block/profession/non-tradeable list) remain in the six-tab screen opened with `V`.

> **Minimum maLiLib** (older automatically falls back to the built-in screen): 1.18.2 `0.12.3-alpha.1` / 1.19.2 `0.13.0` / 1.20.1 `0.16.3` / 1.21.1 `0.21.10` / 1.21.4 `0.23.5` / 1.21.5 `0.24.3` / 1.21.8 `0.25.7` / 26.1 `0.28.13` / 26.2 `0.29.3` / 26.3 `0.30.3`. The same floor is written into each jar's `recommends`.

> The **Aliases** tab lets you give any enchantment a custom display name (the name used when anvil-naming a villager). Blank = default name; the name **must not duplicate another ENABLED enchantment's alias or name** (a duplicate turns the row red and is not saved; the check covers enabled targets only, matching the deduction index). It only changes the display name, never any trade condition.

> **Manual owner for a shared name**: if two demands (typically two variants of one result item) really must share a name, give both the **same alias text** in `naming.customNames` by hand (the GUI refuses duplicate aliases). The deduction index cannot tell which demand to decrement, so it drops the name and prints the candidate ids at start. To pick an owner, add that alias text to `naming.aliasChoices`:
> ```json
> "customNames": {"trademaster:good_a": "Diamond Sword", "trademaster:good_b": "Diamond Sword"},
> "aliasChoices": {"Diamond Sword": "trademaster:good_b"}
> ```
> The key must be a candidate name (the shared alias/display name, or a registry path unique to one demand); a `result` path shared by variants is not a candidate key. Multiple keys that normalize to the same name with different owners are ambiguous (the first is never silently chosen). The choice is persisted; hand edits take effect after a **restart/reload** (a mid-run save would overwrite them with the in-memory values).

On first launch, when this mod's config does not exist yet, the **enchantment table** and **four of the anti-cheat flags** (`preventAxeBreaking`, `tpToVillager`, `legitMode`, `slowMode`) are migrated from the original **LibrarianTradeFinder** `librarian-trade-finder.json`; the remaining flags (`tpToItem`, `stopOnPlayerMove`, `placeDelay`, `interactDelay`) are not migrated and keep this mod's defaults.

## Compatibility and risks

- **Do not** run this alongside LibrarianTradeFinder: both intercept the same merchant packets and will fight each other.
- **Trade-preview mods/plugins** (optional): these only DISPLAY a villager's still-locked future trades; they never make them purchasable. Matching and locking always use the server-confirmed trader list and skip preview-only offers, so the reroll loop never treats a preview as a target:
  - client menu wrappers (VisibleTraders, and NeoForge ports such as Future Villager Trades Visible) are bypassed by reading the trader's real offer list;
  - pure server-side previews that emit future offers with `maxUses=0` (Villager Trade Preview datapack/Fabric) are out of stock and never matched;
  - level-gated previews with normal `maxUses` (Trade Peek) are filtered with its synced per-offer unlock levels; if one still slips through, LOCK detects it and rerolls instead of buying. The `compatibleWithVisibleTraders` switch only controls the menu-wrapper read.
- clientcommands: only a "is it loaded" probe and a coexistence log line; **its API is not used**.
- `tpToVillager` / `tpToItem` default to **off**; when enabled they use the `safeTp` small-step movement (server-friendly). Only turning `safeTp` off uses the raw single-packet teleport, which can be detected on anti-cheat enabled servers.
- On singleplayer/integrated servers, `safeTp` path validation checks block collisions only; pushable entities such as villagers and minecarts that get touched are restored to their pre-teleport positions on arrival or abort. On remote servers entity positions are server-authoritative and cannot be restored directly by the client, so every safe teleport (villager TP, return to the rig, and `tpToItem`) first prefers entity-clear landing spots and paths; if no clear route exists and an entity must be touched, the mod then computes and performs a conservative closed-loop push-back after landing (walking around to the opposite side and using small player-collision steps to push the entity back to its snapshot position, verifying stability before returning to the destination; stops on timeout).
- This is a **client** mod designed for your own rig / single-player setup.

## Building

```bash
# requires JDK 25
./gradlew :1.21.4-fabric:build     # default node (or :1.18.2-fabric … :26.3-fabric)
# output: versions/<version>-fabric/build/libs/trade-master-1.0.0.jar
```

All Fabric nodes: `./gradlew :1.18.2-fabric:build :1.19.2-fabric:build :1.20.1-fabric:build :1.21.1-fabric:build :1.21.4-fabric:build :1.21.5-fabric:build :1.21.8-fabric:build :26.1-fabric:build :26.2-fabric:build :26.3-fabric:build`.

## License and credits

This project is released under the **GNU General Public License v3.0** (full text in [`LICENSE`](LICENSE)).

### Credits and sources

Parts of the implementation are inspired by / derived from these open-source projects (both under compatible licenses; the original attribution is kept for derived parts):

- **[LibrarianTradeFinder](https://github.com/Greenman999/librariantradefinder)** — GPL-3.0, © Greenman999
  Inspired/derived: axe-break and offhand-place reroll, packet interception, offhand lectern restock (`LecternRestock`), smooth rotation (`SmoothRotation`), legit-mode delays.
- **LPCTools tradeReroller** — LGPL-3.0, © Fymasa
  Inspired/derived: dual-event trade detection, task-chain reroll (`TaskChainRerollStrategy`), the trade lock sequence, price matching (`TradeMatcher`), named-villager deduction, anvil naming (`NamingExecutor`). The full LGPL-3.0 text is in [`LICENSE-LGPL-3.0.txt`](LICENSE-LGPL-3.0.txt).

The derived parts have been rewritten/split up to fit this project's structure.

### Dependencies

| Project | License | Relationship |
|---|---|---|
| Fabric API | Apache-2.0 | Required |
| clientcommands | LGPL-3.0-or-later | Optional (coexistence probe only) |

Mod Menu is optional: without it use `V`. With Mod Menu: if a satisfying maLiLib is also installed, its config button opens the maLiLib config screen; otherwise it opens the built-in six-tab screen. The `V` hotkey is unaffected and always opens the built-in screen.

Those licenses apply to those projects; this mod does not bundle their jars.

---

**Author**: mknbt ｜ **Version**: 1.0 ｜ **License**: GPL-3.0
