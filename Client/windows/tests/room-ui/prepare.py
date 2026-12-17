"""Create an isolated unpackaged WinUI test project. Never edit the live project."""
from pathlib import Path
import re
import shutil
import sys
import tempfile

tests = Path(__file__).resolve().parent
windows = tests.parents[1]
root = windows.parents[1]
sounds = "--sounds" in sys.argv
parent = root / ".build" / ("p10" if sounds else "p09" if "--microphone" in sys.argv else "p08")
parent.mkdir(parents=True, exist_ok=True)
work = Path(tempfile.mkdtemp(prefix="ui-", dir=parent))
app = work / "Chirp"
shutil.copytree(windows / "Chirp", app, ignore=shutil.ignore_patterns("bin", "obj", ".vs"))
shutil.copy(windows / "Directory.Packages.props", work)
shutil.copy(tests / "Fixture.cs.in", app / "Fixture.cs")
shutil.copy(tests / "Microphone.cs.in", app / "Microphone.cs")
shutil.copy(tests / "Sounds.cs.in", app / "Sounds.cs")


def edit(file, replacements):
    source = (app / file).read_text(encoding="utf-8")
    for start, end, text in replacements:
        i = source.index(start)
        j = source.index(end, i + len(start)) if end else i + len(start)
        source = source[:i] + text + source[j:]
    (app / file).write_text(source, encoding="utf-8")


project = (app / "Chirp.csproj").read_text(encoding="utf-8")
project = project[:project.index('  <Target Name="BuildChirpProtocol"')] + "</Project>\n"
for shared in ("apple", "VoiceFiles"):
    project = project.replace(f"..\\..\\{shared}\\", str(windows.parent / shared) + "\\")
project = re.sub(r'    <Content Include="\$\(NativeOutput\).*?\n', "", project)
# The fixture replaces the hardware endpoints but exercises the default capture processors.
for library in ("chirp_windows_audio.dll", "Chirp.RNNoise.dll"):
    dll = root / ".build" / "winui-native" / library
    if not dll.is_file():
        raise FileNotFoundError(f"Build the Windows client first to provide {dll}")
    shutil.copy(dll, app)
    project = project.replace("</Project>", f'  <ItemGroup><Content Include="{library}" CopyToOutputDirectory="PreserveNewest" /></ItemGroup>\n</Project>')
(app / "Chirp.csproj").write_text(project, encoding="utf-8")
edit("App.xaml.cs", [('FindOrRegisterForKey("Chirp.RoomSecurityV1")', None,
                     f'FindOrRegisterForKey("Chirp.Test.{work.name}")')])
edit("MainPage.xaml.cs", [
    ("            await Run(Start);", None, "            FixtureStart();"),
    ('        var reply = await (protocol ??', '        RequireSession(owner);',
     '        var reply = await FixtureRpc(op, args);\n')
])
edit("DesktopStorage.cs", [
    ("    private static object? GetValue", "    private static readonly Dictionary",
     """    private static string TestValue(string key) =>
        Path.Combine(Environment.GetEnvironmentVariable("CHIRP_ROOM_TEST")!, key + ".pref");
    private static object? GetValue(string key) =>
        File.Exists(TestValue(key)) ? int.Parse(File.ReadAllText(TestValue(key))) : null;
    private static void PutValue(string key, int value) => File.WriteAllText(TestValue(key), value.ToString());
""")
])
# Keep Renew, StartInput, the actual PCM -> Opus callback, failure handling
# and StopCapture. The disposable project has no physical audio endpoints.
edit("AudioService.cs", [
    ("internal sealed class AudioService", None, "internal sealed partial class AudioService"),
    ("    internal static string ActiveId", "    internal void SetAdaptiveGain",
     '    internal static string ActiveId(bool capture, string id) => capture ? (id == "" ? "mic" : id) : id;\n'),
    ("    internal bool InputAvailable", "    internal bool InputFaulted",
     '    internal bool InputAvailable(string expected) => !Denied && expected != "" && ActiveId(true, InputId) == expected;\n'),
    ("internal bool Playing {", "    internal void OpenOutput", "internal bool Playing => true;\n"),
    ("    private void EnsureOutput()", "    internal void Play(string identity",
     '    private void EnsureOutput() { if (FailOutput) { OutputFailed?.Invoke(entry); throw new IOException(); } }\n'),
    ("                captureDevice = Device(true,", "            }\n            if (!probe",
     '                input = new FixtureRecorder();\n'),
])
audio = app / "AudioService.cs"
audio.write_text(audio.read_text(encoding="utf-8").replace("WasapiRecorder", "FixtureRecorder"), encoding="utf-8")
edit("DesktopAudio.cs", [
    ('private static void StopMicrophone(string entry)', '\n',
     'private void StopMicrophone(string entry) => FixtureStop(entry);'),
    ('protocol?.Voice(group, packet, level);', None, 'FixtureVoice(group, packet);'),
    ('client?.Notify("securityAudioAck", change.Ack(outcome));', None,
     'soundReceipts.Enqueue((change.Id, outcome, AudioService.Now));'),
])
edit("DesktopAudio.cs", [
    ("        cues.Add((null,", "    private readonly List<(bool? Joined",
     "        fixtureCues++;\n    }\n\n"),
    ("        if (DesktopStorage.GetInt(\"sounds\"", "    private async Task PlayCues", "    }\n"),
] if not sounds else [
    ("        cues.Add((null,", None, "        fixtureCues++;\n        cues.Add((null,"),
    ("await audio.PlayCue(joined, english);", None,
     "if (joined.HasValue) presencePlays++; else invitePlays++;\n                    await audio.PlayCue(joined, english);"),
])
# Count balloon requests at the shell boundary, even if their caller changes.
edit("SystemTray.cs", [
    ('[DllImport("shell32.dll", CharSet = CharSet.Unicode)] private static extern bool Shell_NotifyIcon(', None,
     '[DllImport("shell32.dll", EntryPoint = "Shell_NotifyIcon", CharSet = CharSet.Unicode)] private static extern bool RealNotifyIcon(')
])
if sys.argv[1:] == ["--contrast"]:
    # Exercise the app's contrast dictionary without changing the Windows user profile.
    xaml = (app / "App.xaml").read_text(encoding="utf-8")
    high = xaml.split('<ResourceDictionary x:Key="HighContrast">')[1].split("</ResourceDictionary>")[0]
    for role, color in {"Window": "000000", "WindowText": "FFFFFF", "Highlight": "00FFFF",
                        "HighlightText": "000000"}.items():
        high = high.replace("{ThemeResource SystemColor" + role + "Color}", "#" + color)
    edit("App.xaml", [('<ResourceDictionary x:Key="Dark">', "</ResourceDictionary>",
                       '<ResourceDictionary x:Key="Dark">' + high)])
elif sys.argv[1:] not in ([], ["--microphone"], ["--sounds"]):
    raise ValueError("Unexpected fixture options")
print(work)
