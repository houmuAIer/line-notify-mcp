import { env, SELF } from 'cloudflare:test';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createPairingCode } from '../src/db';
import { isCovered, planHistory, sameBody, type Candidate, type HistoryEntry } from '../src/history';
import { accessToken, callTool } from './helpers';

const BASE = 'https://worker.test';
const at = (iso: string) => Date.parse(iso);
const minute = (hhmm: string) => at(`2026-11-20T${hhmm}:00+09:00`);

afterEach(() => vi.restoreAllMocks());

function entry(n: number, hhmm: string, sender: string, body: string, overrides: Partial<HistoryEntry> = {}): HistoryEntry {
  return {
    key: `export:${String(n).padStart(24, '0')}`,
    minute: minute(hhmm),
    sender,
    from_me: false,
    kind: 'message',
    body,
    ...overrides,
  };
}

function candidate(id: number, sentAt: number, sender: string, body: string, overrides: Partial<Candidate> = {}): Candidate {
  return { id, sender, body, from_me: 0, sent_at: sentAt, claimed_key: null, ...overrides };
}

describe('matching', () => {
  it('compares bodies the way notifications differ from histories', () => {
    expect(sameBody('こんにちは', ' こんにちは ')).toBe(true);
    expect(sameBody('[スタンプ]', 'スタンプを送信しました')).toBe(true);
    expect(sameBody('[写真]', 'スタンプを送信しました')).toBe(false);
    const long = 'あ'.repeat(30) + 'い'.repeat(30);
    expect(sameBody(long, 'あ'.repeat(30) + '…')).toBe(true);
    expect(sameBody('はい', 'はいはい')).toBe(false); // too short to call a prefix the same message
  });

  it('matches what notifications caught and slots the rest in order', () => {
    const plan = planHistory(
      [
        entry(1, '10:15', '田中', 'こんにちは'),
        entry(2, '10:15', '自分', '元気？', { from_me: true }),
        entry(3, '10:16', '田中', '[スタンプ]'),
      ],
      [
        candidate(10, minute('10:15') + 20_000, '田中', 'こんにちは'),
        candidate(11, minute('10:16') + 5_000, '田中', '田中がスタンプを送信しました'),
      ]
    );
    expect(plan.matched).toBe(2);
    expect(plan.updates.map((u) => [u.id, u.key, u.body])).toEqual([
      [10, entry(1, '10:15', '', '').key, 'こんにちは'],
      [11, entry(3, '10:16', '', '').key, '田中がスタンプを送信しました'],
    ]);
    // The own message goes right after the 10:15:20 message it follows, inside 10:15.
    expect(plan.inserts).toEqual([
      expect.objectContaining({ sender: '自分', from_me: 1, sent_at: minute('10:15') + 20_001 }),
    ]);
  });

  it('keeps two identical messages in the same minute apart, and finds them again by key', () => {
    const entries = [entry(1, '10:15', '田中', 'OK'), entry(2, '10:15', '田中', 'OK')];
    const first = planHistory(entries, [candidate(10, minute('10:15') + 1_000, '田中', 'OK')]);
    expect(first.matched).toBe(1);
    expect(first.inserts).toHaveLength(1);

    const again = planHistory(entries, [
      candidate(10, minute('10:15') + 1_000, '田中', 'OK', { claimed_key: entries[0].key }),
      candidate(20, minute('10:15') + 1_001, '田中', 'OK', { claimed_key: entries[1].key }),
    ]);
    expect(again).toEqual({ updates: [], inserts: [], matched: 2 });
  });

  it('replaces a cut-off notification text with the full one', () => {
    const full = 'a'.repeat(1500);
    const plan = planHistory([entry(1, '10:15', '田中', full)], [candidate(10, minute('10:15'), '田中', full.slice(0, 1024))]);
    expect(plan.updates[0].body).toBe(full);
  });
});

async function device(): Promise<string> {
  const { code } = await createPairingCode(env);
  const response = await SELF.fetch(`${BASE}/api/pair`, { method: 'POST', body: JSON.stringify({ code, device_name: 'Pixel' }) });
  return ((await response.json()) as { token: string }).token;
}

const post = (token: string, path: string, body: unknown) =>
  SELF.fetch(`${BASE}${path}`, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, body: JSON.stringify(body) });

function history(entries: HistoryEntry[], overrides: Record<string, unknown> = {}) {
  return {
    import_id: 'import-0001',
    source: 'export',
    chat: '田中',
    chat_id: 'c123',
    is_group: false,
    covered_until: at('2026-11-21T08:00:00+09:00'),
    entries,
    ...overrides,
  };
}

describe('POST /api/history', () => {
  it('merges an exported history with captured notifications into one conversation', async () => {
    const token = await device();
    const notified = await post(token, '/api/messages', {
      messages: [
        {
          dedup_key: 'line:9000000000000001',
          chat: '田中',
          chat_id: 'c123',
          sender: '田中',
          body: 'こんにちは',
          is_group: false,
          sent_at: minute('10:15') + 20_000,
        },
        {
          dedup_key: 'line:9000000000000002',
          chat: '田中',
          chat_id: 'c123',
          sender: '自分',
          body: '通知から返信',
          is_group: false,
          sent_at: minute('10:17') + 3_000,
          from_me: true,
        },
      ],
    });
    expect(notified.status).toBe(200);

    const entries = [
      entry(1, '10:15', '田中', 'こんにちは'),
      entry(2, '10:15', '自分', '元気？', { from_me: true }),
      entry(3, '10:16', '田中', '元気だよ\n二行目'),
      entry(4, '10:17', '自分', '通知から返信', { from_me: true }),
      entry(5, '10:18', '', '田中がアルバムを作成しました。', { kind: 'system' }),
    ];
    const first = await post(token, '/api/history', history(entries.slice(0, 3)));
    expect(first.status).toBe(200);
    expect(await first.json()).toMatchObject({ received: 3, matched: 1, inserted: 2 });
    const second = await post(token, '/api/history', history(entries.slice(3)));
    expect(await second.json()).toMatchObject({ received: 2, matched: 1, inserted: 1 });

    // The same history sent again changes nothing.
    const again = await post(token, '/api/history', history(entries, { import_id: 'import-0002' }));
    expect(await again.json()).toMatchObject({ received: 5, matched: 5, inserted: 0 });

    const mcp = await accessToken();
    const conversation = await callTool(mcp, 'get_conversation', { chat: 'c123' });
    expect(conversation.data.messages.map((m: { body: string; from_me: boolean }) => [m.from_me, m.body])).toEqual([
      [false, 'こんにちは'],
      [true, '元気？'],
      [false, '元気だよ\n二行目'],
      [true, '通知から返信'],
      [false, '田中がアルバムを作成しました。'],
    ]);
    expect(conversation.data.messages[1]).toMatchObject({ sent_at: '2026-11-20 10:15', time_precision: 'minute' });
    expect(conversation.data.messages[0].time_precision).toBeUndefined();
    expect(conversation.data.messages[4].system).toBe(true);
    expect(conversation.data.coverage.complete_for_returned_range).toBe(true);
    expect(conversation.data.coverage.imported_histories[0]).toEqual({
      from: '2026-11-20 10:15',
      until: '2026-11-21 08:00',
      source: 'export',
    });

    // A stretch outside the import is reported as incomplete.
    await post(token, '/api/messages', {
      messages: [
        { dedup_key: 'line:9000000000000003', chat: '田中', chat_id: 'c123', sender: '田中', body: '後日', sent_at: at('2026-11-25T12:00:00+09:00') },
      ],
    });
    const later = await callTool(mcp, 'get_conversation', { chat: '田中', since: '2026-11-25T00:00:00+09:00' });
    expect(later.data.count).toBe(1);
    expect(later.data.coverage.complete_for_returned_range).toBe(false);
    expect(later.data.coverage.note).toContain('トーク履歴を送信');

    const recent = await callTool(mcp, 'list_recent_messages', { chat: 'c123', limit: 3 });
    expect(recent.data.messages.map((m: { from_me: boolean }) => m.from_me)).toEqual([true, false, false]);
  });

  it('refuses malformed histories and drops excluded chats', async () => {
    const token = await device();
    expect((await post(token, '/api/history', history([entry(1, '10:15', '田中', 'x')], { source: 'pc' }))).status).toBe(400);
    expect((await post(token, '/api/history', history([{ ...entry(1, '10:15', '田中', 'x'), minute: minute('10:15') + 1 }]))).status).toBe(400);
    expect((await post(token, '/api/history', history([{ ...entry(1, '10:15', '田中', 'x'), key: 'screen:000000000000000000000001' }]))).status).toBe(400);
    expect((await post('bogus', '/api/history', history([]))).status).toBe(401);

    await SELF.fetch(`${BASE}/api/exclusions`, {
      method: 'PUT',
      headers: { Authorization: `Bearer ${token}` },
      body: JSON.stringify({ entries: [{ chat: '田中', chat_id: 'c123' }] }),
    });
    const excluded = await post(token, '/api/history', history([entry(1, '10:15', '田中', 'x')]));
    expect(await excluded.json()).toMatchObject({ excluded: true, inserted: 0 });
    const { n } = (await env.DB.prepare('SELECT COUNT(*) AS n FROM messages').first<{ n: number }>())!;
    expect(n).toBe(0);
  });

  it('keeps keys only for matched messages, and forgets them with the message', async () => {
    const token = await device();
    await post(token, '/api/messages', {
      messages: [{ dedup_key: 'line:9000000000000001', chat: '田中', chat_id: 'c123', sender: '田中', body: 'x', sent_at: minute('10:15') }],
    });
    await post(token, '/api/history', history([entry(1, '10:15', '田中', 'x'), entry(2, '10:16', '田中', 'y')]));
    const keys = async () => (await env.DB.prepare('SELECT COUNT(*) AS n FROM history_keys').first<{ n: number }>())!.n;
    expect(await keys()).toBe(1); // the new message is found by its dedup_key instead
    const mcp = await accessToken();
    expect((await callTool(mcp, 'delete_messages', { chat: '田中', confirm: true })).data.deleted).toBe(2);
    expect(await keys()).toBe(0);
  });

  it('stops for the day when the history budget is used up, and counts what it wrote', async () => {
    const token = await device();
    const day = new Date().toISOString().slice(0, 10);
    const used = async () => (await env.DB.prepare('SELECT rows FROM write_budget WHERE day = ?').bind(day).first<{ rows: number }>())?.rows;

    // The first slice of the day always goes through.
    const first = await post(token, '/api/history', history([entry(1, '10:15', '田中', 'a'), entry(2, '10:16', '田中', 'b')]));
    expect(await first.json()).toMatchObject({ inserted: 2 });
    expect(await used()).toBe(2 * 5 + 5);

    await env.DB.prepare('UPDATE write_budget SET rows = 49999 WHERE day = ?').bind(day).run();
    const refused = await post(token, '/api/history', history([entry(3, '10:17', '田中', 'c')]));
    expect(refused.status).toBe(429);
    const retryAfter = Number(refused.headers.get('Retry-After'));
    expect(retryAfter).toBeGreaterThan(300);
    expect(retryAfter).toBeLessThanOrEqual(24 * 3600 + 300);
    expect(await refused.json()).toMatchObject({ error: 'daily_budget' });
    const { n } = (await env.DB.prepare('SELECT COUNT(*) AS n FROM messages').first<{ n: number }>())!;
    expect(n).toBe(2);

    // Notifications are not held back by it.
    const notified = await post(token, '/api/messages', {
      messages: [{ dedup_key: 'line:9000000000000009', chat: '田中', chat_id: 'c123', sender: '田中', body: 'z', sent_at: minute('10:20') }],
    });
    expect(notified.status).toBe(200);
  });
});

describe('screen imports', () => {
  const screen = (n: number, hhmm: string, sender: string, body: string, fromMe = false): HistoryEntry =>
    entry(n, hhmm, sender, body, { key: `screen:${String(n).padStart(24, '0')}`, from_me: fromMe });
  const imports = async () => (await env.DB.prepare('SELECT COUNT(*) AS n FROM imports').first<{ n: number }>())!.n;
  const day = new Date().toISOString().slice(0, 10);
  const used = async () =>
    (await env.DB.prepare('SELECT rows FROM write_budget WHERE day = ?').bind(day).first<{ rows: number }>())?.rows ?? 0;

  it('records only the stretch the phone vouches for, and writes nothing for rows it already has', async () => {
    const token = await device();
    await post(token, '/api/messages', {
      messages: [{ dedup_key: 'line:9000000000000001', chat: '田中', chat_id: 'c123', sender: '田中', body: 'こんにちは', sent_at: minute('10:15') + 20_000 }],
    });
    const batch = {
      import_id: 'screen-0001',
      source: 'screen',
      chat: '田中',
      chat_id: 'c123',
      is_group: false,
      covered_from: minute('10:16'),
      covered_until: minute('10:17'),
      entries: [screen(1, '10:15', '田中', 'こんにちは'), screen(2, '10:16', '自分', '元気？', true), screen(3, '10:17', '田中', 'うん')],
    };
    const first = await post(token, '/api/history', batch);
    expect(await first.json()).toMatchObject({ matched: 1, inserted: 2 });
    const row = await env.DB.prepare('SELECT first_at, covered_until FROM imports WHERE id = ?').bind('screen-0001').first();
    expect(row).toEqual({ first_at: minute('10:16'), covered_until: minute('10:17') });

    const before = await used();
    const again = await post(token, '/api/history', { ...batch, covered_from: null, covered_until: null });
    expect(await again.json()).toMatchObject({ matched: 3, inserted: 0 });
    expect(await used()).toBe(before);
  });

  it('keeps a group read off the screen out of the covered stretches', async () => {
    const token = await device();
    const response = await post(token, '/api/history', {
      import_id: 'screen-0002',
      source: 'screen',
      chat: '同期会',
      chat_id: null,
      is_group: true,
      entries: [screen(4, '10:15', '自分', '行きます', true)],
    });
    expect(await response.json()).toMatchObject({ inserted: 1 });
    expect(await imports()).toBe(0);
    expect(await used()).toBe(5 + 5 - 2);
  });

  it('joins stretches that touch', () => {
    const c = (first_at: number, covered_until: number) => ({ source: 'screen', first_at, covered_until });
    expect(isCovered([c(10, 20), c(20, 30)], 12, 28)).toBe(true);
    expect(isCovered([c(20, 30), c(10, 19)], 12, 28)).toBe(false);
    expect(isCovered([c(10, 40), c(15, 20)], 12, 38)).toBe(true);
    expect(isCovered([c(10, 20)], 5, 15)).toBe(false);
  });
});
