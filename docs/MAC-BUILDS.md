# SampleHaus auf dem Mac bauen: DMG (macOS-App) und IPA (iPad/iPhone)

Beide Builds brauchen **JDK 21** (z. B. Temurin, `brew install --cask temurin@21`). Die IPA
zusätzlich **Xcode 16+** und `xcodegen` (`brew install xcodegen`). Beide Apps sind nicht
signiert: macOS fragt beim ersten Start (Rechtsklick → Öffnen), die IPA wird per
Sideloadly/AltStore mit der eigenen Apple-ID installiert.

## 1. DMG — die macOS-App (Repo `DieserTii/samplehaus`, Branch `main`)

```sh
git clone https://github.com/DieserTii/samplehaus-windows.git   # oder: git pull
cd samplehaus-windows
```

### a) App-Icon (einmalig): icon.png → icon.icns

`desktop/icon.icns` liegt nicht im Repo (es wird sonst auf jedem Build neu erzeugt). Einmal
pro Rechner, im Projektordner:

```sh
mkdir -p icon.iconset
for s in 16 32 128 256 512; do
  sips -z $s $s desktop/src/main/resources/icon.png --out icon.iconset/icon_${s}x${s}.png >/dev/null
  sips -z $((s*2)) $((s*2)) desktop/src/main/resources/icon.png --out icon.iconset/icon_${s}x${s}@2x.png >/dev/null
done
iconutil -c icns icon.iconset -o desktop/icon.icns
```

Ohne diesen Schritt baut die DMG trotzdem — nur ohne eigenes Icon.

### b) Optional: libmpv ins App-Bundle legen (wie die CI)

Ohne diesen Schritt sucht die fertige App ein installiertes mpv (`brew install mpv` oder
MacPorts) — damit läuft sie nur auf Macs mit mpv. Mit dem Schritt bringt sie ihr eigenes
libmpv mit (wie die Release-DMG):

```sh
brew install mpv dylibbundler
d=desktop/resources/macos
rm -rf $d && mkdir -p $d
cp "$(brew --prefix)/lib/libmpv.2.dylib" $d/ && chmod u+w $d/libmpv.2.dylib
dylibbundler -of -b -x $d/libmpv.2.dylib -d $d/ -p @loader_path/
install_name_tool -id @loader_path/libmpv.2.dylib $d/libmpv.2.dylib
chmod u+w $d/*.dylib
rpaths() { otool -l "$1" | awk '/cmd LC_RPATH/ { getline; getline; print $2 }'; }
for f in $d/*.dylib; do
  for p in $(rpaths "$f" | sort -u); do
    while rpaths "$f" | grep -qxF "$p"; do install_name_tool -delete_rpath "$p" "$f" || break; done
  done
  if otool -L "$f" | grep -q "@rpath/"; then install_name_tool -add_rpath @loader_path/ "$f"; fi
done
for f in $d/*.dylib; do codesign --force --sign - "$f"; done
```

### c) Bauen

```sh
./gradlew :desktop:packageReleaseDmg
```

Ergebnis: `desktop/build/compose/binaries/main-release/dmg/SampleHaus-<Version>.dmg`
(Version steht in `gradle.properties`, `app.version`). Bundle-ID:
`io.github.biolend83.samplehaus` — SampleHaus installiert sich neben TubeHaus, übernimmt
nichts von ihm. Rechtsklick → Öffnen beim ersten Start (unsigniert).

## 2. IPA — iPad/iPhone (Repo `DieserTii/samplehaus`, Branch `SampleHaus`)

```sh
git clone https://github.com/DieserTii/samplehaus.git
cd samplehaus
git checkout SampleHaus
```

### Bauen (unsigned, installieren per Sideloadly/AltStore)

```sh
# Kotlin-Seite: das Framework (heißt intern weiter TubeHausKit, das ist unverändert)
./gradlew :ios:linkReleaseFrameworkIosArm64 --no-configuration-cache --stacktrace
mkdir -p ios/build/kit && cp -R ios/build/bin/iosArm64/releaseFramework/TubeHausKit.framework ios/build/kit/

# Xcode-Projekt erzeugen (liegt nicht im Git) und bauen
brew install xcodegen
cd ios/app && xcodegen generate          # erzeugt SampleHaus.xcodeproj
xcodebuild -project SampleHaus.xcodeproj -scheme SampleHaus -sdk iphoneos \
  -configuration Release -derivedDataPath ../build/xcode \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO build

# als .ipa verpacken
cd ../..
app=ios/build/xcode/Build/Products/Release-iphoneos/SampleHaus.app
test -x "$app/SampleHaus"
mkdir -p out/Payload && cp -R "$app" out/Payload/
cd out && zip -qr SampleHaus-$(sed -n 's/^app.version=//p' ../gradle.properties).ipa Payload
```

Ergebnis: `out/SampleHaus-<Version>.ipa`.

- **Bundle-ID:** `io.github.biolend83.samplehaus` (+ `.share` für die Share-Extension) —
  SampleHaus installiert sich neben TubeHaus, ersetzt es nicht.
- **Installieren:** [Sideloadly](https://sideloadly.io/) (Apple-ID, Kabel), dann auf dem
  Gerät: Einstellungen → Allgemein → VPN & Gerätemanagement → Apple-ID → Vertrauen.
- Alternativ baut `.github/workflows/ios.yml` die gleiche unsigned IPA auf GitHub
  (macOS-Runner) als Artifact — triggert bei jedem Push auf den Branch `SampleHaus`.

## Was drin ist (Stand dieser Anleitung)

- Sample-Notizen mit Obsidian-Export (Einzelnotiz, „Alle → Obsidian"), eigene Vault-/Ordner-
  Einstellungen
- WAV-Export (Ausschnitt ab Position oder **Komplett**, die ganze Audio-Datei) — Desktop
  via mpv, iOS dekodiert blockweise aus dem Audio-Format des Videos
- Tag-Picker: alle je benutzten Tags, durchsuchbar, mit Zähler — nicht nur die Top 10
- BPM-/Tonart-Erkennung aus dem Video-Ton, Waveform, Dopeness-Bewertung, Tombstone-Sync
