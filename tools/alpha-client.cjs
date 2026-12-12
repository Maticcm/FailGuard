'use strict'

// External stock protocol client. A fixed disposable world has one accessible
// single chest and exactly one tagged stack of seven items.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const v8 = require('node:v8')

function stackAt (items, side) {
  assert.equal(items.length, 63, 'expected a single chest and the 36 player storage slots')
  const occupied = items.flatMap((item, index) => item?.itemCount > 0 ? [{ item, index }] : [])
  assert.equal(occupied.length, 1, 'expected exactly one occupied chest/player slot')
  const slot = occupied[0]
  assert.equal(slot.index < 27 ? 'chest' : 'player', side)
  assert.equal(slot.item.itemCount, 7)
  assert.ok(slot.item.components?.length, 'the stack must have an identifying item component')
  return slot
}

function run ([modulePath, port, username, before, action, stackFile, hold]) {
  assert.ok(Number(port) > 0 && Number(port) < 65536 && Number.isInteger(Number(port)))
  assert.ok(/^[A-Za-z0-9_]{3,16}$/.test(username))
  assert.ok(['chest', 'player'].includes(before))
  assert.ok(['observe', 'transfer', 'readonly'].includes(action))
  assert.ok(hold === undefined || (hold === 'hold' && action === 'transfer'))
  assert.ok(stackFile, 'use a private path for the exact protocol item reference')
  const reference = fs.existsSync(stackFile) ? v8.deserialize(fs.readFileSync(stackFile)) : undefined
  assert.ok(reference || (before === 'chest' && action === 'transfer'), 'start with the withdrawal trial')
  const protocol = require(path.resolve(modulePath))
  const client = protocol.createClient({
    host: '127.0.0.1', port: Number(port), username, auth: 'offline', version: '26.3'
  })

  let windowId
  let inventory
  let menu
  let referenceItem = reference
  let issued = false
  let complete = false
  let confirmed = false
  let offeredSlot
  let settle
  let deadline = setTimeout(() => finish(new Error('Timed out waiting for authoritative chest evidence')), 25000)

  function finish (failure, evidence) {
    if (complete) return
    complete = true
    clearTimeout(deadline)
    clearTimeout(settle)
    if (failure) {
      process.exitCode = 1
      console.error(failure.message)
    } else if (evidence) {
      console.log(JSON.stringify({ schema: 1, action, initialSide: before, ...evidence }))
    }
    client.end()
  }

  function guard (handler) {
    return (...args) => {
      if (complete || confirmed) return
      try {
        handler(...args)
      } catch (failure) {
        finish(failure)
      }
    }
  }

  function confirmInitial () {
    if (issued || !inventory || !menu) return
    assert.equal(menu.carriedItem?.itemCount ?? 0, 0)
    const source = stackAt(menu.items, before)
    referenceItem ??= source.item
    assert.deepEqual(source.item, referenceItem)
    assert.deepEqual(inventory.filter(item => item?.itemCount > 0), before === 'player' ? [referenceItem] : [])
    if (action === 'observe') {
      finish(null, { confirmedSide: before })
      return
    }
    if (!reference) fs.writeFileSync(stackFile, v8.serialize(referenceItem), { flag: 'wx' })
    issued = true
    offeredSlot = source.index
    // No local prediction or proposed slot changes. Only the server packets
    // update the oracle's view of the menu.
    client.write('window_click', {
      windowId, stateId: menu.stateId, slot: source.index, mouseButton: 0,
      mode: 1, changedSlots: [], cursorItem: undefined
    })
    if (action === 'readonly') {
      settle = setTimeout(guard(() => {
        assert.deepEqual(stackAt(menu.items, before), { item: referenceItem, index: offeredSlot })
        finish(null, { confirmedSide: before, holdWindowMs: 2000 })
      }), 2000)
    }
  }

  function verifyMenuProgress () {
    if (!issued) return
    assert.equal(menu.carriedItem?.itemCount ?? 0, 0, 'cursor became nonempty')
    const target = before === 'chest' ? 'player' : 'chest'
    if (action === 'readonly') {
      assert.deepEqual(stackAt(menu.items, before), { item: referenceItem, index: offeredSlot },
        'read-only route published a mutation')
      return
    }
    const occupied = menu.items.filter(item => item?.itemCount > 0)
    // The source and destination may arrive as separate authoritative packets.
    if (occupied.length !== 1 || !menu.items.slice(target === 'chest' ? 0 : 27, target === 'chest' ? 27 : 63)
      .some(item => item?.itemCount > 0)) return
    assert.deepEqual(stackAt(menu.items, target).item, referenceItem)
    if (hold) {
      confirmed = true
      clearTimeout(deadline)
      deadline = setTimeout(() => finish(new Error('The confirmed client did not disconnect after the fault')), 120000)
      console.log(JSON.stringify({ schema: 1, action, initialSide: before, confirmedSide: target, waitingForFault: true }))
    } else {
      finish(null, { confirmedSide: target })
    }
  }

  client.on('position', guard(packet => {
    client.write('teleport_confirm', {
      teleportId: packet.teleportId, x: packet.x, y: packet.y, z: packet.z, yRot: packet.yaw, xRot: packet.pitch
    })
  }))
  client.on('open_window', guard(packet => {
    assert.equal(windowId, undefined, 'unexpected additional menu')
    windowId = packet.windowId
  }))
  client.on('window_items', guard(packet => {
    if (packet.windowId === 0 && !inventory) inventory = packet.items
    if (windowId !== undefined && packet.windowId === windowId) {
      menu = packet
      verifyMenuProgress()
    }
    confirmInitial()
  }))
  client.on('set_slot', guard(packet => {
    if (!menu || packet.windowId !== windowId) return
    assert.ok(packet.slot >= 0 && packet.slot < menu.items.length)
    menu.items[packet.slot] = packet.item
    menu.stateId = packet.stateId
    verifyMenuProgress()
  }))
  client.on('set_cursor_item', guard(packet => {
    if (menu) assert.equal(packet.contents?.itemCount ?? 0, 0, 'cursor became nonempty')
  }))
  client.on('error', error => {
    if (!confirmed || error.code !== 'ECONNRESET') finish(error)
  })
  client.on('end', reason => finish(confirmed ? null : new Error(`Unexpected disconnect: ${reason}`)))
}

module.exports = { stackAt }
if (require.main === module) run(process.argv.slice(2))
