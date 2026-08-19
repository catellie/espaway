#!/usr/bin/env bash
set -euo pipefail

ssh_host="${1:-zap@192.168.254.7}"
esp_host="${2:-esp-display.local}"
output_dir="${3:-/tmp/hasper-parity-esp}"

mkdir -p "$output_dir"
routes=(
  home menu
  room/bedroom room/bathroom room/hall room/guestroom room/office room/kitchen room/foyer
  room/guest-wc room/entrance room/living room/cinema room/laundry room/hobby room/altan room/garage
  lights lights/2 lights/3 lights/4 lights/last
  climate climate/last climate/2
  media media/last security energy postbox tire-history
)

for route in "${routes[@]}"; do
  name="${route//\//-}"
  remote_file="/tmp/esp-parity-$name.bmp"
  ssh "$ssh_host" "curl -fsS --max-time 5 http://$esp_host/navigate/$route >/dev/null; sleep 1; curl -fsS --max-time 12 http://$esp_host/screenshot.bmp -o $remote_file"
  scp -q "$ssh_host:$remote_file" "$output_dir/$name.bmp"
  if command -v magick >/dev/null; then
    magick "$output_dir/$name.bmp" "$output_dir/$name.png"
  fi
done

echo "$output_dir"
