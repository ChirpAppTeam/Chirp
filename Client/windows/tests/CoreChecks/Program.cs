using System.Security.Cryptography;
using System.Text.Json.Nodes;
using System.Threading.Channels;
using Chirp;

if (args is ["--warning"] or ["--warning-en"])
{
    await WarningPipe.Run(args[0] == "--warning-en");
    return;
}
if (args is ["--protocol"])
{
    await ExerciseProtocol();
    return;
}
await BehaviorChecks.Run();
CheckTrustVector();

static void CheckTrustVector()
{
    var path = Path.Combine(AppContext.BaseDirectory, "Fixtures", "trust-store.json");
    var vector = JsonNode.Parse(File.ReadAllBytes(path)) ?? throw new InvalidDataException();
    byte[] Bytes(string name) => Convert.FromHexString(vector.Str(name + "_hex"));
    var data = Bytes("sealed").AsSpan();
    var plain = new byte[data.Length - 28];
    using var gcm = new AesGcm(Bytes("sync_key"), 16);
    gcm.Decrypt(data[..12], data[12..^16], data[^16..], plain, Bytes("aad"));
    if (!plain.AsSpan().SequenceEqual(Bytes("plain")) || !data[..12].SequenceEqual(Bytes("nonce")) ||
        !SHA384.HashData(data).AsSpan().SequenceEqual(Bytes("digest")))
        throw new InvalidDataException("Trust store fixture drift");
    Console.WriteLine("PASS independent trust store GCM and SHA-384 vector");
}

// Under TestDesktopPipe these two streams are the live engine's stdout
// and stdin. Do not write test output to the command pipe.
static async Task ExerciseProtocol()
{
    using var input = Console.OpenStandardInput();
    using var output = Console.OpenStandardOutput();
    var pipe = new ControlPipe(output, action => { action(); return true; });
    var notifications = Channel.CreateUnbounded<JsonObject>();
    var reading = Task.Run(async () =>
    {
        try
        {
            await foreach (var frame in ControlFrames.Read(input))
            {
                if (frame["event"] != null) await notifications.Writer.WriteAsync(frame);
                else pipe.Reply(frame);
            }
        }
        finally
        {
            pipe.Stop("PROTOCOL_STOPPED");
            notifications.Writer.TryComplete();
        }
    });
    static void Expect(bool value, string step)
    {
        if (!value) throw new InvalidDataException("Desktop protocol check failed at " + step);
    }
    async Task<JsonNode> Until(string kind, Func<JsonNode, bool> accept)
    {
        using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(12));
        await foreach (var frame in notifications.Reader.ReadAllAsync(stop.Token))
        {
            if (frame.Str("event") == kind && frame["data"] is { } value && accept(value)) return value;
        }
        throw new EndOfStreamException(kind);
    }
    async Task Reject(string op, object args, string code)
    {
        try { await pipe.Send(op, args); }
        catch (ProtocolException e) when (e.Message == code) { return; }
        throw new InvalidDataException("Expected " + code);
    }

    var order = new SessionOrder();
    var start = await pipe.Send("state") ?? throw new InvalidDataException();
    var account = start["lastLogin"] ?? throw new InvalidDataException();
    Expect(order.Advance(start) && start.Bool("restore") && start["me"] == null &&
        start["clock"].Str("status") == "ready", "cold state");
    Expect(PngFrames.Single(account.Data("savedAvatar")), "offline sign-in portrait");
    var signedIn = await pipe.Send("resumeSaved", account.Selector(enabled: true)) ?? throw new InvalidDataException();
    Expect(signedIn["lastLogin"] == null && signedIn.Rows("accounts").All(p => p["savedAvatar"] == null),
        "offline portrait escaped into online state");
    var me = signedIn["me"];
    Expect(order.Advance(signedIn) && me.Bool("admin") && me.Str("id") == account.Str("id") &&
        me.Str("name") == "北海" && me.Str("fingerprint") == account.Str("fingerprint"), "idle login");
    var usage = await pipe.Send("trustUsage");
    Expect(usage.Num("limit") == 262080 &&
        usage.Num("used") > 0 && usage.List("devices").Count == 0, "empty trust store");
    await Reject("previewForget", new { devices = new[] { new { device = me.Str("id"), fingerprint = me.Str("fingerprint") } } }, "INVALID");
    await Reject("forgetSeen", new { token = "expired", confirmed = true }, "TRUST_CHANGED");
    var device = (await pipe.Send("devices")).Rows("items").Single();
    Expect(device.Str("id") == me.Str("id") && device.Str("fingerprint") == me.Str("fingerprint"), "device");
    var name = "小屿 🐳";
    var profile = await pipe.Send("profile", new { action = "name", name });
    Expect(profile.Str("name") == name && profile.Num("revision") > 0, "profile");
    var form = new AdminChange("room/create", Name: "练习室");
    var draft = await pipe.Send("challenge", new { form });
    Expect(draft.Str("action") == form.Action && draft.Str("digest").Length == 96 &&
        draft.Num("deadline") > 0 && draft.Str("id").Length == 64, "challenge");
    var ticket = new { id = draft.Str("id") };
    await pipe.Send("cancelChallenge", ticket);
    await Reject("commit", ticket, "CONFIRMATION_EXPIRED");
    draft = await pipe.Send("challenge", new { form });
    await pipe.Send("commit", new { id = draft.Str("id") });
    var room = (await pipe.Send("admin")).Rows("rooms").Single(r => r.Str("name") == form.Name).Str("room");
    await Until("lobby", state => state.Rows("rooms").Any(r => r.Str("room") == room));
    var attempt = Guid.NewGuid().ToString("N");
    var plan = await pipe.Send("preflight", new { room, name = form.Name, password = "", entry = "", attempt });
    Expect(plan.Str("room") == room && !plan.Bool("switching"), "preflight");
    var entry = (await pipe.Send("enter", new { id = plan.Str("id"), attempt })).Str("entry");
    var call = await Until("room", v => v.Str("entry") == entry && v.Bool("ready"));
    var group = call.Str("group");
    var audience = call.Str("audience");
    Expect(entry.Length == 64 && group.Length == 64 && audience.Length == 96 && call.Bool("muted") &&
        call.Bool("formal") && call.Rows("peers").Single().Bool("self") && call["rotation"].Num("Number") == 1 &&
        call.Num("rotationUntil") > call.Num("sampledAt") && call.Num("deadline") > call.Num("sampledAt"), "admission and lease");
    Expect((await pipe.Send("cache", new { entry })).Num("epoch") > 0, "admission cache");
    const string text = "岛屿 🌊\nhello";
    await Reject("chat", new { entry, group, audience = "", text }, "RECIPIENTS_CHANGED");
    await pipe.Send("chat", new { entry, group, audience, text });
    var chat = await Until("chat", v => v.Str("entry") == entry);
    Expect(chat.Str("text") == text && chat.Bool("self") && chat.Str("group") == group && chat.List("audience").Count == 0, "message");
    await pipe.Send("leave", new { entry });
    await Until("left", v => v.Str("entry") == entry);
    await Reject("chat", new { entry, group, audience, text }, "ROOM_UNAVAILABLE");
    var signOut = await pipe.Send("logout") ?? throw new InvalidDataException();
    Expect(order.Advance(signOut) && !signOut.Bool("restore") && signOut["me"] == null && signOut["site"] == null, "logout");

    var reconnected = await pipe.Send("connect", new { scope = account.Str("scope") });
    Expect(!LaunchLogin.DefaultFor(reconnected.Rows("accounts").Single()), "explicit sign-out keeps automatic sign-in off");
    var documents = Directory.CreateTempSubdirectory("Chirp-Registration-");
    try
    {
        var password = RegistrationBackup.GeneratePassword();
        var registration = await pipe.Send("prepareIdentity", new { action = "register", name = "海风", secret = password })
            ?? throw new InvalidDataException();
        var files = new RegistrationBackup(documents.FullName, registration.Str("name"), DateTime.Today);
        var request = registration.Str("request");
        await files.SaveAndVerify(registration.Data(), password, (data, secret) =>
            pipe.Send("readBack", new { request, secret, data }));
        var receipt = await pipe.Send("submitIdentity", new { request });
        Expect(receipt.Str("kind") == "register" && receipt.Str("state") == "pending" && receipt.Str("account") == registration.Str("account"),
            "register using automatic backup");
        var status = await pipe.Send("requestStatus", registration.Selector());
        Expect(status.Str("kind") == "register" && status.Str("state") == "pending" && status.Str("request") == request,
            "check pending registration");
        var choices = (await pipe.Send("state")).Rows("accounts").ToArray();
        Expect(LaunchLogin.DefaultFor(choices.Single(r => r.Str("request") == request)) &&
            !LaunchLogin.DefaultFor(choices.Single(r => r.Str("id") == account.Str("id"))),
            "new registration defaults on independently of the previous account's choice");
        await Reject("discardPending", registration.Selector(), "ACTIVATION_REQUIRED");
        var discard = registration.Selector(action: "discard-pending-registration");
        var after = await pipe.Send("discardPending", discard);
        Expect(after.Rows("accounts").All(row => row.Str("request") != request) &&
            after.Rows("accounts").Any(row => row.Str("id") == account.Str("id") && !row.Bool("pending")),
            "discard only the confirmed local registration");
        Expect(File.Exists(files.KeyPath) && File.Exists(files.PasswordPath), "discard must not delete exported files");
        await pipe.Send("lock");
        var reopened = await pipe.Send("connect", new { scope = account.Str("scope") });
        Expect(reopened.Rows("accounts").Single().Str("id") == account.Str("id"), "discard persisted across vault reload");
        await Reject("discardPending", discard, "IDENTITY_CHANGED");
    }
    finally { documents.Delete(recursive: true); }
    await pipe.Send("shutdown");
    await reading.WaitAsync(TimeSpan.FromSeconds(5));
}
