# CraftsmineNKM — Documentation de l'API

L'API publique de **CraftsmineNKM** permet aux autres plugins **Nukkit-MOT** d'interroger le protocole original réel (17–113) de chaque joueur connecté, sa version de client, les sessions legacy actives et les métriques de performance du pont.

Classe : `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Ajouter la dépendance dans votre plugin.yml

Nukkit-MOT charge les plugins déclarés comme dépendances **avant** le vôtre. Ajoutez dans le `plugin.yml` de votre plugin :

```yaml
name: MonPlugin
main: com.example.MonPlugin
version: "1.0.0"
api: ["1.0.0"]

# Dépendance stricte : votre plugin n'est PAS activé si CraftsmineNKM n'est pas installé.
depend: [CraftsmineNKM]

# Alternative — dépendance souple : CraftsmineNKM est chargé avant s'il est présent,
# mais votre plugin fonctionne aussi sans lui.
# softdepend: [CraftsmineNKM]
```

- **`depend` :** à utiliser si votre plugin n'a pas de sens sans le pont multiversion de CraftsmineNKM.
- **`softdepend` :** à utiliser si l'intégration est optionnelle ; vérifiez toujours la disponibilité de l'API avant de l'utiliser.

Remarque : CraftsmineNKM déclare `load: STARTUP` dans son `plugin.yml`, son API est donc déjà prête lorsque les plugins normaux (`POSTWORLD`) sont chargés.

## 2. Obtenir l'instance

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM n'est pas activé (cas softdepend)
    return;
}
```

L'instance est créée lorsque CraftsmineNKM est activé et libérée lorsqu'il est désactivé ; ne la conservez pas dans des champs statiques de longue durée de vie.

### Accès sûr avec softdepend (sans dépendance à la compilation)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // utiliser l'API
}
```

## 3. Dépendance Maven (compilation)

Installez le jar compilé dans votre dépôt local et incluez-le avec le scope `provided` (le serveur le fournit déjà à l'exécution) :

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

## 4. Méthodes de CraftsmineAPI

| Méthode | Description |
|---|---|
| `static CraftsmineAPI getInstance()` | Renvoie l'instance active de l'API (`null` si le plugin n'est pas activé). |
| `boolean isLegacyClient(Player player)` | `true` si le joueur est entré via le pont legacy (protocole original `< 113`). |
| `int getEffectiveProtocol(Player player)` | Protocole original réel du joueur (`17–112` pour les clients legacy) ; pour les clients modernes, renvoie le protocole natif de Nukkit-MOT (`113` par défaut). |
| `String getClientVersionLabel(Player player)` | Étiquette de version MCPE (ex. `0.14.3`) pour les clients legacy ; nom du `GameVersion` pour les clients modernes. |
| `Collection<LegacySessionState> getLegacySessions()` | Collection des sessions legacy actives. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Instantané des métriques de performance du pont. |

## 5. `LegacySessionState` (session legacy)

| Méthode | Description |
|---|---|
| `int getRawProtocol()` | Protocole brut rapporté par le client. |
| `LegacyProtocol getProtocol()` | Entrée `LegacyProtocol` correspondante. |
| `String getUsername()` | Nom d'utilisateur du joueur. |
| `String getRemoteAddress()` | Adresse distante du client. |
| `long getClientId()` | ClientId issu du login legacy. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Données de skin et modèle (slim/classique). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds connus du pont. |
| `boolean isBypassedResourcePacks()` | Si la session a contourné la validation des resource packs. |
| `long getConnectedAtMillis()` | Horodatage de la connexion. |

## 6. `LegacyProtocol` et métriques

- `LegacyProtocol` énumère tous les protocoles pris en charge, du `17` (`0.9.0`) au `113` (`1.1.0 – 1.1.7`), avec `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` et l'assistant statique `resolve(int)`. La constante `CANONICAL_NUKKIT_PROTOCOL` (`113`) marque la frontière entre clients legacy et modernes.
- `PerformanceMetrics.Snapshot` expose `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Exemple d'utilisation

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM absent

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // ex. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " a rejoint le serveur avec MCPE " + version
                + " (protocole " + protocol + ")");
    }
}
```
