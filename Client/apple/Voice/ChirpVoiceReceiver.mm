#import "ChirpVoiceReceiver.h"
#import <LiveKitWebRTC/RTCRtpReceiver.h>

#import <LiveKitWebRTC/RTCRtpSender.h>
#include <algorithm>
#include <array>
#include <cstring>
#include <mutex>
#include <strings.h>
#include <time.h>
#include "api/frame_transformer_interface.h"
#include "api/crypto/frame_decryptor_interface.h"
#include "api/crypto/frame_encryptor_interface.h"
#include "api/make_ref_counted.h"
#include "api/rtp_receiver_interface.h"
#include "api/rtp_sender_interface.h"

NS_ASSUME_NONNULL_BEGIN

// The same accessor used by RTCFrameCryptor.mm in the pinned Apple framework.
@interface LKRTCRtpReceiver (ChirpNativeReceiver)
@property(nonatomic, readonly) webrtc::scoped_refptr<webrtc::RtpReceiverInterface> nativeRtpReceiver;
@end

@interface LKRTCRtpSender (ChirpNativeSender)
@property(nonatomic, readonly) webrtc::scoped_refptr<webrtc::RtpSenderInterface> nativeRtpSender;
@end

@implementation ChirpAudioOutput
- (instancetype)initWithData:(NSData *)data valid:(BOOL (^)(void))valid {
  if ((self = [super init])) { _data = data; _valid = [valid copy]; }
  return self;
}
@end

namespace {
using OpenFrame = ChirpAudioOutput * _Nullable (^)(NSData *);
using SealFrame = ChirpAudioOutput * _Nullable (^)(NSData *, uint64_t, uint64_t);
constexpr size_t kMaxOpus = 4096;
constexpr size_t kOverhead = 30;

// Admitted peer connections require a frame cryptor from creation. WebRTC
// discards nonempty outbound content or supplies zero payload to the decoder
// while the corresponding cryptor is missing. SRTP is still applied outside.
size_t Deliver(ChirpAudioOutput * _Nullable result, std::span<uint8_t> output, size_t expected) {
  if (!expected || output.size() < expected) return 0;
  if (!result || result.data.length != expected || !result.valid()) return 0;
  memcpy(output.data(), result.data.bytes, expected);
  if (!result.valid()) {
    std::fill_n(output.begin(), expected, uint8_t{0});
    return 0;
  }
  return expected;
}

// The framework uses Chromium libc++'s trivial-ABI unique_ptr for both
// Transform and OnTransformedFrame. The bridge target enables the same ABI.
// ChannelSend invokes the transformer on the encoder queue, with the capture
// timestamp of the first PCM block. Its later FrameEncryptor receives only
// bytes. Carry the source time in that very frame, across the worker queue.
// The per-installation cookie rejects untagged input and other senders.
using Cookie = std::array<uint8_t, 16>;
struct CaptureTimes { uint64_t historyMS, sourceMS; };
constexpr size_t kPrefix = sizeof(Cookie) + sizeof(CaptureTimes);

// Locally encoded Opus only. RFC 6716 sections 3.1 and 4.2.3, as in the
// pinned WebRTC WebRtcOpus_PacketHasFec. Restrict the fast path to one
// 10/20 ms frame. For SILK and hybrid this means exactly one VAD and one
// LBRR bit per channel. Anything else keeps the full history fence.
bool SingleFrameWithoutFec(std::span<const uint8_t> opus) {
  if (opus.size() < 2 || (opus[0] & 3) != 0) return false;
  const unsigned config = opus[0] >> 3;
  if (config >= 16) return (config & 3) >= 2;  // CELT has no LBRR.
  if (config < 12 && (config & 3) >= 2) return false;
  const uint8_t lbrr = (opus[0] & 4) ? 0x50 : 0x40;
  return (opus[1] & lbrr) == 0;
}

class CaptureStamp : public webrtc::FrameTransformerInterface {
 public:
  explicit CaptureStamp(Cookie cookie) : cookie_(cookie) {}

  void RegisterTransformedFrameCallback(webrtc::scoped_refptr<webrtc::TransformedFrameCallback> sink) override {
    std::lock_guard lock(mutex_);
    sink_ = std::move(sink);
    history_ = {};
  }
  void UnregisterTransformedFrameCallback() override { RegisterTransformedFrameCallback(nullptr); }

  void Transform(std::unique_ptr<webrtc::TransformableFrameInterface> frame) override {
    const auto opus = frame->GetData();
    if (opus.empty()) {
      // Empty DTX events carry no microphone content and must not advance the
      // history of content-bearing packets.
      webrtc::scoped_refptr<webrtc::TransformedFrameCallback> sink;
      {
        std::lock_guard lock(mutex_);
        sink = sink_;
      }
      if (sink) sink->OnTransformedFrame(std::move(frame));
      return;
    }
    uint64_t captured = 0;
    if (frame->GetDirection() == webrtc::TransformableFrameInterface::Direction::kSender &&
        opus.size() <= kMaxOpus && strcasecmp(frame->GetMimeType().c_str(), "audio/opus") == 0) {
      // The pinned AudioCodingModule uses -1 for an absent timestamp.
      captured = static_cast<webrtc::TransformableAudioFrameInterface*>(frame.get())->AbsoluteCaptureTimestamp().value_or(0);
      if (captured > clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1'000'000) captured = 0;
    }
    const uint32_t rtp = frame->GetTimestamp();
    uint64_t earliest = 0;
    webrtc::scoped_refptr<webrtc::TransformedFrameCallback> sink;
    {
      std::lock_guard lock(mutex_);
      // FineAudioBuffer can carry part of a 10 ms block into the next input.
      // Opus can carry lookahead and FEC from the preceding packet. Require
      // at least two real predecessors and the same 40 ms of source history
      // used by two 20 ms packets. At 10 ms four predecessors cover it.
      if (!captured || !history_[0].captureMS || captured < history_[0].captureMS ||
          ssrc_ != frame->GetSsrc() || static_cast<int32_t>(rtp - rtp_) <= 0) {
        history_ = {};
      }
      for (size_t i = 1; i < history_.size(); ++i) {
        if (history_[i].captureMS && rtp - history_[i].rtp >= kHistoryTicks) {
          earliest = history_[i].captureMS;
          break;
        }
      }
      std::move_backward(history_.begin(), history_.end() - 1, history_.end());
      history_[0] = {captured, rtp};
      ssrc_ = frame->GetSsrc();
      rtp_ = rtp;
      sink = sink_;
    }
    if (!earliest || !sink) return;
    std::array<uint8_t, kPrefix + kMaxOpus> tagged;
    memcpy(tagged.data(), cookie_.data(), cookie_.size());
    // Keep the first PCM timestamp separate from the conservative history
    // stamp. A queued old frame must never acquire a new source on dequeue.
    const CaptureTimes times{earliest, SingleFrameWithoutFec(opus) ? captured : earliest};
    memcpy(tagged.data() + cookie_.size(), &times, sizeof(times));
    memcpy(tagged.data() + kPrefix, opus.data(), opus.size());
    const size_t size = kPrefix + opus.size();
    frame->SetData(std::span(tagged).first(size));
    std::fill_n(static_cast<volatile uint8_t *>(tagged.data()), size, uint8_t{0});
    sink->OnTransformedFrame(std::move(frame));
  }

 private:
  Cookie const cookie_;
  std::mutex mutex_;
  webrtc::scoped_refptr<webrtc::TransformedFrameCallback> sink_;
  struct SourceStamp { uint64_t captureMS; uint32_t rtp; };
  static constexpr uint32_t kHistoryTicks = 40 * 48;  // Opus RTP uses 48 kHz.
  std::array<SourceStamp, 4> history_{};
  uint32_t rtp_ = 0, ssrc_ = 0;
};

class VoiceSender : public webrtc::FrameEncryptorInterface {
 public:
  VoiceSender(Cookie cookie, SealFrame seal) : cookie_(cookie), seal_([seal copy]) {}

  size_t GetMaxCiphertextByteSize(webrtc::MediaType type, size_t size) override {
    return type == webrtc::MediaType::AUDIO && size > kPrefix && size <= kPrefix + kMaxOpus
        ? size - kPrefix + kOverhead : 0;
  }

  int Encrypt(webrtc::MediaType type, uint32_t, std::span<const uint8_t>,
              std::span<const uint8_t> input, std::span<uint8_t> output, size_t *written) override {
    *written = 0;
    size_t expected = GetMaxCiphertextByteSize(type, input.size());
    if (!expected || output.size() < expected || memcmp(input.data(), cookie_.data(), cookie_.size())) return -1;
    CaptureTimes times;
    memcpy(&times, input.data() + cookie_.size(), sizeof(times));
    if (!times.historyMS || times.sourceMS < times.historyMS) return -1;
    @autoreleasepool {
      NSData *opus = [NSData dataWithBytes:input.data() + kPrefix length:input.size() - kPrefix];
      *written = Deliver(seal_(opus, times.historyMS, times.sourceMS), output, expected);
      return *written ? 0 : -1;
    }
  }

 private:
  Cookie const cookie_;
  SealFrame const seal_;
};

class VoiceReceiver : public webrtc::FrameDecryptorInterface {
 public:
  explicit VoiceReceiver(OpenFrame open) : open_([open copy]) {}

  size_t GetMaxPlaintextByteSize(webrtc::MediaType type, size_t size) override {
    // WebRTC can include padding in this allocation request. Decrypt sees
    // the unpadded payload and must independently enforce both bounds.
    return type == webrtc::MediaType::AUDIO && size > kOverhead
        ? std::min(size - kOverhead, kMaxOpus) : 0;
  }

  Result Decrypt(webrtc::MediaType type, const std::vector<uint32_t>&,
                 std::span<const uint8_t>, std::span<const uint8_t> input,
                 std::span<uint8_t> output) override {
    if (type != webrtc::MediaType::AUDIO || input.size() <= kOverhead ||
        input.size() > kMaxOpus + kOverhead) return {Status::kFailedToDecrypt, 0};
    size_t expected = input.size() - kOverhead;
    if (output.size() < expected) return {Status::kFailedToDecrypt, 0};
    @autoreleasepool {
      NSData *wire = [NSData dataWithBytes:input.data() length:input.size()];
      size_t written = Deliver(open_(wire), output, expected);
      return {written ? Status::kOk : Status::kFailedToDecrypt, written};
    }
  }

 private:
  OpenFrame const open_;
};
}  // namespace

BOOL ChirpInstallVoiceReceiver(LKRTCRtpReceiver *receiver, OpenFrame openFrame) {
  if (![receiver respondsToSelector:@selector(nativeRtpReceiver)]) return NO;
  auto native = receiver.nativeRtpReceiver;
  if (!native || native->media_type() != webrtc::MediaType::AUDIO) return NO;
  auto cryptor = webrtc::make_ref_counted<VoiceReceiver>(openFrame);
  native->SetFrameDecryptor(cryptor);
  return native->GetFrameDecryptor().get() == cryptor.get();
}

BOOL ChirpInstallVoiceSender(LKRTCRtpSender *sender, SealFrame sealFrame) {
  if (![sender respondsToSelector:@selector(nativeRtpSender)]) return NO;
  auto native = sender.nativeRtpSender;
  if (!native || native->media_type() != webrtc::MediaType::AUDIO) return NO;
  Cookie cookie;
  arc4random_buf(cookie.data(), cookie.size());
  auto cryptor = webrtc::make_ref_counted<VoiceSender>(cookie, sealFrame);
  native->SetFrameEncryptor(cryptor);
  native->SetFrameTransformer(webrtc::make_ref_counted<CaptureStamp>(cookie));
  return native->GetFrameEncryptor().get() == cryptor.get();
}
NS_ASSUME_NONNULL_END
