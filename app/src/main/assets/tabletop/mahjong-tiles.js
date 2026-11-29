// Locally drawn traditional tile faces. Only known tile codes enter the SVG markup.
// The accessible card label and game action id stay on the enclosing element.
const ink='#183c32',red='#b62d35',blue='#214d8c',green='#22734c';
const svg=body=>`<svg class="mahjong-face" viewBox="0 0 40 56" aria-hidden="true" focusable="false" xmlns="http://www.w3.org/2000/svg">${body}</svg>`;
const glyph=(text,y,size,color)=>`<text x="20" y="${y}" text-anchor="middle" fill="${color}" font-size="${size}" font-family="Noto Serif CJK SC, Noto Serif CJK TC, Songti SC, serif" font-weight="700">${text}</text>`;
function pip(x,y,color,r=4.8){return `<g class="mahjong-pip"><circle cx="${x}" cy="${y}" r="${r}" fill="none" stroke="${color}" stroke-width="1.9"/><circle cx="${x}" cy="${y}" r="${r*.42}" fill="none" stroke="${color}" stroke-width="1"/><circle cx="${x}" cy="${y}" r=".8" fill="${color}"/></g>`;}
function circles(n){
 if(n===1)return `<g class="mahjong-pip"><circle cx="20" cy="28" r="13" fill="none" stroke="${blue}" stroke-width="2.3"/><circle cx="20" cy="28" r="9.6" fill="none" stroke="${green}" stroke-width="1.5"/>${Array.from({length:8},(_,i)=>`<ellipse cx="20" cy="21.8" rx="1.8" ry="3" fill="${blue}" transform="rotate(${i*45} 20 28)"/>`).join('')}<circle cx="20" cy="28" r="3.1" fill="${red}"/></g>`;
 const coords={2:[[20,16,green],[20,40,green]],3:[[10,13,blue],[20,28,red],[30,43,green]],4:[[10,16,blue],[30,16,blue],[10,40,blue],[30,40,blue]],5:[[10,13,blue],[30,13,blue],[20,28,red],[10,43,blue],[30,43,blue]],6:[[10,12,green],[30,12,green],[10,28,red],[30,28,red],[10,44,red],[30,44,red]],7:[[8,10,green],[20,15,green],[32,20,green],[10,32,red],[30,32,red],[10,46,red],[30,46,red]],8:[[10,9,blue],[30,9,blue],[10,22,blue],[30,22,blue],[10,35,blue],[30,35,blue],[10,48,blue],[30,48,blue]],9:[[8,12,red],[20,12,red],[32,12,red],[8,28,blue],[20,28,blue],[32,28,blue],[8,44,green],[20,44,green],[32,44,green]]};
 return coords[n].map(([x,y,c])=>pip(x,y,c,n===9?4:4.6)).join('');
}
function stick(x,y,color=green,h=13){return `<g class="mahjong-bamboo" stroke="${color}" stroke-linecap="round"><path d="M${x-1.5} ${y-h/2}V${y+h/2}M${x+1.5} ${y-h/2}V${y+h/2}" fill="none" stroke-width="1.8"/><path d="M${x-3} ${y-h/2}h6M${x-3} ${y}h6M${x-3} ${y+h/2}h6" stroke-width="1.5"/></g>`;}
function bamboo(n){
 if(n===1)return `<g class="mahjong-bird"><path d="M14 31C6 27 8 17 17 17C22 6 32 11 30 19L25 25C28 34 21 39 14 34L7 46L10 33Z" fill="${green}"/><path d="M12 29Q22 30 24 20Q22 36 13 33" fill="#e9e1b4"/><path d="M13 29L20 22M15 32L22 25M10 35L5 47M13 36L10 48" stroke="${green}" stroke-width="1.7" stroke-linecap="round"/><path d="M28 16L36 19L28 21" fill="${red}"/><circle cx="25.5" cy="15.8" r="1.5" fill="#142d28"/><circle cx="25.8" cy="15.4" r=".4" fill="white"/><path d="M18 36V43L14 45M23 35V42L20 44" fill="none" stroke="${red}" stroke-width="1.6"/><path d="M7 48H31" stroke="${blue}" stroke-width="1.3"/></g>`;
 const coords={2:[[20,15],[20,41]],3:[[20,13],[10,40],[30,40]],4:[[10,15],[30,15],[10,41],[30,41]],5:[[10,13],[30,13],[20,28,red],[10,43],[30,43]],6:[[10,11],[30,11],[10,28],[30,28],[10,45],[30,45]],7:[[20,9,red],[10,23],[30,23],[10,35],[30,35],[10,47],[30,47]],8:[[10,9],[30,9],[10,22],[30,22],[10,35],[30,35],[10,48],[30,48]],9:[[8,11],[20,11,red],[32,11],[8,28],[20,28,red],[32,28],[8,45],[20,45,red],[32,45]]};
 return coords[n].map(([x,y,c])=>stick(x,y,c,n>=7?8:n>=5?10:15)).join('');
}
export function mahjongTileFace(code){
 if(code==='back')return svg(`<rect x="3" y="3" width="34" height="50" rx="4" fill="${green}"/><rect x="7" y="7" width="26" height="42" rx="2" fill="none" stroke="#acc3a0"/><path d="M12 28L20 16L28 28L20 40Z" fill="none" stroke="#acc3a0"/>`);
 if(/^W[1-9]$/.test(code))return svg(glyph('一二三四五六七八九'[Number(code[1])-1],23,21,ink)+glyph('萬',48,24,red));
 if(/^B[1-9]$/.test(code))return svg(circles(Number(code[1])));
 if(/^T[1-9]$/.test(code))return svg(bamboo(Number(code[1])));
 const honors={F1:'東',F2:'南',F3:'西',F4:'北',J1:'中',J2:'發'};
 if(honors[code])return svg(glyph(honors[code],39,31,code==='J1'?red:code==='J2'?green:ink));
 if(code==='J3')return svg(`<rect x="8" y="9" width="24" height="38" rx="2" fill="none" stroke="${blue}" stroke-width="2.2"/><rect x="11" y="12" width="18" height="32" rx="1" fill="none" stroke="${blue}" stroke-width=".8"/>`);
 return ''; // Unknown codes fall back to the escaped label in the host renderer.
}
