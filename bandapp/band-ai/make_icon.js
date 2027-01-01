// Generates a crisp 96x96 PNG icon at src/common/logo.png using only Node built-ins (fs, zlib).
const fs = require('fs')
const path = require('path')
const zlib = require('zlib')

const W = 96
const H = 96
const raw = Buffer.alloc((W * 4 + 1) * H)

for (let y = 0; y < H; y++) {
  const rowStart = y * (W * 4 + 1)
  raw[rowStart] = 0 // filter type 0
  for (let x = 0; x < W; x++) {
    const dx = x - 47.5
    const dy = y - 47.5
    const dist = Math.sqrt(dx * dx + dy * dy)
    // Rounded squircle mask
    const ax = Math.abs(dx) / 44
    const ay = Math.abs(dy) / 44
    const squircle = Math.pow(ax, 4) + Math.pow(ay, 4)
    const idx = rowStart + 1 + x * 4
    if (squircle > 1.0) {
      raw[idx] = 0; raw[idx + 1] = 0; raw[idx + 2] = 0; raw[idx + 3] = 0
      continue
    }
    // Deep indigo -> electric cyan gradient background
    const t = (x + y) / (W + H)
    let r = Math.round(18 + 20 * t)
    let g = Math.round(28 + 115 * t)
    let b = Math.round(78 + 140 * t)

    // 4-point AI sparkle star in center
    const sx = Math.abs(dx)
    const sy = Math.abs(dy)
    const star = Math.pow(sx / 28, 0.55) + Math.pow(sy / 28, 0.55)
    // Small companion sparkle top-right
    const s2x = Math.abs(dx - 20)
    const s2y = Math.abs(dy + 20)
    const star2 = Math.pow(s2x / 10, 0.55) + Math.pow(s2y / 10, 0.55)

    if (star < 1.0 || star2 < 1.0) {
      r = 245; g = 252; b = 255
    } else if (dist < 34 && star < 1.18) {
      // Soft cyan glow around star
      r = Math.min(255, r + 60)
      g = Math.min(255, g + 95)
      b = Math.min(255, b + 80)
    }

    raw[idx] = r
    raw[idx + 1] = g
    raw[idx + 2] = b
    raw[idx + 3] = 255
  }
}

function crc32(buf) {
  let c = 0xffffffff
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i]
    for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1))
  }
  return (c ^ 0xffffffff) >>> 0
}

function chunk(type, data) {
  const len = Buffer.alloc(4)
  len.writeUInt32BE(data.length, 0)
  const t = Buffer.from(type, 'ascii')
  const crcBuf = Buffer.alloc(4)
  crcBuf.writeUInt32BE(crc32(Buffer.concat([t, data])), 0)
  return Buffer.concat([len, t, data, crcBuf])
}

const ihdr = Buffer.alloc(13)
ihdr.writeUInt32BE(W, 0)
ihdr.writeUInt32BE(H, 4)
ihdr[8] = 8 // bit depth
ihdr[9] = 6 // RGBA
ihdr[10] = 0
ihdr[11] = 0
ihdr[12] = 0

const png = Buffer.concat([
  Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
  chunk('IHDR', ihdr),
  chunk('IDAT', zlib.deflateSync(raw)),
  chunk('IEND', Buffer.alloc(0))
])

const outDir = path.join(__dirname, 'src', 'common')
fs.mkdirSync(outDir, { recursive: true })
fs.writeFileSync(path.join(outDir, 'logo.png'), png)
console.log('Generated Band AI icon:', png.length, 'bytes')
