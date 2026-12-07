[CmdletBinding()]
param([string]$RequestId, [string]$VerificationCode, [switch]$Deny)

$ErrorActionPreference = 'Stop'
if ($RequestId -cnotmatch '\Aapr_[0-9a-f]{32}\z' -or $VerificationCode -cnotmatch '\A[0-9]{6}\z') {
    [Console]::Error.WriteLine('Usage: deploy\approve-login.ps1 <requestId> <verificationCode> [-Deny]')
    exit 2
}

$action = if ($Deny) { 'DENY' } else { 'APPROVE' }
Push-Location -LiteralPath $PSScriptRoot
try {
    & docker compose --env-file .env -f docker-compose.yml exec -T backend java -cp /opt/oriva/health AdminApproveLogin $RequestId $VerificationCode $action
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
