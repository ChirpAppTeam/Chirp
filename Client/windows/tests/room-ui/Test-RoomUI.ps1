# Local, unlocked Windows desktop. Uses only a disposable test project.
param([switch]$Contrast, [switch]$Microphone, [switch]$Sounds, [switch]$Security, [switch]$Platforms)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$before = $env:WINAPP_UI_WORKFLOW_ID
$oldTest = $env:CHIRP_ROOM_TEST
$env:WINAPP_UI_WORKFLOW_ID = [guid]::NewGuid().ToString('N')
$flags = @(if ($Contrast) { '--contrast' } elseif ($Microphone) { '--microphone' } elseif ($Sounds) { '--sounds' })
$work = python -X utf8 "$PSScriptRoot/prepare.py" @flags
if ($LASTEXITCODE) { throw 'Cannot prepare fixture' }
$env:CHIRP_ROOM_TEST = $work
$project = "$work/Chirp/Chirp.csproj"
$evidence = New-Item -ItemType Directory -Path "$work/evidence"
$answer = Join-Path $work answer
$hwnd = 0
$launched = $false

function Invoke-WinAppChecked {
    $out = & winapp @args
    if ($LASTEXITCODE) { throw "winapp $args failed. $out" }
    $out
}
function Invoke-Ui {
    Invoke-WinAppChecked ui @args -w $hwnd
}
function Invoke-Scenario([string]$mode) {
    if (Test-Path -LiteralPath $answer) { Remove-Item -LiteralPath $answer }
    [IO.File]::WriteAllText("$work/request", $mode)
    Move-Item -LiteralPath "$work/request" -Destination "$work/command"
    if ($mode -eq 'stop') { return }
    for ($i=0; $i -lt 80; $i++) {
        Start-Sleep -Milliseconds 75
        if (!(Test-Path -LiteralPath $answer)) { continue }
        $script:status = Get-Content -Raw -LiteralPath $answer
        if ($status -like 'ERROR*') { throw $status }
        if ($status) { return }
    }
    throw "No response to $mode"
}
function Wait-Element([string]$item,[string]$value='') {
    $options = @()
    if ($value) { $options = @('--value', $value, '--contains') }
    Invoke-Ui wait-for $item -t 3500 @options | Out-Null
}
function Assert-Absent([string]$item) {
    Invoke-Ui wait-for $item --gone -t 2000 | Out-Null
}
function Invoke-Control([string]$item) {
    Invoke-Ui invoke $item | Out-Null
}
function Close-MemberDetails {
    Invoke-Ui send-keys esc --via send-input | Out-Null
    Assert-Absent MemberDetails
}
function Invoke-MemberCheck([string]$id) {
    Invoke-Control "PeerDevice_$id"
    Wait-Element "CheckDevice_$id"
    Invoke-Control "CheckDevice_$id"
}
function Save-Evidence([string]$name) {
    $path = Join-Path $evidence "$name.png"
    Start-Sleep -Milliseconds 480
    Invoke-Ui screenshot --output $path | Out-Null
    if (!(Test-Path -LiteralPath $path) -or (Get-Item -LiteralPath $path).Length -lt 1000) { throw "Missing $name" }
}
function Test-Status([string]$expected, [string]$trayTip) {
    Invoke-Scenario read
    $counters, $tip = $status -split ' \| ', 2
    if ($counters -ne $expected -or ($trayTip -and $tip -cne $trayTip)) { throw "Unexpected fixture status $status" }
}
function Test-ReturnCall([string]$color, [string]$caption='返回房间') {
    Invoke-Ui wait-for ReturnCall -p Name --value $caption -t 2500 | Out-Null
    Invoke-Scenario "return$color"
}
function Test-RoomStatus([string]$caption) {
    Invoke-Ui wait-for RoomSecurity -p Name --value $caption -t 2500 | Out-Null
}
function Test-CheckButton([string]$member, [string]$caption, [string]$color) {
    Wait-Element "ProgressCheck_$member" $caption
    Invoke-Scenario "color-ProgressCheck_$member-$color"
}

function Start-RoomFixture {
    $script:launch = Invoke-WinAppChecked run $project -c Debug --arch x64 --no-build --devtools off --detach --json | ConvertFrom-Json
    if (!$launch.ProcessId -or $launch.ProcessScope -eq 'sandbox') { throw 'Missing local test PID' }
    $script:launched = $true
    for ($i=0; $i -lt 100 -and !(Test-Path $answer); $i++) { Start-Sleep -Milliseconds 100 }
    if (!(Test-Path $answer)) { throw 'Fixture not ready' }
    $main = Invoke-WinAppChecked ui list-windows -a $launch.ProcessId --json | ConvertFrom-Json |
        Where-Object { $_.title -eq 'Chirp' -and $_.processId -eq $launch.ProcessId } | Select-Object -First 1
    if (!$main.hwnd) { throw 'No test window' }
    $script:hwnd = $main.hwnd
    Wait-Element Room_test
}

try {
    Write-Output "Fixture $work"
    dotnet build $project -c Debug -p:Platform=x64
    if ($LASTEXITCODE) { throw 'Build failed' }
    Start-RoomFixture
    if ($Platforms) {
        Invoke-Scenario wide
        Invoke-Scenario limited
        Invoke-Scenario stage
        Wait-Element PeerDevice_C
        Invoke-Scenario message
        Wait-Element ChatDevices1
        Save-Evidence platforms
        Invoke-Scenario reception
        Invoke-Control PeerDevice_C
        Wait-Element PeerVolume
        Wait-Element CheckDevice_C
        Assert-Absent PeerNetwork
        Assert-Absent 'C-DEMO'
        $popup = Invoke-WinAppChecked ui list-windows -a $launch.ProcessId --json | ConvertFrom-Json |
            Where-Object { $_.processId -eq $launch.ProcessId -and $_.hwnd -ne $hwnd -and $_.ownerHwnd -eq $hwnd } |
            Select-Object -First 1
        if ($popup.hwnd) {
            Invoke-WinAppChecked ui screenshot -w $popup.hwnd --output "$evidence/member.png" | Out-Null
        } else { Save-Evidence member }
        Invoke-Ui set-value PeerVolume 65 | Out-Null
        Wait-Element '65%'
        Invoke-Control PeerMute
        Wait-Element PeerMute '65%'
        Invoke-Control PeerMute
        Wait-Element '65%'
        Invoke-Control ResetPeerVolume
        Wait-Element '100%'
        Invoke-Control PeerConnection
        Wait-Element PeerNetwork '1240'
        Invoke-Control MemberIdentity
        Wait-Element 'C-DEMO'
        Invoke-Control CheckDevice_C
        Wait-Element VerificationStep
        Invoke-Scenario compare
        Wait-Element PrivateLabel Robin
        Wait-Element Android
        Invoke-Ui wait-for ConfirmVerification -p IsEnabled --value True -t 2000 | Out-Null
        Invoke-Scenario mask
        Save-Evidence nickname
        Invoke-Ui set-value PrivateLabel ('文' * 81) | Out-Null
        Invoke-Ui wait-for ConfirmVerification -p IsEnabled --value False -t 2000 | Out-Null
        Invoke-Ui set-value PrivateLabel '可修改' | Out-Null
        Wait-Element PrivateLabel '可修改'
        Invoke-Ui wait-for ConfirmVerification -p IsEnabled --value True -t 2000 | Out-Null
        Invoke-Control MinimizeVerification
        Wait-Element ResumeVerification
        Invoke-Control ResumeVerification
        Wait-Element PrivateLabel '可修改'
        Invoke-Control CancelVerification
        Assert-Absent RoomVerification
        Invoke-Scenario invite
        Wait-Element ReviewInvitation
        Invoke-Control ReviewInvitation
        Wait-Element InvitationReview
        Save-Evidence invitation-review
        Invoke-Control VerificationDetails
        Wait-Element 'C-DEMO'
        Invoke-Control PrimaryButton
        Wait-Element VerificationStep
        Invoke-Scenario compare
        Wait-Element PrivateLabel Robin
        Invoke-Control ConfirmVerification
        Wait-Element VerificationStep '等待对方确认'
        Invoke-Scenario saved
        Assert-Absent VerificationStep
        Invoke-Scenario dismiss
        Invoke-Scenario multipleDevices
        Wait-Element FriendAccount_demo-c
        Invoke-Control FriendAccount_demo-c
        Wait-Element '指纹 14fc627a4029'
        Wait-Element '指纹 d2af4f489190'
        Wait-Element 'iOS'
        Save-Evidence devices
        Invoke-Control '编辑备注'
        Wait-Element EditPrivateLabel '小林'
        Invoke-Control CloseButton
        Invoke-Control ReturnCall
        Invoke-MemberCheck C
        Wait-Element VerificationStep
        Invoke-Scenario compare
        Wait-Element PrivateLabel '小林'
        Invoke-Control CancelVerification
        Invoke-Scenario dark
        Invoke-Scenario compact
        Invoke-Scenario limited
        Invoke-Scenario stage
        Invoke-MemberCheck C
        Wait-Element VerificationStep
        Invoke-Scenario compare
        Wait-Element PrivateLabel '小林'
        Invoke-Scenario mask
        Save-Evidence dark-verification
        Invoke-Scenario small
        Save-Evidence small-verification
        Invoke-Control MismatchVerification
        Assert-Absent VerificationStep
        [ordered]@{
            status = 'PASS'
            scenarios = @('member controls', 'collapsed diagnostics and identity', 'editable prefill', 'minimize and resume',
                'accept and confirm', 'grouped devices', 'account label', 'narrow English mismatch')
            screenshots = @(Get-ChildItem -LiteralPath $evidence -Filter '*.png' | Select-Object -ExpandProperty FullName)
        } | ConvertTo-Json | Set-Content -LiteralPath "$work/test-results.json"
        Write-Output 'PASS member details, editable prefill, resume, confirmation, mismatch and repeated device platforms'
        return
    }
    if ($Security) {
        Invoke-Scenario rotationMatrix
        Write-Output $status
        Invoke-Scenario allNew
        Test-RoomStatus '安全等级受限'
        Assert-Absent RoomSecurityAdvice
        Invoke-Control VerificationProgress
        Wait-Element VerificationCount '0/3'
        Wait-Element VerificationAdvice '核对安全码'
        Test-CheckButton B '发起核验' Blue
        Test-CheckButton C '发起核验' Blue
        Save-Evidence checks-new
        Invoke-Scenario invite
        Invoke-Scenario invite
        Test-CheckButton C '接受邀请' Yellow
        Test-CheckButton B '发起核验' Blue
        Save-Evidence checks-incoming
        Invoke-Scenario awaitReports
        Wait-Element ProgressLevel '正在确认核验状态'
        Test-CheckButton C '接受邀请' Yellow
        Assert-Absent ProgressCheck_B
        Invoke-Scenario allNew
        Invoke-Control ProgressCheck_C
        Wait-Element InvitationReview
        Wait-Element '邀请你核对设备'
        Invoke-Control VerificationDetails
        Wait-Element 'C-DEMO'
        Invoke-Control CloseButton
        Wait-Element ReviewInvitation
        Invoke-Scenario color-ReviewInvitation-Yellow
        Save-Evidence invitation
        Invoke-Scenario dismiss
        Assert-Absent ReviewInvitation
        Write-Output 'PASS three new members, live yellow invitation, review and dismissal'
        Invoke-Scenario limited
        Invoke-Control VerificationProgress
        Test-CheckButton C '发起核验' Blue
        Assert-Absent ProgressCheck_B
        Invoke-Scenario one
        Test-CheckButton C '重新发起核验' Gray
        Wait-Element PairState_C '等待对方核验'
        Save-Evidence checks-waiting
        Invoke-Scenario verified
        Wait-Element ProgressLevel '安全等级已就绪'
        Wait-Element VerificationCount '3/3'
        Assert-Absent ProgressCheck_B
        Assert-Absent ProgressCheck_C
        Save-Evidence checks-ready
        Invoke-Control VerifiedMembers
        Test-CheckButton B '重新发起核验' Gray
        Test-CheckButton C '重新发起核验' Gray
        Save-Evidence checks-expanded
        Invoke-Control ProgressCheck_C
        Wait-Element VerificationStep '等待对方接受邀请'
        Invoke-Control CancelVerification
        Assert-Absent VerificationStep
        Test-RoomStatus '安全等级已就绪'
        Save-Evidence room-ready
        Invoke-Control VerificationProgress
        Wait-Element VerifiedMembers
        Assert-Absent ProgressCheck_C
        Invoke-Scenario invite
        Test-CheckButton C '接受邀请' Yellow
        Assert-Absent ProgressCheck_B
        Invoke-Scenario dismiss
        Assert-Absent ProgressCheck_C
        Invoke-Control CloseButton
        Write-Output 'PASS one-sided checks, collapsed verified members, manual rechecks and invite priority'
        Invoke-Scenario dark
        Invoke-Scenario small
        Invoke-Scenario allNew
        Test-RoomStatus 'Limited security'
        Invoke-Control VerificationProgress
        Test-CheckButton C 'Verify' Blue
        Invoke-Scenario invite
        Test-CheckButton C 'Accept invite' Yellow
        Save-Evidence checks-dark
        Invoke-Scenario dismiss
        Invoke-Scenario one
        Test-CheckButton C 'Verify again' Gray
        Invoke-Control CloseButton
        Write-Output 'PASS narrow dark English verification actions'
        return
    }
    if ($Sounds) {
        Invoke-Scenario sounds-setup
        Test-RoomStatus '安全等级已就绪'
        Invoke-Control MicButton
        Invoke-Ui wait-for MicButton -p Name --value 静音 -t 2500 | Out-Null
        Invoke-Scenario sounds-slow
        Write-Output $status
        Save-Evidence slow-rotation
        Invoke-Scenario sounds-live
        Write-Output $status
        Save-Evidence sounds-zh
        Invoke-Control MicButton
        Invoke-Scenario dark
        Invoke-Scenario minimize
        Start-Sleep -Milliseconds 500
        Invoke-Scenario sounds-minimized
        Write-Output $status
        Invoke-Scenario restore
        Wait-Element RoomSecurity 'Limited security'
        Save-Evidence sounds-en
        Invoke-Scenario sounds-faults
        Write-Output $status
        Get-Content -LiteralPath "$work/sounds.txt"
        return
    }
    if ($Microphone) {
        . "$PSScriptRoot/Test-Microphone.ps1"
        return
    }
    if ($Contrast) {
        $palette = (Get-Content "$work/Chirp/App.xaml" -Raw).Split('<ResourceDictionary x:Key="Dark">')[-1].Split('</ResourceDictionary>')[0]
        if (!$palette.Contains('x:Key="ChirpMintBrush" Color="#000000"') -or !$palette.Contains('x:Key="ChirpRoseInkBrush" Color="#FFFFFF"')) {
            throw 'High contrast resource substitution missing'
        }
        Invoke-Scenario dark
        Invoke-Scenario small
        Invoke-Scenario limited
        Wait-Element RoomSecurity 'Limited security'
        Invoke-Scenario message
        Invoke-Control ShowChat
        Wait-Element ChatComposer
        Invoke-Control ChatDevices1
        Wait-Element PeerVolume
        Invoke-Control MemberIdentity
        Wait-Element 'C-DEMO'
        Save-Evidence contrast-details
        Close-MemberDetails
        Invoke-Scenario verified
        Test-RoomStatus 'Security ready'
        Save-Evidence contrast-verified
        Invoke-Scenario unsafe
        Wait-Element RoomSecurity 'Security issue'
        Save-Evidence contrast-unsafe
        Write-Output 'PASS simulated high contrast, English UIA labels and narrow chat'
        return
    }

    Invoke-Scenario both
    Invoke-Scenario contacts
    Wait-Element ContactDirectory
    Assert-Absent FriendsSearch
    Assert-Absent '成员目录'
    Assert-Absent VerifyFriend
    Assert-Absent ShowMyCode
    Assert-Absent ViewVerifications
    Assert-Absent ReviewInvitation
    Save-Evidence friends
    Invoke-Scenario blacklist
    Wait-Element '黑名单为空'
    Assert-Absent FriendsSearch
    Assert-Absent ReviewInvitation
    Assert-Absent ManageTrust
    Invoke-Scenario blockedDevices
    Wait-Element BlockedDevice_device-d
    Wait-Element BlockedDevice_device-e
    Wait-Element '设备已撤权'
    Wait-Element '账号已封禁'
    Assert-Absent '移除信任'
    Assert-Absent '编辑备注'
    Assert-Absent '解除封禁'
    Save-Evidence blacklist
    Test-Status '0/0/0/0/0'
    Write-Output 'PASS empty and populated read-only server blacklist'
    Invoke-Scenario dismiss
    Invoke-Scenario contacts
    Invoke-Control FriendsRooms
    Wait-Element Room_test
    Assert-Absent JoinMic
    foreach ($mode in 'full','maintenance') {
        Invoke-Scenario $mode
        Invoke-Ui wait-for JoinRoom -p IsEnabled --value False -t 2000 | Out-Null
        Invoke-Ui click Room_test --right | Out-Null
        Invoke-Ui wait-for EnterRoom_test -p IsEnabled --value False -t 2000 | Out-Null
        Invoke-Ui send-keys esc --via send-input | Out-Null
        Assert-Absent EnterRoom_test
    }
    Invoke-Scenario password
    Invoke-Ui click Room_test --right | Out-Null
    Invoke-Ui wait-for EnterRoom_test -p Name --value '加入房间' -t 3500 | Out-Null
    Save-Evidence room-menu
    Invoke-Control EnterRoom_test
    Wait-Element RoomPassword
    Assert-Absent ConfirmJoinMic
    Invoke-Control CloseButton
    Assert-Absent RoomPassword
    Test-Status '0/0/0/0/0'
    Write-Output 'PASS no out-of-room checks or alerts, full and maintenance menu disabled, password required on right-click'
    Invoke-Scenario available
    Invoke-Ui wait-for JoinRoom -p IsEnabled --value True -t 2000 | Out-Null
    Invoke-Control JoinRoom
    Wait-Element JoinInstruction '检查通信资格'
    Assert-Absent VerificationProgress
    Assert-Absent ReviewInvitation
    Invoke-Scenario queued
    Wait-Element JoinInstruction '排队'
    Invoke-Scenario retrying
    Wait-Element JoinInstruction '重试'
    Invoke-Scenario elapsed
    Wait-Element JoinInstruction '过期'
    Invoke-Control LeaveButton
    Wait-Element Room_test
    Start-Sleep -Milliseconds 500
    Invoke-Ui click Room_test --double | Out-Null
    Wait-Element JoinInstruction '检查通信资格'
    Invoke-Scenario small
    Wait-Element LeaveButton
    Assert-Absent MuteWaiting
    Assert-Absent MicButton
    Save-Evidence checking
    Invoke-Scenario wide
    Invoke-Scenario preparing
    Wait-Element JoinInstruction '密钥'
    Test-Status '2/0/0/0/0'
    Write-Output 'PASS button, cancel, double-click, checking, queue, retry, expiry, group setup'
    Invoke-Scenario solo
    Wait-Element RoomSecurity '仅你一人'
    Invoke-Ui wait-for MicButton -p Name --value 静音 -t 2500 | Out-Null
    if ($status.Contains('0/0 对')) { throw 'Solo fraction' }
    Invoke-Scenario checkSecurityStrip
    Invoke-Ui wait-for VerificationProgress -p Name --value '查看安全状态' -t 2500 | Out-Null
    Save-Evidence solo
    Invoke-Control VerificationProgress
    Invoke-Ui wait-for '房间安全状态' --type Text -t 2500 | Out-Null
    Wait-Element VerificationAdvice '确认彼此的身份'
    Invoke-Control CloseButton
    Assert-Absent ProgressLevel
    Invoke-Scenario contacts
    Wait-Element ContactDirectory
    Assert-Absent FriendsRooms
    Test-ReturnCall Blue
    Invoke-Control ReturnCall
    Wait-Element RoomSecurity '仅你一人'
    Invoke-Scenario lobby
    Wait-Element Room_test
    Assert-Absent MicButton
    Invoke-Ui click Room_test --right | Out-Null
    Invoke-Ui wait-for EnterRoom_test -p Name --value 返回通话 -t 2000 | Out-Null
    Invoke-Control EnterRoom_test
    Wait-Element RoomSecurity '仅你一人'
    Test-Status '2/0/0/1/0'
    Write-Output 'PASS current-room menu returns to the existing call without a new admission'
    Invoke-Scenario pair
    Test-RoomStatus '安全等级受限'
    Invoke-Scenario pairDone
    Test-RoomStatus '安全等级已就绪'
    Invoke-Scenario verifiedFriend
    Wait-Element '移除信任'
    Test-ReturnCall Blue
    Invoke-Control '移除信任'
    Wait-Element PrimaryButton
    Assert-Absent DialogMute
    Save-Evidence 'remove-trust'
    Invoke-Control PrimaryButton
    Assert-Absent PrimaryButton
    Test-ReturnCall Yellow
    Save-Evidence return-yellow
    Assert-Absent ViewVerifications
    Assert-Absent FriendCheck_B
    Invoke-Scenario blacklist
    Wait-Element BlockedDevice_device-d
    Assert-Absent BlockedDevice_device-b
    Invoke-Control ReturnCall
    Test-RoomStatus '安全等级受限'
    Invoke-Control VerificationProgress
    Wait-Element VerificationCount '0/1'
    Test-CheckButton B '发起核验' Blue
    Invoke-Control CloseButton
    Invoke-Control PeerDevice_B
    Wait-Element CheckDevice_B
    Assert-Absent Blue
    Close-MemberDetails
    Invoke-Scenario checkSeats
    Test-Status '2/0/0/1/0'
    Write-Output 'PASS removing trust clears the label, keeps the call and offers another check'
    Invoke-Scenario adding
    Test-RoomStatus '安全等级受限'
    Wait-Element CallStatus '正在加入'
    Invoke-Scenario limited
    Invoke-Scenario message
    Wait-Element ChatDevices1
    Invoke-Scenario checkSecurityStrip
    Assert-Absent RoomSecurityAdvice
    Save-Evidence light-call
    Invoke-Scenario checkStatusIcons
    Assert-Absent CheckDevice_C
    Assert-Absent 'C-DEMO'
    Assert-Absent '麦克风已开'
    Invoke-Control PeerDevice_A
    Invoke-Control MemberIdentity
    Wait-Element 'A-DEMO'
    Assert-Absent PeerVolume
    Close-MemberDetails
    Invoke-Ui click Blue --type Text --right | Out-Null
    Wait-Element PeerVolume
    Wait-Element CheckDevice_B
    Invoke-Control MemberIdentity
    Wait-Element 'B-DEMO'
    Close-MemberDetails
    Invoke-Scenario reception
    Invoke-Control PeerDevice_C
    Invoke-Control PeerConnection
    Wait-Element PeerNetwork '28.50 ms'
    Wait-Element PeerNetwork '1240'
    Save-Evidence member-details
    Invoke-Ui set-value PeerVolume 105 | Out-Null
    Wait-Element '105%'
    Invoke-Control PeerMute
    Wait-Element PeerMute '105%'
    Invoke-Scenario checkStatusIcons
    Close-MemberDetails
    Invoke-Control ChatDevices1
    Wait-Element PeerMute '105%'
    Invoke-Control MemberIdentity
    Wait-Element 'C-DEMO'
    Invoke-Ui wait-for MessageDevices -p Name --value '接收范围 · 2 人' -t 2500 | Out-Null
    Invoke-Control PeerMute
    Wait-Element PeerMute '仅将此人静音'
    Wait-Element '105%'
    Invoke-Control ResetPeerVolume
    Wait-Element '100%'
    Close-MemberDetails
    Write-Output 'PASS icon-only member states, right-click details, local volume shared with chat, reception statistics'
    Invoke-Ui send-keys enter --target VerificationProgress --via send-input | Out-Null
    Wait-Element PairState_C '待你核验'
    Wait-Element VerificationCount '1/3'
    Wait-Element VerificationAdvice '核对安全码'
    Invoke-Scenario one
    Wait-Element PairState_C '你已核验，等待对方核验'
    Assert-Absent MyVerificationComplete
    Save-Evidence one-sided
    Invoke-Scenario pending
    Wait-Element PairState_C '等待确认'
    Assert-Absent MyVerificationComplete
    Invoke-Scenario others
    Wait-Element MyVerificationComplete
    Wait-Element OtherPairsSummary '1 对未完成'
    Wait-Element VerificationCount '2/3'
    Invoke-Scenario otherPending
    Wait-Element OtherPairsSummary '1 对待确认'
    Invoke-Scenario verified
    Wait-Element VerificationCount '3/3'
    Invoke-Ui send-keys esc --via send-input | Out-Null
    Assert-Absent ProgressLevel
    Write-Output 'PASS solo through 3/3, local vs remote progress, keyboard Enter and Esc'

    Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
    Add-Type -ReferencedAssemblies 'UIAutomationTypes','UIAutomationClient' -TypeDefinition @'
using System.Windows.Automation;
public static class RoomProbe {
    public static volatile int Count;
    public static AutomationEventHandler Handler = (src,e) => Count++;
}
'@
    $window = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr][long]$hwnd)
    $condition = [System.Windows.Automation.PropertyCondition]::new([System.Windows.Automation.AutomationElement]::AutomationIdProperty, 'RoomSecurity')
    $label = $window.FindFirst([System.Windows.Automation.TreeScope]::Descendants,$condition)
    $live = [System.Windows.Automation.AutomationElementIdentifiers]::LiveRegionChangedEvent
    [System.Windows.Automation.Automation]::AddAutomationEventHandler($live,$label,[System.Windows.Automation.TreeScope]::Element,[RoomProbe]::Handler)
    try {
        Invoke-Ui focus VerificationProgress | Out-Null
        Invoke-Scenario rotate
        Invoke-Scenario rotate
        Test-RoomStatus '安全等级已就绪'
        if ([RoomProbe]::Count -ne 0) { throw 'Continuous rotation announced a security change' }
        Invoke-Scenario rotateMissing
        Invoke-Scenario rotateMissing
        Wait-Element RoomSecurity '正在确认核验状态'
        if ($label.Current.Name.Contains('名单已变')) { throw 'Same-roster warning' }
        Invoke-Scenario rotate
        Test-RoomStatus '安全等级已就绪'
        Invoke-Scenario changed
        Invoke-Scenario changed
        Wait-Element RoomSecurity '名单已变'
        Start-Sleep -Milliseconds 350
        if ([RoomProbe]::Count -ne 3) { throw "Unexpected live announcements $([RoomProbe]::Count)" }
        if ([System.Windows.Automation.AutomationElement]::FocusedElement.Current.AutomationId -ne 'VerificationProgress') {
            throw 'The announcement moved keyboard focus'
        }
    } finally {
        [System.Windows.Automation.Automation]::RemoveAutomationEventHandler($live,$label,[RoomProbe]::Handler)
    }
    Write-Output 'PASS silent continuous rotation, UIA live-region events on missing evidence, recovery and roster change only, no focus theft'

    Invoke-Scenario limited
    Invoke-Scenario file
    Wait-Element ChatDevices2
    Invoke-Scenario verified
    Invoke-Control ChatDevices2
    Wait-Element '新设备 · 未核验'
    Wait-Element PeerVolume
    Invoke-Control MemberIdentity
    Invoke-Scenario reentered
    Assert-Absent PeerVolume
    Assert-Absent CheckDevice_D
    Wait-Element 'C-DEMO'
    Close-MemberDetails
    Invoke-Scenario one
    Invoke-Scenario blacklist
    Wait-Element BlockedDevice_device-d
    Invoke-Scenario both
    Invoke-Scenario both
    Assert-Absent FriendCheck_C
    Assert-Absent ViewVerifications
    Assert-Absent ReviewInvitation
    Test-ReturnCall Yellow
    Test-Status '2/0/0/1/0'
    Invoke-Control ReturnCall
    Wait-Element ReviewInvitation
    Test-Status '2/0/1/1/0'
    Invoke-Control ReviewInvitation
    Wait-Element PrimaryButton
    Assert-Absent DialogMute
    Invoke-Control PrimaryButton
    Wait-Element VerificationStep
    Assert-Absent VerificationMic
    Assert-Absent DialogMute
    Invoke-Scenario compare
    Wait-Element PrivateLabel
    Wait-Element VerificationGroup_1
    Wait-Element VerificationGroup_2
    Wait-Element VerificationGroup_3
    Invoke-Scenario mask
    Invoke-Scenario changed
    Wait-Element VerificationSecurity '名单已变'
    Save-Evidence compare-redacted
    Invoke-Scenario one
    Wait-Element PrivateLabel Robin
    Invoke-Ui wait-for ConfirmVerification -p IsEnabled --value True -t 2000 | Out-Null
    Invoke-Control MinimizeVerification
    Wait-Element ResumeVerification
    Invoke-Ui wait-for MicButton -p Name --value 静音 -t 2000 | Out-Null
    Invoke-Control MicButton
    Invoke-Ui wait-for MicButton -p Name --value 开麦 -t 2000 | Out-Null
    Invoke-Scenario contacts
    Assert-Absent ResumeVerification
    Invoke-Control ReturnCall
    Wait-Element ResumeVerification
    Invoke-Scenario adding
    Invoke-Control ResumeVerification
    Wait-Element PrivateLabel
    Assert-Absent VerificationMic
    Invoke-Scenario reentered
    Assert-Absent VerificationStep
    Invoke-Ui wait-for MicButton -p Name --value 开麦 -t 2000 | Out-Null
    Assert-Absent ReviewInvitation
    Test-Status '2/1/1/1/0'
    Invoke-Scenario dismiss
    Wait-Element RoomSecurity
    Invoke-Scenario one
    Invoke-Control VerificationProgress
    Wait-Element ProgressCheck_C
    Invoke-Control ProgressCheck_C
    Wait-Element VerificationStep
    Invoke-Scenario expired
    Assert-Absent VerificationStep
    Invoke-Scenario dismiss
    Invoke-Scenario limited
    Invoke-MemberCheck C
    Wait-Element VerificationStep
    Invoke-Control CancelVerification
    Assert-Absent VerificationStep
    Write-Output 'PASS source binding, re-invite, accept, room-only mic control, resume, re-entry, expiry and cancel'

    Invoke-Scenario crossed
    Invoke-MemberCheck C
    Wait-Element PrimaryButton
    Invoke-Control CloseButton
    Assert-Absent PrimaryButton
    Invoke-Scenario busy
    Invoke-MemberCheck C
    Wait-Element '对方正忙，请稍后再邀请。'
    Invoke-Control CloseButton
    Assert-Absent PrimaryButton
    foreach ($result in 'failed','saved','invalidTag') {
        Invoke-MemberCheck C
        Wait-Element VerificationStep
        Invoke-Scenario compare
        Wait-Element PrivateLabel Robin
        Invoke-Control ConfirmVerification
        Wait-Element VerificationStep '等待对方确认'
        Invoke-Scenario $result
        Assert-Absent VerificationStep
        Test-RoomStatus '安全等级受限'
        Invoke-Scenario dismiss
    }
    Invoke-MemberCheck C
    Wait-Element VerificationStep
    Invoke-Scenario compare
    Invoke-Control MismatchVerification
    Assert-Absent VerificationStep
    Wait-Element '数字不一致，本次核验失败。请留意设备安全状态，通过独立可信的渠道核对身份后再试。'
    Test-RoomStatus '安全等级受限'
    Invoke-Scenario checkSeats
    Save-Evidence 'mismatch'
    Invoke-Scenario dismiss
    Invoke-MemberCheck C
    Wait-Element VerificationStep
    Invoke-Control CancelVerification
    Assert-Absent VerificationStep
    Test-RoomStatus '安全等级受限'
    Write-Output 'PASS historical attachment, crossed and busy requests, local result without false upgrade, invalid tag, mismatch and retry in the same call'
    Invoke-Scenario limited
    Invoke-Scenario message
    Invoke-Control ListenButton
    Invoke-Ui wait-for ListenButton -p Name --value 收听 -t 2000 | Out-Null
    Invoke-Control MicButton
    Test-Status '2/1/1/2/0' 'Chirp · 麦克风已开，未收听'
    Invoke-Scenario checkStatusIcons
    Invoke-Scenario checkMicWarning
    Save-Evidence mic-warning
    Invoke-Control MicButton
    Invoke-Control ListenButton
    Invoke-Scenario dark
    Invoke-Scenario small
    Wait-Element ShowChat
    Invoke-Control ShowChat
    Wait-Element ChatComposer
    Invoke-Scenario verified
    Invoke-Scenario rotate
    Test-RoomStatus 'Security ready'
    Invoke-Scenario rotateMissing
    Wait-Element RoomSecurity 'Checking verification'
    Invoke-Scenario checkSecurityStrip
    Invoke-Ui wait-for VerificationProgress -p Name --value 'View security status' -t 2500 | Out-Null
    Save-Evidence dark-rotation
    Invoke-Scenario changed
    Wait-Element RoomSecurity 'Members changed'
    Invoke-Scenario verified
    Invoke-Scenario minimize
    Start-Sleep -Milliseconds 500
    Invoke-Scenario drop
    Start-Sleep -Milliseconds 350
    Test-Status '2/1/1/2/0' 'Chirp'
    Invoke-Scenario trayMenu
    Invoke-WinAppChecked ui wait-for TrayOpen -a $launch.ProcessId --type MenuItem -p Name --value 'Open Chirp' -t 3500 | Out-Null
    Invoke-WinAppChecked ui wait-for TrayExit -a $launch.ProcessId --type MenuItem -p Name --value 'Exit Chirp' -t 3500 | Out-Null
    Invoke-WinAppChecked ui invoke TrayOpen -a $launch.ProcessId --type MenuItem | Out-Null
    Test-RoomStatus 'Limited security'
    Assert-Absent Banner
    Write-Output 'PASS minimized duplicate downgrade without a tray notification, clean tray tooltip and menu'
    Invoke-Scenario contacts
    Test-ReturnCall Yellow 'Return to room'
    Save-Evidence return-dark-narrow
    Invoke-Scenario verified
    Test-ReturnCall Blue 'Return to room'
    Invoke-Scenario compact
    Invoke-Scenario others
    Test-ReturnCall Yellow 'Return to room'
    Save-Evidence return-compact
    Invoke-Scenario wide
    Wait-Element FriendsCategoryTab0
    Wait-Element FriendsCategoryTab1 'Blacklist'
    Assert-Absent FriendsCategoryTab2
    Test-ReturnCall Yellow 'Return to room'
    Invoke-Scenario verified
    Test-ReturnCall Blue 'Return to room'
    Save-Evidence return-blue
    Invoke-Scenario drop
    Test-ReturnCall Yellow 'Return to room'
    Assert-Absent Banner
    Test-Status '2/1/1/2/0' 'Chirp'
    Write-Output 'PASS single return label, yellow for incomplete pairs including other members, blue after verification'
    Assert-Absent FriendsRooms
    Invoke-Scenario mic-left
    Wait-Element FriendsRooms 'Browse rooms'
    Assert-Absent ReturnCall
    Write-Output 'PASS only the sidebar returns to a call, and the friends page updates on leave'
} finally {
    try {
        if ($launched) {
            Invoke-Scenario stop
            Invoke-WinAppChecked ui yield | Out-Null
        }
    } finally {
        $env:WINAPP_UI_WORKFLOW_ID = $before
        $env:CHIRP_ROOM_TEST = $oldTest
    }
}
