# Display V2 parity

The semantic regression test checks the room and category inventories, ordering, icons, actions, outside grouping, and full-width media rows:

```sh
CLEAN_CORE_CONFIG=1 ./gradlew testDebugUnitTest --tests se.petersson.hasper.DisplayV2ParityTest
```

The debug build also accepts a local-only `debug_page` intent extra. It changes pages without triggering Home Assistant actions, allowing deterministic screenshots without touch coordinates.

```sh
tools/capture_app_parity.sh emulator-5554
tools/capture_esp_parity.sh zap@192.168.254.7 esp-display.local
```

The app capture refreshes its installed YAML before every crawl so cached imports cannot invalidate the comparison.
