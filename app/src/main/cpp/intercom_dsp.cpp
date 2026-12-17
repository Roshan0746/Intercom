#include <jni.h>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <mutex>
#include <vector>

#ifdef HAS_RNNOISE
extern "C" {
#include "rnnoise.h"
}
#endif

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kSampleRate = 16000.0f;
constexpr int kFrameSamples = 320;
constexpr int kFftSize = 256;
constexpr int kFftHop = 128;
constexpr int kFftBins = kFftSize / 2 + 1;

constexpr int AUDIO_ROUTE_BOTH_60_40 = 0;
constexpr int AUDIO_ROUTE_SPLIT_LR = 1;

inline float clampf(float v, float lo, float hi) {
    return (v < lo) ? lo : ((v > hi) ? hi : v);
}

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

struct SpectralIsolator {
    float window[kFftSize];
    float noisePsd[kFftBins];
    float prevGain[kFftBins];
    float inFifo[kFftSize];
    float overlapAdd[kFftSize];
    float re[kFftSize];
    float im[kFftSize];
    float magSq[kFftBins];
    float hornNotch[kFftBins];

    std::vector<float> inQueue;
    std::vector<float> outQueue;

    float lastVoiceProb = 0.0f;
    bool lastHornDetected = false;
    bool initialized = false;

    SpectralIsolator() {
        for (int i = 0; i < kFftSize; ++i) {
            float hann = 0.5f * (1.0f - std::cos(2.0f * kPi * i / kFftSize));
            window[i] = std::sqrt(hann);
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
        outQueue.assign(kFftHop, 0.0f);
        initialized = false;
        lastVoiceProb = 0.0f;
        lastHornDetected = false;
    }

    void processHop(float strength, int hornShieldMode) {
        for (int i = 0; i < kFftSize; ++i) {
            re[i] = inFifo[i] * window[i];
            im[i] = 0.0f;
        }
        fftRadix2(re, im, kFftSize, false);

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
            } else if (k >= 5 && k <= 54) {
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

        float riseAlpha = (lastVoiceProb > 0.45f) ? 0.008f : 0.08f;
        float fallAlpha = 0.22f;
        for (int k = 0; k < kFftBins; ++k) {
            float alpha = (magSq[k] < noisePsd[k]) ? fallAlpha : riseAlpha;
            noisePsd[k] = (1.0f - alpha) * noisePsd[k] + alpha * magSq[k];
            if (noisePsd[k] < 1e-7f) noisePsd[k] = 1e-7f;
        }

        bool hornHit = false;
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

        float oversub = 1.0f + 1.8f * strength;
        float gainFloor = 1.0f - 0.90f * strength;
        if (gainFloor < 0.08f) gainFloor = 0.08f;

        for (int k = 0; k < kFftBins; ++k) {
            float p = magSq[k];
            float n = noisePsd[k] * oversub;
            if (k <= 4) n *= 2.0f;
            float targetGain = (p > n) ? ((p - n) / (p + 1e-7f)) : gainFloor;
            targetGain = clampf(targetGain, gainFloor, 1.0f) * hornNotch[k];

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

class IntercomDspProcessor {
public:
    std::mutex txMtx;
    std::mutex mixMtx;

    float micGain = 1.6f;
    float windCutHz = 320.0f;
    float aiStrength = 0.90f;
    float clarityEq = 0.70f;
    float voxMarginDb = 10.0f;
    int hornShieldMode = 2;
    bool voxEnabled = true;
    bool rawBypass = false;

    float buf[1024]{};
#ifdef HAS_RNNOISE
    float dry[1024]{};
    float up48[960]{};
    float out48[960]{};
    DenoiseState* rnnoiseState = nullptr;
    float prevUpSample = 0.0f;
    float prevDownSample = 0.0f;
#endif

    Biquad hpf1, hpf2, lpf, mudEq, presenceEq;
    SpectralIsolator spectral;

    Biquad musicPunchBass, musicOpenTreble, musicVoiceCarveEq;
    float lastCarveDb = 999.0f;
    float duckGain = 1.0f;

    float compEnv = 0.0f;
    float compGain = 1.0f;
    float ambientFloorDb = -52.0f;
    int voxHoldFrames = 0;
    float gateGain = 0.0f;

    IntercomDspProcessor() {
#ifdef HAS_RNNOISE
        rnnoiseState = rnnoise_create(nullptr);
#endif
        recomputeFilters();
        musicPunchBass.setPeakingEq(kSampleRate, 150.0f, 0.85f, 3.0f);
        musicOpenTreble.setPeakingEq(kSampleRate, 2800.0f, 1.0f, 3.5f);
        musicVoiceCarveEq.setPeakingEq(kSampleRate, 1650.0f, 0.95f, -3.5f);
        lastCarveDb = -3.5f;
    }

    ~IntercomDspProcessor() {
        std::lock_guard<std::mutex> lock(txMtx);
#ifdef HAS_RNNOISE
        if (rnnoiseState) {
            rnnoise_destroy(rnnoiseState);
            rnnoiseState = nullptr;
        }
#endif
    }

    void updateConfig(float gain, float windHz, float ai, float clarity,
                      float voxMargin, int hornMode, bool voxOn, bool bypass) {
        std::lock_guard<std::mutex> lock(txMtx);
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
        hpf1.setHighPass(kSampleRate, windCutHz, 0.5411961f);
        hpf2.setHighPass(kSampleRate, windCutHz, 1.3065630f);
        lpf.setLowPass(kSampleRate, 3600.0f, 0.70710678f);
        mudEq.setPeakingEq(kSampleRate, 360.0f, 1.2f, -3.5f * clarityEq);
        presenceEq.setPeakingEq(kSampleRate, 2200.0f, 1.05f, 7.2f * clarityEq);
    }

    bool processFrame(int16_t* pcm, int count, int32_t* telemetry) {
        std::lock_guard<std::mutex> lock(txMtx);
        if (count <= 0 || count > 1024) return false;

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
            for (int i = 0; i < count; ++i) {
                float x = hpf1.process(buf[i]);
                x = hpf2.process(x);
                x = lpf.process(x);
                buf[i] = x;
#ifdef HAS_RNNOISE
                dry[i] = x;
#endif
            }

#ifdef HAS_RNNOISE
            if (rnnoiseState != nullptr && count == kFrameSamples && aiStrength > 0.02f) {
                float prev = prevUpSample;
                for (int i = 0; i < kFrameSamples; ++i) {
                    float cur = buf[i] * 32768.0f;
                    up48[i * 3 + 0] = prev + (cur - prev) * (1.0f / 3.0f);
                    up48[i * 3 + 1] = prev + (cur - prev) * (2.0f / 3.0f);
                    up48[i * 3 + 2] = cur;
                    prev = cur;
                }
                prevUpSample = prev;

                float vad1 = rnnoise_process_frame(rnnoiseState, out48, up48);
                float vad2 = rnnoise_process_frame(rnnoiseState, out48 + 480, up48 + 480);
                voiceProb = clampf((vad1 + vad2) * 0.5f, 0.0f, 1.0f);

                float prevOut = prevDownSample;
                for (int i = 0; i < kFrameSamples; ++i) {
                    float s0 = (i == 0) ? prevOut : out48[i * 3 - 1];
                    float s1 = out48[i * 3 + 0];
                    float s2 = out48[i * 3 + 1];
                    float clean = (0.25f * s0 + 0.5f * s1 + 0.25f * s2) / 32768.0f;
                    buf[i] = dry[i] * (1.0f - aiStrength) + clean * aiStrength;
                }
                prevDownSample = out48[959];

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

            if (clarityEq > 0.02f) {
                for (int i = 0; i < count; ++i) {
                    float x = mudEq.process(buf[i]);
                    buf[i] = presenceEq.process(x);
                }
            }

            float threshold = 0.92f;
            float ratio = 1.5f;
            if (hornShieldMode == 1) {
                threshold = 0.44f;
                ratio = 4.5f;
            } else if (hornShieldMode == 2) {
                threshold = 0.28f;
                ratio = 8.0f;
            }

            const float atkCoeff = 0.06f;
            const float relCoeff = 0.0012f;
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

        double sumSq = 0.0;
        for (int i = 0; i < count; ++i) {
            sumSq += static_cast<double>(buf[i]) * static_cast<double>(buf[i]);
        }
        float rms = std::sqrt(static_cast<float>(sumSq / count) + 1e-9f);
        float frameDb = 20.0f * std::log10(rms + 1e-6f);

        if (frameDb < ambientFloorDb) {
            ambientFloorDb = 0.88f * ambientFloorDb + 0.12f * frameDb;
        } else if (voiceProb < 0.35f) {
            ambientFloorDb = 0.985f * ambientFloorDb + 0.015f * frameDb;
        }
        ambientFloorDb = clampf(ambientFloorDb, -68.0f, -18.0f);

        float snrDb = frameDb - ambientFloorDb;
        bool speechTrigger = (voiceProb >= 0.38f && snrDb >= voxMarginDb) ||
                             (snrDb >= (voxMarginDb + 8.0f));

        if (speechTrigger) {
            voxHoldFrames = 24;
        } else if (voxHoldFrames > 0) {
            voxHoldFrames--;
        }

        bool gateOpen = rawBypass || !voxEnabled || (voxHoldFrames > 0);
        float targetGate = gateOpen ? 1.0f : 0.0f;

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

    void mixOutput(const int16_t* voicePcm, const int16_t* musicPcm, int16_t* outPcm,
                   int count, float voiceBoost, float musicVolume, float duckTarget) {
        std::lock_guard<std::mutex> lock(mixMtx);
        if (count <= 0 || count > 1024) return;
        const float attackStep = 0.0011f;
        const float releaseStep = 0.00038f;
        for (int i = 0; i < count; ++i) {
            if (duckGain > duckTarget) duckGain = std::max(duckTarget, duckGain - attackStep);
            else if (duckGain < duckTarget) duckGain = std::min(duckTarget, duckGain + releaseStep);

            float v = voicePcm ? (static_cast<float>(voicePcm[i]) / 32768.0f) * voiceBoost : 0.0f;
            float m = 0.0f;
            if (musicPcm && musicVolume > 0.005f) {
                float rawM = static_cast<float>(musicPcm[i]) / 32768.0f;
                rawM = musicPunchBass.process(rawM);
                rawM = musicOpenTreble.process(rawM);
                m = rawM * musicVolume * duckGain;
            }
            float mixed = v + m;
            if (std::fabs(mixed) > 0.92f) mixed = std::tanh(mixed);
            outPcm[i] = static_cast<int16_t>(clampf(mixed, -0.999f, 0.999f) * 32767.0f);
        }
    }

    void mixStereoOutput(const int16_t* voicePcm, const int16_t* musicPcm, int16_t* outStereoPcm,
                         int count, float voiceBoost, float musicVolume, float duckTarget,
                         int routeMode, bool hasVoiceActivity) {
        std::lock_guard<std::mutex> lock(mixMtx);
        if (count <= 0 || count > 1024) return;

        const float attackStep = 0.0011f;
        const float releaseStep = 0.00038f;

        float targetCarveDb = (routeMode == AUDIO_ROUTE_BOTH_60_40 && hasVoiceActivity) ? -6.5f : -2.5f;
        if (std::fabs(targetCarveDb - lastCarveDb) > 0.25f) {
            musicVoiceCarveEq.setPeakingEq(kSampleRate, 1650.0f, 0.95f, targetCarveDb);
            lastCarveDb = targetCarveDb;
        }

        float maxBelowTalkCap = (routeMode == AUDIO_ROUTE_BOTH_60_40)
            ? std::min(0.68f, (0.40f / 0.60f) * std::max(0.5f, voiceBoost))
            : std::min(0.75f, 0.72f * std::max(0.5f, voiceBoost));

        float effectiveMusicGain = std::min(musicVolume, maxBelowTalkCap);

        for (int i = 0; i < count; ++i) {
            if (duckGain > duckTarget) {
                duckGain = std::max(duckTarget, duckGain - attackStep);
            } else if (duckGain < duckTarget) {
                duckGain = std::min(duckTarget, duckGain + releaseStep);
            }

            float v = voicePcm ? (static_cast<float>(voicePcm[i]) / 32768.0f) * voiceBoost : 0.0f;
            float m = 0.0f;
            if (musicPcm && effectiveMusicGain > 0.003f) {
                float rawM = static_cast<float>(musicPcm[i]) / 32768.0f;
                rawM = musicPunchBass.process(rawM);
                rawM = musicOpenTreble.process(rawM);
                rawM = musicVoiceCarveEq.process(rawM);
                m = rawM * effectiveMusicGain * duckGain;
            }

            float lSample = 0.0f;
            float rSample = 0.0f;

            if (routeMode == AUDIO_ROUTE_SPLIT_LR) {
                lSample = m;
                rSample = v;
            } else {
                lSample = v + m;
                rSample = v + m;
            }

            if (std::fabs(lSample) > 0.92f) lSample = std::tanh(lSample);
            if (std::fabs(rSample) > 0.92f) rSample = std::tanh(rSample);

            outStereoPcm[i * 2 + 0] = static_cast<int16_t>(clampf(lSample, -0.999f, 0.999f) * 32767.0f);
            outStereoPcm[i * 2 + 1] = static_cast<int16_t>(clampf(rSample, -0.999f, 0.999f) * 32767.0f);
        }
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

JNIEXPORT void JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeMixOutput(
    JNIEnv* env, jobject, jlong handle,
    jshortArray voiceArray, jshortArray musicArray, jshortArray outArray,
    jint numSamples, jfloat voiceBoost, jfloat musicVolume, jfloat duckTarget) {
    auto* proc = reinterpret_cast<IntercomDspProcessor*>(handle);
    if (!proc || !outArray) return;

    jshort* vPtr = voiceArray ? env->GetShortArrayElements(voiceArray, nullptr) : nullptr;
    jshort* mPtr = musicArray ? env->GetShortArrayElements(musicArray, nullptr) : nullptr;
    jshort* oPtr = env->GetShortArrayElements(outArray, nullptr);

    proc->mixOutput(
        reinterpret_cast<const int16_t*>(vPtr),
        reinterpret_cast<const int16_t*>(mPtr),
        reinterpret_cast<int16_t*>(oPtr),
        numSamples,
        voiceBoost,
        musicVolume,
        duckTarget
    );

    if (voiceArray && vPtr) env->ReleaseShortArrayElements(voiceArray, vPtr, JNI_ABORT);
    if (musicArray && mPtr) env->ReleaseShortArrayElements(musicArray, mPtr, JNI_ABORT);
    env->ReleaseShortArrayElements(outArray, oPtr, 0);
}

JNIEXPORT void JNICALL
Java_com_intercom_app_audio_NativeDspEngine_nativeMixStereoOutput(
    JNIEnv* env, jobject, jlong handle,
    jshortArray voiceArray, jshortArray musicArray, jshortArray outStereoArray,
    jint numSamples, jfloat voiceBoost, jfloat musicVolume, jfloat duckTarget,
    jint routeMode, jboolean hasVoiceActivity) {
    auto* proc = reinterpret_cast<IntercomDspProcessor*>(handle);
    if (!proc || !outStereoArray) return;

    jshort* vPtr = voiceArray ? env->GetShortArrayElements(voiceArray, nullptr) : nullptr;
    jshort* mPtr = musicArray ? env->GetShortArrayElements(musicArray, nullptr) : nullptr;
    jshort* oPtr = env->GetShortArrayElements(outStereoArray, nullptr);

    proc->mixStereoOutput(
        reinterpret_cast<const int16_t*>(vPtr),
        reinterpret_cast<const int16_t*>(mPtr),
        reinterpret_cast<int16_t*>(oPtr),
        numSamples,
        voiceBoost,
        musicVolume,
        duckTarget,
        routeMode,
        hasVoiceActivity == JNI_TRUE
    );

    if (voiceArray && vPtr) env->ReleaseShortArrayElements(voiceArray, vPtr, JNI_ABORT);
    if (musicArray && mPtr) env->ReleaseShortArrayElements(musicArray, mPtr, JNI_ABORT);
    env->ReleaseShortArrayElements(outStereoArray, oPtr, 0);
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
