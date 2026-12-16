// Omni AI Chat Proxy — Cloudflare Worker
// Deploy: Cloudflare Dashboard → Workers & Pages → Create → paste → Deploy
// No install. No build. No dependencies.

const PROVIDER_URLS = {
  openai: 'https://api.openai.com/v1/chat/completions',
  deepinfra: 'https://api.deepinfra.com/v1/openai/chat/completions',
  nvidia: 'https://integrate.api.nvidia.com/v1/chat/completions',
  moonshot: 'https://api.moonshot.ai/v1/chat/completions',
  gmicloud: 'https://api.gmi-serving.com/v1/chat/completions',
  together: 'https://api.together.xyz/v1/chat/completions',
  deepseek: 'https://api.deepseek.com/chat/completions',
  xai: 'https://api.x.ai/v1/chat/completions',
  openrouter: 'https://openrouter.ai/api/v1/chat/completions',
  anthropic: 'https://api.anthropic.com/v1/messages',
};

// Tavily search cache. The Worker is stateless across restarts, so this is a
// best-effort in-memory cache: repeated queries in the same isolate reuse the
// results instead of charging the same Tavily account again. No KV, no disk.
// Each entry is scoped to a hash of that caller's Tavily key, and the key
// includes the query text, so two prompts cannot collide and one account
// cannot read another's results. The raw key is never stored. The map is
// capped and evicted least-recently-used.
const SEARCH_CACHE_TTL_MS = 15 * 60 * 1000;
const SEARCH_CACHE_MAX = 50;
const searchCache = new Map();

async function hashSearchScope(apiKey) {
  try {
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(String(apiKey || '')));
    let hex = '';
    const bytes = new Uint8Array(digest);
    for (let i = 0; i < bytes.length; i++) hex += bytes[i].toString(16).padStart(2, '0');
    return hex;
  } catch (_) {
    return '';
  }
}

async function searchCacheKey(apiKey, depth, topic, timeRange, query) {
  const scope = await hashSearchScope(apiKey);
  if (!scope) return '';
  return scope + '\n' + depth + '\n' + topic + '\n' + (timeRange || '') + '\n' + query;
}

function searchCacheGet(key) {
  if (!key) return null;
  const hit = searchCache.get(key);
  if (!hit) return null;
  if (Date.now() - hit.at > SEARCH_CACHE_TTL_MS) {
    searchCache.delete(key);
    return null;
  }
  // Refresh recency so a hot query is not the first one evicted.
  searchCache.delete(key);
  searchCache.set(key, hit);
  return hit.value;
}

function searchCacheSet(key, value) {
  if (!key) return;
  if (searchCache.has(key)) searchCache.delete(key);
  const now = Date.now();
  if (searchCache.size >= SEARCH_CACHE_MAX) {
    for (const [k, hit] of searchCache) {
      if (now - hit.at > SEARCH_CACHE_TTL_MS) searchCache.delete(k);
    }
  }
  while (searchCache.size >= SEARCH_CACHE_MAX) {
    const oldest = searchCache.keys().next().value;
    if (oldest === undefined) break;
    searchCache.delete(oldest);
  }
  searchCache.set(key, { at: now, value });
}

// Never '*'. Echo one concrete origin, or omit the header.
// The API responses are JSON, not a document. A locked-down policy here does
// not apply to the static app, which loads its own scripts.
function securityHeaders() {
  return {
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
    'X-Frame-Options': 'DENY',
    'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'; base-uri 'none'",
    'Permissions-Policy': 'camera=(), microphone=(), geolocation=()',
  };
}

function corsHeaders(corsOrigin) {
  const headers = {
    'Access-Control-Allow-Methods': 'POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, Accept, X-Omni-Proxy-Key',
    'Access-Control-Max-Age': '86400',
    Vary: 'Origin',
    ...securityHeaders(),
  };
  if (corsOrigin) headers['Access-Control-Allow-Origin'] = corsOrigin;
  return headers;
}

// Matches the settings sliders. Anything outside this is a bad client, not a
// request a provider should see.
const TEMP_MIN = 0;
const TEMP_MAX = 2;
const MAX_TOKENS_MIN = 1;
const MAX_TOKENS_MAX = 32768;

function clampTemperature(value) {
  const n = typeof value === 'number' && Number.isFinite(value) ? value : 0.7;
  if (n < TEMP_MIN) return TEMP_MIN;
  if (n > TEMP_MAX) return TEMP_MAX;
  return n;
}

function clampMaxTokens(value) {
  const n = typeof value === 'number' && Number.isFinite(value) ? Math.round(value) : 2048;
  if (n < MAX_TOKENS_MIN) return MAX_TOKENS_MIN;
  if (n > MAX_TOKENS_MAX) return MAX_TOKENS_MAX;
  return n;
}

function decodeChunks(chunks) {
  let total = 0;
  for (const c of chunks) total += c.byteLength || c.length;
  const out = new Uint8Array(total);
  let at = 0;
  for (const c of chunks) {
    const bytes = c instanceof Uint8Array ? c : new Uint8Array(c);
    out.set(bytes, at);
    at += bytes.length;
  }
  return new TextDecoder().decode(out);
}

// One JSON object for a caller that asked not to stream. The live path still
// speaks NDJSON; this is the same events folded together.
function collapseNdjson(chunks) {
  const out = { content: '' };
  const tools = {};
  let sawError = null;
  for (const line of decodeChunks(chunks).split('\n')) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    let event;
    try { event = JSON.parse(trimmed); } catch (_) { continue; }
    if (event.error) sawError = event.error;
    if (typeof event.delta === 'string') out.content += event.delta;
    if (typeof event.thinking_delta === 'string') out.thinking = (out.thinking || '') + event.thinking_delta;
    if (event.usage) out.usage = Object.assign(out.usage || {}, event.usage);
    if (event.stop_reason) out.stop_reason = event.stop_reason;
    if (event.stop) out.stop = event.stop;
    if (event.search) out.search = event.search;
    if (event.server_timing) out.server_timing = event.server_timing;
    if (event.tool_start) {
      const i = event.tool_start.i;
      if (!tools[i]) tools[i] = { id: '', name: '', arguments: '' };
      if (event.tool_start.id) tools[i].id = event.tool_start.id;
      if (event.tool_start.name) tools[i].name = event.tool_start.name;
    }
    if (event.tool_args && tools[event.tool_args.i]) {
      tools[event.tool_args.i].arguments += event.tool_args.d || '';
    }
  }
  const calls = Object.keys(tools).map((k) => tools[k]).filter((t) => t.name);
  if (calls.length) out.tool_calls = calls;
  if (!out.thinking) delete out.thinking;
  if (sawError) out.error = sawError;
  return out;
}

function jsonResponse(data, status, corsOrigin) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json', ...corsHeaders(corsOrigin) },
  });
}

function streamToNDJSON(readable, corsOrigin) {
  return new Response(readable, {
    headers: { 'Content-Type': 'application/x-ndjson', ...corsHeaders(corsOrigin) },
  });
}

function normalizeOrigin(value) {
  if (!value || value === 'null') return '';
  let u;
  try { u = new URL(value); } catch (_) { return ''; }
  if (u.protocol !== 'https:' && u.protocol !== 'http:') return '';
  return u.origin;
}

function allowedOrigins(env) {
  const raw = env && env.ALLOWED_ORIGINS;
  if (typeof raw !== 'string' || !raw.trim()) return [];
  const out = [];
  for (const part of raw.split(/[\s,]+/)) {
    const origin = normalizeOrigin(part);
    if (origin && out.indexOf(origin) === -1) out.push(origin);
  }
  return out;
}

function configuredProxyKey(env) {
  const raw = env && env.OMNI_PROXY_KEY;
  return typeof raw === 'string' ? raw.trim() : '';
}

function presentedProxyKey(request, body) {
  const header = request.headers.get('X-Omni-Proxy-Key');
  if (typeof header === 'string' && header) return header;
  if (body && typeof body.proxyKey === 'string') return body.proxyKey;
  return '';
}

// Length-sensitive compare without an early return on the first mismatch.
function timingSafeEqual(a, b) {
  const left = String(a);
  const right = String(b);
  let diff = left.length ^ right.length;
  const n = Math.max(left.length, right.length);
  for (let i = 0; i < n; i++) {
    const ac = i < left.length ? left.charCodeAt(i) : 0;
    const bc = i < right.length ? right.charCodeAt(i) : 0;
    diff |= ac ^ bc;
  }
  return diff === 0;
}

// The Worker is a public URL that fetches other hosts. Without an origin
// allowlist or a proxy key, anyone on the internet can use that fetch.
// Either lock is enough. Built-in providers, sandbox routes, and safe custom
// HTTPS endpoints all keep working for a caller that passes the lock.
function authorize(request, env, body) {
  const origin = normalizeOrigin(request.headers.get('Origin'));
  const allowed = allowedOrigins(env);
  const expected = configuredProxyKey(env);
  const presented = presentedProxyKey(request, body);

  if (allowed.length && allowed.indexOf(origin) === -1) {
    return { ok: false, status: 403, corsOrigin: '', message: 'Origin is not allowed' };
  }
  if (!expected && !allowed.length) {
    return {
      ok: false,
      status: 403,
      corsOrigin: origin,
      message: 'This proxy is locked. Set ALLOWED_ORIGINS to your site origin (for example https://chat.example), or set OMNI_PROXY_KEY and send it as the X-Omni-Proxy-Key header.',
    };
  }
  if (expected && !timingSafeEqual(presented, expected)) {
    return { ok: false, status: 401, corsOrigin: origin, message: 'Missing or invalid proxy key' };
  }
  return { ok: true, status: 200, corsOrigin: origin, message: '' };
}

function ipv4ToInt(a, b, c, d) {
  return ((a << 24) | (b << 16) | (c << 8) | d) >>> 0;
}

function inCidr(ip, base, bits) {
  const mask = bits === 0 ? 0 : ((0xffffffff << (32 - bits)) >>> 0);
  return (ip & mask) === (base & mask);
}

// Private, loopback, link-local, CGNAT, documentation, benchmarking, and the
// multicast/reserved block. Checked against the address the URL parser
// canonicalized, so decimal, hex, and octal spellings of the same host match.
function isBlockedIPv4(a, b, c, d) {
  if (a > 255 || b > 255 || c > 255 || d > 255) return true;
  if (a >= 224) return true;
  const ip = ipv4ToInt(a, b, c, d);
  const cidrs = [
    [0, 0, 0, 0, 8],
    [10, 0, 0, 0, 8],
    [100, 64, 0, 0, 10],
    [127, 0, 0, 0, 8],
    [169, 254, 0, 0, 16],
    [172, 16, 0, 0, 12],
    [192, 0, 0, 0, 24],
    [192, 0, 2, 0, 24],
    [192, 88, 99, 0, 24],
    [192, 168, 0, 0, 16],
    [198, 18, 0, 0, 15],
    [198, 51, 100, 0, 24],
    [203, 0, 113, 0, 24],
  ];
  for (const cdir of cidrs) {
    if (inCidr(ip, ipv4ToInt(cdir[0], cdir[1], cdir[2], cdir[3]), cdir[4])) return true;
  }
  return false;
}

function parseIPv4(host) {
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
  if (!m) return null;
  const parts = [+m[1], +m[2], +m[3], +m[4]];
  if (parts.some((n) => n > 255)) return null;
  return parts;
}

function expandIPv6(input) {
  let h = String(input || '').toLowerCase();
  const zone = h.indexOf('%');
  if (zone !== -1) h = h.slice(0, zone);
  const v4 = h.match(/^(.*:)(\d{1,3}(?:\.\d{1,3}){3})$/);
  if (v4) {
    const parts = parseIPv4(v4[2]);
    if (!parts) return null;
    const hi = ((parts[0] << 8) | parts[1]).toString(16);
    const lo = ((parts[2] << 8) | parts[3]).toString(16);
    h = v4[1] + hi + ':' + lo;
  }
  if (h.indexOf(':::') !== -1) return null;
  const halves = h.split('::');
  if (halves.length > 2) return null;
  const left = halves[0] ? halves[0].split(':') : [];
  const right = halves.length === 2 && halves[1] ? halves[1].split(':') : [];
  if (halves.length === 1) {
    if (left.length !== 8) return null;
  } else if (8 - (left.length + right.length) < 1) {
    return null;
  }
  const missing = 8 - (left.length + right.length);
  const all = left.concat(Array(Math.max(missing, 0)).fill('0')).concat(right);
  if (all.length !== 8) return null;
  const nums = [];
  for (const g of all) {
    if (!/^[0-9a-f]{1,4}$/.test(g)) return null;
    nums.push(parseInt(g, 16));
  }
  return nums;
}

function isBlockedIPv6(input) {
  const groups = expandIPv6(input);
  if (!groups) return true;
  if (groups.every((g) => g === 0)) return true;
  if (groups[7] === 1 && groups.slice(0, 7).every((g) => g === 0)) return true;
  // IPv4-compatible (::/96), IPv4-mapped (::ffff:0:0/96) and IPv4-translated
  // (::ffff:0:0:0/96). The whole prefix is an alias for an IPv4 address, so
  // a private, link-local, or CGNAT target can be written here without a
  // dotted quad. Block the prefix, not only the embedded private ranges.
  if (groups[0] === 0 && groups[1] === 0 && groups[2] === 0 && groups[3] === 0 &&
      (groups[4] === 0 || groups[4] === 0xffff) &&
      (groups[5] === 0 || groups[5] === 0xffff)) {
    return true;
  }
  // Well-known NAT64 (64:ff9b::/96) and the local-use prefix (64:ff9b:1::/48).
  if (groups[0] === 0x64 && groups[1] === 0xff9b && groups[2] === 0 && groups[3] === 0 && groups[4] === 0 && groups[5] === 0) return true;
  if (groups[0] === 0x64 && groups[1] === 0xff9b && groups[2] === 1) return true;
  // 6to4 (2002::/16) embeds an IPv4 address in the next 32 bits.
  if (groups[0] === 0x2002) return true;
  // Discard (100::/64), benchmarking (2001:2::/48), documentation (2001:db8::/32).
  if (groups[0] === 0x100 && groups[1] === 0 && groups[2] === 0 && groups[3] === 0) return true;
  if (groups[0] === 0x2001 && groups[1] === 0x0002 && groups[2] === 0) return true;
  if (groups[0] === 0x2001 && groups[1] === 0xdb8) return true;
  // ORCHIDv1 (2001:10::/28) and ORCHIDv2 (2001:20::/28).
  if (groups[0] === 0x2001 && groups[1] >= 0x0010 && groups[1] <= 0x001f) return true;
  if (groups[0] === 0x2001 && groups[1] >= 0x0020 && groups[1] <= 0x002f) return true;
  // Teredo (2001::/32).
  if (groups[0] === 0x2001 && groups[1] === 0) return true;
  if (groups[0] >= 0xfc00 && groups[0] <= 0xfdff) return true;
  if (groups[0] >= 0xfe80 && groups[0] <= 0xfebf) return true;
  if (groups[0] >= 0xfec0 && groups[0] <= 0xfeff) return true;
  if ((groups[0] & 0xff00) === 0xff00) return true;
  return false;
}

// Wildcard DNS that answers with whatever address the name encodes.
const REBIND_SUFFIXES = ['.nip.io', '.sslip.io', '.xip.io', '.localtest.me', '.lvh.me', '.vcap.me', '.traefik.me'];

function ipv4PartsBlocked(parts) {
  if (!parts || parts.some((n) => n > 255)) return false;
  return isBlockedIPv4(parts[0], parts[1], parts[2], parts[3]);
}

function isRebindHost(host) {
  for (let i = 0; i < REBIND_SUFFIXES.length; i++) {
    const suffix = REBIND_SUFFIXES[i];
    if (host === suffix.slice(1) || host.endsWith(suffix)) return true;
  }
  const dotted = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\./.exec(host);
  if (dotted && ipv4PartsBlocked([+dotted[1], +dotted[2], +dotted[3], +dotted[4]])) return true;
  const dashed = /^(\d{1,3})-(\d{1,3})-(\d{1,3})-(\d{1,3})\./.exec(host);
  if (dashed && ipv4PartsBlocked([+dashed[1], +dashed[2], +dashed[3], +dashed[4]])) return true;
  return false;
}

// Hex, octal, or short IPv4 the URL parser left as a hostname. A canonical
// dotted quad never reaches this; parseIPv4 already handled it.
function isAlternateIPv4(host) {
  const parts = host.split('.');
  if (parts.length < 1 || parts.length > 4) return false;
  if (!parts.every((p) => /^(0x[0-9a-f]+|\d+)$/i.test(p))) return false;
  if (parts.length === 4 && parts.every((p) => /^\d{1,3}$/.test(p) && String(+p) === p && +p <= 255)) return false;
  return true;
}

function isBlockedHost(hostname) {
  let host = String(hostname || '').toLowerCase();
  if (host.startsWith('[') && host.endsWith(']')) return isBlockedIPv6(host.slice(1, -1));
  while (host.endsWith('.')) host = host.slice(0, -1);
  if (!host) return true;
  if (host === 'localhost' || host.endsWith('.localhost')) return true;
  if (host.endsWith('.local') || host.endsWith('.internal') || host.endsWith('.localdomain') || host.endsWith('.home.arpa')) return true;
  if (host === 'metadata.goog') return true;
  const v4 = parseIPv4(host);
  if (v4) return isBlockedIPv4(v4[0], v4[1], v4[2], v4[3]);
  if (host.indexOf(':') !== -1) return isBlockedIPv6(host);
  // A single label is a local search name (localhost already covered, plus
  // "metadata", "router", and similar), not a public API host.
  if (host.indexOf('.') === -1) return true;
  if (isAlternateIPv4(host) || isRebindHost(host)) return true;
  return false;
}

// The custom-provider base URL is caller-supplied and fetched server-side.
// https only, and the parsed host must not be private, link-local, or reserved.
function isSafeCustomURL(raw) {
  if (typeof raw !== 'string' || !raw || raw.length > 4096) return false;
  if (/[\u0000-\u0020\u007F]/.test(raw)) return false;
  let u;
  try { u = new URL(raw); } catch (_) { return false; }
  if (u.protocol !== 'https:') return false;
  return !isBlockedHost(u.hostname);
}

// Accept either a base URL (https://host/v1) or a full endpoint, then build the
// concrete chat/messages URL for the selected API format.
function resolveCustomChatURL(baseURL, format) {
  let raw = String(baseURL || '').trim().replace(/\/+$/, '');
  if (!raw) return '';
  if (format === 'anthropic') {
    if (/\/messages$/i.test(raw)) return raw;
    if (/\/v1$/i.test(raw)) return raw + '/messages';
    return raw + '/v1/messages';
  }
  if (/\/chat\/completions$/i.test(raw)) return raw;
  return raw + '/chat/completions';
}

function resolveCustomModelsURL(baseURL, format) {
  let raw = String(baseURL || '').trim().replace(/\/+$/, '');
  if (!raw) return '';
  if (format === 'anthropic') {
    if (/\/models$/i.test(raw)) return raw;
    if (/\/messages$/i.test(raw)) raw = raw.replace(/\/messages$/i, '');
    if (/\/v1$/i.test(raw)) return raw + '/models';
    return raw + '/v1/models';
  }
  if (/\/models$/i.test(raw)) return raw;
  if (/\/chat\/completions$/i.test(raw)) raw = raw.replace(/\/chat\/completions$/i, '');
  return raw + '/models';
}

async function handleCustomModels(body, corsOrigin) {
  const reply = (data, status) => jsonResponse(data, status, corsOrigin);
  const baseURL = typeof body.baseURL === 'string' ? body.baseURL.trim() : '';
  const apiKey = typeof body.apiKey === 'string' ? body.apiKey.trim() : '';
  const format = body.format === 'anthropic' ? 'anthropic' : 'openai';
  if (!baseURL) return reply({ error: { message: 'Missing base URL for custom provider' } }, 400);
  const url = resolveCustomModelsURL(baseURL, format);
  if (!isSafeCustomURL(url)) {
    return reply({ error: { message: 'Custom base URL must be https and must not point at a private, link-local, or reserved address' } }, 400);
  }
  if (!apiKey) return reply({ error: { message: 'Missing API key for custom provider' } }, 400);
  const headers = { Accept: 'application/json' };
  if (format === 'anthropic') {
    headers['x-api-key'] = apiKey;
    headers['anthropic-version'] = '2023-06-01';
  } else {
    headers['Authorization'] = 'Bearer ' + apiKey;
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 10000);
  try {
    const res = await fetch(url, { method: 'GET', headers, redirect: 'manual', signal: controller.signal });
    if (res.type === 'opaqueredirect' || (res.status >= 300 && res.status < 400)) {
      return reply({ error: { message: 'Custom base URL must not redirect' } }, 400);
    }
    if (!res.ok) {
      const errText = await res.text().catch(() => res.statusText);
      return reply({ error: { message: publicProviderError(res.status, errText, 'Could not fetch models') } }, 502);
    }
    let data;
    try { data = await res.json(); } catch (_) {
      return reply({ error: { message: 'The provider returned unreadable model list JSON' } }, 502);
    }
    const arr = Array.isArray(data) ? data : (Array.isArray(data.data) ? data.data : (Array.isArray(data.models) ? data.models : []));
    const models = [];
    const seen = new Set();
    for (const item of arr) {
      if (!item) continue;
      let id = '';
      let name = '';
      if (typeof item === 'string') {
        id = item;
      } else if (typeof item === 'object') {
        id = typeof item.id === 'string' ? item.id : (typeof item.name === 'string' ? item.name : '');
        name = typeof item.display_name === 'string' ? item.display_name : (typeof item.name === 'string' ? item.name : '');
      }
      id = id.trim();
      if (!id || seen.has(id)) continue;
      seen.add(id);
      models.push({ id, name: (name || id).trim() });
      if (models.length >= 500) break;
    }
    return reply({ models }, 200);
  } catch (e) {
    if (e && e.name === 'AbortError') return reply({ error: { message: 'Fetching models timed out' } }, 504);
    return reply({ error: { message: 'Could not fetch models: ' + ((e && e.message) || 'network error') } }, 502);
  } finally {
    clearTimeout(timer);
  }
}

// Client tools arrive as JSON Schema function declarations:
//   [{ name, description, parameters }]
// Each provider wants that in a different wrapper. Validation is deliberately
// strict — these names round-trip back to us as tool_call_id references.
function sanitizeTools(tools) {
  if (!Array.isArray(tools)) return null;
  const clean = [];
  for (const t of tools) {
    if (!t || typeof t.name !== 'string') continue;
    if (!/^[a-zA-Z0-9_-]{1,64}$/.test(t.name)) continue;
    clean.push({
      name: t.name,
      description: typeof t.description === 'string' ? t.description.slice(0, 1024) : '',
      parameters: t.parameters && typeof t.parameters === 'object' ? t.parameters : { type: 'object', properties: {} },
    });
    if (clean.length >= 16) break;
  }
  return clean.length ? clean : null;
}

// Gemini accepts only a subset of JSON Schema and returns 400 on unknown keys,
// so strip everything it does not understand rather than passing schemas through.
const GOOGLE_SCHEMA_KEYS = ['type', 'format', 'description', 'nullable', 'enum', 'items', 'properties', 'required'];
function sanitizeSchemaForGoogle(schema) {
  if (!schema || typeof schema !== 'object') return { type: 'object', properties: {} };
  if (Array.isArray(schema)) return schema.map(sanitizeSchemaForGoogle);
  const out = {};
  for (const key of GOOGLE_SCHEMA_KEYS) {
    if (!(key in schema)) continue;
    const val = schema[key];
    if (key === 'properties' && val && typeof val === 'object') {
      out.properties = {};
      for (const p of Object.keys(val)) out.properties[p] = sanitizeSchemaForGoogle(val[p]);
    } else if (key === 'items') {
      out.items = sanitizeSchemaForGoogle(val);
    } else {
      out[key] = val;
    }
  }
  if (!out.type) out.type = 'object';
  return out;
}

function buildOpenAIRequest(model, messages, temperature, maxTokens, effort, tools, stream) {
  const streaming = stream !== false;
  const isOModel = /^o[0-9]/.test(model);
  const body = {
    model,
    messages,
    stream: streaming,
  };
  // Without this a strict OpenAI-compatible endpoint reports no usage at all
  // while streaming, and the client silently falls back to counting
  // characters. Estimated tokens that look like real ones are worse than no
  // number, so ask for the real ones everywhere. The field is rejected when
  // stream is false, so it stays off that path.
  if (streaming) body.stream_options = { include_usage: true };
  if (isOModel) {
    body.max_completion_tokens = maxTokens;
  } else {
    body.max_tokens = maxTokens;
    body.temperature = temperature;
  }
  if (effort) {
    body.reasoning_effort = effort;
  }
  if (tools) {
    body.tools = tools.map((t) => ({
      type: 'function',
      function: { name: t.name, description: t.description, parameters: t.parameters },
    }));
  }
  return body;
}

function translateToAnthropicContent(content) {
  if (typeof content === 'string' || !content) return content;
  if (!Array.isArray(content)) return String(content);
  return content.map((part) => {
    if (part.type === 'image_url' && part.image_url) {
      const url = part.image_url.url || '';
      const base64Match = url.match(/^data:(image\/\w+);base64,(.+)$/);
      if (base64Match) {
        return { type: 'image', source: { type: 'base64', media_type: base64Match[1], data: base64Match[2] } };
      }
      return { type: 'image', source: { type: 'url', url: url } };
    }
    return { type: 'text', text: typeof part.text === 'string' ? part.text : '' };
  });
}

const ANTHROPIC_EFFORT_BUDGET = { standard: 4096, high: 8192, max: 16384 };
const GOOGLE_EFFORT_BUDGET = { standard: 2048, high: 8192, max: 16384 };

function anthropicSearchTool(model) {
  const legacy = model.indexOf('haiku-4-5') !== -1 || model.indexOf('sonnet-4-5') !== -1;
  if (legacy) {
    return { type: 'web_search_20250305', name: 'web_search', max_uses: 5, allowed_callers: ['direct'] };
  }
  // The 20260209+ versions default to being called from inside code
  // execution, which needs the API to provision a sandbox mid-turn and can
  // pause the turn. This proxy streams one response and cannot resume a
  // paused turn, so direct calling is pinned instead.
  return { type: 'web_search_20260318', name: 'web_search', max_uses: 5, allowed_callers: ['direct'] };
}

function safeParseArgs(raw) {
  if (raw && typeof raw === 'object') return raw;
  try {
    const parsed = JSON.parse(raw || '{}');
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch (_) {
    return {};
  }
}

// Anthropic and Google both reject one tool result per turn when the model made
// several calls at once — the results have to be merged into a single turn. Doing
// that grouping once here keeps the run-merging logic out of all three builders.
function groupToolTurns(messages) {
  const turns = [];
  for (let i = 0; i < messages.length; i++) {
    const m = messages[i];
    if (m.role === 'tool') {
      const results = [];
      while (i < messages.length && messages[i].role === 'tool') {
        results.push({
          id: messages[i].tool_call_id || '',
          name: messages[i].name || '',
          content: typeof messages[i].content === 'string' ? messages[i].content : JSON.stringify(messages[i].content || ''),
        });
        i++;
      }
      i--;
      turns.push({ kind: 'tool_results', results });
    } else if (m.role === 'assistant' && Array.isArray(m.tool_calls) && m.tool_calls.length) {
      turns.push({
        kind: 'assistant_tools',
        content: typeof m.content === 'string' ? m.content : '',
        toolCalls: m.tool_calls.map((tc) => ({
          id: tc.id || '',
          name: (tc.function && tc.function.name) || tc.name || '',
          args: safeParseArgs(tc.function && tc.function.arguments),
        })),
      });
    } else {
      turns.push({ kind: 'plain', role: m.role, content: m.content });
    }
  }
  return turns;
}

function buildAnthropicRequest(model, messages, temperature, maxTokens, effortBudget, searchTool, tools, stream) {
  const systemMessages = messages.filter((m) => m.role === 'system').map((m) => m.content);
  const chatMessages = messages.filter((m) => m.role !== 'system');

  const anthropicMessages = groupToolTurns(chatMessages).map((turn) => {
    if (turn.kind === 'assistant_tools') {
      const blocks = [];
      if (turn.content) blocks.push({ type: 'text', text: turn.content });
      for (const tc of turn.toolCalls) {
        blocks.push({ type: 'tool_use', id: tc.id, name: tc.name, input: tc.args });
      }
      return { role: 'assistant', content: blocks };
    }
    if (turn.kind === 'tool_results') {
      return {
        role: 'user',
        content: turn.results.map((r) => ({ type: 'tool_result', tool_use_id: r.id, content: r.content })),
      };
    }
    return { role: turn.role, content: translateToAnthropicContent(turn.content) };
  });

  const body = {
    model,
    messages: anthropicMessages,
    max_tokens: maxTokens,
    temperature,
    stream: stream !== false,
  };
  if (systemMessages.length) {
    body.system = systemMessages.map((s) => ({ type: 'text', text: s }));
    if (body.system.length === 1) body.system = body.system[0].text;
  }
  if (tools) {
    body.tools = tools.map((t) => ({ name: t.name, description: t.description, input_schema: t.parameters }));
  }
  if (searchTool) {
    // Concat, never assign: agent tools are already in body.tools by this point.
    body.tools = (body.tools || []).concat([searchTool]);
    const steer = 'Use the web search tool when the request depends on current, changing, or out-of-training-data information (news, prices, scores, recent events). Answer directly from stable knowledge without searching otherwise. Cite sources in your reply.';
    if (body.system) {
      const existing = Array.isArray(body.system) ? body.system : [{ type: 'text', text: String(body.system) }];
      body.system = existing.concat([{ type: 'text', text: steer }]);
    } else {
      body.system = steer;
    }
  }
  if (effortBudget) {
    const budget = Math.min(Math.max(effortBudget, 1024), Math.max(maxTokens - 1, 1024));
    body.thinking = { type: 'enabled', budget_tokens: budget };
  }
  return body;
}

function translateToGoogleParts(content) {
  if (typeof content === 'string' || !content) return [{ text: content || '' }];
  if (!Array.isArray(content)) return [{ text: String(content) }];
  var parts = [];
  for (const part of content) {
    if (part.type === 'image_url' && part.image_url) {
      const url = part.image_url.url || '';
      const base64Match = url.match(/^data:(image\/\w+);base64,(.+)$/);
      if (base64Match) {
        parts.push({ inline_data: { mime_type: base64Match[1], data: base64Match[2] } });
      } else {
        parts.push({ file_data: { file_uri: url, mime_type: 'image/jpeg' } });
      }
    } else if (part.text) {
      parts.push({ text: part.text });
    }
  }
  return parts.length ? parts : [{ text: '' }];
}

function buildGoogleRequest(model, messages, temperature, maxTokens, effortBudget, tools) {
  const systemMsg = messages.filter((m) => m.role === 'system');
  const chatMsg = messages.filter((m) => m.role !== 'system');

  // Gemini matches a functionResponse to its call by NAME, not by id.
  const contents = groupToolTurns(chatMsg).map((turn) => {
    if (turn.kind === 'assistant_tools') {
      const parts = [];
      if (turn.content) parts.push({ text: turn.content });
      for (const tc of turn.toolCalls) {
        parts.push({ functionCall: { name: tc.name, args: tc.args } });
      }
      return { role: 'model', parts };
    }
    if (turn.kind === 'tool_results') {
      return {
        role: 'user',
        parts: turn.results.map((r) => ({
          functionResponse: { name: r.name, response: { result: r.content } },
        })),
      };
    }
    return {
      role: turn.role === 'assistant' ? 'model' : 'user',
      parts: translateToGoogleParts(turn.content),
    };
  });

  const body = {
    contents,
    generationConfig: {
      temperature,
      maxOutputTokens: maxTokens,
    },
  };
  if (tools) {
    body.tools = [{
      functionDeclarations: tools.map((t) => ({
        name: t.name,
        description: t.description,
        parameters: sanitizeSchemaForGoogle(t.parameters),
      })),
    }];
  }
  if (systemMsg.length) {
    body.systemInstruction = {
      parts: [{ text: systemMsg.map((s) => s.content).join('\n\n') }],
    };
  }
  if (effortBudget) {
    body.generationConfig.thinkingConfig = { includeThoughts: true, thinkingBudget: effortBudget };
  }
  return body;
}

const NS_PER_MS = 1e6;

function finiteNum(v) {
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
}

function tokensPerSecond(tokens, ms) {
  if (tokens == null || ms == null || !(ms > 0)) return null;
  return (tokens / ms) * 1000;
}

// Several OpenAI-compatible backends report their own prompt-eval and generation
// timings on the final chunk. Those are measured inside the server, so unlike
// anything the browser can observe they exclude the network hop and the Worker.
// All three shapes ride the same code path, so one parser covers them.
function parseServerTiming(parsed) {
  // llama.cpp / llama-cpp-python — milliseconds.
  const t = parsed.timings;
  if (t && typeof t === 'object') {
    const promptMs = finiteNum(t.prompt_ms);
    const genMs = finiteNum(t.predicted_ms);
    const promptN = finiteNum(t.prompt_n);
    const genN = finiteNum(t.predicted_n);
    return {
      source: 'llama.cpp',
      prompt_tokens: promptN,
      completion_tokens: genN,
      prompt_ms: promptMs,
      gen_ms: genMs,
      queue_ms: null,
      prompt_tps: finiteNum(t.prompt_per_second) ?? tokensPerSecond(promptN, promptMs),
      gen_tps: finiteNum(t.predicted_per_second) ?? tokensPerSecond(genN, genMs),
    };
  }

  // Groq — seconds.
  const g = parsed.x_groq && parsed.x_groq.usage;
  if (g && typeof g === 'object') {
    const promptSec = finiteNum(g.prompt_time);
    const genSec = finiteNum(g.completion_time);
    const queueSec = finiteNum(g.queue_time);
    const promptMs = promptSec == null ? null : promptSec * 1000;
    const genMs = genSec == null ? null : genSec * 1000;
    const promptN = finiteNum(g.prompt_tokens);
    const genN = finiteNum(g.completion_tokens);
    return {
      source: 'groq',
      prompt_tokens: promptN,
      completion_tokens: genN,
      prompt_ms: promptMs,
      gen_ms: genMs,
      queue_ms: queueSec == null ? null : queueSec * 1000,
      prompt_tps: tokensPerSecond(promptN, promptMs),
      gen_tps: tokensPerSecond(genN, genMs),
    };
  }

  // Ollama — nanoseconds.
  const evalNs = finiteNum(parsed.eval_duration);
  const promptNs = finiteNum(parsed.prompt_eval_duration);
  if (evalNs != null || promptNs != null) {
    const promptMs = promptNs == null ? null : promptNs / NS_PER_MS;
    const genMs = evalNs == null ? null : evalNs / NS_PER_MS;
    const promptN = finiteNum(parsed.prompt_eval_count);
    const genN = finiteNum(parsed.eval_count);
    const loadNs = finiteNum(parsed.load_duration);
    return {
      source: 'ollama',
      prompt_tokens: promptN,
      completion_tokens: genN,
      prompt_ms: promptMs,
      gen_ms: genMs,
      queue_ms: loadNs == null ? null : loadNs / NS_PER_MS,
      prompt_tps: tokensPerSecond(promptN, promptMs),
      gen_tps: tokensPerSecond(genN, genMs),
    };
  }

  return null;
}

// Each protocol has its own vocabulary for why generation ended, and the client
// needs one. "Finished" and "ran out of output budget" look identical today.
const STOP_REASON_MAP = {
  stop: 'end_turn',
  end_turn: 'end_turn',
  STOP: 'end_turn',
  length: 'max_tokens',
  max_tokens: 'max_tokens',
  MAX_TOKENS: 'max_tokens',
  tool_calls: 'tool_use',
  function_call: 'tool_use',
  tool_use: 'tool_use',
  stop_sequence: 'stop_sequence',
  content_filter: 'content_filter',
  refusal: 'content_filter',
  SAFETY: 'content_filter',
  RECITATION: 'content_filter',
  PROHIBITED_CONTENT: 'content_filter',
  BLOCKLIST: 'content_filter',
  SPII: 'content_filter',
  IMAGE_SAFETY: 'content_filter',
  pause_turn: 'pause_turn',
  MALFORMED_FUNCTION_CALL: 'error',
  OTHER: 'error',
};

function normalizeStopReason(raw) {
  if (!raw) return null;
  return STOP_REASON_MAP[raw] || String(raw).toLowerCase();
}

function providerStatusText(status) {
  const code = Number(status) || 0;
  if (code === 401 || code === 403) return 'The provider rejected the API key.';
  if (code === 404) return 'The provider could not find that model.';
  if (code === 408) return 'The provider timed out. Try again.';
  if (code === 413) return 'The request was too large for the provider.';
  if (code === 429) return 'The provider rate limit was reached. Try again in a moment.';
  if (code === 402) return 'The provider billing limit was reached.';
  if (code === 400 || code === 422) return 'The provider rejected the request.';
  if (code >= 500) return 'The provider is temporarily unavailable.';
  if (code) return 'The provider returned an error (HTTP ' + code + ').';
  return 'The provider returned an error.';
}

// A short sentence from an error JSON document, or nothing when the body is a
// dump we should not put in front of the user.
function shortProviderDetail(raw) {
  const text = String(raw || '').replace(/\s+/g, ' ').trim();
  if (!text) return '';
  let detail = '';
  try {
    const parsed = JSON.parse(text);
    const err = parsed && parsed.error;
    const msg = (err && typeof err === 'object' && (err.message || err.status))
      || (typeof err === 'string' ? err : '')
      || (parsed && typeof parsed.message === 'string' ? parsed.message : '');
    if (typeof msg === 'string') detail = msg;
  } catch (_) {
    if (text.charAt(0) !== '{' && text.charAt(0) !== '[') detail = text;
  }
  detail = String(detail || '').replace(/\s+/g, ' ').trim();
  if (!detail || detail.length > 140 || /[{}[\]]/.test(detail)) return '';
  return detail;
}

// Logs the raw upstream body and returns the sentence the client may show.
function publicProviderError(status, raw, fallback) {
  const text = raw == null ? '' : String(raw);
  console.error('PROVIDER ERROR', status || '', text.slice(0, 2000));
  const detail = shortProviderDetail(text);
  if (status) {
    const base = providerStatusText(status);
    return detail ? base.replace(/\.$/, '') + ': ' + detail : base;
  }
  if (detail) return detail;
  return fallback || 'The provider returned an error.';
}

// Tavily's published_date is not always YYYY-MM-DD. Slicing to 10 characters
// turns "Wed, 19 Nov 2025 00:00:00 GMT" into "Wed, 19 No".
function formatSourceDate(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    const ms = raw > 1e12 ? raw : raw * 1000;
    const dt = new Date(ms);
    if (!Number.isNaN(dt.getTime())) {
      const y = dt.getUTCFullYear();
      if (y >= 1990 && y <= 2100) {
        return y + '-' + String(dt.getUTCMonth() + 1).padStart(2, '0') + '-' + String(dt.getUTCDate()).padStart(2, '0');
      }
    }
    return '';
  }
  const s = String(raw || '').trim();
  if (!s) return '';
  const iso = s.match(/^(\d{4})-(\d{2})-(\d{2})(?:[T\s].*)?$/);
  if (iso) {
    const month = Number(iso[2]);
    const day = Number(iso[3]);
    if (month >= 1 && month <= 12 && day >= 1 && day <= 31) {
      return iso[1] + '-' + iso[2] + '-' + iso[3];
    }
  }
  const looksDated = /\d/.test(s) && (
    /\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)/i.test(s) ||
    /^\d{1,2}[\/.]\d{1,2}[\/.]\d{2,4}/.test(s) ||
    /,\s*\d{4}\b/.test(s)
  );
  if (looksDated) {
    const parsed = Date.parse(s);
    if (!Number.isNaN(parsed)) {
      const dt = new Date(parsed);
      const y = dt.getUTCFullYear();
      if (y >= 1990 && y <= 2100) {
        return y + '-' + String(dt.getUTCMonth() + 1).padStart(2, '0') + '-' + String(dt.getUTCDate()).padStart(2, '0');
      }
    }
  }
  if (s.length <= 48) return s;
  const cut = s.slice(0, 48);
  const sp = cut.lastIndexOf(' ');
  return (sp >= 12 ? cut.slice(0, sp) : cut).trim();
}

async function streamOpenAICompatible(url, apiKey, requestBody, encoder, writer, collectCitations, redirectMode) {
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${apiKey}`,
    },
    body: JSON.stringify(requestBody),
    // Custom URLs are caller-supplied. 'manual' keeps a public URL from
    // 302-ing this Worker at a private or link-local address.
    redirect: redirectMode === 'manual' ? 'manual' : 'follow',
  });

  if (redirectMode === 'manual' && (response.type === 'opaqueredirect' || (response.status >= 300 && response.status < 400))) {
    await writer.write(encoder.encode(JSON.stringify({ error: { message: 'Custom base URL must not redirect' } }) + '\n'));
    return;
  }

  if (!response.ok) {
    const errText = await response.text().catch(() => response.statusText);
    await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(response.status, errText) } }) + '\n'));
    return;
  }

  const citedSources = [];
  const citedUrls = new Set();

  const collectAnnotations = (annotations) => {
    if (!collectCitations || !Array.isArray(annotations)) return;
    for (const a of annotations) {
      const uc = a && a.type === 'url_citation' ? a.url_citation : null;
      if (!uc || !uc.url || citedUrls.has(uc.url)) continue;
      citedUrls.add(uc.url);
      citedSources.push({ title: (uc.title || uc.url).slice(0, 160), url: uc.url, date: '' });
      if (citedSources.length >= 10) return;
    }
  };

  const emitCitedSources = async () => {
    if (citedSources.length) {
      await writer.write(encoder.encode(JSON.stringify({ search: { query: '', sources: citedSources } }) + '\n'));
    }
  };

  // Tool calls stream as sparse indexed fragments: the array position is always 0
  // while tc.index carries the real slot, so key off tc.index and never position.
  const toolSlots = new Map();
  let nextSlot = 0;
  let sawToolCall = false;
  let stopSent = false;

  const sendToolStop = async () => {
    if (stopSent) return;
    stopSent = true;
    await writer.write(encoder.encode(JSON.stringify({ stop: { reason: 'tool_use' } }) + '\n'));
  };

  const closeOpenSlots = async () => {
    for (const slot of toolSlots.values()) {
      await writer.write(encoder.encode(JSON.stringify({ tool_end: { i: slot } }) + '\n'));
    }
    toolSlots.clear();
  };

  const handleChunk = async (parsed) => {
    const choices = parsed.choices;
    if (choices && choices[0]) {
      const delta = choices[0].delta;
      collectAnnotations(delta && delta.annotations);
      collectAnnotations(choices[0].message && choices[0].message.annotations);
      const content = delta ? (delta.content || delta.text || '') : '';

      if (content) {
        await writer.write(encoder.encode(JSON.stringify({ delta: content }) + '\n'));
      }

      const reasoning = delta ? delta.reasoning_content : null;
      if (reasoning) {
        await writer.write(encoder.encode(JSON.stringify({ thinking_delta: reasoning }) + '\n'));
      }

      if (delta && Array.isArray(delta.tool_calls)) {
        for (const tc of delta.tool_calls) {
          if (!tc) continue;
          const idx = typeof tc.index === 'number' ? tc.index : 0;
          const fn = tc.function || {};
          let slot = toolSlots.get(idx);
          if (slot === undefined) {
            slot = nextSlot++;
            toolSlots.set(idx, slot);
            sawToolCall = true;
            await writer.write(encoder.encode(JSON.stringify({
              tool_start: { i: slot, id: tc.id || 'call_' + slot, name: fn.name || '' },
            }) + '\n'));
          } else if (tc.id || fn.name) {
            // Some providers send id/name on a later chunk than the first;
            // tool_start is an upsert on the client, so re-emitting is safe.
            await writer.write(encoder.encode(JSON.stringify({
              tool_start: { i: slot, id: tc.id || 'call_' + slot, name: fn.name || '' },
            }) + '\n'));
          }
          if (fn.arguments) {
            await writer.write(encoder.encode(JSON.stringify({ tool_args: { i: slot, d: fn.arguments } }) + '\n'));
          }
        }
      }

      const finish = choices[0].finish_reason;
      if (finish === 'tool_calls' || finish === 'function_call') {
        await closeOpenSlots();
        await sendToolStop();
      }
      if (finish) {
        await writer.write(encoder.encode(JSON.stringify({ stop_reason: normalizeStopReason(finish) }) + '\n'));
      }
    }
    if (parsed.usage) {
      // The detail objects are what make the headline counts interpretable: a
      // cached prefill is not the same work as a cold one, and reasoning tokens
      // bill as output while never appearing in the visible answer.
      const promptDetail = parsed.usage.prompt_tokens_details || {};
      const completionDetail = parsed.usage.completion_tokens_details || {};
      await writer.write(encoder.encode(JSON.stringify({
        usage: {
          prompt_tokens: parsed.usage.prompt_tokens,
          completion_tokens: parsed.usage.completion_tokens,
          total_tokens: parsed.usage.total_tokens,
          cached_tokens: promptDetail.cached_tokens,
          reasoning_tokens: completionDetail.reasoning_tokens,
        }
      }) + '\n'));
    }
    const serverTiming = parseServerTiming(parsed);
    if (serverTiming) {
      await writer.write(encoder.encode(JSON.stringify({ server_timing: serverTiming }) + '\n'));
    }
  };

  const finishOpenAI = async () => {
    // Providers truncate without a finish_reason; never leave a slot unterminated.
    if (toolSlots.size) await closeOpenSlots();
    if (sawToolCall) await sendToolStop();
    await emitCitedSources();
  };

  if (requestBody.stream === false) {
    let parsed;
    try { parsed = await response.json(); }
    catch (_) {
      await writer.write(encoder.encode(JSON.stringify({ error: { message: 'The provider returned an unreadable response.' } }) + '\n'));
      return;
    }
    const choice = parsed.choices && parsed.choices[0];
    const message = (choice && choice.message) || {};
    const calls = Array.isArray(message.tool_calls)
      ? message.tool_calls.map((tc, i) => Object.assign({}, tc, { index: typeof tc.index === 'number' ? tc.index : i }))
      : undefined;
    await handleChunk({
      choices: [{
        delta: {
          content: typeof message.content === 'string' ? message.content : '',
          reasoning_content: message.reasoning_content || message.reasoning || '',
          tool_calls: calls,
          annotations: message.annotations,
        },
        finish_reason: choice && choice.finish_reason,
        message,
      }],
      usage: parsed.usage,
    });
    await finishOpenAI();
    return;
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const takeData = async (raw) => {
    const trimmed = String(raw || '').trim();
    if (!trimmed || !trimmed.startsWith('data:')) return;
    const data = trimmed.slice(5).trim();
    if (!data || data === '[DONE]') return;
    try { await handleChunk(JSON.parse(data)); } catch (_) { /* skip */ }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';
    for (const line of lines) await takeData(line);
  }
  buffer += decoder.decode();
  if (buffer.trim()) await takeData(buffer);
  await finishOpenAI();
}

async function streamAnthropic(apiKey, requestBody, encoder, writer, url, redirectMode) {
  const headers = {
    'Content-Type': 'application/json',
    'x-api-key': apiKey,
    'anthropic-version': '2023-06-01',
  };
  if (!url || url === PROVIDER_URLS.anthropic) {
    headers['anthropic-beta'] = 'output-128k-2025-02-19';
  }
  const response = await fetch(url || PROVIDER_URLS.anthropic, {
    method: 'POST',
    headers,
    body: JSON.stringify(requestBody),
    redirect: redirectMode === 'manual' ? 'manual' : 'follow',
  });

  if (redirectMode === 'manual' && (response.type === 'opaqueredirect' || (response.status >= 300 && response.status < 400))) {
    await writer.write(encoder.encode(JSON.stringify({ error: { message: 'Custom base URL must not redirect' } }) + '\n'));
    return;
  }

  if (!response.ok) {
    const errText = await response.text().catch(() => response.statusText);
    await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(response.status, errText) } }) + '\n'));
    return;
  }

  let currentEvent = '';
  const searchSources = [];
  const seenSearchUrls = new Set();
  // Maps an Anthropic content_block index to our normalized slot. Only agent
  // tool_use blocks get an entry — web search is a server_tool_use block that
  // Anthropic executes itself, so its args must never reach the client.
  const blockSlots = new Map();
  let nextSlot = 0;
  let sawToolUse = false;

  const collectAnthropicSources = (results) => {
    if (!Array.isArray(results)) return;
    for (const r of results) {
      if (!r || r.type !== 'web_search_result' || !r.url || seenSearchUrls.has(r.url)) continue;
      seenSearchUrls.add(r.url);
      searchSources.push({ title: (r.title || r.url).slice(0, 160), url: r.url, date: formatSourceDate(r.page_age) });
      if (searchSources.length >= 10) break;
    }
  };

  if (requestBody.stream === false) {
    let parsed;
    try { parsed = await response.json(); }
    catch (_) {
      await writer.write(encoder.encode(JSON.stringify({ error: { message: 'The provider returned an unreadable response.' } }) + '\n'));
      return;
    }
    if (parsed.error || parsed.type === 'error') {
      await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(null, parsed.error?.message || parsed.message || '', 'The provider returned an error.') } }) + '\n'));
      return;
    }
    if (parsed.usage) {
      await writer.write(encoder.encode(JSON.stringify({
        usage: {
          prompt_tokens: parsed.usage.input_tokens,
          cached_tokens: parsed.usage.cache_read_input_tokens,
          cache_write_tokens: parsed.usage.cache_creation_input_tokens,
        }
      }) + '\n'));
    }
    const blocks = Array.isArray(parsed.content) ? parsed.content : [];
    for (const block of blocks) {
      if (!block) continue;
      if (block.type === 'text' && block.text) {
        await writer.write(encoder.encode(JSON.stringify({ delta: block.text }) + '\n'));
      } else if (block.type === 'thinking' && block.thinking) {
        await writer.write(encoder.encode(JSON.stringify({ thinking_delta: block.thinking }) + '\n'));
      } else if (block.type === 'tool_use') {
        const slot = nextSlot++;
        sawToolUse = true;
        await writer.write(encoder.encode(JSON.stringify({
          tool_start: { i: slot, id: block.id || 'call_' + slot, name: block.name || '' },
        }) + '\n'));
        await writer.write(encoder.encode(JSON.stringify({ tool_args: { i: slot, d: JSON.stringify(block.input || {}) } }) + '\n'));
        await writer.write(encoder.encode(JSON.stringify({ tool_end: { i: slot } }) + '\n'));
      } else if (block.type === 'web_search_tool_result') {
        collectAnthropicSources(block.content);
      }
    }
    if (parsed.usage && typeof parsed.usage.output_tokens === 'number') {
      await writer.write(encoder.encode(JSON.stringify({
        usage: { completion_tokens: parsed.usage.output_tokens },
      }) + '\n'));
    }
    if (parsed.stop_reason) {
      await writer.write(encoder.encode(JSON.stringify({ stop_reason: normalizeStopReason(parsed.stop_reason) }) + '\n'));
    }
    if (parsed.stop_reason === 'tool_use' || sawToolUse) {
      await writer.write(encoder.encode(JSON.stringify({ stop: { reason: 'tool_use' } }) + '\n'));
    }
    if (searchSources.length) {
      await writer.write(encoder.encode(JSON.stringify({ search: { query: '', sources: searchSources } }) + '\n'));
    }
    return;
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  const consumeAnthropicLine = async (line) => {
      if (line.startsWith('event: ')) {
        currentEvent = line.slice(7).trim();
        return;
      }
      if (!line.startsWith('data: ')) return;
      const data = line.slice(6);
      if (!data) return;

      try {
        const parsed = JSON.parse(data);
        const type = parsed.type || '';

        if (type === 'message_start') {
          // Anthropic reports input on message_start and output on message_delta,
          // and the message_delta copy of input_tokens is routinely absent. Only
          // the second was forwarded, so the input count could vanish entirely.
          const startUsage = parsed.message?.usage;
          if (startUsage) {
            await writer.write(encoder.encode(JSON.stringify({
              usage: {
                prompt_tokens: startUsage.input_tokens,
                cached_tokens: startUsage.cache_read_input_tokens,
                cache_write_tokens: startUsage.cache_creation_input_tokens,
              }
            }) + '\n'));
          }
        } else if (type === 'content_block_start' && parsed.content_block && parsed.content_block.type === 'web_search_tool_result') {
          collectAnthropicSources(parsed.content_block.content);
        } else if (type === 'content_block_start' && parsed.content_block && parsed.content_block.type === 'tool_use') {
          const slot = nextSlot++;
          blockSlots.set(parsed.index, slot);
          sawToolUse = true;
          await writer.write(encoder.encode(JSON.stringify({
            tool_start: { i: slot, id: parsed.content_block.id || 'call_' + slot, name: parsed.content_block.name || '' },
          }) + '\n'));
        } else if (type === 'content_block_stop' && blockSlots.has(parsed.index)) {
          await writer.write(encoder.encode(JSON.stringify({ tool_end: { i: blockSlots.get(parsed.index) } }) + '\n'));
          blockSlots.delete(parsed.index);
        } else if (type === 'content_block_delta') {
          const deltaType = parsed.delta?.type;
          if (deltaType === 'text_delta') {
            await writer.write(encoder.encode(JSON.stringify({ delta: parsed.delta.text }) + '\n'));
          } else if (deltaType === 'thinking_delta') {
            await writer.write(encoder.encode(JSON.stringify({ thinking_delta: parsed.delta.thinking }) + '\n'));
          } else if (deltaType === 'input_json_delta') {
            // Route to the owning tool slot. If the block is not one of ours it
            // belongs to server-side web search: drop it rather than emitting it
            // as a text delta, which is what leaked raw JSON into the transcript.
            const slot = blockSlots.get(parsed.index);
            if (slot !== undefined) {
              await writer.write(encoder.encode(JSON.stringify({ tool_args: { i: slot, d: parsed.delta.partial_json } }) + '\n'));
            }
          }
        } else if (type === 'message_delta') {
          const stopReason = parsed.delta?.stop_reason;
          if (parsed.usage) {
            // input_tokens is usually absent here; message_start already sent the
            // real one, so never overwrite it with an undefined.
            const usage = {
              completion_tokens: parsed.usage.output_tokens,
              cached_tokens: parsed.usage.cache_read_input_tokens,
              cache_write_tokens: parsed.usage.cache_creation_input_tokens,
            };
            if (typeof parsed.usage.input_tokens === 'number') {
              usage.prompt_tokens = parsed.usage.input_tokens;
            }
            await writer.write(encoder.encode(JSON.stringify({ usage }) + '\n'));
          }
          if (stopReason) {
            await writer.write(encoder.encode(JSON.stringify({ stop_reason: normalizeStopReason(stopReason) }) + '\n'));
          }
          if (stopReason === 'tool_use') {
            await writer.write(encoder.encode(JSON.stringify({ stop: { reason: 'tool_use' } }) + '\n'));
          }
        } else if (type === 'error') {
          await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(null, parsed.error?.message || '', 'The provider returned an error.') } }) + '\n'));
        }
      } catch (_) { /* skip */ }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';
    for (const line of lines) await consumeAnthropicLine(line);
  }
  // A final SSE event with no trailing newline would otherwise be dropped.
  buffer += decoder.decode();
  if (buffer.length) await consumeAnthropicLine(buffer.replace(/\r$/, ''));
  // Guard against a truncated stream leaving a tool block unterminated.
  if (blockSlots.size) {
    for (const slot of blockSlots.values()) {
      await writer.write(encoder.encode(JSON.stringify({ tool_end: { i: slot } }) + '\n'));
    }
    blockSlots.clear();
    await writer.write(encoder.encode(JSON.stringify({ stop: { reason: 'tool_use' } }) + '\n'));
  }
  if (searchSources.length) {
    await writer.write(encoder.encode(JSON.stringify({ search: { query: '', sources: searchSources } }) + '\n'));
  }
}

// Gemini ids are one path segment (gemini-3.5-flash-lite). Anything else
// could change the path, the query, or the host when it is interpolated.
function googleModelPath(model) {
  if (typeof model !== 'string') return '';
  const id = model.trim();
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(id)) return '';
  return encodeURIComponent(id);
}

async function streamGoogle(model, apiKey, requestBody, encoder, writer, collectGrounding, stream) {
  const modelId = googleModelPath(model);
  if (!modelId) {
    await writer.write(encoder.encode(JSON.stringify({ error: { message: 'Invalid model id' } }) + '\n'));
    return;
  }
  const streaming = stream !== false;
  const url = streaming
    ? `https://generativelanguage.googleapis.com/v1beta/models/${modelId}:streamGenerateContent?alt=sse`
    : `https://generativelanguage.googleapis.com/v1beta/models/${modelId}:generateContent`;
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-goog-api-key': apiKey,
    },
    body: JSON.stringify(requestBody),
  });

  if (!response.ok) {
    const errText = await response.text().catch(() => response.statusText);
    await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(response.status, errText) } }) + '\n'));
    return;
  }

  const searchSources = [];
  const seenSearchUrls = new Set();
  let nextSlot = 0;
  let sawFunctionCall = false;

  const collectChunks = (groundingMetadata) => {
    if (!collectGrounding || !groundingMetadata || !Array.isArray(groundingMetadata.groundingChunks)) return;
    for (const chunk of groundingMetadata.groundingChunks) {
      const web = chunk && chunk.web;
      if (!web || !web.uri || seenSearchUrls.has(web.uri)) continue;
      seenSearchUrls.add(web.uri);
      searchSources.push({ title: (web.title || web.uri).slice(0, 160), url: web.uri, date: '' });
      if (searchSources.length >= 10) return;
    }
  };

  const handleGooglePayload = async (parsed) => {
    if (parsed.error) {
      await writer.write(encoder.encode(JSON.stringify({ error: { message: publicProviderError(parsed.error.code, parsed.error.message || '', 'The provider returned an error.') } }) + '\n'));
      return;
    }

        if (parsed.usageMetadata) {
          const um = parsed.usageMetadata;
          const prompt = typeof um.promptTokenCount === 'number' ? um.promptTokenCount : null;
          const candidates = typeof um.candidatesTokenCount === 'number' ? um.candidatesTokenCount : null;
          const thoughts = typeof um.thoughtsTokenCount === 'number' ? um.thoughtsTokenCount : null;
          const total = typeof um.totalTokenCount === 'number' ? um.totalTokenCount : null;
          // candidatesTokenCount omits thoughts on some models and includes
          // them on others. total - prompt is the billed output when it lines
          // up with one of those two shapes, and is otherwise left alone so a
          // thought count is not added twice.
          let completion = candidates;
          if (prompt != null && total != null) {
            const implied = total - prompt;
            const withThoughts = (candidates || 0) + (thoughts || 0);
            if (implied >= 0 && (candidates == null || implied === candidates || (thoughts != null && implied === withThoughts))) {
              completion = implied;
            }
          }
          const usage = {};
          if (prompt != null) usage.prompt_tokens = prompt;
          if (completion != null) usage.completion_tokens = completion;
          if (total != null) usage.total_tokens = total;
          if (typeof um.cachedContentTokenCount === 'number') usage.cached_tokens = um.cachedContentTokenCount;
          if (thoughts != null) usage.reasoning_tokens = thoughts;
          await writer.write(encoder.encode(JSON.stringify({ usage }) + '\n'));
        }

        const candidates = parsed.candidates;
        if (candidates && candidates.length) {
          for (const candidate of candidates) {
            collectChunks(candidate.groundingMetadata);
            // Gemini reports STOP alongside a function call, so this is only
            // trustworthy as a reason, never as a "should the loop continue".
            if (candidate.finishReason) {
              await writer.write(encoder.encode(JSON.stringify({
                stop_reason: normalizeStopReason(candidate.finishReason),
              }) + '\n'));
            }
            const parts = candidate.content?.parts;
            if (parts) {
              for (const part of parts) {
                if (part.text) {
                  const event = part.thought
                    ? { thinking_delta: part.text }
                    : { delta: part.text };
                  await writer.write(encoder.encode(JSON.stringify(event) + '\n'));
                } else if (part.functionCall) {
                  // Gemini delivers a call complete rather than streamed, so emit
                  // the whole start/args/end sequence at once. The client then has
                  // one code path for all three providers.
                  const slot = nextSlot++;
                  sawFunctionCall = true;
                  await writer.write(encoder.encode(JSON.stringify({
                    tool_start: { i: slot, id: 'gcall_' + slot, name: part.functionCall.name || '' },
                  }) + '\n'));
                  await writer.write(encoder.encode(JSON.stringify({
                    tool_args: { i: slot, d: JSON.stringify(part.functionCall.args || {}) },
                  }) + '\n'));
                  await writer.write(encoder.encode(JSON.stringify({ tool_end: { i: slot } }) + '\n'));
                }
              }
            }
          }
        }
  };

  const finishGoogle = async () => {
    // Gemini reports finishReason STOP even when it emitted a function call, so the
    // presence of a call is the only reliable signal to continue the agent loop.
    if (sawFunctionCall) {
      await writer.write(encoder.encode(JSON.stringify({ stop: { reason: 'tool_use' } }) + '\n'));
    }
    if (searchSources.length) {
      await writer.write(encoder.encode(JSON.stringify({ search: { query: '', sources: searchSources } }) + '\n'));
    }
  };

  if (!streaming) {
    let parsed;
    try { parsed = await response.json(); }
    catch (_) {
      await writer.write(encoder.encode(JSON.stringify({ error: { message: 'The provider returned an unreadable response.' } }) + '\n'));
      return;
    }
    await handleGooglePayload(parsed);
    await finishGoogle();
    return;
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  const takeGoogleLine = async (raw) => {
    const trimmed = String(raw || '').trim();
    if (!trimmed || !trimmed.startsWith('data:')) return;
    const data = trimmed.slice(5).trim();
    if (!data) return;
    try { await handleGooglePayload(JSON.parse(data)); } catch (_) { /* skip */ }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';
    for (const line of lines) await takeGoogleLine(line);
  }
  buffer += decoder.decode();
  if (buffer.trim()) await takeGoogleLine(buffer);
  await finishGoogle();
}


// ---------------------------------------------------------------------------
// E2B sandbox proxy
//
// The user's own E2B key travels in each request body, exactly like their
// provider keys — the Worker stores nothing. E2B splits into two planes:
//   control  REST at api.e2b.app        (create / kill / extend timeout)
//   data     Connect-RPC on the sandbox (process.Process/Start, server-streaming)
// Connect frames each message as [1 byte flags][4 byte big-endian length][JSON],
// which is the same reframing job this Worker already does for LLM protocols.
// ---------------------------------------------------------------------------

// Novita's Agent Sandbox still speaks the v1 wire: POST /sandboxes with
// {templateID, timeout}, sandboxID/domain/envdAccessToken, DELETE and /timeout,
// envd on 49983 behind a {port}-{sandboxId}.{domain} host, and the same
// "process.Process" Connect service. E2B create moved to POST /v2/sandboxes;
// kill and timeout stay on the v1 routes. Verified against api.e2b.app's
// OpenAPI spec (post /v2/sandboxes) and novita-sandbox 2.1.1.
// DeepInfra Sandboxes is a separate HTTP API (Bearer auth, REST exec + NDJSON,
// /fs/content for /workspace files, stop/start/delete lifecycle).
const SANDBOX_PROVIDERS = {
  e2b: {
    kind: 'e2b',
    label: 'E2B',
    api: 'https://api.e2b.app',
    createPath: '/v2/sandboxes',
    defaultDomain: 'e2b.app',
    // Covers the bare domain, regional subdomains and their test domain.
    domainRe: /^([a-z0-9-]+\.)*e2b(-[a-z0-9]+)?\.(app|dev)$/,
  },
  novita: {
    kind: 'e2b',
    label: 'Novita',
    api: 'https://api.us-phx-1.sandbox.novita.ai',
    createPath: '/sandboxes',
    defaultDomain: 'us-phx-1.sandbox.novita.ai',
    domainRe: /^([a-z0-9-]+\.)*sandbox\.novita\.ai$/,
  },
  deepinfra: {
    kind: 'deepinfra',
    label: 'DeepInfra Sandboxes',
    api: 'https://api.deepinfra.com/v1/sandboxes',
    defaultDomain: '',
    domainRe: /^$/,
    plans: ['nano', 'small', 'medium', 'large'],
    defaultPlan: 'small',
  },
};

function sandboxProvider(name) {
  return SANDBOX_PROVIDERS[name] || SANDBOX_PROVIDERS.e2b;
}

const E2B_ENVD_PORT = 49983;
const SANDBOX_MAX_TIMEOUT = 300;
const SANDBOX_DEFAULT_TIMEOUT = 120;
const EXEC_MAX_MS = 60000;
const OUTPUT_CAP = 32768;
const DEEPINFRA_CREATE_TIMEOUT_MS = 20000;
const DEEPINFRA_FS_MAX_BYTES = 100 * 1024 * 1024;
// A single argv element longer than MAX_ARG_STRLEN (128 KiB) is rejected by
// the kernel before the shell runs. The inline command is that element, so
// a large script is uploaded and the command line only names the file.
const SANDBOX_INLINE_ARG_MAX = 48 * 1024;

// sandboxId and domain are interpolated into a URL, so without these checks
// /sandbox/exec would be an open proxy to any host the caller names.
function validSandboxId(id) {
  return typeof id === 'string' && /^[a-zA-Z0-9_-]{8,64}$/.test(id);
}
// The domain is caller-supplied and interpolated into a URL, so it is checked
// against the selected provider's namespace rather than a general pattern.
function validDomain(d, prov) {
  return typeof d === 'string' && prov.domainRe.test(d);
}

function envdBase(sandboxId, domain, prov) {
  const host = validDomain(domain, prov) ? domain : prov.defaultDomain;
  return 'https://' + E2B_ENVD_PORT + '-' + sandboxId + '.' + host;
}

async function writeSandboxFile(base, authHeaders, path, content, signal) {
  const form = new FormData();
  const name = path.slice(path.lastIndexOf('/') + 1) || 'omni_run';
  form.append('file', new Blob([content], { type: 'application/octet-stream' }), name);
  const headers = {};
  if (authHeaders['X-API-Key']) headers['X-API-Key'] = authHeaders['X-API-Key'];
  if (authHeaders['X-Access-Token']) headers['X-Access-Token'] = authHeaders['X-Access-Token'];
  const res = await fetch(base + '/files?path=' + encodeURIComponent(path) + '&username=user', {
    method: 'POST',
    headers,
    body: form,
    signal,
  });
  if (!res.ok) return { ok: false, status: res.status };
  return { ok: true };
}

function connectFrame(obj) {
  const payload = new TextEncoder().encode(JSON.stringify(obj));
  const framed = new Uint8Array(5 + payload.length);
  framed[0] = 0;
  new DataView(framed.buffer).setUint32(1, payload.length, false);
  framed.set(payload, 5);
  return framed;
}

// Reads a Connect server-stream, handing each decoded message to onMessage.
async function readConnectStream(response, onMessage) {
  const reader = response.body.getReader();
  let buf = new Uint8Array(0);
  const decoder = new TextDecoder();
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    const next = new Uint8Array(buf.length + value.length);
    next.set(buf, 0);
    next.set(value, buf.length);
    buf = next;
    while (buf.length >= 5) {
      const len = new DataView(buf.buffer, buf.byteOffset, buf.byteLength).getUint32(1, false);
      if (buf.length < 5 + len) break;
      const flags = buf[0];
      const body = buf.slice(5, 5 + len);
      buf = buf.slice(5 + len);
      let parsed = null;
      try { parsed = JSON.parse(decoder.decode(body)); } catch (_) { parsed = null; }
      if (parsed) onMessage(flags, parsed);
    }
  }
}

// atob yields a latin1 binary string, so decoding each chunk as text would
// mangle any non-ASCII output. Collect raw bytes instead and decode once at the
// end — a multi-byte character split across two stream chunks would otherwise
// corrupt even with a correct decoder.
function b64bytes(b64) {
  try {
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return bytes;
  } catch (_) {
    return new Uint8Array(0);
  }
}

function concatBytes(chunks, cap) {
  let total = 0;
  for (const c of chunks) total += c.length;
  const out = new Uint8Array(Math.min(total, cap));
  let at = 0;
  for (const c of chunks) {
    if (at >= out.length) break;
    const take = Math.min(c.length, out.length - at);
    out.set(c.subarray(0, take), at);
    at += take;
  }
  return { bytes: out, truncated: total > cap };
}

function utf8(bytes) {
  return new TextDecoder('utf-8').decode(bytes);
}

async function sandboxCreate(prov, key, timeoutSec, template) {
  const res = await fetch(prov.api + (prov.createPath || '/sandboxes'), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-API-Key': key },
    body: JSON.stringify({
      templateID: template || 'base',
      timeout: Math.min(Math.max(timeoutSec || SANDBOX_DEFAULT_TIMEOUT, 30), SANDBOX_MAX_TIMEOUT),
    }),
  });
  const text = await res.text();
  if (!res.ok) return { error: prov.label + ' create failed (' + res.status + '): ' + text.slice(0, 300) };
  let data = {};
  try { data = JSON.parse(text); } catch (_) { return { error: prov.label + ' returned unparseable JSON on create' }; }
  const sandboxId = data.sandboxID || data.sandboxId || '';
  if (!validSandboxId(sandboxId)) return { error: prov.label + ' returned no usable sandbox id' };
  return {
    sandboxId,
    domain: validDomain(data.domain, prov) ? data.domain : prov.defaultDomain,
    token: data.envdAccessToken || '',
  };
}

function deepinfraErrorText(status, raw) {
  const code = Number(status) || 0;
  if (code === 401) return 'DeepInfra rejected the API key. Check it in Settings.';
  if (code === 402) return 'DeepInfra account is suspended or out of balance. Check your DeepInfra billing/account.';
  if (code === 403) return "DeepInfra API key is missing the 'compute:sandbox' scope. Enable that scope on the key in the DeepInfra dashboard (Keys) or use an unrestricted key.";
  if (code === 404) return 'DeepInfra sandbox was not found (it may have expired).';
  if (code === 409) return 'DeepInfra sandbox is in the wrong state for this operation.';
  if (code === 413) return "File exceeds DeepInfra's 100 MiB transfer limit.";
  if (code === 429) return 'DeepInfra active sandbox limit reached (up to 50). Stop or delete unused sandboxes and try again.';
  if (code === 503) return 'DeepInfra sandbox capacity is temporarily unavailable. Try again in a moment.';
  if (code === 400) return 'DeepInfra rejected the sandbox request.';
  if (code >= 500) return 'DeepInfra sandboxes are temporarily unavailable. Try again in a moment.';
  const detail = shortProviderDetail(raw);
  return detail || ('DeepInfra sandbox request failed (HTTP ' + code + ').');
}

function validDeepinfraPath(path) {
  if (typeof path !== 'string' || !path.startsWith('/workspace/') || path.length <= '/workspace/'.length) return false;
  if (path.indexOf('\u0000') !== -1) return false;
  return path.split('/').indexOf('..') === -1;
}

async function deepinfraWaitRunning(prov, key, sandboxId, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  let lastState = '';
  while (Date.now() < deadline) {
    let res;
    let text;
    try {
      res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId), {
        headers: { Authorization: 'Bearer ' + key },
      });
      text = await res.text();
    } catch (e) {
      return { error: 'Could not reach DeepInfra Sandboxes: ' + ((e && e.message) || 'network error') };
    }
    if (!res.ok) return { error: deepinfraErrorText(res.status, text) };
    let data = {};
    try { data = JSON.parse(text); } catch (_) { return { error: 'DeepInfra returned unreadable sandbox status JSON' }; }
    lastState = data && data.state ? String(data.state) : '';
    if (lastState === 'running') return { ok: true, data };
    if (lastState === 'failed') {
      return { error: 'DeepInfra sandbox failed to start' + (data.fail_reason ? ': ' + data.fail_reason : '') };
    }
    if (lastState === 'deleted') return { error: 'DeepInfra sandbox was deleted before it started' };
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  return {
    error: 'DeepInfra sandbox did not reach running state within ' + Math.round(timeoutMs / 1000) + 's' +
      (lastState ? ' (last state: ' + lastState + ')' : ''),
  };
}

async function deepinfraCreate(prov, key, timeoutSec, requestedPlan) {
  const plan = prov.plans.indexOf(requestedPlan) !== -1 ? requestedPlan : prov.defaultPlan;
  const idle = Math.min(Math.max(Number(timeoutSec) || 600, 60), 3600);
  let res;
  let text;
  try {
    res = await fetch(prov.api, {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + key, 'Content-Type': 'application/json' },
      body: JSON.stringify({ plan, timeout_seconds: idle }),
    });
    text = await res.text();
  } catch (e) {
    return { error: 'Could not reach DeepInfra Sandboxes: ' + ((e && e.message) || 'network error') };
  }
  if (!res.ok) return { error: deepinfraErrorText(res.status, text) };
  let data = {};
  try { data = JSON.parse(text); } catch (_) { return { error: 'DeepInfra returned unreadable JSON on create' }; }
  const sandboxId = data && typeof data.sandbox_id === 'string' ? data.sandbox_id : '';
  if (!validSandboxId(sandboxId)) return { error: 'DeepInfra returned no usable sandbox id' };
  const waited = await deepinfraWaitRunning(prov, key, sandboxId, DEEPINFRA_CREATE_TIMEOUT_MS);
  if (waited.error) {
    // The sandbox was created but never became usable. Delete it so a timed-out
    // start does not keep billing or count against the active-sandbox limit.
    try {
      await fetch(prov.api + '/' + encodeURIComponent(sandboxId), {
        method: 'DELETE',
        headers: { Authorization: 'Bearer ' + key },
      });
    } catch (_) { /* best-effort cleanup */ }
    return { error: waited.error };
  }
  return { sandboxId, domain: '', token: '' };
}

async function deepinfraLifecycle(prov, key, sandboxId, action) {
  const suffix = action === 'stop' ? '/stop' : action === 'start' ? '/start' : '';
  const method = action === 'delete' ? 'DELETE' : 'POST';
  try {
    const res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId) + suffix, {
      method,
      headers: { Authorization: 'Bearer ' + key },
    });
    const text = await res.text().catch(() => '');
    if (!res.ok) return { ok: false, status: res.status, error: deepinfraErrorText(res.status, text) };
    return { ok: true };
  } catch (e) {
    return { ok: false, status: 502, error: 'Could not reach DeepInfra Sandboxes: ' + ((e && e.message) || 'network error') };
  }
}

async function deepinfraWriteFile(prov, key, sandboxId, path, content, signal) {
  if (!validDeepinfraPath(path)) {
    return { ok: false, status: 400, error: 'DeepInfra sandbox files must be under /workspace/' };
  }
  const bytes = typeof content === 'string' ? new TextEncoder().encode(content) : content;
  if (bytes.length > DEEPINFRA_FS_MAX_BYTES) {
    return { ok: false, status: 413, error: "File exceeds DeepInfra's 100 MiB limit" };
  }
  try {
    const res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId) + '/fs/content?path=' + encodeURIComponent(path), {
      method: 'PUT',
      headers: { Authorization: 'Bearer ' + key, 'Content-Type': 'application/octet-stream' },
      body: bytes,
      signal,
    });
    if (!res.ok) {
      const errText = await res.text().catch(() => res.statusText);
      return { ok: false, status: res.status, error: deepinfraErrorText(res.status, errText) };
    }
    return { ok: true, bytes: bytes.length };
  } catch (e) {
    return { ok: false, status: 502, error: 'DeepInfra file upload failed: ' + ((e && e.message) || 'network error') };
  }
}

async function deepinfraReadFile(prov, key, sandboxId, path, signal) {
  if (!validDeepinfraPath(path)) {
    return { ok: false, status: 400, error: 'DeepInfra sandbox files must be under /workspace/' };
  }
  try {
    const res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId) + '/fs/content?path=' + encodeURIComponent(path), {
      headers: { Authorization: 'Bearer ' + key },
      signal,
    });
    if (!res.ok) {
      const errText = await res.text().catch(() => res.statusText);
      return { ok: false, status: res.status, error: deepinfraErrorText(res.status, errText) };
    }
    const buf = await res.arrayBuffer();
    if (buf.byteLength > DEEPINFRA_FS_MAX_BYTES) {
      return { ok: false, status: 413, error: "File exceeds DeepInfra's 100 MiB limit" };
    }
    const bytes = new Uint8Array(buf);
    const truncated = bytes.length > OUTPUT_CAP;
    const slice = truncated ? bytes.subarray(0, OUTPUT_CAP) : bytes;
    return { ok: true, text: utf8(slice), truncated, bytes: bytes.length };
  } catch (e) {
    return { ok: false, status: 502, error: 'DeepInfra file read failed: ' + ((e && e.message) || 'network error') };
  }
}

async function deepinfraExec(prov, key, sandboxId, code, language, timeoutMs) {
  const encoded = btoa(unescape(encodeURIComponent(code)));
  const file = language === 'bash' ? '/workspace/omni_run.sh' : '/workspace/omni_run.py';
  const runner = language === 'bash' ? 'bash' : 'python3';
  const inline = 'echo ' + encoded + ' | base64 -d > ' + file + ' && ' + runner + ' ' + file;
  const started = Date.now();
  let stdout = '';
  let stderr = '';
  let stdoutTruncated = false;
  let stderrTruncated = false;
  let exitCode = null;
  let terminalError = '';
  let sawTerminal = false;
  const appendOut = (kind, text) => {
    if (!text) return;
    if (kind === 'stdout') {
      if (stdout.length >= OUTPUT_CAP) { stdoutTruncated = true; return; }
      const room = OUTPUT_CAP - stdout.length;
      if (text.length > room) { stdout += text.slice(0, room); stdoutTruncated = true; }
      else stdout += text;
    } else {
      if (stderr.length >= OUTPUT_CAP) { stderrTruncated = true; return; }
      const room = OUTPUT_CAP - stderr.length;
      if (text.length > room) { stderr += text.slice(0, room); stderrTruncated = true; }
      else stderr += text;
    }
  };
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.min(timeoutMs || EXEC_MAX_MS, EXEC_MAX_MS));
  try {
    let command = inline;
    if (inline.length > SANDBOX_INLINE_ARG_MAX) {
      const uploaded = await deepinfraWriteFile(prov, key, sandboxId, file, code, controller.signal);
      if (!uploaded.ok) {
        clearTimeout(timer);
        return { error: { message: uploaded.error || 'Could not upload script to DeepInfra sandbox' }, status: uploaded.status || 502 };
      }
      command = runner + ' ' + file;
    }
    const res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId) + '/exec', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + key, 'Content-Type': 'application/json' },
      body: JSON.stringify({ command: ['bash', '-c', command], timeout_seconds: 60 }),
      signal: controller.signal,
    });
    if (!res.ok) {
      clearTimeout(timer);
      const errText = await res.text().catch(() => res.statusText);
      return { error: { message: deepinfraErrorText(res.status, errText) }, status: 502 };
    }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    const handleLine = (line) => {
      const trimmed = String(line || '').trim();
      if (!trimmed) return;
      let obj;
      try { obj = JSON.parse(trimmed); } catch (_) { return; }
      if (!obj || typeof obj !== 'object') return;
      if (typeof obj.stdout === 'string') appendOut('stdout', obj.stdout);
      if (typeof obj.stderr === 'string') appendOut('stderr', obj.stderr);
      if (typeof obj.returncode === 'number') { exitCode = obj.returncode; sawTerminal = true; }
      if (typeof obj.error === 'string' && obj.error) { terminalError = obj.error; sawTerminal = true; }
    };
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split('\n');
      buffer = lines.pop() || '';
      for (const line of lines) handleLine(line);
    }
    buffer += decoder.decode();
    if (buffer.trim()) handleLine(buffer);
  } catch (e) {
    clearTimeout(timer);
    const aborted = e && e.name === 'AbortError';
    return {
      ok: false,
      stdout,
      stderr: stderr + (aborted ? '\n[timed out]' : '\n' + ((e && e.message) || 'DeepInfra exec failed')),
      exit_code: null,
      timed_out: aborted,
      truncated: stdoutTruncated || stderrTruncated,
      duration_ms: Date.now() - started,
    };
  }
  clearTimeout(timer);
  if (terminalError) {
    const timedOut = /timeout|timed out/i.test(terminalError);
    return {
      ok: false,
      stdout,
      stderr: stderr + (stderr ? '\n' : '') + '[error] ' + terminalError,
      exit_code: null,
      timed_out: timedOut,
      truncated: stdoutTruncated || stderrTruncated,
      duration_ms: Date.now() - started,
    };
  }
  if (!sawTerminal || exitCode === null) {
    return {
      ok: false,
      stdout,
      stderr: stderr + (stderr ? '\n' : '') + '[error] DeepInfra exec stream ended without a return code',
      exit_code: null,
      timed_out: false,
      truncated: stdoutTruncated || stderrTruncated,
      duration_ms: Date.now() - started,
    };
  }
  return {
    ok: exitCode === 0,
    stdout,
    stderr,
    exit_code: exitCode,
    truncated: stdoutTruncated || stderrTruncated,
    duration_ms: Date.now() - started,
  };
}

async function handleSandbox(path, body, corsOrigin) {
  const reply = (data, status) => jsonResponse(data, status, corsOrigin);
  const prov = sandboxProvider(body.sandboxProvider);
  // e2bKey is still accepted so an older cached frontend keeps working.
  const key = body.sandboxKey || body.e2bKey;
  if (!key || typeof key !== 'string') {
    return reply({ error: { message: 'Missing ' + prov.label + ' API key' } }, 400);
  }

  if (path === '/sandbox/create') {
    const made = prov.kind === 'deepinfra'
      ? await deepinfraCreate(prov, key, body.timeoutSec, body.plan)
      : await sandboxCreate(prov, key, body.timeoutSec, body.template);
    if (made.error) return reply({ error: { message: made.error } }, 502);
    return reply(Object.assign({ provider: body.sandboxProvider || 'e2b' }, made), 200);
  }

  const sandboxId = body.sandboxId;
  if (!validSandboxId(sandboxId)) {
    return reply({ error: { message: 'Invalid sandbox id' } }, 400);
  }
  if (body.domain && prov.kind !== 'deepinfra' && !validDomain(body.domain, prov)) {
    return reply({ error: { message: 'Invalid sandbox domain for ' + prov.label } }, 400);
  }

  if (path === '/sandbox/kill') {
    if (prov.kind === 'deepinfra') {
      await deepinfraLifecycle(prov, key, sandboxId, 'delete');
    } else {
      try {
        await fetch(prov.api + '/sandboxes/' + sandboxId, { method: 'DELETE', headers: { 'X-API-Key': key } });
      } catch (e) { console.error('SANDBOX KILL FAILED:', e.message); }
    }
    return reply({ ok: true }, 200);
  }

  if (path === '/sandbox/keepalive') {
    if (prov.kind === 'deepinfra') {
      try {
        const res = await fetch(prov.api + '/' + encodeURIComponent(sandboxId), {
          headers: { Authorization: 'Bearer ' + key },
        });
        const text = await res.text().catch(() => '');
        if (!res.ok) return reply({ ok: false, status: res.status }, 200);
        let data = {};
        try { data = JSON.parse(text); } catch (_) { data = {}; }
        const state = data && data.state ? String(data.state) : '';
        return reply({ ok: state === 'running', state: state }, 200);
      } catch (e) {
        return reply({ ok: false, error: e.message }, 200);
      }
    }
    const secs = Math.min(Math.max(body.timeoutSec || SANDBOX_DEFAULT_TIMEOUT, 30), SANDBOX_MAX_TIMEOUT);
    try {
      const res = await fetch(prov.api + '/sandboxes/' + sandboxId + '/timeout', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-API-Key': key },
        body: JSON.stringify({ timeout: secs }),
      });
      // Report the real outcome: a keepalive that silently no-ops is how
      // sandboxes end up billing after the user has walked away.
      if (!res.ok) return reply({ ok: false, status: res.status }, 200);
    } catch (e) {
      return reply({ ok: false, error: e.message }, 200);
    }
    return reply({ ok: true, timeout: secs }, 200);
  }

  if (path === '/sandbox/stop' || path === '/sandbox/start') {
    if (prov.kind !== 'deepinfra') {
      return reply({ error: { message: 'Stop/start is only supported for DeepInfra sandboxes' } }, 400);
    }
    const action = path === '/sandbox/stop' ? 'stop' : 'start';
    const result = await deepinfraLifecycle(prov, key, sandboxId, action);
    if (!result.ok) return reply({ error: { message: result.error } }, 502);
    return reply({ ok: true }, 200);
  }

  if (path === '/sandbox/fs/write') {
    if (prov.kind !== 'deepinfra') {
      return reply({ error: { message: 'File API is only available for DeepInfra sandboxes' } }, 400);
    }
    const fsPath = typeof body.path === 'string' ? body.path : '';
    const content = typeof body.content === 'string' ? body.content : '';
    const written = await deepinfraWriteFile(prov, key, sandboxId, fsPath, content);
    if (!written.ok) return reply({ error: { message: written.error } }, written.status || 502);
    return reply({ ok: true, stdout: 'wrote ' + fsPath + ' ' + written.bytes + ' bytes' }, 200);
  }

  if (path === '/sandbox/fs/read') {
    if (prov.kind !== 'deepinfra') {
      return reply({ error: { message: 'File API is only available for DeepInfra sandboxes' } }, 400);
    }
    const fsPath = typeof body.path === 'string' ? body.path : '';
    const read = await deepinfraReadFile(prov, key, sandboxId, fsPath);
    if (!read.ok) return reply({ error: { message: read.error } }, read.status || 502);
    return reply({ ok: true, stdout: read.text, truncated: read.truncated, bytes: read.bytes }, 200);
  }

  if (path === '/sandbox/exec') {
    const code = typeof body.code === 'string' ? body.code : '';
    if (!code) return reply({ error: { message: 'Missing code' } }, 400);
    const language = body.language === 'bash' ? 'bash' : 'python';
    if (prov.kind === 'deepinfra') {
      const result = await deepinfraExec(prov, key, sandboxId, code, language, body.timeoutMs);
      if (result.error) return reply({ error: result.error }, result.status || 502);
      return reply(result, 200);
    }

    // Short scripts are base64'd onto the command line so quotes and newlines
    // never need shell quoting. A long script would exceed the kernel's
    // per-argument limit, so it is written to the file and the command only
    // names that file.
    const encoded = btoa(unescape(encodeURIComponent(code)));
    const file = language === 'bash' ? '/tmp/omni_run.sh' : '/tmp/omni_run.py';
    const runner = language === 'bash' ? 'bash' : 'python3';
    const inline = 'echo ' + encoded + ' | base64 -d > ' + file + ' && ' + runner + ' ' + file;
    const base = envdBase(sandboxId, body.domain, prov);
    const authHeaders = { 'X-API-Key': key };
    if (body.token) authHeaders['X-Access-Token'] = body.token;

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), Math.min(body.timeoutMs || EXEC_MAX_MS, EXEC_MAX_MS));

    const stdoutChunks = [];
    const stderrChunks = [];
    let stdoutLen = 0;
    let stderrLen = 0;
    let exitCode = null;
    let tailErr = '';
    const started = Date.now();

    try {
      let command = inline;
      if (inline.length > SANDBOX_INLINE_ARG_MAX) {
        const uploaded = await writeSandboxFile(base, authHeaders, file, code, controller.signal);
        if (!uploaded.ok) {
          clearTimeout(timer);
          return reply({ error: { message: 'Could not upload the script to the sandbox (' + uploaded.status + ').' } }, 502);
        }
        command = runner + ' ' + file;
      }

      const headers = {
        'Content-Type': 'application/connect+json',
        'connect-protocol-version': '1',
        'X-API-Key': key,
      };
      if (body.token) headers['X-Access-Token'] = body.token;

      const res = await fetch(base + '/process.Process/Start', {
        method: 'POST',
        headers,
        body: connectFrame({
          process: { cmd: '/bin/bash', args: ['-lc', command], envs: {}, cwd: '/home/user' },
        }),
        signal: controller.signal,
      });

      if (!res.ok) {
        clearTimeout(timer);
        const errText = await res.text().catch(() => res.statusText);
        return reply({ error: { message: 'Sandbox exec failed (' + res.status + '): ' + errText.slice(0, 300) } }, 502);
      }

      await readConnectStream(res, (flags, msg) => {
        if (flags & 0x02) {
          if (msg.error) tailErr += '\n[stream error] ' + (msg.error.message || JSON.stringify(msg.error));
          return;
        }
        const ev = msg.event || (msg.result && msg.result.event) || null;
        if (!ev) return;
        if (ev.data) {
          // stdout/stderr are protobuf `bytes`, so Connect JSON delivers base64.
          if (ev.data.stdout && stdoutLen < OUTPUT_CAP) {
            const b = b64bytes(ev.data.stdout);
            stdoutChunks.push(b); stdoutLen += b.length;
          }
          if (ev.data.stderr && stderrLen < OUTPUT_CAP) {
            const b = b64bytes(ev.data.stderr);
            stderrChunks.push(b); stderrLen += b.length;
          }
        } else if (ev.end) {
          exitCode = typeof ev.end.exitCode === 'number' ? ev.end.exitCode
            : (typeof ev.end.exit_code === 'number' ? ev.end.exit_code : 0);
          if (ev.end.error) tailErr += '\n' + ev.end.error;
        }
      });
    } catch (e) {
      clearTimeout(timer);
      const aborted = e.name === 'AbortError';
      const oPart = concatBytes(stdoutChunks, OUTPUT_CAP);
      const ePart = concatBytes(stderrChunks, OUTPUT_CAP);
      return reply({
        ok: false,
        stdout: utf8(oPart.bytes),
        stderr: utf8(ePart.bytes) + tailErr + (aborted ? '\n[timed out]' : '\n' + e.message),
        exit_code: null,
        timed_out: aborted,
        duration_ms: Date.now() - started,
      }, 200);
    }
    clearTimeout(timer);

    // Context is the scarce resource here — a runaway print loop would otherwise
    // fill the window and get re-sent on every subsequent agent turn.
    const outPart = concatBytes(stdoutChunks, OUTPUT_CAP);
    const errPart = concatBytes(stderrChunks, OUTPUT_CAP);

    return reply({
      ok: exitCode === 0 || exitCode === null,
      stdout: utf8(outPart.bytes),
      stderr: utf8(errPart.bytes) + tailErr,
      exit_code: exitCode,
      truncated: outPart.truncated || errPart.truncated,
      duration_ms: Date.now() - started,
    }, 200);
  }

  return reply({ error: { message: 'Unknown sandbox route' } }, 404);
}

export default {
  async fetch(request, env, ctx) {
    const browserOrigin = normalizeOrigin(request.headers.get('Origin'));
    const reply = (data, status, corsOrigin) => jsonResponse(data, status, corsOrigin == null ? browserOrigin : corsOrigin);

    if (request.method === 'OPTIONS') {
      const auth = authorize(request, env, null);
      // Preflight has no key yet. A 401 still needs CORS so the browser can
      // send X-Omni-Proxy-Key. A disallowed origin gets no allow header.
      const allowPreflight = auth.ok || auth.status === 401 || !!auth.corsOrigin;
      if (!allowPreflight) return new Response(null, { status: 403, headers: corsHeaders('') });
      return new Response(null, { status: 204, headers: corsHeaders(auth.corsOrigin) });
    }

    if (request.method !== 'POST') {
      return reply({ error: { message: 'Method not allowed. Use POST.' } }, 405);
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return reply({ error: { message: 'Invalid JSON body' } }, 400);
    }
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      return reply({ error: { message: 'Invalid JSON body' } }, 400);
    }

    const auth = authorize(request, env, body);
    if (!auth.ok) return reply({ error: { message: auth.message } }, auth.status, auth.corsOrigin);
    // Drop the proxy key before any provider or sandbox code sees the body.
    if (Object.prototype.hasOwnProperty.call(body, 'proxyKey')) delete body.proxyKey;

    // Every POST used to fall through to the chat proxy regardless of path, so
    // sandbox routes have to be dispatched before that fallback is reached.
    const postPath = new URL(request.url).pathname;
    if (postPath === '/custom/models') {
      return handleCustomModels(body, auth.corsOrigin);
    }
    if (postPath.indexOf('/sandbox/') === 0) {
      return handleSandbox(postPath, body, auth.corsOrigin);
    }

    const { provider, model, apiKey, messages, temperature, max_tokens, baseURL, searchMode: rawSearchMode, searchBackend: rawSearchBackend, searchDepth: rawSearchDepth, tavilyKey: rawTavilyKey, effort, tools: rawTools } = body;

    if (!provider) return reply({ error: { message: 'Missing provider' } }, 400, auth.corsOrigin);
    if (!model) return reply({ error: { message: 'Missing model' } }, 400, auth.corsOrigin);
    if (!apiKey) return reply({ error: { message: 'Missing API key' } }, 400, auth.corsOrigin);
    if (!messages || !messages.length) return reply({ error: { message: 'Missing messages' } }, 400, auth.corsOrigin);

    const agentTools = sanitizeTools(rawTools);
    // Server-side search and agent tools do not mix: Gemini rejects googleSearch
    // alongside functionDeclarations outright, and the Tavily prefix injection
    // below targets the last user message, which in an agent run is a tool result.
    const searchMode = agentTools
      ? 'off'
      : (rawSearchMode === 'on' || rawSearchMode === 'off' || rawSearchMode === 'auto' ? rawSearchMode : 'auto');
    const searchBackend = rawSearchBackend === 'tavily' ? 'tavily' : 'auto';
    const searchDepth = rawSearchDepth === 'basic' || rawSearchDepth === 'advanced' ? rawSearchDepth : 'auto';
    const tavilyKey = typeof rawTavilyKey === 'string' ? rawTavilyKey.trim() : '';
    const effortTier = typeof effort === 'string' && effort ? effort : null;

    var searchResults = '';
    var searchEvent = null;

    const lastUserMsg = [...messages].reverse().find((m) => m.role === 'user');
    const lastUserText = !lastUserMsg
      ? ''
      : (typeof lastUserMsg.content === 'string'
        ? lastUserMsg.content
        : (Array.isArray(lastUserMsg.content)
          ? lastUserMsg.content.filter((p) => p && p.type === 'text' && typeof p.text === 'string').map((p) => p.text).join(' ')
          : ''));

    const nativeSearchProvider = provider === 'anthropic' || provider === 'google' || provider === 'openrouter';
    const forceTavily = searchBackend === 'tavily';
    const useTavily = !nativeSearchProvider || forceTavily;

    // A search is wanted when the mode is explicit, or when the auto
    // heuristic recognises a time-sensitive query.
    const searchRequested = searchMode === 'on' || (searchMode === 'auto' && shouldAutoSearch(lastUserText));

    if (useTavily && searchMode !== 'off' && searchRequested) {
      if (!tavilyKey) {
        searchEvent = { search: { error: 'No Tavily API key configured. Add one in Settings to use web search.', code: 'no_key' } };
      } else {
        const plan = buildSearchPlan(lastUserText, searchDepth);
        if (!plan) {
          searchEvent = { search: { error: 'No query provided for search.', code: 'no_query' } };
        } else {
          const cacheKey = await searchCacheKey(tavilyKey, plan.depth, plan.topic, plan.timeRange, plan.query);
          let curated = searchCacheGet(cacheKey);
          const cached = !!curated;
          if (!curated) {
            const outcomes = [await runTavilySearch(plan.query, tavilyKey, plan)];
            const firstCount = outcomes[0].data && Array.isArray(outcomes[0].data.results) ? outcomes[0].data.results.length : 0;
            if (firstCount < 3 && plan.alternate) {
              outcomes.push(await runTavilySearch(plan.alternate, tavilyKey, Object.assign({}, plan, { depth: 'basic' })));
            }
            curated = curateSearchResults(outcomes);
            if (curated.items.length) searchCacheSet(cacheKey, curated);
          }
          if (curated.items.length) {
            searchEvent = {
              search: {
                query: plan.query,
                sources: curated.items.map(function(r) {
                  return { title: r.title, url: r.url, domain: r.domain, date: r.date, snippet: r.snippet };
                }),
                credits: cached ? 0 : curated.credits,
                depth: plan.depth,
                cached: cached,
              },
            };
            searchResults = buildSearchContext(curated.items);
          } else {
            searchEvent = { search: curated.error || { error: 'No web results found.', code: 'no_results' } };
          }
        }
      }
    }

    async function runTavilySearch(query, apiKey, plan) {
      const controller = new AbortController();
      const timer = setTimeout(function() { controller.abort(); }, 12000);
      const body = {
        query: query,
        search_depth: plan.depth,
        chunks_per_source: plan.depth === 'advanced' ? 3 : 2,
        max_results: plan.depth === 'advanced' ? 6 : 8,
        topic: plan.topic,
        include_answer: false,
        include_raw_content: false,
        include_published_date: true,
        include_usage: true,
        safe_search: true,
      };
      if (plan.timeRange) body.time_range = plan.timeRange;
      try {
        const res = await fetch('https://api.tavily.com/search', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Authorization': 'Bearer ' + apiKey,
          },
          body: JSON.stringify(body),
          signal: controller.signal,
        });
        if (!res.ok) {
          const errBody = (await res.text()).slice(0, 300);
          console.error('TAVILY FAILED:', res.status, errBody);
          return describeTavilyError(res.status);
        }
        const data = await res.json();
        return {
          data: data,
          credits: data && data.usage && typeof data.usage.credits === 'number' ? data.usage.credits : 0,
        };
      } catch (e) {
        if (e && e.name === 'AbortError') return { error: 'Web search timed out.', code: 'timeout' };
        console.error('TAVILY THREW:', e && e.message);
        return { error: 'Web search failed: ' + ((e && e.message) || 'network error'), code: 'network' };
      } finally {
        clearTimeout(timer);
      }
    }

    function describeTavilyError(status) {
      if (status === 401 || status === 403) return { error: 'Tavily rejected your API key. Check it in Settings.', code: 'auth' };
      if (status === 429) return { error: 'Tavily rate limit reached. Try again in a moment.', code: 'rate_limit' };
      if (status === 432 || status === 433) return { error: 'Tavily plan or credit limit reached.', code: 'plan_limit' };
      if (status === 400 || status === 422) return { error: 'Tavily rejected the search request.', code: 'bad_request' };
      if (status >= 500) return { error: 'Tavily is temporarily unavailable.', code: 'provider' };
      return { error: 'Tavily request failed (HTTP ' + status + ').', code: 'provider' };
    }

    function buildSearchPlan(raw, depthPref) {
      const cleaned = String(raw || '').replace(/\[Attached:[^\]]*\]/g, '').replace(/\s+/g, ' ').trim().slice(0, 300);
      if (!cleaned) return null;
      const alternate = focusedSearchQuery(cleaned);
      const freshness = detectFreshness(cleaned);
      const depth = depthPref === 'advanced'
        ? 'advanced'
        : depthPref === 'basic'
          ? 'basic'
          : (isComplexQuery(cleaned) ? 'advanced' : 'basic');
      return {
        query: cleaned,
        alternate: alternate && alternate !== cleaned ? alternate : '',
        depth: depth,
        topic: freshness.topic,
        timeRange: freshness.timeRange,
      };
    }

    function focusedSearchQuery(text) {
      const compact = text
        .replace(/^(please|hey|hi|hello|can you|could you|would you|tell me|explain|describe|what is|what's|whats|who is|who's|where is|when is|why is|how do|how does|how can|how to)\b/i, ' ')
        .replace(/\b(the|a|an|and|or|of|to|for|with|on|in|at|by|from|about|me|my|i|we|you|is|are|was|were|do|does|did|can|could|would|should|please)\b/gi, ' ')
        .replace(/\s+/g, ' ')
        .trim();
      return compact.length >= 6 ? compact.slice(0, 160) : '';
    }

    function isComplexQuery(text) {
      const words = text.split(/\s+/).length;
      return words > 30 || text.length > 200 ||
        /\b(compare|comparison|versus|difference between|pros and cons|trade-?offs?|analy[sz]e|research|benchmark|review of)\b/i.test(text);
    }

    function detectFreshness(text) {
      const lower = text.toLowerCase();
      // An explicit window is honoured. A news topic already biases toward
      // recent coverage, so forcing one there would drop older-but-relevant
      // articles that the query asked for.
      let timeRange = '';
      if (/\b(today|tonight|right now|currently|this morning|this afternoon)\b/.test(lower)) timeRange = 'day';
      else if (/\b(this week|yesterday|last week|past week)\b/.test(lower)) timeRange = 'week';
      else if (/\b(this month|last month|past month)\b/.test(lower)) timeRange = 'month';
      else if (/\b(this year|last year|past year)\b/.test(lower)) timeRange = 'year';
      const finance = /\b(stock|stocks|share price|market cap|earnings|crypto|bitcoin|ethereum|exchange rate)\b/.test(lower);
      if (finance) return { topic: 'finance', timeRange: timeRange };
      const news = /\b(news|breaking|announced|announcement|launched|released|election|weather|forecast)\b/.test(lower);
      if (news) return { topic: 'news', timeRange: timeRange };
      return { topic: 'general', timeRange: timeRange };
    }

    function normalizeSearchUrl(raw) {
      try {
        const u = new URL(raw);
        u.hash = '';
        const drop = [];
        u.searchParams.forEach(function(v, k) {
          if (/^(utm_|gclid$|fbclid$|mc_cid$|mc_eid$|ref$|ref_src$)/i.test(k)) drop.push(k);
        });
        for (let i = 0; i < drop.length; i++) u.searchParams.delete(drop[i]);
        return u.toString().replace(/\/$/, '');
      } catch (_) {
        return String(raw || '').trim();
      }
    }

    function curateSearchResults(outcomes) {
      const items = [];
      const seen = new Set();
      const perDomain = {};
      let credits = 0;
      let firstError = null;
      for (let oi = 0; oi < outcomes.length; oi++) {
        const o = outcomes[oi];
        if (!o) continue;
        if (typeof o.credits === 'number') credits += o.credits;
        if (!o.data) {
          if (o.error && !firstError) firstError = { error: o.error, code: o.code || 'provider' };
          continue;
        }
        const results = Array.isArray(o.data.results) ? o.data.results : [];
        for (let ri = 0; ri < results.length; ri++) {
          const r = results[ri];
          if (!r || !r.url) continue;
          const normalized = normalizeSearchUrl(r.url);
          if (!normalized || seen.has(normalized)) continue;
          let domain = '';
          try { domain = new URL(normalized).hostname.replace(/^www\./, ''); } catch (_) { domain = ''; }
          if (domain && (perDomain[domain] || 0) >= 2) continue;
          seen.add(normalized);
          if (domain) perDomain[domain] = (perDomain[domain] || 0) + 1;
          items.push({
            title: String(r.title || 'Untitled').slice(0, 160),
            url: r.url,
            domain: domain,
            date: formatSourceDate(r.published_date),
            snippet: String(r.content || '').slice(0, 240),
            content: String(r.content || '').slice(0, 1500),
            score: Number(r.score) || 0,
          });
          if (items.length >= 8) break;
        }
        if (items.length >= 8) break;
      }
      items.sort(function(a, b) { return b.score - a.score; });
      return { items: items, credits: credits, error: firstError };
    }

    function buildSearchContext(items) {
      const budget = 10000;
      const perSource = Math.max(500, Math.min(1200, Math.floor((budget - 600) / Math.max(items.length, 1))));
      const blocks = items.map(function(r, i) {
        let entry = '[' + (i + 1) + '] ' + r.title;
        if (r.url) entry += '\n   Source: ' + r.url;
        if (r.date) entry += '\n   Date: ' + r.date;
        entry += '\n   ' + String(r.content || r.snippet || '').slice(0, perSource);
        return entry;
      });
      return 'Web search results (current, sourced):\n\n' + blocks.join('\n\n') +
        '\n\nAnswer the user query using these results. Cite sources inline as [1], [2], etc. Do not mention that you used web search unless the user asks. Prefer recent results for time-sensitive questions. If the results do not cover the question, say so clearly instead of guessing.';
    }

    function shouldAutoSearch(text) {
      const q = String(text || '').replace(/\[Attached:[^\]]*\]/g, '').replace(/\s+/g, ' ').trim().slice(0, 600);
      if (!q) return false;
      if (q.split(/\s+/).length <= 3 && /^(hi|hello|hey|thanks|thank you|ok|okay|cool|nice|yes|no|continue|go on)\b/i.test(q)) return false;
      const lower = q.toLowerCase();
      const TIME = /\b(today|tonight|yesterday|tomorrow|this week|this month|this year|right now|currently|now)\b/;
      const FRESH = /\b(latest|recent|recently|breaking|news|announced|announcement|launched|launch|released|release)\b/;
      const VOLATILE = /\b(price|prices|pricing|cost|stock|stocks|share price|score|scores|election|elections|weather|forecast|odds|ranking|rankings)\b/;
      const DATES = /\b(january|february|march|april|may|june|july|august|september|october|november|december)\b|\b20\d\d\b|\bas of\b/;
      const STEMS = /\b(who won|what happened|how is|how are|where is|what's the score|what is the score|what's new|whats new)\b/;
      // Deliberately narrow. A coding client asks "how do I", "fix this error"
      // and "what is the best way to" constantly, and each of those would burn
      // a Tavily credit on a question the model can answer on its own. These
      // are the intents that are almost always a lookup.
      const COMPARE = /\b(vs\.?|versus|compare|comparison|difference between|better than|alternative to|alternatives to)\b/;
      const RECOMMEND = /\b(recommend|recommended|worth it|should i buy)\b/;
      const LOOKUP = /\b(who is|who was|when did|when was|how old is)\b/;
      return TIME.test(lower) || FRESH.test(lower) || VOLATILE.test(lower) || DATES.test(lower) ||
        STEMS.test(lower) || COMPARE.test(lower) || RECOMMEND.test(lower) || LOOKUP.test(lower);
    }

    const temp = clampTemperature(temperature);
    const maxOut = clampMaxTokens(max_tokens);
    // Missing or true keeps the live NDJSON stream. Only an explicit false
    // waits for the whole provider response and returns one JSON object.
    const wantStream = body.stream !== false;
    // Whitelist, not a spread: this is what keeps client-injected vendor fields
    // out of provider requests. Tool fields have to be listed or agent turns are
    // silently flattened into unusable {role, content} pairs.
    const safeMessages = messages.map((m) => {
      const out = { role: m.role, content: m.content };
      if (Array.isArray(m.tool_calls)) out.tool_calls = m.tool_calls;
      if (m.tool_call_id) out.tool_call_id = m.tool_call_id;
      if (m.name) out.name = m.name;
      return out;
    });

    function stripImageParts(content) {
      if (!Array.isArray(content)) return content;
      const kept = content.filter((p) => !p || p.type !== 'image_url');
      if (!kept.length) return '[Image attachment not supported by this model \u2014 removed]';
      return kept;
    }
    if (searchResults) {
      for (var si = safeMessages.length - 1; si >= 0; si--) {
        if (safeMessages[si].role !== 'user') continue;
        var uc = safeMessages[si].content;
        if (typeof uc === 'string') {
          safeMessages[si].content = searchResults + '\n\n=== USER QUERY ===\n\n' + uc;
        } else if (Array.isArray(uc)) {
          // A message with attachments is a multipart array. Injecting into the
          // array itself keeps the images intact; the old string-only check
          // silently dropped search results for every attachment turn.
          var textPart = null;
          for (var pi = 0; pi < uc.length; pi++) {
            if (uc[pi] && uc[pi].type === 'text' && typeof uc[pi].text === 'string') { textPart = uc[pi]; break; }
          }
          if (textPart) {
            textPart.text = searchResults + '\n\n=== USER QUERY ===\n\n' + textPart.text;
          } else {
            uc.unshift({ type: 'text', text: searchResults + '\n\n=== USER QUERY ===\n\n' });
          }
        }
        break;
      }
    }

    const deepseekMessages = provider === 'deepseek'
      ? safeMessages.map((m) => Object.assign({}, m, { content: stripImageParts(m.content) }))
      : safeMessages;

    const collected = [];
    let readable = null;
    let writer;
    if (wantStream) {
      const pair = new TransformStream();
      readable = pair.readable;
      writer = pair.writable.getWriter();
    } else {
      writer = {
        write: async (chunk) => { collected.push(chunk); },
        close: async () => {},
      };
    }
    const encoder = new TextEncoder();

    const streamPromise = (async () => {
      try {
        if (searchEvent) {
          await writer.write(encoder.encode(JSON.stringify(searchEvent) + '\n'));
        }
        switch (provider) {
          case 'openai': {
            const url = PROVIDER_URLS.openai;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'deepinfra': {
            const url = PROVIDER_URLS.deepinfra;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'nvidia': {
            const url = PROVIDER_URLS.nvidia;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'moonshot': {
            const url = PROVIDER_URLS.moonshot;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'gmicloud': {
            const url = PROVIDER_URLS.gmicloud;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'together': {
            const url = PROVIDER_URLS.together;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'deepseek': {
            const url = PROVIDER_URLS.deepseek;
            const reqBody = buildOpenAIRequest(model, deepseekMessages, temp, maxOut, effortTier, agentTools, wantStream);
            if (effortTier) reqBody.thinking = { type: 'enabled' };
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'xai': {
            const url = PROVIDER_URLS.xai;
            // xAI removed live search: `search_parameters` now returns 410 Gone,
            // and the Chat Completions endpoint accepts function tools only, so
            // the built-in `web_search` tool is not available here either. xAI
            // searches through Tavily like the other OpenAI-compatible
            // providers.
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer);
            break;
          }
          case 'openrouter': {
            const url = PROVIDER_URLS.openrouter;
            const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, null, agentTools, wantStream);
            if (effortTier) reqBody.reasoning = { effort: effortTier };
            const nativeSearch = !forceTavily && searchRequested;
            if (nativeSearch) {
              reqBody.tools = (reqBody.tools || []).concat([{ type: 'openrouter:web_search', parameters: { max_results: 5, max_uses: 5 } }]);
            }
            await streamOpenAICompatible(url, apiKey, reqBody, encoder, writer, nativeSearch);
            break;
          }
          case 'anthropic': {
            const effortBudget = ANTHROPIC_EFFORT_BUDGET[effortTier] || null;
            const searchTool = !forceTavily && searchRequested ? anthropicSearchTool(model) : null;
            const reqBody = buildAnthropicRequest(model, safeMessages, temp, maxOut, effortBudget, searchTool, agentTools, wantStream);
            await streamAnthropic(apiKey, reqBody, encoder, writer);
            break;
          }
          case 'google': {
            const effortBudget = GOOGLE_EFFORT_BUDGET[effortTier] || null;
            const reqBody = buildGoogleRequest(model, safeMessages, temp, maxOut, effortBudget, agentTools);
            const useNativeSearch = !forceTavily && searchRequested && model.indexOf('gemini') === 0;
            if (useNativeSearch) {
              if (!reqBody.tools) reqBody.tools = [{ googleSearch: {} }];
              else reqBody.tools.push({ googleSearch: {} });
            }
            await streamGoogle(model, apiKey, reqBody, encoder, writer, useNativeSearch, wantStream);
            break;
          }
          case 'custom': {
            if (!baseURL) {
              await writer.write(encoder.encode(JSON.stringify({ error: { message: 'Missing base URL for custom provider' } }) + '\n'));
              break;
            }
            const customFormat = body.apiFormat === 'anthropic' ? 'anthropic' : 'openai';
            const endpoint = resolveCustomChatURL(baseURL, customFormat);
            if (!isSafeCustomURL(endpoint)) {
              await writer.write(encoder.encode(JSON.stringify({ error: { message: 'Custom base URL must be https and must not point at a private, link-local, or reserved address' } }) + '\n'));
              break;
            }
            if (customFormat === 'anthropic') {
              const effortBudget = ANTHROPIC_EFFORT_BUDGET[effortTier] || null;
              const reqBody = buildAnthropicRequest(model, safeMessages, temp, maxOut, effortBudget, null, agentTools, wantStream);
              await streamAnthropic(apiKey, reqBody, encoder, writer, endpoint, 'manual');
            } else {
              const reqBody = buildOpenAIRequest(model, safeMessages, temp, maxOut, effortTier, agentTools, wantStream);
              await streamOpenAICompatible(endpoint, apiKey, reqBody, encoder, writer, false, 'manual');
            }
            break;
          }
          default:
            await writer.write(encoder.encode(JSON.stringify({ error: { message: `Unknown provider: ${provider}` } }) + '\n'));
        }
      } catch (err) {
        await writer.write(encoder.encode(JSON.stringify({ error: { message: err.message || 'Unexpected error' } }) + '\n'));
      }
      await writer.close();
    })();

    if (wantStream) {
      ctx.waitUntil(streamPromise);
      return streamToNDJSON(readable, auth.corsOrigin);
    }
    await streamPromise;
    const collapsed = collapseNdjson(collected);
    const failed = collapsed.error && !collapsed.content && !(collapsed.tool_calls && collapsed.tool_calls.length);
    return jsonResponse(collapsed, failed ? 502 : 200, auth.corsOrigin);
  },
};
