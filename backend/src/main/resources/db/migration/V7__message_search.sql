-- Search (PRD 3.9, ARCHITECTURE §4). Generated, so no code path can forget to update it: an edit
-- re-indexes the message, and deleting one (body = NULL) takes it out of the index.
-- 'simple' does no English stemming, which suits messages mixing Hindi and English (D12).
ALTER TABLE message ADD COLUMN search_vector TSVECTOR
    GENERATED ALWAYS AS (to_tsvector('simple', body)) STORED;

CREATE INDEX message_search_ix ON message USING GIN (search_vector);
