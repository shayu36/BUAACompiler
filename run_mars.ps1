# Run MIPS assembly with Mars CLI (machine-path independent).
# Usage: .\run_mars.ps1 [mips-file, default mips.txt] [more Mars options...]
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$marsJar = Join-Path $scriptRoot 'tools\mars\mars-2026-BUAA.jar'
if (-not (Test-Path -LiteralPath $marsJar)) {
    Write-Host "[ERROR] Mars jar not found: $marsJar" -ForegroundColor Red
    exit 1
}
if ($args.Count -eq 0) { $marsArgs = @('mips.txt') } else { $marsArgs = $args }
& java -jar $marsJar --no-copyright @marsArgs
exit $LASTEXITCODE
