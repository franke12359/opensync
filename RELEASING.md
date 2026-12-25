# OpenSync veröffentlichen

GitHub Actions baut und veröffentlicht Releases über
[`.github/workflows/release.yml`](.github/workflows/release.yml). Ein APK muss für den regulären
Release-Ablauf nicht manuell gebaut oder hochgeladen werden.

## Release auslösen

Einen Versions-Tag pushen:

```bash
git tag v1.3
git push origin v1.3
```

Der Workflow baut ein signiertes Release-APK und veröffentlicht es als GitHub Release mit
automatisch erzeugten Release Notes. Alternativ lässt sich unter **Actions → Release APK → Run
workflow** eine Versionsnummer wie `1.3` angeben.

## Versionierung

- `versionName` wird aus dem Tag übernommen (`v1.3` wird zu `1.3`).
- `versionCode` wird nach `major * 10000 + minor * 100 + patch` berechnet. Zum Beispiel ergeben
  `1.3` den Wert `10300` und `1.3.1` den Wert `10301`.
- `version.properties` gilt für lokale Builds. Im Release-Workflow überschreiben die Gradle-
  Parameter `-PversionName` und `-PversionCode` diese Werte.
- Versions-Tags müssen so gewählt werden, dass der resultierende `versionCode` gegenüber bereits
  veröffentlichten Builds steigt.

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
