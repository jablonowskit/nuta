# Pomysły na ulepszenia

Lista otwartych pomysłów, żeby nic nie zginęło między sesjami. Po zrobieniu punkt
usuń stąd — historia jest w gicie. Rozmiar to zgrubna ocena: mały ≈ jeden commit,
średni ≈ kilka plików, duży ≈ zmiana architektury.

## Do zrobienia

### Słuchanie
- **Crossfade** (duży) — przejścia są już bez przerwy (`Media3AudioPlayer.armUpNext`), ale bez
  nakładania utworów; to wymagałoby dwóch playerów naraz.

## Drobne rzeczy techniczne
- **Desktop: wyszukiwanie Spotify** — REST `/v1/search` z tokenem web playera
  prawdopodobnie zawsze pada (komentarz w kodzie Androida); niezweryfikowane.
- **Błędne scrobble sprzed 97fc334** — na koncie zostały podwójne wpisy z auto-przejść (nowy
  utwór z `listened_at` startu poprzedniego, np. 27.10 i 26.10). Usunięcie wymaga tokenu
  (`/1/delete-listen` z `listened_at` + `recording_msid`).
