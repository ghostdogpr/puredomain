const first = 'Ada Aiko Amara Anouk Bruno Camila Chidi Clara Dario Elif Emil Farah Felix Hana Hugo Ines Isla Ivo Jonas Kofi Lena Leo Lucia Mael Malik Mina Nadia Noor Omar Otto Paulo Petra Ravi Rosa Sofia Tariq Tomas Vera Yara Zoe'.split(' ')
const last = 'Abara Almeida Andersen Baker Bianchi Castro Costa Demir Dubois Eriksen Farouk Fischer Garcia Haddad Hansen Ibrahim Ito Jensen Kaya Kim Kowalski Lindqvist Marino Mensah Moreau Nakamura Novak Okafor Okonkwo Park Pereira Rossi Santos Sato Silva Singh Tanaka Vargas Weber Yilmaz'.split(' ')
const letters = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'.split('')

function pick(names: string[]): string {
  return names[(crypto.getRandomValues(new Uint32Array(1))[0] ?? 0) % names.length] ?? ''
}

function newName(): string {
  return `${pick(first)} ${pick(letters)}. ${pick(last)}`
}

// The browser keeps the name, so that the passenger finds their bookings again.
function savedName(): string {
  try {
    const name = localStorage.getItem('passenger') ?? newName()
    localStorage.setItem('passenger', name)
    return name
  } catch {
    return newName()
  }
}

export const passenger = savedName()
