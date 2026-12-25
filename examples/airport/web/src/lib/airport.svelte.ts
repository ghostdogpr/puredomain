import { api, Rejection, type Board, type Departure, type Flight, type Seat } from './api'

export interface Notice {
  id: string
  flight: number | null
  text: string
  isBad: boolean
}

const pollInterval = 1000
const noticeTime = 9000

export class Airport {
  board = $state.raw<Board | null>(null)
  flight = $state.raw<Flight | null>(null)
  isDown = $state(false)
  isBusy = $state(false)
  notices = $state<Notice[]>([])
  selected = $state.raw<Departure | null>(null)
  time = $state(Date.now())

  #clockOffset = 0
  #seen: Set<string> | null = null
  #isOpen = false
  #requests = 0
  #rejections = 0
  #wanted = Number(location.hash.slice(1)) || null

  now = (): number => Date.now() + this.#clockOffset

  start(): () => void {
    this.#isOpen = true
    void this.#watch()
    const ticks = setInterval(() => {
      if (!document.hidden) this.time = this.now()
    }, 200)
    return () => {
      this.#isOpen = false
      clearInterval(ticks)
    }
  }

  select(flight: number | null): void {
    const before = this.selected
    this.selected = this.board?.departures.find(departure => departure.flight === flight) ?? null
    if (this.selected?.flight === before?.flight) return
    this.flight = null
    this.#requests++
    history.replaceState(null, '', this.selected ? `#${this.selected.flight}` : location.pathname)
    void this.#loadFlight().catch(() => {})
  }

  book = (seat: Seat) => this.#ask(flight => api.book(flight, seat))
  joinStandby = () => this.#ask(api.joinStandby)
  giveUp = () => this.#ask(api.giveUp)
  boardFlight = () => this.#ask(api.boardFlight)

  dismiss(id: string): void {
    this.notices = this.notices.filter(notice => notice.id !== id)
  }

  async #watch(): Promise<void> {
    while (this.#isOpen) {
      await this.#poll()
      await new Promise(resolve => setTimeout(resolve, pollInterval))
      if (document.hidden) await new Promise(resolve => document.addEventListener('visibilitychange', resolve, { once: true }))
    }
  }

  async #poll(): Promise<void> {
    try {
      this.board = await api.board()
      this.#clockOffset = Date.parse(this.board.now) - Date.now()
      this.select(this.#wanted ?? this.selected?.flight ?? null)
      this.#wanted = null
      await this.#loadFlight()
      await this.#loadNotices()
      this.isDown = false
    } catch {
      this.isDown = true
    }
  }

  async #loadFlight(): Promise<void> {
    const wanted = this.selected?.flight
    if (wanted === undefined || this.isBusy) return
    await this.#show(api.flight(wanted))
  }

  // Only the answer to the latest request counts.
  async #show(answer: Promise<Flight>): Promise<void> {
    const request = ++this.#requests
    const flight = await answer
    if (request === this.#requests) this.flight = flight
  }

  // The notifications that arrived before the page was opened aren't shown again.
  async #loadNotices(): Promise<void> {
    const notifications = await api.notifications()
    const seen = this.#seen
    if (seen)
      for (const { id, flight, kind, text } of notifications)
        if (!seen.has(id)) this.#notify({ id, flight, text, isBad: kind === 'Cancellation' || kind === 'SeatLost' })
    this.#seen = new Set(notifications.map(notification => notification.id))
  }

  async #ask(request: (flight: number) => Promise<Flight>): Promise<void> {
    const wanted = this.selected?.flight
    if (wanted === undefined || this.isBusy) return
    this.isBusy = true
    this.notices = this.notices.filter(notice => notice.flight !== null)
    try {
      await this.#show(request(wanted))
    } catch (error) {
      const text = error instanceof Rejection ? error.message : 'The tower doesn’t answer. Try again in a moment.'
      if (this.selected?.flight === wanted) this.#notify({ id: `rejection-${++this.#rejections}`, flight: null, text, isBad: true })
    } finally {
      this.isBusy = false
      void this.#loadFlight().catch(() => {})
    }
  }

  #notify(notice: Notice): void {
    this.notices = [notice, ...this.notices].slice(0, 3)
    window.setTimeout(() => this.dismiss(notice.id), noticeTime)
  }
}
