'use strict';
// All service I/O is delegated to the scoped Orbis broker. No HTTP retry or polling.
const BASE = 'https://arpeggi.io/api/kits/v1/';
function bad(code) { throw new Error(code); }
function object(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
function identifier(value) {
  const text = typeof value === 'number' && Number.isSafeInteger(value) ? String(value) : value;
  if (typeof text !== 'string' || !/^[1-9][0-9]{0,18}$/.test(text) ||
      (text.length === 19 && text > '9223372036854775807')) bad('kits_id_invalid');
  return text;
}
function route(action) {
  if (action === 'convert') return 'voice-conversions';
  if (action === 'separate') return 'vocal-separations';
  bad('kits_action_invalid');
}
function key(api) {
  const value = api.secrets.get('kits-key');
  if (typeof value !== 'string' || !value.trim()) bad('kits_key_missing');
  return value.trim();
}
function decode(response, mutating) {
  if (!object(response) || !Number.isInteger(response.status)) bad('kits_response_invalid');
  if (response.status < 200 || response.status >= 300) return {
    ok: false, error: 'kits_http_error', http_status: response.status,
    outcome: mutating && response.status >= 500 ? 'unknown' : 'not_completed'
  };
  let value;
  try { value = JSON.parse(response.body); } catch (_) { bad('kits_response_invalid'); }
  if (!object(value)) bad('kits_response_invalid');
  return {ok: true, data: value};
}
function run(name, args, api) {
  let submitted = false;
  try {
    if (!object(args)) bad('kits_arguments_invalid');
    if (name === 'connection') return {ok: true, data: {has_key: Boolean(api.secrets.get('kits-key'))}};
    if (name === 'configure') {
      if (typeof args.token !== 'string' || args.token.length > 4096) bad('kits_token_invalid');
      const token = args.token.trim();
      if (/[\r\n\x00]/.test(token)) bad('kits_token_invalid');
      if (token) api.secrets.set('kits-key', token); else api.secrets.remove('kits-key');
      return {ok: true, data: {has_key: Boolean(api.secrets.get('kits-key'))}};
    }
    const headers = {Authorization: 'Bearer ' + key(api)};
    if (name === 'voices') {
      if (args.myModels !== undefined && typeof args.myModels !== 'boolean') bad('kits_arguments_invalid');
      const voices = [], seen = Object.create(null);
      const mine = args.myModels === undefined ? true : args.myModels;
      for (let page = 1; page <= 100; page++) {
        const result = decode(api.host('network.request', {method: 'GET', headers,
          url: BASE + 'voice-models?order=asc&page=' + page + '&perPage=10&myModels=' + mine}), false);
        if (!result.ok) return result;
        const value = result.data, meta = value.meta;
        if (!Array.isArray(value.data) || !object(meta) || !Number.isInteger(meta.currentPage) ||
            !Number.isInteger(meta.lastPage) || meta.currentPage !== page || meta.lastPage < page) bad('kits_pagination_invalid');
        for (const item of value.data) {
          if (!object(item) || typeof item.title !== 'string') bad('kits_voice_invalid');
          const id = identifier(item.id);
          if (!seen[id]) { seen[id] = true; voices.push({id, title: item.title.slice(0, 200), isUsable: item.isUsable === true}); }
        }
        // Refuse an oversized list as a whole; never silently return an incomplete catalog.
        if (JSON.stringify(voices).length > 90000) bad('kits_voice_list_too_large');
        if (meta.currentPage === meta.lastPage) return {ok: true, data: {voices}};
      }
      bad('kits_voice_list_too_large');
    }
    const path = route(args.action);
    if (name === 'query') return decode(api.host('network.request', {
      method: 'GET', url: BASE + path + '/' + identifier(args.id), headers
    }), false);
    if (name === 'create') {
      const file = args.name;
      if (typeof file !== 'string' || !file || file.length > 180 || file === '.' || file === '..' ||
          /[\/\\\x00-\x1f\x7f]/.test(file)) bad('kits_file_invalid');
      const ext = file.split('.').pop().toLowerCase();
      const supported = args.action === 'convert' ? ['wav', 'mp3', 'flac'] : ['wav', 'webm', 'mp3', 'flac'];
      if (supported.indexOf(ext) < 0) bad('kits_file_type_invalid');
      const voiceId = args.action === 'convert' ? identifier(args.voiceId) : null;
      const stat = api.files.stat(file), limit = (args.action === 'convert' ? 100 : 50) * 1024 * 1024;
      if (!object(stat) || !Number.isSafeInteger(stat.bytes) || stat.bytes < 1 || stat.bytes > limit) bad('kits_file_size_invalid');
      submitted = true;
      return decode(api.host('network.upload', {url: BASE + path, method: 'POST', name: file,
        mime: ext === 'mp3' ? 'audio/mpeg' : 'audio/' + ext, multipart: true,
        field: args.action === 'convert' ? 'soundFile' : 'inputFile',
        fields: voiceId === null ? {} : {voiceModelId: voiceId}, headers}), true);
    }
    bad('kits_tool_invalid');
  } catch (error) {
    // Do not echo request headers, tokens, response bodies, or arbitrary bridge exception text.
    const code = /^kits_[a-z_]+$/.test(String(error && error.message)) ? error.message : 'kits_operation_failed';
    return {ok: false, error: code, outcome: submitted ? 'unknown' : 'not_completed'};
  }
}
module.exports = {run};
