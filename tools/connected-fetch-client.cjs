const assert = require('node:assert/strict')
const path = require('node:path')
const [moduleDirectory, port, role] = process.argv.slice(2)
const allowed = role === 'operator'
const protocol = require(path.resolve(moduleDirectory))
const client = protocol.createClient({
  host: '127.0.0.1',
  port: Number(port),
  username: allowed ? 'FailGuardProbe' : 'FailGuardGuest',
  auth: 'offline',
  version: '26.3'
})

const fields = ['Version', 'Server role', 'Cluster health', 'Connected nodes', 'Replication latency',
  'Replication  ', 'Database', 'Uptime', 'Protected players', 'Failover readiness', 'Last failover']
const seen = new Set()
const colors = new Set()
let denied = false
let passed = false
const timeout = setTimeout(() => finish(new Error('Timed out waiting for fetch response')), 15000)

function finish (error) {
  if (passed) return
  passed = true
  clearTimeout(timeout)
  if (error) {
    console.error(error.message)
    process.exitCode = 1
  } else {
    console.log(allowed ? 'Authorized chat output and tab completion verified' : 'Unauthorized fetch denied')
  }
  client.end()
}

client.on('error', finish)
client.on('end', reason => finish(new Error('Disconnected before fetch verification: ' + reason)))
client.once('position', packet => {
  client.write('teleport_confirm', {
    teleportId: packet.teleportId, x: packet.x, y: packet.y, z: packet.z, yRot: packet.yaw, xRot: packet.pitch
  })
  if (allowed) client.write('tab_complete', { transactionId: 1, text: '/fg fe' })
  else client.write('chat_command', { command: 'failguard fetch' })
})
client.on('tab_complete', packet => {
  if (!allowed || packet.transactionId !== 1) return
  assert.ok(packet.matches.some(value => value.match === 'fetch'), 'missing fetch tab suggestion')
  client.write('chat_command', { command: 'fg fetch' })
})
client.on('system_chat', packet => {
  const text = JSON.stringify(packet)
  if (text.includes('Protected players') && !allowed) {
    finish(new Error('Unprivileged player received diagnostics'))
    return
  }
  if (!allowed) {
    if (!denied && /unknown|permission/i.test(text)) {
      denied = true
      setTimeout(() => finish(), 250)
    }
    return
  }
  for (const field of fields) {
    if (text.includes(field)) seen.add(field)
  }
  for (const color of ['#7025ef', '#bb8cf8']) {
    if (text.toLowerCase().includes(color)) colors.add(color)
  }
  if (text.includes('Protected players')) assert.ok(text.includes('0 of 1 online'))
  if (text.includes('Replication latency')) assert.ok(text.includes('No samples'))
  if (seen.size === fields.length) {
    assert.equal(colors.size, 2, 'missing a violet brand color on the wire')
    finish()
  }
})
