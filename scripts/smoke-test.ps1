param(
    [string]$BaseUrl = "http://localhost:8080"
)

$ErrorActionPreference = "Stop"
$base = $BaseUrl.TrimEnd('/')
Write-Host "Running Krikbuzz Live smoke test against $base ..." -ForegroundColor Cyan

function Pass($msg) { Write-Host "  [PASS] $msg" -ForegroundColor Green }
function Fail($msg) { Write-Host "  [FAIL] $msg" -ForegroundColor Red; exit 1 }

# 1. Health check
$health = Invoke-RestMethod -Uri "$base/api/health" -Method Get
if ($health.status -ne "ok") { Fail "GET /api/health returned $($health | ConvertTo-Json -Compress)" }
Pass "GET /api/health ok (aiProvider=$($health.aiProvider), wsClients=$($health.wsClients))"

# 2. Matches & replay endpoint
$matches = Invoke-RestMethod -Uri "$base/api/matches" -Method Get
if (-not $matches.matches -or $matches.matches.Count -lt 1) { Fail "No matches returned" }
$demo = $matches.matches | Where-Object { $_.matchId -eq "demo" } | Select-Object -First 1
if (-not $demo) { Fail "Match 'demo' not found in /api/matches" }
Pass "GET /api/matches found 'demo' ($($demo.runs)/$($demo.wickets) in $($demo.overs) ov)"

$balls = Invoke-RestMethod -Uri "$base/api/matches/demo/balls?since=0" -Method Get
if (-not $balls.balls -or $balls.balls.Count -lt 1) { Fail "No balls returned for demo" }
$prevSeq = 0
foreach ($b in $balls.balls) {
    if ($b.seq -le $prevSeq) { Fail "Non-monotonic seq detected: $($b.seq) after $prevSeq" }
    $prevSeq = $b.seq
}
Pass "GET /api/matches/demo/balls monotonic seq up to #$prevSeq"

# 3. Signup fresh fan user
$email = "smoke_$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds())@example.com"
$signupBody = @{ email = $email; password = "SmokeTest@123"; name = "Smoke Fan" } | ConvertTo-Json
$auth = Invoke-RestMethod -Uri "$base/api/auth/signup" -Method Post -ContentType "application/json" -Body $signupBody
if (-not $auth.token -or $auth.user.role -ne "fan") { Fail "Signup did not return fan token" }
$headers = @{ Authorization = "Bearer $($auth.token)" }
Pass "POST /api/auth/signup created fan account"

# 4. Admin-only simulate check (fan must get 403)
try {
    Invoke-RestMethod -Uri "$base/api/matches/demo/simulate" -Method Post -Headers $headers -ContentType "application/json" -Body "{}" | Out-Null
    Fail "Fan should NOT be allowed to call /simulate"
} catch {
    $code = $_.Exception.Response.StatusCode.value__
    if ($code -ne 403) { Fail "Expected 403 for fan /simulate, got $code" }
    Pass "POST /api/matches/demo/simulate rejected fan with HTTP 403"
}

# 5. Ask the match (grounded + refusal)
$ask1 = Invoke-RestMethod -Uri "$base/api/matches/demo/ask" -Method Post -ContentType "application/json" -Body (@{ question = "What is the current score?" } | ConvertTo-Json)
if (-not $ask1.answer) { Fail "Empty answer from /ask" }
Pass "POST /api/matches/demo/ask answered score question"

$ask2 = Invoke-RestMethod -Uri "$base/api/matches/demo/ask" -Method Post -ContentType "application/json" -Body (@{ question = "What is the weather forecast tomorrow?" } | ConvertTo-Json)
if ($ask2.answer -notmatch "only answer using the live match data") { Fail "Expected refusal for weather question, got: $($ask2.answer)" }
Pass "POST /api/matches/demo/ask refused out-of-scope weather question"

# 6. Moderation (cricket word allowed, abuse 422)
$okChat = Invoke-RestMethod -Uri "$base/api/matches/demo/chat" -Method Post -Headers $headers -ContentType "application/json" -Body (@{ text = "This pitch might die in the second half at MCG!" } | ConvertTo-Json)
if (-not $okChat.message.id) { Fail "Normal cricket chat was unexpectedly blocked" }
Pass "POST /api/matches/demo/chat allowed normal cricket terms"

try {
    Invoke-RestMethod -Uri "$base/api/matches/demo/chat" -Method Post -Headers $headers -ContentType "application/json" -Body (@{ text = "you are a stupid idiot" } | ConvertTo-Json) | Out-Null
    Fail "Abusive chat should have returned 422"
} catch {
    $code = $_.Exception.Response.StatusCode.value__
    if ($code -ne 422) { Fail "Expected 422 for abusive chat, got $code" }
    Pass "POST /api/matches/demo/chat blocked abuse with HTTP 422"
}

# 7. Leaderboard endpoint
$lb = Invoke-RestMethod -Uri "$base/api/matches/demo/leaderboard" -Method Get
Pass "GET /api/matches/demo/leaderboard ok ($($lb.leaderboard.Count) entries)"

Write-Host "`nAll smoke checks passed against $base!" -ForegroundColor Green
