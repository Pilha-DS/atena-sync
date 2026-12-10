# Atena Sync — contrato v0 (bus universal)

Texto para apps que falam com o daemon em `http://127.0.0.1:18765`.
Auth: `Authorization: Bearer <token>` (mesmo token de pareamento).

## Identidade

| Conceito | Onde vive | Papel |
| --- | --- | --- |
| `device_id` | meta do daemon | aparelho físico/VM |
| `instance_id` | tabela `instances` | processo/app no aparelho |
| `markers` | `instance_markers` | capacidades (`atena.notes`, `atena.agenda`, …) |
| token | meta `auth_token` | pareamento entre daemons |

Markers **não** concedem acesso. Entrega entre peers exige **grant** explícito
`(local_instance, remote_device[, remote_instance][, marker])`.

Markers canônicos (v0):

| Marker | App |
| --- | --- |
| `atena.notes` | Jotter |
| `atena.agenda` | Agenda (eventos) |
| `atena.agenda.timers` | Agenda (timers) |

## Ciclo de vida (instances)

1. App sobe → `GET /v1/setup` (loopback) → obtém token + URL.
2. App registra → `POST /v1/instances` (só loopback):

```json
{
  "instanceId": "jotter-<stable-id>",
  "name": "Jotter",
  "markers": ["atena.notes"],
  "enabled": true
}
```

3. Descoberta → `GET /v1/discover?marker=atena.notes` ou `POST /v1/discover`.
4. Atualiza markers → `PUT /v1/instances/{id}/markers`.
5. Sai → `DELETE /v1/instances/{id}` (opcional; órfãos não quebram sync legado).

Lista local (também usada por peers na LAN): `GET /v1/instances`.
Dispositivos: `GET /v1/devices` (local + peers mDNS).

## Eventos (loopback)

`GET /v1/events?since=<id>&wait=<ms>`

- Long-poll: se não há eventos, espera até `wait` (máx. 30000; `0` = imediato).
- Sequência **process-local** (reinicia com o daemon).
- Tipos: `instance.registered`, `instance.removed`, `instance.available`,
  `instance.unavailable`, `markers.updated`, `device.connected`,
  `device.disconnected`, `permissions.updated`, `message.received`,
  `message.delivered`, `transport.changed`.

Resposta:

```json
{ "events": [{ "id": 1, "type": "device.connected", "at": 0, "payload": "{...}" }], "nextSince": 1 }
```

## Messaging opaco (Fase B)

| Rota | Papel |
| --- | --- |
| `POST /v1/grants` | cria grant (loopback) |
| `GET /v1/grants` | lista grants |
| `DELETE /v1/grants/{id}` | revoga |
| `POST /v1/bus/send` | envia para uma instance |
| `POST /v1/bus/broadcast` | envia a todas com o marker |
| `GET /v1/bus/inbox?toInstanceId=` | subscribe/pull |
| `POST /v1/bus/ack` | marca entregue |
| `POST /v1/bus/deliver` | peer→peer (LAN; autenticado) |

Payload: `contentType` + `payloadBase64`. O daemon **não interpreta**.
Encaminhamento remoto usa a escada LAN já existente (`ConnectionManager` /
peers mDNS); hub ainda não transporta o bus.

## Streams universais (Atena Protocol v1)

O contrato canônico — identidade, envelope, revisão, LWW, 409, tombstones,
blobs e limites — está em [`PROTOCOL.md`](https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md). O mesmo contrato
existe no hub (`/api/v1/apps/…`) e no daemon (`/v1/apps/…`).

| Rota | Papel |
| --- | --- |
| `GET /v1/apps` | streams locais (GUI + negociação entre pares) |
| `GET /v1/apps/{app_id}/{atena_id}` | snapshot atual; `ETag` / 304 |
| `POST /v1/apps/{app_id}/{atena_id}` | push; LWW e `baseRevision` → 409 |
| `DELETE /v1/apps/{app_id}/{atena_id}` | tombstone |
| `PUT`/`GET`/`HEAD`/`DELETE /v1/apps/{app_id}/{atena_id}/blobs/{nome}` | arquivos do stream |

Auth: o Bearer do pareamento, igual ao resto do daemon. Não há `user_id` — o
daemon pertence a uma pessoa e o token isola o aparelho.

O daemon guarda o snapshot como JSON opaco (`app_streams`), replica por
`AppReplication` usando a escada LAN/AP e **não** consulta o hub nesse caminho.
No empate de `updatedAt`, vence o `originDeviceId` lexicograficamente maior.

## Sync Adapter legado (intacto)

Apps atuais continuam em:

| Stream | Rotas |
| --- | --- |
| jotter | `POST /api/v1/sync`, `POST /v1/streams/jotter/sync` |
| agenda | `POST /api/v1/tools/agenda/sync`, `POST /v1/streams/agenda/sync` |
| agenda-timers | `POST /api/v1/tools/agenda/timers/sync`, `POST /v1/streams/agenda-timers/sync` |

Essas rotas mantêm réplica LWW + cursores. Cada stream é registrado separadamente
no status: `GET /v1/status` → `streams[]` com `id`, `lastSyncAt`, `lastOk`,
`lastVia`, `lastTarget`, `lastErrorAt` e `lastError` (texto da última falha, em
uma linha). Uma falha na agenda não aparece mais como erro no jotter, e o
próximo sucesso só devolve `lastOk` para `true` — o motivo continua em
`lastError` para diagnóstico. A migração dos apps para markers +
messaging é **opt-in** (feature flag no cliente); aposentar a réplica só depois
que o caminho novo estiver estável.

## Feature flag nos apps

| Preferência | Default | Efeito |
| --- | --- | --- |
| `busMessagingEnabled` | `true` | Com daemon local: tenta sync opaco (discover + `send`/`inbox`). Se houver peers do marker e entrega remota OK, **pula** o Sync Adapter nessa rodada. Sem peers / falha → cai no `POST /api/v1/sync` (e rotas agenda). `ATENA_BUS_MESSAGING=0` força só adapter. |

Réplicas LWW no daemon **permanecem** como caminho de compat (adapter + hub). Remoção só depois do bus P2P estável em produção.

## Envelope opaco (apps)

| content-type | App |
| --- | --- |
| `application/vnd.atena.jotter.sync+json` | Jotter (`notes` + `deletions`) |
| `application/vnd.atena.agenda.sync+json` | Agenda eventos |
| `application/vnd.atena.agenda.timers.sync+json` | Agenda timers |

## Comandos assinados (`control` / `controlres`)

Canal para o Jarvis do servidor **comandar este PC** sem VPN, sem porta aberta
e sem que um token do hub vazado vire execução de código. O transporte é a fila
de relay do hub (`/api/v1/relay/{deviceId}`); o que autoriza é uma assinatura
Ed25519 verificada aqui, com a chave pública em
`$XDG_CONFIG_HOME/atena-sync/commands.pub`.

**Direção única de risco:** só o pedido é assinado. A resposta (`controlres`)
não é, porque só relata o que aconteceu, não muda nada, e vem amarrada ao `id`
que quem pediu gerou.

### Frame

| Campo | Valor |
| --- | --- |
| `kind` | `control` (pedido) / `controlres` (resposta) |
| `payload` (pedido) | `<base64(signature)>.<JSON compacto>` |
| `payload` (resposta) | JSON puro |
| `toDeviceId` | `<deviceId do PC>.relay` / `<replyTo>.relay` |

A assinatura cobre **exatamente os bytes** do JSON que vão depois do primeiro
`.`. Base64 é o alfabeto padrão (com `=`), o mesmo de `Base64.getDecoder()`.

### Pedido (JSON assinado)

```json
{
  "op": "control",
  "id": "uuid do pedido",
  "action": "status",
  "args": {},
  "ts": 1765376400000,
  "replyTo": "jarvis-mcp"
}
```

| Campo | Regra |
| --- | --- |
| `id` | uuid; ids já aceitos são memorizados (últimos 256) e repetição é descartada |
| `action` | só o que está na lista de ações; o resto é recusado com motivo |
| `args` | objeto; cada ação lê o que precisa e trunca o tamanho |
| `ts` | epoch ms; fora de **240 s** do relógio local é recusado (replay de fila) |
| `replyTo` | inbox `<replyTo>.relay` onde a resposta é depositada |

### Resposta (JSON puro)

```json
{
  "op": "controlres",
  "id": "o mesmo do pedido",
  "action": "status",
  "ok": true,
  "error": "",
  "data": {},
  "ts": 1765376401234
}
```

`ok: false` traz `error` em pt-BR, pronto para ser dito ao usuário.

### Ações (Fase 0)

| Ação | `args` | `data` |
| --- | --- | --- |
| `status` | — | `hostname`, `deviceId`, `deviceName`, `os`, `osVersion`, `arch`, `user`, `uptimeSeconds`, `loadAverage1`, `memoryTotalBytes`, `memoryFreeBytes`, `lanIp`, `dataDirFreeBytes`, `commandsEnabled`, `timestamp` |
| `notify` | `title` (≤120), `body` (≤1000), `urgency` (`low`/`normal`/`critical`) | `shown` |

Nada aqui é segredo: `status` existe para decidir se é a máquina certa e se há
espaço; `notify` mostra um aviso no desktop (`notify-send`/`gdbus`).

### Como ligar

1. No servidor: `atena-mcp --gen-keys` cria `commands.key`/`commands.pub`.
2. Copie `commands.pub` para o PC em `~/.config/atena-sync/commands.pub`.
3. No `config.toml` do `atena-mcp`, aponte `[pc].device_id` para o id deste
   daemon (o mesmo que o hub lista).

Sem o arquivo, o daemon fica inerte: aceita o frame, loga em `debug` e não
executa. `ATENA_SYNC_COMMANDS=0` desliga o canal; `ATENA_SYNC_COMMANDS_PUBKEY`
aponta outro caminho para a pública.
