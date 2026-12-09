# Fork StreamFlix + provider TorrentClaw e EXT.to (senza chiavi)

Base: [streamflix-reborn2/streamflix](https://git.gay/streamflix-reborn2/streamflix)
(commit `114c10e`). Cartella sul Desktop: `streamflix-torrentclaw-extto\streamflix`.
**Nessuna installazione in locale**: la build avviene solo su GitHub Actions.

## Riproduzione SENZA chiavi (come gli altri provider)

I magnet non sono riproducibili da ExoPlayer, e sia TorrentClaw sia ext.to
(distribuiscono solo magnet) non offrono stream diretti anonimi: verificato
sulla pagina TorrentClaw, il sito stesso dice «collega un account debrid per
guardare online» e nell'HTML non c'è nessun m3u8/mp4.

Soluzione adottata — **motore torrent in-app** (nessuna chiave richiesta):

- `utils/TorrentStreamResolver.kt`: avvia lo streaming P2P del magnet e
  restituisce al player un URL `http://127.0.0.1:18080/stream/<token>/video.mkv`
  servito in locale con supporto Range (pezzi prioritizzati in sequenza).
  Aggiunge automaticamente tracker pubblici ai magnet che ne sono privi.
- Libreria vendorizzata (sorgenti Java nel repo, vedi
  `app/src/main/java/com/github/se_bastiaan/NOTICE.TORRENTSTREAM.txt`):
  TorrentStream + TorrentStreamServer (fork `popcorn-16kb` di
  se-bastiaan, libtorrent4j 2.1.0-39 da Maven Central).
  Patch locali documentate nel NOTICE (selezione file episodio per hint
  `S01E02`, contenitori webm/ts/m4v extra).
- Le chiavi debrid (TorBox/Real-Debrid) restano solo **fallback opzionale**
  se presenti nei secrets: non servono a nulla qui.

Comportamento per l'utente: apri TorrentClaw/EXT.to → scegli un titolo →
tocca un server → parte il buffering torrent e il play, come gli altri
provider. I torrent con pochi seeder possono impiegare fino a ~3 minuti
(pipetto di metadata/peers) prima del play; in tal caso il player mostra
l'errore e propone il server successivo.

## Provider

| Provider | Come funziona |
|---|---|
| **TorrentClaw** | API pubblica `/api/v1/search|popular|recent` (header `X-Search-Source: streamflix`). Senza chiave gratuita l'API omette magnet/hash → fallback automatico allo scrape della pagina web del contenuto (SSR con magnet anche da anonimo, verificato). |
| **EXT.to** | Scraping con gestione Cloudflare **come gli altri provider** (GuardaSerie): senza cookie `cf_clearance` va dritto in `WebViewResolver` (dialog visibile se serve il tap su Turnstile); dopo la clearance, OkHttp la riusa via `NetworkClient.cookieJar` (stesso UA mobile di WebView, perché la clearance è legata a IP+UA). Nessun host alternativo di ext.to è fuori da Cloudflare (verificato: www/rss/search tutto 403 challenge). Parsing difensivo generico (anchor dettaglio + regex magnet/episodi). |

Entrambi registrati in `Provider.providers` (lingua `it`), version `1.7.260`.

## Secrets (tutti opzionali)

| Secret | Note |
|---|---|
| `TORRENTCLAW_API_KEY` | Gratis su torrentclaw.com/register. Senza: fallback scrape anonimo (funziona). |
| `TORBOX_API_KEY` / `REALDEBRID_API_KEY` | Solo fallback debrid se lo streaming P2P fallisce. **Non richieste.** |
| `TMDB_API_KEY` | Già usato upstream per poster/dettagli. |

## APK

Push su `main` → workflow **Build APK (TorrentClaw + EXT.to fork)** →
artifact `streamflix-torrentclaw-extto-apk` con release unsigned +
debug installabile (secrets `KEYSTORE*` per release firmate). Gli APK della
run sono anche in `Desktop\streamflix-torrentclaw-extto\apk\`.

## Limiti noti

- Streaming P2P: dipende dai seeder del singolo torrent; i pack di stagione
  selezionano il file via hint episodio (`SxxExx` nel nome) o il file più grande.
- EXT.to: struttura **verificata con scraping reale** del sito (stealth +
  solve Cloudflare): catalogo `/{slug}-m{id}/` e `/{slug}-s{id}/`, ricerca
  `/browse/?q=`, righe `a.torrent-title-link`, magnet via AJAX firmato
  (`getSearchMagnet.php`/`getTorrentMagnet.php`, HMAC-SHA256 con token
  pagina) — endpoint provato live con click reale (200, magnet valido).
  In-app il bypass Cloudflare resta quello degli altri provider
  (WebView + riuso cookie `cf_clearance`).
- L'in-app updater upstream punta a git.gay: versi > 1.7.260 upstream
  sostituirebbero questa build.
- Solo uso personale/educativo (vedi disclaimer upstream nel `README.md`).
