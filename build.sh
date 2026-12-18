#!/usr/bin/env bash
# Builds build/adaptive-scheduler.jar and build/tests.jar with only the JDK (17+).
# Usage: ./build.sh            build
#        ./build.sh test       build and run the automated test suite
set -euo pipefail
cd "$(dirname "$0")"

command -v javac >/dev/null || { echo "javac not found: install a JDK 17+ (e.g. sudo apt install openjdk-17-jdk)"; exit 1; }

rm -rf build && mkdir -p build/classes build/test-classes
echo "compiling sources..."
javac --release 17 -encoding UTF-8 -Xlint:unchecked -d build/classes $(find src/main/java -name '*.java')
printf 'Main-Class: os.sched.Main\n' > build/manifest.txt
jar cfm build/adaptive-scheduler.jar build/manifest.txt -C build/classes .

echo "compiling tests..."
javac --release 17 -encoding UTF-8 -cp build/classes -d build/test-classes $(find src/test/java -name '*.java')
printf 'Main-Class: os.sched.TestMain\nClass-Path: adaptive-scheduler.jar\n' > build/test-manifest.txt
jar cfm build/tests.jar build/test-manifest.txt -C build/test-classes .

echo "built build/adaptive-scheduler.jar"
if [[ "${1:-}" == "test" ]]; then
  java -ea -jar build/tests.jar
fi
