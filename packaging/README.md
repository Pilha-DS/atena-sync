# Empacotamento (AUR)

Dois pacotes para o mesmo software. Ambos instalam o daemon, a GUI, a unit de
usuário, os atalhos, o drop-in do NetworkManager e a licença em `/usr`.

| Pacote | Origem | Quando usar |
| --- | --- | --- |
| `atena-sync-bin` | tarball pronto do release | instalação rápida, sem compilar |
| `atena-sync` | tag do git + cache offline do Gradle | quem quer buildar do fonte |

Os dois declaram `provides=('atena-sync')` e conflitam entre si: instalar um
remove o outro, sem arquivo duplicado no sistema.

## Layout instalado

```text
/usr/bin/atena-sync                     -> ../lib/atena-sync/bin/atena-sync
/usr/bin/atena-sync-ui                  wrapper: sobe o daemon e abre a GUI
/usr/bin/atena-sync-setup               ativa a unit do usuário
/usr/bin/atena-sync-console             log do daemon no terminal
/usr/lib/atena-sync/{bin,lib}           installDist (usa o java do sistema)
/usr/lib/atena-sync-ui/{bin,lib}        jpackage (runtime próprio, ~145 MB)
/usr/lib/systemd/user/atena-sync.service
/usr/share/applications/atena-sync{,-console}.desktop
/usr/share/icons/hicolor/{128,256,512}x.../apps/atena-sync.png
/etc/NetworkManager/conf.d/99-atena-ap.conf   (backup gerenciado pelo pacman)
/usr/share/licenses/atena-sync/LICENSE
```

Por que essa separação: o daemon é pequeno (~30 MB) e usa o JRE do sistema;
a GUI leva o runtime do jpackage porque Compose Desktop depende de uma JVM com
JavaFX/Skiko específica. Nenhum dos dois escreve em `/usr` em tempo de execução.

## O passo por-usuário

O `pacman` roda como root, então `systemctl --user` não funciona no `.install`.
Dois caminhos cobrem isso:

- `post_install` tenta `runuser -u $SUDO_USER -- systemctl --user enable --now`
  (caso típico de `yay`/`paru`, com sessão ativa). Se não houver sessão, cai
  para `systemctl --global enable`, que vale no próximo login.
- `atena-sync-setup` faz o mesmo manualmente, mostra o token e o que falta
  instalar para o AP privado.

## Clipboard PC ↔ celular

O daemon observa a área de transferência e replica texto, imagem e arquivo entre
PC e Android. O pacote já traz a dependência obrigatória:

| Dependência | Tipo | Para quê |
| --- | --- | --- |
| `wl-clipboard` | `depends` | ler/escrever o clipboard em Wayland |
| `xclip` | `optdepends` | ler/escrever o clipboard em sessão X11 |

Sem display (`WAYLAND_DISPLAY`/`DISPLAY` vazio) o daemon sobe normalmente e só
não inicia o clipboard — servidor headless não quebra. Teto por item, histórico
e pausa são controlados por ambiente (tabela completa em
[`../README.md`](../README.md#variáveis)):

| Variável | Padrão | Para quê |
| --- | --- | --- |
| `ATENA_SYNC_CLIPBOARD` | `1` | liga/desliga o clipboard |
| `ATENA_SYNC_CLIPBOARD_MAX_BYTES` | `26214400` | teto por item (acima disso só o metadado) |
| `ATENA_SYNC_CLIPBOARD_HISTORY` | `200` | itens mantidos no SQLite |
| `ATENA_SYNC_CLIPBOARD_AUTOAPPLY` | `1` | aplicar no clipboard local o que chega do par |

Blobs ficam em `~/.local/share/atena-sync/blobs/<sha256>` (dedupe automático) e
o GC mantém no máximo 500 MiB. O teclado que envia do Android é um APK separado
(`atena-keyboard`, fork do HeliBoard) e não entra no pacote.

## Gerar os assets de release

```bash
cd atena-sync
./packaging/release.sh --check      # valida java, zstd, ícones, VERSION
./packaging/release.sh --cache      # tarball do -bin + cache do Gradle
```

Saída em `~/Downloads/atena-builds/` (ou `ATENA_BUILDS_DIR`):

| Arquivo | Pacote |
| --- | --- |
| `atena-sync-<ver>-x86_64.tar.zst` | `atena-sync-bin` |
| `atena-sync-gradle-<ver>.tar.zst` | `atena-sync` (build offline) |
| `SHA256SUMS` | checksums dos dois |

O cache do Gradle existe para o `build()` do pacote fonte não baixar nada: traz
`wrapper/dists` (Gradle 8.13) e `caches/modules-2` (dependências Maven). O
script valida o cache com um build `--offline` em cópia limpa antes de
empacotar, então um cache incompleto falha aqui, não no AUR.

## Publicar (checklist manual, nada automatizado)

1. `git tag -a v0.1.0 -m 'atena-sync 0.1.0'` e envie a tag.
2. Crie o release `v0.1.0` no GitHub e suba os dois `.tar.zst`.
3. Cole os `sha256` do `SHA256SUMS` nos `PKGBUILD` (só no campo do tarball; o
   source git do pacote fonte usa `SKIP`).
4. Regenere os metadados e valide:

```bash
cd atena-sync/packaging/aur/atena-sync-bin && makepkg --printsrcinfo > .SRCINFO
cd ../atena-sync                          && makepkg --printsrcinfo > .SRCINFO
```

5. Teste em chroot limpo (pacote `devtools`):

```bash
cd atena-sync/packaging/aur/atena-sync-bin
extra-x86_64-build
```

6. Suba para o AUR, um repositório por pacote:

```bash
git clone ssh://aur@aur.archlinux.org/atena-sync-bin.git
cp -r packaging/aur/atena-sync-bin/* atena-sync-bin/
cd atena-sync-bin && git add PKGBUILD .SRCINFO atena-sync.install
git commit -m 'add atena-sync-bin 0.1.0'
git push
```

## Checklist antes de cada release

- [ ] `VERSION` em `BuildInfo.kt` bate com a tag e com `pkgver`.
- [ ] `atena-sync --version` responde `atena-sync <ver>` (o `PKGBUILD` falha se não).
- [ ] `sha256sums` do tarball atualizado.
- [ ] `namcap PKGBUILD` e `namcap *.pkg.tar.zst` sem apontamentos.
- [ ] `atena-sync-setup` sobe o daemon e imprime o token.
- [ ] `atena-sync-ui` abre no Wayland e no X11 do KDE.
- [ ] `sudo /usr/bin/atena-sync ap up --peer <id>` sobe e `ap down` limpa.

## Limitações conhecidas

- **AP privado precisa de root.** A unit de usuário não cria interface, não roda
  `hostapd` e não mexe em `iptables`. O caminho é
  `sudo /usr/bin/atena-sync ap up ...` (caminho absoluto importa: `sudo` não tem
  `~/.local/bin` no PATH). O botão de AP da GUI, com o daemon rodando como
  usuário, vai responder que falta root.
- **Só `x86_64`.** O runtime do jpackage é gerado nessa arquitetura. O daemon
  sozinho rodaria em `aarch64` (o SQLite traz `.so` arm), mas o pacote não.
- **Dois daemons.** Se o usuário já rodou `./install.sh`, os binários em
  `~/.local/bin` continuam lá e disputam as portas 18765/18766. O `.install`
  avisa e o `install.sh` agora se recusa a rodar com o pacote instalado.
- **Firewall de terceiros.** `ufw`/`firewalld` podem brigar com as regras de
  `iptables` do AP; nesse caso libere a interface `atena-*` na mão.
- **APK do Android não entra no pacote.** Publique o `.apk` no release e instale
  com `adb install`.
