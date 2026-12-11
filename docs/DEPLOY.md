# Wdrożenie na drugiej stacji

Instrukcja od zera: klon repozytorium, build APK, instalacja na telefonie, weryfikacja.
Dotyczy aplikacji z tego repozytorium; serwer Frodo opisany na końcu.

## 1. Co musi być na stacji

| Narzędzie | Wersja | Uwagi |
|---|---|---|
| JDK | 17–21 | używamy 21 (`JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`) |
| Android SDK | `compileSdk 36`, `build-tools` | Android Studio albo cmdline-tools |
| `adb` | platform-tools | do instalacji i logów |
| Gradle | nie trzeba instalować | wrapper: Gradle 8.11.1 |

Bez Android Studio wystarczy SDK + `ANDROID_HOME` (albo `local.properties`, patrz niżej).
Telefon: Android 8+ (`minSdk 26`).

## 2. Klon i SDK

```bash
git clone https://github.com/sabbather/ringlink.git
cd ringlink
```

Jeśli SDK nie jest w `~/Android/Sdk`, wskaż je Gradle'owi:

```bash
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
```

`local.properties` jest w `.gitignore` — nie commituj.

## 3. Klucz podpisu (ważne)

Aplikacja na telefonie jest podpisana **prywatnym kluczem `frodo`**, którego nie ma na GitHubie.
Bez niego build podpisze się kluczem zapasowym z repo (`app/release.keystore`, alias `ringlink`)
i `adb install -r` odmówi z `INSTALL_FAILED_UPDATE_INCOMPATIBLE` — inny podpis to dla Androida
inna aplikacja.

Skopiuj **z maszyny, która już budowała** (to nie idzie przez Git):

```bash
scp tofon@<stara-stacja>:/home/tofon/keys/frodo/release.keystore .
scp tofon@<stara-stacja>:/home/tofon/containers/ringlink/keystore.properties .
```

W `keystore.properties` popraw `storeFile` na **lokalną, bezwzględną** ścieżkę:

```properties
storeFile=/home/<user>/ringlink/release.keystore
storePassword=<hasło>
keyAlias=frodo
keyPassword=<hasło>
```

`keystore.properties` jest w `.gitignore` — trzymaj go poza repozytorium i nie wklejaj do czatu.
Bezpieczna kopia klucza = możliwość aktualizacji istniejącej instalacji bez utraty danych.

## 4. Testy i build

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64   # dostosuj do stacji
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease
```

Gotowy plik: `app/build/outputs/apk/release/app-release.apk`.
Testy powinny przejść w całości — build release'owy ich nie uruchamia.

## 4b. Windows (PowerShell)

Komendy w tej instrukcji są z basha. Na Windowsie różnią się trzy rzeczy: zmienne
środowiskowe, placeholdery i brak `grep`.

```powershell
cd C:\Users\<user>\ringlink
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"   # albo własny JDK 17–21
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

- `VAR=wartość polecenie` to składnia basha. W PowerShell najpierw `$env:JAVA_HOME = "..."`,
  potem osobne polecenie; sprawdź `java -version`. Android Studio ma JDK w podkatalogu `jbr`.
- `<serial>` to **placeholder**, nie dosłowny tekst: wstaw numer z `adb devices -l`
  (np. `100.66.17.125:5555`) albo pomiń `-s`, gdy podłączony jest jeden telefon.
- `grep` nie istnieje w PowerShellu: `adb ... | Select-String lastUpdateTime`.
- W `keystore.properties` ścieżkę zapisz z ukośnikami w prawo (`C:/Users/.../release.keystore`),
  bo w plikach `.properties` pojedynczy `\` jest znakiem ucieczki.

## 5. Podłączenie telefonu

**USB (najprostsze):** Opcje programisty → Debugowanie USB → zaakceptuj klucz RSA na telefonie.

```bash
adb devices -l          # ma pokazać numer seryjny i "device"
```

**Bezprzewodowo, Android 11+:** Opcje programisty → Debugowanie bezprzewodowe →
„Paruj urządzenie za pomocą kodu parowania”. Port parowania jest **inny** niż port połączenia:

```bash
adb pair 100.66.17.125:<port-parowania> <6-cyfrowy-kod>
adb connect 100.66.17.125:<port-połączenia>
```

**Klasycznie, po porcie 5555:** podłącz USB i raz uruchom `adb tcpip 5555`, potem
`adb connect <ip>:5555`. Ten tryb wraca do USB po restarcie telefonu.

Na Xiaomi/HyperOS: Ustawienia → O telefonie → 7× w „Wersja HyperOS”, potem
Dodatkowe ustawienia → Opcje programisty.

## 6. Instalacja

```bash
adb -s <serial> install -r app/build/outputs/apk/release/app-release.apk
adb -s <serial> shell dumpsys package io.github.ringlink | grep lastUpdateTime
```

`-r` zachowuje dane (historię, parowanie, ustawienia). `lastUpdateTime` ma być z teraz.

## 7. Sprawdzenie po wdrożeniu

Po otwarciu aplikacji:

1. Pod listą pierścieni jest **„Połączono”** — nie wiszące „Łączę z pierścieniem…”.
2. Wiersz pierścienia mówi „na palcu” tylko przy dowodzie (puls albo ciepła skóra), „zdjęty”
   tylko przy ładowarce/zimnie na dworze; przy chłodnej, nieruchomej dłoni jest tylko
   „połączony” — to poprawne, nie brak łącza.
3. Tło mierzy tętno co ~2–2,5 min, także na chłodnym palcu:

```bash
adb -s <serial> logcat -v time | grep -E "auto HR|live HEART_RATE result"
```

4. Na karcie **Tętno** przybywa punktów w bieżącej godzinie (`3×` → `7×` itd.).

## 8. Czysta instalacja bez klucza

Gdy nie chcesz przenosić klucza: zrób w aplikacji **kopię zapasową**, potem

```bash
adb -s <serial> uninstall io.github.ringlink
adb -s <serial> install app/build/outputs/apk/release/app-release.apk
```

Odinstalowanie kasuje historię, parowanie i ustawienia — bez kopii nie da się ich odzyskać.
Build debug (`assembleDebug`) ma ten sam problem: inny podpis niż zainstalowany release.

## 9. Serwer Frodo (`sabbather/frodo`)

```bash
cd frodo/server
cp .env.example .env        # ustaw FRODO_TOKEN, NTFY_TOPIC_URL (opcjonalnie)
.venv/bin/python -m pytest -q
docker compose up -d --build
docker compose ps
curl -H "Authorization: Bearer $FRODO_TOKEN" http://localhost:8100/ping
```

- Baza: `server/data/frodo.db` (wolumen `./data:/data`) — przebudowa kontenera jej nie kasuje.
  Przed zmianami schematu zrób kopię pliku.
- Sam restart bez przebudowy: `docker compose restart server`; po zmianie kodu zawsze
  `up -d --build server`.
- Endpoint publiczny: `http://<host>:8100` (w kontenerze 8000).

## 10. Gdy coś nie działa

| Objaw | Przyczyna |
|---|---|
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | inny klucz podpisu — patrz pkt 3 albo odinstaluj (pkt 8) |
| `adb: device not found` | debugowanie USB/bezprzewodowe wyłączone, zły port albo telefon poza siecią |
| `Connection refused` na porcie 5555 | tryb `adb tcpip` wygasł po restarcie telefonu — włącz ponownie |
| build: `SDK location not found` | brak `local.properties` / `ANDROID_HOME` |
| build: `Unsupported class file major version` | za stary JDK — ustaw `JAVA_HOME` na 17–21 |
| wiersz „zdjęty” przy pierścieniu na palcu | stara wersja apki — sprawdź `lastUpdateTime` |
