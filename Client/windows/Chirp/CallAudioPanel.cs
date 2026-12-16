using System.Text.Json.Nodes;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private AudioReadiness readiness = new();
    private InfoBar? audioNotice;
    private string audioAction = "";
    private bool retryingAudio;

    private JsonNode? Reception(JsonNode? member) =>
        CallReception.Current(call, member, AudioService.Now, audio.Listen && !routeSuspended && !changingListening);
    private bool Delayed(JsonNode member) => CallReception.Delayed(Reception(member), audio.PeerVolume(member.Str("id")));

    private void ObserveAudio()
    {
        // Stopping playback locally while the listening request is in flight
        // must not permanently mark the first audio connection as ready.
        var pending = changingListening || audio.Listen != call.Bool("listening") ||
            audio.Listen && (!audio.Playing || call.Rows("peers").Any(member =>
                CallReception.Pending(Reception(member), audio.PeerVolume(member.Str("id")))));
        readiness.Observe(AudioService.Now, HasPermit, MediaOpen && !pending, routeSuspended || call.Bool("interrupted"));
    }

    private async Task RetryReception(string? member = null)
    {
        if (retryingAudio || !MediaOpen || call == null) return;
        var entry = Entry;
        var group = Group;
        var selected = call.Rows("peers").Where(p => (member == null || p.Str("id") == member) && Delayed(p))
            .Select(p => (Id: p.Str("id"), Track: Reception(p).Str("track"))).ToArray();
        retryingAudio = true;
        try
        {
            foreach (var (id, track) in selected)
            {
                if (entry != Entry || group != Group || !MediaOpen) break;
                var current = call.Rows("peers").FirstOrDefault(p => p.Str("id") == id);
                if (current == null || !Delayed(current) || Reception(current).Str("track") != track) continue;
                try { await Rpc("retryAudio", new { entry, group, id, track }); }
                catch (ProtocolException) when (entry != Entry || group != Group || !Delayed(current)) { }
            }
        }
        finally { retryingAudio = false; }
    }

    private void RefreshAudioNotice()
    {
        if (audioNotice == null) return;
        var delayed = call.Rows("peers").Where(Delayed).ToArray();
        void Show(string title, string message, string action = "", string caption = "", Func<Task>? work = null)
        {
            audioNotice.Title = title;
            audioNotice.Message = message;
            if (audioAction != action)
            {
                audioNotice.ActionButton = work == null ? null : ActionButton(caption, work);
                audioAction = action;
            }
            if (audioNotice.ActionButton != null)
                audioNotice.ActionButton.IsEnabled = !retryingAudio && !resumingAudio && !changingListening;
            audioNotice.IsOpen = true;
        }

        if (routeSuspended || call.Bool("interrupted"))
            Show(T("声音已暂停", "Audio paused"),
                T("恢复后麦克风会保持静音。", "Your microphone will stay muted when audio resumes."),
                "resume", T("恢复声音", "Resume audio"), ResumeAudio);
        else if (mayCapture && !call.Bool("muted") && !audio.Listen)
            Show(T("麦克风仍然开启", "Your microphone is still on"),
                T("你已停止收听，其他成员仍可能听到你的声音。", "You stopped listening. Others may still hear you."),
                "mute", T("静音", "Mute"), () => { MuteLocally(); UpdateDock(); return Task.CompletedTask; });
        else if (readiness.Recovering)
            Show(T("正在恢复语音", "Restoring audio"), mayCapture ?
                T("麦克风已开。许可恢复后将继续发送。", "Your microphone is on. Sending will resume when permitted.") :
                T("正在等待新的通话许可。", "Waiting for a fresh call permit."));
        else if (HasPermit && audio.Listen && !audio.Playing && (readiness.Started || readiness.Delayed))
            Show(T("扬声器尚未就绪", "Speakers unavailable"),
                T("请在「系统设置 → 声音与麦克风」中检查输出设备。仍可查看成员和聊天。",
                    "Check your output device in System settings → Sound and microphone. People and chat are still available."));
        else if (delayed.Length != 0 && (readiness.Started || readiness.Delayed))
        {
            var names = string.Join(T("、", ", "), delayed.Take(3).Select(MemberName));
            if (delayed.Length > 3) names += T($" 等 {delayed.Length} 人", $" and {delayed.Length - 3} more");
            Show(T("部分语音接收延迟", "Some audio is delayed"), names, "retry",
                T("重试接收", "Retry audio"), () => RetryReception());
        }
        else if (readiness.Delayed && !MediaOpen)
            Show(T("语音连接较慢", "Audio is taking longer to connect"),
                T("已进入房间。语音通道就绪后即可开麦和发送消息。",
                    "You’re in the room. You can unmute and send messages once audio connects."));
        else if (readiness.Delayed)
            Show(T("建立语音连接的时间较长", "Audio is taking longer to connect"),
                T("可以继续等待，或在「系统设置 → 声音与麦克风」中检查设备。",
                    "You can wait or check your devices in System settings → Sound and microphone."));
        else audioNotice.IsOpen = false;
    }
}
