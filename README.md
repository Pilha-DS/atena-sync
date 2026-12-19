# Atena Sync

Daemon local de sincronização do ecossistema Atena. Os apps (Jotter, Agenda)
continuam **local-first** no SQLite deles; este processo só mantém
**réplicas de retransmissão** e escolhe o melhor canal.

O [Atena Hub](https://github.com/Pilha-DS/atena-hub) é **fallback de internet** — apps **não** falam com
o hub direto: configuram o hub no daemon (`PUT /v1/hub`) e o daemon decide se
usa Wi‑Fi ou celular conforme os toggles de transporte.

Além das réplicas legadas (notas, agenda, timers), o daemon mantém **streams
universais** do Protocolo v1 (um snapshot opaco por `app_id` + `atena_id`) e os
replica **direto entre pares** na LAN ou no AP privado. O servidor e os clientes
usam a fachada `AtenaSync` do `atena-sdk`, com política de rede Wi‑Fi/LAN por
padrão e coordenação orientada a eventos (sem polling de alta frequência). O
contrato canônico está em
[`PROTOCOL.md`](https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md).

O núcleo universal (`AppReplication`, rotas `/v1/apps`, banco e modelos) vive em
[`shared/src/main/kotlin`](shared/src/main/kotlin) e é compilado pelo daemon
Linux e pelo Android — não há duas implementações para divergir.

## Portas

| Porta | Bind | Uso |
| --- | --- | --- |
| `18765` | `127.0.0.1` | API para apps locais |
| `18766` | `0.0.0.0` | Peers na LAN |

## Transportes (ligáveis/desligáveis)

Os transportes são apresentados em dois níveis: **rede** (`lan`, `ap`,
`internet`, `wifi_direct`, `bluetooth`) e **modo** dentro dela (`p2p`,
`client_server`, `hub`). A GUI agrupa os cards por rede e mostra o modo como
título; a API expõe `medium`, `role`, `mediumLabel`, `roleLabel` e `label`
(ex.: `LAN · Cliente/Servidor`) em cada `TransportDto` e em `methods[]` de
`GET /v1/transports`.

| Rede | Modo | Papel | id do toggle | Default |
| --- | --- | --- | --- | --- |
| LAN | P2P | Lane P2P própria do Sync na rede local (streams universais) | `sync_p2p_lan` | on |
| LAN | Cliente/Servidor | Peer mDNS na rede local (streams universais) | `lan` | on |
| AP | P2P | Lane P2P própria do Sync na rede privada | `sync_p2p_ap` | on |
| AP | Cliente/Servidor · hospedar | Nós criamos o AP (`nmcli` AP+STA no PC, `LocalOnlyHotspot` no Android) | `ap_host` | **off** |
| AP | Cliente/Servidor · conectar | Entramos no hotspot do outro aparelho | `ap_join` | on |
| Internet | P2P | Direto na internet via Hub (presença + rendezvous), com relay de fallback para streams, clipboard e notificações | `p2p_remote` | on |
| Internet | Cliente/Servidor | Não disponível: não há rota direta cliente/servidor pela internet | — | — |
| Internet | HUB · Wi‑Fi | Hub quando a rede não é celular (legado + streams universais) | `hub_wifi` | on |
| Internet | HUB · dados móveis | Hub em dados móveis (legado + streams universais) | `hub_cellular` | **off** |
| Wi‑Fi Direct | P2P | Não implementado | `wifi_direct` | off |
| Bluetooth | P2P | Não implementado | `bluetooth` | off |

Os transportes P2P embarcados no SDK (`p2p_lan`, `p2p_ap_pc_host`,
`p2p_ap_phone_host`) não aparecem no catálogo do Sync: pertencem aos apps e ao
SDK. O catálogo do Sync mostra os transportes próprios do daemon. Cada peer não
usa "o primeiro método disponível": os dez métodos do Sync (`sync_p2p_lan`,
`sync_p2p_ap_pc_host`, `sync_p2p_ap_phone_host`, `client_lan`,
`client_ap_pc_host`, `client_ap_phone_host`, `p2p_remote`, `hub`,
`wifi_direct`, `bluetooth`) recebem pontuação da tabela de pesos, com
histerese, permanência mínima e cooldown. Os toggles acima só dizem se o método
pode entrar na disputa. A tabela e as regras estão em
[Atena Sync](https://github.com/Pilha-DS/Atena-Connections/blob/main/documents/Atena-Sync.md#seleção-de-transporte-por-peso).

A ponte com o Hub para os streams antigos (notas, agenda, timers) fica atrás de
`ATENA_SYNC_LEGACY_HUB` (padrão `1`); para desligá-la, use
`ATENA_SYNC_LEGACY_HUB=0`. Os streams universais seguem outra regra: cada
destino tem estado próprio de replicação (`StreamReplicationTracker`). Mudanças
locais ou puxadas da LAN marcam o hub como pendente, mas **não** cancelam nem
postergam a rodada do hub: ele roda quando o próprio intervalo de 60 s vence,
mesmo com a LAN movendo a cada rodada. Uma mudança que chega durante a rodada do
hub mantém o destino sujo para a próxima. Os apps continuam em `SERVICE` e nunca
recebem URL nem token do hub.

A política de rede do daemon é Wi‑Fi/LAN por padrão (celular, redes medidas e
VPN/desconhecidas bloqueadas; LAN/AP e loopback continuam locais). Só habilite
dados móveis explicitamente com `ATENA_SYNC_ALLOW_MOBILE_DATA=1`,
`ATENA_SYNC_ALLOW_METERED=1` ou `ATENA_SYNC_ALLOW_UNKNOWN=1`.

Os dois daemons precisam de tokens da **mesma conta** do hub, e o servidor
precisa servir `/api/v1/apps` (Hub **3.0.0+**). Num hub antigo a lane não roda —
o `404` é lido como "sem suporte", não como "réplica vazia", então nada é
publicado pela metade.

Escada no mesmo ciclo: `LAN → hub_wifi → hub_cellular` (pula o que estiver
desligado ou em backoff).

O hub é checado com `GET /health` a cada ciclo, **fora** do mutex de sync. Se
não responder, as lanes `hub_*` saem da escada por `HUB_GATE_COOLDOWN_MS`
(120 s) e voltam na sondagem seguinte; um hop de hub que falha por
conexão/timeout fecha a porteira na hora. Cada hop de hub tem orçamento curto
(`TIMEOUT_HUB_HOP_MS`, 4 s) e o timeout LAN é 8 s. Sem isso, um hub fora do ar
segurava o mutex pelo timeout inteiro: o sync da LAN parava junto, porque o
celular desistia do pedido antes de o PC responder.

```bash
# listar
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/transports

# desligar hub celular (já é o default) e manter LAN + hub Wi‑Fi
curl -s -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"lan":true,"hub_wifi":true,"hub_cellular":false}' \
  http://127.0.0.1:18765/v1/transports

# pesos e regras de estabilidade em runtime (sem reiniciar)
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/transports/weights

# decisão por peer: escolhido, candidatos, pontuação, bloqueio, interface
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/transports/plan

# trocas recentes de lane
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/transports/history
```

Bootstrap opcional: `ATENA_SYNC_TRANSPORTS=lan,hub_wifi`.

## Streams

| Stream | Rotas |
| --- | --- |
| jotter | `POST /api/v1/sync`, `POST /v1/streams/jotter/sync` |
| agenda | `POST /api/v1/tools/agenda/sync`, `POST /v1/streams/agenda/sync` |
| agenda-timers | `POST /api/v1/tools/agenda/timers/sync`, `POST /v1/streams/agenda-timers/sync` |

Cada stream tem o próprio status em `GET /v1/status` → `streams[]`:
`id`, `lastSyncAt`, `lastOk`, `lastVia`, `lastTarget`, `lastErrorAt` e
`lastError` (texto da última falha, em uma linha). O status é por stream, então
uma falha na agenda não aparece como erro no jotter; e o próximo sucesso devolve
`lastOk` para `true` sem apagar `lastError`.

Docs ainda **não** entra neste daemon.

## Streams universais (Protocolo v1)

Um app novo não precisa de uma rota por domínio: ele escolhe um `app_id` (ex.:
`com.fossify.calendar`), um `atena_id` (ex.: `atena_7f3a9c`) e manda o **estado
completo** do stream como JSON opaco. O daemon não interpreta o conteúdo.

| Rota | Efeito |
| --- | --- |
| `GET /v1/apps` | streams locais (para a GUI e a negociação com pares) |
| `GET /v1/apps/{app_id}/{atena_id}` | snapshot atual (`ETag`; `If-None-Match` → 304) |
| `POST /v1/apps/{app_id}/{atena_id}` | push do snapshot (LWW; `baseRevision` → 409) |
| `DELETE /v1/apps/{app_id}/{atena_id}` | tombstone (um push mais novo ressuscita) |
| `PUT`/`GET`/`HEAD`/`DELETE` `/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | arquivos do stream |
| `POST /v1/streams/refresh` | roda um round de replicação na hora (pares + hub) |

As rotas são as mesmas do hub (`/api/v1/apps/…`), então o cliente de um app
funciona nos dois modos trocando apenas a URL base. Auth é o Bearer do
pareamento (o daemon é de uma pessoa só, não há `user_id`):

```bash
curl -s -X POST http://127.0.0.1:18765/v1/apps/com.fossify.calendar/atena_7f3a9c \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"contract":"com.fossify.calendar/events@1","updatedAt":1730000000000,
       "originDeviceId":"android-1","data":{"events":[]}}'
```

**Convergência:** `revision` cresce por stream; vence o `updatedAt` maior e, no
empate, o `originDeviceId` lexicograficamente maior (evita ping-pong). Um push
que perde recebe 200 com o snapshot vencedor. `baseRevision` diferente da
revisão local → **409** com o snapshot atual (`force: true` ignora).

**Replicação por destino:** a cada ciclo do orquestrador, `AppReplication`
compara `(updatedAt, originDeviceId)` de cada stream local com cada peer e
empurra/puxa pelo mesmo contrato, usando a escada LAN/AP existente
(`ConnectionManager`, `PeerRegistry`, mDNS / `ApPeerProbe`). O hub
(`/api/v1/apps/…`) tem um segundo passe com estado próprio: cada destino
(`lan`, `hub`) guarda sua `confirmedGeneration`, `pendingSince`, tentativas e
último erro em `StreamReplicationTracker` (persistido no banco). Antes o
orquestrador retornava logo que o passe LAN movia algo (`peerChanged > 0`), e
edições frequentes na LAN podiam adiar o hub indefinidamente; agora a LAN
sucesso confirma apenas `lan`, deixa `hub` sujo e a próxima rodada devida do hub
acontece normalmente. A `HubAppTransport` é só um transporte a mais, o algoritmo
é o mesmo. Nenhum protocolo novo.

**Quando o round acontece:** um push ou uma remoção local (`POST`/`DELETE` em
`/v1/apps/…`) acorda um round na hora e é debounced; a escrita não fica
esperando o tick. O app também pode pedir explicitamente com
`POST /v1/streams/refresh`, que roda o passe de pares e força o do hub (o freio
de rede medida continua valendo). O tick periódico é uma reconciliação leve
adaptativa: cadência de 10 s logo após atividade, dobrando até 30 s em repouso
(ou seja, 2 rodadas/min em idle em vez de 6/min). O caminho normal é evento, não
polling; `GET /v1/status`/diagnóstico expõem o estado por destino do tracker.

**Escada de verdade:** uma lane que não alcança o par devolve `null` (não lista
vazia) e isso conta como **falha** da lane. Sem essa distinção a lane de maior
score ficaria escolhida para sempre e o fallback `LAN → AP → remoto` nunca
aconteceria. Após a falha a lane entra em backoff exponencial (5 s até 120 s) e a
próxima da escada assume.

**Limites:** `ATENA_MAX_SNAPSHOT_KB` (padrão 8192) por snapshot e
`ATENA_MAX_BLOB_MB` (padrão 256) por arquivo. Binário grande vai por blob.

**Importação do canal legado:** a réplica antiga (`agenda_events` e
`agenda_timers`, escritas pelo `/api/v1/tools/agenda/sync`) deixou de ser lida
quando os apps passaram a publicar o snapshot eles mesmos, então um evento que
só existia lá nunca chegava a outro aparelho. Na primeira subida o daemon funde
essas linhas — menos as que têm lápide — no snapshot de
`com.openappslabs.agenda/events` e `…/timers`, e grava
`legacy_agenda_stream_import` em `meta` para não repetir. Se a fusão falhar a
flag não é gravada e a próxima subida tenta de novo.

## Notificações (celular → PC)

Espelha o conteúdo completo das notificações do sistema (WhatsApp, e-mail, etc.)
do **celular para o PC**. Só exibe no desktop — sem dispensar/responder remoto.

| Direção | Como funciona | Depende de |
| --- | --- | --- |
| celular → PC | `NotificationListenerService` captura o popup e publica | **Acesso a notificações** ligado no Android (aba Notificações do app) |
| PC → celular | desligado por padrão; o PC não publica os popups dele | `ATENA_SYNC_NOTIFICATIONS_CAPTURE=1` religa a captura no desktop |
| fora da LAN | vai pelo relay do hub, como o clipboard | hub configurado nos dois lados |

| Item | Rota |
| --- | --- |
| puxar novidades (`since` = sequência) | `GET /v1/notifications` |
| publicar item | `POST /v1/notifications/publish` |
| estado + pausa | `GET /v1/notifications/state`, `PUT /v1/notifications/pause` |
| reaplicar / limpar (só loopback) | `POST /v1/notifications/reapply?itemId=`, `POST /v1/notifications/clear` |

O título e o corpo viajam por completo (no Android: `EXTRA_BIG_TEXT`, linhas e
subtexto juntados). Notificações geradas pelo próprio Atena Sync são ignoradas
para não entrar em loop. Pause na GUI antes de um período sensível se não
quiser que o outro aparelho veja os popups.

O celular é **só-envio**: publica o que aparece nele e não puxa nem exibe o
histórico do PC. `ATENA_SYNC_NOTIFICATIONS=0` desliga o espelhamento neste
daemon; `ATENA_SYNC_NOTIFICATIONS_AUTOAPPLY=0` mantém o aparelho só-envio.

## Clipboard (texto, imagem e arquivo)

Compartilhar a área de transferência entre PC e celular, nos dois sentidos.

| Direção | Como funciona | Depende de |
| --- | --- | --- |
| PC → celular | o daemon observa o clipboard local e envia; o app aplica | `wl-clipboard` (Wayland) ou `xclip` (X11) |
| celular → PC | o teclado **Atena** (fork do HeliBoard) lê o clipboard com o teclado em uso e publica | app do teclado |
| print no celular | o app observa `Pictures/Screenshots` e envia cada print novo | permissão de mídia no app |

O Android 10+ bloqueia leitura de clipboard em segundo plano para apps
comuns; o **IME em uso** é isento. Por isso a leitura no celular acontece no
teclado, e a escrita chega pelo app/serviço do celular.

| Item | Rota |
| --- | --- |
| puxar novidades (`since` = sequência) | `GET /v1/clipboard` |
| publicar item | `POST /v1/clipboard/publish` |
| marcar como aplicado | `POST /v1/clipboard/applied?itemId=` |
| estado + pausa | `GET /v1/clipboard/state`, `PUT /v1/clipboard/pause` |
| reaplicar / limpar (só loopback) | `POST /v1/clipboard/reapply?itemId=`, `POST /v1/clipboard/clear` |
| binário (imagem/arquivo) | `POST /v1/blobs` (`X-Atena-Sha256`), `GET /v1/blobs/{sha256}` |

Binários vão por blob endereçado por `sha256` em `<data_dir>/blobs/`: copiar a
mesma imagem duas vezes não gasta rede nem disco. Acima do teto, o item chega
como **aviso** (nome + tamanho), sem os bytes.

Uma cópia de **vários arquivos** é **um** item com uma lista `blobs`
(`blobId`/`fileName`/`mimeType`/`sizeBytes` por arquivo), não um item por
arquivo — assim o outro lado coloca todos no clipboard de uma vez
(`text/uri-list` com uma linha por arquivo, no PC; vários `ClipData.Item` no
celular). `blobId`/`fileName` do item continuam repetindo o primeiro arquivo,
então um par antigo, que só entende o formato de um blob, recebe esse arquivo em
vez de nada. O teto (`clipboard_max_bytes`, 25 MiB) vale para a soma do item.

Conteúdo marcado como sensível pelo app de origem não sincroniza: o gerenciador
de senhas anuncia o alvo `x-kde-passwordManagerHint` e o daemon descarta o item
antes de guardar ou enviar, no Wayland (lista de tipos) e no X11 (`TARGETS`).
`ATENA_CLIPBOARD_ALLOW_SENSITIVE=1` desliga esse filtro (não recomendado: senha
iria para o histórico e para o celular).

Arquivo recebido no PC é salvo em `~/Downloads/atena-recebidos/` e o clipboard
passa a oferecer esse arquivo (`text/uri-list`), para anexar ou arrastar em
qualquer app. Em campo de texto puro (chat, editor, barra de endereço) o
destino não aceita binário e mostra só o caminho — é limite do app, não do
sync. Sem `~/Downloads`, o arquivo fica em `<data_dir>/clipboard-out/`.

O daemon **não inicia** o clipboard sem display (`WAYLAND_DISPLAY`/`DISPLAY`
vazio): servidor headless continua subindo normalmente.

### Redes diferentes (relay do hub)

O caminho direto precisa que o par responda no endereço dele. PC e celular em
redes diferentes — ou o celular em dados móveis — não têm rota entre si, e o
clipboard passaria a não fazer nada. Nesse caso o item vai pelo **relay do hub**,
o mesmo caminho que as notas já usam.

| Peça | Detalhe |
| --- | --- |
| item | um frame `clipitem`; imagem/arquivo só a referência |
| payload | frames `clipblob` de 128 KiB, enviados **antes** do item |
| texto grande | acima de 256 KB o texto não cabe num frame: vai como blob (campo `textRef`) e o item chega vazio de texto até o payload |
| envio | cada frame é tentado 3× antes de desistir; o que falha fica para o próximo `clipcatchup` |
| destino | os aparelhos **pareados** entram na lista, não só os descobertos na LAN (que se esvazia fora da rede local) |
| lote | o catch-up entrega item por item, então só o **último** do lote vai para o clipboard — aplicar cada um faria o teclado do Android devolver os anteriores como itens novos |
| dados móveis | rota tarifada (`cellular`/`metered`) não manda nem busca nada: o round do hub espera o Wi‑Fi e os frames ficam na fila, sem gastar o plano |
| reparo | a cada 15 s o par manda `clipcatchup` com os ids que já tem e os blobs que faltam; o outro empurra só o que falta |
| teto por rodada | 4 itens e 120 pedaços, para não encher a fila do hub (500 frames) |
| notificação | o mesmo caminho, em frames `notifitem` |

Latência esperada fora da LAN: até o ciclo de presença do par — ~5 s em Wi-Fi,
~30 s em dados móveis. Na mesma rede o caminho direto continua sendo o primeiro
(bem mais rápido); o relay só entra quando ele falha. Sem hub configurado, o
log avisa uma vez por par:
`clipboard: peer … is unreachable (…) and no hub is configured`.

### Print do celular

Print não passa pelo clipboard: o arquivo vai para `Pictures/Screenshots` do
MediaStore. O app do celular observa essa pasta e envia cada print novo como
`kind = image`, então ele chega ao PC já no clipboard (`image/png`), pronto
para colar.

| Item | Detalhe |
| --- | --- |
| Permissão | `READ_MEDIA_IMAGES` (Android 13+) ou `READ_EXTERNAL_STORAGE` (até 12); pedida ao abrir o app |
| Acesso limitado | se você escolher "fotos selecionadas", prints novos não aparecem para o app |
| Último print visto | guardado em `SharedPreferences`; reiniciar o app não reenvia o histórico |
| App fechado | o print é enviado na próxima abertura (o id guardado é retomado) |

O print do aparelho sai em JPEG, mas o clipboard do PC passa a oferecer
`image/png`: a maioria dos apps no Linux só aceita PNG ao colar. A conversão
acontece no daemon; o blob e o histórico continuam com o JPEG original. O hash
usado para não reenviar é o do PNG realmente escrito, senão o daemon recapturava
a própria conversão e devolvia ao celular.

Sem a permissão o recurso fica desligado em silêncio — o resto do sync segue
normal.

**Senhas.** Não há como detectar de forma confiável um gerenciador de senhas.
O painel **Clipboard** da GUI tem um botão de pausa global — pause antes de
copiar uma senha.

## Inbox de relay (socket e poll)

O daemon mantém um **WebSocket aberto** com o hub
(`/api/v1/relayws`) e é acordado assim que um frame entra na fila. O tempo de
resposta de um frame vira o ida-e-volta até o hub, sem espera de
ciclo — no loopback, 82 ms contra 587 ms no modo poll.

O poll não desaparece: ele continua como rede de segurança. Enquanto o socket
está aberto o intervalo sobe para 30 s (só para o caso de o hub não ter
entregado a ninguém); se o socket cai, ele volta para o intervalo normal
(`ATENA_SYNC_INBOX_POLL_MS`, padrão **1 s**, piso 250) e o daemon reconecta com
backoff de 500 ms a 30 s. A fila no hub é a fonte da verdade — um frame nunca se
perde por o socket cair: o hub escreve na fila antes de empurrar, e a reconexão
recebe o acumulado.

Fora do Wi-Fi (celular ou rede medida) o socket não abre: manter a conexão viva
gastaria a bateria para frames que o canal já não busca. `ATENA_SYNC_INBOX_WS=0`
desliga o socket e deixa só o poll.

Um hub antigo, sem a rota do socket, responde 404 no handshake; o daemon registra
`inbox socket down` e continua no poll exatamente como antes.

## Requisitos

Só o **JDK 21** é obrigatório para o sync em si. O resto é para o AP privado,
conforto de comando ou build da GUI.

### Obrigatório

| Pacote (Arch) | Para quê | Sem ele |
| --- | --- | --- |
| `jdk-openjdk` (21+) | rodar daemon e GUI (o build usa o toolchain 21) | nada sobe |
| `wl-clipboard` (Wayland) **ou** `xclip` (X11) | ler/escrever a área de transferência | sync de arquivos/apps funciona; clipboard fica inerte |

O Gradle vem pelo Wrapper (`./gradlew`) — não instale `gradle`.
SQLite, mDNS e HTTP são bibliotecas em JAR dentro do próprio build (nenhum
`libsqlite`/`avahi` é exigido em runtime).

### Opcional: rede privada (AP do PC)

| Pacote (Arch) | Para quê |
| --- | --- |
| `hostapd` | sobe o Wi‑Fi oculto do PC |
| `dnsmasq` | DHCP + DNS para o celular que entra no AP |
| `iw` | cria/remove a interface `atena-ap` e descobre o `phy` |
| `iptables` | NAT e liberação do forward; também detecta regras do `ufw` |
| `networkmanager` (`nmcli`) | só se o NM estiver ativo: evita ele derrubar a `atena-ap` |

O `ap up` precisa de **root** (interface, `ip_forward`, iptables) e chama
`sysctl -w net.ipv4.ip_forward=1`. Sem esses pacotes o sync normal continua
funcionando; só o `ap up` falha, e a mensagem diz qual pacote instalar (nada é
instalado automaticamente).

### Opcional: build da GUI e integração com o desktop

| Pacote (Arch) | Para quê |
| --- | --- |
| `gtk-update-icon-cache`, `update-desktop-database` | cache do ícone e do menu |
| `libglvnd`, `freetype2`, `fontconfig`, `libx11` | já vêm em desktop KDE; o Compose Desktop precisa para abrir janela |

### Opcional: mDNS entre PCs

| Pacote | Para quê |
| --- | --- |
| `avahi` | se já estiver rodando, divide a porta 5353 com o jmDNS embutido |

O discovery não depende do Avahi (o daemon embute `jmdns`), mas a porta UDP
`5353` precisa estar livre ou compartilhada. Se o mDNS for bloqueado na rede, o
`LanPresence` (presença no hub + probe TCP) assume. Desligar de vez:
`ATENA_SYNC_DISABLE_MDNS=1`.

### Instalação dos pacotes

```bash
sudo pacman -S --needed jdk-openjdk
# opcional, só para o AP privado
sudo pacman -S --needed hostapd dnsmasq iw iptables
```

### Verificar o ambiente

O instalador sabe conferir tudo (não instala nada; sai ≠ 0 se faltar o obrigatório):

```bash
cd atena-sync
./install.sh --check
```

Saída típica:

```text
==> Obrigatório
  ok    java 21.0.12.1
==> Opcional: rede privada (AP do PC)
  ok    hostapd
  ok    dnsmasq
  ok    iw
  ok    iptables
  ok    nmcli
```

Checagem manual, se preferir:

```bash
for c in java hostapd dnsmasq iw iptables; do
  printf '%-10s' "$c"
  command -v "$c" >/dev/null && echo ok || echo falta
done
java -version
```

## Compilar

Cada pasta tem build próprio; rode de dentro dela.

```bash
cd atena-sync

./gradlew build        # compila + testes
./gradlew test         # só os testes
./gradlew installDist  # binário em build/install/atena-sync/bin/atena-sync
```

Os testes incluem o estado por destino do `StreamReplicationTracker`: confirmação
LAN não limpa o hub, edições LAN frequentes não adiam o hub, mudança durante a
rodada permanece pendente, falha incrementa backoff sem confirmar e o estado
persiste entre reinícios.

GUI KDE:

```bash
cd atena-sync/linux-arch-kde

./gradlew :app:createDistributable
# saída: app/build/compose/binaries/main/app/atena-sync-ui/
```

Rodar sem instalar (desenvolvimento):

```bash
cd atena-sync && ./gradlew run
```

## O que vem no binário (e o que não vem)

Nada pede instalação no meio do build. O que sai do `./gradlew` é autocontido no
que é biblioteca, e **não** embute ferramenta de sistema.

| Item | Daemon (`installDist`) | GUI (`createDistributable`) |
| --- | --- | --- |
| Tamanho | ~31 MB (`bin/` + `lib/`) | ~145 MB |
| Bibliotecas (Ktor, kotlinx, jmdns, SQLite…) | sim, JARs em `lib/` | sim |
| `libsqlitejdbc.so` | **dentro** do JAR, para Linux x86_64/aarch64/arm/riscv64/ppc64 | idem |
| Runtime Java | **não** — usa o `java` do sistema (21+) | **sim** — `lib/runtime/` (~85 MB, jpackage) |
| `hostapd`/`dnsmasq`/`iw`/`iptables` | **não** | **não** |

Consequências práticas:

- o daemon precisa de `java` 21 no `PATH` (ou `JAVA_HOME`); a GUI não precisa,
  porque leva o próprio runtime;
- `ap up` executa `ip`, `iw`, `hostapd`, `dnsmasq`, `iptables` e `sysctl` como
  **processos externos**, com root. Não são embutidos de propósito: precisam
  casar com o kernel/driver da máquina e são pacotes da distro (o
  `hostapd`/`dnsmasq` mudam de comportamento entre versões);
- faltando ferramenta, o `ap up` **não** instala nada — falha dizendo o pacote:

```text
AP não subiu: faltam ferramentas do sistema: hostapd — instale com:
  sudo pacman -S --needed hostapd
```

- o sync normal (LAN + hub, sem AP) não usa nenhuma delas.

## Instalar (Linux)

```bash
cd atena-sync
./install.sh --check            # confere dependências (não instala)
./install.sh                    # build + install + autostart
```

```bash
./install.sh uninstall          # remove binário/autostart; preserva dados
./install.sh uninstall --purge  # também apaga config/DB
```

Autostart: `~/.config/autostart/atena-sync.desktop`.
Console no menu: **Atena Sync** / **Atena Sync — console** (app Compose em
`~/.local/opt/atena-sync-ui/`).
Dados: `~/.local/share/atena-sync/`. Daemon: `~/.local/opt/atena-sync/`.

A GUI tem três menus (estilo KDE): **Dashboard** (gráfico de syncs), **Sync**
(dispositivos linkados, pedidos, token manual, transportes) e **Apps**.

**Reiniciar daemon** fica no Dashboard e em **Sync → Serviço local**. O botão
pára o daemon (unit de usuário quando existir) e sobe de novo pelo launcher
instalado, esperando o `/health` responder antes de dizer que deu certo — serve
para quando o processo fica preso ou perde o mDNS. No celular, o mesmo botão
aparece no card principal (quando o serviço está fora) e em **Diagnóstico**:
fecha o servidor Ktor/NSD e abre outro sem derrubar a notificação de serviço em
primeiro plano.

### Arch Linux (AUR)

Dois pacotes; ambos instalam daemon, GUI, unit de usuário e atalhos em `/usr`:

| Pacote | O que faz |
| --- | --- |
| `atena-sync-bin` | baixa o tarball pronto do release |
| `atena-sync` | compila do tag com o cache offline do Gradle |

```bash
yay -S atena-sync-bin       # ou: paru -S atena-sync-bin
atena-sync-setup            # habilita/suba o daemon do usuário
```

O `atena-sync-setup` existe porque o `pacman` roda como root e não consegue
`systemctl --user`. Ele confere o Java, habilita `atena-sync.service`, espera o
`/health` e mostra o token.

```bash
atena-sync --version                              # versão instalada
systemctl --user status atena-sync                # estado do daemon
sudo /usr/bin/atena-sync ap up --peer <deviceId>  # AP privado (root)
```

Quem já usava `./install.sh` deve rodar `./install.sh uninstall` antes: dois
daemons disputam as portas 18765/18766. O `install.sh` agora se recusa a rodar
com o pacote instalado.

Detalhes de empacotamento (PKGBUILD, release, limitações) em
[`packaging/README.md`](packaging/README.md).

## Usar

O `install.sh` já sobe o daemon e registra o autostart. Comandos do dia a dia:

```bash
# está de pé?
curl -s http://127.0.0.1:18765/health

# token + URL para apontar os apps
curl -s http://127.0.0.1:18765/v1/setup

# links disponíveis e auditoria → / ← (use o token do /v1/setup)
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/links

# subir/derrubar o AP privado do PC (root; sudo não acha ~/.local/bin)
sudo "$HOME/.local/bin/atena-sync" ap up --peer <deviceId-do-celular>
sudo "$HOME/.local/bin/atena-sync" ap down
atena-sync ap status
```

| Endereço | Uso |
| --- | --- |
| `http://127.0.0.1:18765` | apps locais (loopback) |
| `http://<ip-do-pc>:18766` | peers na LAN/AP |
| `~/.local/share/atena-sync/` | SQLite, logs (`daemon.log`), leases do AP |
| `~/.local/opt/atena-sync/` | binário do daemon |
| `~/.local/opt/atena-sync-ui/` | GUI |

Rodando pela GUI:

```bash
atena-sync-ui
```

Reiniciar depois de atualizar:

```bash
cd atena-sync && ./install.sh
```

Log quando algo não sobe:

```bash
tail -f ~/.local/share/atena-sync/daemon.log
```

## Segurança

O que existe hoje, sem promessa além disso:

| Item | Estado |
| --- | --- |
| token | 128 bits, `Authorization: Bearer`, comparação em tempo constante; toda rota de dado exige |
| LAN (Wi‑Fi/Ethernet) | **HTTP sem TLS** — a confidencialidade é a da sua rede |
| AP privado | **WPA3‑SAE** (fallback WPA2), SSID oculto, PMF, PSK derivada do token |
| Hub | **HTTPS** com certificado validado; o servidor do hub vê o conteúdo em claro |
| pareamento | secret de uso único no `/v1/pair/pull`; sem ele, o `deviceId` do mDNS não entrega token |
| clipboard sensível | item marcado como `secret` não é guardado nem enviado |
| em repouso | `atena-sync.db`, blobs e histórico **sem criptografia** |

Consequências práticas:

- Rede de casa com WPA2 é aceitável **se** você confia em todos os aparelhos
  dela: em WPA2‑PSK qualquer cliente que saiba a senha consegue ler o tráfego
  dos outros e capturar o bearer token.
- Wi‑Fi pública, hotel, coworking: use o **AP privado** (WPA3) ou o **hub**
  (HTTPS). Não deixe o LAN em HTTP exposto nesses lugares.
- Quem tem o token tem o daemon: notas, clipboard, arquivos e pareamento.
  Para trocar: `curl -X PUT http://127.0.0.1:18765/v1/token -H 'Content-Type: application/json' -d '{"token":"NOVO_TOKEN"}'`.
  Jotter e Agenda releem o token do daemon sozinhos no próximo ciclo.
- Não há E2EE: no hub, o operador do servidor lê o conteúdo.

## Pareamento (LAN, sem colar token)

1. PC e celular na **mesma Wi‑Fi**, com Atena Sync aberto nos dois.
2. No **celular**: quando o PC aparecer, toque em **Linkar dispositivos**.
3. No **PC**: abra a GUI → **Sync → Pedidos** → **Aceitar**.
4. O celular passa a usar o token do PC. Jotter/Agenda locais já adotam o daemon.

Link manual: **Sync → Manual** (colar o mesmo token nos dois) ou
`PUT /v1/token` no loopback.

API (loopback, exceto `offer`/`complete`/`pull` na LAN):

| Rota | Papel |
| --- | --- |
| `GET /v1/pair/status` | peers + linkados + inbox + outgoing |
| `POST /v1/pair/request` | Linkar (envia offer ao peer) |
| `POST /v1/pair/accept` | Aceitar pedido |
| `POST /v1/pair/reject` | Recusar |
| `POST /v1/pair/offer` | peer→peer (LAN) |
| `POST /v1/pair/complete` | peer→peer com token compartilhado |
| `GET /v1/pair/pull?deviceId=&secret=` | requester busca aceite (se firewall bloquear push); o `secret` é obrigatório |
| `GET /v1/sync-history` | amostras in-memory para o gráfico do Dashboard |
| `PUT /v1/token` | trocar token (só loopback) |

Caminho legado (opcional): `ATENA_SYNC_TOKEN=…` no install.

## Contrato local (apps → sync)

Contrato do **bus universal** (instances/markers/eventos/messaging): ver
[CONTRACT.md](CONTRACT.md). Abaixo, mapa rápido das rotas.

| Rota | Auth | Papel |
| --- | --- | --- |
| `GET /health` | não | daemon vivo |
| `GET /` | só loopback | página HTML de fallback |
| `GET /v1/status` | loopback livre; LAN com Bearer | mesmo conteúdo em JSON |
| `GET /v1/modules` | loopback livre | estado dos módulos voláteis (`state`, `policy`, `reason`, `holds`, `activations`, `lastError`) |
| `GET /v1/setup` | só loopback | token + URL |
| `GET /v1/sync-history` | loopback livre; LAN com Bearer | histórico curto de syncs |
| `PUT /v1/token` | só loopback | definir token compartilhado |
| `GET /api/v1/ping` | Bearer | ping |
| `POST /api/v1/sync` | Bearer | **Sync Adapter** push+pull jotter |
| `POST /api/v1/tools/agenda/sync` | Bearer | **Sync Adapter** agenda |
| `POST /api/v1/tools/agenda/timers/sync` | Bearer | **Sync Adapter** timers |
| `GET /v1/apps` | Bearer | streams universais locais |
| `GET`/`POST`/`DELETE /v1/apps/{app_id}/{atena_id}` | Bearer | snapshot LWW / tombstone |
| `PUT`/`GET`/`HEAD`/`DELETE /v1/apps/{app_id}/{atena_id}/blobs/{nome}` | Bearer | arquivos do stream |
| `POST /v1/streams/refresh` | Bearer | round de replicação imediato (pares + hub) |
| `GET /v1/links` | Bearer | canais ranqueados + auditoria `→`/`←` |
| `GET /v1/peers` | Bearer | peers mDNS |
| `POST /v1/peer/probe` | Bearer | prova ida **e** volta (peer chama de volta) |
| `GET /v1/ap` | loopback livre; LAN com Bearer | status + SSID/PSK reais quando hospeda (derivados caso contrário) + `link` de conexão (`psk`/`link` só loopback) |
| `GET`/`PUT /v1/ap/settings` | loopback livre; LAN com Bearer | liga/desliga auto-connect e define o papel (`auto`, `host`, `join`) |
| `POST /v1/ap/up` `/down` | só loopback, root | sobe/derruba o AP privado |
| `GET`/`PUT /v1/hub` | Bearer | fallback internet |
| `GET`/`PUT /v1/transports` | Bearer (PUT só loopback) | toggles de transporte |
| `POST`/`GET`/`DELETE /v1/instances…` | Bearer (escrita só loopback) | register / list / markers |
| `GET`/`POST /v1/discover` | Bearer | instances por marker/device |
| `GET /v1/devices` | Bearer | device local + peers |
| `GET /v1/events` | Bearer, só loopback | long-poll de eventos |
| `GET`/`POST`/`DELETE /v1/grants…` | Bearer, só loopback | permissões de messaging |
| `POST /v1/bus/send` `/broadcast` | Bearer, só loopback | envio opaco |
| `GET /v1/bus/inbox` `POST /ack` | Bearer, só loopback | subscribe/pull |
| `POST /v1/bus/deliver` | Bearer | entrega peer→peer na LAN |

## Módulos voláteis (sob demanda)

O núcleo (SQLite, blobs, rotas HTTP, streams) sobe sempre; watchers, sockets e
clientes de rede viram módulos coordenados pelo `ModuleSupervisor`. Eles param
quando ficam ociosos e voltam na demanda, sem perder o estado persistente:

| Módulo | Política | Quando roda |
| --- | --- | --- |
| `legacy_agenda_import` | `one_shot` | uma vez no boot |
| `clipboard` | `on_demand` | pedido local, peer disponível ou hub configurado; para após 30 s sem uso (5 s em `STANDBY` antes) |
| `notifications` | `on_demand` | mesmo ciclo do clipboard |
| `screenshots` (Android) | `on_demand` | permissão/pedido local |
| `mdns` | `on_config` | discovery ligado e transporte `lan` ativo |
| `ap_auto` | `on_config` | `ap_auto_connect` ligado, papel AP efetivo e peer pareado |
| `hub` | `on_config` | URL e token do hub configurados |
| `legacy_hub` | `on_config` | `ATENA_SYNC_LEGACY_HUB=1` |

`GET /v1/modules` (e `modules` em `GET /v1/status`) mostra o estado atual. O
monitor só acorda por transição, demanda de API, mudança de configuração ou
peer; sem nada ativo ele fica suspenso em vez de fazer polling. Requisições em
andamento contam como `inFlight` e impedem o stop; falhas de um módulo ficam
isoladas com backoff e `lastError`, sem derrubar o core.

## Rede privada (SSID único, sem digitar senha)

O PC hospeda um Wi‑Fi concorrente (AP + STA no mesmo rádio) com NAT para a
internet que ele já usa. Nome e senha são **derivados** do token de pareamento e
dos dois `deviceId` (HKDF/HMAC-SHA256): os dois lados chegam no mesmo
`atena-xxxxxx` + senha WPA3/SAE, e nada precisa ser digitado.

```bash
# no PC (precisa root; hostapd + dnsmasq + iw)
sudo "$HOME/.local/bin/atena-sync" ap up --peer <deviceId-do-celular>
sudo "$HOME/.local/bin/atena-sync" ap down
atena-sync ap show --peer <deviceId-do-celular>
atena-sync ap status
```

No celular: **Sync → Dispositivos → “Conectar sem senha”**. O app registra uma
`WifiNetworkSuggestion` oculta com WPA3-SAE; o Android pede uma autorização única
e depois entra sozinho.

### Conexão automática e direção do AP

Em **Rede privada** (celular e GUI do PC) há **Conexão automática do AP** e o
papel deste aparelho:

| Papel | Efeito |
| --- | --- |
| `auto` | usa os toggles de transporte (`ap_host`, `ap_join`) como antes |
| `join` | este aparelho só entra no AP do par (celular não cria hotspot) |
| `host` | este aparelho só hospeda o AP para o par |

Com o celular em `join` e o PC hospedando, o celular entra no Wi-Fi do PC e usa
a internet dele como ponte: o PC já sobe `hostapd` + `dnsmasq` + `ip_forward` +
`MASQUERADE`. No sentido inverso, o PC em `join` consulta `/v1/ap` do celular
(quando alcançável na LAN) para obter o SSID/senha do hotspot e conecta via
`nmcli`; no Android, `host` usa `LocalOnlyHotspot` e `join` usa sugestão Wi‑Fi
(auto-connect do sistema) ou `WifiNetworkSpecifier` com `bindProcessToNetwork`
na conexão manual, sem criar AP próprio.

Limitações do auto-host no PC: o `ap up` continua exigindo root (hostapd,
iptables, sysctl), então o daemon precisa rodar elevado ou o AP deve ser
levantado com `sudo atena-sync ap up`; o auto-join do PC roda como usuário.

### Link de conexão (`atena-sync://join`)

`GET /v1/ap` devolve um `link` pronto (só loopback, porque carrega o token):

```
atena-sync://join?ssid=atena-xxxxxx&psk=…&token=…&host=10.42.0.1&port=18766
```

A GUI mostra o link no painel “Rede privada” com **Copiar link**. No celular,
abrir o link adota o token de pareamento e registra o AP oculto na mesma hora —
sem digitar senha. **Trate o link como senha:** quem tiver ele entra no par.

### LAN ou AP: quem decide é a medição

Os dois caminhos ficam no mesmo degrau da escada (custo local zero), então a
escolha por peer é feita em runtime pelo **goodput medido** em cada direção
(`directions.*.bytesPerSec`, mínimo entre `→` e `←`), depois latência e
estabilidade. O caminho mais rápido vence na hora; se ele falhar, o outro assume
no mesmo tick. A descoberta no AP não depende de mDNS: o PC lê os leases do
`dnsmasq` e o celular sonda o gateway (`10.42.0.1`), ambos via `/health`
(`ApPeerProbe`), criando o link `ap:<deviceId>`.

Limites:

- o rádio precisa aceitar AP+STA no **mesmo canal**; canal DFS (5 GHz 52–64,
  100–144) não sobe AP no `mt7921` — o comando recusa com mensagem clara;
- o AP derivado do token (SSID/senha fixos) só é hospedado pelo PC; o Android
  hospeda via `LocalOnlyHotspot` com credenciais geradas pelo sistema;
- com a **Conexão automática do AP** ligada, o daemon tenta hospedar/entrar
  periodicamente; no PC o auto-host ainda depende de root;
- `ap down` remove interface, NAT e regras de firewall.

## Auditoria ida/volta

Cada hop remoto registra as duas direções por link/transporte:

| Campo | Significado |
| --- | --- |
| `directions.outbound` `→` | daqui para o peer (alcance + bytes/itens enviados) |
| `directions.inbound` `←` | do peer para cá (confirmado pelo probe reverso) |
| `ok` | a última tentativa daquela direção funcionou |
| `latencyMs` / `bytes` / `items` / `failures` | métricas acumuladas |
| `bytesPerSec` | goodput suavizado daquela direção (B/s) |

O probe (`POST /v1/peer/probe`) manda o peer **chamar de volta**; firewall
assimétrico (saída liberada, entrada bloqueada) aparece como `← sem retorno` em
vez de passar despercebido. A GUI e o app mostram `→`/`←` por dispositivo.

## Variáveis

| Nome | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_SYNC_LOOPBACK_PORT` | `18765` | API local |
| `ATENA_SYNC_LAN_PORT` | `18766` | peers |
| `ATENA_SYNC_DATA_DIR` | `~/.local/share/atena-sync` | SQLite |
| `ATENA_SYNC_TOKEN` | gerado | pareamento |
| `ATENA_SYNC_HUB_URL` | vazio | fallback hub |
| `ATENA_SYNC_HUB_TOKEN` | vazio | token do hub |
| `ATENA_SYNC_DEVICE_NAME` | hostname | nome no mDNS |
| `ATENA_SYNC_DISABLE_MDNS` | off | desliga discovery |
| `ATENA_SYNC_TRANSPORTS` | `lan,hub_wifi` | bootstrap dos toggles |
| `ATENA_SYNC_LEGACY_HUB` | `1` | ponte Hub dos streams antigos; `0` desliga |
| `ATENA_SYNC_ALLOW_MOBILE_DATA` | `0` | permite rotas celulares (padrão bloqueia) |
| `ATENA_SYNC_ALLOW_METERED` | `0` | permite Wi‑Fi/Ethernet marcada como medida pelo SO |
| `ATENA_SYNC_ALLOW_UNKNOWN` | `0` | permite VPN/rotas sem classificação confiável |
| `ATENA_MAX_SNAPSHOT_KB` | `8192` | teto de um snapshot de stream universal |
| `ATENA_MAX_BLOB_MB` | `256` | teto de um arquivo de stream |
| `ATENA_SYNC_NOTIFICATIONS` | `1` | liga/desliga espelhamento de notificações; `0` desliga |
| `ATENA_SYNC_NOTIFICATIONS_HISTORY` | `300` | quantas notificações guardar no histórico |
| `ATENA_SYNC_NOTIFICATIONS_AUTOAPPLY` | `1` no PC, `0` no celular | exibir o que chega do par (celular é só-envio) |
| `ATENA_SYNC_NOTIFICATIONS_CAPTURE` | `0` no PC, sempre ligado no celular | publicar as notificações locais do desktop; `1` religa o PC → celular |
| `ATENA_SYNC_CLIPBOARD` | `1` | liga/desliga o clipboard; `0` desliga |
| `ATENA_SYNC_CLIPBOARD_MAX_BYTES` | `26214400` (25 MiB) | teto por item; acima disso só o metadado |
| `ATENA_SYNC_CLIPBOARD_HISTORY` | `200` | itens mantidos no SQLite |
| `ATENA_SYNC_CLIPBOARD_AUTOAPPLY` | `1` | escrever no clipboard local o que chega do par |
| `ATENA_AP_COUNTRY` | `BR` | `country_code` do hostapd (AP privado) |
| `ATENA_SYNC_INBOX_POLL_MS` | `1000` | de quanto em quanto tempo a fila de relay é consultada quando o socket está fora (piso 250) |
| `ATENA_SYNC_INBOX_WS` | `1` | mantém um WebSocket aberto para ser acordado pelo hub; `0` deixa só o poll |

## Android

O módulo [`android/`](android) empacota o mesmo papel como serviço em primeiro
plano (API loopback + LAN + toggles na MainActivity). Build e instalação:

```bash
cd atena-sync/android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Depois de reiniciar o celular

O serviço volta sozinho: o `BootReceiver` reage a `BOOT_COMPLETED` (e a
`MY_PACKAGE_REPLACED`, para sobreviver a uma atualização). Dois pontos:

- **Só depois do primeiro desbloqueio.** O Android entrega `BOOT_COMPLETED`
  após o usuário desbloquear; até lá o sync não sobe.
- **O tipo do serviço é `specialUse`, não `dataSync`.** Desde o Android 15 um
  `dataSync` não pode ser iniciado a partir de `BOOT_COMPLETED`, e ainda tem
  teto de 6 h por 24 h — o clipboard morreria no meio do dia.

Em ROMs Oppo/OnePlus (ColorOS/OxygenOS) o sistema pode vetar a inicialização.
O caminho menos destrutivo (sem root e sem reset) é o guia no app:

**Dashboard → Manter vivo** — cada item diz o *porquê*, o *que fazer*, e o
botão abre a tela certa (notificações, bateria, auto-start OEM, acesso a
notificações, info do app para travar nos recentes). Na primeira abertura com
algo pendente o console já cai nessa aba.

| Ajuste | Onde (se preferir manual) |
| --- | --- |
| notificações do app | Configurações → Apps → Atena Sync → Notificações |
| inicialização automática | Configurações → Apps → Atena Sync → **Permitir inicialização automática** |
| bateria sem restrição | Configurações → Apps → Atena Sync → Bateria → **Sem restrições** |
| travar nos recentes | Recentes → ícone do Atena Sync → cadeado / Bloquear |

Com o app em `allowlist` de bateria, o Android também o mantém fora do Doze.
Se o serviço sumir do log, abra o app uma vez: ele religa e o `BootReceiver`
volta a disparar.

### Copiar arquivo (o teclado não abre)

Gerenciador de arquivos não abre campo de texto, então o IME nunca vê a cópia.
Dois caminhos cobrem isso:

| Onde | Como |
| --- | --- |
| PC → celular | copiar o arquivo (Dolphin etc.) já transfere o **arquivo**, não o caminho: o watcher vê o `text/uri-list`, lê o arquivo do disco e manda por blob |
| celular → PC | copie o arquivo e **abra o Atena Sync**: ao voltar ao primeiro plano o app lê o clipboard (URI incluído) e envia; a aba **Clipboard** tem o botão **Enviar clipboard agora** |

No celular o arquivo recebido vai para `Pictures/atena-recebidos` (imagem) ou
`Download/atena-recebidos` (resto) e o clipboard aponta para o
`content://media/...` dessa cópia, não para um `FileProvider` do app: WhatsApp e
outros apps recusam URI de outro app e mostram "algo de errado com este
arquivo". A notificação tem o botão **Compartilhar**, que abre o share sheet
com o arquivo — colar um `.zip`/`.csv` no campo de texto não é suportado pelo
app de destino, compartilhar é.
| celular → PC (arquivo específico) | **Compartilhar** no gerenciador/galeria → **Atena Sync** |

Android 10+ só deixa o app em primeiro plano ler o clipboard; não existe leitura
em segundo plano, nem com serviço em primeiro plano.

Arquivo recebido no celular é aplicado no clipboard (para colar) e também
exportado para `Download/atena-recebidos/` via MediaStore, com deduplicação por
nome+tamanho. Em Android 8/9, sem `WRITE_EXTERNAL_STORAGE`, a cópia extra fica
em `Android/data/com.openappslabs.sync/files/Download/atena-recebidos/`.

### Teste LAN com o PC

1. PC e celular na **mesma Wi‑Fi**.
2. No PC, Atena Sync rodando; pegue o token:
   `curl -s http://127.0.0.1:18765/v1/setup`
3. Abra **Atena Sync** no celular → cole o token → **Aplicar token e reiniciar**.
4. Deixe LAN ligado; hub Wi‑Fi opcional.
5. Instale/abra o **Jotter** (ou Agenda) no celular — ele adota `127.0.0.1:18765`.
6. No PC abra a GUI (**Atena Sync**): em **Sync → Dispositivos** deve aparecer o celular;
   canal preferido `lan · …`.
7. Crie uma nota num lado → **Sincronizar agora** no outro.

### Teclado Atena (celular → PC)

A leitura do clipboard no Android acontece no teclado, que é um fork do
[HeliBoard](https://github.com/HeliBorg/HeliBoard) v4.2 (GPL-3.0, créditos e
licença do projeto original preservados) mantido em repositório separado:
[`Pilha-DS/atena-keyboard`](https://github.com/Pilha-DS/atena-keyboard). Ele não
faz parte do build deste projeto.

- Fala apenas com `127.0.0.1:18765`, então o app **Atena Sync** precisa estar
  rodando no celular; o token vem de `/v1/setup` (chamada de loopback), sem tela
  de configuração.
- Com o teclado em uso, cada texto copiado é publicado em
  `/v1/clipboard/publish` e aparece no PC.
- Se o texto foi copiado com o teclado fechado, ele é enviado quando o teclado
  aparece (é o único momento em que o Android deixa o IME ler o clipboard).
  Copiar e nunca abrir o teclado não sincroniza — limitação do Android 10+.
- Ao abrir o teclado, se o Sync estiver morto o IME dispara
  `com.openappslabs.sync.action.WAKE` (activity invisível) para subir o
  serviço — útil no ColorOS sem abrir o app Sync.

O mesmo `WAKE` é usado pelos apps: antes de cada rodada de sync, o Jotter e a
Agenda checam `/health` e, se o daemon está parado, pedem que ele suba pelo
`AtenaSyncWaker` do `atena-sdk-android`. Vale só com o app em primeiro plano
(o Android 10+ bloqueia abrir Activity em background); com o app fechado, quem
religa o daemon é o próprio Sync, não o app.
- Cleartext liberado só para `127.0.0.1`/`localhost`, via
  `network_security_config.xml` do fork; nenhum outro host fala HTTP puro.
- O painel de clipboard do teclado ganha uma faixa **Atena** com os últimos
  textos vindos do PC; tocar cola.
- Só texto: imagem e arquivo saem pelo share sheet do app de sync.

```bash
git clone git@github.com:Pilha-DS/atena-keyboard.git
cd atena-keyboard
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/HeliBoard_4.2-release.apk
```

Depois ative o teclado em **Configurações → Sistema → Teclados**.

## O que não entra nesta fase

Wi‑Fi Direct, Bluetooth, Docs, compartilhamento de tela, QR pairing, HLC.

## Licença

GNU GPL v3.0 — ver [`LICENSE`](LICENSE).
