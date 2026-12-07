# Vorabversionen veröffentlichen

Wenn du für den Nutzer eine installierbare gCloud-Vorabversion baust, veröffentliche die signierte APK direkt als GitHub-Vorabversion in `DrWhiteLetter/gCloud`. Dafür ist keine weitere Bestätigung nötig. Die Veröffentlichung gehört zur Aufgabe und wird vor der Übergabe geprüft.

- Bring den zur APK gehörenden Quellstand ins Repository und verwende für den Release den passenden Tag `v<versionName>` auf genau diesem Commit.
- Baue und prüfe die APK mit den bestehenden Gradle-Aufgaben. Verwende für GitHub-Betas den bisherigen lokalen Beta-Signierschlüssel, damit Updates auf vorhandenen Installationen funktionieren.
- Hänge die APK an den GitHub-Release an, setze die Kennzeichnung „Pre-release“ und gib nach erfolgreicher Prüfung den öffentlichen Downloadlink an. Vergleiche die Prüfsumme des Downloads mit der des gebauten Artefakts.
- Normale Entwicklungs- und Testbuilds bleiben lokal. Der Auftrag gilt für GitHub-Vorabversionen. Eine Veröffentlichung bei Google Play erfolgt separat.
