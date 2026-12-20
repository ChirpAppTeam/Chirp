using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Chirp;

// No dynamic paths or user-authored wire objects cross the process boundary.
internal sealed record AdminChange(string Action, string Account = "", string Device = "", string Room = "",
    string Entry = "", string Name = "", string Description = "", string Password = "", string Request = "",
    string Fingerprint = "", bool Open = false, long Revision = 0, int Minutes = 0);

internal sealed class ProtocolException(JsonNode reply) : IOException(reply.Str("error"))
{
    public bool Transient { get; } = reply.Bool("temporary");
}

// Frames are UTF-8 JSON objects followed by LF. A server directory can
// expand significantly in its desktop projection. Cap even incomplete
// frames and never keep raw identity or audio bytes in a String.
internal static class ControlFrames
{
    private const int Maximum = 16 << 20;

    internal static async IAsyncEnumerable<JsonObject> Read(Stream input, int limit = Maximum)
    {
        if (limit is <= 0 or > Maximum) throw new ArgumentOutOfRangeException(nameof(limit));
        byte[] buffer = new byte[Math.Min(16384, limit + 1)];
        int used = 0;
        try
        {
            while (true)
            {
                if (used > limit) throw new InvalidDataException("PROTOCOL_STOPPED");
                if (used == buffer.Length)
                {
                    var larger = new byte[Math.Min(buffer.Length * 2, limit + 1)];
                    buffer.CopyTo(larger, 0);
                    Array.Clear(buffer);
                    buffer = larger;
                }
                var count = await input.ReadAsync(buffer.AsMemory(used)).ConfigureAwait(false);
                if (count == 0)
                {
                    if (used != 0) throw new EndOfStreamException();
                    yield break;
                }
                int start = 0, scan = used;
                used += count;
                while (scan < used)
                {
                    var end = Array.IndexOf(buffer, (byte)'\n', scan, used - scan);
                    if (end < 0) break;
                    if (end == start || end - start > limit) throw new InvalidDataException("PROTOCOL_STOPPED");
                    var value = JsonNode.Parse(buffer.AsSpan(start, end - start)) as JsonObject
                        ?? throw new InvalidDataException("PROTOCOL_STOPPED");
                    Array.Clear(buffer, start, end + 1 - start);
                    scan = start = end + 1;
                    yield return value;
                }
                if (start == 0) continue;
                used -= start;
                Buffer.BlockCopy(buffer, start, buffer, 0, used);
                Array.Clear(buffer, used, start);
            }
        }
        finally { Array.Clear(buffer); }
    }
}

// Requests and events are consumed by one reader. Resolve replies on the
// same FIFO dispatcher as control events. Audio never waits for the UI.
internal sealed class ControlPipe(Stream output, Func<Action, bool> dispatch)
{
    private readonly ConcurrentDictionary<long, TaskCompletionSource<JsonNode?>> calls = new();
    private readonly SemaphoreSlim writer = new(1);
    private static readonly byte[] Newline = [(byte)'\n'];
    private long counter;
    private volatile string? closed;

    public Task<JsonNode?> Send(string op, object? args = null)
    {
        if (closed is { } reason) return Task.FromException<JsonNode?>(new IOException(reason));
        var id = Interlocked.Increment(ref counter);
        var pending = new TaskCompletionSource<JsonNode?>();
        calls[id] = pending;
        _ = WriteCommand(id, op, args);
        return pending.Task;
    }

    private async Task WriteCommand(long id, string op, object? args)
    {
        try
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(new { id, op, args });
            await writer.WaitAsync().ConfigureAwait(false);
            try
            {
                if (closed is { } reason) { Array.Clear(bytes); throw new IOException(reason); }
                await Write(bytes).ConfigureAwait(false);
            }
            finally { writer.Release(); }
        }
        catch (Exception ex)
        {
            if (calls.TryRemove(id, out var pending)) pending.TrySetException(ex);
        }
    }

    private async Task Write(byte[] bytes)
    {
        try
        {
            // Keep the complete newline-terminated request below the Go scanner limit.
            if (bytes.Length >= 1 << 20) throw new IOException("FILE_TOO_LARGE");
            await output.WriteAsync(bytes).ConfigureAwait(false);
            await output.WriteAsync(Newline).ConfigureAwait(false);
            await output.FlushAsync().ConfigureAwait(false);
        }
        finally { Array.Clear(bytes); }
    }

    internal void Reply(JsonNode reply)
    {
        if (reply["id"]?.GetValue<long>() is not { } id || !calls.TryRemove(id, out var pending)) return;
        if (!dispatch(() =>
        {
            if (reply["error"] is not null) pending.TrySetException(new ProtocolException(reply));
            else pending.TrySetResult(reply["data"]);
        })) pending.TrySetCanceled();
    }

    public void Voice(string group, byte[] packet, byte audioLevel)
    {
        if (closed != null || packet.Length is < 1 or > 1070 || audioLevel > 127 || !writer.Wait(0)) return;
        // Copy before returning the packet to the recorder. A busy stream
        // drops the frame instead of delaying capture or creating a queue.
        byte[] line;
        try { line = JsonSerializer.SerializeToUtf8Bytes(new { op = "voice", args = new { group, packet, audioLevel } }); }
        catch { writer.Release(); throw; }
        _ = WriteVoice(line);
    }

    private async Task WriteVoice(byte[] line)
    {
        try { await Write(line).ConfigureAwait(false); }
        catch (Exception e) when (e is IOException or InvalidOperationException) { }
        finally { writer.Release(); }
    }

    internal void Stop(string reason)
    {
        closed = reason;
        foreach (var id in calls.Keys)
            if (calls.TryRemove(id, out var call)) call.TrySetException(new IOException(reason));
    }
    internal async Task CloseInput()
    {
        Stop(closed ?? "PROTOCOL_STOPPED");
        if (!await writer.WaitAsync(TimeSpan.FromMilliseconds(500))) return;
        try { output.Close(); }
        catch (Exception e) when (e is IOException or ObjectDisposedException) { }
        finally { writer.Release(); }
    }
}

internal sealed class ProtocolClient : IAsyncDisposable
{
    private readonly Process process;
    private readonly ControlPipe pipe;
    private readonly Action<string, JsonNode?> notify;
    private readonly Action<string, JsonNode?> updateAudio;

    public ProtocolClient(string storage, Action<string, JsonNode?> notify, Func<Action, bool> dispatch,
        Action<string, JsonNode?> updateAudio)
    {
        this.notify = notify;
        this.updateAudio = updateAudio;
        var info = new ProcessStartInfo(Path.Combine(AppContext.BaseDirectory, "Chirp.Protocol.exe"))
        {
            WorkingDirectory = AppContext.BaseDirectory,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            StandardInputEncoding = new UTF8Encoding(false),
            StandardOutputEncoding = Encoding.UTF8
        };
        info.ArgumentList.Add("-data");
        info.ArgumentList.Add(storage);

        try { process = Process.Start(info) ?? throw new IOException("PROTOCOL_START_FAILED"); }
        catch (System.ComponentModel.Win32Exception ex) { throw new IOException("PROTOCOL_START_FAILED", ex); }
        pipe = new ControlPipe(process.StandardInput.BaseStream, dispatch);
        _ = Task.Run(ReadAsync);
    }

    private async Task ReadAsync()
    {
        var stopReason = "PROTOCOL_STOPPED";
        try
        {
            using var input = process.StandardOutput.BaseStream;
            await foreach (var reply in ControlFrames.Read(input).ConfigureAwait(false))
            {
                if (reply["event"] is { } name)
                {
                    if (name.ToString() == "fatal")
                    {
                        stopReason = reply["data"]?.GetValue<string>() ?? stopReason;
                        break;
                    }
                    var kind = name.ToString();
                    var data = reply["data"];
                    // Install on the single reader before any subsequent
                    // audio frame, RPC completion or WinUI notification.
                    updateAudio(kind, data);
                    notify(kind, data);
                    continue;
                }
                if (reply["id"] is null) throw new InvalidDataException("PROTOCOL_STOPPED");
                pipe.Reply(reply);
            }
        }
        catch (Exception error) when (error is IOException or InvalidDataException or JsonException or InvalidOperationException or FormatException) { }
        finally
        {
            updateAudio("stopped", null);
            pipe.Stop(stopReason);
            notify("stopped", JsonValue.Create(stopReason));
            await pipe.CloseInput().ConfigureAwait(false);
        }
    }

    public Task<JsonNode?> Send(string op, object? args = null) => pipe.Send(op, args);
    public void Voice(string group, byte[] packet, byte audioLevel) => pipe.Voice(group, packet, audioLevel);
    public void Notify(string op, object args) => _ = NotifyAsync(op, args);

    private async Task NotifyAsync(string op, object args)
    {
        try { await Send(op, args).ConfigureAwait(false); }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidOperationException) { }
    }

    public async ValueTask DisposeAsync()
    {
        await pipe.CloseInput();
        try { await process.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(4)); }
        catch (TimeoutException)
        {
            if (!process.HasExited) process.Kill(true);
            await process.WaitForExitAsync();
        }
        finally { process.Dispose(); }
    }
}

internal static class JsonValueAccess
{
    public static object Selector(this JsonNode row, string name = "", bool enabled = false, string action = "") => new
    {
        account = row.Str("account"), device = row.Str("id"), fingerprint = row.Str("fingerprint"), request = row.Str("request"), name, scope = row.Str("scope"), enabled, action
    };
    public static string Str(this JsonNode? node, string key) => node?[key]?.ToString() ?? "";
    public static bool Bool(this JsonNode? node, string key) => node?[key]?.GetValue<bool>() == true;
    public static long Num(this JsonNode? node, string key) => node?[key]?.GetValue<long>() ?? 0;
    public static byte[] Data(this JsonNode? node, string key = "data") => Convert.FromBase64String(node.Str(key));
    public static IEnumerable<JsonNode> Rows(this JsonNode? node, string key) => node.List(key).OfType<JsonNode>();
    public static JsonArray List(this JsonNode? node, string key) => node?[key] as JsonArray ?? new();
}
