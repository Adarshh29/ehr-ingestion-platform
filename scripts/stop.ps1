$ErrorActionPreference = 'Stop'
Push-Location (Split-Path $PSScriptRoot -Parent)
try {
    # Preserve database and broker volumes, including restart-recovery evidence.
    docker compose down
    if ($LASTEXITCODE -ne 0) { throw 'Docker Compose shutdown failed.' }
} finally { Pop-Location }
