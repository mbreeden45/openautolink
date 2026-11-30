# Windows version of set-signing-secrets.sh. Run in PowerShell on YOUR computer:
#   .\scripts\cpc200\set-signing-secrets.ps1 -Keystore C:\path\upload-key.jks
# Needs the GitHub CLI (winget install GitHub.cli, then: gh auth login).
param(
  [Parameter(Mandatory = $true)][string]$Keystore,
  [string]$Repo = "mbreeden45/openautolink",
  [string]$Branch = "claude/carlinkit-cpc200-backend-dsd2tw"
)
$ErrorActionPreference = "Stop"
if (-not (Get-Command gh -ErrorAction SilentlyContinue)) { throw "Install the GitHub CLI: winget install GitHub.cli" }
gh auth status *> $null; if ($LASTEXITCODE -ne 0) { gh auth login }
if (-not (Test-Path $Keystore)) { throw "No such file: $Keystore" }

$alias = Read-Host "Key alias [upload]"; if (-not $alias) { $alias = "upload" }
$sec = Read-Host "Keystore password (also used as the key password)" -AsSecureString
$pw = [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec))

if (Get-Command keytool -ErrorAction SilentlyContinue) {
  keytool -list -keystore $Keystore -storepass $pw -alias $alias *> $null
  if ($LASTEXITCODE -ne 0) { throw "Password or alias is wrong for $Keystore - nothing was uploaded." }
  Write-Host "Keystore, alias and password check out."
}

# --body, not a pipe: PowerShell appends a newline when piping to native programs.
$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path $Keystore)))
gh secret set UPLOAD_KEYSTORE_BASE64 -R $Repo --body $b64
gh secret set UPLOAD_KEY_PASSWORD -R $Repo --body $pw
gh secret set UPLOAD_KEY_ALIAS -R $Repo --body $alias
$pw = $null
gh secret list -R $Repo

$go = Read-Host "Start a signed CPC200 build now? [Y/n]"
if ($go -ne "n") { gh workflow run cpc200.yml -R $Repo --ref $Branch; Write-Host "Started: https://github.com/$Repo/actions/workflows/cpc200.yml" }
