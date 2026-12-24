# Makes the private key that signs Halflight's public releases. Run it once, on your own computer.
# This one is for Windows and uses only what Windows already has.
#
# It leaves a folder called halflight-key in your user folder. Copy that folder somewhere safe.
# Without it nobody can ever make another update, and anyone who has it can make one in your name.
param([string]$Folder = (Join-Path $HOME 'halflight-key'), [string]$Repo = 'wheezyturbo/halflight')
$ErrorActionPreference = 'Stop'
if (Test-Path $Folder) { Write-Host "$Folder is already there. Nothing was changed."; exit 1 }

$bytes = New-Object byte[] 24
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
$random.GetBytes($bytes)
$pass = -join ($bytes | ForEach-Object { $_.ToString('x2') })

New-Item -ItemType Directory -Path $Folder | Out-Null
$Folder = (Resolve-Path $Folder).ProviderPath
$file = Join-Path $Folder 'halflight.p12'
Write-Host 'Making the key. This can take a minute on a slow computer.'
$cert = New-SelfSignedCertificate -Type Custom -Subject 'CN=Halflight' -KeyAlgorithm RSA -KeyLength 4096 -HashAlgorithm SHA256 `
    -KeyUsage DigitalSignature -KeyExportPolicy Exportable -CertStoreLocation 'Cert:\CurrentUser\My' -NotAfter (Get-Date).AddYears(40)
try {
    Export-PfxCertificate -Cert $cert -FilePath $file -Password (ConvertTo-SecureString $pass -AsPlainText -Force) | Out-Null
} finally {
    # Windows kept a copy while making it. The folder holds the only one from here on.
    Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)" -DeleteKey
}
$text = [Convert]::ToBase64String([IO.File]::ReadAllBytes($file))
[IO.File]::WriteAllText((Join-Path $Folder 'password.txt'), "$pass`n")
[IO.File]::WriteAllText((Join-Path $Folder 'for-github.txt'), $text)
Write-Host "Made the key in $Folder"
if ($env:NO_UPLOAD) { exit 0 }

$page = "https://github.com/$Repo/settings/secrets/actions/new"
function Add-Secret($name, $value) {
    Set-Clipboard -Value $value
    Start-Process $page
    Write-Host ''
    Write-Host "A GitHub page just opened. Type this name:  $name"
    Write-Host 'Click in the Secret box, press Ctrl+V, then press Add secret.'
    Read-Host 'Press Enter here when it is saved' | Out-Null
}
Add-Secret 'HALFLIGHT_KEY' $text
Add-Secret 'HALFLIGHT_KEY_PASS' $pass
Set-Clipboard -Value ' '
Write-Host ''
Write-Host "Done. Now copy $Folder somewhere safe."
