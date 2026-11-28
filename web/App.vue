<script setup>
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'

const dashboard = ref({ equipment: [], reservations: [], waitlist: [], notifications: [] })
const viewer = ref(null)
const demo = ref(false)
const username = ref('')
const password = ref('')
const search = ref('')
const matching = computed(() => dashboard.value.equipment.filter(item =>
  (item.name + ' ' + item.kind).toLowerCase().includes(search.value.trim().toLowerCase())))
const availability = ref(null)
const operations = ref({ reservations: [], changes: [], waitlist: [] })
const outage = ref(null)
const reason = ref('')
const equipmentForm = ref(null)
const reassignment = ref(null)
const kind = ref('')
const message = ref('')
const error = ref('')
const busy = ref(false)
const loaded = ref(false)
let requestVersion = 0
let refreshTimer

function localInput(date) {
  return new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16)
}
const tomorrow = new Date()
tomorrow.setDate(tomorrow.getDate() + 1)
tomorrow.setHours(14, 0, 0, 0)
const start = ref(localInput(tomorrow))
const end = ref(localInput(new Date(tomorrow.getTime() + 3600000)))
const isStaff = computed(() => viewer.value?.role === 'staff')
watch([start, end], () => { availability.value = null })
const types = computed(() => [...new Set(dashboard.value.equipment.map(item => item.kind))])
const countOnline = computed(() => dashboard.value.equipment.filter(item => item.online).length)
const dateTime = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' })

function format(value) {
  return value ? dateTime.format(new Date(value)) : ''
}

async function request(path, options = {}) {
  const { method = 'GET', body, optionalSession = false } = options
  const response = await fetch('/api' + path, {
    method,
    headers: body ? { 'Content-Type': 'application/json' } : {},
    body: body ? JSON.stringify(body) : undefined,
  })
  if (response.status === 204) return
  if (response.status === 401 && path !== '/login') {
    clearSession()
    if (optionalSession) return null
  }
  const result = await response.json().catch(() => ({}))
  if (!response.ok) throw new Error(result.error || 'The request could not be completed.')
  return result
}

async function refresh() {
  const version = ++requestVersion
  try {
    const data = await request('/dashboard')
    if (version !== requestVersion) return
    dashboard.value = data
    if (isStaff.value) {
      const data = await request('/staff')
      if (version !== requestVersion) return
      operations.value = data
    }
    if (!kind.value && types.value.length) kind.value = types.value[0]
    loaded.value = true
    if (error.value === 'Could not load the dashboard.') error.value = ''
  } catch {
    if (version === requestVersion) error.value = 'Could not load the dashboard.'
  }
}

function clearSession() {
  ++requestVersion
  viewer.value = null
  loaded.value = false
  availability.value = null
  outage.value = null
  equipmentForm.value = null
  reassignment.value = null
  kind.value = ''
  dashboard.value = { equipment: [], reservations: [], history: [], waitlist: [], notifications: [] }
  operations.value = { reservations: [], changes: [], waitlist: [] }
}

function login() {
  return mutate(async () => {
    const result = await request('/login', { method: 'POST', body: { username: username.value, password: password.value } })
    password.value = ''
    viewer.value = result
    return 'Signed in.'
  })
}

async function logout() {
  await mutate(async () => {
    await request('/logout', { method: 'POST' })
    clearSession()
    return 'Signed out.'
  })
}

function slot() {
  return { start: new Date(start.value).toISOString(), end: new Date(end.value).toISOString() }
}

function checkAvailability() {
  return mutate(async () => {
    const requested = slot()
    const data = await request('/availability?' + new URLSearchParams(requested))
    if (requested.start === slot().start && requested.end === slot().end) {
      availability.value = Object.fromEntries(data.map(item => [item.id, item.available]))
    }
    return 'Availability checked for the selected time.'
  })
}

function removeWaitlist(id, staff = false) {
  return mutate(async () => {
    await request((staff ? '/staff' : '') + '/waitlist/' + id + '/remove', { method: 'POST' })
    return 'Waitlist entry removed.'
  })
}

function reviewOutage(item) {
  return mutate(async () => {
    outage.value = { item, affected: await request('/equipment/' + item.id + '/affected') }
    reason.value = ''
    return ''
  })
}

function reassign() {
  return mutate(async () => {
    const { id, equipmentId, reason } = reassignment.value
    await request('/staff/reservations/' + id + '/reassign', { method: 'POST', body: { equipmentId, reason } })
    reassignment.value = null
    return 'Reservation reassigned at its original time.'
  })
}

function saveEquipment() {
  return mutate(async () => {
    const { id, name, kind, details } = equipmentForm.value
    await request('/equipment' + (id ? '/' + id : ''), { method: 'POST', body: { name, kind, details } })
    equipmentForm.value = null
    return 'Equipment saved.'
  })
}

async function mutate(action) {
  busy.value = true
  message.value = ''
  error.value = ''
  try {
    message.value = await action()
    if (viewer.value) await refresh()
  } catch (failure) {
    error.value = failure.message
  } finally {
    busy.value = false
  }
}

function book() {
  return mutate(async () => {
    const result = await request('/reservations', {
      method: 'POST',
      body: { kind: kind.value, ...slot() },
    })
    availability.value = null
    return result.state === 'confirmed' ? 'Reserved ' + result.equipment + '.' : 'No compatible equipment was free. You joined the waitlist.'
  })
}

function cancel(id, staff = false) {
  return mutate(async () => {
    await request((staff ? '/staff' : '') + '/reservations/' + id + '/cancel', { method: 'POST' })
    availability.value = null
    return 'Reservation canceled.'
  })
}

function accept(id) {
  return mutate(async () => {
    await request('/waitlist/' + id + '/accept', { method: 'POST' })
    availability.value = null
    return 'Offer accepted. Your reservation is confirmed.'
  })
}

function setStatus(item) {
  return mutate(async () => {
    const result = await request('/equipment/' + item.id + '/status', {
      method: 'POST',
      body: { online: !item.online, reason: reason.value },
    })
    outage.value = null
    availability.value = null
    return item.online
      ? `${item.name} is offline. ${result.reassigned} reassigned, ${result.waitlisted} waitlisted, ${result.interrupted} interrupted.`
      : item.name + ' is back online.'
  })
}

onMounted(async () => {
  refreshTimer = setInterval(() => { if (viewer.value && !busy.value) refresh() }, 5000)
  try {
    demo.value = (await request('/config')).demo
    viewer.value = await request('/me', { optionalSession: true })
    if (viewer.value) await refresh()
  } catch (failure) {
    error.value = failure.message
  }
})
onUnmounted(() => clearInterval(refreshTimer))
</script>

<template>
  <header class="topbar">
    <div class="wordmark"><span class="brand-dot" aria-hidden="true"></span> MakerFlow</div>
    <button v-if="viewer" class="secondary" :disabled="busy" @click="logout">Sign out · {{ viewer.username }}</button>
  </header>
  <main>
    <p v-if="demo" class="notice">Demo workspace · Equipment and accounts are sample data.</p>
    <p v-if="message" class="notice" role="status">{{ message }}</p>
    <p v-if="error" class="notice failure" role="alert">{{ error }}</p>
    <section v-if="!viewer" class="panel login">
      <h1>Makerspace reservations</h1>
      <p class="hint">Sign in to check equipment availability and manage your reservations.</p>
      <form @submit.prevent="login">
        <label>Username<input v-model.trim="username" autocomplete="username" required></label>
        <label>Password<input v-model="password" type="password" autocomplete="current-password" required></label>
        <button :disabled="busy">{{ busy ? 'Signing in…' : 'Sign in' }}</button>
      </form>
    </section>
    <template v-else>
    <div class="intro">
      <div><p class="section-label">MAKERSPACE</p><h1>{{ isStaff ? 'Equipment operations' : 'Reserve equipment' }}</h1></div>
      <p v-if="loaded" class="availability"><span class="live-dot"></span>{{ countOnline }} of {{ dashboard.equipment.length }} machines online</p>
    </div>
    <p v-if="!loaded && !error" role="status">Loading equipment…</p>
    <template v-if="loaded">
      <div class="catalog-controls">
        <label>Find equipment<input v-model="search" type="search" placeholder="Search by name or type"></label>
        <button v-if="isStaff" class="secondary" @click="equipmentForm = { name: '', kind: '', details: '' }">Add equipment</button>
      </div>
      <p v-if="!matching.length" class="hint">No equipment matches this search.</p>
      <div class="equipment-grid">
        <article v-for="item in matching" :key="item.id" class="machine">
          <div class="machine-title"><span class="machine-icon" aria-hidden="true">{{ item.kind === 'Laser cutter' ? '✦' : '▣' }}</span><span class="status" :class="{ offline: !item.online }">{{ item.online ? 'Online' : 'Out of service' }}</span></div>
          <h2>{{ item.name }}</h2><p>{{ item.kind }}</p>
          <p v-if="item.details">{{ item.details }}</p>
          <p v-if="item.outage_reason">{{ item.outage_reason }}</p>
          <p v-if="availability && item.online" class="slot-status">{{ availability[item.id] ? 'Free for selected time' : 'Unavailable for selected time' }}</p>
          <button v-if="!isStaff" class="secondary" :disabled="busy" @click="kind = item.kind">Select {{ item.kind }}</button>
          <div v-else class="actions">
            <button class="secondary" :disabled="busy" @click="equipmentForm = { ...item }">Edit</button>
            <button class="secondary" :disabled="busy" @click="item.online ? reviewOutage(item) : setStatus(item)">{{ item.online ? 'Report outage' : 'Restore service' }}</button>
          </div>
        </article>
      </div>
      <div v-if="!isStaff" class="workspace">
        <section class="panel">
          <h2>Book a session</h2>
          <form @submit.prevent="book">
            <label>Equipment type<select v-model="kind" required><option v-for="type in types" :key="type">{{ type }}</option></select></label>
            <label>Starts<input v-model="start" type="datetime-local" required></label>
            <label>Ends<input v-model="end" type="datetime-local" required></label>
            <p class="hint">If all compatible machines are booked, we’ll add you to the waitlist.</p>
            <div class="actions">
              <button type="button" class="secondary" :disabled="busy || !start || !end" @click="checkAvailability">Check availability</button>
              <button :disabled="busy || !kind">Request reservation</button>
            </div>
          </form>
        </section>
        <div class="activity">
          <section class="panel">
            <h2>Upcoming and active reservations</h2>
            <p v-if="!dashboard.reservations.length" class="hint">No active reservations.</p>
            <ul v-else class="entries">
              <li v-for="item in dashboard.reservations" :key="item.id">
                <div><strong>{{ item.name }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small></div>
                <button class="secondary" v-if="new Date(item.start) > new Date()" :disabled="busy" @click="cancel(item.id)">Cancel</button>
              </li>
            </ul>
          </section>
          <section class="panel">
            <h2>Reservation history</h2>
            <p v-if="!dashboard.history.length" class="hint">Your past and canceled reservations will appear here.</p>
            <ul v-else class="entries"><li v-for="item in dashboard.history" :key="item.id">
              <div><strong>{{ item.name }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small></div>
              <span class="status">{{ item.state }}</span>
            </li></ul>
          </section>
          <section class="panel">
            <h2>Waitlist</h2>
            <p v-if="!dashboard.waitlist.length" class="hint">No waitlist entries.</p>
            <ul v-else class="entries">
              <li v-for="item in dashboard.waitlist" :key="item.id">
                <div><strong>{{ item.name || item.kind }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small>
                <small>{{ item.state === 'offered' ? 'Claim by ' + format(item.expires_at) : item.state === 'waiting' ? 'Waiting for a slot' : item.state }}</small></div>
                <div class="actions">
                  <button v-if="item.state === 'offered'" :disabled="busy" @click="accept(item.id)">Claim slot</button>
                  <button v-if="['waiting', 'offered'].includes(item.state)" class="secondary" :disabled="busy" @click="removeWaitlist(item.id)">Leave</button>
                </div>
              </li>
            </ul>
          </section>
          <section class="panel">
            <h2>Notifications</h2>
            <p v-if="!dashboard.notifications.length" class="hint">No notifications yet.</p>
            <ul v-else class="entries">
              <li v-for="item in dashboard.notifications" :key="item.id"><div>{{ item.message }}<small>{{ format(item.created_at) }}</small></div></li>
            </ul>
          </section>
        </div>
      </div>
      <div v-else class="staff-panels">
        <section v-if="equipmentForm" class="panel">
          <h2>{{ equipmentForm.id ? 'Edit equipment' : 'Add equipment' }}</h2>
          <form @submit.prevent="saveEquipment">
            <label>Name<input v-model.trim="equipmentForm.name" maxlength="100" required></label>
            <label>Compatibility type<input v-model.trim="equipmentForm.kind" maxlength="80" :disabled="!!equipmentForm.id" required></label>
            <label>Details<textarea v-model.trim="equipmentForm.details" maxlength="400"></textarea></label>
            <div class="actions"><button :disabled="busy">Save equipment</button><button type="button" class="secondary" @click="equipmentForm = null">Close</button></div>
          </form>
        </section>
        <section v-if="outage" class="panel">
          <h2>Outage review · {{ outage.item.name }}</h2>
          <p class="hint">Future bookings move to a compatible machine at the same time or receive waitlist priority. Active sessions are marked interrupted.</p>
          <p v-if="!outage.affected.length" class="hint">No current or upcoming reservations are affected.</p>
          <ul v-else class="entries"><li v-for="item in outage.affected" :key="item.id">
            <div><strong>{{ item.member }} · {{ item.state }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small></div>
          </li></ul>
          <form @submit.prevent="setStatus(outage.item)">
            <label>Outage reason<input v-model.trim="reason" maxlength="300" required></label>
            <div class="actions"><button :disabled="busy">Take equipment offline</button><button type="button" class="secondary" @click="outage = null">Close</button></div>
          </form>
        </section>
        <section class="panel">
          <h2>Reservations</h2>
          <p v-if="!operations.reservations.length" class="hint">No active or upcoming reservations.</p>
          <ul v-else class="entries"><li v-for="item in operations.reservations" :key="item.id">
            <div><strong>{{ item.name }} · {{ item.member }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small></div>
            <div v-if="new Date(item.start) > new Date()" class="actions">
              <button class="secondary" :disabled="busy" @click="reassignment = { ...item, equipmentId: '', reason: '' }">Reassign</button>
              <button class="secondary" :disabled="busy" @click="cancel(item.id, true)">Cancel</button>
            </div>
          </li></ul>
        </section>
        <section v-if="reassignment" class="panel">
            <h2>Reassign reservation · {{ reassignment.member }}</h2>
            <p class="hint">{{ format(reassignment.start) }} – {{ format(reassignment.end) }} · Original time is retained.</p>
            <form @submit.prevent="reassign">
              <label>Replacement machine
                <select v-model="reassignment.equipmentId" required>
                  <option value="" disabled>Choose a compatible machine</option>
                  <option v-for="machine in dashboard.equipment.filter(item => item.online && item.kind === reassignment.kind && item.id !== reassignment.equipment_id)" :key="machine.id" :value="machine.id">{{ machine.name }}</option>
                </select>
              </label>
              <label>Reason<input v-model.trim="reassignment.reason" maxlength="300" required></label>
              <div class="actions"><button :disabled="busy || !reassignment.equipmentId">Reassign</button><button type="button" class="secondary" @click="reassignment = null">Close</button></div>
            </form>
        </section>
        <section class="panel">
          <h2>Waitlist queue</h2>
          <p v-if="!operations.waitlist.length" class="hint">No active waitlist entries.</p>
          <ul v-else class="entries"><li v-for="item in operations.waitlist" :key="item.id">
            <div><strong>{{ item.kind }} · {{ item.member }}</strong><small>{{ format(item.start) }} – {{ format(item.end) }}</small>
              <small>{{ item.state }}{{ item.recovery ? ' · outage priority' : '' }}{{ item.expires_at ? ' · expires ' + format(item.expires_at) : '' }}</small></div>
            <button class="secondary" :disabled="busy" @click="removeWaitlist(item.id, true)">Remove</button>
          </li></ul>
        </section>
        <section class="panel">
          <h2>Reservation changes</h2>
          <p v-if="!operations.changes.length" class="hint">No reservation changes recorded.</p>
          <ul v-else class="entries"><li v-for="item in operations.changes" :key="item.id">
            <div><strong>{{ item.member }} · {{ item.outcome }}</strong>
              <small>{{ item.from_equipment }}{{ item.to_equipment ? ' → ' + item.to_equipment : '' }} · {{ format(item.start) }} – {{ format(item.end) }}</small>
              <small>{{ item.reason }} · {{ item.actor }} · {{ format(item.created_at) }}</small></div>
          </li></ul>
        </section>
      </div>
    </template>
    </template>
  </main>
</template>
