#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <string.h>
#include <stdlib.h>
#include <time.h>
#include <map>
#include <string>
#include <vector>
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
    std::string type;      // "toggle", "call_service"
    std::string entity_id;
    std::string domain;
    std::string service;
};
static std::mutex action_mutex;
static std::queue<Action> action_queue;

static void queue_action(const std::string &type, const std::string &entity_id,
    const std::string &domain = "", const std::string &service = "")
{
    std::lock_guard<std::mutex> lock(action_mutex);
    action_queue.push({type, entity_id, domain, service});
}

/* ── Entity state cache ── */
static std::map<std::string, std::string> entity_state_cache;

/* ── Widget tracking ── */
static std::map<std::string, std::vector<lv_obj_t*>> entity_label_map;   // entity_id → text labels (multiple)
static std::map<std::string, std::vector<lv_obj_t*>> entity_button_map;  // entity_id → buttons (multiple)
static std::map<std::string, std::vector<lv_obj_t*>> entity_icon_map;   // entity_id → icons (color on/off)

/* Reverse map: widget ptr → all bound entity IDs (for multi-entity formatting) */
static std::map<lv_obj_t*, std::vector<std::string>> widget_entities_map;

/* Reverse map: icon widget ptr → all bound entity IDs (for icon color updates) */
static std::map<lv_obj_t*, std::vector<std::string>> icon_widget_entities_map;

/* Dot bindings: entity_id → dot widgets (bg_color changes for media/presence indicators) */
static std::map<std::string, std::vector<lv_obj_t*>> entity_dot_map;
static std::map<lv_obj_t*, std::vector<std::string>> dot_widget_entities_map;

/* Entity type hints from sensor ID patterns (e.g. "temperature", "humidity", "light") */
static std::map<std::string, std::string> entity_type_hints;

/* Media display names: entity_id → friendly room name (e.g. "Vardagsrum") */
static std::map<std::string, std::string> media_display_names;

/* Widget format hints extracted from lambda format strings (widget_id → format like "%.1f°") */
static std::map<std::string, std::string> widget_format_hints;  // keyed by widget_id
static std::map<lv_obj_t*, std::string> widget_ptr_format_map;  // resolved after layout finalize

/* ── Page and widget maps (dynamic layout) ── */
static std::map<std::string, lv_obj_t*> page_map;       // page_id → screen object
static std::map<std::string, lv_obj_t*> widget_id_map;  // widget_id → LVGL object
static lv_obj_t *home_page = nullptr;

/* Track navigation for back key */
static lv_obj_t *current_page = nullptr;
static lv_obj_t *temp_blank_screen = nullptr;

/* Last widget that had a service action set — for auto-binding */
static lv_obj_t *last_action_widget = nullptr;

static void show_page(lv_obj_t *page) {
    current_page = page;
    lv_scr_load_anim(page, LV_SCR_LOAD_ANIM_MOVE_LEFT, 200, 0, false);
}

static void show_page_back(lv_obj_t *page) {
    current_page = page;
    lv_scr_load_anim(page, LV_SCR_LOAD_ANIM_MOVE_RIGHT, 200, 0, false);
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

static void service_btn_click_cb(lv_event_t *e) {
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
        show_page(target);
    }
}

/* ── Font helper ── */
/* Positive size = text font, negative size = MDI icon font */
static const lv_font_t* get_font(int size) {
    if (size < 0) {
        /* Icon font: use closest MDI size */
        int icon_size = -size;
        if (icon_size <= 36) return &mdi_icons_28;
        return &mdi_icons_48;
    }
    switch (size) {
        case 10: return &hasper_font_10;
        case 12: return &hasper_font_12;
        case 16: return &hasper_font_16;
        case 18: return &hasper_font_18;
        case 20: return &hasper_font_20;
        case 22: return &hasper_font_22;
        case 24: return &hasper_font_24;
        case 28: return &hasper_font_28;
        case 48: return &hasper_font_48;
        default: return &hasper_font_14;
    }
}

/* ── Format a multi-entity label from cached values ── */
static void format_multi_entity_label(lv_obj_t *label, const std::vector<std::string> &entities) {
    if (entities.empty()) return;

    /* Classify what types of entities we have — use type hints first, fall back to entity_id patterns */
    bool has_temp = false, has_hum = false, has_aqi = false, has_pm25 = false;
    bool has_media = false, has_energy = false, has_cost = false, has_light = false;
    bool has_timestamp = false, has_rpm = false, has_toothbrush = false;
    bool has_phase_current = false, has_alarm = false;
    int temp_count = 0, media_count = 0, light_count = 0, ts_count = 0, phase_count = 0;

    auto get_type = [](const std::string &eid) -> std::string {
        auto hit = entity_type_hints.find(eid);
        if (hit != entity_type_hints.end()) return hit->second;
        // Fallback to entity_id pattern matching
        if (eid.find("temperature") != std::string::npos || eid.find("_temp") != std::string::npos) return "temperature";
        if (eid.find("humidity") != std::string::npos) return "humidity";
        if (eid.find("air_quality") != std::string::npos) return "air_quality";
        if (eid.find("pm2") != std::string::npos) return "pm25";
        if (eid.find("media_player.") != std::string::npos) return "media_player";
        if (eid.find("consumption") != std::string::npos || eid.find("energy") != std::string::npos) return "energy";
        if (eid.find("cost") != std::string::npos) return "cost";
        if (eid.find("light.") != std::string::npos) return "light";
        return "";
    };

    for (auto &eid : entities) {
        std::string t = get_type(eid);
        if (t == "temperature") { has_temp = true; temp_count++; }
        else if (t == "humidity") has_hum = true;
        else if (t == "air_quality") has_aqi = true;
        else if (t == "pm25") has_pm25 = true;
        else if (t == "media_player") { has_media = true; media_count++; }
        else if (t == "energy") has_energy = true;
        else if (t == "cost") has_cost = true;
        else if (t == "light") { has_light = true; light_count++; }
        else if (t == "timestamp") { has_timestamp = true; ts_count++; }
        else if (t == "rpm") has_rpm = true;
        else if (t == "toothbrush") has_toothbrush = true;
        else if (t == "phase_current") { has_phase_current = true; phase_count++; }
        else if (t == "alarm") has_alarm = true;
    }

    char buf[64];

    /* Media players: count playing, show status with room name for single player */
    if (has_media && media_count >= 2) {
        int playing = 0;
        std::string who;
        for (auto &eid : entities) {
            if (eid.find("media_player.") == std::string::npos) continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (sit->second == "playing" || sit->second == "on") {
                playing++;
                auto dn = media_display_names.find(eid);
                if (dn != media_display_names.end()) who = dn->second;
            }
        }
        if (playing == 0) snprintf(buf, sizeof(buf), "Nothing playing");
        else if (playing == 1 && !who.empty()) snprintf(buf, sizeof(buf), "%s", who.c_str());
        else if (playing == 1) snprintf(buf, sizeof(buf), "1 playing");
        else snprintf(buf, sizeof(buf), "%d playing", playing);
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
        if (on == 0) snprintf(buf, sizeof(buf), "All off");
        else snprintf(buf, sizeof(buf), "%d/%d on", on, light_count);
        lv_label_set_text(label, buf);
        return;
    }

    /* Energy + Cost combo (e.g. "12.3 kWh 45 kr") */
    if (has_energy || has_cost) {
        double kwh = 0, cost = 0;
        bool got_kwh = false, got_cost = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (eid.find("consumption") != std::string::npos || eid.find("energy") != std::string::npos) {
                kwh = atof(sit->second.c_str()); got_kwh = true;
            } else if (eid.find("cost") != std::string::npos) {
                cost = atof(sit->second.c_str()); got_cost = true;
            }
        }
        if (got_kwh && got_cost) snprintf(buf, sizeof(buf), "%.1f kWh %.0f kr", kwh, cost);
        else if (got_kwh) snprintf(buf, sizeof(buf), "%.1f kWh", kwh);
        else snprintf(buf, sizeof(buf), "...");
        lv_label_set_text(label, buf);
        return;
    }

    /* Three-phase energy current (e.g. "L1 5  L2 3  L3 4 A") */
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
        if (idx >= 3) snprintf(buf, sizeof(buf), "L1 %.1f  L2 %.1f  L3 %.1f A", phases[0], phases[1], phases[2]);
        else if (idx == 2) snprintf(buf, sizeof(buf), "L1 %.1f  L2 %.1f A", phases[0], phases[1]);
        else snprintf(buf, sizeof(buf), "%.1f A", phases[0]);
        lv_label_set_text(label, buf);
        return;
    }

    /* Temperature + Humidity combo (e.g. "22° · 45%") */
    if (has_temp && has_hum && temp_count <= 1) {
        double t = 0, h = 0;
        bool got_t = false, got_h = false;
        for (auto &eid : entities) {
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            std::string etype = get_type(eid);
            if (etype == "temperature") { t = atof(sit->second.c_str()); got_t = true; }
            else if (etype == "humidity") { h = atof(sit->second.c_str()); got_h = true; }
        }
        if (got_t && got_h) snprintf(buf, sizeof(buf), "%.0f\xC2\xB0 \xC2\xB7 %.0f%%", t, h);
        else if (got_t) snprintf(buf, sizeof(buf), "%.0f\xC2\xB0", t);
        else snprintf(buf, sizeof(buf), "-");
        lv_label_set_text(label, buf);
        return;
    }

    /* Fridge + Freezer combo (e.g. "Kyl 7° Frys -15°") */
    if (temp_count == 2) {
        bool has_fridge = false, has_freezer = false;
        double fridge_t = 0, freezer_t = 0;
        for (auto &eid : entities) {
            if (get_type(eid) != "temperature") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (eid.find("fridge") != std::string::npos) { fridge_t = atof(sit->second.c_str()); has_fridge = true; }
            else if (eid.find("freezer") != std::string::npos) { freezer_t = atof(sit->second.c_str()); has_freezer = true; }
        }
        if (has_fridge && has_freezer) {
            snprintf(buf, sizeof(buf), "Kyl %.0f\xC2\xB0  Frys %.0f\xC2\xB0", fridge_t, freezer_t);
            lv_label_set_text(label, buf);
            return;
        }
        /* Fall through to generic multi-temp if not fridge/freezer */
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
            lv_label_set_text(label, "ej tillg\xC3\xA4nglig");
        } else if (tb_state == "running") {
            lv_label_set_text(label, "Borstar nu!");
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
                int diff = (int)(time(nullptr) - mktime(&tm));
                if (diff < 0) diff = 0;
                if (diff < 60) snprintf(buf, sizeof(buf), "Senast: %ds sedan", diff);
                else if (diff < 3600) snprintf(buf, sizeof(buf), "Senast: %dm sedan", diff / 60);
                else if (diff < 86400) snprintf(buf, sizeof(buf), "Senast: %dh sedan", diff / 3600);
                else snprintf(buf, sizeof(buf), "Senast: %dd sedan", diff / 86400);
            } else {
                snprintf(buf, sizeof(buf), "Senast: %s", ts_val.c_str());
            }
            lv_label_set_text(label, buf);
        } else {
            lv_label_set_text(label, "-");
        }
        return;
    }

    /* Pax fan: state text + RPM (e.g. "Light ventilation  120 rpm") */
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
            lv_label_set_text(label, "ej tillgänglig");
        } else if (got_rpm) {
            snprintf(buf, sizeof(buf), "%s  %.0f rpm", state_text.c_str(), rpm);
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
        for (auto &eid : entities) {
            if (get_type(eid) != "timestamp") continue;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end() || sit->second.empty() || sit->second == "unknown") continue;
            struct tm tm = {};
            if (sscanf(sit->second.c_str(), "%d-%d-%dT%d:%d:%d",
                    &tm.tm_year, &tm.tm_mon, &tm.tm_mday,
                    &tm.tm_hour, &tm.tm_min, &tm.tm_sec) < 6) continue;
            tm.tm_year -= 1900; tm.tm_mon -= 1; tm.tm_isdst = -1;
            time_t t = mktime(&tm);
            if (t > most_recent) {
                most_recent = t;
                /* Derive label from entity_id: "sensor.postladans_lucka" → "Lucka", "sensor.postladans_dorr" → "Dörr" */
                std::string label;
                size_t pos = eid.rfind('_');
                if (pos != std::string::npos) {
                    label = eid.substr(pos + 1);
                    if (!label.empty()) label[0] = toupper(label[0]);
                    /* Swedish: dorr → Dörr */
                    if (label == "Dorr") label = "D\xC3\xB6rr";
                }
                most_recent_label = label;
            }
        }
        if (most_recent > 0) {
            time_t now = time(nullptr);
            int diff = (int)(now - most_recent);
            if (diff < 0) diff = 0;
            char rel[32];
            if (diff < 60) snprintf(rel, sizeof(rel), "%ds sedan", diff);
            else if (diff < 3600) snprintf(rel, sizeof(rel), "%dm sedan", diff / 60);
            else if (diff < 86400) snprintf(rel, sizeof(rel), "%dh sedan", diff / 3600);
            else snprintf(rel, sizeof(rel), "%dd sedan", diff / 86400);
            if (!most_recent_label.empty())
                snprintf(buf, sizeof(buf), "%s: %s", most_recent_label.c_str(), rel);
            else
                snprintf(buf, sizeof(buf), "%s", rel);
            lv_label_set_text(label, buf);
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

/* ── Update light count summary ── */
static void update_lights_summary() {
    auto it = widget_id_map.find("lbl_lights");
    if (it == widget_id_map.end()) return;
    int on = 0, total = 0;
    for (auto &pair : entity_button_map) {
        total++;  /* count unique entities, not widgets */
        auto sit = entity_state_cache.find(pair.first);
        if (sit != entity_state_cache.end() && sit->second == "on") on++;
    }
    char buf[24];
    snprintf(buf, sizeof(buf), "%d on / %d", on, total);
    lv_label_set_text(it->second, buf);
}

/* ── Update icon colors based on entity states ── */
static void update_icon_colors(const std::string &changed_entity) {
    auto it = entity_icon_map.find(changed_entity);
    if (it == entity_icon_map.end()) return;

    lv_color_t off_color = lv_color_hex(0x3A3A3C);   // dark gray
    lv_color_t err_color = lv_color_hex(0xFF453A);    // red for unavailable/unknown

    for (auto *icon : it->second) {
        // Check if ANY entity bound to this icon is "on"
        auto ie_it = icon_widget_entities_map.find(icon);
        if (ie_it == icon_widget_entities_map.end()) continue;

        bool any_on = false;
        bool any_unavail = false;
        bool is_light = false;       /* lights use yellow */
        bool is_presence = false;
        bool is_door = false;
        bool is_smoke = false;
        bool is_motion = false;
        bool is_climate = false;
        bool is_media = false;
        bool is_button_icon = false; /* fix() pattern: icon is first child of button */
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
            } else if (type == "smoke") {
                is_smoke = true;
            } else if (type == "motion") {
                is_motion = true;
                if (motion_state.empty()) motion_state = val;
            } else if (type == "climate") {
                is_climate = true;
            } else if (type == "media_player") {
                is_media = true;
            }
            if (type == "rpm") {
                if (atof(val.c_str()) > 0) { any_on = true; }
            } else if (type == "toothbrush") {
                if (val == "running") { any_on = true; }
            } else if (type == "presence") {
                if (val == "on") { any_on = true; }
            } else if (type == "door") {
                if (val == "on") { any_on = true; } /* on = open */
            } else if (type == "smoke") {
                if (val == "on") { any_on = true; } /* on = alarm */
            } else if (type == "motion") {
                if (val == "on") { any_on = true; } /* on = motion detected */
            } else if (type == "climate") {
                if (val != "off") { any_on = true; } /* anything not "off" is active */
            } else if (type == "media_player") {
                if (val == "playing" || val == "on") { any_on = true; }
            } else if (val == "on" || val == "playing") {
                any_on = true;
            }
        }

        /* Determine on_color based on type */
        lv_color_t on_color;
        if (is_light) on_color = lv_color_hex(0xFFD60A);       // yellow
        else if (is_media) on_color = lv_color_hex(0x5AC8FA);  // blue
        else if (is_smoke) on_color = err_color;                // red for alarm
        else if (is_door) on_color = err_color;                 // red for open door
        else on_color = lv_color_hex(0x30D158);                 // green default

        lv_color_t color = any_on ? on_color : (any_unavail && !any_on) ? err_color : off_color;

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

        /* Presence icons: swap person ↔ person-slash glyph */
        if (is_presence) {
            lv_label_set_text(icon, any_on ? "\xEF\x80\x87" : "\xEF\x94\x86");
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
        /* Motion icons: swap walking (F554) ↔ person-slash (F506) glyph */
        if (is_motion && !is_button_icon) {
            if (any_unavail && !any_on) {
                lv_label_set_text(icon, "\xEF\x94\x86"); /* U+F506 = person-slash (unavail) */
            } else if (motion_state == "on") {
                lv_label_set_text(icon, "\xEF\x95\x94"); /* U+F554 = walking */
            } else {
                lv_label_set_text(icon, "\xEF\x94\x86"); /* U+F506 = person-slash (idle) */
            }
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
        auto de_it = dot_widget_entities_map.find(dot);
        if (de_it == dot_widget_entities_map.end()) continue;

        bool any_on = false, any_unavail = false;
        bool is_media = false;
        for (auto &eid : de_it->second) {
            if (eid.find("media_player.") != std::string::npos) is_media = true;
            auto sit = entity_state_cache.find(eid);
            if (sit == entity_state_cache.end()) continue;
            if (sit->second == "playing" || sit->second == "on") any_on = true;
            if (sit->second == "unavailable") any_unavail = true;
        }

        lv_color_t color;
        if (any_unavail && !any_on) color = red;
        else if (any_on) color = is_media ? blue : yellow;
        else color = hide_color;
        lv_obj_set_style_bg_color(dot, color, LV_PART_MAIN);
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
static std::vector<std::vector<lv_coord_t>> grid_col_dscs;
static std::vector<std::vector<lv_coord_t>> grid_row_dscs;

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
    /* ESPHome scrollbar_mode: "off" hides the bar but still allows scrolling */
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
    lv_obj_set_scrollbar_mode(obj, LV_SCROLLBAR_MODE_AUTO);
    lv_obj_set_scroll_dir(obj, LV_DIR_VER);  /* vertical only */
    lv_obj_scroll_to(obj, 0, 0, LV_ANIM_OFF); /* ensure starts at origin */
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
    }

    env->ReleaseStringUTFChars(pageId, id);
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
        lv_obj_add_event_cb(obj, service_btn_click_cb, LV_EVENT_CLICKED, stored);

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
    // For centered text in grid cells, the label needs full width
    if (ta == LV_TEXT_ALIGN_CENTER) {
        lv_obj_set_width(obj, LV_PCT(100));
    }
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

    /* Update ALL labels mapped to this entity */
    auto it = entity_label_map.find(eid);
    if (it != entity_label_map.end()) {
        for (lv_obj_t *label : it->second) {
            if (!label) continue;
            /* Check if this label has multiple entities bound */
            auto we_it = widget_entities_map.find(label);
            if (we_it != widget_entities_map.end() && we_it->second.size() > 1) {
                /* Multi-entity label: format all values from cache */
                format_multi_entity_label(label, we_it->second);
            } else {
                /* Single-entity label: use format hint if available, else type hint, else entity_id patterns */
                char buf[64];
                bool formatted = false;

                /* Check for format hint extracted from lambda */
                auto fmt_it = widget_ptr_format_map.find(label);
                if (fmt_it != widget_ptr_format_map.end()) {
                    const std::string &fmt = fmt_it->second;
                    /* Conditional format: "cond:THRESHOLD|activeFormat|fallbackText" */
                    if (fmt.compare(0, 5, "cond:") == 0) {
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
                        /* Timestamp format: "Lucka: %s" — format the relative time first */
                        auto hint_it = entity_type_hints.find(eid);
                        std::string type = (hint_it != entity_type_hints.end()) ? hint_it->second : "";
                        if (type == "timestamp") {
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
                                    diff = (int)(time(nullptr) - mktime(&tm));
                                }
                            }
                            if (diff >= 0) {
                                if (diff < 60) snprintf(rel, sizeof(rel), "%ds sedan", diff);
                                else if (diff < 3600) snprintf(rel, sizeof(rel), "%dm sedan", diff / 60);
                                else if (diff < 86400) snprintf(rel, sizeof(rel), "%dh sedan", diff / 3600);
                                else snprintf(rel, sizeof(rel), "%dd sedan", diff / 86400);
                            } else {
                                snprintf(rel, sizeof(rel), "%s", val);
                            }
                            snprintf(buf, sizeof(buf), fmt.c_str(), rel);
                        } else {
                            snprintf(buf, sizeof(buf), fmt.c_str(), val);
                        }
                    } else {
                        /* Numeric format: "%.1f°", "%.0f W", etc. */
                        snprintf(buf, sizeof(buf), fmt.c_str(), atof(val));
                    }
                    formatted = true;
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
                                diff = (int)(time(nullptr) - mktime(&tm));
                            }
                        }
                        if (diff >= 0) {
                            if (diff < 0) diff = 0;
                            if (diff < 60) snprintf(buf, sizeof(buf), "%ds sedan", diff);
                            else if (diff < 3600) snprintf(buf, sizeof(buf), "%dm sedan", diff / 60);
                            else if (diff < 86400) snprintf(buf, sizeof(buf), "%dh sedan", diff / 3600);
                            else snprintf(buf, sizeof(buf), "%dd sedan", diff / 86400);
                        } else {
                            snprintf(buf, sizeof(buf), "%s", val);
                        }
                    } else if (type == "smoke") {
                        if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "ALARM!");
                        else snprintf(buf, sizeof(buf), "OK");
                    } else if (type == "alarm") {
                        if (strcmp(val, "disarmed") == 0) snprintf(buf, sizeof(buf), "Disarmed");
                        else if (strcmp(val, "armed_away") == 0) snprintf(buf, sizeof(buf), "Armed");
                        else if (strcmp(val, "armed_home") == 0) snprintf(buf, sizeof(buf), "Home");
                        else if (strcmp(val, "armed_night") == 0) snprintf(buf, sizeof(buf), "Night");
                        else if (strcmp(val, "arming") == 0) snprintf(buf, sizeof(buf), "Arming...");
                        else if (strcmp(val, "pending") == 0) snprintf(buf, sizeof(buf), "Pending");
                        else if (strcmp(val, "triggered") == 0) snprintf(buf, sizeof(buf), "TRIGGERED!");
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else if (type == "media_player") {
                        /* Media detail label: show display name + state */
                        auto dn = media_display_names.find(eid);
                        if (strcmp(val, "playing") == 0 || strcmp(val, "on") == 0) {
                            if (dn != media_display_names.end())
                                snprintf(buf, sizeof(buf), "%s", dn->second.c_str());
                            else
                                snprintf(buf, sizeof(buf), "Playing");
                        } else if (strcmp(val, "paused") == 0) {
                            snprintf(buf, sizeof(buf), "Paused");
                        } else if (strcmp(val, "idle") == 0 || strcmp(val, "standby") == 0) {
                            snprintf(buf, sizeof(buf), "Idle");
                        } else if (strcmp(val, "off") == 0) {
                            snprintf(buf, sizeof(buf), "Off");
                        } else if (strcmp(val, "unavailable") == 0) {
                            snprintf(buf, sizeof(buf), "ej tillg\xC3\xA4nglig");
                        } else {
                            snprintf(buf, sizeof(buf), "%s", val);
                        }
                    } else if (type == "door") {
                        if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "OPEN");
                        else if (strcmp(val, "off") == 0) snprintf(buf, sizeof(buf), "Closed");
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else if (strncmp(eid, "binary_sensor.", 14) == 0) {
                        if (strcmp(val, "off") == 0) snprintf(buf, sizeof(buf), "Closed");
                        else if (strcmp(val, "on") == 0) snprintf(buf, sizeof(buf), "Open");
                        else snprintf(buf, sizeof(buf), "%s", val);
                    } else {
                        snprintf(buf, sizeof(buf), "%s", val);
                    }
                }
                lv_label_set_text(label, buf);
            }
        }
    }

    /* Update ALL button stylings mapped to this entity */
    auto btn_it = entity_button_map.find(eid);
    if (btn_it != entity_button_map.end()) {
        bool is_on = (strcmp(val, "on") == 0);
        for (lv_obj_t *btn : btn_it->second) {
            if (btn) style_light_button(btn, is_on);
        }
    }

    /* Update icon colors (room tile icons light up when any room light is on) */
    update_icon_colors(eid);

    /* Update dot colors (media/presence indicators on room tiles) */
    update_dot_colors(eid);

    /* Light summary is handled by format_multi_entity_label via label bindings */

    env->ReleaseStringUTFChars(entityId, eid);
    env->ReleaseStringUTFChars(state, val);
}

/* Poll for queued actions from LVGL button clicks */
JNIEXPORT jstring JNICALL
Java_se_petersson_hasper_NativeBridge_pollAction(JNIEnv *env, jobject thiz) {
    std::lock_guard<std::mutex> lock(action_mutex);
    if (action_queue.empty()) return nullptr;

    Action a = action_queue.front();
    action_queue.pop();

    /* Format: "type|entity_id|domain|service" */
    std::string result = a.type + "|" + a.entity_id + "|" + a.domain + "|" + a.service;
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
    show_page_back(home_page);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_se_petersson_hasper_NativeBridge_destroy(JNIEnv *env, jobject thiz) {
    if (!lvgl_initialized) return;
    std::lock_guard<std::mutex> lock(lvgl_mutex);
    entity_label_map.clear();
    entity_button_map.clear();
    entity_icon_map.clear();
    entity_dot_map.clear();
    widget_entities_map.clear();
    icon_widget_entities_map.clear();
    dot_widget_entities_map.clear();
    entity_type_hints.clear();
    widget_format_hints.clear();
    widget_ptr_format_map.clear();
    media_display_names.clear();
    entity_state_cache.clear();
    grid_col_dscs.clear();
    grid_row_dscs.clear();
    page_map.clear();
    widget_id_map.clear();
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

    // Switch to a temporary blank screen so we can safely delete old pages
    temp_blank_screen = lv_obj_create(NULL);
    lv_obj_set_style_bg_color(temp_blank_screen, lv_color_hex(0x000000), LV_PART_MAIN);
    lv_scr_load(temp_blank_screen);

    // Now safe to delete all old page (screen) objects
    for (auto &kv : page_map) {
        if (kv.second) lv_obj_del(kv.second);
    }

    // Clear all maps
    entity_label_map.clear();
    entity_button_map.clear();
    entity_icon_map.clear();
    entity_dot_map.clear();
    widget_entities_map.clear();
    icon_widget_entities_map.clear();
    dot_widget_entities_map.clear();
    entity_type_hints.clear();
    widget_format_hints.clear();
    widget_ptr_format_map.clear();
    media_display_names.clear();
    entity_state_cache.clear();
    grid_col_dscs.clear();
    grid_row_dscs.clear();
    page_map.clear();
    widget_id_map.clear();
    home_page = nullptr;
    current_page = nullptr;
    last_action_widget = nullptr;

    __android_log_print(ANDROID_LOG_INFO, TAG, "Layout reset — ready for new layout");
}

} // extern "C"
