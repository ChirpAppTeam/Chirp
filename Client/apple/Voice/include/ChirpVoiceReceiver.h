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

/// Both times come from the same local frame, in monotonic uptime milliseconds.
/// historyMS covers the whole encoder lookback. sourceMS also includes any
/// possible packet redundancy. Neither field is sent on the wire.
FOUNDATION_EXPORT BOOL ChirpInstallVoiceSender(LKRTCRtpSender *sender,
    ChirpAudioOutput * _Nullable (^sealFrame)(NSData *opus, uint64_t historyMS, uint64_t sourceMS));

NS_ASSUME_NONNULL_END
