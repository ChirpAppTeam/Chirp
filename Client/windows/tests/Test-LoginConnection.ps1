# Use an unlocked RoomSecurityV1 test profile with automatic sign-in off.
# Pass -SavedIdentity when the profile has a resumable last login.
# Only -TestSiteCode authorizes a connection. Use a dedicated test site and RoomSecurityV1 profile.
param(
    [Parameter(Mandatory)][ValidateSet('sandbox', 'local')][string]$Target,
    [Parameter(Mandatory)][ValidateRange(1, 2147483647)][int]$AppPid,
    [Parameter(Mandatory)][ValidateSet('sandbox', 'local')][string]$AppScope,
    [switch]$CheckRedirect,
    [switch]$SavedIdentity,
    [string]$TestSiteCode
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if ($AppScope -ne $Target) { throw 'Use the PID from the same UI target.' }
if ($CheckRedirect -and $Target -ne 'local') { throw 'Run the second-instance check within the local test desktop.' }
if ($SavedIdentity -and $TestSiteCode) { throw 'Use an empty profile for the test site connection.' }
$scopeArgs = @(if ($Target -eq 'sandbox') { '--on'; 'sandbox' })
$previous = $env:WINAPP_UI_WORKFLOW_ID
$env:WINAPP_UI_WORKFLOW_ID = [guid]::NewGuid().ToString('N')

function Invoke-LoginUI([string[]]$Arguments, [switch]$ReadJson) {
    $result = @(& winapp ui @Arguments @scopeArgs -a $AppPid)
    if ($LASTEXITCODE -ne 0) { throw "winapp ui $($Arguments[0]) failed. $result" }
    if ($ReadJson) { $result | ConvertFrom-Json }
}

function Send-ChirpTestActivation([string]$Code) {
    # Match the installed command without invoking the shell or any other URI handler.
    $primary = Get-Process -Id $AppPid
    if ($primary.ProcessName -ne 'Chirp' -or !$primary.Path) { throw 'Target process is not the test desktop.' }
    $start = [Diagnostics.ProcessStartInfo]::new($primary.Path)
    $start.UseShellExecute = $false
    $start.WorkingDirectory = Split-Path $primary.Path -Parent
    $start.ArgumentList.Add("----ms-protocol:$Code")
    $secondary = [Diagnostics.Process]::Start($start)
    try {
        if (!$secondary.WaitForExit(15000) -or $secondary.ExitCode -ne 0 -or $primary.HasExited) {
            throw 'Protocol activation did not redirect to the existing window.'
        }
    } finally {
        $secondary.Dispose()
        $primary.Dispose()
    }
}

function ConvertTo-CodePart([int]$Length) {
    $bytes = [byte[]](1..$Length)
    return [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function Select-LoginLanguage([string]$Label) {
    Invoke-LoginUI @('invoke', 'LanguageChoice')
    Invoke-LoginUI @('wait-for', $Label, '--type', 'ListItem')
    Invoke-LoginUI @('invoke', $Label, '--type', 'ListItem')
}

function Assert-AboutChirp {
    $project = [xml](Get-Content -LiteralPath "$PSScriptRoot/../Chirp/Chirp.csproj" -Raw)
    $version = [version]$project.Project.PropertyGroup.Version
    $number = "$($version.ToString(3)) ($($version.Revision))"
    $original = (Invoke-LoginUI @('get-value', 'LanguageChoice', '--json') -ReadJson).text
    try {
        foreach ($language in '简体中文', 'English') {
            Select-LoginLanguage $language
            $english = $language -eq 'English'
            # The dialog uses separate row labels and abbreviated action captions.
            Invoke-LoginUI @('wait-for', 'LanguageChoice', '-p', 'Name', '--value', ($english ? 'Language' : '显示语言'))
            Invoke-LoginUI @('wait-for', 'ThemeChoice', '-p', 'Name', '--value', ($english ? 'Theme' : '主题'))
            Invoke-LoginUI @('wait-for', 'EraseLocal', '-p', 'Name', '--value', ($english ? 'Clear all local accounts' : '清空本机所有账号'))
            $name = $english ? 'View Chirp on GitHub' : '在 GitHub 上查看 Chirp'
            Invoke-LoginUI @('wait-for', 'ProjectRepository', '--type', 'Hyperlink', '-p', 'Name', '--value', $name)
            Invoke-LoginUI @('wait-for', 'AboutTitle', '--value', ($english ? 'About Chirp' : '关于 Chirp'))
            Invoke-LoginUI @('wait-for', 'VersionLabel', '--value', ($english ? 'Chirp version' : 'Chirp 版本'))
            Invoke-LoginUI @('wait-for', 'AppVersion', '--value', $number)
            Invoke-LoginUI @('wait-for', 'ProjectLabel', '--value', ($english ? 'Project link' : '项目地址'))
            Invoke-LoginUI @('wait-for', 'ProjectRepository', '-p', 'IsKeyboardFocusable', '--value', 'True')
        }
    } finally {
        # The system option itself is localized, unlike the two explicit choices.
        $current = (Invoke-LoginUI @('get-value', 'LanguageChoice', '--json') -ReadJson).text
        if ($current -ne $original) {
            $label = $original -in 'System', '跟随系统' ? ($current -eq 'English' ? 'System' : '跟随系统') : $original
            Select-LoginLanguage $label
            Invoke-LoginUI @('wait-for', 'LanguageChoice', '--value', $original)
        }
    }
    Write-Output 'PASS localized About Chirp, Windows version and accessible GitHub link'
}

function Assert-SiteDraftAfterSettings([string]$ExpectedCode) {
    Invoke-LoginUI @('invoke', 'WelcomeSettings')
    foreach ($id in 'LanguageChoice', 'ThemeChoice', 'CloseToTray', 'HelloProtection', 'EraseLocal',
                    'Diagnostics', 'Licenses', 'ProjectRepository') {
        Invoke-LoginUI @('wait-for', $id)
    }
    $logs = (Invoke-LoginUI @('get-property', 'Diagnostics', '--json') -ReadJson).element
    $licenses = (Invoke-LoginUI @('get-property', 'Licenses', '--json') -ReadJson).element
    # Allow for pixel rounding and the single-column layout at large text scales.
    if ([Math]::Abs($logs.width - $licenses.width) -gt 1 -or
        ($logs.x + $logs.width -gt $licenses.x -and $logs.y + $logs.height -gt $licenses.y)) {
        throw 'Expected equal-width, non-overlapping Diagnostics and Licenses buttons.'
    }
    if ($ExpectedCode) { Assert-AboutChirp }
    Invoke-LoginUI @('send-keys', 'escape', '--via', 'send-input')
    Invoke-LoginUI @('wait-for', 'LanguageChoice', '--gone')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $ExpectedCode)
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
}

function Assert-SavedLogin {
    foreach ($id in 'ContinueSaved', 'SwitchSiteOrAccount') {
        Invoke-LoginUI @('wait-for', $id, '-p', 'IsOffscreen', '--value', 'False')
    }
    foreach ($id in 'SiteCode', 'InspectSite', 'SiteQrMenu', 'PairThisDevice',
                    'StartRegistration', 'StartRecovery', 'WelcomeSettings', 'BackToSavedLogin') {
        Invoke-LoginUI @('wait-for', $id, '--gone')
    }
}

function Assert-AccountSetup {
    Invoke-LoginUI @('wait-for', 'StartRegistration', '-p', 'IsEnabled', '--value', 'True', '-t', '25000')
    foreach ($id in 'SiteCode', 'SiteQrMenu', 'WelcomeSettings', 'ChangeSite', 'ReviewOrigin', 'Banner') {
        Invoke-LoginUI @('wait-for', $id, '--gone')
    }
    $previousRow = $null
    foreach ($id in 'StartRegistration', 'PairThisDevice', 'StartRecovery') {
        $row = (Invoke-LoginUI @('get-property', $id, '--json') -ReadJson).element
        if (!$row.name -or $row.height -le 0 -or $row.width -le 0) { throw "Missing account option $id." }
        if ($previousRow -and ($row.y -le $previousRow.y + $previousRow.height -or
            [Math]::Abs($row.width - $previousRow.width) -gt 1)) {
            throw 'Expected three spaced, full-width account options.'
        }
        $previousRow = $row
    }
    # Cancel before generating any files in the test user's Documents folder.
    Invoke-LoginUI @('invoke', 'StartRegistration')
    Invoke-LoginUI @('wait-for', 'RegisterName')
    foreach ($id in 'RecoveryPassword', 'RecoveryConfirmation') {
        Invoke-LoginUI @('wait-for', $id, '--gone')
    }
    $primary, $close = 'PrimaryButton', 'CloseButton'
    Invoke-LoginUI @('wait-for', $primary, '-p', 'IsEnabled', '--value', 'False')
    Invoke-LoginUI @('set-value', 'RegisterName', '小满')
    Invoke-LoginUI @('wait-for', $primary, '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('invoke', $close)
    Invoke-LoginUI @('wait-for', 'StartRecovery', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('invoke', 'StartRecovery')
    Invoke-LoginUI @('wait-for', 'RecoveryPassword')
    Invoke-LoginUI @('wait-for', 'RegisterName', '--gone')
    Invoke-LoginUI @('invoke', $close)
    Invoke-LoginUI @('wait-for', 'SiteDetails', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('invoke', 'SiteDetails')
    Invoke-LoginUI @('wait-for', 'ReviewOrigin')
    foreach ($id in $primary, 'SecondaryButton') {
        Invoke-LoginUI @('wait-for', $id, '--gone')
    }
    $label = (Invoke-LoginUI @('get-property', $close, '--json') -ReadJson).element.name
    if ($label -notin '关闭', 'Close') { throw 'Expected only Close in the server details footer.' }
    Invoke-LoginUI @('invoke', $close)
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
    Invoke-LoginUI @('wait-for', 'SiteDetails', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--gone')
}

try {
    if ($SavedIdentity) {
        Assert-SavedLogin
        # Invoke bypasses hit testing. The hidden navigation pane must not consume the first click.
        Invoke-LoginUI @('focus', 'SwitchSiteOrAccount')
        Invoke-LoginUI @('click', 'SwitchSiteOrAccount')
        Invoke-LoginUI @('wait-for', 'BackToSavedLogin')
    }
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', '')
    Invoke-LoginUI @('wait-for', 'ContinueSaved', '--gone')
    Invoke-LoginUI @('wait-for', 'SwitchSiteOrAccount', '--gone')
    if (!$SavedIdentity) { Invoke-LoginUI @('wait-for', 'BackToSavedLogin', '--gone') }
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'False')
    $sample = "chirp://connect?v=6&origin=https%3A%2F%2Fchirp.invalid&sid=$(ConvertTo-CodePart 32)&root=$(ConvertTo-CodePart 48)"
    if ($CheckRedirect) {
        Send-ChirpTestActivation $sample
        Invoke-LoginUI @('wait-for', 'ReviewLink', '-p', 'IsOffscreen', '--value', 'False')
        Assert-SiteDraftAfterSettings ''
        Invoke-LoginUI @('wait-for', 'ReviewLink', '-p', 'IsOffscreen', '--value', 'False')
        # A later URL must not replace the code offered for import.
        Send-ChirpTestActivation ($sample.Replace('chirp.invalid', 'other.invalid'))
        Invoke-LoginUI @('invoke', 'ReviewLink')
        Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $sample)
        Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
        Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
        Invoke-LoginUI @('wait-for', 'Banner', '--gone')
        Write-Output 'PASS second-launch URI fills the first code without connecting'
    }
    $idle = (Invoke-LoginUI @('get-property', 'InspectSite', '--json') -ReadJson).element.name
    Invoke-LoginUI @('set-value', 'SiteCode', "$sample&v=6")
    Invoke-LoginUI @('invoke', 'InspectSite')
    Invoke-LoginUI @('wait-for', 'Banner', '-p', 'IsOffscreen', '--value', 'False')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', "$sample&v=6")
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'Name', '--value', $idle)
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
    Invoke-LoginUI @('set-value', 'SiteCode', $sample)
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('invoke', 'SiteQrMenu')
    foreach ($id in 'ScanSite', 'OpenSiteImage') {
        Invoke-LoginUI @('wait-for', $id, '--type', 'MenuItem', '-p', 'IsOffscreen', '--value', 'False')
    }
    Invoke-LoginUI @('send-keys', 'escape', '--via', 'send-input')
    foreach ($id in 'ScanSite', 'OpenSiteImage') {
        Invoke-LoginUI @('wait-for', $id, '--gone')
    }
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $sample)
    Write-Output 'PASS QR menu exposes scan and image import, then closes without changing the site code'
    Assert-SiteDraftAfterSettings $sample
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('set-value', 'SiteCode', ' ')
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'False')
    Invoke-LoginUI @('set-value', 'SiteCode', '')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', '')
    Write-Output 'PASS empty input, duplicate fields, retry and unsent site code retained across settings'
    if ($TestSiteCode) {
        # Finish on the account page. Dismiss the duplicate-field error before checking the fingerprint.
        Invoke-LoginUI @('invoke', '--root', 'Banner', '--type', 'Button')
        Invoke-LoginUI @('wait-for', 'Banner', '--gone')
        $wrongRoot = $TestSiteCode -creplace '(?<=&root=)[A-Za-z0-9_-]{64}(?=&|$)', (ConvertTo-CodePart 48)
        if ($wrongRoot -ceq $TestSiteCode) { throw 'Expected a test site code with a root fingerprint.' }
        Invoke-LoginUI @('set-value', 'SiteCode', $wrongRoot)
        Invoke-LoginUI @('send-keys', 'enter', '--target', 'SiteCode', '--via', 'send-input')
        Invoke-LoginUI @('wait-for', 'Banner', '-p', 'IsOffscreen', '--value', 'False', '-t', '25000')
        Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $wrongRoot)
        Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'Name', '--value', $idle)
        Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
        Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
        Invoke-LoginUI @('set-value', 'SiteCode', $TestSiteCode)
        Invoke-LoginUI @('invoke', 'InspectSite')
        Assert-AccountSetup
        Write-Output 'PASS wrong fingerprint rejected, one-click connection, account options and close-only server details'
    }
    if ($SavedIdentity) {
        Invoke-LoginUI @('invoke', 'BackToSavedLogin')
        Assert-SavedLogin
        Write-Output 'PASS saved identity, switch to site chooser and return without signing in'
    }
} finally {
    try {
        & winapp ui yield @scopeArgs | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Failed to release winapp input.' }
    } finally {
        $env:WINAPP_UI_WORKFLOW_ID = $previous
    }
}
