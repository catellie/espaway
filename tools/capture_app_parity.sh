#!/usr/bin/env bash
set -euo pipefail

serial="${1:-emulator-5554}"
output_dir="${2:-/tmp/hasper-parity-app}"
layout_id="${3:-esp-display2.yaml}"
repo_dir="$(cd "$(dirname "$0")/.." && pwd)"
package="se.petersson.hasper"
activity="$package/.MainActivity"

mkdir -p "$output_dir"
adb -s "$serial" push "$repo_dir/app/src/main/assets/esp-display2.yaml" /data/local/tmp/esp-display2.yaml >/dev/null
adb -s "$serial" shell run-as "$package" cp /data/local/tmp/esp-display2.yaml files/layouts/esp-display2.yaml
old_layout="$(adb -s "$serial" exec-out run-as "$package" cat shared_prefs/hasper_layouts.xml | sed -n 's/.*<string name="active_layout_id">\(.*\)<\/string>.*/\1/p' | tr -d '\r')"
restore_layout() {
  if [[ -n "$old_layout" ]]; then
    adb -s "$serial" shell run-as "$package" sed -i "s#$layout_id#$old_layout#" shared_prefs/hasper_layouts.xml
  fi
}
trap restore_layout EXIT
adb -s "$serial" shell run-as "$package" sed -i "s#$old_layout#$layout_id#" shared_prefs/hasper_layouts.xml
adb -s "$serial" shell am force-stop "$package"

pages=(
  page_home page_menu
  page_room_bedroom page_room_bathroom page_room_hall page_room_guestroom page_room_office
  page_room_kitchen page_room_foyer page_room_guest_wc page_room_entrance page_room_living
  page_room_cinema page_room_laundry page_room_hobby page_room_altan page_room_garage
  page_room_bathroom_scenes_0 page_room_hall_scenes_0 page_room_office_scenes_0
  page_room_kitchen_scenes_0 page_room_foyer_scenes_0 page_room_guest_wc_scenes_0
  page_room_living_scenes_0 page_room_laundry_scenes_0
  page_category_lights_0 page_category_lights_1 page_category_lights_2 page_category_lights_3 page_category_lights_4
  page_category_climate_0 page_category_climate_1 page_category_climate_2
  page_category_media_0 page_category_media_1
  page_category_security_0 page_category_energy_0 page_category_postbox_0
  page_tire_history
)

first=true
for page in "${pages[@]}"; do
  if "$first"; then
    adb -s "$serial" shell am start -n "$activity" --es debug_page "$page" >/dev/null
    first=false
  else
    adb -s "$serial" shell am start -n "$activity" --activity-single-top --es debug_page "$page" >/dev/null
  fi
  sleep 0.25
  adb -s "$serial" exec-out screencap -p > "$output_dir/$page.png"
done

echo "$output_dir"
