# MC Bridge installer. Copies the mod and the MCP server into a Minecraft instance
# and registers the server in <instance>\.mcp.json.
param(
    [string]$InstanceDir,
    [string]$PythonExe,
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

function Test-PythonExe([string]$exe, [string[]]$prefix) {
    # Returns the full interpreter path if it is Python 3.10 or newer, otherwise nothing.
    if (-not (Get-Command $exe -ErrorAction SilentlyContinue)) { return }
    try {
        $out = & $exe @prefix -c "import sys; print(sys.executable if sys.version_info >= (3, 10) else '')" 2>$null
        if ($LASTEXITCODE -eq 0 -and $out) { return ([string]$out).Trim() }
    } catch { }
}

# 1. Python
if ($PythonExe) {
    $python = Test-PythonExe $PythonExe @()
} else {
    $python = Test-PythonExe 'py' @('-3')
    if (-not $python) { $python = Test-PythonExe 'python' @() }
}
if (-not $python) {
    throw 'Python 3.10 or newer was not found. Install it from https://www.python.org/downloads/ and run this again.'
}
Write-Host "Python: $python"

# 2. Instance folder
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

# 3. Read any existing .mcp.json first, so a broken one stops us before anything is copied.
$mcpPath = Join-Path $InstanceDir '.mcp.json'
$config = New-Object psobject
if (Test-Path -LiteralPath $mcpPath) {
    try {
        $config = Get-Content -LiteralPath $mcpPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        throw "$mcpPath is not valid JSON. Fix or rename it, then run this again."
    }
}

# 4. Mod jar. Two versions of one mod stop Forge from starting. Old jars are moved aside, never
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
    $oldDir = Join-Path $InstanceDir 'mc-bridge\old-mods'
    New-Item -ItemType Directory -Force -Path $oldDir | Out-Null
    foreach ($jar in $other) {
        Move-Item -LiteralPath $jar.FullName -Destination (Join-Path $oldDir $jar.Name) -Force
        Write-Host "Moved $($jar.Name) to mc-bridge\old-mods"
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

# 5. MCP server. It finds the instance as two folders above itself, so keep this layout.
$bridge = Join-Path $InstanceDir 'mc-bridge\bridge'
New-Item -ItemType Directory -Force -Path $bridge | Out-Null
foreach ($file in 'mcbridge_mcp.py', 'filetools.py') {
    Copy-Item -LiteralPath (Join-Path $here "bridge\$file") -Destination (Join-Path $bridge $file) -Force
}
Write-Host 'MCP server copied to mc-bridge\bridge'

# 6. Register the server, keeping any other servers already listed.
$entry = [pscustomobject]@{
    command = $python
    args    = @('-I', (Join-Path $bridge 'mcbridge_mcp.py'))
}
if (-not $config.mcpServers) {
    $config | Add-Member -NotePropertyName mcpServers -NotePropertyValue (New-Object psobject) -Force
}
$config.mcpServers | Add-Member -NotePropertyName 'mc-bridge' -NotePropertyValue $entry -Force
$utf8 = New-Object System.Text.UTF8Encoding($false)
if (Test-Path -LiteralPath $mcpPath) {
    Copy-Item -LiteralPath $mcpPath -Destination "$mcpPath.bak" -Force
    Write-Host 'Old .mcp.json saved as .mcp.json.bak'
}
[IO.File]::WriteAllText($mcpPath, ($config | ConvertTo-Json -Depth 20), $utf8)
Write-Host 'Registered in .mcp.json (used by Claude Code)'

# A ready-made file for Claude Desktop users. This installer does not edit Claude Desktop settings.
$desktop = [pscustomobject]@{ mcpServers = [pscustomobject]@{ 'mc-bridge' = $entry } }
$snippet = Join-Path $InstanceDir 'mc-bridge\claude_desktop_config_snippet.json'
[IO.File]::WriteAllText($snippet, ($desktop | ConvertTo-Json -Depth 20), $utf8)

Write-Host ''
Write-Host 'Done. Start the game, then open Claude Code in this folder:'
Write-Host "  $InstanceDir"
Write-Host 'For Claude Desktop instead, see README.txt. The settings to add are in:'
Write-Host "  $snippet"
