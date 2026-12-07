# Simulação de vento — estudo de design

> Status: **fase 1 implementada** (`WindField`, `FlowGrid`, opções "Variação do vento" e "Fusão das
> nuvens"). Amplitudes finais: `MAX_SWIRL = 175`, `MAX_CONVERGENCE = 85`, com o limite
> (redemoinho/175)² + (convergência/85)² ≤ 1. Quando os dois controles estão altos juntos, as duas amplitudes
> são reduzidas na mesma proporção até caber nesse limite. Ele foi medido fora do jogo, ponto a ponto, em
> milhões de lugares e instantes aleatórios: J fica acima de ~0,27 em todas as combinações dos controles.
> A primeira versão (260/150, sem limite conjunto) chegava a J = −1,07 no máximo; a grade de 64 blocos do
> jogo esconde boa parte disso. Os padrões (75% e 70%) dão o mesmo céu dos padrões antigos (50% e 40% da
> escala antiga), e configurações salvas com os padrões antigos são migradas. No teste do jogo: vento local
> entre 0 e 1,8 bloco/s e J entre 0,68 e 1,36 com os padrões; J ≥ 0,56 com tudo no máximo.
>
> **Fase 2 implementada** (`terrain/TerrainHeightCache`, `TerrainGrid`, `TerrainContext`, opção "Nuvens desviam
> do terreno"). Diferenças em relação à proposta: as alturas ficam em células de 4×4 blocos (16 por chunk), não
> uma por chunk, porque com uma por chunk uma torre de 48 blocos abria um buraco de uns 150. A elevação usa
> cones propagados em duas passadas (sem raio máximo) e alturas limitadas ao teto que o deck alcança, para não
> haver borda quadrada. A borda do corte em volta dos picos tem ruído e a nuvem afina perto dela. A capa sobre
> morros usa a altura real do chão, não a suavizada. Custo medido: +20 a 40 ms por reconstrução. Fases 3 e 4
> continuam como proposta.
>
> Status original: proposta. Objetivo do usuário: nuvens que andam em direções
> diferentes, desviam de montanhas e construções e, se possível, se fundem.
>
> APIs do Minecraft 26.3 e do Fabric API 0.169 citadas aqui foram conferidas nas fontes
> descompiladas e nos jars do cache do Gradle (veja a seção 10).

## 1. Como funciona hoje (e o que isso limita)

- `CloudField.column(cellX, cellZ, ...)` é uma função **pura**: recebe uma coluna em *cloud space*
  e devolve um `long` com um bit por camada (até `CloudShape.MAX_LAYERS = 62`). A forma vem de
  `GradientNoise` (`fbm2` de cobertura, `fbm2` de tempestade, `noise3` de detalhe por camada) e do
  parâmetro `CloudShape.time()`, que o renderer quantiza em passos de `EVOLUTION_STEP_SECONDS = 10`.
- O vento é **uma translação global**: em `NimbusCloudRenderer.doPrepare`,
  `cloudSpace = cameraPos - (cos θ, sin θ) · windSpeed · seconds`, com `seconds` vindo do
  `gameTime`. Como o seed (`BiomeManagerAccessor` + dimensão) e o `gameTime` são iguais para
  todos, todos os jogadores veem as mesmas nuvens no mesmo lugar.
- `CloudMesher.build` avalia todas as colunas num raio de até ~320 células (cerca de 1.280–1.536
  blocos) no `ForkJoinPool` e emite faces de 8 bytes. O mesh é refeito quando o `CloudShape`
  muda (tempo, cobertura, luz a cada 2°), quando a câmera anda mais de 48 blocos ou quando muda a config.
- O shader `volumetric_clouds.vsh` só aplica `CloudOffset.xyz`, **um único deslocamento para o mesh
  todo**. É por isso que o vento uniforme sai "de graça" e suave.

**Consequência central:** qualquer movimento que não seja uniforme (redemoinho, desvio de montanha)
precisa (a) refazer o mesh, que só acontece a cada vários segundos e custa caro, ou (b) mandar ao
shader um deslocamento que varie no espaço. Quase todas as opções abaixo usam a mesma peça para
isso, então ela vem primeiro.

Bits livres no formato da face: bit 7 do byte 4, bits 5–7 do byte 5 e bits 4–7 do byte 7. São 8
bits espalhados, pouco para guardar uma velocidade 2D por face. Por isso a proposta é uma grade grossa
de velocidades à parte.

## 2. Peça comum: grade de fluxo + extrapolação no shader

Ideia: no momento do build (`t_b`), o mesher também calcula uma **grade grossa de velocidades
locais** `δv(x, z)` (o desvio em relação ao vento médio), em cloud space e alinhada ao centro
do mesh. A cada frame, o vertex shader desloca cada coluna por `δv(coluna) · (t − t_b)`. No
build seguinte, a densidade é reavaliada no ponto já advectado, então a única descontinuidade é o
arredondamento para o voxel (no máximo meio voxel), a mesma que já existe hoje com a evolução.

- **Formato:** nó a cada `S = 16` células (64 blocos com `cellWidth = 4`), 2 bytes por nó (`vx`, `vz`
  em `int8`, unidade 1/16 bloco/s, faixa ±7,9 blocos/s). Raio de 320 células dá 41×41 nós, ou 3,4 KB.
- **Sem binding novo:** `BindGroupLayouts.CLOUD_INFO` declara `CloudFaces` como
  `TEXEL_BUFFER R8_SINT`, ou seja, bytes. A grade pode ser **anexada ao fim do mesmo buffer**
  das faces, e o UBO `CloudInfo` ganha um `ivec4 FlowGrid` (origem, espaçamento, lado, offset em
  bytes) e um `vec4 FlowTime` (`t − t_b`, offset da câmera para faces internas). O
  `Std140Builder` tem `putIVec4`. Isso evita mexer em `NimbusPipelines` e no caminho OIT, que é
  justamente o que tem mais risco.
- **Rigidez por coluna:** o shader amostra a grade no **centro da coluna** (`cellX + 0.5`), não no
  vértice. Assim as 6 faces de um voxel andam juntas. Colunas vizinhas andam um pouco diferente: com
  gradiente de 1 bloco/s a cada 256 blocos e `t − t_b = 10 s`, a diferença entre colunas de
  4 blocos é ~0,16 bloco. Isso não aparece.
- **Faces internas** (`insideFaces`): ficam a no máximo 1 célula da câmera, então basta um único
  offset (a velocidade no ponto da câmera vezes `t − t_b`) vindo de `FlowTime.yz`. A posição da
  câmera usada para escolher essas faces também precisa descontar esse offset.
- **Custo:** 4 `texelFetch` a mais por vértice, mais 3,4 KB no upload. É desprezível.

## 3. Opção A — Desvio por *curl noise* com deslocamento limitado (sem estado)

### 3.1 O problema da advecção ingênua

A forma óbvia de ter "vento que varia no espaço" sem estado é
`q = c − v(c) · t` (procurar a densidade no ponto de onde o ar veio). Com `v` uniforme isso é
exatamente o que o mod já faz. Com `v` variável, a diferença de deslocamento entre dois pontos
**cresce sem limite com `t`**. Com dois pontos a 256 blocos e Δv = 0,5 bloco/s, depois de 1 hora
de jogo um está 1.800 blocos deslocado em relação ao outro, e o ruído fica esticado ~7× numa
direção. Depois de um dia de mundo, as nuvens viram listras. Como `t` é o `gameTime` do mundo
(que pode ter anos), isso nem é uma opção.

Correções conhecidas:

1. **Flow map em duas fases** (a técnica de água do Source/Valve): dois deslocamentos
   `q_i = c − v(c) · T · frac(t/T + i/2) + o_i`, cada um reiniciado a cada período `T`, com um
   offset aleatório `o_i` por ciclo para o reinício não repetir o padrão. Eles são misturados com
   pesos triangulares `w_i = 1 − |2·frac(t/T + i/2) − 1|`. O estiramento fica limitado a `Δv·T`.
   Desvantagens: **custo 2×** no ruído (dá para evitar se só a cobertura grossa for misturada e o
   detalhe por camada for avaliado uma vez), e a mistura de dois campos achata a variância no meio
   do ciclo, então as nuvens "afinam" de forma periódica. A correção é uma mistura que preserva a
   variância (`(s0·w0 + s1·w1 − μ)/√(w0²+w1²) + μ`). Com o limiar binário do voxel, a troca de fase
   parece a nuvem se desfazendo e se refazendo, o que passa por evolução natural se `T` for de
   alguns minutos.
2. **Deslocamento limitado** (recomendado): em vez de integrar uma velocidade, definir direto um
   **campo de deslocamento** `D(c, t)` de amplitude limitada. A velocidade vista é `∂D/∂t` e o
   estiramento nunca passa de `|∇D|`, que é escolhido.

### 3.2 Formulação

```
ψ(c, t) = fbm2(c / L, t / Tψ)            // função de corrente → parte rotacional (redemoinhos)
φ(c, t) = fbm2(c / L + k, t / Tψ)        // potencial → convergência/divergência
D(c, t) = A · (∂ψ/∂z, −∂ψ/∂x) + B · ∇φ   // blocos
q       = c − D(c, t)                    // onde CloudField procura a densidade
δv      = ∂D/∂t                          // o que vai para a grade do shader (diferença finita em t)
J       = det(I − ∇D)                    // > 1: compressão (convergência); < 1: espalhamento
```

- A parte de **curl** não tem divergência: as nuvens giram e mudam de direção sem acumular nem
  sumir. A parte de **gradiente** cria linhas de convergência, e nelas `J > 1`. Somar
  `strength += β·(J − 1)` faz as nuvens compactadas **crescerem e preencherem os vãos**, que é a fusão
  que se vê no céu real (linhas de cúmulos sobre zonas de convergência). Nas zonas de divergência o
  céu abre.
- O padrão é avaliado em **cloud space**, então os sistemas de vento andam com o vento médio, como
  frentes reais, e a grade fica alinhada ao mesh.
- **Limite físico do método:** para não dobrar o espaço (J ≤ 0), é preciso `A/L ≲ 0,15`. A
  velocidade do desvio é ~`g·A/Tψ` (com `g` entre 1 e 2, a derivada típica do ruído). Desvios fortes em escala
  pequena exigem `Tψ` curto, então o próprio padrão muda rápido. Valores iniciais:
  `L = 3000`, `A = 400`, `B = 150`, `Tψ = 600 s`, o que dá desvios de ~1 bloco/s (comparável a
  `windSpeed = 1,2`) e aceleração tão baixa que o erro da extrapolação em 10 s é ~0,1 bloco.
  **Este é o preço de ser sem estado:** dá para ter fluxo variado e plausível, mas não um fluxo
  persistente e forte com detalhes pequenos (isso é estiramento de novo).
- **Tempestades** usam o mesmo `q`, então seguem os redemoinhos junto com as nuvens.

### 3.3 Avaliação

| Critério | Avaliação |
|---|---|
| Encaixe | `CloudField.column` troca `bx,bz` por `q`. O mesher constrói a grade (seção 2). O `CloudShape` ganha `windTime` e parâmetros |
| Por frame | Só o UBO (`FlowTime`). Nada de CPU novo |
| Por rebuild | ~1.700 nós × (6 avaliações de `fbm2` para as derivadas em x/z/t). Bem menos de 1 ms. A interpolação por coluna custa ~4 multiplicações |
| Multiplayer | **Idêntico para todos** (só depende de seed + `gameTime`) |
| Qualidade | Boa: direções diferentes no céu, curvas e linhas de convergência com fusão. Não desvia de terreno |
| Esforço | Baixo: ~300 linhas |
| Riscos | Ajuste de `A/L`. Pulos de voxel nas bordas a cada rebuild, iguais aos de hoje |

## 4. Opção B — Desvio de terreno (montanhas e construções)

### 4.1 De onde vem a altura do terreno

- `Heightmap.Types.WORLD_SURFACE` e `MOTION_BLOCKING`/`MOTION_BLOCKING_NO_LEAVES` têm
  `Usage.CLIENT`: vêm no pacote do chunk (`LevelChunk.replaceWithPacketData` →
  `setHeightmap`). **Use `WORLD_SURFACE`**, que conta qualquer bloco não-ar (vidro e lã de prédios
  também). Folhas não importam na altura das nuvens (~192).
- `ChunkAccess.getHeight(type, x & 15, z & 15)` devolve o **Y do bloco mais alto**.
  `Level.getHeight(type, x, z)` devolve **um acima disso**, e devolve `getMinY()` se o chunk não
  está carregado. Isso confunde "sem dado" com "vale fundo", então não use para o cache.
- `ChunkAccess.getHeight` **inicializa o heightmap preguiçosamente** se ele não existir (escreve no
  chunk), e `ClientChunkCache.getChunk(x, z, ChunkStatus.FULL, false)` devolve `null` fora do
  alcance. Portanto: **ler só na thread do cliente** e guardar num cache próprio que o worker lê.
- Evento: `ClientChunkEvents.CHUNK_LOAD` (Fabric, `onChunkLoad(ClientLevel, LevelChunk)`) e
  `CHUNK_UNLOAD`. Para construções novas: varrer de novo os chunks perto da câmera aos poucos
  (ex.: 32 chunks por tick com `ClientTickEvents.END_CLIENT_TICK`). Isso evita um mixin em
  `ClientLevel.sendBlockUpdated`.

`TerrainHeightCache`: `Long2ShortOpenHashMap` (`ChunkPos.pack(x, z)` → altura máxima do chunk)
mais um timestamp de quando o dado chegou. **Não esquece ao descarregar** (LRU de ~200 mil
chunks ≈ 2 MB). Pode ser salvo em disco por servidor+dimensão para sobreviver entre sessões. Um
`revision` só incrementa quando chega um chunk **relevante** (altura > base das nuvens − 64). Na
maioria dos mundos isso é raro.

### 4.2 Efeitos (do mais barato ao mais ambicioso)

Todos usam uma grade por chunk (16 blocos) recortada na janela do mesh e convertida para cloud space com
`world = cloud + U·t_b`. A partir dela se calcula um **SDF** com transformada de distância em
duas passadas (chamfer), em O(n): ~37 mil células para 1.536 blocos de raio, menos de 1 ms.

1. **Erosão/folga:** colunas com `H + margem > base` perdem as camadas abaixo de `H + margem`.
   As nuvens nunca atravessam a montanha. É barato e robusto.
2. **Elevação orográfica ("o colchão sobe"):** se `H` passa um pouco da base, a máscara é deslocada
   para cima (`mask << k`, com `k` suavizado pelo SDF e limitado a `layers − 1`). O deck de
   nuvens se curva por cima do morro. Com `H` um pouco **abaixo** da base, `strength += γ` no lado
   do barlavento (amostrar `H` em `p − Û·R`) forma "nuvens de capuz" sobre picos. No sotavento,
   `strength −= γ'` abre um buraco de föhn. Isso não muda o formato da face (y continua ≤ 61).
3. **Partição ao redor do pico** (o desvio de verdade): obstáculos altos (`H > base + espessura/2`)
   empurram a busca para fora. Com `d` = SDF (> 0 fora), `n = ∇SDF` normalizado, `W` = largura da
   influência e `Bo` = meia-largura do obstáculo:

   ```
   q = q_A − n · Bo · (1 − d/W)²   para 0 ≤ d < W     (monotônico, d=0 busca a nuvem que estaria Bo para dentro)
   máscara = 0                      para d < 0
   ```

   A nuvem que "passaria por cima" do obstáculo é comprimida numa faixa ao redor dele (massa quase
   conservada), e ao andar com o vento ela **se abre na frente do pico e se fecha atrás**, como
   num escoamento potencial. Somar `β·(J − 1)` nessa faixa cria a borda mais densa que se vê
   em volta de montanhas reais.

### 4.3 Consistência e artefatos

- **Entre jogadores:** o terreno é o mesmo para todos (vem do servidor), então onde dois jogadores
  têm o chunk no cache, as nuvens batem. Onde só um tem, só esse vê o desvio. Mas quem não tem o
  chunk **também não vê a montanha**, então a diferença quase nunca aparece. Mods como Distant Horizons
  são a exceção: mostram terreno sem chunk carregado.
- **Pulos quando chunks carregam:** o peso de cada célula de terreno cresce com
  `smoothstep(0, 20 s, idade)`, então o desvio aparece aos poucos. O `revision` entra no
  `CloudShape` só no próximo rebuild normal, sem forçar rebuilds extras.
- **Desvio fixo no chão × mesh que anda:** entre rebuilds o mesh se move com o vento (`U·Δt`, ~12
  blocos em 10 s), então o buraco ao redor do pico "escorrega" e volta. A solução é usar uma margem ≥ `U·Δt`
  ou um **mesh de duas camadas** (perto: raio ~64 células refeito a cada 2 s; longe: 10 s). A
  segunda opção também ajuda nos pulos de voxel.
- **Proxy independente de chunks:** no **singleplayer** dá para ler a altura de geração de qualquer
  ponto sem gerar o chunk:
  `server.overworld().getChunkSource().getGenerator().getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, chunkSource.randomState())`
  (`Minecraft.getSingleplayerServer()`). Isso cobre todo o raio das nuvens. A thread-safety
  ainda precisa ser confirmada: o método é usado por threads de worldgen, mas convém chamar com cache.
  Em multiplayer o seed do mundo não está disponível (só o `biomeZoomSeed`, que é um hash), e a
  única fonte seria o servidor (opção D).

| Critério | Avaliação |
|---|---|
| Encaixe | `TerrainHeightCache` (thread do cliente) → `TerrainGrid` imutável por build → `CloudField.column` |
| Por frame | Nada. Por tick: até 32 chunks × 256 leituras |
| Multiplayer | Plausível e quase sempre igual. Diferenças só em terreno que um jogador não vê |
| Qualidade | Muito boa perto do jogador. Em montanhas que fogem do mesh rápido, depende da cadência de rebuild |
| Esforço | Médio: ~500 linhas. O ajuste da partição é a parte trabalhosa |
| Riscos | Thread-safety do heightmap (resolvido com o cache), memória do cache, pulos |

## 5. Opção C — Simulação com estado (*stable fluids* 2D grosso)

- **Grade:** janela 128×128 com célula de 32 blocos (4.096 blocos, cobre o raio máximo com folga),
  ancorada em múltiplos de 32 blocos no mundo e deslocada (scroll) quando o jogador anda.
- **Campos:** velocidade `u` (2D), "água" `w` (viés de cobertura) e um **campo de coordenadas
  advectadas** `m` em duas fases (Neyret, *Advected Textures*): o ruído de detalhe é procurado em
  `m(x)`, então os detalhes **andam de verdade** com o fluido e são regenerados a cada `T`.
- **Passo (1–4 Hz, worker próprio):** advecção semi-Lagrangiana de `u`, `w` e `m` → forças (vento
  base + curl noise da opção A como forçante) → células de terreno viram **sólidos** (velocidade
  zero, contorno no-slip) → projeção de pressão (Jacobi, 20–40 iterações) → fontes de `w`
  (elevação orográfica, convergência) e sumidouros (evaporação).
- **Fusão:** em 2D incompressível o fluxo não converge. A fusão vem de `w`, que se acumula onde a
  advecção o junta, e de esteiras e vórtices atrás dos obstáculos (rua de von Kármán atrás de picos).
  Uma projeção **parcial** (pressão × 0,8) deixa alguma convergência.
- **Custo:** 16 mil células × (~40 iterações + advecção) ≈ 1 M operações por passo, 1–3 ms a 2 Hz.
  Memória ~1 MB. Barato, mas o mesh ainda precisa ser refeito para mostrar o novo estado (a grade
  da seção 2 interpola entre os rebuilds).
- **Determinismo:** **diverge entre jogadores.** O estado depende de quando cada um entrou, por onde
  andou e quais chunks carregou. O `double` do Java é IEEE estrito desde o JDK 17, então a mesma
  entrada daria o mesmo resultado se usar `StrictMath` nas funções transcendentais. Mas as entradas (terreno
  carregado, janela) não são as mesmas. Mitigação forte: **relaxar até a referência sem estado**:
  `w += (w_ref(x,t) − w)·dt/τ` e `u += (U + δv_ref − u)·dt/τ` com `τ ≈ 2–5 min`. As diferenças
  ficam limitadas e locais (perto do terreno), e o céu "grande" continua igual para todos.
- **Teleporte e entrada no mundo:** inicializar a janela com a referência sem estado (opção A) e
  fazer 30–60 passos de aquecimento no worker antes de mostrar. Se o scroll for maior que meia
  janela, reiniciar e misturar com o estado anterior por ~20 s. Trocar de dimensão sempre reinicia.
- **Persistência:** o estado não depende de chunks, só os sólidos. Ao descarregar um chunk o
  obstáculo continua no `TerrainHeightCache`.

| Critério | Avaliação |
|---|---|
| Encaixe | Implementa a mesma interface de fluxo da A (`δv`, `D`/`m`, viés de cobertura). Mesher e shader não mudam |
| Multiplayer | Diverge (limitado pela relaxação). Precisa de servidor para ficar idêntico |
| Qualidade | A melhor para desvios, esteiras e fusão "física" |
| Esforço | Alto: ~1.200 linhas e muito ajuste (estabilidade, contornos, flow map) |
| Riscos | Ajuste longo, artefatos de duas fases, CPU extra em máquinas fracas |

## 6. Opção D — Componente no servidor

- O projeto já usa `splitEnvironmentSourceSets()`. O source set `main` hoje só tem
  `fabric.mod.json` com `"environment": "client"`. Um componente de servidor exigiria
  `"environment": "*"`, um entrypoint `main` e payloads com `PayloadTypeRegistry.playS2C()` /
  `ClientPlayNetworking.registerGlobalReceiver` (as duas classes existem no
  `fabric-networking-api-v1` do 0.169).
- **O que mandar** (do mais barato ao mais caro):
  1. **Alturas de terreno grossas** (1 byte por chunk, região de 192×192 chunks ≈ 37 KB com zlib bem
     menos) calculadas por `ChunkGenerator.getBaseHeight` (sem gerar chunks) ou pelos heightmaps
     salvos. Resolve a falta de dado fora do alcance e torna a opção B **igual para todos**.
  2. **Estado autoritativo da simulação C:** 64×64 × (u, v, w) em `int8` ≈ 12 KB por keyframe a cada
     10 s, mais deltas. Algo como 1–2 KB/s por jogador. O cliente continua interpolando com a grade da seção 2.
- **Sem o mod no servidor** (vanilla, Paper etc.) o cliente cai sozinho no modo só-cliente. O mod
  continua "só precisa estar no cliente", como o README promete.
- Custo: CPU desprezível no servidor (uma janela por grupo de jogadores próximos). O custo real
  é de manutenção: protocolo versionado, segurança (limitar tamanho dos payloads) e testes com e
  sem o servidor.

## 7. Opção E — Nuvens como agentes (*blobs*/metaballs)

- Cada nuvem é um agente `{pos, vel, raio, altura, idade}`. Os agentes nascem de forma
  **determinística** numa grade de mundo `(célula de 256 blocos, época de 20 min)` por hash do
  seed, e morrem no fim da época (com fade). ~700 agentes no raio de visão.
- **Movimento:** vento base + δv da opção A + *steering*: repulsão do SDF de terreno (desvio
  lateral) e subida orográfica (a altura do agente sobe com `H`).
- **Fusão:** quando `dist < 0,8·(r1 + r2)`, os dois viram um só (`r = ∛(r1³ + r2³)`, velocidade
  ponderada pelo volume). A transição dura ~20 s. Antes disso o campo já é uma **união suave**
  (`smin`) de SDFs, então surge uma "ponte" entre as duas nuvens: é o visual de fusão mais
  convincente de todas as opções.
- **Voxels:** `CloudField.column` consulta um hash espacial de agentes, calcula o SDF da união e
  aplica a erosão do ruído de detalhe atual. A cobertura grossa (`fbm2`) deixa de mandar.
- **Determinismo:** só a nascente é determinística. O steering contra terreno faz os jogadores
  divergirem até o fim da época. A divergência é limitada, mas um jogador pode ver duas nuvens já
  fundidas onde outro vê separadas.
- Custo baixo (O(agentes) por tick, consulta O(1) por coluna). Esforço médio-alto. Perde os padrões
  grandes e contínuos (céu encoberto, estratos) que o ruído faz bem. Funciona melhor como **camada
  extra** de cúmulos isolados do que como substituto.

## 8. Comparação

| | A: curl limitado | B: terreno | C: fluido 2D | D: servidor | E: agentes |
|---|---|---|---|---|---|
| Direções diferentes | sim | — | sim | (via C) | sim |
| Desvia de montanhas | não | **sim** | **sim** (melhor) | (via B/C) | sim |
| Fusão | sim (convergência) | borda densa | sim | (via C) | **sim** (melhor) |
| Igual entre jogadores | **sim** | quase | não* | **sim** | não* |
| CPU extra | ~0 | ~0 | 1–3 ms a 2 Hz | servidor | baixo |
| Esforço | baixo | médio | alto | alto | médio-alto |
| Depende de chunks | não | sim | sim (sólidos) | não | sim |

\* limitado com relaxação até a referência sem estado ou épocas.

## 9. Recomendação e plano por fases

**Recomendação:** A + B como base. São sem estado ou quase, mantêm a promessa de "mesmas nuvens
para todos" e reaproveitam o mesher atual. Tudo passa por uma interface de fluxo única, para que C
(e D) possam ser trocados depois sem mexer de novo no mesher e no shader.

### Fase 0 — Medição (meio dia)
- Medir o tempo de `CloudMesher.build` (já dá para expor em `debugState()`). Isso decide se dá para
  reduzir a cadência de rebuild.

### Fase 1 — MVP: vento variável sem estado (opção A + seção 2)
- **Novo `cloud/WindField.java`:** `sample(x, z, t, out)` → `D`, `δv` (diferenças finitas em
  `fbm2`). Estado só com dois `GradientNoise` (seeds derivadas, como em `CloudField`).
- **Novo `cloud/FlowGrid.java`:** grade imutável por build. `static FlowGrid build(WindField, shape,
  centerX, centerZ, radius)`. `sample(bx, bz, out)` com interpolação bilinear de `D`, `δv` e `J`.
  `writeBytes(byte[] dst, int offset)` empacota `δv` em `int8`.
- **`CloudShape`:** novos campos `windTime` (segundos quantizados em `EVOLUTION_STEP_SECONDS`, mas
  sempre, mesmo com `evolutionSpeed = 0`), `windVariation` e `convergence`. O equals já
  dispara o rebuild.
- **`CloudField.column`:** nova sobrecarga com `FlowGrid`. Usa `q = c − D` em todas as consultas
  de ruído e `strength += convergence·(J − 1)`. A sobrecarga antiga chama com grade nula, que é o
  comportamento atual exato.
- **`CloudMesher`:** `build` cria a `FlowGrid` antes das colunas. `Mesh` ganha `flowGrid` e
  `flowOffsetBytes`. Os bytes da grade vão no fim de `faces`. `insideFaces` usa `mesh.flowGrid()`.
- **`NimbusCloudRenderer`:** `desiredShape` preenche `windTime`. `UBO_SIZE` passa de `6*16` para
  `8*16`. `writeUniforms` escreve `putIVec4(FlowGrid)` e `putVec4(FlowTime)`. A posição da câmera
  para faces internas desconta `δv(câmera)·(t − t_b)`.
- **`volumetric_clouds.vsh`:** `flowAt()` e o deslocamento por coluna. O `.fsh` não muda.
- **Config:** `windVariation` (0–1, padrão 0,5) e `convergence` (0–1, padrão 0,4), com textos em
  `en_us.json` e `pt_br.json`. Se `windVariation = 0`, a grade fica zerada e o resultado é idêntico ao atual.
- **Teste:** `CloudScreenshotTest` com dois `gameTime` separados por 10 min, mais um teste unitário
  para `J > 0` em toda a grade com os parâmetros máximos.

### Fase 2 — Terreno (opção B)
- **Novo `cloud/TerrainHeightCache.java`** (registrado em `NimbusCloudsClient` com
  `ClientChunkEvents.CHUNK_LOAD`/`CHUNK_UNLOAD` e `ClientTickEvents.END_CLIENT_TICK` para a
  revarredura). É limpo ao trocar de mundo ou dimensão.
- **Novo `cloud/TerrainGrid.java`:** snapshot por build (alturas + peso por idade → SDF chamfer). O
  `CloudShape` ganha `terrainRevision`.
- **`CloudField.column`:** erosão (2a), depois elevação/capuz (2b), depois partição (2c), cada uma atrás de uma opção.
- **Upgrade:** mesh de duas camadas (perto/longe) se o "escorregão" do desvio incomodar.
- **Singleplayer:** `getBaseHeight` do servidor integrado preenche o cache além dos chunks carregados.

### Fase 3 — Opcional: fluido 2D (opção C) atrás da mesma interface
- `cloud/CloudSim.java` (worker próprio, 2 Hz) com relaxação até `WindField`. O `FlowGrid` passa a ser
  amostrado da simulação. Ligado só por config ("vento físico (experimental)").

### Fase 4 — Opcional: companheiro no servidor (opção D)
- Primeiro só alturas de terreno (payload pequeno, grande ganho de consistência). Estado da
  simulação só se a fase 3 provar que vale a pena.

### Pseudocódigo do núcleo do MVP

```java
// cloud/WindField.java
public final class WindField {
	private static final double L = 3000.0;    // escala dos redemoinhos, blocos
	private static final double T_PSI = 600.0; // segundos por unidade de tempo do ruído
	private static final double EPS = 1.0 / 64.0;
	private final GradientNoise psi, phi;
	private final double a, b;                  // amplitudes em blocos (windVariation × 400, convergence × 150)

	public void sample(double x, double z, double t, double[] out) { // out = {dx, dz, vx, vz}
		displacement(x, z, t / T_PSI, out, 0);
		double[] p = new double[2], m = new double[2];
		displacement(x, z, (t + 5.0) / T_PSI, p, 0);
		displacement(x, z, (t - 5.0) / T_PSI, m, 0);
		out[2] = (p[0] - m[0]) / 10.0;          // δv = ∂D/∂t, blocos/s
		out[3] = (p[1] - m[1]) / 10.0;
	}

	private void displacement(double x, double z, double tau, double[] out, int o) {
		double u = x / L, v = z / L;
		double psiDx = (psi.fbm2(u + EPS, v, tau, 2) - psi.fbm2(u - EPS, v, tau, 2)) / (2 * EPS);
		double psiDz = (psi.fbm2(u, v + EPS, tau, 2) - psi.fbm2(u, v - EPS, tau, 2)) / (2 * EPS);
		double phiDx = (phi.fbm2(u + EPS, v, tau, 2) - phi.fbm2(u - EPS, v, tau, 2)) / (2 * EPS);
		double phiDz = (phi.fbm2(u, v + EPS, tau, 2) - phi.fbm2(u, v - EPS, tau, 2)) / (2 * EPS);
		out[o]     = a * psiDz + b * phiDx;      // curl (sem divergência) + gradiente (convergência)
		out[o + 1] = -a * psiDx + b * phiDz;
	}
}

// cloud/FlowGrid.java — nós a cada S células, em cloud space, centrados no mesh
static FlowGrid build(WindField wind, CloudShape s, int cx, int cz, int radius) {
	int side = 2 * ceilDiv(radius + 1, S) + 2;
	int origin = -(side / 2) * S;                // em células, relativo ao centro do mesh
	for (j, i in side × side):
		double bx = (cx + origin + i * S) * s.cellWidth(), bz = ...;
		wind.sample(bx, bz, s.windTime(), tmp);
		dx[k] = tmp[0]; dz[k] = tmp[1]; vx[k] = tmp[2]; vz[k] = tmp[3];
	for each node: jac[k] = (1 - ∂dx/∂x)(1 - ∂dz/∂z) - (∂dx/∂z)(∂dz/∂x);  // diferenças centrais, ∂ em blocos
	return new FlowGrid(origin, S, side, dx, dz, vx, vz, jac);
}

// CloudField.column — só o início muda
double bx = (cellX + 0.5) * s.cellWidth(), bz = (cellZ + 0.5) * s.cellWidth();
if (flow != null) {
	flow.sample(cellX - meshCenterX + 0.5, cellZ - meshCenterZ + 0.5, f); // bilinear
	bx -= f.dx; bz -= f.dz;                                            // q = c − D
}
... macro, n, storm, detail exatamente como hoje, usando bx/bz ...
if (flow != null) strength += s.convergence() * 0.6 * clamp(f.jac - 1.0, -0.5, 0.5);
```

```glsl
// volumetric_clouds.vsh — novos membros no fim de CloudInfo
    ivec4 FlowGrid;  // x: origem (células), y: espaçamento S, z: nós por lado, w: offset em bytes
    vec4 FlowTime;   // x: segundos desde o build, yz: offset das faces internas (blocos)

vec2 node(ivec2 n) {
    int b = FlowGrid.w + (n.y * FlowGrid.z + n.x) * 2;
    return vec2(fetchByte(b), fetchByte(b + 1)) / 16.0;   // blocos/s
}
vec2 flowAt(vec2 cell) {
    vec2 g = (cell - float(FlowGrid.x)) / float(FlowGrid.y);
    ivec2 i = clamp(ivec2(floor(g)), ivec2(0), ivec2(FlowGrid.z - 2));
    vec2 f = clamp(g - vec2(i), 0.0, 1.0);
    return mix(mix(node(i), node(i + ivec2(1, 0)), f.x), mix(node(i + ivec2(0, 1)), node(i + ivec2(1, 1)), f.x), f.y);
}
// em main(), depois de calcular pos:
pos.xz += inside ? FlowTime.yz : flowAt(vec2(cellX, cellZ) + 0.5) * FlowTime.x;
```

Observação: o buffer de faces internas não tem a grade, por isso elas usam `FlowTime.yz`.
`FlowGrid.w` é ignorado para elas.

## 10. APIs conferidas (MC 26.3 / Fabric API 0.169)

- `net.minecraft.world.level.levelgen.Heightmap.Types`: `WORLD_SURFACE`, `MOTION_BLOCKING`,
  `MOTION_BLOCKING_NO_LEAVES` (`Usage.CLIENT`, enviados ao cliente). `WORLD_SURFACE_WG` só na geração.
- `ChunkAccess.getHeight(Heightmap.Types, int x, int z)` → Y do bloco mais alto (inicializa o
  heightmap se faltar). `ChunkAccess.getPos()` → `ChunkPos` (record `x()`, `z()`, `pack()`).
- `Level.getHeight(Heightmap.Types, int x, int z)` → topo + 1, ou `getMinY()` sem chunk.
- `ClientLevel.getChunkSource()` → `ClientChunkCache`. `getChunk(x, z, ChunkStatus, boolean)` é
  `@Nullable` com `false`. O storage é um `AtomicReferenceArray` com raio `viewDistance + 3`.
- `ChunkGenerator.getBaseHeight(x, z, Heightmap.Types, LevelHeightAccessor, RandomState)` e
  `ServerChunkCache.getGenerator()` / `randomState()`. `Minecraft.getSingleplayerServer()`.
- `EnvironmentAttributes.CLOUD_HEIGHT` (padrão 192,33) é a base das nuvens usada pelo vanilla.
- Fabric: `ClientChunkEvents.CHUNK_LOAD`/`CHUNK_UNLOAD` (`(ClientLevel, LevelChunk)`),
  `ClientTickEvents`, `PayloadTypeRegistry`, `ClientPlayNetworking`, `ServerPlayNetworking`.
- renderpearl: `BindGroupLayouts.CLOUD_INFO` = `CloudInfo` (UBO) + `CloudFaces`
  (`TEXEL_BUFFER`, `R8_SINT`). `Std140Builder.putIVec4` existe.

## 11. Perguntas em aberto

- Com o MVP, o rebuild a cada 10 s continua bom, ou o pulo de voxel nas bordas incomoda mais
  agora que há movimento relativo? (A Fase 0 ajuda a decidir.)
- Desvio só do relevo, ou também de construções? `WORLD_SURFACE` pega as duas, mas construções
  finas (antenas) talvez devam ser filtradas, por exemplo pela altura média do chunk em vez do máximo.
- Vale salvar o `TerrainHeightCache` em disco? Melhora a consistência, mas é dado por servidor e
  precisa de limite de tamanho.
