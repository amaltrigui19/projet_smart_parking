// PROVISIONAL parking map, shared by the live map and the booking page. It will be replaced by the plan built
// from GET /api/parking (contract §4.3); the data-spot="A1" convention stays.
const SVG_NS = 'http://www.w3.org/2000/svg';

// Provisional plan, to the scale of contract §4.1 (1 unit = 1 cm, 60 × 40 cm model).
// [id, x, y, type label]
const SPOTS = [
  ['A1', 14, 0, 'PMR'], ['A2', 22, 0], ['A3', 30, 0], ['A4', 38, 0],
  ['B1', 14, 27], ['B2', 22, 27], ['B3', 30, 27], ['B4', 38, 27, 'ÉLEC'],
];

function svgElement(name, attributes = {}, text = '') {
  const e = document.createElementNS(SVG_NS, name);
  for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, v);
  if (text) e.textContent = text;
  return e;
}

export function drawMap(container) {
  const svg = svgElement('svg', { viewBox: '0 0 60 40', role: 'img', 'aria-labelledby': 'map-title' });
  svg.append(
    svgElement('title', { id: 'map-title' }, 'Plan du parking P1 : 8 places, A1 à A4 en haut, B1 à B4 en bas'),
    svgElement('rect', { class: 'ground', x: 0, y: 0, width: 60, height: 40, rx: 1 }),
    svgElement('rect', { class: 'lane', x: 0, y: 13, width: 60, height: 14 }),
    svgElement('rect', { class: 'forbidden', x: 50, y: 13, width: 10, height: 14 }),
    svgElement('text', { class: 'landmark', x: 5.5, y: 20 }, 'ENTRÉE'),
    svgElement('text', { class: 'landmark', x: 55, y: 20 }, 'SORTIE'),
  );
  for (const [id, x, y, typeLabel] of SPOTS) {
    const g = svgElement('g', { 'data-spot': id });
    // Number centred in the spot, or higher up when a type label is written under it
    const numberY = y === 0 || typeLabel ? y + 5.5 : y + 7.5;
    g.append(
      svgElement('title', {}, typeLabel ? `${id} (${typeLabel === 'PMR' ? 'PMR' : 'électrique'})` : id),
      svgElement('rect', { x, y, width: 8, height: 13 }),
      svgElement('text', { class: 'spot-number', x: x + 4, y: numberY }, id),
    );
    if (typeLabel) g.append(svgElement('text', { class: 'spot-type', x: x + 4, y: y + 10 }, typeLabel));
    svg.append(g);
  }
  container.append(svg);
  return svg;
}
