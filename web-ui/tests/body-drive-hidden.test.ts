import test from 'node:test';
import assert from 'node:assert/strict';
import { convertMessageToMarkdown } from '../app/lib/export-markdown';
import type { MessageDto } from '../app/types';
test('hidden body reminder cannot be copied or exported as human conversation', () => {
 const message={id:'synthetic',role:'USER',parts:[{type:'text',text:'PRIVATE_DRIVE_SECRET'}],orbisHidden:true} as MessageDto;
 assert.equal(convertMessageToMarkdown(message,true),'');
 assert.equal(convertMessageToMarkdown({...message,orbisHidden:false},true),'PRIVATE_DRIVE_SECRET');
});
