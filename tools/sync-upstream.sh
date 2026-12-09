#!/usr/bin/env bash
# R08: regularny merge upstream RingLink do forka.
#
# Użycie: tools/sync-upstream.sh
#
# Konflikty rozwiązujemy ręcznie. Po merge zawsze lecą testy — fork dokłada
# funkcje (upload W2, kawa W2b, widżet W1, ustawienia W3-min), więc zmiana w
# upstreamowych plikach BLE/protokołu może je zepsuć po cichu.
set -euo pipefail

cd "$(dirname "$0")/.."

git fetch upstream
git checkout main
git pull --ff-only origin main || true

if ! git merge --no-edit upstream/main; then
    echo
    echo "!! Konflikt przy merge upstream. Rozwiąż ręcznie, potem:"
    echo "   git add -A && git commit && ./gradlew :app:testDebugUnitTest"
    exit 1
fi

echo "== testy po merge =="
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}" ./gradlew :app:testDebugUnitTest
echo
echo "OK. Wypchnij: git push origin main"
