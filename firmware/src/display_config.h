#pragma once

#include <LovyanGFX.hpp>

class LGFX : public lgfx::LGFX_Device {
  lgfx::Bus_SPI _bus;
  lgfx::Panel_GC9A01 _panel;
  lgfx::Light_PWM _backlight;

 public:
  LGFX() {
    auto busConfig = _bus.config();
    busConfig.spi_host = SPI2_HOST;
    busConfig.spi_mode = 0;
    busConfig.freq_write = 80000000;
    busConfig.freq_read = 16000000;
    busConfig.spi_3wire = false;
    busConfig.use_lock = true;
    busConfig.pin_sclk = 10;
    busConfig.pin_mosi = 11;
    busConfig.pin_miso = 12;
    busConfig.pin_dc = 8;
    _bus.config(busConfig);
    _panel.setBus(&_bus);

    auto panelConfig = _panel.config();
    panelConfig.pin_cs = 9;
    panelConfig.pin_rst = 14;
    panelConfig.pin_busy = -1;
    panelConfig.memory_width = 240;
    panelConfig.memory_height = 240;
    panelConfig.panel_width = 240;
    panelConfig.panel_height = 240;
    panelConfig.offset_x = 0;
    panelConfig.offset_y = 0;
    panelConfig.invert = true;
    panelConfig.rgb_order = false;
    _panel.config(panelConfig);

    auto backlightConfig = _backlight.config();
    backlightConfig.pin_bl = 2;
    backlightConfig.invert = false;
    backlightConfig.freq = 44100;
    backlightConfig.pwm_channel = 7;
    _backlight.config(backlightConfig);
    _panel.setLight(&_backlight);

    setPanel(&_panel);
  }
};
