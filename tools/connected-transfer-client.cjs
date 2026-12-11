const assert = require('node:assert/strict')
const path = require('node:path')
const [moduleDirectory, port, direction, mode = 'trace', itemPath] = process.argv.slice(2)
const fs = require('node:fs')
const v8 = require('node:v8')
const protocol = require(path.resolve(moduleDirectory))
const deposit = direction === 'deposit'
const drains = mode === 'drain' || mode === 'prefix'
const serial = mode === 'serial'
const probingRoute = mode === 'link-hold'
const heartbeatChannel = 'failguard:fixture_route_alive'
const encodedHoldChannel = 'failguard:fixture_encoded_hold'
const holdPressureChannel = 'failguard:fixture_hold_pressure'
const holding = mode === 'hold' || mode === 'proxy-held' || probingRoute
const primaryFixture = holding || drains || serial
const prefixKill = mode === 'prefix' ? path.join(path.dirname(itemPath), 'kill-after-prefix') : undefined
const heldKill = mode === 'proxy-held' ? path.join(path.dirname(itemPath), 'kill-held-primary') : undefined
const recovering = mode === 'recover' || mode === 'recover-baseline' || mode === 'recover-serial'
const expectedDeposit = mode === 'recover-baseline' || mode === 'recover-serial' ? !deposit : deposit
const expectedDenial = {
  denied: 'Recovery fixture is closed',
  'denied-readiness': 'Recovered checkpoint is not ready',
  'denied-direct': 'This server requires you to connect with Velocity.'
}[mode]
const effects = new Set([
  'advancements', 'recipe_book_add', 'set_cursor_item', 'set_player_inventory',
  'held_item_slot', 'set_slot', 'system_chat', 'window_items'
])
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
let initialMenu
let round = 1
let releasedRound = 0
let firstEffectRound = 0
let observedMenuDelivery = false
let currentMenuState
let initialInventoryVerified = false
let rejectionSeen = false
const wireOrder = []
const heldPayloads = []
const deadline = setTimeout(() => fail(new Error('Connected transfer timed out')), 20000)

function fail (error) {
  if (passed || failed) return
  failed = true
  clearTimeout(deadline)
  console.error(error.message)
  process.exitCode = 1
  client.end()
}

function confirmKilledPrimary () {
  const expectedPrefix = prefixKill && fs.existsSync(prefixKill) && wireOrder.length === 1
  const expectedHold = holding && (!heldKill || fs.existsSync(heldKill))
  if ((!expectedHold && !expectedPrefix) || !clicked || failed) return false
  if (!passed) {
    passed = true
    clearTimeout(deadline)
    console.log('Primary connection terminated with effects held')
  }
  return true
}

function gated () {
  return clicked && holding
}

function confirmClosedAdmission () {
  if (mode !== 'denied-readiness' || failed) return false
  if (!passed) {
    passed = true
    clearTimeout(deadline)
    console.log('Connection closed before gameplay')
  }
  return true
}

client.on('error', error => {
  if (error.code !== 'ECONNRESET' || (!confirmKilledPrimary() && !confirmClosedAdmission())) fail(error)
})
client.on('packet', (packet, metadata) => {
  if (metadata.name === 'system_chat') {
    const witness = JSON.stringify(packet).match(/FAILGUARD_RELEASE_WITNESS_(\d+)\b/)
    if (witness) {
      if (!(drains || serial) || !clicked || releasedRound === round || Number(witness[1]) !== round) {
        fail(new Error('Unexpected release witness'))
        return
      }
      releasedRound = round
      console.log(`Release witness received sequence=${round}`)
      return
    }
  }
  if (gated() && metadata.name === 'start_configuration') {
    fail(new Error('Protocol transition reached the client while gameplay output was held'))
  }
  if (metadata.name === 'custom_payload' && packet.channel === holdPressureChannel) {
    fail(new Error('Output pressure payload reached the client'))
  }
  if (probingRoute && metadata.name === 'custom_payload' && packet.channel === heartbeatChannel) {
    fail(new Error('Internal backend probe reached the frontend'))
  }
  if (metadata.name === 'custom_payload' && packet.channel === encodedHoldChannel) {
    const expected = [37, 73][heldPayloads.length]
    if (mode !== 'drain' || !clicked || wireOrder.length === 0 || !Buffer.isBuffer(packet.data)
        || packet.data.length !== 1 || packet.data[0] !== expected) {
      fail(new Error('Encoded hold mutation control changed, escaped, or arrived out of order'))
      return
    }
    heldPayloads.push(packet.data[0])
  }
  if ((drains || serial) && clicked && effects.has(metadata.name)) {
    if (releasedRound !== round) {
      fail(new Error(`Protected effect arrived before the release witness for sequence ${round}`))
      return
    }
    if (firstEffectRound !== round) {
      firstEffectRound = round
      console.log(`Committed effect observed sequence=${round}`)
    }
  }
  if (drains && clicked && effects.has(metadata.name)) {
    wireOrder.push(metadata.name)
    if (mode === 'prefix') {
      if (wireOrder.length !== 1) fail(new Error('Primary released more than the first held packet'))
      else if (!failed) console.log('Committed prefix received: ' + metadata.name)
    }
  }
  if (serial && clicked && !observedMenuDelivery
      && (metadata.name === 'set_slot' || metadata.name === 'window_items') && packet.windowId === windowId) {
    observedMenuDelivery = true
  }
  if (expectedDenial && (metadata.name === 'disconnect' || metadata.name === 'kick_disconnect')) {
    rejectionSeen = JSON.stringify(packet).includes(expectedDenial)
  }
  if (expectedDenial && metadata.name === 'login') fail(new Error('Denied connection reached gameplay'))
})
client.on('end', reason => {
  if (expectedDenial && rejectionSeen && !failed) {
    passed = true
    clearTimeout(deadline)
    console.log('Admission rejected: ' + expectedDenial)
  }
  if (reason === 'socketClosed') confirmClosedAdmission()
  if (reason === 'socketClosed' || mode === 'prefix' || heldKill) confirmKilledPrimary()
  if (!passed) fail(new Error('Connection ended before transfer: ' + reason))
})
client.on('position', packet => {
  client.write('teleport_confirm', {
    teleportId: packet.teleportId,
    x: packet.x, y: packet.y, z: packet.z, yRot: packet.yaw, xRot: packet.pitch
  })
})
client.on('open_window', packet => { windowId = packet.windowId })
client.on('recipe_book_add', () => {
  if (gated()) fail(new Error('Primary leaked a recipe update'))
  if (clicked || recovering) recipeUpdates++
})
client.on('advancements', () => {
  if (gated()) fail(new Error('Primary leaked an advancement update'))
  if (clicked || recovering) advancementUpdates++
})
for (const packet of ['set_cursor_item', 'set_player_inventory', 'held_item_slot']) {
  client.on(packet, () => {
    if (gated()) fail(new Error('Primary leaked ' + packet))
  })
}
client.on('window_items', packet => {
  if (gated()) {
    fail(new Error('Primary leaked a full menu update'))
    return
  }
  if (recovering && packet.windowId === 0 && !initialInventoryVerified) {
    const expected = v8.deserialize(fs.readFileSync(itemPath))
    const inventory = packet.items.filter(item => item?.itemCount > 0)
    assert.deepEqual(inventory, expectedDeposit ? [] : [expected])
    initialInventoryVerified = true
  }
  if (windowId === undefined || packet.windowId !== windowId) return
  currentMenuState = packet.stateId
  items = packet.items
  if (recovering) {
    sourceItem = v8.deserialize(fs.readFileSync(itemPath))
    assert.equal(packet.carriedItem.itemCount, 0)
    check()
    return
  }
  if (clicked) {
    check()
    return
  }
  initialMenu = packet
  if (!primaryFixture) sendClick()
})
client.on('system_chat', packet => {
  if (gated()) fail(new Error('Primary leaked chat while gameplay output was held'))
  const message = JSON.stringify(packet)
  if (serial && message.includes('FAILGUARD_TRANSFER_RELEASED_')) {
    assert.ok(clicked && observedMenuDelivery && message.includes(`FAILGUARD_TRANSFER_RELEASED_${round}`))
    const movedToChest = round === 1 ? deposit : !deposit
    const chest = items.slice(0, 27).filter(item => item?.itemCount > 0)
    const player = items.slice(27).filter(item => item?.itemCount > 0)
    assert.deepEqual(chest, movedToChest ? [sourceItem] : [])
    assert.deepEqual(player, movedToChest ? [] : [sourceItem])
    console.log(`Serial transfer verified sequence=${round}`)
    if (round === 1) {
      round = 2
      clicked = false
      observedMenuDelivery = false
    } else {
      complete()
    }
  }
  if (primaryFixture && message.includes('FAILGUARD_INPUT_READY')) {
    assert.ok(initialMenu, 'fixture signal arrived before the menu baseline')
    sendClick()
  }
})

function sendClick () {
  assert.equal(clicked, false)
  const movingToChest = round === 1 ? deposit : !deposit
  const input = round === 1 ? (movingToChest ? 27 : 0) : items.findIndex(
    (item, index) => (movingToChest ? index >= 27 : index < 27) && item?.itemCount > 0)
  assert.notEqual(input, -1)
  assert.equal(items[input].itemCount, 7)
  assert.ok(items[input].components.length, 'expected a custom item component')
  if (round === 2) assert.deepEqual(items[input], sourceItem)
  else sourceItem = items[input]
  clicked = true
  if (primaryFixture) fs.writeFileSync(itemPath, v8.serialize(sourceItem))
  const action = {
    windowId, stateId: round === 1 ? initialMenu.stateId : currentMenuState, slot: input, mouseButton: 0, mode: 1,
    changedSlots: [], cursorItem: undefined
  }
  if (probingRoute) client.write('custom_payload', { channel: heartbeatChannel, data: Buffer.alloc(16) })
  if (primaryFixture) {
    const invalid = [
      { stateId: (action.stateId + 1) % 32768 },
      { windowId: windowId + 1 },
      { slot: (input + 1) % items.length },
      { mouseButton: 1 },
      { mode: 0 },
      { changedSlots: [{ location: input, item: undefined }] },
      { cursorItem: { itemId: sourceItem.itemId, itemCount: 1, components: [], removeComponents: [] } }
    ]
    for (const fields of invalid) client.write('window_click', { ...action, ...fields })
  }
  client.write('window_click', action)
  if (primaryFixture) client.write('window_click', action)
}
client.on('set_slot', packet => {
  if (gated()) {
    fail(new Error('Primary leaked a menu slot update'))
    return
  }
  if ((clicked || recovering) && packet.windowId === windowId && items) {
    currentMenuState = packet.stateId
    items[packet.slot] = packet.item
    check()
  }
})

let settle
function check () {
  if (mode === 'prefix' || serial) return
  const count = subset => subset.reduce((sum, item) => sum + (item?.itemCount ?? 0), 0)
  if (passed || settle || count(items.slice(0, 27)) !== (expectedDeposit ? 7 : 0)
      || count(items.slice(27)) !== (expectedDeposit ? 0 : 7)) return
  const destination = expectedDeposit ? items.slice(0, 27) : items.slice(27)
  assert.deepEqual(destination.find(item => item.itemCount === 7), sourceItem)
  settle = setTimeout(() => {
    if (failed) return
    if (recovering && !initialInventoryVerified) {
      fail(new Error('Standby did not project the restored inventory at admission'))
      return
    }
    if ((mode === 'recover-serial' || (!deposit && mode !== 'recover-baseline'))
        && (recipeUpdates === 0 || advancementUpdates === 0)) {
      fail(new Error('Withdrawal produced no recipe or advancement updates'))
      return
    }
    if (recovering) {
      const slot = items.findIndex(item => item?.itemCount === 7)
      client.write('window_click', {
        windowId, stateId: currentMenuState, slot, mouseButton: 0, mode: 1,
        changedSlots: [], cursorItem: undefined
      })
      setTimeout(() => {
        if (count(items.slice(0, 27)) !== (expectedDeposit ? 7 : 0)
            || count(items.slice(27)) !== (expectedDeposit ? 0 : 7)) {
          fail(new Error('Read-only recovery admitted a gameplay input'))
          return
        }
        assert.deepEqual(items[slot], sourceItem)
        complete()
      }, 300)
    } else {
      complete()
    }
  }, 300)
}

function complete () {
  if (failed) return
  if (mode === 'drain' && heldPayloads.length !== 2) {
    fail(new Error('Missing encoded hold mutation controls'))
    return
  }
  passed = true
  clearTimeout(deadline)
  if (mode === 'drain') {
    console.log('Committed packet order: ' + wireOrder.join(', '))
    console.log('Detached native payloads verified: ' + heldPayloads.join(', '))
  }
  console.log(`Connected ${direction} verified: recipeUpdates=${recipeUpdates} advancementUpdates=${advancementUpdates}`)
  if (mode !== 'drain' && !serial) client.end()
}
