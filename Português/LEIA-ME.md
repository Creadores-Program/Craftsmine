# CraftsMineNKM (Beta)

> *Anteriormente conhecido como **Barrel CraftsMine***

Plugin nativo de tradução de protocolos para **Nukkit-MOT** que estende a compatibilidade do servidor do **Protocolo 113 (MCPE 1.1.0)** até o **Protocolo 41 (MCPE 0.14.0)** (`41–70` para `0.14.x` e `80–112` para `0.15.x–1.1.0`), permitindo que clientes clássicos do Minecraft Pocket Edition joguem junto às versões modernas sem proxies externos e com zero sobrecarga para clientes nativos (`>= 1.1.0`).

---

## História e Arquitetura

Originalmente concebido como um proxy independente (**Barrel CraftsMine**), o projeto evoluiu para uma **arquitetura 100% nativa como plugin para Nukkit-MOT**. Ao rodar diretamente sobre a pilha de rede e o motor de mundo do servidor, elimina a dupla serialização do RakNet, reduz a latência e garante sessões estáveis, ideais para lobbies, minigames (TNT Run, TNT Tag, Parkour) e servidores multiversão.

### Créditos e Referências Técnicas
* **Desenvolvimento e Arquitetura:** Creadores Program (Trollhunters501) com assistência em engenharia de protocolos e depuração do **Google Gemini** e **Google AI Studio**, além de assistência em análise de código, patches cirúrgicos e compilação da **[Z.ai](https://z.ai/)**.
* **Engenharia Reversa e Referência de Protocolo:** Baseado na estrutura de pacotes, NBT, inventários e mapeamentos de rede do **[Nukkit-Retro](https://github.com/MemoriesOfTime/Nukkit-Retro)** (MCPE `0.14.x`), **[Multiversion API](https://github.com/VeoZaxOfficial/Multiversion-API-0.14.x-0.15.10-1.1.x-VeoZax-API-Build-2.0)** e **[MySoft-0.15.x-1.21.x](https://github.com/Dr1xyDev/MySoft-0.15.x-1.21.x)**, sobre o núcleo do **[Nukkit-MOT](https://github.com/MemoriesOfTime/Nukkit-MOT)** (Protocolo `113`).

---

## Protocolos Suportados (41 – 113+)

| Protocolo | Versão MCPE | RakNet | Estratégia de Tradução |
|-----------|-------------|--------|------------------------|
| `41 - 70` | `0.14.0` – `0.14.3` | `v6` | Serialização NBT/slots do `0.14.x`, `windowId`/tipos de contêiner, filtragem dinâmica de itens/entidades (`0.15+`), extensão de pistão para tábuas de madeira |
| `80 - 84` | `0.15.0` – `0.15.10` | `v7` | Codificação fixa (BE/LE), sem VarInts, chunks de 128 colunas, bypass de ResourcePacks, ajuste de contêineres (ex. suporte de poções/destiladora) e remapeamento de blocos/biomas legados |
| `90 - 91` | `0.15.90` – `0.17.0` | `v8` | VarInts iniciais, IDs `PacketsIds91`, ordenação clássica de chunks e biomas ARGB |
| `92 - 101` | `1.0.0` – `1.0.4.0` | `v8` | SubChunks XZY, IDs `PacketsIds100`, `BatchPacket` com prefixo `0x06` |
| `102 - 107` | `1.0.4` – `1.0.9` | `v8` | IDs `PacketsIds102` / `PacketsIds105`, `LoginPacket` comprimido |
| `110 - 112` | `1.1.0.0` – `1.1.0.9` | `v8` | IDs `PacketsIds110`, adaptação de `MovePlayerPacket` (`ridingEid`) |
| `113+` | `1.1.0` – `1.26.x` | `v8-v11` | **Nativo do Nukkit-MOT** (passthrough automático sem impacto no desempenho) |

---

## Principais Recursos

* **Ponte Direta em Tempo Real:** Intercepta e traduz pacotes de entrada e saída exclusivamente para jogadores conectados a partir de versões legadas (`< 113`), mantendo o tráfego dos jogadores modernos intacto.
* **Filtros Dinâmicos Sem Inflar a RAM:** Substitui listas estáticas de inventário criativo para economizar memória RAM e permitir itens válidos do servidor, filtrando apenas itens, variantes, ovos geradores ou spawners posteriores ao `0.14.x` (como coleiras/laços, observadores, flechas com efeito, cavalos/burros/mulas e armaduras de cavalo, husks/strays, etiquetas, bolas de fogo ou varas com cenoura).
* **Inventários e Contêineres Estabilizados:** Tradução de NBT de itens, `windowId` e slots para inventário criativo, bigornas, baús simples/duplos, baús com armadilha, funis e suportes de poções.
* **Adaptação de Chunks e Mundo:** Conversão automática de subchunks modernos para o formato plano de blocos e biomas suportado pelo MCPE `0.14.x`–`0.15.x`, remapeando IDs incompatíveis (incluindo extensão de pistão para tábuas de madeira no `0.14.x`) para evitar travamentos no cliente.
* **Configuração Centralizada:** Controle total sobre o comportamento da ponte, diagnóstico de pacotes e opções de compatibilidade pelo `config.yml`.

---

## Instalação

1. Baixe ou compile o arquivo `.jar` do plugin.
2. Coloque o `CraftsmineNKM-1.0.0.jar` dentro da pasta `plugins/` do seu servidor **Nukkit-MOT**.
3. Inicie ou reinicie o servidor para gerar o arquivo `plugins/CraftsmineNKM/config.yml`.
4. Certifique-se de que verificações estritas de versão/Xbox Live estejam desativadas ou ajustadas no `server.properties` caso queira permitir acesso livre a clientes clássicos `0.14.x`–`0.15.x`.

---

## Compilando a partir do Código-Fonte

Requer **Java (JDK 17+)** e **Apache Maven**:

'''bash
mvn clean package
'''

O artefato compilado será gerado em:

'''
target/CraftsmineNKM-1.0.0.jar
'''

# Status do Projeto e Notas
- Otimizado principalmente para MCPE `0.14.x` e `0.15.10` (Protocolo `84`) em ambientes de minigames e mundos Overworld.
- Recomenda-se restringir o acesso a dimensões modernas (como o Nether atualizado) ou usar regras de renascimento rápido ([Fast Respawn](https://cloudburstmc.org/resources/fastrespawn.261/)) para garantir máxima estabilidade em dispositivos com poucos recursos.

## Recursos que Causam Crash (Conhecidos)
- Criar um mapa no `0.15.x` (possível falha upstream no `Nukkit-MOT`).
- Dimensões fora da dimensão principal (End, Nether).

## Bugs e Recursos Faltantes
- **No `0.15.x`:** Vida e fome não sincronizam corretamente.
- **No `0.14.x`:** A animação de dano em si mesmo não é exibida para o jogador local ao sofrer dano (funciona em outros jogadores), o movimento falha ocasionalmente ao entrar (`1/2` vezes) e em casos muito raros (`~1/300`) jogadores desaparecem.
