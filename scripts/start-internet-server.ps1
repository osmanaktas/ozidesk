param(
    [int]$Port = 8787
)

$ErrorActionPreference = "Stop"
$serverDir = Join-Path $PSScriptRoot "..\server"
$cfBin = Join-Path $PSScriptRoot "cloudflared.exe"

Write-Host "`nStarting oziDesk Internet Relay & PC Control Server (Port $Port)..." -ForegroundColor Cyan

$env:PORT = "$Port"
$nodeProc = Start-Process -FilePath "node" -ArgumentList "server.js" -WorkingDirectory $serverDir -PassThru -NoNewWindow

Start-Sleep -Seconds 1
Write-Host "PC Control Dashboard: http://localhost:$Port" -ForegroundColor Green

$cfCmd = Get-Command cloudflared -ErrorAction SilentlyContinue
if ($cfCmd) {
    $cfExe = $cfCmd.Source
} elseif (Test-Path $cfBin) {
    $cfExe = $cfBin
} else {
    Write-Host "`nDownloading cloudflared.exe for instant Internet HTTPS/WSS tunnel..." -ForegroundColor Yellow
    Invoke-WebRequest -Uri "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe" -OutFile $cfBin
    $cfExe = $cfBin
}

Write-Host "Opening Internet tunnel (wss://*.trycloudflare.com)... Paste the generated URL into the Android app!" -ForegroundColor Cyan
Write-Host "Press Ctrl+C to stop.`n" -ForegroundColor DarkGray

try {
    # Use HTTP/2 over TCP 443 + IPv4 for maximum reliability across ISPs/firewalls
    & $cfExe tunnel --protocol http2 --edge-ip-version 4 --url "http://localhost:$Port"
} finally {
    if ($nodeProc -and -not $nodeProc.HasExited) {
        Stop-Process -Id $nodeProc.Id -Force -ErrorAction SilentlyContinue
    }
}
