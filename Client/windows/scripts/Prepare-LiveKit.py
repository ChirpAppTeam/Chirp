"""Build a private SDK overlay. Never edit the module cache or the server's go.mod."""
from pathlib import Path
import json
import shutil
import stat
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[3]
MODULE = "github.com/livekit/server-sdk-go/v2"


def run(*args):
    return subprocess.check_output(["go", *args], cwd=ROOT, encoding="utf-8")


def prepare(modfile):
    modfile = modfile.resolve()
    dest = modfile.parent
    if dest == ROOT or modfile.name != 'windows.mod':
        raise ValueError("expected an isolated windows.mod")
    dest.mkdir(parents=True, exist_ok=True)
    sdk = json.loads(run("list", "-m", "-json", MODULE))
    if sdk["Version"] != "v2.20.1" or "Replace" in sdk:
        raise ValueError("review the transport adapter before changing the LiveKit pin")
    if "Dir" not in sdk:
        run("mod", "download", MODULE)
        sdk = json.loads(run("list", "-m", "-json", MODULE))
    source = Path(sdk["Dir"])
    target = dest / ("livekit-" + sdk["Version"])
    for item in source.rglob("*"):
        if not item.is_file():
            continue
        path = item.relative_to(source)
        out = target / path
        out.parent.mkdir(parents=True, exist_ok=True)
        data = item.read_bytes()
        if str(path) in ("engine.go", "transport.go", "localparticipant.go"):
            data = patch(str(path), data.decode()).encode()
        if out.exists():
            if out.read_bytes() == data:
                continue
            out.chmod(stat.S_IREAD | stat.S_IWRITE)
        out.write_bytes(data)
    for ext in (".mod", ".sum"):
        shutil.copyfile(ROOT / ("go" + ext), modfile.with_suffix(ext))
    run("mod", "edit", "-modfile=" + str(modfile), "-replace=" + MODULE + "=" + target.as_posix())


def patch(name, source):
    def change(anchor, new):
        nonlocal source
        if source.count(anchor) != 1:
            raise ValueError(f"review {name} around {anchor!r}")
        source = source.replace(anchor, new)

    if name == "engine.go":
        # The audio-only SFU rejects video m-lines without a MID. Pion then
        # cannot create the follow-up offer that binds the microphone.
        change("initialMediaSectionsVideo = 3", "initialMediaSectionsVideo = 0")
        change("type RTCEngine struct {", """type RTCEngine struct {
    chirpLifetime context.Context
    chirpDone <-chan struct{}
    chirpSignal signalling.SignalTransport
    chirpEnded func()
""")
        source += """
// Installed once on a fresh room, before Join recreates the transport.
func (r *Room) ChirpTransport(ctx context.Context, s signalling.SignalTransport, ended func()) signalling.SignalHandler {
    r.engine.chirpLifetime, r.engine.chirpDone = ctx, ctx.Done()
    r.engine.chirpSignal, r.engine.chirpEnded = s, ended
    return r.engine.signalHandler
}
"""
        change("e.signalTransport = signalling.NewSignalTransportWebSocket(", """if e.chirpSignal != nil {
        e.signalTransport = e.chirpSignal
        return
    }
    e.signalTransport = signalling.NewSignalTransportWebSocket(""")
        change("req, err := e.signalling.HTTPRequestForValidate(", """if e.chirpSignal != nil { return ErrCannotConnectSignal }
    req, err := e.signalling.HTTPRequestForValidate(""")
        change("// requestRecovery applies", """if e.chirpSignal != nil {
        e.chirpEnded()
        return
    }
    // requestRecovery applies""")
        change("configuration := e.makeRTCConfiguration(iceServers, clientConfig)",
               """if e.chirpSignal != nil { iceServers, clientConfig = nil, nil }
    configuration := e.makeRTCConfiguration(iceServers, clientConfig)""")
        change("return waitUntilConnected(context.Background(), timeout, func() bool {", """ctx := e.chirpLifetime
    if ctx == nil { ctx = context.Background() }
    return waitUntilConnected(ctx, timeout, func() bool {""")
    elif name == "localparticipant.go":
        # PublishTrack waits without a Context. The admission can end before
        # the server confirms publication. Do not block cleanup for 10s.
        anchor = "case pubRes = <-pubChan:"
        if source.count(anchor) != 2:
            raise ValueError("review publication acknowledgement")
        source = source.replace(anchor, """case <-p.engine.chirpDone:
        return nil, ErrNoPeerConnection
    case pubRes = <-pubChan:
        if pubRes == nil || pubRes.Track == nil { return nil, ErrNoPeerConnection }""")
    else:
        change("se := webrtc.SettingEngine{}", """if err := webrtc.ConfigureStatsInterceptor(i); err != nil {
        return nil, err
    }
    se := webrtc.SettingEngine{}
    se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeUDP6})""")
    return "// Modified by Chirp for V6 admission-bound media transport.\n" + source


if __name__ == "__main__":
    prepare(Path(sys.argv[1]))
