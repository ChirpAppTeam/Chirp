using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private static ComboBox Choice(string header, string[] options, int index)
    {
        var box = new ComboBox
        {
            Header = header, ItemsSource = options, HorizontalAlignment = HorizontalAlignment.Stretch, MaxDropDownHeight = 300
        };
        box.SelectedIndex = Math.Clamp(index, 0, options.Length - 1);
        return box;
    }
    private ToggleSwitch Switch(string text, bool on)
    {
        var control = new ToggleSwitch
        {
            Header = text, OnContent = T("开", "On"), OffContent = T("关", "Off"), IsOn = on
        };
        Label(control, text);
        return control;
    }
    private static Grid Range(string title, int value, Action<int> update, string suffix = "%", int min = 0, int max = 200) =>
        Range(title, value, update, out _, 1, suffix, min, max);

    private static Grid Range(string title, int value, Action<int> update, out Slider slider, int step,
        string suffix = "%", int min = 0, int max = 200)
    {
        slider = new Slider { Minimum = min, Maximum = max, StepFrequency = step, SmallChange = step, Value = value };
        Label(slider, title);
        var count = Text(value + suffix, 13, "ChirpAccent");
        var badge = new Border { Style = Design("ChirpPill"), Child = count };
        var row = Line(Text(title), trailing: badge);
        var grid = new Grid();
        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        grid.Children.Add(row);
        Grid.SetRow(slider, 1);
        grid.Children.Add(slider);
        slider.ValueChanged += (_, e) =>
        {
            var next = (int)Math.Round(e.NewValue);
            count.Text = next + suffix;
            update(next);
        };
        return grid;
    }
    private async Task AudioOptions()
    {
        protocol?.Notify("logs", new { action = "soundSettings" });
        var owner = Guid.NewGuid();
        var inputs = AudioService.Endpoints(true);
        var outputs = AudioService.Endpoints(false);
        string[] Names(bool capture, List<AudioService.Endpoint> rows) =>
            [capture ? T("默认通信设备", "Default communications device") : T("默认多媒体设备", "Default media device"), .. rows.Select(v => v.Name)];
        var input = Choice(T("麦克风", "Microphone"), Names(true, inputs), inputs.FindIndex(d => d.Id == audio.InputId) + 1);
        var output = Choice(T("扬声器", "Speakers"), Names(false, outputs), outputs.FindIndex(d => d.Id == audio.OutputId) + 1);
        var preset = Choice(T("语音处理", "Voice processing"),
            [T("系统通信处理与 RNNoise", "Windows communications and RNNoise"),
             T("系统通信处理", "Windows communications"),
             T("软件回声消除、自适应增益与 RNNoise", "Software echo cancellation, adaptive gain and RNNoise")], audio.Preset);
        Identify(input, "AudioInput");
        Identify(output, "AudioOutput");
        Identify(preset, "AudioPreset");
        var currentInput = Identify(Secondary(""), "CurrentAudioInput");
        var currentOutput = Identify(Secondary(""), "CurrentAudioOutput");
        var routeNote = Secondary("");
        var processing = Identify(Secondary(""), "ProcessingStatus");
        int? requestedGain = null;
        var gainLimit = Range(T("自适应增益上限", "Adaptive gain limit"), audio.AdaptiveGainDb,
            value => requestedGain = value, out var gainSlider, 1, " dB", 0, AudioService.MaximumAdaptiveGainDb);
        Identify(gainSlider, "AdaptiveGainLimit");
        gainSlider.LargeChange = 5;
        var gainHelp = Secondary(T("数值越高，越能放大轻声。调到 0 dB 只关闭自动放大，回声消除和 RNNoise 仍然工作。下方的输入增益独立生效。",
            "A higher limit lets soft voices receive more boost. At 0 dB automatic boost is off. Echo cancellation, RNNoise and the separate input gain still work."));
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetHelpText(gainSlider, gainHelp.Text);
        var resetGain = ActionButton(T("恢复默认上限", "Reset limit"), () =>
        {
            gainSlider.Value = AudioService.MaximumAdaptiveGainDb;
            return Task.CompletedTask;
        }, glyph: "\uE777");
        var gainSettings = Stack(gainLimit, gainHelp, resetGain);
        // Coalesce pointer movement into one native update per UI tick.
        // A final change is also committed when closing the dialog.
        void ApplyGain()
        {
            if (requestedGain is not int value) return;
            requestedGain = null;
            if (value == audio.AdaptiveGainDb) return;
            try
            {
                audio.SetAdaptiveGain(value);
                DesktopStorage.Set("adaptiveGainDb", audio.AdaptiveGainDb);
            }
            catch (Exception error) when (error is IOException or EntryPointNotFoundException or DllNotFoundException)
            {
                MuteLocally();
                gainSlider.Value = audio.AdaptiveGainDb;
                requestedGain = null;
                Notice(Error("AUDIO_PROCESSING_FAILED"), InfoBarSeverity.Error);
            }
        }
        var updating = false;
        void RestoreChoices()
        {
            input.SelectedIndex = inputs.FindIndex(d => d.Id == audio.InputId) + 1;
            output.SelectedIndex = outputs.FindIndex(d => d.Id == audio.OutputId) + 1;
            var micId = AudioService.ActiveId(true, audio.InputId);
            var speakerId = AudioService.ActiveId(false, audio.OutputId);
            var mic = inputs.FirstOrDefault(d => d.Id == micId);
            var speaker = outputs.FirstOrDefault(d => d.Id == speakerId);
            currentInput.Text = mic != null ? T($"当前输入 · {mic.Name}", $"Current input · {mic.Name}") :
                T("未找到可用的麦克风。", "No microphone available.");
            currentOutput.Text = speaker != null ? T($"当前输出 · {speaker.Name}", $"Current output · {speaker.Name}") :
                T("未找到可用的播放设备。", "No playback device available.");
            currentInput.Visibility = Visible(input.SelectedIndex == 0 || mic == null);
            currentOutput.Visibility = Visible(output.SelectedIndex == 0 || speaker == null);
            preset.SelectedIndex = audio.Preset;
            gainSettings.Visibility = Visible(!audio.Communications);
            routeNote.Text = routeFellBack ? T("所选设备已断开，已恢复系统默认设备。", "Device disconnected. Using Windows defaults.") :
                T("本次运行使用所选设备。更换设备会静音，语音处理偏好将保留。", "Device selection lasts for this run. Switching devices mutes the mic. The processing preset is saved.");
        }
        void Reload()
        {
            if (updating) return;
            updating = true;
            try
            {
                var availableInputs = AudioService.Endpoints(true);
                var availableOutputs = AudioService.Endpoints(false);
                if (!inputs.SequenceEqual(availableInputs)) input.ItemsSource = Names(true, inputs = availableInputs);
                if (!outputs.SequenceEqual(availableOutputs)) output.ItemsSource = Names(false, outputs = availableOutputs);
                RestoreChoices();
            }
            finally { updating = false; }
        }
        void Change(object sender, SelectionChangedEventArgs args)
        {
            if (updating || input.SelectedIndex < 0 || output.SelectedIndex < 0 || preset.SelectedIndex < 0) return;
            updating = true;
            try
            {
                ApplyGain();
                ChangeRoute(new AudioRoute(input.SelectedIndex == 0 ? "" : inputs[input.SelectedIndex - 1].Id,
                    output.SelectedIndex == 0 ? "" : outputs[output.SelectedIndex - 1].Id, preset.SelectedIndex));
                routeFellBack = false;
            }
            catch (Exception) { Notice(Error("AUDIO_DEVICE_UNAVAILABLE"), InfoBarSeverity.Error); }
            finally { RestoreChoices(); updating = false; }
        }
        RestoreChoices();
        input.SelectionChanged += Change;
        output.SelectionChanged += Change;
        preset.SelectionChanged += Change;
        var activate = Identify(Switch(T("语音激活", "Voice activation"), audio.Activation), "VoiceActivation");
        var originalThreshold = audio.Threshold;
        var threshold = Stack(
            Range(T("激活阈值", "Activation threshold"), audio.Threshold,
                v => { audio.Threshold = v; DesktopStorage.Set("threshold", v); }, out var thresholdSlider, 1, " dBFS", -80, -10),
            Secondary(T("向左调更灵敏，向右调减少环境声触发。等待激活时仍在采集，要停止采集请静音。",
                "Move left for softer voices or right to reduce background triggers. The microphone stays active while waiting. Mute to stop capture.")));
        Identify(thresholdSlider, "ActivationThreshold");
        threshold.Visibility = Visible(activate.IsOn);
        activate.Toggled += (_, _) =>
        {
            audio.Activation = activate.IsOn;
            threshold.Visibility = Visible(activate.IsOn);
            DesktopStorage.Set("activation", activate.IsOn ? 1 : 0);
            protocol?.Notify("logs", new { action = "voiceActivation", enabled = activate.IsOn });
        };
        var meter = Identify(new ProgressBar { Minimum = -80, Maximum = 0, Value = -80, Height = 6 }, "MicrophoneLevel");
        Label(meter, T("麦克风电平", "Microphone level"));
        var marker = new Border { Style = Design("ChirpMeterThreshold"), IsHitTestVisible = false };
        var before = new ColumnDefinition();
        var after = new ColumnDefinition();
        var levelBar = new Grid
        {
            ColumnDefinitions = { before, new ColumnDefinition { Width = GridLength.Auto }, after },
            Children = { meter, marker }
        };
        Grid.SetColumnSpan(meter, 3);
        Grid.SetColumn(marker, 1);
        void MarkThreshold()
        {
            marker.Visibility = Visible(audio.Activation);
            before.Width = new GridLength(audio.Threshold + 80, GridUnitType.Star);
            after.Width = new GridLength(-audio.Threshold, GridUnitType.Star);
        }
        MarkThreshold();
        thresholdSlider.ValueChanged += (_, _) => MarkThreshold();
        activate.Toggled += (_, _) => MarkThreshold();
        var level = Identify(Secondary(""), "MicrophoneStatus");
        var start = ActionButton(T("测试麦克风", "Test microphone"), () =>
        {
            if (call == null && joining == null && !routeSuspended && Owner.AtFront())
            {
                try { audio.StartTest(owner); }
                catch (Exception e) { throw new IOException("AUDIO_INPUT_FAILED", e); }
            }
            return Task.CompletedTask;
        }, true, "\uE720");
        var play = ActionButton(T("停止并试听", "Stop and play"), () => { audio.PlayTest(owner); return Task.CompletedTask; }, true, "\uE768");
        var stop = ActionButton(T("结束测试", "End test"), () => { audio.EndTest(owner); return Task.CompletedTask; }, glyph: "\uE71A");
        Identify(start, "TestMicrophone");
        Identify(play, "PlaySample");
        Identify(stop, "StopSample");
        var explanation = Secondary("");
        var test = Stack(Row(start, play, stop), explanation);
        var listen = Identify(Switch(T("收听房间", "Listen to room"), audio.Listen), "RoomListening");
        var listenNote = Secondary("");
        var resume = Identify(ActionButton(T("恢复声音", "Resume audio"), ResumeAudio, glyph: "\uE768"), "ResumeRoomAudio");
        listen.Toggled += async (_, _) =>
        {
            if (call != null && !changingListening && listen.IsOn != call.Bool("listening")) await Run(ToggleListening);
        };
        var cuesSwitch = Identify(Switch(T("成员进出提示", "Join and leave sounds"), DesktopStorage.GetInt("sounds", 1) != 0), "PresenceSounds");
        cuesSwitch.Toggled += (_, _) =>
        {
            DesktopStorage.Set("sounds", cuesSwitch.IsOn ? 1 : 0);
            if (!cuesSwitch.IsOn)
            {
                cues.Clear();
                if (playingCues && !verificationCue) StopCurrentCue();
                NotifyPresence();
            }
        };
        var reminders = Identify(Switch(T("候场核验提醒", "Verification sounds"), DesktopStorage.GetInt("reminders", 1) != 0), "VerificationSounds");
        reminders.Toggled += (_, _) => { DesktopStorage.Set("reminders", reminders.IsOn ? 1 : 0); NotifyPresence(); };
        var tabs = Tabs("AudioSections", T("声音选项", "Audio options"));
        var micTab = Identify(new SelectorBarItem { Text = T("麦克风", "Microphone") }, "MicTab");
        var processTab = Identify(new SelectorBarItem { Text = T("声音处理", "Processing") }, "ProcessTab");
        var playbackTab = Identify(new SelectorBarItem { Text = T("播放与提示音", "Playback") }, "PlaybackTab");
        tabs.Items.Add(micTab);
        tabs.Items.Add(processTab);
        tabs.Items.Add(playbackTab);
        tabs.SelectedItem = micTab;
        var tabNames = new[] { micTab.Text, processTab.Text, playbackTab.Text };
        var shortNames = new[] { T("麦克风", "Mic"), T("处理", "Effects"), T("播放", "Output") };
        tabs.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Width < (english ? 288 : 232) * systemUI.TextScaleFactor;
            for (int i = 0; i < tabs.Items.Count; i++)
            {
                tabs.Items[i].Text = compact ? shortNames[i] : tabNames[i];
                if (compact) Label(tabs.Items[i], tabNames[i]);
            }
        };

        Grid Device(ComboBox choice, TextBlock status, string icon, Tone tone)
        {
            var label = (string)choice.Header;
            choice.Header = null;
            Label(choice, label);
            var info = Stack(Heading(label, 16), status);
            info.Spacing = 4;
            return Line(info, Tile(icon, tone));
        }
        Grid Preference(ToggleSwitch toggle)
        {
            var name = Text((string)toggle.Header, 14, "ChirpHeading");
            toggle.Header = null;
            return Line(name, trailing: toggle);
        }
        var mic = Stack(Device(input, currentInput, "\uE720", Tone.Mint), input);
        var meterPanel = Inset(Line(level, Glyph("\uE9D9", 15)), levelBar);
        preset.Header = null;
        Label(preset, T("语音处理", "Voice processing"));
        var effects = Stack(Line(Heading(T("语音处理", "Voice processing"), 16), Tile("\uE9E9", Tone.Iris)),
            preset, processing, gainSettings, Rule(),
            Range(T("输入增益", "Input gain"), audio.InputGain, v => { audio.InputGain = v; DesktopStorage.Set("gain", v); }),
            Preference(activate), threshold);
        var listenRow = Preference(listen);
        var playback = Stack(Device(output, currentOutput, "\uE767", Tone.Blue), output,
            Range(T("输出音量", "Output volume"), audio.Master, v => { audio.Master = v; DesktopStorage.Set("volume", v); }),
            listenRow, listenNote, resume, Rule(), Preference(cuesSwitch), Preference(reminders));
        var sectionPanel = Stack(mic, meterPanel, test, effects, playback);
        var layout = Stack(sectionPanel, Rule(), routeNote);
        void SelectSection()
        {
            mic.Visibility = Visible(tabs.SelectedItem == micTab);
            effects.Visibility = Visible(tabs.SelectedItem == processTab);
            playback.Visibility = Visible(tabs.SelectedItem == playbackTab);
            meterPanel.Visibility = Visible(tabs.SelectedItem != playbackTab || audio.OwnsTest(owner));
            // Never hide the stop button while a local recording is running.
            test.Visibility = Visible(call == null && (tabs.SelectedItem == micTab || audio.OwnsTest(owner)));
        }
        tabs.SelectionChanged += (_, _) =>
        {
            SelectSection();
            if (sectionPanel.IsLoaded) Reveal(sectionPanel, 5, 170);
        };
        SelectSection();
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        void Update()
        {
            ApplyGain();
            resetGain.IsEnabled = gainSlider.Value != AudioService.MaximumAdaptiveGainDb;
            audio.UpdateTest(owner);
            bool changes = !routeSuspended && !changingMicrophone && !audio.TestBusy && joining == null;
            input.IsEnabled = output.IsEnabled = preset.IsEnabled = changes;
            bool interrupted = routeSuspended || call.Bool("interrupted");
            listenRow.Visibility = listenNote.Visibility = Visible(call.Bool("formal"));
            listen.IsEnabled = !changingListening && !interrupted;
            listenNote.Text = interrupted ? T("声音已暂停，恢复后麦克风会保持静音。", "Audio is paused. Your mic will stay muted when audio resumes.") :
                mayCapture && !audio.Listen ? T("已停止收听，麦克风仍然开启。", "Listening is off. Your microphone is still on.") :
                T("收听开关只影响本机播放。", "Listening only controls playback on this PC.");
            resume.Visibility = Visible(interrupted && call.Bool("formal"));
            resume.IsEnabled = !resumingAudio;
            if (call != null && !changingListening) listen.IsOn = call.Bool("listening");
            SelectSection();
            start.Visibility = Visible(!audio.OwnsTest(owner));
            play.Visibility = Visible(audio.IsTesting(owner));
            stop.Visibility = Visible(audio.OwnsTest(owner));
            start.IsEnabled = changes && !audio.HasInput && call == null;
            play.IsEnabled = audio.HasClip(owner);
            stop.IsEnabled = audio.OwnsTest(owner);
            level.Text = !audio.HasInput ? T("麦克风空闲", "Microphone idle") :
                audio.Activation && !audio.GateOpen ? T("等待声音超过阈值", "Waiting for voice") : T("正在采集", "Microphone active");
            if (audio.HasInput) level.Text += $"  ·  {audio.Level:F0} dBFS";
            var mode = audio.Preset switch
            {
                0 => T("已请求系统通信模式，应用额外使用 RNNoise 降噪。", "Windows communications mode requested with additional RNNoise suppression."),
                2 when audio.AdaptiveGainDb == 0 => T("软件回声消除和 RNNoise 降噪已选，自动放大已关闭。", "Software echo cancellation and RNNoise selected. Automatic boost is off."),
                2 => T("软件消除扬声器回声，自动调整轻声的音量。RNNoise 抑制环境噪声。", "Software removes speaker echo and adjusts soft voices. RNNoise suppresses background noise."),
                _ => T("已请求系统通信模式。处理效果取决于设备和驱动。", "Windows communications mode requested. Processing depends on the audio driver.")
            };
            processing.Text = (audio.ProcessingConfirmed ? T("已处理麦克风采样。", "Microphone samples processed. ") :
                T("等待采样确认。", "Waiting for a microphone sample. ")) + mode;
            var seconds = (audio.TestRemaining(owner) + 999) / 1000;
            explanation.Text = audio.IsTesting(owner) ? T($"正在录音 · 剩余 {seconds} 秒", $"Recording · {seconds}s left") :
                audio.OwnsTest(owner) ? T("正在试听", "Playing sample") :
                T("在 10 秒内点「停止并试听」，回听最后 3 秒。录音不会上传或保存为文件。",
                    "Choose Stop and play within 10 seconds to hear the last 3 seconds. Nothing is uploaded or saved to a file.");
            meter.Value = Math.Clamp(audio.Level, -80, 0);
        }
        timer.Tick += (_, _) => Update();
        try
        {
            RoutesChanged += Reload;
            Update();
            timer.Start();
            await Dialogs.Show(Dialogs.Box(XamlRoot, T("声音与麦克风", "Sound and microphone"), layout,
                T("完成", "Done"), minWidth: 470, tabs: tabs, preferredHeight: 468));
            if (audio.Threshold != originalThreshold)
                protocol?.Notify("logs", new { action = "voiceThreshold" });
        }
        finally { RoutesChanged -= Reload; timer.Stop(); ApplyGain(); audio.EndTest(owner); }
    }
    private Task PeerAudio(string id)
    {
        var entry = Entry;
        JsonNode? Peer() => call.Rows("peers").FirstOrDefault(p => p.Str("id") == id);
        if (Peer() is not { } peer) return Task.CompletedTask;
        var volume = Range(T("此成员音量", "Member volume"), (int)audio.PeerVolume(id), value =>
        {
            if (Entry == entry && Peer() != null) audio.SetPeerVolume(id, value);
        }, out var level, 5);
        Identify(level, "PeerVolume");
        var quiet = Identify(new Button { Style = Design("ChirpButton") }, "PeerMute");
        var reset = Identify(ActionButton(T("恢复 100%", "Reset to 100%"), () =>
        {
            if (Entry == entry && Peer() != null) level.Value = 100;
            return Task.CompletedTask;
        }, glyph: "\uE777"), "ResetPeerVolume");
        var controls = Row(quiet, reset);
        void UpdateMute()
        {
            var previous = audio.RestoreVolume(id);
            // When unmuting already restores 100%, present a single action.
            reset.Visibility = Visible(level.Value != 0 || previous != 100);
            reset.IsEnabled = level.Value != 100;
            quiet.Content = level.Value == 0 ?
                T($"取消静音（{previous}%）", $"Unmute ({previous}%)") : T("仅将此人静音", "Mute this member");
        }
        UpdateMute();
        level.ValueChanged += (_, _) => UpdateMute();
        quiet.Click += (_, _) =>
        {
            if (Entry == entry && Peer() != null) level.Value = level.Value == 0 ? audio.RestoreVolume(id) : 0;
        };
        var track = Text("");
        var network = Text("");
        var verified = Text("");
        var retry = ActionButton(T("重试接收语音", "Retry receiving audio"), async () =>
        {
            if (Entry == entry) await RetryReception(id);
        }, glyph: "\uE72C");
        var reception = T("本机语音接收", "Audio reception on this PC");
        var details = Disclosure(Line(Text(reception), Glyph("\uE995")), Stack(track, verified, network,
            Secondary(T("收听开关仅表示意愿。最近通过验证的语音帧不能证明对方听到了声音。", "Listening shows intent. A verified frame does not prove the other member heard audio."))), reception);
        Identify(retry, "RetryPeerAudio");
        Identify(details, "PeerReception");
        return ReadInCall(T("成员声音", "Member audio"), Stack(Line(Caption(MemberName(peer), Short(peer.Str("fingerprint")), 17),
            Portrait(peer, 48)), volume, controls, details, retry), () =>
        {
            var current = Peer();
            long now = AudioService.Now;
            var d = Reception(current);
            controls.Visibility = volume.Visibility = Visible(current != null && entry == Entry);
            retry.Visibility = Visible(CallReception.Delayed(d, level.Value) && MediaOpen);
            retry.IsEnabled = !retryingAudio;
            network.Visibility = verified.Visibility = Visible(d != null);
            if (d is null)
            {
                track.Text = current == null ? T("对方已离开", "This member has left") :
                    !audio.Listen ? T("本机已暂停收听", "Listening paused on this PC") : T("暂无当前样本", "No current sample");
                network.Text = verified.Text = "";
                return;
            }
            track.Text = !d.Bool("published") ? T("未发布语音", "No published audio") :
                !d.Bool("subscribed") ? T("等待订阅", "Waiting for subscription") :
                d.Bool("muted") ? T("已订阅 · 轨道静音", "Subscribed · Track muted") : T("已订阅", "Subscribed");
            var at = d.Num("verifiedAt");
            var seconds = Math.Max(0, now - at) / 1000;
            verified.Text = at > 0 && at <= now ? T($"上次通过语音认证在 {seconds} 秒前", $"Last verified audio {seconds} s ago") :
                T("本轮还未收到已认证语音", "No verified audio in this round yet");
            bool fresh = CallReception.Fresh(d.Num("measuredAt"), now);
            string jitter = DesktopText.Milliseconds(fresh ? d["jitter"] : null, DisplayCulture);
            string rtt = DesktopText.Milliseconds(fresh ? d["rtt"] : null, DisplayCulture);
            string lost = fresh ? d["lost"]?.ToString() ?? "—" : "—";
            string quality = d.Str("quality") switch
            {
                "EXCELLENT" => T("很好", "Excellent"), "GOOD" => T("良好", "Good"),
                "POOR" => T("较差", "Poor"), "LOST" => T("连接丢失", "Lost"), _ => "—"
            };
            network.Text = T($"质量 {quality}    往返 {rtt}\n抖动 {jitter}    丢包 {lost}\n收包 {d.Num("packets")}    拒绝 {d.Num("rejected")}",
                $"Quality {quality}    RTT {rtt}\nJitter {jitter}    Lost {lost}\nPackets {d.Num("packets")}    Rejected {d.Num("rejected")}");
        });
    }
}
