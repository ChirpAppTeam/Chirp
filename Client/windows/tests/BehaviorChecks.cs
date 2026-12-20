using System.Globalization;
using System.Text.Json.Nodes;

namespace Chirp;

internal static class BehaviorChecks
{
    private static void Check(bool pass, string reason)
    {
        if (!pass) throw new InvalidOperationException(reason);
    }

    internal static async Task Run()
    {
        IdentityDirectoryChecks.Run();
        await CheckRegistrationBackup();
        CheckApplicationReceipts();
        var centered = WindowPlacement.Fit(0, 0, 1920, 1040, 96);
        Check(centered == new WindowPlacement(368, 130, 1184, 780, 420, 420), "initial window size");
        var second = WindowPlacement.Fit(-1920, -50, 1860, 1080, 144);
        Check(second == new WindowPlacement(-1878, -32, 1776, 1044, 630, 630), "DPI or monitor origin");
        foreach (var dpi in new uint[] { 0, 96, 120, 144, 192, 240 })
        foreach (var (width, height) in new[] { (1366, 728), (1024, 720), (385, 340), (3840, 2160) })
        {
            var bounds = WindowPlacement.Fit(-560, 48, width, height, dpi);
            Check(bounds.X >= -560 && bounds.Y >= 48 && bounds.X + bounds.Width <= width - 560 &&
                bounds.Y + bounds.Height <= height + 48 && bounds.Width >= bounds.MinWidth && bounds.Height >= bounds.MinHeight,
                "call controls or title bar may be outside the work area");
        }
        Console.WriteLine("PASS window bounds, taskbar offsets, small work areas and mixed display scaling");

        var rooms = JsonNode.Parse("""
            [
              {"room":"west","name":"Blue","capacity":10,"waiting":0,"members":[]},
              {"room":"friends","name":"Friends","description":"书房","default":true,"capacity":10,"waiting":8,
               "members":[{"name":"Stone"},{"name":"Wren"}]},
              {"room":"dock","name":"Pier","password":true,"capacity":10,"waiting":10,"hasPlace":true,"members":[]}
            ]
            """)!.AsArray();
        RoomResult[] FindRooms(string query = "", RoomFilter filter = RoomFilter.All) =>
            RoomResult.Search(rooms, query, filter, CultureInfo.InvariantCulture);
        Check(FindRooms(" wrEN ").Single().Members.SequenceEqual(["Wren"]) &&
              FindRooms("书").Single().Members.Length == 2 && FindRooms("dock").Single().Id == "dock",
              "directory search omitted the matching person or room");
        var filteredRooms = FindRooms(filter: RoomFilter.Available);
        Check(filteredRooms.Select(x => x.Id).SequenceEqual(["west","dock"]) && filteredRooms[1].Capacity.Available == 0 &&
              FindRooms(filter: RoomFilter.WithoutPassword).All(x => x.Id != "dock") &&
              FindRooms(filter: RoomFilter.InUse).Length == 2, "room search must include held places in full rooms");
        Check(RoomResult.Select(FindRooms(), "west", "dock") == "west" &&
              RoomResult.Select(FindRooms(), "gone", "dock") == "dock" &&
              RoomResult.Select(FindRooms(), "", "") == "friends" &&
              RoomResult.Select(FindRooms("no match"), "west", "dock") == "", "selection fallback");
        Console.WriteLine("PASS room search, occupancy, held places, filters and selection fallback");

        const string query = "?v=6&origin=https%3A%2F%2Fchirp.invalid&v=6";
        foreach (var purpose in new[] { "connect", "pair" })
        {
            var url = "chirp://" + purpose;
            Check(DesktopText.ActivationLink(url + query) == url + query &&
                DesktopText.ActivationLink(url + "/" + query) == url + query, "changed activation query");
        }
        foreach (var invalid in new[] { "", "https://connect?v=6", "chirp://pair", "chirp://pair?",
            "chirp://connect/x?v=6", "chirp://connect//?v=6", "chirp://connect?x=#fragment",
            "chirp://pair@verify?v=6", "chirp://verify" + query, "chirp://verify/" + query,
            "chirp://pair?\nx", "chirp://unknown?v=6", "chirp://pair?" + new string('x', 4096) })
            Check(DesktopText.ActivationLink(invalid) == null, "accepted unexpected activation");
        Console.WriteLine("PASS external URI purposes, raw queries and invalid paths");

        var newLogin = new JsonObject { ["pending"] = true, ["kind"] = "register", ["selected"] = false, ["restore"] = false };
        Check(LaunchLogin.DefaultFor(newLogin), "new registration defaults to automatic sign-in");
        var previousLogin = new JsonObject { ["selected"] = true, ["restore"] = false };
        Check(!LaunchLogin.DefaultFor(previousLogin), "preserve the saved automatic sign-in opt-out");
        previousLogin["restore"] = true;
        Check(LaunchLogin.DefaultFor(previousLogin), "preserve the saved automatic sign-in preference");
        var launch = new LaunchLogin();
        Check(!launch.Take(25, false) && launch.Take(4300, true) && !launch.Take(4301, true), "launch only once");
        launch = new LaunchLogin();
        Check(!launch.Take(25, false) && !launch.Take(10025, true), "stale launch while away from window");
        launch = new LaunchLogin();
        launch.Disarm();
        Check(!launch.Take(1, true), "explicit user interaction cancels launch");
        foreach (var status in new[] { "offset", "unavailable" })
        {
            launch = new LaunchLogin();
            launch.Clock(status);
            launch.Clock("ready");
            Check(!launch.Take(1, true), "a later clock refresh re-armed login");
        }
        Console.WriteLine("PASS bounded automatic login, manual intervention and late clock recovery");

        var metrics = JsonNode.Parse("""{"jitterMs":2.2364016444039647,"roundTripMs":0.5028,"zero":0}""")!;
        foreach (var language in new[] { "zh-CN", "en-US" })
        {
            var culture = CultureInfo.GetCultureInfo(language);
            Check(DesktopText.Milliseconds(metrics["jitterMs"], culture) == "2.24 ms", "round jitter to two decimals");
            Check(DesktopText.Milliseconds(metrics["roundTripMs"], culture) == "0.50 ms", "keep trailing zero in round-trip time");
            Check(DesktopText.Milliseconds(metrics["zero"], culture) == "0.00 ms", "show a measured zero");
            Check(DesktopText.Milliseconds(metrics["missing"], culture) == "—", "keep missing measurements distinct from zero");
        }
        Console.WriteLine("PASS connection diagnostics millisecond precision");

        var audioCall = JsonNode.Parse("""{"ready":true,"group":"A","deadline":7000,"listening":true}""")!;
        var listener = JsonNode.Parse("""
            {"formal":true,"confirmed":true,"trust":"seen","diagnostic":{"group":"A","track":"microphone","published":true,"sampledAt":200,"delayed":true}}
            """)!;
        var diagnostic = CallReception.Current(audioCall, listener, 3199, true);
        Check(CallReception.Delayed(diagnostic, 100) && !CallReception.Delayed(diagnostic, 0) &&
              CallReception.Current(audioCall, listener, 3200, true) == null &&
              CallReception.Current(audioCall, listener, 100, true) == null &&
              CallReception.Current(audioCall, listener, 300, false) == null, "expired or silenced track");
        audioCall["group"] = "B";
        Check(CallReception.Current(audioCall, listener, 300, true) == null, "stale diagnostic survived switch");
        audioCall["group"] = "A";
        listener["confirmed"] = false;
        Check(CallReception.Current(audioCall, listener, 300, true) == null, "unconfirmed room identity exposed a diagnostic");
        var readiness = new AudioReadiness();
        readiness.Observe(100, true, false, false);
        readiness.Observe(8099, true, false, false);
        Check(!readiness.Started && !readiness.Delayed, "premature audio timeout");
        readiness.Observe(8100, true, false, false);
        Check(readiness.Delayed && !readiness.Started, "no delayed audio notice");
        readiness.Observe(8200, true, true, false);
        readiness.Observe(8300, false, false, false);
        Check(readiness.Started && !readiness.Delayed && !readiness.Recovering, "short permit gap displayed as disconnect");
        readiness.Observe(9300, false, false, false);
        Check(readiness.Recovering, "lost permit not announced");
        readiness.Observe(9400, false, false, true);
        Check(!readiness.Recovering, "interruption obscured by recovery");
        Console.WriteLine("PASS sample expiry, delayed audio, interruptions and permit gaps");

        var rotationState = JsonNode.Parse("""
            {"ready":true,"deadline":3100,"sampledAt":100,"rotationUntil":3100,"rotationTarget":1601,
            "rotationReports":true,"rotation":{"Number":1,"Interval":60000,"TargetCount":4,"Ready":4,"Accepted":2}}
            """)!;
        Check(RotationPresentation.Read(rotationState, 600, false) is { Seconds: 2, ConfirmedCounts: true } &&
              RotationPresentation.Read(rotationState, 601, false) is { Seconds: 1 } &&
              RotationPresentation.Read(rotationState, 1601, false) is { Seconds: 0, Previous: false, CountdownFraction: null },
            "rotation estimate rounded too early");
        Check(RotationPresentation.Read(rotationState, 601, false)?.CountdownFraction == 1000d / 60000 &&
              RotationPresentation.Read(rotationState, 851, false) is { Seconds: 1, CountdownFraction: 0.0125 },
            "ring progress should advance between whole seconds");
        var nextRotation = rotationState.DeepClone();
        nextRotation["rotation"]!["Interval"] = 30000L;
        nextRotation["rotationTarget"] = 15600L;
        Check(RotationPresentation.Read(nextRotation, 600, false) is { Seconds: 15, CountdownFraction: 0.5 },
            "new rotation did not use its own schedule");
        rotationState["rotationUpdating"] = true;
        Check(RotationPresentation.Read(rotationState, 800, false) is { Seconds: 1, Reports: true, ConfirmedCounts: false },
              "ordered stream race displayed stale progress");
        rotationState["rotationPrevious"] = true;
        rotationState["switchingKeys"] = true;
        rotationState["ready"] = false;
        Check(RotationPresentation.Read(rotationState, 800, false) is { Seconds: 0, Previous: true, ConfirmedCounts: false, CountdownFraction: null } &&
              !rotationState.Bool("ready"), "historical switch granted permission");
        Check(RotationPresentation.Read(rotationState, 800, true) == null &&
              RotationPresentation.Read(rotationState, 3100, false) == null &&
              RotationPresentation.Read(rotationState, 99, false) == null, "historical schedule survived expiration or interruption");
        Console.WriteLine("PASS rotation countdown, overlapping reports, previous permit and interrupted media");

        var text = string.Concat(Enumerable.Repeat("😀", 1024));
        Check(DesktopText.CanSend(text) && !DesktopText.FitsDraft(text + "a"), "4096 UTF-8 byte boundary");
        Check(DesktopText.WireText(" a\r\n b\rc ") == " a\n b\nc " && DesktopText.CanSend("\t test \n"), "whitespace and multiline text");
        Check(!DesktopText.CanSend(" \t\n") && !DesktopText.CanSend("a\u0001b") && !DesktopText.CanSend("a\u0085b"), "invalid chat text");
        Console.WriteLine("PASS UTF-8 editing and normalized multiline messages");

        var routes = new AudioRoute("fixed-input", "fixed-output", 2);
        Check(routes.WithAvailableEndpoints((capture, id) => capture ? "" : id) == new AudioRoute("", "fixed-output", 2), "fixed device disappeared");
        var original = new AudioRoute("", "", 0);
        var installed = original;
        try
        {
            routes.ApplyOrRestore(() => { installed = routes; throw new IOException("fixture"); }, () => installed = original, _ => throw new Exception("unexpected"));
        }
        catch (IOException e) when (e.Message == "fixture") { }
        Check(installed == original, "failed preset rolls back");
        Check(CaptureTransition.CanKeep("one", "two", "one", 100, 200, 99) &&
              CaptureTransition.CanKeep("two", "two", "one", 200, 300, 199) &&
              !CaptureTransition.CanKeep("other", "two", "one", 200, 300, 199) &&
              !CaptureTransition.CanKeep("one", "two", "one", 100, 200, 100) &&
              !CaptureTransition.CanKeep("one", "two", "one", 200, 100, 100) &&
              !CaptureTransition.CanKeep("", "two", "", 200, 200, 100),
              "recorder continuity without adjacent live grants");
        Console.WriteLine("PASS route fallback and preset rollback");

        var roster = new RoomPresence();
        Check(roster.Confirm(["other"], "me").Count == 0 && roster.Confirm(["me", "a"], "me").SequenceEqual([true]), "secure baseline");
        Check(roster.Confirm(["me", "b"], "me").SequenceEqual([false, true]), "simultaneous departure and arrival");
        roster.Resynchronize();
        Check(roster.Confirm(["me", "c"], "me").Count == 0 && roster.Confirm(["me", "c", "d"], "me").SequenceEqual([true]), "silent reconnection");
        var nickname = string.Concat(Enumerable.Repeat("😀", 80));
        Check(DesktopText.ValidName(nickname) && !DesktopText.ValidName(nickname + "A") && !DesktopText.ValidName("name\t"), "nickname scalar limit");
        Check(DesktopText.ValidRoomName(nickname) && !DesktopText.ValidRoomName(nickname + "A") &&
            !DesktopText.ValidRoomName("  ") && !DesktopText.ValidRoomName("two\nlines"), "room name scalar limit");
        var profile = new ProfileDraft("昵称") { Name = nickname };
        Check(profile.Valid, "profile accepts 80 Unicode scalars");
        profile.Name += "A";
        Check(!profile.Valid && profile.Name == nickname + "A", "profile rejects long names without truncating them");

        var draft = new ProfileDraft("水") { Name = "  云  " };
        draft.Stage([9, 7]);
        var writes = 0;
        Task<string> Rename(string value)
        {
            Check(value == "云", "unnormalized profile");
            writes++;
            return Task.FromResult("云 2");
        }
        try { await draft.Save(Rename, _ => throw new IOException("fixture"), () => { }); }
        catch (IOException e) when (e.Message == "fixture") { }
        Check(draft.NameCommitted && draft.Name == "云 2" && draft.Changed && writes == 1, "partial profile commit");
        await draft.Save(Rename, picture =>
        {
            Check(picture is [9, 7], "lost avatar after failed write");
            return Task.CompletedTask;
        }, () => { });
        Check(writes == 1 && !draft.Changed && draft.Picture == null, "duplicate nickname write after retry");
        draft.Stage(null);
        draft.Synchronize("其他设备改名");
        Check(draft.Name == draft.Saved && draft.Changed && draft.Picture == null, "delete intent lost on refresh");
        draft.Stage(null, false);
        Check(!draft.Changed, "undo did not clear changes");
        draft.Name = "云";
        draft.Stage([1]);
        int sessionChecks = 0;
        try
        {
            await draft.Save(Rename, _ => throw new InvalidOperationException("profile crossed session"), () =>
            {
                if (++sessionChecks > 1) throw new OperationCanceledException();
            });
            throw new InvalidOperationException("missed cancellation");
        }
        catch (OperationCanceledException) { }
        Check(draft.NameCommitted && draft.ChangedPicture, "lost name response at lock");
        Console.WriteLine("PASS profile partial commit, assigned name, retry, undo and lock between writes");
        const long month = 30L * 86400;
        Check(DesktopText.CertificateDue(true, month + 5, 5) && !DesktopText.CertificateDue(true, month + 6, 5) &&
            !DesktopText.CertificateDue(true, 5, 5) && !DesktopText.CertificateDue(false, 6, 5), "admin certificate notice boundaries");

        Check(!DesktopText.English(1, ["en-US"]) && DesktopText.English(0, ["zh-Hant-TW", "en-US"]) &&
            !DesktopText.English(0, ["fr-FR", "zh-SG"]) && DesktopText.English(0, ["de-DE"]), "locale preference order");
        Console.WriteLine("PASS explicit language, simplified Chinese and ordered system fallback");

        var gate = new VoiceGate();
        var quiet = new short[960];
        var voiced = Enumerable.Repeat((short)4000, 960).ToArray();
        Check(gate.Process(voiced, false, -45) == 18, "open microphone should report the PCM RMS level");
        Check(!gate.Open && voiced[0] == 4000, "disabled gate modified a frame");
        Check(gate.Process(quiet, true, -45) == 127, "digital silence should report RFC 6464 level 127");
        Check(!gate.Open && gate.Level == -96, "silence opened the gate after enabling");
        var belowThreshold = Enumerable.Repeat((short)100, 960).ToArray();
        Check(gate.Process(belowThreshold, true, -45) == 127 && gate.Level > -96, "a closed gate must report silence even when the meter sees input");
        Check(gate.Process(voiced, true, -45) == 19, "voice activity should use the samples after the gain ramp");
        Check(gate.Open && voiced[0] < 40 && voiced[240] == 4000, "5 ms attack");
        for (var i = 0; i < 12; i++) gate.Process(quiet, true, -45);
        Check(gate.Open, "closed before 250 milliseconds of audio");
        gate.Process(quiet, true, -45);
        Check(!gate.Open, "did not close after 250 milliseconds of quiet PCM");
        Console.WriteLine("PASS sample-clock microphone activation and disabled-gate transition");

        var sample = new MicrophoneClip();
        var input = Enumerable.Range(0, 144017).Select(i => (short)(i % 25000)).ToArray();
        sample.Append(input);
        Check(sample.Finish(true).SequenceEqual(input.Skip(17)), "local clip order or duration");
        sample.Append(input);
        Check(sample.Count == 0 && sample.Finish(true).Length == 0, "late PCM after cleanup");
        var discarded = new MicrophoneClip(); discarded.Append(input);
        Check(discarded.Finish(false).Length == 0 && discarded.Finish(true).Length == 0, "stop retained local audio");
        Console.WriteLine("PASS isolated three-second clip, discard and late callbacks");

        Check(!DesktopText.ValidName("\u2800") && !DesktopText.ValidName("\u202eabc") &&
              !DesktopText.ValidName("\u0301\ufe0f") && DesktopText.ValidName("⚓\ufe0f"), "nickname visibility");
        Check(!DesktopText.ValidLabel("\u034f\u3164") && !DesktopText.ValidLabel("\ufe0f") &&
              !DesktopText.ValidLabel("\U000e0100") && DesktopText.ValidLabel("朋友\ufe0f"), "invisible labels");
        Check(DesktopText.ValidLabel("名字 😊") && !DesktopText.ValidLabel("秘密\u202E") &&
              !DesktopText.ValidLabel("\u200D") && !DesktopText.ValidLabel(" white ") &&
              DesktopText.ValidLabel(new string('中', 80)) && DesktopText.ValidLabel(string.Concat(Enumerable.Repeat("😊", 80))) &&
              !DesktopText.ValidLabel(new string('中', 81)), "private label accepts a full server nickname");
        var animated = File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "Fixtures", "pairing-animated.png"));
        Check(!PngFrames.Single(animated) && !PngFrames.Single(animated.AsSpan(0, 23)), "animated or truncated PNG accepted");
        foreach (var english in new[] { false, true })
        {
            string unexpected = SharedCopy.Error("UNEXPECTED", english);
            Check(SharedCopy.Error(@"C:\Private\key", english) == unexpected &&
                  SharedCopy.Error("real user name", english) == unexpected, "copy exposed raw exception details");
            Check(SharedCopy.Error("UNKNOWN_TEST", english).EndsWith("(UNKNOWN_TEST)", StringComparison.Ordinal), "lost unknown code");
            Check(!SharedCopy.Error("LOGIN_INCOMPLETE", english).Contains("LOGIN_INCOMPLETE"), "known error was not localized");
        }
        Check(SharedCopy.Error("UNEXPECTED", true) != SharedCopy.Error("UNEXPECTED", false), "locale not switched");
        Console.WriteLine("PASS local labels, animated images and error privacy");
        var order = new SessionOrder();
        JsonNode Change(long sequence) => new JsonObject { ["sequence"] = sequence };
        Check(order.Advance(Change(1)) && order.Advance(Change(3)) && !order.Advance(Change(2)) &&
            !order.Advance(Change(3)) && !order.Advance(new JsonObject()), "old state replaced new session");
        var fresh = Change(7);
        Check(SessionOrder.Latest(Change(2), fresh) == fresh && SessionOrder.Latest(fresh, Change(2)) == fresh &&
            SessionOrder.Latest(null, Change(1)) != null, "partial directory update rolled back");
        Console.WriteLine("PASS ordered session, lobby and trust updates");
        Timeline();
        Playback();
        await Pipe();
    }

    internal sealed class HeldStream : MemoryStream
    {
        internal readonly TaskCompletionSource Ready = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal readonly TaskCompletionSource Flushed = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public override async ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken token = default)
        {
            await Ready.Task.WaitAsync(token);
            await base.WriteAsync(buffer, token);
        }
        public override async Task FlushAsync(CancellationToken token)
        {
            await base.FlushAsync(token);
            Flushed.TrySetResult();
        }
    }

    private sealed class Fragmented(byte[] bytes) : MemoryStream(bytes)
    {
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken token = default) =>
            base.ReadAsync(buffer[..Math.Min(3, buffer.Length)], token);
    }

    private static async Task Pipe()
    {
        var delivered = new List<JsonObject>();
        using (var stream = new Fragmented("{\"id\":9,\"data\":\"海鸟\"}\n{\"id\":12}\n"u8.ToArray()))
            await foreach (var value in ControlFrames.Read(stream, 26)) delivered.Add(value);
        Check(delivered.Count == 2 && delivered[0].Str("data") == "海鸟" && delivered[1].Num("id") == 12, "split UTF-8 control frame");
        using (var stream = new MemoryStream("{\"id\":1}\n{\"id\":2}\n"u8.ToArray()))
            await foreach (var value in ControlFrames.Read(stream, 8)) delivered.Add(value);
        Check(delivered.Count == 4 && delivered[2].Num("id") == 1 && delivered[3].Num("id") == 2, "exact-size frames");
        foreach (var bad in new[] { "{\"id\":0}", "123456789", "\n", "[]\n" })
        {
            using var stream = new MemoryStream(System.Text.Encoding.UTF8.GetBytes(bad));
            try
            {
                await foreach (var value in ControlFrames.Read(stream, 8)) throw new Exception("invalid reply delivered");
                throw new Exception("invalid reply accepted");
            }
            catch (Exception e) when (e is InvalidDataException or EndOfStreamException) { }
        }
        var text = new string('c', 20000);
        using (var stream = new MemoryStream(System.Text.Encoding.UTF8.GetBytes("{\"data\":\"" + text + "\"}\n{\"id\":2}\n")))
            await foreach (var value in ControlFrames.Read(stream)) delivered.Add(value);
        Check(delivered[4].Str("data") == text && delivered[5].Num("id") == 2, "buffer growth and frame boundary");
        var dispatcher = new Queue<Action>();
        using var output = new MemoryStream();
        var pipe = new ControlPipe(output, a => { dispatcher.Enqueue(a); return true; });
        var first = pipe.Send("state");
        var second = pipe.Send("inspect", new { link = "test\nvalue" });
        pipe.Reply(JsonNode.Parse("""{"id":2,"error":"BUSY","temporary":true}""")!);
        pipe.Reply(JsonNode.Parse("""{"id":1,"data":{"sequence":1}}""")!);
        pipe.Reply(JsonNode.Parse("""{"id":1,"data":{"sequence":0}}""")!);
        Check(!first.IsCompleted && !second.IsCompleted && dispatcher.Count == 2, "bypassed dispatcher or repeated reply");
        dispatcher.Dequeue()();
        try { await second; throw new Exception("error became success"); }
        catch (ProtocolException e) when (e.Transient && e.Message == "BUSY") { }
        Check(!first.IsCompleted, "unrelated reply completed during error handling");
        dispatcher.Dequeue()();
        Check((await first).Num("sequence") == 1, "late reply replaced successful command");
        try { await pipe.Send("inspect", new { link = new string('a', 1 << 20) }); throw new Exception("oversized command"); }
        catch (IOException e) when (e.Message == "FILE_TOO_LARGE") { }
        var waiting = pipe.Send("state");
        pipe.Stop("PROTOCOL_STOPPED");
        try { await waiting; throw new Exception("unresolved shutdown"); }
        catch (IOException e) when (e.Message == "PROTOCOL_STOPPED") { }
        var rows = System.Text.Encoding.UTF8.GetString(output.ToArray()).Split('\n', StringSplitOptions.RemoveEmptyEntries);
        Check(rows.Length == 3 && (JsonNode.Parse(rows[1])?["args"]).Str("link") == "test\nvalue", "broken newline framing");
        using var slow = new HeldStream();
        var voice = new ControlPipe(slow, _ => false);
        byte[] opus = [0xf8, 0xff, 0xfe];
        voice.Voice("first", opus, 127);
        Array.Clear(opus);
        voice.Voice("second", opus, 127);
        slow.Ready.SetResult();
        await slow.Flushed.Task.WaitAsync(TimeSpan.FromSeconds(2));
        await voice.CloseInput();
        var row = JsonNode.Parse(slow.ToArray());
        Check(row.Str("op") == "voice" && (row?["args"]).Str("group") == "first" &&
            (row?["args"]).Data("packet").AsSpan().SequenceEqual(new byte[] { 0xf8, 0xff, 0xfe }),
            "voice capture was queued or cleared before serialization");
        Console.WriteLine("PASS ordered IPC delivery, bounded framing, cancellation and dropped busy voice frames");
    }

    private static void Playback()
    {
        long now = 10;
        var mix = new AudioMix(() => now);
        mix.Install("", 1000, "", new Dictionary<string, long>(), ["member", "peer"]);
        var output = new byte[2];
        short Read()
        {
            Check(mix.Read(output) == 2, "invalid output length");
            return BitConverter.ToInt16(output);
        }
        mix.Add("member", [0, 0], 100);
        Check(!mix.Speaking("member") && Read() == 0 && Read() == 0, "authenticated silence shown as speech");
        mix.Volume("member", 175);
        mix.Volume("member", 0);
        mix.Add("member", [500], 100);
        Check(Read() == 0 && mix.Speaking("member") && mix.RestoreVolume("member") == 175, "per-member mute lost level");
        mix.Volume("member", mix.RestoreVolume("member"));
        mix.Add("member", [500, 300], 120);
        Check(Read() == 875, "member gain");
        now = 120;
        Check(Read() == 0 && !mix.Speaking("member"), "stale audio heard or shown");
        mix.Add("member", [300], 3000);
        Check(mix.Speaking("member") && Read() == 525, "fresh activity after silence");
        now += 750;
        Check(!mix.Speaking("member"), "stuck activity ring");
        short[] sensitive = [500, 500];
        mix.Add("member", sensitive, now + 200);
        mix.Listen = false;
        mix.Add("local-test", [42], now + 800);
        Check(sensitive.All(s => s == 0) && !mix.Speaking("member") && Read() == 42, "deafening left queued speech");
        mix.Listen = true;
        Check(Read() == 0, "turning listening on replayed old speech");
        short[] departing = [300];
        mix.Add("departing", departing, now + 100);
        mix.Volume("departing", 85);
        mix.RetainPeers(["member"]);
        Check(departing[0] == 0 && Read() == 0 && mix.RestoreVolume("departing") == 100 &&
              !mix.Speaking("departing") && mix.GetVolume("member") == 175, "volume or buffered audio crossed departure");
        mix.Add("member", [500], now + 700);
        mix.Install("", now, "", new Dictionary<string, long>(), ["member", "peer"]);
        Check(!mix.Speaking("member") && Read() == 0, "withdrawn permit audible");
        mix.ResetVolumes();
        Check(mix.GetVolume("member") == 100 && mix.RestoreVolume("member") == 100, "new room retained peer setting");
        Console.WriteLine("PASS sample-based activity, member mute and restore, deafen and lease expiry");

        mix.Install("", now + 1000, "", new Dictionary<string, long>(), ["member", "peer"]);
        mix.Master = 150;
        mix.Add("member", [400], now + 500);
        mix.AddCue([200], now + 500);
        Check(Read() == 800, "boost speech without boosting room alerts above 100%");
        mix.Add("local-test", [400, 400, 400], now + 500);
        Check(Read() == 600, "microphone preview should follow playback boost");
        mix.Master = 0;
        Check(Read() == 0, "zero playback volume must silence the preview");
        mix.Master = 100;
        Check(Read() == 400, "reset playback volume must restore the unscaled preview");
        Console.WriteLine("PASS playback volume, microphone preview and room alert limit");
    }

    private static void Timeline()
    {
        var chat = new ChatTimeline();
        var room = JsonNode.Parse("""
          {"entry":"here","formal":true,"group":"next","audience":"same","ready":false,
           "rotationPrevious":true,"rotationUntil":4000,"switchingKeys":true,"deadline":0}
          """)!;
        Check(ChatAccess.Read(room, 2900, false) is { CanEdit: true, CanSend: false, Switching: true, Audience: "same" } &&
              ChatAccess.Read(room, 4000, false) is { CanEdit: true, CanSend: false, Switching: false, Audience: "" } &&
              ChatAccess.Read(room, 2900, true) is { CanEdit: true, CanSend: false, Switching: false } &&
              !ChatAccess.Read(null, 2900, false).CanEdit, "editor or recipients lost during a key switch");
        room["ready"] = true;
        room["deadline"] = 5000L;
        Check(ChatAccess.Read(room, 3000, false) is { CanEdit: true, CanSend: false, Audience: "same" },
            "unconnected media permitted publication or hid the signed roster");
        room["mediaReady"] = true;
        room["peers"] = JsonNode.Parse("""[{"id":"here","formal":true,"self":true}]""");
        room["waiting"] = JsonNode.Parse("""[{"id":"joining","formal":false}]""");
        Check(ChatAccess.Read(room, 3000, false) is { CanEdit: true, CanSend: true, HasRecipients: false, Switching: false, Round: "next" } &&
              !ChatAccess.Read(room, 5000, false).CanSend, "stale send authorization");
        var joining = room.List("waiting")[0]!;
        room.List("waiting").Clear();
        joining["formal"] = true;
        joining["trust"] = "seen";
        joining["confirmed"] = true;
        joining["account"] = "alice";
        joining["device"] = "pc";
        joining["fingerprint"] = "abc";
        var unverified = ChatTimeline.SnapshotIdentity(joining);
        joining["trust"] = "verified";
        joining["label"] = "Later label";
        Check(unverified.Str("trust") == "seen" && unverified.Str("label") == "", "first contact inherited a later label");
        room.List("peers").Add(joining);
        var message = new JsonObject { ["entry"] = "here", ["sender"] = "joining", ["author"] = unverified };
        Check(ChatAccess.CurrentAuthor(room, message) == joining, "message controls should follow the same active device");
        foreach (var key in new[] { "id", "account", "device", "fingerprint" })
        {
            var saved = joining.Str(key);
            joining[key] = "changed";
            Check(ChatAccess.CurrentAuthor(room, message) == null, $"message controls followed a replacement {key}");
            joining[key] = saved;
        }
        joining["confirmed"] = false;
        Check(ChatAccess.CurrentAuthor(room, message) == null, "unconfirmed device got live controls");
        joining["confirmed"] = true;
        Check(ChatAccess.Read(room, 3000, false).HasRecipients && ChatAccess.Recipients(room).Single() == joining,
            "newly admitted member missing from attachment and message recipients");
        room.List("peers").RemoveAt(1);
        Check(ChatAccess.CurrentAuthor(room, message) == null && unverified.Str("fingerprint") == "abc",
            "sender departure must remove live controls but keep the original fingerprint");
        Check(!ChatAccess.Read(room, 3000, false).HasRecipients, "last peer left the attachment picker available");
        var member = JsonNode.Parse("""{"id":"peer","trust":"verified","label":"Alice","fingerprint":"abc","diagnostic":{"packets":9}}""")!;
        var identity = ChatTimeline.SnapshotIdentity(member);
        member["label"] = "Alicia";
        Check(identity.Str("label") == "Alice" && identity.Str("entry") == "peer" && identity["diagnostic"] == null,
              "send-time identity changed or retained unrelated diagnostics");
        JsonObject Row(string text, string entry = "entry", string hash = "one") =>
            new() { ["entry"] = entry, ["hash"] = hash, ["text"] = text };
        var cluster = new ChatTimeline();
        ChatTimeline.Message Incoming(long time, string fingerprint = "abc") => cluster.Receive(new JsonObject
        {
            ["entry"] = "here", ["sender"] = "peer", ["sentAt"] = time,
            ["author"] = new JsonObject { ["fingerprint"] = fingerprint }
        })!;
        Check(!cluster.IsContinuation(Incoming(1000)) && cluster.IsContinuation(Incoming(120999)) &&
              !cluster.IsContinuation(Incoming(240999)) && !cluster.IsContinuation(Incoming(241000, "def")),
            "message grouping crossed a time or identity boundary");
        Check(chat.Edit("  first\r\n", "one") && chat.Edit("  first  ", "two") &&
            chat.DraftAudience == "one", "a roster update changed the draft audience");
        Check(!chat.Edit(new string('x', 4097), "two") && !chat.CanSend && chat.Draft == "  first  ",
            "oversize paste lost the draft or permitted accidental send");
        Check(chat.Edit(chat.Draft, "two") && chat.CanSend && chat.Begin(Row("stale")) is null,
            "send started with a stale draft");
        var attempt = chat.Begin(Row(chat.Draft))!;
        Check(attempt.Own && chat.Draft == "" && chat.DraftAudience == "" &&
            chat.Edit("second", "two") && chat.Begin(Row("second")) is null &&
            chat.Finish(attempt, false) && chat.Draft == "second", "single send preserves new typing");
        Check(!chat.Restore(attempt, "entry"), "failed send overwrote draft");
        chat.Edit("", "");
        Check(!chat.Restore(attempt, "other") && chat.Restore(attempt, "entry") && chat.Draft == "  first  " &&
            chat.DraftAudience == "one", "admission-bound restoration lost the original audience");
        var second = chat.Begin(Row(chat.Draft, hash: "two"))!;
        Check(!chat.Finish(attempt, true) && chat.Finish(second, true), "late completion settled wrong attempt");
        var sent = Row("second");
        sent["self"] = true;
        Check(chat.Receive(sent) is null && chat.Items.Count == 2, "outbound echo duplicated a bubble");
        var older = chat.Receive(Row("older"))!;
        var newer = chat.Receive(Row("newer"))!;
        chat.MarkRead(older);
        Check(chat.Unread == 2, "history view cleared unread messages");
        chat.MarkRead(newer);
        Check(chat.Unread == 0, "last visible message did not clear unread messages");
        JsonObject FileState(long revision, long epoch = 1, string entry = "here") => new()
        {
            ["id"] = "attachment", ["revision"] = revision, ["epoch"] = epoch, ["entry"] = entry,
            ["running"] = revision < 3, ["owner"] = true
        };
        var file = new JsonObject { ["entry"] = "here", ["self"] = true, ["file"] = FileState(1) };
        var ownFile = chat.Receive(file)!;
        Check(chat.SendingFile && chat.UpdateFile(FileState(5, 3)) == null &&
              chat.UpdateFile(FileState(6, entry: "there")) == null, "attachment crossed cache or room");
        Check(ownFile.Own && chat.Receive(file) is null && chat.UpdateFile(FileState(3)) == ownFile &&
            chat.UpdateFile(FileState(2)) is null && ownFile.File.Num("revision") == 3 && !chat.SendingFile, "attachment order or duplication");
        chat.ClearAttachments();
        Check(ownFile.Cleared && chat.UpdateFile(FileState(4)) is null, "late update restored a cleared file");
        var nextUpload = chat.Receive(file)!;
        for (var i = 0; i < ChatTimeline.Capacity + 1; i++) chat.Receive(Row(i.ToString(CultureInfo.InvariantCulture)));
        Check(chat.Trimmed && chat.Items.Count == ChatTimeline.Capacity && chat.Unread == ChatTimeline.Capacity, "bounded history");
        Check(chat.ActiveUpload == nextUpload && chat.UpdateFile(FileState(3)) == nextUpload && !chat.SendingFile &&
              chat.UpdateFile(FileState(4)) == null, "transcript trimming lost the active upload or retained its completed row");
        chat.MarkRead(chat.Items[^1]);
        chat.Receive(Row("last"));
        Check(chat.Unread == 1, "eviction changed read state");
        chat.Edit("pending", "final");
        var pending = chat.Begin(Row("pending"))!;
        chat.Clear();
        Check(!chat.Trimmed && !chat.Finish(pending, false) && !chat.Restore(attempt, "entry") && chat.Items.Count == 0 &&
            chat.Pending is null && chat.Unread == 0 && chat.Draft.Length == 0, "ended admission restored chat state");
        Console.WriteLine("PASS audience-bound drafts, delayed sends, attachment order, read visibility and admission reset");
    }

    private static void CheckApplicationReceipts()
    {
        var results = new ApplicationReceipts();
        var row = new JsonObject { ["request"] = "r1", ["account"] = "a", ["fingerprint"] = "device" };
        var receipt = row.DeepClone();
        receipt["state"] = "pending";
        results.Remember("site", receipt);
        Check(results.Status("site", row) == "pending" && results.Status("other", row) == "", "site-scoped status");
        receipt["state"] = "approved";
        results.Remember("site", receipt);
        Check(results.Status("site", row.DeepClone()) == "approved", "approval survives a new account list");
        foreach (var key in new[] { "request", "account", "fingerprint" })
        {
            var other = row.DeepClone();
            other[key] = "different";
            Check(results.Status("site", other) == "", "approval leaked across " + key);
        }
        var rejected = row.DeepClone();
        rejected["request"] = "r2";
        rejected["state"] = "rejected";
        results.Remember("site", rejected);
        Check(results.Status("site", rejected) == "rejected", "declined application");
        results.Forget("site", rejected);
        Check(results.Status("site", rejected) == "" && results.Status("site", row) == "approved", "discard only the selected receipt");
        results.Clear();
        Check(results.Status("site", row) == "", "erase receipt history");
        Console.WriteLine("PASS application decisions by site, account, request and device");
    }

    private static async Task CheckRegistrationBackup()
    {
        var folder = Directory.CreateTempSubdirectory("Chirp-Backup-");
        try
        {
            var generated = new DateTime(2026, 12, 15, 7, 8, 9, DateTimeKind.Local);
            var files = new RegistrationBackup(folder.FullName, "小满 🌊", generated);
            Check(Path.GetFileName(files.KeyPath) == "Windows_小满 🌊_20261215.chirpkey" &&
                Path.GetFileName(files.PasswordPath) == "Windows_小满 🌊_20261215.txt",
                "both backup names must use the platform, nickname and local date without a time");
            var unusual = new RegistrationBackup(folder.FullName, "南/海\\岛:<>?*|\"", generated);
            Check(unusual.KeyPath == Path.Combine(folder.FullName, "Windows_南_海_岛________20261215.chirpkey"),
                "invalid Windows filename characters escaped the backup directory");
            var password = RegistrationBackup.GeneratePassword();
            Check(password.Length == 20 && password.All(b => char.IsAsciiLetterOrDigit((char)b)) &&
                !password.SequenceEqual(RegistrationBackup.GeneratePassword()), "expected 20 random ASCII characters");
            byte[] key = [0, 1, 42, 255];
            bool verified = false;
            Task Verify(byte[] data, byte[] secret)
            {
                Check(data != key && secret != password && data.SequenceEqual(key) && secret.SequenceEqual(password),
                    "verification must use both saved copies");
                verified = true;
                return Task.CompletedTask;
            }

            await File.WriteAllTextAsync(files.PasswordPath, "keep");
            var next = new RegistrationBackup(folder.FullName, "小满 🌊", generated.AddHours(2));
            Check(Path.GetFileName(next.KeyPath) == "Windows_小满 🌊_20261215 (2).chirpkey" &&
                Path.GetFileName(next.PasswordPath) == "Windows_小满 🌊_20261215 (2).txt",
                "an existing password file must reserve the whole pair for that date");
            try { await files.SaveAndVerify(key, password, Verify); }
            catch (IOException e) when (e.Message == "BACKUP_SAVE_FAILED") { }
            Check(!verified && !File.Exists(files.KeyPath) && File.ReadAllText(files.PasswordPath) == "keep",
                "password conflict overwrote a file or left a partial pair");
            File.Delete(files.PasswordPath);

            try { await files.SaveAndVerify(key, password, (_, _) => throw new OperationCanceledException()); }
            catch (OperationCanceledException) { }
            Check(!folder.EnumerateFiles().Any(), "interrupted verification left an unconfirmed backup");

            await files.SaveAndVerify(key, password, Verify);
            Check(verified && Path.ChangeExtension(files.KeyPath, ".txt") == files.PasswordPath &&
                folder.EnumerateFiles("*.chirpkey").Single().FullName == files.KeyPath &&
                File.ReadAllBytes(files.KeyPath).SequenceEqual(key) && File.ReadAllBytes(files.PasswordPath).SequenceEqual(password),
                "saved recovery pair must contain only the original bytes");
            verified = false;
            try { await files.SaveAndVerify([1], RegistrationBackup.GeneratePassword(), Verify); }
            catch (IOException e) when (e.Message == "BACKUP_SAVE_FAILED") { }
            Check(!verified && File.ReadAllBytes(files.KeyPath).SequenceEqual(key) &&
                File.ReadAllBytes(files.PasswordPath).SequenceEqual(password), "existing backup overwritten");
            await next.SaveAndVerify(key, password, Verify);
            var third = new RegistrationBackup(folder.FullName, "小满 🌊", generated.AddHours(3));
            Check(Path.GetFileName(third.KeyPath) == "Windows_小满 🌊_20261215 (3).chirpkey" &&
                Path.ChangeExtension(third.KeyPath, ".txt") == third.PasswordPath,
                "same-day backups must advance both names together");
            Console.WriteLine("PASS automatic registration backup, exact password text, readback, rollback and collision handling");
        }
        finally { folder.Delete(recursive: true); }
    }
}
