-- My Day prompts v1.3 (Product decision 02.12.2026, MOMNA-989): the «WHAT MOMNA SEES TODAY» brief is written by
-- the same AI call as the cards and stored with the day: title, summary, paragraphs, sections[{code,text}].
-- Days generated before v1.3 keep NULL.
ALTER TABLE momna.my_days ADD COLUMN IF NOT EXISTS today_brief JSONB;
