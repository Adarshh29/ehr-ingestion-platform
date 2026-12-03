param([ValidateSet('FHIR_JSON', 'HL7_V2')][string]$Format = 'FHIR_JSON')
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$baseUrl = if ($env:EHR_INTAKE_URL) { $env:EHR_INTAKE_URL } else { 'http://127.0.0.1:8080' }
$resultUrl = if ($env:EHR_NORMALIZATION_URL) { $env:EHR_NORMALIZATION_URL } else { 'http://127.0.0.1:8081' }
$apiKey = if ($env:EHR_API_KEY) { $env:EHR_API_KEY } else { 'local-demo-key' }
$sample = if ($Format -eq 'FHIR_JSON') { 'patient.json' } else { 'patient.hl7' }
$payload = Get-Content -LiteralPath (Join-Path $projectRoot "samples\$sample") -Raw
$headers = @{ 'X-API-Key' = $apiKey; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
$body = @{ format = $Format; payload = $payload } | ConvertTo-Json -Compress
$job = Invoke-RestMethod -Method Post -Uri "$baseUrl/v1/ingestion-jobs" -Headers $headers -ContentType 'application/json' -Body $body
$job | ConvertTo-Json
$deadline = [DateTime]::UtcNow.AddSeconds(90)
do {
    Start-Sleep -Milliseconds 300
    $status = Invoke-RestMethod -Uri "$baseUrl/v1/ingestion-jobs/$($job.jobId)" -Headers $headers
} while ($status.status -eq 'QUEUED' -and [DateTime]::UtcNow -lt $deadline)
$status | ConvertTo-Json
if ($status.status -eq 'QUEUED') { throw 'Job did not finish within 90 seconds.' }
Invoke-RestMethod -Uri "$resultUrl/v1/results/$($job.jobId)" -Headers $headers | ConvertTo-Json -Depth 8
if ($status.status -ne 'SUCCEEDED') { throw "Job ended in $($status.status)." }
