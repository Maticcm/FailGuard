const assert = require('node:assert/strict')
const path = require('node:path')
const [moduleDirectory, port, direction] = process.argv.slice(2)
const protocol = require(path.resolve(moduleDirectory))
const deposit = direction === 'deposit'
const client = protocol.createClient({
  host: '127.0.0.1',
  port: Number(port),
  username: 'FailGuardProbe',
  auth: 'offline',
  version: '26.3'
})

let windowId
let clicked = false
let passed = false
let failed = false
let sourceItem
let recipeUpdates = 0
let advancementUpdates = 0
let items
const deadline = setTimeout(() => fail(new Error('Connected transfer timed out')), 20000)

function fail (error) {
  if (passed || failed) return
  failed = true
  clearTimeout(deadline)
  console.error(error.message)
  process.exitCode = 1
  client.end()
}

client.on('error', fail)
client.on('end', reason => {
  if (!passed) fail(new Error('Connection ended before transfer: ' + reason))
})
client.on('position', packet => {
  client.write('teleport_confirm', {
    teleportId: packet.teleportId,
    x: packet.x, y: packet.y, z: packet.z, yRot: packet.yaw, xRot: packet.pitch
  })
})
client.on('open_window', packet => { windowId = packet.windowId })
client.on('recipe_book_add', () => { if (clicked) recipeUpdates++ })
client.on('advancements', () => { if (clicked) advancementUpdates++ })
client.on('window_items', packet => {
  if (windowId === undefined || packet.windowId !== windowId) return
  items = packet.items
  if (clicked) {
    check()
    return
  }
  const input = deposit ? 27 : 0
  assert.equal(items[input].itemCount, 7)
  assert.ok(items[input].components.length, 'expected a custom item component')
  sourceItem = items[input]
  clicked = true
  client.write('window_click', {
    windowId, stateId: packet.stateId, slot: input, mouseButton: 0, mode: 1,
    changedSlots: [], cursorItem: undefined
  })
})
client.on('set_slot', packet => {
  if (clicked && packet.windowId === windowId && items) {
    items[packet.slot] = packet.item
    check()
  }
})

let settle
function check () {
  const count = subset => subset.reduce((sum, item) => sum + (item?.itemCount ?? 0), 0)
  if (passed || settle || count(items.slice(0, 27)) !== (deposit ? 7 : 0)
      || count(items.slice(27)) !== (deposit ? 0 : 7)) return
  const destination = deposit ? items.slice(0, 27) : items.slice(27)
  assert.deepEqual(destination.find(item => item.itemCount === 7), sourceItem)
  settle = setTimeout(() => {
    if (!deposit && (recipeUpdates === 0 || advancementUpdates === 0)) {
      fail(new Error('Withdrawal produced no recipe or advancement updates'))
      return
    }
    passed = true
    clearTimeout(deadline)
    console.log(`Connected ${direction} verified: recipeUpdates=${recipeUpdates} advancementUpdates=${advancementUpdates}`)
    client.end()
  }, 300)
}
