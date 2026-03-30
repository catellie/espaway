#ifndef LV_ANDROID_INDEV_H
#define LV_ANDROID_INDEV_H

#include "lvgl/lvgl.h"

void lv_android_indev_init(void);
void lv_android_indev_set_touch(int x, int y, bool pressed);

#endif
