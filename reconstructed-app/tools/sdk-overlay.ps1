# =============================================================================
# sdk-overlay.ps1 - DEPRECATED (audit M-04). Do NOT use for this project.
#
# WHY IT EXISTS: it was written when the only SDK on the machine was C:\Android\Sdk
# with build-tools 34.0.0, and AGP's minimum-build-tools gate needed the label
# 36.0.0. The build-tools in the overlay are relabelled 34.0.0 files (aapt2/d8),
# so a build that selected it would pass AGP's version gate while running old
# tools.
#
# CURRENT STATE: the real Android Studio SDK
#   C:\Users\ADMINISTRATOR\AppData\Local\Android\Sdk
# ships genuine build-tools 36.0.0 and platforms 34/36/37, and `build.ps1`
# discovers it (see Resolve-SdkRoot). Nothing in this project uses the overlay
# any more; it is kept only as an offline fallback for a machine whose only SDK
# is build-tools 34.0.0.
#
# Everything below is unchanged legacy behaviour. If it is ever needed again,
# prefer installing a genuine build-tools >= 36 instead of relabelling 34.0.0.
# =============================================================================
[CmdletBinding()]
param(
    [string]$RealSdk  = "C:\Android\Sdk",
    [string]$OverlaySdk = (Join-Path $PSScriptRoot "sdk"),
    [string[]]$Relabel = @("36.0.0", "35.0.0")
)

$ErrorActionPreference = "Stop"

Write-Warning "tools/sdk-overlay.ps1 is DEPRECATED: it relabels build-tools 34.0.0 as 36.0.0/35.0.0 and is not used by build.ps1. Use the real SDK (build-tools >= 36) instead."

$srcBt = Join-Path $RealSdk "build-tools\34.0.0"
if (-not (Test-Path $srcBt)) { throw "build-tools 34.0.0 not found at $srcBt" }

New-Item -ItemType Directory -Force -Path (Join-Path $OverlaySdk "build-tools"),
                                            (Join-Path $OverlaySdk "platforms") | Out-Null

foreach ($v in $Relabel) {
    $dst = Join-Path $OverlaySdk "build-tools\$v"
    if (Test-Path $dst) { Remove-Item $dst -Recurse -Force }
    # /E copy, quiet
    robocopy $srcBt $dst /E /NFL /NDL /NJH /NJS /NP /R:1 /W:1 | Out-Null

    $major = $v.Split('.')[0]

    $pkg = Join-Path $dst "package.xml"
    if (Test-Path $pkg) {
        $t = Get-Content $pkg -Raw
        $t = $t -replace 'path="build-tools;34\.0\.0"', "path=`"build-tools;$v`""
        $t = $t -replace '<revision><major>34</major>', "<revision><major>$major</major>"
        $t = $t -replace 'Android SDK Build-Tools 34', "Android SDK Build-Tools $major"
        Set-Content -Path $pkg -Value $t -Encoding utf8 -NoNewline
    }

    $sp = Join-Path $dst "source.properties"
    if (Test-Path $sp) {
        $t = Get-Content $sp -Raw
        $t = $t -replace '(?m)^Pkg\.Revision=.*$', "Pkg.Revision=$v"
        $t = $t -replace '(?m)^#Pkg\.Revision=.*$', "#Pkg.Revision=$v"
        Set-Content -Path $sp -Value $t -Encoding utf8 -NoNewline
    }
    Write-Host "relabelled build-tools -> $v"
}

# platform + platform-tools + licenses are copied verbatim (android-34 stays android-34)
foreach ($pair in @(
    @("platforms\android-34", "platforms\android-34"),
    @("platform-tools",        "platform-tools"),
    @("licenses",              "licenses")
)) {
    $s = Join-Path $RealSdk $pair[0]
    $d = Join-Path $OverlaySdk $pair[1]
    if (Test-Path $s) {
        New-Item -ItemType Directory -Force -Path (Split-Path $d -Parent) | Out-Null
        robocopy $s $d /E /NFL /NDL /NJH /NJS /NP /R:1 /W:1 | Out-Null
    }
}

Write-Host ("overlay SDK ready: {0}" -f $OverlaySdk)
Get-ChildItem (Join-Path $OverlaySdk "build-tools") | ForEach-Object {
    $rev = (Get-Content (Join-Path $_.FullName "source.properties") -Raw) -replace '(?s).*Pkg\.Revision=([^\r\n]+).*','$1'
    Write-Host ("  build-tools\{0}  (declared {1})" -f $_.Name, $rev.Trim())
}
