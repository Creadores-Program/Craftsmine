# CraftsmineNKM — Documentación de la API

La API pública de **CraftsmineNKM** permite a otros plugins de **Nukkit-MOT** consultar el protocolo original real (17–113) de cada jugador conectado, su versión de cliente, las sesiones legadas activas y las métricas de rendimiento del puente.

Clase: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Añadir la dependencia en tu plugin.yml

Nukkit-MOT carga los plugins declarados como dependencia **antes** que el tuyo. Añade en el `plugin.yml` de tu plugin:

```yaml
name: MiPlugin
main: com.example.MiPlugin
version: "1.0.0"
api: ["1.0.0"]

# Dependencia dura: tu plugin NO se activa si CraftsmineNKM no está instalado.
depend: [CraftsmineNKM]

# Alternativa — dependencia blanda: CraftsmineNKM se carga antes si está presente,
# pero tu plugin también funciona sin él.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** úsala si tu plugin no tiene sentido sin el puente multiversión de CraftsmineNKM.
- **`softdepend`:** úsala si la integración es opcional; comprueba siempre la disponibilidad de la API antes de usarla.

Nota: CraftsmineNKM se declara con `load: STARTUP` en su `plugin.yml`, de modo que su API ya está lista cuando se cargan los plugins normales (`POSTWORLD`).

## 2. Obtener la instancia

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM no está habilitado (caso softdepend)
    return;
}
```

La instancia se crea cuando CraftsmineNKM se habilita y se libera cuando se deshabilita; no la guardes en campos estáticos de larga vida.

### Acceso seguro con softdepend (sin dependencia en tiempo de compilación)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // usar la API
}
```

## 3. Dependencia en Maven (compilación)

Instala el jar compilado en tu repositorio local e inclúyelo con alcance `provided` (el servidor ya lo aporta en tiempo de ejecución):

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

## 4. Métodos de CraftsmineAPI

| Método | Descripción |
|---|---|
| `static CraftsmineAPI getInstance()` | Devuelve la instancia activa de la API (`null` si el plugin no está habilitado). |
| `boolean isLegacyClient(Player player)` | `true` si el jugador entró por el puente legado (protocolo original `< 113`). |
| `int getEffectiveProtocol(Player player)` | Protocolo original real del jugador (`17–112` para clientes legados); para clientes modernos devuelve el protocolo nativo de Nukkit-MOT (`113` por defecto). |
| `String getClientVersionLabel(Player player)` | Etiqueta de versión MCPE (ej. `0.14.3`) para clientes legados; nombre del `GameVersion` para clientes modernos. |
| `Collection<LegacySessionState> getLegacySessions()` | Colección de sesiones legadas activas. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Instantánea de las métricas de rendimiento del puente. |

## 5. `LegacySessionState` (sesión legada)

| Método | Descripción |
|---|---|
| `int getRawProtocol()` | Protocolo crudo reportado por el cliente. |
| `LegacyProtocol getProtocol()` | Entrada de `LegacyProtocol` correspondiente. |
| `String getUsername()` | Nombre de usuario del jugador. |
| `String getRemoteAddress()` | Dirección remota del cliente. |
| `long getClientId()` | ClientId del login legado. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Datos de skin y modelo (slim/clásico). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds conocidos del puente. |
| `boolean isBypassedResourcePacks()` | Si la sesión omitió la validación de resource packs. |
| `long getConnectedAtMillis()` | Marca de tiempo de la conexión. |

## 6. `LegacyProtocol` y métricas

- `LegacyProtocol` enumera todos los protocolos soportados, del `17` (`0.9.0`) al `113` (`1.1.0 – 1.1.7`), con `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` y el helper estático `resolve(int)`. La constante `CANONICAL_NUKKIT_PROTOCOL` (`113`) marca el límite entre clientes legados y modernos.
- `PerformanceMetrics.Snapshot` expone `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Ejemplo de uso

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM no presente

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // ej. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " entró con MCPE " + version
                + " (protocolo " + protocol + ")");
    }
}
```
