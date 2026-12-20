# Dot-sourced by Test-RoomUI.ps1 -Microphone after launching the isolated copy.
function Test-MicStep([string]$mode, [string]$pattern='*') {
    Invoke-Scenario "mic-$mode"
    for ($i=0; $i -lt 12 -and $status -notlike "*$pattern*"; $i++) { Invoke-Scenario mic-read }
    if ($status -notlike "*$pattern*") { throw "$mode expected $pattern, got $status" }
    Write-Output "$mode $status"
}
function Start-MicJoin {
    Wait-Element JoinRoom
    Invoke-Control JoinRoom
    Test-MicStep read 'held=preflight-'
    Test-MicStep reply 'held=enter-'
}
function Start-MicSwitch([string]$room) {
    Invoke-Scenario lobby
    Wait-Element "Room_$room"
    Invoke-Ui click "Room_$room" --right | Out-Null
    Wait-Element "EnterRoom_$room"
    Invoke-Control "EnterRoom_$room"
    Test-MicStep read "held=preflight- room=$room-*choice=True"
    Test-MicStep reply
    Wait-Element PrimaryButton
    Assert-Absent ConfirmJoinMic
    Assert-Absent DialogMute
}
function Test-MicMuted {
    Test-MicStep pulse 'intent=False input=False permit=False live=False'
}
function Open-TestMic {
    Invoke-Ui wait-for MicButton -p IsEnabled --value True -t 2500 | Out-Null
    Invoke-Ui focus MicButton | Out-Null
    Invoke-Control MicButton
    Test-MicStep read 'held=mute-*input=False permit=False live=False'
    Test-MicStep open 'input=False permit=False live=False'
    Test-MicStep reply 'live=True*ui=静音'
}

Test-MicStep init 'entry=-'
Save-Evidence microphone-default
Assert-Absent JoinMic
Invoke-Control JoinRoom
Test-MicStep read 'held=preflight-*choice=True'
Wait-Element CancelEntry
Assert-Absent MuteEntry
Test-MicStep reply 'held=enter-*choice=True'
Assert-Absent MuteEntry
Test-MicStep waiting 'entry=- target=E1-'
Test-MicStep reply 'entry=E1-*intent=True'
Wait-Element LeaveButton
Assert-Absent MuteWaiting
Assert-Absent MicButton
Test-MicStep delay 'intent=True input=False permit=False live=False*ui=取消开麦'
Invoke-Control MicButton
Test-MicStep read 'intent=False*stop=E1-'
Test-MicStep ready 'live=False starts=0 frames=0 opens=0'
Test-MicMuted
Test-MicStep left 'entry=-'
Write-Output 'PASS no mic control during admission, room button cancels before the first permit'

Start-MicJoin
Test-MicStep ready 'entry=-*starts=0 frames=0 opens=0'
Invoke-Control CancelEntry
Test-MicStep read 'choice=False*opens=0 cancels=1*stop=E2-'
Test-MicStep reply 'entry=-*leaves=1'
Test-MicStep ready 'entry=-*opens=0'
Start-MicJoin
Test-MicStep reply 'entry=-*choice=True'
Test-MicStep sleep 'choice=False*stop=E3-'
Test-MicStep wake
Test-MicStep waiting 'entry=E3-'
Test-MicStep ready 'starts=0 frames=0 opens=0'
Test-MicStep left 'entry=-'
Start-MicJoin
Test-MicStep device 'held=enter-*choice=False'
Test-MicStep reply
Test-MicStep ready 'entry=E4-*starts=0 frames=0 opens=0'
Test-MicStep left 'entry=-'
Invoke-Scenario dismiss
Write-Output 'PASS cancellation releases only the late receipt, device change during enter and sleep before snapshot'

Start-MicJoin
Test-MicStep stale 'entry=-'
Test-MicStep reply 'entry=-'
Test-MicStep waiting 'entry=E5-*intent=True input=False permit=False'
Wait-Element LeaveButton
# UIA invoke alone can leave the window in the background. A first unmute
# requires the real test window to be in the foreground.
Invoke-Ui focus LeaveButton | Out-Null
Test-MicStep delay 'starts=0 frames=0 opens=0'
Test-MicStep media 'starts=0 frames=0 opens=0'
Test-MicStep ready 'held=mute-*starts=0 frames=0 opens=1*ui=取消开麦'
Test-MicStep open 'starts=0 frames=0 opens=1'
Invoke-Control MicButton
Test-MicStep reply 'intent=False input=False permit=False live=False*stop=E5-'
Test-MicStep open 'live=False starts=0 frames=0 opens=1'
Test-MicStep forced
Test-MicStep ready
Test-MicStep left 'entry=-'
Write-Output 'PASS foreign entry, delayed permit, missing media, mute during unmute RPC, stale success'

Invoke-Ui click Room_test --double | Out-Null
Test-MicStep read 'held=preflight-*choice=True'
Test-MicStep reply 'held=enter-'
Test-MicStep waiting
Test-MicStep reply 'entry=E6-*intent=True input=False'
Test-MicStep ready 'held=mute-*starts=0 frames=0 opens=2'
Test-MicStep reply 'intent=True input=False permit=False live=False'
Test-MicStep open 'live=True starts=1 frames=0 opens=2*ui=静音'
Test-MicStep pulse 'live=True starts=1 frames=1 opens=2'
Test-MicStep ready 'live=True starts=1 frames=1 opens=2'
Test-MicStep add 'live=True starts=1 frames=1 opens=2'
Test-MicStep rotate 'intent=True input=True permit=True live=True starts=1 frames=1 opens=2'
Test-MicStep pulse 'live=True starts=1 frames=2 opens=2'
Test-MicStep rotateNoGrant 'intent=True input=True permit=False live=False'
Test-MicStep pulse 'frames=2 opens=2'
Test-MicStep ready 'live=True starts=1'
Test-MicStep pulse 'frames=3 opens=2'
Test-MicStep save
Test-MicStep retire 'intent=True input=False permit=False live=False*ui=取消开麦'
Test-MicStep late 'starts=1 frames=3'
Test-MicStep delay 'input=False permit=False live=False'
Test-MicStep media 'input=False permit=False live=False'
Test-MicStep rebuild 'live=True starts=2 frames=3 opens=2'
Test-MicStep late 'live=True starts=2 frames=3 opens=2'
Test-MicStep pulse 'live=True starts=2 frames=4 opens=2'
Test-MicStep retire
Invoke-Control MicButton
Test-MicStep rebuild 'intent=False input=False permit=False live=False starts=2 frames=4 opens=2'
Write-Output 'PASS double click, exactly one unmute, PCM to Opus, addition, receive grace, rebuild, delayed callbacks and mute during retirement'

Open-TestMic
Start-MicSwitch other
Save-Evidence microphone-switch
Invoke-Control PrimaryButton
Test-MicStep read 'held=enter-*choice=True*live=True'
Test-MicStep DENIED 'entry=E6-*live=True'
Invoke-Scenario dismiss
Start-MicSwitch other
Invoke-Control PrimaryButton
Test-MicStep read 'held=enter-*choice=True*live=True'
Assert-Absent MuteEntry
Test-MicStep left 'entry=-*choice=True'
Test-MicStep ROOM_RELEASE_UNCONFIRMED 'entry=-*input=False permit=False live=False'
Invoke-Scenario dismiss
Write-Output 'PASS right-click switch target, failed second preflight keeps original mic, unconfirmed release'

if (Test-Path -LiteralPath "$work/micOnJoin.pref") { throw 'Unexpected mic preference write' }
[IO.File]::WriteAllText("$work/micOnJoin.pref", '0')
$previous = Get-Process -Id $launch.ProcessId
Invoke-Scenario stop
if (!$previous.WaitForExit(5000)) { throw 'Fixture did not close' }
$launched = $false
Invoke-WinAppChecked ui yield | Out-Null
Start-RoomFixture
Test-MicStep init 'entry=-*starts=0 frames=0 opens=0'
Start-MicJoin
Test-MicStep read 'held=enter-*choice=True'
Test-MicStep reply
Test-MicStep ready 'held=mute-*opens=1'
Test-MicStep open
Test-MicStep reply 'live=True*ui=静音'
Write-Output 'PASS old preference ignored after restart, default unmute runs once'
Start-MicSwitch other
Invoke-Control PrimaryButton
Test-MicStep read 'held=enter-*choice=True*live=True'
Test-MicStep left 'entry=-*choice=True'
Test-MicStep reply
Test-MicStep waiting 'intent=True'
Test-MicStep sleep 'intent=False'
Test-MicStep wake
Test-MicStep ready 'intent=False input=False permit=False live=False*opens=1'
Test-MicStep left 'entry=-'
Write-Output 'PASS switching retains the default until a protective interruption while waiting'

foreach ($failure in 'deny','missing','broken') {
    Start-MicJoin
    Test-MicStep reply
    Test-MicStep $failure
    Test-MicStep ready
    if ($failure -eq 'broken') {
        Test-MicStep open
        Test-MicStep reply
    }
    Test-MicMuted
    Test-MicStep read 'frames=0*playback=True'
    Wait-Element OpenMicrophoneSettings
    Test-MicStep repair
    Test-MicStep ready 'intent=False input=False permit=False live=False'
    Open-TestMic
    Test-MicStep left 'entry=-'
    Invoke-Scenario dismiss
}
Write-Output 'PASS access denied, missing input and failed recorder stay muted until manual retry'

Start-MicJoin
Test-MicStep ready
Test-MicStep reply 'held=mute-*input=False'
Test-MicStep forced 'intent=False'
Test-MicStep reply
Test-MicMuted
foreach ($action in 'failure','forced','sleep','tray','race','device','staleControls') {
    Test-MicStep ready
    Open-TestMic
    Test-MicStep $action 'intent=False'
    if ($action -eq 'sleep') { Test-MicStep wake }
    Test-MicStep ready
    Test-MicMuted
    Invoke-Scenario dismiss
}
Write-Output 'PASS stale renewal, local deafen before snapshot, listening recovery, revoked access and late callback'
Test-MicStep ready
Open-TestMic
Test-MicStep retire 'intent=True input=False permit=False live=False'
Test-MicStep deny
Test-MicStep rebuild 'intent=False input=False permit=False live=False'
Test-MicStep repair
Test-MicStep ready 'intent=False input=False permit=False live=False'
Invoke-Scenario dismiss
Test-MicStep left 'entry=-'
Invoke-Control JoinRoom
Test-MicStep read 'held=preflight-'
Test-MicStep expired 'held=-*entry=-*choice= intent=False'
Invoke-Scenario dismiss
Start-MicJoin
Test-MicStep waiting
Test-MicStep foreign 'entry=-*choice= intent=False'
Test-MicStep ready 'entry=-*intent=False'
Invoke-Scenario dismiss
Invoke-Control JoinRoom
Test-MicStep read 'held=preflight-'
Invoke-Control CancelEntry
Test-MicStep read 'choice=False*cancels=1'
Test-MicStep reply 'held=-*entry=-*intent=False'
Start-MicJoin
Test-MicStep reply
Invoke-Control CancelEntry
Test-MicStep read 'entry=-*cancels=2 leaves=1'
Test-MicStep ready 'entry=-*intent=False'
Write-Output 'PASS expired preflight, foreign receipt, cancellation before preflight and after enter receipt'
Start-MicJoin
Test-MicStep reply
Test-MicStep waiting
Test-MicStep media 'intent=True input=False permit=False live=False*ui=取消开麦'
Invoke-Control MicButton
Test-MicStep ready 'entry=E*intent=False'
Test-MicStep add 'intent=False input=False permit=False live=False'
Test-MicStep rotate 'intent=False input=False permit=False live=False'
Test-MicStep retire 'intent=False input=False permit=False live=False'
Test-MicStep rebuild 'intent=False input=False permit=False live=False'
Test-MicStep sleep
Test-MicStep wake
Test-MicStep tray
Test-MicMuted
Test-MicStep ready
Invoke-Control MicButton
Test-MicStep read 'held=mute-'
Test-MicStep rotateNoGrant 'intent=False'
Test-MicStep reply 'input=False permit=False live=False'
Test-MicStep ready
Invoke-Control MicButton
Test-MicStep read 'held=mute-'
Test-MicStep open
Test-MicStep deny
Test-MicStep reply 'intent=False input=False permit=False live=False'
Test-MicStep repair
Test-MicStep ready 'intent=False input=False permit=False live=False'
Invoke-Scenario dismiss
Open-TestMic
Test-MicStep protect 'intent=False input=False permit=False live=False'
Test-MicStep unlock
Test-MicStep ready 'intent=False input=False permit=False live=False'
Write-Output 'PASS room mute before media, muted transitions, RPC crossing switch and permission loss, lock while live'
Invoke-Control MicButton
Test-MicStep read 'held=mute-'
Test-MicStep reconnect 'entry=-'
Test-MicStep reply
Test-MicStep open 'entry=-*intent=False input=False permit=False live=False'
Start-MicJoin
Test-MicStep reply
Test-MicStep waiting
Test-MicStep protect 'intent=False input=False permit=False live=False'
Test-MicStep ready 'intent=False input=False permit=False live=False'
Write-Output 'PASS forced mute, recorder failure, sleep, tray, device, stale login, protection while waiting'
