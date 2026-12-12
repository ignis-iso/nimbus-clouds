# Nimbus Clouds

Mod de nuvens volumétricas para **Minecraft 26.3 e 26.4** com **Fabric** (um jar para cada versão). Só precisa estar no cliente: funciona em qualquer servidor, inclusive vanilla.

![Manhã num bosque de cerejeiras](docs/screenshots/day_level.png)
![Névoa da manhã sobre uma floresta](docs/screenshots/morning_fog.png)
![Pôr do sol visto de cima das nuvens](docs/screenshots/sunset_above.png)

## O que faz

- Troca as nuvens planas por nuvens altas feitas de blocos 3D de 4×4×4. Dá para voar por dentro, por baixo e por cima delas.
- O formato é procedural e totalmente 3D: base reta, torres com bojos nas laterais e topos em forma de couve-flor, como cúmulos de verdade. As nuvens mudam de forma devagar com o tempo: os blocos novos crescem a partir do meio da célula e os que vão embora encolhem até sumir, cada um no seu momento, então a nuvem parece borbulhar em vez de piscar.
- A iluminação considera a própria nuvem: só fica branca (ou laranja, no pôr do sol) a parte que o sol alcança de fato. O resto fica na cor do céu, azul-claro de dia e lilás no entardecer, e as reentrâncias ficam mais escuras (oclusão de ambiente). De noite a lua faz o papel do sol.
- No nascer e no pôr do sol as bordas iluminadas ficam laranja e pêssego.
- **Vento variável:** além do vento principal (velocidade e direção configuráveis), cada região do céu tem seu próprio vento, com redemoinhos e nuvens indo em direções diferentes. Nas zonas onde o ar converge, as nuvens crescem e **se fundem**; onde ele diverge, o céu abre. Tudo é calculado a partir do tempo do mundo, sem estado salvo, então todos os jogadores de um servidor veem as mesmas nuvens no mesmo lugar.
- **Nuvens e terreno:** as nuvens sobem por cima de morros que chegam perto da base delas, formam capas sobre eles e se abrem em volta de picos e construções mais altos que elas, com um anel mais denso em volta. Elas desviam de tudo o que vão encontrar pelo caminho do vento, e o shader ainda corta, a cada quadro, qualquer pedaço de nuvem ou de chuva abaixo do topo do terreno: nenhuma nuvem atravessa uma montanha ou uma construção, nem aparece dentro de uma. Isso vale também longe dos chunks carregados: um mapa de alturas do terreno, de 32 em 32 blocos, é montado aos poucos numa thread de baixa prioridade (em mundo de um jogador), a partir do terreno distante do Sprez's Far View quando ele está instalado, ou do gerador do mundo quando ele é rápido o bastante. Com ele, as nuvens distantes também sobem sobre serras e se abrem em volta de picos até o horizonte, inclusive em mundos com montanhas bem acima de 320 blocos.

  | Terreno ligado | Terreno desligado |
  |---|---|
  | ![](docs/screenshots/terrain_map.png) | ![](docs/screenshots/terrain_map_off.png) |

  Mapa visto de cima, gerado pelo teste automático: quanto mais claro, mais alto o topo da nuvem; amarelo indica a base elevada; azul é céu aberto. O quadrado laranja é um morro que chega à altura das nuvens, e o vermelho é uma torre bem mais alta que elas.
- **Céu limpo sobre biomas secos:** sobre biomas onde nunca chove (desertos, savanas, mesas e os biomas de outros mods marcados da mesma forma), os cúmulos e os altocúmulos se desfazem, as tempestades perdem força e os cumulonimbos gigantes murcham. Fica só uma nuvenzinha ou outra. Quando o vento leva as nuvens de volta para terra úmida, elas se formam de novo. Os cirros e as nuvens estratosféricas não mudam. O cliente usa os biomas de todos os chunks que já carregou, inclusive em servidores. No single-player, o mod também consulta o gerador do mundo, então as nuvens distantes já sabem onde ficam os desertos antes de você chegar lá.

  | Biomas secos ligado | Biomas secos desligado |
  |---|---|
  | ![](docs/screenshots/dry_edge.png) | ![](docs/screenshots/dry_edge_off.png) |

  Borda de um deserto vista do alto, a partir do lado úmido.
- **Vários níveis de nuvens:** acima dos cúmulos há três camadas independentes, cada uma com o próprio vento, forma e iluminação:
  - **altocúmulos** (~220 blocos acima): campos de flocos pequenos em fileiras, que ficam mais comuns com chuva;
  - **cirros** (~780 acima, na altura das bigornas das tempestades): faixas finas e longas alinhadas com o vento, que continuam iluminadas em rosa e laranja depois que o sol se põe;
  - **nuvens estratosféricas (nacaradas)** (~1300 acima, sempre acima de qualquer tempestade): raras, em ondas finas sobre poucas regiões do céu, com cores de arco-íris pastel que aparecem quando o sol está no horizonte ou logo abaixo dele.
- **Cumulonimbos gigantes:** de tempos em tempos, uma torre de tempestade com cerca de 850 blocos de altura nasce entre os cúmulos, cresce ao longo de alguns minutos, abre uma bigorna no topo levada pelo vento e depois se desfaz. Elas são raras com tempo bom e comuns com chuva e trovoada. São visíveis a vários quilômetros de distância, o que permite paisagens de pôr do sol com nuvens enormes no horizonte. Embaixo da torre chove. Cada tempestade sorteia sua forma:
  - **calvus:** topo arredondado em couve-flor, sem bigorna; para antes da tropopausa (cerca de 500 blocos);
  - **capillatus:** topo fibroso e desgrenhado, puxado em fiapos pelo vento de altitude, sem tampa plana;
  - **incus:** a bigorna clássica, de topo plano, espalhada na direção do vento;
  - **supercélula** (rara): torre mais larga, com faixas em espiral de uma corrente ascendente que gira, e uma bigorna enorme.

  Todas começam arredondadas enquanto crescem. Algumas ganham ainda, por sorte e na fase certa da vida: um **topo de ultrapassagem** (uma cúpula furando a bigorna enquanto a corrente ascendente é forte), **mammatus** (bolsas penduradas sob a bigorna, mais comuns no fim da tempestade), uma **nuvem-prateleira** (arcus) na frente da base, do lado para onde a tempestade anda, e um **pileus** (um capuz liso e fino sobre o topo que sobe rápido).

  | Ao pôr do sol, a 3 km | Contra o sol | Visto de cima |
  |---|---|---|
  | ![](docs/screenshots/giant_sunset.png) | ![](docs/screenshots/giant_backlit.png) | ![](docs/screenshots/giant_above.png) |
- **Nuvens distantes (LOD):** depois da malha detalhada vêm anéis de malhas com blocos maiores, que levam as nuvens até o horizonte. Cada anel vai duas vezes mais longe que o anterior, com blocos duas vezes mais largos (com Voxy a 16 km, por exemplo: 8 blocos até 2,5 km, 16 até 5 km, 32 até 10 km e 64 depois), então as nuvens parecem igualmente detalhadas a qualquer distância. Com Distant Horizons ou Voxy os anéis acompanham a distância de renderização deles. Cada malha termina exatamente onde a seguinte começa. Com a distância, o ar entre você e as nuvens as deixa azuladas, como numa paisagem real, e no fim do alcance elas entram na névoa do horizonte. As bases escuras das tempestades também clareiam com a distância, então uma tempestade a quilômetros de distância continua se destacando, mas sem virar uma faixa quase preta no horizonte. O céu desce com a distância como uma rampa cônica suave (plano em volta do jogador, depois uma descida reta, que combina mais com o mundo de blocos do que uma curva redonda): as nuvens mais distantes descem até o horizonte e encostam no chão, como na vida real. Quando há terreno desenhado até o horizonte (Distant Horizons, Voxy ou Sprez's Far View), a camada de nuvens fica na altitude real até lá, só com a curvatura da Terra: a descida existia para esconder a borda do mundo, e com o terreno distante ela fazia as nuvens afundarem atrás das montanhas. Visto de cima das nuvens, o horizonte do próprio céu desce junto, para encostar na borda das nuvens sem deixar uma faixa clara no meio.

  | Nuvens distantes ligadas | Desligadas |
  |---|---|
  | ![](docs/screenshots/far_clouds.png) | ![](docs/screenshots/far_clouds_off.png) |
- **Sombra das nuvens na luz:** quando uma nuvem passa na frente do sol (ou da lua), a luz do céu escurece aos poucos, com borda suave. É só visual: o nível de luz do jogo (geração de mobs, plantas) não muda.
- **Sombras das nuvens no chão:** o terreno, as construções e os mobs escurecem embaixo dos cúmulos e dos cumulonimbos gigantes. A sombra cai na direção da luz do sol (ou da lua, mais fraca): de manhã e à tarde ela fica deslocada da nuvem, e de cima das nuvens aparece ao lado das aberturas, não embaixo delas. Ela anda com as nuvens, tem borda suave e é mais clara sob nuvens finas; com chuva ou com o sol perto do horizonte ela some aos poucos. A sombra segue a luz do próprio jogo: ela só tira a parte da luz que vem do céu, do jeito que o mapa de luz do jogo soma céu e blocos. Por isso cavernas, o interior das construções e o chão sob beirais e aberturas mudam só o quanto o céu os ilumina, e perto de tochas, glowstone ou lava a sombra desaparece aos poucos. Coisas que brilham sozinhas, como o feixe do sinalizador, não escurecem. Quando o mapa da sombra é refeito, o novo entra misturado com o anterior, sem saltos. Com Voxy ou Distant Horizons as sombras vão até o fim do terreno distante deles. Também é só visual. Com shader pack ela é desenhada sobre a imagem pronta do pack.

  | Sombras ligadas | Desligadas |
  |---|---|
  | ![](docs/screenshots/cloud_shadows.png) | ![](docs/screenshots/cloud_shadows_off.png) |
- **Clima localizado:** com o tempo limpo, chove embaixo das células de tempestade e das torres mais altas, e só ali (chuva, respingos e som). Quando o servidor faz chover, chove em todo lugar como no vanilla. Em qualquer caso a chuva começa na base das nuvens: acima delas não chove, e o céu lá em cima fica limpo e ensolarado, com sol, lua e estrelas, mesmo durante uma tempestade. É tudo no cliente, então funciona em qualquer servidor e não muda o mundo (plantações, caldeirões, mobs).
- **Chuva de várias intensidades:** a chuva vai de garoa a temporal. Sob um chuvisco caem poucas gotas, mais fracas, e sob uma célula de tempestade ou um cumulonimbo cai um temporal, com o dobro de gotas e de respingos. Quando o servidor faz chover, a intensidade varia em faixas largas que andam devagar sobre o terreno, e a trovoada deixa tudo mais forte. Vale também para a neve, que vai de flocos esparsos a nevasca. Olhando para cima na chuva, não aparecem mais as linhas retas sem nenhuma gota do jogo original: cada coluna de chuva usa um trecho diferente da textura, então as faixas vazias da textura não se alinham.
- **Neve em biomas frios:** chove ou neva conforme o clima do chão onde a precipitação cai, e não na altura da câmera. Do alto de uma montanha, a chuva no vale continua sendo chuva, e no pico ao lado neva. Vistas de longe, as cortinas sobre biomas gelados são de neve: mais brancas, caindo devagar, mais levadas pelo vento, e passam da chuva para a neve aos poucos na borda do bioma.
- **Chuva vista de longe:** embaixo das tempestades e dos cumulonimbos pendem cortinas de chuva cinzentas, com estrias, levemente inclinadas pelo vento. Elas ficam mais densas no meio da área de chuva, se desfazem aos poucos nas bordas e engrossam ou clareiam gradualmente onde um chuvisco encontra uma tempestade (vista de baixo, a base da tempestade escurece num degradê, sem contorno). O contorno em degraus dos voxels não aparece: as cortinas seguem a direção suavizada da borda da chuva, então não formam listras coluna a coluna. Elas clareiam olhando na direção do sol e somem na névoa do horizonte junto com as nuvens. Perto do jogador, e logo acima dele, quem assume é a chuva do próprio jogo.

  | Chuva distante ligada | Desligada | Ao entardecer |
  |---|---|---|
  | ![](docs/screenshots/distant_rain.png) | ![](docs/screenshots/distant_rain_off.png) | ![](docs/screenshots/distant_rain_sunset.png) |

  ![](docs/screenshots/local_rain.png)
- **Células de tempestade:** torres altas e escuras que andam com o vento. Com chuva há mais cobertura, e com trovoada há mais tempestades.
- **Mudança de clima gradual:** quando o servidor começa a chuva, primeiro as nuvens fecham o céu (cerca de 45 s), e a chuva só começa quando o céu já está quase todo coberto, engrossando de garoa a chuva forte em uns 30 s. Quando a chuva para, ela some em uns 20 s e as nuvens se abrem devagar, ao longo de uns 2 minutos. A trovoada também entra e sai aos poucos. Ao entrar num mundo, o clima já começa no estado certo.
- **Céu encoberto sem chuva:** de tempos em tempos vem um período de algumas horas do jogo com o céu todo cinzento, sem chuva: as nuvens baixas cobrem quase tudo, os altocúmulos aumentam, os cirros somem, o céu, a névoa e a luz ficam mais acinzentados e escuros. O ar desses dias é estável: não se formam células de tempestade nem cumulonimbos, e não chove. Os períodos são sorteados a partir do relógio do mundo, então são os mesmos para todos os jogadores no mesmo mundo e não dependem do servidor.
- **Raios dentro das nuvens:** nas trovoadas, nas células de tempestade e nos cumulonimbos, clarões iluminam as nuvens por dentro: um núcleo forte em volta do raio e um brilho largo e fraco em volta, de um a quatro pulsos rápidos, como raios de verdade. A maioria é fraca e alguns são fortes. O clarão só aparece pelo quanto ele é mais forte que a luz do dia na nuvem: à noite todos aparecem, ao meio-dia com tempo bom só os mais fortes e quase sem efeito, e na penumbra embaixo de uma trovoada a maioria. Os raios normais do jogo também acendem a nuvem acima deles.
- **Trovão na velocidade do som:** o trovão chega depois do clarão o tempo que o som leva para percorrer a distância (cerca de 3 segundos por quilômetro), vindo da direção do raio, mais baixo e mais grave quanto mais longe. Vale também para os raios normais do jogo, que no vanilla trovejam no mesmo instante.
- **Som da chuva por perto:** quando chove a algumas dezenas de blocos mas não em cima do jogador (uma pancada no campo ao lado, uma célula de tempestade passando), o som da chuva vem da direção dela, mais baixo e abafado quanto mais longe, até uns 250 blocos. Dentro de casa ou no subsolo ele fica mais abafado. Neve não faz barulho.
- **Névoa volumétrica:** uma névoa rasa, de algumas dezenas de blocos, feita de voxels do mesmo tamanho dos das nuvens, que se acumula nos vales, nas baixadas e sobre a água e vai afinando e se desfazendo em blocos com a altura; picos e encostas altas ficam acima dela. Ela é bem mais transparente que as nuvens (nunca esconde mais que 80% do que está atrás). Como as nuvens, ela colide com o terreno e com construções: não atravessa paredes nem aparece dentro de casas fechadas, mas perto do jogador entra um pouco pelas aberturas (bocas de caverna, portas, frestas, debaixo de árvores e saliências), afinando até sumir a uns 16 blocos para dentro. Ela se forma em qualquer hora do dia, conforme as condições:
  - **depois de noites limpas e sem vento:** o chão esfria e a névoa se forma, mais densa ao nascer do sol, até o sol da manhã dissipá-la. Nuvens deixam o chão mais quente e reduzem essa névoa, o vento forte a espalha, e algumas manhãs têm mais névoa que outras;
  - **durante e depois da chuva:** o ar úmido deixa névoa em qualquer hora, por algumas horas do jogo depois que a chuva para; com céu limpo e sol ela seca mais rápido;
  - **sob céu fechado:** sem sol, a névoa não se dissipa;
  - **dias de neblina:** em cerca de um dia a cada quatro, a névoa fica o dia inteiro.

  Tudo segue o relógio e o clima do mundo, então todos os jogadores veem os mesmos dias de neblina. Depende também da umidade do bioma: pântanos e manguezais têm mais, depois rios, selvas, florestas densas e o mar; planícies têm só um pouco, e desertos, savanas e mesas não têm nenhuma. A névoa forma bancos que andam devagar com o vento, fica atrás do terreno e na frente do que está mais longe, e pega a cor do céu e do horizonte, com um brilho olhando na direção do sol (ou da lua). Com shader pack do Iris ela é desenhada sobre a imagem pronta do pack, depois das nuvens.

  | Rio de madrugada | Sem a névoa | Vista de cima | Dentro de uma cabana |
  |---|---|---|---|
  | ![](docs/screenshots/fog_river.png) | ![](docs/screenshots/fog_river_off.png) | ![](docs/screenshots/fog_above.png) | ![](docs/screenshots/fog_hut.png) |
- Funciona com os dois modos de transparência do jogo, o melhorado (OIT) e o clássico, e respeita as opções vanilla "Nuvens" (Desligadas/Rápidas/Detalhadas) e "Distância das nuvens".
- Se acontecer algum erro no renderizador, o mod volta sozinho para as nuvens vanilla em vez de travar o jogo.

## Instalação

1. Instale o Fabric Loader (0.20.1 ou mais novo) para o Minecraft 26.3 ou 26.4, com Java 25.
2. Coloque na pasta `mods`:
   - o jar da sua versão do jogo: `nimbus-clouds-<versão>+26.3.jar` ou `nimbus-clouds-<versão>+26.4.jar`
   - o [Fabric API](https://modrinth.com/mod/fabric-api) da mesma versão do jogo
   - o [Mod Menu](https://modrinth.com/mod/modmenu), que é opcional e só adiciona o botão de configurações

O mod é nativo de Fabric, então **não precisa do Kilt**.

## Outros mods de renderização

O que segue foi testado no 26.3. No 26.4, por enquanto, só existe o Sodium; Iris, Distant Horizons, Voxy e Mod Menu ainda não saíram para ele (o Nimbus já está pronto para eles, mas sem teste).

Detalhes e medições em [docs/COMPATIBILIDADE.md](docs/COMPATIBILIDADE.md).

- **Sodium:** funciona sem ajustes.
- **Iris:** sem shader pack, funciona normalmente. Com shader pack, o Nimbus desenha as nuvens **por cima da imagem pronta do pack**, escondidas atrás do terreno pela profundidade da cena, e depois as sombras no chão e a névoa volumétrica. As cores vêm do céu do próprio pack: antes de desenhar, o Nimbus lê o céu da imagem pronta (`SkyProbe`, uma média por região da tela). A parte sombreada das nuvens pega o tom do céu do pack, a luz do nascer e do pôr do sol pega o brilho do horizonte dele, e as nuvens distantes e a chuva se fundem ao céu que está logo atrás delas. Perto do sol (ou da lua), as nuvens pegam o brilho e o bloom que o pack pôs no céu, em vez de ficarem escuras na frente dele. Esse tom entra só em parte, misturado com branco, para o azul forte de alguns packs não deixar as nuvens azuladas e sem contraste. O brilho do sol só aparece na parte do sol que se vê através das nuvens: com o sol coberto, as nuvens em volta dele não brilham. A chuva distante some com a distância em vez de tomar a cor do céu, que sobre o terreno distante virava manchas claras. O terreno distante do Voxy e do Distant Horizons, que com um pack fica numa profundidade separada, é levado para a profundidade do jogo antes das nuvens (`LodDepthMerge`), então as nuvens, as sombras e a névoa ficam atrás dele. A chuva localizada e a sombra das nuvens na luz do céu continuam funcionando.

  Limitações: as nuvens não passam pelo pós-processamento do pack (bloom, TAA, tonemap, os raios de luz dele). Por isso o pack continua fazendo o bloom do sol mesmo quando as nuvens do Nimbus o cobrem inteiro.

  Packs com nuvens próprias (a maioria dos packs volumétricos) as desenham junto, então desligue as nuvens do pack nas opções dele. Para deixar só as do pack, desligue "Nuvens do Nimbus com shader pack". Para não ter duas sombras de nuvem, desligue também a sombra das nuvens do pack:

  | Pack | Opções do pack |
  |---|---|
  | Complementary Reimagined / Unbound r5.9.3 | estilo das nuvens desligado (`CLOUD_STYLE_DEFINE=0`); a sombra das nuvens dele já vem desligada (`CLOUD_SHADOWS`) |
  | Solas 3.9 | Volumetric Clouds, Planar Clouds e Cloud Shadows desligados (`VOLUMETRIC_CLOUDS`, `PLANAR_CLOUDS`, `VC_SHADOWS`) |

  Testado com Iris 1.12.3 + Sodium 0.9.4 e Complementary Reimagined r5.9.3, Complementary Unbound r5.9.3, Solas 3.9, Miniature 2.19 e MakeUp Ultra Fast 9.6b.

  | Miniature | MakeUp Ultra Fast (com as nuvens do próprio pack ligadas) |
  |---|---|
  | ![](docs/screenshots/shaderpack_miniature.png) | ![](docs/screenshots/shaderpack_makeup.png) |
- **Distant Horizons:** o Nimbus impede que o DH desligue a opção "Nuvens" do jogo e desliga as nuvens do próprio DH enquanto estiver ativo, sem alterar a configuração salva do DH. As nuvens distantes acompanham a distância de renderização do DH. Se uma sessão anterior com o DH já tiver desligado a opção "Nuvens", ligue-a de novo nas opções de vídeo. As sombras das nuvens no chão também caem no terreno distante do DH. Limitação conhecida: olhando de cima, o terreno distante do DH ainda aparece na frente das nuvens.
- **Sprez's Far View** (que vem junto com o Sprez's Terrain Generator): o Nimbus percebe quando ele está ligado e leva as nuvens distantes até a distância dele, e lê dele as alturas do terreno distante para as nuvens desviarem das montanhas lá longe. As sombras das nuvens no terreno distante dele ainda não foram testadas.
- **Voxy:** funciona (testado com Voxy 0.2.20-beta e Sodium 0.9.2), e as nuvens distantes e as sombras no chão acompanham a distância de renderização dele. Com shader pack, o Voxy funciona com o Iris 1.11.7 (o Voxy recusa o Iris 1.12), e as nuvens ficam atrás do terreno dele.

## Configuração

- Pelo Mod Menu: botão de configurações do Nimbus Clouds.
- Sem o Mod Menu: digite `/nimbusclouds` no chat.
- O arquivo fica em `config/nimbusclouds.json`.

| Opção | Padrão | O que muda |
|---|---|---|
| Nuvens volumétricas | ligado | Desligado volta para as nuvens vanilla |
| Luz do sol e da lua | ligado | Iluminação e cores do nascer e do pôr do sol |
| Cobertura | 50% | Quanto do céu fica coberto quando o tempo está limpo |
| Espessura | 96 blocos | Altura de referência das nuvens (as tempestades ficam até ~2,6× mais altas) |
| Altura | +64 | Deslocamento em relação à altura vanilla das nuvens (o padrão põe a base em Y 256 no Overworld, para as nuvens não parecerem tão próximas do nível do mar) |
| Altura mínima | Sem mínimo | Y mais baixo em que a base das nuvens pode ficar, qualquer que seja a altura ou a dimensão |
| Distância máxima | 1280 blocos | Limite de alcance (a opção vanilla de distância também vale) |
| Nuvens distantes | 4096 blocos | Até onde vai a malha distante (0 desliga). Com Distant Horizons, Voxy ou Sprez's Far View, segue a distância deles |
| Largura e altura do bloco | 4 × 4 | Tamanho de cada bloco de nuvem |
| Vento | 1,2 m/s, 20° | Velocidade e direção (0° = leste) |
| Variação do vento | 75% | Quanto o vento local se desvia do principal (redemoinhos, direções diferentes) |
| Fusão das nuvens | 70% | Quanto o ar convergente junta e funde nuvens vizinhas. Com os dois controles altos ao mesmo tempo, o mod reduz os dois juntos para o campo de vento nunca dobrar sobre si mesmo |
| Mudança de forma | 1,0× | Velocidade com que as nuvens mudam de forma; 0 congela o formato |
| Opacidade | 100% | |
| Células de tempestade / frequência | ligado / 35% | |
| Nuvens escurecem a luz do sol | ligado | Sombra das nuvens na luz do céu (só visual) |
| Sombras das nuvens no chão | ligado | Escurece o chão, as construções e os mobs embaixo das nuvens baixas, na direção da luz (só visual) |
| Chuva sob nuvens de chuva | ligado | Clima localizado (veja acima). Desligado, só a regra de não chover acima das nuvens continua |
| Intensidade da chuva variável | ligado | Garoa, chuva, temporal e nevasca com mais ou menos gotas e respingos. Desligado, toda chuva é igual, como no vanilla |
| Nuvens do Nimbus com shader pack | ligado | Desenhar as nuvens do Nimbus por cima do shader pack. Desligado, o pack cuida das nuvens |
| Nuvens desviam do terreno | ligado | Subir sobre morros e se abrir em volta de picos e construções |
| Céu limpo em biomas secos | 85% | Quanto os biomas sem chuva (desertos, savanas, mesas) desfazem as nuvens acima deles. 0 ignora os biomas |
| Névoa volumétrica | ligado | Névoa nos vales e sobre a água, conforme a hora, o céu, o vento e a chuva (veja acima). Desligada, nada muda em relação a antes |
| Intensidade da névoa | 100% | Densidade da névoa, de 0 a 200% |
| Nuvens médias (altocúmulos) | 30% | Cobertura da camada média; aumenta com chuva. 0 desliga |
| Nuvens altas (cirros) | 40% | Cobertura dos cirros; diminui com chuva. 0 desliga |
| Nuvens estratosféricas | ligado | Nuvens nacaradas raras, bem no alto |
| Cumulonimbos gigantes | ligado | Torres de tempestade de quase 1 km com bigorna, visíveis de longe |
| Chuva visível de longe | ligado | Cortinas de chuva sob tempestades distantes |
| Mudança de clima suave | ligado | Nuvens e chuva entram e saem aos poucos (veja acima). Desligado, segue o servidor como no vanilla |
| Céu encoberto sem chuva | 25% | Quanto do tempo o céu fica encoberto sem chover. 0 desliga |
| Raios dentro das nuvens | ligado | Clarões nas tempestades, com trovão |
| Trovão na velocidade do som | ligado | O trovão chega depois do clarão, conforme a distância |
| Som da chuva por perto | ligado | Som da chuva que cai perto, mas não em cima do jogador |

## Compilar

Requer JDK 25 ou mais novo.

```bash
./gradlew build
```

O jar sai em `build/libs/nimbus-clouds-<versão>.jar`. A branch `main` é a do 26.3; a do 26.4 fica na branch `mc26.4`, que só muda o necessário para a API nova do jogo.

Para o teste automático, que abre o jogo, cria um mundo e tira screenshots das nuvens:

```bash
./gradlew runClientGameTest
```

As imagens ficam em `build/run/clientGameTest/screenshots/`. O teste desliga a névoa do jogo para as capturas mostrarem só as nuvens. Com `NIMBUS_FOCUS=shadows` ele fotografa o chão sob as nuvens (meio-dia, tarde, noite, de cima das nuvens e com transparência melhorada), cada cena com as sombras ligadas e desligadas, e mede o tempo de GPU da passada; com `-Pcompat=voxy` ou `-Pcompat=dh` ele fotografa também as sombras no terreno distante deles. Com `NIMBUS_FOCUS=fog` ele cria um mundo normal e fotografa a névoa num pântano, num rio e num deserto, de madrugada, de manhã, ao meio-dia e à noite, com a névoa ligada e desligada, e também uma cabana de pedra com a porta aberta, por fora e por dentro. Com `NIMBUS_FOCUS=dry` ele fotografa a borda de um deserto com o céu limpo sobre biomas secos ligado e desligado. Com `NIMBUS_FOCUS=height` ele compara, do nível do mar, a base das nuvens em várias alturas mínimas. Com `NIMBUS_FOCUS=giants` ele mostra cada espécie de cumulonimbo (de lado, ao entardecer, de frente e por baixo da bigorna). Com `NIMBUS_FOCUS=mountains` ele procura a montanha mais alta num raio de 15 km e a fotografa do vale, de longe, do pico e de lado, com o mapa de alturas ligado e desligado (com `-Pcompat=srtg -Psrtg=<jar do SRTG>` o mundo é do Sprez's Terrain Generator, com o Far View a 16 km; sem isso, amplificado). Com `NIMBUS_FOCUS=userworld` ele abre uma cópia de um mundo seu (`NIMBUS_USER_WORLD` é a pasta dele, que só é lida) e fotografa de `NIMBUS_USER_POS="x y z yaw pitch"` nas quatro direções, com o mapa de alturas ligado e desligado. Com `NIMBUS_FOCUS=weather` ele fotografa um período encoberto, a chegada e o fim de uma chuva em vários instantes e clarões de raio à noite e ao meio-dia, com trovoada e com tempo bom; `NIMBUS_FOCUS=lightning` faz só os clarões. Com `NIMBUS_FOCUS=1` ele roda também as cenas da base dos cumulonimbos, do horizonte, de uma torre oca atravessando as nuvens e da mudança de forma. Com `NIMBUS_FOCUS=iris`, `-Pcompat=iris` e `NIMBUS_SHADERPACK_DIR` apontando para uma pasta com os zips dos packs, ele copia os packs para a pasta do teste (eles nunca entram no repositório) e fotografa cada um com as nuvens próprias desligadas: meio-dia, nascer e pôr do sol, noite, chuva, de cima das nuvens, o chão sob as sombras (em três quadros seguidos, para pegar qualquer piscada), a névoa de madrugada, a câmera girada e deslocada, um item na mão e o céu do pack sem o Nimbus. `NIMBUS_PACKS` escolhe os zips (separados por vírgula).

## Como funciona

- `CloudRendererMixin` passa a renderização de nuvens do vanilla para o `NimbusCloudRenderer`. O vanilla continua decidindo quando desenhar (opções, dimensão, OIT); o mod só muda o que é desenhado.
- `CloudField` define a densidade: ruído fractal de cobertura, um campo de tempestades em escala grande e ruído 3D de detalhe que molda laterais e topos. Cada coluna vira uma máscara de bits, um bit por camada.
- `CloudMesher` gera em paralelo, em threads de segundo plano, só as faces visíveis (com operações de bits sobre as máscaras), em ordem do centro para fora. Cada face ocupa 8 bytes, já com a iluminação calculada: oclusão de ambiente, quanta nuvem há acima e quanta luz do sol chega até ela (um raio percorre a grade de voxels).
- `WindField` define o vento local como um deslocamento limitado (parte rotacional para os redemoinhos, parte de gradiente para a convergência), e `FlowGrid` o amostra numa grade de 64 blocos. As nuvens são procuradas no ponto de onde o vento as trouxe, e a compressão do ar aumenta a cobertura. As velocidades vão no fim do buffer de faces, e o shader continua movendo cada coluna com o vento local entre uma reconstrução e outra. Detalhes em [docs/WIND_SIMULATION.md](docs/WIND_SIMULATION.md).
- `TerrainHeightCache` guarda, na thread do cliente, a altura máxima de cada área de 4×4 blocos dos chunks que o cliente já carregou. Os chunks continuam na memória depois de descarregados, até cerca de 100 mil. A cada reconstrução sai uma cópia imutável (`TerrainGrid`), e a thread da malha calcula sobre ela dois campos: a altura suavizada em cones, que o deck de nuvens precisa vencer, e a distância até os picos mais altos que as nuvens conseguem subir. `CloudField` usa os dois para subir, cortar e abrir as colunas, ao longo de todo o caminho que cada coluna percorre com o vento até a próxima malha. Os shaders recebem também as alturas reais (sem suavização) num buffer atualizado algumas vezes por segundo (`TerrainCut`) e descartam o que fica abaixo delas.
- `AridityMap` guarda, numa thread própria, quão seca é cada área de 64×64 blocos. A informação vem dos biomas dos chunks que o cliente carregou e, no single-player, também do gerador de biomas do servidor integrado, consultado do centro para fora. Cerca de uma vez por segundo ele publica uma cópia suavizada em volta da câmera (`AridityGrid`), e `CloudField` enfraquece as colunas que estão sobre terra seca.
- `CloudShadows` faz as sombras no chão. Numa thread própria, algumas vezes por segundo, ele monta um mapa de 4 em 4 blocos num plano na base das nuvens, em volta da câmera: de cada ponto do plano sai um raio na direção do sol, que atravessa as camadas de voxels dos cúmulos e dos cumulonimbos (com o vento local de cada coluna, como no shader das nuvens) e perde cerca de 30% da luz a cada 4 blocos de nuvem. O mapa é suavizado e vai para a GPU num texel buffer. Depois do mundo opaco e antes de tudo que é translúcido (água, nuvens, chuva; com a transparência clássica, que desenha tudo numa passada só, a parte translúcida é adiada para depois da sombra), uma passada de tela cheia lê a profundidade de cada pixel, calcula onde ele está no mundo, segue a luz até o plano e multiplica a cor pelo que sobra dela. O mapa desliza com o vento entre uma montagem e outra. Com Voxy ou Distant Horizons um segundo mapa, mais grosso (16 blocos ou mais por texel) e montado também com os anéis de nuvens distantes, cobre o terreno deles. Como trabalha sobre a imagem pronta, vale para o terreno do vanilla, do Sodium e do Voxy (que escreve na profundidade do jogo), para os mobs e para os blocos com entidade; o Distant Horizons tem profundidade própria, então a mesma passada roda também sobre a imagem dele, logo antes de ele a copiar para a tela (`DistantHorizonsShadows`, pelo evento `DhApiBeforeApplyShaderRenderEvent`); as alturas do `TerrainCut` deixam de fora as cavernas e o que está sob um teto, e a névoa apaga a sombra junto com o resto.
- A névoa volumétrica é um passe de tela cheia (`VolumetricFog`) que o `LevelRendererMixin` desenha depois de terreno, água, nuvens, chuva e das sombras, e antes da mão. O caminho pela névoa é feito em meia resolução, num alvo próprio, e uma segunda passada (`fog_upsample.fsh`) o leva à tela inteira olhando a profundidade de cada pixel, para a névoa de uma árvore na frente não vazar para o morro atrás. Para cada pixel, o shader `volumetric_fog.fsh` reconstrói a posição da cena a partir da profundidade, recorta o raio na faixa de altura onde pode haver névoa e anda por ele voxel a voxel (a grade das nuvens, com voxels que dobram de largura com a distância, até 96 passos), somando a névoa de cada um e iluminando cada voxel pela face por onde o raio entrou. O que cada coluna de voxels pode ter vem de um mapa de 2048×2048 blocos (`FogField`, montado numa thread própria e enviado como textura): o bloco mais alto da coluna (o chão, a água, a copa das árvores ou o telhado, os mesmos dados de colisão das nuvens), a altura do chão suavizada em cerca de cem blocos, de onde a névoa sobe e afina, e a umidade dos biomas, um segundo canal do `AridityMap`. Perto da câmera, numa caixa de 160×160×128 blocos, o `FogOpenings` lê os blocos dos chunks carregados numa thread própria, marca o ar aberto para o céu e espalha a partir dele por até 16 blocos de ar, folhas ou plantas; cada voxel recebe a fração que a névoa alcança, e é assim que ela entra em cavernas e portas sem atravessar paredes. As condições do tempo (hora, cobertura de nuvens num raio de 240 blocos, vento, chuva, a umidade que a chuva deixa no ar e se o dia é de neblina, sorteado a partir do relógio do mundo) e a intensidade entram como um fator só, calculado por quadro na CPU. Custo medido num jogo real a 1080p: 0,47 ms de GPU (1,51 ms antes da meia resolução); os mapas são montados fora da thread de render (a caixa de aberturas leva 15 a 35 ms numa thread de baixa prioridade).
- O shader `volumetric_clouds.vsh` monta os cubos a partir desses bytes (lidos de 4 em 4) e combina a cor do céu, a luz do sol e o pôr do sol. Os pipelines reaproveitam os estágios OIT das nuvens vanilla.
- As faces de cada malha são ordenadas por setor em volta do centro, direção e posição. A cada quadro só vão para a GPU os setores dentro do campo de visão e, em cada direção, só as faces voltadas para a câmera (as de baixo só quando estão acima dela, as voltadas para o norte só quando ela está ao norte delas, e assim por diante): cerca de um terço das faces.
- Desempenho medido no teste: cerca de 730 mil faces e 140 ms por reconstrução da malha com céu parcialmente nublado, e cerca de 1 milhão de faces e 300 ms em tempestade, sempre fora da thread de renderização. Medido num benchmark do mesher, com resultado idêntico bit a bit: reconstruir os níveis em sequência, como no jogo, caiu de 841 para 393 ms. Isso veio do ruído com a rede e as oitavas em cache, da ordenação dos anéis por contagem, da tabela de setores compartilhada e da emenda da chuva calculada só onde precisa.

- O clima do servidor chega ao cliente em pacotes (`ClientPacketListenerMixin`). O `WeatherTransition` guarda o alvo e, a cada tick, aproxima dele os níveis de chuva e trovoada do próprio mundo no cliente, então tudo o que o jogo e outros mods leem do clima muda devagar: as nuvens seguem o alvo, e a chuva segue o alvo vezes uma rampa na cobertura das nuvens. Os períodos encobertos vêm de um ruído sobre o relógio do mundo, em meios-dias.
- `Lightning` sorteia, a cada tick, alguns pontos num raio de 6 km; em cada um a chance de raio vem da tempestade sob ele (`stormAt`, que lê as células e os cumulonimbos das malhas) e da trovoada do servidor. Os até 4 clarões acesos vão para o shader das nuvens, no mesmo bloco de uniformes, com a força que sobra depois de descontar o brilho das nuvens à luz do dia. O trovão é um som tocado com atraso de distância/343 segundos; o dos raios do jogo é desviado por um mixin em `LightningBolt.tick`.
- `DistantRainSound` olha, duas vezes por segundo, a intensidade da chuva em 16 direções até 256 blocos e toca o som de chuva do jogo vindo da direção média, com volume pela distância.

## Ainda não implementado

- Feixes de luz entre as nuvens.
- A chuva e a neve perto do jogador são as do próprio jogo (`WeatherEffectRenderer`), filtradas pelo `LocalWeather`: cada coluna de 1 bloco recebe uma intensidade (a das nuvens acima dela, ou a do servidor variando em faixas de ruído que andam com o tempo, mais forte com trovoada); com chuva fraca uma parte das colunas fica sem gotas, e com temporal as colunas ganham uma segunda camada de gotas defasada. O mesmo vale para os respingos. Chuva ou neve é decidida pelo bioma no chão da coluna. As cortinas distantes (`RainShafts`) guardam, em cada ponta, a intensidade média das colunas em volta e quanto dela é neve, e a direção suavizada do contorno da área de chuva, então o shader as funde ao longo do contorno sem degraus. Elas também somem aos poucos junto das emendas entre a malha detalhada e os anéis distantes.
- Chuva local de verdade no servidor (encher caldeirões, apagar fogo): hoje o clima localizado é só visual.
- Nuvens do Nimbus dentro do pipeline do shader pack (antes do bloom, do TAA e dos raios de luz do pack), e, sem shader pack, nuvens respeitando a profundidade do terreno distante do Distant Horizons quando vistas de cima (ver [docs/COMPATIBILIDADE.md](docs/COMPATIBILIDADE.md)).
