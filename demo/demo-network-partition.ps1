# Demonstration 3: Network Partition and Split-Brain Resolution (keep-majority)
$ErrorActionPreference = "Stop"
$Gateway = "http://127.0.0.1:8080"
$Network = "parabellum-net"
$MinorityContainer = "parabellum-node3"
$MinorityAddress   = "pekko://ParabellumCluster@node3:2553"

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

function Invoke-DockerQuiet([string[]]$DockerArgs) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        & docker @DockerArgs *> $null
    } finally {
        $ErrorActionPreference = $prev
    }
}

# Ensure a clean 3-node quorum (stop optional node4 if it was started in Demo 1)
Invoke-DockerQuiet @("compose", "--profile", "scaleout", "stop", "node4")
Invoke-DockerQuiet @("start", $MinorityContainer)

Write-Host "`n=== [1/4] Verifying 3-node quorum before network partition ===" -ForegroundColor Cyan
$deadline = (Get-Date).AddSeconds(45)
do {
    Start-Sleep -Seconds 2
    try { $status = Invoke-JsonGet "/cluster/status" } catch { continue }
} while ((($status.upMembers.Count -lt 3) -or -not ($status.upMembers -contains $MinorityAddress)) -and ((Get-Date) -lt $deadline))

Write-Host ("Up Members: " + ($status.upMembers -join ", ")) -ForegroundColor Green

$token = Register-And-Login "demo_anna"
$null  = Register-And-Login "demo_luca"
$runId = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$matchId = "partition-$runId"
Invoke-RestMethod -Method Post -Uri "$Gateway/matches/$matchId`?players=demo_anna,demo_luca&soldiers=2" `
    -Headers @{ Authorization = "Bearer $token" } | Out-Null
$before = Invoke-JsonGet "/matches/$matchId" $token
Write-Host "Active match '$matchId' hosted on $($before.hostNode)"

Write-Host "`n=== [2/4] Injecting network partition: isolating $MinorityContainer from $Network ===" -ForegroundColor Red
$since = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
docker network disconnect $Network $MinorityContainer

Write-Host "Observing Failure Detector & Split-Brain Resolver on majority partition {node1, node2}..."
$deadline = (Get-Date).AddSeconds(35)
$sawUnreachable = $false
do {
    Start-Sleep -Seconds 2
    try {
        $status = Invoke-JsonGet "/cluster/status"
        if ($status.unreachable.Count -gt 0 -and -not $sawUnreachable) {
            $sawUnreachable = $true
            Write-Host ("Failure Detector marked unreachable: " + ($status.unreachable -join ", ")) -ForegroundColor Yellow
        }
    } catch {
        continue
    }
} while ((($status.upMembers -contains $MinorityAddress) -or ($status.unreachable -contains $MinorityAddress)) -and ((Get-Date) -lt $deadline))

Write-Host ("Majority partition Up Members after SBR decision: " + ($status.upMembers -join ", ")) -ForegroundColor Green

Write-Host "`n=== [3/4] Inspecting isolated minority node ($MinorityContainer) SBR logs & state ===" -ForegroundColor Cyan
Start-Sleep -Seconds 3
$containerState = docker inspect -f "{{.State.Status}}" $MinorityContainer
Write-Host "Isolated minority container status: $containerState"
Write-Host "Recent SBR / cluster log lines from isolated $MinorityContainer`:" -ForegroundColor Yellow
$prev = $ErrorActionPreference
$ErrorActionPreference = "Continue"
$minorityLogs = & docker logs --since $since $MinorityContainer 2>&1
$ErrorActionPreference = $prev
$minorityLogs | Select-String -Pattern "SplitBrainResolver|SBR|Down|Exiting|Shutting down|unreachable" | Select-Object -Last 12 | ForEach-Object { Write-Host "  $_" }

$after = $null
for ($attempt = 1; $attempt -le 6; $attempt++) {
    try {
        $after = Invoke-JsonGet "/matches/$matchId" $token
        break
    } catch {
        Start-Sleep -Seconds 2
    }
}
if ($null -eq $after) { throw "Match '$matchId' did not recover on majority partition" }
Write-Host "`nMatch '$matchId' remains available on majority node: $($after.hostNode) (turn: $($after.snapshot.turn.owner))" -ForegroundColor Green

Write-Host "`n=== [4/4] Healing network partition and rejoining $MinorityContainer ===" -ForegroundColor Cyan
Invoke-DockerQuiet @("network", "connect", "--alias", "node3", "--alias", "parabellum-node", $Network, $MinorityContainer)
Invoke-DockerQuiet @("start", $MinorityContainer)
Write-Host "Network healed and $MinorityContainer restarted."
