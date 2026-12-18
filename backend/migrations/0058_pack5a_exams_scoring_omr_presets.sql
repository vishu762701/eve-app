-- Migration 0058: Pack 5A Exams Directory, Full-Parity Exam & Sub-Exam Editor,
-- Central Rational Scoring Engine, OMR 5th-Option Rules & Server-Driven Exam Presets.
-- Additive & D1/SQLite safe; preserves all existing exam/attempt/session rows.

-- 1. Extend exams table with access rules, module toggles, target date, cutoffs, soft-delete & structured JSON specs
ALTER TABLE exams ADD COLUMN access_rule TEXT NOT NULL DEFAULT 'free';
ALTER TABLE exams ADD COLUMN free_mock_limit INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN target_exam_date TEXT NOT NULL DEFAULT '';
ALTER TABLE exams ADD COLUMN enable_full_tests INTEGER NOT NULL DEFAULT 1;
ALTER TABLE exams ADD COLUMN enable_topic_tests INTEGER NOT NULL DEFAULT 1;
ALTER TABLE exams ADD COLUMN enable_pyq_tests INTEGER NOT NULL DEFAULT 1;
ALTER TABLE exams ADD COLUMN enable_leaderboard INTEGER NOT NULL DEFAULT 1;
ALTER TABLE exams ADD COLUMN cutoff_mode TEXT NOT NULL DEFAULT 'off';
ALTER TABLE exams ADD COLUMN official_cutoff_year INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN auto_cutoff_min_sample INTEGER NOT NULL DEFAULT 30;
ALTER TABLE exams ADD COLUMN deleted_at INTEGER NOT NULL DEFAULT 0;
ALTER TABLE exams ADD COLUMN marking_rules_json TEXT NOT NULL DEFAULT '{}';
ALTER TABLE exams ADD COLUMN sections_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE exams ADD COLUMN official_cutoffs_json TEXT NOT NULL DEFAULT '{}';

CREATE INDEX IF NOT EXISTS idx_exams_deleted_parent_order
  ON exams (deleted_at, parent_exam_id, display_order, exam_name);
CREATE INDEX IF NOT EXISTS idx_generated_tests_exam_status
  ON generated_tests (exam_id, status);

-- 2. Extend attempts, attempt_sessions, and generated_tests for immutable marking snapshots & OMR 5th-option metrics
ALTER TABLE attempts ADD COLUMN marking_rules_snapshot_json TEXT NOT NULL DEFAULT '';
ALTER TABLE attempts ADD COLUMN blank_penalty_total REAL NOT NULL DEFAULT 0;
ALTER TABLE attempts ADD COLUMN unmarked_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE attempts ADD COLUMN disqualified_blank_rule INTEGER NOT NULL DEFAULT 0;

ALTER TABLE attempt_sessions ADD COLUMN marking_rules_snapshot_json TEXT NOT NULL DEFAULT '';

ALTER TABLE generated_tests ADD COLUMN marking_rules_json TEXT NOT NULL DEFAULT '';

-- 3. Server-driven India + Rajasthan Exam Presets & Preset Bundles
CREATE TABLE IF NOT EXISTS exam_presets (
  id TEXT PRIMARY KEY,
  slug TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL,
  category TEXT NOT NULL DEFAULT 'General',
  region TEXT NOT NULL DEFAULT 'India',
  is_bundle INTEGER NOT NULL DEFAULT 0,
  default_time_limit_minutes INTEGER NOT NULL DEFAULT 60,
  default_question_count INTEGER NOT NULL DEFAULT 100,
  default_negative_marking_text TEXT NOT NULL DEFAULT '1/4',
  default_ai_language TEXT NOT NULL DEFAULT 'bilingual',
  default_avatar_emoji TEXT NOT NULL DEFAULT '',
  default_avatar_color INTEGER NOT NULL DEFAULT -1,
  official_source_url TEXT NOT NULL DEFAULT '',
  verified_on TEXT NOT NULL DEFAULT '',
  marking_rules_json TEXT NOT NULL DEFAULT '{}',
  sections_json TEXT NOT NULL DEFAULT '[]',
  cutoffs_json TEXT NOT NULL DEFAULT '{}',
  official_cutoff_year INTEGER NOT NULL DEFAULT 0,
  official_cutoffs_json TEXT NOT NULL DEFAULT '{}',
  bundle_sub_exams_json TEXT NOT NULL DEFAULT '[]',
  sort_order INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_exam_presets_region_sort
  ON exam_presets (region, sort_order, name);

-- Seed Rajasthan Exam Presets & Bundles
INSERT OR IGNORE INTO exam_presets (
  id, slug, name, category, region, is_bundle,
  default_time_limit_minutes, default_question_count, default_negative_marking_text, default_ai_language,
  default_avatar_emoji, default_avatar_color, official_source_url, verified_on,
  marking_rules_json, sections_json, cutoffs_json, official_cutoff_year, official_cutoffs_json, bundle_sub_exams_json,
  sort_order, updated_at
) VALUES
(
  'preset_rpsc_ras_pre', 'rpsc-ras-pre', 'RPSC RAS Pre', 'RAS / State PCS', 'Rajasthan', 0,
  180, 150, '1/3', 'bilingual', '🏛️', 4,
  'https://rpsc.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":200,"questionCount":150,"marksPerQuestionNum":4,"marksPerQuestionDen":3,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_gk","name":"General Knowledge & General Science (Rajasthan + India)","questionCount":150}]',
  '{}', 2024, '{"General":100.69,"EWS":100.69,"OBC (NCL)":100.69,"MBC (NCL)":100.69,"SC":91.49,"ST":94.25}', '[]',
  10, 1770000000000
),
(
  'preset_reet_level_1', 'reet-level-1', 'REET Level 1 (Primary)', 'Teaching', 'Rajasthan', 0,
  150, 150, '0', 'bilingual', '📚', 2,
  'https://rajeduboard.rajasthan.gov.in/', '2026-02-01',
  '{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_cdp","name":"Child Development & Pedagogy","questionCount":30},{"id":"sec_lang1","name":"Language I (Hindi)","questionCount":30},{"id":"sec_lang2","name":"Language II (English / Sanskrit)","questionCount":30},{"id":"sec_math","name":"Mathematics","questionCount":30},{"id":"sec_evs","name":"Environmental Studies","questionCount":30}]',
  '{}', 2022, '{"General":90,"EWS":90,"OBC (NCL)":82.5,"MBC (NCL)":82.5,"SC":82.5,"ST":82.5,"PwD":60}', '[]',
  20, 1770000000000
),
(
  'preset_reet_level_2', 'reet-level-2', 'REET Level 2 (Upper Primary)', 'Teaching', 'Rajasthan', 0,
  150, 150, '0', 'bilingual', '🎓', 5,
  'https://rajeduboard.rajasthan.gov.in/', '2026-02-01',
  '{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_cdp","name":"Child Development & Pedagogy","questionCount":30},{"id":"sec_lang1","name":"Language I (Hindi)","questionCount":30},{"id":"sec_lang2","name":"Language II (English / Sanskrit)","questionCount":30},{"id":"sec_subject","name":"Mathematics & Science / Social Studies","questionCount":60}]',
  '{}', 2022, '{"General":90,"EWS":90,"OBC (NCL)":82.5,"MBC (NCL)":82.5,"SC":82.5,"ST":82.5,"PwD":60}', '[]',
  30, 1770000000000
),
(
  'preset_reet_bundle', 'reet-bundle', 'REET Complete Bundle (Level 1 + Level 2)', 'Teaching', 'Rajasthan', 1,
  150, 150, '0', 'bilingual', '📦', 3,
  'https://rajeduboard.rajasthan.gov.in/', '2026-02-01',
  '{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[]', '{}', 2022, '{"General":90,"OBC (NCL)":82.5,"SC":82.5,"ST":82.5}',
  '[{"examName":"REET Level 1 (Primary)","category":"Teaching","timeLimitMinutes":150,"questionCount":150,"negativeMarkingText":"0","markingRules":{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10},"sections":[{"id":"sec_cdp","name":"Child Development & Pedagogy","questionCount":30},{"id":"sec_lang1","name":"Language I","questionCount":30},{"id":"sec_lang2","name":"Language II","questionCount":30},{"id":"sec_math","name":"Mathematics","questionCount":30},{"id":"sec_evs","name":"Environmental Studies","questionCount":30}]},{"examName":"REET Level 2 (Upper Primary)","category":"Teaching","timeLimitMinutes":150,"questionCount":150,"negativeMarkingText":"0","markingRules":{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10},"sections":[{"id":"sec_cdp","name":"Child Development & Pedagogy","questionCount":30},{"id":"sec_lang1","name":"Language I","questionCount":30},{"id":"sec_lang2","name":"Language II","questionCount":30},{"id":"sec_subject","name":"Math & Science / SST","questionCount":60}]}]',
  40, 1770000000000
),
(
  'preset_rssb_patwari', 'rssb-patwari', 'RSSB Patwari', 'Rajasthan Govt', 'Rajasthan', 0,
  180, 150, '1/3', 'bilingual', '🗺️', 1,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":300,"questionCount":150,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_gs","name":"General Science, History, Polity & Geography of India","questionCount":38},{"id":"sec_raj","name":"Geography, History, Culture & Polity of Rajasthan","questionCount":30},{"id":"sec_lang","name":"General English & Hindi","questionCount":22},{"id":"sec_quant","name":"Mental Ability, Reasoning & Basic Numerical Efficiency","questionCount":45},{"id":"sec_comp","name":"Basic Computer","questionCount":15}]',
  '{}', 2021, '{"General":220.7,"EWS":210.0,"OBC (NCL)":219.0,"MBC (NCL)":205.8,"SC":191.8,"ST":187.1}', '[]',
  50, 1770000000000
),
(
  'preset_raj_police_constable', 'rajasthan-police-constable', 'Rajasthan Police Constable', 'Police & Defence', 'Rajasthan', 0,
  120, 150, '1/4', 'bilingual', '🛡️', 0,
  'https://police.rajasthan.gov.in/', '2026-02-01',
  '{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_reason","name":"Reasoning, Logic & Basic Computer Knowledge","questionCount":60},{"id":"sec_gk","name":"General Knowledge, Science & Social Science","questionCount":45},{"id":"sec_raj","name":"Rajasthan History, Culture, Geography & Polity","questionCount":45}]',
  '{}', 2024, '{"General":112,"OBC (NCL)":108,"EWS":105,"SC":96,"ST":92}', '[]',
  60, 1770000000000
),
(
  'preset_cet_graduation', 'cet-graduation', 'RSMSSB CET (Graduation Level)', 'Rajasthan Govt', 'Rajasthan', 0,
  180, 150, '0', 'bilingual', '🎯', 4,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":300,"questionCount":150,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_main","name":"Rajasthan & India GK, Everyday Science, Reasoning, Hindi, English & Computer","questionCount":150}]',
  '{}', 2024, '{"General":120,"OBC (NCL)":120,"EWS":120,"SC":105,"ST":105}', '[]',
  70, 1770000000000
),
(
  'preset_cet_12th', 'cet-12th', 'RSMSSB CET (Senior Secondary / 12th)', 'Rajasthan Govt', 'Rajasthan', 0,
  180, 150, '0', 'bilingual', '📘', 6,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":300,"questionCount":150,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_main","name":"Rajasthan & India GK, General Science, Math, Reasoning, Languages & Computer","questionCount":150}]',
  '{}', 2024, '{"General":120,"OBC (NCL)":120,"EWS":120,"SC":105,"ST":105}', '[]',
  80, 1770000000000
),
(
  'preset_rsmssb_ldc', 'rsmssb-ldc', 'RSMSSB LDC (Clerk Grade II)', 'Rajasthan Govt', 'Rajasthan', 0,
  180, 150, '1/3', 'bilingual', '⌨️', 1,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":100,"questionCount":150,"marksPerQuestionNum":2,"marksPerQuestionDen":3,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_gk","name":"General Knowledge (Rajasthan & India)","questionCount":50},{"id":"sec_sci","name":"Everyday Science","questionCount":50},{"id":"sec_math","name":"Mathematics","questionCount":50}]',
  '{}', 2024, '{"General":132,"OBC (NCL)":126,"EWS":124,"SC":112,"ST":105}', '[]',
  90, 1770000000000
),
(
  'preset_rssb_vdo', 'rssb-vdo', 'RSSB VDO (Gram Vikas Adhikari)', 'Rajasthan Govt', 'Rajasthan', 0,
  180, 160, '1/3', 'bilingual', '🌾', 2,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":200,"questionCount":160,"marksPerQuestionNum":5,"marksPerQuestionDen":4,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_lang","name":"Language Ability (Hindi & English)","questionCount":50},{"id":"sec_math","name":"Mathematics & Basic Numeracy","questionCount":32},{"id":"sec_gk","name":"Current Affairs, GK, Geography & Natural Resources","questionCount":50},{"id":"sec_raj","name":"Rajasthan Agriculture, Economy, History & Culture","questionCount":28}]',
  '{}', 2022, '{"General":125.5,"OBC (NCL)":124.0,"EWS":118.4,"SC":102.3,"ST":99.8}', '[]',
  100, 1770000000000
),
(
  'preset_junior_accountant', 'junior-accountant', 'RSMSSB Junior Accountant & TRA', 'Rajasthan Govt', 'Rajasthan', 0,
  150, 150, '1/3', 'bilingual', '🧮', 5,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":450,"questionCount":150,"marksPerQuestionNum":3,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_hindi","name":"Hindi","questionCount":25},{"id":"sec_eng","name":"English","questionCount":25},{"id":"sec_raj_gk","name":"General Knowledge (Rajasthan)","questionCount":25},{"id":"sec_sci","name":"Everyday Science","questionCount":25},{"id":"sec_math","name":"Mathematics","questionCount":25},{"id":"sec_comp","name":"Computer Fundamentals","questionCount":25}]',
  '{}', 2024, '{"General":520,"OBC (NCL)":505,"EWS":495,"SC":440,"ST":420}', '[]',
  110, 1770000000000
),
(
  'preset_lab_assistant', 'lab-assistant', 'RSMSSB Lab Assistant (Science)', 'Rajasthan Govt', 'Rajasthan', 0,
  120, 100, '1/3', 'bilingual', '🔬', 3,
  'https://rssb.rajasthan.gov.in/syllabus', '2026-02-01',
  '{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":true,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":1,"blankPenaltyDen":3,"disqualifyBlankPct":10,"extraMinutesForE":10}',
  '[{"id":"sec_raj_gk","name":"Rajasthan History, Culture & Geography + Current Affairs","questionCount":50},{"id":"sec_sci","name":"Biology, Physics & Chemistry (Sec. Level)","questionCount":50}]',
  '{}', 2022, '{"General":255,"OBC (NCL)":246,"EWS":235,"SC":215,"ST":198}', '[]',
  120, 1770000000000
),
(
  'preset_bstc', 'rajasthan-bstc', 'Rajasthan BSTC (Pre D.El.Ed.)', 'Teaching', 'Rajasthan', 0,
  180, 200, '0', 'bilingual', '✏️', 6,
  'https://predeledraj2025.in/', '2025-11-15',
  '{"totalMarks":600,"questionCount":200,"marksPerQuestionNum":3,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_mental","name":"Mental Ability","questionCount":50},{"id":"sec_raj","name":"General Awareness of Rajasthan","questionCount":50},{"id":"sec_teach","name":"Teaching Aptitude","questionCount":50},{"id":"sec_lang","name":"Language Ability (English + Hindi / Sanskrit)","questionCount":50}]',
  '{}', 2024, '{"General":420,"OBC (NCL)":405,"EWS":400,"SC":365,"ST":355}', '[]',
  130, 1770000000000
),

-- Seed All-India Exam Presets & Bundles
(
  'preset_upsc_cse', 'upsc-cse-prelims', 'UPSC CSE Prelims (GS Paper I)', 'UPSC / Civil Services', 'India', 0,
  120, 100, '1/3', 'bilingual', '⚖️', 4,
  'https://upsc.gov.in/examinations/active-exams', '2026-02-01',
  '{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_gs1","name":"General Studies Paper I","questionCount":100}]',
  '{}', 2024, '{"General":87.98,"EWS":85.92,"OBC (NCL)":87.28,"SC":79.03,"ST":74.23,"PwD":68.0}', '[]',
  210, 1770000000000
),
(
  'preset_ssc_cgl', 'ssc-cgl', 'SSC CGL (Tier I)', 'SSC', 'India', 0,
  60, 100, '1/4', 'bilingual', '🏛️', 0,
  'https://ssc.gov.in/for-candidates/tentative-calendar', '2026-02-01',
  '{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_gi","name":"General Intelligence & Reasoning","questionCount":25},{"id":"sec_ga","name":"General Awareness","questionCount":25},{"id":"sec_qa","name":"Quantitative Aptitude","questionCount":25},{"id":"sec_en","name":"English Comprehension","questionCount":25}]',
  '{}', 2024, '{"General":153.18,"EWS":142.0,"OBC (NCL)":146.2,"SC":126.8,"ST":118.4}', '[]',
  220, 1770000000000
),
(
  'preset_ssc_cgl_bundle', 'ssc-cgl-bundle', 'SSC CGL Complete Bundle (Tier I + Tier II)', 'SSC', 'India', 1,
  60, 100, '1/4', 'bilingual', '📦', 0,
  'https://ssc.gov.in/for-candidates/tentative-calendar', '2026-02-01',
  '{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[]', '{}', 2024, '{"General":153.18,"EWS":142.0,"OBC (NCL)":146.2,"SC":126.8,"ST":118.4}',
  '[{"examName":"SSC CGL Tier I","category":"SSC","timeLimitMinutes":60,"questionCount":100,"negativeMarkingText":"1/4","markingRules":{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0},"sections":[{"id":"sec_gi","name":"Reasoning","questionCount":25},{"id":"sec_ga","name":"General Awareness","questionCount":25},{"id":"sec_qa","name":"Quantitative Aptitude","questionCount":25},{"id":"sec_en","name":"English","questionCount":25}]},{"examName":"SSC CGL Tier II (Paper I)","category":"SSC","timeLimitMinutes":135,"questionCount":130,"negativeMarkingText":"1/3","markingRules":{"totalMarks":390,"questionCount":130,"marksPerQuestionNum":3,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0},"sections":[{"id":"sec_m1","name":"Mathematical Abilities","questionCount":30},{"id":"sec_r1","name":"Reasoning & GI","questionCount":30},{"id":"sec_en2","name":"English Language","questionCount":45},{"id":"sec_ga2","name":"General Awareness","questionCount":25}]}]',
  230, 1770000000000
),
(
  'preset_ssc_chsl', 'ssc-chsl', 'SSC CHSL (Tier I)', 'SSC', 'India', 0,
  60, 100, '1/4', 'bilingual', '📄', 1,
  'https://ssc.gov.in/', '2026-02-01',
  '{"totalMarks":200,"questionCount":100,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_en","name":"English Language","questionCount":25},{"id":"sec_gi","name":"General Intelligence","questionCount":25},{"id":"sec_qa","name":"Quantitative Aptitude","questionCount":25},{"id":"sec_ga","name":"General Awareness","questionCount":25}]',
  '{}', 2024, '{"General":157.36,"EWS":150.5,"OBC (NCL)":156.6,"SC":139.6,"ST":131.0}', '[]',
  240, 1770000000000
),
(
  'preset_ssc_gd', 'ssc-gd', 'SSC GD Constable', 'SSC', 'India', 0,
  60, 80, '1/8', 'bilingual', '🪖', 2,
  'https://ssc.gov.in/', '2026-02-01',
  '{"totalMarks":160,"questionCount":80,"marksPerQuestionNum":2,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":8,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_gi","name":"General Intelligence & Reasoning","questionCount":20},{"id":"sec_gk","name":"General Knowledge & Awareness","questionCount":20},{"id":"sec_math","name":"Elementary Mathematics","questionCount":20},{"id":"sec_lang","name":"English / Hindi","questionCount":20}]',
  '{}', 2024, '{"General":138,"OBC (NCL)":135,"EWS":132,"SC":120,"ST":114}', '[]',
  250, 1770000000000
),
(
  'preset_ssc_mts', 'ssc-mts', 'SSC MTS & Havaldar', 'SSC', 'India', 0,
  90, 90, '1/3', 'bilingual', '📋', 5,
  'https://ssc.gov.in/', '2026-02-01',
  '{"totalMarks":270,"questionCount":90,"marksPerQuestionNum":3,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_math","name":"Numerical & Mathematical Ability","questionCount":20,"timeLimitMinutes":45},{"id":"sec_reason","name":"Reasoning Ability & Problem Solving","questionCount":20},{"id":"sec_ga","name":"General Awareness","questionCount":25,"timeLimitMinutes":45},{"id":"sec_en","name":"English Language & Comprehension","questionCount":25}]',
  '{}', 2024, '{"General":138,"OBC (NCL)":135,"EWS":133,"SC":124,"ST":118}', '[]',
  260, 1770000000000
),
(
  'preset_rrb_ntpc', 'rrb-ntpc', 'RRB NTPC (CBT 1)', 'Railways', 'India', 0,
  90, 100, '1/3', 'bilingual', '🚆', 3,
  'https://www.rrbcdg.gov.in/', '2026-02-01',
  '{"totalMarks":100,"questionCount":100,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_ga","name":"General Awareness","questionCount":40},{"id":"sec_math","name":"Mathematics","questionCount":30},{"id":"sec_gi","name":"General Intelligence & Reasoning","questionCount":30}]',
  '{}', 2022, '{"General":78.5,"OBC (NCL)":73.2,"EWS":71.4,"SC":65.0,"ST":59.2}', '[]',
  270, 1770000000000
),
(
  'preset_rrb_group_d', 'rrb-group-d', 'RRB Group D (Level 1 CBT)', 'Railways', 'India', 0,
  90, 100, '1/3', 'bilingual', '🚄', 6,
  'https://www.rrbcdg.gov.in/', '2026-02-01',
  '{"totalMarks":100,"questionCount":100,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_sci","name":"General Science","questionCount":25},{"id":"sec_math","name":"Mathematics","questionCount":25},{"id":"sec_gi","name":"General Intelligence & Reasoning","questionCount":30},{"id":"sec_ga","name":"General Awareness & Current Affairs","questionCount":20}]',
  '{}', 2022, '{"General":66.5,"OBC (NCL)":61.8,"EWS":58.0,"SC":54.2,"ST":48.5}', '[]',
  280, 1770000000000
),
(
  'preset_ibps_po_clerk', 'ibps-po-clerk', 'IBPS PO / Clerk Prelims', 'Banking', 'India', 0,
  60, 100, '1/4', 'bilingual', '🏦', 0,
  'https://www.ibps.in/', '2026-02-01',
  '{"totalMarks":100,"questionCount":100,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_en","name":"English Language","questionCount":30,"timeLimitMinutes":20},{"id":"sec_qa","name":"Quantitative Aptitude","questionCount":35,"timeLimitMinutes":20},{"id":"sec_re","name":"Reasoning Ability","questionCount":35,"timeLimitMinutes":20}]',
  '{}', 2024, '{"General":48.5,"OBC (NCL)":47.0,"EWS":46.5,"SC":41.0,"ST":36.5}', '[]',
  290, 1770000000000
),
(
  'preset_sbi_po_clerk', 'sbi-po-clerk', 'SBI PO / Clerk Prelims', 'Banking', 'India', 0,
  60, 100, '1/4', 'bilingual', '💳', 4,
  'https://sbi.co.in/web/careers', '2026-02-01',
  '{"totalMarks":100,"questionCount":100,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_en","name":"English Language","questionCount":30,"timeLimitMinutes":20},{"id":"sec_qa","name":"Quantitative Aptitude","questionCount":35,"timeLimitMinutes":20},{"id":"sec_re","name":"Reasoning Ability","questionCount":35,"timeLimitMinutes":20}]',
  '{}', 2024, '{"General":59.25,"OBC (NCL)":57.5,"EWS":57.0,"SC":52.0,"ST":47.5}', '[]',
  300, 1770000000000
),
(
  'preset_ctet', 'ctet', 'CTET (Paper I / Paper II)', 'Teaching', 'India', 0,
  150, 150, '0', 'bilingual', '🍎', 2,
  'https://ctet.nic.in/', '2026-02-01',
  '{"totalMarks":150,"questionCount":150,"marksPerQuestionNum":1,"marksPerQuestionDen":1,"wrongPenaltyNum":0,"wrongPenaltyDen":1,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_cdp","name":"Child Development & Pedagogy","questionCount":30},{"id":"sec_l1","name":"Language I","questionCount":30},{"id":"sec_l2","name":"Language II","questionCount":30},{"id":"sec_sub","name":"Mathematics & EVS / Science / SST","questionCount":60}]',
  '{}', 2024, '{"General":90,"OBC (NCL)":82,"EWS":90,"SC":82,"ST":82}', '[]',
  310, 1770000000000
),
(
  'preset_nda', 'upsc-nda', 'UPSC NDA (Mathematics)', 'Police & Defence', 'India', 0,
  150, 120, '1/3', 'bilingual', '⚔️', 1,
  'https://upsc.gov.in/', '2026-02-01',
  '{"totalMarks":300,"questionCount":120,"marksPerQuestionNum":5,"marksPerQuestionDen":2,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_math","name":"Mathematics","questionCount":120}]',
  '{}', 2024, '{"General":305}', '[]',
  320, 1770000000000
),
(
  'preset_cds', 'upsc-cds', 'UPSC CDS (GK / English)', 'Police & Defence', 'India', 0,
  120, 120, '1/3', 'bilingual', '🎖️', 5,
  'https://upsc.gov.in/', '2026-02-01',
  '{"totalMarks":100,"questionCount":120,"marksPerQuestionNum":5,"marksPerQuestionDen":6,"wrongPenaltyNum":1,"wrongPenaltyDen":3,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_gs","name":"General Knowledge","questionCount":120}]',
  '{}', 2024, '{"General":132}', '[]',
  330, 1770000000000
),
(
  'preset_neet', 'neet-ug', 'NEET UG (Medical)', 'Medical & Engineering', 'India', 0,
  180, 180, '1/4', 'bilingual', '🩺', 3,
  'https://neet.nta.nic.in/', '2026-02-01',
  '{"totalMarks":720,"questionCount":180,"marksPerQuestionNum":4,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_phy","name":"Physics","questionCount":45},{"id":"sec_chem","name":"Chemistry","questionCount":45},{"id":"sec_bio","name":"Biology (Botany + Zoology)","questionCount":90}]',
  '{}', 2024, '{"General":650,"EWS":645,"OBC (NCL)":645,"SC":540,"ST":505,"PwD":260}', '[]',
  340, 1770000000000
),
(
  'preset_jee_main', 'jee-main', 'JEE Main (B.E./B.Tech)', 'Medical & Engineering', 'India', 0,
  180, 75, '1/4', 'bilingual', '⚛️', 6,
  'https://jeemain.nta.nic.in/', '2026-02-01',
  '{"totalMarks":300,"questionCount":75,"marksPerQuestionNum":4,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":4,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_phy","name":"Physics","questionCount":25},{"id":"sec_chem","name":"Chemistry","questionCount":25},{"id":"sec_math","name":"Mathematics","questionCount":25}]',
  '{}', 2024, '{"General":93.23,"EWS":81.32,"OBC (NCL)":79.67,"SC":60.09,"ST":46.69}', '[]',
  350, 1770000000000
),
(
  'preset_cuet', 'cuet-ug', 'CUET UG (Domain / General Test)', 'University Entrance', 'India', 0,
  45, 50, '1/5', 'bilingual', '🎓', 4,
  'https://exams.nta.ac.in/CUET-UG/', '2026-02-01',
  '{"totalMarks":250,"questionCount":50,"marksPerQuestionNum":5,"marksPerQuestionDen":1,"wrongPenaltyNum":1,"wrongPenaltyDen":5,"omrFifthOptionEnabled":false,"explicitEPenaltyNum":0,"explicitEPenaltyDen":1,"blankPenaltyNum":0,"blankPenaltyDen":1,"disqualifyBlankPct":10,"extraMinutesForE":0}',
  '[{"id":"sec_main","name":"Domain / General Aptitude","questionCount":50}]',
  '{}', 2024, '{"General":195,"OBC (NCL)":180,"EWS":185,"SC":155,"ST":140}', '[]',
  360, 1770000000000
);
