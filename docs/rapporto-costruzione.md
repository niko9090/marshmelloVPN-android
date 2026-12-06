# Rapporto di costruzione — marshmelloVPN per Android 1.0.0

Data: 6 dicembre 2026. Repository locale (ramo `main`, nessun remoto).
Stato: **completata e rivista** (vedi «Correzioni dopo la revisione» in fondo; restano le prove dal vivo). Niente
repository GitHub, niente push, niente release, niente chiavi di firma create.

## Storia

Primo commit «marshmelloVPN per Android 1.0.0». La storia di costruzione (cinque commit: core, app, documenti,
accensione, rapporto) è stata riscritta dopo la revisione, prima di qualsiasi push, perché due documenti contenevano
percorsi locali (voce C2). Sopra c'è un secondo commit con le correzioni del secondo controllo (N1–N4, in fondo a
questo rapporto).

## Come è fatta

Kotlin, Jetpack Compose Material 3, una sola Activity, pacchetto `io.github.niko9090.marshmellovpn`, minSdk 26,
target/compile 35. Versioni come da `docs/progetto.md` (AGP 8.7.3, Kotlin 2.0.21, Gradle 8.11.1, BOM Compose
2024.12.01, OkHttp 4.12.0, `com.wireguard.android:tunnel:1.0.20230706`). File più lungo: 342 righe.

- `core/` — logica pura, provata sulla JVM, portata dal client Windows: `SyncCrypto` (PBKDF2 600 000 + HKDF),
  `WireGuardKeys` (X25519 in BigInteger), `WireGuardConfig`/`VpnEndpointChoice`/`VpnExit`/`TunnelPlan`, `VpnProfile`/
  `VpnGrant`/`DeviceNames`, `RdpmConfigFile`, `ServerUrl`, `SyncClient` (OkHttp), `AccountSession` (un solo nuovo
  accesso su 401), `PeerProtocol`/`WakePlanner`, `KnownPeers`/`PresenceWatcher`/`FollowList`, `Dashboard`/
  `PlanciaModel`/`FileModel`/`VpnTextMessage`, `PlanciaText`, `Updates` (versioni, release, `Sha256Sums`).
- `data/` — `SecretBox` (AES-256-GCM, chiave nel Keystore di Android), `Store` (preferenze private; password, token,
  chiave privata e codice di registrazione cifrati), `Accounts` (accesso, registrazione, importazione, cambio account,
  uscita, rinomina del telefono).
- `vpn/` — `TunnelManager` (GoBackend), `LocalNetworks` (callback di ConnectivityManager), `PeerClient` (UDP 51830 e
  pacchetti magici), `Waker`, `BootReceiver`, `VpnTileService`.
- `work/` — `Poller` (giro ogni 30 s), `Transfers` (file e testi), `Downloads` (MediaStore), `Notifications`,
  `NotificationActionReceiver`, `UpdateManager`, `InstallResultReceiver`.
- `ui/` — `AppViewModel`, `SetupScreen`, `HomeScreen`, `VpnCard`, `PlanciaParts`, `PcSheet`, `Dialogs`, `UpdateStrip`,
  `Marshmallow` (disegno su Canvas copiato da `MarshmallowIcon.Draw` di Windows, con il salto), `RemoteDesktop`, `Theme`.
- `MarshmelloApp` (crea `AppGraph`, un'istanza per processo) e `MainActivity`.

## Funzione per funzione

**Primo avvio.** `SetupScreen`: «Accedi»/«Registrati» (codice), indirizzo del server normalizzato come su Windows, nome
del telefono da `Build.MODEL` (+ marca se il modello non la contiene) ripulito con le regole dei nomi e modificabile.
`Accounts.signIn`: segreto di accesso, (registrazione), login con il nome del telefono, chiavi WireGuard generate sul
telefono, `POST /v1/vpn/devices` con la sola chiave pubblica, salvataggio cifrato. «Importa file di configurazione» con
il selettore di Android, oppure aprendo il file da un'altra app (filtri VIEW per `.rdpmconfig`, `application/json`,
`application/octet-stream`, `application/x-rdpmconfig`). Esiti dell'importazione:
- `.rdpmconfig` con account → accesso (prima l'indirizzo pubblico, poi quello interno se il primo non risponde); se
  l'account non esiste e il file ha il codice, registrazione e accesso;
- solo server (e codice) → il modulo si riempie («Registrati» già scelto se c'è il codice);
- `.conf` WireGuard → profilo solo VPN (`manual = true`), senza plancia né file.

**VPN.** `VpnCard`: marshmallow (verde felice / giallo «o» / rosso triste / grigio addormentato) che salta a ogni cambio
di faccia; titolo colorato, dettagli (indirizzo, ultimo contatto, ricevuti/inviati, da quanto è accesa) con orologio a 1
secondo; pulsante «Collega»/«Scollega» (anche toccando il marshmallow). Permesso VPN chiesto con `VpnService.prepare`.
`TunnelManager`:
- profilo wg-quick dal core (senza `LanEndpoint`, che la libreria rifiuta) letto con `com.wireguard.config.Config.parse`
  e acceso con `GoBackend.setState`; tutto il lavoro bloccante su `Dispatchers.IO` sotto un mutex;
- endpoint di casa se un indirizzo IPv4 Wi-Fi/cavo del telefono è nella stessa /24 del `lanEndpoint`; dopo 20 s senza
  handshake dal (ri)avvio passa all'altro; a ogni cambio di rete (callback, 2 s di assestamento) risceglie;
- statistiche ogni 2 s con l'app davanti, ogni 15 s dietro;
- «Uscita da casa»: `0.0.0.0/0` in AllowedIPs, DNS `1.1.1.1, 9.9.9.9` se il profilo non ne ha; aspetta l'handshake
  (max 15 s) e prova TCP 1.1.1.1:443 entro 5 s; se fallisce la spegne, rimette il profilo normale e mostra
  `PlanciaText.EXIT_TURNED_OFF`;
- VPN sempre attiva con `GoBackend.setAlwaysOnCallback` (in `AppGraph.start`), riaccensione a `BOOT_COMPLETED` e
  `MY_PACKAGE_REPLACED` se l'utente la voleva accesa (`vpnWanted`), riquadro nelle impostazioni rapide.

**Plancia dei PC.** `Poller` ogni 30 s finché il processo vive (subito al ritorno nell'app e dopo le azioni):
`GET /v1/vpn/overview`, righe ordinate (in linea prima, poi per nome), «N di M PC in linea», ricerca per nome/indirizzo/
account, telefono in cima «In linea · sei qui» (senza azioni). Tocco → `PcSheet`:
- Desktop remoto: `rdp://full%20address=s:<ip>:3389`, poi file `.rdp` via FileProvider (`${applicationId}.files`), poi
  finestra che spiega e apre il Play Store (`com.microsoft.rdc.androidx`);
- Invia file… (più file, avanzamento), Invia testo… (pieno con gli appunti, massimo 64 KB);
- Accendi (se si conoscono gli indirizzi fisici), Copia indirizzo, Rinomina… (solo account proprio), Togli dalla rete…
  (proprio, non in linea, non il telefono), Avvisami quando si accende o si spegne (notifica, la prima occhiata non
  avvisa).

**Condividi da altre app.** `ACTION_SEND`/`SEND_MULTIPLE`: file → scelta del PC e invio; testo → scelta del PC e
finestra «Invia testo» già piena. Se il fornitore non dice la dimensione, il file viene copiato nella cache e poi
cancellato.

**In arrivo.** Nel giro dei 30 s: i testi (`*.mvpn.txt`, ≤ 64 KB) si scaricano da soli, notifica «Testo da X» con
«Copia», e con l'app aperta si apre subito la finestra con «Copia negli appunti»; restano in elenco finché si chiudono.
I file: notifica «File da X» con «Accetta» (apre l'app e scarica con avanzamento) e «Rifiuta» (ricevitore non esportato
con `goAsync`), schede «Accetta»/«Rifiuta» nella plancia. Salvataggio in `Download/marshmelloVPN` con MediaStore da
Android 10, prima nella cartella Download dell'app (nessun permesso).

**Wake-on-LAN.** Con la VPN accesa, nel giro dei 30 s si chiede «info» (al massimo ogni 10 minuti per PC) ai PC in linea
e si ricordano indirizzi fisici e reti (`KnownPeers` salvato). Accendi: se il telefono è nella stessa rete del PC
(stessa sottorete e stesso router per IP) e l'uscita da casa è spenta, pacchetti magici dal telefono (broadcast della
sottorete e 255.255.255.255, porte 9 e 7, tre giri, socket legato alla rete Wi-Fi); altrimenti «accendi» a un PC acceso
della stessa rete (ordine di `WakePlanner.relays`). Il telefono non risponde a «info».

**Account.** Segreti cifrati con il Keystore. Un solo nuovo accesso automatico su 401 `unauthorized`; su
`invalid_credentials` si ferma, salva lo stato, mostra la scheda «Accedi di nuovo…» e una notifica. «Cambia account…»:
chiavi nuove e registrazione nel nuovo account, poi prova a togliere il telefono dal vecchio (avvisa se non ci riesce);
la VPN, se era accesa, si riaccende col profilo nuovo. «Esci e togli il telefono dalla rete»: `DELETE` sul server (404 va
bene), logout, spegne la VPN e cancella tutto; se il server non risponde chiede «Esci lo stesso?». «Rinomina il
telefono…» rinomina sul server e nel profilo.

**Aggiornamenti.** `UpdateManager`: con l'app aperta controlla subito se sono passate 6 ore dall'ultimo controllo, poi
ogni 30 minuti ricontrolla la scadenza; «Controlla aggiornamenti» dal menu. Se c'è una versione più nuova la scarica da
sola (striscia con marshmallow che salta e «Scarico marshmelloVPN 1.0.1… 45%»), verifica l'impronta in
`SHA256SUMS.txt`, installa con `PackageInstaller` (su Android 12+ `USER_ACTION_NOT_REQUIRED`, che vale solo quando l'app
è già l'installatore registrato), conferma di Android aperta dal ricevitore dell'esito (PendingIntent esplicito
mutabile). Se manca il permesso «installa app sconosciute» la striscia offre «Consenti». Prima di installare salva
versione e note: alla riapertura «Fatto! marshmelloVPN è aggiornata alla 1.0.1.» con «Cosa c'è di nuovo». Versione in
alto («marshmelloVPN 1.0.0») e in «Informazioni».

**Regole di Android 15 (target 35).** Ricevitori non esportati (BootReceiver, azioni delle notifiche, esito
installazione); TileService esportato con `BIND_QUICK_SETTINGS_TILE` e `startActivityAndCollapse(PendingIntent)` da API
34; PendingIntent `FLAG_IMMUTABLE` tranne quello di PackageInstaller (`FLAG_MUTABLE`, esplicito); `POST_NOTIFICATIONS`
chiesto da Android 13; nessun servizio in primo piano (il VpnService di GoBackend tiene vivo il processo);
`allowBackup=false` e regole di estrazione che escludono tutto; canali di notifica.

## Decisioni prese da me

1. Il file `.rdpmconfig` con solo il codice riempie il modulo di registrazione (su Windows crea da solo un account
   `pc-<nome>`): sul telefono è meglio che l'utente scelga nome e password.
2. Stessa rete per il Wake-on-LAN: sottorete + IP del router (Android non dà alle app l'indirizzo fisico del router).
   Con l'uscita da casa accesa niente pacchetti locali (finirebbero nel tunnel): si passa da un PC.
3. «Accetta» dalla notifica apre l'app (il download si vede con l'avanzamento); «Rifiuta» lavora in background.
4. Nessun servizio in primo piano: il controllo dei file in arrivo gira finché il processo è vivo (con la VPN accesa
   sempre). Con la VPN spenta e l'app chiusa Android può fermare il processo: i file arrivano alla riapertura.
5. Aggiornamento scaricato da solo appena trovato (con l'app aperta); l'installazione chiede sempre conferma ad
   Android la prima volta.
6. Minify spento (librerie JNI di WireGuard): APK più grande ma niente rischi con le classi chiamate dal codice nativo.
7. Solo le icone Material di base (niente `icons-extended`).
8. Il `JAVA_HOME` di sistema su questo PC è rotto (manca `bin`): ho usato il JDK 17 scaricato da Gradle
   (`%USERPROFILE%\.gradle\jdks\eclipse_adoptium-17-…`) impostando `JAVA_HOME` solo per i comandi. Lo script di
   rilascio ora lo trova da solo.
9. `.gitattributes` con `* text=auto` (e `gradlew` LF, eseguibile nel repository).

## Prove

Comando (PowerShell, dalla cartella del progetto):

```
$env:JAVA_HOME="$env:USERPROFILE\.gradle\jdks\eclipse_adoptium-17-amd64-windows.2"
.\gradlew.bat test assembleDebug assembleRelease lintDebug --console=plain
```

Esito: **BUILD SUCCESSFUL**; prove JVM **81 su 81 passate** (0 fallite, 0 saltate) sia in `testDebugUnitTest` sia in
`testReleaseUnitTest`, 7 classi:

- `SyncCryptoTest` — vettore del contratto (mario / «correct horse battery staple» →
  `LYH1gkWICwAF8nBgnDp+hpjco7z+BEnEW50myOk2GcA=`, 600 000 iterazioni), PBKDF2 (RFC 6070, 1/2/4096 iterazioni), HKDF
  RFC 5869 casi 1 e 3, strada non ASCII.
- `WireGuardTest` — X25519 RFC 7748 vettori 1, 2 e Diffie-Hellman, chiavi, cidr/endpoint, testo wg-quick esatto,
  `.conf` di Windows con `LanEndpoint`, scelta dell'endpoint di casa, uscita da casa e DNS di riserva.
- `RdpmConfigFileTest` — i due esempi del client Windows, commenti/virgole finali/BOM, tutti gli errori in italiano,
  `.conf`.
- `PeerProtocolTest` — JSON identico a .NET, decodifica tollerante, MAC, pacchetto magico, broadcast, relè, memoria dei
  PC, avvisi, elenco seguiti.
- `SyncClientTest` (MockWebServer) — login e registrazione (corpo esatto), codici d'errore, 502 = server spento, 400 non
  JSON, VPN, overview, rinomina e cancellazione con spazi nel percorso, invio file (query, intestazione, corpo,
  avanzamento), elenco/accetta/rifiuta, file incompleto; sessione: un solo nuovo accesso su 401, `invalid_credentials`
  ferma e chiede l'accesso, accesso senza token, password illeggibile, errori diversi da 401.
- `PlanciaModelTest` — righe, «sei qui», permessi delle azioni, ricerca, errori, nomi, tempi e dimensioni in italiano,
  testi (UTF-8 senza BOM, 64 KB), stati e facce della VPN, testi di uscita e aggiornamenti.
- `UpdatesTest` — versioni dai tag, confronto e versionCode, release (bozze, prerelease, http scartati), nome dell'APK,
  `SHA256SUMS.txt`, indirizzi del server.

Lint (`lintDebug`): **0 errori**, 9 avvisi tutti `GradleDependency` (versioni più nuove disponibili: ho tenuto quelle
di `docs/progetto.md`).

## Build

| APK | Percorso (prima della pulizia) | Dimensione |
|---|---|---|
| debug | `app\build\outputs\apk\debug\app-debug.apk` | 15 761 146 byte (15,0 MB) |
| release, **non firmato** | `app\build\outputs\apk\release\app-release-unsigned.apk` | 11 901 240 byte (11,4 MB) |

`versionName` 1.0.0, `versionCode` 10000. Librerie native di WireGuard per arm64-v8a, armeabi-v7a, x86, x86_64. La
chiave di firma non c'è su questo PC, quindi il rilascio non è firmato. Dopo l'ultima build ho fermato Gradle
(`gradlew --stop`) e cancellato `app\build`, `build`, `.gradle` e `.kotlin` del progetto.

## Cose non fatte o dubbie

1. **Nessuna prova su un telefono vero o su un emulatore**: tunnel, permesso VPN, always-on, riquadro rapido,
   notifiche, MediaStore, PackageInstaller, desktop remoto e Wake-on-LAN sono compilati e scritti secondo le API, ma non
   provati dal vivo. In particolare da verificare: cambio di endpoint dopo 20 s, prova dell'uscita da casa, filtri VIEW
   per i `.rdpmconfig` aperti da posta/File (dipendono dal tipo MIME che l'altra app dichiara).
2. `GoBackend.setState` con un profilo nuovo spegne e riaccende il tunnel: a ogni cambio di endpoint o di uscita c'è un
   breve buco (come nell'app WireGuard ufficiale).
3. Il filtro VIEW per `application/octet-stream` fa comparire marshmelloVPN fra le app proposte per qualsiasi file
   binario (richiesto dal progetto, ma un po' invadente).
4. Importare un `.conf` quando c'è già un account sostituisce il profilo con uno solo VPN: la vecchia registrazione resta
   sul server.
5. Con la VPN spenta e l'app chiusa i file e i testi in arrivo si vedono solo quando Android rimette in vita il processo
   (nessun servizio in primo piano, scelta voluta).
6. (Risolto dopo la revisione, voce C2.) Nel repository non ci sono percorsi locali, domini, codici, utenti o chiavi
   veri (le prove usano `vpn.example.com` e valori finti).
7. Le versioni delle dipendenze sono quelle del progetto, ormai vecchie di due anni (lint lo segnala).

## Cosa deve fare il coordinatore per pubblicare

1. Creare la chiave di firma fuori dal repository (una volta sola, da conservare: senza la stessa chiave gli
   aggiornamenti non si installano):
   `keytool -genkeypair -v -keystore %USERPROFILE%\.marshmellovpn-android.jks -alias marshmellovpn -keyalg RSA -keysize 4096 -validity 10000`
   e scrivere la password (una riga) in `%USERPROFILE%\.marshmellovpn-android.pass` (la stessa per keystore e chiave).
2. Dalla cartella del progetto, con `gh` autenticato (il JDK lo trova lo script):
   `.\scripts\release.ps1 -Version 1.0.0` — fa le prove, l'APK firmato `dist\marshmelloVPN-1.0.0.apk`, `SHA256SUMS.txt`,
   il tag `v1.0.0`; se il repository non esiste lo crea con `gh repo create niko9090/marshmelloVPN-android --public
   --source . --push`, poi pubblica la release con le note della sezione «## 1.0.0» del CHANGELOG. Con `-SoloLocale`
   si può provare tutto senza pubblicare.
3. Installare l'APK su un telefono e fare il giro delle prove dal vivo del punto 1 di «Cose non fatte o dubbie».

## Correzioni dopo la revisione

La revisione è in `docs/revisione.md` (2 critici, 8 importanti, 20 minori). Le decisioni del coordinatore su C1, C2,
I1–I8, il dubbio (b) e il JDK sono state seguite alla lettera. Voce per voce:

### Critici

- **C1 — Sistemato.** Nessun file di configurazione si applica più in silenzio.
  - La lettura è separata dall'applicazione: `Accounts.preview` usa `RdpmConfigFile.parse` (pura) e
    `ImportSummary` (nuovo, in `core`, provato sulla JVM) senza toccare `Store`.
  - Ogni importazione (aperta da un'altra app, dal menu o dal primo avvio) passa da `ImportConfirmDialog`: server
    (anche quello dalla VPN), account, endpoint, reti, DNS, avviso esplicito per una rete `/0` («Tutto il traffico del
    telefono passerà da questo server») e per un `http://` non permesso, e «Cosa cambia»: account attuale sostituito
    (il telefono si toglie da lì), profilo VPN attuale sostituito (con l'indirizzo), file arrivato da un'altra app.
  - Titolo «Sostituire l'account e il profilo della VPN?» quando c'è già qualcosa; si applica solo con il tocco su
    «Sostituisci»/«Applica». Con la VPN accesa la finestra dice «La VPN è accesa: dopo la conferma si ricollega con il
    profilo nuovo» e solo dopo la conferma la VPN si ricollega.
  - Manifesto: tolti `BROWSABLE`, lo schema `file` e `application/json`; restano solo `content://` con
    `application/x-rdpmconfig`, `application/octet-stream` (allegati di posta senza tipo) e il filtro con
    `pathPattern`. `importFrom` accetta solo `content://`.
  - Un `.rdpmconfig` con account quando c'è già un account fa un vero cambio di account (il telefono si toglie dal
    vecchio).
- **C2 — Sistemato.** `docs/progetto.md` e `docs/rapporto-costruzione.md` riscritti senza percorsi locali, nome utente,
  marca del NAS e nomi di altri progetti: il riferimento è «il client Windows (repository niko9090/marshmelloVPN)» e il
  server «rdpm-sync (repository niko9090/RdpManager, cartella server/rdpm-sync)». `docs/revisione.md` resta: non
  contiene dati personali (controllato con la stessa ricerca). La storia è stata riscritta in un solo commit (vedi
  «Storia» in alto e la verifica qui sotto).

### Importanti

- **I1 — Sistemato.** `AccountSession.renew` tratta `password_changed` come `invalid_credentials`: niente altri
  accessi automatici, token tolto, `onSignInRequired(motivo)` e `SignInRequiredException` con «La password
  dell'account è cambiata: accedi con quella nuova.». Il motivo si salva (`Store.signInReason`) e compare nella scheda
  in cima, nella notifica e nella plancia; la finestra «Accedi di nuovo» si apre da sola. Il giro dei 30 s non riprova
  l'accesso nello stesso giro. Prova nuova in `SyncClientTest`.
- **I2 — Sistemato.** `SyncClient.listDevices` restituisce `VpnDevice(nome, indirizzo, chiave pubblica)`. Prima di
  `POST /v1/vpn/devices` l'app legge i dispositivi dell'account: se il nome c'è già (senza badare alle maiuscole) con
  una chiave diversa da quella attuale del telefono, non registra, esce dal server e propone il primo nome libero
  (`DeviceNames.freeName`: «Pixel 8 2», «Pixel 8 3»…, al massimo 64 caratteri, solo i caratteri ammessi). Il nome
  proposto entra nel campo del primo avvio o della conferma dell'importazione e si può cambiare. Se la registrazione
  dell'account era già avvenuta, il secondo tentativo accede senza registrare di nuovo. Prove nuove.
- **I3 — Sistemato.** `res/xml/network_security_config.xml` permette il traffico in chiaro (configurazione di base), ma
  l'app accetta `http://` solo verso 10.0.0.0/8, 172.16.0.0/12 e 192.168.0.0/16 (`ServerUrl.cleartextProblem` e
  `requireAllowed`, usati in accesso, nuovo accesso e importazione): per un nome pubblico dice «Per sicurezza «http://»
  (senza cifratura) si usa solo con gli indirizzi IP della rete di casa o della VPN… scrivi l'indirizzo con
  «https://»». L'indirizzo interno `http://10.66.0.1:8787` dei file del server ora funziona. Inoltre i client HTTP
  non seguono reindirizzamenti da `https` a `http`. Prove nuove.
- **I4 — Sistemato.** `InstallResultReceiver` non apre più finestre: passa l'intent di conferma a `UpdateManager`
  (stato nuovo `NeedsConfirmation`). Con l'app davanti la conferma la apre `MainActivity`; con l'app dietro arriva la
  notifica «Aggiornamento pronto: tocca per installare» (apre l'app e la conferma) e la striscia resta con «Installa»
  e «Più tardi» (che abbandona la sessione di PackageInstaller). Un'activity ricreata non cancella lo stato in corso.
- **I5 — Sistemato.** Se nel giro la riga del telefono manca, ha un altro nome o un altro proprietario, oppure il
  controllo dei file in arrivo risponde `device_unknown`, l'app cerca il telefono fra i dispositivi dell'account per
  chiave pubblica: rinominato da un PC → prende il nome nuovo e lo dice; tolto → scheda «Il telefono è stato tolto dalla
  rete (da un PC)…» con «Registra di nuovo» (chiavi nuove, stesso account, nome salvato o il primo libero; la VPN si
  ricollega se era accesa). `device_unknown` negli invii ha un messaggio chiaro.
- **I6 — Sistemato.** Ogni riconfigurazione fuori da «Collega» (cambio di rete, di endpoint, di uscita) passa da
  `reapply`: se non riesce e `getState` dice `DOWN`, lo stato diventa «problema» con il motivo («La VPN si è spenta:
  …»), arriva la notifica e, se l'utente la vuole accesa, si riprova dopo 30 s, 1, 2 e 5 minuti. Lo stesso controllo
  (`Up` ma tunnel `DOWN`) è anche nel giro delle statistiche.
- **I7 — Sistemato.** Le statistiche si leggono sotto il mutex con `tryLock` (durante una riconfigurazione il giro si
  salta).
- **I8 — Sistemato.** Chiave `device|address` nella scelta del PC; i PC senza proprietario (peer messi a mano sul
  server) non si propongono più: `sendBlockReason` li esclude con una spiegazione.
- **(b) — Fatto.** Il README dice che file e testi in arrivo si controllano mentre la VPN è accesa o l'app è aperta, e
  che con VPN spenta e app chiusa arrivano alla riapertura.
- **JDK — Fatto.** `scripts/release.ps1` cerca un JDK che funzioni (`JAVA_HOME` solo se ha `bin\java.exe`, poi
  `%USERPROFILE%\.gradle\jdks\*17*`, poi `C:\Program Files\Eclipse Adoptium\jdk-21*`) e imposta `JAVA_HOME`. Provato
  qui con il `JAVA_HOME` rotto: salta quello di sistema e trova il JDK 17 di Gradle. Le build qui sotto usano lo stesso
  JDK.

### Minori

- **M1 — Sistemato** (con C1).
- **M3 — Sistemato.** `file://` rifiutato in SEND, SEND_MULTIPLE e VIEW; rifiutati anche gli `Uri` del FileProvider
  dell'app. Le azioni delle notifiche che passano dall'activity («Accetta», «Mostra testo», «Installa») valgono solo con
  un gettone casuale salvato nelle preferenze e messo nei `PendingIntent` immutabili: un'altra app non può far
  accettare un file.
- **M4 — Sistemato.** `CoroutineExceptionHandler` nello scope di `AppGraph`; `catch` in `BootReceiver`, nel riquadro e
  nel «Rifiuta» delle notifiche; `DatagramSocket` e l'invio dei pacchetti magici protetti.
- **M5 — In parte.** Dopo un'accensione automatica non riuscita (avvio del telefono, VPN sempre attiva) si riprova dopo
  30 s, 1, 2 e 5 minuti. `WorkManager` con vincolo di rete non aggiunto: da decidere dopo la prova sul telefono.
- **M6 — Sistemato.** Il riquadro usa lo scope dell'app.
- **M7 — Sistemato.** Il tempo per riconoscere un handshake nuovo si prende prima di `setState`; il cambio di endpoint
  per mancanza di risposta avviene solo con `PersistentKeepalive` > 0.
- **M8 — Sistemato.** Uno spegnimento non chiesto (fuori da una riconfigurazione) mette `vpnWanted` a falso.
- **M9 — Sistemato.** Permesso `UPDATE_PACKAGES_WITHOUT_USER_ACTION` nel manifesto e nessun reindirizzamento da
  `https` a `http` nel download.
- **M10 — Sistemato.** `setupComplete` guarda solo se la chiave c'è, senza decifrarla.
- **M11 — Sistemato.** `safeDrawingPadding()` nel primo avvio (barre di sistema e tastiera).
- **M12 — Sistemato.** `IntentCompat` per gli extra `Parcelable`.
- **M13 — Sistemato.** `try/catch` per il ripiego del Play Store, le impostazioni «installa app sconosciute» e i
  selettori dei file, con un messaggio.
- **M14 — Sistemato.** Desktop remoto solo se l'indirizzo è un IPv4.
- **M15 — Sistemato.** I testi ricevuti si copiano con `EXTRA_IS_SENSITIVE` (e la chiave equivalente prima di Android
  13), dall'app e dalla notifica.
- **M16 — In parte.** 413 → «Il file è troppo grande per il server»; un errore di scrittura su un file oltre 50 MB
  dice che forse è troppo grande; la copia nella cache quando la dimensione non è nota si ferma a 1 GB.
  `Expect: 100-continue` non aggiunto: senza un telefono non posso provare il comportamento dei proxy davanti al server,
  e un proxy che non risponde a `Expect` bloccherebbe ogni invio fino al timeout.
- **M17 — Sistemato.** Taglio prima di `trimEnd`, senza spezzare le coppie surrogate. Prova nuova.
- **M18 — Sistemato.** Gli intent con `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` si ignorano.
- **M19 — Sistemato.** Nella conferma di un `.conf` con un account presente c'è «Togli prima il telefono dall'account
  attuale» (scelto di base): toglie il telefono dal server (se non ci riesce lo dice) e dimentica l'account.
- **M20 — Sistemato.** Con l'app dietro l'elenco dei PC si chiede ogni 2 minuti; i file e i testi in arrivo a ogni giro
  di 30 s. Davanti, tutto ogni 30 s come prima.
- **M2 — Fatto** (README, vedi (b)). Il controllo periodico con `WorkManager` resta per una versione successiva.

### Prove e build dopo le correzioni

Stesso comando di «Prove» (`test assembleDebug assembleRelease lintDebug`, JDK 17 di Gradle): **BUILD SUCCESSFUL**.

- Prove JVM: **86 su 86 passate** (0 fallite, 0 saltate) sia in `testDebugUnitTest` sia in `testReleaseUnitTest`.
  Le 5 prove nuove: password cambiata dal web (`SyncClientTest`), primo nome libero e nomi dei file lunghi
  (`PlanciaModelTest`), traffico in chiaro solo verso IP privati (`UpdatesTest`), riassunto prima di applicare un file
  (`RdpmConfigFileTest`). Aggiornate: `listDevices` con la chiave pubblica, PC senza proprietario esclusi dagli invii.
- Lint (`lintDebug`): **0 errori**; 9 avvisi `GradleDependency` (come prima) e 1 informazione
  `AutoboxingStateCreation`.
- APK: debug 15 814 285 byte, release **non firmato** 11 929 672 byte (`versionName` 1.0.0).
- Non provato su un telefono: la conferma dell'importazione, la notifica dell'aggiornamento, «Registra di nuovo» e i
  nuovi tentativi della VPN vanno guardati dal vivo insieme al resto del punto 1 di «Cose non fatte o dubbie».

Dopo l'ultima build: `gradlew --stop` e cancellazione di `app\build`, `build`, `.gradle` e `.kotlin` del progetto.

### Verifica dei dati personali

Prima del commit: ricerca senza distinzione di maiuscole, in tutti i file del repository, delle parole indicate dal
coordinatore (nome utente del PC, percorsi locali di Windows, marca del NAS, nomi delle cartelle e degli altri progetti
privati; l'elenco non si ripete qui proprio per non scriverle nel repository): nessun risultato (`local.properties`,
che contiene il percorso dell'SDK, è ignorato da git). Poi la storia è stata sostituita da un solo commit su un ramo orfano, i
riferimenti vecchi sono stati cancellati (`git reflog expire --expire=now --all`, `git gc --prune=now`) e la stessa
ricerca è stata ripetuta su tutti gli oggetti rimasti nel repository (`git cat-file --batch-all-objects`).

### Dopo il secondo controllo (N1–N4)

Il secondo controllo è in fondo a `docs/revisione.md`. Le decisioni del coordinatore sono state seguite alla lettera.

- **N1 (importante) — Sistemato.** Nuovo `core/CleartextPolicy.kt`: `CleartextPolicy.route(host, tunnelUp,
  tunnelNetworks, vpnAddress, localAddresses)` decide da dove passerebbe una richiesta `http://`:
  - `Tunnel`: VPN accesa e indirizzo dentro le reti del tunnel (AllowedIPs del profilo applicato, con l'uscita da casa
    anche `0.0.0.0/0`, da `TunnelManager.tunnelNetworks()`);
  - `Lan`: un IPv4 del telefono su Wi-Fi o cavo nella stessa /24 dell'indirizzo (l'IP del server di casa scritto a mano).
    La /24 dell'indirizzo VPN del telefono non vale mai come rete locale: un bar con la rete 10.66.0.0/24 non riceve
    niente;
  - `Blocked`: tutto il resto, compresi nomi e IP pubblici.

  `SyncClient.send` guarda la regola prima di ogni richiesta `http://`: se è `Blocked` la richiesta non parte
  (`CleartextBlockedException`, «Server raggiungibile solo con la VPN accesa…», mostrata nella plancia, negli invii e
  negli errori di accesso). L'app collega la regola allo stato del tunnel e alle reti del telefono in `AppGraph.start`.
  Il nuovo accesso automatico (che manda il segreto di accesso) si fa solo per `https://` o `Tunnel`. Con `Lan` ci si
  ferma e si chiede la password (`AccountSession.MANUAL_ON_LAN`); con `Blocked` non parte niente. Importazione e
  accesso salvano sempre come principale il primo indirizzo permesso del file (quello pubblico `https://`).
  L'indirizzo interno va in `account.serverInterno`, anche quando arriva dal modulo riempito dal file, ed è solo un
  ripiego:
  - `AccountSession.call` lo usa solo con la VPN accesa (`SyncClient.insideUsable`: `https://` oppure `Tunnel`, mai
    `Lan`) e solo se la richiesta al principale non è partita (`nothingSent()`: fermata, nome sconosciuto, connessione
    rifiutata o mai aperta). Un invio a metà non si ripete;
  - dopo un ripiego riuscito si parte dall'interno per 5 minuti.

  Lo stesso ripiego c'è in accesso, registrazione e nuovo accesso a mano. In più `followRedirects(false)` sul client
  del server. README e CHANGELOG lo spiegano.
- **N2 — Sistemato.** `IpText.parseIpv4` rifiuta le parti con zero iniziale («010», «01»), oltre a tutto ciò che non è un
  numero decimale da 0 a 255. Quindi `http://010.0.0.1` e `http://172.016.0.1` non passano più la regola.
- **N3 — Sistemato.** `Poller.checkPhone` rilegge `store.profile` e la chiave dopo la chiamata al server. Tocca il
  profilo solo se è ancora lo stesso telefono (stesso indirizzo, stessa chiave, non manuale) e scrive il nome su
  quello riletto.
- **N4 — Sistemato** (la strada più semplice e sicura). Con una conferma già aperta, il file nuovo si ignora: si
  controlla prima e dopo la lettura, e nella finestra aperta compare «È arrivato un altro file di configurazione e
  l'ho ignorato: prima conferma o annulla questo.». Il file sotto il dito dell'utente, il nome e la casella non
  cambiano.
- Nella sezione C2 di `docs/revisione.md` i frammenti di percorso cercati sono descritti a parole, come nel resto dei
  documenti.

Prove e build: `gradlew test assembleDebug lintDebug` (JDK 17 di Gradle, senza `assembleRelease` come chiesto):
**BUILD SUCCESSFUL**.
- Prove JVM: **99 su 99 passate** (0 fallite, 0 saltate) sia in `testDebugUnitTest` sia in `testReleaseUnitTest`.
- Prove nuove:
  - `CleartextPolicyTest` (7 prove): interno solo con la VPN accesa; Wi-Fi altrui con la stessa rete; indirizzo di casa
    dallo stesso Wi-Fi o dal tunnel; mai nomi e IP pubblici; reti CIDR; IPv4 senza zeri iniziali; `requireAllowed`
    con zeri iniziali;
  - `CleartextSessionTest` (6 prove, con MockWebServer): richiesta fermata senza traffico; nessun `/v1/login` fuori
    dal tunnel; nuovo accesso dentro il tunnel; ripiego sull'interno solo con la VPN accesa; un 502 non passa
    all'interno; quando l'interno si usa.
- `SyncClientTest` imposta la strada `Tunnel` per MockWebServer.
- Lint (`lintDebug`): **0 errori**; 9 avvisi `GradleDependency` e 1 informazione `AutoboxingStateCreation`, come prima.
- APK di debug: `app/build/outputs/apk/debug/app-debug.apk`, 15 687 043 byte. Questa volta `app\build` resta, per la
  prova nell'emulatore; `gradlew --stop` alla fine.
- Non provato su un telefono: la regola dell'`http://` con la VPN vera e il Wi-Fi vero.

Dati personali: stessa ricerca di prima su tutti i file del repository, nessun risultato.

### Prova nell'emulatore (dopo N1–N4)

Prova dell'APK di debug nell'emulatore Android 13 (AVD senza finestra), contro il server vero e con un account di prova
creato apposta (poi cancellato dal coordinatore):
- avvio senza errori; un file `.rdpmconfig` di esempio aperto con VIEW da un indirizzo `content://` mostra la conferma,
  e «Annulla» non salva niente;
- accesso con l'indirizzo `https://` del server, registrazione del telefono con il nome proposto, permessi delle
  notifiche e della VPN, «Collegata» con il contatto col server, `ping 10.66.0.1` dal telefono: 3 risposte su 3;
- la plancia mostra i PC della rete, con il telefono primo («In linea · sei qui»); il riquadro delle impostazioni rapide
  c'è e segue lo stato;
- «Esci e togli il telefono dalla rete»: sul server l'account di prova resta senza dispositivi VPN.

**Bug trovato e corretto: l'uscita da casa** (`vpn/TunnelManager.kt`). Per cambiare profilo GoBackend spegne il suo
servizio VPN e lo riaccende. Nell'emulatore carico questo ha dato due errori:
- Android non ha fatto ripartire il servizio entro 2 secondi (`UNABLE_TO_START_VPN`). GoBackend allora ha rimesso su il
  profilo vecchio, ma l'app aveva già salvato la scelta nuova: interruttore spento con l'uscita ancora attiva;
- in un altro giro GoBackend ha riusato il servizio che si stava chiudendo. Quando poi la chiusura è arrivata, ha spento
  anche il tunnel nuovo, e l'app l'ha preso per uno spegnimento da fuori: «VPN spenta».

Correzioni:
- per `UNABLE_TO_START_VPN` c'è un secondo tentativo dopo 1 secondo. Nella prova è servito anche alla riaccensione
  dopo l'installazione;
- se il cambio dell'uscita non riesce con il tunnel su, la scelta salvata torna a quella davvero applicata;
- un tunnel che cade entro 5 secondi da un cambio di profilo viene rimesso su, al massimo una volta ogni 30 secondi.
  Intanto il controllo del giro non lo dà per perso;
- dopo ogni cambio di profilo con l'uscita accesa si riprova Internet, così «Sto provando…» non resta lì dopo un cambio
  di rete o di endpoint.

Il codice dipende da GoBackend e da Android, quindi non c'è una prova JVM. Verifica nell'emulatore: 5 cambi
dell'uscita di fila, tutti con la VPN collegata, il testo giusto e il server raggiungibile. Il rimedio del tunnel
chiuso in ritardo non è servito in quei 5 giri. Dopo la correzione: `gradlew test assembleDebug lintDebug` riuscito,
99 prove su 99, lint 0 errori; APK di debug 15 722 839 byte.

### Dopo il terzo controllo (N1-bis, N5)

Il terzo controllo è in fondo a `docs/revisione.md`. La decisione del coordinatore: `http://` solo attraverso il tunnel.
- **N1-bis (importante) — Sistemato.** La strada «Lan» non c'è più: `CleartextRoute` ha solo `Tunnel` e `Blocked`.
  `CleartextPolicy.route(host, tunnelUp, tunnelNetworks)` dà `Tunnel` solo con la VPN su e l'indirizzo privato dentro
  le reti del profilo applicato. La rete Wi-Fi del telefono non conta più.
  - `SyncClient.send` lascia partire un `http://` solo con `Tunnel`. Fuori dal tunnel non escono token né segreto di
    accesso, e non si fa nessun accesso, automatico o a mano.
  - Il nuovo accesso automatico fuori dal tunnel non chiede più la password: dà «Server raggiungibile solo con la VPN
    accesa…». `MANUAL_ON_LAN` è tolto.
  - Accesso, registrazione e nuovo accesso a mano vogliono l'indirizzo `https://` (`ServerUrl.requireHttps`). Con
    `http://`, o con un IP scritto senza schema: «Usa l'indirizzo https del server: quello http funziona solo con la
    VPN accesa.».
  - L'indirizzo interno resta come ripiego, solo dentro il tunnel. Dal file si prende come principale l'indirizzo
    `https://`; se il file ne ha solo uno `http://`, la conferma lo dice già prima di applicare (stesso avviso).
- **N5 — Sistemato.** `TunnelManager.tunnelNetworks()` è vuoto mentre il tunnel si riconfigura (`reconfiguring`) o si
  rimette su dopo la chiusura in ritardo del servizio VPN (`recovering`). In quei momenti un `http://` non parte.
- Prove (scritte prima del codice e viste fallire alla compilazione):
  - `CleartextPolicyTest` riscritto: nessuna rete con il tunnel in riconfigurazione; l'indirizzo di casa passa solo dal
    tunnel; `requireHttps` con il testo esatto;
  - `CleartextSessionTest`: fuori dal tunnel nessun `/v1/login`, nessun token e nessuna richiesta della password;
    l'interno non si usa con la VPN spenta;
  - `RdpmConfigFileTest`: avviso nella conferma per un file senza `https://`.
- Risultati: `gradlew test assembleDebug lintDebug` riuscito, **99 su 99** prove (Debug e Release), lint 0 errori (9
  `GradleDependency`, 1 informazione). APK di debug di 15 708 185 byte. README e CHANGELOG aggiornati.

### Dopo il quarto controllo (N6, N7)

Il quarto controllo è in fondo a `docs/revisione.md`: N1-bis e N5 sistemati, due voci nuove portate da `31a71bd`.
- **N6 (importante) — Sistemato** come chiesto dal revisore e deciso dal coordinatore. La decisione sta in una funzione
  pura, `core/ExitWatch.kt`: `ExitWatch.verdict(ok, cause, failures)`.
  - Prova riuscita → «Attiva», e la notifica si toglie.
  - Prova non riuscita subito dopo il tocco dell'utente (`ExitCheckCause.User`) → l'uscita si spegne e lo si dice, come
    prima.
  - Prova non riuscita dopo un collegamento o un cambio automatico (rete, endpoint, rimedio dei 5 s) → `exitWanted`
    non si tocca e l'uscita resta applicata. Lo stato dice «Uscita da casa: Internet non raggiungibile, riprovo…». Alla
    prima volta parte **una** notifica: «L'uscita da casa non raggiunge Internet: controlla la rete (portale del
    Wi-Fi?)». Le nuove prove arrivano a 15 s, 30 s, 60 s, poi ogni 2 minuti finché l'uscita è voluta.

  Se durante la prova dell'utente arriva un cambio automatico, la prova resta dell'utente (`ExitWatch.mergeCause`). In
  `TunnelManager` c'è una sola prova alla volta (`startExitCheck`). Uscita spenta, VPN spenta o caduta fermano le prove
  e tolgono la notifica (`stopExitWatch`).
- **N7 — Sistemato.** Il rimedio dei 5 s scatta solo dopo un cambio di profilo fatto con il tunnel già su
  (`switchedAt`, non dopo il primo collegamento), e solo se il permesso VPN è ancora nostro (`VpnService.prepare` dà
  null; un'altra app VPN lo toglie). Decisione pura: `LateClose.shouldRecover`.
  - Limite: «Scollega» dalle impostazioni di Android, proprio nei 5 s dopo un cambio, non si distingue (il servizio di
    GoBackend non ci passa `onRevoke`). Si rimette su una volta sola: dopo, il prossimo spegnimento vale.
- Prove (scritte prima del codice e viste fallire alla compilazione): `ExitWatchTest`, 6 prove (riuscita, spegnimento
  solo per l'utente, nuovi tentativi e una sola notifica, prova dell'utente che resta sua, testi, rimedio dei 5 s).
- Risultati: `gradlew test assembleDebug lintDebug` riuscito, **105 su 105** prove (Debug e Release), lint 0 errori
  (9 `GradleDependency`, 1 informazione). APK di debug di 15 733 154 byte. README e CHANGELOG aggiornati.
- Non provato nell'emulatore questa volta: il portale del Wi-Fi e i nuovi tentativi vanno guardati dal vivo.
