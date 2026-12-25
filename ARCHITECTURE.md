# Architektur von OpenSync

Diese Übersicht beschreibt die derzeitige Struktur des Repositorys. Sie ist eine Orientierung für
Entwicklung und Wartung, keine Laufzeit- oder Sicherheitszertifizierung.

## Technologie und Build

- Ein Gradle-Projekt mit einem Android-App-Modul (`:app`), Kotlin und Jetpack Compose.
- Compose Navigation bildet die Hauptnavigation; Material 3 stellt die UI-Komponenten bereit.
- Android-String-Ressourcen in `values`, `values-de` und `values-da` stellen englische, deutsche
  und dänische Texte bereit. AppCompat verwaltet die optionale App-Sprachwahl; ohne Override folgt
  Android der Systemsprache.
- Room persistiert Konten, Synchronisierungspaare, Protokolle und den letzten
  Zwei-Wege-Synchronisierungszustand. KSP generiert den Room-Code.
- WorkManager führt einmalige und geplante Synchronisierungen im Hintergrund aus.
- Coroutines und `Dispatchers.IO` werden für Datei-, Netzwerk- und Datenbankarbeit verwendet.
- Coil lädt Bilder und Videoframes; Media3 übernimmt Wiedergabe und Teile der Videoverarbeitung.
- PDF-Funktionen verwenden PDFBox Android. Netzwerk-Provider nutzen Bibliotheken für FTP/FTPS,
  SFTP, SMB, HTTP/WebDAV, S3 und Cloud-APIs.

Die Modul- und Plugin-Konfiguration befindet sich in `settings.gradle.kts`, `build.gradle.kts` und
`app/build.gradle.kts`. Compile SDK ist 35, `minSdk` ist 26 und Kotlin/Java zielen auf JVM 17.

## Start und Abhängigkeiten

`FolderSyncApp` ist die `Application`-Klasse. Beim Start initialisiert sie `Graph`, richtet
Benachrichtigungskanäle und PDFBox ein und stößt die Neuregistrierung persistenter Zeitpläne an.
`Graph` ist ein kleiner manueller Dependency-Container: Er hält die Room-Datenbank und den
`SyncManager` für den Prozess bereit.

`MainActivity` startet die Compose-Oberfläche und verarbeitet eingehende Shares, Ordner-Intents
sowie Dropbox-/OneDrive-OAuth-Rückleitungen. `ui/AppRoot.kt` legt Drawer und Routen fest. Die
Hauptbereiche sind Dateien, Galerie, Notizen, Tresor, Synchronisierungspaare, Protokoll, Konten und
Einstellungen.

## Speicher- und Dateizugriff

`provider/StorageProvider.kt` definiert die gemeinsame Abstraktion für Speicheroperationen.
`ProviderFactory` erstellt die Implementierung anhand des Kontotyps:

- lokal: `LocalProvider`
- FTP und FTPS: `FtpProvider`
- SSH File Transfer Protocol: `SftpProvider`
- SMB2/SMB3: `SmbProvider`
- WebDAV: `WebDavProvider`
- S3-kompatible Endpunkte: `S3Provider`
- Dropbox, OneDrive und Google Drive: jeweilige Cloud-Provider

`files/ExplorerRepository.kt` und `FileOps.kt` bilden die Datei-Explorer- und
Cross-Provider-Operationen. `gallery/GalleryRepository.kt` verbindet die Android-Mediathek mit
lokalen Ordnern und Provider-Dateien. Provider-Eigenheiten und sicherheitsrelevante
Transportoptionen sind in [security.md](security.md) zusammengefasst.

## Synchronisierungsablauf

1. `SyncManager` lädt ein `FolderPair`, erzeugt lokale und entfernte Provider und liest bei
   bidirektionaler Synchronisierung den gespeicherten Zustand.
2. `SyncEngine` verbindet die Provider, scannt beide Verzeichnisbäume und wendet `SyncFilter` an.
3. Je nach Richtung wird gespiegelt oder der vorherige Zustand zum Erkennen der geänderten Seite
   ausgewertet. Konfliktregel und Löschoption des Paars bestimmen das Ergebnis.
4. Bei erfolgreichem Zwei-Wege-Lauf wird der neue Zustand in Room gespeichert; alle Läufe erhalten
   einen Protokolleintrag. Einseitige Läufe speichern keinen Zwei-Wege-Zustand.
5. `SyncWorker` führt Hintergrundaufträge aus. Manuelle Läufe werden als Einzelaufträge gestartet;
   `SyncManager` verwaltet zusätzlich Intervall- und Tagespläne mit Netzwerk- und Ladebedingungen.

Backup-Läufe erhalten in Room ein fortlaufendes Detailprotokoll, das bei einer späteren Ausführung
nach einem Abbruch wiederaufgenommen wird. Ist der SMTP-Bericht aktiviert und konfiguriert, versucht
`SyncManager` den Bericht nach Abschluss zu versenden; die Einstellung begrenzt Versuche auf einen
pro lokalem Kalendertag.

Die Synchronisierung ist dateisystemübergreifend, daher können Metadaten wie Zeitstempel je nach
Provider unterschiedliche Genauigkeit oder Unterstützung haben. Vor Tests mit aktivierter
Löschweitergabe sollte ein entbehrlicher Testordner verwendet werden.

## Daten und weitere Funktionsbereiche

- `data/`: Room-Entities und DAOs für Konten, Paare, Sync-Protokolle und Sync-Zustand. Die aktuelle
  Datenbank ist Schema-Version 3 und enthält eine explizite Migration 2→3. Der Builder verwendet
  zusätzlich `fallbackToDestructiveMigration()`; eine fehlende Migration kann daher vorhandene
  lokale Daten verwerfen.
- `crypto/`: AES-GCM-Verschlüsselung von Kontokennwörtern mit einem Schlüssel aus dem Android
  Keystore.
- `backup/`: passwortgeschützter Export/Import ausgewählter Konten, Paare und App-Einstellungen
  sowie der TLS-geschützte SMTP-Versand von Backup-Berichten.
- `notes/` und `widget/`: Notizmodell, Datei-/Remote-Notizen sowie Homescreen-Widgets.
- `pdf/`, `videoedit/` und Fotoeditor-Dateien im Paketstamm: Dokumenten- und Medienbearbeitung.
- `vault/`: verschlüsselter Dateispeicher mit eigenem Schlüssel- und Indexformat.
- `update/`: Abfrage konfigurierter GitHub-Releases und Start des Android-Paketinstallers.

## Tests und lokale Entwicklung

Unit-Tests liegen in `app/src/test`; ein `app/src/androidTest`-Verzeichnis existiert aktuell nicht.
Gezielte Modell- und Codec-Tests decken unter anderem Notizen, Backup-Codierung, Upload-Fortschritt,
Foto-/Videoeditierung und GIF-Erzeugung ab.

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

`gradle.properties` enthält derzeit einen absoluten `org.gradle.java.home`-Pfad. Auf anderen
Rechnern muss dieser lokale Pfad geprüft werden. `local.properties` ist für den lokalen
SDK-Pfad vorgesehen und wird nicht eingecheckt.

## Veröffentlichung

`.github/workflows/release.yml` baut bei passenden `v*`-Tags oder manuellem Workflow-Aufruf ein
Release-APK. `versionName` und `versionCode` stammen ausschließlich aus `version.properties`; der
Tag muss zu `versionName` passen. Die Signierung wird in CI aus GitHub-Secrets konfiguriert.
Einzelheiten stehen in [RELEASING.md](RELEASING.md).