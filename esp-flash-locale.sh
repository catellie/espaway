#!/bin/bash
# Applies locale overrides from the hasper config block to substitutions,
# then writes the result to ~/Downloads/esp-display.yaml for ESPHome flashing.
#
# Usage: ./esp-flash-locale.sh [lang] [variant]
#   lang defaults to "sv"
#   variant defaults to "esp-display"; "esp-display2" selects the V2 prototype

set -euo pipefail

LANG="${1:-sv}"
VARIANT="${2:-esp-display}"
case "$VARIANT" in
    esp-display|esp-display2) ;;
    *)
        echo "Unknown variant: $VARIANT" >&2
        exit 1
        ;;
esac
SRC="$(dirname "$0")/app/src/main/assets/$VARIANT.yaml"
DST="$HOME/Downloads/$VARIANT.yaml"

if [ ! -f "$SRC" ]; then
    echo "Source not found: $SRC" >&2
    exit 1
fi

# Extract locale overrides from the commented hasper config block.
# Looks for lines like "#       str_key: "value"" under "#     <lang>:"
python3 -c "
import re, sys

lang = sys.argv[1]
src = sys.argv[2]
dst = sys.argv[3]

with open(src) as f:
    lines = f.readlines()

# Parse locale overrides from hasper comment block
overrides = {}
in_locale = False
in_lang = False
for line in lines:
    stripped = line.strip()
    if not stripped.startswith('#'):
        if in_locale:
            break
        continue
    content = stripped.lstrip('#').strip()
    if content == 'locale:':
        in_locale = True
        continue
    if in_locale and content == lang + ':':
        in_lang = True
        continue
    if in_lang:
        # Stop at next sibling key (not indented further) or end marker
        if content and not content.startswith('str_'):
            break
        m = re.match(r'(str_\w+):\s*\"(.*)\"', content)
        if m:
            overrides[m.group(1)] = m.group(2)

if not overrides and lang == 'en':
    with open(dst, 'w') as f:
        f.writelines(lines)
    print(f'Using default English strings -> {dst}')
    sys.exit(0)

if not overrides:
    print(f'No locale overrides found for \"{lang}\"', file=sys.stderr)
    sys.exit(1)

# Apply overrides to substitutions block
output = []
in_subs = False
for line in lines:
    stripped = line.strip()
    if stripped.startswith('substitutions:'):
        in_subs = True
        output.append(line)
        continue
    if in_subs and line and not line[0].isspace() and not line.startswith('#'):
        in_subs = False
    if in_subs and ':' in stripped and not stripped.startswith('#'):
        key = stripped.split(':')[0].strip()
        if key in overrides:
            indent = line[:len(line) - len(line.lstrip())]
            output.append(f'{indent}{key}: \"{overrides[key]}\"\n')
            continue
    output.append(line)

with open(dst, 'w') as f:
    f.writelines(output)

print(f'Applied {len(overrides)} {lang} overrides -> {dst}')
" "$LANG" "$SRC" "$DST"

# Stable still carries the legacy patch helper; V2 pins the fixed LVGL component.
if [ "$VARIANT" = "esp-display" ]; then
    SRCDIR="$(dirname "$SRC")"
    DSTDIR="$(dirname "$DST")"
    for f in "$SRCDIR"/patch_lvgl_theme.py; do
        [ -f "$f" ] && cp "$f" "$DSTDIR/" && echo "Copied $(basename "$f") -> $DSTDIR/"
    done
else
    SRCDIR="$(dirname "$SRC")"
    DSTDIR="$(dirname "$DST")"
    for f in "$SRCDIR"/screenshot_component.h; do
        [ -f "$f" ] && cp "$f" "$DSTDIR/" && echo "Copied $(basename "$f") -> $DSTDIR/"
    done
fi
