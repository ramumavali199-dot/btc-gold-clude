# BTC & Gold OI Analyzer — V2 Upgrade Package

## What Was Fixed & Added

### 1. Background 5-Minute Sync & Persistence (Fixed!)
- **MainActivity.kt**: Starts `OiSyncService` on launch, requests Android 13+ notification permission, schedules `OiSyncWatchdogWorker` (WorkManager 15m backup), registers live broadcast listener (`RECEIVER_NOT_EXPORTED` safe for API 34), and exposes a **non-blocking async OkHttp bridge (`fetchUrlAsync`)** so zero CORS issues and zero touch/scroll freeze.
- **OiSyncService.kt**: Clock-aligned 5-minute sync (`:00, :05, :10...`), `FOREGROUND_SERVICE_TYPE_DATA_SYNC` (API 34+), 50s `PARTIAL_WAKE_LOCK` per fetch, tap-to-open notification `PendingIntent`, `setOnlyAlertOnce(true)`, and proper `onDestroy()` cleanup.
- **NativeOiFetcher.kt**: Fixed `Package` typo -> `package`; fetches **ALL 5 exchanges concurrently** (Deribit, Delta India, Binance Futures + Options + Whale L/S + Basis %, Bybit Futures + Options + Gold, OKX BTC + XAUT) and stores compact ATM options (`±28%` around spot) so SQLite snapshots stay lightweight (~8–12 KB).
- **OiDatabase.kt**: Added `epoch_ms` column, 90-second deduplication (prevents duplicate bars), `getRecentSnapshotsJson(288)`, `getLastSnapshotEpochMs()`, and `clearAll()`.
- **BootReceiver.kt & OiSyncWatchdogWorker.kt**: Automatically restarts background syncing after phone reboot and recovers if Samsung One UI kills the foreground service.

### 2. Trading & Analysis Upgrades (`index.html` V2)
- **Auto-Persistence**: Loads saved live snapshots from Android SQLite (or browser `localStorage`) on startup — zero history loss on close/restart.
- **Binance BTC Options OI (`eapi.binance.com`)**: Added alongside Deribit, Delta India & Bybit.
- **Whale Positioning & Basis %**: Binance Top Trader L/S Position Ratio + Mark-vs-Index Perp Basis % for both **BTC** and **Gold (PAXG/XAUT)**.
- **Liquidity Hunt & Trap Scanner**: Real-time detection of Bull Traps (Call Wall sweep + Call writing/OI fade), Bear Traps (Put Wall sweep + Put defense/flush), Breakouts/Breakdowns, and Gold Perp Basis / Whale Divergences.
- **Fixed CSS typo**: `- { box-sizing: border-box; }` -> `* { box-sizing: border-box; }`.

## How to Apply in Your Project
1. Extract this ZIP.
2. Copy the files into matching paths in your Android project (or GitHub repo):
   - `build.gradle.kts`
   - `app/build.gradle.kts`
   - `app/src/main/AndroidManifest.xml`
   - `app/src/main/assets/index.html`
   - `app/src/main/java/com/pravesh/btcgoldoi/*.kt` (6 Kotlin files: `MainActivity.kt`, `OiSyncService.kt`, `NativeOiFetcher.kt`, `OiDatabase.kt`, `BootReceiver.kt`, `OiSyncWatchdogWorker.kt`)
3. Rebuild APK in Android Studio / GitHub Actions.
4. On your phone: Open the app -> Allow Notification permission -> Tap the amber **"Fix BG Sync"** button in the top bar -> Set Battery to **Unrestricted**.
