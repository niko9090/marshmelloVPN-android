# marshmelloVPN per Android: progetto

Data: 06/12/2026. Richiesta: portare marshmelloVPN anche su Android, completa fin dalla prima versione. Le scelte qui
sotto sono di chi progetta.

## Perché

marshmelloVPN per Windows collega i PC di casa e dell'ufficio a una VPN WireGuard gestita dal server `rdpm-sync` (su un
server di casa), con la plancia dei PC, il desktop remoto, i file, i testi, l'accensione dei PC spenti e l'uscita da
casa. L'app Android porta la stessa cosa sul telefono, con lo stesso account: dal telefono si raggiungono i PC di casa da
fuori, si apre il desktop remoto, si mandano file e testi, si accende un PC spento e, sul Wi-Fi di un bar, si naviga come
da casa.

## Riferimento: il client Windows

Il comportamento da copiare è quello del client Windows (repository niko9090/marshmelloVPN). Il contratto del server è
`docs/contratto-marshmellovpn.md` di quel repository. Il codice da leggere come riferimento è in `src/MarshmelloVpn.Core`:
- `SyncCrypto.cs`: segreto di accesso. Vettori di prova: utente `mario`, password `correct horse battery staple` →
  `LYH1gkWICwAF8nBgnDp+hpjco7z+BEnEW50myOk2GcA=`.
- `SyncHttp.cs`, `SyncService.cs`, `VpnProvisioning.cs`: registrazione e accesso, registrazione del dispositivo, `VpnGrant`.
- `RdpmConfigFile.cs`: file `.rdpmconfig`. Esempi in `tests/fixtures/*.rdpmconfig`.
- `VpnDashboardClient.cs`, `PlanciaModel.cs`: elenco dei PC (`GET /v1/vpn/overview`), testi delle righe, riepilogo,
  «sei qui», `IsMine`, `CanRemove`, regole dei nomi, errori di rinomina.
- `VpnFileTransfer.cs`, `VpnTextMessage.cs`: file e testi. Intestazione `X-Device-Name`; testi = file
  `messaggio.mvpn.txt`, UTF-8 senza BOM, al massimo 64 KB.
- `VpnEndpointChoice.cs`: endpoint LAN quando un indirizzo del telefono è nella stessa /24 dell'IP di `lanEndpoint`.
- `VpnExit.cs`: uscita da casa (`0.0.0.0/0` aggiunto a AllowedIPs, prova che Internet risponda).
- `PeerProtocol.cs` (con `WakePlanner`): accensione dei PC via UDP 51830 sugli indirizzi VPN, messaggi «info» e
  «accendi».
- `Updates.cs`, `UpdateDownloader.cs`: controllo delle release su GitHub e verifica con `SHA256SUMS.txt`.

Le API del server sono anche nel codice di rdpm-sync (repository niko9090/RdpManager, cartella server/rdpm-sync:
`VpnEndpoints.cs` e `VpnFiles.cs`). Dall'app servono:
- `/v1/register`, `/v1/login`, `/v1/logout`;
- `/v1/vpn/devices`: POST, GET, DELETE `{nome}`, POST `{nome}/rename`;
- `/v1/vpn/overview`;
- `/v1/vpn/files`: POST `?to=&name=` con il corpo grezzo, GET, POST `{id}/accept` (scarica, con il nome in
  `X-File-Name`), POST `{id}/reject`.

## Cosa fa l'app (tutto nella prima versione, 1.0.0)

1. **Primo avvio.** Tre strade:
   - accesso con server, utente e password;
   - registrazione con il codice di registrazione;
   - «Importa file di configurazione» (`.rdpmconfig` scelto con il selettore di Android, anche aperto da un'altra app).

   Il nome del telefono nella VPN parte dal modello (`Build.MODEL` ripulito con le regole dei nomi), modificabile. La
   coppia di chiavi WireGuard nasce sul telefono e al server va solo la chiave pubblica (`POST /v1/vpn/devices`).
2. **VPN.**
   - Pulsante grande Collega/Scollega con il marshmallow, che cambia faccia come su Windows:
     - verde felice: collegata;
     - giallo con la bocca a «o»: si collega;
     - rosso triste: problema;
     - grigio addormentato: spenta.

     Il marshmallow saltella quando cambia stato.
   - Sotto: indirizzo, ultimo contatto col server, dati ricevuti e inviati, da quanto è accesa.
   - Endpoint di casa o pubblico scelto da solo, e riscelto quando cambia la rete (callback di `ConnectivityManager`).
   - «Uscita da casa»: interruttore. Se il profilo non ha DNS, con l'uscita accesa usa `1.1.1.1, 9.9.9.9`. Prova Internet
     (connessione TCP a 1.1.1.1:443 entro 5 s); se non risponde la spegne e lo dice.
   - VPN sempre attiva di Android (`GoBackend.setAlwaysOnCallback`), riaccensione all'avvio del telefono (se era accesa),
     riquadro nelle Impostazioni rapide per accenderla e spegnerla.
3. **Plancia dei PC.**
   - Tutti i PC della rete, aggiornati ogni 30 s con l'app aperta, con ricerca e riepilogo «N di M PC in linea». Il
     telefono stesso è primo, «In linea · sei qui», senza azioni.
   - Tocco su un PC: un foglio con le azioni.
     - **Desktop remoto**: intent `rdp://full%20address=s:<ip>:3389`. Se nessuna app lo apre, file `.rdp` tramite
       FileProvider; se ancora niente, Play Store `com.microsoft.rdc.androidx` con la spiegazione.
     - **Invia file…** (più file, con avanzamento).
     - **Invia testo…** (parte dagli appunti).
     - **Accendi** (PC spento di cui si conoscono gli indirizzi fisici).
     - **Copia indirizzo**.
     - **Rinomina…** (PC del proprio account).
     - **Togli dalla rete…** (PC del proprio account, spento, non il telefono).
     - **Avvisami quando si accende o si spegne**.
4. **Condividi da altre app** (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`): file → si sceglie il PC e si mandano; testo → si
   manda come testo.
5. **In arrivo.**
   - Controllo ogni 30 s mentre il processo è vivo (app aperta o VPN accesa).
   - File: notifica «File da X» con Accetta/Rifiuta. Accetta lo salva in Download/marshmelloVPN (MediaStore da Android 10;
     prima la cartella Download dell'app).
   - Testi: notifica «Testo da X» e una finestra con «Copia negli appunti». Si ritirano da soli, come su Windows.
6. **Accendi (Wake-on-LAN).**
   - Per ogni PC in linea l'app chiede «info» (UDP 51830, con la VPN accesa) e ricorda gli indirizzi fisici e le reti.
   - Per accendere un PC spento chiede «accendi» a un PC acceso della stessa rete (logica di `WakePlanner`). Se il telefono
     è nella stessa rete del PC (stessa sottorete e stesso router), manda il pacchetto magico da sé, in broadcast.
7. **Account.**
   - Password, token e chiave privata cifrati con il Keystore di Android (AES-256-GCM). Su `401 unauthorized` un nuovo
     accesso automatico, una volta. Su `invalid_credentials` ci si ferma e si chiede di nuovo l'accesso.
   - «Cambia account…»: chiavi nuove e registrazione nel nuovo account; la registrazione vecchia si toglie se si può.
   - «Esci e togli il telefono dalla rete».
   - Rinomina del telefono.
8. **Aggiornamenti dentro l'app**, come su Windows 2.2.2:
   - controllo della release più recente di `niko9090/marshmelloVPN-android` all'avvio e ogni 6 ore con l'app aperta;
   - una striscia con il marshmallow che saltella: «Scarico marshmelloVPN 1.0.1… 45%», poi la verifica con
     `SHA256SUMS.txt`, poi l'installazione con `PackageInstaller` (la conferma di Android non si può evitare);
   - alla riapertura: «Fatto! marshmelloVPN è aggiornata alla 1.0.1», con «Cosa c'è di nuovo».
9. **Versione** visibile in alto («marshmelloVPN 1.0.0») e nelle informazioni.

Tutti i testi in italiano, toni e frasi come su Windows (`PlanciaText.cs`).

## Come è fatta (scelte)

- Repository nuovo `niko9090/marshmelloVPN-android` (pubblico come `marshmelloVPN`). Nessun dato privato nel codice:
  niente domini, codici o account veri (si inseriscono nell'app o arrivano dal file di configurazione).
- Kotlin, Jetpack Compose con Material 3, una sola Activity. Pacchetto `io.github.niko9090.marshmellovpn`. minSdk 26,
  target e compile 35.
- Versioni:
  - AGP 8.7.3, Kotlin 2.0.21 (plugin compose e serialization), Gradle wrapper 8.11.1;
  - Compose BOM 2024.12.01, activity-compose 1.9.3, lifecycle 2.8.7, core-ktx 1.15.0;
  - kotlinx-serialization-json 1.7.3, coroutines 1.9.0, OkHttp 4.12.0;
  - WireGuard `com.wireguard.android:tunnel:1.0.20230706` (GoBackend);
  - prove: JUnit 4.13.2 e MockWebServer 4.12.0.
- Codice in pacchetti: `core` (logica pura, provata sulla JVM), `data` (salvataggi), `vpn` (tunnel e rete), `ui`,
  `work` (controlli periodici e notifiche).
- Firma: chiave fuori dal repository, `%USERPROFILE%\.marshmellovpn-android.jks` con la password in
  `%USERPROFILE%\.marshmellovpn-android.pass`. Senza i due file esce un APK non firmato.
- Pubblicazione: `scripts/release.ps1 -Version x.y.z`:
  - versione (`versionName`, `versionCode` = major*10000 + minor*100 + patch), prove, `assembleRelease`;
  - APK `marshmelloVPN-x.y.z.apk` e `SHA256SUMS.txt`;
  - commit, tag `vx.y.z`, push, `gh release create` con le note prese dal CHANGELOG.
- CI GitHub Actions: JDK 17, `./gradlew test assembleDebug`.

## Prove

Prove JVM per tutta la logica pura:
- segreto di accesso (vettori);
- `.rdpmconfig` (i due esempi di Windows e gli errori);
- profilo WireGuard: endpoint LAN o pubblico, uscita, DNS;
- scelta dell'endpoint;
- protocollo fra PC: codifica e decodifica compatibili con il JSON di .NET (`JsonSerializerDefaults.Web`: nomi camelCase),
  pacchetto magico, scelta del PC che accende;
- client HTTP con MockWebServer: accesso, nuovo accesso su 401, errori per codice, file, rinomina;
- modello della plancia: testi, ordine, «sei qui», riepilogo;
- testi, aggiornamenti (confronto delle versioni, `SHA256SUMS.txt`).

Prova vera sul telefono a carico dell'utente: sul PC non c'è un telefono collegato e la memoria è poca per un emulatore.

## Lasciato a chi costruisce

Impaginazione e colori (marshmallow rosa, come l'icona di Windows), divisione dei file, testi minori.
