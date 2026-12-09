-- Fewer rows written per message, and a daily budget for imported histories.
-- D1's free plan allows 100,000 rows written a day, and every index on a
-- table adds a written row to each insert.

-- No query looks messages up by LINE's message id (media are joined through
-- the media table's own index).
DROP INDEX IF EXISTS idx_messages_line_message_id;

-- Rows written by history imports, per UTC day (D1's limits reset at 00:00 UTC).
CREATE TABLE write_budget (
  day  TEXT PRIMARY KEY,   -- 'YYYY-MM-DD' in UTC
  rows INTEGER NOT NULL
);
