#include <jni.h>
#include <oboe/Oboe.h>
#include <android/log.h>
#include <vector>
#include <mutex>
#include <atomic>
#include <algorithm>
#include <cstring>
#include <cstdio>

#define LOG_TAG "JarvisOboe"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

class PcmOneShotEngine : public oboe::AudioStreamDataCallback {
public:
    bool playPcm(const int16_t* samples, int32_t length, int32_t sampleRate) {
        if (!samples || length <= 0 || sampleRate <= 0) return false;

        stopInternal();

        {
            std::lock_guard<std::mutex> lock(bufferMutex_);
            pcmBuffer_.assign(samples, samples + length);
            readCursor_.store(0);
            finished_.store(false);
        }

        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::I16)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(sampleRate)
            ->setUsage(oboe::Usage::AssistanceSonification)
            ->setContentType(oboe::ContentType::Sonification)
            ->setDataCallback(this);

        oboe::Result result = builder.openStream(stream_);
        if (result != oboe::Result::OK) {
            builder.setSharingMode(oboe::SharingMode::Shared);
            result = builder.openStream(stream_);
        }
        if (result != oboe::Result::OK || !stream_) {
            ALOGE("Oboe openStream failed: %s", oboe::convertToText(result));
            return false;
        }

        result = stream_->requestStart();
        if (result != oboe::Result::OK) {
            ALOGE("Oboe requestStart failed: %s", oboe::convertToText(result));
            stopInternal();
            return false;
        }
        return true;
    }

    std::string probeHardware() {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Mono);
        std::shared_ptr<oboe::AudioStream> temp;
        oboe::Result res = builder.openStream(temp);
        if (res != oboe::Result::OK || !temp) {
            return std::string("Oboe probe unavailable (") + oboe::convertToText(res) + ")";
        }
        const char* apiName = (temp->getAudioApi() == oboe::AudioApi::AAudio) ? "AAudio" : "OpenSLES";
        const char* sharing = (temp->getSharingMode() == oboe::SharingMode::Exclusive) ? "Exclusive" : "Shared";
        char buf[160];
        std::snprintf(
            buf,
            sizeof(buf),
            "Oboe %s [%s] %dHz burst=%d",
            apiName,
            sharing,
            temp->getSampleRate(),
            temp->getFramesPerBurst()
        );
        temp->close();
        return std::string(buf);
    }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* /*oboeStream*/,
        void* audioData,
        int32_t numFrames
    ) override {
        auto* out = static_cast<int16_t*>(audioData);
        std::lock_guard<std::mutex> lock(bufferMutex_);
        const size_t total = pcmBuffer_.size();
        size_t pos = readCursor_.load();
        if (pos >= total) {
            std::memset(out, 0, static_cast<size_t>(numFrames) * sizeof(int16_t));
            finished_.store(true);
            return oboe::DataCallbackResult::Stop;
        }
        size_t remaining = total - pos;
        size_t toCopy = std::min(static_cast<size_t>(numFrames), remaining);
        std::memcpy(out, pcmBuffer_.data() + pos, toCopy * sizeof(int16_t));
        if (toCopy < static_cast<size_t>(numFrames)) {
            std::memset(out + toCopy, 0, (static_cast<size_t>(numFrames) - toCopy) * sizeof(int16_t));
        }
        readCursor_.store(pos + toCopy);
        return (pos + toCopy >= total) ? oboe::DataCallbackResult::Stop : oboe::DataCallbackResult::Continue;
    }

    void stopInternal() {
        if (stream_) {
            stream_->stop(0);
            stream_->close();
            stream_.reset();
        }
    }

private:
    std::shared_ptr<oboe::AudioStream> stream_;
    std::vector<int16_t> pcmBuffer_;
    std::mutex bufferMutex_;
    std::atomic<size_t> readCursor_{0};
    std::atomic<bool> finished_{true};
};

PcmOneShotEngine g_engine;

} // namespace

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_jarvis_assistant_audio_OboeAudioEngine_nativePlayPcm16Mono(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray pcmBytes,
    jint sampleRate
) {
    if (!pcmBytes) return JNI_FALSE;
    jsize byteLen = env->GetArrayLength(pcmBytes);
    if (byteLen < 2) return JNI_FALSE;
    jbyte* raw = env->GetByteArrayElements(pcmBytes, nullptr);
    if (!raw) return JNI_FALSE;
    int32_t sampleCount = byteLen / 2;
    bool ok = g_engine.playPcm(reinterpret_cast<const int16_t*>(raw), sampleCount, sampleRate);
    env->ReleaseByteArrayElements(pcmBytes, raw, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_jarvis_assistant_audio_OboeAudioEngine_nativeStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.stopInternal();
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_jarvis_assistant_audio_OboeAudioEngine_nativeProbeHardware(JNIEnv* env, jobject /*thiz*/) {
    std::string summary = g_engine.probeHardware();
    return env->NewStringUTF(summary.c_str());
}
