using System.Runtime.InteropServices;
using Chirp;

// TestDesktopWarningPipe drives the real snapshot, alert and acknowledgement
// over redirected streams. Only the WASAPI pull is replaced with a 10 ms read.
internal static class WarningPipe
{
    [DllImport("api-ms-win-core-realtime-l1-1-1.dll")] private static extern void QueryInterruptTimePrecise(out ulong time);
    private static long Now() { QueryInterruptTimePrecise(out var time); return (long)(time / 10000); }

    internal static async Task Run(bool english)
    {
        var sounds = new RoomSounds();
        var mixer = new AudioMix(Now);
        var history = new RoomHistory();
        var presence = new RoomPresence();
        using var input = Console.OpenStandardInput();
        using var output = Console.OpenStandardOutput();
        var pipe = new ControlPipe(output, action => { action(); return true; });
        System.Text.Json.Nodes.JsonNode? room = null;
        Task? reply = null;
        await foreach (var frame in ControlFrames.Read(input))
        {
            if (reply != null)
            {
                pipe.Reply(frame);
                await reply;
                return;
            }
            var data = frame["data"];
            if (frame.Str("event") == "room")
            {
                var initial = room == null;
                room = data;
                history.Observe(1, room, RoomSecurity.Read(room, Now()));
                if (presence.Confirm(room, history, Now()).Count() != (initial ? 1 : 0))
                    throw new InvalidDataException("Unexpected join sound");
                if (initial) Console.WriteLine("ready");
            }
            else if (frame.Str("event") == "securityChanged")
            {
                var change = history.TakeChange(room, data);
                if (change is not { Warning: true } || history.TakeChange(room, data) != null)
                    throw new InvalidDataException("Expected one warning");
                var started = mixer.AddAlert(sounds.CopySecurity(true, english), change.Revision, true);
                if (started.IsCompleted) throw new InvalidDataException("Acknowledged enqueue");
                byte[] block = new byte[960];
                mixer.Read(block);
                long first = Now();
                if (!block.Any(b => b != 0) || await started != "started") throw new InvalidDataException("No PCM");
                Console.Error.WriteLine(first);
                reply = pipe.Send("securityAudioAck", change.Ack(await started));
            }
        }
        throw new EndOfStreamException();
    }
}
