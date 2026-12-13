#import <Foundation/Foundation.h>

@class LKRTCRtpReceiver, LKRTCRtpSender;

NS_ASSUME_NONNULL_BEGIN

@interface ChirpAudioOutput : NSObject
@property(nonatomic, readonly) NSData *data;
@property(nonatomic, readonly) BOOL (^valid)(void);
- (instancetype)initWithData:(NSData *)data valid:(BOOL (^)(void))valid;
@end

/// Installs the mandatory encoded-audio transform on this receiver. A nil
/// result from openFrame discards the frame before the jitter buffer/decoder.
FOUNDATION_EXPORT BOOL ChirpInstallVoiceReceiver(LKRTCRtpReceiver *receiver,
    ChirpAudioOutput * _Nullable (^openFrame)(NSData *encryptedFrame));

/// Drops every frame for which no authorized ciphertext is available.
FOUNDATION_EXPORT BOOL ChirpInstallVoiceSender(LKRTCRtpSender *sender,
    ChirpAudioOutput * _Nullable (^sealFrame)(NSData *opus, uint64_t earliestCaptureMS));

NS_ASSUME_NONNULL_END
