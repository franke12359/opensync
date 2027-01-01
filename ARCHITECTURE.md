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

### VPN-Konfiguration für Remote-Konten

Die Eingaben für den bisherigen IPSec-Platzhalter sind aus `AccountEditScreen` entfernt. Bereits
gespeicherte IPSec-Werte bleiben für Datenbank- und Backup-Kompatibilität erhalten; `ProviderFactory`
und `VpnStorageProvider` behandeln bestehende Konten mit aktivem Alt-Schalter weiterhin nach dem
bisherigen Ablauf. `IpsecVpnManager` baut keinen Tunnel auf, daher schlagen solche Verbindungen vor
dem Remote-Login fehl.

Die Berechtigungsverwaltung prüft separat, ob das offizielle Paket `com.wireguard.android` installiert
ist und dessen `CONTROL_TUNNELS`-Berechtigung definiert ist. Sie kann die Android-Steuerfreigabe
anfordern und den erteilten Zustand anzeigen. Zusätzlich muss in der WireGuard-App die Option
„Allow remote control apps“ aktiviert sein; diese App-Einstellung ist von außen nicht abfragbar.
WireGuard erlaubt über geschützte Broadcasts das Setzen eines bekannten Tunnelnamens auf UP oder DOWN,
stellt OpenSync aber keine Tunnelauflistung oder Erfolgsbestätigung bereit. Auswahl und Steuerung im
Synchronisierungsablauf sind deshalb noch nicht implementiert.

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

Die Betriebsmodi und ihre Einstellungen, die portable Zielnamensumwandlung für ausgehende
Einweg-Synchronisierungen, das Zuordnen bereits normalisierter Namen im Zwei-Wege-Modus und die
Koordination paralleler Sync-Aufträge sind in [SYNC.md](SYNC.md) dokumentiert. Die technische
Beschreibung des Namensverhaltens wird auch in den Einstellungen unter „Synchronisierungsablauf“
angezeigt.

### Namensbehandlung, Zielkonflikte und Grenzen

Die portable Namensbehandlung ist eine Umwandlung des **Zielpfads**, keine Umbenennung der
Quelldatei. Sie wird bei lokalen `LocalProvider`- und `MultiLocalProvider`-Quellen in ausgehenden
Einweg-Läufen angewendet: im Backup-Modus (`BACKUP`) und bei `LEGACY` mit Richtung `TO_REMOTE`.
Beim Empfang vom Remote-Speicher wird sie nicht angewendet, also auch nicht im
Zurück-Sicherungsmodus (`RESTORE`) oder bei `LEGACY` mit Richtung `FROM_REMOTE`. Zwei-Wege-Läufe
wenden diese Einweg-Abbildung ebenfalls nicht auf Transfers an, versuchen aber eine eindeutige
Zuordnung eines bereits normalisierten Remote-Namens zum lokalen Originalpfad. Verzeichnisnamen bleiben
unverändert; umgewandelt wird nur der Dateiname am Ende des relativen Pfads. Filter werden vor der
Umwandlung auf den ursprünglichen Dateinamen angewendet. Details zum Match und zum Zwei-Wege-Zustand
stehen in [SYNC.md](SYNC.md#bidirektionaler-abgleich).

#### Umwandlung und Kürzung

`PathUtil.portableFileName()` normalisiert zuerst auf Unicode-NFC und erzeugt nur dann einen
anderen Zielnamen, wenn eine Ersetzung oder Kürzung erforderlich ist. Bei jeder solchen Änderung
wird vor der Erweiterung `~` plus die ersten 4 Hex-Zeichen des SHA-256-Hashes des **unveränderten
Quell-Dateinamens** eingefügt. So bleiben Namen, die nach der Bereinigung sonst gleich wären,
unterscheidbar; ein bereits portabler, kurzer Name erhält keinen zusätzlichen Hash.

Folgende Ersetzungen werden vorgenommen:

| Eingabe | Ersetzung |
| --- | --- |
| `Ä`, `Ö`, `Ü` | `Ae`, `Oe`, `Ue` |
| `ä`, `ö`, `ü` | `ae`, `oe`, `ue` |
| `Æ`, `Ø`, `Å` | `Ae`, `Oe`, `Aa` |
| `æ`, `ø`, `å` | `ae`, `oe`, `aa` |
| `ẞ`, `ß` | `SS`, `ss` |
| `*`, `?`, `|` | `_` |
| `"` | `'` |
| `<`, `>` | `(`, `)` |
| `:` | `-` |
| Unicode-Leerraum, einschließlich Leerzeichen, Tabulator und Zeilenumbruch | `_` |
| Sonstige Unicode-Steuerzeichen | werden entfernt |
| Abschließende Punkte | werden durch `_` ersetzt |
| Reservierte Gerätenamen `CON`, `AUX`, `PRN`, `NUL`, `COM1`–`COM9`, `PRN1`–`PRN9` (ohne Beachtung der Groß-/Kleinschreibung, auch mit Erweiterung) | `_` wird vorangestellt |

Beispielsweise wird `Müller Foto.jpg` im Ziel zu `Mueller_Foto~<hash>.jpg`; die lokale Quelldatei
behält weiterhin den Namen `Müller Foto.jpg`. Namen werden gekürzt, sobald der **Quell-Dateiname**
mehr als 217 Unicode-Codepunkte enthält. Zusätzlich begrenzt die Umwandlung den Zielnamen auf 231
UTF-8-Bytes, damit der Zeitstempel einer späteren Versionierung noch Platz hat. Erweiterungen
werden soweit möglich erhalten; Kürzungen trennen keine Unicode-Codepunkte. Der Hash basiert
reproduzierbar auf dem vollständigen ursprünglichen Quelldateinamen, nicht auf dem bereits
normalisierten oder gekürzten Zielnamen.

Beim Versionieren wird der Zeitstempel vor der Erweiterung angefügt, beispielsweise
`Mueller_Foto~<hash>(2026-12-26_11.14.00).jpg`, ohne Leerzeichen vor der Klammer. Der so erzeugte einzelne Dateiname wird auf 255
UTF-8-Bytes begrenzt; falls zusätzliche Kollisionsnummern oder eine sehr lange Erweiterung den
verfügbaren Platz überschreiten, wird der Basisname weiter gekürzt.

Das ist **keine vollständige Garantie für Kompatibilität mit jedem Dateisystem**: Die Grenzen
abweichender Provider oder die Gesamtlänge eines Pfads können weiterhin kleiner sein. Nur der
Dateiname am Ende des relativen Pfads wird umgewandelt und gekürzt; Verzeichnisnamen bleiben
unverändert.

#### Kollisionen und bereits vorhandene Zieldateien

Vor dem Kopieren bildet `SyncEngine` für jede lokale Quelldatei den Zielpfad und prüft die
Ausgabepfade ohne Beachtung der Groß-/Kleinschreibung. Der Hash hält beispielsweise `a*b.txt` und
`a?b.txt` trotz gleicher bereinigter Grundform auseinander. Eine Kollision wird weiterhin erkannt,
wenn mehrere Quelldateien tatsächlich auf denselben Zielnamen abgebildet werden oder ein Zielname
mit einem gescannten Verzeichnis kollidiert. Betroffene Quelldateien werden in diesem Lauf
übersprungen; die kollidierenden Zielpfade werden vor Löschoperationen geschützt. Ein bereits
vorhandenes Zielobjekt wird separat als Zielkonflikt behandelt.

Bei einem vorhandenen Zieldateipfad wird zunächst anhand der Metadaten entschieden, ob überhaupt
ein Transfer nötig ist. Im **Backup-Modus** gelten gleiche Größe und Zeitstempel innerhalb derselben
Minute als unverändert; die Datei wird dann weder übertragen noch versioniert. Ein gleicher
Kalendertag allein genügt dafür nicht: FTP-Zeitstempel können sich in Minute oder Genauigkeit
unterscheiden, und eine abweichende Dateigröße gilt immer als Änderung. In anderen
Einweg-Läufen gelten eine andere Größe oder ein Änderungszeit-Unterschied von mehr als zwei
Sekunden (sofern beide Provider einen Zeitstempel liefern) als Änderung. Gleiche Größe mit gleichem
oder unbekanntem Zeitstempel reicht daher nicht aus, um geänderte Bytes sicher zu erkennen. Die
Konfliktregel entscheidet bei einer erkannten Änderung im Einweg-Spiegeln wie folgt:

| Einstellung | Verhalten des ausgehenden Einweg-Laufs |
| --- | --- |
| `LOCAL_WINS` | Quelldatei wird zum Ziel übertragen. |
| `NEWER_WINS` | Quelle wird übertragen, wenn ihr Zeitstempel mindestens so neu wie der des Ziels ist oder der Zielzeitstempel unbekannt ist. |
| `REMOTE_WINS` oder `SKIP` | Vorhandenes Ziel bleibt erhalten; die Quelle wird für diesen Konflikt nicht übertragen. |

Ein fehlender Zielpfad wird unabhängig von dieser Konfliktentscheidung angelegt. Nach einem
tatsächlichen Transfer wird die gespeicherte Datei durch erneutes Lesen und SHA-256-Prüfung
verifiziert; diese Integritätsprüfung ersetzt nicht den Metadatenvergleich, mit dem zuvor über
einen Transfer entschieden wird.

#### Versionierung eines vorhandenen Ziels

Wenn ein Transfer nach der Konfliktregel ausgeführt wird und die Option **Ersetzte Zieldateien
versionieren** für das Ordnerpaar aktiviert ist, wird ein vorhandenes Ziel vor dem Schreiben in
diesen Fällen versioniert:

- **Backup-Modus:** ein zu ersetzendes vorhandenes Ziel wird beiseite verschoben.
- **Geänderter Zielname:** Quelldatei und gewünschter Zielpfad unterscheiden sich, etwa
  `Müller.txt` → `Mueller.txt`; ebenso wird ein vorhandener Pfad mit anderer Schreibweise als
  der gewünschte Zielpfad behandelt.
- **Gleicher Name im normalen Einweg-Lauf:** das vorhandene Ziel wird direkt überschrieben, wenn
  die Konfliktregel den Transfer erlaubt; es entsteht dabei keine zusätzliche Version.

Die Version wird im selben Zielverzeichnis abgelegt. Das Muster lautet
`Basisname(yyyy-MM-dd_HH.mm.ss).Erweiterung`, ohne Leerzeichen vor der Klammer. Der Zeitstempel
enthält keine Leerzeichen und stammt aus dem Änderungsdatum der bisherigen **Zieldatei**, nicht
aus dem Datum der Quelle oder dem Zeitpunkt des Sync-Laufs. Die
Formatierung verwendet die lokale Zeitzone des Geräts. Ist der so gebildete Name bereits belegt,
werden nacheinander Zusätze wie `_1`, `_2` innerhalb der Klammern verwendet. Ist die Option
deaktiviert, wird ein vorhandenes Ziel bei einem erlaubten Transfer direkt überschrieben;
Konfliktregel und Zeitstempelvergleich entscheiden weiterhin, ob der Transfer überhaupt stattfindet. Versionierte Dateien
bleiben bei der Orphan-Löschung dieses Laufs geschützt; im Backup-Modus werden ohnehin keine
Remote-Dateien wegen lokaler Löschungen entfernt.

Zum Verschieben des bisherigen Ziels wird die Rename-Operation des Ziel-Providers verwendet.
`LocalProvider` führt dafür ein direktes `Files.move()` aus und hat keinen Copy-then-delete-
Fallback. Scheitert diese Verschiebung, schlägt der Lauf fehl, statt unbemerkt eine zusätzliche
Kopie neben der Quelle zu hinterlassen. Andere Provider können ihre Rename-Operation abhängig von
ihren jeweiligen APIs umsetzen.

Im bidirektionalen Sync berechnet die Engine für Kandidaten die portable Abbildung erneut und
verwendet sie nur bei genau einem Remote-Match im selben Ordner, wenn kein unveränderter Pfad
konkurriert. Bei eindeutiger Zuordnung bleibt der lokale Originalpfad die Zustandsidentität; gleiche
Größe und verfügbare Zeitstempel innerhalb der Toleranz vermeiden einen erneuten Transfer. Eine
mehrdeutige oder nicht reproduzierbare Zuordnung wird nicht zusammengeführt. Die vollständigen
Regeln für Konflikte, Metadaten und parallele Zielverzeichnisse stehen in [SYNC.md](SYNC.md).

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