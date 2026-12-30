import { Server } from '@modelcontextprotocol/server';
import { Client, StreamableHTTPClientTransport } from '@modelcontextprotocol/client';
import desktopPackage from '../package.json' with { type: 'json' };
import { recoveryFailure } from './setup.js';

const EMPTY = { type: 'object', properties: {}, additionalProperties: false };
const READ_ONLY = { readOnlyHint: true, destructiveHint: false, openWorldHint: false };
export const LOCAL_TOOLS = [
  {
    name: 'scanner_check_prerequisites',
    description: 'Read-only local Docker/prerequisite and existing scanner ownership check. Use to diagnose readiness before offering recovery. Does not install software, change Docker context or start containers.',
    inputSchema: EMPTY, annotations: READ_ONLY,
  },
  {
    name: 'scanner_setup',
    description: 'Only after the user explicitly approves the specific local installation or resume action, pass confirm=true. A scan request or failed preflight is not approval. Installs a new scanner, reuses a healthy scanner or resumes a known unchanged installation; never automatically restarts unhealthy/customized installations, rotates keys or changes other clients.',
    inputSchema: { type: 'object', properties: { confirm: { type: 'boolean', const: true, description: 'User explicitly requested and approved local scanner setup.' } }, required: ['confirm'], additionalProperties: false },
    annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: false, openWorldHint: true },
  },
  {
    name: 'scanner_check_readiness',
    description: 'Run the bundled doctor against the local installation. Does not start containers or invoke scanner tools. Report failures before continuing.',
    inputSchema: EMPTY, annotations: READ_ONLY,
  },
];
const STATUS = {
  name: 'zap_passive_scan_status',
  description: 'Read the existing scanner passive-analysis status. Does not start a scan. For connection verification call this once with empty arguments, then stop.',
  inputSchema: EMPTY, annotations: READ_ONLY,
};
export const PROTOCOL_INSTRUCTIONS = `MCP ZAP Connect provides local scanner setup tools even when the scanner is offline.
For setup: check prerequisites, explain required changes, and call scanner_setup with confirm=true only after an explicit user setup request and approval. Installing this extension is not a setup request.
Reuse healthy existing installations and preserve credentials, restrictions and all Codex/Cursor settings. Missing Docker or OS permissions require user interaction; do not claim they were installed.
For a scanner health check, call zap_passive_scan_status once with {} and stop. Do not call setup, crawl, scan, passive-wait or report tools.
For an existing crawl or active scan, use zap_operation_status with its original operationId. Only use zap_operation_stop if the user asks to stop the operation. Check that same ID for the final outcome.
Before any new job, verify both operation tools are listed. If either is missing, stop and check client and server versions.
Before starting any crawl, scan, import, automation or other mutating workflow, require current local readiness and a successful harmless native status call. The bridge checks the current Docker context, ownership and credentials again before every forwarded request; an old connection is not readiness evidence.
If readiness fails, stop the requested workflow and explain the returned recovery code and next action. Never launch Docker, change context or startup settings, start/recreate containers, reinstall, rotate keys or repair any client settings without the user explicitly approving that specific action. A scan request does not approve setup or recovery; declining leaves everything unchanged.
After approved recovery, refresh tools and recheck authenticated readiness and native status before the original requested workflow. Preserve the original target, scope and limits; do not invent a target or broaden scope.
Never automatically retry or replay a failed or timed-out workflow call: it may already have started. Inspect read-only status and ask the user before any new attempt.
A doctor result is readiness evidence; a successful native tool call proves this connection. Scanning requires a separate user request with target and scope.`;

// These operations only inspect already-existing work. Unknown tools fail
// closed into the full readiness gate, even if they have no MCP annotations.
const READ_ONLY_TOOLS = new Set([
  'zap_passive_scan_status', 'zap_operation_status',
  'zap_findings_summary', 'zap_findings_details', 'zap_findings_diff',
  'zap_report_read', 'zap_report_read_chunk',
  'zap_scan_policies_list', 'zap_scan_policy_view',
  'zap_scan_history_list', 'zap_scan_history_get',
]);

function nativeStatusSucceeded(reply) {
  if (!reply || reply.isError || reply.structuredContent?.ok === false) return false;
  let status = reply.content?.filter((entry) => entry.type === 'text').map((entry) => entry.text).join('\n') ?? '';
  try {
    // Scanner releases may wrap the native text in one JSON string layer.
    const decoded = JSON.parse(status);
    if (typeof decoded !== 'string') return false;
    status = decoded;
  } catch { /* Plain native status text is also supported. */ }
  return /^Passive scan status:\s*\r?\nCompleted: (yes|no)\s*\r?\nRecords remaining: \d+\s*\r?\nActive tasks: (\d+|unknown)\s*\r?\nScan only in scope: (true|false)(\s|$)/.test(status);
}

const result = (value) => ({ content: [{ type: 'text', text: JSON.stringify(value) }], ...(value.ok === false ? { isError: true } : {}) });
const failure = (code) => result(recoveryFailure(code));
const connectionCode = (error) => [401, 403].includes(error?.status ?? error?.code) ? 'AUTHENTICATION_FAILED' : 'SCANNER_CONNECTION_FAILED';
function requireEmpty(args) {
  if (!args || typeof args !== 'object' || Array.isArray(args) || Object.keys(args).length) throw new Error('Expected empty arguments.');
}

export async function connectScanner({ url, apiKey }, onToolsChanged) {
  const client = new Client({ name: 'mcp-zap-connect-desktop', version: desktopPackage.version }, {
    // Probe the scanner over HTTP, falling back to initialize for older servers.
    versionNegotiation: { mode: 'auto' },
    inputRequired: { autoFulfill: false },
    listChanged: { tools: { autoRefresh: false, onChanged: () => onToolsChanged?.() } },
  });
  // Credentials remain inside this process, never in argv or diagnostic output.
  const transport = new StreamableHTTPClientTransport(new URL(url), {
    requestInit: { headers: { 'X-API-Key': apiKey }, redirect: 'error' },
  });
  try {
    await client.connect(transport, { timeout: 15000 });
    return client;
  } catch (error) {
    await client.close().catch(() => {});
    const safe = new Error('Scanner connection failed. Check local readiness and authentication.');
    safe.code = connectionCode(error);
    throw safe;
  }
}

export function createDesktopServer({ controller, connect = connectScanner }) {
  const server = new Server({ name: 'mcp-zap-connect', version: desktopPackage.version }, {
    capabilities: { tools: { listChanged: true }, prompts: {} }, instructions: PROTOCOL_INSTRUCTIONS,
  });
  let upstream;
  async function disconnect(previous) {
    // A late failure must never tear down a replacement connection.
    if (!previous || upstream !== previous) return;
    upstream = undefined;
    await previous.client.then((client) => client.close()).catch(() => {});
  }

  function clientFor(connection) {
    const identity = JSON.stringify([connection.url, connection.apiKey, connection.identity]);
    if (upstream?.identity === identity) return upstream;
    if (upstream) void disconnect(upstream);
    const current = { identity };
    const notify = () => void server.sendToolListChanged().catch(() => {});
    current.client = connect(connection, () => {
      if (upstream !== current) return;
      // Invalidate now, then recheck ownership before the next fetch.
      current.catalog = undefined;
      notify();
    }).then((client) => {
      client.onclose = () => {
        if (upstream !== current) return;
        upstream = undefined;
        notify();
      };
      return client;
    }).catch((error) => {
      if (upstream === current) upstream = undefined;
      throw error;
    });
    upstream = current;
    return current;
  }

  async function protocolFor(connection) {
    const client = await clientFor(connection).client;
    return client.getNegotiatedProtocolVersion();
  }

  async function discover(client) {
    // The SDK collects every page. Always bypass any previously cached list.
    try {
      const { tools } = await client.listTools({}, { timeout: 10000, cacheMode: 'refresh' });
      return tools.filter((tool) => !LOCAL_TOOLS.some((local) => local.name === tool.name));
    } catch {
      throw Object.assign(new Error('Scanner tool discovery failed.'), { code: 'TOOL_DISCOVERY_FAILED' });
    }
  }

  async function scanner(refreshExisting = false) {
    // Never trust cached Docker ownership, context, health or credentials.
    let current = upstream;
    try {
      current = clientFor(await controller.connection());
      const client = await current.client;
      if (upstream !== current) throw new Error('Scanner connection changed.');
      if (!current.catalog || (refreshExisting && !current.catalog.pending)) {
        const next = { pending: true };
        next.tools = discover(client).finally(() => { next.pending = false; });
        current.catalog = next;
      }
      const catalog = current.catalog;
      const tools = await catalog.tools;
      // A late response from a replaced connection or invalidated list is unusable.
      return { client, tools: upstream === current && current.catalog === catalog ? tools : [], current };
    } catch (error) {
      await disconnect(current);
      throw error;
    }
  }
  server.setRequestHandler('tools/list', async () => {
    let remoteTools = [];
    try { remoteTools = (await scanner(true)).tools; } catch { /* Local setup tools remain available offline. */ }
    return { tools: [...LOCAL_TOOLS, ...remoteTools, ...(!remoteTools.some((t) => t.name === STATUS.name) ? [STATUS] : [])] };
  });
  async function withProgress({ mcpReq }, message, operation) {
    const progressToken = mcpReq._meta?.progressToken;
    let progress = 0;
    const notify = () => {
      if (progressToken !== undefined) void mcpReq.notify({
        method: 'notifications/progress', params: { progressToken, progress: progress++, message },
      }).catch(() => {});
    };
    notify();
    const timer = progressToken === undefined ? undefined : setInterval(notify, 5000);
    try { return await operation(); } finally { clearInterval(timer); }
  }
  server.setRequestHandler('tools/call', async (request, ctx) => {
    const { name, arguments: args = {} } = request.params;
    let dispatched = false;
    let active;
    try {
      if (name === 'scanner_check_prerequisites') {
        requireEmpty(args);
        return result(await withProgress(ctx, 'Checking local Docker requirements and existing scanner ownership.', () => controller.prerequisites()));
      }
      if (name === 'scanner_check_readiness') {
        requireEmpty(args);
        return result(await withProgress(ctx, 'Checking authenticated local scanner readiness.', () => controller.doctor(protocolFor)));
      }
      if (name === 'scanner_setup') {
        if (!args || typeof args !== 'object' || Array.isArray(args) || args.confirm !== true || Object.keys(args).some((key) => key !== 'confirm')) return failure('CONFIRMATION_REQUIRED');
        const outcome = await withProgress(ctx, 'Local scanner setup is in progress; existing data is retained.', () => controller.setup({ confirm: true }, protocolFor));
        if (outcome.ok) {
          await disconnect(upstream);
          try { await scanner(); } catch { /* Readiness remains explicit if reconnect fails. */ }
          await server.sendToolListChanged().catch(() => {});
        }
        return result(outcome);
      }
      if (name === STATUS.name) requireEmpty(args);
      active = await scanner();
      const { client, tools } = active;
      let definition = tools.find((tool) => tool.name === name);
      if (!definition) return failure('UNKNOWN_TOOL');
      if (!READ_ONLY_TOOLS.has(name)) {
        const readiness = await withProgress(ctx, 'Checking current authenticated readiness before the requested workflow.', () => controller.doctor(protocolFor));
        if (!readiness?.ok || readiness.readinessVerified !== true) {
          await disconnect(active.current);
          return failure(readiness?.code ?? 'DOCTOR_FAILED');
        }
        // Re-read identity after the doctor, then refresh discovery. Setup or a
        // user change may have replaced the container/credential in between.
        const authenticated = await scanner(true);
        if (authenticated.client !== client) return failure('SCANNER_CONNECTION_FAILED');
        const statusTool = authenticated.tools.find((tool) => tool.name === STATUS.name);
        if (!statusTool) return failure('NATIVE_STATUS_FAILED');
        let status;
        try { status = await client.callTool({ name: STATUS.name, arguments: {} }, { timeout: 60000, toolDefinition: statusTool }); }
        catch { await disconnect(active.current); return failure('NATIVE_STATUS_FAILED'); }
        if (!nativeStatusSucceeded(status)) { await disconnect(active.current); return failure('NATIVE_STATUS_FAILED'); }
        // If the user changed the local installation during the status call,
        // stop rather than sending a workflow to a different scanner.
        const verified = await scanner();
        if (verified.client !== client) return failure('SCANNER_CONNECTION_FAILED');
        // Discovery can change between the doctor check and this call during an upgrade.
        if ((name === 'zap_crawl_start' || name === 'zap_attack_start') &&
            !['zap_operation_status', 'zap_operation_stop'].every((required) =>
              verified.tools.some((tool) => tool.name === required))) {
          return failure('UNKNOWN_TOOL');
        }
        definition = verified.tools.find((tool) => tool.name === name);
        if (!definition) return failure('UNKNOWN_TOOL');
      }
      // Supplying the verified definition prevents the SDK from retrying a header mismatch.
      dispatched = true;
      const reply = await client.callTool({ name, arguments: args }, { timeout: 60000, toolDefinition: definition });
      if (reply.isError) { await disconnect(active.current); return failure(name === STATUS.name ? 'NATIVE_STATUS_FAILED' : 'TOOL_CALL_FAILED'); }
      return reply;
    } catch (error) {
      await disconnect(active?.current);
      const code = dispatched ? 'TOOL_CALL_FAILED' : error?.message === 'Expected empty arguments.' ? 'INVALID_ARGUMENTS' : error?.code;
      return failure(code ?? 'SCANNER_CONNECTION_FAILED');
    }
  });
  server.setRequestHandler('prompts/list', async () => ({ prompts: [{ name: 'setup-local-scanner', description: 'Guide local scanner setup while preserving existing installations and other clients.' }] }));
  server.setRequestHandler('prompts/get', async (request) => {
    if (request.params.name !== 'setup-local-scanner') throw new Error('Unknown prompt.');
    const text = [
      'Set up or reconnect my local MCP ZAP scanner. Check prerequisites first, reuse an existing healthy installation and preserve all other client settings.',
      'Explain any required changes and wait for my approval before setup.',
      'If setup returns SCANNER_STARTED, report success and stop. Setup has already checked the connection.',
      'If setup returns SCANNER_REUSED, call zap_passive_scan_status once and stop. If setup fails, report the error and stop.',
      'Do not run a scan.',
    ].join(' ');
    return { description: 'Local scanner setup', messages: [{ role: 'user', content: { type: 'text', text } }] };
  });
  server.onerror = () => { /* Do not log transport exceptions containing private headers. */ };
  return { server, close: async () => { await disconnect(upstream); await server.close(); } };
}
