// QR Model 2, byte mode, error correction L. Rows list the data size of
// each Reed–Solomon block, parity size per block and alignment centers.
const versions = [
  [[19], 7, []],
  [[34], 10, [6, 18]],
  [[55], 15, [6, 22]],
  [[80], 20, [6, 26]],
  [[108], 26, [6, 30]],
  [[68, 68], 18, [6, 34]],
  [[78, 78], 20, [6, 22, 38]],
  [[97, 97], 24, [6, 24, 42]],
  [[116, 116], 30, [6, 26, 46]],
  [[68, 68, 69, 69], 18, [6, 28, 50]],
  [[81, 81, 81, 81], 20, [6, 30, 54]],
  [[92, 92, 93, 93], 24, [6, 32, 58]],
  [[107, 107, 107, 107], 26, [6, 34, 62]],
  [[115, 115, 115, 116], 30, [6, 26, 46, 66]],
  [[87, 87, 87, 87, 87, 88], 22, [6, 26, 48, 70]],
  [[98, 98, 98, 98, 98, 99], 24, [6, 26, 50, 74]],
  [[107, 108, 108, 108, 108, 108], 28, [6, 30, 54, 78]],
  [[120, 120, 120, 120, 120, 121], 30, [6, 30, 56, 82]],
  [[113, 113, 113, 114, 114, 114, 114], 28, [6, 30, 58, 86]],
  [[107, 107, 107, 108, 108, 108, 108, 108], 28, [6, 34, 62, 90]],
  [[116, 116, 116, 116, 117, 117, 117, 117], 28, [6, 28, 50, 72, 94]],
  [[111, 111, 112, 112, 112, 112, 112, 112, 112], 28, [6, 26, 50, 74, 98]],
  [[121, 121, 121, 121, 122, 122, 122, 122, 122], 30, [6, 30, 54, 78, 102]],
  [[117, 117, 117, 117, 117, 117, 118, 118, 118, 118], 30, [6, 28, 54, 80, 106]],
] as const;

export const MAX_QR_BYTES = 1171;

function gfMultiply(left: number, right: number): number {
  let result = 0;
  for (; right !== 0; right >>>= 1) {
    if (right & 1) result ^= left;
    left = (left << 1) ^ ((left & 0x80) ? 0x11d : 0);
  }
  return result;
}

function parity(data: readonly number[], length: number): number[] {
  const generator = Array<number>(length).fill(0);
  generator[length - 1] = 1;
  let root = 1;
  for (let degree = 0; degree < length; degree += 1) {
    for (let index = 0; index < length; index += 1) {
      generator[index] = gfMultiply(generator[index], root) ^ (generator[index + 1] ?? 0);
    }
    root = gfMultiply(root, 2);
  }
  const remainder = Array<number>(length).fill(0);
  for (const value of data) {
    const factor = value ^ remainder.shift()!;
    remainder.push(0);
    generator.forEach((coefficient, index) => {
      remainder[index] ^= gfMultiply(coefficient, factor);
    });
  }
  return remainder;
}

function interleave(blocks: number[][]): number[] {
  const output: number[] = [];
  const width = Math.max(...blocks.map((block) => block.length));
  for (let index = 0; index < width; index += 1) {
    for (const block of blocks) {
      if (index < block.length) output.push(block[index]);
    }
  }
  return output;
}

function bit(value: number, index: number): number {
  return (value >>> index) & 1;
}

export function encodeQr(text: string): boolean[][] | null {
  // UTF-8 uses at least one byte per UTF-16 code unit.
  if (text.length > MAX_QR_BYTES) return null;
  const data = new TextEncoder().encode(text);
  const index = versions.findIndex(([lengths], i) =>
    data.length + (i < 9 ? 2 : 3) <= lengths.reduce<number>((sum, length) => sum + length, 0));
  if (index === -1) return null;
  const version = index + 1;
  const [lengths, parityLength, centers] = versions[index];
  const capacity = lengths.reduce<number>((sum, length) => sum + length, 0) * 8;
  const bits: number[] = [];
  function append(value: number, width: number) {
    for (let position = width - 1; position >= 0; position -= 1) bits.push(bit(value, position));
  }
  append(4, 4);
  append(data.length, version < 10 ? 8 : 16);
  for (const byte of data) append(byte, 8);
  append(0, Math.min(4, capacity - bits.length));
  append(0, (8 - bits.length % 8) % 8);
  for (let pad = 0xec; bits.length < capacity; pad ^= 0xec ^ 0x11) append(pad, 8);
  const words = Array.from({ length: capacity / 8 }, (_, offset) =>
    bits.slice(offset * 8, offset * 8 + 8).reduce((value, next) => (value << 1) | next, 0));
  let offset = 0;
  const blocks = lengths.map((length) => {
    const block = words.slice(offset, offset + length);
    offset += length;
    return block;
  });
  const codewords = [...interleave(blocks), ...interleave(blocks.map((block) => parity(block, parityLength)))];

  const size = version * 4 + 17;
  const modules = Array.from({ length: size }, () => Array<boolean | null>(size).fill(null));
  const set = (x: number, y: number, value: boolean) => { modules[y][x] = value; };
  for (let i = 0; i < size; i += 1) {
    set(i, 6, i % 2 === 0);
    set(6, i, i % 2 === 0);
  }
  for (const [cx, cy] of [[3, 3], [size - 4, 3], [3, size - 4]]) {
    for (let y = Math.max(0, cy - 4); y <= Math.min(size - 1, cy + 4); y += 1) {
      for (let x = Math.max(0, cx - 4); x <= Math.min(size - 1, cx + 4); x += 1) {
        const distance = Math.max(Math.abs(x - cx), Math.abs(y - cy));
        set(x, y, distance !== 2 && distance !== 4);
      }
    }
  }
  for (const cy of centers) {
    for (const cx of centers) {
      if ((cx === 6 && (cy === 6 || cy === size - 7)) || (cx === size - 7 && cy === 6)) continue;
      for (let dy = -2; dy <= 2; dy += 1) {
        for (let dx = -2; dx <= 2; dx += 1) {
          set(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1);
        }
      }
    }
  }
  // The format word 0x77c4 declares level L and mask 0, including the BCH bits.
  const format = (i: number) => Boolean(bit(0x77c4, i));
  for (let i = 0; i < 6; i += 1) set(8, i, format(i));
  set(8, 7, format(6));
  set(8, 8, format(7));
  set(7, 8, format(8));
  for (let i = 9; i < 15; i += 1) set(14 - i, 8, format(i));
  for (let i = 0; i < 8; i += 1) set(size - 1 - i, 8, format(i));
  for (let i = 8; i < 15; i += 1) set(8, size - 15 + i, format(i));
  set(8, size - 8, true);
  if (version >= 7) {
    let remainder = version;
    for (let i = 0; i < 12; i += 1) remainder = (remainder << 1) ^ ((remainder >>> 11) * 0x1f25);
    const versionWord = (version << 12) | remainder;
    for (let i = 0; i < 18; i += 1) {
      const a = size - 11 + i % 3;
      const b = Math.floor(i / 3);
      set(a, b, Boolean(bit(versionWord, i)));
      set(b, a, Boolean(bit(versionWord, i)));
    }
  }

  let position = 0;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    const upward = ((right + 1) & 2) === 0;
    for (let row = 0; row < size; row += 1) {
      const y = upward ? size - 1 - row : row;
      for (const x of [right, right - 1]) {
        if (modules[y][x] !== null) continue;
        const value = bit(codewords[position >>> 3] ?? 0, 7 - position % 8);
        set(x, y, Boolean(value ^ Number((x + y) % 2 === 0)));
        position += 1;
      }
    }
  }
  return modules.map((row) => row.map(Boolean));
}

export function qrPath(matrix: boolean[][]): string {
  // The viewBox includes a four-module quiet zone on each side.
  return matrix.map((row, y) => {
    let path = '';
    for (let x = 0; x < row.length; x += 1) {
      if (!row[x]) continue;
      const start = x;
      while (row[x + 1]) x += 1;
      const width = x - start + 1;
      path += `M${start + 4} ${y + 4}h${width}v1h-${width}z`;
    }
    return path;
  }).join('');
}
