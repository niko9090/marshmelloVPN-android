# marshmelloVPN per Android

La VPN di marshmelloVPN sul telefono: raggiungi i tuoi PC di casa e dell'ufficio da qualsiasi posto, vedi quali sono
accesi, apri il desktop remoto, mandi file e testi, accendi un PC spento. È la sorella del client Windows
([marshmelloVPN](https://github.com/niko9090/marshmelloVPN)) e usa lo stesso server (rdpm-sync).

## Installazione

1. Sul telefono apri la pagina delle [release](https://github.com/niko9090/marshmelloVPN-android/releases) e scarica
   l'ultimo `marshmelloVPN-x.y.z.apk`.
2. Aprilo: Android chiede di consentire l'installazione da questa fonte (browser o app File). Consenti e installa.
3. Serve Android 8.0 o più recente.

Dopo, marshmelloVPN si aggiorna da sola: all'avvio e ogni 6 ore (con l'app aperta) guarda se c'è una versione nuova,
la scarica mostrando «Scarico marshmelloVPN 1.0.1… 45%», controlla che il file sia proprio quello pubblicato
(`SHA256SUMS.txt`) e chiede ad Android di installarla. Se nel frattempo hai chiuso l'app, arriva la notifica
«Aggiornamento pronto: tocca per installare» e nella striscia resta il pulsante «Installa». Alla riapertura dice
«Fatto! marshmelloVPN è aggiornata alla 1.0.1», con «Cosa c'è di nuovo».

## Primo avvio

Hai tre strade:

- **Accedi** con indirizzo del server, nome utente e password del tuo account.
- **Registrati** con il codice di registrazione che ti ha dato chi gestisce il server.
- **Importa file di configurazione**: scegli il file `.rdpmconfig` (o aprilo direttamente dalla posta o dall'app File).
  Prima di cambiare qualcosa marshmelloVPN mostra server, account, endpoint, reti, DNS e cosa sostituisce, e aspetta
  che tu confermi: un file non si applica mai da solo. Se contiene l'account, dopo la conferma il telefono è pronto; se
  contiene solo server e codice, il modulo si riempie da solo. Va bene anche un normale profilo WireGuard `.conf` (solo
  VPN, senza plancia e senza file).

Per accedere o registrarsi serve l'indirizzo del server con `https://`; con `http://` l'app risponde «Usa l'indirizzo
https del server: quello http funziona solo con la VPN accesa.». `http://` (senza cifratura) si usa solo dentro la VPN
accesa, verso un IP della rete della VPN o di casa che passa dal tunnel: è l'indirizzo interno del server, quello del
file di configurazione o, se manca, quello di base `http://10.66.0.1:8787` (il primo della rete della VPN), che serve di
ripiego quando quello pubblico non risponde (succede da casa con i router senza «hairpin NAT»). Fuori dal tunnel una
richiesta `http://` non parte mai, neanche sul Wi-Fi di casa (l'app non può sapere se è davvero casa), e l'app dice
«Server raggiungibile solo con la VPN accesa».

Il nome del telefono nella rete viene dal modello (per esempio «Pixel 8») e si può cambiare. Se nel tuo account c'è
già un dispositivo con lo stesso nome (per esempio un altro telefono uguale in famiglia), marshmelloVPN non lo
sostituisce: propone «Pixel 8 2» e puoi cambiarlo. Le chiavi WireGuard
nascono sul telefono: al server va solo la chiave pubblica. Password, token e chiave privata restano sul telefono,
cifrati con il Keystore di Android (AES-256-GCM), e non finiscono nei backup.

## Cosa fa

**VPN**
- Il grande pulsante «Collega»/«Scollega» con il marshmallow che cambia faccia: verde e felice quando è collegata,
  giallo con la bocca a «o» mentre si collega, rosso e triste se c'è un problema, grigio e addormentato da spenta.
  Salta quando lo stato cambia.
- Indirizzo VPN, ultimo contatto col server, dati ricevuti e inviati, da quanto è accesa.
- Sceglie da sola l'endpoint: quello di casa solo quando è sicura di essere a casa, altrimenti quello su Internet. La
  stessa rete 192.168.1.x non basta (ce l'hanno tante case): dal Wi-Fi chiede al server, al suo indirizzo di casa, se
  risponde con il suo certificato. Se non risponde (per esempio al lavoro, in una rete con gli stessi numeri di casa)
  l'endpoint di casa non si prova per niente, così il collegamento via HTTPS non aspetta; resta come ultimo tentativo
  solo quando la domanda non si può fare (server scritto come IP). Risceglie solo quando cambi rete (un altro Wi-Fi,
  dal Wi-Fi al 5G) e prova l'altro endpoint se il server non risponde entro 20 secondi.
- **Collegamento via HTTPS**: dove un firewall riconosce WireGuard e lo blocca (succede in alcune aziende), se in 20
  secondi il server non risponde marshmelloVPN manda gli stessi pacchetti WireGuard dentro una connessione HTTPS verso
  il server di sincronizzazione (`wss://<server>:8443/v1/vpn/relay`), da sola. Lo stato dice «Collegata via HTTPS».
  Quando cambi rete riprova prima WireGuard normale, che è più veloce. In «Collegamento» puoi scegliere «Sempre via
  HTTPS» per le reti che bloccano WireGuard dopo qualche minuto. Usa il proxy di sistema, se c'è. Serve rdpm-sync 1.3.0
  o più recente: se il server (o un proxy in mezzo) risponde 404, 400 o 426, l'app lo scrive nel registro, usa WireGuard
  come prima e riprova via HTTPS quando cambi rete o dopo 2 minuti (dopo un'ora con «Sempre via HTTPS» se intanto
  WireGuard normale risponde). Un profilo
  `.conf` può indicare l'indirizzo con la riga `Relay = wss://…` nella sezione `[Peer]`; se non è valida si ignora.
- **Indirizzo del server**: il nome dell'endpoint lo cerca l'app, col DNS delle reti vere (mai quello del tunnel); se
  non risponde entro 2 secondi o filtra il nome (0.0.0.0, 127.x), anche col DNS-over-HTTPS (Cloudflare e Google); se non
  risponde nessuno entro 5 secondi, con l'ultimo IP pubblico buono salvato. Senza indirizzo la VPN resta accesa («Non trovo il server, riprovo») e riprova ogni 30 secondi e a ogni
  cambio di rete. Nel registro c'è la fonte: «rete», «DNS-over-HTTPS» o «IP salvato».
- **Condividi registro** (menu ⋮ della plancia): se la VPN non si collega, manda il registro a chi ti aiuta, con la
  posta o una chat, senza cavo né adb. Dentro ci sono lo stato di adesso, le righe dell'app sul collegamento (quale
  modo prova, quando cambia e perché) e quelle di WireGuard; mai chiavi private o token. Delle chiavi pubbliche (del
  telefono e del server) ci sono i primi 6 caratteri, per confrontarle con i peer del server.
- I cambi di endpoint e di uscita non la lasciano mai spenta: se Android la chiude subito dopo un cambio, la rimette
  su da sola (dopo tre volte in un minuto si ferma, lo dice e riprova più tardi).
- **Uscita da casa**: tutto il traffico passa dal server, come se navigassi da casa. Quando la accendi, marshmelloVPN
  prova subito che Internet risponda passando dal server; se non risponde la spegne e lo dice. Dopo un collegamento o
  un cambio di rete invece non si spegne mai da sola (il traffico non esce dal Wi-Fi del momento senza che tu lo sappia):
  se Internet non risponde, per esempio per il portale di accesso del Wi-Fi di un bar, dice «Internet non
  raggiungibile, riprovo…», manda una notifica e riprova finché non torna.
- **Non si arrende mai.** Se la VPN cade o non si accende (rete assente, server che non risponde, Android che chiude il
  servizio), la riaccende da sola finché non premi «Scollega»: dopo 30 secondi, 1, 2 e 5 minuti, poi ogni 5 minuti per
  sempre, e in più subito a ogni cambio di rete, allo sblocco dello schermo e all'avvio dell'app. Una sveglia di Android
  la fa riprovare anche col telefono in tasca. La plancia («La VPN è giù, riprovo») e la notifica dicono quando:
  «Riprovo fra 5 minuti (alle 14:36)». Si ferma solo se il permesso VPN passa a un'altra app o manca il profilo.
- Funziona con «VPN sempre attiva» di Android, si riaccende dopo il riavvio del telefono se era accesa e ha il riquadro
  nelle impostazioni rapide. Nella plancia due riquadri, una volta sola, chiedono di non fermare l'app per risparmiare
  batteria e spiegano come attivare «VPN sempre attiva»; «Non ora» li chiude per sempre.
- **Scambio automatico con Tailscale** (si vede solo con Tailscale installato, acceso di base): Android tiene accesa
  una VPN sola, quindi «Collega» chiede a Tailscale di spegnersi e «Scollega» gli chiede di riaccendersi. Se nelle
  impostazioni VPN di Android Tailscale ha «VPN sempre attiva», lo scambio non può funzionare: va tolta. Se la VPN cade,
  prima si riprova la nostra: Tailscale si riaccende solo dopo 10 minuti di tentativi andati male.

**Plancia dei PC**
- Tutti i PC della rete, aggiornati ogni 30 secondi con l'app aperta, con la ricerca e «N di M PC in linea». Il
  telefono è in cima («In linea · sei qui»).
- L'elenco si vede solo con la VPN accesa: l'app lo chiede al server attraverso il tunnel, al suo indirizzo interno
  (di base `http://10.66.0.1:8787`), e mai da Internet. Con la VPN spenta la plancia dice «L'elenco dei PC si vede solo
  con la VPN accesa.» e sopra c'è «Collega». L'indirizzo del server nella sua rete invece si aggiorna anche a VPN spenta.
- Tocca un PC: **Desktop remoto** (con l'app «Windows App» di Microsoft), **Invia file…**, **Invia testo…** (già pieno
  con quello che hai copiato), **Accendi**, **Copia indirizzo**, **Rinomina…** e **Togli dalla rete…** (PC del tuo
  account), **Avvisami quando si accende o si spegne**.

**File e testi**
- Da qualsiasi app: «Condividi» → marshmelloVPN → scegli il PC. I file arrivano sul PC da soli (con RdpManager
  recente), i testi con «Copia negli appunti».
- In arrivo: i file si salvano da soli direttamente in Download, **senza nessuna domanda**, appena sono pronti sul
  server; alla fine c'è solo la notifica «Ricevuto «nome» da PC», che toccata apre il file (o «Download», se nessuna
  app lo apre). Se il salvataggio non riesce si riprova da soli (tre volte a un minuto, poi ogni 10 minuti); il file
  resta in plancia con «Riprova» e «Rifiuta», che si possono usare ma non servono. I testi arrivano da soli, con la
  notifica «Testo da …» e la finestra con «Copia negli appunti».
- I file viaggiano a pezzi da 8 MB, 4 alla volta (da 1 a 8 nel menu «Pezzi insieme per i file»), senza limite di
  grandezza: conta solo lo spazio libero sul server. L'elenco «Trasferimenti» nella plancia mostra barra, velocità e
  tempo che manca, con **Pausa**, **Riprendi** e **Annulla** (per un file in arrivo **Rifiuta**: via il file a metà, e
  il server lo butta); a schermo spento lo stesso fa la notifica. Dopo un
  riavvio riprendono da dove erano. Serve rdpm-sync 1.4.0: con un server più vecchio un file va in un'unica richiesta.
- File e testi in arrivo si controllano ogni 5 secondi con l'app davanti e ogni 30 con la VPN accesa, anche ad app
  chiusa. Con la VPN spenta e l'app chiusa Android sveglia marshmelloVPN ogni 15 minuti circa (con la rete), e i file
  nuovi arrivano lo stesso.

**Accensione dei PC (Wake-on-LAN)**
- marshmelloVPN chiede ai PC accesi con la VPN i loro indirizzi fisici e le reti; per accendere un PC spento manda i
  pacchetti magici da sé se il telefono è nella stessa rete, altrimenti li fa mandare da un PC acceso della sua rete.

**Account**
- «Cambia account…», «Rinomina il telefono…», «Esci e togli il telefono dalla rete». Se il token scade, un nuovo
  accesso automatico; se la password è cambiata (anche dalla pagina web del server) si ferma e la chiede.
- Se un PC rinomina il telefono, marshmelloVPN prende il nome nuovo da sola; se un PC lo toglie dalla rete, lo dice e
  propone «Registra di nuovo».
- Finché vuoi la VPN accesa, anche quando non riesce a collegarsi, il telefono riconferma il suo profilo al server (1
  minuto dopo l'accensione, poi ogni 15 minuti), passando dal Wi-Fi, dai dati mobili o dal cavo e mai dalla VPN: se
  dalla plancia del server gli hanno cambiato indirizzo o nome li prende da solo (con un indirizzo nuovo la VPN si
  rimette su), e se il server l'aveva tolto dalla rete, anche perché non si collegava da tempo, si registra di nuovo da
  solo, di solito con lo stesso indirizzo (serve rdpm-sync 1.4.0). I profili `.conf` senza account non si riconfermano.

## Compilare

Servono JDK 17 (o più recente) e l'Android SDK (piattaforma 35). `scripts/release.ps1` cerca da solo un JDK che
funzioni: `JAVA_HOME` se contiene `bin\java.exe`, poi i JDK 17 scaricati da Gradle in `%USERPROFILE%\.gradle\jdks`,
poi `C:\Program Files\Eclipse Adoptium\jdk-21*`.

```powershell
.\gradlew.bat test            # prove JVM della logica (core)
.\gradlew.bat assembleDebug   # app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat assembleRelease # APK di rilascio (firmato se c'è la chiave, vedi sotto)
```

La firma usa una chiave fuori dal repository: `%USERPROFILE%\.marshmellovpn-android.jks` (alias `marshmellovpn`) con
la password in `%USERPROFILE%\.marshmellovpn-android.pass`. Senza, `assembleRelease` produce un APK non firmato.

Il rilascio si fa con `.\scripts\release.ps1 -Version x.y.z`: versione, prove, APK `marshmelloVPN-x.y.z.apk`,
`SHA256SUMS.txt`, commit, tag `vx.y.z`, push e release su GitHub con le note prese da `CHANGELOG.md`.

## Struttura

- `core` — logica pura provata sulla JVM: segreto di accesso, chiavi e profilo WireGuard, file `.rdpmconfig`, client
  HTTP del server, scelta dell'endpoint e prova della rete di casa, collegamento via HTTPS (ordine dei tentativi, ponte
  UDP ↔ WebSocket), scambio con Tailscale, protocollo fra PC e
  Wake-on-LAN, testi della plancia, aggiornamenti, file a pezzi (invio e ricezione con pausa e ripresa).
- `data` — salvataggi e segreti cifrati, account.
- `vpn` — tunnel (GoBackend di WireGuard), reti del telefono, scambio con Tailscale, accensione dei PC, riavvio,
  riquadro rapido.
- `work` — giro ogni 30 secondi, file e testi (con il servizio in primo piano dei trasferimenti), notifiche,
  aggiornamenti.
- `ui` — schermate Compose.
