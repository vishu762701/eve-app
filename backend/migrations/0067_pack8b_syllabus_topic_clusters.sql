-- Pack 8B: Official Syllabus Auto-Download & Smart Weighted Topic Clusters
-- Additive migration extending `exam_topics` with micro-subtopics, weight provenance,
-- dynamic PYQ years string, and server-enforced recommended question counts.

ALTER TABLE exam_topics ADD COLUMN subtopics_json TEXT NOT NULL DEFAULT '[]';
ALTER TABLE exam_topics ADD COLUMN weight_source TEXT NOT NULL DEFAULT '';
ALTER TABLE exam_topics ADD COLUMN pyq_years_used TEXT NOT NULL DEFAULT '';
ALTER TABLE exam_topics ADD COLUMN recommended_questions INTEGER NOT NULL DEFAULT 25;
