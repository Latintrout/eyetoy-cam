#include "jpeg.h"
#include <windows.h>
#include <wincodec.h>
#include <cstdio>

namespace jpeg {
namespace {

const uint8_t DC_LUM_BITS[] = {0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0};
const uint8_t DC_CHR_BITS[] = {0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0};
const uint8_t DC_VALS[] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
const uint8_t AC_LUM_BITS[] = {0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d};
const uint8_t AC_LUM_VALS[] = {
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa};
const uint8_t AC_CHR_BITS[] = {0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77};
const uint8_t AC_CHR_VALS[] = {
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa};

template <size_t NB, size_t NV>
void table(std::vector<uint8_t> &o, int cls, const uint8_t (&bits)[NB], const uint8_t (&vals)[NV]) {
    o.push_back((uint8_t) cls);
    o.insert(o.end(), bits, bits + NB);
    o.insert(o.end(), vals, vals + NV);
}

std::vector<uint8_t> buildDht() {
    std::vector<uint8_t> body;
    table(body, 0x00, DC_LUM_BITS, DC_VALS);
    table(body, 0x10, AC_LUM_BITS, AC_LUM_VALS);
    table(body, 0x01, DC_CHR_BITS, DC_VALS);
    table(body, 0x11, AC_CHR_BITS, AC_CHR_VALS);
    size_t len = body.size() + 2;
    std::vector<uint8_t> o = {0xff, 0xc4, (uint8_t) (len >> 8), (uint8_t) (len & 0xff)};
    o.insert(o.end(), body.begin(), body.end());
    return o;
}

const std::vector<uint8_t> &dht() {
    static const std::vector<uint8_t> t = buildDht();
    return t;
}

// Walks the JPEG header. Returns the offset of the SOS marker, or -1.
long findSos(const std::vector<uint8_t> &j, bool &foundDht) {
    foundDht = false;
    if (j.size() < 4 || j[0] != 0xff || j[1] != 0xd8) return -1;
    size_t i = 2;
    while (i + 4 <= j.size()) {
        if (j[i] != 0xff) return -1;
        int m = j[i + 1];
        if (m == 0xff) { i++; continue; }                          // fill byte
        if (m == 0x01 || (m >= 0xd0 && m <= 0xd8)) { i += 2; continue; }
        if (m == 0xc4) foundDht = true;
        if (m == 0xda) return (long) i;
        int seg = (j[i + 2] << 8) | j[i + 3];
        if (seg < 2) return -1;
        i += 2 + (size_t) seg;
    }
    return -1;
}

template <class T> void release(T *&p) { if (p) { p->Release(); p = nullptr; } }

} // namespace

bool looksLikeJpeg(const std::vector<uint8_t> &j) {
    return j.size() > 4 && j[0] == 0xff && j[1] == 0xd8;
}

std::vector<uint8_t> addHuffmanTables(const std::vector<uint8_t> &j) {
    bool hasDht;
    long sos = findSos(j, hasDht);
    if (sos < 0 || hasDht) return j;
    const auto &t = dht();
    std::vector<uint8_t> out;
    out.reserve(j.size() + t.size());
    out.insert(out.end(), j.begin(), j.begin() + sos);
    out.insert(out.end(), t.begin(), t.end());
    out.insert(out.end(), j.begin() + sos, j.end());
    return out;
}

std::string hex(const std::vector<uint8_t> &d, size_t max) {
    std::string s;
    char b[4];
    for (size_t i = 0; i < d.size() && i < max; i++) {
        snprintf(b, sizeof b, "%02x ", d[i]);
        s += b;
    }
    if (!s.empty()) s.pop_back();
    return s;
}

bool decode(IWICImagingFactory *f, const std::vector<uint8_t> &j,
            std::vector<uint8_t> &pixels, int &w, int &h) {
    if (!f || j.empty()) return false;
    IWICStream *st = nullptr;
    IWICBitmapDecoder *dec = nullptr;
    IWICBitmapFrameDecode *fr = nullptr;
    IWICFormatConverter *cv = nullptr;
    bool ok = false;
    do {
        if (FAILED(f->CreateStream(&st))) break;
        if (FAILED(st->InitializeFromMemory((BYTE *) j.data(), (DWORD) j.size()))) break;
        if (FAILED(f->CreateDecoderFromStream(st, nullptr, WICDecodeMetadataCacheOnDemand, &dec))) break;
        if (FAILED(dec->GetFrame(0, &fr))) break;
        UINT uw = 0, uh = 0;
        if (FAILED(fr->GetSize(&uw, &uh)) || uw == 0 || uh == 0 || uw > 4096 || uh > 4096) break;
        if (FAILED(f->CreateFormatConverter(&cv))) break;
        if (FAILED(cv->Initialize(fr, GUID_WICPixelFormat32bppBGR, WICBitmapDitherTypeNone,
                                  nullptr, 0.0, WICBitmapPaletteTypeCustom))) break;
        pixels.resize((size_t) uw * uh * 4);
        if (FAILED(cv->CopyPixels(nullptr, uw * 4, (UINT) pixels.size(), pixels.data()))) break;
        w = (int) uw;
        h = (int) uh;
        ok = true;
    } while (false);
    release(cv);
    release(fr);
    release(dec);
    release(st);
    return ok;
}

bool encode(IWICImagingFactory *f, const std::vector<uint8_t> &pixels, int w, int h,
            float quality, std::vector<uint8_t> &out) {
    if (!f || w <= 0 || h <= 0 || pixels.size() < (size_t) w * h * 4) return false;
    IStream *mem = nullptr;
    IWICBitmapEncoder *enc = nullptr;
    IWICBitmapFrameEncode *fr = nullptr;
    IPropertyBag2 *props = nullptr;
    bool ok = false;
    do {
        if (FAILED(CreateStreamOnHGlobal(nullptr, TRUE, &mem))) break;
        if (FAILED(f->CreateEncoder(GUID_ContainerFormatJpeg, nullptr, &enc))) break;
        if (FAILED(enc->Initialize(mem, WICBitmapEncoderNoCache))) break;
        if (FAILED(enc->CreateNewFrame(&fr, &props))) break;
        if (props) {
            PROPBAG2 opt = {};
            opt.pstrName = (LPOLESTR) L"ImageQuality";
            VARIANT v = {};
            v.vt = VT_R4;
            v.fltVal = quality;
            props->Write(1, &opt, &v);
        }
        if (FAILED(fr->Initialize(props))) break;
        if (FAILED(fr->SetSize((UINT) w, (UINT) h))) break;
        WICPixelFormatGUID fmt = GUID_WICPixelFormat24bppBGR;
        if (FAILED(fr->SetPixelFormat(&fmt))) break;
        // JPEG has no alpha, so hand WIC 24-bit rows
        std::vector<uint8_t> rgb((size_t) w * h * 3);
        for (size_t i = 0, n = (size_t) w * h; i < n; i++) {
            rgb[i * 3] = pixels[i * 4];
            rgb[i * 3 + 1] = pixels[i * 4 + 1];
            rgb[i * 3 + 2] = pixels[i * 4 + 2];
        }
        if (FAILED(fr->WritePixels((UINT) h, (UINT) w * 3, (UINT) rgb.size(), rgb.data()))) break;
        if (FAILED(fr->Commit()) || FAILED(enc->Commit())) break;
        HGLOBAL hg = nullptr;
        if (FAILED(GetHGlobalFromStream(mem, &hg))) break;
        STATSTG st = {};
        if (FAILED(mem->Stat(&st, STATFLAG_NONAME))) break;
        void *p = GlobalLock(hg);
        if (!p) break;
        out.assign((uint8_t *) p, (uint8_t *) p + (size_t) st.cbSize.QuadPart);
        GlobalUnlock(hg);
        ok = !out.empty();
    } while (false);
    release(props);
    release(fr);
    release(enc);
    release(mem);
    return ok;
}

} // namespace jpeg
