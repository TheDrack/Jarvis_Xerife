import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const {
  buildCompanyMarkers,
  buildHeatCells,
  calculateBounds,
  clusterCompanyMarkers,
  companiesNear,
  distanceKm,
  heatColor,
  projectPoint,
} = require('../../app/static/jarvis-prospecting-map.js');

const company = (name, latitude, longitude, status = 'success', precision = 'premise') => ({
  company_name: name,
  city: 'São José',
  state: 'SC',
  cnpj: '12345678000190',
  geocoding: {
    status,
    precision,
    provider: 'geocodebr:cnefe',
    coordinate: {
      latitude,
      longitude,
      accuracy_m: 20,
      crs: 'EPSG:4674',
    },
  },
});

test('company markers accept valid cached coordinates and preserve CRS and precision', () => {
  const markers = buildCompanyMarkers([
    company('Alfa', -27.6136, -48.6366),
    company('Beta', -27.61, -48.63, 'partial', 'street'),
    company('Failed', null, null, 'failed', 'unknown'),
    { company_name: 'No cache', geocoding: null },
  ]);

  assert.equal(markers.length, 2);
  assert.equal(markers[0].kind, 'company');
  assert.equal(markers[0].coordinate.crs, 'EPSG:4674');
  assert.equal(markers[0].approximate, false);
  assert.equal(markers[1].approximate, true);
});

test('company marker builder rejects out-of-range and incomplete coordinates', () => {
  const markers = buildCompanyMarkers([
    company('Bad latitude', 91, -48),
    company('Bad longitude', -27, -181),
    company('Missing longitude', -27, null),
  ]);
  assert.deepEqual(markers, []);
});

test('map bounds include every marker and expand a single point to a useful viewport', () => {
  const one = buildCompanyMarkers([company('Alfa', -27.6, -48.6)]);
  const bounds = calculateBounds(one);
  assert.ok(bounds.maxLatitude > -27.6);
  assert.ok(bounds.minLatitude < -27.6);
  assert.ok(bounds.maxLongitude > -48.6);
  assert.ok(bounds.minLongitude < -48.6);
});

test('projectPoint maps geographic extrema to the expected viewport corners', () => {
  const bounds = {
    minLatitude: -30,
    maxLatitude: -20,
    minLongitude: -55,
    maxLongitude: -45,
  };
  assert.deepEqual(projectPoint(-55, -20, bounds, 1000, 500), { x: 0, y: 0 });
  assert.deepEqual(projectPoint(-45, -30, bounds, 1000, 500), { x: 1000, y: 500 });
});

test('company markers cluster spatially while retaining their members', () => {
  const markers = buildCompanyMarkers([
    company('Alfa', -27.6000, -48.6000),
    company('Beta', -27.6001, -48.6001),
    company('Gamma', -27.7000, -48.7000),
  ]);
  const projected = markers.map((marker, index) => ({
    ...marker,
    x: index < 2 ? 100 + index : 700,
    y: index < 2 ? 100 + index : 400,
  }));
  const clusters = clusterCompanyMarkers(projected, 24);
  assert.equal(clusters.length, 2);
  assert.deepEqual(clusters.map(item => item.count).sort(), [1, 2]);
  assert.equal(clusters.find(item => item.count === 2).members.length, 2);
});


test('map rejects projected or unknown CRS instead of treating meters as degrees', () => {
  const projected = company('Projected', -27.6, -48.6);
  projected.geocoding.coordinate.crs = 'EPSG:31982';
  const unknown = company('Unknown', -27.6, -48.6);
  unknown.geocoding.coordinate.crs = 'LOCAL:GRID';
  assert.deepEqual(buildCompanyMarkers([projected, unknown]), []);
});

test('heat cells aggregate density and normalize intensity to the densest cell', () => {
  const projected = [
    { x: 10, y: 10 }, { x: 12, y: 14 }, { x: 15, y: 18 }, // dense cell (0,0)
    { x: 200, y: 200 }, // sparse cell (5,5) with cellSize 40
    { x: 205, y: 210 }, // same sparse cell
    { x: 500, y: 100 }, // single-company cell
  ];
  const cells = buildHeatCells(projected, 40);
  assert.equal(cells.length, 3);
  const densest = cells[cells.length - 1];
  assert.equal(densest.count, 3);
  assert.equal(densest.intensity, 1);
  assert.equal(densest.x, 0);
  assert.equal(densest.y, 0);
  const single = cells[0];
  assert.equal(single.count, 1);
  assert.ok(single.intensity > 0 && single.intensity < 1);
  // log scale: 1 of max 3 is well above 1/3, so sparse areas stay visible
  assert.ok(single.intensity > 1 / 3);
});

test('heat cells ignore unprojected markers and handle empty input', () => {
  assert.deepEqual(buildHeatCells([], 40), []);
  assert.deepEqual(buildHeatCells([{ name: 'no xy' }, null, undefined], 40), []);
  assert.deepEqual(buildHeatCells(null, 40), []);
});

test('heat color ramps from translucent blue to opaque red with density', () => {
  const sparse = heatColor(0);
  const dense = heatColor(1);
  assert.match(sparse, /^rgba\(59,130,246,0\.180\)$/);
  assert.match(dense, /^rgba\(239,68,68,0\.800\)$/);
  // out-of-range intensities clamp instead of producing invalid colors
  assert.equal(heatColor(-5), sparse);
  assert.equal(heatColor(99), dense);
});

test('distanceKm measures great-circle distance between coordinates', () => {
  // Florianópolis center to São José center is roughly 8 km.
  const km = distanceKm(-27.5954, -48.5480, -27.6136, -48.6366);
  assert.ok(km > 7 && km < 10, 'expected ~8 km, got ' + km);
  assert.equal(distanceKm(-27.6, -48.6, -27.6, -48.6), 0);
});

test('companiesNear returns companies around a point, nearest first, within radius', () => {
  const companies = [
    company('Perto', -27.5960, -48.5490),   // ~0.1 km from the point
    company('Media', -27.6136, -48.6366),   // ~8 km (São José)
    company('Longe', -26.3045, -48.8487),   // ~150 km (Joinville)
    company('Sem coordenada', null, null, 'failed', 'unknown'),
  ];
  const near = companiesNear(companies, -27.5954, -48.5480, 20);
  assert.deepEqual(near.map((entry) => entry.name), ['Perto', 'Media']);
  assert.ok(near[0].distanceKm < near[1].distanceKm);
  assert.ok(near[1].distanceKm > 7 && near[1].distanceKm < 10);
  // coordinate precision travels with the result so address-level matches
  // (premise/street) are distinguishable from city-level fallbacks (region)
  assert.equal(near[0].precision, 'premise');
  const cityLevel = companiesNear(
    [company('So cidade', -27.6, -48.6, 'partial', 'region')],
    -27.5954, -48.5480, 20,
  );
  assert.equal(cityLevel[0].precision, 'region');
  assert.equal(cityLevel[0].approximate, true);
});

test('companiesNear without radius ranks every geocoded company by distance', () => {
  const companies = [
    company('Longe', -26.3045, -48.8487),
    company('Perto', -27.5960, -48.5490),
  ];
  const ranked = companiesNear(companies, -27.5954, -48.5480);
  assert.deepEqual(ranked.map((entry) => entry.name), ['Perto', 'Longe']);
  // an invalid reference point yields no results instead of throwing
  assert.deepEqual(companiesNear(companies, 999, -48.5, 10), []);
});
