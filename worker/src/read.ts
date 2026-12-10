import type { Env } from './env';
import { handleMcp } from './mcp';

/**
 * GET /mcp/read/<tool>?args=<JSON> runs one read-only MCP tool and returns its result as JSON.
 *
 * For clients that may only send GET requests (Meta Muse's background sessions refuse
 * POST). It goes through the same MCP server in read-only mode, so only tools annotated
 * readOnlyHint: true can run here, whatever the client is allowed on /mcp.
 */
export async function handleRead(request: Request, env: Env): Promise<Response> {
  if (request.method !== 'GET') {
    return Response.json({ error: 'Use GET' }, { status: 405, headers: { Allow: 'GET' } });
  }
  const url = new URL(request.url);
  const tool = url.pathname.slice('/mcp/read/'.length);
  if (!/^[a-z_]+$/.test(tool)) return Response.json({ error: 'Unknown tool' }, { status: 404 });

  let args: unknown = {};
  const raw = url.searchParams.get('args');
  if (raw !== null) {
    try {
      args = JSON.parse(raw);
    } catch {
      return Response.json({ error: 'args must be a JSON object' }, { status: 400 });
    }
  }
  if (typeof args !== 'object' || args === null || Array.isArray(args)) {
    return Response.json({ error: 'args must be a JSON object' }, { status: 400 });
  }

  const call = new Request(`${url.origin}/mcp`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream' },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: tool, arguments: args } }),
  });
  const response = await handleMcp(call, env, { readOnly: true });
  const body = (await response.json()) as {
    result?: { content?: unknown; isError?: boolean };
    error?: { message?: string };
  };
  if (body.error) return Response.json({ error: body.error.message ?? 'Tool call failed' }, { status: 404 });
  const result = body.result ?? {};
  return Response.json({ content: result.content ?? [], isError: result.isError === true }, {
    status: result.isError ? 400 : 200,
  });
}
