# CraftsmineNKM — Documentazione dell'API

L'API pubblica di **CraftsmineNKM** consente ad altri plugin di **Nukkit-MOT** di interrogare il protocollo originale reale (17–113) di ogni giocatore connesso, la sua versione del client, le sessioni legacy attive e le metriche di prestazioni del ponte.

Classe: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Aggiungere la dipendenza nel tuo plugin.yml

Nukkit-MOT carica i plugin dichiarati come dipendenza **prima** del tuo. Aggiungi nel `plugin.yml` del tuo plugin:

```yaml
name: MioPlugin
main: com.example.MioPlugin
version: "1.0.0"
api: ["1.0.0"]

# Dipendenza rigida: il tuo plugin NON viene abilitato se CraftsmineNKM non è installato.
depend: [CraftsmineNKM]

# Alternativa — dipendenza soft: CraftsmineNKM viene caricato prima se presente,
# ma il tuo plugin funziona anche senza di esso.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** usala se il tuo plugin non ha senso senza il ponte multiversione di CraftsmineNKM.
- **`softdepend`:** usala se l'integrazione è opzionale; verifica sempre la disponibilità dell'API prima di usarla.

Nota: CraftsmineNKM dichiara `load: STARTUP` nel suo `plugin.yml`, quindi la sua API è già pronta quando vengono caricati i plugin normali (`POSTWORLD`).

## 2. Ottenere l'istanza

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM non è abilitato (caso softdepend)
    return;
}
```

L'istanza viene creata quando CraftsmineNKM viene abilitato e rilasciata quando viene disabilitato; non conservarla in campi statici di lunga durata.

### Accesso sicuro con softdepend (senza dipendenza in fase di compilazione)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // usare l'API
}
```

## 3. Dipendenza Maven (compilazione)

Installa il jar compilato nel tuo repository locale e includilo con scope `provided` (il server lo fornisce già a runtime):

```bash
mvn install:install-file -Dfile=CraftsmineNKM-1.0.0.jar \
  -DgroupId=org.CreadoresProgram -DartifactId=CraftsmineNKM \
  -Dversion=1.0.0 -Dpackaging=jar
```

```xml
<dependency>
  <groupId>org.CreadoresProgram</groupId>
  <artifactId>CraftsmineNKM</artifactId>
  <version>1.0.0</version>
  <scope>provided</scope>
</dependency>
```

## 4. Metodi di CraftsmineAPI

| Metodo | Descrizione |
|---|---|
| `static CraftsmineAPI getInstance()` | Restituisce l'istanza attiva dell'API (`null` se il plugin non è abilitato). |
| `boolean isLegacyClient(Player player)` | `true` se il giocatore è entrato tramite il ponte legacy (protocollo originale `< 113`). |
| `int getEffectiveProtocol(Player player)` | Protocollo originale reale del giocatore (`17–112` per i client legacy); per i client moderni restituisce il protocollo nativo di Nukkit-MOT (`113` per impostazione predefinita). |
| `String getClientVersionLabel(Player player)` | Etichetta della versione MCPE (es. `0.14.3`) per i client legacy; nome del `GameVersion` per i client moderni. |
| `Collection<LegacySessionState> getLegacySessions()` | Raccolta delle sessioni legacy attive. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Istantanea delle metriche di prestazioni del ponte. |

## 5. `LegacySessionState` (sessione legacy)

| Metodo | Descrizione |
|---|---|
| `int getRawProtocol()` | Protocollo grezzo riportato dal client. |
| `LegacyProtocol getProtocol()` | Voce di `LegacyProtocol` corrispondente. |
| `String getUsername()` | Nome utente del giocatore. |
| `String getRemoteAddress()` | Indirizzo remoto del client. |
| `long getClientId()` | ClientId dal login legacy. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Dati della skin e modello (slim/classico). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds noti al ponte. |
| `boolean isBypassedResourcePacks()` | Se la sessione ha bypassato la validazione dei resource pack. |
| `long getConnectedAtMillis()` | Timestamp della connessione. |

## 6. `LegacyProtocol` e metriche

- `LegacyProtocol` enumera tutti i protocolli supportati, dal `17` (`0.9.0`) al `113` (`1.1.0 – 1.1.7`), con `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` e l'helper statico `resolve(int)`. La costante `CANONICAL_NUKKIT_PROTOCOL` (`113`) segna il confine tra client legacy e moderni.
- `PerformanceMetrics.Snapshot` espone `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Esempio di utilizzo

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM non presente

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // es. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " è entrato con MCPE " + version
                + " (protocollo " + protocol + ")");
    }
}
```
