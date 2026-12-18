// Writes a ready-made OBS scene collection ("EyeToy Cam") with the EyeToy
// picture (Window Capture of this app) and the EyeToy microphone, so OBS
// needs no setup: restart OBS, then Scene Collection > EyeToy Cam.
#pragma once
#include <functional>
#include <string>

namespace obs_scene {

struct Result {
    bool ok = false;
    bool inObsFolder = false;   // written straight into OBS's scene collections
    bool foundMic = false;      // the EyeToy microphone was found by name
    std::wstring path;          // where the file went
    std::wstring micName;
};

// windowTitle: this app's window title; the capture matches by window class
// and exe, so later builds with another title still match.
Result write(const std::wstring &windowTitle, const std::function<void(const std::wstring &)> &log);

} // namespace obs_scene
