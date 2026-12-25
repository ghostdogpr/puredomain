<script lang="ts">
  import type { Airport } from './airport.svelte'
  import { isOpen, type Departure, type Sky } from './api'
  import { clock, countdown } from './clock'
  import Pass from './Pass.svelte'

  let { airport }: { airport: Airport } = $props()

  const skies: Record<Sky, string> = { Clear: 'clear sky', Cloudy: 'clouds', Fog: 'fog', Rain: 'rain', Snow: 'snow', Thunder: 'thunderstorm' }

  const departure = $derived(airport.selected)
  const flight = $derived(airport.flight)
  const status = $derived(flight?.status ?? departure?.status)
  const booking = $derived(flight?.booking)
  const free = $derived(flight?.seats.filter(seat => seat.isFree).length ?? 0)
  const [next] = $derived((airport.board?.departures ?? []).filter(({ status }) => isOpen(status)).sort((a, b) => Date.parse(a.boarding) - Date.parse(b.boarding)))

  function clockOf(departure: Departure): { label: string; value: string } {
    switch (status) {
      case 'Boarding':
        return { label: 'Gate closes in', value: countdown(Date.parse(departure.gateCloses) - airport.time) }
      case 'GateClosed':
        return { label: 'Departs in', value: countdown(Date.parse(departure.departure) - airport.time) }
      case 'Departed':
        return { label: 'Left at', value: clock(departure.departure) }
      case 'Cancelled':
        return { label: 'Cancelled', value: clock(departure.departure) }
      default:
        return { label: 'Boards in', value: countdown(Date.parse(departure.boarding) - airport.time) }
    }
  }
</script>

{#if departure}
  {const timer = $derived(clockOf(departure))}
  <section aria-label="Flight {departure.flight} to {departure.destination.city}">
    <div class="flight">
      <div>
        <h2>{departure.destination.city}</h2>
        <p>
          Flight {departure.flight}, gate {departure.gate}{#if departure.weather}, {departure.weather.temperature}°C and {skies[departure.weather.sky]}, gusts of {departure.weather.gusts}&nbsp;km/h{/if}
        </p>
      </div>
      <p class="countdown" data-status={status}>
        {timer.label}
        <strong>{timer.value}</strong>
      </p>
    </div>
    <div class="desk">
      {#if flight && booking}
        {#key flight.flight}<Pass {airport} {departure} {booking} status={flight.status} />{/key}
      {:else if flight && isOpen(status) && free > 0}
        <p class="hint">Pick your seat in the cabin. <span>{free} of {flight.seats.length} are free.</span></p>
      {:else if flight && isOpen(status)}
        <p class="hint">Every seat is taken. <span>If someone gives theirs up, or doesn’t show up at the gate, it goes to the first on standby.</span></p>
        <button class="action" disabled={airport.isBusy} onclick={airport.joinStandby}>Join standby</button>
      {:else if status === 'Boarding'}
        <p class="hint">This flight is boarding. <span>It takes no more bookings.</span></p>
      {:else if status === 'Cancelled'}
        <p class="hint">This flight doesn’t leave today. <span>The weather in {departure.destination.city} is too dangerous.</span></p>
      {:else if status === 'GateClosed'}
        <p class="hint">The gate is closed. <span>The aircraft is about to leave.</span></p>
      {:else if status === 'Departed'}
        <p class="hint">On its way to {departure.destination.city}.</p>
      {/if}
    </div>
  </section>
{:else if next}
  <section class="idle">
    <h2>Where to?</h2>
    <p class="hint">Choose a flight on the board. <span>{next.destination.city} boards next, at gate {next.gate}.</span></p>
  </section>
{/if}

<style>
  .flight {
    display: flex;
    flex-wrap: wrap;
    align-items: end;
    justify-content: space-between;
    gap: 0.75rem 1.5rem;
  }

  h2 {
    font-size: 3rem;
    font-weight: 700;
    line-height: 0.95;
    letter-spacing: -0.005em;
  }

  p {
    color: var(--quiet);
  }

  h2 + p {
    margin-top: 0.375rem;
  }

  .countdown {
    line-height: 1.1;
    white-space: nowrap;
  }

  .countdown strong {
    display: block;
    color: var(--light);
    font-size: 3rem;
    font-weight: 700;
    line-height: 0.95;
    font-variant-numeric: tabular-nums;
  }

  .countdown[data-status='Boarding'] strong {
    color: #7fd957;
  }

  .countdown[data-status='Delayed'] strong {
    color: var(--amber);
  }

  .countdown[data-status='Cancelled'] strong {
    color: var(--red);
    text-decoration: line-through;
    text-decoration-thickness: 0.09em;
  }

  .desk {
    margin-top: 1rem;
  }

  .hint {
    max-width: 34rem;
    text-wrap: balance;
    color: var(--light);
    font-size: 1.375rem;
    line-height: 1.3;
  }

  .hint span {
    color: var(--quiet);
  }

  .action {
    margin-top: 0.875rem;
    padding: 0.625rem 1.25rem 0.6875rem;
    color: var(--ink);
    background: var(--light);
    border-radius: 3px;
    font-size: 1.25rem;
    font-weight: 600;
    line-height: 1.2;
  }

  .action:hover {
    background: #fff;
  }

  .idle .hint {
    margin-top: 0.625rem;
  }

  @media (min-width: 1160px) {
    h2 {
      font-size: 4.75rem;
    }

    .idle h2 {
      margin-top: 2rem;
      font-size: 9rem;
    }

    .hint {
      max-width: 40rem;
      font-size: 1.75rem;
      line-height: 1.2;
    }

    .countdown {
      text-align: right;
    }

    .countdown strong {
      font-size: 4rem;
    }
  }
</style>
