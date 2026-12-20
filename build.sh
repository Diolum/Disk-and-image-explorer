#!/bin/sh
# Compile DiskImage Explorer pour Java 8 et prépare release/ : le programme prêt à l'emploi et son archive ZIP.
# Il suffit d'un JDK (8 ou plus récent) : le programme n'utilise aucune bibliothèque extérieure.
#
#   ./build.sh
set -e
cd "$(dirname "$0")"
VERSION=1.0
rm -rf build
mkdir build
if javac --release 8 -version >/dev/null 2>&1; then CIBLE="--release 8"; else CIBLE="-source 8 -target 8"; fi
javac -nowarn $CIBLE -encoding UTF-8 -d build src/fr/diolum/diskimage/*.java
cp src/fr/diolum/diskimage/lang_*.txt build/fr/diolum/diskimage/
rm -rf release/DiskImageExplorer
mkdir -p release/DiskImageExplorer
jar cfm release/DiskImageExplorer/DiskImageExplorer.jar manifest.txt -C build .
cp dist/* LICENSE release/DiskImageExplorer/
chmod +x release/DiskImageExplorer/Lancer.command
if command -v zip >/dev/null 2>&1; then
    rm -f "release/DiskImageExplorer_V$VERSION.zip"
    (cd release && zip -qr "DiskImageExplorer_V$VERSION.zip" DiskImageExplorer)
fi
echo "release/DiskImageExplorer/DiskImageExplorer.jar"
