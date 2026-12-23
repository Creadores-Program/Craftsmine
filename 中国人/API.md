# CraftsmineNKM — API 文档

**CraftsmineNKM** 的公开 API 允许其他 **Nukkit-MOT** 插件查询每位在线玩家真实的原始协议号（17–113）、客户端版本、活跃的旧版会话以及桥接的性能指标。

类：`org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. 在你的 plugin.yml 中添加依赖

Nukkit-MOT 会**先于**你的插件加载声明为依赖的插件。在你的插件 `plugin.yml` 中添加：

```yaml
name: MyPlugin
main: com.example.MyPlugin
version: "1.0.0"
api: ["1.0.0"]

# 硬依赖：如果未安装 CraftsmineNKM，你的插件不会被启用。
depend: [CraftsmineNKM]

# 或者 — 软依赖（softdepend）：若 CraftsmineNKM 存在则先加载它，
# 但你的插件在没有它时也能正常运行。
# softdepend: [CraftsmineNKM]
```

- **`depend`：** 如果你的插件离开 CraftsmineNKM 的多版本桥接就没有意义，请使用它。
- **`softdepend`：** 如果集成是可选的，请使用它；使用前务必检查 API 是否可用。

注意：CraftsmineNKM 在其 `plugin.yml` 中声明了 `load: STARTUP`，因此在普通插件（`POSTWORLD`）加载之前，其 API 已经就绪。

## 2. 获取实例

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM 未启用（softdepend 的情况）
    return;
}
```

实例在 CraftsmineNKM 启用时创建、在禁用时释放；不要将其保存在长期存活的静态字段中。

### softdepend 下的安全访问（无需编译期依赖）

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // 使用 API
}
```

## 3. Maven 依赖（编译用）

将编译好的 jar 安装到本地仓库，并以 `provided` 作用域引入（运行时由服务器提供）：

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

## 4. CraftsmineAPI 方法

| 方法 | 说明 |
|---|---|
| `static CraftsmineAPI getInstance()` | 返回 API 的活跃实例（插件未启用时为 `null`）。 |
| `boolean isLegacyClient(Player player)` | 玩家通过旧版桥接进入（原始协议 `< 113`）时返回 `true`。 |
| `int getEffectiveProtocol(Player player)` | 玩家真实的原始协议号（旧版客户端为 `17–112`）；对现代客户端返回 Nukkit-MOT 原生协议号（默认 `113`）。 |
| `String getClientVersionLabel(Player player)` | 旧版客户端的 MCPE 版本标签（如 `0.14.3`）；现代客户端返回 `GameVersion` 名称。 |
| `Collection<LegacySessionState> getLegacySessions()` | 活跃旧版会话的集合。 |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | 桥接性能指标的快照。 |

## 5. `LegacySessionState`（旧版会话）

| 方法 | 说明 |
|---|---|
| `int getRawProtocol()` | 客户端上报的原始协议号。 |
| `LegacyProtocol getProtocol()` | 对应的 `LegacyProtocol` 枚举项。 |
| `String getUsername()` | 玩家用户名。 |
| `String getRemoteAddress()` | 客户端远程地址。 |
| `long getClientId()` | 旧版登录中的 ClientId。 |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | 皮肤数据与模型（slim/经典）。 |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | 桥接已知的 EntityId。 |
| `boolean isBypassedResourcePacks()` | 该会话是否跳过了资源包验证。 |
| `long getConnectedAtMillis()` | 连接时间戳。 |

## 6. `LegacyProtocol` 与指标

- `LegacyProtocol` 枚举了所有支持的协议，从 `17`（`0.9.0`）到 `113`（`1.1.0 – 1.1.7`），提供 `getProtocol()`、`getMcVersion()`、`getRakNetVersion()`、`getFamily()` 以及静态辅助方法 `resolve(int)`。常量 `CANONICAL_NUKKIT_PROTOCOL`（`113`）是旧版与现代客户端的分界线。
- `PerformanceMetrics.Snapshot` 暴露 `uptimeMillis`、`activeLegacySessions`、`totalLegacyConnections`、`inboundPacketsTranslated`、`outboundPacketsTranslated`、`chunksConverted`、`droppedPackets`、`modernBypassedSessions`、`averageTranslationMicros`（另有 `formatSummary()`）。

## 7. 使用示例

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // 未安装 CraftsmineNKM

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // 例如 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " 使用 MCPE " + version
                + "（协议 " + protocol + "）加入了服务器");
    }
}
```
