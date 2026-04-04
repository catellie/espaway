#ifndef LV_ANDROID_DISP_H
#define LV_ANDROID_DISP_H

#include "lvgl/lvgl.h"

void lv_android_disp_init(int width, int height);
void lv_android_disp_deinit(void);
uint32_t *lv_android_disp_get_buf(void);
int lv_android_disp_get_width(void);
int lv_android_disp_get_height(void);

#endif
