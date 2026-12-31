$ErrorActionPreference = "Continue"
Write-Host "=== J.A.R.V.I.S. V4.2 Windows Kurulum ===" -ForegroundColor Cyan

$id = [Security.Principal.WindowsIdentity]::GetCurrent()
$pr = New-Object Security.Principal.WindowsPrincipal($id)
$isAdmin = $pr.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
  Write-Host "Yonetici olarak calistirin!" -ForegroundColor Red
  Read-Host "Cikmak icin Enter"
  exit 1
}

try {
  $cap = Get-WindowsCapability -Online | Where-Object Name -like 'OpenSSH.Server*' | Select-Object -First 1
  if ($cap -and $cap.State -ne 'Installed') {
    Write-Host "OpenSSH Server kuruluyor..."
    Add-WindowsCapability -Online -Name $cap.Name | Out-Null
  }
  Start-Service sshd -ErrorAction SilentlyContinue
  Set-Service -Name sshd -StartupType Automatic -ErrorAction SilentlyContinue
} catch { Write-Host "OpenSSH uyarisi: $_" -ForegroundColor Yellow }

New-NetFirewallRule -Name "JarvisSSH22" -DisplayName "Jarvis SSH" -Enabled True -Direction Inbound -Protocol TCP -Action Allow -LocalPort 22 -ErrorAction SilentlyContinue | Out-Null
Remove-NetFirewallRule -Name "JarvisPair8788" -ErrorAction SilentlyContinue | Out-Null
New-NetFirewallRule -Name "JarvisPair8788" -DisplayName "Jarvis Pair Temp" -Enabled True -Direction Inbound -Protocol TCP -Action Allow -LocalPort 8788 -ErrorAction SilentlyContinue | Out-Null

$ip = (Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' -and $_.PrefixOrigin -ne 'WellKnown' } | Select-Object -First 1).IPAddress
if (-not $ip) { $ip = "127.0.0.1" }
$hostName = $env:COMPUTERNAME
$userName = $env:USERNAME
$bytes = New-Object byte[] 10
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$tok = ($bytes | ForEach-Object { $_.ToString("x2") }) -join ""

$payloadObj = @{
  v = 1; type = "jarvis_pair"; os = "windows"
  name = $hostName; host = "$hostName.local"; ip = $ip
  port = 22; pair_port = 8788; user = $userName; token = $tok
}
$payload = $payloadObj | ConvertTo-Json -Compress
Write-Host "`nESLESTIRME KODU (120 sn gecerli):`n$payload`n" -ForegroundColor Green

$cb = "__JARVIS_CALLBACK__"
if ($cb.StartsWith("http")) {
  try {
    Invoke-RestMethod -Uri $cb -Method Post -ContentType "application/json" -Body $payload -TimeoutSec 4 | Out-Null
    Write-Host "Vivo Y36 telefonuna bildirim gonderildi; ekrandan onaylayin." -ForegroundColor Cyan
  } catch {
    Write-Host "Otomatik bildirim ulasmadi; ustteki kodu kullanabilirsiniz." -ForegroundColor Yellow
  }
}

$listener = New-Object System.Net.HttpListener
$listener.Prefixes.Add("http://+:8788/")
$listener.Start()
$paired = $false
try {
  $deadline = (Get-Date).AddSeconds(120)
  while (-not $paired -and (Get-Date) -lt $deadline) {
    $task = $listener.GetContextAsync()
    $msLeft = [Math]::Max(500, [int]($deadline - (Get-Date)).TotalMilliseconds)
    if (-not $task.Wait([Math]::Min(2000, $msLeft))) { continue }
    $ctx = $task.Result
    $res = $ctx.Response
    if ($ctx.Request.HttpMethod -ne "POST" -or $ctx.Request.Url.AbsolutePath -ne "/pair") {
      $res.StatusCode = 404; $res.Close(); continue
    }
    $sr = New-Object IO.StreamReader($ctx.Request.InputStream, [Text.Encoding]::UTF8)
    $body = $sr.ReadToEnd(); $sr.Close()
    $data = $body | ConvertFrom-Json
    if ($data.token -ne $tok) { $res.StatusCode = 403; $res.Close(); continue }
    $pk = [string]$data.pubkey
    $pk = $pk.Trim()
    if ($pk -match "[\r\n]" -or $pk.Length -gt 2048 -or -not ($pk.StartsWith("ssh-ed25519 ") -or $pk.StartsWith("ssh-rsa ") -or $pk.StartsWith("ecdsa-sha2-nistp256 "))) {
      $res.StatusCode = 400; $res.Close(); continue
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $adminFile = "$env:ProgramData\ssh\administrators_authorized_keys"
    $sshDir = "$env:ProgramData\ssh"
    if (-not (Test-Path $sshDir)) { New-Item -ItemType Directory -Path $sshDir -Force | Out-Null }
    $existing = if (Test-Path $adminFile) { [IO.File]::ReadAllText($adminFile, $utf8NoBom) } else { "" }
    if ($existing -notcontains $pk) {
      $line = if ($existing -and -not $existing.EndsWith("`n")) { "`n$pk`n" } else { "$pk`n" }
      [IO.File]::AppendAllText($adminFile, $line, $utf8NoBom)
    }
    icacls $adminFile /inheritance:r /grant "*S-1-5-32-544:F" /grant "*S-1-5-18:F" | Out-Null
    $okBytes = [Text.Encoding]::UTF8.GetBytes('{"ok":true}')
    $res.StatusCode = 200; $res.ContentType = "application/json"
    $res.OutputStream.Write($okBytes, 0, $okBytes.Length); $res.Close()
    $paired = $true
  }
} finally {
  $listener.Stop(); $listener.Close()
  Remove-NetFirewallRule -Name "JarvisPair8788" -ErrorAction SilentlyContinue | Out-Null
}
if ($paired) { Write-Host "ESLESME TAMAMLANDI! Kalici SSH hazir." -ForegroundColor Green }
else { Write-Host "Sure doldu. Tekrar calistirabilirsiniz." -ForegroundColor Yellow }
Read-Host "Kapatmak icin Enter"
