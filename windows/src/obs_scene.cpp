#include "obs_scene.h"
#include <windows.h>
#include <mmdeviceapi.h>
#include <objbase.h>
#include <propsys.h>
#include <shlobj.h>
#include <algorithm>
#include <cwctype>
#include <string>

namespace obs_scene {
namespace {

// PKEY_Device_FriendlyName, spelled out so no extra GUID library is needed
const PROPERTYKEY FRIENDLY_NAME = {{0xa45c254e, 0xdf1c, 0x4efd, {0x80, 0x20, 0x67, 0xd1, 0x46, 0xa8, 0x50, 0xe0}}, 14};

std::string utf8(const std::wstring &w) {
    if (w.empty()) return "";
    int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int) w.size(), nullptr, 0, nullptr, nullptr);
    std::string s(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int) w.size(), &s[0], n, nullptr, nullptr);
    return s;
}

std::string json(const std::string &s) {
    std::string o = "\"";
    for (char c : s) {
        if (c == '"' || c == '\\') { o += '\\'; o += c; }
        else if ((unsigned char) c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); o += b; }
        else o += c;
    }
    return o + "\"";
}

std::string newUuid() {
    GUID g;
    CoCreateGuid(&g);
    char b[40];
    snprintf(b, sizeof b, "%08lx-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x", (unsigned long) g.Data1, g.Data2,
             g.Data3, g.Data4[0], g.Data4[1], g.Data4[2], g.Data4[3], g.Data4[4], g.Data4[5], g.Data4[6], g.Data4[7]);
    return b;
}

std::wstring lower(std::wstring s) {
    std::transform(s.begin(), s.end(), s.begin(), ::towlower);
    return s;
}

// Finds the EyeToy's microphone among Windows' recording devices.
bool findMic(std::wstring &id, std::wstring &name) {
    IMMDeviceEnumerator *en = nullptr;
    IMMDeviceCollection *list = nullptr;
    bool found = false;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator),
                                (void **) &en)))
        return false;
    if (SUCCEEDED(en->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, &list))) {
        UINT n = 0;
        list->GetCount(&n);
        for (UINT i = 0; i < n && !found; i++) {
            IMMDevice *d = nullptr;
            if (FAILED(list->Item(i, &d))) continue;
            IPropertyStore *ps = nullptr;
            PROPVARIANT v;
            PropVariantInit(&v);
            if (SUCCEEDED(d->OpenPropertyStore(STGM_READ, &ps)) && SUCCEEDED(ps->GetValue(FRIENDLY_NAME, &v)) &&
                v.vt == VT_LPWSTR && v.pwszVal) {
                std::wstring fn = v.pwszVal, l = lower(fn);
                if (l.find(L"eyetoy") != std::wstring::npos || l.find(L"ov519") != std::wstring::npos ||
                    l.find(L"namtai") != std::wstring::npos || l.find(L"usb camera") != std::wstring::npos) {
                    LPWSTR did = nullptr;
                    if (SUCCEEDED(d->GetId(&did)) && did) {
                        id = did;
                        name = fn;
                        found = true;
                        CoTaskMemFree(did);
                    }
                }
            }
            PropVariantClear(&v);
            if (ps) ps->Release();
            d->Release();
        }
        list->Release();
    }
    en->Release();
    return found;
}

// OBS writes the window as "title:class:exe" with ':' spelled "#3A".
std::string obsWindow(const std::wstring &title) {
    std::string t = utf8(title), o;
    for (char c : t) {
        if (c == ':') o += "#3A";
        else if (c == '#') o += "#22";
        else o += c;
    }
    // the exe's real file name, in case the download was saved as "EyeToyCam (1).exe"
    wchar_t path[MAX_PATH] = {0};
    GetModuleFileNameW(nullptr, path, MAX_PATH);
    std::wstring exe = path;
    size_t slash = exe.find_last_of(L"\\/");
    if (slash != std::wstring::npos) exe = exe.substr(slash + 1);
    if (exe.empty()) exe = L"EyeToyCam.exe";
    std::string e;
    for (char c : utf8(exe)) {
        if (c == ':') e += "#3A";
        else if (c == '#') e += "#22";
        else e += c;
    }
    return o + ":EyeToyCamWindow:" + e;
}

std::string item(const std::string &name, const std::string &uuid, int id, bool fit) {
    std::string s = "{\"name\":" + json(name) + ",\"source_uuid\":\"" + uuid + "\",\"visible\":true,\"locked\":false,"
                    "\"rot\":0.0,\"pos\":{\"x\":0.0,\"y\":0.0},\"scale\":{\"x\":1.0,\"y\":1.0},\"align\":5,";
    s += fit ? "\"bounds_type\":2,\"bounds_align\":0,\"bounds\":{\"x\":1920.0,\"y\":1080.0},"
             : "\"bounds_type\":0,\"bounds_align\":0,\"bounds\":{\"x\":0.0,\"y\":0.0},";
    s += "\"crop_left\":0,\"crop_top\":0,\"crop_right\":0,\"crop_bottom\":0,\"id\":" + std::to_string(id) +
         ",\"group_item_backup\":false,\"scale_filter\":\"disable\",\"blend_method\":\"default\","
         "\"blend_type\":\"normal\",\"private_settings\":{}}";
    return s;
}

std::string source(const std::string &kind, const std::string &name, const std::string &uuid, int mixers,
                   const std::string &settings) {
    return "{\"id\":\"" + kind + "\",\"versioned_id\":\"" + kind + "\",\"name\":" + json(name) + ",\"uuid\":\"" +
           uuid + "\",\"enabled\":true,\"flags\":0,\"mixers\":" + std::to_string(mixers) +
           ",\"muted\":false,\"volume\":1.0,\"balance\":0.5,\"sync\":0,\"monitoring_type\":0,"
           "\"settings\":" + settings + ",\"private_settings\":{},\"hotkeys\":{},\"filters\":[]}";
}

bool writeFile(const std::wstring &path, const std::string &data) {
    HANDLE f = CreateFileW(path.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) return false;
    DWORD wr = 0;
    BOOL ok = WriteFile(f, data.data(), (DWORD) data.size(), &wr, nullptr);
    CloseHandle(f);
    return ok && wr == data.size();
}

std::wstring knownFolder(REFKNOWNFOLDERID id) {
    PWSTR p = nullptr;
    std::wstring s;
    if (SUCCEEDED(SHGetKnownFolderPath(id, 0, nullptr, &p))) s = p;
    if (p) CoTaskMemFree(p);
    return s;
}

} // namespace

Result write(const std::wstring &windowTitle, const std::function<void(const std::wstring &)> &log) {
    Result r;
    std::wstring micId;
    r.foundMic = findMic(micId, r.micName);
    log(r.foundMic ? L"OBS scene: using microphone \"" + r.micName + L"\"."
                   : L"OBS scene: no EyeToy microphone found by name, so the scene uses the default microphone.");

    std::string scene = "EyeToy Cam", pic = "EyeToy picture", mic = "EyeToy microphone";
    std::string su = newUuid(), pu = newUuid(), mu = newUuid();
    std::string picSettings = "{\"window\":" + json(obsWindow(windowTitle)) +
                              ",\"priority\":0,\"method\":2,\"client_area\":true,\"cursor\":false,"
                              "\"compatibility\":false,\"force_sdr\":false}";
    std::string micSettings = "{\"device_id\":" + json(r.foundMic ? utf8(micId) : "default") +
                              ",\"use_device_timing\":false}";
    std::string sceneSettings = "{\"custom_size\":false,\"id_counter\":2,\"items\":[" + item(pic, pu, 1, true) + "," +
                                item(mic, mu, 2, false) + "]}";
    std::string out = "{\n\"name\":" + json(scene) + ",\n\"current_scene\":" + json(scene) +
                      ",\n\"current_program_scene\":" + json(scene) +
                      ",\n\"scene_order\":[{\"name\":" + json(scene) + "}],\n\"sources\":[\n" +
                      source("scene", scene, su, 0, sceneSettings) + ",\n" +
                      source("window_capture", pic, pu, 0, picSettings) + ",\n" +
                      source("wasapi_input_capture", mic, mu, 255, micSettings) +
                      "\n],\n\"groups\":[],\n\"transitions\":[],\n\"current_transition\":\"Fade\","
                      "\n\"transition_duration\":300,\n\"quick_transitions\":[],\n\"saved_projectors\":[],"
                      "\n\"preview_locked\":false,\n\"scaling_enabled\":false,\n\"modules\":{}\n}\n";

    // OBS lists every .json in %APPDATA%\obs-studio\basic\scenes as a scene collection
    std::wstring appdata = knownFolder(FOLDERID_RoamingAppData);
    std::wstring scenes = appdata + L"\\obs-studio\\basic\\scenes";
    DWORD a = appdata.empty() ? INVALID_FILE_ATTRIBUTES : GetFileAttributesW(scenes.c_str());
    if (a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY)) {
        r.path = scenes + L"\\EyeToy_Cam.json";
        if (writeFile(r.path, out)) {
            r.ok = r.inObsFolder = true;
            log(L"OBS scene saved to " + r.path);
            return r;
        }
        log(L"OBS scene: couldn't write " + r.path + L"; saving it to Documents instead.");
    }
    std::wstring docs = knownFolder(FOLDERID_Documents);
    if (docs.empty()) docs = L".";
    r.path = docs + L"\\EyeToy Cam OBS scene.json";
    r.ok = writeFile(r.path, out);
    log(r.ok ? L"OBS scene saved to " + r.path : L"OBS scene: couldn't write " + r.path);
    return r;
}

} // namespace obs_scene
