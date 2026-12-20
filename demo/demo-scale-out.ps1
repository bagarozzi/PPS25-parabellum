# Demonstration 1: Cluster Scale-Out, Location Transparency, and Dynamic Shard Rebalancing
$ErrorActionPreference = "Stop"
$Gateway = "http://127.0.0.1:8080"

function Invoke-JsonGet($Path, $Token = $null) {
    $headers = @{}
    if ($Token) { $headers["Authorization"] = "Bearer $Token" }
    Invoke-RestMethod -Method Get -Uri "$Gateway$Path" -Headers $headers
}

function Register-And-Login($Username, $Password = "parabellum123") {
    $body = (@{ username = $Username; password = $Password } | ConvertTo-Json -Compress)
    try {
        Invoke-RestMethod -Method Post -Uri "$Gateway/register" -ContentType "application/json" -Body $body | Out-Null
    } catch {
        # 409 Conflict is expected if the demo account already exists in PostgreSQL
    }
    $reply = Invoke-RestMethod -Method Post -Uri "$Gateway/login" -ContentType "application/json" -Body $body
    return $reply.token
}

Write-Host "`n=== [1/4] Checking initial 3-node cluster status via Load Balancer ($Gateway) ===" -ForegroundColor Cyan
$status = Invoke-JsonGet "/cluster/status"
Write-Host ("Leader     : " + $status.leader)
Write-Host ("Up Members : " + ($status.upMembers -join ", "))

$runId = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$token = Register-And-Login "demo_anna"
$null  = Register-And-Login "demo_luca"

Write-Host "`n=== [2/4] Starting 8 matches through Load Balancer (Location-Transparent Sharding) ===" -ForegroundColor Cyan
$initialMatches = 1..8 | ForEach-Object { "scale-$runId-$_" }
foreach ($m in $initialMatches) {
    Invoke-RestMethod -Method Post -Uri "$Gateway/matches/$m`?players=demo_anna,demo_luca&soldiers=2" `
        -Headers @{ Authorization = "Bearer $token" } | Out-Null
}

$placementsBefore = foreach ($m in $initialMatches) {
    $info = Invoke-JsonGet "/matches/$m" $token
    [PSCustomObject]@{ MatchId = $m; HostNode = $info.hostNode; Turn = $info.snapshot.turn.owner }
}
$placementsBefore | Format-Table -AutoSize
Write-Host "Matches per node (3-node cluster):" -ForegroundColor Yellow
$placementsBefore | Group-Object HostNode | Select-Object Name, Count | Format-Table -AutoSize

Write-Host "=== [3/4] Scaling out cluster with node4 (docker compose --profile scaleout up -d node4) ===" -ForegroundColor Cyan
docker compose --profile scaleout up -d node4

Write-Host "Waiting for node4 to join Up..."
$deadline = (Get-Date).AddSeconds(60)
do {
    Start-Sleep -Seconds 2
    $status = Invoke-JsonGet "/cluster/status"
} while (($status.upMembers.Count -lt 4) -and ((Get-Date) -lt $deadline))

Write-Host ("Up Members (" + $status.upMembers.Count + "): " + ($status.upMembers -join ", ")) -ForegroundColor Green

Write-Host "`n=== [4/4] Creating 6 new matches and observing shard rebalance + node4 placement ===" -ForegroundColor Cyan
Start-Sleep -Seconds 4
$extraMatches = 9..14 | ForEach-Object { "scale-$runId-$_" }
foreach ($m in $extraMatches) {
    Invoke-RestMethod -Method Post -Uri "$Gateway/matches/$m`?players=demo_anna,demo_luca&soldiers=2" `
        -Headers @{ Authorization = "Bearer $token" } | Out-Null
}

$allMatches = $initialMatches + $extraMatches
$placementsAfter = foreach ($m in $allMatches) {
    $info = Invoke-JsonGet "/matches/$m" $token
    [PSCustomObject]@{ MatchId = $m; HostNode = $info.hostNode; Turn = $info.snapshot.turn.owner }
}
$placementsAfter | Format-Table -AutoSize
Write-Host "Matches per node after scale-out (4-node cluster):" -ForegroundColor Yellow
$placementsAfter | Group-Object HostNode | Select-Object Name, Count | Format-Table -AutoSize
