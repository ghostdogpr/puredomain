<script lang="ts">
  import { onMount } from 'svelte'
  import { prefersReducedMotion } from 'svelte/motion'
  import { MediaQuery } from 'svelte/reactivity'
  import type { Airport } from './airport.svelte'
  import type { Departure, Status } from './api'
  import { clock } from './clock'
  import { heightOf, SplitFlap, type Layout, type Line, type Tone } from './splitFlap'

  let { airport }: { airport: Airport } = $props()

  const isStill = prefersReducedMotion.current
  const wide = new MediaQuery('min-width: 1160px')
  const welcomeTime = isStill ? 0 : 1900
  const remarks: Record<Status, [text: string, tone: Tone]> = {
    OnTime: ['On time', 'plain'],
    Delayed: ['Delayed', 'amber'],
    Boarding: ['Boarding', 'green'],
    GateClosed: ['Gate closed', 'plain'],
    Departed: ['Departed', 'dim'],
    Cancelled: ['Cancelled', 'red']
  }

  let room: HTMLDivElement
  let canvas: HTMLCanvasElement
  let display: SplitFlap | null = null
  let layout = $state.raw<Layout>(measure(0))
  let isWelcome = $state(true)
  let section: HTMLElement

  const departures = $derived(isWelcome ? [] : (airport.board?.departures ?? []).slice(-layout.rows))
  const lines = $derived.by(() => {
    if (isWelcome) return message('Welcome to', 'Blackbird Air')
    if (!airport.board && airport.isDown) return message('The tower', "doesn't answer", 'Trying again')
    if (departures.length === 0) return message('The first', 'flights are', 'coming up')
    return departures.map(line)
  })

  function measure(width: number): Layout {
    if (!wide.current) {
      const columns = [5, 14, 9]
      const flapWidth = Math.floor(((width - 16) / 28) * 2) / 2
      return { columns, rows: 8, flapWidth, flapHeight: Math.round(flapWidth * 1.75), columnGap: 8, rowGap: 6 }
    }
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize)
    const flapWidth = Math.round(rem * 1.25 * 2) / 2
    return { columns: [5, 14, 7, 2, 2, 11], rows: 10, flapWidth, flapHeight: Math.round(flapWidth * 1.66), columnGap: Math.round(rem * 0.875), rowGap: Math.round(rem * 0.375) }
  }

  const isOver = (status: Status): boolean => status === 'Cancelled' || status === 'Departed'

  function line({ destination, gate, status, departure, flight, free }: Departure): Line {
    const [remark, tone] = remarks[status]
    const quiet = status === 'Departed' ? 'dim' : 'plain'
    const time = { text: clock(departure), tone: status === 'Delayed' ? 'amber' : quiet } as const
    const city = { text: destination.city.replace('.', ''), tone: quiet } as const
    if (!wide.current) return [time, city, { text: status === 'GateClosed' ? 'Closed' : remark, tone }]
    const seats = isOver(status) ? '' : String(free).padStart(2)
    return [time, city, { text: `BLK${flight}`, tone: quiet }, { text: gate, tone: quiet }, { text: seats, tone: quiet }, { text: remark, tone }]
  }

  function message(...texts: string[]): Line[] {
    const blank = Array.from({ length: Math.floor((layout.rows - texts.length) / 2) }, () => '')
    return [...blank, ...texts].map(text => [
      { text: '', tone: 'plain' },
      { text, tone: 'plain' }
    ])
  }

  function toggle({ flight }: Departure): void {
    const isSelected = airport.selected?.flight === flight
    airport.select(isSelected ? null : flight)
    // On a phone, the flight is below the board.
    if (!wide.current && !isSelected) requestAnimationFrame(() => section.nextElementSibling?.scrollIntoView({ behavior: isStill ? 'auto' : 'smooth' }))
  }

  function describe({ destination, gate, status, departure, flight, free }: Departure): string {
    return `Flight ${flight} to ${destination.city}, ${clock(departure)}, gate ${gate}, ${remarks[status][0]}${isOver(status) ? '' : `, ${free} seats free`}`
  }

  function resize(): void {
    const next = measure(room.clientWidth)
    // The address bar of a phone resizes the window too.
    if (next.flapWidth === layout.flapWidth && next.rows === layout.rows) return
    layout = next
    display?.resize(layout)
  }

  onMount(async () => {
    await document.fonts.load("600 32px 'Barlow Condensed'")
    layout = measure(room.clientWidth)
    display = new SplitFlap(canvas, layout, isStill)
    display.show(lines)
    setTimeout(() => (isWelcome = false), welcomeTime)
  })

  $effect(() => {
    const current = lines
    display?.show(current)
  })

  const columnNames = $derived(wide.current ? ['Departs', 'Destination', 'Flight', 'Gate', 'Seats', 'Remarks'] : ['Departs', 'Destination', 'Remarks'])
</script>

<svelte:window onresize={resize} />

<section class="board" aria-label="Departures" bind:this={section}>
  <div class="names" aria-hidden="true" style:gap="{layout.columnGap}px">
    {#each columnNames as name, i (name)}
      <span style:width="{(layout.columns[i] ?? 0) * layout.flapWidth}px">{name}</span>
    {/each}
  </div>
  <div class="room" bind:this={room} style:min-height="{heightOf(layout)}px">
    <canvas bind:this={canvas} aria-hidden="true"></canvas>
    <ul>
      {#each departures as departure, i (departure.flight)}
        <li style:top="{i * (layout.flapHeight + layout.rowGap)}px" style:height="{layout.flapHeight}px">
          <button
            aria-label={describe(departure)}
            aria-pressed={airport.selected?.flight === departure.flight}
            class={{ 'is-boarding': departure.status === 'Boarding' }}
            onclick={() => toggle(departure)}
          >
            <i></i><i></i>
          </button>
        </li>
      {/each}
    </ul>
  </div>
</section>

<style>
  .board {
    position: relative;
    z-index: 2;
    padding: 0.625rem 0.5rem 0.75rem;
    margin: 0 -0.5rem;
    width: calc(100% + 1rem);
    background: linear-gradient(#1b1b1b, #131313);
    border: 1px solid #2c2b29;
    border-radius: 4px;
    box-shadow:
      inset 0 1px 0 rgb(255 246 226 / 0.08),
      0 24px 60px rgb(0 0 0 / 0.55);
  }

  .names {
    display: flex;
    margin-bottom: 0.375rem;
    color: var(--quiet);
    font-size: 0.9375rem;
    line-height: 1.2;
    white-space: nowrap;
  }

  .room {
    position: relative;
  }

  canvas {
    display: block;
  }

  ul {
    position: absolute;
    inset: 0;
    list-style: none;
  }

  li {
    position: absolute;
    left: 0;
    right: 0;
  }

  button {
    position: absolute;
    inset: -3px -0.4rem;
    border-radius: 3px;
  }

  button:hover {
    background: rgb(255 240 208 / 0.07);
  }

  button[aria-pressed='true'] {
    background: rgb(255 240 208 / 0.1);
    box-shadow: 0 0 0 1.5px var(--light);
  }

  i {
    display: none;
  }

  @media (min-width: 1160px) {
    .board {
      width: max-content;
      margin: 0 0 0 -0.25rem;
      padding: 0.75rem 3.25rem 1rem 1rem;
    }

    .names {
      font-size: 1rem;
    }

    button {
      inset: -3px -2.75rem -3px -0.5rem;
    }

    i {
      display: block;
      position: absolute;
      top: 50%;
      right: 1.625rem;
      width: 0.625rem;
      height: 0.625rem;
      margin-top: -0.3125rem;
      border-radius: 50%;
      background: #2a2927;
      box-shadow: inset 0 1px 2px #000;
    }

    i + i {
      right: 0.625rem;
    }

    .is-boarding i {
      background: #86ea5c;
      box-shadow: 0 0 0.75rem #6fd04a;
      animation: lamp 1.2s steps(1) infinite;
    }

    .is-boarding i + i {
      animation-delay: -0.6s;
    }
  }

  @keyframes lamp {
    50% {
      background: #26331f;
      box-shadow: inset 0 1px 2px #000;
    }
  }

  @media (prefers-reduced-motion: reduce) {
    .is-boarding i {
      animation: none;
    }
  }
</style>
