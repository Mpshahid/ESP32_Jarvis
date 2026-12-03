# Pushes the Smart Life keys (tools\secrets\tinytuya.json: {"apiKey","apiSecret","apiRegion"}) and the
# Claude key (Windows user environment ANTHROPIC_API_KEY) into the Sofia app on the Tab over adb.
# Nothing is printed except a summary.
param([string]$Device = "adb-R52Y80AFC4J-L1jPr1._adb-tls-connect._tcp")
$ErrorActionPreference = 'Continue'
$t = Get-Content (Join-Path $PSScriptRoot 'secrets\tinytuya.json') -Raw | ConvertFrom-Json
$claude = [Environment]::GetEnvironmentVariable('ANTHROPIC_API_KEY', 'User')
if (-not $claude) { $claude = $env:ANTHROPIC_API_KEY }
# Sofia only takes keys from an intent that carries her adb key (files/debug_key, which only adb can read or write, via
# run-as), so another app on the Tab can't set them. Use the one on the Tab, or make one.
# (adb shell keeps the device's error messages out: with exec-out, "No such file" would come back as the "key")
$dk = (& adb -s $Device shell "run-as com.jarvis.tab cat files/debug_key 2>/dev/null" | Out-String).Trim()
if ($dk -notmatch '^[A-Za-z0-9]{16,}$') {
    $dk = -join ((48..57) + (65..90) + (97..122) | Get-Random -Count 32 | ForEach-Object { [char]$_ })
    # (files/ doesn't exist until the app has started once)
    & adb -s $Device shell "run-as com.jarvis.tab sh -c 'mkdir -p files && echo $dk > files/debug_key'"
    $back = (& adb -s $Device shell "run-as com.jarvis.tab cat files/debug_key 2>/dev/null" | Out-String).Trim()
    if ($back -ne $dk) { "Couldn't write Sofia's adb key on the Tab: start the app once, then run this again."; exit 1 }
}
$args = @('-s', $Device, 'shell', 'am', 'start', '-n', 'com.jarvis.tab/.MainActivity', '--es', 'debug_key', $dk,
          '--es', 'tuya_id', $t.apiKey, '--es', 'tuya_secret', $t.apiSecret, '--es', 'tuya_region', $t.apiRegion)
if ($claude) { $args += @('--es', 'claude_key', $claude) }
$out = & adb @args
"sent: tuya_id=" + [bool]$t.apiKey + " tuya_secret=" + [bool]$t.apiSecret + " region=" + $t.apiRegion + " claude_key=" + [bool]$claude
if ($LASTEXITCODE -ne 0) { "adb exit $LASTEXITCODE" }
