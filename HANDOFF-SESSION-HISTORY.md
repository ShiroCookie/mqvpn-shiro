# Handoff: Session-Historie in der mqvpn-Android-App (für Claude Code CLI)

> Übergabe aus einem Chat. Lies diese Datei komplett, bevor du etwas änderst.
> Kommuniziere mit dem Nutzer auf **Deutsch**.

## Ziel

Der Statistik-Tab der mqvpn-App (`android/app`) zeigt bisher nur die **laufende**
Verbindung. Der Nutzer will zusätzlich **vergangene Sessions** sehen, um z. B.
Bonding-Einstellungen (Throughput, TCP boost, Reorder) im Alltag zu vergleichen:
Dauer, Datenmenge, Durchschnitt/Spitze, Aufteilung WLAN/Mobilfunk, Latenz,
Verlust, Reconnects, Einstellungen, Server, Endgrund.

## Was umgesetzt ist (ein Commit, Patch `mqvpn-session-history.patch`)

Neues Paket `android/app/src/main/kotlin/com/mqvpn/app/history/`:

| Datei | Inhalt |
|---|---|
| `SessionRecord.kt` | Datensatz einer beendeten Session, `EndReason {DISCONNECTED, ERROR, INTERRUPTED}` |
| `SessionAccumulator.kt` | Reine Logik: faltet die 1-Hz-Samples (`VpnStats`, `PathInfo`) zu einem Record. Zähler-Resets (Tunnel-Neuaufbau bei Reconnect) werden erkannt und aufaddiert. Lücken > 5 s (Doze, Pause) zählen nicht als Verbindungszeit/Rate. |
| `SessionHistoryCodec.kt` | Eine Zeile pro Record: `v1` + Tab-getrennte `key=value`. Unbekannte Keys werden ignoriert → erweiterbar ohne Migration. |
| `SessionHistoryStore.kt` | `filesDir/session_history.tsv` (max. 200, älteste fliegen raus) + Checkpoint `session_ongoing.tsv` alle 30 s. Stirbt der Prozess, wird der Checkpoint beim nächsten Start als `INTERRUPTED` übernommen. Schreiben atomar (tmp + rename). |
| `SessionRecorder.kt` | `@Singleton`, gestartet in `MqvpnApplication.onCreate()`. Liest dieselben prozessweiten Flows wie das ViewModel (`MqvpnManager.vpnState/stats/paths`) → zeichnet auch ohne offene UI auf. Single-Thread-Dispatcher (`Dispatchers.IO.limitedParallelism(1)`). Session beginnt beim ersten `Connected`, `Reconnecting` zählt einen Reconnect, `Connecting` pausiert, `Disconnected`/`Error` beendet. Ein Verbindungsversuch, der nie `Connected` erreicht, wird nicht gespeichert. Einstellungen (Split-Modus, TCP boost, Reorder) und Serveradresse werden beim Start der Session aus `SettingsRepository` übernommen. |

UI:
- `ui/SessionHistoryViewModel.kt` (`@HiltViewModel`, liest `SessionRecorder.history`).
- `ui/screens/SessionHistorySection.kt`: Abschnitt „Past sessions“ — Liste (neueste
  zuerst, 20 + „Show all“), Antippen klappt Details auf, „Clear“ mit Bestätigungsdialog.
- `ui/screens/StatsScreen.kt`: Abschnitt unter den Live-Werten und auch im
  getrennten Zustand; `historyVm` per `hiltViewModel()` als Default-Parameter
  (AppShell/MainActivity unverändert). `fmtBytes` → `internal`.
- `ui/Derive.kt`: neue öffentliche `ifaceDisplayName(iface)` („Wi-Fi“/„Cellular“/…).
- `MqvpnApplication.kt`: `sessionRecorder.start()`.

Tests (`android/app/src/test/kotlin/com/mqvpn/app/history/`):
- `SessionHistoryTest.kt` (7 Tests: Akkumulator, Codec, Store) — **im Chat grün gelaufen**.
- `SessionRecorderTest.kt` (kotlinx-coroutines-test) — dieselbe Logik lief im Chat
  als manuelles Programm mit echten Coroutines korrekt; der Test selbst lief noch nicht.

**Nicht im Chat geprüft:** Gradle-Build, Hilt-Codegen, Compose-Code
(`SessionHistorySection.kt`, `StatsScreen.kt`), `SessionHistoryViewModel.kt`,
Lauf auf einem Gerät. Der Recorder wurde gegen Stubs typgeprüft.

## Aufgaben für dich

1. Repo holen und Patch anwenden:
   ```
   git clone https://github.com/mp0rta/mqvpn.git && cd mqvpn
   git apply --index ../mqvpn-session-history.patch
   ```
   (Der Patch wurde gegen Commit `1430f4e` vom 27.11.2026 erstellt.)
2. Android-Build-Umgebung ohne Android Studio: JDK 17, SDK cmdline-tools,
   Plattform/Build-Tools laut `android/app/build.gradle.kts`, NDK/CMake laut
   `android/sdk-native/build.gradle.kts`. Die Native-Lib braucht die Submodule:
   `git submodule update --init --recursive`.
3. `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug`
   Compilerfehler beheben (v. a. Compose/Hilt), Verhalten nicht ändern.
4. Installieren: `adb install -r app/build/outputs/apk/debug/app-debug.apk`
   Achtung: Die F-Droid-Version ist anders signiert. Entweder vorher deinstallieren
   (Einstellungen gehen verloren — Server/Key notieren!) oder `applicationIdSuffix`
   für einen Debug-Build parallel zur F-Droid-App setzen.
5. Gerätetest mit dem Nutzer:
   - Verbinden, Speedtest, trennen → Eintrag in „Past sessions“ mit plausiblen Werten.
   - WLAN kurz aus/an während der Session → Reconnect-Zähler, Bytes nicht verloren.
   - App per Wischen schließen während verbunden → Session läuft weiter und wird beim
     Trennen trotzdem gespeichert.
   - App-Prozess hart beenden (`adb shell am force-stop org.mqvpn.app`) → nach Neustart
     Eintrag „Interrupted“.
6. Optional, falls der Nutzer will: als Pull Request an `mp0rta/mqvpn` vorschlagen
   (vorher deren `AGENTS.md` beachten: Config-Keys, Control-API und Log-Texte sind
   Kompatibilitäts-Schnittstellen — hier nicht berührt).

## Offene Punkte / Ideen

- Native Zähler (`getStats`) könnten bei Reconnect *nicht* zurückgesetzt werden — der
  Akkumulator funktioniert in beiden Fällen; einzig ein Reset, nach dem der neue
  Zähler binnen einer Sekunde über den alten Wert steigt, würde zu niedrig gezählt.
- Export (CSV teilen) und Diagramm „Durchsatz je Session“ wären einfache Erweiterungen.
