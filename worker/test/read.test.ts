import { env, SELF } from 'cloudflare:test';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createPairingCode, pairDevice, storeMessages } from '../src/db';
import { accessToken, callTool, mockGithub } from './helpers';

const BASE = 'https://worker.test';

afterEach(() => vi.restoreAllMocks());

async function seed() {
  const { code } = await createPairingCode(env);
  const device = (await pairDevice(env, code, 'Pixel'))!;
  await storeMessages(env, device.deviceId, [
    { dedup_key: 'read-key-000000001', chat: '家族', chat_id: null, line_message_id: null, sticker_id: null, sender: '母', body: '日曜の夕飯どうする？', is_group: true, from_me: false, sent_at: Date.parse('2026-11-10T09:00:00+09:00') },
  ]);
}

async function token() {
  mockGithub({ id: 4242, login: 'owner' });
  return accessToken();
}

const read = (path: string, init: RequestInit & { token?: string } = {}) =>
  SELF.fetch(`${BASE}/mcp/read/${path}`, {
    ...init,
    headers: init.token ? { Authorization: `Bearer ${init.token}` } : {},
  });

describe('GET /mcp/read/<tool>', () => {
  it('needs a token', async () => {
    const response = await read('list_chats');
    expect(response.status).toBe(401);
  });

  it('runs a read-only tool and returns the same result as MCP', async () => {
    await seed();
    const access = await token();
    const response = await read(`search_messages?args=${encodeURIComponent(JSON.stringify({ query: '夕飯' }))}`, { token: access });
    expect(response.status).toBe(200);
    const body = (await response.json()) as { content: { type: string; text: string }[]; isError: boolean };
    expect(body.isError).toBe(false);
    const viaMcp = await callTool(access, 'search_messages', { query: '夕飯' });
    expect(JSON.parse(body.content[0].text)).toEqual(viaMcp.data);
  });

  it('works without args', async () => {
    await seed();
    const response = await read('list_chats', { token: await token() });
    expect(response.status).toBe(200);
  });

  it('never runs a tool that changes anything, even for a full-access client', async () => {
    await seed();
    const access = await token();
    for (const tool of ['delete_messages', 'delete_media', 'create_pairing_code', 'revoke_device']) {
      const args = encodeURIComponent(JSON.stringify({ chat: '家族', confirm: true, device_id: 'x' }));
      const response = await read(`${tool}?args=${args}`, { token: access });
      expect(response.status, tool).toBeGreaterThanOrEqual(400);
    }
    const left = await callTool(access, 'search_messages', { query: '夕飯' });
    expect(JSON.stringify(left.data)).toContain('夕飯');
  });

  it('accepts only GET and a JSON object for args', async () => {
    const access = await token();
    expect((await read('list_chats', { method: 'POST', token: access })).status).toBe(405);
    expect((await read('list_chats?args=not-json', { token: access })).status).toBe(400);
    expect((await read('list_chats?args=%5B1%5D', { token: access })).status).toBe(400);
    expect((await read('NoSuch-Tool', { token: access })).status).toBe(404);
  });
});
