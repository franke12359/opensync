# Sicherheitsprüfung

**Stand: 2026-12-25.** Dies ist eine statische Prüfung des Quellcodes und der Konfiguration, keine
Garantie für jede Geräte-, Server- oder Netzwerkumgebung. Die hohen Befunde aus der Prüfung wurden
gezielt behoben; die unten aufgeführten weiteren Härtungspunkte sind offen.

## Hohe Befunde – behoben

- **Fremde Dokument-IDs konnten Löschpfade bestimmen:** Der Tresor-Import leitete zuvor Dateipfade
  aus `documentId` und der `_data`-Spalte ab und löschte danach die gefundene Datei. Das ist durch
  Löschen über die ausgewählte `content://`-URI (`DocumentsContract.deleteDocument()` bzw.
  `ContentResolver.delete()`) ersetzt; provider-gelieferte IDs und Metadaten werden nicht mehr in
  Dateisystempfade umgewandelt. App-eigene `file://`-URIs werden weiterhin direkt behandelt.
- **Remote-Pfadtraversal konnte lokale Dateien außerhalb des Sync-Ordners erreichen:** Der Sync-Scan
  lehnt ungültige Dateinamen und nicht zum Elternordner passende relative Pfade ab. `LocalProvider`
  prüft zusätzlich den kanonischen Zielpfad auf Unterordnung unter dem konfigurierten Root; dadurch
  werden auch Symlink-Ausbrüche erkannt.
- **Unvollständige Scans konnten Löschweitergabe auslösen:** Fehler beim Auflisten eines beliebigen
  Unterordners brechen den Sync jetzt ab. `LocalProvider.listDir()` behandelt `listFiles() == null`
  und nicht lesbare bzw. nicht vorhandene Ordner als Fehler statt als leere Ordner. Löschentscheidungen
  finden erst nach erfolgreichen vollständigen Scans statt.
- **SFTP authentifizierte den Server nicht:** SFTP verlangt jetzt einen SHA-256-Fingerabdruck des
  SSH-Host-Schlüssels und setzt `StrictHostKeyChecking=yes`. Unbekannte oder geänderte Schlüssel
  werden abgelehnt. Der Fingerabdruck wird pro Konto gespeichert und in Einstellungs-Backups
  mitgeführt. Bestehende SFTP-Konten ohne Pin müssen den Fingerabdruck über einen vertrauenswürdigen
  Kanal erhalten und in den Kontoeinstellungen eintragen; ein automatisches TOFU-Vertrauen findet
  nicht statt.

Die Regressionstests für Scanabbrüche, manipulierte Remote-Pfade, lokale Root-/Symlink-Ausbrüche
und SHA-256-Pin-Prüfung liegen unter `app/src/test`.

## Weitere Befunde und verbleibende Risiken

### Netzwerk und Authentifizierung

- **Selbstsignierte Zertifikate:** Wenn `allowSelfSigned` aktiviert ist, akzeptieren WebDAV und S3
  beliebige Serverzertifikate und Hostnamen; FTPS verwendet ebenfalls einen akzeptierenden
  Trust-Manager. Diese Einstellung ermöglicht MITM-Angriffe und ist keine sichere Pinning-Funktion.
- **Unverschlüsselte Transporte:** FTP und unverschlüsseltes HTTP/WebDAV können Zugangsdaten und
  Inhalte im Netzwerk offenlegen. Bevorzuge SFTP mit geprüftem Host-Key, FTPS oder HTTPS mit
  normaler Zertifikatsprüfung.
- **WireGuard-Freigabe ist noch keine VPN-Steuerung:** OpenSync prüft, ob die offizielle
  WireGuard-App installiert ist und deren `CONTROL_TUNNELS`-Berechtigung verfügbar/erteilt ist. Eine
  erteilte Freigabe startet noch keinen Tunnel. Zusätzlich muss der Nutzer in WireGuard „Allow remote
  control apps“ einschalten. Die App bietet keine API zum Auflisten ihrer Tunnel oder zur Bestätigung
  eines Start-/Stopp-Befehls; OpenSync führt solche Befehle derzeit nicht aus.
- **Legacy-IPSec-Daten:** Die bisherigen IPSec-Eingaben sind aus der Kontenoberfläche entfernt.
  Gespeicherte PSK- und VPN-Passwortwerte bleiben verschlüsselt in Room und in passwortgeschützten
  Einstellungs-Backups erhalten. `IpsecVpnManager` baut keinen Tunnel auf; bestehende Konten mit
  aktiviertem Alt-Schalter scheitern vor dem Remote-Login. Die Verschlüsselung dieser Altwerte ersetzt
  weder eine echte VPN-Verbindung noch schützt sie den Transport.
- Kontopasswörter und OAuth-Refresh-Tokens werden mit AES-GCM unter einem Android-Keystore-Schlüssel
  gespeichert; die geprüften OAuth-Flows verwenden PKCE. In den geprüften Pfaden wurde kein direkter
  Authentifizierungs-Bypass festgestellt.
- **Optionaler SMTP-Backupbericht:** Wenn aktiviert, werden Protokoll und Zusammenfassung an den
  konfigurierten Empfänger über den angegebenen SMTP-Server gesendet. Der SMTP-Client verlangt
  STARTTLS oder implizites TLS und prüft Zertifikat sowie Hostnamen. Das SMTP-Passwort liegt in den
  App-Einstellungen AES-GCM-verschlüsselt mit dem Android-Keystore; ein Settings-Export enthält es
  nur innerhalb der passwortgeschützten Backup-Datei. Der Bericht verlässt damit bewusst das Gerät
  und ist dem SMTP-Anbieter sowie dem Empfänger zugänglich.

### Verschlüsselung, Backup und Datenverlust

- Tresor- und Einstellungs-Backup-Schlüssel werden mit PBKDF2-HMAC-SHA256 und 120.000 Iterationen
  abgeleitet. AES-GCM, Salts und Nonces sind geeignete Bausteine; dennoch kann ein entwendetes
  Backup offline angegriffen werden, insbesondere bei schwachen Passphrasen. Eine versionierte,
  geräteabhängig stärkere Iterationszahl und eine Passphrasen-Mindeststärke bleiben sinnvolle
  Härtung.
- Das Tresorformat hat keinen authentifizierten Endmarker und prüft beim Entschlüsseln die erwartete
  Gesamtgröße nicht in allen Pfaden. Eine an einer Chunk-Grenze abgeschnittene Datei kann deshalb
  als kürzerer Inhalt erscheinen. Tresordateien und Backups sollten bis zu einer Formatänderung
  zusätzlich extern gesichert und nach Import stichprobenartig geprüft werden.
- Android-Backup kann Datenbankeinträge auf ein Gerät übertragen, dessen Keystore den ursprünglichen
  Schlüssel nicht besitzt. Entschlüsselungsfehler werden in `CryptoManager` derzeit zu einem leeren
  String; wiederhergestellte Konten können deshalb unbrauchbare Zugangsdaten haben. Backup-Regeln
  und eine sichtbare Fehlerbehandlung bleiben offen.
- Die Sync-Änderung verhindert Löschweitergabe bei gemeldeten Scanfehlern. Ein Provider, der einen
  erfolgreich wirkenden, aber unvollständigen leeren Snapshot zurückliefert, ist für die App nicht
  von einem tatsächlich leeren Ordner unterscheidbar.

### Dateizugriff und Berechtigungen

- Das Manifest fordert weitreichenden Dateizugriff und die Berechtigung zum Anfordern einer
  APK-Installation an. Das entspricht Teilen der App-Funktionen, erweitert aber den möglichen
  Zugriff über einen einzelnen Datei-Picker hinaus; erteile nur benötigte Berechtigungen.
- Die `FileProvider`-Konfiguration verwendet einen breiten `<root-path path="."/>`. Der Provider ist
  nicht exportiert, doch freigegebene URIs können dadurch aus einem größeren Dateibereich stammen
  als nötig. Eine Beschränkung auf tatsächlich geteilte Verzeichnisse wäre vorzuziehen.
- Die kanonische Pfadprüfung schützt gegen vorhandene Symlinks beim Prüfen. Ein zeitgleiches Ändern
  eines Symlinks zwischen Prüfung und Dateioperation (TOCTOU) wird durch die bestehenden
  `java.io.File`-Operationen nicht vollständig ausgeschlossen.

### Updates und Lieferkette

- Der Updater lädt ein APK aus dem konfigurierten GitHub-Repository und übergibt es dem Android-
  Paketinstaller. Android prüft weiterhin Paketname, Versionsregeln und APK-Signatur; in den
  geprüften Pfaden ist kein Signatur-Bypass erkennbar.
- Der Release-Workflow sollte GitHub-Actions auf unveränderliche Commit-SHAs pinnen und Build,
  Signierung sowie Veröffentlichung mit möglichst engen Rechten trennen. Release-Tags und
  Signier-Secrets müssen geschützt bleiben; Details stehen in [RELEASING.md](RELEASING.md).
- Ein Update einer installierten App erfordert weiterhin dieselbe Signieridentität und einen
  höheren `versionCode`.

## Prüfungsumfang und Grenzen

Geprüft wurden insbesondere Provider/Transport, SFTP-Authentifizierung, Sync-Scan und Löschpfade,
Vault-Import, Tresor-/Backup-Kryptografie, Android-Manifest/Berechtigungen, FileProvider, Updater und
Release-Workflow. Ausgeführt wurden JVM-Unit-Tests für die neu behobenen Pfade; es gab keine
dynamischen Netzwerk-, Geräte-/Emulator-, Penetrations- oder separaten Abhängigkeits-/CVE-Tests.
SFTP-Pinning ist daher durch Fingerabdruck-Unit-Tests und Codepfadprüfung validiert, nicht durch
einen Live-Server-Test.

Kontopasswörter werden für den Einstellungs-Export in die verschlüsselte Backup-Payload aufgenommen;
der Tresor selbst und Sync-Protokolle sind nicht Teil dieses Backups. Das Backup-Passwort ist separat
und stark zu wählen.