#!/bin/bash
# Applies locale overrides from the hasper config block to substitutions,
# then writes the result to ~/Downloads/esp-display.yaml for ESPHome flashing.
#
# Usage: ./esp-flash-locale.sh [lang]
#   lang defaults to "sv"

set -euo pipefail

LANG="${1:-sv}"
SRC="$(dirname "$0")/app/src/main/assets/esp-display.yaml"
DST="$HOME/Downloads/esp-display.yaml"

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
