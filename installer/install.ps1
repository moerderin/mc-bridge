# MC Bridge installer. Copies the mod into a Minecraft instance. The mod sets up its own MCP server
# and Claude's configuration when the game starts.
param(
    [string]$InstanceDir,
    [switch]$ReplaceOld
)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$jars = @(Get-ChildItem -LiteralPath (Join-Path $here 'mod') -Filter 'mcbridge-*.jar' -ErrorAction SilentlyContinue)
if ($jars.Count -ne 1) {
    throw 'Expected one mcbridge jar in the mod folder. Run this from the unzipped release download.'
}
$jarName = $jars[0].Name
$asked = -not $InstanceDir   # started without a folder: a person is at the keyboard

# 1. Instance folder
if (-not $InstanceDir) {
    $root = Join-Path $env:USERPROFILE 'curseforge\minecraft\Instances'
    $found = @()
    if (Test-Path -LiteralPath $root) {
        $found = @(Get-ChildItem -LiteralPath $root -Directory | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'mods') })
    }
    for ($i = 0; $i -lt $found.Count; $i++) { Write-Host ("  [{0}] {1}" -f ($i + 1), $found[$i].Name) }
    $answer = Read-Host 'Type the number of your modpack, or paste the full path to its folder'
    $n = 0
    if ([int]::TryParse($answer, [ref]$n) -and $n -ge 1 -and $n -le $found.Count) {
        $InstanceDir = $found[$n - 1].FullName
    } else {
        $InstanceDir = $answer.Trim().Trim('"')
    }
}
if (-not $InstanceDir -or -not (Test-Path -LiteralPath (Join-Path $InstanceDir 'mods'))) {
    throw "No 'mods' folder in '$InstanceDir'. Choose the Minecraft instance folder."
}
$InstanceDir = (Resolve-Path -LiteralPath $InstanceDir).ProviderPath
Write-Host "Instance: $InstanceDir"

# 2. Mod jar. Two versions of one mod stop Forge from starting. Old jars are moved aside, never
# deleted, and only with permission.
$mods = Join-Path $InstanceDir 'mods'
$other = @(Get-ChildItem -LiteralPath $mods -Filter 'mcbridge-*.jar' | Where-Object { $_.Name -ne $jarName })
if ($other.Count -gt 0) {
    $names = $other.Name -join ', '
    if (-not $ReplaceOld -and $asked) {
        $ReplaceOld = (Read-Host "Found an older MC Bridge ($names). Replace it? (y/n)") -match '^\s*y'
    }
    if (-not $ReplaceOld) {
        throw "Another MC Bridge version is in mods: $names. Run again with -ReplaceOld to move it out of mods."
    }
    $oldDir = Join-Path $InstanceDir 'mcbridge\old-mods'
    New-Item -ItemType Directory -Force -Path $oldDir | Out-Null
    foreach ($jar in $other) {
        Move-Item -LiteralPath $jar.FullName -Destination (Join-Path $oldDir $jar.Name) -Force
        Write-Host "Moved $($jar.Name) to mcbridge\old-mods"
    }
}
$jarTarget = Join-Path $mods $jarName
$jarSource = Join-Path $here "mod\$jarName"
if ((Test-Path -LiteralPath $jarTarget) -and
    (Get-FileHash -LiteralPath $jarTarget).Hash -eq (Get-FileHash -LiteralPath $jarSource).Hash) {
    Write-Host 'Mod already installed.'
} else {
    Copy-Item -LiteralPath $jarSource -Destination $jarTarget -Force
    Write-Host "Mod copied to mods\$jarName"
}

Write-Host ''
Write-Host 'Done. Next:'
Write-Host '  1. Start the game once. The mod then sets up Claude.'
Write-Host '  2. Open Claude Code in this folder (restart it if it is open):'
Write-Host "     $InstanceDir"
Write-Host 'For Claude Desktop instead, see README.txt.'
if (Test-Path -LiteralPath (Join-Path $InstanceDir 'mc-bridge\bridge')) {
    Write-Host ''
    Write-Host 'The mc-bridge folder from an earlier version is no longer used. Delete it once Claude works.'
}
