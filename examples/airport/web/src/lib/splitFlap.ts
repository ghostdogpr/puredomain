export type Tone = 'plain' | 'dim' | 'amber' | 'red' | 'green'

export interface Text {
  text: string
  tone: Tone
}

export type Line = Text[]

export interface Layout {
  // The width of each column, in flaps.
  columns: number[]
  rows: number
  flapWidth: number
  flapHeight: number
  columnGap: number
  rowGap: number
}

const drum = " ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789:-.'"
const tones: Record<Tone, string> = { plain: '#f3ead7', dim: '#8d877a', amber: '#ffb02e', red: '#ff5a4a', green: '#6fd04a' }
const flipTime = 62
const mostFlips = 11
const flapGap = 2
const slices = 7

interface Flap {
  column: number
  index: number
  left: number
  top: number
  from: string
  tone: Tone
  to: string
  toTone: Tone
  // How many flips are left, with the one that is under way, which started at `start`.
  flips: number
  start: number
}

export function widthOf(layout: Layout): number {
  return layout.columns.reduce((sum, flaps) => sum + flaps * layout.flapWidth, 0) + (layout.columns.length - 1) * layout.columnGap
}

export function heightOf(layout: Layout): number {
  return layout.rows * layout.flapHeight + (layout.rows - 1) * layout.rowGap
}

function characterBefore(character: string, flips: number): string {
  const at = Math.max(0, drum.indexOf(character))
  return drum[(at - (flips % drum.length) + drum.length) % drum.length] ?? ' '
}

// A split-flap display on a canvas. Each flap turns through the characters of its drum until it shows its own.
export class SplitFlap {
  #context: CanvasRenderingContext2D
  #layout: Layout
  #flaps: Flap[][] = []
  #glyphs = new Map<string, HTMLCanvasElement>()
  #scale = 1
  #frame = 0

  constructor(
    private readonly canvas: HTMLCanvasElement,
    layout: Layout,
    private readonly isStill: boolean
  ) {
    const context = canvas.getContext('2d')
    if (!context) throw new Error('This browser has no canvas.')
    this.#context = context
    this.#layout = layout
    this.resize(layout)
  }

  resize(layout: Layout): void {
    const before = this.#flaps
    const { columns, rows, flapWidth, flapHeight, columnGap, rowGap } = layout
    const places = columns.flatMap((width, column) => Array.from({ length: width }, (_, index) => ({ column, index })))
    this.#layout = layout
    this.#scale = Math.min(3, window.devicePixelRatio || 1)
    this.#glyphs.clear()
    this.#flaps = Array.from({ length: rows }, (_, row) =>
      places.map((place, at) => ({
        ...(before[row]?.[at] ?? { from: ' ', tone: 'plain', to: ' ', toTone: 'plain', flips: 0, start: 0 }),
        ...place,
        left: at * flapWidth + place.column * columnGap,
        top: row * (flapHeight + rowGap)
      }))
    )
    this.canvas.width = Math.round(widthOf(layout) * this.#scale)
    this.canvas.height = Math.round(heightOf(layout) * this.#scale)
    this.canvas.style.width = `${widthOf(layout)}px`
    this.canvas.style.height = `${heightOf(layout)}px`
    const now = performance.now()
    for (const flap of this.#flaps.flat()) this.#draw(flap, now)
    this.#run()
  }

  show(lines: Line[]): void {
    const now = performance.now()
    this.#flaps.forEach((flaps, row) =>
      flaps.forEach((flap, at) => {
        const { text, tone } = lines[row]?.[flap.column] ?? { text: '', tone: 'plain' as const }
        const character = (text[flap.index] ?? ' ').toUpperCase()
        if (flap.to !== character || (flap.toTone !== tone && character !== ' ')) this.#turn(flap, character, tone, now + row * 34 + at * 9)
      })
    )
    this.#run()
  }

  #turn(flap: Flap, character: string, tone: Tone, start: number): void {
    const distance = (drum.indexOf(character) - drum.indexOf(flap.from) + drum.length) % drum.length
    const isTurning = flap.flips > 0
    flap.to = character
    flap.toTone = tone
    // A flip that started long ago ends before it is drawn.
    flap.flips = this.isStill ? 1 : Math.max(1, Math.min(mostFlips - Math.floor(Math.random() * 4), distance || drum.length))
    if (!isTurning) flap.start = this.isStill ? -flipTime : start + Math.random() * 40
  }

  #run(): void {
    cancelAnimationFrame(this.#frame)
    this.#frame = requestAnimationFrame(now => {
      if (this.#drawTurning(now)) this.#run()
    })
  }

  #drawTurning(now: number): boolean {
    let isTurning = false
    for (const flaps of this.#flaps)
      for (const flap of flaps) {
        if (flap.flips === 0) continue
        isTurning = true
        while (flap.flips > 0 && now - flap.start >= flipTime) {
          flap.flips--
          flap.start += flipTime
          flap.from = flap.flips === 0 ? flap.to : characterBefore(flap.to, flap.flips)
          flap.tone = flap.toTone
        }
        this.#draw(flap, now)
      }
    return isTurning
  }

  #draw(flap: Flap, now: number): void {
    const context = this.#context
    const scale = this.#scale
    const x = Math.round(flap.left * scale)
    const y = Math.round(flap.top * scale)
    const before = this.#glyph(flap.from, flap.tone)
    const { width, height } = before
    const half = Math.round(height / 2)
    const turn = flap.flips > 0 ? Math.min(1, Math.max(0, (now - flap.start) / flipTime)) : 0

    context.clearRect(x - scale, y, width + 2 * scale, height)
    if (turn === 0) {
      context.drawImage(before, x, y)
      return
    }

    const after = this.#glyph(flap.flips === 1 ? flap.to : characterBefore(flap.to, flap.flips - 1), flap.toTone)
    // The next character is behind the flap that falls, whose shadow slides over the lower half.
    context.drawImage(after, 0, 0, width, half, x, y, width, half)
    context.drawImage(before, 0, half, width, height - half, x, y + half, width, height - half)
    context.fillStyle = `rgba(0, 0, 0, ${0.55 * (1 - turn)})`
    context.fillRect(x, y, width, half)
    context.fillStyle = `rgba(0, 0, 0, ${0.6 * turn})`
    context.fillRect(x, y + half, width, height - half)

    const angle = turn * Math.PI
    const isUpper = turn < 0.5
    const glyph = isUpper ? before : after
    const length = Math.abs(Math.cos(angle)) * half
    const lean = Math.sin(angle) * width * 0.09
    // The free edge of the flap comes towards the viewer, so it is wider than the hinge.
    for (let i = 0; i < slices; i++) {
      const near = i / slices
      const far = (i + 1) / slices
      const spread = lean * (near + far)
      const sourceY = isUpper ? half * (1 - far) : half + half * near
      const targetY = isUpper ? y + half - length * far : y + half + length * near
      context.drawImage(glyph, 0, sourceY, width, half / slices, x - spread / 2, targetY, width + spread, length / slices + 0.6)
    }
    context.fillStyle = isUpper ? `rgba(255, 244, 220, ${0.16 * Math.sin(angle)})` : `rgba(0, 0, 0, ${0.5 * Math.sin(angle)})`
    context.fillRect(x - lean / 2, isUpper ? y + half - length : y + half, width + lean, length)
  }

  #glyph(character: string, tone: Tone): HTMLCanvasElement {
    const key = tone + character
    const known = this.#glyphs.get(key)
    if (known) return known
    const scale = this.#scale
    const width = Math.round((this.#layout.flapWidth - flapGap) * scale)
    const height = Math.round(this.#layout.flapHeight * scale)
    const half = Math.round(height / 2)
    const glyph = document.createElement('canvas')
    glyph.width = width
    glyph.height = height
    const context = glyph.getContext('2d')
    if (!context) return glyph

    const radius = 2.5 * scale
    context.beginPath()
    context.roundRect(0, 0, width, height, radius)
    context.clip()
    const upper = context.createLinearGradient(0, 0, 0, half)
    upper.addColorStop(0, '#2d2c2a')
    upper.addColorStop(1, '#242322')
    context.fillStyle = upper
    context.fillRect(0, 0, width, half)
    const lower = context.createLinearGradient(0, half, 0, height)
    lower.addColorStop(0, '#2a2927')
    lower.addColorStop(1, '#1f1e1d')
    context.fillStyle = lower
    context.fillRect(0, half, width, height - half)

    context.fillStyle = tones[tone]
    context.font = `600 ${this.#layout.flapHeight * 0.86 * scale}px 'Barlow Condensed'`
    context.textAlign = 'center'
    context.textBaseline = 'alphabetic'
    context.fillText(character, width / 2, height * 0.8, width * 0.94)

    context.fillStyle = 'rgba(255, 246, 226, 0.09)'
    context.fillRect(0, 0, width, scale)
    context.fillStyle = 'rgba(0, 0, 0, 0.72)'
    const hinge = Math.max(1, Math.round(height / 34))
    context.fillRect(0, half - Math.floor(hinge / 2), width, hinge)
    context.fillStyle = '#0b0b0b'
    context.fillRect(0, half - 2.5 * scale, 1.5 * scale, 5 * scale)
    context.fillRect(width - 1.5 * scale, half - 2.5 * scale, 1.5 * scale, 5 * scale)
    this.#glyphs.set(key, glyph)
    return glyph
  }
}
