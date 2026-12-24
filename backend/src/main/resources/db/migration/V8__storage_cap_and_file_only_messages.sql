-- Storage cap (PRD 3.8): how much a workspace stores is the sum over its attachment rows, so each row
-- says which workspace it belongs to. A conversation never changes workspace.
-- NOT NULL at once is safe only because nothing is deployed yet: the previous version can't insert
-- rows without it.
ALTER TABLE attachment ADD COLUMN workspace_id UUID REFERENCES workspace (id);
UPDATE attachment a SET workspace_id = c.workspace_id FROM conversation c WHERE c.id = a.conversation_id;
ALTER TABLE attachment ALTER COLUMN workspace_id SET NOT NULL;

-- Holds the size too, so adding up a workspace's files reads only the index.
CREATE INDEX attachment_workspace_ix ON attachment (workspace_id) INCLUDE (size_bytes);

-- A message with files needs no text (PRD 3.5). Its body is then '', while NULL still means deleted.
-- That an empty body has files is checked by the application: it concerns two tables.
ALTER TABLE message DROP CONSTRAINT message_body_length_ck;
ALTER TABLE message ADD CONSTRAINT message_body_length_ck CHECK (body IS NULL OR char_length(body) <= 4000);
