# OpenSync veröffentlichen

GitHub Actions baut und veröffentlicht Releases über
[`.github/workflows/release.yml`](.github/workflows/release.yml). Ein APK muss für den regulären
Release-Ablauf nicht manuell gebaut oder hochgeladen werden.

## Release auslösen

Die Version wird ausschließlich in [`version.properties`](version.properties) festgelegt. Dort
müssen `versionName` und ein gegenüber vorherigen Veröffentlichungen erhöhter `versionCode`
aktualisiert werden. Anschließend den passenden Tag pushen (kleines `v` wird empfohlen):

```bash
git tag v1.3
git push origin v1.3
```

Der Workflow baut ein signiertes Release-APK und veröffentlicht es als GitHub Release mit
automatisch erzeugten Release Notes. Der Tag löst den Workflow aus und muss zu `versionName` in
`version.properties` passen; Tags mit kleinem oder großem `v` werden akzeptiert. Alternativ lässt
sich der Workflow unter **Actions → Release APK → Run workflow** ohne separate Versionsangabe
starten; auch dann verwendet er ausschließlich `version.properties`.

## Versionierung

- `versionName` und `versionCode` in `version.properties` sind die einzigen Definitionen und gelten
  unverändert für lokale Builds und CI-Releases.
- Der Release-Tag ist kein zusätzlicher Versionswert: Er muss `v<versionName>` oder
  `V<versionName>` entsprechen.
- `versionCode` muss bei jeder Veröffentlichung gegenüber dem vorherigen Release steigen, damit
  Android das APK als Update akzeptiert.

## Signierung

Der Workflow erwartet diese GitHub-Repository-Secrets:

- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

Die Secret-Werte dürfen nicht in den Quellcode, in Dokumentation oder in Git eingecheckt werden.
Für veröffentlichte Releases sollte ein dedizierter Release-Schlüssel verwendet werden; der
Android-Debug-Schlüssel ist nicht für die Verteilung an andere Personen gedacht. Bewahre den
Schlüssel und seine Zugangsdaten sicher und unabhängig vom Repository auf.

Ein lokaler Release-Build kann mit `./gradlew assembleRelease` erstellt werden. Wenn im
Projektstamm eine lokale, nicht eingecheckte `keystore.properties` mit `storeFile`,
`storePassword`, `keyAlias` und `keyPassword` vorhanden ist, verwendet Gradle diesen Schlüssel.
Andernfalls fällt der lokale Release-Build auf den Debug-Schlüssel zurück. Die CI-Pipeline
konfiguriert die Signierung separat aus den oben genannten Secrets.

Android akzeptiert ein Update über eine bestehende Installation nur, wenn der neue APK dieselbe
Signaturidentität besitzt. Bei einem Schlüsselwechsel muss die alte App deinstalliert und die neue
Version neu installiert werden; zukünftige Updates benötigen dann weiterhin den neuen Schlüssel.
