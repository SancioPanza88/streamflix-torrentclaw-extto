# Fork StreamFlix + provider TorrentClaw e EXT.to

Base: [streamflix-reborn2/streamflix](https://git.gay/streamflix-reborn2/streamflix)
(commit `114c10e`). Questa cartella è stata creata sul Desktop
(`streamflix-torrentclaw-extto\streamflix`) **senza installare nulla in locale**:
la build avviene solo su GitHub Actions.

## Cosa è stato aggiunto

| File | Cosa fa |
|---|---|
| `providers/TorrentClawProvider.kt` | Provider **TorrentClaw** via API pubblica (`/api/v1/search`, `/popular`, `/recent`), con fallback anonimo a scrape della pagina web del contenuto per i magnet. |
| `providers/ExtToProvider.kt` | Provider **EXT.to** via scraping + bypass Cloudflare con il `WebViewResolver` già presente nell'app (pattern GuardaSerie). |
| `utils/DebridResolver.kt` | Risolve i magnet in URL diretti per ExoPlayer via **TorBox** (prima) o **Real-Debrid**. |
| `providers/Provider.kt` | Registrazione dei due provider nella mappa `Provider.providers`. |
| `MainMobileActivity.kt` / `MainTvActivity.kt` | `ExtToProvider.init(this)` come gli altri provider WebView. |
| `.github/workflows/build-apk.yml` | Build su push `main`: produce `assembleRelease` (non firmata) + `assembleDebug` (installabile = firmata debug) come artifact scaricabile. |
| `app/build.gradle` | `versionCode 188` / `versionName "1.7.259"` + nuove `BuildConfig` opzionali. |

Entrambi i provider compaiono nella lista provider con lingua `it`
(nomi: **TorrentClaw**, **EXT.to**).

## Chiavi API / secrets (opzionali ma consigliati)

Nel repo GitHub: *Settings → Secrets and variables → Actions → New repository secret*.

| Secret | Dove prenderlo | A cosa serve |
|---|---|---|
| `TORRENTCLAW_API_KEY` | Gratis su https://torrentclaw.com/register | Senza, l'API TorrentClaw omette magnet/infoHash: l'app ripiega sullo scrape anonimo delle pagine web (funziona, ma più lento/fragile). |
| `TORBOX_API_KEY` | Account TorBox | **Necessaria per riprodurre** i torrent TorrentClaw/EXT.to (risolve i magnet in link diretti). |
| `REALDEBRID_API_KEY` | Account Real-Debrid | Alternativa a TorBox per la riproduzione. Almeno una delle due. |
| `TMDB_API_KEY` | (già usato dal progetto upstream) | Poster/unlock TMDB per provider come EXT.to. |

Senza chiave debrid: browsing/liste server funzionano, ma toccando un server
il player mostra l'errore esplicativo di `DebridResolver` (ExoPlayer non può
riprodurre un magnet direttamente).

## Come ottenere l'APK

1. Push del branch `main` su GitHub → parte il workflow **Build APK (TorrentClaw + EXT.to fork)**.
2. A fine build (prima esecuzione ~20-30 min), apri la run → sezione **Artifacts**
   → scarica `streamflix-torrentclaw-extto-apk`.
3. Dentro lo zip: `app-release-unsigned.apk` (non installabile senza firma) e
   l'APK **debug** `*.debug.apk` (installabile subito; `applicationId` con
   suffisso `.debug`, quindi convive con l'app originale).
   Per APK release firmati servono i secrets `KEYSTORE`, `SIGNING_KEY_ALIAS`,
   `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_PASSWORD` (come upstream in `release.yml`).

## Note oneste / limiti

- **EXT.to** è dietro Cloudflare: da questa macchina non è stato possibile
  ispezionarne l'HTML (403 `challenge`). Il provider usa parsing generico
  difensivo + WebView: se il template del sito cambia, tocca ritoccare i
  selettori in `ExtToProvider.parseResults` / URL di ricerca.
- Le serie TorrentClaw costruiscono stagioni/episodi dai torrent indicizzati
  (campi `season`/`episode` o pattern `S01E02` nei nomi): per pack senza
  metadati viene sintetizzata Stagione 1 / Episodio 1.
- L'in-app updater upstream punta ancora a git.gay: se upstream rilascia una
  versione > 1.7.259 l'app suggerirà l'update a una build senza questi provider.
- Solo uso personale/educativo: l'app non hosta contenuti; i contenuti sono
  di terze parti (vedi disclaimer upstream nel `README.md`).
