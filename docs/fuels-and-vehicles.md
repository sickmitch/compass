# Carburanti e veicoli in Compass

Compass offre Metano (CNG), GPL, benzina e gasolio. I prezzi MIMIT sono espressi in €/kg per
`cng` e €/l per `lpg`, con osservazione, provenienza e servizio separati.
Un impianto che vende entrambi i prodotti mantiene un solo ID MIMIT.
Geofabrik aggiunge i metadati OSM nello stesso passaggio per `fuel:cng=yes`
e `fuel:lpg=yes`.

Il backend importa anche `Benzina` e `Gasolio` ordinari, in €/l, senza i prodotti
premium né l'HVO. L'app li offre dalla versione 0.40.0 e richiede il backend
0.8.0 o successivo ([ADR 0040](adr/0040-gasoline-and-diesel.md)).

Dalla versione 0.43.0 i carburanti si scelgono a coppie, sia in **Impostazioni →
Carburante** sia in ogni veicolo: **benzina o gasolio** e **GPL o metano**. Se il
veicolo non ha un serbatoio di gas scegli **Nessuno**. Con un gas, Compass lo usa per
primo e tratta l'altro carburante come riserva. Con un backend precedente a 0.8.0
**Nessuno** è disabilitato e l'app ne spiega il motivo.

Nelle nuove installazioni, scegli la coppia prima di entrare nella mappa. Negli
aggiornamenti, Compass conserva il carburante già scelto e, accanto al gas, imposta la
benzina. Se il tuo veicolo usa gasolio, cambialo nelle impostazioni.
Un veicolo a benzina o gasolio ha una sola autonomia e una sola riserva. Un
veicolo CNG o GPL ha autonomia piena e riserva anche per l'altro carburante. I
profili già salvati conservano la loro coppia.
In **I miei veicoli** puoi salvare più veicoli e sceglierne uno. Il veicolo
selezionato determina carburante e autonomie piene per i nuovi viaggi.
**Deseleziona** sul veicolo selezionato ripristina la preferenza manuale. L'autonomia residua va
stimata separatamente e le modifiche a un viaggio non riscrivono il profilo.
Durante un viaggio con soste carburante il cambio richiede conferma,
un'autonomia residua stimata e il ricalcolo verificato delle soste. Destinazione
e tappe personali vengono riutilizzate.

Il pulsante carburante della mappa mostra i 5 distributori più vicini
entro 50 km dal GPS (l'API ne accetta fino a 10). Nel viaggio, usa
**Aggiungi tappe → Sosta CNG/GPL** oppure il piano automatico del backend.

Un veicolo CNG o GPL può aggiungere anche una sosta per l'altro carburante della sua
coppia, **Sosta benzina** oppure **Sosta gasolio**. Compass non conosce quell'autonomia, perciò non verifica se la
stazione è raggiungibile. Ogni sosta conserva il proprio carburante e solo
quella del carburante primario ripristina l'autonomia nel piano. Il piano
automatico mantiene le altre soste come tappe obbligatorie, ma non conta il loro
tempo di rifornimento negli orari di arrivo. Gas e benzina nello stesso impianto
sono due soste consecutive.

### Piano con il carburante di riserva

Dalla versione 0.41.0, con il backend 0.9.0 o successivo, il piano automatico di un
veicolo CNG o GPL cerca prima un viaggio con il solo gas. Se non lo trova, o se il
gas è già in riserva, chiede quanti chilometri restano nell'altro serbatoio. È una
stima per quel viaggio: Compass non la salva nel profilo e accetta anche zero.
Se il profilo non indica l'autonomia piena della riserva, il piano può usare solo
il residuo e non propone soste per quel carburante.

La proposta usa prima il gas e poi la riserva, conserva entrambe le riserve su ogni
tratta e indica il carburante di ogni sosta. Puoi:

- **Accetta il piano**: Compass calcola il percorso reale e ricontrolla i due serbatoi.
- **Modifica**: torni ai parametri.
- **Annulla**: il viaggio resta com'era.

Dopo l'accettazione ogni ricalcolo, anche offline o dopo la riapertura dell'app,
conserva il carburante delle soste e ricontrolla i due serbatoi. Se il nuovo
percorso intaccherebbe una riserva, Compass cerca altre soste e mantiene quelle
aggiunte da te. Se non ne trova, segnala l'errore e tiene il percorso precedente.
Modificare le tappe durante la guida chiude invece il controllo dei due serbatoi:
riapri il piano carburante per riattivarlo.

Con un backend precedente resta la sola verifica del percorso diretto a benzina,
mentre una riserva a gasolio non è pianificabile e l'app lo segnala.

Cambiando carburante primario, Compass toglie le soste del vecchio carburante e
conserva le altre se il nuovo veicolo può usarle. Se cambi solo tra benzina e gasolio,
toglie le soste e le proposte che usavano il carburante precedente. Un viaggio già in
corso resta com'è.

### Benzina e gasolio offline

Dalla versione 0.42.0 l'app scarica, insieme a ogni area sottoscritta, un piccolo file
con gli impianti di benzina e gasolio. Lo pubblica il backend 0.10.0 o successivo. Se
l'area è già aggiornata, l'app scarica solo questo file. **Impostazioni → Routing
offline** mostra per ogni area la data dei dati, la dimensione e se c'è un
aggiornamento. Uno ZIP importato a mano non li contiene: scarica l'area dal catalogo.

Senza server funzionano così i distributori vicini, **Sosta benzina** e **Sosta
gasolio**. Le stazioni proposte sono distribuite lungo il percorso. Se l'area non ha
i dati, l'app chiede di aggiornarla.

Per la ricerca offline installa le aree aggiornate. Le offerte locali mostrano
l'osservazione MIMIT e possono essere superate. Gli orari offline non sono
valutati all'arrivo. Il piano automatico con riserve, gli orari valutati e la
ricerca di POI e numeri civici richiedono il backend per tutti i carburanti. Vie e
località si cercano anche offline nelle aree con l'indice delle vie.

## Percorsi con consumi stimati più bassi

Il criterio **Consumi** sceglie percorsi più corti e con meno autostrada, senza allungare
troppo la durata. Usa due pesi fissi di Valhalla (`use_distance` 0.8 e `use_highways` 0.45),
uguali sul server e sul telefono e validi per tutte le auto e tutti i carburanti.

- Non usa i consumi, l'autonomia o il carburante del veicolo impostato e non li modifica.
- Non confronta più percorsi e non considera salite o traffico in tempo reale.
- Vale anche per la ricerca dei distributori e per i piani di rifornimento, che continuano
  a limitare le deviazioni e a ordinare le stazioni in base al tempo.
- Non ha effetto a piedi e in bicicletta.

Su 233 percorsi di prova la stima dà in media il 12% di carburante in meno e il 16% di tempo
in più rispetto a **Durata**; un percorso su dieci dura almeno il 40% in più. È il risultato di
un modello, non una misura su strada, e l'app non mostra un risparmio in litri. Modello, misure
e motivi della scelta sono nell'[ADR 0045](adr/0045-route-objectives.md).

## Pubblicazione backend

Dopo aver integrato la feature in `main`, usa il workflow
[Backend release](backend-release.md). Il commit `feat` determina l'incremento
MINOR da 0.3.0 a 0.4.0. Rivedi il PR generato e uniscilo prima di pubblicare.

```bash
gh workflow run backend-release.yml --repo sickmitch/compass --ref main -f operation=prepare
gh run list --repo sickmitch/compass --workflow backend-release.yml --limit 5
# Dopo aver verificato e unito il PR di release.
gh workflow run backend-release.yml --repo sickmitch/compass --ref main \
  -f operation=publish -f version=0.4.0
```

Approva l'ambiente protetto solo per la revisione verificata. Android 0.30.0
(versionCode 128) ha il suo processo di firma e release. Il contratto API resta
`v1`. I client Android precedenti usano CNG omettendo il parametro.

## Deploy e migrazione

Nel checkout di produzione `~/docker/compass`, applica la procedura di
[backup e verifica dei digest](backend-release.md#deploy-an-approved-release).
Prima del cambio coordina la finestra, verifica il ripristino del backup e
attiva la [manutenzione del watchdog](watchdog.md#maintenance-and-shutdown).
Con i servizi DB e Valhalla già operativi:

```bash
cd ~/docker/compass
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance on
docker compose --profile routing stop scheduled-updates
git fetch origin tag backend/v0.4.0
git switch --detach backend/v0.4.0
docker compose --profile routing --profile jobs config --quiet
docker compose --profile routing pull --policy always api scheduled-updates
docker compose --profile jobs run --rm --no-deps -T migrate alembic upgrade head
docker compose --profile jobs run --rm --no-deps -T migrate alembic current
docker compose --profile routing up -d --no-deps --no-build --pull never --wait api scheduled-updates watchdog
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py cng
docker compose exec -T watchdog python3 /opt/compass/watchdog.py maintenance off
```

Attendi `0007 (head)` e verifica che il refresh abbia completato sia MIMIT sia
normalizzazione. Il comando usa lo stesso lock del job pianificato. Il task
`cng` mantiene il nome operativo e aggiorna entrambi i carburanti.
Il ruolo di migrazione richiede la proprietà delle tabelle esistenti. La
migrazione aggiunge colonne e vincoli alle tabelle esistenti, perciò conserva
i grant in essere e non richiede un reset.

```bash
docker compose exec -T db sh -ec \
  'exec psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
SELECT fuel_mask, count(*) FROM stations WHERE is_active GROUP BY fuel_mask ORDER BY fuel_mask;
SELECT fuel_type, unit, count(*) FROM station_prices GROUP BY fuel_type, unit ORDER BY fuel_type;
SQL
```

Le maschere 1, 2 e 3 significano rispettivamente solo CNG, solo GPL ed entrambi.
Verifica la ricerca e una sosta da un dispositivo con il nuovo client, e
ripeti la ricerca CNG da un client precedente. Per gli asset, distribuisci
prima il client compatibile e conserva gli ZIP già verificati previsti dal
piano di ripristino. Dopo aver verificato il refresh ETL:

```bash
docker compose --profile offline-build build offline-assets
docker compose exec -T scheduled-updates python3 /opt/compass/scheduled-update.py offline-assets
docker compose exec -T scheduled-updates cat /state/offline-packages.last-success
```

L'ultimo comando di generazione pubblica gli ZIP come asset della prerelease
`offline-packages` e il catalogo sul branch `offline-assets`, e richiede il file
token di pubblicazione. Se lo slot settimanale ha
già un set locale, il job lo riutilizza. Per ottenere un nuovo set senza
toccare quello esistente, attendi il prossimo slot settimanale oppure, in una
finestra libera da altri job, esegui il servizio offline con la data corrente:

```bash
docker compose --profile jobs run --rm --no-deps -T etl osm-cache
docker compose --profile offline-build run --rm --no-deps -T offline-assets
```

Controlla la data del catalogo, poi prova in modalità aereo con GPS e aree
aggiornate. Una stazione mista deve mostrare prezzi e unità distinti passando
da CNG a GPL. Il grafo precedente continua a calcolare tragitti ordinari, e
Compass segnala quando l'area non contiene l'inventario necessario. Un Android
precedente conserva i suoi grafi già installati e rifiuta i nuovi ZIP estesi.

## Migrazione 0008: benzina e gasolio

La migrazione amplia i vincoli su carburante e unità senza riscrivere i dati. Va
applicata prima di avviare la nuova immagine ETL. Usa la stessa procedura qui
sopra con la release che la contiene e attendi `0008 (head)`. Il primo refresh
`cng` rilegge l'estratto OSM già scaricato e dura alcuni minuti in più.

Ripeti poi le due query di controllo. Nelle maschere il bit 4 è la benzina e il
bit 8 il gasolio: 5 significa CNG e benzina, 12 benzina e gasolio, 15 tutti e
quattro. Attendi circa 21.600 impianti attivi, di cui circa 5.100 con CNG o GPL.
La ricerca CNG e GPL deve dare gli stessi impianti di prima.

Ogni nuovo dataset giornaliero aggiunge circa 50 MB di dati grezzi. Controlla lo
spazio del volume database prima della migrazione e nelle settimane successive.

La retrocessione a `0007` elimina i prezzi di benzina e gasolio e disattiva gli
impianti che vendono solo quelli. Dopo la retrocessione esegui un refresh `cng`
con l'immagine precedente prima di riaprire il servizio.

## Pubblicare benzina e gasolio offline

Con il backend 0.10.0 non serve alcuna migrazione. Dopo il deploy, il refresh `cng`
scrive `liquid-fuel-stations.json` accanto a `fuel-stations.json`. La generazione
settimanale crea poi un file `<area>_GGMMAAAA_liquid-fuels.json.gz` per area, lo
carica nella prerelease `offline-packages` e lo indica in `liquid_fuels` nel
catalogo. Se l'inventario manca, pubblica le aree senza benzina e gasolio.

Il set già pubblicato per la settimana non viene modificato. I file compaiono con lo
slot successivo oppure con una generazione manuale alla data corrente, che però fa
riscaricare tutte le aree ai client sottoscritti. Per controllare:

```bash
curl -fsS --max-time 30 https://raw.githubusercontent.com/sickmitch/compass/refs/heads/offline-assets/offline_packages/latest.json \
  | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin).get("liquid_fuels"), indent=2))'
```

Attendi quattro file. Le app precedenti ignorano il campo e continuano a usare gli ZIP.

## Ripristino

Per un guasto di disponibilità del catalogo conserva il set locale verificato
e i pacchetti già installati. Per un rollback backend, ferma lo scheduler in
manutenzione, conserva i digest di entrambe le immagini della release target e
segui il [ripristino PostGIS validato](deployment.md). Coordina il ripristino
del checkpoint precedente a `0007` con l'operatore del database e riconcilia
eventuali scritture successive. Riattiva API e scheduler dalla revisione
corrispondente solo dopo avere verificato ruoli, schema e dati CNG. La
retrocessione di Alembic disattiva le righe solo GPL e conserva lo storico
prezzi, ma da sola non rende compatibili gli snapshot misti con l'ETL precedente.
Un client aggiornato può continuare a usare CNG con il backend precedente.
