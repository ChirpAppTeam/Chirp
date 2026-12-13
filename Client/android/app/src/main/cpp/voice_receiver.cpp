#include <algorithm>
#include <array>
#include <atomic>
#ifdef _WIN32
#include <chrono>
#endif
#include <ctime>
#include <new>
#include <jni.h>
#include "ChirpMLSNative.h"
#include "api/crypto/frame_decryptor_interface.h"
#include "api/crypto/frame_encryptor_interface.h"

static_assert(CHIRP_FRAME_ABI == 2);

namespace {
using Id = std::array<uint8_t, 32>;

#ifdef _WIN32
// The Windows host harness uses System.nanoTime() for its elapsed clock.
int64_t monotonic_ns() {
  return std::chrono::duration_cast<std::chrono::nanoseconds>(
             std::chrono::steady_clock::now().time_since_epoch()).count();
}
int64_t elapsed_ms() { return monotonic_ns() / 1000000; }
#else
int64_t elapsed_ms() {
  timespec ts{};
#ifdef __ANDROID__
  clock_gettime(CLOCK_BOOTTIME, &ts);
#else
  clock_gettime(CLOCK_MONOTONIC, &ts);
#endif
  return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

int64_t monotonic_ns() {
  timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<int64_t>(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}
#endif

template <typename Interface>
class Callback : public Interface {
 public:
  explicit Callback(ChirpVoiceBinding* binding) : binding_(binding) {}
  ~Callback() override {
    Unbind();
    chirp_voice_binding_release(binding_);
  }
  void AddRef() const override { refs_.fetch_add(1, std::memory_order_relaxed); }
  webrtc::RefCountReleaseStatus Release() const override {
    if (refs_.fetch_sub(1, std::memory_order_acq_rel) != 1)
      return webrtc::RefCountReleaseStatus::kOtherRefsRemained;
    delete this;
    return webrtc::RefCountReleaseStatus::kDroppedLastRef;
  }
  void Unbind() {
    if (active_.exchange(false)) chirp_voice_unbind(binding_);
  }
  void Inspect(JNIEnv* env, jlongArray stats) const {
    const jlong values[5] = {first_.load(), last_.load(), error_.load(), failed_.load() ? 1 : 0, error_at_.load()};
    env->SetLongArrayRegion(stats, 0, 5, values);
  }

  // Sampling is opt-in. Never block WebRTC on JNI, logging or another callback.
  // Cut over to a new empty bucket whenever the user clears or restarts recording.
  void Take(JNIEnv* env, int64_t epoch, jlongArray stats) {
    if (busy_.test_and_set(std::memory_order_acquire)) return;
    jlong values[4]{};
    if (epoch && epoch == generation_.load()) {
      values[0] = frames_;
      values[1] = total_;
      values[2] = max_;
      values[3] = oversize_;
    }
    frames_ = total_ = max_ = oversize_ = 0;
    generation_.store(epoch);
    busy_.clear(std::memory_order_release);
    env->SetLongArrayRegion(stats, 0, 4, values);
  }

 protected:
  void Oversize() {
    auto epoch = generation_.load();
    if (!epoch || !active_.load() || busy_.test_and_set(std::memory_order_acquire)) return;
    if (generation_.load() == epoch) ++oversize_;
    busy_.clear(std::memory_order_release);
  }
  size_t Process(const uint8_t* captured, std::span<const uint8_t> input,
                 std::span<uint8_t> output, size_t expected) {
    if (!active_.load() || output.size() < expected || !chirp_voice_permitted(binding_)) return 0;
    const auto epoch = captured ? 0 : generation_.load();
    const auto start = epoch ? monotonic_ns() : 0;
    ChirpFrameReceipt receipt{};
    size_t written = 0;
    const auto result = chirp_voice_frame(binding_, captured, input.data(), input.size(),
                                         output.data(), output.size(), &written, &receipt);
    if (result != CHIRP_FRAME_OK || written != expected) {
      if (result == CHIRP_FRAME_INTERNAL || result == CHIRP_FRAME_OK) failed_.store(true);
      error_at_.store(elapsed_ms());
      error_.store(result);
      return 0;
    }
    const int64_t now = elapsed_ms();
    if (!active_.load() || !chirp_voice_valid(binding_, receipt)) {
      volatile uint8_t* p = output.data();
      for (size_t i = 0; i < written; ++i) p[i] = 0;
      return 0;
    }
    if (epoch && !busy_.test_and_set(std::memory_order_acquire)) {
      if (generation_.load() == epoch) {
        const auto delta = std::max<int64_t>(0, monotonic_ns() - start);
        ++frames_;
        total_ += delta;
        max_ = std::max(max_, delta);
      }
      busy_.clear(std::memory_order_release);
    }
    int64_t zero = 0;
    first_.compare_exchange_strong(zero, now);
    last_.store(now);
    error_.store(0);
    return written;
  }

 private:
  // The installing caller owns the first reference. WebRTC owns its own until
  // the last callback has drained, even after the Java track has gone away.
  mutable std::atomic<int> refs_{1};
  ChirpVoiceBinding* const binding_;
  std::atomic<bool> active_{true}, failed_{false};
  std::atomic<int64_t> first_{0}, last_{0};
  std::atomic<int> error_{0};
  std::atomic<int64_t> error_at_{0};
  std::atomic<int64_t> generation_{0};
  std::atomic_flag busy_ = ATOMIC_FLAG_INIT;
  int64_t frames_ = 0, total_ = 0, max_ = 0, oversize_ = 0;
};

class Receiver final : public Callback<webrtc::FrameDecryptorInterface> {
 public:
  using Callback::Callback;
  size_t GetMaxPlaintextByteSize(webrtc::MediaType, size_t size) override { return size; }
  Result Decrypt(webrtc::MediaType type, const std::vector<uint32_t>&, std::span<const uint8_t>,
                 std::span<const uint8_t> encrypted, std::span<uint8_t> output) override {
    if (type == webrtc::MediaType::AUDIO && encrypted.size() >= 31 && encrypted.size() <= 4126) {
      const auto written = Process(nullptr, encrypted, output, encrypted.size() - 30);
      if (written) return Result(Status::kOk, written);
    }
    return Result(Status::kFailedToDecrypt, 0);
  }
};

class Sender final : public Callback<webrtc::FrameEncryptorInterface> {
 public:
  Sender(ChirpVoiceBinding* binding, const Id& round) : Callback(binding), round_(round) {}
  size_t GetMaxCiphertextByteSize(webrtc::MediaType, size_t size) override {
    return size <= 1070 ? size + 30 : 1100;
  }
  int Encrypt(webrtc::MediaType type, uint32_t, std::span<const uint8_t>,
              std::span<const uint8_t> frame, std::span<uint8_t> output, size_t* written) override {
    if (!written) return -1;
    *written = 0;
    if (type != webrtc::MediaType::AUDIO || frame.empty()) return -1;
    if (frame.size() > 1070) {
      Oversize();
      return -1;
    }
    *written = Process(round_.data(), frame, output, frame.size() + 30);
    return *written ? 0 : -1;
  }

 private:
  const Id round_;
};

bool ReadId(JNIEnv* env, jbyteArray raw, Id& id) {
  if (!raw || env->GetArrayLength(raw) != 32 || env->ExceptionCheck()) return false;
  env->GetByteArrayRegion(raw, 0, 32, reinterpret_cast<jbyte*>(id.data()));
  return !env->ExceptionCheck();
}
}  // namespace

#define JNI_VOICE(name) Java_cn_youzifeile_chirp_media_NativeVoice_##name

extern "C" JNIEXPORT jboolean JNICALL JNI_VOICE(setIntent)(JNIEnv*, jobject, jlong voice, jboolean mic, jboolean listen) {
  return chirp_voice_intent(reinterpret_cast<ChirpVoiceSession*>(voice), mic, listen) == 0;
}
extern "C" JNIEXPORT jlong JNICALL JNI_VOICE(create)(JNIEnv* env, jobject, jlong voice, jbyteArray member, jbyteArray capture) {
  Id entry{}, round{};
  if (!voice || !ReadId(env, member, entry) || (capture && !ReadId(env, capture, round))) return 0;
  auto* binding = chirp_voice_bind(reinterpret_cast<ChirpVoiceSession*>(voice), entry.data(), capture != nullptr);
  if (!binding) return 0;
  const jlong frame = capture
      ? reinterpret_cast<jlong>(new (std::nothrow) Sender(binding, round))
      : reinterpret_cast<jlong>(new (std::nothrow) Receiver(binding));
  if (!frame) {
    chirp_voice_unbind(binding);
    chirp_voice_binding_release(binding);
  }
  return frame;
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(inspect)(JNIEnv* env, jobject, jlong frame, jboolean tx, jlongArray stats) {
  if (!frame || !stats || env->GetArrayLength(stats) != 5 || env->ExceptionCheck()) return;
  if (tx) reinterpret_cast<Sender*>(frame)->Inspect(env, stats);
  else reinterpret_cast<Receiver*>(frame)->Inspect(env, stats);
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(take)(JNIEnv* env, jobject, jlong frame, jboolean tx, jlong epoch,
                                                  jlongArray stats) {
  if (!frame || !stats || env->GetArrayLength(stats) != 4 || env->ExceptionCheck()) return;
  if (tx) reinterpret_cast<Sender*>(frame)->Take(env, epoch, stats);
  else reinterpret_cast<Receiver*>(frame)->Take(env, epoch, stats);
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(detach)(JNIEnv*, jobject, jlong frame, jboolean tx) {
  if (!frame) return;
  if (tx) {
    auto* s = reinterpret_cast<Sender*>(frame);
    s->Unbind();
    s->Release();
  } else {
    auto* r = reinterpret_cast<Receiver*>(frame);
    r->Unbind();
    r->Release();
  }
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(release)(JNIEnv*, jobject, jlong voice) {
  chirp_voice_release(reinterpret_cast<ChirpVoiceSession*>(voice));
}
extern "C" JNIEXPORT jlong JNICALL JNI_VOICE(drain)(JNIEnv*, jobject, jlong voice, jboolean enable) {
  return static_cast<jlong>(chirp_voice_take_switch_drops(reinterpret_cast<ChirpVoiceSession*>(voice), enable));
}
