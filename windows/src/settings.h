// Settings that EyeToy Cam remembers between launches
// (stored in the registry under HKEY_CURRENT_USER\Software\EyeToyCam).
#pragma once
#include <cstdint>

struct Settings {
    int brightness = 0;        // -100..100, 0 = unchanged
    int contrast = 0;          // -100..100, 0 = unchanged
    bool mirror = false;       // left-right, on screen only (as before)
    bool flip = false;         // upside down, on screen and in photos
    bool background = false;   // start in Clean view behind other windows (for OBS)
    bool setupChecked = false; // the first-run check has been shown

    bool pictureAdjusted() const { return brightness != 0 || contrast != 0; }

    void load();
    void save() const;
};

// Brightness/contrast lookup table for one 8-bit channel.
void buildLevels(const Settings &s, uint8_t lut[256]);
