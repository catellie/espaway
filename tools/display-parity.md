# Display V2 parity

Schema V2 uses a YAML-guided semantic renderer. The ordinary `lvgl` widget tree is authoritative for geometry, typography, colors, icons, and styles. The `# hasper:` registry augments that tree with the Home Assistant bindings and dynamic behavior that ESPHome implements in C++ lambdas. Hardcoded renderer values are compatibility fallbacks for older schema V2 files that do not contain the corresponding widgets.

Shared shell widgets must have stable IDs in YAML. Home badges and the Home, menu, category, and room headers are resolved by ID rather than by matching visible text or guessing which label is a title. This keeps translated or repeated labels from silently selecting the wrong geometry. New renderer behavior should consume YAML IDs and styles first, with hardcoded values used only for older imports that lack them.

Profile-dependent behavior that cannot be recovered from the static widget tree belongs in YAML metadata. For example:

```yaml
#   category_page_sizes:
#     comfortable: { lights: [8], climate: [7, 8], media: [8] }
#     compact: { lights: [8], climate: [7, 8], media: [6] }
#   category_layouts:
#     comfortable:
#       media: { columns: 1, x: 16, y: 62, width: 448, height: 36, row_gap: 5, icon_x: 14, value_x: 52, value_y: 9, value_width: 378 }
#     compact:
#       media: { columns: 1, x: 16, y: 52, width: 448, height: 36, row_gap: 5, icon_x: 14, value_x: 52, value_y: 9, value_width: 378 }
```

A list's final value repeats until all items are assigned. Set `layout_source: yaml` in the Hasper block to bypass semantic augmentation and exercise the ordinary YAML renderer directly.

The regression tests check the room and category inventories plus YAML-derived nested coordinates, fonts, colors, pager geometry, and profile pagination:

```sh
CLEAN_CORE_CONFIG=1 ./gradlew testDebugUnitTest --tests se.petersson.hasper.DisplayV2ParityTest
```

The debug build also accepts a local-only `debug_page` intent extra. It changes pages without triggering Home Assistant actions, allowing deterministic screenshots without touch coordinates.

```sh
tools/capture_app_parity.sh emulator-5554
tools/capture_esp_parity.sh zap@192.168.254.7 esp-display.local
```

The app capture refreshes its installed YAML before every crawl so cached imports cannot invalidate the comparison.
