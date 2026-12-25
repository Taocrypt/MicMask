// MicMask：airwindows 效果工厂与单声道包装（自写，GPL-3.0 随本项目；效果源码本身为 MIT，见 LICENSE）。
#include "aw_core.h"

#include <cstring>
#include <new>

#include "autogen_airwin/AQuickVoiceClip.h"
#include "autogen_airwin/Air4.h"
#include "autogen_airwin/BeziComp.h"
#include "autogen_airwin/ClearCoat.h"
#include "autogen_airwin/ConsoleLAChannel.h"
#include "autogen_airwin/ConsoleMCChannel.h"
#include "autogen_airwin/DeBess.h"
#include "autogen_airwin/Distance3.h"
#include "autogen_airwin/GlitchShifter.h"
#include "autogen_airwin/Inflamer.h"
#include "autogen_airwin/Pockey2.h"
#include "autogen_airwin/PurestWarm3.h"
#include "autogen_airwin/Pyewacket.h"
#include "autogen_airwin/SingleEndedTriode.h"
#include "autogen_airwin/Sweeten.h"
#include "autogen_airwin/TakeCare.h"
#include "autogen_airwin/TapeHack2.h"
#include "autogen_airwin/ToTape9.h"
#include "autogen_airwin/Tube2.h"
#include "autogen_airwin/VerbTiny.h"
#include "autogen_airwin/XBandpass.h"
#include "autogen_airwin/kPlate140.h"
#include "autogen_airwin/kStation.h"

namespace mmaw {

// X(名字)：名字既是类名也是命名空间名（airwinconsolidated::<名字>::<名字>）
#define MMAW_LIST(X)                                                                               \
    X(ToTape9) X(TapeHack2) X(ConsoleMCChannel) X(ConsoleLAChannel) X(PurestWarm3) X(Sweeten)      \
    X(Inflamer) X(SingleEndedTriode) X(Tube2) X(Pyewacket) X(BeziComp) X(Air4) X(DeBess)           \
    X(kPlate140) X(VerbTiny) X(ClearCoat) X(kStation) X(Distance3) X(AQuickVoiceClip) X(TakeCare)  \
    X(GlitchShifter) X(Pockey2) X(XBandpass)

static const char *const kNames[] = {
#define MMAW_NAME(N) #N,
    MMAW_LIST(MMAW_NAME)
#undef MMAW_NAME
    nullptr};

const char *const *names() { return kNames; }

AirwinConsolidatedBase *create(const char *name, float sr)
{
    if (!name)
        return nullptr;
    // 构造函数里有的效果会读 getSampleRate()（assert > 2000）；先把默认采样率设好
    AirwinConsolidatedBase::defaultSampleRate = sr;
    AirwinConsolidatedBase *p = nullptr;
#define MMAW_NEW(N)                                                                                \
    if (!p && std::strcmp(name, #N) == 0)                                                          \
        p = new (std::nothrow) airwinconsolidated::N::N(0);
    MMAW_LIST(MMAW_NEW)
#undef MMAW_NEW
    if (p)
        p->setSampleRate(sr);
    return p;
}

int numParams(const char *name)
{
    if (!name)
        return 0;
#define MMAW_NP(N)                                                                                 \
    if (std::strcmp(name, #N) == 0)                                                                \
        return airwinconsolidated::N::kNumParameters;
    MMAW_LIST(MMAW_NP)
#undef MMAW_NP
    return 0;
}

Mono::Mono(AirwinConsolidatedBase *f, int maxBlock) : fx(f), cap(maxBlock > 0 ? maxBlock : 480)
{
    inR = new float[cap];
    outL = new float[cap];
    outR = new float[cap];
}

Mono::~Mono()
{
    delete fx;
    delete[] inR;
    delete[] outL;
    delete[] outR;
}

int Mono::process(float *buf, int n)
{
    if (!fx || !buf)
        return 0;
    int off = 0, bad = 0;
    while (off < n) {
        int m = n - off;
        if (m > cap)
            m = cap;
        float *x = buf + off;
        // 右声道要一份独立拷贝：部分效果按声道交替读写输入缓冲，不能让 L、R 指向同一块
        std::memcpy(inR, x, sizeof(float) * m);
        float *in[2] = {x, inR};
        float *out[2] = {outL, outR};
        fx->processReplacing(in, out, m);
        for (int i = 0; i < m; i++) {
            float y = 0.5f * (outL[i] + outR[i]);
            // 防御：任何 NaN / Inf 直接置零（不让一个效果把整条发送链弄坏）
            if (!(y == y) || y > 1e6f || y < -1e6f) {
                y = 0.f;
                bad++;
            }
            x[i] = y;
        }
        off += m;
    }
    return bad;
}

} // namespace mmaw
