# Nuta

Natywny, wieloplatformowy odtwarzacz muzyki. Metadane, playlisty, wyszukiwanie
i rekomendacje pochodzą z jednego z dwóch **jawnie wybieranych źródeł danych**
(`DataSource` w Ustawieniach) — **Spotify** albo **ListenBrainz** (wyszukiwanie
przez MusicBrainz) — bez mergowania między nimi: przełączenie na ListenBrainz
działa tak, jakby Spotify nie istniało, i odwrotnie. Samo audio jest zawsze
niezależne od tego wyboru i pochodzi z jednego z dwóch **źródeł audio**
(`AudioSource`) — **YouTube** albo **SoundCloud** (z opcjonalnym trybem AUTO:
YouTube, a przy błędzie automatyczny fallback na SoundCloud dla tego samego
utworu) — odtwarzane we własnym playerze i własnej kolejce. Nuta nie tworzy
playlist w YouTube i nie wymaga logowania do YouTube.

**Darmowe konto wystarcza dla obu źródeł danych.** Spotify nie wymaga Premium
(dźwięk nie pochodzi ze Spotify). ListenBrainz nie wymaga żadnego logowania
w apce — wystarczy publiczny nick i osobisty token API wygenerowany ręcznie
na listenbrainz.org/settings, wklejony w Ustawieniach (bez OAuth/WebView).

W trybie ListenBrainz Nuta **zgłasza odsłuchania** (scrobbling) z powrotem do
serwisu — utwór zaliczany jest po przesłuchaniu połowy długości albo po
4 minutach (reguła ListenBrainz), a w trakcie odtwarzania profil pokazuje
„słucham teraz". To warunek działania rekomendacji: ListenBrainz generuje
`cf/recommendation` oraz playlisty Daily/Weekly Jams wyłącznie z historii
odsłuchań. W trybie Spotify nie zgłaszamy odsłuchań. Odsłuchania bez internetu czekają
na urządzeniu i wysyłają się po powrocie sieci, z właściwym czasem.

Gdy gra zła wersja utworu, można wskazać inny film YouTube: „Wybierz inną wersję”
w menu utworu, a dla bieżącego „Inna wersja” w rozwiniętym playerze.
Wybór jest pamiętany.

**Ulubione w Spotify i ListenBrainz** wyrównuje przycisk „⇅ Synchronizuj" na ekranie
Ulubione. Najpierw pokazuje, co doda i usunie, a zapisuje dopiero po zgodzie. Potem serduszko
zapisuje w obu usługach (można to wyłączyć w tym samym oknie). Usunięcia przenosi od drugiej
synchronizacji, bo pierwsza zapamiętuje stan. Do dopasowania wysyła tytuły i wykonawców do
publicznego API ListenBrainz.

**Podobne utwory** dokłada do kolejki tylko przycisk „♬+” (albo „Graj podobne” w menu
utworu, które go włącza): od razu po włączeniu, a potem gdy zostają najwyżej 3 utwory.
Podobieństwo liczy się od pięciu utworów kolejki naraz, z sesji słuchaczy ListenBrainz.
Dotyczy to także trybu Spotify, więc „♬+” wysyła do publicznego API ListenBrainz tytuły,
wykonawców i albumy (bez konta i tokenu).

Na Androidzie utwory można **pobrać do słuchania bez internetu**: „Pobierz" w menu
utworu (przytrzymanie) albo „Pobierz wszystkie" na playliście i w ulubionych.
Domyślnie pobieranie czeka na Wi-Fi; miejsce i usuwanie są w Ustawieniach.

Stack: **Kotlin Multiplatform + Compose Multiplatform**, toolchain Java 25 LTS,
Gradle Wrapper 9.6.1.

## Status platform

Priorytetem jest **Android** (decyzja z 2026-07-18, szczegóły w
[docs/ANDROID_PLAN.md](docs/ANDROID_PLAN.md)).

| Platforma | Stan |
|---|---|
| **Android** | Realne logowanie Spotify (WebView), prawdziwe repozytorium Spotify, odtwarzanie przez Media3/ExoPlayer z `MediaLibraryService` (tło, ekran blokady, Android Auto). minSdk 26, target/compileSdk 36. |
| **Windows** | Paczka EXE z CI. Logowanie Spotify przez natywny helper WebView2 (`native/spotify-login`), bo osadzony JCEF był odrzucany przez challenge Spotify. |
| **Linux** | Aplikacja Compose Desktop + `mpv` przez IPC; testy GUI w Dockerze przez noVNC. Job CI dla Linuksa jest tymczasowo wyłączony. |
| **macOS** | Planowany, jeszcze nierozpoczęty. |

iOS został świadomie usunięty z wymagań.

## Zasada środowiska budowania

Projekt kompilujemy i testujemy **wyłącznie w Dockerze** — na hoście nie
uruchamiamy `gradlew`, Javy, testów ani SDK (pełne zasady w
[AGENTS.md](AGENTS.md)). Host służy do edycji plików i sterowania Dockerem.
Jedyny wyjątek: diagnostyka aplikacji Windows.

## Budowanie

Desktop (kompilacja + testy w obrazie Docker):

```powershell
.\scripts\build.ps1
```

Android APK (debug, trafia do `artifacts\android\Nuta-debug.apk`):

```powershell
.\scripts\build-android.ps1
```

## Uruchamianie

### Linux GUI przez noVNC

```powershell
.\scripts\run.ps1 -OpenBrowser
```

Oba kroki naraz:

```powershell
.\scripts\run.ps1 -Build -OpenBrowser
```

Adresy lokalne:

- GUI: <http://localhost:6080/vnc.html?autoconnect=true&resize=scale>
- screenshot: <http://localhost:6081/screenshot>
- healthcheck: <http://localhost:6081/health>

Sesja Spotify jest domyślnie trwała w wolumenie `nuta-session`. Czysty
kontener bez zapisanej sesji: `.\scripts\run.ps1 -EphemeralSession`.
Szczegółową diagnostykę playera i IPC włącza `-LogLevel TRACE`.

Zatrzymanie:

```powershell
.\scripts\stop.ps1
```

### Windows — lokalne okno

```powershell
.\scripts\run-windows.ps1
```

Po zmianie kodu uruchom skrypt ponownie. Gradle przebuduje tylko to, co się
zmieniło. Ustawienia, token ListenBrainz, kolejka i sesja Spotify zostają w
`%USERPROFILE%\.local\share\nuta` i nie są czyszczone przy przebudowaniu ani
przy `gradlew clean`.

Wymaga Temurin JDK 25 (Eclipse Adoptium). Skrypt sam go wybiera, nawet gdy
`java` w `PATH` wskazuje starsze Oracle JRE. Dźwięk wymaga `mpv` w `PATH`.
Logowanie Spotify buduje helper
WebView2 przy pierwszym uruchomieniu (potrzebny .NET SDK). Pierwsze pobranie
zależności: `.\scripts\run-windows.ps1 -Online`.

Skróty w oknie (Windows i Linux): spacja — pauza/graj, ←/→ — przewijanie o 10 s,
Ctrl+←/→ — poprzedni/następny utwór. W polu tekstowym nie działają.

### Android — na emulatorze lub telefonie

Wdrożenie zbudowanego APK przez `adb` (instalacja z zachowaniem danych, więc
sesja Spotify nie ginie):

```powershell
python scripts\deploy-android.py            # domyślny APK z artifacts\android
python scripts\deploy-android.py --build    # najpierw zbuduj
python scripts\deploy-android.py --device emulator-5554
```

Podpisany APK release z GitHub Actions (wymaga zalogowanego `gh`):

```powershell
python scripts\download-latest-apk.py --install
```

Zalecana konfiguracja emulatora (obraz **Google Play**, API 36 — ważne dla
aktualizowalnego WebView) jest opisana w
[docs/ANDROID_PLAN.md](docs/ANDROID_PLAN.md).

## Testy

Testy uruchamiają się automatycznie w ramach `scripts\build.ps1` podczas
budowania obrazu.

Do szybkiego sprawdzenia przed pushem służy `scripts\check-desktop.ps1` — kompiluje
kod wspólny i desktopowy oraz uruchamia testy jednostkowe lokalnie w ~5–25 s, zamiast
czekać ~7 minut na CI:

```powershell
.\scripts\check-desktop.ps1            # kompilacja + testy
.\scripts\check-desktop.ps1 -SkipTests # tylko kompilacja
```

Wymaga JDK 25+ na hoście. Nie obejmuje `:androidApp` (brak lokalnego Android SDK) i nie
zastępuje budowania w Dockerze ani CI.

Skrypty przyjmują dodatkowe parametry — opis wyświetla PowerShell:

```powershell
Get-Help .\scripts\run.ps1 -Detailed
```

## CI

Workflow [`.github/workflows/linux-gui.yml`](.github/workflows/linux-gui.yml)
uruchamia się przy każdym pushu i buduje:

- **`build-windows-exe`** — helper logowania WebView2 (`dotnet publish`),
  wbudowanie go w zasoby aplikacji i `:composeApp:packageExe`; artefakty
  `nuta-windows-exe-diagnostic` i `nuta-spotify-login-helper-diagnostic`,
- **`build-android-apk`** — podpisany `:androidApp:assembleRelease`; artefakt
  `nuta-android-apk`. Wymaga sekretów keystore w GitHub Actions Secrets.

Osobny workflow [`youtube-canary.yml`](.github/workflows/youtube-canary.yml), uruchamiany
ręcznie, sprawdza na żywo, czy resolver YouTube nadal daje dźwięk. YouTube potrafi
odrzucać adresy serwerów GitHuba (`LOGIN_REQUIRED`), więc pewniejszy jest test lokalny:
ustaw `NUTA_LIVE_YOUTUBE=1` przed `scripts\check-desktop.ps1`.

Job Linux (AppImage + test GUI przez noVNC) jest zakomentowany i można go
przywrócić w razie potrzeby.

## Architektura

Ścieżka odtwarzania jednego utworu:

```text
DataSourceSelectingRepository — wybiera Spotify albo ListenBrainz (ustawienie DataSource),
      ↓                         deleguje KAŻDĄ metodę SpotifyRepository bez mergowania
  SpotifyRepository            — logowanie i prywatne endpointy web-playera Spotify
  ListenBrainzRepository       — ListenBrainz (playlisty/ulubione/rekomendacje)
                                  + MusicBrainzRepository (wyszukiwanie)
      ↓
SourceSelectingMediaService   — wybiera YouTube albo SoundCloud (ustawienie AudioSource,
      ↓                         AUTO = YouTube z fallbackiem na SoundCloud po błędzie)
  InnerTubeResolver            — wspólne wyszukiwanie YouTube, ranking i strumień audio-only
  SoundCloudMediaService       — nieoficjalne publiczne API SoundCloud
      ↓
AudioPlayer                   — Media3 (Android) / mpv przez IPC (desktop) / Fake (testy GUI)
      ↓
Normalizacja głośności        — działa na samym sygnale audio, niezależnie od źródła:
                                 mpv filtr `loudnorm` (desktop) / `LoudnessAudioProcessor` (Android)
```

Obok tej ścieżki działa `ListenBrainzScrobbler` — obserwuje `AudioPlayer.state`
w `commonMain` (więc jedna implementacja dla Androida i desktopu) i zgłasza
odsłuchania do ListenBrainz, gdy aktywnym `DataSource` jest ListenBrainz.
Nie ingeruje w odtwarzanie: błędy sieci są tylko logowane.

Wszystkie kontrakty (`SpotifyRepository`, `YouTubeMediaService`, `AudioPlayer`) są
zdefiniowane w `commonMain/domain/Contracts.kt` / `commonMain/youtube/YouTubeContracts.kt`
i wstrzykiwane przez `AppContainer`, więc warstwa UI nie zna szczegółów prywatnych
protokołów ani tego, które konkretne źródło jest aktywne. Osobnego `PlaybackCoordinator`
opisanego w pierwotnych ustaleniach (patrz archiwum) nigdy nie powstał — koordynacja jest w implementacjach
`AudioPlayer` i w `ui/App.kt`.

Podział źródeł:

```text
composeApp/src/commonMain   — modele, kontrakty, UI Compose, logging, dane demo,
                               DataSourceSelectingRepository, SourceSelectingMediaService,
                               listenbrainz/, musicbrainz/, net/ (expect/actual HTTP fetch)
composeApp/src/desktopMain  — Spotify/YouTube/SoundCloud dla desktopu, MpvAudioPlayer
androidApp                  — logowanie WebView, repozytorium Spotify, YouTube/SoundCloud
                               media services, Media3 + PlaybackService (LoudnessAudioProcessor)
native/spotify-login        — helper logowania WebView2 dla Windows (C#)
```

Logowanie do Spotify korzysta z prywatnego protokołu web-playera — **bez OAuth,
bez `clientId` i `clientSecret`**. Ten mechanizm może przestać działać bez
ostrzeżenia. Sekrety sesji (`sp_dc`, tokeny) nigdy nie trafiają do logów ani do
repozytorium. SoundCloud (audio) i MusicBrainz (wyszukiwanie w trybie
ListenBrainz) też opierają się na nieoficjalnych/publicznych API bez własnego
logowania. ListenBrainz (metadane/playlisty/rekomendacje) jest jedynym
źródłem z oficjalnym, udokumentowanym API — token wklejany ręcznie w
Ustawieniach, bez żadnego mechanizmu OAuth/WebView w apce.

## Dokumentacja

- [AGENTS.md](AGENTS.md) — opis projektu, moduły i zasady pracy,
- [PROJECT.md](PROJECT.md) — decyzje i ograniczenia, które nadal obowiązują,
- [docs/PROJECT_HISTORIA_2026-07.md](docs/PROJECT_HISTORIA_2026-07.md) — archiwum ustaleń z lipca 2026 (w dużej części nieaktualne),
- [docs/ANDROID_PLAN.md](docs/ANDROID_PLAN.md) — aktualny priorytet i plan Androida,
- [docs/PHASE_1_LINUX_GUI.md](docs/PHASE_1_LINUX_GUI.md),
  [docs/PHASE_2_SPOTIFY_WEB_SESSION.md](docs/PHASE_2_SPOTIFY_WEB_SESSION.md),
  [docs/PHASE_3_YOUTUBE_STREAM.md](docs/PHASE_3_YOUTUBE_STREAM.md) — plany faz,
- [docs/WEBVIEW2_MIGRATION_PLAN.md](docs/WEBVIEW2_MIGRATION_PLAN.md) — migracja
  logowania desktop na WebView2 (status: odłożony),
- [docs/SPOTUBE_PLUGIN_ANALYSIS.md](docs/SPOTUBE_PLUGIN_ANALYSIS.md) — analiza
  rozwiązań wtyczki Spotube.

## Ograniczenia

Spotify i YouTube mogą zmienić API bez zapowiedzi. Nuta opiera się na
niepublicznych mechanizmach obu serwisów, więc wymaga utrzymywania po ich
zmianach. Przed publiczną dystrybucją należy ponownie ocenić zgodność
z regulaminami Spotify i YouTube.

## Licencja

GNU General Public License v3.0 — pełna treść w pliku [LICENSE](LICENSE).
