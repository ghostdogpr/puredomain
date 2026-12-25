import type { Airport } from './airport.svelte'
import type { Board, Place, Status } from './api'
import { land } from './land'

type Vector = [number, number, number]

const radians = Math.PI / 180
const colors: Record<Status, string> = {
  OnTime: '243, 234, 215',
  Delayed: '255, 176, 46',
  Boarding: '111, 208, 74',
  GateClosed: '111, 208, 74',
  Departed: '243, 234, 215',
  Cancelled: '255, 90, 74'
}

function vectorOf(latitude: number, longitude: number): Vector {
  const lat = latitude * radians
  const lon = longitude * radians
  return [Math.cos(lat) * Math.sin(lon), Math.sin(lat), Math.cos(lat) * Math.cos(lon)]
}

function dotsOfLand(): Float32Array {
  const bytes = Uint8Array.from(atob(land), character => character.charCodeAt(0))
  const dots: number[] = []
  let bit = 0
  for (let latitude = -58; latitude <= 84; latitude += 1.5) {
    const count = Math.round((360 * Math.cos(latitude * radians)) / 1.5)
    for (let i = 0; i < count; i++, bit++)
      if (((bytes[bit >> 3] ?? 0) >> (bit & 7)) & 1) dots.push(...vectorOf(latitude, -180 + (360 * i) / count))
  }
  return Float32Array.from(dots)
}

// Where the sun is overhead, to the degree.
function sunAt(time: number): Vector {
  const date = new Date(time)
  const day = (time - Date.UTC(date.getUTCFullYear(), 0, 1)) / 86_400_000
  const hours = date.getUTCHours() + date.getUTCMinutes() / 60
  return vectorOf(-23.4 * Math.cos(((day + 10) * 2 * Math.PI) / 365), (12 - hours) * 15)
}

function angleBetween(a: Vector, b: Vector): number {
  return Math.acos(Math.min(1, Math.max(-1, a[0] * b[0] + a[1] * b[1] + a[2] * b[2])))
}

// The point of the route at `t`, from 0 at the hub to 1 at the destination, above the ground.
function routeAt(from: Vector, to: Vector, angle: number, t: number): Vector {
  const a = Math.sin((1 - t) * angle) / Math.sin(angle)
  const b = Math.sin(t * angle) / Math.sin(angle)
  const height = 1 + (0.03 + 0.13 * angle) * Math.sin(Math.PI * t)
  return [(a * from[0] + b * to[0]) * height, (a * from[1] + b * to[1]) * height, (a * from[2] + b * to[2]) * height]
}

const ease = (t: number): number => 1 - (1 - t) ** 3
const shortest = (degrees: number): number => ((((degrees + 180) % 360) + 360) % 360) - 180

export class Globe {
  #context: CanvasRenderingContext2D
  #dots = dotsOfLand()
  #frame = 0
  #start = 0
  #last = 0
  #latitude = 24
  #longitude = -40
  #seen = new Map<number, number>()

  constructor(
    private readonly canvas: HTMLCanvasElement,
    private readonly airport: Airport,
    private readonly isStill: boolean
  ) {
    const context = canvas.getContext('2d')
    if (!context) throw new Error('This browser has no canvas.')
    this.#context = context
  }

  run(): void {
    cancelAnimationFrame(this.#frame)
    this.#last = 0
    const step = (time: number) => {
      this.#draw(time)
      this.#frame = requestAnimationFrame(step)
    }
    this.#frame = requestAnimationFrame(step)
  }

  stop(): void {
    cancelAnimationFrame(this.#frame)
  }

  #draw(time: number): void {
    this.#start ||= time
    const elapsed = this.#last ? Math.min(100, time - this.#last) : 16
    this.#last = time
    const scale = Math.min(2, window.devicePixelRatio || 1)
    const width = this.canvas.clientWidth
    const height = this.canvas.clientHeight
    if (this.canvas.width !== Math.round(width * scale) || this.canvas.height !== Math.round(height * scale)) {
      this.canvas.width = Math.round(width * scale)
      this.canvas.height = Math.round(height * scale)
    }
    const context = this.#context
    context.setTransform(scale, 0, 0, scale, 0, 0)
    context.clearRect(0, 0, width, height)

    const appear = this.isStill ? 1 : ease(Math.min(1, (time - this.#start) / 2200))
    const radius = Math.min(width, height) * 0.43 * (0.9 + 0.1 * appear)
    const x = width / 2
    const y = height / 2
    this.#turn(elapsed)

    const lat = this.#latitude * radians
    const lon = this.#longitude * radians
    const [sinLat, cosLat, sinLon, cosLon] = [Math.sin(lat), Math.cos(lat), Math.sin(lon), Math.cos(lon)]
    const project = ([vx, vy, vz]: Vector): Vector => {
      const side = vx * cosLon - vz * sinLon
      const depth = vx * sinLon + vz * cosLon
      return [x + radius * side, y - radius * (vy * cosLat - depth * sinLat), vy * sinLat + depth * cosLat]
    }

    this.#drawSphere(x, y, radius, appear)
    this.#drawLand(x, y, radius, appear, [sinLat, cosLat, sinLon, cosLon])
    if (this.airport.board) this.#drawRoutes(this.airport.board, project, x, y, radius, time)
  }

  // It drifts around the hub, or turns until the selected destination is where the aircraft doesn't hide it.
  #turn(elapsed: number): void {
    const target = this.airport.selected
    const swing = this.isStill ? 0 : Math.sin((this.#last / 1000) * 0.07)
    const [latitude, longitude] = target ? this.#facing(target.destination, target.status !== 'Departed') : [24 + 6 * swing, -22 + 42 * swing]
    const share = this.isStill ? 1 : 1 - Math.exp(-elapsed / (target ? 520 : 1500))
    this.#latitude += (latitude - this.#latitude) * share
    this.#longitude = shortest(this.#longitude + shortest(longitude - this.#longitude) * share)
  }

  // The center of the globe when `place` is in the middle, or up and to the left of the aircraft.
  #facing(place: Place, isBesideAircraft: boolean): [latitude: number, longitude: number] {
    if (!isBesideAircraft || this.canvas.clientWidth < 600) return [place.latitude * 0.8, place.longitude]
    const latitude = place.latitude * radians
    const turn = Math.asin(Math.min(0.9, 0.42 / Math.cos(latitude)))
    const [a, b] = [Math.sin(latitude), Math.cos(latitude) * Math.cos(turn)]
    const tilt = Math.acos(Math.min(1, 0.46 / Math.hypot(a, b))) - Math.atan2(b, a)
    return [Math.min(65, Math.max(-65, tilt / radians)), place.longitude + turn / radians]
  }

  #drawSphere(x: number, y: number, radius: number, appear: number): void {
    const context = this.#context
    const glow = context.createRadialGradient(x, y, radius * 0.94, x, y, radius * 1.16)
    glow.addColorStop(0, `rgba(170, 190, 196, ${0.16 * appear})`)
    glow.addColorStop(1, 'rgba(170, 190, 196, 0)')
    context.fillStyle = glow
    context.beginPath()
    context.arc(x, y, radius * 1.16, 0, 2 * Math.PI)
    context.fill()
    const body = context.createRadialGradient(x - radius * 0.35, y - radius * 0.45, radius * 0.1, x, y, radius)
    body.addColorStop(0, '#22262a')
    body.addColorStop(0.7, '#17191b')
    body.addColorStop(1, '#0f1011')
    context.fillStyle = body
    context.beginPath()
    context.arc(x, y, radius, 0, 2 * Math.PI)
    context.fill()
    context.strokeStyle = `rgba(200, 215, 220, ${0.18 * appear})`
    context.lineWidth = 1
    context.stroke()
  }

  #drawLand(x: number, y: number, radius: number, appear: number, [sinLat, cosLat, sinLon, cosLon]: [number, number, number, number]): void {
    const context = this.#context
    const dots = this.#dots
    const sun = sunAt(this.airport.now())
    const size = Math.max(1.3, radius / 170)
    const shown = dots.length * appear
    context.fillStyle = '#f3e4c4'
    for (let i = 0; i < shown; i += 3) {
      const vx = dots[i] ?? 0
      const vy = dots[i + 1] ?? 0
      const vz = dots[i + 2] ?? 0
      const depth = vx * sinLon + vz * cosLon
      const front = vy * sinLat + depth * cosLat
      if (front <= 0.02) continue
      const daylight = Math.min(1, Math.max(0, (vx * sun[0] + vy * sun[1] + vz * sun[2] + 0.12) * 3))
      context.globalAlpha = (0.2 + 0.62 * daylight) * Math.min(1, front * 2.4)
      const dot = size * (0.55 + 0.45 * front)
      context.fillRect(x + radius * (vx * cosLon - vz * sinLon) - dot / 2, y - radius * (vy * cosLat - depth * sinLat) - dot / 2, dot, dot)
    }
    context.globalAlpha = 1
  }

  #drawRoutes({ hub: home, departures }: Board, project: (point: Vector) => Vector, x: number, y: number, radius: number, time: number): void {
    const context = this.#context
    const { selected } = this.airport
    const hub = vectorOf(home.latitude, home.longitude)
    const isHidden = ([px, py, front]: Vector) => front < 0 && (px - x) ** 2 + (py - y) ** 2 < radius ** 2
    context.lineCap = 'round'
    context.textBaseline = 'middle'

    const routes = [...departures].sort((a, b) => Number(a.flight === selected?.flight) - Number(b.flight === selected?.flight))
    for (const flight of [...this.#seen.keys()]) if (!routes.some(route => route.flight === flight)) this.#seen.delete(flight)

    for (const route of routes) {
      if (!this.#seen.has(route.flight)) this.#seen.set(route.flight, time + this.#seen.size * 130)
      const drawn = this.isStill ? 1 : ease(Math.min(1, Math.max(0, (time - (this.#seen.get(route.flight) ?? time)) / 1400)))
      const isSelected = route.flight === selected?.flight
      const isDeparted = route.status === 'Departed'
      const isCancelled = route.status === 'Cancelled'
      const color = colors[route.status]
      const to = vectorOf(route.destination.latitude, route.destination.longitude)
      const angle = angleBetween(hub, to)
      const steps = Math.ceil(24 + angle * 24)
      const flown = isDeparted ? Math.min(1, Math.max(0, (this.airport.now() - Date.parse(route.departure)) / (60_000 + 20_000 * angle))) : 0

      const strength = selected && !isSelected ? 0.22 : isDeparted || isCancelled ? 0.4 : 0.66
      let before: Vector | null = null
      for (let i = 0; i <= steps * drawn; i++) {
        const point = project(routeAt(hub, to, angle, i / steps))
        if (before && !isHidden(point) && !isHidden(before) && !(isCancelled && i % 2)) {
          const isTrail = isDeparted && i / steps <= flown
          const alpha = isSelected || isTrail ? 1 : strength
          context.strokeStyle = `rgba(${color}, ${alpha * (point[2] < 0 ? 0.35 : 1)})`
          context.lineWidth = isSelected ? 2.2 : isTrail ? 1.6 : 1
          context.beginPath()
          context.moveTo(before[0], before[1])
          context.lineTo(point[0], point[1])
          context.stroke()
        }
        before = point
      }

      const end = project(to)
      if (end[2] > 0 && drawn > 0.95) this.#drawPlace(end, route.destination.code, color, isSelected, selected ? strength : 0.85, time)
      if (isDeparted && flown < 1) {
        const at = project(routeAt(hub, to, angle, flown))
        const ahead = project(routeAt(hub, to, angle, Math.min(1, flown + 0.01)))
        if (!isHidden(at)) this.#drawPlane(at, Math.atan2(ahead[1] - at[1], ahead[0] - at[0]), isSelected)
      }
    }
    const start = project(hub)
    if (start[2] > 0) this.#drawPlace(start, home.code, '243, 234, 215', false, 1, time)
  }

  #drawPlace([x, y]: Vector, code: string, color: string, isSelected: boolean, alpha: number, time: number): void {
    const context = this.#context
    context.fillStyle = `rgba(${color}, ${isSelected ? 1 : alpha})`
    context.beginPath()
    context.arc(x, y, isSelected ? 4 : 2.6, 0, 2 * Math.PI)
    context.fill()
    if (isSelected) {
      const pulse = this.isStill ? 0.4 : (time / 1800) % 1
      context.strokeStyle = `rgba(${color}, ${1 - pulse})`
      context.lineWidth = 1.5
      context.beginPath()
      context.arc(x, y, 5 + 16 * pulse, 0, 2 * Math.PI)
      context.stroke()
    }
    context.font = `${isSelected ? 700 : 400} ${isSelected ? 18 : 11}px 'B612 Mono'`
    context.strokeStyle = '#17191b'
    context.lineWidth = isSelected ? 6 : 3
    context.strokeText(code, x + (isSelected ? 14 : 8), y + 1)
    context.fillText(code, x + (isSelected ? 14 : 8), y + 1)
  }

  #drawPlane([x, y]: Vector, direction: number, isSelected: boolean): void {
    const context = this.#context
    const size = isSelected ? 9 : 6.5
    context.save()
    context.translate(x, y)
    context.rotate(direction)
    context.fillStyle = '#fff6e0'
    context.beginPath()
    for (const [px, py] of [[1, 0], [0.2, 0.16], [-0.25, 0.95], [-0.5, 0.95], [-0.25, 0.14], [-0.75, 0.1], [-1, 0.42], [-1.15, 0.42], [-1, 0], [-1.15, -0.42], [-1, -0.42], [-0.75, -0.1], [-0.25, -0.14], [-0.5, -0.95], [-0.25, -0.95], [0.2, -0.16]] as const)
      context.lineTo(px * size, py * size)
    context.closePath()
    context.fill()
    context.restore()
  }
}
