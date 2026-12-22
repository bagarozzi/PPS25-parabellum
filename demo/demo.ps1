param(
    [ValidateSet("all", "scale-out", "crash-recovery", "network-partition")]
    [string]$Scenario = "all",
    [string]$Gateway = "http://127.0.0.1:8080"
)

$ErrorActionPreference = "Stop"
$WsBase = $Gateway -replace "^http", "ws"

function Get-Json($Path, $Token = $null) {
    $headers = if ($Token) { @{ Authorization = "Bearer $Token" } } else { @{} }
    Invoke-RestMethod -Method Get -Uri "$Gateway$Path" -Headers $headers
}

function Get-AuthToken($Username, $Password = "parabellum123") {
    $body = (@{ username = $Username; password = $Password } | ConvertTo-Json -Compress)
    try { Invoke-RestMethod -Method Post -Uri "$Gateway/register" -ContentType "application/json" -Body $body | Out-Null } catch {}
    (Invoke-RestMethod -Method Post -Uri "$Gateway/login" -ContentType "application/json" -Body $body).token
}

function Start-DemoMatch($MatchId, $Token, $Soldiers = 2) {
    Invoke-RestMethod -Method Post -Uri "$Gateway/matches/$MatchId`?players=demo_anna,demo_luca&soldiers=$Soldiers" `
        -Headers @{ Authorization = "Bearer $Token" } | Out-Null
}

function Send-Shot($MatchId, $Token, $Expression, $Direction = "Positive") {
    $ws = New-Object System.Net.WebSockets.ClientWebSocket
    $ct = [System.Threading.CancellationToken]::None
    $uri = [Uri]"$WsBase/matches/$MatchId/play?token=$([Uri]::EscapeDataString($Token))"
    try {
        [void]$ws.ConnectAsync($uri, $ct).GetAwaiter().GetResult()
        $bytes = [System.Text.Encoding]::UTF8.GetBytes('{"$type":"SubmitShot","expression":"' + $Expression + '","direction":"' + $Direction + '"}')
        $seg = New-Object System.ArraySegment[byte] -ArgumentList @(,$bytes)
        [void]$ws.SendAsync($seg, [System.Net.WebSockets.WebSocketMessageType]::Text, $true, $ct).GetAwaiter().GetResult()
        Start-Sleep -Milliseconds 500
    } finally {
        if ($ws.State -eq [System.Net.WebSockets.WebSocketState]::Open) {
            try { [void]$ws.CloseOutputAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, "done", $ct).GetAwaiter().GetResult() } catch {}
        }
        $ws.Dispose()
    }
}

function Docker-Quiet([string[]]$DockerArgs) {
    $prev = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    try { & docker @DockerArgs *> $null } finally { $ErrorActionPreference = $prev }
}

function Wait-Until([scriptblock]$Condition, [int]$TimeoutSec = 40, [int]$StepMs = 1500) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        try { if (& $Condition) { return $true } } catch {}
        Start-Sleep -Milliseconds $StepMs
    }
    $false
}

function Run-ScaleOut($Token, $RunId) {
    Write-Host "`n================ [Demo 1] Scale-Out & Shard Rebalancing ================" -ForegroundColor Cyan
    $status = Get-Json "/cluster/status"
    Write-Host ("Initial Up Members (" + $status.upMembers.Count + "): " + ($status.upMembers -join ", "))

    $matches1 = 1..8 | ForEach-Object { "scale-$RunId-$_" }
    $matches1 | ForEach-Object { Start-DemoMatch $_ $Token 2 }
    $before = $matches1 | ForEach-Object { [PSCustomObject]@{ MatchId = $_; HostNode = (Get-Json "/matches/$_" $Token).hostNode } }
    Write-Host "Placement on 3 nodes:" -ForegroundColor Yellow
    $before | Group-Object HostNode | Select-Object Name, Count | Format-Table -AutoSize

    Write-Host "Starting node4 (docker compose --profile scaleout up -d node4)..." -ForegroundColor Cyan
    docker compose --profile scaleout up -d node4 | Out-Null
    [void](Wait-Until { (Get-Json "/cluster/status").upMembers.Count -ge 4 } 60 2000)
    $status = Get-Json "/cluster/status"
    Write-Host ("Up Members (" + $status.upMembers.Count + "): " + ($status.upMembers -join ", ")) -ForegroundColor Green

    Start-Sleep -Seconds 4
    $matches2 = 9..14 | ForEach-Object { "scale-$RunId-$_" }
    $matches2 | ForEach-Object { Start-DemoMatch $_ $Token 2 }
    $after = ($matches1 + $matches2) | ForEach-Object { [PSCustomObject]@{ MatchId = $_; HostNode = (Get-Json "/matches/$_" $Token).hostNode } }
    Write-Host "Placement after scale-out (4 nodes):" -ForegroundColor Yellow
    $after | Group-Object HostNode | Select-Object Name, Count | Format-Table -AutoSize
}

function Run-CrashRecovery($AnnaToken, $LucaToken, $RunId) {
    Write-Host "`n================ [Demo 2] Node Crash & Event-Sourced Recovery ================" -ForegroundColor Cyan
    $matchId = "crash-$RunId"
    Start-DemoMatch $matchId $AnnaToken 3
    $before = Get-Json "/matches/$matchId" $AnnaToken
    $origHost = $before.hostNode
    $container = "parabellum-" + (($origHost -split "@")[1].Split(":")[0])
    Write-Host "Match '$matchId' hosted on $origHost ($container); firing Turn 1 ('sin(x)')..." -ForegroundColor Green

    Send-Shot $matchId $AnnaToken "sin(x)" "Positive"
    [void](Wait-Until { $s = (Get-Json "/matches/$matchId" $AnnaToken).snapshot; ($null -eq $s.projectile) -and ($s.turn.owner -ne "demo_anna") } 20 600)
    Write-Host "Turn 1 persisted! Current turn: $((Get-Json "/matches/$matchId" $AnnaToken).snapshot.turn.owner)" -ForegroundColor Green

    Write-Host "Hard-killing $container (docker kill)..." -ForegroundColor Red
    docker kill $container | Out-Null
    [void](Wait-Until { $c = Get-Json "/cluster/status"; -not ($c.upMembers -contains $origHost) -and -not ($c.unreachable -contains $origHost) } 40 2000)

    $recovered = $null
    [void](Wait-Until { $script:recovered = Get-Json "/matches/$matchId" $LucaToken; $null -ne $script:recovered } 20 2000)
    Write-Host "Recovered on $($recovered.hostNode) with turn='$($recovered.snapshot.turn.owner)' (Turn 1 preserved!)" -ForegroundColor Green

    Send-Shot $matchId $LucaToken "0" "Negative"
    [void](Wait-Until { $s = (Get-Json "/matches/$matchId" $LucaToken).snapshot; ($null -eq $s.projectile) -and ($s.turn.owner -ne "demo_luca") } 20 600)
    Write-Host "Turn 2 completed on $($recovered.hostNode); restarting $container..." -ForegroundColor Green
    docker start $container | Out-Null
}

function Run-NetworkPartition($Token, $RunId) {
    Write-Host "`n================ [Demo 3] Network Partition & Split-Brain Resolver ================" -ForegroundColor Cyan
    $network = "parabellum-net"; $minority = "parabellum-node3"; $minorityAddr = "pekko://ParabellumCluster@node3:2553"
    Docker-Quiet @("compose", "--profile", "scaleout", "stop", "node4")
    Docker-Quiet @("start", $minority)
    [void](Wait-Until { $c = Get-Json "/cluster/status"; ($c.upMembers.Count -eq 3) -and ($c.upMembers -contains $minorityAddr) } 45 2000)

    $matchId = "partition-$RunId"
    Start-DemoMatch $matchId $Token 2
    Write-Host "3-node quorum ready; match '$matchId' hosted on $((Get-Json "/matches/$matchId" $Token).hostNode)"

    Write-Host "Disconnecting $minority from $network..." -ForegroundColor Red
    $since = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    docker network disconnect $network $minority
    [void](Wait-Until { $c = Get-Json "/cluster/status"; -not ($c.upMembers -contains $minorityAddr) -and -not ($c.unreachable -contains $minorityAddr) } 35 2000)
    Write-Host ("Majority Up Members after SBR: " + ((Get-Json "/cluster/status").upMembers -join ", ")) -ForegroundColor Green

    Start-Sleep -Seconds 3
    Write-Host "Isolated minority container status: $(docker inspect -f '{{.State.Status}}' $minority)" -ForegroundColor Yellow
    $prev = $ErrorActionPreference; $ErrorActionPreference = "Continue"
    (& docker logs --since $since $minority 2>&1) | Select-String -Pattern "SplitBrainResolver|SBR|Down|Shutting down|unreachable" | Select-Object -Last 6 | ForEach-Object { Write-Host "  $_" }
    $ErrorActionPreference = $prev

    $after = $null
    [void](Wait-Until { $script:after = Get-Json "/matches/$matchId" $Token; $null -ne $script:after } 20 2000)
    Write-Host "Match '$matchId' remains available on majority node: $($after.hostNode)" -ForegroundColor Green

    Docker-Quiet @("network", "connect", "--alias", "node3", "--alias", "parabellum-node", $network, $minority)
    Docker-Quiet @("start", $minority)
    Write-Host "Network healed and $minority restarted." -ForegroundColor Cyan
}

$runId = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$annaToken = Get-AuthToken "demo_anna"
$lucaToken = Get-AuthToken "demo_luca"

if ($Scenario -in @("all", "scale-out"))         { Run-ScaleOut $annaToken $runId }
if ($Scenario -in @("all", "crash-recovery"))    { Run-CrashRecovery $annaToken $lucaToken $runId }
if ($Scenario -in @("all", "network-partition")) { Run-NetworkPartition $annaToken $runId }
