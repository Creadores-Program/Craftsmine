# CraftsmineNKM — Документация API

Публичный API **CraftsmineNKM** позволяет другим плагинам **Nukkit-MOT** узнавать реальный исходный протокол (17–113) каждого подключённого игрока, версию его клиента, активные legacy-сессии и метрики производительности моста.

Класс: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Добавление зависимости в ваш plugin.yml

Nukkit-MOT загружает плагины, объявленные как зависимости, **раньше** вашего. Добавьте в `plugin.yml` вашего плагина:

```yaml
name: MyPlugin
main: com.example.MyPlugin
version: "1.0.0"
api: ["1.0.0"]

# Жёсткая зависимость: ваш плагин НЕ будет включён, если CraftsmineNKM не установлен.
depend: [CraftsmineNKM]

# Альтернатива — мягкая зависимость: CraftsmineNKM загружается раньше, если присутствует,
# но ваш плагин работает и без него.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** используйте, если ваш плагин теряет смысл без мультиверсионного моста CraftsmineNKM.
- **`softdepend`:** используйте, если интеграция необязательна; перед использованием всегда проверяйте доступность API.

Примечание: CraftsmineNKM объявляет `load: STARTUP` в своём `plugin.yml`, поэтому его API уже готова к моменту загрузки обычных плагинов (`POSTWORLD`).

## 2. Получение экземпляра

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM не включён (случай softdepend)
    return;
}
```

Экземпляр создаётся при включении CraftsmineNKM и освобождается при его отключении; не храните его в долгоживущих статических полях.

### Безопасный доступ с softdepend (без зависимости на этапе компиляции)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // использование API
}
```

## 3. Зависимость в Maven (для компиляции)

Установите собранный jar в локальный репозиторий и подключите его со scope `provided` (в runtime его предоставляет сервер):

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

## 4. Методы CraftsmineAPI

| Метод | Описание |
|---|---|
| `static CraftsmineAPI getInstance()` | Возвращает активный экземпляр API (`null`, если плагин не включён). |
| `boolean isLegacyClient(Player player)` | `true`, если игрок зашёл через legacy-мост (исходный протокол `< 113`). |
| `int getEffectiveProtocol(Player player)` | Реальный исходный протокол игрока (`17–112` для legacy-клиентов); для современных клиентов возвращает нативный протокол Nukkit-MOT (по умолчанию `113`). |
| `String getClientVersionLabel(Player player)` | Метка версии MCPE (например, `0.14.3`) для legacy-клиентов; имя `GameVersion` для современных клиентов. |
| `Collection<LegacySessionState> getLegacySessions()` | Коллекция активных legacy-сессий. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Снимок метрик производительности моста. |

## 5. `LegacySessionState` (legacy-сессия)

| Метод | Описание |
|---|---|
| `int getRawProtocol()` | Исходный протокол, переданный клиентом. |
| `LegacyProtocol getProtocol()` | Соответствующая запись `LegacyProtocol`. |
| `String getUsername()` | Имя пользователя игрока. |
| `String getRemoteAddress()` | Удалённый адрес клиента. |
| `long getClientId()` | ClientId из legacy-авторизации. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Данные скина и модель (slim/классическая). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityId, известные мосту. |
| `boolean isBypassedResourcePacks()` | Обошла ли сессия проверку resource packs. |
| `long getConnectedAtMillis()` | Время подключения. |

## 6. `LegacyProtocol` и метрики

- `LegacyProtocol` перечисляет все поддерживаемые протоколы — от `17` (`0.9.0`) до `113` (`1.1.0 – 1.1.7`) — с методами `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` и статическим помощником `resolve(int)`. Константа `CANONICAL_NUKKIT_PROTOCOL` (`113`) отмечает границу между legacy и современными клиентами.
- `PerformanceMetrics.Snapshot` предоставляет `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Пример использования

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM отсутствует

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // например, 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " зашёл с MCPE " + version
                + " (протокол " + protocol + ")");
    }
}
```
