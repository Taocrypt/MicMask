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
// 第二、三批（2026-12-26）
#include "autogen_airwin/Podcast.h"
#include "autogen_airwin/PodcastDeluxe.h"
#include "autogen_airwin/ButterComp2.h"
#include "autogen_airwin/VariMu.h"
#include "autogen_airwin/DeHiss.h"
#include "autogen_airwin/ToneSlant.h"
#include "autogen_airwin/Isolator3.h"
#include "autogen_airwin/Chamber.h"
#include "autogen_airwin/Verbity.h"
#include "autogen_airwin/Ultralight2.h"
#include "autogen_airwin/ADT.h"
#include "autogen_airwin/Tube.h"
#include "autogen_airwin/Desk4.h"
#include "autogen_airwin/PurestDrive.h"
#include "autogen_airwin/Spiral2.h"
#include "autogen_airwin/Channel9.h"
#include "autogen_airwin/PitchNasty.h"
#include "autogen_airwin/Vibrato.h"
#include "autogen_airwin/ChorusEnsemble.h"
#include "autogen_airwin/Melt.h"
#include "autogen_airwin/DeRez4.h"
#include "autogen_airwin/BitGlitter.h"
#include "autogen_airwin/PocketVerbs.h"
#include "autogen_airwin/Dubly3.h"
#include "autogen_airwin/Silhouette.h"
#include "autogen_airwin/Gringer.h"
#include "autogen_airwin/Wolfbot.h"
#include "autogen_airwin/Nikola.h"
#include "autogen_airwin/Fracture2.h"
#include "autogen_airwin/Disintegrate.h"
#include "autogen_airwin/DeRez5.h"
#include "autogen_airwin/Cabs2.h"
#include "autogen_airwin/LeadAmp.h"
#include "autogen_airwin/ZRegion2.h"
#include "autogen_airwin/YBandpass.h"
#include "autogen_airwin/TapeDelay2.h"
#include "autogen_airwin/PitchDelay.h"
#include "autogen_airwin/PurestEcho.h"
#include "autogen_airwin/MV2.h"
#include "autogen_airwin/Infinity2.h"
#include "autogen_airwin/Ensemble.h"
#include "autogen_airwin/Hombre.h"
#include "autogen_airwin/Tremolo.h"
#include "autogen_airwin/TremoSquare.h"
#include "autogen_airwin/Pop2.h"
#include "autogen_airwin/Swell.h"
#include "autogen_airwin/Point.h"
#include "autogen_airwin/Compresaturator.h"
#include "autogen_airwin/BlockParty.h"
#include "autogen_airwin/DigitalBlack.h"
#include "autogen_airwin/Baxandall2.h"
#include "autogen_airwin/SmoothEQ3.h"
#include "autogen_airwin/Hull2.h"
#include "autogen_airwin/ResEQ2.h"
#include "autogen_airwin/Aura.h"
#include "autogen_airwin/Density3.h"
#include "autogen_airwin/Mojo.h"
#include "autogen_airwin/Focus.h"
#include "autogen_airwin/Coils2.h"
#include "autogen_airwin/Interstage.h"
#include "autogen_airwin/TubeDesk.h"

namespace mmaw {

// X(名字)：名字既是类名也是命名空间名（airwinconsolidated::<名字>::<名字>）
#define MMAW_LIST(X)                                                                               \
    X(ToTape9) X(TapeHack2) X(ConsoleMCChannel) X(ConsoleLAChannel) X(PurestWarm3) X(Sweeten)      \
    X(Inflamer) X(SingleEndedTriode) X(Tube2) X(Pyewacket) X(BeziComp) X(Air4) X(DeBess)           \
    X(kPlate140) X(VerbTiny) X(ClearCoat) X(kStation) X(Distance3) X(AQuickVoiceClip) X(TakeCare)  \
    X(GlitchShifter) X(Pockey2) X(XBandpass)                                                       \
    X(Podcast) X(PodcastDeluxe) X(ButterComp2) X(VariMu) X(DeHiss) X(ToneSlant) X(Isolator3)       \
    X(Chamber) X(Verbity) X(Ultralight2) X(ADT) X(Tube) X(Desk4) X(PurestDrive) X(Spiral2)         \
    X(Channel9) X(PitchNasty) X(Vibrato) X(ChorusEnsemble) X(Melt) X(DeRez4) X(BitGlitter)         \
    X(PocketVerbs) X(Dubly3) X(Silhouette) X(Gringer) X(Wolfbot) X(Nikola) X(Fracture2)            \
    X(Disintegrate) X(DeRez5) X(Cabs2) X(LeadAmp) X(ZRegion2) X(YBandpass) X(TapeDelay2)           \
    X(PitchDelay) X(PurestEcho) X(MV2) X(Infinity2) X(Ensemble) X(Hombre) X(Tremolo)               \
    X(TremoSquare) X(Pop2) X(Swell) X(Point) X(Compresaturator) X(BlockParty) X(DigitalBlack)      \
    X(Baxandall2) X(SmoothEQ3) X(Hull2) X(ResEQ2) X(Aura) X(Density3) X(Mojo) X(Focus) X(Coils2)   \
    X(Interstage) X(TubeDesk)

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
            // 次正规数输出直接置 0（Chamber / Dubly3 / YBandpass / Cabs2 等在个别参数下会输出 1e-38 以下的样本，后级逐样本运算会被拖慢；
            // 这个量级远低于 24 位量化，听不出差别。正常样本不受影响）
            else if (y != 0.f && y < 1.17549435e-38f && y > -1.17549435e-38f)
                y = 0.f;
            x[i] = y;
        }
        off += m;
    }
    return bad;
}

} // namespace mmaw
