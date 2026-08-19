#pragma once

#include "esphome/components/web_server_base/web_server_base.h"
#include "esphome/core/log.h"
#include "lvgl.h"

#include <atomic>
#include <cstdint>
#include <vector>

#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>

namespace esp_display_screenshot {

static constexpr const char *TAG = "screenshot";
static constexpr uint32_t CAPTURE_TIMEOUT_MS = 5000;

inline std::atomic<bool> capture_requested{false};
inline std::atomic<int> navigation_requested{-1};
inline SemaphoreHandle_t capture_done{nullptr};
inline SemaphoreHandle_t request_mutex{nullptr};
inline std::vector<uint8_t> bmp;
inline bool capture_ok{false};

inline void write_u16(std::vector<uint8_t> &out, size_t offset, uint16_t value) {
  out[offset] = value & 0xFF;
  out[offset + 1] = value >> 8;
}

inline void write_u32(std::vector<uint8_t> &out, size_t offset, uint32_t value) {
  out[offset] = value & 0xFF;
  out[offset + 1] = (value >> 8) & 0xFF;
  out[offset + 2] = (value >> 16) & 0xFF;
  out[offset + 3] = value >> 24;
}

inline bool capture_bmp() {
  lv_draw_buf_t *snapshot = lv_snapshot_take(lv_screen_active(), LV_COLOR_FORMAT_RGB565);
  if (snapshot == nullptr) {
    ESP_LOGE(TAG, "LVGL snapshot failed");
    return false;
  }

  const uint32_t width = snapshot->header.w;
  const uint32_t height = snapshot->header.h;
  const uint32_t row_size = (width * 3U + 3U) & ~3U;
  const uint32_t pixel_size = row_size * height;
  bmp.assign(54U + pixel_size, 0);

  bmp[0] = 'B';
  bmp[1] = 'M';
  write_u32(bmp, 2, bmp.size());
  write_u32(bmp, 10, 54);
  write_u32(bmp, 14, 40);
  write_u32(bmp, 18, width);
  write_u32(bmp, 22, static_cast<uint32_t>(-static_cast<int32_t>(height)));
  write_u16(bmp, 26, 1);
  write_u16(bmp, 28, 24);
  write_u32(bmp, 34, pixel_size);

  for (uint32_t y = 0; y < height; y++) {
    const uint8_t *source = snapshot->data + y * snapshot->header.stride;
    uint8_t *target = bmp.data() + 54U + y * row_size;
    for (uint32_t x = 0; x < width; x++) {
      const uint16_t pixel = source[x * 2] | (static_cast<uint16_t>(source[x * 2 + 1]) << 8);
      target[x * 3] = static_cast<uint8_t>((pixel & 0x1F) * 255 / 31);
      target[x * 3 + 1] = static_cast<uint8_t>(((pixel >> 5) & 0x3F) * 255 / 63);
      target[x * 3 + 2] = static_cast<uint8_t>(((pixel >> 11) & 0x1F) * 255 / 31);
    }
  }

  lv_draw_buf_destroy(snapshot);
  ESP_LOGI(TAG, "Captured %lux%lu BMP (%lu bytes)", static_cast<unsigned long>(width),
           static_cast<unsigned long>(height), static_cast<unsigned long>(bmp.size()));
  return true;
}

class ScreenshotHandler final : public AsyncWebHandler {
 public:
  bool canHandle(AsyncWebServerRequest *request) const override {
    char url_buffer[AsyncWebServerRequest::URL_BUF_SIZE];
    if (request->method() != HTTP_GET)
      return false;
    const auto url = request->url_to(url_buffer);
    return url == "/screenshot.bmp" || url == "/navigate/home" || url == "/navigate/room/bedroom" ||
           url == "/navigate/room/altan" || url == "/navigate/room/bathroom" || url == "/navigate/room/hall" ||
           url == "/navigate/room/guestroom" || url == "/navigate/room/office" || url == "/navigate/room/kitchen" ||
           url == "/navigate/room/foyer" || url == "/navigate/room/guest-wc" ||
           url == "/navigate/room/entrance" || url == "/navigate/room/living" ||
           url == "/navigate/room/cinema" || url == "/navigate/room/laundry" ||
           url == "/navigate/room/hobby" || url == "/navigate/room/garage" ||
           url == "/navigate/light/office-ceiling" || url == "/navigate/menu" || url == "/navigate/lights" ||
           url == "/navigate/lights/2" || url == "/navigate/lights/3" || url == "/navigate/lights/4" ||
           url == "/navigate/lights/last" || url == "/navigate/lights/bedroom-spots" || url == "/navigate/sleep" ||
           url == "/navigate/climate" || url == "/navigate/climate/last" || url == "/navigate/climate/2" || url == "/navigate/security" ||
           url == "/navigate/energy" || url == "/navigate/media" || url == "/navigate/media/last" ||
           url == "/navigate/postbox" || url == "/navigate/scenes" || url == "/navigate/tire-history";
  }

  void handleRequest(AsyncWebServerRequest *request) override {
    char url_buffer[AsyncWebServerRequest::URL_BUF_SIZE];
    const auto url = request->url_to(url_buffer);
    if (url != "/screenshot.bmp") {
      int target = 0;
      if (url == "/navigate/room/bedroom") target = 1;
      else if (url == "/navigate/room/altan") target = 2;
      else if (url == "/navigate/room/bathroom") target = 3;
      else if (url == "/navigate/room/hall") target = 4;
      else if (url == "/navigate/room/guestroom") target = 5;
      else if (url == "/navigate/room/office") target = 6;
      else if (url == "/navigate/room/kitchen") target = 7;
      else if (url == "/navigate/room/foyer") target = 8;
      else if (url == "/navigate/room/guest-wc") target = 9;
      else if (url == "/navigate/room/entrance") target = 10;
      else if (url == "/navigate/room/living") target = 11;
      else if (url == "/navigate/room/cinema") target = 12;
      else if (url == "/navigate/room/laundry") target = 13;
      else if (url == "/navigate/room/hobby") target = 14;
      else if (url == "/navigate/room/garage") target = 15;
      else if (url == "/navigate/light/office-ceiling") target = 100;
      else if (url == "/navigate/menu") target = 101;
      else if (url == "/navigate/lights") target = 102;
      else if (url == "/navigate/lights/last") target = 103;
      else if (url == "/navigate/lights/bedroom-spots") target = 104;
      else if (url == "/navigate/sleep") target = 105;
      else if (url == "/navigate/climate") target = 106;
      else if (url == "/navigate/climate/last") target = 107;
      else if (url == "/navigate/security") target = 108;
      else if (url == "/navigate/energy") target = 109;
      else if (url == "/navigate/media") target = 110;
      else if (url == "/navigate/media/last") target = 111;
      else if (url == "/navigate/postbox") target = 112;
      else if (url == "/navigate/lights/2") target = 113;
      else if (url == "/navigate/lights/3") target = 114;
      else if (url == "/navigate/lights/4") target = 115;
      else if (url == "/navigate/scenes") target = 116;
      else if (url == "/navigate/climate/2") target = 117;
      else if (url == "/navigate/tire-history") target = 118;
      navigation_requested.store(target);
      request->send(200, "text/plain", "Navigation queued");
      return;
    }

    if (xSemaphoreTake(request_mutex, 0) != pdTRUE) {
      request->send(409, "text/plain", "A screenshot is already in progress");
      return;
    }

    capture_ok = false;
    capture_requested.store(true);
    if (xSemaphoreTake(capture_done, pdMS_TO_TICKS(CAPTURE_TIMEOUT_MS)) != pdTRUE || !capture_ok) {
      request->send(503, "text/plain", "Screenshot capture failed or timed out");
      xSemaphoreGive(request_mutex);
      return;
    }

    auto *response = request->beginResponse(200, "image/bmp", bmp.data(), bmp.size());
    response->addHeader("Cache-Control", "no-store");
    response->addHeader("Content-Disposition", "inline; filename=esp-display.bmp");
    request->send(response);
    xSemaphoreGive(request_mutex);
  }
};

inline void setup() {
  capture_done = xSemaphoreCreateBinary();
  request_mutex = xSemaphoreCreateMutex();
  auto *base = esphome::web_server_base::global_web_server_base;
  if (capture_done == nullptr || request_mutex == nullptr || base == nullptr) {
    ESP_LOGE(TAG, "Could not initialise screenshot endpoint");
    return;
  }
  base->add_handler(new ScreenshotHandler());
  base->init();
  ESP_LOGI(TAG, "Screenshot endpoint ready at /screenshot.bmp");
}

inline void loop() {
  if (!capture_requested.exchange(false))
    return;
  capture_ok = capture_bmp();
  xSemaphoreGive(capture_done);
}

inline int take_navigation_request() { return navigation_requested.exchange(-1); }

}  // namespace esp_display_screenshot
