# CraftsmineNKM — Documentación de la API / API Documentation

La API pública de **CraftsmineNKM** permite a otros plugins de **Nukkit-MOT** consultar el protocolo original real (17–113) de cada jugador conectado, su versión de cliente, las sesiones legadas activas y las métricas de rendimiento del puente. / The public API of **CraftsmineNKM** lets other **Nukkit-MOT** plugins query the real original protocol (17–113) of every connected player, their client version, the active legacy sessions and the bridge's performance metrics.

Clase/Class: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Añadir la dependencia en tu plugin.yml / Add the dependency in your plugin.yml

Nukkit-MOT carga los plugins declarados como dependencia **antes** que el tuyo. Añade en el `plugin.yml` de tu plugin: / Nukkit-MOT loads declared dependency plugins **before** yours. Add to your plugin's `plugin.yml`:

```yaml
name: MiPlugin
main: com.example.MiPlugin
version: "1.0.0"
api: ["1.0.0"]

# Dependencia dura: tu plugin NO se activa si CraftsmineNKM no está instalado.
# Hard dependency: your plugin is NOT enabled if CraftsmineNKM is not installed.
depend: [CraftsmineNKM]

# Alternativa — dependencia blanda: CraftsmineNKM se carga antes si está presente,
# pero tu plugin también funciona sin él.
# Alternative — soft dependency: CraftsmineNKM is loaded first if present,
# but your plugin also works without it.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** úsala si tu plugin no tiene sentido sin el puente multiversión de CraftsmineNKM. / Use it if your plugin makes no sense without the CraftsmineNKM multiversion bridge.
- **`softdepend`:** úsala si la integración es opcional; comprueba siempre la disponibilidad de la API antes de usarla. / Use it if the integration is optional; always check API availability before using it.

Nota: CraftsmineNKM se declara con `load: STARTUP` en su `plugin.yml`, de modo que su API ya está lista cuando se cargan los plugins normales (`POSTWORLD`). / Note: CraftsmineNKM declares `load: STARTUP` in its `plugin.yml`, so its API is already ready when normal plugins (`POSTWORLD`) are loaded.

## 2. Obtener la instancia / Get the instance

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM no está habilitado (caso softdepend) / CraftsmineNKM is not enabled (softdepend case)
    return;
}
```

La instancia se crea cuando CraftsmineNKM se habilita y se libera cuando se deshabilita; no la guardes en campos estáticos de larga vida. / The instance is created when CraftsmineNKM is enabled and released when it is disabled; don't keep it in long-lived static fields.

### Acceso seguro con softdepend (sin dependencia en tiempo de compilación) / Safe access with softdepend (no compile-time dependency)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // usar la API / use the API
}
```

## 3. Dependencia en Maven (compilación) / Maven dependency (compiling)

Instala el jar compilado en tu repositorio local e inclúyelo con alcance `provided` (el servidor ya lo aporta en tiempo de ejecución): / Install the compiled jar into your local repository and include it with `provided` scope (the server already provides it at runtime):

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

## 4. Métodos de CraftsmineAPI / CraftsmineAPI methods

| Método/Method | Descripción/Description |
|---|---|
| `static CraftsmineAPI getInstance()` | Devuelve la instancia activa de la API (`null` si el plugin no está habilitado). / Returns the active API instance (`null` if the plugin is not enabled). |
| `boolean isLegacyClient(Player player)` | `true` si el jugador entró por el puente legado (protocolo original `< 113`). / `true` if the player joined through the legacy bridge (original protocol `< 113`). |
| `int getEffectiveProtocol(Player player)` | Protocolo original real del jugador (`17–112` para clientes legados); para clientes modernos devuelve el protocolo nativo de Nukkit-MOT (`113` por defecto). / The player's real original protocol (`17–112` for legacy clients); for modern clients it returns the native Nukkit-MOT protocol (`113` by default). |
| `String getClientVersionLabel(Player player)` | Etiqueta de versión MCPE (ej. `0.14.3`) para clientes legados; nombre del `GameVersion` para clientes modernos. / MCPE version label (e.g. `0.14.3`) for legacy clients; the `GameVersion` name for modern clients. |
| `Collection<LegacySessionState> getLegacySessions()` | Colección de sesiones legadas activas. / Collection of active legacy sessions. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Instantánea de las métricas de rendimiento del puente. / Snapshot of the bridge's performance metrics. |

## 5. `LegacySessionState` (sesión legada / legacy session)

| Método/Method | Descripción/Description |
|---|---|
| `int getRawProtocol()` | Protocolo crudo reportado por el cliente. / Raw protocol reported by the client. |
| `LegacyProtocol getProtocol()` | Entrada de `LegacyProtocol` correspondiente. / Matching `LegacyProtocol` entry. |
| `String getUsername()` | Nombre de usuario del jugador. / Player username. |
| `String getRemoteAddress()` | Dirección remota del cliente. / Client remote address. |
| `long getClientId()` | ClientId del login legado. / ClientId from the legacy login. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Datos de skin y modelo (slim/clásico). / Skin data and model (slim/classic). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds conocidos del puente. / EntityIds known to the bridge. |
| `boolean isBypassedResourcePacks()` | Si la sesión omitió la validación de resource packs. / Whether the session bypassed resource pack validation. |
| `long getConnectedAtMillis()` | Marca de tiempo de la conexión. / Connection timestamp. |

## 6. `LegacyProtocol` y métricas / `LegacyProtocol` and metrics

- `LegacyProtocol` enumera todos los protocolos soportados, del `17` (`0.9.0`) al `113` (`1.1.0 – 1.1.7`), con `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` y el helper estático `resolve(int)`. La constante `CANONICAL_NUKKIT_PROTOCOL` (`113`) marca el límite entre clientes legados y modernos. / `LegacyProtocol` enumerates every supported protocol, from `17` (`0.9.0`) to `113` (`1.1.0 – 1.1.7`), with `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` and the static helper `resolve(int)`. The `CANONICAL_NUKKIT_PROTOCOL` constant (`113`) marks the boundary between legacy and modern clients.
- `PerformanceMetrics.Snapshot` expone/exposes `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Ejemplo de uso / Usage example

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM no presente / not present

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // ej. 84 / e.g. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " joined with MCPE " + version
                + " (protocol " + protocol + ")");
    }
}
```
