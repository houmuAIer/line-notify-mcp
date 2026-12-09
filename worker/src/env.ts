import type { OAuthHelpers } from '@cloudflare/workers-oauth-provider';

export interface Env {
  DB: D1Database;
  OAUTH_KV: KVNamespace;
  MEDIA: R2Bucket;
  OAUTH_PROVIDER: OAuthHelpers;
  /** Numeric GitHub user ID of the only account allowed to sign in. */
  ALLOWED_GITHUB_USER_ID: string;
  /** IANA time zone used when showing timestamps, e.g. "Asia/Tokyo". */
  TIMEZONE?: string;
  /** Rows a day that history imports may write (default 50,000 of D1's free 100,000). */
  HISTORY_DAILY_ROWS?: string;
  GITHUB_CLIENT_ID?: string;
  GITHUB_CLIENT_SECRET?: string;
}

/** What completeAuthorization() stores and the MCP handler receives in ctx.props. */
export interface AuthProps {
  githubUserId: string;
  githubLogin: string;
}
