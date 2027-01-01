# Hinweise für Coding-Agenten

Diese Regeln gelten für Änderungen in diesem Repository und ergänzen die vorhandene Projektstruktur.

## Projektstruktur und Stil

- Das Projekt ist eine native Android-App in einem Gradle-Modul (`:app`), geschrieben in Kotlin
  mit Jetpack Compose. Die technische Übersicht steht in [ARCHITECTURE.md](ARCHITECTURE.md).
- Passe Stil, Benennung, Imports und Compose-/Coroutines-Muster an den umgebenden Code an. Kotlin
  verwendet den offiziellen Kotlin-Code-Stil.
- Dokumentiere Routinen mit kurzen KDoc-Kommentaren, die Zweck, relevante Nebenwirkungen und
  wichtige Randbedingungen erklären. Halte vorhandene Kommentare bei Verhaltensänderungen aktuell;
  wiederhole nicht lediglich den Funktionsnamen oder die Implementierung.
- Halte Änderungen auf die betroffenen Dateien und Funktionen beschränkt. Keine pauschalen
  Umbenennungen oder unabhängigen Refactorings.
- UI-Zustand und Navigation gehören in die bestehenden `ui/`-Screens/ViewModels und
  `ui/AppRoot.kt`; nutze die vorhandenen Flow-/Compose-State-Muster.

## Speicher, Datenbank und Hintergrundarbeit

- Neue Speicheranbieter müssen die Schnittstelle `StorageProvider` erfüllen und in
  `ProviderFactory` sowie den Kontotyp-/Einstellungsfluss integriert werden. Beachte dabei die
  Unterschiede lokaler und entfernter Dateisysteme.
- Synchronisierungsänderungen müssen Richtungen, Konfliktregeln, Filter, Abbruch, Löschweitergabe
  und gespeicherten Zwei-Wege-Zustand berücksichtigen. Destruktive Sync-Pfade benötigen gezielte
  Tests oder eine sichere Reproduktion.
- Bei Änderungen an Room-Entities die Schema-Version, Migrationen und vorhandene Nutzerdaten
  berücksichtigen. Verlasse dich nicht auf `fallbackToDestructiveMigration()`, um eine
  Schemaänderung zu validieren.
- Lang laufende Hintergrundarbeit folgt dem bestehenden WorkManager-/Coroutine-Aufbau; blockierende
  Datei- und Netzwerkoperationen gehören nicht auf den UI-Thread.

## Sicherheit und Tests

- Keine Passwörter, OAuth-Tokens, Keystore-Inhalte oder Signier-Secrets protokollieren,
  zurückgeben oder in Tests/Beispielen einchecken. Nutze bestehende Verschlüsselungs- und
  Einstellungs-Backup-Pfade.
- Veränderungen an Netzwerk- oder TLS-Verhalten müssen die Sicherheitsfolgen ausdrücklich prüfen;
  SFTP-Host-Key-Pinning und selbstsignierte-Zertifikat-Einschränkungen sind in
  [security.md](security.md) dokumentiert.
- Füge bei Verhaltensänderungen Tests im bestehenden `app/src/test`-Muster hinzu. Führe für
  passende Änderungen mindestens `./gradlew testDebugUnitTest` aus; für buildrelevante Änderungen
  zusätzlich `./gradlew assembleDebug`.
- Android-Geräteverhalten ist nicht durch Unit-Tests abgedeckt: behaupte keine Gerätevalidierung,
  wenn kein Gerät/Emulator tatsächlich verwendet wurde.

## Arbeitsbereich und Dokumentation

- Lies zu Beginn einer Aufgabe die passenden Markdown-Dateien im Projektstamm neu ein. `SYNC.md`
  ist die maßgebliche Beschreibung für Betriebsmodi, Ordnerpaar-Einstellungen, Filter und
  Dateinamensanpassungen; `README.md`, `README.en.md` und `README.da.md` enthalten die dazu
  passenden Benutzerübersichten. Halte diese Dokumente bei Änderungen synchron. Gradle bündelt
  die Projektstamm-Dateien direkt als APK-Assets; lege dafür keine abweichenden Kopien unter
  `app/src/main/assets` an.
- Nenne in Änderungsergebnissen bei jeder geänderten Datei hinter der Anzahl hinzugefügter und entfernter Zeilen auch die betroffenen Zeilennummern oder Zeilenbereiche.
- Prüfe Änderungen im Arbeitsbaum und erhalte nicht zugehörige Nutzeränderungen. Besonders
  `local.properties`, Keystore-Dateien, Signierkonfiguration und lokale SDK/JDK-Pfade nicht ohne
  ausdrücklichen Auftrag verändern.
- Aktualisiere `README.md`, `ARCHITECTURE.md`, `security.md` oder `RELEASING.md`, wenn eine Änderung
  deren dokumentiertes Verhalten, Voraussetzungen oder Grenzen beeinflusst.
