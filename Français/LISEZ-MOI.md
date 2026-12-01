# CraftsMineNKM (Bêta)

> *Anciennement connu sous le nom de **Barrel CraftsMine***

Plugin natif de traduction de protocoles pour **Nukkit-MOT** qui étend la compatibilité du serveur du **Protocole 113 (MCPE 1.1.0)** jusqu'au **Protocole 41 (MCPE 0.14.0)** (`41–70` pour `0.14.x` et `80–112` pour `0.15.x–1.1.0`), permettant aux clients classiques de Minecraft Pocket Edition de jouer avec les versions modernes sans proxy externe et sans surcharge pour les clients natifs (`>= 1.1.0`).

---

## Historique et Architecture

Initialement conçu comme un proxy indépendant (**Barrel CraftsMine**), le projet a évolué vers une architecture **100 % native sous forme de plugin pour Nukkit-MOT**. En s'exécutant directement au-dessus de la pile réseau et du moteur de monde du serveur, il élimine la double sérialisation RakNet, réduit la latence et garantit des sessions stables, idéales pour les lobbies, mini-jeux (TNT Run, TNT Tag, Parkour) et serveurs multiversions.

### Crédits et Références Techniques
* **Développement et Architecture :** Creadores Program (Trollhunters501) avec l'assistance en ingénierie de protocoles et débogage de **Google Gemini** et **Google AI Studio**, ainsi que l'assistance en analyse de code, correctifs ciblés et compilation de **[Z.ai](https://z.ai/)**.
* **Rétro-ingénierie et Référence de Protocole :** Basé sur la structure des paquets, NBT, inventaires et correspondances réseau de **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)** et **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, sur le cœur de **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocole `113`).

---

## Protocoles Pris en Charge (41 – 113+)

| Protocole | Version MCPE | RakNet | Stratégie de Traduction |
|-----------|--------------|--------|-------------------------|
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | Sérialisation NBT/emplacements de `0.14.x`, `windowId`/types de conteneurs, filtrage dynamique des objets/entités (`0.15+`), extension de piston vers planches |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Encodage fixe (BE/LE), sans VarInts, chunks de 128 colonnes, contournement ResourcePacks, ajustement des conteneurs (ex. alambic) et remappage des blocs/biomes anciens |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | Premiers VarInts, identifiants `PacketsIds91`, ordre classique des chunks et biomes ARGB |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | SubChunks XZY, identifiants `PacketsIds100`, `BatchPacket` avec préfixe `0x06` |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | Identifiants `PacketsIds102` / `PacketsIds105`, `LoginPacket` compressé |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | Identifiants `PacketsIds110`, adaptation de `MovePlayerPacket` (`ridingEid`) |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Natif Nukkit-MOT** (transmission directe automatique sans impact sur les performances) |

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

# État du Projet et Notes
- Principalement optimisé pour MCPE `0.14.x` et `0.15.10` (Protocole `84`) dans des configurations de mini-jeux et mondes Overworld.
- Il est recommandé de restreindre l'accès aux dimensions modernes (comme le Nether mis à jour) ou d'utiliser des règles de réapparition rapide ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) pour garantir une stabilité maximale sur les appareils à faibles ressources.

## Fonctionnalités Causant des Crashs (Connues)
- Création d'une carte en `0.15.x` (problème probable en amont dans `Nukkit-MOT`).
- Dimensions hors de la dimension principale (End, Nether).

## Bugs et Fonctionnalités Manquantes
- **En `0.15.x` :** La vie et la faim ne se synchronisent pas correctement.
- **En `0.14.x` :** L'animation de dégâts sur soi-même ne s'affiche pas pour le joueur local lorsqu'il est touché (elle fonctionne sur les autres joueurs), le mouvement échoue occasionnellement à la connexion (`1/2` fois) et dans de très rares cas (`~1/300`) des joueurs disparaissent.
