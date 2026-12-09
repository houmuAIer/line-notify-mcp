-- The whole conversation, not only what notifications show: the user's own
-- messages, and LINE's chat-history export merged with what was captured.

-- 1 when the user wrote the message.
ALTER TABLE messages ADD COLUMN from_me INTEGER NOT NULL DEFAULT 0;
-- 'message', or 'system' for lines such as "X left the group" (no sender).
ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'message';
-- 'ms': sent_at is LINE's own timestamp. 'minute': only the minute is known
-- (from a history export); sent_at then keeps the order within that minute.
ALTER TABLE messages ADD COLUMN time_precision TEXT NOT NULL DEFAULT 'ms';
-- Where the message was seen, comma separated: notification, export, screen.
ALTER TABLE messages ADD COLUMN sources TEXT NOT NULL DEFAULT 'notification';

-- Which entry of an imported history (export or screen) each message stands
-- for. Importing the same history again finds its messages through these keys,
-- so nothing is stored twice, and an entry never claims a message that another
-- entry of the same source already claimed. (From 0004 on, only for messages
-- an entry matched: one an entry created has the key as its dedup_key.)
CREATE TABLE history_keys (
  key        TEXT PRIMARY KEY,
  source     TEXT NOT NULL,
  message_id INTEGER NOT NULL REFERENCES messages (id) ON DELETE CASCADE
);
CREATE INDEX idx_history_keys_message ON history_keys (message_id, source);

-- One row per imported history: the stretch of time it covers. Inside it the
-- chat is complete, the user's own messages included.
CREATE TABLE imports (
  id            TEXT PRIMARY KEY,
  source        TEXT NOT NULL,           -- 'export' | 'screen'
  chat          TEXT NOT NULL,
  chat_id       TEXT,
  first_at      INTEGER NOT NULL,        -- epoch ms of the first entry
  covered_until INTEGER NOT NULL,        -- epoch ms: when the history was saved, else its last entry
  entries       INTEGER NOT NULL DEFAULT 0,
  matched       INTEGER NOT NULL DEFAULT 0,
  inserted      INTEGER NOT NULL DEFAULT 0,
  imported_at   INTEGER NOT NULL,
  device_id     TEXT NOT NULL
);
CREATE INDEX idx_imports_chat ON imports (chat);
CREATE INDEX idx_imports_chat_id ON imports (chat_id);
