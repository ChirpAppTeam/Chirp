// Host and Debug instrumentation only. Call the production WebRTC interfaces.
#include <array>
#include <jni.h>
#include "api/crypto/frame_decryptor_interface.h"
#include "api/crypto/frame_encryptor_interface.h"

#ifdef CHIRP_HOST_FRAME_TEST
// On a synthetic, synchronous test call only, inject an intent change between
// Rust sealing the frame and the JNI sender's final receipt validation.
static thread_local JNIEnv* caller;
static thread_local jobject action;
void BeforeReceipt() {
  if (!action) return;
  auto task = action;
  action = nullptr;
  caller->CallVoidMethod(task, caller->GetMethodID(caller->GetObjectClass(task), "run", "()V"));
}

// Hold an extra reference exactly as a WebRTC track does. A late callback can
// still reach the C++ object, but it must no longer transform audio.
extern "C" JNIEXPORT jboolean JNICALL
Java_cn_youzifeile_chirp_data_HostFrameProbe_reference(JNIEnv*, jobject, jlong handle, jboolean tx, jboolean acquire) {
  if (!handle) return JNI_FALSE;
  webrtc::RefCountInterface* frame = nullptr;
  if (tx) frame = reinterpret_cast<webrtc::FrameEncryptorInterface*>(handle);
  else frame = reinterpret_cast<webrtc::FrameDecryptorInterface*>(handle);
  if (!acquire) return frame->Release() == webrtc::RefCountReleaseStatus::kDroppedLastRef;
  frame->AddRef();
  return JNI_TRUE;
}
#endif

extern "C" JNIEXPORT jbyteArray JNICALL
Java_cn_youzifeile_chirp_data_FrameProbe_apply(JNIEnv* env, jobject, jlong handle, jboolean tx, jbyteArray bytes) {
  std::array<uint8_t, 4126> in{}, out{};
  const auto n = env->GetArrayLength(bytes);
  if (!handle || n < 0 || n > 4126) return nullptr;
  env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte*>(in.data()));
  if (env->ExceptionCheck()) return nullptr;
  size_t count = 0;
  constexpr auto audio = webrtc::MediaType::AUDIO;
  if (tx) {
    auto* f = reinterpret_cast<webrtc::FrameEncryptorInterface*>(handle);
    const auto capacity = f->GetMaxCiphertextByteSize(audio, n);
    if (capacity > out.size()) return nullptr;
    f->AddRef();
    const int error = f->Encrypt(audio, 0, {}, std::span(in).first(n), std::span(out).first(capacity), &count);
    f->Release();
    if (error) return nullptr;
  } else {
    auto* f = reinterpret_cast<webrtc::FrameDecryptorInterface*>(handle);
    const auto capacity = f->GetMaxPlaintextByteSize(audio, n);
    if (capacity > out.size()) return nullptr;
    f->AddRef();
    const auto r = f->Decrypt(audio, {}, {}, std::span(in).first(n), std::span(out).first(capacity));
    f->Release();
    if (!r.IsOk()) return nullptr;
    count = r.bytes_written;
  }
  if (!count || count > out.size()) return nullptr;
  auto result = env->NewByteArray(static_cast<jsize>(count));
  if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(count), reinterpret_cast<jbyte*>(out.data()));
  return result;
}

#ifdef CHIRP_HOST_FRAME_TEST
extern "C" JNIEXPORT jbyteArray JNICALL
Java_cn_youzifeile_chirp_data_HostFrameProbe_duringReceipt(JNIEnv* env, jobject self, jlong handle, jbyteArray bytes,
                                                       jobject task) {
  caller = env;
  action = task;
  auto result = Java_cn_youzifeile_chirp_data_FrameProbe_apply(env, self, handle, true, bytes);
  action = nullptr;
  caller = nullptr;
  return result;
}
#endif
