# Atena Sync — GUI (Linux / KDE)

Console desktop Compose para o daemon Atena Sync. Fala só com
`http://127.0.0.1:18765` (loopback).

## Menus

- **Dashboard** — resumo + gráfico de syncs + auditoria `→`/`←` do link preferido
- **Sync** — dispositivos linkados (com `→` ida / `←` volta por link), pedidos
  Aceitar/Recusar, token manual, transportes e **Rede privada** (SSID único
  derivado do pareamento, ligar/desligar o AP)
- **Apps** — apps que sincronizaram + streams

## Build / instalar

Use o instalador do daemon (também empacota esta GUI):

```bash
cd ..
./install.sh
```

Só a GUI:

```bash
./gradlew :app:createDistributable
# saída: app/build/compose/binaries/main/app/atena-sync-ui/
```

## Requisitos

- JDK 21+ (o build usa o toolchain 21; Gradle vem pelo `./gradlew`)
- Daemon Atena Sync rodando na porta 18765
- Desktop com OpenGL/fontes (`libglvnd`, `freetype2`, `fontconfig`, `libx11`);
  normal em KDE Plasma. Sem eles a janela do Compose não abre
- `gtk-update-icon-cache` e `update-desktop-database` são opcionais (cache do
  menu/ícone após o `install.sh`)
