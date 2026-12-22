param(
    [string]$Mensaje = "Actualización de respaldo $(Get-Date -Format 'yyyy-MM-dd HH:mm')"
)

$gitBinDir = "C:\Program Files\Git\cmd"
if ((Test-Path $gitBinDir) -and ($env:PATH -notlike "*$gitBinDir*")) {
    $env:PATH = "$gitBinDir;$env:PATH"
}

Set-Location $PSScriptRoot

git add -A
$status = git status --porcelain
if (-not $status) {
    Write-Host "No hay cambios pendientes para respaldar." -ForegroundColor Yellow
    git push -u origin main
    exit $LASTEXITCODE
}

git commit -m $Mensaje
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

git push -u origin main
if ($LASTEXITCODE -eq 0) {
    Write-Host "Respaldo subido correctamente a GitHub." -ForegroundColor Green
}
