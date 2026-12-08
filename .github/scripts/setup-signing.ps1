# One-time fixed APK signing setup. Run in Windows PowerShell with GitHub CLI and JDK installed.
# The private key is generated locally, never committed, and uploaded as encrypted Actions secrets.
[CmdletBinding()]
param(
    [string]$KeyStorePath = (Join-Path $HOME ".dat-signing/release.jks"),
    [string]$KeyAlias = "dat-release"
)

$ErrorActionPreference = "Stop"
$repo = "LoranaAurelia/DiscordAutoTranslate"
$KeyStorePath = [System.IO.Path]::GetFullPath($KeyStorePath)
$required = @("KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_ALIAS")
if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
    throw "Install GitHub CLI (winget install GitHub.cli), then run gh auth login."
}
if (-not (Get-Command keytool -ErrorAction SilentlyContinue)) {
    throw "Install JDK 17 or newer and ensure keytool is on PATH."
}
& gh auth status
if ($LASTEXITCODE -ne 0) { throw "Run gh auth login before continuing." }

$varsJson = & gh variable list -R $repo --json name,value
if ($LASTEXITCODE -ne 0) { throw "Could not read repository variables; check GitHub permissions." }
$pins = @($varsJson | ConvertFrom-Json | Where-Object { $_.name -eq "SIGNING_CERT_SHA256" })
$pin = ""
if ($pins.Count -eq 1) { $pin = ([string]$pins[0].value).Trim().ToLowerInvariant() }
if ($pins.Count -gt 1 -or ($pins.Count -eq 1 -and $pin -notmatch '^[0-9a-f]{64}$')) {
    throw "Existing certificate pin is invalid. Refusing to replace it."
}

$secretsJson = & gh secret list -R $repo --app actions --json name
if ($LASTEXITCODE -ne 0) { throw "Could not read repository secret names; check GitHub permissions." }
$existing = @($secretsJson | ConvertFrom-Json | Where-Object { $_.name -in $required })
$hasKey = Test-Path -LiteralPath $KeyStorePath -PathType Leaf
if (-not $pin -and $existing.Count -gt 0) {
    throw "Signing secrets already exist but no pin is set. Manually verify and pin the existing certificate; do not replace its key."
}
if ($pin -and -not $hasKey) {
    throw "A certificate is already pinned. Restore the original keystore backup instead of generating another key."
}
if ($KeyAlias -notmatch '^[A-Za-z0-9_-]+$') { throw "Use an alphanumeric key alias (hyphens/underscores are OK)." }

$secure = Read-Host "Keystore password (16+ ASCII letters/digits/hyphens/underscores; keep it in your password manager)" -AsSecureString
$ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
try {
    $password = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
}
if ($password -notmatch '^[A-Za-z0-9_-]{16,128}$') {
    throw "Use a strong password of 16-128 permitted characters."
}
if (-not $hasKey) {
    $confirm = Read-Host "Confirm password" -AsSecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($confirm)
    try {
        if ([Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) -cne $password) { throw "Passwords do not match." }
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
    }
}

$env:DAT_KEYSTORE_PASSWORD = $password
$cert = [System.IO.Path]::GetTempFileName()
try {
    if (-not $hasKey) {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $KeyStorePath) | Out-Null
        & keytool -genkeypair -storetype JKS -keystore $KeyStorePath -alias $KeyAlias -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity 10000 -dname "CN=DiscordAutoTranslate LoranaAurelia" -storepass:env DAT_KEYSTORE_PASSWORD -keypass:env DAT_KEYSTORE_PASSWORD
        if ($LASTEXITCODE -ne 0) { throw "Key generation failed. Check the key file before retrying." }
    }
    & keytool -exportcert -keystore $KeyStorePath -alias $KeyAlias -storepass:env DAT_KEYSTORE_PASSWORD -file $cert
    if ($LASTEXITCODE -ne 0) { throw "Could not export certificate from the original keystore." }
    $fingerprint = (Get-FileHash -LiteralPath $cert -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($pin -and $fingerprint -cne $pin) {
        throw "Certificate differs from the pinned identity. No remote secrets were changed."
    }
    # Pin first so any interrupted upload can be resumed using only this exact local key.
    if (-not $pin) {
        & gh variable set SIGNING_CERT_SHA256 -R $repo --body $fingerprint
        if ($LASTEXITCODE -ne 0) { throw "Could not pin the certificate." }
    }
    [Convert]::ToBase64String([IO.File]::ReadAllBytes($KeyStorePath)) | & gh secret set KEYSTORE_BASE64 -R $repo --app actions
    if ($LASTEXITCODE -ne 0) { throw "Keystore upload failed; rerun with the same local file." }
    $password | & gh secret set KEYSTORE_PASSWORD -R $repo --app actions
    if ($LASTEXITCODE -ne 0) { throw "Password upload failed; rerun with the same local file." }
    $KeyAlias | & gh secret set KEY_ALIAS -R $repo --app actions
    if ($LASTEXITCODE -ne 0) { throw "Alias upload failed; rerun with the same local file." }
    Write-Host "Pinned signing certificate SHA-256: $fingerprint"
    Write-Host "Back up this keystore securely and retain the password: $KeyStorePath"
    & gh workflow run build.yml -R $repo --ref main -f build_type=Debug
    if ($LASTEXITCODE -ne 0) { throw "Signing is configured, but the build was not dispatched. Run the Build module APK workflow manually." }
    Write-Host "Fixed signing configured. See https://github.com/LoranaAurelia/DiscordAutoTranslate/actions"
} finally {
    Remove-Item -LiteralPath $cert -ErrorAction SilentlyContinue
    Remove-Item Env:DAT_KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
    $password = $null
}
