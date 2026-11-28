import assert from 'node:assert/strict'
import test from 'node:test'

const base = process.env.MAKERFLOW_TEST_URL || 'http://localhost:8080'

const tokens = new Map()
const password = process.env.MAKERFLOW_DEMO_PASSWORD
assert.ok(password, 'Set MAKERFLOW_DEMO_PASSWORD to the test server demo password.')

async function signedIn(profile) {
  const response = await fetch(base + '/api/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: profile, password }),
  })
  assert.equal(response.status, 200)
  const cookie = response.headers.get('set-cookie')
  assert.match(cookie, /; HttpOnly; SameSite=Strict/)
  return cookie.split(';', 1)[0]
}

test('sessions require credentials and can be revoked', async () => {
  await api('/dashboard', null, undefined, 401)
  await api('/login', null, { username: 'staff', password: 'invalid' }, 401)
  const token = await signedIn('staff')
  const headers = { Cookie: token }
  assert.equal((await fetch(base + '/api/logout', {
    method: 'POST', headers: { ...headers, 'Sec-Fetch-Site': 'cross-site' },
  })).status, 403)
  assert.equal((await fetch(base + '/api/logout', { method: 'POST', headers })).status, 204)
  assert.equal((await fetch(base + '/api/dashboard', { headers })).status, 401)
})

async function api(path, profile, body, status = 200) {
  if (profile && !tokens.has(profile)) tokens.set(profile, signedIn(profile))
  const token = profile ? await tokens.get(profile) : ''
  const response = await fetch(base + '/api' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: { Cookie: token, 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const raw = await response.text()
  assert.equal(response.status, status, raw)
  return raw ? JSON.parse(raw) : undefined
}

function slot(kind, offset) {
  const start = Date.now() + offset * 3600000
  return { kind, start: new Date(start).toISOString(), end: new Date(start + 3600000).toISOString() }
}

test('concurrent booking, cancellation, and offer acceptance', async () => {
  const input = slot('Laser cutter', 24)
  const profiles = ['sam', 'alex']
  const results = await Promise.all(profiles.map(profile => api('/reservations', profile, input, 201)))
  assert.deepEqual(results.map(result => result.state).sort(), ['confirmed', 'waiting'])
  const winner = results.findIndex(result => result.state === 'confirmed')
  const waiting = profiles[1 - winner]
  await api('/reservations/' + results[winner].id + '/cancel', waiting, {}, 409)
  await api('/reservations/' + results[winner].id + '/cancel', profiles[winner], {}, 204)
  const offer = (await api('/dashboard', waiting)).waitlist.find(entry => entry.kind === input.kind)
  assert.equal(offer.state, 'offered')
  assert.ok(Date.parse(offer.expires_at) > Date.now())
  await api('/waitlist/' + offer.id + '/accept', waiting, {}, 204)
  assert.ok((await api('/dashboard', waiting)).reservations.some(item => item.kind === input.kind))
})

test('one booking is reassigned and another waitlisted after a machine outage', async () => {
  const first = slot('FDM printer', 26)
  const second = slot('FDM printer', 28)
  const booking = await api('/reservations', 'sam', first, 201)
  await api('/reservations', 'sam', second, 201)
  await api('/reservations', 'alex', second, 201)
  const before = await api('/dashboard', 'staff')
  const machine = before.equipment.find(item => item.name === booking.equipment)
  await api('/equipment/' + machine.id + '/status', 'sam', { online: false, reason: 'Maintenance test' }, 403)
  const affected = await api('/equipment/' + machine.id + '/affected', 'staff')
  assert.equal(affected.length, 2)
  const recovered = await api('/equipment/' + machine.id + '/status', 'staff', { online: false, reason: 'Maintenance test' })
  assert.deepEqual(recovered, { reassigned: 1, waitlisted: 1, interrupted: 0 })
  const after = await api('/dashboard', 'sam')
  const reassigned = after.reservations.find(item => item.id === booking.id)
  assert.equal(Date.parse(reassigned.start), Date.parse(first.start))
  assert.equal(Date.parse(reassigned.end), Date.parse(first.end))
  assert.notEqual(after.reservations.find(item => item.id === booking.id).name, booking.equipment)
  assert.equal(after.waitlist.find(item => item.kind === 'FDM printer').state, 'waiting')
  const notification = after.notifications.find(item => item.message.includes('priority'))
  assert.ok(notification)
  assert.ok((await api('/dashboard', 'sam')).notifications.some(item => item.id === notification.id))
  assert.ok(!(await api('/dashboard', 'alex')).notifications.some(item => item.id === notification.id))
  const audit = await api('/staff', 'staff')
  assert.ok(audit.changes.some(item => item.reservation_id === booking.id && item.outcome === 'reassigned'))
  await api('/equipment/' + machine.id + '/status', 'staff', { online: true })
  assert.equal((await api('/dashboard', 'sam')).waitlist.find(item => item.kind === 'FDM printer').state, 'offered')
})

test('availability, input validation, and staff waitlist controls', async () => {
  const body = { name: 'Demo lathe', kind: 'Lathe', details: 'Test lathe' }
  await api('/equipment', 'sam', body, 403)
  await api('/staff', 'sam', undefined, 403)
  const machine = await api('/equipment', 'staff', body, 201)
  await api('/equipment/' + machine.id, 'staff', { ...body, details: 'Updated details' })
  const input = slot(body.kind, 36)
  const params = new URLSearchParams({ start: input.start, end: input.end })
  const availability = () => api('/availability?' + params, 'sam')
  assert.ok((await availability()).find(item => item.id === machine.id).available)
  await api('/reservations', 'sam', { ...input, end: input.start }, 400)
  await api('/reservations', 'sam', input, 201)
  assert.equal((await availability()).find(item => item.id === machine.id).available, false)
  await api('/reservations', 'alex', input, 201)
  const entry = (await api('/dashboard', 'alex')).waitlist.find(item => item.kind === body.kind)
  await api('/waitlist/' + entry.id + '/remove', 'sam', {}, 409)
  await api('/staff/waitlist/' + entry.id + '/remove', 'staff', {}, 204)
  assert.equal((await api('/dashboard', 'alex')).waitlist.find(item => item.id === entry.id).state, 'withdrawn')
})

test('staff reassignment enforces compatibility and keeps the original time', async () => {
  const request = slot('FDM printer', 46)
  const original = await api('/reservations', 'jordan', request, 201)
  const blocker = await api('/reservations', 'alex', request, 201)
  const { equipment } = await api('/dashboard', 'staff')
  const replacement = equipment.find(item => item.name === blocker.equipment)
  const incompatible = equipment.find(item => item.kind === 'Resin printer')
  const path = '/staff/reservations/' + original.id + '/reassign'
  const move = equipmentId => ({ equipmentId, reason: 'Maintenance rotation' })
  await api(path, 'jordan', move(replacement.id), 403)
  await api(path, 'staff', move(incompatible.id), 409)
  await api(path, 'staff', move(replacement.id), 409)
  await api('/staff/reservations/' + blocker.id + '/cancel', 'staff', {}, 204)
  await api(path, 'staff', move(replacement.id), 204)
  const booking = (await api('/dashboard', 'jordan')).reservations.find(item => item.id === original.id)
  assert.equal(booking.name, replacement.name)
  assert.equal(Date.parse(booking.start), Date.parse(request.start))
  assert.equal(Date.parse(booking.end), Date.parse(request.end))
})
