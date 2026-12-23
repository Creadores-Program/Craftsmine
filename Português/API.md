# CraftsmineNKM — Documentação da API

A API pública do **CraftsmineNKM** permite que outros plugins do **Nukkit-MOT** consultem o protocolo original real (17–113) de cada jogador conectado, sua versão de cliente, as sessões legadas ativas e as métricas de desempenho da ponte.

Classe: `org.CreadoresProgram.Craftsmine.api.CraftsmineAPI`

## 1. Adicionar a dependência no seu plugin.yml

O Nukkit-MOT carrega os plugins declarados como dependência **antes** do seu. Adicione no `plugin.yml` do seu plugin:

```yaml
name: MeuPlugin
main: com.example.MeuPlugin
version: "1.0.0"
api: ["1.0.0"]

# Dependência dura: seu plugin NÃO é ativado se o CraftsmineNKM não estiver instalado.
depend: [CraftsmineNKM]

# Alternativa — dependência flexível (soft): o CraftsmineNKM é carregado antes
# se estiver presente, mas seu plugin também funciona sem ele.
# softdepend: [CraftsmineNKM]
```

- **`depend`:** use se o seu plugin não faz sentido sem a ponte multiversão do CraftsmineNKM.
- **`softdepend`:** use se a integração é opcional; sempre verifique a disponibilidade da API antes de usá-la.

Nota: o CraftsmineNKM é declarado com `load: STARTUP` em seu `plugin.yml`, de modo que sua API já está pronta quando os plugins normais (`POSTWORLD`) são carregados.

## 2. Obter a instância

```java
CraftsmineAPI api = CraftsmineAPI.getInstance();
if (api == null) {
    // CraftsmineNKM não está habilitado (caso softdepend)
    return;
}
```

A instância é criada quando o CraftsmineNKM é habilitado e liberada quando ele é desabilitado; não a guarde em campos estáticos de longa vida.

### Acesso seguro com softdepend (sem dependência em tempo de compilação)

```java
Plugin nkm = getServer().getPluginManager().getPlugin("CraftsmineNKM");
if (nkm != null && nkm.isEnabled()) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    // usar a API
}
```

## 3. Dependência no Maven (compilação)

Instale o jar compilado no seu repositório local e inclua-o com escopo `provided` (o servidor já o fornece em tempo de execução):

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

| Método | Descrição |
|---|---|
| `static CraftsmineAPI getInstance()` | Retorna a instância ativa da API (`null` se o plugin não estiver habilitado). |
| `boolean isLegacyClient(Player player)` | `true` se o jogador entrou pela ponte legada (protocolo original `< 113`). |
| `int getEffectiveProtocol(Player player)` | Protocolo original real do jogador (`17–112` para clientes legados); para clientes modernos retorna o protocolo nativo do Nukkit-MOT (`113` por padrão). |
| `String getClientVersionLabel(Player player)` | Rótulo da versão MCPE (ex. `0.14.3`) para clientes legados; nome do `GameVersion` para clientes modernos. |
| `Collection<LegacySessionState> getLegacySessions()` | Coleção de sessões legadas ativas. |
| `PerformanceMetrics.Snapshot getMetricsSnapshot()` | Instantâneo das métricas de desempenho da ponte. |

## 5. `LegacySessionState` (sessão legada)

| Método | Descrição |
|---|---|
| `int getRawProtocol()` | Protocolo bruto reportado pelo cliente. |
| `LegacyProtocol getProtocol()` | Entrada de `LegacyProtocol` correspondente. |
| `String getUsername()` | Nome de usuário do jogador. |
| `String getRemoteAddress()` | Endereço remoto do cliente. |
| `long getClientId()` | ClientId do login legado. |
| `byte[] getSkinData()` / `boolean isSlimSkin()` | Dados de skin e modelo (slim/clássico). |
| `long getPlayerEntityId()` / `long getVehicleEntityId()` | EntityIds conhecidos pela ponte. |
| `boolean isBypassedResourcePacks()` | Se a sessão ignorou a validação de resource packs. |
| `long getConnectedAtMillis()` | Marcação de tempo da conexão. |

## 6. `LegacyProtocol` e métricas

- `LegacyProtocol` enumera todos os protocolos suportados, do `17` (`0.9.0`) ao `113` (`1.1.0 – 1.1.7`), com `getProtocol()`, `getMcVersion()`, `getRakNetVersion()`, `getFamily()` e o helper estático `resolve(int)`. A constante `CANONICAL_NUKKIT_PROTOCOL` (`113`) marca o limite entre clientes legados e modernos.
- `PerformanceMetrics.Snapshot` expõe `uptimeMillis`, `activeLegacySessions`, `totalLegacyConnections`, `inboundPacketsTranslated`, `outboundPacketsTranslated`, `chunksConverted`, `droppedPackets`, `modernBypassedSessions`, `averageTranslationMicros` (+ `formatSummary()`).

## 7. Exemplo de uso

```java
@EventHandler
public void onJoin(PlayerJoinEvent event) {
    CraftsmineAPI api = CraftsmineAPI.getInstance();
    if (api == null) return; // CraftsmineNKM não presente

    Player player = event.getPlayer();
    if (api.isLegacyClient(player)) {
        int protocol = api.getEffectiveProtocol(player);    // ex. 84
        String version = api.getClientVersionLabel(player); // "0.15.10"
        getLogger().info(player.getName() + " entrou com MCPE " + version
                + " (protocolo " + protocol + ")");
    }
}
```
