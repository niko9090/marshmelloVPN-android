# Rilascio di marshmelloVPN per Android su GitHub.
#
# Uso (dalla cartella del progetto, con un JDK 17 o più recente, Android SDK e gh autenticato):
#   .\scripts\release.ps1 -Version 1.0.1
#   (facoltativo) -Notes "Novità di questa versione"; altrimenti la sezione «## X.Y.Z» di CHANGELOG.md
#   (facoltativo) -SoloLocale: fa versione, prove, APK e SHA256SUMS.txt ma NON fa commit, tag, push né release
#
# Passi: controlli → versioneApp in gradle.properties (versionName X.Y.Z, versionCode major*10000+minor*100+patch)
# → prove JVM → assembleRelease → dist\marshmelloVPN-X.Y.Z.apk + dist\SHA256SUMS.txt → commit «Versione X.Y.Z»
# → tag vX.Y.Z → push → gh release create con APK e SHA256SUMS.txt (li usa l'aggiornamento dentro l'app).
#
# Firma: chiave in %USERPROFILE%\.marshmellovpn-android.jks (alias «marshmellovpn») e password in
# %USERPROFILE%\.marshmellovpn-android.pass, fuori dal repository. Senza la chiave lo script si ferma: un APK non
# firmato non si installa e non aggiorna quello già installato.
#
# Se il repository GitHub non esiste ancora lo crea (pubblico) con il primo push: va fatto solo da chi gestisce il
# progetto, dopo aver controllato che nel repository non ci siano dati privati.
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Notes,
    [switch]$SoloLocale
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$repo = 'niko9090/marshmelloVPN-android'
$tag = "v$Version"
$apkName = "marshmelloVPN-$Version.apk"

# Note della release: la sezione «## X.Y.Z» di CHANGELOG.md seguita dalle istruzioni di installazione.
function Get-ReleaseNotes([string]$ver) {
    $changelog = Join-Path $root 'CHANGELOG.md'
    if (-not (Test-Path $changelog)) { throw "CHANGELOG.md non trovato: impossibile ricavare le note della versione $ver (oppure passare -Notes)." }
    $text = Get-Content -LiteralPath $changelog -Raw -Encoding UTF8
    $pattern = '(?ms)^## ' + [regex]::Escape($ver) + '\s*$(.*?)(?=^## |\z)'   # apici singoli: $( non è un'espressione
    $m = [regex]::Match($text, $pattern)
    if (-not $m.Success -or -not $m.Groups[1].Value.Trim()) {
        throw "Nel CHANGELOG.md manca la sezione «## $ver» (o è vuota): aggiungerla prima del rilascio (oppure passare -Notes)."
    }
    $body = $m.Groups[1].Value.Trim()
    return $body + "`n`n---`n**Installazione:** scarica ``$apkName`` sul telefono e aprilo (Android chiede di consentire " +
        "l'installazione da questa fonte). Se marshmelloVPN è già installata si aggiorna da sola: compare la striscia " +
        "«Scarico marshmelloVPN $ver…»."
}

# Un JDK che funzioni davvero (un JAVA_HOME senza bin\java.exe fa fallire Gradle): JAVA_HOME se è buono, poi i JDK 17
# scaricati da Gradle, poi Eclipse Adoptium 21. Imposta JAVA_HOME per questa sessione.
function Find-Jdk {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $gradleJdks = Join-Path $env:USERPROFILE '.gradle\jdks'
    if (Test-Path $gradleJdks) {
        $candidates += Get-ChildItem -LiteralPath $gradleJdks -Directory -Filter '*17*' | Sort-Object Name -Descending | ForEach-Object { $_.FullName }
    }
    $adoptium = 'C:\Program Files\Eclipse Adoptium'
    if (Test-Path $adoptium) {
        $candidates += Get-ChildItem -LiteralPath $adoptium -Directory -Filter 'jdk-21*' | Sort-Object Name -Descending | ForEach-Object { $_.FullName }
    }
    foreach ($c in $candidates) {
        if (-not (Test-Path (Join-Path $c 'bin\java.exe'))) { continue }
        # Serve Java 17 o più recente: il file «release» del JDK dice la versione (JAVA_VERSION="1.8.0_482" o "17.0.13").
        $release = Join-Path $c 'release'
        if (-not (Test-Path $release)) { continue }
        if ((Get-Content -LiteralPath $release -Raw) -notmatch 'JAVA_VERSION="(\d+)(?:\.(\d+))?') { continue }
        $javaMajor = if ($Matches[1] -eq '1') { [int]$Matches[2] } else { [int]$Matches[1] }
        if ($javaMajor -ge 17) { return $c }
    }
    throw 'Non trovo un JDK 17 o più recente che funzioni (JAVA_HOME, %USERPROFILE%\.gradle\jdks\*17*, C:\Program Files\Eclipse Adoptium\jdk-21*).'
}

function Run([string]$what, [scriptblock]$cmd) {
    Write-Host "==> $what" -ForegroundColor Cyan
    & $cmd
    if ($LASTEXITCODE -ne 0) { throw "$what non riuscito (codice $LASTEXITCODE)" }
}

# ---------- controlli ----------
if ($Version -notmatch '^(\d+)\.(\d+)\.(\d+)$') { throw "Versione non valida: «$Version» (atteso X.Y.Z, es. 1.0.1)" }
$major = [int]$Matches[1]; $minor = [int]$Matches[2]; $patch = [int]$Matches[3]
if ($minor -gt 99 -or $patch -gt 99) { throw 'minor e patch devono stare fra 0 e 99 (versionCode = major*10000+minor*100+patch)' }

$jks = Join-Path $env:USERPROFILE '.marshmellovpn-android.jks'
$pass = Join-Path $env:USERPROFILE '.marshmellovpn-android.pass'
if (-not (Test-Path $jks) -or -not (Test-Path $pass)) {
    throw "Manca la chiave di firma ($jks e $pass): senza firma l'APK non aggiorna quello installato."
}
$env:JAVA_HOME = Find-Jdk
Write-Host "JDK: $env:JAVA_HOME" -ForegroundColor DarkGray
foreach ($tool in @('git') + $(if ($SoloLocale) { @() } else { @('gh') })) {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { throw "Manca il comando $tool" }
}
$dirty = git status --porcelain
if ($dirty) { throw "Ci sono modifiche non salvate: fare commit o annullarle prima del rilascio.`n$($dirty -join "`n")" }
$branch = (git rev-parse --abbrev-ref HEAD).Trim()
if ($branch -ne 'main') { throw "Il rilascio si fa dal ramo main (ramo attuale: $branch)" }
if (git tag --list $tag) { throw "Il tag $tag esiste già: scegliere un'altra versione" }

$repoExists = $true
if (-not $SoloLocale) {
    gh repo view $repo 2>&1 | Out-Null
    $repoExists = ($LASTEXITCODE -eq 0)
    if ($repoExists) {
        if (-not ((git remote) -contains 'origin')) { git remote add origin "https://github.com/$repo.git" }
        git fetch --quiet --tags origin
        if ($LASTEXITCODE -ne 0) { throw 'git fetch non riuscito' }
        if (git ls-remote --tags origin "refs/tags/$tag") { throw "Il tag $tag esiste già su GitHub" }
        $behind = git rev-list --count 'HEAD..origin/main' 2>$null
        if ($behind -and [int]$behind -gt 0) { throw "Il ramo locale è indietro di $behind commit rispetto a origin/main: fare git pull" }
        gh release view $tag --repo $repo 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) { throw "La release $tag esiste già su GitHub" }
    }
    if (-not $Notes) { $Notes = Get-ReleaseNotes $Version }   # prima di compilare: un CHANGELOG mancante ferma subito
}

# ---------- versione ----------
$propsPath = Join-Path $root 'gradle.properties'
$props = Get-Content -LiteralPath $propsPath -Raw -Encoding UTF8
if ($props -notmatch '(?m)^versioneApp=(.+)$') { throw "versioneApp non trovato in $propsPath" }
$current = $Matches[1].Trim()
$changed = $current -ne $Version
if ($changed) {
    $props = $props -replace '(?m)^versioneApp=.*$', "versioneApp=$Version"
    [System.IO.File]::WriteAllText($propsPath, $props, (New-Object System.Text.UTF8Encoding($false)))
}

$dist = Join-Path $root 'dist'
$sums = Join-Path $dist 'SHA256SUMS.txt'
$apk = Join-Path $dist $apkName
try {
    if (Test-Path $dist) { Remove-Item -LiteralPath $dist -Recurse -Force }
    New-Item -ItemType Directory -Path $dist | Out-Null

    Run 'Prove JVM' { .\gradlew.bat --console=plain test }
    Run 'APK firmato (assembleRelease)' { .\gradlew.bat --console=plain assembleRelease }

    $built = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
    if (-not (Test-Path $built)) { throw "Manca $built (la firma è andata?)" }
    Copy-Item -LiteralPath $built -Destination $apk

    # ---------- SHA256SUMS.txt (formato di sha256sum: «<hash>  <nome>») ----------
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $apk).Hash.ToLowerInvariant()
    [System.IO.File]::WriteAllText($sums, "$hash  $apkName`n", (New-Object System.Text.UTF8Encoding($false)))
    $line = (Get-Content -LiteralPath $sums -Encoding UTF8 | Select-Object -First 1)
    if (-not ($line -match '^([0-9a-f]{64})  (.+)$') -or $Matches[2] -ne $apkName -or $Matches[1] -ne $hash) {
        throw 'SHA256SUMS.txt non corrisponde all''APK'
    }
} catch {
    if ($changed) { git checkout -- $propsPath }   # nessuna modifica lasciata a metà
    throw
}

Write-Host "APK: $apk ($([math]::Round((Get-Item $apk).Length / 1MB, 1)) MB)" -ForegroundColor Green
Write-Host "Impronta: $hash" -ForegroundColor Green
if ($SoloLocale) {
    if ($changed) { git checkout -- $propsPath }
    Write-Host 'Solo locale: niente commit, tag, push né release.' -ForegroundColor Yellow
    return
}

# ---------- commit, tag, push, release ----------
if ($changed) {
    Run 'Commit' { git commit -m "Versione $Version" -- $propsPath }
}
Run "Tag $tag" { git tag -a $tag -m "marshmelloVPN $Version" }
if (-not $repoExists) {
    Run "Creazione del repository $repo" { gh repo create $repo --public --source . --push }
    Run "Push del tag $tag" { git push origin $tag }
} else {
    Run 'Push di main' { git push origin main }
    Run "Push del tag $tag" { git push origin $tag }
}
$notesFile = Join-Path $dist 'note.md'
[System.IO.File]::WriteAllText($notesFile, $Notes, (New-Object System.Text.UTF8Encoding($false)))
Run "Release $tag" { gh release create $tag $apk $sums --repo $repo --title "marshmelloVPN $Version" --notes-file $notesFile --verify-tag }
Remove-Item -LiteralPath $notesFile -Force
Write-Host "Fatto: https://github.com/$repo/releases/tag/$tag" -ForegroundColor Green
