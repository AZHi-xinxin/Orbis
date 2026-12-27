package me.rerere.rikkahub.data.orbis

/** Source-only starting point. Merely reading this object never installs or launches a game. */
internal object OrbisMiniGameTemplates {
    const val ID = "tic-tac-toe-responsive-v1"

    val usage = """
        自包含单文件 HTML/JS 井字棋起手模板；默认只返回源码，不自动安装。
        可保留桥接与自适应布局后改写玩法，再将完整 html 交给 orbis_games_install。
        人类执 X；O 是本地简易程序，不是 AI 模型实时下棋。胜负以人类 X 为视角，move_count 统计双方实际落子总数。
        页面顶部对齐、正常文档流可滚动；棋盘按真实 innerWidth/innerHeight 扣除自身标题、说明和按钮高度，监听 resize。
        矮窗/大字体下先保留标题和可读控件，放不下时纵向滚动，不用固定 100vh 整页居中或裁掉顶部。
        进度：先读取 JSON.parse(OrbisGame.loadState()) 的 ok/revision/state；state=null 才初始化新局。
        每回合调用 OrbisGame.saveState(JSON.stringify({revision:上次回执版本,state:完整可恢复JSON对象}))；ok=true 后记下新 revision。
        state 最多 64KiB、嵌套最多32层，只属于这局游戏。保存失败先停住并提示重试，不能假装已经存档；源码改版后不套用旧进度。
        终局只调用 OrbisGame.finish(JSON.stringify({result:'win'|'loss'|'draw',move_count:整数}))；返回 JSON 的 ok===true 才确认保存。
        失败不宣称成功，只允许重试同一终局结果；不在同一个宿主 session 清空棋盘写第二局。
        想重开时关闭当前游戏，回游戏库重新打开，由宿主建立新 session。无外联、CDN、storage 或其他原生权限。
        可选 AI 同局通道（默认关闭，需人类在游戏页手动开启「AI 同局」，每局最多 30 次）：
        用 JSON.parse(OrbisGame.coPlayStatus()) 查 {enabled,calls_used,max_calls,busy}；轮到 AI 时调用 OrbisGame.requestAiTurn(JSON.stringify({request_id:'t1',state_summary:'盘面摘要',legal_actions:['a','b'],prompt:'可选短提示'}))，并监听 window.addEventListener('orbis:ai-turn', e => { /* e.detail: {ok,request_id,action,comment} */ }) 与 'orbis:ai-action'（聊天侧 orbis_games_coplay 推送）。
        可选独立 DM / 主持人通道（剧情/跑团/解谜游戏推荐；默认关闭，复用独立 DM API，每局最多 20 次、冷却 3 秒，与 AI 同局玩家身份互不串台）：
        用 JSON.parse(OrbisGame.dmStatus()) 查 {enabled,configured,calls_used,max_calls,busy,cooldown_ms}；调用 OrbisGame.requestDm(JSON.stringify({request_id:'d1',system_prompt:'规则摘要',scene_state:'当前状态',player_input:'玩家行动',response_format:'text'}))，监听 window.addEventListener('orbis:dm-turn', e => { /* e.detail: {ok,request_id,narrative,data?,error?} */ })。
        面对面对弈桌台主题接口（推荐用于精致桌游/卡牌/棋盘画风，与 Orbis 暖木/奶油/暗夜桌布无缝融合）：
        宿主自动向 :root 注入 CSS 变量 --orbis-table-bg / --orbis-surface / --orbis-card / --orbis-accent / --orbis-ink / --orbis-muted / --orbis-border，并设置 html[data-orbis-table-theme] 与 window 'orbis:theme-change' 事件，也可用 JSON.parse(OrbisGame.theme()) 主动读取。
        建议在 html[data-orbis-table-theme] 下将 body 背景设为 transparent（让宿主暖木/奶油桌台透出）、用柔和圆角卡片与精致内联 SVG 棋子/卡牌、并省去重复的大标题栏，把主空间留给棋盘与动效。
    """.trimIndent()

    val html = """
        <!doctype html>
        <html lang="zh-CN">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>井字棋 · 本地程序对手</title>
        <style>
          :root { color-scheme: light dark; --gap: 10px; }
          * { box-sizing: border-box; }
          html { margin: 0; padding: 0; overflow-y: auto; }
          body { margin: 0; padding: 12px; font: 15px/1.45 system-ui,sans-serif;
            color: var(--orbis-ink, #3b2d22); background: var(--orbis-table-bg, #faf6ed); overflow-wrap: anywhere; }
          html[data-orbis-table-theme] body { background: transparent; }
          main { width: 100%; max-width: 34rem; margin: 0 auto; display: flex;
            flex-direction: column; align-items: center; gap: var(--gap); }
          header,footer { width: 100%; min-width: 0; }
          h1 { font-size: 1.15rem; line-height: 1.25; margin: 0 0 4px; }
          p { margin: 4px 0; }
          .muted { color: var(--orbis-muted, #6f6158); font-size: .86rem; }
          #game-status { font-weight: 650; color: var(--orbis-ink, #3b2d22); }
          #game-board { display: grid; grid-template-columns: repeat(3,minmax(0,1fr));
            grid-template-rows: repeat(3,minmax(0,1fr)); gap: 8px; padding: 10px;
            border-radius: 20px; background: var(--orbis-surface, rgba(255,253,248,0.88));
            border: 1px solid var(--orbis-border, #d8c6b0);
            box-shadow: 0 8px 22px rgba(72,48,26,0.10);
            width: min(100%,340px); aspect-ratio: 1; flex: none; }
          button { font: inherit; color: inherit; touch-action: manipulation;
            border: 1px solid var(--orbis-border, #d4c2ae); background: var(--orbis-card, #fffdf9); border-radius: 14px;
            box-shadow: 0 2px 6px rgba(72,48,26,0.06);
            cursor: pointer; white-space: normal; overflow-wrap: anywhere; transition: transform .12s ease; }
          button:active:not(:disabled) { transform: scale(0.96); }
          .cell { min-width: 0; min-height: 0; padding: 0;
            font: 700 var(--mark-size,36px)/1 system-ui,sans-serif; }
          .cell[data-mark="X"] { color: var(--orbis-accent, #8c5c42); }
          .cell[data-mark="O"] { color: #6979a8; }
          .cell:disabled { cursor: default; opacity: 1; }
          button:focus-visible { outline: 3px solid var(--orbis-accent, #8b74ad); outline-offset: 2px; }
          #game-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 6px; }
          #game-actions button { min-height: 40px; padding: 6px 12px; max-width: 100%; }
          [hidden] { display: none !important; }
          #result-receipt { font-size: .86rem; }
          @media (prefers-color-scheme: dark) {
            body { color: var(--orbis-ink, #eee8f5); background: var(--orbis-table-bg, #242235); }
            .muted { color: var(--orbis-muted, #c0b7cf); }
            button { background: var(--orbis-card, #343045); border-color: var(--orbis-border, #736481); }
            .cell[data-mark="X"] { color: var(--orbis-accent, #dfc6f4); }
            .cell[data-mark="O"] { color: #f0d986; }
          }
        </style>
        </head>
        <body>
        <main id="game-root">
          <header id="game-header">
            <h1 id="game-title">井字棋</h1>
            <p class="muted">你执 X；O 是本地简易程序，不是 AI 模型实时对战。</p>
            <p id="game-status" role="status" aria-live="polite">轮到你：选一个空格落 X。</p>
          </header>
          <div id="game-board" role="group" aria-label="井字棋棋盘"></div>
          <footer id="game-footer">
            <p class="muted">横、竖或斜线连成三个即获胜。小窗口放不下时可以向下滑动。</p>
            <p id="result-receipt" role="status" aria-live="polite" data-saved="false">本局尚未结束，暂未提交战绩。</p>
            <div id="game-actions">
              <button id="retry-state" type="button" hidden>重试保存进度</button>
              <button id="retry-result" type="button" hidden>重试保存本局结果</button>
              <button id="replay-guide" type="button">如何再来一局</button>
            </div>
            <p id="replay-note" class="muted" hidden>先关闭当前游戏，回游戏库重新打开，宿主才会建立新的一局。本页面不会清空或改写当前战绩。</p>
          </footer>
        </main>
        <script>
        (function () {
          'use strict';
          const board = Array(9).fill('');
          const lines = [[0,1,2],[3,4,5],[6,7,8],[0,3,6],[1,4,7],[2,5,8],[0,4,8],[2,4,6]];
          const boardElement = document.getElementById('game-board');
          const statusElement = document.getElementById('game-status');
          const receiptElement = document.getElementById('result-receipt');
          const retryButton = document.getElementById('retry-result');
          const buttons = [];
          let moves = 0, terminal = null, saved = false, submitting = false;
          let revision = 0, checkpointEnabled = false, storageReady = true;
          const retryStateButton = document.getElementById('retry-state');
          function saveProgress() {
            if (!checkpointEnabled) return true;
            try {
              const receipt = JSON.parse(OrbisGame.saveState(JSON.stringify({revision: revision,
                state: {version: 1, board: board, moves: moves}})));
              if (!receipt || receipt.ok !== true) throw new Error('not_saved');
              revision = receipt.revision; storageReady = true; retryStateButton.hidden = true;
              return true;
            } catch (_) {
              storageReady = false;
              receiptElement.textContent = '本步进度尚未确认保存，已暂停落子。请重试保存，再继续。';
              retryStateButton.hidden = false; paint(); scheduleFit(); return false;
            }
          }
          function restoreProgress() {
            if (!window.OrbisGame || typeof OrbisGame.loadState !== 'function') return;
            try {
              const receipt = JSON.parse(OrbisGame.loadState());
              if (receipt && receipt.error === 'checkpoint_not_supported') return;
              if (!receipt || receipt.ok !== true) throw new Error('load_failed');
              checkpointEnabled = true; revision = receipt.revision;
              if (receipt.state !== null) {
                const state = receipt.state;
                if (state.version !== 1 || !Array.isArray(state.board) || state.board.length !== 9 ||
                    state.board.some(function(v){return !['','X','O'].includes(v);}) ||
                    !Number.isInteger(state.moves) || state.moves !== state.board.filter(Boolean).length)
                  throw new Error('invalid_checkpoint');
                state.board.forEach(function(mark,index){board[index]=mark;}); moves=state.moves;
                receiptElement.textContent = '已恢复同一局 · 双方共 ' + moves + ' 手。';
              } else saveProgress();
            } catch (_) {
              storageReady = false;
              statusElement.textContent = '旧进度未能读取，已保留原记录。请返回游戏库重新读取，不会用空棋盘覆盖旧局。';
            }
          }

          // Content is top-aligned. When readable/tappable content needs more room,
          // grow the document and scroll instead of centering it above the viewport.
          let fitPending = false;
          function scheduleFit() {
            if (fitPending) return;
            fitPending = true;
            requestAnimationFrame(function () { fitPending = false; fitBoard(); });
          }
          function fitBoard() {
            const root = document.getElementById('game-root');
            const header = document.getElementById('game-header');
            const footer = document.getElementById('game-footer');
            const style = getComputedStyle(document.body);
            const rootStyle = getComputedStyle(root);
            const gap = parseFloat(rootStyle.rowGap) || 12;
            const paddingX = (parseFloat(style.paddingLeft)||0) + (parseFloat(style.paddingRight)||0);
            const paddingY = (parseFloat(style.paddingTop)||0) + (parseFloat(style.paddingBottom)||0);
            const viewportWidth = Math.max(1, window.innerWidth);
            const viewportHeight = Math.max(1, window.innerHeight);
            const visibleHeight = window.visualViewport ? Math.min(viewportHeight, window.visualViewport.height) : viewportHeight;
            const widthBudget = Math.max(1, Math.min(root.clientWidth, viewportWidth - paddingX));
            const heightBudget = visibleHeight - paddingY - header.getBoundingClientRect().height - footer.getBoundingClientRect().height - 2 * gap;
            // 44px cells + gaps when width permits. Height shortage becomes scroll.
            const readableMinimum = Math.min(widthBudget, 144);
            const size = Math.floor(Math.max(1, Math.min(widthBudget, 360, Math.max(readableMinimum, heightBudget))));
            boardElement.style.width = size + 'px';
            boardElement.style.height = size + 'px';
            boardElement.style.setProperty('--mark-size', Math.max(16, Math.floor(size / 7)) + 'px');
          }

          function paint() {
            buttons.forEach(function (button, index) {
              button.textContent = board[index] || '·';
              button.dataset.mark = board[index];
              button.disabled = !storageReady || !!terminal || board[index] !== '';
              button.setAttribute('aria-label', '第 ' + (index + 1) + ' 格，' + (board[index] || '空格，落 X'));
            });
          }
          function winner(mark) { return lines.some(function (line) { return line.every(function (i) { return board[i] === mark; }); }); }
          function completingMove(mark) {
            for (let i = 0; i < 9; i++) {
              if (board[i]) continue;
              board[i] = mark;
              const wins = winner(mark);
              board[i] = '';
              if (wins) return i;
            }
            return -1;
          }
          // Deterministic, local rules: win, block, center, corner, remaining cell.
          // This is intentionally not a remote model call.
          function chooseLocalMove() {
            let choice = completingMove('O');
            if (choice < 0) choice = completingMove('X');
            if (choice >= 0) return choice;
            return [4,0,2,6,8,1,3,5,7].find(function (i) { return board[i] === ''; });
          }
          function submitResult() {
            if (!terminal || saved || submitting) return;
            submitting = true;
            retryButton.disabled = true;
            receiptElement.textContent = '正在保存本局结果…';
            try {
              if (!window.OrbisGame || typeof window.OrbisGame.finish !== 'function') throw new Error('bridge_unavailable');
              const receipt = JSON.parse(window.OrbisGame.finish(JSON.stringify(terminal)));
              if (!receipt || receipt.ok !== true) throw new Error('not_saved');
              saved = true;
              receiptElement.dataset.saved = 'true';
              receiptElement.textContent = '本局结果已保存（双方共 ' + terminal.move_count + ' 手）。';
              retryButton.hidden = true;
            } catch (_) {
              receiptElement.dataset.saved = 'false';
              receiptElement.textContent = '本局已结束，但尚未确认保存。可重试同一结果；不会开启新的一局。';
              retryButton.hidden = false;
            } finally {
              submitting = false;
              retryButton.disabled = false;
              scheduleFit();
            }
          }
          function finishIfNeeded() {
            let result = null;
            if (winner('X')) result = 'win';
            else if (winner('O')) result = 'loss';
            else if (moves === 9) result = 'draw';
            if (!result) return false;
            terminal = Object.freeze({result: result, move_count: moves});
            statusElement.textContent = result === 'win' ? '你赢了！X 连成三个。' : result === 'loss' ? '本地程序赢了，O 连成三个。' : '和棋，棋盘已满。';
            receiptElement.dataset.result = result;
            receiptElement.dataset.moveCount = String(moves);
            if (saveProgress()) submitResult();
            paint();
            return true;
          }
          function humanMove(index) {
            if (!storageReady || terminal || board[index]) return;
            board[index] = 'X'; moves++;
            if (finishIfNeeded()) return;
            const localMove = chooseLocalMove();
            if (localMove !== undefined) { board[localMove] = 'O'; moves++; }
            if (finishIfNeeded()) return;
            statusElement.textContent = '轮到你：选一个空格落 X。';
            saveProgress(); paint();
          }
          for (let index = 0; index < 9; index++) {
            const button = document.createElement('button');
            button.type = 'button'; button.className = 'cell'; button.id = 'cell-' + index;
            button.addEventListener('click', function () { humanMove(index); });
            buttons.push(button); boardElement.appendChild(button);
          }
          retryButton.addEventListener('click', submitResult);
          retryStateButton.addEventListener('click', function(){
            if (saveProgress()) { if (terminal) submitResult(); paint(); }
          });
          document.getElementById('replay-guide').addEventListener('click', function () {
            document.getElementById('replay-note').hidden = false;
            scheduleFit();
          });
          window.addEventListener('resize', scheduleFit);
          if (window.visualViewport) window.visualViewport.addEventListener('resize', scheduleFit);
          if (typeof ResizeObserver === 'function') {
            const observer = new ResizeObserver(scheduleFit);
            observer.observe(document.getElementById('game-header'));
            observer.observe(document.getElementById('game-footer'));
          }
          restoreProgress();
          if (storageReady) finishIfNeeded();
          paint(); scheduleFit();
        })();
        </script>
        </body>
        </html>
    """.trimIndent()
}
