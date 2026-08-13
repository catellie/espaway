"""PlatformIO post-script: patch LVGL v9.5.0 resolution_change_event_cb reentrancy bug.

Applies the fix from https://github.com/lvgl/lvgl/pull/10051 locally until merged upstream.
Fixes https://github.com/lvgl/lvgl/issues/9982 (infinite recursion -> task_wdt on ESP32).
"""
Import("env")
import os

def find_theme_file():
    for search_root in [
        os.path.join(env.subst("$PROJECT_LIBDEPS_DIR"), env.subst("$PIOENV")),
        env.subst("$PROJECT_DIR"),
    ]:
        if not os.path.isdir(search_root):
            continue
        for root, dirs, files in os.walk(search_root):
            if "lv_theme_default.c" in files and "themes" in root:
                return os.path.join(root, "lv_theme_default.c")
    return None

theme_file = find_theme_file()
if not theme_file:
    print("patch_lvgl_theme: lv_theme_default.c not found, skipping")
else:
    with open(theme_file, "r") as f:
        src = f.read()

    if "reiniting" in src:
        print("patch_lvgl_theme: already patched")
    elif "resolution_change_event_cb" not in src:
        print("patch_lvgl_theme: function not present (LVGL version without the bug?), skipping")
    else:
        old = "static void resolution_change_event_cb(lv_event_t * e)\n{"
        new = (
            "static void resolution_change_event_cb(lv_event_t * e)\n"
            "{\n"
            "    static bool reiniting = false;\n"
            "    if(reiniting) return;\n"
            "    reiniting = true;"
        )
        patched = src.replace(old, new, 1)

        old2 = "                          theme->base.font_normal);\n\n}"
        new2 = "                          theme->base.font_normal);\n\n    reiniting = false;\n}"
        patched = patched.replace(old2, new2, 1)

        if patched == src:
            print("patch_lvgl_theme: string patterns not matched -- check LVGL source for changes")
        else:
            with open(theme_file, "w") as f:
                f.write(patched)
            print("patch_lvgl_theme: applied reentrancy guard to resolution_change_event_cb")
