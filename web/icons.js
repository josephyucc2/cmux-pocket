// Static inline SVG icons (createElementNS, no innerHTML). icon(name) -> <svg class="ic ic-name">.
const NS = 'http://www.w3.org/2000/svg';
const ICONS = {
  chevron: ['0 0 10 10', 'M2 3.5 5 6.5 8 3.5'],
  'chevron-r': ['0 0 10 10', 'M3.5 2 6.5 5 3.5 8'],
  artifact: ['0 0 16 16', 'M3.5 1.75h6l3 3v9.5h-9zM9.25 2v3h3M8 7.25l.75 1.75 1.75.75-1.75.75L8 12.25 7.25 10.5 5.5 9.75 7.25 9z'],
  code: ['0 0 16 16', 'M5.5 4.5 2 8l3.5 3.5M10.5 4.5 14 8l-3.5 3.5M9 3.5l-2 9'],
  terminal: ['0 0 16 16', 'M3.5 4.75 7 8l-3.5 3.25M8.5 11.75h4'],
};
export function icon(name) {
  const [box, d] = ICONS[name];
  const s = document.createElementNS(NS, 'svg');
  s.setAttribute('viewBox', box);
  s.setAttribute('class', 'ic ic-' + name);
  s.setAttribute('aria-hidden', 'true');
  const p = document.createElementNS(NS, 'path');
  p.setAttribute('d', d);
  s.append(p);
  return s;
}
