// QR codes (ISO/IEC 18004) for bytes, error correction level L, up to version 20. Made here because the code is a secret.
const ECC = [0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28]; // for each block
const BLOCKS = [0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8];

const EXP = [], LOG = [];
for (let i = 0, x = 1; i < 255; i++) {
  EXP[i] = x;
  LOG[x] = i;
  x = x << 1 ^ (x > 127 ? 0x11d : 0);
}
const mul = (a, b) => a && b ? EXP[(LOG[a] + LOG[b]) % 255] : 0;

function errorCorrection(data, count) {
  let divisor = [1];
  for (let i = 0; i < count; i++) {
    const next = [...divisor, 0];
    divisor.forEach((d, j) => { next[j + 1] ^= mul(d, EXP[i]); });
    divisor = next;
  }
  const rest = Array(count).fill(0);
  for (const b of data) {
    const factor = b ^ rest.shift();
    rest.push(0);
    for (let i = 0; i < count; i++) rest[i] ^= mul(divisor[i + 1], factor);
  }
  return rest;
}

function capacity(version) { // in bytes, data and error correction
  let bits = (16 * version + 128) * version + 64;
  if (version >= 2) {
    const align = Math.floor(version / 7) + 2;
    bits -= (25 * align - 10) * align - 55;
    if (version >= 7) bits -= 36;
  }
  return bits >> 3;
}

function alignments(version) {
  if (version === 1) return [];
  const count = Math.floor(version / 7) + 2;
  const step = Math.floor((version * 8 + count * 3 + 5) / (count * 4 - 4)) * 2;
  const out = [6];
  for (let pos = version * 4 + 10; out.length < count; pos -= step) out.splice(1, 0, pos);
  return out;
}

const MASKS = [(x, y) => (x + y) % 2, (x, y) => y % 2, x => x % 3, (x, y) => (x + y) % 3, (x, y) => (Math.floor(x / 3) + Math.floor(y / 2)) % 2,
  (x, y) => x * y % 2 + x * y % 3, (x, y) => (x * y % 2 + x * y % 3) % 2, (x, y) => ((x + y) % 2 + x * y % 3) % 2];

function penalty(m) {
  const size = m.length;
  let sum = 0, dark = 0;
  const lines = [...m, ...m.map((_, x) => m.map(row => row[x]))];
  for (const line of lines) {
    for (let i = 0, run = 1; i < size; i++, run++) if (i + 1 === size || line[i + 1] !== line[i]) {
      if (run >= 5) sum += run - 2;
      run = 0;
    }
    const s = line.map(Number).join('');
    for (const pattern of ['10111010000', '00001011101']) for (let i = s.indexOf(pattern); i >= 0; i = s.indexOf(pattern, i + 1)) sum += 40;
  }
  for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) {
    if (m[y][x]) dark++;
    if (x + 1 < size && y + 1 < size && m[y][x] === m[y][x + 1] && m[y][x] === m[y + 1][x] && m[y][x] === m[y + 1][x + 1]) sum += 3;
  }
  return sum + Math.floor(Math.abs(dark * 20 - size * size * 10) / (size * size)) * 10;
}

/** Rows of true for dark. */
export function qr(text) {
  const bytes = [...new TextEncoder().encode(text)];
  let version = 1;
  const usable = v => capacity(v) - ECC[v] * BLOCKS[v];
  const head = v => v < 10 ? 2 : 3; // mode and length
  while (version <= 20 && usable(version) < bytes.length + head(version)) version++;
  if (version > 20) throw new Error('too long for a QR code');

  // Mode 0100, length, bytes, terminator 0000: everything is shifted by half a byte.
  const nibbles = [4, ...(version < 10 ? [] : [bytes.length >> 12, bytes.length >> 8 & 15]), bytes.length >> 4 & 15, bytes.length & 15,
    ...bytes.flatMap(b => [b >> 4, b & 15]), 0];
  const data = [];
  for (let i = 0; i < nibbles.length; i += 2) data.push(nibbles[i] << 4 | nibbles[i + 1]);
  for (let pad = 0xec; data.length < usable(version); pad ^= 0xec ^ 0x11) data.push(pad);

  const blocks = BLOCKS[version], long = capacity(version) % blocks, short = Math.floor(capacity(version) / blocks) - ECC[version];
  const parts = [];
  for (let i = 0, at = 0; i < blocks; i++) {
    const size = short + (i < blocks - long ? 0 : 1);
    const part = data.slice(at, at += size);
    parts.push([part, errorCorrection(part, ECC[version])]);
  }
  const all = [];
  for (let i = 0; i <= short; i++) for (const [part] of parts) if (i < part.length) all.push(part[i]);
  for (let i = 0; i < ECC[version]; i++) for (const [, ecc] of parts) all.push(ecc[i]);

  const size = version * 4 + 17;
  const grid = Array.from({ length: size }, () => Array(size).fill(null)); // null: free for data
  const set = (x, y, dark) => { if (x >= 0 && y >= 0 && x < size && y < size) grid[y][x] = Boolean(dark); };
  for (let i = 0; i < size; i++) { set(6, i, i % 2 === 0); set(i, 6, i % 2 === 0); }
  const align = alignments(version);
  for (const [i, x] of align.entries()) for (const [j, y] of align.entries()) {
    if (i === 0 && j === 0 || i === 0 && j === align.length - 1 || i === align.length - 1 && j === 0) continue;
    for (let dy = -2; dy <= 2; dy++) for (let dx = -2; dx <= 2; dx++) set(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1);
  }
  for (const [x, y] of [[3, 3], [size - 4, 3], [3, size - 4]]) for (let dy = -4; dy <= 4; dy++) for (let dx = -4; dx <= 4; dx++) {
    const distance = Math.max(Math.abs(dx), Math.abs(dy));
    set(x + dx, y + dy, distance !== 2 && distance !== 4);
  }
  const format = mask => {
    const value = 1 << 3 | mask; // level L
    let rest = value;
    for (let i = 0; i < 10; i++) rest = rest << 1 ^ (rest >> 9) * 0x537;
    const bits = (value << 10 | rest) ^ 0x5412;
    const bit = i => bits >> i & 1;
    for (let i = 0; i < 6; i++) set(8, i, bit(i));
    set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8));
    for (let i = 9; i < 15; i++) set(14 - i, 8, bit(i));
    for (let i = 0; i < 8; i++) set(size - 1 - i, 8, bit(i));
    for (let i = 8; i < 15; i++) set(8, size - 15 + i, bit(i));
    set(8, size - 8, true);
  };
  format(0);
  if (version >= 7) {
    let rest = version;
    for (let i = 0; i < 12; i++) rest = rest << 1 ^ (rest >> 11) * 0x1f25;
    const bits = version << 12 | rest;
    for (let i = 0; i < 18; i++) {
      const a = size - 11 + i % 3, b = Math.floor(i / 3);
      set(a, b, bits >> i & 1);
      set(b, a, bits >> i & 1);
    }
  }
  const free = [];
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let vert = 0; vert < size; vert++) for (const x of [right, right - 1]) {
      const y = (right + 1 & 2) === 0 ? size - 1 - vert : vert;
      if (grid[y][x] === null) free.push([x, y]);
    }
  }
  let best = null;
  for (let mask = 0; mask < 8; mask++) {
    format(mask);
    free.forEach(([x, y], i) => { grid[y][x] = Boolean((i >> 3 < all.length ? all[i >> 3] >> 7 - (i & 7) & 1 : 0) ^ (MASKS[mask](x, y) === 0)); });
    const score = penalty(grid);
    if (!best || score < best.score) best = { score, rows: grid.map(row => [...row]) };
  }
  return best.rows;
}
