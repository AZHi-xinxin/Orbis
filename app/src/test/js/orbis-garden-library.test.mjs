import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const source = fs.readFileSync(new URL("../../main/assets/orbis-garden/library.js", import.meta.url), "utf8");
const window = { __ORBIS_LIBRARY_TEST__: true };
vm.runInNewContext(source, { window, TextEncoder, console }, { filename: "library.js" });
const {
  normalizeData,
  mergeLibraryData,
  applyChapterEdit,
  applyAppendChapter,
  applyRenameBook,
  buildCreatedBook,
  chapterParagraphs,
} = window.GardenLibrary.test;

function book(id, title = id) {
  return {
    id,
    title,
    text: "第一段。\n\n第二段。",
    chapters: [{ title: "全文", start: 0, end: 10 }],
    progress: { chapter: 0, offset: 0, updatedAt: 0 },
    font: { size: 18, lineHeight: 1.9 },
    bookmarks: [],
    notes: [{ id: `note_${id}`, chapter: 0, offset: 0, text: "旧笔记", createdAt: 1 }],
    importedAt: 1,
  };
}

const normalized = normalizeData({ version: 1, books: [book("one")] });
assert.equal(normalized.books[0].notes[0].author, "human");
assert.equal(normalized.books[0].notes[0].authorName, "我");

const merged = mergeLibraryData(
  { version: 1, books: [book("one")] },
  { version: 1, books: [book("two")] },
);
assert.equal(merged.added, 1);
assert.deepEqual(JSON.parse(JSON.stringify(merged.data.books.map((item) => item.id))), ["one", "two"]);

const identical = mergeLibraryData(
  { version: 1, books: [book("one")] },
  { version: 1, books: [book("one")] },
);
assert.equal(identical.added, 0);
assert.equal(identical.identical, 1);

const before = JSON.stringify({ version: 1, books: [book("one")] });
assert.throws(() => mergeLibraryData(
  JSON.parse(before),
  { version: 1, books: [book("one", "冲突书名")] },
), /不会被覆盖|没有导入/);
assert.equal(JSON.stringify({ version: 1, books: [book("one")] }), before);

// 1. Editing middle chapter shifts downstream chapters accurately and preserves all annotations/bookmarks
const multiText = "# 第一章\n甲段一。\n\n甲段二。\n# 第二章\n乙段一。\n\n乙段二。\n\n乙段三。\n# 第三章\n丙段一。";
const createdMulti = buildCreatedBook("诗与小说集", multiText, "book_multi", 100);
assert.equal(createdMulti.chapters.length, 3);
createdMulti.notes.push(
  { id: "n_ch0", chapter: 0, offset: 1, text: "第一章批注", createdAt: 10, author: "companion", authorName: "阿止" },
  { id: "n_ch1_p0", chapter: 1, offset: 0, text: "第二章首段批注", createdAt: 11, author: "companion", authorName: "阿止" },
  { id: "n_ch1_p2", chapter: 1, offset: 2, text: "第二章末段批注", createdAt: 12, author: "human", authorName: "我" },
  { id: "n_ch2", chapter: 2, offset: 0, text: "第三章批注", createdAt: 13, author: "companion", authorName: "阿止" },
);
createdMulti.bookmarks.push(
  { id: "m_ch1_p2", chapter: 1, offset: 2, label: "乙段三", createdAt: 14 },
  { id: "m_ch2", chapter: 2, offset: 0, label: "丙段一", createdAt: 15 },
);
createdMulti.progress = { chapter: 1, offset: 2, updatedAt: 16 };

// Append new stanza at end of chapter 1 -> existing offsets stay intact, ch0 & ch2 unchanged
const ch0Before = createdMulti.text.slice(createdMulti.chapters[0].start, createdMulti.chapters[0].end).trim();
const ch2Before = createdMulti.text.slice(createdMulti.chapters[2].start, createdMulti.chapters[2].end).trim();
applyChapterEdit(createdMulti, 1, "第二章（修订）", "乙段一改写。\n\n乙段二。\n\n乙段三。\n\n新增第四段诗。");
assert.equal(createdMulti.chapters[1].title, "第二章（修订）");
assert.deepEqual(Array.from(chapterParagraphs(createdMulti, 1)), ["乙段一改写。", "乙段二。", "乙段三。", "新增第四段诗。"]);
assert.equal(createdMulti.text.slice(createdMulti.chapters[0].start, createdMulti.chapters[0].end).trim(), ch0Before);
assert.equal(createdMulti.text.slice(createdMulti.chapters[2].start, createdMulti.chapters[2].end).trim(), ch2Before);
assert.equal(createdMulti.notes.find((n) => n.id === "n_ch1_p2").offset, 2);
assert.equal(createdMulti.bookmarks.find((m) => m.id === "m_ch1_p2").offset, 2);
normalizeData({ version: 1, books: [createdMulti] });

// Shrink chapter 1 from 4 paragraphs to 1 paragraph -> out-of-range offsets clamp safely without dropping notes
applyChapterEdit(createdMulti, 1, "第二章（精简）", "只保留这一段。");
assert.deepEqual(Array.from(chapterParagraphs(createdMulti, 1)), ["只保留这一段。"]);
assert.equal(createdMulti.notes.length, 4);
assert.equal(createdMulti.notes.find((n) => n.id === "n_ch1_p2").offset, 0);
assert.equal(createdMulti.bookmarks.find((m) => m.id === "m_ch1_p2").offset, 0);
assert.equal(createdMulti.progress.offset, 0);
assert.equal(createdMulti.notes.find((n) => n.id === "n_ch0").offset, 1);
assert.equal(createdMulti.text.slice(createdMulti.chapters[2].start, createdMulti.chapters[2].end).trim(), ch2Before);
normalizeData({ version: 1, books: [createdMulti] });

// 2. Append new chapter preserves prior chapters, offsets, and passes normalizeData
const newChapterIdx = applyAppendChapter(createdMulti, "第四章 · 新诗", "月光落在窗台。\n\n风从旧页吹过。");
assert.equal(newChapterIdx, 3);
assert.equal(createdMulti.chapters.length, 4);
assert.deepEqual(Array.from(chapterParagraphs(createdMulti, 3)), ["月光落在窗台。", "风从旧页吹过。"]);
assert.equal(createdMulti.text.slice(createdMulti.chapters[2].start, createdMulti.chapters[2].end).trim(), ch2Before);
normalizeData({ version: 1, books: [createdMulti] });

// 3. Rename book strips control chars and rejects blank titles
applyRenameBook(createdMulti, "  月桂诗集\n第一卷  ");
assert.equal(createdMulti.title, "月桂诗集 第一卷");
assert.throws(() => applyRenameBook(createdMulti, "   "), /书名不能为空/);
assert.throws(() => applyChapterEdit(createdMulti, 0, "第一章", "   "), /正文不能为空/);
assert.throws(() => applyChapterEdit(createdMulti, 0, "   ", "有效正文"), /章节标题不能为空/);
assert.throws(() => buildCreatedBook("测试", "包含\u0000空字符"), /空字符/);

// Verify exact allowed keys match Kotlin ParsedReadingLibrary schema
const finalNormalized = normalizeData({ version: 1, books: [createdMulti] });
const allowedKeys = ["id", "title", "text", "chapters", "progress", "font", "bookmarks", "notes", "importedAt"].sort();
assert.deepEqual(Object.keys(finalNormalized.books[0]).sort(), allowedKeys);

console.log("orbis garden library merge & edit tests: ok");
