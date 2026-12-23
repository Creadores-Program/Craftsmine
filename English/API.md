# CraftsmineNKM — API Documentation

The public API of **CraftsmineNKM** lets other **Nukkit-MOT** plugins query the real original protocol (17–113) of every connected player, their client version, the active legacy sessions and the bridge's performance metrics.

Class: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Add the dependency in your plugin.yml

Nukkit-MOT loads declared dependency plugins **before** yours. Add to your plugin's `plugin.yml`:

```yaml
name: MyPlugin
main: com.example.MyPlugin
version: "1.0.0"
api: ["1.0.0"]

# Hard dependency: your plugin is NOT enabled if CraftsmineNKM is not installed.
depend: [CraftsmineNKM]

# Alternative — soft dependency: CraftsmineNKM is loaded first if present,
# but your plugin also works without it.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** use it if your plugin makes no sense without the CraftsmineNKM multiversion bridge.
- **`softdepend`:** use it if the integration is optional; always check API availability before using it.

Note: CraftsmineNKM declares `load: STARTUP` in its `plugin.yml`, so its API is already ready when normal plugins (`POSTWORLD`) are loaded.

## 2. Get the instance

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM is not enabled (softdepend case)
    return;
}
```

The instance is created when CraftsmineNKM is enabled and released when it is disabled; don't keep it in long-lived static fields.

### Safe access with softdepend (no compile-time dependency)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // use the API
}
```

## 3. Maven dependency (compiling)

Install the compiled jar into your local repository and include it with `provided` scope (the server already provides it at runtime):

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

## 4. CraftsmineAPI methods

| Method | Description |
|---|---|
| `static CraftsmineAPI getInstance()` | Returns the active API instance (`null` if the plugin is not enabled). |
| `boolean isLegacyClient(Player player)` | `true` if the player joined through the legacy bridge (original protocol `< 113`). |
| `int getEffectiveProtocol(Player player)` | The player's real original protocol (`17–112` for legacy clients); for modern clients it returns the native Nukkit-MOT protocol (`113` by default). |
| `String getClientVersionLabel(Player player)` | MCPE version label (e.g. `0.14.3`) for legacy clients; the `GameVersion` name for modern clients. |
| `Collection<LegacySessionState> getLegacySessions()` | Collection of active legacy sessions. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Snapshot of the bridge's performance metrics. |

## 5. `LegacySessionState` (legacy session)

| Method | Description |
|---|---|
| `int getRawProtocol()` | Raw protocol reported by the client. |
| `LegacyProtocol getProtocol()` | Matching `LegacyProtocol` entry. |
| `String getUsername()` | Player username. |
| `String getRemoteAddress()` | Client remote address. |
| `long getClientId()` | ClientId from the legacy login. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Skin data and model (slim/classic). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds known to the bridge. |
| `boolean isBypassedResourcePacks()` | Whether the session bypassed resource pack validation. |
| `long getConnectedAtMillis()` | Connection timestamp. |

## 6. `LegacyProtocol` and metrics

- `LegacyProtocol` enumerates every supported protocol, from `17` (`0.9.0`) to `113` (`1.1.0 – 1.1.7`), with `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` and the static helper `resolve(int)`. The `CANONICAL_NUKKIT_PROTOCOL` constant (`113`) marks the boundary between legacy and modern clients.
- `PerformanceMetrics.Snapshot` exposes `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Usage example

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM not present

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // e.g. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " joined with MCPE " + version
                + " (protocol " + protocol + ")");
    }
}
```
