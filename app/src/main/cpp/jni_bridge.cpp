#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <string.h>
#include <stdlib.h>
#include <time.h>
#include <map>
#include <set>
#include <string>
#include <vector>
#include <deque>
#include <mutex>
#include <queue>

extern "C" {
#include "lvgl/lvgl.h"
#include "lv_android_disp.h"
#include "lv_android_indev.h"
}

#include "hasper_fonts.h"

#define TAG "Hasper-JNI"

static bool lvgl_initialized = false;
static std::mutex lvgl_mutex;

/* ── Action queue: LVGL button clicks → Kotlin ── */
struct Action {
    std::string type;      // "toggle", "call_service", "set_value"
    std::string entity_id;
    std::string domain;
    std::string service;
    std::string data;      // extra data (e.g. slider value, dropdown index)
};
static std::mutex action_mutex;
static std::queue<Action> action_queue;
static Action last_action;
static uint32_t last_action_time = 0;

static void queue_action(const std::string &type, const std::string &entity_id,
    const std::string &domain = "", const std::string &service = "",
    const std::string &data = "")
{
    std::lock_guard<std::mutex> lock(action_mutex);
    /* Debounce: drop duplicate toggle/call_service within 300ms */
    uint32_t now = lv_tick_get();
    if ((type == "toggle" || type == "call_service") &&
        type == last_action.type && entity_id == last_action.entity_id &&
        domain == last_action.domain && service == last_action.service &&
        (now - last_action_time) < 300) {
        return;
    }
    last_action = {type, entity_id, domain, service, data};
    last_action_time = now;
    action_queue.push(last_action);
}

/* ── Widget action storage for interactive widgets ── */
struct WidgetAction {
    std::string domain;
    std::string service;
    std::string entity_id;
    std::string data_key;  // key name for the value in service_data (e.g. "temperature", "brightness")
};
static std::map<lv_obj_t*, WidgetAction> widget_action_map;

/* ── Entity state cache ── */
static std::map<std::string, std::string> entity_state_cache;
static std::map<std::string, std::string> entity_display_text;  // rich display text for media players

/* ── Widget tracking ── */
static std::map<std::string, std::vector<lv_obj_t*>> entity_label_map;   // entity_id → text labels (multiple)
static std::map<std::string, std::vector<lv_obj_t*>> entity_button_map;  // entity_id → buttons (multiple)
static std::map<std::string, std::vector<lv_obj_t*>> entity_icon_map;   // entity_id → icons (color on/off)
static std::map<std::string, std::vector<lv_obj_t*>> entity_value_map;  // entity_id → sliders/bars/arcs
static bool updating_entity_value = false;

/* Reverse map: widget ptr → all bound entity IDs (for multi-entity formatting) */
static std::map<lv_obj_t*, std::vector<std::string>> widget_entities_map;

/* Reverse map: icon widget ptr → all bound entity IDs (for icon color updates) */
static std::map<lv_obj_t*, std::vector<std::string>> icon_widget_entities_map;

/* Dot bindings: entity_id → dot widgets (bg_color changes for media/presence indicators) */
static std::map<std::string, std::vector<lv_obj_t*>> entity_dot_map;
static std::map<lv_obj_t*, std::vector<std::string>> dot_widget_entities_map;

/* Visibility bindings: hide a widget unless any bound entity is active. */
static std::map<std::string, std::vector<lv_obj_t*>> entity_visibility_map;
static std::map<lv_obj_t*, std::vector<std::string>> visibility_widget_entities_map;
static std::map<lv_obj_t*, std::vector<lv_point_t>> line_points;

/* Entity type hints from sensor ID patterns (e.g. "temperature", "humidity", "light") */
static std::map<std::string, std::string> entity_type_hints;

/* Media display names: entity_id → friendly room name (e.g. "Vardagsrum") */
static std::map<std::string, std::string> media_display_names;

/* Widget format hints extracted from lambda format strings (widget_id → format like "%.1f°") */
static std::map<std::string, std::string> widget_format_hints;  // keyed by widget_id
static std::map<lv_obj_t*, std::string> widget_ptr_format_map;  // resolved after layout finalize

/* ── Page and widget maps (dynamic layout) ── */
static std::map<std::string, lv_obj_t*> page_map;       // page_id → screen object
static std::vector<lv_obj_t*> page_order;               // pages in creation order
static std::map<std::string, lv_obj_t*> widget_id_map;  // widget_id → LVGL object
static lv_obj_t *home_page = nullptr;

/* Widgets eligible for auto-show on entity state arrival
   (referenced by lvgl.widget.show in sensor on_value sections) */
static std::set<lv_obj_t*> auto_show_eligible;

/* Cube widget: entity_id → {icon_label, text_label} for Aqara cube display */
struct CubeNavInfo {
    std::string entity_id;
};
static std::map<lv_obj_t*, CubeNavInfo> cube_nav_map;  // clickable obj → entity binding

/* Cube side → dice icon (UTF-8 encoded BMP codepoints 0xE600-0xE605, remapped from MDI dice-1..6) */
static const char *cube_dice_icons[] = {
    "\xEE\x98\x80",  /* side 1: U+E600 (dice-1) */
    "\xEE\x98\x81",  /* side 2: U+E601 (dice-2) */
    "\xEE\x98\x82",  /* side 3: U+E602 (dice-3) */
    "\xEE\x98\x83",  /* side 4: U+E603 (dice-4) */
    "\xEE\x98\x84",  /* side 5: U+E604 (dice-5) */
    "\xEE\x98\x85",  /* side 6: U+E605 (dice-6) */
};
/* Cube mapping from Hasper config (side 1-6 → room name + page ID) */
static std::map<int, std::pair<std::string, std::string>> cube_config_mapping;

/* ── Hasper config maps (populated from YAML comment block) ── */
static std::map<std::string, std::string> config_strings;   // "ds.unavailable" → "ej tillgänglig"
static std::vector<std::string> config_skip_targets;         // ["media_player.huset", ...]
static std::vector<std::string> config_media_priority;       // ["media_player.huset", ...]
static std::vector<std::string> config_climate_sensors;      // ["sensor.kok_temperature", ...]

/* Config helper: get string with fallback */
static std::string cfg(const std::string &key, const std::string &fallback = "") {
    auto it = config_strings.find(key);
    return (it != config_strings.end()) ? it->second : fallback;
}
static int cfg_int(const std::string &key, int fallback = 0) {
    auto it = config_strings.find(key);
    return (it != config_strings.end()) ? atoi(it->second.c_str()) : fallback;
}

/* ── Light popup state ── */
/* Light popup: long-press detection only, UI handled by native Android */

/* ── Media skip button: show when Stereo or Huset is playing ── */
static std::vector<lv_obj_t*> skip_buttons;  // btn_skip_home, btn_skip_media, etc.

/* Btnmatrix: map btnmatrix obj → vector of action strings per button */
static std::map<lv_obj_t*, std::vector<std::string>> btnmatrix_actions;

/* Track navigation for back key */
static lv_obj_t *current_page = nullptr;
static lv_obj_t *temp_blank_screen = nullptr;
static std::map<lv_obj_t*, lv_obj_t*> page_parents;

/* Last widget that had a service action set — for auto-binding */
static lv_obj_t *last_action_widget = nullptr;

/* Check if a page pointer is still in our page_map (i.e. not freed) */
static bool is_valid_page(lv_obj_t *page) {
    if (!page) return false;
    for (auto &kv : page_map) {
        if (kv.second == page) return true;
    }
    return false;
}

static const char *page_id(lv_obj_t *page) {
    for (auto &kv : page_map) {
        if (kv.second == page) return kv.first.c_str();
    }
    return "<unknown>";
}

static void show_page(lv_obj_t *page) {
    if (!is_valid_page(page)) return;
    current_page = page;
    /* Clear stale transition state to prevent prev_scr rendering over act_scr */
    lv_disp_t *d = lv_disp_get_default();
    if (d) { d->prev_scr = NULL; d->draw_prev_over_act = false; }
    lv_scr_load(page);
}

static void show_page_back(lv_obj_t *page) {
    if (!is_valid_page(page)) return;
    current_page = page;
    lv_disp_t *d = lv_disp_get_default();
    if (d) { d->prev_scr = NULL; d->draw_prev_over_act = false; }
    lv_scr_load(page);
}

static void show_next_page() {
    if (page_order.empty()) return;
    int idx = -1;
    for (int i = 0; i < (int)page_order.size(); i++) {
        if (page_order[i] == current_page) { idx = i; break; }
    }
    int next = (idx + 1) % (int)page_order.size();
    show_page(page_order[next]);
}

static void show_prev_page() {
    if (page_order.empty()) return;
    int idx = 0;
    for (int i = 0; i < (int)page_order.size(); i++) {
        if (page_order[i] == current_page) { idx = i; break; }
    }
    int prev = (idx - 1 + (int)page_order.size()) % (int)page_order.size();
    show_page_back(page_order[prev]);
}

static void btnmatrix_click_cb(lv_event_t *e) {
    lv_obj_t *btnm = lv_event_get_target(e);
    uint16_t btn_id = lv_btnmatrix_get_selected_btn(btnm);
    if (btn_id == LV_BTNMATRIX_BTN_NONE) return;

    auto it = btnmatrix_actions.find(btnm);
    if (it == btnmatrix_actions.end() || btn_id >= it->second.size()) return;

    const std::string &action = it->second[btn_id];
    if (action == "__next__") {
        show_next_page();
    } else if (action == "__prev__") {
        show_prev_page();
    } else if (action == "__home__") {
        if (home_page) show_page(home_page);
    } else if (!action.empty()) {
        // Page navigation by ID
        auto pit = page_map.find(action);
        if (pit != page_map.end()) {
            show_page(pit->second);
        }
    }
}

/* ── Style a button based on on/off ── */
static void style_light_button(lv_obj_t *btn, bool is_on) {
    lv_obj_set_style_border_width(btn, 0, LV_PART_MAIN);
    if (is_on) {
        lv_obj_set_style_bg_color(btn, lv_color_hex(0x2C2C2E), LV_PART_MAIN);
    } else {
        lv_obj_set_style_bg_color(btn, lv_color_hex(0x1C1C1E), LV_PART_MAIN);
    }
    /* Also color the first child label (icon) */
    if (lv_obj_get_child_cnt(btn) > 0) {
        lv_obj_t *icon = lv_obj_get_child(btn, 0);
        if (icon) {
            lv_obj_set_style_text_color(icon,
                is_on ? lv_color_hex(0xFFD60A) : lv_color_hex(0x3A3A3C), LV_PART_MAIN);
        }
    }
}

/* ── Callbacks ── */
static void light_btn_click_cb(lv_event_t *e) {
    const char *entity_id = (const char *)lv_event_get_user_data(e);
    if (entity_id) {
        queue_action("toggle", entity_id);
    }
}

static lv_obj_t *long_press_fired_obj = nullptr;

static void service_long_press_cb(lv_event_t *e) {
    long_press_fired_obj = lv_event_get_target(e);
    const char *data = (const char *)lv_event_get_user_data(e);
    if (data) {
        std::string s(data);
        size_t p1 = s.find('|');
        size_t p2 = s.find('|', p1 + 1);
        if (p1 != std::string::npos && p2 != std::string::npos) {
            std::string domain = s.substr(0, p1);
            std::string service = s.substr(p1 + 1, p2 - p1 - 1);
            std::string entity = s.substr(p2 + 1);
            queue_action("call_service", entity, domain, service);
        }
    }
}

static void service_btn_click_cb(lv_event_t *e) {
    /* Suppress click if a long press already fired on this object */
    lv_obj_t *target = lv_event_get_target(e);
    if (target == long_press_fired_obj) {
        long_press_fired_obj = nullptr;
        return;
    }
    const char *data = (const char *)lv_event_get_user_data(e);
    if (data) {
        // data format: "domain|service|entity_id"
        std::string s(data);
        size_t p1 = s.find('|');
        size_t p2 = s.find('|', p1 + 1);
        if (p1 != std::string::npos && p2 != std::string::npos) {
            std::string domain = s.substr(0, p1);
            std::string service = s.substr(p1 + 1, p2 - p1 - 1);
            std::string entity = s.substr(p2 + 1);
            if (domain == "light" && service == "toggle") {
                queue_action("toggle", entity);
            } else {
                queue_action("call_service", entity, domain, service);
            }
        }
    }
}

static void nav_click_cb(lv_event_t *e) {
    lv_obj_t *target = (lv_obj_t *)lv_event_get_user_data(e);
    if (target) {
        __android_log_print(ANDROID_LOG_DEBUG, TAG, "Navigating to page %p", target);
        show_page(target);
    }
}

static void nav_long_press_cb(lv_event_t *e) {
    long_press_fired_obj = lv_event_get_target(e);
    lv_obj_t *target = (lv_obj_t *)lv_event_get_user_data(e);
    if (target) show_page(target);
}

static void cube_nav_click_cb(lv_event_t *e) {
    lv_obj_t *obj = lv_event_get_target(e);
    /* Walk up to find the registered clickable parent */
    while (obj && cube_nav_map.find(obj) == cube_nav_map.end()) {
        obj = lv_obj_get_parent(obj);
    }
    if (!obj) return;
    auto &info = cube_nav_map[obj];
    auto sit = entity_state_cache.find(info.entity_id);
    if (sit == entity_state_cache.end()) return;
    int side = atoi(sit->second.c_str());
    if (side < 1 || side > 6) return;
    auto cm = cube_config_mapping.find(side);
    if (cm == cube_config_mapping.end()) return;
    auto pit = page_map.find(cm->second.second);
    if (pit != page_map.end()) {
        show_page(pit->second);
    }
}

/* ── Media skip: determine which player to skip and queue action ── */
static void skip_btn_click_cb(lv_event_t *e) {
    // Iterate skip targets in priority order (from hasper config)
    for (auto &target : config_skip_targets) {
        auto it = entity_state_cache.find(target);
        if (it != entity_state_cache.end() && it->second == "playing") {
            queue_action("call_service", target.c_str(), "media_player", "media_next_track");
            return;
        }
    }
}

/* ── Light popup: long-press queues action, native Android UI handles the rest ── */
static void light_popup_long_press_cb(lv_event_t *e) {
    const char *eid = (const char *)lv_event_get_user_data(e);
    if (eid) {
        queue_action("show_light_popup", eid);
    }
}

/* ── Interactive widget callbacks ── */
static void slider_value_cb(lv_event_t *e) {
    if (updating_entity_value) return;
    lv_obj_t *slider = lv_event_get_target(e);
    auto it = widget_action_map.find(slider);
    if (it == widget_action_map.end()) return;
    int val = lv_slider_get_value(slider);
    std::string data = it->second.data_key + "=" + std::to_string(val);
    queue_action("set_value", it->second.entity_id, it->second.domain, it->second.service, data);
}

static void checkbox_value_cb(lv_event_t *e) {
    lv_obj_t *cb = lv_event_get_target(e);
    auto it = widget_action_map.find(cb);
    if (it == widget_action_map.end()) return;
    // For checkboxes, toggle the entity
    queue_action("toggle", it->second.entity_id, it->second.domain, it->second.service);
}

static void dropdown_value_cb(lv_event_t *e) {
    lv_obj_t *dd = lv_event_get_target(e);
    auto it = widget_action_map.find(dd);
    if (it == widget_action_map.end()) return;
    char buf[128];
    lv_dropdown_get_selected_str(dd, buf, sizeof(buf));
    // Send the selected option text as the value for the configured data key
    std::string data = it->second.data_key + "=" + buf;
    queue_action("set_value", it->second.entity_id, it->second.domain, it->second.service, data);
}

static void roller_value_cb(lv_event_t *e) {
    lv_obj_t *roller = lv_event_get_target(e);
    auto it = widget_action_map.find(roller);
    if (it == widget_action_map.end()) return;
    char buf[128];
    lv_roller_get_selected_str(roller, buf, sizeof(buf));
    std::string data = it->second.data_key + "=" + buf;
    queue_action("set_value", it->second.entity_id, it->second.domain, it->second.service, data);
}

/* ── Font helper ── */
/* Positive size = text font (LVGL built-in montserrat, includes symbols),
   negative size = MDI icon font */
static const lv_font_t* get_font(int size) {
    if (size < 0) {
        /* Icon font: use closest MDI size */
        int icon_size = -size;
        if (icon_size <= 36) return &mdi_icons_28;
        return &mdi_icons_48;
    }
    /* Use custom hasper fonts — Roboto-Medium with 0x20-0xFF (covers åäö)
       plus FontAwesome symbols and some MDI glyphs.
       Fallback font (set below) chains to LVGL montserrat for LV_SYMBOL_* glyphs. */
    /* Pick the closest available hasper font size */
    if (size <= 10) return &hasper_font_10;
    if (size <= 12) return &hasper_font_12;
    if (size <= 14) return &hasper_font_14;
    if (size <= 16) return &hasper_font_16;
    if (size <= 18) return &hasper_font_18;
    if (size <= 20) return &hasper_font_20;
    if (size <= 22) return &hasper_font_22;
    if (size <= 24) return &hasper_font_24;
    if (size <= 28) return &hasper_font_28;
    return &hasper_font_48;  /* 30, 40, 120, etc. → largest available */
}

/* Helper: check if a cached state string represents a valid numeric value */
static bool is_numeric_state(const std::string &s) {
    if (s.empty() || s == "unknown" || s == "unavailable") return false;
    char *end = nullptr;
    strtod(s.c_str(), &end);
    return end != s.c_str() && (*end == '\0' || *end == ' ');
}

static std::string format_named_media(const std::string &eid, const std::string &state) {
    auto name_it = media_display_names.find(eid);
    std::string name = name_it == media_display_names.end() ? "Media" : name_it->second;
    std::string detail;
    auto detail_it = entity_display_text.find(eid);
    if ((state == "playing" || state == "on" || state == "paused") &&
        detail_it != entity_display_text.end() && !detail_it->second.empty()) {
        detail = detail_it->second;
    } else if (state == "playing" || state == "on") {
        detail = cfg("ds.playing", "playing");
    } else if (state == "paused") {
        detail = cfg("ds.paused", "paused");
    } else if (state == "idle" || state == "standby") {
        detail = cfg("ds.idle", "idle");
    } else if (state == "off") {
        detail = cfg("ds.media_off", cfg("ds.off", "off"));
    } else if (state == "unavailable" || state == "unknown") {
        detail = cfg("ds.unavailable", state);
    } else {
        detail = state;
    }
    return name + " · " + detail;
}

static bool media_state_is_fault(const std::string &state) {
    return state == "unavailable" || state == "unknown";
}

static void update_media_label_color(lv_obj_t *label, const std::vector<std::string> &entities) {
    bool fault = false;
    for (const auto &eid : entities) {
        auto state = entity_state_cache.find(eid);
        if (state != entity_state_cache.end() && media_state_is_fault(state->second)) {
            fault = true;
            break;
        }
    }
    lv_obj_set_style_text_color(label, lv_color_hex(fault ? 0xFF453A : 0x5AC8FA), LV_PART_MAIN);
}

/* ── Format a multi-entity label from cached values ── */
static void format_multi_entity_label(lv_obj_t *label, const std::vector<std::string> &entities) {
    if (entities.empty()) return;

    /* Classify what types of entities we have — use type hints first, fall back to entity_id patterns */
    bool has_temp = false, has_hum = false, has_pressure = false, has_aqi = false, has_pm25 = false;
    bool has_media = false, has_power = false, has_energy = false, has_cost = false, has_light = false;
    bool has_timestamp = false, has_rpm = false, has_toothbrush = false;
    bool has_phase_current = false, has_alarm = false, has_door = false;
    int temp_count = 0, media_count = 0, light_count = 0, ts_count = 0, phase_count = 0;

    auto get_type = [](const std::string &eid) -> std::string {
        auto hit = entity_type_hints.find(eid);
        if (hit != entity_type_hints.end()) return hit->second;
        // Fallback to entity_id pattern matching
        if (eid.find("temperature") != std::string::npos || eid.find("_temp") != std::string::npos) return "temperature";
        if (eid.find("humidity") != std::string::npos) return "humidity";
        if (eid.find("pressure") != std::string::npos) return "pressure";
        if (eid.find("air_quality") != std::string::npos) return "air_quality";
        if (eid.find("pm2") != std::string::npos) return "pm25";
        if (eid.find("media_player.") != std::string::npos) return "media_player";
        if (eid.find("power") != std::string::npos) return "power";
        if (eid.find("consumption") != std::string::npos || eid.find("energy") != std::string::npos) return "energy";
        if (eid.find("cost") != std::string::npos) return "cost";
        if (eid.find("light.") != std::string::npos) return "light";
        return "";
    };

    for (auto &eid : entities) {
        std::string t = get_type(eid);
        if (t == "temperature") { has_temp = true; temp_count++; }
        else if (t == "humidity") has_hum = true;
        else if (t == "pressure") has_pressure = true;
        else if (t == "air_quality") has_aqi = true;
        else if (t == "pm25") has_pm25 = true;
        else if (t == "media_player") { has_media = true; media_count++; }
        else if (t == "power") has_power = true;
        else if (t == "energy") has_energy = true;
        else if (t == "cost") has_cost = true;
        else if (t == "light") { has_light = true; light_count++; }
        else if (t == "timestamp") { has_timestamp = true; ts_count++; }
        else if (t == "rpm") has_rpm = true;
        else if (t == "toothbrush") has_toothbrush = true;
        else if (t == "phase_current") { has_phase_current = true; phase_count++; }
        else if (t == "alarm") has_alarm = true;
        else if (t == "door" || t == "garage_door") has_door = true;
    }

    char buf[64];

    auto format_it = widget_ptr_format_map.find(label);
    std::string widget_format = format_it == widget_ptr_format_map.end() ? "" : format_it->second;

    if (has_media && widget_format == "media_named") {
        std::string summary;
        for (auto &eid : entities) {
            if (get_type(eid) != "media_player") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (!summary.empty()) summary += " · ";
            summary += format_named_media(eid, sit->second);
        }
        lv_label_set_text(label, summary.empty() ? "..." : summary.c_str());
        update_media_label_color(label, entities);
        return;
    }

    if (widget_format == "bedroom_environment") {
        double pressure = 0, nexus_temp = 0, nexus_hum = 0, bresser_temp = 0;
        bool got_pressure = false, got_nexus_temp = false, got_nexus_hum = false, got_bresser_temp = false;
        for (size_t i = 0; i < entities.size(); i++) {
            auto sit = entity_state_cache.find(entities[i]);
            if (sit == entity_state_cache.end() || !is_numeric_state(sit->second)) continue;
            double value = atof(sit->second.c_str());
            if (i == 0) { pressure = value; got_pressure = true; }
            else if (i == 1) { nexus_temp = value; got_nexus_temp = true; }
            else if (i == 2) { nexus_hum = value; got_nexus_hum = true; }
            else if (i == 3) { bresser_temp = value; got_bresser_temp = true; }
        }
        std::string summary;
        char part[40];
        if (got_pressure) { snprintf(part, sizeof(part), "%.0fhPa", pressure); summary = part; }
        if (got_nexus_temp) {
            snprintf(part, sizeof(part), got_nexus_hum ? "433 N %.1f°/%.0f%%" : "433 N %.1f°", nexus_temp, nexus_hum);
            if (!summary.empty()) summary += " · ";
            summary += part;
        }
        if (got_bresser_temp) {
            snprintf(part, sizeof(part), "B %.1f°", bresser_temp);
            if (!summary.empty()) summary += " ";
            summary += part;
        }
        lv_label_set_text(label, summary.empty() ? "-" : summary.c_str());
        return;
    }

    if (widget_format == "bedroom_air") {
        double co2 = 0, nexus_temp = 0, nexus_hum = 0, bresser_temp = 0;
        bool got_co2 = false, got_nexus_temp = false, got_nexus_hum = false, got_bresser_temp = false;
        for (size_t i = 0; i < entities.size(); i++) {
            auto sit = entity_state_cache.find(entities[i]);
            if (sit == entity_state_cache.end() || !is_numeric_state(sit->second)) continue;
            double value = atof(sit->second.c_str());
            if (i == 0) { co2 = value; got_co2 = true; }
            else if (i == 1) { nexus_temp = value; got_nexus_temp = true; }
            else if (i == 2) { nexus_hum = value; got_nexus_hum = true; }
            else if (i == 3) { bresser_temp = value; got_bresser_temp = true; }
        }
        std::string summary;
        char part[40];
        if (got_co2) { snprintf(part, sizeof(part), "CO\xe2\x82\x82 %.0f ppm", co2); summary = part; }
        if (got_nexus_temp) {
            snprintf(part, sizeof(part), got_nexus_hum ? "433 N %.1f°/%.0f%%" : "433 N %.1f°", nexus_temp, nexus_hum);
            if (!summary.empty()) summary += " · ";
            summary += part;
        }
        if (got_bresser_temp) {
            snprintf(part, sizeof(part), "B %.1f°", bresser_temp);
            if (!summary.empty()) summary += " ";
            summary += part;
        }
        lv_label_set_text(label, summary.empty() ? "-" : summary.c_str());
        lv_obj_set_style_text_color(
            label,
            lv_color_hex(!got_co2 ? 0x8E8E93 : (co2 > 1500 ? 0xFF453A : (co2 > 1000 ? 0xFF9F0A : 0x30D158))),
            LV_PART_MAIN);
        return;
    }

    /* Media players: prefer now-playing text from Huset/Stereo, then any playing device's display text */
    if (has_media && media_count >= 2) {
        int playing = 0;
        std::string first_eid;
        for (auto &eid : entities) {
            if (eid.find("media_player.") == std::string::npos) continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (sit->second == "playing" || sit->second == "on") {
                playing++;
                if (first_eid.empty()) first_eid = eid;
            }
        }
        if (playing == 0) {
            snprintf(buf, sizeof(buf), "%s", cfg("ds.nothing_playing", "").c_str());
        } else {
            auto trunc40 = [](std::string t) -> std::string {
                if (t.length() > 40) { size_t c = 37; while (c > 0 && (t[c] & 0xC0) == 0x80) c--; t = t.substr(0, c) + "..."; }
                return t;
            };
            // Prefer rich display text from priority players, then first playing device
            std::string text;
            int detail_limit = cfg_int("trunc.media_detail", 40);
            auto trunc_detail = [detail_limit](std::string t) -> std::string {
                if ((int)t.length() > detail_limit) {
                    size_t c = detail_limit - 3;
                    while (c > 0 && (t[c] & 0xC0) == 0x80) c--;
                    t = t.substr(0, c) + "...";
                }
                return t;
            };
            // Check priority players first (from hasper config)
            for (auto &prio : config_media_priority) {
                auto dt = entity_display_text.find(prio);
                auto st = entity_state_cache.find(prio);
                if (st != entity_state_cache.end() && st->second == "playing" &&
                    dt != entity_display_text.end() && !dt->second.empty()) {
                    text = trunc_detail(dt->second);
                    break;
                }
            }
            // Fallback: first playing device's display text or name
            if (text.empty() && !first_eid.empty()) {
                auto dt = entity_display_text.find(first_eid);
                if (dt != entity_display_text.end() && !dt->second.empty()) {
                    text = trunc_detail(dt->second);
                } else {
                    auto dn = media_display_names.find(first_eid);
                    if (dn != media_display_names.end()) text = dn->second;
                }
            }
            if (!text.empty()) snprintf(buf, sizeof(buf), "%s", text.c_str());
            else snprintf(buf, sizeof(buf), "%d playing", playing);
        }
        lv_label_set_text(label, buf);
        return;
    }

    /* Light count summary (e.g. "6/36 on") */
    if (has_light && light_count >= 3) {
        int on = 0;
        for (auto &eid : entities) {
            if (get_type(eid) != "light") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit != entity_state_cache.end() && sit->second == "on") on++;
        }
        int total = cfg_int("total_lights", light_count);
        if (on == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.all_off", "All off").c_str());
        else snprintf(buf, sizeof(buf), "%d/%d on", on, total);
        lv_label_set_text(label, buf);
        return;
    }

    /* Fridge + freezer must win over the generic door summary because the
       kitchen tile also binds its door contact to update the icon. */
    if (temp_count == 2) {
        bool is_fridge_entity = false, is_freezer_entity = false;
        bool has_fridge = false, has_freezer = false;
        double fridge_t = 0, freezer_t = 0;
        for (auto &eid : entities) {
            if (get_type(eid) != "temperature") continue;
            if (eid.find("fridge") != std::string::npos) {
                is_fridge_entity = true;
                auto sit = entity_state_cache.find(eid);
                if (sit != entity_state_cache.end() && is_numeric_state(sit->second)) {
                    fridge_t = atof(sit->second.c_str()); has_fridge = true;
                }
            } else if (eid.find("freezer") != std::string::npos) {
                is_freezer_entity = true;
                auto sit = entity_state_cache.find(eid);
                if (sit != entity_state_cache.end() && is_numeric_state(sit->second)) {
                    freezer_t = atof(sit->second.c_str()); has_freezer = true;
                }
            }
        }
        if (is_fridge_entity && is_freezer_entity) {
            char fridge_str[16], freezer_str[16];
            if (has_fridge) snprintf(fridge_str, sizeof(fridge_str), "%.0f\xC2\xB0", fridge_t);
            else snprintf(fridge_str, sizeof(fridge_str), "-");
            if (has_freezer) snprintf(freezer_str, sizeof(freezer_str), "%.0f\xC2\xB0", freezer_t);
            else snprintf(freezer_str, sizeof(freezer_str), "-");
            snprintf(buf, sizeof(buf), "%s %s  %s %s",
                cfg("ds.fridge", "Kyl").c_str(), fridge_str,
                cfg("ds.freezer", "Frys").c_str(), freezer_str);
            lv_label_set_text(label, buf);
            return;
        }
    }

    if (has_alarm || has_door) {
        std::string alarm_state;
        int open_doors = 0;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            std::string type = get_type(eid);
            if (type == "alarm") alarm_state = sit->second;
            else if ((type == "door" || type == "garage_door") &&
                     (sit->second == "on" || sit->second == "open")) open_doors++;
        }
        std::string alarm_text = alarm_state.rfind("armed_", 0) == 0
            ? cfg("ds.alarm_armed", "Armed")
            : cfg("ds.alarm_disarmed", "Off");
        if (open_doors > 0) {
            snprintf(buf, sizeof(buf), "%s · %d %s", alarm_text.c_str(), open_doors,
                cfg("ds.door_open", "open").c_str());
        } else {
            snprintf(buf, sizeof(buf), "%s", alarm_text.c_str());
        }
        lv_label_set_text(label, buf);
        return;
    }

    /* Live power + energy + cost summary (e.g. "817W · 6.9kWh · 12kr") */
    if (has_power || has_energy || has_cost) {
        double watts = 0, kwh = 0, cost = 0;
        bool got_watts = false, got_kwh = false, got_cost = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            std::string type = get_type(eid);
            if (type == "power") {
                watts = atof(sit->second.c_str()); got_watts = true;
            } else if (type == "energy") {
                kwh = atof(sit->second.c_str()); got_kwh = true;
            } else if (type == "cost") {
                cost = atof(sit->second.c_str()); got_cost = true;
            }
        }
        std::string summary;
        char value[24];
        auto append = [&summary](const char *part) {
            if (!summary.empty()) summary += " · ";
            summary += part;
        };
        if (got_watts) { snprintf(value, sizeof(value), "%.0fW", watts); append(value); }
        if (got_kwh) { snprintf(value, sizeof(value), "%.1fkWh", kwh); append(value); }
        if (got_cost) { snprintf(value, sizeof(value), "%.0fkr", cost); append(value); }
        snprintf(buf, sizeof(buf), "%s", summary.empty() ? "..." : summary.c_str());
        lv_label_set_text(label, buf);
        return;
    }

    /* Three-phase energy current (e.g. "5.0 / 3.0 / 4.0 A") */
    if (has_phase_current && phase_count >= 2) {
        double phases[3] = {0, 0, 0};
        int idx = 0;
        for (auto &eid : entities) {
            if (get_type(eid) != "phase_current") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit != entity_state_cache.end() && idx < 3) {
                phases[idx++] = atof(sit->second.c_str());
            }
        }
        if (idx >= 3) snprintf(buf, sizeof(buf), "%.1f / %.1f / %.1f A", phases[0], phases[1], phases[2]);
        else if (idx == 2) snprintf(buf, sizeof(buf), "%.1f / %.1f A", phases[0], phases[1]);
        else snprintf(buf, sizeof(buf), "%.1f A", phases[0]);
        lv_label_set_text(label, buf);
        return;
    }

    /* Room environment combo (e.g. "22° · 45% · 1012hPa") */
    if (has_temp && (has_hum || has_pressure) && temp_count <= 1) {
        double t = 0, h = 0, pressure = 0;
        bool got_t = false, got_h = false, got_pressure = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            std::string etype = get_type(eid);
            if (etype == "temperature" && is_numeric_state(sit->second)) { t = atof(sit->second.c_str()); got_t = true; }
            else if (etype == "humidity" && is_numeric_state(sit->second)) { h = atof(sit->second.c_str()); got_h = true; }
            else if (etype == "pressure" && is_numeric_state(sit->second)) { pressure = atof(sit->second.c_str()); got_pressure = true; }
        }
        std::string summary;
        char part[24];
        if (got_t) { snprintf(part, sizeof(part), "%.1f\xC2\xB0", t); summary = part; }
        if (got_h) { snprintf(part, sizeof(part), "%.0f%%", h); if (!summary.empty()) summary += " \xC2\xB7 "; summary += part; }
        if (got_pressure) { snprintf(part, sizeof(part), "%.0fhPa", pressure); if (!summary.empty()) summary += " \xC2\xB7 "; summary += part; }
        snprintf(buf, sizeof(buf), "%s", summary.empty() ? "-" : summary.c_str());
        lv_label_set_text(label, buf);
        return;
    }

    /* Multiple temperatures → min-max range (rounded) */
    if (temp_count > 1) {
        double temp_min = 999, temp_max = -999;
        int valid = 0;
        for (auto &eid : entities) {
            if (get_type(eid) != "temperature") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            double v = atof(sit->second.c_str());
            if (v < temp_min) temp_min = v;
            if (v > temp_max) temp_max = v;
            valid++;
        }
        if (valid > 0) snprintf(buf, sizeof(buf), "%.0f - %.0f\xC2\xB0""C", temp_min, temp_max);
        else snprintf(buf, sizeof(buf), "...");
        lv_label_set_text(label, buf);
        return;
    }

    /* AQI + PM2.5 combo */
    if (has_aqi || has_pm25) {
        double aqi = 0, pm = 0;
        bool got_aqi = false, got_pm = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (eid.find("air_quality") != std::string::npos) { aqi = atof(sit->second.c_str()); got_aqi = true; }
            else if (eid.find("pm2") != std::string::npos) { pm = atof(sit->second.c_str()); got_pm = true; }
        }
        if (got_aqi && got_pm) snprintf(buf, sizeof(buf), "AQI %.0f  PM2.5 %.0f \xC2\xB5g/m\xC2\xB3", aqi, pm);
        else if (got_aqi) snprintf(buf, sizeof(buf), "AQI %.0f", aqi);
        else snprintf(buf, sizeof(buf), "-");
        lv_label_set_text(label, buf);
        return;
    }

    /* Toothbrush: state + last brushing timestamp */
    if (has_toothbrush) {
        std::string tb_state;
        std::string ts_val;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (get_type(eid) == "toothbrush") tb_state = sit->second;
            else if (get_type(eid) == "timestamp") ts_val = sit->second;
        }
        if (tb_state == "unavailable" || tb_state == "unknown") {
            lv_label_set_text(label, cfg("ds.unavailable", "unavailable").c_str());
        } else if (tb_state == "running") {
            lv_label_set_text(label, cfg("ds.brushing_now", "Brushing!").c_str());
        } else if (!ts_val.empty() && ts_val != "unknown") {
            struct tm tm = {};
            bool parsed = sscanf(ts_val.c_str(), "%d-%d-%dT%d:%d:%d",
                &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
            if (!parsed) {
                /* Try "YYYY-MM-DD HH:MM:SS" format */
                parsed = sscanf(ts_val.c_str(), "%d-%d-%d %d:%d:%d",
                    &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                    &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
            }
            if (parsed) {
                tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
                int diff = (int)(time(nullptr) - timegm(&tm));
                if (diff < 0) diff = 0;
                std::string prefix = cfg("ds.last_prefix", "Last");
                std::string suffix = cfg("ds.ago_suffix", "ago");
                if (diff < 60) snprintf(buf, sizeof(buf), "%s: %ds %s", prefix.c_str(), diff, suffix.c_str());
                else if (diff < 3600) snprintf(buf, sizeof(buf), "%s: %dm %s", prefix.c_str(), diff / 60, suffix.c_str());
                else if (diff < 86400) snprintf(buf, sizeof(buf), "%s: %dh %s", prefix.c_str(), diff / 3600, suffix.c_str());
                else snprintf(buf, sizeof(buf), "%s: %dd %s", prefix.c_str(), diff / 86400, suffix.c_str());
            } else {
                snprintf(buf, sizeof(buf), "%s: %s", cfg("ds.last_prefix", "Last").c_str(), ts_val.c_str());
            }
            lv_label_set_text(label, buf);
        } else {
            lv_label_set_text(label, "-");
        }
        return;
    }

    /* Pax fan: translated state text + RPM (e.g. "Låg · 120 RPM") */
    if (has_rpm) {
        std::string state_text;
        float rpm = 0;
        bool got_rpm = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (get_type(eid) == "rpm") {
                rpm = atof(sit->second.c_str());
                got_rpm = true;
            } else if (sit->second != "unavailable" && sit->second != "unknown") {
                state_text = sit->second;
            }
        }
        if (state_text.empty() || state_text == "unavailable" || state_text == "unknown") {
            lv_label_set_text(label, cfg("ds.unavailable", "unavailable").c_str());
        } else if (got_rpm) {
            if (state_text == "Light ventilation" || state_text == "Trickle ventilation") state_text = cfg("ds.fan_light", "Light");
            else if (state_text == "Humidity ventilation") state_text = cfg("ds.fan_humidity", "Humidity");
            else if (state_text == "Boost ventilation") state_text = cfg("ds.fan_boost", "Boost");
            snprintf(buf, sizeof(buf), "%s · %.0f RPM", state_text.c_str(), rpm);
            lv_label_set_text(label, buf);
        } else {
            lv_label_set_text(label, state_text.c_str());
        }
        return;
    }

    /* Timestamp entities → relative time, pick most recent (e.g. "Dörr: 3d sedan") */
    if (has_timestamp && ts_count >= 1) {
        /* Parse ISO timestamps, find the most recent one */
        time_t most_recent = -1;
        std::string most_recent_label;
        std::string most_recent_suffix;
        for (auto &eid : entities) {
            if (get_type(eid) != "timestamp") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end() || sit->second.empty() || sit->second == "unknown") continue;
            struct tm tm = {};
            if (sscanf(sit->second.c_str(), "%d-%d-%dT%d:%d:%d",
                    &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                    &tm.tm_hour, &tm.tm_min, &tm.tm_sec) < 6) continue;
            tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
            time_t t = timegm(&tm);
            if (t > most_recent) {
                most_recent = t;
                /* Derive label from entity_id, with postbox_labels config override */
                std::string label;
                size_t pos = eid.rfind('_');
                if (pos != std::string::npos) {
                    std::string suffix = eid.substr(pos + 1);
                    most_recent_suffix = suffix;
                    // Check postbox_labels config for override (e.g. "dorr" → "Dörr")
                    std::string override_label = cfg("pb." + suffix);
                    if (!override_label.empty()) {
                        label = override_label;
                    } else {
                        label = suffix;
                        if (!label.empty()) label[0] = toupper(label[0]);
                    }
                }
                most_recent_label = label;
            }
        }
        if (most_recent > 0) {
            time_t now = time(nullptr);
            int diff = (int)(now - most_recent);
            if (diff < 0) diff = 0;
            char rel[32];
            char rel_with_suffix[32];
            std::string ago = cfg("ds.ago_suffix", "ago");
            if (diff < 60) snprintf(rel, sizeof(rel), "%ds", diff);
            else if (diff < 3600) snprintf(rel, sizeof(rel), "%dm", diff / 60);
            else if (diff < 86400) snprintf(rel, sizeof(rel), "%dh", diff / 3600);
            else snprintf(rel, sizeof(rel), "%dd", diff / 86400);
            snprintf(rel_with_suffix, sizeof(rel_with_suffix), "%s %s", rel, ago.c_str());
            auto format_it = widget_ptr_format_map.find(label);
            std::string format = format_it == widget_ptr_format_map.end() ? "" : format_it->second;
            if (format == "timestamp_compact") {
                snprintf(buf, sizeof(buf), "%s", rel);
            } else if (format == "timestamp_menu" && !most_recent_label.empty()) {
                snprintf(buf, sizeof(buf), "%s · %s", most_recent_label.c_str(), rel);
            } else if (!most_recent_label.empty()) {
                snprintf(buf, sizeof(buf), "%s: %s", most_recent_label.c_str(), rel_with_suffix);
            } else {
                snprintf(buf, sizeof(buf), "%s", rel_with_suffix);
            }
            lv_label_set_text(label, buf);
            /* Keep every postbox summary icon in sync with the latest event. */
            if (!most_recent_label.empty()) {
                std::string fallback = most_recent_suffix == "lucka"
                    ? "\xEF\x83\xA0"
                    : cfg("pi.default", "\xEF\x91\xA6");
                std::string icon = cfg("pi." + most_recent_suffix, fallback);
                const char *icon_ids[] = {"ico_postbox", "ico_postbox_menu", "ico_postbox_room"};
                for (const char *icon_id : icon_ids) {
                    auto ico_it = widget_id_map.find(icon_id);
                    if (ico_it != widget_id_map.end()) lv_label_set_text(ico_it->second, icon.c_str());
                }
            }
            return;
        }
        lv_label_set_text(label, "...");
        return;
    }

    /* Default: show first non-trivial value */
    for (auto &eid : entities) {
        auto sit = entity_state_cache.find(eid);
        if (sit != entity_state_cache.end() && !sit->second.empty()) {
            lv_label_set_text(label, sit->second.c_str());
            return;
        }
    }
    lv_label_set_text(label, "-");
}

/* ── Update light count summary (local fallback when HA sensor unavailable) ── */
static void update_lights_summary() {
    auto it = widget_id_map.find("lbl_lights");
    if (it == widget_id_map.end()) return;
    int on = 0, total = 0;
    for (auto &pair : entity_button_map) {
        /* Only count light.* entities */
        if (pair.first.compare(0, 6, "light.") != 0) continue;
        total++;
        auto sit = entity_state_cache.find(pair.first);
        if (sit != entity_state_cache.end() && sit->second == "on") on++;
    }
    int total_cfg = cfg_int("total_lights", total);
    char buf[32];
    if (on == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.all_off", "All off").c_str());
    else snprintf(buf, sizeof(buf), "%d/%d on", on, total_cfg);
    lv_label_set_text(it->second, buf);
    /* Also update detail page header */
    auto dit = widget_id_map.find("lbl_lights_detail");
    if (dit != widget_id_map.end()) {
        lv_label_set_text(dit->second, buf);
    }
}

/* ── Update climate summary (always compute locally) ── */
static void update_climate_summary() {
    auto it = widget_id_map.find("lbl_climate");
    if (it == widget_id_map.end()) return;
    float min_t = 999, max_t = -999;
    int count = 0;
    if (!config_climate_sensors.empty()) {
        /* Use configured sensor list */
        for (auto &sensor : config_climate_sensors) {
            auto sit = entity_state_cache.find(sensor);
            if (sit == entity_state_cache.end()) continue;
            if (sit->second.empty() || sit->second == "unknown" || sit->second == "unavailable") continue;
            float t = atof(sit->second.c_str());
            if (t < min_t) min_t = t;
            if (t > max_t) max_t = t;
            count++;
        }
    } else {
        /* Fallback: scan all sensor.*_temperature with sane range */
        for (auto &pair : entity_state_cache) {
            if (pair.first.find("_temperature") == std::string::npos) continue;
            if (pair.first.compare(0, 7, "sensor.") != 0) continue;
            if (pair.second.empty() || pair.second == "unknown" || pair.second == "unavailable") continue;
            float t = atof(pair.second.c_str());
            if (t < -20 || t > 50) continue;  // skip outliers
            if (t < min_t) min_t = t;
            if (t > max_t) max_t = t;
            count++;
        }
    }
    char buf[32];
    if (count > 0) snprintf(buf, sizeof(buf), "%.0f - %.0f\xC2\xB0""C", min_t, max_t);
    else snprintf(buf, sizeof(buf), "...");
    lv_label_set_text(it->second, buf);
}

/* Auto-show a hidden widget and trigger parent re-layout (for grid/flex).
   Only widgets marked as auto-show eligible (via lvgl.widget.show in on_value)
   are shown; others remain hidden (their visibility is automation-controlled). */
static inline void auto_show_if_hidden(lv_obj_t *obj) {
    if (lv_obj_has_flag(obj, LV_OBJ_FLAG_HIDDEN) &&
        auto_show_eligible.count(obj)) {
        lv_obj_clear_flag(obj, LV_OBJ_FLAG_HIDDEN);
        lv_obj_t *parent = lv_obj_get_parent(obj);
        if (parent) lv_obj_mark_layout_as_dirty(parent);
    }
}

/* ── Update icon colors based on entity states ── */
static void update_icon_colors(const std::string &changed_entity) {
    auto it = entity_icon_map.find(changed_entity);
    if (it == entity_icon_map.end()) return;

    lv_color_t off_color = lv_color_hex(0x3A3A3C);   // dark gray
    lv_color_t err_color = lv_color_hex(0xFF453A);    // red for unavailable/unknown

    for (auto *icon : it->second) {
        auto_show_if_hidden(icon);
        // Check if ANY entity bound to this icon is "on"
        auto ie_it = icon_widget_entities_map.find(icon);
        if (ie_it == icon_widget_entities_map.end()) continue;

        bool any_on = false;
        bool any_unavail = false;
        bool is_light = false;       /* lights use yellow */
        bool is_presence = false;
        bool is_door = false;
        bool is_garage_door = false;
        bool is_smoke = false;
        bool is_motion = false;
        bool is_climate = false;
        bool is_cover = false;
        bool is_media = false;
        bool is_button_icon = false; /* fix() pattern: icon is first child of button */
        bool fp2_on = false;         /* FP2 presence sensor active → green */
        std::string door_state;      /* track first door entity state for glyph swap */
        std::string motion_state;

        for (auto &eid : ie_it->second) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            const std::string &val = sit->second;
            if (val == "unavailable" || val == "unknown") {
                any_unavail = true;
                continue;
            }
            auto hint_it = entity_type_hints.find(eid);
            std::string type = (hint_it != entity_type_hints.end()) ? hint_it->second : "";
            if (type == "light") {
                is_light = true;
            } else if (type == "presence") {
                is_presence = true;
            } else if (type == "door") {
                is_door = true;
                if (door_state.empty()) door_state = val;
            } else if (type == "garage_door") {
                is_garage_door = true;
                if (door_state.empty()) door_state = val;
            } else if (type == "smoke") {
                is_smoke = true;
            } else if (type == "motion") {
                is_motion = true;
                if (motion_state.empty()) motion_state = val;
            } else if (type == "climate") {
                is_climate = true;
            } else if (type == "cover") {
                is_cover = true;
            } else if (type == "media_player") {
                is_media = true;
            }
            if (type == "rpm") {
                if (atof(val.c_str()) > 0) { any_on = true; }
            } else if (type == "toothbrush") {
                if (val == "running") { any_on = true; }
            } else if (type == "presence") {
                if (val == "on") {
                    any_on = true;
                    if (eid.find("fp2") != std::string::npos) fp2_on = true;
                }
            } else if (type == "door" || type == "garage_door") {
                if (val == "on") { any_on = true; } /* on = open */
            } else if (type == "smoke") {
                if (val == "on") { any_on = true; } /* on = alarm */
            } else if (type == "motion") {
                if (val == "on") {
                    any_on = true;
                    if (eid.find("fp2") != std::string::npos) fp2_on = true;
                }
            } else if (type == "climate") {
                if (val != "off") { any_on = true; } /* anything not "off" is active */
            } else if (type == "cover") {
                if (val == "open" || val == "opening") { any_on = true; }
            } else if (type == "media_player") {
                if (val == "playing" || val == "on") { any_on = true; }
            } else if (val == "on" || val == "playing") {
                any_on = true;
            }
        }

        /* Determine on_color based on type */
        lv_color_t on_color;
        if (is_light) on_color = lv_color_hex(0xFFD60A);       // yellow
        else if (is_presence) on_color = fp2_on ? lv_color_hex(0x30D158) : lv_color_hex(0xFFD60A);
        else if (is_motion) on_color = fp2_on ? lv_color_hex(0x30D158) : lv_color_hex(0xFFD60A);
        else if (is_climate) on_color = lv_color_hex(0x5AC8FA);
        else if (is_cover) on_color = lv_color_hex(0x30D158);
        else if (is_media) on_color = lv_color_hex(0x5AC8FA);  // blue
        else if (is_smoke) on_color = err_color;                // red for alarm
        else if (is_door || is_garage_door) on_color = err_color; // red for open door
        else on_color = lv_color_hex(0x30D158);                 // green default

        lv_color_t color = is_media ? (any_unavail ? err_color : on_color)
                                    : (any_on ? on_color : (any_unavail ? err_color : off_color));
        if (!any_on && !any_unavail && (is_door || is_garage_door || is_smoke)) {
            color = lv_color_hex(0x30D158);
        }

        /* Check if this "icon" is actually a button container (fix() pattern) */
        /* In that case, color the first child label instead of the obj itself */
        if (lv_obj_get_child_cnt(icon) > 0) {
            lv_obj_t *child = lv_obj_get_child(icon, 0);
            /* If the child is a label (has text), it's the icon inside a button */
            if (child && lv_obj_check_type(child, &lv_label_class)) {
                lv_obj_set_style_text_color(child, color, LV_PART_MAIN);
                is_button_icon = true;
            }
        }
        if (!is_button_icon) {
            lv_obj_set_style_text_color(icon, color, LV_PART_MAIN);
        }

        /* Presence icons: always walking person, color handles active/inactive */
        if (is_presence) {
            lv_label_set_text(icon, "\xEF\x95\x94"); /* U+F554 = walking */
        }
        /* Door icons: swap open-door (F52B) ↔ closed-door (F52A) glyph */
        if (is_door && !is_button_icon) {
            if (any_unavail && !any_on) {
                /* Unavailable: show closed door in red (already set above) */
                lv_label_set_text(icon, "\xEF\x94\xAA"); /* U+F52A */
            } else if (door_state == "on") {
                lv_label_set_text(icon, "\xEF\x94\xAB"); /* U+F52B = open */
            } else {
                lv_label_set_text(icon, "\xEF\x94\xAA"); /* U+F52A = closed */
            }
        }
        if (is_garage_door && !is_button_icon) {
            lv_label_set_text(icon, door_state == "on"
                ? "\xF3\xB1\x8B\x94"  /* U+F12D4 garage-open-variant */
                : "\xF3\xB1\x8B\x93"  /* U+F12D3 garage-variant */
            );
        }
        /* Motion icons: always walking person, color handles active/inactive */
        if (is_motion && !is_button_icon) {
            lv_label_set_text(icon, "\xEF\x95\x94"); /* U+F554 = walking */
        }
    }
}

/* ── Update dot bg_color based on entity states ── */
static void update_dot_colors(const std::string &changed_entity) {
    auto it = entity_dot_map.find(changed_entity);
    if (it == entity_dot_map.end()) return;

    lv_color_t hide_color = lv_color_hex(0x1C1C1E);  // matches tile bg
    lv_color_t blue = lv_color_hex(0x5AC8FA);         // media playing
    lv_color_t yellow = lv_color_hex(0xFFD60A);       // presence on
    lv_color_t red = lv_color_hex(0xFF453A);           // unavailable

    for (auto *dot : it->second) {
        auto_show_if_hidden(dot);
        auto de_it = dot_widget_entities_map.find(dot);
        if (de_it == dot_widget_entities_map.end()) continue;

        bool any_on = false, any_unavail = false;
        bool is_media = false;
        bool fp2_on = false;
        for (auto &eid : de_it->second) {
            if (eid.find("media_player.") != std::string::npos) is_media = true;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (sit->second == "playing" || sit->second == "on") {
                any_on = true;
                if (eid.find("fp2") != std::string::npos) fp2_on = true;
            }
            if (sit->second == "unavailable") any_unavail = true;
        }

        lv_color_t green = lv_color_hex(0x30D158);
        lv_color_t color;
        if (any_unavail && !any_on) color = red;
        else if (any_on) color = is_media ? blue : (fp2_on ? green : yellow);
        else color = hide_color;
        lv_obj_set_style_bg_color(dot, color, LV_PART_MAIN);
    }
}

static void update_active_visibility(const std::string &changed_entity) {
    auto it = entity_visibility_map.find(changed_entity);
    if (it == entity_visibility_map.end()) return;
    for (auto *obj : it->second) {
        auto entities = visibility_widget_entities_map.find(obj);
        if (entities == visibility_widget_entities_map.end()) continue;
        bool active = false;
        for (auto &eid : entities->second) {
            auto state = entity_state_cache.find(eid);
            if (state == entity_state_cache.end()) continue;
            const std::string &value = state->second;
            if (value == "on" || value == "playing" || value == "triggered" ||
                value == "arming" || value == "pending" ||
                value.compare(0, 6, "armed_") == 0) {
                active = true;
                break;
            }
        }
        if (active) lv_obj_clear_flag(obj, LV_OBJ_FLAG_HIDDEN);
        else lv_obj_add_flag(obj, LV_OBJ_FLAG_HIDDEN);
    }
}

/* ═══════════════════════ JNI exports ═══════════════════════ */

extern "C" {

/* ── Init: just set up LVGL, no layout ── */
JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_init(JNIEnv *env, jobject thiz, jint width, jint height) {
    if (lvgl_initialized) return;

    lv_init();
    lv_android_disp_init(width, height);
    lv_android_indev_init();

    // Ensure top_layer is clean after reinit
    lv_obj_t *top = lv_layer_top();
    if (top) lv_obj_clean(top);

    lvgl_initialized = true;
    __android_log_print(ANDROID_LOG_INFO, TAG, "LVGL initialized %dx%d", width, height);
}

/* ═══════════ Layout Builder JNI Methods ═══════════ */

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreatePage(JNIEnv *env, jobject thiz,
    jstring pageId, jint bgColor)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    lv_obj_t *page = lv_obj_create(nullptr);
    lv_disp_t *disp = lv_disp_get_default();
    lv_coord_t dw = lv_disp_get_hor_res(disp);
    lv_coord_t dh = lv_disp_get_ver_res(disp);
    lv_obj_set_size(page, dw, dh);
    lv_obj_set_style_bg_color(page, lv_color_hex(bgColor), LV_PART_MAIN);
    lv_obj_set_style_bg_opa(page, LV_OPA_COVER, LV_PART_MAIN);
    lv_obj_set_style_pad_all(page, 0, LV_PART_MAIN);
    lv_obj_set_style_border_width(page, 0, LV_PART_MAIN);
    lv_obj_clear_flag(page, LV_OBJ_FLAG_SCROLLABLE);

    page_map[id] = page;
    page_order.push_back(page);
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Created page: %s", id);

    env->ReleaseStringUTFChars(pageId, id);
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutGetPageHandle(JNIEnv *env, jobject thiz,
    jstring pageId)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return 0;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = page_map.find(id);
    jlong result = (it != page_map.end()) ? (jlong)(intptr_t)it->second : 0;

    env->ReleaseStringUTFChars(pageId, id);
    return result;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetPageSkip(JNIEnv *env, jobject thiz,
    jstring pageId)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = page_map.find(id);
    if (it != page_map.end()) {
        // Remove from page_order so prev/next navigation skips this page
        auto &v = page_order;
        v.erase(std::remove(v.begin(), v.end(), it->second), v.end());
    }

    env->ReleaseStringUTFChars(pageId, id);
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateObj(JNIEnv *env, jobject thiz,
    jlong parentHandle, jint x, jint y, jint width, jint height,
    jint bgColor, jint bgOpa, jint radius, jint borderWidth, jint borderColor,
    jint padAll, jint align)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);

    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) return 0;

    lv_obj_t *obj = lv_obj_create(parent);
    if (!obj) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "lv_obj_create returned NULL — out of memory?");
        return 0;
    }

    /* Size encoding: >0 = pixels, -1 to -1000 = percentage (negate to get %),
       -1001 = LV_SIZE_CONTENT, 0 = not set (inherit from parent/content) */
    auto decode_size = [](int val) -> lv_coord_t {
        if (val == -1001) return LV_SIZE_CONTENT;
        if (val <= -1 && val >= -1000) return lv_pct(-val);
        return (lv_coord_t)val;
    };
    if (width != 0) lv_obj_set_width(obj, decode_size(width));
    if (height != 0) lv_obj_set_height(obj, decode_size(height));

    if (align > 0) {
        lv_obj_align(obj, (lv_align_t)align, x, y);
    } else if (x != 0 || y != 0) {
        lv_obj_set_pos(obj, x, y);
    }

    lv_obj_set_style_bg_color(obj, lv_color_hex(bgColor), LV_PART_MAIN);
    lv_obj_set_style_bg_opa(obj, (lv_opa_t)bgOpa, LV_PART_MAIN);

    if (radius > 0) {
        lv_obj_set_style_radius(obj, radius, LV_PART_MAIN);
    }

    /* Always set border to 0 — style_light_button adds border for "on" state */
    lv_obj_set_style_border_width(obj, 0, LV_PART_MAIN);
    if (borderWidth > 0) {
        lv_obj_set_style_border_color(obj, lv_color_hex(borderColor), LV_PART_MAIN);
    }

    if (padAll >= 0) {
        lv_obj_set_style_pad_all(obj, padAll, LV_PART_MAIN);
        /* Set flex gaps: use padAll if non-zero, otherwise a small default gap
           to match ESPHome's default LVGL theme spacing */
        int gap = (padAll > 0) ? padAll : 6;
        lv_obj_set_style_pad_column(obj, gap, LV_PART_MAIN);
        lv_obj_set_style_pad_row(obj, gap, LV_PART_MAIN);
    }

    /* Clear scrollable flag by default — this is critical for flex ROW_WRAP to work.
       Without clearing it, content extends horizontally instead of wrapping.
       layoutSetScrollable re-enables it for containers that need scrolling. */
    lv_obj_clear_flag(obj, LV_OBJ_FLAG_SCROLLABLE);

    return (jlong)(intptr_t)obj;
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateLabel(JNIEnv *env, jobject thiz,
    jlong parentHandle, jstring text, jint textColor, jint fontSize,
    jint align, jint x, jint y)
{
    const char *str = env->GetStringUTFChars(text, nullptr);
    if (!str) return 0;

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) {
        env->ReleaseStringUTFChars(text, str);
        return 0;
    }

    lv_obj_t *label = lv_label_create(parent);
    lv_label_set_text(label, str);
    lv_obj_set_style_text_color(label, lv_color_hex(textColor), LV_PART_MAIN);
    lv_obj_set_style_text_font(label, get_font(fontSize), LV_PART_MAIN);

    if (align > 0) {
        lv_obj_align(label, (lv_align_t)align, x, y);
    } else if (x != 0 || y != 0) {
        lv_obj_set_pos(label, x, y);
    }

    env->ReleaseStringUTFChars(text, str);
    return (jlong)(intptr_t)label;
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateLine(JNIEnv *env, jobject thiz,
    jlong parentHandle, jint color, jint width)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) return 0;

    lv_obj_t *line = lv_line_create(parent);
    if (!line) return 0;
    auto &points = line_points[line];
    points = {{0, 0}, {0, 0}};
    lv_line_set_points(line, points.data(), points.size());
    lv_obj_set_style_line_color(line, lv_color_hex(color), LV_PART_MAIN);
    lv_obj_set_style_line_width(line, width, LV_PART_MAIN);
    lv_obj_set_style_line_rounded(line, true, LV_PART_MAIN);
    lv_obj_add_flag(line, LV_OBJ_FLAG_HIDDEN);
    return (jlong)(intptr_t)line;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetLinePoints(JNIEnv *env, jobject thiz,
    jlong handle, jintArray xPoints, jintArray yPoints)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *line = (lv_obj_t *)(intptr_t)handle;
    if (!line || !xPoints || !yPoints) return;

    jsize xCount = env->GetArrayLength(xPoints);
    jsize yCount = env->GetArrayLength(yPoints);
    if (xCount < 2 || xCount != yCount) {
        lv_obj_add_flag(line, LV_OBJ_FLAG_HIDDEN);
        return;
    }

    jint *xs = env->GetIntArrayElements(xPoints, nullptr);
    jint *ys = env->GetIntArrayElements(yPoints, nullptr);
    if (!xs || !ys) {
        if (xs) env->ReleaseIntArrayElements(xPoints, xs, JNI_ABORT);
        if (ys) env->ReleaseIntArrayElements(yPoints, ys, JNI_ABORT);
        return;
    }
    auto &points = line_points[line];
    points.resize(xCount);
    for (jsize index = 0; index < xCount; index++) {
        points[index] = {(lv_coord_t)xs[index], (lv_coord_t)ys[index]};
    }
    env->ReleaseIntArrayElements(xPoints, xs, JNI_ABORT);
    env->ReleaseIntArrayElements(yPoints, ys, JNI_ABORT);
    lv_line_set_points(line, points.data(), points.size());
    lv_obj_clear_flag(line, LV_OBJ_FLAG_HIDDEN);
    lv_obj_invalidate(line);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetFlex(JNIEnv *env, jobject thiz,
    jlong handle, jint flow)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_set_flex_flow(obj, (lv_flex_flow_t)flow);
    lv_obj_set_flex_align(obj, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_START);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetGradient(JNIEnv *env, jobject thiz,
    jlong handle, jint gradColor, jint gradDir)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_set_style_bg_grad_color(obj, lv_color_hex(gradColor), LV_PART_MAIN);
    lv_obj_set_style_bg_grad_dir(obj, (lv_grad_dir_t)gradDir, LV_PART_MAIN);
}

/* Grid column/row descriptors are stored here so they outlive the JNI call.
   LVGL keeps a pointer to the arrays passed to lv_obj_set_grid_dsc_array(). */
static std::deque<std::vector<lv_coord_t>> grid_col_dscs;
static std::deque<std::vector<lv_coord_t>> grid_row_dscs;

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetGrid(JNIEnv *env, jobject thiz,
    jlong handle, jintArray columns, jintArray rows, jint padColumn, jint padRow)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;

    jint *cols = env->GetIntArrayElements(columns, nullptr);
    jint colLen = env->GetArrayLength(columns);
    jint *rowData = env->GetIntArrayElements(rows, nullptr);
    jint rowLen = env->GetArrayLength(rows);

    // Build column descriptor (terminated with LV_GRID_TEMPLATE_LAST)
    std::vector<lv_coord_t> colDsc(colLen + 1);
    for (int i = 0; i < colLen; i++) colDsc[i] = (lv_coord_t)cols[i];
    colDsc[colLen] = LV_GRID_TEMPLATE_LAST;

    std::vector<lv_coord_t> rowDsc(rowLen + 1);
    for (int i = 0; i < rowLen; i++) rowDsc[i] = (lv_coord_t)rowData[i];
    rowDsc[rowLen] = LV_GRID_TEMPLATE_LAST;

    env->ReleaseIntArrayElements(columns, cols, 0);
    env->ReleaseIntArrayElements(rows, rowData, 0);

    // Store persistently — LVGL holds a pointer to these
    grid_col_dscs.push_back(std::move(colDsc));
    grid_row_dscs.push_back(std::move(rowDsc));

    lv_obj_set_grid_dsc_array(obj,
        grid_col_dscs.back().data(),
        grid_row_dscs.back().data());
    lv_obj_set_style_pad_column(obj, padColumn, LV_PART_MAIN);
    lv_obj_set_style_pad_row(obj, padRow, LV_PART_MAIN);

}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetGridCell(JNIEnv *env, jobject thiz,
    jlong handle, jint colPos, jint rowPos, jint colSpan, jint rowSpan,
    jint colAlign, jint rowAlign)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    /* For non-STRETCH alignment, force SIZE_CONTENT so the widget
       sizes to its actual content instead of the parent's width.
       Callers with explicit sizes should re-set width/height after this. */
    if (colAlign != LV_GRID_ALIGN_STRETCH) {
        lv_obj_set_width(obj, LV_SIZE_CONTENT);
    }
    if (rowAlign != LV_GRID_ALIGN_STRETCH) {
        lv_obj_set_height(obj, LV_SIZE_CONTENT);
    }
    lv_obj_set_grid_cell(obj,
        (lv_grid_align_t)colAlign, colPos, colSpan,
        (lv_grid_align_t)rowAlign, rowPos, rowSpan);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetScrollbarOff(JNIEnv *env, jobject thiz,
    jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    /* scrollbar_mode: "off" — enable scrolling but hide the bar */
    lv_obj_add_flag(obj, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_scrollbar_mode(obj, LV_SCROLLBAR_MODE_OFF);
    lv_obj_set_scroll_dir(obj, LV_DIR_VER);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetScrollable(JNIEnv *env, jobject thiz,
    jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_add_flag(obj, LV_OBJ_FLAG_SCROLLABLE);
    lv_obj_set_scrollbar_mode(obj, LV_SCROLLBAR_MODE_ACTIVE); /* show only while scrolling */
    lv_obj_set_scroll_dir(obj, LV_DIR_VER);  /* vertical only */
    lv_obj_scroll_to(obj, 0, 0, LV_ANIM_OFF); /* ensure starts at origin */

    /* Android-style thin scrollbar: narrow, rounded, semi-transparent */
    lv_obj_set_style_width(obj, 3, LV_PART_SCROLLBAR);
    lv_obj_set_style_bg_opa(obj, LV_OPA_40, LV_PART_SCROLLBAR);
    lv_obj_set_style_bg_color(obj, lv_color_white(), LV_PART_SCROLLBAR);
    lv_obj_set_style_radius(obj, 2, LV_PART_SCROLLBAR);
    lv_obj_set_style_pad_right(obj, 2, LV_PART_SCROLLBAR);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetWidth(JNIEnv *env, jobject thiz,
    jlong handle, jint width)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    if (width == -1001) lv_obj_set_width(obj, LV_SIZE_CONTENT);
    else if (width <= -1 && width >= -1000) lv_obj_set_width(obj, lv_pct(-width));
    else lv_obj_set_width(obj, (lv_coord_t)width);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetHeight(JNIEnv *env, jobject thiz,
    jlong handle, jint height)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    if (height == -1001) lv_obj_set_height(obj, LV_SIZE_CONTENT);
    else if (height <= -1 && height >= -1000) lv_obj_set_height(obj, lv_pct(-height));
    else lv_obj_set_height(obj, (lv_coord_t)height);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetFlexGrow(JNIEnv *env, jobject thiz,
    jlong handle, jint grow)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_set_flex_grow(obj, (uint8_t)grow);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetClickable(JNIEnv *env, jobject thiz,
    jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_add_flag(obj, LV_OBJ_FLAG_CLICKABLE);
    lv_obj_set_style_bg_color(obj, lv_color_hex(0x2C2C2E), LV_PART_MAIN | LV_STATE_PRESSED);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetClickThrough(JNIEnv *env, jobject thiz,
    jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_clear_flag(obj, LV_OBJ_FLAG_CLICKABLE);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetPageNav(JNIEnv *env, jobject thiz,
    jlong handle, jstring pageId)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    auto it = page_map.find(id);
    if (obj && it != page_map.end()) {
        lv_obj_add_event_cb(obj, nav_click_cb, LV_EVENT_CLICKED, it->second);
    } else {
        __android_log_print(ANDROID_LOG_WARN, TAG, "Cannot bind navigation to missing page: %s", id);
    }

    env->ReleaseStringUTFChars(pageId, id);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetPageParent(JNIEnv *env, jobject thiz,
    jlong pageHandle, jstring pageId)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *page = (lv_obj_t *)(intptr_t)pageHandle;
    auto it = page_map.find(id);
    if (is_valid_page(page) && it != page_map.end()) {
        page_parents[page] = it->second;
    } else {
        __android_log_print(ANDROID_LOG_WARN, TAG, "Cannot bind page parent to missing page: %s", id);
    }

    env->ReleaseStringUTFChars(pageId, id);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetLongPressPageNav(JNIEnv *env, jobject thiz,
    jlong handle, jstring pageId)
{
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    auto it = page_map.find(id);
    if (obj && it != page_map.end()) {
        lv_obj_add_flag(obj, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_event_cb(obj, nav_long_press_cb, LV_EVENT_LONG_PRESSED, it->second);
    }

    env->ReleaseStringUTFChars(pageId, id);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetCubeNav(JNIEnv *env, jobject thiz,
    jlong handle, jstring entityId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    if (!eid) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        cube_nav_map[obj] = {eid};
        lv_obj_add_flag(obj, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_event_cb(obj, cube_nav_click_cb, LV_EVENT_CLICKED, nullptr);
    }

    env->ReleaseStringUTFChars(entityId, eid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetLightPopupAction(JNIEnv *env, jobject thiz,
    jlong handle, jstring entityId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    if (!eid) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        char *stored = strdup(eid);
        lv_obj_add_flag(obj, LV_OBJ_FLAG_CLICKABLE);
        lv_obj_add_event_cb(obj, light_popup_long_press_cb, LV_EVENT_LONG_PRESSED, stored);
    }
    env->ReleaseStringUTFChars(entityId, eid);
}

/* showLightPopup/hideLightPopup removed — popup UI is now native Android (BottomSheet) */

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetMediaSkipButton(JNIEnv *env, jobject thiz,
    jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_add_flag(obj, LV_OBJ_FLAG_CLICKABLE | LV_OBJ_FLAG_HIDDEN);
    lv_obj_add_event_cb(obj, skip_btn_click_cb, LV_EVENT_SHORT_CLICKED, nullptr);
    skip_buttons.push_back(obj);
}

/* ── Hasper config JNI methods ── */

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetConfigString(JNIEnv *env, jobject thiz,
    jstring key, jstring value)
{
    const char *k = env->GetStringUTFChars(key, nullptr);
    const char *v = env->GetStringUTFChars(value, nullptr);
    if (k && v) {
        config_strings[k] = v;
        __android_log_print(ANDROID_LOG_DEBUG, TAG, "Config: %s = %s", k, v);
    }
    if (k) env->ReleaseStringUTFChars(key, k);
    if (v) env->ReleaseStringUTFChars(value, v);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetConfigStringList(JNIEnv *env, jobject thiz,
    jstring key, jobjectArray values)
{
    const char *k = env->GetStringUTFChars(key, nullptr);
    if (!k) return;
    std::string keyStr = k;
    env->ReleaseStringUTFChars(key, k);

    std::vector<std::string> vec;
    int len = env->GetArrayLength(values);
    for (int i = 0; i < len; i++) {
        jstring js = (jstring)env->GetObjectArrayElement(values, i);
        const char *s = env->GetStringUTFChars(js, nullptr);
        if (s) {
            vec.push_back(s);
            env->ReleaseStringUTFChars(js, s);
        }
    }

    if (keyStr == "skip_targets") config_skip_targets = vec;
    else if (keyStr == "media_priority") config_media_priority = vec;
    else if (keyStr == "climate_sensors") config_climate_sensors = vec;

    __android_log_print(ANDROID_LOG_INFO, TAG, "Config list: %s = [%d items]", keyStr.c_str(), (int)vec.size());
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetCubeMapping(JNIEnv *env, jobject thiz,
    jint side, jstring room, jstring page)
{
    const char *r = env->GetStringUTFChars(room, nullptr);
    const char *p = env->GetStringUTFChars(page, nullptr);
    if (r && p) {
        cube_config_mapping[side] = {r, p};
        __android_log_print(ANDROID_LOG_DEBUG, TAG, "Cube mapping: side %d → %s (%s)", side, r, p);
    }
    if (r) env->ReleaseStringUTFChars(room, r);
    if (p) env->ReleaseStringUTFChars(page, p);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetServiceAction(JNIEnv *env, jobject thiz,
    jlong handle, jstring domain, jstring service, jstring entityId)
{
    const char *d = env->GetStringUTFChars(domain, nullptr);
    const char *s = env->GetStringUTFChars(service, nullptr);
    const char *e = env->GetStringUTFChars(entityId, nullptr);
    if (!d || !s || !e) {
        if (d) env->ReleaseStringUTFChars(domain, d);
        if (s) env->ReleaseStringUTFChars(service, s);
        if (e) env->ReleaseStringUTFChars(entityId, e);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        // Store action data as "domain|service|entity_id" — strdup for stable pointer
        std::string action_data = std::string(d) + "|" + s + "|" + e;
        char *stored = strdup(action_data.c_str());
        lv_obj_add_event_cb(obj, service_btn_click_cb, LV_EVENT_SHORT_CLICKED, stored);

        // Track for auto-binding
        last_action_widget = obj;

        // Auto-bind light/switch entities for button state tracking
        if (strcmp(s, "toggle") == 0 && strlen(e) > 0) {
            entity_button_map[e].push_back(obj);
        }
    }

    env->ReleaseStringUTFChars(domain, d);
    env->ReleaseStringUTFChars(service, s);
    env->ReleaseStringUTFChars(entityId, e);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetLongPressAction(JNIEnv *env, jobject thiz,
    jlong handle, jstring domain, jstring service, jstring entityId)
{
    const char *d = env->GetStringUTFChars(domain, nullptr);
    const char *s = env->GetStringUTFChars(service, nullptr);
    const char *e = env->GetStringUTFChars(entityId, nullptr);
    if (!d || !s || !e) {
        if (d) env->ReleaseStringUTFChars(domain, d);
        if (s) env->ReleaseStringUTFChars(service, s);
        if (e) env->ReleaseStringUTFChars(entityId, e);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        std::string action_data = std::string(d) + "|" + s + "|" + e;
        char *stored = strdup(action_data.c_str());
        lv_obj_add_event_cb(obj, service_long_press_cb, LV_EVENT_LONG_PRESSED, stored);
    }

    env->ReleaseStringUTFChars(domain, d);
    env->ReleaseStringUTFChars(service, s);
    env->ReleaseStringUTFChars(entityId, e);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetWidgetAction(JNIEnv *env, jobject thiz,
    jlong handle, jstring domain, jstring service, jstring entityId, jstring dataKey,
    jint widgetType)
{
    const char *d = env->GetStringUTFChars(domain, nullptr);
    const char *s = env->GetStringUTFChars(service, nullptr);
    const char *e = env->GetStringUTFChars(entityId, nullptr);
    const char *k = env->GetStringUTFChars(dataKey, nullptr);
    if (!d || !s || !e || !k) {
        if (d) env->ReleaseStringUTFChars(domain, d);
        if (s) env->ReleaseStringUTFChars(service, s);
        if (e) env->ReleaseStringUTFChars(entityId, e);
        if (k) env->ReleaseStringUTFChars(dataKey, k);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        widget_action_map[obj] = {d, s, e, k};
        // widgetType: 0=slider, 1=checkbox, 2=dropdown, 3=roller
        switch (widgetType) {
            case 0:
                lv_obj_add_event_cb(obj, slider_value_cb, LV_EVENT_VALUE_CHANGED, nullptr);
                break;
            case 1:
                lv_obj_add_event_cb(obj, checkbox_value_cb, LV_EVENT_VALUE_CHANGED, nullptr);
                break;
            case 2:
                lv_obj_add_event_cb(obj, dropdown_value_cb, LV_EVENT_VALUE_CHANGED, nullptr);
                break;
            case 3:
                lv_obj_add_event_cb(obj, roller_value_cb, LV_EVENT_VALUE_CHANGED, nullptr);
                break;
        }
    }

    env->ReleaseStringUTFChars(domain, d);
    env->ReleaseStringUTFChars(service, s);
    env->ReleaseStringUTFChars(entityId, e);
    env->ReleaseStringUTFChars(dataKey, k);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetWidgetId(JNIEnv *env, jobject thiz,
    jlong handle, jstring widgetId)
{
    const char *id = env->GetStringUTFChars(widgetId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (obj) {
        widget_id_map[id] = obj;
    }

    env->ReleaseStringUTFChars(widgetId, id);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityLabel(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) {
        entity_label_map[eid].push_back(it->second);
        widget_entities_map[it->second].push_back(eid);
        __android_log_print(ANDROID_LOG_DEBUG, TAG, "Bound entity %s → widget %s (now %zu entities)",
            eid, wid, widget_entities_map[it->second].size());
    } else {
        __android_log_print(ANDROID_LOG_WARN, TAG, "Widget %s not found for entity %s", wid, eid);
    }

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityValue(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) entity_value_map[eid].push_back(it->second);

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityButton(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    if (strlen(wid) > 0) {
        auto it = widget_id_map.find(wid);
        if (it != widget_id_map.end()) {
            entity_button_map[eid].push_back(it->second);
        }
    }
    // If widgetId is empty, the binding was already done by layoutSetServiceAction

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityIcon(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) {
        entity_icon_map[eid].push_back(it->second);
        icon_widget_entities_map[it->second].push_back(eid);
    }
    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityDot(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) {
        entity_dot_map[eid].push_back(it->second);
        dot_widget_entities_map[it->second].push_back(eid);
    }
    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutBindEntityActiveVisibility(JNIEnv *env, jobject thiz,
    jstring entityId, jstring widgetId)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!eid || !wid) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        return;
    }
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto widget = widget_id_map.find(wid);
    if (widget != widget_id_map.end()) {
        entity_visibility_map[eid].push_back(widget->second);
        visibility_widget_entities_map[widget->second].push_back(eid);
    }
    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetEntityTypeHint(JNIEnv *env, jobject thiz,
    jstring entityId, jstring typeHint)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *hint = env->GetStringUTFChars(typeHint, nullptr);
    if (!eid || !hint) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (hint) env->ReleaseStringUTFChars(typeHint, hint);
        return;
    }
    entity_type_hints[eid] = hint;
    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(typeHint, hint);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetWidgetFormat(JNIEnv *env, jobject thiz,
    jstring widgetId, jstring format)
{
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    const char *fmt = env->GetStringUTFChars(format, nullptr);
    if (!wid || !fmt) {
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        if (fmt) env->ReleaseStringUTFChars(format, fmt);
        return;
    }
    widget_format_hints[wid] = fmt;
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Format hint: %s → %s", wid, fmt);
    env->ReleaseStringUTFChars(widgetId, wid);
    env->ReleaseStringUTFChars(format, fmt);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetPadding(JNIEnv *env, jobject thiz,
    jlong handle, jint top, jint bottom, jint left, jint right)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_set_style_pad_top(obj, top, LV_PART_MAIN);
    lv_obj_set_style_pad_bottom(obj, bottom, LV_PART_MAIN);
    lv_obj_set_style_pad_left(obj, left, LV_PART_MAIN);
    lv_obj_set_style_pad_right(obj, right, LV_PART_MAIN);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetHidden(JNIEnv *env, jobject thiz, jlong handle)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    lv_obj_add_flag(obj, LV_OBJ_FLAG_HIDDEN);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutShowWidget(JNIEnv *env, jobject thiz, jstring widgetId)
{
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!wid) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end() && it->second) {
        lv_obj_clear_flag(it->second, LV_OBJ_FLAG_HIDDEN);
        /* Mark parent layout dirty so grid/flex repositions the now-visible child */
        lv_obj_t *parent = lv_obj_get_parent(it->second);
        if (parent) {
            lv_obj_mark_layout_as_dirty(parent);
        }
    }
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetTextAlign(JNIEnv *env, jobject thiz,
    jlong handle, jint align)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *obj = (lv_obj_t *)(intptr_t)handle;
    if (!obj) return;
    // 0=AUTO, 1=LEFT, 2=CENTER, 3=RIGHT
    lv_text_align_t ta = LV_TEXT_ALIGN_AUTO;
    if (align == 1) ta = LV_TEXT_ALIGN_LEFT;
    else if (align == 2) ta = LV_TEXT_ALIGN_CENTER;
    else if (align == 3) ta = LV_TEXT_ALIGN_RIGHT;
    lv_obj_set_style_text_align(obj, ta, LV_PART_MAIN);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutSetMediaDisplayName(JNIEnv *env, jobject thiz,
    jstring entityId, jstring displayName)
{
    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *name = env->GetStringUTFChars(displayName, nullptr);
    if (!eid || !name) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (name) env->ReleaseStringUTFChars(displayName, name);
        return;
    }
    media_display_names[eid] = name;
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Media display name: %s → %s", eid, name);
    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(displayName, name);
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutGetTopLayer(JNIEnv *env, jobject thiz)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *top = lv_layer_top();
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Top layer handle: %p", top);
    return reinterpret_cast<jlong>(top);
}

JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateBtnMatrix(JNIEnv *env, jobject thiz,
    jlong parentHandle, jobjectArray labels, jobjectArray actions,
    jint width, jint height, jint bgColor, jint bgOpa, jint align,
    jint itemBgColor, jint itemBgOpa, jint itemTextColor, jint itemFontSize)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) return 0;

    int labelCount = env->GetArrayLength(labels);
    int actionCount = env->GetArrayLength(actions);

    // Build the LVGL button map (null-terminated string array)
    // LVGL takes ownership of the content, so we use static storage
    static std::vector<std::string> label_storage;
    static std::vector<const char*> btn_map;
    label_storage.clear();
    btn_map.clear();

    for (int i = 0; i < labelCount; i++) {
        jstring js = (jstring)env->GetObjectArrayElement(labels, i);
        const char *s = env->GetStringUTFChars(js, nullptr);
        label_storage.push_back(s ? s : "");
        if (s) env->ReleaseStringUTFChars(js, s);
    }
    // Build map with newline separators between rows
    // Labels already include "\n" at row boundaries from Kotlin
    for (auto &s : label_storage) {
        btn_map.push_back(s.c_str());
    }
    btn_map.push_back(""); // null terminator for LVGL

    lv_obj_t *btnm = lv_btnmatrix_create(parent);
    lv_btnmatrix_set_map(btnm, btn_map.data());

    // Size
    auto decode_size = [](int val) -> lv_coord_t {
        if (val == -1001) return LV_SIZE_CONTENT;
        if (val <= -1 && val >= -1000) return lv_pct(-val);
        return (lv_coord_t)val;
    };
    if (width != 0) lv_obj_set_width(btnm, decode_size(width));
    if (height != 0) lv_obj_set_height(btnm, decode_size(height));
    if (align > 0) lv_obj_align(btnm, (lv_align_t)align, 0, 0);

    // Background style
    lv_obj_set_style_bg_color(btnm, lv_color_hex(bgColor), LV_PART_MAIN);
    lv_obj_set_style_bg_opa(btnm, (lv_opa_t)bgOpa, LV_PART_MAIN);
    lv_obj_set_style_border_width(btnm, 0, LV_PART_MAIN);
    lv_obj_set_style_pad_all(btnm, 2, LV_PART_MAIN);

    // Item (button) style
    lv_obj_set_style_bg_color(btnm, lv_color_hex(itemBgColor), LV_PART_ITEMS);
    lv_obj_set_style_bg_opa(btnm, (lv_opa_t)itemBgOpa, LV_PART_ITEMS);
    lv_obj_set_style_text_color(btnm, lv_color_hex(itemTextColor), LV_PART_ITEMS);
    lv_obj_set_style_border_width(btnm, 0, LV_PART_ITEMS);
    lv_obj_set_style_shadow_width(btnm, 0, LV_PART_ITEMS);
    if (itemFontSize != 0) {
        const lv_font_t *font = get_font(itemFontSize);
        if (font) lv_obj_set_style_text_font(btnm, font, LV_PART_ITEMS);
    }

    // Store actions
    std::vector<std::string> action_vec;
    for (int i = 0; i < actionCount; i++) {
        jstring js = (jstring)env->GetObjectArrayElement(actions, i);
        const char *s = env->GetStringUTFChars(js, nullptr);
        action_vec.push_back(s ? s : "");
        if (s) env->ReleaseStringUTFChars(js, s);
    }
    btnmatrix_actions[btnm] = std::move(action_vec);

    lv_obj_add_event_cb(btnm, btnmatrix_click_cb, LV_EVENT_VALUE_CHANGED, nullptr);

    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Created btnmatrix: %d buttons, %d actions",
        labelCount, actionCount);

    return reinterpret_cast<jlong>(btnm);
}

// ── Checkbox ──
JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateCheckbox(JNIEnv *env, jobject thiz,
    jlong parentHandle, jstring text, jint textColor, jboolean checked, jint align)
{
    const char *txt = env->GetStringUTFChars(text, nullptr);
    if (!txt) return 0;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) { env->ReleaseStringUTFChars(text, txt); return 0; }

    lv_obj_t *cb = lv_checkbox_create(parent);
    lv_checkbox_set_text(cb, txt);
    lv_obj_set_style_text_color(cb, lv_color_hex(textColor), LV_PART_MAIN);
    lv_obj_set_style_pad_column(cb, 8, LV_PART_MAIN);
    // Style the indicator (tick box)
    lv_obj_set_style_border_color(cb, lv_color_hex(0x888888), LV_PART_INDICATOR);
    lv_obj_set_style_border_width(cb, 2, LV_PART_INDICATOR);
    lv_obj_set_style_bg_color(cb, lv_color_hex(0x2196F3), LV_PART_INDICATOR | LV_STATE_CHECKED);
    if (checked) lv_obj_add_state(cb, LV_STATE_CHECKED);
    if (align > 0) lv_obj_align(cb, (lv_align_t)align, 0, 0);

    env->ReleaseStringUTFChars(text, txt);
    return reinterpret_cast<jlong>(cb);
}

// ── Slider ──
JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateSlider(JNIEnv *env, jobject thiz,
    jlong parentHandle, jint value, jint minValue, jint maxValue,
    jint width, jint height, jint indicatorColor, jint knobColor, jint align)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) return 0;

    lv_obj_t *slider = lv_slider_create(parent);
    lv_slider_set_range(slider, minValue, maxValue);
    lv_slider_set_value(slider, value, LV_ANIM_OFF);

    auto decode_size = [](int val) -> lv_coord_t {
        if (val == -1001) return LV_SIZE_CONTENT;
        if (val <= -1 && val >= -1000) return lv_pct(-val);
        return (lv_coord_t)val;
    };
    if (width != 0) lv_obj_set_width(slider, decode_size(width));
    if (height != 0) lv_obj_set_height(slider, decode_size(height));

    lv_obj_set_style_bg_color(slider, lv_color_hex(0x333333), LV_PART_MAIN);
    lv_obj_set_style_bg_color(slider, lv_color_hex(indicatorColor), LV_PART_INDICATOR);
    lv_obj_set_style_bg_color(slider, lv_color_hex(knobColor), LV_PART_KNOB);
    lv_obj_set_style_pad_all(slider, 3, LV_PART_KNOB);
    if (align > 0) lv_obj_align(slider, (lv_align_t)align, 0, 0);

    return reinterpret_cast<jlong>(slider);
}

// ── Bar (read-only progress bar) ──
JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateBar(JNIEnv *env, jobject thiz,
    jlong parentHandle, jint value, jint minValue, jint maxValue,
    jint width, jint height, jint bgColor, jint bgOpa, jint indicatorColor,
    jint align, jint x, jint y)
{
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) return 0;

    lv_obj_t *bar = lv_bar_create(parent);
    lv_bar_set_range(bar, minValue, maxValue);
    lv_bar_set_value(bar, value, LV_ANIM_OFF);

    auto decode_size = [](int val) -> lv_coord_t {
        if (val == -1001) return LV_SIZE_CONTENT;
        if (val <= -1 && val >= -1000) return lv_pct(-val);
        return (lv_coord_t)val;
    };
    if (width != 0) lv_obj_set_width(bar, decode_size(width));
    if (height != 0) lv_obj_set_height(bar, decode_size(height));
    if (x != 0 || y != 0) lv_obj_set_pos(bar, x, y);

    lv_obj_set_style_bg_color(bar, lv_color_hex(bgColor), LV_PART_MAIN);
    lv_obj_set_style_bg_opa(bar, (lv_opa_t)bgOpa, LV_PART_MAIN);
    lv_obj_set_style_bg_color(bar, lv_color_hex(indicatorColor), LV_PART_INDICATOR);
    if (align > 0) lv_obj_align(bar, (lv_align_t)align, 0, 0);

    return reinterpret_cast<jlong>(bar);
}

// ── Dropdown ──
JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateDropdown(JNIEnv *env, jobject thiz,
    jlong parentHandle, jstring options, jint width, jint textColor, jint bgColor,
    jint align, jint fontSize)
{
    const char *opts = env->GetStringUTFChars(options, nullptr);
    if (!opts) return 0;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) { env->ReleaseStringUTFChars(options, opts); return 0; }

    lv_obj_t *dd = lv_dropdown_create(parent);
    lv_dropdown_set_options(dd, opts);

    auto decode_size = [](int val) -> lv_coord_t {
        if (val == -1001) return LV_SIZE_CONTENT;
        if (val <= -1 && val >= -1000) return lv_pct(-val);
        return (lv_coord_t)val;
    };
    if (width != 0) lv_obj_set_width(dd, decode_size(width));

    lv_obj_set_style_text_color(dd, lv_color_hex(textColor), LV_PART_MAIN);
    lv_obj_set_style_bg_color(dd, lv_color_hex(bgColor), LV_PART_MAIN);
    lv_obj_set_style_border_color(dd, lv_color_hex(0x555555), LV_PART_MAIN);
    lv_obj_set_style_border_width(dd, 1, LV_PART_MAIN);
    lv_obj_set_style_pad_all(dd, 5, LV_PART_MAIN);
    if (fontSize > 0) {
        const lv_font_t *font = get_font(fontSize);
        if (font) {
            lv_obj_set_style_text_font(dd, font, LV_PART_MAIN);
            // Indicator (arrow) needs Montserrat for LV_SYMBOL_DOWN glyph
            lv_obj_set_style_text_font(dd, &lv_font_montserrat_14, LV_PART_INDICATOR);
        }
    }
    if (align > 0) lv_obj_align(dd, (lv_align_t)align, 0, 0);

    // Style the dropdown list popup
    lv_obj_t *list = lv_dropdown_get_list(dd);
    if (list) {
        lv_obj_set_style_text_color(list, lv_color_hex(textColor), LV_PART_MAIN);
        lv_obj_set_style_bg_color(list, lv_color_hex(0x1C1C1E), LV_PART_MAIN);
        lv_obj_set_style_bg_color(list, lv_color_hex(0x2196F3), LV_PART_SELECTED | LV_STATE_CHECKED);
        if (fontSize > 0) {
            const lv_font_t *font = get_font(fontSize);
            if (font) lv_obj_set_style_text_font(list, font, LV_PART_MAIN);
        }
    }

    env->ReleaseStringUTFChars(options, opts);
    return reinterpret_cast<jlong>(dd);
}

// ── Roller ──
JNIEXPORT jlong JNICALL
Java_se_petersson_hasper_NativeBridge_layoutCreateRoller(JNIEnv *env, jobject thiz,
    jlong parentHandle, jstring options, jint visibleRows, jint textColor, jint align)
{
    const char *opts = env->GetStringUTFChars(options, nullptr);
    if (!opts) return 0;

    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_obj_t *parent = (lv_obj_t *)(intptr_t)parentHandle;
    if (!parent) { env->ReleaseStringUTFChars(options, opts); return 0; }

    lv_obj_t *roller = lv_roller_create(parent);
    lv_roller_set_options(roller, opts, LV_ROLLER_MODE_NORMAL);
    lv_roller_set_visible_row_count(roller, visibleRows > 0 ? visibleRows : 3);

    lv_obj_set_style_text_color(roller, lv_color_hex(textColor), LV_PART_MAIN);
    lv_obj_set_style_bg_color(roller, lv_color_hex(0x1C1C1E), LV_PART_MAIN);
    lv_obj_set_style_text_color(roller, lv_color_hex(0xFFFFFF), LV_PART_SELECTED);
    lv_obj_set_style_bg_color(roller, lv_color_hex(0x2196F3), LV_PART_SELECTED);
    if (align > 0) lv_obj_align(roller, (lv_align_t)align, 0, 0);

    env->ReleaseStringUTFChars(options, opts);
    return reinterpret_cast<jlong>(roller);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutMarkAutoShow(JNIEnv *env, jobject thiz,
    jstring widgetId)
{
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!wid) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end() && it->second) {
        auto_show_eligible.insert(it->second);
    }
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_layoutFinalize(JNIEnv *env, jobject thiz,
    jstring homePageId)
{
    const char *id = env->GetStringUTFChars(homePageId, nullptr);
    if (!id) return;

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    auto it = page_map.find(id);
    if (it != page_map.end()) {
        home_page = it->second;
        current_page = home_page;
        lv_scr_load(home_page);
    } else if (!page_map.empty()) {
        /* Requested home page not found — fall back to first page */
        home_page = page_map.begin()->second;
        current_page = home_page;
        lv_scr_load(home_page);
        __android_log_print(ANDROID_LOG_WARN, TAG,
            "Home page '%s' not found, falling back to '%s'",
            id, page_map.begin()->first.c_str());
    } else {
        __android_log_print(ANDROID_LOG_ERROR, TAG,
            "No pages created — cannot finalize layout");
    }

    /* Clean up temporary blank screen from resetLayout */
    if (temp_blank_screen) {
        lv_obj_del(temp_blank_screen);
        temp_blank_screen = nullptr;
    }

    /* Resolve widget format hints: string ID → lv_obj_t* */
    for (auto &pair : widget_format_hints) {
        auto wit = widget_id_map.find(pair.first);
        if (wit != widget_id_map.end()) {
            widget_ptr_format_map[wit->second] = pair.second;
            if (pair.second.find("cube") != std::string::npos) {
                __android_log_print(ANDROID_LOG_INFO, TAG,
                    "Cube format resolved: %s → ptr=%p fmt=%s",
                    pair.first.c_str(), (void*)wit->second, pair.second.c_str());
            }
        } else if (pair.second.find("cube") != std::string::npos) {
            __android_log_print(ANDROID_LOG_WARN, TAG,
                "Cube format NOT resolved (no widget): %s → %s",
                pair.first.c_str(), pair.second.c_str());
        }
    }

    __android_log_print(ANDROID_LOG_INFO, TAG,
        "Layout finalized: %zu pages, %zu widgets, %zu label bindings, %zu button bindings, %zu format hints",
        page_map.size(), widget_id_map.size(), entity_label_map.size(), entity_button_map.size(), widget_ptr_format_map.size());

    env->ReleaseStringUTFChars(homePageId, id);
}

/* ═══════════ Existing Runtime JNI Methods ═══════════ */

JNIEXPORT jboolean JNICALL
Java_se_petersson_hasper_NativeBridge_timerHandler(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    uint32_t ms = lv_timer_handler();
    return ms > 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_flushToBitmap(JNIEnv *env, jobject thiz, jobject bitmap) {
    if (!lvgl_initialized) return;

    void *pixels;
    int ret = AndroidBitmap_lockPixels(env, bitmap, &pixels);
    if (ret != 0) return;

    int w = lv_android_disp_get_width();
    int h = lv_android_disp_get_height();
    uint32_t *src = lv_android_disp_get_buf();
    memcpy(pixels, src, w * h * sizeof(uint32_t));

    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_touchEvent(JNIEnv *env, jobject thiz, jint x, jint y, jboolean pressed) {
    if (!lvgl_initialized) return;
    lv_android_indev_set_touch(x, y, pressed);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_updateStatusText(JNIEnv *env, jobject thiz, jstring status) {
    if (!lvgl_initialized) return;
    auto it = widget_id_map.find("lbl_status");
    if (it == widget_id_map.end()) {
        /* No status label in layout — that's OK */
        return;
    }
    const char *str = env->GetStringUTFChars(status, nullptr);
    if (str) {
        std::lock_guard<std::mutex> lock(lvgl_mutex);
        lv_label_set_text(it->second, str);
        if (strstr(str, "Connected") && !strstr(str, "Dis")) {
            lv_obj_set_style_text_color(it->second, lv_color_hex(0x34C759), LV_PART_MAIN);
        } else if (strstr(str, "Error") || strstr(str, "failed")) {
            lv_obj_set_style_text_color(it->second, lv_color_hex(0xFF3B30), LV_PART_MAIN);
        } else {
            lv_obj_set_style_text_color(it->second, lv_color_hex(0x8E8E93), LV_PART_MAIN);
        }
        env->ReleaseStringUTFChars(status, str);
    }
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_updateWidgetText(JNIEnv *env, jobject thiz,
    jstring widgetId, jstring text)
{
    if (!lvgl_initialized) return;
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    const char *str = env->GetStringUTFChars(text, nullptr);
    if (!wid || !str) {
        if (wid) env->ReleaseStringUTFChars(widgetId, wid);
        if (str) env->ReleaseStringUTFChars(text, str);
        return;
    }
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) {
        lv_label_set_text(it->second, str);
    }
    env->ReleaseStringUTFChars(widgetId, wid);
    env->ReleaseStringUTFChars(text, str);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_updateWidgetValue(JNIEnv *env, jobject thiz,
    jstring widgetId, jint value)
{
    if (!lvgl_initialized) return;
    const char *wid = env->GetStringUTFChars(widgetId, nullptr);
    if (!wid) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = widget_id_map.find(wid);
    if (it != widget_id_map.end()) {
        lv_obj_t *obj = it->second;
        const lv_obj_class_t *cls = lv_obj_get_class(obj);
        if (cls == &lv_bar_class) {
            lv_bar_set_value(obj, value, LV_ANIM_ON);
        } else if (cls == &lv_slider_class) {
            lv_slider_set_value(obj, value, LV_ANIM_ON);
        } else if (cls == &lv_arc_class) {
            lv_arc_set_value(obj, value);
        }
    }
    env->ReleaseStringUTFChars(widgetId, wid);
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_updateEntityState(JNIEnv *env, jobject thiz, jstring entityId, jstring state) {
    if (!lvgl_initialized) return;

    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *val = env->GetStringUTFChars(state, nullptr);
    if (!eid || !val) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (val) env->ReleaseStringUTFChars(state, val);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    /* Update cache */
    entity_state_cache[eid] = val;

    auto value_it = entity_value_map.find(eid);
    if (value_it != entity_value_map.end()) {
        updating_entity_value = true;
        int numeric_value = atoi(val);
        for (lv_obj_t *obj : value_it->second) {
            if (!obj) continue;
            const lv_obj_class_t *cls = lv_obj_get_class(obj);
            if (cls == &lv_slider_class) lv_slider_set_value(obj, numeric_value, LV_ANIM_OFF);
            else if (cls == &lv_bar_class) lv_bar_set_value(obj, numeric_value, LV_ANIM_OFF);
            else if (cls == &lv_arc_class) lv_arc_set_value(obj, numeric_value);
        }
        updating_entity_value = false;
    }

    /* Clear rich display text when media player stops playing/paused/on */
    if (strcmp(val, "playing") != 0 && strcmp(val, "paused") != 0 && strcmp(val, "on") != 0) {
        entity_display_text.erase(eid);
    }

    /* Update ALL labels mapped to this entity */
    auto it = entity_label_map.find(eid);
    if (it != entity_label_map.end()) {
        for (lv_obj_t *label : it->second) {
            if (!label) continue;
            auto_show_if_hidden(label);
            /* Check if this label has multiple entities bound */
            auto we_it = widget_entities_map.find(label);
            if (we_it != widget_entities_map.end() && we_it->second.size() > 1) {
                /* Multi-entity label: format all values from cache */
                format_multi_entity_label(label, we_it->second);
            } else {
                /* Single-entity label: use format hint if available, else type hint, else entity_id patterns */
                char buf[1024];
                bool formatted = false;

                /* Check for format hint extracted from lambda */
                auto fmt_it = widget_ptr_format_map.find(label);
                if (fmt_it != widget_ptr_format_map.end()) {
                    const std::string &fmt = fmt_it->second;
                    if (fmt == "timestamp_compact" || fmt.rfind("timestamp_named|", 0) == 0) {
                        int diff = -1;
                        long epoch = atol(val);
                        if (epoch > 1000000000L) {
                            diff = (int)(time(nullptr) - (time_t)epoch);
                        } else {
                            struct tm tm = {};
                            bool parsed = sscanf(val, "%d-%d-%dT%d:%d:%d",
                                &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                            if (!parsed) parsed = sscanf(val, "%d-%d-%d %d:%d:%d",
                                &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                            if (parsed) {
                                tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
                                diff = (int)(time(nullptr) - timegm(&tm));
                            }
                        }
                        char relative[128];
                        if (diff < 0) snprintf(relative, sizeof(relative), "%s", val);
                        else if (diff < 60) snprintf(relative, sizeof(relative), "%ds", diff);
                        else if (diff < 3600) snprintf(relative, sizeof(relative), "%dm", diff / 60);
                        else if (diff < 86400) snprintf(relative, sizeof(relative), "%dh", diff / 3600);
                        else snprintf(relative, sizeof(relative), "%dd", diff / 86400);
                        if (fmt.rfind("timestamp_named|", 0) == 0) {
                            std::string name = fmt.substr(strlen("timestamp_named|"));
                            snprintf(buf, sizeof(buf), "%s: %s", name.c_str(), relative);
                        } else {
                            snprintf(buf, sizeof(buf), "%s", relative);
                        }
                        formatted = true;
                    } else if (fmt.rfind("state_named|", 0) == 0) {
                        std::string name = fmt.substr(strlen("state_named|"));
                        std::string state = val;
                        if (state == "off") state = cfg("ds.climate_off", cfg("ds.off", "Off"));
                        else if (state == "open") state = cfg("ds.door_open", "Open");
                        else if (state == "closed") state = cfg("ds.door_closed", "Closed");
                        else if (state == "heat") state = cfg("ds.heating", "Heat");
                        snprintf(buf, sizeof(buf), "%s · %s", name.c_str(), state.c_str());
                        formatted = true;
                    } else if (fmt.rfind("media_named_room|", 0) == 0) {
                        std::string room = fmt.substr(strlen("media_named_room|"));
                        std::string media = format_named_media(eid, val);
                        snprintf(buf, sizeof(buf), "%s · %s", room.c_str(), media.c_str());
                        formatted = true;
                    } else if (fmt == "media_named") {
                        snprintf(buf, sizeof(buf), "%s", format_named_media(eid, val).c_str());
                        formatted = true;
                    }
                    /* Cube format hints: map side number to dice icon or room name */
                    else if (fmt == "cube_icon" || fmt == "cube_room") {
                        int side = atoi(val);
                        __android_log_print(ANDROID_LOG_DEBUG, TAG,
                            "Cube update: fmt=%s val=%s side=%d", fmt.c_str(), val, side);
                        auto cm = cube_config_mapping.find(side);
                        if (cm != cube_config_mapping.end()) {
                            if (fmt == "cube_icon" && side >= 1 && side <= 6)
                                snprintf(buf, sizeof(buf), "%s", cube_dice_icons[side - 1]);
                            else
                                snprintf(buf, sizeof(buf), "%s", cm->second.first.c_str());
                        } else {
                            snprintf(buf, sizeof(buf), "-");
                        }
                        formatted = true;
                    }
                    /* Conditional format: "cond:THRESHOLD|activeFormat|fallbackText" */
                    else if (fmt.compare(0, 5, "cond:") == 0) {
                        /* Parse: threshold, active format, fallback text */
                        size_t p1 = fmt.find('|', 5);
                        size_t p2 = fmt.find('|', p1 + 1);
                        if (p1 != std::string::npos && p2 != std::string::npos) {
                            double threshold = atof(fmt.substr(5, p1 - 5).c_str());
                            std::string active_fmt = fmt.substr(p1 + 1, p2 - p1 - 1);
                            std::string fallback = fmt.substr(p2 + 1);
                            double v = atof(val);
                            if (v > threshold)
                                snprintf(buf, sizeof(buf), active_fmt.c_str(), v);
                            else
                                snprintf(buf, sizeof(buf), "%s", fallback.c_str());
                        } else {
                            snprintf(buf, sizeof(buf), "%s", val);
                        }
                        formatted = true;
                    }
                    /* Check if format contains %s (string/timestamp) or %f/%d (numeric) */
                    else if (fmt.find("%s") != std::string::npos) {
                        /* Plain "%s" passthrough with a rich type hint → skip, use type-based formatting */
                        auto hint_it = entity_type_hints.find(eid);
                        std::string type = (hint_it != entity_type_hints.end()) ? hint_it->second : "";
                        if (fmt == "%s" && !type.empty() && type != "pax_state") {
                            /* Let the type hint handler below format this */
                        } else if (type == "timestamp") {
                            char rel[32] = "";
                            int diff = -1;
                            /* Try unix epoch first (pure number) */
                            long epoch = atol(val);
                            if (epoch > 1000000000L) {
                                diff = (int)(time(nullptr) - (time_t)epoch);
                            } else {
                                /* Try ISO timestamp */
                                struct tm tm = {};
                                bool parsed = sscanf(val, "%d-%d-%dT%d:%d:%d",
                                    &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                    &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                                if (!parsed) parsed = sscanf(val, "%d-%d-%d %d:%d:%d",
                                    &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                    &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                                if (parsed) {
                                    tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
                                    diff = (int)(time(nullptr) - timegm(&tm));
                                }
                            }
                            if (diff >= 0) {
                                    std::string a = cfg("ds.ago_suffix", "ago");
                                if (diff < 60) snprintf(rel, sizeof(rel), "%ds %s", diff, a.c_str());
                                else if (diff < 3600) snprintf(rel, sizeof(rel), "%dm %s", diff / 60, a.c_str());
                                else if (diff < 86400) snprintf(rel, sizeof(rel), "%dh %s", diff / 3600, a.c_str());
                                else snprintf(rel, sizeof(rel), "%dd %s", diff / 86400, a.c_str());
                            } else {
                                snprintf(rel, sizeof(rel), "%s", val);
                            }
                            snprintf(buf, sizeof(buf), fmt.c_str(), rel);
                            formatted = true;
                        } else {
                            snprintf(buf, sizeof(buf), fmt.c_str(), val);
                            formatted = true;
                        }
                    } else {
                        /* Numeric format: "%.1f°", "%.0f W", etc. */
                        snprintf(buf, sizeof(buf), fmt.c_str(), atof(val));
                        formatted = true;
                    }
                }

                if (!formatted) {
                    /* Fallback: type hints and entity_id pattern matching
                       (covers labels whose lambda format couldn't be extracted) */
                    auto hint_it = entity_type_hints.find(eid);
                    std::string type = (hint_it != entity_type_hints.end()) ? hint_it->second : "";

                    if (type == "temperature") {
                        snprintf(buf, sizeof(buf), "%.1f\xC2\xB0", atof(val));
                    } else if (type == "humidity") {
                        snprintf(buf, sizeof(buf), "%.0f%%", atof(val));
                    } else if (type == "power") {
                        snprintf(buf, sizeof(buf), "%.0f W", atof(val));
                    } else if (type == "energy") {
                        snprintf(buf, sizeof(buf), "%.1f kWh", atof(val));
                    } else if (type == "timestamp") {
                        /* Parse timestamp → relative time (unix epoch or ISO) */
                        int diff = -1;
                        long epoch = atol(val);
                        if (epoch > 1000000000L) {
                            diff = (int)(time(nullptr) - (time_t)epoch);
                        } else {
                            struct tm tm = {};
                            bool parsed = sscanf(val, "%d-%d-%dT%d:%d:%d",
                                &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                            if (!parsed) parsed = sscanf(val, "%d-%d-%d %d:%d:%d",
                                &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                                &tm.tm_hour, &tm.tm_min, &tm.tm_sec) >= 6;
                            if (parsed) {
                                tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
                                diff = (int)(time(nullptr) - timegm(&tm));
                            }
                        }
                        if (diff >= 0) {
                            if (diff < 0) diff = 0;
                            std::string a = cfg("ds.ago_suffix", "ago");
                            if (diff < 60) snprintf(buf, sizeof(buf), "%ds %s", diff, a.c_str());
                            else if (diff < 3600) snprintf(buf, sizeof(buf), "%dm %s", diff / 60, a.c_str());
                            else if (diff < 86400) snprintf(buf, sizeof(buf), "%dh %s", diff / 3600, a.c_str());
                            else snprintf(buf, sizeof(buf), "%dd %s", diff / 86400, a.c_str());
                        } else {
                            snprintf(buf, sizeof(buf), "%s", val);
                        }
                    } else if (type == "smoke") {
                        if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.smoke_alarm", "ALARM!").c_str());
                        else snprintf(buf, sizeof(buf), "%s", cfg("ds.smoke_ok", "OK").c_str());
                    } else if (type == "alarm") {
                        if (strcmp(val, "disarmed") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_disarmed", "Disarmed").c_str());
                        else if (strcmp(val, "armed_away") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_armed", "Armed").c_str());
                        else if (strcmp(val, "armed_home") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_home", "Home").c_str());
                        else if (strcmp(val, "armed_night") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_night", "Night").c_str());
                        else if (strcmp(val, "arming") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_arming", "Arming...").c_str());
                        else if (strcmp(val, "pending") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_pending", "Pending").c_str());
                        else if (strcmp(val, "triggered") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.alarm_triggered", "TRIGGERED!").c_str());
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else if (type == "media_player") {
                        /* Media detail label: prefer rich display text, then display name, then static */
                        auto dt = entity_display_text.find(eid);
                        auto dn = media_display_names.find(eid);
                        if (strcmp(val, "playing") == 0 || strcmp(val, "on") == 0) {
                            if (dt != entity_display_text.end() && !dt->second.empty())
                                snprintf(buf, sizeof(buf), "%s", dt->second.c_str());
                            else if (dn != media_display_names.end())
                                snprintf(buf, sizeof(buf), "%s", dn->second.c_str());
                            else
                                snprintf(buf, sizeof(buf), "%s", cfg("ds.playing", "Playing").c_str());
                        } else if (strcmp(val, "paused") == 0) {
                            if (dt != entity_display_text.end() && !dt->second.empty())
                                snprintf(buf, sizeof(buf), "%s", dt->second.c_str());
                            else
                                snprintf(buf, sizeof(buf), "%s", cfg("ds.paused", "Paused").c_str());
                        } else if (strcmp(val, "idle") == 0 || strcmp(val, "standby") == 0) {
                            snprintf(buf, sizeof(buf), "%s", cfg("ds.idle", "Idle").c_str());
                        } else if (strcmp(val, "off") == 0) {
                            snprintf(buf, sizeof(buf), "%s", cfg("ds.off", "Off").c_str());
                        } else if (strcmp(val, "unavailable") == 0) {
                            snprintf(buf, sizeof(buf), "%s", cfg("ds.unavailable", "unavailable").c_str());
                        } else {
                            snprintf(buf, sizeof(buf), "%s", val);
                        }
                    } else if (type == "climate") {
                        if (strcmp(val, "off") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_off", "Off").c_str());
                        else if (strcmp(val, "heat") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_heat", "Heat").c_str());
                        else if (strcmp(val, "cool") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_cool", "Cool").c_str());
                        else if (strcmp(val, "heat_cool") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_auto", "Auto").c_str());
                        else if (strcmp(val, "auto") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_auto", "Auto").c_str());
                        else if (strcmp(val, "dry") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_dry", "Dry").c_str());
                        else if (strcmp(val, "fan_only") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.climate_fan_only", "Fan").c_str());
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else if (type == "door" || type == "garage_door") {
                        if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.door_open", "Open").c_str());
                        else if (strcmp(val, "off") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.door_closed", "Closed").c_str());
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else if (strncmp(eid, "binary_sensor.", 14) == 0) {
                        if (strcmp(val, "off") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.door_closed", "Closed").c_str());
                        else if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "%s", cfg("ds.door_open", "Open").c_str());
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else {
                        snprintf(buf, sizeof(buf), "%s", val);
                    }
                }
                lv_label_set_text(label, buf);
                if (fmt_it != widget_ptr_format_map.end() &&
                    (fmt_it->second == "media_named" || fmt_it->second.rfind("media_named_room|", 0) == 0)) {
                    update_media_label_color(label, {eid});
                }
            }
        }
    }

    /* Update ALL button stylings mapped to this entity */
    auto btn_it = entity_button_map.find(eid);
    if (btn_it != entity_button_map.end()) {
        bool is_on = (strcmp(val, "on") == 0);
        for (lv_obj_t *btn : btn_it->second) {
            if (!btn) continue;
            auto_show_if_hidden(btn);
            style_light_button(btn, is_on);
        }
    }

    /* Update icon colors (room tile icons light up when any room light is on) */
    update_icon_colors(eid);

    /* Update dot colors (media/presence indicators on room tiles) */
    update_dot_colors(eid);
    update_active_visibility(eid);

    /* Update light/climate summaries — always run to guard against stray parser bindings */
    update_lights_summary();
    update_climate_summary();

    /* Show/hide skip buttons when any skip target state changes */
    if (!skip_buttons.empty() && !config_skip_targets.empty()) {
        bool is_skip_target = false;
        for (auto &t : config_skip_targets) {
            if (t == eid) { is_skip_target = true; break; }
        }
        if (is_skip_target) {
            bool show = false;
            for (auto &t : config_skip_targets) {
                auto it = entity_state_cache.find(t);
                if (it != entity_state_cache.end() && it->second == "playing") { show = true; break; }
            }
            for (auto *btn : skip_buttons) {
                if (show) lv_obj_clear_flag(btn, LV_OBJ_FLAG_HIDDEN);
                else      lv_obj_add_flag(btn, LV_OBJ_FLAG_HIDDEN);
            }
        }
    }

    /* Update lbl_media and lbl_home_np from HA now_playing_summary sensor (single source of truth) */
    {
        std::string np_sensor = cfg("ss.now_playing", "sensor.now_playing_summary");
        if (np_sensor == eid) {
            std::string summary = (val && strcmp(val, "unknown") != 0 && strcmp(val, "") != 0) ? val : "";
            int media_btn_limit = cfg_int("trunc.media_button", 22);
            int banner_limit = cfg_int("trunc.home_banner", 55);

            auto media_it = widget_id_map.find("lbl_media");
            if (media_it != widget_id_map.end()) {
                if (summary.empty()) {
                    lv_label_set_text(media_it->second, "");
                } else {
                    std::string t = summary;
                    if ((int)t.length() > media_btn_limit) {
                        size_t c = media_btn_limit - 3;
                        while (c > 0 && (t[c] & 0xC0) == 0x80) c--;
                        t = t.substr(0, c) + "...";
                    }
                    lv_label_set_text(media_it->second, t.c_str());
                }
            }

            auto np_it = widget_id_map.find("lbl_home_np");
            if (np_it != widget_id_map.end()) {
                if (summary.empty()) {
                    lv_label_set_text(np_it->second, "");
                } else {
                    std::string t = summary;
                    if ((int)t.length() > banner_limit) {
                        size_t c = banner_limit - 3;
                        while (c > 0 && (t[c] & 0xC0) == 0x80) c--;
                        t = t.substr(0, c) + "...";
                    }
                    lv_label_set_text(np_it->second, ("\xEF\x80\x81 " + t).c_str());
                }
            }
        }
    }

    /* Update lbl_lights from HA lights_summary sensor */
    {
        std::string ls_sensor = cfg("ss.lights", "sensor.lights_summary");
        if (ls_sensor == eid) {
            std::string text = (val && strcmp(val, "unknown") != 0 && strcmp(val, "") != 0) ? val : "...";
            auto it = widget_id_map.find("lbl_lights");
            if (it != widget_id_map.end()) {
                lv_label_set_text(it->second, text.c_str());
            }
        }
    }

    /* Update lbl_climate from HA climate_summary sensor */
    {
        std::string cs_sensor = cfg("ss.climate", "sensor.climate_summary");
        if (cs_sensor == eid) {
            std::string text = (val && strcmp(val, "unknown") != 0 && strcmp(val, "") != 0) ? val : "...";
            auto it = widget_id_map.find("lbl_climate");
            if (it != widget_id_map.end()) {
                lv_label_set_text(it->second, text.c_str());
            }
        }
    }

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(state, val);
}

/* Update rich display text for media players (app name + title) */
JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_updateEntityDisplayText(JNIEnv *env, jobject thiz,
    jstring entityId, jstring displayText) {
    if (!lvgl_initialized) return;

    const char *eid = env->GetStringUTFChars(entityId, nullptr);
    const char *txt = env->GetStringUTFChars(displayText, nullptr);
    if (!eid || !txt) {
        if (eid) env->ReleaseStringUTFChars(entityId, eid);
        if (txt) env->ReleaseStringUTFChars(displayText, txt);
        return;
    }

    std::lock_guard<std::mutex> lock(lvgl_mutex);

    entity_display_text[eid] = txt;

    /* Re-format labels bound to this entity so they pick up the rich text */
    auto it = entity_label_map.find(eid);
    if (it != entity_label_map.end()) {
        for (lv_obj_t *label : it->second) {
            if (!label) continue;
            auto we_it = widget_entities_map.find(label);
            if (we_it != widget_entities_map.end() && we_it->second.size() > 1) {
                format_multi_entity_label(label, we_it->second);
            } else {
                /* Single-entity media label: check state is playing/paused */
                auto sit = entity_state_cache.find(eid);
                if (sit != entity_state_cache.end() &&
                    (sit->second == "playing" || sit->second == "paused")) {
                    lv_label_set_text(label, txt);
                }
            }
        }
    }

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(displayText, txt);
}

/* Poll for queued actions from LVGL button clicks */
JNIEXPORT jstring JNICALL
Java_se_petersson_hasper_NativeBridge_pollAction(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(action_mutex);
    if (action_queue.empty()) return nullptr;

    Action a = action_queue.front();
    action_queue.pop();

    /* Format: "type|entity_id|domain|service|data" */
    std::string result = a.type + "|" + a.entity_id + "|" + a.domain + "|" + a.service + "|" + a.data;
    return env->NewStringUTF(result.c_str());
}

/* Navigate back — returns true if went back, false if already on home */
JNIEXPORT jboolean JNICALL
Java_se_petersson_hasper_NativeBridge_navigateBack(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized || !home_page) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    /* Check both our tracker and LVGL's actual active screen */
    lv_obj_t *active = lv_scr_act();
    if ((current_page == home_page || current_page == nullptr) &&
        (active == home_page || active == nullptr)) {
        return JNI_FALSE;  // already on home — let Android handle back
    }
    lv_obj_t *page = is_valid_page(active) ? active : current_page;
    auto parent = page_parents.find(page);
    lv_obj_t *target = parent != page_parents.end() ? parent->second : home_page;
    __android_log_print(ANDROID_LOG_DEBUG, TAG, "Back navigation from %s to %s", page_id(page), page_id(target));
    show_page_back(target);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_se_petersson_hasper_NativeBridge_isInteractiveWidgetPressed(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_indev_t *indev = lv_indev_get_act();
    if (!indev) indev = lv_indev_get_next(nullptr);
    if (!indev || indev->proc.types.pointer.act_obj == nullptr) return JNI_FALSE;
    lv_obj_t *obj = indev->proc.types.pointer.act_obj;
    // Check if the pressed object is a slider, arc, roller, dropdown, or checkbox
    const lv_obj_class_t *cls = lv_obj_get_class(obj);
    if (cls == &lv_slider_class || cls == &lv_arc_class ||
        cls == &lv_roller_class || cls == &lv_dropdown_class ||
        cls == &lv_checkbox_class || cls == &lv_bar_class) {
        return JNI_TRUE;
    }
    // Also check if this widget has an action bound
    if (widget_action_map.count(obj) > 0) return JNI_TRUE;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_navigateNext(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    show_next_page();
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_navigatePrev(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    show_prev_page();
}

JNIEXPORT jboolean JNICALL
Java_se_petersson_hasper_NativeBridge_layoutShowPage(JNIEnv *env, jobject thiz, jstring pageId) {
    if (!lvgl_initialized || !pageId) return JNI_FALSE;
    const char *id = env->GetStringUTFChars(pageId, nullptr);
    if (!id) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    auto it = page_map.find(id);
    const bool found = it != page_map.end();
    if (found) show_page(it->second);
    env->ReleaseStringUTFChars(pageId, id);
    return found ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_destroy(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    lv_anim_del_all();
    lv_disp_t *disp = lv_disp_get_default();
    if (disp) disp->scr_to_load = NULL;
    entity_label_map.clear();
    entity_button_map.clear();
    entity_icon_map.clear();
    entity_value_map.clear();
    entity_dot_map.clear();
    entity_visibility_map.clear();
    widget_entities_map.clear();
    icon_widget_entities_map.clear();
    dot_widget_entities_map.clear();
    visibility_widget_entities_map.clear();
    entity_type_hints.clear();
    widget_format_hints.clear();
    widget_ptr_format_map.clear();
    media_display_names.clear();
    entity_state_cache.clear();
    entity_display_text.clear();
    line_points.clear();
    grid_col_dscs.clear();
    grid_row_dscs.clear();
    page_map.clear();
    page_order.clear();
    page_parents.clear();
    btnmatrix_actions.clear();
    cube_nav_map.clear();
    skip_buttons.clear();
    widget_action_map.clear();
    widget_id_map.clear();
    auto_show_eligible.clear();
    home_page = nullptr;
    current_page = nullptr;
    last_action_widget = nullptr;
    lvgl_initialized = false;
}

/* ── Reset layout: tear down all pages but keep LVGL alive ── */
JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_resetLayout(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);

    // Cancel all pending animations (screen transitions, etc.) to avoid
    // use-after-free when we delete the old screen objects below
    lv_anim_del_all();

    // Clear the display's pending screen-transition pointer — lv_anim_del_all
    // cancels the animation but leaves scr_to_load pointing at the (soon freed)
    // old page.  If a new lv_scr_load_anim fires before scr_to_load is cleared
    // LVGL will call lv_obj_set_pos on the stale pointer → SIGSEGV.
    lv_disp_t *disp = lv_disp_get_default();
    if (disp) {
        disp->scr_to_load = NULL;
        disp->prev_scr = NULL;
        disp->draw_prev_over_act = false;
    }

    // Switch to a temporary blank screen so we can safely delete old pages
    temp_blank_screen = lv_obj_create(NULL);
    lv_obj_set_style_bg_color(temp_blank_screen, lv_color_hex(0x000000), LV_PART_MAIN);
    lv_scr_load(temp_blank_screen);

    // Now safe to delete all old page (screen) objects
    for (auto &kv : page_map) {
        if (kv.second) lv_obj_del(kv.second);
    }

    // Clear all children from top_layer (e.g. clock, status labels)
    lv_obj_t *top = lv_layer_top();
    if (top) {
        lv_obj_clean(top);
    }

    // Clear all maps
    entity_label_map.clear();
    entity_button_map.clear();
    entity_icon_map.clear();
    entity_value_map.clear();
    entity_dot_map.clear();
    entity_visibility_map.clear();
    widget_entities_map.clear();
    icon_widget_entities_map.clear();
    dot_widget_entities_map.clear();
    visibility_widget_entities_map.clear();
    entity_type_hints.clear();
    widget_format_hints.clear();
    widget_ptr_format_map.clear();
    media_display_names.clear();
    entity_state_cache.clear();
    entity_display_text.clear();
    line_points.clear();
    grid_col_dscs.clear();
    grid_row_dscs.clear();
    page_map.clear();
    page_order.clear();
    page_parents.clear();
    btnmatrix_actions.clear();
    cube_nav_map.clear();
    skip_buttons.clear();
    widget_action_map.clear();
    widget_id_map.clear();
    auto_show_eligible.clear();
    config_strings.clear();
    config_skip_targets.clear();
    config_media_priority.clear();
    config_climate_sensors.clear();
    cube_config_mapping.clear();
    home_page = nullptr;
    current_page = nullptr;
    last_action_widget = nullptr;

    __android_log_print(ANDROID_LOG_INFO, TAG, "Layout reset — ready for new layout");
}

} // extern "C"
