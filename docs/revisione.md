# Revisione di marshmelloVPN per Android 1.0.0

Data: 6 dicembre 2026. Revisione in sola lettura del ramo `main` (5 commit), senza compilare e senza telefono.
Riferimenti confrontati: client Windows (`src/MarshmelloVpn.Core`) e server rdpm-sync (`VpnEndpoints.cs`,
`VpnFiles.cs`, `SyncApp.cs`, `ClientConfigExport.cs`, `WireGuardPeers.cs`). Le righe indicate sono quelle del commit
`68f417a`.

Riepilogo: **2 critici, 8 importanti, 20 minori.** Nessun crash certo al primo avvio: manifesto, VpnService,
permessi e PBKDF2 fuori dal thread principale sono a posto (vedi «Verificato e a posto» in fondo).

---

## Critici (da sistemare prima di pubblicare)

### C1. Un file aperto da fuori sostituisce in silenzio account e profilo VPN, e la VPN si riaccende con quello nuovo

- `MainActivity.kt:111` (`ACTION_VIEW -> importFrom(it)`), `MainActivity.kt:118-131`
- `AppViewModel.kt:128-146` e `AppViewModel.kt:148-161` (`afterAccountChange`: con la VPN accesa fa
  `disconnect` + `connect` col profilo nuovo, righe 156-159)
- `Accounts.kt:73-91` (`.conf`: salva subito chiave privata e profilo `manual`), `Accounts.kt:92-110` (`.rdpmconfig`
  con account: accesso e registrazione su un server qualsiasi)
- `AndroidManifest.xml:39-77` (activity esportata con filtri VIEW per `content`/`file`, `*/*`, `octet-stream`)

**Cosa non va.** `MainActivity` è esportata e accetta `ACTION_VIEW` da chiunque. Il file viene letto e importato
subito, senza nessuna domanda all'utente, anche quando il telefono è già configurato e ha già il permesso VPN di
Android:
- un `.conf` WireGuard sostituisce chiave privata e profilo. `validate()` accetta `AllowedIPs = 0.0.0.0/0` e un DNS
  qualsiasi;
- un `.rdpmconfig` con `account` fa accesso e registrazione sul server scritto nel file. Il `VpnGrant` di quel server
  (endpoint, `allowedIPs`, `dns`) diventa il profilo.

Se la VPN era accesa, `afterAccountChange` la riaccende subito col profilo nuovo.

**Perché è grave.** Un'app senza nessun permesso può fare `startActivity` verso `MainActivity` con
`ACTION_VIEW` e un proprio `content://` (con `FLAG_GRANT_READ_URI_PERMISSION`). Lo stesso succede se l'utente tocca
un allegato o un download preparato ad arte. In tutti e due i casi tutto il traffico IPv4 e il DNS del telefono passano
dal server WireGuard di chi ha preparato il file.

È un «vice confuso»: si sfrutta il consenso VPN già dato a marshmelloVPN e si salta la finestra di consenso di Android
che un'app malevola dovrebbe chiedere da sé. La vecchia registrazione resta sul server.

**Come sistemare.**
1. Separare la lettura dall'applicazione. `RdpmConfigFile.parse` è pura: con il risultato mostrare una finestra di
   conferma prima di toccare `Store`. La finestra dice:
   - server e account;
   - endpoint;
   - le reti (con un avviso esplicito se c'è una rete `/0`: «tutto il traffico del telefono passerà da questo
     server»);
   - il DNS;
   - «sostituisce l'account attuale «X»».
2. La conferma è obbligatoria almeno quando `setupDone` è vero o quando il file arriva da un intent esterno. Va bene
   anche per l'importazione dal menu.
3. Non riaccendere la VPN da soli dopo un'importazione da fuori: lasciare la VPN spenta e far premere «Collega».
4. Togliere lo schema `file` dai filtri VIEW (vedi M1) e rifiutare gli `Uri` `file://` in `importFrom`.

### C2. Dati personali nei documenti e nella storia git

- `docs/progetto.md:16`, `:33`, `:106`: percorsi locali di Windows con il nome utente del PC; `:9` (marca del NAS di
  casa); `:119` (nome di un altro progetto privato).
- `docs/rapporto-costruzione.md:3`, `:129`, `:137`: stessi percorsi con il nome utente, cartella dei JDK.
- Gli autori dei commit usano l'indirizzo `noreply` di GitHub: va bene.

**Perché è critico.** Il repository sarà pubblico e questi file sono già in tre commit (`4ba59cd`/`68f417a`).
Cancellarli o ripulirli con un commit nuovo non basta: dopo il primo push restano nella storia per sempre.

**Come sistemare.** Prima del primo push:
1. togliere i due documenti dal repository pubblico, oppure riscriverli senza percorsi, nomi utente, marca del NAS e
   nomi di altri progetti;
2. riscrivere la storia, visto che non c'è ancora un remoto. Per esempio `git filter-repo --path docs/progetto.md
   --path docs/rapporto-costruzione.md --invert-paths`, oppure un unico commit iniziale nuovo;
3. ricontrollare con `git log -p | grep -i` le stesse parole.

Questo file (`revisione.md`) è scritto senza percorsi personali.

---

## Importanti

### I1. `password_changed` del server non è gestito: niente «Accedi di nuovo…» dopo un cambio di password

- `AccountSession.kt:53-71`: ci si ferma solo su `invalid_credentials` (riga 63); ogni altro errore del login risale.
- Server `SyncApp.cs:163`: con la password precedente il login risponde `401 password_changed`. È voluto: «un PC
  rimasto con la password vecchia riprova di continuo», senza contarlo come tentativo sbagliato. Arriva con la versione
  1.2.0 del server (cambio password e password provvisoria dal web).
- `Poller.kt:82-85` → `Dashboard.kt:98-99`: si mostra «rifai l'accesso con «Accedi…»», ma
  `onSignInRequired` non viene chiamato. Quindi:
  - `signInNeeded` resta falso: niente scheda «Accedi di nuovo…» e niente notifica;
  - il pulsante «Accedi…» compare solo per `NotSignedIn` (`HomeScreen.kt:231`).

  L'utente resta bloccato: può uscirne solo con «Cambia account…», che rigenera le chiavi. Il README (`README.md:66`)
  promette invece «se la password è cambiata, la chiede».

**Come sistemare.** In `renew` trattare `password_changed` come `invalid_credentials`: `saveToken(null)`,
`onSignInRequired()`, `SignInRequiredException` con il messaggio del server. Aggiungere una prova in
`SyncClientTest`.

### I2. Nome del telefono già usato nell'account: il server sostituisce la chiave dell'altro dispositivo

- `Accounts.kt:42-60` (`signIn` → `requestVpnDevice` con chiavi nuove), `Accounts.kt:123-125` (`changeAccount`).
- Server `VpnEndpoints.cs:151`: «Stesso nome, chiave nuova (PC reinstallato): stesso indirizzo, chiave sostituita»
  → 200 con l'indirizzo del dispositivo esistente.

**Perché.** Il nome proposto è il modello del telefono (`Build.MODEL`: «Pixel 8», «SM-S921B»). Due persone della
famiglia con lo stesso modello nello stesso account: il secondo telefono si prende in silenzio indirizzo e posto del
primo, e il primo perde la VPN senza capire perché. Lo stesso succede se in «Cambia account…» il nome coincide con
quello di un PC.

Su Windows il nome è quello del PC, unico nella rete; sul telefono no.

**Come sistemare.** Prima di `POST /v1/vpn/devices` chiamare `GET /v1/vpn/devices` (c'è già `listDevices`). Se il
nome esiste e non è di questo telefono (cioè non è il nome salvato nel profilo con lo stesso server e account):
- proporre un nome libero («Pixel 8 (2)»);
- oppure chiedere «Sostituire «X» (10.66.0.7)? Quel dispositivo perderà la VPN».

### I3. Traffico in chiaro bloccato: `urlInterno` (`http://10.66.0.1:8787`) e gli indirizzi IP scritti a mano non funzionano mai

- `AndroidManifest.xml:27-37`: manca `android:networkSecurityConfig`. Con target 35 il traffico HTTP in chiaro è
  vietato e OkHttp lancia `UnknownServiceException: CLEARTEXT communication … not permitted`, che diventa
  «Il server di sincronizzazione non è raggiungibile».
- Server `ClientConfigExport.cs:48`: ogni `.rdpmconfig` esportato contiene `urlInterno = http://10.66.0.1:8787`.
  `RdpmConfigFile.kt:57-60` lo prova come seconda scelta.
- `ServerUrl.kt:18`: per un IP o un nome locale scritto senza schema si aggiunge `http://`. Chi scrive l'IP del NAS
  riceve «server non raggiungibile» invece di un messaggio chiaro.

**Perché conta.** L'indirizzo interno serve proprio quando quello pubblico non risponde: dalla rete di casa senza
NAT loopback, o con «Uscita da casa» accesa, quando l'HTTPS verso il nome pubblico passa dal tunnel e deve rientrare
dal router di casa. Oggi quella seconda scelta fallisce sempre.

**Come sistemare.**
1. `res/xml/network_security_config.xml` con `<domain-config cleartextTrafficPermitted="true">` solo per
   `10.66.0.1`, e niente in chiaro altrove.
2. Per gli altri `http://` un messaggio esplicito («usa https://» oppure «l'indirizzo interno funziona solo con la
   VPN collegata»).
3. Facoltativo, più avanti: con la VPN collegata e il pubblico che non risponde, riprovare la chiamata su
   `http://10.66.0.1:8787` (il tunnel WireGuard la cifra già).

### I4. Conferma dell'aggiornamento lanciata da un ricevitore: con l'app in background Android la blocca e la striscia resta ferma

- `InstallResultReceiver.kt:16-29`: `context.startActivity(confirm)` su `STATUS_PENDING_USER_ACTION`.
- `UpdateManager.kt:221` e `:228`: la striscia diventa `Working(CONFIRM_TEXT)`.
- `UpdateManager.kt:91-93`: `dismiss()` ignora `Working`.
- `UpdateManager.kt:66-72`: `onStart()` (solo in `MainActivity.onCreate`) cancella `updatingTo` e la cache.

**Perché.** Da Android 10 un'app in background non può aprire activity: il sistema scarta la richiesta in silenzio,
senza eccezione. Lo scaricamento parte da solo all'apertura dell'app (controllo ogni 6 ore). Se l'utente esce prima
della fine, la finestra di installazione non compare mai.

Con la VPN accesa il processo resta vivo per giorni: la striscia mostra «Conferma l'installazione nella finestra di
Android…» senza pulsanti né «Chiudi» fino al controllo successivo, e la sessione di PackageInstaller resta appesa.

**Come sistemare.** Su `STATUS_PENDING_USER_ACTION` salvare l'intent in `UpdateManager`:
- uno stato `UpdateUi.NeedsConfirmation(intent)` con il pulsante «Installa», che lo lancia dall'activity in primo
  piano;
- se l'app non è davanti, anche una notifica sul canale «Aggiornamenti» con un `PendingIntent` che apre l'app e mostra
  il pulsante.

Rendere chiudibile anche lo stato di conferma.

### I5. Telefono rinominato o tolto da un altro PC: file e testi smettono di funzionare senza dirlo

- `Transfers.kt:45`: `X-Device-Name` = `profile.deviceName` salvato.
- `Poller.kt:89-92`: gli errori di `transfers.check()` sono ingoiati.
- Server `VpnFiles.cs:63-75`: un nome che non è nell'account → `400 device_unknown`.

**Perché.** «Rinomina…» e «Togli dalla rete…» si possono fare dalla plancia di un PC Windows sul telefono, che è un
dispositivo dell'account. Dopo un rinomina il telefono continua a mandare il nome vecchio:
- nessun file o testo in arrivo, mai;
- «Invia» risponde con l'errore del server;
- «Rinomina il telefono…» dà `not_found`.

Dopo una rimozione il tunnel non fa più handshake e la VPN dice solo «il server non risponde».

**Come sistemare.**
- Nel giro del `Poller`, se c'è la riga con l'indirizzo del telefono (`PlanciaModel.isThisDevice`), dello stesso
  account, e il nome è diverso da quello salvato, aggiornare `profile.deviceName`.
- Se l'indirizzo del telefono non è più nell'elenco, mostrare «Il telefono è stato tolto dalla rete: registralo di
  nuovo» (scheda + azione).
- Non ingoiare `device_unknown`: farlo vedere.

### I6. Errori della riconfigurazione automatica ignorati: la VPN può dire «Collegata» col tunnel spento

- `TunnelManager.kt:236` (cambio di endpoint dopo 20 s) e `TunnelManager.kt:254` (cambio di rete): il valore di
  ritorno di `apply()` viene scartato.
- `TunnelManager.kt:76`: durante `reconfiguring` ogni `onStateChange(DOWN)` è ignorato.
- `TunnelManager.kt:156-160`: in «Uscita da casa» c'è solo un avviso.

**Perché.** `GoBackend.setState(UP, nuovo)` prima spegne il tunnel vecchio e poi accende il nuovo. Se l'accensione
fallisce (DNS dell'endpoint che non risponde in 10 s, `UNABLE_TO_START_VPN`, servizio fermato a metà mentre l'app è
in background), il tunnel resta spento anche se `GoBackend` prova a rimettere il vecchio, e quel tentativo può fallire
allo stesso modo. Lo stato dell'app resta `Up`:
- statistiche vuote;
- riquadro rapido «Collegata»;
- nessun tentativo di riaccensione se il profilo non ha `lanEndpoint`.

**Come sistemare.**
- Se `apply()` restituisce un errore fuori da `connect`, controllare `backend.getState(tunnel)`. Se è `DOWN`, mettere
  `TunnelPhase.Error` col motivo e (se `vpnWanted`) riprovare più tardi o mandare `notifications.vpnProblem`.
- Lo stesso controllo, `getState == DOWN` con fase `Up`, va anche in `poll()`, come rete di sicurezza.

### I7. Statistiche lette senza lucchetto: possibile crash nativo della libreria WireGuard

- `TunnelManager.kt:216-222`: `backend.getStatistics(tunnel)` gira ogni 2 s (ogni secondo in `checkExit`) fuori dal
  `mutex`, mentre `apply()` (`TunnelManager.kt:165-184`) può essere in corso su un altro thread per un cambio di rete,
  di endpoint o di uscita.

**Perché.** Nel codice Go della libreria (`api-android.go`) la mappa `tunnelHandles` è letta da `wgGetConfig` e
scritta da `wgTurnOn`/`wgTurnOff` senza lucchetti. Un accesso concorrente può far fermare il runtime Go con «concurrent
map read and map write»: è un abort, non un'eccezione. Muore tutto il processo e con lui il tunnel. È raro, ma la
correzione costa tre righe.

**Come sistemare.** In `poll()` leggere le statistiche dentro il mutex. Per non aspettare durante una
riconfigurazione va bene `if (!mutex.tryLock()) return; try { … } finally { mutex.unlock() }`.

### I8. Doppia chiave nel `LazyColumn` della scelta del PC: crash quando si condivide

- `Dialogs.kt:137`: `items(rows, key = { it.device })`.
- `HomeScreen.kt:270`: i PC proposti sono tutti quelli con `sendBlockReason == null`, cioè quelli del proprio account
  **più** quelli senza proprietario.
- Server `VpnEndpoints.cs:315-327` (`OverviewAsync`): i peer messi a mano in `wg0.conf` arrivano con `owner = ""`.
  Il nome è l'etichetta `# PC:` oppure l'indirizzo.

**Perché.** Basta un peer a mano con lo stesso nome di un PC dell'account (tipico dopo il passaggio di un PC dal
profilo manuale alla registrazione automatica) perché Compose lanci `IllegalArgumentException: Key … was already
used` appena si apre «A quale PC mando…».

**Come sistemare.**
- Chiave `it.device + "|" + it.address`, come in `HomeScreen.kt:237`.
- Escludere dalla scelta anche i PC senza proprietario: il server li rifiuta comunque con `recipient_not_found`.

---

## Minori

### M1. (Dubbio del costruttore a) Filtro VIEW per `application/octet-stream`

`AndroidManifest.xml:56-65`. Con `octet-stream` (e `application/json`) marshmelloVPN compare fra le app proposte per
qualsiasi file binario o JSON. Se l'utente sceglie «Sempre», da lì in poi tutti quei file si aprono nell'app.
`BROWSABLE` non serve per `content`/`file`, e lo schema `file` permette ad altre app di far leggere file privati di
marshmelloVPN (vedi M3).

**Decisione.**
1. Togliere `BROWSABLE` e lo schema `file` sempre.
2. Tenere `application/x-rdpmconfig` e il filtro `*/*` con `pathPattern`.
3. `octet-stream` è accettabile solo dopo la conferma di C1, perché serve agli allegati di posta senza tipo
   riconosciuto. Senza C1 va tolto.
4. `application/json` si può togliere: il selettore «Importa file di configurazione» copre tutto il resto.

### M2. (Dubbio del costruttore b) File in arrivo controllati solo col processo vivo

`Poller.kt:47-54`. Con la VPN accesa il processo resta vivo, quindi il caso scoperto è «VPN spenta e app chiusa».

**Decisione.** Accettabile per la 1.0, ma va scritto nel README («con la VPN spenta i file e i testi arrivano quando
riapri l'app»). In seguito si può aggiungere un controllo `WorkManager` periodico (15 min, con rete) solo per
`transfers.check()`.

### M3. Superficie esportata di `MainActivity`

`MainActivity.kt:98-116`, `Transfers.kt:137`.

**Cosa non va.**
- `ACTION_SEND` con un `file://` verso i file privati dell'app (per esempio `shared_prefs/marshmellovpn.xml`) viene
  letto e, se l'utente sceglie un PC, inviato. Contiene segreti cifrati, server, utente e PC conosciuti.
- Le azioni delle notifiche (`ACCETTA_FILE`, `MOSTRA_TESTO`, `MOSTRA_FILE`) passano dalla stessa activity esportata:
  un'altra app può far accettare un file in attesa (serve l'id, che è difficile da indovinare).

**Come sistemare.**
- Rifiutare gli `Uri` con schema `file` in SEND e VIEW.
- Far passare le azioni delle notifiche da un ricevitore non esportato, oppure da un `activity-alias` non esportato
  per i `PendingIntent`.

### M4. Eccezioni che possono uscire dalle coroutine senza gestore

- `BootReceiver.kt:21-27` e `VpnTileService.kt:67`, `:74-76`: c'è `finally` ma non `catch`.
- `MarshmelloApp.kt:27`: `SupervisorJob` senza `CoroutineExceptionHandler`.
- `PeerClient.kt:46`: `DatagramSocket()` fuori da `try` → `Waker.wake` → `AppViewModel.wake`.

Oggi `connect()` non lancia quasi mai, ma un'eccezione imprevista (Keystore, `VpnService.prepare`, socket) in
`viewModelScope` o in uno scope senza gestore chiude l'app.

**Come sistemare.** Un `CoroutineExceptionHandler` nello scope di `AppGraph`, `try/catch` nei ricevitori e nel
riquadro, e `runCatching` attorno a `sendMagicLocally`.

### M5. Riaccensione all'avvio senza rete

`BootReceiver.kt:16-28`. `BOOT_COMPLETED` arriva spesso prima che Wi-Fi o rete mobile siano pronti. `GoBackend`
riprova il DNS dell'endpoint per circa 10 s, poi `DNS_RESOLUTION_FAILURE`: la VPN resta spenta con la notifica e non ci
sono altri tentativi.

**Come sistemare.** Da verificare sul telefono. Se succede: aspettare una rete con `LocalNetworks` o un
`NetworkCallback`, oppure ritentare con `WorkManager` con vincolo di rete.

### M6. Il riquadro rapido annulla il proprio lavoro

`VpnTileService.kt:22`, `:39-42`, `:74-76`. `scope.cancel()` in `onDestroy` può annullare la coroutine di
`connect()` dopo il tocco. La notifica d'errore si perde perché `withContext` lancia `CancellationException` al
ritorno.

**Come sistemare.** Usare `graph.scope`.

### M7. Cambio di endpoint dopo 20 s: tempi e keepalive

`TunnelManager.kt:173`, `:231-232`. `appliedAt` si prende dopo `setState`. Un handshake molto veloce in LAN (meno di
un millisecondo dopo `wgTurnOn`) può risultare «più vecchio» di `appliedAt`, e dopo 20 s si cambia endpoint senza
motivo. Con un `.conf` senza `PersistentKeepalive` e senza traffico non c'è mai handshake: l'endpoint si alterna ogni
20 s, e ogni volta il tunnel si spegne e si riaccende.

**Come sistemare.**
- Prendere il tempo prima di `setState`, oppure usare `hs < appliedAt - 1_000` come già fa `checkExit`.
- Cambiare endpoint per mancanza di handshake solo se `persistentKeepalive > 0`.

### M8. VPN spenta dalle impostazioni di Android: `vpnWanted` resta vero

`TunnelManager.kt:74-81`. Se l'utente revoca la VPN da Android o accende un'altra VPN, all'avvio successivo del
telefono marshmelloVPN si riaccende.

**Come sistemare.** Su `DOWN` non chiesto, quando non è in corso una riconfigurazione, mettere `vpnWanted = false`.

### M9. Aggiornamento senza conferma: manca il permesso

`UpdateManager.kt:206`. Senza `<uses-permission android:name="android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION"/>`
(livello normale, da API 31) `USER_ACTION_NOT_REQUIRED` viene ignorato: serve sempre la conferma.

**Come sistemare.** Aggiungerlo al manifesto. Facoltativo: `followSslRedirects(false)` nell'OkHttp degli
aggiornamenti. Oggi il traffico in chiaro è già vietato dal sistema e l'impronta SHA-256 protegge comunque.

### M10. Keystore sul thread principale

`Store.kt:77-80`: `setupComplete` decifra la chiave privata. Si chiama da `AppViewModel.kt:49`, da
`BootReceiver.kt:19`, da `VpnTileService.kt:70` e a ogni `afterAccountChange`. Ogni chiamata è una richiesta al
Keystore (decine di millisecondi): non è un crash, ma con StrictMode attivo verrebbe segnalata.

**Come sistemare.** Un flag in chiaro «chiave presente» per `setupComplete`; decifrare solo dove serve la chiave.

### M11. Bordo a bordo su Android 15: il primo avvio va sotto le barre di sistema

`SetupScreen.kt:80`. C'è `imePadding()` ma non `safeDrawingPadding()` o `systemBarsPadding()`. Con target 35 il
bordo a bordo è obbligatorio: il marshmallow va sotto la barra di stato e l'ultima riga sotto la barra di
navigazione. `HomeScreen` usa `Scaffold` e va bene.

### M12. API tipizzate dei `Parcelable` su Android 13

`MainActivity.kt:133-145`, `InstallResultReceiver.kt:17-22`. Usare `IntentCompat.getParcelableExtra` e
`getParcelableArrayListExtra` di `core-ktx`: evitano un bug noto della versione tipizzata su API 33.

### M13. `ActivityNotFoundException` non gestite

- `RemoteDesktop.kt:47-49`: ripiego `https://` senza `try`.
- `HomeScreen.kt:157`: impostazioni «installa app sconosciute».
- `importFile.launch` e `pickFiles.launch`, su dispositivi senza DocumentsUI.

Sono rare, ma chiudono l'app. Basta un `try/catch` con un messaggio.

### M14. Desktop remoto: indirizzo non controllato

`RemoteDesktop.kt:19`, `:30`. L'indirizzo arriva dal server e finisce nell'URI `rdp://` e nel file `.rdp`. Con una
`&` o un a capo si potrebbero aggiungere parametri RDP (per esempio `drivestoredirect`). Il server è fidato, ma basta
controllare `IpText.isIpv4(address)` prima di costruire l'URI o il file.

### M15. Appunti: testi che possono essere password

`HomeScreen.kt:118`, `NotificationActionReceiver.kt:24`. Da Android 13 marcare il `ClipData` con
`ClipDescription.EXTRA_IS_SENSITIVE`: così Android non mostra l'anteprima del testo copiato.

### M16. Invio di file grandi

- `SyncClient.kt:163-167`: oltre il limite del server (100 MB di predefinito) Kestrel risponde 413 subito. OkHttp sta
  ancora scrivendo e riceve un errore di scrittura: l'utente legge «Il server non risponde» invece di «troppo grande».
  Rimedio: intestazione `Expect: 100-continue`, che OkHttp e Kestrel supportano.
- `Transfers.kt:139-146`: quando il fornitore non dice la dimensione, il file viene copiato nella cache senza limite.
  Rimedio: fermarsi oltre una soglia.

### M17. Nome del file tagliato a 150 caratteri

`PlanciaModel.kt:139-146`. Il taglio avviene dopo `trimEnd('.', ' ')`, quindi il nome può finire con «.» o con uno
spazio, che il server rifiuta (`invalid_file_name`). Può anche spezzare una coppia surrogata (emoji).

**Come sistemare.** Tagliare prima di `trim`, rifare `trimEnd` dopo, ed evitare di spezzare i surrogati.

### M18. Intent rielaborati quando si riapre l'app da «Recenti»

`MainActivity.kt:54`. Dopo che l'activity è stata chiusa, la riapertura da «Recenti» ripresenta l'intent originale
(`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`): ricompaiono importazione, condivisione o «Accetta». Con C1 sistemato è solo
fastidioso.

**Come sistemare.** Ignorare gli intent con quel flag.

### M19. Importare un `.conf` con un account già presente

`Accounts.kt:76-91`, `:146`. Il vecchio account resta salvato, il telefono resta registrato sul server e «Esci» non lo
toglie più, perché `manual == true`. Il costruttore lo aveva già segnalato.

**Come sistemare.** Dentro la conferma di C1 proporre «togli prima il telefono dall'account attuale».

### M20. Giro ogni 30 s anche dietro, con la VPN accesa

`Poller.kt:47-54`. Due chiamate HTTPS ogni 30 s, 24 ore su 24, finché la VPN è accesa. È una scelta del progetto, ma
sulla rete mobile consuma batteria.

**Come sistemare.** Con l'app dietro, panoramica ogni 2–5 minuti e solo il controllo dei file in arrivo a ogni giro.

---

## Verificato e a posto

- **Manifesto (target 35).**
  - Activity esportata solo con i filtri necessari; riquadro esportato con `BIND_QUICK_SETTINGS_TILE`; ricevitori
    non esportati (i broadcast di sistema arrivano lo stesso).
  - `FileProvider` non esportato con `grantUriPermissions`: autorità `${applicationId}.files` = `packageName +
    ".files"`, percorso `cache-path rdp/` = `cacheDir/rdp`.
  - Il `GoBackend$VpnService` con `BIND_VPN_SERVICE` arriva dal manifesto della libreria (unione dei manifesti).
  - Nessun servizio in primo piano, quindi nessun tipo da dichiarare.
- **Primo avvio.**
  - `AppGraph` non fa rete né crittografia pesante sul thread principale. Il `GoBackend` è pigro e la libreria nativa
    si carica nel primo `connect` su IO; `setAlwaysOnCallback` statico non carica la libreria.
  - PBKDF2 (600 000 iterazioni) solo dentro `io {}` o `session.call` su IO.
  - Canali di notifica creati in `Application.onCreate`, prima di ogni notifica. `POST_NOTIFICATIONS` chiesto da API
    33 e controllato prima di ogni notifica.
  - `PendingIntent` `IMMUTABLE`, tranne quello esplicito e `MUTABLE` di PackageInstaller (corretto).
    `startActivityAndCollapse(PendingIntent)` da API 34.
  - Permesso VPN: `VpnService.prepare` con `StartActivityForResult`, e `connect` dopo `RESULT_OK`.
- **WireGuard.** Nome del tunnel `marshmelloVPN` (13 caratteri, valido). Profilo wg-quick senza `LanEndpoint`, letto
  con `Config.parse`. `setState` sempre su IO sotto mutex. Il keepalive 25 del server evita l'alternanza
  dell'endpoint.
- **Segreti.**
  - AES-256-GCM nel Keystore senza autenticazione dell'utente, quindi la chiave non si invalida cambiando il blocco
    schermo. IV generato dal Keystore e salvato.
  - Una decifratura fallita dà `null`: si torna al primo avvio o a «password illeggibile», senza crash.
  - Backup e trasferimento tra dispositivi esclusi.
  - Nessun `Log` nel codice; i `toString` non mostrano segreti.
- **TLS.** OkHttp con i controlli predefiniti, nessun «fidati di tutti».
- **Aggiornamenti.**
  - Release e allegati solo `https`; bozze e prerelease scartate.
  - L'impronta da `SHA256SUMS.txt` della stessa release si verifica (a tempo costante) **prima** di aprire la sessione.
  - `setAppPackageName` sulla sessione; versioni più vecchie mai proposte (Android le rifiuta comunque).
- **File in arrivo.** Nome dall'elenco JSON (non da `X-File-Name`, che il server codifica come URL), ripulito da
  `safeLocalName` (niente `/ \ :` e niente nomi solo di punti), salvato con MediaStore. I testi automatici solo se
  ≤ 64 KB dichiarati.
- **Protocollo, uguale a Windows e al server.**
  - Segreto di accesso: sale, PBKDF2-SHA256 e HKDF «rdpm-sync/v1/auth».
  - Corpi di `register`/`login`/`devices`.
  - `X-Device-Name`, `to`/`name` codificati in modo corretto (spazio `%20`, `+` `%2B`), percorsi con
    `addPathSegment`.
  - Panoramica: `connected`, `lastContact`, `owner`, `deviceId`.
  - Testi `messaggio.mvpn.txt` UTF-8 senza BOM.
  - JSON fra PC in camelCase con i null omessi, compatibile con `JsonSerializerDefaults.Web`; UDP 51830.
  - Endpoint LAN con la stessa /24.
  - Uscita da casa: `0.0.0.0/0` aggiunto, DNS di riserva `1.1.1.1, 9.9.9.9`, prova TCP 1.1.1.1:443 entro 5 s.

---

## Secondo controllo

Data: 6 dicembre 2026. Controllo mirato, in sola lettura e senza compilare, del commit `84e0686` («marshmelloVPN per
Android 1.0.0», unico commit del repository) contro questa revisione e la sezione «Correzioni dopo la revisione» di
`docs/rapporto-costruzione.md`. Le righe qui sotto sono quelle di `84e0686`.

**Esito: da sistemare prima di pubblicare (1 importante nuovo).** Tutti i critici e gli importanti della prima
revisione sono sistemati; la correzione di I3 apre però un problema nuovo (N1).

### Critici e importanti della prima revisione

| Voce | Esito | Prove |
|---|---|---|
| C1 | **Sistemato** | Manifesto `AndroidManifest.xml:63-79`: solo `content`, niente `BROWSABLE`, niente `file`, niente `application/json`. `MainActivity.kt:142`: VIEW solo `content://`. L'unica strada verso `Accounts.import` è `AppViewModel.confirmImport` (`AppViewModel.kt:180-204`), chiamata solo dal pulsante della finestra (`ImportConfirm.kt:117`); VIEW, menu e primo avvio passano tutti da `importFrom` → `previewImport` (`MainActivity.kt:73,142,162-175`; `AppViewModel.kt:163-173`), che legge senza toccare niente (`Accounts.kt:121`). SEND e SEND_MULTIPLE non importano mai (portano solo alla scelta del PC). Con la VPN accesa la finestra lo dice (`ImportConfirm.kt:86`) e la VPN si ricollega solo dopo la conferma (`AppViewModel.kt:206-218`). La finestra c'è anche sopra il primo avvio (`MainActivity.kt:108`). Rete `/0` e `http://` non permesso segnalati (`ImportSummary.kt:46-50`). |
| C2 | **Sistemato** | Un solo riferimento (`refs/heads/main`), reflog vuoto, nessuno stash, 118 oggetti raggiungibili = 118 oggetti totali (nessun oggetto orfano). Ricerca senza distinzione di maiuscole in **tutti** gli oggetti (`git cat-file --batch-all-objects`, blob, alberi e commit) di: nome utente del PC, percorsi locali di Windows (cartella dell'utente, dei documenti e dei dati delle app), marca del NAS e suoi domini, nomi delle altre cartelle e progetti privati indicati dal coordinatore, servizi DNS dinamici: **nessun risultato**. Nessun dominio reale: gli URL presenti sono `example.com`, IP privati di esempio, GitHub, Android, Apache. «registrationCode» compare solo come nome di campo; l'unico valore è un segnaposto nelle prove; i due `.rdpmconfig` di prova sono identici agli esempi pubblici del client Windows. Autore del commit con indirizzo `users.noreply.github.com`. |
| I1 | **Sistemato** | `AccountSession.kt:63-75`: `password_changed` come `invalid_credentials` (token tolto, nessun altro tentativo, `SignInRequiredException`). Motivo salvato e mostrato (`MarshmelloApp.kt:42-46`, `Poller.kt:88-92,114-118`, `HomeScreen.kt:136-137,189`). |
| I2 | **Sistemato** | `Accounts.kt:84-91`: prima del `POST /v1/vpn/devices` si leggono i dispositivi; stesso nome (senza maiuscole, come `NOCASE` del server) con un'altra chiave → `NameTakenException` con il primo nome libero. `VpnProfile.kt:120-131` (`freeName`): base ripulita con le regole del server, suffisso « 2», « 3»…, taglio a 64 **prima** del suffisso, `trimEnd` (niente spazi ai bordi), solo caratteri ammessi. Il nome proposto torna nel modulo (`SetupScreen.kt:62-66`) e nella conferma (`AppViewModel.kt:198-199`). |
| I3 | **Sistemato, ma vedi N1 e N2** | `network_security_config.xml:10`; `ServerUrl.kt:42-66`; `requireAllowed` in accesso, nuovo accesso e importazione (`Accounts.kt:61,105,161-162,183-184`); `followSslRedirects(false)` (`SyncClient.kt:55`, `UpdateManager.kt:62`). Schema in maiuscolo (`normalize` lo porta in minuscolo, `ServerUrl.kt:24`), credenziali nell'URL (`http://10.0.0.1@nome` → l'host controllato è `nome`, e `normalize` toglie la parte prima di `@`), nomi che il DNS risolve in IP privati (qualsiasi nome è rifiutato: si guarda solo il testo, mai il DNS), IPv6, interi, esadecimali, punto finale: tutti rifiutati. |
| I4 | **Sistemato** | `InstallResultReceiver.kt:19-24` non apre più finestre; `UpdateManager.kt:278-288` stato `NeedsConfirmation` e notifica se l'app è dietro; conferma aperta dall'activity (`MainActivity.kt:89-94,155`; `UpdateManager.kt:126-138`). `PendingIntent` della notifica esplicito verso `MainActivity`, `IMMUTABLE`, con il gettone (`Notifications.kt:54-59,140-145`); l'activity lancia solo l'intent salvato che ha dato PackageInstaller, mai un intent arrivato da fuori: nessun reindirizzamento possibile. «Più tardi» abbandona la sessione (`UpdateManager.kt:109-120`). |
| I5 | **Sistemato** | `Poller.kt:109-113,131-136,145-158`: riga mancante, nome o proprietario diverso, `device_unknown` → ricerca per chiave pubblica (il server la restituisce in `GET /v1/vpn/devices`); rinominato → nome nuovo; tolto → scheda con «Registra di nuovo» (`HomeScreen.kt:199-205`, `Accounts.kt:221-234`). `device_unknown` negli invii con un messaggio chiaro (`PlanciaModel.kt:127`). |
| I6 | **Sistemato** | `TunnelManager.kt:211-227`: `reapply` controlla `getState` dopo un errore, stato «problema», notifica e nuovi tentativi (`TunnelManager.kt:235-244`); usato per rete, endpoint e uscita (`TunnelManager.kt:175,308,326,351`); controllo anche nel giro (`TunnelManager.kt:282-284`). |
| I7 | **Sistemato** | `TunnelManager.kt:279-291`: `getStatistics` sotto `mutex.tryLock`; nessun'altra chiamata alla libreria fuori dal mutex. |
| I8 | **Sistemato** | `Dialogs.kt:137` chiave `device|address`; PC senza proprietario esclusi (`PlanciaModel.kt:48-49`, `HomeScreen.kt:302`). |

### Problemi nuovi

#### N1 (importante). `http://` verso un IP privato parte anche con la VPN spenta: token e segreto di accesso in chiaro su reti altrui

- **Dove:** `ServerUrl.kt:42-53` (la regola guarda solo l'indirizzo); `AccountSession.kt:37-48` e `:53-76` (ogni
  chiamata usa l'URL salvato, senza guardare il tunnel); `Accounts.kt:161-176` (se il pubblico non risponde si salva
  per sempre l'interno `http://10.66.0.1:8787`); `ServerUrl.kt:18` (un IP scritto senza schema diventa `http://`).
- **Cosa:** un indirizzo privato non vuol dire «rete di casa»: il Wi-Fi di un bar o di un albergo usa gli stessi
  intervalli (spesso proprio 192.168.1.0/24). Se l'URL salvato è `http://…` (l'utente ha scritto l'IP del NAS di casa,
  oppure l'importazione con la VPN accesa ha ripiegato sull'indirizzo interno perché il pubblico non rispondeva, caso
  comune in casa senza «hairpin NAT»), con la VPN spenta e l'app aperta il giro dei 30 s manda il token in chiaro a
  chiunque risponda a quell'indirizzo sulla rete del momento (o al gestore dell'hotspot, per `10.66.0.1`). Chi risponde
  `401` ottiene subito anche il segreto di accesso, perché `AccountSession.call` rifà l'accesso da solo: con quel
  segreto si entra nell'account, si registra un dispositivo e si entra nella rete di casa.
- **Correzione:** le chiamate `http://` solo con la VPN accesa (stato `Up`) e con l'indirizzo dentro le reti del
  tunnel; altrimenti niente richiesta ed errore chiaro («Il server «http://…» si usa solo con la VPN accesa: accendila
  o usa l'indirizzo «https://»»). Meglio ancora: salvare sempre l'URL pubblico `https` come principale e usare
  l'interno solo come ripiego per singola chiamata quando il tunnel è su. In ogni caso niente nuovo accesso automatico
  (che manda il segreto) verso un `http://` fuori dal tunnel.

#### N2 (minore). Zeri iniziali negli IPv4: `http://010.0.0.1` passa il controllo come 10.0.0.1

- **Dove:** `ServerUrl.kt:91-103` (`parseIpv4` accetta «010»).
- **Cosa:** OkHttp 4 non riscrive l'host e lo passa al risolutore di Android, che con ogni probabilità lo legge alla
  maniera di `inet_aton` (ottale: 010 = 8), cioè 8.0.0.1, un indirizzo pubblico. Stesso discorso per `172.016.x.x`
  (= 172.14, pubblico). Non dà più di quanto un file malevolo non possa già fare con un suo `https://`, ma è un modo
  di aggirare la regola.
- **Correzione:** in `parseIpv4` rifiutare le parti con zero iniziale (`p.length > 1 && p[0] == '0'`).

#### N3 (minore). `checkPhone` può rimettere il profilo vecchio dopo un cambio di account

- **Dove:** `Poller.kt:136,145-156`.
- **Cosa:** `profile` è letto all'inizio del giro; se intanto l'utente conferma un'importazione o cambia account e la
  nuova registrazione ha un nome diverso (per esempio «Pixel 8 2»), `store.profile = profile.copy(deviceName = …)`
  scrive il profilo **vecchio** (indirizzo, chiave del server, endpoint) accanto alla chiave privata nuova: la VPN non si
  collega finché non si rifà l'importazione. Finestra stretta (la durata delle chiamate del giro).
- **Correzione:** dentro `checkPhone` rileggere `store.profile` e aggiornare il nome solo se è ancora lo stesso profilo
  (stesso indirizzo), altrimenti lasciar perdere.

#### N4 (minore). Un secondo file in arrivo sostituisce quello in conferma

- **Dove:** `AppViewModel.kt:163-168`, `ImportConfirm.kt:39-40`.
- **Cosa:** se arriva un altro VIEW mentre la finestra è aperta, `pendingImport` cambia sotto il dito dell'utente (e
  la casella «Togli prima il telefono…» torna vera). Serve un'app che riesca ad aprire un'activity mentre la nostra è
  davanti (Android 10+ lo limita molto), quindi rischio basso.
- **Correzione:** con una conferma già aperta, ignorare il file nuovo (o chiedere prima di sostituirla).

### Minori della prima revisione

M5 e M16 sono sistemati solo in parte (niente `WorkManager` con vincolo di rete; niente `Expect: 100-continue`), come
detto nel rapporto: **non bloccano la pubblicazione**. Gli altri minori risultano sistemati come descritto; nessuno
blocca.

---

## Terzo controllo

Data: 6 dicembre 2026. Controllo mirato, in sola lettura e senza compilare, del commit `cfb1c72` (sopra `84e0686`)
contro N1–N4 del «Secondo controllo» e le note «Dopo il secondo controllo (N1–N4)» di `docs/rapporto-costruzione.md`.
Le righe qui sotto sono quelle di `cfb1c72`.

**Esito: da sistemare prima di pubblicare.** N2, N3 e N4 sono sistemati. N1 è sistemato per il tunnel, per i nomi e
gli IP pubblici e per l'indirizzo interno; resta aperta la strada «Lan» (N1-bis).

### N1–N4

| Voce | Esito | Prove |
|---|---|---|
| N1 | **In parte** (vedi N1-bis) | Ogni richiesta al server passa da `SyncClient.send`, che ferma un `http://` con strada `Blocked` prima di aprire la connessione (`SyncClient.kt:259`); nessun'altra chiamata HTTP porta token o segreti (l'unico altro client è quello degli aggiornamenti, solo GitHub `https`, senza credenziali). `followRedirects(false)` (`SyncClient.kt:74`). Strada predefinita `Blocked` finché `AppGraph.start` non la collega al tunnel (`MarshmelloApp.kt:68`). L'indirizzo interno si usa solo con strada `Tunnel` (`SyncClient.kt:64-67`, `AccountSession.kt:50-56`) e solo se la richiesta al principale non è partita; come principale si salva sempre il primo indirizzo permesso del file (`Accounts.kt:189-192`). Il nuovo accesso automatico parte solo con `https://` o `Tunnel` (`AccountSession.kt:105-112`). Controllate tutte le strade: plancia, file in arrivo e in uscita, testi, registrazione del dispositivo, accesso, nuovo accesso automatico e a mano. Fuori da `Tunnel` e `Lan` nessuna manda token o segreti. |
| N2 | **Sistemato** | `ServerUrl.kt:98-99`: niente zeri iniziali; `010.0.0.1` e `172.016.0.1` non passano più. |
| N3 | **Sistemato** | `Poller.kt:150-151,159`: dopo la chiamata rilegge profilo e chiave, tocca solo lo stesso telefono e scrive sul profilo riletto. |
| N4 | **Sistemato** | `AppViewModel.kt:168,171,182-185`: con una conferma aperta il file nuovo si ignora (prima e dopo la lettura) e la finestra lo dice. Testo, nome e casella non cambiano. |

C2 regge ancora: un solo riferimento, nessuno stash, 161 oggetti raggiungibili = 161 totali. La stessa ricerca su tutti
gli oggetti (nome utente, frammenti di percorso di Windows, marca del NAS e domini, cartelle e progetti privati,
servizi DNS dinamici, dominio del prodotto desktop) dà **0 risultati**. Autori e committer con indirizzi
`users.noreply.github.com`.

### Problemi nuovi o rimasti

#### N1-bis (importante). Con la strada «Lan» il token parte in chiaro ogni 30 s, e la password a mano anche

- **Dove:** `CleartextPolicy.kt:43-45` (Wi-Fi o cavo nella stessa /24 → `Lan`); `SyncClient.kt:259` (`Lan` passa come
  `Tunnel`); `AccountSession.kt:108-110` e `MANUAL_ON_LAN` (`:144`); `Accounts.kt:125-137` (`signInAgain` non guarda
  la strada).
- **Cosa:**
  - La /24 non dice «casa». 192.168.0.0/24 e 192.168.1.0/24 sono le reti predefinite della maggior parte dei router,
    di casa e di bar e alberghi. Con l'indirizzo di casa scritto a mano (per esempio `http://192.168.1.10:8787`) e un
    Wi-Fi altrui con la stessa /24, il giro manda il token in chiaro a chiunque prenda quell'IP. Succede con l'app
    aperta (plancia e file ogni 30 s) e anche con la VPN accesa, se l'indirizzo non è fra le reti del tunnel. Lo stesso
    vale per i file e i testi inviati.
  - Il token basta per tutto l'account, compreso `POST /v1/vpn/devices`: un dispositivo nuovo e quindi la rete di casa.
  - Il nuovo accesso automatico è fermato, ma chi risponde `401` fa comparire «rifai l'accesso qui». La password scritta
    dall'utente parte poi con `signInAgain` → `send` → `Lan`, cioè in chiaro verso lo stesso estraneo. Il messaggio
    dice proprio il contrario («la password viaggerebbe senza cifratura»).
- **Raccomandazione: chiedere il tunnel.** Nessuna richiesta con token o segreto di accesso su `Lan`: in `send`
  trattare `Lan` come `Blocked`. La sola eccezione accettabile è il primo accesso o la registrazione scritti a mano
  nel primo avvio (non c'è ancora niente da rubare, se non quello che l'utente scrive, e lo avvisa
  `cleartextProblem`). Il nuovo accesso a mano con `Lan` va fermato come quello automatico, con il testo «accendi la
  VPN oppure usa «https://»». Chi ha solo un `http://` della rete di casa usa il file di configurazione del server
  (ha `https://` e l'interno `10.66.0.1`) o accende la VPN. Riconoscere la rete di casa in modo più sicuro (SSID o
  BSSID) chiederebbe il permesso della posizione: sconsigliato.

#### N5 (minore). Durante una riconfigurazione la strada resta «Tunnel» anche se il tunnel è giù per un attimo

- **Dove:** `TunnelManager.kt:104-108` (`tunnelNetworks` guarda solo la fase `Up`); `TunnelManager.kt:194-215`
  (`apply` con `reconfiguring = true`).
- **Cosa:** il passaggio fra un profilo e l'altro (cambio di rete, di endpoint, di uscita) spegne e riaccende il tunnel
  della libreria, ma la fase resta `Up`. Una richiesta `http://` in quel momento passa il controllo come `Tunnel` e,
  senza «VPN sempre attiva con blocco», può uscire dalla rete del momento. Finestra breve.
- **Correzione:** `tunnelNetworks()` vuoto mentre `reconfiguring` è vero.

---

## Quarto controllo

Data: 6 dicembre 2026. Ultimo controllo prima della pubblicazione, in sola lettura e senza compilare, dei commit
`31a71bd` (cambio dell'uscita da casa, trovato nell'emulatore) e `51a872d` (N1-bis e N5). Le righe qui sotto sono
quelle di `51a872d`.

**Esito: da sistemare prima di pubblicare (1 importante nuovo, in `31a71bd`).** N1-bis e N5 sono sistemati.

### N1-bis e N5

| Voce | Esito | Prove |
|---|---|---|
| N1-bis | **Sistemato** | Tolta la strada `Lan`: `CleartextPolicy.kt:26-31` dà `Tunnel` solo con la VPN su e l'IP dentro le reti del profilo applicato, altrimenti `Blocked`. `SyncClient.kt:259` ferma ogni `http://` che non è `Tunnel`; `SyncClient.kt:38` (`https` = via libera). Il nuovo accesso automatico parte solo con `https` o `Tunnel` (`AccountSession.kt:106`) e non chiede più la password a mano fuori dal tunnel. Accesso, registrazione e nuovo accesso a mano vogliono `https` (`Accounts.kt:64,128`; `ServerUrl.kt:59-63`). L'interno `http://` si usa solo come ripiego dentro il tunnel (`SyncClient.kt:64-67`). L'importazione preferisce l'`https` del file (`Accounts.kt:192-193`) e la conferma avvisa se manca (`ImportSummary.kt:47-52`). Fuori dal tunnel nessuna strada manda token, segreto o password. |
| N5 | **Sistemato** | `TunnelManager.kt:117-121`: nessuna rete del tunnel mentre `reconfiguring` o `recovering`, quindi niente `http://` in quei momenti. |

C2 regge ancora: un solo riferimento, nessuno stash, 211 oggetti raggiungibili = 211 totali. La stessa ricerca su tutti
gli oggetti dà **0 risultati**; autori e committer con indirizzi `users.noreply.github.com`.

### `31a71bd`: cose controllate e a posto

- **«Scollega» contro il rimedio dei 5 s: a posto.** Con «Scollega» dall'app o dal riquadro rapido
  (`VpnTileService.kt:68`), `disconnectLocked` (`TunnelManager.kt:170-187`) lavora sotto il mutex con
  `reconfiguring = true` e poi azzera `base` e la fase. Il rimedio riaccende solo sotto lo stesso mutex e solo se
  `base != null && isUp` (`TunnelManager.kt:215`). Un DOWN arrivato dopo lo spegnimento si ignora perché la fase non è
  più `Up` (`:87`). In ogni ordine possibile lo stato finale resta spento e `vpnWanted` resta falso.
- **Nessun ciclo senza fine.**
  - Il secondo tentativo dopo `UNABLE_TO_START_VPN` è uno solo (`:229-237`).
  - Il rimedio scatta al massimo una volta ogni 30 s (`:91`); una seconda caduta nella finestra va nel ramo «spenta da
    fuori».
  - I nuovi tentativi sono quattro (`:285-294`) e la prova dell'uscita dura al massimo 15 + 5 s.
  - Nessun lavoro che resta appeso: le coroutine sono brevi e limitate.
- **VPN sempre attiva: a posto.** Il gestore non accende niente mentre la fase è `Up`, cioè anche durante il rimedio
  (`MarshmelloApp.kt:73`).
- **Ritorno all'uscita applicata: a posto.** Se il cambio non riesce col tunnel su, la scelta salvata torna a quella
  applicata (`:199-204`); il `ViewModel` la rilegge.

### Problemi nuovi

#### N6 (importante). Dopo un cambio automatico di profilo l'uscita da casa può spegnersi per sempre, e con l'app dietro senza dirlo

- **Dove:** `TunnelManager.kt:257-262` (ogni `reapply` riuscito con l'uscita lancia `checkExit`); `:385-404` (se non
  arriva un handshake entro 15 s o la prova non risponde: `store.exitWanted = false`, profilo senza uscita, solo un
  avviso in `_notices`); `AppViewModel.kt:108` (gli avvisi diventano solo un messaggio nell'app aperta: con l'app dietro
  non li vede nessuno).
- **Cosa:** prima di `31a71bd` la prova si faceva solo quando l'utente accendeva l'uscita o collegava la VPN. Ora parte
  anche dopo ogni cambio automatico: cambio dell'endpoint per mancanza di risposta (`:352-359`), cambio fra rete di
  casa e Internet (`:373-376`), rimedio dei 5 s. Il caso tipico è un bar con il Wi-Fi a «portale di accesso»: niente
  handshake per 20 s, cambio dell'endpoint, prova fallita, uscita spenta e scelta dimenticata. Dopo l'accesso al portale
  il traffico del telefono esce dal Wi-Fi del bar, mentre l'utente crede di uscire da casa. Lo stesso succede per un
  attimo di rete debole. Nessuna notifica, se l'app è dietro.
- **Correzione:** dopo un cambio **automatico** una prova fallita non tocca `exitWanted`. Lo stato diventa
  «Non disponibile» e l'uscita resta applicata (meglio senza Internet che in chiaro senza saperlo). Si riprova al giro
  dopo o al prossimo cambio, con una notifica se l'app è dietro. Spegnere l'uscita (e dirlo) resta solo per la prova
  fatta subito dopo che l'utente l'ha accesa, come dice il progetto.

#### N7 (minore). Il rimedio dei 5 s scambia uno spegnimento di sistema per la chiusura in ritardo

- **Dove:** `TunnelManager.kt:90-96`.
- **Cosa:** un DOWN entro 5 s da **qualsiasi** `apply` riaccende il tunnel una volta. `appliedAt` si aggiorna anche
  dopo il collegamento e dopo i cambi automatici di rete e di endpoint. Se proprio in quei 5 s l'utente spegne la VPN
  dalle impostazioni di Android, o un'altra app VPN prende il posto, il tunnel si riaccende una volta. Nel secondo caso
  il tentativo fallisce per il permesso, e restano una notifica «La VPN si è spenta» e quattro tentativi inutili. Con
  «Scollega» dall'app o dal riquadro non succede.
- **Correzione:** prima del rimedio controllare `VpnService.prepare(context) == null`, e far scattare il rimedio solo
  dopo un cambio di profilo con il tunnel già su (non dopo il primo collegamento).

---

## Quinto controllo

Data: 6 dicembre 2026. Controllo mirato, in sola lettura e senza compilare, del commit `3e051b2` (N6 e N7). Le righe
qui sotto sono quelle di `3e051b2`.

**Esito: pronta da pubblicare.** N6 e N7 sono sistemati e non ci sono critici né importanti nuovi; restano due minori
che non bloccano.

### N6 e N7

| Voce | Esito | Prove |
|---|---|---|
| N6 | **Sistemato** | Le regole sono in `ExitWatch.verdict` (`ExitWatch.kt:36-40`): dopo un collegamento o un cambio automatico una prova non riuscita dà `Retry` e non tocca mai `exitWanted`. Solo `User`, cioè la prova lanciata dal tocco (`TunnelManager.kt:214-220`, `reapply(on, User)`), può spegnere l'uscita (`:454-461`). Con `Retry` l'uscita resta applicata, lo stato è `NonRaggiungibile` («Uscita da casa: Internet non raggiungibile, riprovo…», `PlanciaText.kt:116`) e le nuove prove arrivano a 15 s, 30 s, 60 s, poi ogni 2 minuti (`ExitWatch.kt:32-33,42`; `TunnelManager.kt:463-474`). C'è una sola notifica (`exitNotified`, `setOnlyAlertOnce`, `Notifications.kt:127-138`), tolta quando la prova riesce (`:449-452`) o quando la VPN si ferma (`:419-432`). Un cambio automatico durante la prova chiesta dall'utente non le toglie il diritto di spegnere (`ExitWatch.mergeCause`). |
| N7 | **Sistemato** | `TunnelManager.kt:107-109` con `LateClose.shouldRecover` (`ExitWatch.kt:67-68`): il rimedio scatta solo entro 5 s da un **nostro** cambio con il tunnel già su (`switchedAt` si aggiorna solo in `reapply`, `:281`, mai nel primo collegamento) e solo se il permesso VPN è ancora nostro (`VpnService.prepare(context) == null`). Se un'altra app VPN prende il posto, niente rimedio. Lo stesso dovrebbe valere per «Disconnetti» dalle impostazioni di Android, che toglie il permesso all'app (da verificare sul telefono). |

### Coroutine, notifiche e batteria

- **Nessun doppione e nessuna coroutine appesa.** `startExitCheck` (`:409-417`) ferma la prova in corso prima di
  lanciarne un'altra, sotto `exitLock`. `stopExitWatch` (`:419-432`) è chiamato in ogni caso di spegnimento:
  «Scollega» o cambio di account (`:206`), uscita spenta (`:214`), tunnel perso (`:298`), spegnimento da fuori
  (`:120`). Dopo ogni attesa il giro esce se la VPN non è su o se l'uscita non è più applicata o voluta (`:473`); lo
  stesso controllo c'è prima di ogni prova (`probeAfterHandshake`, `:480-490`).
- **Batteria a posto.** Le prove ogni 2 minuti ci sono solo con la VPN su e l'uscita voluta e applicata. Si fermano con
  la VPN e muoiono con il processo: niente `AlarmManager` né `WorkManager`, nulla che si risvegli da solo.
- **Niente raffiche di notifiche.** Al massimo una per episodio, con un solo suono; un'altra arriva solo se Internet
  era tornato e poi cade di nuovo.

### Minori nuovi (non bloccano)

- **N8. Con un portale del Wi-Fi la prova riparte da capo a ogni cambio di endpoint.**
  - **Dove:** `TunnelManager.kt:444`; `poll` → `reapply` → `startExitCheck`.
  - **Cosa:** senza handshake, il cambio di endpoint ogni ~20 s (comportamento di prima) fa ripartire la prova con
    `failures = 0`: le attese non crescono mai oltre i primi passi e per 15 s di ogni giro lo stato è `InVerifica`. In
    `InVerifica` l'interruttore è disabilitato (`VpnCard.kt:86`): spegnere l'uscita riesce solo negli intervalli,
    mentre «Scollega» va sempre. La batteria non ne risente più di prima, perché i cambi di endpoint c'erano già, e
    la notifica non si ripete.
  - **Correzione:** lasciare attivo l'interruttore per spegnere anche in `InVerifica`, e/o mettere `InVerifica` solo
    alla prima prova di un episodio.
- **N9. Notifica rimasta dopo la morte del processo.**
  - **Dove:** `Notifications.kt:127-138`, `exitNotified` vive solo in memoria.
  - **Cosa:** se il processo muore con la notifica fuori, al riavvio nessuno la toglie finché non riesce una prova.
  - **Correzione:** `cancelExitProblem()` in `AppGraph.start`.

C2 regge ancora: un solo riferimento, nessuno stash, 244 oggetti raggiungibili = 244 totali. La stessa ricerca su tutti
gli oggetti dà **0 risultati**; autori e committer con indirizzi `users.noreply.github.com`.

---

## Controllo 1.0.1

Data: 6 dicembre 2026. Controllo mirato, in sola lettura e senza compilare, del commit `14904f1` (1.0.1: VPN spenta da
fuori spiegata, niente registrazione fantasma). Le righe qui sotto sono quelle di `14904f1`. Per il punto I ho letto
anche il bytecode di `GoBackend` della libreria `tunnel-1.0.20230706` (cache di Gradle, con `javap`).

**Esito: da sistemare prima di pubblicare (1 importante).** I due requisiti sono rispettati, ma il caso del
resoconto dal campo (importazione con la VPN accesa) può ancora chiudere il tunnel, e adesso con una spiegazione
sbagliata.

### Requisiti

| Voce | Esito | Prove |
|---|---|---|
| (1) Chiusura da fuori spiegata | **Sistemato** | `TunnelManager.kt:111,120-128`: con il permesso perso (`VpnService.prepare != null`) il testo è «Un'altra app VPN (per esempio Tailscale) ha preso il posto…», altrimenti «La VPN è stata spenta da Android o da un'altra app.». Il testo va negli avvisi e nello stato (`TunnelPhase.Error` con il testo), e c'è la notifica solo con l'app dietro (`foreground` da `MainActivity` `onStart`/`onStop`). La scelta è una funzione pura, `VpnStop.closedFromOutside` (`VpnStop.kt:28-29`), provata in `VpnStopTest`. I testi del permesso citano «VPN sempre attiva» di un'altra app (`VpnStop.kt:17-22`; `TunnelManager.kt` `connectLocked`; `MainActivity` anche quando la finestra del permesso non si apre). `vpnWanted = false` resta, quindi `TunnelPhase.Error` non fa ripartire i nuovi tentativi (`retryLater` e `scheduleRetry` vogliono `vpnWanted`). |
| (2) Niente dispositivo fantasma | **Sistemato** | `Accounts.kt:229-231` e `OldRegistration.kt:13-23`: con lo stesso account la vecchia registrazione si toglie con la sessione nuova, solo **dopo** che la nuova è andata (`signIn` lancia prima, per esempio `NameTakenException`). 404 va bene, gli altri errori danno un avviso. Niente cancellazione se i nomi sono uguali senza badare alle maiuscole. Provato in `OldRegistrationTest`. |

### Regressioni su «Scollega», riconfigurazione, N6 e N7

- **«Scollega» non mostra mai il testo «un'altra app VPN».** Con «Scollega» dall'app e dal riquadro
  (`VpnTileService.kt:68`), `disconnectLocked` (`TunnelManager.kt:197-215`) mette la fase a `Stopping` e
  `reconfiguring = true` prima di `setState(DOWN)`. Il DOWN sincrono si ignora, e una chiusura tardiva trova la fase
  diversa da `Up`. Lo stesso vale per ogni riconfigurazione (`apply`, anche il secondo tentativo) e per il rimedio N7,
  che scatta solo con il permesso ancora nostro. Il testo «un'altra app VPN» compare solo se il permesso è davvero
  perso.
- **N6:** `stopExitWatch` resta nel ramo della chiusura da fuori; nessun cambiamento.
- **N7:** stesso `permission` per decidere il rimedio e per il testo; nessun cambiamento.

### Il dispositivo vecchio si toglie in modo sicuro?

- **La registrazione attuale del telefono non si può togliere.** Il server cerca il nome esatto senza distinguere le
  maiuscole (`Store.cs:495-505`, colonna `NOCASE`), toglie solo gli spazi ai bordi e non unisce gli spazi interni né
  normalizza altro. I nomi sono solo ASCII, quindi `equals(ignoreCase)` dell'app e `NOCASE` di SQLite coincidono. La
  cancellazione avviene solo con nomi diversi anche senza maiuscole, cioè verso un altro dispositivo; il nome nuovo è
  quello restituito dal server (`withGrant`).
- **Resta un caso raro (minore, M-1.0.1-a).** Il vecchio nome viene dal profilo salvato. Se un PC ha rinominato il
  telefono mentre l'app non girava (il giro non l'ha ancora visto, oppure è fermo per «accedi di nuovo») e poi un
  altro dispositivo ha preso il vecchio nome, la cancellazione toglie **quel** dispositivo. Al contrario, se il
  telefono era stato rinominato, la vecchia registrazione rinominata resta come fantasma.
  - **Correzione più solida:** prima di `signIn` prendere la vecchia chiave pubblica; dopo, `listDevices` e togliere
    il dispositivo che ha **quella chiave** (con il suo nome di oggi), se non è il nome nuovo. Con lo stesso nome il
    server ha già sostituito la chiave, quindi non c'è niente da togliere.

### Problema nuovo

#### I (importante). Spegnere e riaccendere subito (importazione o cambio di account con la VPN accesa, «Registra di nuovo», «Scollega» seguito subito da «Collega») può chiudere il tunnel nuovo

- **Dove:**
  - `AppViewModel.kt:229-230` (`afterAccountChange`) e `:253-254` (`registerAgain`): `disconnect(byUser = false)` e
    subito `connect()`.
  - `TunnelManager.kt:289`: `switchedAt` si aggiorna solo in `reapply`, quindi la finestra del rimedio non copre il
    collegamento.
  - `TunnelManager.kt:112`.
- **Cosa:**
  - Nella libreria, `setStateInternal(DOWN)` fa `wgTurnOff`, poi `vpnService.stopSelf()`, poi `onStateChange`
    (bytecode di `GoBackend`). `VpnService.onDestroy`, quando arriva, fa `wgTurnOff` del tunnel **attuale** e
    `onStateChange(DOWN)`.
  - Se `connect()` parte prima che il servizio vecchio sia distrutto, la libreria riusa il servizio che sta morendo.
    È lo stesso meccanismo del cambio di profilo trovato nell'emulatore (`31a71bd`), ma qui il rimedio N7 non scatta,
    perché dopo un collegamento non è armato.
  - Esito: se il DOWN arriva con la fase già `Up`, si passa al ramo «spenta da fuori». La VPN resta spenta
    (`vpnWanted = false`), dopo il messaggio «La VPN si è ricollegata con il profilo nuovo» compare «La VPN è stata
    spenta da Android o da un'altra app.», e da dietro arriva anche la notifica. Se il DOWN arriva durante `apply`, la
    fase diventa `Up` con il tunnel giù, finché la rete di sicurezza del giro non dice «problema» e riprova dopo 30 s.
  - È la sequenza del resoconto dal campo: importazione, un handshake sul server, chiusura subito. Tailscale può aver
    contribuito, ma questa strada c'è anche senza un'altra VPN, e la 1.0.1 la spiegherebbe dando la colpa a «Android
    o un'altra app».
- **Correzione (piccola):** armare la finestra di `LateClose` anche per un collegamento che segue di poco uno
  spegnimento nostro. Per esempio `stoppedAt` in `disconnectLocked`, e in `connectLocked`, dopo un `apply` riuscito,
  `switchedAt = now` se `now - stoppedAt < 10 s`. Così il rimedio (con il controllo del permesso di N7) rimette su il
  tunnel e non si dice niente di sbagliato. Un primo collegamento a freddo resta escluso, come voleva N7.

### Minori

- **M-1.0.1-a:** il caso raro del vecchio nome, descritto sopra.
- **M-1.0.1-b. «Problema con la VPN» resta nella barra.** La notifica (`Notifications.kt:118-125`, `ID_VPN`) non si
  toglie al collegamento riuscito successivo. Succedeva già in 1.0.0 per `lost()`; ora è più visibile con il testo
  «un'altra app VPN» mentre la VPN è di nuovo su. **Non è importante per questa versione** (si scorre via e non porta
  a fare cose sbagliate). Correzione: `cancel(ID_VPN)` alla fine di un `connectLocked` riuscito.
- **M-1.0.1-c. «Disconnetti» dalle impostazioni di Android.** Android toglie il permesso all'app, quindi la 1.0.1 dice
  «Un'altra app VPN (per esempio Tailscale) ha preso il posto…» anche quando l'utente ha spento da sé dalle
  impostazioni (da verificare sul telefono). Testo più giusto: «Il permesso VPN è passato a un'altra app o è stato
  tolto dalle impostazioni di Android…».

Dati personali: la stessa ricerca su tutti i 281 oggetti (anche il tag `v1.0.0` e `origin/main`) dà **0 risultati**.

---

## Ricontrollo 1.0.1

Data: 6 dicembre 2026. Controllo mirato, in sola lettura e senza compilare, del commit `ff6bc21` (sopra `14904f1`).
Le righe qui sotto sono quelle di `ff6bc21`.

**Esito: pronta da pubblicare.** L'importante del «Controllo 1.0.1» è sistemato e non ci sono critici né importanti
nuovi.

### L'importante del «Controllo 1.0.1»

**Sistemato.**
- `disconnectLocked` segna `stoppedAt` dopo `setState(DOWN)` (`TunnelManager.kt:229`), cioè dopo lo `stopSelf()`
  della libreria.
- `connectLocked` (`:198-204`), entro 1,5 s da quello spegnimento, aspetta che il servizio vecchio si chiuda
  (`LateClose.waitBeforeConnect`, `ExitWatch.kt:81`). Entro 10 s arma `switchedAt` (`armsAfterConnect`, `:87`), quindi
  una chiusura tardiva passa dal rimedio (`TunnelManager.kt:121`) invece che dal ramo «spenta da fuori».
- Sono coperti l'importazione e il cambio di account con la VPN accesa, «Registra di nuovo» e «Scollega» seguito subito
  da «Collega».
- Un collegamento a freddo (`stoppedAt = 0`) non aspetta e non arma niente, come voleva N7.

### Problemi nuovi cercati

- **Nessuna attesa sul thread principale e nessun blocco.** `connectLocked` si raggiunge solo da `connectIf`, che
  lavora su `Dispatchers.IO` dentro il mutex (`:172-174`). Tutti i chiamanti sono sospesi o già su IO: `ViewModel`,
  riquadro, avvio del telefono, «VPN sempre attiva». `Thread.sleep` (al massimo 1,5 s) tiene il mutex, ma:
  - `onStateChange` e `VpnService.onDestroy` della libreria girano sul thread principale e non prendono il mutex,
    quindi la chiusura del servizio vecchio può arrivare proprio durante l'attesa;
  - il giro delle statistiche usa `tryLock`;
  - gli altri aspettano al massimo qualche secondo (1,5 s più i 2 + 1 + 2 s del secondo tentativo di `apply`, nel caso
    peggiore). Un «Scollega» durante l'attesa passa dopo il collegamento e lo spegne.
- **Nessun ciclo di rimedi.** Resta la regola di un rimedio ogni 30 s (`recoveredAt`); il rimedio che riarma
  `switchedAt` non può ripartire prima.
- **Uno spegnimento vero da fuori non viene «rimediato».** Un'altra app VPN, o «Disconnetti» dalle impostazioni di
  Android, tolgono il permesso: `VpnService.prepare != null`, quindi `shouldRecover` è falso e si va al ramo con il
  testo. Restano solo gli spegnimenti da fuori che lasciano il permesso a noi (casi di sistema rari): entro 10 s da un
  nostro spegnimento e riaccensione si rimettono su una volta. Accettabile.
- **Notifica tolta al collegamento riuscito.** `onProblem(null)` alla fine di `connectLocked` (`:208`) →
  `cancelVpnProblem` (`MarshmelloApp.kt:70`, `Notifications.kt:127-128`). M-1.0.1-b è sistemato.
- **Testo del permesso perso.** «La VPN è stata spenta da Android o da un'altra app VPN (per esempio Tailscale)…»
  (`VpnStop.kt:16-17`). M-1.0.1-c è sistemato.

### Minori rimasti (non bloccano)

- **Telefono molto lento.** Se il servizio vecchio non si chiude neanche in 1,5 s e la chiusura arriva **durante**
  `apply` (fase `Starting`), il DOWN si ignora. La fase diventa `Up` con il tunnel giù finché la rete di sicurezza del
  giro (`:poll`, `getState == DOWN`) non dice «problema» e riprova dopo 30 s. Si sistema da sola, con un avviso.
- **M-1.0.1-a (vecchio dispositivo tolto per nome e non per chiave)** non è toccato: resta il caso raro descritto nel
  «Controllo 1.0.1».

Dati personali: la stessa ricerca su tutti i 332 oggetti dà **0 risultati**.

---

## Controllo 1.0.2

Commit `0e0b9d3` (dopo la 1.0.1). Solo lettura, niente Gradle. Dal campo: nel Wi-Fi di un'altra casa con la stessa
192.168.1.x del NAS la 1.0.1 credeva di essere a casa, poi cambi e rimedi a ripetizione finché la VPN restava spenta.

**Esito: da sistemare, un solo punto importante (una riga).** Nessun critico. R1, R2 e R4 ci sono. R3 c'è da Android 11
in su; su Android 8, 9 e 10 (minSdk 26) il controllo nuovo «c'è un'altra VPN accesa?» conta anche la nostra (I-1.0.2-a).

### Requisiti

| | Esito | Dove |
|---|---|---|
| R1 casa dimostrata | FATTO | `TunnelManager.kt:497-510`, `HomeProbe.kt:54-84`, `EndpointPolicy.kt:15` |
| R2 endpoint stabile | FATTO | `EndpointPolicy.kt:24`, `:33`, `TunnelManager.kt:517-538` |
| R3 mai spenta da sola | FATTO da Android 11; **NON FATTO su Android 8–10** | `TunnelManager.kt:142-159`, `:320-359`; `ExitWatch.kt:78-102` |
| R4 scambio con Tailscale | FATTO | `TailscaleBridge.kt`, `TailscaleSwap.kt`, `AndroidManifest.xml:28` |

**R1.** L'endpoint di casa solo con la stessa /24 (`VpnEndpointChoice.matchingLocal`) **e** la prova; la prova parte
solo se l'indizio c'è. `HomeProbe.check`:
- il `Dns` risolve solo il nome pubblico, all'IP dell'endpoint di casa, e rifiuta ogni altro nome (`:56-59`);
- la `socketFactory` è quella della rete Wi-Fi o via cavo (`:63`, passata da `TunnelManager.kt:505`).
  `Network.getSocketFactory()` lega ogni socket a quella rete. Il proprietario della VPN può legarsi alla rete sotto il
  tunnel anche con 0.0.0.0/0, perché netd lo mette fra gli utenti che possono «proteggere» i socket. Quindi mai dal tunnel;
- `Proxy.NO_PROXY` (`:64`): giusto, un proxy del Wi-Fi porterebbe la richiesta altrove;
- certificati di sistema, e SNI e controllo del nome fatti con il nome pubblico (`url.host`);
- nessun redirect (`:69-70`);
- serve 200 con `"status":"ok"` (`:44-48`);
- 1,5 s per collegarsi e 3 s in tutto (`:66-68`);
- il risultato si tiene per reti locali, endpoint di casa e server (`TunnelManager.kt:500`).

La rete di sicurezza dei 20 s resta (`TunnelManager.kt:473-479`).

Può dire «casa» per sbaglio?
- Con l'uscita accesa: no, il socket è legato al Wi-Fi.
- Con un portale captive: no, il certificato non è per il nostro nome e i redirect sono spenti.
- Con il certificato di un altro nome: no (prova `HomeProbeTest` con `altro.example.com`).
- Con il server scritto come indirizzo IP: sì, vedi M-1.0.2-a. È un caso raro.

**R2.**
- Con le stesse reti locali non si cambia endpoint (`TunnelManager.kt:531`).
- Con reti diverse si sceglie di nuovo. La prova si fa fuori dal mutex e, prima di applicare, si ricontrolla che le reti
  non siano cambiate ancora (`:533`).
- La chiave usa rete, IPv4, prefisso e router (`:489-490`; `LocalNetworks.current()` tiene solo IPv4): gli indirizzi
  IPv6 che cambiano e i callback ripetuti non la toccano. È proprio il caso dei «cambi a ripetizione» dal campo.
- Dopo il primo handshake la rete di sicurezza non scatta più: `shouldToggle` vuole `!handshakeSeen`, e il riferimento
  resta l'ultimo cambio.
- Dal Wi-Fi al 5G: se si usa l'endpoint pubblico non cambia niente; se si usa quello di casa, un cambio verso il
  pubblico (giù, 1,5 s, su).

**R3.**
- `apply` (`TunnelManager.kt:320-359`): con il tunnel su si spegne, si segna `stoppedAt`, si aspettano 1,5 s e si
  riaccende (`:326-331`). Se il profilo nuovo non sale, si rimette quello di prima (`:336-341`).
- Rimedio una volta per numero di cambio (`ExitWatch.kt:92-100`, `TunnelManager.kt:144-159`).
- Resa dopo tre rimedi in 60 s, con un testo chiaro (`ExitWatch.kt:78-83`). Il «Riprovo fra 30 secondi» del testo
  coincide con il primo tentativo di `scheduleRetry`.
- Il permesso perso dà sempre `Outside`, quindi mai un rimedio.
- Mutex senza rientri: un `onStateChange` dentro `setState` è ignorato grazie a `reconfiguring`. Il rimedio e i nuovi
  tentativi partono con `scope.launch`.
- Le attese (`Thread.sleep`) girano su IO, mai sul thread principale. Il polling usa `tryLock`.

**R4.**
- Le richieste sono esplicite (`setClassName` verso `IPNReceiver`) e dentro `runCatching` (`TailscaleBridge.kt:47`).
- Senza Tailscale non si manda niente (`installed()`, grazie alla voce `<queries>`).
- Un broadcast verso un ricevitore non esportato o un pacchetto assente non lancia: Android lo scarta e scrive solo nel
  log.
- Ordine giusto: «Collega» → `beforeUserConnect` → `permissionIntent` (`MainActivity.kt:80`, `VpnTileService.kt:78`).
- L'attesa usa `delay`, quindi non blocca nessun thread (`AppViewModel.kt:312-313`, `VpnTileService.kt:86`).
- «Scollega» (`TunnelManager.kt:277`) riaccende Tailscale solo se in pausa.
- I nostri cambi (`disconnect(byUser = false)`) non mandano niente.
- Un collegamento non riuscito o il permesso rifiutato riaccendono Tailscale.
- Acceso di base, e la voce si vede solo con Tailscale installato.

### Importante

**I-1.0.2-a. Su Android 8, 9 e 10 la nostra VPN conta come «un'altra VPN».** Di conseguenza la chiusura tardiva non si
rimedia più, e il testo dà la colpa a un'altra app.

**Perché.**
- Sotto Android 11 non si legge il proprietario di una rete, quindi `LocalNetworks.kt:106` considera «altra» qualsiasi
  rete VPN.
- `TunnelManager.kt:142` calcola il permesso prima del verdetto: `permission = !networks.otherVpnActive() && prepare()`.
- Quando il servizio vecchio di GoBackend chiude in ritardo il tunnel nuovo, `onStateChange(DOWN)` arriva subito dopo
  `wgTurnOff`. In quel momento la nostra rete VPN è ancora nell'elenco di `ConnectivityManager`: la rimozione è
  asincrona e passa da netd e da system_server.

**Che cosa succede su API 26–29.**
- Il verdetto è `Outside`: `vpnWanted = false`, VPN spenta, nessun nuovo tentativo.
- Il testo mostrato è `PERMISSION_LOST` («spenta da Android o da un'altra app VPN…»).
- `onStopped(true)` non riaccende Tailscale.

In 1.0.1 c'era solo `prepare()`, e lì il rimedio funzionava: è una regressione di R3/N7 su versioni supportate. Con
l'attesa di 1,5 s le chiusure tardive sono più rare, ma restano sui telefoni lenti, cioè proprio su quelli vecchi.

**Come sistemare.** Usare la scorciatoia solo da Android 11:
`val foreign = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && networks.otherVpnActive()`.
Sotto Android 11 si torna a `VpnService.prepare` come in 1.0.1. Lì, con un'altra VPN accesa, `prepare` le prende il
posto, ma succedeva già e Tailscale su Android 8–10 è raro. Su Android 11 e successivi il controllo è giusto:
`ownerUid` è il nostro per la nostra VPN e nascosto (-1) per quella di un'altra app.

### Scelte dell'implementatore

- **(a) Tailscale «in pausa» solo se un'altra VPN era accesa a «Collega»: giusta.** Però l'altra VPN può non essere
  Tailscale (M-1.0.2-b).
- **(b) La rete di sicurezza va verso casa solo con la stessa /24: giusta.** Dall'endpoint di casa si torna sempre al
  pubblico. Resta l'altalena senza limite quando il server non risponde (M-1.0.2-c).
- **(c) Un cambio non riuscito rimette il profilo di prima: giusta.** Il ripristino però non chiama `markSwitch()`
  (M-1.0.2-d).

### Preoccupazioni dell'implementatore

- **`VpnService.prepare` toglie il posto all'altra VPN.** In `onStateChange` la scorciatoia lo evita da Android 11 (sotto
  vedi I-1.0.2-a). Restano due punti che lo chiamano da soli:
  - `connectLocked` (`:224`), anche nei tentativi automatici (`scheduleRetry`, avvio del telefono, «VPN sempre attiva»);
  - GoBackend, a ogni accensione.

  Vedi M-1.0.2-e.
- **1,5 s di VPN giù a ogni cambio.** È voluto da R3, e succede solo ai cambi veri: reti diverse, uscita, rete di
  sicurezza. Non succede più ai callback con le stesse reti. Con l'uscita accesa, in quegli 1,5 s il traffico esce dalla
  rete del momento, a meno che Android abbia «Blocca connessioni senza VPN». Una riga nel README non guasterebbe.

### Regressioni

- **«Scollega»:** lo stato si azzera prima della chiusura vera e `stoppedAt` resta (`:270`), quindi niente testo
  «spenta da fuori». In più ora riaccende Tailscale se l'aveva messo in pausa.
- **Correzioni della 1.0.1:** `waitBeforeConnect` e `armsAfterConnect` ci sono ancora (`:239-245`).
- **N5:** `tunnelNetworks()` resta vuoto durante il cambio (`:193`). Conta di più adesso che il giù dura 1,5 s.
- **N6:** `reapply` fa ripartire la prova dell'uscita senza togliere la causa «utente» (`:383`). Se il cambio non
  riesce, `setExit` rimette l'interruttore su quello applicato (`:295`).
- **N7:** con il permesso perso non c'è mai un rimedio. Sotto Android 11 vedi I-1.0.2-a.
- **Coroutine e batteria:**
  - nessun lavoro nuovo resta appeso, e `networkJob` si cancella;
  - la prova dura al massimo 3 s e si rifà solo quando cambiano le reti;
  - un client OkHttp per prova, con il pool svuotato.

### Minori (non bloccano)

- **M-1.0.2-a. Server scritto come IP.** OkHttp 4.12 non chiama il `Dns` per un indirizzo IP: nel bytecode di
  `RouteSelector`, `canParseAsIpAddress` viene prima di `lookup`.
  - Con `https://<IP pubblico>` la prova va all'IP pubblico passando dal Wi-Fi.
  - Se quel server ha un certificato pubblico valido per l'IP, risponde «ok» anche nell'altra casa, e torna il problema
    dal campo.
  - Serve un certificato pubblico per un IP, quindi è raro.
  - Sistemazione: in `check`, `return false` se `url.host` è un IP, con una prova JVM su `https://127.0.0.1:porta`.
- **M-1.0.2-b. «Scollega» può accendere Tailscale che l'utente non usava.** Succede con Tailscale installato e spento e
  un'altra app VPN accesa: «Collega» segna Tailscale come spento da noi. Da Android 11 non si sa di chi è una VPN, quindi
  è accettabile; si può dire nel testo della voce.
- **M-1.0.2-c. Altalena senza limite.** Con la stessa /24 e il server che non risponde, la rete di sicurezza cambia
  endpoint ogni circa 21,5 s, ora con 1,5 s di giù a ogni giro. C'era già in 1.0.1, ma senza il giù. Basterebbe un
  intervallo che raddoppia dopo due giri senza handshake.
- **M-1.0.2-d. Il ripristino non arma la finestra dei 5 s.** Una chiusura tardiva subito dopo il ripristino del profilo
  di prima (`:336-341`) sarebbe presa per «da fuori». Rischio basso: l'attesa di 1,5 s c'è già stata.
- **M-1.0.2-e. Un tentativo automatico può spegnere Tailscale.** Dopo una resa (`lost`), se l'utente accende Tailscale,
  il tentativo dei 30 s–5 min chiama `prepare`, si riprende il posto e spegne Tailscale. C'era già prima. Da Android 11
  basta saltare il tentativo automatico se `otherVpnActive()`.
- **M-1.0.2-f. Dopo una resa Tailscale resta spento.** `lost` non chiama `onStopped`. Se anche i tentativi falliscono,
  restano spente entrambe le VPN finché l'utente non preme «Scollega».

Dati personali: 383 oggetti, 5 riferimenti, nessuno stash. Le stesse parole di sempre più l'IP del NAS danno **0
risultati**. Le prove usano solo nomi e indirizzi generici (`vpn.example.com`, `altro.example.com`, `127.0.0.1`,
`192.168.1.10`).

---

## Ricontrollo 1.0.2

Commit `928b266` «Correzioni dal controllo 1.0.2». Ho guardato solo questo diff, senza Gradle.

**Esito: pronta da pubblicare.** Nessun critico e nessun importante. I-1.0.2-a è sistemato.

### I-1.0.2-a: SISTEMATO

- `ExitWatch.kt:106`: `foreignVpn(sdk, visibile) = sdk >= 30 && visibile`.
- `TunnelManager.kt:220`: `foreignVpnNow()` usa quella funzione.
- `TunnelManager.kt:147`: `permission = !foreignVpnNow() && prepare()`. Sotto Android 11 decide solo `prepare()`, come
  in 1.0.1, quindi il rimedio alla chiusura tardiva torna anche su Android 8–10.

Da Android 11 la nostra rete non può sembrare «di un'altra app». ConnectivityService nasconde `ownerUid` (-1) solo
quando chi chiede non è il proprietario della rete. Per le reti VPN il proprietario lo vede sempre.

### Le altre correzioni

- **m1 (i collegamenti automatici non spengono Tailscale):** fatto. Il `TailscaleBridge` lo chiamano solo «Collega»
  dell'app e il riquadro. `beforeConnect(byUser = false)` non manda niente.
- **m2 (niente prova di casa con il server scritto come IP):** fatto. `HomeProbe.kt:43` (`healthUrl` → null) e `:62`
  (`check` → false). `:48` riconosce IPv4 e IPv6 (`HttpUrl` toglie le parentesi quadre). Ci sono anche le prove.
- **m3 (Tailscale riacceso quando l'app si arrende o la VPN resta giù da sola):** fatto in `lost()`
  (`TunnelManager.kt:419`). Ha un effetto collaterale, vedi m-r1.
- **m4 (altalena più lenta):** fatto. Dopo tre cambi senza handshake se ne fa uno ogni 2 minuti (`EndpointPolicy.kt`
  `toggleDelay`).
  - Il conteggio cresce solo dentro il mutex, al cambio (`TunnelManager.kt:502`).
  - Torna a zero con un handshake (`:496`), a ogni «Collega» (`:249`) e quando cambiano le reti (`:563`).
  - Non resta mai bloccato: l'handshake lo azzera subito.
- **M-1.0.2-d (il ripristino arma la finestra dei 5 s):** fatto, con `markSwitch()` nel ripristino (`:356`). `reapply`
  vede il tunnel su e non chiama `lost`. Senza effetti collaterali.
- **M-1.0.2-e (niente tentativi automatici con un'altra VPN accesa, da Android 11):** fatto.
  - L'avvio del telefono usa `connectAutomatic` (`:217`). I nuovi tentativi controllano `!foreignVpnNow()` (`:435`).
  - «VPN sempre attiva» usa ancora `connect()`: giusto, perché lì ci ha scelti Android.

### La domanda: saltare i tentativi può bloccare i nostri ricollegamenti?

No, per tre motivi:
1. Da Android 11 la nostra rete VPN, anche se ancora elencata, ha il nostro `ownerUid`, quindi non conta come «altra».
2. Il primo tentativo arriva 30 s dopo `lost()`, quando la nostra rete è sparita da tempo.
3. La chiusura tardiva non passa dai tentativi automatici ma da `onStateChange`, dove sotto Android 11 decide solo
   `prepare()`.

Sotto Android 11 `foreignVpn` è sempre falso, quindi i tentativi non si saltano mai.

Altalene: nessun ciclo nuovo. Con Tailscale c'è al massimo un passaggio di mano, vedi m-r1.

### Minori nuovi (non bloccano)

**m-r1. Con lo scambio attivo, dopo `lost()` la VPN passa a Tailscale e i tentativi non la riprendono.** Succede quando
Tailscale era stato spento da noi.
- `lost()` lo riaccende subito (`:419`), prima di `scheduleRetry`.
- Da Android 11, al tentativo dei 30 s Tailscale è acceso: il tentativo si salta, e con lui finiscono anche gli altri
  (`connectIf` restituisce null, quindi `return@launch`). La nostra VPN resta su «problema» con `vpnWanted = true`.
- Il testo della resa promette «Riprovo fra 30 secondi», che in questo caso non è vero.
- Su Android 8–10 il tentativo dei 30 s chiama `prepare` e toglie il posto al Tailscale appena riacceso: un solo
  passaggio, non un ciclo. In più `tailscalePaused` è già falso, quindi «Scollega» poi non lo riaccende.
- Succede solo dopo una resa, un cambio non riuscito o il tunnel trovato giù dalla rete di sicurezza, cioè di rado.
  Tailscale acceso vale comunque più di nessuna VPN.

Se si vuole sistemare, due strade:
- riaccendere Tailscale solo quando i tentativi finiscono senza successo (o subito, se `!store.vpnWanted`);
- oppure lasciare tutto com'è e, con Tailscale riacceso, scrivere «Ho riacceso Tailscale; premi «Collega» per tornare a
  marshmelloVPN» invece di «Riprovo fra 30 secondi».

**m-r2. `otherVpnActive()` conta anche le VPN di altri profili.** `cm.allNetworks` elenca tutte le reti, comprese
quelle che non valgono per la nostra app, per esempio la VPN aziendale del profilo di lavoro. Da Android 11 una VPN così
basta per saltare l'avvio e i tentativi automatici, e per dire «permesso perso» a una chiusura tardiva. Quel posto è di
un altro utente Android e non toglie il nostro. È un caso raro e c'era già in `onStateChange`. Sistemazione possibile:
guardare solo la rete predefinita dell'app (`cm.activeNetwork`), che è una VPN solo se vale per noi.

Dati personali: 415 oggetti, 5 riferimenti, nessuno stash. Le stesse parole più l'IP del NAS danno **0 risultati**.

---

## 1.1.0: VPN via HTTPS (note dell'implementatore, da controllare)

Commit `42cf44b`, `32f4c3f`, `b5fe1f5`, `16c60e0` (dopo la 1.0.2). Documento:
`Desk_remoto/docs/superpowers/specs/2026-12-09-vpn-via-https-design.md`, «Protocollo relay versione 1» lato client,
«Lato client: regole comuni» e «Rilasci». Serve rdpm-sync 1.3.0; con un server vecchio l'app fa come la 1.0.2.

Prove sulla JVM: 193, tutte passate (`testDebugUnitTest`), più `assembleDebug`. Nuove: `RelayUrlTest` (8),
`LinkPolicyTest` (18), `WebSocketRelayBridgeTest` (10, MockWebServer con l'upgrade WebSocket e un `DatagramSocket` locale
al posto di WireGuard), `RelaySwitchTest` (9), 4 in `WireGuardTest`, 1 in `RdpmConfigFileTest`. Tolte le 2 di
`EndpointPolicy.shouldToggle`, sostituito da `LinkPolicy`. Emulatore non avviato: niente prova sul telefono.

### Requisiti

| | Dove |
|---|---|
| Chiave `Relay` in `[Peer]`, come `LanEndpoint` (non va in wg-quick) | `WireGuardConfig.kt:44`, `:130`; `RdpmConfigFile.kt:218`; `Accounts.kt:186` |
| Regola 2 con l'https dell'account, solo per il profilo dato dal server; `.conf` senza account: regola 3 | `RelayUrl.kt:57-65` |
| Ponte `DatagramSocket` 127.0.0.1 ↔ WebSocket, sottoprotocollo `marshmellovpn-relay.1`, un datagramma = un messaggio binario (1–2048 byte), testo ignorato | `WebSocketRelayBridge.kt:56-205` |
| Risposte verso l'ultimo indirizzo da cui ha scritto WireGuard; datagrammi scartati col WebSocket giù | `WebSocketRelayBridge.kt:118-140`, `:165-171` |
| Riapertura dopo 1/2/5/15 s | `LinkPolicy.kt:136`, `WebSocketRelayBridge.kt:105-115` |
| Certificato non controllato solo in questo client, con il perché; SNI e Host col nome; proxy di sistema | `WebSocketRelayBridge.kt:220-262` |
| Dietro un'interfaccia, logica provata con un finto ponte | `RelayBridge.kt`, `RelaySwitch.kt` |
| Ordine dei tentativi; senza relay quello della 1.0.2 | `LinkPolicy.kt:62-75`; `TunnelManager.kt:640` |
| 20 s in UDP, 30 s col relay (2 min dopo tre cambi a vuoto, come la 1.0.2) | `LinkPolicy.kt:91-109`; `TunnelManager.kt:576-637` |
| Modo «conosciuto», di nuovo dall'inizio dopo 5 minuti senza handshake | `LinkPolicy.kt:115`; `TunnelManager.kt:618` |
| Rete cambiata: 6 s (dalla correzione 4 del quarto giro con ogni modo), poi di nuovo dal primo modo | `LinkPolicy.kt:119-126`; `TunnelManager.kt:709-748` |
| Server senza relay (404/400/426): non si riprova (dalla correzione 4: per un'ora o fino al cambio di rete), riga nel registro, subito il modo dopo | `LinkPolicy.kt:87`, `:133`; `WebSocketRelayBridge.kt:184-197`; `RelaySwitch.kt:117-127`; `TunnelManager.kt:382` |
| Profilo 0.0.0.0/0 col relay: `AllowedIPs` = complemento dell'IPv4 del server del relay | `LinkPolicy.kt:146` (`AllowedIps.without`); `WireGuardConfig.kt:212` |
| IPv4 del server del relay dal DNS delle reti vere, mai dal tunnel | `LocalNetworks.kt:106`; `RelayUrl.kt:73`; `TunnelManager.kt:653-666` |
| «Collegamento: automatico / sempre via HTTPS» | `Store.kt:118`; `TunnelManager.kt:363`; `VpnCard.kt:101-122`; `AppViewModel.kt` |
| «via HTTPS» dove si vede lo stato | `PlanciaText.kt:82-98`; `VpnCard.kt`; `VpnTileService.kt:54` |
| Regole della 1.0.2 (un rimedio per cambio, resa dopo tre in 60 s, profilo di prima se il cambio non riesce, scambio con Tailscale) | invariate: `apply` passa ancora da giù → 1,5 s → su; col relay `RelaySwitch.rollback` rimette anche il ponte di prima (`TunnelManager.kt:417-475`) |

### Scelte dell'implementatore

- **(a) Fuori casa l'endpoint di casa entra nell'ordine solo con la stessa barra 24** (regola della 1.0.2), non solo
  «se il profilo ce l'ha» come dice il documento: da un'altra rete non può funzionare e allunga il giro di 20 s.
- **(b) Ogni cambio vero delle reti locali rimette su il primo modo, anche se è lo stesso UDP in uso.** Solo un handshake
  nuovo dice se la rete nuova lascia passare WireGuard: dal 5G al Wi-Fi di un'azienda che lo blocca, senza rimettere su
  il profilo il blocco si scoprirebbe solo dopo i 5 minuti di silenzio; così l'handshake non arriva entro 20 s e si passa
  al relay. Costa 1,5 s di VPN spenta a ogni cambio vero, come nella 1.0.2. Relay → relay solo se cambia la strada
  (proxy o IPv4). La correzione 7 del secondo giro andava nel senso opposto ed è stata annullata.
- **(c) La strada del relay (proxy di sistema e IPv4) si cerca a ogni «Collega» (in attesa solo con «sempre via
  HTTPS») e prima di ogni passaggio al relay, al massimo 3 s e fuori dal lucchetto.** Se non si trova si usa l'ultimo
  IPv4 trovato o il nome; con 0.0.0.0/0 e niente da togliere dalle rotte il relay si salta (correzione 3).
- **(d) Il client del relay si collega proprio all'IPv4 tolto dalle rotte** (un `Dns` di OkHttp con i nomi già
  risolti, e per gli altri il DNS delle reti vere); SNI e Host restano il nome. Il proxy scelto prima si dà al client
  esplicitamente, così le rotte e il client usano la stessa strada.
- **(e) «Registro» su Android vuol dire logcat** (etichetta «marshmelloVPN»): l'app non ha un registro suo. Il server
  senza relay con «sempre via HTTPS» si dice anche nell'app, perché lì il relay era una scelta dell'utente.
- **(f) Il ponte accetta un server che non conferma il sottoprotocollo** (rifiuta solo uno diverso), come i proxy che
  tolgono l'intestazione.

### Preoccupazioni dell'implementatore

- **Proxy di sistema con 0.0.0.0/0** e **un'altra app che scrive sulla porta del ponte:** sistemati dalle correzioni 3 e
  5.
- **Proxy con la VPN accesa:** `ProxySelector.getDefault()` di Android segue la rete predefinita dell'app, che con la
  VPN su è la VPN stessa (senza proxy suo vale quello globale, se c'è). Il proxy del solo Wi-Fi può quindi non vedersi:
  allora si va diretti, come senza proxy. Da provare su un Wi-Fi con proxy.
- **Ping:** solo quello di OkHttp ogni 20 s; il server può avere un suo limite di inattività.
- **`HomeProbeTest` «https con il certificato del nome pubblico - si»** è fallita una volta su più giri (1,2 s, poi
  passata in 2,2 s): la prova della 1.0.2 ha 1,5 s per collegarsi, TLS compreso, e la macchina era carica. Non toccata.
- **Con la VPN in background il polling è ogni 15 s:** i 20 e 30 s diventano fino a 30 e 45 s (come la 1.0.2).

### Correzioni dalla revisione del client Windows (stessa logica)

Prove: 207, tutte passate. Nuova `RelayPathTest` (3); nuove o cambiate in `LinkPolicyTest`, `RelayUrlTest`,
`WireGuardTest`, `RdpmConfigFileTest`, `RelaySwitchTest` e `WebSocketRelayBridgeTest`.

| | Cosa | Dove |
|---|---|---|
| 1 | L'attesa del ponte riparte da 1 s solo dopo una connessione utile (un messaggio binario dal server o 30 s aperta); altrimenti 1/2/5/15 s. Aperture e cadute nel registro solo all'inizio di una serie; una riaperta si dice al primo messaggio | `LinkPolicy.kt:157`; `WebSocketRelayBridge.kt:206-305`; `RelayBridge.kt` (Listener) |
| 2 | Una chiave `Relay` non valida non rende invalido il profilo (né il file): si ignora, una riga nel registro una volta, e vale la regola dopo | `WireGuardConfig.kt:44`; `RelayUrl.kt:60`; `TunnelManager.kt:302` |
| 3 | Proxy di sistema per l'indirizzo: col proxy si risolve solo il proxy, ed è il suo IPv4 a uscire dalle rotte; senza, il server. Al massimo 3 s, poi il nome. Con 0.0.0.0/0 e niente da togliere il relay si salta per quel tentativo, con una riga nel registro | `RelayPath.kt`; `LinkPolicy.kt:164`; `RelayHttp.client` (`WebSocketRelayBridge.kt:326`); `TunnelManager.kt:449-470`, `:698`; `LocalNetworks.kt:112` |
| 4 | 404/400/426 può essere un proxy aziendale: si dimentica al cambio di rete e dopo un'ora; il testo dice che il server non ha risposto (HTTP codice) e che, se non è aggiornato, va aggiornato | `LinkPolicy.kt:147`, `:214`; `RelaySwitch.kt:36-47`, `onUnsupported`; `TunnelManager.kt:772` |
| 5 | Il mittente cambia (e il datagramma parte) solo con l'aspetto di WireGuard: almeno 32 byte, tipo 1-4, tre byte a zero | `RelayBridge.kt:51`; `WebSocketRelayBridge.kt:193` |
| 6 | Socket chiuso se l'avvio del ponte si ferma a metà; ponte chiuso se `open` non riesce in `prepare`; `connect` e la riapertura programmata non lanciano mai (errore raccontato, si riprova con l'attesa); il ciclo UDP racconta un errore inatteso e riparte dopo l'attesa; l'ascoltatore si chiama sempre fuori dal lucchetto del ponte | `WebSocketRelayBridge.kt:66-160`, `:164-190`; `RelaySwitch.kt:57-79` |
| 7 | **Annullata.** Chiedeva di non rimettere su il profilo nello stesso modo UDP, ma così dal 5G al Wi-Fi di un'azienda che blocca WireGuard il blocco si scopriva solo dopo 5 minuti. Torna la regola (b): a un cambio di rete vero si ricomincia sempre dal primo modo; relay → relay solo se cambia la strada | `LinkPolicy.kt:136`; `TunnelManager.kt:794` |

### Correzioni dalla revisione indipendente del client Android (2530d49..351860d)

Commit `d6c8715` (ponte) e `7751229` (regole e gestore del tunnel). Prove: 218, tutte passate (`testDebugUnitTest`),
più `assembleDebug`. Nuove: 5 in `WebSocketRelayBridgeTest`, 2 in `RelaySwitchTest`, 3 in `LinkPolicyTest` (più due
cambiate), 1 in `RelayPathTest`. Emulatore non avviato.

| | Cosa | Dove |
|---|---|---|
| 1 | Primo handshake: il WebSocket parte dopo `up(config)`, quindi la prima initiation arrivava col WebSocket non aperto. L'ultima initiation (tipo 1) si tiene e parte all'apertura se ha meno di 5 s; i dati si scartano come prima | `WebSocketRelayBridge.kt:229-242`, `:270-283`, `:366` |
| 2 | Relay → relay dopo un cambio di rete: `RelayBridge.reconnect()` chiude il WebSocket e ne apre subito uno nuovo con l'attesa azzerata (gli avvisi del vecchio e una riapertura già programmata si ignorano per generazione); `RelaySwitch.networkChanged()` lo chiama sul ponte in uso | `RelayBridge.kt:23`; `WebSocketRelayBridge.kt:104-117`; `RelaySwitch.kt:51-55`; `TunnelManager.kt:840` |
| 3 | «Server senza relay» con la rete cambiata a VPN spenta: si ricordano le reti del 404/400/426 e all'accensione, se sono altre, si dimentica (`LinkPolicy.forgetRefusal`) | `LinkPolicy.kt:153`; `TunnelManager.kt:331`, `:437`, `:839` |
| 4 | Dopo un cambio delle reti locali sempre 6 s (`NetworkChangeDelay`), anche in UDP | `LinkPolicy.kt:126` |
| 5 | «Sempre via HTTPS» in UDP col relay di nuovo disponibile (dopo l'ora di esclusione, o dopo un guasto del ponte): si torna al relay anche con un handshake (`LinkPolicy.backToRelay`), al più ogni 2 minuti dall'ultimo tentativo verso il relay, così un relay saltato non riempie il registro | `LinkPolicy.kt:160`; `TunnelManager.kt:715-735` |
| 6 | Relay saltato e il tentativo dopo è il profilo già su (stessa uscita, tunnel su): niente spegni-e-riaccendi, solo la riga nel registro; riparte il tempo del tentativo, e `reapply` non segna un cambio né riprova l'uscita | `TunnelManager.kt:497-513`, `:594` |
| 7 | Senza un IPv4 da togliere il relay si salta anche se le reti del profilo coprono tutto IPv4 (per esempio 0.0.0.0/1 + 128.0.0.0/1, `AllowedIps.coversAll`) o contengono l'IPv4 noto del relay; con l'IPv4 `AllowedIps.without` lo toglie da qualsiasi rete. Testo del registro: «Le reti del tunnel prenderebbero anche il collegamento via HTTPS…» | `LinkPolicy.kt:179`, `:214`, `:252`; `TunnelManager.kt:501` |
| 8 | DNS dopo i 3 s: il DNS di Android non si interrompe, quindi invece di annullare si tiene una sola ricerca in corso per nome (`RelayPath.hostToResolve`); il tentativo dopo aspetta quella. Se non trova, l'ultimo IPv4 trovato o il nome | `RelayPath.kt:38`; `TunnelManager.kt:760-772` |
| 9 | `close()` interrompe il thread `relay-udp` che dorme dopo un errore (fino a 15 s) | `WebSocketRelayBridge.kt:145` |
| 10 | Guasto grave nel ciclo UDP: il ponte si chiude (anche il WebSocket) e lo segnala (`Listener.onBroken`); `RelaySwitch` lo toglie, scrive «Collegamento via HTTPS guasto: …» e il gestore passa subito al modo dopo senza relay (con «sempre via HTTPS» ci torna dopo 2 minuti, punto 5) | `WebSocketRelayBridge.kt:218-225`; `RelaySwitch.kt:145-154`; `TunnelManager.kt:453-466` |
