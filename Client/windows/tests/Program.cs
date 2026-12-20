using System.Runtime.InteropServices;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text;
using Chirp;
using Concentus;
using Concentus.Enums;
using Windows.Graphics.Imaging;
using Windows.Storage.Streams;
using Windows.System;
using Windows.UI.Core;

#if ROOM_PROBE
if (args is ["--rotation-probe"])
{
    await RoomAudioProbe.Run();
    return;
}
#endif

if (args is ["--room-codec"])
{
    RoomCodec.Run();
    return;
}

if (args is ["--check-sounds", var folder])
{
    await SecurityAudioChecks.Run(folder);
    return;
}
if (args is ["--play-security"])
{
    await SecurityAudioChecks.PlayOutput();
    return;
}

if (args.Contains("--smooth-join-capture"))
{
    await CaptureHandoffChecks.Run();
    return;
}

if (args.Contains("--hello-probe") || args.Contains("--hello-unlock"))
{
    await LoginResumptionChecks.CheckProvider(args.Contains("--hello-unlock"));
    return;
}
await BehaviorChecks.Run();
RoomBehaviorChecks.Run();
RotationWaveChecks.Run();
CaptureHandoffChecks.CheckFences();
LoginResumptionChecks.CheckKeyDeletion();
UninstallChecks.Run();
await DefaultAudioDeviceChecks.Run();

static void Check(bool pass, string reason)
{
    if (!pass) throw new InvalidOperationException(reason);
}

foreach (var keypad in new[] { false, true })
{
    var status = new CorePhysicalKeyStatus { ScanCode = 0x1C, IsExtendedKey = keypad, RepeatCount = 1 };
    ChatKeyAction Enter(bool composing = false, VirtualKey modifier = VirtualKey.None) =>
        ChatKeyboard.KeyDown(VirtualKey.Enter, status, composing, key => key == modifier);

    Check(Enter(composing: true) == ChatKeyAction.PassThrough &&
          Enter(composing: true, VirtualKey.Shift) == ChatKeyAction.PassThrough, "leave composition to the IME");
    foreach (var modifier in new[] { VirtualKey.Shift, VirtualKey.Control, VirtualKey.Menu, VirtualKey.LeftWindows, VirtualKey.RightWindows })
        Check(Enter(modifier: modifier) == ChatKeyAction.PassThrough, $"modified Enter should pass through ({modifier})");
    Check(Enter() == ChatKeyAction.Send, "first Enter sends");
    status.WasKeyDown = true;
    Check(Enter() == ChatKeyAction.SuppressRepeat, "held Enter should neither send nor add a newline");
    Check(Enter(modifier: VirtualKey.Shift) == ChatKeyAction.PassThrough, "Shift+Enter should still edit");
}
Console.WriteLine("PASS main and keypad Enter, repeats, modified keys and IME composition");

using (var service = new AudioService())
{
    Check(service.Preset == 2 && !service.Communications && service.Denoise && service.AdaptiveGainDb > 0,
        "default to software echo cancellation, auto gain and RNNoise");
    service.Preset = 0;
    Check(service.Communications && service.Denoise, "saved Windows communications and RNNoise preset");
    service.Preset = 2;
    Check(!service.Communications && service.Denoise, "saved software processing and RNNoise preset");
    service.Preset = 1;
    Check(service.Communications && !service.Denoise, "switch back to Windows communications");
    service.Preset = -1;
    Check(service.Preset == 2 && !service.Communications && service.Denoise, "unknown preset falls back to software processing");
    Check(!service.Activation, "fresh installation should leave voice activation off");
    service.BeginEntry("entry-A");
    var until = AudioService.Now + 20_000;
    bool Grant(string id, long revision, long generation = 1, string prior = "")
    {
        var view = CaptureHandoffChecks.Snapshot("entry-A", id, until, revision, generation, prior);
        return service.Renew(view) && service.ConfirmCapture(service.CaptureEpoch, view);
    }
    Check(Grant("group", 1) && service.Permitted("entry-A", "group"), "matching admission lease");
    Check(!service.Renew(CaptureHandoffChecks.Snapshot("entry-B", "group", until, 9)), "foreign admission renewal");
    Check(service.Renew(CaptureHandoffChecks.Snapshot("entry-A", "group", 0, 3)) &&
        !Grant("group", 2) && !service.Permitted("entry-A", "group"), "revocation beats delayed snapshot");
    service.StartCapture("group");
    Check(!service.HasInput && !service.CanTransmit("group"), "a withdrawn lease skips capture while the roster is verified");
    Check(Grant("new-group", 4, 2), "fresh verified group");
    service.StartCapture("group");
    Check(!service.HasInput && service.Permitted("entry-A", "new-group") && !service.CanTransmit("new-group"),
        "a delayed start cannot capture for a previous roster or transmit from a lease alone");
    service.RevokeCapture();
    Check(!service.Permitted("entry-A", "new-group") && service.CanPlay("entry-A", "new-group"),
        "local mute failed to revoke capture independently of playback");
    Check(Grant("trio", 5, 3, "new-group") && service.Permitted("entry-A", "trio")
        && !service.Permitted("entry-A", "new-group"), "prepared admission switches the exact media permit");
    Check(!Grant("new-group", 4, 2) && service.Permitted("entry-A", "trio"),
        "a delayed old grant cannot reopen the previous audience");
    Check(service.Renew(CaptureHandoffChecks.Snapshot("entry-A", "trio", 0, 6, 3, playback: until))
        && service.CanPlay("entry-A", "trio") && !service.Permitted("entry-A", "trio"), "receive grace cannot enable capture");
    service.StartCapture("trio");
    Check(!service.HasInput && !service.CanPlay("entry-A", "group"), "grace follows only the installed group");
    Check(service.Renew(CaptureHandoffChecks.Snapshot("entry-A", "trio", 0, 7, 3)) && !service.CanPlay("entry-A", "trio"),
        "withdrawal closes both directions");
    service.BeginEntry("entry-B");
    Check(!Grant("group", 4), "previous admission cannot renew");
}
var mixer = new AudioService.Mixer { Listen = false };
var deadline = AudioService.Now + 10_000;
mixer.Install("", deadline, "", new Dictionary<string, long>(), ["member", "peer"]);
mixer.Add("peer", [500], deadline); mixer.Add("local-test", [1250], deadline);
byte[] output = new byte[2]; mixer.Read(output);
Check(MemoryMarshal.Cast<byte, short>(output)[0] == 1250, "local replay while room listening is off");
mixer.Listen = true; mixer.Add("peer", [500], deadline); mixer.Install("", AudioService.Now - 1, "", new Dictionary<string, long>(), ["member", "peer"]); mixer.Read(output);
Check(MemoryMarshal.Cast<byte, short>(output)[0] == 0, "withdrawal applies to already queued audio");
Console.WriteLine("PASS local playback, VAD default and audio lease revocation");

using (var decoder = OpusCodecFactory.CreateDecoder(48000, 1))
{
    // One 20 ms, 400 Hz SILK frame. The same peer alternates between voice and DTX.
    var tone = Convert.FromHexString("28822e38f043dbaec91bf391756b9e04f658daa09409930b46f83cbbe22968267e636b99ddb9babf93d938e0d564fbc0");
    Check(AudioService.DecodePacket(decoder, [0xF8, 0xFF, 0xFE]).Length == 960, "initial WebRTC silence");
    foreach (var (packet, duration) in new (byte[], int)[]
    {
        ([0x28], 960), ([0x28, 0], 960), ([0xF8], 960),
        ([0x39], 5760), ([0x2B, 0x41, 2, 0, 0], 960)
    })
    {
        Check(AudioService.DecodePacket(decoder, tone).Any(s => Math.Abs((int)s) > 500), "speech after a silent interval");
        Check(AudioService.DecodePacket(decoder, packet).Length == duration, "DTX after speech must decode for its full duration");
    }
    Check(AudioService.DecodePacket(decoder, [0x2B]).Length == 0, "incomplete frame count");
    Check(AudioService.DecodePacket(decoder, [0x29, 0]).Length == 0, "truncated two-frame packet");
    var mixed = AudioService.DecodePacket(decoder, [0x2A, 0, .. tone.AsSpan(1)]);
    Check(mixed.Length == 1920 && mixed.Skip(960).Any(s => Math.Abs((int)s) > 500), "voice in the same packet after DTX stays audible");

    using var encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
    const string prefix = "libopus ";
    var codecName = decoder.GetVersionString();
    Check(codecName.StartsWith(prefix, StringComparison.Ordinal) &&
        Version.TryParse(codecName[prefix.Length..], out var nativeVersion) && nativeVersion >= new Version(1, 6, 1) &&
        encoder.GetVersionString() == codecName, $"expected native libopus 1.6.1 or newer, got {codecName}");
    var speechSamples = AudioService.DecodePacket(decoder, tone);
    var compressedSpeech = new byte[1275];
    var encodedLength = encoder.Encode(speechSamples, speechSamples.Length, compressedSpeech, compressedSpeech.Length);
    using var receiver = OpusCodecFactory.CreateDecoder(48000, 1);
    var decodedSpeech = AudioService.DecodePacket(receiver, compressedSpeech.AsSpan(0, encodedLength));
    Check(decodedSpeech.Length == speechSamples.Length && decodedSpeech.Any(s => Math.Abs((int)s) > 500), "native speech round trip");
    Console.WriteLine($"PASS {codecName} voice encoding and decoding");
}
Console.WriteLine("PASS Opus speech, DTX, invalid packet recovery and resumed speech");

mixer.Master = 50;
mixer.Install("", deadline, "", new Dictionary<string, long>(), ["member", "peer"]);
mixer.Add("peer", [500, 500], deadline);
mixer.AddCue([2000, 2000], deadline);
mixer.Read(output);
Check(MemoryMarshal.Cast<byte, short>(output)[0] == 1250, "room cue and peer share the master output gain");
mixer.ClearCues();
mixer.Read(output);
Check(MemoryMarshal.Cast<byte, short>(output)[0] == 250, "cancelling a cue keeps the peer audible");
mixer.Listen = false;
mixer.AddCue([2000], deadline);
mixer.Read(output);
Check(MemoryMarshal.Cast<byte, short>(output)[0] == 0, "room cues follow the listening control");
Console.WriteLine("PASS room cue gain, cancellation and listening controls");
await SecurityAudioChecks.Run(AppContext.BaseDirectory);

using var audio = new AudioService();
audio.BeginEntry("one"); audio.SetPeerVolume("peer", 175); audio.BeginEntry("one");
Check(audio.PeerVolume("peer") == 175, "recovery lost level");
audio.BeginEntry("new"); Check(audio.PeerVolume("peer") == 100, "per-entry level leaked");
Console.WriteLine("PASS three-second microphone clip, discard, late callbacks and per-call volume");

var animatedPath = Path.Combine(AppContext.BaseDirectory, "Fixtures", "pairing-animated.png");
var rejectedAnimation = false;
try { await AvatarImage.Prepare(animatedPath); }
catch (IOException e) when (e.Message == "AVATAR_INVALID") { rejectedAnimation = true; }
Check(rejectedAnimation, "animated PNG used as avatar");
Console.WriteLine("PASS animated avatar rejected by the Windows import path");

var temp = Directory.CreateTempSubdirectory("ChirpAvatar-");
try
{
    async Task<byte[]> Encode(Guid codec)
    {
        const int w = 100, h = 50;
        var pixels = new byte[w * h * 4];
        for (var y = 0; y < h; y++)
            for (var x = 0; x < w; x++)
            {
                var offset = (y * w + x) * 4;
                pixels[offset + (x is < 25 or >= 75 ? 1 : x < 50 ? 2 : 0)] = 255;
                pixels[offset + 3] = 255;
            }
        using var dest = new InMemoryRandomAccessStream();
        var encoder = await BitmapEncoder.CreateAsync(codec, dest);
        encoder.SetPixelData(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Ignore, w, h, 96, 96, pixels);
        await encoder.FlushAsync(); dest.Seek(0);
        using var reader = new DataReader(dest); await reader.LoadAsync((uint)dest.Size);
        var bytes = new byte[(int)dest.Size]; reader.ReadBytes(bytes); return bytes;
    }
    async Task CheckAvatar(byte[] bytes, string ext, bool rotated)
    {
        var path = Path.Combine(temp.FullName, "input." + ext);
        await File.WriteAllBytesAsync(path, bytes);
        var thumbnail = await Images.Thumbnail(path);
        Check(thumbnail is { Length: > 28 and <= 6116 } && thumbnail[0] == 0xff && thumbnail[1] == 0xd8, "wire-sized JPEG thumbnail");
        using var preview = await Images.AttachmentImage(bytes, 2048);
        using var thumbnailPreview = await Images.AttachmentImage(thumbnail!, 256);
        Check(preview.PixelWidth == thumbnailPreview.PixelWidth && preview.PixelHeight == thumbnailPreview.PixelHeight
            && ((preview.PixelWidth < preview.PixelHeight) == rotated), "original and thumbnail EXIF orientation");
        var png = await AvatarImage.Prepare(path);
        Check(!Encoding.UTF8.GetString(png).Contains("PRIVATE-FIXTURE-DATA", StringComparison.Ordinal), "original metadata retained");
        using var result = new InMemoryRandomAccessStream();
        await result.WriteAsync(png.AsBuffer()); result.Seek(0);
        var decoder = await BitmapDecoder.CreateAsync(result);
        Check(decoder.DecoderInformation.CodecId == BitmapDecoder.PngDecoderId && decoder.PixelWidth == 240 && decoder.PixelHeight == 240, "normalized avatar PNG");
        var data = (await decoder.GetPixelDataAsync(BitmapPixelFormat.Bgra8, BitmapAlphaMode.Straight, new(), ExifOrientationMode.IgnoreExifOrientation, ColorManagementMode.DoNotColorManage)).DetachPixelData();
        int Pixel(int x, int y, int component) => data[(y * 240 + x) * 4 + component];
        Check(rotated ? Pixel(120, 60, 2) > 200 && Pixel(120, 180, 0) > 200 : Pixel(60, 120, 2) > 200 && Pixel(180, 120, 0) > 200, "center crop or EXIF orientation");
    }
    var invalidImage = Path.Combine(temp.FullName, "invalid.jpg");
    await File.WriteAllTextAsync(invalidImage, "not a JPEG");
    var rejected = false;
    try { await Images.Thumbnail(invalidImage); } catch { rejected = true; }
    Check(rejected && await Images.Thumbnail(Path.ChangeExtension(invalidImage, ".txt")) is null, "supported image must decode before upload");
    await CheckAvatar(await Encode(BitmapEncoder.PngEncoderId), "png", false);
    var jpeg = await Encode(BitmapEncoder.JpegEncoderId);
    await CheckAvatar(jpeg, "jfif", false);
    // JPEG APP1 encodes TIFF orientation 6 (90° clockwise); COM is private source metadata.
    var exif = Convert.FromHexString("FFE1002245786966000049492A0008000000010012010300010000000600000000000000");
    var comment = Encoding.ASCII.GetBytes("PRIVATE-FIXTURE-DATA");
    await CheckAvatar([..jpeg[..2], ..exif, 0xFF, 0xFE, 0, (byte)(comment.Length + 2), ..comment, ..jpeg[2..]], "jpeg", true);
    Console.WriteLine("PASS Windows PNG/JPEG thumbnails, original image previews, EXIF rotation, avatar crop and metadata removal");
    if (args.FirstOrDefault() is { } heif)
    {
        await CheckAvatar(await File.ReadAllBytesAsync(heif), "heic", false);
        Console.WriteLine("PASS Windows HEIF decoding and normalization");
    }
    else
    {
        byte[]? encoded = null;
        try { encoded = await Encode(BitmapEncoder.HeifEncoderId); }
        catch (Exception e) when (e is COMException or NotSupportedException or ArgumentException)
        { Console.WriteLine($"SKIP HEIF generation — encoder {e.HResult:X8}"); }
        if (encoded is not null) { await CheckAvatar(encoded, "heic", false); Console.WriteLine("PASS Windows HEIF decoding and normalization"); }
    }
}
finally { temp.Delete(true); }

await QrChecks.Run();
