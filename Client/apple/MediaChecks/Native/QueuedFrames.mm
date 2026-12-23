// Exercise the two production callbacks independently of WebRTC's queue timing.
#include "../../Voice/ChirpVoiceReceiver.mm"

namespace webrtc {
// The pinned interface grants its test frame access to the protected constructor.
class MockTransformableAudioFrame final : public TransformableAudioFrameInterface {
 public:
  MockTransformableAudioFrame(uint64_t captured, uint32_t rtp, uint32_t ssrc, uint8_t sample)
      : TransformableAudioFrameInterface(Passkey()), captured_(captured), rtp_(rtp), ssrc_(ssrc), bytes_{0xf8, sample, 2} {}
  std::span<const uint8_t> GetData() const override { return bytes_; }
  void SetData(std::span<const uint8_t> data) override { bytes_.assign(data.begin(), data.end()); }
  uint8_t GetPayloadType() const override { return 111; }
  uint32_t GetSsrc() const override { return ssrc_; }
  uint32_t GetTimestamp() const override { return rtp_; }
  void SetRTPTimestamp(uint32_t value) override { rtp_ = value; }
  Direction GetDirection() const override { return Direction::kSender; }
  std::string GetMimeType() const override { return "audio/opus"; }
  std::optional<Timestamp> ReceiveTime() const override { return {}; }
  std::optional<Timestamp> CaptureTime() const override { return {}; }
  std::optional<TimeDelta> SenderCaptureTimeOffset() const override { return {}; }
  std::span<const uint32_t> GetContributingSources() const override { return {}; }
  const std::optional<uint16_t> SequenceNumber() const override { return {}; }
  std::optional<uint64_t> AbsoluteCaptureTimestamp() const override { return captured_; }
  std::optional<uint8_t> AudioLevel() const override { return {}; }
 private:
  uint64_t captured_;
  uint32_t rtp_, ssrc_;
  std::vector<uint8_t> bytes_;
};
}  // namespace webrtc

class Queue : public webrtc::TransformedFrameCallback {
 public:
  void OnTransformedFrame(std::unique_ptr<webrtc::TransformableFrameInterface> frame) override {
    frames.push_back(std::move(frame));
  }
  std::vector<std::unique_ptr<webrtc::TransformableFrameInterface>> frames;
};

#define CHECK(condition) do { if (!(condition)) { fprintf(stderr, "Failed at line %d\n", __LINE__); return 1; } } while (0)

int main() {
  @autoreleasepool {
    // Only unambiguous single frames without a redundant previous packet
    // may distinguish a new packet from the encoder's continuous lookback.
    auto single = [](uint8_t toc, uint8_t flags) {
      const uint8_t packet[] = {toc, flags, 0};
      return SingleFrameWithoutFec(packet);
    };
    CHECK(single(0xf8, 0xff) && single(0xf0, 0xff));  // CELT 20/10 ms
    CHECK(single(0x48, 0x80) && !single(0x48, 0xc0));  // SILK, mono
    CHECK(single(0x74, 0xa0) && !single(0x74, 0x10) && !single(0x74, 0x40));  // hybrid, both channels
    CHECK(!single(0xf9, 0) && !single(0xfa, 0) && !single(0xfb, 0));
    CHECK(!single(0x50, 0) && !single(0x58, 0) && !single(0xe8, 0));
    CHECK(!SingleFrameWithoutFec({}));
    Cookie cookie{42};
    auto stamp = webrtc::make_ref_counted<CaptureStamp>(cookie);
    auto queue = webrtc::make_ref_counted<Queue>();
    stamp->RegisterTransformedFrameCallback(queue);
    auto capture = [&](uint64_t time, uint32_t sequence, uint32_t source = 1) {
      stamp->Transform(std::make_unique<webrtc::MockTransformableAudioFrame>(time, 960 * sequence, source, sequence));
    };
    // Fixed synthetic timestamps precede the current uptime. Move only the
    // grant boundary while a tagged frame remains in the worker queue.
    uint64_t t = clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1'000'000 - 2000;
    struct Grant {
      uint64_t opening, observed, source;
      unsigned checks;
      bool revokeOnCopy;
    } grant{t - 1, 0, 0, 0, false};
    Grant *state = &grant;
    auto sender = webrtc::make_ref_counted<VoiceSender>(cookie, ^ChirpAudioOutput *(NSData *opus, uint64_t earliest,
                                                                                uint64_t source) {
      state->observed = earliest;
      state->source = source;
      if (earliest <= state->opening || opus.length != 3) return nil;
      NSMutableData *wire = [opus mutableCopy];
      [wire increaseLengthBy:kOverhead];
      return [[ChirpAudioOutput alloc] initWithData:wire valid:^BOOL {
        ++state->checks;
        return !state->revokeOnCopy || state->checks != 2;
      }];
    });
    std::array<uint8_t, 33> output;
    auto seal = [&](std::span<const uint8_t> input) {
      size_t written = 0;
      state->checks = 0;
      sender->Encrypt(webrtc::MediaType::AUDIO, 1, {}, input, output, &written);
      return written;
    };
    capture(t, 1); capture(t + 20, 2); capture(t + 40, 3);
    CHECK(queue->frames.size() == 1 && seal(queue->frames[0]->GetData()) == 33);
    CHECK(state->observed == t && state->source == t + 40 && state->checks == 2 && output[0] == 0xf8 && output[1] == 3);
    auto dtx = std::make_unique<webrtc::MockTransformableAudioFrame>(t + 50, 3360, 1, 0);
    dtx->SetData({});
    stamp->Transform(std::move(dtx));
    CHECK(queue->frames.size() == 2 && queue->frames.back()->GetData().empty());
    queue->frames.pop_back();
    state->opening = t + 50;
    CHECK(seal(queue->frames[0]->GetData()) == 0 && state->source == t + 40);
    capture(t + 60, 4); capture(t + 80, 5); capture(t + 100, 6);
    CHECK(queue->frames.size() == 4);
    CHECK(seal(queue->frames[1]->GetData()) == 0 && seal(queue->frames[2]->GetData()) == 0);
    CHECK(seal(queue->frames[3]->GetData()) == 33 && state->observed == t + 60 && output[1] == 6);
    state->revokeOnCopy = true;
    CHECK(seal(queue->frames[3]->GetData()) == 0 && state->checks == 2);
    CHECK(std::all_of(output.begin(), output.end(), [](uint8_t byte) { return byte == 0; }));
    std::array<uint8_t, kPrefix + 3> untagged{};
    CHECK(seal(untagged) == 0 && state->checks == 0);
    capture(UINT64_MAX, 7); capture(t + 140, 8); capture(t + 160, 9);
    CHECK(queue->frames.size() == 4);
    capture(t + 180, 10, 2); capture(t + 200, 11, 2); capture(t + 220, 12, 2);
    CHECK(queue->frames.size() == 5);
    capture(t + 120, 13, 2); capture(t + 240, 14, 2);
    CHECK(queue->frames.size() == 5);

    // A 10 ms encoder must cover the same capture history across a grant.
    stamp->RegisterTransformedFrameCallback(queue);
    queue->frames.clear();
    state->revokeOnCopy = false;
    state->opening = t + 45;
    for (uint32_t i = 0; i < 10; ++i) {
      stamp->Transform(std::make_unique<webrtc::MockTransformableAudioFrame>(t + 10 * i, 480 * i, 3, i));
      if (i < 4) { CHECK(queue->frames.empty()); continue; }
      CHECK(queue->frames.size() == i - 3);
      CHECK(seal(queue->frames.back()->GetData()) == (i == 9 ? 33 : 0));
      CHECK(state->observed == t + 10 * (i - 4) && state->source == t + 10 * i);
    }
    auto previous = std::make_unique<webrtc::MockTransformableAudioFrame>(t + 100, 4800, 3, 10);
    const uint8_t redundant[] = {0x40, 0x40, 1};
    previous->SetData(redundant);
    stamp->Transform(std::move(previous));
    CHECK(seal(queue->frames.back()->GetData()) == 33 && state->source == t + 60 && state->observed == t + 60);
    puts("PASS queued origin, codec history, source resets and final handoff");
  }
}
