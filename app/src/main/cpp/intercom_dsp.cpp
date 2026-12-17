#include <jni.h>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <vector>

#ifdef HAS_RNNOISE
extern "C" {
#include "rnnoise.h"
}
#endif

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kSampleRate = 16000.0f;
constexpr int kFrameSamples = 320;      // 20 ms @ 16 kHz
constexpr int kFftSize = 256;           // 16 ms window
constexpr int kFftHop = 128;            // 50% overlap (8 ms)
constexpr int kFftBins = kFftSize / 2 + 1;

inline float clampf(float v, float lo, float hi) {
    return (v < lo) ? lo : ((v > hi) ? hi : v);
}

// ============================================================================
// Direct Form II Transposed Biquad Filter
// ============================================================================
struct Biquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() { z1 = 0.0f; z2 = 0.0f; }

    void setHighPass(float fs, float fc, float q) {
        fc = clampf(fc, 40.0f, fs * 0.45f);
        float w0 = 2.0f * kPi * fc / fs;
        float cosw = std::cos(w0);
        float sinw = std::sin(w0);
        float alpha = sinw / (2.0f * q);

        float a0 = 1.0f + alpha;
        b0 = ((1.0f + cosw) * 0.5f) / a0;
        b1 = (-(1.0f + cosw)) / a0;
        b2 = ((1.0f + cosw) * 0.5f) / a0;
        a1 = (-2.0f * cosw) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void setLowPass(float fs, float fc, float q) {
        fc = clampf(fc, 200.0f, fs * 0.45f);
        float w0 = 2.0f * kPi * fc / fs;
        float cosw = std::cos(w0);
        float sinw = std::sin(w0);
        float alpha = sinw / (2.0f * q);

        float a0 = 1.0f + alpha;
        b0 = ((1.0f - cosw) * 0.5f) / a0;
        b1 = (1.0f - cosw) / a0;
        b2 = ((1.0f - cosw) * 0.5f) / a0;
        a1 = (-2.0f * cosw) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void setPeakingEq(float fs, float fc, float q, float gainDb) {
        float A = std::pow(10.0f, gainDb / 40.0f);
        float w0 = 2.0f * kPi * fc / fs;
        float cosw = std::cos(w0);
        float sinw = std::sin(w0);
        float alpha = sinw / (2.0f * q);

        float a0 = 1.0f + alpha / A;
        b0 = (1.0f + alpha * A) / a0;
        b1 = (-2.0f * cosw) / a0;
        b2 = (1.0f - alpha * A) / a0;
        a1 = (-2.0f * cosw) / a0;
        a2 = (1.0f - alpha / A) / a0;
    }

    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

// ============================================================================
// In-Place Radix-2 FFT (N = 256)
// ============================================================================
void fftRadix2(float* re, float* im, int n, bool inverse) {
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        float ang = (inverse ? 2.0f : -2.0f) * kPi / static_cast<float>(len);
        float wlenRe = std::cos(ang);
        float wlenIm = std::sin(ang);
        for (int i = 0; i < n; i += len) {
            float wRe = 1.0f, wIm = 0.0f;
            int half = len >> 1;
            for (int j = 0; j < half; ++j) {
                float uRe = re[i + j];
                float uIm = im[i + j];
                float vRe = re[i + j + half] * wRe - im[i + j + half] * wIm;
                float vIm = re[i + j + half] * wIm + im[i + j + half] * wRe;
                re[i + j] = uRe + vRe;
                im[i + j] = uIm + vIm;
                re[i + j + half] = uRe - vRe;
                im[i + j + half] = uIm - vIm;
                float nextRe = wRe * wlenRe - wIm * wlenIm;
                wIm = wRe * wlenIm + wIm * wlenRe;
                wRe = nextRe;
            }
        }
    }
    if (inverse) {
        float invN = 1.0f / static_cast<float>(n);
        for (int i = 0; i < n; ++i) {
            re[i] *= invN;
            im[i] *= invN;
        }
    }
}

// ============================================================================
// STFT Spectral Wiener Voice Isolator + Narrowband Horn Suppressor
// ============================================================================
struct SpectralIsolator {
    float window[kFftSize];
    float noisePsd[kFftBins];
    float prevGain[kFftBins];

    float inFifo[kFftSize];
    float overlapAdd[kFftSize];
    std::vector<float> inQueue;
    std::vector<float> outQueue;

    float lastVoiceProb = 0.0f;
    bool lastHornDetected = false;
    bool initialized = false;

    SpectralIsolator() {
        for (int i = 0; i < kFftSize; ++i) {
            float hann = 0.5f * (1.0f - std::cos(2.0f * kPi * i / kFftSize));
            window[i] = std::sqrt(hann); // sqrt-Hann analysis + synthesis = exact COLA
        }
        reset();
    }

    void reset() {
        std::memset(inFifo, 0, sizeof(inFifo));
        std::memset(overlapAdd, 0, sizeof(overlapAdd));
        for (int k = 0; k < kFftBins; ++k) {
            noisePsd[k] = 1e-5f;
            prevGain[k] = 1.0f;
        }
        inQueue.clear();
        outQueue.clear();
        outQueue.assign(kFftHop, 0.0f); // Initial 8ms prime latency
        initialized = false;
        lastVoiceProb = 0.0f;
        lastHornDetected = false;
    }

    void processHop(float strength, int hornShieldMode) {
        float re[kFftSize];
        float im[kFftSize];
        for (int i = 0; i < kFftSize; ++i) {
            re[i] = inFifo[i] * window[i];
            im[i] = 0.0f;
        }
        fftRadix2(re, im, kFftSize, false);

        float magSq[kFftBins];
        float speechEnergy = 0.0f;
        float windEnergy = 0.0f;
        float speechSnrSum = 0.0f;
        int speechBinCount = 0;

        for (int k = 0; k < kFftBins; ++k) {
            float p = re[k] * re[k] + im[k] * im[k];
            magSq[k] = p;
            if (!initialized) {
                noisePsd[k] = std::min(p, 0.002f) + 1e-6f;
            }
            if (k >= 1 && k <= 4) {
                windEnergy += p;
            } else if (k >= 5 && k <= 54) { // ~312 Hz - 3375 Hz
                speechEnergy += p;
                float snr = p / (noisePsd[k] + 1e-7f);
                if (snr > 2.2f) {
                    speechSnrSum += clampf(snr - 1.0f, 0.0f, 15.0f);
                }
                speechBinCount++;
            }
        }
        initialized = true;

        float ratioVoiceVsWind = speechEnergy / (speechEnergy + windEnergy * 1.4f + 1e-7f);
        float avgSnr = (speechBinCount > 0) ? (speechSnrSum / speechBinCount) : 0.0f;
        float snrProb = clampf(avgSnr / 3.2f, 0.0f, 1.0f);
        float voiceProb = clampf(snrProb * (0.35f + 0.65f * ratioVoiceVsWind), 0.0f, 1.0f);
        lastVoiceProb = 0.7f * lastVoiceProb + 0.3f * voiceProb;

        // Update noise floor per bin (slower when human speech is active)
        float riseAlpha = (lastVoiceProb > 0.45f) ? 0.008f : 0.08f;
        float fallAlpha = 0.22f;
        for (int k = 0; k < kFftBins; ++k) {
            float alpha = (magSq[k] < noisePsd[k]) ? fallAlpha : riseAlpha;
            noisePsd[k] = (1.0f - alpha) * noisePsd[k] + alpha * magSq[k];
            if (noisePsd[k] < 1e-7f) noisePsd[k] = 1e-7f;
        }

        // Narrowband horn peak suppression (sharp single-tone spikes in 400 - 2800 Hz)
        bool hornHit = false;
        float hornNotch[kFftBins];
        for (int k = 0; k < kFftBins; ++k) hornNotch[k] = 1.0f;

        if (hornShieldMode > 0) {
            float hornRatioLimit = (hornShieldMode >= 2) ? 14.0f : 24.0f;
            float hornCutGain = (hornShieldMode >= 2) ? 0.18f : 0.35f;
            for (int k = 7; k <= 46; ++k) {
                float localAvg = (magSq[k - 3] + magSq[k - 2] + magSq[k + 2] + magSq[k + 3]) * 0.25f + 1e-7f;
                if (magSq[k] > localAvg * hornRatioLimit && magSq[k] > 0.08f) {
                    hornHit = true;
                    hornNotch[k] = hornCutGain;
                    hornNotch[k - 1] = std::min(hornNotch[k - 1], hornCutGain + 0.2f);
                    hornNotch[k + 1] = std::min(hornNotch[k + 1], hornCutGain + 0.2f);
                }
            }
        }
        lastHornDetected = hornHit;

        // Compute Wiener spectral gains
        float oversub = 1.0f + 1.8f * strength;
        float gainFloor = 1.0f - 0.90f * strength;
        if (gainFloor < 0.08f) gainFloor = 0.08f;

        for (int k = 0; k < kFftBins; ++k) {
            float p = magSq[k];
            float n = noisePsd[k] * oversub;
            // Extra suppression for sub-voice wind rumble bins
            if (k <= 4) n *= 2.0f;
            float targetGain = (p > n) ? ((p - n) / (p + 1e-7f)) : gainFloor;
            targetGain = clampf(targetGain, gainFloor, 1.0f);
            targetGain *= hornNotch[k];

            float smoothed = 0.60f * prevGain[k] + 0.40f * targetGain;
            prevGain[k] = smoothed;

            re[k] *= smoothed;
            im[k] *= smoothed;
            if (k > 0 && k < kFftSize / 2) {
                int sym = kFftSize - k;
                re[sym] *= smoothed;
                im[sym] *= smoothed;
            }
        }

        fftRadix2(re, im, kFftSize, true);

        for (int i = 0; i < kFftSize; ++i) {
            overlapAdd[i] += re[i] * window[i];
        }
        for (int i = 0; i < kFftHop; ++i) {
            outQueue.push_back(overlapAdd[i]);
        }
        std::memmove(overlapAdd, overlapAdd + kFftHop, kFftHop * sizeof(float));
        std::memset(overlapAdd + kFftHop, 0, kFftHop * sizeof(float));
    }

    void processBlock(float* samples, int count, float strength, int hornShieldMode) {
        for (int i = 0; i < count; ++i) {
            inQueue.push_back(samples[i]);
        }
        while (static_cast<int>(inQueue.size()) >= kFftHop) {
            std::memmove(inFifo, inFifo + kFftHop, kFftHop * sizeof(float));
            std::memcpy(inFifo + kFftHop, inQueue.data(), kFftHop * sizeof(float));
            inQueue.erase(inQueue.begin(), inQueue.begin() + kFftHop);
            processHop(strength, hornShieldMode);
        }
        if (static_cast<int>(outQueue.size()) >= count) {
            std::memcpy(samples, outQueue.data(), count * sizeof(float));
            outQueue.erase(outQueue.begin(), outQueue.begin() + count);
        }
    }
};

// ============================================================================
// Complete 5-Stage Intercom Helmet Voice DSP Processor
// ============================================================================
class IntercomDspProcessor {
public:
    // Parameters
    float micGain = 1.5f;
    float windCutHz = 280.0f;
    float aiStrength = 0.90f;      // 0..1
    float clarityEq = 0.65f;       // 0..1
    float voxMarginDb = 9.0f;      // 4..20 dB above ambient floor
    int hornShieldMode = 1;        // 0=OFF, 1=MEDIUM, 2=MAX
    bool voxEnabled = true;
    bool rawBypass = false;

    // 4th-order Butterworth HPF (2 cascaded biquads) + LPF + Presence EQ + Mud Cut
    Biquad hpf1, hpf2, lpf, mudEq, presenceEq;
    SpectralIsolator spectral;

#ifdef HAS_RNNOISE
    DenoiseState* rnnoiseState = nullptr;
    float prevUpSample = 0.0f;
    float prevDownSample = 0.0f;
#endif

    // Compressor / Limiter state
    float compEnv = 0.0f;
    float compGain = 1.0f;

    // Adaptive VOX & Fade state
    float ambientFloorDb = -52.0f;
    int voxHoldFrames = 0;
    float gateGain = 0.0f;

    IntercomDspProcessor() {
#ifdef HAS_RNNOISE
        rnnoiseState = rnnoise_create(nullptr);
#endif
        recomputeFilters();
    }

    ~IntercomDspProcessor() {
#ifdef HAS_RNNOISE
        if (rnnoiseState) {
            rnnoise_destroy(rnnoiseState);
            rnnoiseState = nullptr;
        }
#endif
    }

    void updateConfig(float gain, float windHz, float ai, float clarity,
                      float voxMargin, int hornMode, bool voxOn, bool bypass) {
        micGain = clampf(gain, 0.5f, 3.0f);
        bool filterDirty = (std::fabs(windCutHz - windHz) > 1.0f) ||
                           (std::fabs(clarityEq - clarity) > 0.01f);
        windCutHz = clampf(windHz, 120.0f, 450.0f);
        aiStrength = clampf(ai, 0.0f, 1.0f);
        clarityEq = clampf(clarity, 0.0f, 1.0f);
        voxMarginDb = clampf(voxMargin, 3.0f, 24.0f);
        hornShieldMode = std::max(0, std::min(2, hornMode));
        voxEnabled = voxOn;
        rawBypass = bypass;

        if (filterDirty) {
            recomputeFilters();
        }
    }

    void recomputeFilters() {
        // 4th-order Butterworth HPF Q values
        hpf1.setHighPass(kSampleRate, windCutHz, 0.5411961f);
        hpf2.setHighPass(kSampleRate, windCutHz, 1.3065630f);
        lpf.setLowPass(kSampleRate, 3600.0f, 0.70710678f);

        // Helmet clarity: cut 360 Hz boxy resonance, boost 2.2 kHz crisp speech presence
        mudEq.setPeakingEq(kSampleRate, 360.0f, 1.2f, -3.5f * clarityEq);
        presenceEq.setPeakingEq(kSampleRate, 2200.0f, 1.05f, 7.2f * clarityEq);
    }

    bool processFrame(int16_t* pcm, int count, int32_t* telemetry) {
        if (count <= 0 || count > 1024) return false;

        float buf[1024];
#ifdef HAS_RNNOISE
        float dry[1024];
#endif

        // Convert int16 -> float [-1, 1] and apply Snug-Helmet Mic Gain
        for (int i = 0; i < count; ++i) {
            float s = (static_cast<float>(pcm[i]) / 32768.0f) * micGain;
            buf[i] = clampf(s, -1.5f, 1.5f);
#ifdef HAS_RNNOISE
            dry[i] = buf[i];
#endif
        }

        float voiceProb = 0.65f;
        bool hornDucking = false;

        if (!rawBypass) {
            // Stage 1: Steep 4th-order Wind Rumble HPF + Wind Hiss LPF
            for (int i = 0; i < count; ++i) {
                float x = hpf1.process(buf[i]);
                x = hpf2.process(x);
                x = lpf.process(x);
                buf[i] = x;
#ifdef HAS_RNNOISE
                dry[i] = x;
#endif
            }

            // Stage 2: Neural Voice Isolation (RNNoise) +/or Spectral Wiener + Horn Notch
#ifdef HAS_RNNOISE
            if (rnnoiseState != nullptr && count == kFrameSamples && aiStrength > 0.02f) {
                // Upsample 16 kHz (320) -> 48 kHz (960) in RNNoise [-32768, 32767] scale
                float up48[960];
                float prev = prevUpSample;
                for (int i = 0; i < kFrameSamples; ++i) {
                    float cur = buf[i] * 32768.0f;
                    up48[i * 3 + 0] = prev + (cur - prev) * (1.0f / 3.0f);
                    up48[i * 3 + 1] = prev + (cur - prev) * (2.0f / 3.0f);
                    up48[i * 3 + 2] = cur;
                    prev = cur;
                }
                prevUpSample = prev;

                float out48[960];
                float vad1 = rnnoise_process_frame(rnnoiseState, out48, up48);
                float vad2 = rnnoise_process_frame(rnnoiseState, out48 + 480, up48 + 480);
                voiceProb = clampf((vad1 + vad2) * 0.5f, 0.0f, 1.0f);

                // Anti-aliased 3:1 downsample back to 16 kHz
                float prevOut = prevDownSample;
                for (int i = 0; i < kFrameSamples; ++i) {
                    float s0 = (i == 0) ? prevOut : out48[i * 3 - 1];
                    float s1 = out48[i * 3 + 0];
                    float s2 = out48[i * 3 + 1];
                    float clean = (0.25f * s0 + 0.5f * s1 + 0.25f * s2) / 32768.0f;
                    buf[i] = dry[i] * (1.0f - aiStrength) + clean * aiStrength;
                }
                prevDownSample = out48[959];

                // If Horn Shield is MAX, also run light narrowband horn check
                if (hornShieldMode >= 2) {
                    spectral.processBlock(buf, count, 0.25f, hornShieldMode);
                    hornDucking = spectral.lastHornDetected;
                }
            } else {
                spectral.processBlock(buf, count, aiStrength, hornShieldMode);
                voiceProb = spectral.lastVoiceProb;
                hornDucking = spectral.lastHornDetected;
            }
#else
            if (aiStrength > 0.02f || hornShieldMode > 0) {
                spectral.processBlock(buf, count, aiStrength, hornShieldMode);
                voiceProb = spectral.lastVoiceProb;
                hornDucking = spectral.lastHornDetected;
            }
#endif

            // Stage 3: Helmet Voice Clarity EQ (Presence Boost + Boxy Cut)
            if (clarityEq > 0.02f) {
                for (int i = 0; i < count; ++i) {
                    float x = mudEq.process(buf[i]);
                    buf[i] = presenceEq.process(x);
                }
            }

            // Stage 4: Wind Distortion & Horn Spike Soft-Knee Limiter
            float threshold = 0.92f;
            float ratio = 1.5f;
            if (hornShieldMode == 1) {
                threshold = 0.44f;
                ratio = 4.5f;
            } else if (hornShieldMode == 2) {
                threshold = 0.28f;
                ratio = 8.0f;
            }

            const float atkCoeff = 0.06f;  // ~1.5 ms fast attack
            const float relCoeff = 0.0012f; // ~55 ms smooth release
            float minCompGain = 1.0f;

            for (int i = 0; i < count; ++i) {
                float absVal = std::fabs(buf[i]);
                if (absVal > compEnv) {
                    compEnv += atkCoeff * (absVal - compEnv);
                } else {
                    compEnv += relCoeff * (absVal - compEnv);
                }

                float desiredGain = 1.0f;
                if (compEnv > threshold) {
                    float over = compEnv / threshold;
                    float compressed = std::pow(over, 1.0f / ratio);
                    desiredGain = compressed / over;
                }
                compGain = 0.85f * compGain + 0.15f * desiredGain;
                if (compGain < minCompGain) minCompGain = compGain;

                // Soft tanh saturation prevents harsh digital clipping on wind blasts
                float out = buf[i] * compGain;
                if (std::fabs(out) > 0.82f) {
                    out = std::tanh(out);
                }
                buf[i] = out;
            }

            if (minCompGain < 0.58f) {
                hornDucking = true;
            }
        }

        // Compute Frame RMS in dBFS
        double sumSq = 0.0;
        for (int i = 0; i < count; ++i) {
            sumSq += static_cast<double>(buf[i]) * static_cast<double>(buf[i]);
        }
        float rms = std::sqrt(static_cast<float>(sumSq / count) + 1e-9f);
        float frameDb = 20.0f * std::log10(rms + 1e-6f);

        // Adaptive Ambient Noise Floor Tracking
        if (frameDb < ambientFloorDb) {
            ambientFloorDb = 0.88f * ambientFloorDb + 0.12f * frameDb;
        } else if (voiceProb < 0.35f) {
            ambientFloorDb = 0.985f * ambientFloorDb + 0.015f * frameDb;
        }
        ambientFloorDb = clampf(ambientFloorDb, -68.0f, -18.0f);

        // Stage 5: Smart Human-Voice VOX Gate + Smooth 10ms Fade-In/Fade-Out
        float snrDb = frameDb - ambientFloorDb;
        bool speechTrigger = (voiceProb >= 0.38f && snrDb >= voxMarginDb) ||
                             (snrDb >= (voxMarginDb + 8.0f));

        if (speechTrigger) {
            voxHoldFrames = 24; // 480 ms hold so sentences never chop
        } else if (voxHoldFrames > 0) {
            voxHoldFrames--;
        }

        bool gateOpen = rawBypass || !voxEnabled || (voxHoldFrames > 0);
        float targetGate = gateOpen ? 1.0f : 0.0f;

        // Smooth 10ms ramp (160 samples) to prevent click/pop
        float rampStep = 1.0f / 160.0f;
        for (int i = 0; i < count; ++i) {
            if (gateGain < targetGate) {
                gateGain = std::min(targetGate, gateGain + rampStep);
            } else if (gateGain > targetGate) {
                gateGain = std::max(targetGate, gateGain - rampStep);
            }
            float finalSample = clampf(buf[i] * gateGain, -0.999f, 0.999f);
            pcm[i] = static_cast<int16_t>(finalSample * 32767.0f);
        }

        // Fill telemetry: [micLevel 0..100, voiceProb 0..100, noiseFloor 0..100, gateOpen 0/1, hornDuck 0/1]
        if (telemetry != nullptr) {
            int micLevel = static_cast<int>(clampf((frameDb + 58.0f) * (100.0f / 52.0f), 0.0f, 100.0f));
            int voicePct = static_cast<int>(clampf(voiceProb * 100.0f, 0.0f, 100.0f));
            int floorPct = static_cast<int>(clampf((ambientFloorDb + 68.0f) * (100.0f / 50.0f), 0.0f, 100.0f));
            telemetry[0] = micLevel;
            telemetry[1] = voicePct;
            telemetry[2] = floorPct;
            telemetry[3] = gateOpen ? 1 : 0;
            telemetry[4] = hornDucking ? 1 : 0;
        }

        return gateOpen;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeCreate(JNIEnv*, jobject) {
    auto* proc = new IntercomDspProcessor();
    return reinterpret_cast<jlong>(proc);
}

JNIEXPORT void JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* proc = reinterpret_cast<IntercomDspProcessor*>(handle);
    delete proc;
}

JNIEXPORT void JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeUpdateConfig(
    JNIEnv*, jobject, jlong handle,
    jfloat micGain, jfloat windCutHz, jfloat aiStrength, jfloat clarityEq,
    jfloat voxMarginDb, jint hornShieldMode, jboolean voxEnabled, jboolean rawBypass) {
    auto* proc = reinterpret_cast<IntercomDspProcessor*>(handle);
    if (!proc) return;
    proc->updateConfig(micGain, windCutHz, aiStrength, clarityEq,
                       voxMarginDb, hornShieldMode, voxEnabled == JNI_TRUE, rawBypass == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeProcessFrame(
    JNIEnv* env, jobject, jlong handle,
    jshortArray pcmArray, jint numSamples, jintArray telemetryArray) {
    auto* proc = reinterpret_cast<IntercomDspProcessor*>(handle);
    if (!proc || !pcmArray) return JNI_FALSE;

    jshort* pcm = env->GetShortArrayElements(pcmArray, nullptr);
    jint* tele = telemetryArray ? env->GetIntArrayElements(telemetryArray, nullptr) : nullptr;

    bool gateOpen = proc->processFrame(reinterpret_cast<int16_t*>(pcm), numSamples,
                                       reinterpret_cast<int32_t*>(tele));

    env->ReleaseShortArrayElements(pcmArray, pcm, 0);
    if (telemetryArray && tele) {
        env->ReleaseIntArrayElements(telemetryArray, tele, 0);
    }
    return gateOpen ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeIsRnnoiseEnabled(JNIEnv*, jobject) {
#ifdef HAS_RNNOISE
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

} // extern "C"
