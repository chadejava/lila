# chessmen: Queen Odds research export to YUDIS (TASK #027 phase 1.1, development only).
#
# Incremental: asks Bima (dev) for finished Queen Odds games not yet in the research folder, copies them here and
# rebuilds the index. Read-only on Bima (MongoDB is only read, through the statistics MCP's functions).
#
#   powershell -ExecutionPolicy Bypass -File C:\Users\Administrator\source\lila-fork\lila\chessmen\tools\export-queen-odds.ps1
#   add -All to export every game again (e.g. after a fix in the export, TASK #027 phase 1.2: FEN in the PGN)
#
# Research folder (outside every website folder): C:\Users\Administrator\source\lila-fork\docs\research\queen-odds
#   INDEX.md / index.json       one line per game
#   games\<gameId>\             game.pgn, game.json, decisions.json, summary.json
#   configs\<version>.json      the CI settings versions the games used
param(
    [string]$Out = 'C:\Users\Administrator\source\lila-fork\docs\research\queen-odds',
    [int]$Days = 365,
    [switch]$All
)
$ErrorActionPreference = 'Stop'
$key = 'C:\Users\Administrator\.ssh\id_ed25519_bima'
$bima = 'isnusun@108.224.130.162'
$tmp = Join-Path $env:TEMP 'qo-export'
New-Item -ItemType Directory -Force $Out, "$Out\games", $tmp | Out-Null

# 1. the games already here
$known = Join-Path $tmp 'known.txt'
$names = if ($All) { @() } else { Get-ChildItem "$Out\games" -Directory -ErrorAction SilentlyContinue | ForEach-Object Name }
@($names) -join "`n" |
    Set-Content -Path $known -Encoding ascii -NoNewline
& scp -q -i $key $known "${bima}:lila-fork/qo-known.txt"
if ($LASTEXITCODE -ne 0) { throw 'copy to Bima failed' }

# 2. export the new ones on Bima and pack them
$remote = 'set -e; cd ~/lila-fork; rm -rf qo-export qo-export.tgz; mkdir qo-export; ' +
    'CM_ENV=dev CM_HOST=dev.chess.men CM_TOOLS=$HOME/lila-fork/lila/chessmen/tools ' +
    "mcp-venv/bin/python lila/chessmen/tools/qo_research_export.py --out qo-export --known qo-known.txt --days $Days; " +
    'tar czf qo-export.tgz -C qo-export .'
& ssh -i $key $bima $remote 2>&1 | Where-Object { $_ -notmatch 'post-quantum|store now|openssh.com/pq' }
if ($LASTEXITCODE -ne 0) { throw 'export on Bima failed' }

# 3. bring them here
$tgz = Join-Path $tmp 'qo-export.tgz'
& scp -q -i $key "${bima}:lila-fork/qo-export.tgz" $tgz
if ($LASTEXITCODE -ne 0) { throw 'copy from Bima failed' }
& tar -xzf $tgz -C $Out
& ssh -i $key $bima 'rm -rf ~/lila-fork/qo-export ~/lila-fork/qo-export.tgz ~/lila-fork/qo-known.txt' 2>$null

# 4. the index of every game here
$rows = Get-ChildItem "$Out\games" -Directory | ForEach-Object {
    $f = Join-Path $_.FullName 'summary.json'
    if (Test-Path $f) { Get-Content $f -Raw | ConvertFrom-Json }
} | Sort-Object { $_.createdAt } -Descending
$rows | ConvertTo-Json -Depth 8 | Set-Content "$Out\index.json" -Encoding utf8
$md = @('# Queen Odds research sample (development)', '',
    "Exported $(Get-Date -Format 'yyyy-MM-dd HH:mm') from dev.chess.men. $(@($rows).Count) games. " +
    'Per game: `games/<id>/game.pgn`, `game.json`, `decisions.json`, `summary.json`; settings in `configs/`. ' +
    'Field meanings: `docs/QUEEN_ODDS.md` section 5 and `conventions` in each decisions.json.', '',
    '| Game | Created (UTC) | Computer | Time | Plies | Result | Sources | Book | Transition | Decisions | Missing |',
    '|---|---|---|---|---|---|---|---|---|---|---|')
foreach ($r in $rows) {
    $src = if ($r.sources) { ($r.sources.PSObject.Properties | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', ' } else { '' }
    $bk = if ($r.bookStatus) { ($r.bookStatus.PSObject.Properties | ForEach-Object { "$($_.Name) $($_.Value)" }) -join ', ' } else { '' }
    $tr = if ($r.transition) { "$($r.transition.reason) @ move $($r.transition.atAiMove)" } else { '' }
    $md += "| [$($r.gameId)](games/$($r.gameId)/) | $($r.createdAt) | $($r.aiColor) | $($r.timeControl) | $($r.plies) | " +
        "$($r.result) ($($r.termination)) | $src | $bk | $tr | $($r.decisionCount) | $(@($r.missingDecisionPlies).Count) |"
}
$md -join "`n" | Set-Content "$Out\INDEX.md" -Encoding utf8
Write-Output "Research folder: $Out ($(@($rows).Count) games)"
