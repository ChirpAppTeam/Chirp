# Requires a signed-out, unlocked V6 test profile showing the site chooser.
# Only local inspection runs. No discovery or server request is authorized.
param(
    [Parameter(Mandatory)][ValidateSet('sandbox', 'local')][string]$Target,
    [Parameter(Mandatory)][ValidateRange(1, 2147483647)][int]$AppPid,
    [Parameter(Mandatory)][ValidateSet('sandbox', 'local')][string]$AppScope,
    [switch]$CheckRedirect
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if ($AppScope -ne $Target) { throw 'Use the PID from the same UI target.' }
if ($CheckRedirect -and $Target -ne 'local') { throw 'Run the second-instance check within the local test desktop.' }
$scopeArgs = @(if ($Target -eq 'sandbox') { '--on'; 'sandbox' })
$previous = $env:WINAPP_UI_WORKFLOW_ID
$env:WINAPP_UI_WORKFLOW_ID = [guid]::NewGuid().ToString('N')

function Invoke-LoginUI([string[]]$Arguments) {
    $result = @(& winapp ui @Arguments @scopeArgs -a $AppPid)
    if ($LASTEXITCODE -ne 0) { throw "winapp ui $($Arguments[0]) failed. $result" }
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

function Assert-SiteDraftAfterSettings([string]$ExpectedCode) {
    Invoke-LoginUI @('invoke', 'WelcomeSettings')
    foreach ($id in 'LanguageChoice', 'ThemeChoice', 'CloseToTray', 'ProjectRepository', 'EraseLocal') {
        Invoke-LoginUI @('wait-for', $id)
    }
    Invoke-LoginUI @('send-keys', 'escape', '--via', 'send-input')
    Invoke-LoginUI @('wait-for', 'LanguageChoice', '--gone')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $ExpectedCode)
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
}

try {
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', '')
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'False')
    $sample = "chirp://connect?v=6&origin=https%3A%2F%2Fchirp.invalid&sid=$(ConvertTo-CodePart 32)&root=$(ConvertTo-CodePart 48)"
    if ($CheckRedirect) {
        Send-ChirpTestActivation $sample
        Invoke-LoginUI @('wait-for', 'ReviewLink', '-p', 'IsOffscreen', '--value', 'False')
        Assert-SiteDraftAfterSettings ''
        Invoke-LoginUI @('wait-for', 'ReviewLink', '-p', 'IsOffscreen', '--value', 'False')
        # A later URL must not replace the code awaiting human review.
        Send-ChirpTestActivation ($sample.Replace('chirp.invalid', 'other.invalid'))
        Invoke-LoginUI @('invoke', 'ReviewLink')
        Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--value', 'https://chirp.invalid')
        Invoke-LoginUI @('send-keys', 'escape', '--via', 'send-input')
        Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
        Invoke-LoginUI @('wait-for', 'SiteCode', '--value', '')
        Write-Output 'PASS second-launch URI review, pending target retention and cancellation'
    }
    Invoke-LoginUI @('set-value', 'SiteCode', "$sample&v=6")
    Invoke-LoginUI @('invoke', 'InspectSite')
    Invoke-LoginUI @('wait-for', 'Banner', '-p', 'IsOffscreen', '--value', 'False')
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
    Invoke-LoginUI @('set-value', 'SiteCode', $sample)
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('invoke', 'InspectSite')
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--value', 'https://chirp.invalid')
    Invoke-LoginUI @('send-keys', 'escape', '--via', 'send-input')
    Invoke-LoginUI @('wait-for', 'ReviewOrigin', '--gone')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', $sample)
    Assert-SiteDraftAfterSettings $sample
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'True')
    Invoke-LoginUI @('set-value', 'SiteCode', ' ')
    Invoke-LoginUI @('wait-for', 'InspectSite', '-p', 'IsEnabled', '--value', 'False')
    Invoke-LoginUI @('set-value', 'SiteCode', '')
    Invoke-LoginUI @('wait-for', 'SiteCode', '--value', '')
    Write-Output 'PASS empty and duplicate input, V6 origin review, cancellation and unsent site code retained across settings'
} finally {
    try {
        & winapp ui yield @scopeArgs | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Failed to release winapp input.' }
    } finally {
        $env:WINAPP_UI_WORKFLOW_ID = $previous
    }
}
