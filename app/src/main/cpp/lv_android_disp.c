#include "lv_android_disp.h"
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <android/log.h>

#define TAG "Hasper-LVGL"

static uint32_t *frame_buffer = NULL;
static lv_disp_draw_buf_t draw_buf;
static lv_color_t *buf1 = NULL;
static lv_disp_drv_t disp_drv;
static int disp_width = 480;
static int disp_height = 480;
static struct timespec start_time;

uint32_t lv_android_tick_get(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    uint32_t ms = (now.tv_sec - start_time.tv_sec) * 1000 +
                  (now.tv_nsec - start_time.tv_nsec) / 1000000;
    return ms;
}

static void flush_cb(lv_disp_drv_t *drv, const lv_area_t *area, lv_color_t *color_p) {
    int32_t x, y;
    for (y = area->y1; y <= area->y2; y++) {
        uint32_t *dst = &frame_buffer[y * disp_width + area->x1];
        int32_t w = area->x2 - area->x1 + 1;
        for (x = 0; x < w; x++) {
            /* LVGL 32-bit: .full on little-endian = 0xAARRGGBB
             * Android ARGB_8888 via NDK lockPixels = 0xAABBGGRR in memory
             * So we need to swap R and B channels */
            uint32_t px = color_p->full;
            uint8_t r = (px >> 16) & 0xFF;
            uint8_t g = (px >> 8) & 0xFF;
            uint8_t b = px & 0xFF;
            dst[x] = (0xFF << 24) | (b << 16) | (g << 8) | r;
            color_p++;
        }
    }
    lv_disp_flush_ready(drv);
}

static lv_disp_t *registered_disp = NULL;

void lv_android_disp_deinit(void) {
    if (registered_disp) {
        lv_disp_remove(registered_disp);
        registered_disp = NULL;
    }
    free(frame_buffer); frame_buffer = NULL;
    free(buf1); buf1 = NULL;
}

void lv_android_disp_init(int width, int height) {
    /* Clean up previous display if reinitializing */
    lv_android_disp_deinit();

    clock_gettime(CLOCK_MONOTONIC, &start_time);

    disp_width = width;
    disp_height = height;

    frame_buffer = (uint32_t *)calloc(width * height, sizeof(uint32_t));

    /* Use a partial buffer (1/10 of screen) to save memory */
    int buf_size = width * height / 10;
    buf1 = (lv_color_t *)malloc(buf_size * sizeof(lv_color_t));

    lv_disp_draw_buf_init(&draw_buf, buf1, NULL, buf_size);

    lv_disp_drv_init(&disp_drv);
    disp_drv.hor_res = width;
    disp_drv.ver_res = height;
    disp_drv.flush_cb = flush_cb;
    disp_drv.draw_buf = &draw_buf;
    registered_disp = lv_disp_drv_register(&disp_drv);

    __android_log_print(ANDROID_LOG_INFO, TAG, "Display initialized: %dx%d", width, height);
}

uint32_t *lv_android_disp_get_buf(void) {
    return frame_buffer;
}

int lv_android_disp_get_width(void) {
    return disp_width;
}

int lv_android_disp_get_height(void) {
    return disp_height;
}
