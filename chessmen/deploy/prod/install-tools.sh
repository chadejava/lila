#!/bin/bash
# play.chess.men: build tools and code for user chessmen. Run as that user:
#   sudo -iu chessmen bash /srv/chessmen/lila/chessmen/deploy/prod/install-tools.sh
# (the first time, before lila is cloned:  sudo -iu chessmen bash /path/to/install-tools.sh)
# Same versions as dev (Bima): sbt via coursier, Node 24.20 + pnpm via nvm.
set -euo pipefail
[ "$(whoami)" = chessmen ] || { echo "Run as user chessmen"; exit 1; }
APP=/srv/chessmen
cd $APP

echo "=== sbt (coursier)"
if [ ! -x "$HOME/.local/share/coursier/bin/sbt" ]; then
  # the JVM launcher of coursier, not the native one: the native build needs AVX2, which older CPUs
  # (INDRA's AMD FX-8320) do not have. Uses the installed Java 21.
  curl -fL https://github.com/coursier/launchers/raw/master/coursier -o cs
  chmod +x cs
  ./cs install --install-dir "$HOME/.local/share/coursier/bin" sbt
  rm -f cs
fi

echo "=== Node 24.20 + pnpm (nvm)"
if [ ! -d "$HOME/.nvm" ]; then
  curl -fsSL https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh | bash
fi
export NVM_DIR="$HOME/.nvm"; . "$NVM_DIR/nvm.sh"
nvm install 24.20.0
nvm alias default 24.20.0
corepack enable
corepack prepare pnpm@latest --activate

echo "=== code (public forks, branch chessmen)"
[ -d lila ] || git clone --branch chessmen https://github.com/chadejava/lila.git lila
[ -d lila-ws ] || git clone --branch chessmen https://github.com/chadejava/lila-ws.git lila-ws
[ -e lila/.sbtopts ] || sed "s/-J-Xmx8g/-J-Xmx6g/" lila/.sbtopts.default > lila/.sbtopts

echo "OK: tools and code ready."
