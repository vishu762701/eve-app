# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **EVE Exams & Topic-Wise Autopilot Overhaul Part 2 (Final)**.
- **D1 `0052` + Engine Reliability**: Separate Full/Topic/Manual counters & `last_run` markers, `ORDER BY rowid DESC LIMIT 1000` dedupe + 2x top-up + `needs_review` guard, `adaptive` & progressive difficulty, PDF text ingestion into `syllabus_outline`.
- **Weighted Topic Autopilot & Health**: `selectNextTopicForAutopilot` nightly cron, `fill-missing`, 3-attempt backoff (15m -> 60m -> auto-pause + `TELEGRAM_OWNER_ID` alert), `/api/admin/exams/:id/health`, & `topicCount` in `/api/exams` + `/dashboard`.
- **Admin 3-Tab Polish**: Exam Health card + auto-pause resume banner (`Tests`), Edit Syllabus Outline / PDF Ingest + Topic Autopilot sheet + Per-Topic Difficulty (`Topics`), `Adaptive` calibration (`Autopilot`), & `animateCheck.setDrawLine(false)`.
- **Student Pill Tabs & Weak-Topic Loop**: Visible `Full Mocks | Topic-Wise` `PinnedTabs`, clean `<N> tests` subtitle, topic-named grouped rows + multi-part `BottomSheet`, & 1-tap `Practice Weak Topic` CTA on `EveTestResultFragment`.
- **Next for Owner**: Verify CI green (`Telegram Port Integrity`, `backend`, `Build New Android App (android/)`), deploy Worker + apply D1 migration `0052` (`wrangler d1 migrations apply`), and test on phone (`UNVERIFIED` until device check).
