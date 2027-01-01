# OpenSync

OpenSync ist eine Android-App für Dateiverwaltung, Galerie, Synchronisierung, Notizen und
Dokumente. Die App verbindet lokalen Speicher mit Netzwerk- und Cloud-Speichern.

## Funktionen

- **Dateiverwaltung:** lokale Dateien sowie Konten für FTP, FTPS, SFTP, SMB, WebDAV, S3,
  Dropbox, OneDrive und Google Drive durchsuchen; Dateien kopieren, verschieben, umbenennen,
  löschen und Ordner erstellen.
- **Galerie:** Geräte- und Ordneralben, Vollbildanzeige, Foto- und Videoeditor sowie
  Frame-Aufnahmen. Remote-Medien können abhängig vom Speicheranbieter bearbeitet und zurückgeladen
  werden.
- **Synchronisierung:** lokale Ordner mit einem anderen lokalen Ordner oder einem Konto in den
  Modi Sicherung (Android → Ziel, ohne dort Dateien wegen lokaler Löschungen zu entfernen),
  Zurück-Sicherung (Remote → Android, ohne Android-Dateien wegen fehlender Remote-Dateien zu
  löschen) oder bidirektional abgleichen. Pro Ordnerpaar lassen sich Konfliktbehandlung,
  Versionierung ersetzter Dateien, Löschverhalten, Unterordner, Filter und WorkManager-Zeitpläne
  konfigurieren. Backup-Läufe erhalten ein detailliertes, fortsetzbares Protokoll; optional wird
  der Abschlussbericht über ein konfiguriertes SMTP-Konto versendet, höchstens einmal pro lokalem
  Kalendertag. Bei ausgehenden Einweg-Synchronisierungen werden Dateinamen nur im Zielpfad
  portabilisiert; geänderte Zielnamen erhalten vier hexadezimale Hashzeichen des Quellnamens und
  Quellnamen mit mehr als 217 Unicode-Codepunkten werden gekürzt. Zwei-Wege-Läufe ordnen eindeutig
  normalisierte Namen dem Originalpfad zu; parallele Jobs reservieren Zielverzeichnisse. Das
  Versionieren ersetzter Zieldateien lässt sich pro Ordnerpaar abschalten, um sie gemäß
  Konfliktregel zu überschreiben.
  Quellen bleiben unverändert. Details stehen in [SYNC.md](SYNC.md) und
  [ARCHITECTURE.md](ARCHITECTURE.md#namensbehandlung-zielkonflikte-und-grenzen).
- **WireGuard-Freigabe:** Die Einstellungen erkennen die offizielle WireGuard-App und prüfen bzw.
  beantragen deren Android-Steuerfreigabe. Die eigentliche Tunnelauswahl und Steuerung ist noch nicht
  implementiert.
- **Notizen:** Markdown-Notizen lokal oder auf unterstützten Konten verwalten; Notizen exportieren
  und Notiz-Widgets verwenden.
- **Tresor:** Dateien in einem passwortgeschützten, verschlüsselten privaten Tresor speichern.
- **PDF:** PDFs anzeigen, Seiten organisieren, annotieren, Formulare ausfüllen und signieren.
- **Einstellungen sichern:** Konten, Synchronisierungspaare und ausgewählte App-Einstellungen in
  eine passwortgeschützte Backup-Datei exportieren und auf einem anderen Gerät zusammenführen.
- **App-Updates:** optionale Update-Prüfung gegen ein in den Einstellungen festgelegtes
  GitHub-Repository; Installation erfolgt über den Android-Paketinstaller.
- **Sprache:** englische, deutsche und dänische Oberfläche; standardmäßig folgt die App der
  Gerätesprache, optional kann in den Einstellungen eine unterstützte Sprache fest gewählt werden.

Ausführliche technische Übersicht: [ARCHITECTURE.md](ARCHITECTURE.md). Ablauf und Regeln der
Synchronisierung: [SYNC.md](SYNC.md). Hinweise zu gespeicherten Daten, Berechtigungen und
Transport-Sicherheit: [security.md](security.md). Projektspezifische Arbeitsregeln für
Coding-Agenten: [agents.md](agents.md).

## Voraussetzungen

- Android-Gerät oder Emulator mit **Android 8.0 (API 26)** oder neuer.
- Android SDK Platform **35** (Compile SDK) und JDK 17 für den lokalen Build. Die CI-Pipeline
  verwendet Temurin 17.
- Android Studio oder eine passende lokale Android-SDK-Installation.

## Bauen und starten

1. Den Projektstamm (das Verzeichnis mit `settings.gradle.kts`) in Android Studio öffnen und den
   Gradle-Sync abwarten.
2. Ein Gerät oder einen Emulator auswählen und **Run** starten.
3. Für Dateizugriff und Synchronisierung gegebenenfalls den Zugriff auf alle Dateien erlauben;
   für Galerieinhalte Medienzugriff und für Hintergrundmeldungen Benachrichtigungen zulassen.

Debug-APK über den Gradle-Wrapper bauen:

```bash
./gradlew assembleDebug
```

Unit-Tests ausführen:

```bash
./gradlew testDebugUnitTest
```

Die Debug-APK liegt unter `app/build/outputs/apk/debug/app-debug.apk`. Android Studio kann
`local.properties` mit dem Pfad zum Android SDK erstellen. In `gradle.properties` steht derzeit
außerdem ein absoluter JDK-Pfad; für andere Entwicklungsumgebungen muss dieser Pfad gegebenenfalls
angepasst oder entfernt werden.

## Versionsverwaltung und Veröffentlichung

Lokale Builds und GitHub-Actions-Veröffentlichungen beziehen `versionName` und `versionCode`
ausschließlich aus [version.properties](version.properties). Ein passender Git-Tag wie `v1.4`
löst den Release-Workflow lediglich aus und wird gegen diese Version geprüft. Details, Signierung
und erforderliche CI-Secrets stehen in [RELEASING.md](RELEASING.md). Für ein Update einer
installierten App müssen APKs mit demselben Signaturschlüssel signiert sein.

## Projektübersicht

Der Kotlin-Code befindet sich in `app/src/main/java/com/opensync/foldersync/`. Das Projekt enthält
ein Android-App-Modul (`:app`); die wichtigsten Pakete sind:

- `ui/`: Compose-Oberflächen und Navigation.
- `data/`: Room-Entities, Datenbank und DAOs.
- `provider/`: gemeinsame Speicherabstraktion und lokale, Netzwerk- und Cloud-Provider.
- `files/`, `gallery/`, `sync/`: Dateizugriff, Medienabfrage und Synchronisierungsablauf.
- `notes/`, `pdf/`, `vault/`, `videoedit/`: Notizen, PDF-Funktionen, verschlüsselter Tresor und
  Videoverarbeitung.
- `crypto/`, `backup/`, `update/`, `widget/`: Verschlüsselung, Einstellungs-Backup, Updater und
  Widgets.

## Bekannte Einschränkungen

- Die alten IPSec-Eingaben sind aus der Kontenoberfläche entfernt; gespeicherte Altwerte bleiben aus
  Kompatibilitätsgründen erhalten. OpenSync baut weiterhin keinen eigenen VPN-Tunnel auf.
- Die offizielle WireGuard-App kann externe Start-/Stopp-Befehle erlauben, stellt OpenSync aber keine
  API zum Auflisten ihrer Tunnel oder zur Bestätigung des Tunnelzustands bereit. Die Einstellungen
  prüfen nur App-Verfügbarkeit und Android-Steuerfreigabe; Tunnelwahl und Synchronisierungssteuerung
  sind noch nicht implementiert. Zusätzlich muss in WireGuard „Remote-Steuerung durch Apps erlauben“
  aktiviert werden.
- Die Tests liegen in `app/src/test`; ein Android-Instrumentierungstestverzeichnis
  (`app/src/androidTest`) ist derzeit nicht vorhanden. Ein Geräte-/Emulator-Test ist daher nicht
  durch die Unit-Tests ersetzt.
- Das Room-Setup enthält zwar eine Migration von Schema 2 auf 3, verwendet aber zusätzlich
  `fallbackToDestructiveMigration()`. Vor Datenbank-Schemaänderungen müssen Migration und mögliche
  Auswirkungen auf vorhandene Nutzerdaten ausdrücklich geprüft werden.
- SFTP-Konten benötigen einen SHA-256-Host-Key-Fingerabdruck, der über einen vertrauenswürdigen
  Kanal bezogen wird. Eine Option für selbstsignierte Zertifikate deaktiviert bei unterstützten
  Providern die normale Zertifikats- und Hostnamenprüfung. Details stehen in [security.md](security.md).
- Für zuverlässige Updates müssen alle veröffentlichten APKs dieselbe Signieridentität behalten.
