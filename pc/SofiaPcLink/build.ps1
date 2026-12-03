# Builds Sofia PC Link with the C# compiler that comes with Windows (.NET Framework 4.8): .\build.ps1
#   -Install  also starts it at every sign-in (a shortcut in your Startup folder) and starts it now.
#   -Remove   stops it and takes it out of your Startup folder (its settings stay in %APPDATA%\SofiaPcLink).
param([switch]$Install, [switch]$Remove)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$out = Join-Path $here 'bin\SofiaPcLink.exe'
$lnk = Join-Path ([Environment]::GetFolderPath('Startup')) 'Sofia PC Link.lnk'

# a running copy holds the file open
Get-Process SofiaPcLink -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep -Milliseconds 300

if ($Remove) {
    if (Test-Path $lnk) { Remove-Item $lnk }
    "Stopped, and it no longer starts at sign-in."
    return
}

$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
New-Item -ItemType Directory -Force (Join-Path $here 'bin') | Out-Null
$manifest = Join-Path $here 'app.manifest'
$source = Join-Path $here 'SofiaPcLink.cs'
& $csc /nologo /target:winexe /optimize+ "/out:$out" "/win32manifest:$manifest" `
    /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Security.dll /r:System.Core.dll $source
if ($LASTEXITCODE -ne 0) { throw 'The build failed.' }
"Built $out"

if ($Install) {
    $s = (New-Object -ComObject WScript.Shell).CreateShortcut($lnk)
    $s.TargetPath = $out
    $s.WorkingDirectory = Split-Path $out
    $s.Description = 'Locks this PC when Sofia sees you leave the room, and wakes it when you are back'
    $s.Save()
    Start-Process $out
    "Started, and it starts at every sign-in ($lnk)."
}
