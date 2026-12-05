# Démo du sprint 5 (Windows) : publie l'état d'une place comme le Raspberry Pi (contrat §5.1),
# sur parking/P1/spots/<id>, en retain et QoS 1, avec le compte MQTT « pi ».
# Même fonctionnement que publish-spot.sh : mosquitto_pub tourne dans le conteneur mqtt,
# et le mot de passe du compte pi n'est jamais affiché.
#
# Usage (depuis la racine du dépôt, pile lancée) :
#   .\server\scripts\publish-spot.ps1 A3 occupied
#   .\server\scripts\publish-spot.ps1 A3 free 2026-12-01T10:02:11Z
param(
    [Parameter(Mandatory = $true)][ValidatePattern('^[A-Za-z0-9_-]+$')][string]$Spot,
    [Parameter(Mandatory = $true)][ValidateSet('free', 'occupied')][string]$State,
    [ValidatePattern('^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$')]
    [string]$Since = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ"),
    [string]$Parking = "P1"
)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")     # dossier server/

$topic = "parking/$Parking/spots/$Spot"
$message = '{"spot":"' + $Spot + '","state":"' + $State + '","since":"' + $Since + '"}'

if (Test-Path "certs/ca.pem") {
    $hostName = "localhost"; $caOption = "--cafile /mosquitto/certs/ca.pem"
} else {
    $line = Select-String -Path ".env" -Pattern '^DOMAIN=' | Select-Object -First 1
    if ($null -eq $line) { throw "DOMAIN manquant dans server/.env" }
    $hostName = $line.Line.Substring(7).Trim('"'); $caOption = "--capath /etc/ssl/certs"
}

# Windows PowerShell 5.1 enlève les guillemets des arguments passés à docker.exe : le JSON passe en base64,
# et la commande sh n'en contient aucun (ni le JSON ni le mot de passe n'ont d'espace).
$encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($message))
docker compose exec -T -e "HOST=$hostName" -e "CA_OPTION=$caOption" -e "TOPIC=$topic" -e "MESSAGE_B64=$encoded" mqtt `
    sh -c 'mosquitto_pub -h $HOST -p 8883 $CA_OPTION -u pi -P $MQTT_PASSWORD_PI -q 1 -r -t $TOPIC -m $(echo $MESSAGE_B64 | base64 -d)'
if ($LASTEXITCODE -ne 0) { throw "mosquitto_pub a échoué (code $LASTEXITCODE)" }

Write-Output "Publié sur ${topic} : $message"
