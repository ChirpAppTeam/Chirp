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

#ifdef CHIRP_HOST_FRAME_TEST
void BeforeReceipt();
#endif

#if defined(CHIRP_HOST_FRAME_TEST) || !defined(NDEBUG)
#define CHIRP_FRAME_PROBE
#endif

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
#ifdef CHIRP_FRAME_PROBE
  // Armed only by the isolated receiver. Readers see immutable, published
  // entries. A delayed base packet must never count as a new source.
  // Never expose a receipt or round identifier, even to instrumentation.
  int64_t Observe(const Id& round, bool previous = false) {
    if (!watching_.load()) {
      base_ = round;
      watching_.store(true);
      return 0;
    }
    const auto count = published_.load();
    for (size_t i = 0; i < count; ++i)
      if (observed_[i].source == round) return previous ? observed_[i].previous : observed_[i].first;
    return 0;
  }
#endif
  // Only the installing thread updates a sender. A callback overlapping either
  // edge drops its output, including a complete pause/resume during encryption.
  void Warning(int64_t until) {
    const auto changing = fence_.fetch_add(1) + 1;
    warning_until_.store(until);
    // Distinct empty slots prevent an old callback from overwriting the first
    // post-warning timestamp just after its last validity check.
    if (until) first_.store(-static_cast<int64_t>(changing));
    fence_.fetch_add(1);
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
    const auto fence = captured ? fence_.load() : 0;
    if (captured) {
      const auto until = warning_until_.load();
      if ((fence & 1) || (until && elapsed_ms() < until)) return 0;
    }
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
#ifdef CHIRP_HOST_FRAME_TEST
    if (captured) BeforeReceipt();
#endif
    auto first = first_.load();
    bool valid = true;
#ifdef CHIRP_FRAME_PROBE
    Id source{};
    uint64_t remaining = 0;
    const bool observe = !captured && watching_.load() && published_.load() < observed_.size();
    if (observe)
      valid = chirp_voice_valid_source(binding_, receipt, source.data(), &remaining) == CHIRP_FRAME_OK && remaining > 0;
#endif
    if (!valid || !active_.load() || !chirp_voice_valid(binding_, receipt) || (captured && fence != fence_.load())) {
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
    const int64_t now = elapsed_ms();
#ifdef CHIRP_FRAME_PROBE
    if (observe && source != base_ && !observing_.test_and_set()) {
      const auto count = published_.load();
      if (count < observed_.size() && !Observe(source)) {
        observed_[count] = {source, now, last_.load()};
        published_.store(count + 1);
      }
      observing_.clear();
    }
#endif
    if (first <= 0) first_.compare_exchange_strong(first, now);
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
  std::atomic<int64_t> warning_until_{0};
  std::atomic<uint64_t> fence_{0};
  std::atomic<int64_t> first_{0}, last_{0};
  std::atomic<int> error_{0};
  std::atomic<int64_t> error_at_{0};
  std::atomic<int64_t> generation_{0};
#ifdef CHIRP_FRAME_PROBE
  std::atomic<bool> watching_{false};
  struct Observation { Id source; int64_t first, previous; };
  std::atomic_flag observing_ = ATOMIC_FLAG_INIT;
  std::atomic<size_t> published_{0};
  Id base_{};
  // One slot for every scheduled round in the six-phase mixed call.
  // A muted phase can still contribute a source when it is unmuted before
  // the following switch, even if no packet arrived in its cutover window.
  std::array<Observation, 6> observed_{};
#endif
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
  Sender(ChirpVoiceBinding* binding, const Id& round, bool ready = true)
      : Callback(binding), round_(round), ready_(ready) {}
  void CaptureReady() { ready_.store(true); }
  size_t GetMaxCiphertextByteSize(webrtc::MediaType, size_t size) override {
    return size <= 1070 ? size + 30 : 1100;
  }
  int Encrypt(webrtc::MediaType type, uint32_t, std::span<const uint8_t>,
              std::span<const uint8_t> frame, std::span<uint8_t> output, size_t* written) override {
    if (!written) return -1;
    *written = 0;
    if (!ready_.load() || type != webrtc::MediaType::AUDIO || frame.empty()) return -1;
    if (frame.size() > 1070) {
      Oversize();
      return -1;
    }
    *written = Process(round_.data(), frame, output, frame.size() + 30);
    return *written ? 0 : -1;
  }

 private:
  const Id round_;
  // A one-shot gate on this immutable binding only. This can never grant
  // mic intent, revive a retired binding or bypass the Rust receipt check.
  std::atomic<bool> ready_;
};

bool ReadId(JNIEnv* env, jbyteArray raw, Id& id) {
  if (!raw || env->GetArrayLength(raw) != 32 || env->ExceptionCheck()) return false;
  env->GetByteArrayRegion(raw, 0, 32, reinterpret_cast<jbyte*>(id.data()));
  return !env->ExceptionCheck();
}
}  // namespace

#define JNI_VOICE(name) Java_cn_youzifeile_chirp_media_NativeVoice_##name

#ifdef CHIRP_FRAME_PROBE
extern "C" JNIEXPORT jlong JNICALL
Java_cn_youzifeile_chirp_data_FrameProbe_firstReceived(JNIEnv* env, jobject, jlong handle, jbyteArray source) {
  Id round{};
  if (!handle || !ReadId(env, source, round)) return 0;
  return reinterpret_cast<Receiver*>(handle)->Observe(round);
}
extern "C" JNIEXPORT jlong JNICALL
Java_cn_youzifeile_chirp_data_FrameProbe_previousReceived(JNIEnv* env, jobject, jlong handle, jbyteArray source) {
  Id round{};
  if (!handle || !ReadId(env, source, round)) return 0;
  return reinterpret_cast<Receiver*>(handle)->Observe(round, true);
}
#endif

extern "C" JNIEXPORT jboolean JNICALL JNI_VOICE(setIntent)(JNIEnv*, jobject, jlong voice, jboolean mic, jboolean listen) {
  return chirp_voice_intent(reinterpret_cast<ChirpVoiceSession*>(voice), mic, listen) == 0;
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(setWarning)(JNIEnv*, jobject, jlong frame, jlong until) {
  reinterpret_cast<Sender*>(frame)->Warning(until);
}
extern "C" JNIEXPORT void JNICALL JNI_VOICE(captureReady)(JNIEnv*, jobject, jlong frame) {
  reinterpret_cast<Sender*>(frame)->CaptureReady();
}
extern "C" JNIEXPORT jlong JNICALL JNI_VOICE(create)(JNIEnv* env, jobject, jlong voice, jbyteArray member, jbyteArray capture,
                                                  jboolean pending) {
  Id entry{}, round{};
  if (!voice || !ReadId(env, member, entry) || (capture && !ReadId(env, capture, round))) return 0;
  auto* binding = chirp_voice_bind(reinterpret_cast<ChirpVoiceSession*>(voice), entry.data(), capture != nullptr);
  if (!binding) return 0;
  const jlong frame = capture
      ? reinterpret_cast<jlong>(new (std::nothrow) Sender(binding, round, !pending))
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
