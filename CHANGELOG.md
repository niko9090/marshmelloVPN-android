# Novità di marshmelloVPN per Android

## Non pubblicata

- **L'indirizzo interno del server anche senza file di configurazione.** Da casa l'indirizzo pubblico del server può non
  rispondere (router senza «hairpin NAT»): con la VPN accesa l'app ripiegava sull'indirizzo interno, ma solo se l'avevi
  avuto dal file di configurazione. Ora, se nel file non c'era o hai fatto l'accesso solo con utente e password, usa
  quello di base dentro il tunnel (`http://10.66.0.1:8787`, il primo indirizzo della rete della VPN del profilo) per
  l'accesso di nuovo, l'invio e la ricezione di file e i messaggi.
  - Vale solo con la VPN accesa: un indirizzo «http://» parte sempre e solo attraverso il tunnel. Al primo accesso, prima
    di avere la VPN, non c'è ripiego; e quello di base si usa solo per il server dell'account di adesso.
  - Un indirizzo interno preso dal file resta com'è: se è della rete di casa o pubblico, in chiaro non parte, come prima.

## 1.7.4

- **L'elenco dei PC si vede solo con la VPN accesa.** Prima la plancia lo chiedeva all'indirizzo pubblico del server,
  e con la VPN spenta mostrava lo stesso gli altri PC «in linea». Ora lo chiede solo attraverso il tunnel, all'indirizzo
  interno del server (di base `http://10.66.0.1:8787`, o quello interno del file di configurazione se è nella rete della
  VPN), con attese brevi. Con la VPN spenta, o se l'indirizzo interno non risponde, la plancia dice «L'elenco dei PC si
  vede solo con la VPN accesa.» e il pulsante «Collega» è lì sopra; mai un ripiego sull'indirizzo pubblico. Lo stesso
  per la scelta del PC quando condividi un file da un'altra app.
  - Con il server nuovo (rdpm-sync 1.6.0), se dall'indirizzo interno risponde come da Internet, nel registro c'è «il
    server non riconosce la VPN». Con il server di adesso funziona tutto come prima, a VPN accesa.
  - Gli avvisi «in linea / non più in linea» dei PC seguiti si aggiornano solo con l'elenco: a VPN spenta niente falsi
    «non più in linea».
  - Restano anche a VPN spenta l'indirizzo del server nella sua rete (che si aggiorna da solo) e il controllo del nome del
    telefono (rinominato o tolto da un PC), che ora si fa ogni 10 minuti sui dispositivi del tuo account.

## 1.7.3

- **Il Wi-Fi del lavoro non blocca più la VPN.** Su certe reti aziendali WireGuard in UDP si aggancia e dopo pochi
  secondi viene bloccato: l'app aspettava 5 minuti, ricominciava dall'UDP, si riagganciava e restava di nuovo muta, tutto
  il giorno, senza mai passare al collegamento via HTTPS. Ora alla prima volta che succede su un Wi-Fi (o un cavo) passa
  via HTTPS e su quella rete parte da lì per 12 ore. Sui dati mobili e a casa non cambia niente.
- **I PC «in linea» non ingannano più.** La plancia dava «In linea» ai PC collegati al server anche quando la VPN del
  telefono non era collegata (spenta, o accesa su un Wi-Fi che la blocca e il server non risponde): sembrava di poterli
  raggiungere e invece no. Ora, finché la tua VPN non è davvero collegata, quei PC hanno il pallino arancione e «In
  linea sul server · da qui non lo raggiungi», il telefono dice perché non è in linea («Non collegato: il server non
  risponde», «Mi collego…», «VPN spenta») e in cima c'è «… PC in linea sul server · tu non sei collegato». Anche
  «Desktop remoto» si accende solo con la VPN collegata davvero.

## 1.7.2

- **La VPN non si arrende più.** Prima, se cadeva e non tornava su in 4 tentativi (circa 9 minuti), restava spenta con
  «La VPN non si è accesa» finché non premevi «Collega». Ora la riaccende da sola finché non premi «Scollega»: dopo 30
  secondi, 1, 2 e 5 minuti, poi ogni 5 minuti per sempre. In più prova subito:
  - quando cambia la rete (per esempio esci dal Wi-Fi del lavoro e passi ai dati mobili);
  - quando sblocchi il telefono;
  - quando l'app riparte, anche da sola;
  - al controllo periodico dell'app (circa ogni 15 minuti).
  La plancia dice «La VPN è giù, riprovo» e il pulsante diventa «Scollega», che ferma i tentativi; anche il riquadro
  nelle impostazioni rapide resta acceso e toccato la spegne. La notifica dice quando arriva il prossimo tentativo,
  «Riprovo fra 5 minuti (alle 14:36)», e suona solo la prima volta.
- **Anche col telefono in tasca.** Con lo schermo spento il telefono dorme e il timer dell'app si ferma: ora c'è una
  sveglia di Android per ogni tentativo, che riapre l'app se il telefono l'aveva chiusa. Nel sonno profondo Android la
  può spostare di qualche minuto.
- **Android che chiude la VPN non la spegne più per sempre.** Se il servizio VPN si chiudeva da solo, col permesso
  ancora di marshmelloVPN e nessun'altra VPN accesa, l'app la considerava «spenta da fuori» e non la voleva più. Ora è
  una caduta come le altre e si riaccende. Si spegne davvero solo se il permesso VPN passa a un'altra app (o lo togli con
  «Disconnetti» nelle impostazioni di Android).
- **«Collega», il riquadro rapido e «VPN sempre attiva» non mollano al primo errore.** Se l'accensione non riesce per un
  motivo che passa (rete, server, Android che non apre il tunnel), la VPN resta voluta e partono i nuovi tentativi.
  Solo il permesso VPN mancante o il profilo mancante aspettano te.
- **Tailscale aspetta 10 minuti.** Con lo scambio automatico, alla caduta della VPN Tailscale si riaccendeva subito e
  prendeva il posto. Ora prima si riprova marshmelloVPN; Tailscale si riaccende solo dopo 10 minuti di tentativi andati
  male (il messaggio è quello di prima).
- **Due riquadri per i telefoni che chiudono le app** (Samsung in testa), una volta sola nella plancia:
  - «Non lasciare che il telefono spenga la VPN», con «Consenti»: apre la domanda di Android per non fermare l'app per
    risparmiare batteria. Non compare se il permesso c'è già.
  - Poi «VPN sempre attiva», con «Apri le impostazioni»: spiega di attivarla per marshmelloVPN e di lasciare spento
    «Blocca connessioni senza VPN» (altrimenti senza VPN il telefono resta senza Internet).
  «Non ora» li chiude per sempre.
- **Profili senza PersistentKeepalive.** Un file .conf senza quella riga ora gira con 25 secondi: senza, la VPN non
  capiva mai se il server rispondeva e restava su UDP anche dove WireGuard è bloccato, senza passare a «via HTTPS». Il
  file non cambia; nel registro una riga lo dice.
- **La chiave che per un momento non si legge non dice più «non registrato».** Se il sistema di sicurezza di Android
  (Keystore) non risponde, per esempio subito dopo l'accensione del telefono, l'app lo dice e riprova, invece di
  scrivere «Il telefono non è ancora registrato nella VPN».
- Un errore imprevisto in un controllo del tunnel finisce nel registro e il controllo continua, invece di fermarsi.

## 1.7.1

- **«Non trovo l'indirizzo del server della VPN» non spegne più la VPN.** Il nome del server lo cercava la libreria
  WireGuard, col DNS della rete del momento: dove quel DNS non dà il nome (certe reti aziendali lo filtrano, o danno
  solo i nomi interni) la VPN non si accendeva, e a un cambio di rete o di collegamento si spegneva. Ora il nome lo cerca
  l'app e alla libreria va solo l'IP, con la stessa regola di Windows:
  1. il DNS delle reti vere del telefono (Wi-Fi, cavo o dati mobili), mai quello del tunnel;
  2. se non risponde, il DNS-over-HTTPS di Cloudflare e Google, tutti e due insieme, al massimo 3 secondi;
  3. se non risponde nemmeno quello, l'ultimo IP buono salvato per quel nome, aggiornato a ogni risposta;
  4. se non c'è niente, la VPN resta accesa: «Non trovo il server, riprovo», un nuovo tentativo ogni 30 secondi e a ogni
     cambio di rete, e intanto il collegamento via HTTPS, se c'è.
  Nel registro una riga dice da dove viene l'indirizzo: «rete», «DNS-over-HTTPS» o «IP salvato». La stessa regola vale
  per il collegamento via HTTPS e per la riconferma del profilo.
  - Si salvano, e arrivano dal DNS-over-HTTPS, solo IPv4 pubblici. Un IP privato dal DNS della rete (un DNS interno)
    vale per quella volta ma non si salva: il portale di un albergo non cancella l'IP buono. 0.0.0.0 e 127.x valgono
    come «non trovato», anche per il collegamento via HTTPS, che non parte mai verso 0.0.0.0.
  - L'attesa è breve: la rete ha 2 secondi da sola, poi parte anche il DNS-over-HTTPS; al massimo 5 secondi in tutto.
    Lo stesso nome chiesto insieme (via HTTPS e WireGuard) si cerca una volta sola.
  - Il DNS-over-HTTPS non segue i redirect e non legge risposte oltre i 64 KB. Una risposta strana o un nome non valido
    fanno solo passare al passo dopo. L'IP salvato sta in un file privato dell'app, scritto in un colpo solo (prima un
    file temporaneo, poi la rinomina).

## 1.7.0

- **I file in arrivo si salvano da soli, senza nessuna domanda** (come su Windows e Linux), direttamente nella cartella
  Download (prima in Download/marshmelloVPN: quelli già ricevuti restano lì), senza permessi in più. Prima di Android 10
  restano nella cartella Download dell'app: quella pubblica vorrebbe un permesso chiesto con una finestra. Alla fine c'è solo la notifica «Ricevuto «nome» da PC», che toccata apre il file (prima apriva
  l'app «Download»). Via la voce «Chiedi prima di salvare i file in arrivo», con la sua domanda «Accetta»/«Rifiuta».
  - Un salvataggio che non riesce si riprova da solo: tre volte a un minuto, poi ogni 10 minuti, finché il file è sul
    server. Prima, dopo tre tentativi, il file aspettava «Riprova». Si ferma solo un file che arriva sempre rovinato.
  - Con la VPN spenta e l'app chiusa i file arrivano lo stesso: Android sveglia l'app ogni 15 minuti circa e il lavoro
    resta acceso finché il file è arrivato. Prima arrivavano solo alla riapertura dell'app.
  - In «Trasferimenti» il pulsante di un file in arrivo è «Rifiuta»: via il file a metà e il server lo butta, così non
    torna. Prima «Annulla» lo lasciava sul server, fermo, ad aspettare «Riprova». Rifiutare non è mai obbligatorio.
- **Al lavoro, con una rete che ha gli stessi numeri di quella di casa, il collegamento via HTTPS non aspetta più.**
  L'endpoint di casa restava l'ultimo tentativo solo per via dei numeri uguali, anche quando la prova di casa aveva
  appena detto che lì il server di casa non c'è: ogni giro perdeva 20 secondi, poi 2 minuti, su un indirizzo dove non
  risponde nessuno, prima di tornare al relay. Ora, con la prova fatta e fallita, l'endpoint di casa non si prova
  (il registro lo dice); resta l'ultimo tentativo solo quando la prova non si può fare.
- **Il collegamento via HTTPS parte davvero dopo 20 secondi**, anche con l'app chiusa: prima, con l'app dietro, le
  statistiche si guardavano ogni 15 secondi e il cambio partiva solo al giro dopo (33 secondi nell'emulatore); ora il
  controllo cade proprio allo scadere dei 20 secondi (30 col relay).
- **Un solo «400» dal relay non lascia più il telefono un'ora senza VPN.** Se il server (o un proxy in mezzo) rispondeva
  404, 400 o 426, il collegamento via HTTPS si escludeva per un'ora; senza endpoint di casa restava un solo modo, l'UDP
  pubblico, e l'app non cambiava più niente, nemmeno spegnendo e riaccendendo la VPN. Ora si riprova dopo 2 minuti,
  anche con «Sempre via HTTPS» quando l'UDP non ha un handshake (la VPN di fatto è giù, come al lavoro). Resta un'ora
  solo con «Sempre via HTTPS» e l'UDP che risponde, perché lì ogni prova spegne un tunnel che funziona. Come su Windows.
- **Condividi registro**, nel menu ⋮: manda a chi ti aiuta (posta, chat, «Copia») lo stato della VPN, le righe dell'app
  sul collegamento e quelle di WireGuard, senza cavo né adb. Il registro dice anche quale ordine di tentativi sceglie
  all'accensione, quando non c'è altro da provare e perché, i cambi non riusciti, la VPN giù e i nuovi tentativi, e con
  il codice HTTP anche il motivo di un collegamento via HTTPS rifiutato (un firewall con la sua pagina si riconosce).
  Mai chiavi private o token: si tolgono anche se ci finissero per errore. Delle chiavi pubbliche in uso, del telefono
  e del server, il registro scrive i primi 6 caratteri, all'accensione e quando la riconferma le cambia: così si
  confrontano con i peer del server.
- Un profilo `.conf` con una **PresharedKey** (chiave precondivisa) ora si rifiuta e si dice perché. Prima la chiave si
  toglieva in silenzio: col server che la chiede, il server riceveva gli inizi di handshake ma il telefono scartava ogni
  sua risposta, e la VPN non si collegava mai, nemmeno a casa. I profili di marshmelloVPN non l'hanno mai avuta.
- Se il server non accetta più la password salvata mentre più pezzi di un file viaggiano insieme, l'app tenta un solo
  accesso, non uno per pezzo: così il server non blocca il telefono per troppi accessi sbagliati (5 in 15 minuti), che
  poi fermerebbero anche l'accesso con la password giusta. Con la sessione solo scaduta l'accesso nuovo era già uno.

## 1.6.0

**File senza limite di grandezza, a pezzi, con pausa e ripresa**
- I file si inviano e si ricevono a pezzi da 8 MB, 4 alla volta, ognuno con la sua impronta: si va più veloci e un pezzo
  rovinato si rimanda da solo. Quanti pezzi insieme lo scegli nel menu, da 1 a 8 («Pezzi insieme per i file»).
- Dal telefono non c'è più nessun limite di grandezza: via la copia di 1 GB al massimo e l'avviso dei 100 MB. Resta solo
  lo spazio libero sul server: se il file non ci sta, il server lo dice («Sul server ci sono … liberi»).
- Nella plancia c'è l'elenco «Trasferimenti»: per ogni file il nome, a chi o da chi, la barra, la velocità e il tempo che
  manca, con **Pausa**, **Riprendi** e **Annulla**. Alla fine sparisce con il messaggio di sempre («inviato a …», «File
  ricevuto da …»).
- I file continuano a viaggiare a schermo spento: c'è la notifica con l'avanzamento e i pulsanti Pausa e Riprendi.
- Se la rete cade o il server non risponde, il pezzo si riprova da solo, con attese sempre più lunghe fino a un minuto,
  finché non metti in pausa o annulli.
- Dopo un riavvio dell'app o del telefono i trasferimenti riprendono da dove erano, tranne quelli che avevi messo in
  pausa. Se intanto il file da inviare è cambiato, l'invio si annulla e te lo dice. Se il server non aveva più l'invio
  (scaduto), si ricomincia da capo una volta e te lo dice.
- Alla fine di un invio il server controlla tutto il file: per un file molto grande ci vogliono minuti, e intanto
  nell'elenco c'è «Il server controlla il file…». Se la rete cade proprio allora, l'app richiede la fine da sola. Se nel
  frattempo il server ha finito e il destinatario ha già ritirato il file, l'app non lo rimanda: dice che probabilmente
  è già arrivato.
- Un file ricevuto si controlla con la sua impronta: se non torna lo si scarica di nuovo; se non torna neanche la seconda
  volta, «File arrivato rovinato» e il file resta sul server. I file arrivati sul server prima della 1.4.0 non hanno
  l'impronta: si salvano senza controllo.
- Annulla un invio: il server butta via i pezzi. Se il file era già pronto per il destinatario non si toglie più, e
  l'app te lo dice: ora può solo rifiutarlo chi lo riceve. Annulla una ricezione: il file resta sul server, in elenco con
  «Riprova» e «Rifiuta».
- Serve il server rdpm-sync 1.4.0. Con un server più vecchio il file va come prima, in un'unica richiesta, senza pausa
  né pezzi.
- Un invio riprende dopo un riavvio se il telefono può ancora leggere il file: con «Invia file…» sì; con «Condividi» da
  un'altra app dipende da quell'app.

## 1.5.0

**Il telefono segue da solo i cambi fatti dal server**
- Finché vuoi la VPN accesa, anche quando non riesce a collegarsi, il telefono chiede di nuovo il suo profilo al
  server: 1 minuto dopo l'accensione e poi ogni 15 minuti. La domanda esce sempre dal Wi-Fi, dai dati mobili o dal cavo,
  mai dalla VPN: così arriva anche con «Uscita da casa» accesa e con la VPN che non risponde. Se il telefono non ha
  nessuna rete, salta il giro.
- Se dalla plancia del server gli hanno dato un altro indirizzo, lo prende da solo e rimette su la VPN (un attimo di
  pausa). Se è cambiato solo il nome, lo salva senza toccare la VPN.
- Se il server l'aveva tolto dalla rete perché non si collegava da tempo, o qualcuno l'aveva eliminato dalla plancia,
  il telefono si registra di nuovo da solo, di solito con lo stesso indirizzo di prima. La scheda «Registra di nuovo»
  sparisce da sola appena è di nuovo nella rete; se la usi, anche lei chiede l'indirizzo di prima.
- Se il server non risponde o dice di no (per esempio perché la chiave del telefono è passata a un altro account), non
  cambia niente e riprova al giro dopo. Nel registro la stessa riga non si ripete a ogni giro.
- I profili `.conf` importati a mano, senza account, non si riconfermano.
- Per riavere lo stesso indirizzo dopo essere stato tolto serve il server rdpm-sync 1.4.0 o più recente; con un server
  più vecchio il resto funziona lo stesso, ma l'indirizzo può essere un altro.

## 1.4.0

**Aggiornamento da lontano: barra, versione confermata e pulsante sulla riga**
- Sulla riga di ogni dispositivo del tuo account c'è il pulsante ⟳: lo tocchi e si aggiorna, senza aprire la scheda.
- Sotto la riga compare la barra: controllo, scarico con la percentuale, verifica, installazione. Alla fine «Fatto: gira la
  2.7.0», scritto dal programma nuovo appena parte là, cioè la versione che gira davvero.
- Funziona con i PC dalla 2.7.0 e con i telefoni dalla 1.4.0.

## 1.3.0

**Aggiornare gli altri dispositivi dal telefono, e il telefono da un PC**
- Tocca un PC o un telefono del tuo account: «Aggiorna marshmelloVPN». Gli chiede di installare l'ultima versione
  pubblicata (i PC Windows dalla 2.6.0 lo fanno senza nessuna conferma). Dal menu in alto, «Aggiorna marshmelloVPN su
  tutti i dispositivi…» lo chiede a tutti in una volta.
- Vale anche al contrario: se un PC (o un altro telefono) chiede l'aggiornamento a questo telefono, marshmelloVPN
  scarica l'ultima versione, la verifica e la installa da sola quando Android lo permette; altrimenti c'è la notifica
  «Aggiornamento pronto» da toccare.
- Chi l'ha chiesto riceve un messaggio con l'esito: aggiornata, già aggiornata, serve un tocco sul telefono o il motivo.
- Solo fra dispositivi del tuo account, e solo l'ultima versione ufficiale su GitHub con l'impronta controllata.

## 1.2.0

**I testi ricevuti in una chat, i file senza «Accetta»**
- I testi che ti mandano i PC adesso stanno in una chat, «Messaggi ricevuti»: uno sotto l'altro, con chi l'ha mandato e
  l'ora, come su Windows. Con l'app aperta la chat compare da sola appena arriva un testo; se stai scrivendo non ti
  interrompe e te lo dice una riga in basso. La ritrovi quando vuoi dal menu in alto a destra.
- I messaggi restano: copiarne uno non lo fa più sparire. Ognuno ha «Copia» (tutto il testo) e «Togli»; tenendo premuto
  sul testo ne scegli solo una parte. In fondo ci sono «Copia l'ultimo» e «Svuota». Si tengono gli ultimi 50, per 30
  giorni, solo su questo telefono.
- Con l'app aperta i testi e i file in arrivo si controllano ogni 5 secondi invece di 30: compaiono quasi subito. Con
  l'app chiusa resta ogni 30 secondi, per non consumare batteria, e arriva la notifica (toccandola si apre la chat).
- I file in arrivo si salvano da soli in Download/marshmelloVPN, senza «Accetta»: una notifica dice che è arrivato e
  toccandola si apre «Download». Se un salvataggio non riesce il telefono riprova da solo; dopo tre tentativi il file
  resta in plancia con «Riprova» e «Rifiuta». Chi preferisce decidere ogni volta accende nel menu «Chiedi prima di
  salvare i file in arrivo».

## 1.1.2

**Android Auto insieme alla VPN**
- Android Auto adesso resta fuori dalla VPN: per lui la rete funziona come se la VPN fosse spenta, mentre per tutto il
  resto del telefono la VPN resta accesa. Con una VPN accesa Android non lascia a un'app usare un'altra rete, e Android
  Auto ha bisogno della sua (il Wi-Fi dell'auto, senza fili): per questo le due cose andavano in conflitto. Altre app
  VPN, per esempio Tailscale, lo tengono fuori allo stesso modo.
- Vale dalla prima accensione della VPN dopo l'aggiornamento (se era accesa, l'aggiornamento la riaccende da solo). Se
  Android Auto non è installato non cambia niente.

## 1.1.1

**Il server cambia macchina: il telefono lo segue da solo**
- L'indirizzo del server nella rete di casa si riceveva una volta sola, alla registrazione: se il server traslocava su
  un'altra macchina della stessa rete, in casa il telefono continuava a cercarlo al vecchio indirizzo. Adesso lo riceve
  dal server insieme all'elenco dei PC (ogni 30 secondi con l'app aperta, ogni 2 minuti con la VPN accesa in
  sottofondo): se è cambiato lo salva e, con la VPN accesa, rifà la prova di casa e si collega al nuovo indirizzo.
  Non serve registrare di nuovo il telefono.
- Serve il server rdpm-sync 1.3.1 o più recente; con un server più vecchio tutto resta come prima. I profili `.conf`
  importati a mano non cambiano.

## 1.1.0

**VPN via HTTPS**
- Dove un firewall riconosce WireGuard e lo blocca (succede in alcune aziende e in alcuni Wi-Fi pubblici), la VPN adesso
  si collega lo stesso: se in 20 secondi il server non risponde, marshmelloVPN manda gli stessi pacchetti WireGuard
  dentro una connessione HTTPS verso il server di sincronizzazione. Lo fa da sola e lo stato dice «Collegata via HTTPS»,
  anche nel riquadro delle impostazioni rapide. Il primo contatto col server parte appena la connessione HTTPS è aperta,
  senza altri 5 secondi di attesa.
- Via HTTPS è un po' più lenta: quando cambi rete marshmelloVPN riprova prima WireGuard normale e resta via HTTPS solo se
  serve ancora (dal 5G al Wi-Fi di un'azienda che blocca WireGuard passa via HTTPS in una ventina di secondi). Dopo un
  cambio di rete aspetta 6 secondi che la rete si assesti; se resta via HTTPS riapre subito la connessione, senza
  aspettare che quella vecchia risulti caduta. Se il server non risponde per 5 minuti, sceglie di nuovo il collegamento
  dall'inizio.
- Nuova voce «Collegamento» sotto il pulsante: «Automatico» (di base) oppure «Sempre via HTTPS», per le reti che
  bloccano WireGuard solo dopo qualche minuto. Se per un po' via HTTPS non si poteva usare, ci torna appena può.
- Usa il proxy di sistema, se c'è. Con «Uscita da casa» (o un profilo che manda tutto il traffico nel tunnel, anche
  con più reti come 0.0.0.0/1 e 128.0.0.0/1) la connessione HTTPS non passa dentro la VPN stessa; se l'indirizzo del
  server (o del proxy) non si trova, per quel tentativo si salta senza spegnere la VPN.
- Serve il server rdpm-sync 1.3.0 o più recente. Se il server (o un proxy in mezzo) risponde 404, 400 o 426, la VPN
  funziona come prima e il registro dice «Il server non ha risposto al collegamento via HTTPS (HTTP 404): se non è
  aggiornato, va aggiornato.» (con «Sempre via HTTPS» lo dice anche l'app); si riprova quando cambi rete (anche a VPN
  spenta) o dopo un'ora.
- Un profilo `.conf` importato a mano può indicare l'indirizzo con `Relay = wss://…` nella sezione `[Peer]`;
  altrimenti si usa il nome dell'endpoint con la porta 8443. Una riga `Relay` non valida si ignora e non blocca il
  profilo.

## 1.0.2

**VPN**
- Nel Wi-Fi di un'altra casa con la stessa rete del server (192.168.1.x è quella di molti router) la VPN si collegava e
  poi si fermava. Adesso l'app usa l'endpoint di casa solo quando è sicura di essere a casa: dal Wi-Fi chiede al server,
  al suo indirizzo di casa, se risponde con il suo certificato. Altrove usa quello su Internet.
- L'endpoint non cambia più a ogni piccolo cambio della rete: solo quando cambi davvero rete (un altro Wi-Fi, dal Wi-Fi
  al 5G). Passando dal Wi-Fi al 5G la VPN resta accesa da sola.
- I cambi di endpoint e di «Uscita da casa» non lasciano più la VPN spenta: se Android la chiude subito dopo un cambio,
  l'app la rimette su. Se succede tre volte in un minuto si ferma, lo dice e riprova più tardi.

**Scambio automatico con Tailscale**
- Nuova voce sotto «Uscita da casa», accesa di base, visibile solo con Tailscale installato: «Collega» chiede a
  Tailscale di spegnersi e «Scollega» gli chiede di riaccendersi, perché Android tiene accesa una VPN sola. Se Tailscale
  ha «VPN sempre attiva» nelle impostazioni VPN di Android lo scambio non può funzionare e l'app lo spiega.

## 1.0.1

**VPN**
- Se la VPN viene spenta da Android o da un'altra app VPN (per esempio Tailscale), marshmelloVPN adesso lo dice invece
  di spegnersi in silenzio: Android tiene accesa una VPN sola. Se usi un'altra VPN, il messaggio spiega di spegnerla e
  di togliere la sua «VPN sempre attiva»; poi basta premere «Collega». Resta scritto nella schermata e, con l'app
  chiusa, arriva come notifica.
- Quando manca il permesso VPN di Android, il messaggio ricorda che un'altra app VPN con «VPN sempre attiva» lo blocca.
- Importare un file o cambiare account con la VPN accesa, «Registra di nuovo» oppure «Scollega» seguito subito da
  «Collega» non spengono più la VPN appena riaccesa: l'app aspetta un attimo che quella di prima si chiuda del tutto.
- La notifica «Problema con la VPN» sparisce quando la VPN si ricollega.

**Account**
- Importare di nuovo lo stesso account con un altro nome del telefono non lascia più nell'account la registrazione
  vecchia, che restava come dispositivo fantasma senza mai collegarsi: l'app la toglie da sola. Se non ci riesce, lo dice.

## 1.0.0

**La prima versione per Android**
- La VPN di marshmelloVPN sul telefono, con lo stesso server e gli stessi account del client Windows.

**Primo avvio**
- Accedi con il tuo account, registrati con il codice oppure «Importa file di configurazione»: scegli il file
  `.rdpmconfig` o aprilo direttamente dalla posta o dall'app File. Va bene anche un profilo WireGuard `.conf`. Prima di
  applicarlo l'app mostra cosa cambia e aspetta la tua conferma.
- Il nome del telefono nella rete viene dal modello e si può cambiare. Se nell'account c'è già un dispositivo con lo
  stesso nome, l'app propone un nome libero invece di sostituirlo. Le chiavi nascono sul telefono: al server va solo
  la chiave pubblica; password e chiave privata restano cifrate sul telefono.
- Per accedere serve l'indirizzo `https://` del server. Un indirizzo `http://` (senza cifratura) si usa solo dentro la
  VPN accesa, come ripiego quando quello pubblico non risponde: fuori dal tunnel la richiesta non parte mai.

**VPN**
- Il grande pulsante «Collega» con il marshmallow: verde e felice da collegata, giallo mentre si collega, rosso e triste
  se c'è un problema, grigio e addormentato da spenta. Salta quando cambia stato.
- Indirizzo, ultimo contatto col server, dati ricevuti e inviati, da quanto è accesa.
- Endpoint di casa o su Internet scelto da solo, e riscelto quando cambia la rete.
- «Uscita da casa»: tutto il traffico passa dal server. Se appena accesa Internet non risponde passando dal server, si
  spegne e lo dice. Dopo un collegamento o un cambio di rete resta accesa: se Internet non risponde (portale del Wi-Fi?)
  lo notifica e riprova finché non torna.
- «VPN sempre attiva» di Android, riaccensione dopo il riavvio del telefono e riquadro nelle impostazioni rapide. Se la
  VPN cade da sola, lo dice e riprova.

**Plancia dei PC**
- Tutti i PC della rete, aggiornati ogni 30 secondi, con la ricerca e «N di M PC in linea». Il telefono è in cima:
  «In linea · sei qui».
- Tocca un PC: Desktop remoto, Invia file…, Invia testo…, Accendi, Copia indirizzo, Rinomina…, Togli dalla rete…,
  Avvisami quando si accende o si spegne.

**File e testi**
- «Condividi» da qualsiasi app verso un PC: file (anche più di uno) o testo.
- File in arrivo con «Accetta» e «Rifiuta», salvati in Download/marshmelloVPN. I testi arrivano da soli, con «Copia
  negli appunti».

**Accensione dei PC**
- Un PC spento si accende con i pacchetti magici: dal telefono se è nella stessa rete, altrimenti tramite un PC acceso
  della sua rete.

**Aggiornamenti**
- marshmelloVPN si aggiorna da sola: una striscia con il marshmallow che saltella mostra «Scarico marshmelloVPN…» con la
  percentuale, il file viene controllato con l'impronta pubblicata e poi installato (con l'app chiusa arriva la notifica
  «Aggiornamento pronto: tocca per installare»). Alla riapertura: «Fatto!», con
  «Cosa c'è di nuovo». La versione è in alto («marshmelloVPN 1.0.0») e in «Informazioni».
