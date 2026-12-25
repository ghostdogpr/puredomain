import { passenger } from './passenger'

export type Status = 'OnTime' | 'Delayed' | 'Boarding' | 'GateClosed' | 'Departed' | 'Cancelled'
export type Sky = 'Clear' | 'Cloudy' | 'Fog' | 'Rain' | 'Snow' | 'Thunder'

export interface Place {
  code: string
  city: string
  latitude: number
  longitude: number
}

export interface Departure {
  flight: number
  destination: Place
  gate: string
  status: Status
  boarding: string
  gateCloses: string
  departure: string
  free: number
  weather?: { sky: Sky; temperature: number; gusts: number }
}

export interface Board {
  now: string
  hub: Place
  departures: Departure[]
}

export interface Seat {
  row: number
  letter: string
}

export type Booking =
  | { state: 'Reservation' | 'Aboard'; seat: Seat }
  | { state: 'Standby'; place: number }
  | { state: 'NoShow' }

export interface Flight {
  flight: number
  status: Status
  seats: (Seat & { isFree: boolean })[]
  booking?: Booking
}

export interface Notification {
  id: string
  flight: number
  kind: 'Delay' | 'Cancellation' | 'Boarding' | 'SeatFromStandby' | 'SeatLost'
  text: string
}

export const isOpen = (status?: Status): boolean => status === 'OnTime' || status === 'Delayed'

export class Rejection extends Error {}

// A new key for each click, so that a request that is sent again counts once.
function newKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('')
}

async function call<A>(method: string, path: string, body?: unknown): Promise<A> {
  const response = await fetch(`/api${path}`, {
    method,
    headers: { Passenger: passenger, 'Idempotency-Key': newKey() },
    body: body === undefined ? null : JSON.stringify(body),
    signal: AbortSignal.timeout(8000)
  })
  if (response.ok) return (await response.json()) as A
  if (response.status >= 500) throw new Error(`The server answered ${response.status}`)
  throw new Rejection(((await response.json()) as { error: string }).error)
}

export const api = {
  board: () => call<Board>('GET', '/board'),
  notifications: () => call<Notification[]>('GET', '/notifications'),
  flight: (flight: number) => call<Flight>('GET', `/flights/${flight}`),
  book: (flight: number, { row, letter }: Seat) => call<Flight>('POST', `/flights/${flight}/booking`, { row, letter }),
  giveUp: (flight: number) => call<Flight>('DELETE', `/flights/${flight}/booking`),
  joinStandby: (flight: number) => call<Flight>('POST', `/flights/${flight}/standby`),
  boardFlight: (flight: number) => call<Flight>('POST', `/flights/${flight}/boarding`)
}
