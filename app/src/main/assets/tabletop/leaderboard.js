import {showScores} from './tabletop-scores.js';
import {callNative} from './native.js';
const d=showScores(true);
d.addEventListener('close',()=>callNative('close'));
window.tabletopNavigateBack=()=>d.close();
