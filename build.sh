#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
mvn -q -DskipTests clean package
cp target/DrumsMCP.jar target/DrumsMCP.bwextension
mkdir -p "$HOME/Bitwig Studio/Extensions"
cp target/DrumsMCP.bwextension "$HOME/Bitwig Studio/Extensions/DrumsMCP.bwextension"
echo "Built target/DrumsMCP.bwextension and installed to $HOME/Bitwig Studio/Extensions/DrumsMCP.bwextension"
