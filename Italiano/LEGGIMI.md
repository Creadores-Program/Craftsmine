# CraftsMineNKM (Beta)

> *Precedentemente noto come **Barrel CraftsMine***

Plugin nativo di traduzione dei protocolli per **Nukkit-MOT** che estende la compatibilità del server dal **Protocollo 113 (MCPE 1.1.0)** fino al **Protocollo 41 (MCPE 0.14.0)** (`41–70` per `0.14.x` e `80–112` per `0.15.x–1.1.0`), consentendo ai client classici di Minecraft Pocket Edition di giocare insieme alle versioni moderne senza proxy esterni e con zero sovraccarico per i client nativi (`>= 1.1.0`).

---

## Storia e Architettura

Originariamente concepito come un proxy indipendente (**Barrel CraftsMine**), il progetto si è evoluto in un'**architettura 100% nativa come plugin per Nukkit-MOT**. L'esecuzione diretta sullo stack di rete e sul motore di mondo del server elimina la doppia serializzazione RakNet, riduce la latenza e garantisce sessioni stabili ideali per lobby, minigiochi (TNT Run, TNT Tag, Parkour) e server multiversione.

### Crediti e Riferimenti Tecnici
* **Sviluppo e Architettura:** Creadores Program (Trollhunters501) con assistenza nell'ingegneria dei protocolli e nel debug da parte di **Google Gemini** e **Google AI Studio**, oltre all'assistenza nell'analisi del codice, nella generazione di patch mirate e nella compilazione da parte di **[Z.ai](https://z.ai/)**.
* **Reverse Engineering e Riferimenti di Protocollo:** Basato sulle strutture dei pacchetti, NBT, inventari e mappature di rete di **[Nukkit-MOT-Retro](https://github.com/iOSArchiveMC/Nukkit-MOT-Retro)** (MCPE `0.11.x`–modern), **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)** e **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, sviluppato sul nucleo di **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocollo `113`).

---

## Protocolli Supportati (41 – 113+)

| Protocollo | Versione MCPE | RakNet | Strategia di Traduzione |
|------------|---------------|--------|-------------------------|
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | Serializzazione NBT/slot di `0.14.x`, `windowId`/tipi di contenitore, filtraggio dinamico di oggetti/entità (`0.15+`), estensione del pistone in assi di legno |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Codifica fissa (BE/LE), nessun VarInt, chunk a 128 colonne, bypass dei ResourcePack, adattamento dei contenitori (es. alambicco) e rimappatura di blocchi/biomi legacy |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | Primi VarInt, ID `PacketsIds91`, ordinamento classico dei chunk e biomi ARGB |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | SubChunk XZY, ID `PacketsIds100`, `BatchPacket` con prefisso `0x06` |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | ID `PacketsIds102` / `PacketsIds105`, `LoginPacket` compresso |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | ID `PacketsIds110`, adattamento di `MovePlayerPacket` (`ridingEid`) |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Nativo Nukkit-MOT** (passthrough automatico senza alcun impatto sulle prestazioni) |

---

## Caratteristiche Principali

* **Ponte Diretto in Tempo Reale:** Intercetta e traduce i pacchetti in entrata e in uscita esclusivamente per i giocatori connessi da versioni legacy (`< 113`), lasciando intatto il flusso dei giocatori moderni.
* **Filtri Dinamici Senza Consumo Eccessivo di RAM:** Sostituisce gli elenchi statici dell'inventario creativo per risparmiare memoria RAM e consentire gli oggetti validi del server, filtrando solo oggetti, varianti, uova generatrici o spawner successivi alla `0.14.x` (come guinzagli, osservatori, frecce con effetto, cavalli/asini/muli e armature per cavalli, husk/stray, targhette, cariche di fuoco o bastoni con carota).
* **Inventari e Contenitori Stabilizzati:** Traduzione NBT degli oggetti, `windowId` e gestione degli slot per inventario creativo, incudini, bauli singoli/doppi, bauli trappola, tramogge e alambicchi.
* **Adattamento di Chunk e Mondo:** Conversione automatica dei subchunk moderni nel formato piatto di blocchi e biomi supportato da MCPE `0.14.x`–`0.15.x`, rimappando gli ID incompatibili (inclusa l'estensione del pistone in assi di legno nella `0.14.x`) per prevenire crash lato client.
* **Configurazione Centralizzata:** Controllo completo sul comportamento del ponte, diagnostica dei pacchetti e opzioni di compatibilità tramite `config.yml`.

---

## Installazione

1. Scarica o compila il file `.jar` del plugin.
2. Posiziona `CraftsmineNKM-1.0.0.jar` nella cartella `plugins/` del tuo server **Nukkit-MOT**.
3. Avvia o riavvia il server per generare `plugins/CraftsmineNKM/config.yml`.
4. Assicurati che i controlli rigorosi di versione/Xbox Live siano disabilitati o regolati in `server.properties` se desideri consentire l'accesso libero ai client classici `0.14.x`–`0.15.x`.

---

## Compilazione dal Codice Sorgente

Richiede **Java (JDK 17+)** e **Apache Maven**:

```bash
mvn clean package
```

L'artefatto compilato verrà generato in:

```
target/CraftsmineNKM-1.0.0.jar
```

# Stato del Progetto e Note
- Ottimizzato principalmente per MCPE `0.14.x` e `0.15.10` (Protocollo `84`) in ambienti minigiochi e mondi Overworld.
- Si consiglia di limitare l'accesso alle dimensioni moderne (come il Nether aggiornato) o di utilizzare regole di rigenerazione rapida ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) per garantire la massima stabilità sui dispositivi con risorse limitate.

## Cause note di arresti anomali
- Creazione di un mondo nella versione `0.14.x`.
- Dimensioni diverse da quella principale (End, Nether).
- Occasionalmente, all'avvio del gioco in modalità Creativa nella versione `0.14.x`.


## Bug e funzionalità mancanti
- **Nelle versioni `0.15.x/0.14.x`:** Le entità addomesticate non vengono visualizzate.
- **Nella versione `0.14.x`:** A volte il movimento non funziona correttamente all'ingresso nel mondo (si verifica circa nel 50% dei casi).
