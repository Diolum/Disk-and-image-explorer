#!/bin/sh
# Lance DiskImage Explorer (il faut Java 8 ou plus récent)
# Starts DiskImage Explorer (Java 8 or later is required)
cd "$(dirname "$0")" || exit 1
# "java -version" plutôt que "command -v java" : sur un Mac sans Java, /usr/bin/java existe mais ne fait qu'afficher une erreur.
if ! java -version >/dev/null 2>&1; then
  echo "Java est introuvable : il faut Java 8 ou plus récent. Pour l'installer, taper dans un terminal :"
  echo "Java was not found: Java 8 or later is required. To install it, type in a terminal:"
  echo
  case "$(uname -s)" in
    Darwin)
      if ! command -v brew >/dev/null 2>&1 && [ ! -x /opt/homebrew/bin/brew ] && [ ! -x /usr/local/bin/brew ]; then
        echo '  /bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"'
      fi
      echo "  brew tap bell-sw/liberica"
      echo "  brew install --cask liberica-jdk8-full"
      ;;
    *)
      if command -v apt >/dev/null 2>&1; then echo "  sudo apt install default-jre"
      elif command -v dnf >/dev/null 2>&1; then echo "  sudo dnf install java-latest-openjdk"
      elif command -v pacman >/dev/null 2>&1; then echo "  sudo pacman -S jre-openjdk"
      elif command -v zypper >/dev/null 2>&1; then echo "  sudo zypper install java-21-openjdk"
      else echo "  https://bell-sw.com/pages/downloads/"
      fi
      ;;
  esac
  echo
  echo "Puis relancer. / Then start again."
  exit 1
fi
exec java -jar DiskImageExplorer.jar "$@"
