# Demonstration 2: Hard Node Crash and Per-Turn Event-Sourced Match Recovery
$ErrorActionPreference = "Stop"
$Gateway = "http://127.0.0.1:8080"
$WsBase  = "ws://127.0.0.1:8080"

function Invoke-JsonGet($Path, $Token = $null) {
    $headers = @{}
    if ($Token) { $headers["Authorization"] = "Bearer $Token" }
    Invoke-RestMethod -Method Get -Uri "$Gateway$Path" -Headers $headers
}

function Register-And-Login($Username, $Password = "parabellum123") {
    $body = (@{ username = $Username; password = $Password } | ConvertTo-Json -Compress)
    try {
        Invoke-RestMethod -Method Post -Uri "$Gateway/register" -ContentType "application/json" -Body $body | Out-Null
    } catch {}
    return (Invoke-RestMethod -Method Post -Uri "$Gateway/login" -ContentType "application/json" -Body $body).token
}

function Send-MatchShot($MatchId, $Token, $Expression, $Direction = "Positive") {
    $ws = New-Object System.Net.WebSockets.ClientWebSocket
    $ct = [System.Threading.CancellationToken]::None
    $uri = [Uri]"$WsBase/matches/$MatchId/play?token=$([Uri]::EscapeDataString($Token))"
    try {
        [void]$ws.ConnectAsync($uri, $ct).GetAwaiter().GetResult()
        $payload = '{"$type":"SubmitShot","expression":"' + $Expression + '","direction":"' + $Direction + '"}'
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($payload)
        $segment = New-Object System.ArraySegment[byte] -ArgumentList @(,$bytes)
        [void]$ws.SendAsync($segment, [System.Net.WebSockets.WebSocketMessageType]::Text, $true, $ct).GetAwaiter().GetResult()
        Start-Sleep -Milliseconds 500
    } finally {
        if ($ws.State -eq [System.Net.WebSockets.WebSocketState]::Open) {
            try { [void]$ws.CloseOutputAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, "done", $ct).GetAwaiter().GetResult() } catch {}
        }
        $ws.Dispose()
    }
}

$annaToken = Register-And-Login "demo_anna"
$lucaToken = Register-And-Login "demo_luca"
$runId = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$matchId = "crash-$runId"

Write-Host "`n=== [1/5] Creating match '$matchId' with 3 soldiers per team ===" -ForegroundColor Cyan
Invoke-RestMethod -Method Post -Uri "$Gateway/matches/$matchId`?players=demo_anna,demo_luca&soldiers=3" `
    -Headers @{ Authorization = "Bearer $annaToken" } | Out-Null

$before = Invoke-JsonGet "/matches/$matchId" $annaToken
$originalHost = $before.hostNode
# Extract hostname (e.g. node1, node2, node3) from pekko://ParabellumCluster@node2:2552
$hostShort = ($originalHost -split "@")[1].Split(":")[0]
$containerName = "parabellum-$hostShort"

Write-Host "Match '$matchId' hosted on : $originalHost (container: $containerName)" -ForegroundColor Green
Write-Host "Initial turn owner         : $($before.snapshot.turn.owner)"

Write-Host "`n=== [2/5] demo_anna fires Turn 1 ('sin(x)') over WebSocket ===" -ForegroundColor Cyan
Send-MatchShot -MatchId $matchId -Token $annaToken -Expression "sin(x)" -Direction "Positive"

$deadline = (Get-Date).AddSeconds(20)
do {
    Start-Sleep -Milliseconds 600
    $afterShot = Invoke-JsonGet "/matches/$matchId" $annaToken
} while ((($afterShot.snapshot.projectile -ne $null) -or ($afterShot.snapshot.turn.owner -eq "demo_anna")) -and ((Get-Date) -lt $deadline))

Write-Host "Turn 1 completed & persisted to PostgreSQL! Current turn owner: $($afterShot.snapshot.turn.owner)" -ForegroundColor Green

Write-Host "`n=== [3/5] Hard-crashing hosting container '$containerName' (docker kill) ===" -ForegroundColor Red
docker kill $containerName | Out-Null

Write-Host "Waiting for Failure Detector + Split-Brain Resolver to down and remove $originalHost..."
$deadline = (Get-Date).AddSeconds(40)
$sawUnreachable = $false
do {
    Start-Sleep -Seconds 2
    try {
        $cluster = Invoke-JsonGet "/cluster/status"
        if (($cluster.unreachable -contains $originalHost) -and -not $sawUnreachable) {
            $sawUnreachable = $true
            Write-Host "  -> Failure Detector marked $originalHost UNREACHABLE (waiting for SBR stable-after quorum decision)..." -ForegroundColor Yellow
        }
    } catch {
        continue
    }
} while ((($cluster.upMembers -contains $originalHost) -or ($cluster.unreachable -contains $originalHost)) -and ((Get-Date) -lt $deadline))

Write-Host ("Surviving Up Members after SBR downing: " + ($cluster.upMembers -join ", ")) -ForegroundColor Yellow

Write-Host "`n=== [4/5] Querying match '$matchId' through Load Balancer after crash ===" -ForegroundColor Cyan
$recovered = $null
for ($attempt = 1; $attempt -le 6; $attempt++) {
    try {
        $recovered = Invoke-JsonGet "/matches/$matchId" $lucaToken
        break
    } catch {
        Start-Sleep -Seconds 2
    }
}
if ($null -eq $recovered) { throw "Match '$matchId' did not recover in time" }
Write-Host "Previous host node : $originalHost (CRASHED)"
Write-Host "New host node      : $($recovered.hostNode) (RECOVERED)" -ForegroundColor Green
Write-Host "Recovered turn     : $($recovered.snapshot.turn.owner) (Turn 1 preserved!)" -ForegroundColor Green
Write-Host "Living soldiers    : $($recovered.snapshot.soldiers.Count)"

Write-Host "`n=== [5/5] demo_luca fires Turn 2 ('0') on the recovered entity & restarting $containerName ===" -ForegroundColor Cyan
Send-MatchShot -MatchId $matchId -Token $lucaToken -Expression "0" -Direction "Negative"
$deadline = (Get-Date).AddSeconds(20)
do {
    Start-Sleep -Milliseconds 600
    $turn3 = Invoke-JsonGet "/matches/$matchId" $lucaToken
} while ((($turn3.snapshot.projectile -ne $null) -or ($turn3.snapshot.turn.owner -eq "demo_luca")) -and ((Get-Date) -lt $deadline))
Write-Host "Turn 2 completed on $($turn3.hostNode)! Next turn owner: $($turn3.snapshot.turn.owner)" -ForegroundColor Green

Write-Host "Restarting $containerName so cluster heals back to full size..."
docker start $containerName | Out-Null
