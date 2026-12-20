using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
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

    private StackPanel Volume(string id, string title, int value, Action<int> update, Func<int, string> hint)
    {
        var range = Range(title, value, update, out var slider, 1);
        Identify(slider, id);
        slider.LargeChange = 10;
        var reset = Identify(Tool("\uE777", T($"将{title}恢复为 100%", $"Reset {title} to 100%"), () =>
        {
            slider.Value = 100;
            return Task.CompletedTask;
        }), "Reset" + id);
        var help = Secondary("");
        void Describe()
        {
            reset.IsEnabled = slider.Value != 100;
            help.Text = hint((int)slider.Value);
            AutomationProperties.SetHelpText(slider, help.Text);
        }
        Describe();
        slider.ValueChanged += (_, _) => Describe();
        var section = Stack(range, Line(help, trailing: reset));
        section.Spacing = 0;
        return section;
    }

    private void SetPresenceSounds(bool enabled)
    {
        DesktopStorage.Set("sounds", enabled ? 1 : 0);
        if (enabled) return;
        StopPresence();
        NotifyPresence();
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
        var preset = Choice(T("处理方式", "Processing mode"),
            [T("Windows 通信模式 + RNNoise 降噪", "Windows communications + RNNoise"),
             T("Windows 通信模式", "Windows communications"),
             T("软件回声消除与自动增益", "Software echo cancellation and auto gain")], audio.Preset);
        Identify(input, "AudioInput");
        Identify(output, "AudioOutput");
        Identify(preset, "AudioPreset");
        var currentInput = Identify(Secondary(""), "CurrentAudioInput");
        var currentOutput = Identify(Secondary(""), "CurrentAudioOutput");
        currentInput.TextAlignment = currentOutput.TextAlignment = TextAlignment.Right;
        bool hasMic = false, hasSpeakers = false;
        var routeNote = Secondary("");
        var processing = Identify(Secondary(""), "ProcessingStatus");
        int? requestedGain = null;
        var gainLimit = Range(T("自适应增益上限", "Adaptive gain limit"), audio.AdaptiveGainDb,
            value => requestedGain = value, out var gainSlider, 1, " dB", 0, AudioService.MaximumAdaptiveGainDb);
        Identify(gainSlider, "AdaptiveGainLimit");
        gainSlider.LargeChange = 5;
        var gainHelp = Secondary(T("数值越高，轻声可以放大得越多。设为 0 dB 关闭自动放大，保留回声消除和降噪。",
            "Limits how much soft voices can be boosted. At 0 dB, echo cancellation and noise reduction stay on without automatic boost."));
        AutomationProperties.SetHelpText(gainSlider, gainHelp.Text);
        var resetGain = Identify(ActionButton(T("恢复默认上限", "Reset limit"), () =>
        {
            gainSlider.Value = AudioService.MaximumAdaptiveGainDb;
            return Task.CompletedTask;
        }, glyph: "\uE777"), "ResetAdaptiveGainLimit");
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
            hasMic = mic != null;
            hasSpeakers = speaker != null;
            currentInput.Text = mic?.Name ?? T("未找到可用的麦克风", "No microphone available");
            currentOutput.Text = speaker?.Name ?? T("未找到可用的播放设备", "No playback device available");
            currentInput.Visibility = Visible(input.SelectedIndex == 0 || mic == null);
            currentOutput.Visibility = Visible(output.SelectedIndex == 0 || speaker == null);
            AutomationProperties.SetHelpText(input, currentInput.Text);
            AutomationProperties.SetHelpText(output, currentOutput.Text);
            preset.SelectedIndex = audio.Preset;
            gainSettings.Visibility = Visible(!audio.Communications);
            routeNote.Text = routeFellBack ? T("所选设备已断开，已恢复系统默认设备。", "Device disconnected. Using Windows defaults.") :
                call == null ? T("重启 Chirp 后跟随系统默认设备，音量设置会保留。", "Chirp keeps your volume settings and uses Windows defaults on restart.") :
                T("切换设备会将麦克风静音。重启 Chirp 后跟随系统默认设备。", "Switching devices mutes your mic. Chirp uses Windows defaults on restart.");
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
            catch (Exception) { RevokeEntryMic(); MuteLocally(); Notice(Error("AUDIO_DEVICE_UNAVAILABLE"), InfoBarSeverity.Error); }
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
            Secondary(T("向左调更灵敏，向右调减少环境声触发。", "Move left for softer voices or right to reduce background triggers.")));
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
        var test = WithActions(explanation, Row(start, play, stop), english ? 390 : 340);
        var listen = Identify(Switch(T("收听房间", "Listen to room"), audio.Listen), "RoomListening");
        var listenNote = Secondary("");
        var resume = Identify(ActionButton(T("恢复声音", "Resume audio"), ResumeAudio, glyph: "\uE768"), "ResumeRoomAudio");
        listen.Toggled += async (_, _) =>
        {
            if (call != null && !changingListening && listen.IsOn != audio.Listen) await Run(ToggleListening);
        };
        var cuesSwitch = Identify(Switch(T("成员进出提示", "Join and leave sounds"), DesktopStorage.GetInt("sounds", 1) != 0), "PresenceSounds");
        cuesSwitch.Toggled += (_, _) => SetPresenceSounds(cuesSwitch.IsOn);
        var tabs = Tabs("AudioSections", T("声音选项", "Audio options"));
        var devicesTab = Identify(new SelectorBarItem { Text = T("设备与试音", "Devices & test") }, "DevicesTab");
        var playbackTab = Identify(new SelectorBarItem { Text = T("播放与提示音", "Playback & alerts") }, "PlaybackTab");
        var processTab = Identify(new SelectorBarItem { Text = T("声音处理", "Processing") }, "ProcessTab");
        tabs.Items.Add(devicesTab);
        tabs.Items.Add(playbackTab);
        tabs.Items.Add(processTab);
        tabs.SelectedItem = devicesTab;
        var tabNames = new[] { devicesTab.Text, playbackTab.Text, processTab.Text };
        var shortNames = new[] { T("设备", "Devices"), T("播放", "Playback"), T("处理", "Effects") };
        void FitTabs(object sender, SizeChangedEventArgs args)
        {
            var compact = args.NewSize.Width < (english ? 370 : 292) * systemUI.TextScaleFactor;
            for (int i = 0; i < tabs.Items.Count; i++)
            {
                tabs.Items[i].Text = compact ? shortNames[i] : tabNames[i];
                if (compact) Label(tabs.Items[i], tabNames[i]);
            }
        }

        Grid Picker(ComboBox choice, string icon, Tone tone, TextBlock? status = null)
        {
            var label = (string)choice.Header;
            choice.Header = null;
            Label(choice, label);
            var heading = Heading(label, 16);
            var field = Stack(status == null ? heading : Line(status, heading), choice);
            field.Spacing = 5;
            return Line(field, Tile(icon, tone));
        }
        Grid Preference(ToggleSwitch toggle, string hint = "")
        {
            var name = (string)toggle.Header;
            toggle.Header = toggle.OnContent = toggle.OffContent = null;
            toggle.MinWidth = 0;
            AutomationProperties.SetHelpText(toggle, hint);
            return Line(Caption(name, hint, 14), trailing: toggle);
        }
        var micVolume = Volume("MicrophoneVolume", T("麦克风音量", "Microphone volume"), audio.InputGain,
            v => { audio.InputGain = v; DesktopStorage.Set("gain", v); }, v => v switch
            {
                0 => T("别人听不到你。要停止采集，请将麦克风静音。", "Others can't hear you. Mute the mic to stop capture."),
                > 100 => T("已放大你的声音。如果听到破音或明显的底噪，请调低音量。", "Your voice is boosted. Lower the volume if you hear distortion or noise."),
                _ => T("100% 为原音量，向右拖动可以放大你的声音。", "100% keeps your voice unchanged. Move right to boost it.")
            });
        var devices = Stack(Picker(input, "\uE720", Tone.Mint, currentInput),
            Picker(output, "\uE767", Tone.Blue, currentOutput), routeNote, Rule(), micVolume);
        var meterPanel = Stack(Line(level, Glyph("\uE9D9", 15)), levelBar);
        meterPanel.Spacing = 4;
        var monitor = Inset(test, meterPanel);
        test.GotFocus += (_, _) => monitor.StartBringIntoView();
        monitor.SizeChanged += (_, _) =>
        {
            if (audio.IsTesting(owner)) monitor.StartBringIntoView();
        };
        var outputVolume = Volume("PlaybackVolume", T("Chirp 播放音量", "Chirp playback volume"), audio.Master,
            v => { audio.Master = v; if (v == 0) StopCues(); DesktopStorage.Set("volume", v); }, v => v switch
            {
                0 => T("你将听不到通话、麦克风试听和提示音。", "Calls, microphone tests and alerts are silent."),
                > 100 => T("超过 100% 时只放大通话和试听，提示音保持原音量。", "Above 100%, only calls and microphone tests get louder. Alerts stay at 100%."),
                _ => T("只调节 Chirp 的声音，不改变 Windows 系统音量。", "Adjusts Chirp only. Windows volume stays the same.")
            });
        var listenRow = Preference(listen);
        var playback = Stack(outputVolume, listenRow, listenNote, resume, Rule(), Heading(T("房间提示音", "Room alerts"), 16),
            Preference(cuesSwitch));
        var activationRow = Preference(activate, T("说话达到设定音量时才传出声音。等待时仍在采集，要停止采集请静音。",
            "Your voice is sent when it reaches the threshold. The microphone stays active while waiting. Mute to stop capture."));
        var effects = Stack(Picker(preset, "\uE9E9", Tone.Iris), processing, gainSettings, Rule(), activationRow, threshold);
        var sectionPanel = Stack(devices, monitor, playback, effects);
        sectionPanel.SizeChanged += FitTabs;
        void UpdateMonitor()
        {
            // Never hide the stop button while a local recording is running.
            var ownsTest = audio.OwnsTest(owner);
            var recording = audio.IsTesting(owner);
            var showTest = call == null && (tabs.SelectedItem == devicesTab || ownsTest);
            var showMeter = audio.HasInput && (tabs.SelectedItem != playbackTab || recording);
            test.Visibility = Visible(showTest);
            meterPanel.Visibility = Visible(showMeter);
            monitor.Visibility = Visible(showTest || showMeter);
            var followStart = recording && start.FocusState == FocusState.Keyboard;
            start.Visibility = Visible(!ownsTest);
            play.Visibility = Visible(recording);
            stop.Visibility = Visible(ownsTest);
            play.IsEnabled = hasSpeakers && audio.HasClip(owner);
            if (followStart) (play.IsEnabled ? play : stop).Focus(FocusState.Keyboard);
            if (showMeter)
            {
                var state = audio.Activation && !audio.GateOpen ? T("等待声音超过阈值", "Waiting for voice") : T("正在采集", "Microphone active");
                var db = audio.Level;
                level.Text = $"{state}  ·  {db:F0} dBFS";
                meter.Value = Math.Clamp(db, -80, 0);
            }
            if (!showTest) return;
            var seconds = (audio.TestRemaining(owner) + 999) / 1000;
            explanation.Text = recording ? T($"正在录音 · 剩余 {seconds} 秒", $"Recording · {seconds}s left") :
                ownsTest ? T("正在试听", "Playing sample") :
                !hasMic ? T("请连接麦克风后再测试。", "Connect a microphone to start a test.") :
                !hasSpeakers ? T("未连接播放设备，只能查看麦克风电平。", "Connect speakers to hear your test. You can still check the input level.") :
                audio.Master == 0 ? T("试听前，请在「播放与提示音」调高播放音量。", "Turn up Chirp volume in Playback to hear your test.") :
                T("说几句话，10 秒内点「停止并试听」。\n回听最后 3 秒，录音不会上传或保存。",
                    "Choose Stop and play within 10 seconds to hear the last 3. Nothing is saved or uploaded.");
        }
        void SelectSection()
        {
            devices.Visibility = Visible(tabs.SelectedItem == devicesTab);
            effects.Visibility = Visible(tabs.SelectedItem == processTab);
            playback.Visibility = Visible(tabs.SelectedItem == playbackTab);
            UpdateMonitor();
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
            input.IsEnabled = changes && inputs.Count > 0;
            output.IsEnabled = changes && outputs.Count > 0;
            preset.IsEnabled = changes;
            bool interrupted = routeSuspended || call.Bool("interrupted");
            listenRow.Visibility = listenNote.Visibility = Visible(call.Bool("formal"));
            listen.IsEnabled = !changingListening && !interrupted;
            listenNote.Text = interrupted ? T("声音已暂停，恢复后麦克风会保持静音。", "Audio is paused. Your mic will stay muted when audio resumes.") :
                MicLive && !audio.Listen ? T("已停止收听，麦克风仍然开启。", "Listening is off. Your microphone is still on.") :
                T("收听开关只影响本机播放。", "Listening only controls playback on this PC.");
            resume.Visibility = Visible(interrupted && call.Bool("formal"));
            resume.IsEnabled = !resumingAudio;
            if (call != null && !changingListening && listen.IsOn != audio.Listen) listen.IsOn = audio.Listen;
            UpdateMonitor();
            start.IsEnabled = changes && hasMic && !audio.HasInput && call == null;
            var mode = audio.Preset switch
            {
                0 => T("Windows 处理通话声音后，Chirp 再用 RNNoise 降噪。", "Chirp applies RNNoise after Windows communications processing."),
                AudioService.SoftwarePreset when audio.AdaptiveGainDb == 0 => T("软件回声消除和 RNNoise 降噪已选，自动放大已关闭。", "Software echo cancellation and RNNoise selected. Automatic boost is off."),
                AudioService.SoftwarePreset => T("软件消除扬声器回声，自动调整轻声的音量。RNNoise 抑制环境噪声。", "Software removes speaker echo and adjusts soft voices. RNNoise suppresses background noise."),
                _ => T("由 Windows 处理通话声音，效果取决于设备和驱动。", "Windows handles voice processing. Results depend on your device and driver.")
            };
            processing.Text = !audio.HasInput ? mode : (audio.ProcessingConfirmed ?
                T("已处理麦克风采样。", "Microphone samples processed. ") :
                T("等待采样确认。", "Waiting for a microphone sample. ")) + mode;
        }
        timer.Tick += (_, _) => Update();
        try
        {
            RoutesChanged += Reload;
            Update();
            timer.Start();
            await Dialogs.Show(Dialogs.Box(XamlRoot, T("声音与麦克风", "Sound and microphone"), sectionPanel,
                T("完成", "Done"), minWidth: 498, tabs: tabs, preferredHeight: 468));
            if (audio.Threshold != originalThreshold)
                protocol?.Notify("logs", new { action = "voiceThreshold" });
        }
        finally { RoutesChanged -= Reload; timer.Stop(); ApplyGain(); audio.EndTest(owner); }
    }
    private (StackPanel View, Action<JsonNode> Refresh) MemberAudio(string id, Func<JsonNode?> peer)
    {
        var volume = Range(T("我听到的音量", "Volume on this PC"), (int)audio.PeerVolume(id), value =>
        {
            if (peer() != null) audio.SetPeerVolume(id, value);
        }, out var level, 5);
        Identify(level, "PeerVolume");
        var quiet = Identify(new Button { Style = Design("ChirpButton") }, "PeerMute");
        var reset = Identify(QuietButton(T("恢复 100%", "Reset to 100%"), () =>
        {
            if (peer() != null) level.Value = 100;
            return Task.CompletedTask;
        }, glyph: "\uE777"), "ResetPeerVolume");
        var controls = Row(quiet, reset);
        void UpdateMute()
        {
            var previous = audio.RestoreVolume(id);
            reset.Visibility = Visible(level.Value != 0 || previous != 100);
            reset.IsEnabled = level.Value != 100;
            quiet.Content = level.Value == 0 ?
                T($"取消静音（{previous}%）", $"Unmute ({previous}%)") : T("仅将此人静音", "Mute this member");
        }
        UpdateMute();
        level.ValueChanged += (_, _) => UpdateMute();
        quiet.Click += (_, _) =>
        {
            if (peer() != null) level.Value = level.Value == 0 ? audio.RestoreVolume(id) : 0;
        };
        var track = Text("", 13, "ChirpHeading");
        var network = Identify(Text("", 13), "PeerNetwork");
        var verified = Secondary("", 12);
        var retry = Identify(ActionButton(T("重试接收语音", "Retry receiving audio"), async () =>
        {
            if (peer() != null) await RetryReception(id);
        }, glyph: "\uE72C"), "RetryPeerAudio");
        var details = Identify(Stack(track, network, verified), "PeerReception");
        details.Spacing = 8;
        ToolTipService.SetToolTip(details, T("收听开关仅表示意愿。最近通过验证的语音帧不能证明对方听到了声音。",
            "Listening shows intent. A verified frame does not prove the other member heard audio."));
        var mixer = Stack(volume, controls);
        mixer.Spacing = 4;
        var audioControls = new Border { Style = Design("ChirpInset"), Child = mixer };
        var diagnostics = DetailSection(T("语音连接详情", "Audio connection"), "\uE701", details, "PeerConnection");
        var view = Stack(audioControls, retry, diagnostics);
        void Refresh(JsonNode current)
        {
            var now = AudioService.Now;
            var d = Reception(current);
            retry.Visibility = Visible(CallReception.Delayed(d, level.Value) && MediaOpen);
            retry.IsEnabled = !retryingAudio;
            network.Visibility = verified.Visibility = Visible(d != null);
            if (d is null)
            {
                track.Text = !audio.Listen ? T("本机已暂停收听", "Listening paused on this PC") :
                    T("暂无语音接收数据", "No audio reception data yet");
                network.Text = verified.Text = "";
                return;
            }
            var state = !d.Bool("published") ? T("未发布语音", "No published audio") :
                CallReception.Delayed(d, level.Value) ? T("语音接收延迟", "Audio delayed") :
                !d.Bool("subscribed") ? T("等待接收语音", "Waiting for audio") :
                d.Bool("muted") ? T("语音已静音", "Audio muted") : T("语音已连接", "Audio connected");
            var at = d.Num("verifiedAt");
            var seconds = Math.Max(0, now - at) / 1000;
            verified.Text = at <= 0 || at > now ? T("本轮还未收到已验证的语音", "No verified audio in this round yet") :
                seconds == 0 ? T("刚刚收到已验证的语音", "Verified audio received just now") :
                T($"上次收到已验证的语音 · {seconds} 秒前", $"Last verified audio · {seconds} s ago");
            bool fresh = CallReception.Fresh(d.Num("measuredAt"), now);
            string jitter = DesktopText.Milliseconds(fresh ? d["jitter"] : null, DisplayCulture);
            string rtt = DesktopText.Milliseconds(fresh ? d["rtt"] : null, DisplayCulture);
            string lost = fresh ? d["lost"]?.ToString() ?? "—" : "—";
            string quality = d.Str("quality") switch
            {
                "EXCELLENT" => T("很好", "Excellent"), "GOOD" => T("良好", "Good"),
                "POOR" => T("较差", "Poor"), "LOST" => T("连接丢失", "Lost"), _ => "—"
            };
            track.Text = state + T($" · 质量 {quality}", $" · Quality {quality}");
            network.Text = T($"往返延迟 {rtt}    抖动 {jitter}\n收包 {d.Num("packets")}    丢包 {lost}    拒绝 {d.Num("rejected")}",
                $"Round trip {rtt}    Jitter {jitter}\nPackets {d.Num("packets")}    Lost {lost}    Rejected {d.Num("rejected")}");
        }
        return (view, Refresh);
    }
}
