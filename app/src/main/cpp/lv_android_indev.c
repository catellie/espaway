#include "lv_android_indev.h"
#include <android/log.h>

#define TAG "Hasper-Touch"

static lv_indev_drv_t indev_drv;
static int last_x = 0;
static int last_y = 0;
static bool last_pressed = false;

static void touch_read_cb(lv_indev_drv_t *drv, lv_indev_data_t *data) {
    data->point.x = last_x;
    data->point.y = last_y;
    data->state = last_pressed ? LV_INDEV_STATE_PRESSED : LV_INDEV_STATE_RELEASED;
}

void lv_android_indev_init(void) {
    lv_indev_drv_init(&indev_drv);
    indev_drv.type = LV_INDEV_TYPE_POINTER;
    indev_drv.read_cb = touch_read_cb;
    indev_drv.scroll_throw = 5;  /* Lower = longer glide, more Android-like (default 10) */
    lv_indev_drv_register(&indev_drv);
    __android_log_print(ANDROID_LOG_INFO, TAG, "Touch input initialized");
}

void lv_android_indev_set_touch(int x, int y, bool pressed) {
    last_x = x;
    last_y = y;
    last_pressed = pressed;
}
