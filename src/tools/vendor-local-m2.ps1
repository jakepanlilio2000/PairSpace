# vendor-local-m2.ps1
# Converts Gradle's read-only module cache (files-2.1 layout) into a plain,
# file-based Maven repository that Gradle can resolve from with --offline.
#
# Why this is needed: Gradle's binary module-metadata cache under
# caches/modules-2/metadata-2.* is not reliably reusable across Gradle
# versions. When the descriptors were written by a different Gradle release,
# `--offline` fails with "No cached version of <g:a:v> available for offline
# mode" even though the jar/pom are sitting right there in files-2.1.
# A file:// Maven repo has no such cache indirection.
#
# IMPORTANT (audit C-01/M-03): local-m2/ is a REQUIRED out-of-band artifact that
# CANNOT be regenerated without a seeded `~/.gradle/caches/modules-2/files-2.1`.
# This script only mirrors that cache into the repo; it does not download.
# It never prunes stale entries (see the warning at the end).

param(
    [string]$SourceCache = (Join-Path $env:USERPROFILE ".gradle\caches\modules-2\files-2.1"),
    [string]$DestRepo    = (Join-Path $PSScriptRoot "local-m2")
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $SourceCache)) {
    throw @"
Source cache not found: $SourceCache
The vendored local-m2 repository cannot be regenerated offline without a seeded Gradle
module cache. Point -SourceCache at a seeded cache:
  .\tools\vendor-local-m2.ps1 -SourceCache 'D:\seeded\files-2.1'
(audit C-01: local-m2 is a required, out-of-band ~650 MB artifact.)
"@
}

$sourceItem = Get-Item $SourceCache
if (-not $sourceItem.PSIsContainer) { throw "Source cache is not a directory: $SourceCache" }
$fileCount = (Get-ChildItem $SourceCache -Recurse -File -ErrorAction SilentlyContinue | Measure-Object).Count
if ($fileCount -eq 0) {
    throw "Source cache is empty: $SourceCache. Gradle must populate the module cache with a networked build first."
}

$repoRoot = [IO.Path]::GetFullPath($DestRepo)
New-Item -ItemType Directory -Force -Path $repoRoot | Out-Null

$copied = 0
$skipped = 0

Get-ChildItem $SourceCache -Directory | ForEach-Object {
    $groupDir = $_
    # group id: path below files-2.1 with '.' -> '/' is implied by directories,
    # but Gradle stores groups as literal folder names (e.g. com.android.tools.build)
    $groupPath = $groupDir.Name.Replace('.', [IO.Path]::DirectorySeparatorChar)

    Get-ChildItem $groupDir.FullName -Directory | ForEach-Object {
        $artifact = $_.Name
        Get-ChildItem $_.FullName -Directory | ForEach-Object {
            $version = $_.Name
            $targetDir = Join-Path $repoRoot (Join-Path $groupPath (Join-Path $artifact $version))
            New-Item -ItemType Directory -Force -Path $targetDir | Out-Null

            # files live one hash-directory deeper
            Get-ChildItem $_.FullName -Recurse -File | ForEach-Object {
                $destFile = Join-Path $targetDir $_.Name
                if ((Test-Path $destFile) -and ((Get-Item $destFile).Length -eq $_.Length)) {
                    $script:skipped++
                }
                else {
                    Copy-Item $_.FullName $destFile -Force
                    $script:copied++
                }
            }
        }
    }
}

$total = (Get-ChildItem $repoRoot -Recurse -File | Measure-Object Length -Sum)
Write-Host ("local-m2 ready: {0}" -f $repoRoot)
Write-Host ("  files copied : {0}" -f $copied)
Write-Host ("  files skipped: {0}" -f $skipped)
Write-Host ("  total size   : {0:N1} MB in {1} files" -f ($total.Sum / 1MB), $total.Count)
Write-Warning ("Pruning is NOT performed: stale entries (e.g. unused AGP 8.10.1 artifacts) stay in {0}." -f $repoRoot)
