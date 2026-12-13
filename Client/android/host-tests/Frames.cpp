// Host tests only. Exercise the exact WebRTC virtual calls used in production.
#include <array>
#include <jni.h>
#include "api/crypto/frame_decryptor_interface.h"
#include "api/crypto/frame_encryptor_interface.h"

// Hold an extra reference exactly as a WebRTC track does. A late callback can
// still reach the C++ object, but it must no longer transform audio.
extern "C" JNIEXPORT jboolean JNICALL
Java_cn_youzifeile_chirp_data_FrameProbe_reference(JNIEnv*, jobject, jlong handle, jboolean tx, jboolean acquire) {
  if (!handle) return JNI_FALSE;
  webrtc::RefCountInterface* frame = nullptr;
  if (tx) frame = reinterpret_cast<webrtc::FrameEncryptorInterface*>(handle);
  else frame = reinterpret_cast<webrtc::FrameDecryptorInterface*>(handle);
  if (!acquire) return frame->Release() == webrtc::RefCountReleaseStatus::kDroppedLastRef;
  frame->AddRef();
  return JNI_TRUE;
}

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
