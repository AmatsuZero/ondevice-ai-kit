#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <array>
#include "OpenVoice.h"
#include <cstring>
#include <random>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Floats = std::vector<float>;
constexpr int fftSize = 1024, hop = 256, bins = fftSize / 2 + 1;
constexpr double pi = 3.14159265358979323846;
void require(bool ok, const std::string& reason) {
    if (!ok) throw std::runtime_error(reason);
}
template<typename T> std::vector<T> readFile(const std::string& path) {
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    require(input.is_open(), "cannot read " + path);
    auto n = static_cast<std::streamoff>(input.tellg());
    require(n > 0 && n < 64 * 1024 * 1024 && n % sizeof(T) == 0, "invalid size " + path);
    std::vector<T> data(static_cast<size_t>(n) / sizeof(T));
    input.seekg(0);
    require(bool(input.read(reinterpret_cast<char*>(data.data()), n)), "truncated " + path);
    return data;
}
using Spectrum = std::array<std::complex<double>, fftSize>;
void fft(Spectrum& x, const Spectrum& roots) {
    for (int i = 1, j = 0; i < fftSize; ++i) {
        int bit = fftSize >> 1;
        while (j & bit) { j ^= bit; bit >>= 1; }
        j ^= bit;
        if (i < j) std::swap(x[i], x[j]);
    }
    for (int width = 2; width <= fftSize; width *= 2) {
        int half = width / 2;
        for (int start = 0; start < fftSize; start += width) {
            for (int j = 0; j < half; ++j) {
                auto odd = x[start+j+half] * roots[j * (fftSize/width)];
                auto even = x[start+j];
                x[start+j] = even + odd;
                x[start+j+half] = even - odd;
            }
        }
    }
}
void makeSpectra(const std::vector<int16_t>& pcm, int frames, Floats& forEncoder, Floats& forConverter) {
    std::array<float,fftSize> window{};
    Spectrum roots{}, block{};
    for (int i = 0; i < fftSize; ++i) {
        const double angle = 2*pi*i/fftSize;
        window[i] = static_cast<float>(0.5 - 0.5 * std::cos(angle));
        roots[i] = std::polar(1.0, -angle);
    }
    const int count = static_cast<int>(pcm.size());
    for (int t = 0; t < frames; ++t) {
        for (int i = 0; i < fftSize; ++i) {
            int n = t*hop + i - (fftSize-hop)/2;
            if (n < 0) n = -n;
            if (n >= count) n = 2*count - 2 - n;
            block[i] = (static_cast<float>(pcm[n]) / 32768.f) * window[i];
        }
        fft(block,roots);
        for (int k = 0; k < bins; ++k) {
            float value = static_cast<float>(std::sqrt(std::norm(block[k])+1e-6));
            forEncoder[t*bins+k] = value;
            if (!forConverter.empty()) forConverter[k*frames+t] = value;
        }
    }
}
Ort::Value tensor(const Ort::MemoryInfo& memory, Floats& data, std::initializer_list<int64_t> dims) {
    return Ort::Value::CreateTensor<float>(memory,data.data(),data.size(),dims.begin(),dims.size());
}
void writeLE(std::ofstream& f, uint32_t n, int bytes) {
    for (int i=0;i<bytes;++i) f.put(static_cast<char>((n>>(8*i))&255));
}
void wave(const std::string& path, const float* samples, size_t n) {
    std::ofstream f(path,std::ios::binary);
    require(f.good(),"cannot create WAV");
    const auto dataBytes = static_cast<uint32_t>(2*n); // bounded by the 30 second input
    f.write("RIFF",4); writeLE(f,36+dataBytes,4); f.write("WAVEfmt ",8); writeLE(f,16,4);
    writeLE(f,1,2); writeLE(f,1,2); writeLE(f,22050,4); writeLE(f,44100,4);
    writeLE(f,2,2); writeLE(f,16,2); f.write("data",4); writeLE(f,dataBytes,4);
    std::vector<int16_t> pcm(n);
    for (size_t i=0;i<n;++i) {
        require(std::isfinite(samples[i]),"nonfinite audio");
        pcm[i] = static_cast<int16_t>(std::nearbyint(std::clamp(samples[i]*32768.f,-32768.f,32767.f)));
    }
    f.write(reinterpret_cast<const char*>(pcm.data()),pcm.size()*sizeof(int16_t));
    f.close(); require(!f.fail(),"WAV write failed");
}

std::vector<int16_t> resampleInput(const std::string& path, bool referenceMode = false) {
    const auto bytes = readFile<uint8_t>(path);
    auto u32 = [&](int i) {
        return uint32_t(bytes[i]) | (uint32_t(bytes[i+1]) << 8) |
               (uint32_t(bytes[i+2]) << 16) | (uint32_t(bytes[i+3]) << 24);
    };
    require(bytes.size() >= 46 && !std::memcmp(bytes.data(), "RIFF", 4) &&
            !std::memcmp(bytes.data()+8, "WAVEfmt ", 8) && u32(16) == 16 &&
            u32(20) == 0x10001 && u32(32) == 0x100002 &&
            !std::memcmp(bytes.data()+36, "data", 4) && u32(40) == bytes.size()-44 &&
            (bytes.size()-44)%2 == 0, "invalid canonical PCM16 WAV");
    const int rate = static_cast<int>(u32(24));
    require(rate == 16000 || rate == 44100 || rate == 48000, "unsupported sample rate");
    const int count = static_cast<int>((bytes.size()-44)/2);
    const double minSeconds = referenceMode ? 0.5 : 0.05;
    require(count >= minSeconds*rate && count <= 30*rate,
            referenceMode ? "audio must last 0.5 to 30 seconds" : "audio must last 0.05 to 30 seconds");
    std::vector<int16_t> input(count);
    std::memcpy(input.data(), bytes.data()+44, count*2);
    const double step = rate/22050.0, cutoff = std::min(1.0, 1.0/step);
    const int radius = 16;
    std::vector<int16_t> pcm(static_cast<size_t>(std::lround(count/step)));
    for (size_t i = 0; i < pcm.size(); ++i) {
        double position = i*step, sum = 0, weight = 0;
        int center = static_cast<int>(position);
        for (int j = center-radius+1; j <= center+radius; ++j) {
            double d = position-j;
            double sinc = std::abs(d) < 1e-9 ? cutoff : std::sin(pi*cutoff*d)/(pi*d);
            double w = sinc * (0.5+0.5*std::cos(pi*d/radius));
            sum += input[std::clamp(j, 0, count-1)]*w;
            weight += w;
        }
        pcm[i] = static_cast<int16_t>(std::clamp(std::lround(sum/weight), -32768L, 32767L));
    }
    return pcm;
}

void convert(const std::string& assets, const Ort::Env& env, const Ort::SessionOptions& opts,
             const Ort::MemoryInfo& memory, Ort::AllocatorWithDefaultOptions& allocator,
             Floats& spectrum, Floats& source, Floats& target, int frames,
             const std::string& output, const char* profileDirectory = nullptr) {
    Ort::Session converter(env, (assets+"/converter.onnx").c_str(), opts);
    auto name = converter.GetOutputNameAllocated(0, allocator);
    const char *in[] = {"spec","noise","src_se","tgt_se"}, *out[] = {name.get()};
    std::mt19937 generator(0);
    std::normal_distribution<float> normal(0, 1);
    Floats noise(192*frames);
    for (float& sample : noise) sample = normal(generator);
    // Bound decoder working memory. Reuse the same latent noise across overlapping windows.
    constexpr int windowFrames = 840, overlapFrames = 12;
    Floats result(frames*hop);
    for (int start = 0; start < frames; start += windowFrames-overlapFrames) {
        int n = std::min(windowFrames, frames-start);
        auto window = [&](const Floats& all, int channels) {
            Floats slice(channels*n);
            for (int i = 0; i < channels; ++i)
                std::copy_n(all.data()+i*frames+start, n, slice.data()+i*n);
            return slice;
        };
        auto spec = window(spectrum,bins), latent = window(noise,192);
        std::array<Ort::Value,4> args = {tensor(memory,spec,{1,bins,n}), tensor(memory,latent,{1,192,n}),
            tensor(memory,source,{1,256,1}), tensor(memory,target,{1,256,1})};
        auto y = converter.Run(Ort::RunOptions{nullptr}, in, args.data(), args.size(), out, 1);
        require(y[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1,1,n*hop}), "decoder shape");
        const float *data = y[0].GetTensorData<float>();
        for (int i = 0; i < n*hop; ++i) {
            float mix = start == 0 ? 1.f : std::min(1.f, float(i)/(overlapFrames*hop));
            auto& sample = result[start*hop+i];
            sample = (1.f-mix)*sample + mix*data[i];
        }
        if (start+n == frames) break;
    }
    if (profileDirectory) converter.EndProfilingAllocated(allocator);
    wave(output, result.data(), result.size());
}

void renderReference(const std::string& assets, const std::string& reference,
                     const std::string& input, const std::string& output) {
    const auto refPcm = resampleInput(reference, true);
    const auto inPcm = resampleInput(input, true);
    const int frames = static_cast<int>(inPcm.size())/hop;
    const int refFrames = static_cast<int>(refPcm.size())/hop;
    require(frames > 0 && refFrames > 0, "audio shorter than one frame");
    Floats transposed(frames*bins), spectrum(frames*bins);
    makeSpectra(inPcm, frames, transposed, spectrum);
    Floats refTransposed(refFrames*bins), converterSpectrum;
    makeSpectra(refPcm, refFrames, refTransposed, converterSpectrum); // reference STFT only feeds the encoder
    Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "openvoice-demo");
    Ort::SessionOptions opts;
    opts.SetIntraOpNumThreads(2);
    opts.SetInterOpNumThreads(1);
    auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    Ort::AllocatorWithDefaultOptions allocator;
    Floats source, target;
    {
        // A single encoder session serves both embeddings and is released before the converter.
        Ort::Session encoder(env, (assets+"/ref_encoder.onnx").c_str(), opts);
        auto name = encoder.GetOutputNameAllocated(0, allocator);
        const char *in[] = {"spec"}, *out[] = {name.get()};
        auto inSpec = tensor(memory, transposed, {1,frames,bins});
        auto inEmbedding = encoder.Run(Ort::RunOptions{nullptr}, in, &inSpec, 1, out, 1);
        require(inEmbedding[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1,256}), "encoder shape");
        const float *sourceData = inEmbedding[0].GetTensorData<float>();
        source.assign(sourceData, sourceData+256);
        auto refSpec = tensor(memory, refTransposed, {1,refFrames,bins});
        auto refEmbedding = encoder.Run(Ort::RunOptions{nullptr}, in, &refSpec, 1, out, 1);
        require(refEmbedding[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1,256}), "encoder shape");
        const float *targetData = refEmbedding[0].GetTensorData<float>();
        target.assign(targetData, targetData+256);
        for (float value : target) require(std::isfinite(value), "nonfinite voice embedding");
    }
    convert(assets, env, opts, memory, allocator, spectrum, source, target, frames, output);
}

void render(const std::string& assets, const std::string& input, const std::string& voice,
            const std::string& output, const char *profileDirectory = nullptr) {
    require(voice == "voiceA" || voice == "voiceB" || voice == "voiceC", "unknown voice");
    const auto pcm = resampleInput(input);
    int frames = static_cast<int>(pcm.size())/hop;
    Floats transposed(frames*bins), spectrum(frames*bins);
    makeSpectra(pcm, frames, transposed, spectrum);
    Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "openvoice-demo");
    Ort::SessionOptions opts;
    opts.SetIntraOpNumThreads(2);
    opts.SetInterOpNumThreads(1);
    auto encoderOptions = opts.Clone();
#ifdef __APPLE__
    if (profileDirectory) {
        encoderOptions.AppendExecutionProvider("CoreML", {{"ModelFormat", "MLProgram"}});
        encoderOptions.EnableProfiling((std::string(profileDirectory) + "/encoder").c_str());
        // Dynamic decoder partitions exceed the iPhone app's memory limit during Core ML compilation.
        opts.AppendExecutionProvider("CoreML", {{"ModelFormat", "MLProgram"}, {"RequireStaticInputShapes", "1"}});
        opts.EnableProfiling((std::string(profileDirectory) + "/converter").c_str());
    }
#endif
    auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    Ort::AllocatorWithDefaultOptions allocator;
    Floats source;
    {
        Ort::Session encoder(env, (assets+"/ref_encoder.onnx").c_str(), encoderOptions);
        auto name = encoder.GetOutputNameAllocated(0, allocator);
        const char *in[] = {"spec"}, *out[] = {name.get()};
        auto spec = tensor(memory, transposed, {1,frames,bins});
        auto y = encoder.Run(Ort::RunOptions{nullptr}, in, &spec, 1, out, 1);
        require(y[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1,256}), "encoder shape");
        const float *data = y[0].GetTensorData<float>();
        source.assign(data,data+256);
        if (profileDirectory) encoder.EndProfilingAllocated(allocator);
    }
    auto target = readFile<float>(assets+"/"+voice+".f32");
    require(target.size() == 256, "invalid voice embedding");
    convert(assets, env, opts, memory, allocator, spectrum, source, target, frames, output, profileDirectory);
}
}
#ifdef __APPLE__
int openvoice_render_coreml(const char *assets, const char *input, const char *voice, const char *output,
                            const char *profile_directory) {
    try {
        render(assets, input, voice, output, profile_directory);
        return 0;
    } catch (const std::exception& error) {
        std::fprintf(stderr, "OpenVoice Core ML: %s\n", error.what());
        return 1;
    }
}
#endif

int openvoice_render(const char *assets, const char *input, const char *voice, const char *output) {
    try {
        render(assets,input,voice,output);
        return 0;
    } catch (const std::exception& error) {
        std::fprintf(stderr,"OpenVoice: %s\n", error.what());
        return 1;
    }
}

int openvoice_render_reference(const char *assets, const char *reference, const char *input, const char *output) {
    try {
        renderReference(assets, reference, input, output);
        return 0;
    } catch (const std::exception& error) {
        std::fprintf(stderr, "OpenVoice reference: %s\n", error.what());
        return 1;
    }
}

#include <memory>
#include <mutex>

namespace {
constexpr int kOutRate = 22050;
constexpr int kLeftContextSamples = 2 * hop;
constexpr int kRightContextSamples = (fftSize - hop) / 2;
constexpr int kOnsetFrames = 39;
#if defined(__ANDROID__)
constexpr int kOverlapFrames = 5;
constexpr int kChunkNewFrames = 60;
constexpr int kStreamThreads = 3;
#else
constexpr int kOverlapFrames = 12;
constexpr int kChunkNewFrames = 36;
constexpr int kStreamThreads = 2;
#endif
constexpr int kWinFrames = kOverlapFrames + kChunkNewFrames;
constexpr int kSincRadius = 16;
constexpr size_t kMaxPushChunk = 16384;

int16_t floatToPcm16(float sample) {
    require(std::isfinite(sample), "nonfinite audio");
    return static_cast<int16_t>(std::nearbyint(std::clamp(sample * 32768.f, -32768.f, 32767.f)));
}

void padForSpectra(std::vector<int16_t>& pcm, int frames) {
    const size_t minSamples = std::max<size_t>(
        static_cast<size_t>(kRightContextSamples + 1),
        static_cast<size_t>(frames) * hop + kRightContextSamples);
    const size_t orig = pcm.size();
    if (orig == 0) {
        pcm.assign(minSamples, 0);
        return;
    }
    while (pcm.size() < minSamples) {
        const size_t idx = pcm.size();
        const size_t mirror = (orig >= 2 && idx < 2 * orig - 1) ? (2 * orig - 2 - idx) : 0;
        pcm.push_back(pcm[mirror]);
    }
}

int voiceIndex(const char *voice) {
    require(voice != nullptr, "null voice");
    if (std::strcmp(voice, "voiceA") == 0) return 0;
    if (std::strcmp(voice, "voiceB") == 0) return 1;
    if (std::strcmp(voice, "voiceC") == 0) return 2;
    throw std::runtime_error("unknown voice");
}
} // namespace

struct OVStream {
    std::mutex mu;
    Ort::Env env;
    Ort::MemoryInfo memory;
    Ort::AllocatorWithDefaultOptions allocator;
    std::unique_ptr<Ort::Session> encoder;
    std::unique_ptr<Ort::Session> converter;
    std::string encOutName;
    std::string decOutName;
    std::array<Floats, 3> voices;

    bool active = false;
    int targetVoice = 0;
    int inputRate = kOutRate;

    std::vector<int16_t> resampBuf;
    int64_t inStartIdx = 0;
    int64_t totalInSamples = 0;
    int64_t outIdx = 0;

    std::vector<int16_t> pcm22k;
    bool hasSource = false;
    Floats sourceSe;
    Floats overlapTail;
    Floats overlapNoise;
    std::mt19937 rng;
    std::normal_distribution<float> normal{0.f, 1.f};
    std::vector<int16_t> outPcm;

    explicit OVStream(const std::string& assets)
        : env(ORT_LOGGING_LEVEL_WARNING, "openvoice-stream"),
          memory(Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault)),
          sourceSe(256, 0.f),
          overlapTail(kOverlapFrames * hop, 0.f),
          overlapNoise(192 * kOverlapFrames, 0.f),
          rng(0) {
        Ort::SessionOptions opts;
        opts.SetIntraOpNumThreads(kStreamThreads);
        opts.SetInterOpNumThreads(1);
        encoder = std::make_unique<Ort::Session>(env, (assets + "/ref_encoder.onnx").c_str(), opts);
        converter = std::make_unique<Ort::Session>(env, (assets + "/converter.onnx").c_str(), opts);
        encOutName = encoder->GetOutputNameAllocated(0, allocator).get();
        decOutName = converter->GetOutputNameAllocated(0, allocator).get();

        const char *voiceNames[3] = {"voiceA", "voiceB", "voiceC"};
        for (int i = 0; i < 3; ++i) {
            voices[i] = readFile<float>(assets + "/" + voiceNames[i] + ".f32");
            require(voices[i].size() == 256, "invalid voice embedding");
            for (float v : voices[i]) require(std::isfinite(v), "nonfinite voice embedding");
        }
        prewarm();
    }

    void prewarm() {
        constexpr int warmEncFrames = kOnsetFrames;
        constexpr int warmDecFrames = kWinFrames;
        Floats encSpec(warmEncFrames * bins, 0.f);
        const char *encIn[] = {"spec"};
        const char *encOut[] = {encOutName.c_str()};
        auto encInVal = tensor(memory, encSpec, {1, warmEncFrames, bins});
        auto encOutVal = encoder->Run(Ort::RunOptions{nullptr}, encIn, &encInVal, 1, encOut, 1);
        require(encOutVal[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1, 256}),
                "encoder shape");

        Floats decSpec(bins * warmDecFrames, 0.f);
        Floats decNoise(192 * warmDecFrames, 0.f);
        Floats dummySe(256, 0.f);
        const char *decIn[] = {"spec", "noise", "src_se", "tgt_se"};
        const char *decOut[] = {decOutName.c_str()};
        std::array<Ort::Value, 4> decArgs = {
            tensor(memory, decSpec, {1, bins, warmDecFrames}),
            tensor(memory, decNoise, {1, 192, warmDecFrames}),
            tensor(memory, dummySe, {1, 256, 1}),
            tensor(memory, voices[0], {1, 256, 1})
        };
        auto decOutVal = converter->Run(Ort::RunOptions{nullptr}, decIn, decArgs.data(), decArgs.size(), decOut, 1);
        require(decOutVal[0].GetTensorTypeAndShapeInfo().GetShape() ==
                    std::vector<int64_t>({1, 1, warmDecFrames * hop}),
                "decoder shape");
    }

    void resetTurn() {
        active = false;
        resampBuf.clear();
        inStartIdx = 0;
        totalInSamples = 0;
        outIdx = 0;
        pcm22k.clear();
        hasSource = false;
        std::fill(sourceSe.begin(), sourceSe.end(), 0.f);
        std::fill(overlapTail.begin(), overlapTail.end(), 0.f);
        std::fill(overlapNoise.begin(), overlapNoise.end(), 0.f);
        rng.seed(0);
        normal.reset();
        outPcm.clear();
    }

    void runEncoder(int frames, Floats& encSpec) {
        const char *in[] = {"spec"};
        const char *out[] = {encOutName.c_str()};
        auto spec = tensor(memory, encSpec, {1, frames, bins});
        auto y = encoder->Run(Ort::RunOptions{nullptr}, in, &spec, 1, out, 1);
        require(y[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1, 256}), "encoder shape");
        const float *data = y[0].GetTensorData<float>();
        std::copy_n(data, 256, sourceSe.data());
        for (float v : sourceSe) require(std::isfinite(v), "nonfinite source embedding");
        hasSource = true;
    }

    Ort::Value runConverter(int frames, Floats& decSpec, Floats& noise) {
        const char *in[] = {"spec", "noise", "src_se", "tgt_se"};
        const char *out[] = {decOutName.c_str()};
        std::array<Ort::Value, 4> args = {
            tensor(memory, decSpec, {1, bins, frames}),
            tensor(memory, noise, {1, 192, frames}),
            tensor(memory, sourceSe, {1, 256, 1}),
            tensor(memory, voices[targetVoice], {1, 256, 1})
        };
        auto y = converter->Run(Ort::RunOptions{nullptr}, in, args.data(), args.size(), out, 1);
        require(y[0].GetTensorTypeAndShapeInfo().GetShape() == std::vector<int64_t>({1, 1, frames * hop}),
                "decoder shape");
        return std::move(y[0]);
    }

    void resampleChunk(const int16_t *pcm, size_t count) {
        if (count == 0) return;
        totalInSamples += static_cast<int64_t>(count);
        if (inputRate == kOutRate) {
            pcm22k.insert(pcm22k.end(), pcm, pcm + count);
            outIdx += static_cast<int64_t>(count);
            return;
        }
        resampBuf.insert(resampBuf.end(), pcm, pcm + count);
        const double step = static_cast<double>(inputRate) / static_cast<double>(kOutRate);
        const double cutoff = std::min(1.0, 1.0 / step);
        while (true) {
            const double pos = static_cast<double>(outIdx) * step;
            const int64_t center = static_cast<int64_t>(std::floor(pos));
            if (center + kSincRadius >= inStartIdx + static_cast<int64_t>(resampBuf.size())) break;
            double sum = 0.0;
            double weight = 0.0;
            for (int64_t j = center - kSincRadius + 1; j <= center + kSincRadius; ++j) {
                const double d = pos - static_cast<double>(j);
                const double sinc = std::abs(d) < 1e-9 ? cutoff : std::sin(pi * cutoff * d) / (pi * d);
                const double w = sinc * (0.5 + 0.5 * std::cos(pi * d / kSincRadius));
                const size_t idx = static_cast<size_t>(std::max<int64_t>(0, j) - inStartIdx);
                sum += static_cast<double>(resampBuf[idx]) * w;
                weight += w;
            }
            pcm22k.push_back(static_cast<int16_t>(std::clamp(std::lround(sum / weight), -32768L, 32767L)));
            ++outIdx;
        }
        const int64_t keepFrom = std::max<int64_t>(
            0, static_cast<int64_t>(std::floor(static_cast<double>(outIdx) * step)) - kSincRadius + 1);
        if (keepFrom > inStartIdx) {
            const size_t drop = std::min(resampBuf.size(), static_cast<size_t>(keepFrom - inStartIdx));
            resampBuf.erase(resampBuf.begin(), resampBuf.begin() + drop);
            inStartIdx += static_cast<int64_t>(drop);
        }
    }

    void flushResampler() {
        if (inputRate == kOutRate || totalInSamples == 0) return;
        const double step = static_cast<double>(inputRate) / static_cast<double>(kOutRate);
        const double cutoff = std::min(1.0, 1.0 / step);
        const int64_t expectedOut = static_cast<int64_t>(std::lround(static_cast<double>(totalInSamples) / step));
        while (outIdx < expectedOut) {
            const double pos = static_cast<double>(outIdx) * step;
            const int64_t center = static_cast<int64_t>(std::floor(pos));
            double sum = 0.0;
            double weight = 0.0;
            for (int64_t j = center - kSincRadius + 1; j <= center + kSincRadius; ++j) {
                const double d = pos - static_cast<double>(j);
                const double sinc = std::abs(d) < 1e-9 ? cutoff : std::sin(pi * cutoff * d) / (pi * d);
                const double w = sinc * (0.5 + 0.5 * std::cos(pi * d / kSincRadius));
                const int64_t clamped = std::clamp(j, int64_t{0}, totalInSamples - 1);
                const size_t idx = static_cast<size_t>(clamped - inStartIdx);
                sum += static_cast<double>(resampBuf[idx]) * w;
                weight += w;
            }
            pcm22k.push_back(static_cast<int16_t>(std::clamp(std::lround(sum / weight), -32768L, 32767L)));
            ++outIdx;
        }
        resampBuf.clear();
    }

    void processWindows(OVEmit emit, void *ctx) {
        if (!hasSource && pcm22k.size() >= static_cast<size_t>(kOnsetFrames * hop + kRightContextSamples)) {
            Floats encSpec(kOnsetFrames * bins);
            Floats decSpec(bins * kOnsetFrames);
            makeSpectra(pcm22k, kOnsetFrames, encSpec, decSpec);
            runEncoder(kOnsetFrames, encSpec);

            Floats noise(192 * kOnsetFrames);
            for (float& s : noise) s = normal(rng);
            auto y = runConverter(kOnsetFrames, decSpec, noise);
            const float *data = y.GetTensorData<float>();

            const size_t emitSamples = static_cast<size_t>((kOnsetFrames - kOverlapFrames) * hop);
            outPcm.resize(emitSamples);
            for (size_t i = 0; i < emitSamples; ++i) outPcm[i] = floatToPcm16(data[i]);
            std::copy_n(data + emitSamples, kOverlapFrames * hop, overlapTail.data());
            for (int c = 0; c < 192; ++c) {
                std::copy_n(noise.data() + c * kOnsetFrames + (kOnsetFrames - kOverlapFrames),
                            kOverlapFrames, overlapNoise.data() + c * kOverlapFrames);
            }
            emit(ctx, outPcm.data(), emitSamples);
            const size_t dropSamples = static_cast<size_t>((kOnsetFrames - kOverlapFrames - 2) * hop);
            pcm22k.erase(pcm22k.begin(), pcm22k.begin() + dropSamples);
        }

        const size_t needSamples = static_cast<size_t>(kLeftContextSamples + kWinFrames * hop + kRightContextSamples);
        while (hasSource && pcm22k.size() >= needSamples) {
            Floats encSpec((2 + kWinFrames) * bins);
            Floats forConv(bins * (2 + kWinFrames));
            makeSpectra(pcm22k, 2 + kWinFrames, encSpec, forConv);

            Floats decSpec(bins * kWinFrames);
            for (int k = 0; k < bins; ++k) {
                std::copy_n(forConv.data() + k * (2 + kWinFrames) + 2, kWinFrames, decSpec.data() + k * kWinFrames);
            }

            Floats noise(192 * kWinFrames);
            for (int c = 0; c < 192; ++c) {
                std::copy_n(overlapNoise.data() + c * kOverlapFrames, kOverlapFrames, noise.data() + c * kWinFrames);
                for (int t = kOverlapFrames; t < kWinFrames; ++t) noise[c * kWinFrames + t] = normal(rng);
                std::copy_n(noise.data() + c * kWinFrames + (kWinFrames - kOverlapFrames),
                            kOverlapFrames, overlapNoise.data() + c * kOverlapFrames);
            }

            auto y = runConverter(kWinFrames, decSpec, noise);
            const float *data = y.GetTensorData<float>();

            const size_t overlapSamples = static_cast<size_t>(kOverlapFrames * hop);
            const size_t emitSamples = static_cast<size_t>(kChunkNewFrames * hop);
            outPcm.resize(emitSamples);
            for (size_t i = 0; i < overlapSamples; ++i) {
                const float mix = static_cast<float>(i) / static_cast<float>(overlapSamples);
                outPcm[i] = floatToPcm16((1.f - mix) * overlapTail[i] + mix * data[i]);
            }
            for (size_t i = overlapSamples; i < emitSamples; ++i) outPcm[i] = floatToPcm16(data[i]);
            std::copy_n(data + emitSamples, overlapSamples, overlapTail.data());
            emit(ctx, outPcm.data(), emitSamples);
            pcm22k.erase(pcm22k.begin(), pcm22k.begin() + emitSamples);
        }
    }

    void finishTurn(OVEmit emit, void *ctx) {
        flushResampler();
        processWindows(emit, ctx);
        if (!hasSource) {
            const size_t rem = pcm22k.size();
            if (rem > 0) {
                const int frames = static_cast<int>((rem + hop - 1) / hop);
                std::vector<int16_t> padded = pcm22k;
                padForSpectra(padded, frames);
                Floats encSpec(frames * bins);
                Floats decSpec(bins * frames);
                makeSpectra(padded, frames, encSpec, decSpec);
                runEncoder(frames, encSpec);

                Floats noise(192 * frames);
                for (float& s : noise) s = normal(rng);
                auto y = runConverter(frames, decSpec, noise);
                const float *data = y.GetTensorData<float>();
                outPcm.resize(rem);
                for (size_t i = 0; i < rem; ++i) outPcm[i] = floatToPcm16(data[i]);
                emit(ctx, outPcm.data(), rem);
            }
        } else {
            const size_t rem = pcm22k.size() > static_cast<size_t>(kLeftContextSamples)
                                   ? pcm22k.size() - static_cast<size_t>(kLeftContextSamples)
                                   : 0;
            if (rem > 0) {
                const size_t overlapSamples = static_cast<size_t>(kOverlapFrames * hop);
                if (rem <= overlapSamples) {
                    outPcm.resize(rem);
                    for (size_t i = 0; i < rem; ++i) outPcm[i] = floatToPcm16(overlapTail[i]);
                    emit(ctx, outPcm.data(), rem);
                } else {
                    const int frames = static_cast<int>((rem + hop - 1) / hop);
                    std::vector<int16_t> padded = pcm22k;
                    padForSpectra(padded, 2 + frames);
                    Floats encSpec((2 + frames) * bins);
                    Floats forConv(bins * (2 + frames));
                    makeSpectra(padded, 2 + frames, encSpec, forConv);

                    Floats decSpec(bins * frames);
                    for (int k = 0; k < bins; ++k) {
                        std::copy_n(forConv.data() + k * (2 + frames) + 2, frames, decSpec.data() + k * frames);
                    }
                    Floats noise(192 * frames);
                    for (int c = 0; c < 192; ++c) {
                        std::copy_n(overlapNoise.data() + c * kOverlapFrames, kOverlapFrames,
                                    noise.data() + c * frames);
                        for (int t = kOverlapFrames; t < frames; ++t) noise[c * frames + t] = normal(rng);
                    }
                    auto y = runConverter(frames, decSpec, noise);
                    const float *data = y.GetTensorData<float>();
                    outPcm.resize(rem);
                    for (size_t i = 0; i < overlapSamples; ++i) {
                        const float mix = static_cast<float>(i) / static_cast<float>(overlapSamples);
                        outPcm[i] = floatToPcm16((1.f - mix) * overlapTail[i] + mix * data[i]);
                    }
                    for (size_t i = overlapSamples; i < rem; ++i) outPcm[i] = floatToPcm16(data[i]);
                    emit(ctx, outPcm.data(), rem);
                }
            }
        }
        resetTurn();
    }
};

int openvoice_stream_create(const char *assets, OVStream **out) {
    if (out) *out = nullptr;
    if (!assets || !out) return 1;
    try {
        *out = new OVStream(assets);
        return 0;
    } catch (const std::exception& error) {
        std::fprintf(stderr, "OpenVoice stream create: %s\n", error.what());
        return 1;
    } catch (...) {
        return 1;
    }
}

int openvoice_stream_begin(OVStream *stream, const char *voice, int input_rate_hz) {
    if (!stream || !voice) return 1;
    std::lock_guard<std::mutex> lock(stream->mu);
    try {
        const int v = voiceIndex(voice);
        require(input_rate_hz >= 8000 && input_rate_hz <= 192000, "unsupported sample rate");
        stream->resetTurn();
        stream->targetVoice = v;
        stream->inputRate = input_rate_hz;
        stream->active = true;
        return 0;
    } catch (const std::exception& error) {
        stream->resetTurn();
        std::fprintf(stderr, "OpenVoice stream begin: %s\n", error.what());
        return 1;
    } catch (...) {
        stream->resetTurn();
        return 1;
    }
}

int openvoice_stream_push(OVStream *stream, const int16_t *pcm, size_t frames, OVEmit emit, void *ctx) {
    if (!stream || !emit || (frames > 0 && !pcm)) return 1;
    std::lock_guard<std::mutex> lock(stream->mu);
    if (!stream->active) return 1;
    if (frames == 0) return 0;
    try {
        size_t offset = 0;
        while (offset < frames) {
            const size_t chunk = std::min(frames - offset, kMaxPushChunk);
            stream->resampleChunk(pcm + offset, chunk);
            stream->processWindows(emit, ctx);
            offset += chunk;
        }
        return 0;
    } catch (const std::exception& error) {
        stream->resetTurn();
        std::fprintf(stderr, "OpenVoice stream push: %s\n", error.what());
        return 1;
    } catch (...) {
        stream->resetTurn();
        return 1;
    }
}

int openvoice_stream_finish(OVStream *stream, OVEmit emit, void *ctx) {
    if (!stream || !emit) return 1;
    std::lock_guard<std::mutex> lock(stream->mu);
    if (!stream->active) return 1;
    try {
        stream->finishTurn(emit, ctx);
        return 0;
    } catch (const std::exception& error) {
        stream->resetTurn();
        std::fprintf(stderr, "OpenVoice stream finish: %s\n", error.what());
        return 1;
    } catch (...) {
        stream->resetTurn();
        return 1;
    }
}

void openvoice_stream_abort(OVStream *stream) {
    if (!stream) return;
    std::lock_guard<std::mutex> lock(stream->mu);
    stream->resetTurn();
}

void openvoice_stream_destroy(OVStream *stream) {
    delete stream;
}
