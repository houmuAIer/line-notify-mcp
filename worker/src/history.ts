// Histories of a whole chat, the user's own messages included: LINE's
// "send chat history" export, and later what the phone reads off LINE's
// screen. Each entry is matched to a message already stored (usually one
// captured from a notification) or stored as a new one, so a chat reads as
// one conversation however its messages arrived.
import type { Env } from './env';
import { excludedSql, isExcluded } from './db';

export type HistorySource = 'export' | 'screen';

export interface HistoryEntry {
  /** Stable for the same entry of the same history, e.g. "export:<sha256>". */
  key: string;
  /** Epoch ms of the start of the minute it was sent in: histories show times to the minute. */
  minute: number;
  /** '' for system lines. */
  sender: string;
  from_me: boolean;
  kind: 'message' | 'system';
  body: string;
}

export interface HistoryBatch {
  import_id: string;
  source: HistorySource;
  chat: string;
  chat_id: string | null;
  is_group: boolean;
  /**
   * The stretch this import shows whole. For an export: from its first entry
   * (or [covered_from]) to when it was saved. For the screen: only when the
   * phone says so (a 1:1 chat read without gaps), exactly as given.
   */
  covered_from: number | null;
  covered_until: number | null;
  /** In the history's order. */
  entries: HistoryEntry[];
}

/** A stored message that an entry could stand for. */
export interface Candidate {
  id: number;
  sender: string;
  body: string;
  from_me: number;
  sent_at: number;
  /** The key of the entry of this source that already claimed it. */
  claimed_key: string | null;
}

export interface Plan {
  updates: { id: number; key: string | null; body: string; from_me: number }[];
  inserts: { key: string; sent_at: number; sender: string; body: string; from_me: number; kind: string }[];
  matched: number;
}

const MINUTE = 60_000;
/** A notification's timestamp is LINE's own; the history shows the same moment floored to the minute. Allow for clocks a little apart. */
const MATCH_BEFORE = MINUTE;
const MATCH_AFTER = 2 * MINUTE;

export function normalize(text: string): string {
  return text.normalize('NFC').replace(/\s+/g, ' ').trim();
}

// What LINE writes in place of an attachment: "[写真]" in a history, "写真を送信しました" in a notification.
const PLACEHOLDERS: [string, RegExp][] = [
  ['sticker', /^\[(スタンプ|Sticker)\]$|スタンプを送信しました|sent a sticker/i],
  ['photo', /^\[(写真|Photo|アルバム|Album)\]$|写真を送信しました|sent a photo/i],
  ['video', /^\[(動画|Video)\]$|動画を送信しました|sent a video/i],
  ['file', /^\[(ファイル|File)\]$|ファイルを送信しました|sent a file/i],
  ['voice', /^\[(ボイスメッセージ|Voice message)\]$|ボイスメッセージを送信しました|sent a voice message/i],
  ['location', /^\[(位置情報|Location)\]$|位置情報を送信しました|sent a location/i],
];

export function placeholderKind(text: string): string | null {
  const t = normalize(text);
  return PLACEHOLDERS.find(([, pattern]) => pattern.test(t))?.[0] ?? null;
}

/** Notifications cut long messages, sometimes with an ellipsis; the history has them whole. */
export function sameBody(a: string, b: string): boolean {
  const na = normalize(a);
  const nb = normalize(b);
  if (na === nb) return true;
  const ka = placeholderKind(na);
  if (ka !== null && ka === placeholderKind(nb)) return true;
  const [shorter, longer] = na.length <= nb.length ? [na, nb] : [nb, na];
  const stem = shorter.replace(/(…|\.\.\.)$/, '').trimEnd();
  return stem.length >= 20 && longer.startsWith(stem);
}

function sameAuthor(entry: HistoryEntry, c: Candidate): boolean {
  if (entry.from_me !== (c.from_me === 1)) {
    // Own messages captured before from_me existed carry the user's name and from_me = 0.
    return entry.from_me && c.sender === entry.sender;
  }
  if (entry.from_me) return true;
  // Names can differ (a nickname set on the phone); a long identical text in the same minute cannot.
  return c.sender === entry.sender || normalize(entry.body).length >= 8;
}

/** The fuller of two texts for the same message. */
function better(fromHistory: string, stored: string): string {
  if (placeholderKind(stored) !== null && placeholderKind(fromHistory) !== null) return stored;
  return normalize(fromHistory).length > normalize(stored).length ? fromHistory : stored;
}

/**
 * Decides, for each entry in order, which stored message it is, or that it is
 * new. A new entry gets a time inside its minute that keeps the history's
 * order next to the messages around it.
 */
export function planHistory(entries: HistoryEntry[], candidates: Candidate[]): Plan {
  const byKey = new Map<string, Candidate>();
  for (const c of candidates) if (c.claimed_key) byKey.set(c.claimed_key, c);
  const sorted = [...candidates].sort((a, b) => a.sent_at - b.sent_at || a.id - b.id);
  const used = new Set<number>();
  const plan: Plan = { updates: [], inserts: [], matched: 0 };
  let previous = -Infinity;

  for (const entry of entries) {
    let match = byKey.get(entry.key);
    const known = match !== undefined;
    if (!match) {
      match = sorted.find(
        (c) =>
          !used.has(c.id) &&
          c.claimed_key === null &&
          c.sent_at >= entry.minute - MATCH_BEFORE &&
          c.sent_at < entry.minute + MATCH_AFTER &&
          entry.kind === 'message' &&
          sameAuthor(entry, c) &&
          sameBody(entry.body, c.body)
      );
    }
    if (match) {
      used.add(match.id);
      plan.matched++;
      previous = match.sent_at;
      const body = better(entry.body, match.body);
      const fromMe = entry.from_me ? 1 : 0;
      if (!known || body !== match.body || fromMe !== match.from_me) {
        plan.updates.push({ id: match.id, key: known ? null : entry.key, body, from_me: fromMe });
      }
      continue;
    }
    const sentAt = Math.min(Math.max(entry.minute, previous + 1), entry.minute + MINUTE - 1);
    previous = sentAt;
    plan.inserts.push({
      key: entry.key,
      sent_at: sentAt,
      sender: entry.sender,
      body: entry.body,
      from_me: entry.from_me ? 1 : 0,
      kind: entry.kind,
    });
  }
  return plan;
}

export interface HistoryResult {
  excluded: boolean;
  matched: number;
  inserted: number;
  /** Set when today's budget for history writes is used up: nothing was stored. Seconds until it resets. */
  retry_after?: number;
}

// Rows D1 counts as written. A new message: the row and its four indexes
// (dedup_key, sent_at, chat+sent_at, chat_id+sent_at). A matched one: the
// updated row, plus its history key (row, primary key, message_id index).
const ROWS_PER_INSERT = 5;
const ROWS_PER_MATCH = 4;
// imports (row, primary key), devices, write_budget (row, primary key).
const ROWS_PER_REQUEST = 5;
const ROWS_PER_IMPORT = 2;
/**
 * Rows written by history imports per UTC day. D1's free plan allows 100,000
 * in all; the rest is left for notifications. A large history goes up over
 * several days.
 */
export const DEFAULT_HISTORY_DAILY_ROWS = 50_000;

const utcDay = (now: number) => new Date(now).toISOString().slice(0, 10);

/** Seconds until the next 00:00 UTC, when D1's daily limits (and this budget) reset, plus a few minutes. */
export function secondsUntilReset(now: number): number {
  const next = Date.UTC(new Date(now).getUTCFullYear(), new Date(now).getUTCMonth(), new Date(now).getUTCDate() + 1);
  return Math.ceil((next - now) / 1000) + 300;
}

const chatCondition = `(CASE WHEN ?2 IS NOT NULL THEN (m.chat_id = ?2 OR (m.chat_id IS NULL AND m.chat = ?3)) ELSE m.chat = ?3 END)`;

export async function storeHistory(env: Env, deviceId: string, batch: HistoryBatch, now = Date.now()): Promise<HistoryResult> {
  if (batch.entries.length === 0) return { excluded: false, matched: 0, inserted: 0 };
  if (await isExcluded(env, batch.chat, batch.chat_id)) return { excluded: true, matched: 0, inserted: 0 };

  const minutes = batch.entries.map((e) => e.minute);
  const from = Math.min(...minutes) - MATCH_BEFORE;
  const to = Math.max(...minutes) + MATCH_AFTER;
  // A message an entry of this source created carries the entry's key as its
  // dedup_key; a message an entry matched has the key in history_keys.
  const [{ results: candidates }, used] = await Promise.all([
    env.DB.prepare(
      `SELECT m.id, m.sender, m.body, m.from_me, m.sent_at,
              COALESCE(k.key, CASE WHEN substr(m.dedup_key, 1, length(?1) + 1) = ?1 || ':' THEN m.dedup_key END) AS claimed_key
       FROM messages m LEFT JOIN history_keys k ON k.message_id = m.id AND k.source = ?1
       WHERE ${chatCondition} AND m.sent_at >= ?4 AND m.sent_at < ?5`
    )
      .bind(batch.source, batch.chat_id, batch.chat, from, to)
      .all<Candidate>(),
    env.DB.prepare('SELECT rows FROM write_budget WHERE day = ?')
      .bind(utcDay(now))
      .first<{ rows: number }>()
      .then((row) => row?.rows ?? 0),
  ]);

  const plan = planHistory(batch.entries, candidates);
  const firstAt = batch.covered_from ?? Math.min(...minutes);
  // The screen shows a window of a chat: it covers only what the phone vouches for.
  const coveredUntil =
    batch.source === 'screen'
      ? batch.covered_until
      : Math.max(batch.covered_until ?? 0, Math.max(...minutes) + MINUTE - 1);
  const covers = coveredUntil !== null && coveredUntil > firstAt;
  // Entries already stored, sent again without a stretch to record: nothing to write.
  if (plan.inserts.length === 0 && plan.updates.length === 0 && !covers) {
    return { excluded: false, matched: plan.matched, inserted: 0 };
  }
  const cost =
    plan.inserts.length * ROWS_PER_INSERT +
    plan.updates.filter((u) => u.key).length * ROWS_PER_MATCH +
    ROWS_PER_REQUEST -
    (covers ? 0 : ROWS_PER_IMPORT);
  const budget = Number(env.HISTORY_DAILY_ROWS) || DEFAULT_HISTORY_DAILY_ROWS;
  // The first slice of a day always goes through, so a budget smaller than one slice cannot stall an import.
  if (used > 0 && used + cost > budget) {
    return { excluded: false, matched: 0, inserted: 0, retry_after: secondsUntilReset(now) };
  }
  const v = (field: string) => `json_extract(value, '$.${field}')`;

  const statements: D1PreparedStatement[] = [];
  if (plan.updates.length) {
    statements.push(
      env.DB.prepare(
        `UPDATE messages SET body = u.body, from_me = u.from_me,
           sources = CASE WHEN instr(',' || messages.sources || ',', ',' || ?2 || ',') > 0
                          THEN messages.sources ELSE messages.sources || ',' || ?2 END
         FROM (SELECT ${v('id')} AS id, ${v('body')} AS body, ${v('from_me')} AS from_me FROM json_each(?1)) AS u
         WHERE messages.id = u.id`
      ).bind(JSON.stringify(plan.updates), batch.source),
      env.DB.prepare(
        `INSERT OR IGNORE INTO history_keys (key, source, message_id)
         SELECT ${v('key')}, ?2, ${v('id')} FROM json_each(?1) WHERE ${v('key')} IS NOT NULL`
      ).bind(JSON.stringify(plan.updates), batch.source)
    );
  }
  const insertIndex = statements.length;
  if (plan.inserts.length) {
    statements.push(
      env.DB.prepare(
        `INSERT OR IGNORE INTO messages
           (dedup_key, chat, chat_id, sender, body, is_group, sent_at, received_at, device_id,
            from_me, kind, time_precision, sources)
         SELECT ${v('key')}, ?2, ?3, ${v('sender')}, ${v('body')}, ?4, ${v('sent_at')}, ?5, ?6,
                ${v('from_me')}, ${v('kind')}, 'minute', ?7
         FROM json_each(?1)
         WHERE NOT ${excludedSql('?2', '?3')}`
      ).bind(JSON.stringify(plan.inserts), batch.chat, batch.chat_id, batch.is_group ? 1 : 0, now, deviceId, batch.source)
    );
  }
  if (covers) statements.push(
    env.DB.prepare(
      `INSERT INTO imports (id, source, chat, chat_id, first_at, covered_until, entries, matched, inserted, imported_at, device_id)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
       ON CONFLICT (id) DO UPDATE SET
         first_at = MIN(first_at, excluded.first_at),
         covered_until = MAX(covered_until, excluded.covered_until),
         entries = entries + excluded.entries,
         matched = matched + excluded.matched,
         inserted = inserted + excluded.inserted,
         imported_at = excluded.imported_at`
    ).bind(
      batch.import_id,
      batch.source,
      batch.chat,
      batch.chat_id,
      firstAt,
      coveredUntil,
      batch.entries.length,
      plan.matched,
      plan.inserts.length,
      now,
      deviceId
    )
  );
  statements.push(
    env.DB.prepare('UPDATE devices SET last_seen_at = ? WHERE id = ?').bind(now, deviceId),
    env.DB.prepare(
      `INSERT INTO write_budget (day, rows) VALUES (?1, ?2)
       ON CONFLICT (day) DO UPDATE SET rows = rows + excluded.rows`
    ).bind(utcDay(now), cost)
  );
  const results = await env.DB.batch(statements);
  const inserted = plan.inserts.length ? (results[insertIndex].meta.changes ?? 0) : 0;
  return { excluded: false, matched: plan.matched, inserted };
}

export interface Coverage {
  source: string;
  first_at: number;
  covered_until: number;
}

/** The stretches of time in which a chat was imported whole. */
export async function coverageOf(env: Env, chat: string): Promise<Coverage[]> {
  const { results } = await env.DB.prepare(
    `SELECT source, first_at, covered_until FROM imports WHERE chat = ?1 OR chat_id = ?1 ORDER BY first_at`
  )
    .bind(chat)
    .all<Coverage>();
  return results;
}

/** True when [from, to] lies inside the imported stretches, joined where they touch or overlap. */
export function isCovered(coverage: Coverage[], from: number, to: number): boolean {
  let reach = -Infinity;
  for (const c of [...coverage].sort((a, b) => a.first_at - b.first_at)) {
    if (c.first_at > from && c.first_at > reach) break;
    if (c.first_at <= Math.max(from, reach)) reach = Math.max(reach, c.covered_until);
    if (reach >= to) return true;
  }
  return false;
}
