# 在本机核对已保存的逻辑快照、冷备和两次独立查询的结果。
param([Parameter(Mandatory)][string]$Directory)
$ErrorActionPreference = 'Stop'
foreach ($pair in @(
    @{File='source.sql.gz'; Manifest='source.sha256'},
    @{File='before-lab.tar.gz'; Manifest='before-lab.sha256'}
)) {
    $manifest = Get-Content -LiteralPath (Join-Path $Directory "out/$($pair.Manifest)") -Raw
    $parts = $manifest.Trim() -split '\s+'
    if ($parts.Count -ne 2 -or $parts[1] -cne $pair.File -or $parts[0] -notmatch '^[0-9a-f]{64}$') {
        throw "校验清单无效 $($pair.Manifest)"
    }
    $hash = Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $Directory "out/$($pair.File)")
    if ($hash.Hash -ne $parts[0]) { throw "校验失败 $($pair.File)" }
    Write-Output "$($pair.File) SHA256 OK"
}
$first = Get-Content -LiteralPath (Join-Path $Directory 'before.tsv')
$second = Get-Content -LiteralPath (Join-Path $Directory 'clone.tsv')
if ($first.Count -ne 13 -or (Compare-Object $first $second -SyncWindow 0)) {
    throw '逻辑恢复与冷备恢复的核对结果不完整或有差异'
}
Write-Output '两次恢复记录的 13 组指标一致'
