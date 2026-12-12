# Compatibilidade com Sodium, Iris, Distant Horizons e Voxy

> Levantamento de 07/12/2026, para o Minecraft 26.3 (Fabric). Cada afirmação traz uma etiqueta:
> **[medido]** quando saiu de uma execução do jogo (teste automático com capturas de tela e log),
> **[código]** quando foi lida no bytecode dos jars publicados no Modrinth (`javap`), e
> **[inferido]** quando é uma explicação ou previsão que não foi testada diretamente.

## Situação depois das correções

As recomendações 1 do Iris e 1 e 2 do DH foram implementadas, assim como a liberação da malha quando o
`prepare` para de ser chamado (ver "Outras observações"). Medido de novo **[medido]**, com o mesmo teste:

- **Iris 1.12.3 + Sodium 0.9.4 + Miniature 2.19:** o Nimbus fica desativado enquanto o pack está em uso
  (`IrisCompat`). Nenhuma malha é construída (`mesh=none`, `buildMs=-1`), o aviso
  `Skipping TRANSLUCENT draw` some do log e o pack desenha as nuvens vanilla. A tela de configurações mostra
  "Desativado enquanto um shader pack estiver em uso".
- **Distant Horizons 3.4.0, sem religar "Nuvens" à mão:** a opção continua `FANCY` (o mixin
  `DistantHorizonsCloudsMixin` cancela `disableVanillaClouds`, e a mensagem "Disabling vanilla clouds" não
  aparece mais). As nuvens do Nimbus aparecem, com 694 a 787 mil faces, e as nuvens cinzas do DH somem
  (`DistantHorizonsCompat` usa `cloudRenderingEnabled().setValue(false, "nimbusclouds")`). O
  `config/DistantHorizons.toml` continua com `enableCloudRendering = true`: o valor da API não é salvo.
- Continua em aberto: o terreno distante do DH cobre as nuvens quando visto de cima (recomendação 3 do DH) e
  o alcance das nuvens (recomendação 4).

- **Shader packs, desde a versão seguinte à 0.1.0:** a recomendação 3 virou outra solução. O Nimbus não tenta
  mais passar pelo Iris. Ele desenha depois que o pack termina o quadro (início de `GameRenderer.render3dHud`,
  quando o passe final do pack já rodou e a profundidade do mundo e a projeção ainda estão lá), no alvo
  principal, com teste de profundidade. Quando o pack força as nuvens para `OFF`, o próprio Nimbus prepara a
  malha nesse ponto, usando a opção de nuvens do jogador (`options.cloudStatus()`), não a efetiva.
  **[medido]** com Iris 1.12.3 + Sodium 0.9.4: Miniature 2.19 e MakeUp Ultra Fast 9.6b mostram as nuvens do
  Nimbus, e um pilar de pedra entre a câmera e as nuvens as esconde corretamente. O log não tem mais o aviso
  `Skipping TRANSLUCENT draw`. Limites: as nuvens não recebem a iluminação, a neblina nem o tonemapping do pack,
  e packs com nuvens próprias continuam desenhando as deles. Complementary, BSL, Bliss, Solas e Photon ainda
  não foram testados.
- **Complementary Reimagined/Unbound r5.9.3 e Solas 3.9 (Iris 1.12.3 + Sodium 0.9.4), teste
  `NIMBUS_FOCUS=iris`:**
  - **[medido]** O `render3dHud` roda depois que o `LevelRenderer` tirou a rotação da câmera da pilha
    model-view. As nuvens eram desenhadas sem ela: giravam junto com a tela, como a mão, e os setores
    escolhidos pelo recorte da visão (que usa a câmera certa) apareciam como retângulos recortados no céu.
    Agora a rotação é empilhada de novo só para esse desenho.
  - **[medido]** Quando o pack desliga as nuvens do jogo, o Nimbus se prepara no `render3dHud`. Essa
    preparação deixava marcado "já preparado" para o quadro seguinte, que então pulava a preparação. A
    sombra aparecia em quadros alternados (piscava) e as nuvens andavam a meia taxa. Corrigido; três quadros
    seguidos agora diferem em menos de 1 nível de 255.
  - **[medido]** Cores: o pack pinta o próprio céu, e as nuvens ficavam azul-acinzentadas sob o pôr do sol
    quente do Complementary e o rosa do Solas. O `SkyProbe` lê o céu da imagem pronta do pack, em duas
    passadas minúsculas sobre uma grade de 16×9 da tela. As pipelines `PACK_SKY` das nuvens e da chuva
    usam essa leitura para o tom da sombra, o brilho do pôr do sol, a névoa da distância e o brilho em volta
    do sol.
  - **[medido]** As sombras no chão e a névoa volumétrica são desenhadas sobre a imagem pronta do pack, com a
    mesma profundidade. Desligue as sombras de nuvem do próprio pack (`VC_SHADOWS` no Solas; no
    Complementary `CLOUD_SHADOWS` já vem desligada).
  - **[inferido]** O que falta só sai com as nuvens dentro do pipeline do pack, antes dos passes `composite`.
    Ali o bloom, o TAA e os raios de luz do pack também tratariam as nuvens como parte do mundo. Sem isso o
    pack faz o bloom do sol mesmo com o sol coberto. O problema é que cada pack guarda as cores num formato
    próprio (HDR linear, codificações diferentes), e a solução depende de detalhes internos do Iris.

- **LODs do Voxy e do DH com shader pack:** com um pack, o Voxy e o DH desenham o terreno distante nos
  buffers do pack, cada um com uma profundidade própria. As nuvens desenhadas sobre o quadro pronto
  achavam que ali era céu e cobriam esse terreno. Agora `LodDepthMerge` leva essa profundidade da
  projeção do Voxy ou do DH para a do jogo e grava na profundidade do jogo, antes das sombras, das nuvens
  e da névoa:
  - Voxy: a profundidade fica numa textura GL do Voxy (`vxDepthTexOpaque`), copiada com
    `glCopyImageSubData` (mesmo formato, D24S8).
  - DH: a profundidade é a textura do próprio Iris (`DHCompatInternal.getDepthTexture(true)`, projeção
    `DHCompat.getProjection()`, Iris 1.12 ou mais novo).
  - **[medido]** DH 3.4.0 + Iris 1.12.3 + Complementary, cena `horizon` de `NIMBUS_FOCUS=iris`: antes,
    as nuvens cobriam o topo de um morro do DH; agora o morro aparece inteiro, igual à captura sem nuvens.
  - **[medido]** Voxy 0.2.20 + Iris 1.11.7 (`-PirisJar=`) + Complementary: a junção roda sem erro e as
    imagens não mudam.
  - **[não medido]** a oclusão por LODs reais do Voxy (no teste ele não tinha terreno além do alcance) e
    o Sprez Far View com pack.

- **Cores com shader pack (Complementary):**
  - **[medido]** As nuvens perto do sol tomavam o brilho que o pack desenha em volta dele, mesmo com o sol
    coberto: no pôr do sol, o sol parecia atravessar as nuvens. Agora esse brilho é multiplicado pela
    parte do sol que se vê através das nuvens próximas (`SunSeen`).
  - **[medido]** As partes sombreadas das nuvens e da chuva tomavam 80 % do tom do céu do pack (azul forte,
    lilás ao entardecer) e ficavam azuladas e sem contraste. Agora tomam 50 %, já misturado com branco.
  - **[inferido]** A chuva distante se dissolvia na cor do céu atrás dela. Sobre o terreno distante (DH,
    Voxy) isso virava manchas claras. Com o pack ela agora fica transparente com a distância, sem mudar de
    cor.

Para repetir: `./gradlew runClient -Pcompat=sodium,iris,dh` monta o jogo com esses mods (versões em
`gradle.properties`).

## Resumo (antes das correções)

| Mod | Versão testada (Modrinth, 26.3 Fabric) | Trava? | As nuvens do Nimbus aparecem? | Situação |
|---|---|---|---|---|
| Sodium | `mc26.3-0.9.4-fabric` | não | sim, iguais às do vanilla | compatível, nada a fazer |
| Iris sem shader pack | `1.12.3+26.3-fabric` (+ Sodium 0.9.4) | não | sim, iguais às do vanilla | compatível |
| Iris + Miniature 2.19 (MIT) | idem | não | **não**: o Iris pula o desenho | problema: nuvens somem e o mesher continua gastando CPU |
| Iris + MakeUp Ultra Fast 9.6b (LGPL) | idem | não | não: o pack desliga as nuvens (`clouds = off`) | esperado: o pack desenha as próprias nuvens |
| Distant Horizons | `3.4.0-26.3` | não | **não**: o DH desliga a opção "Nuvens" do vanilla | problema |
| Distant Horizons, com "Nuvens" religadas | idem | não | só quando o fundo é céu; **somem quando há terreno LOD atrás**; nuvens do DH aparecem junto | problema |
| Voxy | `0.2.20-beta` + Sodium `0.9.2` | não | sim; as LODs aparecem pelos buracos entre as nuvens | compatível no que foi possível testar |
| Voxy + Sodium 0.9.3 | `0.2.20-beta` + Sodium `0.9.3` | **sim**, ao entrar no mundo | — | defeito do Voxy com esse Sodium, não do Nimbus |

Todos os quatro mods existem para 26.3 no Modrinth. Restrições de versão que valem para quem monta um
modpack **[código]** (`fabric.mod.json` de cada jar):

- O Iris 1.12.3 exige Sodium `>=0.9.3` e se declara incompatível com DH `<=3.3.4`.
- O Sodium 0.9.3 e 0.9.4 se declaram incompatíveis com Iris `<=1.12.0`.
- O Voxy 0.2.20-beta exige Sodium `=0.9.2` ou `0.9.3` e se declara incompatível com Iris `>=1.12`. Como o
  Sodium 0.9.2/0.9.3 rejeita Iris `<=1.12.0`, **hoje não existe combinação válida de Voxy + Iris no 26.3**.
- O DH 3.4.0 se declara incompatível com Iris `<1.11.99`.

## Como foi medido

- Cópia do projeto (estado de trabalho de 07/12, com as mudanças ainda não commitadas da fase de terreno)
  fora deste checkout. No `build.gradle` da cópia, os mods entraram como `runtimeOnly` vindos só do maven do
  Modrinth (`maven.modrinth:sodium:mc26.3-0.9.4-fabric`, `maven.modrinth:iris:1.12.3+26.3-fabric`,
  `maven.modrinth:distanthorizons:3.4.0-26.3`, `maven.modrinth:voxy:0.2.20-beta`).
- Um teste de cliente próprio (`CompatTest`, só na cópia), mais curto que o `CloudScreenshotTest`: mundo normal
  (preset padrão, semente fixa `nimbus-compat`), espectador, sem avanço do tempo, céu limpo, "Nuvens" em
  Detalhadas, distância de renderização 8 (ou 20 → 6 nas execuções com "aquecimento" para as LODs), 7 a 9
  capturas: abaixo, acima, pôr do sol, no nível das nuvens, horizonte por baixo e por cima, e duas olhando
  para baixo através das nuvens até o terreno distante. Cada captura imprime no log o estado do renderizador
  (`debugState()`), a opção de nuvens efetiva e `IrisApi.isShaderPackInUse()`.
- O diretório `build/run/clientGameTest` é apagado a cada execução, então o shader pack foi copiado para
  `shaderpacks/` e ativado pelo próprio teste (`Iris.getIrisConfig().setShaderPackName(...)` + `Iris.reload()`).
- "Transparência aprimorada" (OIT) estava **desligada** em todas as execuções (padrão do teste), então só o
  caminho `render(...)` foi exercitado; o caminho `renderOit(...)` não foi testado com estes mods.
- Máquina: Ryzen 7 5700X, RTX 3060, driver NVIDIA 620.85, Linux.
- Comparação de imagens com `magick compare -metric RMSE` contra a execução sem mods equivalente.

### Números do log **[medido]**

Faces da malha (`faces=`) e tempo da última reconstrução no worker (`buildMs=`), nas 7 capturas comuns:

| Execução | faces | buildMs |
|---|---|---|
| sem mods (rd 8) | 723 095 – 786 118 | 110 – 146 |
| + Sodium | idênticas | 113 – 177 |
| + Sodium + Iris, sem pack | idênticas | 121 – 194 |
| + Sodium + Iris + Miniature | idênticas (a malha é construída, mas não aparece) | 118 – 155 |
| + Sodium + Iris + MakeUp | 0 (o renderizador nem é chamado) | — |
| + DH, opção do DH ativa | 0 (nuvens desligadas pelo DH) | uma reconstrução de 567 ms antes de desligar |
| + DH, "Nuvens" religadas | idênticas | 135 – 361 (a primeira, com o DH gerando LODs) |
| sem mods, aquecimento rd 20 → 6 | 750 160 – 802 592 | 116 – 140 |
| + DH, aquecimento, "Nuvens" religadas | idênticas | 123 – 207 |
| + Voxy (Sodium 0.9.2), aquecimento | idênticas | 113 – 131 |

Diferença de imagem (RMSE normalizado) contra a execução sem mods: Sodium 0,3 % a 2,2 %; Iris sem pack
0,3 % a 1,9 %; Voxy 0,5 % a 1,7 % nas capturas só de nuvens (8 % e 14 % nas duas em que as LODs do Voxy
aparecem); DH 10 % a 49 %. Variações de 1 a 2 % vêm de pequenas diferenças de tempo entre execuções.

## Sodium

**[código]** O Sodium 0.9.4 ainda tem um mixin de nuvens
(`net.caffeinemc.mods.sodium.mixin.features.render.world.clouds.CloudRendererMixin`), mas ele só faz
`@Overwrite` de `CloudRenderer.buildMesh(...)` (geração da malha vanilla) e não injeta em `prepare`, `render`
nem `renderOit`. O `CloudRendererMixin` do Nimbus cancela `prepare(...)` no `HEAD` quando está ativo, então
o `buildMesh` do Sodium nunca roda enquanto o Nimbus desenha; com o Nimbus desligado, o vanilla volta com a
malha otimizada do Sodium. Não há conflito de alvo nem de prioridade.

**[medido]** Nenhum erro de mixin, mesmas contagens de faces, capturas praticamente iguais às sem mods.

**Recomendação:** nada a mudar. Vale acrescentar uma execução do teste automático com Sodium sempre que
subir a versão do Minecraft, porque o Sodium já substituiu o renderizador de nuvens inteiro em versões
antigas e pode voltar a mexer nesses métodos.

## Iris

### O que acontece

- **[medido]** Sem shader pack, nada muda.
- **[medido]** Com um pack que não desliga nuvens (Miniature 2.19), as nuvens do Nimbus **somem** e o log
  mostra uma vez:
  `(Iris) Skipping TRANSLUCENT draw: no Iris shader mapping for pipeline nimbusclouds:pipeline/volumetric_clouds`.
  O jogo não trava, mas o mesher continua rodando (mesmas ~720 a 790 mil faces, 118 a 155 ms por
  reconstrução, ~6 MB enviados à GPU por reconstrução) sem nada aparecer.
- **[código]** O Iris troca o programa de cada `RenderPipeline` por um programa do pack por meio de um mapa
  fixo (`net.irisshaders.iris.pipeline.IrisPipelines`). Pipelines que não estão no mapa não têm programa
  equivalente e o desenho é descartado (`WorldRenderPass.overridePipeline` devolve `null`).
- **[medido]** Com um pack que tem `clouds = off` no `shaders.properties` (MakeUp Ultra Fast com nuvens
  volumétricas, o padrão), o Iris força a opção de nuvens para `OFF`
  (`MixinOptions_CloudsOverride` **[código]**), o vanilla deixa de chamar o `CloudRenderer` e o Nimbus não
  constrói nada (`faces=0`). Aparecem as nuvens do próprio pack. Esse comportamento é o certo.
- **[medido]** Tentar mapear a pipeline pela API pública,
  `IrisApi.getInstance().assignPipeline(NimbusPipelines.CLOUDS, IrisProgram.CLOUDS)`, faz o Iris aceitar
  ("Found *decent* program match ... CLOUDS"), mas desenha **lixo**: faixas e quadrados espalhados pelo céu,
  pontos magenta. **[código]** O programa `CLOUDS` do Iris injeta no vertex shader o decodificador das faces
  do vanilla (`iris_cloudsMain`: 3 bytes por face, `index = (gl_VertexID / 4) * 3`, e o bloco
  `CloudInfo` do vanilla com `CloudOffset`/`CellSize` em `vec3`) no lugar do nosso. O formato do Nimbus
  (8 bytes por face, UBO de 8 `vec4`) é incompatível com isso.

### Recomendações

1. **Desligar o Nimbus enquanto um shader pack estiver em uso** e devolver as nuvens ao vanilla, que o Iris
   e o pack sabem desenhar (ou desligar). Em
   `src/client/java/dev/nimbusclouds/client/render/NimbusCloudRenderer.java`, método `active()`:

   ```java
   public static boolean active() {
       return NimbusConfig.get().enabled && !INSTANCE.failed && !IrisCompat.shaderPackInUse();
   }
   ```

   com uma classe nova `src/client/java/dev/nimbusclouds/client/compat/IrisCompat.java` que só toca no Iris
   se ele estiver carregado (`FabricLoader.getInstance().isModLoaded("iris")`) e chama
   `net.irisshaders.iris.api.v0.IrisApi.getInstance().isShaderPackInUse()`. A dependência pode ser
   `compileOnly "maven.modrinth:iris:1.12.3+26.3-fabric"` no `build.gradle`, ou reflexão, para não exigir o
   jar na compilação. A chamada é barata; dá para fazer uma vez por quadro dentro do `prepare`.
   Ao trocar de estado (pack ligado/desligado), chamar `markForRebuild()` e, ao desligar, liberar os buffers
   (`close()`), para não guardar ~6 MB de malha que não será desenhada.
   Também vale uma linha no README e na tela de configuração ("Desativado enquanto um shader pack estiver
   em uso"), porque hoje o usuário só vê as nuvens sumirem.
2. **Não usar `IrisApi.assignPipeline(..., IrisProgram.CLOUDS)`** com a pipeline atual (resultado medido
   acima).
3. **A estudar [inferido]:** para ter nuvens do Nimbus com shaders, seria preciso um segundo caminho de
   desenho com um vertex buffer comum (posição, cor e normal por vértice, sem `CloudFaces`) e uma pipeline
   atribuída a um programa genérico do Iris (`IrisProgram.TRANSLUCENT` ou `BASIC`), aceitando que a
   iluminação será a do pack. Não foi testado; o custo de memória triplica (4 vértices de ~16 bytes por
   face em vez de 8 bytes).

## Distant Horizons

### O que acontece

- **[medido]** No primeiro quadro com LODs o DH registra
  `Disabling vanilla clouds... This is done to prevent vanilla clouds from rendering on top of Distant Horizons LODs.`
  e muda a opção "Nuvens" do jogador para `OFF`. **[código]** Isso vem da opção do DH
  `overrideVanillaGraphicsSettings` (padrão `true`), que chama
  `com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftClientWrapper.disableVanillaClouds()` uma
  vez por sessão. Como o Nimbus depende de o vanilla chamar o `CloudRenderer`, **as nuvens do Nimbus somem**
  e no lugar aparecem as nuvens do próprio DH (caixas cinzas planas em várias alturas; opções
  `enableCloudRendering` e `enableMultiLayerClouds`, ambas com padrão `true`).
- **[medido]** Religando "Nuvens" depois disso (o teste faz isso antes de cada captura, como um jogador faria):
  - olhando para cima, as nuvens do Nimbus aparecem normalmente, **junto** com as nuvens cinzas do DH
    (nuvens duplicadas, as do DH na frente);
  - olhando para baixo de cima das nuvens (y = 420), **as nuvens do Nimbus não aparecem**: só o terreno LOD,
    inclusive na faixa perto do horizonte, onde o DH pinta as LODs distantes com a cor da neblina dele. As
    mesmas posições sem DH mostram o deck de nuvens inteiro;
  - no nível das nuvens (y = 230), as nuvens próximas aparecem sobre o terreno LOD;
  - olhando o horizonte de baixo das nuvens, o deck do Nimbus termina antes do horizonte das LODs, deixando
    uma faixa de céu limpo entre os dois.
- **[inferido]** O DH desenha as LODs com projeção e buffer de profundidade próprios e depois as combina com a
  imagem do Minecraft. Pelo que se vê, essa combinação não respeita a profundidade das nuvens do Nimbus (que
  escrevem profundidade: `DepthStencilState.DEFAULT` = `GREATER_THAN_OR_EQUAL`, escrita ligada **[código]**),
  então qualquer pixel com LOD atrás de uma nuvem fica com a LOD. Onde não há LOD (céu), a nuvem sobrevive.
  O mecanismo exato não foi confirmado.
- **[código]** O DH desliga a neblina vanilla (`MixinFogRenderer` põe `environmentalStart/End` e
  `renderDistanceStart/End` em ~4·10¹⁴/4·10¹⁹), mas **não** mexe em `FogData.cloudEnd`. O esmaecimento do
  Nimbus (`min(FogCloudsEnd, SkyTint.w)` em `volumetric_clouds.vsh`) continua igual.
- **[código]** Distância das LODs do DH: `lodChunkRenderDistanceRadius`, padrão 256 chunks (4096 blocos;
  mínimo 32, máximo 4096 chunks).
  O Nimbus termina em `min(cloudRange·16, maxDistance)`, padrão 1280 blocos (`maxDistance` entre 256 e 4096,
  `CloudMesher.MAX_RADIUS = 640` células, 2560 blocos com células de 4).
- **[medido]** Com o DH gerando LODs em paralelo, as reconstruções do Nimbus ficam mais lentas (123 a 207 ms
  contra 116 a 140 ms; a primeira chegou a 361 e 567 ms). Não houve travadas nem erros do Nimbus. O único
  erro no log é do próprio DH (`SQLException: stmt pointer is closed` ao fechar o mundo).

### APIs do DH úteis **[código]** (`com.seibel.distanthorizons.api`, dentro do jar do Modrinth)

- `DhApi.Delayed.configs.graphics().genericRendering().cloudRenderingEnabled()`: um
  `IDhApiConfigValue<Boolean>` com `setValue`/`clearValue`, que guarda um valor "da API" por cima do
  configurado pelo usuário (`getApiValue`/`getTrueValue`).
- `DhApi.Delayed.configs.graphics().chunkRenderDistance()`: raio das LODs em chunks.
- `DhApi.Delayed.renderProxy`: `getDhDepthTextureBlazeWrapper()`, `getDepthRange()`, `getDepthDirection()`.
- Eventos por `DhApi.events.bind(...)`: `DhApiAfterDhInitEvent`, `DhApiBeforeRenderEvent`,
  `DhApiAfterRenderEvent`, `DhApiBeforeFogRenderEvent`.
- `DhApi.Delayed.customRenderObjectFactory` (`IDhApiCustomRenderObjectFactory`): objetos genéricos desenhados
  dentro do passo de LOD, com a profundidade do DH. É o que o próprio DH usa para as nuvens dele
  (`CloudRenderHandler`, grupo `"DistantHorizons:Clouds"`).

A opção `overrideVanillaGraphicsSettings` **não** está exposta na API.

### Recomendações

1. **Não deixar o DH desligar as nuvens enquanto o Nimbus estiver ativo.** Um mixin opcional, num arquivo de
   mixins separado (por exemplo `nimbusclouds.compat.mixins.json`, carregado só com o DH presente por um
   `IMixinConfigPlugin` ou com `@Pseudo` + `require = 0`):

   ```java
   @Pseudo
   @Mixin(targets = "com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftClientWrapper", remap = false)
   abstract class DistantHorizonsCloudsMixin {
       @Inject(method = "disableVanillaClouds", at = @At("HEAD"), cancellable = true, require = 0)
       private void nimbusclouds$keepClouds(CallbackInfo ci) {
           if (NimbusCloudRenderer.active()) ci.cancel();
       }
   }
   ```

   É um alvo interno do DH e pode mudar de nome; por isso `require = 0` e um aviso no log quando não
   aplicar. Alternativa sem mixin: detectar `CloudStatus.OFF` com o DH carregado e avisar o jogador.
2. **Desligar as nuvens do DH pela API** quando o Nimbus estiver ativo, para não haver duas camadas:
   num `DhApiAfterDhInitEvent`, `cloudRenderingEnabled().setValue(false)`; ao desligar o Nimbus,
   `clearValue()`. Acesso só com `isModLoaded("distanthorizons")`; dependência
   `compileOnly "maven.modrinth:distanthorizons:3.4.0-26.3"` ou reflexão.
3. **Corrigir a oclusão pelas LODs [inferido, precisa de protótipo].** Duas linhas possíveis:
   - desenhar as nuvens depois da combinação das LODs (por exemplo, num `DhApiAfterRenderEvent` ou num passo
     posterior do `LevelRenderer`), testando a profundidade contra o depth do Minecraft e contra a textura de
     profundidade do DH (`getDhDepthTextureBlazeWrapper()`, convertendo com `getDepthRange()`/
     `getDepthDirection()`), no `volumetric_clouds.fsh`;
   - ou mandar a parte distante das nuvens como objetos genéricos do DH (`customRenderObjectFactory`), que já
     são desenhados com a profundidade das LODs. Isso perde o shader próprio do Nimbus nessa faixa.
4. **Alcance:** com o DH presente, usar `chunkRenderDistance() * 16` como teto de `radiusBlocks` em
   `NimbusCloudRenderer.doPrepare` (hoje `Math.min(range * 16, config.maxDistance)`) e no esmaecimento
   (`SkyTint.w`), para o deck chegar mais perto do horizonte das LODs. **Cuidado com o custo [inferido]:** as
   faces crescem com o quadrado do raio (1280 blocos ≈ 0,78 milhão de faces, ~6 MB); 4096 blocos daria ~10×
   isso. Para ir além de ~1280–2560 blocos seria preciso uma malha mais grossa para longe (células de 8 ou 16
   blocos depois de certa distância) em `CloudMesher`.

## Voxy

### O que acontece

- **[medido]** Voxy 0.2.20-beta com Sodium 0.9.3 (versão que o Voxy aceita no `fabric.mod.json`) **trava ao
  entrar no mundo**: `Mixin transformation of net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer failed`
  (injeção `voxy$injectRender` do Voxy no Sodium). Não envolve o Nimbus. Com Sodium 0.9.2 funciona.
- **[medido]** Com Sodium 0.9.2, as nuvens aparecem iguais às sem mods (mesmas faces, RMSE ≤ 1,7 % nas
  capturas só de nuvens). Depois de carregar uma área com distância 20 e reduzir para 6, as LODs do Voxy
  aparecem pelos buracos entre as nuvens, e as bordas das nuvens ficam corretamente na frente delas. Nada
  parecido com o problema do DH.
- **[código]** O Voxy mexe na neblina (`MixinFogRenderer`: `environmentalStart/End = 1e8` quando o modo de
  neblina dele remove a neblina vanilla), mas não em `cloudEnd`. Não tem mixin em `CloudRenderer` nem nas
  opções de nuvens.
- **Limitação do teste:** o Voxy só cria LODs de chunks que o cliente já recebeu, então a área de LOD
  medida foi pequena (~320 blocos). A interação com LODs a mais de 1000 blocos, onde o Nimbus esmaece,
  não foi medida. O Voxy não expõe API pública para ler a distância de LOD.

### Recomendações

- Nada obrigatório. Documentar no README a combinação que funciona (Voxy 0.2.20-beta + Sodium 0.9.2) e que
  Voxy + Iris não tem combinação válida no 26.3 hoje.
- **[inferido]** Se o Voxy for usado com distâncias grandes, o mesmo ajuste de alcance da recomendação 4 do DH
  valeria, lendo o raio do `config/voxy-config.json` (`section_render_distance`), já que não há API.

## Outras observações

- **[medido]** Quando outro mod desliga as nuvens com uma reconstrução em andamento (caso do DH), o resultado
  dessa reconstrução fica parado em `pending` porque `prepare` deixa de ser chamado. Não causa erro, mas a
  malha e o futuro ficam na memória até as nuvens voltarem. Opcional: em `NimbusCloudRenderer.endFrame()`,
  descartar a malha se `prepare` não for chamado por alguns segundos.
- Para cobrir estes casos no futuro, o teste automático pode ganhar um modo de compatibilidade como o usado
  aqui (dependências `runtimeOnly` do maven do Modrinth escolhidas por uma propriedade do Gradle, por exemplo
  `-Pcompat=sodium,iris,dh,voxy`), com shader pack instalado pelo próprio teste.
- Não foram testados: o caminho OIT ("Transparência aprimorada"), DH junto com Iris e shader pack, e
  outros packs (Complementary, BSL e afins têm licenças que não permitem redistribuição; só foram usados
  packs MIT/LGPL baixados do Modrinth).
