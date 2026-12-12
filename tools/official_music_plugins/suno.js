'use strict';
const ENDPOINT = 'https://api.suno.com/mcp';
function object(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
function run(name, args, api) {
  let called = false;
  try {
    if (!object(args)) return {ok: false, error: 'suno_arguments_invalid', outcome: 'not_completed'};
    if (name === 'connection') {
      const action = args.action === undefined ? 'status' : args.action;
      if (['status', 'connect', 'tools', 'disconnect'].indexOf(action) < 0)
        return {ok: false, error: 'suno_action_invalid', outcome: 'not_completed'};
      return {ok: true, data: api.host('mcp.connection', {action, url: ENDPOINT})};
    }
    if (name === 'call') {
      if (typeof args.name !== 'string' || !args.name.trim() || args.name.length > 200 || !object(args.arguments))
        return {ok: false, error: 'suno_arguments_invalid', outcome: 'not_completed'};
      called = true;
      const value = api.host('mcp.call', {name: args.name, arguments: args.arguments});
      return {ok: true, data: value};
    }
    return {ok: false, error: 'suno_tool_invalid', outcome: 'not_completed'};
  } catch (_) {
    // An interrupted create could already have reached Suno. The user/hub queries, never replays it.
    return {ok: false, error: 'suno_operation_failed', outcome: called ? 'unknown' : 'not_completed'};
  }
}
module.exports = {run};
