'use strict'

const assert = require('node:assert/strict')
const { test } = require('node:test')
const { stackAt } = require('./alpha-client.cjs')

test('requires a single tagged seven-item stack on the expected side of a single chest', () => {
  const slots = Array(63).fill(null)
  const tagged = { itemCount: 7, components: [{ type: 'custom_name' }] }
  slots[4] = tagged
  assert.deepEqual(stackAt(slots, 'chest'), { item: tagged, index: 4 })
  assert.throws(() => stackAt(slots, 'player'))
  slots[27] = tagged
  assert.throws(() => stackAt(slots, 'chest'), /exactly one occupied/)
  slots[4] = null
  assert.deepEqual(stackAt(slots, 'player'), { item: tagged, index: 27 })
  slots[27] = { itemCount: 7, components: [] }
  assert.throws(() => stackAt(slots, 'player'), /identifying item component/)
  assert.throws(() => stackAt(Array(90), 'player'), /single chest/)
})
