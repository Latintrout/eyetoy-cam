#include "settings.h"
#include <windows.h>
#include <algorithm>

namespace {
const wchar_t *KEY = L"Software\\EyeToyCam";

int readInt(HKEY k, const wchar_t *name, int def) {
    DWORD v = 0, size = sizeof v, type = 0;
    if (RegQueryValueExW(k, name, nullptr, &type, (BYTE *) &v, &size) != ERROR_SUCCESS || type != REG_DWORD)
        return def;
    return (int) v;
}

void writeInt(HKEY k, const wchar_t *name, int v) {
    DWORD d = (DWORD) v;
    RegSetValueExW(k, name, 0, REG_DWORD, (const BYTE *) &d, sizeof d);
}

int clamp100(int v) { return std::max(-100, std::min(100, v)); }
} // namespace

void Settings::load() {
    HKEY k;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, KEY, 0, KEY_READ, &k) != ERROR_SUCCESS) return;
    brightness = clamp100(readInt(k, L"Brightness", 0));
    contrast = clamp100(readInt(k, L"Contrast", 0));
    mirror = readInt(k, L"Mirror", 0) != 0;
    flip = readInt(k, L"Flip", 0) != 0;
    background = readInt(k, L"StartInBackground", 0) != 0;
    setupChecked = readInt(k, L"SetupChecked", 0) != 0;
    RegCloseKey(k);
}

void Settings::save() const {
    HKEY k;
    if (RegCreateKeyExW(HKEY_CURRENT_USER, KEY, 0, nullptr, 0, KEY_WRITE, nullptr, &k, nullptr) != ERROR_SUCCESS)
        return;
    writeInt(k, L"Brightness", brightness);
    writeInt(k, L"Contrast", contrast);
    writeInt(k, L"Mirror", mirror);
    writeInt(k, L"Flip", flip);
    writeInt(k, L"StartInBackground", background);
    writeInt(k, L"SetupChecked", setupChecked);
    RegCloseKey(k);
}

void buildLevels(const Settings &s, uint8_t lut[256]) {
    double gain = 1.0 + s.contrast / 100.0;    // 0 (flat grey) .. 2 (double contrast)
    double lift = s.brightness * 1.28;          // -128 .. +128
    for (int v = 0; v < 256; v++) {
        double o = (v - 128) * gain + 128 + lift;
        lut[v] = (uint8_t) std::max(0.0, std::min(255.0, o + 0.5));
    }
}
