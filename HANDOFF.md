# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Admin Control Center & Config Suite Polish** (`16527faa`..head).
- **Frosted Glass Header Scroll**: Replaced opaque backdrop in `EveAdminUiChrome.java` with `BaseFragmentSimpleGlass.createActionBarFadeDrawable` so Admin cards glide smoothly under the ActionBar.
- **Admin Declutter**: Control Center top row = `Maintenance`, renamed `Premium` & `Reported Questions`, removed duplicate `App & AI Settings` & `"Last updated"` / verbose helper footers across Admin screens, switch-only toggle on `Enable Maintenance Mode`.
- **Live Maintenance Countdown**: Date/Time + preset ETA picker (`+15m`/`+30m`/`+1h`/`Pick Time`/`Clear`); `EveMaintenanceFragment` renders tabular rolling `AnimatedTextView` (`HH:MM:SS` / `MM:SS`) calibrated via Worker `serverTime` + monotonic `elapsedRealtime` and auto-reopens on expiry (`Date.now() >= maintenanceEndAt`).
- **Telegram Links, About & App Updates**: Simplified `Telegram Links` to `Official Support Username` with dual snake/camel backend save fix; renamed `About` & removed `Floating Community Link` from Admin UI; `App Updates` shows `versionName + versionCode`, 1-tap populate, inline validation, and `Preview Student Prompt`.
- **Local Verification**: Backend `tsc --noEmit` + `462/462` tests pass; Python verifier `35/35` OK; `PURITY_ERRORS: []`.
- **Next for Owner**: Verify Admin Control Center glass scroll, decluttered rows, live Maintenance countdown/auto-open, Telegram Support save, About, and App Updates on `Eve-debug-apk`.
