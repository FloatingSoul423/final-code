param(
    [Parameter(Mandatory)][string]$Repository,
    [Parameter(Mandatory)][string]$Revision,
    [Parameter(Mandatory)][string]$PythonDeps,
    [Parameter(Mandatory)][string]$JavaBin,
    [string]$Output = (Join-Path $PSScriptRoot 'query-baseline.json')
)

$ErrorActionPreference = 'Stop'
$repositoryPath = (Resolve-Path -LiteralPath $Repository).Path
$jar = Join-Path $repositoryPath 'services/query-service/target/query-service-0.2.0.jar'
if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) {
    throw "Packaged Query service is missing at $jar"
}
$env:Path = (Resolve-Path -LiteralPath $JavaBin).Path + ';' + $env:Path
$env:PYTHONPATH = (Resolve-Path -LiteralPath $PythonDeps).Path
$env:PYTHONUTF8 = '1'
$env:PYTHONDONTWRITEBYTECODE = '1'
$env:CN_KUZU_SMOKE_PG_PASSWORD = 'cn_kuzu_ci_fixture'
$id = docker run --rm --detach --publish '127.0.0.1::5432' --env 'POSTGRES_DB=cn_kuzu_smoke' --env 'POSTGRES_USER=cn_smoke' --env 'POSTGRES_PASSWORD=cn_kuzu_ci_fixture' --env 'POSTGRES_INITDB_ARGS=--locale=C --encoding=UTF8' --health-cmd 'pg_isready -U cn_smoke -d cn_kuzu_smoke' --health-interval 2s --health-timeout 3s --health-retries 10 postgres:16-alpine
if ($LASTEXITCODE -ne 0 -or $id -notmatch '^[0-9a-f]{64}$') {
    throw 'Could not start the isolated PostgreSQL fixture'
}
try {
    $ready = $false
    for ($attempt = 0; $attempt -lt 15; $attempt++) {
        if ((docker inspect --format '{{.State.Health.Status}}' $id) -eq 'healthy') {
            $ready = $true
            break
        }
        Start-Sleep -Seconds 2
    }
    if (-not $ready) { throw 'PostgreSQL fixture did not become healthy' }
    $mapping = docker port $id 5432/tcp
    if ($mapping -notmatch '^127\.0\.0\.1:(\d+)$') { throw "Unexpected port mapping $mapping" }
    python -u (Join-Path $PSScriptRoot 'run_query_baseline.py') --repo $repositoryPath --jar $jar --scratch (Join-Path $PSScriptRoot 'runs') --output $Output --revision $Revision --pg-port $Matches[1]
    $result = $LASTEXITCODE
} finally {
    docker stop $id | Out-Null
}
exit $result
