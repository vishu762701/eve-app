# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, consolidated Batch 2 push (Phases 1–4) following Batch 1 (`9e442004`).
- **Phase 1 — Global Fixes**:
  - Eliminated `[tg_emoji:...]` leaks across admin UI (`EveAnimatedEmojiHelper` decode/strip + `EveAdminUiChrome.AvatarRowCell` subtitle `TextViewEmojis` + `subtitleFontMetrics`); hardened `actionBarFadeView` backdrop sizing; added shared Telegram `EveAdminExamPickerFragment` with `Last used` section & category badges replacing custom Prompt/Bank pickers.
- **Phase 2 — AI Prompt Studio & Home Banners**:
  - `EveAdminExamPromptFragment`: single top-bar save (`MENU_SAVE`), Discard Changes guard, 4000-char counter + accurate `generator.ts` notes, separated `Generate now` card with progress/cancel & Review Queue deep link, syllabus size/upload-date metadata.
  - `EveAdminBannersFragment` & `EveAdminBannerEditorFragment` + `banners.ts`: removed duplicate add/save rows, `StickerEmptyView`, `UniversalRecyclerView` drag-to-reorder (`PUT /api/banners/reorder`), `120dp` Home mock preview, `PhotoCropActivity` crop, `https://`-only link validation, `Active` toggle, progress + retry.
- **Phase 3 — Questions, Bulk Import, Review Queue, Exams, Exam Detail**:
  - Added `EveAdminQuestionEditorFragment` (native `A/B/C/D`, empty initial topic + suggestion chips, inline AI Format, conditional Hindi, PYQ toggle, inline errors, Live Student Preview) & `EveAdminBulkImportFragment` (2-step preview/dedup + 300-chunk upload + templates).
  - Updated `EveAdminQuestionsFragment` (Topic/PYQ/Flagged/Lang filters, Bulk Topic Change, `msg_download` icon, `StickerEmptyView`), `EveAdminGeneratedTestsReviewFragment` + `EveAdminGeneratedTestDetailFragment` (4 tabs + bulk approve/reject + error retry), `EveAdminExamsFragment` (status filter + `PUT /api/exams/reorder`), `EveAdminExamDetailFragment` (direct vs sub-exam count clarity, distinct icons, Visibility & Status card, strict typed-name Delete, single avatar control).
- **Next for Owner**:
  1. Confirm GitHub Actions CI green & download `Eve-debug-apk`.
  2. Deploy Worker + apply `0041_batch2_metadata.sql` (`npx wrangler d1 migrations apply eve-database --remote`).
  3. Run on-device phone checklist (`UNVERIFIED` on device).
