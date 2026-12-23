# CraftsMineNKM (Bêta)

> *Anciennement connu sous le nom de **Barrel CraftsMine***

Plugin natif de traduction de protocoles pour **Nukkit-MOT** qui étend la compatibilité du serveur du **Protocole 113 (MCPE 1.1.0)** jusqu'au **Protocole 17 (MCPE 0.9.0)** (`17–26` pour `0.9.x–0.10.x`, `27` pour `0.11.0`, `28–34` pour `0.12.x`, `37–39` pour `0.13.x`, `41–70` pour `0.14.x` et `80–112` pour `0.15.x–1.1.0`), permettant aux clients classiques de Minecraft Pocket Edition de jouer avec les versions modernes sans proxy externe et sans surcharge pour les clients natifs (`>= 1.1.0`). La prise en charge de MCPE `0.12+` (jusqu'à `1.1`) est **semi-stable**, tandis que MCPE `0.9+` (`0.9.x – 0.11.x`) est **expérimentale**.

📚 **[Documentation de l'API](./API.md)** — Utilisez l'API de CraftsmineNKM dans votre propre plugin (`depend` / `softdepend` dans `plugin.yml`).

---

## Historique et Architecture

Initialement conçu comme un proxy indépendant (**Barrel CraftsMine**), le projet a évolué vers une architecture **100 % native sous forme de plugin pour Nukkit-MOT**. En s'exécutant directement au-dessus de la pile réseau et du moteur de monde du serveur, il élimine la double sérialisation RakNet, réduit la latence et garantit des sessions stables, idéales pour les lobbies, mini-jeux (TNT Run, TNT Tag, Parkour) et serveurs multiversions.

### Crédits et Références Techniques
* **Développement et Architecture :** Creadores Program (Trollhunters501) avec l'assistance en ingénierie de protocoles et débogage de **Google Gemini** et **Google AI Studio**, ainsi que l'assistance en analyse de code, correctifs ciblés et compilation de **[Z.ai](https://z.ai/)**.
* **Rétro-ingénierie et Analyse :** Inspection des binaires et du comportement de l'application avec **[rea](https://github.com/morluto/rea)**.
* **Rétro-ingénierie et Référence de Protocole :** Basé sur la structure des paquets, NBT, inventaires et correspondances réseau de **[Nukkit-MOT-Retro](https://github.com/iOSArchiveMC/Nukkit-MOT-Retro)** (MCPE `0.11.x`–modern), **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)** et **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, sur le cœur de **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocole `113`).

---

## Protocoles Pris en Charge (17 – 113+)

| Protocole | Version MCPE | RakNet | Stratégie de Traduction |
|-----------|--------------|--------|-------------------------|
| `17 - 26` | `0.9.0` – `0.10.5` | `v5` | Format réseau 0.9.x/0.10.x porté depuis **[NostalgiaCore 0.9-0.10](https://github.com/oldminecraftcommunity/NostalgiaCore-0.9-0.10)**, identifiants de paquets et sérialisation de l'ère classique |
| `27` | `0.11.0` | `v5` | Identifiants legacy `ProtocolInfo27` (`Login 0x82`, `Batch 0xb1`), structure de login 0.11 (int clientId, sans UUID/clé), trames brutes sans `0x8e` |
| `28 - 34` | `0.12.0` – `0.12.3` | `v6` | Structure de login/skin 0.12 (long clientId + UUID + skin slim), identifiants base-0x8f, batch `0x92` avec sous-paquets bruts ou int32BE |
| `37 - 39` | `0.13.0` – `0.13.2` | `v6` | Chaîne du modèle de login/skin 0.13, formats de skin `PlayerList` 0.13, sous-paquets avec préfixe de longueur, NBT `StartGame`/`UseItem`/emplacements pré-0.14 |
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | Sérialisation NBT/emplacements de `0.14.x`, `windowId`/types de conteneurs, filtrage dynamique des objets/entités (`0.15+`), extension de piston vers planches |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Encodage fixe (BE/LE), sans VarInts, chunks de 128 colonnes, contournement ResourcePacks, ajustement des conteneurs (ex. alambic) et remappage des blocs/biomes anciens |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | Premiers VarInts, identifiants `PacketsIds91`, ordre classique des chunks et biomes ARGB |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | SubChunks XZY, identifiants `PacketsIds100`, `BatchPacket` avec préfixe `0x06` |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | Identifiants `PacketsIds102` / `PacketsIds105`, `LoginPacket` compressé |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | Identifiants `PacketsIds110`, adaptation de `MovePlayerPacket` (`ridingEid`) |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Natif Nukkit-MOT** (transmission directe automatique sans impact sur les performances) |

---

## Prise en Charge des Versions

- **Prise en charge semi-stable :** MCPE `0.12+` (jusqu'à `1.1`)
- **Prise en charge expérimentale :** MCPE `0.9+` (`0.9.x – 0.11.x`)

---

## Fonctionnalités Clés

* **Pont Direct en Temps Réel :** Intercepte et traduit les paquets entrants et sortants uniquement pour les joueurs connectés depuis des versions anciennes (`< 113`), sans toucher au flux des joueurs modernes.
* **Filtres Dynamiques Sans Surcharge RAM :** Remplace les listes statiques d'inventaire créatif pour économiser la RAM et autoriser les objets valides du serveur, en filtrant uniquement les objets, variantes, œufs d'apparition ou générateurs postérieurs à `0.14.x` (comme les laisses, observateurs, flèches à effet, chevaux/ânes/mules et armures de cheval, husks/strays, étiquettes, boules de feu ou bâtons avec carotte).
* **Inventaires et Conteneurs Stabilisés :** Traduction NBT des objets, `windowId` et gestion des emplacements pour l'inventaire créatif, les enclumes, les coffres simples/doubles, les coffres piégés, les entonnoirs et les alambics.
* **Adaptation des Chunks et du Monde :** Conversion automatique des subchunks modernes vers le format plat de blocs et biomes pris en charge par MCPE `0.14.x`–`0.15.x`, en remappant les identifiants incompatibles (dont l'extension de piston vers des planches en `0.14.x`) pour éviter les plantages côté client.
* **Configuration Centralisée :** Contrôle complet du comportement du pont, du diagnostic des paquets et des options de compatibilité via `config.yml`.

---

## Installation

1. Téléchargez ou compilez le fichier `.jar` du plugin.
2. Placez `CraftsmineNKM-1.0.0.jar` dans le dossier `plugins/` de votre serveur **Nukkit-MOT**.
3. Démarrez ou redémarrez le serveur pour générer `plugins/CraftsmineNKM/config.yml`.
4. Vérifiez que les contrôles stricts de version/Xbox Live sont désactivés ou ajustés dans `server.properties` si vous souhaitez autoriser l'accès libre aux clients classiques `0.14.x`–`0.15.x`.

---

## Compilation depuis les Sources

Nécessite **Java (JDK 17+)** et **Apache Maven** :

```bash
mvn clean package
```

L'artefact compilé sera généré à l'emplacement suivant :

```
target/CraftsmineNKM-1.0.0.jar
```

## Comment ouvrir un Issue

1. **Utilisez le JAR non minifié :** Les issues et bugs doivent être reproduits sur `CraftsmineNKM.jar` (la version non minifiée) pour obtenir l'erreur exacte et les numéros de lignes. Si le bug survient **uniquement** sur la version minifiée (`CraftsmineNKM-min.jar`), indiquez-le explicitement dans le rapport.
2. **Comment reproduire :** Étapes claires et ordonnées pour provoquer l'erreur.
3. **Comportement attendu :** Ce qui est attendu à la place de l'erreur.
4. **Détails de l'environnement :** Version du serveur, version du client Minecraft PE/Bedrock, version du protocole si connue, et logs/stacktrace complets.

## Comment faire une Pull Request (PR)

Répondez clairement dans la description de la PR :
- **Corrige-t-elle quelque chose ?** (correction de bugs, plantages, désynchronisation, régressions, etc.)
- **Ajoute-t-elle quelque chose ?** (prise en charge de nouveaux protocoles, paquets, fonctionnalités, tests, etc.)
- **Optimise-t-elle ou nettoie-t-elle quelque chose ?** (refactoring, performances, nettoyage du code/ProGuard/build, etc.)

Gardez les PR centrées sur un seul sujet, testez les versions concernées et indiquez sur quelles versions de client vous avez testé.

# État du Projet et Notes
- Principalement optimisé pour MCPE `0.14.x` et `0.15.10` (Protocole `84`) dans des configurations de mini-jeux et mondes Overworld.
- Il est recommandé de restreindre l'accès aux dimensions modernes (comme le Nether mis à jour) ou d'utiliser des règles de réapparition rapide ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) pour garantir une stabilité maximale sur les appareils à faibles ressources.

## Causes de plantages (connues)
- Création d'une carte en version `0.14.x`.
- Dimensions autres que la dimension principale (End, Nether).
- Parfois, lors de l'ouverture du mode Créatif en version `0.14.x`.


## Bugs et fonctionnalités manquantes
- **En `0.15.x/0.14.x` :** Les entités apprivoisées ne sont pas affichées.
- **En `0.14.x` :** Le déplacement échoue parfois lors de l'entrée (une fois sur deux).

## Contributeurs

[![Contributors](https://contrib.rocks/image?repo=Creadores-Program/Craftsmine)](https://github.com/Creadores-Program/Craftsmine/graphs/contributors)

## Remerciements à la Communauté

Merci à toutes les personnes qui soutiennent Craftsmine avec des étoiles GitHub, des rapports de bugs, des tests, des retours et des Pull Requests. ❤️
