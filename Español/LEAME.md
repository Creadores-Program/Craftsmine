# CraftsMineNKM (Beta)

> *Anteriormente conocido como **Barrel CraftsMine***

Plugin nativo de traducción de protocolos para **Nukkit-MOT** que extiende la compatibilidad del servidor desde **Protocolo 113 (MCPE 1.1.0)** hasta **Protocolo 17 (MCPE 0.9.0)** (`17–26` para `0.9.x–0.10.x`, `27` para `0.11.0`, `28–34` para `0.12.x`, `37–39` para `0.13.x`, `41–70` para `0.14.x` y `80–112` para `0.15.x–1.1.0`), permitiendo que clientes clásicos de Minecraft Pocket Edition jueguen junto a versiones modernas sin necesidad de proxies externos y con cero sobrecarga para clientes nativos (`>= 1.1.0`). El soporte para MCPE `0.12+` (hasta `1.1`) es **semi-estable**, mientras que MCPE `0.9+` (`0.9.x – 0.11.x`) es **experimental**.

📚 **[Documentación de la API](./API.md)** — Usa la API de CraftsmineNKM en tu propio plugin (`depend` / `softdepend` en `plugin.yml`).

---

## Historia y Arquitectura

Originalmente concebido como un proxy independiente (**Barrel CraftsMine**), el proyecto evolucionó hacia una arquitectura **100% nativa como plugin para Nukkit-MOT**. Al ejecutarse directamente sobre la pila de red y el motor de mundo del servidor, elimina la doble serialización de RakNet, reduce la latencia y garantiza sesiones estables ideales para lobbies, minijuegos (TNT Run, TNT Tag, Parkour) y servidores multiversión.

### Créditos y Referencias Técnicas
* **Desarrollo y Arquitectura:** Creadores Program (Trollhunters501) con asistencia en ingeniería de protocolos y depuración de **Google Gemini** y **Google AI Studio**, además de asistencia en análisis de código, parches quirúrgicos y compilación de **[Z.ai](https://z.ai/)**.
* **Ingeniería Inversa y Análisis:** Inspección de binarios y comportamiento de la app con **[rea](https://github.com/morluto/rea)**.
* **Ingeniería Inversa y Referencia de Protocolo:** Basado en la estructura de paquetes, NBT, inventarios y mapeos de red de **[Nukkit-MOT-Retro](https://github.com/iOSArchiveMC/Nukkit-MOT-Retro)** (MCPE `0.11.x`–modern), **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)** y **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, sobre el núcleo de **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocolo `113`).

---

## Protocolos Soportados (17 – 113+)

| Protocolo | Versión MCPE | RakNet | Estrategia de Traducción |
|-----------|--------------|--------|--------------------------|
| `17 - 26` | `0.9.0` – `0.10.5` | `v5` | Formato de red 0.9.x/0.10.x portado de **[NostalgiaCore 0.9-0.10](https://github.com/oldminecraftcommunity/NostalgiaCore-0.9-0.10)**, IDs de paquetes y serialización de la era clásica |
| `27` | `0.11.0` | `v5` | IDs legacy `ProtocolInfo27` (`Login 0x82`, `Batch 0xb1`), layout de login 0.11 (int clientId, sin UUID/clave), frames crudos sin `0x8e` |
| `28 - 34` | `0.12.0` – `0.12.3` | `v6` | Layout de login/skin 0.12 (long clientId + UUID + skin slim), IDs base-0x8f, batch `0x92` con sub-paquetes raw o int32BE |
| `37 - 39` | `0.13.0` – `0.13.2` | `v6` | Modelo de login/skin string de 0.13, formatos de skin `PlayerList` de 0.13, sub-paquetes con prefijo de longitud, `StartGame`/`UseItem`/slots NBT pre-0.14 |
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | Serialización NBT/slots de `0.14.x`, `windowId`/tipos de contenedor, filtrado dinámico de ítems/entidades (`0.15+`), extensión de pistón a tablones |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Codificación fija (BE/LE), sin VarInts, chunks de 128 columnas, bypass de ResourcePacks, ajuste de contenedores (ej. destiladora) y remapeo de bloques/biomas legados |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | VarInts iniciales, IDs `PacketsIds91`, chunks con ordenamiento clásico y biomas ARGB |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | SubChunks XZY, IDs `PacketsIds100`, `BatchPacket` con prefijo `0x06` |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | IDs `PacketsIds102` / `PacketsIds105`, `LoginPacket` comprimido |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | IDs `PacketsIds110`, adaptación de `MovePlayerPacket` (`ridingEid`) |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Nativo de Nukkit-MOT** (desacoplamiento automático sin impacto en rendimiento) |

---

## Soporte de Versiones

- **Soporte semi-estable:** MCPE `0.12+` (hasta `1.1`)
- **Soporte experimental:** MCPE `0.9+` (`0.9.x – 0.11.x`)

---

## Características Principales

* **Puente Directo en Tiempo Real:** Intercepta y traduce paquetes entrantes y salientes únicamente para los jugadores conectados desde versiones legadas (`< 113`), dejando intacto el flujo de los jugadores modernos.
* **Filtros Dinámicos sin Inflar RAM:** Elimina listas estáticas de inventario creativo para ahorrar memoria RAM y permitir ítems válidos del servidor, filtrando únicamente elementos, variantes, huevos generadores o *spawners* posteriores a `0.14.x` (como riendas, observadores, flechas con efectos, caballos/burros/mulas y armaduras de caballo, husks/strays, etiquetas, cargas de fuego o cañas con zanahoria).
* **Inventarios y Contenedores Estabilizados:** Traducción de NBT de ítems, `windowId` y ranuras para inventario creativo, yunques, cofres simples/dobles, cofres trampa, tolvas y destiladoras.
* **Adaptación de Chunks y Mundo:** Conversión automática de subchunks modernos al formato plano de bloques y biomas soportado por MCPE `0.14.x`–`0.15.x`, remapeando IDs incompatibles (incluyendo extensión de pistón a tablones de madera en `0.14.x`) para evitar cierres forzosos en el cliente.
* **Configuración Centralizada:** Control total del comportamiento del puente, diagnóstico de paquetes y ajustes de compatibilidad desde `config.yml`.

---

## Instalación

1. Descarga o compila el archivo `.jar` del plugin.
2. Coloca `CraftsmineNKM-1.0.0.jar` dentro de la carpeta `plugins/` de tu servidor **Nukkit-MOT**.
3. Inicia o reinicia el servidor para generar el archivo de configuración `plugins/CraftsmineNKM/config.yml`.
4. Asegúrate de tener desactivada o ajustada la verificación estricta de versión/Xbox Live en `server.properties` si deseas permitir el acceso libre desde clientes clásicos `0.14.x`–`0.15.x`.

---

## Compilación desde el Código Fuente

Requiere **Java (JDK 17+)** y **Apache Maven**:

```bash
mvn clean package
```

El artefacto compilado se generará en:

```
target/CraftsmineNKM-1.0.0.jar
```

## Cómo abrir un Issue

1. **Usa el JAR sin minificar:** Los issues y errores deben reproducirse en `CraftsmineNKM.jar` (la versión sin minificar) para obtener el error exacto y los números de línea. Si el error **solo** ocurre en la versión minificada (`CraftsmineNKM-min.jar`), especifícalo explícitamente en el reporte.
2. **Cómo reproducir:** Pasos claros y ordenados para provocar el error.
3. **Qué se espera:** Comportamiento esperado en lugar del error.
4. **Detalles del entorno:** Versión del servidor, versión del cliente Minecraft PE/Bedrock, versión de protocolo si se conoce y logs/stacktrace completos.

## Cómo hacer un Pull Request (PR)

En la descripción del PR responde claramente:
- **¿Arregla algo?** (corrección de bugs, crashes, desync, regresiones, etc.)
- **¿Añade algo?** (soporte para nuevos protocolos, paquetes, funciones, tests, etc.)
- **¿Optimiza o limpia algo?** (refactorización, rendimiento, limpieza de código/ProGuard/build, etc.)

Mantén los PR enfocados en un solo tema, prueba las versiones afectadas e indica en qué versiones de cliente probaste.

# Estado del Proyecto y Notas
- Optimizado principalmente para MCPE `0.14.x` y `0.15.10` (Protocolo `84`) en entornos de minijuegos y mundos Overworld.
- Se recomienda restringir el acceso a dimensiones modernas (como el Nether actualizado) o utilizar reglas de reaparición rápida ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) para garantizar la máxima estabilidad en clientes de bajos recursos.

## Características que causan Crash (Conocidas)
- Crear un mapa en `0.14.x`.
- Dimensiones ajenas a la dimensión principal (End, Nether).
- Algunas veces al abrir creativo en `0.14.x`.

## Bugs y Características Faltantes
- **En `0.15.x/0.14.x`:** No se ve reflejado Entidades domesticadas.
- **En `0.14.x`:** El movimiento falla ocasionalmente al entrar (`1/2` veces).

## Colaboradores

[![Contributors](https://contrib.rocks/image?repo=Creadores-Program/Craftsmine)](https://github.com/Creadores-Program/Craftsmine/graphs/contributors)

## Agradecimientos a la Comunidad

Gracias a todos los que apoyan a Craftsmine con estrellas en GitHub, reportes de bugs, pruebas, feedback y Pull Requests. ❤️
