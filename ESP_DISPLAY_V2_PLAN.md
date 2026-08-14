# ESPDisplay V2 plan

## Objective

Replace the duplicated, permanently allocated LVGL page tree with a small set of reusable views driven by shared room and entity metadata. Preserve the current ESPDisplay firmware as the rollback image while developing `esp-display2.yaml` independently.

Keep ESPAway as a first-class consumer. V2 must not optimise the firmware by moving its semantics into opaque lambdas that ESPAway cannot reproduce.

ESPDisplay and ESP-Dash should use the same data model and behaviour. Their visual difference is a density profile:

- `comfortable`: the current square ESPDisplay presentation
- `compact`: the ESP-Dash presentation, currently compressed into a 480x320 area on the same 480x480 panel

## Implemented prototype

The live prototype exists as `app/src/main/assets/esp-display2.yaml` and currently provides:

- a versioned semantic registry with comfortable and compact profiles
- Swedish locale overlays for sections, rooms, controls, light actions and cover actions
- all fifteen rooms on one at-a-glance overview with temperature, humidity, aggregate light state, presence and media indicators
- explicit red fault indication for unavailable or unknown lights
- one reusable firmware room page with six bounded control slots and reset scroll state
- mutually exclusive short-click actions and long-press light editing
- one reusable light-control page with brightness, colour temperature, hue and saturation supplied by the Home Assistant selection translation
- capability-based hiding of hue and saturation, guarded sliders, and Max, Night, Cold and Off quick actions
- Markis open, stop and close actions through the generic cover type
- staged startup hydration, connection progress/failure indication, safe mode and heap telemetry
- HTTP screenshot capture plus non-mutating navigation endpoints for overview, rooms and a known light editor
- a compact live-status menu plus reusable paged Lampor, Klimat, Säkerhet and Energi category views
- an isolated build directory and an exact LVGL component pin containing the theme fix

ESPAway detects schema version 2 and renders the same registry directly. Its legacy YAML/LVGL parser remains the fallback for existing schema version 1 layouts. Unit tests cover profiles, translated names, cover actions, malformed controls, duplicate rooms and legacy fallback.

The prototype is running on ESPDisplay and has passed overview, all-room navigation, Markis layout, grouped-light long-press and light-editor visual checks. It is not yet the production source: category views, full V1 special-purpose parity, compact ESP-Dash rendering and longer soak testing remain.

## Current baseline

The current configurations are close copies:

| | ESPDisplay | ESP-Dash |
|---|---:|---:|
| YAML size | 281455 bytes | 280520 bytes |
| YAML lines | 4000 | 3906 |
| LVGL `obj` declarations | about 288 | about 292 |
| LVGL label references/declarations | about 629 | about 643 |
| Detail pages | 16 | 16 |
| Display driver size | 480x480 | 480x480 |

The counts include inline declarations and some update references, so they are comparison figures rather than exact live-object totals. They nevertheless show that Dash is another nearly complete UI tree, not a lightweight rendering profile.

All declarative LVGL pages are constructed during startup. Invisible pages therefore retain their objects. The ESP-IDF configuration also prefers internal RAM for allocations up to 1024 bytes, which includes many LVGL allocations. V2 must reduce the live object tree before relying on heap-policy tuning.

## Upstream findings: ESPHome 2026.5-2026.7

V2 should target the currently installed ESPHome 2026.7.4 rather than reproduce patterns that were necessary in older releases.

Relevant additions since the older display images include:

- Flexible LVGL grid declarations can derive rows or columns from the widget count. This simplifies profile generation but does not reduce the number of live child widgets by itself.
- Touch-event lambdas receive the touch point. This gives a supported alternative for a small number of gesture or hit-zone interactions, although ordinary controls should remain accessible widgets.
- `on_update` distinguishes programmatic updates from user changes for supported LVGL-backed entities. Use it where it removes callback workarounds.
- Display metadata now supplies rotation, byte order, draw rounding and hardware-rotation capabilities to LVGL validation. V2 should first rely on detected metadata and only retain manual overrides proven necessary on these panels.
- `paused: true` can start LVGL without rendering until `lvgl.resume:`. V2 should use this during API hydration to avoid drawing placeholder state. It does not avoid constructing the widget tree and is therefore not a substitute for object reduction.
- Direct `mapping` syntax can drive label text and image sources. This is useful for state-to-icon/text selection, but it is not a general room registry or dynamic action dispatcher.
- Native LVGL animations and dynamic rotation are available. Neither belongs in the first memory-focused prototype; animations can be added after the steady-state margin is established.
- `refresh_interval` is configurable. Keep the default initially and tune only if measurements show refresh work interfering with API or touch processing.
- The image component is now platform-based. The legacy image syntax remains supported through 2027.1.0, but new V2 declarations should use the current platform form where practical.

ESPHome 2026.6 made large LVGL configurations validate substantially faster through lazy and memoized Python schemas. This improves iteration time, not firmware RAM usage; a successfully validated large layout can still exhaust the device during startup.

### LVGL theme fix contributed from this project

Jonas's `catellie` pull request [lvgl/lvgl#10051](https://github.com/lvgl/lvgl/pull/10051) fixed infinite recursion in `resolution_change_event_cb` by reordering default-theme reinitialisation and added a regression test. It was merged on 2026-05-25 as commit `d8ed8bc9e9f05e1182fe137cdb67d7f2de037bd9`.

ESPHome 2026.7.4 still pins LVGL 9.5.0. The released 9.5.0 source predates that merge. Native ESP-IDF builds ignore the old `platformio_options.extra_scripts` patch hook, so V2 overrides ESPHome's managed `lvgl/lvgl` component with the exact fixed upstream commit. The fix concerns theme reinitialisation during resolution changes; it does not fix widget-tree exhaustion.

Patch lifecycle:

1. Leave stable unchanged until it is deliberately migrated; its old PlatformIO hook is ineffective under native ESP-IDF and should not be mistaken for active protection.
2. Pin V2's managed LVGL component to commit `04d8f1dc6dac44d2977b3d77e89573db915be41c` while ESPHome uses unpatched LVGL 9.5.0. This is the first later revision that also contains LVGL's include-order compatibility fix; the exact theme-fix merge commit alone does not compile with ESPHome's enabled v8 API map.
3. On a future LVGL bump, verify that the bundled source contains merge commit `d8ed8bc9` or equivalent reordered logic.
4. Cold-boot both ESPDisplay and ESP-Dash without the component override only after that verification.
5. Remove the override after both devices pass rotation/theme and repeated-boot tests.

## Safety and build isolation

1. Keep `app/src/main/assets/esp-display.yaml` as the known-good source.
2. Create `app/src/main/assets/esp-display2.yaml` for V2.
3. Give V2 a distinct `build_path` while retaining the physical node's existing name, API encryption, OTA credentials and network identity.
4. Extend `esp-flash-locale.sh` to select both variant and locale without changing its existing invocation behaviour.
5. Compile and validate V2 without uploading it until the first vertical slice is complete.
6. Before every experimental OTA, retain the last successful binary and YAML.
7. Treat automatic OTA rollback as a failed acceptance test; never repeatedly upload a build that reset before boot validation.

Suggested generated names:

```text
Downloads/esp-display.yaml       stable, translated firmware
Downloads/esp-display2.yaml      V2, translated firmware
Downloads/esp-dash2.yaml         V2 with compact density
```

## Architecture

### 1. Shared registry

Define each room once. A room record should contain stable keys rather than translated display text:

```text
Room
  key
  floor/section
  name translation key
  icon
  temperature entity
  humidity entity
  presence entity
  door/window entities
  controls[]
  scenes[]
  media[]
```

Each control should use a small tagged model:

```text
Control
  type: light | switch | cover | scene | media
  name translation key
  icon
  entity
  optional alternate action
```

The Markis is a `cover` control with open, stop and close capabilities. Entity-specific behaviour belongs in the adapter, not in an Altan-specific widget tree.

The Hasper locale section remains the source of translated UI strings. The generator resolves room and control labels for the selected locale. Swedish text must not be embedded in LVGL callbacks.

The existing comment marker should remain `# hasper:` for backward compatibility even though the application is now named ESPAway. Add an explicit schema version before extending it:

```text
# hasper:
#   schema_version: 2
#   profiles: ...
#   rooms: ...
#   categories: ...
#   locale: ...
```

The semantic registry in this block should be the common contract:

- The V2 generator turns it into bounded ESPHome widgets and dispatch tables.
- ESPAway renders the registry directly using its native dynamic LVGL builder.
- The old ESPAway static-page parser remains as a compatibility path for schema version 1 and unrelated imported ESPHome layouts.

This is preferable to teaching ESPAway to reverse-engineer selected-room lambdas and generated slot callbacks. ESPAway already supports layout teardown/reload, state hydration, dynamic widget maps, locale overrides and gesture/slider arbitration; V2 should reuse those concepts and add the semantic room/category renderer.

### 2. Fixed view set

V2 should preallocate a bounded collection of views:

```text
home / room browser
shared room detail
shared category list
shared light control
now playing
optional special-purpose view
```

Avoid creating and deleting widgets during ordinary navigation. A fixed widget pool gives predictable memory usage and avoids heap fragmentation.

### 3. Room browser

Use one standard room-tile contract:

- room icon and translated name
- primary reading, normally temperature
- optional humidity
- consistent presence, open-door and active-media indications
- tap opens the shared room-detail page

Capabilities that do not exist are hidden without changing the meaning or position of the remaining indicators.

Two implementation candidates should be prototyped:

1. Fixed pool of reusable rich tiles. Best visual fidelity; still substantially smaller when a floor or section is shown at a time.
2. LVGL button matrix plus a compact status line. Lowest object count; less flexible per-cell styling.

Start with reusable rich tiles because the present room cards communicate several live states. Measure them before considering custom drawing or a matrix.

The browser should switch sections by repopulating the same tile pool. The target pool is ten room tiles, enough for the largest current section with pagination available if the registry grows.

For ESPDisplay's 480×480 home overview, preserving V1's at-a-glance dashboard takes precedence over larger tiles or pagination. The overview must show every configured room simultaneously, grouped by section, with temperature and humidity where available, aggregate room-light state, and the existing media/presence indicators. Reusable detail pages replace duplicated detail trees; they must not reduce overview information density. ESP-Dash may use the compact profile and pagination when its shorter panel cannot fit the complete grid legibly.

### 4. Shared room-detail page

Allocate one detail page with a fixed maximum capacity:

- title, climate and status header
- six primary control cards
- three secondary action rows
- three media/status rows
- back navigation

Opening a room performs these steps:

1. Set `selected_room`.
2. Populate labels, icons and current state from the registry.
3. Bind each visible slot to a control index.
4. Hide unused slots.
5. Show the already-allocated page.

Callbacks should dispatch through `selected_room` and slot index. The existing `selected_light_id` flow is the precedent for dynamic dispatch.

Altan is the first test room because it exercises lights, a door state and the new Markis cover. One ordinary room should follow immediately to prove that the design is generic rather than Altan-specific.

### 5. Shared category-list page

Lampor, Klimat, Media, Säkerhet and Energi should share the page frame and a fixed row pool while keeping domain-specific behaviour.

Shared row shell:

- icon
- primary label
- secondary state/value
- trailing status or action
- tap and optional long-press dispatch

Adapters:

| Domain | Tap | Long press / secondary action |
|---|---|---|
| Light | Toggle | Shared light control |
| Climate | Open detail or cycle safe mode | Target/mode control |
| Media | Play/pause | Next, stop or detail according to capability |
| Security | Open relevant room | Optional acknowledgement/detail |
| Energy | Open detail | None initially |

Use pagination or repopulation rather than one persistent row per entity. Ten visible rows is the initial target.

### 6. Density profiles

Behaviour and data remain common. Profiles specify only presentation constants:

```text
screen content height
outer margin
header height
tile width and height
grid columns and gaps
row height
font roles
icon sizes
secondary-text visibility
```

`comfortable` should retain ESPDisplay's current readability. `compact` should reproduce ESP-Dash's information density without copying its pages. If a compact layout cannot show secondary text legibly, it may omit it according to an explicit priority order; it must not change the action bound to the tile.

### 7. State updates

Replace broad five-second redraws incrementally:

- Entity callbacks update cached model state.
- Home summaries update only when one of their inputs changes.
- Only the visible view is repainted.
- The one-second interval remains for the clock if needed.
- The five-second interval remains for inactivity checks, not bulk UI hydration.
- A full hydration function runs after API reconnection and when selecting a room/category.

Keep the first prototype simple: object reduction is the primary milestone. Event-driven conversion can follow once navigation and dispatch are proven.

## Memory instrumentation

Add temporary diagnostics at these startup milestones:

1. Before LVGL initialisation
2. After shared views are constructed
3. After API connection and initial hydration
4. After opening room detail
5. After opening light control
6. After loading 400x400 artwork

Record:

- free internal heap
- largest free internal block
- minimum free internal heap
- free PSRAM
- LVGL allocation failures, if exposed
- startup duration

Do not tune `CONFIG_SPIRAM_MALLOC_ALWAYSINTERNAL` until V2 has a stable baseline. Then test lower thresholds one at a time and retain enough internal memory for display DMA, Wi-Fi, TLS/API and OTA.

## Migration phases

### Phase 0: Baseline and scaffolding

- Preserve stable YAML/binary.
- Add V2 build identity and variant-aware locale generation.
- Add memory logging to V2 only.
- Record stable firmware startup and idle measurements for comparison.
- Record the exact ESPHome and bundled LVGL versions in build provenance.
- Verify the local LVGL theme patch is applied to the 9.5.0 source.
- Add `schema_version: 2` and parse the registry in ESPAway without changing its current renderer yet.

Exit criterion: stable and V2 builds can be produced independently and cannot overwrite one another's build directory.

### Phase 1: Vertical slice

- Implement shared room registry for Altan and one ordinary room.
- Implement reusable room browser slots for those rooms.
- Implement shared room detail.
- Add lights and Markis using existing slot objects.
- Keep all other navigation pointing to existing pages or clearly unavailable in the prototype.
- Start LVGL paused, hydrate initial state after API connection, then resume once.
- Render the same two-room registry in ESPAway as a compatibility test.

Exit criteria:

- Three consecutive cold boots without rollback or reset.
- Ten minutes of navigation without touch anomalies.
- Markis open/stop/close dispatches correctly when tested deliberately.
- Long-press light control still works.
- Internal heap margin is materially better than the stable firmware.
- ESPAway and ESPDisplay bind the same registry entries to the same Home Assistant actions.

### Phase 2: All rooms

- Move every room into the registry.
- Remove old room-detail pages as each room migrates.
- Harmonise top-level tile state priorities.
- Verify all translated labels in Swedish and the English default.

Exit criterion: no room-specific detail page remains, except a documented special-purpose page whose interaction cannot fit the shared model.

### Phase 3: Category lists

- Migrate Lampor first.
- Migrate Media and Klimat.
- Migrate Säkerhet and Energi where the shared row model is beneficial.
- Remove their legacy persistent lists after parity checks.

Exit criterion: list memory is bounded by visible row capacity rather than entity count.

### Phase 4: ESP-Dash profile

- Import the current Dash YAML into source control as reference only.
- Apply the compact density profile to the V2 model.
- Compare compact rendering against the current 480x320 home layout.
- Compile and test on Dash only after ESPDisplay V2 is stable.

Exit criterion: ESPDisplay and ESP-Dash differ in hardware configuration and density constants, not duplicated room/entity definitions or behaviour.

### Phase 5: Event-driven updates and cleanup

- Replace periodic bulk updates.
- Remove obsolete scripts, IDs, fonts and entity subscriptions.
- Reassess the LVGL theme patch and retain only behaviour still required.
- Test cautious PSRAM allocation tuning if object reduction alone does not provide ample margin.
- Remove the local theme patch only when ESPHome bundles the upstream fix and both physical displays pass the patch lifecycle tests.

## Acceptance criteria

V2 is ready to replace the stable configuration when:

- It survives repeated cold boots, OTA boots and API reconnects.
- No supported room, light, scene, media control or status indication is lost unintentionally.
- ESPDisplay and ESP-Dash share one registry and behaviour implementation.
- Swedish and English generation both validate.
- Adding a room or Markis-like control is primarily a registry change.
- UI memory is bounded by reusable slot counts.
- The largest internal free block retains a documented safety margin during artwork loading and active navigation.
- The stable image and instructions for returning to it remain available.

## Explicit non-goals for the first prototype

- Redesigning the established visual language
- Changing Home Assistant entity names
- Changing dependency or ESPHome versions
- Removing the stable firmware
- Flashing ESP-Dash before the square V2 is proven
- Aggressive heap-policy tuning before measurements exist
