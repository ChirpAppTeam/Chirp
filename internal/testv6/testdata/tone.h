// In-memory codec for the waiting-room test on macOS. Each bridge is one
// endpoint. Each incoming direction has independent Opus decoder history.
#include <AudioToolbox/AudioToolbox.h>
#include <math.h>

enum { samples = 960, sources = 3, needPacket = 1 }; // mono, 48 kHz, 20 ms
static const AudioStreamBasicDescription pcm = {
    .mSampleRate = 48000, .mFormatID = kAudioFormatLinearPCM,
    .mFormatFlags = kAudioFormatFlagsNativeFloatPacked, .mBytesPerPacket = 4,
    .mFramesPerPacket = 1, .mBytesPerFrame = 4, .mChannelsPerFrame = 1, .mBitsPerChannel = 32
};
static const AudioStreamBasicDescription opus = {
    .mSampleRate = 48000, .mFormatID = kAudioFormatOpus,
    .mFramesPerPacket = samples, .mChannelsPerFrame = 1
};
static AudioConverterRef encoder, decoders[sources];

typedef struct {
    AudioBuffer buffer;
    AudioStreamPacketDescription packet;
    UInt32 count;
} ToneInput;

static OSStatus supply_tone(AudioConverterRef converter, UInt32 *count, AudioBufferList *data,
                           AudioStreamPacketDescription **packets, void *context) {
    ToneInput *input = context;
    if (!input->count) { *count = 0; return needPacket; }
    if (*count < input->count) return kAudio_ParamError;
    *count = input->count;
    input->count = 0;
    data->mBuffers[0] = input->buffer;
    if (packets) *packets = &input->packet;
    return noErr;
}

static size_t tone_encode(uint8_t *out, UInt32 capacity) {
    if (!encoder && AudioConverterNew(&pcm, &opus, &encoder)) return 0;
    float wave[samples];
    for (int i = 0; i < samples; i++) wave[i] = 0.3f * sinf(2 * M_PI * i / 48);
    ToneInput input = {.buffer = {1, sizeof wave, wave}, .count = samples};
    AudioBufferList output = {1, {{1, capacity, out}}};
    AudioStreamPacketDescription packet;
    UInt32 count = 1;
    if (AudioConverterFillComplexBuffer(encoder, supply_tone, &input, &count, &output, &packet)
        || count != 1 || packet.mStartOffset != 0) return 0;
    return packet.mDataByteSize;
}

static int tone_decode(unsigned source, ChirpBytes frame) {
    if (source >= sources) return 0;
    AudioConverterRef *decoder = &decoders[source];
    if (!*decoder && AudioConverterNew(&opus, &pcm, decoder)) return 0;
    ToneInput input = {.buffer = {1, (UInt32)frame.len, (void *)frame.ptr},
                       .packet = {0, samples, (UInt32)frame.len}, .count = 1};
    float wave[samples];
    AudioBufferList output = {1, {{1, sizeof wave, wave}}};
    UInt32 count = samples;
    // The decoder may consume priming samples, return a shorter first block
    // and request the next packet. Never pad a missing block with silence.
    OSStatus result = AudioConverterFillComplexBuffer(*decoder, supply_tone, &input, &count, &output, NULL);
    if ((result && result != needPacket) || input.count || !count || count > samples) return 0;
    // Require the 1 kHz marker, including on the first (partly primed) frame.
    double re = 0, im = 0;
    for (UInt32 i = 0; i < count; i++) {
        re += wave[i] * cos(2 * M_PI * i / 48);
        im += wave[i] * sin(2 * M_PI * i / 48);
    }
    return hypot(re, im) > count * 0.02;
}

static void tone_close(void) {
    if (encoder) AudioConverterDispose(encoder);
    for (int i = 0; i < sources; i++)
        if (decoders[i]) AudioConverterDispose(decoders[i]);
}
