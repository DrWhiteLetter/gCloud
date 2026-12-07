# gCloud

gCloud ist ein unabhängiger Android-Dateibrowser für iCloud Drive. Der Entwicklungsstand umfasst Ordnernavigation, Dateiübertragungen, Dateiverwaltung und die Einbindung in den Android-Dateidialog. Die Oberfläche unterstützt schmale Fenster, Tablets und den Android-Desktopmodus.

## Demo bauen

Voraussetzungen sind JDK 17, Android SDK Platform 36 und Android SDK Build-Tools 36.0.0. Android Studio richtet den SDK-Pfad beim Öffnen des Projekts ein. Für einen Build im Terminal kannst du den SDK-Pfad per `ANDROID_HOME` setzen.

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Starte **gCloud Demo** auf einem Emulator oder Android-Gerät. Der Hauptbildschirm der Debug-Variante verwendet lokale Beispieldaten. Für die simulierte Anmeldung genügen beliebige Testdaten und ein sechsstelliger Testcode. Verwende dafür keine echten Zugangsdaten.

```sh
./gradlew :app:testDebugUnitTest :icloud-client:test
```

## Entwicklungsstand und iCloud-Zugriff

Das Repository enthält den experimentellen iCloud-Client. Die Release-Variante nutzt Apples undokumentierte Webschnittstelle. Änderungen bei Apple können den Zugriff unterbrechen. Die Emulatorprüfung der Schreibfunktionen erfolgte mit Demo-Daten. Die physische Geräteabnahme steht aus.

Über das Dateimenü kannst du ausgewählte Dateiversionen offline speichern. Die schreibgeschützten Kopien findest du unter **Browser-Menü → Offline-Dateien**. Beim Wiederherstellen der Sitzung ist die Liste ebenfalls erreichbar. Neue iCloud-Versionen werden zur Übernahme angeboten. Offline-Kopien belegen zusammen bis zu 1 GiB und werden beim lokalen Abmelden entfernt.

Mit `./gradlew :app:bundleRelease` erstellst du ein unsigniertes Android App Bundle unter `app/build/outputs/bundle/release/app-release.aab`. Für Google Play wird das Bundle separat mit dem registrierten Upload-Schlüssel signiert.

Das Projekt ist unabhängig von Apple und Google. Hinweise zu Fehlern sind als GitHub-Issue willkommen. Entferne vor dem Teilen von Logs oder Screenshots Kontonamen, Sitzungsdaten und private Dateinamen.

## Lizenz

Der eigene gCloud-Quellcode steht unter der [MIT-Lizenz](LICENSE). Der iCloud-Client basiert teilweise auf dem [Rclone-iCloud-Backend](https://github.com/rclone/rclone/tree/e982ff36668f5130d94b4f70409babb3d964df42/backend/iclouddrive). Das Android-Bundle enthält die [Lizenzhinweise und die Liste der Laufzeitabhängigkeiten](app/src/main/assets/licenses/third-party.txt).
